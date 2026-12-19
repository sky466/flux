package app.flux.live;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;

public class MainActivity extends Activity
        implements PushServer.Callback, DlnaReceiver.Callback {
    private static final String PREFS = "tvlive";
    private static final int OVERLAY_MS = 6000;
    private static final int PAGE_HOME = 0;
    private static final int PAGE_PLAYER = 1;
    private static final int PAGE_SETTINGS = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Channel> channels = new ArrayList<Channel>();

    private int page = PAGE_HOME;
    private int settingsReturnPage = PAGE_HOME;

    // Player page
    private FrameLayout playerPage;
    private SurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
    private boolean surfaceReady;
    private LinearLayout topBar;
    private TextView titleView;
    private TextView subView;
    private LinearLayout bottomBox;
    private Button pauseButton;
    private LinearLayout listPanel;
    private TextView listHeader;
    private ListView listView;
    private ChannelAdapter listAdapter;
    private LinearLayout centerBox;
    private ProgressBar progressBar;
    private TextView centerText;
    private Button retryButton;
    private TextView bitrateView;

    // Home page
    private LinearLayout homePage;
    private GridView gridView;
    private String groupFilter = "__history";
    private final java.util.List<Integer> visibleIndices =
            new java.util.ArrayList<Integer>();
    private LinearLayout filterRow;
    private Button homeSettingsBtn;
    private Button homeLiveTab;
    private Button homeLibraryTab;
    private EditText homeSearchBox;
    private LinearLayout playerFilterRow;
    private LinearLayout controlBar;
    private android.widget.SeekBar seekBar;
    private String filterTabsSignature;
    private GridAdapter gridAdapter;
    private TextView homeAddr;
    private ImageView homeQr;
    private TextView homeEmpty;
    private TextView homeClock;

    // Settings page
    private LinearLayout settingsPage;
    private ListView settingsList;
    private SettingsAdapter settingsAdapter;
    private int settingsSelected;
    private boolean lightMode;
    private String searchText = "";
    private String lastPlayName;
    private final java.util.Set<Integer> triedBackups =
            new java.util.HashSet<Integer>();
    private final List<String> settingRows = new ArrayList<String>();

    private IjkMediaPlayer player;
    private android.media.MediaPlayer nativePlayer;
    private boolean videoRendering;
    private boolean useHardThisRound;
    private int attemptStage; // 0 ijk硬解 1 ijk软解 2 系统播放器 3 http重试
    private int[] stageSeq = new int[]{0, 1, 2};
    private int stagePos;
    private String lastErrorDetail = "";
    private volatile boolean healthRunning;
    private volatile int healthAlive;
    private volatile int healthDead;
    private volatile int healthDone;
    private final java.util.Map<Integer, Long> healthMs =
            new java.util.concurrent.ConcurrentHashMap<Integer, Long>();
    private int currentIndex = -1;
    private int playToken;
    private boolean prepared;
    private int liveReconnects;
    private long preparedAt;
    private int endedReconnects;
    private final java.util.Set<String> huyaTriedHosts =
            new java.util.HashSet<String>();
    private boolean hardDecode = true;
    private boolean hardNoFrame; // 本机硬解有声无画，记住后不再试硬解
    private boolean showBitrate = true;
    private boolean autoPlay;
    private int aspectMode; // 0原始 1铺满 2拉伸
    private int sleepMinutes;
    private DlnaReceiver dlnaReceiver;
    private final Runnable sleepTimer = new Runnable() {
        public void run() {
            playerPause();
            statusText = "定时关闭";
            goHome();
            showToast("定时关闭");
        }
    };
    private boolean triedPlaylistFallback;
    private int videoW, videoH;
    private volatile String statusText = "未播放";
    private boolean resumed;
    private Runnable pendingPush;
    private boolean wasPlayingBeforePause;
    private PushServer pushServer;
    private HlsRelay hlsRelay;
    private Toast toast;
    private String numberBuffer = "";
    private float volumeAccum;
    private final Runnable numberJump = new Runnable() {
        public void run() {
            if (numberBuffer.length() == 0) return;
            try {
                int n = Integer.parseInt(numberBuffer);
                if (n >= 1 && n <= channels.size()) playIndex(n - 1);
                else showToast("没有第 " + n + " 个频道");
            } catch (Exception ignored) {
            }
            numberBuffer = "";
        }
    };
    private final Runnable bitrateTick = new Runnable() {
        public void run() {
            updateBitrate();
            savePosition();
            if (seekBar != null && hasPlayer()) {
                long duration = player != null ? player.getDuration()
                        : nativePlayer.getDuration();
                long pos = player != null ? player.getCurrentPosition()
                        : nativePlayer.getCurrentPosition();
                seekBar.setVisibility(duration > 0 ? View.VISIBLE : View.GONE);
                if (duration > 0) {
                    seekBar.setProgress((int) (pos * 1000 / duration));
                }
            }
            handler.postDelayed(this, 1000);
        }
    };
    private final Runnable hideOverlay = new Runnable() {
        public void run() {
            if (controlBar != null && getCurrentFocus() != null
                    && getCurrentFocus().getParent() == controlBar) {
                lastNavIndex = controlBar.indexOfChild(getCurrentFocus());
            }
            topBar.setVisibility(View.GONE);
            bottomBox.setVisibility(View.GONE);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        installCrashHandler();
        try {
            loadPrefs();
        } catch (Throwable t) {
            channels.clear();
        }
        buildUi();
        applyTheme();

        try {
            IjkMediaPlayer.loadLibrariesOnce(null);
        } catch (Throwable t) {
            showToast("播放器内核加载失败：" + t.getMessage());
        }

        PushServer.VERSION = appVersion();
        pushServer = new PushServer(this);
        if (!pushServer.start()) {
            showToast("推送服务启动失败，端口 " + PushServer.PORT + " 被占用");
        }
        try {
            dlnaReceiver = new DlnaReceiver(this);
            dlnaReceiver.start();
        } catch (Throwable ignored) {
        }
        try {
            io.github.airplayreceiver.android.ReceiverService.mirroringStartedHook = new Runnable() {
                public void run() {
                    if (hasPlayer()) playerPause();
                }
            };
            io.github.airplayreceiver.android.ReceiverService.start(this);
            KeepAliveService.start(this);
            // 上次推送安装取消/中断留下的安装包，启动时清掉
            UpdateReceiver.cleanupInstallFile(this, true);
        } catch (Throwable ignored) {
        }
        try {
            int vol = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("volume", -1);
            if (vol >= 0) {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
            }
        } catch (Throwable ignored) {
        }
        new Thread(new Runnable() {
            public void run() { HuyaSigner.syncTime(); }
        }).start();
        showPage(PAGE_HOME);
        if (getIntent() != null
                && getIntent().getBooleanExtra("openSettings", false)) {
            openSettings();
        }
        showLastCrashIfAny();
        handler.postDelayed(new Runnable() {
            public void run() {
                handler.postDelayed(this, 30L * 60 * 1000);
            }
        }, 30L * 60 * 1000);
        if (autoPlay && currentIndex >= 0 && currentIndex < channels.size()) {
            final int idx = currentIndex;
            handler.postDelayed(new Runnable() {
                public void run() { playIndex(idx); }
            }, 600);
        }
    }

    // ------------------------------------------------------------------ UI build

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** Strong focus highlight so remote selection is obvious on TV. */
    private StateListDrawable focusSelector() {
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0x591565C0);
        focused.setStroke(dp(3), Color.WHITE);
        focused.setCornerRadius(dp(6));
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(0x730D47A1);
        pressed.setStroke(dp(3), 0xFF4FC3F7);
        pressed.setCornerRadius(dp(6));
        GradientDrawable selected = new GradientDrawable();
        selected.setColor(0x4037474F);
        selected.setStroke(dp(2), 0xFF4FC3F7);
        selected.setCornerRadius(dp(6));
        StateListDrawable sel = new StateListDrawable();
        sel.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sel.addState(new int[]{android.R.attr.state_focused}, focused);
        sel.addState(new int[]{android.R.attr.state_selected}, selected);
        sel.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        return sel;
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private Button touchButton(String label, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(17);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xCC2A2A2A);
        b.setFocusable(true);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean hasFocus) {
                GradientDrawable d = new GradientDrawable();
                d.setColor(hasFocus ? 0xFF1976D2 : 0xCC2A2A2A);
                if (hasFocus) d.setStroke(dp(4), Color.WHITE);
                d.setCornerRadius(dp(6));
                v.setBackgroundDrawable(d);
                if (hasFocus) {
                    showOverlayTemporarily();
                    if (controlBar != null
                            && v.getParent() == controlBar) {
                        lastNavIndex = controlBar.indexOfChild(v);
                        getSharedPreferences("flux", MODE_PRIVATE).edit()
                                .putInt("lastNavIndex", lastNavIndex).apply();
                    }
                }
            }
        });
        b.setPadding(dp(8), dp(12), dp(8), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(5);
        lp.rightMargin = dp(5);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { action.run(); }
        });
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        buildPlayerPage();
        buildHomePage();
        buildSettingsPage();
        root.addView(playerPage);
        root.addView(homePage);
        root.addView(settingsPage);
        setContentView(root);
    }

    private void buildPlayerPage() {
        playerPage = new FrameLayout(this);
        playerPage.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        surfaceView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                surfaceReady = true;
                if (player != null) player.setSurface(holder.getSurface());
                else if (nativePlayer != null) nativePlayer.setSurface(holder.getSurface());
            }
            public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
                layoutSurface();
            }
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
                if (player != null) {
                    try { player.setSurface(null); } catch (Exception ignored) {}
                }
                if (nativePlayer != null) {
                    try { nativePlayer.setSurface(null); } catch (Exception ignored) {}
                }
            }
        });
        playerPage.addView(surfaceView);

        // Channel list panel
        listPanel = new LinearLayout(this);
        listPanel.setOrientation(LinearLayout.VERTICAL);
        listPanel.setBackgroundColor(0xD9111111);
        listPanel.setLayoutParams(new FrameLayout.LayoutParams(
                listPanelWidth(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.LEFT));
        listHeader = text("保存的链接", 21, Color.WHITE);
        listHeader.setPadding(dp(18), dp(14), dp(18), dp(6));
        listPanel.addView(listHeader);
        playerFilterRow = new LinearLayout(this);
        playerFilterRow.setOrientation(LinearLayout.HORIZONTAL);
        playerFilterRow.setPadding(dp(12), dp(4), dp(12), dp(8));
        listPanel.addView(playerFilterRow);
        listView = new ListView(this);
        listView.setBackgroundColor(Color.TRANSPARENT);
        listView.setCacheColorHint(Color.TRANSPARENT);
        listView.setDivider(new ColorDrawable(0x33FFFFFF));
        listView.setDividerHeight(1);
        listView.setSelector(focusSelector());
        listView.setDrawSelectorOnTop(true);
        listView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        listView.setFocusable(true);
        listAdapter = new ChannelAdapter();
        listView.setAdapter(listAdapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                hideList();
                if (position < visibleIndices.size()) {
                    playIndex(visibleIndices.get(position));
                }
            }
        });
        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < visibleIndices.size()) {
                    showEditDialog(visibleIndices.get(position));
                }
                return true;
            }
        });
        listPanel.addView(listView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        listPanel.setVisibility(View.GONE);
        playerPage.addView(listPanel);

        // Top overlay
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setBackgroundColor(0xAA000000);
        topBar.setPadding(dp(22), dp(12), dp(22), dp(10));
        topBar.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));
        titleView = text("", 25, Color.WHITE);
        titleView.setSingleLine(true);
        topBar.addView(titleView);
        subView = text("", 15, 0xFFBBBBBB);
        subView.setSingleLine(true);
        topBar.addView(subView);
        playerPage.addView(topBar);

        // Bottom touch controls + hint
        bottomBox = new LinearLayout(this);
        bottomBox.setOrientation(LinearLayout.VERTICAL);
        bottomBox.setBackgroundColor(0xAA000000);
        bottomBox.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));
        controlBar = new LinearLayout(this);
        controlBar.setOrientation(LinearLayout.HORIZONTAL);
        controlBar.setPadding(dp(10), dp(10), dp(10), dp(4));
        controlBar.addView(touchButton("上一台", new Runnable() {
            public void run() { switchChannel(-1); }
        }));
        pauseButton = touchButton("暂停", new Runnable() {
            public void run() { togglePause(); }
        });
        controlBar.addView(pauseButton);
        controlBar.addView(touchButton("下一台", new Runnable() {
            public void run() { switchChannel(1); }
        }));
        controlBar.addView(touchButton("列表", new Runnable() {
            public void run() { if (listVisible()) hideList(); else showList(); }
        }));
        controlBar.addView(touchButton("倍速", new Runnable() {
            public void run() { showSpeedOptions(); }
        }));
        controlBar.addView(touchButton("比例", new Runnable() {
            public void run() { showAspectOptions(); }
        }));
        controlBar.addView(touchButton("定时", new Runnable() {
            public void run() { showSleepOptions(); }
        }));
        controlBar.addView(touchButton("信息", new Runnable() {
            public void run() { showPlaybackInfo(); }
        }));
        controlBar.addView(touchButton("设置", new Runnable() {
            public void run() { openSettings(); }
        }));
        seekBar = new android.widget.SeekBar(this);
        seekBar.setMax(1000);
        seekBar.setOnSeekBarChangeListener(
                new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar bar,
                    int progress, boolean fromUser) {
                if (fromUser && hasPlayer()) {
                    long duration = player != null ? player.getDuration()
                            : nativePlayer.getDuration();
                    if (duration > 0) {
                        long target = duration * progress / 1000;
                        if (player != null) player.seekTo(target);
                        else nativePlayer.seekTo((int) target);
                    }
                }
            }
            public void onStartTrackingTouch(android.widget.SeekBar bar) { }
            public void onStopTrackingTouch(android.widget.SeekBar bar) { }
        });
        bottomBox.addView(seekBar);
        bottomBox.addView(controlBar);
        playerPage.addView(bottomBox);

        // Touch gestures on the video area
        final GestureDetector gestures = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
            public boolean onDown(MotionEvent e) { return true; }
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listVisible()) {
                    hideList();
                    showOverlayTemporarily();
                } else if (topBar.getVisibility() == View.VISIBLE) {
                    handler.removeCallbacks(hideOverlay);
                    hideOverlay.run();
                } else {
                    showOverlayTemporarily();
                }
                return true;
            }
            public boolean onDoubleTap(MotionEvent e) {
                togglePause();
                return true;
            }
            public boolean onFling(MotionEvent e1, MotionEvent e2,
                    float velocityX, float velocityY) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > dp(90) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    switchChannel(dx < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
            public boolean onScroll(MotionEvent e1, MotionEvent e2,
                    float distanceX, float distanceY) {
                int screenW = getResources().getDisplayMetrics().widthPixels;
                if (e1 != null && e1.getX() > screenW * 2 / 3
                        && Math.abs(distanceY) > Math.abs(distanceX)) {
                    volumeAccum += distanceY;
                    AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    while (volumeAccum > dp(36)) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                        volumeAccum -= dp(36);
                    }
                    while (volumeAccum < -dp(36)) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                        volumeAccum += dp(36);
                    }
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putInt("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC))
                            .apply();
                    return true;
                }
                return false;
            }
        });
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private boolean edgeSwipe;
            public boolean onTouch(View v, MotionEvent event) {
                int screenW = getResources().getDisplayMetrics().widthPixels;
                int edge = dp(28);
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    edgeSwipe = downX < edge || downX > screenW - edge;
                }
                if (edgeSwipe) {
                    // Left/right edge swipe = back to desktop, like system gesture nav.
                    // Don't feed it to channel-switch gestures.
                    if (event.getAction() == MotionEvent.ACTION_UP) {
                        float dx = event.getX() - downX;
                        boolean inward = (downX < edge && dx > dp(60))
                                || (downX > screenW - edge && dx < -dp(60));
                        edgeSwipe = false;
                        if (inward) goHome();
                    }
                    return true;
                }
                gestures.onTouchEvent(event);
                return true;
            }
        });

        // Center loading / error
        centerBox = new LinearLayout(this);
        centerBox.setOrientation(LinearLayout.VERTICAL);
        centerBox.setGravity(Gravity.CENTER);
        centerBox.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        progressBar = new ProgressBar(this);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbLp.gravity = Gravity.CENTER_HORIZONTAL;
        progressBar.setLayoutParams(pbLp);
        centerBox.addView(progressBar);
        centerText = text("", 18, Color.WHITE);
        centerText.setGravity(Gravity.CENTER);
        centerText.setPadding(dp(24), dp(14), dp(24), dp(12));
        centerText.setBackgroundColor(0xAA000000);
        centerBox.addView(centerText);
        retryButton = new Button(this);
        retryButton.setText("重试");
        retryButton.setTextSize(18);
        retryButton.setTextColor(Color.WHITE);
        retryButton.setBackgroundColor(0xFF1565C0);
        retryButton.setPadding(dp(36), dp(12), dp(36), dp(12));
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rbLp.gravity = Gravity.CENTER_HORIZONTAL;
        rbLp.topMargin = dp(14);
        retryButton.setLayoutParams(rbLp);
        retryButton.setVisibility(View.GONE);
        retryButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (currentIndex >= 0) {
                    triedBackups.clear();
                    playIndex(currentIndex);
                }
            }
        });
        centerBox.addView(retryButton);
        centerBox.setVisibility(View.GONE);
        playerPage.addView(centerBox);

        bitrateView = text("", 15, Color.WHITE);
        bitrateView.setBackgroundColor(0x66000000);
        bitrateView.setPadding(dp(10), dp(5), dp(10), dp(5));
        FrameLayout.LayoutParams brLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT);
        brLp.topMargin = dp(14);
        brLp.rightMargin = dp(16);
        bitrateView.setLayoutParams(brLp);
        bitrateView.setVisibility(View.GONE);
        playerPage.addView(bitrateView);

    }

    /** 一级页签按钮（直播/影音库/最近播放），焦点样式与分组页签一致 */
    private Button sectionTab(String label, boolean active, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(20);
        b.setFocusable(true);
        b.setPadding(dp(26), dp(10), dp(26), dp(10));
        final boolean isActive = active;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? 0xFF1565C0 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
        bg.setCornerRadius(dp(8));
        b.setBackgroundDrawable(bg);
        b.setTextColor(lightMode && !active ? 0xFF1A1A1A : Color.WHITE);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean hasFocus) {
                GradientDrawable d = new GradientDrawable();
                d.setColor(hasFocus ? 0xFF1976D2
                        : isActive ? 0xFF1565C0 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
                if (hasFocus) d.setStroke(dp(4), Color.WHITE);
                d.setCornerRadius(dp(8));
                v.setBackgroundDrawable(d);
            }
        });
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { action.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private final Runnable homeOkLongPress = new Runnable() {
        public void run() {
            okLongFired = true;
            showToast("长按已触发");
            int pos = gridView.getSelectedItemPosition();
            if (pos < 0) pos = gridView.getCheckedItemPosition();
            if (pos < 0 && !visibleIndices.isEmpty()) pos = 0;
            if (pos >= 0 && pos < visibleIndices.size()) {
                showEditDialog(visibleIndices.get(pos));
            }
        }
    };

    private View filterChild(int idx) {
        if (filterRow == null || filterRow.getChildCount() == 0) return homeSearchBox;
        if (idx >= filterRow.getChildCount()) idx = filterRow.getChildCount() - 1;
        return filterRow.getChildAt(idx);
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private void buildHomePage() {
        homePage = new LinearLayout(this);
        homePage.setOrientation(LinearLayout.VERTICAL);
        homePage.setBackgroundColor(0xFF101418);
        homePage.setPadding(dp(24), dp(20), dp(24), dp(16));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("Flux", 32, Color.WHITE);
        header.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        homeClock = text("", 24, 0xFFCCCCCC);
        homeClock.setPadding(0, 0, dp(20), 0);
        header.addView(homeClock);
        Button settingsBtn = new Button(this);
        homeSettingsBtn = settingsBtn;
        settingsBtn.setText("设置");
        settingsBtn.setTextSize(18);
        settingsBtn.setTextColor(Color.WHITE);
        settingsBtn.setBackgroundColor(lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
        settingsBtn.setPadding(dp(22), dp(10), dp(22), dp(10));
        settingsBtn.setId(0x7f010010);
        settingsBtn.setNextFocusDownId(0x7f010011);
        settingsBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openSettings(); }
        });
        header.addView(settingsBtn);
        homePage.addView(header);

        // 一级页签：直播 / 影音库（最近播放在下方分组里）
        LinearLayout sectionTabs = new LinearLayout(this);
        sectionTabs.setOrientation(LinearLayout.HORIZONTAL);
        sectionTabs.setPadding(0, dp(16), 0, 0);
        Button liveTab = sectionTab("直播", true, new Runnable() {
            public void run() {
                groupFilter = null;
                refreshHome();
            }
        });
        homeLiveTab = liveTab;
        liveTab.setId(0x7f010011);
        liveTab.setNextFocusUpId(0x7f010010);
        liveTab.setNextFocusDownId(0x7f010013);
        sectionTabs.addView(liveTab);
        Button libraryTab = sectionTab("影音库", false, new Runnable() {
            public void run() {
                try {
                    // 反射启动：影音库在后编译的包里，避免编译期依赖
                    startActivity(new Intent(MainActivity.this,
                            Class.forName("app.flux.live.lumo.LibraryActivity")));
                    overridePendingTransition(0, 0);
                } catch (Throwable t) {
                    showToast("影音库打开失败：" + t.getMessage());
                }
            }
        });
        homeLibraryTab = libraryTab;
        libraryTab.setId(0x7f010012);
        libraryTab.setNextFocusUpId(0x7f010010);
        libraryTab.setNextFocusDownId(0x7f010013);
        sectionTabs.addView(libraryTab);
        homePage.addView(sectionTabs);

        LinearLayout pushRow = new LinearLayout(this);
        pushRow.setOrientation(LinearLayout.HORIZONTAL);
        pushRow.setGravity(Gravity.CENTER_VERTICAL);
        pushRow.setPadding(0, dp(14), 0, dp(6));
        LinearLayout pushTexts = new LinearLayout(this);
        pushTexts.setOrientation(LinearLayout.VERTICAL);
        TextView pushTip = text("手机扫码推送", 17, 0xFFCCCCCC);
        pushTexts.addView(pushTip);
        homeAddr = text("", 22, 0xFF4FC3F7);
        homeAddr.setPadding(0, dp(6), 0, 0);
        pushTexts.addView(homeAddr);
        pushRow.addView(pushTexts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        homeQr = new ImageView(this);
        int qrPx = dp(150);
        homeQr.setLayoutParams(new LinearLayout.LayoutParams(qrPx, qrPx));
        homeQr.setBackgroundColor(Color.WHITE);
        homeQr.setPadding(dp(6), dp(6), dp(6), dp(6));
        pushRow.addView(homeQr);
        homePage.addView(pushRow);

        filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setPadding(0, dp(12), 0, 0);
        homePage.addView(filterRow);
        final EditText searchBox = new EditText(this);
        homeSearchBox = searchBox;
        searchBox.setId(0x7f010014);
        searchBox.setFocusable(true);
        searchBox.setNextFocusUpId(0x7f010013);
        searchBox.setNextFocusDownId(0x7f010001);
        searchBox.setHint("搜索链接");
        styleEditText(searchBox);
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(10);
        searchBox.setLayoutParams(searchLp);
        searchBox.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence cs, int a, int b, int c) {}
            public void onTextChanged(CharSequence cs, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable e) {
                searchText = e.toString().trim();
                refreshHome();
            }
        });
        homePage.addView(searchBox);


        homeEmpty = text("暂无链接", 19, 0xFF888888);
        homeEmpty.setGravity(Gravity.CENTER);
        homeEmpty.setPadding(0, dp(40), 0, dp(40));
        homePage.addView(homeEmpty);

        gridView = new GridView(this);
        gridView.setNumColumns(gridColumns());
        gridView.setHorizontalSpacing(dp(14));
        gridView.setVerticalSpacing(dp(14));
        gridView.setSelector(focusSelector());
        gridView.setDrawSelectorOnTop(true);
        gridView.setFocusable(true);
        gridView.setLongClickable(true);
        gridView.setId(0x7f010001);
        gridView.setNextFocusUpId(0x7f010014);
        gridAdapter = new GridAdapter();
        gridView.setAdapter(gridAdapter);
        gridView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < visibleIndices.size()) {
                    playIndex(visibleIndices.get(position));
                }
            }
        });
        gridView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < visibleIndices.size()) {
                    showEditDialog(visibleIndices.get(position));
                }
                return true;
            }
        });
        homePage.addView(gridView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void buildSettingsPage() {
        settingsPage = new LinearLayout(this);
        settingsPage.setOrientation(LinearLayout.VERTICAL);
        settingsPage.setBackgroundColor(0xFF101418);
        settingsPage.setPadding(dp(24), dp(20), dp(24), dp(16));
        TextView title = text("设置", 30, Color.WHITE);
        settingsPage.addView(title);
        settingsList = new ListView(this);
        settingsList.setBackgroundColor(Color.TRANSPARENT);
        settingsList.setCacheColorHint(Color.TRANSPARENT);
        settingsList.setDivider(new ColorDrawable(0x33FFFFFF));
        settingsList.setDividerHeight(1);
        settingsList.setSelector(focusSelector());
        settingsList.setDrawSelectorOnTop(true);
        settingsList.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        settingsList.setItemsCanFocus(false);
        settingsAdapter = new SettingsAdapter();
        settingsList.setAdapter(settingsAdapter);
        settingsList.setOnKeyListener(new View.OnKeyListener() {
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                            && settingsSelected < settingRows.size() - 1) {
                        settingsSelected++;
                        settingsAdapter.notifyDataSetChanged();
                    } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP
                            && settingsSelected > 0) {
                        settingsSelected--;
                        settingsAdapter.notifyDataSetChanged();
                    }
                }
                return false;
            }
        });
        settingsList.setOnItemSelectedListener(
                new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view,
                    int position, long id) {
                settingsSelected = position;
                settingsAdapter.notifyDataSetChanged();
            }
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        settingsList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                onSettingClicked(position);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = dp(16);
        settingsPage.addView(settingsList, lp);
    }

    private int gridColumns() {
        int widthDp = (int) (getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        int cols = widthDp / 230;
        if (cols < 2) cols = 2;
        if (cols > 5) cols = 5;
        return cols;
    }

    private int listPanelWidth() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        return screenW > screenH ? (int) (screenW * 0.42f) : (int) (screenW * 0.85f);
    }

    // ------------------------------------------------------------------ pages

    private void showPage(int p) {
        page = p;
        homePage.setVisibility(p == PAGE_HOME ? View.VISIBLE : View.GONE);
        playerPage.setVisibility(p == PAGE_PLAYER ? View.VISIBLE : View.GONE);
        settingsPage.setVisibility(p == PAGE_SETTINGS ? View.VISIBLE : View.GONE);
        if (p == PAGE_HOME) {
            refreshHome();
            if (channels.size() > 0
                    && gridView.getVisibility() == View.VISIBLE) {
                gridView.requestFocus();
            }
            View f = getCurrentFocus();
            if (f == null || f.getVisibility() != View.VISIBLE) {
                if (homeLiveTab != null) homeLiveTab.requestFocus();
            }
        } else if (p == PAGE_SETTINGS) {
            refreshSettings();
            settingsList.requestFocus();
            settingsList.setSelection(settingsSelected);
            settingsAdapter.notifyDataSetChanged();
        }
    }

    private void goHome() {
        handler.removeCallbacks(bitrateTick);
        bitrateView.setVisibility(View.GONE);
        if (playerIsPlaying()) playerPause();
        statusText = "未播放";
        showPage(PAGE_HOME);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("openSettings", false)) {
            openSettings();
        }
    }

    private void openSettings() {
        if (page != PAGE_SETTINGS) settingsReturnPage = page;
        showPage(PAGE_SETTINGS);
    }


    private java.util.List<String> groupNames() {
        java.util.List<String> names = new java.util.ArrayList<String>();
        String saved = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString("groups", "");
        if (saved.length() > 0) {
            for (String g : saved.split("\n")) {
                if (g.length() > 0 && !names.contains(g)) names.add(g);
            }
        }
        for (Channel c : channels) {
            String g = c.group == null ? "" : c.group;
            if (g.length() > 0 && !names.contains(g)) names.add(g);
        }
        return names;
    }

    private void saveGroupNames(java.util.List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String g : names) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(g);
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("groups", sb.toString()).commit();
    }


    private void applyTheme() {
        int bg = lightMode ? 0xFFE8ECF1 : 0xFF101418;
        if (homePage != null) {
            homePage.setBackgroundColor(bg);
            recolorText(homePage);
        }
        if (settingsPage != null) {
            settingsPage.setBackgroundColor(bg);
            recolorText(settingsPage);
        }
        filterTabsSignature = null;
        if (gridAdapter != null) gridAdapter.notifyDataSetChanged();
        if (settingsAdapter != null) settingsAdapter.notifyDataSetChanged();
    }

    private void recolorText(View view) {
        if (view instanceof EditText) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(lightMode ? 0xFFFFFFFF : 0xFF1E242B);
            bg.setStroke(dp(2), 0xFF4FC3F7);
            bg.setCornerRadius(dp(8));
            view.setBackgroundDrawable(bg);
            ((EditText) view).setTextColor(
                    lightMode ? 0xFF1A1A1A : Color.WHITE);
            ((EditText) view).setHintTextColor(0xFF888888);
        }
        if (view instanceof Button) {
            Button b = (Button) view;
            if (lightMode) {
                b.setBackgroundColor(0xFFE3E8EF);
                b.setTextColor(0xFF1A1A1A);
            } else {
                b.setBackgroundColor(0xFF2A2A2A);
                b.setTextColor(Color.WHITE);
            }
        }
        if (view instanceof TextView && !(view instanceof Button)) {
            TextView t = (TextView) view;
            int color = t.getCurrentTextColor();
            if (lightMode && (color == Color.WHITE || color == 0xFFCCCCCC)) {
                t.setTextColor(0xFF1A1A1A);
            } else if (!lightMode && color == 0xFF1A1A1A) {
                t.setTextColor(Color.WHITE);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                recolorText(group.getChildAt(i));
            }
        }
    }

    private void rebuildFilterTabs() {
        if (filterRow == null) return;
        String signature = groupNames().toString() + "|" + groupFilter;
        if (signature.equals(filterTabsSignature)
                && filterRow.getChildCount() > 0) {
            return;
        }
        filterTabsSignature = signature;
        filterRow.removeAllViews();
        java.util.List<String> tabs = new java.util.ArrayList<String>();
        tabs.add(null);
        tabs.add("__history");
        tabs.addAll(groupNames());
        boolean firstTab = true;
        for (final String tab : tabs) {
            Button b = new Button(this);
            if (firstTab) { b.setId(0x7f010013); firstTab = false; }
            b.setNextFocusDownId(0x7f010014);
            b.setNextFocusUpId(0x7f010011);
            b.setText(tab == null ? "全部" : "__history".equals(tab) ? "最近播放" : tab);
            b.setTextSize(17);
            b.setFocusable(true);
            b.setPadding(dp(20), dp(8), dp(20), dp(8));
            boolean active = groupFilter == null ? tab == null
                    : groupFilter.equals(tab);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF1565C0 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
            bg.setCornerRadius(dp(6));
            GradientDrawable focusBg = new GradientDrawable();
            focusBg.setColor(active ? 0xFF1976D2 : 0xFF37474F);
            focusBg.setStroke(dp(3), Color.WHITE);
            focusBg.setCornerRadius(dp(6));
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_focused}, focusBg);
            states.addState(new int[]{android.R.attr.state_pressed}, focusBg);
            states.addState(new int[]{}, bg);
            b.setBackgroundDrawable(states);
            b.setTextColor(lightMode && !active ? 0xFF1A1A1A : Color.WHITE);
            final boolean isActive = active;
            b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                public void onFocusChange(View v, boolean hasFocus) {
                    GradientDrawable d = new GradientDrawable();
                    d.setColor(hasFocus ? 0xFF1976D2
                            : isActive ? 0xFF1565C0 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
                    if (hasFocus) d.setStroke(dp(4), Color.WHITE);
                    d.setCornerRadius(dp(6));
                    v.setBackgroundDrawable(d);
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.rightMargin = dp(10);
            b.setLayoutParams(blp);
            final boolean wasActive = active;
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (wasActive && tab != null && !"__history".equals(tab)) {
                        showGroupEditDialog(tab);
                        return;
                    }
                    groupFilter = tab;
                    refreshHome();
                }
            });
            if (tab != null && !"__history".equals(tab)) {
                b.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        showGroupEditDialog(tab);
                        return true;
                    }
                });
            }
            filterRow.addView(b);
        }
        Button add = new Button(this);
        add.setNextFocusDownId(0x7f010014);
        add.setNextFocusUpId(0x7f010011);
        add.setText("+ 分组");
        add.setTextSize(17);
        add.setFocusable(true);
        add.setTextColor(Color.WHITE);
        add.setBackgroundColor(lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
        add.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean hasFocus) {
                GradientDrawable d = new GradientDrawable();
                d.setColor(hasFocus ? 0xFF1976D2 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
                if (hasFocus) d.setStroke(dp(4), Color.WHITE);
                d.setCornerRadius(dp(6));
                v.setBackgroundDrawable(d);
            }
        });
        add.setPadding(dp(20), dp(8), dp(20), dp(8));
        add.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showAddGroupDialog(); }
        });
        filterRow.addView(add);
    }


    private void styleEditText(EditText input) {
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xFF888888);
        input.setTextSize(18);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1E242B);
        bg.setStroke(dp(2), 0xFF4FC3F7);
        bg.setCornerRadius(dp(8));
        input.setBackgroundDrawable(bg);
    }

    private void styleDialog(AlertDialog dialog) {
        try {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF161C22);
            bg.setStroke(dp(1), 0xFF37474F);
            bg.setCornerRadius(dp(14));
            dialog.getWindow().setBackgroundDrawable(bg);
        } catch (Exception ignored) {
        }
    }

    private void showAddGroupDialog() {
        final EditText input = new EditText(this);
        styleEditText(input);
        input.setHint("分组名");
        new AlertDialog.Builder(this)
                .setTitle("新建分组")
                .setView(input)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String name = input.getText().toString().trim();
                        if (name.length() == 0) return;
                        java.util.List<String> names = groupNames();
                        if (!names.contains(name)) names.add(name);
                        saveGroupNames(names);
                        groupFilter = name;
                        refreshHome();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGroupEditDialog(final String group) {
        new AlertDialog.Builder(this)
                .setTitle(group)
                .setItems(new String[]{"重命名分组", "删除分组"},
                        new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            final EditText input = new EditText(MainActivity.this);
                            styleEditText(input);
                            input.setText(group);
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("重命名分组")
                                    .setView(input)
                                    .setPositiveButton("确定",
                                            new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface dd, int ww) {
                                            String name = input.getText()
                                                    .toString().trim();
                                            if (name.length() == 0) return;
                                            for (Channel c : channels) {
                                                if (group.equals(c.group)) {
                                                    c.group = name;
                                                }
                                            }
                                            java.util.List<String> names = groupNames();
                                            names.remove(group);
                                            if (!names.contains(name)) names.add(name);
                                            saveGroupNames(names);
                                            if (group.equals(groupFilter)) {
                                                groupFilter = name;
                                            }
                                            savePrefs();
                                            refreshHome();
                                        }
                                    })
                                    .setNegativeButton("取消", null)
                                    .show();
                        } else {
                            for (Channel c : channels) {
                                if (group.equals(c.group)) c.group = "";
                            }
                            java.util.List<String> names = groupNames();
                            names.remove(group);
                            saveGroupNames(names);
                            if (group.equals(groupFilter)) groupFilter = null;
                            savePrefs();
                            refreshHome();
                            showToast("分组已删除，链接移到全部");
                        }
                    }
                })
                .show();
    }

    private void showMoveToGroupDialog(final int index) {
        final java.util.List<String> names = groupNames();
        final String[] items = new String[names.size() + 2];
        items[0] = "全部";
        for (int i = 0; i < names.size(); i++) items[i + 1] = names.get(i);
        items[items.length - 1] = "+ 新建分组并移动";
        new AlertDialog.Builder(this)
                .setTitle("移动到分组")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == items.length - 1) {
                            final EditText input = new EditText(MainActivity.this);
                            styleEditText(input);
                            input.setHint("分组名");
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("新建分组")
                                    .setView(input)
                                    .setPositiveButton("确定",
                                            new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface dd, int ww) {
                                            String name = input.getText()
                                                    .toString().trim();
                                            if (name.length() == 0) return;
                                            java.util.List<String> ns = groupNames();
                                            if (!ns.contains(name)) ns.add(name);
                                            saveGroupNames(ns);
                                            channels.get(index).group = name;
                                            savePrefs();
                                            notifyChannelsChanged();
                                        }
                                    })
                                    .setNegativeButton("取消", null)
                                    .show();
                        } else {
                            channels.get(index).group =
                                    which == 0 ? "" : names.get(which - 1);
                            savePrefs();
                            notifyChannelsChanged();
                        }
                    }
                })
                .show();
    }


    private void rebuildPlayerFilterTabs() {
        if (playerFilterRow == null) return;
        playerFilterRow.removeAllViews();
        java.util.List<String> tabs = new java.util.ArrayList<String>();
        tabs.add(null);
        tabs.add("__history");
        tabs.addAll(groupNames());
        for (final String tab : tabs) {
            Button b = new Button(this);
            b.setText(tab == null ? "全部" : "__history".equals(tab) ? "最近播放" : tab);
            b.setTextSize(15);
            b.setFocusable(true);
            b.setPadding(dp(14), dp(6), dp(14), dp(6));
            boolean active = groupFilter == null ? tab == null
                    : groupFilter.equals(tab);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? 0xFF1565C0 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
            bg.setCornerRadius(dp(6));
            b.setBackgroundDrawable(bg);
            b.setTextColor(lightMode && !active ? 0xFF1A1A1A : Color.WHITE);
            final boolean isActive = active;
            b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                public void onFocusChange(View v, boolean hasFocus) {
                    GradientDrawable d = new GradientDrawable();
                    d.setColor(hasFocus ? 0xFF1976D2
                            : isActive ? 0xFF1565C0 : lightMode ? 0xFFE3E8EF : 0xFF2A2A2A);
                    if (hasFocus) d.setStroke(dp(4), Color.WHITE);
                    d.setCornerRadius(dp(6));
                    v.setBackgroundDrawable(d);
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.rightMargin = dp(8);
            b.setLayoutParams(blp);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    groupFilter = tab;
                    filterTabsSignature = null;
                    refreshHome();
                    if (listAdapter != null) listAdapter.notifyDataSetChanged();
                }
            });
            playerFilterRow.addView(b);
        }
    }

    private void refreshHome() {
        try {
            refreshHomeInner();
        } catch (Throwable ignored) {
        }
    }

    private void refreshHomeInner() {
        homeClock.setText(new java.text.SimpleDateFormat("HH:mm")
                .format(new java.util.Date()));
        homeAddr.setText(pushAddress());
        String ip = localIp();
        if (ip != null) {
            Bitmap bmp = makeQrBitmap(pushAddress(), dp(150));
            if (bmp != null) homeQr.setImageBitmap(bmp);
            homeQr.setVisibility(View.VISIBLE);
        } else {
            homeQr.setVisibility(View.GONE);
        }
        rebuildFilterTabs();
        rebuildPlayerFilterTabs();
        visibleIndices.clear();
        if (searchText.length() > 0) {
            for (int i = 0; i < channels.size(); i++) visibleIndices.add(i);
        } else if ("__history".equals(groupFilter)) {
            java.util.List<Integer> history = new java.util.ArrayList<Integer>();
            for (int i = 0; i < channels.size(); i++) {
                if (channels.get(i).lastPlayed > 0) history.add(i);
            }
            java.util.Collections.sort(history, new java.util.Comparator<Integer>() {
                public int compare(Integer a, Integer b) {
                    long diff = channels.get(b).lastPlayed
                            - channels.get(a).lastPlayed;
                    return diff > 0 ? 1 : diff < 0 ? -1 : 0;
                }
            });
            visibleIndices.addAll(history);
        } else {
            for (int i = 0; i < channels.size(); i++) {
                String g = channels.get(i).group == null ? "" : channels.get(i).group;
                if (groupFilter == null || groupFilter.equals(g)) {
                    visibleIndices.add(i);
                }
            }
        }
        if (searchText.length() > 0) {
            java.util.Iterator<Integer> it = visibleIndices.iterator();
            while (it.hasNext()) {
                if (!channels.get(it.next()).name.contains(searchText)) {
                    it.remove();
                }
            }
        }
        homeEmpty.setVisibility(visibleIndices.size() == 0 ? View.VISIBLE : View.GONE);
        gridView.setVisibility(visibleIndices.size() == 0 ? View.GONE : View.VISIBLE);
        gridAdapter.notifyDataSetChanged();
    }

    private void refreshSettings() {
        settingRows.clear();
        settingRows.add("硬解：" + (hardDecode ? "开" : "关"));
        settingRows.add("显示码率：" + (showBitrate ? "开" : "关"));
        settingRows.add("开机自动播放：" + (autoPlay ? "开" : "关"));
        settingRows.add("定时关闭：" + (sleepMinutes == 0 ? "关" : sleepMinutes + "分钟"));
        settingRows.add("浅色模式：" + (lightMode ? "开" : "关"));
        settingRows.add("影音库播放引擎：" + libStr("getEngineName"));
        settingRows.add("影音库渲染方式：" + libName("RENDER_NAMES", "getRenderMode"));
        settingRows.add("影音库记忆播放进度：" + (libBool("isResumeEnabled") ? "开" : "关"));
        settingRows.add("影音库长按加速：" + libHoldSpeed());
        settingRows.add("影音库继续观看卡片：" + (libBool("isContinueEnabled") ? "开" : "关"));
        settingRows.add("影音库启动自动连接：" + (libBool("isAutoConnect") ? "开" : "关"));
        settingRows.add("影音库 SMB 协议：" + libName("SMB_PROTO_NAMES", "getSmbProtocol"));
        settingRows.add("检测链接死活");
        settingRows.add("删除失效链接");
        settingRows.add("推送二维码");
        settingRows.add("版本：v" + appVersion() + "  最近按键：" + lastKeyInfo);
        settingsAdapter.notifyDataSetChanged();
    }

    private Object libConfig(String method, Class<?>[] types, Object... args) {
        try {
            Class<?> cfg = Class.forName("app.flux.live.lumo.Config");
            return cfg.getMethod(method, types).invoke(null, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private String libStr(String method) {
        Object v = libConfig(method,
                new Class<?>[]{android.content.Context.class}, this);
        return v == null ? "-" : String.valueOf(v);
    }

    private boolean libBool(String method) {
        Object v = libConfig(method,
                new Class<?>[]{android.content.Context.class}, this);
        return v instanceof Boolean && (Boolean) v;
    }

    private int libInt(String method) {
        Object v = libConfig(method,
                new Class<?>[]{android.content.Context.class}, this);
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    private String libName(String field, String method) {
        try {
            Class<?> cfg = Class.forName("app.flux.live.lumo.Config");
            String[] names = (String[]) cfg.getField(field).get(null);
            int i = libInt(method);
            return i >= 0 && i < names.length ? names[i] : "-";
        } catch (Throwable t) {
            return "-";
        }
    }

    private String libHoldSpeed() {
        Object v = libConfig("getHoldSpeed",
                new Class<?>[]{android.content.Context.class}, this);
        return v instanceof Number
                ? ((Number) v).intValue() + "×" : "-";
    }

    private void libToggle(String getter, String setter) {
        libConfig(setter,
                new Class<?>[]{android.content.Context.class, boolean.class},
                this, !libBool(getter));
    }

    private void libCycle(String getter, String setter, int count) {
        libConfig(setter,
                new Class<?>[]{android.content.Context.class, int.class},
                this, (libInt(getter) + 1) % count);
    }

    private void libCycleEngine() {
        int count = 5;
        try {
            count = Class.forName("app.flux.live.lumo.Config")
                    .getField("ENGINE_COUNT").getInt(null);
        } catch (Throwable ignored) {
        }
        libCycle("getEngine", "setEngine", count);
        showToast("影音库播放引擎：" + libStr("getEngineName"));
    }

    private void libNextHoldSpeed() {
        Object next = libConfig("nextHoldSpeed",
                new Class<?>[]{android.content.Context.class}, this);
        if (next instanceof Number) {
            libConfig("setHoldSpeed",
                    new Class<?>[]{android.content.Context.class, float.class},
                    this, ((Number) next).floatValue());
        }
    }

    private String aspectName() {
        return aspectMode == 1 ? "铺满" : aspectMode == 2 ? "拉伸" : "原始";
    }

    private void onSettingClicked(int position) {
        switch (position) {
            case 0:
                hardDecode = !hardDecode;
                if (hardDecode) hardNoFrame = false;
                savePrefs();
                refreshSettings();
                showToast("硬解已" + (hardDecode ? "开启" : "关闭"));
                break;
            case 1:
                showBitrate = !showBitrate;
                savePrefs();
                refreshSettings();
                updateBitrate();
                break;
            case 2:
                autoPlay = !autoPlay;
                savePrefs();
                refreshSettings();
                break;
            case 3: {
                int[] options = {0, 30, 60, 90, 120};
                int next = 0;
                for (int i = 0; i < options.length; i++) {
                    if (options[i] == sleepMinutes) next = options[(i + 1) % options.length];
                }
                sleepMinutes = next;
                handler.removeCallbacks(sleepTimer);
                if (sleepMinutes > 0) {
                    handler.postDelayed(sleepTimer, sleepMinutes * 60L * 1000);
                    showToast(sleepMinutes + "分钟后关闭");
                }
                refreshSettings();
                break;
            }
            case 4:
                lightMode = !lightMode;
                savePrefs();
                applyTheme();
                refreshSettings();
                refreshHome();
                break;
            case 5:
                libCycleEngine();
                refreshSettings();
                break;
            case 6:
                libCycle("getRenderMode", "setRenderMode", 3);
                refreshSettings();
                break;
            case 7:
                libToggle("isResumeEnabled", "setResumeEnabled");
                refreshSettings();
                break;
            case 8:
                libNextHoldSpeed();
                refreshSettings();
                break;
            case 9:
                libToggle("isContinueEnabled", "setContinueEnabled");
                refreshSettings();
                break;
            case 10:
                libToggle("isAutoConnect", "setAutoConnect");
                refreshSettings();
                break;
            case 11:
                libCycle("getSmbProtocol", "setSmbProtocol", 3);
                refreshSettings();
                break;
            case 12:
                checkLinksHealth();
                break;
            case 13: {
                int before = channels.size();
                java.util.Iterator<Channel> it = channels.iterator();
                while (it.hasNext()) {
                    if (it.next().dead) it.remove();
                }
                savePrefs();
                notifyChannelsChanged();
                showToast("已删除 " + (before - channels.size()) + " 条失效链接");
                break;
            }
            case 14:
                showPushDialog();
                break;
            default:
                break;
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        gridView.setNumColumns(gridColumns());
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) listPanel.getLayoutParams();
        lp.width = listPanelWidth();
        listPanel.setLayoutParams(lp);
        layoutSurface();
        if (page == PAGE_HOME) refreshHome();
    }

    // ------------------------------------------------------------------ adapters

    private class ChannelAdapter extends BaseAdapter {
        public int getCount() { return visibleIndices.size(); }
        public Object getItem(int position) {
            return channels.get(visibleIndices.get(position));
        }
        public long getItemId(int position) { return position; }
        public View getView(int position, View convertView, ViewGroup parent) {
            TextView t;
            if (convertView instanceof TextView) {
                t = (TextView) convertView;
            } else {
                t = new TextView(MainActivity.this);
                t.setPadding(dp(18), dp(16), dp(14), dp(16));
                t.setTextSize(20);
                t.setSingleLine(true);
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            }
            int realIndex = visibleIndices.get(position);
            Channel c = channels.get(realIndex);
            String label = (position + 1) + ". " + (c.favorite ? "★ " : "") + c.name
                    + (c.dead ? "（失效）" : "");
            if (c.group != null && c.group.length() > 0) label += "  ·  " + c.group;
            if (realIndex == currentIndex) {
                t.setText("▶ " + label);
                t.setTextColor(0xFF4FC3F7);
            } else {
                t.setText(label);
                t.setTextColor(c.dead ? 0xFF666666 : Color.WHITE);
            }
            return t;
        }
    }



    private void trimCoverCache(java.io.File dir) {
        try {
            java.io.File[] files = dir.listFiles();
            if (files == null) return;
            long total = 0;
            for (java.io.File f : files) total += f.length();
            java.util.Arrays.sort(files, new java.util.Comparator<java.io.File>() {
                public int compare(java.io.File a, java.io.File b) {
                    return a.lastModified() < b.lastModified() ? -1 : 1;
                }
            });
            for (java.io.File f : files) {
                if (total <= 50L * 1024 * 1024) break;
                total -= f.length();
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private class GridAdapter extends BaseAdapter {
        public int getCount() { return visibleIndices.size(); }
        public Object getItem(int position) {
            return channels.get(visibleIndices.get(position));
        }
        public long getItemId(int position) { return position; }
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout card;
            TextView name;
            TextView host;
            android.widget.ImageView coverView;
            if (convertView instanceof LinearLayout) {
                card = (LinearLayout) convertView;
                coverView = (android.widget.ImageView) card.getChildAt(0);
                name = (TextView) card.getChildAt(1);
                host = (TextView) card.getChildAt(2);
            } else {
                card = new LinearLayout(MainActivity.this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp(16), dp(14), dp(16), dp(14));
                coverView = new android.widget.ImageView(MainActivity.this);
                coverView.setScaleType(
                        android.widget.ImageView.ScaleType.CENTER_CROP);
                coverView.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(90)));
                name = new TextView(MainActivity.this);
                name.setTextSize(19);
                name.setMaxLines(2);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                host = new TextView(MainActivity.this);
                host.setTextSize(13);
                host.setSingleLine(true);
                host.setEllipsize(android.text.TextUtils.TruncateAt.END);
                host.setPadding(0, dp(6), 0, 0);
                card.addView(coverView);
                card.addView(name);
                card.addView(host);
            }
            int realIndex = visibleIndices.get(position);
            Channel c = channels.get(realIndex);
            card.setBackgroundColor(realIndex == currentIndex
                    ? (lightMode ? 0xFFBBDEFB : 0xFF17384A)
                    : (lightMode ? 0xFFFFFFFF : 0xFF1E242B));
            name.setText((position + 1) + ". " + (c.favorite ? "★ " : "") + c.name
                    + (c.dead ? "（失效）" : ""));
            name.setTextColor(realIndex == currentIndex ? 0xFF0277BD
                    : c.dead ? 0xFF999999
                    : lightMode ? 0xFF1A1A1A : Color.WHITE);
            String sub = hostOf(c.url);
            if (c.group != null && c.group.length() > 0) sub = c.group + " · " + sub;
            host.setText(sub);
            host.setTextColor(0xFF888888);
            coverView.setVisibility(View.GONE);
            return card;
        }
    }

    private class SettingsAdapter extends BaseAdapter {
        public int getCount() { return settingRows.size(); }
        public Object getItem(int position) { return settingRows.get(position); }
        public long getItemId(int position) { return position; }
        public View getView(int position, View convertView, ViewGroup parent) {
            TextView t;
            if (convertView instanceof TextView) {
                t = (TextView) convertView;
            } else {
                t = new TextView(MainActivity.this);
                t.setPadding(dp(18), dp(18), dp(14), dp(18));
                t.setTextSize(20);
                t.setTextColor(Color.WHITE);
            }
            t.setText(settingRows.get(position));
            t.setTextColor(position == settingsSelected ? Color.WHITE
                    : lightMode ? 0xFF1A1A1A : Color.WHITE);
            if (position == settingsSelected) {
                GradientDrawable d = new GradientDrawable();
                d.setColor(0xFF1565C0);
                d.setStroke(dp(3), Color.WHITE);
                d.setCornerRadius(dp(6));
                t.setBackgroundDrawable(d);
            } else {
                t.setBackgroundDrawable(null);
            }
            return t;
        }
    }

    private String hostOf(String url) {
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? url : h;
        } catch (Exception e) {
            return url;
        }
    }

    private void notifyChannelsChanged() {
        listAdapter.notifyDataSetChanged();
        gridAdapter.notifyDataSetChanged();
        listHeader.setText("保存的链接（" + channels.size() + "）");
        if (page == PAGE_HOME) refreshHome();
    }

    // ------------------------------------------------------------------ player UI helpers

    private void layoutSurface() {
        if (videoW <= 0 || videoH <= 0) return;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        float videoRatio = (float) videoW / videoH;
        float screenRatio = (float) screenW / screenH;
        int w, h;
        if (aspectMode == 2) {
            w = screenW;
            h = screenH;
        } else if (aspectMode == 1) {
            if (videoRatio > screenRatio) {
                h = screenH;
                w = (int) (screenH * videoRatio);
            } else {
                w = screenW;
                h = (int) (screenW / videoRatio);
            }
        } else if (videoRatio > screenRatio) {
            w = screenW;
            h = (int) (screenW / videoRatio);
        } else {
            h = screenH;
            w = (int) (screenH * videoRatio);
        }
        surfaceView.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
    }

    private void showOverlayTemporarily() {
        updateTopBar();
        topBar.setVisibility(View.VISIBLE);
        bottomBox.setVisibility(View.VISIBLE);
        if (page == PAGE_PLAYER && controlBar != null
                && controlBar.getChildCount() > 0) {
            lastNavIndex = getSharedPreferences("flux", MODE_PRIVATE)
                    .getInt("lastNavIndex", lastNavIndex);
            controlBar.getChildAt(Math.min(lastNavIndex,
                    controlBar.getChildCount() - 1)).requestFocus();
        }
        handler.removeCallbacks(hideOverlay);
        handler.postDelayed(hideOverlay, OVERLAY_MS);
    }

    private void updateTopBar() {
        if (currentIndex >= 0 && currentIndex < channels.size()) {
            Channel c = channels.get(currentIndex);
            titleView.setText((currentIndex + 1) + ". " + c.name);
        } else {
            titleView.setText("m3u8播放器");
        }
        subView.setText("手机扫码或打开 " + pushAddress()
                + "   共 " + channels.size() + " 个链接");
    }

    private void showList() {
        listHeader.setText("保存的链接（" + channels.size() + "）");
        listPanel.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideOverlay);
        topBar.setVisibility(View.GONE);
        bottomBox.setVisibility(View.GONE);
        if (channels.size() > 0) {
            int sel = currentIndex >= 0 ? currentIndex : 0;
            listView.setItemChecked(sel, true);
            listView.setSelection(sel);
        }
        listView.requestFocus();
    }

    private void hideList() {
        listPanel.setVisibility(View.GONE);
    }

    private boolean listVisible() {
        return listPanel.getVisibility() == View.VISIBLE;
    }

    private void showCenter(String msg) {
        centerText.setText(msg);
        progressBar.setVisibility(View.GONE);
        centerBox.setVisibility(View.VISIBLE);
    }

    private void showLoading(String msg) {
        centerText.setText(msg);
        progressBar.setVisibility(View.VISIBLE);
        centerBox.setVisibility(View.VISIBLE);
    }

    private void hideCenter() {
        if (retryButton != null) retryButton.setVisibility(View.GONE);
        centerBox.setVisibility(View.GONE);
    }

    private void showToast(String msg) {
        if (toast != null) toast.cancel();
        toast = Toast.makeText(this, msg, Toast.LENGTH_LONG);
        toast.show();
    }

    // ------------------------------------------------------------------ prefs

    private void loadPrefs() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        hardDecode = sp.getBoolean("hardDecode", true);
        hardNoFrame = sp.getBoolean("hardNoFrame", false);
        showBitrate = sp.getBoolean("showBitrate", true);
        autoPlay = sp.getBoolean("autoPlay", false);
        aspectMode = sp.getInt("aspectMode", 0);
        lightMode = sp.getBoolean("lightMode", false);
        currentIndex = sp.getInt("lastIndex", -1);
        String saved = sp.getString("channels", "");
        if (saved.length() > 0) {
            for (String line : saved.split("\n")) {
                Channel c = Channel.deserialize(line);
                if (c != null) channels.add(c);
            }
        }
        if (currentIndex >= channels.size()) currentIndex = channels.size() - 1;
        if (!sp.getBoolean("tvPurged", false)) {
            java.util.Iterator<Channel> it = channels.iterator();
            while (it.hasNext()) {
                if ("电视频道".equals(it.next().group)) it.remove();
            }
            sp.edit().putBoolean("tvPurged", true).commit();
            savePrefs();
        }
    }

    private void savePrefs() {
        StringBuilder sb = new StringBuilder();
        for (Channel c : channels) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(c.serialize());
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("channels", sb.toString())
                .putInt("lastIndex", currentIndex)
                .putBoolean("hardDecode", hardDecode)
                .putBoolean("hardNoFrame", hardNoFrame)
                .putBoolean("showBitrate", showBitrate)
                .putBoolean("autoPlay", autoPlay)
                .putInt("aspectMode", aspectMode)
                .putBoolean("lightMode", lightMode)
                .commit();
    }

    // ------------------------------------------------------------------ player

    private void playIndex(final int index) {
        if (index < 0 || index >= channels.size()) return;
        currentIndex = index;
        final Channel channel = channels.get(index);
        if (!channel.name.equals(lastPlayName)) {
            triedBackups.clear();
            lastPlayName = channel.name;
        }
        channel.lastPlayed = System.currentTimeMillis();
        triedPlaylistFallback = false;
        huyaTriedHosts.clear();
        lastErrorDetail = "";
        savePrefs();
        notifyChannelsChanged();
        showPage(PAGE_PLAYER);
        hideList();
        showOverlayTemporarily();
        if (RoomResolver.isRoomUrl(channel.url)) {
            showLoading("正在解析直播间…");
            statusText = "正在解析直播间";
            final int token = ++playToken;
            new Thread(new Runnable() {
                public void run() {
                    final RoomResolver.Result result = RoomResolver.resolve(channel.url);
                    handler.post(new Runnable() {
                        public void run() {
                            if (token != playToken || page != PAGE_PLAYER) return;
                            if (result.url == null) {
                                channel.dead = true;
                                savePrefs();
                                notifyChannelsChanged();
                                showCenter(channel.name + " 解析失败\n"
                                        + (result.error == null ? "" : result.error));
                                statusText = "直播间解析失败";
                                return;
                            }
                            if (result.title != null && result.title.length() > 0
                                    && (channel.name.contains("huya")
                                    || channel.name.contains("douyin")
                                    || channel.name.contains("直播间"))) {
                                channel.name = result.title;
                                savePrefs();
                                notifyChannelsChanged();
                            }
                            if (result.cover != null
                                    && result.cover.length() > 0) {
                                channel.cover = result.cover;
                                savePrefs();
                                notifyChannelsChanged();
                            }
                            Channel resolved = new Channel(channel.name, result.url);
                            resolved.referer = result.referer != null && result.referer.length() > 0
                                    ? result.referer : channel.referer;
                            resolved.userAgent = channel.userAgent;
                            stageSeq = buildStageSeq(resolved);
                            stagePos = 0;
                            attemptStage = stageSeq[0];
                            startPlayer(resolved);
                        }
                    });
                }
            }).start();
            return;
        }
        stageSeq = buildStageSeq(channel);
        stagePos = 0;
        attemptStage = stageSeq[0];
        startPlayer(channel);
    }

    private void preloadNext() {
        if (channels.size() < 2 || currentIndex < 0) return;
        final Channel next = channels.get((currentIndex + 1) % channels.size());
        if (!next.url.toLowerCase().contains(".m3u8")) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    String url = HuyaSigner.isHuya(next.url)
                            ? HuyaSigner.resign(next.url) : next.url;
                    Fetcher.fetchText(url, effectiveReferer(next),
                            effectiveUserAgent(next));
                } catch (Exception ignored) {
                }
            }
        }).start();
    }

    private String stageName(int stage) {
        switch (stage) {
            case 0: return "硬解";
            case 1: return "软解";
            case 2: return "系统播放器";
            case 4: return "本地中继";
            case 5: return "FLV线路";
            default: return "http重试";
        }
    }

    private int[] buildStageSeq(Channel channel) {
        String lower = channel.url.toLowerCase();
        boolean https = lower.startsWith("https://");
        java.util.List<Integer> seq = new ArrayList<Integer>();
        if (lower.startsWith("rtmp://") || lower.startsWith("rtsp://")) {
            if (hardDecode && !hardNoFrame) seq.add(0);
            seq.add(1);
        } else if (lower.contains(".m3u8")) {
            // Douyin CDN: direct ijk/native often time out, local relay first.
            // Other HLS: native first on modern Android, relay as fallback.
            if (lower.contains("huya.com")) {
                seq.add(5);
                seq.add(4);
                if (hardDecode && !hardNoFrame) seq.add(0);
                seq.add(1);
            } else if (lower.contains("douyincdn.com")) {
                seq.add(4);
                if (android.os.Build.VERSION.SDK_INT >= 21) seq.add(2);
                if (hardDecode && !hardNoFrame) seq.add(0);
                seq.add(1);
            } else if (android.os.Build.VERSION.SDK_INT >= 21) {
                seq.add(2);
                seq.add(4);
                if (hardDecode && !hardNoFrame) seq.add(0);
                seq.add(1);
            } else if (https) {
                // Old ijk/OpenSSL cannot do TLS 1.2+SNI (Cloudflare etc.),
                // local relay (Java TLS) first.
                seq.add(4);
                if (hardDecode && !hardNoFrame) seq.add(0);
                seq.add(1);
                seq.add(2);
            } else {
                if (hardDecode && !hardNoFrame) seq.add(0);
                seq.add(4);
                seq.add(1);
                seq.add(2);
            }
        } else {
            if (hardDecode && !hardNoFrame) seq.add(0);
            seq.add(1);
            seq.add(2);
        }
        if (https) seq.add(3);
        int[] arr = new int[seq.size()];
        for (int i = 0; i < seq.size(); i++) arr[i] = seq.get(i);
        return arr;
    }

    private String effectiveReferer(Channel channel) {
        if (channel.referer.length() > 0) return channel.referer;
        if (channel.url.contains("huya.com")) return "https://www.huya.com/";
        if (channel.url.contains("bilivideo.com")
                || channel.url.contains("solseed.cn")
                || channel.url.contains("mountaintoys.cn")) {
            return "https://www.bilibili.com/";
        }
        return "";
    }

    private String effectiveUserAgent(Channel channel) {
        if (channel.userAgent.length() > 0) return channel.userAgent;
        if (channel.url.contains("huya.com")) {
            return "HYSDK(Windows, 30000002)_APP(pc_exe&7060000&official)"
                    + "_SDK(trans&2.32.3.5646)";
        }
        if (channel.url.contains("bilivideo.com")
                || channel.url.contains("mountaintoys.cn")
                || channel.url.contains("solseed.cn")) {
            return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Safari/537.36";
        }
        if (channel.url.contains("douyincdn.com")) {
            return "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) "
                    + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 "
                    + "Mobile/15E148 Safari/604.1";
        }
        return "Mozilla/5.0 (Linux; Android 4.3; TV) AppleWebKit/537.36 "
                + "Chrome/120 Safari/537.36";
    }

    private void startPlayer(final Channel channel) {
        releasePlayer();
        final int token = ++playToken;
        prepared = false;
        videoRendering = false;
        videoW = 0;
        videoH = 0;
        String url = channel.url;
        if (HuyaSigner.isHuya(url)) {
            url = HuyaSigner.resign(url);
            huyaTriedHosts.add(HuyaSigner.hostOf(url));
        }
        if (attemptStage == 3 && url.toLowerCase().startsWith("https://")) {
            url = "http://" + url.substring(8);
        }
        if (attemptStage == 5 && HuyaSigner.isHuya(url)) {
            url = url.replaceFirst("://[a-z]+\\.hls\\.huya\\.com",
                    "://tx.flv.huya.com").replace(".m3u8?", ".flv?")
                    + "&codec=264";
        }
        if (attemptStage == 4) {
            if (hlsRelay == null) hlsRelay = new HlsRelay();
            if (hlsRelay.start()) {
                hlsRelay.setReferer(effectiveReferer(channel));
                hlsRelay.setUserAgent(effectiveUserAgent(channel));
                url = hlsRelay.relayUrl(url);
            }
        }
        statusText = "正在加载 " + channel.name + "（" + stageName(attemptStage) + "）";
        showLoading("正在加载 " + channel.name + "（" + stageName(attemptStage) + "）…");
        if (attemptStage == 2) {
            startNativePlayer(channel, url, token);
        } else {
            useHardThisRound = !hardNoFrame && (attemptStage == 0
                    || attemptStage == 4 || attemptStage == 5);
            startIjkPlayer(channel, url, useHardThisRound, token);
        }
        handler.postDelayed(new Runnable() {
            public void run() {
                if (token == playToken && !prepared) {
                    onPlayError(channel, -100, 0);
                }
            }
        }, 12000);
        // 有声无画看门狗：硬解在部分芯片（海信 4.4）上能出声不出画，
        // prepared 正常所以旧超时不触发。8 秒没首帧就跳软解并记住。
        handler.postDelayed(new Runnable() {
            public void run() {
                if (token != playToken || !prepared || videoRendering
                        || videoW > 0 || page != PAGE_PLAYER
                        || !useHardThisRound) return;
                if (attemptStage == 1) return;
                hardNoFrame = true;
                savePrefs();
                prepared = false;
                showToast("硬解无画面，切换软解重试");
                if (attemptStage == 4 || attemptStage == 5) {
                    // 中继/FLV 线路本身没问题，只是解码换软解，原地重启
                    startPlayer(channel);
                    return;
                }
                for (int i = 0; i < stageSeq.length; i++) {
                    if (stageSeq[i] == 4) {
                        stagePos = i;
                        attemptStage = 4;
                        startPlayer(channel);
                        return;
                    }
                }
                for (int i = stagePos + 1; i < stageSeq.length; i++) {
                    if (stageSeq[i] == 1) {
                        stagePos = i;
                        attemptStage = 1;
                        startPlayer(channel);
                        return;
                    }
                }
            }
        }, 8000);
    }

    private void savePosition() {
        if (!prepared || currentIndex < 0 || currentIndex >= channels.size()) return;
        try {
            long dur = player != null ? player.getDuration()
                    : nativePlayer.getDuration();
            long pos = player != null ? player.getCurrentPosition()
                    : nativePlayer.getCurrentPosition();
            if (dur > 60000 && pos > 5000 && pos < dur - 10000) {
                Channel c = channels.get(currentIndex);
                if (Math.abs(c.position - pos) > 4000) {
                    c.position = pos;
                    savePrefs();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void onPreparedOk(Channel channel) {
        prepared = true;
        preparedAt = System.currentTimeMillis();
        hideCenter();
        handler.removeCallbacks(bitrateTick);
        handler.post(bitrateTick);
        statusText = "正在播放 " + channel.name + "（" + stageName(attemptStage) + "）";
        if (pauseButton != null) pauseButton.setText("暂停");
        if (currentIndex >= 0 && currentIndex < channels.size()
                && channels.get(currentIndex).dead) {
            channels.get(currentIndex).dead = false;
            savePrefs();
            notifyChannelsChanged();
        }
        // Resume VOD from saved position.
        try {
            long dur = player != null ? player.getDuration()
                    : nativePlayer.getDuration();
            Channel saved = currentIndex >= 0 && currentIndex < channels.size()
                    ? channels.get(currentIndex) : channel;
            if (dur > 60000 && saved.position > 10000
                    && saved.position < dur - 10000) {
                if (player != null) player.seekTo(saved.position);
                else nativePlayer.seekTo((int) saved.position);
                showToast("断点续播 " + (saved.position / 60000) + "分"
                        + ((saved.position / 1000) % 60) + "秒");
            }
        } catch (Exception ignored) {
        }
        preloadNext();
    }

    private void startIjkPlayer(final Channel channel, String url, boolean useHard,
            final int token) {
        IjkMediaPlayer p = new IjkMediaPlayer();
        player = p;
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", useHard ? 1 : 0);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", useHard ? 1 : 0);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "http-detect-range-support", 0);
        if (!useHard) {
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
        }
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_streamed", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_delay_max", 5);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "timeout", 15000000);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 1048576);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", 1000000);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "buffer_size", 4194304);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 8388608);
        p.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent",
                effectiveUserAgent(channel));
        p.setScreenOnWhilePlaying(true);
        p.setOnPreparedListener(new IMediaPlayer.OnPreparedListener() {
            public void onPrepared(IMediaPlayer mp) {
                if (token != playToken) return;
                onPreparedOk(channel);
                mp.start();
            }
        });
        p.setOnVideoSizeChangedListener(new IMediaPlayer.OnVideoSizeChangedListener() {
            public void onVideoSizeChanged(IMediaPlayer mp, int w, int h, int sarNum, int sarDen) {
                if (token != playToken || w <= 0 || h <= 0) return;
                videoW = w;
                videoH = h;
                videoRendering = true;
                layoutSurface();
            }
        });
        p.setOnInfoListener(new IMediaPlayer.OnInfoListener() {
            public boolean onInfo(IMediaPlayer mp, int what, int extra) {
                if (token != playToken) return true;
                if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    videoRendering = true;
                    if (!prepared) onPreparedOk(channel);
                } else if (what == IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START) {
                    if (!prepared) onPreparedOk(channel);
                } else if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    buffering = true;
                    if (prepared) {
                        showLoading("缓冲中…");
                        scheduleStallRestart(channel, token);
                    }
                } else if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    buffering = false;
                    hideCenter();
                }
                return true;
            }
        });
        p.setOnErrorListener(new IMediaPlayer.OnErrorListener() {
            public boolean onError(IMediaPlayer mp, int what, int extra) {
                if (token != playToken) return true;
                onPlayError(channel, what, extra);
                return true;
            }
        });
        p.setOnCompletionListener(new IMediaPlayer.OnCompletionListener() {
            public void onCompletion(IMediaPlayer mp) {
                if (token != playToken) return;
                onPlaybackEnded(channel);
            }
        });
        try {
            Map<String, String> headers = new HashMap<String, String>();
            String ref = effectiveReferer(channel);
            if (ref.length() > 0) headers.put("Referer", ref);
            headers.put("User-Agent", effectiveUserAgent(channel));
            p.setDataSource(this, Uri.parse(url), headers);
            if (surfaceReady) p.setSurface(surfaceHolder.getSurface());
            p.prepareAsync();
        } catch (Exception e) {
            onPlayError(channel, -1, 0);
        }
    }

    private void startNativePlayer(final Channel channel, String url, final int token) {
        android.media.MediaPlayer mp = new android.media.MediaPlayer();
        nativePlayer = mp;
        try {
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            mp.setScreenOnWhilePlaying(true);
            mp.setOnPreparedListener(new android.media.MediaPlayer.OnPreparedListener() {
                public void onPrepared(android.media.MediaPlayer m) {
                    if (token != playToken) return;
                    onPreparedOk(channel);
                    m.start();
                }
            });
            mp.setOnVideoSizeChangedListener(
                    new android.media.MediaPlayer.OnVideoSizeChangedListener() {
                public void onVideoSizeChanged(android.media.MediaPlayer m, int w, int h) {
                    if (token != playToken || w <= 0 || h <= 0) return;
                    videoW = w;
                    videoH = h;
                    layoutSurface();
                }
            });
            mp.setOnInfoListener(new android.media.MediaPlayer.OnInfoListener() {
                public boolean onInfo(android.media.MediaPlayer m, int what, int extra) {
                    if (token != playToken) return true;
                    if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                        showLoading("缓冲中…");
                    } else if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                        hideCenter();
                    }
                    return true;
                }
            });
            mp.setOnErrorListener(new android.media.MediaPlayer.OnErrorListener() {
                public boolean onError(android.media.MediaPlayer m, int what, int extra) {
                    if (token != playToken) return true;
                    onPlayError(channel, what, extra);
                    return true;
                }
            });
            mp.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener() {
                public void onCompletion(android.media.MediaPlayer m) {
                    if (token != playToken) return;
                    onPlaybackEnded(channel);
                }
            });
            Map<String, String> headers = new HashMap<String, String>();
            String ref = effectiveReferer(channel);
            if (ref.length() > 0) headers.put("Referer", ref);
            headers.put("User-Agent", effectiveUserAgent(channel));
            mp.setDataSource(this, Uri.parse(url), headers);
            if (surfaceReady) mp.setSurface(surfaceHolder.getSurface());
            mp.prepareAsync();
        } catch (Exception e) {
            onPlayError(channel, -2, 0);
        }
    }

    private void onPlaybackEnded(final Channel channel) {
        String lower = channel.url.toLowerCase();
        boolean live = lower.contains(".m3u8") || lower.startsWith("rtmp://")
                || lower.startsWith("rtsp://");
        // Live streams sometimes report completion when the playlist
        // window rolls or a segment fetch fails: reconnect and continue.
        if (live && page == PAGE_PLAYER) {
            if (System.currentTimeMillis() - preparedAt > 60000) {
                endedReconnects = 0;
            }
            if (endedReconnects < 50) {
                endedReconnects++;
                prepared = false;
                showLoading("重新连接…");
                handler.postDelayed(new Runnable() {
                    public void run() {
                        if (page == PAGE_PLAYER) startPlayer(channel);
                    }
                }, 3000);
                return;
            }
        }
        statusText = channel.name + " 已结束";
        showCenter(channel.name + " 播放结束\n按确定键选台，或用手机推送新链接");
    }

    private void onPlayError(final Channel channel, int what, int extra) {
        // Was playing then stream broke (live segment expiry etc.):
        // reconnect the same stage instead of falling back.
        if (prepared && page == PAGE_PLAYER) {
            if (System.currentTimeMillis() - preparedAt > 60000) {
                liveReconnects = 0;
            }
            if (liveReconnects < 20) {
                liveReconnects++;
                prepared = false;
                final int tk = playToken;
                showLoading("信号中断，重新连接…");
                handler.postDelayed(new Runnable() {
                    public void run() {
                        if (page == PAGE_PLAYER && tk == playToken) {
                            startPlayer(channel);
                        }
                    }
                }, 3000);
                return;
            }
        }
        String detail = stageName(attemptStage)
                + (what == -100 ? "超时" : "失败 what=" + what + " extra=" + extra);
        lastErrorDetail = lastErrorDetail.length() == 0
                ? detail : lastErrorDetail + "\n" + detail;
        if (stagePos + 1 < stageSeq.length) {
            stagePos++;
            attemptStage = stageSeq[stagePos];
            showToast(detail + "，切换" + stageName(attemptStage) + "重试");
            startPlayer(channel);
            return;
        }
        if (HuyaSigner.isHuya(channel.url)) {
            for (String host : HuyaSigner.HOSTS) {
                if (!huyaTriedHosts.contains(host)) {
                    showToast("切换虎牙" + host + "线路重试");
                    Channel switched = new Channel(channel.name,
                            HuyaSigner.withHost(channel.url, host));
                    switched.referer = channel.referer;
                    switched.userAgent = channel.userAgent;
                    stagePos = 0;
                    attemptStage = stageSeq[0];
                    lastErrorDetail = "";
                    startPlayer(switched);
                    return;
                }
            }
        }
        if (!triedPlaylistFallback && channel.url.toLowerCase().contains(".m3u")) {
            triedPlaylistFallback = true;
            showLoading("直接播放失败，检查是否为频道表…");
            new Thread(new Runnable() {
                public void run() {
                    try {
                        String text = Fetcher.fetchText(channel.url, channel.referer);
                        if (M3uParser.looksLikePlaylist(text)) {
                            final List<Channel> list = M3uParser.parse(text);
                            if (list.size() > 0) {
                                handler.post(new Runnable() {
                                    public void run() {
                                        mergeChannels(list, channel.url);
                                        int idx = indexOfUrl(list.get(0).url);
                                        playIndex(idx >= 0 ? idx : 0);
                                    }
                                });
                                return;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    handler.post(new Runnable() {
                        public void run() { showPlayError(channel); }
                    });
                }
            }).start();
            return;
        }
        showPlayError(channel);
    }

    private void showPlayError(final Channel channel) {
        triedBackups.add(currentIndex);
        for (int i = 0; i < channels.size(); i++) {
            if (i != currentIndex && !triedBackups.contains(i)
                    && channels.get(i).name.equals(channel.name)) {
                showToast(channel.name + " 当前链接失效，自动切备用链接");
                playIndex(i);
                return;
            }
        }
        if (currentIndex >= 0 && currentIndex < channels.size()) {
            channels.get(currentIndex).dead = true;
            savePrefs();
            notifyChannelsChanged();
        }
        statusText = channel.name + " 播放失败：" + lastErrorDetail;
        showCenter(channel.name + " 播放失败\n" + lastErrorDetail
                + "\n正在诊断链接连通性…");
        showOverlayTemporarily();
        final int token = playToken;
        new Thread(new Runnable() {
            public void run() {
                final String report = Fetcher.diagnose(
                        HuyaSigner.isHuya(channel.url)
                                ? HuyaSigner.resign(channel.url) : channel.url,
                        effectiveReferer(channel), effectiveUserAgent(channel));
                handler.post(new Runnable() {
                    public void run() {
                        if (token != playToken) return;
                        statusText = channel.name + " 播放失败：" + lastErrorDetail
                                + " | " + report.replace("\n", " ");
                        showCenter(channel.name + " 播放失败\n" + lastErrorDetail
                                + "\n" + report);
                        if (retryButton != null) {
                            retryButton.setVisibility(View.VISIBLE);
                            retryButton.requestFocus();
                        }
                    }
                });
            }
        }).start();
    }

    private void scheduleStallRestart(final Channel channel, final int token) {
        handler.postDelayed(new Runnable() {
            public void run() {
                if (token != playToken || page != PAGE_PLAYER) return;
                if (centerBox.getVisibility() == View.VISIBLE && prepared) {
                    showToast("缓冲超时，重新加载");
                    attemptStage = stageSeq[0];
                    stagePos = 0;
                    lastErrorDetail = "";
                    startPlayer(channel);
                }
            }
        }, 12000);
    }

    private void updateBitrate() {
        if (!buffering || page != PAGE_PLAYER || !prepared) {
            bitrateView.setVisibility(View.GONE);
            return;
        }
        try {
            long bps = 0;
            long tcp = 0;
            if (player != null) {
                bps = player.getBitRate();
                tcp = player.getTcpSpeed();
            }
            if (bps <= 0 && tcp <= 0) {
                bitrateView.setVisibility(View.GONE);
                return;
            }
            StringBuilder sb = new StringBuilder();
            if (bps > 0) sb.append(formatRate(bps));
            if (tcp > 0) {
                if (sb.length() > 0) sb.append("  ↓");
                sb.append(formatRate(tcp * 8));
            }
            bitrateView.setText(sb.toString());
            bitrateView.setVisibility(View.VISIBLE);
        } catch (Throwable ignored) {
            bitrateView.setVisibility(View.GONE);
        }
    }

    private String formatRate(long bps) {
        if (bps >= 1000000) {
            return String.format("%.2f Mbps", bps / 1000000.0);
        }
        return (bps / 1000) + " Kbps";
    }

    private boolean playerIsPlaying() {
        try {
            if (player != null) return player.isPlaying();
            if (nativePlayer != null) return nativePlayer.isPlaying();
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean hasPlayer() {
        return player != null || nativePlayer != null;
    }

    private void playerPause() {
        try {
            if (player != null) player.pause();
            else if (nativePlayer != null) nativePlayer.pause();
        } catch (Exception ignored) {
        }
        if (pauseButton != null) pauseButton.setText("播放");
    }

    private void playerStart() {
        try {
            if (player != null) player.start();
            else if (nativePlayer != null) nativePlayer.start();
        } catch (Exception ignored) {
        }
        if (pauseButton != null) pauseButton.setText("暂停");
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
        if (nativePlayer != null) {
            try { nativePlayer.stop(); } catch (Exception ignored) {}
            try { nativePlayer.release(); } catch (Exception ignored) {}
            nativePlayer = null;
        }
    }

    // ------------------------------------------------------------------ channels save/merge

    private int indexOfUrl(String url) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).url.equals(url)) return i;
        }
        return -1;
    }

    /** Append new channels, update existing ones with the same URL. Returns added count. */
    private int mergeChannels(List<Channel> incoming, String sourceUrl) {
        int added = 0;
        for (Channel c : incoming) {
            int idx = indexOfUrl(c.url);
            if (idx >= 0) {
                Channel old = channels.get(idx);
                if (c.name.length() > 0) old.name = c.name;
                if (c.group.length() > 0) old.group = c.group;
                if (c.referer.length() > 0) old.referer = c.referer;
                if (c.userAgent.length() > 0) old.userAgent = c.userAgent;
            } else {
                channels.add(c);
                added++;
            }
        }
        savePrefs();
        notifyChannelsChanged();
        return added;
    }

    private void playSingle(String url, String name, String referer) {
        int idx = indexOfUrl(url);
        if (idx >= 0) {
            Channel c = channels.get(idx);
            if (name.length() > 0) c.name = name;
            if (referer.length() > 0) c.referer = referer;
            savePrefs();
            notifyChannelsChanged();
            playIndex(idx);
            return;
        }
        Channel c = new Channel(name.length() > 0 ? name
                : M3uParser.nameFromUrl(url, channels.size() + 1), url);
        c.referer = referer;
        channels.add(c);
        savePrefs();
        notifyChannelsChanged();
        playIndex(channels.size() - 1);
    }

    // ------------------------------------------------------------------ incoming links

    private void handleIncomingUrl(final String url, final String name, final String referer) {
        String lower = url.toLowerCase();
        String path = lower;
        int q = path.indexOf('?');
        if (q > 0) path = path.substring(0, q);
        if (RoomResolver.isRoomUrl(url)) {
            playSingle(url, name.length() > 0 ? name : "直播间", referer);
            return;
        }
        if (path.endsWith(".m3u")) {
            fetchPlaylist(url, referer, true);
            return;
        }
        if (path.endsWith(".flv") || lower.contains(".flv")) {
            showPage(PAGE_PLAYER);
            showCenter("不支持 flv 链接\n请推送 m3u8 链接");

            statusText = "不支持 flv";
            return;
        }
        if (path.endsWith(".m3u8") || lower.contains(".m3u8")
                || path.endsWith(".mp4") || path.endsWith(".mkv")
                || lower.startsWith("rtmp://") || lower.startsWith("rtsp://")) {
            playSingle(url, name, referer);
            return;
        }
        showPage(PAGE_PLAYER);
        showLoading("正在检查链接…");
        new Thread(new Runnable() {
            public void run() {
                String text = null;
                try {
                    text = Fetcher.fetchText(url, referer);
                } catch (Exception ignored) {
                }
                final String fetched = text;
                handler.post(new Runnable() {
                    public void run() {
                        if (fetched != null && M3uParser.looksLikePlaylist(fetched)) {
                            List<Channel> list = M3uParser.parse(fetched);
                            if (list.size() > 0) {
                                int added = mergeChannels(list, url);
                                showToast("已保存 " + list.size() + " 个链接（新增 " + added + "）");
                                int idx = indexOfUrl(list.get(0).url);
                                playIndex(idx >= 0 ? idx : 0);
                                return;
                            }
                        }
                        playSingle(url, name, referer);
                    }
                });
            }
        }).start();
    }

    private void fetchPlaylist(final String url, final String referer, final boolean playFirst) {
        if (playFirst) {
            showPage(PAGE_PLAYER);
            showLoading("正在下载频道表…");
        }
        statusText = "正在下载频道表";
        new Thread(new Runnable() {
            public void run() {
                try {
                    final String text = Fetcher.fetchText(url, referer);
                    final List<Channel> list = M3uParser.parse(text);
                    handler.post(new Runnable() {
                        public void run() {
                            if (list.size() == 0) {
                                showCenter("频道表里没有可用链接\n检查链接，或在手机上粘贴频道表文本发送");
                                statusText = "频道表为空";
                                return;
                            }
                            int added = mergeChannels(list, url);
                            showToast("已保存 " + list.size() + " 个链接（新增 " + added + "）");
                            if (playFirst) {
                                int idx = indexOfUrl(list.get(0).url);
                                playIndex(idx >= 0 ? idx : 0);
                            } else {
                                statusText = "频道表已刷新";
                            }
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        public void run() {
                            statusText = "频道表下载失败";
                            if (playFirst) {
                                showCenter("频道表下载失败：" + e.getMessage()
                                        + "\n老电视证书太旧时 https 会失败\n"
                                        + "可以在手机上打开频道表，复制全文粘贴发送");
                            } else {
                                showToast("频道表下载失败：" + e.getMessage());
                            }
                        }
                    });
                }
            }
        }).start();
    }

    // ------------------------------------------------------------------ PushServer.Callback

    public void onPushUrl(final String url, final String name, final String referer) {
        handler.post(new Runnable() {
            public void run() {
                if (isLibraryLink(url)) {
                    playLibraryLink(url, name);
                    return;
                }
                bringToFrontAndRun(new Runnable() {
                    public void run() { handleIncomingUrl(url, name, referer); }
                });
            }
        });
    }

    /** 影音库链接：smb://、file://、本地路径、http(s) 视频文件直链 */
    private boolean isLibraryLink(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        if (u.startsWith("smb://") || u.startsWith("file://") || u.startsWith("/")) {
            return true;
        }
        if (u.startsWith("http://") || u.startsWith("https://")) {
            String path = u;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String[] exts = {".mkv", ".mp4", ".avi", ".mov", ".wmv", ".flv",
                    ".rmvb", ".m4v", ".mpg", ".mpeg", ".iso"};
            for (String e : exts) {
                if (path.endsWith(e)) return true;
            }
        }
        return false;
    }

    /** 手机推影音链接：组装影音库播放器参数（反射启动，包后编译） */
    private void playLibraryLink(String rawUrl, String name) {
        try {
            String u = rawUrl.trim();
            Intent intent = new Intent(this,
                    Class.forName("app.flux.live.lumo.LibraryPlayerActivity"));
            String lower = u.toLowerCase();
            String user = "";
            String pass = "";
            if (lower.startsWith("smb://") || lower.startsWith("http://")
                    || lower.startsWith("https://")) {
                int authStart = u.indexOf("://") + 3;
                int slash = u.indexOf('/', authStart);
                int at = u.lastIndexOf('@', slash < 0 ? u.length() : slash);
                if (at >= authStart) {
                    String userInfo = u.substring(authStart, at);
                    int colon = userInfo.indexOf(':');
                    user = colon >= 0 ? userInfo.substring(0, colon) : userInfo;
                    pass = colon >= 0 ? userInfo.substring(colon + 1) : "";
                    user = java.net.URLDecoder.decode(user, "UTF-8");
                    pass = java.net.URLDecoder.decode(pass, "UTF-8");
                    u = u.substring(0, authStart) + u.substring(at + 1);
                    lower = u.toLowerCase();
                }
            }
            if (lower.startsWith("smb://")) {
                intent.putExtra("mode", 0);
                intent.putExtra("url", u);
                String rest = u.substring(6);
                int s1 = rest.indexOf('/');
                String hostPort = s1 >= 0 ? rest.substring(0, s1) : rest;
                String tail = s1 >= 0 ? rest.substring(s1 + 1) : "";
                int s2 = tail.indexOf('/');
                intent.putExtra("host", hostPort);
                intent.putExtra("share", s2 >= 0 ? tail.substring(0, s2) : tail);
                String path = s2 >= 0 ? tail.substring(s2) : "";
                intent.putExtra("folder", parentPath(path));
                if (name == null || name.length() == 0) name = fileName(path);
            } else if (lower.startsWith("http://") || lower.startsWith("https://")) {
                java.net.URL url = new java.net.URL(u);
                intent.putExtra("mode", 1);
                intent.putExtra("url", u);
                int port = url.getPort() > 0 ? url.getPort()
                        : "https".equals(url.getProtocol()) ? 443 : 80;
                intent.putExtra("host", url.getProtocol() + "://" + url.getHost()
                        + ((port == 80 || port == 443) ? "" : ":" + port));
                intent.putExtra("folder", parentPath(url.getPath()));
                if (name == null || name.length() == 0) name = fileName(url.getPath());
            } else {
                String path = lower.startsWith("file://")
                        ? android.net.Uri.parse(u).getPath() : u;
                intent.putExtra("mode", 2);
                intent.putExtra("url", path);
                intent.putExtra("folder", parentPath(path));
                if (name == null || name.length() == 0) name = fileName(path);
            }
            intent.putExtra("name", name == null ? "" : name);
            intent.putExtra("user", user);
            intent.putExtra("pass", pass);
            startActivity(intent);
            showToast("手机推送：" + name);
        } catch (Throwable t) {
            showToast("影音链接打开失败：" + t.getMessage());
        }
    }

    private String parentPath(String path) {
        if (path == null) return "";
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "";
    }

    private String fileName(String path) {
        if (path == null || path.length() == 0) return "推送播放";
        int i = path.lastIndexOf('/');
        String n = i >= 0 ? path.substring(i + 1) : path;
        try {
            n = java.net.URLDecoder.decode(n, "UTF-8");
        } catch (Exception ignored) {
        }
        return n.length() == 0 ? "推送播放" : n;
    }

    public void onPushPlaylistText(final String text) {
        handler.post(new Runnable() {
            public void run() {
                bringToFrontAndRun(new Runnable() {
                    public void run() {
                        List<Channel> list = M3uParser.parse(text);
                        if (list.size() == 0) {
                            String t = text.trim();
                            if (M3uParser.isUrl(t)) {
                                playSingle(t, "", "");
                            } else {
                                showPage(PAGE_PLAYER);
                                showCenter("没解析出链接，检查粘贴的内容");
                            }
                            return;
                        }
                        int added = mergeChannels(list, "");
                        showToast("已保存 " + list.size() + " 个链接（新增 " + added + "）");
                        int idx = indexOfUrl(list.get(0).url);
                        playIndex(idx >= 0 ? idx : 0);
                    }
                });
            }
        });
    }

    public void onImportText(final String text) {
        handler.post(new Runnable() {
            public void run() {
                List<Channel> list = M3uParser.parse(text);
                if (list.size() == 0) {
                    showToast("没解析出链接");
                    return;
                }
                int added = mergeChannels(list, "");
                showToast("导入 " + list.size() + " 条，新增 " + added + " 条");
                statusText = "已导入 " + list.size() + " 条链接";
                if (page == PAGE_HOME) refreshHome();
            }
        });
    }

    // ------------------------------------------------------------------ DLNA cast

    public void onCast(final String url, final String title) {
        handler.post(new Runnable() {
            public void run() {
                bringToFrontAndRun(new Runnable() {
                    public void run() {
                        showToast("投屏：" + (title == null || title.length() == 0
                                ? url : title));
                        handleIncomingUrl(url, title == null ? "" : title, "");
                    }
                });
            }
        });
    }

    public void onCastPlay() {
        handler.post(new Runnable() {
            public void run() { playerStart(); hideCenter(); }
        });
    }

    public void onCastPause() {
        handler.post(new Runnable() {
            public void run() { playerPause(); }
        });
    }

    public void onCastStop() {
        handler.post(new Runnable() {
            public void run() { playerPause(); goHome(); }
        });
    }

    public void onCastVolume(final int percent) {
        handler.post(new Runnable() {
            public void run() {
                try {
                    AudioManager am = (AudioManager) getSystemService(
                            Context.AUDIO_SERVICE);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int vol = Math.max(0, Math.min(max, percent * max / 100));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
                } catch (Exception ignored) {
                }
            }
        });
    }

    public String castStatus() {
        return playerIsPlaying() ? "PLAYING" : "PAUSED_PLAYBACK";
    }

    // ------------------------------------------------------------------ backup

    public String backupText() {
        StringBuilder sb = new StringBuilder();
        sb.append("#EXTM3U\n");
        sb.append("# m3u8播放器备份 ").append(channels.size()).append(" 条\n");
        synchronized (channels) {
            for (Channel c : channels) {
                String group = c.group == null || c.group.length() == 0
                        ? "全部" : c.group;
                sb.append("#EXTINF:-1 group-title=\"")
                        .append(group.replace("\"", ""))
                        .append("\",").append(c.name).append('\n');
                sb.append(c.url).append('\n');
            }
        }
        return sb.toString();
    }

    public void onApk(final byte[] data) {
        handler.post(new Runnable() {
            public void run() {
                try {
                    // 安装包必须放在安装器能读到的位置：放应用私有目录时
                    // 乐视的「应用包安装程序」读不到文件会直接崩溃
                    // （已停止运行）。优先放公共 Download 目录。
                    java.io.File apk = null;
                    try {
                        if (android.os.Environment.MEDIA_MOUNTED.equals(
                                android.os.Environment.getExternalStorageState())) {
                            java.io.File dir = android.os.Environment
                                    .getExternalStoragePublicDirectory(
                                            android.os.Environment.DIRECTORY_DOWNLOADS);
                            if (dir != null && (dir.isDirectory() || dir.mkdirs())) {
                                apk = new java.io.File(dir, "flux-install-"
                                        + System.currentTimeMillis() + ".apk");
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    if (apk == null) {
                        apk = new java.io.File(getFilesDir(), "update.apk");
                    }
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(apk);
                    fos.write(data);
                    fos.close();
                    apk.setReadable(true, false);
                    // 推的是 Flux 自己：覆盖安装必然杀进程，置标记让
                    // UpdateReceiver 在装完后自动重新打开，不停在桌面
                    try {
                        android.content.pm.PackageInfo info = getPackageManager()
                                .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                        if (info != null && getPackageName().equals(info.packageName)) {
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                    .putLong(UpdateReceiver.PREF,
                                            System.currentTimeMillis())
                                    .commit();
                        }
                    } catch (Throwable ignored) {
                    }
                    android.content.Intent intent = new android.content.Intent(
                            android.content.Intent.ACTION_VIEW);
                    intent.setDataAndType(android.net.Uri.fromFile(apk),
                            "application/vnd.android.package-archive");
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    showToast("安装包已收到，确认安装");
                    // 自更新：杀掉旧进程，避免装完还跑旧代码要装第二次
                    try {
                        android.content.pm.PackageInfo info2 = getPackageManager()
                                .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                        if (info2 != null && getPackageName().equals(info2.packageName)) {
                            handler.postDelayed(new Runnable() {
                                public void run() {
                                    android.os.Process.killProcess(
                                            android.os.Process.myPid());
                                }
                            }, 15000);
                        }
                    } catch (Throwable ignored) {
                    }
                } catch (Exception e) {
                    showToast("安装包打开失败：" + e.getMessage());
                }
            }
        });
    }

    public void onRestore(final String text) {
        handler.post(new Runnable() {
            public void run() {
                List<Channel> list = M3uParser.parse(text);
                String myName = "全部";
                for (Channel c : list) {
                    if (myName.equals(c.group)) c.group = "";
                }
                if (list.size() == 0) {
                    showToast("备份文本里没有链接");
                    return;
                }
                int added = mergeChannels(list, "");
                showToast("恢复 " + list.size() + " 条，新增 " + added + " 条");
                if (page == PAGE_HOME) refreshHome();
            }
        });
    }

    public void onStopPlayback() {
        handler.post(new Runnable() {
            public void run() {
                playerPause();
                statusText = "已停止";
                if (page == PAGE_PLAYER) {
                    showCenter("已停止播放\n用手机推送链接，或按确定键选台");
                }
            }
        });
    }

    public String statusText() {
        return statusText + "（共保存 " + channels.size() + " 个链接）";
    }

    public String listJson() {
        java.util.List<Channel> copy;
        synchronized (channels) {
            copy = new ArrayList<Channel>(channels);
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < copy.size(); i++) {
            if (i > 0) sb.append(',');
            Channel c = copy.get(i);
            sb.append("{\"name\":\"").append(jsonEsc(c.name))
                    .append("\",\"url\":\"").append(jsonEsc(c.url))
                    .append("\",\"group\":\"").append(jsonEsc(c.group))
                    .append("\",\"dead\":").append(c.dead).append("}");
        }
        sb.append(']');
        return sb.toString();
    }

    private static String jsonEsc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    public void onRename(final int index, final String name) {
        handler.post(new Runnable() {
            public void run() {
                if (index < 0 || index >= channels.size() || name.length() == 0) return;
                channels.get(index).name = name;
                savePrefs();
                notifyChannelsChanged();
                updateTopBar();
            }
        });
    }

    public void onDelete(final int index) {
        handler.post(new Runnable() {
            public void run() {
                deleteChannel(index);
            }
        });
    }

    public void onBatchDelete(final String indicesCsv) {
        handler.post(new Runnable() {
            public void run() {
                java.util.List<Integer> idx = parseIndices(indicesCsv);
                java.util.Collections.sort(idx, java.util.Collections.reverseOrder());
                for (int i : idx) deleteChannel(i);
                showToast("已删除 " + idx.size() + " 条");
            }
        });
    }

    public void onEdit(final int index, final String name, final String url,
            final String group) {
        handler.post(new Runnable() {
            public void run() {
                if (index < 0 || index >= channels.size()) return;
                Channel c = channels.get(index);
                if (name.length() > 0) c.name = name;
                if (url.length() > 0) c.url = url;
                c.group = group;
                savePrefs();
                notifyChannelsChanged();
            }
        });
    }

    public void onBatchMove(final String indicesCsv, final String group) {
        handler.post(new Runnable() {
            public void run() {
                java.util.List<Integer> idx = parseIndices(indicesCsv);
                for (int i : idx) {
                    if (i >= 0 && i < channels.size()) channels.get(i).group = group;
                }
                if (group.length() > 0) {
                    java.util.List<String> names = groupNames();
                    if (!names.contains(group)) {
                        names.add(group);
                        saveGroupNames(names);
                    }
                }
                filterTabsSignature = null;
                savePrefs();
                notifyChannelsChanged();
                showToast("已移动 " + idx.size() + " 条到" + (group.length() == 0 ? "全部" : group));
            }
        });
    }

    public void onMove(final int index, final int toIndex) {
        handler.post(new Runnable() {
            public void run() {
                if (index < 0 || index >= channels.size()
                        || toIndex < 0 || toIndex >= channels.size()) return;
                Channel c = channels.remove(index);
                channels.add(toIndex, c);
                savePrefs();
                notifyChannelsChanged();
            }
        });
    }

    private java.util.List<Integer> parseIndices(String csv) {
        java.util.List<Integer> out = new ArrayList<Integer>();
        if (csv == null) return out;
        for (String part : csv.split(",")) {
            try { out.add(Integer.parseInt(part.trim())); }
            catch (Exception ignored) {}
        }
        return out;
    }

    public void onUploadProgress(int percent, long done, long total) {
        // TV shows no upload progress (it would cover playback);
        // phone push page shows it.
    }

    public void onUploadVideo(final java.io.File file, final String name) {
        handler.post(new Runnable() {
            public void run() {
                try {
                    java.io.File dest = new java.io.File(getFilesDir(),
                            "upload-" + System.currentTimeMillis() + ".mp4");
                    java.io.FileInputStream in = new java.io.FileInputStream(file);
                    java.io.FileOutputStream out = new java.io.FileOutputStream(dest);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    in.close();
                    out.close();
                    file.delete();
                    Channel c = new Channel(name.length() > 0 ? name : "手机视频",
                            dest.getAbsolutePath());
                    channels.add(c);
                    savePrefs();
                    notifyChannelsChanged();
                    showToast("视频上传完成");
                } catch (Exception e) {
                    showToast("视频保存失败");
                }
            }
        });
    }

    public void onPlayUploaded() {
        handler.post(new Runnable() {
            public void run() {
                String latest = null;
                long latestTime = -1;
                for (Channel c : channels) {
                    if (c.url.startsWith(getFilesDir().getAbsolutePath())) {
                        long t = new java.io.File(c.url).lastModified();
                        if (t > latestTime) {
                            latestTime = t;
                            latest = c.url;
                        }
                    }
                }
                final String path = latest;
                int idx = path == null ? -1 : indexOfUrl(path);
                if (idx >= 0) {
                    bringToFrontAndRun(new Runnable() {
                        public void run() { playIndex(indexOfUrl(path)); }
                    });
                } else {
                    showToast("还没有上传的视频");
                }
            }
        });
    }

    public String parseJson(String text) {
        RoomResolver.Result result = RoomResolver.resolve(text);
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            if (result.url == null) {
                o.put("ok", false);
                o.put("msg", result.error == null ? "解析失败" : result.error);
            } else {
                o.put("ok", true);
                o.put("platform", result.platform == null ? "" : result.platform);
                o.put("title", result.title == null ? "" : result.title);
                o.put("url", result.url);
                o.put("referer", result.referer == null ? "" : result.referer);
                String src = RoomResolver.extractUrl(text);
                o.put("source", src == null ? "" : src);
                org.json.JSONArray arr = new org.json.JSONArray();
                if (result.streams != null) {
                    for (String[] st : result.streams) {
                        org.json.JSONObject item = new org.json.JSONObject();
                        item.put("quality", st[0]);
                        item.put("url", st[1]);
                        arr.put(item);
                    }
                }
                o.put("streams", arr);
            }
            return o.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"msg\":\"解析失败\"}";
        }
    }

    public byte[] screenshot() {
        final byte[][] result = new byte[1][];
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        handler.post(new Runnable() {
            public void run() {
                try {
                    // Composite every window (dialogs are separate windows,
                    // root drawing cache alone misses crash dialogs).
                    java.util.List<View> roots = new ArrayList<View>();
                    // 以当前前台 Activity 的窗口为底（影音库在前台就截影音库，
                    // 不能用已暂停的主界面窗口），再叠它上面的弹窗窗口
                    View base = null;
                    try {
                        Object ref = Class.forName("app.flux.live.FluxApp")
                                .getField("topActivity").get(null);
                        android.app.Activity top = ref == null ? null
                                : (android.app.Activity)
                                        ((java.lang.ref.WeakReference<?>) ref).get();
                        if (top != null && !top.isFinishing()) {
                            base = top.getWindow().getDecorView().getRootView();
                        }
                    } catch (Throwable ignored) {
                    }
                    if (base == null) {
                        base = getWindow().getDecorView().getRootView();
                    }
                    roots.add(base);
                    try {
                        Class<?> wmg = Class.forName(
                                "android.view.WindowManagerGlobal");
                        Object inst = wmg.getMethod("getInstance").invoke(null);
                        java.lang.reflect.Field f = wmg.getDeclaredField("mViews");
                        f.setAccessible(true);
                        java.util.List<?> views = (java.util.List<?>) f.get(inst);
                        for (Object v : views) {
                            View rv = (View) v;
                            if (rv == base) continue;
                            // 只叠弹窗类窗口（尺寸小于全屏或带焦点），
                            // 其它 Activity 的整屏窗口不画，免得盖住前台
                            if (rv.getWindowVisibility() == View.VISIBLE
                                    && rv.getVisibility() == View.VISIBLE
                                    && (rv.getWidth() < base.getWidth()
                                            || rv.getHeight() < base.getHeight())) {
                                roots.add(rv);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    int w = 0;
                    int h = 0;
                    for (View r : roots) {
                        w = Math.max(w, r.getWidth());
                        h = Math.max(h, r.getHeight());
                    }
                    android.graphics.Bitmap bmp = android.graphics.Bitmap
                            .createBitmap(w, h,
                                    android.graphics.Bitmap.Config.ARGB_8888);
                    android.graphics.Canvas canvas =
                            new android.graphics.Canvas(bmp);
                    for (View r : roots) {
                        // 直接 draw 到软件画布：drawing cache 在硬件加速下
                        // 经常拿不到弹窗内容（闪退原因弹窗截不到就是这个）
                        int[] loc = new int[2];
                        r.getLocationOnScreen(loc);
                        canvas.save();
                        canvas.translate(loc[0], loc[1]);
                        try {
                            r.draw(canvas);
                        } catch (Throwable ignored) {
                        }
                        canvas.restore();
                    }
                    java.io.ByteArrayOutputStream bos =
                            new java.io.ByteArrayOutputStream();
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, bos);
                    result[0] = bos.toByteArray();
                } catch (Throwable ignored) {
                }
                latch.countDown();
            }
        });
        try { latch.await(5, java.util.concurrent.TimeUnit.SECONDS); }
        catch (Exception ignored) {}
        return result[0];
    }

    public void startHealthCheck() {
        handler.post(new Runnable() {
            public void run() { checkLinksHealth(); }
        });
    }

    public String healthJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"running\":").append(healthRunning)
                .append(",\"alive\":").append(healthAlive)
                .append(",\"dead\":").append(healthDead)
                .append(",\"done\":").append(healthDone)
                .append(",\"total\":").append(channels.size())
                .append(",\"ms\":{");
        boolean first = true;
        for (java.util.Map.Entry<Integer, Long> e : healthMs.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("\"").append(e.getKey()).append("\":").append(e.getValue());
        }
        sb.append("}}");
        return sb.toString();
    }

    public String storageJson() {
        try {
            android.os.StatFs sf = new android.os.StatFs(
                    getFilesDir().getAbsolutePath());
            long block = sf.getBlockSize();
            long free = sf.getAvailableBlocks() * block;
            long total = sf.getBlockCount() * block;
            return "{\"free\":" + free + ",\"total\":" + total + "}";
        } catch (Exception e) {
            return "{\"free\":0,\"total\":0}";
        }
    }

    public String airplayLogText() {
        try {
            java.io.File file = new java.io.File(getFilesDir(), "airplay.log");
            if (!file.exists()) return "暂无日志";
            long length = file.length();
            int wanted = (int) Math.min(length, 64 * 1024);
            byte[] all = new byte[wanted];
            java.io.RandomAccessFile in = new java.io.RandomAccessFile(file, "r");
            in.seek(length - wanted);
            int read = 0;
            while (read < wanted) {
                int n = in.read(all, read, wanted - read);
                if (n < 0) break;
                read += n;
            }
            in.close();
            String text = new String(all, 0, read, "UTF-8");
            if (length > wanted) {
                int newline = text.indexOf('\n');
                if (newline >= 0) text = text.substring(newline + 1);
            }
            return text.length() > 16000 ? text.substring(text.length() - 16000) : text;
        } catch (Exception e) {
            return "日志读取失败: " + e;
        }
    }

    public void clearAirplayLog() {
        io.github.airplayreceiver.android.ReceiverService.clearLog(this);
    }

    /** 后端影音页添加服务器：解析地址后写入影音库服务器列表 */
    public String addLibraryServer(int mode, String name, String host, String share,
                                   String user, String pass) {
        try {
            if (host == null || host.trim().length() == 0) return "请填写地址";
            host = host.trim();
            share = share == null ? "" : share.trim();
            if (mode == 0) {
                // 容错：smb://主机/共享、主机/共享、\\主机\共享
                String h = host.replace('\\', '/');
                if (h.toLowerCase().startsWith("smb://")) h = h.substring(6);
                while (h.startsWith("/")) h = h.substring(1);
                int slash = h.indexOf('/');
                if (slash >= 0) {
                    if (share.length() == 0) {
                        String tail = h.substring(slash + 1);
                        int s2 = tail.indexOf('/');
                        share = s2 >= 0 ? tail.substring(0, s2) : tail;
                    }
                    h = h.substring(0, slash);
                }
                host = h;
                if (host.length() == 0) return "地址无效";
            } else {
                if (!host.startsWith("http://") && !host.startsWith("https://")) {
                    host = "http://" + host;
                }
                share = "";
            }
            Class<?> cfg = Class.forName("app.flux.live.lumo.Config");
            cfg.getMethod("addHistory", android.content.Context.class, String.class,
                    int.class, String.class, String.class, String.class, String.class)
                    .invoke(null, this, name == null ? "" : name, mode, host, share,
                            user == null ? "" : user, pass == null ? "" : pass);
            final String show = (name != null && name.length() > 0) ? name : host;
            handler.post(new Runnable() {
                public void run() {
                    showToast("影音库已添加服务器：" + show);
                    sendBroadcast(new Intent("app.flux.live.LIBRARY_SERVERS_CHANGED"));
                }
            });
            return null;
        } catch (Throwable t) {
            return "添加失败：" + t.getMessage();
        }
    }

    /** 后端影音页编辑服务器（密码留空 = 不改原密码） */
    public String updateLibraryServer(String id, int mode, String name, String host,
                                      String share, String user, String pass) {
        try {
            if (id == null || id.length() == 0) return "记录不存在";
            if (host == null || host.trim().length() == 0) return "请填写地址";
            host = host.trim();
            share = share == null ? "" : share.trim();
            if (mode == 0) {
                String h = host.replace('\\', '/');
                if (h.toLowerCase().startsWith("smb://")) h = h.substring(6);
                while (h.startsWith("/")) h = h.substring(1);
                int slash = h.indexOf('/');
                if (slash >= 0) {
                    if (share.length() == 0) {
                        String tail = h.substring(slash + 1);
                        int s2 = tail.indexOf('/');
                        share = s2 >= 0 ? tail.substring(0, s2) : tail;
                    }
                    h = h.substring(0, slash);
                }
                host = h;
                if (host.length() == 0) return "地址无效";
            } else {
                if (!host.startsWith("http://") && !host.startsWith("https://")) {
                    host = "http://" + host;
                }
                share = "";
            }
            Class<?> cfg = Class.forName("app.flux.live.lumo.Config");
            if (pass == null || pass.length() == 0) {
                Object cur = cfg.getMethod("findHistory",
                        android.content.Context.class, String.class).invoke(null, this, id);
                if (cur == null) return "这条记录已被删除";
                pass = strField(cur.getClass(), cur, "pass");
            }
            Object ok = cfg.getMethod("updateHistoryById", android.content.Context.class,
                    String.class, String.class, int.class, String.class, String.class,
                    String.class, String.class)
                    .invoke(null, this, id, name == null ? "" : name, mode, host, share,
                            user == null ? "" : user, pass);
            if (!Boolean.TRUE.equals(ok)) return "这条记录已被删除，未保存";
            handler.post(new Runnable() {
                public void run() {
                    sendBroadcast(new Intent("app.flux.live.LIBRARY_SERVERS_CHANGED"));
                }
            });
            return null;
        } catch (Throwable t) {
            return "保存失败：" + t.getMessage();
        }
    }

    public String libraryServersJson() {
        try {
            Class<?> cfg = Class.forName("app.flux.live.lumo.Config");
            java.util.List<?> list = (java.util.List<?>) cfg
                    .getMethod("getHistory", android.content.Context.class)
                    .invoke(null, this);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                Object h = list.get(i);
                Class<?> hc = h.getClass();
                if (i > 0) sb.append(',');
                sb.append("{\"id\":\"").append(jsonEsc(strField(hc, h, "id"))).append("\"");
                sb.append(",\"mode\":").append(hc.getField("mode").getInt(h));
                sb.append(",\"name\":\"").append(jsonEsc(strField(hc, h, "name"))).append("\"");
                sb.append(",\"host\":\"").append(jsonEsc(strField(hc, h, "host"))).append("\"");
                sb.append(",\"share\":\"").append(jsonEsc(strField(hc, h, "share"))).append("\"");
                sb.append(",\"user\":\"").append(jsonEsc(strField(hc, h, "user"))).append("\"}");
            }
            return sb.append(']').toString();
        } catch (Throwable t) {
            return "[]";
        }
    }

    private String strField(Class<?> c, Object o, String field) {
        try {
            Object v = c.getField(field).get(o);
            return v == null ? "" : v.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    public String libraryLogText() {
        try {
            Object text = Class.forName("app.flux.live.lumo.LogBus")
                    .getMethod("tail", int.class).invoke(null, 300);
            String t = text == null ? "" : text.toString();
            return t.trim().length() == 0 ? "暂无日志" : t;
        } catch (Throwable t) {
            return "日志读取失败: " + t;
        }
    }

    public void clearLibraryLog() {
        try {
            Class.forName("app.flux.live.lumo.LogBus")
                    .getMethod("clearAbnormal").invoke(null);
        } catch (Throwable ignored) {
        }
    }

    public void onPlayIndex(final int index) {
        handler.post(new Runnable() {
            public void run() {
                bringToFrontAndRun(new Runnable() {
                    public void run() { playIndex(index); }
                });
            }
        });
    }

    private void deleteChannel(int index) {
        if (index < 0 || index >= channels.size()) return;
        boolean wasCurrent = index == currentIndex;
        String url = channels.get(index).url;
        if (url.startsWith(getFilesDir().getAbsolutePath())) {
            try { new java.io.File(url).delete(); } catch (Exception ignored) {}
        }
        java.util.Iterator<Channel> it = channels.iterator();
        int removedBefore = 0;
        int pos = 0;
        while (it.hasNext()) {
            Channel c = it.next();
            if (url.equals(c.url)) {
                if (pos < currentIndex) removedBefore++;
                if (pos == currentIndex) wasCurrent = true;
                it.remove();
            }
            pos++;
        }
        currentIndex -= removedBefore;
        if (wasCurrent) {
            currentIndex = -1;
            releasePlayer();
            playToken++;
            prepared = false;
            handler.removeCallbacks(bitrateTick);
            bitrateView.setVisibility(View.GONE);
            hideCenter();
            statusText = "未播放";
        }
        savePrefs();
        notifyChannelsChanged();
    }

    private void bringToFrontAndRun(Runnable r) {
        if (resumed) {
            r.run();
        } else {
            pendingPush = r;
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(intent);
        }
    }

    // ------------------------------------------------------------------ keys

    private long okDownAt;
    private String lastKeyInfo = "";
    private long backAt;
    private boolean okLongFired;
    private final Runnable okLongPress = new Runnable() {
        public void run() {
            okLongFired = true;
            showToast("长按已触发");
            showList();
        }
    };

    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                || keyCode == KeyEvent.KEYCODE_BUTTON_A
                || keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) {
            okLongFired = true;
            if (page == PAGE_HOME) { homeOkLongPress.run(); return true; }
            if (page == PAGE_PLAYER && !listVisible()) { showList(); return true; }
        }
        return super.onKeyLongPress(keyCode, event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        lastKeyInfo = "键码 " + event.getKeyCode() + " 动作 " + event.getAction()
                + " 重复 " + event.getRepeatCount() + " 页 " + page;
        int rawCode = event.getKeyCode();
        boolean okKey = rawCode == KeyEvent.KEYCODE_DPAD_CENTER
                || rawCode == KeyEvent.KEYCODE_ENTER
                || rawCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                || rawCode == KeyEvent.KEYCODE_BUTTON_A
                || rawCode == KeyEvent.KEYCODE_BUTTON_SELECT;
        if (okKey && page == PAGE_HOME && gridView != null
                && gridView.getVisibility() == View.VISIBLE
                && (getCurrentFocus() == gridView
                || (getCurrentFocus() != null
                && getCurrentFocus().getParent() == gridView))) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() > 0 && !okLongFired
                    && System.currentTimeMillis() - okDownAt >= 600) {
                handler.removeCallbacks(homeOkLongPress);
                homeOkLongPress.run();
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0) {
                okDownAt = System.currentTimeMillis();
                okLongFired = false;
                handler.postDelayed(homeOkLongPress, 600);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(homeOkLongPress);
                if (okLongFired) return true;
                if (System.currentTimeMillis() - okDownAt >= 600) {
                    homeOkLongPress.run();
                    return true;
                }
            }
        }
        if (okKey && page == PAGE_PLAYER && !listVisible()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() > 0 && !okLongFired
                    && System.currentTimeMillis() - okDownAt >= 600) {
                handler.removeCallbacks(okLongPress);
                okLongPress.run();
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0) {
                okDownAt = System.currentTimeMillis();
                okLongFired = false;
                handler.postDelayed(okLongPress, 600);
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(okLongPress);
                if (!okLongFired
                        && System.currentTimeMillis() - okDownAt >= 600) {
                    okLongPress.run();
                } else if (!okLongFired) {
                    View f = getCurrentFocus();
                    if (bottomBox.getVisibility() == View.VISIBLE && f != null
                            && f.getParent() == controlBar) {
                        f.performClick();
                    } else {
                        togglePause();
                    }
                }
                return true;
            }
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event);
        }
        int code = event.getKeyCode();
        if (page == PAGE_HOME && getCurrentFocus() != null
                && (code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_UP)) {
            // 首页焦点链写死：设置↔直播/影音库↔分组栏↔搜索框↔频道网格
            // （旧逻辑下键一律跳网格，海信上网格为空时焦点原地不动）
            View f = getCurrentFocus();
            boolean down = code == KeyEvent.KEYCODE_DPAD_DOWN;
            View target = null;
            if (f == homeSettingsBtn) {
                target = down ? homeLiveTab : null;
            } else if (f == homeLiveTab) {
                target = down ? filterChild(0) : homeSettingsBtn;
            } else if (f == homeLibraryTab) {
                target = down ? filterChild(1) : homeSettingsBtn;
            } else if (filterRow != null && f.getParent() == filterRow) {
                if (down) {
                    target = homeSearchBox;
                } else {
                    int idx = filterRow.indexOfChild(f);
                    target = idx == 1 ? homeLibraryTab : homeLiveTab;
                }
            } else if (f == homeSearchBox) {
                target = down ? gridView : filterChild(0);
            }
            if (target != null) {
                target.requestFocus();
                return true;
            }
            if (f != gridView) return true;
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (page == PAGE_HOME && gridView != null
                    && gridView.getVisibility() == View.VISIBLE) {
                homeOkLongPress.run();
            } else if (page == PAGE_PLAYER) {
                if (listVisible()) hideList(); else showList();
            } else {
                openSettings();
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (page == PAGE_SETTINGS) {
                showPage(settingsReturnPage);
                return true;
            }
            if (page == PAGE_PLAYER) {
                if (!listVisible()
                        && System.currentTimeMillis() - backAt > 3000) {
                    backAt = System.currentTimeMillis();
                    handler.removeCallbacks(hideOverlay);
                    hideOverlay.run();
                    if (toast != null) toast.cancel();
                    toast = Toast.makeText(this, "再按一次返回桌面",
                            Toast.LENGTH_SHORT);
                    toast.show();
                    return true;
                }
                if (listVisible()) {
                    hideList();
                    showOverlayTemporarily();
                } else {
                    backAt = 0;
                    goHome();
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        if (page != PAGE_PLAYER) {
            return super.dispatchKeyEvent(event);
        }
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) {
            numberBuffer += (code - KeyEvent.KEYCODE_0);
            showToast("频道 " + numberBuffer);
            handler.removeCallbacks(numberJump);
            handler.postDelayed(numberJump, 1200);
            return true;
        }
        boolean navFocused = bottomBox.getVisibility() == View.VISIBLE
                && getCurrentFocus() != null
                && getCurrentFocus().getParent() == controlBar;
        if (navFocused && (code == KeyEvent.KEYCODE_DPAD_LEFT
                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            int cur = controlBar.indexOfChild(getCurrentFocus());
            int next = cur + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
            if (next < 0) next = 0;
            if (next >= controlBar.getChildCount()) {
                next = controlBar.getChildCount() - 1;
            }
            lastNavIndex = next;
            getSharedPreferences("flux", MODE_PRIVATE).edit()
                    .putInt("lastNavIndex", lastNavIndex).apply();
            controlBar.getChildAt(next).requestFocus();
            showOverlayTemporarily();
            return true;
        }
        if (navFocused && (code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER)) {
            showOverlayTemporarily();
            return super.dispatchKeyEvent(event);
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (!listVisible()) {
                    showList();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                if (!listVisible()) {
                    switchChannel(-1);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (!listVisible()) {
                    if (bottomBox.getVisibility() != View.VISIBLE) {
                        showOverlayTemporarily();
                        if (controlBar.getChildCount() > 0) {
                            controlBar.getChildAt(Math.min(lastNavIndex, controlBar.getChildCount() - 1)).requestFocus();
                        }
                    } else if (!navFocused) {
                        if (controlBar.getChildCount() > 0) {
                            controlBar.getChildAt(Math.min(lastNavIndex, controlBar.getChildCount() - 1)).requestFocus();
                        }
                        showOverlayTemporarily();
                    } else {
                        switchChannel(1);
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                if (!listVisible()) {
                    switchChannel(1);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (!listVisible()) { seekBy(-30000); return true; }
                return super.dispatchKeyEvent(event);
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (!listVisible()) { seekBy(30000); return true; }
                return super.dispatchKeyEvent(event);
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                togglePause();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (hasPlayer() && !playerIsPlaying()) togglePause();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (hasPlayer() && playerIsPlaying()) togglePause();
                return true;
            case KeyEvent.KEYCODE_INFO:
                showOverlayTemporarily();
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    private void switchChannel(int delta) {
        if (channels.size() == 0) {
            showToast("暂无链接");
            return;
        }
        int next = currentIndex + delta;
        if (next < 0) next = channels.size() - 1;
        if (next >= channels.size()) next = 0;
        playIndex(next);
    }

    private void seekBy(long ms) {
        if (!hasPlayer()) return;
        try {
            long duration = player != null ? player.getDuration() : nativePlayer.getDuration();
            if (duration <= 0) {
                showToast("直播不能快进快退");
                return;
            }
            long target = (player != null ? player.getCurrentPosition()
                    : nativePlayer.getCurrentPosition()) + ms;
            if (target < 0) target = 0;
            if (target > duration) target = duration;
            if (player != null) player.seekTo(target);
            else nativePlayer.seekTo((int) target);
            showToast((target / 60000) + ":" + String.format("%02d", (target / 1000) % 60)
                    + " / " + (duration / 60000) + ":"
                    + String.format("%02d", (duration / 1000) % 60));
        } catch (Exception ignored) {
        }
    }

    private void togglePause() {
        if (!hasPlayer()) return;
        if (playerIsPlaying()) {
            playerPause();
            statusText = "已暂停";
            showCenter("已暂停\n按播放键继续");
        } else {
            playerStart();
            hideCenter();
            if (currentIndex >= 0 && currentIndex < channels.size()) {
                statusText = "正在播放 " + channels.get(currentIndex).name;
            }
        }
    }

    // ------------------------------------------------------------------ edit / clear / QR



    private void checkLinksHealth() {
        if (healthRunning) return;
        healthRunning = true;
        healthAlive = 0;
        healthDead = 0;
        healthDone = 0;
        healthMs.clear();
        showToast("正在检测 " + channels.size() + " 条链接…");
        new Thread(new Runnable() {
            public void run() {
                int alive = 0;
                int dead = 0;
                java.util.List<Channel> copy = new ArrayList<Channel>(channels);
                for (int idx = 0; idx < copy.size(); idx++) {
                    Channel c = copy.get(idx);
                    long t0 = System.currentTimeMillis();
                    if (RoomResolver.isRoomUrl(c.url)) continue;
                    try {
                        String url = HuyaSigner.isHuya(c.url)
                                ? HuyaSigner.resign(c.url) : c.url;
                        String body = Fetcher.fetchText(url,
                                effectiveReferer(c), effectiveUserAgent(c));
                        c.dead = body == null || body.length() == 0;
                    } catch (Exception e) {
                        c.dead = true;
                    }
                    if (c.dead) dead++; else alive++;
                    healthMs.put(idx, System.currentTimeMillis() - t0);
                    healthAlive = alive;
                    healthDead = dead;
                    healthDone = idx + 1;
                }
                healthRunning = false;
                final int a = alive;
                final int d = dead;
                handler.post(new Runnable() {
                    public void run() {
                        savePrefs();
                        notifyChannelsChanged();
                        showToast("检测完成：可用 " + a + "，失效 " + d);
                    }
                });
            }
        }).start();
    }


    private float playSpeed = 1.0f;
    private boolean buffering;
    private int lastNavIndex;

    private void showSpeedOptions() {
        final float[] speeds = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
        String[] labels = new String[speeds.length];
        for (int i = 0; i < speeds.length; i++) {
            labels[i] = speeds[i] + "x"
                    + (Math.abs(speeds[i] - playSpeed) < 0.01f ? "  ✓" : "");
        }
        AlertDialog speedDialog = new AlertDialog.Builder(this).setTitle("倍速")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        playSpeed = speeds[which];
                        if (player != null) {
                            try { player.setSpeed(playSpeed); }
                            catch (Throwable ignored) { }
                        }
                        showToast("倍速：" + playSpeed + "x");
                    }
                }).create();
        styleDialog(speedDialog);
        speedDialog.show();
    }

    private void showAspectOptions() {
        String[] labels = {"原始", "铺满", "拉伸"};
        for (int i = 0; i < labels.length; i++) {
            if (i == aspectMode) labels[i] += "  ✓";
        }
        AlertDialog aspectDialog = new AlertDialog.Builder(this).setTitle("画面比例")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        aspectMode = which;
                        savePrefs();
                        layoutSurface();
                        showToast("画面比例：" + aspectName());
                    }
                }).create();
        styleDialog(aspectDialog);
        aspectDialog.show();
    }

    private void showSleepOptions() {
        final int[] options = {0, 30, 60, 90, 120};
        String[] labels = {"关", "30分钟", "60分钟", "90分钟", "120分钟"};
        for (int i = 0; i < options.length; i++) {
            if (options[i] == sleepMinutes) labels[i] += "  ✓";
        }
        AlertDialog sleepDialog = new AlertDialog.Builder(this).setTitle("定时关闭")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        sleepMinutes = options[which];
                        savePrefs();
                        handler.removeCallbacks(sleepTimer);
                        if (sleepMinutes > 0) {
                            handler.postDelayed(sleepTimer,
                                    sleepMinutes * 60L * 1000);
                            showToast("定时关闭：" + sleepMinutes + " 分钟");
                        } else {
                            showToast("定时关闭：关");
                        }
                    }
                }).create();
        styleDialog(sleepDialog);
        sleepDialog.show();
    }



    private void showPlaybackInfo() {
        if (currentIndex < 0 || currentIndex >= channels.size()) return;
        Channel c = channels.get(currentIndex);
        StringBuilder sb = new StringBuilder();
        sb.append("名字：").append(c.name).append("\n");
        sb.append("分组：").append(c.group == null || c.group.length() == 0
                ? "全部" : c.group).append("\n");
        sb.append("链接：").append(c.url).append("\n");
        try {
            if (player != null) {
                sb.append("码率：").append(player.getBitRate() / 1000).append(" kbps\n");
                sb.append("网速：").append(player.getTcpSpeed() / 1024).append(" KB/s\n");
                sb.append("分辨率：").append(player.getVideoWidth())
                        .append("x").append(player.getVideoHeight()).append("\n");
                sb.append("已播：").append(player.getCurrentPosition() / 1000)
                        .append(" 秒");
            }
        } catch (Exception ignored) {
        }
        new AlertDialog.Builder(this)
                .setTitle("播放信息")
                .setMessage(sb.toString())
                .setPositiveButton("关闭", null)
                .show();
    }

    private void showEditDialog(final int index) {
        if (index < 0 || index >= channels.size()) return;
        final Channel c = channels.get(index);
        new AlertDialog.Builder(this)
                .setTitle(c.name)
                .setItems(new String[]{"删除", "播放", c.favorite ? "取消收藏" : "收藏", "置顶",
                        "编辑", "复制一条", "复制链接", "移动到分组",
                        "上移", "下移"},
                        new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            deleteChannel(index);
                            showToast("已删除");
                        } else if (which == 1) {
                            playIndex(index);
                        } else if (which == 2) {
                            c.favorite = !c.favorite;
                            savePrefs();
                            notifyChannelsChanged();
                        } else if (which == 3) {
                            Channel moved = channels.remove(index);
                            channels.add(0, moved);
                            if (currentIndex == index) currentIndex = 0;
                            else if (currentIndex >= 0 && currentIndex < index) currentIndex++;
                            savePrefs();
                            notifyChannelsChanged();
                        } else if (which == 4) {
                            showRenameDialog(index);
                        } else if (which == 5) {
                            Channel copy = new Channel(c.name, c.url);
                            copy.group = c.group;
                            copy.referer = c.referer;
                            channels.add(index + 1, copy);
                            savePrefs();
                            notifyChannelsChanged();
                            showToast("已复制一条");
                        } else if (which == 6) {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager)
                                            getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData
                                    .newPlainText("url", c.url));
                            showToast("链接已复制");
                        } else if (which == 7) {
                            showMoveToGroupDialog(index);
                        } else if (which == 8) {
                            if (index > 0) {
                                Channel moved = channels.remove(index);
                                channels.add(index - 1, moved);
                                savePrefs();
                                notifyChannelsChanged();
                            }
                        } else if (which == 9) {
                            if (index < channels.size() - 1) {
                                Channel moved = channels.remove(index);
                                channels.add(index + 1, moved);
                                savePrefs();
                                notifyChannelsChanged();
                            }
                        }
                    }
                })
                .show();
    }

    private void showRenameDialog(final int index) {
        if (index < 0 || index >= channels.size()) return;
        final Channel c = channels.get(index);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(6));
        TextView nameLabel = text("名字", 15, 0xFF888888);
        box.addView(nameLabel);
        final EditText nameEdit = new EditText(this);
        styleEditText(nameEdit);
        nameEdit.setText(c.name);
        nameEdit.setSelection(nameEdit.getText().length());
        box.addView(nameEdit);
        TextView urlLabel = text("链接", 15, 0xFF888888);
        urlLabel.setPadding(0, dp(12), 0, 0);
        box.addView(urlLabel);
        final EditText urlEdit = new EditText(this);
        styleEditText(urlEdit);
        urlEdit.setText(c.url);
        box.addView(urlEdit);
        new AlertDialog.Builder(this)
                .setTitle("编辑链接")
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        String newName = nameEdit.getText().toString().trim();
                        String newUrl = urlEdit.getText().toString().trim();
                        if (newUrl.length() == 0) {
                            showToast("链接不能为空");
                            return;
                        }
                        int dup = indexOfUrl(newUrl);
                        if (dup >= 0 && dup != index) {
                            channels.remove(index);
                            if (currentIndex > index) currentIndex--;
                            Channel target = channels.get(indexOfUrl(newUrl));
                            if (newName.length() > 0) target.name = newName;
                        } else {
                            c.url = newUrl;
                            if (newName.length() > 0) c.name = newName;
                        }
                        savePrefs();
                        notifyChannelsChanged();
                        updateTopBar();
                        showToast("已保存");
                    }
                })
                .setNeutralButton("删除", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        deleteChannel(index);
                        showToast("已删除");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private Bitmap makeQrBitmap(String text, int px) {
        try {
            QrCode qr = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
            int border = 2;
            int modules = qr.size + border * 2;
            int scale = Math.max(1, px / modules);
            int size = modules * scale;
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    int mx = x / scale - border;
                    int my = y / scale - border;
                    boolean dark = mx >= 0 && mx < qr.size && my >= 0 && my < qr.size
                            && qr.getModule(mx, my);
                    pixels[y * size + x] = dark ? Color.BLACK : Color.WHITE;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            bmp.setPixels(pixels, 0, size, 0, 0, size, size);
            return bmp;
        } catch (Throwable e) {
            return null;
        }
    }

    private void showPushDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(24), dp(20), dp(24), dp(16));
        ImageView qr = new ImageView(this);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(dp(260), dp(260));
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qr.setLayoutParams(qrLp);
        qr.setBackgroundColor(Color.WHITE);
        qr.setPadding(dp(8), dp(8), dp(8), dp(8));
        Bitmap bmp = makeQrBitmap(pushAddress(), dp(260));
        if (bmp != null) qr.setImageBitmap(bmp);
        box.addView(qr);
        TextView addr = text(pushAddress(), 24, 0xFF4FC3F7);
        addr.setGravity(Gravity.CENTER);
        addr.setPadding(0, dp(14), 0, dp(6));
        box.addView(addr);
        TextView tip = text("手机扫码或输入地址", 16, 0xFF888888);
        tip.setGravity(Gravity.CENTER);
        box.addView(tip);
        new AlertDialog.Builder(this)
                .setTitle("手机推送")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }

    // ------------------------------------------------------------------ network info

    private String pushAddress() {
        String ip = localIp();
        if (ip == null) return "电视未联网";
        return "http://" + ip + ":" + PushServer.PORT;
    }

    private String localIp() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "."
                                + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ crash log

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable ex) {
                try {
                    StringWriter sw = new StringWriter();
                    ex.printStackTrace(new PrintWriter(sw));
                    FileOutputStream fos = new FileOutputStream(
                            new File(getFilesDir(), "crash.txt"));
                    fos.write(sw.toString().getBytes("UTF-8"));
                    fos.close();
                } catch (Throwable ignored) {
                }
                if (previous != null) previous.uncaughtException(thread, ex);
            }
        });
    }

    private void showLastCrashIfAny() {
        try {
            File f = new File(getFilesDir(), "crash.txt");
            if (!f.exists()) return;
            FileInputStream fis = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 8192)];
            int n = fis.read(buf);
            fis.close();
            f.delete();
            if (n <= 0) return;
            String log = new String(buf, 0, n, "UTF-8");
            String[] lines = log.split("\n");
            StringBuilder brief = new StringBuilder();
            for (int i = 0; i < lines.length && i < 8; i++) {
                brief.append(lines[i]).append('\n');
            }
            new AlertDialog.Builder(this)
                    .setTitle("上次闪退原因")
                    .setMessage(brief.toString())
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LOW_PROFILE);
        if (page == PAGE_HOME) refreshHome();
        if (pendingPush != null) {
            Runnable r = pendingPush;
            pendingPush = null;
            handler.postDelayed(r, 300);
        } else if (hasPlayer() && wasPlayingBeforePause && page == PAGE_PLAYER) {
            playerStart();
            wasPlayingBeforePause = false;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (hasPlayer()) {
            wasPlayingBeforePause = playerIsPlaying();
            if (wasPlayingBeforePause) playerPause();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (dlnaReceiver != null) { try { dlnaReceiver.stop(); } catch (Exception ignored) {} }
        super.onDestroy();
        if (pushServer != null) pushServer.stop();
        if (hlsRelay != null) hlsRelay.stop();
        releasePlayer();
    }
}
