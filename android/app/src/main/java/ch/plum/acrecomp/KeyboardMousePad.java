package ch.plum.acrecomp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Independent touch layout that emits Windows keyboard and mouse events. */
final class KeyboardMousePad extends View {
    interface Listener {
        void onKey(int virtualKey, boolean down);
        void onMouseButtons(int buttons);
        void onMouseMove(float dx, float dy);
        void onMouseAbsolute(float nx, float ny, int buttons, int wheel);
    }

    static final int MOUSE_LEFT = 1, MOUSE_RIGHT = 2, MOUSE_MIDDLE = 4;
    static final class Control {
        String label;
        int code;
        boolean mouse, toggle, latched;
        float nx, ny, nr, x, y, r, opacity = 0.48f;
        int pointer = -1;
        Control(String label, int code, boolean mouse, float x, float y, float r) {
            this.label=label; this.code=code; this.mouse=mouse;
            nx=x; ny=y; nr=r;
        }
        boolean active() { return toggle ? latched : pointer >= 0; }
    }

    private final Listener listener;
    private final SharedPreferences prefs;
    private final ArrayList<Control> controls = new ArrayList<>();
    private final Set<Integer> pressedKeys = new HashSet<>();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean editMode;
    private int selected=-1, editPointer=-1, lookPointer=-1, mouseButtons;
    private float editDx, editDy, lookX, lookY;
    private long lastMove;

    KeyboardMousePad(Context context, Listener listener) {
        super(context);
        this.listener=listener;
        prefs=context.getSharedPreferences("launcher",Context.MODE_PRIVATE);
        load();
        if(controls.isEmpty()) {
            addDefault("W", 'W', false, .13f,.57f);
            addDefault("A", 'A', false, .07f,.70f);
            addDefault("S", 'S', false, .13f,.70f);
            addDefault("D", 'D', false, .19f,.70f);
            addDefault("SPACE", 0x20, false, .14f,.86f);
            addDefault("SHIFT", 0x10, false, .28f,.86f);
            addDefault("CTRL", 0x11, false, .28f,.70f);
            addDefault("E", 'E', false, .82f,.68f);
            addDefault("F", 'F', false, .91f,.82f);
            addDefault("LMB", MOUSE_LEFT, true, .76f,.86f);
            addDefault("RMB", MOUSE_RIGHT, true, .91f,.55f);
            save();
        }
        ring.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT,Typeface.BOLD));
        setHapticFeedbackEnabled(true);
    }

    private void addDefault(String label,int code,boolean mouse,float x,float y) {
        controls.add(new Control(label,code,mouse,x,y,.052f));
    }

    @Override protected void onSizeChanged(int w,int h,int ow,int oh) {
        for(Control c:controls) { c.x=c.nx*w; c.y=c.ny*h; c.r=c.nr*h; }
        ring.setStrokeWidth(Math.max(2f,h*.004f));
    }

    private Control hit(float x,float y) {
        for(int i=controls.size()-1;i>=0;i--) {
            Control c=controls.get(i);
            float dx=x-c.x,dy=y-c.y,rr=c.r*1.2f;
            if(dx*dx+dy*dy<=rr*rr)return c;
        }
        return null;
    }

    int mouseButtons(){return mouseButtons;}

    @Override public boolean onTouchEvent(MotionEvent e) {
        int act=e.getActionMasked(), idx=Math.max(0,Math.min(e.getActionIndex(),e.getPointerCount()-1));
        int id=e.getPointerId(idx);
        if(editMode)return editTouch(e,act,idx,id);
        if((e.getSource() & android.view.InputDevice.SOURCE_MOUSE)==android.view.InputDevice.SOURCE_MOUSE) {
            float nx=e.getX()/Math.max(1f,getWidth()),ny=e.getY()/Math.max(1f,getHeight());
            int bs=e.getButtonState();
            int buttons=((bs & MotionEvent.BUTTON_PRIMARY)!=0?MOUSE_LEFT:0)
                    |((bs & MotionEvent.BUTTON_SECONDARY)!=0?MOUSE_RIGHT:0)
                    |((bs & MotionEvent.BUTTON_TERTIARY)!=0?MOUSE_MIDDLE:0);
            listener.onMouseAbsolute(nx,ny,buttons,0);
            return true;
        }
        if(act==MotionEvent.ACTION_DOWN || act==MotionEvent.ACTION_POINTER_DOWN) {
            float x=e.getX(idx),y=e.getY(idx);
            Control c=hit(x,y);
            if(c!=null && c.pointer<0) {
                if(c.toggle)c.latched=!c.latched;
                c.pointer=id; performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                updateOutputs();
            } else if(c==null && x>getWidth()*.48f && lookPointer<0) {
                lookPointer=id; lookX=x; lookY=y; lastMove=SystemClock.uptimeMillis();
            }
            invalidate(); return true;
        }
        if(act==MotionEvent.ACTION_MOVE) {
            for(int i=0;i<e.getPointerCount();i++) {
                int pid=e.getPointerId(i);
                if(pid==lookPointer) {
                    float x=e.getX(i),y=e.getY(i);
                    float dx=x-lookX,dy=y-lookY;
                    if(dx!=0f||dy!=0f) listener.onMouseMove(dx,dy);
                    lookX=x;lookY=y;lastMove=SystemClock.uptimeMillis();
                }
            }
            return true;
        }
        if(act==MotionEvent.ACTION_UP || act==MotionEvent.ACTION_POINTER_UP || act==MotionEvent.ACTION_CANCEL) {
            if(act==MotionEvent.ACTION_CANCEL) { reset(); return true; }
            if(id==lookPointer)lookPointer=-1;
            for(Control c:controls)if(c.pointer==id)c.pointer=-1;
            updateOutputs();invalidate();return true;
        }
        return true;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if((e.getSource() & android.view.InputDevice.SOURCE_MOUSE)!=android.view.InputDevice.SOURCE_MOUSE)return super.onGenericMotionEvent(e);
        float nx=e.getX()/Math.max(1f,getWidth()),ny=e.getY()/Math.max(1f,getHeight());
        if(e.getActionMasked()==MotionEvent.ACTION_HOVER_MOVE || e.getActionMasked()==MotionEvent.ACTION_HOVER_ENTER) {
            listener.onMouseAbsolute(nx,ny,0,0);return true;
        }
        if(e.getActionMasked()==MotionEvent.ACTION_SCROLL) {
            listener.onMouseAbsolute(nx,ny,0,Math.round(e.getAxisValue(MotionEvent.AXIS_VSCROLL)));return true;
        }
        return super.onGenericMotionEvent(e);
    }

    private boolean editTouch(MotionEvent e,int act,int idx,int id) {
        if(act==MotionEvent.ACTION_DOWN || act==MotionEvent.ACTION_POINTER_DOWN) {
            if(editPointer>=0)return true;
            float x=e.getX(idx),y=e.getY(idx);
            Control c=hit(x,y); selected=c==null?-1:controls.indexOf(c);
            if(c!=null) { editPointer=id;editDx=x-c.x;editDy=y-c.y;performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); }
        } else if(act==MotionEvent.ACTION_MOVE && editPointer>=0) {
            for(int i=0;i<e.getPointerCount();i++)if(e.getPointerId(i)==editPointer && selected>=0) {
                Control c=controls.get(selected);
                c.x=Math.max(c.r,Math.min(getWidth()-c.r,e.getX(i)-editDx));
                c.y=Math.max(c.r,Math.min(getHeight()-c.r,e.getY(i)-editDy));
                c.nx=c.x/Math.max(1f,getWidth());c.ny=c.y/Math.max(1f,getHeight());
            }
        } else if(act==MotionEvent.ACTION_UP || act==MotionEvent.ACTION_POINTER_UP || act==MotionEvent.ACTION_CANCEL) {
            if(act==MotionEvent.ACTION_CANCEL || id==editPointer)editPointer=-1;
        }
        invalidate();return true;
    }

    private void updateOutputs() {
        Set<Integer> nextKeys=new HashSet<>(); int nextMouse=0;
        for(Control c:controls)if(c.active()) {
            if(c.mouse)nextMouse|=c.code;
            else nextKeys.add(c.code);
        }
        for(int key:pressedKeys)if(!nextKeys.contains(key))listener.onKey(key,false);
        for(int key:nextKeys)if(!pressedKeys.contains(key))listener.onKey(key,true);
        pressedKeys.clear();pressedKeys.addAll(nextKeys);
        if(nextMouse!=mouseButtons){mouseButtons=nextMouse;listener.onMouseButtons(mouseButtons);}
    }

    void reset() {
        for(Control c:controls){c.pointer=-1;c.latched=false;}
        lookPointer=editPointer=-1;
        updateOutputs();invalidate();
    }
    void setEditMode(boolean enabled){editMode=enabled;editPointer=-1;reset();invalidate();}
    boolean isEditMode(){return editMode;}
    int selectedIndex(){return selected;}
    String selectedLabel(){return selected>=0&&selected<controls.size()?controls.get(selected).label:null;}
    boolean addKey(String label,int vk){return addControl(label,vk,false);}
    boolean addMouse(String label,int button){return addControl(label,button,true);}
    private boolean addControl(String label,int code,boolean mouse) {
        if(controls.size()>=32)return false;
        float x=mouse?.78f:.18f,y=.48f+(controls.size()%5)*.075f;
        Control c=new Control(label,code,mouse,x,y,.052f);
        c.x=x*getWidth();c.y=y*getHeight();c.r=.052f*getHeight();
        controls.add(c);selected=controls.size()-1;invalidate();return true;
    }
    int selectedCode(){return selected>=0&&selected<controls.size()?controls.get(selected).code:0;}
    boolean selectedIsMouse(){return selected>=0&&selected<controls.size()&&controls.get(selected).mouse;}
    boolean selectedToggle(){return selected>=0&&selected<controls.size()&&controls.get(selected).toggle;}
    float selectedSize(){return selected>=0&&selected<controls.size()?controls.get(selected).nr:.052f;}
    float selectedOpacity(){return selected>=0&&selected<controls.size()?controls.get(selected).opacity:.48f;}
    boolean setSelectedSize(float value){
        if(selected<0||selected>=controls.size())return false;
        Control c=controls.get(selected);c.nr=Math.max(.025f,Math.min(.12f,value));c.r=c.nr*getHeight();invalidate();return true;
    }
    boolean setSelectedOpacity(float value){
        if(selected<0||selected>=controls.size())return false;
        controls.get(selected).opacity=Math.max(.08f,Math.min(1f,value));invalidate();return true;
    }
    boolean setSelectedToggle(boolean enabled){
        if(selected<0||selected>=controls.size())return false;
        Control c=controls.get(selected);c.toggle=enabled;if(!enabled)c.latched=false;updateOutputs();invalidate();return true;
    }
    boolean setSelectedAction(String label,int code,boolean mouse){
        if(selected<0||selected>=controls.size()||code<=0)return false;
        Control c=controls.get(selected);c.label=label;c.code=code;c.mouse=mouse;c.latched=false;updateOutputs();invalidate();return true;
    }
    boolean removeSelected(){
        if(selected<0||selected>=controls.size()||controls.size()<=1)return false;
        Control c=controls.remove(selected);c.pointer=-1;selected=-1;updateOutputs();invalidate();return true;
    }
    void save(){
        JSONArray a=new JSONArray();
        try{
            for(Control c:controls){JSONObject o=new JSONObject();o.put("label",c.label);o.put("code",c.code);o.put("mouse",c.mouse);o.put("x",c.nx);o.put("y",c.ny);o.put("r",c.nr);o.put("toggle",c.toggle);o.put("opacity",c.opacity);a.put(o);}
            prefs.edit().putString("keyboard_mouse_layout_v1",a.toString()).apply();
        }catch(Exception ex){android.util.Log.e("KeyboardMousePad","save",ex);}
    }
    private void load(){
        String raw=prefs.getString("keyboard_mouse_layout_v1",null);if(raw==null)return;
        try{
            JSONArray a=new JSONArray(raw);if(a.length()>32)return;
            for(int i=0;i<a.length();i++){
                JSONObject o=a.getJSONObject(i);Control c=new Control(o.optString("label","KEY"),o.optInt("code",0),o.optBoolean("mouse",false),
                    (float)o.optDouble("x",.5),(float)o.optDouble("y",.5),(float)o.optDouble("r",.052));
                if(c.code<=0)continue;
                c.nx=Math.max(.02f,Math.min(.98f,c.nx));c.ny=Math.max(.02f,Math.min(.98f,c.ny));
                c.nr=Math.max(.025f,Math.min(.12f,c.nr));c.toggle=o.optBoolean("toggle",false);
                c.opacity=Math.max(.08f,Math.min(1f,(float)o.optDouble("opacity",.48)));
                controls.add(c);
            }
        }catch(Exception ex){android.util.Log.e("KeyboardMousePad","load",ex);controls.clear();}
    }

    @Override protected void onDraw(Canvas canvas) {
        float h=getHeight();
        fill.setColor(Color.argb(35,255,255,255));canvas.drawCircle(getWidth()*.76f,h*.28f,h*.17f,fill);
        ring.setColor(Color.argb(90,255,255,255));canvas.drawCircle(getWidth()*.76f,h*.28f,h*.17f,ring);
        text.setColor(Color.argb(150,255,255,255));text.setTextSize(h*.025f);canvas.drawText(S.t(R.string.keyboard_look_label),getWidth()*.76f,h*.28f+h*.20f,text);
        for(int i=0;i<controls.size();i++){
            Control c=controls.get(i);boolean on=c.active();
            fill.setColor(Color.argb(Math.round((on?.88f:.58f)*c.opacity*255),70,135,190));canvas.drawCircle(c.x,c.y,c.r,fill);
            ring.setColor(Color.argb(220,180,220,255));canvas.drawCircle(c.x,c.y,c.r,ring);
            if(editMode&&i==selected){ring.setColor(Color.WHITE);ring.setStrokeWidth(Math.max(3f,h*.006f));canvas.drawCircle(c.x,c.y,c.r*1.18f,ring);ring.setStrokeWidth(Math.max(2f,h*.004f));}
            text.setColor(Color.WHITE);text.setTextSize(h*(c.label.length()>4?.022f:.034f));canvas.drawText(c.label,c.x,c.y+text.getTextSize()*.36f,text);
        }
    }
}
