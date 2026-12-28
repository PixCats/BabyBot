package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.ClientFactory
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.VideoUtils
import com.google.gson.JsonObject

/**
 * Generate a short video from a text prompt and show it in the chat.
 *
 * THE MEDIA ENGINE PATTERN: this tool is registered for EVERY model on
 * every backend, but since 2026-11 (decision D2) it only renders on the
 * ACTIVE backend:
 *
 *   1. If the ACTIVE backend supports video (Gemini/Veo, OpenAI/Sora),
 *      use it - the user's current provider choice is respected.
 *   2. Otherwise nothing renders. (It used to fall back to the FIRST
 *      SAVED video-capable backend; that spent money on a backend the
 *      user hadn't chosen for the chat, so it was removed.) The model is
 *      told which saved backend could do it, so it can tell the user.
 *
 * Same delivery shape as GenerateImageTool: the finished clip is
 * attached to a fresh ASSISTANT message (visible in chat AND carried in
 * LLM history - though only its text; the video file itself is never
 * sent to any model, see ChatMessage.videos), and the tool returns a
 * short confirmation string the model reads on its next round.
 *
 * TIMING: video generation takes 30s-3min. The tool blocks its
 * executor coroutine for the duration, same as research_topic does for
 * long research runs. The model should tell the user it's working on it
 * BEFORE calling (encouraged in the description below) so the wait
 * doesn't look like a hang.
 */
class GenerateVideoTool : Tool {
    override val name = "generate_video"
    override val description =
        "Generate a short AI video clip (4-12 seconds) from a text prompt. The video appears in the chat with a player - the user can watch it, seek, and save it to their gallery. " +
        "Use when the user asks to create/generate/make a video, clip, animation, or moving scene (e.g. 'make a video of waves at sunset', 'generate a clip of a cat chasing a laser'). " +
        "Format matters: pick aspect='portrait' when the user mentions TikTok, YouTube Shorts, Reels, a phone wallpaper, or anything vertical; pick 'wide' (default) for YouTube, cinematic scenes, or landscapes. " +
        "DO NOT use this to find existing real videos - it CREATES synthetic ones. For real videos, use the `search` tool. " +
        "Generation takes 1-3 minutes: tell the user you're starting the video BEFORE calling this tool, so they know to wait. " +
        "It renders ONLY on the user's ACTIVE backend when that backend can make videos (Google Gemini via Veo, OpenAI via Sora) - never on another saved backend. " +
        "If the active backend can't, the result says which saved backend could; tell the user to switch to it."

    override val parameters: JsonObject = schema {
        stringParam(
            "prompt",
            "Detailed description of the video to generate. Describe the subject, motion, camera work, style, mood and lighting - motion especially, since this is video: what MOVES and how. The user's request is a starting point; expand brief requests with cinematic detail. E.g. user says 'a video of rain' -> prompt 'Heavy rain falling on a quiet city street at night, neon signs reflecting in puddles, slow push-in camera, cinematic moody lighting'.",
            required = true
        )
        stringParam(
            "aspect",
            "Aspect ratio: 'wide' (16:9, default) for YouTube/cinematic/landscape scenes; 'portrait' (9:16) for TikTok, YouTube Shorts, Reels, and vertical phone content. Pick based on where the user says the video is for; default to 'wide' when unspecified.",
            required = false
        )
        intParam(
            "duration_seconds",
            "Requested clip length in seconds. Providers support 4-12s and clamp to their nearest supported value (Veo: 4/6/8, Sora: 4/8/12). Omit for the default (8s).",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val prompt = args.stringArg("prompt")?.trim()
        if (prompt.isNullOrBlank()) {
            return "Missing required 'prompt' argument."
        }
        val aspect = args.stringArg("aspect")
        val duration = args.intArg("duration_seconds") ?: 0

        // --- Active backend only (D2): no fallback to other saved backends ---
        val active = StateManager.activeBackend.value
        val renderer: LlmBackend? = active?.takeIf { it.type.supportsVideoGeneration }
        if (renderer == null) {
            val capable = StateManager.backends.value.filter { it.type.supportsVideoGeneration && it.apiKey.isNotBlank() }.map { it.name }.distinct().take(3)
            return "The active backend (${active?.name ?: "none"}) can't generate videos, and videos are only made on the active backend. " +
                (if (capable.isNotEmpty()) "Tell the user they can switch the chat to ${capable.joinToString(" / ")} to make the video. "
                 else "Tell the user to add and select a Google Gemini (Veo) or OpenAI (Sora) backend in Settings. ") +
                "Do not try another backend yourself."
        }

        val client = ClientFactory.forBackend(renderer)
            ?: return "No client available for backend type ${renderer.type.displayName}."

        val result = client.generateVideo(renderer, prompt, aspect, duration)
        val bytes = result.getOrElse { e ->
            return "Video generation failed on ${renderer.name}: ${e.message ?: "unknown error"}. " +
                "If this looks like a model-name error, the user may need to set the " +
                "'Video model' field in that backend's settings. For Gemini: " +
                "veo-3.1-generate-preview. For OpenAI: sora-2. Relay the error to the user."
        }

        // Persist the clip to app-private storage; the message carries
        // only the path (see ChatMessage.videos for why not base64).
        val path = VideoUtils.writeVideoFile(ctx, bytes)
            ?: return "Video was generated (${bytes.size / 1024}KB) but couldn't be " +
                "saved to storage - the device may be out of space."

        // Attach to a new assistant-role message - same rationale as
        // GenerateImageTool: a plain assistant message renders in chat
        // AND stays in LLM history (text only; the videos field is
        // never serialized to any provider).
        val msg = ChatMessage(
            role = MessageRole.ASSISTANT,
            content = "",
            videos = listOf(path)
        )
        StateManager.addMessage(ctx, msg)

        val sizeMb = "%.1f".format(bytes.size / (1024.0 * 1024.0))
        return "Video generated successfully (${sizeMb}MB) on ${renderer.name} and shown to the user " +
            "with a playback card in the chat. Briefly acknowledge it - don't describe " +
            "the video in detail since the user can watch it directly."
    }
}
