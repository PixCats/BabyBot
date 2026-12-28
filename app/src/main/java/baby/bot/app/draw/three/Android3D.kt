package baby.bot.draw.three

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.util.Log
import androidx.annotation.RequiresApi
import baby.bot.draw.DrawException
import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.math.Vec3
import baby.bot.draw.particles.ParticleParser
import baby.bot.draw.particles.ParticleSim
import baby.bot.draw.particles.World3D
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ============================================================
// Android side of BabyDraw 3D: compiled shader (GLES 3 on our own worker
// thread, or AGSL RuntimeShader as the fallback),
// rendered PROGRESSIVELY in small tiles (each GPU draw stays short so
// Android's GPU watchdog never fires), samples averaged on the CPU.
//
//   1. tiny preview pass  -> timing, auto exposure, sky / inside checks
//   2. tiles x samples     -> colour (time budget: stops early if needed)
//   3. depth pass          -> only when there are 3D particles
//   4. particles           -> projected, depth-tested, drawn on top
// ============================================================

class Stats3D(
    val spp: Int, val millis: Long, val width: Int, val height: Int,
    val skyFraction: Float, val meanLum: Float, val exposure: Float,
    val notes: List<String>, val problems: List<String>
)

@RequiresApi(33)
class Renderer3D(private val diag: Diagnostics) {

    class Result(val bitmap: Bitmap, val stats: Stats3D)

    private val TAG = "BabyDraw3D"

    fun render(sc0: Scene3D, w: Int, h: Int, deadlineMs: Long, path: String): Result {
        return try { renderOnce(sc0, w, h, deadlineMs, path) } catch (e: GpuSilent) {
            // the driver refused the full shader: retry once with the light version
            Log.w(TAG, "3D shader produced nothing on this GPU - retrying at preview quality")
            val r = sc0.render
            val lite = Scene3D(sc0.camera, sc0.world, sc0.lights.take(3), sc0.objects, sc0.terrain, sc0.materials,
                Render3("preview", r.style, r.spp, 110, 20, 3, 1, r.exposure, r.outline, r.budgetMs, false),
                sc0.particles, sc0.notes + "GPU refused the full 3D shader - rendered the light version", sc0.primitives, sc0.seed, sc0.assets)
            try { renderOnce(lite, w, h, deadlineMs, path) } catch (e2: GpuSilent) {
                throw DrawException("This phone's GPU couldn't run the 3D scene (too complex) - try fewer objects or simpler generators.")
            }
        }
    }

    private fun renderOnce(sc: Scene3D, w: Int, h: Int, deadlineMs: Long, path: String): Result {
        val t0 = System.currentTimeMillis()
        val notes = ArrayList<String>(sc.notes)
        val compiled = Compiler.compile(sc)
        // Preferred: our own GLES 3 context on THIS worker thread - the driver's
        // shader compile (can be many seconds for a big scene) doesn't freeze the
        // app UI. Fallback: AGSL RuntimeShader through HWUI.
        val tc = System.currentTimeMillis()
        val gpu: Gpu3 = try { GlGpu(compiled.glsl, 512, sc, compiled.tmax) } catch (e: Throwable) {
            Log.w(TAG, "GLES path unavailable (${e.message?.take(300)}) - using RuntimeShader")
            val rs = try { RuntimeShader(compiled.source) } catch (e2: Exception) {
                Log.e(TAG, "AGSL compile failed: ${e2.message}")
                throw DrawException("3D shader failed to compile on this phone (${e2.message?.take(160)}). Try fewer objects.")
            }
            // models / photo textures / HDRI / real terrain only exist on the GLES path
            if (sc.assets.any || sc.terrain?.real == true) notes.add("this GPU path can't draw models, photo textures, HDRI or real terrain - used stand-ins")
            HwuiGpu(rs)
        }
        notes.add("${gpu.label}, shader ready in ${System.currentTimeMillis() - tc}ms")
        Log.i(TAG, "3D ${w}x$h via ${gpu.label}; compile ${System.currentTimeMillis() - tc}ms, ${compiled.glsl.length / 1024}KB")
        val basis = cameraBasis(sc.camera)
        try {
            val tr = Tracer(sc, compiled, gpu).run(w, h, deadlineMs, sc.particles.isNotEmpty(), notes)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(tr.argb, 0, w, 0, 0, w, h)
            val notes2 = ArrayList(tr.notes)
            // ---- 3+4. particles ------------------------------------------
            // projected, depth-tested, drawn on top
            if (sc.particles.isNotEmpty() && tr.depth != null) drawParticles(sc, out, tr.depth, tr.dw, tr.dh, basis, notes2, path)
            val stats = Stats3D(tr.spp, System.currentTimeMillis() - t0, w, h, tr.skyFraction, tr.meanLum, tr.exposure, notes2, tr.problems)
            return Result(out, stats)
        } finally {
            gpu.close()
        }
    }

    // ---- 3D particles: simulate in world space, project, depth test ----------
    private fun drawParticles(sc: Scene3D, out: Bitmap, depth: FloatArray, dw: Int, dh: Int, b: CamBasis, notes: MutableList<String>, path: String) {
        val w = out.width; val h = out.height
        val c = sc.camera
        val fwd = b.f
        // simulation box: in front of the camera, ~30 m deep
        val ctr = c.pos + fwd * 14f
        val bounds = floatArrayOf(ctr.x - 22f, sc.groundAt(ctr.x, ctr.z) - 0.5f, ctr.z - 22f, ctr.x + 22f, max(c.pos.y, ctr.y) + 14f, ctr.z + 22f)
        val world = World3D(bounds) { x, z -> sc.groundAt(x, z) }
        val specs = sc.particles.mapIndexed { i, pj ->
            // 2D-tuned presets use canvas heights; in 3D one canvas height = 8 m
            ParticleParser.parse(pj, "$path.particles[$i]", diag, ScaledWorld(world, 8f), sc.seed + i)
        }
        val frame = ParticleSim(ScaledWorld(world, 8f), emptyList()).run(specs)
        notes.addAll(frame.notes)
        val p = frame.p
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { maskFilter = BlurMaskFilter(3f, BlurMaskFilter.Blur.NORMAL) }
        val focal = h / 2f / b.tanHalf
        var drawn = 0
        for (i in 0 until p.count) {
            if (p.state[i] == 2.toByte()) continue
            val s = frame.systems[p.group[i]]
            val rel = Vec3(p.x[i], p.y[i], p.z[i]) - c.pos
            val zc = rel dot fwd
            if (zc < 0.15f) continue
            val sx = w / 2f + (rel dot b.r) / zc * focal
            val sy = h / 2f - (rel dot b.u) / zc * focal
            if (sx < -20 || sy < -20 || sx > w + 20 || sy > h + 20) continue
            // depth test against the scene (half-res depth, metres along the view axis)
            val di = (sx / w * dw).toInt().coerceIn(0, dw - 1); val dj = (sy / h * dh).toInt().coerceIn(0, dh - 1)
            if (zc > depth[dj * dw + di] + 0.05f) continue
            val worldSize = ParticleSim.drawSize(s, p, i) * 0.004f
            var r = worldSize * focal / zc
            val a = ParticleSim.drawAlpha(s, p, i)
            if (a <= 0.01f) continue
            val col = ParticleSim.drawColor(s, p, i)
            val near = zc < 2.5f
            val pt = if (near) blurPaint else paint
            // very near flakes become soft bokeh discs, far ones at least a pixel
            if (near) r *= 1.6f
            r = r.coerceIn(0.35f, h * 0.05f)
            pt.color = Colors.withAlpha(col, a * (if (near) 0.5f else 1f) * min(1f, r * 1.5f))
            when (s.appearance.type) {
                "streak", "spark" -> {
                    val ex = max(s.exposure, 0.01f)
                    val e = Vec3(p.x[i] - p.vx[i] * ex, p.y[i] - p.vy[i] * ex, p.z[i] - p.vz[i] * ex) - c.pos
                    val ez = max(0.15f, e dot fwd)
                    val ex2 = w / 2f + (e dot b.r) / ez * focal; val ey2 = h / 2f - (e dot b.u) / ez * focal
                    pt.strokeWidth = max(0.6f, r * 0.6f); pt.style = Paint.Style.STROKE; pt.strokeCap = Paint.Cap.ROUND
                    canvas.drawLine(sx, sy, ex2, ey2, pt)
                    pt.style = Paint.Style.FILL
                }
                else -> canvas.drawCircle(sx, sy, r, pt)
            }
            drawn++
        }
        if (drawn == 0 && p.count > 0) notes.add("no 3D particles in view")
    }

    // 2D-tuned presets speak canvas heights; scale them to metres
    private class ScaledWorld(val inner: World3D, override val unit: Float) : baby.bot.draw.particles.ParticleWorld {
        override val is3D = true
        override val bounds = inner.bounds
        override fun groundAt(x: Float, z: Float): Float? = inner.groundAt(x, z)
    }

    // ---- GPU back ends -----------------------------------------------------
    // (GlGpu, the GLES one, lives in Gl3.kt)
    // AGSL RuntimeShader through HWUI (fallback; compiles on the UI's render thread)
    private class HwuiGpu(private val shader: RuntimeShader) : Gpu3 {
        override val label = "HWUI"
        override val assets = false
        private val t = TileGpu(512)
        override fun u(name: String, vararg v: Float) {
            // GLES-only uniforms (model jitter etc.) don't exist in the AGSL program
            if (name == "uJit" || name == "uLens") return
            when (v.size) {
                1 -> shader.setFloatUniform(name, v[0])
                2 -> shader.setFloatUniform(name, v[0], v[1])
                3 -> shader.setFloatUniform(name, v[0], v[1], v[2])
                else -> shader.setFloatUniform(name, v[0], v[1], v[2], v.getOrElse(3) { 0f })
            }
        }
        override fun draw(w: Int, h: Int) = t.draw(shader, w, h)
        override fun close() = t.close()
    }

    // ---- one reusable offscreen HWUI target ---------------------------------
    private class TileGpu(val max: Int) {
        private var reader: ImageReader? = null
        private var renderer: HardwareRenderer? = null
        private var size = 0
        private val node = RenderNode("babydraw3d")
        private val paint = Paint()

        private fun ensure(s: Int) {
            if (reader != null && size >= s) return
            close()
            size = maxOf(s, 128)
            val r = ImageReader.newInstance(size, size, PixelFormat.RGBA_8888, 2, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)
            val hr = HardwareRenderer()
            hr.setSurface(r.surface)
            hr.isOpaque = false
            hr.setContentRoot(node)
            reader = r; renderer = hr
        }

        fun draw(shader: RuntimeShader, w: Int, h: Int): IntArray {
            ensure(maxOf(w, h))
            node.setPosition(0, 0, size, size)
            val c = node.beginRecording(size, size)
            c.drawColor(0, android.graphics.BlendMode.CLEAR)
            paint.shader = shader
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            node.endRecording()
            renderer!!.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            var img = reader!!.acquireNextImage()
            var tries = 0
            while (img == null && tries++ < 200) { Thread.sleep(5); img = reader!!.acquireLatestImage() }
            if (img == null) throw DrawException("GPU produced no frame for the 3D render")
            img.use { im ->
                val hb = im.hardwareBuffer ?: throw DrawException("no GPU buffer")
                hb.use { buf ->
                    val hw = Bitmap.wrapHardwareBuffer(buf, ColorSpace.get(ColorSpace.Named.SRGB)) ?: throw DrawException("could not read GPU buffer")
                    val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                    hw.recycle()
                    val px = IntArray(w * h)
                    sw.getPixels(px, 0, w, 0, 0, w, h)
                    sw.recycle()
                    return px
                }
            }
        }

        fun close() {
            try { renderer?.destroy() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            renderer = null; reader = null
        }
    }
}
