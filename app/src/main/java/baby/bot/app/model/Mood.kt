package baby.bot.app.model

/**
 * BabyBot's emotional mood — separate from BabyBotState (which tracks activity
 * like THINKING/RESPONDING). Mood is set by the LLM via `[mood:X]` tags in its
 * responses, or implicitly by some tools.
 *
 * NEUTRAL is the default — no emotional coloring on the body or eyes.
 */
enum class Mood {
    NEUTRAL,
    HAPPY,
    ANGRY,
    SAD,
    CURIOUS,
    EXCITED,
    SLEEPY,
    SUSPICIOUS,
    LOVE,           // hearts in the eyes; used for compliments / affection
    EMBARRASSED,    // pink flush, looking away
    CONFUSED,       // mismatched eyes, head tilt
    MISCHIEVOUS,    // narrow squint, accent purple
    PROUD,          // chest out, golden glow
    FOCUSED;        // narrow alert eyes, cyan accent

    companion object {
        /** Parse a mood name from LLM output. Case-insensitive, forgiving. */
        fun parse(raw: String): Mood? {
            val normalized = raw.trim().uppercase()
            return values().firstOrNull { it.name == normalized }
        }
    }
}
