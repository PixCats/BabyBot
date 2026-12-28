package baby.bot.app.managers

import android.content.Context
import baby.bot.app.model.BackendType
import baby.bot.app.model.LlmBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Keeps Ollama's VRAM tidy:
 *  - on model switch: unloads the previously-loaded model so two aren't stacked
 *  - on idle: after N minutes without activity, unload the current model
 *
 * These only apply to OLLAMA backends. For other providers this is a no-op.
 */
object OllamaLifecycleManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var idleJob: Job? = null
    private var lastLoaded: Pair<LlmBackend, String>? = null   // backend + modelName

    // ---- Settings ----
    private val _unloadOnSwitch = MutableStateFlow(true)
    val unloadOnSwitch: StateFlow<Boolean> = _unloadOnSwitch.asStateFlow()

    private val _idleUnloadEnabled = MutableStateFlow(true)
    val idleUnloadEnabled: StateFlow<Boolean> = _idleUnloadEnabled.asStateFlow()

    private val _idleMinutes = MutableStateFlow(10)
    val idleMinutes: StateFlow<Int> = _idleMinutes.asStateFlow()

    private var initialised = false

    fun init(ctx: Context) {
        if (initialised) return
        initialised = true
        val appCtx = ctx.applicationContext
        scope.launch {
            _unloadOnSwitch.value = PersistenceManager.loadOllamaUnloadOnSwitch(appCtx)
            _idleUnloadEnabled.value = PersistenceManager.loadOllamaIdleUnload(appCtx)
            _idleMinutes.value = PersistenceManager.loadOllamaIdleMinutes(appCtx)
        }
        // Watch the active backend flow to keep lastLoaded in sync. Without
        // this, a fresh app launch with an Ollama backend already selected
        // means lastLoaded stays null until the user manually switches
        // backends - and "Unload now" returns "Nothing loaded" silently.
        scope.launch {
            StateManager.activeBackend.collect { backend ->
                lastLoaded = if (backend != null && backend.type == BackendType.OLLAMA) {
                    backend to backend.modelName
                } else null
            }
        }
    }

    fun setUnloadOnSwitch(ctx: Context, value: Boolean) {
        _unloadOnSwitch.value = value
        scope.launch { PersistenceManager.saveOllamaUnloadOnSwitch(ctx.applicationContext, value) }
    }

    fun setIdleUnloadEnabled(ctx: Context, value: Boolean) {
        _idleUnloadEnabled.value = value
        scope.launch { PersistenceManager.saveOllamaIdleUnload(ctx.applicationContext, value) }
        if (!value) idleJob?.cancel()
    }

    fun setIdleMinutes(ctx: Context, mins: Int) {
        val clamped = mins.coerceIn(1, 180)
        _idleMinutes.value = clamped
        scope.launch { PersistenceManager.saveOllamaIdleMinutes(ctx.applicationContext, clamped) }
    }

    // ---- Core logic ----

    /**
     * Call this when the user changes the active backend/model.
     * Unloads the previous Ollama model if it's different from the new one.
     */
    fun onBackendChanged(oldBackend: LlmBackend?, newBackend: LlmBackend) {
        val oldCache = lastLoaded
        lastLoaded = if (newBackend.type == BackendType.OLLAMA) {
            newBackend to newBackend.modelName
        } else null

        if (!_unloadOnSwitch.value) return
        if (oldCache == null) return

        val (oldBE, oldModel) = oldCache
        if (oldBE.type != BackendType.OLLAMA) return
        // Same model on same host - nothing to unload
        if (oldBE.host == newBackend.host
            && oldBE.port == newBackend.port
            && oldModel == newBackend.modelName
            && newBackend.type == BackendType.OLLAMA) return

        scope.launch {
            OllamaClient.unloadModel(oldBE, oldModel)
        }
    }

    /**
     * Call whenever the user sends a message or gets a response.
     * Resets the idle timer so the model stays loaded while being actively used.
     */
    fun markActivity() {
        idleJob?.cancel()

        if (!_idleUnloadEnabled.value) return
        val snapshot = lastLoaded ?: return

        idleJob = scope.launch {
            delay(_idleMinutes.value * 60_000L)
            val (be, model) = snapshot
            OllamaClient.unloadModel(be, model)
            // After idle unload, next message will auto-reload the model
        }
    }

    /**
     * Manual unload trigger for settings button.
     */
    suspend fun unloadNow(): Result<Unit> {
        val (be, model) = lastLoaded ?: return Result.failure(Exception("Nothing loaded"))
        return OllamaClient.unloadModel(be, model)
    }
}
