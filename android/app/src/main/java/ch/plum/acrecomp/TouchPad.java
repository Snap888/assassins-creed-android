package ch.plum.acrecomp;

import android.content.Context;
import android.os.SystemClock;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * On-screen Xbox-style FPS gamepad overlay for Far Cry 2:
 *   - left: floating analog stick (move / drive), wherever the thumb drags in the lower-left area
 *   - right: dragging on free screen turns the camera (right stick, proportional to drag speed);
 *     dragging while holding FIRE or AIM also steers the camera for effortless one-thumb shooting
 *   - free-screen touch is camera-look only; it never synthesizes a mouse click
 *   - FPS controls: FIRE (RT, momentary hold), AIM (LT, momentary hold), A (Jump / Menu OK),
 *     B (Crouch), X (Reload / Use), Y (Weapon), LB (Heal), RB (Grenade), L3 (Sprint),
 *     D-pad (Menu nav / Weapons), BACK (Map), START (Pause / Back)
 */
public class TouchPad extends View {
    public interface Listener {
        void onPad(int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
        void onKey(int vk, boolean down);
        void onCameraMouse(float dx, float dy);
    }
    public interface TapListener { void onTap(float nx, float ny); }
    private TapListener tapListener;
    public void setTapListener(TapListener listener) { tapListener = listener; }

    static final int DUP = 0x0001, DDOWN = 0x0002, DLEFT = 0x0004, DRIGHT = 0x0008,
            START = 0x0010, BACK = 0x0020, L3 = 0x0040, R3 = 0x0080,
            LB = 0x0100, RB = 0x0200, A = 0x1000, B = 0x2000, X = 0x4000, Y = 0x8000;
    static final int LT = -1, RT = -2, STICK_L = -3, STICK_R = -4;
    static final int BUTTON_MASK = DUP | DDOWN | DLEFT | DRIGHT | START | BACK | L3 | R3 | LB | RB | A | B | X | Y;
    private static boolean validAction(int bit) {
        return bit == LT || bit == RT || bit == STICK_L || bit == STICK_R
                || (bit != 0 && (bit & ~BUTTON_MASK) == 0);
    }

    /** A round button: centre and radius as fractions of the view height; x from the right edge when right=true. */
    static final class Btn {
        String label; int bit; final int color; float opacity = 0.42f;
        boolean toggleMode, latched;
        boolean active(){ return toggleMode ? latched : pointer >= 0; }
        final boolean right; final float fx, fy, fr;
        float nx, ny, nr, cx, cy, r; int pointer = -1;
        Btn(String label, int bit, boolean right, float fx, float fy, float fr, int color) {
            this.label = label; this.bit = bit; this.right = right; this.fx = fx; this.fy = fy; this.fr = fr;
            this.color = color; this.nr = fr;
        }
    }

    private static final int GREEN = Color.rgb(96, 186, 70), RED = Color.rgb(220, 68, 56),
            BLUE = Color.rgb(64, 128, 222), YELLOW = Color.rgb(232, 190, 40),
            ORANGE = Color.rgb(240, 146, 36), GREY = Color.rgb(200, 204, 212);

    private final ArrayList<Btn> btns = new ArrayList<>(Arrays.asList(
            new Btn("A", A, true, 0.30f, 0.82f, 0.070f, GREEN),
            new Btn("B", B, true, 0.14f, 0.68f, 0.070f, RED),
            new Btn("X", X, true, 0.45f, 0.68f, 0.070f, BLUE),
            new Btn("Y", Y, true, 0.30f, 0.54f, 0.070f, YELLOW),
            new Btn(S.t(R.string.touch_high), RT, true, 0.14f, 0.34f, 0.088f, ORANGE),
            new Btn(S.t(R.string.touch_lock), LT, true, 0.36f, 0.30f, 0.072f, GREY),
            new Btn("RB", RB, true, 0.14f, 0.13f, 0.052f, GREY),
            new Btn("LB", LB, true, 0.36f, 0.11f, 0.052f, GREY),
            new Btn("☰", START, true, 0.62f, 0.08f, 0.046f, GREY),
            new Btn("◫", BACK, false, 0.62f, 0.08f, 0.046f, GREY),
            new Btn("L3", L3, false, 0.14f, 0.48f, 0.050f, GREY),
            new Btn("R3", R3, true, 0.62f, 0.28f, 0.050f, GREY),
            new Btn("▲", DUP, false, 0.22f, 0.12f, 0.048f, GREY),
            new Btn("▼", DDOWN, false, 0.22f, 0.32f, 0.048f, GREY),
            new Btn("◀", DLEFT, false, 0.11f, 0.22f, 0.048f, GREY),
            new Btn("▶", DRIGHT, false, 0.33f, 0.22f, 0.048f, GREY)
    ));

    private boolean editMode;
    private int selectedIndex = -1;
    private int editPointer = -1;
    private float editOffsetX, editOffsetY;
    private final SharedPreferences layoutPrefs;
    private float stickSensitivity = 1.0f, cameraSensitivity = 1.0f, stickDeadzone = 0.12f, cameraDeadzone = 0.01f, cameraCurve = 0.62f;
    private String movementMode = "stick", cameraMode = "stick";
    private boolean aimAssistInput;
    private int wasdState;
    private boolean cameraInvertY;

    void refreshLabels() {
        for (Btn b : btns) {
            if (b.bit == RT) b.label = S.t(R.string.touch_high);
            else if (b.bit == LT) b.label = S.t(R.string.touch_lock);
        }
        invalidate();
    }

    private final Listener listener;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int stickPointer = -1, camPointer = -1;
    // Pending free-screen touch that becomes either a menu tap (short lift) or stick/camera drag
    private int pendingPointer = -1;
    private float pendingX0, pendingY0;
    // Optional drag-to-aim while holding FIRE (RT) or AIM (LT)
    private int fireAimPointer = -1;
    private float fireAimX, fireAimY;
    private long fireAimLast;

    private float stickX0, stickY0, stickX, stickY, camX, camY;
    private float camDx, camDy;                 // right-stick look output
    private float trackpadPendingX, trackpadPendingY;
    private long trackpadLastNanos;
    private long camLast;
    private int lastButtons, lastLt, lastRt, lastLx, lastLy, lastRx, lastRy;

    public TouchPad(Context c, Listener l) {
        super(c);
        listener = l;
        layoutPrefs = c.getSharedPreferences("launcher", Context.MODE_PRIVATE);
        stickSensitivity = layoutPrefs.getFloat("touch_stick_sens", 1.0f);
        cameraSensitivity = layoutPrefs.getFloat("touch_camera_sens", 1.0f);
        stickDeadzone = layoutPrefs.getFloat("touch_stick_deadzone", 0.12f);
        cameraDeadzone = layoutPrefs.getFloat("touch_camera_deadzone", 0.01f);
        cameraCurve = layoutPrefs.getFloat("touch_camera_curve", 0.62f);
        movementMode = layoutPrefs.getString("touch_movement_mode", "stick");
        cameraMode = layoutPrefs.getString("touch_camera_mode", "stick");
        aimAssistInput = layoutPrefs.getBoolean("touch_aim_assist_input", "stick".equals(cameraMode));
        if (aimAssistInput) cameraMode = "stick";
        cameraInvertY = layoutPrefs.getBoolean("touch_camera_invert_y", false);
        loadLayout();
        ring.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD));
        setHapticFeedbackEnabled(true);
    }

    private float stickRadius() { return getHeight() * 0.13f; }
    private float tapSlop() { return Math.max(14f, getHeight() * 0.018f); }
    private boolean inStickZone(float x, float y) { return x < getWidth() * 0.42f && y > getHeight() * 0.42f; }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        for (Btn b : btns) {
            if (b.nx <= 0f || b.ny <= 0f) {
                b.nx = b.right ? (w - b.fx * h) / Math.max(1f, w) : (b.fx * h) / Math.max(1f, w);
                b.ny = b.fy;
                b.nr = b.fr;
            }
            b.r = b.nr * h; b.cx = b.nx * w; b.cy = b.ny * h;
        }
        ring.setStrokeWidth(Math.max(2f, h * 0.004f));
    }

    private Btn hit(float x, float y) {
        for (Btn b : btns) {
            float dx = x - b.cx, dy = y - b.cy, rr = b.r * 1.22f;
            if (dx * dx + dy * dy <= rr * rr) return b;
        }
        return null;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        int idx = e.getPointerCount() > 0 ? Math.min(e.getActionIndex(), e.getPointerCount() - 1) : 0;
        int id = e.getPointerCount() > 0 ? e.getPointerId(idx) : -1;
        if (editMode) return handleEditTouch(e, act, idx, id);
        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                float x = e.getX(idx), y = e.getY(idx);
                Btn b = hit(x, y);
                if (b != null && b.pointer < 0) {
                    if (b.toggleMode) b.latched = !b.latched;
                    b.pointer = id;
                    if (b.bit == STICK_L && stickPointer < 0) { stickPointer = id; stickX0 = stickX = b.cx; stickY0 = stickY = b.cy; }
                    if (b.bit == STICK_R && camPointer < 0) { camPointer = id; camX = x; camY = y; camDx = camDy = 0; camLast = e.getEventTime(); }
                    // Allow drag-to-aim while holding FIRE (RT) or AIM (LT) if camera isn't already held
                    if ((b.bit == RT || b.bit == LT) && camPointer < 0 && fireAimPointer < 0) {
                        fireAimPointer = id; fireAimX = x; fireAimY = y; camX = x; camY = y; fireAimLast = e.getEventTime();
                    }
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                } else if (b == null) {
                    if (pendingPointer < 0) {
                        pendingPointer = id;
                        pendingX0 = x; pendingY0 = y;
                    } else if (stickPointer < 0 && inStickZone(x, y)) {
                        stickPointer = id; stickX0 = stickX = x; stickY0 = stickY = y;
                    } else if (camPointer < 0 && !inStickZone(x, y)) {
                        camPointer = id; camX = x; camY = y; camDx = camDy = 0; camLast = e.getEventTime();
                    }
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                float slop = tapSlop();
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int pid = e.getPointerId(i);
                    float x = e.getX(i), y = e.getY(i);
                    if (pid == pendingPointer) {
                        float dx = x - pendingX0, dy = y - pendingY0;
                        if (dx * dx + dy * dy >= slop * slop) {
                            pendingPointer = -1;
                            if (inStickZone(pendingX0, pendingY0) && stickPointer < 0) {
                                stickPointer = pid; stickX0 = pendingX0; stickY0 = pendingY0; stickX = x; stickY = y;
                            } else if (camPointer < 0) {
                                camPointer = pid; camX = x; camY = y; camDx = camDy = 0; camLast = e.getEventTime();
                                if (fireAimPointer >= 0) { fireAimPointer = -1; }
                            }
                        }
                    } else if (pid == stickPointer) {
                        stickX = x; stickY = y;
                    } else if (pid == camPointer) {
                        float dt = Math.max(6f, e.getEventTime() - camLast);
                        float rawDx = x - camX, rawDy = y - camY;
                        if (aimAssistInput && cameraMode.equals("stick")) {
                            for (int h = 0; h < e.getHistorySize(); h++) addTrackpadLook(e.getHistoricalX(i, h), e.getHistoricalY(i, h));
                            addTrackpadLook(x, y);
                        } else {
                            updateCameraVelocity(rawDx, rawDy, dt);
                            if (cameraMode.equals("mouse")) listener.onCameraMouse(rawDx * cameraSensitivity, rawDy * cameraSensitivity * (cameraInvertY ? -1f : 1f));
                            camX = x; camY = y;
                        }
                        camLast = e.getEventTime();
                    } else if (pid == fireAimPointer && camPointer < 0) {
                        float dt = Math.max(6f, e.getEventTime() - fireAimLast);
                        float rawDx = x - fireAimX, rawDy = y - fireAimY;
                        if (aimAssistInput && cameraMode.equals("stick")) {
                            for (int h = 0; h < e.getHistorySize(); h++) addTrackpadLook(e.getHistoricalX(i, h), e.getHistoricalY(i, h));
                            addTrackpadLook(x, y);
                            fireAimX = x; fireAimY = y;
                        } else {
                            updateCameraVelocity(rawDx, rawDy, dt);
                            if (cameraMode.equals("mouse")) listener.onCameraMouse(rawDx * cameraSensitivity,
                                    rawDy * cameraSensitivity * (cameraInvertY ? -1f : 1f));
                            fireAimX = x; fireAimY = y;
                        }
                        fireAimLast = e.getEventTime();
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL:
                if (act == MotionEvent.ACTION_CANCEL) { reset(); break; }
                if (id == pendingPointer) {
                    if (tapListener != null && getWidth() > 0 && getHeight() > 0)
                        tapListener.onTap(pendingX0 / getWidth(), pendingY0 / getHeight());
                    pendingPointer = -1;
                }
                if (id == stickPointer) stickPointer = -1;
                if (id == camPointer) { camPointer = -1; if (!aimAssistInput) camDx = camDy = 0; }
                if (id == fireAimPointer) { fireAimPointer = -1; if (camPointer < 0 && !aimAssistInput) camDx = camDy = 0; }
                for (Btn b : btns) if (b.pointer == id) b.pointer = -1;
                break;
        }
        report();
        invalidate();
        return true;
    }

    private boolean handleEditTouch(MotionEvent e, int act, int idx, int id) {
        if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
            // One editing pointer at a time; a second finger must not replace the selected
            // control while the first finger is dragging it.
            if (editPointer >= 0) return true;
            float x = e.getX(idx), y = e.getY(idx);
            Btn b = hit(x, y);
            selectedIndex = b == null ? -1 : btns.indexOf(b);
            if (b != null) {
                editPointer = id;
                editOffsetX = x - b.cx;
                editOffsetY = y - b.cy;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            }
        } else if (act == MotionEvent.ACTION_MOVE && editPointer >= 0) {
            for (int i = 0; i < e.getPointerCount(); i++) if (e.getPointerId(i) == editPointer && selectedIndex >= 0) {
                Btn b = btns.get(selectedIndex);
                b.cx = Math.max(b.r, Math.min(getWidth() - b.r, e.getX(i) - editOffsetX));
                b.cy = Math.max(b.r, Math.min(getHeight() - b.r, e.getY(i) - editOffsetY));
                b.nx = b.cx / Math.max(1f, getWidth()); b.ny = b.cy / Math.max(1f, getHeight());
                break;
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP || act == MotionEvent.ACTION_CANCEL) {
            if (act == MotionEvent.ACTION_CANCEL || id == editPointer) editPointer = -1;
        }
        invalidate();
        return true;
    }

    void setEditMode(boolean enabled) {
        editMode = enabled;
        editPointer = -1;
        reset();
        invalidate();
    }
    boolean isEditMode() { return editMode; }
    boolean addButton(String label, int bit) {
        if (btns.size() >= 32) return false;
        int color = bit == A ? GREEN : bit == B ? RED : bit == X ? BLUE : bit == Y ? YELLOW : bit == RT ? ORANGE : GREY;
        int slot = Math.max(0, btns.size() - 15);
        float x = 0.44f + (slot % 4) * 0.095f;
        float y = 0.48f + ((slot / 4) % 3) * 0.09f;
        float radius = bit == STICK_L || bit == STICK_R ? 0.095f : 0.06f;
        Btn b = new Btn(label, bit, false, x, y, radius, color);
        b.nx = x;
        b.ny = y;
        b.nr = radius;
        b.cx = getWidth() * b.nx;
        b.cy = getHeight() * b.ny;
        b.r = getHeight() * b.nr;
        btns.add(b); selectedIndex = btns.size() - 1; invalidate(); return true;
    }
    boolean removeSelected() {
        if (selectedIndex < 0 || selectedIndex >= btns.size() || btns.size() <= 1) return false;
        Btn b = btns.remove(selectedIndex);
        b.pointer = -1;
        b.latched = false;
        selectedIndex = -1;
        report();
        invalidate();
        return true;
    }
    boolean adjustSelectedSize(float factor) {
        if (selectedIndex < 0 || selectedIndex >= btns.size()) return false;
        Btn b = btns.get(selectedIndex);
        b.nr = Math.max(0.025f, Math.min(0.16f, b.nr * factor));
        b.r = b.nr * getHeight(); invalidate(); return true;
    }
    int selectedIndex() { return selectedIndex; }
    String selectedLabel() { return selectedIndex >= 0 && selectedIndex < btns.size() ? btns.get(selectedIndex).label : null; }
    int selectedBit() { return selectedIndex >= 0 && selectedIndex < btns.size() ? btns.get(selectedIndex).bit : A; }
    boolean setSelectedCombo(int mask) {
        if (selectedIndex < 0 || selectedIndex >= btns.size() || mask == 0
                || (mask & ~BUTTON_MASK) != 0 || Integer.bitCount(mask) < 2) return false;
        Btn b = btns.get(selectedIndex);
        b.bit = mask;
        b.label = comboLabel(mask);
        // Preserve the element's hold/toggle mode when changing its action to a macro.
        // Combined button masks use the same active()/report() path as single buttons.
        report();
        invalidate();
        return true;
    }
    private static String comboLabel(int mask) {
        StringBuilder out = new StringBuilder();
        int[] bits = { A, B, X, Y, LB, RB, L3, R3, DUP, DDOWN, DLEFT, DRIGHT, START, BACK };
        String[] names = { "A", "B", "X", "Y", "LB", "RB", "L3", "R3", "↑", "↓", "←", "→", "START", "BACK" };
        for (int i = 0; i < bits.length; i++) if ((mask & bits[i]) != 0) {
            if (out.length() > 0) out.append("+");
            out.append(names[i]);
        }
        return out.toString();
    }
    float selectedSize() { return selectedIndex >= 0 && selectedIndex < btns.size() ? btns.get(selectedIndex).nr : 0.06f; }
    float selectedOpacity() { return selectedIndex >= 0 && selectedIndex < btns.size() ? btns.get(selectedIndex).opacity : 0.42f; }
    boolean setSelectedSize(float value) {
        if (selectedIndex < 0 || selectedIndex >= btns.size()) return false;
        Btn b = btns.get(selectedIndex); b.nr = Math.max(0.025f, Math.min(0.16f, value));
        b.r = b.nr * getHeight(); invalidate(); return true;
    }
    boolean setSelectedOpacity(float value) {
        if (selectedIndex < 0 || selectedIndex >= btns.size()) return false;
        btns.get(selectedIndex).opacity = Math.max(0.08f, Math.min(1f, value)); invalidate(); return true;
    }
    boolean setSelectedAction(String label, int bit) {
        if (selectedIndex < 0 || selectedIndex >= btns.size()) return false;
        Btn b = btns.get(selectedIndex);
        if (b.bit != bit) b.latched = false;
        b.label = label;
        b.bit = bit;
        if (bit == STICK_L || bit == STICK_R) b.toggleMode = false;
        report();
        invalidate();
        return true;
    }
    boolean selectedToggleMode(){ return selectedIndex >= 0 && selectedIndex < btns.size() && btns.get(selectedIndex).toggleMode; }
    boolean setSelectedToggleMode(boolean enabled) {
        if (selectedIndex < 0 || selectedIndex >= btns.size()) return false;
        Btn b = btns.get(selectedIndex);
        if (b.bit == STICK_L || b.bit == STICK_R) enabled = false;
        b.toggleMode = enabled;
        if (!enabled) b.latched = false;
        report();
        invalidate();
        return true;
    }
    void saveLayout() {
        JSONArray a = new JSONArray();
        try {
            for (Btn b : btns) {
                JSONObject o = new JSONObject();
                o.put("label", b.label); o.put("bit", b.bit); o.put("color", b.color);
                o.put("x", b.nx); o.put("y", b.ny); o.put("r", b.nr); o.put("opacity", b.opacity);
                o.put("toggle", b.toggleMode);
                a.put(o);
            }
            layoutPrefs.edit().putString("touch_layout_v1", a.toString()).apply();
        } catch (Exception ex) { android.util.Log.e("TouchPad", "save layout", ex); }
    }
    private void loadLayout() {
        String raw = layoutPrefs.getString("touch_layout_v1", null);
        if (raw == null) return;
        try {
            JSONArray a = new JSONArray(raw);
            if (a.length() == 0 || a.length() > 32) return;
            ArrayList<Btn> loaded = new ArrayList<>(a.length());
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                int bit = o.optInt("bit", A);
                if (!validAction(bit)) {
                    throw new IllegalArgumentException("Unsupported control action: " + bit);
                }
                Btn b = new Btn(o.optString("label", "BTN"), bit, false, 0.5f, 0.5f, 0.06f, o.optInt("color", GREY));
                b.nx = Math.max(0.02f, Math.min(0.98f, (float)o.optDouble("x", 0.5)));
                b.ny = Math.max(0.02f, Math.min(0.98f, (float)o.optDouble("y", 0.5)));
                b.nr = Math.max(0.025f, Math.min(0.16f, (float)o.optDouble("r", 0.06)));
                b.opacity = Math.max(0.08f, Math.min(1f, (float)o.optDouble("opacity", 0.42)));
                b.toggleMode = o.optBoolean("toggle", false) && bit != STICK_L && bit != STICK_R;
                loaded.add(b);
            }
            // Commit the restored layout only after the complete JSON document is valid.
            btns.clear();
            btns.addAll(loaded);
        } catch (Exception ex) {
            android.util.Log.e("TouchPad", "load layout; keeping defaults", ex);
        }
    }

    void setControlModes(String movement, String camera) {
        String m = "wasd".equals(movement) ? "wasd" : "stick";
        String c = "mouse".equals(camera) ? "mouse" : "stick";
        if (aimAssistInput) c = "stick";
        if (!movementMode.equals(m) || !cameraMode.equals(c)) { releaseWasd(); movementMode=m; cameraMode=c; camDx=camDy=0; report(); }
        layoutPrefs.edit().putString("touch_movement_mode",movementMode).putString("touch_camera_mode",cameraMode).apply();
    }
    void setAimAssistInput(boolean enabled) {
        aimAssistInput = enabled;
        if (enabled && !"stick".equals(cameraMode)) { cameraMode = "stick"; camDx = camDy = 0f; report(); }
        layoutPrefs.edit().putBoolean("touch_aim_assist_input", enabled).putString("touch_camera_mode", cameraMode).apply();
        invalidate();
    }
    boolean aimAssistInputEnabled(){ return aimAssistInput; }
    String movementMode(){ return movementMode; }
    String cameraMode(){ return cameraMode; }
    boolean cameraInvertY(){ return cameraInvertY; }
    void setCameraInvertY(boolean value){ cameraInvertY=value; layoutPrefs.edit().putBoolean("touch_camera_invert_y",value).apply(); }
    private void releaseWasd(){ int[] keys={87,83,65,68}; for(int i=0;i<4;i++) if((wasdState&(1<<i))!=0) listener.onKey(keys[i],false); wasdState=0; }

    void setAnalogSettings(float stickSens, float stickDz, float cameraSens, float cameraDz) {
        stickSensitivity = Math.max(0.25f, Math.min(3.0f, stickSens));
        stickDeadzone = Math.max(0f, Math.min(0.35f, stickDz));
        cameraSensitivity = Math.max(0.25f, Math.min(6.0f, cameraSens));
        cameraDeadzone = Math.max(0f, Math.min(0.20f, cameraDz));
        layoutPrefs.edit()
                .putFloat("touch_stick_sens", stickSensitivity)
                .putFloat("touch_stick_deadzone", stickDeadzone)
                .putFloat("touch_camera_sens", cameraSensitivity)
                .putFloat("touch_camera_deadzone", cameraDeadzone).apply();
        report(); invalidate();
    }
    float stickSensitivity() { return stickSensitivity; }
    float stickDeadzone() { return stickDeadzone; }
    float cameraSensitivity() { return cameraSensitivity; }
    float cameraDeadzone() { return cameraDeadzone; }
    float cameraCurve() { return cameraCurve; }
    void setCameraSettings(float sensitivity, float deadzone, float curve, boolean invertY) {
        cameraSensitivity = Math.max(0.25f, Math.min(6.0f, sensitivity));
        cameraDeadzone = Math.max(0f, Math.min(0.20f, deadzone));
        cameraCurve = Math.max(0.45f, Math.min(1.0f, curve));
        cameraInvertY = invertY;
        layoutPrefs.edit()
                .putFloat("touch_camera_sens", cameraSensitivity)
                .putFloat("touch_camera_deadzone", cameraDeadzone)
                .putFloat("touch_camera_curve", cameraCurve)
                .putBoolean("touch_camera_invert_y", cameraInvertY).apply();
        report();
        invalidate();
    }

    void reset() {
        releaseWasd();
        stickPointer = camPointer = pendingPointer = fireAimPointer = -1;
        camDx = camDy = trackpadPendingX = trackpadPendingY = 0f; trackpadLastNanos = 0;
        removeCallbacks(decay);
        for (Btn b : btns) { b.pointer = -1; b.latched = false; }
        report();
        invalidate();
    }

    // Doom Mobile's right-stick fallback: each finger delta becomes a short 50 ms stick pulse.
    // The total turn therefore follows finger travel, not Android's MotionEvent delivery rate.
    private void addTrackpadLook(float x, float y) {
        float density = getResources().getDisplayMetrics().density;
        trackpadPendingX += (x - camX) / density * cameraSensitivity / 350f;
        trackpadPendingY += (cameraInvertY ? (y - camY) : (camY - y)) / density * cameraSensitivity / 350f;
        camX = x; camY = y;
        if (trackpadLastNanos == 0) trackpadLastNanos = SystemClock.elapsedRealtimeNanos();
        float vx = trackpadPendingX / 0.05f, vy = trackpadPendingY / 0.05f;
        float magnitude = (float) Math.hypot(vx, vy);
        if (magnitude > 1f) { vx /= magnitude; vy /= magnitude; }
        camDx = vx; camDy = vy;
    }

    private void updateCameraVelocity(float dx, float dy, float dtMs) {
        float unitScale = aimAssistInput ? 1000f / Math.max(1f, getWidth()) : 1f;
        float vx = dx / Math.max(6f, dtMs) * unitScale;
        float vy = dy / Math.max(6f, dtMs) * unitScale;
        if (aimAssistInput) {
            // Do not low-pass filter trackpad input: it adds visible latency to camera starts
            // and direction changes. The gamepad axis is updated from each MotionEvent.
            camDx = vx;
            camDy = vy;
        } else {
            camDx = camDx * 0.45f + vx * 0.55f;
            camDy = camDy * 0.45f + vy * 0.55f;
        }
    }

    private float shapeCameraAxis(float value) {
        float magnitude = Math.abs(value);
        float dz = cameraDeadzone * 0.25f;
        if (magnitude <= dz) return 0f;
        float normalized = Math.min(1f, (magnitude - dz) / Math.max(0.001f, 1f - dz));
        return Math.copySign((float)Math.pow(normalized, cameraCurve), value);
    }
    private static int clamp(float v) { return Math.max(-32767, Math.min(32767, Math.round(v))); }

    private void report() {
        int buttons = 0, lt = 0, rt = 0, lx = 0, ly = 0, rx = 0, ry = 0;
        for (Btn b : btns) {
            if (!b.active()) continue;
            if (b.bit == LT) lt = 255;
            else if (b.bit == RT) rt = 255;
            else if (b.bit != STICK_L && b.bit != STICK_R) buttons |= b.bit;
        }
        if (stickPointer >= 0) {
            float r = stickRadius(), dx = (stickX - stickX0) / r, dy = (stickY - stickY0) / r;
            float len = (float) Math.hypot(dx, dy);
            if (len <= stickDeadzone) { dx = 0f; dy = 0f; }
            else {
                float magnitude = Math.min(1f, (len - stickDeadzone) / Math.max(0.001f, 1f - stickDeadzone));
                float scale = magnitude / Math.max(0.001f, len) * stickSensitivity;
                dx *= scale; dy *= scale;
            }
            lx = clamp(dx * 32767f); ly = clamp(-dy * 32767f);
        }
        if (camPointer >= 0 || fireAimPointer >= 0 || (aimAssistInput && (trackpadPendingX != 0f || trackpadPendingY != 0f))) {
            float speed = (float) Math.hypot(camDx, camDy);
            float dz = cameraDeadzone * 0.85f;
            float adjusted = speed <= dz ? 0f : speed - dz;
            float scale = speed > 0.0001f ? adjusted / speed * cameraSensitivity : 0f;
            if (aimAssistInput) {
                // Raw relative travel, played out over 50 ms as a virtual XInput right-stick pulse.
                rx = clamp(shapeCameraAxis(camDx) * 32767f);
                ry = clamp(shapeCameraAxis(camDy) * 32767f);
            } else if (cameraMode.equals("stick")) {
                rx = clamp(shapeCameraAxis(camDx * scale / 0.85f) * 32767f);
                ry = clamp(shapeCameraAxis((cameraInvertY ? camDy : -camDy) * scale / 0.85f) * 32767f);
            }
        }
        if (movementMode.equals("wasd")) {
            int next = (ly > 7000 ? 1 : 0) | (ly < -7000 ? 2 : 0) | (lx < -7000 ? 4 : 0) | (lx > 7000 ? 8 : 0);
            int[] keys = {87, 83, 65, 68};
            for (int i=0;i<4;i++) if (((wasdState ^ next) & (1<<i)) != 0) listener.onKey(keys[i], (next & (1<<i)) != 0);
            wasdState = next; lx = ly = 0;
        }
        if (buttons != lastButtons || lt != lastLt || rt != lastRt || lx != lastLx || ly != lastLy || rx != lastRx || ry != lastRy) {
            lastButtons = buttons; lastLt = lt; lastRt = rt; lastLx = lx; lastLy = ly; lastRx = rx; lastRy = ry;
            listener.onPad(buttons, lt, rt, lx, ly, rx, ry);
        }
        // a camera drag that stops moving must stop turning: decay while the finger rests
        if (cameraMode.equals("stick") && ((aimAssistInput && (trackpadPendingX != 0f || trackpadPendingY != 0f))
                || (!aimAssistInput && (camPointer >= 0 || fireAimPointer >= 0) && (camDx != 0 || camDy != 0)))) {
            removeCallbacks(decay); postDelayed(decay, 16);
        }
    }

    private final Runnable decay = () -> {
        if (aimAssistInput) {
            long now = SystemClock.elapsedRealtimeNanos();
            float dt = trackpadLastNanos == 0 ? 0f : Math.min(0.1f, (now - trackpadLastNanos) * 1.0e-9f);
            trackpadLastNanos = now;
            float oldX = trackpadPendingX, oldY = trackpadPendingY;
            trackpadPendingX -= camDx * dt; trackpadPendingY -= camDy * dt;
            if (trackpadPendingX * oldX <= 0f) trackpadPendingX = 0f;
            if (trackpadPendingY * oldY <= 0f) trackpadPendingY = 0f;
            float vx = trackpadPendingX / 0.05f, vy = trackpadPendingY / 0.05f;
            float magnitude = (float) Math.hypot(vx, vy);
            if (magnitude > 1f) { vx /= magnitude; vy /= magnitude; }
            camDx = vx; camDy = vy;
            if (Math.abs(trackpadPendingX) < 1.0e-5f && Math.abs(trackpadPendingY) < 1.0e-5f) {
                trackpadPendingX = trackpadPendingY = camDx = camDy = 0f; trackpadLastNanos = 0;
            }
        } else {
            if (camPointer < 0 && fireAimPointer < 0) return;
            camDx *= 0.55f; camDy *= 0.55f;
            if (Math.abs(camDx) < 0.02f && Math.abs(camDy) < 0.02f) camDx = camDy = 0;
        }
        report();
    };

    @Override protected void onDraw(Canvas c) {
        float h = getHeight();
        for (int i = 0; i < btns.size(); i++) {
            Btn b = btns.get(i);
            boolean on = b.active();
            fill.setColor(Color.argb(Math.round((on ? 0.88f : 0.58f) * b.opacity * 255f), Color.red(b.color), Color.green(b.color), Color.blue(b.color)));
            c.drawCircle(b.cx, b.cy, b.r, fill);
            ring.setColor(Color.argb(Math.round((on ? 0.98f : 0.78f) * b.opacity * 255f), Color.red(b.color), Color.green(b.color), Color.blue(b.color)));
            c.drawCircle(b.cx, b.cy, b.r, ring);
            if (editMode && i == selectedIndex) {
                ring.setColor(Color.WHITE); ring.setStrokeWidth(Math.max(3f, h * 0.006f));
                c.drawCircle(b.cx, b.cy, b.r * 1.18f, ring);
                ring.setStrokeWidth(Math.max(2f, h * 0.004f));
            }
            text.setColor(Color.argb(Math.round((on ? 1f : 0.95f) * Math.max(0.55f, b.opacity) * 255f), 255, 255, 255));
            text.setTextSize(h * (b.label.length() > 2 ? 0.024f : 0.038f));
            c.drawText(b.label, b.cx, b.cy + text.getTextSize() * 0.36f, text);
        }
        if (!editMode && stickPointer >= 0) {
            float r = stickRadius();
            fill.setColor(Color.argb(40, 255, 255, 255)); c.drawCircle(stickX0, stickY0, r, fill);
            ring.setColor(Color.argb(140, 255, 255, 255)); c.drawCircle(stickX0, stickY0, r, ring);
            float dx = stickX - stickX0, dy = stickY - stickY0, len = (float) Math.hypot(dx, dy);
            if (len > r) { dx = dx / len * r; dy = dy / len * r; }
            fill.setColor(Color.argb(150, 255, 255, 255)); c.drawCircle(stickX0 + dx, stickY0 + dy, r * 0.42f, fill);
        } else if (!editMode) {
            // faint anchor circle showing where the left stick lives
            float r = stickRadius() * 0.85f, cx = h * 0.25f, cy = h * 0.78f;
            ring.setColor(Color.argb(55, 255, 255, 255)); c.drawCircle(cx, cy, r, ring);
            fill.setColor(Color.argb(45, 255, 255, 255)); c.drawCircle(cx, cy, r * 0.35f, fill);
        }
    }
}
