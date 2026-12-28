package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.HttpClientHolder
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.LocationHelper
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.net.URLEncoder

/**
 * Weather via wttr.in - free, no API key, takes either a place name or lat,lng.
 * Returns a concise plain-text summary the LLM can rephrase to the user.
 */
class GetWeatherTool : Tool {
    override val name = "get_weather"
    override val description =
        "Get the current weather and short forecast for a named place. " +
        "Pass the place as the 'location' argument (e.g. 'London', 'Paris', 'Oxford, UK'). " +
        "For the user's CURRENT area: do NOT call this tool directly. " +
        "Call get_current_location FIRST to resolve where they are, then pass " +
        "the returned place name to this tool. Two reasons: " +
        "(1) it shows the user Android's location indicator so they see why " +
        "the phone is reading location, " +
        "(2) wttr.in gives better results for a named place than raw lat/lng. " +
        "Examples: " +
        "'weather in Paris' -> call get_weather(location='Paris') directly. " +
        "'what's the weather now / here / outside' -> call get_current_location first, " +
        "THEN get_weather with the returned place name."
    override val parameters: JsonObject = schema {
        stringParam("location", "Place name. Leave empty to use current GPS location.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val location = args.stringArg("location")?.trim()

        // Resolve query: use supplied location, or fall back to GPS.
        // Two-stage GPS fallback:
        //   1) Try a fresh fix via getCurrentWithFailureReason. This asks
        //      Fused Location for a real-time fix, which means the user
        //      sees Android's location icon flash and the weather is
        //      based on actual current position - useful when the user
        //      has moved (commuting, travelling, just got home).
        //   2) If fresh fails (no fix available, GPS slow, indoors with
        //      poor signal), fall back to getCurrent which accepts the
        //      most recent cached fix. Better stale-but-close than no
        //      weather at all.
        // Only return an outright error if even the cached path returns
        // nothing - usually means the user has never granted location
        // or has location services disabled.
        val query = if (!location.isNullOrBlank()) {
            location
        } else {
            val freshResult = LocationHelper.getCurrentWithFailureReason(ctx)
            val loc = freshResult.getOrNull() ?: LocationHelper.getCurrent(ctx)
            if (loc == null) {
                return "No location provided and couldn't get GPS fix. Ask the user where they want the weather for."
            }
            "${loc.lat},${loc.lng}"
        }

        return fetchWeather(simplifyForWeatherGeocoder(query))
    }

    /**
     * Simplify an over-specific reverse-geocoded address into something
     * wttr.in's geocoder handles reliably.
     *
     * Why we need this: get_current_location returns the full Nominatim
     * reverse-geocode string, e.g.:
     *
     *     "Maple Drive, Green Park, Oxfordshire, AB1 2CD, England"
     *
     * Passing all of that to wttr.in confuses its geocoder. It picks the
     * nearest large place it KNOWS that loosely matches, which can be a
     * different neighbourhood from where the user actually is (real bug:
     * the address above resolved to "Northfield" because wttr.in didn't
     * recognise "Maple Drive" or the postcode and reached for its closest
     * known place name).
     *
     * Strategy:
     *   1. Strip postcode-like segments: a segment ≤ 8 trimmed chars that
     *      contains at least one digit. Catches UK ("AB1 2CD"), US
     *      ("62701", "62701-1234"), Canada ("M5V 3A8") postcodes without
     *      eating real address components like "10 Downing Street" (too
     *      long), "Apartment 4" (too long with the word), or street
     *      numbers stuck to a street name in the same segment.
     *   2. If the result still has 4+ segments, drop the most-specific
     *      (first) segment until we're down to 3. The first segment is
     *      usually a street, building, or ultra-local area that wttr.in
     *      doesn't know.
     *
     * Inputs that pass through unchanged:
     *   - "Paris" → "Paris" (1 segment, no postcode)
     *   - "London, UK" → "London, UK" (2 segments, no postcode)
     *   - "Oxford, Oxfordshire, England" → unchanged (3 segments)
     *   - "51.5,-0.12" → unchanged (lat/lng, no commas treated specially)
     *
     * Inputs that get simplified:
     *   - "Maple Drive, Green Park, Oxfordshire, AB1 2CD, England"
     *     → strip "AB1 2CD" → 4 segments → drop "Maple Drive" →
     *     "Green Park, Oxfordshire, England"
     */
    private fun simplifyForWeatherGeocoder(raw: String): String {
        // If the input looks like a raw lat/lng (matches lat,lng pattern
        // with no other commas), return as-is. The GPS-fallback path in
        // execute() builds exactly this shape.
        if (raw.matches(Regex("""\s*-?\d+(\.\d+)?\s*,\s*-?\d+(\.\d+)?\s*"""))) {
            return raw
        }

        val segments = raw.split(",").map { it.trim() }.filter { it.isNotBlank() }

        // Step 1: drop postcode-like segments. Threshold ≤ 8 chars
        // because UK postcodes are up to 7 + a space, US zip+4 is 10
        // (which we tolerate as a near edge case - it'll just stay in,
        // which is fine because wttr.in does understand US ZIPs).
        val withoutPostcodes = segments.filterNot { seg ->
            seg.length <= 8 && seg.any { it.isDigit() }
        }

        // Step 2: trim from the front if still too detailed.
        val simplified = if (withoutPostcodes.size >= 4) {
            withoutPostcodes.drop(withoutPostcodes.size - 3)
        } else {
            withoutPostcodes
        }

        // Safety: if we simplified down to nothing (shouldn't happen but
        // pathological inputs are real), fall back to the original.
        return if (simplified.isEmpty()) raw else simplified.joinToString(", ")
    }

    private suspend fun fetchWeather(query: String): String = withContext(Dispatchers.IO) {
        try {
            val url = "https://wttr.in/${URLEncoder.encode(query, "UTF-8")}?format=j1"
            val request = Request.Builder().url(url).get().build()

            HttpClientHolder.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext "Weather service returned HTTP ${response.code}. Try again later."
                }
                val body = response.body?.string() ?: return@withContext "Empty weather response."
                formatWeather(body)
            }
        } catch (e: Exception) {
            "Couldn't reach the weather service: ${e.message}"
        }
    }

    private fun formatWeather(json: String): String {
        return try {
            val obj = JsonParser.parseString(json).asJsonObject

            // Current conditions
            val current = obj.getAsJsonArray("current_condition")?.firstOrNull()?.asJsonObject
            val area = obj.getAsJsonArray("nearest_area")?.firstOrNull()?.asJsonObject

            val location = area?.let {
                val name = it.getAsJsonArray("areaName")?.firstOrNull()?.asJsonObject?.get("value")?.asString
                val region = it.getAsJsonArray("region")?.firstOrNull()?.asJsonObject?.get("value")?.asString
                val country = it.getAsJsonArray("country")?.firstOrNull()?.asJsonObject?.get("value")?.asString
                listOfNotNull(name, region, country).distinct().joinToString(", ")
            } ?: "location"

            val tempC = current?.get("temp_C")?.asString
            val feelsC = current?.get("FeelsLikeC")?.asString
            val desc = current?.getAsJsonArray("weatherDesc")?.firstOrNull()?.asJsonObject?.get("value")?.asString
            val windKph = current?.get("windspeedKmph")?.asString
            val humidity = current?.get("humidity")?.asString

            // Next-days forecast (min/max + description)
            val days = obj.getAsJsonArray("weather")
            val forecast = buildList {
                days?.take(3)?.forEachIndexed { idx, el ->
                    val d = el.asJsonObject
                    val date = d.get("date")?.asString
                    val minT = d.get("mintempC")?.asString
                    val maxT = d.get("maxtempC")?.asString
                    val dayDesc = d.getAsJsonArray("hourly")?.get(4)?.asJsonObject  // mid-day
                        ?.getAsJsonArray("weatherDesc")?.firstOrNull()?.asJsonObject?.get("value")?.asString
                    val label = when (idx) {
                        0 -> "Today"
                        1 -> "Tomorrow"
                        else -> date ?: "Day ${idx + 1}"
                    }
                    add("$label: ${minT}-${maxT}°C, $dayDesc")
                }
            }.joinToString("; ")

            buildString {
                append("Weather in $location: ")
                append("$desc, ${tempC}°C (feels like ${feelsC}°C). ")
                append("Wind ${windKph} km/h, humidity ${humidity}%. ")
                if (forecast.isNotBlank()) append("Forecast - $forecast.")
            }
        } catch (e: Exception) {
            "Got weather data but couldn't parse it: ${e.message}"
        }
    }
}
