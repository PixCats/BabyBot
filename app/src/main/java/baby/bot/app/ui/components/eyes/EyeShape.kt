package baby.bot.app.ui.components.eyes

import baby.bot.app.model.BabyBotState
import baby.bot.app.model.Mood
import baby.bot.app.model.Mood.*

/**
 * Silhouette parameters for one eye. The combination of these values produces
 * different emotions - happy, sad, angry, etc. Morphing between shapes is how
 * BabyBot expresses state changes.
 */
data class EyeShape(
    val width: Float = 1f,
    val height: Float = 1f,
    val cornerRadius: Float = 0.32f,
    val topSkew: Float = 0f,        // negative = angry slant, positive = sad slant
    val bottomCurve: Float = 0f,    // negative = smile curve up, positive = frown curve down
    val yOffset: Float = 0f
) {
    companion object {
        val NEUTRAL = EyeShape()
        val HAPPY = EyeShape(height = 0.55f, bottomCurve = -0.3f, yOffset = 0.1f)
        val SAD = EyeShape(height = 0.85f, topSkew = 0.25f, yOffset = 0.05f)
        val ANGRY = EyeShape(height = 0.75f, topSkew = -0.35f)
        val SURPRISED = EyeShape(width = 1.05f, height = 1.1f, cornerRadius = 0.5f)
        val SLEEPY = EyeShape(height = 0.35f, yOffset = 0.15f)
        val SQUINT = EyeShape(height = 0.45f, topSkew = -0.1f)

        // Mood-specific variants
        val CURIOUS = EyeShape(width = 1.02f, height = 1.0f, cornerRadius = 0.45f, yOffset = -0.04f)
        val EXCITED = EyeShape(width = 1.08f, height = 1.15f, cornerRadius = 0.55f, bottomCurve = -0.2f)
        val SUSPICIOUS = EyeShape(height = 0.5f, topSkew = -0.2f, yOffset = 0.02f)
        // Slightly larger, very round, with a happy curve - hearts-in-eyes vibe
        // without needing actual heart-shaped paths (those would need a renderer
        // change). Reads as "smitten" via the soft bigness.
        val LOVE = EyeShape(width = 1.06f, height = 1.05f, cornerRadius = 0.55f, bottomCurve = -0.25f)
        // Compressed + offset down + slight side skew - the classic "looking away
        // sheepishly" silhouette. Pairs well with a flush color tint if a mood
        // tint is ever added.
        val EMBARRASSED = EyeShape(height = 0.6f, topSkew = 0.1f, yOffset = 0.12f, cornerRadius = 0.4f)
        // Narrow + downward-skewed - sneaky, scheming, "I'm up to something".
        // Tighter than SUSPICIOUS, with a downward rather than tilted slant.
        val MISCHIEVOUS = EyeShape(height = 0.4f, topSkew = -0.15f, bottomCurve = 0.1f, cornerRadius = 0.35f)
    }
}

/**
 * Maps BabyBot's high-level activity state to a base facial expression shape.
 * This is the fallback when no explicit mood is set.
 */
fun shapeForState(state: BabyBotState): EyeShape = when (state) {
    BabyBotState.IDLE -> EyeShape.NEUTRAL
    BabyBotState.LISTENING -> EyeShape.SURPRISED
    BabyBotState.THINKING -> EyeShape.SQUINT
    BabyBotState.SEARCHING -> EyeShape.NEUTRAL
    BabyBotState.RESPONDING -> EyeShape.HAPPY
    BabyBotState.TYPING -> EyeShape.NEUTRAL
    BabyBotState.EXECUTING -> EyeShape.SQUINT
    BabyBotState.ERROR -> EyeShape.SAD
}

/**
 * Maps a Mood directly to a shape. Only used when the mood is non-neutral -
 * otherwise we fall back to shapeForState.
 */
fun shapeForMood(mood: Mood): EyeShape? = when (mood) {
    NEUTRAL -> null
    HAPPY -> EyeShape.HAPPY
    ANGRY -> EyeShape.ANGRY
    SAD -> EyeShape.SAD
    CURIOUS -> EyeShape.CURIOUS
    EXCITED -> EyeShape.EXCITED
    SLEEPY -> EyeShape.SLEEPY
    SUSPICIOUS -> EyeShape.SUSPICIOUS
    LOVE -> EyeShape.LOVE
    EMBARRASSED -> EyeShape.EMBARRASSED
    MISCHIEVOUS -> EyeShape.MISCHIEVOUS
    // Reuse close-fitting shapes for the moods that don't yet have their own
    // dedicated silhouette - good enough until someone wants to tune them
    // further. These all map to a related existing emotion:
    CONFUSED -> EyeShape.CURIOUS         // mild head-tilt curiosity vibe
    PROUD -> EyeShape.EXCITED            // chest-out, big-eyed energy
    FOCUSED -> EyeShape.SQUINT           // narrow alert eyes
}

/**
 * Combined state+mood picker. Mood wins when explicitly set - the
 * bot tagging [mood:angry] in its response is user-facing intent that
 * should drive the eye shape immediately, not get buried under the
 * activity-state default. The OLD rule ("activity wins") meant the user
 * literally never saw the declared mood: the bot would say "I'm angry"
 * while RESPONDING (eyes HAPPY) → fall to IDLE → the 5-10s decay timer
 * typically fired before the user noticed. Mood was text-only.
 *
 * ERROR is the ONE exception: red SAD eyes are critical failure UX and
 * shouldn't be hidden by an upstream mood that happened to still be set.
 * Everything else: non-neutral mood wins; neutral mood falls through to
 * the activity state's default shape (so THINKING still squints when
 * the bot has no opinion, RESPONDING still smiles, etc).
 */
fun shapeFor(state: BabyBotState, mood: Mood): EyeShape {
    // ERROR is unconditional - red sad eyes mean something broke and
    // the user needs to see it regardless of any lingering mood.
    if (state == BabyBotState.ERROR) return shapeForState(state)

    // Explicit non-neutral mood wins over activity-state default.
    // shapeForMood returns null for NEUTRAL (no opinion), in which case
    // we fall through to the activity's default shape.
    shapeForMood(mood)?.let { return it }

    return shapeForState(state)
}
