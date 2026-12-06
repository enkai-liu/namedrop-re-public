package com.namedrop.card;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.WindowManager;

import com.namedrop.card.ui.ContactCard;
import com.namedrop.card.ui.HomeScreen;
import com.namedrop.card.ui.IosBump;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

/**
 * The bump animation over ANY app (always-on, 2026-12-06): the same iOS-look glow and contact poster
 * as the app's home screen, in a full-screen TYPE_APPLICATION_OVERLAY window that exists only while a
 * bump is animating. Needs "Display over other apps" (SYSTEM_ALERT_WINDOW); without it a bump in the
 * background still exchanges cards, and a notification says so.
 *
 * Skipped while our own Activity is on screen: HomeScreen plays it there.
 *
 * The still behind the glow: an app cannot read another app's pixels, so the root Engine takes it
 * (`still <path> <uid>` on its stdin -> /system/bin/screencap, raw RGBA, no PNG encode) at the boop
 * SELECT. The glow starts when the still lands (the charge clock is already running from the
 * SELECT, so it catches up); if none comes within STILL_TIMEOUT_MS it starts without one.
 */
final class BumpOverlay {
    private static final long STILL_TIMEOUT_MS = 900;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WindowManager wm;
    private final IosBump ios;
    private boolean attached;
    private ContactCard me;
    private Consumer<Bitmap> pendingStill;
    private File stillFile;
    private long stillAskedAt;
    private boolean noPermissionNoted;
    private WindowManager.LayoutParams lp;
    private int blurPx = -1;
    private long lastHs = -1;

    /** The card and engine state, read the way MainActivity's HomeScreen.Host reads it. */
    static final IosBump.Source LIVE = new IosBump.Source() {
        @Override public boolean isEngaged() { return NameDropControl.isEngaged() || demoActive(); }
        @Override public boolean iPhoneInSession() {
            return NameDropHceService.isSnapSession() || SystemClock.uptimeMillis() < demoSessUntil;
        }
        @Override public boolean cardActive() { return NameDropHceService.isInSession(); }
        @Override public long lastActivationAt() { return NameDropHceService.lastActivationAt(); }
        @Override public long handshakeCount() { return NameDropHceService.handshakeCount() + demoHandshakes; }
        @Override public long redirectCount() { return NameDropHceService.redirectCount(); }
        @Override public long lastRedirectAt() { return NameDropHceService.lastRedirectAt(); }
        @Override public File lastCardFile() { return NameDropControl.getLastCardFile(); }
    };

    BumpOverlay(Context c) {
        ctx = c;
        wm = c.getSystemService(WindowManager.class);
        me = ContactCard.load(c);
        ios = new IosBump(c, LIVE, new IosBump.Stills() {
            @Override public Bitmap ready() {
                return null;
            }

            @Override public void capture(Consumer<Bitmap> done) {
                askStill(done);
            }
        }, () -> me, new IosBump.Events() {
            @Override public void onStarted() {
                me = ContactCard.load(ctx);   // the user may have edited it since
                attach();
            }

            @Override public void onDismissed() {
                detach();
            }

            @Override public void onChoice(boolean share) {
                NameDropControl.sendLine("consent " + (share ? "share" : "receive"));
            }

            @Override public void save(ContactCard theirs) {
                try {
                    ctx.startActivity(HomeScreen.saveIntent(theirs).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception e) {
                    Probe.line("OVERLAY save: " + e);
                }
            }
        });
        NameDropHceService.overlayListener = this::tick;
        ios.view().setBlurBehind(this::blurBehind);
    }

    // ---- a fake bump, to check the window and the still without an iPhone ----------------------
    //   adb shell am broadcast -p com.namedrop.card -a com.namedrop.card.SET_MODE --es mode overlay_demo
    // The SNAP session is "live" for 1.1 s and the handshake lands at 1.0 s; the poster then waits for a
    // tap (or gives up after 20 s). Needs the service running and another app on screen.
    private static volatile long demoSessUntil, demoUntil;
    private static volatile long demoHandshakes;

    private static boolean demoActive() {
        return SystemClock.uptimeMillis() < demoUntil;
    }

    void demo() {
        long now = SystemClock.uptimeMillis();
        demoSessUntil = now + 1100;
        demoUntil = now + 25_000;
        Probe.line("OVERLAY demo bump" + (wanted() ? "" : " - NOT shown: our app is on screen or no overlay permission"));
        tick();
        main.postDelayed(() -> {
            demoHandshakes++;
            tick();
        }, 1000);
    }

    boolean isShowing() {
        return attached;
    }

    /** Everything we can show over other apps is allowed, and nothing of ours is on screen. */
    private boolean wanted() {
        if (MainActivity.isVisible()) return false;
        if (!Settings.canDrawOverlays(ctx)) {
            if (!noPermissionNoted) {
                noPermissionNoted = true;
                Probe.line("OVERLAY off: no 'Display over other apps' permission (adb shell appops set "
                        + ctx.getPackageName() + " SYSTEM_ALERT_WINDOW allow)");
            }
            return false;
        }
        noPermissionNoted = false;
        return true;
    }

    /**
     * The contact poster only for a NameDrop: not in the app's Files mode, nor with a file queued to
     * send (then the bump is an AirDrop and the iPhone shows its own sheet), as on the home screen.
     */
    private boolean contactsMode() {
        String m = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("mode", "contacts");
        return !"files".equals(m) && !OutgoingFiles.hasQueued();
    }

    /** Every ~150 ms while showing, every 1 s idle, and at once on every card activation. */
    void tick() {
        long hs = LIVE.handshakeCount();
        boolean newHs = lastHs >= 0 && hs != lastHs;
        lastHs = hs;
        if (!attached && !wanted()) {
            // No poster anywhere (no overlay permission and our app is not on screen): nobody can
            // choose, so share, as before, rather than leave the iPhone waiting 55 s for nothing.
            if (newHs && !MainActivity.isVisible()) NameDropControl.sendLine("consent share");
            return;
        }
        ios.tick(contactsMode());
        if (pendingStill != null && SystemClock.uptimeMillis() - stillAskedAt > STILL_TIMEOUT_MS) {
            Probe.line("OVERLAY no still within " + STILL_TIMEOUT_MS + " ms: glow without one");
            deliverStill(null);
        }
    }

    void onEngineEvent(String tag, String detail) {
        if (tag.equals("STILL")) {
            onStill(detail);
            return;
        }
        if (!attached) return;
        ios.onEngineEvent(tag, detail, contactsMode());
        if (tag.equals("ERROR") || tag.equals("LINK_DOWN")) ios.failed();
        tick();
    }

    void hide() {
        ios.reset();
        if (pendingStill != null) deliverStill(null);
        detach();
    }

    // ---- the window --------------------------------------------------------------------------

    private void attach() {
        if (attached) return;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        // The live start: the compositor blurs the real screen behind us until the still covers it.
        if (wm.isCrossWindowBlurEnabled()) {
            lp.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            lp.setBlurBehindRadius(0);
        }
        this.lp = lp;
        blurPx = 0;
        lp.setFitInsetsTypes(0);
        lp.setTitle("NameDrop");
        try {
            wm.addView(ios.view(), lp);
            attached = true;
            Probe.line("OVERLAY shown over " + "the foreground app");
        } catch (Exception e) {
            Probe.line("OVERLAY addView FAILED: " + e);
        }
    }

    private void detach() {
        if (!attached) return;
        try {
            wm.removeViewImmediate(ios.view());
        } catch (Exception ignored) {
        }
        attached = false;
        Probe.line("OVERLAY hidden");
    }

    /**
     * NameDropView's blur (0 sharp .. 1 soft .. 2 heavy) for the part of the screen still live, as a
     * compositor blur-behind radius. 0 once the still is opaque. Only on change (each is a relayout).
     */
    private void blurBehind(float blur, boolean opaque) {
        if (!attached || lp == null || (lp.flags & WindowManager.LayoutParams.FLAG_BLUR_BEHIND) == 0) return;
        float dp = ctx.getResources().getDisplayMetrics().density;
        float b = Math.max(0f, Math.min(2f, blur));
        int px = opaque ? 0 : Math.round(dp * (b <= 1f ? 24f * b : 24f + 40f * (b - 1f)));
        if (Math.abs(px - blurPx) < 2 && !(px == 0 && blurPx != 0)) return;
        blurPx = px;
        lp.setBlurBehindRadius(px);
        try {
            wm.updateViewLayout(ios.view(), lp);
        } catch (Exception ignored) {
        }
    }

    // ---- the still -------------------------------------------------------------------------

    private void askStill(Consumer<Bitmap> done) {
        pendingStill = done;
        stillAskedAt = SystemClock.uptimeMillis();
        stillFile = new File(ctx.getCacheDir(), "still.raw");
        stillFile.delete();
        NameDropControl.sendLine("still " + stillFile.getAbsolutePath() + " " + android.os.Process.myUid());
    }

    /** STILL ok <path> <ms> | STILL failed <why> */
    private void onStill(String detail) {
        if (pendingStill == null) return;
        if (!detail.startsWith("ok ")) {
            Probe.line("OVERLAY still failed: " + detail);
            deliverStill(null);
            return;
        }
        File f = stillFile;
        new Thread(() -> {
            Bitmap b = decodeRaw(f);
            main.post(() -> deliverStill(b));
        }, "still-decode").start();
    }

    private void deliverStill(Bitmap b) {
        Consumer<Bitmap> d = pendingStill;
        pendingStill = null;
        if (d != null) d.accept(b);
    }

    /**
     * screencap's raw format: u32 width, u32 height, u32 pixel format, then (Android 12+) u32 dataspace,
     * then width*height RGBA_8888. The header size is whatever is left over.
     */
    static Bitmap decodeRaw(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] all = in.readAllBytes();
            ByteBuffer bb = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
            int w = bb.getInt(0), h = bb.getInt(4), fmt = bb.getInt(8);
            long px = (long) w * h * 4;
            if (w <= 0 || h <= 0 || fmt != 1 || px > all.length) {
                Probe.line("OVERLAY still: unexpected raw header w=" + w + " h=" + h + " fmt=" + fmt);
                return null;
            }
            int header = (int) (all.length - px);
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(ByteBuffer.wrap(all, header, (int) px));
            return b;
        } catch (Exception e) {
            Probe.line("OVERLAY still decode: " + e);
            return null;
        } finally {
            f.delete();
        }
    }
}
