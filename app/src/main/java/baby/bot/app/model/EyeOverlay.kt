package baby.bot.app.model

/**
 * Transient overlay shown inside the eye slots in place of the normal eyes.
 *
 * Triggered by tools that want a brief visual confirmation:
 *  - `get_current_time`  → CLOCK (shows HH and MM in the two eye slots)
 *  - `web_search`        → SEARCH (a globe + scanning ring; mostly a fallback,
 *    BabyBotState.SEARCHING already drives the same look)
 *
 * Set via [baby.bot.app.managers.StateManager.triggerEyeOverlay]; auto-clears
 * back to NONE after a duration.
 */
enum class EyeOverlay {
    NONE,
    CLOCK,
    SEARCH
}
