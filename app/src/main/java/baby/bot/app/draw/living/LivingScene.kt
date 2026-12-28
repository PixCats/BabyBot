package baby.bot.draw.living

import baby.bot.draw.three.Scene3DParser
import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.arr
import baby.bot.draw.core.bool
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.math.Vec3
import baby.bot.draw.registry.Registry
import kotlin.math.sqrt
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

// ============================================================
// Living drawings - the scene the AI describes.
// Small on purpose: what is there, where, what it is made of,
// and where the sun is. Everything unknown gets a default and a
// note, so a small model always gets a picture back.
// ============================================================

enum class Shape { BALL, BOX, CYLINDER, CONE, ROCK, MADE }      // MADE = the AI's own design, see LivingMade
enum class Ground { SAND, GRASS, SNOW, STONE, DIRT }
enum class Pattern { PLAIN, WOOD, STONE, BUILDING, RUIN }   // the last two are boxes with windows; a ruin is a hollow, broken one
enum class Hills { NONE, HILLS, MOUNTAINS }
enum class TreeKind { PINE, ROUND, PALM, DEAD }

class Tree(val x: Float, val z: Float, val h: Float, val r: Float)

class Thing(
    val shape: Shape, val x: Float, val y: Float, val z: Float,   // centre, metres; the ground is y = 0
    val hw: Float, val hh: Float, val hd: Float,                  // half sizes (ball / cylinder / cone: hw = radius)
    val yaw: Float, val color: FloatArray, val metal: Boolean, val pattern: Pattern, val made: Made? = null
) {
    val cy = cos(yaw * PI / 180).toFloat()
    val sy = sin(yaw * PI / 180).toFloat()
    val reach = kotlin.math.sqrt(hw * hw + hh * hh + hd * hd)
}

class LivingScene(
    val ground: Ground, val water: Boolean, val waves: Float, val clouds: Float,
    val sunSide: Float, val sunHeight: Float, val things: List<Thing>, val seed: Int,
    val hills: Hills = Hills.NONE, val trees: List<Tree> = emptyList(), val treeKind: TreeKind = TreeKind.PINE,
    val fires: List<Fire> = emptyList(), val effects: Set<Effect> = emptySet()
) {
    /** Has anything that moves by itself besides water and stars. */
    val live: Boolean = fires.isNotEmpty() || effects.isNotEmpty() || things.any { t -> t.made?.paints?.any { it.move != Move.NONE } == true }

    companion object {
        const val MAX_THINGS = 14
        const val MAX_TREES = 40
        const val MAX_FIRES = 12
        private val TREE_WORDS = mapOf("pine" to TreeKind.PINE, "fir" to TreeKind.PINE, "spruce" to TreeKind.PINE, "palm" to TreeKind.PALM, "oak" to TreeKind.ROUND, "round" to TreeKind.ROUND, "tree" to null, "bush" to TreeKind.ROUND, "dead" to TreeKind.DEAD, "dead tree" to TreeKind.DEAD, "dead-tree" to TreeKind.DEAD, "dead_tree" to TreeKind.DEAD, "bare" to TreeKind.DEAD)
        private val BUILDINGS = setOf("building", "skyscraper", "tower", "apartment", "apartments", "office", "tower-block")

        // name -> azimuth, height (radians); azimuth 0 = in front of the camera
        private val TIMES = mapOf(
            "sunrise" to (-0.35f to 0.10f), "morning" to (-0.9f to 0.45f), "day" to (-0.8f to 0.85f), "noon" to (-0.6f to 1.2f),
            "afternoon" to (0.9f to 0.6f), "sunset" to (0.25f to 0.10f), "dusk" to (0.25f to 0.0f), "night" to (0.2f to -0.5f)
        )
        private val METALS = mapOf(
            "gold" to 0xFFFFDB90.toInt(), "silver" to 0xFFF4F4F2.toInt(), "chrome" to 0xFFECEFF2.toInt(),
            "copper" to 0xFFF2A987.toInt(), "bronze" to 0xFFD9A066.toInt(), "steel" to 0xFFC4C8CC.toInt(), "metal" to 0xFFC4C8CC.toInt()
        )

        fun parse(o: JV.Obj, diag: Diagnostics): LivingScene {
            val m = o.map
            val timeKey = (m["time"].str() ?: "day").trim().lowercase()
            val time = TIMES[timeKey] ?: TIMES.getValue("day").also {
                diag.warn("time", "unknown_time", "Unknown time '$timeKey' - used day.", TIMES.keys.joinToString("|"))
            }
            val sun = m["sun"].obj()?.map
            val side = sun?.get("side").num()?.let { (it * PI / 180).toFloat() } ?: time.first
            val height = sun?.get("height").num()?.let { (it * PI / 180).toFloat() } ?: time.second

            val gk = (m["ground"].str() ?: "sand").trim().lowercase()
            val ground = when (gk) {
                "sand", "beach", "desert" -> Ground.SAND
                "grass", "meadow", "field" -> Ground.GRASS
                "snow", "ice" -> Ground.SNOW
                "stone", "rock", "concrete", "floor" -> Ground.STONE
                "dirt", "earth", "mud", "soil" -> Ground.DIRT
                else -> Ground.SAND.also { diag.warn("ground", "unknown_ground", "Unknown ground '$gk' - used sand.", "sand|grass|snow|stone|dirt") }
            }
            val w = m["water"]
            val water = w.bool() ?: (w.str()?.trim()?.lowercase()?.let { it !in setOf("none", "no", "false", "") } ?: true)

            val hk = m["hills"] ?: m["mountains"]
            val hs = hk.str()?.trim()?.lowercase()
            val hills = when {
                hs != null -> if (hs in setOf("none", "no", "false", "")) Hills.NONE else if (hs == "true") (if (m["hills"] == null) Hills.MOUNTAINS else Hills.HILLS) else if (hs.startsWith("mount") || hs in setOf("snowy", "peaks", "alps")) Hills.MOUNTAINS else Hills.HILLS
                hk.bool() == true -> if (m["hills"] == null) Hills.MOUNTAINS else Hills.HILLS
                else -> Hills.NONE
            }

            val raw = m["objects"].arr()?.list ?: m["things"].arr()?.list ?: emptyList<JV>()
            // ready-made things small models ask for, built from the simple solids
            val placed = ArrayList<Tree>(); var kind: TreeKind? = null; val solids = ArrayList<Thing>(); val fires = ArrayList<Fire>(); val effects = LinkedHashSet<Effect>()
            raw.forEachIndexed { i, v ->
                val o1 = v.obj(); val word = (o1?.map?.get("shape").str() ?: o1?.map?.get("type").str() ?: "").trim().lowercase()
                val sky = if (o1 != null && o1.map["parts"] == null) LivingFx.effects(word) else emptyList()
                if (sky.isNotEmpty()) effects += sky
                else if (o1 != null && o1.map["parts"] == null && (LivingFx.fireWord(word) || word == "torch")) {
                    val a = Scene3DParser.vec3(o1.map["a"] ?: o1.map["from"]); val b = Scene3DParser.vec3(o1.map["b"] ?: o1.map["to"]); val col = o1.map["color"].str()?.let { Colors.parse(it) }?.let { linear(it) }
                    if (a != null && b != null && (b - a).length() > 0.02f) { fires += Fire(a.x, a.y, a.z, (o1.map["size"].num() ?: o1.map["size"].arr()?.list?.firstOrNull().num())?.toFloat()?.coerceIn(0.02f, 14f) ?: 0.6f, (b - a).length(), flame(col), floatArrayOf(b.x, b.y, b.z)); return@forEachIndexed }
                    val p = place(o1, i); val s = size(o1, 1f, 14f); val arr = o1.map["size"].arr() != null; fires += Fire(p[0], p[1], p[2], if (arr) s[0] else s[1] * 0.75f, s[1], flame(o1.map["color"].str()?.let { Colors.parse(it) }?.let { linear(it) }))
                }
                else if (word in TREE_WORDS) {
                    kind = kind ?: TREE_WORDS[word]
                    val p = place(o1!!, i); val s = size(o1, 3f)
                    placed += Tree(p[0], p[2], s[1].coerceIn(0.5f, 12f), (if (o1.map["size"].arr() != null) s[0] / 2 else s[1] * 0.3f).coerceIn(0.2f, 5f))
                } else if (word in setOf("house", "cabin", "hut", "lighthouse")) solids += built(if (word == "lighthouse") word else "house", o1!!, i, diag)
                else if (o1 != null && isMade(o1, word)) made(o1, water, i, diag, solids)?.let { t0 -> val t = settle(t0, solids); val all = t.made!!.paints
                    // flames that belong to it: from its own space into the world
                    for (q in t.made.flames) {
                        fun at(v: Vec3) = floatArrayOf(t.x + v.x * t.cy - v.z * t.sy, t.y + v.y, t.z - v.x * t.sy - v.z * t.cy)
                        val a = at(q.a); val b = at(q.b); val long = (q.b - q.a).length(); fires += Fire(a[0], a[1], a[2], max(q.w, long * 0.24f), long, flame(q.rgb), b) }
                    // a "fire" built of glowing balls: a real flame of that size
                    if (LivingFx.fireWord(o1.map["name"].str()) && Made.allGlow(o1)) fires += Fire(t.x, t.y - t.hh, t.z, 2 * max(t.hw, t.hh * 0.35f), 2.5f * t.hh, flame(all.filter { it.glow > 0f }.maxByOrNull { it.a.sum() }?.a)) else solids += t }
                else if (o1 != null && (word in BUILDINGS || "ruin" in word)) solids += building("ruin" in word, water, o1, i, diag)
                else if (o1 != null && word in setOf("rock", "boulder", "rubble", "debris")) solids += rock(word == "rubble" || word == "debris", o1, i, diag)
                else thing(o1, i, diag)?.let { t ->
                    // models like to add a roof to a house that already has one
                    if (t.shape == Shape.CONE && solids.any { it.shape == Shape.CONE && abs(it.x - t.x) < 0.3f && abs(it.z - t.z) < 0.3f }) diag.warn("objects[$i]", "has_roof", "house and lighthouse already have a roof - extra cone skipped.")
                    else solids += t
                }
            }
            if (solids.size > MAX_THINGS) diag.warn("objects", "too_many", "${solids.size} solid objects - the last ready-made ones were left out, $MAX_THINGS are drawn. The picture is good like this.")
            // too many: its own designs are never left out, the last ready-made ones go first
            while (solids.size > MAX_THINGS) { val at = solids.indexOfLast { it.made == null }; solids.removeAt(if (at >= 0) at else solids.size - 1) }
            val things = solids.toList()
            for (k in listOf("effects", "effect", "weather")) m[k]?.let { v -> (v.arr()?.list?.map { it.str() } ?: listOf(v.str())).forEach { s -> val e = LivingFx.effects(s); if (e.isEmpty() && !s.isNullOrBlank() && k != "weather" && s.trim().lowercase() != "none") diag.warn(k, "unknown_effect", "Unknown effect '$s'.", "fireworks|lightning|rain|snowfall|fireflies|aurora"); effects += e } }
            for (e in listOf("fireworks", "lightning", "rain", "snowfall", "fireflies", "aurora")) if (m[e].bool() == true) effects += LivingFx.effects(e)
            for (a in things.indices) for (c in 0 until a) {
                val p = things[a]; val q = things[c]; val dx = p.x - q.x; val dy = p.y - q.y; val dz = p.z - q.z
                if (dx * dx + dy * dy + dz * dz < 0.04f) diag.warn("objects", "same_place", "Two objects are in the same place, one hides the other. Give them a different pos.")
            }

            // trees: 12, or "palm", or {"count":12,"kind":"palm"}
            val tv = m["trees"]; val tm = tv.obj()?.map
            val tw = tm?.get("kind").str() ?: m["tree"].str() ?: tv.str()
            tw?.trim()?.lowercase()?.let { w1 -> TREE_WORDS.entries.firstOrNull { w1.startsWith(it.key) }?.value?.let { kind = it } }
            val count = (tv.num() ?: tm?.get("count").num() ?: if (tv.bool() == true || tv.str() != null) 12.0 else 0.0).toInt().coerceIn(0, MAX_TREES)
            val k = kind ?: if (ground == Ground.SAND && water && hills == Hills.NONE) TreeKind.PALM else if (ground == Ground.SNOW || hills == Hills.MOUNTAINS) TreeKind.PINE else TreeKind.ROUND
            // no seed given: made from the scene itself, so every scene looks different but reopens the same
            val seed = Math.floorMod(m["seed"].num()?.toInt() ?: o.toJson(false).hashCode(), 997)
            return LivingScene(
                ground, water, (m["waves"].num() ?: 1.0).toFloat().coerceIn(0f, 2f), (m["clouds"].num() ?: 0.5).toFloat().coerceIn(0f, 1f),
                side, height.coerceIn(-0.6f, 1.45f), things, seed, hills, (placed + scatter(count, k, water, things, seed)).take(MAX_TREES), k, fires.take(MAX_FIRES), effects
            )
        }

        // a flame's colour: warm unless it was clearly meant to be blue, green, purple...
        private fun flame(c: FloatArray?): FloatArray { if (c == null || c[0] >= max(c[1], c[2])) return LivingFx.WARM; val m = max(c[1], c[2]); return FloatArray(3) { c[it] / m } }

        // trees left and right, a gap in the middle so the view stays open
        private fun scatter(n: Int, k: TreeKind, water: Boolean, things: List<Thing>, seed: Int): List<Tree> {
            val rnd = java.util.Random(seed * 7919L + 17); val out = ArrayList<Tree>(); var tries = 0
            while (out.size < n && tries++ < n * 60) {
                val z = if (water) 0.3f + 3.4f * rnd.nextFloat() else 2f + 30f * rnd.nextFloat() * rnd.nextFloat()
                val half = (z + 5.5f) * 0.62f; val gap = if (water) 0.42f else 0.2f
                val a = gap + (1 - gap) * rnd.nextFloat(); val x = half * (if (rnd.nextBoolean()) a else -a)
                val h = (if (k == TreeKind.ROUND) 2.6f else 3.4f) * (0.7f + 0.6f * rnd.nextFloat())
                val r = h * when (k) { TreeKind.PINE -> 0.24f; TreeKind.ROUND -> 0.36f; TreeKind.PALM -> 0.42f; TreeKind.DEAD -> 0.36f }
                if (things.any { val dx = it.x - x; val dz = it.z - z; dx * dx + dz * dz < (it.reach + 0.6f) * (it.reach + 0.6f) }) continue
                // keep the view to each object free
                if (things.any { z < it.z && abs(it.x / (it.z + 5.5f) - x / (z + 5.5f)) < (max(it.hw, it.hd) * 1.2f + r * 0.8f) / (z + 5.5f) }) continue
                if (out.any { val dx = it.x - x; val dz = it.z - z; val far = 0.42f * (it.r + r); dx * dx + dz * dz < far * far }) continue
                out += Tree(x, z, h, r)
            }
            return out
        }

        private fun size(o: JV.Obj, usual: Float, most: Float = 12f): FloatArray {
            val sz = o.map["size"]; val l = sz.arr()?.list?.mapNotNull { it.num()?.toFloat() }; val one = (sz.num()?.toFloat() ?: usual)
            val w = (l?.getOrNull(0) ?: one).coerceIn(0.1f, most)
            return floatArrayOf(w, (l?.getOrNull(1) ?: one).coerceIn(0.1f, most), (l?.getOrNull(2) ?: w).coerceIn(0.1f, most))
        }

        // pos: [x, z] on the ground, or [x, up, z] with "up" = height of the underside
        private fun place(o: JV.Obj, i: Int): FloatArray {
            val p = o.map["pos"].arr()?.list?.mapNotNull { it.num()?.toFloat() } ?: listOf(i * 1.8f - 1.5f, 0f)
            return floatArrayOf((p.getOrNull(0) ?: 0f).coerceIn(-30f, 30f), if (p.size >= 3) p[1].coerceIn(0f, 15f) else 0f, (if (p.size >= 3) p[2] else p.getOrNull(1) ?: 0f).coerceIn(-1.5f, 40f))
        }

        private fun colour(o: JV.Obj, i: Int, usual: Int, diag: Diagnostics): FloatArray =
            linear(o.map["color"].str()?.let { Colors.parse(it) ?: run { diag.warn("objects[$i].color", "bad_color", "Unknown colour '$it'."); null } } ?: usual)

        // its own design: "parts", or one of the 3D engine's shapes that has no ready-made version here
        private fun isMade(o: JV.Obj, word: String) = o.map["parts"].arr() != null || o.map["children"].arr() != null ||
            (word !in setOf("ball", "sphere", "orb", "box", "cube", "block", "cylinder", "pillar", "column", "can", "cone", "pyramid", "ground", "floor", "plane") && Registry.find("primitive", word) != null)

        // something placed just above another thing stands on it
        private fun settle(t: Thing, below: List<Thing>): Thing {
            val foot = t.y - t.hh; if (foot < 0.05f) return t; var top = -1f; val m = baby.bot.draw.three.SdfMat()
            for (o in below) for (k in 0 until 9) {
                val x = t.x + (k % 3 - 1) * t.hw * 0.25f - o.x; val z = t.z + (k / 3 - 1) * t.hd * 0.25f - o.z; val lx = x * o.cy - z * o.sy; val lz = x * o.sy + z * o.cy
                if (o.made != null) { val h = o.made.hit(lx, o.hh + 1, -lz, 0f, -1f, 0f, m); if (h > 0f) top = max(top, o.y + o.hh + 1 - h) }
                // a round rock with bumps: feet a little in it look better than feet above it
                else if (o.shape == Shape.ROCK) { val q = 1 - lx * lx / (o.hw * o.hw) - lz * lz / (o.hd * o.hd); if (q > 0f) top = max(top, o.y + o.hh * 0.85f * sqrt(q)) }
                else if (o.shape == Shape.BOX && abs(lx) < o.hw && abs(lz) < o.hd || o.shape == Shape.CYLINDER && x * x + z * z < o.hw * o.hw) top = max(top, o.y + o.hh)
            }
            val gap = foot - top; if (top < 0f || gap <= 0f || gap > max(0.15f, t.hh * 0.5f)) return t
            return Thing(t.shape, t.x, t.y - gap, t.z, t.hw, t.hh, t.hd, t.yaw, t.color, t.metal, t.pattern, t.made)
        }

        // size = wanted height; without it the parts are in metres
        private fun made(o: JV.Obj, water: Boolean, i: Int, diag: Diagnostics, solids: MutableList<Thing>): Thing? {
            val p = place(o, i); val whole = o.map["parts"].arr() != null || o.map["children"].arr() != null; val rot = (o.map["rot"].num() ?: 20.0).toFloat()
            val want = if (!whole) null else (o.map["height"].num() ?: o.map["size"].num() ?: o.map["size"].arr()?.list?.let { it.getOrNull(1) ?: it.getOrNull(0) }.num())?.toFloat()?.coerceIn(0.05f, 40f)
            val b = Made.read(o, "objects[$i]", diag, want) ?: return null; var m = b.made; var low = b.low; var mid = b.mid
            // standing on the ground, unless the AI clearly wanted it in the air or partly buried
            val full = 2 * m.half.y; if (low < -0.15f * full || low in 0f..0.5f) mid = Vec3(mid.x, mid.y - low, mid.z).also { low = 0f }
            // a ship lies in the water, not on it
            if (water && p[2] > 6.5f && p[1] == 0f) mid = Vec3(mid.x, mid.y - 0.07f * full, mid.z)
            // does it fit in the picture? further away, or on a beach smaller
            val far = p[2] - m.half.z * 0.7f + 5.5f; val need = max((p[1] + low + full - 1.6f) / 0.35f, max(m.half.x, m.half.z * 0.7f) / 0.5f)
            if (need > far) {
                val to = if (water) p[2] else (need + m.half.z * 0.7f - 5.5f).coerceIn(p[2], 40f); val x = p[0] * (to + 5.5f) / (p[2] + 5.5f); val k = ((to - m.half.z * 0.7f + 5.5f) / need).coerceIn(0.05f, 1f); 
                // what it stands on goes with it
                if (p[1] > 0.05f) for (n in solids.indices) solids[n].let { b -> if (abs(b.x - p[0]) < b.hw && abs(b.z - p[2]) < b.hd && b.y - b.hh < p[1]) solids[n] = Thing(b.shape, b.x + x - p[0], b.y, b.z + to - p[2], b.hw, b.hh, b.hd, b.yaw, b.color, b.metal, b.pattern, b.made) }
                p[0] = x; p[2] = to
                if (k < 0.999f) { m = Made.scaled(m.sdf, Vec3.ZERO, m.half, k, m.paints, m.flames); mid = mid * k }
                diag.info("objects[$i]", "fitted", "Too big for its place, so it was moved to z ${"%.1f".format(java.util.Locale.US, to)}" + (if (k < 0.999f) " and made ${"%.0f".format(java.util.Locale.US, k * 100)}% of its size." else "."))
            }
            val a = rot * PI / 180; val c = cos(a).toFloat(); val s = sin(a).toFloat()
            return Thing(Shape.MADE, p[0] + mid.x * c - mid.z * s, p[1] + mid.y, p[2] - mid.x * s - mid.z * c, m.half.x, m.half.y, m.half.z, rot, m.paints[0].a, false, Pattern.PLAIN, m)
        }

        // size: one number = height, or [width,height,depth]
        private fun building(ruin: Boolean, water: Boolean, o: JV.Obj, i: Int, diag: Diagnostics): List<Thing> {
            val p = place(o, i); var s = size(o, if (ruin) 4f else 7f, 30f); val arr = o.map["size"].arr() != null
            if (!arr) { val w0 = s[1] * (if (ruin) 0.7f else 0.45f); s = floatArrayOf(w0, s[1], w0) }
            // too tall for the picture: move it back (same place on screen), and what is left over, or on a beach, make it smaller
            val near = p[2] - s[2] * 0.6f + 5.5f; val need = (s[1] + p[1] - 1.6f) / 0.35f
            if (need > near) {
                val to = if (water) p[2] else (need + s[2] * 0.6f - 5.5f).coerceIn(p[2], 40f)
                p[0] *= (to + 5.5f) / (p[2] + 5.5f); p[2] = to
                val k = ((to - s[2] * 0.6f + 5.5f) * 0.35f + 1.6f) / (s[1] + p[1]); if (k < 1f) s = floatArrayOf(s[0] * k, s[1] * k, s[2] * k)
            }
            val h = s[1]; val w = s[0]; val d = s[2]; val rot = (o.map["rot"].num() ?: 25.0).toFloat()
            val box = Thing(Shape.BOX, p[0], p[1] + h / 2, p[2], w / 2, h / 2, d / 2, rot, colour(o, i, if (ruin) 0xFF8A7F72.toInt() else 0xFF9A958C.toInt(), diag), false, if (ruin) Pattern.RUIN else Pattern.BUILDING)
            if (!ruin) return listOf(box)
            val hh = (h * 0.13f).coerceIn(0.2f, 1.1f)
            return listOf(box, Thing(Shape.ROCK, p[0] + w * 0.3f, p[1], p[2] - d * 0.6f, w * 0.48f, hh, w * 0.3f, rot, box.color, false, Pattern.STONE))
        }

        private fun rock(flat: Boolean, o: JV.Obj, i: Int, diag: Diagnostics): Thing {
            val p = place(o, i); val s = size(o, 1f); val arr = o.map["size"].arr() != null
            val hh = (if (arr) s[1] else if (flat) s[0] * 0.6f else s[0] * 0.75f) / 2
            return Thing(Shape.ROCK, p[0], p[1] + (if (flat) 0f else hh * 0.6f), p[2], s[0] / 2, hh, s[2] / 2, (o.map["rot"].num() ?: 25.0).toFloat(), colour(o, i, 0xFF8E8A84.toInt(), diag), false, Pattern.STONE)
        }

        private fun built(word: String, o: JV.Obj, i: Int, diag: Diagnostics): List<Thing> {
            val p = place(o, i); val s = size(o, if (word == "house") 1.8f else 3.4f); val arr = o.map["size"].arr() != null
            val c = o.map["color"].str()?.let { Colors.parse(it) ?: run { diag.warn("objects[$i].color", "bad_color", "Unknown colour '$it'."); null } }
            val mat = (o.map["material"].str() ?: "").trim().lowercase()
            val pat = if (mat.startsWith("wood") || mat == "log") Pattern.WOOD else if (mat in setOf("stone", "rock", "brick")) Pattern.STONE else Pattern.PLAIN
            if (word == "house") {
                val w = s[0]; val h = if (arr) s[1] * 0.55f else w * 0.7f; val roof = if (arr) s[1] * 0.45f else w * 0.6f
                return listOf(
                    Thing(Shape.BOX, p[0], p[1] + h / 2, p[2], w / 2, h / 2, w / 2, (o.map["rot"].num() ?: 25.0).toFloat(), linear(c ?: when (pat) { Pattern.WOOD -> 0xFF9A6236.toInt(); Pattern.STONE -> 0xFF9A9A98.toInt(); else -> 0xFFE8DCC2.toInt() }), false, pat),
                    Thing(Shape.CONE, p[0], p[1] + h + roof / 2, p[2], w * 0.8f, roof / 2, w * 0.8f, 0f, linear(0xFF9C3B2A.toInt()), false, Pattern.PLAIN)
                )
            }
            val h = s[1]; val r = if (arr) s[0] / 2 else h * 0.14f
            return listOf(
                Thing(Shape.CYLINDER, p[0], p[1] + h * 0.4f, p[2], r, h * 0.4f, r, 0f, linear(c ?: 0xFFF2EFE6.toInt()), false, Pattern.PLAIN),
                Thing(Shape.CONE, p[0], p[1] + h * 0.9f, p[2], r * 1.35f, h * 0.1f, r * 1.35f, 0f, linear(0xFFB3261E.toInt()), false, Pattern.PLAIN)
            )
        }

        private fun thing(o: JV.Obj?, i: Int, diag: Diagnostics): Thing? {
            val path = "objects[$i]"
            if (o == null) { diag.warn(path, "bad_object", "Object $i is not a JSON object - skipped."); return null }
            val m = o.map
            val sk = (m["shape"].str() ?: m["type"].str() ?: "ball").trim().lowercase()
            val shape = when (sk) {
                "ball", "sphere", "orb" -> Shape.BALL
                "box", "cube", "block" -> Shape.BOX
                "cylinder", "pillar", "column", "can" -> Shape.CYLINDER
                "cone", "pyramid" -> Shape.CONE
                else -> { diag.warn(path, "unknown_shape", "Unknown shape '$sk' - skipped.", "ball|box|cylinder|cone|rock|rubble|house|lighthouse|building|ruin|tree|pine|palm|dead tree, or your own design: \"parts\":[...]"); return null }
            }
            // size: one number, [width,height] or [width,height,depth]
            val s3 = size(o, 1.5f); val w = s3[0]; var h = s3[1]; var d = s3[2]
            if (shape == Shape.BALL) { h = w; d = w }
            if (shape == Shape.CYLINDER || shape == Shape.CONE) d = w
            val p = place(o, i); val x = p[0]; val up = p[1]; val z = p[2]
            val mat = (m["material"].str() ?: "").trim().lowercase()
            val metalColor = METALS[mat]
            val metal = metalColor != null || m["metal"].bool() == true
            val pattern = when { mat.startsWith("wood") -> Pattern.WOOD; mat in setOf("stone", "rock", "concrete", "marble") -> Pattern.STONE; else -> Pattern.PLAIN }
            val named = m["color"].str()?.let { c -> Colors.parse(c) ?: run { diag.warn("$path.color", "bad_color", "Unknown colour '$c'."); null } }
            val c = named ?: metalColor ?: when (pattern) { Pattern.WOOD -> 0xFFB5794A.toInt(); Pattern.STONE -> 0xFF9A9A98.toInt(); else -> 0xFFD0453A.toInt() }
            return Thing(shape, x, up + h / 2, z, w / 2, h / 2, d / 2, (m["rot"].num() ?: if (shape == Shape.BOX) 25.0 else 0.0).toFloat(), linear(c), metal, pattern)
        }

        fun linear(c: Int) = floatArrayOf(ch(Colors.red(c)), ch(Colors.green(c)), ch(Colors.blue(c)))
        private fun ch(v: Int) = Math.pow(v / 255.0, 2.2).toFloat()
    }
}
