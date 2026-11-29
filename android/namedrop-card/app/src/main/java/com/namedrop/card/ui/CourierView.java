package com.namedrop.card.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

import java.util.Random;

/**
 * "Pip", the courier: a small blob who physically hands your card over and catches theirs.
 *
 *   OFF        dozing, card tucked against its belly
 *   READY      card held up, a little hop on every real ECP burst ({@link #pulse})
 *   SESSION    an iPhone is in the ISO-DEP session: eyes wide, card raised overhead, trembling
 *   EXCHANGING the QUIC peer connected: it throws your card up and off the screen, then waits
 *   SUCCESS    their card drops in from above; caught, a jump, sparkles
 *   FAIL       the card comes back down, bonks it on the head and lands on the floor; sweat drop
 *
 * All Canvas, no assets. Layout units are a 300-wide virtual box scaled to the view.
 */
public final class CourierView extends View {
    public enum Mode { OFF, READY, SESSION, EXCHANGING, SUCCESS, FAIL }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();
    private final Random rnd = new Random();
    private final long t0 = SystemClock.uptimeMillis();

    private Mode mode = Mode.OFF;
    private long modeAt = t0, hopAt = -10_000, last = t0;
    private boolean running;

    private String myInitials = "", theirInitials = "";
    private int myColor = 0xFF86A8E7, theirColor = 0xFFFF8A65;

    // Card state (virtual units, origin = character centre).
    private float cardX, cardY = 40, cardRot;
    private float failX0, failY0, failVx, failVy, failRot;
    private boolean failFlying;

    // Sparkles.
    private final float[] sx = new float[14], sy = new float[14], svx = new float[14], svy = new float[14];
    private long sparkAt = -10_000;

    public CourierView(Context c) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(Color.WHITE);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, 700, false));
    }

    public void setCards(ContactCard mine, ContactCard theirs) {
        if (mine != null) {
            myInitials = mine.initials();
            myColor = colorFor(mine.fullName());
        }
        if (theirs != null) {
            theirInitials = theirs.initials();
            theirColor = colorFor(theirs.fullName());
        }
    }

    private static int colorFor(String s) {
        int[] c = {0xFF7F7FD5, 0xFFF06292, 0xFF4DD0E1, 0xFF26A69A, 0xFFBA68C8, 0xFFFF7043, 0xFF5C6BC0, 0xFF8D6E63};
        return c[Math.floorMod(s.hashCode(), c.length)];
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode m) {
        if (m == mode) return;
        long now = SystemClock.uptimeMillis();
        if (m == Mode.FAIL) {
            // Wherever the card is right now, it falls from there. Thrown away? It comes back down.
            failX0 = mode == Mode.EXCHANGING ? 0 : cardX;
            failY0 = mode == Mode.EXCHANGING ? -420 : cardY;
            failVx = 55 + rnd.nextFloat() * 25;
            failVy = mode == Mode.EXCHANGING ? 120 : -60;
            failRot = cardRot;
            failFlying = true;
        }
        if (m == Mode.SUCCESS) burst();
        mode = m;
        modeAt = now;
    }

    public void pulse() {
        if (mode == Mode.READY) hopAt = SystemClock.uptimeMillis();
    }

    private void burst() {
        sparkAt = SystemClock.uptimeMillis();
        for (int i = 0; i < sx.length; i++) {
            double a = Math.PI * 2 * i / sx.length + rnd.nextFloat() * 0.4;
            float sp = 120 + rnd.nextFloat() * 110;
            sx[i] = 0;
            sy[i] = -70;
            svx[i] = (float) Math.cos(a) * sp;
            svy[i] = (float) Math.sin(a) * sp - 60;
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int v) {
        super.onWindowVisibilityChanged(v);
        running = v == VISIBLE;
        if (running) invalidate();
    }

    private static float ease(float x) {
        x = Math.max(0, Math.min(1, x));
        return x * x * (3 - 2 * x);
    }

    private static float backOut(float x) {
        x = Math.max(0, Math.min(1, x));
        float c = 1.7f;
        return 1 + (c + 1) * (float) Math.pow(x - 1, 3) + c * (float) Math.pow(x - 1, 2);
    }

    @Override
    protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float t = (now - t0) / 1000f;
        float tp = (now - modeAt) / 1000f;
        float dt = Math.min(0.05f, (now - last) / 1000f);
        last = now;

        float W = getWidth(), H = getHeight();
        float s = Math.min(W / 300f, H / 330f);
        c.save();
        c.translate(W / 2f, H * 0.64f);
        c.scale(s, s);

        // ---- body motion -------------------------------------------------------------------
        float bob = (float) Math.sin(t * 2.2) * 3;
        float jump = 0, squash = 0, lean = 0, shake = 0;
        float lookX = 0, lookY = -4, eyeOpen = 1;
        int face = 0; // 0 smile, 1 'o', 2 happy, 3 frown, 4 sleepy
        float armsUp = 0; // 0 = card at belly, 1 = overhead

        float hop = (now - hopAt) / 1000f;
        if (hop < 0.45f) {
            float k = hop / 0.45f;
            jump = (float) Math.sin(k * Math.PI) * 14;
            squash = (float) Math.sin(k * Math.PI * 2) * 0.05f;
        }

        switch (mode) {
            case OFF:
                bob *= 0.5f;
                eyeOpen = 0.35f;
                face = 4;
                lookY = 4;
                armsUp = 0;
                break;
            case READY:
                armsUp = 0.35f;
                lookX = (float) Math.sin(t * 0.7) * 3;
                break;
            case SESSION:
                armsUp = 1;
                face = 1;
                lookY = -7;
                eyeOpen = 1.15f;
                shake = (float) Math.sin(t * 40) * 1.5f;
                break;
            case EXCHANGING:
                armsUp = 1;
                face = tp < 0.9f ? 1 : 0;
                lookY = -8;
                // Tap a foot while waiting.
                if (tp > 1.2f) lean = (float) Math.sin(tp * 6) * 2;
                break;
            case SUCCESS: {
                face = 2;
                float k = tp / 0.7f;
                if (tp > 0.9f && tp < 1.6f) {
                    float j = (tp - 0.9f) / 0.7f;
                    jump = (float) Math.sin(j * Math.PI) * 30;
                    squash = j < 0.15f ? 0.08f : 0;
                }
                armsUp = tp < 0.9f ? 1 : 1 - ease((tp - 0.9f) / 0.8f) * 0.6f;
                lookY = tp < 0.9f ? -8 : 0;
                if (k < 0) armsUp = 1;
                break;
            }
            case FAIL:
                face = 3;
                lookY = 6;
                lookX = 10;
                armsUp = 0.1f;
                if (tp < 0.8f) shake = (float) Math.sin(tp * 50) * (0.8f - tp) * 6;
                break;
        }

        // ---- card position (relative to character centre) -----------------------------------
        float holdX = 0, holdY = 38 - armsUp * 150;
        boolean holdingMine = true, cardVisible = true;
        float cardScale = 1;
        cardRot = 0;
        if (mode == Mode.READY || mode == Mode.OFF) {
            cardRot = (float) Math.sin(t * 1.3) * 3;
        } else if (mode == Mode.SESSION) {
            cardRot = (float) Math.sin(t * 9) * 4;
        } else if (mode == Mode.EXCHANGING) {
            if (tp > 0.55f) {
                float k = ease((tp - 0.55f) / 0.6f);
                holdY -= k * 520;
                cardRot = k * 25;
                cardScale = 1 - k * 0.4f;
                if (tp > 1.2f) cardVisible = false;
            }
        } else if (mode == Mode.SUCCESS) {
            holdingMine = false;
            float k = Math.min(1, tp / 0.85f);
            float drop = 1 - backOut(k);
            holdY -= drop * 520;
            cardRot = drop * -30;
        }

        float cx, cy;
        if (mode == Mode.FAIL && failFlying) {
            // Simple projectile with a floor bounce; bonks the head on the way down.
            failVy += 900 * dt;
            failY0 += failVy * dt;
            failX0 += failVx * dt;
            failRot += failVx * dt * 1.6f;
            float floor = 92;
            if (failY0 > floor) {
                failY0 = floor;
                failVy = -failVy * 0.3f;
                failVx *= 0.5f;
                if (Math.abs(failVy) < 40) {
                    failVy = 0;
                    failVx = 0;
                    failFlying = false;
                    failRot = 82;
                }
            }
            cx = failX0;
            cy = failY0;
            cardRot = failRot;
            holdingMine = true;
        } else if (mode == Mode.FAIL) {
            cx = failX0;
            cy = failY0;
            cardRot = failRot;
        } else {
            cx = holdX;
            cy = holdY - jump;
        }
        cardX = cx;
        cardY = cy;

        // ---- draw: shadow ---------------------------------------------------------------------
        float shadowK = 1 - Math.min(1, jump / 60f) * 0.5f;
        p.setShader(new RadialGradient(0, 100, 70, 0x66000000, 0x00000000, Shader.TileMode.CLAMP));
        rf.set(-72 * shadowK, 92, 72 * shadowK, 108);
        c.drawOval(rf, p);
        p.setShader(null);

        c.save();
        c.translate(shake + lean, bob * 0.5f - jump);

        // feet
        p.setColor(0xFF5B5FC7);
        rf.set(-40, 78, -12, 96);
        c.drawOval(rf, p);
        float footTap = mode == Mode.EXCHANGING && tp > 1.2f ? Math.max(0, (float) Math.sin(tp * 12)) * 5 : 0;
        rf.set(12, 78 - footTap, 40, 96 - footTap);
        c.drawOval(rf, p);

        // body
        float bw = 62 * (1 + squash), bh = 72 * (1 - squash);
        p.setShader(new LinearGradient(-bw, -bh, bw, bh, 0xFF9D8CFF, 0xFF5CD6F2, Shader.TileMode.CLAMP));
        rf.set(-bw, -bh + 12, bw, bh + 12);
        c.drawRoundRect(rf, bw * 0.95f, bh * 0.95f, p);
        p.setShader(null);
        // belly sheen
        p.setColor(0x26FFFFFF);
        rf.set(-bw * 0.78f, -bh * 0.62f + 12, -bw * 0.42f, -bh * 0.22f + 12);
        c.drawOval(rf, p);

        // cheeks
        p.setColor(mode == Mode.SUCCESS ? 0x66FF7FA8 : 0x33FF7FA8);
        c.drawCircle(-38, 6, 9, p);
        c.drawCircle(38, 6, 9, p);

        // eyes
        float blinkPhase = (t % 3.8f);
        float blink = blinkPhase < 0.12f ? 0.1f : 1f;
        drawEye(c, -21, -14, eyeOpen * blink, lookX, lookY, face);
        drawEye(c, 21, -14, eyeOpen * blink, lookX, lookY, face);

        // brows when sad
        if (face == 3) {
            stroke.setColor(0xFF2B2550);
            stroke.setStrokeWidth(4);
            c.drawLine(-32, -38, -12, -32, stroke);
            c.drawLine(32, -38, 12, -32, stroke);
        }

        // mouth
        stroke.setColor(0xFF2B2550);
        stroke.setStrokeWidth(4);
        p.setColor(0xFF2B2550);
        switch (face) {
            case 1:
                rf.set(-6, 10, 6, 24);
                c.drawOval(rf, p);
                break;
            case 2:
                path.reset();
                path.moveTo(-14, 10);
                path.quadTo(0, 30, 14, 10);
                path.close();
                c.drawPath(path, p);
                break;
            case 3:
                path.reset();
                path.moveTo(-10, 22);
                path.quadTo(0, 12, 10, 22);
                c.drawPath(path, stroke);
                break;
            case 4:
                c.drawLine(-6, 16, 6, 16, stroke);
                break;
            default:
                path.reset();
                path.moveTo(-10, 12);
                path.quadTo(0, 22, 10, 12);
                c.drawPath(path, stroke);
        }

        // sweat drop
        if (mode == Mode.FAIL && tp > 0.5f) {
            float k = ((tp - 0.5f) % 2.2f) / 2.2f;
            p.setColor(Color.argb((int) (200 * (1 - k)), 140, 210, 255));
            float dx = 52, dy = -40 + k * 30;
            path.reset();
            path.moveTo(dx, dy - 12);
            path.quadTo(dx + 9, dy, dx, dy + 6);
            path.quadTo(dx - 9, dy, dx, dy - 12);
            c.drawPath(path, p);
        }
        // "z" when dozing
        if (mode == Mode.OFF) {
            float k = (t % 2.6f) / 2.6f;
            text.setTextSize(18 + k * 8);
            text.setColor(Color.argb((int) (180 * (1 - k)), 255, 255, 255));
            c.drawText("z", 46 + k * 14, -60 - k * 40, text);
            text.setColor(Color.WHITE);
        }
        c.restore();

        // arms (shoulders move with the body; hands go to the card when it is held)
        boolean handsOnCard = cardVisible && mode != Mode.FAIL
                && !(mode == Mode.EXCHANGING && tp > 0.6f)
                && !(mode == Mode.SUCCESS && tp < 0.7f);
        float shY = 18 + bob * 0.5f - jump;
        float lhx, lhy, rhx, rhy;
        if (handsOnCard) {
            lhx = cx - 34; lhy = cy + 6;
            rhx = cx + 34; rhy = cy + 6;
        } else if (mode == Mode.EXCHANGING || mode == Mode.SUCCESS) {
            float wave = (float) Math.sin(t * 8) * 6;
            lhx = -52; lhy = -110 + wave - jump;
            rhx = 52; rhy = -110 - wave - jump;
        } else {
            // FAIL: arms limp at the sides.
            lhx = -70; lhy = 56 - jump;
            rhx = 70; rhy = 56 - jump;
        }
        stroke.setColor(0xFF7E86E8);
        stroke.setStrokeWidth(12);
        path.reset();
        path.moveTo(-56 + shake, shY);
        path.quadTo(-78 + shake, (shY + lhy) / 2, lhx, lhy);
        c.drawPath(path, stroke);
        path.reset();
        path.moveTo(56 + shake, shY);
        path.quadTo(78 + shake, (shY + rhy) / 2, rhx, rhy);
        c.drawPath(path, stroke);

        // card
        if (cardVisible) drawCard(c, cx, cy, cardRot, cardScale, holdingMine);

        // hands on top of the card
        p.setColor(0xFF8D94F0);
        c.drawCircle(lhx, lhy, 9, p);
        c.drawCircle(rhx, rhy, 9, p);

        // sparkles
        float sk = (now - sparkAt) / 1000f;
        if (sk < 1.4f) {
            for (int i = 0; i < sx.length; i++) {
                float x = sx[i] + svx[i] * sk, y = sy[i] + svy[i] * sk + 140 * sk * sk;
                int a = (int) (255 * (1 - sk / 1.4f));
                p.setColor(i % 2 == 0 ? Color.argb(a, 255, 236, 150) : Color.argb(a, 160, 240, 255));
                drawStar(c, x, y - jump, 6 + (i % 3) * 2);
            }
        }
        c.restore();
        if (running) postInvalidateOnAnimation();
    }

    private void drawEye(Canvas c, float x, float y, float open, float lx, float ly, int face) {
        if (face == 2) {
            stroke.setColor(0xFF2B2550);
            stroke.setStrokeWidth(4.5f);
            path.reset();
            path.moveTo(x - 9, y + 3);
            path.quadTo(x, y - 9, x + 9, y + 3);
            c.drawPath(path, stroke);
            return;
        }
        float h = 15 * Math.max(0.08f, open);
        p.setColor(Color.WHITE);
        rf.set(x - 12, y - h, x + 12, y + h);
        c.drawOval(rf, p);
        if (open > 0.2f) {
            p.setColor(0xFF2B2550);
            float px = x + Math.max(-5, Math.min(5, lx)), py = y + Math.max(-h + 7, Math.min(h - 7, ly));
            c.drawCircle(px, py, 6.5f, p);
            p.setColor(Color.WHITE);
            c.drawCircle(px + 2.5f, py - 2.5f, 2, p);
        }
    }

    private void drawCard(Canvas c, float x, float y, float rot, float sc, boolean mine) {
        c.save();
        c.translate(x, y);
        c.rotate(rot);
        c.scale(sc, sc);
        p.setColor(0x40000000);
        rf.set(-38, -22, 38, 30);
        c.drawRoundRect(rf, 8, 8, p);
        p.setColor(0xFFF7F7FB);
        rf.set(-38, -26, 38, 26);
        c.drawRoundRect(rf, 8, 8, p);
        p.setColor(mine ? myColor : theirColor);
        c.drawCircle(-20, -4, 11, p);
        text.setTextSize(10);
        text.setColor(Color.WHITE);
        String in = mine ? myInitials : theirInitials;
        c.drawText(in.isEmpty() ? "?" : in, -20, -0.5f, text);
        p.setColor(0xFFCED0DC);
        rf.set(-4, -12, 30, -6);
        c.drawRoundRect(rf, 3, 3, p);
        rf.set(-4, -1, 22, 4);
        c.drawRoundRect(rf, 3, 3, p);
        p.setColor(mine ? myColor : theirColor);
        rf.set(-30, 13, 30, 17);
        c.drawRoundRect(rf, 2, 2, p);
        c.restore();
    }

    private void drawStar(Canvas c, float x, float y, float r) {
        path.reset();
        path.moveTo(x, y - r);
        path.quadTo(x, y, x + r, y);
        path.quadTo(x, y, x, y + r);
        path.quadTo(x, y, x - r, y);
        path.quadTo(x, y, x, y - r);
        c.drawPath(path, p);
    }
}
