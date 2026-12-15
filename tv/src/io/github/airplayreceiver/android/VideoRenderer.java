package io.github.airplayreceiver.android;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.github.airplayreceiver.protocol.ReceiverLog;
import io.github.airplayreceiver.protocol.SequenceParameterSetRewriter;

/**
 * Decodes the mirrored H.264 stream with the synchronous MediaCodec API on a single thread, which
 * owns the codec for its whole life. Frames since the last key frame are kept so that decoding can
 * resume after the display surface is recreated, because the sender only sends key frames rarely.
 */
final class VideoRenderer {

    interface SizeListener {
        void onVideoSize(int width, int height);
    }

    private static final String TAG = "VideoRenderer";
    private static final String MIME_TYPE = "video/avc";
    private static final int MAXIMUM_CACHED_FRAMES = 90;
    private static final int MAXIMUM_CACHED_BYTES = 2 * 1024 * 1024;
    private static final int QUEUE_LIMIT = 24;

    private static final class Parameters {
        final byte[] sps;
        final byte[] pps;
        final int width;
        final int height;

        Parameters(byte[] sps, byte[] pps, int width, int height) {
            this.sps = sps;
            this.pps = pps;
            this.width = width;
            this.height = height;
        }
    }

    private static final class Frame {
        final byte[] data;
        final long presentationMicroseconds;
        final boolean keyFrame;

        Frame(byte[] data, long presentationMicroseconds, boolean keyFrame) {
            this.data = data;
            this.presentationMicroseconds = presentationMicroseconds;
            this.keyFrame = keyFrame;
        }
    }

    private static final class SurfaceChange {
        final Surface surface;
        final CountDownLatch handled = new CountDownLatch(1);

        SurfaceChange(Surface surface) {
            this.surface = surface;
        }
    }

    private static final Object RESET = new Object();

    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private volatile SizeListener sizeListener;
    private volatile int videoWidth;
    private volatile int videoHeight;
    private volatile int notifiedWidth;
    private volatile int notifiedHeight;
    private boolean awaitingFirstFrame;
    /** Set after a backlog drop: frames until the next key frame would decode against missing references. */
    private volatile boolean awaitingKeyFrame;
    private Thread thread;
    private volatile boolean running;

    // Owned by the decoder thread.
    private MediaCodec codec;
    private ByteBuffer[] inputBuffers;
    private Surface surface;
    private Parameters parameters;
    private final List<Frame> cache = new ArrayList<>();
    private int cachedBytes;
    private boolean cacheValid;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private long framesDecoded;
    private final AtomicLong framesDropped = new AtomicLong();
    private long lastPresentation;
    private final java.util.HashMap<Long, Long> queuedAt = new java.util.HashMap<>();
    private long statisticsStart;
    private long statisticsFrames;
    private long latencySum;
    private long latencyMaximum;

    synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "VideoDecoder");
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();
    }

    synchronized void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        queue.clear();
    }

    void setSizeListener(SizeListener listener) {
        sizeListener = listener;
        if (listener != null && notifiedWidth > 0) {
            listener.onVideoSize(notifiedWidth, notifiedHeight);
        }
    }

    /**
     * Hands the decoder a display surface, or takes it away. Removal waits until the codec has let
     * go of the old surface, because the surface is destroyed as soon as the caller returns.
     */
    void setSurface(Surface newSurface) {
        SurfaceChange change = new SurfaceChange(newSurface);
        queue.offer(change);
        if (newSurface == null) {
            try {
                change.handled.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Forgets the stream; used when mirroring ends. */
    void reset() {
        removeQueued(true);
        queue.offer(RESET);
    }

    /** Removes queued frames (and optionally parameters); surface changes stay, since callers may await them. */
    private int removeQueued(boolean includeParameters) {
        int removedFrames = 0;
        for (Object item : queue.toArray()) {
            if (item instanceof Frame || (includeParameters && item instanceof Parameters)) {
                if (queue.remove(item) && item instanceof Frame) removedFrames++;
            }
        }
        return removedFrames;
    }

    long droppedFrames() {
        return framesDropped.get();
    }

    void onParameters(byte[] sps, byte[] pps, int width, int height) {
        videoWidth = width;
        videoHeight = height;
        // The size is announced to the display only once a frame of this size has been
        // rendered (see drainOutput). Announcing it now would draw the previous frame
        // squeezed into the new viewport while the decoder reconfigures, which is the
        // visible stretch jump on every Douyin swipe (1920x1080 <-> 498x1080).
        queue.offer(new Parameters(sps, pps, width, height));
    }

    private void notifySizeIfPending() {
        if (videoWidth > 0 && (videoWidth != notifiedWidth || videoHeight != notifiedHeight)) {
            notifiedWidth = videoWidth;
            notifiedHeight = videoHeight;
            SizeListener listener = sizeListener;
            if (listener != null) {
                listener.onVideoSize(notifiedWidth, notifiedHeight);
            }
        }
    }

    void onFrame(byte[] data, long timestampNanoseconds, boolean keyFrame) {
        if (queue.size() > QUEUE_LIMIT) {
            // The decoder has fallen far behind; keep only what is needed to resume at a key frame.
            ReceiverLog.w(TAG, "Decoder backlog of " + queue.size() + " items, waiting for next key frame");
            framesDropped.addAndGet(removeQueued(false));
            awaitingKeyFrame = true;
        }
        if (awaitingKeyFrame) {
            if (!keyFrame) {
                framesDropped.incrementAndGet();
                return;
            }
            awaitingKeyFrame = false;
        }
        queue.offer(new Frame(data, timestampNanoseconds / 1000, keyFrame));
    }

    // ------------------------------------------------------------------ decoder thread

    private void loop() {
        try {
            while (running) {
                Object item = queue.poll();
                if (item == null) {
                    if (codec != null) {
                        // Wait inside the codec so a decoded frame is shown the moment it is ready.
                        drainOutput(4000);
                        continue;
                    }
                    try {
                        item = queue.poll(10, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException interrupted) {
                        break;
                    }
                }
                try {
                    if (item instanceof Frame) {
                        handleFrame((Frame) item);
                    } else if (item instanceof Parameters) {
                        handleParameters((Parameters) item);
                    } else if (item instanceof SurfaceChange) {
                        handleSurface(((SurfaceChange) item).surface);
                    } else if (item == RESET) {
                        releaseCodec();
                        parameters = null;
                        clearCache();
                        awaitingKeyFrame = false;
                    }
                    drainOutput(0);
                } catch (RuntimeException error) {
                    // MediaCodec reports most failures as IllegalStateException; start over with a fresh codec.
                    ReceiverLog.e(TAG, "Decoder error, restarting the codec", error);
                    restartCodec();
                } finally {
                    if (item instanceof SurfaceChange) {
                        ((SurfaceChange) item).handled.countDown();
                    }
                }
            }
        } catch (Throwable error) {
            ReceiverLog.e(TAG, "Video decoder thread failed", error);
        } finally {
            releaseCodec();
            clearCache();
            parameters = null;
            ReceiverLog.i(TAG, "Decoded " + framesDecoded + " frames, dropped " + framesDropped);
        }
    }

    private void handleParameters(Parameters next) {
        boolean changed = parameters == null || !Arrays.equals(parameters.sps, next.sps)
                || !Arrays.equals(parameters.pps, next.pps);
        parameters = next;
        if (changed) {
            // New parameters are always followed by a key frame, so older frames are useless.
            clearCache();
            if (surface != null) {
                configureCodec();
            }
        }
    }

    private void handleSurface(Surface newSurface) {
        if (newSurface == surface) {
            return;
        }
        releaseCodec();
        surface = newSurface;
        if (surface != null && parameters != null) {
            restartCodec();
        }
    }

    /** Configures a fresh codec and feeds it the frames since the last key frame. */
    private void restartCodec() {
        configureCodec();
        if (codec != null && cacheValid) {
            ReceiverLog.i(TAG, "Replaying " + cache.size() + " cached frames");
            for (Frame frame : new ArrayList<>(cache)) {
                queueFrame(frame);
            }
        }
    }

    private void handleFrame(Frame frame) {
        if (frame.keyFrame) {
            clearCache();
            cacheValid = true;
        }
        if (cacheValid) {
            cache.add(frame);
            cachedBytes += frame.data.length;
            if (cache.size() > MAXIMUM_CACHED_FRAMES || cachedBytes > MAXIMUM_CACHED_BYTES) {
                clearCache();
            }
        }
        if (codec != null) {
            queueFrame(frame);
        }
    }

    private void clearCache() {
        cache.clear();
        cachedBytes = 0;
        cacheValid = false;
    }

    private void configureCodec() {
        releaseCodec();
        Parameters current = parameters;
        if (current == null || surface == null || !surface.isValid()) {
            return;
        }
        int width = current.width > 0 ? current.width : 1920;
        int height = current.height > 0 ? current.height : 1080;
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, width, height);
            byte[] sps = SequenceParameterSetRewriter.rewrite(current.sps);
            ReceiverLog.i(TAG, "SPS " + ReceiverLog.hex(current.sps) + " rewritten to " + ReceiverLog.hex(sps));
            format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(current.pps)));
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(width * height, 1024 * 1024));
            // MediaTek extensions read by the Fire TV's ACodec: output each picture as soon as it is
            // decoded instead of filling the picture buffer first. Other decoders ignore unknown keys.
            format.setInteger("vdec-lowlatency", 1);
            format.setInteger("vdec-no-reorder", 1);
            codec = MediaCodec.createDecoderByType(MIME_TYPE);
            ReceiverLog.i(TAG, "Configuring " + codec.getName() + " for " + width + "x" + height);
            codec.configure(format, surface, null, 0);
            codec.start();
            inputBuffers = codec.getInputBuffers();
            awaitingFirstFrame = true;
            lastPresentation = 0;
        } catch (Exception error) {
            ReceiverLog.e(TAG, "Could not start the H.264 decoder", error);
            releaseCodec();
            notifySizeIfPending();
        }
    }

    private void releaseCodec() {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            codec = null;
            inputBuffers = null;
            queuedAt.clear();
        }
    }

    private void queueFrame(Frame frame) {
        long deadline = System.currentTimeMillis() + 500;
        while (codec != null && running) {
            int index;
            try {
                index = codec.dequeueInputBuffer(10000);
            } catch (RuntimeException error) {
                ReceiverLog.e(TAG, "dequeueInputBuffer failed, restarting decoder", error);
                releaseCodec();
                return;
            }
            if (index >= 0) {
                ByteBuffer buffer = inputBuffers[index];
                if (buffer == null || buffer.capacity() < frame.data.length) {
                    ReceiverLog.w(TAG, "Frame of " + frame.data.length + " bytes does not fit the input buffer");
                    codec.queueInputBuffer(index, 0, 0, frame.presentationMicroseconds, 0);
                    framesDropped.incrementAndGet();
                    return;
                }
                buffer.clear();
                buffer.put(frame.data);
                // Presentation times must increase; sender clock jumps would otherwise stall some decoders.
                long presentation = Math.max(frame.presentationMicroseconds, lastPresentation + 1);
                lastPresentation = presentation;
                if (queuedAt.size() < 256) {
                    queuedAt.put(presentation, System.nanoTime());
                }
                codec.queueInputBuffer(index, 0, frame.data.length, presentation,
                        frame.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                return;
            }
            drainOutput(0);
            if (System.currentTimeMillis() > deadline) {
                framesDropped.incrementAndGet();
                ReceiverLog.w(TAG, "No decoder input buffer for 500 ms, dropping a frame");
                return;
            }
        }
    }

    private void drainOutput(long timeoutMicroseconds) {
        while (codec != null) {
            int index;
            try {
                index = codec.dequeueOutputBuffer(bufferInfo, timeoutMicroseconds);
            } catch (RuntimeException error) {
                ReceiverLog.e(TAG, "dequeueOutputBuffer failed", error);
                throw error;
            }
            if (index >= 0) {
                codec.releaseOutputBuffer(index, true);
                framesDecoded++;
                if (awaitingFirstFrame) {
                    awaitingFirstFrame = false;
                    notifySizeIfPending();
                }
                recordLatency(bufferInfo.presentationTimeUs);
                if (framesDecoded == 1) {
                    ReceiverLog.i(TAG, "First frame rendered");
                }
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                ReceiverLog.i(TAG, "Decoder output format " + codec.getOutputFormat());
            } else if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                // Pre-API 21 output buffers are replaced wholesale; rendering uses release only.
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
        }
    }

    /** Logs decoder latency (input queued to output released) and frame rate every five seconds. */
    private void recordLatency(long presentation) {
        Long queued = queuedAt.remove(presentation);
        long now = System.nanoTime();
        if (queued != null) {
            long latency = (now - queued) / 1000000;
            latencySum += latency;
            latencyMaximum = Math.max(latencyMaximum, latency);
            statisticsFrames++;
        }
        if (statisticsStart == 0) {
            statisticsStart = now;
        } else if (now - statisticsStart > 5000000000L && statisticsFrames > 0) {
            double seconds = (now - statisticsStart) / 1e9;
            ReceiverLog.i(TAG, String.format(java.util.Locale.US,
                    "%.1f fps, decoder latency average %d ms, maximum %d ms, queue %d",
                    statisticsFrames / seconds, latencySum / statisticsFrames, latencyMaximum, queue.size()));
            statisticsStart = now;
            statisticsFrames = 0;
            latencySum = 0;
            latencyMaximum = 0;
            if (queuedAt.size() > 128) {
                queuedAt.clear();
            }
        }
    }

    private static byte[] withStartCode(byte[] nal) {
        byte[] result = new byte[nal.length + 4];
        result[3] = 1;
        System.arraycopy(nal, 0, result, 4, nal.length);
        return result;
    }
}
