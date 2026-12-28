package baby.bot.app.tools.builtin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import android.util.Log
import baby.bot.app.managers.ImageMemoryManager
import baby.bot.app.managers.ModelEyes
import baby.bot.app.managers.StateManager
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.SeeingTool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.ImageUtils
import baby.bot.app.utils.SharpCopies
import baby.bot.draw.code.CodePage
import baby.bot.draw.code.CodeRef
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

// ============================================================
// draw_ref - a reference picture for draw_code, a bit like the reference
// of an image model: subject (who or what), layout (same composition, the
// main shapes come as coordinates) or style (colours and mood). The model
// sees it, and later sees it again next to its own drawing.
// Pictures from the web are only there to look at: never as a layout.
// ============================================================

class DrawRefTool : SeeingTool {
    override val name = "draw_ref"

    override val description =
        "Get a reference picture BEFORE draw_code: you see it, get its colours as numbers, and afterwards see your drawing next to it. " +
            "Use it when the user attached a picture for the drawing, when a picture that is already in this chat (also one made by generate_image) should be drawn by code or start to move, for someone or something they saved (pet, person, car), or for a real thing you are not sure how it looks. Not for things you know well."

    override val parameters: JsonObject = schema {
        stringParam("image", "'attachment:0' = picture the user sent (0 = first), 'chat' = the newest picture in this chat, no matter who made it, 'memory:NAME' = saved photos of NAME, 'web:WORDS' = search for pictures.", required = true)
        stringParam("use", "'subject' (default) = this one has to be recognisable, scene and pose are yours. 'layout' = same composition as the picture, you get its main shapes as coordinates. 'style' = only colours and mood.")
    }

    /** The reference the next drawing for the same user message is compared with. */
    internal class Ref(val request: Long?, val picture: Bitmap, val use: CodeRef.Use, val name: String, /** The shape the drawing should get, if it should be the same. */ val size: CodePage.Size?) {
        /** All of it in the middle of w x h. */
        fun fitted(w: Int, h: Int): Bitmap = fit(picture, w, h)
        /** The same, with the empty sides filled: what the model gets to see. */
        fun filled(w: Int, h: Int): Bitmap = fill(picture, w, h)
    }

    override suspend fun answer(ctx: Context, args: JsonObject): SeeingTool.Answer {
        val image = args.stringArg("image")?.trim().orEmpty(); val what = image.substringAfter(':', "").trim()
        var use = when (args.stringArg("use")?.trim()?.lowercase()) { "layout" -> CodeRef.Use.LAYOUT; "style" -> CodeRef.Use.STYLE; else -> CodeRef.Use.SUBJECT }
        var words = ""; val more = ArrayList<Bitmap>()
        val main: Bitmap = when (image.substringBefore(':').lowercase()) {
            "attachment" -> StateManager.messages.value.filter { it.role == MessageRole.USER && !it.isHiddenFromChat }.takeLast(5).lastOrNull { it.images.isNotEmpty() }
                ?.images?.getOrNull(what.toIntOrNull() ?: 0)?.let { b -> SharpCopies.get(ctx, b)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } ?: ImageUtils.base64ToBitmap(b) } ?: return SeeingTool.Answer("ERROR: there is no attached picture '$image'.")
            "chat" -> StateManager.messages.value.lastOrNull { it.images.isNotEmpty() && !it.isHiddenFromChat }
                ?.images?.last()?.let { b -> SharpCopies.get(ctx, b)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } ?: ImageUtils.base64ToBitmap(b) } ?: return SeeingTool.Answer("ERROR: there is no picture in this chat yet.")
            "memory" -> {
                val s = ImageMemoryManager.findSubject(what) ?: return SeeingTool.Answer("ERROR: nothing saved as '$what'. Saved: ${ImageMemoryManager.getAll().joinToString { it.name }.ifEmpty { "nothing" }}.")
                val photos = s.photos.sortedByDescending { it.createdMs }.take(3); words = "'${s.name}' [${s.category.displayName}] ${s.description}\n" + photos.mapIndexed { i, p -> "photo ${i + 1}: ${p.description}\n" }.joinToString("")
                val all = photos.mapNotNull { p -> ImageMemoryManager.loadSharpPhotoBytes(ctx, s, p)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }
                more += all.drop(1); all.firstOrNull() ?: return SeeingTool.Answer("$words(the photo files are missing)")
            }
            "web" -> {
                if (what.isEmpty()) return SeeingTool.Answer("ERROR: say what to look for, like web:red panda.")
                if (use == CodeRef.Use.LAYOUT) use = CodeRef.Use.SUBJECT
                val found = try { ReferenceTool.search(ctx, what) } catch (e: Exception) { return SeeingTool.Answer("ERROR: the search failed (${e.message}). Draw it from what you know.") }
                val got = coroutineScope { found.take(6).map { f -> async(Dispatchers.IO) { ReferenceTool.download(f.url) } }.awaitAll() }.filterNotNull().take(4)
                if (got.isEmpty()) return SeeingTool.Answer("No pictures found for '$what'. Draw it from what you know.")
                words = "${got.size} pictures from the web, only to see what it looks like. Do not copy one of them, make your own picture.\n"
                withContext(Dispatchers.Default) { sheet(got) }
            }
            else -> return SeeingTool.Answer("ERROR: 'image' has to be 'chat' or start with attachment:, memory: or web:")
        }
        val sees = StateManager.activeBackend.value?.let { ModelEyes.canSee(it) } == true
        return withContext(Dispatchers.Default) {
            val z = if (use == CodeRef.Use.LAYOUT) CodePage.shaped(main.width, main.height) else CodePage.Size(CodePage.W, CodePage.H)
            val (w, h) = CodeRef.shrink(main.width, main.height, 260); val numbers = CodeRef.describe(ReferenceTool.toImg(Bitmap.createScaledBitmap(main, w, h, true)), use, z)
            current = Ref(StateManager.messages.value.lastOrNull { it.role == MessageRole.USER && !it.isHiddenFromChat }?.id, main, use, what.ifEmpty { "the user's picture" }, z.takeIf { use == CodeRef.Use.LAYOUT })
            Log.i("CodeDraw", "reference ${image.substringBefore(':')} as $use, ${main.width}x${main.height}, drawing $z, ${numbers.length} characters of numbers, model sees it: $sees")
            val todo = when (use) {
                CodeRef.Use.SUBJECT -> "The drawing has to be recognisable as this one: look at what makes it special (colours and where they are, markings, face, eyes, build). Pose, scene and light are yours."
                CodeRef.Use.LAYOUT -> "Draw the same composition: same places, sizes and colours. The shapes are rough and flat; use them to put things in the right place, then draw every form properly with shading and details. Do not just fill these polygons. The drawing is $z, the shape of the picture (draw_code takes that by itself)."
                CodeRef.Use.STYLE -> "Take only the colours, the light and the mood from it, not the things in it."
            }
            // in the grid picture a photo gets small: the original too, for the details
            if (use == CodeRef.Use.LAYOUT && (main.height > main.width || main.width > 1500)) more.add(0, main)
            val text = "$words$numbers\n$todo\nNow call draw_code."
            if (!sees) SeeingTool.Answer("You cannot see pictures, so go by these words and numbers.\n$text")
            else SeeingTool.Answer(
                text, (listOf(if (use == CodeRef.Use.LAYOUT) grid(fill(main, z.w, z.h)) else main) + more).map { jpeg(it, if (it === main) SharpCopies.SIDE else 1280) },
                "[Automatic, from BabyBot, not from the user] The reference picture" + (if (more.isNotEmpty()) "s" else "") + " for your drawing." + (if (use == CodeRef.Use.LAYOUT && more.isNotEmpty()) " The first one shows the places, the others the details." else "") + (if (use == CodeRef.Use.LAYOUT) " The thin lines are not part of it: they are the coordinates of your $z drawing. If sides are blurred, the picture did not reach there: continue the scene yourself." else ""), stay = true
            )
        }
    }

    companion object {
        @Volatile private var current: Ref? = null
        internal fun forRequest(id: Long?): Ref? = current?.takeIf { it.request == id && id != null }

        private fun jpeg(b: Bitmap, side: Int): String { val (w, h) = CodeRef.shrink(b.width, b.height, side); val o = java.io.ByteArrayOutputStream(); Bitmap.createScaledBitmap(b, w, h, true).compress(Bitmap.CompressFormat.JPEG, 85, o); return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP) }

        private fun fit(b: Bitmap, w: Int, h: Int): Bitmap {
            val k = minOf(w / b.width.toFloat(), h / b.height.toFloat()); val x = (w - b.width * k) / 2; val y = (h - b.height * k) / 2
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(b, null, RectF(x, y, x + b.width * k, y + b.height * k), Paint(Paint.FILTER_BITMAP_FLAG)) }
        }

        /** Empty sides get a very blurred copy: black bars were drawn as black bars. */
        private fun fill(b: Bitmap, w: Int, h: Int): Bitmap {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = Canvas(out); val p = Paint(Paint.FILTER_BITMAP_FLAG)
            var s = b; while (s.width > 12 && s.height > 12) s = Bitmap.createScaledBitmap(s, maxOf(6, s.width / 2), maxOf(6, s.height / 2), true)
            c.drawBitmap(s, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), p); c.drawBitmap(fit(b, w, h), 0f, 0f, p); return out
        }

        private fun sheet(all: List<Bitmap>): Bitmap {
            val cols = if (all.size > 1) 2 else 1; val rows = (all.size + cols - 1) / cols; val out = Bitmap.createBitmap(600 * cols, 450 * rows, Bitmap.Config.ARGB_8888); val c = Canvas(out); c.drawColor(Color.WHITE)
            all.forEachIndexed { i, b -> c.drawBitmap(fit(b, 600, 450), i % cols * 600f, i / cols * 450f, null) }; return out
        }

        private fun grid(b: Bitmap): Bitmap {
            val c = Canvas(b); val line = Paint().apply { color = Color.argb(110, 255, 255, 255); strokeWidth = 1f }
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 20f; setShadowLayer(3f, 0f, 0f, Color.BLACK) }
            for (x in 100 until b.width step 100) { c.drawLine(x.toFloat(), 0f, x.toFloat(), b.height.toFloat(), line); if (x % 200 == 0) c.drawText("$x", x + 3f, 20f, text) }
            for (y in 100 until b.height step 100) { c.drawLine(0f, y.toFloat(), b.width.toFloat(), y.toFloat(), line); if (y % 200 == 0) c.drawText("$y", 3f, y - 3f, text) }
            return b
        }
    }
}
