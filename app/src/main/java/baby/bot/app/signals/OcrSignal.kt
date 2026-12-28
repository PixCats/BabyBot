package baby.bot.app.signals

import android.util.Log
import baby.bot.app.utils.OcrTextRepair
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * OCR signal. Runs ML Kit's Latin text recognizer on the input image and
 * produces:
 *   - summary: a numbered list of detected text blocks with OCR-repair
 *     candidates surfaced in parentheses where applicable, identical in
 *     shape to what [PhotoClues.toModelPromptText] used to emit.
 *   - suggestedQueries: distinctive tokens (proper-noun-shaped, non-generic-
 *     brand, length >=3) the model could plausibly search for.
 *   - raw: List<String> of the cleaned text blocks (noise-filtered).
 *
 * Same noise filter as PhotoClues used to apply pre-render: drops single
 * characters, button-label fragments like "(Y" or "{B" from screenshots,
 * and lone punctuation tokens that clutter the model's context without
 * adding searchable identifiers.
 *
 * Cheap on the bundled Latin recognizer (~300-500ms on typical phone shots,
 * ~600-900ms on 4000px panoramas).
 */
class OcrSignal : Signal {
    override val name = InterrogationResult.SIGNAL_OCR

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override suspend fun extract(input: SignalInput): SignalResult? {
        val start = System.currentTimeMillis()

        val rawBlocks = runRecognition(input)
        if (rawBlocks.isEmpty()) return null

        // Apply the same noise filter PhotoClues uses pre-render. Doing
        // it here means the filter happens ONCE (signal-side) instead of
        // every time someone calls toModelPromptText. Downstream consumers
        // get the cleaned list via raw.
        val filtered = rawBlocks
            .map { it.trim() }
            .filter { t ->
                t.length >= 2 &&
                    t.first().isLetterOrDigit() &&
                    t.count { it.isLetterOrDigit() } >= 2
            }

        if (filtered.isEmpty()) return null

        // Build the summary string. Format mirrors the old PhotoClues
        // output exactly so model behavior stays consistent for testers
        // running side-by-side comparisons.
        val summary = buildString {
            append("Text visible in the image (auto-detected — may have errors, ")
            append("especially on stylized fonts/logos; trust your own visual ")
            append("reading of the image if it disagrees with this):\n")
            filtered.forEachIndexed { i, t ->
                append("  ${i + 1}. \"")
                append(t)
                append("\"")
                // OCR repair: surface plausible cleaned versions in parens.
                // Doesn't replace the original - just gives the model
                // alternates to consider when "0" might be "O" or vice versa.
                val candidates = OcrTextRepair.repairCandidates(t)
                if (candidates.isNotEmpty()) {
                    append(" (possibly: ")
                    candidates.forEachIndexed { idx, cand ->
                        if (idx > 0) append(", ")
                        append("\"")
                        append(cand)
                        append("\"")
                    }
                    append(")")
                }
                append("\n")
            }
        }.trimEnd()

        // Suggested queries: distinctive tokens, deduped.
        val queries = filtered
            .filter { looksDistinctive(it) }
            .distinct()

        return SignalResult(
            signalName = name,
            confidence = 1.0f,
            summary = summary,
            suggestedQueries = queries,
            durationMs = System.currentTimeMillis() - start,
            raw = filtered,
        )
    }

    /**
     * Run ML Kit OCR on the input image. Returns the raw text blocks
     * with internal newlines collapsed to spaces. Empty list on failure
     * (logged as warning, not thrown - failures are recoverable, model
     * just gets less context).
     */
    private suspend fun runRecognition(input: SignalInput): List<String> =
        suspendCancellableCoroutine { cont ->
            recognizer.process(input.inputImage)
                .addOnSuccessListener { vt ->
                    val blocks = vt.textBlocks
                        .map { it.text.replace("\n", " ").trim() }
                        .filter { it.isNotBlank() }
                    if (cont.isActive) cont.resume(blocks)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "OCR failed: ${e.message}")
                    if (cont.isActive) cont.resume(emptyList())
                }
        }

    /**
     * Heuristic: is [t] a "distinctive" OCR token worth searching for?
     * Lifted verbatim from the old PhotoClues to keep behavior identical.
     *
     * Returns true for things like "Crișul", "PETRU EXCHANGE", "sps timber
     * windows". Returns false for generic brand names that don't identify
     * a specific place (Vodafone, McDonald's, IKEA), pure digit fragments
     * (prices, dates), or short uppercase button-label-looking text.
     */
    private fun looksDistinctive(t: String): Boolean {
        val lower = t.trim().lowercase()
        if (lower.length < 3) return false
        if (lower.count { it.isLetter() } < 2) return false
        val genericBrands = setOf(
            "vodafone", "loreal", "l'oreal", "mcdonald", "mcdonald's",
            "coca-cola", "cocacola", "pepsi", "nike", "adidas",
            "starbucks", "kfc", "subway", "burger king", "burgerking",
            "samsung", "apple", "google", "microsoft", "amazon",
            "ikea", "h&m", "zara", "carrefour", "tesco", "lidl",
            "auchan", "kaufland", "billa", "spar"
        )
        if (lower in genericBrands) return false
        // All-caps short tokens (≤4 chars) are usually button labels or
        // icon text, not searchable. Keep longer all-caps as business
        // names (CRISTAL, ZAINO).
        if (t == t.uppercase() && t.length <= 4) return false
        return true
    }

    companion object {
        private const val TAG = "OcrSignal"
    }
}
