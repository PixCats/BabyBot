package baby.bot.draw.math

import baby.bot.draw.core.Box
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

// "Our numpy": only the maths the engine needs. Deterministic
// everywhere (same seed -> same numbers on every device/JVM).

class Rng(seed: Long) {
    private var s = seed xor 0x5DEECE66DL

    fun nextLong(): Long {
        // SplitMix64
        s += -0x61c8864680b583ebL
        var z = s
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    fun nextFloat(): Float = (nextLong() ushr 40).toFloat() / (1L shl 24).toFloat()
    fun range(a: Float, b: Float) = a + (b - a) * nextFloat()
}

// 2D affine, SVG order: x' = a x + c y + e ; y' = b x + d y + f
data class Affine(val a: Float = 1f, val b: Float = 0f, val c: Float = 0f, val d: Float = 1f, val e: Float = 0f, val f: Float = 0f) {

    operator fun times(o: Affine) = Affine(
        a * o.a + c * o.b, b * o.a + d * o.b,
        a * o.c + c * o.d, b * o.c + d * o.d,
        a * o.e + c * o.f + e, b * o.e + d * o.f + f
    )

    fun mapX(x: Float, y: Float) = a * x + c * y + e
    fun mapY(x: Float, y: Float) = b * x + d * y + f

    fun mapBox(bx: Box): Box {
        val xs = floatArrayOf(mapX(bx.x, bx.y), mapX(bx.right, bx.y), mapX(bx.x, bx.bottom), mapX(bx.right, bx.bottom))
        val ys = floatArrayOf(mapY(bx.x, bx.y), mapY(bx.right, bx.y), mapY(bx.x, bx.bottom), mapY(bx.right, bx.bottom))
        val x0 = xs.min(); val y0 = ys.min()
        return Box(x0, y0, xs.max() - x0, ys.max() - y0)
    }

    companion object {
        val I = Affine()
        fun translate(x: Float, y: Float) = Affine(e = x, f = y)
        fun scale(sx: Float, sy: Float) = Affine(a = sx, d = sy)
        fun rotate(deg: Float): Affine {
            val r = Math.toRadians(deg.toDouble())
            val cs = cos(r).toFloat(); val sn = sin(r).toFloat()
            return Affine(cs, sn, -sn, cs, 0f, 0f)
        }
        fun of(m: FloatArray) = Affine(m[0], m[1], m[2], m[3], m[4], m[5])
    }
}

object NiceTicks {
    // Classic "nice numbers" axis (Heckbert). Returns (min, max, step).
    fun compute(lo: Double, hi: Double, target: Int = 5): Triple<Double, Double, Double> {
        var a = lo; var b = hi
        if (a == b) { if (a == 0.0) { b = 1.0 } else { a -= abs(a) * 0.1; b += abs(b) * 0.1 } }
        if (a > b) { val t = a; a = b; b = t }
        val range = nice(b - a, false)
        val step = nice(range / (target - 1).coerceAtLeast(1), true)
        val nMin = floor(a / step) * step
        val nMax = ceil(b / step) * step
        return Triple(nMin, nMax, step)
    }

    private fun nice(x: Double, round: Boolean): Double {
        val exp = floor(log10(x))
        val f = x / 10.0.pow(exp)
        val nf = if (round) when {
            f < 1.5 -> 1.0; f < 3 -> 2.0; f < 7 -> 5.0; else -> 10.0
        } else when {
            f <= 1 -> 1.0; f <= 2 -> 2.0; f <= 5 -> 5.0; else -> 10.0
        }
        return nf * 10.0.pow(exp)
    }

    fun format(v: Double, step: Double, fmt: String?): String {
        val decimals = if (step >= 1 || step == 0.0) 0 else (-floor(log10(step))).toInt().coerceIn(0, 6)
        fun plain(x: Double, dec: Int) = "%,.${dec}f".format(java.util.Locale.US, x)
        val f = fmt?.lowercase()
        return when {
            f == null || f == "number" || f == "auto" -> plain(v, decimals)
            f == "percent" || f == "%" -> plain(v, decimals) + "%"
            f == "ratio" -> plain(v * 100, maxOf(0, decimals - 2)) + "%"
            f == "compact" -> compact(v)
            f.startsWith("currency") -> {
                val sym = fmt.substringAfter(':', "£").ifEmpty { "£" }
                (if (v < 0) "-" else "") + sym + plain(abs(v), decimals)
            }
            f.startsWith("prefix:") -> fmt.substringAfter(':') + plain(v, decimals)
            f.startsWith("suffix:") -> plain(v, decimals) + fmt.substringAfter(':')
            else -> plain(v, decimals)
        }
    }

    fun compact(v: Double): String {
        val a = abs(v)
        fun t(x: Double, s: String) = (if (x == floor(x)) "%.0f" else "%.1f").format(java.util.Locale.US, x) + s
        return (if (v < 0) "-" else "") + when {
            a >= 1e12 -> t(a / 1e12, "T")
            a >= 1e9 -> t(a / 1e9, "B")
            a >= 1e6 -> t(a / 1e6, "M")
            a >= 1e3 -> t(a / 1e3, "k")
            else -> t(a, "")
        }
    }
}
