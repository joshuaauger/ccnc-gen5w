package dev.ccnc.media;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;

/**
 * Transport for the sources whose stock remote-media service a normal app may bind, the way the stock home
 * (Launcher_WP3) controls them: com.hkmc.remote.media.IRemote*Service from framework automotive.odex, bound by
 * intent action. Exported and without a permission on 260903 (CEEV.CAN): CarPlay (DiPO DipoService), Android Auto
 * (GPM GalReceiverService), USB music (MusicService). Bluetooth audio's MusicService is not exported (only the
 * system-uid home may bind it) and radio is not wired here: those return false and the caller falls back.
 *
 * <p>Transaction codes are the Stubs' TRANSACTION_* constants, the same for all three interfaces:
 * play 2, pause 3, next 5, prev 6. Binds without BIND_AUTO_CREATE, so it never starts a source's service: a
 * source that isn't running doesn't connect, and the command falls back after {@link #WAIT_MS}.
 */
final class RemoteMedia {
    static final String TAG = "ccncMedia";
    static final int PLAY = 2, PAUSE = 3, NEXT = 5, PREV = 6;
    private static final long WAIT_MS = 800;

    /** ccNC source name -> {intent action, package, AIDL descriptor}. */
    private static final Map<String, String[]> ROUTES = new HashMap<String, String[]>();
    static {
        ROUTES.put("Apple CarPlay", new String[]{"android.intent.action.REMOTE_CARPLAY_SERVICE",
                "com.daudio.app.dipo", "com.hkmc.remote.media.IRemoteCarPlayService"});
        ROUTES.put("Android Auto", new String[]{"android.intent.action.REMOTE_ANDROID_AUTO_SERVICE",
                "com.google.android.projection.sink", "com.hkmc.remote.media.IRemoteAndroidAutoService"});
        ROUTES.put("USB Music", new String[]{"android.intent.action.REMOTE_MUSIC_SERVICE",
                "com.daudio.av.app.usbmusic", "com.hkmc.remote.media.IRemoteMusicService"});
        ROUTES.put("Sounds of Nature", new String[]{"android.intent.action.REMOTE_NATURE_SOUND_SERVICE",
                "com.hkmc.av.app.naturesound", "com.hkmc.remote.media.IRemoteNatureSoundService"});
    }

    interface Fallback { void run(); }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Conn> conns = new HashMap<String, Conn>();

    RemoteMedia(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    static boolean handles(String source) { return source != null && ROUTES.containsKey(source); }

    private final class Conn implements ServiceConnection {
        final String[] route;
        IBinder binder;
        boolean bound;
        int pending = -1;
        Fallback pendingFallback;

        Conn(String[] route) { this.route = route; }

        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            binder = b;
            Log.i(TAG, "remote " + route[2] + " connected (" + n.flattenToShortString() + ")");
            if (pending >= 0) {
                int c = pending; Fallback f = pendingFallback;
                pending = -1; pendingFallback = null;
                main.removeCallbacks(timeout);
                if (!send(c) && f != null) f.run();
            }
        }

        @Override public void onServiceDisconnected(ComponentName n) { binder = null; }

        final Runnable timeout = new Runnable() { @Override public void run() {
            if (pending < 0) return;
            Log.i(TAG, "remote " + route[2] + " not running; media key instead");
            Fallback f = pendingFallback;
            pending = -1; pendingFallback = null;
            if (f != null) f.run();
        } };

        boolean send(int code) {
            IBinder b = binder;
            if (b == null) return false;
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(route[2]);
                b.transact(code, d, r, 0);
                r.readException();
                Log.i(TAG, "SENT " + route[2] + " code " + code);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "remote " + route[2] + " refused code " + code, t);
                return false;
            } finally { d.recycle(); r.recycle(); }
        }
    }

    /** Sends {@code code} to the source's stock service; {@code fallback} runs if it can't. False: no route at all. */
    boolean command(String source, int code, Fallback fallback) {
        String[] route = ROUTES.get(source);
        if (route == null) return false;
        Conn c = conns.get(source);
        if (c == null) { c = new Conn(route); conns.put(source, c); }
        if (c.binder != null) {
            if (!c.send(code) && fallback != null) fallback.run();
            return true;
        }
        if (!c.bound) {
            try {
                c.bound = ctx.bindService(new Intent(route[0]).setPackage(route[1]), c, 0);
            } catch (Throwable t) {
                Log.w(TAG, "bind " + route[0], t);
            }
            if (!c.bound) { Log.i(TAG, "bind " + route[0] + " refused"); conns.remove(source); return false; }
        }
        c.pending = code; c.pendingFallback = fallback;
        main.removeCallbacks(c.timeout);
        main.postDelayed(c.timeout, WAIT_MS);
        return true;
    }

    void release() {
        for (Conn c : conns.values()) {
            main.removeCallbacks(c.timeout);
            if (c.bound) try { ctx.unbindService(c); } catch (Throwable ignored) { }
        }
        conns.clear();
    }
}
