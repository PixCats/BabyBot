package baby.bot.draw.core

import org.junit.Assert.assertEquals
import org.junit.Test

class NormalizerTest {
    private fun box(node: String): List<Double?> {
        val d = Diagnostics(); val o = Normalizer.normalize(LenientJson.parseObject("""{"canvas":{"w":1080,"h":1350},"nodes":[$node]}""", d)!!, d)
        val n = ((o.map["nodes"] as JV.Arr).list[0] as JV.Obj).map
        return listOf("x", "y", "w", "h").map { n[it].num()?.toDouble() }
    }

    @Test fun centreWithWidthAndHeight() {
        // the pupils of Onyx the cat ended up in the corner of the picture
        assertEquals(listOf<Double?>(555.0, 531.0, 16.0, 54.0), box("""{"type":"ellipse","cx":563,"cy":558,"w":16,"h":54}"""))
        assertEquals(listOf<Double?>(90.0, 180.0, 20.0, 40.0), box("""{"type":"rect","cx":100,"cy":200,"width":20,"height":40}"""))
        assertEquals(listOf<Double?>(90.0, 190.0, 20.0, 20.0), box("""{"type":"circle","cx":100,"cy":200,"w":20}"""))
    }

    @Test fun whatWorkedStillWorks() {
        assertEquals(listOf<Double?>(90.0, 190.0, 20.0, 20.0), box("""{"type":"circle","cx":100,"cy":200,"r":10}"""))
        assertEquals(listOf<Double?>(90.0, 180.0, 20.0, 40.0), box("""{"type":"ellipse","cx":100,"cy":200,"rx":10,"ry":20}"""))
        assertEquals(listOf<Double?>(5.0, 6.0, 20.0, 40.0), box("""{"type":"rect","x":5,"y":6,"w":20,"h":40}"""))
    }
}
