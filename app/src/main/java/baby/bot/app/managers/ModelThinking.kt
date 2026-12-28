package baby.bot.app.managers

import android.util.Log
import baby.bot.app.model.BackendType
import baby.bot.app.model.LlmBackend
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

// ============================================================
// How long may the active model think? Every model has its own levels:
// GLM 5.4 has no "medium", and Ollama answers an unknown level with the
// default, which is "max" there. So bb only offers and only sends what this
// model really has. Without a choice ("") nothing is sent and the provider's
// default counts. OpenAI has its own setting (LlmBackend.reasoningEffort).
// ============================================================

object ModelThinking {
    private const val TAG = "ModelThinking"
    const val OFF = "off"
    const val ON = "on"

    /** [default] = what the provider takes when bb sends nothing; "" = unknown. */
    data class Levels(val values: List<String>, val default: String = "")

    private val none = Levels(emptyList())
    private val known = ConcurrentHashMap<String, Levels>()

    /** The levels of this model; empty = it has none, or nobody can tell. */
    suspend fun levels(b: LlmBackend): Levels = when (b.type) {
        BackendType.GEMINI -> gemini(b.modelName)
        BackendType.ANTHROPIC -> claude(b.modelName)
        BackendType.OLLAMA, BackendType.OLLAMA_CLOUD -> {
            val key = "${b.type}|${b.baseUrl()}|${b.modelName}"
            known[key] ?: try {
                val show = withContext(Dispatchers.IO) { ModelEyes.get(b, "/api/show", JsonObject().apply { addProperty("model", b.modelName) }) }
                ollama(show, native = b.type == BackendType.OLLAMA).also { known[key] = it; Log.i(TAG, "${b.modelName}: ${it.values}, default ${it.default}") }
            } catch (e: Exception) { Log.w(TAG, "could not ask: ${e.javaClass.simpleName}"); none }
        }
        else -> none
    }

    /** The level to send, or null = send nothing. A level left over from another model is not sent. */
    suspend fun toSend(b: LlmBackend): String? {
        if (b.thinking.isBlank()) return null
        return b.thinking.takeIf { it in levels(b).values }.also { Log.i(TAG, "${b.modelName}: thinking ${it ?: "default"}") }
    }

    /** What a tap on the button chooses next: Auto, then every level, then Auto again. */
    fun next(now: String, l: Levels): String = (listOf("") + l.values).let { it[(it.indexOf(now) + 1) % it.size] }

    /** /api/show: "thinking": {"values": [false, "low", "high", "max"], "default": "max"}. The cloud path has no plain "on". */
    internal fun ollama(show: JsonObject, native: Boolean): Levels {
        val t = show.get("thinking")?.takeIf { it.isJsonObject }?.asJsonObject ?: return none
        fun name(e: com.google.gson.JsonElement?): String? = e?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive?.let { if (it.isBoolean) (if (it.asBoolean) ON else OFF) else it.asString }
        val v = t.get("values")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { name(it) }.orEmpty().filter { native || it != ON }
        return if (v.isEmpty() || v == listOf(OFF)) none else Levels(v, name(t.get("default")).orEmpty())
    }

    /** ai.google.dev/gemini-api/docs/thinking, December 2026. Gemini 2.5 counts tokens instead of levels. */
    internal fun gemini(model: String): Levels {
        val m = model.lowercase().removePrefix("models/")
        val four = listOf("low", "medium", "high", "xhigh"); val three = four.take(3); val min = listOf("minimal")
        return when {
            m.contains("image") || m.contains("banana") -> none
            m.startsWith("gemini-4-neon") || m.startsWith("gemini-4-hydrogen") -> Levels(four, "high")
            m.startsWith("gemini-helium") -> Levels(min + four, "high")
            m.startsWith("gemini-4-carbon") || m.startsWith("gemini-3.8-flash") -> Levels(three, "medium")
            m.startsWith("gemini-3.6-flash") -> Levels(min + three, "medium")
            m.startsWith("gemini-3.5-flash-lite") || m.startsWith("gemini-3.1-flash-lite") -> Levels(min + three, "minimal")
            m.startsWith("gemini-3.1-pro") -> Levels(three, "high")
            m.startsWith("gemini-3-flash") -> Levels(min + three, "high")
            m.startsWith("gemini-3-pro") -> Levels(listOf("low", "high"), "high")
            else -> none
        }
    }

    /** platform.claude.com/docs/en/build-with-claude/effort, December 2026. */
    internal fun claude(model: String): Levels {
        val m = model.lowercase(); val all = listOf("low", "medium", "high", "xhigh", "max")
        val default = if (listOf("opus-5-6", "opus-5-5", "sonnet-5-6", "haiku-5-5").any { it in m }) "medium" else "high"
        return when {
            Regex("""claude-(fable|mythos|opus|sonnet|haiku)-5(-|$)""").containsMatchIn(m) || "opus-4-8" in m || "opus-4-7" in m -> Levels(all, default)
            "opus-4-6" in m || "sonnet-4-6" in m -> Levels(all - "xhigh", default)
            "opus-4-5" in m -> Levels(all.take(3), default)
            else -> none
        }
    }
}
