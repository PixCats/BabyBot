package baby.bot.draw.three

import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.math.Vec3
import baby.bot.draw.registry.Registry
import kotlin.math.pow

// ============================================================
// PBR materials. Each named material is base data (sRGB colours,
// roughness, metallic, procedural pattern, extras). The model picks a
// name and may override colour/roughness/etc. The MaterialTable gives
// every distinct (material + overrides + snow/wet) its own id, which
// the compiler turns into a branch of getMat().
// ============================================================

enum class Pattern(val fn: String?) {
    NONE(null), BRICK("patBrick"), STONE("patStone"), COBBLES("patCobbles"), SHINGLES("patShingles"),
    THATCH("patThatch"), PLASTER("patPlaster"), PLANKS("patPlanks"), BARK("patBark"), GRASS("patGrass"),
    GROUND("patGround"), ASPHALT("patAsphalt"), SNOW("patSnow"), METAL("patMetal"), RUST("patRust"),
    FLAKES("patFlakes"), FABRIC("patFabric"), LEAVES("patLeaves"), CONCRETE("patConcrete"), MARBLE("patMarble"),
    TILES("patTiles"), SAND("patSand"), ROCK("patRock"), CHECKER("patChecker"), SKIN("patSkin"), HAIR("patHair"),
    FACADE("patFacade"), WATER(null), WINLIT("patWinLit"), TERRAIN(null)
}

data class MatDef(
    val name: String,
    val color: Int,
    val color2: Int,
    val rough: Float,
    val metal: Float,
    val pattern: Pattern = Pattern.NONE,
    val scale: Float = 1f,
    val emissive: Int = 0,
    val emissiveStrength: Float = 0f,
    val clearcoat: Float = 0f,
    val transmission: Float = 0f,
    val sss: Float = 0f,
    val sheen: Float = 0f,
    val snow: Float = 0f,
    val wet: Float = 0f,
    val lit: Float = 0f,         // facade windows lit fraction
    // PBR texture from the asset store ("polyhaven:<id>"). texRef is what the
    // model asked for; texLayers are the GPU texture-array layers it resolved to
    // (one for normal materials; grass, rock, snow, sand for terrain; -1 = none).
    val texRef: String? = null,
    val texLayers: List<Int> = emptyList(),
    val texTile: List<Float> = emptyList(),   // metres per texture repeat, per layer
    val texTint: Int = 0                       // colour multiplied over the texture (0 = none)
) {
    fun key(): String = listOf(name, color, color2, rough, metal, pattern, scale, emissive, emissiveStrength, clearcoat, transmission, sss, sheen, snow, wet, lit, texRef, texLayers, texTile, texTint).joinToString("|")
    val textured: Boolean get() = texLayers.any { it >= 0 }
    // what a textured material falls back to when its texture can't be used
    fun untextured(): MatDef = copy(name = if (name == "textured") "paint" else name, texRef = null, texLayers = emptyList(),
        color = if (name == "textured") (if (texTint != 0) texTint else Colors.parse("#9a948a") ?: color) else color,
        color2 = if (name == "textured") Colors.parse("#6f6a62") ?: color2 else color2,
        pattern = if (name == "textured") Pattern.CONCRETE else pattern,
        rough = if (rough < 0f) 0.8f else rough, metal = if (metal < 0f) 0f else metal)
}

object Materials3D {

    private fun c(s: String) = Colors.parse(s) ?: Colors.WHITE

    val LIBRARY: Map<String, MatDef> = listOf(
        MatDef("stone", c("#8d8578"), c("#4a463f"), 0.85f, 0f, Pattern.STONE),
        MatDef("brick", c("#9a4a32"), c("#bdb3a2"), 0.85f, 0f, Pattern.BRICK),
        MatDef("cobbles", c("#6f6a63"), c("#2d2a27"), 0.8f, 0f, Pattern.COBBLES),
        MatDef("slate", c("#4b5058"), c("#2b2e33"), 0.6f, 0f, Pattern.SHINGLES),
        MatDef("roof-tiles", c("#a04c2c"), c("#6b2e19"), 0.7f, 0f, Pattern.SHINGLES),
        MatDef("shingles", c("#6a5444"), c("#3a2c22"), 0.85f, 0f, Pattern.SHINGLES),
        MatDef("thatch", c("#a8884f"), c("#5e4a2a"), 1f, 0f, Pattern.THATCH, 0.8f),
        MatDef("plaster", c("#e7dcc6"), c("#b8a98d"), 0.9f, 0f, Pattern.PLASTER),
        MatDef("timber", c("#3b2618"), c("#22150d"), 0.8f, 0f, Pattern.PLANKS, 1.5f),
        MatDef("wood", c("#8a5a35"), c("#4f3019"), 0.65f, 0f, Pattern.PLANKS),
        MatDef("planks", c("#94653d"), c("#3d2715"), 0.7f, 0f, Pattern.PLANKS),
        MatDef("wood-crate", c("#a77745"), c("#5b3c1f"), 0.75f, 0f, Pattern.PLANKS, 0.6f),
        MatDef("bark", c("#4a3a2c"), c("#211912"), 1f, 0f, Pattern.BARK),
        MatDef("birch-bark", c("#e8e4da"), c("#2a2a2a"), 0.8f, 0f, Pattern.BARK),
        MatDef("leaves", c("#3f6b2a"), c("#1f3d14"), 0.8f, 0f, Pattern.LEAVES, 1f, sss = 0.35f),
        MatDef("autumn-leaves", c("#c8641e"), c("#7a2a0e"), 0.8f, 0f, Pattern.LEAVES, 1f, sss = 0.35f),
        MatDef("pine-needles", c("#24452a"), c("#0f2414"), 0.85f, 0f, Pattern.LEAVES, 0.6f, sss = 0.25f),
        MatDef("palm-leaves", c("#4f8a2e"), c("#2b5418"), 0.7f, 0f, Pattern.LEAVES, 1.2f, sss = 0.3f),
        MatDef("grass", c("#4e7a2e"), c("#2d4a19"), 0.95f, 0f, Pattern.GRASS),
        MatDef("dirt", c("#6b5038"), c("#3e2c1c"), 0.97f, 0f, Pattern.GROUND),
        MatDef("ground", c("#5f5a3e"), c("#3a3524"), 0.97f, 0f, Pattern.GROUND),
        MatDef("sand", c("#d8c29a"), c("#b49c70"), 0.95f, 0f, Pattern.SAND),
        MatDef("rock", c("#7a746c"), c("#3f3b36"), 0.9f, 0f, Pattern.ROCK),
        MatDef("snow", c("#f4f7fb"), c("#d7e1ee"), 0.6f, 0f, Pattern.SNOW, 1f, sss = 0.5f),
        MatDef("ice", c("#cfe6f2"), c("#9fc7dc"), 0.08f, 0f, Pattern.NONE, transmission = 0.35f),
        MatDef("asphalt", c("#3a3a3c"), c("#1c1c1d"), 0.85f, 0f, Pattern.ASPHALT),
        MatDef("wet-asphalt", c("#2a2a2c"), c("#141415"), 0.15f, 0f, Pattern.ASPHALT, wet = 1f),
        MatDef("concrete", c("#a6a39d"), c("#77746e"), 0.9f, 0f, Pattern.CONCRETE),
        MatDef("marble", c("#efece6"), c("#8d8a86"), 0.25f, 0f, Pattern.MARBLE),
        MatDef("tiles", c("#e6e2da"), c("#8f8a80"), 0.3f, 0f, Pattern.TILES),
        MatDef("metal", c("#b8bcc2"), c("#b8bcc2"), 0.35f, 1f, Pattern.METAL),
        MatDef("brushed-metal", c("#c7cad0"), c("#c7cad0"), 0.3f, 1f, Pattern.METAL),
        MatDef("steel", c("#9ea3aa"), c("#9ea3aa"), 0.25f, 1f, Pattern.METAL),
        MatDef("chrome", c("#f2f4f7"), c("#f2f4f7"), 0.04f, 1f),
        MatDef("gold", c("#ffc35c"), c("#ffc35c"), 0.2f, 1f),
        MatDef("copper", c("#e08a5a"), c("#e08a5a"), 0.3f, 1f),
        MatDef("iron", c("#3b3d40"), c("#3b3d40"), 0.6f, 0.9f, Pattern.METAL),
        MatDef("rusty-metal", c("#7d7f82"), c("#8a3f17"), 0.5f, 0.8f, Pattern.RUST),
        MatDef("car-paint", c("#b0141e"), c("#b0141e"), 0.35f, 0.15f, Pattern.FLAKES, clearcoat = 1f),
        MatDef("plastic", c("#e0e0e0"), c("#e0e0e0"), 0.4f, 0f),
        MatDef("rubber", c("#1a1a1b"), c("#1a1a1b"), 0.85f, 0f),
        MatDef("tire", c("#161617"), c("#161617"), 0.9f, 0f),
        MatDef("glass", c("#9fb4c0"), c("#9fb4c0"), 0.02f, 0f, transmission = 0.85f),
        MatDef("window", c("#1d2a33"), c("#1d2a33"), 0.05f, 0f),
        MatDef("window-auto", c("#1b252d"), c("#1b252d"), 0.06f, 0f, Pattern.WINLIT, lit = 0.6f),
        MatDef("terrain", c("#4e7a2e"), c("#7a746c"), 0.95f, 0f, Pattern.TERRAIN),
        MatDef("window-lit", c("#ffcf8a"), c("#ffcf8a"), 0.2f, 0f, emissive = c("#ffb760"), emissiveStrength = 3f),
        MatDef("lantern-glass", c("#ffd9a0"), c("#ffd9a0"), 0.1f, 0f, emissive = c("#ffb057"), emissiveStrength = 6f),
        MatDef("headlight", c("#ffffff"), c("#ffffff"), 0.1f, 0f, emissive = c("#f5f8ff"), emissiveStrength = 8f),
        MatDef("taillight", c("#ff2a1a"), c("#ff2a1a"), 0.2f, 0f, emissive = c("#ff1a0a"), emissiveStrength = 3f),
        MatDef("neon", c("#ff3ea5"), c("#ff3ea5"), 0.3f, 0f, emissive = c("#ff3ea5"), emissiveStrength = 6f),
        MatDef("light", c("#ffffff"), c("#ffffff"), 1f, 0f, emissive = c("#ffffff"), emissiveStrength = 5f),
        MatDef("fabric", c("#4a5a7a"), c("#4a5a7a"), 0.9f, 0f, Pattern.FABRIC, sheen = 0.5f),
        MatDef("cloth", c("#7a3b3b"), c("#7a3b3b"), 0.9f, 0f, Pattern.FABRIC, sheen = 0.5f),
        MatDef("denim", c("#2e4a73"), c("#2e4a73"), 0.9f, 0f, Pattern.FABRIC, sheen = 0.3f),
        MatDef("leather", c("#4a2c1a"), c("#4a2c1a"), 0.5f, 0f),
        MatDef("skin", c("#e0ac85"), c("#c98b66"), 0.5f, 0f, Pattern.SKIN, sss = 0.6f),
        MatDef("hair", c("#3a2618"), c("#1c120b"), 0.45f, 0f, Pattern.HAIR),
        MatDef("ceramic", c("#f2efe9"), c("#f2efe9"), 0.15f, 0f, clearcoat = 0.5f),
        MatDef("water", c("#16323d"), c("#0b1a20"), 0.03f, 0f, Pattern.WATER),
        MatDef("studio-floor", c("#d9dbde"), c("#d9dbde"), 0.6f, 0f),
        MatDef("checker", c("#e8e8e8"), c("#3a3a3a"), 0.5f, 0f, Pattern.CHECKER),
        MatDef("facade", c("#5e6670"), c("#3b4148"), 0.7f, 0f, Pattern.FACADE, lit = 0.5f),
        MatDef("paint", c("#d8d8d8"), c("#d8d8d8"), 0.6f, 0f),
        MatDef("clay", c("#c97b55"), c("#c97b55"), 0.8f, 0f),
        MatDef("toon", c("#ffffff"), c("#ffffff"), 0.6f, 0f)
    ).associateBy { it.name }

    val ALIASES = mapOf(
        "stones" to "stone", "bricks" to "brick", "cobblestone" to "cobbles", "cobblestones" to "cobbles",
        "tile" to "tiles", "roof" to "roof-tiles", "terracotta" to "roof-tiles", "straw" to "thatch",
        "beam" to "timber", "beams" to "timber", "timber-beam" to "timber", "oak" to "wood", "pine" to "wood",
        "foliage" to "leaves", "needles" to "pine-needles", "soil" to "dirt", "mud" to "dirt", "earth" to "dirt",
        "road" to "asphalt", "tarmac" to "asphalt", "cement" to "concrete", "aluminium" to "brushed-metal", "aluminum" to "brushed-metal",
        "silver" to "chrome", "mirror" to "chrome", "brass" to "gold", "rust" to "rusty-metal",
        "carpaint" to "car-paint", "paintwork" to "car-paint", "lamp" to "lantern-glass", "emissive" to "light", "glow" to "light",
        "cotton" to "fabric", "wool" to "cloth", "jeans" to "denim", "porcelain" to "ceramic", "lake" to "water", "sea" to "water",
        "ocean" to "water", "glass-window" to "window", "lit-window" to "window-lit", "building" to "facade"
    )

    fun names(): List<String> = LIBRARY.keys.toList()

    fun find(name: String?): MatDef? {
        if (name == null) return null
        val n = Registry.norm(name)
        return LIBRARY[n] ?: LIBRARY[ALIASES[n] ?: ""]
    }

    // "stone" | {"material":"brick","color":"#a33","rough":0.6} | "#ff0000" (painted)
    fun parse(v: JV?, path: String, diag: Diagnostics, fallback: String = "paint"): MatDef {
        when (v) {
            null, JV.Null -> return find(fallback)!!
            is JV.Str -> {
                find(v.v)?.let { return it }
                texRefOf(v.v)?.let { r -> return find(fallback)!!.copy(name = "textured", pattern = Pattern.NONE, texRef = r, color = Colors.WHITE, color2 = Colors.WHITE,
                    rough = -1f, metal = -1f, clearcoat = 0f, transmission = 0f, sss = 0f, sheen = 0f, emissive = 0, emissiveStrength = 0f) }
                Colors.parse(v.v)?.let { col -> return find("paint")!!.copy(color = col, color2 = col) }
                val sug = (LIBRARY.keys + ALIASES.keys).minByOrNull { Registry.levenshtein(it, Registry.norm(v.v)) }
                diag.warn(path, "unknown_material", "Unknown 3D material '${v.v}' - used '$fallback'." + if (sug != null && Registry.levenshtein(sug, Registry.norm(v.v)) <= 3) " Did you mean '$sug'?" else "",
                    "e.g. ${LIBRARY.keys.take(14).joinToString()}")
                return find(fallback)!!
            }
            is JV.Obj -> {
                val tex = (v["texture"] ?: v["tex"] ?: v["asset"]).str()?.let { texRefOf(it) ?: it.takeIf { s -> s.isNotBlank() && !s.contains(' ') }?.let { s -> "polyhaven:$s" } }
                    ?: (v["material"] ?: v["name"]).str()?.let { texRefOf(it) }
                if (tex != null) {
                    val base0 = find((v["material"] ?: v["name"] ?: v["type"]).str()) ?: find(fallback)!!
                    val tint = (v["color"] ?: v["tint"] ?: v["colour"]).str()?.let { Colors.parse(it) } ?: 0
                    val tile = (v["tile"] ?: v["tileSize"] ?: v["scale"]).num()?.toFloat()?.coerceIn(0.02f, 100f)
                    return base0.copy(name = "textured", pattern = Pattern.NONE, texRef = tex, color = Colors.WHITE, color2 = Colors.WHITE, texTint = tint,
                        texTile = if (tile != null) listOf(tile) else emptyList(),
                        rough = (v["rough"] ?: v["roughness"]).num()?.toFloat()?.coerceIn(0f, 1f) ?: -1f,
                        metal = (v["metal"] ?: v["metallic"]).num()?.toFloat()?.coerceIn(0f, 1f) ?: -1f,
                        clearcoat = v["clearcoat"].num()?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
                        transmission = 0f, sss = v["subsurface"].num()?.toFloat()?.coerceIn(0f, 1f) ?: 0f, sheen = 0f, emissive = 0, emissiveStrength = 0f)
                }
                val base = find((v["material"] ?: v["name"] ?: v["type"]).str()) ?: find(fallback)!!
                val col = (v["color"] ?: v["albedo"] ?: v["colour"]).str()?.let { Colors.parse(it) }
                val col2 = (v["color2"]).str()?.let { Colors.parse(it) }
                val emi = v["emissive"]
                var emiCol = base.emissive; var emiS = base.emissiveStrength
                when (emi) {
                    is JV.Str -> Colors.parse(emi.v)?.let { emiCol = it; if (emiS == 0f) emiS = 3f }
                    is JV.Num -> { emiS = emi.v.toFloat(); if (emiCol == 0) emiCol = col ?: base.color }
                    is JV.Bool -> if (emi.v) { emiCol = col ?: base.color; emiS = maxOf(emiS, 3f) }
                    else -> {}
                }
                v["glow"].num()?.let { emiS = it.toFloat(); if (emiCol == 0) emiCol = col ?: base.color }
                return base.copy(
                    color = col ?: base.color,
                    color2 = col2 ?: if (col != null && base.pattern == Pattern.NONE) col else base.color2,
                    rough = (v["rough"] ?: v["roughness"]).num()?.toFloat()?.coerceIn(0f, 1f) ?: base.rough,
                    metal = (v["metal"] ?: v["metallic"]).num()?.toFloat()?.coerceIn(0f, 1f) ?: base.metal,
                    scale = v["scale"].num()?.toFloat()?.coerceIn(0.05f, 20f) ?: base.scale,
                    emissive = emiCol, emissiveStrength = emiS.coerceIn(0f, 50f),
                    clearcoat = v["clearcoat"].num()?.toFloat()?.coerceIn(0f, 1f) ?: base.clearcoat,
                    transmission = v["transmission"].num()?.toFloat()?.coerceIn(0f, 1f) ?: base.transmission,
                    sss = v["subsurface"].num()?.toFloat()?.coerceIn(0f, 1f) ?: base.sss,
                    sheen = v["sheen"].num()?.toFloat()?.coerceIn(0f, 1f) ?: base.sheen,
                    lit = v["lit"].num()?.toFloat()?.coerceIn(0f, 1f) ?: base.lit
                )
            }
            else -> return find(fallback)!!
        }
    }

    // "polyhaven:rock_face" / "ph:rock_face" / "pack:x/y" / "ambientcg:Grass004" -> normalised ref, else null
    fun texRefOf(s: String): String? {
        val t = s.trim()
        val other = baby.bot.draw.assets.AssetSources.sourceOf(t.substringBefore(':', "")) != null
        if (!(other || t.startsWith("polyhaven:", true) || t.startsWith("ph:", true) || t.startsWith("pack:", true) || t.startsWith("poly:", true))) return null
        return baby.bot.draw.assets.AssetStore.parseRef(t)?.toString()
    }

    fun linear(c: Int): Vec3 {
        fun ch(v: Int): Float { val x = v / 255f; return if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f) }
        return Vec3(ch(Colors.red(c)), ch(Colors.green(c)), ch(Colors.blue(c)))
    }
}

class MaterialTable {
    val list = ArrayList<MatDef>()
    private val index = HashMap<String, Int>()
    // turns a texRef into GPU texture layers (set by the scene parser when assets are on)
    var resolver: ((MatDef) -> MatDef)? = null

    fun id(m0: MatDef): Int {
        val m = if (m0.texRef != null && m0.texLayers.isEmpty()) (resolver?.invoke(m0) ?: m0.untextured()) else m0
        val k = m.key()
        index[k]?.let { return it }
        if (list.size >= MAX) return 0
        list.add(m); index[k] = list.size - 1
        return list.size - 1
    }

    fun id(name: String): Int = id(Materials3D.find(name) ?: Materials3D.find("paint")!!)

    companion object { const val MAX = 96 }
}
