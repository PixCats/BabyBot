package baby.bot.draw.render

import androidx.annotation.RequiresApi
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import android.util.Log
import baby.bot.draw.core.TextNode
import baby.bot.draw.layout.TextMeasurer
import baby.bot.draw.layout.TextMetrics
import kotlin.math.ceil

// ============================================================
// Fonts: generic families mapped to what Android ships, plus any
// .ttf/.otf dropped into assets/fonts/ (file name = family name,
// e.g. assets/fonts/display.ttf overrides "display",
// assets/fonts/Bangers-Regular.ttf adds "bangers").
// ============================================================

@RequiresApi(33)
class FontRegistry(context: Context) {

    private val assetFamilies = HashMap<String, Typeface>()
    private val cache = HashMap<String, Typeface>()

    init {
        try {
            context.assets.list("fonts")?.forEach { f ->
                val lower = f.lowercase()
                if (lower.endsWith(".ttf") || lower.endsWith(".otf")) {
                    try {
                        val tf = Typeface.createFromAsset(context.assets, "fonts/$f")
                        val fam = lower.substringBeforeLast('.')
                            .replace(Regex("[-_](regular|normal|book|variable|vf)$"), "")
                        assetFamilies[fam] = tf
                    } catch (e: Exception) {
                        Log.w("BabyDraw", "font asset $f failed: ${e.message}")
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun families(): List<String> = (GENERIC + assetFamilies.keys).distinct()

    private fun base(family: String): Typeface {
        val f = family.trim().lowercase()
        assetFamilies[f]?.let { return it }
        return when (f) {
            "sans", "sans-serif", "arial", "helvetica", "roboto", "inter", "system-ui", "default" -> Typeface.SANS_SERIF
            "serif", "times", "times new roman", "georgia", "garamond", "playfair" -> Typeface.SERIF
            "mono", "monospace", "courier", "courier new", "code", "consolas" -> Typeface.MONOSPACE
            "condensed", "narrow", "sans-serif-condensed" -> Typeface.create("sans-serif-condensed", Typeface.NORMAL)
            "display", "impact", "bebas", "anton", "poster", "headline" ->
                assetFamilies["display"] ?: Typeface.create("sans-serif-condensed", Typeface.NORMAL)
            "handwritten", "hand", "script", "cursive", "comic", "comic sans" ->
                assetFamilies["handwritten"] ?: Typeface.create("casual", Typeface.NORMAL)
            "rounded" -> assetFamilies["rounded"] ?: Typeface.SANS_SERIF
            "slab", "slab-serif" -> assetFamilies["slab"] ?: Typeface.SERIF
            "pixel", "8bit", "retro" -> assetFamilies["pixel"] ?: Typeface.MONOSPACE
            "elegant", "fancy", "calligraphy" -> assetFamilies["elegant"] ?: Typeface.create("cursive", Typeface.NORMAL)
            else -> Typeface.create(f, Typeface.NORMAL)   // system names like "sans-serif-medium"
        }
    }

    fun get(family: String, weight: Int, italic: Boolean): Typeface {
        val key = "$family|$weight|$italic"
        return cache.getOrPut(key) {
            val b = base(family)
            // display defaults heavy, handwriting regular
            Typeface.create(b, weight.coerceIn(1, 1000), italic)
        }
    }

    companion object {
        val GENERIC = listOf("sans", "serif", "mono", "condensed", "rounded", "display", "handwritten", "slab", "pixel", "elegant")
    }
}

// ============================================================
// TextEngine: the single place StaticLayouts are built, used BOTH
// for measuring (layout pass) and drawing (render pass) so wrapping
// is identical. Measures at the real output scale and reports back
// in canvas units, which keeps hinting/kerning consistent.
// ============================================================

@RequiresApi(33)
class TextEngine(private val fonts: FontRegistry, private val scale: Float) : TextMeasurer {

    private class Key(val node: TextNode, val size: Float, val width: Int, val stroke: Boolean) {
        override fun equals(other: Any?) = other is Key && other.node === node && other.size == size && other.width == width && other.stroke == stroke
        override fun hashCode() = System.identityHashCode(node) * 31 + size.hashCode() * 17 + width * 7 + if (stroke) 1 else 0
    }
    private val cache = HashMap<Key, StaticLayout>()

    fun paintFor(t: TextNode, sizePx: Float): TextPaint {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG)
        p.typeface = fonts.get(t.font, t.weight, t.italic)
        p.textSize = sizePx.coerceAtLeast(0.5f)
        p.letterSpacing = t.letterSpacing
        p.isSubpixelText = true
        p.isLinearText = true
        p.color = 0xFF000000.toInt()
        return p
    }

    private fun caseOf(t: TextNode, s: String) = when (t.case) {
        "upper" -> s.uppercase()
        "lower" -> s.lowercase()
        "title" -> s.split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
        else -> s
    }

    fun content(t: TextNode, forStroke: Boolean): CharSequence {
        val spans = t.spans ?: return caseOf(t, t.text)
        val sb = SpannableStringBuilder()
        for (sp in spans) {
            val start = sb.length
            sb.append(caseOf(t, sp.text))
            val end = sb.length
            if (end == start) continue
            if (!forStroke) sp.color?.let { sb.setSpan(ForegroundColorSpan(it), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            if (sp.weight != null || sp.italic != null || sp.font != null) {
                val tf = fonts.get(sp.font ?: t.font, sp.weight ?: t.weight, sp.italic ?: t.italic)
                sb.setSpan(TypefaceSpan(tf), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sp.sizeScale?.let { sb.setSpan(RelativeSizeSpan(it), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            if (sp.underline) sb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (sp.strike) sb.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    // widthPx null = natural width (no wrapping)
    fun layout(t: TextNode, sizePx: Float, widthPx: Float?, paint: TextPaint? = null, forStroke: Boolean = false): StaticLayout {
        val text = content(t, forStroke)
        val p = paint ?: paintFor(t, sizePx)
        val natural = if (widthPx == null) naturalWidth(text, p) else 0f
        val w = ceil((widthPx ?: natural) + 0.5f).toInt().coerceIn(1, 1_000_000)
        val key = Key(t, sizePx, w, forStroke)
        if (paint == null) cache[key]?.let { return it }
        val fm = p.fontMetrics
        val naturalLine = (fm.descent - fm.ascent).coerceAtLeast(1f)
        val mult = (t.lineHeight * sizePx / naturalLine).coerceIn(0.3f, 6f)
        val b = StaticLayout.Builder.obtain(text, 0, text.length, p, w)
            .setAlignment(when (t.align) { "center" -> Layout.Alignment.ALIGN_CENTER; "right" -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL })
            .setLineSpacing(0f, mult)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
        if (t.align == "justify") b.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
        if (t.maxLines > 0) b.setMaxLines(t.maxLines).setEllipsize(TextUtils.TruncateAt.END)
        val l = b.build()
        if (paint == null) {
            if (cache.size > 400) cache.clear()
            cache[key] = l
        }
        return l
    }

    private fun naturalWidth(text: CharSequence, p: TextPaint): Float {
        var max = 0f
        var start = 0
        val s = text.toString()
        while (start <= s.length) {
            val nl = s.indexOf('\n', start).let { if (it < 0) s.length else it }
            if (nl > start) max = maxOf(max, Layout.getDesiredWidth(text, start, nl, p))
            start = nl + 1
        }
        return max
    }

    override fun measure(t: TextNode, size: Float, maxWidth: Float?): TextMetrics {
        val sizePx = size * scale
        val l = layout(t, sizePx, maxWidth?.let { it * scale })
        var w = 0f
        for (i in 0 until l.lineCount) w = maxOf(w, l.getLineWidth(i))
        val truncated = t.maxLines > 0 && l.lineCount > 0 && l.getEllipsisCount(l.lineCount - 1) > 0
        // widest single word (detects mid-word breaks)
        val p = paintFor(t, sizePx)
        val words = content(t, false).toString().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var maxWord = 0f
        for (wd in words) maxWord = maxOf(maxWord, p.measureText(wd))
        val baseline = if (l.lineCount > 0) l.getLineBaseline(0).toFloat() else sizePx * 0.8f
        return TextMetrics(w / scale, l.height / scale, l.lineCount, baseline / scale, truncated, maxWord / scale)
    }
}
