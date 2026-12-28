package baby.bot.app.managers

import android.content.Context
import baby.bot.app.model.EventMode
import baby.bot.app.model.SeasonEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * Resolves the currently-active [SeasonEvent] (Christmas / Easter / Halloween)
 * for the on-main-screen scenery. When an event is active it REPLACES the
 * ambient season scene (see [baby.bot.app.ui.seasons.SeasonBackdrop]).
 *
 * Sits ALONGSIDE [SeasonResolver]:
 *  - The master "Season scenery" switch ([SeasonResolver.enabled]) still gates
 *    whether ANY scenery draws. This resolver only decides *which* event, if
 *    any, should override the season while scenery is on.
 *  - [mode] is persisted (default [EventMode.AUTO]).
 *
 * AUTO behaviour — an event is active when "now" is inside its window:
 *
 *        ── 3 days before ──[ EVENT DATE ]── 3 days after ──
 *        |←──────────────── 7-day window ───────────────→|
 *
 * Dates:
 *  - Christmas : Dec 25 (fixed)
 *  - Halloween : Oct 31 (fixed)
 *  - Easter    : computed per year. Western (Gregorian) by default; Orthodox
 *                for locales in [ORTHODOX_COUNTRIES]. Both via well-known
 *                closed-form algorithms (no network, no tables).
 *
 * Events don't overlap in practice, but if two windows ever did, the first
 * match in [SeasonEvent.values] order wins. Forcing a mode always wins over
 * the date logic.
 *
 * Re-resolve happens on [init], [setMode], and [refresh] (call from app
 * foreground so a window that opened/closed past midnight is picked up).
 */
object EventResolver {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** How many days on each side of the date the event scene stays up. */
    private const val DAYS_BEFORE = 3
    private const val DAYS_AFTER = 3

    // Starts null and is populated by [init]. We intentionally do NOT compute
    // a value in this initializer: resolveAuto() can touch [ORTHODOX_COUNTRIES],
    // which is declared lower in this object and would still be null during
    // field initialization (Kotlin inits properties in declaration order).
    private val _activeEvent = MutableStateFlow<SeasonEvent?>(null)
    /** Currently-active event, or null when no event should show. */
    val activeEvent: StateFlow<SeasonEvent?> = _activeEvent.asStateFlow()

    private val _mode = MutableStateFlow(EventMode.AUTO)
    val mode: StateFlow<EventMode> = _mode.asStateFlow()

    // Whether BabyBot wears the matching little costume (santa hat / bunny
    // ears / witch hat) while an event is active. Independent toggle so users
    // can keep the scenery but drop the hat if they don't like it.
    private val _costumeEnabled = MutableStateFlow(true)
    val costumeEnabled: StateFlow<Boolean> = _costumeEnabled.asStateFlow()

    @Volatile private var initialised = false

    /** Load persisted prefs + do the first resolution. Call from MainActivity. */
    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        ioScope.launch {
            val mode = EventMode.parse(PersistenceManager.loadEventMode(appCtx))
            _mode.value = mode
            _costumeEnabled.value = PersistenceManager.loadEventCostumeEnabled(appCtx)
            initialised = true
            publish(mode)
        }
    }

    /** User changed the override in Settings. Persists + re-resolves now. */
    fun setMode(ctx: Context, mode: EventMode) {
        if (_mode.value == mode) return
        _mode.value = mode
        val appCtx = ctx.applicationContext
        ioScope.launch {
            PersistenceManager.saveEventMode(appCtx, mode.name)
            publish(mode)
        }
    }

    /** User flipped the costume switch. */
    fun setCostumeEnabled(ctx: Context, enabled: Boolean) {
        if (_costumeEnabled.value == enabled) return
        _costumeEnabled.value = enabled
        val appCtx = ctx.applicationContext
        ioScope.launch { PersistenceManager.saveEventCostumeEnabled(appCtx, enabled) }
    }

    /** Re-resolve (e.g. on app foreground) so a window edge crossed at
     *  midnight is reflected without a restart. No-op before [init]. */
    fun refresh(ctx: Context) {
        if (!initialised) return
        ioScope.launch { publish(_mode.value) }
    }

    private fun publish(mode: EventMode) {
        _activeEvent.value = when (mode) {
            EventMode.OFF -> null
            EventMode.FORCE_CHRISTMAS -> SeasonEvent.CHRISTMAS
            EventMode.FORCE_EASTER -> SeasonEvent.EASTER
            EventMode.FORCE_HALLOWEEN -> SeasonEvent.HALLOWEEN
            EventMode.FORCE_NEW_YEAR -> SeasonEvent.NEW_YEAR
            EventMode.AUTO -> resolveAuto()
        }
    }

    /** Pure date math — safe to call any time (no ctx). */
    private fun resolveAuto(): SeasonEvent? {
        val now = Calendar.getInstance()
        val year = now.get(Calendar.YEAR)
        for (event in SeasonEvent.values()) {
            if (withinWindow(now, eventDate(event, year))) return event
        }
        // New Year's window wraps the year boundary: in late December the
        // relevant Jan 1 belongs to NEXT year, so check that too.
        if (withinWindow(now, eventDate(SeasonEvent.NEW_YEAR, year + 1))) {
            return SeasonEvent.NEW_YEAR
        }
        return null
    }

    /** The event's date (midnight, local) for a given year. */
    private fun eventDate(event: SeasonEvent, year: Int): Calendar = when (event) {
        SeasonEvent.CHRISTMAS -> midnight(year, Calendar.DECEMBER, 25)
        SeasonEvent.HALLOWEEN -> midnight(year, Calendar.OCTOBER, 31)
        SeasonEvent.NEW_YEAR  -> midnight(year, Calendar.JANUARY, 1)
        SeasonEvent.EASTER ->
            if (isOrthodoxLocale()) orthodoxEaster(year) else westernEaster(year)
    }

    private fun withinWindow(now: Calendar, date: Calendar): Boolean {
        val start = (date.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, -DAYS_BEFORE)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val end = (date.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, DAYS_AFTER)
            set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59); set(Calendar.MILLISECOND, 999)
        }
        return !now.before(start) && !now.after(end)
    }

    private fun midnight(year: Int, month0: Int, day: Int): Calendar =
        Calendar.getInstance().apply {
            clear()
            set(year, month0, day, 0, 0, 0)
        }

    // ---- Easter date computation -----------------------------------------

    /**
     * Locales where Easter is observed on the Orthodox (Julian-derived) date.
     * Detected from the device country code. Not exhaustive, but covers the
     * Orthodox-majority states; everyone else gets the Western date.
     */
    private val ORTHODOX_COUNTRIES = setOf(
        "GR", "CY", "RU", "UA", "RS", "BG", "RO", "GE", "MK", "ME", "BY", "MD"
    )

    private fun isOrthodoxLocale(): Boolean =
        Locale.getDefault().country.uppercase(Locale.ROOT) in ORTHODOX_COUNTRIES

    /**
     * Western (Gregorian) Easter — the "Anonymous Gregorian" / Meeus algorithm.
     * Returns local midnight on Easter Sunday.
     */
    private fun westernEaster(year: Int): Calendar {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val d = b / 4
        val e = b % 4
        val f = (b + 8) / 25
        val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4
        val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31      // 3 = March, 4 = April
        val day = ((h + l - 7 * m + 114) % 31) + 1
        return midnight(year, month - 1, day)        // Calendar month is 0-based
    }

    /**
     * Orthodox Easter — Meeus's Julian algorithm gives the date on the JULIAN
     * calendar; we convert to the Gregorian calendar by adding the current
     * offset (13 days for the years 1900–2099, which covers any realistic use).
     */
    private fun orthodoxEaster(year: Int): Calendar {
        val a = year % 4
        val b = year % 7
        val c = year % 19
        val d = (19 * c + 15) % 30
        val e = (2 * a + 4 * b - d + 34) % 7
        val month = (d + e + 114) / 31               // Julian-calendar month
        val day = ((d + e + 114) % 31) + 1           // Julian-calendar day
        return midnight(year, month - 1, day).apply {
            add(Calendar.DAY_OF_YEAR, 13)            // Julian → Gregorian (1900–2099)
        }
    }
}
