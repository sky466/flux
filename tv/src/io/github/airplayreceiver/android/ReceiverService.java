package io.github.airplayreceiver.android;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;
import android.widget.Toast;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

import io.github.airplayreceiver.R;
import io.github.airplayreceiver.protocol.AirPlayServer;
import io.github.airplayreceiver.protocol.MulticastDnsResponder;
import io.github.airplayreceiver.protocol.ReceiverConfiguration;
import io.github.airplayreceiver.protocol.ReceiverListener;
import io.github.airplayreceiver.protocol.ReceiverLog;
import io.github.airplayreceiver.protocol.VideoPlayback;

/**
 * Foreground service that keeps the receiver discoverable, owns the network servers, and routes
 * media to the renderers and the full screen display.
 */
public final class ReceiverService extends Service implements ReceiverListener {

    private static final String TAG = "ReceiverService";
    private static final int NOTIFICATION_IDENTIFIER = 1;
    private static final int CONTROL_PORT = 7000;
    private static final String ACTION_RESTART = "io.github.airplayreceiver.RESTART";

    /** What the status screen shows. */
    static final class Status {
        final boolean advertising;
        final String name;
        final String address;
        final String activity;

        Status(boolean advertising, String name, String address, String activity) {
            this.advertising = advertising;
            this.name = name;
            this.address = address;
            this.activity = activity;
        }
    }

    interface StatusObserver {
        void onStatusChanged(Status status);
    }

    private static volatile ReceiverService instance;
    private static volatile StatusObserver statusObserver;
    private static volatile Status status = new Status(false, "", "", "Starting");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private HandlerThread workerThread;
    private Handler worker;

    private final VideoRenderer videoRenderer = new VideoRenderer();
    private final AudioRenderer audioRenderer = new AudioRenderer();
    private final MirrorStatistics mirrorStatistics = new MirrorStatistics();
    private DirectVideoPlayer directPlayer;
    private Surface displaySurface;
    private boolean directSurface;
    private volatile VideoPlayback playback;
    private volatile boolean mirrorReconnecting;
    private volatile long initialDrops;
    private final Runnable reconnectExpired = () -> handleReconnectExpired();

    private void handleReconnectExpired() {
        if (audioPlaying && !mirroring) {
            // The phone locked its screen: it stops sending picture but audio continues.
            // Keep the last frame and this state until audio stops or mirroring resumes.
            updateActivityStatus();
            mainHandler.postDelayed(reconnectExpired, 8000);
            return;
        }
        mirrorReconnecting = false;
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    private AirPlayServer server;
    private MulticastDnsResponder responder;
    private InetAddress advertisedAddress;

    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;

    private volatile boolean mirroring;
    private volatile boolean audioPlaying;
    private volatile boolean photoShowing;
    private volatile String clientName;
    private volatile Bitmap photo;

    /** Flux registers this to pause its own playback when mirroring takes the screen. */
    public static volatile Runnable mirroringStartedHook;

    public static void start(Context context) {
        startWithIntent(context, new Intent(context, ReceiverService.class));
    }

    static void restart(Context context) {
        startWithIntent(context, new Intent(context, ReceiverService.class).setAction(ACTION_RESTART));
    }

    private static void startWithIntent(Context context, Intent intent) {
        context.startService(intent);
    }

    static ReceiverService instance() {
        return instance;
    }

    static void setStatusObserver(StatusObserver observer) {
        statusObserver = observer;
        if (observer != null) {
            observer.onStatusChanged(status);
        }
    }

    VideoRenderer videoRenderer() {
        return videoRenderer;
    }

    Bitmap currentPhoto() {
        return photo;
    }

    boolean displayActive() {
        return mirroring || mirrorReconnecting || playback != null || photo != null;
    }

    boolean isDirectPlayback() {
        return playback != null;
    }

    boolean isMirrorReconnecting() {
        return mirrorReconnecting;
    }

    boolean isAudioPlaying() {
        return audioPlaying;
    }

    DirectVideoPlayer.Snapshot directStatistics() {
        return directPlayer.snapshot();
    }

    MirrorStatistics.Sample mirrorStatistics() {
        return mirrorStatistics.current();
    }

    long droppedMirrorFrames() {
        return Math.max(0, videoRenderer.droppedFrames() - initialDrops);
    }

    void setDisplaySurface(Surface surface) {
        displaySurface = surface;
        routeVideoSurface();
    }

    private void routeVideoSurface() {
        boolean useDirect = playback != null;
        if (useDirect != directSurface) {
            if (directSurface) directPlayer.setSurface(null);
            else if (displaySurface != null) videoRenderer.setSurface(null);
            directSurface = useDirect;
        }
        if (directSurface) directPlayer.setSurface(displaySurface);
        else videoRenderer.setSurface(displaySurface);
    }

    void togglePlayback() {
        VideoPlayback current = playback;
        if (current != null) directPlayer.toggle(current);
    }

    void setPlaybackRunning(boolean playing) {
        VideoPlayback current = playback;
        if (current != null) directPlayer.setPlaying(current, playing);
    }

    void adjustPlaybackPosition(long offsetMs) {
        VideoPlayback current = playback;
        if (current != null) directPlayer.seek(current, offsetMs, true);
    }

    /** Ends the current AirPlay session, as when the user presses Back on the display. */
    void disconnectClient() {
        mirroring = false;
        cancelMirrorGrace();
        VideoPlayback active = playback;
        if (active != null) onPlaybackStopped(active);
        final AirPlayServer current = server;
        if (current != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    current.disconnectStreamingClient();
                }
            });
        }
        photoShowing = false;
        photo = null;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        directPlayer = new DirectVideoPlayer(new DirectVideoPlayer.Listener() {
            @Override
            public void onSize(VideoPlayback video, int width, int height) {
                if (width > 0 && height > 0) mainHandler.post(() -> {
                    if (playback == video) DisplayActivity.updateVideoSize(width, height);
                });
            }

            @Override
            public void onEnded(VideoPlayback video, boolean failed) {
                mainHandler.post(() -> {
                    if (playback != video) return;
                    if (failed) Toast.makeText(ReceiverService.this, R.string.cast_video_error, Toast.LENGTH_LONG).show();
                    onPlaybackStopped(video);
                });
            }
        });
        installCrashHandler();
        ReceiverLog.setSink(new ReceiverLog.Sink() {
            @Override
            public void write(int level, String tag, String message, Throwable error) {
                String fullTag = "AirPlay." + tag;
                String line = message;
                if (error != null) {
                    line = message + "\n" + Log.getStackTraceString(error);
                }
                Log.println(level, fullTag, line);
                appendLogFile(tag + ": " + line);
            }
        });

        ReceiverLog.i(TAG, "Flux AirPlay v" + versionName() + " started");
        startForeground(NOTIFICATION_IDENTIFIER, buildNotification("Starting"));

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        multicastLock = wifi.createMulticastLock("AirPlayReceiver");
        multicastLock.setReferenceCounted(false);
        multicastLock.acquire();
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AirPlayReceiver");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirPlayReceiver:streaming");
        wakeLock.setReferenceCounted(false);

        workerThread = new HandlerThread("ReceiverWorker");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());

        registerReceiver(connectivityReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        videoRenderer.start();
        worker.post(startReceiver);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    stopReceiver();
                    startReceiver.run();
                }
            });
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(connectivityReceiver);
        cancelMirrorGrace();
        directPlayer.release();
        worker.removeCallbacksAndMessages(null);
        worker.post(new Runnable() {
            @Override
            public void run() {
                stopReceiver();
            }
        });
        workerThread.quitSafely();
        videoRenderer.stop();
        audioRenderer.stop();
        if (multicastLock.isHeld()) multicastLock.release();
        if (wifiLock.isHeld()) wifiLock.release();
        if (wakeLock.isHeld()) wakeLock.release();
        instance = null;
        super.onDestroy();
    }

    String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception error) {
            return "?";
        }
    }

    private static long logBytes;
    private static java.io.BufferedOutputStream logStream;
    private static final java.text.SimpleDateFormat LOG_TIME =
            new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US);

    private synchronized void appendLogFile(String line) {
        try {
            java.io.File file = new java.io.File(getFilesDir(), "airplay.log");
            if (logBytes == 0) logBytes = file.length();
            if (logBytes > 256 * 1024) {
                // Keep only the newest half so the log never fills the old television.
                if (logStream != null) {
                    logStream.close();
                    logStream = null;
                }
                java.io.FileInputStream in = new java.io.FileInputStream(file);
                byte[] all = new byte[(int) Math.min(file.length(), 512 * 1024)];
                int read = 0;
                while (read < all.length) {
                    int n = in.read(all, read, all.length - read);
                    if (n < 0) break;
                    read += n;
                }
                in.close();
                java.io.FileOutputStream out = new java.io.FileOutputStream(file, false);
                out.write(all, read / 2, read - read / 2);
                out.close();
                logBytes = read - read / 2;
            }
            if (logStream == null) {
                logStream = new java.io.BufferedOutputStream(
                        new java.io.FileOutputStream(file, true), 8192);
            }
            String stamped = "[" + LOG_TIME.format(new java.util.Date()) + "] " + line;
            byte[] bytes = (stamped + "\n").getBytes("UTF-8");
            logStream.write(bytes);
            logStream.flush();
            logBytes += bytes.length;
        } catch (Exception ignored) {
        }
    }

    /** Called from the Flux push page tools tab; the standalone install page is gone. */
    public static synchronized void clearLog(Context context) {
        try {
            if (logStream != null) {
                logStream.close();
                logStream = null;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                    new java.io.File(context.getFilesDir(), "airplay.log"), false);
            out.close();
            logBytes = 0;
        } catch (Exception ignored) {
        }
        ReceiverLog.i(TAG, "Log cleared");
    }

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    java.io.FileOutputStream out = new java.io.FileOutputStream(
                            new java.io.File(getFilesDir(), "crash.txt"), false);
                    out.write(("Flux AirPlay crash in " + thread.getName() + "\n"
                            + Log.getStackTraceString(error)).getBytes("UTF-8"));
                    out.close();
                } catch (Exception ignored) {
                }
                if (previous != null) previous.uncaughtException(thread, error);
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable startReceiver = new Runnable() {
        @Override
        public void run() {
            if (server != null && responder != null) {
                return;
            }
            ReceiverSettings settings = new ReceiverSettings(ReceiverService.this);
            NetworkAddresses network = NetworkAddresses.find();
            if (network == null) {
                publishStatus(false, settings.name(), "", "Waiting for a network connection");
                worker.postDelayed(this, 5000);
                return;
            }
            int frameRate = settings.maxFrameRate();
            Point size = videoSize(settings.videoHeight(), frameRate);
            ReceiverConfiguration configuration = new ReceiverConfiguration(settings.name(),
                    settings.deviceIdentifier(), settings.identitySeed(), size.x, size.y,
                    frameRate, CONTROL_PORT);
            try {
                if (server == null) {
                    AirPlayServer created = new AirPlayServer(configuration, ReceiverService.this);
                    created.start();
                    server = created;
                }
                List<MulticastDnsResponder.Service> services = new ArrayList<>();
                services.add(new MulticastDnsResponder.Service(configuration.name, "_airplay._tcp.local",
                        CONTROL_PORT, server.airPlayTxtRecord()));
                services.add(new MulticastDnsResponder.Service(configuration.raopInstanceName(), "_raop._tcp.local",
                        CONTROL_PORT, server.raopTxtRecord()));
                responder = new MulticastDnsResponder(network.address, network.networkInterface,
                        configuration.hostName(), services);
                responder.start();
                advertisedAddress = network.address;
                ReceiverLog.i(TAG, "Advertising \"" + configuration.name + "\" at " + network.address.getHostAddress()
                        + " on " + network.networkInterface.getName() + ", display " + size.x + "x" + size.y);
                publishStatus(true, configuration.name, network.address.getHostAddress(), "Ready");
            } catch (Exception error) {
                ReceiverLog.e(TAG, "Could not start the receiver", error);
                stopAdvertising();
                publishStatus(false, settings.name(), network.address.getHostAddress(),
                        "Could not start: " + error.getMessage() + ". Retrying.");
                worker.postDelayed(this, 5000);
            }
        }
    };

    private void stopAdvertising() {
        if (responder != null) {
            responder.stop();
            responder = null;
        }
        advertisedAddress = null;
    }

    private void stopReceiver() {
        stopAdvertising();
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    private final BroadcastReceiver connectivityReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            worker.postDelayed(new Runnable() {
                @Override
                public void run() {
                    NetworkAddresses network = NetworkAddresses.find();
                    InetAddress current = network == null ? null : network.address;
                    boolean changed = current == null ? advertisedAddress != null : !current.equals(advertisedAddress);
                    if (changed) {
                        ReceiverLog.i(TAG, "Network changed to " + current + ", restarting receiver");
                        stopAdvertising();
                        worker.removeCallbacks(startReceiver);
                        startReceiver.run();
                    }
                }
            }, 1500);
        }
    };

    private Point videoSize(int height, int frameRate) {
        // The target television decodes at most 1080p; never advertise 4K to senders.
        if (height <= 720) {
            return new Point(1280, 720);
        }
        return new Point(1920, 1080);
    }

    // ------------------------------------------------------------------ status

    private void publishStatus(boolean advertising, String name, String address, String activity) {
        final Status next = new Status(advertising, name, address, activity);
        status = next;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                StatusObserver observer = statusObserver;
                if (observer != null) {
                    observer.onStatusChanged(next);
                }
                NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                manager.notify(NOTIFICATION_IDENTIFIER, buildNotification(next.activity));
            }
        });
    }

    private synchronized void updateActivityStatus() {
        String activity;
        String client = clientName != null ? clientName : "a device";
        if (playback != null) {
            activity = getString(R.string.cast_direct);
        } else if (mirrorReconnecting) {
            activity = getString(R.string.cast_reconnecting);
        } else if (mirroring && audioPlaying) {
            activity = "Mirroring " + client + " with sound";
        } else if (mirroring) {
            activity = "Mirroring " + client;
        } else if (audioPlaying) {
            activity = "Playing audio from " + client;
        } else if (photoShowing) {
            activity = "Showing a photo";
        } else if (clientName != null) {
            activity = "Connected to " + client;
        } else {
            activity = "Ready";
        }
        Status current = status;
        publishStatus(current.advertising, current.name, current.address, activity);

        boolean streaming = mirroring || audioPlaying || playback != null;
        if (streaming && !wakeLock.isHeld()) {
            wakeLock.acquire();
        } else if (!streaming && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent().setClassName(this, "app.flux.live.MainActivity"),
                PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
        return builder.setContentTitle(getString(R.string.notification_title))
                .setContentText(text)
                .setSmallIcon(R.drawable.notification_icon)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    // ------------------------------------------------------------------ display

    private void showDisplay() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Intent intent = new Intent(ReceiverService.this, DisplayActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                if (!DisplayActivity.refreshMedia()) startActivity(intent);
            }
        });
    }

    private void closeDisplayIfIdle() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!displayActive()) {
                    DisplayActivity.closeIfOpen();
                } else {
                    DisplayActivity.refreshMedia();
                }
            }
        });
    }

    // ------------------------------------------------------------------ ReceiverListener

    @Override
    public void onClientConnected(String name, String model) {
        clientName = name;
        updateActivityStatus();
    }

    @Override
    public void onClientDisconnected() {
        clientName = null;
        mirroring = false;
        audioPlaying = false;
        photoShowing = false;
        photo = null;
        videoRenderer.reset();
        audioRenderer.stop();
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    @Override
    public void onMirroringStarted() {
        cancelMirrorGrace();
        initialDrops = videoRenderer.droppedFrames();
        mirrorStatistics.reset();
        mirroring = true;
        photoShowing = false;
        photo = null;
        videoRenderer.reset();
        updateActivityStatus();
        Runnable hook = mirroringStartedHook;
        if (hook != null) mainHandler.post(hook);
        mainHandler.post(DisplayActivity::resetAutoCrop);
        showDisplay();
    }

    @Override
    public void onMirroringStopped() {
        cancelMirrorGrace();
        mirroring = false;
        videoRenderer.reset();
        if (!audioPlaying) audioRenderer.stop();
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    @Override
    public void onMirroringInterrupted() {
        if (!mirroring) return;
        mirroring = false;
        mirrorReconnecting = true;
        videoRenderer.reset();
        mainHandler.removeCallbacks(reconnectExpired);
        mainHandler.postDelayed(reconnectExpired, 8000);
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    private void cancelMirrorGrace() {
        mirrorReconnecting = false;
        mainHandler.removeCallbacks(reconnectExpired);
    }

    @Override
    public void onPlaybackStarted(VideoPlayback video) {
        playback = video;
        cancelMirrorGrace();
        photo = null;
        photoShowing = false;
        mainHandler.post(() -> {
            if (playback != video) return;
            DisplayActivity.resetAutoCrop();
            DisplayActivity.updateVideoSize(0, 0);
            routeVideoSurface();
            directPlayer.start(video);
            showDisplay();
        });
        updateActivityStatus();
    }

    @Override
    public void onPlaybackStopped(VideoPlayback video) {
        if (playback != video) return;
        playback = null;
        mainHandler.post(() -> {
            directPlayer.stop(video);
            if (playback == null) routeVideoSurface();
        });
        updateActivityStatus();
        closeDisplayIfIdle();
    }

    @Override
    public void onPlaybackRate(VideoPlayback video, boolean playing) {
        mainHandler.post(() -> {
            if (playback == video) directPlayer.setPlaying(video, playing);
        });
    }

    @Override
    public void onPlaybackSeek(VideoPlayback video, long positionMs) {
        mainHandler.post(() -> {
            if (playback == video) directPlayer.seek(video, positionMs, false);
        });
    }

    @Override
    public VideoPlayback.State playbackState(VideoPlayback video) {
        DirectVideoPlayer.Snapshot state = directPlayer.snapshot();
        return state.video == video ? state.state : VideoPlayback.State.IDLE;
    }

    @Override
    public void onVideoParameters(byte[] sequenceParameterSet, byte[] pictureParameterSet, int width, int height) {
        videoRenderer.onParameters(sequenceParameterSet, pictureParameterSet, width, height);
    }

    @Override
    public void onVideoFrame(byte[] accessUnit, long timestampNanoseconds, boolean keyFrame) {
        mirrorStatistics.frame(accessUnit.length);
        videoRenderer.onFrame(accessUnit, timestampNanoseconds, keyFrame);
    }

    @Override
    public void onAudioStarted(int compressionType, int samplesPerFrame, boolean screenAudio) {
        audioPlaying = true;
        audioRenderer.start(compressionType, samplesPerFrame, screenAudio);
        updateActivityStatus();
    }

    @Override
    public void onAudioFrame(byte[] frame, long rtpTimestamp) {
        audioRenderer.onFrame(frame);
    }

    @Override
    public void onAudioFlush() {
        audioRenderer.flush();
    }

    @Override
    public void onAudioStopped() {
        audioPlaying = false;
        if (mirrorReconnecting && !mirroring) {
            cancelMirrorGrace();
            closeDisplayIfIdle();
        }
        // Keep the renderer warm while mirroring: the next swipe re-setups audio within
        // a second, and recreating the decoder each time makes the picture jump.
        if (!mirroring) audioRenderer.stop();
        updateActivityStatus();
    }

    @Override
    public void onVolume(float decibels) {
        ReceiverLog.i(TAG, "Volume " + decibels + " dB");
        audioRenderer.setVolume(decibels);
    }

    @Override
    public void onPhoto(byte[] image) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / (options.inSampleSize * 2) >= 1920 || bounds.outHeight / (options.inSampleSize * 2) >= 1080) {
            options.inSampleSize *= 2;
        }
        Bitmap decoded = BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (decoded == null) {
            ReceiverLog.w(TAG, "Could not decode a photo of " + image.length + " bytes");
            return;
        }
        ReceiverLog.i(TAG, "Photo " + decoded.getWidth() + "x" + decoded.getHeight());
        photo = decoded;
        photoShowing = true;
        updateActivityStatus();
        showDisplay();
    }

    @Override
    public void onPhotoStopped() {
        photoShowing = false;
        photo = null;
        updateActivityStatus();
        closeDisplayIfIdle();
    }
}
