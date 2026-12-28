package baby.bot.draw.path

import baby.bot.draw.core.Box
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// SVG path data -> normalised absolute commands (M L C Q Z only).
// Arcs are converted to cubics, shorthand S/T expanded, H/V turned
// into L. Pure Kotlin so the SVG importer, charts and shape presets
// can all build and measure paths in JVM tests.

sealed class PathCmd {
    data class M(val x: Float, val y: Float) : PathCmd()
    data class L(val x: Float, val y: Float) : PathCmd()
    data class C(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val x: Float, val y: Float) : PathCmd()
    data class Q(val x1: Float, val y1: Float, val x: Float, val y: Float) : PathCmd()
    object Z : PathCmd()
}

object PathData {

    class PathError(msg: String) : Exception(msg)

    fun parse(d: String, maxCmds: Int = 20_000): List<PathCmd> {
        val out = ArrayList<PathCmd>()
        val tok = Tokenizer(d)
        var cx = 0f; var cy = 0f        // current point
        var sx = 0f; var sy = 0f        // subpath start
        var lcx = 0f; var lcy = 0f      // last control point (for S/T)
        var lastCmd = ' '
        var cmd = ' '
        while (true) {
            tok.skipSep()
            if (tok.eof()) break
            val c = tok.peek()
            if (c.isLetter()) { cmd = c; tok.next() }
            else if (cmd == ' ') throw PathError("path must start with a command letter (M)")
            else if (cmd == 'M') cmd = 'L' else if (cmd == 'm') cmd = 'l'
            val rel = cmd.isLowerCase()
            fun nx(): Float = tok.num() + if (rel) cx else 0f
            fun ny(): Float = tok.num() + if (rel) cy else 0f
            when (cmd.uppercaseChar()) {
                'M' -> {
                    val x = nx(); val y = ny()
                    out.add(PathCmd.M(x, y)); cx = x; cy = y; sx = x; sy = y
                }
                'L' -> { val x = nx(); val y = ny(); out.add(PathCmd.L(x, y)); cx = x; cy = y }
                'H' -> { val x = tok.num() + if (rel) cx else 0f; out.add(PathCmd.L(x, cy)); cx = x }
                'V' -> { val y = tok.num() + if (rel) cy else 0f; out.add(PathCmd.L(cx, y)); cy = y }
                'C' -> {
                    val x1 = nx(); val y1 = ny(); val x2 = nx(); val y2 = ny(); val x = nx(); val y = ny()
                    out.add(PathCmd.C(x1, y1, x2, y2, x, y)); lcx = x2; lcy = y2; cx = x; cy = y
                }
                'S' -> {
                    val (x1, y1) = if (lastCmd.uppercaseChar() in "CS") Pair(2 * cx - lcx, 2 * cy - lcy) else Pair(cx, cy)
                    val x2 = nx(); val y2 = ny(); val x = nx(); val y = ny()
                    out.add(PathCmd.C(x1, y1, x2, y2, x, y)); lcx = x2; lcy = y2; cx = x; cy = y
                }
                'Q' -> {
                    val x1 = nx(); val y1 = ny(); val x = nx(); val y = ny()
                    out.add(PathCmd.Q(x1, y1, x, y)); lcx = x1; lcy = y1; cx = x; cy = y
                }
                'T' -> {
                    val (x1, y1) = if (lastCmd.uppercaseChar() in "QT") Pair(2 * cx - lcx, 2 * cy - lcy) else Pair(cx, cy)
                    val x = nx(); val y = ny()
                    out.add(PathCmd.Q(x1, y1, x, y)); lcx = x1; lcy = y1; cx = x; cy = y
                }
                'A' -> {
                    val rx = tok.num(); val ry = tok.num(); val rot = tok.num()
                    val large = tok.flag(); val sweep = tok.flag()
                    val x = nx(); val y = ny()
                    arcToCubics(out, cx, cy, rx, ry, rot, large, sweep, x, y)
                    cx = x; cy = y
                }
                'Z' -> { out.add(PathCmd.Z); cx = sx; cy = sy }
                else -> throw PathError("unknown path command '$cmd'")
            }
            lastCmd = cmd
            if (out.size > maxCmds) throw PathError("path has more than $maxCmds commands")
            if (cmd == 'Z' || cmd == 'z') {
                // numbers straight after Z (sloppy model output) continue as lines
                tok.skipSep()
                cmd = if (!tok.eof() && !tok.peek().isLetter()) 'L' else 'Z'
            }
        }
        return out
    }

    private class Tokenizer(val s: String) {
        var i = 0
        fun eof() = i >= s.length
        fun peek() = s[i]
        fun next() { i++ }
        fun skipSep() { while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++ }
        fun num(): Float {
            skipSep()
            val st = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var dot = false
            while (i < s.length && (s[i].isDigit() || (s[i] == '.' && !dot))) { if (s[i] == '.') dot = true; i++ }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E') && i + 1 < s.length && (s[i + 1].isDigit() || s[i + 1] == '-' || s[i + 1] == '+')) {
                i++
                if (s[i] == '-' || s[i] == '+') i++
                while (i < s.length && s[i].isDigit()) i++
            }
            if (st == i) throw PathError("expected a number at position $st")
            return s.substring(st, i).toFloatOrNull() ?: throw PathError("bad number '${s.substring(st, i)}'")
        }
        fun flag(): Boolean {
            skipSep()
            if (i < s.length && (s[i] == '0' || s[i] == '1')) { val f = s[i] == '1'; i++; return f }
            return num() != 0f
        }
    }

    // Standard SVG arc endpoint -> centre parameterisation, then split
    // into <= 90deg segments approximated by cubics.
    private fun arcToCubics(out: MutableList<PathCmd>, x0: Float, y0: Float, rxIn: Float, ryIn: Float, rotDeg: Float,
                            large: Boolean, sweep: Boolean, x: Float, y: Float) {
        if (x0 == x && y0 == y) return
        var rx = abs(rxIn); var ry = abs(ryIn)
        if (rx == 0f || ry == 0f) { out.add(PathCmd.L(x, y)); return }
        val phi = Math.toRadians(rotDeg.toDouble())
        val cosP = cos(phi); val sinP = sin(phi)
        val dx2 = (x0 - x) / 2.0; val dy2 = (y0 - y) / 2.0
        val x1p = cosP * dx2 + sinP * dy2
        val y1p = -sinP * dx2 + cosP * dy2
        var rxd = rx.toDouble(); var ryd = ry.toDouble()
        val lam = (x1p * x1p) / (rxd * rxd) + (y1p * y1p) / (ryd * ryd)
        if (lam > 1) { val s = sqrt(lam); rxd *= s; ryd *= s }
        val sign = if (large == sweep) -1.0 else 1.0
        val num = rxd * rxd * ryd * ryd - rxd * rxd * y1p * y1p - ryd * ryd * x1p * x1p
        val den = rxd * rxd * y1p * y1p + ryd * ryd * x1p * x1p
        val coef = sign * sqrt(maxOf(0.0, num / den))
        val cxp = coef * (rxd * y1p / ryd)
        val cyp = coef * -(ryd * x1p / rxd)
        val cxx = cosP * cxp - sinP * cyp + (x0 + x) / 2.0
        val cyy = sinP * cxp + cosP * cyp + (y0 + y) / 2.0
        fun ang(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val dot = ux * vx + uy * vy
            val len = sqrt(ux * ux + uy * uy) * sqrt(vx * vx + vy * vy)
            var a = acos((dot / len).coerceIn(-1.0, 1.0))
            if (ux * vy - uy * vx < 0) a = -a
            return a
        }
        val th1 = ang(1.0, 0.0, (x1p - cxp) / rxd, (y1p - cyp) / ryd)
        var dth = ang((x1p - cxp) / rxd, (y1p - cyp) / ryd, (-x1p - cxp) / rxd, (-y1p - cyp) / ryd)
        if (!sweep && dth > 0) dth -= 2 * Math.PI
        if (sweep && dth < 0) dth += 2 * Math.PI
        val segs = ceil(abs(dth) / (Math.PI / 2)).toInt().coerceAtLeast(1)
        val delta = dth / segs
        val t = 4.0 / 3.0 * tan(delta / 4)
        var a = th1
        for (k in 0 until segs) {
            val c1 = cos(a); val s1 = sin(a)
            val a2 = a + delta
            val c2 = cos(a2); val s2 = sin(a2)
            fun px(cx_: Double, sy_: Double) = (cosP * rxd * cx_ - sinP * ryd * sy_ + cxx).toFloat()
            fun py(cx_: Double, sy_: Double) = (sinP * rxd * cx_ + cosP * ryd * sy_ + cyy).toFloat()
            out.add(PathCmd.C(
                px(c1 - t * s1, s1 + t * c1), py(c1 - t * s1, s1 + t * c1),
                px(c2 + t * s2, s2 - t * c2), py(c2 + t * s2, s2 - t * c2),
                if (k == segs - 1) x else px(c2, s2), if (k == segs - 1) y else py(c2, s2)
            ))
            a = a2
        }
    }

    // Bounds via curve sampling - tight enough for layout/reporting.
    fun bounds(cmds: List<PathCmd>): Box? {
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var any = false
        fun add(x: Float, y: Float) { any = true; x0 = minOf(x0, x); y0 = minOf(y0, y); x1 = maxOf(x1, x); y1 = maxOf(y1, y) }
        var cx = 0f; var cy = 0f
        for (c in cmds) when (c) {
            is PathCmd.M -> { add(c.x, c.y); cx = c.x; cy = c.y }
            is PathCmd.L -> { add(c.x, c.y); cx = c.x; cy = c.y }
            is PathCmd.C -> {
                for (k in 1..12) {
                    val t = k / 12f; val u = 1 - t
                    add(u * u * u * cx + 3 * u * u * t * c.x1 + 3 * u * t * t * c.x2 + t * t * t * c.x,
                        u * u * u * cy + 3 * u * u * t * c.y1 + 3 * u * t * t * c.y2 + t * t * t * c.y)
                }
                cx = c.x; cy = c.y
            }
            is PathCmd.Q -> {
                for (k in 1..8) {
                    val t = k / 8f; val u = 1 - t
                    add(u * u * cx + 2 * u * t * c.x1 + t * t * c.x, u * u * cy + 2 * u * t * c.y1 + t * t * c.y)
                }
                cx = c.x; cy = c.y
            }
            PathCmd.Z -> {}
        }
        return if (any) Box(x0, y0, x1 - x0, y1 - y0) else null
    }

    // x' = a*x + c*y + e ; y' = b*x + d*y + f  (SVG matrix order)
    fun transform(cmds: List<PathCmd>, a: Float, b: Float, c: Float, d: Float, e: Float, f: Float): List<PathCmd> {
        fun tx(x: Float, y: Float) = a * x + c * y + e
        fun ty(x: Float, y: Float) = b * x + d * y + f
        return cmds.map { k ->
            when (k) {
                is PathCmd.M -> PathCmd.M(tx(k.x, k.y), ty(k.x, k.y))
                is PathCmd.L -> PathCmd.L(tx(k.x, k.y), ty(k.x, k.y))
                is PathCmd.C -> PathCmd.C(tx(k.x1, k.y1), ty(k.x1, k.y1), tx(k.x2, k.y2), ty(k.x2, k.y2), tx(k.x, k.y), ty(k.x, k.y))
                is PathCmd.Q -> PathCmd.Q(tx(k.x1, k.y1), ty(k.x1, k.y1), tx(k.x, k.y), ty(k.x, k.y))
                PathCmd.Z -> PathCmd.Z
            }
        }
    }

    // Approximate length (for text on path fitting).
    fun length(cmds: List<PathCmd>): Float {
        var len = 0.0
        var cx = 0f; var cy = 0f; var sx = 0f; var sy = 0f
        fun seg(x: Float, y: Float) { len += sqrt(((x - cx) * (x - cx) + (y - cy) * (y - cy)).toDouble()); cx = x; cy = y }
        for (c in cmds) when (c) {
            is PathCmd.M -> { cx = c.x; cy = c.y; sx = cx; sy = cy }
            is PathCmd.L -> seg(c.x, c.y)
            is PathCmd.C -> {
                val ox = cx; val oy = cy
                for (k in 1..16) {
                    val t = k / 16f; val u = 1 - t
                    seg(u * u * u * ox + 3 * u * u * t * c.x1 + 3 * u * t * t * c.x2 + t * t * t * c.x,
                        u * u * u * oy + 3 * u * u * t * c.y1 + 3 * u * t * t * c.y2 + t * t * t * c.y)
                }
            }
            is PathCmd.Q -> {
                val ox = cx; val oy = cy
                for (k in 1..12) {
                    val t = k / 12f; val u = 1 - t
                    seg(u * u * ox + 2 * u * t * c.x1 + t * t * c.x, u * u * oy + 2 * u * t * c.y1 + t * t * c.y)
                }
            }
            PathCmd.Z -> seg(sx, sy)
        }
        return len.toFloat()
    }

    fun toD(cmds: List<PathCmd>): String = cmds.joinToString(" ") { c ->
        fun f(v: Float) = baby.bot.draw.core.JV.fmtNum(v.toDouble())
        when (c) {
            is PathCmd.M -> "M${f(c.x)} ${f(c.y)}"
            is PathCmd.L -> "L${f(c.x)} ${f(c.y)}"
            is PathCmd.C -> "C${f(c.x1)} ${f(c.y1)} ${f(c.x2)} ${f(c.y2)} ${f(c.x)} ${f(c.y)}"
            is PathCmd.Q -> "Q${f(c.x1)} ${f(c.y1)} ${f(c.x)} ${f(c.y)}"
            PathCmd.Z -> "Z"
        }
    }
}
