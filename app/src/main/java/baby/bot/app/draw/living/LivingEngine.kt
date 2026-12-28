package baby.bot.draw.living

import baby.bot.draw.three.SdfMat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Living drawings - palette cycling, grown up.
//
//   stamp()          ONCE: every pixel gets one number that says
//                    WHAT it is (which bit of sky, which way this bit of
//                    the ball faces, where in the wave it sits)
//   lightColours()   only when the sun moves: colours for sky, ground, things
//   movingColours()  every frame: colours for water, foam and stars
//
// The numbers never change. Showing a frame is one table lookup per
// pixel, so movement, light and shadows cost the same at any size.
// Pure Kotlin, no Android. One instance per thread.
// ============================================================

// k = numbers per screen pixel each way: w and h are already multiplied by it
// boss = the engine this one helps with the light (same scene and size): they share what LivingFx remembers
class LivingEngine(val scene: LivingScene, val w: Int, val h: Int, internal val k: Int = 2, boss: LivingEngine? = null) {

    internal class Block(val at: Int, val n: Int, val faces: Int, val mats: Int)

    internal val camY = 1.6f
    internal val camZ = -5.5f
    // tall pictures get a lower horizon, or they are mostly empty ground
    internal val shore = 5.2f
    // every shape shows the same width as the small one in the chat (full screen on a foldable once showed half of it);
    // only on tall narrow phones the sides are cut a little, or everything would be tiny
    internal val f = zoom(w, h)
    internal val hz = horizon(w, h) * h

    // ---- colour list layout: must fit in LIST (262,144) -----------------------
    internal val skyU = 192; internal val skyV = 80; private val skyC = 3
    internal val starU = 8; internal val starV = 8; internal val starP = 4
    internal val gndU = 256; internal val gndV = 144
    internal val watA = 24; internal val watB = 24; internal val watD = 4; internal val watX = 6
    internal val foamD = 128; internal val foamK = 6
    internal val dist = floatArrayOf(7f, 12f, 24f, 70f)

    internal val oSky = 0
    internal val oGnd = oSky + skyU * skyV * skyC
    private val oThings = oGnd + gndU * gndV * 2
    internal val hilU = 20; internal val hilV = 14; internal val hilH = 6          // slope left-right, slope up, height: 3 ridges x 2 materials
    internal val treU = 16; internal val treV = 10; internal val treD = 6          // same, x 4 distances x trunk/leaf x 2 shades
    private val hillN = if (scene.hills == Hills.NONE) 0 else 3 * 2 * hilH * hilU * hilV
    private val treeN = if (scene.trees.isEmpty()) 0 else treD * 2 * 2 * treU * treV
    internal val blocks: List<Block>
    internal val oHill: Int
    internal val oTree: Int
    internal val oStar: Int
    internal val oWater: Int
    internal val oFoam: Int
    val total: Int
    val movingFrom: Int get() = oStar
    /** Does anything change by itself right now (waves, twinkling stars)? If not, the last frame can stay. */
    val moving: Boolean get() = scene.water || night > 0f || fx != null

    // direction from each ball to the camera, plus right / up: the ball's own compass
    internal val axes = scene.things.map { t ->
        var x = -t.x; var y = camY - t.y; var z = camZ - t.z; val l = sqrt(x * x + y * y + z * z); x /= l; y /= l; z /= l
        val k = sqrt(x * x + z * z); val rx = -z / k; val rz = x / k
        val ux = y * rz; val uy = z * rx - x * rz; val uz = -y * rx; val s = if (uy < 0) -1f else 1f   // square to both, pointing up
        floatArrayOf(x, y, z, rx, 0f, rz, ux * s, uy * s, uz * s)
    }

    /** Visible surface of the things the AI made itself (null = a ready-made thing). */
    internal val skins: List<Skin?>

    init {
        val fixed = oThings + hillN + treeN + starU * starV * starP + watA * watB * watD * watX + foamD * foamK
        val each = min(16384, (LIST - fixed) / max(1, scene.things.size)); val made = scene.things.count { it.made != null }
        val most = if (made == 0) 0 else min(40000, (LIST - fixed - each * (scene.things.size - made)) / made)
        skins = scene.things.mapIndexed { i, t -> t.made?.skin(t, camY, camZ, axes[i], most) }
        var at = oThings
        blocks = scene.things.mapIndexed { i, t -> skins[i]?.let { s -> return@mapIndexed Block(at, s.count, 1, 1).also { at += s.count } }
            // ball, rock: n x n directions. others: faces x n x n places x materials
            // (2 grain shades, + dark and lit window; a ruin also shows 2 inner walls)
            val round = t.shape == Shape.BALL || t.shape == Shape.ROCK; val faces = if (t.pattern == Pattern.RUIN) 5 else 3; val mats = if (t.pattern >= Pattern.BUILDING) 4 else 2
            val n = if (round) floor(sqrt(each.toFloat())).toInt() else floor(sqrt(each / (faces * mats).toFloat())).toInt().coerceAtMost(44)
            Block(at, n, faces, mats).also { at += if (round) n * n else faces * mats * n * n }
        }
        oHill = at; at += hillN
        oTree = at; at += treeN
        oStar = at; at += starU * starV * starP
        oWater = at; at += watA * watB * watD * watX
        oFoam = at; at += foamD * foamK
        total = at
        check(total <= LIST) { "colour list too big: $total" }
    }

    /** Fire, fireworks, rain, blinking paints...: only in scenes that have them. */
    internal val fx: LivingFx? = if (boss != null) boss.fx else if (scene.live) LivingFx(scene, this) else null

    // ---- small maths ---------------------------------------------------
    internal fun ss(a: Float, b: Float, x0: Float): Float { val x = ((x0 - a) / (b - a)).coerceIn(0f, 1f); return x * x * (3 - 2 * x) }
    private fun fr(x: Float) = x - floor(x)
    internal fun hash(x: Int, y: Int): Float {
        var k = x * 374761393 + y * 668265263 + scene.seed * 1442695041
        k = (k xor (k ushr 13)) * 1274126177
        return ((k xor (k ushr 16)) ushr 8) / 16777216f
    }
    internal fun noise(x: Float, y: Float): Float {
        val i = floor(x).toInt(); val j = floor(y).toInt()
        var u = x - i; var v = y - j; u = u * u * (3 - 2 * u); v = v * v * (3 - 2 * v)
        val a = hash(i, j); val b = hash(i + 1, j); val c = hash(i, j + 1); val d = hash(i + 1, j + 1)
        return a + (b - a) * u + (c - a) * v + (a - b - c + d) * u * v
    }
    private fun fbm(x0: Float, y0: Float, n: Int): Float {
        var x = x0; var y = y0; var s = 0f; var a = 0.5f
        repeat(n) { s += a * noise(x, y); x = x * 2.03f + 17; y = y * 2.03f + 9; a *= 0.5f }
        return s
    }
    private fun ridged(x0: Float, y0: Float, n: Int): Float {
        var x = x0; var y = y0; var s = 0f; var a = 0.5f
        repeat(n) { s += a * (1 - abs(2 * noise(x, y) - 1)); x = x * 2.03f + 17; y = y * 2.03f + 9; a *= 0.5f }
        return s
    }
    // skyline of ridge l (0 = nearest), as height above the horizon per metre of distance
    private fun skyline(l: Int, dx: Float): Float = if (scene.hills == Hills.MOUNTAINS) MA[l] * max(0.12f, ridged(dx * MF[l] + l * 37, l * 5.3f, 5) * 2.1f - 0.75f)
        else HA[l] * (0.35f + 1.1f * fbm(dx * HF[l] + l * 37, l * 5.3f, 2))
    private fun relief(l: Int, x: Float, y: Float) = if (scene.hills == Hills.MOUNTAINS) ridged(x * 7 + l * 11, y * 9, 4) else fbm(x * 9 + l * 11, y * 16, 3)
    internal fun ign(x: Float, y: Float) = fr(52.9829189f * fr(0.06711056f * x + 0.00583715f * y))
    internal fun cell(v: Float, n: Int, d: Float) = floor(v * n + d - 0.5f).toInt().coerceIn(0, n - 1)

    // ---- one thing against one ray (analytic, no marching) ----------------
    private class Hit { var t = 0f; var face = 0; var x = 0f; var y = 0f; var z = 0f; val m = SdfMat(); val n = FloatArray(3) }   // face + hit point in the thing's own space

    private fun hit(o: Thing, px: Float, py: Float, pz: Float, dx: Float, dy: Float, dz: Float, out: Hit, full: Boolean = false): Boolean {
        val ox = px - o.x; val oy = py - o.y; val oz = pz - o.z
        // quick miss: bounding ball
        val b0 = ox * dx + oy * dy + oz * dz; val c0 = ox * ox + oy * oy + oz * oz; val a0 = dx * dx + dy * dy + dz * dz
        if (b0 * b0 - a0 * (c0 - o.reach * o.reach) < 0f) return false
        val lx = ox * o.cy - oz * o.sy; val lz = ox * o.sy + oz * o.cy
        val ex = dx * o.cy - dz * o.sy; val ez = dx * o.sy + dz * o.cy
        when (o.shape) {
            Shape.BALL -> {
                val q = b0 * b0 - a0 * (c0 - o.hw * o.hw); if (q < 0f) return false
                val t = (-b0 - sqrt(q)) / a0; if (t < 1e-3f) return false
                out.t = t; out.face = 0
            }
            Shape.BOX -> {
                var t0 = -1e9f; var t1 = 1e9f; var face = 0; var back = 0
                for (i in 0 until 3) {
                    val p = if (i == 0) lx else if (i == 1) oy else lz
                    var d = if (i == 0) ex else if (i == 1) dy else ez; if (abs(d) < 1e-7f) d = 1e-7f
                    val hs = if (i == 0) o.hw else if (i == 1) o.hh else o.hd
                    val a = (-hs - p) / d; val b = (hs - p) / d
                    if (min(a, b) > t0) { t0 = min(a, b); face = i }
                    if (max(a, b) < t1) { t1 = max(a, b); back = i }
                }
                if (t1 <= t0) return false
                if (o.pattern == Pattern.RUIN) {
                    // hollow: through a gap in the near wall the ray goes on to the far one
                    if (t0 >= 1e-3f && !(if (full) gap(o, face, lx + ex * t0, oy + dy * t0, lz + ez * t0) else gapFast(o, face, lx + ex * t0, oy + dy * t0, lz + ez * t0))) { out.t = t0; out.face = face }
                    else if (t1 >= 1e-3f && !(if (full) gap(o, back, lx + ex * t1, oy + dy * t1, lz + ez * t1) else gapFast(o, back, lx + ex * t1, oy + dy * t1, lz + ez * t1))) { out.t = t1; out.face = if (back == 0) 3 else 4 }
                    else return false
                } else { if (t0 < 1e-3f) return false; out.t = t0; out.face = face }
            }
            Shape.ROCK -> {
                // in units of its half sizes it is a ball with bumps. Shadows use the plain ball.
                val qx = lx / o.hw; val qy = oy / o.hh; val qz = lz / o.hd; val vx = ex / o.hw; val vy = dy / o.hh; val vz = ez / o.hd
                val a = vx * vx + vy * vy + vz * vz; val b = qx * vx + qy * vy + qz * vz; val r = if (full) 1.4f else 0.95f; val q = b * b - a * (qx * qx + qy * qy + qz * qz - r * r)
                if (q < 0f) return false
                var t = (-b - sqrt(q)) / a; out.face = 0
                if (!full) { if (t < 1e-3f) return false; out.t = t; return true }
                val end = (-b + sqrt(q)) / a; val step = 0.6f / sqrt(a); val s = grain(o); val sx = o.x * 3 + 40; val sy = o.z * 3 + 40; var i = 0; t = max(t, 1e-3f)
                while (true) {
                    if (t > end || i++ >= 72) return false
                    val g = bumps(o, qx + vx * t, qy + vy * t, qz + vz * t, s, sx, sy); if (g < 0.004f) break; t += g * step
                }
                val x = qx + vx * t; val y = qy + vy * t; val z = qz + vz * t; val e = 0.02f; val g = bumps(o, x, y, z, s, sx, sy)
                val nx = (bumps(o, x + e, y, z, s, sx, sy) - g) / o.hw; val ny = (bumps(o, x, y + e, z, s, sx, sy) - g) / o.hh; val nz = (bumps(o, x, y, z + e, s, sx, sy) - g) / o.hd
                val l = 1 / max(1e-6f, sqrt(nx * nx + ny * ny + nz * nz))
                out.t = t; out.x = (nx * o.cy + nz * o.sy) * l; out.y = ny * l; out.z = (-nx * o.sy + nz * o.cy) * l     // a rock gives its direction, not its place
                return true
            }
            Shape.MADE -> { out.t = o.made!!.hit(lx, oy, -lz, ex, dy, -ez, out.m); if (out.t < 0f) return false; out.face = 0 }
            Shape.CYLINDER, Shape.CONE -> {
                var best = 1e9f; var face = 0
                val cone = o.shape == Shape.CONE
                val k = if (cone) o.hw / (2 * o.hh) else 0f           // radius lost per metre up
                val r0 = if (cone) (o.hh - oy) * k else o.hw; val rd = -dy * k
                val a = ex * ex + ez * ez - rd * rd; val b = lx * ex + lz * ez - r0 * rd; val c = lx * lx + lz * lz - r0 * r0
                val q = b * b - a * c
                if (q >= 0f && abs(a) > 1e-9f) for (s in 0..1) {
                    val t = (-b + (if (s == 0) -1 else 1) * sqrt(q)) / a; val y = oy + dy * t
                    if (t > 1e-3f && t < best && abs(y) <= o.hh) { best = t; face = 0 }
                }
                if (abs(dy) > 1e-7f) for (s in 0..1) {
                    if (cone && s == 0) continue
                    val t = ((if (s == 0) o.hh else -o.hh) - oy) / dy; val x = lx + ex * t; val z = lz + ez * t
                    if (t > 1e-3f && t < best && x * x + z * z <= o.hw * o.hw) { best = t; face = 1 }
                }
                if (best > 1e8f) return false
                out.t = best; out.face = face
            }
        }
        out.x = lx + ex * out.t; out.y = oy + dy * out.t; out.z = lz + ez * out.t
        return true
    }

    private fun n3(x: Float, y: Float, z: Float, s: Float, a: Float, b: Float) = (noise(x * s + a, y * s + b) + noise(y * s + a + 9, z * s + b + 9) + noise(z * s + a + 5, x * s + b + 5)) / 3
    // bumps are measured in metres, so a flat pile gets lumps and not layers
    private fun bumps(o: Thing, x: Float, y: Float, z: Float, s: Float, a: Float, b: Float) = sqrt(x * x + y * y + z * z) - 1 + 0.9f * (n3(x * o.hw, y * o.hh, z * o.hd, s, a, b) - 0.5f) + 0.35f * (n3(x * o.hw, y * o.hh, z * o.hd, s * 2.7f, a, b) - 0.5f)
    private fun grain(o: Thing) = if (o.hh < o.hw * 0.7f) 1.5f / o.hh else 2.2f / o.hw

    // window at this place of a wall: -1 = none, else a random 0..1 that belongs to that window
    private fun window(o: Thing, axis: Int, x: Float, y: Float, z: Float): Float {
        if (axis == 1) return -1f
        val half = if (axis == 0) o.hd else o.hw; val g = if (axis == 0) z else x
        val a = (g / half * 0.5f + 0.5f) * max(2f, floor(half * 2.5f + 0.5f)); val b = (y / o.hh * 0.5f + 0.5f) * max(2f, floor(o.hh * 2 + 0.5f)); val fu = fr(a); val fv = fr(b)
        return if (fu < 0.24f || fu > 0.76f || fv < 0.28f || fv > 0.8f) -1f else hash(floor(a).toInt() + axis * 31 + (o.x * 10).toInt(), floor(b).toInt() + (o.z * 10).toInt())
    }
    // is the wall of a ruin missing here? broken top edge, holes, empty windows
    private fun gap(o: Thing, axis: Int, x: Float, y: Float, z: Float): Boolean {
        if (axis == 1) return true
        val bx = floor(x * 4.537f) / 4.537f; val bz = floor(z * 4.537f) / 4.537f
        val top = 0.34f + 0.8f * noise(bx * 0.55f + o.x * 3.7f + 50, bz * 0.55f + o.z * 2.9f + 50) + 0.2f * (noise(bx * 3 + 70, bz * 3 + 90) - 0.5f)
        if (y / o.hh * 0.5f + 0.5f > top) return true
        val g = if (axis == 0) z else x
        return noise(g * 0.9f + o.x * 5 + axis * 7 + 30, y * 0.9f + o.z + 30) > 0.76f || window(o, axis, x, y, z) > 0.62f
    }

    // the same from a small table: shadows ask this hundreds of thousands of times
    private val gaps = java.util.IdentityHashMap<Thing, BooleanArray>()
    private fun gapFast(o: Thing, axis: Int, x: Float, y: Float, z: Float): Boolean {
        if (axis == 1) return true
        val t = gaps.getOrPut(o) { BooleanArray(4 * GAP * GAP) { q ->
            val a = ((q % GAP + 0.5f) / GAP * 2 - 1); val v = ((q / GAP % GAP + 0.5f) / GAP * 2 - 1) * o.hh; val side = q / (GAP * GAP); val s = if (side % 2 == 0) -1f else 1f
            if (side < 2) gap(o, 0, s * o.hw, v, a * o.hd) else gap(o, 2, a * o.hw, v, s * o.hd)
        } }
        val g = if (axis == 0) z / o.hd else x / o.hw; val side = if (axis == 0) (if (x < 0) 0 else 1) else (if (z < 0) 2 else 3)
        return t[(side * GAP + ((y / o.hh * 0.5f + 0.5f) * GAP).toInt().coerceIn(0, GAP - 1)) * GAP + ((g * 0.5f + 0.5f) * GAP).toInt().coerceIn(0, GAP - 1)]
    }

    // ---- STAMP ------------------------------------------------------------
    /** every = only each n-th row (for checks). */
    fun stamp(threads: Int = 4, every: Int = 1): IntArray {
        val map = IntArray(w * h)
        val n = threads.coerceIn(1, 8)
        val ts = (0 until n).map { k -> Thread { val hit = Hit(); val best = Hit(); var y = k * every; while (y < h) { stampRow(map, y, hit, best); y += n * every } }.also { it.start() } }
        ts.forEach { it.join() }
        return map
    }

    private val look = Hit()
    /** How far away is the first solid thing in this direction? */
    internal fun nearest(dx: Float, dy: Float): Float { var t = 1e9f; for (o in scene.things) if (hit(o, 0f, camY, camZ, dx, dy, 1f, look, true) && look.t < t) t = look.t; return t }

    private fun stampRow(map: IntArray, y: Int, hit: Hit, best: Hit) {
        val dy = (hz - y - 0.5f) / f
        for (x in 0 until w) {
            val dx = (x + 0.5f - w / 2f) / f
            val d1 = ign(x.toFloat(), y.toFloat()); val d2 = ign(x + 47.3f, y + 91.7f); val d3 = hash(x, y)
            var which = -1; best.t = if (dy < 0) -camY / dy else 1e9f
            for (i in scene.things.indices) if (hit(scene.things[i], 0f, camY, camZ, dx, dy, 1f, hit, true) && hit.t < best.t) {
                which = i; best.t = hit.t; best.face = hit.face; best.x = hit.x; best.y = hit.y; best.z = hit.z
            }
            var tree = -1
            for (t in scene.trees) { val far = t.z - camZ; if (far < best.t) { val id = treeId(t, dx, dy, d1, d2, d3); if (id >= 0) { tree = id; best.t = far } } }
            val hill = if (tree < 0 && which < 0 && dy >= 0 && scene.hills != Hills.NONE) hillId(dx, dy, d1, d2, d3) else -1
            map[y * w + x] = when {
                tree >= 0 -> tree
                hill >= 0 -> hill
                which >= 0 && scene.things[which].made != null -> madeId(which, best, x, y, dx, dy, d1, d2, d3)
                which >= 0 -> thingId(which, best, dx, dy, d1, d2, d3)
                dy >= 0 -> skyId(x, y, dx, dy, d1, d2, d3)
                else -> groundId(x, y, dx, dy, d1, d2, d3)
            }
        }
    }

    /** A thing the AI made: which paint, which patch, which way does it face? The table knows the number. */
    private fun madeId(i: Int, p: Hit, x: Int, y: Int, dx: Float, dy: Float, d1: Float, d2: Float, d3: Float): Int {
        val o = scene.things[i]; val m = o.made!!; val s = skins[i]!!; val a = axes[i]; val n = p.n; val z = -p.z
        m.fn.at(p.x, p.y, z, p.m); val id = p.m.id.coerceIn(0, m.paints.size - 1); m.normal(p.x, p.y, z, Made.SLOPE * p.t, p.m, n)
        val nz = -n[2]; val wx = n[0] * o.cy + nz * o.sy; val wz = -n[0] * o.sy + nz * o.cy
        val cu = cell((dx - s.x0) * s.su, s.gu, d1); val cv = cell((dy - s.y0) * s.sv, s.gv, d2)
        val nu = cell((wx * a[3] + wz * a[5]) * 0.5f + 0.5f, Made.N, ign(x + 12.7f, y + 33.1f)); val nv = cell((wx * a[6] + n[1] * a[7] + wz * a[8]) * 0.5f + 0.5f, Made.N, ign(x + 71.9f, y + 5.3f))
        return blocks[i].at + s.table[((id * s.gv + cv) * s.gu + cu) * Made.NN + nv * Made.N + nu] + weave(m.paints[id], p.x + m.half.x, p.y + m.half.y, z + m.half.z, n, d3)
    }

    // 1 = first colour, 0 = second (or: no pattern, only one number)
    private fun weave(p: Paint, x: Float, y: Float, z: Float, n: FloatArray, d3: Float): Int {
        if (p.weave == Weave.NONE) return 0
        val ax = abs(n[0]); val ay = abs(n[1]); val az = abs(n[2]); val top = ay > max(ax, az); val side = !top && ax > az
        val u = (if (side) z else x) / p.scale; val v = (if (top) z else y) / p.scale
        return if (when (p.weave) {
            Weave.STRIPES -> fr(v) < 0.5f
            Weave.CHECKS -> fr((floor(u) + floor(v)) * 0.5f) < 0.25f
            Weave.DOTS -> { val a = fr(u) - 0.5f; val b = fr(v) - 0.5f; a * a + b * b > 0.08f }
            Weave.BRICKS -> { val r = v * 2; fr(u + 0.5f * fr(floor(r) * 0.5f) * 2) > 0.05f && fr(r) > 0.1f }
            Weave.SCALES -> { val r = v * 1.6f; val a = fr(u + fr(floor(r) * 0.5f)) - 0.5f; val b = 1 - fr(r); sqrt(a * a * 2.2f + b * b * 0.62f) < 0.74f }
            Weave.PLANKS -> fr(u) > 0.05f && fbm(u * 6f, v * 0.7f + floor(u) * 7, 3) > 0.26f + 0.2f * d3
            else -> fbm(u * 1.6f + 20, v * 1.6f + 20, 4) > 0.36f + 0.16f * d3
        }) 1 else 0
    }

    private fun thingId(i: Int, p: Hit, dx: Float, dy: Float, d1: Float, d2: Float, d3: Float): Int {
        val o = scene.things[i]; val b = blocks[i]; val n = b.n
        if (o.shape == Shape.BALL || o.shape == Shape.ROCK) {
            val rock = o.shape == Shape.ROCK; val a = axes[i]
            val nx = if (rock) p.x else (dx * p.t - o.x) / o.hw; val ny = if (rock) p.y else (camY + dy * p.t - o.y) / o.hw; val nz = if (rock) p.z else (camZ + p.t - o.z) / o.hw
            val u = nx * a[3] + nz * a[5]; val v = nx * a[6] + ny * a[7] + nz * a[8]
            return b.at + cell(v * 0.5f + 0.5f, n, d2) * n + cell(u * 0.5f + 0.5f, n, d1)
        }
        val u: Float; val v: Float; val gx: Float; val gy: Float; val axis = if (p.face < 3) p.face else (p.face - 3) * 2
        if (o.shape == Shape.BOX) {
            u = if (axis == 0) p.z / o.hd else p.x / o.hw; v = if (axis == 1) p.z / o.hd else p.y / o.hh
            gx = if (axis == 0) p.z else p.x; gy = if (axis == 1) p.z else p.y
        } else if (p.face == 1) { u = p.x / o.hw; v = p.z / o.hw; gx = p.x; gy = p.z }
        else { u = (kotlin.math.atan2(p.x, p.z) / PI).toFloat(); v = p.y / o.hh; gx = u * 3f * o.hw; gy = p.y }
        val win = if (o.pattern >= Pattern.BUILDING) window(o, axis, p.x, p.y, p.z) else -1f
        val g = if (win >= 0f) (if (win > 0.5f && o.pattern == Pattern.BUILDING) 3 else 2) else when (o.pattern) {
            Pattern.BUILDING, Pattern.RUIN -> if (fbm(gx * 1.7f + p.face * 9, gy * 0.8f, 4) > 0.26f + 0.3f * d3) 1 else 0       // rain streaks
            Pattern.WOOD -> if (fbm(gx * 2.5f + p.face * 9, gy * 22f, 3) > 0.32f + 0.24f * d3) 1 else 0
            Pattern.STONE -> if (fbm(gx * 6f + p.face * 9, gy * 6f, 4) > 0.30f + 0.32f * d3) 1 else 0
            Pattern.PLAIN -> 1
        }
        return b.at + ((p.face * n + cell(v * 0.5f + 0.5f, n, d2)) * n + cell(u * 0.5f + 0.5f, n, d1)) * b.mats + g
    }

    // number for a hill in front of the sky, or -1
    private fun hillId(dx: Float, dy: Float, d1: Float, d2: Float, d3: Float): Int {
        for (l in 0..2) {
            val top = skyline(l, dx); if (dy >= top) continue
            val rock = scene.hills == Hills.MOUNTAINS; val k = if (rock) 11f else 6f
            val r0 = relief(l, dx, dy); val nx = ((r0 - relief(l, dx + 0.01f, dy)) * k).coerceIn(-0.9f, 0.9f)
            val ny = ((if (rock) 0.4f else 0.62f) + (r0 - relief(l, dx, dy + 0.01f)) * k * 0.6f).coerceIn(0f, 1f)
            val line = if (scene.ground == Ground.SNOW) 0.02f else 0.11f + 0.09f * (r0 - 0.5f)
            val snow = if (rock && l > 0 && dy + 0.03f * (d3 - 0.5f) + 0.03f * (ny - 0.5f) > line) 1 else 0
            return oHill + ((((l * 2 + snow) * hilH + cell(dy / top, hilH, d3)) * hilV + cell(ny, hilV, d2)) * hilU + cell(nx * 0.5f + 0.5f, hilU, d1))
        }
        return -1
    }

    // number for tree t seen through this ray, or -1. Flat cut-outs with a round light on them.
    private fun treeId(t: Tree, dx: Float, dy: Float, d1: Float, d2: Float, d3: Float): Int {
        val far = t.z - camZ; val x = dx * far - t.x; val y = camY + dy * far
        if (y < 0f || y > t.h * 1.12f || abs(x) > t.r * 1.35f) return -1
        val v = y / t.h; val g = fbm(x * 13 + t.x * 5, y * 17 + t.z, 3) * 1.15f; var leaf = 0; var nx: Float; var ny = 0.3f
        when (scene.treeKind) {
            TreeKind.PINE -> {
                val tier = fr(v * 6.5f); val half = t.r * (1.03f - v) * (1.05f - 0.5f * tier) * (0.75f + 0.5f * g)
                if (v > 0.1f && v < 1f && abs(x) < half) { leaf = 1; nx = x / half; ny = 0.65f - 0.6f * tier } else if (v < 0.14f && abs(x) < t.h * 0.022f) nx = x / (t.h * 0.022f) else return -1
            }
            TreeKind.ROUND -> {
                val ry = t.h * 0.34f; val u = x / t.r; val w = (y - t.h * 0.66f) / ry; val q = sqrt(u * u + w * w)
                if (q < 0.72f + 0.42f * fbm(x * 3.4f / t.h * 3 + t.x * 7, y * 3.4f / t.h * 3 + t.z, 3)) { leaf = 1; nx = u * 0.75f + (g - 0.5f) * 0.9f; ny = 0.5f + w * 0.45f + (g - 0.5f) * 0.5f }
                else if (v < 0.5f && abs(x) < t.h * 0.03f) nx = x / (t.h * 0.03f) else return -1
            }
            TreeKind.PALM -> {
                val lean = t.r * 0.35f * (if (hash((t.x * 100).toInt(), 5) > 0.5f) 1 else -1); val cx = x - lean * v * v; val th = t.h * (0.026f - 0.01f * v); nx = 0f
                val qx = x - lean * 0.76f; val qy = y - t.h * 0.87f
                for (i in 0 until 8) {
                    val c = PALM[i * 2] * t.r; val s = qx / c; if (s <= 0f || s >= 1f) continue
                    val yc = t.r * (PALM[i * 2 + 1] * s - 1.15f * s * s); val th2 = t.r * 0.30f * (1 - s) * (0.35f + 0.65f * s.coerceAtMost(0.3f) / 0.3f) * (0.35f + 0.65f * fr(s * 11 + i * 0.37f))
                    if (qy < yc + t.r * 0.015f && qy > yc - th2) { leaf = 1; nx = (if (c > 0) 0.6f else -0.6f) * s; ny = 0.75f - 0.6f * (yc - qy) / max(1e-4f, th2); break }
                }
                if (leaf == 0) { if (v < 0.87f && abs(cx) < th) nx = cx / th else return -1 }
            }
            TreeKind.DEAD -> {
                // bare branches: the nearest of a few tapering lines
                val m = if (hash((t.x * 100).toInt(), 5) > 0.5f) 1f else -1f; val qx = (x * m + t.h * 0.018f * sin(v * 9 + t.x * 7)) / t.h; var near = 1f; nx = 0f
                for (i in 0 until DEAD.size / 6) {
                    val ax = DEAD[i * 6]; val ay = DEAD[i * 6 + 1]; val bx = DEAD[i * 6 + 2] - ax; val by = DEAD[i * 6 + 3] - ay
                    val s = (((qx - ax) * bx + (v - ay) * by) / (bx * bx + by * by)).coerceIn(0f, 1f); val ex = qx - ax - bx * s; val ey = v - ay - by * s
                    val d = sqrt(ex * ex + ey * ey) / (DEAD[i * 6 + 4] + (DEAD[i * 6 + 5] - DEAD[i * 6 + 4]) * s)
                    if (d < near) { near = d; nx = (if (ex * by - ey * bx > 0) d else -d) * m }
                }
                if (near >= 1f) return -1
            }
        }
        val dd = (ln(far / 6f) / ln(6f)).coerceIn(0f, 1f); val shade = if (g > 0.3f + 0.4f * d3) 1 else 0
        return oTree + (((leaf * 2 + shade) * treD + cell(dd, treD, d3)) * treV + cell(ny.coerceIn(0f, 1f), treV, d2)) * treU + cell(nx.coerceIn(-1f, 1f) * 0.5f + 0.5f, treU, d1)
    }

    private fun skyId(x: Int, y: Int, dx: Float, dy: Float, d1: Float, d2: Float, d3: Float): Int {
        val su = (x + 0.5f) / w; val sv = 1 - (y + 0.5f) / hz
        val c = scene.clouds
        val n = if (c <= 0f) 0f else fbm(dx * 3.2f / (dy + 0.22f) + 3 + scene.seed, 1.6f / (dy + 0.22f), 5)
        val cl = if (c <= 0f) 0f else ss(0.66f - 0.44f * c, 0.94f - 0.44f * c, n) * ss(0.02f, 0.2f, dy) * 2
        if (cl < 0.3f && dy > 0.05f && hash(x / k, y / k + 7777) > 0.9991f)
            return oStar + (cell(sv, starV, 0.5f) * starU + cell(su, starU, 0.5f)) * starP + (hash(x / k, y / k) * starP).toInt()
        return oSky + (min(2, floor(cl + d3).toInt()) * skyV + cell(sv, skyV, d2)) * skyU + cell(su, skyU, d1)
    }

    private fun groundId(x: Int, y: Int, dx: Float, dy: Float, d1: Float, d2: Float, d3: Float): Int {
        val t = -camY / dy; val px = t * dx; val pz = camZ + t
        val off = if (!scene.water) -9f else pz - shore - 0.5f * sin(px * 0.45f + 0.6f) - 0.5f * (fbm(px * 0.9f, pz * 0.5f, 3) - 0.45f)
        if (off < -1.1f) {
            val near = 1f / (1f + t * 0.05f)
            val s = when (scene.ground) { Ground.GRASS -> fbm(px * 34 * near, pz * 9 * near, 4); Ground.STONE -> fbm(px * 3, pz * 3, 5); Ground.SNOW -> fbm(px * 1.5f, pz * 1.5f, 3); else -> fbm(px * 7, pz * 7, 4) }
            val g = if (s * 0.7f + hash(x + 5, y + 3) * 0.3f > 0.36f + 0.24f * d3) 1 else 0
            return oGnd + (cell(gv((y + 0.5f - hz) / (h - hz)), gndV, d2) * gndU + cell((x + 0.5f) / w, gndU, d1)) * 2 + g
        }
        if (off < 1.5f) return oFoam + cell((off + 1.1f) / 2.6f, foamD, d1) * foamK + floor((fbm(px * 5, pz * 9, 4) - 0.25f) * 2 * foamK + d2 - 0.5f).toInt().coerceIn(0, foamK - 1)
        val lt = ln(t); val a = fbm(px * 0.35f, lt * 7, 3); val b = fbm(px * 0.8f + 40, lt * 15, 3); val xs = px / sqrt(t)
        val pa = fr((lt * 30 + xs * 1.3f + a * 13) / TAU); val pb = fr((lt * 47 - xs * 3.1f + b * 15) / TAU)
        var d = 0; while (d < 3 && t > dist[d + 1]) d++
        if (d < 3 && (lt - ln(dist[d])) / (ln(dist[d + 1]) - ln(dist[d])) > d3) d++
        return oWater + ((d * watX + cell((x + 0.5f) / w, watX, d1)) * watB + floor(pb * watB + d2).toInt() % watB) * watA + floor(pa * watA + d1).toInt() % watA
    }
    // more ground cells near the horizon, where a pixel covers more ground
    private fun gv(v: Float) = sqrt(v.coerceIn(0f, 1f))
    private fun gvInv(v: Float) = v * v

    // ---- light -------------------------------------------------------------
    private val sun = FloatArray(3); private val li = FloatArray(3); private val key = FloatArray(3)
    private val zen = FloatArray(3); private val hor = FloatArray(3); private val amb = FloatArray(3)
    private val hillAvg = FloatArray(3)
    internal var day = 1f; private set
    private var night = 0f
    private val sk = FloatArray(3); private val tmp = Hit()
    private val lamps = skins.flatMap { it?.lamps ?: emptyList() }.filter { it.move == Move.NONE }

    fun setSun(side: Float, height: Float) {
        val s = sin(height); val c = cos(height)
        sun[0] = sin(side) * c; sun[1] = s; sun[2] = cos(side) * c
        day = ss(0.03f, 0.42f, s); night = 1 - ss(-0.2f, 0.06f, s); val dusk = max(0f, 1 - day - night)
        for (i in 0..2) {
            zen[i] = ZD[i] * day + ZK[i] * dusk + ZN[i] * night
            hor[i] = HD[i] * day + HK[i] * dusk + HN[i] * night
            amb[i] = AD[i] * day + AK[i] * dusk + AN[i] * night
        }
        val up = s > -0.03f; val pw = if (up) ss(-0.03f, 0.12f, s) else 0.16f * (1 - ss(-0.2f, -0.03f, s))
        if (up) { sun.copyInto(li); key[0] = 2.5f * pw; key[1] = (1.15f + 1.2f * day) * pw; key[2] = (0.45f + 1.65f * day) * pw }
        else { li[0] = -0.451f; li[1] = 0.702f; li[2] = -0.551f; key[0] = pw; key[1] = 1.3f * pw; key[2] = 2f * pw }
    }

    private fun sky(x: Float, y: Float, z: Float) {
        val q = 1 - y.coerceIn(0f, 1f); val g = q * q * q * q * sqrt(q)
        val c = (x * sun[0] + y * sun[1] + z * sun[2]).coerceIn(0f, 1f)
        val vis = ss(-0.16f, 0.04f, sun[1])
        // c^10, c^90 and c^900 without pow: this runs thousands of times per frame
        val e = if (c > 0.5f && vis > 0f) { val lc = ln(c); (exp(lc * 10) * 0.35f + exp(lc * 900) * 14 + exp(lc * 90) * 0.7f) * vis } else 0f
        sk[0] = zen[0] + (hor[0] - zen[0]) * g + e
        sk[1] = zen[1] + (hor[1] - zen[1]) * g + e * (0.55f + 0.35f * day)
        sk[2] = zen[2] + (hor[2] - zen[2]) * g + e * (0.22f + 0.6f * day)
    }

    // 1 = lit, 0 = in shadow of any thing except `skip`; edges are softened over +-ex, +-ez metres
    private fun lit(px: Float, py: Float, pz: Float, skip: Int, ex: Float, ez: Float): Float {
        var s = 1f
        for (i in scene.things.indices) {
            if (i == skip || s <= 0f) continue
            val o = scene.things[i]
            val x = o.x - px; val y = o.y - py; val z = o.z - pz; val t = x * li[0] + y * li[1] + z * li[2]
            if (t < -o.reach) continue
            val d2 = x * x + y * y + z * z - t * t; val rr = o.reach + 0.1f
            if (d2 > rr * rr * 1.3f) continue
            if (o.made != null) s *= o.made.light(-x * o.cy + z * o.sy, -y, x * o.sy + z * o.cy, li[0] * o.cy - li[2] * o.sy, li[1], -(li[0] * o.sy + li[2] * o.cy))
            else if (o.shape == Shape.BALL) { if (t > 0) { val wd = 0.03f + 0.045f * t; s *= ss(o.hw - wd, o.hw + wd, sqrt(max(0f, d2))) } }
            else { var n = 0; for (a in -1..1) for (b in -1..1) if (hit(o, px + a * ex, py + 0.002f, pz + b * ez, li[0], li[1], li[2], tmp)) n++; s *= 1 - n / 9f }
        }
        return s
    }

    // shadows of the flat trees on the ground
    private fun treeShade(px: Float, pz: Float): Float {
        val flat = sqrt(li[0] * li[0] + li[2] * li[2]); if (flat < 1e-3f || li[1] <= 0f) return 1f
        val hx = li[0] / flat; val hz1 = li[2] / flat; val rise = li[1] / flat; var s = 1f
        for (t in scene.trees) {
            val x = t.x - px; val z = t.z - pz; val along = x * hx + z * hz1; if (along < -t.r * 0.3f) continue
            val v = max(0f, along) * rise / t.h; if (v > 1.1f) continue
            val side = abs(x * hz1 - z * hx)
            val half = when (scene.treeKind) { TreeKind.PINE -> t.r * (1 - v) * 0.85f; TreeKind.ROUND -> { val q = (v - 0.66f) / 0.34f; if (abs(q) < 1) t.r * sqrt(1 - q * q) else t.h * 0.03f }; TreeKind.PALM -> { val q = (v - 0.8f) / 0.16f; if (abs(q) < 1) t.r * 0.85f * sqrt(1 - q * q) else t.h * 0.02f }; TreeKind.DEAD -> t.h * 0.03f * (1.1f - v) }
            val soft = 0.05f + 0.03f * along; s *= 1 - 0.85f * (1 - ss(half - soft, half + soft, side)) * (1 - ss(0.95f, 1.1f, v))
        }
        return s
    }

    // how much sky the ground sees next to each thing
    private fun contact(px: Float, pz: Float): Float {
        var s = 1f
        for (o in scene.things) {
            val lift = o.y - o.hh; if (lift > 0.6f) continue
            val x = px - o.x; val z = pz - o.z; val k = 1 - lift / 0.6f
            s *= if (o.made != null) { if (x * x + z * z > (o.reach + 1) * (o.reach + 1)) 1f else 1 - 0.6f * exp(-max(0f, o.made.dist(x * o.cy - z * o.sy, -o.y, -(x * o.sy + z * o.cy))) * 5) }
            else if (o.shape == Shape.BALL) { val q = (x * x + z * z) / (o.hw * o.hw); 1 - 0.75f * k * exp(-q * 2f) }
            else {
                val ex = if (o.shape == Shape.BOX) max(0f, abs(x * o.cy - z * o.sy) - o.hw) else max(0f, sqrt(x * x + z * z) - o.hw)
                val ez = if (o.shape == Shape.BOX) max(0f, abs(x * o.sy + z * o.cy) - o.hd) else 0f
                1 - 0.6f * k * exp(-sqrt(ex * ex + ez * ez) * 5)
            }
        }
        return s
    }

    // film curve + gamma, looked up by the bits of the float (256 steps per doubling, 2^-12 .. 2^4)
    // `inline` matters: called some 100,000 times per frame, and debug builds on Android pay for every call
    @Suppress("NOTHING_TO_INLINE") internal inline fun tone(v: Float): Int = tone(TONE, v)
    // RGBA bytes in memory order, ready for glTexSubImage2D
    @Suppress("NOTHING_TO_INLINE") internal inline fun put(p: IntArray, i: Int, r: Float, g: Float, b: Float) { p[i] = (255 shl 24) or (tone(b) shl 16) or (tone(g) shl 8) or tone(r) }

    // ---- colours that change only when the sun moves ----------------------------
    /** The work can be shared: every one of `parts` engines (same scene and size) does its own rows. */
    fun lightColours(p: IntArray, part: Int = 0, parts: Int = 1) {
        for (v in part until skyV step parts) for (u in 0 until skyU) {
            val x = ((u + 0.5f) / skyU - 0.5f) * w / f; val y = (v + 0.5f) / skyV * hz / f; val l = 1 / sqrt(x * x + y * y + 1)
            sky(x * l, y * l, l); val g = ((x * sun[0] + y * sun[1] + sun[2]) * l).coerceIn(0f, 1f).pow(6)
            for (c in 0 until skyC) {
                val k = c * 0.42f; val a = 0.14f + 0.3f * g
                put(p, oSky + (c * skyV + v) * skyU + u,
                    sk[0] + (amb[0] * 1.25f + key[0] * a + hor[0] * 0.15f - sk[0]) * k,
                    sk[1] + (amb[1] * 1.25f + key[1] * a + hor[1] * 0.15f - sk[1]) * k,
                    sk[2] + (amb[2] * 1.25f + key[2] * a + hor[2] * 0.15f - sk[2]) * k)
            }
        }
        val gc = GROUND.getValue(scene.ground); val dark = if (scene.ground == Ground.SNOW) 0.94f else if (scene.ground == Ground.GRASS) 0.62f else 0.8f
        for (v in part until gndV step parts) for (u in 0 until gndU) {
            val dy = -gvInv((v + 0.5f) / gndV) * (h - hz) / f; val t = -camY / dy; val x = ((u + 0.5f) / gndU - 0.5f) * w / f * t; val z = camZ + t
            val s = max(0f, li[1]) * lit(x, 0f, z, -1, 0.03f + 0.45f * w / f * t / gndU, min(0.5f, 0.03f + 0.45f * t * t / camY * 2 * (v + 0.5f) / (gndV * gndV) * (h - hz) / f)) * treeShade(x, z); val ao = contact(x, z)
            val haze = 1 - exp(-t * 0.006f); rgb.fill(0f)
            // glowing parts light the ground around them
            for (m in lamps) { val on = if (m.night) 1 - day else 0.15f + 0.85f * (1 - day); if (on <= 0f) continue
                val ex = m.x - x; val ez = m.z - z; val r = ex * ex + m.y * m.y + ez * ez + 0.15f; val e = on * m.y / (r * sqrt(r)); for (j in 0..2) rgb[j] += m.rgb[j] * e }
            for (g in 0..1) {
                val a = if (g == 1) 1.06f else dark
                val at = oGnd + (v * gndU + u) * 2 + g; val clear = a * (1 - haze)
                val r = gc[0] * clear * (key[0] * s + amb[0] * ao + rgb[0]) + hor[0] * haze
                val e = gc[1] * clear * (key[1] * s + amb[1] * ao + rgb[1]) + hor[1] * haze
                val b = gc[2] * clear * (key[2] * s + amb[2] * ao + rgb[2]) + hor[2] * haze
                put(p, at, r, e, b); fx?.slot(at, r, e, b, gc[0] * clear * ao, gc[1] * clear * ao, gc[2] * clear * ao, x, 0f, z, 0f, 1f, 0f)
            }
        }
        if (part == 0) { if (hillN > 0) hillColours(p, gc); if (treeN > 0) treeColours(p) }
        for (i in scene.things.indices) if (scene.things[i].made != null) madeColours(p, i, gc, part, parts) else if (scene.things[i].shape == Shape.BALL || scene.things[i].shape == Shape.ROCK) ballColours(p, i, gc, part, parts) else solidColours(p, i, gc, part, parts)
    }

    private fun hillColours(p: IntArray, gc: FloatArray) {
        hillAvg.fill(0f); val rock = scene.hills == Hills.MOUNTAINS; val green = scene.ground == Ground.GRASS
        for (l in 0..2) for (m in 0..1) for (e in 0 until hilH) for (v in 0 until hilV) for (u in 0 until hilU) {
            val ny = (v + 0.5f) / hilV; val nx = ((u + 0.5f) / hilU * 2 - 1) * sqrt(max(0f, 1 - ny * ny * 0.8f)); val nz = -sqrt(max(0.04f, 1 - nx * nx - ny * ny))
            val k = 1 / sqrt(nx * nx + ny * ny + nz * nz); val d = max(0f, (nx * li[0] + ny * li[1] + nz * li[2]) * k)
            val hz1 = HAZE[l] + 0.3f * (1 - (e + 0.5f) / hilH).pow(2)
            for (j in 0..2) {
                val a = if (m == 1) SNOW[j] else if (!rock) (if (green) gc[j] * 0.8f else gc[j] * 0.75f) else if (l == 0) WOODS[j] else ROCK[j]
                val c = a * (key[j] * d + amb[j] * (0.6f + 0.4f * ny)); rgb[j] = c + (hor[j] * 0.8f + zen[j] * 0.2f - c) * hz1
                if (m == 0) hillAvg[j] += rgb[j] / (3 * hilH * hilV * hilU)
            }
            put(p, oHill + (((l * 2 + m) * hilH + e) * hilV + v) * hilU + u, rgb[0], rgb[1], rgb[2])
        }
    }
    private val rgb = FloatArray(3)

    private fun treeColours(p: IntArray) {
        val leafC = LEAF[scene.treeKind.ordinal]; val snowy = scene.ground == Ground.SNOW
        for (leaf in 0..1) for (g in 0..1) for (d in 0 until treD) for (v in 0 until treV) for (u in 0 until treU) {
            val ny = (v + 0.5f) / treV; val nx = (u + 0.5f) / treU * 2 - 1; val nz = -sqrt(max(0.05f, 1 - nx * nx - ny * ny)); val k = 1 / sqrt(nx * nx + ny * ny + nz * nz)
            val nl = (nx * li[0] + ny * li[1] + nz * li[2]) * k
            // leaves let some light through from behind
            val lt = if (leaf == 1) max(0f, nl) * 0.8f + 0.22f * max(0f, li[2]) + 0.08f else max(0f, nl); val haze = 0.03f + 0.30f * ((d + 0.5f) / treD).pow(2)
            for (j in 0..2) {
                val a = if (leaf == 0) (if (scene.treeKind == TreeKind.DEAD) DRY[j] * (if (g == 1) 1.2f else 0.8f) else BARK[j]) else if (snowy && g == 1 && v >= treV / 2) SNOW[j] else leafC[j] * (if (g == 1) 1.25f else 0.7f)
                val c = a * (key[j] * lt + amb[j] * (0.35f + 0.65f * ny)); rgb[j] = c + (hor[j] - c) * haze
            }
            put(p, oTree + (((leaf * 2 + g) * treD + d) * treV + v) * treU + u, rgb[0], rgb[1], rgb[2])
        }
    }

    // colour of one surface point: normal n, place q, seen from the camera
    private fun surface(p: IntArray, at: Int, o: Thing, skip: Int, nx: Float, ny: Float, nz: Float, qx: Float, qy: Float, qz: Float, gc: FloatArray, shade: Float) {
        val s = if (nx * li[0] + ny * li[1] + nz * li[2] > 0f) lit(qx + nx * 0.01f, qy + ny * 0.01f, qz + nz * 0.01f, skip, 0.05f, 0.05f) else 0f
        surface(p, at, o.color, o.metal, s, nx, ny, nz, qx, qy, qz, gc, shade, 1f, 0f)
    }
    private fun surface(p: IntArray, at: Int, o: FloatArray, metal: Boolean, s: Float, nx: Float, ny: Float, nz: Float, qx: Float, qy: Float, qz: Float, gc: FloatArray, shade: Float, open: Float, glow: Float) {
        var vx = -qx; var vy = camY - qy; var vz = camZ - qz; val l = 1 / sqrt(vx * vx + vy * vy + vz * vz); vx *= l; vy *= l; vz *= l
        val c = (nx * vx + ny * vy + nz * vz).coerceIn(0f, 1f); val rx = 2 * c * nx - vx; val ry = 2 * c * ny - vy; val rz = 2 * c * nz - vz
        val nl = max(0f, nx * li[0] + ny * li[1] + nz * li[2])
        val down = ss(-0.06f, 0.06f, -ry); val near = exp(-max(qy, 0f) * 2.2f) * 0.7f; val gl = max(0f, li[1])
        val hl = max(0f, rx * li[0] + ry * li[1] + rz * li[2]); val fz = (1 - c).pow(5)
        sky(rx, max(ry, 0f), rz)
        if (metal) {
            val k = shade * (0.35f + 0.65f * open); val sp = (hl.pow(60) * 2.2f + hl.pow(9) * 0.25f) * s
            done(p, at, metalCh(o, 0, gc, down, near, gl, fz, sp, nl * s) * k + o[0] * glow, metalCh(o, 1, gc, down, near, gl, fz, sp, nl * s) * k + o[1] * glow, metalCh(o, 2, gc, down, near, gl, fz, sp, nl * s) * k + o[2] * glow, o, k * 0.5f, qx, qy, qz, nx, ny, nz)
        } else {
            val ao = 1.0f + 0.3f * ny.coerceIn(-1f, 1f); val occ = ao * open * (1 - 0.55f * near * (1 - max(0f, ny)))
            val bo = (1 - ny) * 0.12f * gl; val sp = hl.pow(40) * 0.35f * s; val k = (0.03f + 0.35f * fz) * open
            done(p, at, plainCh(o, 0, gc, nl * s, occ, bo, sp, k * (1 - down)) * shade + o[0] * glow, plainCh(o, 1, gc, nl * s, occ, bo, sp, k * (1 - down)) * shade + o[1] * glow, plainCh(o, 2, gc, nl * s, occ, bo, sp, k * (1 - down)) * shade + o[2] * glow, o, shade * open, qx, qy, qz, nx, ny, nz)
        }
    }
    private fun done(p: IntArray, at: Int, r: Float, g: Float, b: Float, o: FloatArray, k: Float, x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
        put(p, at, r, g, b); fx?.slot(at, r, g, b, (0.03f + o[0]) * k, (0.03f + o[1]) * k, (0.03f + o[2]) * k, x, y, z, nx, ny, nz)
    }
    private fun metalCh(o: FloatArray, j: Int, gc: FloatArray, down: Float, near: Float, gl: Float, fz: Float, sp: Float, d: Float): Float {
        val e = sk[j] * (1 - down) + gc[j] * (key[j] * gl * 0.8f + amb[j]) * (1 - near) * down; val m = o[j] + (1 - o[j]) * fz
        return m * (e * 0.95f + key[j] * sp) + o[j] * key[j] * d * 0.10f
    }
    private fun plainCh(o: FloatArray, j: Int, gc: FloatArray, d: Float, occ: Float, bo: Float, sp: Float, k: Float) =
        (0.03f + 0.97f * o[j]) * (key[j] * d + amb[j] * occ + key[j] * gc[j] * bo * 2) + key[j] * sp + sk[j] * k      // nothing real is fully black

    // things the AI made: every number knows its place, direction and paint
    private fun madeColours(p: IntArray, i: Int, gc: FloatArray, part: Int, parts: Int) {
        val m = scene.things[i].made!!; val s = skins[i]!!; val at = blocks[i].at; val off = 1.6f * m.cell
        for (q in part until s.slots step parts) {
            val x = s.at[q * 6]; val y = s.at[q * 6 + 1]; val z = s.at[q * 6 + 2]; val nx = s.at[q * 6 + 3]; val ny = s.at[q * 6 + 4]; val nz = s.at[q * 6 + 5]; val c = m.paints[s.paint[q]]
            val sh = if (nx * li[0] + ny * li[1] + nz * li[2] > 0f) lit(x + nx * off, y + ny * off, z + nz * off, -1, 0.05f, 0.05f) else 0f
            val on = if (c.glow <= 0f || c.move != Move.NONE) 0f else 1.3f * c.glow * (if (c.night) 1 - day else 1f); val to = at + s.first[q]
            if (c.weave == Weave.NONE) surface(p, to, c.a, c.metal, sh, nx, ny, nz, x, y, z, gc, 1f, s.ao[q], on)
            else { surface(p, to, c.b, c.metal, sh, nx, ny, nz, x, y, z, gc, 1f, s.ao[q], on); surface(p, to + 1, c.a, c.metal, sh, nx, ny, nz, x, y, z, gc, 1f, s.ao[q], on) }
        }
    }

    private fun ballColours(p: IntArray, i: Int, gc: FloatArray, part: Int, parts: Int) {
        val o = scene.things[i]; val b = blocks[i]; val a = axes[i]
        for (v in part until b.n step parts) for (u in 0 until b.n) {
            var x = (u + 0.5f) / b.n * 2 - 1; var y = (v + 0.5f) / b.n * 2 - 1; val q = x * x + y * y
            if (q > 1) { val s = 1 / sqrt(q); x *= s; y *= s }
            val c = sqrt(max(0f, 1 - x * x - y * y))
            val nx = x * a[3] + y * a[6] + c * a[0]; val ny = y * a[7] + c * a[1]; val nz = x * a[5] + y * a[8] + c * a[2]
            surface(p, b.at + v * b.n + u, o, i, nx, ny, nz, o.x + nx * o.hw, o.y + ny * o.hh, o.z + nz * o.hd, gc, 1f)
        }
    }

    private fun solidColours(p: IntArray, i: Int, gc: FloatArray, part: Int, parts: Int) {
        val o = scene.things[i]; val b = blocks[i]; val n = b.n
        // the camera, in the thing's own space: tells which side of each face is seen
        val cx = -o.x; val cyy = camY - o.y; val cz = camZ - o.z; val kx = cx * o.cy - cz * o.sy; val kz = cx * o.sy + cz * o.cy
        for (face in 0 until b.faces) for (v in part until n step parts) for (u in 0 until n) {
            val a = (u + 0.5f) / n * 2 - 1; val c = (v + 0.5f) / n * 2 - 1
            var x: Float; var y: Float; var z: Float; var nx = 0f; var ny = 0f; var nz = 0f
            if (o.shape == Shape.BOX) when (face) {
                0 -> { nx = if (kx > 0) 1f else -1f; x = nx * o.hw; y = c * o.hh; z = a * o.hd }
                1 -> { ny = if (cyy > 0) 1f else -1f; x = a * o.hw; y = ny * o.hh; z = c * o.hd }
                2 -> { nz = if (kz > 0) 1f else -1f; x = a * o.hw; y = c * o.hh; z = nz * o.hd }
                3 -> { nx = if (kx > 0) 1f else -1f; x = -nx * o.hw; y = c * o.hh; z = a * o.hd }     // far walls of a ruin, seen from inside
                else -> { nz = if (kz > 0) 1f else -1f; x = a * o.hw; y = c * o.hh; z = -nz * o.hd }
            } else if (face == 1) { ny = if (cyy > 0) 1f else -1f; x = a * o.hw; y = ny * o.hh; z = c * o.hw }
            else {
                val an = a * PI.toFloat(); val r = if (o.shape == Shape.CONE) o.hw * (1 - c) / 2 else o.hw
                x = sin(an) * r; z = cos(an) * r; y = c * o.hh
                val sl = if (o.shape == Shape.CONE) o.hw / (2 * o.hh) else 0f; val k = 1 / sqrt(1 + sl * sl); nx = sin(an) * k; nz = cos(an) * k; ny = sl * k
            }
            val wx = nx * o.cy + nz * o.sy; val wz = -nx * o.sy + nz * o.cy
            val px = x * o.cy + z * o.sy + o.x; val pz = -x * o.sy + z * o.cy + o.z
            val at = b.at + ((face * n + v) * n + u) * b.mats; val inside = if (face > 2) 0.6f else 1f
            for (g in 0..1) surface(p, at + g, o, i, wx, ny, wz, px, y + o.y, pz, gc, inside * (if (g == 1) 1f else 0.78f))
            if (b.mats == 4) for (g in 2..3) glass(p, at + g, o.pattern == Pattern.RUIN, g == 3, wx, ny, wz, px, y + o.y, pz)
        }
    }

    // window: a mirror for the sky by day, and the lit ones glow when the sun goes down
    private fun glass(p: IntArray, at: Int, broken: Boolean, lamp: Boolean, nx: Float, ny: Float, nz: Float, qx: Float, qy: Float, qz: Float) {
        var vx = -qx; var vy = camY - qy; var vz = camZ - qz; val l = 1 / sqrt(vx * vx + vy * vy + vz * vz); vx *= l; vy *= l; vz *= l
        val c = (nx * vx + ny * vy + nz * vz).coerceIn(0f, 1f); sky(2 * c * nx - vx, abs(2 * c * ny - vy), 2 * c * nz - vz)
        val k = if (broken) 0.04f else 0.22f + 0.6f * (1 - c).pow(4); val on = if (lamp) (1 - day) * 0.95f else 0f
        put(p, at, min(sk[0], 2f) * k + 0.03f * amb[0] + on, min(sk[1], 2f) * k + 0.03f * amb[1] + on * 0.60f, min(sk[2], 2f) * k + 0.03f * amb[2] + on * 0.24f)
    }

    // ---- colours that change every frame ----------------------------------------------
    /**
     * `half` = every other number of the water and of the light of fires now, the rest next time: neighbours are mixed
     * by the dither, so it does not show. After lightColours() and for stills use a full one.
     */
    fun movingColours(p: IntArray, time: Float, half: Boolean = false) { val by = if (half) 2 else 1; val from = if (half) turn++ and 1 else 0; fx?.tick(time); waves(p, time, from, by); fx?.frame(p, time, from, by) }
    private var turn = 0
    private fun waves(p: IntArray, time: Float, from: Int, by: Int) {
        for (v in 0 until starV) for (u in 0 until starU) {
            val x = ((u + 0.5f) / starU - 0.5f) * w / f; val y = (v + 0.5f) / starV * hz / f; val l = 1 / sqrt(x * x + y * y + 1); sky(x * l, y * l, l)
            for (q in 0 until starP) { val s = night * night * (0.45f + 0.4f * sin(time * (1.3f + q * 0.7f) + q * 2 + u * 3 + v * 5)); put(p, oStar + (v * starU + u) * starP + q, sk[0] + s, sk[1] + s, sk[2] + s * 1.1f) }
        }
        if (!scene.water) return
        val up = max(0f, li[1]); val g = 0.35f + up * 0.65f; val mean = if (scene.hills == Hills.MOUNTAINS) 0.15f else 0.07f
        for (a in 0 until watA) { val q = (a + 0.5f) / watA * TAU + time * 1.35f; ca[a] = cos(q); c2[a] = 0.35f * cos(2 * q); sa[a] = sin(q) }
        for (b in 0 until watB) { val q = (b + 0.5f) / watB * TAU + time * 2.1f; cb[b] = cos(q); s2[b] = 0.3f * sin(2 * q + 1); sb[b] = 0.6f * sin(q) }
        for (d in 0 until watD) {
            val amp = AMP[d] * scene.waves
            for (c in 0 until watX) {
                val dx = ((c + 0.5f) / watX - 0.5f) * w / f; val dy = -camY / dist[d]; val l = 1 / sqrt(dx * dx + dy * dy + 1); val vx = dx * l; val vy = dy * l
                for (b in from until watB step by) for (a in 0 until watA) {
                    var nz = -(ca[a] + c2[a] + 0.55f * cb[b]) * amp; var nx = -(0.25f * ca[a] - 0.6f * cb[b] + s2[b]) * amp
                    val ny = 1 / sqrt(nx * nx + 1 + nz * nz); nx *= ny; nz *= ny
                    val dt = vx * nx + vy * ny + l * nz; val q = 1 - (-dt).coerceIn(0.02f, 1f); val fz = 0.03f + 0.97f * q * q * q * q * q
                    val ry = abs(vy - 2 * dt * ny); val rz = l - 2 * dt * nz
                    sky(vx - 2 * dt * nx, ry, rz)
                    // hills stand in the water too
                    if (hillN > 0) { val m = 1 - ss(mean * 0.5f, mean * 1.5f, ry / max(rz, 0.05f)); for (j in 0..2) sk[j] += (hillAvg[j] - sk[j]) * m }
                    fx?.let { for (j in 0..2) sk[j] += it.flash[j] * 0.5f }
                    val e = (0.5f + 0.22f * (sa[a] + sb[b])) * (1 - fz)
                    put(p, oWater + ((d * watX + c) * watB + b) * watA + a,
                        sk[0] * fz + (0.010f * key[0] * g + 0.016f * amb[0]) * e, sk[1] * fz + (0.115f * key[1] * g + 0.17f * amb[1]) * e, sk[2] * fz + (0.135f * key[2] * g + 0.22f * amb[2]) * e)
                }
            }
        }
        val gc = GROUND.getValue(scene.ground)
        val lvl = 0.05f + 0.62f * sin(time * 0.62f) + 0.1f * sin(time * 1.9f)
        for (d in 0 until foamD) for (q in 0 until foamK) {
            val off = (d + 0.5f) / foamD * 2.6f - 1.1f; val br = (q + 0.5f) / foamK; val e = off - lvl - (br - 0.5f) * 0.22f
            val sea = ss(-0.03f, 0.05f, e); val dp = ss(0f, 1.7f, off - lvl)
            val l1 = (e - 0.05f) / 0.075f; val l2 = (off - 1f - 0.45f * sin(time * 0.62f + 1.1f)) / 0.12f
            val fo = (exp(-l1 * l1) * (0.5f + 0.7f * br) + exp(-l2 * l2) * br * 0.6f + sea * (1 - dp) * 0.28f * br).coerceIn(0f, 1f)
            val wet = 1 - 0.5f * ss(-1.07f, -0.62f, off)
            put(p, oFoam + d * foamK + q, foam(0, gc, up, wet, sea, dp, fo), foam(1, gc, up, wet, sea, dp, fo), foam(2, gc, up, wet, sea, dp, fo))
        }
    }
    private fun foam(j: Int, gc: FloatArray, up: Float, wet: Float, sea: Float, dp: Float, fo: Float): Float {
        val l = key[j] * up + amb[j]; val s = gc[j] * wet * l; val wa = (gc[j] * 0.45f * (1 - dp) + SHALLOW[j] * dp) * l * 0.75f + hor[j] * 0.12f * dp
        return (s * (1 - sea) + wa * sea) * (1 - fo) + 0.85f * l * fo
    }
    private val ca = FloatArray(watA); private val c2 = FloatArray(watA); private val sa = FloatArray(watA)
    private val cb = FloatArray(watB); private val s2 = FloatArray(watB); private val sb = FloatArray(watB)

    /** One finished frame as ARGB, averaging k x k numbers per output pixel (stills, thumbnails, tests). */
    fun picture(map: IntArray, p: IntArray): IntArray {
        val ow = w / k; val oh = h / k; val out = IntArray(ow * oh); val n = k * k
        for (y in 0 until oh) for (x in 0 until ow) {
            var r = 0; var g = 0; var b = 0; var open = 0
            for (j in 0 until k) for (i in 0 until k) { val at = map[(y * k + j) * w + x * k + i]; val c = p[at]; if (at < oGnd || at in oStar until oWater) open++; r += c and 255; g += (c shr 8) and 255; b += (c shr 16) and 255 }
            r /= n; g /= n; b /= n
            if (fx != null) for (q in 1 downTo 0) { val at = fx.map[(y * ow + x) * 2 + q].toInt() and 0xFFFF; if (at != 0) {
                val c = fx.colours[at and 0x7FFF]; val m = if (at >= LivingFx.SKY) open / n.toFloat() else 1f
                r += ((c and 255) * m * (255 - r) / 255).toInt(); g += ((c shr 8 and 255) * m * (255 - g) / 255).toInt(); b += ((c shr 16 and 255) * m * (255 - b) / 255).toInt()
            } }
            out[y * ow + x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    companion object {
        internal const val TONE_LOW = 1f / 4096; internal const val TONE_FROM = 115 shl 23       // the bits of TONE_LOW
        @Suppress("NOTHING_TO_INLINE") internal inline fun tone(table: ByteArray, v: Float): Int = if (!(v > TONE_LOW)) 0 else { val i = (java.lang.Float.floatToRawIntBits(v) - TONE_FROM) shr 15; if (i >= 4096) 255 else table[i].toInt() and 255 }
        /** The curve itself; tone() is the fast way to ask it. */
        internal fun slowTone(v0: Float): Int { val v = v0 * 0.85f; val a = v * (2.51f * v + 0.03f) / (v * (2.43f * v + 0.59f) + 0.14f); return GAMMA[(a * 4096).toInt().coerceIn(0, 4096)].toInt() and 255 }
        /** Framing of a w x h picture: pixels per unit of direction, and where the horizon is (0 = top, 1 = bottom). */
        fun zoom(w: Int, h: Int) = min(1.1f * h, w * (0.6f + 0.25f * (h.toFloat() / w - 1.25f).coerceIn(0f, 0.8f)))
        fun horizon(w: Int, h: Int) = 0.42f + (0.3f * (h.toFloat() / w - 0.6f)).coerceIn(0f, 0.2f)

        const val SIDE = 512; const val LIST = SIDE * SIDE
        const val TAU = 6.2831855f
        private const val GAP = 96
        // ridges, near to far: height, width of the bumps, haze
        val MA = floatArrayOf(0.10f, 0.22f, 0.34f); val MF = floatArrayOf(2.6f, 1.9f, 1.5f)
        val HA = floatArrayOf(0.05f, 0.09f, 0.13f); val HF = floatArrayOf(1.9f, 1.5f, 1.2f)
        val HAZE = floatArrayOf(0.14f, 0.32f, 0.50f)
        val ROCK = floatArrayOf(0.19f, 0.18f, 0.185f); val SNOW = floatArrayOf(0.80f, 0.84f, 0.90f); val WOODS = floatArrayOf(0.055f, 0.095f, 0.045f); val BARK = floatArrayOf(0.17f, 0.105f, 0.06f)
        val LEAF = arrayOf(floatArrayOf(0.035f, 0.10f, 0.04f), floatArrayOf(0.09f, 0.20f, 0.035f), floatArrayOf(0.08f, 0.19f, 0.04f), floatArrayOf(0.1f, 0.1f, 0.1f))
        val DRY = floatArrayOf(0.15f, 0.125f, 0.105f)
        // dead tree: lines from x,y to x,y with a thickness at both ends, all in tree heights
        val DEAD = floatArrayOf(
            0f, 0f, 0.02f, 0.34f, 0.030f, 0.021f, 0.02f, 0.34f, -0.03f, 0.62f, 0.021f, 0.013f, -0.03f, 0.62f, 0.03f, 0.96f, 0.013f, 0.003f,
            0.02f, 0.34f, 0.19f, 0.60f, 0.015f, 0.008f, 0.19f, 0.60f, 0.30f, 0.86f, 0.008f, 0.002f, 0.19f, 0.60f, 0.34f, 0.68f, 0.006f, 0.002f,
            0.0f, 0.48f, -0.17f, 0.66f, 0.012f, 0.007f, -0.17f, 0.66f, -0.23f, 0.90f, 0.007f, 0.002f, -0.17f, 0.66f, -0.33f, 0.74f, 0.006f, 0.002f,
            -0.03f, 0.62f, 0.10f, 0.80f, 0.008f, 0.004f, 0.10f, 0.80f, 0.13f, 0.97f, 0.004f, 0.002f, -0.015f, 0.72f, -0.12f, 0.93f, 0.006f, 0.002f, 0.01f, 0.22f, -0.10f, 0.36f, 0.008f, 0.002f
        )
        // palm leaves: reach, rise
        val PALM = floatArrayOf(1f, 0.35f, -1f, 0.35f, 0.9f, 0.85f, -0.9f, 0.85f, 0.62f, 1.3f, -0.62f, 1.3f, 0.75f, 0.0f, -0.75f, 0.0f)
        val AMP = floatArrayOf(0.20f, 0.17f, 0.12f, 0.065f)
        val SHALLOW = floatArrayOf(0.07f, 0.24f, 0.26f)
        val ZD = floatArrayOf(0.10f, 0.27f, 0.66f); val ZK = floatArrayOf(0.13f, 0.13f, 0.33f); val ZN = floatArrayOf(0.006f, 0.011f, 0.035f)
        val HD = floatArrayOf(0.52f, 0.71f, 0.88f); val HK = floatArrayOf(0.95f, 0.40f, 0.17f); val HN = floatArrayOf(0.022f, 0.038f, 0.085f)
        val AD = floatArrayOf(0.42f, 0.52f, 0.66f); val AK = floatArrayOf(0.34f, 0.25f, 0.30f); val AN = floatArrayOf(0.022f, 0.032f, 0.065f)
        val GROUND = mapOf(
            Ground.SAND to floatArrayOf(0.60f, 0.455f, 0.30f), Ground.GRASS to floatArrayOf(0.115f, 0.235f, 0.045f), Ground.SNOW to floatArrayOf(0.80f, 0.84f, 0.90f),
            Ground.STONE to floatArrayOf(0.30f, 0.295f, 0.285f), Ground.DIRT to floatArrayOf(0.25f, 0.155f, 0.09f)
        )
        val GAMMA = ByteArray(4097) { Math.round(255 * (it / 4096.0).pow(1 / 2.2)).toInt().toByte() }
        @JvmField internal val TONE = ByteArray(4096) { slowTone(java.lang.Float.intBitsToFloat(TONE_FROM + (it shl 15) + (1 shl 14))).toByte() }
    }
}
