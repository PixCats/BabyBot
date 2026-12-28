package baby.bot.app.ui.theme

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

// ============================================================================
// Theme system
// ============================================================================
//
// 400+ BabyBot* colour references across 21 files. Refactoring all to
// CompositionLocal would be days of risky edits. Instead we keep the
// names as top-level `val` properties backed by getters that read from
// a [_themeChoice] mutableStateOf. Compose snapshot tracking sees the
// read transitively and recomposes consumers when the theme changes.

/**
 * A theme choice: the two distinguishing colours plus a label.
 *
 * Presets are entries in [THEME_PRESETS] with hand-tuned dim companions.
 * Custom user choices are constructed at runtime via [customChoice]
 * which derives a dim from a chosen accent.
 */
data class ThemeChoice(
    val displayName: String,
    val accent: Color,
    val accentDim: Color,
    /** True for entries from [THEME_PRESETS]; false for runtime-built
     *  custom choices. The picker dialog uses this to show which preset
     *  (if any) matches the current selection. */
    val isPreset: Boolean = true
)

/**
 * Curated preset palette. Each accent reads well on BabyBotBlack
 * (#0A0A0A); each dim is hand-picked to feel coordinated.
 *
 * Order matters - this is render order. Cyan first to match the
 * historical default.
 */
val THEME_PRESETS: List<ThemeChoice> = listOf(
    ThemeChoice("Cyan", Color(0xFF00E5FF), Color(0xFF007A8A)),
    ThemeChoice("Pink", Color(0xFFFF4FB5), Color(0xFF8A2A6A)),
    ThemeChoice("Purple", Color(0xFFB388FF), Color(0xFF5E35B1)),
    ThemeChoice("Green", Color(0xFF69F0AE), Color(0xFF00C853)),
    ThemeChoice("Blue", Color(0xFF448AFF), Color(0xFF1565C0)),
    ThemeChoice("Orange", Color(0xFFFF9100), Color(0xFFE65100)),
    ThemeChoice("Red", Color(0xFFFF5252), Color(0xFFC62828)),
    ThemeChoice("Yellow", Color(0xFFFFEB3B), Color(0xFFF9A825))
)

private val DEFAULT_THEME = THEME_PRESETS.first()

fun customChoice(accent: Color): ThemeChoice {
    return ThemeChoice(
        displayName = "Custom",
        accent = accent,
        accentDim = deriveDimFrom(accent),
        isPreset = false
    )
}

private fun deriveDimFrom(c: Color): Color {
    val r = c.red
    val g = c.green
    val b = c.blue
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    val l = (maxC + minC) / 2f
    val d = maxC - minC
    val s = when {
        d == 0f -> 0f
        l > 0.5f -> d / (2f - maxC - minC)
        else -> d / (maxC + minC)
    }
    val h = when {
        d == 0f -> 0f
        maxC == r -> ((g - b) / d + (if (g < b) 6f else 0f)) / 6f
        maxC == g -> ((b - r) / d + 2f) / 6f
        else -> ((r - g) / d + 4f) / 6f
    }
    val newL = (l - 0.45f).coerceIn(0.05f, 0.95f)
    val newS = (s * 0.85f).coerceIn(0f, 1f)
    return hslToColor(h, newS, newL)
}

private fun hslToColor(h: Float, s: Float, l: Float): Color {
    if (s == 0f) return Color(l, l, l)
    val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
    val p = 2f * l - q
    val r = hueToRgb(p, q, h + 1f / 3f)
    val g = hueToRgb(p, q, h)
    val b = hueToRgb(p, q, h - 1f / 3f)
    return Color(r, g, b)
}

private fun hueToRgb(p: Float, q: Float, tIn: Float): Float {
    var t = tIn
    if (t < 0f) t += 1f
    if (t > 1f) t -= 1f
    return when {
        t < 1f / 6f -> p + (q - p) * 6f * t
        t < 1f / 2f -> q
        t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
        else -> p
    }
}

/** Quick perceived brightness (0..1) for dark-on-dark warning. */
fun perceivedBrightness(c: Color): Float =
    0.299f * c.red + 0.587f * c.green + 0.114f * c.blue

private val _themeChoice = mutableStateOf(DEFAULT_THEME)

private val themePersistenceScope = kotlinx.coroutines.CoroutineScope(
    kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
)

val currentThemeChoice: ThemeChoice
    get() = _themeChoice.value

fun setThemeChoice(ctx: Context, choice: ThemeChoice) {
    _themeChoice.value = choice
    themePersistenceScope.launch {
        try {
            baby.bot.app.managers.PersistenceManager.saveThemeChoice(
                ctx.applicationContext,
                accentArgb = choice.accent.toArgb(),
                accentDimArgb = choice.accentDim.toArgb(),
                isPreset = choice.isPreset,
                presetLabel = if (choice.isPreset) choice.displayName else null
            )
        } catch (_: Exception) { /* best effort */ }
    }
}

val BabyBotBlack: Color get() = Color(0xFF0A0A0A)
val BabyBotSurface: Color get() = Color(0xFF141414)
val BabyBotCard: Color get() = Color(0xFF1E1E1E)
val BabyBotBorder: Color get() = Color(0xFF2A2A2A)
val BabyBotText: Color get() = Color(0xFFEEEEEE)
val BabyBotSubtext: Color get() = Color(0xFF888888)

val BabyBotAccent: Color get() = _themeChoice.value.accent
val BabyBotAccentDim: Color get() = _themeChoice.value.accentDim

@Composable
fun BabyBotTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current

    LaunchedEffect(Unit) {
        try {
            val saved = baby.bot.app.managers.PersistenceManager
                .loadThemeChoice(ctx.applicationContext)
            if (saved != null) {
                _themeChoice.value = ThemeChoice(
                    displayName = saved.label ?: if (saved.isPreset) "Preset" else "Custom",
                    accent = Color(saved.accentArgb),
                    accentDim = Color(saved.accentDimArgb),
                    isPreset = saved.isPreset
                )
            }
        } catch (_: Exception) { /* leave default */ }
    }

    val scheme = darkColorScheme(
        primary = BabyBotAccent,
        onPrimary = BabyBotBlack,
        background = BabyBotBlack,
        surface = BabyBotSurface,
        onBackground = BabyBotText,
        onSurface = BabyBotText,
        secondary = BabyBotAccentDim,
        outline = BabyBotBorder
    )

    MaterialTheme(
        colorScheme = scheme,
        content = content
    )
}
