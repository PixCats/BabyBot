package baby.bot.draw.report

import baby.bot.draw.core.Box
import baby.bot.draw.core.Colors
import baby.bot.draw.core.Node
import baby.bot.draw.core.PaintSpec
import baby.bot.draw.core.Scene
import baby.bot.draw.core.TextNode

// ============================================================
// Render report: self-check text for the model, so it can catch its
// own mistakes WITHOUT vision. Geometry checks are pure; the contrast
// check gets a sampler from the renderer that reads the actual
// rendered pixels behind each text box.
// ============================================================

class RenderReport(
    val summary: String,
    val problems: List<String>,
    val idMap: String
) {
    val ok get() = problems.isEmpty()

    fun forModel(verbose: Boolean): String {
        val sb = StringBuilder(summary)
        if (problems.isNotEmpty()) {
            sb.append("\nProblems:")
            problems.take(12).forEach { sb.append("\n- ").append(it) }
            if (problems.size > 12) sb.append("\n- ...and ${problems.size - 12} more")
        }
        if (verbose || problems.isNotEmpty()) sb.append("\nNodes: ").append(idMap)
        return sb.toString()
    }
}

object Reporter {

    // sampler(box in canvas units, text colour) -> background colour
    fun build(
        scene: Scene,
        outW: Int,
        outH: Int,
        millis: Long,
        blank: Boolean,
        sampler: ((Box, Int) -> Int?)?,
        notes: List<String> = emptyList(),
        info: List<String> = emptyList()
    ): RenderReport {
        val nodes = scene.allNodes()
        val canvas = Box(0f, 0f, scene.canvasW, scene.canvasH)
        val problems = ArrayList<String>()

        if (blank) problems.add("image is a single flat colour - nothing visible was drawn (check fills/colours/positions)")

        val texts = nodes.filterIsInstance<TextNode>().filter { it.visible && it.displayText().isNotBlank() }
        for (t in texts) {
            val r = t.result ?: continue
            val name = label(t)
            when {
                r.overflow && t.onPath != null -> problems.add("$name: text is longer than its path - the end is cut off (use fit:true, a smaller size or a longer path)")
                r.overflow && t.fit -> problems.add("$name: text doesn't fit its box even at minSize ${fmt(t.minSize)} - make the box bigger or the text shorter")
                r.overflow -> problems.add("$name: text (${fmt(r.width)}x${fmt(r.height)}) is bigger than its box (${fmt(t.box.w)}x${fmt(t.box.h)}) - use fit:true or a bigger box")
                r.truncated -> problems.add("$name: text cut to ${t.maxLines} line(s) with an ellipsis")
            }
            if (r.wordBroken) problems.add("$name: a word is wider than the box and was broken mid-word")
        }

        for (n in nodes) {
            if (!n.visible || n.id.contains("__")) continue
            var b = n.rootBounds ?: continue
            if (n is TextNode && n.onPath != null) {
                // glyphs stand above the path line
                val sz = n.result?.size ?: 0f
                b = Box(b.x - sz * 0.2f, b.y - sz * 1.05f, b.w + sz * 0.4f, b.h + sz * 1.35f)
            }
            if (b.w <= 0 && b.h <= 0) continue
            if (!b.intersects(canvas)) problems.add("${label(n)}: entirely outside the canvas (at ${b.short()})" +
                if (b.bottom <= 0f && nodes.any { it is baby.bot.draw.core.ImageNode }) " - there is no space above the photo: use place:'above-face' (fits it inside the photo) or canvas.extend.top" else "")
            else if (n is TextNode) {
                val outX = maxOf(0f, -b.x) + maxOf(0f, b.right - canvas.w)
                val outY = maxOf(0f, -b.y) + maxOf(0f, b.bottom - canvas.h)
                if (outX > b.w * 0.02f + 1 || outY > b.h * 0.05f + 1) {
                    if (b.y < 0f) problems.add("${label(n)}: is at y=${fmt(b.y)} (above the canvas)" +
                        if (nodes.any { it is baby.bot.draw.core.ImageNode }) ". There is no space above the head - use place:'above-face' (the engine fits it inside the photo) or \"canvas\":{\"extend\":{\"top\":${fmt(-b.y + 40f)}}}" else " - move it down or use place:'top-center'")
                    else problems.add("${label(n)}: text runs off the edge of the canvas")
                }
            }
            // the dots pattern is not weather
            val mf = n.fill as? PaintSpec.Material
            if (mf != null && mf.name == "dots" && b.area() > canvas.area() * 0.3f)
                problems.add("${label(n)}: a big 'dots' pattern reads as polka dots, not snow - for snow/rain use {\"type\":\"particles\",\"preset\":\"snow\"}")
        }

        // text overlapping text (ignore chart internals of the same chart)
        val tb = texts.filter { !it.id.contains("__") }.mapNotNull { t -> t.rootBounds?.let { t to inkBox(t, it) } }
        for (i in tb.indices) for (j in i + 1 until tb.size) {
            val (a, ba) = tb[i]; val (b, bb) = tb[j]
            val inter = ba.intersectionArea(bb)
            if (inter > 0 && inter > 0.15f * minOf(ba.area(), bb.area())) problems.add("${label(a)} overlaps ${label(b)}")
        }

        // contrast
        if (sampler != null) for (t in texts) {
            if (t.id.contains("__")) continue
            val col = (t.fill as? PaintSpec.Solid)?.color ?: continue
            if (Colors.alpha(col) < 40) continue
            val b = t.rootBounds ?: continue
            val bg = sampler(inkBox(t, b), col) ?: continue
            val ratio = Colors.contrast(col or (0xFF shl 24), bg)
            if (ratio < 3.0 && t.stroke == null && t.effects.none { it.type == "shadow" || it.type == "outline" || it.type == "glow" })
                problems.add("${label(t)}: low contrast ${"%.1f".format(java.util.Locale.US, ratio)}:1 against ${Colors.toHex(bg)} behind it")
        }
        problems.addAll(notes)

        val idMap = nodes.asSequence()
            .filter { !it.id.contains("__") && it.id != "root" }
            .take(40)
            .joinToString(" ") { n -> "${n.id}[${n.type} ${n.rootBounds?.short() ?: n.box.short()}${textInfo(n)}]" }
            .ifEmpty { "(none)" }

        val count = nodes.count { !it.id.contains("__") }
        val extra = if (info.isNotEmpty()) " (" + info.joinToString("; ") + ")" else ""
        val summary = if (problems.isEmpty()) "Report: OK - ${outW}x$outH, $count nodes, ${millis}ms, no layout problems.$extra"
        else "Report: ${problems.size} problem(s) - ${outW}x$outH, $count nodes, ${millis}ms.$extra"
        return RenderReport(summary, problems, idMap)
    }

    private fun textInfo(n: Node): String {
        val r = (n as? TextNode)?.result ?: return ""
        return " ${fmt(r.size)}px ${r.lines}l"
    }

    // the drawn text often doesn't fill its box (left aligned, valign top);
    // use the measured ink area so overlaps/contrast aren't false alarms
    private fun inkBox(t: TextNode, b: Box): Box {
        val r = t.result ?: return b
        if (t.rotate != 0f || t.matrix != null) return b
        val w = minOf(b.w, r.width); val h = minOf(b.h, r.height)
        val x = when (t.align) { "center" -> b.x + (b.w - w) / 2; "right" -> b.right - w; else -> b.x }
        val y = when (t.valign) { "middle" -> b.y + (b.h - h) / 2; "bottom" -> b.bottom - h; else -> b.y }
        return Box(x, y, w, h)
    }

    private fun label(n: Node): String {
        val t = (n as? TextNode)?.displayText()?.take(24)?.let { " \"$it${if ((n.displayText().length) > 24) "…" else ""}\"" } ?: ""
        return "'${n.id}'$t"
    }

    private fun fmt(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else "%.1f".format(java.util.Locale.US, v)
}
