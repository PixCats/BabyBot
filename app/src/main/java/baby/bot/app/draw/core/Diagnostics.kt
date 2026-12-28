package baby.bot.draw.core

// Every repair, skip and failure the engine performs is recorded
// here with a JSON-ish path, so the model can be told precisely what
// it got wrong ("nodes[3].fill: '#GG0000' is not a colour").

enum class Level { ERROR, WARN, INFO }

data class Diagnostic(
    val level: Level,
    val path: String,
    val code: String,
    val msg: String,
    val fix: String? = null
) {
    fun line(): String {
        val p = if (path.isNotEmpty()) "$path: " else ""
        val f = if (fix != null) " (fix: $fix)" else ""
        return "${level.name.lowercase()} $p$msg$f"
    }
}

class Diagnostics {
    private val items = mutableListOf<Diagnostic>()
    private val seen = HashSet<String>()

    val all: List<Diagnostic> get() = items

    fun add(d: Diagnostic) {
        // Same code + path once only - a model repeating one mistake in
        // a loop shouldn't flood the tool result.
        if (seen.add(d.level.name + d.code + d.path + d.msg)) items.add(d)
    }

    fun error(path: String, code: String, msg: String, fix: String? = null) = add(Diagnostic(Level.ERROR, path, code, msg, fix))
    fun warn(path: String, code: String, msg: String, fix: String? = null) = add(Diagnostic(Level.WARN, path, code, msg, fix))
    fun info(path: String, code: String, msg: String) = add(Diagnostic(Level.INFO, path, code, msg, null))

    fun addAll(other: Diagnostics) = other.items.forEach { add(it) }

    val errorCount get() = items.count { it.level == Level.ERROR }
    val warnCount get() = items.count { it.level == Level.WARN }

    // Compact block for tool results: errors first, then warnings,
    // info only if room. Capped so diagnostics never dominate context.
    fun summary(max: Int = 10, includeInfo: Boolean = false): String {
        val sorted = items
            .filter { includeInfo || it.level != Level.INFO }
            .sortedBy { it.level.ordinal }
        if (sorted.isEmpty()) return ""
        val shown = sorted.take(max).joinToString("\n") { "- " + it.line() }
        val more = sorted.size - max
        return if (more > 0) "$shown\n- ...and $more more" else shown
    }
}
