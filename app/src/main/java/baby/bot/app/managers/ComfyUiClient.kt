package baby.bot.app.managers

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
import java.net.URLEncoder
import java.util.UUID
import kotlin.random.Random

/**
 * Client for ComfyUI, the node-graph Stable Diffusion server. IMAGE-
 * ONLY backend, same deal as SdWebUiClient: no chat model behind it,
 * chatStream explains itself, and the real job is being a renderer
 * the media engine dispatches generate_image calls to - the user's
 * own GPU rig, free and private.
 *
 * ComfyUI's API is a node graph, not a txt2img form. Flow (all
 * relative to backend.baseUrl(), default port 8188):
 *
 *   1. SUBMIT   POST /prompt  { "prompt": <workflow graph>,
 *                               "client_id": "<uuid>" }
 *               -> { "prompt_id": "..." }
 *   2. POLL     GET /history/{prompt_id}
 *               empty {} while queued/running; once finished the
 *               entry appears with an "outputs" map keyed by node id,
 *               each carrying images: [{filename, subfolder, type}].
 *               Errors surface under status.status_str == "error".
 *   3. FETCH    GET /view?filename=...&subfolder=...&type=output
 *               -> raw image bytes (PNG).
 *
 * The workflow we submit is the canonical minimal txt2img graph -
 * CheckpointLoaderSimple -> CLIPTextEncode x2 (positive/negative) ->
 * EmptyLatentImage -> KSampler -> VAEDecode -> SaveImage - built as a
 * map with the same node ids ComfyUI's own default template uses.
 * This covers standard SD1.5/SDXL-style checkpoints. Split-weights
 * setups (Flux with separate UNet/CLIP loaders, custom LoRA chains)
 * need a custom workflow, which is future-feature territory: the
 * right shape for that later is letting the user paste an exported
 * API-format workflow JSON with {PROMPT} placeholders.
 *
 * Checkpoint selection: backend.modelName, populated by the Connect
 * button's picker via /object_info (see listModels). Unlike the
 * WebUI, ComfyUI has no server-side "currently loaded" default - the
 * graph MUST name a checkpoint, so an empty modelName falls back to
 * the first checkpoint the server reports.
 */
object ComfyUiClient : LlmClient {

    private val client = HttpClientHolder.client
    private val gson = Gson()

    // Same defaults + rationale as SdWebUiClient: SDXL-native sizes,
    // conservative universal sampler. ComfyUI sampler ids are lowercase
    // internal names, not the WebUI display names - "euler_ancestral"
    // here IS "Euler a" there.
    private const val STEPS = 28
    private const val CFG_SCALE = 6.5
    private const val SAMPLER = "euler_ancestral"
    private const val SCHEDULER = "normal"
    private const val DEFAULT_NEGATIVE =
        "blurry, low quality, watermark, text, deformed, disfigured"
    private const val POLL_INTERVAL_MS = 2_000L
    // Generous ceiling: first generation after server start pays the
    // checkpoint load (tens of seconds on big models) on top of the
    // render itself.
    private const val TIMEOUT_MS = 5 * 60 * 1000L

    override fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Flow<ChatChunk> = flow {
        emit(
            ChatChunk.Error(
                "${backend.name} is an image-generation backend (ComfyUI), not a chat " +
                    "model. Select a chat backend as active - BabyBot will still use " +
                    "this one automatically when you ask for images."
            )
        )
    }

    /**
     * List installed checkpoints via node metadata: /object_info/
     * CheckpointLoaderSimple describes the node's inputs, and the
     * ckpt_name input's first element is the array of valid values -
     * i.e. every checkpoint file the server can load.
     */
    override suspend fun listModels(backend: LlmBackend): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(backend.baseUrl() + "/object_info/CheckpointLoaderSimple")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            Exception("HTTP ${response.code} - is ComfyUI running on this host/port?")
                        )
                    }
                    val root = JsonParser.parseString(response.body?.string() ?: "{}").asJsonObject
                    val names = root
                        .getAsJsonObject("CheckpointLoaderSimple")
                        ?.getAsJsonObject("input")
                        ?.getAsJsonObject("required")
                        ?.getAsJsonArray("ckpt_name")
                        ?.takeIf { it.size() > 0 }
                        ?.get(0)?.asJsonArray
                        ?.mapNotNull { it.asString }
                        ?: emptyList()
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
            val (width, height) = when (aspect?.lowercase()) {
                "wide", "landscape" -> 1216 to 832
                "portrait", "tall", "vertical" -> 832 to 1216
                else -> 1024 to 1024
            }

            // The graph must name a checkpoint - resolve one.
            val checkpoint = backend.modelName.ifBlank {
                val listed = listModels(backend).getOrNull()
                listed?.firstOrNull()
                    ?: return@withContext Result.failure(
                        Exception(
                            "No checkpoint selected and the server reported none. Set the " +
                                "Model field in this backend's settings to a checkpoint file."
                        )
                    )
            }

            // ---- Build the canonical txt2img graph ----
            // Node ids match ComfyUI's own default template so anyone
            // reading server logs sees a familiar shape. Random seed
            // per call - identical prompts should give fresh images,
            // matching how every other provider in the app behaves.
            val workflow = mapOf(
                "4" to mapOf(
                    "class_type" to "CheckpointLoaderSimple",
                    "inputs" to mapOf("ckpt_name" to checkpoint)
                ),
                "5" to mapOf(
                    "class_type" to "EmptyLatentImage",
                    "inputs" to mapOf(
                        "width" to width,
                        "height" to height,
                        "batch_size" to 1
                    )
                ),
                "6" to mapOf(
                    "class_type" to "CLIPTextEncode",
                    "inputs" to mapOf(
                        "text" to prompt,
                        "clip" to listOf("4", 1)
                    )
                ),
                "7" to mapOf(
                    "class_type" to "CLIPTextEncode",
                    "inputs" to mapOf(
                        "text" to DEFAULT_NEGATIVE,
                        "clip" to listOf("4", 1)
                    )
                ),
                "3" to mapOf(
                    "class_type" to "KSampler",
                    "inputs" to mapOf(
                        "seed" to Random.nextLong(0, Long.MAX_VALUE),
                        "steps" to STEPS,
                        "cfg" to CFG_SCALE,
                        "sampler_name" to SAMPLER,
                        "scheduler" to SCHEDULER,
                        "denoise" to 1.0,
                        "model" to listOf("4", 0),
                        "positive" to listOf("6", 0),
                        "negative" to listOf("7", 0),
                        "latent_image" to listOf("5", 0)
                    )
                ),
                "8" to mapOf(
                    "class_type" to "VAEDecode",
                    "inputs" to mapOf(
                        "samples" to listOf("3", 0),
                        "vae" to listOf("4", 2)
                    )
                ),
                "9" to mapOf(
                    "class_type" to "SaveImage",
                    "inputs" to mapOf(
                        "filename_prefix" to "BabyBot",
                        "images" to listOf("8", 0)
                    )
                )
            )

            // ---- Phase 1: submit ----
            val submitBody = mapOf(
                "prompt" to workflow,
                "client_id" to UUID.randomUUID().toString()
            )
            val submitRequest = Request.Builder()
                .url(backend.baseUrl() + "/prompt")
                .post(gson.toJson(submitBody).toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .build()
            val promptId = client.newCall(submitRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(400) ?: ""
                    return@withContext Result.failure(
                        Exception("ComfyUI submit failed: HTTP ${response.code}: $errBody")
                    )
                }
                val obj = JsonParser.parseString(response.body?.string() ?: "{}").asJsonObject
                obj.get("prompt_id")?.asString
                    ?: return@withContext Result.failure(
                        Exception("ComfyUI submit returned no prompt_id")
                    )
            }

            // ---- Phase 2: poll history ----
            val historyUrl = backend.baseUrl() + "/history/$promptId"
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            var outputs: com.google.gson.JsonObject? = null
            while (System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                val pollRequest = Request.Builder().url(historyUrl).get().build()
                val done = client.newCall(pollRequest).execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    val root = JsonParser.parseString(response.body?.string() ?: "{}").asJsonObject
                    val entry = root.getAsJsonObject(promptId) ?: return@use false
                    // Surface graph-execution errors (missing node,
                    // OOM, bad checkpoint) instead of timing out on them.
                    val statusStr = entry.getAsJsonObject("status")
                        ?.get("status_str")?.takeIf { !it.isJsonNull }?.asString
                    if (statusStr == "error") {
                        throw Exception(
                            "ComfyUI execution failed - check the server console. " +
                                "Common causes: checkpoint needs a different loader " +
                                "(split-weights models like Flux need a custom " +
                                "workflow), or the GPU ran out of memory."
                        )
                    }
                    val out = entry.getAsJsonObject("outputs")
                    if (out != null && out.size() > 0) {
                        outputs = out
                        true
                    } else false
                }
                if (done) break
            }
            val finalOutputs = outputs
                ?: return@withContext Result.failure(
                    Exception(
                        "ComfyUI generation timed out after ${TIMEOUT_MS / 1000}s. Large " +
                            "checkpoints take a while on first load - trying again usually works."
                    )
                )

            // ---- Phase 3: fetch the first image ----
            // Outputs are keyed by node id; find the first node that
            // produced images (our SaveImage node "9" in the default
            // graph, but scan generically so a modified graph still works).
            var filename: String? = null
            var subfolder = ""
            var type = "output"
            for ((_, nodeOut) in finalOutputs.entrySet()) {
                val imagesArr = nodeOut.asJsonObject.getAsJsonArray("images") ?: continue
                if (imagesArr.size() == 0) continue
                val img = imagesArr[0].asJsonObject
                filename = img.get("filename")?.asString
                subfolder = img.get("subfolder")?.asString ?: ""
                type = img.get("type")?.asString ?: "output"
                break
            }
            if (filename == null) {
                return@withContext Result.failure(
                    Exception("ComfyUI finished but produced no image outputs.")
                )
            }

            val viewUrl = backend.baseUrl() + "/view" +
                "?filename=" + URLEncoder.encode(filename, "UTF-8") +
                "&subfolder=" + URLEncoder.encode(subfolder, "UTF-8") +
                "&type=" + URLEncoder.encode(type, "UTF-8")
            val viewRequest = Request.Builder().url(viewUrl).get().build()
            client.newCall(viewRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        Exception("ComfyUI image fetch failed: HTTP ${response.code}")
                    )
                }
                val bytes = response.body?.bytes()
                    ?: return@withContext Result.failure(
                        Exception("ComfyUI image fetch returned an empty body")
                    )
                Result.success(bytes)
            }
        } catch (e: Exception) {
            Result.failure(Exception(humanMessage(e), e))
        }
    }
}
