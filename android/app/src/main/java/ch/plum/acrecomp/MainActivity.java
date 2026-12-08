package ch.plum.acrecomp;

import android.app.Activity;
import android.content.Intent;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.IBinder;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Host activity for the statically recompiled AssassinsCreed_Dx9.exe.
 *
 * The game renders into a full-screen SurfaceView (Direct3D 9 -> DXVK -> Vulkan);
 * a status/log overlay covers it until the first frame is presented and comes
 * back when the game stops. The device gamepad is reported to the game as
 * XInput controller 0, a hardware keyboard as Windows key input.
 *
 * Game files live in the app's external files dir (AssassinsCreed/); they are never
 * bundled. The start screen (Launcher) imports them from the player's own installation,
 * picked as a folder or a ZIP (GameImporter). A development import can pull them from a
 * LAN URL given as the "import_url" intent extra (manifest.txt lists relative paths).
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {
    static final String TAG = "ACRecomp";
    static { System.loadLibrary("acrecomp"); }

    static native void nativeStart(String exePath, String gameDir, String userDir, String tempDir);
    static native String nativeStatus();
    static native String nativeLogTail();
    static native void nativeSetSurface(Surface surface);
    static native int nativePresentCount();
    static native String nativeDriverInfo();
    static native void nativePad(int index, boolean connected, int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    static native void nativeKey(int vk, boolean down);
    static native void nativeMouse(float nx, float ny, int buttons, int wheel);
    static native void nativeMouseRelative(int dx, int dy);
    static native void nativeSetMaxFps(int fps);
    static native void nativeSetEnv(String key, String value);
    static native void nativePause(boolean paused);
    static native boolean nativeIsLazyJit();
    static native long[] nativeJitStats();
    static native int nativeClearJitCache(String dir);

    private TextView status, log, hudView;
    private SurfaceView gameView;
    Surface surfaceHolderSurface() { return gameView != null ? gameView.getHolder().getSurface() : null; }
    private View overlay;
    private Launcher launcher;
    private SharedPreferences prefs;
    private volatile GameImporter importer;
    static final int REQ_TREE = 11, REQ_ZIP = 12, REQ_DRIVER_ZIP = 13;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private static boolean started;      // the game runs once per process, whatever happens to the activity
    private boolean surfaceReady, startPending, overlayPinned, resumed;

    // Touch = mouse cursor (see onCreate): delayed press, minimum hold
    private float touchX, touchY;
    private boolean touchDown, touchUpPending;
    private long touchDownAt;
    private final Runnable touchRelease = () -> { touchDown = false; touchUpPending = false; nativeMouse(touchX, touchY, 0, 0); };
    private final Runnable touchPress = () -> {
        touchDown = true; touchDownAt = SystemClock.uptimeMillis();
        nativeMouse(touchX, touchY, 1, 0);
        if (touchUpPending) ui.postDelayed(touchRelease, 70);
    };

    // XInput state mirrored from Android input events: up to 4 controllers, one slot (XInput
    // user index) per physical device; the on-screen touch pad is a device of its own.
    static final int PADS = 4, NO_DEVICE = Integer.MIN_VALUE, TOUCH_DEVICE = -1000;
    private final int[] slotDevice = { NO_DEVICE, NO_DEVICE, NO_DEVICE, NO_DEVICE };
    private final int[][] pad = new int[PADS][8];      // buttons, hat, lt, rt, lx, ly, rx, ry
    private TouchPad touchPad;
    private TextSink textSink;
    private TextView kbdButton, padToggleButton, editControlsButton, editorSettingsButton, editorDeleteButton, editorAddButton, editorDoneButton;
    private boolean editorPadWasVisible;
    private boolean touchOverlayOverride, touchOverlayUserState;
    private int lastPresentCount; private long lastFpsSampleMs; private float measuredFps;
    private long lastCpuTotal, lastCpuIdle;
    private long lastHpmActive = -1, lastHpmTotal = -1;
    private final java.util.HashMap<String, long[]> cpuTimeInState = new java.util.HashMap<>();
    private float cpuEma = -1f;
    private static final int GPU_PERCENT = 0, GPU_BUSY_TOTAL = 1;
    private boolean gpuProbed;
    private long gpuLastProbeMs;
    private File gpuUsageFile;
    private int gpuUsageKind;
    private float gpuEma = -1f;
    private long energyPrevNWh = -1, energyPrevMs;
    private float powerEma = -1f;
    private static MainActivity current;
    private static final int SHIZUKU_GPU_PERMISSION_REQUEST = 7403;
    private volatile IShizukuGpuService shizukuGpuService;
    private volatile int shizukuGpuValue = -1;
    private final ScheduledExecutorService gpuMetricsExecutor = Executors.newSingleThreadScheduledExecutor();
    private Shizuku.UserServiceArgs shizukuGpuArgs;
    private boolean shizukuGpuBound;
    private final Shizuku.OnRequestPermissionResultListener shizukuPermissionListener = (requestCode, grantResult) -> {
        if (requestCode != SHIZUKU_GPU_PERMISSION_REQUEST) return;
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("gpu_shizuku_enabled", true).apply();
            bindShizukuGpuService();
        } else {
            android.widget.Toast.makeText(this, "Shizuku permission denied; GPU remains N/A", android.widget.Toast.LENGTH_LONG).show();
        }
    };
    private final ServiceConnection shizukuGpuConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            shizukuGpuService = IShizukuGpuService.Stub.asInterface(service);
            shizukuGpuBound = true;
            if (gpuMetricsExecutor.isShutdown()) return;
            gpuMetricsExecutor.scheduleWithFixedDelay(() -> {
                IShizukuGpuService remote = shizukuGpuService;
                if (remote == null) return;
                try { shizukuGpuValue = remote.readGpuUtilization(); }
                catch (Exception e) { Log.w(TAG, "Shizuku GPU read", e); shizukuGpuValue = -1; }
            }, 0, 1500, TimeUnit.MILLISECONDS);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            shizukuGpuService = null;
            shizukuGpuBound = false;
            shizukuGpuArgs = null;
            shizukuGpuValue = -1;
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener);
        prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        S.apply(this, Launcher.get(prefs, "lang"));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout frame = new FrameLayout(this);
        SurfaceView sv = new SurfaceView(this);
        gameView = sv;
        sv.getHolder().addCallback(this);
        // Touch screen and mouse = the Windows cursor. A touch moves the cursor there and
        // holds the left button; with a mouse the cursor follows it.
        sv.setOnTouchListener((v, e) -> {
            if (!started || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
            float nx = e.getX() / v.getWidth(), ny = e.getY() / v.getHeight();
            boolean mouse = (e.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE;
            int act = e.getActionMasked();
            int buttons;
            if (mouse) {
                int bs = e.getButtonState();
                buttons = ((bs & MotionEvent.BUTTON_PRIMARY) != 0 ? 1 : 0) | ((bs & MotionEvent.BUTTON_SECONDARY) != 0 ? 2 : 0)
                        | ((bs & MotionEvent.BUTTON_TERTIARY) != 0 ? 4 : 0);
            } else {
                // A touch: the cursor moves there at once, the button goes down a few frames
                // later (the menus decide what is under the cursor once per frame and test a
                // press against that) and stays down at least as long.
                touchX = nx; touchY = ny;
                if (act == MotionEvent.ACTION_DOWN) {
                    ui.removeCallbacks(touchPress); ui.removeCallbacks(touchRelease);
                    touchDown = false; touchUpPending = false;
                    nativeMouse(nx, ny, 0, 0);
                    ui.postDelayed(touchPress, 70);
                } else if (act == MotionEvent.ACTION_MOVE) {
                    nativeMouse(nx, ny, touchDown ? 1 : 0, 0);
                } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    if (touchDown && SystemClock.uptimeMillis() - touchDownAt >= 70) nativeMouse(nx, ny, 0, 0);
                    else { touchUpPending = true; if (touchDown) ui.postDelayed(touchRelease, 70); }
                }
                return true;
            }
            nativeMouse(nx, ny, buttons, 0);
            return true;
        });
        sv.setOnGenericMotionListener((v, e) -> {
            if (!started || (e.getSource() & InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE || v.getWidth() <= 0) return false;
            float nx = e.getX() / v.getWidth(), ny = e.getY() / v.getHeight();
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_HOVER_MOVE || act == MotionEvent.ACTION_HOVER_ENTER) { nativeMouse(nx, ny, 0, 0); return true; }
            if (act == MotionEvent.ACTION_SCROLL) {
                int w = Math.round(e.getAxisValue(MotionEvent.AXIS_VSCROLL));
                if (w != 0) nativeMouse(nx, ny, 0, w);
                return true;
            }
            return false;
        });
        frame.addView(sv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // On-screen gamepad (setting "Touch-Steuerung"; automatic = when no controller is there)
        touchPad = new TouchPad(this, new TouchPad.Listener() {
            @Override public void onPad(int buttons, int lt, int rt, int lx, int ly, int rx, int ry) {
                int slot = slotFor(TOUCH_DEVICE, true);
                if (slot < 0) return;
                int[] st = pad[slot];
                st[0] = buttons; st[1] = 0; st[2] = lt; st[3] = rt; st[4] = lx; st[5] = ly; st[6] = rx; st[7] = ry;
                sendPad(slot);
            }
            @Override public void onKey(int vk, boolean down) { if (started) nativeKey(vk, down); }
            @Override public void onCameraMouse(float dx, float dy) {
                if (started) nativeMouseRelative(Math.round(dx), Math.round(dy));
            }
            @Override public void onTap(float nx, float ny) {
                if (!started) return;
                ui.removeCallbacks(touchPress); ui.removeCallbacks(touchRelease);
                touchX = nx; touchY = ny; touchDown = false; touchUpPending = true;
                nativeMouse(nx, ny, 0, 0);
                ui.postDelayed(touchPress, 55);
            }
        });
        touchPad.setVisibility(View.GONE);
        frame.addView(touchPad, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // In-game toolbar: quick touch controls, configurable overlay menu and keyboard.
        textSink = new TextSink(this, (vk, down) -> nativeKey(vk, down));
        frame.addView(textSink, new FrameLayout.LayoutParams(1, 1));
        LinearLayout topTools = new LinearLayout(this);
        topTools.setOrientation(LinearLayout.HORIZONTAL);
        padToggleButton = new TextView(this);
        padToggleButton.setText("🎮"); padToggleButton.setTextSize(20);
        padToggleButton.setTextColor(Color.argb(175, 255, 255, 255));
        padToggleButton.setPadding(22, 12, 16, 12);
        padToggleButton.setOnClickListener(v -> {
            touchOverlayOverride = true;
            touchOverlayUserState = touchPad.getVisibility() != View.VISIBLE;
            updateTouchPad();
        });
        padToggleButton.setVisibility(View.GONE); topTools.addView(padToggleButton);
        editControlsButton = new TextView(this);
        editControlsButton.setText("⚙️"); editControlsButton.setTextSize(22);
        editControlsButton.setTextColor(Color.argb(190, 255, 255, 255));
        editControlsButton.setPadding(14, 12, 16, 12);
        editControlsButton.setVisibility(View.GONE);
        editControlsButton.setOnClickListener(v -> showOverlaySettings());
        topTools.addView(editControlsButton);
        editorSettingsButton = editorTool("⚙️", topTools, v -> showSelectedElementSettings());
        editorDeleteButton = editorTool("🗑️", topTools, v -> {
            if (!touchPad.removeSelected()) android.widget.Toast.makeText(this, S.t(R.string.touch_editor_select_delete), android.widget.Toast.LENGTH_SHORT).show();
        });
        editorAddButton = editorTool("＋", topTools, v -> showAddElementMenu());
        editorDoneButton = editorTool("✓", topTools, v -> finishTouchEditor());
        kbdButton = new TextView(this);
        kbdButton.setText("⌨"); kbdButton.setTextSize(22);
        kbdButton.setTextColor(Color.argb(170, 255, 255, 255));
        kbdButton.setPadding(16, 12, 26, 12);
        kbdButton.setOnClickListener(v -> textSink.toggle());
        kbdButton.setVisibility(View.GONE); topTools.addView(kbdButton);
        frame.addView(topTools, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));

        hudView = new TextView(this);
        hudView.setTextColor(Color.WHITE); hudView.setTextSize(11);
        hudView.setTypeface(Typeface.MONOSPACE); hudView.setPadding(10, 7, 10, 7);
        hudView.setBackgroundColor(Color.argb(150, 0, 0, 0)); hudView.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        hudLp.leftMargin = 12; hudLp.topMargin = 12;
        frame.addView(hudView, hudLp);
        final boolean[] hudPositionRestored = { false };
        frame.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (!hudPositionRestored[0] && right > left && bottom > top) {
                hudPositionRestored[0] = true; restoreHudPosition(frame);
            }
        });
        hudView.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                v.setTag(new float[] { event.getRawX(), event.getRawY(),
                        ((FrameLayout.LayoutParams) v.getLayoutParams()).leftMargin,
                        ((FrameLayout.LayoutParams) v.getLayoutParams()).topMargin });
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                Object tag = v.getTag(); if (!(tag instanceof float[])) return true;
                float[] start = (float[]) tag; FrameLayout parent = (FrameLayout) v.getParent();
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
                int maxX = Math.max(0, parent.getWidth() - v.getWidth()), maxY = Math.max(0, parent.getHeight() - v.getHeight());
                lp.leftMargin = Math.max(0, Math.min(maxX, Math.round(start[2] + event.getRawX() - start[0])));
                lp.topMargin = Math.max(0, Math.min(maxY, Math.round(start[3] + event.getRawY() - start[1])));
                v.setLayoutParams(lp); return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                persistHudPosition((FrameLayout) v.getParent(), v); v.setTag(null); return true;
            }
            return true;
        });
        current = this;
        ((android.hardware.input.InputManager) getSystemService(INPUT_SERVICE)).registerInputDeviceListener(
                new android.hardware.input.InputManager.InputDeviceListener() {
                    // the touch pad gives up its slot first, so a controller connected later takes over slot 0
                    // (the one the game uses) instead of slot 1
                    @Override public void onInputDeviceAdded(int id) { updateTouchPad(); if (started && isGamepad(InputDevice.getDevice(id))) { int s2 = slotFor(id, true); if (s2 >= 0) sendPad(s2); } }
                    @Override public void onInputDeviceRemoved(int id) { releaseSlot(id); updateTouchPad(); }
                    @Override public void onInputDeviceChanged(int id) { }
                }, ui);

        // While the game starts (and if it stops): a black screen with the status line, and
        // the log when asked for (setting "Protokoll beim Start" or "--ez show_log true").
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(4, 6, 10));
        root.setPadding(48, 36, 48, 24);
        TextView title = new TextView(this);
        title.setText("ASSASSIN'S CREED · RECOMP");
        title.setTypeface(Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD_ITALIC));
        title.setTextColor(Launcher.ACCENT);
        title.setTextSize(22);
        root.addView(title);
        status = new TextView(this);
        status.setTextColor(Color.rgb(200, 206, 216));
        status.setTextSize(15);
        status.setPadding(0, 12, 0, 12);
        root.addView(status);
        ScrollView scroll = new ScrollView(this);
        log = new TextView(this);
        log.setTextColor(Color.rgb(170, 220, 170));
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        overlay = root;
        overlay.setVisibility(started ? View.VISIBLE : View.GONE);
        frame.addView(root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            pm.addThermalStatusListener(getMainExecutor(), this::onThermal);
            onThermal(pm.getCurrentThermalStatus());
        }
        launcher = new Launcher(this, prefs, new Launcher.Actions() {
            @Override public void play() { startGame(); }
            @Override public void importFolder() { pickFolder(); }
            @Override public void importZip() { pickZip(); }
            @Override public void installDriverZip() { pickDriverZip(); }
            @Override public void cancelImport() { GameImporter im = importer; if (im != null) im.cancel(); }
            @Override public void onLanguageChanged(String lang) {
                S.apply(MainActivity.this, lang);
                touchPad.refreshLabels();
                launcher.refreshTexts();
                refreshLauncher();
            }
            @Override public void clearJitCache() {
                File dir = new File(userDir(), "jit-cache");
                int n = nativeClearJitCache(dir.getAbsolutePath());
                launcher.setStatusNotice(S.f(R.string.jit_cleared, n));
            }
            @Override public String jitCacheInfo() {
                File dir = new File(userDir(), "jit-cache");
                long bytes = dir.isDirectory() ? dirSize(dir) : 0;
                return bytes > 0 ? String.format(java.util.Locale.US, "%.1f MB", bytes / 1e6) : "";
            }
            @Override public void copyLog() {
                String tail = readLogTail100(new File(userDir(), "acrecomp.log"));
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("ACRecomp log", tail));
                launcher.setStatusNotice(S.t(R.string.log_copied));
            }
            @Override public void quit() { finishAndRemoveTask(); android.os.Process.killProcess(android.os.Process.myPid()); }
        });
        frame.addView(launcher.root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        launcher.root.setVisibility(started ? View.GONE : View.VISIBLE);
        // Keep controls and HUD above the diagnostic overlay so the in-game menu remains reachable.
        frame.bringChildToFront(touchPad);
        frame.bringChildToFront(hudView);
        frame.bringChildToFront(topTools);
        setContentView(frame);
        immersive();
        refreshLauncher();

        // Development: "--ez unlock true" shows the game over an insecure lock screen and
        // dismisses it, so scripted tests can start on a sleeping device.
        if (getIntent().getBooleanExtra("unlock", false)) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km != null) km.requestDismissKeyguard(this, null);
        }
        String envs = getIntent().getStringExtra("env");          // development switches: "K=V;K2=V2"
        if (envs != null) for (String kv : envs.split(";")) {
            int eq = kv.indexOf('=');
            if (eq > 0) nativeSetEnv(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
        }
        String dxvkConf = getIntent().getStringExtra("dxvk_conf");   // development: DXVK options, "a = b;c = d"
        if (dxvkConf != null) {
            try {
                File user = userDir();
                user.mkdirs();
                File conf = new File(user, "dxvk.conf");
                try (FileOutputStream fo = new FileOutputStream(conf)) { fo.write(dxvkConf.replace(';', '\n').getBytes("UTF-8")); }
                nativeSetEnv("DXVK_CONFIG_FILE", conf.getAbsolutePath());
            } catch (Exception e) { Log.e(TAG, "dxvk_conf", e); }
        }
        String url = getIntent().getStringExtra("import_url");
        boolean autostart = getIntent().getBooleanExtra("autostart", false);  // "--ez autostart true" skips the start screen
        overlayPinned = getIntent().getBooleanExtra("show_log", false) || "1".equals(Launcher.get(prefs, "log"));
        String zipPath = getIntent().getStringExtra("import_zip");     // development: the ZIP import of the start screen, from a file
        if (zipPath != null) {
            File zf = new File(zipPath);
            launcher.importStarted();
            GameImporter im = new GameImporter(getContentResolver(), gameDir(),
                    (file, done, total, bps) -> ui.post(() -> launcher.importProgress(file, done, total, bps)));
            importer = im;
            new Thread(() -> {
                long t0 = SystemClock.elapsedRealtime();
                GameImporter.Result r = im.importZip(Uri.fromFile(zf), zf.length());
                importer = null;
                Log.i(TAG, "import_zip " + zipPath + ": " + (r.ok ? "ok" : "failed") + " in " + (SystemClock.elapsedRealtime() - t0) / 1000 + " s: " + r.message);
                ui.post(() -> { launcher.importFinished(r.ok, r.message); if (r.ok) refreshLauncher(); });
            }, "import").start();
        } else if (url != null) {
            status.setText("Importing game files from " + url + " ...");
            new Thread(() -> {
                String r = importFrom(url);
                ui.post(() -> { status.setText(r); refreshLauncher(); if (autostart) startGame(); });
            }).start();
        } else if (autostart && gameReady()) startGame();
        poll();
    }

    void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }
    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }

    // ---- surface -------------------------------------------------------------
    @Override public void surfaceCreated(SurfaceHolder h) { }
    /** The frame rate the game is capped to (setting "Bildrate", or TM_MAX_FPS in the "env" extra). */
    int targetFps() {
        String envs = getIntent().getStringExtra("env");
        if (envs != null) for (String kv : envs.split(";")) if (kv.trim().startsWith("TM_MAX_FPS=")) {
            try { return Integer.parseInt(kv.trim().substring(11).trim()); } catch (Exception ignored) { }
        }
        try { return Integer.parseInt(Launcher.get(prefs, "fps")); } catch (Exception e) { return 30; }
    }

    /** Ask for the display mode that fits the frame rate: the panel runs at 60 Hz unless an
     *  app wants more (and the system's "peak refresh rate" lets it). */
    // When the device gets hot Android caps the display at 60 Hz (on the Odin3 from thermal
    // status MODERATE, a "skin" sensor at ~49 C). A game that keeps asking for 120 then gets
    // every third refresh = 40 fps; asking for 60 while hot gives a clean 60.
    private int thermalCapFps;
    void onThermal(int status) {
        int cap = status >= android.os.PowerManager.THERMAL_STATUS_MODERATE && targetFps() > 60 ? 60 : 0;
        if (cap == thermalCapFps) return;
        thermalCapFps = cap;
        Log.i(TAG, "thermal status " + status + ": frame cap " + (cap > 0 ? cap + " fps" : "off"));
        if (started) { nativeSetMaxFps(cap); requestRefreshRate(surfaceHolderSurface()); }
    }

    void requestRefreshRate(Surface surface) {
        int fps = targetFps();
        if (fps <= 0) fps = 120;
        if (thermalCapFps > 0) fps = Math.min(fps, thermalCapFps);
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode cur = d.getMode(), best = null;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                float r = m.getRefreshRate();
                if (r + 1f < fps) continue;                       // too slow for the target
                if (best == null || r < best.getRefreshRate()) best = m;   // the slowest that is fast enough
            }
            if (best != null) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                if (lp.preferredDisplayModeId != best.getModeId()) {
                    lp.preferredDisplayModeId = best.getModeId();
                    getWindow().setAttributes(lp);
                }
                Log.i(TAG, "display mode " + best.getModeId() + " (" + best.getRefreshRate() + " Hz) for " + fps + " fps");
            }
            if (surface != null && android.os.Build.VERSION.SDK_INT >= 30)
                surface.setFrameRate((float) fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
        } catch (Exception e) { Log.w(TAG, "refresh rate", e); }
    }

    @Override public void surfaceChanged(SurfaceHolder h, int fmt, int w, int ht) {
        if (started) requestRefreshRate(h.getSurface());
        Log.i(TAG, "surfaceChanged " + w + "x" + ht);
        nativeSetSurface(h.getSurface());
        surfaceReady = true;
        if (startPending) { startPending = false; startGame(); }
        if (started && resumed) nativePause(false);
    }
    @Override public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        // The game waits at its next frame (see onPause) until a new surface arrives;
        // the swap chain is rebuilt on it. "--ez exit_on_background true" restores the
        // old behaviour of ending the process here.
        if (started && getIntent().getBooleanExtra("exit_on_background", false)) {
            Log.i(TAG, "surface destroyed while running: exiting");
            android.os.Process.killProcess(android.os.Process.myPid());
        }
        if (started) nativePause(true);
        nativeSetSurface(null);
    }
    @Override protected void onPause() {
        resumed = false;
        if (started) nativePause(true);      // returns when no frame is being presented any more
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        immersive();
        if (prefs != null && prefs.getBoolean("gpu_shizuku_enabled", false) && shizukuGpuArgs == null)
            ui.postDelayed(this::bindShizukuGpuService, 500);
        if (started && surfaceReady) nativePause(false);
    }

    // ---- game files ------------------------------------------------------------
    File gameDir() {
        String name = getIntent().getStringExtra("game_dir");      // development: another game data folder
        String n = name != null && name.matches("[A-Za-z0-9_-]+") ? name : "AssassinsCreed";
        try {
            File[] bases = getExternalFilesDirs(null);
            if (bases != null) for (File base : bases) {
                if (base == null) continue;
                File d = new File(base, n);
                if (GameImporter.installed(d)) return d;
            }
        } catch (Exception ignored) { }
        return new File(getExternalFilesDir(null), n);
    }
    /** Game profile/config/log directory; the "user" extra selects another one (e.g. to start from a clean profile). */
    File userDir() {
        String name = getIntent().getStringExtra("user");
        return new File(getExternalFilesDir(null), name != null && name.matches("[A-Za-z0-9_-]+") ? name : "user");
    }
    boolean gameReady() { return GameImporter.installed(gameDir()); }

    void refreshLauncher() {
        File g = gameDir();
        if (!gameReady()) {
            launcher.setReady(false, S.t(R.string.need_game));
            return;
        }
        launcher.setReady(true, S.t(R.string.checking));
        new Thread(() -> {
            String d;
            try {
                boolean marker = new File(g, GameImporter.MARKER).isFile();
                boolean ok = marker || GameImporter.EXE_SHA256.equals(GameImporter.sha256(new File(g, "AssassinsCreed_Dx9.exe")));
                d = ok ? S.f(R.string.ready_detail, dirSize(g) / 1e9)
                       : S.t(R.string.exe_wrong);
                final boolean fok = ok; final String fd = d;
                ui.post(() -> launcher.setReady(fok, fd));
            } catch (Exception e) {
                ui.post(() -> launcher.setReady(true, S.t(R.string.data_present)));
            }
        }).start();
    }

    static long dirSize(File f) {
        if (f.isFile()) return f.length();
        long n = 0; File[] l = f.listFiles();
        if (l != null) for (File c : l) n += dirSize(c);
        return n;
    }


    // ---- import (Storage Access Framework) ----------------------------------------
    void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(i, REQ_TREE); } catch (Exception e) { launcher.importFinished(false, S.f(R.string.no_picker, e.getMessage())); }
    }
    void pickZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        try { startActivityForResult(i, REQ_ZIP); } catch (Exception e) { launcher.importFinished(false, S.f(R.string.no_picker, e.getMessage())); }
    }
    void pickDriverZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        try { startActivityForResult(i, REQ_DRIVER_ZIP); }
        catch (Exception e) { launcher.setStatusNotice(S.f(R.string.driver_install_failed, e.getMessage())); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_DRIVER_ZIP) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            Uri driverUri = data.getData();
            new Thread(() -> {
                DriverInstaller.Result result = DriverInstaller.install(getContentResolver(), driverUri, new File(getFilesDir(), "vulkan-drivers"));
                ui.post(() -> {
                    if (result.ok) {
                        prefs.edit().putString("driver", "custom")
                                .putString("vk_driver_dir", result.directory)
                                .putString("vk_driver_lib", result.library).apply();
                        launcher.setStatusNotice(S.f(R.string.driver_installed, result.kind));
                        launcher.refreshTexts();
                    } else {
                        launcher.setStatusNotice(S.f(R.string.driver_install_failed, result.message));
                    }
                });
            }, "driver-zip-install").start();
            return;
        }
        if (res != RESULT_OK || data == null || data.getData() == null) { launcher.showImport(); return; }
        Uri uri = data.getData();
        long zipSize = -1;
        if (req == REQ_ZIP) {
            try (Cursor c = getContentResolver().query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) zipSize = c.getLong(0);
            } catch (Exception ignored) { }
        }
        final long zs = zipSize;
        launcher.importStarted();
        GameImporter im = new GameImporter(getContentResolver(), gameDir(),
                (file, done, total, bps) -> ui.post(() -> launcher.importProgress(file, done, total, bps)));
        importer = im;
        new Thread(() -> {
            GameImporter.Result r = req == REQ_TREE ? im.importTree(uri) : im.importZip(uri, zs);
            importer = null;
            ui.post(() -> { launcher.importFinished(r.ok, r.message); if (r.ok) refreshLauncher(); });
        }, "import").start();
    }

    String importFrom(String base) {
        try {
            if (!base.endsWith("/")) base += "/";
            File dst = gameDir();
            dst.mkdirs();
            BufferedReader rd = new BufferedReader(new InputStreamReader(new URL(base + "manifest.txt").openStream()));
            String line; int n = 0; long bytes = 0;
            while ((line = rd.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t");
                String rel = parts[0];
                long size = parts.length > 1 ? Long.parseLong(parts[1]) : -1;
                File out = new File(dst, rel);
                if (out.isFile() && out.length() == size) continue;
                out.getParentFile().mkdirs();
                HttpURLConnection c = (HttpURLConnection) new URL(base + rel.replace(" ", "%20")).openConnection();
                try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
                    byte[] buf = new byte[1 << 20]; int k;
                    while ((k = in.read(buf)) > 0) { fo.write(buf, 0, k); bytes += k; }
                }
                n++;
                final String msg = "Imported " + rel + " (" + (bytes >> 20) + " MB so far)";
                ui.post(() -> status.setText(msg));
            }
            return "Import done: " + n + " files, " + (bytes >> 20) + " MB";
        } catch (Exception e) {
            Log.e(TAG, "import failed", e);
            return "Import failed: " + e;
        }
    }

    void startGame() {
        if (started || !gameReady() || importer != null) return;
        if (!surfaceReady) { startPending = true; return; }
        started = true;
        launcher.root.setVisibility(View.GONE);
        kbdButton.setVisibility(View.VISIBLE);
        padToggleButton.setVisibility(View.VISIBLE);
        editControlsButton.setVisibility(View.VISIBLE);
        lastPresentCount = nativePresentCount(); lastFpsSampleMs = SystemClock.elapsedRealtime();
        overlay.setVisibility(View.VISIBLE);
        overlayPinned = overlayPinned || "1".equals(Launcher.get(prefs, "log"));
        // settings of the start screen; an "env" extra given at launch takes precedence
        String envs = getIntent().getStringExtra("env");
        envs = envs == null ? "" : ";" + envs + ";";
        if (!envs.contains(";TM_MAX_FPS=")) nativeSetEnv("TM_MAX_FPS", Launcher.get(prefs, "fps"));
        // AC_VSYNC defaults per Vulkan driver in vk_driver.cpp: MAILBOX (0) on Mesa Turnip
        // (avoids FIFO half-rate quantization), FIFO (1) on stock Qualcomm Adreno 830 / System driver.
        requestRefreshRate(surfaceHolderSurface());
        if (thermalCapFps > 0) nativeSetMaxFps(thermalCapFps);
        if (!envs.contains(";AC_LANGUAGE=")) nativeSetEnv("AC_LANGUAGE", Launcher.get(prefs, "lang"));
        if (!envs.contains(";AC_CPU_DXT=")) nativeSetEnv("AC_CPU_DXT", "cpu".equals(Launcher.get(prefs, "dxt")) ? "1" : "0");
        // Detailed D3D9 diagnostics only when the launcher logging option is enabled:
        // correlate DXT upload, texture binding, draw calls and a delayed backbuffer readback.
        boolean graphicsDiagnostics = "1".equals(Launcher.get(prefs, "log"));
        if (!envs.contains(";AC_D3D_TRACE=")) nativeSetEnv("AC_D3D_TRACE", graphicsDiagnostics ? "2" : "0");
        if (!envs.contains(";AC_FRAME_CHECK=")) nativeSetEnv("AC_FRAME_CHECK", graphicsDiagnostics ? "1" : "0");
        if (!envs.contains(";AC_VK_DRIVER=")) {
            String selectedDriver = Launcher.get(prefs, "driver");
            if ("custom".equals(selectedDriver)) {
                String driverDir = prefs.getString("vk_driver_dir", "");
                String driverLib = prefs.getString("vk_driver_lib", "");
                File library = driverDir.isEmpty() || driverLib.isEmpty() ? null : new File(driverDir, driverLib);
                if (library != null && library.isFile()) {
                    nativeSetEnv("AC_VK_DRIVER_DIR", driverDir);
                    nativeSetEnv("AC_VK_DRIVER_LIB", driverLib);
                } else selectedDriver = "system";
            }
            nativeSetEnv("AC_VK_DRIVER", selectedDriver);
        }
        File user = userDir();
        File temp = new File(getCacheDir(), "temp");
        user.mkdirs(); temp.mkdirs();
        status.setText(S.t(R.string.starting_game));
        // Report the controllers as connected from the start (handhelds have one built in):
        // the engine only looks for newly connected XInput pads now and then, so a
        // first button press on a "not yet connected" pad would be missed.
        assignPads();
        nativeStart(new File(gameDir(), "AssassinsCreed_Dx9.exe").getAbsolutePath(), gameDir().getAbsolutePath(),
                user.getAbsolutePath(), temp.getAbsolutePath());
    }

    void poll() {
        ui.postDelayed(() -> {
            if (started) {
                String s = nativeStatus();
                if (nativeIsLazyJit() && nativePresentCount() == 0) {
                    long[] st = nativeJitStats();
                    if (st != null && st.length == 2 && (st[0] > 0 || st[1] > 0)) {
                        String jitLine = String.format(java.util.Locale.US, "Lazy JIT: %,d compiled · %,d cached", st[0], st[1]);
                        s = (s != null && !s.isEmpty()) ? (s + "\n" + jitLine) : jitLine;
                    }
                }
                if (s != null && !s.isEmpty()) status.setText(s);
                boolean stopped = s != null && (s.startsWith("Stopped") || s.startsWith("signal") || s.startsWith("Guest entry returned"));
                boolean show = overlayPinned || stopped || nativePresentCount() == 0;
                overlay.setVisibility(show ? View.VISIBLE : View.GONE);
                updateHudMetrics();
                if (show) { String t = nativeLogTail(); if (t != null) log.setText(t); }
            }
            poll();
        }, 300);
    }

    private static final String[] HUD_KEYS = {
            "hud_fps", "hud_driver", "hud_renderer", "hud_gpu_temp", "hud_cpu_temp",
            "hud_battery_temp", "hud_cpu_load", "hud_gpu_load", "hud_ram", "hud_battery_level", "hud_battery_load"
    };
    private static final int[] HUD_LABELS = {
            R.string.hud_fps, R.string.hud_driver, R.string.hud_renderer, R.string.hud_gpu_temp,
            R.string.hud_cpu_temp, R.string.hud_battery_temp, R.string.hud_cpu_load,
            R.string.hud_gpu_load, R.string.hud_ram, R.string.hud_battery_level, R.string.hud_battery_load
    };
    private boolean hudEnabled(int i) { return prefs.getBoolean(HUD_KEYS[i], i == 0 || i >= 6); }

    private void showOverlaySettings() {
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.overlay_settings))
                .setItems(new String[] { S.t(R.string.overlay_editor), S.t(R.string.overlay_hud),
                        S.t(R.string.overlay_analog), "GPU через Shizuku / Shizuku GPU access",
                        S.t(R.string.menu_exit_game) }, (d, which) -> {
                    if (which == 0) showTouchEditor();
                    else if (which == 1) showHudSettings();
                    else if (which == 2) showAnalogSettings();
                    else if (which == 3) showGpuAccessSettings();
                    else confirmExitGame();
                }).show();
    }

    private void confirmExitGame() {
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.menu_exit_game))
                .setMessage(S.t(R.string.menu_exit_confirm)).setNegativeButton(S.t(R.string.btn_cancel), null)
                .setPositiveButton(S.t(R.string.menu_exit_game), (d, w) -> {
                    try { nativePause(true); } catch (Exception ignored) { }
                    finishAndRemoveTask(); android.os.Process.killProcess(android.os.Process.myPid());
                }).show();
    }

    private void showGpuAccessSettings() {
        boolean enabled = prefs.getBoolean("gpu_shizuku_enabled", false);
        boolean serviceRunning = false;
        boolean permissionGranted = false;
        try {
            serviceRunning = Shizuku.pingBinder();
            permissionGranted = serviceRunning && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) { Log.w(TAG, "Shizuku status", e); }
        final boolean running = serviceRunning;
        final boolean granted = permissionGranted;
        String state = !running
                ? "Shizuku не запущен или не установлен. Установи Shizuku, запусти службу через Wireless debugging и повтори."
                : (granted ? "Доступ Shizuku разрешён. GPU-датчик будет читаться отдельным shell/root-процессом."
                : "Shizuku запущен, но разрешение для AC Recomp ещё не выдано.");
        new android.app.AlertDialog.Builder(this).setTitle("GPU utilization · Shizuku")
                .setMessage(state + "\n\nВключено: " + (enabled ? "да" : "нет")
                        + "\nОбычные HUD CPU/RAM/батареи работают независимо.")
                .setPositiveButton(granted ? "Подключить" : "Запросить доступ", (d, w) -> {
                    if (!running) {
                        android.widget.Toast.makeText(this, "Сначала запусти Shizuku", android.widget.Toast.LENGTH_LONG).show();
                    } else if (granted) {
                        prefs.edit().putBoolean("gpu_shizuku_enabled", true).apply();
                        bindShizukuGpuService();
                    } else {
                        try {
                            if (Shizuku.isPreV11()) {
                                android.widget.Toast.makeText(this, "Требуется Shizuku API v11 или новее", android.widget.Toast.LENGTH_LONG).show();
                            } else Shizuku.requestPermission(SHIZUKU_GPU_PERMISSION_REQUEST);
                        } catch (Exception e) {
                            Log.w(TAG, "Shizuku permission request", e);
                            android.widget.Toast.makeText(this, "Не удалось запросить Shizuku: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton(enabled ? "Отключить" : S.t(R.string.btn_cancel), (d, w) -> {
                    prefs.edit().putBoolean("gpu_shizuku_enabled", false).apply();
                    shizukuGpuValue = -1;
                    unbindShizukuGpuService();
                    updateHudMetrics();
                })
                .setNeutralButton("Закрыть", null).show();
    }

    private void bindShizukuGpuService() {
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()
                    || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) return;
            if (shizukuGpuBound || shizukuGpuArgs != null) return;
            shizukuGpuArgs = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), ShizukuGpuService.class.getName()))
                    .processNameSuffix("gpu")
                    .daemon(false)
                    .tag("ac-recomp-gpu-metrics")
                    .version(1);
            Shizuku.bindUserService(shizukuGpuArgs, shizukuGpuConnection);
        } catch (Exception e) {
            shizukuGpuArgs = null;
            Log.w(TAG, "bind Shizuku GPU service", e);
            android.widget.Toast.makeText(this, "Shizuku GPU service: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void unbindShizukuGpuService() {
        if (shizukuGpuArgs == null) return;
        try {
            if (Shizuku.pingBinder()) Shizuku.unbindUserService(shizukuGpuArgs, shizukuGpuConnection, true);
        } catch (Exception e) { Log.w(TAG, "unbind Shizuku GPU service", e); }
        shizukuGpuArgs = null;
        shizukuGpuBound = false;
        shizukuGpuService = null;
    }

    private void showHudSettings() {
        boolean[] checked = new boolean[HUD_KEYS.length]; String[] labels = new String[HUD_KEYS.length];
        for (int i = 0; i < HUD_KEYS.length; i++) { checked[i] = hudEnabled(i); labels[i] = S.t(HUD_LABELS[i]); }
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.hud_settings))
                .setMultiChoiceItems(labels, checked, (d, which, value) -> {
                    prefs.edit().putBoolean(HUD_KEYS[which], value).apply(); updateHudMetrics();
                }).setPositiveButton(S.t(R.string.btn_back), null).show();
    }

    private void showAnalogSettings() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density); box.setPadding(pad, pad, pad, 0);
        android.widget.SeekBar stickSens = addSettingSlider(box, R.string.analog_stick_sensitivity, 25, 300, Math.round(touchPad.stickSensitivity() * 100));
        android.widget.SeekBar stickDz = addSettingSlider(box, R.string.analog_stick_deadzone, 0, 35, Math.round(touchPad.stickDeadzone() * 100));
        android.widget.SeekBar cameraSens = addSettingSlider(box, R.string.analog_camera_sensitivity, 25, 300, Math.round(touchPad.cameraSensitivity() * 100));
        android.widget.SeekBar cameraDz = addSettingSlider(box, R.string.analog_camera_deadzone, 0, 20, Math.round(touchPad.cameraDeadzone() * 100));
        android.widget.TextView movementLabel = new android.widget.TextView(this); movementLabel.setText(S.t(R.string.analog_movement_mode)); box.addView(movementLabel);
        android.widget.Spinner movement = new android.widget.Spinner(this);
        movement.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[] { S.t(R.string.analog_mode_stick), S.t(R.string.analog_mode_wasd) }));
        movement.setSelection(touchPad.movementMode().equals("wasd") ? 1 : 0); box.addView(movement);
        android.widget.TextView cameraLabel = new android.widget.TextView(this); cameraLabel.setText(S.t(R.string.analog_camera_mode)); box.addView(cameraLabel);
        android.widget.Spinner camera = new android.widget.Spinner(this);
        camera.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[] { S.t(R.string.analog_mode_right_stick), S.t(R.string.analog_mode_mouse) }));
        camera.setSelection(touchPad.cameraMode().equals("mouse") ? 1 : 0); box.addView(camera);
        android.widget.CheckBox invertY = new android.widget.CheckBox(this);
        invertY.setText(S.t(R.string.analog_invert_camera_y)); invertY.setChecked(touchPad.cameraInvertY()); box.addView(invertY);
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.analog_settings)).setView(box)
                .setPositiveButton(S.t(R.string.btn_back), (d, w) -> {
                    touchPad.setAnalogSettings(
                        (stickSens.getProgress() + (Integer) stickSens.getTag()) / 100f,
                        (stickDz.getProgress() + (Integer) stickDz.getTag()) / 100f,
                        (cameraSens.getProgress() + (Integer) cameraSens.getTag()) / 100f,
                        (cameraDz.getProgress() + (Integer) cameraDz.getTag()) / 100f);
                    touchPad.setControlModes(movement.getSelectedItemPosition() == 1 ? "wasd" : "stick",
                            camera.getSelectedItemPosition() == 1 ? "mouse" : "stick");
                    touchPad.setCameraInvertY(invertY.isChecked());
                }).setNegativeButton(S.t(R.string.btn_cancel), null).show();
    }

    private android.widget.SeekBar addSettingSlider(LinearLayout parent, int labelRes, int min, int max, int value) {
        TextView label = new TextView(this); label.setText(S.t(labelRes)); parent.addView(label);
        android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(max - min); bar.setProgress(Math.max(0, Math.min(max - min, value - min)));
        bar.setTag(min); parent.addView(bar); return bar;
    }

    private void restoreHudPosition(FrameLayout parent) {
        if (hudView == null) return;
        float x = prefs.getFloat("hud_position_x", 0.01f), y = prefs.getFloat("hud_position_y", 0.01f);
        hudView.post(() -> {
            int maxX = Math.max(0, parent.getWidth() - hudView.getWidth()), maxY = Math.max(0, parent.getHeight() - hudView.getHeight());
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) hudView.getLayoutParams();
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = Math.round(Math.max(0f, Math.min(1f, x)) * maxX);
            lp.topMargin = Math.round(Math.max(0f, Math.min(1f, y)) * maxY); hudView.setLayoutParams(lp);
        });
    }
    private void persistHudPosition(FrameLayout parent, View view) {
        int maxX = Math.max(0, parent.getWidth() - view.getWidth()), maxY = Math.max(0, parent.getHeight() - view.getHeight());
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        prefs.edit().putFloat("hud_position_x", maxX == 0 ? 0f : lp.leftMargin / (float) maxX)
                .putFloat("hud_position_y", maxY == 0 ? 0f : lp.topMargin / (float) maxY).apply();
    }
    private void updateHudMetrics() {
        if (hudView == null || !started) return;
        StringBuilder out = new StringBuilder(); int count = nativePresentCount(); long now = SystemClock.elapsedRealtime();
        if (lastFpsSampleMs == 0) { lastFpsSampleMs = now; lastPresentCount = count; }
        long elapsed = now - lastFpsSampleMs;
        if (elapsed >= 500) {
            int frames = count - lastPresentCount; measuredFps = frames >= 0 ? frames * 1000f / elapsed : 0f;
            lastPresentCount = count; lastFpsSampleMs = now;
        }
        if (hudEnabled(0)) appendHud(out, S.f(R.string.hud_fps_value, measuredFps));
        if (hudEnabled(1)) appendHud(out, S.f(R.string.hud_driver_value, driverDescription()));
        if (hudEnabled(2)) appendHud(out, S.t(R.string.hud_renderer_value));
        if (hudEnabled(3)) appendHud(out, S.f(R.string.hud_temp_value, "GPU", thermalTemp("gpu")));
        if (hudEnabled(4)) appendHud(out, S.f(R.string.hud_temp_value, "CPU", thermalTemp("cpu")));
        if (hudEnabled(5)) appendHud(out, S.f(R.string.hud_temp_value, "BAT", batteryTemp()));
        if (hudEnabled(6)) appendHud(out, S.f(R.string.hud_load_value, "CPU", cpuLoad()));
        if (hudEnabled(7)) appendHud(out, S.f(R.string.hud_load_value, "GPU", gpuLoad()));
        if (hudEnabled(8)) appendHud(out, S.f(R.string.hud_ram_value, ramUsage()));
        if (hudEnabled(9)) appendHud(out, S.f(R.string.hud_battery_value, batteryLevel()));
        if (hudEnabled(10)) appendHud(out, S.f(R.string.hud_current_value, batteryPower()));
        hudView.setText(out.toString()); hudView.setVisibility(out.length() == 0 ? View.GONE : View.VISIBLE);
    }
    private void appendHud(StringBuilder out, String line) { if (out.length() > 0) out.append('\n'); out.append(line); }
    private String driverDescription() {
        try {
            String active = nativeDriverInfo();
            if (active != null && !active.isEmpty()) return active;
        } catch (UnsatisfiedLinkError ignored) { }
        String d = Launcher.get(prefs, "driver");
        if ("custom".equals(d)) return "Custom Vulkan (selected)";
        if ("turnip".equals(d)) return "Turnip (selected)";
        if ("system".equals(d)) return "System Vulkan (selected)";
        return S.t(R.string.hud_driver_auto);
    }
    private String thermalTemp(String wanted) {
        try {
            File root = new File("/sys/class/thermal");
            File[] zones = root.listFiles((dir, name) -> name.startsWith("thermal_zone"));
            if (zones == null) return "N/A";
            for (File z : zones) {
                String type = readSmall(new File(z, "type")).toLowerCase(java.util.Locale.ROOT);
                if (!type.contains(wanted)) continue;
                String raw = readSmall(new File(z, "temp")).trim(); if (raw.isEmpty()) continue;
                float value = Float.parseFloat(raw); if (Math.abs(value) > 1000f) value /= 1000f;
                if (value > 0 && value < 150) return String.format(java.util.Locale.US, "%.1f°C", value);
            }
        } catch (Exception ignored) { }
        return "N/A";
    }
    private String batteryTemp() {
        try {
            Intent i = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return "N/A";
            int t = i.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1);
            return t > 0 ? String.format(java.util.Locale.US, "%.1f°C", t / 10f) : "N/A";
        } catch (Exception e) { return "N/A"; }
    }
    private static final String[] POWER_SUPPLY_DIRS = {
            "/sys/class/power_supply/battery",
            "/sys/class/power_supply/bms",
            "/sys/class/power_supply/maxfg",
            "/sys/class/power_supply/max170xx_battery"
    };
    private String batteryPower() {
        try {
            Intent i = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            long ua = batteryCurrentMicroAmps(i);
            long mv = batteryVoltageMv(i);
            double watts = ua != Long.MIN_VALUE && mv > 0 ? Math.abs(ua) * mv / 1_000_000_000.0 : -1;
            if (watts < 0) watts = batterySysfsPower();
            if (watts < 0) watts = batteryEnergyCounterPower();
            if (watts < 0) {
                return ua != Long.MIN_VALUE
                        ? String.format(java.util.Locale.US, "%d mA", Math.abs(ua) / 1000)
                        : "N/A";
            }
            powerEma = powerEma < 0 ? (float) watts : 0.6f * powerEma + 0.4f * (float) watts;
            long ma = ua != Long.MIN_VALUE ? Math.abs(ua) / 1000 : -1;
            return ma >= 0
                    ? String.format(java.util.Locale.US, "%.2f W (%d mA)", powerEma, ma)
                    : String.format(java.util.Locale.US, "%.2f W", powerEma);
        } catch (Exception e) { return "N/A"; }
    }
    /** Framework current (µA, OEM scale corrected) → sticky-intent extra → power_supply sysfs. */
    private long batteryCurrentMicroAmps(Intent i) {
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm != null) {
                long v = bm.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                if (v != Long.MIN_VALUE && v != Integer.MIN_VALUE && v != 0) return normalizeCurrentToMicroAmps(v);
            }
        } catch (Exception ignored) { }
        if (i != null && i.getExtras() != null) {
            Object v = i.getExtras().get("current_now");
            if (v instanceof Long && (Long) v != 0) return normalizeCurrentToMicroAmps((Long) v);
            if (v instanceof Integer && (Integer) v != 0) return normalizeCurrentToMicroAmps((Integer) v);
        }
        for (String dir : POWER_SUPPLY_DIRS) {
            long v = readLong(new File(dir, "current_now"));
            if (v == Long.MIN_VALUE || v == 0) v = readLong(new File(dir, "ibat_now"));
            if (v != Long.MIN_VALUE && v != 0) return normalizeCurrentToMicroAmps(v);
        }
        File[] nodes = new File("/sys/class/power_supply").listFiles();
        if (nodes != null) for (File n : nodes) {
            long v = readLong(new File(n, "current_now"));
            if (v != Long.MIN_VALUE && v != 0) return normalizeCurrentToMicroAmps(v);
        }
        return Long.MIN_VALUE;
    }
    /**
     * The API promises microamps, but some OEMs report milliamps or nanoamps.
     * Pick the scale that lands in the plausible 1–30000 mA range of a phone battery,
     * preferring the documented µA scale when both fit.
     */
    private static long normalizeCurrentToMicroAmps(long raw) {
        long a = Math.abs(raw);
        if (a / 1000 >= 1 && a / 1000 <= 30000) return raw;                   /* µA */
        if (a >= 1 && a <= 30000) return raw * 1000;                           /* mA */
        if (a / 1_000_000 >= 1 && a / 1_000_000 <= 30000) return raw / 1000;   /* nA */
        return raw;                                                            /* assume µA */
    }
    /** Instantaneous power in W from power_now/power_avg (µW), when the fuel gauge exposes it. */
    private double batterySysfsPower() {
        for (String dir : POWER_SUPPLY_DIRS) {
            long uw = readLong(new File(dir, "power_now"));
            if (uw == Long.MIN_VALUE || uw == 0) uw = readLong(new File(dir, "power_avg"));
            if (uw != Long.MIN_VALUE && uw != 0) return Math.abs(uw) / 1_000_000.0;
        }
        File[] nodes = new File("/sys/class/power_supply").listFiles();
        if (nodes != null) for (File n : nodes) {
            long uw = readLong(new File(n, "power_now"));
            if (uw != Long.MIN_VALUE && uw != 0) return Math.abs(uw) / 1_000_000.0;
        }
        return -1;
    }
    /** Power from the cumulative energy counter (nWh) over the elapsed time between samples. */
    private double batteryEnergyCounterPower() {
        try {
            android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
            if (bm == null) return -1;
            long nwh = bm.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER);
            if (nwh == Long.MIN_VALUE || nwh == Integer.MIN_VALUE) return -1;
            long now = SystemClock.elapsedRealtime();
            double watts = -1;
            if (energyPrevNWh >= 0 && now > energyPrevMs) {
                long de = Math.abs(nwh - energyPrevNWh), dt = now - energyPrevMs;
                if (dt > 0 && de > 0) watts = de * 3.6e-6 / (dt / 1000.0); /* nWh → W */
            }
            energyPrevNWh = nwh; energyPrevMs = now;
            return watts;
        } catch (Exception e) { return -1; }
    }
    private long batteryVoltageMv(Intent i) {
        try {
            if (i != null) {
                int mv = i.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, -1);
                if (mv > 0) return mv;
            }
            for (String dir : POWER_SUPPLY_DIRS) {
                long uv = readLong(new File(dir, "voltage_now"));
                if (uv > 0) return uv / 1000; /* µV → mV */
            }
        } catch (Exception ignored) { }
        return -1;
    }
    private String batteryLevel() {
        try {
            Intent i = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return "N/A";
            int level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
            return level >= 0 && scale > 0 ? (level * 100 / scale) + "%" : "N/A";
        } catch (Exception e) { return "N/A"; }
    }
    private String ramUsage() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return "N/A";
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            if (mi.totalMem <= 0) return "N/A";
            long used = mi.totalMem - mi.availMem;
            long pct = Math.min(100, Math.max(0, 100 * used / mi.totalMem));
            return String.format(java.util.Locale.US, "%s / %s (%d%%)", gib(used), gib(mi.totalMem), pct);
        } catch (Exception e) { return "N/A"; }
    }
    private static String gib(long bytes) {
        return String.format(java.util.Locale.US, "%.1f GB", bytes / 1073741824.0);
    }
    /* ---------------- CPU ---------------- */

    private String cpuLoad() {
        int v = cpuFromHardwareProps();
        if (v < 0) v = cpuFromProcStat();
        if (v < 0) v = cpuFromTimeInState();
        if (v < 0) v = cpuFromCpufreq();
        if (v < 0) v = cpuFromLoadAvg();
        if (v < 0) return "N/A";
        cpuEma = cpuEma < 0 ? v : 0.55f * cpuEma + 0.45f * v;
        return String.format(java.util.Locale.US, "%.0f%%", cpuEma);
    }
    /** Exact per-core load; only granted to privileged/system callers, so usually throws. */
    private int cpuFromHardwareProps() {
        try {
            android.os.HardwarePropertiesManager hpm =
                    (android.os.HardwarePropertiesManager) getSystemService(HARDWARE_PROPERTIES_SERVICE);
            if (hpm == null) return -1;
            android.os.CpuUsageInfo[] infos = hpm.getCpuUsages();
            if (infos == null || infos.length == 0) return -1;
            long active = 0, total = 0;
            for (android.os.CpuUsageInfo u : infos) { active += u.getActive(); total += u.getTotal(); }
            int out = -1;
            if (lastHpmActive >= 0 && total > lastHpmTotal) {
                long da = active - lastHpmActive, dt = total - lastHpmTotal;
                if (dt > 0) out = clampPct(100f * da / dt);
            }
            lastHpmActive = active; lastHpmTotal = total;
            return out;
        } catch (Throwable ignored) { return -1; }
    }
    private int cpuFromProcStat() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream("/proc/stat")))) {
            String[] v = br.readLine().trim().split("\\s+");
            long total = 0; for (int i = 1; i < v.length; i++) total += Long.parseLong(v[i]);
            long idle = Long.parseLong(v[4]) + (v.length > 5 ? Long.parseLong(v[5]) : 0);
            long dt = total - lastCpuTotal, di = idle - lastCpuIdle;
            lastCpuTotal = total; lastCpuIdle = idle;
            if (dt > 0) return clampPct(100f * (dt - di) / dt);
        } catch (Exception ignored) { }
        return -1;
    }
    /**
     * Frequency-residency estimate from the kernel's cpufreq statistics (the same source
     * Android's own BatteryStats uses): each core's load is the frequency-weighted share of
     * time it spent at each OPP, averaged over the cores that have statistics.
     */
    private int cpuFromTimeInState() {
        File[] cpus = new File("/sys/devices/system/cpu").listFiles((d, n) -> n.matches("cpu\\d+"));
        if (cpus == null) return -1;
        double sum = 0; int used = 0;
        for (File c : cpus) {
            String text = readAll(new File(c, "cpufreq/stats/time_in_state"));
            if (text.isEmpty()) continue;
            String[] lines = text.trim().split("\n");
            long[] prev = cpuTimeInState.get(c.getName());
            boolean first = prev == null || prev.length != lines.length;
            if (first) prev = new long[lines.length];
            long dtSum = 0; double weighted = 0; long maxF = 0; boolean ok = true;
            for (int i = 0; i < lines.length; i++) {
                String[] p = lines[i].trim().split("\\s+");
                if (p.length < 2) { ok = false; break; }
                try {
                    long freq = Long.parseLong(p[0]), t = Long.parseLong(p[1]);
                    long dt = first ? 0 : t - prev[i];
                    if (dt < 0) dt = t; /* stats reset on hotplug */
                    prev[i] = t; dtSum += dt; weighted += (double) dt * freq;
                    if (freq > maxF) maxF = freq;
                } catch (NumberFormatException e) { ok = false; break; }
            }
            cpuTimeInState.put(c.getName(), prev);
            if (!ok || dtSum <= 0 || maxF <= 0) continue;
            sum += weighted / ((double) dtSum * maxF) * 100.0; used++;
        }
        return used > 0 ? clampPct((float) (sum / used)) : -1;
    }
    /** Instantaneous frequency vs max, for kernels without readable cpufreq statistics. */
    private int cpuFromCpufreq() {
        File[] cpus = new File("/sys/devices/system/cpu").listFiles((d, n) -> n.matches("cpu\\d+"));
        if (cpus == null) return -1;
        float sum = 0; int n = 0;
        for (File c : cpus) {
            long max = readLong(new File(c, "cpufreq/cpuinfo_max_freq"));
            long cur = readLong(new File(c, "cpufreq/scaling_cur_freq"));
            if (cur < 0) cur = readLong(new File(c, "cpufreq/cpuinfo_cur_freq"));
            if (max <= 0 || cur < 0) continue;
            sum += Math.min(100f, 100f * cur / max); n++;
        }
        return n > 0 ? clampPct(sum / n) : -1;
    }
    private int cpuFromLoadAvg() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream("/proc/loadavg")))) {
            float load = Float.parseFloat(br.readLine().trim().split("\\s+")[0]);
            int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
            return clampPct(100f * load / cores);
        } catch (Exception e) { return -1; }
    }

    /* ---------------- GPU (cross-vendor discovery) ---------------- */

    private static final long GPU_REPROBE_INTERVAL_MS = 5000;
    private static final String[] GPU_STATIC_PATHS = {
            // Qualcomm KGSL (Adreno)
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/busy_percent",
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
            "/sys/devices/platform/kgsl-3d0.0/gpu_busy_percentage",
            // Mali / MediaTek
            "/sys/class/misc/mali0/device/utilisation",
            "/sys/class/misc/mali0/device/utilization",
            "/sys/devices/platform/mali/utilization",
            // Other common vendor interfaces
            "/sys/kernel/gpu/gpu_busy",
            "/sys/devices/platform/gpusysfs/gpu_busy",
            "/sys/class/misc/pvrsrvkm/device/utilisation",
            "/sys/class/pvr/utilisation",
            "/sys/class/pvr/gpu_utilisation",
            "/sys/class/drm/card0/device/gpu_busy_percent",
            "/sys/class/devfreq/gpu/load",
            "/sys/kernel/ged/hal/gpu_utilization",
            "/sys/module/ged/parameters/gpu_loading"
    };
    private static final String[] GPU_USAGE_FILES = {
            "gpu_busy_percentage", "busy_percent", "gpu_busy_percent",
            "gpu_load", "utilisation", "utilization", "load", "gpu_busy", "gpubusy"
    };

    private String gpuLoad() {
        long now = SystemClock.elapsedRealtime();
        if (gpuUsageFile == null && (!gpuProbed || now - gpuLastProbeMs >= GPU_REPROBE_INTERVAL_MS))
            probeGpuUsage();
        int v = readGpuUsage();
        if (v < 0) v = shizukuGpuValue;
        if (v < 0) return "N/A";
        gpuEma = gpuEma < 0 ? v : 0.55f * gpuEma + 0.45f * v;
        return String.format(java.util.Locale.US, "%.0f%%", gpuEma);
    }

    private void probeGpuUsage() {
        gpuProbed = true;
        gpuLastProbeMs = SystemClock.elapsedRealtime();
        gpuUsageFile = null;

        for (String path : GPU_STATIC_PATHS) if (acceptGpuNode(new File(path))) return;

        // Sysfs class entries are commonly symlinks, and vendor kernels do not use
        // consistent KGSL/Mali device names. Probe class nodes instead of assuming
        // the GPU is always exposed as /sys/class/devfreq/gpu.
        for (String root : new String[] { "/sys/class/kgsl", "/sys/class/devfreq",
                "/sys/devices/virtual/devfreq", "/sys/class/misc" }) {
            File[] nodes = new File(root).listFiles();
            if (nodes == null) continue;
            for (File node : nodes) {
                String name = node.getName().toLowerCase(java.util.Locale.ROOT);
                if (!isGpuDeviceName(name) && !root.endsWith("/kgsl")) continue;
                if (probeGpuUsageInDirectory(node)) return;
                File device = new File(node, "device");
                if (probeGpuUsageInDirectory(device)) return;
            }
        }

        // Qualcomm and MediaTek frequently expose the real device below
        // /sys/devices/platform/soc/<controller>, not at the legacy class path.
        File[] platform = new File("/sys/devices/platform").listFiles();
        if (platform != null) {
            for (File node : platform) {
                String name = node.getName().toLowerCase(java.util.Locale.ROOT);
                if (isGpuDeviceName(name) && probeGpuUsageInDirectory(node)) return;
                if (name.equals("soc")) {
                    File[] devices = node.listFiles();
                    if (devices == null) continue;
                    for (File device : devices) {
                        String deviceName = device.getName().toLowerCase(java.util.Locale.ROOT);
                        if (isGpuDeviceName(deviceName) && probeGpuUsageInDirectory(device)) return;
                    }
                }
            }
        }
    }

    private boolean probeGpuUsageInDirectory(File dir) {
        for (String name : GPU_USAGE_FILES)
            if (acceptGpuNode(new File(dir, name))) return true;
        return false;
    }

    private boolean acceptGpuNode(File f) {
        if (!f.isFile()) return false;
        String raw = readSmall(f).trim();
        if (raw.isEmpty()) return false;
        if (f.getName().equals("gpubusy")) {
            String[] parts = raw.split("\\s+");
            if (parts.length < 2) return false;
            try {
                Long.parseLong(parts[0]);
                Long.parseLong(parts[1]);
            } catch (NumberFormatException e) { return false; }
            gpuUsageKind = GPU_BUSY_TOTAL;
        } else {
            // Do not mistake gpuinfo/model strings (for example "Mali-G710")
            // or arbitrary sysfs text for a utilization percentage.
            float parsed = parsePercentSmart(raw);
            if (parsed < 0 || parsed > 100) return false;
            gpuUsageKind = GPU_PERCENT;
        }
        gpuUsageFile = f;
        return true;
    }

    private int readGpuUsage() {
        if (gpuUsageFile == null) return -1;
        String raw = readSmall(gpuUsageFile).trim();
        if (raw.isEmpty()) {
            gpuUsageFile = null;
            gpuProbed = false;
            return -1;
        }
        if (gpuUsageKind == GPU_BUSY_TOTAL) {
            String[] p = raw.split("\\s+");
            if (p.length < 2) return -1;
            try {
                long busy = Long.parseLong(p[0]), total = Long.parseLong(p[1]);
                // KGSL gpubusy reports the driver's most recently completed
                // busy/total measurement window. The kernel periodically copies
                // the counters to *_old and resets the accumulators, so these
                // are NOT monotonic lifetime counters: do not subtract samples.
                if (busy < 0 || total <= 0) return -1;
                return clampPct(100f * busy / total);
            } catch (NumberFormatException e) { return -1; }
        }
        int value = parsePercentSmart(raw);
        if (value < 0 || value > 100) {
            gpuUsageFile = null;
            gpuProbed = false;
            return -1;
        }
        return value;
    }
    private static boolean isGpuDeviceName(String name) {
        return name.contains("gpu") || name.contains("kgsl") || name.contains("mali")
                || name.contains("g3d") || name.contains("adreno") || name.contains("pvr")
                || name.contains("powervr") || name.contains("rogue") || name.contains("xclipse")
                || name.contains("sgpu");
    }
    /** Reads a percentage from "15", "15%", "15 @ 400MHz", "gpu_utilisation 23" or a 0..100 float. */
    private static int parsePercentSmart(String raw) {
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        int idx = s.indexOf("util");
        float v = idx >= 0 ? firstNumber(s.substring(idx)) : -1f;
        if (v < 0) v = firstNumber(s);
        return v < 0 ? -1 : clampPct(v);
    }
    private static float firstNumber(String s) {
        int i = 0, n = s.length();
        while (i < n && !Character.isDigit(s.charAt(i)) && s.charAt(i) != '-') i++;
        int start = i;
        if (i < n && s.charAt(i) == '-') i++;
        boolean dot = false;
        while (i < n && (Character.isDigit(s.charAt(i)) || (!dot && s.charAt(i) == '.'))) {
            if (s.charAt(i) == '.') dot = true;
            i++;
        }
        if (i == start) return -1f;
        try { return Float.parseFloat(s.substring(start, i)); } catch (Exception e) { return -1f; }
    }
    private static int clampPct(float v) { return (int) Math.max(0, Math.min(100, Math.round(v))); }
    private static long readLong(File f) {
        String v = readSmall(f).trim();
        int end = 0;
        while (end < v.length() && (Character.isDigit(v.charAt(end)) || v.charAt(end) == '-')) end++;
        if (end == 0) return Long.MIN_VALUE;
        try { return Long.parseLong(v.substring(0, end)); } catch (Exception e) { return Long.MIN_VALUE; }
    }
    private static String readSmall(File f) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f)))) {
            String line = br.readLine(); return line == null ? "" : line;
        } catch (Exception e) { return ""; }
    }
    private static String readAll(File f) {
        if (!f.canRead()) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f)))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        } catch (Exception e) { return ""; }
        return sb.toString();
    }

    private TextView editorTool(String glyph, LinearLayout parent, View.OnClickListener click) {
        TextView b = new TextView(this); b.setText(glyph); b.setTextSize(22); b.setTextColor(Color.WHITE);
        b.setPadding(12, 12, 12, 12); b.setVisibility(View.GONE); b.setOnClickListener(click); parent.addView(b); return b;
    }
    private void setEditorToolsVisible(boolean visible) {
        int v = visible ? View.VISIBLE : View.GONE;
        if (editorSettingsButton != null) editorSettingsButton.setVisibility(v);
        if (editorDeleteButton != null) editorDeleteButton.setVisibility(v);
        if (editorAddButton != null) editorAddButton.setVisibility(v);
        if (editorDoneButton != null) editorDoneButton.setVisibility(v);
    }
    private void showTouchEditor() {
        if (touchPad == null) return;
        if (!touchPad.isEditMode()) {
            editorPadWasVisible = touchPad.getVisibility() == View.VISIBLE;
            touchPad.setVisibility(View.VISIBLE); int slot = slotFor(TOUCH_DEVICE, true); if (slot >= 0) sendPad(slot);
            touchPad.setEditMode(true); setEditorToolsVisible(true);
            if (editControlsButton != null) editControlsButton.setVisibility(View.GONE);
            return;
        }
        showTouchEditorMenu();
    }
    private void finishTouchEditor() {
        if (touchPad == null) return;
        touchPad.saveLayout(); touchPad.setEditMode(false); setEditorToolsVisible(false);
        if (editControlsButton != null) editControlsButton.setVisibility(View.VISIBLE);
        if (!editorPadWasVisible) { touchPad.setVisibility(View.GONE); releaseSlot(TOUCH_DEVICE); }
        else updateTouchPad();
    }
    private void showTouchEditorMenu() {
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.touch_editor_title))
                .setItems(new String[] { S.t(R.string.touch_editor_save), S.t(R.string.touch_editor_done) }, (d, which) -> {
                    if (which == 0) {
                        touchPad.saveLayout(); android.widget.Toast.makeText(this, S.t(R.string.touch_editor_saved), android.widget.Toast.LENGTH_SHORT).show();
                        showTouchEditorMenu();
                    } else finishTouchEditor();
                }).setOnCancelListener(d -> { }).show();
    }
    private static final String[] EDITOR_ACTION_NAMES = {
            "A", "B", "X", "Y", "LB", "RB", "LT", "RT", "L3", "R3",
            "D-pad Up", "D-pad Down", "D-pad Left", "D-pad Right", "START", "BACK", "Left Stick", "Right Stick"
    };
    private static final int[] EDITOR_ACTION_BITS = {
            TouchPad.A, TouchPad.B, TouchPad.X, TouchPad.Y, TouchPad.LB, TouchPad.RB,
            TouchPad.LT, TouchPad.RT, TouchPad.L3, TouchPad.R3, TouchPad.DUP, TouchPad.DDOWN,
            TouchPad.DLEFT, TouchPad.DRIGHT, TouchPad.START, TouchPad.BACK, TouchPad.STICK_L, TouchPad.STICK_R
    };
    private void showAddElementMenu() {
        if (!touchPad.isEditMode()) showTouchEditor();
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.touch_editor_add))
                .setItems(EDITOR_ACTION_NAMES, (d, index) -> {
                    String label = EDITOR_ACTION_NAMES[index];
                    if (EDITOR_ACTION_BITS[index] == TouchPad.LT) label = S.t(R.string.touch_lock);
                    if (EDITOR_ACTION_BITS[index] == TouchPad.RT) label = S.t(R.string.touch_high);
                    if (!touchPad.addButton(label, EDITOR_ACTION_BITS[index]))
                        android.widget.Toast.makeText(this, S.t(R.string.touch_editor_limit), android.widget.Toast.LENGTH_SHORT).show();
                }).show();
    }
    private void showSelectedElementSettings() {
        if (touchPad.selectedLabel() == null) {
            android.widget.Toast.makeText(this, S.t(R.string.touch_editor_select_size), android.widget.Toast.LENGTH_SHORT).show(); return;
        }
        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(18 * getResources().getDisplayMetrics().density); panel.setPadding(pad, pad, pad, 0);
        android.widget.Spinner action = new android.widget.Spinner(this);
        action.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_item, EDITOR_ACTION_NAMES));
        int selected = 0;
        for (int i = 0; i < EDITOR_ACTION_BITS.length; i++) if (EDITOR_ACTION_BITS[i] == touchPad.selectedBit()) { selected = i; break; }
        action.setSelection(selected); panel.addView(action);
        android.widget.TextView behaviorLabel = new android.widget.TextView(this); behaviorLabel.setText(S.t(R.string.touch_editor_behavior)); panel.addView(behaviorLabel);
        android.widget.Spinner behavior = new android.widget.Spinner(this);
        behavior.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[] { S.t(R.string.touch_editor_hold), S.t(R.string.touch_editor_toggle) }));
        behavior.setSelection(touchPad.selectedToggleMode() ? 1 : 0);
        behavior.setEnabled(touchPad.selectedBit() != TouchPad.STICK_L && touchPad.selectedBit() != TouchPad.STICK_R); panel.addView(behavior);
        android.widget.TextView sizeLabel = new android.widget.TextView(this); sizeLabel.setText(S.t(R.string.touch_editor_size)); panel.addView(sizeLabel);
        android.widget.SeekBar size = new android.widget.SeekBar(this); size.setMax(100);
        size.setProgress(Math.max(0, Math.min(100, Math.round((touchPad.selectedSize() - 0.025f) / 0.135f * 100f)))); panel.addView(size);
        android.widget.TextView opacityLabel = new android.widget.TextView(this); opacityLabel.setText(S.t(R.string.touch_editor_opacity)); panel.addView(opacityLabel);
        android.widget.SeekBar opacity = new android.widget.SeekBar(this); opacity.setMax(100);
        opacity.setProgress(Math.round(touchPad.selectedOpacity() * 100f)); panel.addView(opacity);
        new android.app.AlertDialog.Builder(this).setTitle(S.t(R.string.touch_editor_settings)).setView(panel)
                .setPositiveButton(S.t(R.string.btn_back), (d, w) -> {
                    int i = action.getSelectedItemPosition();
                    touchPad.setSelectedAction(EDITOR_ACTION_NAMES[i], EDITOR_ACTION_BITS[i]);
                    touchPad.setSelectedToggleMode(behavior.isEnabled() && behavior.getSelectedItemPosition() == 1);
                    touchPad.setSelectedSize(0.025f + size.getProgress() / 100f * 0.135f);
                    touchPad.setSelectedOpacity(Math.max(8, opacity.getProgress()) / 100f); touchPad.saveLayout();
                }).setNegativeButton(S.t(R.string.btn_cancel), null).show();
    }

    /** OOM-safe reader for the last 100 lines of acrecomp.log (at most 32 KiB). */
    static String readLogTail100(File f) {
        if (!f.isFile()) return "(no log yet)";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            int cap = (int) Math.min(len, 32768L);
            raf.seek(len - cap);
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int start = Math.max(0, lines.length - 100);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < lines.length; i++) sb.append(lines[i]).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "Log read error: " + e.getMessage();
        }
    }

    // ---- input: gamepad -> XInput controller 0, keyboard -> Windows keys ----------
    static int xinputBit(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP: return 0x0001;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x0002;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x0004;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x0008;
            case KeyEvent.KEYCODE_BUTTON_START: return 0x0010;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 0x0020;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 0x0040;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 0x0080;
            case KeyEvent.KEYCODE_BUTTON_L1: return 0x0100;
            case KeyEvent.KEYCODE_BUTTON_R1: return 0x0200;
            case KeyEvent.KEYCODE_BUTTON_A: return 0x1000;
            case KeyEvent.KEYCODE_BUTTON_B: return 0x2000;
            case KeyEvent.KEYCODE_BUTTON_X: return 0x4000;
            case KeyEvent.KEYCODE_BUTTON_Y: return 0x8000;
        }
        return 0;
    }
    static int windowsKey(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) return 'A' + (keyCode - KeyEvent.KEYCODE_A);
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) return '0' + (keyCode - KeyEvent.KEYCODE_0);
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) return 0x70 + (keyCode - KeyEvent.KEYCODE_F1);
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER: return 0x0D;
            case KeyEvent.KEYCODE_ESCAPE: return 0x1B;
            case KeyEvent.KEYCODE_SPACE: return 0x20;
            case KeyEvent.KEYCODE_DEL: return 0x08;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0x2E;
            case KeyEvent.KEYCODE_TAB: return 0x09;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x25;
            case KeyEvent.KEYCODE_DPAD_UP: return 0x26;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x27;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x28;
        }
        return 0;
    }
    void sendPad(int slot) {
        int[] st = pad[slot];
        nativePad(slot, slotDevice[slot] != NO_DEVICE, st[0] | st[1], st[2], st[3], st[4], st[5], st[6], st[7]);
    }
    static boolean isGamepad(InputDevice d) {
        if (d == null || d.isVirtual()) return false;
        int src = d.getSources();
        return (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }
    /** The XInput slot of an input device (creating one if asked and a slot is free), or -1. */
    int slotFor(int device, boolean create) {
        // injected gamepad events (adb "input gamepad", accessibility tools) come from the
        // virtual device: they act on the first controller
        if (device == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) {
            for (int i = 0; i < PADS; i++) if (slotDevice[i] != NO_DEVICE) return i;
        }
        for (int i = 0; i < PADS; i++) if (slotDevice[i] == device) return i;
        if (!create) return -1;
        for (int i = 0; i < PADS; i++) if (slotDevice[i] == NO_DEVICE) {
            slotDevice[i] = device; java.util.Arrays.fill(pad[i], 0);
            Log.i(TAG, "controller " + i + " = " + (device == TOUCH_DEVICE ? "touch pad" : String.valueOf(InputDevice.getDevice(device))));
            return i;
        }
        return -1;
    }
    void releaseSlot(int device) {
        int i = slotFor(device, false);
        if (i < 0) return;
        java.util.Arrays.fill(pad[i], 0);
        slotDevice[i] = NO_DEVICE;
        if (started) sendPad(i);              // reports "disconnected"
    }
    boolean anyGamepad() {
        for (int id : InputDevice.getDeviceIds()) if (isGamepad(InputDevice.getDevice(id))) return true;
        return false;
    }
    /** Slots for the controllers present at start: built-in ones first, then the others. */
    void assignPads() {
        java.util.List<InputDevice> devs = new java.util.ArrayList<>();
        for (int id : InputDevice.getDeviceIds()) { InputDevice d = InputDevice.getDevice(id); if (isGamepad(d)) devs.add(d); }
        devs.sort((a, b) -> Boolean.compare(a.isExternal(), b.isExternal()));
        for (InputDevice d : devs) slotFor(d.getId(), true);
        updateTouchPad();
        for (int i = 0; i < PADS; i++) if (slotDevice[i] != NO_DEVICE) sendPad(i);
    }
    /** Shows the touch pad per the setting ("auto": only without a controller). */
    void updateTouchPad() {
        String mode = Launcher.get(prefs, "touch");
        boolean show = started && (touchPad.isEditMode() || (touchOverlayOverride ? touchOverlayUserState
                : (mode.equals("on") || (mode.equals("auto") && !anyGamepad()))));
        if (show && touchPad.getVisibility() != View.VISIBLE) {
            touchPad.setVisibility(View.VISIBLE);
            int slot = slotFor(TOUCH_DEVICE, true); if (slot >= 0) sendPad(slot);
        } else if (!show && touchPad.getVisibility() == View.VISIBLE) {
            touchPad.reset(); touchPad.setVisibility(View.GONE); releaseSlot(TOUCH_DEVICE);
        }
        if (padToggleButton != null) padToggleButton.setAlpha(show ? 1.0f : 0.45f);
    }

    /** Vibration from the game (XInputSetState, called on a game thread via JNI). */
    @SuppressWarnings("deprecation")
    static void onRumble(int slot, int low, int high) {
        MainActivity a = current;
        if (a == null || slot < 0 || slot >= PADS) return;
        int dev = a.slotDevice[slot];
        int amp = Math.min(255, Math.max(low, high) * 255 / 65535);
        android.os.Vibrator v = null;
        if (dev != NO_DEVICE && dev != TOUCH_DEVICE) { InputDevice d = InputDevice.getDevice(dev); if (d != null && d.getVibrator().hasVibrator()) v = d.getVibrator(); }
        if (v == null && (slot == 0 || dev == TOUCH_DEVICE)) v = (android.os.Vibrator) a.getSystemService(VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) return;
        if (amp <= 0) { v.cancel(); return; }
        try { v.vibrate(android.os.VibrationEffect.createOneShot(1500, Math.max(1, amp))); }
        catch (Exception e) { Log.w(TAG, "vibrate", e); }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e);
        if (!started) {
            // start screen: D-pad / stick move the focus (framework), A selects, B goes back
            boolean down0 = e.getAction() == KeyEvent.ACTION_DOWN;
            if (code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_BUTTON_START) {
                if (down0 && e.getRepeatCount() == 0) { View f = getCurrentFocus(); if (f != null) f.performClick(); }
                return true;
            }
            if (code == KeyEvent.KEYCODE_BUTTON_B || code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                if (down0 && e.getRepeatCount() == 0 && !launcher.back() && code == KeyEvent.KEYCODE_BACK) moveTaskToBack(true);
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        InputDevice dev = e.getDevice();
        int devSrc = (dev != null ? dev.getSources() : 0) | e.getSource();
        boolean fromPad = KeyEvent.isGamepadButton(code)
                || (devSrc & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (devSrc & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        int slot = fromPad ? slotFor(e.getDeviceId(), true) : -1;
        if (slot >= 0) {
            int[] st = pad[slot];
            if (code == KeyEvent.KEYCODE_BUTTON_L2) { st[2] = down ? 255 : 0; sendPad(slot); return true; }
            if (code == KeyEvent.KEYCODE_BUTTON_R2) { st[3] = down ? 255 : 0; sendPad(slot); return true; }
            int bit = xinputBit(code);
            if (code == KeyEvent.KEYCODE_BACK) bit = 0x2000;       // Back acts as B
            if (bit != 0) {
                if (down) st[0] |= bit; else st[0] &= ~bit;
                sendPad(slot);
                return true;
            }
        }
        int vk = code == KeyEvent.KEYCODE_BACK ? 0x1B : windowsKey(code);
        if (vk != 0) {
            if (e.getRepeatCount() == 0 || !down) nativeKey(vk, down);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    static int axis(float v) { return Math.max(-32767, Math.min(32767, Math.round(v * 32767f))); }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (!started) return super.dispatchGenericMotionEvent(e);   // start screen: the stick moves the focus
        int slot = (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && e.getAction() == MotionEvent.ACTION_MOVE
                ? slotFor(e.getDeviceId(), true) : -1;
        if (slot >= 0) {
            int[] st = pad[slot];
            st[4] = axis(e.getAxisValue(MotionEvent.AXIS_X));
            st[5] = axis(-e.getAxisValue(MotionEvent.AXIS_Y));
            st[6] = axis(e.getAxisValue(MotionEvent.AXIS_Z));
            st[7] = axis(-e.getAxisValue(MotionEvent.AXIS_RZ));
            float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
            st[2] = Math.round(Math.max(0f, Math.min(1f, lt)) * 255f);
            st[3] = Math.round(Math.max(0f, Math.min(1f, rt)) * 255f);
            float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X), hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            st[1] = (hy < -0.5f ? 0x0001 : 0) | (hy > 0.5f ? 0x0002 : 0) | (hx < -0.5f ? 0x0004 : 0) | (hx > 0.5f ? 0x0008 : 0);
            sendPad(slot);
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }
    @Override protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener);
        unbindShizukuGpuService();
        gpuMetricsExecutor.shutdownNow();
        super.onDestroy();
    }
}
