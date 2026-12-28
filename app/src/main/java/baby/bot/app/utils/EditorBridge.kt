package baby.bot.app.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Cross-activity bridge for the "Ask BabyBot about this snippet" flow.
 *
 * When the user selects lines in FileEditorActivity and taps "Ask BabyBot",
 * the editor:
 *   1. Calls [stage] with the filename + line range + snippet text
 *   2. Launches MainActivity with FLAG_ACTIVITY_CLEAR_TOP | SINGLE_TOP and
 *      the [EXTRA_HAS_STAGED_SNIPPET] extra set
 *
 * MainActivity's onCreate / onNewIntent checks the extra. If present,
 * [pending] already holds the snippet (set synchronously by the editor
 * before the intent fires). MainScreen observes [pending] via
 * collectAsState() and shows a dismissible preview chip above the InputBar.
 *
 * On send, ModelManager picks up the staged snippet, prepends a fenced
 * code block to the LLM-visible content (via llmContentOverride), and
 * clears the stage.
 *
 * Why a singleton process-global rather than passing through the intent
 * extras: the snippet can be large (selected lines of a big file), and
 * Android limits Intent extras to ~500KB before the OS kills the transaction.
 * The intent ONLY carries a boolean flag; the actual snippet lives here.
 */
object EditorBridge {

    const val EXTRA_HAS_STAGED_SNIPPET = "baby.bot.app.STAGED_SNIPPET"

    data class Snippet(
        val filename: String,
        val startLine: Int,   // 1-indexed inclusive
        val endLine: Int,     // 1-indexed inclusive
        val language: String, // e.g. "python" or "" for plain - used as code fence info string
        val text: String      // the actual selected text
    ) {
        fun lineCount(): Int = endLine - startLine + 1
        fun summaryLabel(): String =
            if (startLine == endLine) "$filename:$startLine"
            else "$filename:$startLine-$endLine"
    }

    private val _pending = MutableStateFlow<Snippet?>(null)
    val pending: StateFlow<Snippet?> = _pending.asStateFlow()

    /** Called from FileEditorActivity before launching MainActivity. */
    fun stage(snippet: Snippet) {
        _pending.value = snippet
    }

    /** Called from MainActivity / InputBar when the user dismisses the chip
     *  OR after the snippet is consumed by ModelManager on send. */
    fun clear() {
        _pending.value = null
    }

    /** Called from ModelManager.sendMessage to atomically consume the snippet. */
    fun consume(): Snippet? {
        val s = _pending.value
        _pending.value = null
        return s
    }
}
