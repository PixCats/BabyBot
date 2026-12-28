package baby.bot.app.tools.builtin

import android.content.Context
import android.util.Log
import baby.bot.app.managers.StateManager
import baby.bot.app.managers.search.PersistentSearchCache
import baby.bot.app.model.MessageRole
import baby.bot.app.model.PhotoClues
import baby.bot.app.model.PhotoMetadata
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.ImageUtils
import baby.bot.app.utils.PerceptualHash
import baby.bot.app.utils.WebImageMatcher
import com.google.gson.JsonObject

/**
 * Tools that work with photo content the user has attached.
 *
 *  - [GetPhotoMetadataTool]      cheap EXIF / GPS / device lookup
 *  - [FindImageMatchOnlineTool]  perceptual-hash matcher against
 *                                 image URLs from a web search
 *
 * Designed to be called together by the model: EXIF first (instant,
 * answers "where was this taken" via GPS when present), then web image
 * match if visual identification is needed.
 */

/**
 * How many user messages back we'll look for an attached image. Matches
 * the convention used by ImageMemoryTools so behaviour feels consistent
 * across all image-aware tools.
 *
 * Rationale: 3 lets the model reference an image attached one or two
 * messages ago when the user follows up ("where is THAT one?"), but
 * doesn't reach so far back that it picks up an old, unrelated image.
 */
private const val LATEST_IMAGE_LOOKBACK = 3

/**
 * Lightweight carrier for textual context from the search pages
 * underlying a find_image_match_online call. Unifies the fresh-search
 * path (rich markdown content) and the cached-fallback path (shorter
 * snippets) under a single shape so the formatter doesn't need two
 * code paths.
 *
 * Surfaced to the model in the "no strict match" branch as the
 * lifeline that lets it answer "what is this place?" using textual
 * context (addresses, phone numbers, business listings, hours,
 * postcodes) even when perceptual hashing couldn't bridge the visual
 * gap between the user's photo and what's online.
 */
private data class PhotoTextSource(
    val title: String,
    val url: String,
    val body: String
)

/**
 * Payload returned by the search step inside executeMatch(). Carries
 * the image URL list to fingerprint, a human-readable label for the
 * source ("a search for X" / "the cached results"), the text bodies of
 * the source pages, AND a map from each image URL back to the page it
 * was found on. The last field lets us surface the source page's
 * content alongside a matched image - so when the model finds 8BitDo
 * controller image #5, we can also tell it "this image lives on the
 * Amazon product page for the 8BitDo Ultimate 2 Wireless Controller,
 * sold for $59.99, supports Switch/PC/Android" - turning a thin
 * "I found an 8BitDo controller" answer into a rich product
 * description.
 */
private data class PhotoSearchPayload(
    val urls: List<String>,
    val sourceDescription: String,
    val textSources: List<PhotoTextSource>,
    val imageToSource: Map<String, String?>
)

/**
 * Return the (image-list, metadata-list) pair from the latest user message
 * that has attachments. Returns null if there's no recent message with
 * any images. The two lists are parallel by index - imageMetadata[i] is
 * the EXIF for images[i], where metadata may be null for entries that
 * had no extractable EXIF.
 */
private fun findLatestImagesAndMetadata(): Pair<List<String>, List<PhotoMetadata?>>? {
    val msgs = StateManager.messages.value
    var userSeen = 0
    for (msg in msgs.asReversed()) {
        if (msg.role != MessageRole.USER) continue
        // Skip our own injected hidden messages - they're user-role but
        // they're tool plumbing, not actual user attachments.
        if (msg.isHiddenFromChat) continue
        userSeen++
        if (msg.images.isNotEmpty()) {
            return msg.images to msg.imageMetadata
        }
        if (userSeen >= LATEST_IMAGE_LOOKBACK) return null
    }
    return null
}

/**
 * Twin of [findLatestImagesAndMetadata] but returns the parallel clues
 * list instead. Same lookback semantics, same skip rules. Returns null
 * when no recent user message has any images.
 */
private fun findLatestImagesAndClues(): Pair<List<String>, List<PhotoClues?>>? {
    val msgs = StateManager.messages.value
    var userSeen = 0
    for (msg in msgs.asReversed()) {
        if (msg.role != MessageRole.USER) continue
        if (msg.isHiddenFromChat) continue
        userSeen++
        if (msg.images.isNotEmpty()) {
            return msg.images to msg.imageClues
        }
        if (userSeen >= LATEST_IMAGE_LOOKBACK) return null
    }
    return null
}

/**
 * Look up EXIF / camera metadata for an image the user has attached.
 *
 * Returns location (with reverse-geocoded place name), capture date,
 * device, and editing-software info - whichever of these were embedded
 * in the original file. Many images have NO useful metadata (social
 * media strips it on upload, screenshots have none) - the tool says so
 * cleanly when that's the case.
 *
 * Calling this tool first is cheap and often answers "where was this
 * taken?" / "what kind of phone shot this?" without any web search.
 * For images that have GPS, the tool returns a place name like "Loch
 * Ness, Inverness-shire, Scotland" which is usually the whole answer.
 */
class GetPhotoMetadataTool : Tool {
    override val name = "get_photo_metadata"
    override val description =
        "Read EXIF / camera metadata from the user's most-recently attached image. " +
        "Returns GPS location (with a place name like 'Loch Ness, Scottish Highlands' " +
        "when coordinates are present), capture date, device make/model, and editing " +
        "software when available. " +
        "USE THIS FIRST for questions like 'where was this taken', 'where is this place', " +
        "'when did I take this', 'what phone shot this' - if the photo has GPS embedded " +
        "(common for personal phone photos with location turned on), this answers the " +
        "question instantly with no web search needed. " +
        "DON'T use for screenshots, downloaded images, product photos, memes, or " +
        "anything that's clearly not a user-taken photo - those have no useful EXIF " +
        "and the tool will return 'no useful metadata'. " +
        "Use image_index for multi-image attachments (0 = first attached image)."

    override val parameters: JsonObject = schema {
        intParam(
            "image_index",
            "Which attached image to read metadata from, 0-based. " +
            "Defaults to 0 (first image) if omitted. " +
            "Only useful when the user attached multiple images in one message.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val pair = findLatestImagesAndMetadata()
            ?: return "No recent image attachment was found in the conversation. " +
                "Ask the user to attach the image first."

        val (images, metadataList) = pair
        val idx = args.intArg("image_index") ?: 0

        if (idx < 0 || idx >= images.size) {
            return "image_index $idx is out of range - " +
                "the user attached ${images.size} image(s). " +
                "Valid indices are 0..${images.size - 1}."
        }

        // metadataList is parallel to images by index, but its length may
        // be 0 for older saved conversations from before metadata existed.
        // Treat missing-by-index as "no metadata available."
        val metadata: PhotoMetadata? = metadataList.getOrNull(idx)

        if (metadata == null) {
            return "Image #$idx was attached without any extracted metadata. " +
                "This usually means the image was attached before metadata extraction " +
                "was added, or it came from a source that doesn't preserve EXIF."
        }

        val text = metadata.toModelPromptText()
        if (text == null) {
            return "Image #$idx has no useful metadata - no GPS, no capture date, " +
                "and no device info were embedded in the file. This is normal for " +
                "screenshots, images downloaded from social media or the web, memes, " +
                "or edited images that had their EXIF stripped. " +
                "If you need to identify what's IN the image, use image-search or " +
                "ask the user for context instead of trying metadata."
        }

        return buildString {
            append("Metadata for image #$idx:\n")
            append(text)
        }
    }
}

/**
 * Search the web for images and find which (if any) visually match the
 * user's most-recently attached image.
 *
 * Uses perceptual hashing (dHash) to compare the user's image against
 * each fetched candidate. Candidate bytes are NOT persisted - we fetch,
 * fingerprint (~50ms each), discard. So matching against 50 candidates
 * uses ~5-10MB of transient bandwidth, zero disk footprint.
 *
 * Stops early as soon as a near-exact match (distance <= 4 of 64 bits)
 * is found - typically after the first 10-20 candidates if the user's
 * image is from a popular source.
 *
 * # When the model should call this
 *
 *  - User attaches a photo of a place ("where is this?") AFTER EXIF
 *    didn't have GPS or wasn't enough
 *  - User attaches a photo of a product ("what is this thing?") and
 *    visual identification is needed
 *  - User attaches a photo of a person or object and asks "find this
 *    online" / "is this from somewhere I've seen"
 *
 * # When NOT to call
 *
 *  - User asked a question that doesn't require visual identification
 *    (e.g. "edit this photo", "describe what you see")
 *  - EXIF already gave a complete answer (e.g. GPS coords with a place
 *    name) - don't waste the network roundtrips
 *  - No image is attached
 */
class FindImageMatchOnlineTool : Tool {
    override val name = "find_image_match_online"
    override val description =
        "PREFERRED TOOL FOR IDENTIFYING ANYTHING IN AN ATTACHED IMAGE — products, " +
        "landmarks, art, animals, branded items. Does what plain 'search' does AND " +
        "also runs perceptual-hash comparison between the user's actual image " +
        "bytes and the web's image bytes. The visual comparison step prevents " +
        "hallucinating brand names or labels you misread — if you think a " +
        "controller says 'XBADE' but it's actually '8BitDo', the hashes against " +
        "real 8BitDo product photos will MATCH and the XBADE photos will NOT, so " +
        "you ship the right brand. " +
        "\n" +
        "ALWAYS PREFER THIS over plain 'search' when the user attached an image " +
        "and you're identifying anything visual. Plain search reads page text and " +
        "can confirm whatever wrong brand name you invent; this tool checks " +
        "PIXELS, which can't be fooled by hallucinated text. " +
        "\n" +
        "USAGE: Pass a SPECIFIC search query describing what you see — " +
        "'8BitDo Ultimate controller', 'Bran Castle Romania', 'Loch Ness Scotland'. " +
        "Be honest in the query — if you're not sure of a brand, search by " +
        "category ('black wireless game controller') and let the matcher rank " +
        "the visual hits. Strong match (>=0.94) → definitive ID, exact same image. " +
        "Moderate match (0.70-0.94) → same subject likely (same product/landmark/" +
        "scene from different angle, lighting, or crop). " +
        "**When you get a STRONG match (similarity >=0.94 / distance <=4), STOP " +
        "CALLING TOOLS and answer the user immediately.** A STRONG match means the " +
        "image is essentially identical to one online — the identification is " +
        "complete. Further tool calls are wasted effort. Just commit to an answer " +
        "using the matched URL's host and the surrounding search context. " +
        "No match → tell the user honestly, then optionally fall back to plain " +
        "search for context. Returns in 5-15 seconds with hits in the first batch. " +
        "Use image_index for multi-image attachments (0 = first attached image).\n" +
        "\n" +
        "MULTI-SEARCH STRATEGY (very important for outdoor/storefront/streetscape " +
        "photos with multiple visible signs): " +
        "When the auto-context shows MULTIPLE distinct OCR text fragments " +
        "(business names, brand names, place names, websites), DO NOT pick just " +
        "one and commit. Call this tool MULTIPLE TIMES in the SAME TURN, once " +
        "per distinct identifying token, then triangulate the results. " +
        "Example: a Romanian street photo showing 'PETRU EXCHANGE', 'crişul', " +
        "'Gradealife.ro', 'vodafone' — searching only 'PETRU EXCHANGE' tells you " +
        "nothing about location because exchange offices exist everywhere. But " +
        "'crişul' is the name of a specific shopping center in Oradea, " +
        "'Gradealife.ro' is a specific website you can identify, and together " +
        "they triangulate to a precise location. Three cheap searches beat one " +
        "expensive guess. Skip well-known generic brands (Vodafone, McDonald's, " +
        "L'Oreal, Coca-Cola) — they're everywhere and don't identify location.\n" +
        "\n" +
        "DO NOT INVENT GEOGRAPHY: if the auto-context doesn't tell you the city " +
        "or country, do NOT add 'Bucharest', 'London', 'Tokyo' etc to your query " +
        "based on guesswork. A Romanian-language sign could be Bucharest, Cluj, " +
        "Iași, Oradea, Timișoara, or any other Romanian city. Pass OCR tokens " +
        "verbatim and let the search results reveal the actual location."

    override val parameters: JsonObject = schema {
        stringParam(
            "query",
            "Search query describing what's IN the image. Be specific: 'Loch Ness Scottish " +
            "Highlands' is better than 'lake'. " +
            "Optional: if omitted, uses images from the most recent search in this " +
            "conversation. PREFERRED to pass a query explicitly so the tool can do a " +
            "fresh, targeted search.",
            required = false
        )
        stringParam(
            "min_similarity",
            "Minimum similarity to count as a match, 0.0-1.0 (default 0.70). " +
            "Higher = stricter. 0.94 = essentially identical image (same source, " +
            "same crop). 0.80 = very similar (same subject, near-identical framing). " +
            "0.70 = same subject across different photos/angles/lighting — best " +
            "for product/landmark identification across sources. " +
            "Pass as a decimal string like \"0.70\".",
            required = false
        )
        intParam(
            "image_index",
            "Which attached image to match against, 0-based. Defaults to 0.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val queryRaw = args.stringArg("query")?.trim()
        val minSimilarity = parseMinSimilarity(args.stringArg("min_similarity"))
        val imageIndex = args.intArg("image_index") ?: 0

        // 1. Get target image (base64) and the parallel-by-index metadata.
        val pair = findLatestImagesAndMetadata()
            ?: return "ERROR: no recent attached image to match. " +
                "Ask the user to attach a photo first."
        val (images, _) = pair
        if (imageIndex < 0 || imageIndex >= images.size) {
            return "ERROR: image_index $imageIndex is out of range " +
                "(user attached ${images.size} image(s), valid 0..${images.size - 1})."
        }
        val targetBase64 = images[imageIndex]

        // 2. Compute target phash from the base64-encoded JPEG.
        //
        // We use computeSquare (NOT compute) because this hash will be
        // compared against candidate hashes from WebImageMatcher, which
        // also uses computeSquare. Mixing the two hash functions would
        // produce garbage hamming distances (different algorithms = no
        // relationship between bit positions).
        //
        // The square-crop pre-step normalizes for the aspect-ratio
        // mismatch between phone photos (typically 4000x1868 = aspect
        // 2.14) and web product photos (typically square or 4:3). Without
        // it, the same controller produces wildly different hashes from
        // pure aspect distortion before any actual visual difference.
        val targetBitmap = ImageUtils.base64ToBitmap(targetBase64)
            ?: return "ERROR: couldn't decode the user's attached image to compute its fingerprint."
        val targetPhash = try {
            PerceptualHash.computeSquare(targetBitmap)
        } catch (e: Exception) {
            targetBitmap.recycle()
            return "ERROR: couldn't fingerprint the user's image: ${e.message ?: "unknown error"}"
        }
        // If the user has an embedding model active, also compute the
        // source image's embedding here. We pass it to WebImageMatcher
        // so it can re-rank top candidates by semantic similarity
        // (catches "same object, different photo" matches that phash
        // alone misses). When no model is active, this returns null and
        // matchOnline silently falls back to phash-only behavior.
        val targetEmbedding = if (baby.bot.app.utils.VisualEmbedder.isAvailable(ctx)) {
            try {
                baby.bot.app.utils.VisualEmbedder.embed(ctx, targetBitmap)
            } catch (e: Exception) {
                Log.w("PhotoMatchTools", "source embedding failed: ${e.message}")
                null
            }
        } else null
        targetBitmap.recycle()

        val conversationId = StateManager.activeConversationId.value ?: "default"

        // 3. Get candidate image URLs AND textual sources. Two paths:
        //    (a) query supplied -> fresh search via orchestrator (cached if seen
        //        before in this conversation, fast)
        //    (b) query omitted -> load last cached search bundle's images
        //    (c) neither -> productive error pointing model at the fix
        //
        // The text sources are surfaced back to the model in the failure
        // branch below (when phash finds no strong match). Without them,
        // the model only saw image URLs - throwing away addresses, phone
        // numbers, business listings, hours, etc. that were ALREADY
        // fetched and ranked by the search orchestrator. With them, the
        // model can answer "what's this place?" even when the visual
        // pipeline fails, by reasoning from the textual context. Free
        // information we used to discard.
        val payload: PhotoSearchPayload = if (!queryRaw.isNullOrBlank()) {
            val digest = baby.bot.app.managers.search.SearchOrchestrator.orchestrate(
                ctx = ctx,
                conversationId = conversationId,
                query = queryRaw,
                intent = baby.bot.app.model.SearchIntent.GENERAL,
                depth = baby.bot.app.model.SearchDepth.QUICK
            )
            // Fresh search: digest.sources has rich markdown content
            // (page text, already extracted + cleaned + per-source-capped
            // by SearchOrchestrator). Use that as the body.
            val sources = digest.sources.map { s ->
                PhotoTextSource(title = s.title, url = s.url, body = s.markdown)
            }
            // Build image→source-page lookup so matched images can be
            // tied back to the page they live on. Without this we'd
            // have only the image URL, no way to surface what the page
            // was about.
            val imageToSrc = digest.images.associate { it.url to it.sourceUrl }
            PhotoSearchPayload(
                urls = digest.images.map { it.url },
                sourceDescription = "a search for \"$queryRaw\"",
                textSources = sources,
                imageToSource = imageToSrc,
            )
        } else {
            // Fallback: use the most recent cached bundle's images. listQueries
            // returns queries sorted by lastModified desc, so [0] is most recent.
            val lastQuery = PersistentSearchCache.listQueries(ctx, conversationId)
                .firstOrNull()
            if (lastQuery == null) {
                // No cache, no query - tell the model EXACTLY what to do next.
                // The previous version said only "'query' is required" which
                // left smaller models with no path forward; this gives a
                // concrete recovery step.
                return "ERROR: no 'query' argument was supplied AND there's no recent " +
                    "search in this conversation to fall back on. " +
                    "RECOMMENDED FIX: look at the user's attached image, describe what " +
                    "you see (e.g. 'Bran Castle Romania', 'Loch Ness Scotland', '8BitDo " +
                    "controller'), and call this tool AGAIN passing that as the 'query' " +
                    "parameter. The tool will then search for that subject and match " +
                    "the resulting images against the user's photo."
            }
            val bundle = PersistentSearchCache.loadBundle(ctx, conversationId, lastQuery)
            if (bundle == null) {
                return "ERROR: no 'query' argument was supplied and the last cached " +
                    "search couldn't be loaded. Please call this tool again with a " +
                    "'query' parameter describing what's in the user's image."
            }
            // Cached path: only short snippets are persisted (full markdown
            // would be too heavy for the on-disk cache). Snippets are
            // enough for the model to reason about brand / place name /
            // basic context, just not as rich as a fresh search.
            val sources = bundle.results.map { r ->
                PhotoTextSource(title = r.title, url = r.url, body = r.snippet)
            }
            val imageToSrc = bundle.images.associate { it.url to it.sourceUrl }
            PhotoSearchPayload(
                urls = bundle.images.map { it.url },
                sourceDescription = "the last cached search (\"$lastQuery\")",
                textSources = sources,
                imageToSource = imageToSrc,
            )
        }

        val urls = payload.urls
        val sourceDescription = payload.sourceDescription
        val textSources = payload.textSources
        val imageToSource = payload.imageToSource

        if (urls.isEmpty()) {
            return "Search returned no image candidates for $sourceDescription - " +
                "either the search didn't yield image results, or all sources were blocked. " +
                "Try calling this tool again with a more specific query describing the " +
                "image's subject, or tell the user the image couldn't be identified online."
        }

        // 4. Run the phash-based match against the URL set. Bytes are
        // transient - fetched, fingerprinted, freed. Early-exit kicks in
        // if a near-exact match is found in any batch.
        val outcome = WebImageMatcher.matchOnline(
            ctx = ctx,
            targetPhash = targetPhash,
            urls = urls,
            targetEmbedding = targetEmbedding,
            minSimilarity = minSimilarity
        )
        val matches = outcome.strictMatches

        // 5. Format result for the model.
        //
        // Two cases:
        //   (a) Strict matches above threshold → confident answer, list them.
        //   (b) No strict matches but the search did surface candidates →
        //       show the 5 closest by distance with a clear "couldn't
        //       confirm visually but here's what's nearest" framing. This
        //       is genuinely useful for product photos: the user's photo
        //       and the official product photo of the SAME product often
        //       land at distance 16-22 (just above the 12 threshold)
        //       because of background/angle/lighting differences. Showing
        //       these to the model lets it reason about brand and model
        //       from the URLs ("the closest is an 8BitDo product page →
        //       it's an 8BitDo controller") even when phash couldn't
        //       confirm with strict criteria.
        if (matches.isEmpty()) {
            val nearest = outcome.allByDistance.take(5)
            return buildString {
                append("No strict matches above ${(minSimilarity * 100).toInt()}% similarity ")
                append("threshold from ${urls.size} candidates in $sourceDescription. ")
                if (nearest.isEmpty()) {
                    append("All fetches failed - search may not have returned " +
                        "real image URLs. Tell the user the image couldn't be " +
                        "identified online and suggest trying a different query.")
                } else {
                    append("Closest 5 candidates by perceptual hash (NOT confirmed " +
                        "matches, but useful context — same product photographed " +
                        "differently often lands at distance 14-22 which is just " +
                        "below the strict threshold):\n")
                    nearest.forEachIndexed { i, m ->
                        val pct = (m.similarity * 100).toInt()
                        val tier = when {
                            m.hammingDistance <= 16 -> "PROBABLY SAME SUBJECT"
                            m.hammingDistance <= 24 -> "POSSIBLY RELATED"
                            else -> "WEAK / UNRELATED"
                        }
                        append("${i + 1}. [$tier, $pct% sim, distance ${m.hammingDistance}] ${m.url}\n")
                    }
                    append("\nIf the top entry is tier PROBABLY SAME SUBJECT or ")
                    append("POSSIBLY RELATED and its URL points to a brand/product/place ")
                    append("page consistent with your visual reading of the image, you ")
                    append("can confidently name that brand/product/place in your reply. ")
                    append("If everything is tier WEAK / UNRELATED, the image probably ")
                    append("isn't indexed and you should fall back to plain search or ")
                    append("tell the user honestly that visual identification didn't ")
                    append("converge.\n")
                    append("\n")
                    // Also encourage inline-image rendering for the
                    // closest candidate when the model judges it
                    // genuinely similar. Even without a strict match,
                    // showing the user "here's a similar image I
                    // found" alongside the text answer makes the
                    // response feel concrete and verifiable.
                    append("SHOW A SIMILAR IMAGE INLINE: if the top closest candidate ")
                    append("(or any in the list above) visually depicts the same kind ")
                    append("of subject as the user's photo — same product, same place, ")
                    append("same scene type — include its URL using markdown image ")
                    append("syntax on its OWN LINE in your reply:\n")
                    append("    ![similar example](https://example.com/path/to/image.jpg)\n")
                    append("Frame it for the user as \"here's a similar image I found\" ")
                    append("rather than claiming it IS their image. Skip this if ")
                    append("everything in the list is WEAK / UNRELATED.")
                }

                // Text-source enrichment: when phash failed, the textual
                // content from the SAME search pages is exactly the
                // lifeline we need. It often contains the address /
                // postcode / phone / business listing / opening hours
                // that lets the model answer "where / what is this?"
                // confidently even without a visual match.
                //
                // Example: a photo of a shop with the company
                // name visible. Phash returns "no similar image" (the
                // company logo isn't a unique enough hash). But the
                // search pages have the company's full street address,
                // postcode, phone number — sitting right there in
                // digest.sources. Surfacing them lets the model
                // answer the user instead of giving up.
                //
                // Capped to top 3 sources and ~500 chars each to keep
                // the tool result under context budget.
                if (textSources.isNotEmpty()) {
                    val usable = textSources
                        .filter { it.body.isNotBlank() }
                        .take(3)
                    if (usable.isNotEmpty()) {
                        append("\n\n")
                        append("--- TEXTUAL CONTEXT FROM THE SAME SEARCH ---\n")
                        append("(Use this to answer the user when phash visual ")
                        append("matching fails. If the text mentions a specific ")
                        append("address, postcode, phone number, business name, ")
                        append("or location, you CAN report that to the user even ")
                        append("without a confirmed visual match — the search ")
                        append("query already narrowed the candidate set to ")
                        append("pages about the subject in the user's photo.)\n\n")
                        usable.forEachIndexed { i, src ->
                            val titleClean = src.title.takeIf { it.isNotBlank() }
                                ?: "(untitled)"
                            // Collapse internal whitespace + cap body so 3 sources
                            // fit comfortably in the tool result without
                            // ballooning the context window.
                            val bodyCompact = src.body
                                .replace(Regex("\\s+"), " ")
                                .trim()
                                .take(500)
                            append("${i + 1}. $titleClean\n")
                            append("   URL: ${src.url}\n")
                            append("   $bodyCompact")
                            if (src.body.length > 500) append("…")
                            append("\n\n")
                        }
                    }
                }
            }
        }

        return buildString {
            // STRONG match check stays - distance ≤ 4 means "literally
            // the same photograph", which is qualitatively different
            // from "same product, different angle" and gets a stronger
            // commit-now signal to the model.
            val hasStrong = matches.any { it.hammingDistance <= 4 }
            if (hasStrong) {
                append("✅ DEFINITIVE MATCH FOUND — STOP CALLING TOOLS AND ANSWER NOW.\n")
                append("\n")
                append("Found ${matches.size} strict match(es) from $sourceDescription:\n")
            } else {
                append("Found ${matches.size} strict match(es) from $sourceDescription:\n")
            }
            matches.forEachIndexed { i, m ->
                val pct = (m.similarity * 100).toInt()
                val strength = when {
                    m.hammingDistance <= 4 -> "STRONG"
                    m.hammingDistance <= 8 -> "GOOD"
                    else -> "FAIR"
                }
                append("${i + 1}. [$strength, $pct% similar, distance ${m.hammingDistance}] ${m.url}\n")
            }
            append("\n")
            // Surface the source page content for the top matched
            // images. The matched image lives ON a web page, and that
            // page's text often contains the rich detail the user
            // actually wants (product name + model + price + specs,
            // landmark name + history + visiting hours, business name
            // + address + phone). Without this, the model only knows
            // the image URL and falls back to generic statements
            // ("this is an 8BitDo controller") when it could be
            // saying "this is the 8BitDo Ultimate 2 Wireless
            // Controller for Switch, currently $59.99 on Amazon".
            //
            // Dedupe by source URL so we don't show the same Amazon
            // product page 5 times when the matches are 5 different
            // photo angles from the same listing. Cap at top 2 unique
            // sources to keep tool result tight.
            val seenSources = mutableSetOf<String>()
            val sourceBlocks = mutableListOf<PhotoTextSource>()
            for (m in matches) {
                if (sourceBlocks.size >= 2) break
                val srcUrl = imageToSource[m.url] ?: continue
                if (srcUrl in seenSources) continue
                val srcEntry = textSources.firstOrNull { it.url == srcUrl }
                    ?: continue
                if (srcEntry.body.isBlank()) continue
                seenSources.add(srcUrl)
                sourceBlocks.add(srcEntry)
            }
            if (sourceBlocks.isNotEmpty()) {
                append("--- SOURCE PAGE CONTENT FOR TOP MATCHED IMAGE(S) ---\n")
                append("(The matched image was found on the page(s) below. ")
                append("Use this text to enrich your answer with concrete ")
                append("details — product model/name, price, features, ")
                append("address, hours, etc. — instead of giving only a ")
                append("generic identification.)\n\n")
                sourceBlocks.forEachIndexed { i, src ->
                    val titleClean = src.title.takeIf { it.isNotBlank() }
                        ?: "(untitled)"
                    // Collapse internal whitespace, cap body to 500
                    // chars so two sources fit comfortably without
                    // ballooning the tool result.
                    val bodyCompact = src.body
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(500)
                    append("${i + 1}. $titleClean\n")
                    append("   URL: ${src.url}\n")
                    append("   $bodyCompact")
                    if (src.body.length > 500) append("…")
                    append("\n\n")
                }
            }
            // Inline-image instruction applies to ALL matches now, not
            // just STRONG. Whether the match is identical or just
            // visually similar, the user benefits from seeing the
            // matched image inline alongside the answer. The model
            // picks the top match (#1) since that's the highest-ranked
            // by hybrid score.
            append("IMPORTANT — SHOW THE MATCHED IMAGE INLINE: include the ")
            append("top match URL using markdown image syntax on its OWN LINE ")
            append("so the chat UI renders the photo right under your answer:\n")
            append("    ![short description](https://example.com/path/to/image.jpg)\n")
            append("Put this on its own line (blank line before and after) — ")
            append("inline image markdown inside a sentence won't render. Use a ")
            append("short useful alt-text in the brackets (e.g. the product or ")
            append("place name). Showing the image lets the user verify visually ")
            append("that you found what they were asking about.\n")
            append("\n")
            if (hasStrong) {
                append("A STRONG match means the perceptual hashes are essentially ")
                append("identical — this IS the user's image (or a crop/recompress ")
                append("of it). The identification is done. Do NOT call more tools — ")
                append("answer the user now using the URL host and surrounding ")
                append("context from your previous search. ")
                append("Every additional tool call after a STRONG match wastes time ")
                append("and bandwidth without adding new information.")
            } else {
                append("The top match is most likely the source of (or visually ")
                append("similar to) the user's image. Use the URL host and ")
                append("surrounding context from your previous search to give the ")
                append("user a confident answer.")
            }
        }
    }

    /**
     * Parse the optional min_similarity arg (string) into a Float in
     * the valid range. Defaults to 0.50 (distance <= 32 of 64), matching
     * WebImageMatcher's documented matchable range for cross-source
     * "same product different photo" comparisons. Clamps to [0.30, 0.99]
     * - below 0.30 is too permissive (matches noise), above 0.99 is
     * unreachable for any non-byte-identical image.
     */
    private fun parseMinSimilarity(raw: String?): Float {
        val parsed = raw?.trim()?.toFloatOrNull() ?: return 0.50f
        return parsed.coerceIn(0.30f, 0.99f)
    }
}

/**
 * Surface the ML Kit decomposition results (visible text + content labels)
 * for a user-attached image to the LLM. See [PhotoClues] for the data model
 * and [baby.bot.app.utils.ImageDecomposer] for how clues are generated.
 *
 * # When the model should call this
 *
 *  - User attaches a photo and asks "what is this?", "where is this?",
 *    "tell me about this place/building/dish/sign"
 *  - After get_photo_metadata returned "no useful metadata" (very common
 *    for screenshots, downloaded photos, social-media images)
 *  - Before falling back to find_image_match_online - visible text in
 *    the image often IS the answer (storefront name, landmark sign,
 *    product label, license plate, menu header) and converts directly
 *    into a precise search query
 *
 * # Why this exists
 *
 * Small local vision models (Gemma 4 9B, Qwen variants) miss obvious
 * text in images or hallucinate object identities. ML Kit gives them
 * deterministic, grounded clues to work with - including OCR even when
 * the LLM itself can't read text reliably.
 */
class GetImageCluesTool : Tool {
    override val name = "get_image_clues"
    override val description =
        "Get structured visual clues extracted from the user's most-recently attached image. " +
        "Returns visible text (signs, banners, storefronts, plaques, license plates, captions) " +
        "and image content labels (building, food, animal, vehicle, landmark, etc). " +
        "EXTREMELY USEFUL for identifying landmarks, businesses, places, and objects when EXIF metadata is missing. " +
        "When visible text like 'GRAND HOTEL ASTORIA' or 'STARBUCKS' or 'EIFFEL TOWER' is detected, " +
        "use that text DIRECTLY as a search query - it's much more reliable than guessing from visual features. " +
        "RECOMMENDED FLOW for 'what/where is this?' questions about an attached image: " +
        "call get_photo_metadata first, then THIS tool, then formulate find_image_match_online or search " +
        "using any visible text or labels as the query. " +
        "If clues are empty (no readable text, no recognized objects), fall back to find_image_match_online or search. " +
        "Use image_index for multi-image attachments (0 = first attached image)."

    override val parameters: JsonObject = schema {
        intParam(
            "image_index",
            "Which attached image to read clues from, 0-based. " +
            "Defaults to 0 (first image). Only useful when the user attached " +
            "multiple images in one message.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val pair = findLatestImagesAndClues()
            ?: return "No recent image attachment was found in the conversation. " +
                "Ask the user to attach the image first."

        val (images, cluesList) = pair
        val idx = args.intArg("image_index") ?: 0

        if (idx < 0 || idx >= images.size) {
            return "image_index $idx is out of range - " +
                "the user attached ${images.size} image(s). " +
                "Valid indices are 0..${images.size - 1}."
        }

        // cluesList is parallel to images by index, but its length may be 0
        // for messages attached via paths that skip decomposition (clipboard
        // paste, screenshot suggestion) or for older saved conversations.
        val clues: PhotoClues? = cluesList.getOrNull(idx)

        if (clues == null) {
            return "Image #$idx was attached without visual decomposition data. " +
                "This usually means it came from a source where decomposition was skipped " +
                "(clipboard paste, screenshot suggestion) or from an older saved conversation. " +
                "Fall back to find_image_match_online or search to identify the subject."
        }

        // Same vision-aware framing as MainScreen's auto-context path:
        // if the active backend can see images, the prompt prefix tells
        // the model to read the image visually FIRST and use OCR/labels
        // as supplementary signal. For text-only backends we skip the
        // prefix - they can't use vision so the framing would be
        // confusing rather than helpful.
        val backendHasVision = StateManager.activeBackend.value?.let {
            baby.bot.app.managers.ModelCapabilities.supportsVision(it)
        } ?: false
        val text = clues.toModelPromptText(backendHasVision)
        if (text == null) {
            return "Image #$idx has no detectable visual clues - " +
                "no readable text and no high-confidence content labels were found " +
                "(decomposition took ${clues.durationMs}ms). " +
                "This is normal for abstract images, close-up textures, very low-contrast " +
                "shots, or images without any signs or text. " +
                "Fall back to find_image_match_online or search to identify the subject."
        }

        return buildString {
            append("Visual clues for image #$idx (extracted in ${clues.durationMs}ms):\n")
            append(text)
            append("\n\nHOW TO USE: ")
            if (clues.visibleText.isNotEmpty()) {
                append("the visible text strings are your best identifier - ")
                append("treat them as the answer if they name a known place/business/landmark, ")
                append("or use them directly as a search query via find_image_match_online or search.")
            } else {
                append("only content labels are available - combine them with what you can see ")
                append("in the image to formulate a search query, then call find_image_match_online or search.")
            }
        }
    }
}
