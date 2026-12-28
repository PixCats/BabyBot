package baby.bot.draw.code

import baby.bot.draw.reference.Img
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeRefTest {
    // blue, with a red square a quarter of the size: portrait 180 x 240
    private val px = IntArray(180 * 240) { i -> val x = i % 180; val y = i / 180; if (x in 60..119 && y in 90..149) 0xFFCC2020.toInt() else 0xFF2040A0.toInt() }

    @Test fun shapesComeInTheDrawingsOwnCoordinates() {
        val s = CodeRef.describe(Img(180, 240, px), CodeRef.Use.LAYOUT); println(s)
        assertTrue(s, s.contains("the reference covers x 263-938, y 0-900") && s.contains("no empty or black bars"))
        val red = s.lines().first { it.startsWith("#cc2020") || it.startsWith("#cb") || it.startsWith("#cc") }; val p = Regex("(\\d+),(\\d+)").findAll(red).map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }.toList()
        assertTrue("left edge", p.minOf { it.first } in 478..498); assertTrue("right edge", p.maxOf { it.first } in 695..720); assertTrue("top", p.minOf { it.second } in 328..348); assertTrue("bottom", p.maxOf { it.second } in 548..572)
    }

    @Test fun onlyALayoutGetsShapes() { assertFalse(CodeRef.describe(Img(180, 240, px), CodeRef.Use.STYLE).contains("shapes")) }

    @Test fun aPhotoStaysAShortText() {
        val r = java.util.Random(4); val noisy = IntArray(260 * 195) { i -> val v = ((Math.sin(i % 260 / 17.0) + Math.cos(i / 260 / 11.0)) * 60 + 128 + r.nextInt(30)).toInt().coerceIn(0, 255); (0xFF shl 24) or (v shl 16) or ((v * 3 / 4) shl 8) or (255 - v) }
        val n = CodeRef.describe(Img(260, 195, noisy), CodeRef.Use.LAYOUT).length; assertTrue("$n characters", n in 200..6000)
    }

    @Test fun differencesNameThePlace() {
        val a = IntArray(1200) { 0xFF2040A0.toInt() }; assertTrue(CodeRef.differences(a, a).contains("right places"))
        val b = a.copyOf(); for (y in 0 until 10) for (x in 30 until 40) b[y * 40 + x] = 0xFFFFFFFF.toInt()
        val s = CodeRef.differences(a, b); assertTrue(s, s.contains("x 900-1200, y 0-300 is #2040a0, reference #ffffff")); assertEquals(1, Regex("reference").findAll(s).count())
        assertTrue("a part without reference does not count", CodeRef.differences(a, IntArray(1200)).contains("right places"))
    }
}
