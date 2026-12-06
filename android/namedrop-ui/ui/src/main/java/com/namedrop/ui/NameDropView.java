package com.namedrop.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.FrameLayout;

/**
 * The NameDrop overlay: a distorted still of the screen with the contact card on top.
 *
 * Host-agnostic on purpose. Put it full-size in an Activity (the demo does) or in an overlay window;
 * it draws nothing and intercepts no touches until {@link #onBumpStarted}.
 *
 * Everything on screen is a pure function of "seconds since the bump / the pop / the dismiss"
 * ({@link #frame}), so tuning the look means editing the numbers in that one method.
 */
public final class NameDropView extends FrameLayout implements NameDropUi {
    private static final String TAG = "NameDropUi";

    // ---- timing, in seconds. Measured from the reference recordings. ----
    /**
     * Charge: blur and the top glow build while a warm glow climbs from the bottom edge. The pop
     * fires when that glow reaches the top, never earlier, even if the handshake is already done.
     * Slowed from 1.30 s to read closer to the recording on the Pixel (2026-11-25).
     */
    public static final float CHARGE_S = 1.80f;
    /** Kept for API compatibility: the pop now always waits for the full charge (the rise). */
    public static final float MIN_CHARGE_S = CHARGE_S;

    /** The charge this view actually runs; {@link #CHARGE_S} unless {@link #setChargeSeconds} changed it. */
    private float chargeS = CHARGE_S;

    /**
     * Override the charge length. The 1.8 s default matches the reference recording, where the charge
     * starts as the phones approach. A host that only learns of the bump at the NFC SELECT starts late,
     * and a real handshake then finishes about 1.0 s later; a full 1.8 s charge would pop about a
     * second after the iPhone does (namedrop-card, 2026-11-28). Clamped to 0.4–3 s.
     */
    public void setChargeSeconds(float s) {
        chargeS = Math.max(0.4f, Math.min(3f, s));
    }
    /** Card starts to emerge this long after the pop... */
    public static final float CARD_DELAY_S = 0.28f;
    /** ...and takes this long to reach full size. */
    public static final float CARD_GROW_S = 0.48f;
    public static final float DISMISS_S = 0.35f;
    /**
     * A bump that never became NameDrop (the iPhone read us as a tag, or walked away): as on the
     * iPhone, the glow rises partway and then sinks back. It holds at least this long from the bump
     * before sinking, so a ~70 ms tag read is still visible...
     */
    public static final float FIZZLE_MIN_S = 0.50f;
    /** ...and sinks back over this long. */
    public static final float FIZZLE_FALL_S = 0.60f;
    private static final float SWAP_S = 0.22f;

    private final Backdrop backdrop;
    private final ContactCardView card;
    private final NameDropFeedback feedback;
    private Listener listener;

    private boolean active;
    private boolean handshake;
    private long tBump = -1, tPop = -1, tDismiss = -1, tSwap = -1;
    /**
     * The bump so far is only a tag read: the glow holds (breathing) at TENTATIVE_P instead of building to
     * the pop, until onBumpContinued (it is NameDrop) or onBumpFizzled (it is not).
     */
    private boolean tentative;
    /** onBumpFizzled() was called: sink back once FIZZLE_MIN_S has passed. */
    private boolean fizzle;
    /** The current dismiss is a fizzle (slower fall, and a new bump may still catch it). */
    private boolean fizzling;
    private ContactCard pendingCard;
    private ContactCardView.Mode pendingMode;
    private String pendingMessage;
    private boolean swapped;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            frame();
            if (active) postOnAnimation(this);
        }
    };

    public NameDropView(Context context) {
        super(context);
        backdrop = new Backdrop(context);
        card = new ContactCardView(context);
        addView(backdrop, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        addView(card, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        feedback = new NameDropFeedback(context);
        card.setTaps(new ContactCardView.Taps() {
            @Override
            public void onPrimary() {
                if (listener == null) return;
                switch (card.mode()) {
                    case PROMPT: listener.onShare(); break;
                    case WAITING: listener.onCancel(); break;
                    case RECEIVED: listener.onSave(); break;
                    default: listener.onDone(); break;
                }
            }

            @Override
            public void onSecondary() {
                if (listener == null) return;
                if (card.mode() == ContactCardView.Mode.RECEIVED) listener.onDone();
                else listener.onReceiveOnly();
            }
        });
        setVisibility(INVISIBLE);
    }

    /** Sound / haptic switches live here: {@code view.feedback().soundEnabled = false}. */
    public NameDropFeedback feedback() {
        return feedback;
    }

    public boolean isActive() {
        return active;
    }

    // ------------------------------------------------------------------ NameDropUi

    @Override
    public void setListener(Listener l) {
        listener = l;
    }

    @Override
    public void onBumpStarted(Bitmap still, ContactCard mine) {
        onBumpStarted(still, mine, SystemClock.uptimeMillis());
    }

    /**
     * As {@link #onBumpStarted(Bitmap, ContactCard)}, with the charge clock started at
     * {@code startedAtUptimeMs} (SystemClock.uptimeMillis()) instead of now. The host learns of a
     * bump after the other phone has already begun to glow; back-dating opens the charge partway,
     * in step with it. Clamped to at most half the charge in the past.
     */
    public void onBumpStarted(Bitmap still, ContactCard mine, long startedAtUptimeMs) {
        onBumpStarted(still, mine, startedAtUptimeMs, false);
    }

    /**
     * {@code tentative}: the host is not yet sure this is NameDrop (an iPhone read us as a tag, and
     * may still send the boop in a later activation). The glow rises to {@link #TENTATIVE_P} and
     * breathes there, so repeated tag reads read as one live glow, not a string of partial ones.
     */
    public void onBumpStarted(Bitmap still, ContactCard mine, long startedAtUptimeMs, boolean tentative) {
        long now = SystemClock.uptimeMillis();
        long earliest = now - (long) (chargeS * 500f);
        startedAtUptimeMs = Math.max(earliest, Math.min(now, startedAtUptimeMs));
        backdrop.setStill(still);
        current = mine;
        card.show(mine, ContactCardView.Mode.PROMPT, null);
        card.setAlpha(0f);
        handshake = false;
        tBump = startedAtUptimeMs;
        tPop = tDismiss = tSwap = tHs = -1;
        fizzle = fizzling = false;
        this.tentative = tentative;
        aim(tBump, 0f, tBump + (long) (chargeS * 1000f));
        Log.i(TAG, "glow bump start" + (tentative ? " (tag read: hold)" : "") + ", clock back-dated "
                + (now - tBump) + " ms");
        setVisibility(VISIBLE);
        feedback.charge();
        if (!active) {
            active = true;
            postOnAnimation(tick);
        }
    }

    /**
     * The bump did not turn into NameDrop: let the glow stand for at least {@link #FIZZLE_MIN_S},
     * then sink back and disappear (onDismissed follows). No-op once the pop has happened.
     */
    /**
     * The window behind can be blurred by the system compositor (Android 12+ "blur behind"); the
     * host that owns the window implements this. blur: 0 sharp .. 1 soft .. 2 heavy, for the live part
     * only (0 once the still covers the screen). opaque: the still now covers everything.
     */
    public interface BlurBehind {
        void set(float blur, boolean opaque);
    }

    public void setBlurBehind(BlurBehind b) {
        backdrop.blurBehind = b;
    }

    /**
     * Start with {@code still == null} when no still is ready: the glow runs live over whatever is
     * behind the view (translucent), and this fades the still in when it lands.
     */
    public void updateStill(Bitmap still) {
        backdrop.fadeInStill(still);
    }

    @Override
    public void onBumpFizzled() {
        if (!active || tPop >= 0 || handshake) return;
        fizzle = true;
    }

    /**
     * The bump that was held (tag reads) or fizzling became NameDrop after all: carry on climbing
     * from what is on screen now, aimed {@link #chargeS} ahead until the host says better.
     */
    @Override
    public void onBumpContinued() {
        if (!active || tPop >= 0) return;
        long now = SystemClock.uptimeMillis();
        if (!tentative && !(fizzling && tDismiss >= 0)) return;
        float p = shownProgress(now);
        if (fizzling && tDismiss >= 0) {
            p *= 1f - ease(clamp01((now - tDismiss) / 1000f / FIZZLE_FALL_S));   // what the fade shows
            tDismiss = -1;
            feedback.charge();
        }
        fizzle = fizzling = false;
        tentative = false;
        aim(now, p, now + (long) (chargeS * 1000f * (1f - p)));
        Log.i(TAG, "glow continued from p=" + String.format(java.util.Locale.ROOT, "%.2f", p));
    }

    /**
     * The host's best estimate of when the handshake will land (SystemClock.uptimeMillis()). The
     * climb re-aims from where it stands now so it arrives just under the top at that moment,
     * moving the whole time. namedrop-card calls this at the SNAP redirect, ~1 s before the resume.
     */
    public void expectHandshakeAt(long atUptimeMs) {
        if (!active || tPop >= 0 || handshake || tentative || (fizzling && tDismiss >= 0)) return;
        long now = SystemClock.uptimeMillis();
        float p = preProgress(now);
        aim(now, p, Math.max(now + 150, atUptimeMs));
        Log.i(TAG, "glow aimed: p=" + String.format(java.util.Locale.ROOT, "%.2f", p) + " now, "
                + AIM_P + " in " + (tAim - now) + " ms");
    }

    @Override
    public void onHandshakeComplete() {
        fizzle = false;
        if (fizzling && tDismiss >= 0) return;   // already sinking: too late for this bump
        if (handshake) return;
        long now = SystemClock.uptimeMillis();
        pHs = tentative ? TENTATIVE_P : preProgress(now);
        tentative = false;
        handshake = true;
        // From here the glow finishes its climb at full speed and pops on reaching the top (frame()).
        tHs = now;
        Log.i(TAG, "glow handshake at p=" + String.format(java.util.Locale.ROOT, "%.2f", pHs) + ", "
                + (now - tAim) + " ms vs aim (+ = late), " + (now - tBump) + " ms after bump");
    }

    // ---- the climb: 0 at the bump, 1 at the top (the pop) ----
    /**
     * Before the handshake the glow climbs in a straight line from an anchor (tA, pA) to AIM_P at
     * the expected handshake time tAim, then creeps toward CREEP_P if the handshake is late. It never
     * reaches the top on its own: a glow parked at the top until the handshake popped late
     * (user, 2026-11-29), and so did one that slowed hard near the top (it looked stuck).
     */
    private static final float AIM_P = 0.90f, CREEP_P = 0.97f, CREEP_S = 0.8f;
    /** Where a tag-read glow holds, and how much it breathes there. */
    private static final float TENTATIVE_P = 0.40f, BREATHE = 0.10f;
    /** After the handshake: the rest of the climb takes this long at most, and at least. */
    private static final float FINISH_MAX_S = 0.25f, FINISH_MIN_S = 0.08f;

    private long tA, tAim;
    private float pA;
    /** When the handshake landed, and how far up the glow was then. */
    private long tHs = -1;
    private float pHs;
    /** The level a fizzle sinks from. */
    private float pTurn;

    private void aim(long fromT, float fromP, long atT) {
        tA = fromT;
        pA = Math.min(fromP, AIM_P);
        tAim = Math.max(fromT + 1, atT);
    }

    private float preProgress(long now) {
        if (now <= tAim) return pA + (AIM_P - pA) * clamp01((now - tA) / (float) (tAim - tA));
        return AIM_P + (CREEP_P - AIM_P) * (1f - (float) Math.exp(-(now - tAim) / 1000f / CREEP_S));
    }

    /** What the glow shows now, before any fizzle fade is applied. */
    private float shownProgress(long now) {
        // A fizzle holds its level; the dismiss fade in frame() takes it down.
        if (fizzling && tDismiss >= 0) return pTurn;
        if (handshake && tHs >= 0) {
            float finish = Math.max(FINISH_MIN_S, Math.min(FINISH_MAX_S, (1f - pHs) * chargeS));
            return Math.min(1f, pHs + (1f - pHs) * ((now - tHs) / 1000f / finish));
        }
        float p = preProgress(now);
        if (tentative && p >= TENTATIVE_P) {
            // Held on tag reads: breathe gently around the hold level so it never looks frozen.
            float t = (now - tBump) / 1000f;
            p = TENTATIVE_P * (1f - BREATHE * 0.5f * (1f - (float) Math.cos(t * 2.0 * Math.PI / 1.4)));
        }
        return Math.min(p, tentative ? TENTATIVE_P : 1f);
    }

    @Override
    public void onWaiting() {
        if (active) card.show(current, ContactCardView.Mode.WAITING, null);
    }

    @Override
    public void onCardReceived(ContactCard theirs) {
        swapTo(theirs, ContactCardView.Mode.RECEIVED, null);
    }

    /**
     * The exchange ended without a card to show (the other phone chose Receive Only): our card stays
     * up with {@code message} and Done. Unlike onFailed, no cancel feedback.
     */
    public void onFinished(String message) {
        if (!active) return;
        card.show(current, ContactCardView.Mode.MESSAGE, message);
    }

    @Override
    public void onFailed(String message) {
        if (!active) return;
        if (tPop < 0) { // never got as far as the card: nothing to show a message on
            feedback.cancel();
            dismiss();
            return;
        }
        card.show(current, ContactCardView.Mode.MESSAGE, message == null ? "Sharing Cancelled" : message);
    }

    @Override
    public void dismiss() {
        if (active && tDismiss < 0) tDismiss = SystemClock.uptimeMillis();
    }

    // ------------------------------------------------------------------ internals

    /** The card currently on the poster, so mode changes keep its name and photo. */
    private ContactCard current;

    private void swapTo(ContactCard c, ContactCardView.Mode m, String msg) {
        if (!active) return;
        pendingCard = c;
        pendingMode = m;
        pendingMessage = msg;
        swapped = false;
        tSwap = SystemClock.uptimeMillis();
    }

    /** Computes every animated value for "now" and pushes it to the two child views. */
    private void frame() {
        long now = SystemClock.uptimeMillis();
        float w = getWidth(), h = getHeight();
        float tc = (now - tBump) / 1000f;

        if (fizzle && tPop < 0 && tDismiss < 0 && tc >= FIZZLE_MIN_S) {
            fizzle = false;
            pTurn = shownProgress(now);
            Log.i(TAG, "glow fizzle (no NameDrop) at p=" + String.format(java.util.Locale.ROOT, "%.2f", pTurn));
            fizzling = true;
            tDismiss = now;
            tentative = false;
            feedback.cancel();
        }
        float pr = shownProgress(now);
        if (handshake && tPop < 0 && tDismiss < 0 && pr >= 1f) {
            tPop = now;
            feedback.pop();
            Log.i(TAG, "glow pop " + (now - tHs) + " ms after the handshake");
        }
        float tp = tPop < 0 ? -1f : (now - tPop) / 1000f;

        // --- charge ---
        float charge = ease(pr);
        float blur = charge;
        float dim = 0.22f * charge;
        // The top glow is there from the first frame and builds steadily (recording: visible at
        // +0.1 s), so it rises fast and keeps going rather than easing in.
        float glow = 0.75f * easeOut(pr);
        float domeR = 0f, domeA = 0f, push = 0f, ringR = 0f, ringA = 0f;

        // --- the rising glow: bottom edge -> top edge over the charge, then waits there for the
        // handshake (breathing a little) and is swallowed by the pop ---
        // Recording: a small warm smudge about a quarter of the way up, widening as it climbs,
        // merging into the top glow just before the pop.
        float rp = pr;
        float riseY = lerp(h * 0.76f, h * 0.02f, rp * (0.85f + 0.15f * rp));
        float riseW = lerp(w * 0.16f, w * 0.80f, easeOut(rp));
        float riseH = lerp(h * 0.045f, h * 0.24f, easeOut(rp));
        float riseA = 0.9f * step(tc, 0f, 0.25f);
        // Late handshake, creeping just under the top: breathe a little.
        if (!handshake && !tentative && tPop < 0 && now > tAim)
            riseA *= 0.85f + 0.15f * (float) Math.sin((now - tAim) / 1000f * 6.0);

        // --- pop ---
        if (tp >= 0f) {
            blur = lerp(lerp(blur, 0.5f, step(tp, 0f, 0.12f)), 2f, step(tp, 0.25f, 0.60f));
            dim = lerp(dim, 0.50f, step(tp, 0.25f, 0.60f));
            glow = lerp(glow, 1f, step(tp, 0f, 0.10f)) * (1f - step(tp, 0.15f, 0.45f));
            float domeMax = 0.36f * w;
            domeR = domeMax * easeOut(step(tp, 0f, 0.13f));
            domeA = step(tp, 0f, 0.04f) * (1f - step(tp, 0.12f, 0.30f));
            push = step(tp, 0f, 0.13f) * (1f - step(tp, 0.13f, 0.32f));
            ringR = domeMax * 0.8f + (0.95f * h - domeMax * 0.8f) * easeOut(step(tp, 0.10f, 0.62f));
            ringA = step(tp, 0.08f, 0.14f) * (1f - step(tp, 0.32f, 0.60f));
            riseA *= 1f - step(tp, 0f, 0.15f);
        }

        // --- card: grows out of the top edge, sharpening as it comes ---
        float cardAlpha = 0f, cardScale = 1f, cardBlur = 0f;
        if (tp >= CARD_DELAY_S) {
            float u = clamp01((tp - CARD_DELAY_S) / CARD_GROW_S);
            // Smooth start and a long settle: the old cubic ease-out leapt in its first frames,
            // and the 0.1 s fade made the card appear to snap in.
            float g = easeInOutOut(u);
            cardScale = lerp(0.30f, 1f, g);
            cardAlpha = ease(clamp01(u / 0.45f));
            cardBlur = (1f - ease(u)) * 0.045f * w;
        }

        // --- poster swap (our card out, theirs in) ---
        if (tSwap >= 0) {
            float ts = (now - tSwap) / 1000f;
            if (ts < SWAP_S) {
                float o = ease(ts / SWAP_S);
                cardScale *= lerp(1f, 0.82f, o);
                cardAlpha *= 1f - o;
                cardBlur += o * 0.03f * w;
            } else {
                if (!swapped) {
                    swapped = true;
                    current = pendingCard;
                    card.show(pendingCard, pendingMode, pendingMessage);
                }
                float i = easeOut(clamp01((ts - SWAP_S) / (SWAP_S * 1.4f)));
                cardScale *= lerp(0.82f, 1f, i);
                cardAlpha *= i;
                cardBlur += (1f - i) * 0.03f * w;
                if (i >= 1f) tSwap = -1;
            }
        }

        // --- dismiss: everything back to the untouched still, then gone ---
        if (tDismiss >= 0) {
            float g = ease(clamp01((now - tDismiss) / 1000f / (fizzling ? FIZZLE_FALL_S : DISMISS_S)));
            float k = 1f - g;
            blur *= k;
            dim *= k;
            glow *= k;
            domeA *= k;
            ringA *= k;
            riseA *= k;
            push *= k;
            cardAlpha *= k;
            cardScale *= lerp(1f, 0.92f, g);
            if (g >= 1f) {
                finish();
                return;
            }
        }

        backdrop.set(blur, dim, glow, domeR, domeA, push, ringR, ringA, riseY, riseA, riseW, riseH);
        card.setPivotX(w / 2f);
        card.setPivotY(0f);
        card.setScaleX(cardScale);
        card.setScaleY(cardScale);
        card.setAlpha(cardAlpha);
        // Rebuild the blur only when it changes visibly: a new RenderEffect every frame re-renders
        // the whole card offscreen and drops frames right when the card is growing.
        float b = cardBlur > 0.5f ? Math.round(cardBlur * 2f) / 2f : 0f;
        if (b != lastCardBlur) {
            lastCardBlur = b;
            card.setRenderEffect(b > 0f ? RenderEffect.createBlurEffect(b, b, Shader.TileMode.DECAL) : null);
        }
    }

    private float lastCardBlur = -1f;

    private void finish() {
        active = false;
        fizzle = fizzling = false;
        feedback.cancel();
        setVisibility(INVISIBLE);
        card.setRenderEffect(null);
        lastCardBlur = -1f;
        backdrop.setStill(null);
        Listener l = listener;
        if (l != null) l.onDismissed();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        active = false;
        feedback.cancel();
    }

    // ---- small maths helpers ----
    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** 0 before {@code a}, 1 after {@code b}, smooth in between. */
    private static float step(float x, float a, float b) {
        return ease(clamp01((x - a) / (b - a)));
    }

    private static float ease(float t) {
        return t * t * (3f - 2f * t);
    }

    /** Gentle start, quick middle, long settle (cubic-bezier-like 0.3, 0, 0.1, 1). */
    private static float easeInOutOut(float t) {
        float s = t * t * (3f - 2f * t);           // smoothstep: soft first frames
        return lerp(s, easeOut(t), 0.6f);          // mostly ease-out for the settle
    }

    private static float easeOut(float t) {
        float u = 1f - t;
        return 1f - u * u * u;
    }

    // ------------------------------------------------------------------ backdrop

    /** Draws the still through the shader. Falls back to a plain dimmed image if AGSL fails to build. */
    private static final class Backdrop extends View {
        private final Paint paint = new Paint();
        private final Paint plain = new Paint(Paint.FILTER_BITMAP_FLAG);
        private RuntimeShader shader;
        private Bitmap still, blurA, blurB;
        private boolean bound;
        private float dimFallback;
        /** 0 = no still yet (live: light + dim over the screen behind), 1 = the still, opaque. */
        private float have = 1f;
        private long fadeStart = -1;
        private float lastBlur;
        private static final long FADE_MS = 220;
        /** Bound while there is no still yet: the shader's inputs must exist. */
        private static final Bitmap EMPTY = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        BlurBehind blurBehind;

        Backdrop(Context c) {
            super(c);
            try {
                shader = new RuntimeShader(NameDropShader.SRC);
                paint.setShader(shader);
            } catch (RuntimeException e) {
                Log.e(TAG, "AGSL shader did not compile; drawing without the effect", e);
                shader = null;
            }
        }

        void setStill(Bitmap b) {
            fadeStart = -1;
            if (b == null) {
                still = blurA = blurB = null;
                have = 0f;
            } else {
                have = 1f;
                // A software copy: the caller may hand us a hardware bitmap, which cannot be rescaled.
                still = b.copy(Bitmap.Config.ARGB_8888, false);
                blurA = shrink(still, 3);   // 1/8  : the soft charge blur
                blurB = shrink(blurA, 2);   // 1/32 : the heavy blur behind the card
            }
            bound = false;
            invalidate();
        }

        /** The still arrived after the glow started live: fade it in over FADE_MS. */
        void fadeInStill(Bitmap b) {
            if (b == null || still != null) return;
            setStill(b);
            have = 0f;
            fadeStart = SystemClock.uptimeMillis();
        }

        void set(float blur, float dim, float glow, float domeR, float domeA, float push,
                float ringR, float ringA, float riseY, float riseA, float riseW, float riseH) {
            dimFallback = dim;
            lastBlur = blur;
            if (fadeStart >= 0) {
                have = Math.min(1f, (SystemClock.uptimeMillis() - fadeStart) / (float) FADE_MS);
                if (have >= 1f) fadeStart = -1;
            }
            if (blurBehind != null) blurBehind.set(still == null ? blur : blur * (1f - have), have >= 1f);
            if (shader != null) {
                shader.setFloatUniform("uHave", have);
                shader.setFloatUniform("uBlur", blur);
                shader.setFloatUniform("uDim", dim);
                shader.setFloatUniform("uGlow", glow);
                shader.setFloatUniform("uDomeR", domeR);
                shader.setFloatUniform("uDomeA", domeA);
                shader.setFloatUniform("uPush", push);
                shader.setFloatUniform("uRingR", ringR);
                shader.setFloatUniform("uRingA", ringA);
                shader.setFloatUniform("uRiseY", riseY);
                shader.setFloatUniform("uRiseA", riseA);
                shader.setFloatUniform("uRiseW", riseW);
                shader.setFloatUniform("uRiseH", riseH);
            }
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            bound = false;
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w == 0 || h == 0) return;
            if (still == null && shader == null) {
                c.drawColor(((int) (dimFallback * 255) << 24));   // no effect, no still: just the dim
                return;
            }
            if (shader == null) {
                c.save();
                c.scale(w / (float) still.getWidth(), h / (float) still.getHeight());
                c.drawBitmap(still, 0, 0, plain);
                c.restore();
                c.drawColor(((int) (dimFallback * 255) << 24));
                return;
            }
            if (!bound) {
                shader.setInputShader("uSharp", fill(still != null ? still : EMPTY, w, h));
                shader.setInputShader("uBlurA", fill(blurA != null ? blurA : EMPTY, w, h));
                shader.setInputShader("uBlurB", fill(blurB != null ? blurB : EMPTY, w, h));
                shader.setFloatUniform("uRes", w, h);
                // The glow comes from the top edge, centre: where the other phone is.
                shader.setFloatUniform("uOrigin", w / 2f, -0.02f * h);
                bound = true;
            }
            c.drawPaint(paint);
        }

        /** A shader that stretches {@code b} over the whole view, smoothly filtered. */
        private static BitmapShader fill(Bitmap b, int w, int h) {
            BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            Matrix m = new Matrix();
            m.setScale(w / (float) b.getWidth(), h / (float) b.getHeight());
            s.setLocalMatrix(m);
            return s;
        }

        /** Halving repeatedly with filtering is a cheap, good-enough blur once stretched back up. */
        private static Bitmap shrink(Bitmap b, int halvings) {
            for (int i = 0; i < halvings; i++) {
                b = Bitmap.createScaledBitmap(b, Math.max(1, b.getWidth() / 2),
                        Math.max(1, b.getHeight() / 2), true);
            }
            return b;
        }
    }
}
