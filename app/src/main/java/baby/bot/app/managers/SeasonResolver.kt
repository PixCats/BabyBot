package baby.bot.app.managers

import android.content.Context
import baby.bot.app.model.Season
import baby.bot.app.model.SeasonMode
import baby.bot.app.utils.LocationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Resolves the current [Season] for the on-main-screen scenery.
 *
 *  - Mode is persisted in [PersistenceManager] (default AUTO_LOCATION).
 *  - When AUTO_LOCATION, we ask [LocationHelper.getCurrent] for a cached fix
 *    (no permission prompt, no UI delay) and derive hemisphere from latitude.
 *    Northern (or unknown) gets the conventional month mapping below;
 *    Southern flips winter↔summer / spring↔autumn.
 *  - The result is cached and re-resolved only when (a) the mode changes,
 *    (b) the month rolls over (we check on each refresh call). Cheap enough
 *    to call from MainScreen on init / app foreground.
 *
 * Observers subscribe via [season] — a StateFlow that always reflects the
 * latest resolved value. No null state; defaults to whatever the calendar
 * says under Northern hemisphere on first cold start.
 */
object SeasonResolver {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _season = MutableStateFlow(seasonFromMonth(currentMonth0(), northern = true))
    val season: StateFlow<Season> = _season.asStateFlow()

    private val _mode = MutableStateFlow(SeasonMode.AUTO_LOCATION)
    val mode: StateFlow<SeasonMode> = _mode.asStateFlow()

    // Master on/off — independent of [mode]. UI checks this before showing
    // any scenery. Defaults to true; the load below pulls the persisted
    // value on init.
    // Starts false to match the persisted default - also prevents a
    // one-frame scenery flash at app start before DataStore loads.
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile private var initialised = false

    /**
     * Called from MainActivity.onCreate (after StateManager.init). Loads the
     * persisted mode and kicks off the first resolution. Safe to call again
     * on app foreground — it'll just re-resolve which keeps the season fresh
     * if the user keeps the app running past midnight on Feb 28 / Aug 31.
     */
    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        ioScope.launch {
            val mode = SeasonMode.parse(PersistenceManager.loadSeasonMode(appCtx))
            _mode.value = mode
            _enabled.value = PersistenceManager.loadSeasonSceneryEnabled(appCtx)
            initialised = true
            resolveAndPublish(appCtx, mode)
        }
    }

    /**
     * User flipped the master toggle. Persists immediately so the choice
     * survives restart. The flow change is what MainScreen reacts to.
     */
    fun setEnabled(ctx: Context, enabled: Boolean) {
        if (_enabled.value == enabled) return
        _enabled.value = enabled
        val appCtx = ctx.applicationContext
        ioScope.launch {
            PersistenceManager.saveSeasonSceneryEnabled(appCtx, enabled)
        }
    }

    /**
     * User changed the override in Settings. Persists + re-resolves
     * immediately so the scenery flips without an app restart.
     */
    fun setMode(ctx: Context, mode: SeasonMode) {
        if (_mode.value == mode) return
        _mode.value = mode
        val appCtx = ctx.applicationContext
        ioScope.launch {
            PersistenceManager.saveSeasonMode(appCtx, mode.name)
            resolveAndPublish(appCtx, mode)
        }
    }

    /** Public refresh trigger (e.g. on app foreground). No-op if mode is forced. */
    fun refresh(ctx: Context) {
        if (!initialised) return
        ioScope.launch { resolveAndPublish(ctx.applicationContext, _mode.value) }
    }

    private suspend fun resolveAndPublish(ctx: Context, mode: SeasonMode) {
        _season.value = when (mode) {
            SeasonMode.FORCE_SPRING -> Season.SPRING
            SeasonMode.FORCE_SUMMER -> Season.SUMMER
            SeasonMode.FORCE_AUTUMN -> Season.AUTUMN
            SeasonMode.FORCE_WINTER -> Season.WINTER
            SeasonMode.NORTHERN    -> seasonFromMonth(currentMonth0(), northern = true)
            SeasonMode.SOUTHERN    -> seasonFromMonth(currentMonth0(), northern = false)
            SeasonMode.AUTO_LOCATION -> {
                // Cached/fast mode — no prompt, no spinner. Returns null when
                // we have no permission or no last fix, in which case we
                // assume Northern (the majority of devices) rather than
                // blocking on UX.
                val loc = try { LocationHelper.getCurrent(ctx) } catch (_: Exception) { null }
                val northern = (loc?.lat ?: 1.0) >= 0.0
                seasonFromMonth(currentMonth0(), northern = northern)
            }
        }
    }

    /**
     * NH-canonical month → season mapping. Months are 0-indexed (Calendar.MONTH).
     *   Dec(11) Jan(0) Feb(1)  → Winter
     *   Mar(2)  Apr(3) May(4)  → Spring
     *   Jun(5)  Jul(6) Aug(7)  → Summer
     *   Sep(8)  Oct(9) Nov(10) → Autumn
     *
     * Southern hemisphere flips Winter↔Summer and Spring↔Autumn.
     */
    private fun seasonFromMonth(month0: Int, northern: Boolean): Season {
        // Standard meteorological mapping (NH-canonical). Spring scene now
        // exists so we no longer need to fall through May into summer —
        // May is spring and renders cherry blossoms + tulips.
        val nh = when (month0) {
            11, 0, 1   -> Season.WINTER  // Dec, Jan, Feb
            2, 3, 4    -> Season.SPRING  // Mar, Apr, May
            5, 6, 7    -> Season.SUMMER  // Jun, Jul, Aug
            8, 9, 10   -> Season.AUTUMN  // Sep, Oct, Nov
            else       -> Season.SPRING  // unreachable, kept for exhaustiveness
        }
        if (northern) return nh
        return when (nh) {
            Season.WINTER -> Season.SUMMER
            Season.SUMMER -> Season.WINTER
            Season.SPRING -> Season.AUTUMN
            Season.AUTUMN -> Season.SPRING
        }
    }

    private fun currentMonth0(): Int = Calendar.getInstance().get(Calendar.MONTH)
}
