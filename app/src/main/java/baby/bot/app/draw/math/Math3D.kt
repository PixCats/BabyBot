package baby.bot.draw.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// 3D maths for BabyDraw 3D. Pure Kotlin, JVM-tested.
//
// Conventions (same as the generated shaders):
//  - right-handed, Y up, units = metres
//  - Mat4 is column-major (m[col*4+row]), vectors are columns,
//    transforms compose right-to-left: T * R * S * p
//  - rotations from the model arrive as yaw/pitch/roll degrees and
//    are converted to quaternions (no gimbal lock when composing),
//    shaders only ever receive final matrices.
// ============================================================

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    operator fun div(s: Float) = Vec3(x / s, y / s, z / s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    fun mul(o: Vec3) = Vec3(x * o.x, y * o.y, z * o.z)
    infix fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun length() = sqrt(x * x + y * y + z * z)
    fun normalized(): Vec3 { val l = length(); return if (l < 1e-12f) Vec3(0f, 1f, 0f) else this / l }
    fun min(o: Vec3) = Vec3(minOf(x, o.x), minOf(y, o.y), minOf(z, o.z))
    fun max(o: Vec3) = Vec3(maxOf(x, o.x), maxOf(y, o.y), maxOf(z, o.z))
    fun abs() = Vec3(abs(x), abs(y), abs(z))
    fun maxComp() = maxOf(x, maxOf(y, z))
    fun lerp(o: Vec3, t: Float) = Vec3(x + (o.x - x) * t, y + (o.y - y) * t, z + (o.z - z) * t)
    fun arr() = floatArrayOf(x, y, z)

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val ONE = Vec3(1f, 1f, 1f)
        val UP = Vec3(0f, 1f, 0f)
        fun of(a: FloatArray?, d: Vec3): Vec3 = if (a == null || a.isEmpty()) d else
            Vec3(a.getOrElse(0) { d.x }, a.getOrElse(1) { d.y }, a.getOrElse(2) { d.z })
        fun all(v: Float) = Vec3(v, v, v)
    }
}

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {

    operator fun times(q: Quat) = Quat(
        w * q.x + x * q.w + y * q.z - z * q.y,
        w * q.y - x * q.z + y * q.w + z * q.x,
        w * q.z + x * q.y - y * q.x + z * q.w,
        w * q.w - x * q.x - y * q.y - z * q.z
    )

    fun length() = sqrt(x * x + y * y + z * z + w * w)
    fun normalized(): Quat { val l = length(); return if (l < 1e-12f) IDENTITY else Quat(x / l, y / l, z / l, w / l) }
    fun conjugate() = Quat(-x, -y, -z, w)

    fun rotate(v: Vec3): Vec3 {
        // v' = q v q*, expanded
        val u = Vec3(x, y, z)
        val uv = u cross v
        val uuv = u cross uv
        return v + (uv * w + uuv) * 2f
    }

    fun slerp(o: Quat, t: Float): Quat {
        var c = x * o.x + y * o.y + z * o.z + w * o.w
        var b = o
        if (c < 0f) { c = -c; b = Quat(-o.x, -o.y, -o.z, -o.w) }
        if (c > 0.9995f) {
            return Quat(x + (b.x - x) * t, y + (b.y - y) * t, z + (b.z - z) * t, w + (b.w - w) * t).normalized()
        }
        val th = acos(c.coerceIn(-1f, 1f))
        val s = sin(th)
        val a0 = sin((1 - t) * th) / s
        val a1 = sin(t * th) / s
        return Quat(x * a0 + b.x * a1, y * a0 + b.y * a1, z * a0 + b.z * a1, w * a0 + b.w * a1)
    }

    fun toMat4(): Mat4 {
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        return Mat4(floatArrayOf(
            1 - 2 * (yy + zz), 2 * (xy + wz), 2 * (xz - wy), 0f,
            2 * (xy - wz), 1 - 2 * (xx + zz), 2 * (yz + wx), 0f,
            2 * (xz + wy), 2 * (yz - wx), 1 - 2 * (xx + yy), 0f,
            0f, 0f, 0f, 1f
        ))
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun axisAngle(axis: Vec3, deg: Float): Quat {
            val a = axis.normalized()
            val h = Math.toRadians(deg.toDouble()).toFloat() / 2f
            val s = sin(h)
            return Quat(a.x * s, a.y * s, a.z * s, cos(h))
        }

        // Model-friendly: yaw about Y, then pitch about X, then roll about Z (YXZ),
        // the usual camera/vehicle convention.
        fun fromYawPitchRoll(yawDeg: Float, pitchDeg: Float, rollDeg: Float): Quat =
            (axisAngle(Vec3.UP, yawDeg) * axisAngle(Vec3(1f, 0f, 0f), pitchDeg) * axisAngle(Vec3(0f, 0f, 1f), rollDeg)).normalized()
    }
}

class Mat4(val m: FloatArray = IDENTITY_ARR.copyOf()) {

    operator fun get(col: Int, row: Int) = m[col * 4 + row]

    operator fun times(o: Mat4): Mat4 {
        val r = FloatArray(16)
        for (c in 0 until 4) for (rw in 0 until 4) {
            var s = 0f
            for (k in 0 until 4) s += m[k * 4 + rw] * o.m[c * 4 + k]
            r[c * 4 + rw] = s
        }
        return Mat4(r)
    }

    fun point(v: Vec3) = Vec3(
        m[0] * v.x + m[4] * v.y + m[8] * v.z + m[12],
        m[1] * v.x + m[5] * v.y + m[9] * v.z + m[13],
        m[2] * v.x + m[6] * v.y + m[10] * v.z + m[14]
    )

    fun dir(v: Vec3) = Vec3(
        m[0] * v.x + m[4] * v.y + m[8] * v.z,
        m[1] * v.x + m[5] * v.y + m[9] * v.z,
        m[2] * v.x + m[6] * v.y + m[10] * v.z
    )

    // Largest axis scale (SDFs evaluated in object space must have their
    // distance multiplied by the smallest scale to stay conservative).
    fun minScale(): Float {
        val sx = Vec3(m[0], m[1], m[2]).length(); val sy = Vec3(m[4], m[5], m[6]).length(); val sz = Vec3(m[8], m[9], m[10]).length()
        return minOf(sx, minOf(sy, sz))
    }

    fun inverse(): Mat4 {
        val a = m
        val inv = FloatArray(16)
        inv[0] = a[5] * a[10] * a[15] - a[5] * a[11] * a[14] - a[9] * a[6] * a[15] + a[9] * a[7] * a[14] + a[13] * a[6] * a[11] - a[13] * a[7] * a[10]
        inv[4] = -a[4] * a[10] * a[15] + a[4] * a[11] * a[14] + a[8] * a[6] * a[15] - a[8] * a[7] * a[14] - a[12] * a[6] * a[11] + a[12] * a[7] * a[10]
        inv[8] = a[4] * a[9] * a[15] - a[4] * a[11] * a[13] - a[8] * a[5] * a[15] + a[8] * a[7] * a[13] + a[12] * a[5] * a[11] - a[12] * a[7] * a[9]
        inv[12] = -a[4] * a[9] * a[14] + a[4] * a[10] * a[13] + a[8] * a[5] * a[14] - a[8] * a[6] * a[13] - a[12] * a[5] * a[10] + a[12] * a[6] * a[9]
        inv[1] = -a[1] * a[10] * a[15] + a[1] * a[11] * a[14] + a[9] * a[2] * a[15] - a[9] * a[3] * a[14] - a[13] * a[2] * a[11] + a[13] * a[3] * a[10]
        inv[5] = a[0] * a[10] * a[15] - a[0] * a[11] * a[14] - a[8] * a[2] * a[15] + a[8] * a[3] * a[14] + a[12] * a[2] * a[11] - a[12] * a[3] * a[10]
        inv[9] = -a[0] * a[9] * a[15] + a[0] * a[11] * a[13] + a[8] * a[1] * a[15] - a[8] * a[3] * a[13] - a[12] * a[1] * a[11] + a[12] * a[3] * a[9]
        inv[13] = a[0] * a[9] * a[14] - a[0] * a[10] * a[13] - a[8] * a[1] * a[14] + a[8] * a[2] * a[13] + a[12] * a[1] * a[10] - a[12] * a[2] * a[9]
        inv[2] = a[1] * a[6] * a[15] - a[1] * a[7] * a[14] - a[5] * a[2] * a[15] + a[5] * a[3] * a[14] + a[13] * a[2] * a[7] - a[13] * a[3] * a[6]
        inv[6] = -a[0] * a[6] * a[15] + a[0] * a[7] * a[14] + a[4] * a[2] * a[15] - a[4] * a[3] * a[14] - a[12] * a[2] * a[7] + a[12] * a[3] * a[6]
        inv[10] = a[0] * a[5] * a[15] - a[0] * a[7] * a[13] - a[4] * a[1] * a[15] + a[4] * a[3] * a[13] + a[12] * a[1] * a[7] - a[12] * a[3] * a[5]
        inv[14] = -a[0] * a[5] * a[14] + a[0] * a[6] * a[13] + a[4] * a[1] * a[14] - a[4] * a[2] * a[13] - a[12] * a[1] * a[6] + a[12] * a[2] * a[5]
        inv[3] = -a[1] * a[6] * a[11] + a[1] * a[7] * a[10] + a[5] * a[2] * a[11] - a[5] * a[3] * a[10] - a[9] * a[2] * a[7] + a[9] * a[3] * a[6]
        inv[7] = a[0] * a[6] * a[11] - a[0] * a[7] * a[10] - a[4] * a[2] * a[11] + a[4] * a[3] * a[10] + a[8] * a[2] * a[7] - a[8] * a[3] * a[6]
        inv[11] = -a[0] * a[5] * a[11] + a[0] * a[7] * a[9] + a[4] * a[1] * a[11] - a[4] * a[3] * a[9] - a[8] * a[1] * a[7] + a[8] * a[3] * a[5]
        inv[15] = a[0] * a[5] * a[10] - a[0] * a[6] * a[9] - a[4] * a[1] * a[10] + a[4] * a[2] * a[9] + a[8] * a[1] * a[6] - a[8] * a[2] * a[5]
        var det = a[0] * inv[0] + a[1] * inv[4] + a[2] * inv[8] + a[3] * inv[12]
        if (abs(det) < 1e-20f) return Mat4()
        det = 1f / det
        for (i in 0 until 16) inv[i] *= det
        return Mat4(inv)
    }

    fun isIdentity(eps: Float = 1e-6f) = m.indices.all { abs(m[it] - IDENTITY_ARR[it]) < eps }

    companion object {
        val IDENTITY_ARR = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        fun translate(t: Vec3) = Mat4(floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, t.x, t.y, t.z, 1f))
        fun scale(s: Vec3) = Mat4(floatArrayOf(s.x, 0f, 0f, 0f, 0f, s.y, 0f, 0f, 0f, 0f, s.z, 0f, 0f, 0f, 0f, 1f))
        fun trs(t: Vec3, r: Quat, s: Vec3) = translate(t) * r.toMat4() * scale(s)

        // Camera-to-world for a camera at eye looking at target (camera looks down -Z).
        fun lookAtCamToWorld(eye: Vec3, target: Vec3, up: Vec3 = Vec3.UP): Mat4 {
            val f = (target - eye).normalized()
            var r = f cross up
            if (r.length() < 1e-5f) r = f cross Vec3(0f, 0f, 1f)
            r = r.normalized()
            val u = r cross f
            return Mat4(floatArrayOf(r.x, r.y, r.z, 0f, u.x, u.y, u.z, 0f, -f.x, -f.y, -f.z, 0f, eye.x, eye.y, eye.z, 1f))
        }

        fun perspective(fovYDeg: Float, aspect: Float, near: Float, far: Float): Mat4 {
            val f = 1f / tan(Math.toRadians(fovYDeg.toDouble()).toFloat() / 2f)
            val nf = 1f / (near - far)
            return Mat4(floatArrayOf(f / aspect, 0f, 0f, 0f, 0f, f, 0f, 0f, 0f, 0f, (far + near) * nf, -1f, 0f, 0f, 2f * far * near * nf, 0f))
        }
    }
}

// ============================================================
// CPU noise. The FORMULAS match the AGSL library in three/ShaderLib
// (same hash, same interpolation), so terrain height computed here
// for placing houses/trees agrees with what the GPU draws.
// ============================================================
object Noise3 {

    private fun fract(x: Float) = x - floor(x)

    // identical to hash12 in the shaders
    fun hash12(px: Float, py: Float): Float {
        var x = fract(px * 0.1031f); var y = fract(py * 0.1031f); var z = fract(px * 0.1031f)
        val d = x * (y + 33.33f) + y * (z + 33.33f) + z * (x + 33.33f)
        x += d; y += d; z += d
        return fract((x + y) * z)
    }

    fun vnoise(px: Float, py: Float): Float {
        val ix = floor(px); val iy = floor(py)
        val fx = px - ix; val fy = py - iy
        val a = hash12(ix, iy); val b = hash12(ix + 1f, iy); val c = hash12(ix, iy + 1f); val d = hash12(ix + 1f, iy + 1f)
        val ux = fx * fx * (3f - 2f * fx); val uy = fy * fy * (3f - 2f * fy)
        return (a + (b - a) * ux) + ((c + (d - c) * ux) - (a + (b - a) * ux)) * uy
    }

    fun fbm(px: Float, py: Float, oct: Int): Float {
        var v = 0f; var a = 0.5f; var x = px; var y = py
        for (i in 0 until oct) {
            v += a * vnoise(x, y)
            val nx = x * 2.03f + 17.1f; val ny = y * 2.03f + 9.7f
            x = nx; y = ny
            a *= 0.5f
        }
        return v
    }

    // Classic 2D gradient (Perlin-style) noise in [-1,1]
    fun perlin(px: Float, py: Float): Float {
        val ix = floor(px); val iy = floor(py)
        val fx = px - ix; val fy = py - iy
        fun g(cx: Float, cy: Float, dx: Float, dy: Float): Float {
            val a = hash12(cx, cy) * 6.2831853f
            return cos(a) * dx + sin(a) * dy
        }
        val ux = fx * fx * fx * (fx * (fx * 6f - 15f) + 10f)
        val uy = fy * fy * fy * (fy * (fy * 6f - 15f) + 10f)
        val n00 = g(ix, iy, fx, fy); val n10 = g(ix + 1, iy, fx - 1, fy)
        val n01 = g(ix, iy + 1, fx, fy - 1); val n11 = g(ix + 1, iy + 1, fx - 1, fy - 1)
        val nx0 = n00 + (n10 - n00) * ux; val nx1 = n01 + (n11 - n01) * ux
        return (nx0 + (nx1 - nx0) * uy) * 1.414f
    }

    // 2D simplex noise in roughly [-1,1]
    fun simplex(xin: Float, yin: Float): Float {
        val f2 = 0.36602540f; val g2 = 0.21132487f
        val s = (xin + yin) * f2
        val i = floor(xin + s); val j = floor(yin + s)
        val t = (i + j) * g2
        val x0 = xin - (i - t); val y0 = yin - (j - t)
        val i1: Float; val j1: Float
        if (x0 > y0) { i1 = 1f; j1 = 0f } else { i1 = 0f; j1 = 1f }
        val x1 = x0 - i1 + g2; val y1 = y0 - j1 + g2
        val x2 = x0 - 1f + 2f * g2; val y2 = y0 - 1f + 2f * g2
        fun corner(cx: Float, cy: Float, dx: Float, dy: Float): Float {
            var tt = 0.5f - dx * dx - dy * dy
            if (tt < 0f) return 0f
            tt *= tt
            val a = hash12(cx, cy) * 6.2831853f
            return tt * tt * (cos(a) * dx + sin(a) * dy)
        }
        return 70f * (corner(i, j, x0, y0) + corner(i + i1, j + j1, x1, y1) + corner(i + 1, j + 1, x2, y2))
    }

    fun ridged(px: Float, py: Float, oct: Int): Float {
        var v = 0f; var a = 0.5f; var x = px; var y = py
        for (i in 0 until oct) {
            val n = 1f - abs(perlin(x, y))
            v += a * n * n
            x = x * 2.01f + 5.3f; y = y * 2.01f + 1.7f
            a *= 0.5f
        }
        return v
    }

    // Curl of a scalar potential -> divergence-free 2D flow (swirly
    // turbulence for particles that never clumps into sinks).
    fun curl(px: Float, py: Float): Pair<Float, Float> {
        val e = 0.01f
        val n1 = simplex(px, py + e); val n2 = simplex(px, py - e)
        val n3 = simplex(px + e, py); val n4 = simplex(px - e, py)
        return Pair((n1 - n2) / (2 * e), -(n3 - n4) / (2 * e))
    }
}
