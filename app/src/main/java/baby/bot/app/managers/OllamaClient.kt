package baby.bot.app.managers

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
 * Ollama - http://host:11434/api/chat, NDJSON streaming.
 * Tools follow the OpenAI-compatible format that Ollama added in late 2024.
 */
object OllamaClient : LlmClient {

    private val client = HttpClientHolder.client
    private val gson = Gson()

    override fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Flow<ChatChunk> = flow {
        val url = backend.baseUrl() + "/api/chat"

        val msgArray = mutableListOf<Map<String, Any>>()

        // Hidden SYSTEM-role messages (plan_state, research_result, planner
        // breadcrumbs) carry the "you already have a plan, step N done, continue
        // from step N+1" state. Emitting them INLINE as mid-conversation
        // {role:"system"} messages does NOT work on the Ollama native /api/chat
        // path either - local models treat mid-conversation system messages as
        // low-priority, so the model loses the plan-state on resume and
        // restarts the whole task (research -> make_plan -> create folder loop).
        // The Anthropic and OpenAI-compat clients both already solved this by
        // folding SYSTEM-role history into the system slot + appending the
        // freshest plan_state at the end; mirror that exact logic here so
        // Ollama-native behaves the same as the OpenAI-compat path.
        // Split SYSTEM-role history into two buckets:
        //  - plan_state: the single fresh "N/M steps done, NEXT: do step X with
        //    <tool>" line, rebuilt every round. This is a STEERING instruction
        //    and MUST be the last thing the model sees (see planStateLast below).
        //  - everything else (research_result, work_state, etc.): durable
        //    context that's fine folded at the top, where the resume fix put it.
        //
        // Why the split: local models have strong recency bias. When a round
        // re-reads a large file (e.g. a 1878-byte Instructions.md tool result),
        // that result is emitted AFTER the top system block and out-weighs a
        // plan_state line buried at position 1. The model then treats the
        // re-read prompt as the freshest instruction, re-derives the task, and
        // loops (read_file -> make_plan-blocked -> read_file ...) without ever
        // advancing the plan - "sees the plan but doesn't see it at the same
        // time". Putting plan_state LAST fixes the weighting.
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
            val entry = mutableMapOf<String, Any>(
                "role" to roleName(m.role),
                "content" to m.content
            )
            if (m.images.isNotEmpty()) entry["images"] = m.images
            msgArray.add(entry)
        }

        // Replay the WHOLE turn's tool history, round by round: the
        // assistant message with that round's tool_calls, then each result
        // as a tool message (Ollama mirrors OpenAI's shape and newer versions
        // are strict about it). Used to be the last round only.
        //
        // Call-less correctives (no originating call) go in as plain user
        // text - a tool message with no preceding call is exactly the shape
        // strict servers reject.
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
                                "function" to mapOf(
                                    "name" to call.name,
                                    "arguments" to gson.fromJson(call.arguments.toString(), Map::class.java)
                                )
                            )
                        }
                    )
                )
                paired.forEach { r ->
                    msgArray.add(mapOf("role" to "tool", "content" to r.output))
                }
            }
            val pictures = group.flatMap { it.pictures }
            if (pictures.isNotEmpty()) msgArray.add(mapOf("role" to "user", "content" to group.pictureText(), "images" to pictures))
            if (orphans.isNotEmpty()) {
                msgArray.add(
                    mapOf("role" to "user", "content" to orphans.joinToString("\n\n") { it.output })
                )
            }
        }

        // Append the freshest plan_state as a TRAILING user-role steering
        // message. This is the second half of the recency-bias fix: it makes
        // the "NEXT: do step X with <tool>" instruction the final thing the
        // model reads before generating, so a large preceding tool result
        // (re-read file) can't out-weigh it. Wrapped as a user-role message
        // because on the Ollama path - same as OpenAI-compat - a trailing
        // user turn is the single highest-attention slot for local models
        // (a trailing system message can still be de-weighted). The content
        // is explicitly framed as orchestrator steering so the model treats
        // it as a directive, not as user dialogue to echo.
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
            "stream" to true,
            // Honour the user's context window setting from Settings.
            // Ollama defaults to 2048 if unspecified which is too small for
            // BabyBot's tool-heavy turns - we ship 128k default (see
            // PersistenceManager.loadContextWindowTokens) but users can
            // adjust in Settings down to 2k or up to 256k.
            "options" to mapOf(
                "num_ctx" to baby.bot.app.managers.StateManager.contextWindowTokens.value
            )
        )

        // Attach tool schemas if any
        if (tools.isNotEmpty()) {
            body["tools"] = tools.map { toOllamaToolSchema(it) }
            // Ollama only emits tool calls in non-streaming mode reliably,
            // so when tools are present we disable streaming.
            // Tokens still arrive, just all at once at the end.
            body["stream"] = false
        }
        ModelThinking.toSend(backend)?.let {
            body["think"] = when (it) { ModelThinking.OFF -> false; ModelThinking.ON -> true; else -> it }
        }

        val json = gson.toJson(body)
        val request = Request.Builder()
            .url(url)
            .post(json.toRequestBody("application/json".toMediaType()))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    emit(ChatChunk.Error("HTTP ${response.code}: ${response.message}"))
                    return@flow
                }

                if (tools.isNotEmpty()) {
                    // Non-streaming: parse one JSON response, look for tool_calls or content.
                    val bodyStr = response.body?.string() ?: ""
                    val obj = JsonParser.parseString(bodyStr).asJsonObject
                    val msg = obj.getAsJsonObject("message")
                    val content = msg?.get("content")?.asString ?: ""
                    val toolCallsArray = msg?.getAsJsonArray("tool_calls")

                    if (toolCallsArray != null && toolCallsArray.size() > 0) {
                        val calls = toolCallsArray.mapIndexed { idx, el ->
                            val callObj = el.asJsonObject
                            val fn = callObj.getAsJsonObject("function")
                            val name = fn.get("name").asString
                            val argsRaw = fn.get("arguments")
                            // Ollama sometimes gives args as object, sometimes as string.
                            val argsObj = if (argsRaw.isJsonObject) {
                                argsRaw.asJsonObject
                            } else {
                                JsonParser.parseString(argsRaw.asString).asJsonObject
                            }
                            ToolCall(
                                id = "ollama_tc_${System.currentTimeMillis()}_$idx",
                                name = name,
                                arguments = argsObj
                            )
                        }
                        // Emit any text the model produced before the tool call too
                        if (content.isNotEmpty()) emit(ChatChunk.Token(content))
                        emit(ChatChunk.ToolCalls(calls))
                    } else {
                        if (content.isNotEmpty()) emit(ChatChunk.Token(content))
                        emit(ChatChunk.Done)
                    }
                } else {
                    // Streaming path (no tools)
                    val source = response.body?.source() ?: run {
                        emit(ChatChunk.Error("Empty response body"))
                        return@flow
                    }
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (line.isBlank()) continue
                        try {
                            val obj = JsonParser.parseString(line).asJsonObject
                            val done = obj.get("done")?.asBoolean ?: false
                            val msg = obj.get("message")?.asJsonObject
                            val content = msg?.get("content")?.asString ?: ""
                            if (content.isNotEmpty()) emit(ChatChunk.Token(content))
                            if (done) {
                                emit(ChatChunk.Done)
                                break
                            }
                        } catch (_: Exception) { /* skip malformed line */ }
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
                val url = backend.baseUrl() + "/api/tags"
                val request = Request.Builder().url(url).get().build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Result.failure(Exception("HTTP ${response.code} ${response.message}"))
                    } else {
                        val body = response.body?.string() ?: ""
                        val obj = JsonParser.parseString(body).asJsonObject
                        val models = obj.getAsJsonArray("models")?.mapNotNull {
                            it.asJsonObject.get("name")?.asString
                        }?.filterNot { isCloudModel(it) } ?: emptyList()
                        Result.success(models)
                    }
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    suspend fun unloadModel(backend: LlmBackend, modelName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val url = backend.baseUrl() + "/api/generate"
                val body = mapOf(
                    "model" to modelName,
                    "prompt" to "",
                    "keep_alive" to 0
                )
                val json = gson.toJson(body)
                val request = Request.Builder()
                    .url(url)
                    .post(json.toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(request).execute().use {
                    if (it.isSuccessful) Result.success(Unit)
                    else Result.failure(Exception("HTTP ${it.code}"))
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    suspend fun runningModels(backend: LlmBackend): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val url = backend.baseUrl() + "/api/ps"
                val request = Request.Builder().url(url).get().build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Result.failure(Exception("HTTP ${response.code}"))
                    } else {
                        val body = response.body?.string() ?: ""
                        val obj = JsonParser.parseString(body).asJsonObject
                        val models = obj.getAsJsonArray("models")?.mapNotNull {
                            it.asJsonObject.get("name")?.asString
                        } ?: emptyList()
                        Result.success(models)
                    }
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    private fun toOllamaToolSchema(tool: Tool): Map<String, Any> {
        return mapOf(
            "type" to "function",
            "function" to mapOf(
                "name" to tool.name,
                "description" to tool.description,
                "parameters" to gson.fromJson(tool.parameters.toString(), Map::class.java)
            )
        )
    }

    /**
     * True if a model name from /api/tags is an Ollama CLOUD model (proxied
     * through ollama.com), not a real local model. Cloud models use two
     * naming conventions: a bare ":cloud" tag (e.g. "glm-5:cloud") or a tag
     * suffixed with "-cloud" (e.g. "gpt-oss:120b-cloud"). We hide these from
     * the LOCAL Ollama list since they have their own OLLAMA_CLOUD backend.
     */
    private fun isCloudModel(name: String): Boolean {
        val tag = name.substringAfterLast(':', "").lowercase()
        return tag == "cloud" || tag.endsWith("-cloud")
    }

    private fun roleName(role: MessageRole): String = when (role) {
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> "assistant"
        MessageRole.SYSTEM -> "system"
    }
}
