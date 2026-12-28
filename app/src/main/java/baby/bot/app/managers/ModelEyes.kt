package baby.bot.app.managers

import android.util.Log
import baby.bot.app.model.BackendType
import baby.bot.app.model.LlmBackend
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap

// ============================================================
// Can the active model really see pictures? ModelCapabilities trusts the
// user (a wrong guess only means "I can't see images"). Here the app itself
// sends a picture nobody asked for, so it has to know: it asks the server
// where the server can tell, and remembers the answer until bb is closed.
// ============================================================

object ModelEyes {
    private const val TAG = "ModelEyes"
    private val known = ConcurrentHashMap<String, Boolean>()
    private fun key(b: LlmBackend) = "${b.type}|${b.baseUrl()}|${b.modelName}"

    /** The server refused a picture: do not send this model another one. */
    fun blind(b: LlmBackend) { known[key(b)] = false; Log.i(TAG, "${b.modelName} refused a picture") }

    suspend fun canSee(b: LlmBackend): Boolean {
        known[key(b)]?.let { return it }
        val r = try { withContext(Dispatchers.IO) { ask(b) } } catch (e: Exception) { Log.w(TAG, "could not ask: ${e.javaClass.simpleName}"); return false }
        known[key(b)] = r; Log.i(TAG, "${b.modelName} can see: $r"); return r
    }

    private fun ask(b: LlmBackend): Boolean = when (b.type) {
        BackendType.OLLAMA, BackendType.OLLAMA_CLOUD ->
            hasVision(get(b, "/api/show", JsonObject().apply { addProperty("model", b.modelName) }))
        BackendType.OPENROUTER -> takesImages(get(b, "/api/v1/models/${b.modelName}/endpoints"))
        BackendType.LLAMA_CPP -> get(b, "/props").getAsJsonObject("modalities")?.get("vision")?.asBoolean == true
        // these cannot tell: only models with a name that says it
        BackendType.NVIDIA_NIM, BackendType.CUSTOM -> ModelCapabilities.nameSaysVision(b.modelName)
        else -> ModelCapabilities.supportsVision(b)
    }

    internal fun hasVision(show: JsonObject): Boolean = show.getAsJsonArray("capabilities")?.any { it.asString == "vision" } == true
    internal fun takesImages(model: JsonObject): Boolean =
        model.getAsJsonObject("data")?.getAsJsonObject("architecture")?.getAsJsonArray("input_modalities")?.any { it.asString == "image" } == true

    /** Is this error the server saying that it does not take pictures? */
    internal fun refusedPicture(error: String): Boolean =
        Regex("""HTTP (400|404|415|422)\b""").containsMatchIn(error) || (error.contains("HTTP 5") && Regex("image|vision|multimodal", RegexOption.IGNORE_CASE).containsMatchIn(error))

    internal fun get(b: LlmBackend, path: String, body: JsonObject? = null): JsonObject {
        val r = Request.Builder().url(b.baseUrl() + path).apply {
            if (b.apiKey.isNotBlank()) header("Authorization", "Bearer ${b.apiKey}")
            if (body != null) post(body.toString().toRequestBody("application/json".toMediaType()))
        }.build()
        return HttpClientHolder.shortClient.newCall(r).execute().use {
            if (!it.isSuccessful) throw java.io.IOException("HTTP ${it.code}")
            JsonParser.parseString(it.body?.string().orEmpty()).asJsonObject
        }
    }
}
