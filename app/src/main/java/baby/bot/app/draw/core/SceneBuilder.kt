package baby.bot.draw.core

import baby.bot.draw.path.PathCmd
import baby.bot.draw.path.PathData

// ============================================================
// SceneBuilder: canonical JSON -> typed Scene.
// Resolves styles and palette refs, validates and clamps values,
// enforces limits. Anything broken becomes a diagnostic and a safe
// default - one bad node never kills the drawing.
// ============================================================

class SceneBuilder(private val diag: Diagnostics, private val limits: Limits = Limits()) {

    private var palette: Map<String, Int> = emptyMap()
    private var styles: Map<String, JV.Obj> = emptyMap()
    private var nodeCount = 0
    private var imageCount = 0
    private var backdropCount = 0
    private var defaultFont = "sans"
    private var light: Light2D? = null

    fun build(json: JV.Obj): Scene {
        palette = readPalette(json["palette"].obj())
        styles = json["styles"].obj()?.map?.mapNotNull { (k, v) -> (v as? JV.Obj)?.let { k to it } }?.toMap() ?: emptyMap()

        val c = json["canvas"].obj() ?: JV.Obj()
        var cw = c["w"].num()?.toFloat()
        var ch = c["h"].num()?.toFloat()
        val aspect = c["aspect"].str()?.let { parseAspect(it) }
        if (cw == null && ch == null) {
            if (aspect != null) {
                if (aspect >= 1f) { cw = 1000f; ch = 1000f / aspect } else { ch = 1000f; cw = 1000f * aspect }
            } else { cw = 1000f; ch = 1000f }
        } else if (cw == null) cw = if (aspect != null) ch!! * aspect else ch
        else if (ch == null) ch = if (aspect != null) cw / aspect else cw
        cw = cw!!.coerceIn(16f, 100_000f)
        ch = ch!!.coerceIn(16f, 100_000f)
        // canvas.extend adds a strip outside the design (e.g. room above a photo)
        var extend = Edges.ZERO
        var extendFill: JV? = null
        c["extend"]?.let { ex ->
            val e = when (ex) {
                is JV.Obj -> { extendFill = ex["fill"] ?: ex["bg"] ?: ex["color"]; Edges(f(ex["top"] ?: ex["t"], 0f), f(ex["right"] ?: ex["r"], 0f), f(ex["bottom"] ?: ex["b"], 0f), f(ex["left"] ?: ex["l"], 0f)) }
                else -> edges(ex, "canvas.extend") ?: Edges.ZERO
            }
            extend = Edges(e.t.coerceIn(0f, 20_000f), e.r.coerceIn(0f, 20_000f), e.b.coerceIn(0f, 20_000f), e.l.coerceIn(0f, 20_000f))
            cw = cw!! + extend.l + extend.r
            ch = ch!! + extend.t + extend.b
        }
        val cwF: Float = cw!!; val chF: Float = ch!!
        val bg = c["bg"]?.let { paint(it, "canvas.bg") } ?: extendFill?.let { paint(it, "canvas.extend.fill") }
            ?: if (extend != Edges.ZERO) PaintSpec.Solid(0xFF111111.toInt()) else null
        val safe = c["safe"].num()?.toFloat()?.coerceIn(0f, minOf(cwF, chF) / 3f) ?: (minOf(cwF, chF) * 0.05f)
        val seed = (json["seed"].num() ?: 0.0).toLong()
        defaultFont = (c["font"] ?: json["font"]).str()?.lowercase() ?: "sans"
        light = (json["light"] ?: c["light"]).obj()?.let { lo ->
            val d = lo["dir"].arr()?.list?.mapNotNull { it.num()?.toFloat() }
            var dx = d?.getOrNull(0) ?: -0.6f; var dy = d?.getOrNull(1) ?: -0.8f
            val l = kotlin.math.sqrt(dx * dx + dy * dy).takeIf { it > 1e-4f } ?: 1f
            dx /= l; dy /= l
            Light2D(dx, dy, color(lo["color"], "light.color") ?: Colors.WHITE, f(lo["strength"], 0.6f).coerceIn(0f, 2f))
        }

        val root = GroupNode().apply {
            id = "root"; path = "root"
            x = Len.Abs(0f); y = Len.Abs(0f); w = Len.Abs(cwF); h = Len.Abs(chF)
            padding = extend
        }
        json["nodes"].arr()?.list?.forEachIndexed { i, n ->
            node(n, "nodes[$i]", 1)?.let { root.children.add(it) }
        }
        val post = flattenEffects(json["post"]).mapIndexedNotNull { i, e -> effect(e, "post[$i]", true) }
        if (root.children.isEmpty()) diag.warn("nodes", "empty", "Nothing to draw - 'nodes' is empty.", "add at least one node")
        return Scene(cwF, chF, bg, safe, seed, root, post, defaultFont, light, extend)
    }

    private fun parseAspect(s: String): Float? {
        val p = s.split(':', '/', 'x')
        if (p.size == 2) {
            val a = p[0].trim().toFloatOrNull(); val b = p[1].trim().toFloatOrNull()
            if (a != null && b != null && a > 0 && b > 0) return a / b
        }
        return s.toFloatOrNull()?.takeIf { it > 0 }
    }

    private fun readPalette(o: JV.Obj?): Map<String, Int> {
        if (o == null) return emptyMap()
        val m = HashMap<String, Int>()
        for ((k, v) in o.map) {
            val s = v.str() ?: continue
            val col = Colors.parse(s) { note -> diag.info("palette.$k", "color_fixed", note) }
            if (col != null) m[k.removePrefix("$")] = col
            else diag.warn("palette.$k", "bad_color", "'$s' is not a colour.", "use #RRGGBB")
        }
        return m
    }

    // ---- primitive readers ---------------------------------------

    fun color(v: JV?, path: String): Int? {
        val s = v.str() ?: return null
        val t = s.trim()
        if (t.startsWith("$")) {
            val name = t.substring(1)
            return palette[name] ?: run {
                diag.warn(path, "unknown_palette", "Palette colour '$t' not defined - used grey.", "define it in \"palette\"")
                0xFF808080.toInt()
            }
        }
        palette[t]?.let { return it }
        return Colors.parse(t) { note -> diag.info(path, "color_fixed", note) }
            ?: run { diag.warn(path, "bad_color", "'$s' is not a colour - ignored.", "use #RRGGBB, rgba() or a CSS name"); null }
    }

    private fun len(v: JV?, path: String): Len? {
        when (v) {
            null, JV.Null -> return null
            is JV.Num -> return Len.Abs(v.v.toFloat())
            is JV.Str -> {
                val s = v.v.trim().lowercase()
                if (s == "auto") return Len.Auto
                if (s == "full" || s == "fill" || s == "100%") return Len.Pct(1f)
                if (s.endsWith("%")) s.dropLast(1).trim().toFloatOrNull()?.let { return Len.Pct(it / 100f) }
                s.removeSuffix("px").trim().toFloatOrNull()?.let { return Len.Abs(it) }
                diag.warn(path, "bad_length", "'${v.v}' is not a size - ignored.", "use a number, \"50%\" or \"auto\"")
                return null
            }
            else -> { diag.warn(path, "bad_length", "Expected a number or percentage.", null); return null }
        }
    }

    private fun f(v: JV?, d: Float): Float = v.num()?.toFloat()?.takeIf { it.isFinite() } ?: d

    private fun edges(v: JV?, path: String): Edges? = when (v) {
        null -> null
        is JV.Num -> Edges.all(v.v.toFloat())
        is JV.Arr -> {
            val n = v.list.mapNotNull { it.num()?.toFloat() }
            when (n.size) {
                1 -> Edges.all(n[0])
                2 -> Edges(n[0], n[1], n[0], n[1])
                3 -> Edges(n[0], n[1], n[2], n[1])
                4 -> Edges(n[0], n[1], n[2], n[3])
                else -> null.also { diag.warn(path, "bad_edges", "Use a number or [v,h] / [t,r,b,l].", null) }
            }
        }
        is JV.Obj -> Edges(f(v["top"] ?: v["t"], 0f), f(v["right"] ?: v["r"], 0f), f(v["bottom"] ?: v["b"], 0f), f(v["left"] ?: v["l"], 0f))
        else -> v.num()?.let { Edges.all(it.toFloat()) }
    }

    private fun radius(v: JV?): FloatArray? = when (v) {
        null -> null
        is JV.Arr -> {
            val n = v.list.mapNotNull { it.num()?.toFloat() }
            when (n.size) {
                1 -> floatArrayOf(n[0], n[0], n[0], n[0])
                2 -> floatArrayOf(n[0], n[1], n[0], n[1])
                4 -> floatArrayOf(n[0], n[1], n[2], n[3])
                else -> null
            }
        }
        else -> v.num()?.toFloat()?.let { floatArrayOf(it, it, it, it) }
    }

    private fun points(v: JV?, path: String): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        when (v) {
            is JV.Arr -> {
                if (v.list.all { it is JV.Num }) {
                    val n = v.list.map { (it as JV.Num).v.toFloat() }
                    for (i in 0 until n.size / 2) out.add(floatArrayOf(n[i * 2], n[i * 2 + 1]))
                } else v.list.forEach { p ->
                    when (p) {
                        is JV.Arr -> if (p.list.size >= 2) out.add(floatArrayOf(f(p.list[0], 0f), f(p.list[1], 0f)))
                        is JV.Obj -> out.add(floatArrayOf(f(p["x"], 0f), f(p["y"], 0f)))
                        else -> {}
                    }
                }
            }
            is JV.Str -> { // SVG "x,y x,y" form
                val n = v.v.split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
                for (i in 0 until n.size / 2) out.add(floatArrayOf(n[i * 2], n[i * 2 + 1]))
            }
            else -> {}
        }
        if (out.size < 2) diag.warn(path, "few_points", "Needs at least 2 points.", "\"points\": [[x,y],[x,y],...]")
        return out
    }

    private fun weight(v: JV?): Int? {
        v.num()?.let { return it.toInt().coerceIn(100, 900) }
        return when (v.str()?.lowercase()?.replace("-", "")?.replace(" ", "")) {
            "thin", "hairline" -> 100; "extralight", "ultralight" -> 200; "light" -> 300
            "normal", "regular", "book" -> 400; "medium" -> 500; "semibold", "demibold" -> 600
            "bold" -> 700; "extrabold", "ultrabold", "heavy" -> 800; "black", "ultra" -> 900
            else -> null
        }
    }

    // ---- paints --------------------------------------------------

    fun paint(v: JV, path: String): PaintSpec? {
        when (v) {
            is JV.Str -> {
                val s = v.v.trim()
                val lower = s.lowercase()
                if (lower.startsWith("linear-gradient") || lower.startsWith("radial-gradient") || lower.startsWith("conic-gradient"))
                    return cssGradient(s, path)
                looseGradient(s, path)?.let { return it }
                if (lower == "none") return null
                return color(v, path)?.let { PaintSpec.Solid(it) }
            }
            is JV.Obj -> {
                (v["linear"] ?: v["radial"] ?: v["sweep"] ?: v["conic"])?.let { stopsJv ->
                    val kind = when { v.map.containsKey("linear") -> "linear"; v.map.containsKey("radial") -> "radial"; else -> "sweep" }
                    return gradient(kind, stopsJv, v, path)
                }
                val t = (v["type"] ?: v["kind"]).str()?.lowercase()
                if (t != null && t in setOf("linear", "radial", "sweep", "conic", "linear-gradient", "radial-gradient")) {
                    val kind = t.removeSuffix("-gradient").let { if (it == "conic") "sweep" else it }
                    return gradient(kind, v["stops"] ?: v["colors"] ?: JV.Arr(), v, path)
                }
                v["gradient"]?.let { g -> return paint(g, path) }
                v["mesh"]?.let { m -> return mesh(m, path) }
                v["material"]?.let { m -> return material(m.str() ?: "noise", v, path) }
                v["image"]?.let { im ->
                    imageCount++
                    return PaintSpec.ImageFill(im.str() ?: "", (v["fit"].str() ?: "cover").lowercase(),
                        v["focus"].arr()?.list?.getOrNull(0).num()?.toFloat() ?: 0.5f,
                        v["focus"].arr()?.list?.getOrNull(1).num()?.toFloat() ?: 0.5f)
                }
                v["color"]?.let { c -> return color(c, path)?.let { col ->
                    val op = v["opacity"].num()?.toFloat()
                    PaintSpec.Solid(if (op != null) Colors.withAlpha(col, op) else col)
                } }
                diag.warn(path, "bad_paint", "Unrecognised paint object - ignored.", "use a colour or {\"linear\":[c1,c2],\"angle\":90}")
                return null
            }
            else -> { diag.warn(path, "bad_paint", "Paint must be a colour string or object.", null); return null }
        }
    }

    private fun stops(v: JV, path: String): List<Stop> {
        val list = v.arr()?.list ?: return emptyList()
        val raw = ArrayList<Pair<Int, Float?>>()
        list.forEachIndexed { i, e ->
            when (e) {
                is JV.Str -> {
                    // "red 20%" css style
                    val parts = e.v.trim().split(Regex("\\s+(?=[-\\d.]+%?$)"))
                    val col = color(JV.Str(parts[0]), "$path[$i]")
                    val at = parts.getOrNull(1)?.removeSuffix("%")?.toFloatOrNull()?.let { if (parts[1].endsWith("%") || it > 1f) it / 100f else it }
                    if (col != null) raw.add(col to at)
                }
                is JV.Obj -> {
                    val col = color(e["c"] ?: e["color"] ?: e["stop-color"], "$path[$i]")
                    val atv = e["at"] ?: e["offset"] ?: e["pos"] ?: e["position"]
                    val at = atv?.let { a -> a.str()?.let { s -> if (s.endsWith("%")) s.dropLast(1).toFloatOrNull()?.div(100f) else a.num()?.toFloat() } }
                    val op = (e["opacity"] ?: e["stop-opacity"]).num()?.toFloat()
                    if (col != null) raw.add((if (op != null) Colors.withAlpha(col, op) else col) to at)
                }
                is JV.Arr -> { // [color, at]
                    val col = color(e.list.getOrNull(0), "$path[$i]")
                    val at = e.list.getOrNull(1).num()?.toFloat()?.let { if (it > 1f) it / 100f else it }
                    if (col != null) raw.add(col to at)
                }
                else -> {}
            }
        }
        if (raw.isEmpty()) return emptyList()
        if (raw.size == 1) return listOf(Stop(raw[0].first, 0f), Stop(raw[0].first, 1f))
        val out = ArrayList<Stop>()
        raw.forEachIndexed { i, (c, at) ->
            out.add(Stop(c, (at ?: (i / (raw.size - 1).toFloat())).coerceIn(0f, 1f)))
        }
        // positions must be non-decreasing
        for (i in 1 until out.size) if (out[i].at < out[i - 1].at) out[i] = out[i].copy(at = out[i - 1].at)
        return out
    }

    private fun gradient(kind: String, stopsJv: JV, o: JV.Obj, path: String): PaintSpec? {
        val st = stops(stopsJv, path)
        if (st.size < 2) { diag.warn(path, "few_stops", "Gradient needs 2+ colours.", null); return st.firstOrNull()?.let { PaintSpec.Solid(it.color) } }
        val center = o["center"].arr()?.list
        val cx = center?.getOrNull(0).num()?.toFloat() ?: f(o["cx"], 0.5f)
        val cy = center?.getOrNull(1).num()?.toFloat() ?: f(o["cy"], 0.5f)
        return when (kind) {
            "linear" -> {
                val from = o["from"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size == 2 }?.toFloatArray()
                val to = o["to"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size == 2 }?.toFloatArray()
                val angle = o["angle"].num()?.toFloat() ?: o["direction"].str()?.let { cssDir(it) } ?: 180f
                PaintSpec.Linear(st, angle, from, to)
            }
            // radius is relative to the box's longer side: 0.5 reaches the edge of a
            // square/circle, so a fade-to-transparent glow ends exactly at the shape edge
            "radial" -> PaintSpec.Radial(st, cx, cy, f(o["radius"] ?: o["r"], 0.5f).coerceIn(0.01f, 10f))
            else -> PaintSpec.Sweep(st, cx, cy, f(o["angle"], 0f))
        }
    }

    private fun cssDir(s: String): Float? = when (s.trim().lowercase().removePrefix("to ").trim()) {
        "top" -> 0f; "right" -> 90f; "bottom" -> 180f; "left" -> 270f
        "top right", "right top" -> 45f; "bottom right", "right bottom" -> 135f
        "bottom left", "left bottom" -> 225f; "top left", "left top" -> 315f
        else -> s.trim().removeSuffix("deg").toFloatOrNull()
    }

    // Invented-but-obvious forms from small models: "linear:[#a, #b]",
    // "linear(#a,#b)", "radial: #a, #b", "gradient #a #b"
    private fun looseGradient(s: String, path: String): PaintSpec? {
        val m = Regex("^(linear|radial|sweep|conic|gradient)\\s*[:(\\[]?\\s*(.*?)[)\\]]?\\s*$", RegexOption.IGNORE_CASE).find(s.trim()) ?: return null
        val kind = m.groupValues[1].lowercase().let { if (it == "gradient") "linear" else if (it == "conic") "sweep" else it }
        val parts = Regex("#[0-9a-fA-F]{3,8}|rgba?\\([^)]*\\)|hsla?\\([^)]*\\)|\\$[A-Za-z0-9_-]+|[A-Za-z]+")
            .findAll(m.groupValues[2]).map { it.value }.filter { it.startsWith("#") || it.startsWith("$") || it.contains('(') || Colors.NAMES.containsKey(it.lowercase()) }.toList()
        if (parts.size < 2) return null
        diag.info(path, "gradient_fixed", "Read '${s.take(40)}' as a $kind gradient - the proper form is {\"$kind\":[c1,c2]}.")
        val o = JV.Obj()
        return gradient(kind, JV.Arr(parts.mapTo(mutableListOf<JV>()) { JV.Str(it) }), o, path)
    }

    // linear-gradient(135deg, #f00 0%, #00f 100%)
    private fun cssGradient(s: String, path: String): PaintSpec? {
        val kind = when {
            s.lowercase().startsWith("radial") -> "radial"
            s.lowercase().startsWith("conic") -> "sweep"
            else -> "linear"
        }
        val inner = s.substringAfter('(').substringBeforeLast(')')
        // split on commas not inside parentheses
        val parts = ArrayList<String>()
        var depth = 0; var start = 0
        for ((i, ch) in inner.withIndex()) {
            if (ch == '(') depth++ else if (ch == ')') depth--
            else if (ch == ',' && depth == 0) { parts.add(inner.substring(start, i).trim()); start = i + 1 }
        }
        parts.add(inner.substring(start).trim())
        var angle = 180f
        val o = JV.Obj()
        val first = parts.firstOrNull() ?: return null
        val firstIsDir = first.endsWith("deg") || first.startsWith("to ") || first.startsWith("circle") || first.startsWith("ellipse") || first.startsWith("from ")
        if (firstIsDir) {
            if (kind == "linear") angle = cssDir(first) ?: 180f
            parts.removeAt(0)
        }
        o.map["angle"] = JV.Num(angle.toDouble())
        val st = JV.Arr(parts.mapTo(mutableListOf()) { JV.Str(it) })
        return gradient(kind, st, o, path)
    }

    private fun mesh(v: JV, path: String): PaintSpec? {
        val o = v.obj() ?: return null
        val pts = o["points"].arr()?.list?.mapNotNull { p ->
            val a = p.arr()?.list ?: return@mapNotNull null
            val c = color(a.getOrNull(2), path) ?: return@mapNotNull null
            MeshPoint(f(a.getOrNull(0), 0.5f), f(a.getOrNull(1), 0.5f), c)
        }?.take(8)
        val tl = color(o["tl"], path) ?: Colors.WHITE
        return PaintSpec.Mesh(tl, color(o["tr"], path) ?: tl, color(o["bl"], path) ?: tl, color(o["br"], path) ?: tl,
            pts?.takeIf { it.isNotEmpty() })
    }

    private fun material(name: String, o: JV.Obj, path: String): PaintSpec? {
        val n = name.lowercase().replace('_', '-')
        val known = MATERIALS
        val nm = if (n in known) n else {
            diag.warn(path, "unknown_material", "Unknown material '$name' - used noise.", "one of ${known.joinToString()}")
            "noise"
        }
        val colors = (o["colors"].arr()?.list?.mapIndexedNotNull { i, c -> color(c, "$path.colors[$i]") } ?: emptyList()).take(5)
        val nums = HashMap<String, Float>()
        for ((k, v) in o.map) if (k != "material" && k != "colors") v.num()?.let { nums[k] = it.toFloat() }
        o["color"]?.let { c -> color(c, path)?.let { col -> return PaintSpec.Material(nm, listOf(col) + colors, nums) } }
        return PaintSpec.Material(nm, colors, nums)
    }

    private fun stroke(v: JV, path: String): StrokeSpec? {
        return when (v) {
            is JV.Str -> paint(v, path)?.let { StrokeSpec(it, 2f, null, "round", "round", "center") }
            is JV.Num -> StrokeSpec(PaintSpec.Solid(Colors.BLACK), v.v.toFloat(), null, "round", "round", "center")
            is JV.Obj -> {
                val p = (v["paint"] ?: v["color"] ?: v["fill"])?.let { paint(it, path) } ?: PaintSpec.Solid(Colors.BLACK)
                val dash = v["dash"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.filter { it >= 0 }
                    ?.let { if (it.size % 2 == 1) it + it else it }?.takeIf { it.isNotEmpty() && it.sum() > 0 }?.toFloatArray()
                StrokeSpec(p, f(v["width"] ?: v["w"], 2f).coerceIn(0f, 10_000f), dash,
                    (v["cap"].str() ?: "round").lowercase(), (v["join"].str() ?: "round").lowercase(),
                    (v["align"].str() ?: "center").lowercase())
            }
            else -> null
        }
    }

    // ---- effects -------------------------------------------------

    fun effect(v: JV, path: String, post: Boolean): EffectSpec? {
        var o: JV.Obj
        var type: String
        when (v) {
            is JV.Str -> { type = v.v; o = JV.Obj() }
            is JV.Obj -> {
                val t = (v["type"] ?: v["name"] ?: v["effect"] ?: v["op"] ?: v["kind"]).str()
                if (t != null) { type = t; o = v }
                else if (v.map.size == 1 && v.map.values.first() is JV.Obj) {
                    type = v.map.keys.first(); o = v.map.values.first() as JV.Obj
                } else { diag.warn(path, "bad_effect", "Effect needs a 'type'.", null); return null }
            }
            else -> { diag.warn(path, "bad_effect", "Effect must be an object.", null); return null }
        }
        type = EFFECT_ALIASES[type.lowercase().replace('_', '-')] ?: type
        val allowed = if (post) POST_EFFECTS else NODE_EFFECTS
        if (type !in allowed) {
            diag.warn(path, "unknown_effect", "Unknown ${if (post) "post " else ""}effect '$type' - skipped.", "one of ${allowed.joinToString()}")
            return null
        }
        if (type == "backdrop") {
            if (++backdropCount > limits.maxBackdrops) {
                diag.warn(path, "too_many_backdrops", "Max ${limits.maxBackdrops} backdrop effects per scene - skipped.")
                return null
            }
        }
        val nums = HashMap<String, Float>()
        val cols = HashMap<String, Int>()
        val flags = HashMap<String, String>()
        var list: List<Int> = emptyList()
        for ((k, value) in o.map) {
            if (k == "type" || k == "name" || k == "effect" || k == "op" || k == "kind") continue
            when {
                k == "colors" -> list = value.arr()?.list?.mapIndexedNotNull { i, c -> color(c, "$path.colors[$i]") }?.take(5) ?: emptyList()
                value is JV.Num -> nums[EFFECT_PARAM_ALIASES[k] ?: k] = value.v.toFloat()
                value is JV.Bool -> flags[k] = value.v.toString()
                value is JV.Str -> {
                    val num = value.num()
                    if (num != null) nums[EFFECT_PARAM_ALIASES[k] ?: k] = num.toFloat()
                    else if (k in COLOR_KEYS) color(value, "$path.$k")?.let { cols[k] = it }
                    else flags[k] = value.v
                }
                value is JV.Arr && k == "offset" -> {
                    nums["dx"] = f(value.list.getOrNull(0), 0f); nums["dy"] = f(value.list.getOrNull(1), 0f)
                }
                else -> {}
            }
        }
        // clamp the expensive ones
        nums["blur"]?.let { nums["blur"] = it.coerceIn(0f, 500f) }
        nums["radius"]?.let { nums["radius"] = it.coerceIn(0f, 500f) }
        return EffectSpec(type, nums, cols, list, flags)
    }

    // [{"effects":[a,b]}] / {"effects":[...]} / single object -> flat list
    private fun flattenEffects(v: JV?): List<JV> {
        val out = ArrayList<JV>()
        fun add(e: JV) {
            val inner = (e as? JV.Obj)?.get("effects")
            if (inner != null && (e as JV.Obj).map.size == 1) { if (inner is JV.Arr) inner.list.forEach { add(it) } else add(inner) }
            else out.add(e)
        }
        when (v) {
            null, JV.Null -> {}
            is JV.Arr -> v.list.forEach { add(it) }
            else -> add(v)
        }
        return out
    }

    // ---- nodes ---------------------------------------------------

    private fun withStyle(o: JV.Obj, path: String): JV.Obj {
        val s = o["style"] ?: return o
        val names = when (s) {
            is JV.Str -> listOf(s.v)
            is JV.Arr -> s.list.mapNotNull { it.str() }
            else -> emptyList()
        }
        if (names.isEmpty()) return o
        val merged = JV.Obj()
        for (n in names) {
            val st = styles[n] ?: styles[n.removePrefix(".")]
            if (st == null) { diag.warn(path, "unknown_style", "Style '$n' not defined.", "define it in \"styles\""); continue }
            st.map.forEach { (k, v) -> merged.map[k] = v.deepCopy() }
        }
        o.map.forEach { (k, v) -> if (k != "style") merged.map[k] = v }
        return merged
    }

    fun node(v: JV, path: String, depth: Int): Node? {
        val raw = v as? JV.Obj ?: return null
        if (depth > limits.maxDepth) { diag.error(path, "too_deep", "Groups nested deeper than ${limits.maxDepth}.", null); return null }
        if (++nodeCount > limits.maxNodes) {
            if (nodeCount == limits.maxNodes + 1) diag.error(path, "too_many_nodes", "More than ${limits.maxNodes} nodes - the rest were dropped.", null)
            return null
        }
        val o = withStyle(raw, path)
        val type = o["type"].str() ?: "rect"
        val n: Node = when (type) {
            "group" -> GroupNode().also { g -> group(g, o, path, depth) }
            "rect" -> RectNode().also { it.radius = radius(o["radius"]) }
            "ellipse" -> EllipseNode()
            "line" -> LineNode().also { ln ->
                ln.points = if (o.map.containsKey("x1")) listOf(floatArrayOf(f(o["x1"], 0f), f(o["y1"], 0f)), floatArrayOf(f(o["x2"], 0f), f(o["y2"], 0f)))
                else points(o["points"], "$path.points")
            }
            "polyline" -> PolyNode(false).also { it.points = points(o["points"], "$path.points") }
            "polygon" -> PolyNode(true).also { it.points = points(o["points"], "$path.points") }
            "path" -> PathNode().also { p ->
                val d = o["d"].str() ?: ""
                p.cmds = try { PathData.parse(d, limits.maxPathCmds) } catch (e: PathData.PathError) {
                    diag.warn("$path.d", "bad_path", "Path data error: ${e.message} - path skipped.", "use SVG path syntax: M x y L x y ... Z")
                    emptyList()
                }
                p.viewBox = o["viewBox"].let { vb ->
                    val nums = when (vb) {
                        is JV.Arr -> vb.list.mapNotNull { it.num()?.toFloat() }
                        is JV.Str -> vb.v.split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
                        else -> emptyList()
                    }
                    if (nums.size == 4 && nums[2] > 0 && nums[3] > 0) nums.toFloatArray() else null
                }
                p.evenOdd = (o["fillRule"] ?: o["fill-rule"]).str()?.lowercase() == "evenodd"
            }
            "shape" -> ShapeNode().also { s ->
                s.shape = (o["shape"].str() ?: "star").lowercase()
                if (s.shape !in baby.bot.draw.path.Shapes.NAMES) {
                    diag.warn("$path.shape", "unknown_shape", "Unknown shape '${s.shape}' - drew an ellipse.", "one of ${baby.bot.draw.path.Shapes.NAMES.joinToString()}")
                }
                val p = HashMap<String, Float>()
                val fl = HashMap<String, String>()
                for (k in listOf("points", "inner", "sides", "rotate_shape", "head", "shaft", "radius", "wobble", "depth", "thickness", "amplitude", "frequency", "phase")) {
                    o[k]?.num()?.let { p[if (k == "rotate_shape") "rotate" else k] = it.toFloat() }
                }
                for (k in listOf("dir", "tail")) o[k].str()?.let { fl[k] = it.lowercase() }
                s.params = p; s.flags = fl
            }
            "text" -> TextNode().also { t -> text(t, o, path) }
            "image" -> ImageNode().also { im ->
                if (++imageCount > limits.maxImages) diag.warn(path, "too_many_images", "More than ${limits.maxImages} images - extra ones ignored.")
                im.src = o["src"].str() ?: ""
                if (im.src.isEmpty()) diag.warn(path, "no_src", "Image without 'src'.", "use \"attachment:0\", \"generated:last\" or \"drawing:<id>\"")
                im.fit = (o["fit"].str() ?: "cover").lowercase()
                o["focus"].arr()?.list?.let { im.focusX = f(it.getOrNull(0), 0.5f).coerceIn(0f, 1f); im.focusY = f(it.getOrNull(1), 0.5f).coerceIn(0f, 1f) }
                im.radius = radius(o["radius"])
            }
            "chart" -> ChartNode().also { it.spec = o }
            "particles" -> ParticlesNode().also { it.spec = o }
            "scene3d" -> Scene3DNode().also { it.spec = o }
            else -> RectNode()
        }
        n.id = o["id"].str() ?: "n$nodeCount"
        n.path = path
        common(n, o, path, depth)
        return n
    }

    private fun common(n: Node, o: JV.Obj, path: String, depth: Int) {
        // a chart's "x"/"y" objects are axis settings, not positions
        if (!(n is ChartNode && o["x"] is JV.Obj)) n.x = len(o["x"], "$path.x")
        if (!(n is ChartNode && o["y"] is JV.Obj)) n.y = len(o["y"], "$path.y")
        n.w = len(o["w"], "$path.w"); n.h = len(o["h"], "$path.h")
        // "anchor":{"image":"photo","face":0,"place":"above-face"} or "anchor":"above-face"
        val anchorJ = o["anchor"]
        val placeS = o["place"].str() ?: anchorJ.obj()?.get("place").str() ?: (if (n !is TextNode) anchorJ.str() else null)?.takeIf { faceAnchor(it) != null }
        placeS?.let { p ->
            val fa = faceAnchor(p)
            if (fa != null) {
                n.faceAnchor = fa
                anchorJ.obj()?.let { a -> n.anchorImage = a["image"].str(); n.anchorFace = a["face"].num()?.toInt()?.coerceIn(0, 20) ?: 0 }
            } else n.place = Anchor.parse(p) ?: run { diag.warn("$path.place", "bad_place", "Unknown place '$p'.", "top-left, top-center, center, bottom-right, above-face, below-face, ..."); null }
        }
        if (n is TextNode && anchorJ.str() != null && faceAnchor(anchorJ.str()!!) != null) n.faceAnchor = faceAnchor(anchorJ.str()!!)
        n.margin = edges(o["margin"], "$path.margin")
        // a full-size 3D scene with "place" got the default margin: a dark frame
        // around a shrunk render. Full size means the whole canvas.
        if (n is Scene3DNode && n.place != null && o["margin"] == null &&
            o["w"].str()?.trim() == "100%" && o["h"].str()?.trim() == "100%") n.place = null
        n.dx = f(o["dx"], 0f); n.dy = f(o["dy"], 0f)
        n.rotate = f(o["rotate"], 0f)
        when (val sc = o["scale"]) {
            is JV.Arr -> { n.scaleX = f(sc.list.getOrNull(0), 1f); n.scaleY = f(sc.list.getOrNull(1), n.scaleX) }
            null -> {}
            else -> { val s = f(sc, 1f); n.scaleX = s; n.scaleY = s }
        }
        o["flip"].str()?.lowercase()?.let { fl ->
            if ('h' in fl || fl == "x") n.scaleX = -n.scaleX
            if ('v' in fl || fl == "y") n.scaleY = -n.scaleY
        }
        o["origin"].arr()?.list?.let { n.originX = f(it.getOrNull(0), 0.5f); n.originY = f(it.getOrNull(1), 0.5f) }
        o["matrix"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size == 6 }?.let { n.matrix = it.toFloatArray() }
        n.opacity = f(o["opacity"], 1f).let { if (it > 1f && it <= 100f) it / 100f else it }.coerceIn(0f, 1f)
        n.blend = o["blend"].str()?.lowercase()?.let { b ->
            val k = b.replace('_', '-').replace(" ", "-")
            if (k in BLENDS) k else { diag.warn("$path.blend", "bad_blend", "Unknown blend '$b'.", BLENDS.joinToString()); null }
        }
        if (n !is TextNode || n.fill == null) {
            o["fill"]?.let { fv -> n.fill = paint(fv, "$path.fill") }
        }
        o["stroke"]?.let { sv -> n.stroke = stroke(sv, "$path.stroke") }
        n.effects = flattenEffects(o["effects"]).mapIndexedNotNull { i, ev -> effect(ev, "$path.effects[$i]", false) }
        if (n.effects.size > limits.maxEffectsPerNode) {
            diag.warn("$path.effects", "too_many_effects", "Max ${limits.maxEffectsPerNode} effects per node - extra dropped.")
            n.effects = n.effects.take(limits.maxEffectsPerNode)
        }
        o["mask"]?.let { m -> n.mask = node(m, "$path.mask", depth + 1) }
        n.visible = o["visible"].bool() ?: (o["hidden"].bool()?.not() ?: true)
        n.grow = f(o["grow"], 0f).coerceAtLeast(0f)
        n.basis = len(o["basis"], "$path.basis")
        n.shade = o["shade"].bool() ?: false
        if (n.shade) {
            val l = light ?: Light2D(-0.6f, -0.8f, Colors.WHITE, 0.6f)
            if (light == null) light = l
            // the cast shadow falls away from the light
            if (n.effects.none { it.type == "shadow" } && n.effects.size < limits.maxEffectsPerNode)
                n.effects = n.effects + EffectSpec("shadow", mapOf("dx" to -l.dx * 14f, "dy" to -l.dy * 14f, "blur" to 16f), mapOf("color" to Colors.withAlpha(Colors.BLACK, 0.35f * l.strength / 0.6f)), emptyList(), emptyMap())
        }
    }

    private fun faceAnchor(s: String): String? = when (s.trim().lowercase().replace('_', '-').replace(' ', '-')) {
        "above-face", "above-head", "over-head", "over-face", "top-of-head" -> "above-face"
        "below-face", "under-face", "below-head", "under-chin", "below-chin" -> "below-face"
        "on-forehead", "forehead" -> "on-forehead"
        "face-center", "on-face", "face" -> "face-center"
        "left-of-face", "face-left" -> "left-of-face"
        "right-of-face", "face-right" -> "right-of-face"
        else -> null
    }

    private fun group(g: GroupNode, o: JV.Obj, path: String, depth: Int) {
        g.layout = o["layout"].str()?.lowercase()?.let { l ->
            when (l) {
                "row", "horizontal", "hstack", "row-reverse" -> "row"
                "column", "col", "vertical", "vstack", "column-reverse" -> "column"
                "stack", "overlay", "z", "zstack" -> "stack"
                "grid" -> "grid"
                "none", "absolute", "free" -> null
                else -> { diag.warn("$path.layout", "bad_layout", "Unknown layout '$l'.", "row, column, stack or grid"); null }
            }
        }
        g.gap = f(o["gap"], 0f)
        g.gapCross = o["rowGap"]?.num()?.toFloat() ?: o["gapCross"]?.num()?.toFloat()
        g.padding = edges(o["padding"], "$path.padding") ?: Edges.ZERO
        g.align = (o["align"].str() ?: "start").lowercase().let { normAlign(it) }
        g.justify = (o["justify"].str() ?: "start").lowercase().let { normJustify(it) }
        g.wrap = o["wrap"].bool() ?: false
        when (val c = o["columns"]) {
            is JV.Num -> g.columnCount = c.v.toInt().coerceIn(1, 64)
            is JV.Arr -> { g.columns = c.list.mapIndexedNotNull { i, x -> len(x, "$path.columns[$i]") }; g.columnCount = g.columns!!.size }
            else -> {}
        }
        if (g.layout == "grid" && g.columnCount == 0) g.columnCount = 2
        g.clip = o["clip"].bool() ?: false
        g.radius = radius(o["radius"])
        o["children"].arr()?.list?.forEachIndexed { i, c -> node(c, "$path.children[$i]", depth + 1)?.let { g.children.add(it) } }
    }

    private fun normAlign(s: String) = when (s) {
        "start", "left", "top", "flex-start" -> "start"
        "center", "centre", "middle" -> "center"
        "end", "right", "bottom", "flex-end" -> "end"
        "stretch", "fill" -> "stretch"
        else -> "start"
    }

    private fun normJustify(s: String) = when (s) {
        "start", "left", "top", "flex-start" -> "start"
        "center", "centre", "middle" -> "center"
        "end", "right", "bottom", "flex-end" -> "end"
        "space-between", "between" -> "space-between"
        "space-around", "around" -> "space-around"
        "space-evenly", "evenly" -> "space-evenly"
        else -> "start"
    }

    private fun text(t: TextNode, o: JV.Obj, path: String) {
        t.text = (o["text"].str() ?: "").let {
            if (it.length > limits.maxTextChars) {
                diag.warn("$path.text", "text_too_long", "Text longer than ${limits.maxTextChars} chars - cut.")
                it.take(limits.maxTextChars)
            } else it
        }
        t.font = (o["font"].str() ?: defaultFont).lowercase().trim()
        t.weight = weight(o["weight"]) ?: if (o["bold"].bool() == true) 700 else 400
        t.italic = o["italic"].bool() ?: (o["fontStyle"].str()?.lowercase() == "italic")
        t.size = o["size"].num()?.toFloat()?.coerceIn(1f, 5000f)
        t.fit = o["fit"].bool() ?: false
        if (t.size == null && o["size"] != null && !t.fit) {
            // "150%", "huge", "big"... - make it as big as fits instead of guessing
            diag.info("$path.size", "size_fit", "Size '${o["size"].str()}' isn't a number - text fitted to the available width instead.")
            t.fit = true
            if (o["maxLines"] == null) t.maxLines = 2
        }
        t.minSize = f(o["minSize"], 8f).coerceIn(1f, 5000f)
        t.maxSize = f(o["maxSize"], t.size ?: 400f).coerceIn(t.minSize, 5000f)
        if (t.size == null && !t.fit) t.size = 48f.also { if (o["h"] == null) diag.info(path, "default_size", "No size - used 48.") }
        t.align = when (o["align"].str()?.lowercase()) {
            "center", "centre", "middle" -> "center"; "right", "end" -> "right"; "justify" -> "justify"; else -> "left"
        }
        t.valign = when (o["valign"].str()?.lowercase()) {
            "middle", "center", "centre" -> "middle"; "bottom", "end" -> "bottom"; else -> "top"
        }
        t.lineHeight = f(o["lineHeight"], 1.2f).let { if (it > 4f) it / (t.size ?: 48f) else it }.coerceIn(0.5f, 4f)
        t.letterSpacing = f(o["letterSpacing"], 0f).let { if (kotlin.math.abs(it) > 1f) it / (t.size ?: 48f) else it }.coerceIn(-0.5f, 2f)
        t.maxLines = o["maxLines"].num()?.toInt()?.coerceIn(0, 500) ?: 0
        t.case = o["case"].str()?.lowercase()?.let { when (it) { "upper", "uppercase" -> "upper"; "lower", "lowercase" -> "lower"; "title", "capitalize" -> "title"; else -> null } }
        t.wrap = o["wrap"].bool() ?: true
        o["spans"].arr()?.let { arr ->
            t.spans = arr.list.mapIndexedNotNull { i, s ->
                val so = s as? JV.Obj ?: (s.str()?.let { str -> JV.Obj(linkedMapOf("text" to JV.Str(str))) }) ?: return@mapIndexedNotNull null
                val sp = "$path.spans[$i]"
                val sz = so["size"].num()?.toFloat()
                val scale = so["scale"].num()?.toFloat() ?: sz?.let { it / (t.size ?: t.maxSize.coerceAtMost(200f)) }
                Span(so["text"].str() ?: "", (so["fill"] ?: so["color"])?.let { color(it, sp) }, weight(so["weight"]) ?: if (so["bold"].bool() == true) 700 else null,
                    so["italic"].bool(), scale?.coerceIn(0.1f, 10f), so["underline"].bool() ?: false, so["strike"].bool() ?: false,
                    so["font"].str()?.lowercase())
            }
            if (t.text.isEmpty()) t.text = t.spans!!.joinToString("") { it.text }
        }
        o["onPath"].str()?.let { d ->
            t.onPath = try { PathData.parse(d, limits.maxPathCmds) } catch (e: PathData.PathError) {
                diag.warn("$path.onPath", "bad_path", "onPath error: ${e.message}", null); null
            }
            t.pathOffset = f(o["pathOffset"], 0.5f).coerceIn(0f, 1f)
        }
        o["at"].arr()?.list?.let { if (it.size >= 2) t.at = floatArrayOf(f(it[0], 0f), f(it[1], 0f)) }
        t.anchor = when (o["anchor"].str()?.lowercase()) { "middle", "center" -> "middle"; "end", "right" -> "end"; else -> "start" }
        // text paint
        val fv = o["fill"]
        t.fill = if (fv != null) paint(fv, "$path.fill") else PaintSpec.Solid(Colors.BLACK)
        if (t.text.isBlank()) diag.info(path, "empty_text", "Text node with no text.")
    }

    companion object {
        val BLENDS = setOf("normal", "multiply", "screen", "overlay", "darken", "lighten", "color-dodge", "color-burn",
            "hard-light", "soft-light", "difference", "exclusion", "hue", "saturation", "color", "luminosity", "plus", "add")

        val NODE_EFFECTS = setOf("shadow", "innerShadow", "glow", "blur", "outline", "adjust", "tint", "duotone",
            "gradientMap", "pixelate", "noise", "backdrop")

        val POST_EFFECTS = setOf("grain", "vignette", "chromatic", "bloom", "halftone", "scanlines", "sharpen",
            "adjust", "duotone", "gradientMap", "tint", "pixelate", "noise", "blur")

        val MATERIALS = listOf("noise", "fbm", "clouds", "marble", "wood", "brushed-metal", "stars", "plasma", "water",
            "voronoi", "paper", "stripes", "dots", "checker", "grid", "fog", "mist", "haze", "rain-glass", "frost", "snow-ground")

        private val COLOR_KEYS = setOf("color", "colour", "from", "to", "light", "dark", "shadow", "highlight")

        val EFFECT_ALIASES = mapOf(
            "drop-shadow" to "shadow", "dropshadow" to "shadow", "box-shadow" to "shadow", "text-shadow" to "shadow", "shadow" to "shadow",
            "inner-shadow" to "innerShadow", "innershadow" to "innerShadow", "inset-shadow" to "innerShadow",
            "glow" to "glow", "outer-glow" to "glow", "outerglow" to "glow", "neon" to "glow",
            "blur" to "blur", "gaussian-blur" to "blur", "gaussianblur" to "blur",
            "outline" to "outline", "stroke" to "outline", "border" to "outline",
            "adjust" to "adjust", "color-adjust" to "adjust", "filter" to "adjust", "levels" to "adjust",
            "tint" to "tint", "colorize" to "tint", "duotone" to "duotone", "gradient-map" to "gradientMap", "gradientmap" to "gradientMap",
            "pixelate" to "pixelate", "mosaic" to "pixelate", "noise" to "noise",
            "backdrop" to "backdrop", "backdrop-blur" to "backdrop", "backdropblur" to "backdrop", "frosted" to "backdrop", "glass" to "backdrop",
            "grain" to "grain", "film-grain" to "grain", "vignette" to "vignette", "chromatic" to "chromatic",
            "chromatic-aberration" to "chromatic", "rgb-split" to "chromatic", "bloom" to "bloom", "halftone" to "halftone",
            "scanlines" to "scanlines", "sharpen" to "sharpen"
        )

        private val EFFECT_PARAM_ALIASES = mapOf(
            "x" to "dx", "y" to "dy", "offsetX" to "dx", "offsetY" to "dy", "offset-x" to "dx", "offset-y" to "dy",
            "radius" to "radius", "size" to "size", "intensity" to "amount", "strength" to "strength"
        )
    }
}

data class Limits(
    val maxNodes: Int = 2000,
    val maxDepth: Int = 32,
    val maxPathCmds: Int = 20_000,
    val maxTextChars: Int = 5000,
    val maxEffectsPerNode: Int = 8,
    val maxImages: Int = 8,
    val maxBackdrops: Int = 4,
    val maxSide: Int = 8192,
    val maxPixels: Long = 7680L * 4320L,
    val maxJsonChars: Int = 256 * 1024
)
