package baby.bot.app.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Location helper for BabyBot.
 *
 * There are TWO location behaviours:
 *
 *  1. getCurrent(ctx)
 *     Fast/cached mode. Good for weather because a recent fix is enough.
 *     This may NOT show Android's location privacy icon because it can return
 *     an already cached last known location.
 *
 *  2. getCurrentWithFailureReason(ctx)
 *     Fresh/active mode. Used by get_current_location / "where am I".
 *     This asks Android/Fused Location for a fresh fix first, with
 *     maxUpdateAgeMillis(0). This is the one that should trigger the small
 *     location icon near Wi-Fi/battery when Android actively uses location.
 *
 * Why this split matters:
 * - Weather should be fast and battery-friendly.
 * - "Where am I right now?" should actively request the current location.
 */
object LocationHelper {

    private const val TAG = "LocationHelper"

    data class LocationInfo(
        val lat: Double,
        val lng: Double,
        val humanAddress: String
    )

    // Reasons for failure, exposed so the tool can give a useful error message
    // to the LLM (which then tells the user).
    sealed class Failure {
        object NoPermission : Failure()
        object LocationServicesDisabled : Failure()
        object NoFixAvailable : Failure()
    }

    class LocationFailureException(val reason: Failure) : Exception(reason.toString())

    /**
     * Fast/cached lookup.
     *
     * Used by weather and other non-critical location tools where a recent
     * cached fix is fine. This deliberately tries lastLocation first.
     */
    suspend fun getCurrent(ctx: Context): LocationInfo? {
        if (!hasAnyLocationPermission(ctx)) return null
        if (!isLocationEnabled(ctx)) return null

        val loc = fetchWithFallbacks(ctx) ?: return null
        return loc.toLocationInfo()
    }

    /**
     * Fresh/active lookup with detailed failure reason.
     *
     * Used by GetCurrentLocationTool. This does NOT start with lastLocation.
     * It asks for a fresh fix first, then falls back to cached only if active
     * location fails.
     */
    suspend fun getCurrentWithFailureReason(ctx: Context): Result<LocationInfo> {
        if (!hasAnyLocationPermission(ctx)) {
            return Result.failure(LocationFailureException(Failure.NoPermission))
        }

        if (!isLocationEnabled(ctx)) {
            return Result.failure(LocationFailureException(Failure.LocationServicesDisabled))
        }

        val loc = fetchFreshWithFallbacks(ctx)
            ?: return Result.failure(LocationFailureException(Failure.NoFixAvailable))

        return Result.success(loc.toLocationInfo())
    }

    /** Check whether either coarse or fine location permission is available. */
    private fun hasAnyLocationPermission(ctx: Context): Boolean {
        val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return coarse || fine
    }

    /** Check whether fine location permission is available. */
    private fun hasFineLocationPermission(ctx: Context): Boolean {
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Check if ANY location provider is enabled on the device. */
    private fun isLocationEnabled(ctx: Context): Boolean {
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return false
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            // Some OEMs throw SecurityException even from this check - assume yes
            // and let the actual fetch fail with a clearer error.
            true
        }
    }

    /**
     * Fast/cached location flow.
     *
     * This is intentionally battery friendly and may not trigger Android's
     * privacy location indicator, because a cached fix may be returned.
     */
    @Suppress("MissingPermission")
    private suspend fun fetchWithFallbacks(ctx: Context): Location? {
        Log.d(TAG, "fetchWithFallbacks(): fast/cached mode")

        // Strategy 1: Last known location. Instant. Usually works.
        tryLastLocation(ctx)?.let {
            Log.d(TAG, "fetchWithFallbacks(): using cached fused lastLocation age=${it.ageMs()}ms")
            return it
        }

        // Strategy 2: Request a current-ish fix via Fused Location Provider.
        withTimeoutOrNull(8_000) { tryCurrentLocationFusedCachedAllowed(ctx) }?.let {
            Log.d(TAG, "fetchWithFallbacks(): using fused current/cachedAllowed age=${it.ageMs()}ms")
            return it
        }

        // Strategy 3: LocationManager, cached allowed first then single update.
        withTimeoutOrNull(6_000) { tryProviderCachedThenFresh(ctx) }?.let {
            Log.d(TAG, "fetchWithFallbacks(): using LocationManager cached/fresh age=${it.ageMs()}ms")
            return it
        }

        Log.w(TAG, "fetchWithFallbacks(): no fix")
        return null
    }

    /**
     * Fresh/active location flow.
     *
     * This is the important one for get_current_location. It avoids returning
     * cached location first, which is why Android should show the location icon
     * while the request is active.
     */
    @Suppress("MissingPermission")
    private suspend fun fetchFreshWithFallbacks(ctx: Context): Location? {
        Log.d(TAG, "fetchFreshWithFallbacks(): fresh/active mode")

        // Strategy 1: Fresh Fused Location. No cached age allowed.
        withTimeoutOrNull(12_000) { tryCurrentLocationFusedFresh(ctx) }?.let {
            Log.d(TAG, "fetchFreshWithFallbacks(): using fresh fused fix age=${it.ageMs()}ms")
            return it
        }

        // Strategy 2: Fresh Android provider update. Do not check last known first.
        withTimeoutOrNull(10_000) { tryProviderFreshOnly(ctx) }?.let {
            Log.d(TAG, "fetchFreshWithFallbacks(): using fresh provider fix age=${it.ageMs()}ms")
            return it
        }

        // Strategy 3: Last known fallback only after active attempts failed.
        tryLastLocation(ctx)?.let {
            Log.d(TAG, "fetchFreshWithFallbacks(): active fix failed, falling back to cached age=${it.ageMs()}ms")
            return it
        }

        Log.w(TAG, "fetchFreshWithFallbacks(): no fix")
        return null
    }

    @Suppress("MissingPermission")
    private suspend fun tryLastLocation(ctx: Context): Location? =
        suspendCancellableCoroutine { cont: CancellableContinuation<Location?> ->
            try {
                val client = LocationServices.getFusedLocationProviderClient(ctx)
                client.lastLocation
                    .addOnSuccessListener { loc ->
                        // Reject stale fixes (>10 min old) - location may have moved.
                        val isFreshEnough = loc != null && loc.ageMs() < 10 * 60 * 1000L
                        if (cont.isActive) cont.resume(if (isFreshEnough) loc else null)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(null)
                    }
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    /**
     * Fused current location for fast/cached mode.
     *
     * This accepts fixes up to 1 minute old, which is good for weather but may
     * not trigger the Android location privacy icon.
     */
    @Suppress("MissingPermission")
    private suspend fun tryCurrentLocationFusedCachedAllowed(ctx: Context): Location? =
        suspendCancellableCoroutine { cont: CancellableContinuation<Location?> ->
            val cts = CancellationTokenSource()
            try {
                val client = LocationServices.getFusedLocationProviderClient(ctx)
                val request = CurrentLocationRequest.Builder()
                    .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                    .setMaxUpdateAgeMillis(60_000L)
                    .build()

                client.getCurrentLocation(request, cts.token)
                    .addOnSuccessListener { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(null)
                    }

                cont.invokeOnCancellation { cts.cancel() }
            } catch (_: Exception) {
                cts.cancel()
                if (cont.isActive) cont.resume(null)
            }
        }

    /**
     * Fused current location for fresh/active mode.
     *
     * maxUpdateAgeMillis(0) is the key change. It tells Fused Location Provider
     * not to satisfy this request from a cached fix.
     */
    @Suppress("MissingPermission")
    private suspend fun tryCurrentLocationFusedFresh(ctx: Context): Location? =
        suspendCancellableCoroutine { cont: CancellableContinuation<Location?> ->
            val cts = CancellationTokenSource()
            try {
                val client = LocationServices.getFusedLocationProviderClient(ctx)
                val priority = if (hasFineLocationPermission(ctx)) {
                    Priority.PRIORITY_HIGH_ACCURACY
                } else {
                    Priority.PRIORITY_BALANCED_POWER_ACCURACY
                }

                val request = CurrentLocationRequest.Builder()
                    .setPriority(priority)
                    .setMaxUpdateAgeMillis(0L)
                    .build()

                Log.d(TAG, "tryCurrentLocationFusedFresh(): requesting fresh fused location priority=$priority")

                client.getCurrentLocation(request, cts.token)
                    .addOnSuccessListener { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(null)
                    }

                cont.invokeOnCancellation { cts.cancel() }
            } catch (e: Exception) {
                Log.w(TAG, "tryCurrentLocationFusedFresh(): failed ${e.message}")
                cts.cancel()
                if (cont.isActive) cont.resume(null)
            }
        }

    /**
     * LocationManager fallback for fast/cached mode.
     *
     * This first checks provider last-known location, then requests a single
     * update only if there is no useful cached provider location.
     */
    @Suppress("MissingPermission")
    private suspend fun tryProviderCachedThenFresh(ctx: Context): Location? =
        suspendCancellableCoroutine { cont: CancellableContinuation<Location?> ->
            try {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                if (lm == null) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }

                val provider = chooseProvider(ctx, lm)
                if (provider == null) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }

                val last = lm.getLastKnownLocation(provider)
                if (last != null && last.ageMs() < 5 * 60 * 1000L) {
                    if (cont.isActive) cont.resume(last)
                    return@suspendCancellableCoroutine
                }

                requestSingleProviderUpdate(lm, provider, cont)
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    /**
     * LocationManager fallback for fresh/active mode.
     *
     * No last-known check here. This asks Android directly for a fresh single
     * update so the OS should show active location usage.
     */
    @Suppress("MissingPermission")
    private suspend fun tryProviderFreshOnly(ctx: Context): Location? =
        suspendCancellableCoroutine { cont: CancellableContinuation<Location?> ->
            try {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                if (lm == null) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }

                val provider = chooseProvider(ctx, lm)
                if (provider == null) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }

                Log.d(TAG, "tryProviderFreshOnly(): requesting single update provider=$provider")
                requestSingleProviderUpdate(lm, provider, cont)
            } catch (e: Exception) {
                Log.w(TAG, "tryProviderFreshOnly(): failed ${e.message}")
                if (cont.isActive) cont.resume(null)
            }
        }

    /**
     * Pick the best enabled provider for the permission level.
     *
     * If fine permission is granted, GPS is allowed. If not, use NETWORK only,
     * because GPS can throw SecurityException with coarse-only permission on
     * some devices/OEMs.
     */
    private fun chooseProvider(ctx: Context, lm: LocationManager): String? {
        return try {
            val hasFine = hasFineLocationPermission(ctx)

            when {
                hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ->
                    LocationManager.GPS_PROVIDER

                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ->
                    LocationManager.NETWORK_PROVIDER

                hasFine && lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) ->
                    LocationManager.PASSIVE_PROVIDER

                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("MissingPermission")
    private fun requestSingleProviderUpdate(
        lm: LocationManager,
        provider: String,
        cont: CancellableContinuation<Location?>
    ) {
        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(loc: Location) {
                if (cont.isActive) cont.resume(loc)
                try { lm.removeUpdates(this) } catch (_: Exception) {}
            }

            @Deprecated("required by interface")
            override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}

            override fun onProviderEnabled(p: String) {}

            override fun onProviderDisabled(p: String) {
                if (cont.isActive) cont.resume(null)
                try { lm.removeUpdates(this) } catch (_: Exception) {}
            }
        }

        lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())

        cont.invokeOnCancellation {
            try { lm.removeUpdates(listener) } catch (_: Exception) {}
        }
    }

    /**
     * Reverse geocode coords → human address via OpenStreetMap Nominatim.
     *
     * Previously this called wttr.in (a weather service whose
     * `nearest_area` field we abused as a coarse reverse geocoder). That
     * worked but had problems:
     *   - Precision was COARSE (city level only, never street).
     *   - The "place name" was actually the nearest weather station,
     *     not the actual address - sometimes wrong by miles.
     *   - It was a weather service doing reverse geocoding as a side
     *     effect, which is a hack and could break any time.
     *
     * Nominatim is purpose-built for reverse geocoding: structured data,
     * down to road/house number where available, consistent across regions.
     * Free and unauthenticated (with custom User-Agent and 1 req/sec limit
     * - we comply via [NominatimClient]).
     *
     * The hard-timeout concern that motivated the original wttr.in
     * shortClient setup is preserved: NominatimClient uses the same
     * shortClient internally, so worst case is ~15s wait then null
     * fallback to raw coordinates. Doesn't block photo attaches.
     */
    private suspend fun Location.toLocationInfo(): LocationInfo {
        val address = NominatimClient.reverseGeocode(latitude, longitude)
        return LocationInfo(
            lat = latitude,
            lng = longitude,
            humanAddress = address ?: "%.4f, %.4f".format(latitude, longitude)
        )
    }

    private fun Location.ageMs(): Long {
        return System.currentTimeMillis() - time
    }
}
