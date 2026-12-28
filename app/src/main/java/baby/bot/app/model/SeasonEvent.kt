package baby.bot.app.model

/**
 * Calendar "events" (holidays) that temporarily TAKE OVER the main-screen
 * scenery, replacing the ambient [Season] scene while they are active.
 *
 * Unlike seasons (which are hemisphere-aware and span months), events are
 * pinned to a specific calendar date and only show inside a short window
 * around that date — see [baby.bot.app.managers.EventResolver].
 *
 * Order is calendar-ish but the ordinal is meaningless; always match on the
 * value, never the index.
 */
enum class SeasonEvent(val label: String) {
    EASTER("Easter"),
    HALLOWEEN("Halloween"),
    CHRISTMAS("Christmas"),
    NEW_YEAR("New Year")
}

/**
 * What drives [baby.bot.app.managers.EventResolver]:
 *
 *  - AUTO   : show an event automatically when "today" falls inside its
 *             window (a few days before → a few days after the date).
 *             Easter's date is computed each year (Western or Orthodox by
 *             locale); Halloween = Oct 31; Christmas = Dec 25. This is the
 *             default.
 *  - OFF    : never show events — only the ambient season scene shows.
 *             (The master "Season scenery" switch still governs everything
 *             above this; OFF here just opts out of the holiday overlays.)
 *  - FORCE_*: ignore the date and always show that event. Mainly for users
 *             who want Christmas in July, and for testing.
 *
 * A forced or in-window event always WINS over the current season.
 */
enum class EventMode(val label: String) {
    AUTO("Auto (by date)"),
    OFF("Off — seasons only"),
    FORCE_CHRISTMAS("Always Christmas"),
    FORCE_EASTER("Always Easter"),
    FORCE_HALLOWEEN("Always Halloween"),
    FORCE_NEW_YEAR("Always New Year");

    companion object {
        /** Parse a stored name back to enum; default to AUTO on garbage. */
        fun parse(raw: String?): EventMode {
            if (raw.isNullOrBlank()) return AUTO
            return values().firstOrNull { it.name == raw } ?: AUTO
        }
    }
}
