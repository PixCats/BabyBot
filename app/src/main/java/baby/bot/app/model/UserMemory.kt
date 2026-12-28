package baby.bot.app.model

/**
 * A single fact BabyBot has learned about the user.
 * Persists across all conversations and gets injected into the system prompt.
 */
data class UserMemory(
    val id: String,
    val content: String,             // e.g. "Anna is the user's boss"
    val category: MemoryCategory,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val sourceConversationId: String? = null,
    val pinned: Boolean = false      // pinned memories are always kept first
) {
    companion object {
        fun create(
            content: String,
            category: MemoryCategory = MemoryCategory.FACT,
            sourceConversationId: String? = null
        ): UserMemory {
            val now = System.currentTimeMillis()
            return UserMemory(
                id = "mem_${now}_${(0..9999).random()}",
                content = content.trim(),
                category = category,
                createdAt = now,
                updatedAt = now,
                sourceConversationId = sourceConversationId
            )
        }
    }
}

enum class MemoryCategory(val displayName: String, val emoji: String) {
    PERSON("People", "\uD83D\uDC64"),          // 👤 relationships, names
    PREFERENCE("Preferences", "\u2764\uFE0F"), // ❤️ likes/dislikes
    FACT("Facts", "\uD83D\uDCA1"),             // 💡 general info about user
    GOAL("Goals", "\uD83C\uDFAF"),             // 🎯 what user is working on
    ROUTINE("Routines", "\uD83D\uDD52"),       // 🕒 recurring things
    OTHER("Other", "\uD83D\uDCCC")             // 📌
}
