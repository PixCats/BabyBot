package baby.bot.draw.path

import baby.bot.draw.math.Rng
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

// Shape presets: paths generated to fill a box, so the model writes
// {"type":"shape","shape":"star","points":5} instead of computing
// star vertices itself. All coordinates are in the box passed in.

object Shapes {

    val NAMES = listOf(
        "star", "polygon", "triangle", "diamond", "heart", "arrow", "bubble", "cloud",
        "blob", "burst", "ring", "wave", "check", "cross", "plus"
    )

    // Returns commands + whether the even-odd fill rule is needed.
    fun build(shape: String, x: Float, y: Float, w: Float, h: Float,
              p: Map<String, Float>, f: Map<String, String>, seed: Long): Pair<List<PathCmd>, Boolean> {
        val cx = x + w / 2; val cy = y + h / 2
        val rx = w / 2; val ry = h / 2
        return when (shape) {
            "star" -> star(cx, cy, rx, ry, (p["points"] ?: 5f).toInt().coerceIn(3, 64), (p["inner"] ?: 0.5f).coerceIn(0.05f, 0.95f),
                p["rotate"] ?: 0f) to false
            "polygon" -> regular(cx, cy, rx, ry, (p["sides"] ?: 6f).toInt().coerceIn(3, 64), p["rotate"] ?: 0f) to false
            "triangle" -> listOf(PathCmd.M(cx, y), PathCmd.L(x + w, y + h), PathCmd.L(x, y + h), PathCmd.Z) to false
            "diamond" -> listOf(PathCmd.M(cx, y), PathCmd.L(x + w, cy), PathCmd.L(cx, y + h), PathCmd.L(x, cy), PathCmd.Z) to false
            "heart" -> heart(x, y, w, h) to false
            "arrow" -> arrow(x, y, w, h, f["dir"] ?: "right", (p["head"] ?: 0.4f).coerceIn(0.1f, 0.9f), (p["shaft"] ?: 0.4f).coerceIn(0.05f, 1f)) to false
            "bubble" -> bubble(x, y, w, h, f["tail"] ?: "bottom-left", p["radius"] ?: min(w, h) * 0.18f) to false
            "cloud" -> cloud(x, y, w, h) to false
            "blob" -> blob(cx, cy, rx, ry, (p["wobble"] ?: 0.25f).coerceIn(0f, 0.6f), (p["points"] ?: 7f).toInt().coerceIn(3, 24), seed) to false
            "burst" -> star(cx, cy, rx, ry, (p["points"] ?: 16f).toInt().coerceIn(4, 96), 1f - (p["depth"] ?: 0.2f).coerceIn(0.02f, 0.9f), p["rotate"] ?: 0f) to false
            "ring" -> (ellipse(cx, cy, rx, ry, false) + ellipse(cx, cy, rx * (1 - (p["thickness"] ?: 0.2f).coerceIn(0.01f, 0.99f)),
                ry * (1 - (p["thickness"] ?: 0.2f).coerceIn(0.01f, 0.99f)), true)) to true
            "wave" -> wave(x, y, w, h, (p["amplitude"] ?: 0.15f).coerceIn(0f, 0.5f), (p["frequency"] ?: 2f).coerceIn(0.25f, 40f), p["phase"] ?: 0f) to false
            "check" -> check(x, y, w, h) to false
            "cross" -> cross(x, y, w, h, (p["thickness"] ?: 0.22f).coerceIn(0.05f, 0.6f)) to false
            "plus" -> plus(x, y, w, h, (p["thickness"] ?: 0.3f).coerceIn(0.05f, 0.9f)) to false
            else -> ellipse(cx, cy, rx, ry, false) to false
        }
    }

    fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float, reverse: Boolean): List<PathCmd> {
        val k = 0.5522848f
        val ox = rx * k; val oy = ry * k
        return if (!reverse) listOf(
            PathCmd.M(cx + rx, cy),
            PathCmd.C(cx + rx, cy + oy, cx + ox, cy + ry, cx, cy + ry),
            PathCmd.C(cx - ox, cy + ry, cx - rx, cy + oy, cx - rx, cy),
            PathCmd.C(cx - rx, cy - oy, cx - ox, cy - ry, cx, cy - ry),
            PathCmd.C(cx + ox, cy - ry, cx + rx, cy - oy, cx + rx, cy),
            PathCmd.Z
        ) else listOf(
            PathCmd.M(cx + rx, cy),
            PathCmd.C(cx + rx, cy - oy, cx + ox, cy - ry, cx, cy - ry),
            PathCmd.C(cx - ox, cy - ry, cx - rx, cy - oy, cx - rx, cy),
            PathCmd.C(cx - rx, cy + oy, cx - ox, cy + ry, cx, cy + ry),
            PathCmd.C(cx + ox, cy + ry, cx + rx, cy + oy, cx + rx, cy),
            PathCmd.Z
        )
    }

    private fun star(cx: Float, cy: Float, rx: Float, ry: Float, n: Int, inner: Float, rotDeg: Float): List<PathCmd> {
        val out = ArrayList<PathCmd>()
        val start = -PI / 2 + Math.toRadians(rotDeg.toDouble())
        for (i in 0 until n * 2) {
            val r = if (i % 2 == 0) 1f else inner
            val a = start + i * PI / n
            val px = cx + (cos(a) * rx * r).toFloat()
            val py = cy + (sin(a) * ry * r).toFloat()
            out.add(if (i == 0) PathCmd.M(px, py) else PathCmd.L(px, py))
        }
        out.add(PathCmd.Z)
        return out
    }

    private fun regular(cx: Float, cy: Float, rx: Float, ry: Float, n: Int, rotDeg: Float): List<PathCmd> {
        val out = ArrayList<PathCmd>()
        val start = -PI / 2 + Math.toRadians(rotDeg.toDouble())
        for (i in 0 until n) {
            val a = start + i * 2 * PI / n
            val px = cx + (cos(a) * rx).toFloat()
            val py = cy + (sin(a) * ry).toFloat()
            out.add(if (i == 0) PathCmd.M(px, py) else PathCmd.L(px, py))
        }
        out.add(PathCmd.Z)
        return out
    }

    private fun heart(x: Float, y: Float, w: Float, h: Float): List<PathCmd> {
        fun px(u: Float) = x + u * w
        fun py(v: Float) = y + v * h
        return listOf(
            PathCmd.M(px(0.5f), py(0.95f)),
            PathCmd.C(px(0.2f), py(0.72f), px(0.0f), py(0.55f), px(0.0f), py(0.32f)),
            PathCmd.C(px(0.0f), py(0.12f), px(0.15f), py(0.02f), px(0.28f), py(0.02f)),
            PathCmd.C(px(0.38f), py(0.02f), px(0.46f), py(0.08f), px(0.5f), py(0.18f)),
            PathCmd.C(px(0.54f), py(0.08f), px(0.62f), py(0.02f), px(0.72f), py(0.02f)),
            PathCmd.C(px(0.85f), py(0.02f), px(1.0f), py(0.12f), px(1.0f), py(0.32f)),
            PathCmd.C(px(1.0f), py(0.55f), px(0.8f), py(0.72f), px(0.5f), py(0.95f)),
            PathCmd.Z
        )
    }

    private fun arrow(x: Float, y: Float, w: Float, h: Float, dir: String, head: Float, shaft: Float): List<PathCmd> {
        // build pointing right in a unit box, then rotate into place
        val pts = listOf(
            0f to 0.5f - shaft / 2, 1f - head to 0.5f - shaft / 2, 1f - head to 0f,
            1f to 0.5f, 1f - head to 1f, 1f - head to 0.5f + shaft / 2, 0f to 0.5f + shaft / 2
        )
        val mapped = pts.map { (u, v) ->
            when (dir) {
                "left" -> (1 - u) to v
                "up" -> v to (1 - u)
                "down" -> v to u
                else -> u to v
            }
        }
        val out = ArrayList<PathCmd>()
        mapped.forEachIndexed { i, (u, v) ->
            val px = x + u * w; val py = y + v * h
            out.add(if (i == 0) PathCmd.M(px, py) else PathCmd.L(px, py))
        }
        out.add(PathCmd.Z)
        return out
    }

    private fun bubble(x: Float, y: Float, w: Float, h: Float, tail: String, r0: Float): List<PathCmd> {
        // body occupies top 80% (or bottom 80% if tail on top); tail is a wedge
        val top = tail.startsWith("top")
        val by = if (top) y + h * 0.2f else y
        val bh = h * 0.8f
        val r = r0.coerceAtMost(min(w, bh) / 2)
        val k = 0.5522848f * r
        val tx = when {
            tail.endsWith("left") -> x + w * 0.22f
            tail.endsWith("right") -> x + w * 0.78f
            else -> x + w * 0.5f
        }
        val tw = w * 0.12f
        val out = ArrayList<PathCmd>()
        val x1 = x + w; val y1 = by + bh
        out.add(PathCmd.M(x + r, by))
        if (top) { out.add(PathCmd.L(tx - tw / 2, by)); out.add(PathCmd.L(tx - tw * 0.6f, y)); out.add(PathCmd.L(tx + tw / 2, by)) }
        out.add(PathCmd.L(x1 - r, by))
        out.add(PathCmd.C(x1 - r + k, by, x1, by + r - k, x1, by + r))
        out.add(PathCmd.L(x1, y1 - r))
        out.add(PathCmd.C(x1, y1 - r + k, x1 - r + k, y1, x1 - r, y1))
        if (!top) { out.add(PathCmd.L(tx + tw / 2, y1)); out.add(PathCmd.L(tx - tw * 0.6f, y + h)); out.add(PathCmd.L(tx - tw / 2, y1)) }
        out.add(PathCmd.L(x + r, y1))
        out.add(PathCmd.C(x + r - k, y1, x, y1 - r + k, x, y1 - r))
        out.add(PathCmd.L(x, by + r))
        out.add(PathCmd.C(x, by + r - k, x + r - k, by, x + r, by))
        out.add(PathCmd.Z)
        return out
    }

    private fun cloud(x: Float, y: Float, w: Float, h: Float): List<PathCmd> {
        fun px(u: Float) = x + u * w
        fun py(v: Float) = y + v * h
        return listOf(
            PathCmd.M(px(0.2f), py(0.95f)),
            PathCmd.C(px(0.05f), py(0.95f), px(0.0f), py(0.75f), px(0.08f), py(0.62f)),
            PathCmd.C(px(0.0f), py(0.45f), px(0.15f), py(0.3f), px(0.3f), py(0.36f)),
            PathCmd.C(px(0.32f), py(0.12f), px(0.55f), py(0.0f), px(0.68f), py(0.18f)),
            PathCmd.C(px(0.82f), py(0.1f), px(0.98f), py(0.25f), px(0.92f), py(0.45f)),
            PathCmd.C(px(1.02f), py(0.55f), px(1.0f), py(0.95f), px(0.82f), py(0.95f)),
            PathCmd.Z
        )
    }

    private fun blob(cx: Float, cy: Float, rx: Float, ry: Float, wobble: Float, n: Int, seed: Long): List<PathCmd> {
        val rng = Rng(seed * 31 + 7)
        val radii = FloatArray(n) { 1f - wobble + rng.nextFloat() * wobble * 2f }.map { it / (1f + wobble) }
        val pts = (0 until n).map { i ->
            val a = -PI / 2 + i * 2 * PI / n
            floatArrayOf(cx + (cos(a) * rx * radii[i]).toFloat(), cy + (sin(a) * ry * radii[i]).toFloat())
        }
        return smoothClosed(pts)
    }

    // Catmull-Rom through closed points -> cubics
    fun smoothClosed(pts: List<FloatArray>): List<PathCmd> {
        val n = pts.size
        val out = ArrayList<PathCmd>()
        out.add(PathCmd.M(pts[0][0], pts[0][1]))
        for (i in 0 until n) {
            val p0 = pts[(i - 1 + n) % n]; val p1 = pts[i]; val p2 = pts[(i + 1) % n]; val p3 = pts[(i + 2) % n]
            out.add(PathCmd.C(
                p1[0] + (p2[0] - p0[0]) / 6f, p1[1] + (p2[1] - p0[1]) / 6f,
                p2[0] - (p3[0] - p1[0]) / 6f, p2[1] - (p3[1] - p1[1]) / 6f,
                p2[0], p2[1]
            ))
        }
        out.add(PathCmd.Z)
        return out
    }

    private fun wave(x: Float, y: Float, w: Float, h: Float, amp: Float, freq: Float, phase: Float): List<PathCmd> {
        // filled band: wavy top edge, flat bottom - typical section divider
        val steps = (freq * 16).toInt().coerceIn(16, 640)
        val a = amp * h
        val base = y + a
        val out = ArrayList<PathCmd>()
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val px = x + t * w
            val py = base - (sin((t * freq * 2 * PI) + Math.toRadians(phase.toDouble())) * a).toFloat()
            out.add(if (i == 0) PathCmd.M(px, py) else PathCmd.L(px, py))
        }
        out.add(PathCmd.L(x + w, y + h)); out.add(PathCmd.L(x, y + h)); out.add(PathCmd.Z)
        return out
    }

    private fun check(x: Float, y: Float, w: Float, h: Float): List<PathCmd> {
        fun px(u: Float) = x + u * w
        fun py(v: Float) = y + v * h
        return listOf(
            PathCmd.M(px(0.0f), py(0.55f)), PathCmd.L(px(0.14f), py(0.41f)), PathCmd.L(px(0.38f), py(0.65f)),
            PathCmd.L(px(0.86f), py(0.12f)), PathCmd.L(px(1.0f), py(0.26f)), PathCmd.L(px(0.38f), py(0.92f)), PathCmd.Z
        )
    }

    private fun cross(x: Float, y: Float, w: Float, h: Float, t: Float): List<PathCmd> {
        val d = t / 2 / 1.4142f
        fun px(u: Float) = x + u * w
        fun py(v: Float) = y + v * h
        return listOf(
            PathCmd.M(px(d), py(0f)), PathCmd.L(px(0.5f), py(0.5f - d)), PathCmd.L(px(1 - d), py(0f)),
            PathCmd.L(px(1f), py(d)), PathCmd.L(px(0.5f + d), py(0.5f)), PathCmd.L(px(1f), py(1 - d)),
            PathCmd.L(px(1 - d), py(1f)), PathCmd.L(px(0.5f), py(0.5f + d)), PathCmd.L(px(d), py(1f)),
            PathCmd.L(px(0f), py(1 - d)), PathCmd.L(px(0.5f - d), py(0.5f)), PathCmd.L(px(0f), py(d)), PathCmd.Z
        )
    }

    private fun plus(x: Float, y: Float, w: Float, h: Float, t: Float): List<PathCmd> {
        val a = 0.5f - t / 2; val b = 0.5f + t / 2
        fun px(u: Float) = x + u * w
        fun py(v: Float) = y + v * h
        return listOf(
            PathCmd.M(px(a), py(0f)), PathCmd.L(px(b), py(0f)), PathCmd.L(px(b), py(a)), PathCmd.L(px(1f), py(a)),
            PathCmd.L(px(1f), py(b)), PathCmd.L(px(b), py(b)), PathCmd.L(px(b), py(1f)), PathCmd.L(px(a), py(1f)),
            PathCmd.L(px(a), py(b)), PathCmd.L(px(0f), py(b)), PathCmd.L(px(0f), py(a)), PathCmd.L(px(a), py(a)), PathCmd.Z
        )
    }
}
