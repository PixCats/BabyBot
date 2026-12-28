package baby.bot.draw.core

import baby.bot.draw.path.Shapes

// ============================================================
// Normalizer: raw model JSON -> CANONICAL scene JSON.
//
// The canonical form is what gets stored and edited. It only uses
// our own key names, every node has a type and a unique id, and the
// sloppy-but-obvious things models write are translated:
//   width/height -> w/h, cx/cy/r -> box, color -> fill,
//   fontSize -> size, "circle" -> ellipse, "label" -> text, ...
// Each translation is an INFO diagnostic (cheap, but visible).
// ============================================================

object Normalizer {

    private val NODE_KEY_ALIASES = mapOf(
        "width" to "w", "height" to "h", "left" to "x", "top" to "y",
        "fontSize" to "size", "font_size" to "size", "font-size" to "size", "textSize" to "size",
        "fontFamily" to "font", "font-family" to "font", "family" to "font", "typeface" to "font",
        "fontWeight" to "weight", "font-weight" to "weight",
        "fontStyle" to "fontStyle", "font-style" to "fontStyle",
        "textAlign" to "align", "text-align" to "align", "horizontalAlign" to "align",
        "verticalAlign" to "valign", "vertical-align" to "valign", "textVAlign" to "valign",
        "lineSpacing" to "lineHeight", "line-height" to "lineHeight", "line_height" to "lineHeight",
        "letter-spacing" to "letterSpacing", "tracking" to "letterSpacing",
        "textTransform" to "case", "text-transform" to "case",
        "rotation" to "rotate", "angle_deg" to "rotate",
        "alpha" to "opacity",
        "blendMode" to "blend", "mix-blend-mode" to "blend", "mixBlendMode" to "blend",
        "cornerRadius" to "radius", "borderRadius" to "radius", "border-radius" to "radius", "corner" to "radius",
        "position" to "place", "placement" to "place",
        "items" to "children", "elements" to "children", "nodes" to "children", "layers" to "children",
        "filters" to "effects", "effect" to "effects",
        "href" to "src", "url" to "src", "image" to "src",
        "flex" to "grow", "flexGrow" to "grow", "flex-grow" to "grow",
        "alignItems" to "align", "align-items" to "align",
        "justifyContent" to "justify", "justify-content" to "justify",
        "flexDirection" to "layout", "direction" to "layout",
        "flexWrap" to "wrap"
    )

    private val TYPE_ALIASES = mapOf(
        "circle" to "ellipse", "oval" to "ellipse",
        "rectangle" to "rect", "square" to "rect", "box" to "rect", "roundrect" to "rect", "rounded-rect" to "rect", "rrect" to "rect",
        "label" to "text", "title" to "text", "heading" to "text", "paragraph" to "text", "caption" to "text", "txt" to "text", "textbox" to "text",
        "img" to "image", "picture" to "image", "photo" to "image", "bitmap" to "image",
        "container" to "group", "frame" to "group", "layer" to "group", "g" to "group", "div" to "group", "flex" to "group",
        "graph" to "chart", "plot" to "chart",
        "lines" to "polyline", "poly" to "polygon"
    )

    fun normalize(raw: JV.Obj, diag: Diagnostics): JV.Obj {
        var top = raw.deepCopy() as JV.Obj

        // a bare 3D scene at the top level -> one full-canvas scene3d node
        (top["scene3d"] as? JV.Obj)?.let { s3 ->
            if (!top.map.containsKey("nodes")) {
                top.map.remove("scene3d")
                val node = s3.deepCopy() as JV.Obj
                node.map["type"] = JV.Str("scene3d")
                if (!node.map.containsKey("w")) node.map["w"] = JV.Str("100%")
                if (!node.map.containsKey("h")) node.map["h"] = JV.Str("100%")
                top.map["nodes"] = JV.Arr(mutableListOf(node))
                diag.info("scene3d", "wrapped3d", "Top-level 'scene3d' placed as a full-canvas node.")
            }
        }
        if (!top.map.containsKey("nodes") && (top.map.containsKey("camera") || (top["objects"].arr()?.list?.any { o -> (o as? JV.Obj)?.let { it.map.containsKey("gen") || it.map.containsKey("shape") || it.map.containsKey("generator") } == true } == true))) {
            val node = JV.Obj()
            for (k in listOf("camera", "world", "lights", "objects", "particles", "render", "preset", "seed")) top.map.remove(k)?.let { node.map[k] = it }
            node.map["type"] = JV.Str("scene3d"); node.map["w"] = JV.Str("100%"); node.map["h"] = JV.Str("100%")
            top.map["nodes"] = JV.Arr(mutableListOf(node))
            diag.info("", "wrapped3d", "Read the top level as a 3D scene (camera/objects) - placed as a full-canvas scene3d node.")
        }
        // {"scene": {...}} wrappers
        (top["scene"] as? JV.Obj)?.let { inner ->
            if (!top.map.containsKey("nodes")) { top = inner; diag.info("", "unwrapped", "Unwrapped 'scene' object.") }
        }
        // a single node at the top level
        if (top.map.containsKey("type") && !top.map.containsKey("nodes") && !top.map.containsKey("canvas")) {
            diag.info("", "wrapped_node", "Top level looked like one node - wrapped it in 'nodes'.")
            top = JV.Obj(linkedMapOf("nodes" to JV.Arr(mutableListOf(top))))
        }
        // alternative names for the node list
        if (!top.map.containsKey("nodes")) {
            val k = listOf("children", "elements", "layers", "items", "shapes", "objects").firstOrNull { top.map.containsKey(it) }
            if (k != null) {
                top.map["nodes"] = top.map.remove(k)!!
                diag.info(k, "renamed", "'$k' read as 'nodes'.")
            }
        }

        // canvas
        val canvas = (top["canvas"] as? JV.Obj) ?: JV.Obj()
        for ((src, dst) in listOf("width" to "w", "height" to "h", "background" to "bg", "backgroundColor" to "bg",
                "background-color" to "bg", "color" to "bg", "fill" to "bg", "aspectRatio" to "aspect", "ratio" to "aspect")) {
            canvas.map.remove(src)?.let { if (!canvas.map.containsKey(dst)) canvas.map[dst] = it }
        }
        // top-level width/height/background are common too
        for ((src, dst) in listOf("width" to "w", "height" to "h", "w" to "w", "h" to "h", "background" to "bg", "bg" to "bg",
                "backgroundColor" to "bg", "aspect" to "aspect", "safe" to "safe")) {
            top.map.remove(src)?.let { if (!canvas.map.containsKey(dst)) canvas.map[dst] = it }
        }
        top.map["canvas"] = canvas
        if (!top.map.containsKey("v")) top.map["v"] = JV.Num(1.0)

        val nodes = when (val n = top["nodes"]) {
            is JV.Arr -> n
            is JV.Obj -> JV.Arr(mutableListOf(n)).also { diag.info("nodes", "wrapped", "'nodes' was a single object - wrapped in a list.") }
            null -> JV.Arr().also { diag.warn("nodes", "no_nodes", "Scene has no 'nodes'.", "add \"nodes\": [ ... ]") }
            else -> JV.Arr().also { diag.error("nodes", "bad_nodes", "'nodes' must be a list.", null) }
        }
        top.map["nodes"] = nodes

        // explicit ids are collected first so auto ids ("n7") never collide
        // with an id the model chose for a later node
        val explicit = HashSet<String>()
        fun collect(a: JV.Arr) {
            a.list.forEach { n ->
                (n as? JV.Obj)?.let { o ->
                    o["id"].str()?.let { explicit.add(it) }
                    (o["children"] ?: o["items"] ?: o["elements"] ?: o["nodes"])?.arr()?.let { collect(it) }
                }
            }
        }
        collect(nodes)
        val ids = HashSet<String>()
        var counter = 0
        fun freshId(): String {
            while (true) {
                counter++
                val c = "n$counter"
                if (c !in ids && c !in explicit) return c
            }
        }

        fun normNode(n: JV, path: String): JV? {
            val o = n as? JV.Obj ?: run {
                if (n is JV.Str) {
                    diag.warn(path, "string_node", "A plain string \"${n.v.take(30)}\" in a node list - turned into a text node (remove it if it was a typo).")
                    // through the normal path so it gets a real, editable id
                    return normNode(JV.Obj(linkedMapOf("type" to JV.Str("text"), "text" to n)), path)
                }
                diag.warn(path, "bad_node", "Node is not an object - skipped.")
                return null
            }
            // particles / scene3d keep their own vocabulary (only type + id are normalised)
            val rawType = o["type"].str()?.trim()?.lowercase()?.replace('_', '-')
            val special = when {
                rawType == null -> null
                rawType in setOf("particles", "particle", "particle-system", "weather", "emitter") -> "particles"
                rawType in setOf("scene3d", "scene-3d", "3d", "render3d", "world3d", "three") -> "scene3d"
                baby.bot.draw.registry.Presets.get("particles", rawType) != null -> { o.map["preset"] = JV.Str(rawType); "particles" }
                else -> null
            }
            if (special != null) {
                o.map["type"] = JV.Str(special)
                if (special == "particles") {
                    // a top-level colour means the particle colour
                    (o.map.remove("color") ?: o.map.remove("colour"))?.let { col ->
                        val ap = (o["appearance"] as? JV.Obj) ?: JV.Obj().also { o.map["appearance"] = it }
                        if (!ap.map.containsKey("color")) ap.map["color"] = col
                    }
                    for ((a, b) in listOf("width" to "w", "height" to "h")) o.map.remove(a)?.let { if (!o.map.containsKey(b)) o.map[b] = it }
                }
                var sid = o["id"].str()?.trim()?.takeIf { it.isNotEmpty() }
                if (sid != null && !ids.add(sid)) { val nid = freshId(); ids.add(nid); sid = nid }
                if (sid == null) { sid = freshId(); ids.add(sid) }
                o.map["id"] = JV.Str(sid)
                return o
            }
            // key aliases
            for ((src, dst) in NODE_KEY_ALIASES) {
                if (o.map.containsKey(src) && !o.map.containsKey(dst)) {
                    o.map[dst] = o.map.remove(src)!!
                }
            }
            // type
            var type = o["type"].str()?.trim()?.lowercase()?.replace('_', '-')
            if (type == null) {
                type = when {
                    o.map.containsKey("text") || o.map.containsKey("spans") -> "text"
                    o.map.containsKey("children") -> "group"
                    o.map.containsKey("d") -> "path"
                    o.map.containsKey("points") -> "polygon"
                    o.map.containsKey("src") -> "image"
                    o.map.containsKey("shape") -> "shape"
                    o.map.containsKey("kind") && o.map.containsKey("data") -> "chart"
                    o.map.containsKey("x1") -> "line"
                    else -> "rect"
                }
                diag.info(path, "type_guessed", "No 'type' - treated as $type.")
            }
            val wasCircle = type == "circle"
            TYPE_ALIASES[type]?.let { type = it }
            if (type == "row" || type == "column" || type == "stack" || type == "grid" || type == "hstack" || type == "vstack") {
                val lay = when (type) { "hstack" -> "row"; "vstack" -> "column"; else -> type }
                if (!o.map.containsKey("layout")) o.map["layout"] = JV.Str(lay!!)
                type = "group"
            }
            // "polygon" with points is a point list; without points it's the regular-polygon preset
            if (type in Shapes.NAMES && !(type == "polygon" && o.map.containsKey("points"))) {
                if (!o.map.containsKey("shape")) o.map["shape"] = JV.Str(type!!)
                type = "shape"
            }
            if (type !in KNOWN_TYPES) {
                diag.warn(path, "unknown_type", "Unknown type '$type' - drawn as a rect.", "use one of ${KNOWN_TYPES.joinToString()}")
                type = "rect"
            }
            o.map["type"] = JV.Str(type!!)

            // text content aliases
            if (type == "text" && !o.map.containsKey("text")) {
                val k = listOf("content", "value", "string", "label").firstOrNull { o.map.containsKey(it) }
                if (k != null) o.map["text"] = o.map.remove(k)!!
            }
            // colour -> fill
            if (!o.map.containsKey("fill")) {
                val k = listOf("color", "colour", "background", "backgroundColor", "bg").firstOrNull { o.map.containsKey(it) }
                if (k != null) o.map["fill"] = o.map.remove(k)!!
            }
            // stroke width shorthands
            val sw = o.map.remove("strokeWidth") ?: o.map.remove("stroke-width") ?: o.map.remove("lineWidth") ?: o.map.remove("borderWidth")
            val sc = o.map.remove("strokeColor") ?: o.map.remove("stroke-color") ?: o.map.remove("borderColor")
            if (sw != null || sc != null) {
                val st = o["stroke"]
                val so = when (st) {
                    is JV.Obj -> st
                    null -> JV.Obj()
                    else -> JV.Obj(linkedMapOf("paint" to st))
                }
                if (sw != null && !so.map.containsKey("width")) so.map["width"] = sw
                if (sc != null && !so.map.containsKey("paint")) so.map["paint"] = sc
                if (!so.map.containsKey("paint") && type != "text") so.map["paint"] = JV.Str("#000000")
                o.map["stroke"] = so
            }
            // circle/ellipse centre forms -> box
            val cxv = o["cx"].num(); val cyv = o["cy"].num()
            val r = o["r"].num() ?: o["radius"].num()?.takeIf { type == "ellipse" }
            val rx = o["rx"].num()?.takeIf { type == "ellipse" } ?: r
            val ry = o["ry"].num()?.takeIf { type == "ellipse" } ?: r
            if (type == "ellipse" && (cxv != null || cyv != null) && rx != null && ry != null) {
                o.map["x"] = JV.Num((cxv ?: rx) - rx); o.map["y"] = JV.Num((cyv ?: ry) - ry)
                o.map["w"] = JV.Num(rx * 2); o.map["h"] = JV.Num(ry * 2)
                listOf("cx", "cy", "r", "rx", "ry", "radius").forEach { o.map.remove(it) }
            } else if (type == "ellipse" && r != null && !o.map.containsKey("w")) {
                o.map["w"] = JV.Num(r * 2); o.map["h"] = JV.Num(r * 2)
                o.map.remove("r"); if (o["radius"] != null) o.map.remove("radius")
            } else if (wasCircle && o.map.containsKey("w") && !o.map.containsKey("h")) {
                o.map["h"] = o.map["w"]!!
            }
            // centre + width and height (models write this a lot): without this the shape lands in the top left corner
            if ((o["cx"] != null || o["cy"] != null) && type !in setOf("group", "path", "line", "polyline", "polygon")) {
                val w = o["w"].num(); val h = o["h"].num()
                if (w != null && cxv != null && o["x"] == null) { o.map["x"] = JV.Num(cxv - w / 2); o.map.remove("cx") }
                if (h != null && cyv != null && o["y"] == null) { o.map["y"] = JV.Num(cyv - h / 2); o.map.remove("cy") }
            }
            // id
            var id = o["id"].str()?.trim()?.takeIf { it.isNotEmpty() }
            if (id != null && !ids.add(id)) {
                val nid = freshId(); ids.add(nid)
                diag.warn(path, "duplicate_id", "id '$id' used twice - renamed to '$nid'.")
                id = nid
            }
            if (id == null) { id = freshId(); ids.add(id) }
            o.map["id"] = JV.Str(id)

            // children
            if (type == "group") {
                val ch = o["children"]
                val list = when (ch) {
                    is JV.Arr -> ch
                    is JV.Obj -> JV.Arr(mutableListOf(ch))
                    else -> JV.Arr()
                }
                val out = JV.Arr()
                list.list.forEachIndexed { i, c -> normNode(c, "$path.children[$i]")?.let { out.list.add(it) } }
                o.map["children"] = out
            }
            // mask
            (o["mask"] as? JV.Obj)?.let { m -> normNode(m, "$path.mask")?.let { o.map["mask"] = it } }
            return o
        }

        val out = JV.Arr()
        nodes.list.forEachIndexed { i, n -> normNode(n, "nodes[$i]")?.let { out.list.add(it) } }
        top.map["nodes"] = out
        return top
    }

    val KNOWN_TYPES = setOf("group", "rect", "ellipse", "line", "polyline", "polygon", "path", "shape", "text", "image", "chart", "particles", "scene3d")
}
