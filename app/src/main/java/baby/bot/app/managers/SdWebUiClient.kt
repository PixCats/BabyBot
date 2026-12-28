package baby.bot.app.managers

import android.util.Base64
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.tools.Tool
import baby.bot.app.tools.ToolResult
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Client for AUTOMATIC1111 Stable Diffusion WebUI (and Forge, which
 * exposes the same /sdapi surface). This is an IMAGE-ONLY backend:
 * it has no chat model behind it, so chatStream emits a friendly
 * explanation instead of trying to converse. Its purpose is to be a
 * renderer the media engine (GenerateImageTool) can dispatch to -
 * typically the user's own GPU rig on the LAN: free, private,
 * unlimited generations with whatever checkpoint they've got loaded.
 *
 * API summary (all relative to backend.baseUrl(), default port 7860,
 * WebUI must be launched with the --api flag):
 *   GET  /sdapi/v1/sd-models   -> [{ "title", "model_name", ... }]
 *   POST /sdapi/v1/txt2img     -> { "images": ["<base64 png>"], ... }
 *
 * txt2img is SYNCHRONOUS - the HTTP call blocks until the image is
 * rendered (seconds on a real GPU). No polling needed, unlike ComfyUI.
 *
 * Checkpoint selection: the backend's modelName field (populated by
 * the Connect button's model picker from /sdapi/v1/sd-models) is sent
 * as override_settings.sd_model_checkpoint, the standard per-request
 * way to pick a checkpoint without permanently switching the server.
 * Empty modelName = whatever the WebUI currently has loaded.
 */
object SdWebUiClient : LlmClient {

    private val client = HttpClientHolder.client
    private val gson = Gson()

    // Generation defaults. Sized for SDXL-class checkpoints (1024
    // native) since that's what current rigs overwhelmingly run; on an
    // SD1.5 checkpoint (512-native) these resolutions can double
    // subjects - if that ever bites, halving the numbers is the fix.
    // "Euler a" is deliberately chosen as the sampler: it's the one
    // name accepted by every A1111/Forge version ever shipped, whereas
    // the fancier names ("DPM++ 2M Karras" etc.) got renamed/split
    // across versions and 400 on mismatches.
    private const val STEPS = 28
    private const val CFG_SCALE = 6.5
    private const val SAMPLER = "Euler a"
    private const val DEFAULT_NEGATIVE =
        "blurry, low quality, watermark, text, deformed, disfigured"

    override fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Flow<ChatChunk> = flow {
        emit(
            ChatChunk.Error(
                "${backend.name} is an image-generation backend (Stable Diffusion WebUI), " +
                    "not a chat model. Select a chat backend as active - BabyBot will still " +
                    "use this one automatically when you ask for images."
            )
        )
    }

    /**
     * List installed checkpoints so the AddBackend dialog's model
     * picker can offer them. Uses model_name (the clean name) rather
     * than title (which appends the weights hash).
     */
    override suspend fun listModels(backend: LlmBackend): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(backend.baseUrl() + "/sdapi/v1/sd-models")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            Exception(
                                "HTTP ${response.code} - is the WebUI running with the --api flag?"
                            )
                        )
                    }
                    val arr = JsonParser.parseString(response.body?.string() ?: "[]").asJsonArray
                    val names = arr.mapNotNull { el ->
                        el.asJsonObject.get("model_name")?.asString
                    }
                    Result.success(names)
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    override suspend fun generateImage(
        backend: LlmBackend,
        prompt: String,
        aspect: String?
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            // SDXL-standard bucket resolutions per aspect.
            val (width, height) = when (aspect?.lowercase()) {
                "wide", "landscape" -> 1216 to 832
                "portrait", "tall", "vertical" -> 832 to 1216
                else -> 1024 to 1024
            }

            val body = mutableMapOf<String, Any>(
                "prompt" to prompt,
                "negative_prompt" to DEFAULT_NEGATIVE,
                "steps" to STEPS,
                "cfg_scale" to CFG_SCALE,
                "sampler_name" to SAMPLER,
                "width" to width,
                "height" to height
            )
            if (backend.modelName.isNotBlank()) {
                // Per-request checkpoint selection - doesn't permanently
                // switch the server's loaded model for other clients.
                body["override_settings"] = mapOf(
                    "sd_model_checkpoint" to backend.modelName
                )
                body["override_settings_restore_afterwards"] = true
            }

            val request = Request.Builder()
                .url(backend.baseUrl() + "/sdapi/v1/txt2img")
                .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(300) ?: ""
                    return@withContext Result.failure(
                        Exception("SD WebUI txt2img failed: HTTP ${response.code}: $errBody")
                    )
                }
                val obj = JsonParser.parseString(response.body?.string() ?: "{}").asJsonObject
                val imagesArr = obj.getAsJsonArray("images")
                if (imagesArr == null || imagesArr.size() == 0) {
                    return@withContext Result.failure(
                        Exception("SD WebUI returned no images - check the server console for errors.")
                    )
                }
                // Images arrive as bare base64 PNG. Some configurations
                // (control extensions) prefix a data URL - strip it if
                // present so decode never chokes.
                val b64 = imagesArr[0].asString.substringAfter("base64,", imagesArr[0].asString)
                Result.success(Base64.decode(b64, Base64.DEFAULT))
            }
        } catch (e: Exception) {
            Result.failure(Exception(humanMessage(e), e))
        }
    }
}
