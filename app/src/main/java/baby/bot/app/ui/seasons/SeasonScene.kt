package baby.bot.app.ui.seasons

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import baby.bot.app.managers.EventResolver
import baby.bot.app.managers.SeasonResolver
import baby.bot.app.model.Season

/**
 * Two-layer scenery that wraps the main-screen BabyBot.
 *
 *  - [SeasonBackdrop] renders BEHIND the bot (sky, sun/moon, distant hills,
 *    drifting clouds, falling petals/leaves/snow, birds, butterflies)
 *  - [SeasonForeground] renders IN FRONT of the bot's feet (ground, props,
 *    foreground critters)
 *
 * MainScreen layers these around BabyBotEyes so the bot sits inside the
 * scenery. The backdrop lives at root level (full-screen, behind chrome)
 * while the foreground stays inside the eyes Box so it sits at the bot's
 * actual ground level.
 *
 * HOLIDAY EVENTS take precedence: when [EventResolver.activeEvent] is
 * non-null (a forced event, or "today" is inside an event's window) the
 * matching event scene REPLACES the season scene entirely. Otherwise the
 * ambient [Season] (chosen by month + hemisphere, or a user override)
 * renders as before. The master "Season scenery" switch upstream in
 * MainScreen still governs whether any of this draws at all.
 */
@Composable
fun SeasonBackdrop(modifier: Modifier = Modifier) {
    val event by EventResolver.activeEvent.collectAsState()
    val active = event
    if (active != null) {
        EventBackdrop(active, modifier = modifier)
        return
    }
    val season by SeasonResolver.season.collectAsState()
    when (season) {
        Season.SPRING -> SpringBackdrop(modifier = modifier)
        Season.SUMMER -> SummerBackdrop(modifier = modifier)
        Season.AUTUMN -> AutumnBackdrop(modifier = modifier)
        Season.WINTER -> WinterBackdrop(modifier = modifier)
    }
}

@Composable
fun SeasonForeground(modifier: Modifier = Modifier) {
    val event by EventResolver.activeEvent.collectAsState()
    val active = event
    if (active != null) {
        EventForeground(active, modifier = modifier)
        return
    }
    val season by SeasonResolver.season.collectAsState()
    when (season) {
        Season.SPRING -> SpringForeground(modifier = modifier)
        Season.SUMMER -> SummerForeground(modifier = modifier)
        Season.AUTUMN -> AutumnForeground(modifier = modifier)
        Season.WINTER -> WinterForeground(modifier = modifier)
    }
}
