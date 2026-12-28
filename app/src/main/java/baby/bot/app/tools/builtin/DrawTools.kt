package baby.bot.app.tools.builtin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import baby.bot.app.managers.DrawSettings
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.FileWriter
import baby.bot.draw.BabyDraw
import baby.bot.draw.DrawException
import baby.bot.draw.DrawOutput
import baby.bot.draw.DrawRequest
import baby.bot.draw.ImageResolver
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.JV
import baby.bot.draw.edit.Edits
import baby.bot.draw.edit.FileSceneStore
import baby.bot.draw.registry.Presets
import baby.bot.draw.registry.Registry
import baby.bot.draw.render.Format
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32

// ============================================================
// BabyDraw tools - the AI draws by writing a scene, the phone renders
// it on the GPU (baby.bot.draw engine, Android 13+):
//   draw             new drawing from a scene (JSON 2D/3D, or SVG)
//   edit_drawing     patch a stored drawing by node id and/or re-export
//   inspect_drawing  see ids/boxes (or the full scene) of a drawing
//   draw_catalog     full parameter specs from the registries
//   reference        find / measure / compare / trace reference images
//
// One file per drawing in Downloads/BabyBot/drawings/ (edits overwrite
// it) and ONE preview per drawing in the chat: a new render replaces
// the previous preview message.
//
// Loop guard (per drawing, per user message):
//   clean report        -> "Report OK - STOP"
//   no visible change   -> 2 in a row stop the loop
//   hard cap            -> 3 renders; then the best version is kept
// ============================================================

// Small models often pass the scene / ops as a raw JSON object or array
// instead of a string - accept both (stringArg would throw on an object).
private fun JsonObject.jsonTextArg(key: String): String? {
    if (!has(key)) return null
    val e = get(key)
    if (e == null || e.isJsonNull) return null
    return if (e.isJsonPrimitive) e.asString else e.toString()
}

private fun JsonObject.flagArg(key: String): Boolean {
    if (!has(key)) return false
    val e = get(key)
    if (e == null || e.isJsonNull) return false
    return try { e.asString.trim().lowercase() in setOf("true", "1", "yes", "y") } catch (_: Exception) { false }
}

internal fun drawUnavailable(): String? = when {
    Build.VERSION.SDK_INT < 33 -> "BabyDraw needs Android 13 or newer - it is not available on this phone."
    !DrawSettings.drawAllowed() -> "On-device drawing is turned off (Settings > Image creation is set to 'Image backend only'). Use generate_image, or tell the user how to switch it back."
    else -> null
}

@RequiresApi(33)
object DrawHost {

    private const val TAG = "DrawHost"
    private const val LOOKBACK = 6
    private const val SUBDIR = "drawings"
    const val MAX_RENDERS_PER_TURN = 3
    const val CAPTION = "drawn on device · BabyDraw"

    @Volatile private var engine: BabyDraw? = null
    @Volatile private var store: FileSceneStore? = null

    fun engine(ctx: Context): BabyDraw = engine ?: synchronized(this) {
        engine ?: BabyDraw(ctx.applicationContext).also {
            engine = it
            Presets.dir = File(ctx.applicationContext.filesDir, "babydraw_presets").apply { mkdirs() }
        }
    }

    fun store(ctx: Context): FileSceneStore = store ?: synchronized(this) {
        store ?: FileSceneStore(File(ctx.applicationContext.filesDir, "babydraw")).also { store = it }
    }

    // ---- per user-message loop guard ----------------------------------
    class Turn(val userMsgId: Long) {
        val renders = HashMap<String, Int>()
        val sameInARow = HashMap<String, Int>()
        val lastHash = HashMap<String, Long>()
        val best = HashMap<String, IntArray>()       // drawing -> [version, problems]
        var drawingThisTurn: String? = null
        val stopped = HashSet<String>()
        // draw_catalog loop guard: models re-run the same asset searches over and over
        var catalogCalls = 0
        var assetSearches = 0                               // new searches only (a plan: one per new part)
        var catalogRepeats = 0                              // answers given again
        val planParts = LinkedHashMap<String, String>()     // scene part -> its plan lines (plans merge)
        val catalogSeen = HashMap<String, String>()          // normalised query -> short result
        val assetIds = LinkedHashSet<String>()              // every asset id shown this message
    }
    @Volatile private var turn: Turn? = null

    fun currentTurn(): Turn = synchronized(this) {
        val uid = StateManager.messages.value.lastOrNull { it.role == MessageRole.USER && !it.isHiddenFromChat }?.id ?: -1L
        turn?.takeIf { it.userMsgId == uid } ?: Turn(uid).also { turn = it }
    }

    // null = may render; else the refusal for the model
    fun gate(id: String): String? {
        val t = currentTurn()
        if (id in t.stopped || (t.renders[id] ?: 0) >= MAX_RENDERS_PER_TURN)
            return "STOP. Drawing '$id' already rendered ${t.renders[id] ?: MAX_RENDERS_PER_TURN} times for this message - no more renders now. " +
                "Show the user the current result, say briefly what is still wrong, and ask what they want changed."
        return null
    }

    // Images the scene can reference:
    //   attachment:0 / attachment:last   latest user-attached photos
    //   generated:last / generated:1      latest images shown by the assistant
    //   drawing:<id>                      preview of an earlier BabyDraw drawing
    fun resolver(ctx: Context): ImageResolver = ImageResolver { ref -> resolveImage(ctx, ref) }

    fun resolveImage(ctx: Context, ref: String): Bitmap? {
        val r = ref.trim()
        return when {
            r.startsWith("attachment", ignoreCase = true) -> {
                val imgs = latestUserImages() ?: return null
                val idx = r.substringAfter(':', "0").let { if (it == "last") imgs.size - 1 else it.toIntOrNull() ?: 0 }
                imgs.getOrNull(idx)?.let { decode(it) }
            }
            r.startsWith("generated", ignoreCase = true) -> {
                val idx = r.substringAfter(':', "last").let { if (it == "last") 0 else (it.toIntOrNull() ?: 1) - 1 }
                latestAssistantImages().getOrNull(idx)?.let { decode(it) }
            }
            r.startsWith("drawing:", ignoreCase = true) -> {
                val id = r.substringAfter(':').trim()
                val f = File(File(ctx.applicationContext.filesDir, "babydraw"), "$id/preview.jpg")
                if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
            }
            else -> null
        }
    }

    private fun latestUserImages(): List<String>? {
        var seen = 0
        for (msg in StateManager.messages.value.asReversed()) {
            if (msg.role != MessageRole.USER || msg.isHiddenFromChat) continue
            seen++
            if (msg.images.isNotEmpty()) return msg.images
            if (seen >= LOOKBACK) return null
        }
        return null
    }

    private fun latestAssistantImages(): List<String> {
        val out = ArrayList<String>()
        for (msg in StateManager.messages.value.asReversed()) {
            if (msg.role == MessageRole.ASSISTANT && msg.images.isNotEmpty()) out.addAll(msg.images.asReversed())
            if (out.size >= 8) break
        }
        return out
    }

    fun decode(b64: String): Bitmap? = try {
        val bytes = Base64.decode(b64.substringAfter("base64,"), Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: Exception) { Log.w(TAG, "decode failed: ${e.message}"); null }

    // ---- shared render + deliver ----------------------------------

    class Settings(val width: Int?, val height: Int?, val format: Format, val quality: Int, val filename: String?)

    fun settingsFrom(args: JsonObject, meta: Map<String, String>): Pair<Settings?, String?> {
        val fmtRaw = args.stringArg("format") ?: meta["format"]
        val fmt = Format.parse(fmtRaw) ?: return null to "ERROR: unknown format '$fmtRaw'. Use jpg, png or webp."
        val w = args.intArg("width")?.takeIf { it > 0 } ?: if (args.intArg("height") == null) meta["width"]?.toIntOrNull() else null
        val h = args.intArg("height")?.takeIf { it > 0 } ?: if (args.intArg("width") == null) meta["height"]?.toIntOrNull() else null
        val q = (args.intArg("quality") ?: meta["quality"]?.toIntOrNull() ?: 92).coerceIn(1, 100)
        val fn = args.stringArg("filename")?.takeIf { it.isNotBlank() } ?: meta["filename"]
        return Settings(w, h, fmt, q, fn) to null
    }

    // a realistic 3D picture under 2D veils: a full-canvas gradient / vignette rect, grain,
    // or confetti particles darken and fake it (the "gradient" the user kept asking to
    // remove). Only said, never removed: the user may have asked for them.
    private fun realismNotes(scene: JV.Obj): List<String> {
        fun s(v: JV?): String? = (v as? JV.Str)?.v
        fun o(v: JV?): JV.Obj? = v as? JV.Obj
        val nodes = (scene.map["nodes"] as? JV.Arr)?.list?.mapNotNull { it as? JV.Obj } ?: return emptyList()
        val i3 = nodes.indexOfFirst { n -> s(n.map["type"]) == "scene3d" && (s(o(n.map["render"])?.map?.get("style")) ?: "realistic") in setOf("realistic", "pathtraced") }
        if (i3 < 0) return emptyList()
        val out = ArrayList<String>()
        for (n in nodes.drop(i3 + 1)) {
            val full = s(n.map["w"]) == "100%" && s(n.map["h"]) == "100%"
            val fill = o(n.map["fill"])
            if (full && fill != null && (fill.map.containsKey("linear") || fill.map.containsKey("radial")))
                out.add("'${s(n.map["id"]) ?: "a node"}' lays a gradient over the whole realistic 3D picture (darkens and flattens it). Remove it unless the user asked for it.")
        }
        val post = listOfNotNull(scene.map["post"], o(scene.map["canvas"])?.map?.get("post"))
            .flatMap { (it as? JV.Arr)?.list ?: listOf(it) }.mapNotNull { s(it) ?: s(o(it)?.map?.get("type")) }
        post.filter { it in setOf("grain", "vignette", "noise", "scanlines", "chromatic") }.takeIf { it.isNotEmpty() }?.let {
            out.add("post ${it.joinToString("/")} on a realistic 3D picture - remove unless the user asked for that look.")
        }
        val parts = (nodes[i3].map["particles"] as? JV.Arr)?.list?.mapNotNull { s(o(it)?.map?.get("preset")) } ?: emptyList()
        parts.filter { it in setOf("petals", "fireflies", "confetti", "sparkles", "bokeh", "dust", "embers") }.takeIf { it.isNotEmpty() }?.let {
            out.add("particles ${it.joinToString("/")} show as floating dots in a realistic picture - only when the user asked for them.")
        }
        return out
    }

    suspend fun renderAndDeliver(ctx: Context, id: String, canonical: JV.Obj, st: Settings, diag: Diagnostics, verb: String, guard: Boolean = true): String {
        val eng = engine(ctx)
        val t = currentTurn()
        val out: DrawOutput = try {
            withContext(Dispatchers.Default) {
                eng.render(canonical, DrawRequest(st.width, st.height, st.format, st.quality, id), resolver(ctx), diag)
            }
        } catch (e: DrawException) {
            if (guard) t.renders[id] = (t.renders[id] ?: 0) + 1
            return "ERROR: ${e.message}" + diagBlock(diag)
        } catch (e: Throwable) {
            Log.e(TAG, "render crashed", e)
            if (guard) t.renders[id] = (t.renders[id] ?: 0) + 1
            return "ERROR: drawing engine failed (${e.javaClass.simpleName}: ${e.message}). Try a simpler scene." + diagBlock(diag)
        }

        val stObj = store(ctx)
        val base = (st.filename?.substringBeforeLast('.')?.replace(Regex("[^A-Za-z0-9 _-]"), "_")?.trim()?.takeIf { it.isNotEmpty() })
            ?: ("drawing_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()))
        val version = withContext(Dispatchers.IO) {
            val v = stObj.save(id, canonical, mapOf(
                "format" to st.format.ext, "quality" to st.quality.toString(),
                "width" to (st.width?.toString() ?: ""), "height" to (st.height?.toString() ?: ""),
                "filename" to base, "updated" to System.currentTimeMillis().toString()
            ).filterValues { it.isNotEmpty() })
            try { File(File(ctx.applicationContext.filesDir, "babydraw"), "$id/preview.jpg").writeBytes(out.previewJpeg) } catch (_: Exception) {}
            v
        }

        // ONE file per drawing: the first render creates it, every edit / re-export
        // overwrites that same file (its MediaStore uri is kept in the drawing's meta)
        val saveErr = withContext(Dispatchers.IO) { saveFile(ctx, stObj, id, "$base.${st.format.ext}", out.fileBytes) }

        // ONE preview per drawing in the chat: replace the previous one
        stObj.meta(id)["previewMsg"]?.toLongOrNull()?.let { old -> try { StateManager.deleteMessage(ctx, old) } catch (_: Exception) {} }
        val msg = ChatMessage(
            role = MessageRole.ASSISTANT,
            content = "",
            images = listOf(Base64.encodeToString(out.previewJpeg, Base64.NO_WRAP)),
            // asset credits sit with the image (Poly Haven API terms, terrain data attribution)
            imageCaption = (listOf(CAPTION) + out.credits.map { baby.bot.draw.assets.AssetStore.shortCredit(it) }.distinct()).joinToString(" · ")
        )
        StateManager.addMessage(ctx, msg)
        stObj.setMeta(id, stObj.meta(id) + mapOf("previewMsg" to msg.id.toString()))

        // ---- loop guard bookkeeping ----
        val problems = out.report.problems.size
        var renders = 0
        var same = 0
        if (guard) {
            renders = (t.renders[id] ?: 0) + 1
            t.renders[id] = renders
            val crc = CRC32().apply { update(out.previewJpeg) }.value
            same = if (t.lastHash[id] == crc) (t.sameInARow[id] ?: 0) + 1 else 0
            t.sameInARow[id] = same
            t.lastHash[id] = crc
            val b = t.best[id]
            if (b == null || problems <= b[1]) t.best[id] = intArrayOf(version, problems)
        }

        val sb = StringBuilder()
        sb.append("Drawing '$id' $verb (v$version, ${out.width}x${out.height} ${st.format.name}, ${kb(out.fileBytes.size)}, ${out.millis}ms) and shown to the user. ")
        if (saveErr == null) sb.append("Saved as Downloads/BabyBot/$SUBDIR/$base.${st.format.ext} (edits update this same file).")
        else sb.append("Saving the file failed: $saveErr - the image is still in the chat.")
        sb.append("\n").append(out.report.forModel(verbose = false))
        if (out.credits.isNotEmpty()) sb.append("\nAsset credits (already shown under the image): ").append(out.credits.joinToString("; "))
        sb.append(diagBlock(diag))
        realismNotes(canonical).forEach { sb.append("\nWARNING: ").append(it) }
        sb.append("\nDon't describe the image in detail - the user can see it.\n")
        when {
            !guard -> sb.append("Show the user and ask what to change.")
            out.report.ok -> {
                t.stopped.add(id)
                sb.append("Report OK - STOP. Show the user and ask what to change. Do not edit again unless the user asks.")
            }
            same >= 2 -> {
                t.stopped.add(id)
                sb.append("STOP. The last edits changed nothing visible. Show the current result and say what's still wrong.")
            }
            renders >= MAX_RENDERS_PER_TURN -> {
                t.stopped.add(id)
                val best = t.best[id]
                if (best != null && best[0] != version && best[1] < problems) {
                    // keep the best version, not the last attempt
                    val bestScene = withContext(Dispatchers.IO) { stObj.load(id, best[0]) }
                    if (bestScene != null) {
                        val r2 = renderAndDeliver(ctx, id, bestScene, st, Diagnostics(), "restored to the best attempt (v${best[0]})", guard = false)
                        return sb.toString().substringBefore("\nDon't describe") +
                            "\nSTOP - hard cap of $MAX_RENDERS_PER_TURN renders reached. The chat now shows the best attempt instead:\n" + r2.substringBefore("\nDon't describe") +
                            "\nShow the user the result and say what's still wrong."
                    }
                }
                sb.append("STOP - hard cap of $MAX_RENDERS_PER_TURN renders reached for this message. Show the user the result and say what's still wrong.")
            }
            same == 1 -> sb.append("That edit changed nothing visible. If you edit again, change something that shows (attempt $renders of $MAX_RENDERS_PER_TURN).")
            else -> sb.append("Fix the problems above with edit_drawing (drawing='$id') - attempt $renders of $MAX_RENDERS_PER_TURN for this message.")
        }
        return sb.toString()
    }

    private fun kb(n: Int) = if (n < 1024 * 1024) "%.1fKB".format(Locale.US, n / 1024.0) else "%.1fMB".format(Locale.US, n / (1024.0 * 1024.0))

    // Returns null on success, else the reason.
    private fun saveFile(ctx: Context, store: FileSceneStore, id: String, name: String, bytes: ByteArray): String? {
        val meta = store.meta(id)
        val oldUri = meta["fileUri"]?.let { android.net.Uri.parse(it) }
        val resolver = ctx.applicationContext.contentResolver
        if (oldUri != null) {
            if (meta["fileName"] == name) {
                // same name + format: overwrite in place
                try {
                    val os = resolver.openOutputStream(oldUri, "wt")
                    if (os != null) {
                        os.use { it.write(bytes) }
                        return null
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "overwrite failed (${e.message}) - writing a new file")
                }
            } else {
                // format or name changed: replace the old file rather than leave a copy behind
                try { resolver.delete(oldUri, null, null) } catch (_: Exception) {}
            }
        }
        return when (val r = FileWriter.writeBytes(ctx, name, bytes, SUBDIR)) {
            is FileWriter.Result.Success -> {
                store.setMeta(id, store.meta(id) + mapOf("fileUri" to r.file.uri, "fileName" to name))
                null
            }
            is FileWriter.Result.Failure -> r.reason
        }
    }

    fun diagBlock(diag: Diagnostics): String {
        val s = diag.summary(8)
        return if (s.isEmpty()) "" else "\nEngine notes:\n$s"
    }
}

// ============================================================

class DrawTool : Tool {
    override val name = "draw"

    override val description: String by lazy {
        Registry.ensureLoaded()
        "Draw an image YOURSELF by writing a BabyDraw scene (JSON). The phone renders it on the GPU (2D and 3D) and saves a real JPG/PNG/WebP at any resolution, shown in chat. " +
        "Works on every model with no image backend, key or internet. Use for posters, logos, cards, stickers, wallpapers, diagrams, charts, infographics, text on the user's photo, illustrations, and 3D scenes (houses, villages, streets, cars, people, landscapes, cities). " +
        "For photoreal pictures prefer generate_image if it is available; use search for real photos. " +
        "You do NOT need to calculate positions: use \"place\" (center, top-center, bottom-right, ..., or above-face/below-face/on-forehead next to a face in a photo) and \"fit\":true on text. " +
        "Weather (snow, rain) is a particles node, never a dots pattern. 3D objects come from generators - don't build houses or trees out of 2D shapes. " +
        "Generators: ${Registry.namesLine("generator")}. 3D shapes: ${Registry.namesLine("primitive")}. 3D materials (pick by name): ${Registry.names("material3d").take(40).joinToString("|")}. " +
        "World presets: ${Presets.names("world3d").joinToString("|")}. Particle presets: ${Presets.names("particles").joinToString("|")}. Use draw_catalog for any entry's parameters. " +
        "For realistic 3D scenes FIRST call draw_catalog(kind='plan', elements='sky,ground,trees,grass,rocks,water' (every part of YOUR scene), query='<the scene in a few words>'): ONE call returns a FREE CC0 asset for each part with the exact JSON to paste - " +
        "a photo HDRI sky (\"world\":{\"hdri\":\"polyhaven:<id>\"}), a photo ground (terrain \"textures\"), real glTF models as their own objects ({\"model\":\"polyhaven:<id>\",\"scatter\":{...}} - a model id is never a material texture). " +
        "Real places: {\"gen\":\"terrain\",\"real\":\"Matterhorn\",\"textures\":\"auto\"}. kind='asset' + query searches one thing. " +
        "Mountains are terrain (style mountains|valley), never models. Rivers: {\"gen\":\"water\",\"type\":\"river\",\"width\":8,\"path\":[[x,z],...]} (curves smoothed, runs off the edge); lakes get a natural shore (or \"outline\":[[x,z],...]); keep houses out of the water. " +
        "A realistic 3D picture fills the canvas with nothing laid over it: no gradient/vignette rects, grain or particles (petals, fireflies) unless the user asks for them. " +
        "The result includes a report (overflow, overlaps, contrast, 3D camera/exposure problems). When it says Report OK - STOP, show the user."
    }

    override val parameters: JsonObject = schema {
        stringParam(
            "scene",
            "Scene JSON. Shape: {\"canvas\":{\"w\":1080,\"h\":1350,\"bg\":PAINT,\"extend\":{\"top\":300}},\"palette\":{\"ink\":\"#fff\"},\"nodes\":[NODE,...],\"post\":[EFFECT]}. " +
            "Coordinates are canvas units (top-left origin). " +
            "NODE: {\"id\":\"title\",\"type\":rect|ellipse|line|polygon|path|shape|text|image|group|chart|particles|scene3d, x,y,w,h (numbers or \"50%\") OR \"place\":\"top-center\" + \"margin\", dx,dy nudge, rotate, opacity, blend, fill:PAINT, stroke:{\"paint\":\"#000\",\"width\":4}, effects:[EFFECT], shade:true}. " +
            "text: \"text\",\"font\":sans|serif|mono|condensed|display|handwritten|rounded,\"weight\":100-900,\"size\" or \"fit\":true (+w,h box),\"align\",\"valign\",\"case\":\"upper\",\"maxLines\",\"letterSpacing\". On a photo: \"place\":\"above-face\" (or below-face, on-forehead, face-center, left-of-face, right-of-face). " +
            "rect: radius. path: \"d\" (SVG path) + optional \"viewBox\". polygon: points [[x,y],...]. shape: \"shape\":star|heart|arrow|bubble|cloud|blob|burst|ring|wave|polygon|triangle|diamond|check|cross|plus. " +
            "image: \"src\":\"attachment:0\" (user's photo) or \"generated:last\", \"fit\":cover|contain. group: \"children\", optional \"layout\":row|column|grid|stack. " +
            "chart: \"kind\":bar|line|area|pie|donut|stacked|hbar|scatter|radar, \"data\":{\"labels\":[...],\"series\":[{\"name\":\"A\",\"values\":[...]}]}. " +
            "particles: {\"type\":\"particles\",\"preset\":\"snow\",\"count\":2500,\"collide\":{\"with\":[\"roof\",\"ground\"],\"mode\":\"stick\"}} (snow piles up on those nodes). " +
            "scene3d: {\"type\":\"scene3d\",\"w\":\"100%\",\"h\":\"100%\",\"world\":\"night-village\" or {\"time\":\"sunset\",\"snow\":0.8} (fog only when the user asks for it: \"fog\":{\"density\":0.003} light haze, 0.02 thick),\"camera\":{\"pos\":[0,1.7,12],\"lookAt\":[0,1.5,0],\"fov\":45}," +
            "\"objects\":[{\"gen\":\"terrain\",\"style\":\"hills\"},{\"gen\":\"street\",\"path\":[[-10,0,3],[10,0,-2]]},{\"gen\":\"house\",\"style\":\"medieval-timber\",\"repeat\":{\"along\":\"street\",\"count\":6}},{\"gen\":\"tree\",\"species\":\"pine\",\"scatter\":{\"area\":[[-20,-20],[20,-6]],\"count\":20}},{\"gen\":\"car\",\"body\":\"suv\",\"pos\":[2,0,4],\"rot\":30,\"color\":\"#203a60\"},{\"shape\":\"box\",\"size\":[1,1,1],\"pos\":[0,0.5,0],\"material\":\"wood-crate\"}, {\"name\":\"robot\",\"pos\":[0,0,0],\"rot\":20,\"height\":2,\"parts\":[...]} = YOUR OWN DESIGN for anything without a gen or model (creature, chest, machine), parts written as in draw_living]," +
            "\"particles\":[{\"preset\":\"snow\"}],\"render\":{\"quality\":\"standard\",\"style\":\"realistic|toon|illustration\"}} - metres, Y up; text and logos can go on top as normal nodes. " +
            "PAINT: \"#RRGGBB\"/\"rgba()\"/\"\$palette\" | {\"linear\":[c1,c2],\"angle\":180} | {\"radial\":[c1,c2]} | {\"material\":\"clouds|marble|wood|stars|water|plasma|paper|stripes|voronoi|brushed-metal|fog|mist|haze|rain-glass|frost|snow-ground\",\"colors\":[...],\"scale\":2}. " +
            "EFFECT (node): shadow, glow, innerShadow, outline, blur, backdrop (frosted glass), adjust, tint, duotone, pixelate, noise. POST: grain, vignette, bloom, chromatic, halftone, scanlines, sharpen. " +
            "Draw back-to-front: background first, text last. SVG markup is also accepted.",
            required = true
        )
        intParam("width", "Output width in px (e.g. 1080, 3840 for 4K). Height follows the canvas aspect if omitted. Default: canvas size. Max 8192 per side.", required = false)
        intParam("height", "Output height in px. Width follows the canvas aspect if omitted.", required = false)
        stringParam("format", "jpg (default, small) | png (lossless, transparency, best for logos/stickers/text) | webp", required = false)
        intParam("quality", "1-100 for jpg/webp (default 92; webp 100 = lossless)", required = false)
        stringParam("filename", "Optional file name without extension, e.g. 'band_logo'.", required = false)
        stringParam("new", "'true' only to start a SECOND separate drawing for the same user message; otherwise a repeated draw replaces this message's drawing.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        drawUnavailable()?.let { return it }
        if (Build.VERSION.SDK_INT < 33) return "BabyDraw needs Android 13."
        val raw = args.jsonTextArg("scene")?.trim()
        if (raw.isNullOrBlank()) return "ERROR: missing 'scene'. Pass a scene JSON like {\"canvas\":{\"w\":1080,\"h\":1080,\"bg\":\"#123\"},\"nodes\":[{\"type\":\"text\",\"text\":\"Hi\",\"place\":\"center\",\"size\":120,\"fill\":\"#fff\"}]}"
        val (st, err) = DrawHost.settingsFrom(args, emptyMap())
        if (st == null) return err!!
        val diag = Diagnostics()
        val eng = DrawHost.engine(ctx)
        val canonical = eng.prepare(raw, diag)
            ?: return "ERROR: could not read the scene." + DrawHost.diagBlock(diag) +
                "\nExpected JSON like {\"canvas\":{\"w\":1080,\"h\":1080},\"nodes\":[{\"type\":\"rect\",\"w\":\"100%\",\"h\":\"100%\",\"fill\":\"#123\"}]}"
        // one drawing per user message: a repeated draw replaces it (same id, file, preview)
        val t = DrawHost.currentTurn()
        val reuse = t.drawingThisTurn?.takeIf { !args.flagArg("new") }
        val id = reuse ?: DrawHost.store(ctx).newId()
        DrawHost.gate(id)?.let { return it }
        t.drawingThisTurn = id
        return DrawHost.renderAndDeliver(ctx, id, canonical, st, diag, if (reuse != null) "redrawn (same drawing, replaced)" else "rendered")
    }
}

class EditDrawingTool : Tool {
    override val name = "edit_drawing"

    override val description =
        "Change a drawing made with draw, by node id, without resending the whole scene - and/or re-export it at another size or format. " +
        "Use for any follow-up ('make the title bigger', 'move the car left', 'give me a 4K PNG', fixing report problems). " +
        "Ops (JSON list, applied in order): " +
        "{\"op\":\"set\",\"id\":\"title\",\"text\":\"New\",\"fill\":\"#f00\"} (null removes a key; ids of 3D objects inside a scene3d work too) | " +
        "{\"op\":\"move\",\"id\":\"sun\",\"dx\":0,\"dy\":-40} (3D objects: dx,dy,dz in metres) | " +
        "{\"op\":\"add\",\"parent\":\"root\",\"index\":-1,\"node\":{...}} | {\"op\":\"remove\",\"id\":\"x\"} | " +
        "{\"op\":\"order\",\"id\":\"x\",\"to\":\"front|back|forward|backward\"} | {\"op\":\"dup\",\"id\":\"star\",\"newId\":\"star2\",\"dx\":120} | " +
        "{\"op\":\"replace\",\"id\":\"x\",\"with\":{node}} | {\"op\":\"canvas\",\"bg\":\"#000\",\"extend\":{\"top\":300}} | {\"op\":\"palette\",\"ink\":\"#0ff\"} | " +
        "{\"op\":\"post\",\"effects\":[...]} | {\"op\":\"revert\",\"version\":3} (undo) | {\"op\":\"save_preset\",\"id\":\"snow\",\"name\":\"my-snow\"} (reuse later as \"preset\":\"my-snow\"). " +
        "With no ops it just re-renders (new width/height/format). Use inspect_drawing first if you don't know the ids. Max 3 renders per drawing per user message."

    override val parameters: JsonObject = schema {
        stringParam("drawing", "Drawing id from draw's result (e.g. 'd3f7a2c'). Omit for the most recent drawing.", required = false)
        stringParam("ops", "JSON list of edit operations (see tool description). Omit to only re-export.", required = false)
        intParam("width", "New output width in px (optional).", required = false)
        intParam("height", "New output height in px (optional).", required = false)
        stringParam("format", "jpg | png | webp (optional; default = previous).", required = false)
        intParam("quality", "1-100 (optional).", required = false)
        stringParam("filename", "Optional new file name without extension.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        drawUnavailable()?.let { return it }
        if (Build.VERSION.SDK_INT < 33) return "BabyDraw needs Android 13."
        val store = DrawHost.store(ctx)
        val id = args.stringArg("drawing")?.trim()?.removePrefix("drawing:")?.takeIf { it.isNotEmpty() } ?: store.last()
            ?: return "ERROR: no drawing to edit yet - use draw first."
        DrawHost.gate(id)?.let { return it }
        var scene = withContext(Dispatchers.IO) { store.load(id) }
            ?: return "ERROR: drawing '$id' not found. Recent drawings: ${store.list().take(8).joinToString().ifEmpty { "none" }}."
        DrawHost.engine(ctx)
        val meta = store.meta(id)
        val (st, err) = DrawHost.settingsFrom(args, meta)
        if (st == null) return err!!
        val diag = Diagnostics()
        val ops = args.jsonTextArg("ops")?.trim()
        var summary = "re-rendered"
        if (!ops.isNullOrEmpty()) {
            val r = Edits.apply(scene, ops, diag)
            val revertTo = r.revertTo
            if (revertTo != null) {
                val latest = store.latestVersion(id) ?: 1
                val target = if (revertTo < 0) latest - 1 else revertTo
                val old = withContext(Dispatchers.IO) { store.load(id, target) }
                    ?: return "ERROR: version $target of '$id' not found (latest is v$latest; the last 20 are kept)."
                scene = old
                summary = "reverted to v$target"
            } else {
                if (r.applied == 0) return "ERROR: no edit could be applied." + DrawHost.diagBlock(diag)
                scene = r.scene
                summary = "edited (${r.applied} op${if (r.applied == 1) "" else "s"}${if (r.failed > 0) ", ${r.failed} failed" else ""})"
            }
        }
        return DrawHost.renderAndDeliver(ctx, id, scene, st, diag, summary)
    }
}

class InspectDrawingTool : Tool {
    override val name = "inspect_drawing"

    override val description =
        "Look at a drawing's structure: node ids, types and boxes (detail='outline', default) or the full scene JSON (detail='full'). " +
        "Use before edit_drawing when you don't remember the ids, or to continue a drawing from earlier in the chat."

    override val parameters: JsonObject = schema {
        stringParam("drawing", "Drawing id. Omit for the most recent drawing.", required = false)
        stringParam("detail", "outline (default) or full", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        drawUnavailable()?.let { return it }
        if (Build.VERSION.SDK_INT < 33) return "BabyDraw needs Android 13."
        val store = DrawHost.store(ctx)
        val id = args.stringArg("drawing")?.trim()?.removePrefix("drawing:")?.takeIf { it.isNotEmpty() } ?: store.last()
            ?: return "No drawings yet."
        val scene = withContext(Dispatchers.IO) { store.load(id) }
            ?: return "Drawing '$id' not found. Recent drawings: ${store.list().take(8).joinToString().ifEmpty { "none" }}."
        val v = store.latestVersion(id)
        return if (args.stringArg("detail")?.lowercase() == "full") {
            val json = scene.toJson(pretty = true)
            "Drawing '$id' v$v scene:\n" + if (json.length > 14_000) json.take(14_000) + "\n...(truncated)" else json
        } else {
            val diag = Diagnostics()
            val outline = withContext(Dispatchers.Default) { DrawHost.engine(ctx).outline(scene, diag) }
            "Drawing '$id' v$v - $outline\nEdit with edit_drawing(drawing='$id', ops=[...])."
        }
    }
}

class DrawCatalogTool : Tool {
    override val name = "draw_catalog"

    override val description =
        "Full parameter specs for BabyDraw registry entries (generators, 3D shapes and materials, particle behaviours/emitters/appearances, presets, effects, anchors). " +
        "Ask before using an entry you don't know: names='house,tree' or kind='behaviour'. With nothing, lists every kind and name. " +
        "kind='plan' + elements='sky,ground,trees,grass,rocks,water' + query='pine forest by a river, clear morning': ONE call picks a FREE CC0 asset for EVERY part of a realistic 3D scene and says exactly where each goes - use it first for any realistic scene. " +
        "kind='asset' + query searches the free CC0 asset library for one thing: Poly Haven HDRI skies, PBR textures and models; ambientCG photo textures; " +
        "Sketchfab models (furniture, cars, rooms, plants) and Smithsonian museum scans when the user has added their key; plus any CC0 packs. " +
        "e.g. kind='asset', query='old wooden bench', type='model' -> ids like polyhaven:<id>, sketchfab:<uid>, ambientcg:<Id>: use the id exactly as listed - models go in {\"model\":id}, textures in {\"material\":{\"texture\":id}}, HDRIs in world {\"hdri\":id}."

    override val parameters: JsonObject = schema {
        stringParam("names", "Comma-separated entry names, e.g. 'turbulence,stone,car'.", required = false)
        stringParam("kind", "A whole kind: emitter, behaviour, appearance, collision, primitive, operator, generator, material3d, material2d, effect, post, preset, anchor, style3d - or plan (one asset per scene part) or asset (search the free asset library).", required = false)
        stringParam("elements", "kind=plan: the parts of the scene, comma-separated (up to 20), e.g. 'sky,ground,path,trees x3,grass,plants x2,rocks,water' - 'x3' asks for 3 different assets of that part; any object names work too: 'bench,lamp'. A later plan call adds parts to the same plan.", required = false)
        stringParam("query", "kind=plan: the scene in a few words ('pine forest by a lake at dawn'). kind=asset: what to look for, e.g. 'sunset field', 'mossy rock', 'park bench'; 'downloaded' lists what is already on the phone.", required = false)
        stringParam("type", "kind=asset: hdri | texture | model (default: all).", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        drawUnavailable()?.let { return it }
        val t = DrawHost.currentTurn()
        t.catalogCalls++
        // one key per question, word order and repeats ignored
        val key = listOf(args.stringArg("kind"), args.jsonTextArg("names"), args.stringArg("query"), args.stringArg("type"), args.jsonTextArg("elements"))
            .joinToString("|") { (it ?: "").lowercase().split(Regex("[^a-z0-9]+")).filter { w -> w.isNotEmpty() }.sorted().distinct().joinToString(" ") }
        val have = if (t.assetIds.isEmpty()) "" else " Asset ids found so far: ${t.assetIds.take(24).joinToString(", ")}."
        // The guard is about behaviour, not a small call count: only NEW asset searches
        // use up the allowance (plans count one per new part); generator / material
        // lookups are local and free; a repeat gets the earlier answer for free. Only a
        // model that keeps repeating itself (the 190-call loop) is told to stop.
        if (t.catalogRepeats > MAX_REPEATS || t.catalogCalls > MAX_CATALOG_CALLS) {
            return "You have everything needed.$have Build the scene now with draw (unknown parameters only give a warning, never a failure)."
        }
        val kindArg = args.stringArg("kind")?.trim()?.lowercase()?.removeSuffix("s")
        val isPlan = kindArg == "plan" || kindArg == "scene" || (kindArg == null && args.jsonTextArg("elements") != null)
        if (isPlan || kindArg == "asset") {
            if (t.assetSearches >= MAX_ASSET_SEARCHES) {
                return "That was the last asset search for this message ($MAX_ASSET_SEARCHES).$have Build the scene with these now (draw); anything missing can use the built-in generators."
            }
        }
        if (isPlan) {
            // a second plan adds its new parts to the first: one plan for the whole scene
            val before = t.planParts.size
            val r = planSearch(args, t)
            Regex("(polyhaven|pack):[A-Za-z0-9_./\\-]+").findAll(r).forEach { t.assetIds.add(it.value) }
            if (t.planParts.size == before && before > 0) t.catalogRepeats++
            return r + "\nNext step: call draw with these. More parts can be added with another plan (asset searches left: ${MAX_ASSET_SEARCHES - t.assetSearches})."
        }
        if (kindArg == "asset") {
            t.catalogSeen[key]?.let { prev ->
                t.catalogRepeats++
                return "Same search as before - here is what it found:\n$prev\n(This repeat didn't use up a search.)$have"
            }
            // a near-identical asset search (most words the same) gets the earlier answer
            val qw = key.split("|").getOrElse(2) { "" }.split(" ").filter { it.isNotEmpty() }.toSet()
            val tp = key.split("|").getOrElse(3) { "" }
            t.catalogSeen.entries.firstOrNull { (k, _) ->
                val p = k.split("|"); val pw = p.getOrElse(2) { "" }.split(" ").filter { it.isNotEmpty() }.toSet()
                p.getOrElse(3) { "" } == tp && pw.isNotEmpty() && qw.isNotEmpty() && (pw intersect qw).size * 2 >= minOf(pw.size, qw.size) + 1
            }?.let { (_, prev) ->
                t.catalogRepeats++
                return "Very close to an earlier search - here is what that found:\n$prev\nFor something different, use other words (this didn't use up a search).$have"
            }
            // later searches return shorter lists: every result stays in the conversation
            val r = assetSearch(args, if (t.assetSearches >= 6) 6 else 14)
            val listing = q@{ val qq = (args.stringArg("query") ?: "").trim().lowercase(); qq.isEmpty() || qq in setOf("downloaded", "library", "on phone", "local", "stored", "kept") }()
            if (!listing) t.assetSearches++
            Regex("(polyhaven|pack):[A-Za-z0-9_./\\-]+").findAll(r).forEach { t.assetIds.add(it.value) }
            t.catalogSeen[key] = r.lineSequence().drop(1).take(8).joinToString("\n")
            val left = MAX_ASSET_SEARCHES - t.assetSearches
            return r + if (left <= 5) "\n(asset searches left for this message: $left)" else ""
        }
        val names = args.jsonTextArg("names")?.replace("[", "")?.replace("]", "")?.replace("\"", "")
            ?.split(',', ';', ' ')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val out0 = Registry.catalog(names.take(12), args.stringArg("kind")?.takeIf { it.isNotBlank() })
        val out = if (out0.length > 9000) out0.take(9000) + "\n...(truncated - ask for fewer names)" else out0
        // local and free: asked again, it is simply answered again (in full)
        if (t.catalogSeen.put(key, "") != null) t.catalogRepeats++
        return out
    }

    companion object {
        // new asset searches per user message (a plan counts one per new part)
        const val MAX_ASSET_SEARCHES = 24
        // runaway guards: answers repeated back, and catalog calls of any kind
        const val MAX_REPEATS = 10
        const val MAX_CATALOG_CALLS = 80
        // parts in one scene plan
        const val MAX_PLAN_PARTS = 20
    }

    private suspend fun planSearch(args: JsonObject, t: DrawHost.Turn): String {
        if (!baby.bot.app.managers.DrawSettings.assetsOnline.value) return "Free online assets are switched off (Settings > Image creation). Use the built-in generators and materials instead (built-in trees, rocks, terrain, water, sky)."
        val els = (args.jsonTextArg("elements") ?: args.jsonTextArg("names") ?: "sky,ground,trees,grass,rocks")
            .replace("[", "").replace("]", "").replace("\"", "")
            .split(',', ';', '+', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_PLAN_PARTS)
        val scene = (args.stringArg("query") ?: "").trim()
        // parts planned earlier in this message keep their answer; only new ones are searched
        // ("trees x3" and "trees" are the same part)
        fun norm(e: String) = e.lowercase().trim().replace(Regex("\\s*[x×*]\\s*\\d$"), "").replace(Regex("^\\d\\s*[x×*]?\\s+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()
        val fresh = els.filter { norm(it) !in t.planParts }.take((MAX_ASSET_SEARCHES - t.assetSearches).coerceAtLeast(0))
        if (fresh.isNotEmpty()) {
            val picks = try {
                withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetPlanner.plan(fresh, scene) }
            } catch (e: Exception) { return "Asset plan failed (${e.message?.take(120)}) - check the connection, or use the built-in generators." }
            if (t.planParts.isEmpty() && picks.all { it.best == null && it.slot?.type != null }) {
                val why = try { withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetStore.search("sky", "hdri", 1) }; null } catch (e: Exception) { e.message }
                if (why != null) return "Asset store unavailable ($why) - use the built-in generators."
            }
            picks.forEach { t.planParts[norm(it.element)] = baby.bot.draw.assets.AssetPlanner.formatPick(it) }
            t.assetSearches += picks.count { it.slot?.type != null || it.slot == null }
        }
        val head = if (fresh.isEmpty()) "Scene plan (unchanged - every part asked for is already in it):\n"
            else if (t.planParts.size > fresh.size) "Scene plan - ${fresh.size} new part${if (fresh.size == 1) "" else "s"} added, ${t.planParts.size} in all:\n" else null
        return baby.bot.draw.assets.AssetPlanner.formatBlocks(t.planParts.values, head)
    }

    private suspend fun assetSearch(args: JsonObject, limit: Int = 14): String {
        if (!baby.bot.app.managers.DrawSettings.assetsOnline.value) return "Free online assets are switched off (Settings > Image creation). Use the built-in generators and materials instead."
        val q = (args.stringArg("query") ?: args.jsonTextArg("names") ?: "").trim()
        val type = args.stringArg("type")?.trim()
        // what is already on the phone (no download needed)
        if (q.isEmpty() || q.lowercase() in setOf("downloaded", "library", "on phone", "local", "stored", "kept")) {
            val lib = withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetLibrary.list() }
                .filter { type == null || it.type.startsWith(type.lowercase().removeSuffix("s")) }
            if (lib.isEmpty()) return "No assets stored on the phone yet${type?.let { " ($it)" } ?: ""}. Search with a query, e.g. query='park bench' type='model'."
            return "Assets already on the phone (instant, no download):\n" + lib.take(40).joinToString("\n") { "- ${it.ref} (${it.type}) ${it.name}" + if (it.pinned) " [kept]" else "" }
        }
        val hits = try {
            withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetStore.search(q, type, limit) }
        } catch (e: Exception) { return "Asset search failed (${e.message?.take(120)}) - check the connection, or use the built-in generators." }
        val heavy = baby.bot.draw.assets.AssetStore.heavyHidden
        // pack URLs that didn't load say why (a web page instead of a manifest, ...)
        val packIssues = baby.bot.draw.assets.AssetStore.packStatus.entries.filter { !it.value.startsWith("ok") }
            .joinToString("\n") { "Pack ${it.key}: ${it.value}" }
        val tail = (if (heavy > 0) "\n($heavy models hidden: over ${baby.bot.draw.assets.AssetStore.MAX_MODEL_TRIS / 1000}k triangles, too heavy for the phone.)" else "") +
            (if (packIssues.isNotEmpty()) "\n$packIssues" else "") +
            (if (type == null || type.lowercase().startsWith("model")) "\n" + baby.bot.draw.assets.AssetSources.status() else "")
        if (hits.isEmpty()) return "No assets match '$q'${type?.let { " ($it)" } ?: ""}. Try a simpler word (e.g. 'bench', 'forest', 'brick', 'sunset').$tail"
        val sb = StringBuilder("Free CC0 assets for '$q' (best first):\n")
        hits.forEach { sb.append("- ").append(it.line()).append("\n") }
        if (tail.isNotEmpty()) sb.append(tail.trimStart('\n')).append("\n")
        sb.append("Use in scene3d: models {\"model\":\"<id>\",\"pos\":[x,y,z],\"rot\":deg,\"height\":m} (real size by default; also repeat/scatter), " +
            "textures {\"material\":{\"texture\":\"<id>\",\"tile\":m}}, skies \"world\":{\"hdri\":\"<id>\"} (sun, light and background come from the photo). " +
            "Downloads happen on first use (a few MB) and are cached. Credit is added under the image automatically.")
        return sb.toString()
    }
}
