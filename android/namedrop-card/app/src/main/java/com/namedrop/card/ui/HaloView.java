package com.namedrop.card.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.RuntimeShader;
import android.os.SystemClock;
import android.view.View;

/**
 * The NameDrop light (AGSL, API 33+). Glow look: a white dome of light from the top edge that ripples
 * the UI beneath it, as on an iPhone. Courier look: a soft iridescent ring behind the stage.
 *
 * It is not decoration only: every ECP burst the card actually puts on the air fires {@link #pulse},
 * so each ripple you see is a real NameDrop frame leaving the antenna. Energy rises when an iPhone
 * is in the ISO-DEP session and when the exchange is running; {@link #success} blooms on a card.
 */
public final class HaloView extends View {
    private static final String AGSL =
            "uniform float2 res;\n"
            + "uniform float2 ctr;\n"
            + "uniform float R;\n"
            + "uniform float t;\n"
            + "uniform float energy;\n"
            + "uniform float success;\n"
            + "uniform float a0;\n"
            + "uniform float a1;\n"
            + "uniform float a2;\n"
            + "uniform float3 cA;\n"
            + "uniform float3 cB;\n"
            + "uniform float3 cC;\n"
            + "uniform float edge;\n"
            + "uniform float reach;\n"
            + "uniform float tint;\n"
            + "float wave(float y, float age, float h) {\n"
            + "  if (age > 2.5) { return 0.0; }\n"
            + "  float x = (y - age * h * 0.35) / (h * (0.04 + age * 0.05));\n"
            + "  return exp(-x * x) * exp(-age * 1.8);\n"
            + "}\n"
            + "float ripple(float r, float age, float m) {\n"
            + "  if (age > 3.5) { return 0.0; }\n"
            + "  float rr = R + age * 0.42 * m;\n"
            + "  float w = (0.004 + age * 0.03) * m;\n"
            + "  float x = (r - rr) / w;\n"
            + "  return exp(-x * x) * exp(-age * 1.15);\n"
            + "}\n"
            + "half4 main(float2 p) {\n"
            + "  float m = min(res.x, res.y);\n"
            + "  float2 d = p - ctr;\n"
            + "  float r = length(d);\n"
            + "  float a = atan(d.y, d.x);\n"
            + "  float e = energy;\n"
            + "  float wob = m * (0.010 * sin(a * 3.0 + t * 1.3) + 0.007 * sin(a * 5.0 - t * 1.9)\n"
            + "      + 0.005 * sin(a * 2.0 + t * 0.7)) * (0.35 + e);\n"
            + "  float rad = R + wob + m * 0.006 * sin(t * 1.5);\n"
            + "  float h1 = 0.5 + 0.5 * sin(a + t * 0.55);\n"
            + "  float h2 = 0.5 + 0.5 * sin(a * 2.0 - t * 0.8 + 1.7);\n"
            + "  float3 col = mix(mix(cA, cB, h1), cC, h2 * 0.55);\n"
            + "  float dist = r - rad;\n"
            + "  float lw = m * (0.005 + 0.010 * e);\n"
            + "  float q = dist / lw;\n"
            + "  float ring = exp(-q * q);\n"
            + "  float outer = exp(-max(dist, 0.0) / (m * (0.05 + 0.11 * e)));\n"
            + "  float inner = exp(-max(-dist, 0.0) / (m * 0.03));\n"
            + "  float glow = outer * inner * (0.22 + 0.78 * e);\n"
            + "  float rip = ripple(r, a0, m) + ripple(r, a1, m) + ripple(r, a2, m);\n"
            + "  float3 o = col * (ring * (0.55 + 0.8 * e) + glow * 0.7 + rip * 0.6);\n"
            + "  o += mix(cA, cB, 0.5) * exp(-r / (m * 0.9)) * 0.10 * (0.3 + e);\n"
            + "  o += float3(1.0, 0.97, 0.93) * success * (exp(-r / (m * 0.35)) * 0.7 + ring * 0.6);\n"
            // Edge light, the NameDrop look (from a recording of a real bump): a WHITE dome of light
            // hangs from the top edge around the camera cutout, where the phones touch, and grows
            // down the screen. Colour is only a faint iridescent fringe at its rim.
            + "  float u = p.x - res.x * 0.5;\n"
            + "  float wb = 1.0 + 0.06 * sin(u / res.x * 9.0 + t * 1.3) + 0.04 * sin(u / res.x * 17.0 - t * 2.1);\n"
            + "  float dx = u / (res.x * 0.62);\n"
            + "  float dy = p.y / (max(reach, 1.0) * wb);\n"
            + "  float ed = sqrt(dx * dx + dy * dy);\n"
            + "  float e2 = ed * ed;\n"
            + "  float body = exp(-e2 * e2 * 2.6);\n"
            + "  float hu = u / (res.x * 0.28);\n"
            + "  float hot = exp(-p.y / (m * (0.010 + 0.035 * e))) * exp(-hu * hu);\n"
            + "  float rq = (ed - 0.92) / 0.12;\n"
            + "  float rim = exp(-rq * rq);\n"
            + "  float3 irid = 0.5 + 0.5 * cos(6.2832 * (ed * 1.1 + u / res.x * 0.5 + t * 0.12 + float3(0.0, 0.33, 0.67)));\n"
            + "  float3 white = mix(float3(1.0, 0.99, 0.97), cA, tint);\n"
            + "  float wv = (wave(p.y, a0, res.y) + wave(p.y, a1, res.y) + wave(p.y, a2, res.y)) * exp(-dx * dx * 2.0);\n"
            + "  float3 eo = white * (body * (0.2 + 0.95 * e) + hot * (0.4 + 0.8 * e) + wv * 0.22)\n"
            + "      + irid * rim * 0.07 * e;\n"
            + "  eo += float3(0.93, 0.92, 0.98) * success * 0.85;\n"
            + "  o = mix(o, eo, edge);\n"
            + "  o = float3(0.016, 0.016, 0.027) + o;\n"
            + "  o = o / (1.0 + o * 0.35);\n"
            + "  float n = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453);\n"
            + "  o += (n - 0.5) / 255.0;\n"
            + "  return half4(half3(o), 1.0);\n"
            + "}\n";

    /**
     * Applied to the content above the light (a RenderEffect): what sits under the dome ripples
     * outward as if under water and washes toward white; {@code frost} blurs it all to frosted glass,
     * which is how the real thing hands over to the contact card.
     */
    private static final String WARP =
            "uniform shader content;\n"
            + "uniform float2 res;\n"
            + "uniform float reach;\n"
            + "uniform float amt;\n"
            + "uniform float t;\n"
            + "half4 main(float2 p) {\n"
            + "  float2 d = p - float2(res.x * 0.5, 0.0);\n"
            + "  float dx = d.x / (res.x * 0.62);\n"
            + "  float dy = d.y / max(reach, 1.0);\n"
            + "  float r = sqrt(dx * dx + dy * dy);\n"
            + "  float f = exp(-r * r * 1.6);\n"
            + "  float w = sin(r * 10.0 - t * 6.0);\n"
            + "  float2 dir = d / max(length(d), 1.0);\n"
            + "  float2 q = p + dir * amt * f * (14.0 + 9.0 * w) * (res.x / 1080.0);\n"
            + "  half4 c = content.eval(q);\n"
            + "  float wash = f * amt * 0.55;\n"
            + "  c.rgb = mix(c.rgb, c.a * half3(1.0, 0.99, 0.97), half(wash));\n"
            + "  return c;\n"
            + "}\n";

    /** Palettes: [cA, cB, cC] as rgb triples. */
    public static final float[] PALETTE_LIVE = {0.32f, 0.84f, 1.00f, 0.60f, 0.44f, 1.00f, 1.00f, 0.50f, 0.78f};
    public static final float[] PALETTE_IDLE = {0.42f, 0.48f, 0.62f, 0.50f, 0.46f, 0.66f, 0.56f, 0.50f, 0.62f};
    public static final float[] PALETTE_ERROR = {1.00f, 0.38f, 0.32f, 1.00f, 0.58f, 0.26f, 0.92f, 0.30f, 0.50f};
    public static final float[] PALETTE_SUCCESS = {0.40f, 1.00f, 0.75f, 0.35f, 0.85f, 1.00f, 0.75f, 0.60f, 1.00f};

    private final RuntimeShader shader = new RuntimeShader(AGSL);
    private final RuntimeShader warp = new RuntimeShader(WARP);
    private View warpTarget;
    private boolean warpOn;
    private float edge, edgeTarget, tint = 0.1f, frost, frostTarget;
    private final Paint paint = new Paint();
    private final float[] pal = PALETTE_IDLE.clone();
    private float[] palTarget = PALETTE_IDLE;
    private final float[] ages = {99f, 99f, 99f};
    private final long t0 = SystemClock.uptimeMillis();
    private long last = t0;
    private float energy = 0.1f, energyTarget = 0.1f, success;
    private float cx = -1, cy = -1, ring = 100;
    private boolean running;

    public HaloView(Context c) {
        super(c);
        paint.setShader(shader);
    }

    public void setCenter(float x, float y, float ringRadiusPx) {
        cx = x;
        cy = y;
        ring = ringRadiusPx;
    }

    /** Glow look: a white light from the top edge (true) instead of a ring behind the stage (false). */
    public void setEdgeMode(boolean on) {
        edgeTarget = on ? 1f : 0f;
    }

    /** The view the edge light warps (the UI drawn above this one). */
    public void setWarpTarget(View v) {
        warpTarget = v;
    }

    /** 0..1: blur everything above the light to frosted glass (the hand-over to the card). */
    public void setFrost(float f) {
        frostTarget = f;
    }

    public void setEnergy(float e) {
        energyTarget = e;
    }

    public void setPalette(float[] p) {
        palTarget = p;
    }

    /** One ECP burst on the air. */
    public void pulse() {
        ages[2] = ages[1];
        ages[1] = ages[0];
        ages[0] = 0f;
    }

    public void success() {
        success = 1f;
        pulse();
    }

    private void updateWarp(float w, float h, float reach, float tsec) {
        if (warpTarget == null) return;
        // The ripple builds once an iPhone is on the card (energy toward 1) and on each burst.
        float burst = 0;
        for (float a : ages) burst += a < 1.2f ? (float) Math.exp(-a * 3) * 0.35f : 0f;
        float amt = edge * (smooth(0.7f, 1f, energy) + burst + success * 0.6f);
        float blur = edge * frost * 48f;
        if (amt < 0.01f && blur < 0.5f) {
            if (warpOn) {
                warpTarget.setRenderEffect(null);
                warpOn = false;
            }
            return;
        }
        warp.setFloatUniform("res", w, h);
        warp.setFloatUniform("reach", reach);
        warp.setFloatUniform("amt", amt);
        warp.setFloatUniform("t", tsec);
        RenderEffect fx = RenderEffect.createRuntimeShaderEffect(warp, "content");
        if (blur >= 0.5f) {
            fx = RenderEffect.createChainEffect(
                    RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP), fx);
        }
        warpTarget.setRenderEffect(fx);
        warpOn = true;
    }

    private static float smooth(float a, float b, float x) {
        float k = Math.max(0f, Math.min(1f, (x - a) / (b - a)));
        return k * k * (3 - 2 * k);
    }

    @Override
    protected void onWindowVisibilityChanged(int v) {
        super.onWindowVisibilityChanged(v);
        running = v == VISIBLE;
        last = SystemClock.uptimeMillis();
        if (running) invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float dt = Math.min(0.1f, (now - last) / 1000f);
        last = now;
        for (int i = 0; i < 3; i++) ages[i] += dt;
        float k = Math.min(1f, dt * 2.5f);
        energy += (energyTarget - energy) * k;
        for (int i = 0; i < 9; i++) pal[i] += (palTarget[i] - pal[i]) * Math.min(1f, dt * 2f);
        success *= (float) Math.exp(-dt * 1.3);
        edge += (edgeTarget - edge) * Math.min(1f, dt * 4f);
        tint += ((palTarget == PALETTE_ERROR ? 0.75f : 0.1f) - tint) * Math.min(1f, dt * 3f);
        frost += (frostTarget - frost) * Math.min(1f, dt * 5f);

        float w = getWidth(), h = getHeight();
        shader.setFloatUniform("res", w, h);
        shader.setFloatUniform("ctr", cx < 0 ? w / 2f : cx, cy < 0 ? h * 0.4f : cy);
        shader.setFloatUniform("R", ring);
        shader.setFloatUniform("t", ((now - t0) % 3_600_000L) / 1000f);
        shader.setFloatUniform("energy", energy);
        shader.setFloatUniform("success", success);
        shader.setFloatUniform("a0", ages[0]);
        shader.setFloatUniform("a1", ages[1]);
        shader.setFloatUniform("a2", ages[2]);
        shader.setFloatUniform("cA", pal[0], pal[1], pal[2]);
        shader.setFloatUniform("cB", pal[3], pal[4], pal[5]);
        shader.setFloatUniform("cC", pal[6], pal[7], pal[8]);
        // How far down the dome reaches: a sliver while waiting, about 40% with an iPhone on it.
        float reach = h * (0.035f + 0.42f * energy * energy * energy) * (1f + 0.6f * success);
        float tsec = ((now - t0) % 3_600_000L) / 1000f;
        shader.setFloatUniform("edge", edge);
        shader.setFloatUniform("reach", reach);
        shader.setFloatUniform("tint", tint);
        c.drawRect(0, 0, w, h, paint);
        updateWarp(w, h, reach, tsec);
        if (running) postInvalidateOnAnimation();
    }
}
