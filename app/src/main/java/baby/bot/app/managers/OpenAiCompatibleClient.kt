package baby.bot.app.managers

import baby.bot.app.model.BackendType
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * OpenAI-compatible chat completions client. Works with:
 *  - OpenAI (api.openai.com)
 *  - OpenRouter (openrouter.ai/api/v1)
 *  - LM Studio / llama.cpp server (/v1 prefix)
 *  - Custom OpenAI-compatible endpoints
 */
object OpenAiCompatibleClient : LlmClient {

    private val client = HttpClientHolder.client
    private val gson = Gson()
    // Sora long-running video polling - same cadence/ceiling rationale
    // as GeminiClient's Veo constants: 5s polls are cheap, 6min covers
    // queue spikes without pinning the tool executor forever.
    private const val VIDEO_POLL_INTERVAL_MS = 5_000L
    private const val VIDEO_TIMEOUT_MS = 6 * 60 * 1000L

    private fun apiPrefix(backend: LlmBackend): String = when (backend.type) {
        BackendType.OPENROUTER -> "/api/v1"
        else -> "/v1"
    }

    override fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Flow<ChatChunk> = flow {
        // OpenAI reasoning models (gpt-5+, o-series) go to /v1/responses:
        // chat/completions refuses tools alongside reasoning for them, and
        // gpt-6.x rejects the old reasoning_effort="none" escape hatch too.
        // See OpenAiResponsesClient. Everything else - other providers and
        // non-reasoning OpenAI models - continues below exactly as before.
        if (backend.type == BackendType.OPENAI && isOpenAiReasoningFamily(backend.modelName)) {
            val outcome = OpenAiResponsesClient.stream(
                backend, messages, systemPrompt, tools, toolResults
            ) { emit(it) }
            when (outcome) {
                is OpenAiResponsesClient.Outcome.Handled -> return@flow
                is OpenAiResponsesClient.Outcome.Unavailable -> {
                    // Model not served on /v1/responses (404, nothing
                    // emitted yet). Fall through to chat/completions,
                    // which still sends reasoning_effort="none" with
                    // tools - the path gpt-5.x used successfully before.
                    android.util.Log.w(
                        "OpenAiCompatibleClient",
                        "/v1/responses unavailable for ${backend.modelName} " +
                            "(${outcome.detail}) - falling back to chat/completions"
                    )
                }
            }
        }

        val url = backend.baseUrl() + apiPrefix(backend) + "/chat/completions"

        val msgArray = mutableListOf<Map<String, Any>>()

        // Hidden SYSTEM-role messages (plan_state, research_result, planner
        // breadcrumbs) carry the "you already have a plan, step N done, continue
        // from step N+1" state. Emitting them INLINE as mid-conversation
        // {role:"system"} messages does not work on the OpenAI-compatible path:
        // ollama / OpenAI chat treat mid-conversation system messages as
        // low-priority, so the model loses the plan-state on resume and
        // restarts the whole task (research -> make_plan -> create folder loop).
        // The Anthropic client already solved this by folding SYSTEM-role
        // history into the system slot; we do the same here - collect them and
        // prepend them into the single top system message, the one slot the
        // model reliably attends to.
        // Split SYSTEM-role history into two buckets:
        //  - plan_state: the single fresh "N/M steps done, NEXT: do step X with
        //    <tool>" line, rebuilt every round. This is a STEERING instruction
        //    and MUST be the last thing the model sees (see planStateLast below).
        //  - everything else (research_result, work_state, etc.): durable
        //    context that's fine folded at the top, where the resume fix put it.
        //
        // Why the split: local models (ollama) have strong recency bias. When a
        // round re-reads a large file (e.g. a 1878-byte Instructions.md tool
        // result), that result is emitted AFTER the top system block and
        // out-weighs a plan_state line buried at position 1. The model then
        // treats the re-read prompt as the freshest instruction, re-derives the
        // task, and loops (read_file -> make_plan-blocked -> read_file ...)
        // without ever advancing the plan - it "sees the plan but doesn't see
        // it at the same time". Putting plan_state LAST fixes the weighting.
        val sysMessages = messages.filter { it.role == MessageRole.SYSTEM }
        val planStateLast = sysMessages
            .lastOrNull { it.content.startsWith("<<plan_state>>") }
            ?.content
        val systemContext = sysMessages
            .filterNot { it.content.startsWith("<<plan_state>>") }
            .joinToString("\n\n") { it.content }

        val combinedSystem = listOf(
            systemPrompt?.takeIf { it.isNotBlank() },
            systemContext.takeIf { it.isNotBlank() }
        ).filterNotNull().joinToString("\n\n")

        if (combinedSystem.isNotBlank()) {
            msgArray.add(mapOf("role" to "system", "content" to combinedSystem))
        }
        messages.filter { it.role != MessageRole.SYSTEM }.forEach { m ->
            val isAssistant = m.role == MessageRole.ASSISTANT
            // OpenAI's chat completions spec disallows image_url content
            // parts on assistant messages — only user messages may carry
            // images. Endpoints that enforce this strictly (Ollama Cloud,
            // OpenAI proper, OpenRouter, Azure) return:
            //   HTTP 400 "Invalid content part type 'image_url',
            //   expected text or refusal"
            // when an assistant message with images is replayed back to
            // them. Local Ollama (/api/chat) doesn't hit this because
            // its native schema is more permissive and routes through
            // OllamaClient.kt instead.
            //
            // Fix: when serializing an ASSISTANT turn for this client,
            // drop the images. The model already knows what it produced
            // from its prior tool-call args (e.g. show_map(lat, lng)),
            // so replaying its own image doesn't add information. The
            // user still sees the image - it's stored on the local
            // ChatMessage and rendered by the chat UI regardless of
            // what we send back to the API.
            //
            // Edge case: if the assistant message had ONLY an image and
            // no text content (e.g. a bare map-generation reply), we
            // emit a brief placeholder so we don't send an empty
            // assistant message - some providers reject those too.
            if (m.images.isEmpty() || isAssistant) {
                val safeContent = if (isAssistant && m.content.isBlank() && m.images.isNotEmpty()) {
                    "[assistant generated an image]"
                } else m.content
                msgArray.add(mapOf("role" to roleName(m.role), "content" to safeContent))
            } else {
                val parts = mutableListOf<Map<String, Any>>()
                if (m.content.isNotBlank()) {
                    parts.add(mapOf("type" to "text", "text" to m.content))
                }
                m.images.forEach { b64 ->
                    // Declare the REAL format sniffed from magic bytes,
                    // not an assumed image/jpeg. Strict providers reject
                    // mislabeled data URLs the same way Anthropic does;
                    // see ImageUtils.sniffImageMimeFromBase64.
                    val mime = baby.bot.app.utils.ImageUtils
                        .sniffImageMimeFromBase64(b64)
                    parts.add(
                        mapOf(
                            "type" to "image_url",
                            "image_url" to mapOf("url" to "data:$mime;base64,$b64")
                        )
                    )
                }
                msgArray.add(mapOf("role" to roleName(m.role), "content" to parts))
            }
        }

        // If we have tool results from last round, we MUST first add the assistant
        // message containing the tool_calls (OpenAI rejects tool-role messages without
        // a preceding assistant tool_calls message). We synthesize this from the
        // originatingCall fields carried on each ToolResult.
        //
        // ORPHAN GUARD (2026-07-17): emission is strictly all-or-nothing PER
        // RESULT. The old code built callsArray with mapNotNull over
        // originatingCall but then emitted EVERY tool result regardless - so
        // when originatingCall was lost (a round dying mid-loop on a provider
        // error, e.g. the intermittent 401s, leaves pending results that
        // survive into the retry without their parent call), the assistant
        // tool_calls message was skipped while the tool messages still
        // shipped. OpenAI then rejects the whole request:
        //   HTTP 400 "Invalid parameter: messages with role 'tool' must be a
        //   response to a preceeding message with 'tool_calls'"
        //   param: messages.[N].role
        // ...and keeps rejecting on every retry until the stale results
        // happen to get pruned - the "hammer retry until it works" symptom.
        // A result without its originating call is unpairable by the
        // provider's own contract, so it must never ship as a tool message.
        // (Nov 2026: such results now go in as plain user text - see below -
        // rather than being dropped, so the instruction still arrives.)
        //
        // Replay the WHOLE turn's tool history, round by round (see
        // ModelManager.replayHistory): for each round, the assistant message
        // carrying that round's tool_calls, then one tool message per result.
        // Used to be the last round only, which is why models re-did work
        // they couldn't see anymore.
        //
        // Call-less correctives (originatingCall == null, e.g. the pending-
        // steps nudge) can't be tool messages - OpenAI 400s a tool message
        // without a matching tool_calls entry:
        //   "messages with role 'tool' must be a response to a preceeding
        //    message with 'tool_calls'"
        // They used to be DROPPED here, so OpenAI models never saw the
        // nudge at all. Now they go in as plain user text instead (the same
        // thing AnthropicClient already did), keeping the instruction
        // without breaking pairing.
        for (group in toolResults.groupedByRound()) {
            val paired = group.filter { it.originatingCall != null }
            val orphans = group.filter { it.originatingCall == null }
            if (paired.isNotEmpty()) {
                msgArray.add(
                    mapOf(
                        "role" to "assistant",
                        "content" to "",
                        "tool_calls" to paired.map { r ->
                            val call = r.originatingCall!!
                            mapOf(
                                "id" to call.id,
                                "type" to "function",
                                "function" to mapOf(
                                    "name" to call.name,
                                    "arguments" to call.arguments.toString()
                                )
                            )
                        }
                    )
                )
                paired.forEach { r ->
                    msgArray.add(
                        mapOf(
                            "role" to "tool",
                            "tool_call_id" to r.id,
                            "content" to r.output
                        )
                    )
                }
            }
            // Tool messages may only carry text here, so pictures for the
            // model go in a user message right after them.
            val pictures = group.flatMap { it.pictures }
            if (pictures.isNotEmpty()) {
                msgArray.add(
                    mapOf(
                        "role" to "user",
                        "content" to listOf(mapOf("type" to "text", "text" to group.pictureText())) + pictures.map { b64 ->
                            mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:${baby.bot.app.utils.ImageUtils.sniffImageMimeFromBase64(b64)};base64,$b64"))
                        }
                    )
                )
            }
            if (orphans.isNotEmpty()) {
                msgArray.add(
                    mapOf("role" to "user", "content" to orphans.joinToString("\n\n") { it.output })
                )
            }
        }

        // Re-emit the plan_state line LAST - after the system block, the chat
        // history, AND any tool results from last round. This is the recency
        // fix: it makes the "NEXT: do step X with <tool>" instruction the final
        // thing the model reads before generating, so a large preceding tool
        // result (re-read file) can't out-weigh it. Wrapped as a user-role
        // message because on the OpenAI-compatible path a trailing user turn is
        // the single highest-attention slot for local models (a trailing system
        // message can still be de-weighted by ollama). The content is explicitly
        // framed as orchestrator steering so the model treats it as a directive,
        // not as user dialogue to echo.
        if (planStateLast != null) {
            msgArray.add(
                mapOf(
                    "role" to "user",
                    "content" to "[orchestrator] Current task state - act on this now:\n" +
                        planStateLast
                )
            )
        }

        val body = mutableMapOf<String, Any>(
            "model" to backend.modelName,
            "messages" to msgArray,
            "stream" to true
        )

        if (tools.isNotEmpty()) {
            body["tools"] = tools.map { toOpenAiToolSchema(it) }
            body["tool_choice"] = "auto"
            // OpenAI's newer reasoning models (gpt-5.x family, o-series)
            // REJECT function tools on /v1/chat/completions while
            // reasoning is active:
            //
            //   HTTP 400 "Function tools with reasoning_effort are not
            //   supported for gpt-5.6-sol in /v1/chat/completions. To
            //   use function tools, use /v1/responses or set
            //   reasoning_effort to 'none'."
            //
            // (real capture, 2026-07-17 - broke every message the moment
            // a gpt-5.x model was selected, since BabyBot attaches tools
            // on nearly every call). We take the error message's own
            // escape hatch: explicitly set reasoning_effort to "none"
            // when tools ride along.
            //
            // Trade-off, stated honestly: this disables the model's
            // extended reasoning on tool-bearing calls. The full fix is
            // migrating the OPENAI path to the /v1/responses API (which
            // supports both together) - that's a separate, larger job:
            // different request/response schema, different streaming
            // events, different tool-result echo shape.
            //
            // Gating matters in both directions:
            //  - OPENAI type only: other providers routed through this
            //    client (NIM, OpenRouter, LM Studio, llama.cpp) may 400
            //    on the unknown parameter.
            //  - Reasoning-family models only: sending reasoning_effort
            //    to non-reasoning models (gpt-4o etc.) is itself a 400
            //    on OpenAI's strict param validation.
            if (backend.type == BackendType.OPENAI) {
                if (isOpenAiReasoningFamily(backend.modelName)) {
                    body["reasoning_effort"] = "none"
                }
            }
        }

        if (backend.type == BackendType.OLLAMA_CLOUD) ModelThinking.toSend(backend)?.let {
            body["reasoning_effort"] = if (it == ModelThinking.OFF) "none" else it
        }

        val json = gson.toJson(body)
        val builder = Request.Builder()
            .url(url)
            .post(json.toRequestBody("application/json".toMediaType()))

        if (backend.apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer ${backend.apiKey}")
        }
        if (backend.type == BackendType.OPENROUTER) {
            builder.addHeader("HTTP-Referer", "https://baby.bot.app")
            builder.addHeader("X-Title", "BabyBot")
        }

        val request = builder.build()

        try {
            // ============================================================
            // INTERMITTENT-401 ABSORBER (2026-07-18):
            //
            // OpenAI has a known, provider-side auth bug: keys with "All"
            // permissions randomly get
            //   HTTP 401 "You have insufficient permissions for this
            //   operation."
            // on requests that succeed on immediate retry with the SAME
            // key and SAME request. Openly tracked on their dev forum
            // ("Intermittent 401 scope errors on key with All permissions
            // - spikes randomly, no config changes"), with a fresh wave
            // of reports specifically against the gpt-5.6 model family.
            // Verified against this exact app: key shows All permissions,
            // works most calls, randomly 401s, retry fixes it.
            //
            // Mitigation: retry the request ONCE after a short pause,
            // but ONLY when the failure is this specific 401 shape and
            // ONLY at the pre-stream stage - nothing has been emitted
            // yet, so a retry can't duplicate output or double-run
            // tools. Real auth failures (bad key) still surface: they
            // fail identically on the retry and the error is emitted
            // as before, just ~2s later.
            // ============================================================
            var response = client.newCall(request).execute()
            if (response.code == 401) {
                val firstBody = response.body?.string()?.take(300) ?: ""
                response.close()
                if (firstBody.contains("insufficient permissions", ignoreCase = true)) {
                    android.util.Log.w(
                        "OpenAiCompatibleClient",
                        "Intermittent 401 (insufficient permissions) - retrying once"
                    )
                    kotlinx.coroutines.delay(2_000)
                    response = client.newCall(request.newBuilder().build()).execute()
                } else {
                    emit(ChatChunk.Error("HTTP 401: $firstBody"))
                    return@flow
                }
            }
            response.use {
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(300) ?: ""
                    emit(ChatChunk.Error("HTTP ${response.code}: ${response.message} $errBody"))
                    return@flow
                }

                val source = response.body?.source() ?: run {
                    emit(ChatChunk.Error("Empty response body"))
                    return@flow
                }

                // Buffers for streaming tool calls. OpenAI delivers tool_calls
                // chunked: name comes once, arguments stream as fragments.
                val toolCallBuffers = mutableMapOf<Int, ToolCallBuffer>()
                var sawToolCalls = false

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue

                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") {
                        if (sawToolCalls) {
                            // Assemble final ToolCall list and emit
                            val calls = toolCallBuffers.entries.sortedBy { it.key }.mapNotNull { (_, buf) ->
                                buf.toToolCall()
                            }
                            if (calls.isNotEmpty()) {
                                emit(ChatChunk.ToolCalls(calls))
                            } else {
                                emit(ChatChunk.Done)
                            }
                        } else {
                            emit(ChatChunk.Done)
                        }
                        break
                    }
                    if (data.isBlank()) continue

                    try {
                        val obj = JsonParser.parseString(data).asJsonObject
                        val choices = obj.getAsJsonArray("choices") ?: continue
                        if (choices.size() == 0) continue
                        val choice = choices[0].asJsonObject
                        val delta = choice.getAsJsonObject("delta") ?: continue

                        // Plain content tokens - guard JsonNull (OpenAI sends null content
                        // when the same delta carries tool_calls). Calling .asString on
                        // JsonNull throws and silently kills the tool_calls parse below.
                        val contentEl = delta.get("content")
                        val content = if (contentEl != null && !contentEl.isJsonNull) contentEl.asString else null
                        if (!content.isNullOrEmpty()) emit(ChatChunk.Token(content))

                        // Tool call deltas
                        val toolCallsDelta = delta.getAsJsonArray("tool_calls")
                        if (toolCallsDelta != null) {
                            sawToolCalls = true
                            for (el in toolCallsDelta) {
                                val tcObj = el.asJsonObject
                                val index = tcObj.get("index")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                val buf = toolCallBuffers.getOrPut(index) { ToolCallBuffer() }
                                tcObj.get("id")?.takeIf { !it.isJsonNull }?.asString?.let { buf.id = it }
                                val fn = tcObj.getAsJsonObject("function")
                                if (fn != null) {
                                    fn.get("name")?.takeIf { !it.isJsonNull }?.asString?.let { buf.name = it }
                                    // 'arguments' is USUALLY a JSON string that
                                    // streams in fragments (standard OpenAI). But
                                    // some models (e.g. gemini-*-cloud via Ollama's
                                    // OpenAI-compat layer) send it as an already-
                                    // parsed JSON object in one shot. Calling
                                    // .asString on an object throws, gets swallowed
                                    // by the outer catch, and leaves args empty - so
                                    // the tool call arrived as {}. Handle both:
                                    // append strings as-is, serialize objects/arrays.
                                    val argsEl = fn.get("arguments")
                                    if (argsEl != null && !argsEl.isJsonNull) {
                                        val frag = if (argsEl.isJsonPrimitive && argsEl.asJsonPrimitive.isString)
                                            argsEl.asString else argsEl.toString()
                                        buf.argsJson.append(frag)
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // skip malformed line
                    }
                }
            }
        } catch (e: Exception) {
            emit(ChatChunk.Error(humanMessage(e)))
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun listModels(backend: LlmBackend): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val url = backend.baseUrl() + apiPrefix(backend) + "/models"
                val builder = Request.Builder().url(url).get()
                if (backend.apiKey.isNotBlank()) {
                    builder.addHeader("Authorization", "Bearer ${backend.apiKey}")
                }
                val request = builder.build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Result.failure(Exception("HTTP ${response.code} ${response.message}"))
                    } else {
                        val body = response.body?.string() ?: ""
                        val obj = JsonParser.parseString(body).asJsonObject
                        val models = obj.getAsJsonArray("data")?.mapNotNull {
                            it.asJsonObject.get("id")?.asString
                        } ?: emptyList()
                        Result.success(models.sorted())
                    }
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    /**
     * Generate an image via the standard OpenAI images endpoint, which
     * is also implemented by OpenRouter, LM Studio, and most other
     * OpenAI-compatible servers when an image model is loaded.
     *
     * Endpoint: POST /v1/images/generations
     * Body shape:
     *   { "model": "...", "prompt": "...", "size": "1024x1024", "n": 1,
     *     "response_format": "b64_json" }
     * Response:
     *   { "data": [ { "b64_json": "..." } ] }
     *
     * If the user hasn't configured an imageModelName for this backend,
     * defaults to "dall-e-3" - the safest known-good choice for OpenAI.
     * For LM Studio / Custom backends with no default image model
     * loaded, the user must set imageModelName explicitly or the API
     * will reject the call.
     */
    override suspend fun generateImage(
        backend: LlmBackend,
        prompt: String,
        aspect: String?
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        try {
            val url = backend.baseUrl() + apiPrefix(backend) + "/images/generations"
            val model = backend.imageModelName.ifBlank { "gpt-image-1" }
            // Size sets and parameter shape differ by model family. OpenAI's
            // GPT image models (gpt-image-1, -2, -mini, -1.5, etc.) use a
            // different size set than the older DALL-E series AND reject the
            // response_format parameter entirely (they always return b64
            // inline; setting response_format yields HTTP 400 "Unknown
            // parameter: response_format"). Branch on the model prefix:
            //  - dall-e-3: legacy sizes 1024x1024/1792x1024/1024x1792,
            //    response_format=b64_json allowed.
            //  - dall-e-2: even older, 1024x1024 only for non-square aspect
            //    we fall back to 1024x1024.
            //  - everything else (gpt-image-*, future models): use the GPT-
            //    image sizes 1024x1024/1536x1024/1024x1536 and DON'T send
            //    response_format.
            val isDalle3 = model.startsWith("dall-e-3")
            val isDalle2 = model.startsWith("dall-e-2")
            val size = when {
                isDalle3 -> when (aspect?.lowercase()) {
                    "wide", "landscape" -> "1792x1024"
                    "portrait", "tall" -> "1024x1792"
                    else -> "1024x1024"
                }
                isDalle2 -> "1024x1024"  // dall-e-2 only supports squares
                else -> when (aspect?.lowercase()) {
                    "wide", "landscape" -> "1536x1024"
                    "portrait", "tall" -> "1024x1536"
                    else -> "1024x1024"
                }
            }
            // Build the body model-aware. We use a mutable map so the b64
            // key only gets added for DALL-E. JSON serialisation is the same.
            val body = mutableMapOf<String, Any>(
                "model" to model,
                "prompt" to prompt,
                "size" to size,
                "n" to 1
            )
            if (isDalle3 || isDalle2) {
                // DALL-E defaults to URLs, which we don't want (we want the
                // bytes directly so we can store/display). Explicitly ask
                // for b64. GPT image models would reject this header.
                body["response_format"] = "b64_json"
            }
            val json = gson.toJson(body)
            val builder = Request.Builder()
                .url(url)
                .post(json.toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
            if (backend.apiKey.isNotBlank()) {
                builder.addHeader("Authorization", "Bearer ${backend.apiKey}")
            }
            // Wrap the call in a single retry on 5xx. OpenAI's docs
            // recommend retry-with-backoff on server errors; a single
            // retry catches genuine transient blips (their image
            // pipeline does have intermittent 500s) without masking a
            // persistent failure - if both calls return 500 we know
            // something real is wrong (account verification, billing,
            // model name, etc.).
            var lastResponse: okhttp3.Response? = null
            var lastBody: String? = null
            for (attempt in 1..2) {
                val resp = client.newCall(builder.build()).execute()
                if (resp.isSuccessful) {
                    lastResponse = resp
                    break
                }
                lastBody = resp.body?.string()
                lastResponse = resp
                if (resp.code != 500 && resp.code != 502 && resp.code != 503 && resp.code != 504) {
                    // Non-retriable status - break immediately.
                    break
                }
                resp.close()
                if (attempt == 1) {
                    // Brief backoff before the single retry.
                    kotlinx.coroutines.delay(1500)
                }
            }
            val response = lastResponse
                ?: return@withContext Result.failure(Exception("No response from image API"))

            response.use { r ->
                if (!r.isSuccessful) {
                    val errBody = lastBody ?: r.body?.string() ?: ""
                    val requestId = r.header("x-request-id")
                        ?: r.header("X-Request-Id")
                        ?: r.header("openai-request-id")
                    val short = errBody.take(400)

                    // Build a diagnostic message that tells the user
                    // exactly what to check. We name the model + URL we
                    // sent (helps spot a typo in the Settings field or
                    // a bad baseUrl), the request ID (lets the user
                    // open a support ticket that OpenAI will actually
                    // engage with), and for the most common failures
                    // we include a hint about what's likely wrong.
                    val hint = when (r.code) {
                        500, 502, 503, 504 -> "\n\nThis is an OpenAI server-side " +
                            "error. Things to check:\n" +
                            "• OpenAI dashboard → billing: enough credit?\n" +
                            "• Organization verification status (required for " +
                            "gpt-image-1 family) at platform.openai.com → " +
                            "settings → organization → general\n" +
                            "• Try the same prompt directly in the OpenAI " +
                            "playground (platform.openai.com/playground). " +
                            "If it ALSO fails there, it's an account issue, " +
                            "not a BabyBot one.\n" +
                            "• Try a different image model in Settings → " +
                            "active backend → Image model (dall-e-3 is " +
                            "older but more permissive)."
                        401 -> "\n\nAPI key was rejected. Check it in Settings."
                        403 -> "\n\nForbidden. Most common cause: the model " +
                            "(gpt-image-1 family) requires organization " +
                            "verification at platform.openai.com → settings " +
                            "→ organization → general."
                        404 -> "\n\nEndpoint or model not found. The model " +
                            "name '${model}' may be wrong - check Settings → " +
                            "active backend → Image model."
                        429 -> "\n\nRate-limited or quota exhausted. Check " +
                            "OpenAI dashboard → usage."
                        else -> ""
                    }

                    val rid = if (requestId != null) " (request id: $requestId)" else ""

                    return@withContext Result.failure(
                        Exception(
                            "HTTP ${r.code} ${r.message}$rid\n" +
                            "Model: $model\n" +
                            "URL: $url\n" +
                            "Body: $short" + hint
                        )
                    )
                }
                val respBody = r.body?.string() ?: ""
                val obj = JsonParser.parseString(respBody).asJsonObject
                val arr = obj.getAsJsonArray("data")
                    ?: return@withContext Result.failure(Exception("No data in response"))
                if (arr.size() == 0) {
                    return@withContext Result.failure(Exception("Empty data array"))
                }
                val first = arr[0].asJsonObject
                // Prefer b64_json (what we asked for); fall back to url
                // if the server returned that instead.
                val b64 = first.get("b64_json")?.asString
                if (b64 != null) {
                    return@withContext Result.success(
                        android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    )
                }
                val imgUrl = first.get("url")?.asString
                if (imgUrl != null) {
                    // Server returned a URL instead - fetch it.
                    val imgResp = client.newCall(
                        Request.Builder().url(imgUrl).get().build()
                    ).execute()
                    imgResp.use {
                        if (!it.isSuccessful) {
                            return@withContext Result.failure(
                                Exception("Failed to fetch image URL: HTTP ${it.code}")
                            )
                        }
                        val bytes = it.body?.bytes()
                            ?: return@withContext Result.failure(Exception("Empty image body"))
                        return@withContext Result.success(bytes)
                    }
                }
                Result.failure(Exception("Response had neither b64_json nor url"))
            }
        } catch (e: Exception) {
            Result.failure(Exception(humanMessage(e), e))
        }
    }

    /**
     * Generate a video via OpenAI's Sora videos API. OPENAI type only -
     * the other providers routed through this client (NIM, OpenRouter,
     * LM Studio, llama.cpp, Ollama Cloud) don't implement /v1/videos,
     * so they return the default "unsupported" failure and the media
     * engine in GenerateVideoTool falls back to another saved backend.
     *
     * Same async three-phase shape as Veo, different endpoints:
     *
     *  1. SUBMIT   POST /v1/videos
     *              { "model": "sora-2", "prompt": "...",
     *                "size": "1280x720", "seconds": "8" }
     *              -> { "id": "video_...", "status": "queued" }
     *  2. POLL     GET /v1/videos/{id}
     *              until status == "completed" (or "failed")
     *  3. DOWNLOAD GET /v1/videos/{id}/content -> raw MP4 bytes
     *
     * Default model: sora-2, overridable via backend.videoModelName
     * (sora-2-pro for the higher tier).
     */
    override suspend fun generateVideo(
        backend: LlmBackend,
        prompt: String,
        aspect: String?,
        durationSeconds: Int
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        if (backend.type != BackendType.OPENAI) {
            return@withContext Result.failure(
                UnsupportedOperationException(
                    "${backend.type.displayName} does not support video generation."
                )
            )
        }
        try {
            val model = backend.videoModelName.ifBlank { "sora-2" }
            // Sora sizes: landscape 1280x720, portrait 720x1280 (sora-2);
            // the pro tier also does 1792x1024 but 720p keeps costs sane
            // as the default. Seconds: 4, 8 or 12 accepted - clamp.
            val size = when (aspect?.lowercase()) {
                "portrait", "tall", "vertical" -> "720x1280"
                else -> "1280x720"
            }
            val seconds = when {
                durationSeconds <= 0 -> 8
                durationSeconds <= 6 -> 4
                durationSeconds <= 10 -> 8
                else -> 12
            }

            // --- Phase 1: submit ---
            val submitUrl = backend.baseUrl() + apiPrefix(backend) + "/videos"
            val submitBody = mapOf(
                "model" to model,
                "prompt" to prompt,
                "size" to size,
                // API takes seconds as a string enum, not a number.
                "seconds" to seconds.toString()
            )
            val submitRequest = Request.Builder()
                .url(submitUrl)
                .post(gson.toJson(submitBody).toRequestBody("application/json".toMediaType()))
                .addHeader("Content-Type", "application/json")
                .addHeader("Authorization", "Bearer ${backend.apiKey}")
                .build()
            val videoId = client.newCall(submitRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(400) ?: ""
                    return@withContext Result.failure(
                        Exception("Sora submit failed: HTTP ${response.code} ${response.message}: $errBody")
                    )
                }
                val obj = JsonParser.parseString(response.body?.string() ?: "").asJsonObject
                obj.get("id")?.asString
                    ?: return@withContext Result.failure(
                        Exception("Sora submit returned no video id")
                    )
            }

            // --- Phase 2: poll ---
            val pollUrl = "$submitUrl/$videoId"
            val deadline = System.currentTimeMillis() + VIDEO_TIMEOUT_MS
            var completed = false
            while (System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(VIDEO_POLL_INTERVAL_MS)
                val pollRequest = Request.Builder()
                    .url(pollUrl)
                    .get()
                    .addHeader("Authorization", "Bearer ${backend.apiKey}")
                    .build()
                val status = client.newCall(pollRequest).execute().use { response ->
                    if (!response.isSuccessful) {
                        // Transient poll errors shouldn't kill a render
                        // that's still cooking - keep polling to deadline.
                        return@use "polling"
                    }
                    val obj = JsonParser.parseString(response.body?.string() ?: "").asJsonObject
                    val s = obj.get("status")?.asString ?: "polling"
                    if (s == "failed") {
                        val err = obj.getAsJsonObject("error")
                            ?.get("message")?.asString ?: "unknown Sora error"
                        throw Exception("Sora generation failed: $err")
                    }
                    s
                }
                if (status == "completed") {
                    completed = true
                    break
                }
            }
            if (!completed) {
                return@withContext Result.failure(
                    Exception(
                        "Sora generation timed out after ${VIDEO_TIMEOUT_MS / 1000}s. " +
                            "The service may be under heavy load - trying again usually works."
                    )
                )
            }

            // --- Phase 3: download ---
            val downloadRequest = Request.Builder()
                .url("$pollUrl/content")
                .get()
                .addHeader("Authorization", "Bearer ${backend.apiKey}")
                .build()
            client.newCall(downloadRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        Exception("Sora video download failed: HTTP ${response.code}")
                    )
                }
                val bytes = response.body?.bytes()
                    ?: return@withContext Result.failure(
                        Exception("Sora video download returned an empty body")
                    )
                Result.success(bytes)
            }
        } catch (e: Exception) {
            Result.failure(Exception(humanMessage(e), e))
        }
    }

    private fun toOpenAiToolSchema(tool: Tool): Map<String, Any> {
        return mapOf(
            "type" to "function",
            "function" to mapOf(
                "name" to tool.name,
                "description" to tool.description,
                "parameters" to gson.fromJson(tool.parameters.toString(), Map::class.java)
            )
        )
    }

    private fun roleName(role: MessageRole): String = when (role) {
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> "assistant"
        MessageRole.SYSTEM -> "system"
    }

    /** Accumulates streaming pieces of one tool call. */
    private class ToolCallBuffer {
        var id: String? = null
        var name: String? = null
        val argsJson = StringBuilder()

        fun toToolCall(): ToolCall? {
            val n = name ?: return null
            val realId = id ?: "openai_tc_${System.currentTimeMillis()}_${hashCode()}"
            val parsed = try {
                if (argsJson.isEmpty()) JsonObject()
                else JsonParser.parseString(argsJson.toString()).asJsonObject
            } catch (_: Exception) { JsonObject() }
            return ToolCall(realId, n, parsed)
        }
    }
}

/**
 * OpenAI models that reason by default and therefore reject function
 * tools on /v1/chat/completions unless reasoning_effort = "none".
 *
 * Was a fixed prefix list (gpt-5, o1, o3, o4). gpt-6.2-astra (Nov 2026)
 * missed it, so no reasoning_effort was sent, reasoning defaulted on,
 * and every tool-bearing message 400'd:
 *   "Function tools with reasoning_effort are not supported for
 *    gpt-6.2-astra in /v1/chat/completions ..."
 *
 * Now: any "gpt-<N>" with major version >= 5 (covers 5.x, 6.x and
 * future majors without another release), plus the o-series.
 * gpt-4o / gpt-4.1 / gpt-3.5 stay excluded on purpose: OpenAI's strict
 * param validation 400s if reasoning_effort is sent to them.
 */
internal fun isOpenAiReasoningFamily(modelName: String): Boolean {
    val m = modelName.lowercase().trim()
    // "-chat" variants (gpt-5-chat-latest, ...) are the non-reasoning
    // ChatGPT models: they reject any reasoning setting. Keep them on the
    // plain chat/completions path.
    if (m.contains("-chat")) return false
    Regex("""^gpt-(\d+)""").find(m)?.let { match ->
        val major = match.groupValues[1].toIntOrNull() ?: return false
        return major >= 5
    }
    return Regex("""^o\d""").containsMatchIn(m)
}
