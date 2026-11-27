package dev.ccnc.climate;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Seat heat/vent and steering-wheel heat. Reads and seat writes go through the framework's own
 * com.hkmc.usm.USMManager, by method name (reflection): its Binder proxy carries this build's transaction
 * numbers. Hard-coded IUSMService numbers were off by one or two on CEEV.CAN 260903 (seen on an Ioniq 6:
 * the driver seat write landed on setSWRC_SteeringwheelWarmerSet, the wheel press on
 * setAssistance_BlindSpotSafetyWarningSound). A method this build doesn't have reads -1 and writes nothing.
 *
 * <p>Seat state values (SEAT_STATES): 2 off, 3/4/5 vent low/mid/high, 6/7/8 heat low/mid/high; the setters
 * take that value (the same steps HMG-API's seat_heat sends). The steering wheel goes through
 * VRManager.set_StrgWhlHeated_Cmd_AVN(1 on / 0 off), the voice-command path (HMG-API's wheel_heat, tested on
 * a car), not the USM warmer "press". Log tag: ccncUsm.
 */
final class Usm {
    static final String TAG = "ccncUsm";
    private static final String IFACE = "com.hkmc.usm.IUSMService";
    private static final String LIFACE = "com.hkmc.usm.IUSMListener";

    /** IUSMService.addListener and the IUSMListener callbacks: the same on 250818 and 260903 (Stub constants). */
    static final int T_ADD_LISTENER = 0x1;
    static final int L_REAR = 0x18, L_SWRC = 0x20, L_FRONT = 0x21;

    interface Events { void onSeatEvent(String what); }

    private final Context ctx;
    private IBinder svc;
    private Object mgr, vr;
    Events events;
    long lastWrite;

    // raw readings, -1 = not read
    int drvOpt = -1, astOpt = -1, rlOpt = -1, rrOpt = -1, drv = -1, ast = -1, rl = -1, rr = -1,
            swOpt = -1, swInf = -1, swStep1 = -1, swStep2 = -1;

    Usm(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    private final Binder listener = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                if (code == L_FRONT || code == L_REAR || code == L_SWRC) {
                    data.enforceInterface(LIFACE);
                    int a = data.readInt(), b = data.readInt(), c = data.readInt(), d = data.readInt();
                    String n = code == L_FRONT ? "front" : code == L_REAR ? "rear" : "swrc";
                    Log.i(TAG, "event " + n + " [" + a + "," + b + "," + c + "," + d + "]");
                    boolean own = System.currentTimeMillis() - lastWrite < 2500;
                    if (!own && events != null) events.onSeatEvent(n);
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "listener", t);
            }
            return true;
        }
    };

    /** The raw IUSMService binder, only for addListener (the listener half stays raw: its codes match). */
    boolean connect() {
        if (svc != null) return true;
        try {
            String name = "com.hkmc.micom.usm";
            try {
                Object v = Class.forName("com.hkmc.Service").getField("USM_SERVICE").get(null);
                if (v instanceof String) name = (String) v;
            } catch (Throwable ignored) { }
            Method get = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
            svc = (IBinder) get.invoke(null, name);
            Log.i(TAG, "service " + name + " = " + (svc != null));
        } catch (Throwable t) {
            Log.w(TAG, "connect", t);
        }
        return svc != null;
    }

    boolean addListener() {
        if (!connect()) return false;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(IFACE);
            d.writeStrongBinder(listener);
            svc.transact(T_ADD_LISTENER, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "addListener", t);
            return false;
        } finally { d.recycle(); r.recycle(); }
    }

    private Object usm() {
        if (mgr == null) {
            try {
                mgr = Class.forName("com.hkmc.usm.USMManager").getConstructor(Context.class).newInstance(ctx);
            } catch (Throwable t) {
                Log.w(TAG, "USMManager unavailable", t);
            }
        }
        return mgr;
    }

    private Object vr() {
        if (vr == null) {
            try {
                vr = Class.forName("com.hkmc.vr.VRManager").getConstructor(Context.class).newInstance(ctx);
            } catch (Throwable t) {
                Log.w(TAG, "VRManager unavailable", t);
            }
        }
        return vr;
    }

    /** USMManager.<getter>() by name; -1 when the manager or the method isn't there or the call fails. */
    private int get(String getter) {
        Object m = usm();
        if (m == null) return -1;
        try {
            return ((Number) m.getClass().getMethod(getter).invoke(m)).intValue();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** <manager>.<setter>(int) by name. False (nothing sent) when it isn't there. */
    private boolean set(Object m, String setter, int v) {
        if (m == null) return false;
        Method s;
        try {
            s = m.getClass().getMethod(setter, int.class);
        } catch (Throwable t) {
            Log.w(TAG, "no " + setter + " on this build: nothing sent");
            return false;
        }
        try {
            lastWrite = System.currentTimeMillis();
            s.invoke(m, v);
            Log.i(TAG, "SENT " + m.getClass().getSimpleName() + "." + setter + "(" + v + ")");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, setter + " refused", t);
            return false;
        }
    }

    /** True when this build has the setter, so the screen can offer the control. */
    boolean has(String setter) {
        Object m = setter.endsWith("_Cmd_AVN") ? vr() : usm();
        if (m == null) return false;
        try { m.getClass().getMethod(setter, int.class); return true; } catch (Throwable t) { return false; }
    }

    /** Re-read everything; logs changes (grep ccncUsm). */
    void read() {
        int[] n = {get("getFrontSeatHeat_DrvOption"), get("getFrontSeatHeat_AstOption"),
                get("getRearSeatHeat_LeftOption"), get("getRearSeatHeat_RightOption"),
                get("getFrontSeatHeat_DrvState"), get("getFrontSeatHeat_AstState"),
                get("getRearSeatHeat_LeftState"), get("getRearSeatHeat_RightState"),
                get("getSWRC_SteeringwheelHeatingOpt"), get("getSWRC_SteeringwheelHeatingSWInf"),
                get("getSWRC_SteeringwheelHeatIndStep1"), get("getSWRC_SteeringwheelHeatIndStep2")};
        int[] o = {drvOpt, astOpt, rlOpt, rrOpt, drv, ast, rl, rr, swOpt, swInf, swStep1, swStep2};
        boolean ch = false;
        for (int i = 0; i < n.length; i++) if (n[i] != o[i]) ch = true;
        drvOpt = n[0]; astOpt = n[1]; rlOpt = n[2]; rrOpt = n[3]; drv = n[4]; ast = n[5]; rl = n[6]; rr = n[7];
        swOpt = n[8]; swInf = n[9]; swStep1 = n[10]; swStep2 = n[11];
        if (ch) Log.i(TAG, "STATE drvOpt=" + drvOpt + " astOpt=" + astOpt + " rlOpt=" + rlOpt + " rrOpt=" + rrOpt
                + " drv=" + drv + " ast=" + ast + " rl=" + rl + " rr=" + rr + " swOpt=" + swOpt + " swInf=" + swInf
                + " swStep1=" + swStep1 + " swStep2=" + swStep2);
    }

    boolean setDriver(int state) { return set(usm(), "setFrontSeatHeatDrvStep", state); }
    boolean setPassenger(int state) { return set(usm(), "setFrontSeatHeatAstStep", state); }
    boolean setRearLeft(int state) { return set(usm(), "setRearSeatHeatLeftStep", state); }
    boolean setRearRight(int state) { return set(usm(), "setRearSeatHeatRightStep", state); }

    /** Steering-wheel heat on or off, as the voice command does. */
    boolean setWheel(boolean on) { return set(vr(), "set_StrgWhlHeated_Cmd_AVN", on ? 1 : 0); }

    /** Wheel heat is available when HeatingOpt == 1 and SWInf == 1; on when IndStep2 == 1 (stock mV / mU). */
    boolean wheelAvailable() { return swOpt == 1 && swInf == 1; }
    boolean wheelOn() { return swStep2 == 1; }

    /** SEAT_STATES value to (heat level, vent level): 6..8 heat 1..3, 3..5 vent 1..3. */
    static int heatLevel(int st) { return st >= 6 && st <= 8 ? st - 5 : 0; }
    static int ventLevel(int st) { return st >= 3 && st <= 5 ? st - 2 : 0; }
    static int stateOf(boolean heat, int level) { return level <= 0 ? 2 : (heat ? 5 + level : 2 + level); }

    /** Stock cycle (SeatHeatVentPopup arrays): heat 8,7,6,2 and vent 5,4,3,2 (3 steps), 8,6,2 / 5,3,2 with 2 steps; off or other mode starts at the first. */
    static int nextState(int cur, boolean heat) { return nextState(cur, heat, 3); }

    static int nextState(int cur, boolean heat, int steps) {
        int[] arr = steps == 2 ? (heat ? new int[]{8, 6, 2} : new int[]{5, 3, 2})
                : (heat ? new int[]{8, 7, 6, 2} : new int[]{5, 4, 3, 2});
        for (int i = 0; i < arr.length; i++) if (arr[i] == cur) return arr[(i + 1) % arr.length];
        return arr[0];
    }
}
