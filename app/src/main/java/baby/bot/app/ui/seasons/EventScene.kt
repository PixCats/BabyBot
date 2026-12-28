package baby.bot.app.ui.seasons

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import baby.bot.app.model.SeasonEvent

/**
 * Dispatches the two scenery layers for a [SeasonEvent]. Mirrors
 * [SeasonBackdrop] / [SeasonForeground] but for the holiday overlays that
 * temporarily replace the ambient season scene.
 *
 *   EventBackdrop  → behind the bot (sky, moon/sun, snow/petals/bats, tree)
 *   EventForeground → in front of the bot's feet (ground + props)
 *
 * Routed from [SeasonBackdrop]/[SeasonForeground] when
 * [baby.bot.app.managers.EventResolver.activeEvent] is non-null.
 */
@Composable
internal fun EventBackdrop(event: SeasonEvent, modifier: Modifier = Modifier) {
    when (event) {
        SeasonEvent.CHRISTMAS -> ChristmasBackdrop(modifier = modifier)
        SeasonEvent.EASTER -> EasterBackdrop(modifier = modifier)
        SeasonEvent.HALLOWEEN -> HalloweenBackdrop(modifier = modifier)
        SeasonEvent.NEW_YEAR -> NewYearBackdrop(modifier = modifier)
    }
}

@Composable
internal fun EventForeground(event: SeasonEvent, modifier: Modifier = Modifier) {
    when (event) {
        SeasonEvent.CHRISTMAS -> ChristmasForeground(modifier = modifier)
        SeasonEvent.EASTER -> EasterForeground(modifier = modifier)
        SeasonEvent.HALLOWEEN -> HalloweenForeground(modifier = modifier)
        SeasonEvent.NEW_YEAR -> NewYearForeground(modifier = modifier)
    }
}
