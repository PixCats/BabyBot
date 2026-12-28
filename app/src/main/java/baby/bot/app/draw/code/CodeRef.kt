package baby.bot.draw.code

import baby.bot.draw.reference.Img
import baby.bot.draw.reference.Reference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A reference picture as numbers for a drawing program: colours and, for the same composition, the main shapes,
 * all in the size the program draws in. Also tells where a finished drawing differs from the reference.
 */
internal object CodeRef {
    enum class Use { SUBJECT, LAYOUT, STYLE }

    /** Where a w x h picture lands when the whole of it is put in the middle of the drawing. */
    class Fit(w: Int, h: Int, z: CodePage.Size) {
        val k = min(z.w / w.toFloat(), z.h / h.toFloat()); val x = (z.w - w * k) / 2; val y = (z.h - h * k) / 2
        val x1 = x + w * k; val y1 = y + h * k
        val whole get() = x < 12 && y < 12
    }

    private fun hex(c: Int) = "#%06x".format(c and 0xFFFFFF)

    fun describe(img: Img, use: Use, z: CodePage.Size = CodePage.Size(CodePage.W, CodePage.H)): String {
        val fit = Fit(img.w, img.h, z); val regions = Reference.trace(img, 10, 0.003f); val all = (img.w * img.h).toFloat()
        val colours = regions.groupBy { it.color }.map { (c, r) -> c to r.sumOf { it.area } / all }.filter { it.second >= 0.01f }.sortedByDescending { it.second }
        return buildString {
            append("Colours: ").append(colours.joinToString(", ") { "${hex(it.first)} ${(it.second * 100).roundToInt()}%" })
            if (use != Use.LAYOUT) return@buildString
            append("\nMain shapes, big ones first, already in your $z (x,y points around each)")
            if (!fit.whole) append("; the reference covers x ${fit.x.roundToInt()}-${fit.x1.roundToInt()}, y ${fit.y.roundToInt()}-${fit.y1.roundToInt()}. Outside of that you continue the same place (floor, walls, sky, more things that fit): paint all of $z, no empty or black bars")
            append(":")
            for (r in regions.take(18)) {
                var eps = 1f; var p = r.points
                while (p.size > 22 && eps < 40f) { p = Reference.rdp(r.points, eps); eps *= 1.4f }
                append("\n").append(hex(r.color)).append(" ").append(p.joinToString(" ") { "${(fit.x + it[0] * fit.k).roundToInt()},${(fit.y + it[1] * fit.k).roundToInt()}" })
            }
        }
    }

    /** Both 40 x 30 pixels, the reference fitted into it (transparent = not covered). */
    fun differences(ours: IntArray, ref: IntArray, z: CodePage.Size = CodePage.Size(CodePage.W, CodePage.H)): String {
        val w = z.w / 4; val h = z.h / 3
        class Cell(val x: Int, val y: Int, val a: Int, val b: Int, val d: Double)
        val cells = ArrayList<Cell>()
        for (cy in 0 until 3) for (cx in 0 until 4) {
            val s = LongArray(6); var n = 0
            for (y in cy * 10 until cy * 10 + 10) for (x in cx * 10 until cx * 10 + 10) {
                val i = y * 40 + x; val r = ref[i]; if ((r ushr 24) < 128) continue; val o = ours[i]; n++
                for (j in 0 until 3) { s[j] += (o shr (16 - 8 * j)) and 255; s[3 + j] += (r shr (16 - 8 * j)) and 255 }
            }
            if (n < 25) continue
            val m = s.map { (it / n).toInt() }; val d = Math.sqrt((0 until 3).sumOf { ((m[it] - m[it + 3]) * (m[it] - m[it + 3])).toDouble() })
            cells.add(Cell(cx, cy, (m[0] shl 16) or (m[1] shl 8) or m[2], (m[3] shl 16) or (m[4] shl 8) or m[5], d))
        }
        val far = cells.filter { it.d > 45 }.sortedByDescending { it.d }.take(4)
        return if (far.isEmpty()) "Measured: the colours are in the right places." else "Measured, where the average colour is furthest off: " +
            far.joinToString("; ") { "x ${it.x * w}-${it.x * w + w}, y ${it.y * h}-${it.y * h + h} is ${hex(it.a)}, reference ${hex(it.b)}" } + "."
    }

    fun shrink(w: Int, h: Int, side: Int): Pair<Int, Int> { val k = min(1f, side / max(w, h).toFloat()); return max(8, (w * k).roundToInt()) to max(8, (h * k).roundToInt()) }
}
