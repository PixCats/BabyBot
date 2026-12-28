package baby.bot.app.tools.builtin

import android.Manifest
import android.content.Context
import baby.bot.app.managers.PermissionManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.utils.LocationHelper
import com.google.gson.JsonObject

class GetCurrentLocationTool : Tool {
    override val name = "get_current_location"
    override val description =
        "Get the user's current physical location as accurately as possible. Use this when the user asks 'where am I', asks for their current location, or when another tool needs their precise current location."
    override val parameters: JsonObject = schema { /* no args */ }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        /*
         * Important:
         * Request FINE first. If the user grants it, LocationHelper can use
         * HIGH_ACCURACY / GPS-capable fresh location and Android is much more
         * likely to show the location privacy indicator.
         *
         * If fine is denied, fall back to COARSE so the tool can still work
         * with Wi-Fi/network level location.
         */
        val fineGranted = PermissionManager.request(
            ctx,
            Manifest.permission.ACCESS_FINE_LOCATION
        )

        val anyLocationGranted = if (fineGranted) {
            true
        } else {
            PermissionManager.request(
                ctx,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }

        if (!anyLocationGranted) {
            return "Location permission was denied. The user needs to grant location access in Android Settings for this to work."
        }

        val result = LocationHelper.getCurrentWithFailureReason(ctx)

        return result.fold(
            onSuccess = { loc ->
                loc.humanAddress
            },
            onFailure = { err ->
                val reason = (err as? LocationHelper.LocationFailureException)?.reason

                when (reason) {
                    LocationHelper.Failure.NoPermission ->
                        "Location permission was denied. The user needs to grant location access in Android Settings."

                    LocationHelper.Failure.LocationServicesDisabled ->
                        "Location services are turned off on the phone. The user needs to enable Location in Android Settings, usually Settings > Location or the Location quick toggle."

                    LocationHelper.Failure.NoFixAvailable, null ->
                        "Couldn't get a fresh location fix right now. Ask the user to make sure Location is enabled and try again, preferably near a window or with Wi-Fi/mobile data enabled."
                }
            }
        )
    }
}
