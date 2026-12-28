package baby.bot.app.tools.builtin

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import baby.bot.app.managers.DrawSettings
import baby.bot.app.managers.ModelEyes
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.SeeingTool
import baby.bot.app.tools.schema
import baby.bot.draw.code.CodeCheck
import baby.bot.draw.code.CodePage
import baby.bot.draw.code.CodeRef
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

// ============================================================
// draw_code - the AI writes the drawing program itself (JavaScript on
// a canvas), the way BabyBot's own robot is drawn by code. It runs in
// a sealed page: no network, no files, no way into the app, and it is
// stopped when it hangs. See baby.bot.draw.code.CodePage.
//
// Eyes: the first drawing for a user message goes back to the model as a
// picture, once, together with the tool result. If it then repairs
// something with 'edits', the card in the chat changes in place.
// ============================================================

class CodeDrawTool : SeeingTool {
    override val name = "draw_code"

    override val description =
        "Draw an animated illustration by writing the drawing program yourself: complete freedom, with a 2D brush AND your own GPU shaders in the same picture. For everything: characters, pets, people, cartoons, funny scenes, logos that move, and realistic landscapes, sky, water, clouds, fire, space, light, materials. " +
            "(Only if the user wants to drag the sun around themselves: draw_living. Posters and pictures with a lot of text: draw.) " +
            "With a reference (a picture the user attached, or someone or something they saved like their pet): call draw_ref first. " +
            "To change the last one (\"give him a hat\", or fix an error) do not write it again: pass only 'edits'."

    override val parameters: JsonObject = schema {
        stringParam(
            "code",
            "JavaScript that defines  function draw(c, W, H, t)  : c = a normal CanvasRenderingContext2D, W and H = size (1200 x 900 unless you pass 'size'), t = seconds since the start. " +
                "It is called for every frame and must paint the whole picture. Real code: helper functions, loops, arrays, gradients, bezier paths, clip, globalCompositeOperation, sin(t) for movement. " +
                "Also there:  shader(glsl, {uniforms})  runs your own GLSL ES 3.00 fragment shader on the GPU and returns an image for c.drawImage(img, x, y, w, h). Write it like on Shadertoy: void mainImage(out vec4 fragColor, in vec2 fragCoord) with iResolution and iTime (= t); declare your own uniforms, numbers or arrays of 2-4 numbers: shader(SKY, {sun:[0.3,0.2]}). " +
                "Options: alpha:true = your fragColor.a is transparency (fog, glow, fur or light over brush work), scale:0.5 = fewer pixels for soft things. Keep the GLSL in a constant outside draw. For a whole picture: c.drawImage(shader(SCENE), 0, 0, W, H). " +
                "You choose: only brush, only shader, or both mixed (a shader as background, brush characters on it, a shader for light on top). Anything that should look real (light, water, clouds, terrain, skin, cloth, smoke) is better computed per pixel. It runs on a phone GPU, so raymarch with few steps and cheap noise, and make noise from an integer hash (fract(sin(..)) and fract(p*123.34) give hard steps and seams on phone GPUs): float hash(vec2 p){uvec2 q=uvec2(ivec2(floor(p)))*uvec2(1597334673u,3812015801u);return float((q.x^q.y)*1597334673u)/4294967296.;} " +
                "No page, no image files, no network. Math.random gives the same numbers in every frame, so grass and stars stay in place. " +
                "Work like an illustrator: background, light source, big forms, then shading on EVERY form (gradient body, shadow side, rim light, contact shadow), then texture (fur, grass, bark: strokes in a loop), then small details, then glow and atmosphere. " +
                "Never flat single-colour shapes. Everything alive moves a little: breathing, blinking, tail, flames, leaves. " +
                "Budget: about 25 ms a frame on a phone, so a few thousand strokes; shadowBlur is slow. Texture that stands still can be painted once on a new OffscreenCanvas(W, H) and drawn from there, then far more strokes are fine. As long as it needs to be, usually 8000-20000 characters."
        )
        stringParam("edits", "Changes to the last program: JSON list [{\"find\":\"exact piece of the code\",\"replace\":\"new piece\"}]. 'find' must be in it exactly once.")
        stringParam("read", "\"true\" = only give back the last program, to prepare edits.")
        stringParam("undo", "\"true\" = back to the version before the last edits, when they made it worse or the user wants it back.")
        stringParam("zoom", "Step closer to your last drawing: \"x,y,w,h\" in the units of draw(), for example \"200,300,250,250\" = a face. You see that part big, next to the same part of a layout reference.")
        stringParam("size", "Shape of the picture, default 1200x900. Choose what fits: 900x1200 one person or pet, 700x1550 phone wallpaper, 1040x1040 square, 1390x780 film. W and H in draw() are exactly this. With a layout reference it is taken from the picture.")
        stringParam("still", "\"true\" = a normal still picture, false (default) = it moves.")
    }

    private fun JsonObject.text(k: String): String? = get(k)?.takeIf { !it.isJsonNull }?.let { if (it.isJsonPrimitive) it.asString else it.toString() }?.takeIf { it.isNotBlank() }

    /** What the last drawing was for: the user's message, its card in the chat, and how often the model has looked at it. */
    private class Shown(val request: Long?, val card: Long, val code: String, val looks: Int, val still: Boolean, /** Versions before edits, oldest first. */ val older: List<String>, /** What it looks like, half size, if the model has seen it. */ val view: Bitmap? = null)
    @Volatile private var shown: Shown? = null

    private fun jpeg(b: Bitmap, q: Int) = java.io.ByteArrayOutputStream().let { o -> b.compress(Bitmap.CompressFormat.JPEG, q, o); Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP) }

    override suspend fun answer(ctx: Context, args: JsonObject): SeeingTool.Answer {
        _looking.value = null
        val file = File(File(ctx.filesDir, "draw_code").apply { mkdirs() }, "last.js"); val last = withContext(Dispatchers.IO) { if (file.exists()) file.readText() else null }
        fun say(s: String) = SeeingTool.Answer(s)
        if (shown == null) withContext(Dispatchers.IO) { shown = restore(ctx) }
        if (args.text("read").equals("true", ignoreCase = true)) return say(last ?: "ERROR: there is no program yet.")
        val edits = args.text("edits"); val new = args.text("code")
        args.text("zoom")?.let { z -> if (edits == null && new == null) return zoom(ctx, last ?: return say("ERROR: there is no program yet."), z) }
        val undo = new == null && edits == null && args.text("undo").equals("true", ignoreCase = true)
        val draft = if (new != null) CodePage.clean(new) else if (undo) shown?.takeIf { it.code == last }?.older?.lastOrNull() ?: return say("ERROR: there is no version before this one.") else if (edits != null) {
            try { change(last ?: return say("ERROR: there is no program yet - pass 'code'."), edits) } catch (e: IllegalArgumentException) { return say("ERROR: ${e.message} Nothing was changed. Call draw_code with read=\"true\" to see the program.") }
        } else return say("ERROR: missing 'code': JavaScript with  function draw(c, W, H, t) { ... }")
        if (draft.length > CodePage.MAX) return say("ERROR: the program is too long (${draft.length} characters, at most ${CodePage.MAX}).")

        val request = StateManager.messages.value.lastOrNull { it.role == MessageRole.USER }?.id
        val before = shown?.takeIf { it.request == request && request != null }
        // edits right after a drawing for the same message repair that drawing; everything else is a new one
        val repair = before?.takeIf { new == null && it.code == last }
        val looks = before?.looks ?: 0; val eyes = eyes(); val look = looks < LOOKS && eyes && !undo
        if (repair != null && !undo && eyes && looks >= LOOKS) return say("You have no look left, and a repair that nobody sees can break the drawing, so nothing was changed. Did the last edits make it worse? Then draw_code with undo=\"true\". Otherwise answer the user now in one short sentence.")

        val ref = DrawRefTool.forRequest(request)
        val size = CodePage.parse(args.text("size")) ?: ref?.size?.takeIf { new != null } ?: CodePage.size(draft); val code = CodePage.sized(draft, size)
        val still = args.text("still")?.equals("true", ignoreCase = true) ?: (new == null && shown?.code == last && shown?.still == true)
        val was = shown?.takeIf { new == null && it.code == last && CodePage.size(it.code) == size }?.view
        val r = CodeCheck.run(ctx, code, if (still) size.width(1_920_000) else 0, look, ref?.filled(size.w, size.h), was)
        Log.i("CodeDraw", "check: ${r.error ?: "ok"} line ${r.line}, ${r.ms}ms a frame, ${r.shaders} shaders ${r.sharp}% sharp, blank ${r.blank}, moves ${r.moves}, ${code.length} characters, $size, repair ${repair != null}, look ${looks + 1}, picture for the model ${r.sheet != null}")
        val good = r.error == null && !r.blank
        // a repair that breaks a drawing that worked is thrown away; a new program is kept, so that edits can fix it
        if (good || repair == null) withContext(Dispatchers.IO) { file.writeText(code) }
        if (!good) {
            val at = code.lines().getOrNull(r.line - 1)?.trim()?.take(160)
            val why = if (r.error != null) "the program does not run: ${r.error}" + (if (at != null) " (line ${r.line}: $at)" else "") else "the program runs but the picture is empty (one colour)"
            return say(
                if (repair != null) "ERROR: with these edits $why. They were not used: the program and the drawing in the chat are still the ones from before."
                else "ERROR: $why. Nothing was shown. Fix it with draw_code 'edits' - do not write the whole program again."
            )
        }

        val message = if (still) {
            val b64 = withContext(Dispatchers.Default) { r.picture?.let { jpeg(it, 92) } } ?: return say("ERROR: this phone could not make the picture.")
            ChatMessage(role = MessageRole.ASSISTANT, content = "", images = listOf(b64), imageCaption = "Made on your phone with BabyDraw")
        } else ChatMessage(
            role = MessageRole.ASSISTANT, content = "", livingScene = JsonObject().apply { addProperty("code", code) }.toString(),
            llmContentOverride = "[An animated drawing was shown to the user here. draw_code 'edits' can change it.]"
        )
        val changed = repair != null && StateManager.updateMessage(ctx, repair.card) {
            it.copy(images = message.images, imageCaption = message.imageCaption, livingScene = message.livingScene, llmContentOverride = message.llmContentOverride)
        }
        if (!changed) StateManager.addMessage(ctx, message)
        val card = if (changed) repair!!.card else message.id
        val from = shown?.takeIf { it.code == last }; val older = from?.older.orEmpty() // a program that never ran is no version
        shown = Shown(request, card, code, looks + if (r.sheet != null) 1 else 0, still, if (undo) older.dropLast(1) else if (new == null && from != null) (older + from.code).takeLast(12) else emptyList(),
            r.sheet?.let { s -> withContext(Dispatchers.Default) { Bitmap.createScaledBitmap(Bitmap.createBitmap(s, 0, 0, size.w, size.h), size.w / 2, size.h / 2, true) } })
        withContext(Dispatchers.IO) { shown?.let { keep(ctx, it) } }
        if (undo) return say("The version before the last edits is back in the chat. " + (if (eyes && looks < LOOKS) "If you know a better way to repair it, use smaller 'edits'. Otherwise" else "Now") + " answer the user in one short sentence.")

        val slow = if (r.ms > 150) " It is slow (${r.ms} ms a frame): next time fewer strokes and less shadowBlur." else if (!still && r.sharp < 45) " The shaders are heavy for this phone, so they move at ${r.sharp}% of the sharpness: next time fewer steps and octaves." else ""
        val frozen = if (still || r.moves) "" else " BUT NOTHING IN IT MOVES: it has to be  function draw(c, W, H, t)  and use t (seconds), for example Math.sin(t)."
        val what = if (still) "The picture is in the chat." else if (frozen.isNotEmpty()) "The drawing is in the chat (a tap makes it full screen).$frozen" else "The drawing is in the chat and moving (a tap makes it full screen)."
        if (r.sheet == null && frozen.isNotEmpty() && before == null) return say("$what Repair that with ONE draw_code 'edits' call, then tell the user in one short sentence what it shows.")
        if (r.sheet == null) return say((if (changed) "Repaired: the drawing in the chat was replaced." else what) + " STOP - do not draw it again unless the user asks. Tell the user in one short sentence what it shows.$slow")
        _looking.value = card; val repairNote = repairNote(LOOKS - looks - 1)
        val note = when {
            was != null -> compare(size, ref != null) + repairNote
            ref == null -> look(size) + repairNote
            ref.use == CodeRef.Use.LAYOUT -> lookRef(size) + "It should be the same composition: is something missing, in the wrong place, too big or too small? " + withContext(Dispatchers.Default) { CodeRef.differences(tiny(r.sheet, size), tiny(ref.fitted(size.w, size.h), null), size) } + "\n" + repairNote
            ref.use == CodeRef.Use.STYLE -> lookRef(size) + "Only its colours, light and mood count: do yours match? " + repairNote
            else -> lookRef(size) + "Is it recognisable as this one? Compare the colours and where they are, markings, face, eyes, build. Pose and scene may differ. " + repairNote
        }
        val gpu = if (r.shaders == 0) "" else "\n" + GPU
        return SeeingTool.Answer((if (changed) "Repaired: the drawing in the chat was replaced." else what) + " Do not write it again. Tell the user in one short sentence what it shows.$slow", listOf(withContext(Dispatchers.Default) { jpeg(r.sheet, 88) }), (if (frozen.isEmpty()) note else "$note\nRepair this too:$frozen") + gpu)
    }

    /** Undo has to work after a restart of the app too. */
    private fun keep(ctx: Context, s: Shown) = try {
        File(File(ctx.filesDir, "draw_code"), "versions.json").writeText(JsonObject().apply { addProperty("code", s.code); addProperty("still", s.still); add("older", JsonArray().apply { s.older.forEach { add(it) } }) }.toString())
    } catch (e: Exception) { Log.w("CodeDraw", "versions not kept: ${e.message}"); Unit }
    private fun restore(ctx: Context): Shown? = try {
        File(File(ctx.filesDir, "draw_code"), "versions.json").takeIf { it.exists() }?.let { JsonParser.parseString(it.readText()).asJsonObject }?.let { o -> Shown(null, 0, o.get("code").asString, 0, o.get("still").asBoolean, o.getAsJsonArray("older").map { it.asString }) }
    } catch (_: Exception) { null }

    private suspend fun eyes() = DrawSettings.lookAtDrawing.value && StateManager.activeBackend.value?.let { ModelEyes.canSee(it) } == true

    /** A part of the last drawing, big. */
    private suspend fun zoom(ctx: Context, code: String, at: String): SeeingTool.Answer {
        val n = Regex("-?\\d+(\\.\\d+)?").findAll(at).map { it.value.toFloat().toInt() }.toList(); val z = CodePage.size(code)
        if (n.size != 4 || n[2] < 1 || n[3] < 1) return SeeingTool.Answer("ERROR: zoom has to be \"x,y,w,h\" inside $z.")
        if (!eyes()) return SeeingTool.Answer("ERROR: you cannot see pictures here. Go on without looking.")
        val request = StateManager.messages.value.lastOrNull { it.role == MessageRole.USER }?.id; val before = shown?.takeIf { it.request == request && request != null }; val looks = before?.looks ?: 0
        // a close look is only worth it if a repair, which has to be looked at too, can follow
        if (looks >= LOOKS - 1) return SeeingTool.Answer("No more close looks. " + if (looks < LOOKS) "One last draw_code with 'edits' is possible, if something is clearly wrong. Otherwise answer the user in one short sentence." else "Answer the user now in one short sentence.")
        val w = n[2].coerceIn(60, z.w); val h = n[3].coerceIn(60, z.h); val x = n[0].coerceIn(0, z.w - w); val y = n[1].coerceIn(0, z.h - h)
        val px = (z.w * 2).coerceAtMost(2400); val k = px / z.w.toFloat(); val r = CodeCheck.run(ctx, code, px)
        val all = r.picture ?: return SeeingTool.Answer("ERROR: no picture (${r.error ?: "this phone could not make it"}).")
        val ref = DrawRefTool.forRequest(request)?.takeIf { it.use != CodeRef.Use.STYLE }; val same = ref?.use == CodeRef.Use.LAYOUT; val other = if (same) ref?.filled(all.width, all.height) else null
        val out = withContext(Dispatchers.Default) {
            fun part(b: Bitmap) = Bitmap.createBitmap(b, (x * k).toInt(), (y * k).toInt(), (w * k).toInt().coerceIn(1, b.width - (x * k).toInt()), (h * k).toInt().coerceIn(1, b.height - (y * k).toInt()))
            val s = 900f / maxOf(w, h); val pw = (w * s).toInt().coerceAtLeast(1); val ph = (h * s).toInt().coerceAtLeast(1); val o = Bitmap.createBitmap(if (ref != null) pw * 2 + 10 else pw, ph, Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(o); val soft = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(part(all), null, android.graphics.Rect(0, 0, pw, ph), soft); if (ref != null) c.drawBitmap(if (other != null) part(other) else ref.fitted(pw, ph), null, android.graphics.Rect(pw + 10, 0, pw * 2 + 10, ph), soft); o
        }
        if (before != null) { shown = Shown(before.request, before.card, before.code, looks + 1, before.still, before.older, before.view); _looking.value = before.card }
        Log.i("CodeDraw", "zoom $x,$y ${w}x$h of $z, reference ${ref != null}, look ${looks + 1}")
        return SeeingTool.Answer("Here is x $x-${x + w}, y $y-${y + h} of your drawing.", listOf(withContext(Dispatchers.Default) { jpeg(out, 90) }),
            "[Automatic, from BabyBot, not from the user] x $x-${x + w}, y $y-${y + h} of your $z drawing, enlarged." + (if (ref != null) " Left: yours. Right: ${if (same) "the same place in the reference" else "the whole reference"}. What is different in shape, place and colour?" else "") + "\n" + repairNote(LOOKS - looks - 1))
    }

    companion object {
        private val _looking = MutableStateFlow<Long?>(null)
        /** The card the model is looking at right now, until it answers. */
        val looking = _looking.asStateFlow()

        private const val GPU = "For the shader: vertical stripes in mountains mean that the shading depends only on x (it needs a real 2D height or ridges that change with y too). Hard steps and seams come from a hash with fract(): use an integer hash."
        /** So often the model may see one drawing; every closer look counts too. */
        private const val LOOKS = 5
        private fun repairNote(left: Int) = if (left <= 0) "This was the last look, no more edits. Is it worse than the version before (parts moved apart, floating, missing)? Then draw_code with undo=\"true\". Otherwise answer the user in one short sentence." else "If your last edits made it worse (parts moved apart, floating, missing): draw_code with undo=\"true\". If something is wrong or could clearly be better: ONE draw_code call with 'edits', as many as it needs, up to replacing whole functions, but leave alone what already looks good. " +
            (if (left > 0) "You will see the result ($left more look${if (left == 1) "" else "s"}). " + (if (left > 1) "Not sure about a part, like the face? First draw_code with only 'zoom'. " else "") else "") +
            "Keep what is good. If it is good, do not touch it and answer the user in one short sentence."

        internal fun look(z: CodePage.Size) =
            "[Automatic, from BabyBot, not from the user] This is what your program really draws. Big: one moment, $z, so a place in the picture is the same place in your program (before any scale of your own). ${if (z.h > z.w) "Right" else "Below"}: three other moments, small.\n" +
                "Look at it like a strict art teacher. Is a part missing, in the wrong place, floating, cut off, doubled, hidden behind something? Text covered or hard to read? A line or edge that looks like a mistake? Does the face look right?\n"

        /** After edits: now and before next to each other, so that something good that got lost is noticed. */
        private fun compare(z: CodePage.Size, ref: Boolean) = "[Automatic, from BabyBot, not from the user] Big: your drawing NOW, after the edits, $z, so a place in the picture is the same place in your program (before any scale of your own). ${if (z.h > z.w) "Right, above" else "Below left"}: the version BEFORE the edits. ${if (z.h > z.w) "Right, below" else "Below right"}: ${if (ref) "the reference" else "now, at another moment"}.\n" +
            "First compare NOW with BEFORE as a whole, honestly: which one would the user rather have? Is something good gone (water, a part, light, depth, a face)? If BEFORE is better: undo, then at most a much smaller edit. "

        private fun lookRef(z: CodePage.Size) = "[Automatic, from BabyBot, not from the user] Big: what your program really draws, $z, so a place in the picture is the same place in your program (before any scale of your own). ${if (z.h > z.w) "Right, above" else "Below left"}: the reference. ${if (z.h > z.w) "Right, below" else "Below right"}: your drawing at another moment.\n" +
            "Look at it like a strict art teacher. Mistakes (parts missing, floating, cut off, hidden, text hard to read, a face that looks wrong)? "

        /** 40 x 30 pixels of a drawing (the upper part of a sheet) or of a reference. */
        private fun tiny(b: Bitmap, sheet: CodePage.Size?): IntArray {
            val top = if (sheet != null) Bitmap.createBitmap(b, 0, 0, sheet.w, sheet.h) else b; var s = top
            for (d in listOf(4, 10, 30)) s = Bitmap.createScaledBitmap(s, CodePage.W / d, CodePage.H / d, true)
            return IntArray(40 * 30).also { s.getPixels(it, 0, 40, 0, 0, 40, 30) }
        }

        /** Applies [{"find","replace"}] to a program. Every piece must be there exactly once. */
        internal fun change(code: String, edits: String): String {
            val j = try { JsonParser.parseString(CodePage.clean(edits)) } catch (e: Exception) { throw IllegalArgumentException("'edits' is not a JSON list.") }
            val list = if (j.isJsonArray) j.asJsonArray else JsonArray().apply { add(j) }; require(list.size() > 0) { "'edits' is empty." }
            var s = code
            list.forEachIndexed { i, e ->
                val o = e as? JsonObject ?: throw IllegalArgumentException("edit ${i + 1} is not an object."); val f = o.get("find")?.takeIf { it.isJsonPrimitive }?.asString?.replace("\r\n", "\n").orEmpty()
                require(f.isNotEmpty()) { "edit ${i + 1} has no 'find'." }; val at = s.indexOf(f)
                require(at >= 0) { "edit ${i + 1}: its 'find' is not in the program." }; require(s.indexOf(f, at + 1) < 0) { "edit ${i + 1}: its 'find' is there more than once - take a longer piece." }
                s = s.substring(0, at) + (o.get("replace")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()) + s.substring(at + f.length)
            }
            return s
        }
    }
}
