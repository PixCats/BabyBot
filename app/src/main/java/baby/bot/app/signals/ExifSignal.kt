package baby.bot.app.signals

import android.util.Log
import baby.bot.app.utils.PhotoMetadataExtractor

/**
 * EXIF / device / GPS signal. Wraps the existing [PhotoMetadataExtractor]
 * so signal-aware code can consume photo metadata through the unified
 * signal interface, while downstream tools (ShowMapTool, etc) that need
 * the structured [PhotoMetadata] form can still retrieve it via
 * [SignalResult.raw].
 *
 * This signal never recycles the bitmap or does any image processing -
 * it reads from the URI's EXIF block and an optional MediaStore recovery
 * path. Cheap (~30-80ms).
 */
class ExifSignal : Signal {
    override val name = InterrogationResult.SIGNAL_EXIF

    override suspend fun extract(input: SignalInput): SignalResult? {
        val start = System.currentTimeMillis()
        val meta = try {
            PhotoMetadataExtractor.extractFromUri(input.ctx, input.uri)
        } catch (e: Exception) {
            Log.w(TAG, "EXIF extraction threw: ${e.message}")
            null
        }

        if (meta == null || !meta.hasUsefulData()) return null

        // Re-use the existing toModelPromptText - it knows how to format
        // GPS, device location, date, device make/model, software. No
        // reason to re-implement the formatting just for the rename.
        val summary = meta.toModelPromptText() ?: return null

        // Pull location-bound search queries out of the metadata. If the
        // photo's EXIF GPS resolved to a place name, that's a strong
        // search hint (e.g., "near Mitcham, Surrey"). The model can use
        // it to narrow searches geographically without having to call
        // get_current_location separately.
        val queries = buildList {
            meta.placeName?.takeIf { it.isNotBlank() }?.let { add(it) }
            meta.devicePlaceName?.takeIf { it.isNotBlank() && it != meta.placeName }
                ?.let { add(it) }
        }

        return SignalResult(
            signalName = name,
            confidence = 1.0f,
            summary = summary,
            suggestedQueries = queries,
            durationMs = System.currentTimeMillis() - start,
            raw = meta,
        )
    }

    companion object {
        private const val TAG = "ExifSignal"
    }
}
