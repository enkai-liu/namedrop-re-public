package com.namedrop.ui;

/**
 * The backdrop effect, in AGSL. One pass: blur mix, dome push, travelling refraction ring with a
 * colour fringe, halo, dim. Every uniform is driven from {@link NameDropView}; nothing here keeps time.
 */
final class NameDropShader {
    private NameDropShader() {}

    static final String SRC =
            "uniform shader uSharp;\n"
            + "uniform shader uBlurA;\n"
            + "uniform shader uBlurB;\n"
            + "uniform float2 uRes;\n"
            + "uniform float2 uOrigin;\n"
            + "uniform float uBlur;\n"    // 0 sharp .. 1 soft .. 2 heavy
            + "uniform float uDim;\n"     // 0 .. 1
            + "uniform float uGlow;\n"    // halo strength
            + "uniform float uDomeR;\n"   // white dome radius, px
            + "uniform float uDomeA;\n"   // white dome opacity
            + "uniform float uPush;\n"    // how hard the dome shoves the content away
            + "uniform float uRingR;\n"   // ring radius, px
            + "uniform float uRingA;\n"   // ring strength
            + "uniform float uRiseY;\n"   // rising glow: centre height, px (bottom -> top during the charge)
            + "uniform float uRiseA;\n"   // rising glow strength
            + "uniform float uRiseW;\n"   // rising glow half-width, px (small at the start, wide at the top)
            + "uniform float uRiseH;\n"
            // 0 = no still yet: draw only the light and the dim, translucent over the live screen
            // underneath (the window behind blurs it). 1 = the still, opaque, as before. In between:
            // the still fading in (premultiplied mix), so the swap happens under the blur.
            + "uniform float uHave;\n"   // rising glow half-height, px
            + "\n"
            + "float4 pick(float2 p) {\n"
            + "    p = clamp(p, float2(0.5), uRes - float2(0.5));\n"
            + "    float4 s = float4(uSharp.eval(p));\n"
            + "    float4 a = float4(uBlurA.eval(p));\n"
            + "    float4 b = float4(uBlurB.eval(p));\n"
            + "    float4 c = mix(s, a, clamp(uBlur, 0.0, 1.0));\n"
            + "    return mix(c, b, clamp(uBlur - 1.0, 0.0, 1.0));\n"
            + "}\n"
            + "\n"
            + "half4 main(float2 xy) {\n"
            + "    float2 d = xy - uOrigin;\n"
            // Distances are measured in a squashed space so circles come out as wide arcs.
            + "    float2 e = float2(d.x * 0.62, d.y);\n"
            + "    float dist = length(e);\n"
            + "    float2 dir = d / max(length(d), 1.0);\n"
            + "    float w = uRes.y * 0.085;\n"
            + "\n"
            + "    float push = uPush * uDomeR * 0.35 * exp(-max(dist - uDomeR, 0.0) / (uRes.y * 0.12));\n"
            // Ripples: the leading ring plus two weaker ones trailing behind it.
            + "    float x = (dist - uRingR) / w;\n"
            + "    float prof = 0.0;\n"
            + "    float sp = uRes.y * 0.15;\n"
            + "    for (int i = 0; i < 3; i++) {\n"
            + "        float ri = uRingR - float(i) * sp;\n"
            + "        if (ri > 0.0) {\n"
            + "            float xi = (dist - ri) / (w * (1.0 - 0.18 * float(i)));\n"
            + "            prof += exp(-xi * xi) * uRingA * pow(0.55, float(i));\n"
            + "        }\n"
            + "    }\n"
            + "    float2 off = dir * (push + prof * w * 1.1);\n"
            + "\n"
            // Red and blue are refracted a little less / more than green: the rainbow edge.
            + "    float ca = prof * w * 0.15;\n"
            + "    float4 cg = pick(xy - off);\n"
            + "    float cr = pick(xy - off - dir * ca).r;\n"
            + "    float cb = pick(xy - off + dir * ca).b;\n"
            + "    float3 col = float3(cr, cg.g, cb);\n"
            + "\n"
            + "    col *= (1.0 - uDim);\n"
            + "    float3 rim = 0.5 + 0.5 * cos(6.2832 * (x * 0.35 + float3(0.0, 0.33, 0.67)));\n"
            + "    float inside = 1.0 - smoothstep(uRingR - 3.0 * w, uRingR, dist);\n"
            + "    float3 light = rim * prof * 0.18 + float3(1.0, 0.97, 0.92) * uRingA * 0.22 * inside;\n"
            + "\n"
            // The warm glow that climbs from the bottom edge during the charge; the pop fires when
            // it reaches the top (reference recording, 2026-11-25).
            + "    float ry = (xy.y - uRiseY) / max(uRiseH, 1.0);\n"
            + "    float rx = (xy.x - uRes.x * 0.5) / max(uRiseW, 1.0);\n"
            + "    float rise = uRiseA * exp(-ry * ry - rx * rx);\n"
            + "    light += float3(1.0, 0.62, 0.32) * rise * 0.55;\n"
            + "    float halo = uGlow * exp(-dist / (uRes.y * 0.20));\n"
            + "    light += float3(1.0, 0.95, 0.85) * halo * 0.9;\n"
            + "    float dr = max(uDomeR, 1.0);\n"
            + "    float dome = uDomeA * (1.0 - smoothstep(dr * 0.72, dr, dist));\n"
            + "    float4 full = float4(mix(clamp(col + light, 0.0, 1.0), float3(1.0), dome), 1.0);\n"
            + "    if (uHave >= 1.0) return half4(full);\n"
            // Live: black at uDim over the screen, light added on top (premultiplied), dome opaque.
            + "    float3 lc = clamp(light, 0.0, 1.0);\n"
            + "    float la = clamp(uDim + max(lc.r, max(lc.g, lc.b)), 0.0, 1.0);\n"
            + "    float4 live = float4(mix(lc, float3(1.0), dome), mix(la, 1.0, dome));\n"
            + "    return half4(mix(live, full, clamp(uHave, 0.0, 1.0)));\n"
            + "}\n";
}
