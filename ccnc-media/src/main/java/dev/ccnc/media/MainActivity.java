package dev.ccnc.media;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import dev.ccnc.common.Bg;
import dev.ccnc.common.Fonts;

/**
 * ccNC Media: media home (now-playing card + one thumbnail per source) and the now-playing
 * screen. Layout numbers come from the recovered mediahome QML (tiles 272x272, spacing 40,
 * title 30 SemiBold, sub text 28 at #80dfedfe, card title 50 / sub 32, art 472).
 */
public final class MainActivity extends Activity implements Media.Source.Listener {

    /**
     * A media source: its name (as the car's now-playing feed names it), the car's mode numbers for it
     * (com.hkmc.mode.ModeConstants$ModeType, framework automotive 260903), the screens to open (first one that
     * exists and may be started; none = switch the car to it and show ccNC Media's own player), its icon, and
     * whether it's a phone projection (its own screen comes up when the car switches to it).
     */
    private static final class Src {
        final String name, icon;
        final int[] modes;
        final String[] screens;
        final boolean projection;
        Src(String name, int[] modes, String icon, boolean projection, String... screens) {
            this.name = name; this.modes = modes; this.icon = icon; this.projection = projection; this.screens = screens;
        }
    }

    private static final Src RADIO = new Src("Radio", new int[]{2, 3, 4}, "me_ic_mode_radio_160_n.png", false,
            "dev.ccnc.radio/.MainActivity", "com.hkmc.av.app.radiona/.RadioMainActivity");
    private static final Src SXM = new Src("SiriusXM", new int[]{13}, "me_ic_mode_radio_160_n.png", false);
    private static final Src USB = new Src("USB Music", new int[]{49, 33}, "me_ic_mode_usbmusic_n.png", false,
            "com.daudio.av.app.usbmusic/.ui.MusicActivity");
    // Its screen (BtMusicMainActivity) isn't exported: only the system-uid stock home may start it.
    private static final Src BT = new Src("Bluetooth Audio", new int[]{54}, "me_ic_mode_btaudio_n.png", false);
    private static final Src CARPLAY = new Src("Apple CarPlay", new int[]{115}, "me_ic_mode_cp_n.png", true,
            "com.daudio.app.dipo/.ui.DipoActivity");
    private static final Src AA = new Src("Android Auto", new int[]{116}, "me_ic_mode_aa_n.png", true);
    private static final Src NATURE = new Src("Sounds of Nature", new int[]{129}, null, false,
            "com.hkmc.av.app.naturesound/.ui.NatureSoundActivity");
    private static final Src[] ALL = {RADIO, SXM, USB, BT, CARPLAY, AA, NATURE};
    /** When the car can't say what it has: the four ccNC Media always showed. */
    private static final Src[] FALLBACK = {RADIO, USB, BT, CARPLAY};

    /** The tiles: the car's available sources (ModeManager.getAvailableMediaModes), in its order. */
    private Src[] sources = FALLBACK;

    private void refreshSources() {
        int[] modes = null;
        try {
            Class<?> c = Class.forName("com.hkmc.mode.ModeManager");
            Object mm = c.getConstructor(android.content.Context.class).newInstance(this);
            modes = (int[]) c.getMethod("getAvailableMediaModes").invoke(mm);
        } catch (Throwable t) {
            android.util.Log.w("ccncMedia", "getAvailableMediaModes failed", t);
        }
        java.util.List<Src> out = new java.util.ArrayList<Src>();
        if (modes != null) {
            for (int m : modes) for (Src s : ALL) for (int sm : s.modes) if (sm == m && !out.contains(s)) out.add(s);
        }
        android.util.Log.i("ccncMedia", "available modes " + java.util.Arrays.toString(modes) + " -> " + out.size() + " sources");
        sources = out.isEmpty() ? FALLBACK : out.toArray(new Src[0]);
        if (home != null) home.invalidate();
    }

    @Override protected void onResume() { super.onResume(); refreshSources(); }

    private Media.Source active;
    private final Map<String, Media.State> known = new HashMap<String, Media.State>();
    private String current;       // source name of the latest feed, or null
    private Media.State now = new Media.State();
    private Home home;
    private Player player;
    private final Map<String, Bitmap> bmp = new HashMap<String, Bitmap>();

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        dev.ccnc.common.Themes.apply(this);
        boolean car = false;
        try { Class.forName("com.hkmc.mode.ModeManager"); car = true; } catch (Throwable t) { }
        active = car ? new VehicleSource(this) : new DemoSource();
        now.title = null; now.artist = null; now.album = null; now.durationMs = 0; now.positionMs = 0; now.playing = false;

        FrameLayout root = new FrameLayout(this);
        root.addView(new Bg(this), new FrameLayout.LayoutParams(-1, -1));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
        col.addView(dev.ccnc.common.Chrome.topBar(this, "Media"),
                new LinearLayout.LayoutParams(-1, dev.ccnc.common.Palette.px(this, 64)));
        FrameLayout body = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, 1f);
        lp.bottomMargin = 90;
        col.addView(body, lp);
        home = new Home(this);
        player = new Player(this);
        player.setVisibility(View.GONE);
        body.addView(home, new FrameLayout.LayoutParams(-1, -1));
        body.addView(player, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
    }

    /** The car's MEDIA key (ccNC Home's HardKeyReceiver) opens the source list, like the stock MediaGate. */
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i != null && "dev.ccnc.action.HARD_KEY".equals(i.getAction())) showPlayer(false);
    }

    @Override protected void onStart() { super.onStart(); active.start(this); }
    @Override protected void onStop() { super.onStop(); active.stop(); }

    @Override public void onBackPressed() {
        if (player.getVisibility() == View.VISIBLE) showPlayer(false); else super.onBackPressed();
    }

    @Override public void onMedia(Media.State s) {
        if (s.source != null && !"Media".equals(s.source)) {
            current = s.source;
            Media.State k = new Media.State();
            k.source = s.source;
            k.title = s.valid ? s.title : null;
            k.artist = s.valid ? s.artist : null;
            k.album = s.valid ? s.album : null;
            k.art = s.valid ? s.art : null;
            known.put(s.source, k);
        }
        now = s;
        home.invalidate();
        player.invalidate();
    }

    private void showPlayer(boolean on) {
        player.setVisibility(on ? View.VISIBLE : View.GONE);
        home.setVisibility(on ? View.GONE : View.VISIBLE);
    }

    /**
     * A tile: its screen if one can be opened (ccNC Radio before the stock radio); otherwise switch the car to it
     * through the mode service, as the MODE key does, and show ccNC Media's own player (a projection shows its own
     * screen). Already playing: no switch.
     */
    private void launchSource(Src src) {
        for (String screen : src.screens) {
            try {
                Intent i = new Intent(Intent.ACTION_MAIN).setComponent(ComponentName.unflattenFromString(screen));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (ActivityNotFoundException e) {
                android.util.Log.i("ccncMedia", "no " + screen);
            } catch (SecurityException e) {
                android.util.Log.i("ccncMedia", screen + " not exported");
            }
        }
        if (!src.name.equals(current) && !changeMode(src.modes[0])) {
            android.widget.Toast.makeText(this, "Couldn't switch to " + src.name, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (!src.projection) showPlayer(true);
    }

    /**
     * Opens a source through the system mode service, as the stock home does (Launcher_WP3 calls launchModeByWidget
     * and launchMode, never changeMode): the service starts the source's app itself. changeMode alone is refused
     * for an app without audio focus ("Package(dev.ccnc.media) does not have audioFocus", CEEV.CAN 260903), so
     * it's only the last try. launchMode* return nothing: no exception counts as done.
     */
    private boolean changeMode(int mode) {
        Object mm;
        Class<?> c;
        try {
            c = Class.forName("com.hkmc.mode.ModeManager");
            mm = c.getConstructor(android.content.Context.class).newInstance(this);
        } catch (Throwable t) {
            android.util.Log.w("ccncMedia", "no ModeManager", t);
            return false;
        }
        for (String m : new String[]{"launchModeByWidget", "launchMode"}) {
            try {
                c.getMethod(m, int.class, boolean.class).invoke(mm, mode, false);
                android.util.Log.i("ccncMedia", m + "(" + mode + ", false) sent");
                return true;
            } catch (Throwable t) {
                android.util.Log.w("ccncMedia", m + "(" + mode + ") failed", t);
            }
        }
        try {
            Object ok = c.getMethod("changeMode", Integer.class).invoke(mm, Integer.valueOf(mode));
            android.util.Log.i("ccncMedia", "changeMode(" + mode + ") = " + ok);
            return Boolean.TRUE.equals(ok);
        } catch (Throwable t) {
            android.util.Log.w("ccncMedia", "changeMode(" + mode + ") failed", t);
            return false;
        }
    }

    private Bitmap asset(String n) {
        Bitmap b = bmp.get(n);
        if (b != null) return b;
        try {
            InputStream in = getAssets().open("ccnc/media/" + n);
            b = BitmapFactory.decodeStream(in);
            in.close();
        } catch (Throwable t) { b = null; }
        if (b != null) bmp.put(n, b);
        return b;
    }

    private static String mmss(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private static boolean has(String s) { return s != null && s.length() > 0; }

    // ---- drawing helpers ----

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    /** 9-slice of a ".9.png" (1px marker border stripped), fixed corner size c. */
    private void slice(Canvas cv, Bitmap b, float x, float y, float w, float h, int c, Paint paint) {
        if (b == null) return;
        int bw = b.getWidth() - 2, bh = b.getHeight() - 2;
        int[] sx = {1, 1 + c, 1 + bw - c, 1 + bw};
        int[] sy = {1, 1 + c, 1 + bh - c, 1 + bh};
        float[] dx = {x, x + c, x + w - c, x + w};
        float[] dy = {y, y + c, y + h - c, y + h};
        Rect s = new Rect(); RectF d = new RectF();
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
            s.set(sx[i], sy[j], sx[i + 1], sy[j + 1]);
            d.set(dx[i], dy[j], dx[i + 1], dy[j + 1]);
            cv.drawBitmap(b, s, d, paint);
        }
    }

    private void text(Canvas cv, String t, float x, float baseline, float w, int size, int weight, int color) {
        if (!has(t)) return;
        p.setTypeface(Fonts.get(this, weight));
        p.setTextSize(size);
        p.setColor(color);
        p.setAlpha(Color_a(color));
        cv.drawText(TextUtils.ellipsize(t, new android.text.TextPaint(p), w, TextUtils.TruncateAt.END).toString(), x, baseline, p);
    }

    private static int Color_a(int c) { return (c >>> 24) & 0xFF; }

    /** Art (or default) cropped to square dst, dimmed, corner-masked, stroked, with the source icon over it. */
    private void thumb(Canvas cv, float x, float y, float sz, Bitmap art, String icon, int cornerC) {
        Bitmap art0 = art != null ? art : asset("me_bg_default_01.png");
        cv.saveLayer(x, y, x + sz, y + sz, null, Canvas.ALL_SAVE_FLAG);
        if (art0 != null) {
            int m = Math.min(art0.getWidth(), art0.getHeight());
            Rect s = new Rect((art0.getWidth() - m) / 2, (art0.getHeight() - m) / 2,
                    (art0.getWidth() + m) / 2, (art0.getHeight() + m) / 2);
            cv.drawBitmap(art0, s, new RectF(x, y, x + sz, y + sz), p);
        }
        Paint dim = new Paint();
        dim.setColor(0xB303060A);
        cv.drawRect(x, y, x + sz, y + sz, dim);
        Paint out = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        out.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        slice(cv, asset("me_bg_home_thumbnail_mask.9.png"), x, y, sz, sz, cornerC, out);
        cv.restore();
        slice(cv, asset("me_bg_home_thumbnail_stroke.9.png"), x, y, sz, sz, cornerC, p);
        Bitmap ic = icon == null ? null : asset(icon);
        float is = Math.min(148f, sz * 0.55f);
        if (ic != null) cv.drawBitmap(ic, null, new RectF(x + (sz - is) / 2, y + (sz - is) / 2, x + (sz + is) / 2, y + (sz + is) / 2), p);
    }

    private Src cur() {
        for (Src s : ALL) if (s.name.equals(current)) return s;
        return null;
    }

    // ---- media home ----

    private final class Home extends View {
        private RectF[] hit = new RectF[1];
        private Src[] drawn = new Src[0];
        private int down = -2;
        Home(Context c) { super(c); }

        @Override protected void onDraw(Canvas cv) {
            // Centred between the top bar and ccNC's 90 px bottom bar (back/home, now playing).
            float ch = 440, top = Math.max(24f, (getHeight() - ch) / 2f); // the view already ends above the bottom bar
            // now-playing card (index 0)
            float cx = 44, cw = 584;
            hit[0] = new RectF(cx, top, cx + cw, top + ch);
            android.graphics.drawable.Drawable cardBg = dev.ccnc.common.NinePatchArt.patch(getContext(), "me_bg_home_thumbnail_bg.9");
            if (cardBg != null) { cardBg.setBounds((int) cx, (int) top, (int) (cx + cw), (int) (top + ch)); cardBg.draw(cv); }
            Src cs = cur();
            boolean valid = now.valid && has(now.title);
            thumb(cv, cx + 50, top + 44, 192, valid ? now.art : null, cs == null ? null : cs.icon, 30);
            String title = valid ? now.title : (cs == null ? null : cs.name);
            text(cv, title, cx + 50, top + 310, 484, 50, Fonts.REGULAR, 0xFFFFFFFF);
            if (valid) {
                text(cv, now.artist, cx + 50, top + 360, 484, 32, Fonts.REGULAR, 0xFFFFFFFF);
                text(cv, now.album, cx + 50, top + 402, 484, 32, Fonts.REGULAR, 0xFFFFFFFF);
            }
            if (down == 0) { Paint d = new Paint(); d.setColor(0x26FFFFFF); cv.drawRoundRect(hit[0], 30, 30, d); }
            // one tile per source the car has; tiles shrink to fit when there are more than four
            drawn = sources;
            int n = drawn.length;
            float x = cx + cw + 40, gap = n > 4 ? 24 : 40;
            float sz = Math.min(272f, (getWidth() - 40 - x - (n - 1) * gap) / Math.max(1, n));
            if (hit.length != n + 1) { RectF h0 = hit[0]; hit = new RectF[n + 1]; hit[0] = h0; }
            for (int i = 0; i < n; i++) {
                Src s = drawn[i];
                Media.State k = known.get(s.name);
                hit[i + 1] = new RectF(x, top, x + sz, top + sz + 150);
                thumb(cv, x, top, sz, k == null ? null : k.art, s.icon, 30);
                int f1 = sz < 220 ? 24 : 30, f2 = sz < 220 ? 22 : 28;
                text(cv, s.name, x + 11, top + sz + 32 + f1, sz - 22, f1, Fonts.SEMIBOLD, 0xFFFFFFFF);
                if (k != null && has(k.title)) {
                    text(cv, k.title, x + 11, top + sz + 32 + 38 + f2, sz - 22, f2, Fonts.REGULAR, 0x80DFEDFE);
                    text(cv, k.artist, x + 11, top + sz + 32 + 38 + 34 + 8 + f2, sz - 22, f2, Fonts.REGULAR, 0x80DFEDFE);
                }
                if (down == i + 1) { Paint d = new Paint(); d.setColor(0x26FFFFFF); cv.drawRoundRect(new RectF(x, top, x + sz, top + sz), 30, 30, d); }
                x += sz + gap;
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int idx = -1;
            for (int i = 0; i < hit.length; i++) if (hit[i] != null && hit[i].contains(e.getX(), e.getY())) idx = i;
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN: down = idx; invalidate(); return true;
                case MotionEvent.ACTION_UP:
                    if (idx >= 0 && idx == down) {
                        if (idx == 0) showPlayer(true); else if (idx - 1 < drawn.length) launchSource(drawn[idx - 1]);
                    }
                    down = -2; invalidate(); return true;
                case MotionEvent.ACTION_CANCEL: down = -2; invalidate(); return true;
            }
            return true;
        }
    }

    // ---- now playing ----

    private final class Player extends View {
        private final RectF back = new RectF(), prev = new RectF(), play = new RectF(), next = new RectF();
        private int down = -1;
        Player(Context c) { super(c); }

        @Override protected void onDraw(Canvas cv) {
            int W = getWidth(), H = getHeight();
            Bitmap ar = asset("me_ic_arrow_down_n.png");
            back.set(20, 20, 140, 120);
            if (ar != null) cv.drawBitmap(ar, 40, 28, p);
            boolean valid = now.valid && has(now.title);
            // art 472 at right
            float ax = W - 35 - 560 + 44, ay = Math.max(20, H - 551);
            Bitmap art = valid && now.art != null ? now.art : asset("me_bg_default_472.png");
            cv.saveLayer(ax, ay, ax + 472, ay + 472, null, Canvas.ALL_SAVE_FLAG);
            if (art != null) {
                int m = Math.min(art.getWidth(), art.getHeight());
                Rect s = new Rect((art.getWidth() - m) / 2, (art.getHeight() - m) / 2, (art.getWidth() + m) / 2, (art.getHeight() + m) / 2);
                cv.drawBitmap(art, s, new RectF(ax, ay, ax + 472, ay + 472), p);
            }
            Paint out = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            out.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
            Bitmap mk = asset("me_bg_nowplaying_mask.png");
            if (mk != null) cv.drawBitmap(mk, null, new RectF(ax, ay, ax + 472, ay + 472), out);
            cv.restore();
            // song info
            Src cs = cur();
            String t = valid ? now.title : (cs == null ? null : cs.name);
            text(cv, t, 104, 190, 1180, 50, Fonts.REGULAR, 0xFFFFFFFF);
            if (valid) {
                text(cv, now.artist, 104, 250, 1180, 32, Fonts.REGULAR, 0xFFFFFFFF);
                text(cv, now.album, 104, 296, 1180, 32, Fonts.REGULAR, 0x80DFEDFE);
            }
            // progress + times (shown only when a duration is known)
            float py = H - 40 - 28 - 20;
            if (valid && now.durationMs > 0) {
                Paint b = new Paint(Paint.ANTI_ALIAS_FLAG);
                b.setColor(0x33FFFFFF);
                cv.drawRect(104, py, 104 + 1119, py + 4, b);
                b.setColor(0xFFFFFFFF);
                float f = Math.min(1f, (float) now.positionMs / now.durationMs);
                cv.drawRect(104, py, 104 + 1119 * f, py + 4, b);
                text(cv, mmss(now.positionMs), 104, py + 48, 200, 28, Fonts.REGULAR, 0x80FFFFFF);
                p.setTextSize(28);
                String d = mmss(now.durationMs);
                text(cv, d, 104 + 1119 - p.measureText(d), py + 48, 200, 28, Fonts.REGULAR, 0x80FFFFFF);
            }
            // transport
            float cy = py - 150, cx0 = 104 + 1119 / 2f;
            prev.set(cx0 - 220, cy - 50, cx0 - 120, cy + 50);
            play.set(cx0 - 50, cy - 50, cx0 + 50, cy + 50);
            next.set(cx0 + 120, cy - 50, cx0 + 220, cy + 50);
            btn(cv, prev, "pre", down == 1);
            btn(cv, play, now.playing ? "pause" : "play", down == 2);
            btn(cv, next, "foward", down == 3);
        }

        private void btn(Canvas cv, RectF r, String n, boolean pressed) {
            Bitmap b = asset("me_btn_" + n + (pressed ? "_p.png" : "_n.png"));
            if (b != null) cv.drawBitmap(b, null, new RectF(r.centerX() - 32, r.centerY() - 32, r.centerX() + 32, r.centerY() + 32), p);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            int idx = back.contains(x, y) ? 0 : prev.contains(x, y) ? 1 : play.contains(x, y) ? 2 : next.contains(x, y) ? 3 : -1;
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN: down = idx; invalidate(); return true;
                case MotionEvent.ACTION_UP:
                    if (idx >= 0 && idx == down) {
                        if (idx == 0) showPlayer(false);
                        else active.command(idx == 1 ? KeyEvent.KEYCODE_MEDIA_PREVIOUS
                                : idx == 2 ? KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE : KeyEvent.KEYCODE_MEDIA_NEXT);
                    }
                    down = -1; invalidate(); return true;
                case MotionEvent.ACTION_CANCEL: down = -1; invalidate(); return true;
            }
            return true;
        }
    }
}
