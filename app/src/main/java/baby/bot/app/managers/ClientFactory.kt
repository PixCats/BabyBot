package baby.bot.app.managers

import baby.bot.app.model.BackendType
import baby.bot.app.model.LlmBackend

/**
 * Returns the right LlmClient implementation for a given backend.
 * ModelManager uses this so it doesn't care about provider differences.
 */
object ClientFactory {

    fun forBackend(backend: LlmBackend): LlmClient? = when (backend.type) {
        BackendType.OLLAMA -> OllamaClient
        BackendType.OLLAMA_CLOUD,
        BackendType.OPENAI,
        BackendType.OPENROUTER,
        BackendType.NVIDIA_NIM,
        BackendType.LLAMA_CPP,
        BackendType.CUSTOM -> OpenAiCompatibleClient
        BackendType.ANTHROPIC -> AnthropicClient
        BackendType.GEMINI -> GeminiClient
        // Image-only renderers on the user's own hardware - no chat
        // model behind them, but they answer generateImage for the
        // media engine and listModels for the checkpoint picker.
        BackendType.COMFYUI -> ComfyUiClient
        BackendType.SD_WEBUI -> SdWebUiClient
        BackendType.ON_DEVICE -> null    // not yet implemented
    }
}
