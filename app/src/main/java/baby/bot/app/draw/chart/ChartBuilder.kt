package baby.bot.draw.chart

import baby.bot.draw.core.get
import baby.bot.draw.core.ChartNode
import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.EllipseNode
import baby.bot.draw.core.GroupNode
import baby.bot.draw.core.JV
import baby.bot.draw.core.Len
import baby.bot.draw.core.LineNode
import baby.bot.draw.core.Node
import baby.bot.draw.core.PaintSpec
import baby.bot.draw.core.PathNode
import baby.bot.draw.core.PolyNode
import baby.bot.draw.core.RectNode
import baby.bot.draw.core.StrokeSpec
import baby.bot.draw.core.TextNode
import baby.bot.draw.core.arr
import baby.bot.draw.core.bool
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.layout.ChartExpander
import baby.bot.draw.layout.TextMeasurer
import baby.bot.draw.math.NiceTicks
import baby.bot.draw.path.PathCmd
import baby.bot.draw.path.Shapes
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// "Our matplotlib": a chart node expands into ordinary scene nodes
// (rects, lines, paths, text) inside its box. So charts get effects,
// render through the same path and show up in the report like any
// other drawing. The polish is in the defaults: nice ticks, number
// formats, label thinning, a colour-blind-friendly palette, legends
// placed where they fit.
// ============================================================

class ChartBuilder(private val measurer: TextMeasurer, private val colorParser: (JV?, String) -> Int?) : ChartExpander {

    companion object {
        val KINDS = listOf("bar", "hbar", "stacked", "line", "area", "pie", "donut", "scatter", "bubble", "radar")
        private val PALETTE = listOf("#4E79A7", "#F28E2B", "#E15759", "#76B7B2", "#59A14F", "#EDC948", "#B07AA1", "#FF9DA7", "#9C755F", "#BAB0AC")
            .map { Colors.parse(it)!! }
    }

    private class Series(val name: String, val values: List<Double>, val points: List<DoubleArray>, val color: Int)

    private lateinit var out: GroupNode
    private var counter = 0
    private var baseId = "chart"
    private var font = "sans"
    private var textColor = 0xFF333333.toInt()
    private var gridColor = 0x22000000
    private var base = 16f

    override fun expand(chart: ChartNode, w: Float, h: Float, diag: Diagnostics): GroupNode {
        val s = chart.spec
        out = GroupNode().apply { id = chart.id + "__chart"; path = chart.path }
        counter = 0
        baseId = chart.id
        val p = chart.path
        val kindRaw = (s["kind"] ?: s["chart"] ?: s["chartType"]).str()?.lowercase()?.replace('_', '-') ?: "bar"
        val kind = when (kindRaw) {
            "column", "columns", "bars", "vbar" -> "bar"
            "horizontal-bar", "barh", "horizontal", "hbars", "row" -> "hbar"
            "stacked-bar", "stack", "stacked-column" -> "stacked"
            "lines", "spline", "trend", "timeseries" -> "line"
            "doughnut", "ring" -> "donut"
            "points", "dot", "dots" -> "scatter"
            "spider", "web" -> "radar"
            else -> kindRaw
        }
        if (kind !in KINDS) diag.warn("$p.kind", "unknown_chart", "Unknown chart kind '$kindRaw' - drew a bar chart.", KINDS.joinToString())
        val k = if (kind in KINDS) kind else "bar"

        val dark = s["theme"].str()?.lowercase() == "dark"
        textColor = colorParser(s["textColor"] ?: s["color"], "$p.textColor") ?: if (dark) 0xFFEEEEEE.toInt() else 0xFF333333.toInt()
        gridColor = colorParser(s["gridColor"], "$p.gridColor") ?: if (dark) 0x33FFFFFF else 0x22000000
        font = s["font"].str()?.lowercase() ?: "sans"
        base = (s["fontSize"].num()?.toFloat() ?: (min(w, h) / 26f)).coerceIn(8f, 64f)
        val palette = s["colors"].arr()?.list?.mapIndexedNotNull { i, c -> colorParser(c, "$p.colors[$i]") }?.takeIf { it.isNotEmpty() } ?: PALETTE

        val (labels, series) = readData(s, p, palette, k, diag)
        if (series.isEmpty()) {
            diag.warn("$p.data", "no_data", "Chart has no data.", "\"data\": {\"labels\":[...], \"series\":[{\"name\":\"A\",\"values\":[...]}]}")
            text(0f, 0f, w, h, "No data", base, "center", "middle", textColor, 400)
            return out
        }

        s["bg"]?.let { bg -> colorParser(bg, "$p.bg")?.let { rect(0f, 0f, w, h, it, base * 0.5f) } }

        val pad = base * 0.8f
        var top = pad; var bottom = h - pad; var left = pad; var right = w - pad

        s["title"].str()?.let { t ->
            text(left, top, right - left, base * 1.6f, t, base * 1.25f, "center", "middle", textColor, 700)
            top += base * 2.0f
        }
        val legendPos = (s["legend"].str()?.lowercase() ?: "auto").let {
            if (it == "auto") { if (series.size > 1 || k == "pie" || k == "donut") (if (w > h * 1.4f) "right" else "bottom") else "none" } else it
        }
        val legendItems = if (k == "pie" || k == "donut") labels.mapIndexed { i, l -> l to palette[i % palette.size] } else series.map { it.name to it.color }
        if (legendItems.isNotEmpty()) when (legendPos) {
            "top", "bottom" -> {
                val lh = base * 1.6f
                val y = if (legendPos == "top") top else bottom - lh
                legendRow(left, y, right - left, lh, legendItems)
                if (legendPos == "top") top += lh + base * 0.4f else bottom -= lh + base * 0.4f
            }
            "right", "left" -> {
                val lw = min((right - left) * 0.35f, legendItems.maxOf { measure(it.first, base * 0.85f) } + base * 2.2f)
                val x = if (legendPos == "right") right - lw else left
                legendColumn(x, top, lw, bottom - top, legendItems)
                if (legendPos == "right") right -= lw + base * 0.6f else left += lw + base * 0.6f
            }
        }

        val showValues = s["values"].bool() ?: s["showValues"].bool() ?: false
        val xo = s["x"].obj(); val yo = s["y"].obj()
        when (k) {
            "pie", "donut" -> pie(left, top, right - left, bottom - top, labels, series[0], palette, k == "donut", showValues, s)
            "radar" -> radar(left, top, right - left, bottom - top, labels, series, yo, showValues)
            "scatter", "bubble" -> scatter(left, top, right, bottom, series, xo, yo, k == "bubble")
            "hbar" -> hbar(left, top, right, bottom, labels, series, yo, xo, showValues, s)
            else -> cartesian(k, left, top, right, bottom, labels, series, xo, yo, showValues, s)
        }
        return out
    }

    // ---- data ------------------------------------------------------

    private fun readData(s: JV.Obj, p: String, palette: List<Int>, kind: String, diag: Diagnostics): Pair<List<String>, List<Series>> {
        val d = s["data"]
        var labels = emptyList<String>()
        val series = ArrayList<Series>()
        fun nums(v: JV?): List<Double> = v.arr()?.list?.map { it.num() ?: 0.0 } ?: emptyList()
        fun pts(v: JV?): List<DoubleArray> = v.arr()?.list?.mapNotNull { e ->
            val a = e.arr()?.list
            if (a != null && a.size >= 2) doubleArrayOf(a[0].num() ?: 0.0, a[1].num() ?: 0.0, a.getOrNull(2).num() ?: 1.0)
            else e.obj()?.let { o -> doubleArrayOf(o["x"].num() ?: 0.0, o["y"].num() ?: 0.0, (o["r"] ?: o["size"]).num() ?: 1.0) }
        } ?: emptyList()
        when (d) {
            is JV.Obj -> {
                labels = (d["labels"] ?: d["categories"] ?: d["x"]).arr()?.list?.map { it.str() ?: "" } ?: emptyList()
                val sl = d["series"].arr()?.list
                if (sl != null) sl.forEachIndexed { i, e ->
                    val o = e.obj() ?: return@forEachIndexed
                    val c = colorParser(o["color"], "$p.data.series[$i].color") ?: palette[i % palette.size]
                    series.add(Series(o["name"].str() ?: "Series ${i + 1}", nums(o["values"] ?: o["data"]), pts(o["points"]), c))
                } else (d["values"] ?: d["y"]).let { v ->
                    if (v != null) series.add(Series(s["name"].str() ?: "Values", nums(v), pts(d["points"]), palette[0]))
                    else d["points"]?.let { series.add(Series("Points", emptyList(), pts(it), palette[0])) }
                }
            }
            is JV.Arr -> {
                // [{label, value}] or [[label, value]]
                val ls = ArrayList<String>(); val vs = ArrayList<Double>()
                d.list.forEach { e ->
                    e.obj()?.let { o -> ls.add((o["label"] ?: o["name"] ?: o["x"]).str() ?: ""); vs.add((o["value"] ?: o["y"]).num() ?: 0.0) }
                    e.arr()?.list?.let { a -> ls.add(a.getOrNull(0).str() ?: ""); vs.add(a.getOrNull(1).num() ?: 0.0) }
                }
                labels = ls
                series.add(Series(s["name"].str() ?: "Values", vs, emptyList(), palette[0]))
            }
            else -> {}
        }
        if (kind != "scatter" && kind != "bubble") {
            val n = series.maxOfOrNull { it.values.size } ?: 0
            if (labels.size < n) labels = labels + (labels.size until n).map { "${it + 1}" }
            if (labels.size > 200) { diag.warn("$p.data", "too_many_points", "Chart limited to 200 categories."); labels = labels.take(200) }
        }
        return labels to series.take(12)
    }

    // ---- primitives -----------------------------------------------

    private fun nid(tag: String) = "${baseId}__${tag}${++counter}"

    private fun add(n: Node): Node { out.children.add(n); return n }

    private fun rect(x: Float, y: Float, w: Float, h: Float, c: Int, r: Float = 0f) = add(RectNode().apply {
        id = nid("r"); this.x = Len.Abs(x); this.y = Len.Abs(y); this.w = Len.Abs(max(0f, w)); this.h = Len.Abs(max(0f, h))
        fill = PaintSpec.Solid(c); if (r > 0) radius = floatArrayOf(r, r, r, r)
    })

    private fun line(x1: Float, y1: Float, x2: Float, y2: Float, c: Int, width: Float, dash: FloatArray? = null) = add(LineNode().apply {
        id = nid("l"); points = listOf(floatArrayOf(x1, y1), floatArrayOf(x2, y2))
        stroke = StrokeSpec(PaintSpec.Solid(c), width, dash, "butt", "miter", "center")
    })

    private fun text(x: Float, y: Float, w: Float, h: Float, s: String, size: Float, align: String, valign: String, c: Int, weight: Int) = add(TextNode().apply {
        id = nid("t"); this.x = Len.Abs(x); this.y = Len.Abs(y); this.w = Len.Abs(max(1f, w)); this.h = Len.Abs(max(1f, h))
        text = s; this.size = size; this.align = align; this.valign = valign; font = this@ChartBuilder.font
        this.weight = weight; fill = PaintSpec.Solid(c); maxLines = 1; wrap = false
        lineHeight = 1.15f
    })

    private fun dot(cx: Float, cy: Float, r: Float, c: Int) = add(EllipseNode().apply {
        id = nid("d"); x = Len.Abs(cx - r); y = Len.Abs(cy - r); w = Len.Abs(2 * r); h = Len.Abs(2 * r); fill = PaintSpec.Solid(c)
    })

    private fun pathNode(cmds: List<PathCmd>, fillC: Int?, strokeC: Int?, sw: Float) = add(PathNode().apply {
        id = nid("p"); this.cmds = cmds
        fillC?.let { fill = PaintSpec.Solid(it) }
        strokeC?.let { stroke = StrokeSpec(PaintSpec.Solid(it), sw, null, "round", "round", "center") }
    })

    private fun measure(s: String, size: Float): Float {
        val t = TextNode().apply { text = s; font = this@ChartBuilder.font; this.size = size; wrap = false }
        return measurer.measure(t, size, null).width
    }

    private fun short(s: String, max: Int = 18) = if (s.length > max) s.take(max - 1) + "…" else s

    private fun legendRow(x: Float, y: Float, w: Float, h: Float, items: List<Pair<String, Int>>) {
        val size = base * 0.85f
        val widths = items.map { measure(short(it.first, 24), size) + size * 2.2f }
        val total = widths.sum()
        var cx = x + max(0f, (w - total) / 2)
        items.forEachIndexed { i, (name, c) ->
            if (cx + widths[i] > x + w + 1) return
            rect(cx, y + h / 2 - size * 0.4f, size * 0.8f, size * 0.8f, c, size * 0.15f)
            text(cx + size * 1.1f, y, widths[i] - size * 1.1f, h, short(name, 24), size, "left", "middle", textColor, 400)
            cx += widths[i]
        }
    }

    private fun legendColumn(x: Float, y: Float, w: Float, h: Float, items: List<Pair<String, Int>>) {
        val size = base * 0.85f
        val rowH = size * 1.6f
        var cy = y + max(0f, (h - rowH * items.size) / 2)
        for ((name, c) in items) {
            if (cy + rowH > y + h + 1) return
            rect(x, cy + rowH / 2 - size * 0.4f, size * 0.8f, size * 0.8f, c, size * 0.15f)
            text(x + size * 1.2f, cy, w - size * 1.2f, rowH, short(name, 24), size, "left", "middle", textColor, 400)
            cy += rowH
        }
    }

    // ---- cartesian (bar / stacked / line / area) ---------------------

    private fun cartesian(kind: String, l0: Float, top: Float, r0: Float, b0: Float, labels: List<String>, series: List<Series>,
                          xo: JV.Obj?, yo: JV.Obj?, showValues: Boolean, s: JV.Obj) {
        val stacked = kind == "stacked"
        val n = labels.size
        var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
        if (stacked) {
            for (i in 0 until n) {
                var pos = 0.0; var neg = 0.0
                series.forEach { se -> val v = se.values.getOrElse(i) { 0.0 }; if (v >= 0) pos += v else neg += v }
                lo = min(lo, neg); hi = max(hi, pos)
            }
        } else series.forEach { se -> se.values.forEach { lo = min(lo, it); hi = max(hi, it) } }
        if (lo == Double.MAX_VALUE) { lo = 0.0; hi = 1.0 }
        if (kind != "line" || (yo?.get("zero").bool() ?: true)) { lo = min(lo, 0.0); hi = max(hi, 0.0) }
        yo?.get("min").num()?.let { lo = it }
        yo?.get("max").num()?.let { hi = it }
        val (tMin, tMax, step) = NiceTicks.compute(lo, hi, (yo?.get("ticks").num()?.toInt() ?: 5).coerceIn(2, 12))
        val fmt = yo?.get("format").str()
        val tickSize = base * 0.8f
        val ticks = generateSequence(tMin) { it + step }.takeWhile { it <= tMax + step * 1e-6 }.toList()
        val tickLabels = ticks.map { NiceTicks.format(it, step, fmt) }
        var left = l0 + tickLabels.maxOf { measure(it, tickSize) } + base * 0.6f
        yo?.get("label").str()?.let { lab ->
            val t = text(l0, top, base * 1.4f, b0 - top, lab, base * 0.85f, "center", "middle", textColor, 600) as TextNode
            t.rotate = -90f
            // rotated about its centre: widen to the plot height then swap
            t.x = Len.Abs(l0 - (b0 - top) / 2 + base * 0.7f); t.y = Len.Abs(top + (b0 - top) / 2 - base * 0.7f)
            t.w = Len.Abs(b0 - top); t.h = Len.Abs(base * 1.4f)
            left += base * 1.6f
        }
        var bottom = b0 - tickSize * 1.6f
        xo?.get("label").str()?.let { lab ->
            text(left, b0 - base * 1.3f, r0 - left, base * 1.3f, lab, base * 0.85f, "center", "middle", textColor, 600)
            bottom -= base * 1.5f
        }
        val right = r0
        val ph = bottom - top
        fun yOf(v: Double) = (bottom - (v - tMin) / (tMax - tMin) * ph).toFloat()

        // grid + y labels
        ticks.forEachIndexed { i, t ->
            val y = yOf(t)
            line(left, y, right, y, if (t == 0.0) Colors.withAlpha(textColor, 0.6f) else gridColor, max(1f, base * 0.06f))
            text(l0, y - tickSize * 0.7f, left - l0 - base * 0.4f, tickSize * 1.4f, tickLabels[i], tickSize, "right", "middle", textColor, 400)
        }

        val band = (right - left) / max(1, n)
        // x labels with thinning
        val maxLab = labels.maxOfOrNull { measure(short(it), tickSize) } ?: 0f
        val every = max(1, ceil((maxLab + base * 0.5f) / band).toInt())
        labels.forEachIndexed { i, lab ->
            if (i % every != 0) return@forEachIndexed
            val cx = left + band * (i + 0.5f)
            val w = band * every
            text(cx - w / 2, bottom + tickSize * 0.3f, w, tickSize * 1.3f, short(lab), tickSize, "center", "top", textColor, 400)
        }

        val zeroY = yOf(0.0.coerceIn(tMin, tMax))
        val radius = (s["radius"].num()?.toFloat() ?: base * 0.15f)
        when (kind) {
            "bar" -> {
                val groupW = band * 0.72f
                val bw = groupW / series.size
                series.forEachIndexed { si, se ->
                    se.values.forEachIndexed { i, v ->
                        if (i >= n) return@forEachIndexed
                        val x = left + band * i + (band - groupW) / 2 + bw * si
                        val y = yOf(v)
                        val y0 = min(y, zeroY); val y1 = max(y, zeroY)
                        rect(x + bw * 0.06f, y0, bw * 0.88f, y1 - y0, se.color, min(radius, bw * 0.3f))
                        if (showValues) valueLabel(x, if (v >= 0) y0 - tickSize * 1.4f else y1, bw, NiceTicks.format(v, step / 10, fmt), tickSize)
                    }
                }
            }
            "stacked" -> {
                val bw = band * 0.62f
                for (i in 0 until n) {
                    var pos = 0.0; var neg = 0.0
                    val x = left + band * i + (band - bw) / 2
                    series.forEach { se ->
                        val v = se.values.getOrElse(i) { 0.0 }
                        val a = if (v >= 0) pos else neg
                        val b = a + v
                        if (v >= 0) pos = b else neg = b
                        val ya = yOf(a); val yb = yOf(b)
                        rect(x, min(ya, yb), bw, kotlin.math.abs(yb - ya), se.color)
                    }
                    if (showValues) valueLabel(x, yOf(pos) - tickSize * 1.4f, bw, NiceTicks.format(pos, step / 10, fmt), tickSize)
                }
            }
            else -> { // line / area
                val smooth = s["smooth"].bool() ?: (s["kind"].str()?.lowercase() == "spline")
                val dots = s["dots"].bool() ?: (n <= 24)
                val lw = (s["lineWidth"].num()?.toFloat() ?: base * 0.2f)
                series.forEach { se ->
                    val pts = se.values.take(n).mapIndexed { i, v -> floatArrayOf(left + band * (i + 0.5f), yOf(v)) }
                    if (pts.isEmpty()) return@forEach
                    val linePath = if (smooth && pts.size > 2) smoothOpen(pts) else pts.mapIndexed { i, p -> if (i == 0) PathCmd.M(p[0], p[1]) else PathCmd.L(p[0], p[1]) }
                    if (kind == "area") {
                        val area = ArrayList<PathCmd>(linePath)
                        area.add(PathCmd.L(pts.last()[0], zeroY)); area.add(PathCmd.L(pts.first()[0], zeroY)); area.add(PathCmd.Z)
                        pathNode(area, Colors.withAlpha(se.color, 0.3f), null, 0f)
                    }
                    pathNode(linePath, null, se.color, lw)
                    if (dots) pts.forEach { p -> dot(p[0], p[1], lw * 1.6f, se.color) }
                    if (showValues) se.values.take(n).forEachIndexed { i, v ->
                        valueLabel(pts[i][0] - band / 2, pts[i][1] - tickSize * 1.7f, band, NiceTicks.format(v, step / 10, fmt), tickSize)
                    }
                }
            }
        }
    }

    private fun valueLabel(x: Float, y: Float, w: Float, s: String, size: Float) {
        text(x - w * 0.25f, y, w * 1.5f, size * 1.3f, s, size * 0.9f, "center", "middle", textColor, 600)
    }

    private fun smoothOpen(pts: List<FloatArray>): List<PathCmd> {
        val out = ArrayList<PathCmd>()
        out.add(PathCmd.M(pts[0][0], pts[0][1]))
        for (i in 0 until pts.size - 1) {
            val p0 = pts[max(0, i - 1)]; val p1 = pts[i]; val p2 = pts[i + 1]; val p3 = pts[min(pts.size - 1, i + 2)]
            out.add(PathCmd.C(p1[0] + (p2[0] - p0[0]) / 6f, p1[1] + (p2[1] - p0[1]) / 6f,
                p2[0] - (p3[0] - p1[0]) / 6f, p2[1] - (p3[1] - p1[1]) / 6f, p2[0], p2[1]))
        }
        return out
    }

    // ---- horizontal bars ---------------------------------------------

    private fun hbar(l0: Float, top: Float, r0: Float, b0: Float, labels: List<String>, series: List<Series>,
                     valueAxis: JV.Obj?, catAxis: JV.Obj?, showValues: Boolean, s: JV.Obj) {
        val n = labels.size
        var lo = 0.0; var hi = 0.0
        series.forEach { se -> se.values.forEach { lo = min(lo, it); hi = max(hi, it) } }
        valueAxis?.get("min").num()?.let { lo = it }
        valueAxis?.get("max").num()?.let { hi = it }
        val (tMin, tMax, step) = NiceTicks.compute(lo, hi, 5)
        val fmt = valueAxis?.get("format").str()
        val size = base * 0.8f
        val labW = min((r0 - l0) * 0.35f, (labels.maxOfOrNull { measure(short(it, 22), size) } ?: 0f) + base * 0.5f)
        val left = l0 + labW
        val bottom = b0 - size * 1.6f
        val pw = r0 - left
        fun xOf(v: Double) = (left + (v - tMin) / (tMax - tMin) * pw).toFloat()
        val ticks = generateSequence(tMin) { it + step }.takeWhile { it <= tMax + step * 1e-6 }.toList()
        ticks.forEach { t ->
            val x = xOf(t)
            line(x, top, x, bottom, if (t == 0.0) Colors.withAlpha(textColor, 0.6f) else gridColor, max(1f, base * 0.06f))
            val lab = NiceTicks.format(t, step, fmt)
            val lw = measure(lab, size) + base
            text(x - lw / 2, bottom + size * 0.3f, lw, size * 1.3f, lab, size, "center", "top", textColor, 400)
        }
        val band = (bottom - top) / max(1, n)
        val groupH = band * 0.72f
        val bh = groupH / series.size
        val zeroX = xOf(0.0.coerceIn(tMin, tMax))
        val radius = (s["radius"].num()?.toFloat() ?: base * 0.15f)
        labels.forEachIndexed { i, lab ->
            text(l0, top + band * i, labW - base * 0.4f, band, short(lab, 22), size, "right", "middle", textColor, 400)
        }
        series.forEachIndexed { si, se ->
            se.values.take(n).forEachIndexed { i, v ->
                val y = top + band * i + (band - groupH) / 2 + bh * si
                val x = xOf(v)
                val x0 = min(x, zeroX); val x1 = max(x, zeroX)
                rect(x0, y + bh * 0.06f, x1 - x0, bh * 0.88f, se.color, min(radius, bh * 0.3f))
                if (showValues) {
                    val lab = NiceTicks.format(v, step / 10, fmt)
                    text(x1 + base * 0.3f, y, measure(lab, size) + base, bh, lab, size * 0.9f, "left", "middle", textColor, 600)
                }
            }
        }
    }

    // ---- scatter / bubble --------------------------------------------

    private fun scatter(l0: Float, top: Float, r0: Float, b0: Float, series: List<Series>, xo: JV.Obj?, yo: JV.Obj?, bubble: Boolean) {
        val all = series.flatMap { it.points }
        if (all.isEmpty()) { text(l0, top, r0 - l0, b0 - top, "No points", base, "center", "middle", textColor, 400); return }
        var xlo = all.minOf { it[0] }; var xhi = all.maxOf { it[0] }
        var ylo = all.minOf { it[1] }; var yhi = all.maxOf { it[1] }
        xo?.get("min").num()?.let { xlo = it }; xo?.get("max").num()?.let { xhi = it }
        yo?.get("min").num()?.let { ylo = it }; yo?.get("max").num()?.let { yhi = it }
        val (xMin, xMax, xStep) = NiceTicks.compute(xlo, xhi, 6)
        val (yMin, yMax, yStep) = NiceTicks.compute(ylo, yhi, 5)
        val size = base * 0.8f
        val yLabels = generateSequence(yMin) { it + yStep }.takeWhile { it <= yMax + yStep * 1e-6 }.toList()
        val left = l0 + yLabels.maxOf { measure(NiceTicks.format(it, yStep, yo?.get("format").str()), size) } + base * 0.6f
        val bottom = b0 - size * 1.6f
        fun xOf(v: Double) = (left + (v - xMin) / (xMax - xMin) * (r0 - left)).toFloat()
        fun yOf(v: Double) = (bottom - (v - yMin) / (yMax - yMin) * (bottom - top)).toFloat()
        yLabels.forEach { t ->
            val y = yOf(t)
            line(left, y, r0, y, gridColor, max(1f, base * 0.06f))
            text(l0, y - size * 0.7f, left - l0 - base * 0.4f, size * 1.4f, NiceTicks.format(t, yStep, yo?.get("format").str()), size, "right", "middle", textColor, 400)
        }
        generateSequence(xMin) { it + xStep }.takeWhile { it <= xMax + xStep * 1e-6 }.forEach { t ->
            val x = xOf(t)
            line(x, top, x, bottom, gridColor, max(1f, base * 0.06f))
            val lab = NiceTicks.format(t, xStep, xo?.get("format").str())
            val lw = measure(lab, size) + base
            text(x - lw / 2, bottom + size * 0.3f, lw, size * 1.3f, lab, size, "center", "top", textColor, 400)
        }
        val maxR = all.maxOf { it[2] }.coerceAtLeast(1e-9)
        series.forEach { se ->
            se.points.forEach { pt ->
                val r = if (bubble) (base * 0.4f + (sqrt(pt[2] / maxR) * base * 1.6f).toFloat()) else base * 0.3f
                dot(xOf(pt[0]), yOf(pt[1]), r, if (bubble) Colors.withAlpha(se.color, 0.7f) else se.color)
            }
        }
    }

    // ---- pie / donut -------------------------------------------------

    private fun pie(x: Float, y: Float, w: Float, h: Float, labels: List<String>, se: Series, palette: List<Int>,
                    donut: Boolean, showValues: Boolean, s: JV.Obj) {
        val vals = se.values.map { max(0.0, it) }
        val total = vals.sum()
        if (total <= 0) { text(x, y, w, h, "No data", base, "center", "middle", textColor, 400); return }
        val r = min(w, h) / 2 * 0.92f
        val cx = x + w / 2; val cy = y + h / 2
        val inner = if (donut) r * ((s["hole"].num()?.toFloat()) ?: 0.58f).coerceIn(0.1f, 0.9f) else 0f
        var a = -PI / 2
        vals.forEachIndexed { i, v ->
            if (v <= 0) return@forEachIndexed
            val sweep = v / total * 2 * PI
            val cmds = arcSlice(cx, cy, r, inner, a, a + sweep)
            pathNode(cmds, palette[i % palette.size], 0xFFFFFFFF.toInt(), max(1f, base * 0.08f))
            if (showValues || s["percent"].bool() == true) {
                val mid = a + sweep / 2
                val lr = if (donut) (r + inner) / 2 else r * 0.65f
                val pct = "%.0f%%".format(java.util.Locale.US, v / total * 100)
                if (sweep > 0.25) {
                    val size = base * 0.85f
                    val lw = measure(pct, size) + base
                    text((cx + cos(mid) * lr).toFloat() - lw / 2, (sin(mid) * lr + cy).toFloat() - size * 0.7f, lw, size * 1.4f, pct, size, "center", "middle", 0xFFFFFFFF.toInt(), 700)
                }
            }
            a += sweep
        }
        if (donut) s["center"].str()?.let { c ->
            text(cx - inner * 0.9f, cy - inner * 0.5f, inner * 1.8f, inner, c, base * 1.4f, "center", "middle", textColor, 700)
        }
    }

    private fun arcSlice(cx: Float, cy: Float, r: Float, inner: Float, a0: Double, a1: Double): List<PathCmd> {
        val out = ArrayList<PathCmd>()
        fun arcPts(rad: Float, from: Double, to: Double): List<PathCmd> {
            val segs = max(1, ceil(kotlin.math.abs(to - from) / (PI / 2)).toInt())
            val d = (to - from) / segs
            val k = 4.0 / 3.0 * kotlin.math.tan(d / 4)
            val res = ArrayList<PathCmd>()
            var t = from
            for (i in 0 until segs) {
                val t2 = t + d
                val x1 = cx + rad * (cos(t) - k * sin(t)).toFloat(); val y1 = cy + rad * (sin(t) + k * cos(t)).toFloat()
                val x2 = cx + rad * (cos(t2) + k * sin(t2)).toFloat(); val y2 = cy + rad * (sin(t2) - k * cos(t2)).toFloat()
                res.add(PathCmd.C(x1, y1, x2, y2, cx + rad * cos(t2).toFloat(), cy + rad * sin(t2).toFloat()))
                t = t2
            }
            return res
        }
        if (a1 - a0 >= 2 * PI - 1e-6) {
            out.addAll(Shapes.ellipse(cx, cy, r, r, false))
            if (inner > 0) out.addAll(Shapes.ellipse(cx, cy, inner, inner, true))
            return out
        }
        out.add(PathCmd.M(cx + r * cos(a0).toFloat(), cy + r * sin(a0).toFloat()))
        out.addAll(arcPts(r, a0, a1))
        if (inner > 0) {
            out.add(PathCmd.L(cx + inner * cos(a1).toFloat(), cy + inner * sin(a1).toFloat()))
            out.addAll(arcPts(inner, a1, a0))
        } else out.add(PathCmd.L(cx, cy))
        out.add(PathCmd.Z)
        return out
    }

    // ---- radar ---------------------------------------------------------

    private fun radar(x: Float, y: Float, w: Float, h: Float, labels: List<String>, series: List<Series>, yo: JV.Obj?, showValues: Boolean) {
        val n = labels.size
        if (n < 3) { text(x, y, w, h, "Radar needs 3+ labels", base, "center", "middle", textColor, 400); return }
        val size = base * 0.8f
        val labPad = (labels.maxOf { measure(short(it, 16), size) }).coerceAtMost(w * 0.25f) + base * 0.4f
        val r = (min(w - labPad * 2, h - size * 3.5f) / 2).coerceAtLeast(base)
        val cx = x + w / 2; val cy = y + h / 2
        var hi = series.flatMap { it.values }.maxOrNull() ?: 1.0
        yo?.get("max").num()?.let { hi = it }
        val (_, tMax, step) = NiceTicks.compute(0.0, hi, 4)
        fun pt(i: Int, v: Double): FloatArray {
            val a = -PI / 2 + i * 2 * PI / n
            val rr = (v / tMax).toFloat().coerceIn(0f, 1.2f) * r
            return floatArrayOf(cx + (cos(a) * rr).toFloat(), cy + (sin(a) * rr).toFloat())
        }
        var t = step
        while (t <= tMax + 1e-9) {
            val ring = (0 until n).map { pt(it, t) }
            pathNode(ring.mapIndexed { i, p -> if (i == 0) PathCmd.M(p[0], p[1]) else PathCmd.L(p[0], p[1]) } + PathCmd.Z, null, gridColor, max(1f, base * 0.06f))
            t += step
        }
        for (i in 0 until n) {
            val p = pt(i, tMax)
            line(cx, cy, p[0], p[1], gridColor, max(1f, base * 0.06f))
            val a = -PI / 2 + i * 2 * PI / n
            val lx = cx + (cos(a) * (r + base * 0.6f)).toFloat()
            val ly = cy + (sin(a) * (r + base * 0.6f)).toFloat()
            val lab = short(labels[i], 16)
            val lw = measure(lab, size) + base * 0.4f
            val align = when { cos(a) > 0.3 -> "left"; cos(a) < -0.3 -> "right"; else -> "center" }
            val bx = when (align) { "left" -> lx; "right" -> lx - lw; else -> lx - lw / 2 }
            text(bx, ly - size * 0.7f, lw, size * 1.4f, lab, size, align, "middle", textColor, 500)
        }
        series.forEach { se ->
            val pts = (0 until n).map { pt(it, se.values.getOrElse(it) { 0.0 }) }
            pathNode(pts.mapIndexed { i, p -> if (i == 0) PathCmd.M(p[0], p[1]) else PathCmd.L(p[0], p[1]) } + PathCmd.Z,
                Colors.withAlpha(se.color, 0.25f), se.color, base * 0.15f)
            if (showValues) pts.forEach { p -> dot(p[0], p[1], base * 0.22f, se.color) }
        }
    }
}
