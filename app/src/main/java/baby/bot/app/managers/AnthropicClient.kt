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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Anthropic Messages API with full tool use support.
 *
 * Tool protocol highlights (very different from OpenAI):
 *  - Tool definitions use `input_schema` not `parameters`
 *  - Model emits `tool_use` content blocks within assistant responses
 *  - Arguments stream as `input_json_delta` fragments that we concat
 *  - Tool results go back as user-role messages with `tool_result` blocks
 *  - The previous assistant response (with its tool_use block) must be
 *    preserved in history when sending results back
 *  - Stop reason "tool_use" signals the model wants us to run tools
 */
object AnthropicClient : LlmClient {

    private val client = HttpClientHolder.client
    private val gson = Gson()

    override fun chatStream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Flow<ChatChunk> = flow {
        val url = backend.baseUrl() + "/v1/messages"

        val msgArray = mutableListOf<Map<String, Any>>()

        // Hidden SYSTEM-role messages (plan_state, research_result, planner
        // traces) carry per-round context the model MUST see - "a plan already
        // exists, you're on step 3", "you already researched X". The Anthropic
        // API has no system-role slot inside the message list, and these used
        // to be DROPPED here entirely (messages.filter { role != SYSTEM }).
        // That's why Opus kept thinking "I should make a plan first" and
        // looping make_plan: the plan was invisible to its reasoning. Fold
        // them into the system prompt instead - the one slot the model is
        // guaranteed to read every round, and which can't break the strict
        // user/assistant alternation the tool_use/tool_result blocks rely on.
        val systemContext = messages
            .filter { it.role == MessageRole.SYSTEM }
            .joinToString("\n\n") { it.content }

        // Translate regular chat history (text + images, no tool stuff yet)
        messages.filter { it.role != MessageRole.SYSTEM }.forEach { m ->
            if (m.images.isEmpty()) {
                msgArray.add(
                    mapOf(
                        "role" to roleName(m.role),
                        "content" to m.content
                    )
                )
            } else {
                val parts = mutableListOf<Map<String, Any>>()
                m.images.forEach { b64 ->
                    // Sniff the real format from the payload's magic bytes
                    // instead of assuming JPEG. Anthropic validates the
                    // declared media_type against the actual bytes and 400s
                    // the whole request on mismatch ("specified using the
                    // image/jpeg media type, but the image appears to be a
                    // image/png image") - and since history replays every
                    // turn, one stray PNG bricked the conversation until
                    // that message was deleted. See ImageUtils.
                    // sniffImageMimeFromBase64 for the full story.
                    parts.add(
                        mapOf(
                            "type" to "image",
                            "source" to mapOf(
                                "type" to "base64",
                                "media_type" to baby.bot.app.utils.ImageUtils
                                    .sniffImageMimeFromBase64(b64),
                                "data" to b64
                            )
                        )
                    )
                }
                if (m.content.isNotBlank()) {
                    parts.add(mapOf("type" to "text", "text" to m.content))
                }
                msgArray.add(
                    mapOf(
                        "role" to roleName(m.role),
                        "content" to parts
                    )
                )
            }
        }

        // Replay the WHOLE turn's tool history, round by round: an assistant
        // turn with that round's tool_use blocks, then a user turn with the
        // matching tool_result blocks. Used to be the last round only.
        //
        // Anthropic rejects a tool_result whose tool_use_id doesn't pair with
        // a tool_use in the immediately-preceding assistant turn, which is
        // exactly what a call-less corrective (originatingCall == null, e.g.
        // the PENDING_STEPS_NUDGE) would be. So those go in as a text block
        // AFTER the round's tool_results, in the same user turn (tool_result
        // blocks must come first; text after is allowed). A round with only
        // correctives becomes a plain user text turn.
        for (group in toolResults.groupedByRound()) {
            val paired = group.filter { it.originatingCall != null }
            val orphans = group.filter { it.originatingCall == null }
            if (paired.isNotEmpty()) {
                msgArray.add(
                    mapOf(
                        "role" to "assistant",
                        "content" to paired.map { r ->
                            val call = r.originatingCall!!
                            mapOf(
                                "type" to "tool_use",
                                "id" to call.id,
                                "name" to call.name,
                                "input" to gson.fromJson(call.arguments.toString(), Map::class.java)
                            )
                        }
                    )
                )
            }
            val userBlocks = mutableListOf<Map<String, Any>>()
            paired.forEach { r ->
                userBlocks += mapOf(
                    "type" to "tool_result",
                    "tool_use_id" to r.id,
                    "content" to r.output,
                    "is_error" to r.isError
                )
            }
            // pictures for the model: after ALL tool_results, in the same turn
            val pictures = group.flatMap { it.pictures }
            pictures.forEach { b64 ->
                userBlocks += mapOf(
                    "type" to "image",
                    "source" to mapOf("type" to "base64", "media_type" to baby.bot.app.utils.ImageUtils.sniffImageMimeFromBase64(b64), "data" to b64)
                )
            }
            if (pictures.isNotEmpty()) userBlocks += mapOf("type" to "text", "text" to group.pictureText())
            if (orphans.isNotEmpty()) {
                userBlocks += mapOf("type" to "text", "text" to orphans.joinToString("\n\n") { it.output })
            }
            if (userBlocks.isNotEmpty()) {
                // A corrective-only round right after a user turn: fold it
                // into that turn instead of a second user turn in a row.
                val last = msgArray.lastOrNull()
                val lastBlocks = last?.get("content") as? List<*>
                if (paired.isEmpty() && last?.get("role") == "user" && lastBlocks != null) {
                    msgArray[msgArray.size - 1] = mapOf("role" to "user", "content" to lastBlocks + userBlocks)
                } else {
                    msgArray.add(mapOf("role" to "user", "content" to userBlocks))
                }
            }
        }

        // Cap output tokens. Anthropic requires max_tokens on every
        // request, but the right value is per-model: legacy Claude 3.5
        // tops out at 8192, 3.7 at 64k, Claude 4 family at 32-64k.
        // Hardcoding one number means either short-changing newer
        // models or 400ing on older ones.
        //
        // Strategy: respect what the user picked in Settings (saved on
        // the backend record). Treat 0/missing as "not yet configured"
        // and use a safe default that works across the family.
        val safeDefault = 16384
        val level = ModelThinking.toSend(backend)
        // Thinking counts as output: deep thinking needs room for the answer too.
        val maxOut = backend.maxOutputTokens.takeIf { it > 0 } ?: if (level == "xhigh" || level == "max") 64000 else safeDefault

        val body = mutableMapOf<String, Any>(
            "model" to backend.modelName,
            "messages" to msgArray,
            "max_tokens" to maxOut,
            "stream" to true
        )
        if (!systemPrompt.isNullOrBlank() || systemContext.isNotBlank()) {
            // Combine the base system prompt with the per-round hidden context
            // (plan_state / research_result). Putting the live context AFTER
            // the base prompt means it's the most recent thing the model reads
            // before the conversation, so "the plan exists, do step 3" lands
            // with full weight every round.
            body["system"] = listOf(systemPrompt?.takeIf { it.isNotBlank() }, systemContext.takeIf { it.isNotBlank() })
                .filterNotNull()
                .joinToString("\n\n")
        }
        if (tools.isNotEmpty()) {
            body["tools"] = tools.map { toAnthropicToolSchema(it) }
        }
        if (level != null) body["output_config"] = mapOf("effort" to level)

        val json = gson.toJson(body)

        val request = Request.Builder()
            .url(url)
            .post(json.toRequestBody("application/json".toMediaType()))
            .addHeader("x-api-key", backend.apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .addHeader("content-type", "application/json")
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

                // Buffers for streaming tool_use blocks. Anthropic sends arguments
                // as sequential input_json_delta events keyed by content_block index.
                val toolCallBuffers = mutableMapOf<Int, ToolUseBuffer>()
                var sawToolUse = false

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue

                    val data = line.removePrefix("data:").trim()
                    if (data.isBlank()) continue

                    try {
                        val obj = JsonParser.parseString(data).asJsonObject
                        val eventType = obj.get("type")?.asString ?: continue

                        when (eventType) {
                            "content_block_start" -> {
                                val block = obj.getAsJsonObject("content_block") ?: continue
                                val blockType = block.get("type")?.asString
                                if (blockType == "tool_use") {
                                    sawToolUse = true
                                    val index = obj.get("index")?.asInt ?: 0
                                    val id = block.get("id")?.asString ?: ""
                                    val name = block.get("name")?.asString ?: ""
                                    toolCallBuffers[index] = ToolUseBuffer(id = id, name = name)
                                }
                            }

                            "content_block_delta" -> {
                                val index = obj.get("index")?.asInt ?: 0
                                val delta = obj.getAsJsonObject("delta") ?: continue
                                val deltaType = delta.get("type")?.asString

                                when (deltaType) {
                                    "text_delta" -> {
                                        val text = delta.get("text")?.asString
                                        if (!text.isNullOrEmpty()) emit(ChatChunk.Token(text))
                                    }
                                    "input_json_delta" -> {
                                        val partialJson = delta.get("partial_json")?.asString
                                        if (!partialJson.isNullOrEmpty()) {
                                            toolCallBuffers[index]?.argsJson?.append(partialJson)
                                        }
                                    }
                                }
                            }

                            "message_delta" -> {
                                // Contains stop_reason. If it's "tool_use" we
                                // need to emit the assembled calls.
                                val delta = obj.getAsJsonObject("delta") ?: continue
                                val stopReason = delta.get("stop_reason")?.asString
                                if (stopReason == "tool_use" && toolCallBuffers.isNotEmpty()) {
                                    val calls = toolCallBuffers.entries
                                        .sortedBy { it.key }
                                        .mapNotNull { it.value.toToolCall() }
                                    if (calls.isNotEmpty()) emit(ChatChunk.ToolCalls(calls))
                                }
                            }

                            "message_stop" -> {
                                if (!sawToolUse) {
                                    emit(ChatChunk.Done)
                                }
                                // If sawToolUse is true, we already emitted
                                // ToolCalls in message_delta - don't emit Done
                                // because ModelManager expects either one or
                                // the other.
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
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val url = backend.baseUrl() + "/v1/models?limit=100"
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .addHeader("x-api-key", backend.apiKey)
                    .addHeader("anthropic-version", "2023-06-01")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val errBody = response.body?.string()?.take(300) ?: ""
                        return@withContext Result.failure(
                            Exception("HTTP ${response.code} ${response.message}: $errBody")
                        )
                    }
                    val body = response.body?.string() ?: ""
                    val obj = JsonParser.parseString(body).asJsonObject
                    // Response shape:
                    //   { "data": [ {"type":"model","id":"...","display_name":"...",
                    //                "created_at":"2025-08-05T00:00:00Z"} ],
                    //     "has_more":false, "first_id":"...", "last_id":"..." }
                    // Sort by created_at descending so newest is on top.
                    val arr = obj.getAsJsonArray("data")
                        ?: return@withContext Result.success(emptyList())
                    val models = arr.mapNotNull { el ->
                        val o = el.asJsonObject
                        val id = o.get("id")?.asString ?: return@mapNotNull null
                        val createdAt = o.get("created_at")?.asString ?: ""
                        id to createdAt
                    }.sortedByDescending { it.second }.map { it.first }
                    Result.success(models)
                }
            } catch (e: Exception) {
                Result.failure(Exception(humanMessage(e), e))
            }
        }

    private fun toAnthropicToolSchema(tool: Tool): Map<String, Any> {
        // Anthropic uses "input_schema" instead of "parameters"
        return mapOf(
            "name" to tool.name,
            "description" to tool.description,
            "input_schema" to gson.fromJson(tool.parameters.toString(), Map::class.java)
        )
    }

    private fun roleName(role: MessageRole): String = when (role) {
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> "assistant"
        MessageRole.SYSTEM -> "user"
    }

    /** Accumulates streaming input_json_delta fragments for one tool_use block. */
    private class ToolUseBuffer(val id: String, val name: String) {
        val argsJson = StringBuilder()

        fun toToolCall(): ToolCall? {
            if (name.isBlank()) return null
            val parsed = try {
                if (argsJson.isEmpty()) JsonObject()
                else JsonParser.parseString(argsJson.toString()).asJsonObject
            } catch (_: Exception) { JsonObject() }
            return ToolCall(id = id, name = name, arguments = parsed)
        }
    }
}
