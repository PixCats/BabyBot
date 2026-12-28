package baby.bot.draw.render

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import androidx.annotation.RequiresApi
import baby.bot.draw.core.Colors
import baby.bot.draw.core.ParticlesNode
import baby.bot.draw.particles.ParticleSim
import baby.bot.draw.particles.SystemSpec
import baby.bot.draw.path.PathCmd
import baby.bot.draw.path.PathData
import baby.bot.draw.path.Shapes
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Draws a simulated particle frame (2D). White sprites are made once
// and tinted per colour; particles are split into 3 depth bands and
// the near band is blurred (depth of field), so a still picture of
// snow/rain has real depth. Snow piles (stick) are drawn as soft caps
// on the colliders' top edges.
// ============================================================

@RequiresApi(33)
class ParticleDraw(private val s: Float, private val images: Map<String, Bitmap>, private val nodeSprite: (String) -> RenderNode?) {

    private val sprites = HashMap<String, Bitmap>()
    private val tints = HashMap<Int, PorterDuffColorFilter>()
    private val shapePaths = HashMap<String, Path>()

    fun draw(c: Canvas, n: ParticlesNode, w: Float, h: Float) {
        val fr = n.frame ?: return
        val p = fr.p
        // three depth bands -> three layers, the near one blurred
        val bands = arrayOf(RenderNode("pfar"), RenderNode("pmid"), RenderNode("pnear"))
        val canvases = bands.map { b -> b.setPosition(0, 0, max(1, w.toInt() + 1), max(1, h.toInt() + 1)); b.beginRecording() }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        val m = Matrix()
        for (i in 0 until p.count) {
            if (p.state[i] == 2.toByte()) continue
            val sys = fr.systems[p.group[i]]
            val a = ParticleSim.drawAlpha(sys, p, i)
            if (a < 0.01f) continue
            val band = if (!sys.depth) 1 else if (p.depth[i] < 0.34f) 0 else if (p.depth[i] < 0.72f) 1 else 2
            val cv = canvases[band]
            val x = p.x[i] * s; val y = p.y[i] * s
            if (x < -60 || y < -60 || x > w + 60 || y > h + 60) continue
            val size = max(0.4f, ParticleSim.drawSize(sys, p, i) * s)
            val col = ParticleSim.drawColor(sys, p, i)
            val ap = sys.appearance
            val vx = p.vx[i] * s; val vy = p.vy[i] * s
            val ex = sys.exposure * ap.stretch.coerceAtLeast(0.01f)
            when (ap.type) {
                "streak" -> {
                    line.color = Colors.withAlpha(col, a); line.strokeWidth = size * 0.55f
                    val lx = vx * ex; val ly = vy * ex
                    val len = sqrt(lx * lx + ly * ly)
                    if (len < size) cv.drawPoint(x, y, line.apply { strokeWidth = size * 0.7f })
                    else cv.drawLine(x, y, x - lx, y - ly, line)
                }
                "spark" -> {
                    line.color = Colors.withAlpha(col, a * 0.9f); line.strokeWidth = size * 0.5f
                    line.blendMode = BlendMode.PLUS
                    cv.drawLine(x, y, x - vx * ex, y - vy * ex, line)
                    line.blendMode = null
                    sprite(cv, paint, m, "dot", x, y, size * 2.2f, 0f, col, a)
                    if (ap.glow > 0f) { paint.blendMode = BlendMode.PLUS; sprite(cv, paint, m, "dot", x, y, size * 6f, 0f, col, a * 0.35f * ap.glow); paint.blendMode = null }
                }
                "flake" -> {
                    // small flakes read as soft dots; big ones show the arms
                    if (size < 3.5f * s.coerceAtLeast(0.5f)) sprite(cv, paint, m, "dot", x, y, size * 1.6f, 0f, col, a)
                    else sprite(cv, paint, m, "flake", x, y, size * 2.4f, p.rot[i], col, a)
                    if (ex > 0f) {
                        val lx = vx * ex; val ly = vy * ex
                        if (lx * lx + ly * ly > size * size * 0.5f) { line.color = Colors.withAlpha(col, a * 0.5f); line.strokeWidth = size * 0.8f; cv.drawLine(x, y, x - lx, y - ly, line) }
                    }
                }
                "drop" -> sprite(cv, paint, m, "drop", x, y, size * 2.2f, Math.toDegrees(atan2(vx.toDouble(), -vy.toDouble())).toFloat(), col, a)
                "ring" -> sprite(cv, paint, m, "ring", x, y, size * 2f, 0f, col, a)
                "shape" -> {
                    val path = shapePath(ap.shape ?: "star")
                    paint.color = Colors.withAlpha(col, a); paint.colorFilter = null; paint.shader = null
                    cv.save(); cv.translate(x, y); cv.rotate(p.rot[i]); cv.scale(size, size); cv.translate(-0.5f, -0.5f); cv.drawPath(path, paint); cv.restore()
                }
                "path" -> {
                    val path = customPath(ap.path ?: "")
                    paint.color = Colors.withAlpha(col, a); paint.colorFilter = null
                    cv.save(); cv.translate(x, y); cv.rotate(p.rot[i]); cv.scale(size, size); cv.translate(-0.5f, -0.5f); cv.drawPath(path, paint); cv.restore()
                }
                "node" -> {
                    val rn = ap.node?.let { nodeSprite(it) }
                    if (rn != null) {
                        cv.save(); cv.translate(x, y); cv.rotate(p.rot[i])
                        val k = size / max(1f, max(rn.width, rn.height).toFloat())
                        cv.scale(k, k); cv.translate(-rn.width / 2f, -rn.height / 2f)
                        cv.drawRenderNode(rn); cv.restore()
                    }
                }
                "image" -> {
                    val bmp = ap.image?.let { images[it] }
                    if (bmp != null) {
                        paint.alpha = (a * 255).toInt(); paint.colorFilter = null
                        cv.save(); cv.translate(x, y); cv.rotate(p.rot[i])
                        val k = size / max(1, max(bmp.width, bmp.height))
                        m.reset(); m.setScale(k, k); m.postTranslate(-bmp.width * k / 2, -bmp.height * k / 2)
                        cv.drawBitmap(bmp, m, paint); cv.restore(); paint.alpha = 255
                    }
                }
                else -> { // dot
                    sprite(cv, paint, m, if (ap.softness > 0.7f) "soft" else "dot", x, y, size * 2f, 0f, col, a)
                    if (ap.glow > 0f) { paint.blendMode = BlendMode.PLUS; sprite(cv, paint, m, "soft", x, y, size * 5f, 0f, col, a * 0.3f * ap.glow); paint.blendMode = null }
                }
            }
        }
        bands.forEachIndexed { i, b -> b.endRecording() }
        if (fr.systems.any { it.depth }) {
            bands[1].setRenderEffect(RenderEffect.createBlurEffect(0.6f * s.coerceAtLeast(0.5f), 0.6f * s.coerceAtLeast(0.5f), Shader.TileMode.DECAL))
            bands[2].setRenderEffect(RenderEffect.createBlurEffect(2.2f * s.coerceAtLeast(0.5f), 2.2f * s.coerceAtLeast(0.5f), Shader.TileMode.DECAL))
        }
        // caps under the near band (they sit in the scene plane)
        c.drawRenderNode(bands[0])
        drawCaps(c, n)
        c.drawRenderNode(bands[1])
        c.drawRenderNode(bands[2])
    }

    private fun drawCaps(c: Canvas, n: ParticlesNode) {
        val fr = n.frame ?: return
        if (fr.caps.isEmpty()) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Colors.withAlpha(0xFF6F7F99.toInt(), 0.35f) }
        for (cap in fr.caps) {
            val col = cap.collider
            val prof = cap.profile(maxThickness = maxOf(6f, col.w * 0.08f))
            if (prof.maxOrNull() ?: 0f < 0.4f) continue
            val path = Path()
            val nb = prof.size
            var first = true
            val top = ArrayList<FloatArray>()
            for (i in 0 until nb) {
                val x = col.x + col.w * i / (nb - 1f)
                val ty = col.topAt(x.coerceIn(col.x, col.x + col.w)) ?: continue
                top.add(floatArrayOf(x, ty, prof[i]))
            }
            if (top.size < 2) continue
            for (t in top) { val px = t[0] * s; val py = (t[1] - t[2]) * s; if (first) { path.moveTo(px, py); first = false } else path.lineTo(px, py) }
            for (t in top.asReversed()) path.lineTo(t[0] * s, (t[1] + 0.6f) * s)
            path.close()
            // soft blue shadow under the pile, then the white body with a cool gradient
            c.save(); c.translate(0f, 1.2f * s); c.drawPath(path, shadow); c.restore()
            val yTop = (top.minOf { it[1] - it[2] }) * s; val yBot = (top.maxOf { it[1] }) * s
            paint.shader = LinearGradient(0f, yTop, 0f, yBot + 1f, 0xFFFFFFFF.toInt(), 0xFFDCE6F2.toInt(), Shader.TileMode.CLAMP)
            c.drawPath(path, paint)
        }
    }

    private fun tint(col: Int): PorterDuffColorFilter {
        val k = col or 0xFF000000.toInt()
        return tints.getOrPut(k) { PorterDuffColorFilter(k, PorterDuff.Mode.SRC_IN) }
    }

    private fun sprite(c: Canvas, p: Paint, m: Matrix, kind: String, x: Float, y: Float, size: Float, rot: Float, col: Int, a: Float) {
        val bmp = spriteBitmap(kind)
        p.colorFilter = tint(col)
        p.alpha = (a.coerceIn(0f, 1f) * 255).toInt()
        val k = size / bmp.width
        m.reset()
        m.setTranslate(-bmp.width / 2f, -bmp.height / 2f)
        m.postScale(k, k)
        if (rot != 0f) m.postRotate(rot)
        m.postTranslate(x, y)
        c.drawBitmap(bmp, m, p)
        p.alpha = 255
    }

    private fun spriteBitmap(kind: String): Bitmap = sprites.getOrPut(kind) {
        val n = 64
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Colors.WHITE }
        val ctr = n / 2f
        when (kind) {
            "soft" -> { p.shader = RadialGradient(ctr, ctr, ctr, intArrayOf(0xFFFFFFFF.toInt(), 0x80FFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP); c.drawCircle(ctr, ctr, ctr, p) }
            "dot" -> { p.shader = RadialGradient(ctr, ctr, ctr, intArrayOf(0xFFFFFFFF.toInt(), 0xF0FFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP); c.drawCircle(ctr, ctr, ctr, p) }
            "ring" -> {
                p.style = Paint.Style.STROKE; p.strokeWidth = n * 0.07f; c.drawCircle(ctr, ctr, ctr * 0.82f, p)
                p.style = Paint.Style.FILL; p.alpha = 120; c.drawCircle(ctr - n * 0.16f, ctr - n * 0.16f, n * 0.07f, p)
            }
            "drop" -> {
                val path = Path()
                path.moveTo(ctr, n * 0.05f)
                path.cubicTo(ctr + n * 0.06f, n * 0.35f, ctr + n * 0.28f, n * 0.5f, ctr + n * 0.28f, n * 0.68f)
                path.cubicTo(ctr + n * 0.28f, n * 0.86f, ctr - n * 0.28f, n * 0.86f, ctr - n * 0.28f, n * 0.68f)
                path.cubicTo(ctr - n * 0.28f, n * 0.5f, ctr - n * 0.06f, n * 0.35f, ctr, n * 0.05f)
                c.drawPath(path, p)
            }
            "flake" -> {
                p.style = Paint.Style.STROKE; p.strokeCap = Paint.Cap.ROUND; p.strokeWidth = n * 0.06f
                for (k in 0 until 6) {
                    val a = k * PI.toFloat() / 3f
                    val ex = ctr + cos(a) * ctr * 0.9f; val ey = ctr + sin(a) * ctr * 0.9f
                    c.drawLine(ctr, ctr, ex, ey, p)
                    // side twigs
                    for (t in listOf(0.45f, 0.7f)) {
                        val bx = ctr + cos(a) * ctr * 0.9f * t; val by = ctr + sin(a) * ctr * 0.9f * t
                        for (sg in listOf(-1f, 1f)) {
                            val b2 = a + sg * 0.7f
                            c.drawLine(bx, by, bx + cos(b2) * ctr * 0.22f, by + sin(b2) * ctr * 0.22f, p)
                        }
                    }
                }
                p.style = Paint.Style.FILL; c.drawCircle(ctr, ctr, n * 0.07f, p)
            }
            else -> c.drawCircle(ctr, ctr, ctr, p)
        }
        b
    }

    private fun shapePath(name: String): Path = shapePaths.getOrPut("s:$name") {
        val p = Path()
        if (name == "rect" || name == "square" || name == "confetti") { p.addRect(0.1f, 0.3f, 0.9f, 0.7f, Path.Direction.CW); return@getOrPut p }
        if (name == "circle") { p.addCircle(0.5f, 0.5f, 0.5f, Path.Direction.CW); return@getOrPut p }
        val (cmds, _) = Shapes.build(if (name in Shapes.NAMES) name else "star", 0f, 0f, 1f, 1f, emptyMap(), emptyMap(), 7L)
        toPath(cmds, p)
    }

    private fun customPath(d: String): Path = shapePaths.getOrPut("p:$d") {
        val cmds = try { PathData.parse(d, 2000) } catch (_: Exception) { emptyList() }
        val b = PathData.bounds(cmds)
        val p = Path()
        if (b == null || cmds.isEmpty()) { p.addCircle(0.5f, 0.5f, 0.5f, Path.Direction.CW); return@getOrPut p }
        val k = 1f / max(b.w, b.h).coerceAtLeast(1e-4f)
        toPath(PathData.transform(cmds, k, 0f, 0f, k, -b.x * k, -b.y * k), p)
    }

    private fun toPath(cmds: List<PathCmd>, p: Path): Path {
        for (k in cmds) when (k) {
            is PathCmd.M -> p.moveTo(k.x, k.y)
            is PathCmd.L -> p.lineTo(k.x, k.y)
            is PathCmd.C -> p.cubicTo(k.x1, k.y1, k.x2, k.y2, k.x, k.y)
            is PathCmd.Q -> p.quadTo(k.x1, k.y1, k.x, k.y)
            PathCmd.Z -> p.close()
        }
        return p
    }
}
