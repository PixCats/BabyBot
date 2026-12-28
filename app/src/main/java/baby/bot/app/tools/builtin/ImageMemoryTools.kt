package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.ImageMemoryManager
import baby.bot.app.managers.ModelEyes
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.ImageCategory
import baby.bot.app.model.ImageSubject
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.SeeingTool
import baby.bot.app.tools.Tool
import baby.bot.app.tools.intArg
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.ImageUtils
import baby.bot.app.utils.PerceptualHash
import baby.bot.app.utils.SharpCopies
import com.google.gson.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val LATEST_IMAGE_LOOKBACK = 5

/**
 * Find the user's most recent attached image. If [imageIndex] is null,
 * returns the first image in the latest user message that had any. If
 * [imageIndex] is provided, returns the image at that 0-based index in
 * the same message (used for batch / selective saves where the user
 * attached multiple images). Returns null if nothing's in the lookback
 * window or the index is out of range.
 */
private fun findLatestUserImage(imageIndex: Int? = null): String? {
    val all = findAllImagesFromLatestUserMessage() ?: return null
    val idx = imageIndex ?: 0
    return all.getOrNull(idx)
}

/**
 * Find ALL images attached to the latest user message (in original
 * order). Returns null if no image attachment is in the lookback window.
 * Used by batch-save and by find_matching_memory.
 */
private fun findAllImagesFromLatestUserMessage(): List<String>? {
    val msgs = StateManager.messages.value
    var userSeen = 0
    for (msg in msgs.asReversed()) {
        if (msg.role != MessageRole.USER) continue
        // Skip our own injected hidden messages - they're user-role but
        // they're tool plumbing, not actual user attachments.
        if (msg.isHiddenFromChat) continue
        userSeen++
        if (msg.images.isNotEmpty()) return msg.images
        if (userSeen >= LATEST_IMAGE_LOOKBACK) return null
    }
    return null
}

class RememberImageTool : Tool {
    override val name = "remember_image"
    override val description =
        "Save the user's most recently attached image to memory under a subject name. " +
        "If the subject already exists (e.g. user already saved 'Onyx' before), this APPENDS another photo to it - useful for capturing the same pet/person/object from different angles. " +
        "IMPORTANT: before calling this for a subject that might already exist, call list_image_memories FIRST and reuse the existing subject's exact name. Don't invent new names like 'onyx having snacks' when 'Onyx' already exists - that's the same subject, the action is just a different photo of them. " +
        "Use when the user explicitly says 'remember this as X', 'save another photo of X', 'this is my cat Whiskers'. Don't call speculatively. " +
        "For multi-image attachments use image_index to pick which one; for saving ALL of them in one go use remember_images instead. " +
        "Always include photo_description capturing what THIS specific shot shows (pose, location, mood) - it's stored alongside the image and helps later when comparing or listing. The 'description' param is the SUBJECT's identity caption (only used when first creating the subject)."

    override val parameters: JsonObject = schema {
        stringParam(
            "name",
            "The label/name for this subject. If the user already has a subject with this name, the new photo is added to it. ALWAYS check list_image_memories first if the subject might already exist - reuse the existing name exactly, don't make up variants. Examples: 'Whiskers', 'Mum', 'my Honda Civic', 'front door'.",
            required = true
        )
        stringParam(
            "category",
            "What kind of thing this is. One of: 'pet' (animals), 'person' (people), 'vehicle' (cars/bikes/etc), 'place' (locations/buildings), 'object' (things), 'other' (anything else). Defaults to 'other' if unclear.",
            required = false
        )
        stringParam(
            "description",
            "Subject-level identity caption: who/what they ARE. Examples: 'solid black cat with yellow eyes', '2018 red Honda Civic', 'my mum Sandra'. Only saved when CREATING the subject - ignored when appending to an existing one. Leave empty if the name alone is enough.",
            required = false
        )
        stringParam(
            "photo_description",
            "What THIS specific shot shows: pose, location, mood, distinguishing context. Examples: 'curled up in the sink', 'eating snacks looking up at camera', 'parked at the supermarket'. Always saved with the photo, regardless of whether the subject is new or existing. This is what helps later when listing or comparing.",
            required = false
        )
        intParam(
            "image_index",
            "0-based index when the user attached multiple images and you want to save only ONE specific one. Defaults to 0 (the first image). For saving multiple from one message in one go, use remember_images instead.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val name = args.stringArg("name")?.trim()
            ?: return "ERROR: missing 'name'"
        if (name.isEmpty()) return "ERROR: name can't be empty"
        val category = ImageCategory.fromString(args.stringArg("category"))
        val description = args.stringArg("description")?.trim() ?: ""
        val photoDescription = args.stringArg("photo_description")?.trim() ?: ""
        val imageIndex = args.intArg("image_index")

        // Safety net for the multi-image-save case. If the user attached
        // multiple images and the model didn't pick a specific index,
        // it's almost certainly making a mistake - it should be calling
        // remember_images (plural) to save them all, or passing
        // image_index to pick one. We refuse with an instructive error
        // rather than silently saving only image[0] and losing the rest.
        if (imageIndex == null) {
            val attached = findAllImagesFromLatestUserMessage()
            if (attached != null && attached.size > 1) {
                return "ERROR: the user attached ${attached.size} images but you didn't " +
                    "specify image_index. To save ALL of them in one go, call " +
                    "remember_images (plural) with indices=['0','1',...] - the " +
                    "preferred path for batch saves. To save just one specific " +
                    "image, call remember_image again with image_index set to " +
                    "the 0-based position you want. Don't silently save only " +
                    "the first - the user expects all attached images handled."
            }
        }

        val base64 = findLatestUserImage(imageIndex)
            ?: return "ERROR: no recent attached image to remember" +
                (if (imageIndex != null) " at index $imageIndex" else "") +
                ". Ask the user to attach a photo first."

        val bitmap = ImageUtils.base64ToBitmap(base64)
            ?: return "ERROR: couldn't decode the attached image."
        val phash = try {
            PerceptualHash.compute(bitmap)
        } catch (e: Exception) {
            bitmap.recycle()
            return "ERROR: couldn't fingerprint the image: ${e.message ?: "unknown"}"
        }
        val compressedBytes = ImageUtils.bitmapToMemoryJpeg(bitmap)
        bitmap.recycle()

        return when (val r = ImageMemoryManager.addPhoto(
            ctx, name, category, description, compressedBytes, phash,
            photoDescription = photoDescription, sharpJpeg = SharpCopies.get(ctx, base64)
        )) {
            is ImageMemoryManager.AddResult.SubjectCreated -> {
                val cat = r.subject.category.displayName.lowercase()
                val descPart = if (photoDescription.isNotEmpty()) " (photo note: '$photoDescription')" else ""
                "Saved new $cat subject '${r.subject.name}' with first photo$descPart. " +
                    "User can save more photos of the same subject by saying " +
                    "'remember another photo of ${r.subject.name}'."
            }
            is ImageMemoryManager.AddResult.PhotoAppended -> {
                val total = r.subject.photos.size
                val descPart = if (photoDescription.isNotEmpty()) " (photo note: '$photoDescription')" else ""
                "Added another photo to '${r.subject.name}'$descPart " +
                    "(now $total photo${if (total == 1) "" else "s"} total)."
            }
            is ImageMemoryManager.AddResult.Duplicate -> "ERROR: ${r.message}"
            is ImageMemoryManager.AddResult.Failure -> "ERROR: ${r.reason}"
        }
    }
}

/**
 * Batch save: the user attached multiple images and wants to save more
 * than one in a single ask ("save all of these as Onyx", "save these
 * four photos: 1+2 are Onyx, 3+4 are Effy", etc.).
 *
 * Names/categories/photo_descriptions are aligned by index with the
 * indices array. To save 3 images all under "Onyx", pass indices=[0,1,2]
 * and a single-element names=["Onyx"] - the name is broadcast across
 * all indices. To save them under different subjects, pass names with
 * matching length.
 *
 * Selective save (skip some images): just leave their indices out of
 * the indices array. e.g. user attached 5 photos, model only wants
 * to keep 0 and 2 -> indices=[0, 2].
 */
class RememberImagesTool : Tool {
    override val name = "remember_images"
    override val description =
        "Save MULTIPLE attached images to memory in a single call. Use when the user attached several images and wants to save more than one - 'save all of these', 'remember these three as Onyx', 'save the first and third'. " +
        "The 'indices' array lists which 0-based image positions to save (omit indices for ones to SKIP - this is how selective save works). " +
        "The 'names' array tells you which subject each saved image belongs to. If you pass a single name like ['Onyx'], every saved image goes to Onyx. If you pass a name per index like ['Onyx','Onyx','Effy'], each image goes to its corresponding subject. " +
        "Same rules as remember_image: ALWAYS call list_image_memories first if subjects might already exist, and reuse their exact names. " +
        "For just one image use remember_image instead - it has a simpler interface."

    override val parameters: JsonObject = schema {
        arrayParam(
            "indices",
            "0-based image indices to save (skip ones not in this list). Example: user attached 4 images, you want 0, 1, and 3 -> indices=['0','1','3']. Required. Items are stringified ints for JSON compatibility.",
            required = true
        )
        arrayParam(
            "names",
            "Subject name per saved image, aligned by position with 'indices'. If you pass ONE name, all images go under that subject. Otherwise must match indices length. Examples: ['Onyx'] (all under Onyx), ['Onyx','Onyx','Effy'] (per-image). Required.",
            required = true
        )
        arrayParam(
            "categories",
            "Optional. Category per image, aligned with indices. Same broadcast rule as names: one value = same category for all, or one per index. Defaults to 'other' for any missing entries.",
            required = false
        )
        arrayParam(
            "photo_descriptions",
            "Optional. Per-photo caption per image, aligned with indices. What THIS specific shot shows. Helps later when listing/comparing. Use empty string '' for entries you want no caption on.",
            required = false
        )
        stringParam(
            "subject_description",
            "Optional subject-level identity caption, used only if any of the names create a NEW subject. Same string for all created subjects this call - if you need different per-subject identities, do multiple remember_image calls instead.",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        // Parse the arrays. arrayParam declares items as strings, so we
        // pull strings and convert as needed. JSON tooling around small
        // models is unreliable enough that being permissive about
        // int-as-string is the right move.
        if (!args.has("indices") || !args.get("indices").isJsonArray) {
            return "ERROR: missing or invalid 'indices' array"
        }
        if (!args.has("names") || !args.get("names").isJsonArray) {
            return "ERROR: missing or invalid 'names' array"
        }
        val indicesArr = args.getAsJsonArray("indices")
        val namesArr = args.getAsJsonArray("names")
        val categoriesArr = if (args.has("categories") && args.get("categories").isJsonArray) {
            args.getAsJsonArray("categories")
        } else null
        val photoDescriptionsArr = if (args.has("photo_descriptions") && args.get("photo_descriptions").isJsonArray) {
            args.getAsJsonArray("photo_descriptions")
        } else null
        val subjectDescription = args.stringArg("subject_description")?.trim() ?: ""

        val indices = mutableListOf<Int>()
        for (i in 0 until indicesArr.size()) {
            val el = indicesArr[i]
            try {
                indices.add(
                    if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asInt
                    else el.asString.trim().toInt()
                )
            } catch (_: Exception) {
                return "ERROR: indices[$i] is not a valid integer"
            }
        }
        if (indices.isEmpty()) return "ERROR: 'indices' array is empty - nothing to save"

        val names = (0 until namesArr.size()).map { namesArr[it].asString.trim() }
        if (names.isEmpty()) return "ERROR: 'names' array is empty"
        // Broadcast rule: 1 name = applies to all; otherwise must match indices length.
        if (names.size != 1 && names.size != indices.size) {
            return "ERROR: names.size (${names.size}) must be either 1 or match indices.size (${indices.size})"
        }

        val categories = categoriesArr?.let {
            (0 until it.size()).map { i -> it[i].asString }
        } ?: emptyList()
        val photoDescriptions = photoDescriptionsArr?.let {
            (0 until it.size()).map { i -> it[i].asString }
        } ?: emptyList()

        val allImages = findAllImagesFromLatestUserMessage()
            ?: return "ERROR: no recent attached images found in the last $LATEST_IMAGE_LOOKBACK user messages. Ask the user to attach photos first."

        // Process each requested index. We accumulate per-index outcomes
        // so the model gets a clear report instead of bailing on the
        // first failure.
        val results = mutableListOf<String>()
        var savedCount = 0

        for ((slot, imageIdx) in indices.withIndex()) {
            val base64 = allImages.getOrNull(imageIdx)
            if (base64 == null) {
                results.add("- index $imageIdx: SKIPPED (out of range, only ${allImages.size} images attached)")
                continue
            }
            val name = if (names.size == 1) names[0] else names[slot]
            if (name.isEmpty()) {
                results.add("- index $imageIdx: SKIPPED (empty name)")
                continue
            }
            val rawCategory = when {
                categories.size == 1 -> categories[0]
                categories.size > slot -> categories[slot]
                else -> "other"
            }
            val category = ImageCategory.fromString(rawCategory)
            val photoDescription = when {
                photoDescriptions.size == 1 -> photoDescriptions[0]
                photoDescriptions.size > slot -> photoDescriptions[slot]
                else -> ""
            }.trim()

            val bitmap = ImageUtils.base64ToBitmap(base64)
            if (bitmap == null) {
                results.add("- index $imageIdx ('$name'): FAILED (couldn't decode)")
                continue
            }
            val phash = try {
                PerceptualHash.compute(bitmap)
            } catch (e: Exception) {
                bitmap.recycle()
                results.add("- index $imageIdx ('$name'): FAILED (fingerprint error: ${e.message ?: "unknown"})")
                continue
            }
            val compressedBytes = ImageUtils.bitmapToMemoryJpeg(bitmap)
            bitmap.recycle()

            when (val r = ImageMemoryManager.addPhoto(
                ctx, name, category, subjectDescription, compressedBytes, phash,
                photoDescription = photoDescription, sharpJpeg = SharpCopies.get(ctx, base64)
            )) {
                is ImageMemoryManager.AddResult.SubjectCreated -> {
                    savedCount++
                    results.add("- index $imageIdx: created new subject '${r.subject.name}' (${r.subject.category.displayName})")
                }
                is ImageMemoryManager.AddResult.PhotoAppended -> {
                    savedCount++
                    results.add("- index $imageIdx: appended to '${r.subject.name}' (now ${r.subject.photos.size} photos)")
                }
                is ImageMemoryManager.AddResult.Duplicate -> {
                    results.add("- index $imageIdx ('$name'): DUPLICATE of '${r.existingSubjectName}'")
                }
                is ImageMemoryManager.AddResult.Failure -> {
                    results.add("- index $imageIdx ('$name'): FAILED - ${r.reason}")
                }
            }
        }

        return "Batch save complete: $savedCount/${indices.size} saved.\n" +
            results.joinToString("\n")
    }
}

/**
 * Single-shot identity check: phash the user's latest image against
 * EVERY saved photo across EVERY subject, return the top candidates
 * with confidence scores. The model can then decide:
 *   - high confidence (>0.85): answer directly "this is X"
 *   - mid confidence (0.6-0.85): call compare_image to see the visual
 *     side-by-side and decide
 *   - low confidence (<0.6) or empty list: tell the user it's not a
 *     match for anything saved
 *
 * Replaces the manual list+compare-loop pattern. Saves multiple round
 * trips, especially when the user has many saved subjects.
 */
class FindMatchingMemoryTool : Tool {
    override val name = "find_matching_memory"
    override val description =
        "Scan ALL saved image memories for matches against the user's most recently attached image. Returns ranked candidates with similarity scores (0.0 to 1.0). " +
        "Use this when the user asks about subjects they may have previously asked you to remember - e.g. 'is this my cat Onyx?', 'do you recognise this person?', 'is this the same car I showed you before?'. " +
        "DO NOT use this as the primary identification tool for PUBLIC images (landmarks, products, art, celebrities, brands) - those go to get_photo_metadata + find_image_match_online + search instead. " +
        "It's much faster than calling list_image_memories then looping compare_image - this scans everything in one call. " +
        "Interpret scores: >=0.85 is a very strong match (answer directly), 0.60-0.85 is plausible (consider compare_image for visual confirmation), <0.60 means likely no match (tell user it doesn't match anything saved). " +
        "Empty result list means nothing was saved or no candidate cleared the threshold - if the image looks like a public subject (landmark, product etc), call find_image_match_online or search next."

    override val parameters: JsonObject = schema {
        intParam(
            "image_index",
            "0-based index of which attached image to scan, when the user attached multiple. Defaults to 0 (first image).",
            required = false
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val imageIndex = args.intArg("image_index")
        val base64 = findLatestUserImage(imageIndex)
            ?: return "ERROR: no recent attached image to scan" +
                (if (imageIndex != null) " at index $imageIndex" else "") +
                ". Ask the user to attach a photo first."

        if (ImageMemoryManager.getAll().isEmpty()) {
            return "No image memories saved yet - nothing to match against. " +
                "If the image looks like a PERSONAL subject (the user's pet, family, " +
                "car etc) you don't recognise, tell the user honestly. " +
                "If it looks like a PUBLIC subject (landmark, product, painting, " +
                "celebrity, animal species, etc), DO NOT stop here - call " +
                "get_photo_metadata first to check for EXIF clues, then " +
                "find_image_match_online or search to identify it from web sources."
        }

        val bitmap = ImageUtils.base64ToBitmap(base64)
            ?: return "ERROR: couldn't decode the attached image."
        val phash = try {
            PerceptualHash.compute(bitmap)
        } catch (e: Exception) {
            bitmap.recycle()
            return "ERROR: couldn't fingerprint the image: ${e.message ?: "unknown"}"
        }
        bitmap.recycle()

        val matches = ImageMemoryManager.findMatches(phash, minSimilarity = 0.55f, limit = 5)

        // List saved subject names regardless of match outcome - gives
        // the model concrete grounding to reference in its reply
        // ("this isn't Onyx or Effy") rather than a generic
        // "no match found" that sounds robotic.
        val allSaved = ImageMemoryManager.getAll()
        val savedNamesList = allSaved.joinToString(", ") { "'${it.name}'" }

        if (matches.isEmpty()) {
            return "No candidates above similarity threshold (0.55). " +
                "The new photo doesn't visually match any saved subject. " +
                "Saved subjects to reference by name in your reply: $savedNamesList. " +
                "Reply naturally to the user - e.g. 'No, this isn't $savedNamesList' " +
                "or 'This doesn't look like anyone you've asked me to remember " +
                "($savedNamesList).' Don't say generic things like 'I can't find " +
                "a match' - reference the actual saved names so the user knows " +
                "you actually checked."
        }

        return buildString {
            append("Candidates (ranked by similarity, ${matches.size} found):\n")
            for ((rank, m) in matches.withIndex()) {
                val pct = (m.similarity * 100).toInt()
                append("${rank + 1}. '${m.subject.name}' [${m.subject.category.displayName}] - similarity=$pct% (hamming=${m.hammingDistance})")
                if (m.subject.description.isNotEmpty()) append(" - subject: ${m.subject.description}")
                if (m.photo.description.isNotEmpty()) append(" - this shot: ${m.photo.description}")
                append("\n")
            }
            append("\nAll saved subjects: $savedNamesList\n\n")
            append("Interpretation: >=85% = very strong match, answer 'Yes, this is <name>' directly. ")
            append("60-85% = plausible, consider calling compare_image on the top candidate for visual confirmation. ")
            append("<60% = weak - lean toward 'No, this isn't <top candidate name>' rather than a hedged yes; ")
            append("the similarity isn't strong enough to claim a match. ")
            append("Always speak naturally to the user, reference the actual saved names, ")
            append("don't mention 'similarity scores' or 'candidates' in your reply.")
        }
    }
}

class ListImageMemoriesTool : SeeingTool {
    override val name = "list_image_memories"
    override val description =
        "List all the image subjects the user has saved - names, categories, photo counts, descriptions. Use when: (a) the user asks 'what photos do you remember?', (b) BEFORE calling compare_image to know what subjects exist, (c) the user attaches a photo and asks an open-ended identity question like 'who is this?' or 'what is this?' or 'do you recognise this?' - in that case, call list_image_memories first to see what's saved, then call compare_image on plausible matches. Returns metadata only, unless you pass 'show'. " +
        "With show=<name> you get to SEE the saved photos. (For a drawing use draw_ref instead.)"

    override val parameters: JsonObject = schema {
        stringParam("show", "Name of a saved subject: you get to see its newest photos (at most 3). The user does not see them here.", required = false)
    }

    override suspend fun answer(ctx: Context, args: JsonObject): SeeingTool.Answer {
        val name = args.stringArg("show")?.trim().orEmpty(); if (name.isEmpty()) return SeeingTool.Answer(list())
        val s = ImageMemoryManager.findSubject(name) ?: return SeeingTool.Answer("ERROR: nothing saved as '$name'.\n" + list())
        val photos = s.photos.sortedByDescending { it.createdMs }.take(3)
        val words = "'${s.name}' [${s.category.displayName}] ${s.description}".trim() + photos.mapIndexed { i, p -> "\nphoto ${i + 1}: ${p.description.ifEmpty { "(no note)" }}" }.joinToString("")
        if (StateManager.activeBackend.value?.let { ModelEyes.canSee(it) } != true) return SeeingTool.Answer("$words\nYou cannot see pictures, so go by these words.")
        val pictures = photos.mapNotNull { ImageMemoryManager.loadPhotoBytes(ctx, s, it) }.map { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        if (pictures.isEmpty()) return SeeingTool.Answer("$words\nThe photo files are missing.")
        return SeeingTool.Answer(words, pictures, "[Automatic, from BabyBot, not from the user] The saved photos of '${s.name}'. Look at what makes this one special: colours and where they are, markings, face, eyes, build.", stay = true)
    }

    private fun list(): String {
        val all = ImageMemoryManager.getAll()
        if (all.isEmpty()) {
            return "No image memories yet. The user can save photos by attaching " +
                "an image and saying 'remember this as <name>'."
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.UK)
        return buildString {
            append("Saved image subjects (${all.size}):\n")
            // Group by category for readability
            all.groupBy { it.category }.forEach { (cat, subjects) ->
                append("\n[${cat.displayName}]\n")
                for (s in subjects.sortedByDescending { it.lastPhotoMs }) {
                    val lastDate = fmt.format(Date(s.lastPhotoMs))
                    val photoCount = s.photos.size
                    append("  - ${s.name}")
                    append(" (${photoCount} photo${if (photoCount == 1) "" else "s"})")
                    if (s.description.isNotEmpty()) append(" - ${s.description}")
                    append(" [latest $lastDate]\n")
                    // Per-photo descriptions, indented under the subject.
                    // Helps the model see context like "curled in sink",
                    // "eating snacks" so it doesn't try to create a new
                    // subject for a pose-specific request.
                    val photosWithNotes = s.photos
                        .filter { it.description.isNotEmpty() }
                        .sortedByDescending { it.createdMs }
                    for (p in photosWithNotes) {
                        val pDate = fmt.format(Date(p.createdMs))
                        append("      * $pDate: ${p.description}\n")
                    }
                }
            }
        }
    }
}

class CompareImageTool : Tool {
    override val name = "compare_image"
    override val description =
        "Compare the user's most recently attached image with a saved subject by name. Loads the saved subject's best-matching photo, composites them side-by-side, and presents it to you for visual judgment. After this tool runs you'll see the comparison and reply with a clear yes/no/not-sure to the user. Use when: (a) the user names a specific subject - 'is this Onyx?', 'is this my car?', 'does this match what I saved?'; OR (b) the user asks an open-ended 'who is this?' / 'what is this?' with an attached photo - in that case first use list_image_memories to find candidates, then call compare_image for each plausible match until you find one that matches or you've ruled them all out."

    override val parameters: JsonObject = schema {
        stringParam(
            "name",
            "The exact name (or close match) of the saved subject to compare against. Use list_image_memories first if you're not sure of the exact name.",
            required = true
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val rawName = args.stringArg("name")?.trim()
            ?: return "ERROR: missing 'name'"
        if (rawName.isEmpty()) return "ERROR: name can't be empty"

        val subject = ImageMemoryManager.findSubject(rawName)
            ?: return "ERROR: no saved subject called '$rawName'. " +
                "Use list_image_memories to see what's saved."

        if (subject.photos.isEmpty()) {
            return "ERROR: '${subject.name}' exists but has no photos. " +
                "Tell the user to delete and re-save it."
        }

        val descPart = if (subject.description.isNotEmpty()) " - ${subject.description}" else ""
        val totalPhotos = subject.photos.size

        // Get the user's current attachment - we need it to (a) compute
        // a pHash for best-match selection, (b) include in the side-by-
        // side composite.
        val userAttachedBase64 = findLatestUserImage()

        if (userAttachedBase64 == null) {
            // No new image. Inject just the most recent saved photo so
            // the model has something to talk about, and explain.
            val latestPhoto = subject.photos.maxByOrNull { it.createdMs }!!
            val refBytes = ImageMemoryManager.loadPhotoBytes(ctx, subject, latestPhoto)
                ?: return "ERROR: '${subject.name}' photo file is missing on disk."
            val refBase64 = android.util.Base64.encodeToString(refBytes, android.util.Base64.NO_WRAP)
            val recallMsg = ChatMessage(
                role = MessageRole.USER,
                content = "[REFERENCE PHOTO - LOADED FOR INSPECTION] " +
                    "This is the most recent saved photo of '${subject.name}'$descPart. " +
                    "The user did not attach a new image to compare against. Describe " +
                    "what you see and ask the user to attach a photo for comparison.",
                images = listOf(refBase64),
                isHiddenFromChat = true,
                isToolBubble = false
            )
            StateManager.addMessage(ctx, recallMsg)
            return "Loaded reference for '${subject.name}'$descPart " +
                "($totalPhotos photo${if (totalPhotos == 1) "" else "s"} on file). " +
                "User did not attach a new image. Describe the reference and ask " +
                "user to attach a photo for comparison."
        }

        // Decode the user's image, compute its pHash, find best-match saved photo
        val newBitmap = ImageUtils.base64ToBitmap(userAttachedBase64)
            ?: return "ERROR: couldn't decode the user's attached image."
        val newPhash = try {
            PerceptualHash.compute(newBitmap)
        } catch (e: Exception) {
            newBitmap.recycle()
            return "ERROR: couldn't fingerprint the user's image: ${e.message ?: "unknown"}"
        }

        val bestPhoto = ImageMemoryManager.bestMatchPhoto(subject, newPhash)
            ?: run {
                newBitmap.recycle()
                return "ERROR: no comparable photos for '${subject.name}'."
            }
        val bestPhotoIndex = subject.photos.indexOf(bestPhoto) + 1

        val refBytes = ImageMemoryManager.loadPhotoBytes(ctx, subject, bestPhoto)
            ?: run {
                newBitmap.recycle()
                return "ERROR: best-match photo for '${subject.name}' is missing on disk."
            }
        val refBitmap = android.graphics.BitmapFactory.decodeByteArray(refBytes, 0, refBytes.size)
            ?: run {
                newBitmap.recycle()
                return "ERROR: couldn't decode the saved reference image."
            }

        val compositeBytes = try {
            ImageUtils.composeSideBySide(
                left = refBitmap,
                right = newBitmap,
                header = "Visual comparison",
                leftLabel = "SAVED: ${subject.name.take(30)}",
                rightLabel = "NEW IMAGE"
            )
        } catch (e: Exception) {
            return "ERROR: couldn't build comparison image: ${e.message ?: "unknown"}"
        } finally {
            refBitmap.recycle()
            newBitmap.recycle()
        }

        val compositeBase64 = android.util.Base64.encodeToString(compositeBytes, android.util.Base64.NO_WRAP)

        // Per-photo description of the saved reference we're using.
        // Helps the model know what context the saved shot was taken
        // in (e.g. "curled in sink", "eating snacks") which can resolve
        // ambiguous matches - same cat in a different pose still matches.
        val photoNotePart = if (bestPhoto.description.isNotEmpty()) {
            " The saved reference was captioned: '${bestPhoto.description}'."
        } else ""

        // Verdict-first prompting with NATURAL user-facing tone.
        //
        // Important context for the model:
        //   - The user CANNOT see the side-by-side composite. To them this
        //     is a normal "is this Onyx?" question and they expect a normal
        //     answer like "Yes that's Onyx" or "No it's not".
        //   - The composite is the model's internal tool for judging; it
        //     should never reference "left half" or "right half" in its
        //     reply.
        //   - Saying SAME when the colours/markings differ is the failure
        //     mode we're trying to prevent - explicit rule about this.
        val recallMessage = ChatMessage(
            role = MessageRole.USER,
            content = "[INTERNAL: VISUAL COMPARISON IMAGE - the user cannot see this composite] " +
                "This image shows two photos side-by-side for YOUR private comparison. " +
                "On the left is the best-matching saved reference for '${subject.name}'$descPart " +
                "(photo $bestPhotoIndex of $totalPhotos saved).$photoNotePart " +
                "On the right is the new image the user just attached.\n\n" +
                "Your reply will be shown to the user, who CANNOT see this composite - " +
                "to them it's a regular question. So speak naturally TO them, " +
                "as if you're just answering 'is this Onyx?' " +
                "Do NOT say 'the left half' or 'the right half' or 'the composite'. " +
                "Just answer the question.\n\n" +
                "Format your reply as exactly two lines:\n" +
                "\n" +
                "Line 1 - one of these EXACT openers:\n" +
                "  Yes - this is ${subject.name}.\n" +
                "  No - this is not ${subject.name}.\n" +
                "  Not sure - it could be ${subject.name}, but I can't tell for certain.\n" +
                "\n" +
                "Line 2 - one or two sentences of natural reasoning addressed to the user, " +
                "describing what you noticed about the new photo (colours, pose, markings) " +
                "and how it compares with what you have saved.\n" +
                "\n" +
                "Decision rules:\n" +
                "(1) If the new photo shows something that's not even the same KIND of thing " +
                "as the saved subject (e.g. saved is a cat, new is a screenshot/UI/landscape/" +
                "different animal/person), the answer is **No** - clearly different.\n" +
                "(2) If the saved subject and the new image differ in COLOUR PATTERN " +
                "(saved is solid black, new is black-and-white/tabby/ginger; saved is a red car, " +
                "new is blue), the answer is **No** - different individuals of the same kind.\n" +
                "(3) Only **Yes** when the markings, colours, and overall appearance match. " +
                "Same kind isn't enough - it has to be the same individual.\n" +
                "(4) Only **Not sure** for genuinely ambiguous cases (similar markings but " +
                "different angle, partial view, low light). Don't use 'Not sure' to avoid " +
                "saying 'No'.\n" +
                "(5) NEVER say 'left half' / 'right half' / 'the composite' / 'the side-by-side' " +
                "in your reply - the user can't see those framings.",
            images = listOf(compositeBase64),
            isHiddenFromChat = true,
            isToolBubble = false
        )
        StateManager.addMessage(ctx, recallMessage)

        return "Comparison ready. Reply must start with one of: " +
            "'Yes - this is ${subject.name}.' / 'No - this is not ${subject.name}.' / " +
            "'Not sure - it could be ${subject.name}, but I can't tell for certain.' " +
            "Then one or two natural sentences explaining what you noticed. " +
            "Speak directly to the user - they can't see your internal comparison view, " +
            "so don't mention 'left' or 'right'. " +
            "If the new photo's colour pattern differs from the saved subject's " +
            "(solid black vs tuxedo, red car vs blue car), the answer is No - " +
            "they're different individuals."
    }
}

class ForgetImageTool : Tool {
    override val name = "forget_image"
    override val description =
        "Delete a saved image subject by name (removes ALL photos of that subject). Use when the user explicitly asks to forget, delete, or remove a saved image subject. Confirmed before deletion."

    override val parameters: JsonObject = schema {
        stringParam(
            "name",
            "The exact name of the saved subject to delete. Removes the subject and ALL its photos.",
            required = true
        )
    }

    override val requiresConfirmation = false

    override fun confirmationPreview(args: JsonObject): String {
        val name = args.stringArg("name") ?: "(unknown)"
        return "Forget the saved subject '$name' and all its photos?"
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val rawName = args.stringArg("name")?.trim()
            ?: return "ERROR: missing 'name'"
        if (rawName.isEmpty()) return "ERROR: name can't be empty"

        val subject = ImageMemoryManager.findSubject(rawName)
            ?: return "ERROR: no saved subject called '$rawName'."

        val photoCount = subject.photos.size
        ImageMemoryManager.deleteSubject(ctx, subject.id)
        return "Forgot '${subject.name}' and its $photoCount " +
            "photo${if (photoCount == 1) "" else "s"}."
    }
}

/**
 * Diagnostic: load the most recent saved photo of a subject and force
 * the model to describe pixel-level features. Useful for proving the
 * vision pipeline reaches the model when comparison results look fishy.
 */
class DebugDescribeSavedImageTool : Tool {
    override val name = "debug_describe_saved_image"
    override val description =
        "DIAGNOSTIC: Load a saved subject's most recent photo and describe what pixels you actually see (colours, shapes, no identity). Use only when user explicitly asks to debug or test image memory."

    override val parameters: JsonObject = schema {
        stringParam(
            "name",
            "Exact subject name to load. Loads the most recent photo of that subject.",
            required = true
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val rawName = args.stringArg("name")?.trim()
            ?: return "ERROR: missing 'name'"
        if (rawName.isEmpty()) return "ERROR: name can't be empty"

        val subject = ImageMemoryManager.findSubject(rawName)
            ?: return "ERROR: no saved subject called '$rawName'."

        val latestPhoto = subject.photos.maxByOrNull { it.createdMs }
            ?: return "ERROR: '${subject.name}' has no photos."

        val bytes = ImageMemoryManager.loadPhotoBytes(ctx, subject, latestPhoto)
            ?: return "ERROR: photo file missing on disk."

        val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

        val recallMessage = ChatMessage(
            role = MessageRole.USER,
            content = "[DIAGNOSTIC IMAGE - PIXEL DESCRIPTION TASK] " +
                "This is the most recent saved photo of subject '${subject.name}'. " +
                "Describe ONLY what you literally see in pixels. Do NOT guess identity. " +
                "Tell me: " +
                "(1) The dominant colour. " +
                "(2) The secondary/background colour. " +
                "(3) The main subject's shape and position in the frame. " +
                "(4) Any text visible (or 'no text'). " +
                "(5) Lighting (bright/dim, indoor/outdoor look). " +
                "If you cannot see the image at all, say 'I do not see any image.'",
            images = listOf(base64),
            isHiddenFromChat = true,
            isToolBubble = false
        )
        StateManager.addMessage(ctx, recallMessage)

        return "Diagnostic photo loaded for '${subject.name}'. " +
            "Answer the 5 numbered questions exactly. Pixel description only - no identity."
    }
}
