package baby.bot.app.model

/**
 * Time-of-year buckets used by the on-main-screen scenery system.
 * Decoupled from hemisphere — [baby.bot.app.managers.SeasonResolver] maps
 * (month, hemisphere) → Season. The UI only ever sees the resolved value.
 *
 * Order matches the calendar year (NH); enum index is meaningless, code
 * should always match on the value not the ordinal.
 */
enum class Season(val label: String) {
    SPRING("Spring"),
    SUMMER("Summer"),
    AUTUMN("Autumn"),
    WINTER("Winter")
}

/**
 * What drives [baby.bot.app.managers.SeasonResolver]:
 *
 *  - AUTO_LOCATION    : ask LocationHelper for a cached fix, derive hemisphere
 *                       from lat sign, fall back to Northern if no permission.
 *                       This is the default — Settings → Personality lets the
 *                       user override.
 *  - NORTHERN / SOUTHERN
 *                     : hemisphere forced; month still drives the season.
 *  - FORCE_*          : ignore date AND location, just pin to that season.
 *                       Mainly for testing / users who want their phone to
 *                       look summery in February.
 */
enum class SeasonMode(val label: String) {
    AUTO_LOCATION("Auto (by location)"),
    NORTHERN("Northern hemisphere"),
    SOUTHERN("Southern hemisphere"),
    FORCE_SPRING("Always Spring"),
    FORCE_SUMMER("Always Summer"),
    FORCE_AUTUMN("Always Autumn"),
    FORCE_WINTER("Always Winter");

    companion object {
        /** Parse a stored name back to enum; default to AUTO_LOCATION on garbage. */
        fun parse(raw: String?): SeasonMode {
            if (raw.isNullOrBlank()) return AUTO_LOCATION
            return values().firstOrNull { it.name == raw } ?: AUTO_LOCATION
        }
    }
}
