package baby.bot.app.model

/**
 * Represents a configured LLM endpoint.
 *
 * For local backends (Ollama, llama.cpp) we use host + port.
 * For cloud backends the host field holds the full API URL path and port is unused.
 */
data class LlmBackend(
    val id: String,
    val name: String,
    val type: BackendType,
    val host: String,               // e.g. "192.168.1.100" or "api.openai.com"
    val port: Int = 0,              // 0 means "use default/don't include"
    val useHttps: Boolean = false,
    val apiKey: String = "",
    val modelName: String = "",
    /**
     * Per-backend cap on output tokens. 0 means "client picks a safe
     * default". Currently consulted only by [AnthropicClient]; other
     * clients have their own per-API conventions and ignore this.
     */
    val maxOutputTokens: Int = 0,
    /**
     * Optional model identifier for image generation. Only used when
     * the backend type supports image generation (see [BackendType.
     * supportsImageGeneration]). Empty = use the backend's default
     * known-good image model (e.g. dall-e-3 for OpenAI).
     *
     * For backends without image-gen support this field is ignored.
     */
    val imageModelName: String = "",
    /**
     * Optional model identifier for video generation. Only used when
     * the backend type supports video generation (see [BackendType.
     * supportsVideoGeneration]). Empty = use the backend's default
     * known-good video model (veo-3.1-generate-preview for Gemini,
     * sora-2 for OpenAI).
     *
     * For backends without video-gen support this field is ignored.
     * Old saved backends deserialize with "" (see PersistenceManager.
     * parseBackend) so nothing breaks on upgrade.
     */
    val videoModelName: String = "",
    /**
     * Reasoning effort for OpenAI reasoning models ("low" | "medium" |
     * "high" | "xhigh"), sent as reasoning.effort on the /v1/responses
     * path. Ignored by every other backend/model. Defaults to "low":
     * fastest and cheapest, and plenty for chat + tool use. Picked from
     * the "Thinking" tile in the input bar's + menu. Backends saved
     * before this field existed load as "low" (PersistenceManager).
     */
    val reasoningEffort: String = "low",
    /**
     * How long every other model may think (Gemini, Claude, Ollama): one of
     * the levels in ModelThinking, "" = Auto, the provider's own default.
     * Not the field above: that one is saved as "low" on every old backend
     * although it was never sent, and would quietly turn them all down.
     */
    val thinking: String = "",
    val isActive: Boolean = false
) {
    /**
     * Full base URL ready for HTTP calls (no trailing slash).
     */
    fun baseUrl(): String {
        val scheme = if (useHttps) "https" else "http"
        val portPart = if (port > 0) ":$port" else ""
        return "$scheme://$host$portPart"
    }
}

/**
 * Can this saved backend really make images? OpenRouter and custom servers have no
 * default image model: without one set, every generate_image call is a 404.
 */
val LlmBackend.canMakeImages: Boolean
    get() = type.supportsImageGeneration &&
        (imageModelName.isNotBlank() || (type != BackendType.OPENROUTER && type != BackendType.CUSTOM))

enum class BackendType(
    val displayName: String,
    val defaultHost: String,
    val defaultPort: Int,
    val defaultHttps: Boolean,
    val needsApiKey: Boolean,
    val hasModelListing: Boolean,
    /**
     * Whether this backend type has an image-generation API path.
     * Drives whether the generate_image tool is exposed to the LLM
     * when this backend is active, and whether the AddBackend dialog
     * shows an "Image model" field.
     */
    val supportsImageGeneration: Boolean = false,
    /**
     * Whether this backend type has a video-generation API path.
     * Unlike supportsImageGeneration this does NOT gate whether the
     * generate_video tool is exposed - the tool is registered for ALL
     * models (the media engine dispatches to any saved video-capable
     * backend, so a Gemma-on-Ollama conversation can still produce a
     * Veo video). It gates the AddBackend dialog's "Video model" field
     * and which saved backends the engine considers as renderers.
     *
     * Currently true for GEMINI (Veo via predictLongRunning) and
     * OPENAI (Sora via /v1/videos).
     */
    val supportsVideoGeneration: Boolean = false
) {
    OLLAMA(
        displayName = "Ollama",
        defaultHost = "192.168.1.100",
        defaultPort = 11434,
        defaultHttps = false,
        needsApiKey = false,
        hasModelListing = true
    ),
    OLLAMA_CLOUD(
        // Ollama's hosted cloud. Unlike local OLLAMA (native /api/chat via
        // OllamaClient), the cloud exposes an OpenAI-compatible layer at
        // https://ollama.com/v1/chat/completions with Bearer-key auth, so it
        // routes through OpenAiCompatibleClient (see ClientFactory) and
        // inherits its timeout / SYSTEM-fold / plan_state-recency handling.
        // The /api prefix is native-only; the OpenAI-compat path lives at /v1.
        // defaultHost shows in the editable Host field so users can change the
        // endpoint later without an app update.
        displayName = "Ollama Cloud",
        defaultHost = "ollama.com",
        defaultPort = 0,
        defaultHttps = true,
        needsApiKey = true,
        hasModelListing = true
    ),
    LLAMA_CPP(
        displayName = "llama.cpp server",
        defaultHost = "192.168.1.100",
        defaultPort = 8080,
        defaultHttps = false,
        needsApiKey = false,
        hasModelListing = false
    ),
    COMFYUI(
        // ComfyUI node-graph Stable Diffusion server, typically the
        // user's own GPU rig on the LAN. IMAGE-ONLY: no chat model
        // behind it - ComfyUiClient.chatStream explains that if
        // someone activates it as the conversation backend. Its job
        // is to be a renderer the media engine dispatches
        // generate_image calls to: free, private, unlimited, using
        // whatever checkpoint the rig has. The Model field holds the
        // checkpoint name; the Connect button lists installed
        // checkpoints via /object_info.
        displayName = "ComfyUI",
        defaultHost = "192.168.1.100",
        defaultPort = 8188,
        defaultHttps = false,
        needsApiKey = false,
        hasModelListing = true,
        supportsImageGeneration = true
    ),
    SD_WEBUI(
        // AUTOMATIC1111 Stable Diffusion WebUI (or Forge - same
        // /sdapi surface). Same image-only renderer role as COMFYUI
        // above; requires the server to be launched with --api.
        // Model field = checkpoint (listed via /sdapi/v1/sd-models),
        // empty = whatever the WebUI currently has loaded.
        displayName = "Stable Diffusion WebUI",
        defaultHost = "192.168.1.100",
        defaultPort = 7860,
        defaultHttps = false,
        needsApiKey = false,
        hasModelListing = true,
        supportsImageGeneration = true
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultHost = "api.openai.com",
        defaultPort = 0,
        defaultHttps = true,
        needsApiKey = true,
        hasModelListing = true,
        supportsImageGeneration = true,
        supportsVideoGeneration = true
    ),
    NVIDIA_NIM(
        // NVIDIA's hosted NIM catalog (build.nvidia.com). Exposes an
        // OpenAI-compatible surface at integrate.api.nvidia.com/v1 with
        // Bearer-key auth (keys are prefixed nvapi-), so it routes
        // through OpenAiCompatibleClient (see ClientFactory) exactly
        // like Ollama Cloud does - chat/completions, /models listing,
        // streaming and tool calling all work over the standard shapes.
        //
        // Model names are catalog-style "org/model" identifiers, e.g.
        // "nvidia/nemotron-3-super", "google/gemma-4-27b-it",
        // "deepseek-ai/deepseek-v4" - the /v1/models listing returns
        // them ready to use, so hasModelListing gives the user a picker
        // instead of guesswork.
        //
        // Free-tier notes (as of July 2026): dev keys are per-user,
        // ~40 requests/min best-effort, valid 6 months. That's a BYOK
        // arrangement - each user brings their own key, same as every
        // other cloud backend in this list.
        //
        // Reasoning-family models on NIM (Nemotron reasoning, DeepSeek,
        // GLM) return thinking as a separate reasoning_content field on
        // the streamed delta rather than <think> tags in content. The
        // standard content path works fine either way - reasoning text
        // simply isn't shown. Surfacing reasoning_content in the
        // thinking ticker is a possible follow-up, not a blocker.
        //
        // No image or video generation on this surface - the NIM
        // catalog's image models (SDXL etc.) use bespoke per-model
        // invoke endpoints, not the OpenAI images API shape, so
        // supportsImageGeneration stays false. generate_image /
        // generate_video still WORK in NIM conversations via the media
        // engine's fallback dispatch to a saved Gemini/OpenAI backend.
        displayName = "NVIDIA NIM",
        defaultHost = "integrate.api.nvidia.com",
        defaultPort = 0,
        defaultHttps = true,
        needsApiKey = true,
        hasModelListing = true
    ),
    OPENROUTER(
        displayName = "OpenRouter",
        defaultHost = "openrouter.ai",
        defaultPort = 0,
        defaultHttps = true,
        needsApiKey = true,
        hasModelListing = true,
        supportsImageGeneration = true
    ),
    ANTHROPIC(
        displayName = "Anthropic (Claude)",
        defaultHost = "api.anthropic.com",
        defaultPort = 0,
        defaultHttps = true,
        needsApiKey = true,
        hasModelListing = true
    ),
    GEMINI(
        displayName = "Google Gemini",
        defaultHost = "generativelanguage.googleapis.com",
        defaultPort = 0,
        defaultHttps = true,
        needsApiKey = true,
        hasModelListing = true,
        supportsImageGeneration = true,
        supportsVideoGeneration = true
    ),
    CUSTOM(
        displayName = "Custom (OpenAI-compatible)",
        defaultHost = "",
        defaultPort = 0,
        defaultHttps = false,
        needsApiKey = false,
        hasModelListing = true,
        supportsImageGeneration = true
    ),
    ON_DEVICE(
        displayName = "On-device",
        defaultHost = "",
        defaultPort = 0,
        defaultHttps = false,
        needsApiKey = false,
        hasModelListing = false
    )
}
