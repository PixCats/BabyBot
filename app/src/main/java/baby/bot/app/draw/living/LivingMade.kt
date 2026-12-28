package baby.bot.draw.living

import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.core.arr
import baby.bot.draw.core.bool
import baby.bot.draw.core.get
import baby.bot.draw.core.num
import baby.bot.draw.core.obj
import baby.bot.draw.core.str
import baby.bot.draw.math.Quat
import baby.bot.draw.math.Vec3
import baby.bot.draw.registry.Registry
import baby.bot.draw.three.MaterialTable
import baby.bot.draw.three.Materials3D
import baby.bot.draw.three.Scene3DParser
import baby.bot.draw.three.Sdf
import baby.bot.draw.three.SdfCpu
import baby.bot.draw.three.SdfMat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================
// Living drawings - things the AI invents itself.
//
// The shape is a tree in the 3D engine's own language (Sdf). It is drawn
// once, so it may be complicated. To keep it living, every bit of surface
// the camera can see gets its own number:
//    paint x place on the object x direction it faces
// Only combinations that really occur get one (a table finds them again
// while stamping), each with its average place and direction, and that is
// all the light needs to know. Shadows come from a small grid of distances.
// ============================================================

enum class Weave { NONE, STRIPES, CHECKS, DOTS, BRICKS, SCALES, PLANKS, SPOTS }

/** a = colour, b = second colour of the pattern. glow: light of its own; night = only after sunset. */
class Paint(val a: FloatArray, val b: FloatArray, val metal: Boolean, val glow: Float, val night: Boolean, val weave: Weave, val scale: Float, val move: Move = Move.NONE)

/** Glowing paint, seen from the ground as one lamp. */
class Lamp(val x: Float, val y: Float, val z: Float, val rgb: FloatArray, val night: Boolean, val move: Move = Move.NONE, val seed: Float = 0f)

class Skin(
    val gu: Int, val gv: Int, val x0: Float, val y0: Float, val su: Float, val sv: Float,      // the object's window in the picture, as ray directions
    val table: IntArray, val count: Int, val slots: Int,
    val first: IntArray, val paint: IntArray, val at: FloatArray, val ao: FloatArray, val lamps: List<Lamp>    // at: place, direction (world), 6 per slot
)

/** A real flame that belongs to a design (dragon's breath, rocket, torch): from a to b, in the design's own space. */
class Flame(val a: Vec3, val b: Vec3, val w: Float, val rgb: FloatArray?)

/** Own space: x right, y up, z TOWARDS the viewer (as in the 3D engine), middle of the object = 0. */
class Made(val sdf: Sdf, val half: Vec3, val paints: List<Paint>, internal val flames: List<Flame> = emptyList()) {
    internal val fn by lazy { SdfCpu.compile(sdf) }
    val cell = max(half.x, max(half.y, half.z)) * 2 / GRID
    private val nx = ceil(half.x * 2 / cell).toInt() + 3; private val ny = ceil(half.y * 2 / cell).toInt() + 3; private val nz = ceil(half.z * 2 / cell).toInt() + 3
    private val ox = -(nx - 1) * cell / 2; private val oy = -(ny - 1) * cell / 2; private val oz = -(nz - 1) * cell / 2

    private val grid: FloatArray by lazy {
        val g = FloatArray(nx * ny * nz)
        share { part, parts -> val m = SdfMat(); for (k in part until nz step parts) for (j in 0 until ny) for (i in 0 until nx) g[(k * ny + j) * nx + i] = fn.at(ox + i * cell, oy + j * cell, oz + k * cell, m) }
        g
    }

    /** Distance to the surface, roughly (from the grid). */
    fun dist(x: Float, y: Float, z: Float): Float {
        val fx = (x - ox) / cell; val fy = (y - oy) / cell; val fz = (z - oz) / cell
        val a = fx.coerceIn(0f, nx - 1.001f); val b = fy.coerceIn(0f, ny - 1.001f); val c = fz.coerceIn(0f, nz - 1.001f)
        val i = a.toInt(); val j = b.toInt(); val k = c.toInt(); val u = a - i; val v = b - j; val w = c - k; val q = (k * ny + j) * nx + i; val g = grid; val up = nx * ny
        val p0 = g[q] + (g[q + 1] - g[q]) * u; val p1 = g[q + nx] + (g[q + nx + 1] - g[q + nx]) * u
        val p2 = g[q + up] + (g[q + up + 1] - g[q + up]) * u; val p3 = g[q + up + nx] + (g[q + up + nx + 1] - g[q + up + nx]) * u
        val lo = p0 + (p1 - p0) * v; val d = lo + (p2 + (p3 - p2) * v - lo) * w
        val ex = fx - a; val ey = fy - b; val ez = fz - c
        return if (ex == 0f && ey == 0f && ez == 0f) d else d + cell * sqrt(ex * ex + ey * ey + ez * ez)
    }

    /** How much light passes this object on the way from a point to the sun: 1 = all. One walk, soft edge. */
    fun light(x: Float, y: Float, z: Float, dx: Float, dy: Float, dz: Float): Float {
        var t = 0f; var end = 1e9f
        for (i in 0..2) {
            val p = if (i == 0) x else if (i == 1) y else z; var d = if (i == 0) dx else if (i == 1) dy else dz; if (abs(d) < 1e-6f) d = 1e-6f
            val h = -(if (i == 0) ox else if (i == 1) oy else oz); val a = (-h - p) / d; val b = (h - p) / d; t = max(t, min(a, b)); end = min(end, max(a, b))
        }
        if (end <= t) return 1f
        var m = 1f; var n = 0
        while (t < end && n++ < 64) {
            val d = dist(x + dx * t, y + dy * t, z + dz * t) - 0.2f * cell; m = min(m, d / (0.015f + 0.045f * t))
            if (m <= -1f) return 0f
            t += max(abs(d) * 0.9f, cell * 0.6f)
        }
        val q = (m + 1) / 2; return q * q * (3 - 2 * q)
    }

    /** First surface along a ray, or -1. Same steps as the GPU, but the grid jumps over the empty part. */
    fun hit(x: Float, y: Float, z: Float, dx: Float, dy: Float, dz: Float, m: SdfMat): Float {
        var t = 1e-3f; var end = 1e9f
        for (i in 0..2) {
            val p = if (i == 0) x else if (i == 1) y else z; val d = (if (i == 0) dx else if (i == 1) dy else dz).let { if (abs(it) < 1e-9f) 1e-9f else it }
            val h = if (i == 0) half.x else if (i == 1) half.y else half.z; val a = (-h - p) / d; val b = (h - p) / d; t = max(t, min(a, b)); end = min(end, max(a, b))
        }
        if (end <= t) return -1f
        val len = sqrt(dx * dx + dy * dy + dz * dz); var g = 1f; var n = 0
        while (n++ < STEPS) {
            val far = dist(x + dx * t, y + dy * t, z + dz * t)
            if (far > 3 * cell) g = far - 1.7f * cell else { g = fn.at(x + dx * t, y + dy * t, z + dz * t, m); if (g < NEAR * t) return t }
            t += g / len; if (t > end) return -1f
        }
        return if (g < 10 * NEAR * t) t else -1f
    }

    fun normal(x: Float, y: Float, z: Float, e: Float, m: SdfMat, out: FloatArray) {
        val a = fn.at(x + e, y - e, z - e, m); val b = fn.at(x - e, y - e, z + e, m); val c = fn.at(x - e, y + e, z - e, m); val d = fn.at(x + e, y + e, z + e, m)
        val nx = a - b - c + d; val ny = -a - b + c + d; val nz = -a + b - c + d; val l = 1 / max(1e-12f, sqrt(nx * nx + ny * ny + nz * nz))
        out[0] = nx * l; out[1] = ny * l; out[2] = nz * l
    }

    // ---- the numbers --------------------------------------------------------
    private var skin: Skin? = null; private var skinFor = -1

    /** Finds every visible bit of surface. `ax` = the object's compass (LivingEngine.axes), `limit` = most numbers it may use. */
    @Synchronized fun skin(o: Thing, camY: Float, camZ: Float, ax: FloatArray, limit: Int): Skin {
        skin?.let { if (skinFor == limit) return it }
        // its window in the picture
        var x0 = 9f; var x1 = -9f; var y0 = 9f; var y1 = -9f
        for (i in 0 until 8) {
            val lx = if (i and 1 == 0) -half.x else half.x; val ly = if (i and 2 == 0) -half.y else half.y; val lz = if (i and 4 == 0) -half.z else half.z
            val far = max(0.4f, -lx * o.sy + lz * o.cy + o.z - camZ); val a = ((lx * o.cy + lz * o.sy + o.x) / far).coerceIn(-1.3f, 1.3f); val b = ((ly + o.y - camY) / far).coerceIn(-1.3f, 1.3f)
            x0 = min(x0, a); x1 = max(x1, a); y0 = min(y0, b); y1 = max(y1, b)
        }
        x1 = max(x1, x0 + 1e-3f); y1 = max(y1, y0 + 1e-3f); val big = max(x1 - x0, y1 - y0); var g = (big * 150).coerceIn(16f, 64f)

        // look at it once: a fine net of rays, 10 values per hit
        val per = big / g / 3; val w = ceil((x1 - x0) / per).toInt(); val h = ceil((y1 - y0) / per).toInt(); val see = FloatArray(w * h * 10); grid
        share { part, parts ->
            val m = SdfMat(); val n = FloatArray(3); val px = -o.x; val pz = camZ - o.z; val lx = px * o.cy - pz * o.sy; val ly = camY - o.y; val lz = -(px * o.sy + pz * o.cy)
            for (j in part until h step parts) for (i in 0 until w) {
                val dx = x0 + (i + 0.5f) / w * (x1 - x0); val dy = y0 + (j + 0.5f) / h * (y1 - y0); val ex = dx * o.cy - o.sy; val ez = -(dx * o.sy + o.cy)
                val t = hit(lx, ly, lz, ex, dy, ez, m); if (t < 0f) continue
                val qx = lx + ex * t; val qy = ly + dy * t; val qz = lz + ez * t; val id = m.id.coerceIn(0, paints.size - 1); normal(qx, qy, qz, SLOPE * t, m, n)
                val q = (j * w + i) * 10; val zz = -n[2]; val wx = n[0] * o.cy + zz * o.sy; val wz = -n[0] * o.sy + zz * o.cy
                see[q] = t; see[q + 1] = id.toFloat(); see[q + 2] = dx * t; see[q + 3] = camY + dy * t; see[q + 4] = camZ + t; see[q + 5] = wx; see[q + 6] = n[1]; see[q + 7] = wz
                see[q + 8] = wx * ax[3] + wz * ax[5]; see[q + 9] = wx * ax[6] + n[1] * ax[7] + wz * ax[8]
            }
        }
        while (true) {
            val s = sort(o, camY, camZ, ax, see, w, h, x0, y0, x1, y1, big / g, limit)
            if (s != null) { skin = s; skinFor = limit; return s }
            g *= 0.8f       // too many: bigger patches
        }
    }

    private fun sort(o: Thing, camY: Float, camZ: Float, ax: FloatArray, see: FloatArray, w: Int, h: Int, x0: Float, y0: Float, x1: Float, y1: Float, patch: Float, limit: Int): Skin? {
        val gu = max(2, ceil((x1 - x0) / patch).toInt()); val gv = max(2, ceil((y1 - y0) / patch).toInt()); val np = paints.size; val cells = gu * gv
        val table = IntArray(np * cells * NN) { -1 }; var acc = FloatArray(7 * 4096); var paint = IntArray(4096); var slots = 0; var used = 0
        val lamp = Array(np) { FloatArray(4) }; val rays = (x1 - x0) / w * ((y1 - y0) / h)
        fun slot(key: Int, p: Int): Int {
            if (slots == paint.size) { acc = acc.copyOf(acc.size * 2); paint = paint.copyOf(paint.size * 2) }
            table[key] = slots; paint[slots] = p; used += if (paints[p].weave == Weave.NONE) 1 else 2; return slots++
        }
        for (j in 0 until h) for (i in 0 until w) {
            val q = (j * w + i) * 10; val t = see[q]; if (t <= 0f) continue
            val p = see[q + 1].toInt(); val u = (i + 0.5f) / w * gu - 0.5f; val v = (j + 0.5f) / h * gv - 0.5f; val a = (see[q + 8] * 0.5f + 0.5f) * N - 0.5f; val b = (see[q + 9] * 0.5f + 0.5f) * N - 0.5f
            val u0 = floor(u).toInt(); val v0 = floor(v).toInt(); val a0 = floor(a).toInt(); val b0 = floor(b).toInt()
            if (paints[p].glow > 0f) { val ar = rays * t * t; val l = lamp[p]; l[0] += see[q + 2] * ar; l[1] += see[q + 3] * ar; l[2] += see[q + 4] * ar; l[3] += ar }
            // the dither can put this place in any of 16 neighbours
            for (c in 0 until 16) {
                val fu = u - u0; val fv = v - v0; val fa = a - a0; val fb = b - b0
                val k = (if (c and 1 == 0) 1 - fu else fu) * (if (c and 2 == 0) 1 - fv else fv) * (if (c and 4 == 0) 1 - fa else fa) * (if (c and 8 == 0) 1 - fb else fb)
                if (k < 0.04f) continue
                val cu = (u0 + (c and 1)).coerceIn(0, gu - 1); val cv = (v0 + (c shr 1 and 1)).coerceIn(0, gv - 1); val ca = (a0 + (c shr 2 and 1)).coerceIn(0, N - 1); val cb = (b0 + (c shr 3)).coerceIn(0, N - 1)
                val key = ((p * gv + cv) * gu + cu) * NN + cb * N + ca; val s = (if (table[key] >= 0) table[key] else slot(key, p)) * 7
                for (e in 0..5) acc[s + e] += see[q + 2 + e] * k
                acc[s + 6] += k
            }
            if (used > limit) return null
        }
        // paint nobody saw (a thin line between two rays): one number in the middle
        val seen = BooleanArray(np); for (s in 0 until slots) seen[paint[s]] = true
        for (p in 0 until np) if (!seen[p]) { val s = slot(p * cells * NN, p) * 7; acc[s] = o.x; acc[s + 1] = o.y; acc[s + 2] = o.z; acc[s + 3] = ax[0]; acc[s + 4] = ax[1]; acc[s + 5] = ax[2]; acc[s + 6] = 1f }
        if (used > limit) return null

        // holes in the table: the nearest direction in the same patch, else the nearest patch
        val from = IntArray(cells); val line = IntArray(cells); val here = IntArray(NN)
        for (p in 0 until np) {
            val base = p * cells * NN; var head = 0; var tail = 0; from.fill(-1)
            for (c in 0 until cells) {
                var n = 0; for (d in 0 until NN) if (table[base + c * NN + d] >= 0) here[n++] = d
                if (n == 0) continue
                from[c] = c; line[tail++] = c; val vals = IntArray(n) { table[base + c * NN + here[it]] }
                for (d in 0 until NN) if (table[base + c * NN + d] < 0) {
                    var best = 0; var bd = 999; for (e in 0 until n) { val dx = d % N - here[e] % N; val dy = d / N - here[e] / N; val r = dx * dx + dy * dy; if (r < bd) { bd = r; best = e } }
                    table[base + c * NN + d] = vals[best]
                }
            }
            while (head < tail) {
                val c = line[head++]; val cu = c % gu; val cv = c / gu
                for (k in 0..3) { val a = cu + (if (k == 0) 1 else if (k == 1) -1 else 0); val b = cv + (if (k == 2) 1 else if (k == 3) -1 else 0); if (a < 0 || b < 0 || a >= gu || b >= gv) continue
                    val e = b * gu + a; if (from[e] >= 0) continue; from[e] = c; line[tail++] = e; System.arraycopy(table, base + c * NN, table, base + e * NN, NN) }
            }
        }

        val first = IntArray(slots); var at = 0; for (s in 0 until slots) { first[s] = at; at += if (paints[paint[s]].weave == Weave.NONE) 1 else 2 }
        for (i in table.indices) table[i] = first[table[i]]
        val out = FloatArray(slots * 6); val ao = FloatArray(slots)
        for (s in 0 until slots) {
            val k = 1 / acc[s * 7 + 6]; for (e in 0..2) out[s * 6 + e] = acc[s * 7 + e] * k
            val nx = acc[s * 7 + 3]; val ny = acc[s * 7 + 4]; val nz = acc[s * 7 + 5]; val l = 1 / max(1e-9f, sqrt(nx * nx + ny * ny + nz * nz)); out[s * 6 + 3] = nx * l; out[s * 6 + 4] = ny * l; out[s * 6 + 5] = nz * l
            // corners and creases get less sky; so does everything close to the ground
            var dark = 0f
            for (i in 1..4) {
                val r = cell * 1.6f * i; val wx = out[s * 6] + out[s * 6 + 3] * r - o.x; val wy = out[s * 6 + 1] + out[s * 6 + 4] * r; val wz = out[s * 6 + 2] + out[s * 6 + 5] * r - o.z
                val d = min(dist(wx * o.cy - wz * o.sy, wy - o.y, -(wx * o.sy + wz * o.cy)), max(0f, wy)); dark += (max(0f, r - d) / r).coerceAtMost(1f) * (0.5f - 0.1f * i)
            }
            ao[s] = 1 - 0.85f * dark
        }
        val lamps = ArrayList<Lamp>()
        for (p in 0 until np) { val l = lamp[p]; if (l[3] > 0f) { val pw = paints[p].glow * l[3] * 1.6f; lamps += Lamp(l[0] / l[3], max(0.1f, l[1] / l[3]), l[2] / l[3], FloatArray(3) { paints[p].a[it] * pw }, paints[p].night, paints[p].move, p.toFloat()) } }
        return Skin(gu, gv, x0, y0, 1 / (x1 - x0), 1 / (y1 - y0), table, at, slots, first, paint.copyOf(slots), out, ao, lamps)
    }

    companion object {
        private const val GRID = 52
        const val N = 8; const val NN = N * N; const val STEPS = 140; const val NEAR = 0.0004f; const val SLOPE = 0.0008f
        const val MAX_NODES = 500; const val MAX_PAINTS = 20

        private fun share(work: (Int, Int) -> Unit) {
            val n = Runtime.getRuntime().availableProcessors().coerceIn(1, 4); val ts = (1 until n).map { Thread { work(it, n) }.also { t -> t.start() } }; work(0, n); ts.forEach { it.join() }
        }

        // ---- reading what the AI wrote ------------------------------------------
        private val WEAVES = mapOf("stripes" to Weave.STRIPES, "striped" to Weave.STRIPES, "bands" to Weave.STRIPES, "checks" to Weave.CHECKS, "checker" to Weave.CHECKS, "checkered" to Weave.CHECKS, "tiles" to Weave.CHECKS,
            "dots" to Weave.DOTS, "polka" to Weave.DOTS, "bricks" to Weave.BRICKS, "brick" to Weave.BRICKS, "stone" to Weave.SPOTS, "scales" to Weave.SCALES, "shingles" to Weave.SCALES, "feathers" to Weave.SCALES,
            "planks" to Weave.PLANKS, "wood" to Weave.PLANKS, "spots" to Weave.SPOTS, "noise" to Weave.SPOTS, "patches" to Weave.SPOTS, "rust" to Weave.SPOTS, "none" to Weave.NONE, "plain" to Weave.NONE)
        private val STEP = floatArrayOf(1f, 0.4f, 0.5f, 0.35f, 0.5f, 0.2f, 0.3f, 0.4f)
        private val STYLE = listOf("color", "colour", "color2", "material", "metal", "metallic", "glow", "emissive", "pattern", "patternSize", "move")

        private class Reader(val path: String, val diag: Diagnostics, val real: Boolean = false, val unit: Float = 1f) {
            val paints = ArrayList<Paint>(); private val known = HashMap<String, Int>()

            private fun paint(style: Map<String, JV>): Int = known.getOrPut(JV.Obj(LinkedHashMap(style.toSortedMap())).toJson(false)) {
                if (paints.size >= MAX_PAINTS) { diag.warn(path, "many_paints", "More than $MAX_PAINTS different colours - the rest use the last one."); return@getOrPut MAX_PAINTS - 1 }
                val mo = style["material"].obj(); fun of(k: String) = style[k] ?: mo?.get(k)
                val base = if (style["material"] == null) Materials3D.find("paint")!! else Materials3D.parse(style["material"], "$path.material", diag).let { if (it.textured || it.texRef != null) it.untextured() else it }
                fun col(k: String) = of(k).str()?.let { c -> Colors.parse(c) ?: run { diag.warn("$path.$k", "bad_color", "Unknown colour '$c'."); null } }
                val c1 = col("color") ?: col("colour"); val c2 = col("color2"); val word = of("pattern").str()?.trim()?.lowercase()
                val weave = word?.let { WEAVES[it] ?: run { diag.warn("$path.pattern", "unknown_pattern", "Unknown pattern '$it'.", "stripes|checks|dots|bricks|scales|planks|spots"); null } } ?: when (base.pattern.name) {
                    "NONE", "METAL", "FLAKES", "FABRIC", "SKIN", "WATER", "WINLIT", "FACADE", "SNOW" -> Weave.NONE
                    "BRICK" -> Weave.BRICKS; "SHINGLES" -> Weave.SCALES; "PLANKS" -> Weave.PLANKS; "CHECKER", "TILES" -> Weave.CHECKS; else -> Weave.SPOTS
                }
                val gv = of("glow") ?: of("emissive"); val lamp = base.emissiveStrength > 0f && base.emissive != 0
                val a = LivingScene.linear(c1 ?: if (lamp) base.emissive else base.color); val plain = base.pattern.name == "NONE" || c1 != null
                val glow = when { gv is JV.Num -> gv.v.toFloat(); gv is JV.Bool -> if (gv.v) 1f else 0f; gv is JV.Str -> if (gv.v.trim().lowercase() in setOf("", "no", "none", "off", "false")) 0f else 1f; else -> if (lamp) 1f else 0f }.coerceIn(0f, 3f)
                val m = of("metal") ?: of("metallic"); val metal = m.bool() ?: m.num()?.let { it > 0.5 } ?: (base.metal > 0.5f)
                val move = of("move").str()?.let { LivingFx.move(it) ?: run { if (it.trim().lowercase() !in setOf("", "none", "no", "false")) diag.warn("$path.move", "unknown_move", "Unknown move '$it'.", "fire|flicker|pulse|blink|rainbow|flow"); null } } ?: Move.NONE
                paints += Paint(a, if (c2 != null) LivingScene.linear(c2) else if (plain) FloatArray(3) { a[it] * 0.45f } else LivingScene.linear(base.color2), metal, if (glow == 0f && move != Move.NONE && move != Move.FLOW) 1f else glow,
                    gv.str()?.lowercase()?.contains("night") == true, weave, (of("patternSize").num()?.toFloat() ?: STEP[weave.ordinal]).coerceIn(0.02f, 20f), move)
                paints.size - 1
            }

            // the paint's index travels through the 3D engine's parser as a colour
            fun mark(i: Int) = JV.Str("#0000%02x".format(i))

            private fun look(style: Map<String, JV>): JV = if (real) real(style) else mark(paint(style))

            // the same colours and patterns as a material of the 3D engine
            private fun real(style: Map<String, JV>): JV {
                val mo = style["material"].obj(); fun of(k: String) = style[k] ?: mo?.get(k)
                val out = LinkedHashMap<String, JV>(); mo?.map?.let { out.putAll(it) }; style["material"].str()?.let { out["material"] = JV.Str(it) }
                (of("color") ?: of("colour"))?.let { out["color"] = it }; of("color2")?.let { out["color2"] = it }
                val weave = of("pattern").str()?.trim()?.lowercase()?.let { WEAVES[it] }
                // stripes, dots and spots do not exist there: plain colour
                val (name, one) = when (weave) { Weave.BRICKS -> "brick" to 0.22f; Weave.SCALES -> "shingles" to 0.28f; Weave.PLANKS -> "planks" to 0.16f; Weave.CHECKS -> "checker" to 1f; else -> null to 1f }
                if (name != null) { out["material"] = JV.Str(name); out["scale"] = JV.Num(((of("patternSize").num()?.toFloat() ?: STEP[weave!!.ordinal]) / one * unit).toDouble()) }
                (of("metal") ?: of("metallic"))?.let { m -> val v = if (m is JV.Bool) (if (m.v) 1.0 else 0.0) else m.num() ?: 0.0; out["metal"] = JV.Num(v); if (v > 0.5 && out["rough"] == null) out["rough"] = JV.Num(0.3) }
                when (val g = of("glow") ?: of("emissive")) {
                    is JV.Num -> { out.remove("glow"); if (g.v > 0) out["emissive"] = JV.Num(g.v.coerceAtMost(3.0) * 3) }
                    is JV.Bool -> { out.remove("glow"); out["emissive"] = g }
                    is JV.Str -> { out.remove("glow"); out["emissive"] = JV.Bool(g.v.trim().lowercase() !in setOf("", "no", "none", "off", "false")) }
                    else -> {}
                }
                for (k in listOf("pattern", "patternSize", "metallic", "colour", "move")) out.remove(k)
                return if (out.isEmpty()) JV.Str("paint") else JV.Obj(out)
            }

            fun part(o: JV.Obj, above: Map<String, JV>): JV.Obj? {
                val style = LinkedHashMap(above); for (k in STYLE) o[k]?.let { if (it != JV.Null) { if (k == "material") { style.remove("color"); style.remove("color2"); style.remove("pattern") }; style[k] = it } }
                // own keys win over the material that came with them
                for (k in STYLE) if (k != "material") o[k]?.let { style[k] = it }
                // a glowing part called "fire breath" burns without being told
                if (LivingFx.fireWord(o["name"].str())) burning++
                if (burning > 0 && style["move"] == null && (style["glow"] ?: style["emissive"]) != null) style["move"] = JV.Str("fire")
                try { return shaped(o, style) } finally { if (LivingFx.fireWord(o["name"].str())) burning-- }
            }
            private var burning = 0
            val flames = ArrayList<Flame>(); private val inside = ArrayList<(Vec3) -> Vec3>()
            private fun flame(o: JV.Obj, style: Map<String, JV>) {
                fun out(p: Vec3) = inside.asReversed().fold(p) { q, f -> f(q) }
                val l = o["size"].arr()?.list?.mapNotNull { it.num()?.toFloat() }; val w = (l?.getOrNull(0) ?: o["size"].num()?.toFloat() ?: 0.4f).coerceIn(0.01f, 50f)
                val pos = Scene3DParser.vec3(o["pos"]) ?: Vec3.ZERO; val a = Scene3DParser.vec3(o["a"]) ?: pos; val b = Scene3DParser.vec3(o["b"] ?: o["to"]) ?: (a + Vec3(0f, l?.getOrNull(1) ?: (w * 1.4f), 0f))
                if ((b - a).length() > 1e-3f) flames += Flame(out(a), out(b), w, style["color"].str()?.let { Colors.parse(it) }?.let { LivingScene.linear(it) })
            }
            private fun shaped(o: JV.Obj, style: LinkedHashMap<String, JV>): JV.Obj? {
                if (!real && LivingFx.fireWord((o["shape"] ?: o["type"]).str())) { flame(o, style); return null }
                val out = LinkedHashMap<String, JV>(); for ((k, v) in o.map) if (k !in STYLE) out[k] = v
                val kids = (o["children"] ?: o["parts"]).arr()?.list
                if (kids != null) {
                    out.remove("parts"); out["op"] = o["op"] ?: JV.Str("union"); if (o["k"] == null) o["blend"]?.let { out["k"] = it }
                    val at = Scene3DParser.vec3(o["pos"]) ?: Vec3.ZERO; val turn = Scene3DParser.rotation(o, at); val big = o["scale"].num()?.toFloat() ?: 1f; inside += { v -> turn.rotate(v * big) + at }
                    out["children"] = JV.Arr(kids.mapNotNull { k -> k.obj()?.let { part(it, style) } }.toMutableList()); inside.removeAt(inside.size - 1)
                } else {
                    val word = (o["shape"] ?: o["type"]).str(); if (word == null) { diag.warn(path, "no_shape", "A part has no \"shape\" - skipped."); return null }
                    val e = Registry.find("primitive", word)?.name
                    if (e == "plane") { diag.warn(path, "no_plane", "The ground is already there - 'plane' skipped."); return null }
                    size(o, e, out); if (e != "capsule") along(o, e, out)
                }
                out["material"] = look(style)
                var r = JV.Obj(out)
                // mirror and ring work around the middle of the whole object, where the AI thinks of them
                o["mirror"]?.let { m -> if (m is JV.Str) { r.map.remove("mirror"); r = JV.Obj(linkedMapOf("op" to JV.Str("union"), "mirror" to m, "material" to look(style), "children" to JV.Arr(mutableListOf(r)))) } }
                val axis = when (o["ring"].obj()?.get("axis").str()?.lowercase()) { "x" -> 0; "z" -> 2; else -> 1 }
                (o["ring"].num() ?: o["ring"].obj()?.get("count").num())?.toInt()?.coerceIn(1, 36)?.let { n ->
                    r.map.remove("ring"); val one = r
                    r = JV.Obj(linkedMapOf("op" to JV.Str("union"), "material" to look(style), "children" to JV.Arr(MutableList(n) { i ->
                        JV.Obj(linkedMapOf("op" to JV.Str("union"), "rot" to JV.Arr(MutableList(3) { a -> JV.Num(if (a == axis) 360.0 * i / n else 0.0) }), "material" to look(style), "children" to JV.Arr(mutableListOf(one)))) })))
                }
                return r
            }

            // "a" and "b" instead of pos and rot: a long part from one point to another (models are bad at angles)
            private fun along(o: JV.Obj, shape: String?, out: LinkedHashMap<String, JV>) {
                val a = Scene3DParser.vec3(o["a"]) ?: return; val b = Scene3DParser.vec3(o["b"]) ?: return; val v = b - a; val len = v.length(); if (len < 1e-4f) return
                val d = v / len; val mid = (a + b) * 0.5f; fun n(x: Float) = JV.Num(x.toDouble())
                // smallest turn that brings "up" onto the direction, so a flat part keeps facing the viewer
                val m = (if (d.y < -0.9999f) Quat.axisAngle(Vec3(0f, 0f, 1f), 180f) else Quat(d.z, 0f, -d.x, 1 + d.y).normalized()).toMat4().m
                fun deg(x: Double) = JV.Num(Math.toDegrees(x))
                out["rot"] = JV.Arr(mutableListOf(deg(kotlin.math.asin((-m[9]).coerceIn(-1f, 1f).toDouble())), deg(kotlin.math.atan2(m[8].toDouble(), m[10].toDouble())), deg(kotlin.math.atan2(m[1].toDouble(), m[5].toDouble()))))
                val foot = if (shape == "pyramid") a else mid; out["pos"] = JV.Arr(mutableListOf(n(foot.x), n(foot.y), n(foot.z))); out["h"] = n(len)
                val s = out["size"].arr()?.list; val r = (o["r"] ?: o["radius"]).num()?.let { it * 2 }
                out["size"] = JV.Arr(mutableListOf(s?.getOrNull(0) ?: JV.Num(r ?: 0.2), n(len), s?.getOrNull(2) ?: JV.Num(r ?: 0.2)))
                out.remove("a"); out.remove("b"); out.remove("rotation")
            }

            // "size" for every shape: a number, [w,h] or [w,h,d]
            private fun size(o: JV.Obj, shape: String?, out: LinkedHashMap<String, JV>) {
                val l = o["size"].arr()?.list?.mapNotNull { it.num() } ?: o["size"].num()?.let { listOf(it, it, it) } ?: return
                if (l.isEmpty()) return
                val w = l[0]; val h = l.getOrElse(1) { w }; val d = l.getOrElse(2) { w }; fun put(k: String, vararg also: String, v: Double) { if (o[k] == null && also.none { o[it] != null }) out[k] = JV.Num(v) }
                out["size"] = JV.Arr(mutableListOf(JV.Num(w), JV.Num(h), JV.Num(d)))
                when (shape) {
                    "cone" -> { put("h", "height", v = h); put("r1", "bottom", "r", "radius", v = w / 2) }
                    "pyramid" -> { put("h", "height", v = h); put("base", v = w) }
                    "capsule" -> if (o["a"] == null) { put("h", "height", v = max(h, w)); put("r", "radius", v = min(w, h) / 2) } else put("r", "radius", v = max(0.005, w / 2))
                    "torus" -> { val r = min(h, w / 2) / 2; put("r", "minor", v = r); put("R", "major", v = w / 2 - r) }
                    "extrude" -> put("depth", v = d)
                }
            }
        }

        class Built(val made: Made, val low: Float, val mid: Vec3)      // low = its underside, mid = its middle, both from the AI's own zero point

        private fun root(r: Reader, o: JV.Obj): JV.Obj? = r.part(JV.Obj(LinkedHashMap(o.map).apply {
                for (k in listOf("pos", "position", "at", "rot", "rotation", "size", "scale", "shape", "type", "height")) remove(k)
                if (this["parts"] == null && this["children"] == null) { put("parts", JV.Arr(mutableListOf(JV.Obj(LinkedHashMap(o.map).apply { for (k in listOf("pos", "rot", "name", "mirror", "ring")) remove(k) })))) }
            }), emptyMap())

        /** want = wanted height in metres, or null to take the AI's sizes as they are. */
        fun read(o: JV.Obj, path: String, diag: Diagnostics, want: Float?): Built? {
            val r = Reader(path, diag); val root = root(r, o) ?: return null
            val mats = MaterialTable(); r.paints.indices.forEach { mats.id(Materials3D.parse(r.mark(it), path, diag)) }
            val kids = root["children"].arr()?.list ?: return null
            // too complicated: leave out the last parts
            var sdf: Sdf? = null
            while (kids.isNotEmpty()) {
                sdf = Scene3DParser.shapeOrCsg(root, path, diag, mats, 0f, 0); val n = sdf?.countNodes() ?: 0; if (n <= MAX_NODES) break
                diag.warn(path, "too_complex", "Object has $n pieces, more than $MAX_NODES - its last part was left out."); kids.removeAt(kids.size - 1); sdf = null
            }
            val s = sdf ?: run { diag.warn(path, "no_parts", "'make' needs \"parts\":[{\"shape\":\"box\",\"size\":[1,1,1],\"pos\":[0,0.5,0]},...] - skipped."); return null }
            val (b, low) = tight(s) ?: (null to 0f); if (b == null || !b.isFinite()) { diag.warn(path, "empty_object", "The object has no visible surface - skipped."); return null }
            val k = (if (want != null) want / (b.max.y - low) else 1f).coerceIn(1e-3f, 1e3f); val c = b.center
            return Built(scaled(s, c, b.half, k, r.paints, r.flames), low * k, c * k)
        }

        /** The same design for the 3D engine, standing on y = 0, with that engine's materials. */
        fun solid(o: JV.Obj, path: String, diag: Diagnostics, mats: MaterialTable, snow: Float): Sdf? {
            fun build(d: Diagnostics, m: MaterialTable, unit: Float) = root(Reader(path, d, true, unit), o)?.let { Scene3DParser.shapeOrCsg(it, path, d, m, snow, 0) }
            val s = build(Diagnostics(), MaterialTable(), 1f) ?: return build(diag, mats, 1f)
            val (b, low) = tight(s) ?: run { diag.warn(path, "empty_object", "The object has no visible surface - skipped."); return null }
            val k = ((o["height"].num()?.toFloat()?.let { it / (b.max.y - low) } ?: 1f) * (o["scale"].num()?.toFloat() ?: 1f)).coerceIn(1e-3f, 1e3f)
            // once more with the size known: patterns are measured in the world
            return Sdf.Xform(build(diag, mats, k) ?: return null, Vec3(0f, -low * k, 0f), Quat.IDENTITY, k)
        }

        /** Every part of it gives light. */
        fun allGlow(o: JV.Obj, above: Boolean = false): Boolean { val g = o["glow"] ?: o["emissive"]; val on = if (g == null) above else g.num()?.let { it > 0 } ?: g.bool() ?: true; return (o["parts"] ?: o["children"]).arr()?.list?.all { p -> p.obj()?.let { allGlow(it, on) } ?: true } ?: on }

        fun scaled(s: Sdf, c: Vec3, half: Vec3, k: Float, paints: List<Paint>, flames: List<Flame>) =
            Made(Sdf.Xform(s, c * -k, Quat.IDENTITY, k), half * k, paints.map { Paint(it.a, it.b, it.metal, it.glow, it.night, it.weave, it.scale * k, it.move) }, flames.map { Flame((it.a - c) * k, (it.b - c) * k, it.w * k, it.rgb) })

        // the real size: bounding boxes of turned, blended and cut parts are too big
        private fun tight(s: Sdf): Pair<baby.bot.draw.three.Aabb, Float>? {
            val b = s.bounds().grow(0.001f); if (!b.isFinite()) return null
            val f = SdfCpu.compile(s); val m = SdfMat(); val n = 18; val st = (b.max - b.min) * (1f / n); val r = st.length() * 0.5f
            var lo = Vec3.all(1e9f); var hi = Vec3.all(-1e9f); var low = 1e9f
            for (k in 0 until n) for (j in 0 until n) for (i in 0 until n) {
                val p = Vec3(b.min.x + (i + 0.5f) * st.x, b.min.y + (j + 0.5f) * st.y, b.min.z + (k + 0.5f) * st.z); val d = f.at(p.x, p.y, p.z, m)
                if (d < r) { lo = lo.min(p - st * 0.5f); hi = hi.max(p + st * 0.5f); low = min(low, p.y - st.y * 0.5f * min(1f, (r - d) / r)) }
            }
            return if (hi.x < lo.x) null else baby.bot.draw.three.Aabb(lo.max(b.min), hi.min(b.max)).grow(0.004f) to max(low, b.min.y)
        }
    }
}
