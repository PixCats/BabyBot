package baby.bot.draw.registry

import baby.bot.draw.registry.ParamSpec.Choice
import baby.bot.draw.registry.ParamSpec.Color
import baby.bot.draw.registry.ParamSpec.Flag
import baby.bot.draw.registry.ParamSpec.Num
import baby.bot.draw.registry.ParamSpec.Range
import baby.bot.draw.registry.ParamSpec.Text
import baby.bot.draw.registry.ParamSpec.Vec

// ============================================================
// Every built-in entry. The implementation for each name lives in
// particles/, three/ or render/; this file is the single place the
// names, params, ranges and docs are declared.
// ============================================================

object BuiltinEntries {

    private fun e(kind: String, name: String, summary: String, vararg params: ParamSpec, example: String? = null, aliases: List<String> = emptyList()) =
        Registry.register(RegistryEntry(name, kind, summary, params.toList(), example, aliases))

    private fun any(n: String, d: String = "") = ParamSpec.Any(n, d)
    private val V2 = floatArrayOf(0f, 0f)
    private val V3 = floatArrayOf(0f, 0f, 0f)
    // other tree names models use: "fir" used to fall back to oak (a round blob)
    private val TREE_SPECIES_ALIAS = mapOf(
        "fir" to "pine", "spruce" to "pine", "conifer" to "pine", "evergreen" to "pine", "cedar" to "pine", "larch" to "pine",
        "cypress" to "pine", "hemlock" to "pine", "christmas" to "pine", "redwood" to "pine", "sequoia" to "pine",
        "maple" to "oak", "beech" to "oak", "elm" to "oak", "ash" to "oak", "chestnut" to "oak", "linden" to "oak", "lime" to "oak",
        "deciduous" to "oak", "willow" to "oak", "poplar" to "birch", "aspen" to "birch", "shrub" to "bush", "hedge" to "bush",
        "coconut" to "palm", "bare" to "dead", "leafless" to "dead", "fall" to "autumn")

    fun registerAll() {
        particles()
        three()
        twoD()
    }

    private fun particles() {
        // the particles node itself
        e("node", "particles", "A particle system: an emitter, behaviours, an appearance and optional collisions. Use a preset and override.",
            any("preset", "snow, rain, sparks, fireworks, fireflies, dust, bubbles, confetti, petals, embers, smoke, stars, heavy-snow, blizzard, drizzle, storm"),
            any("emitter"), any("behaviours"), any("appearance"), any("collide"),
            Num("count", "total particles", 1f, 20000f, 800f),
            Range("life", "seconds", 0.05f, 9999f, 4f, 8f),
            Num("exposure", "seconds of motion smear (rain streaks)", 0f, 1f, 0f),
            Num("warmup", "seconds simulated before the picture is taken", 0f, 30f, 3f),
            Flag("depth", "near/far layers: size, blur, speed", false),
            Num("opacity", "", 0f, 1f, 1f),
            any("colorOverLife", "list of colours"),
            example = """{"type":"particles","preset":"snow","count":2500,"collide":{"with":["roof","ground"],"mode":"stick"}}""")

        val sp = Range("speed", "canvas heights/s (2D) or m/s (3D)", 0f, 50f, 0f, 0f)
        e("emitter", "area", "Spawn anywhere in a region; 'sky' respawns at the top (falling weather).", any("region", "sky|full|top|bottom or [x,y,w,h]"), Num("count", "", 1f, 20000f, 800f), sp, Vec("dir", "", 2, floatArrayOf(0f, 1f)), Num("spread", "degrees", 0f, 360f, 0f), aliases = listOf("box", "sky", "rect"))
        e("emitter", "line", "Spawn along a line.", Vec("from", "", 2, V2), Vec("to", "", 2, V2), Num("count", "", 1f, 20000f, 300f), sp, Vec("dir", "", 2, floatArrayOf(0f, -1f)), Num("spread", "degrees", 0f, 360f, 0f))
        e("emitter", "point", "Spawn at a point, shooting in a direction.", Vec("at", "", 2, V2), Num("count", "", 1f, 20000f, 200f), Range("speed", "", 0f, 50f, 0.1f, 0.3f), Vec("dir", "", 2, floatArrayOf(0f, -1f)), Num("spread", "degrees", 0f, 360f, 30f), Flag("continuous", "keep emitting", false), aliases = listOf("fountain", "jet"))
        e("emitter", "ring", "Spawn on a circle moving outward.", Vec("center", "", 2, V2), Num("radius", "", 0f, 10000f, 100f), Num("count", "", 1f, 20000f, 300f), sp)
        e("emitter", "surface", "Spawn over a node's area (2D) or a 3D box region.", Text("node", "node id", ""), Num("count", "", 1f, 20000f, 300f), sp)
        e("emitter", "burst", "Everything at once from a point, in all directions (sparks, fireworks).", Vec("center", "", 2, V2), Num("count", "", 1f, 20000f, 400f), Range("speed", "", 0f, 50f, 0.1f, 0.6f), aliases = listOf("explosion", "firework"))

        e("behaviour", "gravity", "Constant pull down.", Num("g", "acceleration", -50f, 50f, 1f), Num("terminal", "max speed (0 = none)", 0f, 100f, 0f), aliases = listOf("fall"))
        e("behaviour", "wind", "Steady wind with optional gusts.", Vec("dir", "", 2, floatArrayOf(1f, 0f)), Num("speed", "", -20f, 20f, 0.1f), Num("gust", "0..1 gust strength", 0f, 1f, 0f), Num("coupling", "how fast particles follow the wind", 0f, 20f, 1.5f), aliases = listOf("breeze"))
        e("behaviour", "turbulence", "Swirly curl-noise motion (no clumping).", Num("strength", "", 0f, 20f, 0.1f), Num("scale", "size of the swirls", 0.001f, 10f, 0.15f), Num("evolve", "change over time", 0f, 5f, 0.2f), aliases = listOf("noise", "swirl", "curl"))
        e("behaviour", "drag", "Air resistance.", Num("k", "", 0f, 50f, 0.5f), aliases = listOf("friction"))
        e("behaviour", "attract", "Pull towards a point.", Vec("point", "", 2, V2), Num("strength", "", -50f, 50f, 0.5f), Num("radius", "0 = everywhere", 0f, 10000f, 0f))
        e("behaviour", "repel", "Push away from a point.", Vec("point", "", 2, V2), Num("strength", "", -50f, 50f, 0.5f), Num("radius", "0 = everywhere", 0f, 10000f, 0f))
        e("behaviour", "orbit", "Circle around a centre.", Vec("center", "", 2, V2), Num("strength", "", -50f, 50f, 0.3f))
        e("behaviour", "vortex", "Spiral into a centre.", Vec("center", "", 2, V2), Num("strength", "", -50f, 50f, 0.3f), aliases = listOf("whirl", "tornado"))
        e("behaviour", "fade", "Fade in/out over the lifetime.", Num("in", "fraction of life", 0f, 1f, 0.1f), Num("out", "fraction of life", 0f, 1f, 0.3f))
        e("behaviour", "grow", "Get bigger over life.", Num("to", "size multiplier at death", 0f, 50f, 2f))
        e("behaviour", "shrink", "Get smaller over life.", Num("to", "size multiplier at death", 0f, 50f, 0.2f))
        e("behaviour", "colorOverLife", "Colour changes across the lifetime.", any("colors", "list of colours"), aliases = listOf("gradient"))
        e("behaviour", "spin", "Rotate the sprite.", Range("speed", "degrees/s", -2000f, 2000f, 30f, 120f), aliases = listOf("rotate"))
        e("behaviour", "jitter", "Small random kicks.", Num("amount", "", 0f, 1f, 0.01f), aliases = listOf("shake"))

        val apCommon = arrayOf(Range("size", "", 0.01f, 500f, 2f, 4f), Range("alpha", "", 0f, 1f, 0.6f, 1f), Color("color", "", "#ffffff"), any("colors", "pick per particle"),
            Num("glow", "", 0f, 2f, 0f), Num("softness", "edge softness", 0f, 1f, 0.4f), Num("stretch", "streak length multiplier", 0f, 10f, 1f))
        e("appearance", "dot", "Soft round dot (dust, bokeh, fireflies).", *apCommon, aliases = listOf("circle", "soft", "bokeh"))
        e("appearance", "streak", "Line along the velocity (rain).", *apCommon, aliases = listOf("line", "raindrop"))
        e("appearance", "flake", "Six-armed snowflake (soft when small).", *apCommon, aliases = listOf("snowflake", "snow"))
        e("appearance", "drop", "Tear-drop.", *apCommon, aliases = listOf("droplet"))
        e("appearance", "spark", "Bright core + glow trail.", *apCommon, aliases = listOf("ember", "glint"))
        e("appearance", "ring", "Hollow circle (bubbles).", *apCommon, aliases = listOf("bubble"))
        e("appearance", "shape", "Any 2D shape preset (star, heart, rect...).", *apCommon, Text("shape", "shape name", "star"))
        e("appearance", "path", "Custom SVG path as the sprite.", *apCommon, Text("d", "SVG path, drawn in a 0..1 box", ""))
        e("appearance", "node", "Another node of the scene used as the sprite.", *apCommon, Text("node", "node id", ""))
        e("appearance", "image", "An image as the sprite.", *apCommon, Text("src", "attachment:0 / generated:last / drawing:<id>", ""))

        val with = any("with", "node ids, 'ground' or 'all'")
        e("collision", "none", "No collisions.")
        e("collision", "stop", "Stop on contact.", with)
        e("collision", "stick", "Stop and pile up (snow on roofs and sills).", with, aliases = listOf("accumulate", "pile", "settle"))
        e("collision", "bounce", "Bounce off.", with, Num("bounce", "restitution", 0f, 1f, 0.4f))
        e("collision", "splash", "Burst into small droplets (rain).", with, Num("splash", "droplets", 0f, 8f, 3f))
        e("collision", "die", "Disappear on contact.", with, aliases = listOf("kill", "vanish"))
    }

    private fun three() {
        e("node", "scene3d", "A 3D scene rendered on the GPU (SDF ray marching, PBR) and composited as an image node. Units metres, Y up.",
            any("camera", "{pos,lookAt,fov,aperture,focus}"), any("world", "preset name or {sky,time,fog,snow,wet,ambient,ground}"),
            any("lights"), any("objects", "list of {gen:...} generators, {shape:...} primitives, or {model:'polyhaven:<id>'} free glTF models"), Flag("assets", "realistic scenes add a photo sky + photo terrain on their own; false = built-in look only", true), any("particles"), any("render"), any("preset"),
            example = """{"type":"scene3d","w":"100%","h":"100%","world":"night-village","camera":{"pos":[0,1.7,12],"lookAt":[0,2,0]},"objects":[{"gen":"terrain","style":"hills"},{"gen":"street","path":[[-8,0,4],[8,0,-2]]},{"gen":"house","repeat":{"along":"street","count":6}},{"gen":"tree","species":"pine","scatter":{"area":[[-20,-20],[20,-6]],"count":20}}],"particles":[{"preset":"snow"}]}""")
        e("node", "world3d", "Sky, sun/moon by time of day, fog, global snow/wet.",
            Choice("time", "", listOf("dawn", "morning", "noon", "afternoon", "golden", "sunset", "dusk", "night"), "afternoon"),
            any("sky", "{type:day|night|overcast|studio|none, clouds:0..1, stars:0..1, moon:{dir,size}}"),
            any("fog", "{density:0..1, color, height}"), Num("ambient", "", 0f, 4f, 1f), any("snow", "0..1 or true"), any("wet", "0..1"),
            any("windowsLit", "0..1 fraction of lit windows"), Num("exposure", "", 0.05f, 20f, 1f), any("ground", "false | {material}"), any("sun", "{elevation, azimuth, dir, color, power}"),
            any("hdri", "real sky + lighting from a free HDRI: \"polyhaven:<id>\" or {id, rotate:degrees, intensity, background:true|false, res:1k|2k|4k}; find ids with draw_catalog kind=asset type=hdri"))
        e("node", "render3d", "Quality and look.", Choice("quality", "preview ~1s, standard ~10s, high ~40s", listOf("preview", "standard", "high"), "standard"),
            Choice("style", "pathtraced = real bounce light, grainy unless small/slow", listOf("realistic", "toon", "illustration", "pathtraced"), "realistic"), Num("samples", "per pixel", 1f, 256f, 12f),
            Num("outline", "px (toon/illustration)", 0f, 6f, 0f), Num("exposure", "", 0.05f, 20f, 1f), any("background", "'transparent'"))
        e("style3d", "realistic", "PBR shading, soft shadows, reflections, fog.")
        e("style3d", "toon", "Cel shading in 3 bands with ink outlines.")
        e("style3d", "illustration", "Painted look: soft bands, cool shadows, paper grain, thin ink.")
        e("light", "point", "A lamp.", Vec("pos", "", 3, V3), Color("color", "", "#ffffff"), Num("power", "", 0f, 2000f, 5f), Num("radius", "", 0.005f, 5f, 0.1f))
        e("light", "sun", "Override the sun.", Vec("dir", "", 3, floatArrayOf(0.5f, 0.8f, 0.3f)), Color("color", "", "#ffffff"), Num("power", "", 0f, 50f, 4f))

        val mod = arrayOf(any("material"), Vec("pos", "centre", 3, V3), any("rot", "yaw degrees or {yaw,pitch,roll}"), Num("scale", "", 0.001f, 1000f, 1f),
            Num("round", "", 0f, 5f, 0f), any("displace", "{amp,freq}"), any("repeat", "{count:[x,y,z],spacing:[x,y,z]}"), any("mirror", "x|y|z"))
        e("primitive", "sphere", "", Num("r", "", 0.001f, 5000f, 0.5f), *mod, aliases = listOf("ball"))
        e("primitive", "box", "", Vec("size", "full size", 3, floatArrayOf(1f, 1f, 1f)), Num("corner", "rounding", 0f, 100f, 0f), *mod, aliases = listOf("cube", "cuboid"))
        e("primitive", "roundBox", "", Vec("size", "", 3, floatArrayOf(1f, 1f, 1f)), Num("corner", "", 0f, 100f, 0.1f), *mod, aliases = listOf("roundedbox", "round-box"))
        e("primitive", "cylinder", "", Num("r", "", 0.001f, 5000f, 0.5f), Num("h", "height", 0.001f, 5000f, 1f), *mod, aliases = listOf("cyl", "tube", "column"))
        e("primitive", "cone", "", Num("r1", "bottom radius", 0.001f, 5000f, 0.5f), Num("r2", "top radius", 0f, 5000f, 0f), Num("h", "", 0.001f, 5000f, 1f), *mod)
        e("primitive", "capsule", "", Num("r", "", 0.001f, 5000f, 0.2f), Num("h", "", 0.001f, 5000f, 1f), Vec("a", "end", 3, V3), Vec("b", "end", 3, V3), *mod, aliases = listOf("pill"))
        e("primitive", "torus", "", Num("R", "major", 0.001f, 5000f, 1f), Num("r", "minor", 0.001f, 5000f, 0.25f), *mod, aliases = listOf("donut", "ring3d"))
        e("primitive", "ellipsoid", "", Vec("size", "", 3, floatArrayOf(1f, 0.6f, 0.8f)), *mod, aliases = listOf("egg", "oval3d"))
        e("primitive", "octahedron", "", Num("r", "", 0.001f, 5000f, 0.5f), *mod, aliases = listOf("diamond3d", "gem"))
        e("primitive", "pyramid", "", Num("h", "", 0.001f, 5000f, 1f), Num("base", "", 0.001f, 5000f, 1f), *mod)
        e("primitive", "plane", "Infinite ground.", Num("level", "", -1000f, 1000f, 0f), any("material"), aliases = listOf("floor", "ground"))
        e("primitive", "wedge", "Right-angle triangle prism.", Vec("size", "", 3, floatArrayOf(1f, 1f, 1f)), *mod, aliases = listOf("ramp"))
        e("primitive", "extrude", "2D polygon extruded along Z.", any("points", "[[x,y],...]"), Num("depth", "", 0.001f, 5000f, 1f), *mod, aliases = listOf("prism", "extrusion"))
        e("primitive", "curve", "Smooth body through points, each with its own thickness.", any("points", "[[x,y,z,radius],...]"), Num("r", "", 0.001f, 5000f, 0.1f), *mod, aliases = listOf("spline", "snake", "tentacle", "tubepath"))
        e("primitive", "loft", "Skin over cross sections.", any("sections", "[[along,width,height,up,round],...]"), any("axis"), Num("round", "", 0f, 1f, 1f), *mod, aliases = listOf("hull", "sections", "skin"))
        e("primitive", "mesh", "Corners and faces with a thickness.", any("points", "[[x,y,z],...]"), any("faces", "[[0,1,2],...]"), Num("thick", "", 0.001f, 100f, 0.03f), *mod, aliases = listOf("sheet", "membrane", "polygons", "faces"))
        e("primitive", "formula", "Distance function written by the AI.", any("f", "length(x,y,z)-0.5"), *mod, aliases = listOf("sdf", "function", "math", "code"))
        e("primitive", "revolve", "2D profile [[radius,y],...] spun around Y (vases, bottles, columns).", any("profile"), *mod, aliases = listOf("lathe"))
        e("operator", "union", "Combine.", Num("k", "smooth blend", 0f, 5f, 0f), any("children"), aliases = listOf("add", "merge", "combine"))
        e("operator", "subtract", "First child minus the others.", Num("k", "smooth", 0f, 5f, 0f), any("children"), aliases = listOf("difference", "minus", "cut"))
        e("operator", "intersect", "Only where all overlap.", Num("k", "smooth", 0f, 5f, 0f), any("children"), aliases = listOf("intersection", "and"))

        val gcom = arrayOf(any("pos", "[x,y,z] or [x,z]; snaps to terrain"), any("rot", "yaw or {yaw,pitch,roll}"), any("face", "[x,z] to look at"), Num("scale", "", 0.01f, 100f, 1f),
            any("snow", "0..1 or true"), any("repeat", "{along:'street',count,side:both|left|right,jitter,seed}"), any("scatter", "{area:[[x0,z0],[x1,z1]],count,seed}"), any("seed"))
        e("generator", "house", "A house with walls, windows (lit at night), door, roof, chimney.",
            Choice("style", "", listOf("medieval-timber", "stone-cottage", "cabin", "townhouse", "modern", "farmhouse"), "medieval-timber"),
            Num("floors", "", 1f, 6f, 2f), Num("width", "m", 3f, 30f, 6.5f), Num("depth", "m", 3f, 30f, 5.5f),
            Choice("roof", "", listOf("gable", "hip", "flat", "thatch", "slate", "tiles", "shingles"), "gable"), Num("pitch", "degrees", 15f, 65f, 45f),
            Num("windows", "per floor per side", 1f, 10f, 3f), any("lit", "0..1 lit windows"), Flag("chimney", "", true), Flag("porchLight", "", true),
            Color("color", "wall colour", "#e9dfc8"), Color("roofColor", "", "#a04c2c"), any("wallMaterial"), *gcom, aliases = listOf("cottage", "home", "hut"))
        e("generator", "church", "Stone church: nave, arched windows, tower, spire, clock.", Choice("style", "", listOf("stone", "wood"), "stone"),
            Num("width", "", 4f, 30f, 8f), Num("depth", "", 6f, 60f, 16f), Num("height", "", 3f, 30f, 7f), Num("towerHeight", "", 3f, 80f, 17f), Num("spire", "spire height (0 = none)", 0f, 40f, 8f),
            Flag("clock", "", true), any("lit"), *gcom, aliases = listOf("chapel", "cathedral"))
        e("generator", "tower", "Castle/watch tower.", Choice("shape", "", listOf("round", "square"), "round"), Choice("roof", "", listOf("cone", "battlements"), "cone"),
            Num("height", "", 2f, 120f, 12f), Num("radius", "", 0.5f, 30f, 2.5f), Text("material", "", "stone"), *gcom, aliases = listOf("keep", "turret"))
        e("generator", "wall", "Straight wall along X.", Num("length", "", 0.5f, 300f, 10f), Num("height", "", 0.2f, 40f, 2f), Num("thickness", "", 0.05f, 10f, 0.6f), Flag("battlements", "", false), Text("material", "", "stone"), *gcom)
        e("generator", "fence", "Fence along X.", Choice("style", "", listOf("post", "picket"), "post"), Num("length", "", 0.5f, 300f, 8f), Num("height", "", 0.2f, 5f, 1.1f), Text("material", "", "wood"), *gcom)
        e("generator", "bridge", "Arched bridge along X.", Num("length", "", 2f, 200f, 12f), Num("width", "", 1f, 30f, 3f), Num("height", "", 0.5f, 50f, 3f), Text("material", "", "stone"), *gcom)
        e("generator", "street", "A street following a path; houses can repeat along it.", any("path", "[[x,y,z],...] or [[x,z],...]"), Num("width", "", 0.5f, 40f, 4f),
            Choice("surface", "", listOf("cobbles", "dirt", "asphalt", "snow", "gravel"), "cobbles"), any("snow"), any("wet"), aliases = listOf("road", "path", "lane"))
        e("generator", "tree", "Trees with seeded variation.", Choice("species", "", listOf("oak", "pine", "birch", "palm", "dead", "bush", "autumn"), "oak", TREE_SPECIES_ALIAS),
            Num("height", "m", 0.3f, 60f, 7f), *gcom, aliases = listOf("trees", "forest", "fir", "spruce"))
        e("generator", "rock", "Boulders.", Num("size", "", 0.05f, 50f, 1.2f), Num("roughness", "", 0f, 1f, 0.5f), *gcom, aliases = listOf("boulder", "stone3d", "cliff"))
        e("generator", "terrain", "Ground with hills/mountains/valley/dunes; flattens under villages. Mountains are terrain, never models. valley = flat floor along z (x near 0) for a river or lake, mountains on both sides and behind.",
            Choice("style", "", listOf("hills", "mountains", "valley", "flat", "dunes"), "hills"),
            Num("height", "", 0f, 300f, 10f), Num("scale", "feature size m", 1f, 1000f, 40f), Num("size", "half extent", 10f, 2000f, 140f), Flag("flatten", "plateau under the objects", true), any("seed"), any("snow"),
            any("real", "real-world elevation: \"Ben Nevis\" or {place:'Matterhorn' or lat,lon, size:metres across (default 6000), exaggerate:1, absolute:false}"),
            any("textures", "\"auto\" or {grass,rock,snow,sand: polyhaven texture ids} - photo textures by slope and height"),
            aliases = listOf("landscape", "hills", "mountains"))
        e("generator", "model", "A free CC0 3D model (glTF) from Poly Haven or a pack: furniture, props, plants, rocks, vehicles, buildings. Find ids with draw_catalog kind=asset type=model.",
            any("model", "\"polyhaven:<id>\" or \"pack:<pack>/<id>\" (also accepted as \"asset\")"), Num("height", "fit the model to this height in m (0 = real size)", 0f, 500f, 0f),
            Color("tint", "colour multiplied over the model", "#ffffff"), Flag("snap", "stand on the ground/terrain", true), *gcom, aliases = listOf("asset", "prop", "mesh", "gltf"))
        e("generator", "water", "Lake, river or sea with reflections. A river follows its path, a lake gets a natural shore (or your outline); on terrain it digs its own bed and valley.",
            Choice("type", "", listOf("lake", "river", "pond", "pool", "sea", "puddle"), "lake"), Num("level", "water height (default: just below its banks - on terrain it digs its own bed)", -100f, 300f, 0.02f),
            any("size", "lake: half size in m (natural shore within it); [width, length] long and thin = a gently bending river"),
            any("path", "river: centre line [[x,z],...] (or [[x,y,z],...]) - 3-8 points are enough, curves are smoothed; start/end past the land's edge so it flows off"),
            Num("width", "river width in m", 0.5f, 400f, 8f), any("outline", "lake: shore points [[x,z],...] - a few are enough, smoothed into a natural shore"),
            any("material"), any("pos"), aliases = listOf("lake", "sea", "ocean", "river", "pond"))
        e("generator", "lamp", "Lights that actually light the scene.", Choice("style", "", listOf("lantern-post", "street-light", "torch", "neon-sign"), "lantern-post"),
            Num("height", "", 0.8f, 20f, 2.2f), Color("color", "", "#ffb565"), Num("power", "", 0f, 500f, 5f), Flag("on", "", true), Num("width", "neon-sign", 0.2f, 20f, 2f), Num("elevation", "neon-sign", 0f, 50f, 3f), *gcom, aliases = listOf("lantern", "streetlight", "light-post"))
        e("generator", "car", "Car body from side/plan/front profiles (extrude ∩ extrude), wheels, glass, lights.",
            Choice("body", "", listOf("saloon", "hatch", "suv", "coupe", "gt", "van", "pickup"), "saloon"),
            Num("length", "", 2f, 8f, 4.6f), Num("width", "", 1f, 3f, 1.85f), Num("height", "", 0.9f, 3f, 1.45f), Num("wheel", "radius", 0.2f, 0.7f, 0.33f), Num("wheelbase", "", 1.5f, 5f, 2.8f),
            Color("color", "paint", "#b0141e"), any("paint", "material object"), Flag("lights", "", false), any("profile", "[[x 0..1 front->rear, y 0..1],...] from reference.measure"), *gcom, aliases = listOf("vehicle", "auto"))
        e("generator", "figure", "Stylised person, posable (simple v1).", Num("height", "", 0.3f, 4f, 1.75f), Num("build", "", 0.6f, 1.6f, 1f),
            Choice("pose", "", listOf("stand", "walk", "run", "wave", "arms-up", "sit", "hands-on-hips"), "stand"), Choice("hair", "", listOf("short", "long", "bun", "ponytail", "bald"), "short"),
            Color("hairColor", "", "#3a2618"), Color("skin", "", "#e0ac85"), Color("top", "", "#2f4f7f"), Color("bottom", "", "#2e3a52"), Choice("sleeves", "", listOf("long", "short"), "long"),
            Flag("coat", "", false), Flag("hat", "", false), Flag("skirt", "", false), *gcom, aliases = listOf("person", "human", "character", "people"))
        e("generator", "building", "City block with lit windows, rooftop clutter and neon signs.", Num("width", "", 3f, 120f, 14f), Num("depth", "", 3f, 120f, 12f), Num("height", "", 4f, 600f, 40f),
            Color("color", "", "#5e6670"), any("lit"), Num("neon", "signs", 0f, 6f, 2f), *gcom, aliases = listOf("skyscraper", "tower-block", "office"))

        for (n in baby.bot.draw.three.Materials3D.names()) {
            val m = baby.bot.draw.three.Materials3D.find(n)!!
            val extra = listOfNotNull(if (m.metal > 0.5f) "metal" else null, if (m.emissiveStrength > 0f) "emissive" else null, if (m.transmission > 0f) "transparent" else null,
                if (m.clearcoat > 0f) "clearcoat" else null, if (m.pattern != baby.bot.draw.three.Pattern.NONE) "procedural ${m.pattern.name.lowercase()}" else null).joinToString(", ")
            e("material3d", n, "PBR material${if (extra.isNotEmpty()) " ($extra)" else ""}.", Color("color", "", baby.bot.draw.core.Colors.toHex(m.color)),
                Num("rough", "", 0f, 1f, m.rough), Num("metal", "", 0f, 1f, m.metal), Num("scale", "pattern size", 0.05f, 20f, m.scale), any("emissive"), Num("clearcoat", "", 0f, 1f, m.clearcoat),
                Num("transmission", "", 0f, 1f, m.transmission), Num("subsurface", "", 0f, 1f, m.sss), Num("sheen", "", 0f, 1f, m.sheen),
                aliases = baby.bot.draw.three.Materials3D.ALIASES.filterValues { it == n }.keys.toList())
        }
        e("material3d", "polyhaven-texture", "Any free Poly Haven PBR texture as a 3D material (photo albedo, normal, roughness): {\"texture\":\"polyhaven:<id>\",\"tile\":metres per repeat,\"color\":tint} or just \"polyhaven:<id>\". Find ids with draw_catalog kind=asset type=texture.",
            any("texture", "polyhaven:<id>"), Num("tile", "metres per repeat (default: the texture's real size)", 0.02f, 100f, 2f), Color("color", "tint", "#ffffff"), Num("rough", "override", 0f, 1f, 0.5f), Num("metal", "override", 0f, 1f, 0f))
        for (k in listOf("particles", "world3d")) for (n in Presets.names(k)) e("preset", "$k:$n", "${if (k == "particles") "particle" else "3D world"} preset '$n'", example = "\"preset\":\"$n\"", aliases = listOf(n))
    }

    private fun twoD() {
        for (m in baby.bot.draw.core.SceneBuilder.MATERIALS) e("material2d", m, "2D procedural paint: {\"material\":\"$m\",\"colors\":[...],\"scale\":2}", Num("scale", "", 0.01f, 100f, 1f), any("colors"), Num("detail", "", 0f, 8f, 4f), Num("angle", "", -360f, 360f, 0f), Num("amount", "", 0f, 1f, 0.5f))
        for (fx in baby.bot.draw.core.SceneBuilder.NODE_EFFECTS) e("effect", fx, "Node effect.")
        for (fx in baby.bot.draw.core.SceneBuilder.POST_EFFECTS) e("post", fx, "Whole-image post effect.")
        for (a in listOf("top-left", "top-center", "top-right", "left-center", "center", "right-center", "bottom-left", "bottom-center", "bottom-right"))
            e("anchor", a, "Place inside the parent (with margin).")
        e("anchor", "above-face", "Above the head of the first face in a photo (\"anchor\":{\"image\":\"photo\",\"face\":0} to pick).", aliases = listOf("above-head", "over-head"))
        e("anchor", "below-face", "Under the chin.", aliases = listOf("under-face", "below-head"))
        e("anchor", "on-forehead", "On the forehead.", aliases = listOf("forehead"))
        e("anchor", "face-center", "Centred on the face.", aliases = listOf("on-face"))
        e("anchor", "left-of-face", "Beside the face, image left.")
        e("anchor", "right-of-face", "Beside the face, image right.")
    }
}
