package baby.bot.app.email

import android.content.Context
import android.util.Log
import baby.bot.app.managers.PersistenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * In-memory + persisted store of configured email accounts.
 *
 * Mirrors the LLM-backends pattern in
 * [baby.bot.app.managers.StateManager] but lives in its own object
 * so the email feature is self-contained - someone can read all the
 * email code in one package without untangling it from the much
 * larger StateManager.
 *
 * # Lifecycle
 *
 * Call [init] once at app startup (BabyBotApplication or
 * StateManager.init). Subsequent calls are no-ops. The accounts
 * StateFlow starts empty and populates after the IO load completes -
 * UI should react to the flow rather than reading once at composition.
 *
 * # Storage
 *
 * Backed by DataStore via PersistenceManager. Account passwords are
 * stored alongside other fields in the encrypted prefs file (same
 * protection as API keys today). For higher-security setups we'd
 * move passwords to Android Keystore, but for the closed beta v1 the
 * existing DataStore protection matches the rest of the app.
 */
object EmailAccountManager {

    private const val TAG = "EmailAccountManager"

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var initialized = false
    private var appCtx: Context? = null

    private val _accounts = MutableStateFlow<List<EmailAccount>>(emptyList())
    val accounts: StateFlow<List<EmailAccount>> = _accounts.asStateFlow()

    private val _activeAccountId = MutableStateFlow<String?>(null)
    val activeAccountId: StateFlow<String?> = _activeAccountId.asStateFlow()

    /**
     * Load persisted accounts. Idempotent. Safe to call multiple times.
     */
    fun init(ctx: Context) {
        if (initialized) return
        initialized = true
        appCtx = ctx.applicationContext
        ioScope.launch {
            try {
                val accounts = PersistenceManager.loadEmailAccounts(ctx.applicationContext)
                val activeId = PersistenceManager.loadActiveEmailAccountId(ctx.applicationContext)
                _accounts.value = accounts
                _activeAccountId.value = activeId
                Log.d(TAG, "init: loaded ${accounts.size} email account(s), activeId=$activeId")
                // Resume inbox watching across app restarts. Without
                // this, the IDLE service only ever started on account
                // SAVE - so every app relaunch silently disabled
                // autonomy until the user re-saved the account.
                EmailWatchService.ensureRunning(ctx.applicationContext)
            } catch (e: Throwable) {
                Log.w(TAG, "init: failed to load email accounts: ${e.message}")
            }
        }
    }

    /**
     * Get the account currently selected as the default sender, or null
     * if no accounts are configured / none marked active.
     */
    fun getActive(): EmailAccount? {
        val id = _activeAccountId.value
        return _accounts.value.firstOrNull { it.id == id }
            ?: _accounts.value.firstOrNull()  // graceful fallback
    }

    /**
     * Exact id lookup with NO fallback. The autonomy engine uses this -
     * falling back to "some other account" when an id is stale would
     * mean replying from the wrong address, which is worse than
     * failing silently.
     */
    fun getById(id: String): EmailAccount? =
        _accounts.value.firstOrNull { it.id == id }

    /**
     * Look up an account by its user-facing name (case-insensitive). Used
     * by the send_email tool when the model passes account_name to
     * override the default account.
     */
    fun getByName(name: String): EmailAccount? {
        val needle = name.trim().lowercase()
        return _accounts.value.firstOrNull { it.name.trim().lowercase() == needle }
    }

    /**
     * Create a fresh account ID. UUID-based for stability across edits.
     */
    fun newAccountId(): String = UUID.randomUUID().toString()

    /**
     * Add a new account or update an existing one (matched by id).
     * Persists asynchronously. The in-memory state updates immediately
     * so the UI re-renders without waiting for the IO write.
     */
    fun addOrUpdate(ctx: Context, account: EmailAccount) {
        val existing = _accounts.value.any { it.id == account.id }
        val updated = if (existing) {
            _accounts.value.map { if (it.id == account.id) account else it }
        } else {
            _accounts.value + account
        }
        _accounts.value = updated
        persist(ctx, updated)
        // Autonomy lifecycle: saving an account may have enabled or
        // disabled inbox watching - reconcile the watch service.
        EmailWatchService.ensureRunning(ctx)
    }

    /**
     * Delete an account by id. If it was the active account, the active
     * pointer is cleared (caller can set a new one or leave it empty).
     */
    fun delete(ctx: Context, id: String) {
        val remaining = _accounts.value.filter { it.id != id }
        _accounts.value = remaining
        if (_activeAccountId.value == id) {
            _activeAccountId.value = null
            persistActiveId(ctx, null)
        }
        persist(ctx, remaining)
        EmailWatchService.ensureRunning(ctx)
    }

    /**
     * Mark an account as active. The previously-active account is
     * not modified beyond the id pointer (we don't toggle isActive
     * on the data class because the source of truth is activeAccountId).
     */
    fun setActive(ctx: Context, id: String) {
        _activeAccountId.value = id
        persistActiveId(ctx, id)
    }

    private fun persist(ctx: Context, accounts: List<EmailAccount>) {
        val app = ctx.applicationContext
        ioScope.launch {
            try {
                PersistenceManager.saveEmailAccounts(app, accounts)
            } catch (e: Throwable) {
                Log.w(TAG, "persist: failed to save accounts: ${e.message}")
            }
        }
    }

    private fun persistActiveId(ctx: Context, id: String?) {
        val app = ctx.applicationContext
        ioScope.launch {
            try {
                PersistenceManager.saveActiveEmailAccountId(app, id)
            } catch (e: Throwable) {
                Log.w(TAG, "persistActiveId: failed: ${e.message}")
            }
        }
    }
}
