package baby.bot.draw.three

import baby.bot.draw.math.Mat4
import baby.bot.draw.math.Quat
import baby.bot.draw.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================
// SDF intermediate representation. Generators and the model's raw
// shapes become a tree of these; the compiler turns the tree into
// AGSL. Every node knows a conservative bounding box (object space)
// so the compiler can cull whole objects per ray step.
//
// Leaves are centred on their own origin unless stated. Materials
// are integer ids into the scene's material table (MaterialTable).
// ============================================================

class Aabb(val min: Vec3, val max: Vec3) {
    val center get() = (min + max) * 0.5f
    val half get() = (max - min) * 0.5f
    fun union(o: Aabb) = Aabb(min.min(o.min), max.max(o.max))
    fun grow(r: Float) = Aabb(min - Vec3.all(r), max + Vec3.all(r))
    fun radius() = half.length()
    fun isFinite() = listOf(min.x, min.y, min.z, max.x, max.y, max.z).all { it.isFinite() && abs(it) < 1e5f }
    fun transform(m: Mat4): Aabb {
        var lo = Vec3.all(Float.MAX_VALUE); var hi = Vec3.all(-Float.MAX_VALUE)
        for (i in 0 until 8) {
            val c = Vec3(if (i and 1 == 0) min.x else max.x, if (i and 2 == 0) min.y else max.y, if (i and 4 == 0) min.z else max.z)
            val w = m.point(c)
            lo = lo.min(w); hi = hi.max(w)
        }
        return Aabb(lo, hi)
    }
    companion object {
        val INFINITE = Aabb(Vec3.all(-1e5f), Vec3.all(1e5f))
        fun around(c: Vec3, h: Vec3) = Aabb(c - h, c + h)
    }
}

sealed class Sdf {
    abstract fun bounds(): Aabb

    // ---- primitives ----
    class Sphere(val r: Float) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, Vec3.all(r)) }
    class Box(val h: Vec3, val round: Float = 0f) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, h) }
    class CylinderY(val r: Float, val hh: Float, val round: Float = 0f) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, Vec3(r, hh, r)) }
    // capped cone along Y: r1 at y=-hh, r2 at y=+hh
    class ConeY(val r1: Float, val r2: Float, val hh: Float) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, Vec3(max(r1, r2), hh, max(r1, r2))) }
    class Capsule(val a: Vec3, val b: Vec3, val r: Float) : Sdf() { override fun bounds() = Aabb(a.min(b), a.max(b)).grow(r) }
    class RoundCone(val a: Vec3, val b: Vec3, val r1: Float, val r2: Float) : Sdf() { override fun bounds() = Aabb(a.min(b), a.max(b)).grow(max(r1, r2)) }
    class Torus(val major: Float, val minor: Float) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, Vec3(major + minor, minor, major + minor)) }
    class Ellipsoid(val r: Vec3) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, r) }
    class Octahedron(val s: Float) : Sdf() { override fun bounds() = Aabb.around(Vec3.ZERO, Vec3.all(s)) }
    // square pyramid, base half-size b on y=0, apex at y=h
    class Pyramid(val h: Float, val b: Float) : Sdf() { override fun bounds() = Aabb(Vec3(-b, 0f, -b), Vec3(b, h, b)) }
    // infinite plane y = 0 (normal +Y) - only for ground
    class Ground(val level: Float) : Sdf() { override fun bounds() = Aabb(Vec3(-1e5f, -1e5f, -1e5f), Vec3(1e5f, level, 1e5f)) }
    // 2D polygon in XY extruded along Z by +-hd
    class Extrude(val poly: List<FloatArray>, val hd: Float, val round: Float = 0f) : Sdf() {
        override fun bounds(): Aabb {
            var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            for (p in poly) { x0 = minOf(x0, p[0]); x1 = maxOf(x1, p[0]); y0 = minOf(y0, p[1]); y1 = maxOf(y1, p[1]) }
            return Aabb(Vec3(x0, y0, -hd), Vec3(x1, y1, hd))
        }
    }
    // profile polygon in (radius, y) revolved around Y
    class Revolve(val profile: List<FloatArray>) : Sdf() {
        override fun bounds(): Aabb {
            var r = 0f; var y0 = Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            for (p in profile) { r = maxOf(r, abs(p[0])); y0 = minOf(y0, p[1]); y1 = maxOf(y1, p[1]) }
            return Aabb(Vec3(-r, y0, -r), Vec3(r, y1, r))
        }
    }
    // terrain heightfield (one per scene, compiled as terrainH())
    class Terrain(val spec: TerrainSpec) : Sdf() {
        override fun bounds() = Aabb(Vec3(-spec.size, spec.base - 1f, -spec.size), Vec3(spec.size, spec.base + spec.height + 1f, spec.size))
    }
    // water surface (flat SDF; waves are a normal effect in shading)
    // half: x half size, halfZ: z half size (a river is long and thin).
    // shape: a river path / lake outline the surface is cut to (world x,z; the plane
    // itself sits at (ox, oz)), so a winding river is not a rectangle of water.
    class WaterPlane(val level: Float, val half: Float, val halfZ: Float = half, val shape: WaterShape? = null, val ox: Float = 0f, val oz: Float = 0f) : Sdf() {
        override fun bounds() = Aabb(Vec3(-half, level - 0.5f, -halfZ), Vec3(half, level, halfZ))
    }

    // ---- operators ----
    class Union(val kids: List<Sdf>, val k: Float = 0f) : Sdf() {
        override fun bounds() = kids.map { it.bounds() }.reduceOrNull { a, b -> a.union(b) }?.grow(k * 0.25f) ?: Aabb.around(Vec3.ZERO, Vec3.ZERO)
    }
    // a minus b ; cutMat = cut surfaces take b's material
    class Subtract(val a: Sdf, val b: Sdf, val k: Float = 0f, val cutMat: Boolean = false) : Sdf() { override fun bounds() = a.bounds() }
    class Intersect(val a: Sdf, val b: Sdf, val k: Float = 0f) : Sdf() {
        override fun bounds(): Aabb {
            val x = a.bounds(); val y = b.bounds()
            return Aabb(x.min.max(y.min), x.max.min(y.max))
        }
    }
    class Round(val child: Sdf, val r: Float) : Sdf() { override fun bounds() = child.bounds().grow(r) }
    class Shell(val child: Sdf, val t: Float) : Sdf() { override fun bounds() = child.bounds().grow(t) }
    class Displace(val child: Sdf, val amp: Float, val freq: Float, val seed: Float) : Sdf() { override fun bounds() = child.bounds().grow(abs(amp)) }
    class Twist(val child: Sdf, val k: Float) : Sdf() {
        override fun bounds(): Aabb { val b = child.bounds(); val r = maxOf(abs(b.min.x), abs(b.max.x), abs(b.min.z), abs(b.max.z)) * 1.415f; return Aabb(Vec3(-r, b.min.y, -r), Vec3(r, b.max.y, r)) }
    }
    class Bend(val child: Sdf, val k: Float) : Sdf() { override fun bounds() = child.bounds().grow(child.bounds().radius() * minOf(1f, abs(k))) }
    class Mirror(val child: Sdf, val axis: Int) : Sdf() {
        override fun bounds(): Aabb {
            val b = child.bounds()
            fun m(lo: Float, hi: Float): Pair<Float, Float> { val e = maxOf(abs(lo), abs(hi)); return -e to e }
            return when (axis) {
                0 -> { val (a, c) = m(b.min.x, b.max.x); Aabb(Vec3(a, b.min.y, b.min.z), Vec3(c, b.max.y, b.max.z)) }
                1 -> { val (a, c) = m(b.min.y, b.max.y); Aabb(Vec3(b.min.x, a, b.min.z), Vec3(b.max.x, c, b.max.z)) }
                else -> { val (a, c) = m(b.min.z, b.max.z); Aabb(Vec3(b.min.x, b.min.y, a), Vec3(b.max.x, b.max.y, c)) }
            }
        }
    }
    // finite domain repetition: count per axis (>=1) at spacing, centred on origin
    class Repeat(val child: Sdf, val spacing: Vec3, val nx: Int, val ny: Int, val nz: Int) : Sdf() {
        override fun bounds(): Aabb {
            val b = child.bounds()
            val ext = Vec3((nx - 1) * spacing.x / 2, (ny - 1) * spacing.y / 2, (nz - 1) * spacing.z / 2)
            return Aabb(b.min - ext, b.max + ext)
        }
    }
    // jittered XZ grid of instances (forests, rocks, crowds). Cells must be
    // bigger than the child (checked by the builder).
    class Scatter(
        val child: Sdf, val origin: Vec3, val cell: Float, val nx: Int, val nz: Int,
        val density: Float, val jitter: Float, val scaleVar: Float, val rotate: Boolean,
        val onTerrain: Boolean, val seed: Float, val exclude: List<FloatArray> = emptyList(),
        val variant: Int = 0, val variants: Int = 1
    ) : Sdf() {
        override fun bounds(): Aabb {
            val b = child.bounds()
            val s = 1f + scaleVar
            val yLo = if (onTerrain) -5f else 0f; val yHi = if (onTerrain) 60f else 0f
            return Aabb(Vec3(origin.x + b.min.x * s, b.min.y * s + yLo, origin.z + b.min.z * s),
                Vec3(origin.x + nx * cell + b.max.x * s, b.max.y * s + yHi, origin.z + nz * cell + b.max.z * s))
        }
    }
    // transform: child evaluated at inv(TRS) * p, distance scaled by uniform scale
    class Xform(val child: Sdf, val t: Vec3, val r: Quat, val s: Float) : Sdf() {
        val m: Mat4 get() = Mat4.trs(t, r, Vec3.all(s))
        override fun bounds() = child.bounds().transform(m)
    }
    // materials
    /** Stretched or flattened: different sizes along x, y, z. */
    class Squash(val child: Sdf, val v: Vec3) : Sdf() { override fun bounds() = child.bounds().let { b -> Aabb(Vec3(b.min.x * v.x, b.min.y * v.y, b.min.z * v.z), Vec3(b.max.x * v.x, b.max.y * v.y, b.max.z * v.z)) } }
    /** Curves, skins, meshes and formulas (OwnShapes.kt). */
    class Own(val shape: OwnShape) : Sdf() { override fun bounds() = shape.box }
    class Mat(val child: Sdf, val id: Int) : Sdf() { override fun bounds() = child.bounds() }
    // material override inside an axis-aligned box region (local coords)
    class MatBox(val child: Sdf, val c: Vec3, val h: Vec3, val id: Int) : Sdf() { override fun bounds() = child.bounds() }
    // material override above a plane on an axis (local coords)
    class MatAbove(val child: Sdf, val axis: Int, val value: Float, val id: Int) : Sdf() { override fun bounds() = child.bounds() }
    // shared definition (deduped into one AGSL function)
    class Ref(val def: Def) : Sdf() { override fun bounds() = def.body.bounds() }

    class Def(val key: String, val body: Sdf)

    // ---- helpers ----
    fun at(x: Float, y: Float, z: Float) = Xform(this, Vec3(x, y, z), Quat.IDENTITY, 1f)
    fun at(v: Vec3) = Xform(this, v, Quat.IDENTITY, 1f)
    fun rot(q: Quat) = Xform(this, Vec3.ZERO, q, 1f)
    fun yaw(deg: Float) = Xform(this, Vec3.ZERO, Quat.axisAngle(Vec3.UP, deg), 1f)
    fun scaled(s: Float) = Xform(this, Vec3.ZERO, Quat.IDENTITY, s)
    fun mat(id: Int) = Mat(this, id)
    fun minus(o: Sdf, k: Float = 0f, cutMat: Boolean = false) = Subtract(this, o, k, cutMat)

    fun countNodes(): Int = when (this) {
        is Union -> 1 + kids.sumOf { it.countNodes() }
        is Subtract -> 1 + a.countNodes() + b.countNodes()
        is Intersect -> 1 + a.countNodes() + b.countNodes()
        is Round -> 1 + child.countNodes()
        is Shell -> 1 + child.countNodes()
        is Displace -> 1 + child.countNodes()
        is Twist -> 1 + child.countNodes()
        is Bend -> 1 + child.countNodes()
        is Mirror -> 1 + child.countNodes()
        is Repeat -> 1 + child.countNodes()
        is Scatter -> 1 + child.countNodes()
        is Xform -> 1 + child.countNodes()
        is Squash -> 1 + child.countNodes()
        is Own -> shape.weight
        is Mat -> child.countNodes()
        is MatBox -> child.countNodes()
        is MatAbove -> child.countNodes()
        is Ref -> 1
        else -> 1
    }
}

fun unionOf(vararg s: Sdf?): Sdf = unionOf(s.filterNotNull())
fun unionOf(list: List<Sdf>): Sdf = if (list.size == 1) list[0] else Sdf.Union(list)

// The outline of a lake or river on the ground (x,z in world metres).
//   BOX    pts = [cx, cz], half / halfZ = half sizes (old rectangular water, seas)
//   RIVER  pts = the centre line (open, smoothed), half = half the width
//   LAKE   pts = the outline (closed, smoothed)
// dist() < 0 inside. The terrain digs a bed inside (bank: width of the sloping
// shore, depth: below the water level) and outside lowers the land into a gentle
// valley (slope: metres up per metre out) so a river can run through hills.
class WaterShape(val kind: Int, val pts: FloatArray, val half: Float, val halfZ: Float, val level: Float,
                 val bank: Float, val depth: Float, val slope: Float, val id: Int) {
    // CURVE: the valley around the water bends up (a bowl), so a big lake doesn't shave
    // the mountains around it into one straight ramp
    // MAXS: the bowl stops steepening at ~50 degrees (on a real mountainside it carved cliffs)
    companion object { const val BOX = 0; const val RIVER = 1; const val LAKE = 2; const val LIP = 0.2f; const val CURVE = 0.12f; const val MAXS = 1.2f }
    // where the bowl reaches MAXS, and its height there
    val dc: Float get() = max((MAXS - slope) / (2f * CURVE), 0f)
    val gdc: Float get() = (slope + CURVE * dc) * dc
    fun bowl(d: Float): Float = if (d < dc) (slope + CURVE * d) * d else gdc + MAXS * (d - dc)
    val n: Int get() = pts.size / 2
    // bounding box of the water itself: minX, minZ, maxX, maxZ
    val box: FloatArray by lazy {
        if (kind == BOX) floatArrayOf(pts[0] - half, pts[1] - halfZ, pts[0] + half, pts[1] + halfZ)
        else {
            var x0 = Float.MAX_VALUE; var z0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
            for (i in 0 until n) { x0 = min(x0, pts[2 * i]); x1 = max(x1, pts[2 * i]); z0 = min(z0, pts[2 * i + 1]); z1 = max(z1, pts[2 * i + 1]) }
            val g = if (kind == RIVER) half else 0f
            floatArrayOf(x0 - g, z0 - g, x1 + g, z1 + g)
        }
    }
    fun withLevel(l: Float) = WaterShape(kind, pts, half, halfZ, l, bank, depth, slope, id)

    fun dist(x: Float, z: Float): Float = when (kind) {
        BOX -> {
            val qx = abs(x - pts[0]) - half; val qz = abs(z - pts[1]) - halfZ
            sqrt(max(qx, 0f) * max(qx, 0f) + max(qz, 0f) * max(qz, 0f)) + min(max(qx, qz), 0f)
        }
        RIVER -> {
            var d = Float.MAX_VALUE
            for (i in 0 until n - 1) {
                val ax = pts[2 * i]; val az = pts[2 * i + 1]; val bx = pts[2 * i + 2] - ax; val bz = pts[2 * i + 3] - az
                val px = x - ax; val pz = z - az
                val h = ((px * bx + pz * bz) / max(bx * bx + bz * bz, 1e-6f)).coerceIn(0f, 1f)
                val ex = px - bx * h; val ez = pz - bz * h
                d = min(d, ex * ex + ez * ez)
            }
            sqrt(d) - half
        }
        else -> {
            // signed distance to a polygon (inside < 0)
            var d = Float.MAX_VALUE; var sg = 1f
            var j = n - 1
            for (i in 0 until n) {
                val vx = pts[2 * i]; val vz = pts[2 * i + 1]; val ux = pts[2 * j]; val uz = pts[2 * j + 1]
                val ex = ux - vx; val ez = uz - vz; val wx = x - vx; val wz = z - vz
                val h = ((wx * ex + wz * ez) / max(ex * ex + ez * ez, 1e-6f)).coerceIn(0f, 1f)
                val bx = wx - ex * h; val bz = wz - ez * h
                d = min(d, bx * bx + bz * bz)
                val c1 = z >= vz; val c2 = z < uz; val c3 = ex * wz > ez * wx
                if ((c1 && c2 && c3) || (!c1 && !c2 && !c3)) sg = -sg
                j = i
            }
            sg * sqrt(d)
        }
    }

    // the ground under / around the water: land h -> h dug into a bed / valley
    fun dig(x: Float, z: Float, h: Float): Float {
        val d = dist(x, z)
        val fl = level - depth
        val prof = if (d < 0f) {
            val t = ((d + bank) / bank).coerceIn(0f, 1f)
            fl + (level + LIP - fl) * (t * t * (3f - 2f * t))
        } else level + LIP + bowl(d)
        return min(h, prof)
    }

    // GLSL: float <name>(float2 p) = dist(). On GLES the points sit in a const table
    // walked by a loop: unrolled, a 40-point shore copied into every terrain lookup made
    // a 150 KB shader that took the phone's compiler three minutes. AGSL keeps it unrolled.
    fun glsl(name: String, f: (Float) -> String, gl: Boolean = false): String {
        if (gl && kind != BOX) {
            val sb = StringBuilder()
            sb.append("const float2 ${name}P[$n] = float2[$n](")
            for (i in 0 until n) { if (i > 0) sb.append(", "); sb.append("float2(${f(pts[2 * i])}, ${f(pts[2 * i + 1])})") }
            sb.append(");\n")
            sb.append("float $name(float2 p) {\n")
            if (kind == RIVER) {
                sb.append("    float d = 1e10;\n")
                sb.append("    for (int i = 0; i < ${n - 1}; i++) {\n")
                sb.append("        float2 a = ${name}P[i]; float2 ba = ${name}P[i + 1] - a; float2 pa = p - a;\n")
                sb.append("        pa -= ba * clamp(dot(pa, ba) / max(dot(ba, ba), 1e-6), 0.0, 1.0); d = min(d, dot(pa, pa));\n")
                sb.append("    }\n")
                sb.append("    return sqrt(d) - ${f(half)};\n}\n")
            } else {
                sb.append("    float d = 1e10; float s = 1.0; int j = ${n - 1};\n")
                sb.append("    for (int i = 0; i < $n; i++) {\n")
                sb.append("        float2 v = ${name}P[i]; float2 u = ${name}P[j]; float2 e = u - v; float2 w = p - v;\n")
                sb.append("        float2 b = w - e * clamp(dot(w, e) / max(dot(e, e), 1e-6), 0.0, 1.0); d = min(d, dot(b, b));\n")
                sb.append("        bool c1 = p.y >= v.y; bool c2 = p.y < u.y; bool c3 = e.x * w.y > e.y * w.x;\n")
                sb.append("        if ((c1 && c2 && c3) || (!c1 && !c2 && !c3)) { s = -s; }\n")
                sb.append("        j = i;\n")
                sb.append("    }\n")
                sb.append("    return s * sqrt(d);\n}\n")
            }
            return sb.toString()
        }
        val sb = StringBuilder("float $name(float2 p) {\n")
        when (kind) {
            BOX -> {
                sb.append("    float2 q = abs(p - float2(${f(pts[0])}, ${f(pts[1])})) - float2(${f(half)}, ${f(halfZ)});\n")
                sb.append("    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0);\n")
            }
            RIVER -> {
                sb.append("    float d = 1e10; float2 pa; float2 ba;\n")
                for (i in 0 until n - 1) {
                    val ax = pts[2 * i]; val az = pts[2 * i + 1]; val bx = pts[2 * i + 2] - ax; val bz = pts[2 * i + 3] - az
                    sb.append("    pa = p - float2(${f(ax)}, ${f(az)}); ba = float2(${f(bx)}, ${f(bz)}); ")
                    sb.append("pa -= ba * clamp(dot(pa, ba) * ${f(1f / max(bx * bx + bz * bz, 1e-6f))}, 0.0, 1.0); d = min(d, dot(pa, pa));\n")
                }
                sb.append("    return sqrt(d) - ${f(half)};\n")
            }
            else -> {
                sb.append("    float d = 1e10; float s = 1.0; float2 e; float2 w; float2 b; bool c1; bool c2; bool c3;\n")
                var j = n - 1
                for (i in 0 until n) {
                    val vx = pts[2 * i]; val vz = pts[2 * i + 1]; val ex = pts[2 * j] - vx; val ez = pts[2 * j + 1] - vz
                    sb.append("    e = float2(${f(ex)}, ${f(ez)}); w = p - float2(${f(vx)}, ${f(vz)}); ")
                    sb.append("b = w - e * clamp(dot(w, e) * ${f(1f / max(ex * ex + ez * ez, 1e-6f))}, 0.0, 1.0); d = min(d, dot(b, b)); ")
                    sb.append("c1 = p.y >= ${f(vz)}; c2 = p.y < ${f(pts[2 * j + 1])}; c3 = e.x * w.y > e.y * w.x; ")
                    sb.append("if ((c1 && c2 && c3) || (!c1 && !c2 && !c3)) { s = -s; }\n")
                    j = i
                }
                sb.append("    return s * sqrt(d);\n")
            }
        }
        sb.append("}\n")
        return sb.toString()
    }
}

class TerrainSpec(
    val style: String,       // flat hills mountains dunes
    val height: Float,
    val scale: Float,        // horizontal feature size (m)
    val base: Float,
    val size: Float,         // half extent
    val seed: Float,
    val flatRadius: Float,   // flattened area around the origin (for villages)
    val flatCenter: Vec3,
    // real terrain (AWS elevation tiles): heights come from this grid instead of noise
    val hf: baby.bot.draw.assets.Heightfield? = null,
    val shift: Float = 0f,   // added to the real heights (plateau at y = 0)
    // water beds dug into the land (WaterShape.dig): inside a lake / river the ground
    // drops below the water with soft banks; around it the land is lowered into a
    // gentle valley that is never lower than the water at the edge - so no side wall
    val beds: List<WaterShape> = emptyList(),
    // real terrain: fine relief added around this point (the camera) - the 7 m elevation
    // grid is soft blobs up close. Null = none.
    val detailC: Vec3? = null
) {
    val real: Boolean get() = hf != null

    // the fine relief on real terrain: metres added at x,z (same formula as tDetail in the shader)
    fun detail(x: Float, z: Float): Float {
        val c = detailC ?: return 0f
        val dx = x - c.x; val dz = z - c.z
        val d = sqrt(dx * dx + dz * dz)
        fun ss(a: Float, b: Float, v: Float): Float { val t = ((v - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }
        val fade = ss(DETAIL_IN0, DETAIL_IN1, d) * (1f - ss(DETAIL_OUT0, DETAIL_OUT1, d))
        if (fade <= 0f) return 0f
        val a = baby.bot.draw.math.Noise3.fbm(x / 16f + 31.7f, z / 16f + 17.3f, 4)
        val b = baby.bot.draw.math.Noise3.fbm(x / 4.5f + 3.1f, z / 4.5f + 9.7f, 3)
        return fade * ((a - 0.5f) * DETAIL_AMP + (b - 0.5f) * DETAIL_AMP * 0.3f)
    }
    companion object { const val DETAIL_AMP = 3.2f; const val DETAIL_IN0 = 12f; const val DETAIL_IN1 = 50f; const val DETAIL_OUT0 = 1200f; const val DETAIL_OUT1 = 2600f }

    // the shape of this valley from its seed (same numbers in the shader and on the CPU):
    // [angle rad, bend amplitude m, bend length m, bend phase, left wall, right wall, floor half-width share,
    //  where the walls reach full height (share of size)]
    // - every valley used to be the same straight, even trough
    val valley: FloatArray by lazy {
        fun h(k: Int): Float { val v = kotlin.math.sin(seed * 12.9898f + k * 78.233f) * 43758.5453f; return v - kotlin.math.floor(v) }
        floatArrayOf((h(1) - 0.5f) * 0.5f, size * (0.03f + 0.08f * h(2)), size * (0.25f + 0.3f * h(3)), h(4) * 6.2832f,
            0.65f + 0.5f * h(5), 0.65f + 0.5f * h(6), 0.06f + 0.09f * h(7), 0.45f + 0.25f * h(8))
    }

    fun withBeds(b: List<WaterShape>) = TerrainSpec(style, height, scale, base, size, seed, flatRadius, flatCenter, hf, shift, b, detailC)

    // height before the water beds (to choose a water level that its banks hold)
    fun landAt(x: Float, z: Float): Float = if (beds.isEmpty()) heightAt(x, z) else withBeds(emptyList()).heightAt(x, z)

    // CPU mirror of terrainH() in the shader (same formula, same noise)
    fun heightAt(x: Float, z: Float): Float {
        var h: Float
        val fld = hf
        if (fld != null) {
            h = fld.sample(x, z) + shift + detail(x, z)
        } else {
            val px = x / scale + seed * 13.1f; val pz = z / scale + seed * 7.7f
            val n = when (style) {
                "mountains" -> baby.bot.draw.math.Noise3.fbm(px, pz, 5).let { val r = 1f - abs(it * 2f - 1f); r * r }
                "valley" -> {
                    val n0 = baby.bot.draw.math.Noise3.fbm(px, pz, 5)
                    val r = 1f - abs(n0 * 2f - 1f)
                    fun ss(a: Float, b: Float, v: Float): Float { val t = ((v - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }
                    val vp = valley
                    val ca = kotlin.math.cos(vp[0]); val sa = kotlin.math.sin(vp[0])
                    val vx = ca * x - sa * z; val vz = sa * x + ca * z
                    // the floor bends (0 at the origin, where scenes put their lake / river)
                    val ax = vx - vp[1] * (kotlin.math.sin(vz / vp[2] + vp[3]) - kotlin.math.sin(vp[3]))
                    val side = ss(size * vp[6], size * vp[7], abs(ax)) * (if (ax < 0f) vp[4] else vp[5])
                    val ramp = max(side, ss(size * 0.25f, size * 0.9f, -vz)).coerceIn(0f, 1f)
                    val big = baby.bot.draw.math.Noise3.fbm(px * 0.35f, pz * 0.35f, 3)
                    0.04f * baby.bot.draw.math.Noise3.fbm(px * 2f, pz * 2f, 3) +
                        Math.pow(ramp.toDouble(), 1.25).toFloat() * (0.45f + 0.35f * n0 + 0.3f * r * r) / 1.1f * (0.6f + 0.4f * big)
                }
                "dunes" -> (0.5f + 0.5f * kotlin.math.sin(px * 3f + baby.bot.draw.math.Noise3.vnoise(px, pz) * 3f)) * 0.6f + baby.bot.draw.math.Noise3.fbm(px, pz, 2) * 0.4f
                "flat" -> baby.bot.draw.math.Noise3.fbm(px, pz, 3) * 0.15f
                else -> baby.bot.draw.math.Noise3.fbm(px, pz, 4)
            }
            h = base + n * height
        }
        if (flatRadius > 0f) {
            val dx = x - flatCenter.x; val dz = z - flatCenter.z
            val d = sqrt(dx * dx + dz * dz)
            val t = ((d - flatRadius) / (flatRadius * 0.8f + 1f)).coerceIn(0f, 1f)
            val s = t * t * (3f - 2f * t)
            h = flatCenter.y + (h - flatCenter.y) * s
        }
        for (b in beds) h = b.dig(x, z, h)
        return h
    }
}
