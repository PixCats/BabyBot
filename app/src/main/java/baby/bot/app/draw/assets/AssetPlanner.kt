package baby.bot.draw.assets

// ============================================================
// Asset planner: one free asset for every part of a scene.
//
// Models search for "forest HDRI" and "pine tree" and stop there; the sky,
// the ground, the grass and the rocks are left to built-in generators and
// the picture mixes photo trees with cartoon ones. plan() goes through the
// parts one by one ("sky,ground,trees,grass,rocks,water") and returns, for
// each, the best asset, where it goes in the scene and a snippet to paste.
//
// It also picks the model that replaces a built-in tree / rock in realistic
// scenes (substitute): only something already on the phone, or light
// enough to download quickly and draw many copies of.
// ============================================================

object AssetPlanner {

    // one part of the scene and how to find an asset for it
    class Slot(
        val key: String,
        val type: String?,              // hdri | texture | model | null (built-in, no asset)
        val words: String,              // search words for this part
        val need: List<String>,         // one of these must be in the id / name / tags / categories
        val avoid: List<String>,        // none of these
        val prefer: List<String>,       // a little extra for these
        val count: Int                  // copies a scatter usually wants (models)
    )

    // more: extra snippets when the part asked for several different assets ("trees x3")
    class Pick(val element: String, val slot: Slot?, val best: AssetHit?, val alts: List<AssetHit>, val snippet: String, val note: String?, val more: List<String> = emptyList())

    private val SLOTS = listOf(
        Slot("sky", "hdri", "sky", emptyList(), listOf("indoor", "interior", "studio", "room"), listOf("skies", "pure skies", "puresky", "sky"), 1),
        Slot("ground", "texture", "ground", listOf("ground", "terrain", "soil", "dirt", "grass", "forest", "moss", "mud", "sand", "gravel", "leaves", "snow", "aerial"),
            listOf("brick", "tile", "tiles", "plaster", "planks", "fabric", "metal", "concrete", "wall", "roof", "carpet", "marble"), listOf("terrain", "ground"), 1),
        Slot("path", "texture", "path", listOf("path", "pathway", "trail", "road", "gravel", "cobble", "cobblestone", "pavement", "dirt"), listOf("wall", "roof"), listOf("path", "pathway", "trail"), 1),
        // (tree scans are tagged bark / leaves / branch / trunk: those words don't rule a model
        // out any more - the name has to say it is a tree instead, see natural())
        Slot("trees", "model", "tree", listOf("tree", "pine", "fir", "spruce", "oak", "birch", "palm"), listOf("stump", "roots", "log", "sapling", "dead", "fallen"), listOf("tree"), 24),
        Slot("grass", "model", "grass", listOf("grass"), listOf("aerial", "ground"), listOf("grass", "clump", "patch"), 160),
        Slot("plants", "model", "plant bush shrub fern", listOf("plant", "bush", "shrub", "fern", "flower", "sapling", "weed", "nettle", "thistle"), listOf("pot", "potted", "vase", "indoor"), listOf("plant", "bush", "fern"), 50),
        Slot("rocks", "model", "rock boulder stone", listOf("rock", "boulder", "stone"), listOf("wall", "brick", "statue", "bench"), listOf("rock", "boulder", "rocks"), 14),
        Slot("deadwood", "model", "log stump branch", listOf("log", "stump", "branch", "roots", "dead", "deadwood"), emptyList(), listOf("log", "stump"), 6),
        Slot("water", null, "water", emptyList(), emptyList(), emptyList(), 1),
        // mountains / hills / cliffs are the terrain itself - a "mountain" search found
        // sky photos and a scanned cliff face that stood like a giant slab
        Slot("mountains", null, "mountain", emptyList(), emptyList(), emptyList(), 1)
    )

    private val ALIASES = mapOf(
        "sky" to listOf("sky", "skies", "hdri", "hdr", "environment", "env", "background", "clouds", "lighting", "light", "weather", "sun"),
        "ground" to listOf("ground", "floor", "forest floor", "soil", "dirt", "terrain", "earth", "land", "meadow", "field", "lawn", "moss", "mud", "sand", "beach", "snow ground"),
        "path" to listOf("path", "trail", "road", "track", "walkway", "street", "pavement", "cobbles"),
        "trees" to listOf("trees", "tree", "pine", "pines", "fir", "firs", "spruce", "oak", "oaks", "birch", "forest", "woods", "conifer", "conifers", "palm", "palms"),
        "grass" to listOf("grass", "grasses", "grass clumps", "tufts", "tall grass"),
        "plants" to listOf("plants", "plant", "bushes", "bush", "shrubs", "shrub", "ferns", "fern", "flowers", "flower", "undergrowth", "saplings", "weeds", "vegetation"),
        "rocks" to listOf("rocks", "rock", "stones", "stone", "boulders", "boulder", "pebbles"),
        "deadwood" to listOf("logs", "log", "stumps", "stump", "branches", "deadwood", "fallen tree", "roots"),
        "water" to listOf("water", "lake", "river", "sea", "ocean", "pond", "stream", "puddle"),
        "mountains" to listOf("mountain", "mountains", "peaks", "peak", "hills", "hill", "cliffs", "cliff", "ridge", "ridges", "valley", "range", "alps", "canyon", "landscape", "terrain shape")
    )

    // climate: desert plants and sand only where the scene is dry or tropical;
    // valleys, forests and mountains get conifers / broadleaf and grass
    private val DRY = setOf("desert", "beach", "tropical", "tropics", "savanna", "savannah", "arid", "oasis", "island", "dune", "dunes", "coast", "caribbean", "sahara", "jungle", "safari", "africa", "karoo")
    private val DRY_ONLY = listOf("quiver", "palm", "cactus", "aloe", "baobab", "joshua", "succulent", "agave", "coconut", "sand", "beach", "desert", "dune",
        "jacaranda", "banana", "bamboo", "mango", "frangipani", "bougainvillea", "olive", "eucalyptus")
    private val GREEN = setOf("valley", "forest", "woods", "meadow", "field", "alpine", "mountain", "mountains", "lake", "river", "park", "countryside", "garden", "hills", "village", "farm", "glade", "creek", "stream", "spring", "summer", "autumn", "winter")
    private val COLD = setOf("alpine", "mountain", "mountains", "winter", "snow", "snowy", "nordic", "taiga", "boreal", "canada", "scandinavia", "highland", "highlands")

    // time of day in the scene -> words a sky photo of that time is tagged with
    private val TIMES = listOf(
        setOf("sunset", "golden", "dusk", "evening") to listOf("sunset", "dusk", "evening", "golden"),
        setOf("sunrise", "dawn", "morning") to listOf("sunrise", "dawn", "morning"),
        setOf("night", "midnight", "moon", "stars", "starry") to listOf("night", "moon", "stars"),
        setOf("overcast", "cloudy", "storm", "stormy", "rain", "rainy", "grey", "gray") to listOf("overcast", "cloudy", "storm"),
        setOf("noon", "midday", "afternoon", "sunny", "clear") to listOf("midday", "noon", "afternoon", "clear", "sunny"))

    // sky searches only use weather / time words from the scene: "forest" would
    // pick an HDRI shot inside a forest, which shows as a photo behind the trees
    private val SKY_WORDS = setOf("sunset", "sunrise", "dawn", "dusk", "evening", "morning", "noon", "midday", "afternoon", "golden", "overcast", "cloudy",
        "clouds", "storm", "stormy", "rain", "rainy", "clear", "sunny", "night", "winter", "snow", "snowy", "fog", "foggy", "misty", "mist", "summer", "autumn", "spring", "blue", "pink", "dramatic", "partly")

    fun slotFor(element: String): Slot? {
        val e = element.trim().lowercase()
        if (e.isEmpty()) return null
        val key = ALIASES.entries.firstOrNull { (_, a) -> e in a }?.key
            ?: ALIASES.entries.firstOrNull { (_, a) -> a.any { w -> e.split(' ').contains(w) } }?.key
        return SLOTS.firstOrNull { it.key == key }
    }

    private fun words(s: String) = s.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }

    private fun text(h: AssetHit) = (listOf(h.ref.substringAfterLast(':').substringAfterLast('/').replace('_', ' '), h.name.lowercase()) + h.tags + h.categories).joinToString(" ")

    // nature parts must be nature: a "pine" bookshelf (tagged for its wood) once
    // replaced a whole forest. Man-made categories and words never count here.
    private val NATURE = setOf("trees", "grass", "plants", "rocks", "deadwood")
    private val MAN_MADE = listOf("furniture", "shelf", "shelves", "bookshelf", "cabinet", "table", "desk", "chair", "seating", "bench", "stool",
        "decorative", "decoration", "props", "prop", "container", "containers", "crate", "box", "barrel", "appliance", "appliances", "electronics",
        "lighting", "lamp", "tool", "tools", "industrial", "food", "drink", "vehicle", "vehicles", "building", "buildings", "architecture",
        "interior", "kitchen", "bathroom", "office", "toy", "toys", "statue", "sculpture", "frame", "rack", "fence", "pot", "potted", "vase", "planter")
    // animals and characters are never plants or rocks: "Japanese Grass Lizard" (Sketchfab)
    // once became a scene's automatic grass, colour-checker card and all
    private val ANIMALS = listOf("lizard", "gecko", "snake", "frog", "toad", "bird", "owl", "eagle", "duck", "fish", "insect", "beetle", "butterfly", "spider",
        "ant", "bee", "dog", "cat", "horse", "cow", "deer", "fox", "wolf", "bear", "rabbit", "squirrel", "mouse", "rat", "animal", "creature", "character",
        "person", "human", "man", "woman", "girl", "boy", "skull", "skeleton", "bone", "bones", "fossil", "dinosaur", "shell", "crab", "turtle", "tortoise", "monster", "robot")
    private fun natural(h: AssetHit, slot: Slot): Boolean {
        val t = text(h)
        if (MAN_MADE.any { has(t, it) }) return false
        if (ANIMALS.any { has(t, it) }) return false
        // a tree is called a tree (or palm / conifer) in its own id or name, not just in a tag
        if (slot.key == "trees") {
            val own = (h.ref.substringAfterLast(':').replace('_', ' ') + " " + h.name).lowercase()
            if (listOf("tree", "palm", "conifer", "pine", "fir", "spruce", "oak", "birch", "maple", "beech", "willow", "larch", "cedar", "cypress").none { has(own, it) }) return false
            if (listOf("bark", "branch", "trunk", "leaf", "leaves", "twig", "stump", "log").any { has(own, it) }) return false
        }
        return true
    }

    private val LYING = listOf("trunk", "log", "stump", "fallen", "root", "branch", "branches", "bark", "driftwood")

    private fun has(t: String, w: String) = Regex("(^|[^a-z])" + Regex.escape(w) + "s?($|[^a-z])").containsMatchIn(t)

    // best assets for one part; scene = a few words about the whole picture
    fun candidates(slot: Slot, element: String, scene: String, limit: Int = 3, count: Int = slot.count, onlyLight: Boolean = false): List<AssetHit> {
        val type = slot.type ?: return emptyList()
        val sw = words(scene)
        val extra = if (slot.key == "sky") sw.filter { it in SKY_WORDS } else sw
        // the element's own words ("pine" in "pine trees") count most
        val own = words(element).filter { it !in setOf("trees", "tree", "rocks", "plants", "grass", "ground", "sky") }
        val q = (words(slot.words) + own + own + extra).joinToString(" ")
        val core = (own + words(slot.words).take(1)).distinct().take(2)
        val raw = AssetStore.searchScored(q, type, 80, core)
        val dry = sw.any { it in DRY }
        val time = TIMES.firstOrNull { (ws, _) -> sw.any { it in ws } }
        val ranked = raw.mapNotNull { (s, h) ->
            val t = text(h)
            if (slot.need.isNotEmpty() && slot.need.none { has(t, it) }) return@mapNotNull null
            if (slot.avoid.any { has(t, it) }) return@mapNotNull null
            if (slot.key in NATURE && !natural(h, slot)) return@mapNotNull null
            var sc = s / 100000 * 10
            if (slot.prefer.any { has(t, it) }) sc += 8
            own.forEach { w -> if (has(t, w)) sc += 12 }
            if (slot.key == "sky" && h.categories.any { it.contains("pure") || it == "skies" }) sc += 25
            if (h.local) sc += 10                          // instant, no download
            // low-poly (Poly Pizza) only when nothing realistic fits
            if (h.ref.startsWith("polypizza:")) sc -= 20
            // climate: no quiver trees / palms / sand in a green valley (unless asked by name)
            if (!dry && slot.key in setOf("trees", "plants", "ground", "path") && DRY_ONLY.any { w -> has(t, w) && own.none { o -> o == w } }) sc -= 150
            if (dry && slot.key == "ground" && listOf("sand", "desert", "dune", "beach").any { has(t, it) }) sc += 60
            // green scenes: grass / meadow ground; forest floor (dirt and leaves) only under trees -
            // a whole alpine valley came out brown
            if (!dry && slot.key == "ground" && sw.any { it in GREEN } && listOf("grass", "meadow", "lawn", "moss", "pasture").any { has(t, it) }) sc += 120
            if (!dry && slot.key == "ground" && sw.none { it == "forest" || it == "woods" } && listOf("leaves", "dirt", "mud", "soil", "gravel").any { has(t, it) } && listOf("grass", "meadow", "moss").none { has(t, it) }) sc -= 40
            if (slot.key == "trees" && sw.any { it in COLD } && listOf("pine", "fir", "spruce", "conifer", "larch").any { has(t, it) }) sc += 40
            // the sky photo of the time asked for (golden hour -> a sunset sky, not midday)
            if (slot.key == "sky" && time != null) {
                if (time.second.any { has(t, it) }) sc += 30
                else if (TIMES.filter { it !== time }.any { (_, tw) -> tw.any { has(t, it) } }) sc -= 15
            }
            // heavy scans: far copies are simplified, so the count is no problem - only
            // the first download is (hundreds of MB), unless it is on the phone already
            if (h.tris > AssetStore.HEAVY_TRIS && !h.local) { if (onlyLight) return@mapNotNull null; sc -= 15 }
            sc to h
        }.sortedByDescending { it.first }
        // Sketchfab has far more models than Poly Haven: when its best match is not among
        // the picks, it is offered as one more option (it used to be ranked out of sight)
        val top = ranked.take(limit).map { it.second }
        val sf = ranked.firstOrNull { it.second.ref.startsWith("sketchfab:") && it.second !in top }?.second
        return if (sf != null && limit >= 2) top + sf else top
    }

    // copies of this model that keep the scene under the triangle budget
    // what one part of a scene may spend: half the scene's triangle budget
    val forestBudget: Long get() = AssetEnv.triBudget / 2

    // every copy asked for: levels of detail make far copies cheap
    fun copiesFor(h: AssetHit, want: Int): Int = want

    // "trees x3" / "3 rocks" -> the part and how many different assets it wants (1-4)
    private fun variants(e: String): Pair<String, Int> {
        Regex("^(.*?)[\\s]*[x×*][\\s]*(\\d)$").find(e.trim())?.let { return it.groupValues[1].trim() to it.groupValues[2].toInt().coerceIn(1, 4) }
        Regex("^(\\d)[\\s]*[x×*]?[\\s]+(.*)$").find(e.trim())?.let { return it.groupValues[2].trim() to it.groupValues[1].toInt().coerceIn(1, 4) }
        return e.trim() to 1
    }

    // a real place whose elevation fits the scene's words (AWS terrain tiles), or null
    private fun realPlace(scene: String): String? {
        val w = words(scene).toSet()
        return when {
            "fjord" in w || "fjords" in w || "norway" in w -> "Geirangerfjord"
            "canyon" in w -> "Grand Canyon"
            "volcano" in w || "fuji" in w -> "Mount Fuji"
            "dolomites" in w -> "Tre Cime di Lavaredo"
            "scotland" in w || "highlands" in w || "glen" in w -> "Glen Coe"
            "yosemite" in w -> "Yosemite Valley"
            "patagonia" in w -> "Fitz Roy"
            "alpine" in w || "alps" in w || "swiss" in w -> "Lauterbrunnen"
            ("mountain" in w || "mountains" in w) && "lake" in w -> "Moraine Lake"
            "mountain" in w || "mountains" in w || "peaks" in w -> "Matterhorn"
            else -> null
        }
    }

    // the terrain shape the scene words call for (the ground snippet carries it)
    private fun terrainStyle(scene: String): String {
        val w = words(scene)
        return when {
            "valley" in w || "canyon" in w -> "valley"
            w.any { it in setOf("mountain", "mountains", "alpine", "alps", "peaks") } -> "mountains"
            w.any { it in setOf("desert", "dune", "dunes", "sahara") } -> "dunes"
            else -> "hills"
        }
    }

    fun plan(elements: List<String>, scene: String): List<Pick> = planRaw(elements, scene).map { p ->
        val st = terrainStyle(scene)
        if (st == "hills" || !p.snippet.contains("\"style\":\"hills\"")) p
        else Pick(p.element, p.slot, p.best, p.alts, p.snippet.replace("\"style\":\"hills\"", "\"style\":\"$st\""), p.note, p.more)
    }

    private fun planRaw(elements: List<String>, scene: String): List<Pick> = elements.map { el0 ->
        val (el, want) = variants(el0)
        val slot = slotFor(el)
        when {
            slot == null -> {
                // anything else ("bench", "car", "barrel"): a general search
                // the element's own words must match; scene words only order the hits
                val ew = words(el)
                val hits = try {
                    AssetStore.searchScored((ew + words(scene)).joinToString(" "), null, 60, ew).map { it.second }
                        .filter { h -> ew.isEmpty() || ew.any { has(text(h), it) } }.take(maxOf(3, want + 1))
                } catch (_: Exception) { emptyList() }
                Pick(el, null, hits.firstOrNull(), hits.drop(want), hits.firstOrNull()?.let { snippet(null, el, it) } ?: "", if (hits.isEmpty()) "nothing found - build it from generators/shapes" else null,
                    hits.drop(1).take(want - 1).map { snippet(null, el, it) })
            }
            slot.key == "mountains" -> {
                // a different land every time: the style from the scene's words, height / scale /
                // seed varied (the same snippet every call made every picture the same valley)
                val st = terrainStyle(scene).let { if (it == "hills" && words(scene).none { w -> w in setOf("hills", "hill", "meadow", "countryside", "rolling", "farm") }) "valley" else it }
                val rnd = java.util.Random(System.nanoTime())
                val (h, sc0) = when (st) {
                    "valley" -> (35 + rnd.nextInt(40)) to (45 + rnd.nextInt(30))
                    "mountains" -> (40 + rnd.nextInt(60)) to (50 + rnd.nextInt(40))
                    "dunes" -> (5 + rnd.nextInt(8)) to (20 + rnd.nextInt(15))
                    else -> (8 + rnd.nextInt(14)) to (35 + rnd.nextInt(30))
                }
                val place = realPlace(scene)
                Pick(el, slot, null, emptyList(),
                    """{"gen":"terrain","style":"$st","height":$h,"scale":$sc0,"seed":${rnd.nextInt(1000)},"size":${150 + rnd.nextInt(80)},"textures":"auto"}""",
                    "mountains are the terrain itself, never a model. In a realistic picture a valley / mountains / hills terrain becomes the real elevation of a real valley automatically (km wide; keep the camera, lake and trees near x,z = 0 on its floor, camera 2-10 m up). Vary the seed for a different place. 'valley' = a floor near x=0 (put the river/lake there) bending between uneven walls; 'mountains' = peaks everywhere; 'hills' = rolling land." +
                        (if (place != null) " Or real mountains: {\"gen\":\"terrain\",\"real\":\"$place\",\"textures\":\"auto\"} (real elevation, km wide)" else ""))
            }
            slot.type == null -> Pick(el, slot, null, emptyList(),
                """{"gen":"water","type":"river","width":8,"path":[[-6,0,60],[4,0,20],[-3,0,-15],[6,0,-90]]} or a lake {"gen":"water","type":"lake","pos":[0,0,-15],"size":20} (natural shore; or "outline":[[x,z],...])""",
                "built-in water (reflections + waves) - no photo asset needed. A river follows its path (smoothed, digs its own bed and valley); run it past the land's edge")
            else -> {
                val c = try { candidates(slot, el, scene, maxOf(3, want + 1)) } catch (e: Exception) { emptyList() }
                val best = c.firstOrNull()
                Pick(el, slot, best, c.drop(want), best?.let { snippet(slot, el, it) } ?: "",
                    when {
                        best == null -> "no match - use the built-in " + when (slot.key) { "trees" -> "tree generator"; "rocks" -> "rock generator"; "ground" -> "terrain"; else -> "look" }
                        slot.key == "sky" && best.categories.none { it.contains("pure") || it == "skies" } && !best.ref.contains("sky") -> "photo of a place, not open sky: it shows behind your scene"
                        best.tris > AssetStore.HEAVY_TRIS && !best.local -> "heavy scan: big first download"
                        else -> null
                    }, c.drop(1).take(want - 1).map { snippet(slot, el, it) })
            }
        }
    }

    fun snippet(slot: Slot?, element: String, h: AssetHit): String = when {
        h.type == "hdri" -> """"world":{"hdri":"${h.ref}"}"""
        h.type == "texture" && slot?.key == "path" -> """{"gen":"street","path":[[0,0,12],[1,0,0],[3,0,-20]],"width":1.6,"material":{"texture":"${h.ref}"}}"""
        h.type == "texture" && slot?.key == "ground" -> """{"gen":"terrain","style":"hills","textures":{"grass":"${h.ref}"}}"""
        h.type == "texture" -> """{"shape":"box","size":[1,1,1],"material":{"texture":"${h.ref}"}}"""
        slot == null -> """{"model":"${h.ref}","pos":[0,0,0]}"""
        else -> {
            val n = copiesFor(h, slot.count)
            // ground cover over the whole visible ground (it grows under the trees)
            val area = when (slot.key) { "trees" -> "[[-40,-60],[40,-4]]"; "grass", "plants" -> "[[-30,-45],[30,6]]"; else -> "[[-25,-35],[25,6]]" }
            if (n <= 3) """{"model":"${h.ref}","pos":[-5,0,-8],"rot":30} (repeat with other pos/rot for $n copies)"""
            else """{"model":"${h.ref}","scatter":{"area":$area,"count":$n}}"""
        }
    }

    // the lines of one part (plans from several calls are merged part by part)
    fun formatPick(p: Pick): String {
        val sb = StringBuilder()
        sb.append("- ").append(p.element).append(": ")
        if (p.best != null) sb.append(p.best.line()) else sb.append("(none)")
        p.note?.let { sb.append(" - ").append(it) }
        sb.append('\n')
        if (p.snippet.isNotEmpty()) sb.append("    use: ").append(p.snippet).append('\n')
        p.more.forEach { sb.append("    and: ").append(it).append('\n') }
        if (p.alts.isNotEmpty()) sb.append("    or: ").append(p.alts.joinToString(", ") { it.ref + (if (it.ref.startsWith("sketchfab:")) " (Sketchfab: ${it.name.take(40)}${it.dims?.let { d -> ", $d" } ?: ""})" else "") + if (it.local) " [on phone]" else "" }).append('\n')
        return sb.toString()
    }

    fun formatBlocks(blocks: Collection<String>, head: String? = null): String {
        val sb = StringBuilder(head ?: "Scene plan - one free CC0 asset per part (best first; [on phone] = no download):\n")
        blocks.forEach { sb.append(it) }
        sb.append("Put every part in ONE scene3d. HDRI -> world.hdri; ground texture -> terrain \"textures\"; models -> objects with \"model\" (never as a material texture). ")
        sb.append("Built-in trees/rocks in a realistic scene are swapped for a real model automatically when one fits (\"builtin\": true keeps them).")
        return sb.toString()
    }

    fun format(picks: List<Pick>): String = formatBlocks(picks.map { formatPick(it) })

    // a model for a built-in tree / rock / bush in a realistic scene: on the phone
    // first, else a light one (fast download, many copies). null = keep built-in.
    fun substitute(gen: String, species: String, count: Int): AssetHit? {
        val (slot, el) = when (gen) {
            "tree" -> when (species) {
                "bush" -> SLOTS.first { it.key == "plants" } to "bush shrub"
                "dead" -> SLOTS.first { it.key == "deadwood" } to "dead tree"
                "palm" -> SLOTS.first { it.key == "trees" } to "palm trees"
                "pine" -> SLOTS.first { it.key == "trees" } to "pine fir trees"
                "birch" -> SLOTS.first { it.key == "trees" } to "birch trees"
                else -> SLOTS.first { it.key == "trees" } to "$species trees"
            }
            "rock" -> SLOTS.first { it.key == "rocks" } to "rocks"
            "grass" -> SLOTS.first { it.key == "grass" } to "grass"
            else -> return null
        }
        // only Poly Haven, the user's packs, or what is already on the phone: a live search
        // result is checked by nobody before it stands in a picture 600 times
        val c = try { candidates(slot, el, "", 24, count).filter { it.local || it.ref.startsWith("polyhaven:") || it.ref.startsWith("pack:") } } catch (_: Exception) { return null }
        val own = words(el).filter { it !in setOf("trees", "tree", "rocks", "shrub") }
        // the species must match (no palm for a pine), unless it is generic
        val match = c.filter { h -> own.isEmpty() || gen == "rock" || own.any { has(text(h), it) } || (species == "oak" && listOf("oak", "maple", "beech", "deciduous").any { has(text(h), it) }) }
        // a standing dead tree is not a trunk, log or stump lying on the ground (those got
        // stretched to tree HEIGHT: a 5 m thick log across the picture)
            .filter { h -> species != "dead" || (h.ref.substringAfterLast(':').replace('_', ' ') + " " + h.name).lowercase().let { n -> has(n, "tree") && LYING.none { has(n, it) } } }
        // every copy must fit the triangle budget: a forest of 40 stays 40 trees.
        // light models first (quick download); a heavy scan only when it is already on
        // the phone - its far copies are drawn simplified, so any count fits
        // nothing light: a big Poly Haven tree scan beats cartoon trees next to photo ground
        // (one big first download, then it is on the phone; far copies are simplified)
        return match.firstOrNull { it.local && it.tris <= AssetStore.HEAVY_TRIS } ?: match.firstOrNull { it.tris in 1..AssetStore.HEAVY_TRIS }
            ?: match.firstOrNull { it.local }
            ?: (if (gen == "tree") match.filter { it.ref.startsWith("polyhaven:") && it.tris > 0 }.minByOrNull { it.tris } else null)
    }
}
