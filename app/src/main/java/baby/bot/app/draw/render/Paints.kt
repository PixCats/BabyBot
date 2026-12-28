package baby.bot.draw.render

import androidx.annotation.RequiresApi
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.Log
import baby.bot.draw.core.Colors
import baby.bot.draw.core.PaintSpec
import baby.bot.draw.core.Stop
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

// PaintSpec -> android Paint for a box in LOCAL px coordinates.
// Gradients and materials are box-relative, so the same paint looks
// right on any node at any output scale.

@RequiresApi(33)
class Paints(private val unit: Float, private val images: Map<String, Bitmap>, private val seed: Long) {

    private val shaderCache = HashMap<String, RuntimeShader>()

    fun apply(p: Paint, spec: PaintSpec, x: Float, y: Float, w: Float, h: Float) {
        p.shader = null
        when (spec) {
            is PaintSpec.Solid -> p.color = spec.color
            is PaintSpec.Linear -> { p.color = Colors.BLACK; p.shader = linear(spec, x, y, w, h) }
            is PaintSpec.Radial -> {
                p.color = Colors.BLACK
                val r = max(0.5f, spec.radius * max(w, h))
                p.shader = RadialGradient(x + spec.cx * w, y + spec.cy * h, r, colors(spec.stops), positions(spec.stops), Shader.TileMode.CLAMP)
            }
            is PaintSpec.Sweep -> {
                p.color = Colors.BLACK
                val cx = x + spec.cx * w; val cy = y + spec.cy * h
                val sg = SweepGradient(cx, cy, colors(spec.stops), positions(spec.stops))
                // CSS conic starts at 12 o'clock, Android sweep at 3 o'clock
                sg.setLocalMatrix(Matrix().apply { setRotate(spec.angle - 90f, cx, cy) })
                p.shader = sg
            }
            is PaintSpec.Mesh -> { p.color = Colors.BLACK; p.shader = mesh(spec, x, y, w, h) }
            is PaintSpec.Material -> { p.color = Colors.BLACK; p.shader = material(spec, x, y, w, h) }
            is PaintSpec.ImageFill -> {
                val bmp = images[spec.ref]
                if (bmp == null) { p.color = 0xFFDDDDDD.toInt(); return }
                p.color = Colors.BLACK
                val sh = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                sh.setLocalMatrix(fitMatrix(bmp.width.toFloat(), bmp.height.toFloat(), x, y, w, h, spec.fit, spec.fx, spec.fy))
                p.shader = sh
            }
        }
    }

    private fun colors(st: List<Stop>) = st.map { it.color }.toIntArray()
    private fun positions(st: List<Stop>) = st.map { it.at }.toFloatArray()

    private fun linear(spec: PaintSpec.Linear, x: Float, y: Float, w: Float, h: Float): Shader {
        val (x0, y0, x1, y1) = if (spec.from != null && spec.to != null) {
            listOf(x + spec.from[0] * w, y + spec.from[1] * h, x + spec.to[0] * w, y + spec.to[1] * h)
        } else {
            // CSS angle: 0 = to top, 90 = to right, 180 = to bottom
            val a = Math.toRadians(spec.angle.toDouble())
            val dx = sin(a).toFloat(); val dy = -cos(a).toFloat()
            val len = abs(w * dx) + abs(h * dy)
            val cx = x + w / 2; val cy = y + h / 2
            listOf(cx - dx * len / 2, cy - dy * len / 2, cx + dx * len / 2, cy + dy * len / 2)
        }
        if (x0 == x1 && y0 == y1) return LinearGradient(x0, y0, x0 + 1, y0, colors(spec.stops), positions(spec.stops), Shader.TileMode.CLAMP)
        return LinearGradient(x0, y0, x1, y1, colors(spec.stops), positions(spec.stops), Shader.TileMode.CLAMP)
    }

    private fun shader(key: String, src: () -> String): RuntimeShader? {
        shaderCache[key]?.let { return it }
        return try {
            RuntimeShader(src()).also { shaderCache[key] = it }
        } catch (e: Exception) {
            Log.e("BabyDraw", "shader $key failed to compile: ${e.message}")
            null
        }
    }

    private fun RuntimeShader.f(name: String, vararg v: Float) {
        try {
            when (v.size) {
                1 -> setFloatUniform(name, v[0])
                2 -> setFloatUniform(name, v[0], v[1])
                3 -> setFloatUniform(name, v[0], v[1], v[2])
                else -> setFloatUniform(name, v[0], v[1], v[2], v[3])
            }
        } catch (_: Exception) { /* uniform optimised away - harmless */ }
    }

    private fun RuntimeShader.col(name: String, c: Int) =
        f(name, Colors.red(c) / 255f, Colors.green(c) / 255f, Colors.blue(c) / 255f, Colors.alpha(c) / 255f)

    // A fresh RuntimeShader per use - uniforms are per-instance state and
    // the same material may be painted on many nodes with different boxes.
    private fun fresh(key: String, src: () -> String): RuntimeShader? {
        val proto = shader(key, src) ?: return null
        return try { RuntimeShader(src()) } catch (_: Exception) { proto }
    }

    private fun material(spec: PaintSpec.Material, x: Float, y: Float, w: Float, h: Float): Shader? {
        val sh = fresh("mat:${spec.name}") { Shaders.material(spec.name) } ?: return null
        val defaults = Shaders.MATERIAL_DEFAULTS[spec.name] ?: listOf(Colors.BLACK, Colors.WHITE)
        val cols = if (spec.colors.isEmpty()) defaults else spec.colors
        val padded = (0 until 5).map { cols.getOrElse(it) { cols.last() } }
        padded.forEachIndexed { i, c -> sh.col("c$i", c) }
        sh.f("uCount", cols.size.coerceIn(1, 5).toFloat())
        sh.f("uOrigin", x, y)
        sh.f("uSize", max(1f, w), max(1f, h))
        sh.f("uUnit", unit)
        sh.f("uScale", (spec.nums["scale"] ?: 1f).coerceIn(0.05f, 50f))
        sh.f("uSeed", ((spec.nums["seed"] ?: 0f) + (seed % 1000)).toFloat())
        sh.f("uDetail", (spec.nums["detail"] ?: 5f).coerceIn(1f, 8f))
        sh.f("uAngle", Math.toRadians((spec.nums["angle"] ?: 0f).toDouble()).toFloat())
        sh.f("uAmount", (spec.nums["amount"] ?: spec.nums["density"] ?: spec.nums["width"] ?: DEFAULT_AMOUNT[spec.name] ?: 0.5f))
        return sh
    }

    private fun mesh(spec: PaintSpec.Mesh, x: Float, y: Float, w: Float, h: Float): Shader? {
        val sh = fresh("mesh") { Shaders.MESH } ?: return null
        sh.f("uOrigin", x, y)
        sh.f("uSize", max(1f, w), max(1f, h))
        sh.col("tl", spec.tl); sh.col("tr", spec.tr); sh.col("bl", spec.bl); sh.col("br", spec.br)
        val pts = spec.points
        sh.f("uMode", if (pts != null) 1f else 0f)
        for (i in 0 until 8) {
            val p = pts?.getOrNull(i)
            if (p != null) { sh.f("p$i", p.x, p.y, 1f); sh.col("k$i", p.color) }
            else { sh.f("p$i", 0f, 0f, 0f); sh.col("k$i", 0) }
        }
        return sh
    }

    companion object {
        private val DEFAULT_AMOUNT = mapOf("stripes" to 0.5f, "dots" to 0.5f, "grid" to 0.08f, "clouds" to 0.5f,
            "marble" to 0.3f, "stars" to 0.25f, "water" to 0.5f, "voronoi" to 0.3f, "paper" to 0.5f, "brushed-metal" to 0.5f,
            "fog" to 0.6f, "mist" to 0.6f, "haze" to 0.6f, "rain-glass" to 0.6f, "frost" to 0.5f)

        fun fitMatrix(bw: Float, bh: Float, x: Float, y: Float, w: Float, h: Float, fit: String, fx: Float, fy: Float): Matrix {
            val m = Matrix()
            val sx = w / bw; val sy = h / bh
            when (fit) {
                "fill", "stretch" -> { m.setScale(sx, sy); m.postTranslate(x, y) }
                "contain", "fit", "meet" -> {
                    val s = minOf(sx, sy)
                    m.setScale(s, s); m.postTranslate(x + (w - bw * s) * 0.5f, y + (h - bh * s) * 0.5f)
                }
                else -> { // cover
                    val s = maxOf(sx, sy)
                    m.setScale(s, s); m.postTranslate(x + (w - bw * s) * fx, y + (h - bh * s) * fy)
                }
            }
            return m
        }
    }
}
