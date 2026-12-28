package baby.bot.app.managers

import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.tools.Tool
import baby.bot.app.tools.ToolCall
import baby.bot.app.tools.ToolResult
import kotlinx.coroutines.flow.Flow

/**
 * Common interface every provider client implements. Lets ModelManager treat
 * Ollama / OpenAI / Anthropic / Gemini / OpenRouter uniformly.
 */
interface LlmClient {
    /**
     * Streams a chat response. Emits Token chunks, then either Done, ToolCalls
     * (when the model wants to invoke tools), or Error.
     *
     * @param toolResults  results from tools called in the previous round, to be
     *                     fed back to the model for it to continue. Empty on first call.
     */
    fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool> = emptyList(),
        toolResults: List<ToolResult> = emptyList()
    ): Flow<ChatChunk>

    suspend fun listModels(backend: LlmBackend): Result<List<String>>

    /**
     * Generate an image. Returns raw image bytes (JPEG or PNG) on
     * success. Default implementation returns an "unsupported" failure;
     * clients with image generation APIs (OpenAI, Gemini, OpenRouter,
     * Custom OpenAI-compatible) override this.
     *
     * @param prompt    the image description from the LLM tool call
     * @param aspect    "square", "wide", or "portrait" - the LLM picks
     *                  based on the user's phrasing. Null = square default.
     */
    suspend fun generateImage(
        backend: LlmBackend,
        prompt: String,
        aspect: String?
    ): Result<ByteArray> = Result.failure(
        UnsupportedOperationException(
            "${backend.type.displayName} does not support image generation."
        )
    )

    /**
     * Generate a video. Returns raw MP4 bytes on success. Default
     * implementation returns an "unsupported" failure; clients with
     * video generation APIs override this:
     *  - GeminiClient  -> Veo via :predictLongRunning + operation polling
     *  - OpenAiCompatibleClient -> Sora via /v1/videos (OPENAI type only)
     *
     * Video generation is ASYNC on every provider - the implementations
     * block inside this suspend fun, polling until the operation
     * completes (typically 30s-3min). Callers run this from the tool
     * executor's coroutine, which already tolerates long tool runs
     * (research_topic takes comparably long).
     *
     * @param prompt          the video description from the LLM tool call
     * @param aspect          "wide" (16:9) or "portrait" (9:16 - Shorts/
     *                        TikTok format). Null = wide default.
     * @param durationSeconds requested clip length. Providers clamp to
     *                        their supported values (Veo 3.1: 4/6/8s).
     *                        0/negative = provider default.
     */
    suspend fun generateVideo(
        backend: LlmBackend,
        prompt: String,
        aspect: String?,
        durationSeconds: Int
    ): Result<ByteArray> = Result.failure(
        UnsupportedOperationException(
            "${backend.type.displayName} does not support video generation."
        )
    )
}

sealed class ChatChunk {
    data class Token(val text: String) : ChatChunk()
    data class ToolCalls(val calls: List<ToolCall>) : ChatChunk()
    /**
     * Inline image returned by the model in its chat response (not via a
     * tool call). Emitted by GeminiClient when Nano Banana Pro / Gemini 3
     * Image returns generated images as inline_data parts in the stream.
     * b64 is expected to be JPEG-encoded already (each client converts at
     * the source so downstream storage and the existing image/jpeg media
     * type in outbound requests stay consistent).
     */
    data class Image(
        val b64: String,
        val mimeType: String = "image/jpeg",
        val signature: String? = null
    ) : ChatChunk()
    data object Done : ChatChunk()
    data class Error(val message: String) : ChatChunk()
}
