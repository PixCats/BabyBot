package baby.bot.draw

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import baby.bot.draw.chart.ChartBuilder
import baby.bot.draw.core.Box
import baby.bot.draw.core.Colors
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.ImageNode
import baby.bot.draw.core.JV
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.Limits
import baby.bot.draw.core.Normalizer
import baby.bot.draw.core.PaintSpec
import baby.bot.draw.core.Scene
import baby.bot.draw.core.SceneBuilder
import baby.bot.draw.layout.LayoutEngine
import baby.bot.draw.render.Effects
import baby.bot.draw.render.Encoder
import baby.bot.draw.render.FontRegistry
import baby.bot.draw.render.Format
import baby.bot.draw.render.GpuRenderer
import baby.bot.draw.render.Paints
import baby.bot.draw.render.Recorder
import baby.bot.draw.render.TextEngine
import baby.bot.draw.render.FaceFinder
import baby.bot.draw.core.EllipseNode
import baby.bot.draw.core.GroupNode
import baby.bot.draw.core.Node
import baby.bot.draw.core.ParticlesNode
import baby.bot.draw.core.RectNode
import baby.bot.draw.core.Scene3DNode
import baby.bot.draw.core.ShapeNode
import baby.bot.draw.layout.FaceProvider
import baby.bot.draw.particles.Collider2D
import baby.bot.draw.particles.ParticleParser
import baby.bot.draw.particles.ParticleSim
import baby.bot.draw.particles.World2D
import baby.bot.draw.three.Renderer3D
import baby.bot.draw.three.Scene3DParser
import androidx.annotation.RequiresApi
import baby.bot.draw.core.get
import baby.bot.draw.core.str
import baby.bot.draw.report.RenderReport
import baby.bot.draw.report.Reporter
import baby.bot.draw.svg.SvgImporter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ============================================================
// BabyDraw - public entry point of the engine.
//
//   prepare(raw)   model text (JSON scene or SVG) -> canonical JSON
//   render(...)    canonical JSON -> file bytes + preview + report
//   outline(...)   layout only -> compact id map (for inspect)
//
// Blocking calls: run them off the main thread. The engine never
// touches the network or files; images come in through ImageResolver.
// ============================================================

fun interface ImageResolver {
    fun resolve(ref: String): Bitmap?
}

class DrawRequest(
    val width: Int? = null,
    val height: Int? = null,
    val format: Format = Format.JPG,
    val quality: Int = 92,
    val drawingId: String? = null,
    val embedScene: Boolean = true,
    val previewLongEdge: Int = 1536,
    val timeoutMs: Long = 30_000
)

class DrawOutput(
    val fileBytes: ByteArray,
    val previewJpeg: ByteArray,
    val width: Int,
    val height: Int,
    val format: Format,
    val report: RenderReport,
    val millis: Long,
    // asset sources to credit next to the image ("Powered by Poly Haven", terrain data)
    val credits: List<String> = emptyList()
)

class DrawException(msg: String) : Exception(msg)

@RequiresApi(33)
class BabyDraw(context: Context, private val limits: Limits = Limits()) {

    private val app = context.applicationContext
    val fonts: FontRegistry by lazy { FontRegistry(app) }

    // free CC0 assets for 3D scenes (network, image decoder, place search, cache)
    init { baby.bot.draw.assets.AndroidAssets.install(app) }

    // ---- input -------------------------------------------------------

    fun prepare(raw: String, diag: Diagnostics): JV.Obj? {
        if (raw.length > limits.maxJsonChars) {
            diag.error("", "too_big", "Scene is ${raw.length / 1024}KB - the limit is ${limits.maxJsonChars / 1024}KB.", "simplify the drawing")
            return null
        }
        val svgAt = raw.indexOf("<svg", ignoreCase = true)
        val jsonAt = raw.indexOf('{')
        val obj = if (svgAt >= 0 && (jsonAt < 0 || svgAt < jsonAt)) SvgImporter(diag).import(raw.substring(svgAt))
        else LenientJson.parseObject(raw, diag)
        obj ?: return null
        return Normalizer.normalize(obj, diag)
    }

    // ---- render ------------------------------------------------------

    fun render(canonical: JV.Obj, req: DrawRequest, resolver: ImageResolver?, diag: Diagnostics): DrawOutput {
        val t0 = System.currentTimeMillis()
        val builder = SceneBuilder(diag, limits)
        val scene = builder.build(canonical)

        val images = HashMap(resolveImages(scene, resolver, diag))
        val faceCache = HashMap<String, List<Box>>()
        val needFaces = scene.allNodes().any { it.faceAnchor != null }
        val faces = FaceProvider { src ->
            if (!needFaces) emptyList() else faceCache.getOrPut(src) { images[src]?.let { FaceFinder.find(it) } ?: emptyList() }
        }

        val size = outputSize(scene, req, diag)
        val s = size.scale
        val textEngine = TextEngine(fonts, s)
        LayoutEngine(textEngine, diag, ChartBuilder(textEngine) { v, p -> builder.color(v, p) }, faces).layout(scene)

        val info = ArrayList<String>(size.notes)
        val extraProblems = ArrayList<String>()
        val credits = LinkedHashSet<String>()
        simulateParticles(scene, diag, info)
        // 3D scenes render to bitmaps at their final output size
        val has3D = scene.allNodes().any { it is Scene3DNode && it.visible }
        val deadline = t0 + if (has3D) maxOf(req.timeoutMs, 90_000L) else req.timeoutMs
        if (has3D) render3D(scene, s, images, deadline, diag, info, extraProblems, credits)

        val paints = Paints(s, images, scene.seed)
        val effects = Effects(s, scene.seed)
        val recorder = Recorder(scene, s, size.offX, size.offY, size.w, size.h, textEngine, paints, effects, images)
        val bmp: Bitmap = try {
            val root = recorder.recordRoot()
            // the 2D composite is quick; after a long 3D render give it its own time
            GpuRenderer.render(root, size.w, size.h, if (has3D) maxOf(deadline, System.currentTimeMillis() + 30_000L) else deadline)
        } catch (e: OutOfMemoryError) {
            throw DrawException("Not enough memory for ${size.w}x${size.h} on this phone - try a smaller width/height.")
        } catch (e: DrawException) {
            throw e
        } catch (e: Exception) {
            throw DrawException("Rendering failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            images.keys.filter { it.startsWith("scene3d:") }.forEach { k -> images[k]?.let { if (!it.isRecycled) it.recycle() } }
        }

        try {
            val flat = flattenColor(scene)
            val blank = scene.root.children.isNotEmpty() && isBlank(bmp)
            val sampler: (Box, Int) -> Int? = { b, textColor -> sampleBackground(bmp, b, textColor, s, size.offX, size.offY) }
            val millisRender = System.currentTimeMillis() - t0
            val report = Reporter.build(scene, size.w, size.h, millisRender, blank, sampler, extraProblems, info)
            val sceneJson = if (req.embedScene && req.format == Format.PNG) canonical.toJson(false) else null
            val file = Encoder.encode(bmp, req.format, req.quality, flat, req.drawingId, sceneJson)
            val preview = Encoder.preview(bmp, req.previewLongEdge, flat)
            return DrawOutput(file, preview, size.w, size.h, req.format, report, System.currentTimeMillis() - t0, credits.toList())
        } finally {
            bmp.recycle()
        }
    }

    // ---- particles (2D) ------------------------------------------------
    private fun simulateParticles(scene: Scene, diag: Diagnostics, info: MutableList<String>) {
        val nodes = scene.allNodes()
        val systems = nodes.filterIsInstance<ParticlesNode>().filter { it.visible }
        if (systems.isEmpty()) return
        var total = 0
        for (pn in systems) {
            val ob = pn.rootBounds ?: Box(pn.box.x, pn.box.y, pn.box.w, pn.box.h)
            val area = maxOf(1f, ob.area())
            val with = when (val c = pn.spec["collide"]) {
                is JV.Obj -> when (val w = c["with"]) { is JV.Arr -> w.list.mapNotNull { it.str() }; is JV.Str -> listOf(w.v); else -> listOf("ground", "all") }
                is JV.Str -> listOf("ground", "all")
                else -> emptyList()
            }
            val colliders = ArrayList<Collider2D>()
            for (n in nodes) {
                if (n === pn || !n.visible || n.id == "root") continue
                val b = n.rootBounds ?: continue
                val named = n.id in with
                val eligible = (n is RectNode || n is EllipseNode || n is ShapeNode || (n is GroupNode && n.fill != null)) && b.area() < area * 0.4f && n.fill != null
                if (named || ("all" in with && eligible)) colliders.add(Collider2D(n.id, b.x - ob.x, b.y - ob.y, b.w, b.h, n is EllipseNode))
            }
            val missing = with.filter { it != "all" && it != "ground" && nodes.none { n -> n.id == it } }
            if (missing.isNotEmpty()) diag.warn("${pn.path}.collide", "unknown_collider", "collide.with: no node with id ${missing.joinToString { "'$it'" }}.", "use node ids, 'ground' or 'all'")
            val world = World2D(ob.w, ob.h, colliders, ground = "ground" in with || "all" in with)
            try {
                val spec = ParticleParser.parse(pn.spec, pn.path, diag, world, scene.seed + pn.id.hashCode())
                val fr = ParticleSim(world, colliders).run(listOf(spec))
                pn.frame = fr
                total += fr.p.count
                info.addAll(fr.notes)
            } catch (e: Exception) {
                diag.warn(pn.path, "particles_failed", "Particles '${pn.id}' failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        info.add("$total particles")
    }

    // ---- 3D ---------------------------------------------------------------
    private fun render3D(scene: Scene, s: Float, images: HashMap<String, Bitmap>, deadline0: Long, diag: Diagnostics, info: MutableList<String>, problems: MutableList<String>, credits: MutableSet<String>) {
        var deadline = deadline0
        for (n in scene.allNodes()) {
            if (n !is Scene3DNode || !n.visible) continue
            var w = (n.box.w * s).roundToInt().coerceAtLeast(16)
            var h = (n.box.h * s).roundToInt().coerceAtLeast(16)
            // 3D is expensive per pixel: above ~3.7 MP render smaller and scale up
            val maxPx = 2560L * 1440L
            if (w.toLong() * h > maxPx) {
                val k = sqrt(maxPx.toDouble() / (w.toLong() * h))
                w = (w * k).roundToInt(); h = (h * k).roundToInt()
                info.add("3D rendered at ${w}x$h and scaled up")
            }
            try {
                val tp = System.currentTimeMillis()
                val sc = Scene3DParser.parse(n.spec, n.path, diag, scene.seed, w.toFloat() / h)
                // first-time asset downloads don't eat the render's time budget
                val parseMs = System.currentTimeMillis() - tp
                if (parseMs > 1500) { deadline += parseMs; info.add("assets loaded in ${parseMs / 100 / 10.0}s") }
                credits.addAll(sc.assets.credits)
                val res = Renderer3D(diag).render(sc, w, h, deadline, n.path)
                images["scene3d:${n.id}"] = res.bitmap
                val st = res.stats
                n.stats = "3D '${n.id}': ${st.width}x${st.height}, ${st.spp} samples, ${st.millis}ms, ${sc.objects.size} objects, ${sc.lights.size} lights"
                info.add(n.stats!!)
                info.addAll(st.notes.take(6))
                n.problems = st.problems
                st.problems.forEach { problems.add("'${n.id}': $it") }
            } catch (e: DrawException) {
                problems.add("'${n.id}': ${e.message}")
            } catch (e: OutOfMemoryError) {
                problems.add("'${n.id}': not enough memory for the 3D render - use a smaller size")
            } catch (e: Exception) {
                android.util.Log.e("BabyDraw", "3D failed", e)
                problems.add("'${n.id}': 3D render failed (${e.javaClass.simpleName}: ${e.message?.take(120)})")
            }
        }
    }

    // Layout only - used by inspect_drawing so the model can see ids/boxes
    // of an older drawing without rendering it again.
    fun outline(canonical: JV.Obj, diag: Diagnostics): String {
        val builder = SceneBuilder(diag, limits)
        val scene = builder.build(canonical)
        val te = TextEngine(fonts, 1f)
        LayoutEngine(te, diag, ChartBuilder(te) { v, p -> builder.color(v, p) }).layout(scene)
        val r = Reporter.build(scene, scene.canvasW.roundToInt(), scene.canvasH.roundToInt(), 0, false, null)
        return "canvas ${scene.canvasW.roundToInt()}x${scene.canvasH.roundToInt()}\n" + r.idMap +
            if (r.problems.isNotEmpty()) "\nProblems:\n- " + r.problems.joinToString("\n- ") else ""
    }

    // ---- helpers -----------------------------------------------------

    private fun resolveImages(scene: Scene, resolver: ImageResolver?, diag: Diagnostics): Map<String, Bitmap> {
        val refs = LinkedHashSet<String>()
        val nodes = scene.allNodes()
        fun paintRef(p: PaintSpec?) { if (p is PaintSpec.ImageFill) refs.add(p.ref) }
        for (n in nodes) {
            if (n is ImageNode && n.src.isNotEmpty()) refs.add(n.src)
            paintRef(n.fill); paintRef(n.stroke?.paint)
        }
        paintRef(scene.bg)
        val out = HashMap<String, Bitmap>()
        for (r in refs.take(limits.maxImages)) {
            val bmp = try { resolver?.resolve(r) } catch (e: Exception) { null }
            if (bmp == null) {
                diag.warn("image", "image_missing", "Image '$r' not available - drew a placeholder.",
                    "use attachment:0 (user's latest photo), generated:last or drawing:<id>")
                continue
            }
            out[r] = downscale(bmp, 4096)
        }
        for (n in nodes) if (n is ImageNode) out[n.src]?.let { n.intrinsicW = it.width.toFloat(); n.intrinsicH = it.height.toFloat() }
        return out
    }

    private fun downscale(b: Bitmap, maxSide: Int): Bitmap {
        val long = max(b.width, b.height)
        if (long <= maxSide) return b
        val k = maxSide.toFloat() / long
        return Bitmap.createScaledBitmap(b, (b.width * k).roundToInt().coerceAtLeast(1), (b.height * k).roundToInt().coerceAtLeast(1), true)
    }

    private class Size(val w: Int, val h: Int, val scale: Float, val offX: Float, val offY: Float, val notes: List<String>)

    private fun outputSize(scene: Scene, req: DrawRequest, diag: Diagnostics): Size {
        val cw = scene.canvasW; val ch = scene.canvasH
        val notes = ArrayList<String>()
        var w: Int; var h: Int
        when {
            req.width != null && req.height != null -> { w = req.width; h = req.height }
            req.width != null -> { w = req.width; h = (req.width * ch / cw).roundToInt() }
            req.height != null -> { h = req.height; w = (req.height * cw / ch).roundToInt() }
            else -> {
                // default: the canvas size, kept between 512 and 4096 on the long edge
                val long = max(cw, ch)
                val k = when { long < 512f -> 512f / long; long > 4096f -> 4096f / long; else -> 1f }
                w = (cw * k).roundToInt(); h = (ch * k).roundToInt()
            }
        }
        w = w.coerceAtLeast(16); h = h.coerceAtLeast(16)
        // hard caps
        var shrink = 1.0
        shrink = minOf(shrink, limits.maxSide.toDouble() / w, limits.maxSide.toDouble() / h)
        shrink = minOf(shrink, sqrt(limits.maxPixels.toDouble() / (w.toLong() * h)))
        // memory: final bitmap + one tile copy + encode buffers
        val avail = try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
        } catch (_: Exception) { Long.MAX_VALUE }
        val need = w.toLong() * h * 4L * 3L
        if (need > avail / 2) shrink = minOf(shrink, sqrt((avail / 2).toDouble() / need))
        if (shrink < 1.0) {
            val ow = w; val oh = h
            w = (w * shrink).toInt().coerceAtLeast(16); h = (h * shrink).toInt().coerceAtLeast(16)
            notes.add("output reduced from ${ow}x$oh to ${w}x$h (device/engine limit)")
        }
        val sx = w / cw; val sy = h / ch
        val s = minOf(sx, sy)
        val offX = (w - cw * s) / 2f; val offY = (h - ch * s) / 2f
        if (abs(sx - sy) / maxOf(sx, sy) > 0.01f) {
            diag.info("output", "letterbox", "Requested ${w}x$h has a different aspect than the canvas ${cw.roundToInt()}x${ch.roundToInt()} - letterboxed.")
        }
        return Size(w, h, s, offX, offY, notes)
    }

    private fun flattenColor(scene: Scene): Int {
        val bg = scene.bg ?: return Colors.WHITE
        val c = bg.mainColor() ?: return Colors.WHITE
        return if (Colors.alpha(c) < 128) Colors.WHITE else c
    }

    private fun isBlank(b: Bitmap): Boolean {
        val first = b.getPixel(b.width / 2, b.height / 2)
        for (i in 0 until 9) for (j in 0 until 9) {
            val p = b.getPixel(((i + 0.5f) / 9 * b.width).toInt().coerceIn(0, b.width - 1), ((j + 0.5f) / 9 * b.height).toInt().coerceIn(0, b.height - 1))
            if (abs(Colors.red(p) - Colors.red(first)) > 3 || abs(Colors.green(p) - Colors.green(first)) > 3 ||
                abs(Colors.blue(p) - Colors.blue(first)) > 3 || abs(Colors.alpha(p) - Colors.alpha(first)) > 3) return false
        }
        return true
    }

    // Average colour of pixels in the text box that are NOT text-coloured.
    private fun sampleBackground(b: Bitmap, box: Box, textColor: Int, s: Float, offX: Float, offY: Float): Int? {
        val x0 = (offX + box.x * s).toInt(); val y0 = (offY + box.y * s).toInt()
        val x1 = (offX + box.right * s).toInt(); val y1 = (offY + box.bottom * s).toInt()
        if (x1 <= x0 || y1 <= y0) return null
        var r = 0L; var g = 0L; var bl = 0L; var n = 0
        for (i in 0 until 14) for (j in 0 until 7) {
            val x = (x0 + (x1 - x0) * (i + 0.5f) / 14).toInt(); val y = (y0 + (y1 - y0) * (j + 0.5f) / 7).toInt()
            if (x < 0 || y < 0 || x >= b.width || y >= b.height) continue
            val p = b.getPixel(x, y)
            val dr = Colors.red(p) - Colors.red(textColor); val dg = Colors.green(p) - Colors.green(textColor); val db = Colors.blue(p) - Colors.blue(textColor)
            if (dr * dr + dg * dg + db * db < 70 * 70) continue
            r += Colors.red(p); g += Colors.green(p); bl += Colors.blue(p); n++
        }
        if (n < 6) return null
        return Colors.argb(255, (r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
    }
}
