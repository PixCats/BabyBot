package baby.bot.app.model

/**
 * Ambient screen effect - particle overlays that play over the background when
 * certain tools complete (weather reporting rain -> rain particles, etc.).
 *
 * Set via StateManager.triggerEffect(effect, durationMs). Auto-clears after
 * the duration elapses.
 */
enum class ScreenEffect {
    NONE,
    RAIN,
    SUN,
    SNOW,
    THUNDER,
    CLOUDY,
    SPARKLES   // generic "something good happened" effect
}
