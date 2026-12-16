package ch.plum.acrecomp;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.graphics.Typeface;
import android.os.Bundle;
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
    static native void nativePad(int index, boolean connected, int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    static native void nativeKey(int vk, boolean down);
    static native void nativeMouse(float nx, float ny, int buttons, int wheel);
    static native void nativeSetMaxFps(int fps);
    static native void nativeSetEnv(String key, String value);
    static native void nativePause(boolean paused);
    static native boolean nativeIsLazyJit();
    static native long[] nativeJitStats();
    static native int nativeClearJitCache(String dir);

    private TextView status, log, fpsHud, gameMenuButton;
    private int hudLastPresent;
    private long hudLastTime;
    private SurfaceView gameView;
    Surface surfaceHolderSurface() { return gameView != null ? gameView.getHolder().getSurface() : null; }
    private View overlay;
    private Launcher launcher;
    private SharedPreferences prefs;
    private volatile GameImporter importer;
    private SaveGameManager.Pair pendingSaveExport;
    static final int REQ_TREE = 11, REQ_ZIP = 12, REQ_DRIVER = 13, REQ_EXPORT_LOG = 14, REQ_SAVE_IMPORT = 15, REQ_SAVE_EXPORT = 16;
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
    private KeyboardMousePad keyboardPad;
    private TextSink textSink;
    private TextView kbdButton, padToggleButton, editorHelpButton, editorSettingsButton, editorCameraButton, editorModeButton, editorDeleteButton, editorAddButton, editorDoneButton;
    private boolean touchOverlayOverride, touchOverlayUserState, editorPadWasVisible, editorKeyboardWasVisible, editorModeKeyboard;
    private boolean gamepadInputEnabled = true;
    private static MainActivity current;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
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
                if (!gamepadInputEnabled) return;
                int slot = promoteToSlot0(TOUCH_DEVICE);
                if (slot < 0) return;
                int[] st = pad[slot];
                st[0] = buttons; st[1] = 0; st[2] = lt; st[3] = rt; st[4] = lx; st[5] = ly; st[6] = rx; st[7] = ry;
                sendPad(slot);
            }
            @Override public void onKey(int vk, boolean down) { nativeKey(vk, down); }
            @Override public void onCameraMouse(float dx, float dy) {
                if (!started || touchPad.getWidth() <= 0 || touchPad.getHeight() <= 0) return;
                touchX = Math.max(0f, Math.min(1f, touchX + dx / touchPad.getWidth()));
                touchY = Math.max(0f, Math.min(1f, touchY + dy / touchPad.getHeight()));
                nativeMouse(touchX, touchY, 0, 0);
            }
        });
        touchPad.setTapListener((nx, ny) -> {
            if (!started) return;
            touchX = nx; touchY = ny;
            ui.removeCallbacks(touchPress); ui.removeCallbacks(touchRelease);
            touchDown = false; touchUpPending = true;
            nativeMouse(nx, ny, 0, 0);
            ui.postDelayed(touchPress, 70);
        });
        touchPad.setVisibility(View.GONE);
        frame.addView(touchPad, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        keyboardPad = new KeyboardMousePad(this, new KeyboardMousePad.Listener() {
            @Override public void onKey(int vk, boolean down) { nativeKey(vk, down); }
            @Override public void onMouseButtons(int buttons) { nativeMouse(touchX, touchY, buttons, 0); }
            @Override public void onMouseMove(float dx, float dy) {
                if (!started || keyboardPad.getWidth() <= 0 || keyboardPad.getHeight() <= 0) return;
                touchX = Math.max(0f, Math.min(1f, touchX + dx / keyboardPad.getWidth()));
                touchY = Math.max(0f, Math.min(1f, touchY + dy / keyboardPad.getHeight()));
                nativeMouse(touchX, touchY, keyboardPad.mouseButtons(), 0);
            }
            @Override public void onMouseAbsolute(float nx, float ny, int buttons, int wheel) {
                touchX=Math.max(0f,Math.min(1f,nx));touchY=Math.max(0f,Math.min(1f,ny));
                nativeMouse(touchX,touchY,buttons,wheel);
            }
        });
        keyboardPad.setVisibility(View.GONE);
        frame.addView(keyboardPad, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // Lightweight in-game performance HUD and menu. FPS is measured from actual native presents.
        fpsHud = new TextView(this);
        fpsHud.setTextColor(Color.WHITE);
        fpsHud.setTextSize(12);
        fpsHud.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        fpsHud.setBackgroundColor(Color.argb(115, 0, 0, 0));
        fpsHud.setPadding(10, 6, 10, 6);
        fpsHud.setVisibility(View.GONE);
        FrameLayout.LayoutParams fpsLp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        fpsLp.setMargins(12, 12, 0, 0);
        frame.addView(fpsHud, fpsLp);
        // Persistent quick toolbar: gamepad visibility, in-game menu/editor, soft keyboard.
        textSink = new TextSink(this, (vk, down) -> nativeKey(vk, down));
        frame.addView(textSink, new FrameLayout.LayoutParams(1, 1));
        LinearLayout topTools = new LinearLayout(this);
        topTools.setOrientation(LinearLayout.HORIZONTAL);
        padToggleButton = new TextView(this);
        padToggleButton.setText("⌨️"); padToggleButton.setTextSize(22);
        padToggleButton.setTextColor(Color.WHITE); padToggleButton.setPadding(14, 12, 14, 12);
        padToggleButton.setVisibility(View.GONE);
        padToggleButton.setContentDescription(S.t(R.string.control_mode_keyboard));
        padToggleButton.setOnClickListener(v -> setControlMode("keyboard".equals(Launcher.get(prefs, "control_mode")) ? "gamepad" : "keyboard"));
        topTools.addView(padToggleButton);
        gameMenuButton = new TextView(this);
        gameMenuButton.setText("⚙️"); gameMenuButton.setTextSize(22);
        gameMenuButton.setTextColor(Color.WHITE); gameMenuButton.setPadding(14, 12, 14, 12);
        gameMenuButton.setVisibility(View.GONE);
        gameMenuButton.setOnClickListener(v -> showInGameMenu());
        topTools.addView(gameMenuButton);
        editorHelpButton = editorTool("?", topTools, v -> showTouchEditorHelp());
        editorHelpButton.setContentDescription(getString(R.string.touch_editor_title));
        editorSettingsButton = editorTool("⚙️", topTools, v -> showSelectedElementSettings());
        editorCameraButton = editorTool("🎯", topTools, v -> showCameraSettings());
        editorModeButton = editorTool("⌨️", topTools, v -> switchEditorMode());
        editorDeleteButton = editorTool("🗑️", topTools, v -> {
            boolean removed = editorModeKeyboard ? keyboardPad.removeSelected() : touchPad.removeSelected();
            if (!removed) android.widget.Toast.makeText(this, R.string.touch_editor_select_delete, android.widget.Toast.LENGTH_SHORT).show();
        });
        editorAddButton = editorTool("＋", topTools, v -> showAddElementMenu());
        editorDoneButton = editorTool("✓", topTools, v -> finishTouchEditor());
        kbdButton = new TextView(this);
        kbdButton.setText("⌨️"); kbdButton.setTextSize(22);
        kbdButton.setTextColor(Color.WHITE); kbdButton.setPadding(14, 12, 18, 12);
        kbdButton.setVisibility(View.GONE); kbdButton.setOnClickListener(v -> textSink.toggle());
        topTools.addView(kbdButton);
        frame.addView(topTools, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
        current = this;
        ((android.hardware.input.InputManager) getSystemService(INPUT_SERVICE)).registerInputDeviceListener(
                new android.hardware.input.InputManager.InputDeviceListener() {
                    // the touch pad gives up its slot first, so a controller connected later takes over slot 0
                    // (the one the game uses) instead of slot 1
                    @Override public void onInputDeviceAdded(int id) { updateTouchPad(); if (started && gamepadInputEnabled && isGamepad(InputDevice.getDevice(id))) { int s2 = slotFor(id, true); if (s2 >= 0) sendPad(s2); } }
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
            @Override public void importSaves() { pickSaveImportFolder(); }
            @Override public void exportSaves() { prepareSaveExport(); }
            @Override public void cancelImport() { GameImporter im = importer; if (im != null) im.cancel(); }
            @Override public void onLanguageChanged(String lang) {
                S.apply(MainActivity.this, lang);
                touchPad.refreshLabels();
                if (gameMenuButton != null && !touchPad.isEditMode()) gameMenuButton.setText(S.t(R.string.hud_menu));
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
            @Override public void importDriver() { pickDriver(); }
            @Override public void removeDriver(String id) {
                VulkanDriverManager.remove(MainActivity.this, id);
                prefs.edit().putString("driver", "auto").apply();
                launcher.setStatusNotice(S.t(R.string.drv_removed));
            }
            @Override public void copyLog() {
                String text = buildCopyLog(new File(userDir(), "acrecomp.log"));
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("ACRecomp log", text));
                launcher.setStatusNotice(S.t(R.string.log_copied));
            }
            @Override public void exportLog() { exportLogForGithub(); }
            @Override public void quit() { finishAndRemoveTask(); android.os.Process.killProcess(android.os.Process.myPid()); }
        });
        frame.addView(launcher.root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        launcher.root.setVisibility(started ? View.GONE : View.VISIBLE);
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
    void pickSaveImportFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(i, REQ_SAVE_IMPORT); }
        catch (Exception e) { launcher.setStatusNotice(S.f(R.string.save_picker_failed, e.getMessage())); }
    }

    void prepareSaveExport() {
        new Thread(() -> {
            try {
                File dir = SaveGameManager.directory(userDir());
                SaveGameManager.Scan scan = SaveGameManager.scanLocal(dir);
                ui.post(() -> {
                    if (!scan.incomplete.isEmpty()) showIncompleteSaveWarning(scan.incomplete,
                            () -> chooseSavePair(scan.pairs, pair -> {
                                pendingSaveExport = pair;
                                pickSaveExportFolder();
                            }, false));
                    else chooseSavePair(scan.pairs, pair -> {
                        pendingSaveExport = pair;
                        pickSaveExportFolder();
                    }, false);
                });
            } catch (Exception e) {
                ui.post(() -> launcher.setStatusNotice(S.f(R.string.save_export_failed, String.valueOf(e.getMessage()))));
            }
        }, "save-scan-local").start();
    }

    void pickSaveExportFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(i, REQ_SAVE_EXPORT); }
        catch (Exception e) { launcher.setStatusNotice(S.f(R.string.save_picker_failed, e.getMessage())); }
    }

    private interface SavePairAction { void run(SaveGameManager.Pair pair); }

    private void chooseSavePair(java.util.List<SaveGameManager.Pair> pairs, SavePairAction action, boolean importing) {
        if (pairs == null || pairs.isEmpty()) {
            launcher.setStatusNotice(S.t(R.string.save_pair_not_found));
            launcher.showSaves();
            return;
        }
        if (pairs.size() == 1) { action.run(pairs.get(0)); return; }
        String[] names = new String[pairs.size()];
        for (int i = 0; i < pairs.size(); i++) names[i] = pairs.get(i).base;
        new android.app.AlertDialog.Builder(this)
                .setTitle(S.t(R.string.save_choose_pair))
                .setItems(names, (dialog, which) -> action.run(pairs.get(which)))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> launcher.showSaves())
                .show();
    }

    private void showIncompleteSaveWarning(java.util.List<String> incomplete, Runnable next) {
        StringBuilder message = new StringBuilder(S.t(R.string.save_pair_incomplete));
        for (String name : incomplete) message.append("\n• ").append(name);
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.save_warning_title)
                .setMessage(message.toString())
                .setPositiveButton(android.R.string.ok, (dialog, which) -> next.run())
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> launcher.showSaves())
                .show();
    }

    private void exportSelectedSave(Uri tree, SaveGameManager.Pair pair) {
        new Thread(() -> {
            try {
                SaveGameManager.exportPair(getContentResolver(), tree, pair, SaveGameManager.directory(userDir()));
                ui.post(() -> {
                    launcher.setStatusNotice(S.f(R.string.save_exported, pair.base));
                    launcher.showSaves();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    launcher.setStatusNotice(S.f(R.string.save_export_failed, String.valueOf(e.getMessage())));
                    launcher.showSaves();
                });
            }
        }, "save-export").start();
    }

    private void importSelectedSave(Uri tree, SaveGameManager.Pair pair) {
        new Thread(() -> {
            try {
                SaveGameManager.importPair(getContentResolver(), tree, pair, SaveGameManager.directory(userDir()));
                ui.post(() -> {
                    launcher.setStatusNotice(S.f(R.string.save_imported, pair.base));
                    launcher.showSaves();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    launcher.setStatusNotice(S.f(R.string.save_import_failed, String.valueOf(e.getMessage())));
                    launcher.showSaves();
                });
            }
        }, "save-import").start();
    }

    void pickZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        try { startActivityForResult(i, REQ_ZIP); } catch (Exception e) { launcher.importFinished(false, S.f(R.string.no_picker, e.getMessage())); }
    }
    void pickDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_DRIVER); } catch (Exception e) { launcher.setStatusNotice(S.f(R.string.no_picker, e.getMessage())); }
    }
    void exportLogForGithub() {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "ac1-log-" + ts + ".txt");
        try { startActivityForResult(i, REQ_EXPORT_LOG); } catch (Exception e) { launcher.setStatusNotice(S.f(R.string.no_picker, e.getMessage())); }
    }
    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_SAVE_IMPORT) {
            if (res != RESULT_OK || data == null || data.getData() == null) { launcher.showSaves(); return; }
            Uri tree = data.getData();
            new Thread(() -> {
                try {
                    SaveGameManager.Scan scan = SaveGameManager.scan(getContentResolver(), tree);
                    ui.post(() -> {
                        Runnable choose = () -> chooseSavePair(scan.pairs, pair -> importSelectedSave(tree, pair), true);
                        if (!scan.incomplete.isEmpty()) showIncompleteSaveWarning(scan.incomplete, choose);
                        else choose.run();
                    });
                } catch (Exception e) {
                    ui.post(() -> {
                        launcher.setStatusNotice(S.f(R.string.save_import_failed, String.valueOf(e.getMessage())));
                        launcher.showSaves();
                    });
                }
            }, "save-scan-import").start();
            return;
        }
        if (req == REQ_SAVE_EXPORT) {
            if (res != RESULT_OK || data == null || data.getData() == null) { launcher.showSaves(); return; }
            Uri tree = data.getData();
            SaveGameManager.Pair pair = pendingSaveExport;
            pendingSaveExport = null;
            if (pair == null) { launcher.showSaves(); return; }
            new Thread(() -> {
                try {
                    boolean conflict = SaveGameManager.hasConflictingFiles(getContentResolver(), tree, pair);
                    ui.post(() -> {
                        if (conflict) {
                            new android.app.AlertDialog.Builder(this)
                                    .setTitle(R.string.save_overwrite_title)
                                    .setMessage(R.string.save_overwrite_message)
                                    .setNegativeButton(android.R.string.cancel, (dialog, which) -> launcher.showSaves())
                                    .setPositiveButton(R.string.save_overwrite, (dialog, which) -> exportSelectedSave(tree, pair))
                                    .show();
                        } else exportSelectedSave(tree, pair);
                    });
                } catch (Exception e) {
                    ui.post(() -> {
                        launcher.setStatusNotice(S.f(R.string.save_export_failed, String.valueOf(e.getMessage())));
                        launcher.showSaves();
                    });
                }
            }, "save-export-check").start();
            return;
        }
        if (req == REQ_EXPORT_LOG) {
            if (res != RESULT_OK || data == null || data.getData() == null) { launcher.showSettings(); return; }
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    byte[] payload = buildExportLog().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                        if (os == null) throw new java.io.IOException("openOutputStream returned null");
                        os.write(payload);
                        os.flush();
                    }
                    int kb = Math.max(1, (payload.length + 1023) / 1024);
                    ui.post(() -> {
                        launcher.setStatusNotice(S.f(R.string.log_exported, kb));
                        launcher.showSettings();
                    });
                } catch (Exception e) {
                    ui.post(() -> {
                        launcher.setStatusNotice(S.f(R.string.log_export_failed, String.valueOf(e.getMessage())));
                        launcher.showSettings();
                    });
                }
            }, "log-export").start();
            return;
        }
        if (req == REQ_DRIVER) {
            if (res != RESULT_OK || data == null || data.getData() == null) { launcher.showSettings(); return; }
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    VulkanDriverManager.CustomDriver drv = VulkanDriverManager.importUri(MainActivity.this, uri);
                    prefs.edit().putString("driver", "custom:" + drv.id).apply();
                    ui.post(() -> {
                        launcher.setStatusNotice(S.f(R.string.drv_imported, drv.name));
                        launcher.showSettings();
                    });
                } catch (Exception e) {
                    ui.post(() -> {
                        launcher.setStatusNotice(S.f(R.string.drv_import_failed, String.valueOf(e.getMessage())));
                        launcher.showSettings();
                    });
                }
            }, "drv-import").start();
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
        fpsHud.setVisibility("1".equals(Launcher.get(prefs, "fps_hud")) ? View.VISIBLE : View.GONE);
        gameMenuButton.setVisibility(View.VISIBLE);
        padToggleButton.setVisibility(View.VISIBLE);
        kbdButton.setVisibility(View.VISIBLE);
        hudLastPresent = nativePresentCount(); hudLastTime = SystemClock.elapsedRealtime();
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
        if (!envs.contains(";AC_LANGUAGE=")) nativeSetEnv("AC_LANGUAGE", "Russian".equals(Launcher.get(prefs, "lang")) ? "English" : Launcher.get(prefs, "lang"));
        if (!envs.contains(";AC_VK_DRIVER=") && !envs.contains(";AC_VK_DRIVER_DIR=")) {
            VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, prefs);
            if (cd != null) {
                nativeSetEnv("AC_VK_DRIVER", "custom");
                nativeSetEnv("AC_VK_DRIVER_DIR", cd.dirPath);
                nativeSetEnv("AC_VK_DRIVER_LIB", cd.libName);
                nativeSetEnv("AC_VK_DRIVER_NAME", cd.name);
            } else {
                String mode = Launcher.get(prefs, "driver");
                if (mode.startsWith("custom:")) mode = "auto";
                nativeSetEnv("AC_VK_DRIVER", mode);
                nativeSetEnv("AC_VK_DRIVER_DIR", "");
                nativeSetEnv("AC_VK_DRIVER_LIB", "");
                nativeSetEnv("AC_VK_DRIVER_NAME", "");
            }
        }
        File user = userDir();
        File temp = new File(getCacheDir(), "temp");
        user.mkdirs(); temp.mkdirs();
        status.setText("Starting AssassinsCreed_Dx9.exe ...");
        // Report the controllers as connected from the start (handhelds have one built in):
        // the engine only looks for newly connected XInput pads now and then, so a
        // first button press on a "not yet connected" pad would be missed.
        gamepadInputEnabled = !"keyboard".equals(Launcher.get(prefs, "control_mode"));
        assignPads();
        updateTouchPad();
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
                long now = SystemClock.elapsedRealtime();
                int presents = nativePresentCount();
                if (hudLastTime > 0 && now > hudLastTime) {
                    float fps = Math.max(0, presents - hudLastPresent) * 1000f / (now - hudLastTime);
                    fpsHud.setText(String.format(java.util.Locale.US, "FPS %.1f", fps));
                }
                hudLastPresent = presents; hudLastTime = now;
                boolean stopped = s != null && (s.startsWith("Stopped") || s.startsWith("signal") || s.startsWith("Guest entry returned"));
                boolean show = overlayPinned || stopped || nativePresentCount() == 0;
                overlay.setVisibility(show ? View.VISIBLE : View.GONE);
                if (show) { String t = nativeLogTail(); if (t != null) log.setText(t); }
            }
            poll();
        }, 300);
    }

    private TextView editorTool(String glyph, LinearLayout parent, View.OnClickListener click) {
        TextView b = new TextView(this);
        b.setText(glyph); b.setTextSize(22); b.setTextColor(Color.WHITE);
        b.setPadding(12, 12, 12, 12); b.setVisibility(View.GONE); b.setOnClickListener(click);
        parent.addView(b); return b;
    }

    private void setEditorToolsVisible(boolean visible) {
        int v = visible ? View.VISIBLE : View.GONE;
        if (editorHelpButton != null) editorHelpButton.setVisibility(v);
        if (editorSettingsButton != null) editorSettingsButton.setVisibility(v);
        if (editorCameraButton != null) editorCameraButton.setVisibility(v);
        if (editorModeButton != null) editorModeButton.setVisibility(v);
        if (editorDeleteButton != null) editorDeleteButton.setVisibility(v);
        if (editorAddButton != null) editorAddButton.setVisibility(v);
        if (editorDoneButton != null) editorDoneButton.setVisibility(v);
    }

    private void showTouchEditor() {
        editorModeKeyboard = "keyboard".equals(Launcher.get(prefs, "control_mode"));
        if (editorModeKeyboard) {
            editorKeyboardWasVisible = keyboardPad.getVisibility() == View.VISIBLE;
            keyboardPad.setVisibility(View.VISIBLE);
            keyboardPad.setEditMode(true);
        } else {
            editorPadWasVisible = touchPad.getVisibility() == View.VISIBLE;
            touchPad.setVisibility(View.VISIBLE);
            touchPad.setEditMode(true);
        }
        setEditorToolsVisible(true);
        if (editorModeButton != null) editorModeButton.setText(editorModeKeyboard ? "🎮" : "⌨️");
        if (editorCameraButton != null) editorCameraButton.setVisibility(editorModeKeyboard ? View.GONE : View.VISIBLE);
        if (gameMenuButton != null) gameMenuButton.setVisibility(View.GONE);
        if (padToggleButton != null) padToggleButton.setVisibility(View.GONE);
    }

    private void switchEditorMode() {
        if (editorModeKeyboard) {
            keyboardPad.save(); keyboardPad.setEditMode(false); keyboardPad.setVisibility(View.GONE);
            editorModeKeyboard=false;
            setControlMode("gamepad");
            touchPad.setVisibility(View.VISIBLE); touchPad.setEditMode(true);
        } else {
            touchPad.saveLayout(); touchPad.setEditMode(false); touchPad.setVisibility(View.GONE);
            editorModeKeyboard=true;
            setControlMode("keyboard");
            keyboardPad.setVisibility(View.VISIBLE); keyboardPad.setEditMode(true);
        }
        if (editorModeButton != null) editorModeButton.setText(editorModeKeyboard ? "🎮" : "⌨️");
        if (editorCameraButton != null) editorCameraButton.setVisibility(editorModeKeyboard ? View.GONE : View.VISIBLE);
    }

    private void finishTouchEditor() {
        if (editorModeKeyboard) {
            keyboardPad.save(); keyboardPad.setEditMode(false);
            if (!editorKeyboardWasVisible) keyboardPad.setVisibility(View.GONE);
        } else {
            touchPad.saveLayout(); touchPad.setEditMode(false);
            if (!editorPadWasVisible) touchPad.setVisibility(View.GONE);
        }
        setEditorToolsVisible(false);
        if (editorCameraButton != null) editorCameraButton.setVisibility(View.GONE);
        if (gameMenuButton != null) gameMenuButton.setVisibility(started ? View.VISIBLE : View.GONE);
        if (padToggleButton != null) padToggleButton.setVisibility(started ? View.VISIBLE : View.GONE);
        updateTouchPad();
    }

    private void showTouchEditorHelp() {
        new android.app.AlertDialog.Builder(this)
                .setTitle(editorModeKeyboard ? R.string.keyboard_editor_title : R.string.touch_editor_title)
                .setMessage(editorModeKeyboard ? R.string.keyboard_editor_hint : R.string.touch_editor_hint)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void showTouchEditorMenu() {
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.touch_editor_title)
                .setItems(new String[] { S.t(R.string.touch_editor_save), S.t(R.string.touch_editor_done) }, (d, which) -> {
                    if (which == 0) {
                        touchPad.saveLayout();
                        android.widget.Toast.makeText(this, R.string.touch_editor_saved, android.widget.Toast.LENGTH_SHORT).show();
                        showTouchEditorMenu();
                    } else {
                        finishTouchEditor();
                    }
                }).setOnCancelListener(d -> { /* Keep editor active; controls remain freely movable. */ }).show();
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
        if (editorModeKeyboard) {
            final String[] names={"W","A","S","D","SPACE","SHIFT","CTRL","E","F","Q","R","1","2","3","LMB","RMB","MMB"};
            final int[] codes={'W','A','S','D',0x20,0x10,0x11,'E','F','Q','R','1','2','3',
                    KeyboardMousePad.MOUSE_LEFT,KeyboardMousePad.MOUSE_RIGHT,KeyboardMousePad.MOUSE_MIDDLE};
            new android.app.AlertDialog.Builder(this).setTitle(R.string.keyboard_add_control)
                    .setItems(names,(d,i)->{
                        boolean mouse=i>=14;
                        boolean ok=mouse?keyboardPad.addMouse(names[i],codes[i]):keyboardPad.addKey(names[i],codes[i]);
                        if(!ok)android.widget.Toast.makeText(this,R.string.touch_editor_limit,android.widget.Toast.LENGTH_SHORT).show();
                    }).show();
            return;
        }
        if (!touchPad.isEditMode()) showTouchEditor();
        new android.app.AlertDialog.Builder(this).setTitle(R.string.touch_editor_add)
                .setItems(EDITOR_ACTION_NAMES, (d, index) -> {
                    String label = EDITOR_ACTION_NAMES[index];
                    if (EDITOR_ACTION_BITS[index] == TouchPad.LT) label = S.t(R.string.touch_lock);
                    if (EDITOR_ACTION_BITS[index] == TouchPad.RT) label = S.t(R.string.touch_high);
                    if (!touchPad.addButton(label, EDITOR_ACTION_BITS[index]))
                        android.widget.Toast.makeText(this, R.string.touch_editor_limit, android.widget.Toast.LENGTH_SHORT).show();
                }).show();
    }

    private void showSelectedComboEditor() {
        if (touchPad == null || touchPad.selectedLabel() == null) {
            android.widget.Toast.makeText(this, R.string.touch_editor_select_size, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] names = { "A", "B", "X", "Y", "LB", "RB", "L3", "R3",
                "D-pad Up", "D-pad Down", "D-pad Left", "D-pad Right", "START", "BACK" };
        final int[] bits = { TouchPad.A, TouchPad.B, TouchPad.X, TouchPad.Y, TouchPad.LB, TouchPad.RB,
                TouchPad.L3, TouchPad.R3, TouchPad.DUP, TouchPad.DDOWN, TouchPad.DLEFT, TouchPad.DRIGHT,
                TouchPad.START, TouchPad.BACK };
        final boolean[] checked = new boolean[bits.length];
        int existing = touchPad.selectedBit();
        for (int i = 0; i < bits.length; i++) checked[i] = (existing & bits[i]) != 0;
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.touch_macro_title)
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.touch_macro_apply, (dialog, which) -> {
                    int mask = 0;
                    for (int i = 0; i < bits.length; i++) if (checked[i]) mask |= bits[i];
                    boolean applied = false;
                    if (Integer.bitCount(mask) == 1) {
                        for (int i = 0; i < bits.length; i++) if (bits[i] == mask) {
                            applied = touchPad.setSelectedAction(names[i], mask);
                            break;
                        }
                    } else if (Integer.bitCount(mask) >= 2) {
                        applied = touchPad.setSelectedCombo(mask);
                    }
                    if (!applied) {
                        android.widget.Toast.makeText(this, R.string.touch_macro_minimum, android.widget.Toast.LENGTH_SHORT).show();
                    } else {
                        touchPad.saveLayout();
                        android.widget.Toast.makeText(this, R.string.touch_editor_saved, android.widget.Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void showCameraSettings() {
        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(18 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, 0);
        android.widget.TextView sensLabel = new android.widget.TextView(this);
        sensLabel.setText(S.f(R.string.touch_camera_sensitivity_value, touchPad.cameraSensitivity()));
        panel.addView(sensLabel);
        android.widget.SeekBar sens = new android.widget.SeekBar(this);
        sens.setMax(100);
        sens.setProgress(Math.round((touchPad.cameraSensitivity() - 0.25f) / 5.75f * 100f));
        sens.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar b, int value, boolean fromUser) {
                sensLabel.setText(S.f(R.string.touch_camera_sensitivity_value, 0.25f + value / 100f * 5.75f));
            }
            public void onStartTrackingTouch(android.widget.SeekBar b) { }
            public void onStopTrackingTouch(android.widget.SeekBar b) { }
        });
        panel.addView(sens);

        android.widget.TextView deadLabel = new android.widget.TextView(this);
        deadLabel.setText(S.f(R.string.touch_camera_deadzone_value, touchPad.cameraDeadzone()));
        panel.addView(deadLabel);
        android.widget.SeekBar dead = new android.widget.SeekBar(this);
        dead.setMax(100);
        dead.setProgress(Math.round(touchPad.cameraDeadzone() / 0.15f * 100f));
        dead.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar b, int value, boolean fromUser) {
                deadLabel.setText(S.f(R.string.touch_camera_deadzone_value, value / 100f * 0.15f));
            }
            public void onStartTrackingTouch(android.widget.SeekBar b) { }
            public void onStopTrackingTouch(android.widget.SeekBar b) { }
        });
        panel.addView(dead);

        android.widget.TextView curveLabel = new android.widget.TextView(this);
        curveLabel.setText(S.f(R.string.touch_camera_fine_value, touchPad.cameraCurve()));
        panel.addView(curveLabel);
        android.widget.SeekBar curve = new android.widget.SeekBar(this);
        curve.setMax(100);
        curve.setProgress(Math.round((touchPad.cameraCurve() - 0.45f) / 0.55f * 100f));
        curve.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar b, int value, boolean fromUser) {
                curveLabel.setText(S.f(R.string.touch_camera_fine_value, 0.45f + value / 100f * 0.55f));
            }
            public void onStartTrackingTouch(android.widget.SeekBar b) { }
            public void onStopTrackingTouch(android.widget.SeekBar b) { }
        });
        panel.addView(curve);

        android.widget.CheckBox invert = new android.widget.CheckBox(this);
        invert.setText(R.string.touch_camera_invert_y);
        invert.setChecked(touchPad.cameraInvertY());
        panel.addView(invert);
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.touch_camera_title)
                .setView(panel)
                .setPositiveButton(R.string.touch_macro_apply, (dialog, which) -> {
                    touchPad.setCameraSettings(0.25f + sens.getProgress() / 100f * 5.75f,
                            dead.getProgress() / 100f * 0.15f,
                            0.45f + curve.getProgress() / 100f * 0.55f,
                            invert.isChecked());
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void showSelectedElementSettings() {
        if (editorModeKeyboard) {
            if (keyboardPad.selectedLabel() == null) {
                android.widget.Toast.makeText(this,R.string.touch_editor_select_size,android.widget.Toast.LENGTH_SHORT).show();return;
            }
            final String[] names={"W","A","S","D","SPACE","SHIFT","CTRL","E","F","Q","R","1","2","3","LMB","RMB","MMB"};
            final int[] codes={'W','A','S','D',0x20,0x10,0x11,'E','F','Q','R','1','2','3',1,2,4};
            final boolean[] mouse=new boolean[names.length];
            for(int i=14;i<names.length;i++)mouse[i]=true;
            int currentCode=keyboardPad.selectedCode(),selected=0;
            for(int i=0;i<codes.length;i++)if(codes[i]==currentCode && mouse[i]==keyboardPad.selectedIsMouse())selected=i;
            android.widget.LinearLayout panel=new android.widget.LinearLayout(this);
            panel.setOrientation(android.widget.LinearLayout.VERTICAL);
            android.widget.Spinner action=new android.widget.Spinner(this);
            action.setAdapter(new android.widget.ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,names));
            action.setSelection(selected);panel.addView(action);
            android.widget.Spinner behavior=new android.widget.Spinner(this);
            behavior.setAdapter(new android.widget.ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
                    new String[]{S.t(R.string.touch_editor_hold),S.t(R.string.touch_editor_toggle)}));
            behavior.setSelection(keyboardPad.selectedToggle()?1:0);panel.addView(behavior);
            android.widget.TextView sizeLabel=new android.widget.TextView(this);
            sizeLabel.setText(R.string.touch_editor_size);panel.addView(sizeLabel);
            android.widget.SeekBar size=new android.widget.SeekBar(this);size.setMax(100);
            size.setProgress(Math.round((keyboardPad.selectedSize()-.025f)/.095f*100f));panel.addView(size);
            android.widget.TextView opacityLabel=new android.widget.TextView(this);
            opacityLabel.setText(R.string.touch_editor_opacity);panel.addView(opacityLabel);
            android.widget.SeekBar opacity=new android.widget.SeekBar(this);opacity.setMax(100);
            opacity.setProgress(Math.round(keyboardPad.selectedOpacity()*100f));panel.addView(opacity);
            new android.app.AlertDialog.Builder(this).setTitle(R.string.touch_editor_settings).setView(panel)
                    .setPositiveButton(R.string.touch_macro_apply,(d,w)->{
                        int i=action.getSelectedItemPosition();
                        keyboardPad.setSelectedAction(names[i],codes[i],mouse[i]);
                        keyboardPad.setSelectedToggle(behavior.getSelectedItemPosition()==1);
                        keyboardPad.setSelectedSize(.025f+size.getProgress()/.100f*.095f);
                        keyboardPad.setSelectedOpacity(Math.max(8,opacity.getProgress())/100f);
                        keyboardPad.save();
                    }).setNegativeButton(R.string.btn_cancel,null).show();
            return;
        }
        String current = touchPad.selectedLabel();
        if (current == null) {
            android.widget.Toast.makeText(this, R.string.touch_editor_select_size, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(18 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, 0);
        android.widget.Button comboButton = new android.widget.Button(this);
        comboButton.setText(R.string.touch_macro_title);
        comboButton.setOnClickListener(v -> showSelectedComboEditor());
        panel.addView(comboButton);
        android.widget.TextView comboHint = new android.widget.TextView(this);
        comboHint.setText(R.string.touch_macro_hint);
        comboHint.setTextSize(12);
        panel.addView(comboHint);
        android.widget.Spinner action = new android.widget.Spinner(this);
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_item, EDITOR_ACTION_NAMES);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        action.setAdapter(adapter);
        int selected = 0;
        for (int i = 0; i < EDITOR_ACTION_BITS.length; i++) if (EDITOR_ACTION_BITS[i] == touchPad.selectedBit()) { selected = i; break; }
        action.setSelection(selected);
        boolean comboSelected = Integer.bitCount(touchPad.selectedBit()) > 1;
        action.setEnabled(!comboSelected);
        panel.addView(action);
        android.widget.TextView behaviorLabel = new android.widget.TextView(this);
        behaviorLabel.setText(R.string.touch_editor_behavior); panel.addView(behaviorLabel);
        android.widget.Spinner behavior = new android.widget.Spinner(this);
        behavior.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[] { S.t(R.string.touch_editor_hold), S.t(R.string.touch_editor_toggle) }));
        behavior.setSelection(touchPad.selectedToggleMode() ? 1 : 0);
        behavior.setEnabled(touchPad.selectedBit() != TouchPad.STICK_L && touchPad.selectedBit() != TouchPad.STICK_R);
        panel.addView(behavior);
        android.widget.TextView sizeLabel = new android.widget.TextView(this);
        sizeLabel.setText(R.string.touch_editor_size);
        panel.addView(sizeLabel);
        android.widget.SeekBar size = new android.widget.SeekBar(this);
        size.setMax(100);
        size.setProgress(Math.max(0, Math.min(100, Math.round((touchPad.selectedSize() - 0.025f) / 0.135f * 100f))));
        panel.addView(size);
        android.widget.TextView opacityLabel = new android.widget.TextView(this);
        opacityLabel.setText(R.string.touch_editor_opacity);
        panel.addView(opacityLabel);
        android.widget.SeekBar opacity = new android.widget.SeekBar(this);
        opacity.setMax(100); opacity.setProgress(Math.round(touchPad.selectedOpacity() * 100f));
        panel.addView(opacity);
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.touch_editor_settings).setView(panel)
                .setPositiveButton(R.string.btn_back, (d, w) -> {
                    if (action.isEnabled()) {
                        int i = action.getSelectedItemPosition();
                        touchPad.setSelectedAction(EDITOR_ACTION_NAMES[i], EDITOR_ACTION_BITS[i]);
                    }
                    if (behavior.isEnabled()) touchPad.setSelectedToggleMode(behavior.getSelectedItemPosition() == 1);
                    touchPad.setSelectedSize(0.025f + size.getProgress() / 100f * 0.135f);
                    touchPad.setSelectedOpacity(Math.max(8, opacity.getProgress()) / 100f);
                    touchPad.saveLayout();
                }).setNegativeButton(R.string.btn_cancel, null).create();
        dlg.show();
    }

    private void showInGameMenu() {
        final String[] actions = { S.t(R.string.control_editor), S.t(R.string.set_control_mode), S.t(R.string.exit_game) };
        new android.app.AlertDialog.Builder(this)
                .setTitle(S.t(R.string.hud_menu))
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) {
                        showTouchEditor();
                    } else if (which == 1) {
                        setControlMode("keyboard".equals(Launcher.get(prefs,"control_mode")) ? "gamepad" : "keyboard");
                    } else if (which == 2) {
                        new android.app.AlertDialog.Builder(this)
                                .setMessage(S.t(R.string.exit_game_confirm))
                                .setNegativeButton(S.t(R.string.btn_cancel), null)
                                .setPositiveButton(S.t(R.string.exit_game), (d, w) -> {
                                    nativePause(true);
                                    finishAndRemoveTask();
                                    android.os.Process.killProcess(android.os.Process.myPid());
                                }).show();
                    }
                }).show();
    }

    private String readSmallText(File f) {
        if (!f.isFile()) return "";
        try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 4096)];
            int n = fis.read(b);
            return n > 0 ? new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) { return ""; }
    }

    private void appendDiagnosticHeader(StringBuilder sb) {
        String ver = "?", vc = "?";
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            ver = pi.versionName;
            vc = String.valueOf(pi.getLongVersionCode());
        } catch (Exception ignored) { }
        sb.append("=== Assassin's Creed Android Diagnostic Header ===\n");
        sb.append("App: v").append(ver).append(" (code ").append(vc)
          .append(nativeIsLazyJit() ? ", Lazy JIT acjit-v6" : ", AOT").append(")\n");
        sb.append("Device: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
          .append(" (Android ").append(android.os.Build.VERSION.RELEASE)
          .append(" / API ").append(android.os.Build.VERSION.SDK_INT);
        if (android.os.Build.VERSION.SDK_INT >= 31 && android.os.Build.SOC_MODEL != null && !android.os.Build.SOC_MODEL.isEmpty()) {
            sb.append(" / SoC ").append(android.os.Build.SOC_MODEL);
        }
        sb.append(")\n");
        sb.append("Settings: fps=").append(Launcher.get(prefs, "fps"))
          .append(" lang=").append(Launcher.get(prefs, "lang"))
          .append(" touch=").append(Launcher.get(prefs, "touch"))
          .append(" driver=").append(Launcher.get(prefs, "driver")).append('\n');
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, prefs);
        if (cd != null) {
            sb.append("Custom Vulkan Driver: ").append(cd.name).append(" (")
              .append(cd.dirPath).append('/').append(cd.libName).append(")\n");
        }
        String lastDiag = readSmallText(new File(userDir(), "last_diag.txt"));
        if (!lastDiag.isEmpty()) {
            sb.append(lastDiag).append('\n');
        } else {
            String gpuModel = readSmallText(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
            if (!gpuModel.isEmpty()) sb.append("GPU: ").append(gpuModel).append('\n');
        }
        sb.append("GameDir: ").append(gameDir().getAbsolutePath()).append('\n');
        sb.append("==================================================\n");
    }

    private void appendTailFiltered(StringBuilder sb, File f, long maxBytes, int maxLines, String tag) {
        if (!f.isFile()) { sb.append("(not present)\n"); return; }
        long len = f.length();
        if (len <= 0L) { sb.append("(empty)\n"); return; }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            int cap = (int) Math.min(len, maxBytes);
            if (len > cap) {
                raf.seek(len - cap);
                sb.append("[").append(tag).append("] truncated first ").append((len - cap) / 1024L).append(" KB of ").append(f.getName()).append('\n');
            }
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int start = maxLines > 0 ? Math.max(0, lines.length - maxLines) : (len > cap && lines.length > 1 ? 1 : 0);
            int skipped = 0;
            for (int i = start; i < lines.length; i++) {
                String l = lines[i];
                if (l.contains("DeleteCriticalSection") || l.contains("VirtualFree")) { skipped++; continue; }
                sb.append(l).append('\n');
            }
            if (skipped > 0) sb.append("[").append(tag).append("] filtered ").append(skipped).append(" teardown lines\n");
        } catch (Exception e) {
            sb.append("Log read error (").append(f.getName()).append("): ").append(e.getMessage()).append('\n');
        }
    }

    /** Diagnostic header (6 lines) + filtered tail of acrecomp.log (up to 256 KiB, last 250 lines). */
    String buildCopyLog(File f) {
        StringBuilder sb = new StringBuilder();
        appendDiagnosticHeader(sb);
        if (!f.isFile()) { sb.append("(no log yet)\n"); return sb.toString(); }
        appendTailFiltered(sb, f, 262144L, 250, "copy-log");
        return sb.toString();
    }

    /** Full GitHub-ready diagnostic report: header + filtered acrecomp.log + stderr + crash/stopdump files + logcat. */
    String buildExportLog() {
        StringBuilder sb = new StringBuilder(65536);
        appendDiagnosticHeader(sb);
        File user = userDir();
        sb.append("\n=== acrecomp.log ===\n");
        appendTailFiltered(sb, new File(user, "acrecomp.log"), 2L * 1024L * 1024L, 0, "export-log");

        File stderrFile = new File(user, "stderr.log");
        if (stderrFile.isFile() && stderrFile.length() > 0L) {
            sb.append("\n=== stderr.log ===\n");
            appendTailFiltered(sb, stderrFile, 512L * 1024L, 0, "export-log");
        }

        File[] extras = user.listFiles((dir, name) -> {
            String lo = name.toLowerCase(java.util.Locale.US);
            return lo.startsWith("crash") || lo.startsWith("stopdump") || lo.startsWith("port-last-trap")
                    || lo.endsWith("_d3d9.log") || lo.endsWith(".dmp.txt");
        });
        if (extras != null && extras.length > 0) {
            java.util.Arrays.sort(extras, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            int count = Math.min(extras.length, 4);
            for (int i = 0; i < count; i++) {
                if (!extras[i].isFile() || extras[i].length() <= 0L) continue;
                sb.append("\n=== ").append(extras[i].getName()).append(" ===\n");
                appendTailFiltered(sb, extras[i], 256L * 1024L, 0, "export-log");
            }
        }

        sb.append("\n=== logcat (recent process lines) ===\n");
        try {
            Process proc = new ProcessBuilder("logcat", "-d", "-t", "200", "--pid=" + android.os.Process.myPid())
                    .redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                int totalChars = 0;
                while ((line = br.readLine()) != null && totalChars < 65536) {
                    sb.append(line).append('\n');
                    totalChars += line.length() + 1;
                }
            }
            proc.destroy();
        } catch (Exception e) {
            sb.append("(logcat unavailable: ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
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
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_1: return 0x1000;
            case KeyEvent.KEYCODE_BUTTON_B:
            case KeyEvent.KEYCODE_BUTTON_2: return 0x2000;
            case KeyEvent.KEYCODE_BUTTON_X:
            case KeyEvent.KEYCODE_BUTTON_3: return 0x4000;
            case KeyEvent.KEYCODE_BUTTON_Y:
            case KeyEvent.KEYCODE_BUTTON_4: return 0x8000;
            case KeyEvent.KEYCODE_BUTTON_5: return 0x0100;
            case KeyEvent.KEYCODE_BUTTON_6: return 0x0200;
            case KeyEvent.KEYCODE_BUTTON_9: return 0x0020;
            case KeyEvent.KEYCODE_BUTTON_10: return 0x0010;
            case KeyEvent.KEYCODE_BUTTON_11: return 0x0040;
            case KeyEvent.KEYCODE_BUTTON_12: return 0x0080;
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
        String name = d.getName();
        if (name != null) {
            String low = name.toLowerCase(java.util.Locale.US);
            // Reject phantom Xiaomi/POCO/OEM sensors that advertise SOURCE_JOYSTICK with no real controls
            if (low.contains("fingerprint") || low.contains("uinput-fpc") || low.contains("fpc")
                    || low.contains("touchscreen") || low.contains("touch_dev") || low.contains("gpio-keys")
                    || low.contains("qpnp_pon") || low.contains("hall") || low.contains("headset")
                    || low.contains("sensor") || low.contains("accelerometer") || low.contains("gyro")) {
                return false;
            }
        }
        int src = d.getSources();
        boolean hasGp = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        boolean hasJoy = (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!hasGp && !hasJoy) return false;
        boolean[] keys = d.hasKeys(
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
                KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
                KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
                KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_2);
        boolean anyKey = false;
        for (boolean k : keys) if (k) { anyKey = true; break; }
        if (anyKey) return true;
        // Fallback: genuine joystick with dual-axis X/Y + Z/RZ/RX/RY ranges (no phantom 1-axis sensor)
        return hasJoy && d.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_JOYSTICK) != null
                && d.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_JOYSTICK) != null
                && (d.getMotionRange(MotionEvent.AXIS_Z, InputDevice.SOURCE_JOYSTICK) != null
                    || d.getMotionRange(MotionEvent.AXIS_RX, InputDevice.SOURCE_JOYSTICK) != null);
    }
    /** Ensure an actively used device owns XInput slot 0 (the only slot AC1 polls via DirectInput). */
    int promoteToSlot0(int device) {
        if (device == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) return slotFor(device, true);
        int cur = slotFor(device, true);
        if (cur <= 0) return cur;
        // Swap slot cur into slot 0 so active physical controller or TouchPad always drives AC1
        int prev0 = slotDevice[0];
        int[] tmp = pad[0];
        slotDevice[0] = device; pad[0] = pad[cur];
        slotDevice[cur] = prev0; pad[cur] = tmp;
        Log.i(TAG, "promoted controller to slot 0: " + (device == TOUCH_DEVICE ? "touch pad" : String.valueOf(InputDevice.getDevice(device))));
        if (started) { sendPad(0); sendPad(cur); }
        return 0;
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
    /** Slots for the controllers present at start: external USB/BT pads first, then built-in ones. */
    void assignPads() {
        java.util.List<InputDevice> devs = new java.util.ArrayList<>();
        if (gamepadInputEnabled) for (int id : InputDevice.getDeviceIds()) { InputDevice d = InputDevice.getDevice(id); if (isGamepad(d)) devs.add(d); }
        devs.sort((a, b) -> Boolean.compare(b.isExternal(), a.isExternal()));
        for (InputDevice d : devs) slotFor(d.getId(), true);
        updateTouchPad();
        for (int i = 0; i < PADS; i++) if (slotDevice[i] != NO_DEVICE) sendPad(i);
    }
    /** Shows only the selected virtual input profile; physical keyboard/mouse and pads remain supported. */
    void setControlMode(String mode) {
        String next="keyboard".equals(mode)?"keyboard":"gamepad";
        prefs.edit().putString("control_mode",next).apply();
        gamepadInputEnabled="gamepad".equals(next);
        touchOverlayOverride="gamepad".equals(next);
        touchOverlayUserState=touchOverlayOverride;
        if("keyboard".equals(next)) {
            int[] devices=slotDevice.clone();
            for(int device:devices)if(device!=NO_DEVICE)releaseSlot(device);
            touchPad.reset();touchPad.setVisibility(View.GONE);
            keyboardPad.reset();keyboardPad.setVisibility(started?View.VISIBLE:View.GONE);
        } else {
            keyboardPad.reset();keyboardPad.setVisibility(View.GONE);
            touchPad.reset();
            if(started) assignPads();
        }
        if(padToggleButton!=null) {
            padToggleButton.setText("keyboard".equals(next)?"🎮":"⌨️");
            padToggleButton.setContentDescription(S.t("keyboard".equals(next)?R.string.control_mode_gamepad:R.string.control_mode_keyboard));
        }
    }

    void updateTouchPad() {
        String controlMode=Launcher.get(prefs,"control_mode");
        if("keyboard".equals(controlMode)) {
            if(touchPad.getVisibility()==View.VISIBLE){touchPad.reset();touchPad.setVisibility(View.GONE);releaseSlot(TOUCH_DEVICE);}
            if(keyboardPad.getVisibility()!=View.VISIBLE && started)keyboardPad.setVisibility(View.VISIBLE);
            if(padToggleButton!=null){padToggleButton.setAlpha(1f);padToggleButton.setText("🎮");padToggleButton.setContentDescription(S.t(R.string.control_mode_gamepad));}
            return;
        }
        keyboardPad.setVisibility(View.GONE);
        String mode = Launcher.get(prefs, "touch");
        boolean show = started && (touchOverlayOverride ? touchOverlayUserState
                : (mode.equals("on") || (mode.equals("auto") && !anyGamepad())));
        if (show && touchPad.getVisibility() != View.VISIBLE) {
            touchPad.setVisibility(View.VISIBLE);
            int slot = promoteToSlot0(TOUCH_DEVICE);
            if (slot >= 0) sendPad(slot);
        } else if (!show && touchPad.getVisibility() == View.VISIBLE && !touchPad.isEditMode()) {
            touchPad.reset();touchPad.setVisibility(View.GONE);releaseSlot(TOUCH_DEVICE);
        }
        if (padToggleButton != null) {padToggleButton.setAlpha(1f);padToggleButton.setText("⌨️");padToggleButton.setContentDescription(S.t(R.string.control_mode_keyboard));}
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
        if (fromPad && !gamepadInputEnabled) return true;
        int slot = fromPad ? promoteToSlot0(e.getDeviceId()) : -1;
        if (slot >= 0) {
            if ("auto".equals(Launcher.get(prefs, "touch")) && touchPad.getVisibility() == View.VISIBLE && e.getDeviceId() != TOUCH_DEVICE) {
                touchPad.reset(); touchPad.setVisibility(View.GONE); releaseSlot(TOUCH_DEVICE);
            }
            int[] st = pad[slot];
            if (code == KeyEvent.KEYCODE_BUTTON_L2 || code == KeyEvent.KEYCODE_BUTTON_7) { st[2] = down ? 255 : 0; sendPad(slot); return true; }
            if (code == KeyEvent.KEYCODE_BUTTON_R2 || code == KeyEvent.KEYCODE_BUTTON_8) { st[3] = down ? 255 : 0; sendPad(slot); return true; }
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
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && e.getAction() == MotionEvent.ACTION_MOVE) {
            if (!gamepadInputEnabled) return true;
            InputDevice d = e.getDevice();
            if (d != null && !isGamepad(d)) return super.dispatchGenericMotionEvent(e);
            int slot = promoteToSlot0(e.getDeviceId());
            if (slot >= 0) {
                int[] st = pad[slot];
                st[4] = axis(e.getAxisValue(MotionEvent.AXIS_X));
                st[5] = axis(-e.getAxisValue(MotionEvent.AXIS_Y));
                // Right stick: standard Xbox/Android uses AXIS_Z/AXIS_RZ; Switch/PS/HID pads often use AXIS_RX/AXIS_RY
                float rx = e.getAxisValue(MotionEvent.AXIS_Z), ry = e.getAxisValue(MotionEvent.AXIS_RZ);
                boolean hasRxRy = d != null && d.getMotionRange(MotionEvent.AXIS_RX, InputDevice.SOURCE_JOYSTICK) != null
                        && d.getMotionRange(MotionEvent.AXIS_RY, InputDevice.SOURCE_JOYSTICK) != null;
                boolean hasZRz = d != null && d.getMotionRange(MotionEvent.AXIS_Z, InputDevice.SOURCE_JOYSTICK) != null
                        && d.getMotionRange(MotionEvent.AXIS_RZ, InputDevice.SOURCE_JOYSTICK) != null;
                if (hasRxRy && (!hasZRz || (Math.abs(rx) < 0.05f && Math.abs(ry) < 0.05f))) {
                    rx = e.getAxisValue(MotionEvent.AXIS_RX);
                    ry = e.getAxisValue(MotionEvent.AXIS_RY);
                }
                st[6] = axis(rx);
                st[7] = axis(-ry);
                float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
                float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
                st[2] = Math.round(Math.max(0f, Math.min(1f, lt)) * 255f);
                st[3] = Math.round(Math.max(0f, Math.min(1f, rt)) * 255f);
                float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X), hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
                st[1] = (hy < -0.5f ? 0x0001 : 0) | (hy > 0.5f ? 0x0002 : 0) | (hx < -0.5f ? 0x0004 : 0) | (hx > 0.5f ? 0x0008 : 0);
                sendPad(slot);
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(e);
    }
}
