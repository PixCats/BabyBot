package baby.bot.app.tools.builtin

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import baby.bot.app.managers.StateManager
import baby.bot.app.model.EyeOverlay

class GetCurrentTimeTool : Tool {
    override val name = "get_current_time"
    override val description = "Get the current local date and time on the user's phone."
    override val parameters: JsonObject = schema { /* no args */ }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        // Show the clock face in the robot's eyes for a few seconds.
        StateManager.triggerEyeOverlay(EyeOverlay.CLOCK, durationMs = 4_500L)
        val fmt = SimpleDateFormat("EEEE, d MMM yyyy, HH:mm", Locale.getDefault())
        return fmt.format(Date())
    }
}

class GetBatteryLevelTool : Tool {
    override val name = "get_battery_level"
    override val description = "Get the phone's current battery percentage and whether it's charging."
    override val parameters: JsonObject = schema { /* no args */ }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val status: Intent? = ctx.registerReceiver(
            null as BroadcastReceiver?,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val chargingStatus = status?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = chargingStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            chargingStatus == BatteryManager.BATTERY_STATUS_FULL
        return if (isCharging) "$level% (charging)" else "$level%"
    }
}

class GetClipboardTool : Tool {
    override val name = "get_clipboard"
    override val description = "Read the current text from the user's clipboard."
    override val parameters: JsonObject = schema { /* no args */ }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return "Clipboard is empty."
        if (clip.itemCount == 0) return "Clipboard is empty."
        val text = clip.getItemAt(0).coerceToText(ctx)?.toString() ?: ""
        return if (text.isBlank()) "Clipboard is empty." else text
    }
}

class SetClipboardTool : Tool {
    override val name = "set_clipboard"
    override val description = "Copy the given text to the user's clipboard."
    override val parameters: JsonObject = schema {
        stringParam("text", "The text to copy.", required = true)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val text = args.stringArg("text") ?: return "ERROR: missing 'text'"
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("BabyBot", text))
        return "Copied to clipboard."
    }
}
