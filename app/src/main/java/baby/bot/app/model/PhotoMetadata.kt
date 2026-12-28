package baby.bot.app.model

/**
 * EXIF / camera metadata extracted from a user-attached image.
 *
 * # Why this exists separately from AttachedFile / ChatMessage.images
 *
 * Image attachments in BabyBot are stored as base64-encoded JPEG strings.
 * The compression step that creates that base64 strips ALL EXIF data
 * (Bitmap.compress writes a fresh JPEG file with no metadata). To preserve
 * useful EXIF (GPS, capture date, device) we read it from the ORIGINAL
 * source URI before the compression pipeline runs, and stash it here.
 *
 * # Why all fields are nullable
 *
 * EXIF is wildly variable in the wild:
 *  - Photos from social media: usually all stripped → all fields null
 *  - Screenshots: usually no GPS / no device / has date → partial
 *  - Photos from a phone camera with location off: device + date, no GPS
 *  - Photos from a DSLR: device + date + camera settings, GPS only if set
 *  - Edited photos: software field present, GPS often preserved
 *
 * Treat every field as best-effort. Code that consumes this should be
 * comfortable with all-null and handle it as "no useful metadata."
 *
 * # The "useful data" question
 *
 * If a user attaches a screenshot of a video-game controller and asks
 * "what model is this", we don't want to feed the model GPS coordinates
 * from when the screenshot was saved (which probably aren't even there,
 * but if they are they're irrelevant). [hasUsefulData] returns false for
 * images that look like they're NOT personal photos, so the tool that
 * exposes this to the LLM can skip emitting noise.
 */
data class PhotoMetadata(
    /** Latitude in decimal degrees, e.g. 57.3229 for Loch Ness. Null if absent. */
    val lat: Double? = null,
    /** Longitude in decimal degrees, e.g. -4.4244 for Loch Ness. Null if absent. */
    val lon: Double? = null,
    /** GPS horizontal accuracy in meters, if the camera recorded it. Often null. */
    val gpsAccuracyMeters: Float? = null,

    /**
     * Reverse-geocoded human place name, best-effort via Android Geocoder.
     * Examples: "Loch Ness, Inverness-shire, Scotland", "Eiffel Tower, Paris".
     * Null if no GPS, geocoder unavailable, or geocode returned nothing.
     */
    val placeName: String? = null,

    /** When the photo was taken, formatted as "YYYY-MM-DD HH:MM:SS" or similar. */
    val dateTaken: String? = null,

    /** Camera/phone manufacturer, e.g. "samsung", "Apple", "Canon". */
    val deviceMake: String? = null,
    /** Camera/phone model, e.g. "SM-S911B", "iPhone 14", "Canon EOS R5". */
    val deviceModel: String? = null,

    /**
     * Editing software footprint, e.g. "Adobe Photoshop 24.0", "Snapseed".
     * Presence suggests the image has been processed and may not be the
     * original capture - useful context for matching but rarely useful
     * for "where was this taken" type questions.
     */
    val software: String? = null,

    /**
     * Device's current latitude at attach time, fetched from LocationHelper.
     * Null if location permission not granted, services off, or no fix.
     *
     * # Distinct from [lat] / [lon] (EXIF GPS) on purpose
     *
     * EXIF GPS is "where the camera was when the shutter clicked". Device
     * location is "where the user was when they hit the attach button".
     * These differ in important cases:
     *   - User browses an old photo from their gallery → EXIF GPS may be
     *     elsewhere (or absent), device location is now.
     *   - User picks a photo through Android's Photo Picker → EXIF GPS is
     *     stripped by the picker, but PhotoMetadataExtractor recovers it via
     *     MediaStore.setRequireOriginal(). Device location is also available
     *     as a secondary signal.
     *   - User uses the in-app camera button → EXIF GPS and device location
     *     should agree (photo just taken, here).
     *
     * Surfacing both lets the model reason about the difference. For the
     * common case where the user attaches a photo of where they are
     * RIGHT NOW, device location is the
     * answer to "where is this?" even when EXIF GPS is gone.
     */
    val deviceLat: Double? = null,
    /** Device's current longitude at attach time. See [deviceLat]. */
    val deviceLon: Double? = null,
    /**
     * Reverse-geocoded human place name for the device's current
     * location at attach time, e.g. "10 Maple Drive, Oxford AB1 2CD, UK".
     * Produced by LocationHelper's geocoder, not our own. Null if no
     * device location or geocoder unavailable.
     */
    val devicePlaceName: String? = null
) {

    /**
     * Does this metadata contain anything worth surfacing to the model?
     *
     * Returns true if we have AT LEAST ONE of: GPS coords, capture date,
     * or device info. Returns false for completely-empty metadata
     * (typical for downloads / web images / screenshots from social apps).
     *
     * This is the "don't pollute the model's context with noise" filter
     * is for: with an 8-bit controller image, EXIF is empty,
     * tool returns "no useful metadata", model doesn't waste tokens
     * reasoning about phantom GPS.
     */
    fun hasUsefulData(): Boolean {
        return lat != null || lon != null
                || dateTaken != null
                || deviceMake != null || deviceModel != null
                || deviceLat != null || deviceLon != null
    }

    /**
     * Format the metadata as a short text block for the LLM to read.
     *
     * Deliberately kept low-key and neutral - we don't want the model
     * over-weighting metadata for queries where it's irrelevant.
     * Returns null if there's no useful data to report (so the tool can
     * cleanly fall through to "no metadata available").
     */
    fun toModelPromptText(): String? {
        if (!hasUsefulData()) return null
        return buildString {
            if (lat != null && lon != null) {
                append("GPS (from photo EXIF): ")
                append("%.4f".format(lat))
                append(if (lat >= 0) "°N" else "°S")
                append(", ")
                append("%.4f".format(kotlin.math.abs(lon)))
                append(if (lon >= 0) "°E" else "°W")
                if (placeName != null) {
                    append(" (")
                    append(placeName)
                    append(")")
                }
                if (gpsAccuracyMeters != null) {
                    append(" ±")
                    append(gpsAccuracyMeters.toInt())
                    append("m")
                }
                append("\n")
            }
            if (deviceLat != null && deviceLon != null) {
                append("User's device location when attaching: ")
                append("%.4f".format(deviceLat))
                append(if (deviceLat >= 0) "°N" else "°S")
                append(", ")
                append("%.4f".format(kotlin.math.abs(deviceLon)))
                append(if (deviceLon >= 0) "°E" else "°W")
                if (devicePlaceName != null) {
                    append(" (")
                    append(devicePlaceName)
                    append(")")
                }
                // Hint to the model about how to use this vs photo EXIF GPS.
                // When EXIF GPS exists, we already have a "where the photo was
                // taken" signal and don't need this much. When EXIF GPS doesn't
                // exist (picker-stripped, web image, screenshot, etc.) this is
                // often the best location signal available - the model should
                // weigh it against the visual content to decide if the photo
                // depicts the user's current surroundings or somewhere else.
                if (lat == null || lon == null) {
                    append(" — photo EXIF GPS unavailable, " +
                        "use this if the image looks like the user's surroundings")
                }
                append("\n")
            }
            if (dateTaken != null) {
                append("Date taken: ")
                append(dateTaken)
                append("\n")
            }
            if (deviceMake != null || deviceModel != null) {
                append("Device: ")
                append(listOfNotNull(deviceMake, deviceModel).joinToString(" "))
                append("\n")
            }
            if (software != null) {
                append("Software: ")
                append(software)
                append("\n")
            }
        }.trimEnd()
    }
}
