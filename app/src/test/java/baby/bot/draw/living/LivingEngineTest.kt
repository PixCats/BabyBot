package baby.bot.draw.living

import baby.bot.draw.three.SdfMat
import baby.bot.draw.three.SdfCpu
import baby.bot.draw.three.FormulaText
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.LenientJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LivingEngineTest {
    private fun scene(json: String, d: Diagnostics = Diagnostics()) = LivingScene.parse(LenientJson.parseObject(json, d)!!, d)

    private val beach = """{"time":"day","objects":[{"shape":"ball","pos":[-1.2,0.6],"size":1.6,"material":"gold"},{"shape":"box","pos":[1.3,0.2],"size":1.25,"material":"wood","color":"#c0302a","rot":35}]}"""
    private val field = """{"time":"sunset","ground":"grass","water":false,"clouds":0.8,"objects":[{"shape":"cylinder","pos":[-1.8,1],"size":[0.8,2.4],"material":"stone"},{"shape":"cone","pos":[0.3,2],"size":[1.8,2.6],"color":"#2f7a3a"},{"shape":"ball","pos":[1.6,0],"size":1,"material":"chrome"},{"shape":"ball","pos":[0.2,2.2,1],"size":0.6,"color":"#ffcc00"}]}"""
    private val snow = """{"time":"night","ground":"snow","water":"lake","waves":0.5,"objects":[{"shape":"box","pos":[-1,1],"size":[1.6,1.2,1.2],"material":"wood"},{"shape":"cone","pos":[-1,1.2,1],"size":[2.4,1.2],"color":"#8a2b20"},{"shape":"cylinder","pos":[1.6,0.3],"size":[0.5,1.4],"material":"copper"}]}"""
    private val eight = """{"time":"morning","ground":"stone","objects":[${(0..9).joinToString(",") { """{"shape":"${listOf("ball", "box", "cone", "cylinder")[it % 4]}","pos":[${it - 4},${it % 3}],"size":0.8}""" }}]}"""

    private val alps = """{"time":"morning","ground":"grass","mountains":true,"trees":26,"water":false,"objects":[{"shape":"house","pos":[1.6,5],"size":2}]}"""
    private val lake = """{"time":"sunset","ground":"grass","hills":"mountains","trees":{"count":8,"kind":"pine"},"waves":0.4,"clouds":0.6}"""
    private val palms = """{"time":"afternoon","ground":"sand","trees":7,"objects":[{"shape":"lighthouse","pos":[1.2,3.5]},{"shape":"ball","pos":[-0.6,0],"size":0.8,"color":"#e8b020"}]}"""
    private val meadow = """{"time":"day","ground":"grass","hills":true,"water":false,"trees":18,"clouds":0.6}"""

    private val ruins = """{"time":"dusk","ground":"dirt","water":false,"clouds":0.8,"hills":"mountains","trees":7,"tree":"dead","objects":[{"shape":"ruin","pos":[-3,5],"size":[4,6,4]},{"shape":"ruin","pos":[3.6,7],"size":[4,4.5,3],"rot":-20},{"shape":"building","pos":[7,20],"size":[5,14,5]},{"shape":"building","pos":[-9,26],"size":[6,18,6],"rot":50},{"shape":"rubble","pos":[1.2,0.8],"size":1.6},{"shape":"rock","pos":[-1.4,0.2],"size":0.7}]}"""
    private val city = """{"time":"night","ground":"stone","water":true,"clouds":0.3,"objects":[{"shape":"building","pos":[-3,4],"size":5},{"shape":"skyscraper","pos":[1,4.4],"size":[2.2,9]},{"shape":"tower","pos":[4,3.6],"size":[2,6]}]}"""

    // things without a ready-made shape: every operator and pattern once
    private val robot = """{"time":"dusk","ground":"stone","water":false,"clouds":0.4,"objects":[
      {"name":"robot","pos":[-1.6,1],"rot":25,"height":2.4,"parts":[
        {"shape":"box","size":[1,1.1,0.7],"pos":[0,1.35,0],"corner":0.12,"color":"#c8502a","pattern":"checks","color2":"#e0c060","patternSize":0.25},
        {"shape":"box","size":[0.7,0.5,0.55],"pos":[0,2.2,0],"corner":0.1,"material":"steel"},
        {"shape":"sphere","r":0.09,"pos":[0.17,2.25,0.27],"color":"#60e8ff","glow":1,"mirror":"x"},
        {"shape":"capsule","a":[0.55,1.7,0],"b":[0.85,1.0,0.2],"r":0.11,"material":"steel","mirror":"x"},
        {"shape":"cylinder","r":0.16,"h":0.8,"pos":[0.27,0.4,0],"material":"iron","mirror":"x"},
        {"shape":"box","size":[0.4,0.14,0.6],"pos":[0.27,0.07,0.08],"color":"#333333","mirror":"x"}]},
      {"name":"well","pos":[1.6,1.4],"rot":0,"parts":[
        {"op":"subtract","color":"#8d8578","pattern":"bricks","color2":"#555048","patternSize":0.4,"children":[{"shape":"cylinder","r":0.8,"h":0.9,"pos":[0,0.45,0]},{"shape":"cylinder","r":0.62,"h":1,"pos":[0,0.6,0]}]},
        {"shape":"cylinder","r":0.05,"h":1.7,"pos":[0.7,0.85,0],"material":"wood","mirror":"x"},
        {"shape":"extrude","points":[[-1,1.7],[1,1.7],[0,2.3]],"depth":1.3,"color":"#7a3020","pattern":"scales","color2":"#4a1c12"},
        {"shape":"sphere","r":0.1,"pos":[0,1.45,0.3],"color":"#ffb050","glow":"night"}]},
      {"name":"flower","pos":[0.1,-0.4],"height":0.9,"parts":[{"shape":"capsule","a":[0,0,0],"b":[0,0.7,0],"r":0.03,"color":"#3a7a30"},{"shape":"ellipsoid","size":[0.32,0.06,0.18],"pos":[0.24,0.75,0],"color":"#e04080","ring":8},{"shape":"sphere","r":0.12,"pos":[0,0.76,0],"color":"#f0c030","pattern":"dots","patternSize":0.05}]}]}"""

    /** Scenes that real models wrote: app/build/living/try/NAME.scene -> NAME.ppm */
    @Test fun scenesFromModels() {
        val dir = File("build/living/try"); val files = dir.listFiles { f -> f.name.endsWith(".scene") } ?: return
        files.sortedBy { it.name }.map { f -> Thread {
            val d = Diagnostics(); val s = scene(f.readText(), d); val t0 = System.nanoTime(); val e = LivingEngine(s, 1920, 1440, 2); val t1 = System.nanoTime(); val l = IntArray(LivingEngine.LIST)
            val map = e.stamp(2); val t2 = System.nanoTime(); e.setSun(s.sunSide, s.sunHeight); e.lightColours(l); val t3 = System.nanoTime(); e.movingColours(l, 1f)
            println("TRY ${f.name} own=${s.things.filter { it.made != null }.map { it.made!!.sdf.countNodes() }} colours=${e.total} prepare=${(t1 - t0) / 1000000}ms stamp=${(t2 - t1) / 1000000}ms light=${(t3 - t2) / 1000000}ms ${d.summary(6).replace('\n', ' ')}")
            save(File(dir, f.nameWithoutExtension + ".ppm"), e.picture(map, l), 960, 720)
        }.also { it.start() } }.forEach { it.join() }
    }
    private fun save(f: File, px: IntArray, w: Int, h: Int) = f.outputStream().buffered().use { o -> o.write("P6\n$w $h\n255\n".toByteArray()); for (c in px) { o.write(c shr 16 and 255); o.write(c shr 8 and 255); o.write(c and 255) } }

    @Test fun ownDesignsAreRead() {
        val d = Diagnostics(); val s = scene(robot, d); assertEquals(d.summary(9), 3, s.things.count { it.made != null })
        val r = s.things[0]; assertEquals(2.4f, r.hh * 2, 0.12f); assertEquals(0f, r.y - r.hh, 0.1f)       // as tall as asked, feet on the ground
        val e = LivingEngine(s, 640, 480); assertTrue("numbers ${e.skins.map { it?.count }}", e.skins.all { it!!.count in 200..40000 })
        // mirrored: there is an arm on both sides
        val m = r.made!!; val k = 2.4f / 2.45f; val c = r.y; assertTrue(m.dist(0.85f * k, 1.05f * k - c, 0.2f * k) < 0.12f); assertTrue(m.dist(-0.85f * k, 1.05f * k - c, 0.2f * k) < 0.12f)
    }

    @Test fun ownDesignsWorkInTheOld3DEngineToo() {
        val diag = Diagnostics()
        val o = LenientJson.parseObject("""{"camera":{"pos":[0,1.7,8],"lookAt":[0,1,0]},"objects":[{"gen":"terrain","style":"hills"},
            {"name":"bot","pos":[1,0,-2],"rot":30,"height":2,"parts":[{"shape":"box","size":[1,3,0.5],"pos":[0,5,0],"color":"#ff0000","pattern":"scales","patternSize":0.28},
            {"shape":"capsule","a":[0,6,0],"b":[1,7,0],"size":[0.2,0,0.2],"color":"#00ff00","glow":1},{"shape":"cone","a":[0.2,5,0.2],"b":[0.2,5,1],"size":[0.2,0,0.2],"material":"gold","ring":3}]}]}""", diag)!!
        val s = baby.bot.draw.three.Scene3DParser.parse(o, "t", diag, 1L, 1.3f, false)
        val d = (s.objects.singleOrNull { it.label == "design" } ?: error("objects ${s.objects.map { it.id + it.label }} ${diag.all}")); println("DESIGN ${d.bounds} ${s.materials.list.map { it.name + it.emissiveStrength }}")
        assertTrue("" + d.bounds, d.bounds.max.y - d.bounds.min.y in 1.8f..3f)
        assertTrue(s.materials.list.any { it.pattern == baby.bot.draw.three.Pattern.SHINGLES && it.scale in 0.1f..0.9f })
        assertTrue(s.materials.list.any { it.name == "gold" }); assertTrue(s.materials.list.any { it.emissiveStrength == 3f })
    }

    private val village = """{"time":"dusk","ground":"dirt","hills":"mountains","clouds":1,"trees":6,"tree":"dead","water":false,"objects":[{"shape":"house","pos":[-2.2,2],"size":1.9,"color":"#5c4030"},{"shape":"house","pos":[2.1,2.6],"size":2,"color":"#6b4a34"},
        {"shape":"ruin","pos":[4.6,13],"size":[5,8,5]},{"shape":"fire","pos":[-2.2,1.5,2],"size":[1.5,1.8]},{"name":"fireB","pos":[2.1,1.7,2.6],"height":1.2,"parts":[{"shape":"sphere","size":0.6,"pos":[0,0.3,0],"glow":1,"color":"#ff5511"},{"shape":"sphere","size":0.4,"pos":[0,0.8,0],"glow":1,"color":"#ffaa22"}]},{"shape":"fire","pos":[0.2,0.6],"size":0.9},
        {"name":"torch","pos":[0.9,1],"height":1.6,"parts":[{"shape":"cylinder","size":[0.1,1.2,0.1],"pos":[0,0.6,0],"color":"#553311"},{"name":"flame","shape":"cone","a":[0,1.2,0],"b":[0,1.7,0],"size":[0.25,0,0.25],"color":"#ff7711","glow":1}]}]}"""
    private val party = """{"time":"night","ground":"grass","hills":"hills","clouds":0.2,"trees":5,"water":true,"effects":["fireworks"],"objects":[{"shape":"house","pos":[-2,2.5],"size":1.7},
        {"name":"disco","pos":[1.6,2],"height":1.6,"parts":[{"shape":"box","size":[1,1,1],"pos":[-0.6,0.5,0],"color":"#ff2020","glow":1,"move":"blink"},{"shape":"box","size":[1,1,1],"pos":[0.6,0.5,0],"color":"#2040ff","glow":1,"move":"blink"},{"shape":"sphere","size":1,"pos":[0,1.5,0],"move":"rainbow"}]}]}"""
    private val storm = """{"time":"dusk","ground":"grass","hills":"mountains","trees":8,"water":true,"waves":1.6,"weather":"thunderstorm","objects":[{"shape":"lighthouse","pos":[1.5,3]}]}"""
    private val north = """{"time":"night","ground":"snow","hills":"mountains","trees":12,"water":"lake","waves":0.2,"clouds":0.1,"effects":["aurora","snowfall"],"objects":[{"shape":"house","pos":[1.5,2]},{"shape":"fire","pos":[-0.8,1],"size":0.8,"color":"#3080ff"}]}"""

    @Test fun effectsMoveByColourOnly() {
        val dir = File("build/living/fx").apply { mkdirs() }; val times = floatArrayOf(1.3f, 2.6f, 2.75f, 4.4f)
        mapOf("village" to village, "party" to party, "storm" to storm, "north" to north).map { (name, json) -> var bad: Throwable? = null; Thread { try {
            val d = Diagnostics(); val s = scene(json, d); assertTrue(name, s.live); val t0 = System.nanoTime(); val e = LivingEngine(s, 1920, 1080, 2); val l = IntArray(LivingEngine.LIST); val map = e.stamp(2); val t1 = System.nanoTime(); val fx = e.fx!!; val add = fx.map.clone(); val t2 = System.nanoTime()
            assertTrue("$name ${fx.used}", fx.used <= LivingFx.LIST); assertTrue(name, add.all { (it.toInt() and 0x7FFF) < fx.used })
            e.setSun(s.sunSide, s.sunHeight); e.lightColours(l)
            val shots = times.map { t -> e.movingColours(l, t); e.picture(map, l).also { save(File(dir, "$name$t.ppm"), it, 960, 540) } }
            assertTrue(name, add.contentEquals(fx.map)); assertTrue("$name moves", shots[0].indices.count { shots[0][it] != shots[3][it] } > 3000)
            e.movingColours(l, times[0]); assertArrayEquals(name, shots[0], e.picture(map, l))        // same moment, same picture
            val t3 = System.nanoTime(); repeat(60) { e.movingColours(l, 5f + it / 30f) }
            println("FX $name fires=${s.fires.size} effects=${s.effects} things=${s.things.size} numbers=${fx.used} stampFx=${(t2 - t1) / 1000000}ms frame=${(System.nanoTime() - t3) / 60000}us ${d.summary(5).replace('\n', ' ')}")
        } catch (x: Throwable) { bad = x } }.also { it.start() } to { bad } }.forEach { (t, b) -> t.join(); b()?.let { throw it } }
        assertEquals(3, scene(village).fires.size); assertEquals(setOf(Effect.RAIN, Effect.LIGHTNING), scene(storm).effects)
    }

    @Test fun effectsShareTheLightWork() {
        val s = scene(village); val one = IntArray(LivingEngine.LIST); val four = IntArray(LivingEngine.LIST)
        LivingEngine(s, 640, 360).let { it.setSun(0.4f, 0.1f); it.lightColours(one); it.movingColours(one, 2f) }
        val boss = LivingEngine(s, 640, 360); (0..3).map { p -> val e = if (p == 0) boss else LivingEngine(s, 640, 360, 2, boss); Thread { e.setSun(0.4f, 0.1f); e.lightColours(four, p, 4) }.also { it.start() } }.forEach { it.join() }
        boss.movingColours(four, 2f); assertArrayEquals(one, four)
    }

    @Test fun fullScreenShowsTheWholeWidth() {
        val s = scene(village); val dir = File("build/living/fx").apply { mkdirs() }; fun side(w: Int, h: Int) = LivingEngine(s, w, h).let { it.w / 2 / it.f }
        val card = side(1737, 951); for ((w, h) in listOf(2256 to 2504, 2504 to 2256, 1440 to 1080, 2520 to 1080)) assertTrue("$w x $h ${side(w, h)} card $card", side(w, h) > card * 0.98f)
        assertTrue("${side(1080, 2400)}", side(1080, 2400) > 0.6f)
        listOf(Triple("open", 752, 834), Triple("wide", 834, 752), Triple("tall", 540, 1200)).map { (n, w, h) -> Thread { val e = LivingEngine(s, w * 2, h * 2, 2); val l = IntArray(LivingEngine.LIST); e.setSun(s.sunSide, s.sunHeight); e.lightColours(l); e.movingColours(l, 2.6f); save(File(dir, "full_$n.ppm"), e.picture(e.stamp(2), l), w, h) }.also { it.start() } }.forEach { it.join() }
    }

    @Test fun fastToneIsTheSame() {
        val e = LivingEngine(scene(village), 64, 48, 1); assertEquals(0, e.tone(-0.5f)); assertEquals(0, e.tone(0f)); var v = 0f; while (v < 20f) { assertTrue("$v ${e.tone(v)} ${LivingEngine.slowTone(v)}", kotlin.math.abs(e.tone(v) - LivingEngine.slowTone(v)) <= 2); v += if (v < 0.05f) 0.00001f else 0.0007f }
    }

    /** Two halves at the same moment give what one full step gives, also right after a flash. */
    @Test fun halfStepsAddUp() {
        for (json in listOf(village, """{"time":"night","ground":"grass","trees":4,"water":true,"effects":["fireworks","lightning"],"objects":[{"shape":"fire","pos":[0,0,1.6],"size":[1.1,1.5]}]}""")) {
            val s = scene(json); val a = LivingEngine(s, 640, 400, 2); val b = LivingEngine(s, 640, 400, 2); val la = IntArray(LivingEngine.LIST); val lb = IntArray(LivingEngine.LIST)
            for (e in listOf(a, b)) e.setSun(s.sunSide, s.sunHeight); a.lightColours(la); b.lightColours(lb); b.movingColours(lb, 0f)
            for (i in 1..120) { val t = i / 10f; a.movingColours(la, t); b.movingColours(lb, t, true); b.movingColours(lb, t, true); assertTrue("moment $t", la.contentEquals(lb)) }
        }
    }

    private fun sculpted(part: String, d: Diagnostics = Diagnostics()) = Made.read(LenientJson.parseObject("{\"parts\":[$part]}", d)!!, "t", d, null)
    @Test fun sculptedShapesAreSafeToWalkAlong() {
        val f1 = "a=length(x,y*1.3,z)-0.5; b=length(x-0.3,y-0.2,z)-0.2; smin(a,b,0.1)+0.02*sin(20*y)"
        for ((name, part) in listOf("curve" to """{"shape":"curve","points":[[-1,0.2,0,0.05],[0,0.5,0,0.3],[0.6,1,0.2,0.15],[1,1.4,0,0.2]]}""",
            "loft" to """{"shape":"loft","axis":"z","sections":[[-1,0.2,0.2,0.5,1],[-0.3,0.8,0.5,0.6,0.7],[0.5,0.7,0.4,0.5,0.2],[1,0.1,0.1,0.4,1]]}""",
            "mesh" to """{"shape":"mesh","points":[[0,0,0],[1,0.2,0.3],[1.2,1,0],[0,1,0.2]],"faces":[[0,1,2,3]],"thick":0.04}""",
            "formula" to """{"shape":"formula","size":[1.6,1.4,1.4],"f":"$f1"}""", "stretched" to """{"shape":"curve","points":[[0,0,0,0.2],[0,1,0,0.3]],"scale":[1,1,0.3]}""")) {
            val d = Diagnostics(); val m = sculpted(part, d)?.made; assertTrue("$name ${d.summary(5)}", m != null && d.summary(5).isEmpty()); val fn = SdfCpu.compile(m!!.sdf); val s = SdfMat(); val r = java.util.Random(3); var inside = 0; var worst = 0f
            val c = { h: Float -> (r.nextFloat() * 2 - 1) * h * 1.15f }
            repeat(60000) { val x = c(m.half.x); val y = c(m.half.y); val z = c(m.half.z); val a = fn.at(x, y, z, s); if (a < 0) inside++; val e = 0.004f; val g = r.nextInt(3); val b = fn.at(x + (if (g == 0) e else 0f), y + (if (g == 1) e else 0f), z + (if (g == 2) e else 0f), s); if (a > 0) worst = maxOf(worst, kotlin.math.abs(a - b) / e) }
            println("SHAPE $name inside=$inside steepest=$worst size=${m.half}"); assertTrue("$name has an inside", inside > 50); assertTrue("$name steep $worst", worst < 1.35f)
        }
    }
    @Test fun formulasInTheirOwnWords() {
        fun v(t: String, x: Float, y: Float, z: Float) = FormulaText.parse(t).at(x, y, z, SdfMat())
        assertEquals(5f, v("float d = length(vec2(p.x, p.y)); return d;", 3f, 4f, 9f), 1e-4f); assertEquals(-7f, v("-x^2+2", 3f, 0f, 0f), 1e-4f); assertEquals(1f, v("x>2 ? 1 : 0", 3f, 0f, 0f), 0f)
        assertEquals(0.5f, v("mod(x, 1)", -2.5f, 0f, 0f), 1e-5f); assertEquals(2f, v("x=abs(x); y=y*2; x+y*0", -2f, 1f, 0f), 1e-5f); assertEquals(8f, v("x**3", 2f, 0f, 0f), 1e-5f); assertEquals(6f, v("2*(x+1)", 2f, 0f, 0f), 1e-5f)
        for ((t, says) in listOf("length(x,y" to "expected", "foo(x)" to "unknown function", "q+1" to "unknown name", "length(x,y,z)+1" to "no inside")) { val d = Diagnostics(); sculpted("""{"shape":"sphere","size":1},{"shape":"formula","f":"$t"}""", d); assertTrue("$t: ${d.summary(3)}", says in d.summary(3)) }
    }

    @Test fun fireBreathStaysInTheMouth() {
        val s = scene("""{"time":"sunset","ground":"dirt","water":false,"objects":[{"name":"dragon","pos":[-1,2],"rot":0,"height":2,"parts":[{"shape":"curve","color":"#a01818","points":[[-1.6,0.3,0,0.06],[-0.8,0.7,0,0.3],[0,0.9,0,0.4],[0.5,1.5,0,0.2],[0.8,1.8,0,0.2],[1.1,1.75,0,0.1]]},{"shape":"fire","a":[1.2,1.75,0],"b":[2.6,0.6,0.5],"size":0.6},{"op":"union","pos":[0,1,0],"rot":[0,90,0],"children":[{"shape":"box","size":0.2},{"shape":"fire","a":[0,0,1],"b":[0,1,1],"size":0.2}]}]}]}""")
        assertEquals(2, s.fires.size); assertEquals(1, s.things.size); val d = s.things[0]; val b = s.fires[0]
        assertTrue("mouth ${b.x} ${d.x + d.hw}", kotlin.math.abs(b.x - (d.x + d.hw)) < 0.25f); assertTrue("points right and down", b.to!![0] > b.x + 0.5f && b.to!![1] < b.y - 0.3f && b.to!![2] < b.z)
        val e = LivingEngine(s, 1920, 1440, 2); val l = IntArray(LivingEngine.LIST); e.setSun(s.sunSide, s.sunHeight); e.lightColours(l); e.movingColours(l, 1.7f); save(File("build/living/fx").apply { mkdirs() }.let { File(it, "breath.ppm") }, e.picture(e.stamp(4), l), 960, 720)
        assertEquals(1, scene("""{"objects":[{"shape":"fire","a":[0,1,2],"b":[2,1,2],"size":0.5}]}""").fires.count { it.to != null })
    }

    @Test fun designsStandOnRocks() {
        fun foot(y: Float) = scene("""{"water":false,"objects":[{"shape":"rock","pos":[0.7,2],"size":[3.4,1.25,2.6]},{"name":"statue","pos":[0.7,$y,2],"height":2,"parts":[{"shape":"box","size":[0.8,2,0.8],"color":"#a01818"}]}]}""").things.first { it.made != null }.let { it.y - it.hh }
        assertEquals("a little above the rock: set down", 0.9f, foot(1.2f), 0.06f); assertEquals("high in the air: stays there", 4f, foot(4f), 0.05f)
        val big = scene("""{"water":false,"objects":[{"shape":"rock","pos":[0.7,2],"size":[3.4,1.25,2.6]},{"name":"dragon","pos":[0.7,1.12,2],"height":3.6,"parts":[{"shape":"box","size":[4,3.6,1],"color":"#a01818"}]}]}""").things
        assertTrue("too big, moved back: ${big[1].z}", big[1].z > 2.5f); assertEquals("its rock comes along", big[1].z, big[0].z, 0.1f); assertEquals(0.9f, big[1].y - big[1].hh, 0.06f)
    }

    @Test fun fireWords() {
        for (w in listOf("fire", "fireA", "campfire", "camp_fire", "Flames 2", "dragonFire")) assertTrue(w, LivingFx.fireWord(w)); for (w in listOf("fireplace", "firefly", "fireworks", "firetruck", null)) assertTrue("$w", !LivingFx.fireWord(w))
        assertEquals(listOf(Effect.FIREWORKS), LivingFx.effects("fireworks")); assertEquals(listOf(Effect.FIREFLIES), LivingFx.effects("fireflies")); assertEquals(listOf(Effect.AURORA), LivingFx.effects("northern lights")); assertEquals(emptyList<Effect>(), LivingFx.effects("house"))
        assertTrue(!scene(beach).live); assertTrue(scene("""{"objects":[{"shape":"fire"}]}""").fires.size == 1)
    }

    @Test fun partsFromPointToPoint() {
        // a beam from the lower left to the upper right, for every long shape, and a thing that stands on another one
        for (sh in listOf("box", "cylinder", "capsule", "cone")) {
            val s = scene("""{"objects":[{"pos":[0,2],"rot":0,"parts":[{"shape":"box","size":[4,0.1,0.1],"pos":[0,0.05,0]},{"shape":"$sh","a":[-1,1,0.5],"b":[1,3,-0.5],"size":[0.3,0,0.3]}]}]}"""); val t = s.things[0]; val m = t.made!!
            fun d(x: Float, y: Float, z: Float) = m.dist(x - 0f, y - t.y, z - (t.z - 2f) * -1f)
            assertTrue("$sh ${d(-0.8f, 1.2f, 0.4f)}", d(-0.8f, 1.2f, 0.4f) < 0.06f); assertTrue(sh, d(0.3f, 2.3f, -0.15f) < 0.06f); assertTrue(sh, d(-0.8f, 2.8f, 0f) > 0.5f); assertTrue("$sh is thin", d(0.35f, 1.65f, 0f) in 0.25f..0.45f)
        }
        val s = scene("""{"water":false,"objects":[{"pos":[0,2],"height":1,"parts":[{"shape":"box","size":[3,1,1],"pos":[0,0.5,0]}]},{"pos":[0,1.2,2],"height":1,"parts":[{"shape":"box","size":[0.5,1,0.5],"pos":[0,0.5,0]}]},{"pos":[1,6,3],"height":1,"parts":[{"shape":"sphere","r":1}]}]}""")
        assertEquals(1f, s.things[1].y - s.things[1].hh, 0.03f); assertTrue(s.things[2].y > 5f)
    }

    @Test fun ownDesignsThrowShadowsAndGlow() {
        val s = scene("""{"time":"day","ground":"snow","water":false,"clouds":0,"objects":[{"pos":[0,2],"rot":0,"parts":[{"shape":"box","size":[1,2,1],"pos":[0,1,0],"color":"#808080"},{"shape":"sphere","r":0.3,"pos":[0,2.3,0],"color":"#ff8020","glow":"night"}]}]}""")
        val e = LivingEngine(s, 640, 480); val l = IntArray(LivingEngine.LIST); val map = e.stamp(2)
        fun ground(x: Float, z: Float): Int { val t = z + 5.5f; return l[map[((e.hz + 1.6f / t * e.f).toInt()) * 640 + (320 + x / t * e.f).toInt()]] and 255 }
        e.setSun(-1.2f, 0.6f); e.lightColours(l); assertTrue("shadow ${ground(1.4f, 1.6f)} open ${ground(-1.6f, 1f)}", ground(1.4f, 1.6f) < ground(-1.6f, 1f) - 40)
        e.setSun(0.2f, -0.5f); e.lightColours(l); assertTrue("lamp ${ground(0f, 0.6f)} far ${ground(-3f, 0f)}", ground(0f, 0.6f) > ground(-3f, 0f) + 15)
    }

    @Test fun brokenOwnDesignsDoNotCrash() {
        for (p in listOf("[]", "[{}]", "[1,\"x\"]", """[{"shape":"plane"}]""", """[{"shape":"wing","size":2}]""", """[{"op":"subtract","children":[{"shape":"box"},{"shape":"box","size":3}]}]""", """[{"shape":"extrude","points":[[0,0]]}]""",
            """[{"shape":"sphere","r":1e9}]""", """[{"shape":"box","size":[0,0,0],"color":"nope","pattern":"plaid","rot":"left"}]""", """[{"shape":"torus","size":[2,0.4],"twist":3,"bend":1,"ring":99,"mirror":"y","displace":0.1}]""")) {
            val s = scene("""{"objects":[{"pos":[0,1],"parts":$p}]}"""); LivingEngine(s, 160, 120).stamp(2)
        }
        val many = (0 until 400).joinToString(",") { """{"shape":"box","size":0.1,"pos":[${it % 20 * 0.1},${it / 20 * 0.1},0],"color":"#${"%06x".format(it * 4000)}"}""" }
        val d = Diagnostics(); val s = scene("""{"objects":[{"pos":[0,1],"parts":[$many]}]}""", d); assertTrue(d.summary(9).contains("pieces")); LivingEngine(s, 160, 120).stamp(2)
    }

    @Test fun everyNumberHasAColour() {
        for (j in listOf(robot, beach, field, snow, eight, alps, lake, palms, meadow, ruins, city, "{}")) {
            val e = LivingEngine(scene(j), 640, 360)
            assertTrue("list fits: ${e.total}", e.total <= LivingEngine.LIST)
            val list = IntArray(LivingEngine.LIST); e.setSun(0.3f, 0.5f); e.lightColours(list); e.movingColours(list, 1f)
            val map = e.stamp(3)
            for (v in map) { val id = v; assertTrue(id < e.total); assertTrue("number $id has no colour", list[id] != 0) }
        }
    }

    @Test fun stampIsTheSameOnAnyNumberOfThreads() {
        val s = scene(beach); assertArrayEquals(LivingEngine(s, 320, 200).stamp(1), LivingEngine(s, 320, 200).stamp(5))
    }

    @Test fun sharedLightWorkGivesTheSameColours() {
        for (j in listOf(beach, alps, palms, ruins, robot)) {
            val s = scene(j); val one = IntArray(LivingEngine.LIST); val four = IntArray(LivingEngine.LIST)
            LivingEngine(s, 640, 360).let { it.setSun(0.4f, 0.5f); it.lightColours(one) }
            for (p in 0..3) LivingEngine(s, 640, 360).let { it.setSun(0.4f, 0.5f); it.lightColours(four, p, 4) }
            assertArrayEquals(one, four)
            // interlaced: two half turns make a whole one
            val halves = IntArray(LivingEngine.LIST); for (first in 0..1) for (c in 0..3) LivingEngine(s, 640, 360).let { it.setSun(0.4f, 0.5f); it.lightColours(halves, c * 2 + first, 8) }
            assertArrayEquals(one, halves)
        }
    }

    @Test fun readyMadeCityShapes() {
        val d = Diagnostics(); val s = scene(ruins, d)
        assertEquals(TreeKind.DEAD, s.treeKind); assertEquals(8, s.things.size)      // each ruin brings its rubble
        assertEquals(2, s.things.count { it.pattern == Pattern.RUIN }); assertEquals(2, s.things.count { it.pattern == Pattern.BUILDING })
    }

    @Test fun windowsLightUpAtNight() {
        val s = scene(city); val e = LivingEngine(s, 640, 360); val b = e.blocks[0]; val l = IntArray(LivingEngine.LIST)
        fun red(id: Int) = l[id] and 255
        val mid = ((2 * b.n + b.n / 2) * b.n + b.n / 2) * b.mats + b.at
        e.setSun(0.2f, -0.5f); e.lightColours(l); assertTrue("lit window ${red(mid + 3)} dark ${red(mid + 2)}", red(mid + 3) > red(mid + 2) + 100)
        e.setSun(-0.8f, 0.85f); e.lightColours(l); assertTrue(red(mid + 3) - red(mid + 2) < 10)
    }

    @Test fun messyInputStillDraws() {
        val d = Diagnostics()
        val s = scene("""{"time":"teatime","ground":"lava","objects":[{"shape":"dragon"},"nope",{"shape":"sphere","color":"notacolour","size":-4},{"shape":"cube","pos":[900,900]}]}""", d)
        assertEquals(2, s.things.size); assertTrue(d.summary(20).contains("dragon"))
        LivingEngine(s, 200, 400).stamp(2)
    }

    // pictures to look at: app/build/living/*.ppm
    @Test fun pictures() {
        val dir = File("build/living").apply { mkdirs() }
        for ((name, j) in listOf("beach" to beach, "field" to field, "snow" to snow, "eight" to eight, "alps" to alps, "lake" to lake, "palms" to palms, "meadow" to meadow, "ruins" to ruins, "city" to city, "robot" to robot)) {
            val s = scene(j); val e = LivingEngine(s, 3840, 2160, 4); val list = IntArray(LivingEngine.LIST)
            val t0 = System.nanoTime(); val map = e.stamp(4); val t1 = System.nanoTime()
            repeat(20) { e.setSun(s.sunSide, s.sunHeight); e.lightColours(list) }; val t2 = System.nanoTime()
            repeat(60) { e.movingColours(list, 1f + it / 30f) }; val t3 = System.nanoTime()
            println("LIVING $name colours=${e.total} stamp=${(t1 - t0) / 1000000}ms light=${(t2 - t1) / 20000}us water=${(t3 - t2) / 60000}us")
            val px = e.picture(map, list)
            File(dir, "$name.ppm").outputStream().buffered().use { o -> o.write("P6\n960 540\n255\n".toByteArray()); for (c in px) { o.write(c shr 16 and 255); o.write(c shr 8 and 255); o.write(c and 255) } }
        }
    }
}
