package baby.bot.draw.three

import baby.bot.draw.assets.AssetEnv
import baby.bot.draw.assets.AssetStore
import baby.bot.draw.assets.EnvMap
import baby.bot.draw.assets.EnvPrep
import baby.bot.draw.assets.Heightfield
import baby.bot.draw.assets.MeshModel
import baby.bot.draw.assets.PbrSet
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.math.Mat4
import baby.bot.draw.math.Vec3

// ============================================================
// Assets inside a 3D scene (GLES renderer only):
//   Env3      an HDRI sky: image-based light + background
//   PbrSet    texture layers (albedo / normal / rough-ao-metal arrays)
//   MeshInst  a glTF model placed in the world (rasterised and depth-
//             composited with the SDF scene, lit by the same lights)
// AssetCollector fetches them while the scene is parsed and turns every
// failure into a diagnostic + the procedural fallback, never a crash.
// ============================================================

class Env3(val ref: String, val map: EnvMap, val intensity: Float, val background: Boolean, val blur: Float)

class MeshInst(val id: String, val ref: String, val model: MeshModel, val m: Mat4, val bounds: Aabb, val tint: Vec3?) {
    // level of detail this copy is drawn with (0 = full mesh), set by AssetCollector.fitLods
    var lod: Int = 0
    // level asked for in the scene ("lod": n); null = chosen by distance
    var forceLod: Int? = null
    val level: baby.bot.draw.assets.LodLevel get() = model.lods().let { it[lod.coerceIn(0, it.size - 1)] }
    // level drawn into the sun's shadow map: never finer than its 20 cm texels need
    var shadowLod: Int = 0
    val shadowLevel: baby.bot.draw.assets.LodLevel get() = model.lods().let { it[kotlin.math.max(lod, shadowLod).coerceIn(0, it.size - 1)] }
    val triangles: Long get() = level.triangles
}

class Assets3(val env: Env3?, val layers: List<PbrSet>, val meshes: List<MeshInst>, val credits: List<String>) {
    val any: Boolean get() = env != null || layers.isNotEmpty() || meshes.isNotEmpty()
    fun meshBounds(): Aabb? = meshes.map { it.bounds }.reduceOrNull { a, b -> a.union(b) }
    companion object { val NONE = Assets3(null, emptyList(), emptyList(), emptyList()) }
}

class AssetCollector(val on: Boolean, private val diag: Diagnostics) {

    companion object {
        const val MAX_LAYERS = 8
        const val MAX_MESH_INSTANCES = 2000
        // image height the levels of detail are chosen for (a copy's error stays under ~1 px)
        const val LOD_REF_HEIGHT = 1440f
        // triangles drawn per pass (all copies counted) and unique geometry on the GPU:
        // AssetEnv.triBudget / gpuGeoMb (set from the phone's RAM)
        val MAX_DRAWN_TRIS: Long get() = AssetEnv.triBudget
        val MAX_GPU_GEOMETRY_MB: Long get() = AssetEnv.gpuGeoMb
    }

    val layers = ArrayList<PbrSet>()
    private val layerIdx = HashMap<String, Int>()
    private val failed = HashSet<String>()
    var env: Env3? = null
    val meshes = ArrayList<MeshInst>()
    var lodSummary: String = ""

    // "grass_bermuda_01 is a MODEL ..." when an id sits in the wrong slot, else null
    private fun wrongSlot(ref: String, want: String): String? {
        val t = try { AssetStore.typeOf(ref) } catch (_: Exception) { null } ?: return null
        if (t == want) return null
        return "'$ref' is a${if (t == "hdri") "n HDRI sky" else if (t == "model") " 3D MODEL" else " texture"}, not a${if (want == "hdri") "n HDRI" else " $want"}: use it as " + when (t) {
            "model" -> "its own object {\"model\":\"$ref\",\"pos\":[x,0,z]} or with \"scatter\""
            "texture" -> "{\"material\":{\"texture\":\"$ref\"}} or terrain \"textures\""
            else -> "\"world\":{\"hdri\":\"$ref\"}"
        }
    }

    private fun off(path: String, what: String): Boolean {
        if (on) return false
        if (failed.add("off:$what")) {
            val why = if (!AssetEnv.enabled) "assets are switched off in Settings" else "assets are not available here"
            diag.warn(path, "assets_off", "$what skipped - $why. Used the built-in look instead.")
        }
        return true
    }

    // texture layer for a ref; -1 when it can't be loaded
    fun layer(ref: String, path: String): Int {
        layerIdx[ref]?.let { return it }
        if (off(path, "texture '$ref'")) return -1
        if (ref in failed) return -1
        if (layers.size >= MAX_LAYERS) {
            diag.warn(path, "too_many_textures", "Only $MAX_LAYERS different textures per scene - '$ref' used a plain material.")
            failed.add(ref); return -1
        }
        return try {
            val set = AssetStore.texture(ref)
            layers.add(set)
            layerIdx[ref] = layers.size - 1
            layers.size - 1
        } catch (e: Exception) {
            failed.add(ref)
            val ws = wrongSlot(ref, "texture")
            if (ws != null) diag.warn(path, "wrong_asset_type", "$ws - used a plain material here.")
            else diag.warn(path, "texture_failed", "Texture '$ref' could not be loaded (${e.message?.take(120)}) - used a plain material.", "check the id with draw_catalog kind=asset")
            -1
        }
    }

    fun tileOf(layer: Int): Float = layers.getOrNull(layer)?.tileMeters ?: 2f

    // MaterialTable.resolver: texRef -> layers
    fun resolve(m: MatDef): MatDef {
        val r = m.texRef ?: return m
        val l = layer(r, "material")
        if (l < 0) return m.untextured()
        return m.copy(texLayers = listOf(l), texTile = if (m.texTile.isNotEmpty()) m.texTile else listOf(tileOf(l)))
    }

    fun env(ref: String, res: String, rotation: Float, intensity: Float, background: Boolean, blur: Float, path: String): Env3? {
        if (off(path, "HDRI '$ref'")) return null
        return try {
            val img = AssetStore.hdri(ref, res)
            val e = Env3(ref, EnvPrep.build(img, rotation, if (res.startsWith("4")) 4096 else 2048), intensity, background, blur)
            env = e
            e
        } catch (e: Exception) {
            wrongSlot(ref, "hdri")?.let { ws -> diag.warn(path, "wrong_asset_type", "$ws - used the built-in sky."); return null }
            diag.warn(path, "hdri_failed", "HDRI '$ref' could not be loaded (${e.message?.take(120)}) - used the built-in sky.", "check the id with draw_catalog kind=asset type=hdri")
            null
        }
    }

    fun model(ref: String, path: String): MeshModel? {
        if (off(path, "model '$ref'")) return null
        if (ref in failed) return null
        return try { AssetStore.model(ref) } catch (e: Exception) {
            failed.add(ref)
            wrongSlot(ref, "model")?.let { ws -> diag.warn(path, "wrong_asset_type", "$ws - skipped."); return null }
            diag.warn(path, "model_failed", "Model '$ref' could not be loaded (${e.message?.take(120)}) - skipped.", "check the id with draw_catalog kind=asset type=model")
            null
        }
    }

    fun place(id: String, ref: String, model: MeshModel, m: Mat4, tint: Vec3?, path: String): MeshInst? {
        if (meshes.size >= MAX_MESH_INSTANCES) { diag.warn(path, "too_many_models", "More than $MAX_MESH_INSTANCES model copies - the rest were dropped."); return null }
        // no triangle check here: every copy is placed, then fitLods picks a level of
        // detail for each so the whole scene fits (far copies get the simpler versions)
        val b = Aabb(model.bmin, model.bmax).transform(m)
        val mi = MeshInst(id, ref, model, m, b, tint)
        meshes.add(mi)
        model.notes.forEach { diag.info(path, "model_note", "$ref: $it") }
        return mi
    }

    fun heightfield(place: String?, lat: Double?, lon: Double?, sizeM: Float, n: Int, path: String): Heightfield? {
        if (off(path, "real terrain")) return null
        var la = lat; var lo = lon
        var label = place ?: "%.4f, %.4f".format(java.util.Locale.US, lat ?: 0.0, lon ?: 0.0)
        if ((la == null || lo == null) && place != null) {
            val g = try { AssetEnv.geocoder?.find(place) } catch (_: Exception) { null }
            if (g == null) {
                diag.warn(path, "place_unknown", "Couldn't find the place '$place' - used generated terrain.", "give \"lat\" and \"lon\" instead")
                return null
            }
            la = g[0]; lo = g[1]
        }
        if (la == null || lo == null) { diag.warn(path, "no_place", "real terrain needs \"place\" or \"lat\"+\"lon\" - used generated terrain."); return null }
        label = place ?: label
        return try { AssetStore.heightfield(la, lo, sizeM, n, label) } catch (e: Exception) {
            diag.warn(path, "terrain_failed", "Real terrain for '$label' could not be loaded (${e.message?.take(120)}) - used generated terrain.")
            null
        }
    }

    // Picks a level of detail for every model copy: the finest the scene's triangle
    // budget allows. A level's error on screen is the larger of how far its merged
    // vertices move (grid cell) and how much of the crown's leaf cards it dropped
    // (a see-through tree is a big error even when its outline doesn't move). It
    // starts strict (0.75 px) and loosens only as far as the budget needs, so the
    // near copies stay full and far ones lose detail first. Copies are only dropped,
    // farthest first, when even the coarsest levels don't fit.
    fun fitLods(cam: Camera3, aspect: Float, path: String) {
        if (meshes.isEmpty()) return
        val b = cameraBasis(cam)
        val pxPerM = LOD_REF_HEIGHT / (2f * b.tanHalf)        // pixels per metre at 1 m
        val halfAng = kotlin.math.atan(b.tanHalf * kotlin.math.sqrt(1f + aspect * aspect))
        class It(val mi: MeshInst, val dist: Float, val seen: Boolean, val scale: Float, val size: Float, val lods: List<baby.bot.draw.assets.LodLevel>)
        val items = meshes.map { mi ->
            val bb = mi.bounds; val p = cam.pos
            val dx = maxOf(bb.min.x - p.x, 0f, p.x - bb.max.x); val dy = maxOf(bb.min.y - p.y, 0f, p.y - bb.max.y); val dz = maxOf(bb.min.z - p.z, 0f, p.z - bb.max.z)
            val dist = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(0.5f)
            val v = bb.center - p; val vl = v.length(); val r = bb.radius()
            val seen = vl <= r || kotlin.math.acos(((v dot b.f) / vl).coerceIn(-1f, 1f)) <= halfAng + kotlin.math.asin((r / vl).coerceAtMost(1f))
            val sc = kotlin.math.sqrt(mi.m.m[0] * mi.m.m[0] + mi.m.m[1] * mi.m.m[1] + mi.m.m[2] * mi.m.m[2])
            It(mi, dist, seen, sc, (mi.model.bmax - mi.model.bmin).length() * sc, mi.model.lods())
        }
        fun err(it: It, l: baby.bot.draw.assets.LodLevel): Float {
            val geom = l.cell * it.scale * pxPerM / it.dist
            // missing leaf cards: the crown's size on screen times the share gone
            val cards = (1f - l.keep) * it.size * pxPerM / it.dist * 0.04f
            return kotlin.math.max(geom, cards)
        }
        fun pick(tol: Float) {
            for (it in items) {
                // copies outside the picture only cast shadows: four times coarser
                val e = tol * (if (it.seen) 1f else 4f)
                var k = 0
                // a level with almost nothing left (2% of the model) is never chosen
                for (j in it.lods.indices) if (err(it, it.lods[j]) <= e && it.lods[j].triangles >= it.lods[0].triangles / 50) k = j else break
                it.mi.lod = it.mi.forceLod?.coerceAtMost(it.lods.size - 1) ?: k
            }
        }
        fun tris() = items.sumOf { it.mi.triangles }
        fun geoMb() = (items.map { it.mi.level } + items.map { it.mi.shadowLevel }).distinct().sumOf { it.bytes } / (1024 * 1024)
        val tol0 = 0.75f
        var tol = tol0
        pick(tol)
        // over budget: coarsen one copy one level at a time, always where it saves the most
        // triangles for the least error added on screen. The old way loosened everything
        // together, so 34 cheap grass clumps went to their emptiest level to make room for
        // 7M-triangle firs; now the far firs give way first.
        run {
            var total = tris()
            // a level with almost nothing left (2% of the model) is never chosen
            fun usable(it: It, j: Int) = j < it.lods.size && it.lods[j].triangles >= it.lods[0].triangles / 50
            val pq = java.util.PriorityQueue<Pair<Double, It>>(compareByDescending { it.first })
            fun push(it: It) {
                if (it.mi.forceLod != null) return
                val j = it.mi.lod
                if (!usable(it, j + 1)) return
                val saved = (it.lods[j].triangles - it.lods[j + 1].triangles).toDouble()
                if (saved <= 0) return
                val de = (err(it, it.lods[j + 1]) - err(it, it.lods[j])).coerceAtLeast(0.01f) * (if (it.seen) 1f else 0.25f)
                pq.add(saved / de to it)
            }
            if (total > MAX_DRAWN_TRIS) {
                items.forEach { push(it) }
                while (total > MAX_DRAWN_TRIS && pq.isNotEmpty()) {
                    val (_, it) = pq.poll()
                    val j = it.mi.lod
                    if (!usable(it, j + 1)) continue
                    total -= it.lods[j].triangles - it.lods[j + 1].triangles
                    it.mi.lod = j + 1
                    push(it)
                }
                tol = 2f
            }
        }
        while (geoMb() > MAX_GPU_GEOMETRY_MB && tol < 400f) { tol *= 1.2f; pick(tol) }
        // the shadow map has ~2048 texels across all models: finer geometry than two
        // texels is wasted there (crowns keep at least half their cards so shadows stay full)
        meshes.map { it.bounds }.reduceOrNull { a, c -> a.union(c) }?.let { mb ->
            val texel = mb.radius() * 2.1f / 2048f
            for (it in items) {
                var k = 0
                for (j in it.lods.indices) if (it.lods[j].cell * it.scale <= texel * 2f && it.lods[j].keep >= 0.45f) k = j
                it.mi.shadowLod = k
            }
        }
        if (tris() > MAX_DRAWN_TRIS || geoMb() > MAX_GPU_GEOMETRY_MB) {
            val far = items.sortedByDescending { it.dist }.toMutableList()
            var dropped = 0
            while (far.isNotEmpty() && (far.sumOf { it.mi.triangles } > MAX_DRAWN_TRIS || far.map { it.mi.level }.distinct().sumOf { it.bytes } / (1024 * 1024) > MAX_GPU_GEOMETRY_MB)) {
                meshes.remove(far.removeAt(0).mi); dropped++
            }
            diag.warn(path, "models_too_heavy", "The models don't fit the scene's triangle budget (${MAX_DRAWN_TRIS / 1_000_000}M) even simplified - the $dropped farthest copies were dropped.")
        }
        if (tol > 1.5f) diag.info(path, "lod_coarser", "many heavy models: far copies simplified ${"%.1f".format(tol / 1.5f)}x more than usual to fit the triangle budget")
        // "pine_tree_01 x60 (2 full, 58 simplified)"
        lodSummary = meshes.groupBy { it.ref }.entries.joinToString(", ") { (ref, l) ->
            val full = l.count { it.lod == 0 }
            "${ref.substringAfter(':')} x${l.size}" + if (full == l.size) "" else " ($full full, " + l.filter { it.lod > 0 }.groupingBy { it.lod }.eachCount().toSortedMap().entries.joinToString(" ") { "L${it.key}x${it.value}" } + ")"
        }
    }

    fun result(credits: List<String>) = Assets3(env, layers.toList(), meshes.toList(), credits)
}
