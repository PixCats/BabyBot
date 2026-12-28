package baby.bot.draw.three

// ============================================================
// GLSL-only shader code for the GLES renderer (assets):
//   mesh G-buffer fetch + decode     glTF models drawn by the rasteriser
//   sun shadow map (PCF)             models cast shadows on everything
//   HDRI lookups                     background, glossy reflections
//   texture arrays (triplanar)       Poly Haven PBR materials on SDFs
//   heightfield terrain              real elevation tiles
// The AGSL fallback gets the HOOKS_AGSL stubs instead, so the shared
// templates in Compiler compile on both back ends.
// ============================================================

object ShaderGl {

    // hooks used by the shared templates - AGSL versions do nothing
    const val HOOKS_AGSL = """
float marchCap() { return 1e10; }
float sunShadowMap(float3 p, float3 n) { return 1.0; }
"""
    const val HOOKS2_AGSL = """
bool meshHit(int b, inout float2 h) { return false; }
void meshSurf(out float3 n, out float3 alb, out float rough, out float metal, out float3 emi, out float4 ext) {
    n = float3(0.0, 1.0, 0.0); alb = float3(0.5); rough = 0.5; metal = 0.0; emi = float3(0.0); ext = float4(0.0);
}
float meshAO(bool mh) { return 1.0; }
"""

    // ---- meshes (G-buffer written by the raster pass) --------------------
    const val MESH_GLOBALS = """
uniform highp sampler2D uG0;
uniform highp sampler2D uG1;
uniform highp sampler2D uG2;
uniform highp sampler2D uG3;
uniform float2 uJit;
uniform float3 uLens;
float gMeshT = 1e10;
float3 gMN = float3(0.0, 1.0, 0.0);
float3 gMA = float3(0.5);
float gMR = 0.5;
float gMM = 0.0;
float3 gME = float3(0.0);
float gMAO = 1.0;
bool gPrimary = false;
float3 octDecode(float3 rgb) {
    uvec3 b = uvec3(round(clamp(rgb, 0.0, 1.0) * 255.0));
    uint qx = (b.r << 4u) | (b.g >> 4u);
    uint qy = ((b.g & 15u) << 8u) | b.b;
    float2 e = float2(float(qx), float(qy)) / 4095.0 * 2.0 - 1.0;
    float3 v = float3(e.xy, 1.0 - abs(e.x) - abs(e.y));
    float t = max(-v.z, 0.0);
    v.x += (v.x >= 0.0) ? -t : t;
    v.y += (v.y >= 0.0) ? -t : t;
    return normalize(v);
}
void meshFetch(float2 fc, float3 rd) {
    ivec2 ic = ivec2(fc);
    float4 g0 = texelFetch(uG0, ic, 0);
    gPrimary = true;
    if (g0.a < 0.5) { gMeshT = 1e10; return; }
    float zc = dot(g0.rgb, float3(1.0, 1.0 / 255.0, 1.0 / 65025.0)) * TMAX;
    gMeshT = zc / max(dot(rd, uCamF), 1e-4);
    float4 g1 = texelFetch(uG1, ic, 0);
    float4 g2 = texelFetch(uG2, ic, 0);
    float4 g3 = texelFetch(uG3, ic, 0);
    gMA = g1.rgb * g1.rgb;
    gMR = g1.a;
    gMN = octDecode(g2.rgb);
    gMAO = g2.a;
    gME = g3.rgb / max(1.0 - g3.rgb, float3(0.004));
    gMM = g3.a;
}
float marchCap() {
    float c = gPrimary ? gMeshT + 0.05 : 1e10;
    gPrimary = false;
    return c;
}
"""
    const val MESH_HOOKS = """
bool meshHit(int b, inout float2 h) {
    if (b == 0 && gMeshT < h.x) { h = float2(gMeshT, 0.0); return true; }
    return false;
}
void meshSurf(out float3 n, out float3 alb, out float rough, out float metal, out float3 emi, out float4 ext) {
    n = gMN; alb = gMA; rough = gMR; metal = gMM; emi = gME; ext = float4(0.0);
}
float meshAO(bool mh) { return mh ? gMAO : 1.0; }
"""
    // GL without meshes: only the cap stub (gPrimary unused)
    const val NO_MESH_GL = """
float marchCap() { return 1e10; }
"""

    const val SHADOW_MAP = """
uniform highp sampler2DShadow uShadow;
uniform highp mat4 uSunVP;
uniform float uShadowTexel;
float sunShadowMap(float3 p, float3 n) {
    float4 q = uSunVP * float4(p + n * SM_NBIAS, 1.0);
    float3 c = q.xyz / q.w * 0.5 + 0.5;
    if (c.x <= 0.0 || c.y <= 0.0 || c.x >= 1.0 || c.y >= 1.0 || c.z >= 1.0) { return 1.0; }
    float z = c.z - SM_BIAS;
    float o = uShadowTexel * 1.25;
    float s = texture(uShadow, float3(c.xy, z));
    s += texture(uShadow, float3(c.xy + float2(o, o * 0.4), z));
    s += texture(uShadow, float3(c.xy + float2(-o * 0.4, o), z));
    s += texture(uShadow, float3(c.xy + float2(-o, -o * 0.4), z));
    s += texture(uShadow, float3(c.xy + float2(o * 0.4, -o), z));
    return s / 5.0;
}
"""
    const val NO_SHADOW_MAP = """
float sunShadowMap(float3 p, float3 n) { return 1.0; }
"""

    // ---- HDRI ------------------------------------------------------------
    const val ENV = """
uniform highp sampler2D uEnv;
float2 envUv(float3 d) {
    float u = 0.5 + atan(d.x, -d.z) / 6.2831853 + ENV_ROT;
    return float2(fract(u), acos(clamp(d.y, -1.0, 1.0)) / 3.14159265);
}
float3 envLod(float3 d, float lod) { return textureLod(uEnv, envUv(d), lod).rgb; }
float3 envIrr(float3 n) {
    float3 c = SH0 * 0.282095;
    c += SH1 * (0.488603 * n.y) + SH2 * (0.488603 * n.z) + SH3 * (0.488603 * n.x);
    c += SH4 * (1.092548 * n.x * n.y) + SH5 * (1.092548 * n.y * n.z) + SH6 * (0.315392 * (3.0 * n.z * n.z - 1.0));
    c += SH7 * (1.092548 * n.x * n.z) + SH8 * (0.546274 * (n.x * n.x - n.y * n.y));
    return max(c, float3(0.0));
}
"""
    // after RENDER (skyCol / ambient were renamed to skyColProc / ambientProc)
    const val ENV_WRAP = """
float3 skyCol(float3 rd, float withSun) {
    if (ENV_BG < 0.5) { return skyColProc(rd, withSun); }
    float3 c = envLod(rd, ENV_BLUR * (ENV_LODS - 1.0)) * ENV_INT;
    if (SUN_ON > 0.5) {
        float sd = max(dot(rd, SUN_DIR), 0.0);
        c += withSun * SUN_COL * smoothstep(0.99975 - 0.00025 * SUN_SIZE, 0.99985, sd) * 300.0;
    }
    return c;
}
float3 ambient(float3 n) { return envIrr(n) * (AMB / 3.14159265); }
float3 envRefl(float3 d, float rough) { return envLod(d, rough * (ENV_LODS - 1.0)) * ENV_INT; }
"""
    const val NO_ENV_REFL = """
float3 envRefl(float3 d, float rough) { return mix(skyCol(d, 0.0), ambient(d) / max(AMB, 0.05) * 0.6, rough); }
"""

    // ---- texture arrays: Poly Haven PBR on SDF surfaces --------------------
    const val TEX = """
uniform mediump sampler2DArray uMatAlb;
uniform mediump sampler2DArray uMatNrm;
uniform mediump sampler2DArray uMatArm;
float texLod(float3 p, float T) {
    float px = length(p - uCamPos) * 2.0 * uTan / uRes.y;
    return log2(max(px * TEXSIZE / T, 1e-4));
}
// triplanar albedo / ARM / whiteout normal blend
void triTex(float3 p, inout float3 n, float L, float T, float rOv, float mOv, inout float3 alb, out float rough, out float metal, inout float cav) {
    float3 w = abs(n); w = w * w; w = w * w; w /= (w.x + w.y + w.z + 1e-5);
    float lod = texLod(p, T);
    float3 ux = float3(p.zy / T, L); float3 uy = float3(p.xz / T, L); float3 uz = float3(p.xy / T, L);
    float3 a = textureLod(uMatAlb, ux, lod).rgb * w.x + textureLod(uMatAlb, uy, lod).rgb * w.y + textureLod(uMatAlb, uz, lod).rgb * w.z;
    float3 r = textureLod(uMatArm, ux, lod).rgb * w.x + textureLod(uMatArm, uy, lod).rgb * w.y + textureLod(uMatArm, uz, lod).rgb * w.z;
    float3 tx = textureLod(uMatNrm, ux, lod).xyz * 2.0 - 1.0;
    float3 ty = textureLod(uMatNrm, uy, lod).xyz * 2.0 - 1.0;
    float3 tz = textureLod(uMatNrm, uz, lod).xyz * 2.0 - 1.0;
    float3 sg = float3(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0, n.z >= 0.0 ? 1.0 : -1.0);
    tx.x *= sg.x; ty.x *= sg.y; tz.x *= -sg.z;
    float3 nx = float3(tx.xy + n.zy, abs(tx.z) * n.x);
    float3 ny = float3(ty.xy + n.xz, abs(ty.z) * n.y);
    float3 nz = float3(tz.xy + n.xy, abs(tz.z) * n.z);
    n = normalize(nx.zyx * w.x + ny.xzy * w.y + nz.xyz * w.z);
    alb *= a;
    cav *= r.r;
    rough = (rOv >= 0.0) ? rOv : r.g;
    metal = (mOv >= 0.0) ? mOv : r.b;
}
// top-down layer with a second, larger repeat far away (hides tiling on big terrain)
void planarTex(float3 p, inout float3 n, float L, float T, out float3 alb, out float3 arm) {
    float lod = texLod(p, T);
    float3 u1 = float3(p.xz / T, L);
    float3 u2 = float3(p.xz / (T * 6.3) + 0.37, L);
    float far = smoothstep(T * 4.0, T * 30.0, length(p - uCamPos));
    alb = mix(textureLod(uMatAlb, u1, lod).rgb, textureLod(uMatAlb, u2, lod - 2.65).rgb, far * 0.75);
    arm = mix(textureLod(uMatArm, u1, lod).rgb, textureLod(uMatArm, u2, lod - 2.65).rgb, far * 0.75);
    float3 tn = mix(textureLod(uMatNrm, u1, lod).xyz, textureLod(uMatNrm, u2, lod - 2.65).xyz, far * 0.75) * 2.0 - 1.0;
    float3 t = normalize(float3(1.0, 0.0, 0.0) - n * n.x);
    float3 bt = cross(n, t);
    // texture rows run along +z (top row first), so the map's "up" (+green) is -z = bt
    n = normalize(t * tn.x + bt * tn.y + n * max(tn.z, 0.1));
}
"""

    // ---- real terrain heightfield -------------------------------------------
    const val HF = """
uniform highp sampler2D uHeight;
uniform mediump sampler2D uHNorm;
float hfRaw(float2 xz) {
    float2 g = clamp((xz / HF_SIZE + 0.5) * (HF_N - 1.0), float2(0.0), float2(HF_N - 1.001));
    ivec2 i = ivec2(g);
    float2 f = g - float2(i);
    float a = texelFetch(uHeight, i, 0).r;
    float b = texelFetch(uHeight, i + ivec2(1, 0), 0).r;
    float c = texelFetch(uHeight, i + ivec2(0, 1), 0).r;
    float d = texelFetch(uHeight, i + ivec2(1, 1), 0).r;
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y) + HF_SHIFT;
}
float3 terrainN(float2 xz) {
    float2 uv = ((xz / HF_SIZE + 0.5) * (HF_N - 1.0) + 0.5) / HF_N;
    return normalize(texture(uHNorm, uv).xyz * 2.0 - 1.0);
}
"""
}
