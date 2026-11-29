package com.namedrop.card.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Shader;
import android.graphics.RenderEffect;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.ContactsContract;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;

/**
 * The product face of the app: one screen to run NameDrop, edit your card, and see the card you got.
 *
 * Two looks for the same state machine, switchable in the header:
 *   Glow    — a white light from the top edge that ripples the screen, as on an iPhone ({@link HaloView});
 *             every wave is a real ECP burst.
 *   Courier — Pip ({@link CourierView}) literally hands your card over and catches theirs.
 *
 * It owns no NFC or engine lifecycle: MainActivity still does all of that (preferred service, the
 * emitter cycle) and forwards {@link #onBurst} / {@link #onEngineEvent}. The probe console is one
 * long-press on the wordmark away.
 */
public final class HomeScreen extends FrameLayout {
    public interface Host {
        boolean isEngaged();
        String engineState();
        /** A NameDrop bump (SNAP) is in flight. Never true for a plain tag read. */
        boolean iPhoneInSession();
        File lastCardFile();
        void toggleNameDrop();
        void cardChanged();
        void openConsole();
        void pickPhoto();
    }

    /** IOS = the android/namedrop-ui animation (NameDropView) over the Glow home screen. */
    private enum Look { GLOW, COURIER, IOS }

    private static final int FG = Color.WHITE;
    private static final int FG2 = 0x99FFFFFF;
    private static final int FG3 = 0x66FFFFFF;
    private static final long PEER_TIMEOUT_MS = 12_000;
    private static final long SUCCESS_SHOW_MS = 6_000;
    private static final long FAIL_SHOW_MS = 4_500;

    private final Activity act;
    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final float dp;
    private final SharedPreferences prefs;

    private ContactCard me;
    private ContactCard theirs;
    private Look look;

    private final HaloView halo;
    private LinearLayout header;
    private final AvatarView centerAvatar;
    private final CourierView courier;
    private final FrameLayout stage;
    private final TextView title, sub, primary, segGlow, segCourier, segIos;
    private final AvatarView rowAvatar;
    private final TextView rowName, rowSub;

    private long peerAt, receivedAt, failAt;

    // ---- the iOS look (namedrop-ui's NameDropView) ----
    private com.namedrop.ui.NameDropView iosView;
    private boolean iosWasInSession, iosHandshake, iosUserChose;
    /** Their card, held until the user has tapped Receive Only / Share. */
    private com.namedrop.ui.ContactCard iosTheirs;

    private void iosChose() {
        iosUserChose = true;
        if (iosTheirs != null) iosView.onCardReceived(iosTheirs);
        else iosView.onWaiting();
    }
    /** When the overlay started on a bump; 0 = not running. */
    private long iosBumpAt;
    /** No QUIC within this long after the bump: the iPhone never tapped Share (or gave up). */
    private static final long IOS_GIVE_UP_MS = 20_000;
    private boolean awaitingCard;
    private String failWhy = "";
    private String shownTitle = "", shownSub = "";

    // overlays
    private FrameLayout editor, sheet;
    private LinearLayout editorCol;
    private ContactCard draft;
    private AvatarView editorAvatar;
    private TextView photoAction, photoRemove;
    private EditText fFirst, fLast, fPhone, fEmail, fOrg, fTitle;

    public HomeScreen(Activity a, Host h) {
        super(a);
        act = a;
        host = h;
        dp = a.getResources().getDisplayMetrics().density;
        prefs = a.getSharedPreferences("ui", Context.MODE_PRIVATE);
        me = ContactCard.load(a);
        String savedLook = prefs.getString("look", "glow");
        look = "courier".equals(savedLook) ? Look.COURIER : "ios".equals(savedLook) ? Look.IOS : Look.GLOW;
        setBackgroundColor(0xFF04040A);

        halo = new HaloView(a);
        addView(halo, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        int side = px(24);
        col.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets b = ins.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(side, b.top + px(10), side, b.bottom + px(18));
            return ins;
        });
        addView(col, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        halo.setWarpTarget(col);

        // header: wordmark + look switch
        header = new LinearLayout(a);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = text("NameDrop", 22, FG, 650);
        mark.setLetterSpacing(-0.01f);
        mark.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            host.openConsole();
            return true;
        });
        header.addView(mark, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout seg = new LinearLayout(a);
        seg.setBackground(round(0x1AFFFFFF, px(18), 0));
        seg.setPadding(px(3), px(3), px(3), px(3));
        segGlow = segment("Glow");
        segCourier = segment("Courier");
        segGlow.setOnClickListener(v -> setLook(Look.GLOW));
        segCourier.setOnClickListener(v -> setLook(Look.COURIER));
        segIos = segment("iOS");
        segIos.setOnClickListener(v -> setLook(Look.IOS));
        seg.addView(segGlow);
        seg.addView(segCourier);
        seg.addView(segIos);
        header.addView(seg);
        col.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(48)));

        // stage
        stage = new FrameLayout(a);
        centerAvatar = new AvatarView(a);
        int av = px(124);
        stage.addView(centerAvatar, new LayoutParams(av, av, Gravity.CENTER));
        courier = new CourierView(a);
        stage.addView(courier, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> placeHalo());
        col.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // status
        title = text("", 26, FG, 620);
        title.setGravity(Gravity.CENTER);
        col.addView(title, wrap());
        sub = text("", 15, FG2, 400);
        sub.setGravity(Gravity.CENTER);
        sub.setLineSpacing(0, 1.15f);
        sub.setPadding(px(12), px(8), px(12), 0);
        sub.setMinLines(2);
        col.addView(sub, wrap());
        col.addView(new View(a), new LinearLayout.LayoutParams(1, px(26)));

        // my card row
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(14), px(12), px(16), px(12));
        row.setBackground(round(0x14FFFFFF, px(22), 0x1FFFFFFF));
        rowAvatar = new AvatarView(a);
        row.addView(rowAvatar, new LinearLayout.LayoutParams(px(44), px(44)));
        LinearLayout rc = new LinearLayout(a);
        rc.setOrientation(LinearLayout.VERTICAL);
        rc.setPadding(px(12), 0, px(8), 0);
        rowName = text("", 16, FG, 600);
        rowName.setSingleLine(true);
        rowName.setEllipsize(TextUtils.TruncateAt.END);
        rowSub = text("", 13, FG2, 400);
        rowSub.setSingleLine(true);
        rowSub.setEllipsize(TextUtils.TruncateAt.END);
        rc.addView(rowName);
        rc.addView(rowSub);
        row.addView(rc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(text("Edit", 14, FG2, 500));
        row.setOnClickListener(v -> openEditor());
        pressable(row);
        col.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(new View(a), new LinearLayout.LayoutParams(1, px(14)));

        // primary action
        primary = text("", 17, Color.BLACK, 620);
        primary.setGravity(Gravity.CENTER);
        primary.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            if (!host.isEngaged() && me.isEmpty()) {
                openEditor();
                return;
            }
            host.toggleNameDrop();
            render();
        });
        pressable(primary);
        col.addView(primary, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(58)));

        // The iOS look: the namedrop-ui overlay, topmost, INVISIBLE until a bump starts it.
        iosView = new com.namedrop.ui.NameDropView(a);
        // We start at the boop SELECT (+ up to one 150 ms tick + the PixelCopy), and the SNAP resume
        // lands ~1.0 s after that SELECT (1.01 / 1.04 s, 2026-11-28). The default 1.8 s charge popped
        // about a second after the iPhone; 0.9 s puts our pop on the resume.
        iosView.setChargeSeconds(0.9f);
        iosView.setListener(new com.namedrop.ui.NameDropUi.Listener() {
            // As on an iPhone: the poster asks Receive Only / Share and keeps asking until tapped.
            // Their card is shown (with Done) only once both the tap and the card have happened.
            // The engine has already answered /Exchange with our card either way: the choice is
            // cosmetic for now.
            @Override public void onShare() { iosChose(); }
            @Override public void onReceiveOnly() { iosChose(); }
            @Override public void onCancel() { iosView.dismiss(); }
            @Override public void onDone() { iosView.dismiss(); }
            @Override public void onDismissed() {
                iosBumpAt = 0;
                iosHandshake = false;
                iosUserChose = false;
                iosTheirs = null;
            }
        });
        addView(iosView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        applyLook(false);
        refreshMyCard();
        tick.run();
    }

    // ---- wiring from MainActivity -----------------------------------------------------------

    /** The card's emitter just put an ECP burst on the air. */
    public void onBurst() {
        if (look == Look.IOS) return;   // iOS: no light of our own; only the NameDrop animation
        halo.pulse();
        courier.pulse();
        if (glowish() && host.isEngaged()) {
            centerAvatar.animate().scaleX(1.035f).scaleY(1.035f).setDuration(160)
                    .withEndAction(() -> centerAvatar.animate().scaleX(1f).scaleY(1f).setDuration(420).start())
                    .start();
        }
    }

    public void onEngineEvent(String tag, String detail) {
        long now = SystemClock.uptimeMillis();
        switch (tag) {
            case "PEER":
                peerAt = now;
                awaitingCard = true;
                if (look == Look.IOS && iosBumpAt > 0 && !iosHandshake) {
                    iosHandshake = true;   // the iPhone connected: the handshake is certainly over
                    iosView.onHandshakeComplete();
                }
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                break;
            case "RECEIVED":
                awaitingCard = false;
                receivedAt = now;
                failAt = 0;
                theirs = readLastCard();
                performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                if (look != Look.IOS) halo.success();
                if (look == Look.IOS) {
                    if (iosBumpAt > 0 && theirs != null) {
                        iosTheirs = iosCard(theirs);
                        if (iosUserChose) iosView.onCardReceived(iosTheirs);
                    }
                } else if (theirs != null) {
                    courier.setCards(me, theirs);
                    if (glowish()) {
                        // As on an iPhone: the screen frosts over, then the card resolves out of it.
                        halo.setFrost(1f);
                        ui.postDelayed(() -> showSheet(theirs), 380);
                    } else {
                        ui.postDelayed(() -> showSheet(theirs), 1400);
                    }
                }
                break;
            case "ERROR":
            case "SU_DENIED":
            case "LINK_DOWN":
                fail(tag.equals("SU_DENIED")
                        ? "Grant root to this app in Magisk → Superuser, then try again."
                        : tag.equals("LINK_DOWN") ? "The wireless link dropped. Stop and start again."
                        : "The engine stopped: " + shorten(detail));
                break;
            default:
                break;
        }
        render();
    }

    public void onPhotoPicked(Uri uri) {
        if (draft == null || uri == null) return;
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(act.getContentResolver(), uri);
            Bitmap bm = ImageDecoder.decodeBitmap(src, (dec, info, s) -> {
                int w = info.getSize().getWidth(), hh = info.getSize().getHeight();
                float sc = 640f / Math.min(w, hh);
                if (sc < 1) dec.setTargetSize(Math.round(w * sc), Math.round(hh * sc));
                dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            int side = Math.min(bm.getWidth(), bm.getHeight());
            Bitmap sq = Bitmap.createBitmap(bm, (bm.getWidth() - side) / 2, (bm.getHeight() - side) / 2, side, side);
            Bitmap out = Bitmap.createScaledBitmap(sq, 320, 320, true);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, 80, bos);
            draft.photoJpeg = bos.toByteArray();
            editorAvatar.setCard(draftForPreview());
            refreshPhotoActions();
        } catch (Exception e) {
            photoAction.setText("Couldn't read that photo");
        }
    }

    /** Back: close the top overlay. Returns false when there is nothing to close. */
    public boolean onBack() {
        if (editor != null && editor.getVisibility() == VISIBLE) {
            closeEditor(false);
            return true;
        }
        if (sheet != null && sheet.getVisibility() == VISIBLE) {
            hideSheet();
            return true;
        }
        return false;
    }

    // ---- state -> screen ------------------------------------------------------------------

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            ui.postDelayed(this, 150);
        }
    };

    private void fail(String why) {
        failAt = SystemClock.uptimeMillis();
        failWhy = why;
        awaitingCard = false;
        performHapticFeedback(HapticFeedbackConstants.REJECT);
        if (glowish()) shake(centerAvatar);
        if (look == Look.IOS && iosView.isActive()) iosView.onFailed("Sharing Failed");
    }

    private void render() {
        long now = SystemClock.uptimeMillis();
        boolean on = host.isEngaged();
        String st = host.engineState();
        boolean sess = on && host.iPhoneInSession();
        driveIos(sess, now);

        // An iPhone connected but no card arrived: the exchange failed (declined, or "Error sharing").
        if (awaitingCard && now - peerAt > PEER_TIMEOUT_MS) {
            fail("The iPhone connected but no card came back. Bring the phones together again.");
        }

        String t, s;
        float energy;
        float[] pal;
        CourierView.Mode mode;
        boolean failing = failAt > 0 && now - failAt < FAIL_SHOW_MS;
        boolean succeeded = receivedAt > 0 && now - receivedAt < SUCCESS_SHOW_MS;

        if (failing) {
            t = "That didn't go through";
            s = failWhy;
            energy = 0.45f;
            pal = HaloView.PALETTE_ERROR;
            mode = CourierView.Mode.FAIL;
        } else if (succeeded) {
            String n = theirs != null && !theirs.fullName().isEmpty() ? theirs.fullName() : "the iPhone";
            t = "Card exchanged";
            s = "You and " + n + " swapped cards.";
            energy = 0.9f;
            pal = HaloView.PALETTE_SUCCESS;
            mode = CourierView.Mode.SUCCESS;
        } else if (!on) {
            t = me.isEmpty() ? "Make your card" : "Ready when you are";
            s = me.isEmpty() ? "Add your name and how to reach you, then start NameDrop."
                    : "Start NameDrop, then bring an iPhone to the back of your phone.";
            energy = 0.12f;
            pal = HaloView.PALETTE_IDLE;
            mode = CourierView.Mode.OFF;
        } else if ("STARTING".equals(st)) {
            t = "Getting ready…";
            s = "Bringing up the wireless link.";
            energy = 0.3f;
            pal = HaloView.PALETTE_LIVE;
            mode = CourierView.Mode.READY;
        } else if ("STOPPING".equals(st)) {
            t = "Stopping…";
            s = "";
            energy = 0.15f;
            pal = HaloView.PALETTE_IDLE;
            mode = CourierView.Mode.OFF;
        } else if (awaitingCard) {
            t = "Exchanging cards…";
            s = "Tap Share on the iPhone.";
            energy = 1f;
            pal = HaloView.PALETTE_LIVE;
            mode = CourierView.Mode.EXCHANGING;
        } else if (sess) {
            t = "iPhone found";
            s = "Keep holding them together.";
            energy = 0.95f;
            pal = HaloView.PALETTE_LIVE;
            mode = CourierView.Mode.SESSION;
        } else {
            t = "Hold near an iPhone";
            s = "Touch the top of the iPhone to the middle of your phone's back. Tap again if nothing happens.";
            energy = 0.5f;
            pal = HaloView.PALETTE_LIVE;
            mode = CourierView.Mode.READY;
        }
        if (succeeded && theirs != null && glowish()) centerAvatar.setCard(theirs);
        else centerAvatar.setCard(me);
        if (!succeeded && courier.getMode() == CourierView.Mode.SUCCESS) courier.setCards(me, null);

        setStatus(t, s);
        halo.setPalette(pal);
        halo.setEnergy(look == Look.COURIER ? energy * 0.45f : look == Look.IOS ? 0f : energy);
        courier.setMode(mode);

        boolean light = !on;
        primary.setText(!on ? (me.isEmpty() ? "Create my card" : "Start NameDrop")
                : "STARTING".equals(st) ? "Starting…" : "Stop");
        primary.setTextColor(light ? Color.BLACK : FG);
        primary.setBackground(round(light ? 0xFFFFFFFF : 0x1FFFFFFF, px(29), light ? 0 : 0x33FFFFFF));

        // The Glow look lights the top edge, where the header sits: clear it while the light is up.
        float hdr = look == Look.GLOW && (on || succeeded || failing) ? 0f : 1f;
        if (!Float.valueOf(hdr).equals(header.getTag())) {
            header.setTag(hdr);
            header.animate().alpha(hdr).setDuration(280).start();
        }
    }

    /** Glow and iOS share the home screen; only the bump animation differs. */
    private boolean glowish() {
        return look != Look.COURIER;
    }

    /**
     * A still of the screen for the iOS overlay. PixelCopy, not draw(Canvas): HaloView paints with a
     * RuntimeShader, and a software Canvas throws "Software rendering doesn't support RuntimeShader"
     * (the crash on the first iOS-look bump, 2026-11-25). Falls back to a plain dark frame.
     */
    private void captureStill(java.util.function.Consumer<android.graphics.Bitmap> done) {
        int w = Math.max(1, getWidth()), h = Math.max(1, getHeight());
        android.graphics.Bitmap still = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        int[] at = new int[2];
        getLocationInWindow(at);
        try {
            android.view.PixelCopy.request(act.getWindow(),
                    new android.graphics.Rect(at[0], at[1], at[0] + w, at[1] + h), still, result -> {
                        if (result != android.view.PixelCopy.SUCCESS) still.eraseColor(0xFF04040A);
                        done.accept(still);
                    }, ui);
        } catch (RuntimeException e) {
            still.eraseColor(0xFF04040A);
            done.accept(still);
        }
    }

    private static com.namedrop.ui.ContactCard iosCard(ContactCard c) {
        String line = !c.phone.isEmpty() ? c.phone : !c.email.isEmpty() ? c.email : null;
        return new com.namedrop.ui.ContactCard(c.fullName(), line, c.photo());
    }

    /**
     * Drive the overlay from what the card and engine report:
     *   SNAP session opens (first boop SELECT)   -> onBumpStarted (the charge)
     *   session closes (handshake done)          -> onHandshakeComplete (the pop + our card)
     *   PEER (iPhone tapped Share, QUIC is up)    -> onWaiting           (in onEngineEvent)
     *   RECEIVED / fail()                        -> onCardReceived / onFailed
     */
    private void driveIos(boolean sess, long now) {
        if (look != Look.IOS) {
            iosWasInSession = sess;
            return;
        }
        if (sess && !iosWasInSession && !iosView.isActive() && iosBumpAt == 0) {
            iosBumpAt = now;
            iosHandshake = false;
            captureStill(still -> {
                if (look != Look.IOS || iosBumpAt == 0) { iosBumpAt = 0; return; }
                iosView.onBumpStarted(still, iosCard(me));
                // The handshake may already have finished while the copy was in flight.
                if (iosHandshake) iosView.onHandshakeComplete();
            });
        } else if (!sess && iosWasInSession && iosBumpAt > 0 && !iosHandshake) {
            iosHandshake = true;
            iosView.onHandshakeComplete();
        }
        if (iosView.isActive() && iosBumpAt > 0 && !awaitingCard && receivedAt < iosBumpAt
                && now - iosBumpAt > IOS_GIVE_UP_MS) {
            iosBumpAt = 0;
            iosView.onFailed("Sharing Cancelled");
        }
        iosWasInSession = sess;
    }

    private void setStatus(String t, String s) {
        if (t.equals(shownTitle) && s.equals(shownSub)) return;
        shownTitle = t;
        shownSub = s;
        title.animate().cancel();
        sub.animate().cancel();
        title.animate().alpha(0).translationY(px(-4)).setDuration(110).withEndAction(() -> {
            title.setText(shownTitle);
            sub.setText(shownSub);
            title.setTranslationY(px(6));
            sub.setTranslationY(px(6));
            title.animate().alpha(1).translationY(0).setDuration(260).setInterpolator(new DecelerateInterpolator()).start();
            sub.animate().alpha(1).translationY(0).setDuration(320).setInterpolator(new DecelerateInterpolator()).start();
        }).start();
        sub.animate().alpha(0).setDuration(110).start();
    }

    private void setLook(Look l) {
        if (l == look) return;
        look = l;
        prefs.edit().putString("look", l == Look.COURIER ? "courier" : l == Look.IOS ? "ios" : "glow").apply();
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        applyLook(true);
    }

    private void applyLook(boolean animate) {
        boolean glow = glowish();
        style(segGlow, look == Look.GLOW);
        style(segCourier, look == Look.COURIER);
        style(segIos, look == Look.IOS);
        if (look != Look.IOS && iosView.isActive()) iosView.dismiss();
        // iOS: the home screen's own edge light, burst pulses and content warp are off entirely,
        // before and during a bump. The only glow is NameDropView's, which starts on the bump.
        boolean ios = look == Look.IOS;
        halo.setVisibility(ios ? GONE : VISIBLE);
        if (ios) {
            halo.setFrost(0f);
            View warped = (View) header.getParent();
            if (warped != null) warped.setRenderEffect(null);
        }
        View in = glow ? centerAvatar : courier, out = glow ? courier : centerAvatar;
        if (animate) {
            in.setAlpha(0);
            in.setScaleX(0.9f);
            in.setScaleY(0.9f);
            in.setVisibility(VISIBLE);
            in.animate().alpha(1).scaleX(1).scaleY(1).setDuration(320).setInterpolator(new OvershootInterpolator(1.4f)).start();
            out.animate().alpha(0).setDuration(160).withEndAction(() -> out.setVisibility(GONE)).start();
        } else {
            in.setVisibility(VISIBLE);
            out.setVisibility(GONE);
        }
        placeHalo();
    }

    private void placeHalo() {
        int[] me0 = new int[2], st = new int[2];
        getLocationInWindow(me0);
        stage.getLocationInWindow(st);
        float cx = st[0] - me0[0] + stage.getWidth() / 2f;
        float cy = st[1] - me0[1] + stage.getHeight() / 2f;
        halo.setEdgeMode(glowish());
        if (glowish()) {
            halo.setCenter(cx, cy, px(62) + px(10));
        } else {
            // A soft stage light behind Pip.
            float r = Math.min(stage.getWidth(), stage.getHeight()) * 0.42f;
            halo.setCenter(cx, cy + stage.getHeight() * 0.06f, r);
        }
    }

    private void refreshMyCard() {
        rowAvatar.setCard(me);
        centerAvatar.setCard(me);
        courier.setCards(me, null);
        if (me.isEmpty()) {
            rowName.setText("Set up your card");
            rowSub.setText("Name, phone, email");
        } else {
            rowName.setText(me.fullName());
            String line = me.subtitle();
            if (line.isEmpty()) line = !me.phone.isEmpty() ? me.phone : me.email;
            rowSub.setText(line.isEmpty() ? "Your contact card" : line);
        }
    }

    private ContactCard readLastCard() {
        try {
            File f = host.lastCardFile();
            return f == null ? null : ContactCard.parse(Files.readAllBytes(f.toPath()));
        } catch (Exception e) {
            return null;
        }
    }

    // ---- editor ------------------------------------------------------------------------------

    private void openEditor() {
        if (editor == null) buildEditor();
        draft = me.copy();
        fFirst.setText(draft.first);
        fLast.setText(draft.last);
        fPhone.setText(draft.phone);
        fEmail.setText(draft.email);
        fOrg.setText(draft.org);
        fTitle.setText(draft.title);
        editorAvatar.setCard(draftForPreview());
        refreshPhotoActions();
        // A lazily added overlay misses the window's initial inset dispatch: pad it directly.
        WindowInsets wi = getRootWindowInsets();
        if (wi != null) {
            Insets b = wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            editorCol.setPadding(0, b.top, 0, b.bottom);
        }
        editor.setVisibility(VISIBLE);
        editor.setTranslationY(getHeight());
        editor.animate().translationY(0).setDuration(340).setInterpolator(new DecelerateInterpolator(2f)).start();
    }

    private ContactCard draftForPreview() {
        if (draft == null) return me;
        ContactCard c = draft.copy();
        if (fFirst != null) {
            c.first = fFirst.getText().toString();
            c.last = fLast.getText().toString();
            c.org = fOrg.getText().toString();
        }
        return c;
    }

    private void refreshPhotoActions() {
        boolean has = draft != null && draft.photoJpeg != null;
        photoAction.setText(has ? "Change photo" : "Add photo");
        photoRemove.setVisibility(has ? VISIBLE : GONE);
    }

    private void closeEditor(boolean save) {
        InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
        imm.hideSoftInputFromWindow(editor.getWindowToken(), 0);
        if (save) {
            draft.first = fFirst.getText().toString().trim();
            draft.last = fLast.getText().toString().trim();
            draft.phone = fPhone.getText().toString().trim();
            draft.email = fEmail.getText().toString().trim();
            draft.org = fOrg.getText().toString().trim();
            draft.title = fTitle.getText().toString().trim();
            me = draft;
            me.save(act);
            host.cardChanged();
            refreshMyCard();
        }
        draft = null;
        editor.animate().translationY(getHeight()).setDuration(260).setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> editor.setVisibility(GONE)).start();
        render();
    }

    private void buildEditor() {
        Context a = act;
        editor = new FrameLayout(a);
        editor.setBackgroundColor(0xFF0B0B12);
        editor.setClickable(true);
        LinearLayout col = new LinearLayout(a);
        editorCol = col;
        col.setOrientation(LinearLayout.VERTICAL);
        col.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets b = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(0, b.top, 0, b.bottom);
            return ins;
        });
        editor.addView(col, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        FrameLayout bar = new FrameLayout(a);
        bar.setPadding(px(8), 0, px(8), 0);
        TextView cancel = text("Cancel", 16, FG2, 500);
        cancel.setPadding(px(12), px(12), px(12), px(12));
        cancel.setOnClickListener(v -> closeEditor(false));
        bar.addView(cancel, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL));
        bar.addView(text("My Card", 17, FG, 620), new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        TextView done = text("Done", 16, 0xFF8FD8FF, 650);
        done.setPadding(px(12), px(12), px(12), px(12));
        done.setOnClickListener(v -> {
            if (fFirst.getText().toString().trim().isEmpty() && fLast.getText().toString().trim().isEmpty()) {
                fFirst.setError("Add a name");
                fFirst.requestFocus();
                return;
            }
            closeEditor(true);
        });
        bar.addView(done, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL));
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(56)));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        LinearLayout form = new LinearLayout(a);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(px(24), px(8), px(24), px(32));
        sc.addView(form);
        col.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        editorAvatar = new AvatarView(a);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(px(104), px(104));
        alp.gravity = Gravity.CENTER_HORIZONTAL;
        alp.topMargin = px(12);
        form.addView(editorAvatar, alp);
        editorAvatar.setOnClickListener(v -> host.pickPhoto());
        LinearLayout pr = new LinearLayout(a);
        pr.setGravity(Gravity.CENTER);
        photoAction = text("Add photo", 14, 0xFF8FD8FF, 550);
        photoAction.setPadding(px(10), px(10), px(10), px(10));
        photoAction.setOnClickListener(v -> host.pickPhoto());
        photoRemove = text("Remove", 14, FG3, 500);
        photoRemove.setPadding(px(10), px(10), px(10), px(10));
        photoRemove.setOnClickListener(v -> {
            draft.photoJpeg = null;
            editorAvatar.setCard(draftForPreview());
            refreshPhotoActions();
        });
        pr.addView(photoAction);
        pr.addView(photoRemove);
        form.addView(pr, wrap());

        fFirst = field(form, "First name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        fLast = field(form, "Last name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        fPhone = field(form, "Phone", InputType.TYPE_CLASS_PHONE);
        fEmail = field(form, "Email", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        fOrg = field(form, "Company", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        fTitle = field(form, "Job title", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        TextView note = text("This is the card an iPhone receives when you NameDrop. Email is also used as your sharing handle.", 13, FG3, 400);
        note.setPadding(px(4), px(16), px(4), 0);
        form.addView(note, wrap());

        android.text.TextWatcher w = new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int af) { }
            public void onTextChanged(CharSequence s, int st, int b, int c) { }
            public void afterTextChanged(android.text.Editable e) {
                if (draft != null) editorAvatar.setCard(draftForPreview());
            }
        };
        fFirst.addTextChangedListener(w);
        fLast.addTextChangedListener(w);
        fOrg.addTextChangedListener(w);

        editor.setVisibility(GONE);
        addView(editor, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        editor.requestApplyInsets();
    }

    private EditText field(LinearLayout form, String label, int type) {
        TextView l = text(label.toUpperCase(), 11, FG3, 600);
        l.setLetterSpacing(0.08f);
        l.setPadding(px(4), px(18), 0, px(6));
        form.addView(l, wrap());
        EditText e = new EditText(act);
        e.setInputType(type);
        e.setTextColor(FG);
        e.setHintTextColor(0x40FFFFFF);
        e.setHint(label);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        e.setSingleLine(true);
        e.setBackground(round(0x14FFFFFF, px(14), 0x1AFFFFFF));
        e.setPadding(px(16), px(14), px(16), px(14));
        form.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    // ---- received sheet --------------------------------------------------------------------

    private void showSheet(ContactCard c) {
        if (sheet != null) removeView(sheet);
        Context a = act;
        sheet = new FrameLayout(a);
        sheet.setBackgroundColor(0x99000000);
        sheet.setOnClickListener(v -> hideSheet());
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setClickable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF15151D);
        bg.setCornerRadii(new float[]{px(32), px(32), px(32), px(32), 0, 0, 0, 0});
        card.setBackground(bg);
        card.setOnApplyWindowInsetsListener((v, ins) -> {
            Insets b = ins.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(px(24), px(14), px(24), b.bottom + px(20));
            return ins;
        });
        WindowInsets wi = getRootWindowInsets();
        int navB = wi == null ? 0 : wi.getInsets(WindowInsets.Type.systemBars()).bottom;
        card.setPadding(px(24), px(14), px(24), navB + px(20));
        View grab = new View(a);
        grab.setBackground(round(0x33FFFFFF, px(3), 0));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(px(40), px(5));
        glp.bottomMargin = px(18);
        card.addView(grab, glp);

        AvatarView av = new AvatarView(a);
        av.setCard(c);
        card.addView(av, new LinearLayout.LayoutParams(px(96), px(96)));
        TextView n = text(c.fullName().isEmpty() ? "New contact" : c.fullName(), 24, FG, 650);
        n.setGravity(Gravity.CENTER);
        n.setPadding(0, px(14), 0, 0);
        card.addView(n, wrap());
        if (!c.subtitle().isEmpty()) {
            TextView s = text(c.subtitle(), 15, FG2, 400);
            s.setGravity(Gravity.CENTER);
            s.setPadding(0, px(4), 0, 0);
            card.addView(s, wrap());
        }
        LinearLayout info = new LinearLayout(a);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setBackground(round(0x0FFFFFFF, px(18), 0));
        info.setPadding(px(16), px(4), px(16), px(4));
        if (!c.phone.isEmpty()) info.addView(infoRow("phone", c.phone));
        if (!c.email.isEmpty()) info.addView(infoRow("email", c.email));
        if (info.getChildCount() > 0) {
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ilp.topMargin = px(20);
            card.addView(info, ilp);
        }
        TextView save = text("Save to Contacts", 17, Color.BLACK, 620);
        save.setGravity(Gravity.CENTER);
        save.setBackground(round(0xFFFFFFFF, px(28), 0));
        save.setOnClickListener(v -> {
            saveToContacts(c);
            hideSheet();
        });
        pressable(save);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(56));
        slp.topMargin = px(24);
        card.addView(save, slp);
        TextView close = text("Done", 16, FG2, 500);
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> hideSheet());
        card.addView(close, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(48)));

        sheet.addView(card, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        addView(sheet, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        if (editor != null) editor.bringToFront();
        sheet.setAlpha(0);
        sheet.animate().alpha(1).setDuration(200).start();
        if (glowish()) {
            // Resolve out of the frost: scale up from slightly small while un-blurring.
            sheet.setBackgroundColor(0x40E8E6F2);
            card.setScaleX(0.9f);
            card.setScaleY(0.9f);
            card.setTranslationY(px(40));
            card.animate().scaleX(1f).scaleY(1f).translationY(0).setDuration(420)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(2f)).start();
            android.animation.ValueAnimator un = android.animation.ValueAnimator.ofFloat(36f, 0f);
            un.setDuration(380);
            un.addUpdateListener(an -> {
                float r = (float) an.getAnimatedValue();
                card.setRenderEffect(r < 0.5f ? null
                        : RenderEffect.createBlurEffect(r, r, Shader.TileMode.DECAL));
            });
            un.start();
        } else {
            card.setTranslationY(px(420));
            card.animate().translationY(0).setDuration(460).setInterpolator(new OvershootInterpolator(0.8f)).start();
        }
        sheet.requestApplyInsets();
    }

    private View infoRow(String label, String value) {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(0, px(10), 0, px(10));
        r.addView(text(label, 12, FG3, 500));
        r.addView(text(value, 16, 0xFF8FD8FF, 450));
        return r;
    }

    private void hideSheet() {
        if (sheet == null) return;
        halo.setFrost(0f);
        FrameLayout s = sheet;
        s.animate().alpha(0).setDuration(220).withEndAction(() -> {
            removeView(s);
            if (sheet == s) sheet = null;
        }).start();
    }

    private void saveToContacts(ContactCard c) {
        Intent i = new Intent(ContactsContract.Intents.Insert.ACTION);
        i.setType(ContactsContract.RawContacts.CONTENT_TYPE);
        i.putExtra(ContactsContract.Intents.Insert.NAME, c.fullName());
        if (!c.phone.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.PHONE, c.phone);
        if (!c.email.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.EMAIL, c.email);
        if (!c.org.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.COMPANY, c.org);
        if (!c.title.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.JOB_TITLE, c.title);
        if (c.photoJpeg != null) {
            ArrayList<ContentValues> data = new ArrayList<>();
            ContentValues p = new ContentValues();
            p.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE);
            p.put(ContactsContract.CommonDataKinds.Photo.PHOTO, c.photoJpeg);
            data.add(p);
            i.putParcelableArrayListExtra(ContactsContract.Intents.Insert.DATA, data);
        }
        try {
            act.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    // ---- little helpers --------------------------------------------------------------------

    private TextView segment(String label) {
        TextView t = text(label, 13, FG2, 600);
        t.setGravity(Gravity.CENTER);
        t.setPadding(px(14), px(6), px(14), px(6));
        return t;
    }

    private void style(TextView seg, boolean selected) {
        seg.setTextColor(selected ? Color.BLACK : FG2);
        seg.setBackground(selected ? round(0xFFFFFFFF, px(15), 0) : null);
    }

    private void shake(View v) {
        ValueAnimator va = ValueAnimator.ofFloat(0, 1);
        va.setDuration(520);
        va.addUpdateListener(an -> {
            float f = (float) an.getAnimatedValue();
            v.setTranslationX((float) (Math.sin(f * Math.PI * 7) * (1 - f) * px(12)));
        });
        va.start();
    }

    private void pressable(View v) {
        v.setOnTouchListener((view, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start();
            } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(160).start();
            }
            return false;
        });
    }

    private static String shorten(String s) {
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    private TextView text(String s, float sp, int color, int weight) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, weight, false));
        return t;
    }

    private static GradientDrawable round(int color, float radius, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        if (strokeColor != 0) g.setStroke(1, strokeColor);
        return g;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int px(float d) {
        return Math.round(d * dp);
    }
}
