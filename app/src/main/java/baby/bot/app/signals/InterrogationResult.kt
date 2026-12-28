package baby.bot.app.signals

/**
 * The combined output of running all enabled signals on one image.
 *
 * This is what replaces the old "[PhotoMetadata] + [PhotoClues]" pair on
 * ChatMessage. Instead of two scattered context blocks the model has to
 * mentally stitch together, signals produce ONE unified block via
 * [toModelPromptText] - ordered, sectioned, with a vision-aware prefix
 * conditionally included.
 *
 * Signals are stored in the order the orchestrator ran them. Synthesis
 * re-orders them by signal NAME (not original order) so the prompt is
 * stable from request to request - the model sees the same shape every
 * time, which helps it use the structure as a mental anchor.
 *
 * @param signals every signal result that actually returned data.
 *   Failed signals (returned null, threw, timed out) are NOT in this
 *   list - synthesis works only with what we got.
 * @param totalTimeMs wall-clock time the orchestrator spent on this
 *   image, including bitmap decode + all signals (which ran in parallel,
 *   so this is mostly the slowest signal's time, not the sum).
 * @param timedOutSignals names of signals that hit the orchestrator's
 *   per-image budget and were cancelled. For diagnostics.
 */
data class InterrogationResult(
    val signals: List<SignalResult>,
    val totalTimeMs: Long,
    val timedOutSignals: List<String> = emptyList(),
) {

    /** Convenience getter for downstream tools that want a specific signal. */
    fun signal(name: String): SignalResult? = signals.firstOrNull { it.signalName == name }

    /** True if any signal contributed something useful. */
    fun isUseful(): Boolean = signals.isNotEmpty()

    /**
     * Build the unified context block the model receives for this image.
     *
     * @param backendSupportsVision when true, prepends a vision-aware
     *   framing block telling the model it has direct visual access and
     *   should read the image itself FIRST, treating OCR/labels as a
     *   second opinion. For text-only backends pass false - telling a
     *   blind model to "trust your eyes" is more confusing than useful.
     *
     * Returns null if nothing useful was extracted (no signals had data).
     * The caller drops the whole context block in that case.
     */
    fun toModelPromptText(backendSupportsVision: Boolean): String? {
        if (signals.isEmpty()) return null

        // Pull each signal out by name so we can order the synthesis the
        // way we want (stable across requests) rather than the way the
        // orchestrator happened to finish them.
        val exif = signal(SIGNAL_EXIF)
        val labels = signal(SIGNAL_LABELS)
        val objects = signal(SIGNAL_OBJECT_DETECTION)
        val ocr = signal(SIGNAL_OCR)

        return buildString {
            // Vision-aware framing prefix. Same idea as the old PhotoClues
            // prefix - tell the model that OCR is supplementary and its
            // own visual reading should drive things. Only emitted when
            // the backend can actually see images.
            if (backendSupportsVision) {
                append("You can SEE the attached image directly. Read it ")
                append("VISUALLY FIRST — note buildings, vehicles, signs, ")
                append("products, landmarks, scene type, distinctive colors ")
                append("and features. The text and labels below come from ")
                append("on-device helpers running alongside your vision ")
                append("but with weaker signal: automatic text reading ")
                append("misreads stylized fonts, content labels are coarse ")
                append("(\"Vehicle\", \"Building\"). When the helpers agree ")
                append("with your visual reading, that's high-confidence — ")
                append("use both. When they disagree, trust your eyes.\n\n")
                append("For find_image_match_online: combine VISUAL ")
                append("identifiers (building shape, product type, sign ")
                append("style) with TEXT identifiers (brand names, plate ")
                append("numbers) — that combination is much stronger than ")
                append("either alone.\n\n")
                // Auto-detected text often mangles stylized brand logos
                // in predictable ways: characters get swapped (O↔0, I↔1,
                // lowercase↔uppercase), parts of letters drop, unusual
                // typography is misread as different characters. When
                // the model parrots garbage tokens verbatim into search
                // queries, the searches return wrong-product results.
                // Tell the model explicitly: if you can VISUALLY
                // recognize the actual brand/word, use THAT in queries,
                // not the corrupted auto-detected version.
                append("CRITICAL — Auto-detected text frequently mangles ")
                append("stylized brand logos and unusual typography ")
                append("(character swaps, dropped letters, misread fonts). ")
                append("If you can VISUALLY recognize a brand, place, ")
                append("product, or word but the auto-detected text ")
                append("differs from what you see, TRUST YOUR VISUAL ")
                append("READING and use the correctly-spelled name in ")
                append("your search queries. The corrupted version leads ")
                append("to wrong results.\n\n")
                // Anti-jargon rule. Without this, the model reads "OCR"
                // and "EXIF" elsewhere in its context (signal raw payloads,
                // tool descriptions) and parrots those terms back in
                // user-facing replies. Users find that confusing — they
                // don't know what OCR or EXIF means. Tell the model to
                // phrase findings in plain language.
                append("IMPORTANT — Never use technical terms like \"OCR\", ")
                append("\"EXIF\", or \"embedding\" in your reply to the user. ")
                append("Phrase findings naturally: \"I can see the text says ")
                append("X\" (not \"OCR detected X\"); \"The photo was taken on ")
                append("Y\" (not \"EXIF date is Y\"); \"This looks like X\" ")
                append("(not \"the embedding model identified X\"). The user ")
                append("doesn't need to know HOW you read the image, only WHAT ")
                append("you found.\n\n")
            }

            // Section 1: EXIF / device / GPS. This anchors WHEN and WHERE
            // (loosely). The summary is already formatted in ExifSignal's
            // own building logic - we just splice it in.
            if (exif != null && exif.summary.isNotBlank()) {
                append(exif.summary)
                append("\n\n")
            }

            // Section 2: coarse labels (ML Kit). Higher-confidence visual
            // category info from a model that LOOKED at the whole image.
            // Useful for sanity check ("is this a vehicle? yes 96%") and
            // for backends that can't see images.
            if (labels != null && labels.summary.isNotBlank()) {
                append(labels.summary)
                append("\n\n")
            }

            // Section 3: object detection regions. Tells the model the
            // image has N distinct objects, with bounding boxes. Doesn't
            // name them specifically (ML Kit Object Detection base config
            // returns generic labels), but the COUNT and SPATIAL LAYOUT
            // are useful for synthesis - the model can hypothesize about
            // a multi-object scene vs a single-subject photo.
            if (objects != null && objects.summary.isNotBlank()) {
                append(objects.summary)
                append("\n\n")
            }

            // Section 4: embedding signal note (only present if user has
            // opted into a downloaded ML model). Frames the OCR text that
            // follows as ONE signal among several rather than the dominant
            // one - the model knows it can also rely on similarity matches
            // computed by the embedding model.
            val embedding = signal(SIGNAL_EMBEDDING)
            if (embedding != null && embedding.summary.isNotBlank()) {
                append(embedding.summary)
                append("\n\n")
            }

            // Section 4: OCR text. Comes LAST because it's the noisiest
            // signal - lots of false positives (background scribbles,
            // logo glyphs misread as letters) and the model should treat
            // it as a hint, not authority. Putting it last lets the
            // structural signals above set the frame first.
            if (ocr != null && ocr.summary.isNotBlank()) {
                append(ocr.summary)
                append("\n\n")
            }

            // Section 5: synthesis hint when multiple identifiers are
            // present. Mirrors the old PhotoClues guidance to triangulate
            // via multiple search calls when several distinct tokens
            // appear, since one token often isn't enough for a strong
            // identification but three converging tokens usually are.
            val identifierCount = (ocr?.suggestedQueries?.size ?: 0) +
                (exif?.suggestedQueries?.size ?: 0)
            if (identifierCount >= 2) {
                append("→ This photo has multiple distinctive identifiers. ")
                append("Call find_image_match_online MULTIPLE TIMES in ")
                append("this turn, once per distinctive token (not generic ")
                append("brands like Vodafone/McDonald's). Triangulate the ")
                append("results rather than committing to one guess from a ")
                append("single token.")
            }
        }.trimEnd().ifBlank { null }
    }

    companion object {
        // Signal name constants. Kept here so the synthesizer and the
        // signal classes both reference the same strings - avoids typos
        // and lets us rename signals easily.
        const val SIGNAL_EMBEDDING = "embedding"
        const val SIGNAL_EXIF = "exif"
        const val SIGNAL_OCR = "ocr"
        const val SIGNAL_LABELS = "labels"
        const val SIGNAL_OBJECT_DETECTION = "object_detection"

        /** Empty / no-data result. Used when bitmap decode fails. */
        val EMPTY = InterrogationResult(
            signals = emptyList(),
            totalTimeMs = 0L,
        )
    }

    /**
     * Backwards-compat extractor: return the [PhotoMetadata] embedded in
     * the EXIF signal's raw payload, or null if no EXIF signal ran.
     *
     * Used by InputBar to populate ChatMessage.imageMetadata so legacy
     * code that reads metadata directly (ShowMapTool's GPS lookup,
     * PhotoMatchTools.get_photo_metadata) keeps working without breaks.
     */
    fun toPhotoMetadata(): baby.bot.app.model.PhotoMetadata? =
        signal(SIGNAL_EXIF)?.raw as? baby.bot.app.model.PhotoMetadata

    /**
     * Backwards-compat extractor: assemble a [PhotoClues] from the OCR
     * + Labels signal outputs, or null if neither ran.
     *
     * Used by InputBar to populate ChatMessage.imageClues so legacy code
     * (PhotoMatchTools.get_image_clues tool) keeps working. The clues
     * object's toModelPromptText is no longer called by the auto-context
     * builder (which uses [toModelPromptText] on the interrogation
     * directly), but is still the path tools use to surface clues to
     * the model on demand.
     */
    @Suppress("UNCHECKED_CAST")
    fun toPhotoClues(): baby.bot.app.model.PhotoClues? {
        val ocrRaw = signal(SIGNAL_OCR)?.raw as? List<String> ?: emptyList()
        val labelsRaw = signal(SIGNAL_LABELS)?.raw as? List<baby.bot.app.model.ClueLabel>
            ?: emptyList()
        if (ocrRaw.isEmpty() && labelsRaw.isEmpty()) return null
        return baby.bot.app.model.PhotoClues(
            visibleText = ocrRaw,
            rawTextJoined = ocrRaw.joinToString(" "),
            labels = labelsRaw,
            textBlockCount = ocrRaw.size,
            durationMs = totalTimeMs,
        )
    }
}
