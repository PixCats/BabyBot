package baby.bot.draw.core

import baby.bot.draw.path.PathCmd

// ============================================================
// Typed scene model. Built fresh from the canonical JSON on every
// render (SceneBuilder), then annotated in place by the layout
// engine (box / text results). The JSON stays the source of truth:
// edits operate on JSON, the model is disposable.
//
// Units: everything here is in CANVAS units (the design space the
// model wrote in). The renderer multiplies by the output scale.
// ============================================================

sealed class Len {
    data class Abs(val v: Float) : Len()
    data class Pct(val f: Float) : Len()   // 0..1 of parent size
    object Auto : Len()

    fun resolve(parent: Float): Float? = when (this) {
        is Abs -> v
        is Pct -> f * parent
        Auto -> null
    }
}

data class Edges(val t: Float, val r: Float, val b: Float, val l: Float) {
    companion object {
        val ZERO = Edges(0f, 0f, 0f, 0f)
        fun all(v: Float) = Edges(v, v, v, v)
    }
}

data class Box(var x: Float, var y: Float, var w: Float, var h: Float) {
    val right get() = x + w
    val bottom get() = y + h
    val cx get() = x + w / 2
    val cy get() = y + h / 2
    fun intersects(o: Box) = x < o.right && o.x < right && y < o.bottom && o.y < bottom
    fun intersectionArea(o: Box): Float {
        val iw = minOf(right, o.right) - maxOf(x, o.x)
        val ih = minOf(bottom, o.bottom) - maxOf(y, o.y)
        return if (iw > 0 && ih > 0) iw * ih else 0f
    }
    fun area() = maxOf(0f, w) * maxOf(0f, h)
    fun short(): String = "${x.toInt()},${y.toInt()} ${w.toInt()}x${h.toInt()}"
}

enum class Anchor(val fx: Float, val fy: Float) {
    TOP_LEFT(0f, 0f), TOP_CENTER(0.5f, 0f), TOP_RIGHT(1f, 0f),
    LEFT_CENTER(0f, 0.5f), CENTER(0.5f, 0.5f), RIGHT_CENTER(1f, 0.5f),
    BOTTOM_LEFT(0f, 1f), BOTTOM_CENTER(0.5f, 1f), BOTTOM_RIGHT(1f, 1f);

    companion object {
        fun parse(s: String): Anchor? {
            val k = s.trim().lowercase().replace('_', '-').replace(' ', '-')
            return when (k) {
                "center", "centre", "middle", "center-center", "middle-center" -> CENTER
                "top", "top-center", "top-centre", "top-middle", "center-top", "n" -> TOP_CENTER
                "bottom", "bottom-center", "bottom-centre", "bottom-middle", "center-bottom", "s" -> BOTTOM_CENTER
                "left", "left-center", "left-centre", "center-left", "middle-left", "w" -> LEFT_CENTER
                "right", "right-center", "right-centre", "center-right", "middle-right", "e" -> RIGHT_CENTER
                "top-left", "left-top", "nw" -> TOP_LEFT
                "top-right", "right-top", "ne" -> TOP_RIGHT
                "bottom-left", "left-bottom", "sw" -> BOTTOM_LEFT
                "bottom-right", "right-bottom", "se" -> BOTTOM_RIGHT
                else -> null
            }
        }
    }
}

data class Stop(val color: Int, val at: Float)

sealed class PaintSpec {
    data class Solid(val color: Int) : PaintSpec()
    data class Linear(val stops: List<Stop>, val angle: Float, val from: FloatArray?, val to: FloatArray?) : PaintSpec()
    data class Radial(val stops: List<Stop>, val cx: Float, val cy: Float, val radius: Float) : PaintSpec()
    data class Sweep(val stops: List<Stop>, val cx: Float, val cy: Float, val angle: Float) : PaintSpec()
    data class Mesh(val tl: Int, val tr: Int, val bl: Int, val br: Int, val points: List<MeshPoint>?) : PaintSpec()
    data class Material(val name: String, val colors: List<Int>, val nums: Map<String, Float>) : PaintSpec()
    data class ImageFill(val ref: String, val fit: String, val fx: Float, val fy: Float) : PaintSpec()

    // A representative colour (for contrast checks / SVG fallbacks)
    fun mainColor(): Int? = when (this) {
        is Solid -> color
        is Linear -> stops.firstOrNull()?.color
        is Radial -> stops.firstOrNull()?.color
        is Sweep -> stops.firstOrNull()?.color
        is Mesh -> tl
        is Material -> colors.firstOrNull()
        is ImageFill -> null
    }
}

data class MeshPoint(val x: Float, val y: Float, val color: Int)

data class StrokeSpec(
    val paint: PaintSpec,
    val width: Float,
    val dash: FloatArray?,
    val cap: String,     // butt round square
    val join: String,    // miter round bevel
    val align: String    // center inside outside
)

// Effects keep a param bag; each effect type validates its own
// keys in SceneBuilder and the renderer reads them with defaults.
data class EffectSpec(
    val type: String,
    val nums: Map<String, Float>,
    val colors: Map<String, Int>,
    val colorList: List<Int>,
    val flags: Map<String, String>
) {
    fun n(k: String, d: Float) = nums[k] ?: d
    fun c(k: String, d: Int) = colors[k] ?: d
    fun s(k: String, d: String) = flags[k] ?: d
}

data class Span(
    val text: String,
    val color: Int?,
    val weight: Int?,
    val italic: Boolean?,
    val sizeScale: Float?,
    val underline: Boolean,
    val strike: Boolean,
    val font: String?
)

// ---- layout results attached to nodes --------------------------

class TextResult(
    val size: Float,
    val lines: Int,
    val width: Float,
    val height: Float,
    val baseline: Float,
    val shrunk: Boolean,
    val overflow: Boolean,
    val truncated: Boolean,
    val wordBroken: Boolean
)

// ============================================================
// Nodes
// ============================================================

abstract class Node(val type: String) {
    var id: String = ""
    var path: String = ""          // JSON path for diagnostics, e.g. nodes[2].children[0]

    var x: Len? = null
    var y: Len? = null
    var w: Len? = null
    var h: Len? = null
    var place: Anchor? = null
    var margin: Edges? = null
    var dx = 0f
    var dy = 0f

    var rotate = 0f
    var scaleX = 1f
    var scaleY = 1f
    var originX = 0.5f
    var originY = 0.5f
    var matrix: FloatArray? = null  // SVG-style a b c d e f, applied before box transforms

    var opacity = 1f
    var blend: String? = null
    var fill: PaintSpec? = null
    var stroke: StrokeSpec? = null
    var effects: List<EffectSpec> = emptyList()
    var mask: Node? = null
    var visible = true

    // grow/basis in flow layouts
    var grow = 0f
    var basis: Len? = null

    // placement relative to a face found in an image node:
    // above-face below-face on-forehead face-center left-of-face right-of-face
    var faceAnchor: String? = null
    var anchorImage: String? = null      // image node id (null = first image with a face)
    var anchorFace = 0

    // 2D lighting: automatic lit side + shadow side from the scene light
    var shade = false

    // ---- filled by layout (parent coordinates, canvas units) ----
    val box = Box(0f, 0f, 0f, 0f)
    var laidOut = false
    var rootBounds: Box? = null    // axis-aligned bounds in canvas space (report)

    // Intrinsic geometry bounds for line/poly/path without viewBox.
    open fun geometryBounds(): Box? = null
}

class GroupNode : Node("group") {
    var children: MutableList<Node> = mutableListOf()
    var layout: String? = null      // row column stack grid (null = absolute)
    var gap = 0f
    var gapCross: Float? = null
    var padding = Edges.ZERO
    var align = "start"             // start center end stretch
    var justify = "start"
    var wrap = false
    var columns: List<Len>? = null
    var columnCount = 0
    var clip = false
    var radius: FloatArray? = null
}

class RectNode : Node("rect") {
    var radius: FloatArray? = null  // tl tr br bl
}

class EllipseNode : Node("ellipse")

class LineNode : Node("line") {
    var points: List<FloatArray> = emptyList()
    override fun geometryBounds(): Box? = boundsOf(points)
}

class PolyNode(val closed: Boolean) : Node(if (closed) "polygon" else "polyline") {
    var points: List<FloatArray> = emptyList()
    override fun geometryBounds(): Box? = boundsOf(points)
}

class PathNode : Node("path") {
    var cmds: List<PathCmd> = emptyList()
    var viewBox: FloatArray? = null
    var evenOdd = false
    override fun geometryBounds(): Box? =
        if (viewBox != null) null else baby.bot.draw.path.PathData.bounds(cmds)
}

class ShapeNode : Node("shape") {
    var shape = "star"
    var params: Map<String, Float> = emptyMap()
    var flags: Map<String, String> = emptyMap()
}

class TextNode : Node("text") {
    var text = ""
    var spans: List<Span>? = null
    var font = "sans"
    var weight = 400
    var italic = false
    var size: Float? = null
    var fit = false
    var minSize = 8f
    var maxSize = 400f
    var align = "left"
    var valign = "top"
    var lineHeight = 1.2f
    var letterSpacing = 0f
    var maxLines = 0
    var case: String? = null
    var wrap = true
    var onPath: List<PathCmd>? = null
    var pathOffset = 0.5f           // 0..1 along the path (with align)
    var at: FloatArray? = null      // SVG-style baseline anchor point
    var anchor = "start"            // start middle end (with 'at')

    var result: TextResult? = null

    // text on a path sits where the path is (path coords are parent space)
    override fun geometryBounds(): Box? = onPath?.let { baby.bot.draw.path.PathData.bounds(it) }

    fun displayText(): String {
        val t = spans?.joinToString("") { it.text } ?: text
        return when (case) {
            "upper" -> t.uppercase()
            "lower" -> t.lowercase()
            "title" -> t.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
            else -> t
        }
    }
}

class ImageNode : Node("image") {
    var src = ""
    var fit = "cover"
    var focusX = 0.5f
    var focusY = 0.5f
    var radius: FloatArray? = null
    var intrinsicW = 0f
    var intrinsicH = 0f
}

// A particle system (snow, rain, sparks...). Simulated after layout
// (colliders need final boxes); 'frame' holds the result to draw.
class ParticlesNode : Node("particles") {
    var spec: JV.Obj = JV.Obj()
    var frame: baby.bot.draw.particles.ParticleFrame? = null
}

// A 3D scene, rendered by the 3D engine to a bitmap at this node's
// output size and composited like an image.
class Scene3DNode : Node("scene3d") {
    var spec: JV.Obj = JV.Obj()
    var stats: String? = null
    var problems: List<String> = emptyList()
}

class ChartNode : Node("chart") {
    var spec: JV.Obj = JV.Obj()
    var expanded: GroupNode? = null
}

private fun boundsOf(points: List<FloatArray>): Box? {
    if (points.isEmpty()) return null
    var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE
    var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
    for (p in points) {
        x0 = minOf(x0, p[0]); y0 = minOf(y0, p[1]); x1 = maxOf(x1, p[0]); y1 = maxOf(y1, p[1])
    }
    return Box(x0, y0, x1 - x0, y1 - y0)
}

// optional scene light for 2D shading ("shade":true on shapes)
class Light2D(val dx: Float, val dy: Float, val color: Int, val strength: Float)

class Scene(
    val canvasW: Float,
    val canvasH: Float,
    val bg: PaintSpec?,
    val safe: Float,
    val seed: Long,
    val root: GroupNode,
    val post: List<EffectSpec>,
    val defaultFont: String,
    val light: Light2D? = null,
    val extend: Edges = Edges.ZERO
) {
    fun allNodes(): List<Node> {
        val out = mutableListOf<Node>()
        fun walk(n: Node) {
            out.add(n)
            n.mask?.let { walk(it) }
            when (n) {
                is GroupNode -> n.children.forEach { walk(it) }
                is ChartNode -> n.expanded?.let { walk(it) }
                else -> {}
            }
        }
        root.children.forEach { walk(it) }
        return out
    }

    fun find(id: String): Node? = allNodes().firstOrNull { it.id == id }
}
