package baby.bot.app.managers

import android.content.Context
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.MemoryCategory
import baby.bot.app.model.MessageRole
import baby.bot.app.model.UserMemory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Global user memory. Persists facts across all conversations.
 *
 * Two responsibilities:
 *  1. Extract facts from conversations in the background and store them
 *  2. Inject stored facts into the system prompt for every new request
 */
object MemoryManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _memories = MutableStateFlow<List<UserMemory>>(emptyList())
    val memories: StateFlow<List<UserMemory>> = _memories.asStateFlow()

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private var initialised = false
    private var extractionJob: kotlinx.coroutines.Job? = null

    fun init(ctx: Context) {
        if (initialised) return
        initialised = true
        val appCtx = ctx.applicationContext
        scope.launch {
            _memories.value = PersistenceManager.loadMemories(appCtx)
            _enabled.value = PersistenceManager.loadMemoryEnabled(appCtx)
        }
    }

    fun setEnabled(ctx: Context, value: Boolean) {
        _enabled.value = value
        scope.launch { PersistenceManager.saveMemoryEnabled(ctx.applicationContext, value) }
    }

    // ---- CRUD ----

    fun addMemory(ctx: Context, memory: UserMemory) {
        _memories.value = _memories.value + memory
        save(ctx)
    }

    fun updateMemory(ctx: Context, id: String, newContent: String) {
        _memories.value = _memories.value.map {
            if (it.id == id) it.copy(
                content = newContent.trim(),
                updatedAt = System.currentTimeMillis()
            ) else it
        }
        save(ctx)
    }

    fun deleteMemory(ctx: Context, id: String) {
        _memories.value = _memories.value.filter { it.id != id }
        save(ctx)
    }

    fun togglePin(ctx: Context, id: String) {
        _memories.value = _memories.value.map {
            if (it.id == id) it.copy(pinned = !it.pinned) else it
        }
        save(ctx)
    }

    fun clearAll(ctx: Context) {
        _memories.value = emptyList()
        save(ctx)
    }

    private fun save(ctx: Context) {
        val snapshot = _memories.value
        scope.launch { PersistenceManager.saveMemories(ctx.applicationContext, snapshot) }
    }

    // ---- Injection ----

    /**
     * Builds the memory section to prepend to the system prompt.
     * Returns empty string if memory is disabled or there are no memories.
     */
    fun buildMemoryPrompt(): String {
        if (!_enabled.value) return ""
        val mems = _memories.value
        if (mems.isEmpty()) return ""

        val sorted = mems.sortedWith(compareByDescending<UserMemory> { it.pinned }
            .thenByDescending { it.updatedAt })

        val lines = sorted.joinToString("\n") { "- ${it.content}" }
        return buildString {
            append("Here is what you remember about the user from previous conversations. ")
            append("Use these facts naturally when relevant, but do not list them back unless asked.\n")
            append(lines)
            append("\n")
        }
    }

    // ---- Extraction ----

    /**
     * Called after an assistant response is complete. Runs the extraction prompt
     * in the background using the active backend. Stores any new facts found.
     *
     * recentUserMessage = the user's last message
     * recentAssistantResponse = the assistant's reply to it
     */
    fun extractFromTurn(
        ctx: Context,
        backend: LlmBackend,
        conversationId: String,
        recentUserMessage: String,
        recentAssistantResponse: String
    ) {
        if (!_enabled.value) return
        extractionJob?.cancel()

        extractionJob = scope.launch {
            try {
                val extracted = runExtraction(
                    backend = backend,
                    userMessage = recentUserMessage,
                    assistantResponse = recentAssistantResponse,
                    existingMemories = _memories.value
                ) ?: return@launch

                if (extracted.isEmpty()) return@launch

                val existing = _memories.value
                val newOnes = extracted.filter { newFact ->
                    existing.none { it.content.equals(newFact, ignoreCase = true) }
                }

                if (newOnes.isNotEmpty()) {
                    val memObjs = newOnes.map {
                        UserMemory.create(
                            content = it,
                            category = guessCategory(it),
                            sourceConversationId = conversationId
                        )
                    }
                    _memories.value = existing + memObjs
                    save(ctx)
                }
            } catch (_: Exception) {
                // silent - extraction is best-effort
            }
        }
    }

    /**
     * Run the extraction prompt and parse a list of facts.
     * Strict output: either "NONE" or one fact per line starting with "- ".
     */
    private suspend fun runExtraction(
        backend: LlmBackend,
        userMessage: String,
        assistantResponse: String,
        existingMemories: List<UserMemory>
    ): List<String>? {
        val client = ClientFactory.forBackend(backend) ?: return null

        val existingList = if (existingMemories.isEmpty()) "(none yet)"
        else existingMemories.take(60).joinToString("\n") { "- ${it.content}" }

        val prompt = """
You extract durable personal facts about THE USER from their messages to store in long-term memory.

Rules:
- Only extract facts that are durable (preferences, relationships, work, goals, routines, personal details).
- Do NOT extract: the assistant's own statements, one-off opinions about news/objects, things the user is asking about rather than stating about themselves.
- Do NOT duplicate facts already known.
- Rewrite each fact as a third-person statement starting with "The user ..." OR a descriptive fact like "Anna is the user's boss".
- Keep each fact concise (< 120 chars).
- If nothing new to remember, output exactly: NONE
- Otherwise output ONE fact per line, prefixed with "- ".

Already known facts:
$existingList

User's message:
"$userMessage"

Assistant's response:
"$assistantResponse"

Extracted facts:
""".trimIndent()

        val extractionMessage = ChatMessage(
            role = MessageRole.USER,
            content = prompt
        )

        // Collect the whole streamed response with a timeout so slow models don't hang.
        val builder = StringBuilder()
        withTimeoutOrNull(30_000) {
            client.chatStream(
                backend = backend,
                messages = listOf(extractionMessage),
                systemPrompt = null
            ).collect { chunk ->
                when (chunk) {
                    is ChatChunk.Token -> builder.append(chunk.text)
                    is ChatChunk.Done -> return@collect
                    is ChatChunk.Error -> return@collect
                    is ChatChunk.ToolCalls -> return@collect  // memory extraction shouldn't trigger tools
                    is ChatChunk.Image -> { /* memory extraction shouldn't surface images either */ }
                }
            }
        } ?: return null

        val raw = builder.toString().trim()
        if (raw.isBlank() || raw.equals("NONE", ignoreCase = true)) return emptyList()

        return raw.lines()
            .map { it.trim() }
            .filter { it.startsWith("- ") }
            .map { it.removePrefix("- ").trim() }
            .filter { it.isNotBlank() && it.length < 300 && !it.equals("NONE", ignoreCase = true) }
    }

    /**
     * Heuristic categorisation. Not perfect but good enough for UI grouping.
     */
    private fun guessCategory(text: String): MemoryCategory {
        val lower = text.lowercase()
        return when {
            Regex("\\b(is|are)\\s+(the\\s+user'?s|a|an)\\b").containsMatchIn(lower) &&
                    Regex("(boss|friend|partner|wife|husband|child|parent|colleague|sister|brother|mother|father)").containsMatchIn(lower) ->
                MemoryCategory.PERSON
            Regex("(likes|loves|enjoys|prefers|favourite|favorite|hates|dislikes)").containsMatchIn(lower) ->
                MemoryCategory.PREFERENCE
            Regex("(wants to|plans to|goal|working on|trying to)").containsMatchIn(lower) ->
                MemoryCategory.GOAL
            Regex("(every|usually|always|daily|weekly|routine)").containsMatchIn(lower) ->
                MemoryCategory.ROUTINE
            else -> MemoryCategory.FACT
        }
    }
}