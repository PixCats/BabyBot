package baby.bot.draw.three

import baby.bot.draw.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// The shapes of Sdf.kt on the CPU: same formulas as ShaderLib.SDF and
// Compiler.emit (change them together). Used by the living drawings for
// shadows and to find out which bits of a surface the camera sees.
// No allocation while evaluating; one SdfMat per thread.
// ============================================================

class SdfMat { @JvmField var id = -1; @JvmField internal val room = FloatArray(FormulaText.ROOM) }      // room: variables of formulas

abstract class SdfFn { abstract fun at(x: Float, y: Float, z: Float, m: SdfMat): Float }

object SdfCpu {
    private fun len(x: Float, y: Float) = sqrt(x * x + y * y)
    private fun len(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)
    private fun fr(x: Float) = x - floor(x)
    internal fun box(x: Float, y: Float, z: Float, hx: Float, hy: Float, hz: Float, r: Float): Float {
        val a = abs(x) - hx + r; val b = abs(y) - hy + r; val c = abs(z) - hz + r
        return len(max(a, 0f), max(b, 0f), max(c, 0f)) + min(max(a, max(b, c)), 0f) - r
    }
    private fun hash13(x0: Float, y0: Float, z0: Float): Float {
        var x = fr(x0 * 0.1031f); var y = fr(y0 * 0.1031f); var z = fr(z0 * 0.1031f)
        val d = x * (z + 31.32f) + y * (y + 31.32f) + z * (x + 31.32f); x += d; y += d; z += d
        return fr((x + y) * z)
    }
    internal fun vnoise3(x: Float, y: Float, z: Float): Float {
        val i = floor(x); val j = floor(y); val k = floor(z); var u = x - i; var v = y - j; var w = z - k
        u = u * u * (3 - 2 * u); v = v * v * (3 - 2 * v); w = w * w * (3 - 2 * w)
        fun mx(a: Float, b: Float, t: Float) = a + (b - a) * t
        return mx(mx(mx(hash13(i, j, k), hash13(i + 1, j, k), u), mx(hash13(i, j + 1, k), hash13(i + 1, j + 1, k), u), v),
            mx(mx(hash13(i, j, k + 1), hash13(i + 1, j, k + 1), u), mx(hash13(i, j + 1, k + 1), hash13(i + 1, j + 1, k + 1), u), v), w)
    }
    private fun poly(p: FloatArray, x: Float, y: Float): Float {
        val n = p.size / 2; var d = Float.MAX_VALUE; var s = 1f; var j = n - 1
        for (i in 0 until n) {
            val vx = p[2 * i]; val vy = p[2 * i + 1]; val uy = p[2 * j + 1]; val ex = p[2 * j] - vx; val ey = uy - vy; val wx = x - vx; val wy = y - vy
            val h = ((wx * ex + wy * ey) / max(1e-8f, ex * ex + ey * ey)).coerceIn(0f, 1f); val bx = wx - ex * h; val by = wy - ey * h
            d = min(d, bx * bx + by * by)
            val c1 = y >= vy; val c2 = y < uy; val c3 = ex * wy > ey * wx
            if ((c1 && c2 && c3) || (!c1 && !c2 && !c3)) s = -s
            j = i
        }
        return s * sqrt(d)
    }
    private fun flat(l: List<FloatArray>): FloatArray { val p = l.take(64); return FloatArray(p.size * 2) { p[it / 2][it % 2] } }

    private inline fun leaf(mat: Int, crossinline f: (Float, Float, Float) -> Float) = object : SdfFn() {
        override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float { m.id = mat; return f(x, y, z) }
    }

    fun compile(s: Sdf, mat: Int = 0): SdfFn = when (s) {
        is Sdf.Sphere -> { val r = s.r; leaf(mat) { x, y, z -> len(x, y, z) - r } }
        is Sdf.Box -> { val h = s.h; val r = min(s.round, min(h.x, min(h.y, h.z))); leaf(mat) { x, y, z -> box(x, y, z, h.x, h.y, h.z, r) } }
        is Sdf.CylinderY -> { val r = s.r; val hh = s.hh; val rr = min(s.round, min(r, hh)); leaf(mat) { x, y, z ->
            val a = abs(len(x, z)) - (r - rr); val b = abs(y) - (hh - rr); min(max(a, b), 0f) + len(max(a, 0f), max(b, 0f)) - rr } }
        is Sdf.ConeY -> { val h = s.hh; val r1 = s.r1; val r2 = s.r2; leaf(mat) { x, y, z ->
            val qx = len(x, z); val kx = r2 - r1; val ky = 2 * h
            val ax = qx - min(qx, if (y < 0f) r1 else r2); val ay = abs(y) - h
            val t = (((r2 - qx) * kx + (h - y) * ky) / (kx * kx + ky * ky)).coerceIn(0f, 1f); val bx = qx - r2 + kx * t; val by = y - h + ky * t
            (if (bx < 0f && ay < 0f) -1f else 1f) * sqrt(min(ax * ax + ay * ay, bx * bx + by * by)) } }
        is Sdf.Capsule -> { val a = s.a; val b = s.b - s.a; val r = s.r; val l = max(b dot b, 1e-8f); leaf(mat) { x, y, z ->
            val px = x - a.x; val py = y - a.y; val pz = z - a.z; val h = ((px * b.x + py * b.y + pz * b.z) / l).coerceIn(0f, 1f); len(px - b.x * h, py - b.y * h, pz - b.z * h) - r } }
        is Sdf.RoundCone -> if ((s.b - s.a).length() < 1e-4f) { val a = s.a; val r = max(s.r1, s.r2); leaf(mat) { x, y, z -> len(x - a.x, y - a.y, z - a.z) - r } } else {
            val a = s.a; val b = s.b - s.a; val r1 = s.r1; val r2 = s.r2; val l2 = max(b dot b, 1e-8f); val rr = r1 - r2; val a2 = l2 - rr * rr; val il = 1 / l2
            leaf(mat) { x, y, z ->
                val px = x - a.x; val py = y - a.y; val pz = z - a.z; val v = px * b.x + py * b.y + pz * b.z; val w = v - l2
                val xx = px * l2 - b.x * v; val xy = py * l2 - b.y * v; val xz = pz * l2 - b.z * v; val x2 = xx * xx + xy * xy + xz * xz; val y2 = v * v * l2; val z2 = w * w * l2
                val k = sign(rr) * rr * rr * x2
                if (sign(w) * a2 * z2 > k) sqrt(x2 + z2) * il - r2 else if (sign(v) * a2 * y2 < k) sqrt(x2 + y2) * il - r1 else (sqrt(x2 * a2 * il) + v * rr) * il - r1
            }
        }
        is Sdf.Torus -> { val a = s.major; val b = s.minor; leaf(mat) { x, y, z -> len(len(x, z) - a, y) - b } }
        is Sdf.Ellipsoid -> { val r = s.r; leaf(mat) { x, y, z -> val a = len(x / r.x, y / r.y, z / r.z); a * (a - 1) / max(len(x / (r.x * r.x), y / (r.y * r.y), z / (r.z * r.z)), 1e-6f) } }
        is Sdf.Octahedron -> { val r = s.s; leaf(mat) { x, y, z -> (abs(x) + abs(y) + abs(z) - r) * 0.57735027f } }
        is Sdf.Pyramid -> { val h = s.h; val b = s.b; val k = b / h; val n = sqrt(1 + k * k); leaf(mat) { x, y, z -> max((max(abs(x), abs(z)) - b + y * k) / n, max(-y, y - h)) } }
        is Sdf.Extrude -> { val p = flat(s.poly); val h = s.hd; val r = s.round; leaf(mat) { x, y, z -> val a = poly(p, x, y) + r; val b = abs(z) - h + r; min(max(a, b), 0f) + len(max(a, 0f), max(b, 0f)) - r } }
        is Sdf.Revolve -> { val p = flat(s.profile); leaf(mat) { x, y, z -> poly(p, len(x, z), y) } }

        is Sdf.Union -> union(s, mat)
        is Sdf.Subtract -> { val a = compile(s.a, mat); val b = compile(s.b, mat); val k = s.k; val cut = s.cutMat; object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float {
                val d = a.at(x, y, z, m); val i = m.id; val e = b.at(x, y, z, m); val j = m.id; m.id = i
                if (k > 0f) { val h = (0.5f - 0.5f * (d + e) / k).coerceIn(0f, 1f); return d + (-e - d) * h + k * h * (1 - h) }
                if (d > -e) return d
                if (cut) m.id = j
                return -e
            } } }
        is Sdf.Intersect -> { val a = compile(s.a, mat); val b = compile(s.b, mat); val k = s.k; object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float {
                val d = a.at(x, y, z, m); val i = m.id; val e = b.at(x, y, z, m)
                if (k > 0f) { val h = (0.5f - 0.5f * (e - d) / k).coerceIn(0f, 1f); if (h > 0.5f) m.id = i; return e + (d - e) * h + k * h * (1 - h) }
                if (d > e) { m.id = i; return d }
                return e
            } } }
        is Sdf.Round -> { val c = compile(s.child, mat); val r = s.r; map1(c) { it - r } }
        is Sdf.Shell -> { val c = compile(s.child, mat); val t = s.t; map1(c) { abs(it) - t } }
        is Sdf.Displace -> { val c = compile(s.child, mat); val a = s.amp; val f = s.freq; val o = s.seed * 1.37f; val k = 1f / (1f + 1.5f * abs(a) * f); object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat) = (c.at(x, y, z, m) + a * (vnoise3(x * f + o, y * f + o, z * f + o) * 2 - 1)) * k } }
        is Sdf.Twist -> { val c = compile(s.child, mat); val k = s.k; object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float { val co = cos(k * y); val si = sin(k * y); return c.at(co * x - si * z, y, si * x + co * z, m) * 0.6f } } }
        is Sdf.Bend -> { val c = compile(s.child, mat); val k = s.k; object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float { val co = cos(k * x); val si = sin(k * x); return c.at(co * x - si * y, si * x + co * y, z, m) * 0.6f } } }
        is Sdf.Mirror -> { val c = compile(s.child, mat); val a = s.axis.coerceIn(0, 2); object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat) = c.at(if (a == 0) abs(x) else x, if (a == 1) abs(y) else y, if (a == 2) abs(z) else z, m) } }
        is Sdf.Repeat -> { val c = compile(s.child, mat); val sp = s.spacing; val nx = s.nx; val ny = s.ny; val nz = s.nz; object : SdfFn() {
            fun one(v: Float, n: Int, d: Float): Float { if (n <= 1 || d <= 0f) return v; val q = v + (n - 1) * d / 2; return q - d * floor(q / d + 0.5f).coerceIn(0f, n - 1f) }
            override fun at(x: Float, y: Float, z: Float, m: SdfMat) = c.at(one(x, nx, sp.x), one(y, ny, sp.y), one(z, nz, sp.z), m) } }
        is Sdf.Xform -> { val c = compile(s.child, mat); val t = s.t; val k = s.s; val i = s.r.conjugate().toMat4(); val r = i.m.copyOf(); val same = i.isIdentity(1e-6f); object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float {
                val a = (x - t.x) / k; val b = (y - t.y) / k; val d = (z - t.z) / k
                return (if (same) c.at(a, b, d, m) else c.at(r[0] * a + r[4] * b + r[8] * d, r[1] * a + r[5] * b + r[9] * d, r[2] * a + r[6] * b + r[10] * d, m)) * k
            } } }
        is Sdf.Squash -> { val c = compile(s.child, mat); val v = s.v; val k = min(v.x, min(v.y, v.z)); object : SdfFn() { override fun at(x: Float, y: Float, z: Float, m: SdfMat) = c.at(x / v.x, y / v.y, z / v.z, m) * k } }
        is Sdf.Own -> { val o = s.shape; object : SdfFn() { override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float { m.id = mat; return o.at(x, y, z, m) } } }
        is Sdf.Mat -> compile(s.child, s.id)
        // ground, terrain, water and scatter belong to whole worlds, not to one object
        else -> leaf(-1) { _, _, _ -> 1e10f }
    }

    private inline fun map1(c: SdfFn, crossinline f: (Float) -> Float) = object : SdfFn() { override fun at(x: Float, y: Float, z: Float, m: SdfMat) = f(c.at(x, y, z, m)) }

    private fun union(s: Sdf.Union, mat: Int): SdfFn {
        val kids = Array(s.kids.size) { compile(s.kids[it], mat) }; val k = s.k
        // boxes around the bigger children: far away ones are skipped
        val bb = Array(kids.size) { i -> val c = s.kids[i]; val b = c.bounds(); if (k == 0f && kids.size >= 2 && c.countNodes() >= 3 && b.isFinite()) b.grow(0.01f) else null }
        val cs = Array(kids.size) { bb[it]?.center ?: Vec3.ZERO }; val hs = Array(kids.size) { bb[it]?.half ?: Vec3.ZERO }
        return object : SdfFn() {
            override fun at(x: Float, y: Float, z: Float, m: SdfMat): Float {
                var d = 1e10f; var id = -1
                for (i in kids.indices) {
                    if (bb[i] != null) { val c = cs[i]; val h = hs[i]; if (box(x - c.x, y - c.y, z - c.z, h.x, h.y, h.z, 0f) >= d) continue }
                    val e = kids[i].at(x, y, z, m)
                    if (k > 0f && id >= 0) { val h = (0.5f + 0.5f * (e - d) / k).coerceIn(0f, 1f); if (h <= 0.5f) id = m.id; d = e + (d - e) * h - k * h * (1 - h) }
                    else if (e < d) { d = e; id = m.id }
                }
                m.id = id; return d
            }
        }
    }
}
