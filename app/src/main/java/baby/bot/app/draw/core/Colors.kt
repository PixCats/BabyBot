package baby.bot.draw.core

import kotlin.math.abs
import kotlin.math.roundToInt

// Colour parsing to packed ARGB ints, pure Kotlin (no android.graphics.Color
// so it runs in JVM tests). Accepts everything models tend to write:
//   #RGB #RGBA #RRGGBB #RRGGBBAA, 0xRRGGBB, rgb()/rgba() (ints or %),
//   hsl()/hsla(), all 148 CSS names, "transparent", and close typos
//   of names ("darkblu" -> darkblue, with a warning).

object Colors {

    const val TRANSPARENT = 0x00000000
    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()

    fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        (a.coerceIn(0, 255) shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    fun alpha(c: Int) = (c ushr 24) and 0xFF
    fun red(c: Int) = (c shr 16) and 0xFF
    fun green(c: Int) = (c shr 8) and 0xFF
    fun blue(c: Int) = c and 0xFF

    fun withAlpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((alpha(c) * a.coerceIn(0f, 1f)).roundToInt() shl 24)

    fun toHex(c: Int): String = if (alpha(c) == 255) "#%06X".format(c and 0xFFFFFF)
    else "#%06X%02X".format(c and 0xFFFFFF, alpha(c))

    // WCAG relative luminance, 0..1
    fun luminance(c: Int): Double {
        fun ch(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(red(c)) + 0.7152 * ch(green(c)) + 0.0722 * ch(blue(c))
    }

    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    fun mix(a: Int, b: Int, t: Float): Int {
        fun l(x: Int, y: Int) = (x + (y - x) * t).roundToInt()
        return argb(l(alpha(a), alpha(b)), l(red(a), red(b)), l(green(a), green(b)), l(blue(a), blue(b)))
    }

    // Returns null if unparseable. 'fixed' receives a note when a typo
    // was auto-corrected so the caller can warn.
    fun parse(raw: String, fixed: ((String) -> Unit)? = null): Int? {
        val s = raw.trim().lowercase()
        if (s.isEmpty()) return null
        if (s == "transparent" || s == "none" || s == "clear") return TRANSPARENT
        if (s.startsWith("#")) return hex(s.substring(1))
        if (s.startsWith("0x")) return hex(s.substring(2))
        if (s.startsWith("rgb")) return rgbFn(s)
        if (s.startsWith("hsl")) return hslFn(s)
        NAMES[s.replace(" ", "").replace("-", "").replace("_", "")]?.let { return it }
        if (s.length in 3..8 && s.all { it in "0123456789abcdef" }) {
            hex(s)?.let { fixed?.invoke("missing '#' in '$raw'"); return it }
        }
        // nearest CSS name for typos (edit distance <= 2)
        val key = s.replace(" ", "").replace("-", "").replace("_", "")
        if (key.length >= 3 && key.all { it.isLetter() }) {
            var best: String? = null
            var bestD = 3
            for (n in NAMES.keys) {
                val d = editDistance(key, n, bestD)
                if (d < bestD) { bestD = d; best = n }
            }
            if (best != null) {
                fixed?.invoke("'$raw' read as '$best'")
                return NAMES[best]
            }
        }
        return null
    }

    private fun hex(h: String): Int? {
        if (!h.all { it in "0123456789abcdef" }) return null
        return when (h.length) {
            3 -> argb(255, dup(h[0]), dup(h[1]), dup(h[2]))
            4 -> argb(dup(h[3]), dup(h[0]), dup(h[1]), dup(h[2]))
            6 -> argb(255, h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
            8 -> argb(h.substring(6, 8).toInt(16), h.substring(0, 2).toInt(16), h.substring(2, 4).toInt(16), h.substring(4, 6).toInt(16))
            else -> null
        }
    }

    private fun dup(c: Char): Int = c.toString().repeat(2).toInt(16)

    private fun args(s: String): List<String>? {
        val o = s.indexOf('(')
        val c = s.lastIndexOf(')')
        if (o < 0) return null
        val inner = s.substring(o + 1, if (c > o) c else s.length)
        return inner.split(',', ' ', '/').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun comp(v: String, max: Double): Double? =
        if (v.endsWith("%")) v.dropLast(1).toDoubleOrNull()?.let { it / 100.0 * max } else v.toDoubleOrNull()

    private fun alphaComp(v: String?): Int {
        if (v == null) return 255
        val a = if (v.endsWith("%")) v.dropLast(1).toDoubleOrNull()?.div(100.0) else v.toDoubleOrNull()
        return ((a ?: 1.0).coerceIn(0.0, 1.0) * 255).roundToInt()
    }

    private fun rgbFn(s: String): Int? {
        val a = args(s) ?: return null
        if (a.size < 3) return null
        val r = comp(a[0], 255.0) ?: return null
        val g = comp(a[1], 255.0) ?: return null
        val b = comp(a[2], 255.0) ?: return null
        return argb(alphaComp(a.getOrNull(3)), r.roundToInt(), g.roundToInt(), b.roundToInt())
    }

    private fun hslFn(s: String): Int? {
        val a = args(s) ?: return null
        if (a.size < 3) return null
        val h = a[0].removeSuffix("deg").toDoubleOrNull() ?: return null
        val sat = (comp(a[1], 1.0) ?: return null).let { if (it > 1.0) it / 100.0 else it }
        val lig = (comp(a[2], 1.0) ?: return null).let { if (it > 1.0) it / 100.0 else it }
        return hsl(h, sat, lig, alphaComp(a.getOrNull(3)))
    }

    fun hsl(hDeg: Double, s: Double, l: Double, a: Int = 255): Int {
        val h = ((hDeg % 360) + 360) % 360 / 360.0
        if (s <= 0.0) { val v = (l * 255).roundToInt(); return argb(a, v, v, v) }
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun hue(t0: Double): Double {
            var t = t0
            if (t < 0) t += 1.0
            if (t > 1) t -= 1.0
            return when {
                t < 1.0 / 6 -> p + (q - p) * 6 * t
                t < 1.0 / 2 -> q
                t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6
                else -> p
            }
        }
        return argb(a, (hue(h + 1.0 / 3) * 255).roundToInt(), (hue(h) * 255).roundToInt(), (hue(h - 1.0 / 3) * 255).roundToInt())
    }

    private fun editDistance(a: String, b: String, cap: Int): Int {
        if (abs(a.length - b.length) >= cap) return cap
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                rowMin = minOf(rowMin, cur[j])
            }
            if (rowMin >= cap) return cap
            prev = cur
        }
        return prev[b.length]
    }

    val NAMES: Map<String, Int> by lazy {
        val m = HashMap<String, Int>()
        RAW_NAMES.split(',').forEach { e ->
            val (n, h) = e.split(':')
            m[n] = (0xFF000000.toInt()) or h.toInt(16)
        }
        m
    }

    private const val RAW_NAMES =
        "aliceblue:f0f8ff,antiquewhite:faebd7,aqua:00ffff,aquamarine:7fffd4,azure:f0ffff,beige:f5f5dc,bisque:ffe4c4," +
        "black:000000,blanchedalmond:ffebcd,blue:0000ff,blueviolet:8a2be2,brown:a52a2a,burlywood:deb887,cadetblue:5f9ea0," +
        "chartreuse:7fff00,chocolate:d2691e,coral:ff7f50,cornflowerblue:6495ed,cornsilk:fff8dc,crimson:dc143c,cyan:00ffff," +
        "darkblue:00008b,darkcyan:008b8b,darkgoldenrod:b8860b,darkgray:a9a9a9,darkgreen:006400,darkgrey:a9a9a9," +
        "darkkhaki:bdb76b,darkmagenta:8b008b,darkolivegreen:556b2f,darkorange:ff8c00,darkorchid:9932cc,darkred:8b0000," +
        "darksalmon:e9967a,darkseagreen:8fbc8f,darkslateblue:483d8b,darkslategray:2f4f4f,darkslategrey:2f4f4f," +
        "darkturquoise:00ced1,darkviolet:9400d3,deeppink:ff1493,deepskyblue:00bfff,dimgray:696969,dimgrey:696969," +
        "dodgerblue:1e90ff,firebrick:b22222,floralwhite:fffaf0,forestgreen:228b22,fuchsia:ff00ff,gainsboro:dcdcdc," +
        "ghostwhite:f8f8ff,gold:ffd700,goldenrod:daa520,gray:808080,green:008000,greenyellow:adff2f,grey:808080," +
        "honeydew:f0fff0,hotpink:ff69b4,indianred:cd5c5c,indigo:4b0082,ivory:fffff0,khaki:f0e68c,lavender:e6e6fa," +
        "lavenderblush:fff0f5,lawngreen:7cfc00,lemonchiffon:fffacd,lightblue:add8e6,lightcoral:f08080,lightcyan:e0ffff," +
        "lightgoldenrodyellow:fafad2,lightgray:d3d3d3,lightgreen:90ee90,lightgrey:d3d3d3,lightpink:ffb6c1," +
        "lightsalmon:ffa07a,lightseagreen:20b2aa,lightskyblue:87cefa,lightslategray:778899,lightslategrey:778899," +
        "lightsteelblue:b0c4de,lightyellow:ffffe0,lime:00ff00,limegreen:32cd32,linen:faf0e6,magenta:ff00ff,maroon:800000," +
        "mediumaquamarine:66cdaa,mediumblue:0000cd,mediumorchid:ba55d3,mediumpurple:9370db,mediumseagreen:3cb371," +
        "mediumslateblue:7b68ee,mediumspringgreen:00fa9a,mediumturquoise:48d1cc,mediumvioletred:c71585," +
        "midnightblue:191970,mintcream:f5fffa,mistyrose:ffe4e1,moccasin:ffe4b5,navajowhite:ffdead,navy:000080," +
        "oldlace:fdf5e6,olive:808000,olivedrab:6b8e23,orange:ffa500,orangered:ff4500,orchid:da70d6,palegoldenrod:eee8aa," +
        "palegreen:98fb98,paleturquoise:afeeee,palevioletred:db7093,papayawhip:ffefd5,peachpuff:ffdab9,peru:cd853f," +
        "pink:ffc0cb,plum:dda0dd,powderblue:b0e0e6,purple:800080,rebeccapurple:663399,red:ff0000,rosybrown:bc8f8f," +
        "royalblue:4169e1,saddlebrown:8b4513,salmon:fa8072,sandybrown:f4a460,seagreen:2e8b57,seashell:fff5ee," +
        "sienna:a0522d,silver:c0c0c0,skyblue:87ceeb,slateblue:6a5acd,slategray:708090,slategrey:708090,snow:fffafa," +
        "springgreen:00ff7f,steelblue:4682b4,tan:d2b48c,teal:008080,thistle:d8bfd8,tomato:ff6347,turquoise:40e0d0," +
        "violet:ee82ee,wheat:f5deb3,white:ffffff,whitesmoke:f5f5f5,yellow:ffff00,yellowgreen:9acd32"
}
