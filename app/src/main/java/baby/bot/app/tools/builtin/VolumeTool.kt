package baby.bot.app.tools.builtin

import android.content.Context
import android.media.AudioManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject

/**
 * Volume control tool.
 *
 * Actions:
 *   - "get"   -> returns current volume as a percentage
 *   - "set"   -> jumps to an absolute level (requires `level` arg, 0-100)
 *   - "up"    -> increases volume by `step` (default 10%)
 *   - "down"  -> decreases volume by `step` (default 10%)
 *   - "mute"  -> sets to 0
 *   - "max"   -> sets to 100%
 *
 * Streams: defaults to "media" (the music/video stream). Other options:
 *   "ring", "notification", "alarm", "call", "system". Ring/notification
 *   adjustments may require Do Not Disturb access on some devices and will
 *   silently fail or no-op if not granted - the user can still adjust media
 *   without any special permission.
 *
 * NB: returns are in percent (0-100), not the raw stream-level integer
 * Android exposes (which is typically 0-15 for media). Percent is what the
 * LLM and user understand.
 */
class VolumeTool : Tool {
    override val name = "control_volume"
    override val description =
        "Get or change the device volume. Use action='get' to read current level, 'set' with level=0-100 to jump to a specific volume, 'up'/'down' to adjust by a step (default 10%), 'mute' to silence, 'max' for full volume. Defaults to media volume (music/video) - pass stream='ring'/'notification'/'alarm'/'call'/'system' for other streams. Ring and notification streams may need Do Not Disturb access permission on some devices."

    override val parameters: JsonObject = schema {
        stringParam(
            "action",
            "What to do: 'get', 'set', 'up', 'down', 'mute', 'max'.",
            required = true
        )
        intParam(
            "level",
            "Target volume 0-100 (only used with action='set').",
            required = false
        )
        intParam(
            "step",
            "Adjustment step in percent (only used with 'up'/'down', defaults to 10).",
            required = false
        )
        stringParam(
            "stream",
            "Audio stream: 'media' (default), 'ring', 'notification', 'alarm', 'call', 'system'.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val action = args.stringArg("action")?.lowercase()
            ?: return "ERROR: missing 'action' (use get/set/up/down/mute/max)"

        val streamName = args.stringArg("stream")?.lowercase() ?: "media"
        val streamId = streamFor(streamName)
            ?: return "ERROR: unknown stream '$streamName'. Use media/ring/notification/alarm/call/system."

        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxRaw = am.getStreamMaxVolume(streamId)
        if (maxRaw <= 0) return "ERROR: stream '$streamName' is unavailable on this device."

        return try {
            when (action) {
                "get" -> {
                    val pct = rawToPercent(am.getStreamVolume(streamId), maxRaw)
                    "$streamName volume is at $pct%."
                }
                "set" -> {
                    val level = args.intArg("level")
                        ?: return "ERROR: 'set' requires level=0-100"
                    val clamped = level.coerceIn(0, 100)
                    val raw = percentToRaw(clamped, maxRaw)
                    am.setStreamVolume(streamId, raw, AudioManager.FLAG_SHOW_UI)
                    "Set $streamName volume to $clamped%."
                }
                "up" -> {
                    val step = args.intArg("step") ?: 10
                    val current = rawToPercent(am.getStreamVolume(streamId), maxRaw)
                    val target = (current + step).coerceIn(0, 100)
                    am.setStreamVolume(streamId, percentToRaw(target, maxRaw), AudioManager.FLAG_SHOW_UI)
                    "$streamName volume up to $target%."
                }
                "down" -> {
                    val step = args.intArg("step") ?: 10
                    val current = rawToPercent(am.getStreamVolume(streamId), maxRaw)
                    val target = (current - step).coerceIn(0, 100)
                    am.setStreamVolume(streamId, percentToRaw(target, maxRaw), AudioManager.FLAG_SHOW_UI)
                    "$streamName volume down to $target%."
                }
                "mute" -> {
                    am.setStreamVolume(streamId, 0, AudioManager.FLAG_SHOW_UI)
                    "$streamName muted."
                }
                "max" -> {
                    am.setStreamVolume(streamId, maxRaw, AudioManager.FLAG_SHOW_UI)
                    "$streamName volume maxed out."
                }
                else -> "ERROR: unknown action '$action'. Use get/set/up/down/mute/max."
            }
        } catch (e: SecurityException) {
            // Thrown when ring/notification/system streams are touched without
            // DND access permission. Media/alarm/call don't trigger this.
            "Couldn't change $streamName volume - on this Android version it requires Do Not Disturb access permission. Media volume works without that."
        }
    }

    private fun streamFor(name: String): Int? = when (name) {
        "media", "music", "video" -> AudioManager.STREAM_MUSIC
        "ring", "ringer" -> AudioManager.STREAM_RING
        "notification", "notif", "notifications" -> AudioManager.STREAM_NOTIFICATION
        "alarm" -> AudioManager.STREAM_ALARM
        "call", "voice", "voice_call" -> AudioManager.STREAM_VOICE_CALL
        "system" -> AudioManager.STREAM_SYSTEM
        else -> null
    }

    // Normalise to 0-100 regardless of the underlying max (which varies by
    // stream and device - usually 15 for media on Samsung, sometimes higher
    // on devices with fine-grained volume).
    private fun rawToPercent(raw: Int, max: Int): Int =
        ((raw.toFloat() / max.toFloat()) * 100f).toInt()

    private fun percentToRaw(percent: Int, max: Int): Int =
        ((percent.toFloat() / 100f) * max.toFloat()).toInt().coerceIn(0, max)
}
