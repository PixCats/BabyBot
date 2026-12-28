package baby.bot.draw.svg

import baby.bot.draw.core.get
import baby.bot.draw.core.Box
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.math.Affine
import baby.bot.draw.path.PathData
import kotlin.math.tan

// ============================================================
// SVG -> BabyDraw scene JSON (subset). Goal is not a full SVG
// implementation; it's that a model which only speaks SVG still gets
// a usable, EDITABLE drawing. Covered: g/rect/circle/ellipse/line/
// polyline/polygon/path/text/tspan/use/defs, linear + radial
// gradients, clipPath (as masks), transforms, presentation attrs,
// style="" and simple <style> rules (tag/.class/#id), and the common
// filters (blur, drop shadow). Everything skipped is reported.
// ============================================================

class SvgImporter(private val diag: Diagnostics) {

    private val defs = HashMap<String, XmlEl>()
    private val css = ArrayList<Pair<String, Map<String, String>>>()
    private var vbW = 1000f
    private var vbH = 1000f
    private var count = 0

    private data class Ctx(
        val fill: String? = "#000000",
        val stroke: String? = null,
        val strokeWidth: Float = 1f,
        val fillOpacity: Float = 1f,
        val strokeOpacity: Float = 1f,
        val cap: String = "butt",
        val join: String = "miter",
        val dash: String? = null,
        val fontSize: Float = 16f,
        val fontFamily: String = "sans",
        val fontWeight: String = "400",
        val fontStyle: String = "normal",
        val anchor: String = "start",
        val color: String = "#000000",
        val fillRule: String = "nonzero"
    )

    fun import(src: String): JV.Obj? {
        val root = Xml.parse(src) ?: run { diag.error("svg", "bad_svg", "Could not read the SVG markup.", null); return null }
        if (root.name.substringAfter(':') != "svg") { diag.error("svg", "bad_svg", "No <svg> element found.", null); return null }
        collect(root)
        val vb = root.attr("viewBox")?.split(Regex("[\\s,]+"))?.mapNotNull { it.toFloatOrNull() }
        val wAttr = len(root.attr("width"), 0f)
        val hAttr = len(root.attr("height"), 0f)
        var offX = 0f; var offY = 0f
        if (vb != null && vb.size == 4 && vb[2] > 0 && vb[3] > 0) { vbW = vb[2]; vbH = vb[3]; offX = vb[0]; offY = vb[1] }
        else if (wAttr > 0 && hAttr > 0) { vbW = wAttr; vbH = hAttr }
        else diag.info("svg", "no_viewbox", "SVG has no viewBox or size - assumed 1000x1000.")

        val nodes = JV.Arr()
        val ctx = styleCtx(root, Ctx())
        root.children.forEach { c -> convert(c, ctx, nodes) }
        val top = JV.Obj()
        top.map["v"] = JV.Num(1.0)
        top.map["canvas"] = JV.Obj(linkedMapOf("w" to num(vbW), "h" to num(vbH)))
        if (offX != 0f || offY != 0f) {
            val g = JV.Obj(linkedMapOf("type" to JV.Str("group"), "matrix" to mat(Affine.translate(-offX, -offY)), "children" to nodes))
            top.map["nodes"] = JV.Arr(mutableListOf(g))
        } else top.map["nodes"] = nodes
        diag.info("svg", "imported", "SVG converted to a BabyDraw scene ($count elements). Future edits can use node ids.")
        return top
    }

    // ---- collection: ids, defs, <style> -----------------------------

    private fun collect(el: XmlEl) {
        el.attr("id")?.let { defs[it] = el }
        if (el.name.substringAfter(':') == "style") parseCss(el.text.toString())
        el.children.forEach { collect(it) }
    }

    private fun parseCss(s: String) {
        val clean = s.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        Regex("([^{}]+)\\{([^{}]*)\\}").findAll(clean).forEach { m ->
            val props = parseStyle(m.groupValues[2])
            m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { sel -> css.add(sel to props) }
        }
    }

    private fun parseStyle(s: String): Map<String, String> =
        s.split(';').mapNotNull { d -> val i = d.indexOf(':'); if (i > 0) d.substring(0, i).trim().lowercase() to d.substring(i + 1).trim() else null }.toMap()

    // presentation attrs < stylesheet < style=""
    private fun props(el: XmlEl): Map<String, String> {
        val out = HashMap<String, String>()
        el.attrs.forEach { (k, v) -> out[k.lowercase()] = v }
        val tag = el.name.substringAfter(':')
        val classes = el.attr("class")?.split(Regex("\\s+"))?.toSet() ?: emptySet()
        val id = el.attr("id")
        fun matches(sel: String): Boolean = when {
            sel.startsWith(".") -> sel.drop(1) in classes
            sel.startsWith("#") -> sel.drop(1) == id
            sel.contains('.') -> sel.substringBefore('.') == tag && sel.substringAfter('.') in classes
            else -> sel == tag || sel == "*"
        }
        for ((sel, p) in css.sortedBy { (s, _) -> if (s.startsWith("#")) 2 else if (s.contains('.')) 1 else 0 }) if (matches(sel)) out.putAll(p)
        el.attr("style")?.let { out.putAll(parseStyle(it)) }
        return out
    }

    private fun styleCtx(el: XmlEl, parent: Ctx): Ctx {
        val p = props(el)
        fun opa(k: String, d: Float) = p[k]?.let { v -> if (v.endsWith("%")) v.dropLast(1).toFloatOrNull()?.div(100f) else v.toFloatOrNull() } ?: d
        return parent.copy(
            fill = p["fill"]?.let { if (it == "inherit") parent.fill else it } ?: parent.fill,
            stroke = p["stroke"]?.let { if (it == "inherit") parent.stroke else it } ?: parent.stroke,
            strokeWidth = p["stroke-width"]?.let { len(it, parent.strokeWidth) } ?: parent.strokeWidth,
            fillOpacity = opa("fill-opacity", parent.fillOpacity),
            strokeOpacity = opa("stroke-opacity", parent.strokeOpacity),
            cap = p["stroke-linecap"] ?: parent.cap,
            join = p["stroke-linejoin"] ?: parent.join,
            dash = p["stroke-dasharray"] ?: parent.dash,
            fontSize = p["font-size"]?.let { len(it, parent.fontSize) } ?: parent.fontSize,
            fontFamily = p["font-family"]?.let { mapFont(it) } ?: parent.fontFamily,
            fontWeight = p["font-weight"] ?: parent.fontWeight,
            fontStyle = p["font-style"] ?: parent.fontStyle,
            anchor = p["text-anchor"] ?: parent.anchor,
            color = p["color"] ?: parent.color,
            fillRule = p["fill-rule"] ?: parent.fillRule
        )
    }

    private fun mapFont(f: String): String {
        val l = f.lowercase()
        return when {
            "mono" in l || "courier" in l || "consolas" in l || "menlo" in l -> "mono"
            ("serif" in l && "sans" !in l) || "times" in l || "georgia" in l || "garamond" in l -> "serif"
            "condensed" in l || "narrow" in l -> "condensed"
            "comic" in l || "cursive" in l || "hand" in l || "script" in l -> "handwritten"
            "impact" in l || "display" in l || "bebas" in l || "anton" in l -> "display"
            else -> "sans"
        }
    }

    // ---- conversion ----------------------------------------------------

    private fun convert(el: XmlEl, parentCtx: Ctx, out: JV.Arr) {
        val tag = el.name.substringAfter(':')
        if (tag in setOf("defs", "style", "title", "desc", "metadata", "linearGradient", "radialGradient", "clipPath", "mask",
                "filter", "symbol", "pattern", "marker", "script")) {
            if (tag == "script") diag.warn("svg.script", "script_ignored", "SVG <script> ignored.")
            if (tag == "pattern" || tag == "marker") diag.info("svg.$tag", "unsupported", "<$tag> is not supported - ignored.")
            return
        }
        val p = props(el)
        if (p["display"] == "none" || p["visibility"] == "hidden") return
        val ctx = styleCtx(el, parentCtx)
        val node: JV.Obj = when (tag) {
            "g", "a", "switch" -> {
                val children = JV.Arr()
                el.children.forEach { convert(it, ctx, children) }
                if (children.list.isEmpty()) null else obj("group", "children" to children)
            }
            "svg" -> { // nested svg: treat as translated group
                val children = JV.Arr()
                el.children.forEach { convert(it, ctx, children) }
                obj("group", "children" to children).also { g ->
                    val x = len(el.attr("x"), 0f); val y = len(el.attr("y"), 0f)
                    if (x != 0f || y != 0f) g.map["matrix"] = mat(Affine.translate(x, y))
                }
            }
            "rect" -> {
                val w = len(el.attr("width"), 0f, vbW); val h = len(el.attr("height"), 0f, vbH)
                if (w <= 0 || h <= 0) null
                else obj("rect", "x" to num(len(el.attr("x"), 0f, vbW)), "y" to num(len(el.attr("y"), 0f, vbH)), "w" to num(w), "h" to num(h)).also { o ->
                    val rx = el.attr("rx")?.let { len(it, 0f) } ?: el.attr("ry")?.let { len(it, 0f) }
                    if (rx != null && rx > 0) o.map["radius"] = num(minOf(rx, w / 2, h / 2))
                    paints(o, ctx, Box(len(el.attr("x"), 0f), len(el.attr("y"), 0f), w, h))
                }
            }
            "circle", "ellipse" -> {
                val cx = len(el.attr("cx"), 0f, vbW); val cy = len(el.attr("cy"), 0f, vbH)
                val rx = if (tag == "circle") len(el.attr("r"), 0f) else len(el.attr("rx"), len(el.attr("ry"), 0f))
                val ry = if (tag == "circle") rx else len(el.attr("ry"), rx)
                if (rx <= 0 || ry <= 0) null
                else obj("ellipse", "x" to num(cx - rx), "y" to num(cy - ry), "w" to num(rx * 2), "h" to num(ry * 2)).also { paints(it, ctx, Box(cx - rx, cy - ry, rx * 2, ry * 2)) }
            }
            "line" -> {
                val o = obj("line", "x1" to num(len(el.attr("x1"), 0f)), "y1" to num(len(el.attr("y1"), 0f)),
                    "x2" to num(len(el.attr("x2"), 0f)), "y2" to num(len(el.attr("y2"), 0f)))
                paints(o, ctx.copy(fill = null), null); o
            }
            "polyline", "polygon" -> {
                val pts = el.attr("points") ?: ""
                obj(tag, "points" to JV.Str(pts)).also { o -> paints(o, if (tag == "polyline") ctx.copy(fill = ctx.fill) else ctx, polyBounds(pts)) }
            }
            "path" -> {
                val d = el.attr("d") ?: ""
                if (d.isBlank()) null else obj("path", "d" to JV.Str(d)).also { o ->
                    if (ctx.fillRule == "evenodd") o.map["fillRule"] = JV.Str("evenodd")
                    val b = try { PathData.bounds(PathData.parse(d)) } catch (_: Exception) { null }
                    paints(o, ctx, b)
                }
            }
            "text" -> text(el, ctx)
            "use" -> {
                val ref = (el.attr("href") ?: "").removePrefix("#")
                val target = defs[ref]
                if (target == null) { diag.info("svg.use", "missing_ref", "<use> points to missing '#$ref'."); null }
                else {
                    val children = JV.Arr()
                    if (target.name.substringAfter(':') == "symbol") target.children.forEach { convert(it, ctx, children) }
                    else convert(target, ctx, children)
                    obj("group", "children" to children).also { g ->
                        val x = len(el.attr("x"), 0f); val y = len(el.attr("y"), 0f)
                        if (x != 0f || y != 0f) g.map["matrix"] = mat(Affine.translate(x, y))
                    }
                }
            }
            "image" -> { diag.warn("svg.image", "image_skipped", "SVG <image> skipped - use an image node with src \"attachment:0\" instead."); null }
            "foreignObject" -> { diag.info("svg.foreignObject", "unsupported", "<foreignObject> is not supported - ignored."); null }
            else -> { diag.info("svg.$tag", "unsupported", "<$tag> is not supported - ignored."); null }
        } ?: return
        count++
        el.attr("id")?.let { node.map["id"] = JV.Str(sanitizeId(it)) }
        // transform (applied in parent space)
        el.attr("transform")?.let { t -> parseTransform(t)?.let { node.map["matrix"] = mat(it * (node["matrix"]?.let { m -> Affine.of(arr6(m)) } ?: Affine.I)) } }
        p["opacity"]?.toFloatOrNull()?.let { if (it < 1f) node.map["opacity"] = num(it) }
        p["mix-blend-mode"]?.let { node.map["blend"] = JV.Str(it) }
        // filters -> effects
        p["filter"]?.let { f -> filterEffects(f)?.let { node.map["effects"] = it } }
        // clip-path -> wrap in group with a mask
        val clipRef = p["clip-path"]?.let { urlRef(it) } ?: p["mask"]?.let { urlRef(it) }
        if (clipRef != null) {
            val clip = defs[clipRef]
            if (clip != null) {
                val shapes = JV.Arr()
                clip.children.forEach { convert(it, Ctx(fill = "#FFFFFF"), shapes) }
                if (shapes.list.isNotEmpty()) {
                    val maskNode = if (shapes.list.size == 1) shapes.list[0] else obj("group", "children" to shapes)
                    out.list.add(obj("group", "children" to JV.Arr(mutableListOf(node)), "mask" to maskNode))
                    return
                }
            } else diag.info("svg.clip", "missing_ref", "clip-path '#$clipRef' not found.")
        }
        out.list.add(node)
    }

    private fun text(el: XmlEl, ctx: Ctx): JV.Obj? {
        val sb = StringBuilder(el.text.toString())
        fun gather(e: XmlEl) { e.children.forEach { c -> sb.append(c.text); gather(c) } }
        gather(el)
        val content = sb.toString().replace(Regex("\\s+"), " ").trim()
        if (content.isEmpty()) return null
        // first tspan x/y wins when the text element has none
        val x = el.attr("x")?.let { len(it.split(' ', ',')[0], 0f) } ?: el.children.firstOrNull()?.attr("x")?.let { len(it, 0f) } ?: 0f
        val y = el.attr("y")?.let { len(it.split(' ', ',')[0], 0f) } ?: el.children.firstOrNull()?.attr("y")?.let { len(it, 0f) } ?: 0f
        val o = obj("text", "text" to JV.Str(content), "at" to JV.Arr(mutableListOf(num(x), num(y))),
            "anchor" to JV.Str(ctx.anchor), "size" to num(ctx.fontSize), "font" to JV.Str(ctx.fontFamily), "wrap" to JV.Bool(false))
        val w = ctx.fontWeight.toIntOrNull() ?: if (ctx.fontWeight == "bold" || ctx.fontWeight == "bolder") 700 else 400
        if (w != 400) o.map["weight"] = num(w.toFloat())
        if (ctx.fontStyle == "italic") o.map["italic"] = JV.Bool(true)
        val fill = colorOrRef(ctx.fill, ctx, ctx.fillOpacity, null)
        o.map["fill"] = fill ?: JV.Str("transparent")
        val stroke = colorOrRef(ctx.stroke, ctx, ctx.strokeOpacity, null)
        if (stroke != null) o.map["stroke"] = JV.Obj(linkedMapOf("paint" to stroke, "width" to num(ctx.strokeWidth), "align" to JV.Str("center")))
        return o
    }

    private fun paints(o: JV.Obj, ctx: Ctx, bbox: Box?) {
        val fill = colorOrRef(ctx.fill, ctx, ctx.fillOpacity, bbox)
        if (fill != null) o.map["fill"] = fill
        val stroke = colorOrRef(ctx.stroke, ctx, ctx.strokeOpacity, bbox)
        if (stroke != null && ctx.strokeWidth > 0) {
            val so = JV.Obj(linkedMapOf("paint" to stroke, "width" to num(ctx.strokeWidth), "cap" to JV.Str(ctx.cap), "join" to JV.Str(ctx.join)))
            ctx.dash?.takeIf { it != "none" }?.let { d ->
                val nums = d.split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
                if (nums.isNotEmpty()) so.map["dash"] = JV.Arr(nums.mapTo(mutableListOf()) { num(it) })
            }
            o.map["stroke"] = so
        }
    }

    private fun urlRef(v: String): String? = Regex("url\\(\\s*['\"]?#([^)'\"]+)['\"]?\\s*\\)").find(v)?.groupValues?.get(1)

    private fun colorOrRef(v: String?, ctx: Ctx, opacity: Float, bbox: Box?): JV? {
        if (v == null) return null
        val s = v.trim()
        if (s == "none" || s == "transparent") return null
        if (s == "currentColor") return colorOrRef(ctx.color, ctx, opacity, bbox)
        urlRef(s)?.let { id ->
            val g = defs[id] ?: return JV.Str("#000000").also { diag.info("svg.paint", "missing_ref", "Paint '#$id' not found - used black.") }
            return gradient(g, bbox) ?: JV.Str("#808080")
        }
        if (opacity < 1f) {
            val c = baby.bot.draw.core.Colors.parse(s) ?: return JV.Str(s)
            return JV.Str(baby.bot.draw.core.Colors.toHex(baby.bot.draw.core.Colors.withAlpha(c, opacity)))
        }
        return JV.Str(s)
    }

    private fun gradient(g: XmlEl, bbox: Box?): JV? {
        val tag = g.name.substringAfter(':')
        if (tag != "linearGradient" && tag != "radialGradient") return null
        // stops may come from an href'd gradient
        var stopSrc = g
        var guard = 0
        while (stopSrc.children.none { it.name.substringAfter(':') == "stop" } && guard++ < 5) {
            val ref = (stopSrc.attr("href") ?: break).removePrefix("#")
            stopSrc = defs[ref] ?: break
        }
        val stops = JV.Arr()
        stopSrc.children.filter { it.name.substringAfter(':') == "stop" }.forEach { st ->
            val p = props(st)
            val off = p["offset"]?.let { if (it.endsWith("%")) it.dropLast(1).toFloatOrNull()?.div(100f) else it.toFloatOrNull() } ?: 0f
            val col = p["stop-color"] ?: "#000000"
            val op = p["stop-opacity"]?.toFloatOrNull() ?: 1f
            stops.list.add(JV.Obj(linkedMapOf("c" to JV.Str(col), "at" to num(off.coerceIn(0f, 1f)), "opacity" to num(op))))
        }
        if (stops.list.isEmpty()) return null
        val user = g.attr("gradientUnits") == "userSpaceOnUse"
        if (g.attr("gradientTransform") != null) diag.info("svg.gradient", "gradient_transform", "gradientTransform ignored.")
        fun rel(v: String?, d: Float, bOrigin: Float, bSize: Float): Float {
            val raw = when {
                v == null -> return d
                v.endsWith("%") -> return (v.dropLast(1).toFloatOrNull() ?: (d * 100)) / 100f
                else -> v.toFloatOrNull() ?: return d
            }
            return if (user && bSize > 0) (raw - bOrigin) / bSize else raw
        }
        val bx = bbox?.x ?: 0f; val by = bbox?.y ?: 0f; val bw = bbox?.w ?: 1f; val bh = bbox?.h ?: 1f
        return if (tag == "linearGradient") {
            JV.Obj(linkedMapOf("linear" to stops,
                "from" to JV.Arr(mutableListOf(num(rel(g.attr("x1"), 0f, bx, bw)), num(rel(g.attr("y1"), 0f, by, bh)))),
                "to" to JV.Arr(mutableListOf(num(rel(g.attr("x2"), 1f, bx, bw)), num(rel(g.attr("y2"), 0f, by, bh))))))
        } else {
            val r = rel(g.attr("r"), 0.5f, 0f, maxOf(bw, bh))
            JV.Obj(linkedMapOf("radial" to stops,
                "center" to JV.Arr(mutableListOf(num(rel(g.attr("cx"), 0.5f, bx, bw)), num(rel(g.attr("cy"), 0.5f, by, bh)))),
                "radius" to num(r)))
        }
    }

    private fun filterEffects(f: String): JV.Arr? {
        val id = urlRef(f) ?: return null
        val fe = defs[id] ?: return null
        val prims = fe.children.associateBy { it.name.substringAfter(':') }
        val out = JV.Arr()
        prims["feDropShadow"]?.let { d ->
            val p = props(d)
            out.list.add(JV.Obj(linkedMapOf("type" to JV.Str("shadow"),
                "dx" to num(len(d.attr("dx"), 2f)), "dy" to num(len(d.attr("dy"), 2f)),
                "blur" to num(len(d.attr("stdDeviation")?.split(' ', ',')?.get(0), 2f) * 1.73f),
                "color" to JV.Str(colorWithOpacity(p["flood-color"] ?: "#000000", p["flood-opacity"]?.toFloatOrNull() ?: 1f)))))
            return out
        }
        val blur = prims["feGaussianBlur"]
        val offset = prims["feOffset"]
        if (blur != null && offset != null) {
            val flood = prims["feFlood"]?.let { props(it) }
            out.list.add(JV.Obj(linkedMapOf("type" to JV.Str("shadow"),
                "dx" to num(len(offset.attr("dx"), 0f)), "dy" to num(len(offset.attr("dy"), 0f)),
                "blur" to num(len(blur.attr("stdDeviation")?.split(' ', ',')?.get(0), 2f) * 1.73f),
                "color" to JV.Str(colorWithOpacity(flood?.get("flood-color") ?: "#000000", flood?.get("flood-opacity")?.toFloatOrNull() ?: 0.5f)))))
            return out
        }
        if (blur != null) {
            out.list.add(JV.Obj(linkedMapOf("type" to JV.Str("blur"), "radius" to num(len(blur.attr("stdDeviation")?.split(' ', ',')?.get(0), 2f) * 1.73f))))
            return out
        }
        diag.info("svg.filter", "unsupported_filter", "Filter '#$id' not supported - ignored.")
        return null
    }

    private fun colorWithOpacity(c: String, o: Float): String {
        val col = baby.bot.draw.core.Colors.parse(c) ?: return c
        return baby.bot.draw.core.Colors.toHex(baby.bot.draw.core.Colors.withAlpha(col, o))
    }

    // ---- helpers ---------------------------------------------------------

    private fun obj(type: String, vararg kv: Pair<String, JV>): JV.Obj = JV.Obj(linkedMapOf("type" to JV.Str(type) as JV).apply { kv.forEach { put(it.first, it.second) } })

    private fun num(v: Float): JV = JV.Num(v.toDouble())

    private fun mat(a: Affine): JV = JV.Arr(mutableListOf(num(a.a), num(a.b), num(a.c), num(a.d), num(a.e), num(a.f)))

    private fun arr6(v: JV): FloatArray = (v as? JV.Arr)?.list?.map { (it as? JV.Num)?.v?.toFloat() ?: 0f }?.toFloatArray()?.takeIf { it.size == 6 }
        ?: floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)

    private fun sanitizeId(s: String) = s.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "svg" }

    private fun len(v: String?, d: Float, ref: Float = 0f): Float {
        if (v == null) return d
        val s = v.trim()
        return when {
            s.endsWith("%") -> s.dropLast(1).toFloatOrNull()?.let { it / 100f * ref } ?: d
            s.endsWith("em") -> s.dropLast(2).toFloatOrNull()?.times(16f) ?: d
            else -> s.removeSuffix("px").removeSuffix("pt").trim().toFloatOrNull() ?: d
        }
    }

    private fun polyBounds(pts: String): Box? {
        val n = pts.split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
        if (n.size < 4) return null
        val xs = n.filterIndexed { i, _ -> i % 2 == 0 }; val ys = n.filterIndexed { i, _ -> i % 2 == 1 }
        return Box(xs.min(), ys.min(), xs.max() - xs.min(), ys.max() - ys.min())
    }

    fun parseTransform(t: String): Affine? {
        var m = Affine.I
        var any = false
        Regex("(matrix|translate|scale|rotate|skewX|skewY)\\s*\\(([^)]*)\\)").findAll(t).forEach { r ->
            val a = r.groupValues[2].split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
            val step = when (r.groupValues[1]) {
                "matrix" -> if (a.size == 6) Affine(a[0], a[1], a[2], a[3], a[4], a[5]) else null
                "translate" -> Affine.translate(a.getOrElse(0) { 0f }, a.getOrElse(1) { 0f })
                "scale" -> Affine.scale(a.getOrElse(0) { 1f }, a.getOrElse(1) { a.getOrElse(0) { 1f } })
                "rotate" -> if (a.size >= 3) Affine.translate(a[1], a[2]) * Affine.rotate(a[0]) * Affine.translate(-a[1], -a[2]) else Affine.rotate(a.getOrElse(0) { 0f })
                "skewX" -> Affine(c = tan(Math.toRadians(a.getOrElse(0) { 0f }.toDouble())).toFloat())
                "skewY" -> Affine(b = tan(Math.toRadians(a.getOrElse(0) { 0f }.toDouble())).toFloat())
                else -> null
            }
            if (step != null) { m = m * step; any = true }
        }
        return if (any) m else null
    }
}
