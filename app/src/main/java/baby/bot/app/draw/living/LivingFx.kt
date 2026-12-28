package baby.bot.draw.living

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Everything that moves by changing colours only.
//
// 1. A second number map on top of the picture, two numbers per screen
//    pixel (soft glow behind, sparks in front), with its own small colour list. It only ADDS light: black is
//    invisible. So a flame can change its outline and a firework can open
//    over any sky, while the numbers stay where they were stamped:
//      flame       number = place inside the flame
//      firework    number = when the spark passes this pixel
//      rain, snow  number = when the drop passes this pixel
// 2. Light of fires, fireworks and lightning on the ground and on things:
//    every number of the big list remembers its colour without them and how
//    much of each light it gets, so a flicker is one multiplication.
// 3. Paints of the AI's own designs that move (Move).
// Only on the CPU: there is no GLSL twin of this file. Pure Kotlin.
// ============================================================

enum class Move { NONE, FIRE, FLICKER, PULSE, BLINK, RAINBOW, FLOW }
enum class Effect { FIREWORKS, LIGHTNING, RAIN, SNOWFALL, FIREFLIES, AURORA }

/** x, y, z = middle of its foot, metres. to = where it points (fire breath, a jet), or null: it burns upwards. */
class Fire(val x: Float, val y: Float, val z: Float, val w: Float, val h: Float, val rgb: FloatArray, val to: FloatArray? = null)

internal class LivingFx(private val scene: LivingScene, private val eng: LivingEngine) {
    private class Source(val x: Float, val y: Float, val z: Float, val rgb: FloatArray, val move: Move, val night: Boolean, val seed: Float)

    val w = eng.w / eng.k; val h = eng.h / eng.k
    val colours = IntArray(LIST)

    // ---- 2. light on the picture ------------------------------------------------
    private val sources = (scene.fires.mapIndexed { i, f -> val a = 1.5f * f.w * f.h; if (f.to != null) Source(f.x + (f.to[0] - f.x) * 0.65f, max(0.12f, f.y + (f.to[1] - f.y) * 0.65f), f.z + (f.to[2] - f.z) * 0.65f - f.w * 0.3f, FloatArray(3) { f.rgb[it] * a }, Move.FIRE, false, i * 7.3f) else Source(f.x, f.y + max(0.12f, f.h * 0.4f), f.z - f.w * 0.3f, FloatArray(3) { f.rgb[it] * a }, Move.FIRE, false, i * 7.3f) } +
        eng.skins.flatMap { it?.lamps ?: emptyList() }.filter { it.move != Move.NONE }.mapIndexed { i, l -> Source(l.x, l.y, l.z, l.rgb, l.move, l.night, l.seed + i * 0.01f) })
        .sortedByDescending { it.rgb.sum() }.take(MAX_SOURCES)
    private val flashes = Effect.FIREWORKS in scene.effects || Effect.LIGHTNING in scene.effects
    private val ns = sources.size
    private val base = FloatArray(eng.total * 3); private val albedo = FloatArray(eng.total * 3); private val gain = FloatArray(eng.total * ns); private val up = FloatArray(if (flashes) eng.total else 0)
    private val near = BooleanArray(eng.total); private val known = BooleanArray(eng.total)
    private var ready = false; private var close = IntArray(0); private var all = IntArray(0); private var flashed = 0
    private val moving = scene.things.indices.filter { i -> scene.things[i].made?.paints?.any { it.move != Move.NONE } == true }
    val flash = FloatArray(3)

    /** Called while the sun's light is worked out: linear colour r,g,b of number `at`, what it reflects, its place and direction. */
    fun slot(at: Int, r: Float, g: Float, b: Float, ar: Float, ag: Float, ab: Float, x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
        val q = at * 3; base[q] = r; base[q + 1] = g; base[q + 2] = b; albedo[q] = ar; albedo[q + 1] = ag; albedo[q + 2] = ab
        if (ready) return
        known[at] = true; if (flashes) up[at] = 0.25f + 0.75f * max(0f, ny)
        for (s in 0 until ns) {
            val m = sources[s]; val ex = m.x - x; val ey = m.y - y; val ez = m.z - z; val d = ex * nx + ey * ny + ez * nz; if (d <= 0f) continue
            val r2 = ex * ex + ey * ey + ez * ez + 0.15f; val e = d / (r2 * sqrt(r2)); gain[at * ns + s] = e
            if (e * max(m.rgb[0] * ar, max(m.rgb[1] * ag, m.rgb[2] * ab)) > 0.0012f) near[at] = true       // weaker than one step of colour: leave it
        }
    }

    private val lamp = FloatArray(MAX_SOURCES * 3); private val c3 = FloatArray(3)
    private fun light(p: IntArray, time: Float, from: Int, by: Int) {
        if (!ready) { ready = true; close = near.indices.filter { near[it] }.toIntArray(); all = known.indices.filter { known[it] }.toIntArray() }
        for (s in 0 until ns) { val m = sources[s]; glow(m.move, m.rgb, m.seed, time, c3); val on = if (m.night) 1 - eng.day else 0.15f + 0.85f * (1 - eng.day); for (j in 0..2) lamp[s * 3 + j] = c3[j] * on }
        val bright = flash[0] + flash[1] + flash[2] > 0.002f; if (bright) flashed = 2; val list = if (flashed > 0) all else close; if (!bright && flashed > 0) flashed -= if (by == 1) 2 else 1
        // locals and no calls: this loop is most of the work of a frame
        val base = base; val albedo = albedo; val gain = gain; val lamp = lamp; val up = up; val ns = ns; val tone = LivingEngine.TONE; val f0 = flash[0]; val f1 = flash[1]; val f2 = flash[2]; val n = list.size
        var i = from
        while (i < n) {
            val at = list[i]; var r = 0f; var g = 0f; var b = 0f; var o = at * ns; var s = 0
            while (s < ns * 3) { val e = gain[o++]; if (e != 0f) { r += lamp[s] * e; g += lamp[s + 1] * e; b += lamp[s + 2] * e }; s += 3 }
            if (bright) { val e = up[at]; r += f0 * e; g += f1 * e; b += f2 * e }
            val q = at * 3
            p[at] = (255 shl 24) or (LivingEngine.tone(tone, base[q + 2] + albedo[q + 2] * b) shl 16) or (LivingEngine.tone(tone, base[q + 1] + albedo[q + 1] * g) shl 8) or LivingEngine.tone(tone, base[q] + albedo[q] * r)
            i += by
        }
    }

    // ---- 3. moving paints -----------------------------------------------------------
    private fun wave(x: Float, seed: Float) = eng.noise(x, seed * 3.7f + 0.5f)
    private fun hue(x: Float, out: FloatArray) { for (j in 0..2) { val c = 0.5f + 0.5f * cos((x - j / 3f) * TAU); out[j] = c * c } }
    /** The light a whole moving lamp gives right now. */
    private fun glow(m: Move, c: FloatArray, seed: Float, t: Float, out: FloatArray) {
        val k = when (m) {
            Move.FIRE -> 0.55f + 0.6f * wave(t * 7, seed) + 0.3f * wave(t * 17, seed + 5)
            Move.FLICKER -> (0.75f + 0.35f * wave(t * 11, seed)) * (if (wave(t * 2.6f, seed + 9) > 0.7f) 0.25f else 1f)
            Move.PULSE -> 0.15f + 0.85f * (0.5f + 0.5f * sin(t * 2.4f + seed))
            Move.BLINK -> if (fr(t * 0.9f + floor(seed) * 0.5f) < 0.5f) 1f else 0.04f
            Move.FLOW -> 0.85f + 0.3f * wave(t * 1.5f, seed)
            else -> 1f
        }
        if (m == Move.RAINBOW) { hue(t * 0.16f, out); val e = max(c[0], max(c[1], c[2])) * 1.3f; for (j in 0..2) out[j] *= e } else for (j in 0..2) out[j] = c[j] * k
    }

    private fun paints(p: IntArray, time: Float) {
        for (i in moving) {
            val m = scene.things[i].made!!; val s = eng.skins[i]!!; val at = eng.blocks[i].at
            for (q in 0 until s.slots) {
                val id = s.paint[q]; val c = m.paints[id]; if (c.move == Move.NONE) continue
                val x = s.at[q * 6]; val y = s.at[q * 6 + 1]; val z = s.at[q * 6 + 2]; val on = 1.3f * c.glow * (if (c.night) 1 - eng.day else 1f)
                for (g in 0..(if (c.weave == Weave.NONE) 0 else 1)) {
                    val to = at + s.first[q] + g; val a = if (c.weave != Weave.NONE && g == 0) c.b else c.a; val o = to * 3; var keep = 1f
                    when (c.move) {
                        Move.FIRE -> { val n = 0.65f * eng.noise(x * 4.5f + z * 3 + id, y * 3.5f - time * 3.4f) + 0.35f * eng.noise(x * 11 + id, y * 9 - time * 7f); val k = 0.15f + 1.9f * n * n * 2f; val hot = max(0f, n - 0.5f) * 1.6f * a.max()
                            c3[0] = a[0] * k + hot; c3[1] = a[1] * k + hot * 0.7f; c3[2] = a[2] * k + hot * 0.25f }
                        Move.RAINBOW -> { hue(time * 0.16f + y * 0.35f + x * 0.12f, c3); for (j in 0..2) c3[j] *= 0.9f }
                        Move.FLOW -> { val n = 0.6f * eng.noise(x * 5 + id, y * 2.2f + time * 2.2f) + 0.4f * eng.noise(x * 13, y * 5 + time * 4f); val k = max(0f, n * 2.4f - 0.5f); keep = if (c.glow > 0f) 1f else 0.45f + k; for (j in 0..2) c3[j] = c.b[j] * (1 - n) * 0.8f + a[j] * k }
                        else -> glow(c.move, a, c.seed(id), time, c3)
                    }
                    eng.put(p, to, base[o] * keep + c3[0] * on, base[o + 1] * keep + c3[1] * on, base[o + 2] * keep + c3[2] * on)
                }
            }
        }
    }
    private fun FloatArray.max() = max(this[0], max(this[1], this[2]))

    // ---- 1. the map that adds light: 0 = nothing, SKY = only where the sky is seen ----------------------
    private val tints = ArrayList<FloatArray>(); private val kind = IntArray(scene.fires.size) { i ->
        val c = scene.fires[i].rgb; val same = tints.indexOfFirst { t -> abs(t[0] - c[0]) + abs(t[1] - c[1]) + abs(t[2] - c[2]) < 0.05f }
        // three flames that move differently, shared by all fires of a colour
        if (tints.size < 3 && (same < 0 || tints.none { it !== c } || i < 3)) { tints += c; tints.size - 1 } else if (same >= 0) (0 until 3).filter { it < tints.size && abs(tints[it][0] - c[0]) + abs(tints[it][2] - c[2]) < 0.05f }.let { it[i % it.size] } else i % tints.size
    }
    private val oFlame = 1; private val oHalo = oFlame + 3 * FU * FV; private val oEmber = oHalo + 3 * HALO; private val oWorks = oEmber + 3 * EG * ET
    private val oBolt = oWorks + BURSTS * BN; private val oFlash = oBolt + 6; private val oRain = oFlash + 8; private val oSnow = oRain + 2 * RN; private val oFly = oSnow + 2 * SN; private val oAura = oFly + 24
    val used = oAura + AU * AV

    private val hz = eng.hz / eng.k; private val f = eng.f / eng.k; private val rnd = java.util.Random(scene.seed * 31L + 5)
    private fun has(e: Effect) = e in scene.effects

    /** Two numbers per pixel: even = in front, odd = the glow behind it. */
    val map: ShortArray by lazy { ShortArray(w * h * 2).also { stamp(it) } }
    private fun stamp(m: ShortArray) {
        val sky = hz.toInt().coerceIn(1, h)
        if (has(Effect.AURORA)) for (y in 0 until sky) for (x in 0 until w) {
            val u = eng.cell((x + 0.5f) / w, AU, eng.ign(x.toFloat(), y.toFloat())); val v = eng.cell((y + 0.5f) / sky, AV, eng.hash(x, y)); m[(y * w + x) * 2 + 1] = (SKY or (oAura + v * AU + u)).toShort()
        } else if (has(Effect.LIGHTNING)) for (y in 0 until sky) for (x in 0 until w) m[(y * w + x) * 2 + 1] = (SKY or (oFlash + eng.cell((y + 0.5f) / sky, 8, eng.hash(x, y)))).toShort()

        fun dot(cx: Float, cy: Float, r: Float, core: Int, edge: Int, sky: Int, keep: Boolean = false) {
            for (y in floor(cy - r).toInt()..floor(cy + r).toInt()) for (x in floor(cx - r).toInt()..floor(cx + r).toInt()) {
                if (x < 0 || y < 0 || x >= w || y >= h) continue
                val ex = x + 0.5f - cx; val ey = y + 0.5f - cy; val d = ex * ex + ey * ey; if (d > r * r && !(abs(ex) <= 0.5f && abs(ey) <= 0.5f)) continue
                val inner = d <= r * r * 0.4f || r < 1f; val at = (y * w + x) * 2; if ((!inner || keep) && m[at].toInt() != 0) continue
                m[at] = (sky or (if (inner) core else edge)).toShort()
            }
        }

        if (has(Effect.FIREWORKS)) {
            val size = min(hz, w * 0.6f)
            for (b in 0 until BURSTS) {
                val o = oWorks + b * BN; val cx = w * (0.5f + (((b * 0.38197f + 0.21f) % 1f) - 0.5f) * 0.8f); val cy = hz * (0.18f + 0.36f * rnd.nextFloat()); val r = size * (0.27f + 0.15f * rnd.nextFloat())
                for (y in max(0, (cy - r).toInt())..min(h - 1, (cy + r).toInt())) for (x in max(0, (cx - r).toInt())..min(w - 1, (cx + r).toInt())) {
                    val d = sqrt((x + 0.5f - cx) * (x + 0.5f - cx) + (y + 0.5f - cy) * (y + 0.5f - cy)) / r; if (d < 1f) m[(y * w + x) * 2 + 1] = (SKY or (o + BT * 4 + BR + eng.cell(d, BG, eng.ign(x.toFloat(), y.toFloat())))).toShort()
                }
                val lean = (rnd.nextFloat() - 0.5f) * 0.25f * size; val dot = max(0.8f, size / 210f)
                for (i in 0..600) { val q = i / 600f; dot(cx - lean * (1 - q) * (1 - q), hz + (cy - hz) * (1 - (1 - q) * (1 - q)), dot * 0.8f, o + BT * 4 + min(BR - 1, (q * BR).toInt()), o + BT * 4 + min(BR - 1, (q * BR).toInt()), SKY) }
                val rays = 54
                for (i in 0 until rays) {
                    val a = i * 2.39996f; val c = 1 - 2 * (i + 0.5f) / rays; val s = sqrt(1 - c * c) * (0.92f + 0.16f * rnd.nextFloat()); val dx = cos(a) * s; val dy = sin(a) * s; val g = i % 2
                    for (j in 0..260) { val q = j / 260f; val out = r * (1 - exp(-3.2f * q)) / 0.9592f; val t = min(BT - 1, (q * BT).toInt()); val n = o + (g * 2) * BT + t
                        dot(cx + dx * out, cy - dy * out + r * 0.32f * q * q, dot * (1.35f - 0.6f * q), n, n + BT, SKY) }
                }
            }
        }
        if (has(Effect.LIGHTNING)) for (b in 0 until 3) {
            fun bolt(x0: Float, y0: Float, x1: Float, y1: Float, r: Float, deep: Int) {
                var xs = floatArrayOf(x0, x1); var ys = floatArrayOf(y0, y1); var j = 0.16f * (y1 - y0)
                repeat(6) { val nx = FloatArray(xs.size * 2 - 1); val ny = FloatArray(nx.size); for (i in nx.indices) if (i % 2 == 0) { nx[i] = xs[i / 2]; ny[i] = ys[i / 2] } else { nx[i] = (xs[i / 2] + xs[i / 2 + 1]) / 2 + (rnd.nextFloat() - 0.5f) * 2 * j; ny[i] = (ys[i / 2] + ys[i / 2 + 1]) / 2 }; xs = nx; ys = ny; j *= 0.55f }
                for (i in 0 until xs.size - 1) { val n = max(1, (abs(xs[i + 1] - xs[i]) + abs(ys[i + 1] - ys[i])).toInt() * 2); for (q in 0..n) { val k = q / n.toFloat(); dot(xs[i] + (xs[i + 1] - xs[i]) * k, ys[i] + (ys[i + 1] - ys[i]) * k, r, oBolt + b * 2, oBolt + b * 2 + 1, SKY) } }
                if (deep < 2) repeat(3 - deep) { val i = (xs.size * (0.2f + 0.6f * rnd.nextFloat())).toInt(); val l = (y1 - y0) * (0.2f + 0.25f * rnd.nextFloat()); bolt(xs[i], ys[i], xs[i] + (if (rnd.nextBoolean()) 1 else -1) * l * (0.4f + 0.5f * rnd.nextFloat()), min(hz, ys[i] + l), r * 0.55f, deep + 1) }
            }
            val x = w * (0.18f + 0.3f * b + 0.1f * rnd.nextFloat()); bolt(x, 0f, x + (rnd.nextFloat() - 0.5f) * w * 0.15f, hz, max(1.3f, hz / 230f), 0)
        }

        // fires, far ones first
        for (i in scene.fires.indices.sortedByDescending { scene.fires[it].z }) {
            val o = scene.fires[i]; if (o.to != null) { jet(m, o, kind[i], ::dot); continue }
            val far = max(0.5f, o.z - eng.camZ); val k = f / far; val cx = w / 2f + o.x * k; val foot = hz + (eng.camY - o.y) * k; val fw = o.w * 0.75f * k; val fh = o.h * k; val v0 = kind[i]; val front = far - o.w * 0.5f
            val my = foot - fh * 0.4f; val r = max(fh, fw) * 1.5f
            for (y in max(0, (my - r).toInt())..min(h - 1, (my + r).toInt())) for (x in max(0, (cx - r).toInt())..min(w - 1, (cx + r).toInt())) {
                val d = sqrt((x + 0.5f - cx) * (x + 0.5f - cx) + (y + 0.5f - my) * (y + 0.5f - my)) / r; val at = (y * w + x) * 2 + 1
                if (d < 1f && (m[at].toInt() == 0 || d < 0.5f)) m[at] = (oHalo + v0 * HALO + eng.cell(d, HALO, eng.ign(x.toFloat(), y.toFloat()))).toShort()
            }
            // what stands in front of it: looked up once per small square, own designs are slow to ask
            val step = max(1, w / 480); val across = w / step + 1; val hidden = ByteArray(across * (h / step + 1))
            for (y in max(0, (foot - fh).toInt())..min(h - 1, (foot + fh * 0.05f).toInt())) for (x in max(0, (cx - fw).toInt())..min(w - 1, (cx + fw).toInt())) {
                val u = (x + 0.5f - cx) / fw; val v = (foot + fh * 0.05f - y - 0.5f) / (fh * 1.05f); if (v < 0f || v > 1f || abs(u) > reach(v)) continue
                val sq = y / step * across + x / step
                if (hidden[sq].toInt() == 0) hidden[sq] = if (eng.nearest(((x / step + 0.5f) * step - w / 2f) / f, (hz - (y / step + 0.5f) * step) / f) < front) 2 else 1
                if (hidden[sq].toInt() == 2) continue
                m[(y * w + x) * 2] = (oFlame + v0 * FU * FV + eng.cell(v, FV, eng.hash(x, y)) * FU + eng.cell(u * 0.5f + 0.5f, FU, eng.ign(x.toFloat(), y.toFloat()))).toShort()
            }
            val dot = max(0.6f, fh / 110f).coerceAtMost(2.5f)
            for (e in 0 until 14) { val g = e % EG; val a = (rnd.nextFloat() - 0.5f) * 1.1f; val c = (rnd.nextFloat() - 0.5f) * 1.6f; val s = rnd.nextFloat() * TAU; val top = 1.1f + 0.9f * rnd.nextFloat()
                for (j in 0..200) { val q = j / 200f; val n = oEmber + (v0 * EG + g) * ET + min(ET - 1, (q * ET).toInt()); dot(cx + fw * (a * (1 - q * 0.5f) + c * q + 0.18f * sin(q * 9 + s)), foot - fh * (0.35f + top * q), dot, n, n, 0, true) } }
        }

        if (has(Effect.FIREFLIES)) for (i in 0 until 60) {
            val y = hz + (h - hz) * (0.8f * rnd.nextFloat() * rnd.nextFloat() - 0.06f); val near = ((y - hz) / (h - hz)).coerceIn(0f, 1f); val r = h / 720f * (2.2f + 5f * near); val n = oFly + 2 * rnd.nextInt(12); dot(w * rnd.nextFloat(), y, r, n, n + 1, 0, true)
        }
        if (has(Effect.RAIN)) {
            val sp = max(5f, w / 170f); val thick = max(1f, w / 900f)
            for (y in 0 until h) for (x in 0 until w) {
                val sx = x + y * 0.13f; val c = floor(sx / sp).toInt(); val a = eng.hash(c, 11); if (sx - c * sp < a * (sp - thick) || sx - c * sp >= a * (sp - thick) + thick || m[(y * w + x) * 2].toInt() != 0) continue
                val g = c and 1; val l = h * (if (g == 0) 0.42f else 0.6f) * (0.8f + 0.4f * eng.hash(c, 23)); m[(y * w + x) * 2] = (oRain + g * RN + (fr(y / l + eng.hash(c, 37)) * RN).toInt().coerceAtMost(RN - 1)).toShort()
            }
        }
        if (has(Effect.SNOWFALL)) {
            val sp = max(6f, w / 150f); val r = max(0.8f, w / 760f)
            for (y in 0 until h) { for (x in 0 until w) {
                val c = floor(x / sp).toInt(); val g = c % 3 / 2; val a = c * sp + sp * (0.5f + 0.32f * sin(y / h.toFloat() * 13 + eng.hash(c, 5) * 6)); val rr = if (g == 0) r else r * 1.6f; if (abs(x + 0.5f - a) > rr || m[(y * w + x) * 2].toInt() != 0) continue
                val l = rr * 2 * SN * 0.7f; m[(y * w + x) * 2] = (oSnow + g * SN + (fr(y / l + eng.hash(c, 7)) * SN).toInt().coerceAtMost(SN - 1)).toShort()
            } }
        }
    }
    /** A flame from one point to another: narrow where it comes out, wide where it goes. */
    private fun jet(m: ShortArray, o: Fire, v0: Int, dot: (Float, Float, Float, Int, Int, Int, Boolean) -> Unit) {
        val to = o.to!!; val fa = max(0.5f, o.z - eng.camZ); val fb = max(0.5f, to[2] - eng.camZ); val ka = f / fa; val kb = f / fb
        val ax = w / 2f + o.x * ka; val ay = hz + (eng.camY - o.y) * ka; var dx = w / 2f + to[0] * kb - ax; var dy = hz + (eng.camY - to[1]) * kb - ay; var len = sqrt(dx * dx + dy * dy); val wide = o.w * 0.72f
        // straight at the viewer: at least as long as it is wide
        val least = wide * kb; if (len < least) { if (len < 1f) { dx = 0f; dy = 1f; len = 1f }; dx *= least / len; dy *= least / len; len = least }
        fun half(v: Float) = wide * (ka + (kb - ka) * v) * (0.16f + 0.94f * v.pow(0.75f))
        val most = max(half(1f), half(0.5f)) + 2
        val mx = ax + dx * 0.6f; val my = ay + dy * 0.6f; val r = max(len * 0.75f, most) * 1.25f
        for (y in max(0, (my - r).toInt())..min(h - 1, (my + r).toInt())) for (x in max(0, (mx - r).toInt())..min(w - 1, (mx + r).toInt())) {
            val d = sqrt((x + 0.5f - mx) * (x + 0.5f - mx) + (y + 0.5f - my) * (y + 0.5f - my)) / r; val at = (y * w + x) * 2 + 1
            if (d < 1f && (m[at].toInt() == 0 || d < 0.5f)) m[at] = (oHalo + v0 * HALO + eng.cell(d, HALO, eng.ign(x.toFloat(), y.toFloat()))).toShort()
        }
        val step = max(1, w / 480); val across = w / step + 1; val hidden = ByteArray(across * (h / step + 1))
        for (y in max(0, (min(ay, ay + dy) - most).toInt())..min(h - 1, (max(ay, ay + dy) + most).toInt())) for (x in max(0, (min(ax, ax + dx) - most).toInt())..min(w - 1, (max(ax, ax + dx) + most).toInt())) {
            val px = x + 0.5f - ax; val py = y + 0.5f - ay; val v = (px * dx + py * dy) / (len * len); if (v < 0f || v >= 1f) continue
            val u = (px * dy - py * dx) / len / half(v); if (abs(u) > reach(v)) continue
            val sq = y / step * across + x / step
            if (hidden[sq].toInt() == 0) hidden[sq] = if (eng.nearest(((x / step + 0.5f) * step - w / 2f) / f, (hz - (y / step + 0.5f) * step) / f) < 1 / ((1 - v) / fa + v / fb) - o.w * 0.35f) 2 else 1
            if (hidden[sq].toInt() == 2) continue
            m[(y * w + x) * 2] = (oFlame + v0 * FU * FV + eng.cell(v, FV, eng.hash(x, y)) * FU + eng.cell(u * 0.5f + 0.5f, FU, eng.ign(x.toFloat(), y.toFloat()))).toShort()
        }
        val size = max(0.6f, len / 130f).coerceAtMost(2.5f); val nx = -dy / len; val ny = dx / len
        for (e in 0 until 14) { val g = e % EG; val a = (rnd.nextFloat() - 0.5f) * 1.8f; val top = 0.75f + 0.55f * rnd.nextFloat(); val lift = 0.25f * rnd.nextFloat() * len
            for (j in 0..200) { val q = j / 200f; val n = oEmber + (v0 * EG + g) * ET + min(ET - 1, (q * ET).toInt()); val v = 0.25f + top * q; val s = a * half(min(v, 1f)); dot(ax + dx * v + nx * s, ay + dy * v + ny * s - lift * q * q, size, n, n, 0, true) } }
    }
    private fun reach(v: Float) = min(1f, 0.55f + v * 4f) * (1.02f - 0.55f * v)       // widest outline a flame can ever have

    // ---- the colours of that map, every frame -------------------------------------------------
    @Suppress("NOTHING_TO_INLINE") private inline fun set(i: Int, r: Float, g: Float, b: Float) { colours[i] = (255 shl 24) or (eng.tone(b) shl 16) or (eng.tone(g) shl 8) or eng.tone(r) }

    // like eng.noise, from a table (repeats after 64 cells)
    private val grid = FloatArray(64 * 64) { eng.hash(it % 64, it / 64) }
    @Suppress("NOTHING_TO_INLINE") private inline fun rough(x: Float, y: Float): Float {
        val grid = grid; var i = x.toInt(); if (x < i) i--; var j = y.toInt(); if (y < j) j--; var u = x - i; var v = y - j; u = u * u * (3 - 2 * u); v = v * v * (3 - 2 * v)
        val i1 = (i + 1) and 63; i = i and 63; val r0 = (j and 63) * 64; val r1 = ((j + 1) and 63) * 64; val a = grid[r0 + i]; val b = grid[r0 + i1]; val c = grid[r1 + i]; val d = grid[r1 + i1]
        return a + (b - a) * u + (c - a) * v + (a - b - c + d) * u * v
    }

    @Suppress("NOTHING_TO_INLINE") private inline fun ease(a: Float, b: Float, v: Float): Float { val x = (v - a) / (b - a); return if (x <= 0f) 0f else if (x >= 1f) 1f else x * x * (3 - 2 * x) }
    private fun flames(t: Float) {
        for (k in tints.indices) {
            val c = tints[k]; val s = k * 17.3f; val whole = 0.85f + 0.3f * wave(t * 7, s)
            for (v in 0 until FV) {
                val y = (v + 0.5f) / FV; val bend = (rough(y * 2.2f - t * 2.1f, s) - 0.5f) * 0.75f * y + (rough(y * 6f - t * 4.4f, s + 3) - 0.5f) * 0.22f * y
                val wide = min(1f, 0.55f + y * 4.5f) * sqrt(min(1f, 0.12f + y * 14f)) * (1 - y).pow(0.75f) * 0.82f * (0.8f + 0.4f * rough(y * 3f - t * 3f, s + 7)) + 0.001f
                for (u in 0 until FU) {
                    val x = (u + 0.5f) / FU * 2 - 1; val body = 1 - abs(x - bend) / wide; val at = oFlame + (k * FV + v) * FU + u
                    if (body < -0.5f) { colours[at] = 0; continue }
                    val n = 0.62f * rough(x * 3.1f + s, y * 3.4f - t * 3.3f) + 0.38f * rough(x * 7.5f + s, y * 8f - t * 6.2f)
                    val heat = (body * 1.15f + (n - 0.52f) * (1.1f + 1.6f * y) - y * 0.22f) * whole; if (heat <= 0.02f) { colours[at] = 0; continue }
                    val a = ease(0f, 0.35f, heat); val b = ease(0.2f, 0.75f, heat); val w = ease(0.6f, 1.25f, heat)
                    set(at, c[0] * a * 0.95f + b * (0.55f * c[0] + 0.2f) + w * 0.5f, c[1] * a * 0.55f + b * (0.75f * c[1] + 0.12f) + w * 0.55f, c[2] * a * 0.5f + b * 0.5f * c[2] + w * 0.32f)
                }
            }
            val g = whole * 0.10f * (0.4f + 0.6f * (1 - eng.day)); for (i in 0 until HALO) { val d = 1 - (i + 0.5f) / HALO; val e = g * d * d * d * d * d * 2f; set(oHalo + k * HALO + i, c[0] * e, c[1] * e, c[2] * e) }
            for (e in 0 until EG) for (i in 0 until ET) { val d = fr(t * 0.42f + e / EG.toFloat() + k * 0.13f) - (i + 0.5f) / ET; val b = if (d in -0.02f..0.03f) 1.3f * (1 - (i + 0.5f) / ET) else 0f; set(oEmber + (k * EG + e) * ET + i, (c[0] + 0.2f) * b, (c[1] + 0.12f) * b, c[2] * b) }
        }
    }

    private fun works(t: Float) {
        for (b in 0 until BURSTS) {
            val o = oWorks + b * BN; val clock = (t + b * PERIOD / BURSTS + (b % 2) * 0.35f) / PERIOD; val turn = floor(clock).toInt(); val s = (clock - turn) * PERIOD; val a = (s - RISE) / BURN
            val c1 = PARTY[Math.floorMod(turn * 5 + b * 3 + scene.seed, PARTY.size)]; val c2 = PARTY[Math.floorMod(turn * 3 + b * 5 + 2, PARTY.size)]; val alive = a in 0f..1.25f; val fade = (1.25f - a).coerceIn(0f, 1f)
            for (g in 0..1) { val c = if (g == 0) c1 else c2
                for (i in 0 until BT) {
                    val d = a - (i + 0.5f) / BT * 0.95f; var e = 0f; var hot = 0f
                    if (alive && d > -0.015f) { e = (1 - d / 0.42f).coerceIn(0f, 1f); hot = (1 - abs(d) / 0.05f).coerceIn(0f, 1f) * fade; e = e * e * fade * (if (a > 0.55f) 0.35f + 1.1f * eng.hash(i + 40 * g + 90 * b, (t * 16).toInt()) else 1f) }
                    for (soft in 0..1) { val k = (if (soft == 0) 1.7f else 0.5f) * e; val x = (if (soft == 0) 1.1f else 0.35f) * hot; set(o + (g * 2 + soft) * BT + i, c[0] * k + x, c[1] * k + x, c[2] * k + x) }
                }
            }
            for (i in 0 until BR) { val q = 1 - (1 - (i + 0.5f) / BR).let { it * it } * 1f; val d = s / RISE - q; val e = if (d in 0f..0.22f && s < RISE + 0.1f) (1 - d / 0.22f) * 0.9f else 0f; set(o + BT * 4 + i, e, e * 0.7f, e * 0.35f) }
            val e = if (a in 0f..1f) exp(-a * 7f) else 0f
            for (i in 0 until BG) { val d = 1 - (i + 0.5f) / BG; val k = 0.6f * e * d * d * d * d; set(o + BT * 4 + BR + i, (c1[0] + 0.3f) * k, (c1[1] + 0.3f) * k, (c1[2] + 0.3f) * k) }
        }
    }

    private var strike = 0f; private var which = 0
    /** Before the water is coloured: how much light is in the sky right now. */
    fun tick(t: Float) {
        flash.fill(0f); strike = 0f
        if (has(Effect.LIGHTNING)) {
            val n = floor(t / 5.5f).toInt(); val d = t - n * 5.5f - (if (n == 0) 2.5f else 3f * eng.hash(n, scene.seed)); which = Math.floorMod(n, 3)
            if (d > 0f) strike = exp(-d * 8f) + (if (d > 0.2f) 0.8f * exp(-(d - 0.2f) * 7f) else 0f); flash[0] += 0.36f * strike; flash[1] += 0.40f * strike; flash[2] += 0.55f * strike
        }
        if (has(Effect.FIREWORKS)) for (b in 0 until BURSTS) {
            val clock = (t + b * PERIOD / BURSTS + (b % 2) * 0.35f) / PERIOD; val turn = floor(clock).toInt(); val a = ((clock - turn) * PERIOD - RISE) / BURN; if (a < 0f || a > 1f) continue
            val c = PARTY[Math.floorMod(turn * 5 + b * 3 + scene.seed, PARTY.size)]; val e = 0.13f * exp(-a * 4f) * (0.2f + 0.8f * (1 - eng.day)); for (j in 0..2) flash[j] += c[j] * e
        }
    }

    /** from, by: which part of the light on things is worked out now (see LivingEngine.movingColours). */
    fun frame(p: IntArray, t: Float, from: Int = 0, by: Int = 1) {
        if (ns > 0 || flashes) light(p, t, from, by)
        if (moving.isNotEmpty()) paints(p, t)
        if (tints.isNotEmpty()) flames(t)
        if (has(Effect.FIREWORKS)) works(t)
        if (has(Effect.LIGHTNING)) {
            for (b in 0 until 3) { val e = if (b == which) strike else 0f; set(oBolt + b * 2, 2.6f * e, 2.7f * e, 3.2f * e); set(oBolt + b * 2 + 1, 0.55f * e, 0.65f * e, 1.1f * e) }
            for (i in 0 until 8) { val e = strike * (0.30f - 0.02f * i); set(oFlash + i, 0.75f * e, 0.8f * e, 1.1f * e) }
        }
        if (has(Effect.RAIN)) for (g in 0..1) for (i in 0 until RN) {
            val d = fr(t * (if (g == 0) 1.9f else 1.5f) - (i + 0.5f) / RN); val e = (if (d < 0.2f) 1 - d / 0.2f else 0f) * (0.05f + 0.16f * eng.day + 0.25f * strike) * (if (g == 0) 0.7f else 1f); set(oRain + g * RN + i, e * 0.85f, e * 0.93f, e)
        }
        if (has(Effect.SNOWFALL)) for (g in 0..1) for (i in 0 until SN) {
            val d = fr(t * (if (g == 0) 0.22f else 0.27f) - (i + 0.5f) / SN + 0.5f) - 0.5f; val e = (1 - abs(d) * SN / 1.5f).coerceAtLeast(0f) * (0.16f + 0.75f * eng.day); set(oSnow + g * SN + i, e, e, e * 1.05f)
        }
        if (has(Effect.FIREFLIES)) for (i in 0 until 12) { val e = max(0f, sin(t * (0.9f + 0.05f * i) + i * 2.1f)).pow(3) * (1 - eng.day); set(oFly + i * 2, 1.1f * e, 1.5f * e, 0.3f * e); set(oFly + i * 2 + 1, 0.16f * e, 0.24f * e, 0.04f * e) }
        if (has(Effect.AURORA)) for (u in 0 until AU) {
            val x = u / AU.toFloat(); val on = 0.8f * (1 - eng.day).pow(3)
            val foot = 0.42f + 0.34f * eng.noise(x * 3.2f + t * 0.07f, 4.5f); val ray = 0.45f + 0.9f * eng.noise(x * 26 + t * 0.35f, t * 0.15f); val wide = eng.ss(0.25f, 0.7f, eng.noise(x * 2.3f - t * 0.05f, 9.5f + t * 0.04f))
            for (v in 0 until AV) { val d = foot - (v + 0.5f) / AV; val e = on * ray * wide * (if (d < 0) max(0f, 1 + d * 14) else exp(-d * 4.2f)); val k = (d * 2.6f).coerceIn(0f, 1f); set(oAura + v * AU + u, e * (0.05f + 0.55f * k), e * (0.95f - 0.75f * k), e * (0.38f + 0.35f * k)) }
        }
    }

    companion object {
        const val SKY = 0x8000; const val LIST = 512 * 64; const val MAX_SOURCES = 6
        private const val TAU = (2 * PI).toFloat()
        private const val FU = 52; private const val FV = 96; private const val HALO = 14; private const val EG = 4; private const val ET = 32
        private const val BURSTS = 6; private const val BT = 48; private const val BR = 24; private const val BG = 16; private const val BN = BT * 4 + BR + BG; private const val PERIOD = 7.2f; private const val RISE = 1.1f; private const val BURN = 2.1f
        private const val RN = 64; private const val SN = 96; private const val AU = 96; private const val AV = 24
        private fun fr(x: Float) = x - floor(x)
        private val PARTY = arrayOf(floatArrayOf(1f, 0.18f, 0.10f), floatArrayOf(1f, 0.62f, 0.16f), floatArrayOf(0.18f, 1f, 0.28f), floatArrayOf(0.20f, 0.42f, 1f), floatArrayOf(0.85f, 0.22f, 1f), floatArrayOf(0.95f, 0.95f, 0.9f), floatArrayOf(0.12f, 0.9f, 0.95f))
        private fun Paint.seed(id: Int) = id.toFloat()
        val WARM = floatArrayOf(1f, 0.36f, 0.06f)
        private val FIRE_WORDS = setOf("fire", "fires", "flame", "flames", "campfire", "bonfire", "blaze", "inferno", "wildfire")
        /** "fireA", "camp_fire", "Flames 2", but not "fireplace" or "firefly". */
        fun fireWord(s: String?): Boolean = s != null && s.replace(Regex("([a-z])([A-Z0-9])"), "$1 $2").lowercase().split(' ', '_', '-', '.', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9').any { it in FIRE_WORDS }
        private val EFFECTS = mapOf("firework" to Effect.FIREWORKS, "lightning" to Effect.LIGHTNING, "thunder" to Effect.LIGHTNING, "rain" to Effect.RAIN, "snow" to Effect.SNOWFALL, "blizzard" to Effect.SNOWFALL, "firefl" to Effect.FIREFLIES, "aurora" to Effect.AURORA, "northern" to Effect.AURORA)
        fun effects(s: String?): List<Effect> { val k = (s ?: "").trim().lowercase(); return if ("storm" in k && "snow" !in k) listOf(Effect.RAIN, Effect.LIGHTNING) else EFFECTS.filter { k.startsWith(it.key) || " ${it.key}" in k }.values.distinct() }
        private val MOVES = mapOf("fire" to Move.FIRE, "flame" to Move.FIRE, "burn" to Move.FIRE, "flicker" to Move.FLICKER, "pulse" to Move.PULSE, "breathe" to Move.PULSE, "blink" to Move.BLINK, "flash" to Move.BLINK, "rainbow" to Move.RAINBOW, "flow" to Move.FLOW, "lava" to Move.FLOW, "waterfall" to Move.FLOW)
        fun move(s: String?): Move? = (s ?: "").trim().lowercase().let { k -> MOVES.entries.firstOrNull { k.startsWith(it.key) }?.value }
    }
}
