package baby.bot.app.tools.builtin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.search.SearchOrchestrator
import baby.bot.app.model.SearchDepth
import baby.bot.app.model.SearchIntent
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.reference.Img
import baby.bot.draw.reference.Measurement
import baby.bot.draw.reference.Reference
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.roundToInt

// ============================================================
// reference: look at real things as NUMBERS so any model (even without
// vision) can build them accurately - and check its own render.
//   find     web search for reference pictures (working material only,
//            never shown to the user, never used as the result)
//   measure  silhouette, proportions, profiles, wheels of an image
//   compare  our drawing vs the reference: match % and what differs
//   trace    the user's OWN photo -> editable vector drawing
// ============================================================

class ReferenceTool : Tool {
    override val name = "reference"

    override val description =
        "Reference images for BabyDraw, measured as numbers. action=find (query) searches the web for reference pictures (e.g. 'Range Rover Evoque side view'); " +
        "action=measure (image='search:1' | 'attachment:0' | 'drawing:<id>') returns bbox, aspect ratio, top/bottom silhouette profiles, wheel circles and a ready 'car profile' for gen:car; " +
        "action=compare (drawing='<id>', image=reference) scores how close your render is and lists the biggest differences; " +
        "action=trace (image='attachment:0', colors=8) turns the user's own photo into an editable vector drawing. " +
        "References are working material: never show them as your result, and never trace web images. Max 3 adjust rounds."

    override val parameters: JsonObject = schema {
        stringParam("action", "find | measure | compare | trace", required = true)
        stringParam("query", "find: what to look for; add 'side view' / 'white background' for clean silhouettes.", required = false)
        stringParam("image", "search:N (from find), attachment:0, generated:last or drawing:<id>.", required = false)
        stringParam("drawing", "compare: your drawing id (default: latest).", required = false)
        intParam("colors", "trace: palette size 4-16 (default 8).", required = false)
    }

    internal class Found(val url: String, val host: String, val title: String)
    companion object {
        @Volatile private var found: List<Found> = emptyList()
        @Volatile private var lastRef: Measurement? = null
        @Volatile private var lastRefLabel: String = ""

        /** Pictures of something on the web (addresses only). */
        internal suspend fun search(ctx: Context, q: String): List<Found> {
            val digest = SearchOrchestrator.orchestrate(ctx, StateManager.activeConversationId.value ?: "default", q, SearchIntent.GENERAL, SearchDepth.QUICK)
            return digest.images.mapNotNull { im ->
                val host = try { URL(im.sourceUrl ?: im.url).host.removePrefix("www.") } catch (_: Exception) { "" }
                if (im.url.startsWith("http")) Found(im.url, host, im.title ?: "") else null
            }.distinctBy { it.url }.take(8)
        }

        internal fun download(url: String): Bitmap? = try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) BabyBot")
            c.instanceFollowRedirects = true
            val bytes = c.inputStream.use { ins ->
                val buf = java.io.ByteArrayOutputStream()
                val b = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = ins.read(b); if (n < 0) break
                    total += n; if (total > 8 * 1024 * 1024) break
                    buf.write(b, 0, n)
                }
                buf.toByteArray()
            }
            c.disconnect()
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var sample = 1
            while (max(o.outWidth, o.outHeight) / sample > 1400) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Exception) { Log.w("ReferenceTool", "download failed: ${e.message}"); null }

        internal fun toImg(b: Bitmap, maxSide: Int = 512): Img {
            val long = max(b.width, b.height)
            val k = if (long > maxSide) maxSide.toFloat() / long else 1f
            val w = (b.width * k).roundToInt().coerceAtLeast(8); val h = (b.height * k).roundToInt().coerceAtLeast(8)
            val s = if (k < 1f) Bitmap.createScaledBitmap(b, w, h, true) else b
            val sw = if (s.config == Bitmap.Config.HARDWARE) s.copy(Bitmap.Config.ARGB_8888, false) else s
            val px = IntArray(sw.width * sw.height)
            sw.getPixels(px, 0, sw.width, 0, 0, sw.width, sw.height)
            return Img(sw.width, sw.height, px)
        }
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        drawUnavailable()?.let { return it }
        if (Build.VERSION.SDK_INT < 33) return "BabyDraw needs Android 13."
        return when (args.stringArg("action")?.trim()?.lowercase()) {
            "find", "search" -> find(ctx, args)
            "measure" -> {
                val ref = args.stringArg("image") ?: "search:1"
                val bmp = load(ctx, ref) ?: return "ERROR: couldn't load '$ref'. Use search:N after action=find, or attachment:0."
                val m = withContext(Dispatchers.Default) { Reference.measure(toImg(bmp)) }
                lastRef = m; lastRefLabel = ref
                val host = if (ref.startsWith("search:")) found.getOrNull(ref.substringAfter(':').toIntOrNull()?.minus(1) ?: 0)?.host else null
                m.report("reference $ref" + (host?.let { " ($it)" } ?: "")) +
                    if (m.sil.quality < 0.5f) "\nLow quality - try another image (search:2, search:3...)." else ""
            }
            "compare" -> {
                val store = DrawHost.store(ctx)
                val id = args.stringArg("drawing")?.removePrefix("drawing:")?.trim()?.takeIf { it.isNotEmpty() } ?: store.last() ?: return "ERROR: no drawing to compare."
                val ours = load(ctx, "drawing:$id") ?: return "ERROR: drawing '$id' has no preview yet."
                val refM = args.stringArg("image")?.let { r -> load(ctx, r)?.let { b -> withContext(Dispatchers.Default) { Reference.measure(toImg(b)) } } } ?: lastRef
                    ?: return "ERROR: measure a reference first (action=measure) or pass image=."
                val om = withContext(Dispatchers.Default) { Reference.measure(toImg(ours)) }
                "compare drawing '$id' vs ${args.stringArg("image") ?: lastRefLabel}: " + Reference.compare(om, refM) +
                    "\nOur silhouette quality ${Measurement.pct(om.sil.quality)} (a plain background behind the object measures best)."
            }
            "trace" -> trace(ctx, args)
            else -> "ERROR: action must be find, measure, compare or trace."
        }
    }

    private suspend fun find(ctx: Context, args: JsonObject): String {
        val q = args.stringArg("query")?.trim()?.takeIf { it.isNotEmpty() } ?: return "ERROR: find needs a query."
        val list = try { search(ctx, q) } catch (e: Exception) { return "ERROR: search failed (${e.message})." }
        found = list
        if (list.isEmpty()) return "No reference images found for '$q'. Try other words (model name + 'side view' / 'press photo')."
        return "Reference images (working material - not shown to the user):\n" +
            list.mapIndexed { i, f -> "search:${i + 1}  ${f.host}  ${f.title.take(70)}" }.joinToString("\n") +
            "\nNext: reference(action='measure', image='search:1'). If the user later sees the result, credit 'reference: <host>'."
    }

    @androidx.annotation.RequiresApi(33)
    private suspend fun trace(ctx: Context, args: JsonObject): String {
        val ref = args.stringArg("image") ?: "attachment:0"
        if (!ref.startsWith("attachment")) return "ERROR: trace only works on the user's own photos (attachment:N) - web images are references, not material to copy."
        val bmp = load(ctx, ref) ?: return "ERROR: no attached photo found ($ref)."
        val k = (args.intArg("colors") ?: 8).coerceIn(4, 16)
        val img = toImg(bmp, 384)
        val regions = withContext(Dispatchers.Default) { Reference.trace(img, k) }
        if (regions.isEmpty()) return "ERROR: nothing to trace."
        val nodes = JV.Arr()
        nodes.list.add(JV.Obj(linkedMapOf("type" to JV.Str("rect"), "id" to JV.Str("bg"), "w" to JV.Str("100%"), "h" to JV.Str("100%"), "fill" to JV.Str(hex(regions.first().color)))))
        regions.take(260).forEachIndexed { i, r ->
            nodes.list.add(JV.Obj(linkedMapOf("type" to JV.Str("path"), "id" to JV.Str("r$i"), "d" to JV.Str(r.path), "fill" to JV.Str(hex(r.color)))))
        }
        val scene = JV.Obj(linkedMapOf("canvas" to JV.Obj(linkedMapOf("w" to JV.Num(img.w.toDouble()), "h" to JV.Num(img.h.toDouble()))), "nodes" to nodes))
        val diag = Diagnostics()
        val canonical = DrawHost.engine(ctx).prepare(scene.toJson(false), diag) ?: return "ERROR: trace produced an unreadable scene."
        val id = DrawHost.store(ctx).newId()
        val st = DrawHost.Settings(max(bmp.width, 1080).coerceAtMost(3000), null, baby.bot.draw.render.Format.PNG, 92, "traced")
        DrawHost.currentTurn().drawingThisTurn = id
        return "Traced the photo into ${regions.size.coerceAtMost(260)} vector regions (k=$k).\n" + DrawHost.renderAndDeliver(ctx, id, canonical, st, diag, "traced")
    }

    private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

    @androidx.annotation.RequiresApi(33)
    private suspend fun load(ctx: Context, ref: String): Bitmap? {
        val r = ref.trim()
        if (r.startsWith("search:")) {
            val i = (r.substringAfter(':').toIntOrNull() ?: 1) - 1
            val f = found.getOrNull(i) ?: return null
            return withContext(Dispatchers.IO) { download(f.url) }
        }
        return withContext(Dispatchers.IO) { DrawHost.resolveImage(ctx, r) }
    }
}
