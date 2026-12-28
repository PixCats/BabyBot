package baby.bot.draw.render

import androidx.annotation.RequiresApi
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderNode
import android.text.TextPaint
import baby.bot.draw.core.Box
import baby.bot.draw.core.ChartNode
import baby.bot.draw.core.Colors
import baby.bot.draw.core.EllipseNode
import baby.bot.draw.core.GroupNode
import baby.bot.draw.core.ImageNode
import baby.bot.draw.core.LineNode
import baby.bot.draw.core.Node
import baby.bot.draw.core.PaintSpec
import baby.bot.draw.core.ParticlesNode
import baby.bot.draw.core.PathNode
import baby.bot.draw.core.PolyNode
import baby.bot.draw.core.Scene3DNode
import baby.bot.draw.core.RectNode
import baby.bot.draw.core.Scene
import baby.bot.draw.core.ShapeNode
import baby.bot.draw.core.StrokeSpec
import baby.bot.draw.core.TextNode
import baby.bot.draw.path.PathCmd
import baby.bot.draw.path.PathData
import baby.bot.draw.path.Shapes
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

// ============================================================
// Recorder: laid-out Scene -> RenderNode tree in OUTPUT PIXELS.
//
// Everything is scaled by 's' while recording (not by a parent
// transform) because compositing layers - which effects, opacity and
// blend modes need - rasterise at their own size; a scaled parent
// would upscale a low-res layer and blur it.
//
// Each node = one RenderNode positioned with float translation, its
// bounds grown by the effects' outset so shadows/glows aren't
// clipped. Backdrop blur re-records the scene up to that node.
// ============================================================

@RequiresApi(33)
class Recorder(
    private val scene: Scene,
    private val s: Float,
    private val offX: Float,
    private val offY: Float,
    private val outW: Int,
    private val outH: Int,
    private val text: TextEngine,
    private val paints: Paints,
    private val effects: Effects,
    private val images: Map<String, android.graphics.Bitmap>
) {
    private var stopAt: Node? = null
    private var stopped = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; isDither = true }
    private val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; isDither = true }
    private val particleDraw by lazy { ParticleDraw(s, images) { id -> nodeSprite(id) } }
    private val spriteCache = HashMap<String, RenderNode?>()

    // a node of the scene recorded on its own, used as a particle sprite
    private fun nodeSprite(id: String): RenderNode? = spriteCache.getOrPut(id) {
        val n = scene.find(id) ?: return@getOrPut null
        val bw = ceil(max(1f, n.box.w * s)).toInt(); val bh = ceil(max(1f, n.box.h * s)).toInt()
        val rn = RenderNode("sprite-$id")
        rn.setPosition(0, 0, bw, bh)
        val c = rn.beginRecording(bw, bh)
        c.translate(-n.box.x * s, -n.box.y * s)
        val vis = n.visible
        val savedStop = stopped; val savedAt = stopAt
        n.visible = true; stopAt = null; stopped = false
        drawNode(c, n, Matrix())
        n.visible = vis; stopAt = savedAt; stopped = savedStop
        rn.endRecording()
        rn
    }

    fun recordRoot(): RenderNode = record(null)

    private fun record(stop: Node?): RenderNode {
        stopAt = stop
        stopped = false
        val root = RenderNode("babydraw-root")
        root.setPosition(0, 0, outW, outH)
        val c = root.beginRecording(outW, outH)
        val m = Matrix()
        // letterbox background fills the whole output
        scene.bg?.let { bg ->
            paints.apply(fill, bg, offX, offY, scene.canvasW * s, scene.canvasH * s)
            if (offX > 0f || offY > 0f) {
                // fill bars with the first colour of the background
                val bars = Paint().apply { color = bg.mainColor() ?: Colors.WHITE }
                c.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), bars)
            }
            c.drawRect(offX, offY, offX + scene.canvasW * s, offY + scene.canvasH * s, fill)
        }
        c.save()
        c.translate(offX, offY)
        m.preTranslate(offX, offY)
        c.clipRect(0f, 0f, scene.canvasW * s, scene.canvasH * s)
        for (n in scene.root.children) drawNode(c, n, m)
        c.restore()
        root.endRecording()
        if (stop == null && scene.post.isNotEmpty()) {
            effects.build(scene.post, outW.toFloat(), outH.toFloat(), post = true)?.let { root.setRenderEffect(it) }
        }
        return root
    }

    // ---- node -------------------------------------------------------

    private fun drawNode(parent: Canvas, n: Node, parentM: Matrix) {
        if (!n.visible || stopped) return
        if (n === stopAt) { stopped = true; return }
        val bx = n.box.x * s; val by = n.box.y * s
        val bw = max(0f, n.box.w * s); val bh = max(0f, n.box.h * s)
        val onPathPad = if (n is TextNode && n.onPath != null) (n.result?.size ?: 0f) * 1.3f * s else 0f
        val out = ceil(effects.outset(n.effects) * s + strokeOut(n) + overflow(n) + onPathPad + 2f)
        val wI = ceil(bw + out * 2).toInt().coerceIn(1, 16384)
        val hI = ceil(bh + out * 2).toInt().coerceIn(1, 16384)

        // whole-pixel layer position; the sub-pixel remainder goes inside the
        // recording so layered content (effects/opacity/blend) stays crisp
        val tx = kotlin.math.floor(bx - out)
        val ty = kotlin.math.floor(by - out)
        val fx0 = (bx - out) - tx
        val fy0 = (by - out) - ty
        val inX = out + fx0
        val inY = out + fy0
        val rn = RenderNode(n.id)
        rn.setPosition(0, 0, wI + 1, hI + 1)
        rn.setClipToBounds(false)
        rn.translationX = tx
        rn.translationY = ty
        rn.pivotX = n.originX * bw + inX
        rn.pivotY = n.originY * bh + inY
        if (n.rotate != 0f) rn.rotationZ = n.rotate
        if (n.scaleX != 1f) rn.scaleX = n.scaleX
        if (n.scaleY != 1f) rn.scaleY = n.scaleY
        if (n.opacity < 1f) rn.alpha = n.opacity
        val blend = blendOf(n.blend)
        val fx = effects.build(n.effects, (wI + 1).toFloat(), (hI + 1).toFloat(), post = false)
        if (fx != null) rn.setRenderEffect(fx)
        if (blend != null || n.mask != null) rn.setUseCompositingLayer(true, if (blend != null) Paint().apply { blendMode = blend } else null)

        // matrix from root px space to this node's content coords
        val m = Matrix(parentM)
        n.matrix?.let { mm -> m.preConcat(scaledMatrix(mm)) }
        m.preTranslate(rn.translationX, rn.translationY)
        m.preTranslate(rn.pivotX, rn.pivotY)
        m.preRotate(n.rotate)
        m.preScale(n.scaleX, n.scaleY)
        m.preTranslate(-rn.pivotX, -rn.pivotY)
        m.preTranslate(inX, inY)

        val c = rn.beginRecording(wI + 1, hI + 1)
        c.translate(inX, inY)
        effects.backdrop(n.effects)?.let { bd -> drawBackdrop(c, n, bw, bh, m, bd.n("blur", bd.n("radius", 20f))) }
        drawContent(c, n, bw, bh, m)
        n.mask?.let { mk ->
            val mrn = RenderNode("mask")
            mrn.setPosition(0, 0, ceil(bw).toInt().coerceAtLeast(1), ceil(bh).toInt().coerceAtLeast(1))
            mrn.setClipToBounds(false)
            val mc = mrn.beginRecording()
            val savedStop = stopped
            drawNode(mc, mk, Matrix(m))
            stopped = savedStop
            mrn.endRecording()
            mrn.setUseCompositingLayer(true, Paint().apply { blendMode = BlendMode.DST_IN })
            c.drawRenderNode(mrn)
        }
        rn.endRecording()

        if (n.matrix != null) {
            parent.save()
            parent.concat(scaledMatrix(n.matrix!!))
            parent.drawRenderNode(rn)
            parent.restore()
        } else parent.drawRenderNode(rn)
    }

    private fun scaledMatrix(mm: FloatArray): Matrix = Matrix().apply {
        setValues(floatArrayOf(mm[0], mm[2], mm[4] * s, mm[1], mm[3], mm[5] * s, 0f, 0f, 1f))
    }

    private fun strokeOut(n: Node): Float {
        val st = n.stroke ?: return 0f
        return when (st.align) { "outside" -> st.width * s; "inside" -> 0f; else -> st.width * s / 2 } + 1f
    }

    // children (or a chart) that paint outside a group's box
    private fun overflow(n: Node): Float {
        val kids = when (n) {
            is GroupNode -> if (n.clip) return 0f else n.children
            is ChartNode -> n.expanded?.children ?: return 0f
            else -> return 0f
        }
        var o = 0f
        for (k in kids) {
            val extra = effects.outset(k.effects) + (k.stroke?.width ?: 0f)
            o = max(o, max(max(-k.box.x, -k.box.y), max(k.box.right - n.box.w, k.box.bottom - n.box.h)) + extra)
            if (k.rotate != 0f || k.scaleX > 1f || k.scaleY > 1f) o = max(o, max(k.box.w, k.box.h) * max(1f, max(k.scaleX, k.scaleY)) * 0.5f + extra)
        }
        return max(0f, o) * s
    }

    private fun blendOf(b: String?): BlendMode? = when (b) {
        null, "normal" -> null
        "multiply" -> BlendMode.MULTIPLY; "screen" -> BlendMode.SCREEN; "overlay" -> BlendMode.OVERLAY
        "darken" -> BlendMode.DARKEN; "lighten" -> BlendMode.LIGHTEN; "color-dodge" -> BlendMode.COLOR_DODGE
        "color-burn" -> BlendMode.COLOR_BURN; "hard-light" -> BlendMode.HARD_LIGHT; "soft-light" -> BlendMode.SOFT_LIGHT
        "difference" -> BlendMode.DIFFERENCE; "exclusion" -> BlendMode.EXCLUSION; "hue" -> BlendMode.HUE
        "saturation" -> BlendMode.SATURATION; "color" -> BlendMode.COLOR; "luminosity" -> BlendMode.LUMINOSITY
        "plus", "add" -> BlendMode.PLUS
        else -> null
    }

    // ---- backdrop blur ------------------------------------------------

    private fun drawBackdrop(c: Canvas, n: Node, w: Float, h: Float, m: Matrix, radius: Float) {
        val savedStop = stopAt
        val savedStopped = stopped
        val snap = record(n)      // everything painted before this node
        stopAt = savedStop
        stopped = savedStopped
        val blurred = RenderNode("backdrop")
        blurred.setPosition(0, 0, outW, outH)
        val bc = blurred.beginRecording()
        bc.drawRenderNode(snap)
        blurred.endRecording()
        blurred.setRenderEffect(effects.blurEffect(radius))
        val inv = Matrix()
        if (!m.invert(inv)) return
        c.save()
        c.clipPath(outline(n, w, h))
        c.concat(inv)
        c.drawRenderNode(blurred)
        c.restore()
    }

    private fun outline(n: Node, w: Float, h: Float): Path = Path().apply {
        when (n) {
            is EllipseNode -> addOval(0f, 0f, w, h, Path.Direction.CW)
            is RectNode -> addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW)
            is GroupNode -> addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW)
            is ImageNode -> addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW)
            is ShapeNode -> addPath(shapePath(n, w, h))
            else -> addRect(0f, 0f, w, h, Path.Direction.CW)
        }
    }

    // ---- content ------------------------------------------------------

    private fun drawContent(c: Canvas, n: Node, w: Float, h: Float, m: Matrix) {
        when (n) {
            is GroupNode -> {
                if (n.fill != null || n.stroke != null) shape(c, Path().apply { addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW) }, n, w, h, true)
                c.save()
                if (n.clip) c.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW) })
                for (k in n.children) drawNode(c, k, m)
                c.restore()
            }
            is RectNode -> shape(c, Path().apply { addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW) }, n, w, h, true)
            is EllipseNode -> shape(c, Path().apply { addOval(0f, 0f, w, h, Path.Direction.CW) }, n, w, h, true)
            is ShapeNode -> shape(c, shapePath(n, w, h), n, w, h, true)
            is LineNode -> shape(c, geometry(n, n.points.mapIndexed { i, p -> if (i == 0) PathCmd.M(p[0], p[1]) else PathCmd.L(p[0], p[1]) }, w, h), n, w, h, false)
            is PolyNode -> {
                val cmds = n.points.mapIndexed { i, p -> if (i == 0) PathCmd.M(p[0], p[1]) else PathCmd.L(p[0], p[1]) as PathCmd }.toMutableList()
                if (n.closed && cmds.isNotEmpty()) cmds.add(PathCmd.Z)
                shape(c, geometry(n, cmds, w, h), n, w, h, true)
            }
            is PathNode -> {
                val p = if (n.viewBox != null) viewBoxPath(n, w, h) else geometry(n, n.cmds, w, h)
                if (n.evenOdd) p.fillType = Path.FillType.EVEN_ODD
                shape(c, p, n, w, h, true)
            }
            is TextNode -> drawText(c, n, w, h)
            is ImageNode -> drawImage(c, n, w, h)
            is ChartNode -> n.expanded?.let { ex -> for (k in ex.children) drawNode(c, k, m) }
            is ParticlesNode -> particleDraw.draw(c, n, w, h)
            is Scene3DNode -> {
                val bmp = images["scene3d:${n.id}"]
                if (bmp != null) c.drawBitmap(bmp, null, RectF(0f, 0f, w, h), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                else { val p = Paint().apply { color = 0xFF2B2F36.toInt() }; c.drawRect(0f, 0f, w, h, p) }
                n.fill?.let { f -> paints.apply(fill, f, 0f, 0f, w, h); c.drawRect(0f, 0f, w, h, fill) }
            }
            else -> {}
        }
    }

    private fun radii(r: FloatArray?): FloatArray {
        if (r == null) return FloatArray(8)
        // tl tr br bl -> android x/y pairs
        return floatArrayOf(r[0] * s, r[0] * s, r[1] * s, r[1] * s, r[2] * s, r[2] * s, r[3] * s, r[3] * s)
    }

    private fun shapePath(n: ShapeNode, w: Float, h: Float): Path {
        val params = n.params.toMutableMap()
        params["radius"]?.let { params["radius"] = it * s }
        val (cmds, evenOdd) = Shapes.build(n.shape, 0f, 0f, w, h, params, n.flags, scene.seed + n.id.hashCode())
        return toPath(cmds).apply { if (evenOdd) fillType = Path.FillType.EVEN_ODD }
    }

    fun toPath(cmds: List<PathCmd>): Path {
        val p = Path()
        for (k in cmds) when (k) {
            is PathCmd.M -> p.moveTo(k.x, k.y)
            is PathCmd.L -> p.lineTo(k.x, k.y)
            is PathCmd.C -> p.cubicTo(k.x1, k.y1, k.x2, k.y2, k.x, k.y)
            is PathCmd.Q -> p.quadTo(k.x1, k.y1, k.x, k.y)
            PathCmd.Z -> p.close()
        }
        return p
    }

    // geometry coords (canvas units, parent space) -> local px box
    private fun geometry(n: Node, cmds: List<PathCmd>, w: Float, h: Float): Path {
        val gb = n.geometryBounds() ?: Box(0f, 0f, 0f, 0f)
        val sx = if (gb.w > 0.0001f) w / gb.w else s
        val sy = if (gb.h > 0.0001f) h / gb.h else s
        return toPath(PathData.transform(cmds, sx, 0f, 0f, sy, -gb.x * sx, -gb.y * sy))
    }

    private fun viewBoxPath(n: PathNode, w: Float, h: Float): Path {
        val vb = n.viewBox!!
        val k = min(w / vb[2], h / vb[3])
        val ox = (w - vb[2] * k) / 2 - vb[0] * k
        val oy = (h - vb[3] * k) / 2 - vb[1] * k
        return toPath(PathData.transform(n.cmds, k, 0f, 0f, k, ox, oy))
    }

    private fun shape(c: Canvas, path: Path, n: Node, w: Float, h: Float, fillable: Boolean) {
        val f = n.fill
        if (fillable && f != null) {
            paints.apply(fill, f, 0f, 0f, w, h)
            c.drawPath(path, fill)
            if (n.shade) shadeOverlay(c, path, w, h)
        }
        n.stroke?.let { st -> stroke(c, path, st, w, h, fillable) }
    }

    // lit side towards the light, shadow side away (scene "light" + node "shade":true)
    private fun shadeOverlay(c: Canvas, path: Path, w: Float, h: Float) {
        val l = scene.light ?: return
        val half = (kotlin.math.abs(l.dx) * w + kotlin.math.abs(l.dy) * h) / 2
        val cx = w / 2; val cy = h / 2
        val k = l.strength.coerceIn(0f, 2f)
        val lit = Colors.withAlpha(l.color, 0.32f * k)
        val dark = Colors.withAlpha(0xFF0A0E1A.toInt(), 0.42f * k)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(cx + l.dx * half, cy + l.dy * half, cx - l.dx * half, cy - l.dy * half,
            intArrayOf(lit, 0x00000000, dark), floatArrayOf(0f, 0.45f, 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawPath(path, p)
    }

    private fun stroke(c: Canvas, path: Path, st: StrokeSpec, w: Float, h: Float, closedShape: Boolean) {
        if (st.width <= 0f) return
        paints.apply(strokeP, st.paint, 0f, 0f, w, h)
        strokeP.strokeCap = when (st.cap) { "butt" -> Paint.Cap.BUTT; "square" -> Paint.Cap.SQUARE; else -> Paint.Cap.ROUND }
        strokeP.strokeJoin = when (st.join) { "miter" -> Paint.Join.MITER; "bevel" -> Paint.Join.BEVEL; else -> Paint.Join.ROUND }
        strokeP.pathEffect = st.dash?.let { d -> DashPathEffect(d.map { it * s }.toFloatArray(), 0f) }
        val align = if (closedShape) st.align else "center"
        when (align) {
            "inside" -> {
                strokeP.strokeWidth = st.width * s * 2
                c.save(); c.clipPath(path); c.drawPath(path, strokeP); c.restore()
            }
            "outside" -> {
                strokeP.strokeWidth = st.width * s * 2
                c.save(); c.clipOutPath(path); c.drawPath(path, strokeP); c.restore()
            }
            else -> {
                strokeP.strokeWidth = st.width * s
                c.drawPath(path, strokeP)
            }
        }
        strokeP.pathEffect = null
    }

    // ---- text ---------------------------------------------------------

    private fun drawText(c: Canvas, t: TextNode, w: Float, h: Float) {
        val r = t.result ?: return
        val sizePx = r.size * s
        if (t.onPath != null) { drawTextOnPath(c, t, sizePx); return }
        val wrap = t.wrap
        val layoutW: Float? = if (wrap) w else null
        val fillPaint = text.paintFor(t, sizePx)
        val layout = text.layout(t, sizePx, layoutW)
        val lw = layout.width.toFloat()
        // non-wrapping text is laid out at its natural width; align it in the box
        val dx = if (!wrap) when (t.align) { "center" -> (w - lw) / 2; "right" -> w - lw; else -> 0f } else 0f
        val lh = layout.height.toFloat()
        val dy = when (t.valign) { "middle" -> (h - lh) / 2; "bottom" -> h - lh; else -> 0f }
        c.save()
        c.translate(dx, dy)
        t.stroke?.let { st ->
            if (st.width > 0f) {
                val sp: TextPaint = text.paintFor(t, sizePx)
                paints.apply(sp, st.paint, -dx, -dy, w, h)
                sp.style = Paint.Style.STROKE
                sp.strokeJoin = Paint.Join.ROUND
                // outside/inside: double width, the fill drawn on top hides the inner half
                sp.strokeWidth = st.width * s * (if (st.align == "center") 1f else 2f)
                text.layout(t, sizePx, layoutW, sp, forStroke = true).draw(c)
            }
        }
        val fillSpec = t.fill ?: PaintSpec.Solid(Colors.BLACK)
        paints.apply(fillPaint, fillSpec, -dx, -dy, w, h)
        text.layout(t, sizePx, layoutW, fillPaint).draw(c)
        c.restore()
    }

    private fun drawTextOnPath(c: Canvas, t: TextNode, sizePx: Float) {
        val gb = PathData.bounds(t.onPath!!) ?: return
        // map path coords into the node's local box (box may be resized/nudged by layout)
        val sx = if (gb.w > 0.0001f) t.box.w / gb.w * s else s
        val sy = if (gb.h > 0.0001f) t.box.h / gb.h * s else s
        val path = toPath(PathData.transform(t.onPath!!, sx, 0f, 0f, sy, -gb.x * sx, -gb.y * sy))
        val p = text.paintFor(t, sizePx)
        paints.apply(p, t.fill ?: PaintSpec.Solid(Colors.BLACK), 0f, 0f, gb.w * s, gb.h * s)
        val str = text.content(t, false).toString()
        val tw = p.measureText(str)
        val len = PathData.length(t.onPath!!) * maxOf(sx, sy)
        val h = when (t.align) { "center" -> (len - tw) * t.pathOffset; "right" -> len - tw; else -> 0f }
        t.stroke?.let { st ->
            val sp = text.paintFor(t, sizePx)
            paints.apply(sp, st.paint, 0f, 0f, gb.w * s, gb.h * s)
            sp.style = Paint.Style.STROKE; sp.strokeWidth = st.width * s * 2; sp.strokeJoin = Paint.Join.ROUND
            c.drawTextOnPath(str, path, h, 0f, sp)
        }
        c.drawTextOnPath(str, path, h, 0f, p)
    }

    // ---- image --------------------------------------------------------

    private fun drawImage(c: Canvas, n: ImageNode, w: Float, h: Float) {
        val bmp = images[n.src]
        val clip = Path().apply { addRoundRect(RectF(0f, 0f, w, h), radii(n.radius), Path.Direction.CW) }
        c.save()
        c.clipPath(clip)
        if (bmp == null) {
            // placeholder so layout stays visible
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE3E3E3.toInt() }
            c.drawRect(0f, 0f, w, h, p)
            p.color = 0xFFBDBDBD.toInt(); p.strokeWidth = max(1f, 2f * s); p.style = Paint.Style.STROKE
            c.drawLine(0f, 0f, w, h, p); c.drawLine(w, 0f, 0f, h, p)
        } else {
            val m = Paints.fitMatrix(bmp.width.toFloat(), bmp.height.toFloat(), 0f, 0f, w, h, n.fit, n.focusX, n.focusY)
            c.drawBitmap(bmp, m, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }
        n.fill?.let { f ->
            // a fill on an image acts as a tint overlay (use semi-transparent colours)
            paints.apply(fill, f, 0f, 0f, w, h); c.drawRect(0f, 0f, w, h, fill)
        }
        c.restore()
        n.stroke?.let { st -> stroke(c, clip, st, w, h, true) }
    }
}
