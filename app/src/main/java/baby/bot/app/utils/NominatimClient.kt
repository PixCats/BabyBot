package baby.bot.app.utils

import android.net.Uri
import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Shared OpenStreetMap Nominatim client. Centralises the two existing
 * call sites (PhotoMetadataExtractor's reverse-geocode-for-photo-EXIF
 * and ActionTools' forward-geocode-for-navigate-to) plus the new use
 * case in LocationHelper that replaces the wttr.in piggyback for
 * current_location.
 *
 * # Nominatim usage policy notes
 *
 * Nominatim is free and unauthenticated but has a strict usage policy:
 *   - Max 1 request per second (we self-throttle by not batching).
 *   - Custom User-Agent header required (set to "BabyBot/1.0" here).
 *   - Don't hammer it for bulk geocoding (we never do; one lookup per
 *     user action).
 *   - Cache results when possible (callers can cache by lat,lon key).
 *
 * # What this client offers
 *
 *   - [reverseGeocode]: lat,lon → flat human-readable place string
 *     (e.g., "Waste Way, Mitcham, CR4, Surrey, England, United Kingdom").
 *     Used by LocationHelper and PhotoMetadataExtractor.
 *
 *   - [reverseGeocodeDetailed]: lat,lon → structured [NominatimAddress]
 *     with road, neighbourhood, city, postcode, etc as separate fields.
 *     Useful for callers that want to format their own representation
 *     (e.g., LocationHelper-derived synthesised location signal that
 *     the model can use as both display string AND structured data).
 *
 *   - [forwardGeocode]: address string → lat,lon. Used by ActionTools'
 *     navigate_to to resolve "Mitcham" into coordinates for the maps
 *     intent.
 *
 * # Error handling
 *
 * Network errors, parse errors, and HTTP non-2xx are all caught and
 * return null. Callers should fall back to whatever they were doing
 * before (cached value, raw coords, "unknown location" message).
 * Nothing here throws.
 */
object NominatimClient {

    private const val TAG = "NominatimClient"
    private const val USER_AGENT = "BabyBot/1.0"

    // Structured address. All fields optional - Nominatim populates only
    // what's relevant for the location (rural areas may have hamlet but
    // no city, urban areas may have suburb + city but no county, etc).
    data class NominatimAddress(
        val road: String? = null,
        val houseNumber: String? = null,
        val neighbourhood: String? = null,
        val hamlet: String? = null,
        val suburb: String? = null,
        val city: String? = null,
        val postcode: String? = null,
        val county: String? = null,
        val state: String? = null,
        val country: String? = null,
    ) {
        /**
         * Build a flat, comma-separated place name from the structured
         * fields. "Most specific first" ordering: street → neighbourhood/
         * suburb → city → postcode → state → country, capped at 5
         * pieces to keep prompts readable.
         */
        fun toDisplay(): String? {
            val street = listOfNotNull(houseNumber, road)
                .joinToString(" ")
                .takeIf { it.isNotBlank() }
            val pieces = listOfNotNull(
                street,
                neighbourhood ?: hamlet ?: suburb,
                city?.takeIf { it.isNotBlank() },
                postcode,
                state ?: county,
                country?.takeIf { it.isNotBlank() },
            ).distinct()
            return if (pieces.isEmpty()) null
            else pieces.take(5).joinToString(", ")
        }
    }

    /**
     * Reverse geocode lat,lon to a flat display string. Returns null
     * on any failure (logged internally).
     */
    suspend fun reverseGeocode(lat: Double, lon: Double): String? =
        reverseGeocodeDetailed(lat, lon)?.toDisplay()

    /**
     * Reverse geocode lat,lon to a structured [NominatimAddress].
     * Returns null on any failure.
     */
    suspend fun reverseGeocodeDetailed(lat: Double, lon: Double): NominatimAddress? =
        withContext(Dispatchers.IO) {
            try {
                val url = "https://nominatim.openstreetmap.org/reverse?" +
                    "lat=${"%.6f".format(lat)}&lon=${"%.6f".format(lon)}" +
                    "&format=json&zoom=18&addressdetails=1"
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()

                HttpClientHolder.shortClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.d(TAG, "reverse: HTTP ${response.code}")
                        return@withContext null
                    }
                    val body = response.body?.string() ?: return@withContext null
                    parseAddress(body)
                }
            } catch (e: Exception) {
                Log.d(TAG, "reverse failed: ${e.message}")
                null
            }
        }

    /**
     * Forward geocode and return the TOP candidate. Convenience wrapper
     * around [forwardGeocodeAll] for callers that just need one result.
     *
     * @return (lat, lon) of the top result or null if no match.
     */
    suspend fun forwardGeocode(
        query: String,
        near: Pair<Double, Double>? = null,
        bounded: Boolean = false,
    ): Pair<Double, Double>? =
        forwardGeocodeAll(query, near, bounded).firstOrNull()?.let { it.first to it.second }

    /**
     * Forward geocode and return all candidate results.
     *
     * Each result is (lat, lon, display_name) where display_name is the
     * Nominatim-formatted full address string. Empty list on any failure
     * or no matches. Up to 5 results (Nominatim limit per request).
     *
     * Use this when the caller wants to filter / pick / rank multiple
     * candidates themselves - e.g., ActionTools.navigate_to picks the
     * candidate nearest to the user's current location, not necessarily
     * Nominatim's importance-ordered top result.
     */
    suspend fun forwardGeocodeAll(
        query: String,
        near: Pair<Double, Double>? = null,
        bounded: Boolean = false,
        limit: Int = 5,
    ): List<Triple<Double, Double, String>> = withContext(Dispatchers.IO) {
        try {
            val url = buildString {
                append("https://nominatim.openstreetmap.org/search?")
                append("q=").append(Uri.encode(query))
                append("&format=json&limit=").append(limit.coerceIn(1, 40))
                if (near != null) {
                    val (lat, lon) = near
                    val d = 0.9  // ~100km viewbox
                    // Nominatim viewbox format: left,bottom,right,top
                    // left=western lon, bottom=southern lat, right=eastern lon, top=northern lat
                    append("&viewbox=")
                        .append(lon - d).append(",")
                        .append(lat - d).append(",")
                        .append(lon + d).append(",")
                        .append(lat + d)
                    append("&bounded=").append(if (bounded) "1" else "0")
                }
            }
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

            HttpClientHolder.shortClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "forwardAll: HTTP ${response.code}")
                    return@withContext emptyList()
                }
                val body = response.body?.string() ?: return@withContext emptyList()
                val results = JsonParser.parseString(body).asJsonArray
                val candidates = mutableListOf<Triple<Double, Double, String>>()
                for (elem in results) {
                    val obj = elem.asJsonObject
                    val lat = obj.get("lat")?.asString?.toDoubleOrNull()
                    val lon = obj.get("lon")?.asString?.toDoubleOrNull()
                    val name = obj.get("display_name")?.asString ?: ""
                    if (lat != null && lon != null) {
                        candidates.add(Triple(lat, lon, name))
                    }
                }
                candidates
            }
        } catch (e: Exception) {
            Log.d(TAG, "forwardAll failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Parse a Nominatim reverse-response JSON body into a structured
     * [NominatimAddress]. Returns null if the body has no `address`
     * object or fails to parse.
     */
    private fun parseAddress(json: String): NominatimAddress? = try {
        val obj = JsonParser.parseString(json).asJsonObject
        val address: JsonObject = obj.getAsJsonObject("address") ?: return null

        NominatimAddress(
            road = address.get("road")?.asString?.takeIf { it.isNotBlank() },
            houseNumber = address.get("house_number")?.asString
                ?.takeIf { it.isNotBlank() },
            neighbourhood = address.get("neighbourhood")?.asString
                ?.takeIf { it.isNotBlank() },
            hamlet = address.get("hamlet")?.asString?.takeIf { it.isNotBlank() },
            suburb = address.get("suburb")?.asString?.takeIf { it.isNotBlank() },
            city = address.get("city")?.asString
                ?: address.get("town")?.asString
                ?: address.get("village")?.asString,
            postcode = address.get("postcode")?.asString
                ?.takeIf { it.isNotBlank() },
            county = address.get("county")?.asString,
            state = address.get("state")?.asString,
            country = address.get("country")?.asString,
        )
    } catch (e: Exception) {
        Log.d(TAG, "parse failed: ${e.message}")
        null
    }
}
