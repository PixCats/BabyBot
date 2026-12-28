package baby.bot.draw.render

// ============================================================
// AGSL sources. ALL shaders are ours, fixed and parameterised -
// the model only ever picks a name and numbers. No AI-written
// shader code runs (a bad shader can hang the GPU mid-draw).
//
// Conventions:
//  - materials (paint shaders): coords are local px; uOrigin/uSize
//    give the node box in px, uUnit = px per canvas unit (keeps a
//    pattern looking the same at 1080 or 4K), colours c0..c4 are
//    straight (unpremultiplied) rgba 0..1, output is premultiplied.
//  - effects: 'content' is the node's rendered layer.
// ============================================================

object Shaders {

    private const val NOISE = """
float hash12(float2 p) {
    float3 p3 = fract(float3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}
float2 hash22(float2 p) {
    float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}
float vnoise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float a = hash12(i);
    float b = hash12(i + float2(1.0, 0.0));
    float c = hash12(i + float2(0.0, 1.0));
    float d = hash12(i + float2(1.0, 1.0));
    float2 u = f * f * (3.0 - 2.0 * f);
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}
float fbm(float2 p, float oct) {
    float v = 0.0;
    float a = 0.5;
    for (int i = 0; i < 8; i++) {
        if (float(i) >= oct) { break; }
        v += a * vnoise(p);
        p = p * 2.03 + float2(17.1, 9.7);
        a *= 0.5;
    }
    return v;
}
"""

    private const val PAL = """
uniform float4 c0;
uniform float4 c1;
uniform float4 c2;
uniform float4 c3;
uniform float4 c4;
uniform float uCount;
float4 pal(float t) {
    t = clamp(t, 0.0, 1.0);
    float n = max(uCount, 2.0) - 1.0;
    float x = t * n;
    float4 a = c0;
    float4 b = c1;
    float f = x;
    if (x >= 3.0) { a = c3; b = c4; f = x - 3.0; }
    else if (x >= 2.0) { a = c2; b = c3; f = x - 2.0; }
    else if (x >= 1.0) { a = c1; b = c2; f = x - 1.0; }
    return mix(a, b, clamp(f, 0.0, 1.0));
}
half4 premul(float4 c) { return half4(c.rgb * c.a, c.a); }
"""

    private const val MAT_HEAD = """
uniform float2 uOrigin;
uniform float2 uSize;
uniform float uUnit;
uniform float uScale;
uniform float uSeed;
uniform float uDetail;
uniform float uAngle;
uniform float uAmount;
float2 qcoord(float2 coord) {
    float s = max(min(uSize.x, uSize.y), 1.0);
    float2 q = (coord - uOrigin) / s * uScale;
    float ca = cos(uAngle);
    float sa = sin(uAngle);
    q = float2(q.x * ca - q.y * sa, q.x * sa + q.y * ca);
    return q + float2(uSeed * 13.37, uSeed * 7.77);
}
"""

    // ---- materials -----------------------------------------------

    private val MATERIAL_BODY = mapOf(
        "noise" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 4.0;
    return premul(pal(vnoise(q)));
}""",
        "fbm" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 2.0;
    return premul(pal(fbm(q, uDetail) * 1.15));
}""",
        "clouds" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 1.5;
    float v = fbm(q + float2(fbm(q * 0.7, 3.0)) * 0.6, uDetail);
    float k = smoothstep(0.42 - uAmount * 0.2, 0.78, v);
    return premul(mix(c0, c1, k));
}""",
        "marble" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 1.5;
    float t = q.x * 2.0 + q.y * 0.7 + fbm(q * 1.5, uDetail) * 6.0;
    float v = 0.5 + 0.5 * sin(t);
    float4 base = mix(c1, c0, smoothstep(0.15, 0.85, v));
    float vein = smoothstep(0.12 + uAmount * 0.1, 0.0, abs(sin(t * 0.5 + 1.3))) * 0.85;
    return premul(mix(base, c2, vein));
}""",
        "wood" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 2.0;
    float r = length(q * float2(0.25, 1.0)) * 6.0 + fbm(q * 2.0, uDetail) * 2.5;
    float ring = fract(r);
    float v = smoothstep(0.0, 0.5, ring) * smoothstep(1.0, 0.5, ring);
    float grain = vnoise(float2(q.x * 40.0, q.y * 3.0)) * 0.15;
    return premul(mix(c0, c1, clamp(v + grain, 0.0, 1.0)));
}""",
        "brushed-metal" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord);
    float streak = vnoise(float2(q.x * 2.0, q.y * 180.0)) * 0.6 + vnoise(float2(q.x * 6.0, q.y * 420.0)) * 0.4;
    float yy = (coord.y - uOrigin.y) / max(uSize.y, 1.0);
    float sheen = 0.5 + 0.5 * sin(yy * 3.14159 * 1.2 + 0.6);
    float v = clamp(sheen * 0.7 + streak * 0.3 * (0.6 + uAmount), 0.0, 1.0);
    return premul(mix(c0, c1, v));
}""",
        "stars" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 12.0;
    float4 col = c0;
    float2 cell = floor(q);
    float2 f = fract(q) - 0.5;
    float h = hash12(cell);
    float dens = clamp(0.08 + uAmount * 0.5, 0.0, 0.9);
    if (h < dens) {
        float2 off = float2(hash12(cell + 3.1), hash12(cell + 7.7)) - 0.5;
        float d = length(f - off * 0.7);
        float size = 0.02 + hash12(cell + 1.9) * 0.06;
        float glow = smoothstep(size * 3.0, 0.0, d) * (0.4 + hash12(cell + 5.3) * 0.6);
        col = mix(col, c1, clamp(glow, 0.0, 1.0));
    }
    return premul(col);
}""",
        "plasma" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 3.0;
    float v = sin(q.x * 1.3) + sin(q.y * 1.7 + 1.0) + sin((q.x + q.y) * 0.9 + 2.0) + sin(length(q - 2.0) * 1.8);
    float t = fract(v * 0.125 + 0.5);
    return premul(pal(abs(t * 2.0 - 1.0)));
}""",
        "water" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 2.0;
    float w = fbm(q + fbm(q * 1.3, 3.0) * 1.5, uDetail);
    float c = pow(abs(sin(w * 9.0)), 6.0 - clamp(uAmount, 0.0, 1.0) * 4.0);
    return premul(mix(c0, c1, clamp(c, 0.0, 1.0)));
}""",
        "voronoi" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 5.0;
    float2 g = floor(q);
    float2 f = fract(q);
    float best = 8.0;
    float second = 8.0;
    float id = 0.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float2 o = float2(float(x), float(y));
            float2 pnt = float2(hash12(g + o), hash12(g + o + 19.19));
            float d = length(o + pnt - f);
            if (d < best) { second = best; best = d; id = hash12(g + o + 4.4); }
            else if (d < second) { second = d; }
        }
    }
    float edge = smoothstep(0.0, 0.06 + uAmount * 0.1, second - best);
    float4 col = pal(id);
    return premul(mix(col * float4(0.55, 0.55, 0.55, 1.0), col, edge));
}""",
        "paper" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 10.0;
    float n = fbm(q * 3.0, 4.0) * 0.08 + vnoise(q * 40.0) * 0.04 * (0.5 + uAmount);
    float fib = smoothstep(0.97, 1.0, vnoise(float2(q.x * 25.0, q.y * 2.0))) * 0.05;
    float4 c = c0;
    return premul(float4(c.rgb * (1.0 - n - fib), c.a));
}""",
        "stripes" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 4.0;
    float duty = clamp(uAmount, 0.05, 0.95);
    float f = fract(q.x);
    float aa = aaw(4.0);
    float v = smoothstep(duty - aa, duty + aa, f);
    return premul(mix(c0, c1, v));
}""",
        "dots" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 6.0;
    float2 f = fract(q) - 0.5;
    float r = 0.15 + clamp(uAmount, 0.0, 1.0) * 0.3;
    float aa = aaw(6.0);
    float v = smoothstep(r + aa, r - aa, length(f));
    return premul(mix(c0, c1, v));
}""",
        "fog" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord);
    float yy = (coord.y - uOrigin.y) / max(uSize.y, 1.0);
    float v = fbm(float2(q.x * 1.2, q.y * 3.5) + float2(fbm(q * 0.6, 3.0) * 1.5, 0.0), uDetail);
    float k = smoothstep(0.25, 0.85, v) * (0.55 + 0.45 * yy) * clamp(uAmount * 1.6, 0.0, 1.0);
    return premul(float4(c0.rgb, c0.a * k));
}""",
        "mist" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord);
    float yy = (coord.y - uOrigin.y) / max(uSize.y, 1.0);
    float v = fbm(float2(q.x * 0.8, q.y * 4.0), uDetail);
    float band = smoothstep(0.15, 1.0, yy);
    float k = band * (0.45 + 0.55 * smoothstep(0.3, 0.75, v)) * clamp(uAmount * 1.4, 0.0, 1.0);
    return premul(float4(c0.rgb, c0.a * k));
}""",
        "haze" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord);
    float yy = (coord.y - uOrigin.y) / max(uSize.y, 1.0);
    float k = pow(clamp(yy, 0.0, 1.0), 1.6) * (0.85 + 0.15 * fbm(q * 2.0, 3.0)) * clamp(uAmount * 1.4, 0.0, 1.0);
    return premul(float4(c0.rgb, c0.a * k));
}""",
        "rain-glass" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 7.0;
    float4 col = float4(0.0);
    for (int layer = 0; layer < 2; layer++) {
        float sc = (layer == 0) ? 1.0 : 2.3;
        float2 g = q * sc + float2(float(layer) * 17.0, 0.0);
        float2 id = floor(g);
        float2 f = fract(g) - 0.5;
        float2 o = (hash22(id) - 0.5) * 0.6;
        float r = 0.08 + 0.18 * hash12(id + 3.0);
        float present = step(0.35, hash12(id + 9.0));
        float d = length((f - o) * float2(1.0, 0.85));
        float drop = smoothstep(r, r * 0.8, d) * present;
        float hi = smoothstep(r * 0.55, 0.0, length(f - o - float2(-r * 0.35, -r * 0.35))) * drop;
        float trail = smoothstep(0.03, 0.0, abs(f.x - o.x)) * smoothstep(-0.5, o.y, f.y) * step(f.y, o.y) * present * 0.35 * (1.0 - float(layer));
        float a = max(drop * 0.55, trail);
        col = mix(col, mix(c0, c1, hi), a * (1.0 - col.a * 0.5));
        col.a = max(col.a, a * c0.a + hi * 0.4);
    }
    col.a *= clamp(uAmount * 1.6, 0.0, 1.0);
    return premul(col);
}""",
        "frost" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 3.0;
    float2 uv = (coord - uOrigin) / max(uSize, float2(1.0));
    float edge = 1.0 - min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y)) * 2.0;
    float n = fbm(q * 2.0, uDetail);
    float cr = abs(fbm(q * 6.0 + n * 2.0, uDetail) - 0.5);
    float cryst = smoothstep(0.08, 0.0, cr);
    float cover = smoothstep(0.35, 0.95, edge + (n - 0.5) * 0.6 + (uAmount - 0.5) * 0.8);
    float4 col = mix(c0, c1, cryst);
    return premul(float4(col.rgb, col.a * clamp(cover * (0.55 + 0.45 * cryst), 0.0, 1.0)));
}""",
        "snow-ground" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord);
    float v = fbm(q * 1.5, uDetail);
    float dune = 0.5 + 0.5 * sin(q.x * 3.0 + v * 4.0);
    float4 col = mix(c1, c0, smoothstep(0.25, 0.75, v * 0.7 + dune * 0.3));
    float sp = step(0.985, hash12(floor(coord / max(uUnit * 1.5, 1.0))));
    col.rgb += sp * 0.35;
    return premul(col);
}""",
        "checker" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 4.0;
    float v = mod(floor(q.x) + floor(q.y), 2.0);
    return premul(mix(c0, c1, v));
}""",
        "grid" to """
half4 main(float2 coord) {
    float2 q = qcoord(coord) * 8.0;
    float2 f = abs(fract(q) - 0.5);
    float t = 0.5 - clamp(uAmount, 0.005, 0.4) * 0.25;
    float aa = aaw(8.0);
    float v = smoothstep(t - aa, t + aa, max(f.x, f.y));
    return premul(mix(c0, c1, v));
}"""
    )

    // antialias width for pattern edges: one pixel in pattern space
    private const val FW = """
float aaw(float freq) {
    float s = max(min(uSize.x, uSize.y), 1.0);
    return uScale * freq / s;
}
"""

    fun material(name: String): String {
        val body = MATERIAL_BODY[name] ?: MATERIAL_BODY["noise"]!!
        return MAT_HEAD + PAL + NOISE + FW + body
    }

    val MATERIAL_DEFAULTS: Map<String, List<Int>> = mapOf(
        "noise" to listOf(0xFF222222.toInt(), 0xFFDDDDDD.toInt()),
        "fbm" to listOf(0xFF0B1E3F.toInt(), 0xFF3A7BD5.toInt(), 0xFFE0F7FF.toInt()),
        "clouds" to listOf(0xFF6FB1FC.toInt(), 0xFFFFFFFF.toInt()),
        "marble" to listOf(0xFFF5F5F0.toInt(), 0xFFB8B8B0.toInt(), 0xFF4A4A48.toInt()),
        "wood" to listOf(0xFF8B5A2B.toInt(), 0xFFC49A6C.toInt()),
        "brushed-metal" to listOf(0xFF8E9297.toInt(), 0xFFE6E8EB.toInt()),
        "stars" to listOf(0xFF05060F.toInt(), 0xFFFFFFFF.toInt()),
        "plasma" to listOf(0xFF240046.toInt(), 0xFFFF006E.toInt(), 0xFFFFBE0B.toInt()),
        "water" to listOf(0xFF0A4D68.toInt(), 0xFF9AE6F0.toInt()),
        "voronoi" to listOf(0xFF264653.toInt(), 0xFF2A9D8F.toInt(), 0xFFE9C46A.toInt(), 0xFFF4A261.toInt(), 0xFFE76F51.toInt()),
        "paper" to listOf(0xFFF6F1E7.toInt()),
        "stripes" to listOf(0xFFFFFFFF.toInt(), 0xFF111111.toInt()),
        "dots" to listOf(0xFFFFFFFF.toInt(), 0xFF111111.toInt()),
        "checker" to listOf(0xFFFFFFFF.toInt(), 0xFF111111.toInt()),
        "grid" to listOf(0xFFFFFFFF.toInt(), 0xFFCCCCCC.toInt()),
        "fog" to listOf(0xE6E8ECF2.toInt()),
        "mist" to listOf(0xD9F0F4F8.toInt()),
        "haze" to listOf(0xCCE9DFD2.toInt()),
        "rain-glass" to listOf(0x80C9D6E0.toInt(), 0xFFFFFFFF.toInt()),
        "frost" to listOf(0xCCE8F4FF.toInt(), 0xFFFFFFFF.toInt()),
        "snow-ground" to listOf(0xFFF8FBFF.toInt(), 0xFFC9D6E6.toInt())
    )

    // ---- mesh gradient ----------------------------------------------

    const val MESH = """
uniform float2 uOrigin;
uniform float2 uSize;
uniform float4 tl;
uniform float4 tr;
uniform float4 bl;
uniform float4 br;
uniform float uMode;
uniform float3 p0; uniform float3 p1; uniform float3 p2; uniform float3 p3;
uniform float3 p4; uniform float3 p5; uniform float3 p6; uniform float3 p7;
uniform float4 k0; uniform float4 k1; uniform float4 k2; uniform float4 k3;
uniform float4 k4; uniform float4 k5; uniform float4 k6; uniform float4 k7;
float4 acc(float4 sum, float2 uv, float3 p, float4 k) {
    if (p.z < 0.5) { return sum; }
    float d = distance(uv, p.xy);
    float w = 1.0 / (d * d * d + 0.0005);
    return sum + float4(k.rgb * w, w);
}
half4 main(float2 coord) {
    float2 uv = clamp((coord - uOrigin) / max(uSize, float2(1.0)), 0.0, 1.0);
    float4 c;
    if (uMode < 0.5) {
        c = mix(mix(tl, tr, uv.x), mix(bl, br, uv.x), uv.y);
    } else {
        float4 s = float4(0.0);
        s = acc(s, uv, p0, k0); s = acc(s, uv, p1, k1); s = acc(s, uv, p2, k2); s = acc(s, uv, p3, k3);
        s = acc(s, uv, p4, k4); s = acc(s, uv, p5, k5); s = acc(s, uv, p6, k6); s = acc(s, uv, p7, k7);
        c = float4(s.rgb / max(s.a, 0.0001), 1.0);
    }
    return half4(c.rgb * c.a, c.a);
}
"""

    // ---- effects (content = node layer) -----------------------------

    const val DILATE = """
uniform shader content;
uniform float uRadius;
uniform float4 uColor;
half4 main(float2 c) {
    float a = content.eval(c).a;
    for (int i = 0; i < 24; i++) {
        float ang = float(i) * 0.2617994;
        float2 d = float2(cos(ang), sin(ang));
        a = max(a, content.eval(c + d * uRadius).a);
        a = max(a, content.eval(c + d * uRadius * 0.66).a);
        a = max(a, content.eval(c + d * uRadius * 0.33).a);
    }
    return half4(uColor.rgb * uColor.a * a, uColor.a * a);
}
"""

    const val INVERT_ALPHA = """
uniform shader content;
uniform float4 uColor;
half4 main(float2 c) {
    float a = 1.0 - content.eval(c).a;
    return half4(uColor.rgb * uColor.a * a, uColor.a * a);
}
"""

    private const val UNPREMUL = """
float3 straight(half4 c) { return c.a > 0.0001 ? float3(c.rgb) / float(c.a) : float3(0.0); }
float lum(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }
"""

    const val TINT = """
uniform shader content;
uniform float4 uColor;
uniform float uAmount;
""" + UNPREMUL + """
half4 main(float2 c) {
    half4 s = content.eval(c);
    float3 rgb = straight(s);
    float3 t = uColor.rgb * (0.35 + 0.65 * lum(rgb) * 1.4);
    float3 o = mix(rgb, clamp(t, 0.0, 1.0), clamp(uAmount, 0.0, 1.0));
    return half4(o * float(s.a), s.a);
}
"""

    val GRADIENT_MAP = "uniform shader content;\n" + PAL + UNPREMUL + """
uniform float uAmount;
half4 main(float2 c) {
    half4 s = content.eval(c);
    float3 rgb = straight(s);
    float4 m = pal(lum(rgb));
    float3 o = mix(rgb, m.rgb, clamp(uAmount, 0.0, 1.0));
    return half4(o * float(s.a), s.a);
}
"""

    const val PIXELATE = """
uniform shader content;
uniform float uSize;
half4 main(float2 c) {
    float s = max(uSize, 1.0);
    return content.eval((floor(c / s) + 0.5) * s);
}
"""

    const val NOISE_FX = """
uniform shader content;
uniform float uAmount;
uniform float uSeed;
uniform float uSize;
uniform float uMono;
""" + NOISE + """
half4 main(float2 c) {
    half4 s = content.eval(c);
    float2 g = floor(c / max(uSize, 1.0)) + uSeed * 31.7;
    float n = hash12(g) - 0.5;
    float3 nn = uMono > 0.5 ? float3(n) : float3(n, hash12(g + 5.1) - 0.5, hash12(g + 9.3) - 0.5);
    float3 o = clamp(float3(s.rgb) + nn * uAmount * float(s.a), 0.0, float(s.a));
    return half4(o, s.a);
}
"""

    const val VIGNETTE = """
uniform shader content;
uniform float2 uSize;
uniform float uAmount;
uniform float uSoft;
uniform float4 uColor;
half4 main(float2 c) {
    half4 s = content.eval(c);
    float2 uv = c / max(uSize, float2(1.0)) - 0.5;
    uv.x *= uSize.x / max(uSize.y, 1.0);
    float d = length(uv) / 0.75;
    float v = smoothstep(1.0 - clamp(uSoft, 0.05, 1.0), 1.15, d) * clamp(uAmount, 0.0, 1.0);
    float3 o = mix(float3(s.rgb), uColor.rgb * float(s.a), v);
    return half4(o, s.a);
}
"""

    const val CHROMATIC = """
uniform shader content;
uniform float2 uSize;
uniform float uOffset;
half4 main(float2 c) {
    float2 dir = (c - uSize * 0.5) / max(uSize.x, uSize.y);
    half4 r = content.eval(c + dir * uOffset * 2.0);
    half4 g = content.eval(c);
    half4 b = content.eval(c - dir * uOffset * 2.0);
    return half4(r.r, g.g, b.b, max(max(r.a, g.a), b.a));
}
"""

    const val BRIGHTPASS = """
uniform shader content;
uniform float uThreshold;
""" + UNPREMUL + """
half4 main(float2 c) {
    half4 s = content.eval(c);
    float3 rgb = straight(s);
    float k = smoothstep(uThreshold, uThreshold + 0.15, lum(rgb));
    return half4(rgb * k * float(s.a), s.a * k);
}
"""

    const val HALFTONE = """
uniform shader content;
uniform float uSize;
uniform float uAngle;
uniform float4 uPaper;
""" + UNPREMUL + """
half4 main(float2 c) {
    float s = max(uSize, 2.0);
    float ca = cos(uAngle);
    float sa = sin(uAngle);
    float2 r = float2(c.x * ca - c.y * sa, c.x * sa + c.y * ca);
    float2 cell = (floor(r / s) + 0.5) * s;
    float2 back = float2(cell.x * ca + cell.y * sa, -cell.x * sa + cell.y * ca);
    half4 src = content.eval(back);
    float3 rgb = straight(src);
    float radius = sqrt(1.0 - lum(rgb)) * s * 0.62;
    float d = length(r - cell);
    float ink = smoothstep(radius + 0.75, radius - 0.75, d);
    float3 o = mix(uPaper.rgb, rgb * 0.85, ink);
    return half4(o * float(src.a), src.a);
}
"""

    const val SCANLINES = """
uniform shader content;
uniform float uSpacing;
uniform float uAmount;
half4 main(float2 c) {
    half4 s = content.eval(c);
    float l = step(0.5, fract(c.y / max(uSpacing, 1.0)));
    return half4(float3(s.rgb) * (1.0 - clamp(uAmount, 0.0, 1.0) * l), s.a);
}
"""

    const val SHARPEN = """
uniform shader content;
uniform float uAmount;
half4 main(float2 c) {
    half4 m = content.eval(c);
    half4 n = content.eval(c + float2(0.0, -1.0));
    half4 s = content.eval(c + float2(0.0, 1.0));
    half4 e = content.eval(c + float2(1.0, 0.0));
    half4 w = content.eval(c + float2(-1.0, 0.0));
    float k = clamp(uAmount, 0.0, 3.0);
    float4 o = float4(m) * (1.0 + 4.0 * k) - (float4(n) + float4(s) + float4(e) + float4(w)) * k;
    float a = float(m.a);
    return half4(clamp(o.rgb, 0.0, a), a);
}
"""
}
