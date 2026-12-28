package baby.bot.app.managers

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Holds API keys for NON-LLM services (web search providers, weather APIs, etc).
 *
 * Distinct from the LLM model backends in StateManager - those are full
 * configurations of model + URL + key for chat completion endpoints. This
 * manager is for capability-providing services that augment the LLM's tools.
 *
 * Currently: Tavily web search.
 * Future: Brave Search, OpenWeather, etc.
 *
 * IMPORTANT: shares the DataStore via PersistenceManager.dataStore(ctx).
 * Defining its own preferencesDataStore(name = "baby_bot_prefs") delegate
 * would crash at runtime - Android only allows ONE delegate per file name.
 */
object ApiKeysManager {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var initialized = false

    private val KEY_TAVILY = stringPreferencesKey("api_key_tavily")

    // Toggle so users can keep the key on file (for quick re-enable) while
    // pausing Tavily usage - e.g. to protect the 1000-search monthly free
    // quota against a burst of trivial searches, or to A/B against the DDG
    // fallback. Distinct from KEY_TAVILY because clearing the key would
    // lose it entirely; users want the pause to be reversible.
    private val KEY_TAVILY_ENABLED = booleanPreferencesKey("api_key_tavily_enabled")

    private val _tavilyKey = MutableStateFlow("")
    val tavilyKey: StateFlow<String> = _tavilyKey.asStateFlow()

    // Defaults to true so:
    //  - existing users who already have a key set don't wake up with
    //    Tavily silently disabled after this ships;
    //  - a first-time user who adds a key can start using it immediately
    //    without hunting for a second switch.
    // The setter (setTavilyEnabled) is what toggles it off.
    private val _tavilyEnabled = MutableStateFlow(true)
    val tavilyEnabled: StateFlow<Boolean> = _tavilyEnabled.asStateFlow()

    fun init(ctx: Context) {
        if (initialized) return
        initialized = true
        ioScope.launch {
            val prefs = PersistenceManager.dataStore(ctx).data.first()
            _tavilyKey.value = prefs[KEY_TAVILY] ?: ""
            // Absent = true, matching the fresh-install / pre-toggle-release
            // state so upgraders see no behaviour change.
            _tavilyEnabled.value = prefs[KEY_TAVILY_ENABLED] ?: true
        }
    }

    fun setTavilyKey(ctx: Context, key: String) {
        val trimmed = key.trim()
        _tavilyKey.value = trimmed
        ioScope.launch {
            PersistenceManager.dataStore(ctx).edit { it[KEY_TAVILY] = trimmed }
        }
    }

    /**
     * Flip Tavily on/off without touching the stored key. When off,
     * [hasTavily] returns false and SearchManager falls back to DDG as
     * if no key were set. Turning it back on restores Tavily-first
     * routing with the same key.
     */
    fun setTavilyEnabled(ctx: Context, enabled: Boolean) {
        _tavilyEnabled.value = enabled
        ioScope.launch {
            PersistenceManager.dataStore(ctx).edit { it[KEY_TAVILY_ENABLED] = enabled }
        }
    }

    // True only when a key is on file AND the user hasn't paused Tavily.
    // Every call site (SearchManager, UI sublabels) checks this, so
    // toggling off in Settings takes effect immediately with no other
    // code changes.
    fun hasTavily(): Boolean = _tavilyKey.value.isNotBlank() && _tavilyEnabled.value

    /**
     * Probe a Tavily key with a trivial request to confirm it works. Used by
     * the Settings UI right after saving a new key so the user gets immediate
     * feedback ("key works" / "401 - invalid key" / "429 - quota exceeded")
     * instead of discovering it broke later when a search silently falls back
     * to DDG.
     *
     * Returns null on success, an error description on failure.
     */
    suspend fun validateTavilyKey(key: String): String? {
        val trimmed = key.trim()
        if (trimmed.isBlank()) return "Key is empty."
        return try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val body = org.json.JSONObject().apply {
                    put("api_key", trimmed)
                    put("query", "test")
                    put("max_results", 1)
                    put("search_depth", "basic")
                }.toString()
                val request = okhttp3.Request.Builder()
                    .url("https://api.tavily.com/search")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                HttpClientHolder.client.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> null
                        response.code == 401 -> "Invalid key (401). Check that you copied the full key including 'tvly-' prefix."
                        response.code == 403 -> "Forbidden (403). Key may be revoked or restricted."
                        response.code == 429 -> "Quota exceeded (429). You've used your monthly free searches."
                        else -> "Tavily returned HTTP ${response.code} ${response.message}"
                    }
                }
            }
        } catch (e: Exception) {
            "Network error: ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
        }
    }
}
