package baby.bot.app.tools.builtin

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.location.Geocoder
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import baby.bot.app.managers.StateManager
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import baby.bot.app.model.BabyBotState
import baby.bot.app.tools.doubleArg

class OpenAppTool : Tool {
    override val name = "open_app"
    override val description =
        "Launch an installed app on the user's phone by its name or package name (e.g. 'Spotify' or 'com.spotify.music')."
    override val parameters: JsonObject = schema {
        stringParam("query", "App name or package name.", required = true)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val query = args.stringArg("query")?.trim() ?: return "ERROR: missing 'query'"
        val pm = ctx.packageManager

        val launchIntent = runCatching { pm.getLaunchIntentForPackage(query) }.getOrNull()
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(launchIntent)
            // Give the app a moment to actually render before the LLM's
            // next tool call (likely read_screen) tries to inspect it.
            // Without this, the screen dump shows the launcher or splash.
            kotlinx.coroutines.delay(1500)
            return "Opened $query."
        }

        val allApps = pm.getInstalledApplications(0)
        val match = allApps.firstOrNull {
            val label = pm.getApplicationLabel(it).toString()
            label.equals(query, ignoreCase = true) || label.contains(query, ignoreCase = true)
        } ?: return "App '$query' not found."
        val intent = pm.getLaunchIntentForPackage(match.packageName)
            ?: return "App '$query' has no launcher activity."
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        kotlinx.coroutines.delay(1500)
        return "Opened ${pm.getApplicationLabel(match)}."
    }
}


class NavigateToTool : Tool {
    override val name = "navigate_to"
    override val description =
        "Start turn-by-turn driving navigation in Google Maps to a destination. " +
        "There are TWO ways to call this:\n" +
        "  1. With coordinates (PREFERRED when you have them) - pass latitude and " +
        "longitude. Use this when continuing from a previous show_map call, when " +
        "the destination is a unique landmark you know the coords for, or when " +
        "the user wants to go to a place that was just discussed with specific " +
        "coordinates. Bypasses text geocoding entirely so no risk of resolving " +
        "to the 'nearest' wrong thing. The destination string is still required " +
        "as a human-readable label.\n" +
        "  2. With just a destination string - pass an address, a place name, OR " +
        "a chain/brand name like 'Asda', 'Domino's', 'Tesco', 'Starbucks'. " +
        "For chain/brand names, the tool delegates to Google Maps which has the " +
        "best business database for finding the nearest branch. For unique " +
        "landmarks (London Eye, Buckingham Palace, etc), the tool resolves " +
        "coordinates via geocoding. AVOID this mode for unique landmarks - " +
        "prefer Mode 1 with explicit coordinates instead.\n" +
        "Use this whenever the user says 'let's go to X', 'take me to X', " +
        "'navigate to X', 'drive to X', or 'directions to X', or makes a " +
        "follow-up like 'let's go there' after a map was shown - in that case " +
        "use Mode 1 with the coordinates from the previous show_map call."
    override val parameters: JsonObject = schema {
        stringParam(
            "destination",
            "Address, place name, or chain/brand name (e.g. 'Asda', 'Domino's', " +
            "'10 Downing Street', 'London Eye'). Required as a human-readable " +
            "label even when latitude/longitude are also supplied. Pass the " +
            "user's wording verbatim - no need to add 'near me' or a city.",
            required = true
        )
        doubleParam(
            "latitude",
            "Optional latitude in decimal degrees. When provided alongside " +
            "longitude, geocoding is bypassed and navigation goes straight to " +
            "these coordinates. Use this for follow-up requests after show_map " +
            "(pass the same lat/lng that show_map used) and for unique landmarks " +
            "where you know the location.",
            required = false
        )
        doubleParam(
            "longitude",
            "Optional longitude in decimal degrees. Must be supplied together " +
            "with latitude or both are ignored.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val dest = args.stringArg("destination") ?: return "ERROR: missing 'destination'"

        // Mode 1: explicit coordinates supplied. Bypass geocoding entirely
        // and navigate straight to them. This is the path that fixes the
        // "let's go there" → wrong-place bug: when the model previously
        // called show_map(lat, lng, label="London Eye"), it now has the
        // coordinates in conversation context and can pass them straight
        // through here on the follow-up navigation. No text-search round
        // trip, no "nearest" picking, no chance of resolving to an
        // unrelated establishment within the user's locality.
        val latArg = args.doubleArg("latitude")
        val lngArg = args.doubleArg("longitude")

        if (latArg != null && lngArg != null) {
            Log.d(TAG_NAV, "navigate_to: using explicit coords ($latArg, $lngArg) " +
                "for '$dest' (bypassing geocoding)")
            return launchNavigationToCoords(ctx, dest, latArg, lngArg)
        }

        // Mode 2: resolve the destination string via Nominatim +
        // Geocoder fallback. Both chain brands ("Asda") and landmarks
        // ("London Eye") go through geocoding to get exact coordinates,
        // which are needed for the google.navigation: intent that starts
        // turn-by-step voice guidance. Text-based navigation intents
        // (google.navigation:q=Asda) show a disambiguation list instead
        // of starting navigation automatically.
        val coords = resolveCoordinates(ctx, dest)

        if (coords != null) {
            val (lat, lng) = coords
            return launchNavigationToCoords(ctx, dest, lat, lng)
        } else {
            Log.w(TAG_NAV, "navigate_to: could not resolve '$dest' to coordinates")
        }

        // Last resort: try text-based navigation (may show disambiguation
        // list instead of auto-starting turn-by-turn, but better than nothing).
        val navUri = "google.navigation:q=${Uri.encode(dest)}&mode=d"
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(navUri))
                .setPackage("com.google.android.apps.maps")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Navigating to $dest."
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG_NAV, "navigate_to: Google Maps not found for text navigation")
        }
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(navUri))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Navigating to $dest."
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG_NAV, "navigate_to: text navigation fully unavailable")
        }

        // Absolute last resort: geo: scheme. Shows place on map but
        // doesn't auto-start navigation.
        val geoFallback = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(dest)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(geoFallback)
            "Opened maps for $dest."
        } catch (_: ActivityNotFoundException) {
            "No maps app installed."
        }
    }

    /**
     * Launch turn-by-turn navigation to exact coordinates via the
     * google.navigation: intent. Falls back to a generic ACTION_VIEW
     * if Google Maps isn't installed.
     */
    private fun launchNavigationToCoords(
        ctx: Context, dest: String, lat: Double, lng: Double
    ): String {
        Log.d(TAG_NAV, "navigate_to dest='$dest' resolved to $lat,$lng")
        val navUri = "google.navigation:q=$lat,$lng&mode=d"
        val navIntent = Intent(Intent.ACTION_VIEW, Uri.parse(navUri))
            .setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(navIntent)
            Log.d(TAG_NAV, "navigate_to: launched google.navigation with resolved coords")
            return "Navigating to $dest."
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG_NAV, "navigate_to: google.navigation not found, trying without package")
        }
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(navUri))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Navigating to $dest."
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG_NAV, "navigate_to: google.navigation fully unavailable, falling back")
        }
        // Fall back to directions URL with coordinates as destination.
        val url = StringBuilder("https://www.google.com/maps/dir/?api=1")
            .append("&destination=").append(Uri.encode("$lat,$lng"))
            .append("&travelmode=driving")
            .append("&dir_action=navigate")
            .toString()
        return launchMapsUrl(ctx, dest, url)
    }

    /**
     * Fallback for launching a pre-built Maps URL when the navigation
     * intent didn't work. Tries Google Maps package first, then generic.
     */
    private fun launchMapsUrl(ctx: Context, dest: String, url: String): String {
        val dirIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(dirIntent)
            Log.d(TAG_NAV, "navigate_to: launched via directions URL")
            return "Opened directions to $dest."
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG_NAV, "navigate_to: Google Maps not found, trying generic")
        }
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Opened directions to $dest."
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG_NAV, "navigate_to: generic ACTION_VIEW also failed")
        }
        return "Could not open maps for $dest."
    }

    /**
     * Try to resolve a destination string to lat/lng coordinates.
     *
     * Strategy 1: Nominatim (OpenStreetMap) search with a bounded
     * viewbox when the user's location is available. Free, no API key.
     *
     * Strategy 2: Android Geocoder as a local fallback. Less reliable
     * for business names on many devices but works offline.
     */
    private suspend fun resolveCoordinates(
        ctx: Context,
        dest: String
    ): Pair<Double, Double>? {
        // Try cached location first (fast). If unavailable, request a
        // fresh fix (slower but much more reliable for navigation).
        var userLoc: baby.bot.app.utils.LocationHelper.LocationInfo? = try {
            baby.bot.app.utils.LocationHelper.getCurrent(ctx)
        } catch (_: Throwable) { null }

        if (userLoc == null) {
            Log.w(TAG_NAV, "navigate_to: cached location unavailable, requesting fresh fix")
            userLoc = try {
                baby.bot.app.utils.LocationHelper.getCurrentWithFailureReason(ctx).getOrNull()
            } catch (_: Throwable) { null }
        }
        Log.d(TAG_NAV, "navigate_to: userLoc=${userLoc?.let { "${it.lat},${it.lng} (${it.humanAddress})" } ?: "null"}")

        val isLandmark = looksLikeUniqueLandmark(dest)

        // For CHAIN queries with userLoc: consult BOTH Nominatim and the
        // Android Geocoder, then pick the closer branch. Reason: Nominatim's
        // search returns only the top-N (currently 5) results ranked by
        // OSM importance, which can miss the actually-nearest branch when
        // a higher-importance branch sits within the viewbox but further
        // away. The Android Geocoder uses Google's branded-place index,
        // which is more brand-keyword-accurate for chains. Running both
        // and merging by distance gets the best of both data sources.
        //
        // For LANDMARKS or NO-USERLOC queries: cascade as before. There's
        // no distance comparison to make - the "right" landmark is
        // canonical, not nearest. Nominatim's importance ranking handles
        // landmarks correctly; Geocoder is the fallback if Nominatim
        // doesn't find it.
        if (userLoc != null && !isLandmark) {
            val nominatimPick = try {
                geocodeNominatim(dest, userLoc)
            } catch (e: Throwable) {
                Log.w(TAG_NAV, "navigate_to: Nominatim geocoding failed: ${e.message}")
                null
            }
            val geocoderPick = tryGeocoder(ctx, dest, userLoc, isLandmark = false)
            return pickNearerOrEither(userLoc, nominatimPick, geocoderPick)
        }

        // Landmark or no userLoc: cascade (Nominatim first, Geocoder as
        // fallback). Nominatim's importance-ordered top result IS the
        // answer for landmark queries; Geocoder is just a safety net if
        // Nominatim doesn't know the landmark.
        val nominatimPick = try {
            geocodeNominatim(dest, userLoc)
        } catch (e: Throwable) {
            Log.w(TAG_NAV, "navigate_to: Nominatim geocoding failed: ${e.message}")
            null
        }
        if (nominatimPick != null) return nominatimPick

        return tryGeocoder(ctx, dest, userLoc, isLandmark)
    }

    /**
     * Pick the candidate closer to [userLoc] from two optional picks. Logs
     * both distances when both are non-null so a regression in either
     * source is visible in the navigate_to trace.
     */
    private fun pickNearerOrEither(
        userLoc: baby.bot.app.utils.LocationHelper.LocationInfo,
        a: Pair<Double, Double>?,
        b: Pair<Double, Double>?
    ): Pair<Double, Double>? {
        if (a == null && b == null) return null
        if (a == null) return b
        if (b == null) return a
        val distA = haversineKm(userLoc.lat, userLoc.lng, a.first, a.second)
        val distB = haversineKm(userLoc.lat, userLoc.lng, b.first, b.second)
        val winner = if (distA <= distB) "nominatim" else "geocoder"
        Log.d(TAG_NAV, "navigate_to: merged pick - nominatim=${"%.1f".format(distA)}km " +
            "geocoder=${"%.1f".format(distB)}km, chose $winner")
        return if (distA <= distB) a else b
    }

    /**
     * Android Geocoder lookup. Returns coords for the destination, biased
     * toward [userLoc] when supplied and not a landmark. Extracted as a
     * helper so [resolveCoordinates] can call it alongside Nominatim
     * (merge mode for chains) or after it (fallback mode for landmarks).
     *
     * The viewbox sizing (~100km via d=0.9) matches the Nominatim bounded
     * search so both sources operate over the same candidate area.
     */
    private fun tryGeocoder(
        ctx: Context,
        dest: String,
        userLoc: baby.bot.app.utils.LocationHelper.LocationInfo?,
        isLandmark: Boolean
    ): Pair<Double, Double>? {
        // Use buildGeocoderQuery for ALL queries, including chains.
        // The old code did this and it worked: "Tesco, Oxford" gives
        // the Geocoder geographic context that "Tesco" alone doesn't.
        // Many devices' Geocoder can't resolve bare brand names but CAN
        // resolve them with a city/town name appended.
        val query = buildGeocoderQuery(dest, userLoc)

        val geocoder = Geocoder(ctx, java.util.Locale.getDefault())

        // For landmarks: unbounded query (the actual London Eye might
        // be 1000km from the user). For chains: ±100km box around user.
        return try {
            val results = if (userLoc != null && !isLandmark) {
                val lat = userLoc.lat
                val lng = userLoc.lng
                val d = 0.9 // ~100km
                val bounded = geocoder.getFromLocationName(query, 10, lat - d, lng - d, lat + d, lng + d)
                // Some devices/regions return 0 results for bounded Geocoder
                // queries even when stores exist nearby. Retry without the
                // bounding box and pick nearest by haversine.
                if (bounded.isNullOrEmpty()) {
                    Log.w(TAG_NAV, "navigate_to: Geocoder bounded returned 0 for '$query', retrying unbounded")
                    geocoder.getFromLocationName(query, 10)
                } else {
                    Log.d(TAG_NAV, "navigate_to: Geocoder bounded found ${bounded.size} for '$query'")
                    bounded
                }
            } else {
                geocoder.getFromLocationName(query, 5)
            }
            if (!results.isNullOrEmpty()) {
                val pick = when {
                    isLandmark -> results.first()
                    userLoc != null -> results.minByOrNull {
                        haversineKm(userLoc.lat, userLoc.lng, it.latitude, it.longitude)
                    } ?: results.first()
                    else -> results.first()
                }
                Log.d(TAG_NAV, "navigate_to: Geocoder resolved '$dest' → ${pick.latitude},${pick.longitude}" +
                    " (landmark=$isLandmark, ${results.size} candidates)" +
                    (if (userLoc != null) " (${String.format("%.1f", haversineKm(userLoc.lat, userLoc.lng, pick.latitude, pick.longitude))}km away)" else ""))
                results.forEach {
                    Log.d(TAG_NAV, "navigate_to: Geocoder candidate: ${it.featureName} @ ${it.latitude},${it.longitude}" +
                        " addr=${it.getAddressLine(0)}")
                }
                Pair(pick.latitude, pick.longitude)
            } else {
                Log.w(TAG_NAV, "navigate_to: Geocoder returned no results for '$query'")
                null
            }
        } catch (e: Throwable) {
            Log.w(TAG_NAV, "navigate_to: Geocoder failed: ${e.message}")
            null
        }
    }

    /**
     * Build a geocoder query that includes the user's area so "Asda"
     * becomes "Asda, Oxford" — biasing results toward the user's locality.
     *
     * EXCEPTION: when the destination looks like a unique named landmark
     * (London Eye, Buckingham Palace, Heathrow Airport, etc), do NOT
     * append the user's area. That would turn "London Eye" into "London
     * Eye, Oxford" which biases Nominatim away from the actual landmark
     * and toward unrelated nearby establishments. See [looksLikeUniqueLandmark].
     */
    private fun buildGeocoderQuery(
        dest: String,
        userLoc: baby.bot.app.utils.LocationHelper.LocationInfo?
    ): String {
        if (userLoc == null || userLoc.humanAddress.isBlank()) return dest
        if (looksLikeUniqueLandmark(dest)) {
            // Leave the query untouched - we want Nominatim to find the
            // landmark by its canonical name, not by proximity to user.
            Log.d(TAG_NAV, "navigate_to: '$dest' looks like a unique landmark, " +
                "skipping area-append bias")
            return dest
        }
        // humanAddress is like "Green Park, Oxford, Oxfordshire, United Kingdom"
        // or "51.1234, -0.4567" when reverse geocoding failed.
        // Take the most specific area name (second part = town/city).
        val parts = userLoc.humanAddress.split(", ")
        if (parts.size < 2) return dest
        // Skip the first part (neighbourhood) — take the second (town/city).
        val area = parts[1].trim()
        if (area.isBlank() || area.matches(Regex("[-+]?\\d+\\.\\d+"))) return dest
        return "$dest, $area"
    }

    /**
     * Heuristic: does this destination look like a unique named landmark
     * rather than a generic chain/brand?
     *
     * Examples that should return true:
     *   "London Eye", "Buckingham Palace", "Heathrow Airport",
     *   "Tower Bridge", "Big Ben", "The Shard", "Westminster Abbey",
     *   "King's Cross Station", "Trafalgar Square", "Eiffel Tower"
     *
     * Examples that should return false:
     *   "Asda", "Tesco", "Domino's", "Starbucks", "McDonald's",
     *   "10 Downing Street" (specific address - geocoder handles fine,
     *   and area-append is harmless because the address is unambiguous)
     *
     * Conservative bias toward FALSE - if we incorrectly flag "Tesco"
     * as a landmark we'd skip the nearest-branch logic that makes
     * chain navigation actually work. If we incorrectly flag "London
     * Eye" as a chain, we get the bug a user reported. The cost of
     * a false-positive-landmark is "user is shown the most famous
     * Tesco in the world instead of the closest" which never happens
     * because chains aren't called "the Tesco" or "Tesco Bridge".
     */
    private fun looksLikeUniqueLandmark(dest: String): Boolean {
        val d = dest.trim()
        if (d.isEmpty()) return false
        val lower = d.lowercase()

        // "The X" prefix strongly suggests a singular named entity:
        // "the Shard", "the White House", "the Colosseum".
        if (lower.startsWith("the ")) return true

        // Token-suffix matches: words that almost exclusively appear in
        // landmark/transport names. We check the LAST word AND check
        // for these as standalone tokens elsewhere in case ordering
        // varies.
        val landmarkTokens = setOf(
            "airport", "airfield", "aerodrome",
            "station", "terminus",
            "palace", "castle", "abbey", "cathedral", "basilica",
            "temple", "shrine", "synagogue", "mosque",
            "tower", "bridge",
            "stadium", "arena", "coliseum", "colosseum",
            "museum", "gallery", "library", "observatory",
            "square", "circus", "plaza",  // Trafalgar Square, Piccadilly Circus
            "park", "gardens",  // Hyde Park (note: false positive risk for "car park")
            "eye",  // The Eye, London Eye
            "monument", "memorial", "cenotaph",
            "pier", "wharf", "harbour", "harbor",
            "university", "college",
            "embassy", "consulate"
        )
        val tokens = lower.split(Regex("\\s+"))
        for (t in tokens) {
            // Strip trailing punctuation/possessives
            val cleaned = t.trimEnd(',', '.', '\'', 's')
            if (cleaned in landmarkTokens) return true
        }

        return false
    }

    /**
     * Resolve a destination via Nominatim (OpenStreetMap) geocoding.
     *
     * Requests multiple results and picks the one closest to the user's
     * current location, so "Asda" resolves to the nearest branch rather
     * than the most "important" one an hour away.
     */
    private suspend fun geocodeNominatim(
        dest: String,
        userLoc: baby.bot.app.utils.LocationHelper.LocationInfo?
    ): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        val isLandmark = looksLikeUniqueLandmark(dest)

        // Landmark path: unbounded search, Nominatim importance-sorted.
        // A user in Oxford asking for "Edinburgh Castle" should not have
        // results restricted to a 100km box — the castle is 600km north.
        // Landmarks are canonical places; the most important result IS
        // the right one.
        if (isLandmark) {
            Log.d(TAG_NAV, "navigate_to: landmark path - unbounded search, " +
                "Nominatim importance-sorted (skipping nearest-pick)")
            return@withContext searchNominatim(
                dest, userLoc, bounded = false, isLandmark = true
            )
        }

        // Chain/branch path: cascade search matching the old working code.
        // Area-suffixed query first ("Tesco, Oxford") because it biases
        // Nominatim toward local results. Brand-only ("Tesco") as fallback
        // for when the area name doesn't match any indexed branches.
        //
        //   1. Brand + area ("Tesco, Oxford") + bounded viewbox → nearest
        //   2. Brand only ("Tesco") + bounded viewbox → fallback
        //   3. Unbounded → last resort (rural areas)
        val areaQuery = buildGeocoderQuery(dest, userLoc)

        // Step 1: area-suffixed bounded search (the query the old code used)
        if (userLoc != null && areaQuery != dest) {
            val withArea = searchNominatim(
                areaQuery, userLoc, bounded = true, isLandmark = false
            )
            if (withArea != null) {
                Log.d(TAG_NAV, "navigate_to: Nominatim chain hit (with-area, bounded)")
                return@withContext withArea
            }
        }

        // Step 2: brand-only bounded search (for chains whose area isn't
        // in Nominatim's index, or where the area name causes a mismatch)
        if (userLoc != null) {
            val noArea = searchNominatim(
                dest, userLoc, bounded = true, isLandmark = false
            )
            if (noArea != null) {
                Log.d(TAG_NAV, "navigate_to: Nominatim chain hit (no-area, bounded)")
                return@withContext noArea
            }
        }

        // Step 3: unbounded search — last resort for rural areas.
        searchNominatim(areaQuery, userLoc, bounded = false, isLandmark = false)
    }

    /**
     * Single Nominatim search attempt. When [isLandmark] is true, the
     * picker takes Nominatim's first result (sorted by their importance
     * score - the actual famous landmark wins). When false, the picker
     * takes the result closest to [userLoc] - the nearest chain branch.
     *
     * HTTP + parse delegated to [NominatimClient.forwardGeocodeAll];
     * picker logic stays here because it's navigate_to-specific.
     */
    private suspend fun searchNominatim(
        query: String,
        userLoc: baby.bot.app.utils.LocationHelper.LocationInfo?,
        bounded: Boolean,
        isLandmark: Boolean
    ): Pair<Double, Double>? {
        val near = userLoc?.let { it.lat to it.lng }
        val candidates = baby.bot.app.utils.NominatimClient.forwardGeocodeAll(
            query = query,
            near = near,
            bounded = bounded,
            // For chain searches, request many more candidates than the
            // default 5. Nominatim sorts by OSM importance which doesn't
            // correlate with distance, so the top-5 often misses the
            // actually-nearest branch (high-importance branches farther
            // away outrank low-importance branches close by). With a
            // bigger pool the haversine picker downstream can find the
            // real nearest. For landmarks, keep the default - Nominatim's
            // first result by importance IS the right answer.
            limit = if (isLandmark) 5 else 50,
        )
        if (candidates.isEmpty()) {
            Log.d(TAG_NAV, "navigate_to: Nominatim returned 0 results " +
                "(bounded=$bounded) for '$query'")
            return null
        }

        Log.d(TAG_NAV, "navigate_to: Nominatim returned ${candidates.size} results " +
            "(bounded=$bounded, limit=${if (isLandmark) 5 else 50}) for '$query'")

        val pick = when {
            isLandmark -> {
                // Nominatim sorts results by importance score by default.
                // For landmarks the top result IS the answer - "London Eye"
                // returns the actual London Eye at index 0, not whatever
                // is nearest to the user.
                candidates.first()
            }
            userLoc != null -> {
                candidates.minByOrNull {
                    haversineKm(userLoc.lat, userLoc.lng, it.first, it.second)
                } ?: candidates.first()
            }
            else -> candidates.first()
        }

        Log.d(TAG_NAV, "navigate_to: Nominatim picked '${pick.third}' at ${pick.first},${pick.second}" +
            " (landmark=$isLandmark)" +
            (if (userLoc != null) " (${String.format("%.1f", haversineKm(userLoc.lat, userLoc.lng, pick.first, pick.second))}km away)" else ""))
        return Pair(pick.first, pick.second)
    }

    /** Haversine distance in kilometres between two lat/lng points. */
    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0 // Earth radius in km
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        val c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
        return r * c
    }

    companion object {
        private const val TAG_NAV = "NavigateToTool"
    }
}

class SetAlarmTool : Tool {
    override val name = "set_alarm"
    override val description = "Set a one-off alarm at a specific hour and minute."
    override val parameters: JsonObject = schema {
        intParam("hour", "Hour (0-23).", required = true)
        intParam("minute", "Minute (0-59).", required = true)
        stringParam("label", "Optional alarm label.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val hour = args.intArg("hour") ?: return "ERROR: missing 'hour'"
        val minute = args.intArg("minute") ?: return "ERROR: missing 'minute'"
        val label = args.stringArg("label")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            "Alarm set for %02d:%02d%s".format(hour, minute,
                if (label.isNullOrBlank()) "" else " ($label)")
        } catch (_: ActivityNotFoundException) {
            "No alarm app installed."
        }
    }
}

class SetTimerTool : Tool {
    override val name = "set_timer"
    override val description = "Set a countdown timer for a given number of seconds."
    override val parameters: JsonObject = schema {
        intParam("seconds", "Duration in seconds.", required = true)
        stringParam("label", "Optional timer label.", required = false)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val secs = args.intArg("seconds") ?: return "ERROR: missing 'seconds'"
        val label = args.stringArg("label") ?: "BabyBot timer"
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, secs)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            "Timer set for ${secs}s."
        } catch (_: ActivityNotFoundException) {
            "No clock app with timer support."
        }
    }
}

class TakePhotoTool : Tool {
    override val name = "take_photo"
    override val description = "Open the camera so the user can take a photo."
    override val parameters: JsonObject = schema { /* no args */ }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            "Camera opened."
        } catch (_: ActivityNotFoundException) {
            "No camera app installed."
        }
    }
}
