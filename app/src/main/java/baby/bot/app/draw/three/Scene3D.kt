package baby.bot.draw.three

import baby.bot.draw.assets.AssetEnv
import baby.bot.draw.assets.AssetStore
import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.arr
import baby.bot.draw.core.bool
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.math.Mat4
import baby.bot.draw.math.Quat
import baby.bot.draw.math.Rng
import baby.bot.draw.math.Vec3
import baby.bot.draw.registry.Params
import baby.bot.draw.registry.Presets
import baby.bot.draw.registry.Registry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
// scene3d JSON -> typed Scene3D (camera, world, lights, objects as
// SDF trees, terrain, materials, render settings). Every value is
// validated through the registry; anything wrong is a diagnostic and
// a sane default, never a crash.
// ============================================================

class Light3(val type: String, val pos: Vec3, val dir: Vec3, val color: Vec3, val power: Float, val radius: Float)

class World3(
    val skyType: String,
    val sunDir: Vec3, val sunColor: Vec3, val sunPower: Float, val sunSize: Float,
    val zenith: Vec3, val horizon: Vec3, val groundColor: Vec3,
    val ambient: Float,
    val fogDensity: Float, val fogColor: Vec3, val fogHeight: Float,
    val clouds: Float, val stars: Float,
    val moonDir: Vec3, val moonSize: Float,
    val snow: Float, val wet: Float, val windowsLit: Float,
    val exposure: Float, val night: Boolean,
    val transparent: Boolean
)

class Camera3(val pos: Vec3, val target: Vec3, val fov: Float, val aperture: Float, val focus: Float) {
    val forward get() = (target - pos).normalized()
}

class Render3(
    val quality: String, val style: String, val spp: Int,
    val maxSteps: Int, val shadowSteps: Int, val aoSteps: Int, val bounces: Int,
    val exposure: Float?, val outline: Float, val budgetMs: Long, val pathTrace: Boolean
)

class Obj3(val id: String, val label: String, val sdf: Sdf, val bounds: Aabb, val unbounded: Boolean)

class Scene3D(
    val camera: Camera3,
    val world: World3,
    val lights: List<Light3>,
    val objects: List<Obj3>,
    val terrain: TerrainSpec?,
    val materials: MaterialTable,
    val render: Render3,
    val particles: List<JV.Obj>,
    val notes: List<String>,
    val primitives: Int,
    val seed: Long,
    // HDRI, texture layers and glTF models (GLES renderer only)
    val assets: Assets3 = Assets3.NONE
) {
    fun groundAt(x: Float, z: Float): Float = terrain?.heightAt(x, z) ?: if (objects.any { it.label == "ground" }) 0f else -1000f
    fun sceneBounds(): Aabb? = objects.filter { !it.unbounded }.map { it.bounds }.reduceOrNull { a, b -> a.union(b) }
}

object Scene3DParser {

    const val MAX_PRIMITIVES = 900
    const val MAX_LIGHTS = 8

    fun parse(raw: JV.Obj, path: String, diag: Diagnostics, sceneSeed: Long, aspect: Float, assetsOn: Boolean = AssetEnv.ready()): Scene3D {
        Registry.ensureLoaded()
        val notes = ArrayList<String>()
        // free CC0 assets (HDRIs, textures, models, real terrain) picked by the model
        val ac = AssetCollector(assetsOn, diag)
        AssetStore.beginCredits()
        AssetStore.beginNetCount()
        val seed = raw["seed"].num()?.toLong() ?: sceneSeed
        // a scene preset can carry world/camera/objects
        val o = Presets.resolve("scene3d", raw["preset"].str()?.takeIf { Presets.get("scene3d", it) != null }, raw, "$path.preset", diag)

        // ---- world -------------------------------------------------
        val worldPresetName = o["world"].str() ?: o["world"].obj()?.get("preset").str()
            ?: raw["preset"].str()?.takeIf { Presets.get("world3d", it) != null }
        val worldRaw = o["world"].obj() ?: JV.Obj()
        val wj = Presets.resolve("world3d", worldPresetName, worldRaw, "$path.world", diag)
        var particlesJ = (o["particles"].arr()?.list?.mapNotNull { it.obj() } ?: emptyList()) +
            (o["particles"].obj()?.let { listOf(it) } ?: emptyList())
        var world = world(wj, "$path.world", diag, o["render"].obj())
        // realistic scenes pick up free assets by themselves (a photo sky, photo terrain)
        // unless the scene says "assets": false (or "hdri": false / "textures": false)
        val styleR = o["render"].obj()?.get("style").str()?.lowercase() ?: "realistic"
        val autoAssets = assetsOn && styleR in setOf("realistic", "pathtraced") && (o["assets"].bool() ?: true)
        // HDRI sky: real image-based light; its sun becomes the scene's sun
        var hdriJ = wj["hdri"] ?: wj["environment"] ?: wj["env"]
        if (hdriJ == null && autoAssets && !world.night && !world.transparent) {
            autoSky(Registry.norm(wj["time"].str() ?: "afternoon"), (wj["sky"].str() ?: "").lowercase())?.let { id ->
                hdriJ = JV.Str(id)
                notes.add("auto photo sky '$id' (\"hdri\": false turns it off)")
            }
        }
        val hj = hdriJ
        if (hj != null && hj != JV.Null && hj != JV.Bool(false)) {
            val ho = hj.obj()
            val refS = (ho?.get("id") ?: ho?.get("ref") ?: ho?.get("asset") ?: hj).str()
            val ref0 = refS?.let { AssetStore.parseRef(it)?.toString() }
            // a photo with its own sky-only twin: the twin, when the scene brings its own land
            val landHere = o["objects"].arr()?.list?.any { genName(it.obj() ?: JV.Obj()) == "terrain" } == true
            // no twin: a real open-sky photo for the time of day, not a gradient painted in
            // the place photo's colours (that read as a flat fake sky)
            val ref = ref0?.let { r -> if (landHere && (ho?.get("background") ?: wj["hdriBackground"]) == null && AssetStore.hdriIsSky(r) == false)
                AssetStore.pureSkyOf(r)?.also { p -> notes.add("HDRI '$r' -> its sky-only version '$p' (the scene has its own land)") }
                    ?: autoSky(Registry.norm(wj["time"].str() ?: "afternoon"), (wj["sky"].str() ?: "").lowercase())?.also { p -> notes.add("HDRI '$r' is a photo of a place - open sky '$p' used instead (the scene has its own land; \"background\": true keeps the photo)") }
                    ?: r else r }
            if (ref == null) diag.warn("$path.world.hdri", "bad_hdri", "hdri needs an asset id like \"polyhaven:kloppenheim_06\".", "find one with draw_catalog kind=asset type=hdri")
            else {
                val rot = (ho?.get("rotate") ?: ho?.get("rotation") ?: wj["hdriRotation"]).num()?.toFloat() ?: 0f
                val inten = ((ho?.get("intensity") ?: wj["hdriIntensity"]).num()?.toFloat() ?: 1f).coerceIn(0.01f, 100f)
                // an HDRI shot inside a forest / street shows as a pasted photo behind a
                // scene with its own terrain: then it only lights the scene, and the
                // background is a sky in the photo's own colours (fades into the fog)
                val bgSet = (ho?.get("background") ?: wj["hdriBackground"]).bool()
                val ownLand = o["objects"].arr()?.list?.any { genName(it.obj() ?: JV.Obj()) == "terrain" } == true
                val bg = bgSet ?: if (ownLand && AssetStore.hdriIsSky(ref) == false) {
                    notes.add("HDRI '$ref' is a photo of a place, not open sky - used for light only, the background is a matching sky (\"background\": true shows the photo)")
                    false
                } else true
                val res = ho?.get("res").str()?.lowercase()?.takeIf { it in setOf("1k", "2k", "4k") } ?: "2k"
                val blur = (ho?.get("blur").num()?.toFloat() ?: 0f).coerceIn(0f, 1f)
                ac.env(ref, res, rot, inten, bg, blur, "$path.world.hdri")?.let { e ->
                    world = envWorld(world, e, wj)
                    notes.add("HDRI sky '${e.ref}'" + if (e.map.sunDir != null) " (sun from the HDRI)" else " (no distinct sun)")
                }
            }
        }
        // fireflies glow only at night: in daylight they were floating dots ("stars by day")
        val dayDrop = if (!world.night) particlesJ.filter { Registry.norm(it["preset"].str() ?: "") in setOf("fireflies", "stars") } else emptyList()
        if (dayDrop.isNotEmpty()) {
            particlesJ = particlesJ - dayDrop.toSet()
            notes.add("particles ${dayDrop.joinToString("/") { it["preset"].str() ?: "?" }} dropped - they only show at night")
        }
        // snow particles that stick turn on snow cover
        if (particlesJ.any { (it["collide"].obj()?.get("mode").str() ?: it["collide"].str()) == "stick" && isSnowy(it) } && world.snow < 0.6f) {
            world = copyWorld(world, snow = 0.7f)
            notes.add("sticking snow -> snow cover on")
        }

        val mats = MaterialTable()
        mats.resolver = { m -> ac.resolve(m) }
        mats.id("paint")   // id 0 = fallback
        val g = GenCtx(mats, diag, world.snow, world.wet, world.windowsLit, world.night)

        // ---- objects: pass 1 (terrain + streets + positions) --------
        val objsJ = o["objects"].arr()?.list?.mapNotNull { it.obj() } ?: emptyList()
        if (objsJ.size > 120) diag.warn("$path.objects", "too_many_objects", "More than 120 objects - the rest were dropped.", "use repeat/scatter for many copies")
        val list = objsJ.take(120)
        var terrainJ: JV.Obj? = null
        val streets = LinkedHashMap<String, List<Vec3>>()
        val positions = ArrayList<Vec3>()
        // streets, houses, cars, people...: they get a level plateau. A lake, rocks, trees
        // or the camera alone don't - they flattened a 60-110 m disc into every valley
        val settle = ArrayList<Vec3>()
        list.forEachIndexed { i, oj ->
            when (genName(oj)) {
                "terrain" -> if (terrainJ == null) terrainJ = oj else diag.warn("$path.objects[$i]", "second_terrain", "Only one terrain per scene - extra ignored.")
                "street" -> pathPoints(oj["path"] ?: oj["points"])?.let { pts -> streets[oj["id"].str() ?: "street${streets.size}"] = pts; positions.addAll(pts); settle.addAll(pts) }
                else -> vec3(oj["pos"] ?: oj["position"] ?: oj["at"])?.let { positions.add(it); if (isSettlement(oj)) settle.add(it) }
            }
        }
        // the camera stands on the same plateau as the village
        val camPos = o["camera"].obj()?.let { cj -> vec3(cj["pos"]) }
        o["camera"].obj()?.let { cj -> vec3(cj["pos"])?.let { positions.add(it); if (settle.isNotEmpty()) settle.add(it) }; vec3(cj["lookAt"] ?: cj["target"])?.let { positions.add(it); if (settle.isNotEmpty()) settle.add(it) } }
        val terrainBase = terrainJ?.let terrainLet@{ tj ->
            val e = Registry.find("generator", "terrain")
            val p = Params(e, tj, "$path.terrain", diag, OBJ_KEYS)
            realTerrain(tj, positions, ac, diag, "$path.terrain", seed, camPos)?.let { return@terrainLet it }
            val style = p.choice("style")
            // a realistic landscape gets real mountains on its own: a generated valley / range /
            // hills is swapped for the elevation of a real valley floor (AWS terrain tiles),
            // picked by the seed. Generated noise mountains read as fake. "real": false keeps them.
            val realistic = (o["render"].obj()?.get("style").str() ?: "realistic") in setOf("realistic", "pathtraced")
            // pure landscapes only: a village / street needs the level plateau generated land gives
            if (autoAssets && realistic && settle.isEmpty() && tj["real"] != JV.Bool(false) && style in setOf("valley", "mountains", "hills") && AssetEnv.net != null) {
                val list0 = AUTO_PLACES[style] ?: AUTO_PLACES["valley"]!!
                val pick = list0[(((tj["seed"].num()?.toLong() ?: seed) % list0.size + list0.size) % list0.size).toInt()]
                val auto = JV.Obj(linkedMapOf("real" to JV.Obj(linkedMapOf("lat" to JV.Num(pick.second), "lon" to JV.Num(pick.third),
                    "size" to JV.Num(if (style == "hills") 4000.0 else 7000.0), "label" to JV.Str(pick.first), "face" to JV.Bool(true)))))
                val camLook = o["camera"].obj()?.let { cj -> val a = vec3(cj["pos"]); val b = vec3(cj["lookAt"] ?: cj["target"]); if (a != null && b != null) a to b else null }
                realTerrain(auto, positions, ac, diag, "$path.terrain", seed, camPos, camLook)?.let { t ->
                    notes.add("terrain: real elevation of ${pick.first} (generated '$style' swapped for real mountains; \"real\": false keeps the generated one)")
                    return@terrainLet t
                }
            }
            // "size": half extent, or [width, depth] in metres (models write both)
            val sizeArr = tj["size"].arr()?.list?.mapNotNull { it.num()?.toFloat() }
            val size = (if (sizeArr != null && sizeArr.isNotEmpty()) sizeArr.max() / 2f else p.numOr("size", 140f)).coerceIn(10f, 2000f)
            val height = p.numOr("height", when (style) { "mountains" -> 40f; "valley" -> 45f; "flat" -> 1f; "dunes" -> 6f; else -> 10f })
            val scale = p.numOr("scale", when (style) { "mountains" -> 60f; "valley" -> 55f; "dunes" -> 25f; else -> 40f })
            val tseed = (tj["seed"].num()?.toFloat() ?: (seed % 1000).toFloat())
            val raw0 = TerrainSpec(style, height, scale, 0f, size, tseed, 0f, Vec3.ZERO)
            // flatten a plateau under the village so houses don't sink or float
            var flatR = 0f; var flatC = Vec3.ZERO; var base = 0f
            if (settle.isNotEmpty() && p.flag("flatten")) {
                val cx = settle.map { it.x }.average().toFloat(); val cz = settle.map { it.z }.average().toFloat()
                flatR = (settle.maxOf { sqrt((it.x - cx) * (it.x - cx) + (it.z - cz) * (it.z - cz)) } + 7f).coerceAtMost(size * 0.6f)
                // shift the land so the plateau is at y = 0: positions written for flat ground stay right
                base = -raw0.heightAt(cx, cz)
                flatC = Vec3(cx, 0f, cz)
            } else if (camPos != null) {
                // a pure landscape keeps all its relief; the ground under the camera is y = 0,
                // so the camera's height stays its height above the ground
                base = -raw0.heightAt(camPos.x, camPos.z)
            }
            TerrainSpec(style, height, scale, base, size, tseed, flatR, flatC)
        }
        // lakes and rivers: a shape each (a river along its path, a lake inside its
        // outline - a natural one when only a size is given), digging its own bed on
        // generated land at a level its banks hold
        val waterAt = HashMap<Int, WaterShape>()
        val waterLvl = HashMap<Int, Float>()
        list.forEachIndexed { i, oj ->
            if (genName(oj) != "water") return@forEachIndexed
            waterAt[i] = waterShape(oj, i, terrainBase, seed, diag, "$path.objects[$i]")
            waterLvl[i] = oj["level"].num()?.toFloat() ?: Float.NaN
        }
        val terrain = terrainBase?.let { t ->
            if (waterAt.isEmpty()) return@let t
            val beds = ArrayList<WaterShape>()
            for ((i, w) in waterAt.entries.toList()) {
                val bx = w.box
                if (bx[2] - bx[0] > 400f || bx[3] - bx[1] > 400f) continue
                // lowest point of the shore: the water can't stand higher than that
                var shore = Float.MAX_VALUE
                for ((x, z) in shorePoints(w)) shore = min(shore, t.heightAt(x, z))
                val auto = shore - 0.15f
                val asked = waterLvl[i] ?: Float.NaN
                val lvl = if (asked.isNaN()) auto else if (asked > auto + 0.05f) {
                    notes.add("water '${list[i]["id"].str() ?: "o$i"}': level ${"%.1f".format(asked)} is above its banks - lowered to ${"%.1f".format(auto)}")
                    auto
                } else asked
                waterLvl[i] = lvl
                val ws = w.withLevel(lvl)
                waterAt[i] = ws
                beds.add(ws)
            }
            if (beds.isEmpty()) t else t.withBeds(beds)
        }
        // the water for scatter tests (exact distance, not its bounding box) and for
        // keeping houses out of it; seas are left out (the shore is the land's edge)
        val waterShapes = waterAt.values.filter { val b = it.box; b[2] - b[0] <= 400f && b[3] - b[1] <= 400f }
        // a house / car / figure placed in the water moves to the nearest dry spot
        fun outOfWater(x: Float, z: Float, r: Float): FloatArray? {
            fun wet(px: Float, pz: Float) = waterShapes.any { it.dist(px, pz) < r + 0.5f }
            if (!wet(x, z)) return null
            for (step in 1..300) {
                val d = step * 0.75f
                for (k in 0 until 16) {
                    val a = k * (2f * PI.toFloat() / 16f)
                    val px = x + cos(a) * d; val pz = z + sin(a) * d
                    if (!wet(px, pz)) return floatArrayOf(px, pz)
                }
            }
            return null
        }
        fun groundY(x: Float, z: Float) = terrain?.heightAt(x, z) ?: 0f
        terrain?.hf?.let { hf -> notes.add("real terrain '${hf.label}': ground y ${"%.0f".format(hf.minH + terrain.shift)}..${"%.0f".format(hf.maxH + terrain.shift)} m over x,z +-${"%.0f".format(terrain.size)} (centre y=0)") }
        // kilometre-scale real terrain: thin aerial haze instead of village fog
        if (terrain?.real == true && wj["fog"] == null) world = copyFog(world, 0.00009f, 0.0009f)
        // the fog a model writes is often far too thick for the land it covers (a
        // "misty" example turned whole forests white): over a landscape the far edge
        // keeps about 70% of its colour unless the fog is asked thick
        // ("fog":{"thick":true} or a density of 0.2 and up)
        terrain?.let { t ->
            val fj = wj["fog"].obj()
            val thick = fj?.get("thick").bool() == true || world.fogDensity >= 0.2f
            val reach = t.size * 1.5f
            // real mountains are km away under a bright sky: thinner still (a pale band hid them)
            val cap = (if (t.real) 0.2f else 0.35f) / reach.coerceAtLeast(10f)
            if (!thick && !world.night && world.fogDensity > cap * 1.05f) {
                notes.add("fog ${"%.4f".format(world.fogDensity)} is thicker than this ${"%.0f".format(t.size * 2)} m landscape can take - thinned to ${"%.4f".format(cap)} (\"fog\":{\"thick\":true} keeps it)")
                world = copyFog(world, cap, world.fogHeight)
            }
        }

        // ---- objects: pass 2 (build) ---------------------------------
        val objects = ArrayList<Obj3>()
        val lights = ArrayList<Light3>()
        val defs = HashMap<String, Sdf.Def>()
        var prims = 0
        var hasGround = false
        // x0,z0,x1,z1,soft of placed things (scatter avoids them). soft = 1 for plants and
        // trees: grass, ferns and rocks grow under them, only trees keep apart from them.
        // Before, every model's whole box blocked the ground (a Poly Haven tree file is a
        // row of trees ~26 x 19 m) and grass came out "0 of 200".
        val obstacles = ArrayList<FloatArray>()
        var sdfScatters = 0
        val swapNoted = HashSet<String>()
        fun addModelObstacles(placed: List<MeshInst>, ref: String?) {
            val veg = ref != null && isVegetation(ref)
            placed.forEach { mi ->
                val b = mi.bounds
                if (veg) {
                    // trunks stand in the middle of the box: keep 40% of it
                    val cx = (b.min.x + b.max.x) / 2; val cz = (b.min.z + b.max.z) / 2
                    val hx = (b.max.x - b.min.x) * 0.2f; val hz = (b.max.z - b.min.z) * 0.2f
                    obstacles.add(floatArrayOf(cx - hx, cz - hz, cx + hx, cz + hz, 1f))
                } else if (max(b.max.x - b.min.x, b.max.z - b.min.z) > 15f) {
                    // a huge model (cliff, mountain scan, ruin) sits on its middle, not its whole box -
                    // two 34 m cliffs once blocked nearly all the ground cover of a valley
                    val cx = (b.min.x + b.max.x) / 2; val cz = (b.min.z + b.max.z) / 2
                    val hx = (b.max.x - b.min.x) * 0.25f; val hz = (b.max.z - b.min.z) * 0.25f
                    obstacles.add(floatArrayOf(cx - hx, cz - hz, cx + hx, cz + hz, 0f))
                } else obstacles.add(floatArrayOf(b.min.x - 0.5f, b.min.z - 0.5f, b.max.x + 0.5f, b.max.z + 0.5f, 0f))
            }
        }

        fun addObj(id: String, label: String, sdf: Sdf, unbounded: Boolean = false) {
            val n = sdf.countNodes()
            if (prims + n > MAX_PRIMITIVES) {
                diag.warn("$path.objects", "too_complex", "Scene is too complex ($MAX_PRIMITIVES primitive limit) - '$label' dropped.", "fewer objects, or repeat/scatter")
                return
            }
            prims += n
            val b = sdf.bounds()
            objects.add(Obj3(id, label, sdf, b, unbounded))
            if (!unbounded && b.isFinite() && label != "street" && label != "water") obstacles.add(floatArrayOf(b.min.x - 0.5f, b.min.z - 0.5f, b.max.x + 0.5f, b.max.z + 0.5f, if (label == "tree") 1f else 0f))
        }

        terrain?.let { t ->
            // a scene full of trees gets a forest floor, not a meadow
            val treeCount = list.sumOf { oj ->
                val isTree = genName(oj) == "tree" || ((oj["model"] ?: oj["asset"]).str()?.lowercase()?.let { r -> listOf("tree", "pine", "fir", "spruce", "oak", "birch").any { r.contains(it) } } == true)
                if (!isTree) 0 else (oj["scatter"].obj()?.get("count").num()?.toInt() ?: oj["repeat"].obj()?.get("count").num()?.toInt() ?: 1)
            }
            val tl = terrainJ?.let { terrainTextures(it, world, t, ac, diag, "$path.terrain", autoAssets, treeCount >= 8) } ?: emptyList()
            val tm = mats.id(Materials3D.find("terrain")!!.copy(snow = world.snow, texLayers = tl, texTile = tl.map { l -> if (l >= 0) ac.tileOf(l) else 0f }))
            addObj("terrain", "terrain", Sdf.Mat(Sdf.Terrain(t), tm), unbounded = true)
            hasGround = true
        }

        list.forEachIndexed { i, oj ->
            val op = "$path.objects[$i]"
            val id = oj["id"].str() ?: "o$i"
            val gen = genName(oj)
            try {
                // realistic scenes: a built-in tree / rock becomes a real model that is
                // on the phone (or light to download), so photo trees don't stand next
                // to cartoon ones. "builtin": true (or scene "assets": false) keeps it.
                val upgraded = gen != null && autoAssets && (gen == "tree" || gen == "rock") && oj["builtin"].bool() != true && oj["model"] == null && run swap@{
                    val pe = Params(Registry.find("generator", gen), oj, op, Diagnostics(), OBJ_KEYS)
                    val species = if (gen == "tree") pe.choice("species") else "rock"
                    val count = (oj["scatter"].obj()?.get("count").num() ?: oj["repeat"].obj()?.get("count").num() ?: 1.0).toInt().coerceIn(1, AssetCollector.MAX_MESH_INSTANCES)
                    val hit = baby.bot.draw.assets.AssetPlanner.substitute(gen, species, count) ?: run {
                        // say so: the user sees cartoon trees and should know why
                        if (swapNoted.add("$gen/$species")) notes.add("built-in $gen${if (gen == "tree") " ($species)" else ""} kept: no Poly Haven model for it was found (offline, or none matches) - \"model\" with an id from draw_catalog places one directly")
                        return@swap false
                    }
                    val defH = if (gen == "rock") pe.numOr("size", 1.2f) else pe.numOr("height", when (species) { "pine" -> 8f; "birch" -> 9f; "palm" -> 8f; "dead" -> 6f; "bush" -> 1.3f; else -> 7f })
                    // it is scaled by height: something much wider than tall is no standing tree
                    if (gen == "tree" && species != "bush") ac.model(hit.ref, op)?.let { md ->
                        val wide = max(md.bmax.x - md.bmin.x, md.bmax.z - md.bmin.z); val tall = md.bmax.y - md.bmin.y
                        if (wide > tall * 1.8f) { if (swapNoted.add("$gen/$species")) notes.add("built-in $gen ($species) kept: model '${hit.ref}' is lying down, not a standing tree"); return@swap false }
                    }
                    val m = LinkedHashMap(oj.map)
                    listOf("gen", "generator", "type", "species", "size", "roughness", "material", "height").forEach { m.remove(it) }
                    m["model"] = JV.Str(hit.ref)
                    m["height"] = JV.Num(defH.toDouble())
                    val placed = models(JV.Obj(m), i, op, id, ac, diag, streets, list, obstacles, o["camera"].obj(), seed, waterShapes) { x, z -> groundY(x, z) }
                    addModelObstacles(placed, hit.ref)
                    if (placed.isEmpty()) notes.add("built-in $gen kept: model '${hit.ref}' could not be placed (download failed or no room)")
                    if (placed.isNotEmpty()) notes.add("built-in $gen${if (gen == "tree") " ($species)" else ""} -> model '${hit.ref}' x${placed.size}" +
                        (if (!hit.local && hit.tris > AssetStore.HEAVY_TRIS) " (big scan: ~${hit.tris * 52 / 1_000_000} MB first download, then kept on the phone)" else "") + " (\"builtin\": true keeps the built-in one)")
                    placed.isNotEmpty()
                }
                when {
                    upgraded -> {}
                    gen == "terrain" -> {}
                    gen == "model" || oj["model"] != null || (gen == null && oj["asset"] != null) -> {
                        val placed = models(oj, i, op, id, ac, diag, streets, list, obstacles, o["camera"].obj(), seed, waterShapes) { x, z -> groundY(x, z) }
                        addModelObstacles(placed, (oj["model"] ?: oj["asset"]).str())
                    }
                    gen == "street" -> {
                        val pts = pathPoints(oj["path"] ?: oj["points"]) ?: run { diag.warn(op, "no_path", "street needs \"path\":[[x,y,z],...]"); return@forEachIndexed }
                        val e = Registry.find("generator", "street")
                        val p = Params(e, oj, op, diag, OBJ_KEYS)
                        addObj(id, "street", street(pts.map { Vec3(it.x, groundY(it.x, it.z) + 0.02f, it.z) }, p, g))
                    }
                    gen == "water" -> {
                        val e = Registry.find("generator", "water")
                        val p = Params(e, oj, op, diag, OBJ_KEYS + setOf("path", "points", "outline", "shore", "width"))
                        val w = waterAt[i]!!
                        val wl = waterLvl[i] ?: Float.NaN
                        val lvl = if (!wl.isNaN()) wl else if (terrain?.real == true) terrain.base + 0.5f else if (terrain != null) terrain.height * 0.2f else 0.02f
                        val wm = mats.id(Materials3D.parse(oj["material"], "$op.material", diag, "water"))
                        val bx = w.box
                        val cx = (bx[0] + bx[2]) / 2; val cz = (bx[1] + bx[3]) / 2
                        val hx = (bx[2] - bx[0]) / 2; val hz = (bx[3] - bx[1]) / 2
                        val plane = if (w.kind == WaterShape.BOX) Sdf.WaterPlane(lvl, hx, hz) else Sdf.WaterPlane(lvl, hx + 0.5f, hz + 0.5f, w.withLevel(lvl), cx, cz)
                        addObj(id, "water", Sdf.Mat(plane, wm).at(cx, 0f, cz), unbounded = max(hx, hz) > 200f)
                        // scatter keeps out of the water itself: boxes along a river / inside a lake
                        // (built-in scatter takes boxes; model scatter checks the exact shape)
                        if (w.kind == WaterShape.BOX && max(hx, hz) <= 200f) obstacles.add(floatArrayOf(bx[0] - 0.5f, bx[1] - 0.5f, bx[2] + 0.5f, bx[3] + 0.5f, 0f))
                        if (w.kind != WaterShape.BOX) waterBoxes(w).forEach { b -> obstacles.add(floatArrayOf(b[0], b[1], b[2], b[3], 2f)) }
                        if (w.kind == WaterShape.RIVER) notes.add("river '$id': ${"%.0f".format(w.half * 2)} m wide along ${w.n} points, level ${"%.1f".format(lvl)}")
                        else if (w.kind == WaterShape.LAKE) notes.add("lake '$id': ${"%.0f".format(hx * 2)} x ${"%.0f".format(hz * 2)} m natural shore, level ${"%.1f".format(lvl)}")
                    }
                    gen != null -> {
                        val e = Registry.find("generator", gen)
                        val p = Params(e, oj, op, diag, OBJ_KEYS)
                        // only street / rock / water take a "material"; a photo texture on a
                        // built-in tree or house was dropped without a word before
                        if (oj["material"] != null && gen != "rock") {
                            val mt = oj["material"].obj()?.let { mo -> (mo["texture"] ?: mo["tex"]).str() } ?: oj["material"].str()
                            val kind = mt?.let { AssetStore.typeOf(it) }
                            diag.warn("$op.material", "material_ignored", "The built-in '$gen' has its own materials - \"material\" is ignored." +
                                (if (kind == "model") " '$mt' is a 3D MODEL: place it as its own object {\"model\":\"$mt\",\"scatter\":{...}}." else ""),
                                if (gen == "tree") "for photo-real trees use {\"model\":\"polyhaven:<tree id>\"} (draw_catalog kind=plan)" else null)
                        }
                        val rep = oj["repeat"].obj()
                        val scat = oj["scatter"].obj()
                        val baseSeed = (oj["seed"].num()?.toLong() ?: (seed * 1009 + i * 7919L))
                        when {
                            rep != null && (rep["along"] != null) -> {
                                val street = rep["along"].str()?.let { streets[it] } ?: streets.values.firstOrNull()
                                if (street == null) { diag.warn("$op.repeat", "no_street", "repeat.along needs a street object."); return@forEachIndexed }
                                val count = (rep["count"].num() ?: 6.0).toInt().coerceIn(1, 40)
                                val side = rep["side"].str() ?: "both"
                                val jit = rep["jitter"].num()?.toFloat()?.coerceIn(0f, 1f) ?: 0.25f
                                val rseed = rep["seed"].num()?.toLong() ?: baseSeed
                                val rr = Rng(rseed)
                                val streetW = (list.firstOrNull { genName(it) == "street" }?.get("width").num()?.toFloat() ?: 4f)
                                val variants = min(4, count)
                                val built = (0 until variants).map { k -> Generators.build(gen, p, g, rseed * 31 + k, op)!! }
                                val placements = alongPath(street, count, side, streetW, built.maxOf { it.halfZ }, jit, rr)
                                val camXZ = vec3(o["camera"].obj()?.get("pos"))
                                placements.forEachIndexed { k, pl ->
                                    val gout = built[k % variants]
                                    // never put a house where the camera stands
                                    if (camXZ != null && kotlin.math.abs(camXZ.x - pl.first.x) < gout.halfX + 1f && kotlin.math.abs(camXZ.z - pl.first.z) < gout.halfX + 1f) {
                                        notes.add("skipped a '$gen' where the camera stands")
                                        return@forEachIndexed
                                    }
                                    val key = "$gen#${rseed}#${k % variants}"
                                    val def = defs.getOrPut(key) { Sdf.Def(key, gout.sdf) }
                                    val y = groundY(pl.first.x, pl.first.z)
                                    val inst = Sdf.Xform(Sdf.Ref(def), Vec3(pl.first.x, y, pl.first.z), Quat.axisAngle(Vec3.UP, pl.second), 1f)
                                    addObj("$id.$k", gen, inst)
                                    gout.lights.forEach { l -> lights.add(Light3("point", inst.m.point(l.pos), Vec3.UP, l.color, l.power, l.radius)) }
                                }
                            }
                            scat != null -> {
                                val area = scat["area"].arr()?.list?.mapNotNull { it.arr()?.list?.mapNotNull { n -> n.num()?.toFloat() } }
                                val x0 = area?.getOrNull(0)?.getOrNull(0) ?: -20f; val z0 = area?.getOrNull(0)?.getOrNull(1) ?: -20f
                                val x1 = area?.getOrNull(1)?.getOrNull(0) ?: 20f; val z1 = area?.getOrNull(1)?.getOrNull(1) ?: 20f
                                val count = (scat["count"].num() ?: 20.0).toInt().coerceIn(1, 4000)
                                val variants = if (count >= 12) 3 else 1
                                val sseed = scat["seed"].num()?.toLong() ?: baseSeed
                                // the tree / rock shapes come from the generator's settings, so seven
                                // pine scatters share one set of shapes (each set is a function in the
                                // shader: 21 copies of the same pine made a 120 KB shader); where each
                                // copy stands still comes from the object's own seed
                                val shapeSeed = scat["seed"].num()?.toLong() ?: (seed * 7 + (gen + "|" + oj.map.filterKeys { it !in setOf("scatter", "repeat", "pos", "position", "at", "id", "seed", "label") }.toSortedMap().toString()).hashCode().toLong())
                                val outs = (0 until variants).map { k -> Generators.build(gen, p, g, shapeSeed * 13 + k, op)!! }
                                val foot = outs.maxOf { max(it.halfX, it.halfZ) }
                                val ax = abs(x1 - x0); val az = abs(z1 - z0)
                                var cell = sqrt(ax * az / count)
                                val minCell = foot * 2.2f
                                if (cell < minCell) {
                                    notes.add("scatter '$id': $count is too dense for that area - spaced them out")
                                    cell = minCell
                                }
                                val nx = max(1, (ax / cell).toInt()); val nz = max(1, (az / cell).toInt())
                                val dens = (count.toFloat() / (nx * nz).toFloat()).coerceIn(0.02f, 1f)
                                val excl = obstacles.take(16).map { it.copyOf() }
                                outs.forEachIndexed { k, gout ->
                                    val key = "$gen#scatter#$shapeSeed#$k"
                                    val def = defs.getOrPut(key) { Sdf.Def(key, gout.sdf) }
                                    val sc = Sdf.Scatter(Sdf.Ref(def), Vec3(min(x0, x1), 0f, min(z0, z1)), cell, nx, nz,
                                        dens, (cell / 2 - foot).coerceAtLeast(0f) / cell, 0.2f, true, terrain != null,
                                        (sseed % 997).toFloat(), excl, k, variants)
                                    addObj("$id.$k", gen, sc)
                                }
                                sdfScatters++
                                if (sdfScatters == 5) diag.warn(op, "slow_compile", "More than 4 separate built-in scatters - each one makes the 3D shader much slower to compile on the phone (minutes).",
                                    "use one or two scatters with bigger areas instead of many small ones")
                            }
                            else -> {
                                val gout = Generators.build(gen, p, g, baseSeed, op)
                                if (gout == null) { diag.warn(op, "gen_failed", "Generator '$gen' produced nothing."); return@forEachIndexed }
                                var pos = vec3(oj["pos"] ?: oj["position"] ?: oj["at"]) ?: Vec3.ZERO
                                val s = oj["scale"].num()?.toFloat()?.coerceIn(0.01f, 100f) ?: 1f
                                if (gen !in WET_OK) outOfWater(pos.x, pos.z, max(gout.halfX, gout.halfZ) * s)?.let { q ->
                                    notes.add("'$id' ($gen) stood in the water - moved to the shore at [${"%.0f".format(q[0])}, ${"%.0f".format(q[1])}]")
                                    pos = Vec3(q[0], pos.y, q[1])
                                }
                                val snap = oj["snap"].bool() ?: true
                                val y = if (snap) groundY(pos.x, pos.z) + (if ((oj["pos"].arr()?.list?.size ?: 0) >= 3) pos.y else 0f) else pos.y
                                val rq = rotation(oj, Vec3(pos.x, y, pos.z))
                                val inst = Sdf.Xform(gout.sdf, Vec3(pos.x, y, pos.z), rq, s)
                                addObj(id, gen, inst)
                                gout.lights.forEach { l -> lights.add(Light3("point", inst.m.point(l.pos), Vec3.UP, l.color, l.power * s * s, l.radius * s)) }
                            }
                        }
                    }
                    // the AI's own design in parts, the same words as in draw_living
                    oj["op"] == null && oj["parts"].arr() != null -> {
                        val s = baby.bot.draw.living.Made.solid(oj, op, diag, mats, world.snow) ?: return@forEachIndexed
                        val at = vec3(oj["pos"] ?: oj["position"] ?: oj["at"]) ?: Vec3.ZERO; val y = groundY(at.x, at.z) + at.y
                        addObj(id, "design", Sdf.Xform(s, Vec3(at.x, y, at.z), rotation(oj, Vec3(at.x, y, at.z)), 1f))
                    }
                    oj["op"] != null || oj["shape"] != null || oj["type"].str()?.let { Registry.find("primitive", it) } != null -> {
                        val s = shapeOrCsg(oj, op, diag, mats, world.snow, 0) ?: return@forEachIndexed
                        if (s is Sdf.Mat && s.child is Sdf.Ground) { hasGround = true; addObj(id, "ground", s, true) } else addObj(id, "shape", s)
                    }
                    else -> diag.warn(op, "unknown_object", "Object needs \"gen\" (${Generators.NAMES.joinToString("|")}) or \"shape\" (${Registry.names("primitive").joinToString("|")}).")
                }
            } catch (e: Exception) {
                diag.warn(op, "object_failed", "Object '$id' failed (${e.message ?: e.javaClass.simpleName}) - skipped.")
            }
        }

        // a realistic landscape with no ground cover at all reads as bare dirt (the plan
        // offered grass and the scene left it out): grass is scattered over the ground in
        // front of the camera. Any grass / plant object of its own, or "grass": false on
        // the scene, keeps this out.
        if (autoAssets && terrain != null && !terrain.real && o["grass"].bool() != false) {
            val hasCover = list.any { oj ->
                (oj["model"] ?: oj["asset"]).str()?.lowercase()?.let { r -> COVER_WORDS.any { r.contains(it) } } == true ||
                    (genName(oj) == "tree" && oj["species"].str()?.lowercase() == "bush")
            }
            val cj = o["camera"].obj()
            val cp = vec3(cj?.get("pos")); val la = vec3(cj?.get("lookAt") ?: cj?.get("target"))
            if (!hasCover && cp != null) {
                val hit = try { baby.bot.draw.assets.AssetPlanner.substitute("grass", "grass", 600) } catch (_: Exception) { null }
                if (hit != null) {
                    var fx = (la?.x ?: cp.x) - cp.x; var fz = (la?.z ?: (cp.z - 1f)) - cp.z
                    val fl = sqrt(fx * fx + fz * fz).coerceAtLeast(1e-3f); fx /= fl; fz /= fl
                    // the ground the camera sees first, out to ~45 m
                    val cx = cp.x + fx * 24f; val cz = cp.z + fz * 24f
                    fun n(v: Float) = JV.Num(v.toDouble())
                    val area = JV.Arr(mutableListOf(JV.Arr(mutableListOf(n(cx - 24f), n(cz - 24f))), JV.Arr(mutableListOf(n(cx + 24f), n(cz + 24f)))))
                    val m = linkedMapOf<String, JV>("model" to JV.Str(hit.ref), "scatter" to JV.Obj(linkedMapOf("area" to area, "count" to JV.Num(600.0), "seed" to JV.Num(77.0))))
                    val placed = models(JV.Obj(m), list.size, "$path.grass", "autograss", ac, diag, streets, list, obstacles, cj, seed, waterShapes) { x, z -> groundY(x, z) }
                    if (placed.isNotEmpty()) notes.add("no ground cover in this landscape - added grass '${hit.ref}' x${placed.size} in front of the camera (scene \"grass\": false leaves it out)")
                }
            }
        }

        // ground plane
        val groundJ = wj["ground"]
        val wantGround = when (groundJ) { is JV.Bool -> groundJ.v; JV.Null -> false; else -> true }
        if (!hasGround && wantGround && !world.transparent) {
            val gm = (groundJ as? JV.Obj)?.get("material") ?: if (world.snow > 0.5f) JV.Str("snow") else if (world.skyType == "studio") JV.Str("studio-floor") else JV.Str("ground")
            val m = mats.id(Materials3D.parse(gm, "$path.world.ground", diag, "ground").let { it.copy(snow = max(it.snow, world.snow), wet = max(it.wet, world.wet)) })
            objects.add(0, Obj3("ground", "ground", Sdf.Mat(Sdf.Ground(0f), m), Aabb.INFINITE, true))
        }

        // explicit lights
        o["lights"].arr()?.list?.forEachIndexed { i, lj ->
            val lo = lj.obj() ?: return@forEachIndexed
            val e = Registry.find("light", lo["type"].str() ?: "point")
            val p = Params(e, lo, "$path.lights[$i]", diag)
            val col = Materials3D.linear(p.colorOrNull("color") ?: Colors.WHITE)
            when (Registry.norm(lo["type"].str() ?: "point")) {
                "sun", "directional" -> {} // handled in world()
                else -> {
                    val pos = vec3(lo["pos"]) ?: return@forEachIndexed
                    lights.add(Light3("point", pos, Vec3.UP, col, p.numOr("power", 5f).coerceIn(0f, 2000f), p.numOr("radius", 0.1f).coerceIn(0.005f, 5f)))
                }
            }
        }

        // ---- camera --------------------------------------------------
        var camera = camera(o["camera"].obj(), objects, terrain, aspect, diag, "$path.camera", ac.meshes.map { it.bounds })
        // a camera inside an object renders black: step back until it is outside
        run {
            val boxes = objects.filter { !it.unbounded && it.bounds.isFinite() && it.label != "street" }.map { it.bounds } + ac.meshes.map { it.bounds }
            fun inside(p: Vec3) = boxes.any { b -> p.x > b.min.x && p.x < b.max.x && p.y > b.min.y && p.y < b.max.y && p.z > b.min.z && p.z < b.max.z }
            if (inside(camera.pos)) {
                var p = camera.pos
                val back = (camera.pos - camera.target).normalized()
                var k = 0
                while (inside(p) && k < 60) { p = p + back * 0.5f; k++ }
                if (!inside(p)) {
                    diag.warn("$path.camera", "camera_inside", "Camera was inside an object - moved it back ${"%.1f".format(k * 0.5f)} m.", "place the camera in open space")
                    camera = Camera3(p, camera.target, camera.fov, camera.aperture, camera.focus + k * 0.5f)
                }
            }
        }
        // never start the camera inside the terrain
        terrain?.let { t ->
            val gy = t.heightAt(camera.pos.x, camera.pos.z)
            if (camera.pos.y < gy + 1.2f) {
                val np = Vec3(camera.pos.x, gy + 1.7f, camera.pos.z)
                diag.warn("$path.camera", "camera_underground", "Camera was inside the terrain (ground is at y=${"%.1f".format(gy)} there) - lifted to y=${"%.1f".format(np.y)}.", "raise camera.pos y or move it")
                camera = Camera3(np, camera.target + Vec3(0f, np.y - camera.pos.y, 0f), camera.fov, camera.aperture, camera.focus)
            }
        }
        // keep the brightest/nearest point lights
        val chosen = lights.sortedByDescending { l -> l.power / (1f + (l.pos - camera.target).length() * 0.15f) }.take(MAX_LIGHTS)
        if (lights.size > MAX_LIGHTS) notes.add("${lights.size} lights - kept the $MAX_LIGHTS most visible (others glow only)")

        val render = render(o["render"].obj(), "$path.render", diag)
        if (objects.none { !it.unbounded } && ac.meshes.isEmpty()) diag.info(path, "empty3d", "scene3d has no objects - only sky/ground drawn.")
        ac.fitLods(camera, aspect, path)
        val assets = ac.result(AssetStore.endCredits())
        // one logcat line per scene: what came from the asset library, what was downloaded
        run {
            val net = AssetStore.endNetCount()
            val tris = assets.meshes.sumOf { it.triangles }
            val kinds = ac.lodSummary
            if (assetsOn) AssetEnv.log("scene assets: sky=${assets.env?.ref?.substringAfter(':') ?: "built-in"}, textures=${assets.layers.size}, models=${assets.meshes.size} (${tris / 1000}k tris)" +
                (if (kinds.isNotEmpty()) " [$kinds]" else "") + ", downloaded ${"%.1f".format(net[0] / 1048576.0)} MB in ${net[1]} files, RAM cache ${AssetStore.memoryBytes() shr 20}/${AssetEnv.pixelBudget shr 20} MB")
            else AssetEnv.log("scene assets: off (Settings > Image creation, or not available)")
        }
        if (assets.layers.isNotEmpty()) notes.add("${assets.layers.size} photo texture${if (assets.layers.size == 1) "" else "s"}")
        if (assets.meshes.isNotEmpty()) {
            val tris = assets.meshes.sumOf { it.triangles }
            val full = assets.meshes.sumOf { it.model.triangles }
            notes.add("${assets.meshes.size} model${if (assets.meshes.size == 1) "" else "s"} (${if (tris >= 10_000) "${tris / 1000}k" else "$tris"} triangles drawn" +
                (if (full > tris) ", ${full / 1000}k before far copies were simplified: ${ac.lodSummary}" else "") + ")")
        }
        return Scene3D(camera, world, chosen, objects, terrain, mats, render, particlesJ, notes.distinct(), prims, seed, assets)
    }

    // ---- assets ----------------------------------------------------------
    // the HDRI decides sun, sky colours and night; explicit world values win
    private fun envWorld(w: World3, e: Env3, wj: JV.Obj): World3 {
        val m = e.map
        val sunGiven = wj["sun"] != null
        val sunDir = if (sunGiven) w.sunDir else m.sunDir ?: w.sunDir
        val sunPow = if (sunGiven) w.sunPower else if (m.sunDir != null) m.sunIrradiance * e.intensity else 0f
        val sunCol = if (sunGiven) w.sunColor else m.sunColor
        val night = m.sunDir == null && m.meanLum * e.intensity < 0.03f
        // starting exposure from the map's brightness (auto exposure fine-tunes)
        val est = 0.4f / PI.toFloat() * (sunPow * 0.5f + PI.toFloat() * m.meanLum * e.intensity)
        val exp = wj["exposure"].num()?.toFloat() ?: (0.45f / est.coerceAtLeast(1e-6f)).coerceIn(1e-4f, 1e4f)
        val fogC = wj["fog"].obj()?.get("color").str()?.let { Colors.parse(it) }?.let { Materials3D.linear(it) } ?: (m.horizon * e.intensity)
        // a photo sky has its own air: no fog unless the scene asks for it (the default
        // haze, coloured by a bright overcast horizon, veiled the whole picture)
        val fogD = if (wj["fog"] == null) 0f else w.fogDensity
        return World3("hdri", sunDir, sunCol, sunPow, w.sunSize, m.zenith * e.intensity, m.horizon * e.intensity, m.ground * e.intensity,
            wj["ambient"].num()?.toFloat()?.coerceIn(0f, 4f) ?: 1f,
            fogD, fogC, w.fogHeight, 0f, 0f, w.moonDir, 0f,
            w.snow, w.wet, if (wj["windowsLit"] != null) w.windowsLit else if (night) 0.65f else 0f, exp, night, w.transparent)
    }

    // {"gen":"terrain","real":{"place":"Matterhorn","size":6000}} -> heightfield terrain
    private fun realTerrain(tj: JV.Obj, positions: List<Vec3>, ac: AssetCollector, diag: Diagnostics, path: String, seed: Long, camPos: Vec3? = null, cam: Pair<Vec3, Vec3>? = null): TerrainSpec? {
        val rj = tj["real"] ?: tj["place"]?.let { JV.Obj(linkedMapOf("place" to it)) } ?: return null
        if (rj == JV.Null || rj == JV.Bool(false)) return null
        val ro = rj.obj() ?: JV.Obj(linkedMapOf("place" to rj))
        val place = ro["place"].str()?.takeIf { it.isNotBlank() && it != "true" }
        val lat = ro["lat"].num(); val lon = (ro["lon"] ?: ro["lng"]).num()
        val size = (ro["size"].num()?.toFloat() ?: 6000f).coerceIn(500f, 40_000f)
        val ex = (ro["exaggerate"].num()?.toFloat() ?: 1f).coerceIn(0.1f, 5f)
        val absolute = ro["absolute"].bool() ?: false
        val n = ((size / 6f).toInt() / 64 * 64).coerceIn(256, 1024)
        val hf0 = ac.heightfield(place ?: ro["label"].str(), lat, lon, size, n, path) ?: return null
        var hf = baby.bot.draw.assets.Elevation.relative(hf0, ex, absolute)
        // automatic real terrain: turn the land so the camera looks down the most open line
        // (along the valley) - by chance it once faced straight into a 1 km wall
        val camJ = cam
        if (ro["face"].bool() == true && camJ != null) {
            val cp = camJ.first; val la = camJ.second
            val fa = kotlin.math.atan2(la.z - cp.z, la.x - cp.x)
            // stand on the real valley floor near the given point, then look down the valley
            val fl = baby.bot.draw.assets.Elevation.findFloor(hf, kotlin.math.min(1500f, size * 0.25f))
            val oa = baby.bot.draw.assets.Elevation.openDirection(hf, fl[0], fl[1])
            hf = baby.bot.draw.assets.Elevation.transformed(hf, oa - fa, fl[0], fl[1])
        }
        var flatR = 0f; var flatC = Vec3.ZERO; var shift = 0f
        if (positions.isNotEmpty() && tj["flatten"].bool() == true) {
            val cx = positions.map { it.x }.average().toFloat(); val cz = positions.map { it.z }.average().toFloat()
            flatR = (positions.maxOf { sqrt((it.x - cx) * (it.x - cx) + (it.z - cz) * (it.z - cz)) } + 7f).coerceAtMost(size * 0.3f)
            shift = -hf.sample(cx, cz)
            flatC = Vec3(cx, 0f, cz)
        } else if (camPos != null && !absolute) {
            // the ground under the camera is y = 0, so its height stays height above ground
            shift = -hf.sample(camPos.x, camPos.z)
        }
        diag.info(path, "real_terrain", "Real terrain '${hf.label}': ${"%.0f".format(size)} m across (x,z from ${"%.0f".format(-size / 2)} to ${"%.0f".format(size / 2)}), " +
            "ground y from ${"%.0f".format(hf.minH + shift)} to ${"%.0f".format(hf.maxH + shift)} (centre = 0), ${"%.0f".format(hf.metersPerSample)} m grid. Put the camera above the ground there.")
        // fine relief near the camera (not on a village plateau)
        val detailC = if (flatR <= 0f && ro["detail"].bool() != false) (camPos ?: Vec3.ZERO) else null
        val dAmp = if (detailC != null) TerrainSpec.DETAIL_AMP * 0.7f else 0f
        return TerrainSpec("real", (hf.maxH - hf.minH).coerceAtLeast(1f) + dAmp * 2f, 1f, hf.minH + shift - dAmp, size / 2f, (seed % 1000).toFloat(), flatR, flatC, hf, shift, detailC = detailC)
    }

    // photo texture layers for the terrain: grass, rock, snow, sand (-1 = procedural)
    // a pure-sky HDRI (no ground or trees baked in) that matches the time of day
    private fun autoSky(time: String, sky: String): String? {
        val q = when {
            sky.contains("overcast") || sky.contains("cloud") || sky.contains("storm") || sky.contains("rain") || time.contains("overcast") -> "overcast cloudy"
            time.contains("sunset") || time.contains("golden") || time.contains("dusk") || time.contains("evening") -> "sunset"
            time.contains("dawn") || time.contains("sunrise") || time.contains("morning") -> "sunrise morning"
            else -> "clear sunny"
        }
        return try {
            AssetStore.search("$q sky", "hdri", 30).firstOrNull { h -> h.ref.contains("puresky") || h.categories.any { it.contains("pure") } }?.ref
        } catch (_: Exception) { null }
    }

    private fun terrainTextures(tj: JV.Obj, world: World3, t: TerrainSpec, ac: AssetCollector, diag: Diagnostics, path: String, auto: Boolean = false, forest: Boolean = false): List<Int> {
        val tx0 = tj["textures"] ?: tj["texture"]
        if (tx0 == JV.Null || tx0 == JV.Bool(false)) return emptyList()
        // the ground texture a model names directly ("textures":"polyhaven:forest_floor" or
        // "material":{"texture":...}) is the main (grass) layer; rock/snow stay automatic.
        // Before, a single id was ignored and "auto" picked a pale meadow instead.
        val m = tj["material"]
        val matTex = (m.obj()?.let { mo -> (mo["texture"] ?: mo["tex"] ?: mo["asset"]).str() } ?: m.str())?.let { Materials3D.texRefOf(it) ?: AssetStore.parseRef(it)?.takeIf { _ -> m.obj() != null }?.toString() }
        val oneId = tx0.str()?.takeIf { it.lowercase() != "auto" && it.lowercase() != "true" }?.let { AssetStore.parseRef(it)?.toString() }
        val tx = when {
            oneId != null -> JV.Obj(linkedMapOf("grass" to JV.Str(oneId), "auto" to JV.Bool(true)))
            matTex != null && (tx0 == null || tx0.str()?.lowercase() == "auto" || tx0 == JV.Bool(true)) -> JV.Obj(linkedMapOf("grass" to JV.Str(matTex), "auto" to JV.Bool(true)))
            tx0 != null -> tx0
            auto -> JV.Str("auto")
            else -> return emptyList()
        }
        val o = tx.obj()
        fun refOf(k: String, auto: String): String? {
            val v = o?.get(k)
            if (v != null) return v.str()?.let { AssetStore.parseRef(it)?.toString() }
            if (o != null && o["auto"].bool() != true) return null
            return try { AssetStore.firstMatch(auto, "texture") } catch (_: Exception) { null }
        }
        val wantSnow = world.snow > 0.05f || t.style == "mountains" || (t.real && t.height > 900f)
        val refs = listOf(refOf("grass", if (forest) "forest ground leaves" else "grass ground meadow"), refOf("rock", "rock cliff"), if (wantSnow || o?.get("snow") != null) refOf("snow", "snow") else null, o?.get("sand")?.let { refOf("sand", "sand") })
        if (refs.all { it == null }) { diag.warn("$path.textures", "no_textures", "No terrain textures found - used the procedural look."); return emptyList() }
        return refs.map { r -> if (r == null) -1 else ac.layer(r, "$path.textures") }
    }

    // {"model":"polyhaven:<id>", pos | repeat | scatter} -> placed mesh instances
    private fun models(oj: JV.Obj, i: Int, op: String, id: String, ac: AssetCollector, diag: Diagnostics, streets: Map<String, List<Vec3>>, list: List<JV.Obj>,
                       obstacles: List<FloatArray>, camJ: JV.Obj?, seed: Long, water: List<WaterShape>, groundY: (Float, Float) -> Float): List<MeshInst> {
        val refS = (oj["model"] ?: oj["asset"]).str()
        val ref = refS?.let { AssetStore.parseRef(it)?.toString() }
        if (ref == null) { diag.warn(op, "bad_model", "model needs an asset id like \"polyhaven:wooden_bench_01\".", "find one with draw_catalog kind=asset type=model"); return emptyList() }
        val mdl = ac.model(ref, op) ?: return emptyList()
        val p = Params(Registry.find("generator", "model"), oj, op, diag, OBJ_KEYS + setOf("model", "asset", "tint", "height", "lod"))
        // "lod": 0 keeps every copy at full detail, 1-4 forces a simpler level (default: by distance)
        val forceLod = oj["lod"].num()?.toInt()?.coerceIn(0, 8)
        val mh = (mdl.bmax.y - mdl.bmin.y).coerceAtLeast(1e-3f)
        val fit = p.numOr("height", 0f)
        val baseScale = (oj["scale"].num()?.toFloat() ?: 1f).coerceIn(0.001f, 1000f)
        val s0 = if (fit > 0f) fit / mh * baseScale else baseScale
        val snap = oj["snap"].bool() ?: true
        val tint = (oj["tint"] ?: oj["color"]).str()?.let { Colors.parse(it) }?.let { Materials3D.linear(it) }
        val out = ArrayList<MeshInst>()
        val cx = (mdl.bmin.x + mdl.bmax.x) / 2; val cz = (mdl.bmin.z + mdl.bmax.z) / 2
        fun put(k: String, x: Float, yGiven: Float?, z: Float, q: Quat, s: Float) {
            // the model's footprint centre goes on (x, z); its lowest point on the ground
            val y = if (snap || yGiven == null) groundY(x, z) + (yGiven ?: 0f) - mdl.bmin.y * s else yGiven - mdl.bmin.y * s
            val m = Mat4.trs(Vec3(x, y, z), q, Vec3.all(s)) * Mat4.translate(Vec3(-cx, 0f, -cz))
            ac.place(k, ref, mdl, m, tint, op)?.let { it.forceLod = forceLod; out.add(it) }
        }
        val rep = oj["repeat"].obj(); val scat = oj["scatter"].obj()
        val rr = Rng(oj["seed"].num()?.toLong() ?: (seed * 1009 + i * 7919L))
        val foot = max(mdl.bmax.x - mdl.bmin.x, mdl.bmax.z - mdl.bmin.z) * s0 / 2f
        val vegRef = isVegetation(ref)
        when {
            rep != null && rep["along"] != null -> {
                val street = rep["along"].str()?.let { streets[it] } ?: streets.values.firstOrNull()
                if (street == null) { diag.warn("$op.repeat", "no_street", "repeat.along needs a street object."); return out }
                val count = (rep["count"].num() ?: 6.0).toInt().coerceIn(1, 60)
                val streetW = (list.firstOrNull { genName(it) == "street" }?.get("width").num()?.toFloat() ?: 4f)
                val pl = alongPath(street, count, rep["side"].str() ?: "both", streetW, (mdl.bmax.z - mdl.bmin.z) * s0 / 2f, rep["jitter"].num()?.toFloat()?.coerceIn(0f, 1f) ?: 0.25f, rr)
                pl.forEachIndexed { k, (pos, yaw) -> put("$id.$k", pos.x, null, pos.z, Quat.axisAngle(Vec3.UP, yaw), s0) }
            }
            scat != null -> {
                val area = scat["area"].arr()?.list?.mapNotNull { it.arr()?.list?.mapNotNull { n -> n.num()?.toFloat() } }
                val x0 = area?.getOrNull(0)?.getOrNull(0) ?: -20f; val z0 = area?.getOrNull(0)?.getOrNull(1) ?: -20f
                val x1 = area?.getOrNull(1)?.getOrNull(0) ?: 20f; val z1 = area?.getOrNull(1)?.getOrNull(1) ?: 20f
                val count = (scat["count"].num() ?: 12.0).toInt().coerceIn(1, AssetCollector.MAX_MESH_INSTANCES)
                val sv = scat["scale"].arr()?.list?.mapNotNull { it.num()?.toFloat() }?.takeIf { it.size >= 2 } ?: listOf(0.8f, 1.2f)
                val cam = vec3(camJ?.get("pos"))
                // ground cover (grass, ferns, saplings, rocks under 2.5 m) grows under trees
                val cover = mh * s0 * sv[1] < 2.5f
                val placed = ArrayList<FloatArray>()
                var tries = 0
                while (placed.size < count && tries < count * 30) {
                    tries++
                    val x = rr.range(min(x0, x1), max(x0, x1)); val z = rr.range(min(z0, z1), max(z0, z1))
                    // plants and trees may overlap like a real forest (Poly Haven tree files are rows
                    // of trees ~27 x 18 m: as solid boxes only 4 of 18 fitted)
                    val sc = s0 * rr.range(sv[0], sv[1]); val r = foot * sc / s0 * (if (vegRef) 0.35f else 1f)
                    // kind 1 = plants (ground cover grows under them), 2 = water boxes (the exact shape is checked instead)
                    if (obstacles.any { b -> val k = if (b.size > 4) b[4] else 0f; !(k == 2f || (cover && k == 1f)) && x > b[0] - r && x < b[2] + r && z > b[1] - r && z < b[3] + r }) continue
                    if (water.any { it.dist(x, z) < r + 0.3f }) continue
                    if (placed.any { q -> val dx = q[0] - x; val dz = q[1] - z; dx * dx + dz * dz < (q[2] + r) * (q[2] + r) }) continue
                    if (cam != null && (cam.x - x) * (cam.x - x) + (cam.z - z) * (cam.z - z) < (r + 1f) * (r + 1f)) continue
                    placed.add(floatArrayOf(x, z, r))
                    put("$id.${placed.size - 1}", x, null, z, Quat.axisAngle(Vec3.UP, rr.range(0f, 360f)), sc)
                }
                // a warning, so the reply says what was really drawn
                if (placed.size < count) diag.warn("$op.scatter", "scatter_full", "Only ${placed.size} of $count '${ref.substringAfter(':')}' were placed - the area is full (water, buildings${if (cover) "" else ", other trees"}).",
                    "a bigger \"area\", or tell the user ${placed.size} were drawn")
            }
            else -> {
                var pos = vec3(oj["pos"] ?: oj["position"] ?: oj["at"]) ?: Vec3.ZERO
                val hasY = (oj["pos"] ?: oj["position"] ?: oj["at"]).arr()?.list?.size ?: 0
                // things that don't stand in water (houses, benches, trees) move to the shore
                val wetOk = WET_OK.any { ref.lowercase().contains(it) } || hasY >= 3
                if (!wetOk && water.any { it.dist(pos.x, pos.z) < foot * 0.6f }) {
                    var best: Vec3? = null
                    loop@ for (step in 1..300) for (k in 0 until 16) {
                        val a = k * (2f * PI.toFloat() / 16f); val d = step * 0.75f
                        val px = pos.x + cos(a) * d; val pz = pos.z + sin(a) * d
                        if (water.none { it.dist(px, pz) < foot * 0.6f + 0.5f }) { best = Vec3(px, pos.y, pz); break@loop }
                    }
                    best?.let { diag.info(op, "moved_out_of_water", "'${ref.substringAfter(':')}' stood in the water - moved to the shore."); pos = it }
                }
                put(id, pos.x, if (hasY >= 3) pos.y else null, pos.z, rotation(oj, pos), s0)
            }
        }
        return out
    }

    // ---- water shapes -----------------------------------------------------------
    // [[x,z],...] or [[x,y,z],...] -> flat points
    private fun xzPoints(v: JV?): List<FloatArray> = v.arr()?.list?.mapNotNull { e ->
        val n = e.arr()?.list?.mapNotNull { it.num()?.toFloat() } ?: return@mapNotNull e.obj()?.let { o -> floatArrayOf(o["x"].num()?.toFloat() ?: 0f, o["z"].num()?.toFloat() ?: 0f) }
        when { n.size >= 3 -> floatArrayOf(n[0], n[2]); n.size == 2 -> floatArrayOf(n[0], n[1]); else -> null }
    } ?: emptyList()

    // corner cutting: a few points become a smooth curve (closed = a loop)
    private fun chaikin(p0: List<FloatArray>, closed: Boolean, iters: Int = 3): List<FloatArray> {
        var p = p0
        repeat(iters) {
            val o = ArrayList<FloatArray>()
            if (!closed) o.add(p.first())
            val m = if (closed) p.size else p.size - 1
            for (k in 0 until m) {
                val a = p[k]; val b = p[(k + 1) % p.size]
                o.add(floatArrayOf(a[0] * 0.75f + b[0] * 0.25f, a[1] * 0.75f + b[1] * 0.25f))
                o.add(floatArrayOf(a[0] * 0.25f + b[0] * 0.75f, a[1] * 0.25f + b[1] * 0.75f))
            }
            if (!closed) o.add(p.last())
            p = o
        }
        return p
    }

    // at most n points (every k-th, ends kept): the shader unrolls one step per segment
    private fun thin(p: List<FloatArray>, n: Int, closed: Boolean): List<FloatArray> {
        if (p.size <= n) return p
        val out = ArrayList<FloatArray>()
        val step = (p.size - 1).toFloat() / (n - 1)
        for (k in 0 until n) out.add(p[(k * step).roundToInt().coerceIn(0, p.size - 1)])
        if (closed && out.size > 2 && out.first() === out.last()) out.removeAt(out.size - 1)
        return out
    }

    private fun flat(p: List<FloatArray>) = FloatArray(p.size * 2) { k -> p[k / 2][k % 2] }

    // {"gen":"water", ...} -> its shape
    //   "type":"river" + "path":[[x,z],...] + "width"      a river along the path
    //   "outline":[[x,z],...]                                a lake with that shore
    //   "type":"lake" + "size"                               a lake with a natural shore
    //   "size":[w, l] long and thin                          a river with gentle bends
    //   "type":"pool" / "sea" / "puddle"                     a rectangle, as before
    private fun waterShape(oj: JV.Obj, i: Int, terrain: TerrainSpec?, seed: Long, diag: Diagnostics, op: String): WaterShape {
        val c = vec3(oj["pos"] ?: oj["position"] ?: oj["at"]) ?: Vec3.ZERO
        val rawGen = ((oj["gen"] ?: oj["generator"]).str() ?: "").lowercase()
        val type = Registry.norm(oj["type"].str() ?: if (rawGen in setOf("river", "sea", "ocean", "pond")) rawGen else "lake")
        val arr = oj["size"].arr()?.list?.mapNotNull { it.num()?.toFloat() }
        val path = xzPoints(oj["path"] ?: oj["points"])
        val outline = xzPoints(oj["outline"] ?: oj["shore"])
        val rr = Rng(oj["seed"].num()?.toLong() ?: (seed * 31 + i * 977L))
        fun beds(m: Float, kind: Int, pts: FloatArray, half: Float, halfZ: Float): WaterShape {
            val depth = (m * 0.15f).coerceIn(0.4f, 2.5f)
            val bank = max((m * 0.35f).coerceIn(0.5f, 6f), depth * 1.5f)
            return WaterShape(kind, pts, half, halfZ, Float.NaN, bank, depth, 0.35f, i)
        }
        val long = arr != null && arr.size >= 2 && max(arr[0], arr[1]) >= 3f * min(arr[0], arr[1])
        return when {
            type in setOf("sea", "ocean", "pool", "puddle") || (path.size < 2 && outline.size < 3 && arr == null && type != "river" && oj["size"].num() == null && terrain?.real == true) -> {
                val hx: Float; val hz: Float
                if (arr != null && arr.isNotEmpty()) { hx = arr[0] / 2f; hz = arr.getOrElse(1) { arr[0] } / 2f }
                else { val h = oj["size"].num()?.toFloat() ?: if (terrain?.real == true) terrain.size else if (type == "sea" || type == "ocean") 1500f else 30f; hx = h; hz = h }
                beds(min(hx, hz), WaterShape.BOX, floatArrayOf(c.x, c.z), hx.coerceIn(0.5f, 3000f), hz.coerceIn(0.5f, 3000f))
            }
            path.size >= 2 || type == "river" || long -> {
                val width = (oj["width"].num()?.toFloat() ?: arr?.let { if (it.size >= 2) min(it[0], it[1]) else null } ?: 8f).coerceIn(0.5f, 400f)
                val pts = if (path.size >= 2) path else {
                    // no path: gentle bends along the long side of the size (or 120 m along z)
                    val len = arr?.let { if (it.size >= 2) max(it[0], it[1]) else it[0] } ?: 120f
                    val alongX = arr != null && arr.size >= 2 && arr[0] > arr[1]
                    val ph = rr.range(0f, 6.28f)
                    (0..6).map { k ->
                        val u = -len / 2 + len * k / 6f
                        val off = kotlin.math.sin(ph + k * 1.3f) * width * 1.4f
                        if (alongX) floatArrayOf(c.x + u, c.z + off) else floatArrayOf(c.x + off, c.z + u)
                    }
                }
                if (path.size >= 2 && path.size > 48) diag.info(op, "long_path", "River path has ${path.size} points - simplified to 48.")
                val sm = thin(chaikin(path.takeIf { it.size >= 2 }?.let { thin(it, 48, false) } ?: pts, false), 32, false)
                beds(width / 2f, WaterShape.RIVER, flat(sm), width / 2f, 0f)
            }
            else -> {
                val pts = if (outline.size >= 3) outline else {
                    // a natural shore: an uneven loop around pos within the size
                    val hx = (arr?.getOrNull(0)?.div(2f) ?: oj["size"].num()?.toFloat() ?: 30f).coerceIn(1f, 400f)
                    val hz = (arr?.getOrNull(1)?.div(2f) ?: arr?.getOrNull(0)?.div(2f) ?: oj["size"].num()?.toFloat() ?: 30f).coerceIn(1f, 400f)
                    val ph = rr.range(0f, 6.28f)
                    (0 until 12).map { k ->
                        val a = k * (6.2832f / 12f)
                        val f = 0.8f + 0.2f * kotlin.math.sin(ph + k * 2.1f) + 0.12f * kotlin.math.cos(ph * 1.7f + k * 3.7f)
                        floatArrayOf(c.x + kotlin.math.cos(a) * hx * f, c.z + kotlin.math.sin(a) * hz * f)
                    }
                }
                val sm = thin(chaikin(thin(pts, 32, true), true, 2), 28, true)
                val sh = WaterShape(WaterShape.LAKE, flat(sm), 0f, 0f, Float.NaN, 1f, 1f, 0.35f, i)
                val b = sh.box
                beds(min(b[2] - b[0], b[3] - b[1]) / 2f, WaterShape.LAKE, sh.pts, 0f, 0f)
            }
        }
    }

    // points along the shore (where the water meets the land) for the water level
    private fun shorePoints(w: WaterShape): List<Pair<Float, Float>> {
        val out = ArrayList<Pair<Float, Float>>()
        when (w.kind) {
            WaterShape.BOX -> for (k in 0 until 32) {
                val u = -1f + 2f * k / 31f
                val x = w.pts[0]; val z = w.pts[1]
                out.add(x + u * w.half to z - w.halfZ); out.add(x + u * w.half to z + w.halfZ)
                out.add(x - w.half to z + u * w.halfZ); out.add(x + w.half to z + u * w.halfZ)
            }
            WaterShape.RIVER -> for (k in 0 until w.n - 1) {
                val ax = w.pts[2 * k]; val az = w.pts[2 * k + 1]; val bx = w.pts[2 * k + 2]; val bz = w.pts[2 * k + 3]
                val l = max(sqrt((bx - ax) * (bx - ax) + (bz - az) * (bz - az)), 1e-3f)
                val nx = -(bz - az) / l * w.half; val nz = (bx - ax) / l * w.half
                for (t in listOf(0f, 0.5f)) { val x = ax + (bx - ax) * t; val z = az + (bz - az) * t; out.add(x + nx to z + nz); out.add(x - nx to z - nz) }
            }
            else -> for (k in 0 until w.n) {
                val j = (k + 1) % w.n
                out.add(w.pts[2 * k] to w.pts[2 * k + 1])
                out.add((w.pts[2 * k] + w.pts[2 * j]) / 2 to (w.pts[2 * k + 1] + w.pts[2 * j + 1]) / 2)
            }
        }
        return out
    }

    // boxes covering the water (built-in scatter can only leave out boxes, max 16)
    private fun waterBoxes(w: WaterShape): List<FloatArray> {
        if (w.kind == WaterShape.LAKE) {
            val b = w.box; val gx = (b[2] - b[0]) * 0.1f; val gz = (b[3] - b[1]) * 0.1f
            return listOf(floatArrayOf(b[0] + gx, b[1] + gz, b[2] - gx, b[3] - gz))
        }
        val out = ArrayList<FloatArray>()
        val segs = w.n - 1
        val per = max(1, (segs + 7) / 8)
        var k = 0
        while (k < segs) {
            val e = min(segs, k + per)
            var x0 = Float.MAX_VALUE; var z0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
            for (q in k..e) { x0 = min(x0, w.pts[2 * q]); x1 = max(x1, w.pts[2 * q]); z0 = min(z0, w.pts[2 * q + 1]); z1 = max(z1, w.pts[2 * q + 1]) }
            out.add(floatArrayOf(x0 - w.half, z0 - w.half, x1 + w.half, z1 + w.half))
            k = e
        }
        return out
    }

    // real valley floors (name, lat, lon) for automatic real terrain: the tile is centred on
    // the floor, so the camera, a lake and trees written near the origin land on it
    private val AUTO_PLACES = mapOf(
        "valley" to listOf(
            Triple("Lauterbrunnen valley", 46.5935, 7.9091), Triple("Yosemite Valley", 37.7219, -119.6390),
            Triple("Grindelwald", 46.6242, 8.0414), Triple("Zermatt", 46.0207, 7.7491),
            Triple("Glen Coe", 56.6686, -5.0390), Triple("Val Gardena", 46.5563, 11.7618),
            Triple("Aoraki / Mount Cook village", -43.7350, 170.0960), Triple("Banff, Bow Valley", 51.1784, -115.5708),
            Triple("El Chalten", -49.3315, -72.8860), Triple("Oeschinensee", 46.4986, 7.7270),
            Triple("Lago di Braies", 46.6946, 12.0853), Triple("Hallstatt", 47.5622, 13.6493)),
        "mountains" to listOf(
            Triple("Zermatt", 46.0207, 7.7491), Triple("Moraine Lake", 51.3217, -116.1860), Triple("Lago di Braies", 46.6946, 12.0853),
            Triple("Grindelwald", 46.6242, 8.0414), Triple("El Chalten", -49.3315, -72.8860), Triple("Lauterbrunnen valley", 46.5935, 7.9091),
            Triple("Aoraki / Mount Cook village", -43.7350, 170.0960), Triple("Val Gardena", 46.5563, 11.7618), Triple("Yosemite Valley", 37.7219, -119.6390)),
        "hills" to listOf(
            Triple("Val d'Orcia, Tuscany", 43.0770, 11.6770), Triple("Buttermere, Lake District", 54.5410, -3.2760),
            Triple("Glen Etive", 56.6000, -5.0300), Triple("Cotswolds", 51.8330, -1.8330), Triple("Thorsmork", 63.6830, -19.5170)))

    // objects that want level ground under them (a village plateau)
    private val NATURE_GENS = setOf("water", "tree", "rock", "terrain", "grass", "bush", "flower", "flowers", "cloud", "clouds", "mountain", "boulder", "plant")
    private fun isSettlement(oj: JV.Obj): Boolean {
        val g = genName(oj)
        val ref = (oj["model"] ?: oj["asset"]).str()?.lowercase()
        return when {
            ref != null -> !isVegetation(ref) && listOf("rock", "stone", "boulder", "cliff", "mountain", "log", "stump").none { ref.contains(it) }
            g != null -> g !in NATURE_GENS
            else -> oj["shape"] != null || oj["op"] != null
        }
    }

    // models that count as ground cover (a scene with one gets no automatic grass)
    private val COVER_WORDS = listOf("grass", "fern", "plant", "weed", "flower", "clover", "moss", "nettle", "shrub", "bush", "dandelion", "reed", "meadow")

    // generators / models that belong in or over water
    private val WET_OK = setOf("bridge", "boat", "ship", "dock", "pier", "jetty", "rock", "stone", "boulder", "water", "terrain", "street", "duck", "buoy", "lily", "reed", "canoe", "kayak", "raft")

    private val VEG_WORDS = listOf("tree", "pine", "fir", "spruce", "oak", "birch", "palm", "conifer", "grass", "fern", "plant", "bush", "shrub", "sapling",
        "flower", "weed", "nettle", "thistle", "moss", "ivy", "reed", "dandelion", "clover", "shrubbery")
    fun isVegetation(ref: String): Boolean { val r = ref.lowercase(); return VEG_WORDS.any { r.contains(it) } }

    val OBJ_KEYS = setOf("builtin", "gen", "generator", "pos", "position", "at", "rot", "yaw", "lookAt", "face", "scale", "repeat", "scatter", "snap", "id", "material", "label", "real", "textures", "texture", "place")

    private fun isSnowy(p: JV.Obj): Boolean {
        val pr = p["preset"].str()?.lowercase() ?: ""
        return "snow" in pr || "blizzard" in pr || p["appearance"].obj()?.get("type").str() == "flake"
    }

    fun genName(o: JV.Obj): String? {
        val g = (o["gen"] ?: o["generator"]).str() ?: o["type"].str()?.takeIf { Registry.norm(it) in Generators.NAMES }
        return g?.let { Registry.find("generator", it)?.name ?: Registry.norm(it).takeIf { n -> n in Generators.NAMES } }
    }

    fun vec3(v: JV?): Vec3? {
        val l = v.arr()?.list ?: return v.obj()?.let { o -> Vec3(o["x"].num()?.toFloat() ?: 0f, o["y"].num()?.toFloat() ?: 0f, o["z"].num()?.toFloat() ?: 0f) }
        val n = l.mapNotNull { it.num()?.toFloat() }
        return when {
            n.size >= 3 -> Vec3(n[0], n[1], n[2])
            n.size == 2 -> Vec3(n[0], 0f, n[1])     // [x, z] on the ground
            else -> null
        }?.takeIf { it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }
    }

    private fun pathPoints(v: JV?): List<Vec3>? = v.arr()?.list?.mapNotNull { vec3(it) }?.takeIf { it.size >= 2 }

    internal fun rotation(o: JV.Obj, at: Vec3): Quat {
        o["face"]?.let { f -> vec3(f)?.let { t -> val d = t - at; return Quat.axisAngle(Vec3.UP, Math.toDegrees(atan2(d.x.toDouble(), d.z.toDouble())).toFloat()) } }
        return when (val r = o["rot"] ?: o["rotation"]) {
            is JV.Num -> Quat.axisAngle(Vec3.UP, r.v.toFloat())
            is JV.Obj -> Quat.fromYawPitchRoll(r["yaw"].num()?.toFloat() ?: 0f, r["pitch"].num()?.toFloat() ?: 0f, r["roll"].num()?.toFloat() ?: 0f)
            is JV.Arr -> { val n = r.list.mapNotNull { it.num()?.toFloat() }; Quat.fromYawPitchRoll(n.getOrElse(1) { 0f }, n.getOrElse(0) { 0f }, n.getOrElse(2) { 0f }) }
            else -> o["yaw"].num()?.let { Quat.axisAngle(Vec3.UP, it.toFloat()) } ?: Quat.IDENTITY
        }
    }

    // positions along a polyline, both sides, facing the street
    private fun alongPath(pts: List<Vec3>, count: Int, side: String, streetW: Float, depthHalf: Float, jit: Float, r: Rng): List<Pair<Vec3, Float>> {
        val segs = (0 until pts.size - 1).map { pts[it] to pts[it + 1] }
        val lens = segs.map { (a, b) -> (b - a).length() }
        val total = lens.sum().coerceAtLeast(0.01f)
        val sides = when (side) { "left" -> listOf(1f); "right" -> listOf(-1f); else -> listOf(1f, -1f) }
        val perSide = maxOf(1, count / sides.size)
        val out = ArrayList<Pair<Vec3, Float>>()
        for (sd in sides) for (k in 0 until perSide) {
            if (out.size >= count) break
            var d = (k + 0.5f + (if (sd < 0) 0.35f else 0f)) / perSide * total + r.range(-jit, jit) * total / perSide * 0.4f
            d = d.coerceIn(0f, total)
            var acc = 0f; var si = 0
            while (si < lens.size - 1 && acc + lens[si] < d) { acc += lens[si]; si++ }
            val (a, b) = segs[si]
            val t = ((d - acc) / lens[si].coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            val pos = a.lerp(b, t)
            val dir = (b - a).normalized()
            val nrm = Vec3(-dir.z, 0f, dir.x) * sd
            val off = streetW / 2 + depthHalf + 0.6f + r.range(0f, jit) * 2f
            val p = pos + nrm * off
            // the house front (+Z local) faces the street
            val yaw = Math.toDegrees(atan2((-nrm.x).toDouble(), (-nrm.z).toDouble())).toFloat() + r.range(-jit, jit) * 8f
            out.add(p to yaw)
        }
        return out
    }

    fun street(pts: List<Vec3>, p: Params, g: GenCtx): Sdf {
        val w = p.numOr("width", 4f).coerceIn(0.5f, 40f)
        val surf = p.choice("surface")
        val snow = if (p.has("snow")) p.amount("snow", g.snow) else g.snow * 0.6f
        val wet = if (p.has("wet")) p.amount("wet", g.wet) else g.wet
        // "material" (a name or a photo texture) wins over the surface choice
        val m = p.obj["material"]?.takeIf { it != JV.Null }?.let { mj -> g.m(Materials3D.parse(mj, "street.material", g.diag, "cobbles").let { it.copy(wet = max(it.wet, wet)) }, snow) }
            ?: g.m(when (surf) { "dirt" -> "dirt"; "asphalt" -> "asphalt"; "snow" -> "snow"; "gravel" -> "ground"; else -> "cobbles" }, snow, null, wet)
        val parts = ArrayList<Sdf>()
        for (i in 0 until pts.size - 1) {
            val a = pts[i]; val b = pts[i + 1]
            val d = b - a
            val len = Vec3(d.x, 0f, d.z).length()
            if (len < 0.01f) continue
            val yaw = Math.toDegrees(atan2(d.x.toDouble(), d.z.toDouble())).toFloat()
            val mid = (a + b) * 0.5f
            parts.add(Sdf.Box(Vec3(w / 2, 0.06f, len / 2)).rot(Quat.axisAngle(Vec3.UP, yaw)).at(mid.x, mid.y, mid.z))
            parts.add(Sdf.CylinderY(w / 2, 0.06f).at(b.x, b.y, b.z))
        }
        parts.add(Sdf.CylinderY(w / 2, 0.06f).at(pts[0].x, pts[0].y, pts[0].z))
        return Sdf.Mat(unionOf(parts), m)
    }

    // ---- primitives and CSG -----------------------------------------
    fun shapeOrCsg(o: JV.Obj, path: String, diag: Diagnostics, mats: MaterialTable, snow: Float, depth: Int): Sdf? {
        if (depth > 8) { diag.warn(path, "too_deep", "CSG nested too deep."); return null }
        val mat = mats.id(Materials3D.parse(o["material"], "$path.material", diag, "paint").let { if (snow > 0f && o["snow"].bool() != false) it.copy(snow = max(it.snow, snow * 0.8f)) else it })
        val core: Sdf? = o["op"].str()?.let { opName ->
            val e = Registry.lookup("operator", opName, "$path.op", diag, "union") ?: return null
            val kids = o["children"].arr()?.list?.mapIndexedNotNull { i, c -> c.obj()?.let { shapeOrCsg(it, "$path.children[$i]", diag, mats, snow, depth + 1) } } ?: emptyList()
            if (kids.isEmpty()) { diag.warn(path, "no_children", "'${e.name}' needs children."); return null }
            val k = o["k"].num()?.toFloat()?.coerceIn(0f, 5f) ?: 0f
            when (e.name) {
                "subtract" -> kids.drop(1).fold(kids[0]) { a, b -> Sdf.Subtract(a, b, k) }
                "intersect" -> kids.drop(1).fold(kids[0]) { a, b -> Sdf.Intersect(a, b, k) }
                else -> Sdf.Union(kids, k)
            }
        } ?: primitive(o, path, diag)
        if (core == null) return null
        var s: Sdf = if (o["op"] != null) core else Sdf.Mat(core, mat)
        // modifiers
        o["round"].num()?.toFloat()?.let { if (it > 0f) s = Sdf.Round(s, it.coerceAtMost(5f)) }
        o["shell"].num()?.toFloat()?.let { if (it > 0f) s = Sdf.Shell(s, it.coerceAtMost(5f)) }
        o["displace"]?.let { d ->
            val amp = (d.obj()?.get("amp") ?: d).num()?.toFloat() ?: 0.05f
            val fr = d.obj()?.get("freq").num()?.toFloat() ?: 3f
            s = Sdf.Displace(s, amp.coerceIn(-2f, 2f), fr.coerceIn(0.05f, 50f), (o["seed"].num()?.toFloat() ?: 0f))
        }
        o["twist"].num()?.toFloat()?.let { s = Sdf.Twist(s, it.coerceIn(-10f, 10f)) }
        o["bend"].num()?.toFloat()?.let { s = Sdf.Bend(s, it.coerceIn(-5f, 5f)) }
        o["mirror"].str()?.lowercase()?.let { a -> s = Sdf.Mirror(s, when (a) { "y" -> 1; "z" -> 2; else -> 0 }) }
        o["repeat"].obj()?.let { r ->
            val c = r["count"].arr()?.list?.mapNotNull { it.num()?.toInt() } ?: listOf(r["count"].num()?.toInt() ?: 1, 1, 1)
            val sp = vec3(r["spacing"]) ?: Vec3.all(r["spacing"].num()?.toFloat() ?: 1f)
            s = Sdf.Repeat(s, sp, c.getOrElse(0) { 1 }.coerceIn(1, 64), c.getOrElse(1) { 1 }.coerceIn(1, 64), c.getOrElse(2) { 1 }.coerceIn(1, 64))
        }
        val pos = vec3(o["pos"] ?: o["position"] ?: o["at"]) ?: Vec3.ZERO
        val rq = rotation(o, pos)
        val sc = o["scale"].num()?.toFloat()?.coerceIn(0.001f, 1000f) ?: 1f
        if (o["scale"].num() == null) vec3(o["scale"])?.let { v -> s = Sdf.Squash(s, Vec3(v.x.coerceIn(0.02f, 50f), v.y.coerceIn(0.02f, 50f), v.z.coerceIn(0.02f, 50f))) }
        if (s is Sdf.Mat && s.child is Sdf.Ground) return s
        return Sdf.Xform(s, pos, rq, sc)
    }

    private fun rows(v: JV?): List<FloatArray> = v.arr()?.list?.mapNotNull { r -> r.arr()?.list?.let { l -> FloatArray(l.size) { (l[it].num()?.toFloat() ?: 0f).let { x -> if (x.isFinite()) x.coerceIn(-1000f, 1000f) else 0f } } } } ?: emptyList()
    private fun f(o: JV.Obj, vararg keys: String, d: Float): Float {
        for (k in keys) o[k].num()?.toFloat()?.takeIf { it.isFinite() }?.let { return it }
        return d
    }

    fun primitive(o: JV.Obj, path: String, diag: Diagnostics): Sdf? {
        val name = (o["shape"] ?: o["type"]).str() ?: return null
        val e = Registry.lookup("primitive", name, path, diag, "box") ?: return null
        val size = vec3(o["size"])
        val r = f(o, "r", "radius", d = (size?.x ?: 1f) / 2)
        fun pos(v: Float) = v.coerceIn(0.001f, 5000f)
        return when (e.name) {
            "sphere" -> Sdf.Sphere(pos(r))
            "box" -> { val s = size ?: Vec3.all(f(o, "size", d = 1f)); Sdf.Box(Vec3(pos(s.x / 2), pos(s.y / 2), pos(s.z / 2)), f(o, "corner", d = 0f).coerceIn(0f, minOf(s.x, s.y, s.z) / 2)) }
            "roundBox" -> { val s = size ?: Vec3.all(1f); Sdf.Box(Vec3(pos(s.x / 2), pos(s.y / 2), pos(s.z / 2)), f(o, "corner", d = minOf(s.x, s.y, s.z) * 0.15f).coerceIn(0f, minOf(s.x, s.y, s.z) / 2)) }
            "cylinder" -> Sdf.CylinderY(pos(r), pos(f(o, "h", "height", d = size?.y ?: 1f) / 2), f(o, "corner", d = 0f))
            "cone" -> Sdf.ConeY(pos(f(o, "r1", "bottom", d = r)), f(o, "r2", "top", d = 0f).coerceIn(0f, 5000f), pos(f(o, "h", "height", d = 1f) / 2))
            "capsule" -> {
                val a = vec3(o["a"]); val b = vec3(o["b"])
                if (a != null && b != null) Sdf.Capsule(a, b, pos(f(o, "r", "radius", d = 0.2f)))
                else { val h = f(o, "h", "height", d = 1f); val rr = f(o, "r", "radius", d = 0.2f); Sdf.Capsule(Vec3(0f, -h / 2 + rr, 0f), Vec3(0f, h / 2 - rr, 0f), pos(rr)) }
            }
            "torus" -> Sdf.Torus(pos(f(o, "R", "major", d = 1f)), pos(f(o, "r", "minor", d = 0.25f)))
            "ellipsoid" -> { val s = size ?: Vec3.all(1f); Sdf.Ellipsoid(Vec3(pos(s.x / 2), pos(s.y / 2), pos(s.z / 2))) }
            "octahedron" -> Sdf.Octahedron(pos(r))
            "pyramid" -> Sdf.Pyramid(pos(f(o, "h", "height", d = 1f)), pos(f(o, "base", d = 1f) / 2))
            "plane" -> Sdf.Ground(f(o, "level", "y", d = 0f))
            "wedge" -> { val s = size ?: Vec3(1f, 1f, 1f); Sdf.Extrude(listOf(floatArrayOf(-s.x / 2, -s.y / 2), floatArrayOf(s.x / 2, -s.y / 2), floatArrayOf(-s.x / 2, s.y / 2)), pos(s.z / 2)) }
            "prism", "extrude" -> {
                val pts = o["points"].arr()?.list?.mapNotNull { pp -> pp.arr()?.list?.let { l -> if (l.size >= 2) floatArrayOf(l[0].num()?.toFloat() ?: 0f, l[1].num()?.toFloat() ?: 0f) else null } }
                if (pts == null || pts.size < 3) { diag.warn(path, "few_points", "extrude needs \"points\":[[x,y],...] (3+)."); return null }
                Sdf.Extrude(pts.take(64), pos(f(o, "depth", d = 1f) / 2), f(o, "corner", d = 0f))
            }
            "curve" -> {
                val rr = f(o, "r", "radius", d = size?.x?.let { it / 2 } ?: 0.1f)
                val pts = rows(o["points"]).filter { it.size >= 3 }.map { floatArrayOf(it[0], it[1], it[2], abs(it.getOrElse(3) { rr })) }
                if (pts.isEmpty()) { diag.warn(path, "few_points", "curve needs \"points\":[[x,y,z,radius],...] (2+)."); return null }
                if (pts.size == 1) Sdf.Sphere(pos(pts[0][3])).at(pts[0][0], pts[0][1], pts[0][2]) else Sdf.Own(OwnShape.tube(pts))
            }
            "loft" -> {
                val ax = when (o["axis"].str()?.lowercase()) { "x" -> 0; "y" -> 1; else -> 2 }; val round = f(o, "round", d = 1f)
                val pts = rows(o["sections"] ?: o["points"]).filter { it.size >= 3 }.map { floatArrayOf(it[0], abs(it[1]), abs(it[2]), 0f, it.getOrElse(3) { 0f }, it.getOrElse(4) { round }) }
                OwnShape.loft(pts, ax)?.let { Sdf.Own(it) } ?: run { diag.warn(path, "few_points", "loft needs \"sections\":[[along,width,height,up,round],...] (2+)."); return null }
            }
            "mesh" -> {
                val v = rows(o["points"] ?: o["vertices"]).filter { it.size >= 3 }.map { Vec3(it[0], it[1], it[2]) }; val fc = rows(o["faces"]).map { l -> IntArray(l.size) { l[it].toInt() } }.filter { it.size >= 3 }
                val all = if (fc.isEmpty() && v.size >= 3) listOf(IntArray(v.size) { it }) else fc
                if (all.sumOf { it.size - 2 } > OwnShape.MAX_TRIS) diag.warn(path, "many_faces", "mesh: only the first ${OwnShape.MAX_TRIS} triangles are used.")
                OwnShape.mesh(v, all, f(o, "thick", "thickness", d = 0.03f))?.let { Sdf.Own(it) } ?: run { diag.warn(path, "few_points", "mesh needs \"points\":[[x,y,z],...] and \"faces\":[[0,1,2],...] (numbers of points, from 0)."); return null }
            }
            "formula" -> {
                val text = (o["f"] ?: o["formula"] ?: o["code"] ?: o["d"]).str(); if (text.isNullOrBlank()) { diag.warn(path, "no_formula", "formula needs \"f\":\"length(x,y,z)-0.5\"."); return null }
                try { Sdf.Own(OwnShape.formula(text, (size ?: Vec3.all(f(o, "size", d = 2f))).let { Vec3(it.x.coerceIn(0.01f, 100f), it.y.coerceIn(0.01f, 100f), it.z.coerceIn(0.01f, 100f)) })) }
                catch (e: Exception) { diag.warn(path, "bad_formula", "formula left out: ${e.message}."); return null }
            }
            "revolve" -> {
                val pts = o["profile"].arr()?.list?.mapNotNull { pp -> pp.arr()?.list?.let { l -> if (l.size >= 2) floatArrayOf(abs(l[0].num()?.toFloat() ?: 0f), l[1].num()?.toFloat() ?: 0f) else null } }
                if (pts == null || pts.size < 2) { diag.warn(path, "few_points", "revolve needs \"profile\":[[r,y],...]."); return null }
                // close the profile on the axis
                val prof = ArrayList<FloatArray>()
                prof.add(floatArrayOf(0f, pts.first()[1])); prof.addAll(pts.take(62)); prof.add(floatArrayOf(0f, pts.last()[1]))
                Sdf.Revolve(prof)
            }
            else -> Sdf.Box(Vec3.all(0.5f))
        }
    }

    // ---- world / time of day -----------------------------------------
    private fun world(w: JV.Obj, path: String, diag: Diagnostics, render: JV.Obj?): World3 {
        val p = Params(Registry.find("node", "world3d"), w, path, diag, setOf("sky", "fog", "ground", "sun", "moon", "preset", "hdri", "environment", "env", "hdriRotation", "hdriIntensity", "hdriBackground"))
        val sky = w["sky"].obj() ?: (w["sky"].str()?.let { JV.Obj(linkedMapOf("type" to JV.Str(it))) }) ?: JV.Obj()
        var skyType = Registry.norm(sky["type"].str() ?: "day")
        val time = Registry.norm(w["time"].str() ?: if (skyType == "night") "night" else if (skyType == "sunset") "sunset" else "afternoon")
        val transparent = skyType == "none" || skyType == "transparent" || (render?.get("background").str()?.lowercase() == "transparent")
        // sun elevation / colour by time
        data class T(val elev: Float, val az: Float, val col: String, val pow: Float, val zen: String, val hor: String, val amb: Float, val exp: Float)
        val t = when (time) {
            "dawn" -> T(5f, 80f, "#ff9f7a", 2.2f, "#3d5a8a", "#f2b09a", 0.55f, 1.35f)
            "morning" -> T(22f, 110f, "#ffe2c0", 3.3f, "#4f86c9", "#cfe0ee", 0.8f, 1.0f)
            "noon" -> T(68f, 160f, "#fff7ec", 4.2f, "#3d79c4", "#c2d8ec", 0.95f, 0.85f)
            "golden" -> T(9f, 250f, "#ffbf7f", 3.0f, "#5a7fb8", "#f3c79a", 0.65f, 1.1f)
            "sunset" -> T(3f, 260f, "#ff8a4c", 2.4f, "#2f3f73", "#ff9c63", 0.5f, 1.3f)
            "dusk" -> T(-6f, 270f, "#ff6a3a", 0f, "#141c3a", "#5a4a6a", 0.3f, 2.0f)
            "night" -> T(-20f, 0f, "#000000", 0f, "#0a1430", "#1c2742", 0.32f, 1.8f)
            else -> T(40f, 210f, "#fff1dc", 3.9f, "#4a83c8", "#c9dcec", 0.9f, 0.9f)   // afternoon
        }
        if (skyType == "day" && (time == "night" || time == "dusk")) skyType = "night"
        val night = time == "night" || time == "dusk" || skyType == "night"
        val sunJ = w["sun"].obj()
        val elev = sunJ?.get("elevation").num()?.toFloat() ?: t.elev
        val az = sunJ?.get("azimuth").num()?.toFloat() ?: t.az
        val er = Math.toRadians(elev.toDouble()).toFloat(); val ar = Math.toRadians(az.toDouble()).toFloat()
        var sunDir = (vec3(sunJ?.get("dir")) ?: Vec3(sin(ar) * cos(er), sin(er), cos(ar) * cos(er))).normalized()
        var sunCol = Materials3D.linear(sunJ?.get("color").str()?.let { Colors.parse(it) } ?: Colors.parse(t.col)!!)
        var sunPow = sunJ?.get("power").num()?.toFloat() ?: t.pow
        var zen = Materials3D.linear(sky["zenith"].str()?.let { Colors.parse(it) } ?: Colors.parse(t.zen)!!)
        var hor = Materials3D.linear(sky["horizon"].str()?.let { Colors.parse(it) } ?: Colors.parse(t.hor)!!)
        if (skyType == "overcast") {
            zen = Vec3(0.55f, 0.58f, 0.62f); hor = Vec3(0.7f, 0.72f, 0.74f); sunPow *= 0.25f
        }
        if (skyType == "studio") {
            val c = Materials3D.linear(sky["color"].str()?.let { Colors.parse(it) } ?: Colors.parse("#e9ecef")!!)
            zen = c; hor = c; sunDir = Vec3(-0.45f, 0.75f, 0.5f).normalized(); sunCol = Vec3(1f, 1f, 1f); sunPow = 3.2f
        }
        val moonJ = sky["moon"].obj()
        val moonDir = (vec3(moonJ?.get("dir")) ?: Vec3(-0.4f, 0.55f, -1f)).normalized()
        if (night) {
            // moonlight as the "sun"
            sunDir = moonDir; sunCol = Vec3(0.55f, 0.65f, 1f); sunPow = (moonJ?.get("power").num()?.toFloat() ?: 0.6f)
        }
        val fogJ = w["fog"].obj()
        // no fog asked: almost clear by day (a light aerial haze), a little at night
        val fogD = (fogJ?.get("density").num()?.toFloat() ?: w["fog"].num()?.toFloat() ?: if (night) 0.006f else 0.0006f).coerceIn(0f, 1f)
        val fogC = fogJ?.get("color").str()?.let { Colors.parse(it) }?.let { Materials3D.linear(it) } ?: (hor * 0.9f + zen * 0.1f)
        val ground = Materials3D.linear(Colors.parse(if (night) "#1a1c20" else "#6b6a5a")!!)
        return World3(skyType, sunDir, sunCol, sunPow, (sky["sunSize"].num()?.toFloat() ?: 1f).coerceIn(0.2f, 6f),
            zen, hor, ground,
            p.numOr("ambient", t.amb).coerceIn(0f, 4f),
            fogD, fogC, (fogJ?.get("height").num()?.toFloat() ?: 0.08f).coerceIn(0f, 2f),
            (sky["clouds"].num()?.toFloat() ?: if (skyType == "overcast") 0.9f else 0.25f).coerceIn(0f, 1f),
            (sky["stars"].num()?.toFloat() ?: if (night) 0.6f else 0f).coerceIn(0f, 1f),
            moonDir, (moonJ?.get("size").num()?.toFloat() ?: 1f).coerceIn(0f, 5f),
            p.amount("snow", 0f), p.amount("wet", 0f), p.amount("windowsLit", if (night) 0.65f else 0f),
            (w["exposure"].num()?.toFloat() ?: t.exp).coerceIn(0.05f, 20f), night, transparent)
    }

    private fun copyFog(w: World3, density: Float, height: Float) = World3(w.skyType, w.sunDir, w.sunColor, w.sunPower, w.sunSize, w.zenith, w.horizon, w.groundColor,
        w.ambient, density, w.fogColor, height, w.clouds, w.stars, w.moonDir, w.moonSize, w.snow, w.wet, w.windowsLit, w.exposure, w.night, w.transparent)

    private fun copyWorld(w: World3, snow: Float) = World3(w.skyType, w.sunDir, w.sunColor, w.sunPower, w.sunSize, w.zenith, w.horizon, w.groundColor,
        w.ambient, w.fogDensity, w.fogColor, w.fogHeight, w.clouds, w.stars, w.moonDir, w.moonSize, snow, w.wet, w.windowsLit, w.exposure, w.night, w.transparent)

    private fun camera(c: JV.Obj?, objects: List<Obj3>, terrain: TerrainSpec?, aspect: Float, diag: Diagnostics, path: String, extra: List<Aabb> = emptyList()): Camera3 {
        val fov = (c?.get("fov").num()?.toFloat() ?: 45f).coerceIn(5f, 120f)
        val ap = (c?.get("aperture").num()?.toFloat() ?: 0f).coerceIn(0f, 0.5f)
        val pos = vec3(c?.get("pos") ?: c?.get("position"))
        var target = vec3(c?.get("lookAt") ?: c?.get("target"))
        if (pos != null && target == null) {
            c?.get("rot")?.let { r ->
                val yaw = (r.obj()?.get("yaw") ?: r).num()?.toFloat() ?: 0f
                val pitch = r.obj()?.get("pitch").num()?.toFloat() ?: 0f
                val dir = Quat.fromYawPitchRoll(yaw, pitch, 0f).rotate(Vec3(0f, 0f, -1f))
                target = pos + dir * 10f
            }
        }
        if (pos != null && target != null) {
            if ((target!! - pos).length() < 0.01f) { diag.warn(path, "camera_same", "camera pos and lookAt are the same point."); target = pos + Vec3(0f, 0f, -1f) }
            val focus = c?.get("focus").num()?.toFloat() ?: (target!! - pos).length()
            return Camera3(pos, target!!, fov, ap, focus.coerceIn(0.05f, 10000f))
        }
        // real terrain without a camera: a vista from the south-west, above the land
        if (pos == null && terrain?.real == true && extra.isEmpty() && objects.none { !it.unbounded && it.label != "terrain" }) {
            val hf = terrain.hf!!
            val d = terrain.size * 1.1f
            val ex = d * 0.62f; val ez = d * 0.8f
            val gy = max(terrain.heightAt(-ex, ez), terrain.heightAt(-ex * 0.5f, ez * 0.5f))
            val top = hf.maxH + terrain.shift
            val p = Vec3(-ex, max(gy + 30f, top * 0.55f + gy * 0.45f + terrain.size * 0.12f), ez)
            val tgt = target ?: Vec3(0f, (top + gy) * 0.5f, 0f)
            diag.info(path, "camera_vista", "No camera given - placed a vista camera at [${"%.0f".format(p.x)}, ${"%.0f".format(p.y)}, ${"%.0f".format(p.z)}] looking at the centre.")
            return Camera3(p, tgt, fov, ap, (tgt - p).length())
        }
        // auto-frame the bounded objects: 3/4 view from the front, a little above
        val b = (objects.filter { !it.unbounded && it.bounds.isFinite() }.map { it.bounds } + extra).reduceOrNull { a, bb -> a.union(bb) }
        val center = b?.center ?: Vec3(0f, 1f, 0f)
        val rad = (b?.radius() ?: 5f).coerceIn(0.3f, 500f)
        val vfov = Math.toRadians(fov.toDouble()).toFloat()
        val fit = if (aspect < 1f) vfov * aspect else vfov
        val dist = rad / tan(fit / 2) * 1.05f
        val dir = Vec3(0.55f, 0.32f, 1f).normalized()
        var p = center + dir * dist
        val gy = terrain?.heightAt(p.x, p.z) ?: 0f
        if (p.y < gy + 1.6f) p = Vec3(p.x, gy + 1.6f, p.z)
        target = target ?: Vec3(center.x, center.y * 0.85f, center.z)
        if (pos != null) p = pos
        return Camera3(p, target!!, fov, ap, (target!! - p).length())
    }

    private fun render(r: JV.Obj?, path: String, diag: Diagnostics): Render3 {
        val p = Params(Registry.find("node", "render3d"), r ?: JV.Obj(), path, diag, setOf("background"))
        val q = p.choice("quality")
        val style = p.choice("style")
        val spp = if (p.has("samples")) p.num("samples").toInt() else when (q) { "preview" -> 1; "high" -> 64; else -> 12 }
        return Render3(q, style, spp.coerceIn(1, 256),
            when (q) { "preview" -> 120; "high" -> 240; else -> 200 },
            when (q) { "preview" -> 24; "high" -> 64; else -> 40 },
            when (q) { "preview" -> 3; else -> 5 },
            when (q) { "preview" -> 1; "high" -> 3; else -> 2 },
            r?.get("exposure").num()?.toFloat(),
            p.num("outline"),
            when (q) { "preview" -> 6_000L; "high" -> 45_000L; else -> 25_000L },
            // path tracing (real bounce light) needs ~100+ samples to stop being grainy, which a
            // phone can't reach at full size: only on request, never implied by "high"
            style == "pathtraced")
    }
}

// Camera uniforms shared by the Android renderer and the JVM tests.
class CamBasis(val pos: Vec3, val r: Vec3, val u: Vec3, val f: Vec3, val tanHalf: Float, val aperture: Float, val focus: Float)

fun cameraBasis(c: Camera3): CamBasis {
    val f = c.forward
    var r = f cross Vec3.UP
    if (r.length() < 1e-4f) r = f cross Vec3(0f, 0f, 1f)
    r = r.normalized()
    val u = (r cross f).normalized()
    return CamBasis(c.pos, r, u, f, tan(Math.toRadians(c.fov.toDouble()).toFloat() / 2f), c.aperture, c.focus)
}
