package baby.bot.app.tools

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

object ToolExecutor {

    data class ConfirmationRequest(
        val toolName: String,
        val preview: String,
        private val completer: CompletableDeferred<Boolean>
    ) {
        fun confirm() { completer.complete(true) }
        fun reject()  { completer.complete(false) }
    }

    private val _pendingConfirmation = MutableStateFlow<ConfirmationRequest?>(null)
    val pendingConfirmation: StateFlow<ConfirmationRequest?> = _pendingConfirmation.asStateFlow()

    fun resolveConfirmation(accept: Boolean) {
        val current = _pendingConfirmation.value ?: return
        if (accept) current.confirm() else current.reject()
        _pendingConfirmation.value = null
    }

    suspend fun run(ctx: Context, call: ToolCall): ToolResult {
        val tool = ToolRegistry.find(call.name)
            ?: return ToolResult(
                id = call.id, name = call.name,
                output = "ERROR: tool '${call.name}' not registered",
                isError = true,
                originatingCall = call
            )

        if (tool.requiresConfirmation) {
            val ok = requestConfirmation(tool.name, tool.confirmationPreview(call.arguments))
            if (!ok) return ToolResult(
                id = call.id, name = call.name,
                output = "User declined to run this action.",
                originatingCall = call
            )
        }

        return try {
            // Run tool execution on IO dispatcher to avoid blocking main thread
            // Tools often do file I/O, network calls, or heavy processing (PDF editing, etc.)
            withContext(Dispatchers.IO) {
                val a = if (tool is SeeingTool) tool.answer(ctx, call.arguments) else SeeingTool.Answer(tool.execute(ctx, call.arguments))
                ToolResult(
                    id = call.id, name = call.name,
                    output = a.text,
                    originatingCall = call,
                    pictures = a.pictures, pictureNote = a.note, picturesStay = a.stay
                )
            }
        } catch (e: Exception) {
            ToolResult(
                id = call.id, name = call.name,
                output = "ERROR: ${e.message ?: "unknown"}",
                isError = true,
                originatingCall = call
            )
        }
    }

    private suspend fun requestConfirmation(toolName: String, preview: String): Boolean {
        val completer = CompletableDeferred<Boolean>()
        _pendingConfirmation.value = ConfirmationRequest(toolName, preview, completer)
        return completer.await()
    }
}
