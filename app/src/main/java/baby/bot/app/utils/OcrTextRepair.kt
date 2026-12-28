package baby.bot.app.utils

/**
 * Post-processing repair for ML Kit Latin OCR output.
 *
 * # Why this exists
 *
 * ML Kit's bundled Latin recognizer is fast and on-device but has well-
 * known character confusions, especially on stylized signage (street
 * signs, hotel facades, weathered storefronts). The dominant confusion
 * patterns are:
 *
 *   - `0` ↔ `O` / `D` / `Q`     ("MAPLE 0DRIVE" should be "MAPLE DRIVE")
 *   - `1` ↔ `I` / `l`           ("BL11SS" should be "BLISS")
 *   - `5` ↔ `S`                  ("5UNDAY" should be "SUNDAY")
 *   - `8` ↔ `B`                  ("8ARK" should be "BARK")
 *   - `6` ↔ `G` / `b`            ("6ARDEN" should be "GARDEN")
 *   - `2` ↔ `Z`                  ("2EBRA" should be "ZEBRA")
 *
 * Without repair, the LLM gets garbage like "MAPLE 0DRIVE" and either
 * uses it literally (search query "Maple 0Drive" returns nothing) or
 * has to reason about whether the 0 is real (waste of context tokens
 * and often gets it wrong on small models).
 *
 * # Strategy
 *
 * Conservative: we DON'T modify the original. We produce a "repaired"
 * version alongside it. The PhotoClues prompt sends both:
 *
 *   "MAPLE 0DRIVE" (possibly: "MAPLE DRIVE")
 *
 * If our heuristic is wrong (the 0 was actually real — e.g. "AREA 51"),
 * the model still has the original. If we're right, the model has
 * confirmation. Either way, no information lost.
 *
 * # Heuristic rules
 *
 * A "letter context" character (A-Z, a-z) on at least one side strongly
 * suggests the digit is an OCR mistake. A "digit context" character on
 * both sides means the digit is probably real (a phone number, postcode,
 * year, etc).
 *
 *   "MAPLE 0DRIVE"   → 0 between space and D (letter) → repair to O/D
 *   "SW1A 1AA"      → 1 between A (letter) and A (letter) → would repair...
 *                     but standalone tokens that LOOK like postcodes are
 *                     left alone (see [looksLikePostcode]).
 *   "052-555-0123"  → 0 between digit start and 5 (digit) → leave alone
 *   "AREA 51"       → 5 between space and 1 (digit) → leave alone
 *
 * # Multiple candidates per token
 *
 * A single digit often has multiple plausible interpretations. For '0'
 * between letters we generate BOTH "letter substitution" and "delete"
 * candidates, because the OCR may have either misread a real O/D for 0
 * (substitute) OR mistaken the curve of a D/O for a leading 0 plus the
 * actual letter (delete). So "0DRIVE" produces both "ODRIVE" and "DRIVE",
 * and the model picks whichever forms a real word/name.
 *
 * We cap at 8 candidates total per token to keep prompt size bounded.
 */
internal object OcrTextRepair {

    /**
     * Produce a list of plausible repaired versions of [original] if any
     * common digit↔letter confusions are detected. Returns an empty list
     * (NOT null) if no repair is suggested - in which case the original
     * was already clean, or every digit looked deliberate.
     *
     * Why a list, not a single string: for digit-to-letter confusion, a
     * single digit often has MULTIPLE plausible interpretations - "0DRIVE"
     * could be "ODRIVE" (0→O) or "DRIVE" (the 0 was actually the curve
     * of the D, misdetected). We expand both branches and let the model
     * pick whichever forms a real word, name, or known token.
     *
     * Never modifies the original. Caller decides how to present all
     * candidates (we attach them in PhotoClues.toModelPromptText).
     */
    fun repairCandidates(original: String): List<String> {
        if (original.isBlank()) return emptyList()
        if (looksLikePostcode(original) || looksLikePhoneNumber(original)) {
            return emptyList()
        }

        // Vehicle plate fast path. Plate-shaped tokens never trigger the
        // general brand-token detector (plates are all-caps, no mixed
        // case), so without this they'd fall through to no repair at
        // all. That was the original "YGII BXJ" miss. Country-agnostic -
        // see [PLATE_PATTERNS] for the templates we support.
        val plateCandidates = vehiclePlateRepair(original)

        // Determine whether the input looks like a stylized brand/identifier
        // token. Only then do we consider letter→digit swaps (e.g. 'SBitDo'
        // → '8BitDo'). Outside this context we'd turn every 'Stop' into
        // '8top' which is obviously bad. See [looksLikeBrandToken].
        val brandLike = looksLikeBrandToken(original)

        // BFS-style expansion: maintain a set of partial repairs, expand
        // each ambiguous position into all plausible candidates. Cap the
        // result count so we don't explode on text with many suspect chars.
        var candidates: List<StringBuilder> = listOf(StringBuilder(original))
        var anyExpanded = false

        for (i in original.indices) {
            val c = original[i]
            val prev = original.getOrNull(i - 1)
            val next = original.getOrNull(i + 1)

            // Compute the set of branches for this position. Digits get
            // mapped to plausible letters (existing behaviour); letters
            // get mapped to plausible digits ONLY inside brand-shape
            // tokens AND only at word-leading or digit-adjacent positions.
            val branches: List<Char?> = when {
                c.isDigit() -> {
                    val prevIsLetter = prev?.isLetter() == true
                    val nextIsLetter = next?.isLetter() == true
                    if (!prevIsLetter && !nextIsLetter) emptyList()
                    else digitBranches(c, prev, next)
                }
                c.isLetter() && brandLike -> {
                    // Letter→digit (new). Trigger only at positions where
                    // a digit is plausible:
                    //   - start of the whole token (most common case:
                    //     '8BitDo' read as 'SBitDo' — the leading 8 got
                    //     OCR'd as S)
                    //   - directly adjacent to existing digits (e.g.
                    //     'R2-D2' read as 'RZ-D2' — the Z is adjacent
                    //     to a digit)
                    val atWordStart = (i == 0) ||
                        (prev != null && !prev.isLetterOrDigit())
                    val prevIsDigit = prev?.isDigit() == true
                    val nextIsDigit = next?.isDigit() == true
                    if (!atWordStart && !prevIsDigit && !nextIsDigit) emptyList()
                    else letterToDigitBranches(c)
                }
                else -> emptyList()
            }
            if (branches.isEmpty()) continue

            anyExpanded = true
            val newCandidates = mutableListOf<StringBuilder>()
            for (cand in candidates) {
                newCandidates += expandBranches(cand, i, branches)
            }
            candidates = newCandidates.distinctBy { it.toString() }.take(MAX_CANDIDATES)
        }

        // If neither the plate fast path nor the general loop produced
        // anything, return empty. Both paths produce candidates in their
        // own format; we merge plate-first since plate detection is
        // specific (and therefore higher confidence than the loose
        // general heuristic) for plate-shaped tokens.
        if (!anyExpanded && plateCandidates.isEmpty()) return emptyList()

        // Strip deletion-sentinel chars, filter out anything identical to
        // original, dedupe, cap. The sentinel was used during expansion
        // to keep position indices stable across deletes; final output
        // must not contain it.
        val generalCands = candidates
            .map { it.toString().replace("\u0000", "") }
            .filter { it != original }

        return (plateCandidates + generalCands)
            .distinct()
            .take(MAX_CANDIDATES)
    }

    /**
     * Backwards-compatible wrapper: returns the first repair candidate, or
     * null if none. Used by older call sites; new ones should use
     * [repairCandidates] directly to get all branches.
     */
    fun repairOrNull(original: String): String? =
        repairCandidates(original).firstOrNull()

    /**
     * Cap on how many candidates we'll carry through expansion. Each
     * ambiguous digit forks the set ≈2x, so 5 ambiguous digits would
     * produce 32 candidates without a cap. 8 is plenty for the model to
     * inspect while keeping prompt size reasonable.
     */
    private const val MAX_CANDIDATES = 8

    /**
     * Apply [branches] at position [origIndex] in [cand] (which already
     * has its prior edits baked in). Position offsets are tracked by
     * counting how many characters cand has that were NOT in original
     * yet — but since our only operations are 1-char-substitution and
     * 1-char-deletion, and we process indices in order, we can compute
     * the mapping by walking.
     *
     * Actually simpler: each builder shadows the original index-for-index
     * UNLESS we've deleted earlier characters. We track that via
     * [findOriginalPosition].
     */
    private fun expandBranches(
        cand: StringBuilder,
        origIndex: Int,
        branches: List<Char?>
    ): List<StringBuilder> {
        // Find this candidate's CURRENT position for origIndex by counting
        // how the candidate has been edited. We tag deleted positions with
        // a special sentinel that gets cleaned at the end. But to avoid
        // sentinel complexity, we just rebuild each branch from the start
        // each time using the candidate's existing chars.
        //
        // Pragmatic: since our edits are localized (substitute or delete a
        // single char), we keep the candidate string indexed identically to
        // the original AS WE EXPAND, by representing "delete" as a marker
        // char that we strip at the very end. Marker chars don't appear in
        // OCR text. We use '\u0000'.
        val out = mutableListOf<StringBuilder>()
        for (branch in branches) {
            val copy = StringBuilder(cand.toString())
            if (branch == null) {
                // Delete: mark with a sentinel we'll strip later
                copy.setCharAt(origIndex, '\u0000')
            } else {
                copy.setCharAt(origIndex, branch)
            }
            out += copy
        }
        return out
    }

    /**
     * The plausible interpretations of a digit at this position. A null
     * branch means "this digit is likely a stray mark; delete it." Order
     * matters - first item is the most likely interpretation.
     *
     * For most digits we return two branches: the most common letter
     * substitution, plus a "delete" option (the digit was actually just
     * a mark on the sign that the OCR mistook for a character). The
     * delete branch is especially important for '0', since the curve of
     * a D or O can be misread as a leading 0 separate from the letter
     * itself.
     */
    private fun digitBranches(digit: Char, prev: Char?, next: Char?): List<Char?> {
        val ctxUpper = isUpperContext(prev, next)
        return when (digit) {
            '0' -> listOf(if (ctxUpper) 'O' else 'o', null)  // O, or delete
            '1' -> listOf(if (ctxUpper) 'I' else 'l', null)  // I/l, or delete
            '5' -> listOf(if (ctxUpper) 'S' else 's')
            '8' -> listOf(if (ctxUpper) 'B' else 'b')
            '6' -> listOf(if (ctxUpper) 'G' else 'g')
            '2' -> listOf(if (ctxUpper) 'Z' else 'z')
            else -> emptyList()  // 3, 4, 7, 9 don't have strong analogs
        }
    }

    /**
     * Inverse of [digitBranches]: when a letter in a brand-like token
     * might actually be an OCR-misread digit. Most common case is the
     * leading character of a brand identifier ('8BitDo' read as
     * 'SBitDo' — the curved 8 became an S). We emit the most likely
     * digit first; ambiguous cases get a second candidate.
     *
     * Symmetry with [digitBranches]:
     *   - letter O ↔ digit 0
     *   - letter I/l ↔ digit 1
     *   - letter S ↔ digit 8 (primary) or 5 (secondary). Both 5 and 8
     *     have curve shapes that read as S in stylized fonts. '8BitDo'
     *     is the canonical 8↔S case.
     *   - letter B ↔ digit 8
     *   - letter G ↔ digit 6
     *   - letter Z ↔ digit 2
     *
     * Returns empty list for letters with no good digit analog.
     */
    private fun letterToDigitBranches(letter: Char): List<Char?> {
        return when (letter.lowercaseChar()) {
            'o' -> listOf('0')
            'i' -> listOf('1')
            'l' -> listOf('1')
            's' -> listOf('8', '5')  // 8BitDo headline case; 5 secondary
            'b' -> listOf('8')
            'g' -> listOf('6')
            'z' -> listOf('2')
            else -> emptyList()
        }
    }

    /**
     * Heuristic: does [s] look like a stylized brand/identifier token
     * where letter→digit OCR confusion is plausible? Only when this
     * returns true do we consider swapping letters for digits.
     *
     * True (would consider letter→digit):
     *   - 'SBitDo' — uppercase first letter, lowercase continuation,
     *     then more capitals: classic mixed-case brand identifier
     *   - 'iPhone15Pro' — mixed case AND contains digits already
     *   - 'R2D2' — contains digits already
     *
     * False (we would NOT touch letters):
     *   - 'Stop' — single capital, lowercase rest, normal word
     *   - 'OPEN' — all caps, no mixed-case shape
     *   - 'London Eye' — multi-word place name
     *   - 'Hello' — single capital, no second capital
     *
     * Defaults conservative: when in doubt, false. Better to miss a
     * brand fix than to corrupt a normal word.
     */
    private fun looksLikeBrandToken(s: String): Boolean {
        val t = s.trim()
        if (t.length < 4) return false               // too short to judge
        if (t.contains(' ')) return false            // multi-word ≠ brand token
        val hasDigit = t.any { it.isDigit() }
        val hasLetter = t.any { it.isLetter() }
        if (hasDigit && hasLetter) return true       // mixed already = brand-ish
        if (!hasLetter) return false
        // Mixed-case shape detector: uppercase first letter (or 'i'/'l'
        // for iPhone-style), at least one lowercase letter after, AND
        // at least one MORE uppercase letter after that lowercase.
        val firstLetter = t.first { it.isLetter() }
        val leadOk = firstLetter.isUpperCase() ||
            firstLetter == 'i' || firstLetter == 'l'
        if (!leadOk) return false
        var sawLowerAfterFirst = false
        var sawUpperAfterLower = false
        var seenFirstLetter = false
        for (ch in t) {
            if (!ch.isLetter()) continue
            if (!seenFirstLetter) { seenFirstLetter = true; continue }
            if (ch.isLowerCase()) sawLowerAfterFirst = true
            else if (sawLowerAfterFirst && ch.isUpperCase()) sawUpperAfterLower = true
        }
        return sawLowerAfterFirst && sawUpperAfterLower
    }

    private fun isUpperContext(prev: Char?, next: Char?): Boolean {
        // Prefer the prev side (left context) when present; fall back to
        // next. If both are letters we go with whichever isn't a space.
        // Default uppercase when there's no letter context, since
        // standalone OCR-suspicious digits in signage are almost always
        // uppercase.
        val l = prev?.takeIf { it.isLetter() }
        val r = next?.takeIf { it.isLetter() }
        return when {
            l != null -> l.isUpperCase()
            r != null -> r.isUpperCase()
            else -> true
        }
    }

    /**
     * UK postcode shape detector. Matches patterns like SW1A 1AA, M1 1AE,
     * EC2M 3WA. If a token matches, we DON'T repair its digits - they're
     * deliberate.
     */
    private fun looksLikePostcode(s: String): Boolean {
        val t = s.trim().uppercase()
        // Loose UK postcode pattern: 1-2 letters, 1-2 digits, optional
        // letter, optional space, then 1 digit + 2 letters. Designed to
        // catch common UK forms without being super strict.
        val uk = Regex("^[A-Z]{1,2}[0-9][A-Z0-9]?\\s?[0-9][A-Z]{2}$")
        if (uk.matches(t)) return true
        // US ZIP and ZIP+4
        val us = Regex("^[0-9]{5}(-[0-9]{4})?$")
        if (us.matches(t)) return true
        return false
    }

    /**
     * Phone number shape detector. Anything that's overwhelmingly digits
     * with maybe some separators is left alone - we don't want to turn
     * "052-555-0123" into "OSZ-SSS-OIZ3".
     */
    private fun looksLikePhoneNumber(s: String): Boolean {
        val cleaned = s.filter { it.isDigit() }
        if (cleaned.length < 7) return false
        // If at least 7 digits AND digits are >50% of the string, treat
        // as a phone number. Catches "052-555-0123", "+44 20 7946 0958",
        // "(212) 555-0100", etc.
        return cleaned.length.toDouble() / s.length >= 0.5
    }

    /**
     * One vehicle-plate format template. [template] is the shape using
     *   'L' = a letter must appear here (will not be touched by repair)
     *   'D' = a digit position - letter-shaped OCR artifacts here are
     *         what we want to swap back to digits
     *   ' ' = optional whitespace - token may or may not have a space here
     *
     * The repair logic is country-agnostic; it just consults the
     * template to know which positions are digit-slots. Adding a new
     * country = one new entry in [PLATE_PATTERNS].
     */
    private data class PlatePattern(val name: String, val template: String)

    /**
     * Known plate formats. NOT exhaustive - just the ones we've validated
     * give clean repairs without false positives. Easy to extend.
     *
     * Note that the UK and Romanian county formats collide on the
     * "LL DD LLL" shape (both look identical to OCR). That's fine - the
     * repair is identical regardless of which country it actually is.
     * We don't need to identify the country, just identify the SHAPE.
     */
    private val PLATE_PATTERNS = listOf(
        // United Kingdom (post-2001): "BF14 FDC"
        PlatePattern("UK 2001+", "LL DD LLL"),
        // Romania, county prefixes (Cluj=CJ, Brașov=BV, etc): "CJ 123 ABC"
        // The 2-digit variant ("CJ 12 ABC") is identical to UK shape and
        // already covered above.
        PlatePattern("Romania county", "LL DDD LLL"),
        // Romania, București/Ilfov single-letter prefix: "B 123 ABC"
        PlatePattern("Romania București", "L DDD LLL"),
        // France post-2009 / Italy modern: "AB 123 CD" (also "AB-123-CD"
        // in source — but at OCR-time the dashes are usually dropped or
        // become spaces, so we match the space-separated form).
        PlatePattern("France/Italy", "LL DDD LL"),
        // Spain post-2000: "1234 ABC"
        PlatePattern("Spain 2000+", "DDDD LLL"),
    )

    /**
     * Does [token] fit [template]? Spaces in the template are optional -
     * the token can have a space at the same position, or no space at all
     * (e.g. "BF14FDC" matches "LL DD LLL"). Letter-confusable characters
     * (I, L, O, Z, S, B, G) count as VALID in digit slots - that's
     * exactly the OCR mistake we're detecting.
     */
    private fun matchesPlateTemplate(token: String, template: String): Boolean {
        val tokenCompact = token.replace(" ", "").uppercase()
        val tmplCompact = template.replace(" ", "")
        if (tokenCompact.length != tmplCompact.length) return false
        for (i in tmplCompact.indices) {
            val expected = tmplCompact[i]
            val actual = tokenCompact[i]
            val ok = when (expected) {
                'L' -> actual.isLetter()
                'D' -> actual.isDigit() || actual in "IOLZSBG"
                else -> false  // unknown template char - shouldn't happen
            }
            if (!ok) return false
        }
        return true
    }

    /**
     * Vehicle-plate shape detector. Tries every entry in [PLATE_PATTERNS]
     * and returns true on first hit. Country-agnostic.
     *
     * The general brand-token heuristic [looksLikeBrandToken] requires
     * mixed case (uppercase + lowercase) which vehicle plates never have -
     * so without this dedicated check they'd fall through to no repair
     * at all. That was the original "YGII BXJ" miss.
     */
    private fun looksLikeVehiclePlate(token: String): Boolean {
        return PLATE_PATTERNS.any { matchesPlateTemplate(token, it.template) }
    }

    /**
     * For a token matching ANY entry in [PLATE_PATTERNS], emit candidates
     * where letter-shaped OCR artifacts in the digit slots are swapped
     * back to digits using the standard confusion mapping.
     *
     *   "YGII BXJ" -> ["YG11 BXJ"]     (UK / RO county shape)
     *   "B I23 ABC" -> ["B 123 ABC"]   (RO București shape; I→1)
     *   "AB I23 CD" -> ["AB 123 CD"]   (France/Italy)
     *   "I234 ABC" -> ["1234 ABC"]     (Spain)
     *   "BF14 FDC" -> []               (already valid, no repair)
     *
     * Returns empty if the token matches no template, OR if all digit
     * slots already contain real digits (nothing to repair).
     */
    private fun vehiclePlateRepair(token: String): List<String> {
        // Find the first template this token fits. If multiple templates
        // could match (e.g. same shape appearing under multiple national
        // formats), the repair is identical anyway - the only thing
        // template tells us is which positions are digit-slots.
        val template = PLATE_PATTERNS.firstOrNull {
            matchesPlateTemplate(token, it.template)
        }?.template ?: return emptyList()

        val tokenCompact = token.replace(" ", "").uppercase()
        val tmplCompact = template.replace(" ", "")
        val originalSpaceIdxs = token.withIndex()
            .filter { it.value == ' ' }
            .map { it.index }

        // For each compact position, build the list of plausible chars
        // (just the original char if it's already correct; the digit
        // equivalent(s) if it's a letter sitting in a digit slot).
        val perPos: List<List<Char>> = tokenCompact.mapIndexed { i, c ->
            val expected = tmplCompact[i]
            if (expected == 'D' && !c.isDigit()) {
                when (c) {
                    'I', 'L' -> listOf('1')
                    'O' -> listOf('0')
                    'Z' -> listOf('2')
                    'S' -> listOf('5')
                    'B' -> listOf('8')
                    'G' -> listOf('6')
                    else -> listOf(c)  // can't repair, leave alone
                }
            } else {
                listOf(c)
            }
        }

        // Cartesian product across positions. With 2-4 digit slots and
        // typically 1 option each (most letter→digit mappings are
        // unambiguous), this is bounded - no need for the StringBuilder
        // expansion the general path uses.
        var compactCands: List<String> = listOf("")
        for (opts in perPos) {
            compactCands = compactCands.flatMap { p -> opts.map { c -> p + c } }
        }

        // Re-insert any spaces that were in the original at the same
        // indices (sort descending so each insertion doesn't shift the
        // others). Skip any candidate that's identical to the input.
        val results = mutableSetOf<String>()
        for (cand in compactCands) {
            if (cand == tokenCompact) continue
            val withSpaces = StringBuilder(cand)
            for (idx in originalSpaceIdxs.sortedDescending()) {
                withSpaces.insert(idx, ' ')
            }
            results += withSpaces.toString()
        }
        return results.toList()
    }
}
