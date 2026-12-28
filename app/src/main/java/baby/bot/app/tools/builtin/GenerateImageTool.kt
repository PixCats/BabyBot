package baby.bot.app.tools.builtin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import baby.bot.app.managers.ClientFactory
import baby.bot.app.managers.DrawSettings
import baby.bot.app.managers.StateManager
import baby.bot.app.model.BackendType
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.canMakeImages
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream

/**
 * Generate an image from a text prompt and show it to the user.
 *
 * Uses the currently-active backend's image API. Each provider returns
 * raw bytes (PNG or JPEG); we re-encode to JPEG for consistency with
 * the rest of the app's image handling, attach to an assistant-role
 * tool-bubble message (visible in chat, hidden from LLM history) and
 * return a short confirmation the LLM reads in its next round.
 *
 * Why role=ASSISTANT, no flags:
 *  - Visible in chat: a regular assistant message renders normally,
 *    showing the image.
 *  - Carried in LLM history: the model sees its own generated image
 *    on the next round, which is the standard pattern for vision
 *    models. No provider rejects images in assistant turns when those
 *    images came from the model's own image-gen API.
 *
 * (Earlier attempt used isToolBubble=true, but that flag double-purposes
 * as both "filter from LLM history" AND "hide from chat unless special
 * embed" - my message had no special embed and got hidden.)
 */
class GenerateImageTool : Tool {
    override val name = "generate_image"
    override val description =
        "Generate a synthetic AI image from a text prompt. The image will appear in the chat for the user to see. " +
        "Use ONLY when the user asks to draw/create/generate/make/imagine an image, picture, drawing, illustration, etc. that doesn't exist as a real photo (e.g. 'draw me a sunset over mountains', 'create an image of a cyberpunk city', 'generate a logo for my band', 'imagine a dragon in space'). " +
        "DO NOT use this when the user asks to SEE existing real-world photos - 'show me pictures of Transylvania', 'what does the Eiffel Tower look like', 'find photos of Maine Coons'. " +
        "For those, use the `search` tool (or `research_topic` for broader topics) - those tools return real web images alongside the text answer. Generating synthetic Romania pictures when the user wants real Romania pictures is a critical bug. " +
        "It renders ONLY on the user's ACTIVE backend (the one they chose for this chat) when that backend can make images - it never uses another saved backend. " +
        "If the active backend can't make images, the result says so: then draw it yourself with the draw tool (if available) or tell the user which backend to switch to."

    override val parameters: JsonObject = schema {
        stringParam(
            "prompt",
            "Detailed description of the image to generate. Be specific - include subject, style, mood, lighting, composition. The user's request is a starting point; expand it with relevant detail when they're brief. E.g. user says 'draw a cat' -> prompt 'A cute orange tabby cat sitting on a windowsill, soft afternoon light, photorealistic'.",
            required = true
        )
        stringParam(
            "aspect",
            "Aspect ratio for the image. Pick based on what the user is asking for: 'square' (default, 1:1) for portraits, icons, abstract art, social media; 'wide' (16:9) for landscapes, banners, scenes, movie/cinema-style images; 'portrait' (9:16) for tall/vertical compositions, posters, phone wallpapers. If unsure, use 'square'.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val prompt = args.stringArg("prompt")?.trim()
        if (prompt.isNullOrBlank()) {
            return "Missing required 'prompt' argument."
        }
        val aspect = args.stringArg("aspect")

        if (!DrawSettings.generateAllowed()) {
            return "Image generation is turned off (Settings > Image creation is 'On-device only'). " +
                "Make the picture with the draw tool instead."
        }

        // ============================================================
        // ACTIVE BACKEND ONLY (decision D2, 2026-11). Earlier versions
        // fell back to any saved image-capable backend (local renderer
        // first, then cloud) - that produced images on a backend the
        // user hadn't chosen for this chat and could cost them money
        // without them knowing. Now: the active backend renders if it
        // can; otherwise nothing renders and the model is told why.
        // ============================================================
        val active = StateManager.activeBackend.value
        val saved = StateManager.backends.value
        val renderer: LlmBackend? = active?.takeIf { it.canMakeImages }
        if (renderer == null) {
            val capable = saved.filter { it.canMakeImages }.map { it.name }.distinct().take(4)
            return "The active backend (${active?.name ?: "none"}) can't generate images, and images are only made on the active backend. " +
                (if (active?.type?.supportsImageGeneration == true) "It has no 'Image model' set: the user can fill in that field in the backend settings. " else "") +
                (if (DrawSettings.drawAllowed()) "Make the picture yourself with the draw tool (BabyDraw, on the phone, free) - good for illustrated, poster, logo, 3D-rendered or flat styles. " else "") +
                (if (capable.isNotEmpty()) "Or tell the user they can switch the chat to ${capable.joinToString(" / ")} for AI image generation. " else "Or tell the user to add and select an image-capable backend (Gemini, OpenAI, OpenRouter, ComfyUI, Stable Diffusion WebUI) in Settings. ") +
                "Do not try another backend yourself."
        }

        val client = ClientFactory.forBackend(renderer)
            ?: return "No client available for backend type ${renderer.type.displayName}."

        // Same transient-blip retry policy as video generation: one
        // automatic retry when the failure smells like a provider
        // hiccup rather than a config problem. Matters more now that
        // local servers are in the mix (first call after rig boot can
        // catch the server mid-checkpoint-load).
        var result = client.generateImage(renderer, prompt, aspect)
        if (result.isFailure &&
            baby.bot.app.utils.VideoUtils.isTransientVideoError(result.exceptionOrNull()?.message)
        ) {
            kotlinx.coroutines.delay(10_000)
            result = client.generateImage(renderer, prompt, aspect)
        }
        val bytes = result.getOrElse { e ->
            return "Image generation failed on ${renderer.name}: ${e.message ?: "unknown error"}. " +
                "If this looks like a model-name error, the user may need to set the 'Image model' " +
                "field in the backend settings. For OpenAI: dall-e-3 or gpt-image-1. " +
                "For Gemini: gemini-3.1-flash-image-preview. For ComfyUI/SD WebUI: the Model " +
                "field must be an installed checkpoint. Relay the error to the user."
        }

        // Re-encode to JPEG for storage consistency. Providers may
        // return PNG (Gemini does) or JPEG (DALL-E). The chat layer
        // expects base64 JPEGs without prefix.
        val jpegB64 = encodeToJpegBase64(bytes)
            ?: return "Image generation produced bytes that couldn't be decoded as an image."

        // Attach to a new assistant-role message. NOT a tool bubble:
        // tool bubbles get filtered from the chat UI unless they carry
        // a SearchResultBundle or GeneratedFile embed (which an image
        // message doesn't have). A plain assistant message with images
        // attached renders correctly and is also kept in LLM history,
        // which is what we want.
        val modelLabel = renderer.imageModelName.ifBlank { renderer.modelName }.ifBlank { renderer.type.displayName }
        val msg = ChatMessage(
            role = MessageRole.ASSISTANT,
            content = "",
            images = listOf(jpegB64),
            imageCaption = "rendered by ${renderer.name} · $modelLabel"
        )
        StateManager.addMessage(ctx, msg)

        // Return a short confirmation. The LLM will see this on its
        // next round and produce a natural follow-up like "Here you
        // go!" or describe what it generated.
        val sizeKb = bytes.size / 1024
        return "Image generated successfully (${sizeKb}KB) on ${renderer.name} and shown to the user. " +
            "The image is now visible in the chat. Briefly acknowledge it - don't describe " +
            "the image in detail since the user can see it directly."
    }

    /**
     * Decode raw bytes (PNG or JPEG) and re-encode as JPEG base64.
     * Returns null if the bytes don't look like an image. JPEG quality
     * 90 is plenty for chat display; lower would save bandwidth but
     * generated images often have fine detail.
     */
    private fun encodeToJpegBase64(rawBytes: ByteArray): String? {
        val bmp: Bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
            ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            bmp.recycle()
        }
    }
}
