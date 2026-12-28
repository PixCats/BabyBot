package baby.bot.draw.three

import baby.bot.draw.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// Shapes for AIs that can do more than boxes and balls:
//   Tube     one smooth body through points, each with its own thickness
//   Loft     a skin over cross sections (hulls, car bodies, heads)
//   Mesh     corners and faces, with a thickness (wings, sails, low poly)
//   Formula  the AI writes the distance function itself
// Every shape brings its CPU code (at) and its GPU code (code) in one
// class, so change both here. GPU code: no arrays, no loops (AGSL).
// ============================================================

abstract class OwnShape(val box: Aabb) {
    abstract val weight: Int                                    // how much work, in ordinary shapes
    protected abstract fun near(x: Float, y: Float, z: Float, m: SdfMat): Float
    /** GPU code of near(): lines that end with "return ...;" for a float3 p. */
    protected abstract fun body(f: (Float) -> String): String
    open val helpers: String get() = ""

    private val c = box.center; private val h = box.half; private val skip = max(0.02f, box.radius() * 0.35f)
    /** Far away the box around it is a good enough answer. */
    fun at(x: Float, y: Float, z: Float, m: SdfMat): Float {
        val a = abs(x - c.x) - h.x; val b = abs(y - c.y) - h.y; val d = abs(z - c.z) - h.z; val u = max(a, 0f); val v = max(b, 0f); val w = max(d, 0f)
        val far = sqrt(u * u + v * v + w * w); return if (far > skip) far else near(x, y, z, m)
    }
    fun code(name: String, f: (Float) -> String): String = "float $name(float3 p) {\n    float far = length(max(abs(p - float3(${f(c.x)}, ${f(c.y)}, ${f(c.z)})) - float3(${f(h.x)}, ${f(h.y)}, ${f(h.z)}), 0.0));\n    if (far > ${f(skip)}) { return far; }\n${body(f)}}\n"

    /** p = x,y,z,radius per point, already smooth (see smooth). */
    class Tube(private val p: FloatArray) : OwnShape(around(p, 4) { p[it * 4 + 3] }) {
        private val n = p.size / 4 - 1
        override val weight get() = 1 + n / 4
        private val k: Float = run { var s = 0f; for (i in 0 until n) { val l = dist(i); if (l > 1e-5f) s = max(s, abs(p[i * 4 + 7] - p[i * 4 + 3]) / l) }; 1 / sqrt(1 + min(s, 1.5f).let { it * it }) }
        private fun dist(i: Int): Float { val a = p[i * 4 + 4] - p[i * 4]; val b = p[i * 4 + 5] - p[i * 4 + 1]; val c = p[i * 4 + 6] - p[i * 4 + 2]; return sqrt(a * a + b * b + c * c) }
        override fun near(x: Float, y: Float, z: Float, m: SdfMat): Float {
            var d = 1e9f; var i = 0
            while (i < n * 4) {
                val ax = x - p[i]; val ay = y - p[i + 1]; val az = z - p[i + 2]; val bx = p[i + 4] - p[i]; val by = p[i + 5] - p[i + 1]; val bz = p[i + 6] - p[i + 2]
                var h = (ax * bx + ay * by + az * bz) / max(1e-8f, bx * bx + by * by + bz * bz); h = if (h < 0f) 0f else if (h > 1f) 1f else h
                val u = ax - bx * h; val v = ay - by * h; val w = az - bz * h; val e = sqrt(u * u + v * v + w * w) - (p[i + 3] + (p[i + 7] - p[i + 3]) * h); if (e < d) d = e; i += 4
            }
            return d * k
        }
        override val helpers get() = "float tubeSeg(float3 p, float3 a, float3 b, float il, float r, float q) { float3 v = p - a; float h = clamp(dot(v, b) * il, 0.0, 1.0); return length(v - b * h) - (r + q * h); }\n"
        override fun body(f: (Float) -> String) = buildString {
            append("    float d = 1e9;\n")
            for (i in 0 until n) { val o = i * 4; val bx = p[o + 4] - p[o]; val by = p[o + 5] - p[o + 1]; val bz = p[o + 6] - p[o + 2]
                append("    d = min(d, tubeSeg(p, float3(${f(p[o])}, ${f(p[o + 1])}, ${f(p[o + 2])}), float3(${f(bx)}, ${f(by)}, ${f(bz)}), ${f(1 / max(1e-8f, bx * bx + by * by + bz * bz))}, ${f(p[o + 3])}, ${f(p[o + 7] - p[o + 3])}));\n") }
            append("    return d * ${f(k)};\n")
        }
    }

    /** s = along, half width, half height, side, up, roundness (0 box .. 1 ellipse) per section, sorted, already smooth. axis: 0 x, 1 y, 2 z. */
    class Loft(private val s: FloatArray, private val axis: Int) : OwnShape(loftBox(s, axis)) {
        private val n = s.size / 6
        override val weight get() = 2 + n / 6
        private val lo = s[0]; private val hi = s[(n - 1) * 6]
        private val k: Float = run { var g = 0f; for (i in 1 until n) { val o = i * 6; val l = max(1e-5f, s[o] - s[o - 6]); for (j in 1..4) g = max(g, abs(s[o + j] - s[o + j - 6]) / l) }; 1 / sqrt(1 + min(g, 2.2f).let { it * it }) }
        override fun near(x: Float, y: Float, z: Float, m: SdfMat): Float {
            val t = if (axis == 0) x else if (axis == 1) y else z; val u = if (axis == 0) z else x; val v = if (axis == 1) z else y
            val q = if (t < lo) lo else if (t > hi) hi else t; var o = 0; while (o < (n - 2) * 6 && q > s[o + 6]) o += 6
            val h = (q - s[o]) / max(1e-6f, s[o + 6] - s[o]); fun at(j: Int) = s[o + j] + (s[o + 6 + j] - s[o + j]) * h
            return cross(u - at(3), v - at(4), at(1), at(2), at(5), abs(t - (lo + hi) / 2) - (hi - lo) / 2) * k
        }
        private fun cross(x: Float, y: Float, a: Float, b: Float, e: Float, cap: Float): Float {
            val ax = abs(x); val ay = abs(y); val qx = ax - a; val qy = ay - b; val u = max(qx, 0f); val v = max(qy, 0f); val bx = sqrt(u * u + v * v) + min(max(qx, qy), 0f)
            val ex = ax / a; val ey = ay / b; val k0 = sqrt(ex * ex + ey * ey); val fx = ex / a; val fy = ey / b; val el = if (k0 < 0.02f) -min(a, b) else k0 * (k0 - 1) / sqrt(fx * fx + fy * fy)
            return max(bx + (el - bx) * e, cap)
        }
        override val helpers get() = """float loftCross(float2 p, float2 a, float e, float cap) {
    p = abs(p); float2 q = p - a; float bx = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0);
    float2 g = p / a; float k0 = length(g); float el = (k0 < 0.02) ? -min(a.x, a.y) : k0 * (k0 - 1.0) / length(g / a);
    return max(mix(bx, el, e), cap);
}
"""
        override fun body(f: (Float) -> String) = buildString {
            val t = "xyz"[axis]; val uv = if (axis == 0) "p.zy" else if (axis == 1) "p.xz" else "p.xy"
            fun a(i: Int) = "float4(${f(s[i * 6 + 1])}, ${f(s[i * 6 + 2])}, ${f(s[i * 6 + 3])}, ${f(s[i * 6 + 4])})"
            append("    float t = clamp(p.$t, ${f(lo)}, ${f(hi)}); float4 a = ${a(0)}; float4 b = ${a(1)}; float e = ${f(s[5])}; float g = ${f(s[11])}; float h = (t - ${f(lo)}) * ${f(1 / max(1e-6f, s[6] - s[0]))};\n")
            for (i in 1 until n - 1) append("    if (t > ${f(s[i * 6])}) { a = b; b = ${a(i + 1)}; e = g; g = ${f(s[i * 6 + 11])}; h = (t - ${f(s[i * 6])}) * ${f(1 / max(1e-6f, s[i * 6 + 6] - s[i * 6]))}; }\n")
            append("    a = mix(a, b, h); return loftCross($uv - a.zw, a.xy, mix(e, g, h), abs(p.$t - ${f((lo + hi) / 2)}) - ${f((hi - lo) / 2)}) * ${f(k)};\n")
        }
    }

    /** t = 9 numbers per triangle, r = half the thickness. */
    class Mesh(private val t: FloatArray, private val r: Float) : OwnShape(around(t, 3) { r }) {
        private val n = t.size / 9
        override val weight get() = 1 + n / 2
        override fun near(x: Float, y: Float, z: Float, m: SdfMat): Float { var d = 1e18f; for (i in 0 until n) d = min(d, tri(i * 9, x, y, z)); return sqrt(d) - r }
        private fun tri(o: Int, x: Float, y: Float, z: Float): Float {
            val ax = t[o]; val ay = t[o + 1]; val az = t[o + 2]; val bx = t[o + 3]; val by = t[o + 4]; val bz = t[o + 5]; val cx = t[o + 6]; val cy = t[o + 7]; val cz = t[o + 8]
            val ux = bx - ax; val uy = by - ay; val uz = bz - az; val wx = cx - ax; val wy = cy - ay; val wz = cz - az
            val nx = uy * wz - uz * wy; val ny = uz * wx - ux * wz; val nz = ux * wy - uy * wx
            fun side(px: Float, py: Float, pz: Float, ex: Float, ey: Float, ez: Float) = (ey * nz - ez * ny) * px + (ez * nx - ex * nz) * py + (ex * ny - ey * nx) * pz
            if (side(x - ax, y - ay, z - az, ux, uy, uz) <= 0f && side(x - bx, y - by, z - bz, cx - bx, cy - by, cz - bz) <= 0f && side(x - cx, y - cy, z - cz, ax - cx, ay - cy, az - cz) <= 0f) {
                val d = nx * (x - ax) + ny * (y - ay) + nz * (z - az); return d * d / max(1e-12f, nx * nx + ny * ny + nz * nz)
            }
            fun edge(px: Float, py: Float, pz: Float, ex: Float, ey: Float, ez: Float): Float { val h = ((px * ex + py * ey + pz * ez) / max(1e-12f, ex * ex + ey * ey + ez * ez)).coerceIn(0f, 1f); val a = px - ex * h; val b = py - ey * h; val c = pz - ez * h; return a * a + b * b + c * c }
            return min(edge(x - ax, y - ay, z - az, ux, uy, uz), min(edge(x - bx, y - by, z - bz, cx - bx, cy - by, cz - bz), edge(x - cx, y - cy, z - cz, ax - cx, ay - cy, az - cz)))
        }
        override val helpers get() = """float triEdge(float3 p, float3 e) { float3 q = p - e * clamp(dot(p, e) / max(1e-12, dot(e, e)), 0.0, 1.0); return dot(q, q); }
float triDist(float3 p, float3 a, float3 b, float3 c) {
    float3 n = cross(b - a, c - a);
    if (dot(cross(b - a, n), p - a) <= 0.0 && dot(cross(c - b, n), p - b) <= 0.0 && dot(cross(a - c, n), p - c) <= 0.0) { float d = dot(n, p - a); return d * d / max(1e-12, dot(n, n)); }
    return min(triEdge(p - a, b - a), min(triEdge(p - b, c - b), triEdge(p - c, a - c)));
}
"""
        override fun body(f: (Float) -> String) = buildString {
            append("    float d = 1e18;\n"); fun v(o: Int) = "float3(${f(t[o])}, ${f(t[o + 1])}, ${f(t[o + 2])})"
            for (i in 0 until n) append("    d = min(d, triDist(p, ${v(i * 9)}, ${v(i * 9 + 3)}, ${v(i * 9 + 6)}));\n")
            append("    return sqrt(d) - ${f(r)};\n")
        }
    }

    /** A distance function in the AI's own words, made safe to walk along: divided by its steepest slope and cut to its box. */
    class Formula internal constructor(private val prog: FormulaText, box: Aabb, private val k: Float) : OwnShape(box) {
        override val weight get() = 1 + prog.ops / 8
        private val c = box.center; private val h = box.half
        override fun near(x: Float, y: Float, z: Float, m: SdfMat): Float = max(prog.at(x, y, z, m) * k, max(abs(x - c.x) - h.x, max(abs(y - c.y) - h.y, abs(z - c.z) - h.z)))
        override val helpers get() = FormulaText.HELPERS
        override fun body(f: (Float) -> String) = prog.code(f) + "    float3 fq = abs(p - float3(${f(c.x)}, ${f(c.y)}, ${f(c.z)})) - float3(${f(h.x)}, ${f(h.y)}, ${f(h.z)});\n    return max(fd * ${f(k)}, max(fq.x, max(fq.y, fq.z)));\n"
    }

    companion object {
        private fun around(p: FloatArray, step: Int, r: (Int) -> Float): Aabb {
            var a = Vec3.all(1e9f); var b = Vec3.all(-1e9f)
            for (i in 0 until p.size / step) { val v = Vec3(p[i * step], p[i * step + 1], p[i * step + 2]); val e = Vec3.all(r(i)); a = a.min(v - e); b = b.max(v + e) }
            return Aabb(a, b)
        }
        private fun loftBox(s: FloatArray, axis: Int): Aabb {
            var a = Vec3.all(1e9f); var b = Vec3.all(-1e9f)
            for (i in 0 until s.size / 6) { val o = i * 6; for (e in intArrayOf(-1, 1)) { val u = s[o + 3] + e * s[o + 1]; val v = s[o + 4] + e * s[o + 2]; val p = if (axis == 0) Vec3(s[o], v, u) else if (axis == 1) Vec3(u, s[o], v) else Vec3(u, v, s[o]); a = a.min(p); b = b.max(p) } }
            return Aabb(a, b)
        }

        /** Curve through all rows (each `w` numbers), about `most` rows afterwards. */
        private fun smooth(rows: List<FloatArray>, most: Int): List<FloatArray> {
            if (rows.size < 3) return rows
            val per = ((most - 1) / (rows.size - 1)).coerceIn(1, 7); if (per == 1) return rows.take(most)
            val out = ArrayList<FloatArray>()
            for (i in 0 until rows.size - 1) { val a = rows[max(0, i - 1)]; val b = rows[i]; val c = rows[i + 1]; val d = rows[min(rows.size - 1, i + 2)]
                for (j in 0 until per) { val t = j / per.toFloat(); out += FloatArray(b.size) { e -> 0.5f * (2 * b[e] + (c[e] - a[e]) * t + (2 * a[e] - 5 * b[e] + 4 * c[e] - d[e]) * t * t + (3 * b[e] - a[e] - 3 * c[e] + d[e]) * t * t * t) } } }
            out += rows.last(); return out
        }

        /** rows: x, y, z, radius. */
        fun tube(rows: List<FloatArray>): Tube { val s = smooth(rows.take(40), 44); val big = rows.maxOf { it[3] }; return Tube(FloatArray(s.size * 4) { val r = s[it / 4]; if (it % 4 == 3) r[3].coerceIn(max(0.0015f, big * 0.01f), big * 1.15f) else r[it % 4] }) }

        /** rows: along, width, height, side, up, roundness. */
        fun loft(rows: List<FloatArray>, axis: Int): Loft? {
            val r = ArrayList<FloatArray>(); for (q in rows.sortedBy { it[0] }) if (r.isEmpty() || q[0] - r.last()[0] > 1e-4f) r += q
            if (r.size < 2) return null
            val s = smooth(r.take(30), 36).sortedBy { it[0] }; val out = ArrayList<FloatArray>(); for (q in s) if (out.isEmpty() || q[0] - out.last()[0] > 1e-5f) out += q
            return Loft(FloatArray(out.size * 6) { val q = out[it / 6]; when (it % 6) { 1, 2 -> max(0.004f, q[it % 6] / 2); 5 -> q[5].coerceIn(0f, 1f); else -> q[it % 6] } }, axis)
        }

        const val MAX_TRIS = 80
        fun mesh(points: List<Vec3>, faces: List<IntArray>, thick: Float): Mesh? {
            val t = ArrayList<Float>()
            for (q in faces) for (i in 1 until q.size - 1) { val v = intArrayOf(q[0], q[i], q[i + 1]); if (t.size >= MAX_TRIS * 9 || v.any { it !in points.indices }) continue
                val a = points[v[0]]; val b = points[v[1]]; val c = points[v[2]]; if (((b - a) cross (c - a)).length() < 1e-7f) continue; for (p in listOf(a, b, c)) { t += p.x; t += p.y; t += p.z } }
            return if (t.isEmpty()) null else Mesh(t.toFloatArray(), max(0.002f, thick / 2))
        }

        /** Throws IllegalArgumentException with a message the AI can use. size = the whole box around 0 it is looked for in. */
        fun formula(text: String, size: Vec3): Formula {
            val prog = FormulaText.parse(text); val m = SdfMat(); val n = 30; val h = size * 0.5f; val st = size * (1f / n)
            val v = FloatArray((n + 1) * (n + 1) * (n + 1)); fun id(i: Int, j: Int, k: Int) = (k * (n + 1) + j) * (n + 1) + i
            for (k in 0..n) for (j in 0..n) for (i in 0..n) v[id(i, j, k)] = prog.at(i * st.x - h.x, j * st.y - h.y, k * st.z - h.z, m).let { if (it.isFinite()) it.coerceIn(-1e4f, 1e4f) else 1e4f }
            // slope between neighbours: everywhere, and close to the surface
            var any = 0f; var close = 0f; val diag = st.length()
            for (k in 0 until n) for (j in 0 until n) for (i in 0 until n) { val a = v[id(i, j, k)]; val x = (v[id(i + 1, j, k)] - a) / st.x; val y = (v[id(i, j + 1, k)] - a) / st.y; val z = (v[id(i, j, k + 1)] - a) / st.z; val g = sqrt(x * x + y * y + z * z); any = max(any, g); if (abs(a) < g * diag) close = max(close, g) }
            require(close > 0f && v.any { it < 0f }) { if (v.all { it < 0f }) "it is solid everywhere - it must be > 0 outside the shape" else "it has no inside within its size - it must be < 0 inside the shape, around 0,0,0" }
            val steep = min(any, close * 5).coerceIn(0.3f, 60f)
            var lo = Vec3.all(1e9f); var hi = Vec3.all(-1e9f)
            for (k in 0..n) for (j in 0..n) for (i in 0..n) if (v[id(i, j, k)] < 0f) { val p = Vec3(i * st.x - h.x, j * st.y - h.y, k * st.z - h.z); lo = lo.min(p - st); hi = hi.max(p + st) }
            return Formula(prog, Aabb(lo.max(h * -1f), hi.min(h)), 1 / steep)
        }
    }
}

/** "d = length(x,y,z) - 1; min(d, y)": numbers only, no loops. Variables x y z. The last line is the distance. */
internal class FormulaText private constructor(private val lines: List<Pair<Int, E>>, private val names: Int, val ops: Int) {
    internal abstract class E { abstract fun ev(v: FloatArray): Float; abstract fun gl(f: (Float) -> String): String }
    private class Num(val n: Float) : E() { override fun ev(v: FloatArray) = n; override fun gl(f: (Float) -> String) = if (n < 0) "(${f(n)})" else f(n) }
    private class Var(val i: Int) : E() { override fun ev(v: FloatArray) = v[i]; override fun gl(f: (Float) -> String) = when (i) { 0 -> "p.x"; 1 -> "p.y"; 2 -> "p.z"; else -> "v$i" } }
    private class Op(val a: List<E>, val calc: (FloatArray, List<E>) -> Float, val text: (List<String>) -> String) : E() { override fun ev(v: FloatArray) = calc(v, a); override fun gl(f: (Float) -> String) = text(a.map { it.gl(f) }) }

    fun at(x: Float, y: Float, z: Float, m: SdfMat): Float { val v = m.room; v[0] = x; v[1] = y; v[2] = z; var r = 0f; for (l in lines) { r = l.second.ev(v); v[l.first] = r }; return if (r.isNaN()) 1e4f else r }
    fun code(f: (Float) -> String) = buildString { for (i in 3 until names) append("    float v$i = 0.0;\n"); for (l in lines) append("    v${l.first} = ${l.second.gl(f)};\n"); append("    float fd = v${lines.last().first};\n") }

    companion object {
        private const val VARS = 60; const val ROOM = VARS + 4
        const val HELPERS = """float fDiv(float a, float b) { return a / ((abs(b) < 1e-9) ? 1e-9 : b); }
float fMod(float a, float b) { return a - b * floor(fDiv(a, b)); }
float fPow(float a, float b) { return pow(max(abs(a), 1e-9), b); }
float fMin(float a, float b, float k) { float h = clamp(0.5 + 0.5 * fDiv(b - a, k), 0.0, 1.0); return mix(b, a, h) - k * h * (1.0 - h); }
float fStep(float a, float b, float x) { float t = clamp(fDiv(x - a, b - a), 0.0, 1.0); return t * t * (3.0 - 2.0 * t); }
float fSeg(float3 p, float3 a, float3 b, float r, float q) { float3 v = p - a; float3 e = b - a; float h = clamp(dot(v, e) / max(1e-8, dot(e, e)), 0.0, 1.0); return length(v - e * h) - mix(r, q, h); }
"""
        private fun dv(a: Float, b: Float) = a / (if (abs(b) < 1e-9f) 1e-9f else b)
        private fun cl(x: Float, a: Float, b: Float) = min(max(x, a), b)
        private fun sm(a: Float, b: Float, k: Float): Float { val h = cl(0.5f + 0.5f * dv(b - a, k), 0f, 1f); return b + (a - b) * h - k * h * (1 - h) }
        private fun ss(a: Float, b: Float, x: Float): Float { val t = cl(dv(x - a, b - a), 0f, 1f); return t * t * (3 - 2 * t) }

        fun parse(text: String): FormulaText {
            val s = text.replace(Regex("//[^\n]*"), " ").replace(Regex("\\b(p|pos)\\.([xyz])\\b"), "$2")
            require(s.length <= 6000) { "it is too long" }
            val tok = Regex("\\s*(?:(\\d+\\.?\\d*(?:[eE][-+]?\\d+)?|\\.\\d+(?:[eE][-+]?\\d+)?)f?|([A-Za-z_]\\w*)|(<=|>=|==|\\*\\*|[-+*/%^(),;=<>?:\\n]))").let { re ->
                val out = ArrayList<String>(); var at = 0; val t = s.trimEnd()
                while (at < t.length) { val m = re.matchAt(t, at); require(m != null) { "cannot read '${t.substring(at).trim().take(12)}'" }; out += m.groupValues.drop(1).first { it.isNotEmpty() }; at = m.range.last + 1 }
                out
            }
            var i = 0; var ops = 0; val known = hashMapOf("x" to 0, "y" to 1, "z" to 2); var names = 3; val lines = ArrayList<Pair<Int, E>>()
            fun peek() = tok.getOrNull(i)
            fun eat(t: String): Boolean = if (peek() == t) { i++; true } else false
            fun need(t: String) = require(eat(t)) { "expected '$t' before '${tok.drop(i).take(4).joinToString(" ")}'" }
            fun op(vararg a: E, calc: (FloatArray, List<E>) -> Float, text: (List<String>) -> String): E { ops++; require(ops <= 500) { "it has too many steps" }; return Op(a.toList(), calc, text) }
            fun mul(a: E, b: E) = op(a, b, calc = { v, e -> e[0].ev(v) * e[1].ev(v) }) { "(${it[0]} * ${it[1]})" }
            fun power(a: E, b: E): E {
                val n = (b as? Num)?.n
                if (n != null && n in 2f..6f && n == floor(n)) return op(a, calc = { v, e -> val q = e[0].ev(v); var r = q; for (j in 1 until n.toInt()) r *= q; r }) { t -> List(n.toInt()) { t[0] }.joinToString(" * ", "(", ")") }
                return op(a, b, calc = { v, e -> max(abs(e[0].ev(v)), 1e-9f).pow(e[1].ev(v)) }) { "fPow(${it[0]}, ${it[1]})" }
            }
            class P {
                fun expr(): E { val c = compare(); if (!eat("?")) return c; val a = expr(); need(":"); val b = expr(); return op(c, a, b, calc = { v, e -> if (e[0].ev(v) > 0.5f) e[1].ev(v) else e[2].ev(v) }) { "((${it[0]} > 0.5) ? ${it[1]} : ${it[2]})" } }
                fun compare(): E { val a = sum(); val t = peek(); if (t != "<" && t != ">" && t != "<=" && t != ">=") return a; i++; val b = sum(); val less = t[0] == '<'
                    return op(a, b, calc = { v, e -> val p = e[0].ev(v); val q = e[1].ev(v); if (if (less) p < q else p > q) 1f else 0f }) { "((${it[0]} ${t[0]} ${it[1]}) ? 1.0 : 0.0)" } }
                fun sum(): E { var a = product(); while (true) { a = if (eat("+")) op(a, product(), calc = { v, e -> e[0].ev(v) + e[1].ev(v) }) { "(${it[0]} + ${it[1]})" } else if (eat("-")) op(a, product(), calc = { v, e -> e[0].ev(v) - e[1].ev(v) }) { "(${it[0]} - ${it[1]})" } else return a } }
                fun product(): E { var a = sign(); while (true) { a = if (eat("*")) mul(a, sign()) else if (eat("/")) op(a, sign(), calc = { v, e -> dv(e[0].ev(v), e[1].ev(v)) }) { "fDiv(${it[0]}, ${it[1]})" } else if (eat("%")) mod(a, sign()) else return a } }
                fun mod(a: E, b: E) = op(a, b, calc = { v, e -> val p = e[0].ev(v); val q = e[1].ev(v); p - q * floor(dv(p, q)) }) { "fMod(${it[0]}, ${it[1]})" }
                fun sign(): E { if (eat("-")) { val a = sign(); return if (a is Num) Num(-a.n) else op(a, calc = { v, e -> -e[0].ev(v) }) { "(-${it[0]})" } }; eat("+"); val a = atom(); return if (eat("^") || eat("**")) power(a, sign()) else a }
                fun atom(): E {
                    val t = peek() ?: throw IllegalArgumentException("it stops in the middle"); i++
                    if (t == "(") { while (eat("\n")) { /* next */ }; val a = expr(); need(")"); return a }
                    if (t[0].isDigit() || t[0] == '.') return Num(t.toFloat())
                    if (peek() == "(") { i++; val a = ArrayList<E>(); if (!eat(")")) { args(a); need(")") }; return call(t.lowercase(), a) }
                    known[t]?.let { return Var(it) }
                    return when (t.lowercase()) { "pi" -> Num(Math.PI.toFloat()); "tau" -> Num((2 * Math.PI).toFloat()); else -> throw IllegalArgumentException("unknown name '$t' (known: x, y, z and what you set before)") }
                }
                // vec2(a,b) and vec3(a,b,c) simply count as their numbers
                fun args(a: ArrayList<E>) { do { if (peek()?.lowercase()?.let { it == "vec2" || it == "vec3" || it == "float2" || it == "float3" } == true && tok.getOrNull(i + 1) == "(") { i += 2; args(a); need(")") } else a += expr() } while (eat(",")) }
                fun call(n: String, a: List<E>): E {
                    fun has(c: IntRange) = require(a.size in c) { "$n() takes ${if (c.first == c.last) "${c.first}" else "${c.first} to ${c.last}"} numbers, got ${a.size}" }
                    fun one(gl: String, g: (Float) -> Float): E { has(1..1); return op(a[0], calc = { v, e -> g(e[0].ev(v)) }) { gl.replace("#", it[0]) } }
                    fun many(calc: (FloatArray, List<E>) -> Float, text: (List<String>) -> String): E { ops += a.size / 2; return op(*a.toTypedArray(), calc = calc, text = text) }
                    return when (n) {
                        "abs" -> one("abs(#)") { abs(it) }; "sin" -> one("sin(#)") { sin(it) }; "cos" -> one("cos(#)") { cos(it) }; "tan" -> one("tan(#)") { tan(it) }
                        "asin" -> one("asin(clamp(#, -1.0, 1.0))") { asin(cl(it, -1f, 1f)) }; "acos" -> one("acos(clamp(#, -1.0, 1.0))") { acos(cl(it, -1f, 1f)) }
                        "sqrt" -> one("sqrt(max(#, 0.0))") { sqrt(max(it, 0f)) }; "exp" -> one("exp(min(#, 40.0))") { exp(min(it, 40f)) }; "log", "ln" -> one("log(max(#, 1e-9))") { ln(max(it, 1e-9f)) }
                        "floor" -> one("floor(#)") { floor(it) }; "ceil" -> one("ceil(#)") { ceil(it) }; "round" -> one("floor(# + 0.5)") { floor(it + 0.5f) }; "fract" -> { val e = one("fract(#)") { it - floor(it) }; e }; "sign" -> one("sign(#)") { sign(it) }
                        "atan", "atan2" -> if (a.size == 1) one("atan(#)") { kotlin.math.atan(it) } else { has(2..2); many({ v, e -> atan2(e[0].ev(v), e[1].ev(v)) }) { "atan(${it[0]}, ${it[1]} + 1e-9)" } }
                        "pow" -> { has(2..2); power(a[0], a[1]) }; "mod", "fmod" -> { has(2..2); mod(a[0], a[1]) }; "step" -> { has(2..2); many({ v, e -> if (e[1].ev(v) < e[0].ev(v)) 0f else 1f }) { "step(${it[0]}, ${it[1]})" } }
                        "length" -> { has(1..4); many({ v, e -> var q = 0f; for (o in e) { val g = o.ev(v); q += g * g }; sqrt(q) }) { if (it.size == 1) "abs(${it[0]})" else "length(float${it.size}(${it.joinToString(", ")}))" } }
                        "min", "max" -> { has(2..12); val lo = n == "min"; many({ v, e -> var q = e[0].ev(v); for (j in 1 until e.size) { val g = e[j].ev(v); q = if (lo) min(q, g) else max(q, g) }; q }) { it.reduce { p, q -> "$n($p, $q)" } } }
                        "clamp" -> { has(3..3); many({ v, e -> cl(e[0].ev(v), e[1].ev(v), e[2].ev(v)) }) { "min(max(${it[0]}, ${it[1]}), ${it[2]})" } }
                        "mix", "lerp" -> { has(3..3); many({ v, e -> val p = e[0].ev(v); p + (e[1].ev(v) - p) * e[2].ev(v) }) { "mix(${it[0]}, ${it[1]}, ${it[2]})" } }
                        "smoothstep" -> { has(3..3); many({ v, e -> ss(e[0].ev(v), e[1].ev(v), e[2].ev(v)) }) { "fStep(${it[0]}, ${it[1]}, ${it[2]})" } }
                        "smin" -> { has(3..3); many({ v, e -> sm(e[0].ev(v), e[1].ev(v), e[2].ev(v)) }) { "fMin(${it[0]}, ${it[1]}, ${it[2]})" } }
                        "smax" -> { has(3..3); many({ v, e -> -sm(-e[0].ev(v), -e[1].ev(v), e[2].ev(v)) }) { "(-fMin(-${it[0]}, -${it[1]}, ${it[2]}))" } }
                        "noise" -> { has(2..3); many({ v, e -> SdfCpu.vnoise3(e[0].ev(v), e[1].ev(v), if (e.size > 2) e[2].ev(v) else 0f) }) { "vnoise3(float3(${it[0]}, ${it[1]}, ${it.getOrElse(2) { "0.0" }}))" } }
                        "box" -> { has(6..6); many({ v, e -> SdfCpu.box(e[0].ev(v), e[1].ev(v), e[2].ev(v), e[3].ev(v), e[4].ev(v), e[5].ev(v), 0f) }) { "sdBox(float3(${it[0]}, ${it[1]}, ${it[2]}), float3(${it[3]}, ${it[4]}, ${it[5]}), 0.0)" } }
                        "capsule" -> { has(10..11); many({ v, e ->
                            val ax = e[3].ev(v); val ay = e[4].ev(v); val az = e[5].ev(v); val bx = e[6].ev(v) - ax; val by = e[7].ev(v) - ay; val bz = e[8].ev(v) - az; val px = e[0].ev(v) - ax; val py = e[1].ev(v) - ay; val pz = e[2].ev(v) - az; val r = e[9].ev(v); val q = if (e.size > 10) e[10].ev(v) else r
                            val h = cl((px * bx + py * by + pz * bz) / max(1e-8f, bx * bx + by * by + bz * bz), 0f, 1f); val u = px - bx * h; val w = py - by * h; val g = pz - bz * h; sqrt(u * u + w * w + g * g) - (r + (q - r) * h)
                        }) { "fSeg(float3(${it[0]}, ${it[1]}, ${it[2]}), float3(${it[3]}, ${it[4]}, ${it[5]}), float3(${it[6]}, ${it[7]}, ${it[8]}), ${it[9]}, ${it.last()})" } }
                        else -> throw IllegalArgumentException("unknown function '$n' (known: length min max smin smax abs sin cos tan atan sqrt pow exp log mod floor fract clamp mix step smoothstep sign noise box capsule)")
                    }
                }
            }
            val p = P()
            while (i < tok.size) {
                if (eat(";") || eat("\n")) continue
                eat("float"); eat("return"); eat("let"); eat("var"); val name = peek(); var to = -1
                if (tok.getOrNull(i + 1) == "=" && name != null && name[0].isLetter() || name?.startsWith("_") == true && tok.getOrNull(i + 1) == "=") i += 2 else to = names++
                val e = p.expr(); require(peek() == null || peek() == ";" || peek() == "\n" || peek() == ",") { "cannot read '${tok.drop(i).take(4).joinToString(" ")}'" }; eat(",")
                if (to < 0) to = known.getOrPut(name!!) { names++ }
                require(names <= VARS) { "it has too many lines" }; lines += to to e
                // x, y, z may be changed too: from then on they are a copy
                if (to < 3) { val c = names++; lines[lines.size - 1] = c to e; known[name!!] = c }
            }
            require(lines.isNotEmpty()) { "it is empty" }
            return FormulaText(lines, names, ops)
        }
    }
}
