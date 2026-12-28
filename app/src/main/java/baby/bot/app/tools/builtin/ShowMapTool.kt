package baby.bot.app.tools.builtin

import android.content.Context
import android.util.Log
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.MessageRole
import baby.bot.app.model.PhotoMetadata
import baby.bot.app.tools.Tool
import baby.bot.app.tools.doubleArg
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.MapImageGenerator
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val LATEST_IMAGE_LOOKBACK = 3

private fun findLatestImageMetadata(): List<PhotoMetadata?>? {
    val msgs = StateManager.messages.value
    var userSeen = 0
    for (msg in msgs.asReversed()) {
        if (msg.role != MessageRole.USER) continue
        if (msg.isHiddenFromChat) continue
        userSeen++
        if (msg.images.isNotEmpty() && msg.imageMetadata.isNotEmpty()) {
            return msg.imageMetadata
        }
        if (userSeen >= LATEST_IMAGE_LOOKBACK) return null
    }
    return null
}

/**
 * Generate and display an OpenStreetMap image for a given location.
 *
 * The model can use this tool to show the user a map when they ask
 * "show me where this was taken", "show me a map of Paris", etc.
 * The map appears as an assistant message with a tappable image.
 *
 * Two ways to specify the location:
 *  1. Explicit `latitude`/`longitude` — for any location
 *  2. `image_index` — use GPS from the user's attached photo
 *
 * Follows the same pattern as [GenerateImageTool]: creates an
 * ASSISTANT-role ChatMessage with the image, then returns a
 * short confirmation text for the LLM.
 */
class ShowMapTool : Tool {
    override val name = "show_map"
    override val description =
        "Generate and display a map image centered on a location. " +
        "Use this when the user asks to see a map, AND proactively when you " +
        "answer a 'where was this taken' / 'where is this' question using GPS " +
        "metadata — always follow up a GPS-based location answer with a " +
        "show_map call so the user can see the map. You can pass explicit " +
        "latitude/longitude, reference GPS data from an attached photo " +
        "using image_index, or pass nothing to show the user's CURRENT " +
        "location. The map appears as a tappable image. " +
        "\n\n" +
        "CURRENT LOCATION MAPS ('show me where I am' / 'show me a map of here'): " +
        "call show_map with NO latitude/longitude AND no image_index. The " +
        "tool will fetch the user's current GPS automatically. Pass a 'label' " +
        "matching what get_current_location returned for a nicer caption. " +
        "Use zoom 15 by default, 17 for street-level. Do NOT call " +
        "get_current_location FIRST just to read coords - this tool handles " +
        "the GPS fetch internally, saving a tool round.\n" +
        "\n" +
        "PHOTO-ANCHORED MAPS: when the user attached a " +
        "photo with GPS, you have an exact point and the user wants to see " +
        "WHERE THE PHOTO WAS TAKEN at building level — not a wide overview. " +
        "Use zoom 17 by default, zoom 18 if user says 'exact spot' / 'show " +
        "me closer'. Do NOT use zoom 15 or lower for a photo's GPS - the " +
        "tool will auto-bump to 17 because zoom 15 gives a 5km-wide view " +
        "where the photo's location is just a pin in a sea of streets.\n" +
        "\n" +
        "CHOOSING ZOOM more generally:\n" +
        "  • Photo with EXIF GPS / 'where was this taken'   → 17 (default)\n" +
        "  • 'show me exact spot' / 'this building'         → 18 or 19\n" +
        "  • 'where am I' / 'show me a map of here'         → 15 (default)\n" +
        "  • 'where is the London Eye?' (named landmark)    → 15\n" +
        "  • 'where is [neighborhood / business]?'          → 14-15\n" +
        "  • 'show me Paris' / 'show me the city'           → 12-13\n" +
        "  • 'show me the region / country'                 → 8-10\n" +
        "\n" +
        "Follow-up handling: if the user says 'closer' / 'zoom in' / 'more " +
        "detail' after a previous map, call show_map again at +2 zoom. If " +
        "they say 'wider' / 'zoom out' / 'show me more area', call at -2 " +
        "zoom. If they say a specific level ('zoom to 18') use that exactly. " +
        "Previous maps stay visible, the new one is added as a separate " +
        "message — both remain in the chat."
    override val parameters: JsonObject = schema {
        doubleParam(
            "latitude",
            "Latitude in decimal degrees (e.g. 51.5074 for London). Required if not using image_index.",
            required = false
        )
        doubleParam(
            "longitude",
            "Longitude in decimal degrees (e.g. -0.1278 for London). Required if not using image_index.",
            required = false
        )
        intParam(
            "image_index",
            "Which attached photo's GPS to use (0-based). Use 0 for the first image. Only works if the photo has GPS metadata. Ignored if latitude/longitude are both provided.",
            required = false
        )
        intParam(
            "zoom",
            "OSM zoom level 1-19. For a PHOTO with EXIF GPS, use 17 (default for " +
            "photo-anchored maps) or 18-19 for 'exact spot'. For LANDMARK queries " +
            "('where is X?') use 15. Quick reference: 19=single building, " +
            "18=building+entry, 17=few buildings+streets, 15=landmark+neighborhood, " +
            "13=small city, 10=region. NOTE: for photo-anchored calls, any value " +
            "below 17 will be auto-bumped to 17 - so just pick 17+ to begin with.",
            required = false
        )
        stringParam(
            "label",
            "Short place name for the confirmation text (e.g. 'City of London', 'Paris'). Optional.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val explicitLat = args.doubleArg("latitude")
        val explicitLon = args.doubleArg("longitude")
        val imageIndex = args.intArg("image_index") ?: 0
        val zoom = args.intArg("zoom") ?: 15
        val label = args.stringArg("label")

        // Validate zoom range
        if (zoom < 1 || zoom > 19) {
            return "Invalid zoom level $zoom. Must be between 1 and 19."
        }

        val lat: Double
        val lon: Double

        if (explicitLat != null && explicitLon != null) {
            lat = explicitLat
            lon = explicitLon
        } else {
            // Try to get GPS from attached photo metadata first. If no
            // photo is attached, or the attached photo lacks GPS,
            // fall back to the user's CURRENT device location. This
            // covers the "show me where I am" case: the model called
            // get_current_location (which only returns a text address,
            // no coords) and is now trying to show that location on a
            // map - without this fallback the call would fail with
            // "no attached photo" even though the user's coords are
            // available via LocationHelper.
            val metadataList = findLatestImageMetadata()
            val photoMeta = metadataList?.getOrNull(imageIndex)
            val photoLat = photoMeta?.lat
            val photoLon = photoMeta?.lon

            if (photoLat != null && photoLon != null) {
                lat = photoLat
                lon = photoLon
            } else {
                // No usable photo GPS - fall back to current location.
                // Use the fast/cached path (getCurrent, not getCurrentWithFailureReason)
                // because show_map is a UI affordance, not a precise-location
                // requirement - a cached fix from the last few minutes is fine.
                val currentLoc = baby.bot.app.utils.LocationHelper.getCurrent(ctx)
                if (currentLoc == null) {
                    // Tailor the error to which path the model attempted.
                    return if (metadataList == null) {
                        "Couldn't show a map: no explicit coordinates, no attached " +
                            "photo with GPS, and the user's current location isn't " +
                            "available. Ask the user where they want to see on the map, " +
                            "or check that location services are enabled."
                    } else if (photoMeta == null) {
                        "image_index $imageIndex is out of range - the user has " +
                            "${metadataList.size} attached image(s). Tried current " +
                            "location as a fallback but it wasn't available either."
                    } else {
                        "Image #$imageIndex has no GPS coordinates. Tried current " +
                            "location as a fallback but it wasn't available either."
                    }
                }
                lat = currentLoc.lat
                lon = currentLoc.lng
                Log.i("ShowMapTool", "Falling back to current GPS location: $lat,$lon")
            }
        }

        Log.i("ShowMapTool", "Generating map: lat=$lat lon=$lon zoom=$zoom label=$label")

        // Defensive zoom override for photo-anchored maps.
        //
        // Why this exists: small models (Gemma 3n E2B in particular) often
        // pick zoom 15 even for queries where the input is a photo with
        // exact GPS coordinates - because zoom 15 is the schema default
        // and they don't read the detailed "use zoom 17 for photo locations"
        // guidance in the description. But zoom 15 for a photo is wrong: it
        // gives a 4-5km wide view of "the general area" when the user clearly
        // wants to see WHERE the photo was taken at building level.
        //
        // Detection: this call is photo-anchored if EITHER
        //   (a) the model passed image_index (looked up GPS from a photo), or
        //   (b) the explicit lat/lon are within ~100m of any recently-
        //       attached photo's GPS. The model often reads coords from the
        //       auto-context block and passes them as literal lat/lon - the
        //       coord-proximity check catches that case.
        //
        // If both true (photo-anchored AND zoom < 17), bump to 17. The
        // user can still ask "zoom out" / "show me wider" to drop back
        // down - that follow-up explicitly says "wider" so won't trigger
        // the bump on the second call.
        val isPhotoAnchored = run {
            // image_index path: model explicitly said "use the photo's GPS"
            if (explicitLat == null || explicitLon == null) return@run true
            // explicit-coords path: check coord proximity to recent photos
            val photoMetas = findLatestImageMetadata() ?: return@run false
            photoMetas.any { meta ->
                meta?.lat != null && meta.lon != null &&
                    kotlin.math.abs(meta.lat - lat) < 0.001 &&
                    kotlin.math.abs(meta.lon - lon) < 0.001
            }
        }
        val effectiveZoom = if (isPhotoAnchored && zoom < 17) {
            Log.i(
                "ShowMapTool",
                "Bumping zoom $zoom → 17 (photo-anchored, was too wide for " +
                    "a building-level view)"
            )
            17
        } else {
            zoom
        }

        // Pick the grid size based on (effective) zoom level. The OSM website
        // at zoom 19 shows a ~10m scale bar; our old 4x4 grid at the same
        // zoom showed ~300m, because we were stitching 16 tiles where the
        // user expected to see roughly 1-4 tiles of area. Match the OSM
        // website's apparent scale by shrinking the grid as zoom increases:
        //
        //   zoom 18-19 (building / single address) → 2x2 (4 tiles, ~150-300m)
        //   zoom 16-17 (street / few blocks)       → 3x3 (9 tiles, ~450m-1km)
        //   zoom 13-15 (district / city)           → 4x4 (16 tiles, multiple km)
        //   zoom ≤12  (region / country)           → 5x5 (25 tiles)
        //
        // Tile downloads are still rate-limited at 500ms/tile, so smaller grids
        // also generate maps faster: 2x2 = 1.5s vs 4x4 = 7.5s. Smaller is
        // better in every dimension for high-zoom queries.
        val grid = when {
            effectiveZoom >= 18 -> 2
            effectiveZoom >= 16 -> 3
            effectiveZoom >= 13 -> 4
            else -> 5
        }
        Log.d("ShowMapTool", "Using grid=$grid (${grid * grid} tiles) for zoom=$effectiveZoom")

        // Map generation does blocking HTTP + Thread.sleep — must run on IO.
        val mapBase64 = withContext(Dispatchers.IO) {
            MapImageGenerator.generateMapImage(lat, lon, effectiveZoom, grid = grid)
        } ?: return "Failed to generate map image. The map tile server may be unavailable — try again later."

        // Create ASSISTANT message with the map image (same pattern as GenerateImageTool)
        // Mark isMapMessage=true so the chat renderer draws this image at the
        // bigger, properly-fitted map size instead of the 96dp thumbnail used
        // for user attachments and other assistant images.
        val msg = ChatMessage(
            role = MessageRole.ASSISTANT,
            content = "",
            images = listOf(mapBase64),
            isMapMessage = true
        )
        StateManager.addMessage(ctx, msg)

        val locationText = label ?: "%.4f, %.4f".format(lat, lon)
        return "Map shown (zoom $effectiveZoom, $locationText). The user can see and tap the map image. " +
            "Briefly acknowledge it — the user can see the map directly."
    }
}