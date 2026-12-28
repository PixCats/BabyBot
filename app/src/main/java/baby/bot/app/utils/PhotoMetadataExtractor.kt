package baby.bot.app.utils

import android.content.ContentUris
import android.content.Context
import android.location.Geocoder
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import baby.bot.app.model.PhotoMetadata
import java.io.IOException
import java.util.Locale

/**
 * Reads camera/EXIF metadata from a user-attached image's source URI.
 *
 * MUST be called against the ORIGINAL URI - before the image goes through
 * [ImageUtils.uriToBase64Jpeg] / Bitmap.compress, which strip all metadata
 * by writing a fresh JPEG file. So the call point is at attach time, in
 * the image-picker callback, while we still have the content:// URI handed
 * to us by PickMultipleVisualMedia (or TakePicture for camera captures).
 *
 * # GPS recovery strategy (hybrid approach)
 *
 * Android's Photo Picker (PickMultipleVisualMedia) strips GPS from EXIF
 * for privacy. We use a two-step approach to recover it:
 *
 *  1. Read EXIF from the original picker URI. This gives us date, device,
 *     software, etc. — everything except GPS (which is redacted).
 *
 *  2. Convert the picker URI to a MediaStore URI and call
 *     MediaStore.setRequireOriginal() (requires ACCESS_MEDIA_LOCATION
 *     permission). Read EXIF from that URI to recover GPS coordinates.
 *     This is best-effort — if the conversion or permission fails, we
 *     just use device location as a fallback.
 *
 * For URIs that already point to MediaStore (camera captures via
 * FileProvider, etc.), step 1 gets everything including GPS, and step 2
 * is a no-op since there's nothing to recover.
 *
 * # Threading
 *
 * Reads from disk and may call Geocoder (network on older Android, cached
 * data on newer). Call from a background dispatcher, never from the UI
 * thread.
 */
object PhotoMetadataExtractor {

    private const val TAG = "PhotoMetadata"

    /**
     * Extract whatever EXIF / GPS metadata we can from [uri]. Returns null
     * only if the image couldn't be opened at all - a successfully-opened
     * image with no EXIF returns an empty PhotoMetadata (hasUsefulData()==false).
     */
    @RequiresApi(Build.VERSION_CODES.GINGERBREAD)
    suspend fun extractFromUri(ctx: Context, uri: Uri): PhotoMetadata? {
        // Step 1: Read EXIF from the original URI. This gives us date, device,
        // software, etc. GPS may be redacted (picker URIs) or present (camera
        // captures, direct file URIs).
        val baseExif = tryReadExif(ctx, uri) ?: return null

        // PHOTO-LOCATION GATE.
        //
        // The user's "Share photo location with model" preference (Settings →
        // Commands & Actions) controls whether this function reads ANY photo
        // location data at all. When OFF (default), we don't even LOOK at
        // GPS EXIF tags, don't call getLatLong(), don't attempt MediaStore
        // setRequireOriginal recovery, and don't call any geocoder. lat/lon/
        // accuracy/placeName stay null all the way through.
        //
        // This is a strict no-touch design - the codepath that handles photo
        // location is entirely bypassed, not "read-then-strip". Reasons:
        //
        //   1. Privacy: user opted out of sharing photo location. We respect
        //      that completely - we don't process it, period.
        //   2. Performance: skips the EXIF GPS tag parse, the (0,0) guard
        //      logic, the MediaStore content provider round-trip (200-500ms),
        //      the Android Geocoder call, and the Nominatim HTTP fallback
        //      (up to 15s with our shortClient timeout). For typical attach
        //      this saves 0.5-15s of work that would be discarded anyway.
        //   3. Auditability: there is exactly ONE branch to inspect to verify
        //      "no photo location data was touched" - this if-statement.
        //
        // When ON: full pipeline as before - base EXIF GPS + (0,0) guard +
        // MediaStore recovery + reverse geocoding all run.
        val photoLocationAllowed =
            baby.bot.app.managers.StateManager.reverseGeocodeImages.value

        var lat: Double? = null
        var lon: Double? = null
        var accuracy: Float? = null
        var placeName: String? = null

        if (photoLocationAllowed) {
            // Step 1a: Read GPS from the base EXIF (may be redacted (0,0) or
            // real values).
            val coordsOut = FloatArray(2)
            val hasGps = baseExif.getLatLong(coordsOut)
            Log.d(TAG, "Raw EXIF GPS from original URI: hasGps=$hasGps " +
                "coords=[${coordsOut[0]}, ${coordsOut[1]}]")

            // Defensive (0,0) guard for base EXIF GPS. The point lat=0, lon=0
            // is in the Atlantic Ocean — virtually nobody photographs it. When
            // EXIF reports hasGps=true with exactly 0.0, 0.0, that's a parser
            // quirk or redacted GPS, not a real location.
            val baseGpsValid = hasGps &&
                !(coordsOut[0] == 0.0f && coordsOut[1] == 0.0f)
            if (baseGpsValid) {
                lat = coordsOut[0].toDouble()
                lon = coordsOut[1].toDouble()
            }
            accuracy = baseExif
                .getAttribute(ExifInterface.TAG_GPS_H_POSITIONING_ERROR)
                ?.toFloatOrNull()

            if (hasGps && !baseGpsValid) {
                Log.w(TAG, "Base EXIF reports hasGps=true but coords are (0,0)" +
                    " - likely redacted by photo picker, will attempt " +
                    "MediaStore recovery")
            }

            // Step 1b: If GPS was missing or redacted, try to recover it via
            // MediaStore.setRequireOriginal(). This converts the picker URI to
            // a MediaStore URI and reads unredacted GPS from there.
            if (lat == null || lon == null) {
                val gpsData = tryRecoverGpsFromMediaStore(ctx, uri)
                if (gpsData != null) {
                    lat = gpsData.lat
                    lon = gpsData.lon
                    accuracy = gpsData.accuracy
                    Log.i(TAG, "GPS recovered from MediaStore: lat=$lat lon=$lon")
                }
            }

            // Step 1c: Reverse-geocode whatever GPS we ended up with. The
            // network call (Android Geocoder + Nominatim fallback) only runs
            // here when the user opted IN to sharing photo location AND we
            // actually have coordinates.
            if (lat != null && lon != null) {
                placeName = reverseGeocode(ctx, lat, lon)
            }
        } else {
            Log.d(TAG, "Photo location read SKIPPED - user opted out " +
                "(Settings → Share photo location with model = OFF). " +
                "EXIF GPS tags not parsed, MediaStore recovery not attempted, " +
                "geocoder not called.")
        }

        // Step 2: Date and device fields - always read regardless of the
        // location toggle. These don't reveal location and are useful for the
        // model (date taken, what device took it).

        val rawDate = baseExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: baseExif.getAttribute(ExifInterface.TAG_DATETIME)
        val dateTaken = rawDate?.let { normalizeExifDate(it) }

        val make = baseExif.getAttribute(ExifInterface.TAG_MAKE)?.trim()?.takeIf { it.isNotBlank() }
        val model = baseExif.getAttribute(ExifInterface.TAG_MODEL)?.trim()?.takeIf { it.isNotBlank() }
        val software = baseExif.getAttribute(ExifInterface.TAG_SOFTWARE)?.trim()?.takeIf { it.isNotBlank() }

        // Note: lat, lon, accuracy, placeName were all populated (or left as
        // null) by the photo-location gate above. By design we don't touch
        // them here based on any further toggle - the gate is the single
        // point of truth for "is photo location allowed".

        val result = PhotoMetadata(
            lat = lat,
            lon = lon,
            gpsAccuracyMeters = accuracy,
            placeName = placeName,
            dateTaken = dateTaken,
            deviceMake = make,
            deviceModel = model,
            software = software
        )

        Log.i(TAG, "Extracted EXIF: gps=${lat != null} date=${dateTaken != null} " +
                "make=$make model=$model useful=${result.hasUsefulData()}")

        return result
    }

    /**
     * Try to recover GPS by converting the URI to a MediaStore URI and
     * calling setRequireOriginal() to get unredacted EXIF.
     *
     * This is needed because Android's Photo Picker strips GPS from EXIF
     * before handing the URI to the app. But we can bypass this by:
     *  1. Extracting the MediaStore row ID from the picker URI
     *  2. Constructing a direct MediaStore URI
     *  3. Calling setRequireOriginal() on it (requires ACCESS_MEDIA_LOCATION)
     *  4. Reading EXIF from that URI to get the unredacted GPS
     *
     * Returns null if any step fails (non-MediaStore URI type, permission
     * denied, no GPS in EXIF, etc.).
     */
    private fun tryRecoverGpsFromMediaStore(ctx: Context, uri: Uri): GpsData? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val mediaStoreUri = uri.toMediaStoreUri() ?: run {
            Log.d(TAG, "Cannot convert URI to MediaStore: $uri - " +
                "GPS recovery not possible for this URI type")
            return null
        }

        val requireOriginalUri = try {
            MediaStore.setRequireOriginal(mediaStoreUri).also {
                Log.d(TAG, "setRequireOriginal on MediaStore URI: success, uri=$it")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "setRequireOriginal denied for $mediaStoreUri " +
                "(ACCESS_MEDIA_LOCATION not granted?): ${e.message}")
            return null
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "setRequireOriginal n/a for $mediaStoreUri: ${e.message}")
            return null
        } catch (e: Exception) {
            Log.w(TAG, "setRequireOriginal failed for $mediaStoreUri: ${e.message}")
            return null
        }

        val exif = tryReadExif(ctx, requireOriginalUri)
        if (exif == null) {
            Log.d(TAG, "Could not read EXIF from requireOriginal URI " +
                "($requireOriginalUri), trying without requireOriginal")
            // Fall back to the MediaStore URI without requireOriginal.
            // GPS may still be redacted, but worth trying on some devices.
            val fallbackExif = tryReadExif(ctx, mediaStoreUri)
            if (fallbackExif == null) {
                Log.w(TAG, "Could not read EXIF from MediaStore URI either: $mediaStoreUri")
                return null
            }
            return extractGpsFromExif(fallbackExif)
        }

        return extractGpsFromExif(exif)
    }

    /**
     * Extract GPS coordinates from an ExifInterface object.
     * Returns null if GPS is absent or (0,0) — the redacted sentinel.
     */
    private fun extractGpsFromExif(exif: ExifInterface): GpsData? {
        val coordsOut = FloatArray(2)
        val hasGps = exif.getLatLong(coordsOut)
        if (!hasGps) {
            Log.d(TAG, "MediaStore EXIF has no GPS tags")
            return null
        }

        Log.d(TAG, "MediaStore EXIF GPS: hasGps=$hasGps coords=[${coordsOut[0]}, ${coordsOut[1]}]")

        // Same (0,0) guard as base EXIF parsing
        if (coordsOut[0] == 0.0f && coordsOut[1] == 0.0f) {
            Log.w(TAG, "MediaStore EXIF GPS is (0,0) - redacted or absent")
            return null
        }

        val accuracy = exif
            .getAttribute(ExifInterface.TAG_GPS_H_POSITIONING_ERROR)
            ?.toFloatOrNull()

        return GpsData(
            lat = coordsOut[0].toDouble(),
            lon = coordsOut[1].toDouble(),
            accuracy = accuracy
        )
    }

    /**
     * Convert a content URI to a MediaStore URI for GPS recovery.
     *
     * Handles:
     *  - Photo Picker URIs: content://media/picker/.../media/{id}
     *  - DocumentsProvider URIs: content://com.android.providers.media.documents/document/image%3A{id}
     *  - Already-MediaStore URIs: content://media/external/images/media/{id}
     *
     * Returns null for URI types that can't be converted (file://,
     * FileProvider, etc.).
     */
    @RequiresApi(Build.VERSION_CODES.KITKAT)
    private fun Uri.toMediaStoreUri(): Uri? {
        // Already a MediaStore images URI — return as-is
        if (authority == MediaStore.Images.Media.EXTERNAL_CONTENT_URI.authority &&
            path?.startsWith("/external/images/media") == true) {
            return this
        }

        // DocumentsProvider URI from ACTION_OPEN_DOCUMENT or the photo
        // picker compatibility layer:
        // content://com.android.providers.media.documents/document/image%3A{id}
        if (authority == "com.android.providers.media.documents") {
            try {
                val docId = DocumentsContract.getDocumentId(this)
                // docId format for images: "image:{id}"
                if (docId.startsWith("image:")) {
                    val rowId = docId.removePrefix("image:").toLongOrNull()
                    if (rowId != null) {
                        val mediaUri = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rowId
                        )
                        Log.d(TAG, "Converted DocumentsProvider URI to MediaStore: " +
                            "$this → $mediaUri")
                        return mediaUri
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Couldn't extract MediaStore ID from $this: ${e.message}")
            }
        }

        // Android 13+ Photo Picker URI:
        // content://media/picker/{userId}/com.android.providers.media.photopicker/media/{id}
        // The last path segment is the MediaStore row ID.
        if (authority == "media" && pathSegments.firstOrNull() == "picker") {
            val rowId = lastPathSegment?.toLongOrNull()
            if (rowId != null) {
                val mediaUri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rowId
                )
                Log.d(TAG, "Converted Picker URI to MediaStore: $this → $mediaUri")
                return mediaUri
            }
        }

        // Can't convert this URI type
        Log.d(TAG, "Cannot convert URI to MediaStore: $this")
        return null
    }

    /**
     * Try to open a URI and read EXIF from it. Returns null if the stream
     * can't be opened (SecurityException, IOException, etc.) rather than
     * crashing — the caller will try the next fallback URI.
     */
    private fun tryReadExif(ctx: Context, uri: Uri): ExifInterface? {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream)
            } ?: run {
                Log.d(TAG, "openInputStream returned null for $uri")
                null
            }
        } catch (e: SecurityException) {
            Log.d(TAG, "openInputStream denied for $uri: ${e.message}")
            null
        } catch (e: IOException) {
            Log.d(TAG, "Failed to read EXIF from $uri: ${e.message}")
            null
        } catch (e: UnsupportedOperationException) {
            Log.d(TAG, "openInputStream unsupported for $uri: ${e.message}")
            null
        }
    }

    /**
     * EXIF stores dates as "YYYY:MM:DD HH:MM:SS" (note colons in the date
     * part - it's a real spec quirk). Convert to "YYYY-MM-DD HH:MM:SS"
     * which looks normal to humans and to models. Returns the raw string
     * unchanged if it doesn't match the expected shape - better than
     * losing data on a malformed entry.
     */
    private fun normalizeExifDate(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        // Expected: "2024:08:15 14:23:11" - 10 chars of date, space, 8 chars time
        if (trimmed.length < 10) return trimmed
        return try {
            val datePart = trimmed.substring(0, 10).replace(':', '-')
            datePart + trimmed.substring(10)
        } catch (_: Exception) {
            trimmed
        }
    }

    /**
     * Reverse-geocode a lat/lon to a human-readable place name.
     *
     * Strategy: try Android Geocoder first (fast, often works offline).
     * If it doesn't return a postcode, fall back to Nominatim
     * (OpenStreetMap) which reliably includes postcodes but requires
     * network. Returns null on any failure.
     */
    @RequiresApi(Build.VERSION_CODES.GINGERBREAD)
    @Suppress("DEPRECATION")
    private suspend fun reverseGeocode(ctx: Context, lat: Double, lon: Double): String? {
        // Try Android Geocoder first
        val geocoderResult = tryGeocoderReverseGeocode(ctx, lat, lon)

        // If Geocoder gave us a postcode, use it directly
        if (geocoderResult?.hasPostcode == true) {
            return geocoderResult.placeName
        }

        // No postcode from Geocoder — try Nominatim as a fallback.
        // If Nominatim succeeds, prefer it (more detail + postcode).
        // If it fails, use whatever the Geocoder gave us.
        val nominatimResult = tryNominatimReverseGeocode(lat, lon)
        if (nominatimResult != null) {
            return nominatimResult
        }

        // Nominatim failed — use Geocoder result even without postcode
        return geocoderResult?.placeName
    }

    /**
     * Try Android's built-in Geocoder. Returns the place name and whether
     * it includes a postcode. Returns null if Geocoder is unavailable or
     * returns no results.
     */
    @RequiresApi(Build.VERSION_CODES.GINGERBREAD)
    @Suppress("DEPRECATION")
    private fun tryGeocoderReverseGeocode(ctx: Context, lat: Double, lon: Double): GeocoderResult? {
        if (!Geocoder.isPresent()) {
            Log.i(TAG, "Geocoder.isPresent() == false on this device")
            return null
        }
        return try {
            val geocoder = Geocoder(ctx, Locale.getDefault())
            val addresses = geocoder.getFromLocation(lat, lon, 1)
            val addr = addresses?.firstOrNull() ?: return null

            val hasPostcode = !addr.postalCode.isNullOrBlank()
            val pieces = listOfNotNull(
                addr.featureName?.takeIf { it.isNotBlank() && !it.matches(Regex("^[0-9]+$")) },
                addr.subLocality?.takeIf { it.isNotBlank() },
                addr.locality?.takeIf { it.isNotBlank() },
                addr.postalCode?.takeIf { it.isNotBlank() },
                addr.adminArea?.takeIf { it.isNotBlank() },
                addr.countryName?.takeIf { it.isNotBlank() }
            ).distinct()

            val placeName = if (pieces.isEmpty()) null
                else pieces.take(4).joinToString(", ")

            if (placeName != null) {
                Log.d(TAG, "Geocoder result: '$placeName' hasPostcode=$hasPostcode")
            }
            GeocoderResult(placeName, hasPostcode)
        } catch (e: Exception) {
            Log.w(TAG, "Geocoder reverse geocode failed for $lat,$lon: ${e.message}")
            null
        }
    }

    /**
     * Try Nominatim (OpenStreetMap) reverse geocoding via the shared
     * [NominatimClient]. Returns a place name with postcode, or null on
     * any failure (no network, API error, malformed response, etc.).
     *
     * Previously this had its own inline OkHttp call + JSON parser. Now
     * delegates to NominatimClient so a single source of truth covers
     * all three Nominatim use cases (this, LocationHelper, ActionTools).
     */
    private suspend fun tryNominatimReverseGeocode(lat: Double, lon: Double): String? =
        NominatimClient.reverseGeocode(lat, lon)

    private data class GeocoderResult(
        val placeName: String?,
        val hasPostcode: Boolean
    )

    private data class GpsData(
        val lat: Double,
        val lon: Double,
        val accuracy: Float?
    )

}