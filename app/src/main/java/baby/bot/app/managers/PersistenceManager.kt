package baby.bot.app.managers

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import baby.bot.app.model.BackendType
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.Conversation
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.MemoryCategory
import baby.bot.app.model.MessageRole
import baby.bot.app.model.UserMemory
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.first

private val Context.dataStore by preferencesDataStore(name = "baby_bot_prefs")

/**
 * Persists BabyBot state across app launches.
 * DTOs insulate the saved format from refactors to the domain models.
 */
object PersistenceManager {

    /**
     * Shared DataStore accessor. Other managers (ApiKeysManager etc) MUST call
     * this to get the DataStore - they cannot create their own
     * preferencesDataStore(name = ...) instance with the same name, because
     * Android crashes if two delegates target the same preferences file.
     */
    fun dataStore(ctx: Context) = ctx.applicationContext.dataStore

    private val gson = Gson()

    private val KEY_BACKENDS = stringPreferencesKey("backends_json")
    private val KEY_ACTIVE_BACKEND_ID = stringPreferencesKey("active_backend_id")

    // Email accounts (parallel to the LLM backends above - separate
    // shape, separate storage key, same on-disk format conventions).
    private val KEY_EMAIL_ACCOUNTS = stringPreferencesKey("email_accounts_json")
    private val KEY_ACTIVE_EMAIL_ACCOUNT_ID = stringPreferencesKey("active_email_account_id")
    private val KEY_CONVERSATIONS = stringPreferencesKey("conversations_json")
    private val KEY_ACTIVE_CONV_ID = stringPreferencesKey("active_conv_id")
    private val KEY_ALWAYS_LISTEN = booleanPreferencesKey("always_listen")
    private val KEY_STT_LANGUAGE = stringPreferencesKey("stt_language_tag")
    private val KEY_MEMORIES = stringPreferencesKey("memories_json")
    private val KEY_MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
    private val KEY_IMAGE_SUBJECTS = stringPreferencesKey("image_subjects_json")
    private val KEY_THEME_MODE = stringPreferencesKey("theme_mode") // legacy v1 key, kept for graceful fallback
    private val KEY_THEME_ACCENT_ARGB = androidx.datastore.preferences.core.intPreferencesKey("theme_accent_argb")
    private val KEY_THEME_DIM_ARGB = androidx.datastore.preferences.core.intPreferencesKey("theme_dim_argb")
    private val KEY_THEME_IS_PRESET = booleanPreferencesKey("theme_is_preset")
    private val KEY_THEME_LABEL = stringPreferencesKey("theme_label")
    private val KEY_OLLAMA_UNLOAD_ON_SWITCH = booleanPreferencesKey("ollama_unload_on_switch")
    private val KEY_OLLAMA_IDLE_UNLOAD = booleanPreferencesKey("ollama_idle_unload")
    private val KEY_OLLAMA_IDLE_MINUTES = stringPreferencesKey("ollama_idle_minutes")
    private val KEY_ADS_ENABLED = booleanPreferencesKey("ads_enabled")
    // Daily forced-ads cooldown: seconds of FOREGROUND time still owed before
    // the user may switch ads off, and the epoch-day the cooldown was armed for
    // (used to re-arm on the first foreground of a new calendar day).
    private val KEY_ADS_COOLDOWN_REMAINING = longPreferencesKey("ads_cooldown_remaining_secs")
    private val KEY_ADS_COOLDOWN_ARMED_DAY = longPreferencesKey("ads_cooldown_armed_day")
    private val KEY_WELCOME_SHOWN = booleanPreferencesKey("welcome_shown")
    private val KEY_NOTIFICATION_PROMPT_SHOWN = booleanPreferencesKey("notification_prompt_shown")
    private val KEY_TTS_ENABLED = booleanPreferencesKey("tts_enabled")
    private val KEY_TTS_RATE = stringPreferencesKey("tts_rate")
    private val KEY_TTS_PITCH = stringPreferencesKey("tts_pitch")
    private val KEY_TTS_VOICE_NAME = stringPreferencesKey("tts_voice_name")
    private val KEY_KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
    private val KEY_SHOW_PLAN_DEBUG = booleanPreferencesKey("show_plan_debug")
    // When ON: photo EXIF GPS gets reverse-geocoded to a human-readable
    // address ("10 Maple Drive, Oxford AB1 2CD") via Android Geocoder +
    // Nominatim HTTP fallback. When OFF (default): we keep the raw lat/lon
    // and skip the geocode call entirely, which removes a 0.5-15s network
    // dependency from the photo-attach critical path. OFF by default
    // because picker UX (snappy attach) is more valuable than pretty place
    // names, and the model can still call show_map / search using the raw
    // coordinates we DO have.
    private val KEY_REVERSE_GEOCODE_IMAGES = booleanPreferencesKey("reverse_geocode_images")
    private val KEY_SCREEN_DIM_AFTER_SECS = stringPreferencesKey("screen_dim_after_secs")
    private val KEY_SCREEN_DIM_BRIGHTNESS = stringPreferencesKey("screen_dim_brightness_pct")
    private val KEY_CONTEXT_WINDOW = stringPreferencesKey("context_window_tokens")
    private val KEY_IDLE_ANIMATIONS_ENABLED = booleanPreferencesKey("idle_animations_enabled")
    private val KEY_SEASON_MODE = stringPreferencesKey("season_mode")
    private val KEY_SEASON_SCENERY_ENABLED = booleanPreferencesKey("season_scenery_enabled")
    private val KEY_EVENT_MODE = stringPreferencesKey("event_mode")
    private val KEY_EVENT_COSTUME_ENABLED = booleanPreferencesKey("event_costume_enabled")
    // ---- Baby Assist (planner+worker mode) ----
    // plannerBackendId points at one of the saved backends (or null).
    // When plannerEnabled is true AND a backend is selected, messages
    // route through the planner FIRST, which drafts a plan and hands
    // off to the active backend (the "worker"). If reviewMode is on,
    // the planner does one more pass at the end to summarize.
    private val KEY_PLANNER_BACKEND_ID = stringPreferencesKey("planner_backend_id")
    private val KEY_PLANNER_ENABLED = booleanPreferencesKey("planner_enabled")
    private val KEY_PLANNER_REVIEW_MODE = booleanPreferencesKey("planner_review_mode")

    // ---- Backends ----

    suspend fun loadBackends(ctx: Context): List<LlmBackend> {
        val prefs = ctx.dataStore.data.first()
        val json = prefs[KEY_BACKENDS] ?: return emptyList()
        return try {
            // Parse leniently so we can migrate old records that had "baseUrl" instead of host/port
            val arr = JsonParser.parseString(json) as? JsonArray ?: return emptyList()
            arr.mapNotNull { element ->
                val obj = element.asJsonObject
                parseBackend(obj)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun parseBackend(obj: com.google.gson.JsonObject): LlmBackend? {
        return try {
            val id = obj.get("id")?.asString ?: return null
            val name = obj.get("name")?.asString ?: "Backend"
            val typeStr = obj.get("type")?.asString ?: "OLLAMA"
            val type = try { BackendType.valueOf(typeStr) } catch (_: Exception) { BackendType.OLLAMA }
            val apiKey = obj.get("apiKey")?.asString ?: ""
            val modelName = obj.get("modelName")?.asString ?: ""
            val maxOutputTokens = obj.get("maxOutputTokens")?.asInt ?: 0
            val imageModelName = obj.get("imageModelName")?.asString ?: ""
            // Absent on backends saved before video generation existed -
            // "" means "use the client's known-good default" (see
            // LlmBackend.videoModelName).
            val videoModelName = obj.get("videoModelName")?.asString ?: ""
            // Absent on backends saved before the effort picker existed.
            val reasoningEffort = obj.get("reasoningEffort")?.asString
                ?.takeIf { it in setOf("low", "medium", "high", "xhigh") } ?: "low"
            val thinking = obj.get("thinking")?.asString ?: ""
            val isActive = obj.get("isActive")?.asBoolean ?: false

            // New format
            if (obj.has("host")) {
                return LlmBackend(
                    id = id,
                    name = name,
                    type = type,
                    host = obj.get("host").asString,
                    port = obj.get("port")?.asInt ?: 0,
                    useHttps = obj.get("useHttps")?.asBoolean ?: false,
                    apiKey = apiKey,
                    modelName = modelName,
                    maxOutputTokens = maxOutputTokens,
                    imageModelName = imageModelName,
                    videoModelName = videoModelName,
                    reasoningEffort = reasoningEffort,
                    thinking = thinking,
                    isActive = isActive
                )
            }

            // Old format - migrate from "baseUrl"
            val baseUrl = obj.get("baseUrl")?.asString ?: return null
            val useHttps = baseUrl.startsWith("https://")
            val stripped = baseUrl.removePrefix("https://").removePrefix("http://").removeSuffix("/")
            val (host, portStr) = if (stripped.contains(":")) {
                val parts = stripped.split(":", limit = 2)
                parts[0] to parts[1]
            } else {
                stripped to ""
            }
            LlmBackend(
                id = id,
                name = name,
                type = type,
                host = host,
                port = portStr.toIntOrNull() ?: 0,
                useHttps = useHttps,
                apiKey = apiKey,
                modelName = modelName,
                maxOutputTokens = maxOutputTokens,
                imageModelName = imageModelName,
                videoModelName = videoModelName,
                reasoningEffort = reasoningEffort,
                thinking = thinking,
                isActive = isActive
            )
        } catch (e: Exception) {
            null
        }
    }

    suspend fun saveBackends(ctx: Context, backends: List<LlmBackend>) {
        ctx.dataStore.edit { it[KEY_BACKENDS] = gson.toJson(backends) }
    }

    suspend fun loadActiveBackendId(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_ACTIVE_BACKEND_ID]
    }

    suspend fun saveActiveBackendId(ctx: Context, id: String?) {
        ctx.dataStore.edit {
            if (id == null) it.remove(KEY_ACTIVE_BACKEND_ID)
            else it[KEY_ACTIVE_BACKEND_ID] = id
        }
    }

    // ---- Email accounts ----
    // Parallel to the LLM backend storage. EmailAccount is JSON-serialised
    // via Gson directly (simple data class, no migration logic needed
    // yet). Lenient parse: a single corrupt entry shouldn't wipe all the
    // user's saved accounts.

    suspend fun loadEmailAccounts(ctx: Context): List<baby.bot.app.email.EmailAccount> {
        val prefs = ctx.dataStore.data.first()
        val json = prefs[KEY_EMAIL_ACCOUNTS] ?: return emptyList()
        return try {
            val arr = JsonParser.parseString(json) as? JsonArray ?: return emptyList()
            arr.mapNotNull { element -> parseEmailAccount(element.asJsonObject) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun parseEmailAccount(obj: com.google.gson.JsonObject):
            baby.bot.app.email.EmailAccount? {
        return try {
            val id = obj.get("id")?.asString ?: return null
            val typeStr = obj.get("type")?.asString
                ?: baby.bot.app.email.EmailAccountType.SMTP.name
            val type = try {
                baby.bot.app.email.EmailAccountType.valueOf(typeStr)
            } catch (_: Exception) {
                baby.bot.app.email.EmailAccountType.SMTP
            }
            val tlsStr = obj.get("tlsMode")?.asString
                ?: baby.bot.app.email.TlsMode.AUTO.name
            val tls = try {
                baby.bot.app.email.TlsMode.valueOf(tlsStr)
            } catch (_: Exception) {
                baby.bot.app.email.TlsMode.AUTO
            }
            val imapTlsStr = obj.get("imapTlsMode")?.asString
                ?: baby.bot.app.email.TlsMode.AUTO.name
            val imapTls = try {
                baby.bot.app.email.TlsMode.valueOf(imapTlsStr)
            } catch (_: Exception) {
                baby.bot.app.email.TlsMode.AUTO
            }
            val policyStr = obj.get("replyPolicy")?.asString
                ?: baby.bot.app.email.ReplyPolicy.OFF.name
            val policy = try {
                baby.bot.app.email.ReplyPolicy.valueOf(policyStr)
            } catch (_: Exception) {
                baby.bot.app.email.ReplyPolicy.OFF
            }
            fun stringList(key: String): List<String> =
                (obj.get(key) as? JsonArray)
                    ?.mapNotNull { el -> try { el.asString } catch (_: Exception) { null } }
                    ?: emptyList()
            baby.bot.app.email.EmailAccount(
                id = id,
                name = obj.get("name")?.asString ?: "Email Account",
                type = type,
                smtpHost = obj.get("smtpHost")?.asString ?: "",
                smtpPort = obj.get("smtpPort")?.asInt ?: 587,
                tlsMode = tls,
                username = obj.get("username")?.asString ?: "",
                password = obj.get("password")?.asString ?: "",
                fromEmail = obj.get("fromEmail")?.asString ?: "",
                fromName = obj.get("fromName")?.asString ?: "",
                isActive = obj.get("isActive")?.asBoolean ?: false,
                imapHost = obj.get("imapHost")?.asString ?: "",
                imapPort = obj.get("imapPort")?.asInt ?: 993,
                imapTlsMode = imapTls,
                emailPrompt = obj.get("emailPrompt")?.asString ?: "",
                replyPolicy = policy,
                allowedSenders = stringList("allowedSenders"),
                autoSendSenders = stringList("autoSendSenders"),
                replyTemplate = obj.get("replyTemplate")?.asString ?: "",
                imapWatchEnabled = obj.get("imapWatchEnabled")?.asBoolean ?: true,
            )
        } catch (e: Exception) {
            null
        }
    }

    suspend fun saveEmailAccounts(
        ctx: Context,
        accounts: List<baby.bot.app.email.EmailAccount>,
    ) {
        ctx.dataStore.edit { it[KEY_EMAIL_ACCOUNTS] = gson.toJson(accounts) }
    }

    suspend fun loadActiveEmailAccountId(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_ACTIVE_EMAIL_ACCOUNT_ID]
    }

    suspend fun saveActiveEmailAccountId(ctx: Context, id: String?) {
        ctx.dataStore.edit {
            if (id == null) it.remove(KEY_ACTIVE_EMAIL_ACCOUNT_ID)
            else it[KEY_ACTIVE_EMAIL_ACCOUNT_ID] = id
        }
    }

    // ---- Baby Assist (planner) ----

    suspend fun loadPlannerBackendId(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_PLANNER_BACKEND_ID]
    }

    suspend fun savePlannerBackendId(ctx: Context, id: String?) {
        ctx.dataStore.edit {
            if (id == null) it.remove(KEY_PLANNER_BACKEND_ID)
            else it[KEY_PLANNER_BACKEND_ID] = id
        }
    }

    suspend fun loadPlannerEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_PLANNER_ENABLED] ?: false
    }

    suspend fun savePlannerEnabled(ctx: Context, enabled: Boolean) {
        ctx.dataStore.edit { it[KEY_PLANNER_ENABLED] = enabled }
    }

    suspend fun loadPlannerReviewMode(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_PLANNER_REVIEW_MODE] ?: false
    }

    suspend fun savePlannerReviewMode(ctx: Context, enabled: Boolean) {
        ctx.dataStore.edit { it[KEY_PLANNER_REVIEW_MODE] = enabled }
    }

    // ---- Conversations ----

    suspend fun loadConversations(ctx: Context): List<Conversation> {
        val prefs = ctx.dataStore.data.first()
        val json = prefs[KEY_CONVERSATIONS] ?: return emptyList()
        return try {
            val type = object : TypeToken<List<ConversationDto>>() {}.type
            val dtos: List<ConversationDto> = gson.fromJson(json, type) ?: emptyList()
            dtos.map { it.toDomain() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun saveConversations(ctx: Context, conversations: List<Conversation>) {
        val dtos = conversations.map { ConversationDto.from(it) }
        ctx.dataStore.edit { it[KEY_CONVERSATIONS] = gson.toJson(dtos) }
    }

    suspend fun loadActiveConversationId(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_ACTIVE_CONV_ID]
    }

    suspend fun saveActiveConversationId(ctx: Context, id: String?) {
        ctx.dataStore.edit {
            if (id == null) it.remove(KEY_ACTIVE_CONV_ID)
            else it[KEY_ACTIVE_CONV_ID] = id
        }
    }

    // ---- Preferences ----

    suspend fun loadAlwaysListen(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_ALWAYS_LISTEN] ?: false
    }

    suspend fun saveAlwaysListen(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_ALWAYS_LISTEN] = value }
    }

    /** STT language preference as BCP-47 tag (e.g. "en-GB", "ro-RO").
     *  Empty string = use system default locale. */
    suspend fun loadSttLanguageTag(ctx: Context): String {
        return ctx.dataStore.data.first()[KEY_STT_LANGUAGE] ?: ""
    }

    suspend fun saveSttLanguageTag(ctx: Context, tag: String) {
        ctx.dataStore.edit { it[KEY_STT_LANGUAGE] = tag }
    }

    /** Keep the screen on while the BabyBot UI is in the foreground. */
    suspend fun loadKeepScreenOn(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_KEEP_SCREEN_ON] ?: false
    }

    suspend fun saveKeepScreenOn(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_KEEP_SCREEN_ON] = value }
    }

    /** Reverse-geocode photo EXIF GPS to a human-readable place name when
     *  attaching images. OFF by default - the geocode involves a network
     *  round-trip to Nominatim (with no SLA) that can add 0.5-15s of
     *  perceived lag on photo attach. When OFF, photos with GPS still get
     *  their coords extracted and passed to the model; only the human-
     *  readable address resolution is skipped. */
    suspend fun loadReverseGeocodeImages(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_REVERSE_GEOCODE_IMAGES] ?: false
    }

    suspend fun saveReverseGeocodeImages(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_REVERSE_GEOCODE_IMAGES] = value }
    }

    /**
     * Debug toggle: surface the planner's step list in a small UI panel as
     * the model executes a multi-step task. Off by default (the planner is
     * intended as an invisible self-prompting aid for the model). Useful
     * when developing or diagnosing why a multi-step task stops early.
     */
    suspend fun loadShowPlanDebug(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_SHOW_PLAN_DEBUG] ?: false
    }

    suspend fun saveShowPlanDebug(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_SHOW_PLAN_DEBUG] = value }
    }

    /**
     * Seconds of inactivity (no touch events) before the screen dims to the
     * burn-in-protection brightness. Only applies when keep-screen-on is ON.
     * Default 60s. Snap points in UI: 10/30/60/120/300/600/1800.
     * Persisted as String for compatibility with the existing slider pattern.
     */
    suspend fun loadScreenDimAfterSecs(ctx: Context): Int {
        val raw = ctx.dataStore.data.first()[KEY_SCREEN_DIM_AFTER_SECS]
        val parsed = raw?.toIntOrNull() ?: return 60
        // Sanity bounds. Anything outside means we ignore the persisted value
        // (probably stale/garbage) and fall back to default.
        return if (parsed in 10..1800) parsed else 60
    }

    suspend fun saveScreenDimAfterSecs(ctx: Context, secs: Int) {
        ctx.dataStore.edit { it[KEY_SCREEN_DIM_AFTER_SECS] = secs.toString() }
    }

    /**
     * Brightness percentage to drop to when dimming kicks in.
     * Default 5% which is very dim but visible - good OLED burn-in protection.
     * Snap points in UI: 1/5/10/25/50.
     */
    suspend fun loadScreenDimBrightnessPct(ctx: Context): Int {
        val raw = ctx.dataStore.data.first()[KEY_SCREEN_DIM_BRIGHTNESS]
        val parsed = raw?.toIntOrNull() ?: return 5
        return if (parsed in 1..50) parsed else 5
    }

    suspend fun saveScreenDimBrightnessPct(ctx: Context, pct: Int) {
        ctx.dataStore.edit { it[KEY_SCREEN_DIM_BRIGHTNESS] = pct.toString() }
    }

    /**
     * Context window size sent to the LLM as `num_ctx`. Default 128000 (128k).
     *
     * NOTE: snap points in the Settings slider use 1000-base k (128000, 256000)
     * to keep the displayed labels clean and match how most model docs quote
     * context sizes. The loader default MUST match a snap point exactly,
     * otherwise the slider's "indexOfFirst { it >= currentTokens }" logic
     * jumps to the next snap up (e.g. 131072 visually displays as 256k while
     * actually running 131072 num_ctx until the user touches the slider).
     *
     * Rationale: Ollama ships with a num_ctx default of 4096 which is fine
     * for short chat but breaks BabyBot's planner architecture as soon as
     * a multi-step task runs. The planner injects hidden tool-call traces
     * (one per step) plus a structured screen dump (~1KB) after every tap
     * and type_text. A 5-step email send accumulates 8-12KB of system-role
     * traces.
     *
     * 64k worked for simple conversations but real-world testing showed
     * symptoms (apology spirals, model not routing get_current_location
     * before web search) consistently disappear at 128k+. The system
     * prompt + tool schemas alone are ~3-4k tokens; multi-tool flows
     * accumulate fast; the model needs headroom to keep instructions in
     * its attention window across the whole turn.
     *
     * 128k gives that headroom on any modern local model (Llama 3.1+,
     * Gemma 2/3+, Qwen 2.5+, GLM 4+ all support 128k natively). Users on
     * smaller-context models can drop this in Settings; users on big-
     * context hardware can crank to 256k.
     *
     * Stored as String so the slider UI doesn't lose precision and so
     * users can't paste rubbish like 99999999 that would OOM the device.
     * Upper bound 262144 (256k) covers Ollama's max for big-context models
     * (Llama 4, GLM 4.7, Qwen long-context).
     */
    suspend fun loadContextWindowTokens(ctx: Context): Int {
        val raw = ctx.dataStore.data.first()[KEY_CONTEXT_WINDOW]
        val parsed = raw?.toIntOrNull() ?: return 128000
        // Sanity: 1k-256k bounds. Anything outside means we ignore the
        // persisted value (probably stale/garbage) and fall back to default.
        return if (parsed in 1024..262144) parsed else 128000
    }

    suspend fun saveContextWindowTokens(ctx: Context, tokens: Int) {
        ctx.dataStore.edit { it[KEY_CONTEXT_WINDOW] = tokens.toString() }
    }

    /**
     * Whether the automatic idle-scene takeover is allowed to run after the
     * bot has been idle for a stretch (rabbit chase / ice cream / beach /
     * etc). Manual scene triggers (typing "good night", "play a game") still
     * fire regardless — this flag only controls the *automatic* path.
     *
     * Default OFF so a fresh install behaves predictably; users opt in via
     * Settings → Personality.
     */
    suspend fun loadIdleAnimationsEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_IDLE_ANIMATIONS_ENABLED] ?: false
    }

    suspend fun saveIdleAnimationsEnabled(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_IDLE_ANIMATIONS_ENABLED] = value }
    }

    /**
     * Season override for the main-screen scenery — see [baby.bot.app.model.SeasonMode].
     * Stored as the enum's `name` string. Null/missing falls through to
     * SeasonMode.AUTO_LOCATION via SeasonMode.parse().
     */
    suspend fun loadSeasonMode(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_SEASON_MODE]
    }

    suspend fun saveSeasonMode(ctx: Context, name: String) {
        ctx.dataStore.edit { it[KEY_SEASON_MODE] = name }
    }

    /**
     * Master toggle for the whole season scenery system. ON = backdrop +
     * foreground render around the bot. OFF = plain black background, no
     * scenery at all. Independent from the season mode (so toggling OFF
     * then ON returns to whichever season the resolver last picked).
     * Default OFF - the animated scenery redraws continuously, which
     * costs real battery on always-on screens (and OLED burn-in risk).
     * Users who want the eye candy opt in via Settings.
     */
    suspend fun loadSeasonSceneryEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_SEASON_SCENERY_ENABLED] ?: false
    }

    suspend fun saveSeasonSceneryEnabled(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_SEASON_SCENERY_ENABLED] = value }
    }

    /**
     * Holiday-event override for the main-screen scenery — see
     * [baby.bot.app.model.EventMode]. Null/garbage → EventMode.AUTO.
     */
    suspend fun loadEventMode(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_EVENT_MODE]
    }

    suspend fun saveEventMode(ctx: Context, name: String) {
        ctx.dataStore.edit { it[KEY_EVENT_MODE] = name }
    }

    /** Whether BabyBot wears the matching little costume during an event. Default ON. */
    suspend fun loadEventCostumeEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_EVENT_COSTUME_ENABLED] ?: true
    }

    suspend fun saveEventCostumeEnabled(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_EVENT_COSTUME_ENABLED] = value }
    }

    // ---- Memories ----

    suspend fun loadMemories(ctx: Context): List<UserMemory> {
        val prefs = ctx.dataStore.data.first()
        val json = prefs[KEY_MEMORIES] ?: return emptyList()
        return try {
            val type = object : TypeToken<List<MemoryDto>>() {}.type
            val dtos: List<MemoryDto> = gson.fromJson(json, type) ?: emptyList()
            dtos.map { it.toDomain() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun saveMemories(ctx: Context, memories: List<UserMemory>) {
        val dtos = memories.map { MemoryDto.from(it) }
        ctx.dataStore.edit { it[KEY_MEMORIES] = gson.toJson(dtos) }
    }

    suspend fun loadMemoryEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_MEMORY_ENABLED] ?: true
    }

    suspend fun saveMemoryEnabled(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_MEMORY_ENABLED] = value }
    }

    // ---- Image memory (Subjects with multiple Photos) ----
    //
    // Subjects + photos metadata only; image bytes live on disk under
    // filesDir/image_memories/<category>/<subject_id>/<photo_id>.jpg.
    // See ImageMemoryManager for details.

    suspend fun loadImageSubjects(ctx: Context): List<baby.bot.app.model.ImageSubject> {
        val prefs = ctx.dataStore.data.first()
        val json = prefs[KEY_IMAGE_SUBJECTS] ?: return emptyList()
        return try {
            val type = object : TypeToken<List<ImageSubjectDto>>() {}.type
            val dtos: List<ImageSubjectDto> = gson.fromJson(json, type) ?: emptyList()
            dtos.map { it.toDomain() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun saveImageSubjects(
        ctx: Context,
        subjects: List<baby.bot.app.model.ImageSubject>
    ) {
        val dtos = subjects.map { ImageSubjectDto.from(it) }
        ctx.dataStore.edit { it[KEY_IMAGE_SUBJECTS] = gson.toJson(dtos) }
    }

    /**
     * Wire DTO for an image subject. Stores category as the folderName
     * string (e.g. "pet") rather than the enum ordinal so renaming or
     * reordering enum values doesn't silently break old data.
     */
    private data class ImageSubjectDto(
        val id: String,
        val name: String,
        val category: String,
        val description: String,
        val photos: List<SavedPhotoDto>,
        val createdMs: Long
    ) {
        fun toDomain() = baby.bot.app.model.ImageSubject(
            id = id,
            name = name,
            category = baby.bot.app.model.ImageCategory.fromString(category),
            description = description,
            photos = photos.map { it.toDomain() },
            createdMs = createdMs
        )

        companion object {
            fun from(s: baby.bot.app.model.ImageSubject) = ImageSubjectDto(
                id = s.id,
                name = s.name,
                category = s.category.folderName,
                description = s.description,
                photos = s.photos.map { SavedPhotoDto.from(it) },
                createdMs = s.createdMs
            )
        }
    }

    private data class SavedPhotoDto(
        val id: String,
        val phash: Long,
        val filename: String,
        val createdMs: Long,
        // Per-photo description. Added in the second iteration of the
        // image-memory feature. Old JSON without this field deserializes
        // with description = "" (Gson default for missing String fields),
        // which is the correct legacy value - older photos just have no
        // per-photo caption.
        val description: String = ""
    ) {
        fun toDomain() = baby.bot.app.model.SavedPhoto(
            id = id, phash = phash, filename = filename, createdMs = createdMs,
            description = description
        )

        companion object {
            fun from(p: baby.bot.app.model.SavedPhoto) = SavedPhotoDto(
                id = p.id, phash = p.phash, filename = p.filename,
                createdMs = p.createdMs, description = p.description
            )
        }
    }

    // ---- App theme ----

    /**
     * Theme persistence v2.
     *
     * v1 stored an enum-name string. v2 stores raw ARGB values + a
     * label, so user-picked custom colours survive preset-list changes
     * between app updates. The legacy KEY_THEME_MODE is left in place
     * but unread; if v2 keys are absent, [loadThemeChoice] returns null
     * and Theme.kt falls back to the default.
     */
    data class SavedThemeChoice(
        val accentArgb: Int,
        val accentDimArgb: Int,
        val isPreset: Boolean,
        val label: String?
    )

    suspend fun loadThemeChoice(ctx: Context): SavedThemeChoice? {
        val prefs = ctx.dataStore.data.first()
        val accent = prefs[KEY_THEME_ACCENT_ARGB] ?: return null
        val dim = prefs[KEY_THEME_DIM_ARGB] ?: return null
        val isPreset = prefs[KEY_THEME_IS_PRESET] ?: true
        val label = prefs[KEY_THEME_LABEL]
        return SavedThemeChoice(
            accentArgb = accent,
            accentDimArgb = dim,
            isPreset = isPreset,
            label = label
        )
    }

    suspend fun saveThemeChoice(
        ctx: Context,
        accentArgb: Int,
        accentDimArgb: Int,
        isPreset: Boolean,
        presetLabel: String?
    ) {
        ctx.dataStore.edit { prefs ->
            prefs[KEY_THEME_ACCENT_ARGB] = accentArgb
            prefs[KEY_THEME_DIM_ARGB] = accentDimArgb
            prefs[KEY_THEME_IS_PRESET] = isPreset
            if (presetLabel != null) {
                prefs[KEY_THEME_LABEL] = presetLabel
            } else {
                prefs.remove(KEY_THEME_LABEL)
            }
        }
    }

    // ---- Ollama lifecycle ----

    suspend fun loadOllamaUnloadOnSwitch(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_OLLAMA_UNLOAD_ON_SWITCH] ?: true
    }

    suspend fun saveOllamaUnloadOnSwitch(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_OLLAMA_UNLOAD_ON_SWITCH] = value }
    }

    suspend fun loadOllamaIdleUnload(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_OLLAMA_IDLE_UNLOAD] ?: true
    }

    suspend fun saveOllamaIdleUnload(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_OLLAMA_IDLE_UNLOAD] = value }
    }

    suspend fun loadOllamaIdleMinutes(ctx: Context): Int {
        return ctx.dataStore.data.first()[KEY_OLLAMA_IDLE_MINUTES]?.toIntOrNull() ?: 10
    }

    suspend fun saveOllamaIdleMinutes(ctx: Context, value: Int) {
        ctx.dataStore.edit { it[KEY_OLLAMA_IDLE_MINUTES] = value.toString() }
    }

    // ---- Ads ----

    suspend fun loadAdsEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_ADS_ENABLED] ?: true
    }

    suspend fun saveAdsEnabled(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_ADS_ENABLED] = value }
    }

    // Daily forced-ads cooldown persistence. Remaining is seconds of foreground
    // time still owed; -1 means "never armed" so the manager arms it fresh on
    // first run. armedDay is the epoch-day the current cooldown belongs to.

    suspend fun loadAdsCooldownRemaining(ctx: Context): Long {
        return ctx.dataStore.data.first()[KEY_ADS_COOLDOWN_REMAINING] ?: -1L
    }

    suspend fun saveAdsCooldownRemaining(ctx: Context, secs: Long) {
        ctx.dataStore.edit { it[KEY_ADS_COOLDOWN_REMAINING] = secs }
    }

    suspend fun loadAdsCooldownArmedDay(ctx: Context): Long {
        return ctx.dataStore.data.first()[KEY_ADS_COOLDOWN_ARMED_DAY] ?: -1L
    }

    suspend fun saveAdsCooldownArmedDay(ctx: Context, epochDay: Long) {
        ctx.dataStore.edit { it[KEY_ADS_COOLDOWN_ARMED_DAY] = epochDay }
    }

    // ---- First-launch welcome flag ----

    suspend fun loadWelcomeShown(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_WELCOME_SHOWN] ?: false
    }

    suspend fun saveWelcomeShown(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_WELCOME_SHOWN] = value }
    }

    /**
     * One-shot flag for the post-welcome POST_NOTIFICATIONS prompt.
     * Set true after we've asked the user (regardless of their answer)
     * so we don't pester them every launch. New users get asked via the
     * welcome screen batch instead - this is purely for users who
     * passed the welcome screen before the foreground service existed.
     */
    suspend fun loadNotificationPromptShown(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_NOTIFICATION_PROMPT_SHOWN] ?: false
    }

    suspend fun saveNotificationPromptShown(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_NOTIFICATION_PROMPT_SHOWN] = value }
    }

    // ---- TTS ----

    suspend fun loadTtsEnabled(ctx: Context): Boolean {
        return ctx.dataStore.data.first()[KEY_TTS_ENABLED] ?: false
    }

    suspend fun saveTtsEnabled(ctx: Context, value: Boolean) {
        ctx.dataStore.edit { it[KEY_TTS_ENABLED] = value }
    }

    suspend fun loadTtsRate(ctx: Context): Float {
        return ctx.dataStore.data.first()[KEY_TTS_RATE]?.toFloatOrNull() ?: 1.0f
    }

    suspend fun saveTtsRate(ctx: Context, value: Float) {
        ctx.dataStore.edit { it[KEY_TTS_RATE] = value.toString() }
    }

    suspend fun loadTtsPitch(ctx: Context): Float {
        return ctx.dataStore.data.first()[KEY_TTS_PITCH]?.toFloatOrNull() ?: 1.0f
    }

    suspend fun saveTtsPitch(ctx: Context, value: Float) {
        ctx.dataStore.edit { it[KEY_TTS_PITCH] = value.toString() }
    }

    suspend fun loadTtsVoiceName(ctx: Context): String? {
        return ctx.dataStore.data.first()[KEY_TTS_VOICE_NAME]
    }

    suspend fun saveTtsVoiceName(ctx: Context, value: String) {
        ctx.dataStore.edit { it[KEY_TTS_VOICE_NAME] = value }
    }
}

private data class ConversationDto(
    val id: String,
    val title: String,
    val messages: List<MessageDto>,
    val createdAt: Long,
    val updatedAt: Long
) {
    fun toDomain() = Conversation(
        id = id,
        title = title,
        messages = messages.map { it.toDomain() },
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    companion object {
        fun from(c: Conversation) = ConversationDto(
            id = c.id,
            title = c.title,
            messages = c.messages.map { MessageDto.from(it) },
            createdAt = c.createdAt,
            updatedAt = c.updatedAt
        )
    }
}

private data class MessageDto(
    val id: Long,
    val role: String,
    val content: String,
    val timestamp: Long,
    val images: List<String>? = null,
    // Generated-video file paths (generate_video tool). Nullable +
    // default-empty on read for backward-compat with conversations
    // saved before the field existed - same convention as every other
    // field added to this DTO after v1.
    val videos: List<String>? = null,
    val isToolBubble: Boolean? = null,
    // Hidden-from-chat flag (planner internals). Without this field on the
    // DTO, restored messages lose the flag and start showing in chat after
    // a process restart - exactly the leak the in-memory filter was meant
    // to prevent. Nullable + default-false on read keeps backward-compat
    // with old saved conversations from before this field existed.
    val isHiddenFromChat: Boolean? = null,
    // Provenance caption under images (display only). Nullable for
    // backward-compat with chats saved before the field existed.
    val imageCaption: String? = null,
    // Living drawing scene (draw_living). Nullable for the same reason.
    val livingScene: String? = null
) {
    fun toDomain() = ChatMessage(
        id = id,
        role = when (role) {
            "USER" -> MessageRole.USER
            "SYSTEM" -> MessageRole.SYSTEM
            else -> MessageRole.ASSISTANT
        },
        content = content,
        timestamp = timestamp,
        images = images ?: emptyList(),
        videos = videos ?: emptyList(),
        isToolBubble = isToolBubble ?: false,
        isHiddenFromChat = isHiddenFromChat ?: false,
        imageCaption = imageCaption,
        livingScene = livingScene,
        // never send the model an empty assistant message for a drawing
        llmContentOverride = if (livingScene != null) "[A living drawing was shown to the user here.]" else null
    )

    companion object {
        fun from(m: ChatMessage) = MessageDto(
            id = m.id,
            role = m.role.name,
            content = m.content,
            timestamp = m.timestamp,
            images = m.images.ifEmpty { null },
            videos = m.videos.ifEmpty { null },
            isToolBubble = if (m.isToolBubble) true else null,
            isHiddenFromChat = if (m.isHiddenFromChat) true else null,
            imageCaption = m.imageCaption,
            livingScene = m.livingScene
        )
    }
}

private data class MemoryDto(
    val id: String,
    val content: String,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long,
    val sourceConversationId: String?,
    val pinned: Boolean
) {
    fun toDomain() = UserMemory(
        id = id,
        content = content,
        category = try { MemoryCategory.valueOf(category) } catch (_: Exception) { MemoryCategory.FACT },
        createdAt = createdAt,
        updatedAt = updatedAt,
        sourceConversationId = sourceConversationId,
        pinned = pinned
    )

    companion object {
        fun from(m: UserMemory) = MemoryDto(
            id = m.id,
            content = m.content,
            category = m.category.name,
            createdAt = m.createdAt,
            updatedAt = m.updatedAt,
            sourceConversationId = m.sourceConversationId,
            pinned = m.pinned
        )
    }
}
