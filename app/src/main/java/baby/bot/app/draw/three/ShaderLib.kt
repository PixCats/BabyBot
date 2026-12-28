package baby.bot.draw.three

// ============================================================
// AGSL library for BabyDraw 3D. Fixed code, ours. The scene compiler
// (Compiler.kt) adds a scene-specific map(), material switch and
// constants around it - the model never writes shader code.
//
// Conventions: right-handed, Y up, metres, LINEAR colour inside,
// sRGB only at the very end. All loops have literal bounds.
// ============================================================

object ShaderLib {

    const val NOISE = """
float hash11(float p) { p = fract(p * 0.1031); p *= p + 33.33; p *= p + p; return fract(p); }
float hash12(float2 p) {
    float3 p3 = fract(float3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}
float hash13(float3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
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
float vnoise3(float3 p) {
    float3 i = floor(p);
    float3 f = fract(p);
    float3 u = f * f * (3.0 - 2.0 * f);
    float a = hash13(i);
    float b = hash13(i + float3(1.0, 0.0, 0.0));
    float c = hash13(i + float3(0.0, 1.0, 0.0));
    float d = hash13(i + float3(1.0, 1.0, 0.0));
    float e = hash13(i + float3(0.0, 0.0, 1.0));
    float f1 = hash13(i + float3(1.0, 0.0, 1.0));
    float g = hash13(i + float3(0.0, 1.0, 1.0));
    float h = hash13(i + float3(1.0, 1.0, 1.0));
    return mix(mix(mix(a, b, u.x), mix(c, d, u.x), u.y), mix(mix(e, f1, u.x), mix(g, h, u.x), u.y), u.z);
}
float fbm2(float2 p, float oct) {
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
float fbm3(float3 p, float oct) {
    float v = 0.0;
    float a = 0.5;
    for (int i = 0; i < 6; i++) {
        if (float(i) >= oct) { break; }
        v += a * vnoise3(p);
        p = p * 2.02 + float3(17.1, 9.7, 3.3);
        a *= 0.5;
    }
    return v;
}
float voronoi2(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float md = 8.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float2 g = float2(float(x), float(y));
            float2 o = hash22(i + g);
            float2 r = g + o - f;
            md = min(md, dot(r, r));
        }
    }
    return sqrt(md);
}
// (edge distance, cell id hash)
float2 voronoiEdge(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float md = 8.0;
    float2 mr = float2(0.0);
    float2 mg = float2(0.0);
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float2 g = float2(float(x), float(y));
            float2 r = g + hash22(i + g) - f;
            float d = dot(r, r);
            if (d < md) { md = d; mr = r; mg = g; }
        }
    }
    float ed = 8.0;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            float2 g = mg + float2(float(x), float(y));
            float2 r = g + hash22(i + g) - f;
            float2 dd = r - mr;
            if (dot(dd, dd) > 0.00001) { ed = min(ed, dot(0.5 * (mr + r), normalize(dd))); }
        }
    }
    return float2(ed, hash12(i + mg));
}
"""

    const val SDF = """
float sdSphere(float3 p, float r) { return length(p) - r; }
float sdBox(float3 p, float3 b, float r) {
    float3 q = abs(p) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0) - r;
}
float sdCylY(float3 p, float r, float h, float rr) {
    float2 d = abs(float2(length(p.xz), p.y)) - float2(r - rr, h - rr);
    return min(max(d.x, d.y), 0.0) + length(max(d, 0.0)) - rr;
}
float sdConeY(float3 p, float h, float r1, float r2) {
    float2 q = float2(length(p.xz), p.y);
    float2 k1 = float2(r2, h);
    float2 k2 = float2(r2 - r1, 2.0 * h);
    float2 ca = float2(q.x - min(q.x, (q.y < 0.0) ? r1 : r2), abs(q.y) - h);
    float2 cb = q - k1 + k2 * clamp(dot(k1 - q, k2) / dot(k2, k2), 0.0, 1.0);
    float s = (cb.x < 0.0 && ca.y < 0.0) ? -1.0 : 1.0;
    return s * sqrt(min(dot(ca, ca), dot(cb, cb)));
}
float sdCapsule(float3 p, float3 a, float3 b, float r) {
    float3 pa = p - a;
    float3 ba = b - a;
    float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-8), 0.0, 1.0);
    return length(pa - ba * h) - r;
}
float sdRoundCone(float3 p, float3 a, float3 b, float r1, float r2) {
    float3 ba = b - a;
    float l2 = max(dot(ba, ba), 1e-8);
    float rr = r1 - r2;
    float a2 = l2 - rr * rr;
    float il2 = 1.0 / l2;
    float3 pa = p - a;
    float y = dot(pa, ba);
    float z = y - l2;
    float3 xv = pa * l2 - ba * y;
    float x2 = dot(xv, xv);
    float y2 = y * y * l2;
    float z2 = z * z * l2;
    float k = sign(rr) * rr * rr * x2;
    if (sign(z) * a2 * z2 > k) { return sqrt(x2 + z2) * il2 - r2; }
    if (sign(y) * a2 * y2 < k) { return sqrt(x2 + y2) * il2 - r1; }
    return (sqrt(x2 * a2 * il2) + y * rr) * il2 - r1;
}
float sdTorus(float3 p, float R, float r) { float2 q = float2(length(p.xz) - R, p.y); return length(q) - r; }
float sdEllipsoid(float3 p, float3 r) {
    float k0 = length(p / r);
    float k1 = length(p / (r * r));
    return k0 * (k0 - 1.0) / max(k1, 1e-6);
}
float sdOctahedron(float3 p, float s) { p = abs(p); return (p.x + p.y + p.z - s) * 0.57735027; }
float sdPyramid(float3 p, float h, float b) {
    // square base half-size b on y=0, apex at y=h (bounded, slightly conservative)
    float3 q = float3(abs(p.x), p.y, abs(p.z));
    float s = b / h;
    float d1 = (max(q.x, q.z) - b + q.y * s) / sqrt(1.0 + s * s);
    return max(d1, max(-q.y, q.y - h));
}
float sdExtrude(float d2, float z, float h, float r) {
    float2 w = float2(d2 + r, abs(z) - h + r);
    return min(max(w.x, w.y), 0.0) + length(max(w, 0.0)) - r;
}
float2 opU(float2 a, float2 b) { return (a.x < b.x) ? a : b; }
float2 opS(float2 a, float2 b) { return (a.x > -b.x) ? a : float2(-b.x, a.y); }
float2 opSc(float2 a, float2 b) { return (a.x > -b.x) ? a : float2(-b.x, b.y); }
float2 opI(float2 a, float2 b) { return (a.x > b.x) ? a : b; }
float2 opSU(float2 a, float2 b, float k) {
    float h = clamp(0.5 + 0.5 * (b.x - a.x) / k, 0.0, 1.0);
    return float2(mix(b.x, a.x, h) - k * h * (1.0 - h), (h > 0.5) ? a.y : b.y);
}
float2 opSS(float2 a, float2 b, float k) {
    float h = clamp(0.5 - 0.5 * (a.x + b.x) / k, 0.0, 1.0);
    return float2(mix(a.x, -b.x, h) + k * h * (1.0 - h), a.y);
}
float2 opSI(float2 a, float2 b, float k) {
    float h = clamp(0.5 - 0.5 * (b.x - a.x) / k, 0.0, 1.0);
    return float2(mix(b.x, a.x, h) + k * h * (1.0 - h), (h > 0.5) ? a.y : b.y);
}
float sdAabb(float3 p, float3 c, float3 h) {
    float3 q = abs(p - c) - h;
    return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0);
}
float2 rayBox(float3 ro, float3 rd, float3 bmin, float3 bmax) {
    float3 inv = 1.0 / (rd + float3(1e-9));
    float3 t0 = (bmin - ro) * inv;
    float3 t1 = (bmax - ro) * inv;
    float3 tn = min(t0, t1);
    float3 tf = max(t0, t1);
    return float2(max(max(tn.x, tn.y), tn.z), min(min(tf.x, tf.y), tf.z));
}
float2 rot2(float2 v, float a) { float c = cos(a); float s = sin(a); return float2(c * v.x - s * v.y, s * v.x + c * v.y); }
"""

    // Patterns: modify albedo / roughness / cavity from world position + normal.
    const val PATTERNS = """
float2 triUV(float3 p, float3 n) {
    float3 a = abs(n);
    if (a.y > a.x && a.y > a.z) { return p.xz; }
    if (a.x > a.z) { return p.zy; }
    return p.xy;
}
float3 tint(float3 c, float v) { return c * (0.82 + 0.36 * v); }
void patBrick(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = triUV(p, n) / (float2(0.22, 0.075) * sc);
    float row = floor(uv.y);
    uv.x += 0.5 * mod(row, 2.0);
    float2 id = floor(uv);
    float2 f = fract(uv);
    float m = smoothstep(0.0, 0.06, f.x) * smoothstep(1.0, 0.94, f.x) * smoothstep(0.0, 0.14, f.y) * smoothstep(1.0, 0.86, f.y);
    float v = hash12(id);
    float3 brick = tint(alb, v) * (0.9 + 0.2 * vnoise(uv * 6.0));
    alb = mix(c2, brick, m);
    rough = mix(0.95, rough, m);
    cav *= mix(0.55, 1.0, m);
}
void patStone(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = triUV(p, n) / (0.32 * sc);
    uv.y *= 1.6;
    float2 e = voronoiEdge(uv);
    float m = smoothstep(0.02, 0.09, e.x);
    float3 st = tint(alb, e.y) * (0.75 + 0.5 * fbm2(uv * 3.0, 3.0));
    alb = mix(c2, st, m);
    rough = mix(1.0, rough, m);
    cav *= mix(0.45, 1.0, m);
}
void patCobbles(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = p.xz / (0.16 * sc);
    float2 e = voronoiEdge(uv);
    float m = smoothstep(0.03, 0.16, e.x);
    float3 st = tint(alb, e.y) * (0.8 + 0.4 * vnoise(uv * 4.0));
    alb = mix(c2, st, m);
    rough = mix(0.98, rough, m);
    cav *= mix(0.4, 1.0, m);
}
void patShingles(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = float2(p.x + p.z * 0.37, p.y * 1.4 + (p.z - p.x) * 0.2) / (float2(0.28, 0.16) * sc);
    float row = floor(uv.y);
    uv.x += 0.5 * mod(row, 2.0);
    float2 id = floor(uv);
    float2 f = fract(uv);
    float edge = smoothstep(0.0, 0.08, f.x) * smoothstep(1.0, 0.92, f.x);
    float lap = smoothstep(0.0, 0.25, f.y);
    float v = hash12(id);
    alb = tint(alb, v) * mix(0.55, 1.0, lap * edge);
    cav *= mix(0.6, 1.0, lap);
}
void patThatch(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = float2(p.x + p.z, p.y) / sc;
    float s = vnoise(float2(uv.x * 60.0, uv.y * 3.0)) * 0.6 + vnoise(float2(uv.x * 140.0, uv.y * 8.0)) * 0.4;
    float rows = smoothstep(0.1, 0.5, fract(uv.y * 5.0 + vnoise(uv * 4.0) * 0.3));
    alb = mix(c2, alb, s) * (0.65 + 0.35 * rows);
    rough = 1.0;
    cav *= 0.75 + 0.25 * rows;
}
void patPlaster(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = fbm3(p * 3.0 / sc, 4.0);
    float stain = smoothstep(0.55, 0.8, fbm3(p * 0.7 / sc + 3.1, 3.0));
    alb = mix(alb * (0.9 + 0.2 * v), c2, stain * 0.45);
}
void patPlanks(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = triUV(p, n) / sc;
    float w = 0.16;
    float id = floor(uv.y / w);
    float f = fract(uv.y / w);
    float gap = smoothstep(0.0, 0.05, f) * smoothstep(1.0, 0.95, f);
    float grain = vnoise(float2(uv.x * 2.0 + id * 7.0, f * 30.0 + hash11(id) * 20.0));
    float rings = 0.5 + 0.5 * sin((uv.x + hash11(id) * 4.0) * 3.0 + grain * 6.0);
    alb = mix(c2, tint(alb, hash11(id + 3.0)) * (0.8 + 0.25 * rings), gap);
    cav *= mix(0.5, 1.0, gap);
}
void patBark(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float a = atan(p.z, p.x);
    float2 uv = float2(a * 3.0, p.y * 6.0) / sc;
    float f = vnoise(float2(uv.x * 2.0, uv.y * 0.6)) * 0.7 + vnoise(uv * 5.0) * 0.3;
    float cr = smoothstep(0.35, 0.55, f);
    alb = mix(c2, alb, cr);
    cav *= mix(0.5, 1.0, cr);
    rough = 1.0;
}
void patGrass(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = fbm2(p.xz * 0.6 / sc, 4.0);
    float fine = vnoise(p.xz * 40.0 / sc);
    alb = mix(c2, alb, smoothstep(0.3, 0.7, v)) * (0.8 + 0.35 * fine);
    rough = 0.95;
}
void patGround(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = fbm2(p.xz * 0.35 / sc, 5.0);
    float fine = vnoise(p.xz * 9.0 / sc) * 0.5 + vnoise(p.xz * 31.0 / sc) * 0.5;
    alb = mix(alb, c2, smoothstep(0.3, 0.8, v) * 0.55) * (0.85 + 0.3 * fine);
    rough = 0.97;
}
void patAsphalt(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = vnoise(p.xz * 60.0 / sc) * 0.5 + fbm2(p.xz * 2.0 / sc, 3.0) * 0.5;
    alb = alb * (0.8 + 0.4 * v);
    float crack = smoothstep(0.03, 0.0, abs(fbm2(p.xz * 0.8 / sc + 9.0, 4.0) - 0.5));
    alb = mix(alb, c2, crack * 0.7);
}
void patSnow(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = fbm3(p * 2.0 / sc, 3.0);
    alb = mix(c2, alb, 0.85 + 0.15 * v);
    rough = 0.55 + 0.2 * v;
}
void patMetal(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = triUV(p, n) / sc;
    float s = vnoise(float2(uv.x * 400.0, uv.y * 4.0));
    rough = clamp(rough + (s - 0.5) * 0.12, 0.02, 1.0);
}
void patRust(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float r = smoothstep(0.45, 0.65, fbm3(p * 3.0 / sc, 4.0));
    alb = mix(alb, c2 * (0.7 + 0.5 * vnoise3(p * 30.0 / sc)), r);
    rough = mix(rough, 0.95, r);
}
void patFlakes(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float f = hash13(floor(p * 900.0));
    alb *= 0.97 + 0.06 * f;
}
void patFabric(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = triUV(p, n) * 220.0 / sc;
    float w = 0.5 + 0.5 * sin(uv.x) * sin(uv.y);
    alb *= 0.85 + 0.2 * w;
    rough = 0.9;
}
void patLeaves(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = vnoise3(p * 18.0 / sc);
    float cl = fbm3(p * 3.0 / sc, 3.0);
    alb = mix(c2, alb, smoothstep(0.25, 0.75, cl)) * (0.7 + 0.5 * v);
    cav *= 0.6 + 0.4 * v;
    rough = 0.8;
}
void patConcrete(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = fbm3(p * 4.0 / sc, 4.0);
    float pore = smoothstep(0.7, 0.75, vnoise3(p * 80.0 / sc));
    alb = mix(alb, c2, v * 0.5) * (1.0 - 0.3 * pore);
}
void patMarble(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float t = p.x * 1.3 + p.y * 0.7 + fbm3(p * 1.4 / sc, 5.0) * 5.0;
    float v = pow(abs(sin(t * 2.0)), 0.3);
    alb = mix(c2, alb, v);
}
void patTiles(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = triUV(p, n) / (0.3 * sc);
    float2 f = fract(uv);
    float m = smoothstep(0.0, 0.03, f.x) * smoothstep(1.0, 0.97, f.x) * smoothstep(0.0, 0.03, f.y) * smoothstep(1.0, 0.97, f.y);
    alb = mix(c2, tint(alb, hash12(floor(uv)) * 0.4), m);
    cav *= mix(0.6, 1.0, m);
}
void patSand(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float rip = 0.5 + 0.5 * sin(p.x * 9.0 / sc + vnoise(p.xz * 2.0) * 4.0);
    alb = mix(alb, c2, rip * 0.35) * (0.9 + 0.2 * vnoise(p.xz * 90.0));
}
void patRock(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float v = fbm3(p * 2.5 / sc, 5.0);
    float strata = 0.5 + 0.5 * sin(p.y * 14.0 / sc + v * 6.0);
    alb = mix(c2, alb, v) * (0.8 + 0.25 * strata);
    float moss = smoothstep(0.6, 0.85, n.y + v * 0.4);
    alb = mix(alb, float3(0.08, 0.14, 0.04), moss * 0.5);
}
void patChecker(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float2 uv = floor(triUV(p, n) / sc);
    if (mod(uv.x + uv.y, 2.0) > 0.5) { alb = c2; }
}
void patSkin(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    alb *= 0.95 + 0.1 * vnoise3(p * 40.0);
    rough = 0.5;
}
void patHair(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav) {
    float s = vnoise(float2(atan(p.z, p.x) * 60.0, p.y * 4.0));
    alb = mix(c2, alb, s);
    rough = 0.45;
}
void patWinLit(float3 p, float lit, inout float3 alb, inout float3 emi) {
    // per-window on/off from a world cell hash (window panes are ~1m apart)
    float h = hash13(floor(p * float3(0.85, 0.42, 0.85) + 0.5));
    float on = step(h, lit);
    float3 wc = mix(float3(1.0, 0.62, 0.3), float3(1.0, 0.82, 0.55), hash13(floor(p * 0.85) + 3.0));
    emi += on * wc * (0.45 + 0.5 * h);
    alb = mix(alb, wc * 0.6, on);
}
void patFacade(float3 p, float3 n, float sc, float3 c2, inout float3 alb, inout float rough, inout float cav, inout float3 emi, float lit) {
    // window grid on vertical faces of buildings
    if (abs(n.y) > 0.5) { return; }
    float2 uv = triUV(p, n) / (float2(2.2, 3.4) * sc);
    float2 id = floor(uv);
    float2 f = fract(uv);
    float win = step(0.28, f.x) * step(f.x, 0.72) * step(0.3, f.y) * step(f.y, 0.78);
    float on = step(hash12(id * 1.37 + 0.5), lit);
    float3 wc = mix(float3(1.0, 0.72, 0.4), float3(0.6, 0.85, 1.0), hash12(id + 7.0));
    alb = mix(alb, float3(0.02), win);
    rough = mix(rough, 0.08, win);
    emi += win * on * wc * (0.45 + 0.8 * hash12(id + 3.0));
}
"""

    const val LIGHTING = """
const float PI = 3.14159265;
float3 srgbToLinear(float3 c) { return c * c * (c * 0.3 + 0.7); }
float3 linearToSrgb(float3 c) {
    c = clamp(c, 0.0, 1.0);
    float3 lo = c * 12.92;
    float3 hi = 1.055 * pow(c, float3(1.0 / 2.4)) - 0.055;
    return float3(c.r <= 0.0031308 ? lo.r : hi.r, c.g <= 0.0031308 ? lo.g : hi.g, c.b <= 0.0031308 ? lo.b : hi.b);
}
float3 aces(float3 x) {
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;
    return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
}
float3 fresnelSchlick(float c, float3 f0) { return f0 + (1.0 - f0) * pow(clamp(1.0 - c, 0.0, 1.0), 5.0); }
float ggxD(float nh, float a) { float a2 = a * a; float d = nh * nh * (a2 - 1.0) + 1.0; return a2 / (PI * d * d + 1e-7); }
float smithG(float nv, float nl, float r) { float k = (r + 1.0) * (r + 1.0) / 8.0; return (nv / (nv * (1.0 - k) + k)) * (nl / (nl * (1.0 - k) + k)); }
// Cook-Torrance GGX + Lambert, energy-conserving: kd = (1-F)(1-metal)
float3 brdf(float3 n, float3 v, float3 l, float3 alb, float rough, float metal, float clear) {
    float3 h = normalize(v + l);
    float nl = max(dot(n, l), 0.0);
    float nv = max(dot(n, v), 1e-4);
    float nh = max(dot(n, h), 0.0);
    float vh = max(dot(v, h), 0.0);
    float r = max(rough, 0.04);
    float3 f0 = mix(float3(0.04), alb, metal);
    float3 F = fresnelSchlick(vh, f0);
    float3 spec = ggxD(nh, r * r) * smithG(nv, nl, r) * F / (4.0 * nv * nl + 1e-4);
    float3 kd = (1.0 - F) * (1.0 - metal);
    float3 res = (kd * alb / PI + spec) * nl;
    if (clear > 0.0) {
        float Fc = 0.04 + 0.96 * pow(1.0 - vh, 5.0);
        res = res * (1.0 - Fc * clear) + float3(ggxD(nh, 0.0025) * smithG(nv, nl, 0.05) * Fc / (4.0 * nv * nl + 1e-4) * nl * clear);
    }
    return res;
}
float3 cosDir(float2 r, float3 n) {
    float a = 6.2831853 * r.x;
    float u = 2.0 * r.y - 1.0;
    return normalize(n + float3(sqrt(max(0.0, 1.0 - u * u)) * float2(cos(a), sin(a)), u));
}
"""
}
