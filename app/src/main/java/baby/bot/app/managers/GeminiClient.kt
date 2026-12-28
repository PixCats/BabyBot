package baby.bot.app.managers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.Tool
import baby.bot.app.tools.ToolCall
import baby.bot.app.tools.ToolResult
import baby.bot.app.tools.groupedByRound
import baby.bot.app.tools.pictureText
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Google Gemini with function calling.
 *
 * Tool protocol differences from OpenAI and Anthropic:
 *  - Tool definitions wrapped in tools[0].function_declarations[...]
 *  - Uses "parameters" (like OpenAI) not "input_schema" (like Anthropic)
 *  - Model emits "functionCall" parts with args already parsed as objects
 *    (no streaming fragment assembly needed)
 *  - Results come back as user-role "functionResponse" parts
 *  - Uses role "model" instead of "assistant"
 *  - Gemini is stricter about schema shape - won't accept unknown fields
 */
object GeminiClient : LlmClient {

    private const val TAG = "GeminiClient"
    // Veo long-running operation polling. 5s between polls keeps the
    // request count trivial (a 2min generation = 24 polls); 6min ceiling
    // covers queue spikes without letting a stuck operation pin the tool
    // executor forever.
    private const val VIDEO_POLL_INTERVAL_MS = 5_000L
    private const val VIDEO_TIMEOUT_MS = 6 * 60 * 1000L
    private val client = HttpClientHolder.client
    private val gson = Gson()

    override fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Flow<ChatChunk> = flow {
        val url = backend.baseUrl() +
            "/v1beta/models/${backend.modelName}:streamGenerateContent" +
            "?alt=sse&key=${backend.apiKey}"

        val contents = mutableListOf<Map<String, Any>>()

        // Hidden SYSTEM-role messages (plan_state, research_result) carry
        // per-round context the model MUST see. Gemini's contents array has no
        // system role, and these were being DROPPED (filter { role != SYSTEM }),
        // so Gemini - like Opus on the Anthropic path - never saw that a plan
        // already existed and looped make_plan, burning money. Fold them into
        // systemInstruction instead, the slot Gemini always reads.
        val systemContext = messages
            .filter { it.role == MessageRole.SYSTEM }
            .joinToString("\n\n") { it.content }

        // Translate chat history
        messages.filter { it.role != MessageRole.SYSTEM }.forEach { m ->
            val parts = mutableListOf<Map<String, Any>>()
            if (m.content.isNotBlank()) parts.add(mapOf("text" to m.content))

            // Only USER messages contribute inline_data parts to the
            // outbound conversation. Tool-generated images attached to
            // ASSISTANT messages (generate_image, show_map, image
            // memory lookups, find_image_match_online previews) do
            // NOT carry a thoughtSignature, and Gemini 3 Pro / Nano
            // Banana Pro Preview rejects model-role inline_data parts
            // that lack one with HTTP 400:
            //
            //   "image part is missing a thought_signature in
            //    content position N, par position M"
            //
            // Stripping them at the echo boundary stops the error
            // dead. Trade-off: the model can't visually recall a
            // previously-generated image - text continuations like
            // "do another one" still work because the text content
            // is preserved, but image-edit follow-ups like "make it
            // brighter" lose the reference. That's a v1.1 fix
            // (capture and thread thoughtSignature on generateImage
            // responses); for now, the regression is bounded and
            // beats a hard 400.
            if (m.role == MessageRole.USER) {
                m.images.forEach { b64 ->
                    parts.add(
                        mapOf(
                            "inline_data" to mapOf(
                                // Sniffed from magic bytes, not assumed.
                                // Gemini is more forgiving than Anthropic
                                // about mislabeled formats, but declaring
                                // the true type costs nothing and keeps
                                // all three outbound clients consistent
                                // (same fix as AnthropicClient's 400).
                                "mime_type" to baby.bot.app.utils.ImageUtils
                                    .sniffImageMimeFromBase64(b64),
                                "data" to b64
                            )
                        )
                    )
                }
            } else if (m.images.isNotEmpty()) {
                Log.d(
                    TAG,
                    "outbound: stripping ${m.images.size} model-role image(s) " +
                        "without thoughtSignature (would fail on Gemini 3 Pro)"
                )
                // If stripping leaves an empty parts list, Gemini will
                // 400 on "content has no parts". Insert a tiny text
                // marker so the turn structure survives.
                if (parts.isEmpty()) {
                    parts.add(mapOf("text" to "[image generated]"))
                }
            }

            contents.add(
                mapOf(
                    "role" to if (m.role == MessageRole.USER) "user" else "model",
                    "parts" to parts
                )
            )
        }

        // Replay the WHOLE turn's tool history, round by round: a model turn
        // with that round's functionCall parts, then a user turn with the
        // matching functionResponse parts. Used to be the last round only.
        //
        // Gemini requires exactly one functionResponse per functionCall in
        // the preceding model turn. Call-less correctives (originatingCall
        // == null, e.g. the pending-steps nudge) used to be emitted as extra
        // functionResponses, breaking that count; they now ride as a text
        // part after the responses in the same user turn.
        // Gemini attaches thoughtSignature only to the FIRST functionCall of
        // a parallel batch - the rest legitimately have none. So the thing
        // worth warning about is a round where NO call carries one.
        var roundsMissingSignature = 0
        for (group in toolResults.groupedByRound()) {
            val paired = group.filter { it.originatingCall != null }
            val orphans = group.filter { it.originatingCall == null }
            if (paired.isNotEmpty() &&
                paired.none { it.originatingCall!!.providerMetadata["thoughtSignature"] is String }
            ) roundsMissingSignature++
            val functionCallParts = paired.map { res ->
                val call = res.originatingCall!!
                // Build the part. functionCall is the call body; if we
                // have a Gemini 3 thoughtSignature, it goes at PART
                // level (sibling of functionCall), NOT inside the
                // functionCall object. Putting it inside functionCall
                // is a common mistake that leaves the API still
                // complaining "missing thought_signature".
                //
                // Gemini 2.x doesn't send signatures, so providerMetadata
                // is empty and the part is just { functionCall: {...} }.
                val partMap = mutableMapOf<String, Any>(
                    "functionCall" to mapOf(
                        "name" to call.name,
                        "args" to gson.fromJson(call.arguments.toString(), Map::class.java)
                    )
                )
                val signature = call.providerMetadata["thoughtSignature"] as? String
                if (signature != null) {
                    // (No per-call debug log: the whole turn is replayed
                    // every round now, so it would repeat for every past
                    // call on every round.)
                    partMap["thoughtSignature"] = signature
                }
                partMap
            }
            if (functionCallParts.isNotEmpty()) {
                contents.add(mapOf("role" to "model", "parts" to functionCallParts))
            }
            val userParts = mutableListOf<Map<String, Any>>()
            paired.forEach { res ->
                userParts += mapOf(
                    "functionResponse" to mapOf(
                        "name" to res.name,
                        "response" to mapOf("content" to res.output)
                    )
                )
            }
            val pictures = group.flatMap { it.pictures }
            pictures.forEach { b64 ->
                userParts += mapOf("inline_data" to mapOf("mime_type" to baby.bot.app.utils.ImageUtils.sniffImageMimeFromBase64(b64), "data" to b64))
            }
            if (pictures.isNotEmpty()) userParts += mapOf("text" to group.pictureText())
            if (orphans.isNotEmpty()) {
                userParts += mapOf("text" to orphans.joinToString("\n\n") { it.output })
            }
            if (userParts.isNotEmpty()) {
                // A corrective-only round right after a user turn: fold it
                // into that turn. Older Gemini models reject requests whose
                // turns don't alternate user/model.
                val last = contents.lastOrNull()
                val lastParts = last?.get("parts") as? List<*>
                if (paired.isEmpty() && last?.get("role") == "user" && lastParts != null) {
                    contents[contents.size - 1] = mapOf("role" to "user", "parts" to lastParts + userParts)
                } else {
                    contents.add(mapOf("role" to "user", "parts" to userParts))
                }
            }
        }
        if (roundsMissingSignature > 0) {
            // Normal on Gemini 2.x (no signatures at all). On Gemini 3+ a
            // round with none is what gets rejected. One line per request.
            Log.w(TAG, "$roundsMissingSignature replayed round(s) with no thoughtSignature - Gemini 3+ may reject this request")
        }

        val body = mutableMapOf<String, Any>("contents" to contents)
        if (!systemPrompt.isNullOrBlank() || systemContext.isNotBlank()) {
            val combined = listOf(
                systemPrompt?.takeIf { it.isNotBlank() },
                systemContext.takeIf { it.isNotBlank() }
            ).filterNotNull().joinToString("\n\n")
            body["systemInstruction"] = mapOf(
                "parts" to listOf(mapOf("text" to combined))
            )
        }
        if (tools.isNotEmpty()) {
            body["tools"] = listOf(
                mapOf("function_declarations" to tools.map { toGeminiToolSchema(it) })
            )
        }

        ModelThinking.toSend(backend)?.let {
            body["generationConfig"] = mapOf("thinkingConfig" to mapOf("thinkingLevel" to it))
        }

        val json = gson.toJson(body)
        val request = Request.Builder()
            .url(url)
            .post(json.toRequestBody("application/json".toMediaType()))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(300) ?: ""
                    emit(ChatChunk.Error("HTTP ${response.code}: ${response.message} $errBody"))
                    return@flow
                }

                val source = response.body?.source() ?: run {
                    emit(ChatChunk.Error("Empty response body"))
                    return@flow
                }

                // Gemini delivers function calls as complete objects in single
                // stream chunks (no fragment assembly needed).
                val collectedCalls = mutableListOf<ToolCall>()

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue

                    val data = line.removePrefix("data:").trim()
                    if (data.isBlank()) continue

                    try {
                        val obj = JsonParser.parseString(data).asJsonObject
                        val candidates = obj.getAsJsonArray("candidates") ?: continue
                        if (candidates.size() == 0) continue
                        val candidate = candidates[0].asJsonObject
                        val content = candidate.getAsJsonObject("content") ?: continue
                        val parts = content.getAsJsonArray("parts") ?: continue

                        parts.forEach { partEl ->
                            val part = partEl.asJsonObject

                            // Text token
                            val text = part.get("text")?.let {
                                if (!it.isJsonNull) it.asString else null
                            }
                            if (!text.isNullOrEmpty()) {
                                emit(ChatChunk.Token(text))
                                return@forEach
                            }

                            // Inline image - Gemini 3 / Nano Banana Pro
                            // image-gen models return generated images as
                            // inline_data parts in the chat response (NOT
                            // via a functionCall to generate_image). Older
                            // code dropped these silently because the
                            // branch didn't exist, leading to "model took
                            // 20s and returned nothing" with raw_text_len=0.
                            //
                            // We capture data + thoughtSignature, re-encode
                            // PNG -> JPEG so the rest of the app (storage,
                            // other clients' outbound) keeps its uniform
                            // image/jpeg assumption, then emit Image chunk
                            // for ModelManager to attach to the chat.
                            val inlineData = part.getAsJsonObject("inlineData")
                                ?: part.getAsJsonObject("inline_data")
                            if (inlineData != null) {
                                val rawB64 = inlineData.get("data")?.asString
                                if (!rawB64.isNullOrEmpty()) {
                                    val signature = (
                                        part.get("thoughtSignature")
                                            ?: part.get("thought_signature")
                                    )?.let {
                                        if (it.isJsonNull) null else it.asString
                                    }
                                    val jpegB64 = reencodeAsJpegBase64(rawB64)
                                    if (jpegB64 != null) {
                                        Log.d(
                                            TAG,
                                            "captured inline image " +
                                                "(b64_len=${jpegB64.length}, " +
                                                "signature=${if (signature != null) "present" else "absent"})"
                                        )
                                        emit(ChatChunk.Image(jpegB64, "image/jpeg", signature))
                                    } else {
                                        Log.w(TAG, "inline image decode failed - skipping")
                                    }
                                }
                                return@forEach
                            }

                            // Function call
                            val fnCall = part.getAsJsonObject("functionCall")
                            if (fnCall != null) {
                                val name = fnCall.get("name")?.asString ?: return@forEach
                                val argsObj = fnCall.getAsJsonObject("args") ?: JsonObject()
                                // Gemini doesn't give us an id - synthesize one
                                val id = "gemini_tc_${System.currentTimeMillis()}_${collectedCalls.size}"
                                // CRITICAL for Gemini 3: thoughtSignature is a
                                // SIBLING of functionCall inside the part, NOT
                                // a child of functionCall. The earlier version
                                // of this code looked inside fnCall and always
                                // got null, causing the API to reject the
                                // round-trip with "missing thought_signature".
                                //
                                // We accept both camelCase and snake_case keys
                                // since Google's APIs occasionally serialize
                                // either depending on the endpoint version.
                                val signature = (
                                    part.get("thoughtSignature")
                                        ?: part.get("thought_signature")
                                )?.let {
                                    if (it.isJsonNull) null else it.asString
                                }
                                val metadata = if (signature != null) {
                                    Log.d(
                                        TAG,
                                        "captured thoughtSignature for call $name (len=${signature.length})"
                                    )
                                    mapOf<String, Any>("thoughtSignature" to signature)
                                } else {
                                    emptyMap()
                                }
                                collectedCalls.add(
                                    ToolCall(
                                        id = id,
                                        name = name,
                                        arguments = argsObj,
                                        providerMetadata = metadata
                                    )
                                )
                            }
                        }

                        // Check for finish
                        val finishReason = candidate.get("finishReason")?.let {
                            if (!it.isJsonNull) it.asString else null
                        }
                        if (finishReason != null) {
                            if (collectedCalls.isNotEmpty()) {
                                emit(ChatChunk.ToolCalls(collectedCalls.toList()))
                            } else {
                                emit(ChatChunk.Done)
                            }
                            return@use
                        }
                    } catch (_: Exception) {
                        // skip malformed
                    }
                }

                // Fallback if stream ended without finishReason
                if (collectedCalls.isNotEmpty()) {
                    emit(ChatChunk.ToolCalls(collectedCalls.toList()))
                } else {
                    emit(ChatChunk.Done)
                }
            }
        } catch (e: Exception) {
            emit(ChatChunk.Error(humanMessage(e)))
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun listModels(backend: LlmBackend): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val url = backend.baseUrl() + "/v1beta/models?key=${backend.apiKey}"
                val request = Request.Builder().url(url).get().build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Result.failure(Exception("HTTP ${response.code} ${response.message}"))
                    } else {
                        val body = response.body?.string() ?: ""
                        val obj = JsonParser.parseString(body).asJsonObject
                        val models = obj.getAsJsonArray("models")?.mapNotNull {
                            val name = it.asJsonObject.get("name")?.asString ?: return@mapNotNull null
                            name.removePrefix("models/")
                        }?.filter {
                            !it.contains("embedding") && !it.contains("aqa")
                        } ?: emptyList()
                        Result.success(models.sorted())
                    }
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    /**
     * Generate an image via Gemini's generateContent endpoint with
     * responseModalities = IMAGE.
     *
     * Endpoint: POST /v1beta/models/{model}:generateContent?key=...
     * Body shape:
     *   { "contents": [{ "parts": [{ "text": "..." }] }],
     *     "generationConfig": {
     *       "responseModalities": ["IMAGE"],
     *       "imageConfig": { "aspectRatio": "16:9" }
     *     } }
     * Response:
     *   { "candidates": [{ "content": { "parts": [
     *     { "inlineData": { "mimeType": "image/png", "data": "<b64>" } } ] } }] }
     *
     * Default model: gemini-3.1-flash-image-preview (current image-gen
     * model as of May 2026). Older images-of-models like
     * gemini-2.5-flash-image and gemini-2.0-flash-exp-image-generation
     * also work via the same path - the user can override via
     * imageModelName.
     */
    override suspend fun generateImage(
        backend: LlmBackend,
        prompt: String,
        aspect: String?
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val model = backend.imageModelName.ifBlank { "gemini-3.1-flash-image-preview" }
            val url = backend.baseUrl() +
                "/v1beta/models/$model:generateContent?key=${backend.apiKey}"
            val ratio = when (aspect?.lowercase()) {
                "wide", "landscape" -> "16:9"
                "portrait", "tall" -> "9:16"
                else -> "1:1"
            }
            // Build the body. Important shape details for current
            // Gemini image models (Nano Banana family):
            //
            //  1. responseModalities must include BOTH TEXT and IMAGE.
            //     Image-only used to work but newer model revisions
            //     require TEXT in the list. We discard the text part
            //     later when parsing the response.
            //
            //  2. Aspect ratio goes in generationConfig.imageConfig.
            //     aspectRatio. The SDK has a responseFormat.image
            //     convenience but that's SDK-only - the REST API
            //     rejects it as "Invalid value".
            val body = mapOf(
                "contents" to listOf(
                    mapOf("parts" to listOf(mapOf("text" to prompt)))
                ),
                "generationConfig" to mapOf(
                    "responseModalities" to listOf("TEXT", "IMAGE"),
                    "imageConfig" to mapOf("aspectRatio" to ratio)
                )
            )
            val json = gson.toJson(body)
            val request = Request.Builder()
                .url(url)
                .post(json.toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(400) ?: ""
                    return@withContext Result.failure(
                        Exception("HTTP ${response.code} ${response.message}: $errBody")
                    )
                }
                val respBody = response.body?.string() ?: ""
                val obj = JsonParser.parseString(respBody).asJsonObject
                val candidates = obj.getAsJsonArray("candidates")
                    ?: return@withContext Result.failure(Exception("No candidates in response"))
                if (candidates.size() == 0) {
                    return@withContext Result.failure(Exception("Empty candidates array"))
                }
                val parts = candidates[0].asJsonObject
                    .getAsJsonObject("content")
                    ?.getAsJsonArray("parts")
                    ?: return@withContext Result.failure(Exception("No parts in candidate"))
                // Find the first part with inline image data. Gemini may
                // return text + image interleaved; we only care about
                // the image (the model's text commentary is shown via
                // the LLM's regular reply, not via this tool).
                for (i in 0 until parts.size()) {
                    val part = parts[i].asJsonObject
                    // Gemini returns "inlineData" in some SDKs and
                    // "inline_data" in others. Handle both.
                    val data = part.getAsJsonObject("inlineData")
                        ?: part.getAsJsonObject("inline_data")
                    if (data != null) {
                        val b64 = data.get("data")?.asString
                        if (b64 != null) {
                            return@withContext Result.success(
                                android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                            )
                        }
                    }
                }
                Result.failure(Exception("No inline image data in response"))
            }
        } catch (e: Exception) {
            Result.failure(Exception(humanMessage(e), e))
        }
    }

    /**
     * Generate a video via Veo's long-running operation API.
     *
     * Veo is ASYNC, unlike the image path - three phases:
     *
     *  1. SUBMIT
     *     POST /v1beta/models/{model}:predictLongRunning?key=...
     *     Body: { "instances": [{ "prompt": "..." }],
     *             "parameters": { "aspectRatio": "16:9",
     *                             "durationSeconds": 8 } }
     *     Response: { "name": "models/veo-.../operations/abc123" }
     *
     *  2. POLL
     *     GET /v1beta/{operationName}?key=...
     *     every POLL_INTERVAL_MS until "done": true or timeout.
     *     Failure shape carries an "error" object; success carries
     *     response.generateVideoResponse.generatedSamples[0].video.
     *
     *  3. DOWNLOAD
     *     The video arrives either as a files-API URI to fetch (Gemini
     *     API - the usual case) or as inline base64 under
     *     bytesBase64Encoded (Vertex-style responses). We handle both
     *     defensively since Google has shipped both shapes across
     *     endpoint revisions. The URI download needs the API key
     *     appended as a query param.
     *
     * Total wall-clock is typically 40s-2min for an 8s clip; the
     * timeout is generous because queue times spike under load. Failed
     * generations aren't billed by Google, so retrying on error is
     * safe cost-wise.
     *
     * Default model: veo-3.1-generate-preview (current as of July
     * 2026), overridable per-backend via videoModelName - same pattern
     * as imageModelName for the Nano Banana default above.
     */
    override suspend fun generateVideo(
        backend: LlmBackend,
        prompt: String,
        aspect: String?,
        durationSeconds: Int
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val model = backend.videoModelName.ifBlank { "veo-3.1-generate-preview" }
            val ratio = when (aspect?.lowercase()) {
                "portrait", "tall", "vertical" -> "9:16"
                else -> "16:9"
            }
            // Veo 3.1 accepts 4, 6 or 8 second clips. Clamp whatever the
            // LLM asked for to the nearest supported value; 0/unset means
            // 8 (the most cinematic default, and what users expect from
            // "make me a video").
            val duration = when {
                durationSeconds <= 0 -> 8
                durationSeconds <= 5 -> 4
                durationSeconds <= 7 -> 6
                else -> 8
            }

            // --- Phase 1: submit ---
            val submitUrl = backend.baseUrl() +
                "/v1beta/models/$model:predictLongRunning?key=${backend.apiKey}"
            val submitBody = mapOf(
                "instances" to listOf(mapOf("prompt" to prompt)),
                "parameters" to mapOf(
                    "aspectRatio" to ratio,
                    "durationSeconds" to duration
                )
            )
            val submitRequest = Request.Builder()
                .url(submitUrl)
                .post(gson.toJson(submitBody).toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .build()
            val operationName = client.newCall(submitRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(400) ?: ""
                    return@withContext Result.failure(
                        Exception("Veo submit failed: HTTP ${response.code} ${response.message}: $errBody")
                    )
                }
                val obj = JsonParser.parseString(response.body?.string() ?: "").asJsonObject
                obj.get("name")?.asString
                    ?: return@withContext Result.failure(
                        Exception("Veo submit returned no operation name")
                    )
            }
            Log.d(TAG, "Veo operation started: $operationName")

            // --- Phase 2: poll ---
            val pollUrl = backend.baseUrl() + "/v1beta/$operationName?key=${backend.apiKey}"
            val deadline = System.currentTimeMillis() + VIDEO_TIMEOUT_MS
            var resultObj: JsonObject? = null
            while (System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(VIDEO_POLL_INTERVAL_MS)
                val pollRequest = Request.Builder().url(pollUrl).get().build()
                val done = client.newCall(pollRequest).execute().use { response ->
                    if (!response.isSuccessful) {
                        // Transient poll errors (502s under load) shouldn't
                        // kill a generation that's still cooking - log and
                        // keep polling until the deadline.
                        Log.w(TAG, "Veo poll HTTP ${response.code} - retrying")
                        return@use false
                    }
                    val obj = JsonParser.parseString(response.body?.string() ?: "").asJsonObject
                    val opError = obj.getAsJsonObject("error")
                    if (opError != null) {
                        val msg = opError.get("message")?.asString ?: "unknown Veo error"
                        throw Exception("Veo generation failed: $msg")
                    }
                    if (obj.get("done")?.asBoolean == true) {
                        resultObj = obj
                        true
                    } else false
                }
                if (done) break
            }
            val finished = resultObj
                ?: return@withContext Result.failure(
                    Exception(
                        "Veo generation timed out after ${VIDEO_TIMEOUT_MS / 1000}s. " +
                            "The service may be under heavy load - trying again usually works."
                    )
                )

            // --- Phase 3: extract / download ---
            // Walk the success shape defensively. Expected:
            //   response.generateVideoResponse.generatedSamples[0].video
            // with the video object carrying either "uri" (fetch it) or
            // "bytesBase64Encoded" / "encodedVideo" (decode inline).
            val videoObj = finished
                .getAsJsonObject("response")
                ?.getAsJsonObject("generateVideoResponse")
                ?.getAsJsonArray("generatedSamples")
                ?.takeIf { it.size() > 0 }
                ?.get(0)?.asJsonObject
                ?.getAsJsonObject("video")
                ?: return@withContext Result.failure(
                    Exception(
                        "Veo finished but returned no video sample. " +
                            "This usually means the prompt tripped a content filter - " +
                            "rephrase and try again."
                    )
                )

            val inlineB64 = videoObj.get("bytesBase64Encoded")?.takeIf { !it.isJsonNull }?.asString
                ?: videoObj.get("encodedVideo")?.takeIf { !it.isJsonNull }?.asString
            if (inlineB64 != null) {
                return@withContext Result.success(
                    Base64.decode(inlineB64, Base64.DEFAULT)
                )
            }

            val uri = videoObj.get("uri")?.takeIf { !it.isJsonNull }?.asString
                ?: videoObj.get("videoUri")?.takeIf { !it.isJsonNull }?.asString
                ?: return@withContext Result.failure(
                    Exception("Veo video sample had neither inline bytes nor a download URI")
                )
            // The files-API URI needs the key appended; keep any query
            // params the URI already carries (":download?alt=media").
            val downloadUrl = if (uri.contains("?")) "$uri&key=${backend.apiKey}"
            else "$uri?key=${backend.apiKey}"
            val downloadRequest = Request.Builder().url(downloadUrl).get().build()
            client.newCall(downloadRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        Exception("Veo video download failed: HTTP ${response.code}")
                    )
                }
                val bytes = response.body?.bytes()
                    ?: return@withContext Result.failure(
                        Exception("Veo video download returned an empty body")
                    )
                Log.d(TAG, "Veo video downloaded: ${bytes.size / 1024}KB")
                Result.success(bytes)
            }
        } catch (e: Exception) {
            Result.failure(Exception(humanMessage(e), e))
        }
    }

    private fun toGeminiToolSchema(tool: Tool): Map<String, Any> {
        // Gemini expects the same shape as OpenAI but at the declaration root
        return mapOf(
            "name" to tool.name,
            "description" to tool.description,
            "parameters" to gson.fromJson(tool.parameters.toString(), Map::class.java)
        )
    }

    /**
     * Decode a base64 image (any format Bitmap can handle - PNG, JPEG, WebP)
     * and re-encode as JPEG base64. Used by chatStream to normalize inline
     * images from Gemini 3 / Nano Banana Pro (which emit PNG) so they match
     * the uniform image/jpeg assumption used throughout the rest of the app
     * (storage layer, AnthropicClient and OpenAiCompatibleClient outbound).
     * Returns null if the bytes can't be decoded as an image.
     */
    private fun reencodeAsJpegBase64(rawB64: String): String? {
        return try {
            val rawBytes = Base64.decode(rawB64, Base64.DEFAULT)
            val bmp: Bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                ?: return null
            try {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                bmp.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "reencodeAsJpegBase64 failed: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }
}
