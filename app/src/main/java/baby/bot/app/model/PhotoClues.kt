package baby.bot.app.model

/**
 * Visual clues extracted from a user-attached image by ImageDecomposer
 * (Pass 3 of image identification work).
 *
 * # What "clues" means here
 *
 * Things a deterministic on-device model can see in an image WITHOUT
 * needing an LLM to be good at vision:
 *
 *  - Visible text from signs, banners, storefronts, plates, plaques
 *    ("GRAND HOTEL ASTORIA", "STARBUCKS", license plates, street signs)
 *  - Generic object/scene labels ("building", "food", "dog", "car",
 *    "architecture", "downtown", "landmark")
 *
 * # Why this exists
 *
 * Small local models (Gemma 4 9B, Qwen 3.5) frequently miss obvious text
 * in images or hallucinate object identities ("controller" became "a black
 * cat" in a prior session). ML Kit gives them grounded clues to work with -
 * so they can form a precise search query like "Grand Hotel Astoria Romania"
 * instead of guessing "ornate European building".
 *
 * # Parallel to PhotoMetadata
 *
 * Same shape, same lifecycle. Captured at attach time on Dispatchers.IO,
 * stored on ChatMessage parallel to [ChatMessage.images] by index, surfaced
 * to the model via the get_image_clues tool. Null entries on the
 * ChatMessage list mean decomposition was skipped (clipboard paste before
 * this field existed, or deserialised old conversations).
 */
data class PhotoClues(
    /**
     * Each detected text block as a separate string. Newlines within a
     * single block are normalised to spaces. Order roughly follows
     * visual position (top-to-bottom, left-to-right) but isn't strict.
     *
     * Example for a hotel storefront photo:
     *   ["GRAND HOTEL ASTORIA", "CROWN RESTAURANT", "TAXI ELOCURI"]
     */
    val visibleText: List<String> = emptyList(),

    /**
     * Convenience: visibleText joined with spaces. Useful when callers
     * want to scan all text at once for keyword matches without iterating.
     */
    val rawTextJoined: String = "",

    /**
     * Top-K generic content labels from ML Kit's image labeller, filtered
     * to confidence >= 0.55 to keep noisy low-confidence labels out of the
     * model's view. Capped at 8 entries.
     */
    val labels: List<ClueLabel> = emptyList(),

    /** Convenience count for quick "did decomposition find anything" checks. */
    val textBlockCount: Int = 0,

    /**
     * How long decomposition took end-to-end. Recorded even when both
     * subsystems failed - useful for diagnostics ("why did this take 2s?").
     */
    val durationMs: Long = 0L
) {

    /** True if there's anything worth surfacing to the model. */
    fun hasUsefulClues(): Boolean =
        visibleText.isNotEmpty() || labels.isNotEmpty()

    /**
     * Format clues as a compact block for the LLM. Returns null when
     * nothing was found (so the calling tool can return a clean
     * "no clues available" message instead of an empty block).
     *
     * The format leads with TEXT (which is far more identifying than
     * labels) and follows with labels as supporting context. We quote
     * text strings explicitly so the model treats them as literal
     * fragments to search for, not as natural-language description.
     */
    /**
     * Render this clues bundle as a text block to drop into the model's
     * prompt. Null if nothing useful was extracted (no text, no labels,
     * no useful metadata).
     *
     * @param backendSupportsVision when true, prepends a vision-aware
     *   framing block that tells the model it has direct visual access
     *   to the image. Without this prefix, vision-capable models tend
     *   to over-anchor on the OCR text section that follows. WITH it,
     *   they're explicitly invited to read the image themselves AND
     *   use OCR/labels as a second opinion, which substantially
     *   improves queries on weak-OCR cases (stylized signage, foreign
     *   scripts, products with no visible text). For text-only
     *   backends pass false (default) - we don't want to tell a model
     *   that can't see the image to "trust your eyes".
     */
    fun toModelPromptText(backendSupportsVision: Boolean = false): String? {
        if (!hasUsefulClues()) return null

        // Filter out OCR noise BEFORE rendering. ML Kit picks up all
        // sorts of garbage from photos - single characters, button
        // labels like "(Y" or "(B" from gamepad photos, lone punctuation
        // tokens. Surfacing these in the prompt just clutters the
        // model's context and makes the OCR section look less reliable.
        //
        // Heuristic: a meaningful OCR fragment must:
        //   - be at least 2 characters long after trimming
        //   - start with a letter or digit (drops "(Y", "{B", "*A" etc)
        //   - contain at least 2 letters OR digits (drops "**", "??", etc)
        val filteredText = visibleText
            .map { it.trim() }
            .filter { t ->
                t.length >= 2 &&
                    t.first().isLetterOrDigit() &&
                    t.count { it.isLetterOrDigit() } >= 2
            }

        return buildString {
            // Vision-aware framing. Only emitted when the active backend
            // actually has multimodal capability - sending this to a
            // text-only model would tell it to "use its eyes" which it
            // doesn't have, which is more confusing than helpful.
            //
            // The framing reframes the dual-signal relationship: visual
            // FIRST as primary truth, OCR + labels SECOND as supplementary
            // hints. Without this, the structured OCR section below tends
            // to dominate the model's attention purely from being a
            // bullet-list with explicit text - making the model copy
            // OCR tokens into queries even when its own visual reading
            // would produce a stronger query. With it, the model is
            // explicitly invited to do the cross-validation we want.
            if (backendSupportsVision) {
                append("You can SEE the attached image directly. Read it ")
                append("VISUALLY FIRST — note buildings, vehicles, signs, ")
                append("products, landmarks, scene type, distinctive colors ")
                append("and features. The text and labels below come from ")
                append("on-device ML models running alongside your vision ")
                append("but with weaker signal: OCR misreads stylized ")
                append("fonts, image labels are coarse (\"Vehicle\", \"Building\"). ")
                append("When OCR/labels agree with your visual reading, ")
                append("that's high-confidence — use both. When they ")
                append("disagree, trust your eyes.\n\n")
                append("For find_image_match_online: combine VISUAL ")
                append("identifiers (building shape, product type, sign ")
                append("style) with TEXT identifiers (brand names, plate ")
                append("numbers) — that combination is much stronger than ")
                append("either alone.\n\n")
            }

            // Labels come FIRST. They're produced by a vision model
            // looking at the whole image and represent VISUAL truth -
            // unlike OCR which is a brittle text-finding pass that can
            // misread stylized fonts. By leading with labels, the model
            // forms its own visual interpretation before being biased
            // by potentially-wrong OCR text.
            if (labels.isNotEmpty()) {
                append("Image content labels (vision-derived, higher confidence): ")
                append(labels.joinToString(", ") { "${it.label} (${it.confidencePercent}%)" })
                if (filteredText.isNotEmpty()) append("\n\n")
            }

            // OCR text comes LAST and is framed as a hint, not as
            // ground truth. The model is explicitly told to trust its
            // own reading when they disagree - this prevents OCR errors
            // (like 8BitDo→SBitDo) from poisoning the final answer.
            if (filteredText.isNotEmpty()) {
                append("Raw OCR text (machine-read from the image - may have errors, ")
                append("especially on stylized fonts/logos; trust your own visual ")
                append("reading of the image if it disagrees with this):\n")
                filteredText.forEachIndexed { i, t ->
                    append("  ${i + 1}. \"")
                    append(t)
                    append("\"")
                    // OCR repair hint: ML Kit's Latin recognizer often
                    // confuses digits↔letters on stylized signage (e.g.
                    // 8BitDo read as SBitDo, or MAPLE DRIVE read with a
                    // spurious leading 0). We don't replace the original
                    // - we list ALL plausible cleaned versions in parens
                    // and the model picks whichever forms a real word
                    // or known brand. No suggestion when the text is
                    // already clean OR when digits look deliberate
                    // (postcodes, phone numbers, etc) - see OcrTextRepair.
                    val candidates = baby.bot.app.utils.OcrTextRepair
                        .repairCandidates(t)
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

                // Per-photo multi-search nudge: when there are 3+ distinctive
                // text fragments (proper-noun-shaped tokens that could be
                // business names, place names, websites, or branded text),
                // remind the model to triangulate. Tool description already
                // says this but a concrete in-context hint is much harder to
                // ignore than abstract tool docs. See the Oradea case: photo
                // had 10 OCR fragments including 'crişul' (shopping center)
                // but the model picked 'PETRU EXCHANGE' alone and missed
                // the location entirely.
                val distinctiveCount = filteredText.count { looksDistinctive(it) }
                if (distinctiveCount >= 3) {
                    append("\n→ This photo has multiple distinctive identifiers. ")
                    append("Call find_image_match_online MULTIPLE TIMES in this turn, ")
                    append("once per distinctive token (not generic brands like Vodafone/")
                    append("McDonald's). Triangulate the results rather than committing ")
                    append("to one guess from a single token.")
                }
            }
        }.trimEnd().takeIf { it.isNotEmpty() }
    }

    /**
     * Heuristic: is [t] a "distinctive" OCR token worth searching for?
     * Distinctive = not a common dictionary word, not a generic brand
     * that doesn't identify location, not a date/number fragment.
     *
     * Returns true for things like 'crişul', 'Gradealife.ro', 'ILEX',
     * 'PETRU EXCHANGE SILVERVAL'. Returns false for 'vodafone', 'loreal',
     * 'mcdonald's', 'VARA' (Romanian for 'summer'), '15AGUST'.
     *
     * Used to count "are there enough distinctive tokens to bother
     * triangulating?" — the cutoff is 3, below which a single search
     * is fine.
     */
    private fun looksDistinctive(t: String): Boolean {
        val lower = t.trim().lowercase()
        if (lower.length < 3) return false
        // Pure digit/punctuation tokens (dates, prices): not distinctive
        if (lower.count { it.isLetter() } < 2) return false
        // Generic global brands that don't identify location
        val genericBrands = setOf(
            "vodafone", "loreal", "l'oreal", "mcdonald", "mcdonald's",
            "coca-cola", "cocacola", "pepsi", "nike", "adidas",
            "starbucks", "kfc", "subway", "burger king", "burgerking",
            "samsung", "apple", "google", "microsoft", "amazon",
            "ikea", "h&m", "zara", "carrefour", "tesco", "lidl",
            "auchan", "kaufland", "billa", "spar"
        )
        if (lower in genericBrands) return false
        // Tokens that are entirely uppercase short fragments (≤4 chars)
        // are often button labels or icon text, not searchable identifiers.
        // Keep longer all-caps tokens (like 'CRISTAL' or business names).
        if (t == t.uppercase() && t.length <= 4) return false
        return true
    }
}

/**
 * One image-content label from ML Kit (e.g. "building", "food", "animal").
 * Confidence is 0.0-1.0; only labels with confidence >= 0.55 are kept by
 * ImageDecomposer (the on-device labeler's documented recommended threshold).
 */
data class ClueLabel(
    val label: String,
    val confidence: Float
) {
    val confidencePercent: Int get() = (confidence * 100).toInt()
}
