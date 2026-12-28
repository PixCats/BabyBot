package baby.bot.app.model

data class Conversation(
    val id: String,
    val title: String,
    val messages: List<ChatMessage>,
    val createdAt: Long,
    val updatedAt: Long
) {
    companion object {
        fun new(): Conversation {
            val now = System.currentTimeMillis()
            return Conversation(
                id = "conv_$now",
                title = "New conversation",
                messages = emptyList(),
                createdAt = now,
                updatedAt = now
            )
        }
    }
}
