package baby.bot.draw.particles

import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.arr
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.math.Noise3
import baby.bot.draw.math.Rng
import baby.bot.draw.registry.Params
import baby.bot.draw.registry.Presets
import baby.bot.draw.registry.Registry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Generic particle system (shared by 2D and 3D).
//
// A particle is pure data (structure-of-arrays below). Emitters create
// them, behaviours change velocity, appearances say how they're drawn,
// collisions decide what happens on contact. Everything is a registry
// entry (registry/BuiltinEntries), presets are JSON recipes.
//
// For a STILL image: warm-up N steps with a seeded RNG so the field
// looks natural (drifts, gusts, clusters), then draw the last frame
// with each particle smeared along velocity * exposure.
//
// Spaces:
//   2D: canvas units, y DOWN, z = depth 0 (far) .. 1 (near).
//       Speeds/forces are in canvas-heights per second.
//   3D: metres, y UP, z is a world axis.
// ============================================================

class Particles(val cap: Int) {
    val x = FloatArray(cap); val y = FloatArray(cap); val z = FloatArray(cap)
    val vx = FloatArray(cap); val vy = FloatArray(cap); val vz = FloatArray(cap)
    val size = FloatArray(cap); val alpha = FloatArray(cap)
    val rot = FloatArray(cap); val spin = FloatArray(cap)
    val age = FloatArray(cap); val life = FloatArray(cap)
    val depth = FloatArray(cap)          // 0 far .. 1 near (parallax factor)
    val color = IntArray(cap)
    val group = IntArray(cap)            // which system spec (appearance/behaviours)
    val state = ByteArray(cap)           // 0 alive, 1 stopped/stuck, 2 dead
    val seed = IntArray(cap)
    var count = 0

    fun add(): Int {
        if (count >= cap) return -1
        val i = count++
        state[i] = 0; age[i] = 0f; rot[i] = 0f; spin[i] = 0f; vx[i] = 0f; vy[i] = 0f; vz[i] = 0f; z[i] = 0f; depth[i] = 0.5f
        return i
    }
}

// ---- parsed specs ---------------------------------------------------

class EmitterSpec(
    val type: String,
    val count: Int,
    val region: FloatArray,       // 2D: x,y,w,h ; 3D: x0,y0,z0,x1,y1,z1
    val regionName: String,
    val from: FloatArray, val to: FloatArray,
    val center: FloatArray, val radius: Float,
    val speed: FloatArray, val dir: FloatArray, val spread: Float,
    val continuous: Boolean,
    val surface: String?
)

class BehaviourSpec(val type: String, val p: Params)

class AppearanceSpec(
    val type: String,
    val size: FloatArray, val alpha: FloatArray,
    val colors: List<Int>,
    val shape: String?, val path: String?, val node: String?, val image: String?,
    val glow: Float, val softness: Float, val stretch: Float
)

class CollideSpec(val with: List<String>, val mode: String, val bounce: Float, val splash: Int)

class SystemSpec(
    val id: String,
    val emitters: List<EmitterSpec>,
    val behaviours: List<BehaviourSpec>,
    val appearance: AppearanceSpec,
    val collide: CollideSpec?,
    val life: FloatArray,
    val depth: Boolean,
    val exposure: Float,
    val warmup: Float,
    val seed: Long,
    val fadeIn: Float, val fadeOut: Float,
    val grow: Float,
    val colorOverLife: List<Int>,
    val opacity: Float
)

// ---- worlds -----------------------------------------------------------

// A collider the particles can land on. 2D: canvas-space shape
// (box or ellipse). Snow piles on its TOP surface.
class Collider2D(val id: String, val x: Float, val y: Float, val w: Float, val h: Float, val ellipse: Boolean) {
    // y of the top surface at x (null = x outside)
    fun topAt(px: Float): Float? {
        if (px < x || px > x + w) return null
        if (!ellipse) return y
        val cx = x + w / 2; val rx = w / 2; val ry = h / 2
        val t = (px - cx) / rx
        val s = 1f - t * t
        if (s <= 0f) return null
        return y + ry - ry * sqrt(s)
    }
    fun contains(px: Float, py: Float): Boolean {
        if (!ellipse) return px >= x && px <= x + w && py >= y && py <= y + h
        val nx = (px - x - w / 2) / (w / 2); val ny = (py - y - h / 2) / (h / 2)
        return nx * nx + ny * ny <= 1f
    }
}

interface ParticleWorld {
    val is3D: Boolean
    val unit: Float                              // force/speed scale
    val bounds: FloatArray                       // 2D: x0,y0,x1,y1 ; 3D: x0,y0,z0,x1,y1,z1
    fun groundAt(x: Float, z: Float): Float?     // 3D ground height (null = no ground)
}

class World2D(val w: Float, val h: Float, val colliders: List<Collider2D>, val ground: Boolean) : ParticleWorld {
    override val is3D = false
    override val unit = h
    override val bounds = floatArrayOf(0f, 0f, w, h)
    override fun groundAt(x: Float, z: Float): Float? = null
}

class World3D(override val bounds: FloatArray, private val ground: ((Float, Float) -> Float)?) : ParticleWorld {
    override val is3D = true
    override val unit = 1f
    override fun groundAt(x: Float, z: Float): Float? = ground?.invoke(x, z)
}

// ---- accumulation (snow caps) ---------------------------------------

class Cap(val collider: Collider2D, val bins: FloatArray) {
    // thickness profile (canvas units) along the collider's top, smoothed
    fun profile(maxThickness: Float): FloatArray {
        val n = bins.size
        val out = FloatArray(n)
        for (i in 0 until n) {
            var s = 0f; var wsum = 0f
            for (k in -3..3) {
                val j = (i + k).coerceIn(0, n - 1)
                val wgt = 4f - abs(k)
                s += bins[j] * wgt; wsum += wgt
            }
            out[i] = min(maxThickness, s / wsum)
        }
        // taper the ends so the cap sits ON the shape
        for (i in 0 until n) {
            val e = min(i, n - 1 - i).toFloat() / max(1f, n * 0.08f)
            out[i] *= min(1f, e)
        }
        return out
    }
}

class ParticleFrame(
    val systems: List<SystemSpec>,
    val p: Particles,
    val caps: List<Cap>,
    val stuck3D: Int,
    val notes: List<String>
)

// ============================================================
// Parsing
// ============================================================

object ParticleParser {

    const val MAX_TOTAL = 20_000

    fun parse(raw: JV.Obj, path: String, diag: Diagnostics, world: ParticleWorld, defaultSeed: Long): SystemSpec {
        // preset first, then the model's overrides on top
        val o = Presets.resolve("particles", raw["preset"].str(), raw, "$path.preset", diag)
        val is3D = world.is3D
        val seed = o["seed"].num()?.toLong() ?: defaultSeed

        val emitters = ArrayList<EmitterSpec>()
        val emJ = o["emitter"] ?: o["emitters"]
        when (emJ) {
            is JV.Arr -> emJ.list.forEachIndexed { i, e -> e.obj()?.let { emitters.add(emitter(it, "$path.emitter[$i]", diag, world, o, null)) } }
            is JV.Obj -> emitters.add(emitter(emJ, "$path.emitter", diag, world, o, raw["count"].num()))
            else -> emitters.add(emitter(JV.Obj(), "$path.emitter", diag, world, o, raw["count"].num()))
        }

        val behaviours = ArrayList<BehaviourSpec>()
        o["behaviours"].arr()?.list?.forEachIndexed { i, b ->
            val bo = when (b) {
                is JV.Obj -> b
                is JV.Str -> JV.Obj(linkedMapOf("type" to b))
                else -> null
            } ?: return@forEachIndexed
            val t = (bo["type"] ?: bo["name"]).str()
            val e = Registry.lookup("behaviour", t, "$path.behaviours[$i]", diag) ?: return@forEachIndexed
            behaviours.add(BehaviourSpec(e.name, Params(e, bo, "$path.behaviours[$i]", diag)))
        }

        val apJ = o["appearance"].obj() ?: (o["appearance"].str()?.let { JV.Obj(linkedMapOf("type" to JV.Str(it))) }) ?: JV.Obj()
        val apE = Registry.lookup("appearance", apJ["type"].str(), "$path.appearance", diag, "dot")
        val ap = Params(apE, apJ, "$path.appearance", diag)
        val cols = ArrayList<Int>()
        apJ["colors"].arr()?.list?.forEach { c -> c.str()?.let { Colors.parse(it) }?.let { cols.add(it) } }
        if (cols.isEmpty()) cols.add(ap.color("color"))
        val appearance = AppearanceSpec(apE?.name ?: "dot", ap.range("size"), ap.range("alpha"), cols,
            apJ["shape"].str(), apJ["d"].str() ?: apJ["path"].str(), apJ["node"].str(), apJ["src"].str() ?: apJ["image"].str(),
            ap.num("glow"), ap.num("softness"), ap.num("stretch"))

        val coJ = o["collide"].obj() ?: (o["collide"].str()?.let { JV.Obj(linkedMapOf("mode" to JV.Str(it))) })
        val collide = coJ?.let { c ->
            val mode = Registry.lookup("collision", c["mode"].str() ?: c["type"].str(), "$path.collide", diag, "stop")?.name ?: "stop"
            val with = when (val w = c["with"]) {
                is JV.Arr -> w.list.mapNotNull { it.str() }
                is JV.Str -> listOf(w.v)
                else -> listOf("ground", "all")
            }
            CollideSpec(with, mode, c["bounce"].num()?.toFloat()?.coerceIn(0f, 1f) ?: 0.4f, c["splash"].num()?.toInt()?.coerceIn(0, 8) ?: 3)
        }

        val sys = Params(Registry.find("node", "particles"), o, path, diag,
            setOf("emitter", "emitters", "behaviours", "appearance", "collide", "w", "h", "x", "y", "place", "opacity", "count", "region", "blend", "visible", "effects"))
        val life = sys.range("life")
        val colorOverLife = ArrayList<Int>()
        o["colorOverLife"].arr()?.list?.forEach { c -> c.str()?.let { Colors.parse(it) }?.let { colorOverLife.add(it) } }
        behaviours.firstOrNull { it.type == "colorOverLife" }?.p?.obj?.get("colors").arr()?.list?.forEach { c -> c.str()?.let { Colors.parse(it) }?.let { colorOverLife.add(it) } }

        val fade = behaviours.firstOrNull { it.type == "fade" }
        val grow = behaviours.firstOrNull { it.type == "grow" || it.type == "shrink" }
        val growTo = when (grow?.type) { "grow" -> grow.p.num("to"); "shrink" -> grow.p.num("to"); else -> 1f }

        val exposure = sys.num("exposure")
        val warm = sys.num("warmup")
        val depth = sys.flag("depth") || is3D

        return SystemSpec(o["id"].str() ?: "particles", emitters, behaviours.filter { it.type !in DRAW_ONLY }, appearance, collide,
            life, depth, exposure, warm, seed,
            fade?.p?.num("in") ?: 0f, fade?.p?.num("out") ?: 0f, growTo, colorOverLife,
            (o["opacity"].num()?.toFloat() ?: 1f).coerceIn(0f, 1f))
    }

    private val DRAW_ONLY = setOf("fade", "grow", "shrink", "colorOverLife")

    private fun emitter(e: JV.Obj, path: String, diag: Diagnostics, world: ParticleWorld, sys: JV.Obj, topCount: Double?): EmitterSpec {
        val ent = Registry.lookup("emitter", e["type"].str(), path, diag, "area")
        val p = Params(ent, e, path, diag)
        val type = ent?.name ?: "area"
        val count = (topCount ?: e["count"].num() ?: sys["count"].num() ?: 800.0).toInt().coerceIn(1, MAX_TOTAL)
        val b = world.bounds
        val regionName: String
        val region: FloatArray = if (!world.is3D) {
            when (val r = e["region"]) {
                is JV.Arr -> { regionName = "box"; FloatArray(4) { i -> r.list.getOrNull(i).num()?.toFloat() ?: 0f } }
                else -> {
                    regionName = Registry.norm(r.str() ?: if (type == "area") "sky" else "full")
                    val w = b[2] - b[0]; val h = b[3] - b[1]
                    when (regionName) {
                        "sky" -> floatArrayOf(b[0] - w * 0.15f, b[1] - h * 0.08f, w * 1.3f, h * 1.08f)
                        "top" -> floatArrayOf(b[0], b[1], w, h * 0.33f)
                        "bottom" -> floatArrayOf(b[0], b[1] + h * 0.66f, w, h * 0.34f)
                        else -> floatArrayOf(b[0], b[1], w, h)
                    }
                }
            }
        } else {
            when (val r = e["region"]) {
                is JV.Arr -> {
                    regionName = "box"
                    val nums = r.list.flatMap { it.arr()?.list ?: listOf(it) }.mapNotNull { it.num()?.toFloat() }
                    if (nums.size >= 6) nums.take(6).toFloatArray() else b.copyOf()
                }
                else -> { regionName = Registry.norm(r.str() ?: "sky"); b.copyOf() }
            }
        }
        val dims = if (world.is3D) 3 else 2
        fun v(k: String, d: FloatArray) = p.vecOrNull(k, dims) ?: d
        val zero = FloatArray(dims)
        val center = v("center", v("at", if (world.is3D) floatArrayOf((b[0] + b[3]) / 2, (b[1] + b[4]) / 2, (b[2] + b[5]) / 2) else floatArrayOf((b[0] + b[2]) / 2, (b[1] + b[3]) / 2)))
        val dir = v("dir", if (world.is3D) floatArrayOf(0f, 1f, 0f) else floatArrayOf(0f, -1f))
        val continuous = when (type) { "burst", "point" -> e["rate"] != null || p.flag("continuous"); else -> true }
        return EmitterSpec(type, count, region, regionName, v("from", zero), v("to", zero), center,
            p.num("radius"), p.range("speed"), dir, p.num("spread"), continuous, e["node"].str() ?: e["surface"].str())
    }
}

// ============================================================
// Simulation
// ============================================================

class ParticleSim(
    private val world: ParticleWorld,
    private val colliders: List<Collider2D>,
    private val budgetUpdates: Long = 3_000_000L
) {
    private val notes = ArrayList<String>()

    fun run(systems: List<SystemSpec>): ParticleFrame {
        val total = systems.sumOf { s -> s.emitters.sumOf { it.count } }.coerceAtMost(ParticleParser.MAX_TOTAL)
        if (systems.sumOf { s -> s.emitters.sumOf { it.count } } > ParticleParser.MAX_TOTAL)
            notes.add("particle count capped at ${ParticleParser.MAX_TOTAL}")
        val p = Particles(total + 256)
        val caps = HashMap<String, Cap>()
        var stuck3D = 0
        val rngs = systems.map { Rng(it.seed * 7919L + 17L) }

        // spawn
        systems.forEachIndexed { si, s ->
            for (em in s.emitters) repeat(em.count) {
                val i = p.add(); if (i < 0) return@repeat
                spawn(p, i, si, s, em, rngs[si], initial = true)
            }
        }

        val dt = 1f / 60f
        val maxWarm = systems.maxOfOrNull { it.warmup } ?: 1f
        var steps = (maxWarm / dt).toInt().coerceIn(1, 900)
        val perStep = max(1, p.count).toLong()
        if (steps * perStep > budgetUpdates) {
            steps = max(10, (budgetUpdates / perStep).toInt())
            notes.add("particle warm-up shortened to $steps steps (budget)")
        }

        var t = 0f
        for (step in 0 until steps) {
            for (i in 0 until p.count) {
                if (p.state[i] != 0.toByte()) continue
                val si = p.group[i]
                val s = systems[si]
                integrate(p, i, s, t, dt, rngs[si])
                // collisions
                val c = s.collide
                if (c != null) {
                    if (collide(p, i, s, c, rngs[si], caps) && c.mode == "stick" && p.state[i] == 1.toByte()) {
                        // the pile (cap / 3D snow cover) keeps the flake; the flake
                        // itself goes back up so the sky never runs out of snow
                        if (world.is3D) stuck3D++
                        val em = emitterOf(s, p.seed[i])
                        if (em.continuous) { spawn(p, i, si, s, em, rngs[si], initial = false); continue }
                    }
                }
                p.age[i] += dt
                // lifetime / out of bounds -> respawn (continuous emitters) or die
                val out = outOfBounds(p, i)
                if (p.age[i] >= p.life[i] || out) {
                    val em = emitterOf(s, p.seed[i])
                    if (em.continuous) spawn(p, i, si, s, em, rngs[si], initial = false) else p.state[i] = 2
                }
            }
            t += dt
        }
        return ParticleFrame(systems, p, caps.values.toList(), stuck3D, notes)
    }

    private fun emitterOf(s: SystemSpec, seed: Int): EmitterSpec = s.emitters[(seed ushr 8) % s.emitters.size]

    private fun spawn(p: Particles, i: Int, si: Int, s: SystemSpec, em: EmitterSpec, r: Rng, initial: Boolean) {
        p.group[i] = si
        val emIdx = s.emitters.indexOf(em).coerceAtLeast(0)
        p.seed[i] = (r.nextLong().toInt() and 0xFF) or (emIdx shl 8)
        p.state[i] = 0
        val is3D = world.is3D
        p.depth[i] = if (s.depth && !is3D) r.nextFloat() else 0.5f
        val par = if (s.depth && !is3D) depthScale(p.depth[i]) else 1f
        val u = world.unit
        val sp = r.range(em.speed[0], em.speed[1]) * u * (if (is3D) 1f else par)
        // direction with spread (degrees)
        val spreadRad = (em.spread / 180f * PI.toFloat())
        when (em.type) {
            "area", "surface" -> {
                if (!is3D) {
                    val reg = em.region
                    p.x[i] = reg[0] + r.nextFloat() * reg[2]
                    p.y[i] = if (initial || em.regionName != "sky") reg[1] + r.nextFloat() * reg[3]
                             else reg[1] - r.nextFloat() * 0.05f * world.bounds[3]
                } else {
                    val b = em.region
                    p.x[i] = r.range(b[0], b[3])
                    p.z[i] = r.range(b[2], b[5])
                    p.y[i] = if (initial || em.regionName != "sky") r.range(b[1], b[4]) else b[4] - r.nextFloat() * 0.5f
                }
                dirVelocity(p, i, em.dir, sp, spreadRad, r)
            }
            "line" -> {
                val f = r.nextFloat()
                p.x[i] = em.from[0] + (em.to[0] - em.from[0]) * f
                p.y[i] = em.from[1] + (em.to[1] - em.from[1]) * f
                if (is3D) p.z[i] = em.from.getOrElse(2) { 0f } + (em.to.getOrElse(2) { 0f } - em.from.getOrElse(2) { 0f }) * f
                dirVelocity(p, i, em.dir, sp, spreadRad, r)
            }
            "ring" -> {
                val a = r.nextFloat() * 2f * PI.toFloat()
                val rad = em.radius * (if (is3D) 1f else 1f)
                p.x[i] = em.center[0] + cos(a) * rad
                if (is3D) { p.y[i] = em.center[1]; p.z[i] = em.center[2] + sin(a) * rad; p.vx[i] = cos(a) * sp; p.vz[i] = sin(a) * sp; p.vy[i] = 0f }
                else { p.y[i] = em.center[1] + sin(a) * rad; p.vx[i] = cos(a) * sp; p.vy[i] = sin(a) * sp }
            }
            else -> { // point, burst
                p.x[i] = em.center[0]; p.y[i] = em.center[1]; if (is3D) p.z[i] = em.center[2]
                if (em.type == "burst") {
                    // isotropic
                    val a = r.nextFloat() * 2f * PI.toFloat()
                    if (is3D) {
                        val cz = r.range(-1f, 1f); val sz = sqrt(1f - cz * cz)
                        p.vx[i] = cos(a) * sz * sp; p.vy[i] = cz * sp; p.vz[i] = sin(a) * sz * sp
                    } else { p.vx[i] = cos(a) * sp; p.vy[i] = sin(a) * sp }
                } else dirVelocity(p, i, em.dir, sp, spreadRad, r)
            }
        }
        val ap = s.appearance
        p.size[i] = r.range(ap.size[0], ap.size[1]) * (if (s.depth && !is3D) par else 1f)
        p.alpha[i] = r.range(ap.alpha[0], ap.alpha[1]) * (if (s.depth && !is3D) (0.55f + 0.45f * p.depth[i]) else 1f)
        p.color[i] = ap.colors[(r.nextLong() ushr 33).toInt() % ap.colors.size]
        p.rot[i] = r.nextFloat() * 360f
        p.spin[i] = 0f
        s.behaviours.firstOrNull { it.type == "spin" }?.let { b -> val sr = b.p.range("speed"); p.spin[i] = r.range(sr[0], sr[1]) * if (r.nextFloat() < 0.5f) -1f else 1f }
        p.life[i] = max(0.05f, r.range(s.life[0], s.life[1]))
        // pre-filled fields start at a random point of their life
        p.age[i] = if (initial && em.continuous) r.nextFloat() * p.life[i] * 0.9f else 0f
    }

    private fun depthScale(z: Float) = 0.45f + 1.35f * z * z + 0.2f * z

    private fun dirVelocity(p: Particles, i: Int, dir: FloatArray, sp: Float, spread: Float, r: Rng) {
        if (world.is3D) {
            var dx = dir.getOrElse(0) { 0f }; var dy = dir.getOrElse(1) { 0f }; var dz = dir.getOrElse(2) { 0f }
            val l = sqrt(dx * dx + dy * dy + dz * dz).takeIf { it > 1e-6f } ?: 1f
            dx /= l; dy /= l; dz /= l
            if (spread > 0f) {
                dx += r.range(-1f, 1f) * spread; dy += r.range(-1f, 1f) * spread; dz += r.range(-1f, 1f) * spread
                val l2 = sqrt(dx * dx + dy * dy + dz * dz).takeIf { it > 1e-6f } ?: 1f
                dx /= l2; dy /= l2; dz /= l2
            }
            p.vx[i] = dx * sp; p.vy[i] = dy * sp; p.vz[i] = dz * sp
        } else {
            var a = kotlin.math.atan2(dir.getOrElse(1) { -1f }, dir.getOrElse(0) { 0f })
            if (spread > 0f) a += r.range(-spread / 2, spread / 2)
            p.vx[i] = cos(a) * sp; p.vy[i] = sin(a) * sp
        }
    }

    private fun integrate(p: Particles, i: Int, s: SystemSpec, t: Float, dt: Float, r: Rng) {
        val is3D = world.is3D
        val u = world.unit
        val par = if (s.depth && !is3D) depthScale(p.depth[i]) else 1f
        var ax = 0f; var ay = 0f; var az = 0f
        for (b in s.behaviours) {
            val q = b.p
            when (b.type) {
                "gravity" -> {
                    val g = q.num("g") * u * par
                    if (is3D) ay -= g else ay += g
                }
                "wind" -> {
                    val sp = q.num("speed") * u * par
                    val d = q.vecOrNull("dir", if (is3D) 3 else 2) ?: if (is3D) floatArrayOf(1f, 0f, 0f) else floatArrayOf(1f, 0f)
                    val gust = q.num("gust")
                    val gf = if (gust > 0f) 1f + gust * (Noise3.vnoise(t * 0.7f + 3.1f, p.y[i] / (u * 0.6f) + 1.7f) * 2f - 1f) else 1f
                    // wind is a target velocity: pull towards it (drag-like coupling)
                    val k = q.num("coupling")
                    ax += (d[0] * sp * gf - p.vx[i]) * k
                    if (is3D) { az += (d.getOrElse(2) { 0f } * sp * gf - p.vz[i]) * k; ay += d[1] * sp * gf * k * 0.2f }
                    else ay += d[1] * sp * gf * k
                }
                "turbulence" -> {
                    val st = q.num("strength") * u * par
                    val sc = max(0.01f, q.num("scale")) * u
                    val (cx, cy) = Noise3.curl(p.x[i] / sc + p.seed[i] * 0.001f, (if (is3D) p.z[i] else p.y[i]) / sc + t * q.num("evolve"))
                    ax += cx * st
                    if (is3D) az += cy * st else ay += cy * st
                }
                "drag" -> { val k = q.num("k"); ax -= p.vx[i] * k; ay -= p.vy[i] * k; az -= p.vz[i] * k }
                "attract", "repel" -> {
                    val c = q.vecOrNull("point", if (is3D) 3 else 2) ?: continue
                    val dx = c[0] - p.x[i]; val dy = c[1] - p.y[i]; val dz = if (is3D) c[2] - p.z[i] else 0f
                    val d2 = dx * dx + dy * dy + dz * dz + 1e-4f
                    val rad = q.num("radius") * u
                    if (rad > 0f && d2 > rad * rad) continue
                    val f = q.num("strength") * u * (if (b.type == "repel") -1f else 1f) / sqrt(d2)
                    ax += dx * f; ay += dy * f; az += dz * f
                }
                "orbit", "vortex" -> {
                    val c = q.vecOrNull("center", if (is3D) 3 else 2) ?: continue
                    val dx = p.x[i] - c[0]; val dy = (if (is3D) p.z[i] - c[2] else p.y[i] - c[1])
                    val d = sqrt(dx * dx + dy * dy) + 1e-4f
                    val st = q.num("strength") * u
                    // tangential push + (vortex) a pull inwards
                    var tx = -dy / d * st; var ty = dx / d * st
                    if (b.type == "vortex") { tx -= dx / d * st * 0.35f; ty -= dy / d * st * 0.35f }
                    ax += tx; if (is3D) az += ty else ay += ty
                }
                "jitter" -> { val a = q.num("amount") * u; ax += r.range(-a, a) * 30f; ay += r.range(-a, a) * 30f; if (is3D) az += r.range(-a, a) * 30f }
                else -> {}
            }
        }
        p.vx[i] += ax * dt; p.vy[i] += ay * dt; p.vz[i] += az * dt
        // terminal speed (snow and rain reach it quickly) keeps things sane
        val maxV = s.behaviours.firstOrNull { it.type == "gravity" }?.p?.numOr("terminal", 0f)?.takeIf { it > 0f }?.times(u * par)
        if (maxV != null) {
            val v = sqrt(p.vx[i] * p.vx[i] + p.vy[i] * p.vy[i] + p.vz[i] * p.vz[i])
            if (v > maxV) { val k = maxV / v; p.vx[i] *= k; p.vy[i] *= k; p.vz[i] *= k }
        }
        p.x[i] += p.vx[i] * dt; p.y[i] += p.vy[i] * dt; p.z[i] += p.vz[i] * dt
        p.rot[i] += p.spin[i] * dt
    }

    // returns true if a collision happened
    private fun collide(p: Particles, i: Int, s: SystemSpec, c: CollideSpec, r: Rng, caps: HashMap<String, Cap>): Boolean {
        if (world.is3D) {
            val g = world.groundAt(p.x[i], p.z[i]) ?: return false
            if (p.y[i] > g) return false
            p.y[i] = g
            return react(p, i, s, c, r, 0f, 1f, 0f)
        }
        // 2D: depth bands only collide when "near enough" to the scene plane
        if (s.depth && abs(p.depth[i] - 0.5f) > 0.3f) return false
        val w2 = world as World2D
        if (w2.ground && ("ground" in c.with || "all" in c.with) && p.y[i] >= w2.h) {
            p.y[i] = w2.h
            if (c.mode == "stick") addCap(caps, Collider2D("ground", 0f, w2.h, w2.w, 0f, false), p.x[i], p.size[i])
            return react(p, i, s, c, r, 0f, -1f, 0f)
        }
        if (p.vy[i] <= 0f) return false
        for (col in colliders) {
            if (!("all" in c.with || col.id in c.with)) continue
            val top = col.topAt(p.x[i]) ?: continue
            // crossed the top this step (moving down)
            val prevY = p.y[i] - p.vy[i] / 60f
            if (prevY <= top + 0.5f && p.y[i] >= top) {
                p.y[i] = top
                if (c.mode == "stick") addCap(caps, col, p.x[i], p.size[i])
                return react(p, i, s, c, r, 0f, -1f, 0f)
            }
        }
        return false
    }

    private fun addCap(caps: HashMap<String, Cap>, col: Collider2D, x: Float, size: Float) {
        val cap = caps.getOrPut(col.id) { Cap(col, FloatArray(max(8, (col.w / 4f).toInt().coerceAtMost(400)))) }
        val n = cap.bins.size
        val f = ((x - col.x) / max(1f, col.w) * n).toInt().coerceIn(0, n - 1)
        // a flake adds a little height around where it lands
        for (k in -1..1) { val j = (f + k).coerceIn(0, n - 1); cap.bins[j] += size * (if (k == 0) 0.5f else 0.25f) }
    }

    private fun react(p: Particles, i: Int, s: SystemSpec, c: CollideSpec, r: Rng, nx: Float, ny: Float, nz: Float): Boolean {
        when (c.mode) {
            "stop", "stick" -> { p.vx[i] = 0f; p.vy[i] = 0f; p.vz[i] = 0f; p.state[i] = 1 }
            "die" -> p.state[i] = 2
            "bounce" -> {
                val dot = p.vx[i] * nx + p.vy[i] * ny + p.vz[i] * nz
                p.vx[i] = (p.vx[i] - 2 * dot * nx) * c.bounce; p.vy[i] = (p.vy[i] - 2 * dot * ny) * c.bounce; p.vz[i] = (p.vz[i] - 2 * dot * nz) * c.bounce
            }
            "splash" -> {
                // the drop dies and throws a few droplets upward
                p.state[i] = 2
                val sp = sqrt(p.vx[i] * p.vx[i] + p.vy[i] * p.vy[i] + p.vz[i] * p.vz[i]) * 0.25f
                repeat(c.splash) {
                    val j = p.add(); if (j < 0) return@repeat
                    p.group[j] = p.group[i]; p.seed[j] = p.seed[i]
                    p.x[j] = p.x[i]; p.y[j] = p.y[i]; p.z[j] = p.z[i]
                    val a = r.range(0.2f, PI.toFloat() - 0.2f)
                    if (world.is3D) { p.vx[j] = cos(a) * sp; p.vy[j] = sin(a) * sp; p.vz[j] = r.range(-sp, sp) * 0.5f }
                    else { p.vx[j] = cos(a) * sp; p.vy[j] = -sin(a) * sp }
                    p.size[j] = p.size[i] * 0.45f; p.alpha[j] = p.alpha[i] * 0.8f; p.color[j] = p.color[i]
                    p.life[j] = 0.25f; p.age[j] = 0f; p.depth[j] = p.depth[i]; p.state[j] = 0
                }
            }
            else -> return false
        }
        return true
    }

    private fun outOfBounds(p: Particles, i: Int): Boolean {
        val b = world.bounds
        return if (!world.is3D) {
            val w = b[2] - b[0]; val h = b[3] - b[1]
            p.x[i] < b[0] - w * 0.2f || p.x[i] > b[2] + w * 0.2f || p.y[i] > b[3] + h * 0.1f || p.y[i] < b[1] - h * 0.5f
        } else {
            p.x[i] < b[0] - 2 || p.x[i] > b[3] + 2 || p.y[i] < b[1] - 1 || p.y[i] > b[4] + 3 || p.z[i] < b[2] - 2 || p.z[i] > b[5] + 2
        }
    }

    companion object {
        // draw-time attribute helpers (shared by 2D and 3D renderers)
        fun lifeT(p: Particles, i: Int) = if (p.life[i] <= 0f) 0f else (p.age[i] / p.life[i]).coerceIn(0f, 1f)

        fun drawAlpha(s: SystemSpec, p: Particles, i: Int): Float {
            var a = p.alpha[i] * s.opacity
            val t = lifeT(p, i)
            if (s.fadeIn > 0f && p.state[i] == 0.toByte()) a *= (t / s.fadeIn).coerceIn(0f, 1f)
            if (s.fadeOut > 0f && p.state[i] == 0.toByte()) a *= ((1f - t) / s.fadeOut).coerceIn(0f, 1f)
            return a.coerceIn(0f, 1f)
        }

        fun drawSize(s: SystemSpec, p: Particles, i: Int): Float {
            if (s.grow == 1f) return p.size[i]
            val t = lifeT(p, i)
            return p.size[i] * (1f + (s.grow - 1f) * t)
        }

        fun drawColor(s: SystemSpec, p: Particles, i: Int): Int {
            val cl = s.colorOverLife
            if (cl.size < 2) return p.color[i]
            val t = lifeT(p, i) * (cl.size - 1)
            val k = t.toInt().coerceIn(0, cl.size - 2)
            return Colors.mix(cl[k], cl[k + 1], t - k)
        }
    }
}
