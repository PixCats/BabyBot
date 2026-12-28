package baby.bot.app.managers

import baby.bot.app.model.BackendType
import baby.bot.app.model.LlmBackend

/**
 * Best-effort detection of whether the active backend/model supports image input.
 * Used to decide whether to show the "attach image" button and warn on mismatch.
 */
object ModelCapabilities {

    fun supportsVision(backend: LlmBackend): Boolean {
        val model = backend.modelName.lowercase()
        return when (backend.type) {
            // Trust the user for self-hosted backends - same reasoning as
            // LLAMA_CPP and CUSTOM below. User pulled the model deliberately
            // and knows what it supports; hiding the attach button on an
            // unknown-to-our-whitelist model just blocks them from using
            // a real capability. If they attach an image to a text-only
            // model, the model will say "I can't see images" - that's
            // cheap, informative, and recoverable. Maintaining a whitelist
            // of every multimodal Ollama release is a losing battle as the
            // ecosystem moves fast.
            //
            // [ollamaModelHasVision] below is kept around for future use
            // (e.g. a "this looks like a vision model" hint, or a smart
            // default warning) but no longer gates the attach button.
            BackendType.OLLAMA -> true
            BackendType.OLLAMA_CLOUD -> true
            BackendType.LLAMA_CPP -> true   // user knows what they loaded
            BackendType.OPENAI -> openAiHasVision(model)
            BackendType.OPENROUTER -> openRouterHasVision(model)
            // Trust the user for NIM - same reasoning as Ollama above. The
            // tail-matching heuristic (openRouterHasVision) misses a lot of
            // real NIM vision models whose ids don't happen to contain
            // "vision" / "vl" / "gpt-*" / "claude" / "gemini" - e.g.
            // nvidia/nemotron-nano-vl, microsoft/phi-3.5-vision, mistral's
            // Pixtral catalog entries, various VLMs published under lab
            // slugs. Hiding the attach button on those blocks a real
            // capability the send path already supports:
            // OpenAiCompatibleClient sends images to NIM as image_url +
            // data: URLs exactly like it does to Ollama Cloud, and the NIM
            // OpenAI-compatible surface accepts them on any vision model.
            // If the user attaches an image to a text-only model the model
            // just says "I can't see images" - cheap, informative,
            // recoverable. Same trade-off we already accepted for Ollama.
            BackendType.NVIDIA_NIM -> true
            // Image RENDERERS, not readers - they generate pictures but
            // can't look at attached ones (and can't chat at all).
            BackendType.COMFYUI, BackendType.SD_WEBUI -> false
            BackendType.ANTHROPIC -> true   // all Claude 3+ models support vision
            BackendType.GEMINI -> true      // all Gemini models support vision
            BackendType.CUSTOM -> true      // assume yes, let user find out
            BackendType.ON_DEVICE -> false
        }
    }

    /**
     * Returns true if [m] looks like one of the multimodal Ollama families
     * we explicitly know about. NOT used by [supportsVision] anymore (see
     * comment there about trusting the user), but kept for potential future
     * UX hints or smart-default warnings - e.g. "you attached an image but
     * this model name doesn't look multimodal, are you sure?"
     */
    private fun ollamaModelHasVision(m: String): Boolean {
        // Known multimodal families on Ollama
        val visionFamilies = listOf(
            "llava", "bakllava", "moondream", "llama3.2-vision",
            "minicpm-v", "qwen2-vl", "qwen2.5-vl", "qwen3-vl",
            "gemma3", "gemma4",        // Gemma 3 onwards is multimodal
            "internvl", "pixtral", "mistral-small3.1"
        )
        return visionFamilies.any { m.contains(it) }
    }

    private fun openAiHasVision(m: String): Boolean {
        // gpt-4o, gpt-4-vision, gpt-4-turbo, gpt-4.1, gpt-5, gpt-6, etc.
        // Any gpt-<N> with N >= 4 is multimodal. Was a fixed gpt-4/gpt-5
        // list, which silently treated gpt-6.x as text-only (images never
        // sent). Major-version check covers future majors too.
        val gptMajor = Regex("""^gpt-(\d+)""").find(m)?.groupValues?.get(1)?.toIntOrNull()
        return (gptMajor != null && gptMajor >= 4) ||
            m.contains("vision") || m.contains("omni") || m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")
    }

    /** Only the name to go by (see ModelEyes). */
    internal fun nameSaysVision(model: String): Boolean = openRouterHasVision(model.lowercase())

    private fun openRouterHasVision(m: String): Boolean {
        // OpenRouter uses provider/model format. Match on the model part.
        val tail = m.substringAfterLast('/')
        return openAiHasVision(tail) || ollamaModelHasVision(tail) ||
            tail.contains("claude") || tail.contains("gemini") ||
            tail.contains("vision") || tail.contains("vl")
    }
}
