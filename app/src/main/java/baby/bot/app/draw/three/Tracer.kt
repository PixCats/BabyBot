package baby.bot.draw.three

import baby.bot.draw.core.Colors
import baby.bot.draw.math.Vec3
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// ============================================================
// Progressive tiled 3D render loop, independent of the GPU back end
// (GLES on our own thread, or the AGSL/HWUI fallback):
//   1. tiny preview pass  -> timing, auto exposure, sky / inside checks
//   2. tiles x samples     -> colour (time budget: stops early if needed)
//   3. depth pass          -> only when asked (3D particles)
// Each GPU draw stays short so Android's GPU watchdog never fires; the
// samples are averaged on the CPU. Model scenes get one sub-pixel jitter
// and one lens sample per frame (Halton), shared by the rasteriser and
// the ray marcher so both line up exactly.
// ============================================================

interface Gpu3 {
    val label: String
    val assets: Boolean                    // can draw models / textures / HDRI
    fun u(name: String, vararg v: Float)
    fun view(v: View3) {}                  // camera/tile for the model raster pass
    fun draw(w: Int, h: Int): IntArray     // ARGB, not premultiplied, top row first
    fun close()
}

// fullW/fullH = image size, (ox, oy) = tile offset, (jx, jy) = sample position in the pixel,
// lens = world offset of the lens sample (depth of field)
class View3(val fullW: Int, val fullH: Int, val ox: Int, val oy: Int, val jx: Float, val jy: Float, val lens: Vec3, val b: CamBasis)

class GpuSilent : Exception()

class TraceResult(
    val argb: IntArray, val w: Int, val h: Int, val spp: Int,
    val skyFraction: Float, val meanLum: Float, val exposure: Float,
    val notes: List<String>, val problems: List<String>,
    val depth: FloatArray?, val dw: Int, val dh: Int
)

class Tracer(private val sc: Scene3D, private val compiled: Compiled3D, private val gpu: Gpu3) {

    private val basis = cameraBasis(sc.camera)

    private fun halton(i: Int, b: Int): Float {
        var f = 1f; var r = 0f; var k = i
        while (k > 0) { f /= b; r += f * (k % b); k /= b }
        return r
    }

    private fun frameSample(frame: Int): Pair<FloatArray, Vec3> {
        if (frame == 0) return floatArrayOf(0.5f, 0.5f) to Vec3.ZERO
        val jx = halton(frame, 2); val jy = halton(frame, 3)
        var lens = Vec3.ZERO
        if (basis.aperture > 0f) {
            val a = halton(frame, 5) * 6.2831853f; val r = sqrt(halton(frame, 7)) * basis.aperture
            lens = basis.r * (cos(a) * r) + basis.u * (sin(a) * r)
        }
        return floatArrayOf(jx, jy) to lens
    }

    private fun uniforms(rw: Int, rh: Int, frame: Int, ox: Int, oy: Int, mode: Float, exposure: Float, steps: Int, shadow: Int) {
        gpu.u("uRes", rw.toFloat(), rh.toFloat())
        gpu.u("uOffset", ox.toFloat(), oy.toFloat())
        gpu.u("uFrame", frame.toFloat())
        gpu.u("uMode", mode)
        gpu.u("uCamPos", basis.pos.x, basis.pos.y, basis.pos.z)
        gpu.u("uCamR", basis.r.x, basis.r.y, basis.r.z)
        gpu.u("uCamU", basis.u.x, basis.u.y, basis.u.z)
        gpu.u("uCamF", basis.f.x, basis.f.y, basis.f.z)
        gpu.u("uTan", basis.tanHalf)
        gpu.u("uAperture", basis.aperture)
        gpu.u("uFocus", basis.focus)
        gpu.u("uExposure", exposure)
        gpu.u("uMaxSteps", steps.toFloat())
        gpu.u("uShadowSteps", shadow.toFloat())
        if (gpu.assets && compiled.hasMesh) {
            val (j, lens) = frameSample(frame)
            gpu.u("uJit", j[0], j[1])
            gpu.u("uLens", lens.x, lens.y, lens.z)
            gpu.view(View3(rw, rh, ox, oy, j[0], j[1], lens, basis))
        }
    }

    fun decodeDepth(c: Int): Float {
        val r = Colors.red(c) / 255f; val g = Colors.green(c) / 255f; val b = Colors.blue(c) / 255f
        return (r + g / 255f + b / 65025f).coerceIn(0f, 1f)
    }

    fun run(w: Int, h: Int, deadlineMs: Long, needDepth: Boolean, notes0: List<String>): TraceResult {
        val notes = ArrayList<String>(notes0)
        val problems = ArrayList<String>()

        // ---- 1. preview pass (timing + exposure + checks) --------------
        val pw = 96.coerceAtMost(w); val ph = max(8, (pw.toFloat() * h / w).roundToInt()).coerceAtMost(96)
        var exposure = sc.render.exposure ?: sc.world.exposure
        uniforms(pw, ph, 0, 0, 0, 0f, exposure, sc.render.maxSteps, sc.render.shadowSteps)
        // the first draw includes the driver compiling the shader - warm up, then time
        gpu.draw(pw, ph)
        uniforms(pw, ph, 0, 0, 0, 0f, exposure, sc.render.maxSteps, sc.render.shadowSteps)
        val tp = System.currentTimeMillis()
        val prev = gpu.draw(pw, ph)
        val msPerPx = max(1e-5, (System.currentTimeMillis() - tp).toDouble() / (pw * ph))
        var sky = 0; var lumSum = 0.0; var n = 0
        for (c in prev) {
            val a = (c ushr 24) and 0xFF
            if (a < 128) { sky++; continue }
            val l = 0.2126 * Colors.red(c) + 0.7152 * Colors.green(c) + 0.0722 * Colors.blue(c)
            lumSum += l / 255.0; n++
        }
        // an opaque scene that came back fully transparent = the GPU didn't run it
        if (!sc.world.transparent && prev.all { (it ushr 24) == 0 }) throw GpuSilent()
        val meanLum0 = if (n > 0) (lumSum / n).toFloat() else 0.5f
        if (sc.render.exposure == null && n > prev.size / 10) {
            // snow scenes are meant to be bright, night scenes dark
            val target = when { sc.world.night -> 0.22f; sc.world.snow > 0.5f -> 0.62f; else -> 0.45f }
            // a smooth pull toward the target: the old band (no change inside 0.6-1.6x, then
            // a ^1.5 jump) halved a picture whose fog had brightened it by a few percent -
            // a dark foreground under a pale sky, the "gradient". Within 15% nothing changes.
            val ratio = target / max(meanLum0, 0.01f)
            if (ratio < 0.87f || ratio > 1.15f) {
                // HDRI scenes start from an estimate, so allow a wider correction
                val lo = if (sc.assets.env != null) 0.05f else 0.5f; val hi = if (sc.assets.env != null) 20f else 3f
                val k = ratio.toDouble().pow(0.8).toFloat().coerceIn(lo, hi)
                exposure *= k
                notes.add("auto exposure x${"%.2f".format(k)}")
            }
        }
        // depth preview -> how much is sky / camera inside an object
        uniforms(pw, ph, 0, 0, 0, 1f, exposure, sc.render.maxSteps, sc.render.shadowSteps)
        val dprev = gpu.draw(pw, ph)
        var skyD = 0; var veryNear = 0
        for (c in dprev) {
            val d = decodeDepth(c) * compiled.tmax
            if (d >= compiled.tmax * 0.999f) skyD++ else if (d < 0.08f) veryNear++
        }
        val skyFrac = skyD.toFloat() / dprev.size
        if (veryNear > dprev.size * 0.8f) problems.add("camera is inside an object - move camera.pos")
        if (sc.objects.none { !it.unbounded } && sc.assets.meshes.isEmpty()) { /* only sky/ground: fine */ }
        else if (skyFrac > 0.97f && sc.objects.none { it.label == "ground" || it.label == "terrain" }) problems.add("nothing in view - check camera.lookAt")

        // ---- 2. colour, tiled + progressive ----------------------------
        val targetDrawMs = 160.0
        var ts = sqrt(targetDrawMs / msPerPx).toInt().coerceIn(96, 512)
        ts = (ts / 32) * 32
        val tilesX = ceil(w / ts.toFloat()).toInt(); val tilesY = ceil(h / ts.toFloat()).toInt()
        val now0 = System.currentTimeMillis()
        val budget = min(sc.render.budgetMs, deadlineMs - now0 - 2500).coerceAtLeast(800)
        val perPass = msPerPx * w * h + tilesX * tilesY * 10.0
        var spp = sc.render.spp
        // never fewer than 2 samples (1 is visibly noisy) unless asked for preview
        val floor = if (sc.render.quality == "preview") 1 else min(2, sc.render.spp)
        val fit = (budget / perPass).toInt().coerceAtLeast(floor)
        if (fit < spp) { notes.add("samples ${sc.render.spp} -> $fit to fit the time budget"); spp = fit }
        val out = IntArray(w * h)
        var minSpp = spp
        val hardStop = now0 + budget + 1500
        for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
            val ox = tx * ts; val oy = ty * ts
            val tw = min(ts, w - ox); val th = min(ts, h - oy)
            val acc = IntArray(tw * th * 4)
            var done = 0
            for (f in 0 until spp) {
                if (f > 0 && System.currentTimeMillis() > hardStop) break
                uniforms(w, h, f, ox, oy, 0f, exposure, sc.render.maxSteps, sc.render.shadowSteps)
                val px = gpu.draw(tw, th)
                // HWUI's render thread is shared with the app UI: let a frame through
                if (!gpu.assets) Thread.sleep(3)
                for (i in 0 until tw * th) {
                    val c = px[i]
                    val a = (c ushr 24) and 0xFF
                    // premultiply for averaging edges against transparent sky
                    acc[i * 4] += Colors.red(c) * a / 255
                    acc[i * 4 + 1] += Colors.green(c) * a / 255
                    acc[i * 4 + 2] += Colors.blue(c) * a / 255
                    acc[i * 4 + 3] += a
                }
                done++
            }
            minSpp = min(minSpp, done)
            for (j in 0 until th) for (i in 0 until tw) {
                val k = j * tw + i
                val a = acc[k * 4 + 3] / done
                val o = (oy + j) * w + ox + i
                if (a <= 0) { out[o] = 0; continue }
                val r = (acc[k * 4] / done * 255 / a).coerceIn(0, 255)
                val g = (acc[k * 4 + 1] / done * 255 / a).coerceIn(0, 255)
                val b = (acc[k * 4 + 2] / done * 255 / a).coerceIn(0, 255)
                out[o] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        if (minSpp < spp) notes.add("time cap: some tiles got $minSpp samples (a bit noisier)")

        // ---- 3. depth (for particles) ------------------------------------
        var depth: FloatArray? = null
        val dw = max(16, w / 2); val dh = max(16, h / 2)
        if (needDepth) {
            val dd = FloatArray(dw * dh)
            val dts = min(512, ts * 2)
            var y0 = 0
            while (y0 < dh) {
                var x0 = 0
                while (x0 < dw) {
                    val tw = min(dts, dw - x0); val th = min(dts, dh - y0)
                    uniforms(dw, dh, 0, x0, y0, 1f, exposure, sc.render.maxSteps, 0)
                    val px = gpu.draw(tw, th)
                    for (j in 0 until th) for (i in 0 until tw) dd[(y0 + j) * dw + x0 + i] = decodeDepth(px[j * tw + i]) * compiled.tmax
                    x0 += dts
                }
                y0 += dts
            }
            depth = dd
        }

        // exposure check on the final image
        var lum = 0.0; var cnt = 0; var dark = 0; var blown = 0
        val step = max(1, (w * h) / 4000)
        var k = 0
        while (k < w * h) {
            val c = out[k]
            if ((c ushr 24) > 128) {
                val l = (0.2126 * Colors.red(c) + 0.7152 * Colors.green(c) + 0.0722 * Colors.blue(c)) / 255.0
                lum += l; cnt++
                if (l < 0.04) dark++ else if (l > 0.97) blown++
            }
            k += step
        }
        val mean = if (cnt > 0) (lum / cnt).toFloat() else 0f
        if (cnt > 0 && dark > cnt * 0.85) problems.add("image is very dark - add lights, lit windows or set render.exposure")
        if (cnt > 0 && blown > cnt * 0.5) problems.add("image is blown out - lower render.exposure or light power")
        return TraceResult(out, w, h, minSpp, skyFrac, mean, exposure, notes, problems, depth, dw, dh)
    }
}
