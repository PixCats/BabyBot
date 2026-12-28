package baby.bot.draw.three

import baby.bot.draw.math.Vec3
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================
// Scene compiler: Scene3D -> one AGSL program.
//   map(p)    scene distance + material id, with bounding-box culling
//   getMat()  material switch (procedural patterns, snow, wet)
//   shade()   PBR (Cook-Torrance) / toon / illustration
//   main()    camera, jitter, DOF, exposure, ACES, sRGB, depth mode
// Only constants come from the scene; all code paths are ours and all
// loops have literal bounds (GPU-watchdog safe).
// ============================================================

class Compiled3D(val source: String, val tmax: Float, val lights: Int, val functions: Int,
                 private val glBody: String = source, val hasMesh: Boolean = false, val hasEnv: Boolean = false,
                 val hasTex: Boolean = false, val hasHeight: Boolean = false) {
    // The same program as GLSL ES 3.00, for our own EGL context on a worker
    // thread (the AGSL path compiles on HWUI's render thread, which freezes
    // the app UI while a big scene shader compiles).
    // The GL body also carries the asset features (models, HDRI, textures, real terrain).
    val glsl: String by lazy {
        val body = glBody.replace("half4 main(float2 fc)", "vec4 bdMain(vec2 fc)")
        "#version 300 es\nprecision highp float;\nprecision highp int;\n" +
            "#define float2 vec2\n#define float3 vec3\n#define float4 vec4\n#define half float\n#define half2 vec2\n#define half3 vec3\n#define half4 vec4\n" +
            "#define float2x2 mat2\n#define float3x3 mat3\n#define float4x4 mat4\n" +
            body + "\nout vec4 bdOut;\nvoid main() { bdOut = bdMain(gl_FragCoord.xy); }\n"
    }
}

object Compiler {

    fun f(x: Float): String {
        if (!x.isFinite()) return "0.0"
        if (abs(x) < 1e-7f) return "0.0"
        var s = String.format(Locale.US, "%.6f", x)
        s = s.trimEnd('0')
        if (s.endsWith(".")) s += "0"
        if (s == "-0.0") s = "0.0"
        return s
    }
    // tiny and huge numbers too (f() has 6 decimals)
    private fun num(x: Float): String { if (abs(x) in 0.01f..1000f || x == 0f || !x.isFinite()) return f(x); val s = String.format(Locale.US, "%.7e", x); return s }
    fun v3(v: Vec3) = "float3(${f(v.x)}, ${f(v.y)}, ${f(v.z)})"

    private class Ctx {
        val globals = StringBuilder()
        val polys = HashMap<String, String>()
        val defs = HashMap<Sdf.Def, String>()
        // river / lake outline functions already in globals
        val waterFns = HashSet<String>()
        var terrain: TerrainSpec? = null
        var waterAmp = 0.08f
        var fnCount = 0
        var gl = false
    }

    private class Fn(val ctx: Ctx) {
        val sb = StringBuilder()
        var n = 0
        fun tmp(prefix: String = "t") = "$prefix${n++}"
        fun line(s: String) { sb.append("    ").append(s).append('\n') }
    }

    fun compile(sc: Scene3D): Compiled3D {
        val agsl = build(sc, false)
        val gl = build(sc, true)
        val a = sc.assets
        return Compiled3D(agsl.first, agsl.second, sc.lights.size, gl.third, gl.first,
            a.meshes.isNotEmpty(), a.env != null, a.layers.isNotEmpty(), sc.terrain?.real == true)
    }

    // gl = the GLES variant (asset features on); returns (source, tmax, functions)
    private fun build(sc: Scene3D, gl: Boolean): Triple<String, Float, Int> {
        val ctx = Ctx()
        ctx.gl = gl
        ctx.terrain = sc.terrain
        val map = Fn(ctx)
        map.line("float2 res = float2(1e10, -1.0);")
        for (o in sc.objects) {
            val b = o.bounds
            if (o.unbounded || !b.isFinite()) {
                val r = emit(o.sdf, "p", 0, map)
                map.line("res = opU(res, $r);")
            } else {
                val bb = b.grow(0.02f)
                map.line("if (sdAabb(p, ${v3(bb.center)}, ${v3(bb.half)}) < res.x) {")
                val r = emit(o.sdf, "p", 0, map)
                map.line("    res = opU(res, $r);")
                map.line("}")
            }
        }
        map.line("return res;")

        // scene bounds for early ray clipping (only if nothing is unbounded)
        val anyUnbounded = sc.objects.any { it.unbounded }
        val sb = sc.sceneBounds()
        val mb = if (gl) sc.assets.meshBounds() else null
        val all = listOfNotNull(sb, mb).reduceOrNull { x, y -> x.union(y) }
        var tmax = when {
            anyUnbounded -> 600f
            all != null -> ((all.center - sc.camera.pos).length() + all.radius() * 1.2f).coerceIn(5f, 2000f)
            else -> 100f
        }
        // models far away still need depth room; real terrain is kilometres wide
        if (mb != null) tmax = max(tmax, ((mb.center - sc.camera.pos).length() + mb.radius() * 1.2f).coerceAtMost(20_000f))
        if (sc.terrain?.real == true) tmax = max(tmax, (sc.terrain.size * 2.3f).coerceAtMost(40_000f))
        val hasMesh = gl && sc.assets.meshes.isNotEmpty()
        val hasEnv = gl && sc.assets.env != null
        val hasTex = gl && sc.assets.layers.isNotEmpty()
        val hasHf = gl && sc.terrain?.real == true

        val out = StringBuilder()
        out.append(UNIFORMS)
        out.append(ShaderLib.NOISE).append(ShaderLib.SDF).append(ShaderLib.PATTERNS).append(ShaderLib.LIGHTING)
        out.append(constants(sc, tmax, sb, anyUnbounded))
        if (gl) out.append(glConstants(sc, hasMesh, hasEnv, hasTex, hasHf))
        // hooks the shared templates call (march cap, model shadows)
        if (!gl) out.append(ShaderGl.HOOKS_AGSL)
        else {
            out.append(if (hasMesh) ShaderGl.MESH_GLOBALS else ShaderGl.NO_MESH_GL)
            out.append(if (hasMesh) ShaderGl.SHADOW_MAP else ShaderGl.NO_SHADOW_MAP)
            if (hasEnv) out.append(ShaderGl.ENV)
            if (hasTex) out.append(ShaderGl.TEX)
            if (hasHf) out.append(ShaderGl.HF)
        }
        sc.terrain?.let { out.append(terrainFn(it, hasHf, gl)) }
        out.append(ctx.globals)
        out.append("float2 map(float3 p) {\n").append(map.sb).append("}\n")
        out.append(materialFn(sc, ctx, hasTex, hasHf))
        out.append(if (hasEnv) RENDER.replace("float3 skyCol(float3 rd, float withSun) {", "float3 skyColProc(float3 rd, float withSun) {")
            .replace("float3 ambient(float3 n) {", "float3 ambientProc(float3 n) {") else RENDER)
        out.append(if (hasEnv) ShaderGl.ENV_WRAP else ShaderGl.NO_ENV_REFL)
        out.append(if (hasMesh) ShaderGl.MESH_HOOKS else ShaderGl.HOOKS2_AGSL)
        out.append(lightsFn(sc))
        out.append(when (sc.render.style) { "toon", "illustration" -> STYLIZED; else -> if (sc.render.pathTrace) PATH else REALISTIC })
        out.append(if (hasMesh) MAIN.replace(MAIN_JITTER, MAIN_JITTER_MESH).replace(MAIN_LENS, MAIN_LENS_MESH).replace(MAIN_DEPTH, MAIN_DEPTH_MESH) else MAIN)
        return Triple(out.toString(), tmax, ctx.fnCount)
    }

    // constants only the GLES variant has
    private fun glConstants(sc: Scene3D, hasMesh: Boolean, hasEnv: Boolean, hasTex: Boolean, hasHf: Boolean): String {
        val o = StringBuilder()
        fun c(n: String, v: String) { o.append("const float $n = $v;\n") }
        c("HAS_MESH", if (hasMesh) "1.0" else "0.0")
        if (hasMesh) {
            val mb = sc.assets.meshBounds()
            val ext = mb?.radius() ?: 10f
            // normal-offset and depth bias in world units, scaled with the shadow box
            c("SM_NBIAS", f((ext * 2f / 2048f * 1.5f).coerceIn(0.002f, 0.5f)))
            c("SM_BIAS", "0.0015")
        }
        if (hasEnv) {
            val e = sc.assets.env!!
            c("ENV_INT", f(e.intensity)); c("ENV_ROT", f(e.map.rotationDeg / 360f)); c("ENV_LODS", f(e.map.levels.size.toFloat()))
            c("ENV_BG", if (e.background) "1.0" else "0.0"); c("ENV_BLUR", f(e.blur))
            for (k in 0 until 9) o.append("const float3 SH$k = float3(${f(e.map.sh[k * 3] * e.intensity)}, ${f(e.map.sh[k * 3 + 1] * e.intensity)}, ${f(e.map.sh[k * 3 + 2] * e.intensity)});\n")
        }
        if (hasTex) c("TEXSIZE", f(TEX_LAYER_SIZE(sc.assets.layers.size).toFloat()))
        if (hasHf) {
            val t = sc.terrain!!; val hf = t.hf!!
            c("HF_N", f(hf.n.toFloat())); c("HF_SIZE", f(hf.size)); c("HF_SHIFT", f(t.shift))
        }
        return o.toString()
    }

    // texture-array layer size: smaller layers when there are many
    fun TEX_LAYER_SIZE(layers: Int) = if (layers > 4) 512 else 1024

    /** Only the shapes, for other renderers (GLSL ES 3.00): helpers + one `vec2 <name><i>(vec3 p)` per tree = distance, material. */
    fun shapes(list: List<Sdf>, name: String): String {
        val ctx = Ctx().also { it.gl = true }; val fns = StringBuilder()
        list.forEachIndexed { i, s -> val fn = Fn(ctx); val r = emit(s, "p", 0, fn); fns.append("float2 $name$i(float3 p) {\n").append(fn.sb).append("    return $r;\n}\n") }
        return "#define float2 vec2\n#define float3 vec3\n#define float4 vec4\n#define float3x3 mat3\n" + ShaderLib.NOISE + ShaderLib.SDF + ctx.globals + fns
    }

    // ---- IR -> code ---------------------------------------------------
    private fun emit(s: Sdf, p: String, mat: Int, fn: Fn): String {
        val t = fn.tmp()
        when (s) {
            is Sdf.Sphere -> fn.line("float2 $t = float2(sdSphere($p, ${f(s.r)}), ${f(mat.toFloat())});")
            is Sdf.Box -> fn.line("float2 $t = float2(sdBox($p, ${v3(s.h)}, ${f(min(s.round, min(s.h.x, min(s.h.y, s.h.z))))}), ${f(mat.toFloat())});")
            is Sdf.CylinderY -> fn.line("float2 $t = float2(sdCylY($p, ${f(s.r)}, ${f(s.hh)}, ${f(min(s.round, min(s.r, s.hh)))}), ${f(mat.toFloat())});")
            is Sdf.ConeY -> fn.line("float2 $t = float2(sdConeY($p, ${f(s.hh)}, ${f(s.r1)}, ${f(s.r2)}), ${f(mat.toFloat())});")
            is Sdf.Capsule -> fn.line("float2 $t = float2(sdCapsule($p, ${v3(s.a)}, ${v3(s.b)}, ${f(s.r)}), ${f(mat.toFloat())});")
            is Sdf.RoundCone -> {
                if ((s.b - s.a).length() < 1e-4f) fn.line("float2 $t = float2(sdSphere($p - ${v3(s.a)}, ${f(max(s.r1, s.r2))}), ${f(mat.toFloat())});")
                else fn.line("float2 $t = float2(sdRoundCone($p, ${v3(s.a)}, ${v3(s.b)}, ${f(s.r1)}, ${f(s.r2)}), ${f(mat.toFloat())});")
            }
            is Sdf.Torus -> fn.line("float2 $t = float2(sdTorus($p, ${f(s.major)}, ${f(s.minor)}), ${f(mat.toFloat())});")
            is Sdf.Ellipsoid -> fn.line("float2 $t = float2(sdEllipsoid($p, ${v3(s.r)}), ${f(mat.toFloat())});")
            is Sdf.Octahedron -> fn.line("float2 $t = float2(sdOctahedron($p, ${f(s.s)}), ${f(mat.toFloat())});")
            is Sdf.Pyramid -> fn.line("float2 $t = float2(sdPyramid($p, ${f(s.h)}, ${f(s.b)}), ${f(mat.toFloat())});")
            is Sdf.Ground -> fn.line("float2 $t = float2($p.y - ${f(s.level)}, ${f(mat.toFloat())});")
            is Sdf.Extrude -> {
                val pf = poly(s.poly, fn.ctx)
                fn.line("float2 $t = float2(sdExtrude($pf($p.xy), $p.z, ${f(s.hd)}, ${f(s.round)}), ${f(mat.toFloat())});")
            }
            is Sdf.Revolve -> {
                val pf = poly(s.profile, fn.ctx)
                fn.line("float2 $t = float2($pf(float2(length($p.xz), $p.y)), ${f(mat.toFloat())});")
            }
            is Sdf.Terrain -> {
                val sp = s.spec
                val styleK = when (sp.style) { "mountains", "valley" -> 0.55f; "dunes" -> 0.9f; "flat" -> 1f; else -> 0.8f }
                val hf = sp.hf
                // real heights: Lipschitz bound from the steepest slope in the grid, plus the fine
                // relief and the water banks (steeper than the bound let the rays step through:
                // holes and a floating slab of land)
                val bedSlope = sp.beds.maxOfOrNull { kotlin.math.max(WaterShape.MAXS, (it.depth + WaterShape.LIP) / it.bank) } ?: 0f
                val steep = if (hf != null) kotlin.math.max(hf.maxSlope + (if (sp.detailC != null) 0.9f else 0f), bedSlope) else 0f
                val lip = if (hf != null && fn.ctx.gl) (0.9f / sqrt(1f + steep * steep)).coerceIn(0.12f, 0.85f)
                    else (styleK / sqrt(1f + (2.5f * sp.height / sp.scale) * (2.5f * sp.height / sp.scale))).coerceIn(0.2f, 0.85f)
                fn.line("float2 $t = float2(($p.y - terrainH($p.xz)) * ${f(lip)}, ${f(mat.toFloat())});")
            }
            is Sdf.WaterPlane -> {
                val sh = s.shape
                if (sh == null) fn.line("float2 $t = float2(sdBox($p - float3(0.0, ${f(s.level - 0.3f)}, 0.0), float3(${f(s.half)}, 0.3, ${f(s.halfZ)}), 0.0), ${f(mat.toFloat())});")
                else {
                    // the slab cut to the river / lake outline
                    val nm = "wsdW${sh.id}"
                    if (fn.ctx.waterFns.add(nm)) fn.ctx.globals.append(sh.glsl(nm, { x -> f(x) }, fn.ctx.gl))
                    fn.line("float2 $t = float2(max(sdBox($p - float3(0.0, ${f(s.level - 0.3f)}, 0.0), float3(${f(s.half)}, 0.3, ${f(s.halfZ)}), 0.0), $nm($p.xz + float2(${f(s.ox)}, ${f(s.oz)})) - 0.05), ${f(mat.toFloat())});")
                }
            }
            is Sdf.Union -> {
                fn.line("float2 $t = float2(1e10, -1.0);")
                val cull = s.k == 0f && s.kids.size >= 3
                for (k in s.kids) {
                    val big = cull && k.countNodes() >= 3 && k.bounds().isFinite()
                    if (big) {
                        val bb = k.bounds().grow(0.01f)
                        fn.line("if (sdAabb($p, ${v3(bb.center)}, ${v3(bb.half)}) < $t.x) {")
                        val r = emit(k, p, mat, fn)
                        fn.line("    $t = opU($t, $r);")
                        fn.line("}")
                    } else {
                        val r = emit(k, p, mat, fn)
                        if (s.k > 0f) fn.line("$t = ($t.y < -0.5) ? $r : opSU($t, $r, ${f(s.k)});")
                        else fn.line("$t = opU($t, $r);")
                    }
                }
            }
            is Sdf.Subtract -> {
                val a = emit(s.a, p, mat, fn); val b = emit(s.b, p, mat, fn)
                when {
                    s.k > 0f -> fn.line("float2 $t = opSS($a, $b, ${f(s.k)});")
                    s.cutMat -> fn.line("float2 $t = opSc($a, $b);")
                    else -> fn.line("float2 $t = opS($a, $b);")
                }
            }
            is Sdf.Intersect -> {
                val a = emit(s.a, p, mat, fn); val b = emit(s.b, p, mat, fn)
                if (s.k > 0f) fn.line("float2 $t = opSI($a, $b, ${f(s.k)});") else fn.line("float2 $t = opI($a, $b);")
            }
            is Sdf.Squash -> { val q = fn.tmp("q"); fn.line("float3 $q = $p / ${v3(s.v)};"); val c = emit(s.child, q, mat, fn); fn.line("float2 $t = float2($c.x * ${f(min(s.v.x, min(s.v.y, s.v.z)))}, $c.y);") }
            is Sdf.Own -> {
                val h = s.shape.helpers; if (h.isNotEmpty() && fn.ctx.waterFns.add(h)) fn.ctx.globals.append(h)
                val code = s.shape.code("@") { x -> num(x) }; val nm = fn.ctx.polys.getOrPut(code) { "own${fn.ctx.polys.size}shape".also { n -> fn.ctx.globals.append(code.replace("float @(", "float $n(")) } }
                fn.line("float2 $t = float2($nm($p), ${f(mat.toFloat())});")
            }
            is Sdf.Round -> { val c = emit(s.child, p, mat, fn); fn.line("float2 $t = float2($c.x - ${f(s.r)}, $c.y);") }
            is Sdf.Shell -> { val c = emit(s.child, p, mat, fn); fn.line("float2 $t = float2(abs($c.x) - ${f(s.t)}, $c.y);") }
            is Sdf.Displace -> {
                val c = emit(s.child, p, mat, fn)
                val k = 1f / (1f + 1.5f * abs(s.amp) * s.freq)
                fn.line("float2 $t = float2(($c.x + ${f(s.amp)} * (vnoise3($p * ${f(s.freq)} + ${f(s.seed * 1.37f)}) * 2.0 - 1.0)) * ${f(k)}, $c.y);")
            }
            is Sdf.Twist -> {
                val q = fn.tmp("q")
                fn.line("float3 $q = $p; $q.xz = rot2($p.xz, ${f(s.k)} * $p.y);")
                val c = emit(s.child, q, mat, fn)
                fn.line("float2 $t = float2($c.x * 0.6, $c.y);")
            }
            is Sdf.Bend -> {
                val q = fn.tmp("q")
                fn.line("float3 $q = $p; $q.xy = rot2($p.xy, ${f(s.k)} * $p.x);")
                val c = emit(s.child, q, mat, fn)
                fn.line("float2 $t = float2($c.x * 0.6, $c.y);")
            }
            is Sdf.Mirror -> {
                val q = fn.tmp("q")
                val ax = "xyz"[s.axis.coerceIn(0, 2)]
                fn.line("float3 $q = $p; $q.$ax = abs($q.$ax);")
                val c = emit(s.child, q, mat, fn)
                fn.line("float2 $t = $c;")
            }
            is Sdf.Repeat -> {
                val q = fn.tmp("q")
                fn.line("float3 $q = $p;")
                val counts = intArrayOf(s.nx, s.ny, s.nz)
                val sp = floatArrayOf(s.spacing.x, s.spacing.y, s.spacing.z)
                for (a in 0 until 3) {
                    if (counts[a] <= 1 || sp[a] <= 0f) continue
                    val ax = "xyz"[a]
                    fn.line("$q.$ax += ${f((counts[a] - 1) * sp[a] / 2f)}; $q.$ax -= ${f(sp[a])} * clamp(floor($q.$ax / ${f(sp[a])} + 0.5), 0.0, ${f((counts[a] - 1).toFloat())});")
                }
                val c = emit(s.child, q, mat, fn)
                fn.line("float2 $t = $c;")
            }
            is Sdf.Scatter -> emitScatter(s, p, mat, fn, t)
            is Sdf.Xform -> {
                val q = fn.tmp("q")
                val inv = s.r.conjugate().toMat4()
                val ident = inv.isIdentity(1e-6f)
                val tr = if (s.t.length() < 1e-7f) p else "($p - ${v3(s.t)})"
                val rot = if (ident) tr else "float3x3(${f(inv.m[0])}, ${f(inv.m[1])}, ${f(inv.m[2])}, ${f(inv.m[4])}, ${f(inv.m[5])}, ${f(inv.m[6])}, ${f(inv.m[8])}, ${f(inv.m[9])}, ${f(inv.m[10])}) * $tr"
                val sc = if (abs(s.s - 1f) < 1e-6f) rot else "($rot) / ${f(s.s)}"
                fn.line("float3 $q = $sc;")
                val c = emit(s.child, q, mat, fn)
                if (abs(s.s - 1f) < 1e-6f) fn.line("float2 $t = $c;") else fn.line("float2 $t = float2($c.x * ${f(s.s)}, $c.y);")
            }
            is Sdf.Mat -> { val c = emit(s.child, p, s.id, fn); fn.line("float2 $t = $c;") }
            is Sdf.MatBox -> {
                val c = emit(s.child, p, mat, fn)
                val q = fn.tmp("q")
                fn.line("float2 $t = $c;")
                fn.line("float3 $q = abs($p - ${v3(s.c)}) - ${v3(s.h)}; if (max($q.x, max($q.y, $q.z)) < 0.0) { $t.y = ${f(s.id.toFloat())}; }")
            }
            is Sdf.MatAbove -> {
                val c = emit(s.child, p, mat, fn)
                val ax = "xyz"[s.axis.coerceIn(0, 2)]
                fn.line("float2 $t = $c; if ($p.$ax > ${f(s.value)}) { $t.y = ${f(s.id.toFloat())}; }")
            }
            is Sdf.Ref -> {
                val name = fn.ctx.defs.getOrPut(s.def) {
                    val nm = "def${fn.ctx.defs.size}"
                    val df = Fn(fn.ctx)
                    val r = emit(s.def.body, "p", mat, df)
                    fn.ctx.globals.append("float2 $nm(float3 p) {\n").append(df.sb).append("    return $r;\n}\n")
                    fn.ctx.fnCount++
                    nm
                }
                fn.line("float2 $t = $name($p);")
            }
        }
        return t
    }

    private fun emitScatter(s: Sdf.Scatter, p: String, mat: Int, fn: Fn, t: String) {
        val cid = fn.tmp("cid"); val lq = fn.tmp("lq")
        val cb = s.child.bounds()
        val foot = max(max(abs(cb.min.x), abs(cb.max.x)), max(abs(cb.min.z), abs(cb.max.z))) * (1f + s.scaleVar)
        val gap = max(0.05f, s.cell / 2 - foot - s.jitter * s.cell)
        val o = s.origin
        val cell = f(s.cell)
        fn.line("float2 $cid = clamp(floor(($p.xz - float2(${f(o.x)}, ${f(o.z)})) / $cell), float2(0.0), float2(${f((s.nx - 1).toFloat())}, ${f((s.nz - 1).toFloat())}));")
        fn.line("float2 $lq = $p.xz - float2(${f(o.x)}, ${f(o.z)}) - $cid * $cell;")
        // this cell AND its neighbour across the nearest border are evaluated, so the
        // bound for everything else is the distance to the OTHER borders: a ray running
        // along a cell border (the image's centre column, often) no longer crawls
        val bd = fn.tmp("bd"); val ax = fn.tmp("ax"); val cid2 = fn.tmp("cid")
        fn.line("float2 $bd = min($lq, float2($cell) - $lq);")
        fn.line("bool $ax = $bd.x < $bd.y;")
        fn.line("float2 $cid2 = clamp($cid + ($ax ? float2(($lq.x < ${f(s.cell / 2)}) ? -1.0 : 1.0, 0.0) : float2(0.0, ($lq.y < ${f(s.cell / 2)}) ? -1.0 : 1.0)), float2(0.0), float2(${f((s.nx - 1).toFloat())}, ${f((s.nz - 1).toFloat())}));")
        // lower bound for the neighbours: distance to this cell's border, or the
        // height above the tallest instance (rays high above a forest step fast)
        val topY = cb.max.y * (1f + s.scaleVar) + 2f
        val groundY = if (s.onTerrain && fn.ctx.terrain != null) "terrainH(float2(${f(o.x)}, ${f(o.z)}) + ($cid + 0.5) * $cell)" else f(o.y)
        // outside the scatter area the clamped cell says nothing: use the distance to the
        // area itself, or far rays crawl in tiny steps, run out and "hit" thin air (v0.2 sky streaks)
        val dq = fn.tmp("dq")
        fn.line("float2 $dq = abs($p.xz - float2(${f(o.x + s.nx * s.cell / 2)}, ${f(o.z + s.nz * s.cell / 2)})) - float2(${f(s.nx * s.cell / 2)}, ${f(s.nz * s.cell / 2)});")
        val other = "max(min($ax ? $bd.y : $bd.x, $cell - ($ax ? $bd.x : $bd.y)), 0.0)"
        // the bound is not a surface: material -2 (march never stops on it)
        fn.line("float2 $t = float2(max(max($other + ${f(gap)}, length(max($dq, float2(0.0)))), $p.y - ($groundY + ${f(topY)})), -2.0);")
        // ONE copy of the instance code in a 2-pass loop (the shader stays small and
        // the driver's compile stays fast); pass 2 = the neighbour cell
        val k = fn.tmp("k"); val cv = fn.tmp("cv")
        fn.line("for (int $k = 0; $k < 2; $k++) {")
        fn.line("    float2 $cv = ($k == 0) ? $cid : $cid2;")
        fn.line("    if ($k == 1 && $cid2 == $cid) { break; }")
        val use = fn.tmp("use"); val cc = fn.tmp("cc"); val q = fn.tmp("q"); val scv = fn.tmp("s")
        fn.line("    bool $use = hash12($cv + ${f(s.seed + 7.31f)}) < ${f(s.density)};")
        if (s.variants > 1) fn.line("    $use = $use && (floor(hash12($cv * 1.17 + ${f(s.seed + 1.7f)}) * ${f(s.variants.toFloat())}) == ${f(s.variant.toFloat())});")
        fn.line("    float2 $cc = float2(${f(o.x)}, ${f(o.z)}) + ($cv + 0.5) * $cell;")
        for (e in s.exclude.take(16)) {
            fn.line("    if ($cc.x > ${f(e[0])} && $cc.x < ${f(e[2])} && $cc.y > ${f(e[1])} && $cc.y < ${f(e[3])}) { $use = false; }")
        }
        fn.line("    if ($use) {")
        fn.line("    $cc += (hash22($cv + ${f(s.seed + 3.1f)}) - 0.5) * ${f(2f * s.jitter * s.cell)};")
        val gy = if (s.onTerrain && fn.ctx.terrain != null) "terrainH($cc) - 0.15" else f(o.y)
        fn.line("    float $scv = 1.0 + (hash12($cv + ${f(s.seed + 5.7f)}) - 0.5) * ${f(2f * s.scaleVar)};")
        fn.line("    float3 $q = $p - float3($cc.x, $gy, $cc.y);")
        if (s.rotate) fn.line("    $q.xz = rot2($q.xz, hash12($cv + ${f(s.seed + 9.2f)}) * 6.2831853);")
        fn.line("    $q /= $scv;")
        val c = emit(s.child, q, mat, fn)
        fn.line("    if ($c.x * $scv < $t.x) { $t = float2($c.x * $scv, $c.y); }")
        fn.line("    }")
        fn.line("}")
    }

    // polygon SDF, unrolled per edge (no arrays in AGSL loops)
    private fun poly(pts0: List<FloatArray>, ctx: Ctx): String {
        val pts = pts0.take(64)
        val key = pts.joinToString(";") { "${f(it[0])},${f(it[1])}" }
        ctx.polys[key]?.let { return it }
        val name = "poly${ctx.polys.size}"
        val sb = StringBuilder()
        sb.append("float $name(float2 q) {\n")
        sb.append("    float2 e; float2 w; float2 b; bool c1; bool c2; bool c3;\n")
        sb.append("    float d = dot(q - float2(${f(pts[0][0])}, ${f(pts[0][1])}), q - float2(${f(pts[0][0])}, ${f(pts[0][1])}));\n")
        sb.append("    float s = 1.0;\n")
        val n = pts.size
        for (i in 0 until n) {
            val vi = pts[i]; val vj = pts[(i + n - 1) % n]
            sb.append("    e = float2(${f(vj[0] - vi[0])}, ${f(vj[1] - vi[1])}); w = q - float2(${f(vi[0])}, ${f(vi[1])});\n")
            sb.append("    b = w - e * clamp(dot(w, e) / ${f(max(1e-8f, (vj[0] - vi[0]) * (vj[0] - vi[0]) + (vj[1] - vi[1]) * (vj[1] - vi[1])))}, 0.0, 1.0); d = min(d, dot(b, b));\n")
            sb.append("    c1 = q.y >= ${f(vi[1])}; c2 = q.y < ${f(vj[1])}; c3 = e.x * w.y > e.y * w.x;\n")
            sb.append("    if ((c1 && c2 && c3) || (!c1 && !c2 && !c3)) { s = -s; }\n")
        }
        sb.append("    return s * sqrt(d);\n}\n")
        ctx.globals.append(sb)
        ctx.polys[key] = name
        ctx.fnCount++
        return name
    }

    private fun terrainFn(t: TerrainSpec, hf: Boolean, gl: Boolean = false): String {
        val sb = StringBuilder()
        sb.append("float terrainH(float2 xz) {\n")
        if (hf) {
            sb.append("    float h = hfRaw(xz)" + (if (t.detailC != null) " + tDetail(xz)" else "") + ";\n")
        } else {
        sb.append("    float2 q = xz / ${f(t.scale)} + float2(${f(t.seed * 13.1f)}, ${f(t.seed * 7.7f)});\n")
        when (if (t.real) "hills" else t.style) {
            "mountains" -> sb.append("    float n0 = fbm2(q, 5.0); float r = 1.0 - abs(n0 * 2.0 - 1.0); float n = r * r;\n")
            // valley: a flat floor along z (for a river or lake), mountains on both sides and behind
            "valley" -> {
                // a valley of its own from the seed: angle, bend, uneven walls, peaks along the
                // ridges (TerrainSpec.valley - the CPU mirror uses the same numbers)
                val vp = t.valley
                sb.append("    float n0 = fbm2(q, 5.0); float r = 1.0 - abs(n0 * 2.0 - 1.0);\n")
                sb.append("    float2 vv = float2(${f(kotlin.math.cos(vp[0]))} * xz.x - ${f(kotlin.math.sin(vp[0]))} * xz.y, ${f(kotlin.math.sin(vp[0]))} * xz.x + ${f(kotlin.math.cos(vp[0]))} * xz.y);\n")
                sb.append("    float ax = vv.x - ${f(vp[1])} * (sin(vv.y / ${f(vp[2])} + ${f(vp[3])}) - ${f(kotlin.math.sin(vp[3]))});\n")
                sb.append("    float side = smoothstep(${f(t.size * vp[6])}, ${f(t.size * vp[7])}, abs(ax)) * (ax < 0.0 ? ${f(vp[4])} : ${f(vp[5])});\n")
                sb.append("    float ramp = clamp(max(side, smoothstep(${f(t.size * 0.25f)}, ${f(t.size * 0.9f)}, -vv.y)), 0.0, 1.0);\n")
                sb.append("    float big = fbm2(q * 0.35, 3.0);\n")
                sb.append("    float n = 0.04 * fbm2(q * 2.0, 3.0) + pow(ramp, 1.25) * (0.45 + 0.35 * n0 + 0.3 * r * r) / 1.1 * (0.6 + 0.4 * big);\n")
            }
            "dunes" -> sb.append("    float n = (0.5 + 0.5 * sin(q.x * 3.0 + vnoise(q) * 3.0)) * 0.6 + fbm2(q, 2.0) * 0.4;\n")
            "flat" -> sb.append("    float n = fbm2(q, 3.0) * 0.15;\n")
            else -> sb.append("    float n = fbm2(q, 4.0);\n")
        }
        // (real terrain without GLES: a stand-in of the same relief)
        sb.append("    float h = ${f(t.base)} + n * ${f(if (t.real) t.height * 0.6f else t.height)};\n")
        }
        if (t.flatRadius > 0f) {
            sb.append("    float dd = length(xz - float2(${f(t.flatCenter.x)}, ${f(t.flatCenter.z)}));\n")
            sb.append("    float tt = clamp((dd - ${f(t.flatRadius)}) / ${f(t.flatRadius * 0.8f + 1f)}, 0.0, 1.0);\n")
            sb.append("    h = ${f(t.flatCenter.y)} + (h - ${f(t.flatCenter.y)}) * (tt * tt * (3.0 - 2.0 * tt));\n")
        }
        // water beds (same formula as WaterShape.dig). Only near the water: past the
        // reach of its valley the land is already higher than the valley slope.
        val top = t.base + t.height + 1f
        for (b in t.beds) {
            // the bowl rises as slope*d + CURVE*d^2: where it passes the highest land
            val dh = max(top - b.level, 1f)
            val reach = (if (dh <= b.gdc) ((-b.slope + kotlin.math.sqrt(b.slope * b.slope + 4f * WaterShape.CURVE * dh)) / (2f * WaterShape.CURVE)) else b.dc + (dh - b.gdc) / WaterShape.MAXS).coerceIn(2f, 4000f)
            val bx = b.box
            sb.append("    if (abs(xz.x - ${f((bx[0] + bx[2]) / 2)}) < ${f((bx[2] - bx[0]) / 2 + reach)} && abs(xz.y - ${f((bx[1] + bx[3]) / 2)}) < ${f((bx[3] - bx[1]) / 2 + reach)}) {\n")
            sb.append("      float wd = wsdT${b.id}(xz);\n")
            sb.append("      float wt = clamp((wd + ${f(b.bank)}) / ${f(b.bank)}, 0.0, 1.0);\n")
            sb.append("      float bw = wd < ${f(b.dc)} ? (${f(b.slope)} + ${f(WaterShape.CURVE)} * wd) * wd : ${f(b.gdc)} + ${f(WaterShape.MAXS)} * (wd - ${f(b.dc)});\n")
            sb.append("      float pr = wd < 0.0 ? ${f(b.level - b.depth)} + ${f(b.depth + WaterShape.LIP)} * (wt * wt * (3.0 - 2.0 * wt)) : ${f(b.level + WaterShape.LIP)} + bw;\n")
            sb.append("      h = min(h, pr); }\n")
        }
        sb.append("    return h;\n}\n")
        // the shape functions go before terrainH
        val shapes = StringBuilder()
        t.detailC?.let { c ->
            // fine relief on real terrain (TerrainSpec.detail mirrors it)
            shapes.append("float tDetail(float2 xz) {\n")
            shapes.append("    float d = length(xz - float2(${f(c.x)}, ${f(c.z)}));\n")
            shapes.append("    float fade = smoothstep(${f(TerrainSpec.DETAIL_IN0)}, ${f(TerrainSpec.DETAIL_IN1)}, d) * (1.0 - smoothstep(${f(TerrainSpec.DETAIL_OUT0)}, ${f(TerrainSpec.DETAIL_OUT1)}, d));\n")
            shapes.append("    if (fade <= 0.0) { return 0.0; }\n")
            shapes.append("    float a = fbm2(xz / 16.0 + float2(31.7, 17.3), 4.0);\n")
            shapes.append("    float b = fbm2(xz / 4.5 + float2(3.1, 9.7), 3.0);\n")
            shapes.append("    return fade * ((a - 0.5) * ${f(TerrainSpec.DETAIL_AMP)} + (b - 0.5) * ${f(TerrainSpec.DETAIL_AMP * 0.3f)});\n}\n")
        }
        for (b in t.beds) shapes.append(b.glsl("wsdT${b.id}", { x -> f(x) }, gl))
        return shapes.toString() + sb.toString()
    }

    // ---- materials ------------------------------------------------------
    private fun materialFn(sc: Scene3D, ctx: Ctx, tex: Boolean, hf: Boolean): String {
        val sb = StringBuilder()
        sb.append("void getMat(float id, float3 p, inout float3 n, out float3 alb, out float rough, out float metal, out float3 emi, out float4 ext) {\n")
        sb.append("    alb = float3(0.5); rough = 0.5; metal = 0.0; emi = float3(0.0); ext = float4(0.0);\n")
        sb.append("    float3 c2 = float3(0.5); float cav = 1.0; float snowA = 0.0; float wetA = 0.0; float sc = 1.0; float3 snowC = float3(-1.0);\n")
        val list = sc.materials.list
        list.forEachIndexed { i, m0 ->
            // textures only exist on the GLES path; AGSL gets the plain stand-in
            val m = if (m0.textured && !tex && m0.pattern != Pattern.TERRAIN) m0.untextured() else m0
            sb.append(if (i == 0) "    if" else "    else if").append(" (id < ${f(i + 0.5f)}) {\n")
            val a = Materials3D.linear(m.color); val b2 = Materials3D.linear(m.color2)
            sb.append("        alb = ${v3(a)}; c2 = ${v3(b2)}; rough = ${f(m.rough)}; metal = ${f(m.metal)}; sc = ${f(m.scale)};\n")
            if (m.emissiveStrength > 0f && m.emissive != 0) sb.append("        emi = ${v3(Materials3D.linear(m.emissive) * m.emissiveStrength)};\n")
            sb.append("        ext = float4(${f(m.clearcoat)}, ${f(m.transmission)}, ${f(m.sss)}, ${f(m.sheen)}); snowA = ${f(m.snow)}; wetA = ${f(m.wet)};\n")
            if (tex && m.textured && m.pattern != Pattern.TERRAIN) {
                val tint = if (m.texTint != 0) Materials3D.linear(m.texTint) else Vec3.ONE
                sb.append("        alb = ${v3(tint)};\n")
                sb.append("        triTex(p, n, ${f(m.texLayers[0].toFloat())}, ${f(m.texTile.firstOrNull()?.takeIf { it > 0f } ?: 2f)}, ${f(m.rough)}, ${f(m.metal)}, alb, rough, metal, cav);\n")
            } else
            when (m.pattern) {
                Pattern.NONE -> {}
                Pattern.FACADE -> sb.append("        patFacade(p, n, sc, c2, alb, rough, cav, emi, ${f(m.lit)});\n")
                Pattern.WINLIT -> if (m.lit > 0f) sb.append("        patWinLit(p, ${f(m.lit)}, alb, emi);\n")
                Pattern.WATER -> {
                    val amp = if (sc.objects.any { it.label == "water" && it.unbounded }) 0.18f else 0.07f
                    sb.append("        float2 we = float2(0.04, 0.0); float wh = fbm2(p.xz * 1.3, 4.0); float whx = fbm2((p.xz + we.xy) * 1.3, 4.0); float whz = fbm2((p.xz + we.yx) * 1.3, 4.0);\n")
                    sb.append("        n = normalize(float3(-(whx - wh) * ${f(amp / 0.04f)}, 1.0, -(whz - wh) * ${f(amp / 0.04f)}));\n")
                }
                Pattern.TERRAIN -> {
                    val tr = sc.terrain
                    val snowline = when {
                        tr?.real == true -> tr.base + tr.height * 0.78f
                        tr?.style == "mountains" || tr?.style == "valley" -> tr.base + tr.height * 0.72f
                        else -> 1e4f
                    }
                    // real terrain: smooth normals from the elevation grid (the SDF gradient shows the grid cells)
                    if (hf && tr != null) {
                        if (tr.flatRadius > 0f) sb.append("        float tb = clamp((length(p.xz - float2(${f(tr.flatCenter.x)}, ${f(tr.flatCenter.z)})) - ${f(tr.flatRadius)}) / ${f(tr.flatRadius * 0.8f + 1f)}, 0.0, 1.0);\n")
                        else sb.append("        float tb = 1.0;\n")
                        // the ground a lake / river dug: its own (SDF) normal, not the grid's
                        if (tr.beds.isNotEmpty()) sb.append("        tb *= 1.0 - clamp(abs(hfRaw(p.xz)" + (if (tr.detailC != null) " + tDetail(p.xz)" else "") + " - terrainH(p.xz)) * 2.0, 0.0, 1.0);\n")
                        if (tr.detailC != null) {
                            // the fine relief tilts the smooth grid normal
                            sb.append("        float3 gn = terrainN(p.xz);\n")
                            sb.append("        float dd0 = tDetail(p.xz); float ddx = (tDetail(p.xz + float2(0.5, 0.0)) - dd0) * 2.0; float ddz = (tDetail(p.xz + float2(0.0, 0.5)) - dd0) * 2.0;\n")
                            sb.append("        gn = normalize(gn / max(gn.y, 0.05) - float3(ddx, 0.0, ddz));\n")
                            sb.append("        n = normalize(mix(n, gn, tb));\n")
                        } else sb.append("        n = normalize(mix(n, terrainN(p.xz), tb));\n")
                    }
                    sb.append("        float3 ga = ${v3(Materials3D.linear(baby.bot.draw.core.Colors.parse("#4e7a2e")!!))}; float gr = 0.95; float gc = 1.0;\n")
                    sb.append("        patGrass(p, n, 1.0, ${v3(Materials3D.linear(baby.bot.draw.core.Colors.parse("#2d4a19")!!))}, ga, gr, gc);\n")
                    sb.append("        float3 ra = ${v3(Materials3D.linear(baby.bot.draw.core.Colors.parse("#7a746c")!!))}; float rr = 0.9; float rc = 1.0;\n")
                    sb.append("        patRock(p, n, 1.0, ${v3(Materials3D.linear(baby.bot.draw.core.Colors.parse("#3f3b36")!!))}, ra, rr, rc);\n")
                    // photo layers (GLES): grass and snow top-down, rock triplanar on slopes
                    val L = if (tex) m.texLayers else emptyList()
                    fun lay(k: Int) = L.getOrNull(k)?.takeIf { it >= 0 }
                    fun tile(k: Int) = m.texTile.getOrNull(k)?.takeIf { it > 0f } ?: 2f
                    val big = if (tr?.real == true) 4f else 1f
                    // grass layer: top-down on gentle ground, triplanar where it gets steep (it
                    // smeared into vertical streaks on valley walls)
                    lay(0)?.let { l -> sb.append("        { float3 ng = n; float3 aa; float3 rm; planarTex(p, ng, ${f(l.toFloat())}, ${f(tile(0) * big)}, aa, rm); ga = aa; gr = rm.g; gc = rm.r;\n" +
                        "          if (n.y < 0.9) { float3 nt = n; float3 ta = float3(1.0); float tr0; float tm0; float tc0 = 1.0; triTex(p, nt, ${f(l.toFloat())}, ${f(tile(0) * big)}, -1.0, -1.0, ta, tr0, tm0, tc0); float tw = smoothstep(0.9, 0.7, n.y); ga = mix(ga, ta, tw); gr = mix(gr, tr0, tw); gc = mix(gc, tc0, tw); } }\n") }
                    lay(1)?.let { l -> sb.append("        { float3 nr = n; float3 aa = float3(1.0); float r0; float m0; float c0 = 1.0; triTex(p, nr, ${f(l.toFloat())}, ${f(tile(1) * big)}, -1.0, -1.0, aa, r0, m0, c0); ra = aa; rr = r0; rc = c0; }\n") }
                    sb.append("        float rk = smoothstep(0.22, 0.42, 1.0 - n.y + (vnoise(p.xz * ${f(if (tr?.real == true) 0.03f else 0.3f)}) - 0.5) * 0.25);\n")
                    sb.append("        alb = mix(ga, ra, rk); rough = mix(gr, rr, rk); cav = mix(gc, rc, rk);\n")
                    lay(3)?.let { l -> sb.append("        { float3 ns = n; float3 aa; float3 rm; planarTex(p, ns, ${f(l.toFloat())}, ${f(tile(3) * big)}, aa, rm); float sa = (1.0 - smoothstep(${f((tr?.base ?: 0f) + 1f)}, ${f((tr?.base ?: 0f) + 6f)}, p.y)) * (1.0 - rk); alb = mix(alb, aa, sa); rough = mix(rough, rm.g, sa); }\n") }
                    lay(2)?.let { l -> sb.append("        { float3 nn = n; float3 aa; float3 rm; planarTex(p, nn, ${f(l.toFloat())}, ${f(tile(2) * big)}, aa, rm); snowC = aa; }\n") }
                    sb.append("        snowA = max(snowA, smoothstep(${f(snowline - 2f)}, ${f(snowline + 2f)}, p.y + vnoise(p.xz * 0.2) * 4.0) * (1.0 - smoothstep(0.55, 0.75, 1.0 - n.y)));\n")
                }
                else -> sb.append("        ${m.pattern.fn}(p, n, sc, c2, alb, rough, cav);\n")
            }
            sb.append("    }\n")
        }
        sb.append("""
    if (snowA > 0.0) {
        float sn = smoothstep(0.3, 0.7, n.y + (vnoise3(p * 3.1) - 0.5) * 0.45 - (1.0 - snowA) * 0.5) * min(1.0, snowA * 1.4);
        alb = mix(alb, (snowC.x >= 0.0) ? snowC : float3(0.86, 0.9, 0.96) * (0.92 + 0.08 * vnoise3(p * 23.0)), sn);
        rough = mix(rough, 0.62, sn); metal *= 1.0 - sn; ext.z = max(ext.z, sn * 0.55); cav = mix(cav, 1.0, sn * 0.8);
    }
    if (wetA > 0.0 || WET > 0.0) {
        float wa = max(wetA, WET) * smoothstep(0.5, 0.85, n.y);
        float puddle = smoothstep(0.45, 0.6, fbm2(p.xz * 0.45, 3.0));
        alb *= 1.0 - 0.4 * wa;
        rough = mix(rough, 0.04, wa * (0.45 + 0.55 * puddle));
    }
    alb *= cav;
}
""")
        return sb.toString()
    }

    // ---- lights (unrolled) ----------------------------------------------
    private fun lightsFn(sc: Scene3D): String {
        val sb = StringBuilder()
        val n = sc.lights.size
        // light data through selector functions so the shading code below has
        // ONE shadow/BRDF call site (drivers inline every call site)
        fun sel(name: String, type: String, vals: List<String>, def: String) {
            sb.append("$type $name(int i) {\n")
            vals.forEachIndexed { i, v -> sb.append("    if (i == $i) { return $v; }\n") }
            sb.append("    return $def;\n}\n")
        }
        sel("lightPos", "float3", sc.lights.map { v3(it.pos) }, "float3(0.0)")
        sel("lightCol", "float3", sc.lights.map { v3(it.color) }, "float3(0.0)")
        sel("lightPow", "float", sc.lights.map { f(it.power) }, "0.0")
        sel("lightRad", "float", sc.lights.map { f(it.radius) }, "0.1")
        sb.append("const int NLIGHTS = $n;\n")
        sb.append("""float3 pointLights(float3 p, float3 n, float3 v, float3 alb, float rough, float metal, float clear, float shadowsOn, float toon) {
    float3 c = float3(0.0);
    for (int i = 0; i < 8; i++) {
        if (i >= NLIGHTS) { break; }
        float3 L = lightPos(i) - p;
        float d2 = dot(L, L);
        float3 l = L * inversesqrt(max(d2, 1e-6));
        float nl = dot(n, l);
        float pw = lightPow(i);
        if (nl <= 0.0 || d2 > pw * 400.0) { continue; }
        float r = lightRad(i);
        float att = pw / (d2 + r * r + 0.05);
        float sh = 1.0;
        if (shadowsOn > 0.5 && i < 3) { sh = softShadow(p + n * 0.004, l, 0.02, sqrt(d2) - r - 0.05, 16.0); }
        if (toon > 0.5) { c += alb * lightCol(i) * min(att, 1.5) * smoothstep(0.1, 0.2, nl * sh); }
        else { c += brdf(n, v, l, alb, rough, metal, clear) * lightCol(i) * att * sh; }
    }
    return c;
}
float3 lightGlow(float3 ro, float3 rd, float t) {
    float3 g = float3(0.0);
    for (int i = 0; i < 8; i++) {
        if (i >= NLIGHTS) { break; }
        float r = lightRad(i);
        float3 lv = lightPos(i) - ro;
        float s0 = dot(lv, rd);
        float3 cp = lv - rd * s0;
        float dd = sqrt(dot(cp, cp) + max(0.02, r * r * 4.0));
        g += lightCol(i) * lightPow(i) * (atan((t - s0) / dd) - atan(-s0 / dd)) / dd;
    }
    return g * (FOG_D + 0.0015) * 0.08;
}
""")
        return sb.toString()
    }

    private fun constants(sc: Scene3D, tmax: Float, sb: Aabb?, unbounded: Boolean): String {
        val w = sc.world; val r = sc.render
        val skyMode = when (w.skyType) { "night" -> 1; "studio" -> 2; "overcast" -> 3; "none", "transparent" -> 4; else -> 0 }
        val o = StringBuilder()
        fun c(n: String, v: String) { o.append("const float $n = $v;\n") }
        fun c3(n: String, v: Vec3) { o.append("const float3 $n = ${v3(v)};\n") }
        c3("SUN_DIR", w.sunDir.normalized()); c3("SUN_COL", w.sunColor * w.sunPower)
        c("SUN_ON", if (w.sunPower > 0.001f) "1.0" else "0.0"); c("SUN_SIZE", f(w.sunSize)); c("SUN_K", f((14f / w.sunSize).coerceIn(3f, 40f)))
        c3("SKY_ZEN", w.zenith); c3("SKY_HOR", w.horizon); c3("GND_COL", w.groundColor)
        c("AMB", f(w.ambient)); c("FOG_D", f(w.fogDensity)); c("FOG_H", f(w.fogHeight)); c3("FOG_COL", w.fogColor)
        c("CLOUDS", f(w.clouds)); c("STARS", f(w.stars)); c3("MOON_DIR", w.moonDir.normalized()); c("MOON_SIZE", f(w.moonSize))
        c("NIGHT", if (w.night) "1.0" else "0.0"); c("SKY_MODE", f(skyMode.toFloat())); c("SKY_ALPHA", if (w.transparent) "0.0" else "1.0")
        c("WET", f(w.wet)); c("TMAX", f(tmax)); c("STEP", "0.8")
        c("STYLE", when (r.style) { "toon" -> "1.0"; "illustration" -> "2.0"; else -> "0.0" })
        c("BOUNDED", if (!unbounded && sb != null) "1.0" else "0.0")
        val b = sb?.grow(0.5f) ?: Aabb.around(Vec3.ZERO, Vec3.all(1f))
        c3("BMIN", b.min); c3("BMAX", b.max)
        c("BOUNCES", f(r.bounces.toFloat()))
        // shadow rays: village scale by default, kilometres over real terrain
        val realT = sc.terrain?.takeIf { it.real }
        c("SH_STEP", f(if (realT != null) (realT.size * 0.006f).coerceIn(0.8f, 60f) else 0.8f))
        c("SH_TMAX", f(if (realT != null) (realT.size * 0.8f).coerceIn(80f, 20000f) else 80f))
        c("OUTLINE_PX", f(if (r.outline > 0f) r.outline else if (r.style == "realistic" || r.style == "pathtraced") 0f else 1.4f))
        return o.toString()
    }

    // ---- code templates -----------------------------------------------------
    private const val UNIFORMS = """
uniform float2 uRes;
uniform float2 uOffset;
uniform float uFrame;
uniform float uMode;
uniform float3 uCamPos;
uniform float3 uCamR;
uniform float3 uCamU;
uniform float3 uCamF;
uniform float uTan;
uniform float uAperture;
uniform float uFocus;
uniform float uExposure;
uniform float uMaxSteps;
uniform float uShadowSteps;
"""

    // shared render helpers. Loop bounds are literals; uMaxSteps/uShadowSteps cut them short.
    private const val RENDER = """
float2 march(float3 ro, float3 rd, out float edge) {
    float tmin = 0.01;
    float tmax = TMAX;
    edge = 1e9;
    if (BOUNDED > 0.5) {
        float2 bb = rayBox(ro, rd, BMIN, BMAX);
        if (bb.x > bb.y || bb.y < 0.0) { return float2(TMAX, -1.0); }
        tmin = max(tmin, bb.x);
        tmax = min(tmax, bb.y);
    }
    // a model in front of the primary ray: stop marching at its depth
    tmax = min(tmax, marchCap());
    float t = tmin;
    float m = -1.0;
    float lastD = 1e9;
    float lastM = -1.0;
    float ph = 1e9;
    float pt = 0.0;
    bool desc = true;
    for (int i = 0; i < 240; i++) {
        if (float(i) >= uMaxSteps) { break; }
        float2 h = map(ro + rd * t);
        float eps = 0.0003 * t + 0.0002;
        if (h.x < eps && h.y > -1.5) { m = h.y; break; }
        if (h.x > ph && desc) { edge = min(edge, ph / max(pt, 0.05)); }
        desc = h.x < ph;
        ph = h.x;
        pt = t;
        lastD = h.x;
        lastM = h.y;
        // on a scatter bound (not a surface) take a minimum stride that grows with distance:
        // rays running along a cell border would otherwise crawl and stop short of the ground
        t += max(h.x, (h.y < -1.5) ? 0.02 + 0.003 * t : eps) * STEP;
        if (t > tmax) { break; }
    }
    if (m < -0.5 && t <= tmax && lastD < 0.006 * t + 0.01) { m = lastM; }
    if (m < -0.5) { t = TMAX; }
    return float2(t, m);
}
float3 calcNormal(float3 p, float t) {
    float e = 0.0006 + 0.0004 * t;
    float3 n = float3(0.0);
    for (int i = 0; i < 4; i++) {
        float3 k = float3(0.0);
        if (i == 0) { k = float3(1.0, -1.0, -1.0); }
        else if (i == 1) { k = float3(-1.0, -1.0, 1.0); }
        else if (i == 2) { k = float3(-1.0, 1.0, -1.0); }
        else { k = float3(1.0, 1.0, 1.0); }
        n += k * map(p + k * e).x;
    }
    return normalize(n);
}
float softShadow(float3 ro, float3 rd, float tmin, float tmax, float k) {
    float res = 1.0;
    float t = tmin;
    float ph = 1e10;
    for (int i = 0; i < 64; i++) {
        if (float(i) >= uShadowSteps) { break; }
        float h = map(ro + rd * t).x;
        float y = h * h / (2.0 * ph);
        float d = sqrt(max(h * h - y * y, 0.0));
        res = min(res, k * d / max(1e-4, t - y));
        ph = h;
        t += clamp(h, 0.012, SH_STEP);
        if (res < 0.002 || t > tmax) { break; }
    }
    res = clamp(res, 0.0, 1.0);
    return res * res * (3.0 - 2.0 * res);
}
float calcAO(float3 p, float3 n) {
    float occ = 0.0;
    float sca = 1.0;
    for (int i = 0; i < 5; i++) {
        float h = 0.02 + 0.16 * float(i) / 4.0;
        float d = map(p + n * h).x;
        occ += (h - d) * sca;
        sca *= 0.9;
    }
    return clamp(1.0 - 2.2 * occ, 0.0, 1.0);
}
float3 skyCol(float3 rd, float withSun) {
    float y = rd.y;
    float3 col;
    if (SKY_MODE > 1.5 && SKY_MODE < 2.5) {
        return mix(SKY_HOR * 0.8, SKY_ZEN, clamp(y * 0.5 + 0.5, 0.0, 1.0));
    }
    float up = clamp(y, 0.0, 1.0);
    col = mix(SKY_HOR, SKY_ZEN, pow(up, 0.5));
    if (y < 0.0) { col = mix(SKY_HOR, GND_COL * 0.5 + SKY_HOR * 0.3, clamp(-y * 4.0, 0.0, 1.0)); }
    float sd = max(dot(rd, SUN_DIR), 0.0);
    if (NIGHT < 0.5) {
        col += SUN_COL * (0.035 * pow(sd, 5.0) + 0.12 * pow(sd, 64.0));
        col += withSun * SUN_COL * smoothstep(0.99975 - 0.00025 * SUN_SIZE, 0.99985, sd) * 14.0;
    } else {
        float md = max(dot(rd, MOON_DIR), 0.0);
        col += float3(0.85, 0.9, 1.0) * (withSun * smoothstep(0.99955 - 0.0002 * MOON_SIZE, 0.99975, md) * 2.5 * MOON_SIZE + 0.04 * pow(md, 24.0));
        if (STARS > 0.0 && y > 0.02) {
            float3 sp = rd * 260.0;
            float h = hash13(floor(sp));
            float st = step(1.0 - 0.006 * STARS, h);
            col += st * (0.25 + 0.75 * hash13(floor(sp) + 3.0)) * float3(0.9, 0.93, 1.0) * smoothstep(0.02, 0.15, y) * 1.5;
        }
    }
    if (CLOUDS > 0.0 && y > 0.0) {
        float2 uv = rd.xz / (y + 0.12) * 1.1;
        float c = fbm2(uv + 3.0, 5.0);
        float thr = 1.0 - CLOUDS * 0.75;
        float cov = smoothstep(thr - 0.12, thr + 0.28, c);
        float3 cc = (NIGHT > 0.5) ? float3(0.02, 0.025, 0.04) : mix(SKY_HOR, float3(1.0), 0.55) * (0.7 + 0.45 * pow(sd, 3.0)) + SUN_COL * 0.04;
        col = mix(col, cc, cov * smoothstep(0.0, 0.2, y));
    }
    return col;
}
float3 ambient(float3 n) {
    float3 skyA = mix(SKY_HOR, SKY_ZEN, 0.6);
    return AMB * mix(GND_COL * 0.45 + skyA * 0.1, skyA * 1.15, clamp(0.5 + 0.5 * n.y, 0.0, 1.0));
}
float fogT(float3 ro, float3 rd, float t) {
    if (FOG_D <= 0.0) { return 1.0; }
    float a = FOG_D * exp(-FOG_H * max(ro.y, -10.0));
    float k = FOG_H * rd.y;
    float od = (abs(k) < 1e-4) ? a * t : a * (1.0 - exp(-k * t)) / k;
    return exp(-max(od, 0.0));
}
float3 fogCol(float3 rd) {
    float sd = max(dot(rd, SUN_DIR), 0.0);
    return FOG_COL + SUN_COL * 0.06 * pow(sd, 8.0) * (1.0 - NIGHT);
}
float3 sunDirect(float3 p, float3 n, float3 v, float3 alb, float rough, float metal, float clear, float2 px, float bounce) {
    if (SUN_ON < 0.5) { return float3(0.0); }
    float nl = dot(n, SUN_DIR);
    if (nl <= 0.0) { return float3(0.0); }
    float2 j = hash22(px * 0.613 + uFrame * 5.71 + bounce * 3.0) - 0.5;
    float3 sd = normalize(SUN_DIR + float3(j.x, 0.0, j.y) * 0.012 * SUN_SIZE);
    float sh = softShadow(p + n * (0.003 + 0.0005 * length(p - uCamPos)), sd, 0.02, SH_TMAX, SUN_K) * sunShadowMap(p, n);
    return brdf(n, v, SUN_DIR, alb, rough, metal, clear) * SUN_COL * sh;
}
"""

    private const val REALISTIC = """
float3 shade(float3 ro, float3 rd, float2 px, out float alpha) {
    float3 acc = float3(0.0);
    float3 thr = float3(1.0);
    alpha = 0.0;
    for (int b = 0; b < 3; b++) {
        if (float(b) >= BOUNCES) { break; }
        float edge;
        float2 h = march(ro, rd, edge);
        bool mh = meshHit(b, h);
        if (h.y < -0.5) {
            float3 sk = skyCol(rd, b == 0 ? 1.0 : 0.6);
            if (b == 0) { alpha = SKY_ALPHA; acc += thr * lightGlow(ro, rd, TMAX); }
            // fog only veils the sky near the horizon (it washed whole photo skies out)
            float ftS = fogT(ro, rd, TMAX * 0.5);
            float hz = pow(1.0 - clamp(rd.y, 0.0, 1.0), 8.0) * 0.4;
            acc += thr * (sk * mix(1.0, ftS, hz) + (1.0 - ftS) * hz * fogCol(rd));
            break;
        }
        if (b == 0) { alpha = 1.0; }
        float t = h.x;
        float3 p = ro + rd * t;
        float3 n; float3 alb; float rough; float metal; float3 emi; float4 ext;
        if (mh) { meshSurf(n, alb, rough, metal, emi, ext); }
        else { n = calcNormal(p, t); getMat(h.y, p, n, alb, rough, metal, emi, ext); }
        float3 v = -rd;
        if (dot(n, v) < 0.0 && ext.y <= 0.0) { n = normalize(n + v * 1.01 * abs(dot(n, v))); }
        float ft = fogT(ro, rd, t);
        acc += thr * ((1.0 - ft) * fogCol(rd) + lightGlow(ro, rd, t));
        thr *= ft;
        acc += thr * emi;
        float ao = calcAO(p, n) * meshAO(mh);
        float3 dl = sunDirect(p, n, v, alb, rough, metal, ext.x, px, float(b));
        dl += pointLights(p, n, v, alb, rough, metal, ext.x, b == 0 ? 1.0 : 0.0, 0.0);
        if (ext.z > 0.0) { dl += alb * SUN_COL * ext.z * 0.06 * (0.5 + 0.5 * dot(n, SUN_DIR)) * ao; }
        float nv = clamp(dot(n, v), 0.0, 1.0);
        float3 f0 = mix(float3(0.04), alb, metal);
        float3 Fe = f0 + (max(float3(1.0 - rough), f0) - f0) * pow(1.0 - nv, 5.0);
        float3 kd = (1.0 - Fe) * (1.0 - metal);
        acc += thr * (dl + kd * alb * ambient(n) * ao);
        if (ext.w > 0.0) { acc += thr * ext.w * alb * pow(1.0 - nv, 4.0) * ambient(n) * 0.6; }
        // thin transmissive: see through, tinted
        if (ext.y > 0.0 && float(b) < BOUNCES - 1.0) {
            float3 rdir = reflect(rd, n);
            acc += thr * Fe * skyCol(rdir, 0.0) * ao;
            float te = 0.02;
            for (int k = 0; k < 24; k++) {
                float dd = -map(p + rd * te).x;
                if (dd < 0.001) { break; }
                te += max(dd, 0.01);
            }
            thr *= mix(float3(1.0), alb, 0.6) * ext.y * (1.0 - Fe);
            ro = p + rd * (te + 0.01);
            continue;
        }
        float3 specW = Fe * (1.0 - rough * 0.85) * mix(ao, 1.0, 0.3);
        float3 rdir = reflect(rd, n);
        if (float(b) >= BOUNCES - 1.0 || max(specW.x, max(specW.y, specW.z)) < 0.03 || rough > 0.7) {
            acc += thr * specW * envRefl(rdir, rough) * (rdir.y < 0.0 ? 0.3 : 1.0);
            break;
        }
        thr *= specW;
        float2 rr = hash22(px * 1.91 + uFrame * 3.3 + float(b) * 17.0);
        float3 nd = normalize(rdir + (cosDir(rr, n) - n) * rough * rough);
        rd = (dot(nd, n) > 0.0) ? nd : rdir;
        ro = p + n * (0.004 + 0.0008 * t);
    }
    return acc;
}
"""

    // 'high' quality: real diffuse bounces (path tracing with next-event estimation)
    private const val PATH = """
float3 shade(float3 ro, float3 rd, float2 px, out float alpha) {
    float3 acc = float3(0.0);
    float3 thr = float3(1.0);
    alpha = 0.0;
    for (int b = 0; b < 3; b++) {
        if (float(b) >= BOUNCES) { break; }
        float edge;
        float2 h = march(ro, rd, edge);
        bool mh = meshHit(b, h);
        if (h.y < -0.5) {
            if (b == 0) { alpha = SKY_ALPHA; acc += thr * lightGlow(ro, rd, TMAX); }
            acc += thr * skyCol(rd, b == 0 ? 1.0 : 0.0) * (b == 0 ? 1.0 : AMB);
            break;
        }
        if (b == 0) { alpha = 1.0; }
        float t = h.x;
        float3 p = ro + rd * t;
        float3 n; float3 alb; float rough; float metal; float3 emi; float4 ext;
        if (mh) { meshSurf(n, alb, rough, metal, emi, ext); }
        else { n = calcNormal(p, t); getMat(h.y, p, n, alb, rough, metal, emi, ext); }
        float3 v = -rd;
        if (dot(n, v) < 0.0 && ext.y <= 0.0) { n = normalize(n + v * 1.01 * abs(dot(n, v))); }
        float ft = fogT(ro, rd, t);
        acc += thr * ((1.0 - ft) * fogCol(rd) + lightGlow(ro, rd, t));
        thr *= ft;
        acc += thr * emi;
        acc += thr * sunDirect(p, n, v, alb, rough, metal, ext.x, px, float(b));
        acc += thr * pointLights(p, n, v, alb, rough, metal, ext.x, b == 0 ? 1.0 : 0.0, 0.0);
        float nv = clamp(dot(n, v), 0.0, 1.0);
        float3 f0 = mix(float3(0.04), alb, metal);
        float3 Fe = f0 + (max(float3(1.0 - rough), f0) - f0) * pow(1.0 - nv, 5.0);
        float ps = clamp(max(Fe.x, max(Fe.y, Fe.z)) * (1.0 - rough * 0.5), 0.05, 0.95);
        float2 rr = hash22(px * 1.37 + uFrame * 7.77 + float(b) * 11.0);
        float2 r2 = hash22(px * 0.71 + uFrame * 3.13 + float(b) * 5.0);
        if (float(b) >= BOUNCES - 1.0) {
            float ao = calcAO(p, n) * meshAO(mh);
            acc += thr * ((1.0 - Fe) * (1.0 - metal) * alb * ambient(n) * ao + Fe * skyCol(reflect(rd, n), 0.0) * (1.0 - rough));
            break;
        }
        if (ext.y > 0.0 && r2.x < ext.y) {
            float te = 0.02;
            for (int k = 0; k < 24; k++) {
                float dd = -map(p + rd * te).x;
                if (dd < 0.001) { break; }
                te += max(dd, 0.01);
            }
            thr *= mix(float3(1.0), alb, 0.6);
            ro = p + rd * (te + 0.01);
            continue;
        }
        if (r2.y < ps) {
            float3 rdir = reflect(rd, n);
            float3 nd = normalize(rdir + (cosDir(rr, n) - n) * rough * rough);
            rd = (dot(nd, n) > 0.0) ? nd : rdir;
            thr *= Fe / ps;
        } else {
            rd = cosDir(rr, n);
            thr *= (1.0 - Fe) * (1.0 - metal) * alb / (1.0 - ps);
        }
        ro = p + n * (0.004 + 0.0008 * t);
    }
    return acc;
}
"""

    private const val STYLIZED = """
float3 shade(float3 ro, float3 rd, float2 px, out float alpha) {
    float edge;
    float2 h = march(ro, rd, edge);
    bool mh = meshHit(0, h);
    float ow = OUTLINE_PX * 2.0 * uTan / uRes.y;
    float3 ink = (STYLE > 1.5) ? float3(0.12, 0.1, 0.13) : float3(0.02);
    if (h.y < -0.5) {
        alpha = SKY_ALPHA;
        float3 sk = skyCol(rd, 1.0);
        if (STYLE > 1.5) { sk = mix(sk, float3(dot(sk, float3(0.333))), 0.25) * (0.96 + 0.06 * vnoise(px * 0.35)); }
        if (ow > 0.0 && edge < ow) { alpha = 1.0; return ink; }
        return sk + lightGlow(ro, rd, TMAX);
    }
    alpha = 1.0;
    float t = h.x;
    float3 p = ro + rd * t;
    float3 n; float3 alb; float rough; float metal; float3 emi; float4 ext;
    if (mh) { meshSurf(n, alb, rough, metal, emi, ext); }
    else { n = calcNormal(p, t); getMat(h.y, p, n, alb, rough, metal, emi, ext); }
    float3 v = -rd;
    float nl = dot(n, SUN_DIR);
    float sh = (SUN_ON > 0.5 && nl > 0.0) ? softShadow(p + n * 0.004, SUN_DIR, 0.02, SH_TMAX, SUN_K * 2.0) * sunShadowMap(p, n) : 0.0;
    float li = max(nl, 0.0) * sh;
    float3 sunN = SUN_COL / max(max(SUN_COL.x, max(SUN_COL.y, SUN_COL.z)), 1e-3);
    float3 col;
    if (STYLE < 1.5) {
        float band = 0.3 + 0.36 * smoothstep(0.05, 0.09, li) + 0.34 * smoothstep(0.55, 0.6, li);
        col = alb * (sunN * band * SUN_ON + ambient(n) * 0.5);
        float spec = smoothstep(0.55, 0.6, pow(max(dot(reflect(-SUN_DIR, n), v), 0.0), 2.0 / max(rough * rough, 0.02)) * sh);
        col += spec * (1.0 - rough) * sunN * 0.6 * SUN_ON;
        col += pow(1.0 - max(dot(n, v), 0.0), 3.0) * 0.2 * mix(SKY_HOR, SKY_ZEN, 0.5);
    } else {
        float wrap = (nl * 0.5 + 0.5) * mix(0.55, 1.0, sh);
        float q = floor(wrap * 4.0 + 0.5) / 4.0;
        wrap = mix(wrap, q, 0.55);
        float3 shadowTint = alb * float3(0.48, 0.52, 0.78);
        col = mix(shadowTint, alb * (0.75 + 0.35 * sunN), wrap) * (SUN_ON > 0.5 ? 1.0 : 0.6) + alb * ambient(n) * 0.25;
        float gray = dot(col, float3(0.333));
        col = mix(float3(gray), col, 0.85);
    }
    col += pointLights(p, n, v, alb, rough, metal, 0.0, 1.0, 1.0);
    col += emi;
    float ft = fogT(ro, rd, t);
    col = mix(fogCol(rd), col, (STYLE > 1.5) ? ft * ft : ft) + lightGlow(ro, rd, t);
    if (STYLE > 1.5) { col *= 0.95 + 0.07 * vnoise(px * 0.35) + 0.03 * vnoise(px * 2.1); }
    if (ow > 0.0 && edge < ow * (STYLE > 1.5 ? (0.7 + 0.6 * vnoise(px * 0.08)) : 1.0)) { col = mix(col, ink, 0.92); }
    return col;
}
"""

    // model scenes: one sub-pixel jitter and one lens sample per frame (the
    // rasteriser draws the whole tile with them), so models and SDFs line up
    private const val MAIN_JITTER = "    float2 jit = (uFrame < 0.5) ? float2(0.5) : hash22(px * 0.7713 + uFrame * 13.17);"
    private const val MAIN_JITTER_MESH = "    float2 jit = uJit;"
    private const val MAIN_LENS = """        float2 lr = hash22(px * 1.37 + uFrame * 7.1);
        float a = lr.x * 6.2831853;
        float rr = sqrt(lr.y) * uAperture;
        ro += (uCamR * cos(a) + uCamU * sin(a)) * rr;
        rd = normalize(fp - ro);
    }"""
    private const val MAIN_LENS_MESH = """        ro += uLens;
        rd = normalize(fp - ro);
    }
    meshFetch(fc, rd);"""
    // (sky encodes as 0.9999: an exact 1.0 would wrap to 0 = "touching the camera")
    private const val MAIN_DEPTH = "        float d = (h.y < -0.5) ? 0.9999 : clamp(h.x * dot(rd, uCamF) / TMAX, 0.0, 0.999);"
    private const val MAIN_DEPTH_MESH = "        if (gMeshT < h.x) { h = float2(gMeshT, 0.0); }\n        float d = (h.y < -0.5) ? 0.9999 : clamp(h.x * dot(rd, uCamF) / TMAX, 0.0, 0.999);"

    private const val MAIN = """
half4 main(float2 fc) {
    float2 px = fc + uOffset;
    float2 jit = (uFrame < 0.5) ? float2(0.5) : hash22(px * 0.7713 + uFrame * 13.17);
    float2 uv = (floor(px) + jit) / uRes;
    float2 ndc = float2(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0);
    ndc.x *= uRes.x / uRes.y;
    float3 rd = normalize(uCamF + (ndc.x * uCamR + ndc.y * uCamU) * uTan);
    float3 ro = uCamPos;
    if (uAperture > 0.0) {
        float3 fp = ro + rd * (uFocus / max(dot(rd, uCamF), 1e-3));
        float2 lr = hash22(px * 1.37 + uFrame * 7.1);
        float a = lr.x * 6.2831853;
        float rr = sqrt(lr.y) * uAperture;
        ro += (uCamR * cos(a) + uCamU * sin(a)) * rr;
        rd = normalize(fp - ro);
    }
    if (uMode > 0.5) {
        float edge;
        float2 h = march(ro, rd, edge);
        float d = (h.y < -0.5) ? 0.9999 : clamp(h.x * dot(rd, uCamF) / TMAX, 0.0, 0.999);
        float3 enc = fract(d * float3(1.0, 255.0, 65025.0));
        enc -= enc.yzz * float3(1.0 / 255.0, 1.0 / 255.0, 0.0);
        return half4(half3(enc), 1.0);
    }
    float alpha;
    float3 col = shade(ro, rd, px, alpha);
    col = max(col, float3(0.0)) * uExposure;
    col = aces(col);
    col = linearToSrgb(col);
    col += (hash12(px + uFrame * 1.7) - 0.5) / 255.0;
    col = clamp(col, 0.0, 1.0);
    return half4(half3(col * alpha), half(alpha));
}
"""
}
