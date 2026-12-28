package baby.bot.app.tools

import com.google.gson.JsonObject

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    /**
     * Opaque provider-specific metadata to echo back on subsequent
     * turns. The contents are provider-defined: e.g. Gemini 3 requires
     * us to send back a "thoughtSignature" string on every function
     * call in the conversation history, or the API returns 400.
     * Generic Map keeps the model provider-agnostic; clients pick out
     * only the keys they care about.
     */
    val providerMetadata: Map<String, Any> = emptyMap()
)

data class ToolResult(
    val id: String,
    val name: String,
    val output: String,
    val isError: Boolean = false,
    /**
     * The original tool call this result came from. Carried so clients can
     * reconstruct the OpenAI-required "assistant with tool_calls" message
     * that must precede the tool-role result message.
     */
    val originatingCall: ToolCall? = null,
    /**
     * Which tool round of the current turn produced this result. Clients
     * replay the WHOLE turn's tool history (not just the last round) and
     * use this to rebuild it round by round - assistant calls of round N,
     * then their results, then round N+1 - in the order it happened.
     * Default 0 keeps every existing construction site valid.
     */
    val round: Int = 0,
    /**
     * Pictures the MODEL should look at (base64 JPEG), with the text that
     * goes along with them. Clients send them right after this round's tool
     * results. Only for the round after the call (replayHistory drops them),
     * unless [picturesStay]: then until the end of the turn.
     */
    val pictures: List<String> = emptyList(),
    val pictureNote: String = "",
    val picturesStay: Boolean = false
)

/** What the model is told about the pictures of one round ("" = there are none). */
fun List<ToolResult>.pictureText(): String =
    filter { it.pictures.isNotEmpty() }.map { it.pictureNote }.filter { it.isNotBlank() }.distinct().joinToString("\n\n")

/**
 * Split a turn's tool history into its rounds, preserving order. Each
 * group is one round: the calls the model made together and their
 * results. Consecutive grouping (not groupBy) so an out-of-order tag can
 * never reorder history.
 */
fun List<ToolResult>.groupedByRound(): List<List<ToolResult>> {
    if (isEmpty()) return emptyList()
    val groups = mutableListOf<MutableList<ToolResult>>()
    var current = mutableListOf(first())
    for (r in drop(1)) {
        if (r.round == current.last().round) current.add(r)
        else { groups.add(current); current = mutableListOf(r) }
    }
    groups.add(current)
    return groups
}
