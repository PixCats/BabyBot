package baby.bot.draw.layout

import baby.bot.draw.core.Anchor
import baby.bot.draw.core.Box
import baby.bot.draw.core.ChartNode
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.Edges
import baby.bot.draw.core.EllipseNode
import baby.bot.draw.core.GroupNode
import baby.bot.draw.core.ImageNode
import baby.bot.draw.core.Len
import baby.bot.draw.core.LineNode
import baby.bot.draw.core.Node
import baby.bot.draw.core.PathNode
import baby.bot.draw.core.PolyNode
import baby.bot.draw.core.RectNode
import baby.bot.draw.core.Scene
import baby.bot.draw.core.ShapeNode
import baby.bot.draw.core.TextNode
import baby.bot.draw.core.TextResult
import baby.bot.draw.math.Affine

// ============================================================
// Layout: the reason AI drawings come out tidy.
//
// Two passes per container - measure (what size does each child
// want?) then arrange (where does it go?). Absolute containers place
// children by x/y or by 'place' anchors with margins; flow containers
// (row/column/stack/grid) are a deliberately small flexbox subset.
// Text is measured through the TextMeasurer interface so this file
// stays pure Kotlin; fit-text is a binary search on font size.
// ============================================================

data class TextMetrics(
    val width: Float,
    val height: Float,
    val lines: Int,
    val baseline: Float,       // first baseline from top
    val truncated: Boolean,
    val maxWordWidth: Float
)

interface TextMeasurer {
    // maxWidth null = no wrapping (single line per hard line break)
    fun measure(t: TextNode, size: Float, maxWidth: Float?): TextMetrics
}

// Faces found in an image (by src), as boxes normalised to the image (0..1),
// covering the whole head (hair to chin).
fun interface FaceProvider {
    fun faces(src: String): List<Box>
}

interface ChartExpander {
    fun expand(chart: ChartNode, w: Float, h: Float, diag: Diagnostics): GroupNode
}

class LayoutEngine(
    private val measurer: TextMeasurer,
    private val diag: Diagnostics,
    private val charts: ChartExpander? = null,
    private val faces: FaceProvider? = null
) {
    private var safe = 0f

    fun layout(scene: Scene) {
        safe = scene.safe
        val root = scene.root
        root.box.x = 0f; root.box.y = 0f; root.box.w = scene.canvasW; root.box.h = scene.canvasH
        root.laidOut = true
        layoutChildren(root, isRoot = true)
        computeRootBounds(root, Affine.I)
        if (scene.allNodes().any { it.faceAnchor != null }) {
            placeOnFaces(scene)
            computeRootBounds(root, Affine.I)
        }
    }

    // ---- face anchors -------------------------------------------------
    // Runs after the normal layout (image boxes are final). The anchored
    // node is measured again inside the free space next to the face, so
    // fit-text fills exactly the room that is there.
    private fun placeOnFaces(scene: Scene) {
        val all = scene.allNodes()
        val parents = HashMap<Node, Node>()
        fun index(g: Node) { if (g is GroupNode) g.children.forEach { parents[it] = g; index(it) } }
        index(scene.root)
        val cw = scene.canvasW; val ch = scene.canvasH; val safe = scene.safe
        for (n in all) {
            val fa = n.faceAnchor ?: continue
            val img = (n.anchorImage?.let { id -> all.firstOrNull { it.id == id } as? ImageNode }
                ?: all.filterIsInstance<ImageNode>().firstOrNull { faces?.faces(it.src)?.isNotEmpty() == true })
            val list = img?.let { faces?.faces(it.src) } ?: emptyList()
            if (img == null || list.isEmpty()) {
                diag.warn(n.path, "no_face", "place '$fa': no face found in ${if (img == null) "any image" else "image '${img.id}'"} - placed at the top centre instead.",
                    "use place:'top-center' or put the text where you want it with x/y")
                if (n.place == null) placeInRegion(n, Box(safe, safe, cw - 2 * safe, ch * 0.3f), 0.5f, 0f, parents[n])
                continue
            }
            val f = list.getOrElse(n.anchorFace) { list.first() }
            val ib = img.rootBounds ?: Box(img.box.x, img.box.y, img.box.w, img.box.h)
            val dr = fitRect(img.intrinsicW, img.intrinsicH, ib, img.fit, img.focusX, img.focusY)
            // face box in canvas space, clipped to the visible image
            val fx0 = (dr.x + f.x * dr.w).coerceIn(ib.x, ib.right); val fx1 = (dr.x + f.right * dr.w).coerceIn(ib.x, ib.right)
            val fy0 = (dr.y + f.y * dr.h).coerceIn(ib.y, ib.bottom); val fy1 = (dr.y + f.bottom * dr.h).coerceIn(ib.y, ib.bottom)
            val face = Box(fx0, fy0, fx1 - fx0, fy1 - fy0)
            val gap = face.h * 0.08f
            val minH = ch * 0.05f
            val wide = minOf(cw - 2 * safe, maxOf(face.w * 3.2f, cw * 0.6f))
            val x0 = (face.cx - wide / 2).coerceIn(safe, maxOf(safe, cw - safe - wide))
            when (fa) {
                "above-face" -> {
                    val top = safe; val bottom = face.y - gap
                    if (bottom - top >= minH) placeInRegion(n, Box(x0, top, wide, bottom - top), 0.5f, 1f, parents[n])
                    else {
                        // no room: the strip at the top of the photo, reported
                        val h = maxOf(minH * 1.6f, ch * 0.12f)
                        placeInRegion(n, Box(x0, maxOf(safe, ib.y + safe * 0.5f), wide, h), 0.5f, 0f, parents[n])
                        diag.warn(n.path, "no_room_above_face", "There is no space above the head in the photo - '${n.id}' was put at the top inside the photo and overlaps the hair.",
                            "add \"canvas\":{\"extend\":{\"top\":${(ch * 0.22f).toInt()}}} for a banner above the photo, or use place:'below-face'")
                    }
                }
                "below-face" -> {
                    val top = face.bottom + gap; val bottom = ch - safe
                    if (bottom - top >= minH) placeInRegion(n, Box(x0, top, wide, minOf(bottom - top, ch * 0.3f)), 0.5f, 0f, parents[n])
                    else {
                        placeInRegion(n, Box(x0, ch - safe - ch * 0.14f, wide, ch * 0.14f), 0.5f, 1f, parents[n])
                        diag.warn(n.path, "no_room_below_face", "No space under the chin - '${n.id}' sits at the bottom edge.", "use canvas.extend.bottom")
                    }
                }
                "on-forehead" -> placeInRegion(n, Box(face.x + face.w * 0.18f, face.y + face.h * 0.16f, face.w * 0.64f, face.h * 0.2f), 0.5f, 0.5f, parents[n])
                "face-center" -> placeInRegion(n, Box(face.x, face.y, face.w, face.h), 0.5f, 0.5f, parents[n])
                "left-of-face" -> {
                    val w = face.x - gap - safe
                    if (w > cw * 0.08f) placeInRegion(n, Box(safe, face.y, w, face.h), 1f, 0.5f, parents[n])
                    else diag.warn(n.path, "no_room_left_of_face", "No room left of the face for '${n.id}'.", "use above-face or below-face")
                }
                "right-of-face" -> {
                    val x = face.right + gap; val w = cw - safe - x
                    if (w > cw * 0.08f) placeInRegion(n, Box(x, face.y, w, face.h), 0f, 0.5f, parents[n])
                    else diag.warn(n.path, "no_room_right_of_face", "No room right of the face for '${n.id}'.", "use above-face or below-face")
                }
            }
        }
    }

    // region in CANVAS coords; ax/ay = where the node sits inside it (0 start, 0.5 centre, 1 end)
    private fun placeInRegion(n: Node, r: Box, ax: Float, ay: Float, parent: Node?) {
        val (w, h) = measureNode(n, Avail(r.w, r.h), n is TextNode && (n as TextNode).fit)
        val nw = minOf(w, r.w); val nh = minOf(h, r.h)
        val po = parent?.rootBounds
        val ox = if (parent == null || parent.id == "root") 0f else po?.x ?: 0f
        val oy = if (parent == null || parent.id == "root") 0f else po?.y ?: 0f
        n.box.w = nw; n.box.h = nh
        n.box.x = r.x + (r.w - nw) * ax - ox + n.dx
        n.box.y = r.y + (r.h - nh) * ay - oy + n.dy
        afterPlaced(n)
    }

    // where a fitted image is drawn inside its box (canvas coords)
    private fun fitRect(iw: Float, ih: Float, b: Box, fit: String, fx: Float, fy: Float): Box {
        if (iw <= 0f || ih <= 0f) return b
        val sx = b.w / iw; val sy = b.h / ih
        return when (fit) {
            "fill", "stretch" -> b
            "contain", "fit", "meet" -> { val s = minOf(sx, sy); Box(b.x + (b.w - iw * s) * 0.5f, b.y + (b.h - ih * s) * 0.5f, iw * s, ih * s) }
            else -> { val s = maxOf(sx, sy); Box(b.x + (b.w - iw * s) * fx, b.y + (b.h - ih * s) * fy, iw * s, ih * s) }
        }
    }

    // ---- sizing ---------------------------------------------------

    private class Avail(val w: Float, val h: Float)

    // Returns the size this node wants inside a parent offering 'av'.
    // fillDefault = whether unsized boxes should take the full space
    // (absolute parents) or stay natural (flow parents).
    private fun measureNode(n: Node, av: Avail, fillDefault: Boolean): Pair<Float, Float> {
        val gw = n.w?.resolve(av.w)
        val gh = n.h?.resolve(av.h)
        return when (n) {
            is TextNode -> measureText(n, gw, gh, av)
            is GroupNode -> {
                if (n.layout != null) {
                    if (gw != null && gh != null) gw to gh
                    else {
                        val (cw, ch) = measureFlowContent(n, gw ?: av.w, gh ?: av.h, gw == null, gh == null)
                        (gw ?: cw) to (gh ?: ch)
                    }
                } else if (fillDefault || (gw != null && gh != null)) (gw ?: av.w) to (gh ?: av.h)
                else {
                    // absolute group in a flow container: size to its children
                    val ext = absoluteExtent(n, gw ?: av.w, gh ?: av.h)
                    (gw ?: ext.first) to (gh ?: ext.second)
                }
            }
            is ImageNode -> {
                val ar = if (n.intrinsicW > 0 && n.intrinsicH > 0) n.intrinsicW / n.intrinsicH else null
                when {
                    gw != null && gh != null -> gw to gh
                    gw != null -> gw to (if (ar != null) gw / ar else if (fillDefault) av.h else gw)
                    gh != null -> (if (ar != null) gh * ar else if (fillDefault) av.w else gh) to gh
                    fillDefault -> av.w to av.h
                    ar != null -> {
                        val w = minOf(av.w, n.intrinsicW); w to w / ar
                    }
                    else -> av.w to av.h
                }
            }
            is LineNode, is PolyNode, is PathNode -> {
                val gb = n.geometryBounds()
                if (gb != null) {
                    // keep aspect if only one dimension given
                    val w0 = if (gb.w > 0) gb.w else 0f
                    val h0 = if (gb.h > 0) gb.h else 0f
                    when {
                        gw != null && gh != null -> gw to gh
                        gw != null -> gw to (if (w0 > 0) h0 * gw / w0 else h0)
                        gh != null -> (if (h0 > 0) w0 * gh / h0 else w0) to gh
                        else -> w0 to h0
                    }
                } else (gw ?: av.w) to (gh ?: av.h)   // path with viewBox
            }
            else -> {
                // rect, ellipse, shape, chart
                val w = gw ?: if (fillDefault || n.grow > 0 || n is ChartNode) av.w else (gh ?: av.w)
                val h = gh ?: if (fillDefault || n is ChartNode) av.h else (gw ?: av.h)
                w to h
            }
        }
    }

    private fun measureText(t: TextNode, gw: Float?, gh: Float?, av: Avail): Pair<Float, Float> {
        val boxW = gw ?: av.w
        if (t.onPath != null) {
            // text on a path: box is the path's bounds; the text must fit the path LENGTH
            val gb = baby.bot.draw.path.PathData.bounds(t.onPath!!)
            val len = baby.bot.draw.path.PathData.length(t.onPath!!) * 0.98f
            var size = t.size ?: t.maxSize.coerceAtMost(200f)
            var shrunk = false
            if (t.fit) {
                var lo = t.minSize; var hi = t.maxSize
                if (measurer.measure(t, hi, null).width <= len) size = hi
                else {
                    size = lo
                    repeat(16) {
                        val mid = (lo + hi) / 2
                        if (measurer.measure(t, mid, null).width <= len) { size = mid; lo = mid } else hi = mid
                    }
                    shrunk = true
                }
            }
            val m = measurer.measure(t, size, null)
            val overflow = m.width > len + 0.5f
            t.result = TextResult(size, 1, m.width, m.height, m.baseline, shrunk, overflow, false, false)
            return (gw ?: gb?.w ?: 0f) to (gh ?: gb?.h ?: 0f)
        }
        if (t.fit) {
            val maxLines = if (t.maxLines > 0) t.maxLines else if (gh == null) 1 else 0
            var lo = t.minSize; var hi = t.maxSize
            var best: TextMetrics? = null
            var bestSize = lo
            fun ok(m: TextMetrics): Boolean =
                m.width <= boxW * 1.002f + 0.5f &&
                    (gh == null || m.height <= gh * 1.002f + 0.5f) &&
                    (maxLines == 0 || m.lines <= maxLines) &&
                    m.maxWordWidth <= boxW * 1.002f + 0.5f &&
                    !m.truncated
            val maxM = measurer.measure(t, hi, if (t.wrap) boxW else null)
            if (ok(maxM)) { best = maxM; bestSize = hi }
            else {
                repeat(16) {
                    val mid = (lo + hi) / 2
                    val m = measurer.measure(t, mid, if (t.wrap) boxW else null)
                    if (ok(m)) { best = m; bestSize = mid; lo = mid } else hi = mid
                    if (hi - lo < 0.25f) return@repeat
                }
            }
            val overflow = best == null
            val m = best ?: measurer.measure(t, t.minSize, if (t.wrap) boxW else null)
            val size = if (overflow) t.minSize else bestSize
            t.result = TextResult(size, m.lines, m.width, m.height, m.baseline, size < t.maxSize - 0.5f, overflow, m.truncated, m.maxWordWidth > boxW + 0.5f)
            return (gw ?: m.width) to (gh ?: m.height)
        }
        val size = t.size ?: 48f
        val wrapW = if (!t.wrap) null else boxW
        val m = measurer.measure(t, size, wrapW)
        val overflowW = gw != null && m.width > gw + 0.5f
        val overflowH = gh != null && m.height > gh + 0.5f
        t.result = TextResult(size, m.lines, m.width, m.height, m.baseline, false, overflowW || overflowH, m.truncated, m.maxWordWidth > boxW + 0.5f)
        val w = gw ?: minOf(m.width, if (t.wrap) av.w else m.width)
        return w to (gh ?: m.height)
    }

    private fun absoluteExtent(g: GroupNode, w: Float, h: Float): Pair<Float, Float> {
        var mx = 0f; var my = 0f
        for (c in g.children) {
            if (!c.visible) continue
            val (cw, ch) = measureNode(c, Avail(w, h), false)
            val x = c.x?.resolve(w) ?: c.geometryBounds()?.x ?: 0f
            val y = c.y?.resolve(h) ?: c.geometryBounds()?.y ?: 0f
            mx = maxOf(mx, x + cw + c.dx); my = maxOf(my, y + ch + c.dy)
        }
        return mx to my
    }

    // ---- placement ------------------------------------------------

    private fun layoutChildren(g: GroupNode, isRoot: Boolean) {
        when (g.layout) {
            "row" -> flow(g, horizontal = true)
            "column" -> flow(g, horizontal = false)
            "grid" -> grid(g)
            "stack" -> stack(g)
            else -> absolute(g, isRoot)
        }
        for (c in g.children) afterPlaced(c)
    }

    private fun afterPlaced(n: Node) {
        n.laidOut = true
        when (n) {
            is GroupNode -> layoutChildren(n, false)
            is ChartNode -> {
                val ex = charts?.expand(n, n.box.w, n.box.h, diag)
                if (ex != null) {
                    ex.box.x = 0f; ex.box.y = 0f; ex.box.w = n.box.w; ex.box.h = n.box.h
                    ex.laidOut = true
                    n.expanded = ex
                    layoutChildren(ex, false)
                } else diag.warn(n.path, "chart_unavailable", "Charts are not available in this build.")
            }
            is TextNode -> {
                // re-measure at the final box width so wrapping matches what
                // gets drawn (flow layouts may have changed the width)
                if (!n.fit && n.onPath == null && n.result != null && n.wrap) {
                    val m = measurer.measure(n, n.result!!.size, n.box.w)
                    val r = n.result!!
                    n.result = TextResult(r.size, m.lines, m.width, m.height, m.baseline, r.shrunk,
                        r.overflow || m.height > n.box.h + 0.5f, m.truncated, m.maxWordWidth > n.box.w + 0.5f)
                }
            }
            else -> {}
        }
        n.mask?.let { m ->
            val (mw, mh) = measureNode(m, Avail(n.box.w, n.box.h), true)
            placeAbsolute(m, mw, mh, Box(0f, 0f, n.box.w, n.box.h), Edges.ZERO, 0f)
            afterPlaced(m)
        }
    }

    private fun contentBox(g: GroupNode) = Box(g.padding.l, g.padding.t,
        maxOf(0f, g.box.w - g.padding.l - g.padding.r), maxOf(0f, g.box.h - g.padding.t - g.padding.b))

    private fun absolute(g: GroupNode, isRoot: Boolean) {
        val content = contentBox(g)
        for (c in g.children) {
            val defMargin = if (isRoot && c.place != null) safe else 0f
            val m = c.margin ?: Edges.all(defMargin)
            val availW = if (c.place != null) maxOf(0f, content.w - m.l - m.r) else content.w
            val availH = if (c.place != null) maxOf(0f, content.h - m.t - m.b) else content.h
            // with 'place', sizes and percentages are relative to the space inside the margins
            val (w, h) = measureNode(c, Avail(availW, availH), true)
            placeAbsolute(c, w, h, content, m, defMargin)
        }
    }

    private fun placeAbsolute(c: Node, w: Float, h: Float, content: Box, m: Edges, defMargin: Float) {
        c.box.w = w; c.box.h = h
        val place = c.place
        if (c is TextNode && c.at != null && place == null) {
            val r = c.result
            val ax = when (c.anchor) { "middle" -> w / 2; "end" -> w; else -> 0f }
            c.box.x = c.at!![0] - ax
            c.box.y = c.at!![1] - (r?.baseline ?: h * 0.8f)
        } else if (place != null) {
            val x0 = content.x + m.l; val y0 = content.y + m.t
            val aw = content.w - m.l - m.r; val ah = content.h - m.t - m.b
            c.box.x = x0 + (aw - w) * place.fx
            c.box.y = y0 + (ah - h) * place.fy
        } else {
            val gb = c.geometryBounds()
            c.box.x = c.x?.resolve(content.w) ?: gb?.x ?: 0f
            c.box.y = c.y?.resolve(content.h) ?: gb?.y ?: 0f
        }
        c.box.x += c.dx
        c.box.y += c.dy
    }

    // Natural content size of a flow group (used for auto-sized groups).
    private fun measureFlowContent(g: GroupNode, w: Float, h: Float, autoW: Boolean, autoH: Boolean): Pair<Float, Float> {
        val pad = g.padding
        val cw = maxOf(0f, w - pad.l - pad.r); val ch = maxOf(0f, h - pad.t - pad.b)
        val vis = g.children
        return when (g.layout) {
            "row", "column" -> {
                val horiz = g.layout == "row"
                val sizes = vis.map { measureNode(it, Avail(cw, ch), false) }
                if (!g.wrap) {
                    val main = sizes.sumOf { (if (horiz) it.first else it.second).toDouble() }.toFloat() + g.gap * maxOf(0, vis.size - 1)
                    val cross = sizes.maxOfOrNull { if (horiz) it.second else it.first } ?: 0f
                    if (horiz) (main + pad.l + pad.r) to (cross + pad.t + pad.b) else (cross + pad.l + pad.r) to (main + pad.t + pad.b)
                } else {
                    val limit = if (horiz) cw else ch
                    var lineMain = 0f; var lineCross = 0f; var maxMain = 0f; var totalCross = 0f; var count = 0
                    for (s in sizes) {
                        val sm = if (horiz) s.first else s.second
                        val sc = if (horiz) s.second else s.first
                        if (count > 0 && lineMain + g.gap + sm > limit) {
                            maxMain = maxOf(maxMain, lineMain); totalCross += lineCross + (g.gapCross ?: g.gap)
                            lineMain = 0f; lineCross = 0f; count = 0
                        }
                        lineMain += (if (count > 0) g.gap else 0f) + sm; lineCross = maxOf(lineCross, sc); count++
                    }
                    maxMain = maxOf(maxMain, lineMain); totalCross += lineCross
                    if (horiz) (maxMain + pad.l + pad.r) to (totalCross + pad.t + pad.b) else (totalCross + pad.l + pad.r) to (maxMain + pad.t + pad.b)
                }
            }
            "grid" -> {
                val cols = g.columnCount.coerceAtLeast(1)
                val colW = (cw - g.gap * (cols - 1)) / cols
                var total = 0f
                vis.chunked(cols).forEachIndexed { ri, row ->
                    val rh = row.maxOfOrNull { measureNode(it, Avail(colW, ch), false).second } ?: 0f
                    total += rh + if (ri > 0) (g.gapCross ?: g.gap) else 0f
                }
                val natW = if (autoW) vis.take(cols).sumOf { measureNode(it, Avail(colW, ch), false).first.toDouble() }.toFloat() + g.gap * (cols - 1) else cw
                (natW + pad.l + pad.r) to (total + pad.t + pad.b)
            }
            else -> { // stack
                val sizes = vis.map { measureNode(it, Avail(cw, ch), false) }
                ((sizes.maxOfOrNull { it.first } ?: 0f) + pad.l + pad.r) to ((sizes.maxOfOrNull { it.second } ?: 0f) + pad.t + pad.b)
            }
        }
    }

    private fun flow(g: GroupNode, horizontal: Boolean) {
        val content = contentBox(g)
        val cMain = if (horizontal) content.w else content.h
        val cCross = if (horizontal) content.h else content.w
        val kids = g.children
        if (kids.isEmpty()) return
        warnIgnoredPositions(g)

        class Item(val n: Node, var main: Float, var cross: Float, val explicitMain: Boolean, val explicitCross: Boolean)
        val items = kids.map { n ->
            val basis = n.basis?.resolve(cMain)
            val (w, h) = measureNode(n, Avail(content.w, content.h), false)
            val explicitMain = (if (horizontal) n.w else n.h).let { it != null && it !is Len.Auto }
            val explicitCross = (if (horizontal) n.h else n.w).let { it != null && it !is Len.Auto }
            Item(n, basis ?: if (horizontal) w else h, if (horizontal) h else w, explicitMain || basis != null, explicitCross)
        }

        // split into lines
        val lines = ArrayList<MutableList<Item>>()
        var cur = ArrayList<Item>()
        var used = 0f
        for (it in items) {
            if (g.wrap && cur.isNotEmpty() && used + g.gap + it.main > cMain + 0.5f) {
                lines.add(cur); cur = ArrayList(); used = 0f
            }
            used += (if (cur.isNotEmpty()) g.gap else 0f) + it.main
            cur.add(it)
        }
        if (cur.isNotEmpty()) lines.add(cur)

        val crossGap = g.gapCross ?: g.gap
        val lineCross = lines.map { l -> l.maxOf { it.cross } }
        var crossPos = if (horizontal) content.y else content.x
        if (lines.size == 1 && !g.wrap) {
            // single line: the line is as tall as the container's cross space
        }
        lines.forEachIndexed { li, line ->
            val lineSize = if (lines.size == 1 && !g.wrap) cCross else lineCross[li]
            val sumMain = line.sumOf { it.main.toDouble() }.toFloat()
            val gaps = g.gap * (line.size - 1)
            var free = cMain - sumMain - gaps
            val growTotal = line.sumOf { it.n.grow.toDouble() }.toFloat()
            if (free > 0 && growTotal > 0) {
                for (it in line) if (it.n.grow > 0) it.main += free * it.n.grow / growTotal
                free = 0f
            } else if (free < -0.5f) {
                // shrink: non-explicit items give up space proportionally
                val shrinkable = line.filter { !it.explicitMain }
                val total = shrinkable.sumOf { it.main.toDouble() }.toFloat()
                if (total > 0) {
                    val need = -free
                    for (it in shrinkable) it.main = maxOf(0f, it.main - need * it.main / total)
                    free = cMain - line.sumOf { it.main.toDouble() }.toFloat() - gaps
                }
                if (free < -0.5f) diag.warn(g.path, "flow_overflow", "Children of '${g.id}' don't fit (${(-free).toInt()} units too long).",
                    "use wrap:true, smaller children, or fit:true on text")
            }
            var pos = (if (horizontal) content.x else content.y)
            var between = g.gap
            when (g.justify) {
                "center" -> pos += maxOf(0f, free) / 2
                "end" -> pos += maxOf(0f, free)
                "space-between" -> if (line.size > 1) between += maxOf(0f, free) / (line.size - 1)
                "space-around" -> { val s = maxOf(0f, free) / line.size; pos += s / 2; between += s }
                "space-evenly" -> { val s = maxOf(0f, free) / (line.size + 1); pos += s; between += s }
            }
            for (it in line) {
                // final cross size
                var cross = it.cross
                if (g.align == "stretch" && !it.explicitCross) cross = lineSize
                // text whose main size changed needs its cross re-measured
                if (it.n is TextNode && horizontal && !it.explicitCross) {
                    val r = measureNode(it.n, Avail(it.main, cCross), false)
                    if (g.align != "stretch") cross = r.second
                }
                val crossOff = when (g.align) {
                    "center" -> (lineSize - cross) / 2
                    "end" -> lineSize - cross
                    else -> 0f
                }
                val n = it.n
                if (horizontal) {
                    n.box.x = pos; n.box.y = crossPos + crossOff; n.box.w = it.main; n.box.h = cross
                } else {
                    n.box.x = crossPos + crossOff; n.box.y = pos; n.box.w = cross; n.box.h = it.main
                }
                n.box.x += n.dx; n.box.y += n.dy
                pos += it.main + between
            }
            crossPos += lineSize + crossGap
        }
    }

    private fun grid(g: GroupNode) {
        val content = contentBox(g)
        warnIgnoredPositions(g)
        val cols = g.columnCount.coerceAtLeast(1)
        val totalGap = g.gap * (cols - 1)
        // column widths: explicit Lens first, Auto/None share the rest
        val widths = FloatArray(cols)
        val spec = g.columns
        if (spec != null && spec.size == cols) {
            var fixed = 0f; var autoCount = 0
            spec.forEachIndexed { i, l -> val v = l.resolve(content.w - totalGap); if (v != null) { widths[i] = v; fixed += v } else autoCount++ }
            val rest = maxOf(0f, content.w - totalGap - fixed)
            spec.forEachIndexed { i, l -> if (l.resolve(1f) == null) widths[i] = if (autoCount > 0) rest / autoCount else 0f }
        } else {
            val cw = maxOf(0f, (content.w - totalGap) / cols)
            for (i in 0 until cols) widths[i] = cw
        }
        var y = content.y
        val rowGap = g.gapCross ?: g.gap
        g.children.chunked(cols).forEach { row ->
            val sizes = row.mapIndexed { i, n -> measureNode(n, Avail(widths[i], content.h), false) }
            val rh = sizes.maxOfOrNull { it.second } ?: 0f
            var x = content.x
            row.forEachIndexed { i, n ->
                val (w0, h0) = sizes[i]
                val explicitW = n.w != null && n.w !is Len.Auto
                val w = if (explicitW) w0 else widths[i]
                val h = if (g.align == "stretch" && (n.h == null || n.h is Len.Auto)) rh else h0
                val off = when (g.align) { "center" -> (widths[i] - w) / 2; "end" -> widths[i] - w; else -> 0f }
                val voff = when (g.justify) { "center" -> (rh - h) / 2; "end" -> rh - h; else -> 0f }
                n.box.x = x + off + n.dx; n.box.y = y + voff + n.dy; n.box.w = w; n.box.h = h
                x += widths[i] + g.gap
            }
            y += rh + rowGap
        }
    }

    private fun stack(g: GroupNode) {
        val content = contentBox(g)
        val def = when (g.align) { "start" -> Anchor.TOP_LEFT; "end" -> Anchor.BOTTOM_RIGHT; else -> Anchor.CENTER }
        for (c in g.children) {
            val m = c.margin ?: Edges.ZERO
            val (w0, h0) = measureNode(c, Avail(content.w - m.l - m.r, content.h - m.t - m.b), g.align == "stretch")
            val anchor = c.place ?: def
            c.box.w = w0; c.box.h = h0
            c.box.x = content.x + m.l + (content.w - m.l - m.r - w0) * anchor.fx + c.dx
            c.box.y = content.y + m.t + (content.h - m.t - m.b - h0) * anchor.fy + c.dy
        }
    }

    private fun warnIgnoredPositions(g: GroupNode) {
        val ignored = g.children.filter { it.x != null || it.y != null || it.place != null }
        if (ignored.isNotEmpty()) {
            diag.info(g.path, "flow_positions", "x/y/place ignored inside layout '${g.layout}' (${ignored.joinToString { it.id }}). Use dx/dy to nudge.")
        }
    }

    // ---- root-space bounds (report + hit tests) ----------------------

    fun localTransform(n: Node): Affine {
        var t = Affine.translate(n.box.x, n.box.y)
        if (n.rotate != 0f || n.scaleX != 1f || n.scaleY != 1f) {
            val px = n.box.w * n.originX; val py = n.box.h * n.originY
            t = t * Affine.translate(px, py) * Affine.rotate(n.rotate) * Affine.scale(n.scaleX, n.scaleY) * Affine.translate(-px, -py)
        }
        n.matrix?.let { m -> t = Affine.of(m) * t }
        return t
    }

    private fun computeRootBounds(n: Node, parent: Affine) {
        val t = if (n.id == "root") parent else parent * localTransform(n)
        n.rootBounds = t.mapBox(Box(0f, 0f, n.box.w, n.box.h))
        when (n) {
            is GroupNode -> n.children.forEach { computeRootBounds(it, t) }
            is ChartNode -> n.expanded?.let { ex -> ex.children.forEach { computeRootBounds(it, t) } }
            else -> {}
        }
        n.mask?.let { computeRootBounds(it, t) }
    }

    // Exposed for the shape renderers.
    companion object {
        fun isBoxShape(n: Node) = n is RectNode || n is EllipseNode || n is ShapeNode || n is ImageNode
    }
}
