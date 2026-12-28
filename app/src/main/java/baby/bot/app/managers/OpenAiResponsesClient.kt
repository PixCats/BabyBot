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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * OpenAI /v1/responses path, used for OpenAI reasoning models (gpt-5+,
 * o-series - see [isOpenAiReasoningFamily]).
 *
 * Why this exists: on /v1/chat/completions those models refuse function
 * tools while reasoning is on. gpt-5.x accepted reasoning_effort="none"
 * as an escape hatch; gpt-6.2-astra (Nov 2026) rejects BOTH:
 *   - tools + any effort  -> "Function tools with reasoning_effort are not
 *                             supported ... use /v1/responses"
 *   - tools + "none"      -> "'reasoning_effort' does not support 'none'
 *                             with this model"
 * BabyBot attaches tools to nearly every call, so chat/completions is a
 * dead end for these models. /v1/responses accepts tools and reasoning
 * together, and lets the user pick the effort ([LlmBackend.reasoningEffort]).
 *
 * Request mapping from the chat/completions shape:
 *   system prompt + folded SYSTEM history -> "instructions"
 *   user / assistant turns                -> input message items
 *   images                                -> input_image parts (user only)
 *   last round's tool calls + results     -> function_call +
 *                                            function_call_output items,
 *                                            paired by call_id
 *   plan_state                            -> trailing user item (recency,
 *                                            same as the chat path)
 *   tools                                 -> flat {type,name,description,
 *                                            parameters,strict:false}
 *
 * Only the OPENAI backend type routes here; NIM, OpenRouter, LM Studio,
 * llama.cpp and non-reasoning OpenAI models (gpt-4o, gpt-4.1, ...) stay
 * on chat/completions unchanged.
 */
internal object OpenAiResponsesClient {

    private const val TAG = "OpenAiResponses"
    private val client = HttpClientHolder.client
    private val gson = Gson()

    /** What happened before any output was emitted. */
    sealed class Outcome {
        /** Stream ran (or failed) and everything was emitted. Caller stops. */
        object Handled : Outcome()
        /**
         * The endpoint/model isn't available on /v1/responses (HTTP 404),
         * nothing emitted yet. Caller may fall back to chat/completions.
         */
        data class Unavailable(val detail: String) : Outcome()
    }

    suspend fun stream(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>,
        emit: suspend (ChatChunk) -> Unit
    ): Outcome {
        val url = backend.baseUrl() + "/v1/responses"
        val body = buildBody(backend, messages, systemPrompt, tools, toolResults)
        val request = Request.Builder()
            .url(url)
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .apply {
                if (backend.apiKey.isNotBlank()) addHeader("Authorization", "Bearer ${backend.apiKey}")
            }
            .build()

        try {
            // Same intermittent-401 absorber as the chat/completions path
            // (see OpenAiCompatibleClient): OpenAI randomly 401s
            // "insufficient permissions" on valid keys; one retry fixes it.
            // Pre-stream only, so nothing can be duplicated.
            var response = client.newCall(request).execute()
            if (response.code == 401) {
                val firstBody = response.body?.string()?.take(300) ?: ""
                response.close()
                if (firstBody.contains("insufficient permissions", ignoreCase = true)) {
                    android.util.Log.w(TAG, "Intermittent 401 (insufficient permissions) - retrying once")
                    kotlinx.coroutines.delay(2_000)
                    response = client.newCall(request.newBuilder().build()).execute()
                } else {
                    emit(ChatChunk.Error("HTTP 401: ${extractErrorMessage(firstBody)}"))
                    return Outcome.Handled
                }
            }

            response.use {
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(600) ?: ""
                    if (response.code == 404) {
                        android.util.Log.w(TAG, "/v1/responses 404 for ${backend.modelName}: $errBody")
                        return Outcome.Unavailable("HTTP 404: ${extractErrorMessage(errBody)}")
                    }
                    emit(ChatChunk.Error("HTTP ${response.code}: ${extractErrorMessage(errBody)}"))
                    return Outcome.Handled
                }

                val source = response.body?.source() ?: run {
                    emit(ChatChunk.Error("Empty response body"))
                    return Outcome.Handled
                }

                // Function calls keyed by output_index. Filled from
                // output_item.added (name/call_id), argument deltas, and
                // finally output_item.done (authoritative full arguments).
                val calls = sortedMapOf<Int, CallBuffer>()
                var finished = false

                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    // SSE: "event: <type>" lines are redundant - every data
                    // payload carries its own "type". Only parse data lines.
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isBlank()) continue
                    if (data == "[DONE]") break

                    val obj = try {
                        JsonParser.parseString(data).asJsonObject
                    } catch (_: Exception) { continue }

                    // Per-event guard, as on the chat path: one malformed or
                    // unexpected-shape event (null where an object was
                    // expected) must not kill the whole stream.
                    try { when (obj.str("type")) {
                        "response.output_text.delta" -> {
                            val d = obj.str("delta")
                            if (!d.isNullOrEmpty()) emit(ChatChunk.Token(d))
                        }

                        "response.output_item.added" -> {
                            val item = obj.getAsJsonObject("item") ?: continue
                            if (item.str("type") == "function_call") {
                                val idx = obj.int("output_index") ?: calls.size
                                calls.getOrPut(idx) { CallBuffer() }.apply {
                                    callId = item.str("call_id") ?: callId
                                    name = item.str("name") ?: name
                                }
                            }
                        }

                        "response.function_call_arguments.delta" -> {
                            val idx = obj.int("output_index") ?: continue
                            obj.str("delta")?.let { calls.getOrPut(idx) { CallBuffer() }.args.append(it) }
                        }

                        "response.output_item.done" -> {
                            val item = obj.getAsJsonObject("item") ?: continue
                            if (item.str("type") == "function_call") {
                                val idx = obj.int("output_index") ?: calls.size
                                calls.getOrPut(idx) { CallBuffer() }.apply {
                                    callId = item.str("call_id") ?: callId
                                    name = item.str("name") ?: name
                                    // Full arguments supersede the deltas.
                                    item.str("arguments")?.let { full ->
                                        args.setLength(0); args.append(full)
                                    }
                                }
                            }
                        }

                        "response.completed", "response.incomplete" -> {
                            finished = true
                            if (obj.str("type") == "response.incomplete") {
                                val reason = obj.getAsJsonObject("response")
                                    ?.getAsJsonObject("incomplete_details")?.str("reason")
                                android.util.Log.w(TAG, "response.incomplete: $reason")
                            }
                            break
                        }

                        "response.failed" -> {
                            val msg = obj.getAsJsonObject("response")
                                ?.getAsJsonObject("error")?.str("message")
                                ?: "Request failed"
                            emit(ChatChunk.Error(msg))
                            return Outcome.Handled
                        }

                        "error" -> {
                            val msg = obj.str("message")
                                ?: obj.getAsJsonObject("error")?.str("message")
                                ?: "Stream error"
                            emit(ChatChunk.Error(msg))
                            return Outcome.Handled
                        }
                    } } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e   // user hit Stop - don't swallow it and keep reading
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "skipping malformed event: ${e.javaClass.simpleName}")
                    }
                }

                if (!finished) android.util.Log.w(TAG, "stream ended without response.completed")

                val toolCalls = calls.values.mapNotNull { it.toToolCall() }
                if (toolCalls.isNotEmpty()) emit(ChatChunk.ToolCalls(toolCalls))
                else emit(ChatChunk.Done)
                return Outcome.Handled
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emit(ChatChunk.Error(humanMessage(e)))
            return Outcome.Handled
        }
    }

    // ---------------------------------------------------------------- body

    private fun buildBody(
        backend: LlmBackend,
        messages: List<ChatMessage>,
        systemPrompt: String?,
        tools: List<Tool>,
        toolResults: List<ToolResult>
    ): Map<String, Any> {
        // System handling mirrors OpenAiCompatibleClient exactly: fold
        // SYSTEM-role history into the top slot, but keep the latest
        // plan_state aside and re-emit it LAST (recency fix - see the
        // long comment there).
        val sysMessages = messages.filter { it.role == MessageRole.SYSTEM }
        val planStateLast = sysMessages.lastOrNull { it.content.startsWith("<<plan_state>>") }?.content
        val systemContext = sysMessages
            .filterNot { it.content.startsWith("<<plan_state>>") }
            .joinToString("\n\n") { it.content }
        val instructions = listOfNotNull(
            systemPrompt?.takeIf { it.isNotBlank() },
            systemContext.takeIf { it.isNotBlank() }
        ).joinToString("\n\n")

        val input = mutableListOf<Map<String, Any>>()

        messages.filter { it.role != MessageRole.SYSTEM }.forEach { m ->
            val isAssistant = m.role == MessageRole.ASSISTANT
            if (isAssistant) {
                // Assistant images are never replayed (same rule as the chat
                // path); a bare-image reply gets a placeholder so the item
                // isn't empty.
                val text = if (m.content.isBlank() && m.images.isNotEmpty())
                    "[assistant generated an image]" else m.content
                if (text.isNotBlank()) input += mapOf("role" to "assistant", "content" to text)
            } else if (m.images.isEmpty()) {
                input += mapOf("role" to "user", "content" to m.content)
            } else {
                val parts = mutableListOf<Map<String, Any>>()
                if (m.content.isNotBlank()) parts += mapOf("type" to "input_text", "text" to m.content)
                m.images.forEach { b64 ->
                    val mime = baby.bot.app.utils.ImageUtils.sniffImageMimeFromBase64(b64)
                    // Responses takes image_url as a plain string, not the
                    // {url: ...} object chat/completions uses.
                    parts += mapOf("type" to "input_image", "image_url" to "data:$mime;base64,$b64")
                }
                input += mapOf("role" to "user", "content" to parts)
            }
        }

        // The whole turn's tool history, round by round: that round's
        // function_call items, then their function_call_output items, paired
        // by call_id. Call-less correctives (no originating call - nothing to
        // pair a call_id with) go in as plain user text so the instruction
        // still arrives without breaking pairing.
        for (group in toolResults.groupedByRound()) {
            val paired = group.filter { it.originatingCall != null }
            val orphans = group.filter { it.originatingCall == null }
            paired.forEach { r ->
                val call = r.originatingCall!!
                // No item "id" (fc_...): passing it would make OpenAI demand
                // the matching reasoning item too. call_id alone pairs it.
                input += mapOf(
                    "type" to "function_call",
                    "call_id" to call.id,
                    "name" to call.name,
                    "arguments" to call.arguments.toString()
                )
            }
            paired.forEach { r ->
                input += mapOf(
                    "type" to "function_call_output",
                    "call_id" to r.id,
                    "output" to r.output
                )
            }
            val pictures = group.flatMap { it.pictures }
            if (pictures.isNotEmpty()) {
                input += mapOf(
                    "role" to "user",
                    "content" to listOf(mapOf("type" to "input_text", "text" to group.pictureText())) + pictures.map { b64 ->
                        mapOf("type" to "input_image", "image_url" to "data:${baby.bot.app.utils.ImageUtils.sniffImageMimeFromBase64(b64)};base64,$b64")
                    }
                )
            }
            if (orphans.isNotEmpty()) {
                input += mapOf("role" to "user", "content" to orphans.joinToString("\n\n") { it.output })
            }
        }

        if (planStateLast != null) {
            input += mapOf(
                "role" to "user",
                "content" to "[orchestrator] Current task state - act on this now:\n$planStateLast"
            )
        }

        val body = mutableMapOf<String, Any>(
            "model" to backend.modelName,
            "input" to input,
            "stream" to true,
            // Don't keep conversations on OpenAI's side; BabyBot owns the
            // history and resends it each turn anyway.
            "store" to false,
            "reasoning" to mapOf("effort" to effortFor(backend))
        )
        if (instructions.isNotBlank()) body["instructions"] = instructions

        if (tools.isNotEmpty()) {
            body["tools"] = tools.map { t ->
                mapOf(
                    "type" to "function",
                    "name" to t.name,
                    "description" to t.description,
                    "parameters" to gson.fromJson(t.parameters.toString(), Map::class.java),
                    // Responses defaults function tools to strict mode, which
                    // requires every property listed in "required" and
                    // additionalProperties:false. BabyBot's schemas have
                    // optional params, so strict would 400 every request.
                    "strict" to false
                )
            }
            body["tool_choice"] = "auto"
        }
        // max_output_tokens deliberately NOT sent: the chat/completions path
        // ignores maxOutputTokens for OpenAI too, and on reasoning models
        // the cap includes reasoning tokens - a small value set for another
        // provider would silently truncate replies here.

        return body
    }

    private fun effortFor(backend: LlmBackend): String =
        backend.reasoningEffort.takeIf { it in setOf("low", "medium", "high", "xhigh") } ?: "low"

    // ------------------------------------------------------------- helpers

    /** Pull "error.message" out of an OpenAI error body; fall back to raw text. */
    private fun extractErrorMessage(body: String): String = try {
        JsonParser.parseString(body).asJsonObject
            .getAsJsonObject("error")?.str("message") ?: body
    } catch (_: Exception) { body }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asInt

    private class CallBuffer {
        var callId: String? = null
        var name: String? = null
        val args = StringBuilder()

        fun toToolCall(): ToolCall? {
            val n = name ?: return null
            val id = callId ?: "openai_resp_${System.currentTimeMillis()}_${hashCode()}"
            val parsed = try {
                if (args.isEmpty()) JsonObject() else JsonParser.parseString(args.toString()).asJsonObject
            } catch (_: Exception) { JsonObject() }
            return ToolCall(id, n, parsed)
        }
    }
}
