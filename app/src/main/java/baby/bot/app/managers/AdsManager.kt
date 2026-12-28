package baby.bot.app.managers

import android.content.Context
import com.google.android.gms.ads.MobileAds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.TimeZone

/**
 * Manages AdMob SDK initialisation and the user's ads-enabled preference.
 *
 * DAILY FORCED-ADS COOLDOWN:
 * Each calendar day the user must "serve" DAILY_COOLDOWN_SECS (1h) of
 * FOREGROUND app time with ads ON before they're allowed to switch ads off.
 * - While remaining > 0: ads are forced ON and the drawer toggle is locked.
 *   The countdown ticks down ONLY while the app is in the foreground
 *   (onAppForegrounded -> startTicker). Backgrounding stops the ticker so the
 *   value FREEZES; next foreground resumes from the frozen value. The value is
 *   persisted every tick so it survives process death.
 * - When remaining hits 0: the toggle UNLOCKS. The user may turn ads off (or
 *   leave them on) for the rest of the day.
 * - On the first foreground of a NEW calendar day: the cooldown re-arms
 *   (remaining = 1h), ads force back ON, toggle re-locks. No background alarms;
 *   the re-arm is checked lazily whenever the app is foregrounded.
 */
object AdsManager {

    // One hour of foreground time owed per day.
    private const val DAILY_COOLDOWN_SECS = 3600L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Whether ads are currently showing.
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    // Seconds of foreground time still owed today before ads may be disabled.
    // 0 == cooldown served (toggle unlocked).
    private val _remainingCooldownSecs = MutableStateFlow(DAILY_COOLDOWN_SECS)
    val remainingCooldownSecs: StateFlow<Long> = _remainingCooldownSecs.asStateFlow()

    // Convenience: true only when the user is allowed to switch ads OFF.
    private val _canToggleOff = MutableStateFlow(false)
    val canToggleOff: StateFlow<Boolean> = _canToggleOff.asStateFlow()

    private var initialised = false

    // Epoch-day the current cooldown was armed for. -1 == not loaded yet.
    @Volatile private var armedDay: Long = -1L

    // The foreground ticker job. Non-null while the app is foregrounded AND
    // the cooldown is still running.
    @Volatile private var tickerJob: Job? = null

    // Local calendar day as an epoch-day number. Computed from wall-clock
    // millis shifted by the device's current UTC offset, so the day rolls over
    // at LOCAL midnight. Avoids java.time (no desugaring dependency) and
    // matches the app's existing System.currentTimeMillis() convention.
    private fun todayEpochDay(): Long {
        val nowMs = System.currentTimeMillis()
        val offsetMs = TimeZone.getDefault().getOffset(nowMs).toLong()
        return (nowMs + offsetMs) / 86_400_000L
    }

    fun init(ctx: Context) {
        if (initialised) return
        initialised = true
        val appCtx = ctx.applicationContext

        // Init the SDK - safe to call once at app start.
        MobileAds.initialize(appCtx) { /* init complete */ }

        // Load saved state. The forced-ads cooldown is authoritative: if it's
        // still running, ads are ON regardless of the saved enabled flag.
        scope.launch {
            val savedEnabled = PersistenceManager.loadAdsEnabled(appCtx)
            var remaining = PersistenceManager.loadAdsCooldownRemaining(appCtx)
            armedDay = PersistenceManager.loadAdsCooldownArmedDay(appCtx)
            val today = todayEpochDay()

            // Arm fresh on first-ever run, or re-arm if the saved cooldown
            // belongs to an earlier day (covers the midnight rollover that
            // happened while the app was closed).
            if (remaining < 0L || armedDay != today) {
                remaining = DAILY_COOLDOWN_SECS
                armedDay = today
                PersistenceManager.saveAdsCooldownRemaining(appCtx, remaining)
                PersistenceManager.saveAdsCooldownArmedDay(appCtx, today)
            }

            _remainingCooldownSecs.value = remaining
            if (remaining > 0L) {
                // Cooldown still owed: force ads ON, lock the toggle.
                _enabled.value = true
                _canToggleOff.value = false
            } else {
                // Cooldown served today: honour the user's saved choice.
                _enabled.value = savedEnabled
                _canToggleOff.value = true
            }
        }
    }

    /**
     * Call when the app enters the foreground. Re-checks the calendar day
     * (lazy midnight re-arm) and, if the cooldown is still owed, starts the
     * per-second foreground ticker.
     */
    fun onAppForegrounded(ctx: Context) {
        if (!initialised) return
        val appCtx = ctx.applicationContext
        scope.launch {
            val today = todayEpochDay()
            // Lazy midnight re-arm: a new day while the app was alive but
            // backgrounded (or freshly foregrounded) re-locks ads.
            if (armedDay != today) {
                armedDay = today
                _remainingCooldownSecs.value = DAILY_COOLDOWN_SECS
                _enabled.value = true
                _canToggleOff.value = false
                PersistenceManager.saveAdsCooldownRemaining(appCtx, DAILY_COOLDOWN_SECS)
                PersistenceManager.saveAdsCooldownArmedDay(appCtx, today)
            }
            startTicker(appCtx)
        }
    }

    /**
     * Call when the app leaves the foreground. Stops the ticker so the
     * countdown FREEZES, and persists the current value.
     */
    fun onAppBackgrounded(ctx: Context) {
        if (!initialised) return
        val appCtx = ctx.applicationContext
        tickerJob?.cancel()
        tickerJob = null
        scope.launch {
            PersistenceManager.saveAdsCooldownRemaining(appCtx, _remainingCooldownSecs.value)
        }
    }

    private fun startTicker(appCtx: Context) {
        // Already ticking, or nothing left to serve -> nothing to do.
        if (tickerJob?.isActive == true) return
        if (_remainingCooldownSecs.value <= 0L) {
            _canToggleOff.value = true
            return
        }
        // While the cooldown runs ads are always ON.
        _enabled.value = true
        _canToggleOff.value = false

        tickerJob = scope.launch {
            while (isActive && _remainingCooldownSecs.value > 0L) {
                delay(1000L)
                val next = (_remainingCooldownSecs.value - 1L).coerceAtLeast(0L)
                _remainingCooldownSecs.value = next
                // Persist each tick so process death never loses more than ~1s.
                PersistenceManager.saveAdsCooldownRemaining(appCtx, next)
                if (next == 0L) {
                    // Cooldown served: unlock the toggle. Ads stay ON until the
                    // user chooses to turn them off.
                    _canToggleOff.value = true
                    break
                }
            }
        }
    }

    /**
     * Drawer toggle entry point. Turning ads OFF is only honoured once the
     * daily cooldown has been served (canToggleOff == true). Turning ads ON is
     * always allowed. This guard means the forced-ads rule holds even if the UI
     * briefly shows stale state.
     */
    fun setEnabled(ctx: Context, value: Boolean) {
        if (!value && !_canToggleOff.value) {
            // Locked: ignore attempts to disable while the cooldown is running.
            return
        }
        _enabled.value = value
        scope.launch { PersistenceManager.saveAdsEnabled(ctx.applicationContext, value) }
    }
}
