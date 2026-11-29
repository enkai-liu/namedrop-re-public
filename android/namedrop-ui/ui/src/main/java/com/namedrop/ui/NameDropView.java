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
    private static final float SWAP_S = 0.22f;

    private final Backdrop backdrop;
    private final ContactCardView card;
    private final NameDropFeedback feedback;
    private Listener listener;

    private boolean active;
    private boolean handshake;
    private long tBump = -1, tPop = -1, tDismiss = -1, tSwap = -1;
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
                    default: listener.onDone(); break;
                }
            }

            @Override
            public void onSecondary() {
                if (listener != null) listener.onReceiveOnly();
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
        backdrop.setStill(still);
        current = mine;
        card.show(mine, ContactCardView.Mode.PROMPT, null);
        card.setAlpha(0f);
        handshake = false;
        tBump = SystemClock.uptimeMillis();
        tPop = tDismiss = tSwap = -1;
        setVisibility(VISIBLE);
        feedback.charge();
        if (!active) {
            active = true;
            postOnAnimation(tick);
        }
    }

    @Override
    public void onHandshakeComplete() {
        handshake = true; // the pop itself is started from frame(), once the charge has had its minimum
    }

    @Override
    public void onWaiting() {
        if (active) card.show(current, ContactCardView.Mode.WAITING, null);
    }

    @Override
    public void onCardReceived(ContactCard theirs) {
        swapTo(theirs, ContactCardView.Mode.RECEIVED, null);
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

        if (handshake && tPop < 0 && tc >= chargeS) {
            tPop = now;
            feedback.pop();
        }
        float tp = tPop < 0 ? -1f : (now - tPop) / 1000f;

        // --- charge ---
        float charge = ease(clamp01(tc / chargeS));
        float blur = charge;
        float dim = 0.22f * charge;
        // The top glow is there from the first frame and builds steadily (recording: visible at
        // +0.1 s), so it rises fast and keeps going rather than easing in.
        float glow = 0.75f * easeOut(clamp01(tc / chargeS));
        float domeR = 0f, domeA = 0f, push = 0f, ringR = 0f, ringA = 0f;

        // --- the rising glow: bottom edge -> top edge over the charge, then waits there for the
        // handshake (breathing a little) and is swallowed by the pop ---
        // Recording: a small warm smudge about a quarter of the way up, widening as it climbs,
        // merging into the top glow just before the pop.
        float rp = clamp01(tc / chargeS);
        float riseY = lerp(h * 0.76f, h * 0.02f, rp * (0.85f + 0.15f * rp));
        float riseW = lerp(w * 0.16f, w * 0.80f, easeOut(rp));
        float riseH = lerp(h * 0.045f, h * 0.24f, easeOut(rp));
        float riseA = 0.9f * step(tc, 0f, 0.25f);
        if (rp >= 1f && tPop < 0) riseA *= 0.85f + 0.15f * (float) Math.sin((tc - chargeS) * 6.0);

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
            float g = ease(clamp01((now - tDismiss) / 1000f / DISMISS_S));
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
            if (b == null) {
                still = blurA = blurB = null;
            } else {
                // A software copy: the caller may hand us a hardware bitmap, which cannot be rescaled.
                still = b.copy(Bitmap.Config.ARGB_8888, false);
                blurA = shrink(still, 3);   // 1/8  : the soft charge blur
                blurB = shrink(blurA, 2);   // 1/32 : the heavy blur behind the card
            }
            bound = false;
            invalidate();
        }

        void set(float blur, float dim, float glow, float domeR, float domeA, float push,
                float ringR, float ringA, float riseY, float riseA, float riseW, float riseH) {
            dimFallback = dim;
            if (shader != null) {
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
            if (still == null || w == 0 || h == 0) return;
            if (shader == null) {
                c.save();
                c.scale(w / (float) still.getWidth(), h / (float) still.getHeight());
                c.drawBitmap(still, 0, 0, plain);
                c.restore();
                c.drawColor(((int) (dimFallback * 255) << 24));
                return;
            }
            if (!bound) {
                shader.setInputShader("uSharp", fill(still, w, h));
                shader.setInputShader("uBlurA", fill(blurA, w, h));
                shader.setInputShader("uBlurB", fill(blurB, w, h));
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
