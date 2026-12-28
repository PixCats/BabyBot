package baby.bot.app.managers

import android.content.Context
import android.os.Build
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import baby.bot.draw.assets.AssetEnv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// ============================================================
// "Image creation" setting (Settings > Image creation):
//   AUTO          draw tools + generate_image (when the ACTIVE backend can)
//   ON_DEVICE     only the BabyDraw tools - generate_image is hidden
//   BACKEND_ONLY  only generate_image - the BabyDraw tools are hidden
// Stored in the app's existing DataStore (PersistenceManager.dataStore).
// BabyDraw itself needs Android 13+ (API 33); below that it never shows.
//
// Free online 3D assets (on by default): HDRI skies, photo textures and
// glTF models from Poly Haven (CC0) plus real-world terrain (AWS terrain
// tiles), downloaded the first time a scene asks for them and cached.
// Extra CC0 packs (Quaternius, Kenney, ...) can be added as manifest URLs.
// ambientCG textures need nothing; Sketchfab (CC0 models) and the
// Smithsonian need the user's own free key, typed in here (never sent through
// the chat, so it doesn't reach the model's provider).
// ============================================================

enum class ImageCreationMode(val label: String, val sub: String) {
    AUTO("Auto", "On-device drawing and the active backend's image generation"),
    ON_DEVICE("On-device only", "BabyDraw on the phone - never calls an image API"),
    BACKEND_ONLY("Image backend only", "Only the active backend's image generation")
}

object DrawSettings {

    private val KEY = stringPreferencesKey("image_creation_mode")
    private val KEY_LOOK = booleanPreferencesKey("draw_code_look")
    private val _look = MutableStateFlow(true)
    /** draw_code: the model gets to see its own drawing once and may repair it. */
    val lookAtDrawing: StateFlow<Boolean> = _look.asStateFlow()
    private val KEY_ASSETS = booleanPreferencesKey("babydraw_assets_online")
    private val KEY_PACKS = stringPreferencesKey("babydraw_asset_packs")
    private val KEY_SOURCE_KEYS = stringPreferencesKey("babydraw_source_keys")
    // source -> key ("sketchfab", "smithsonian"), stored as "source=key" lines
    private val _keys = MutableStateFlow<Map<String, String>>(emptyMap())
    val sourceKeys: StateFlow<Map<String, String>> = _keys.asStateFlow()
    private val _assets = MutableStateFlow(true)
    val assetsOnline: StateFlow<Boolean> = _assets.asStateFlow()
    private val _packs = MutableStateFlow("")
    val packUrls: StateFlow<String> = _packs.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _mode = MutableStateFlow(ImageCreationMode.AUTO)
    val mode: StateFlow<ImageCreationMode> = _mode.asStateFlow()

    // BabyDraw uses RuntimeShader / RenderNode APIs from Android 13
    val babyDrawSupported: Boolean get() = Build.VERSION.SDK_INT >= 33

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch {
            try {
                val prefs = PersistenceManager.dataStore(app).data.first()
                val v = prefs[KEY]
                _mode.value = ImageCreationMode.values().firstOrNull { it.name == v } ?: ImageCreationMode.AUTO
                _assets.value = prefs[KEY_ASSETS] ?: true
                _look.value = prefs[KEY_LOOK] ?: true
                _packs.value = prefs[KEY_PACKS] ?: ""
                _keys.value = parseKeys(prefs[KEY_SOURCE_KEYS] ?: "")
                applyAssets()
            } catch (_: Exception) {}
        }
    }

    fun set(ctx: Context, m: ImageCreationMode) {
        _mode.value = m
        val app = ctx.applicationContext
        scope.launch {
            try { PersistenceManager.dataStore(app).edit { it[KEY] = m.name } } catch (_: Exception) {}
        }
    }

    fun setAssetsOnline(ctx: Context, on: Boolean) {
        _assets.value = on
        applyAssets()
        val app = ctx.applicationContext
        scope.launch { try { PersistenceManager.dataStore(app).edit { it[KEY_ASSETS] = on } } catch (_: Exception) {} }
    }

    fun setLookAtDrawing(ctx: Context, on: Boolean) {
        _look.value = on
        val app = ctx.applicationContext
        scope.launch { try { PersistenceManager.dataStore(app).edit { it[KEY_LOOK] = on } } catch (_: Exception) {} }
    }

    fun setPackUrls(ctx: Context, text: String) {
        _packs.value = text
        applyAssets()
        val app = ctx.applicationContext
        scope.launch { try { PersistenceManager.dataStore(app).edit { it[KEY_PACKS] = text } } catch (_: Exception) {} }
    }

    fun setSourceKey(ctx: Context, source: String, key: String) {
        val m = _keys.value.toMutableMap()
        if (key.isBlank()) m.remove(source) else m[source] = key.trim()
        _keys.value = m
        applyAssets()
        val text = m.entries.joinToString("\n") { "${it.key}=${it.value}" }
        val app = ctx.applicationContext
        scope.launch { try { PersistenceManager.dataStore(app).edit { it[KEY_SOURCE_KEYS] = text } } catch (_: Exception) {} }
    }

    private fun parseKeys(text: String): Map<String, String> = text.lines().mapNotNull { l ->
        val k = l.substringBefore('=', "").trim(); val v = l.substringAfter('=', "").trim()
        if (k.isEmpty() || v.isEmpty()) null else k to v
    }.toMap()

    // https manifest URLs, one per line
    fun parsePacks(text: String): List<String> = text.split('\n', ',', ' ').map { it.trim() }.filter { it.startsWith("https://") }.distinct().take(12)

    private fun applyAssets() {
        AssetEnv.enabled = _assets.value
        AssetEnv.packUrls = parsePacks(_packs.value)
        AssetEnv.sourceKeys = _keys.value
    }

    fun drawAllowed(): Boolean = babyDrawSupported && _mode.value != ImageCreationMode.BACKEND_ONLY
    // living drawings only need OpenGL ES 3, so no Android 13 check
    fun livingAllowed(): Boolean = _mode.value != ImageCreationMode.BACKEND_ONLY
    fun generateAllowed(): Boolean = _mode.value != ImageCreationMode.ON_DEVICE
}
