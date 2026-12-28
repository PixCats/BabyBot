package baby.bot.app.model

/**
 * A SUBJECT is the user-facing thing being remembered: a particular cat,
 * a person, a car, a place, etc. Each subject groups one or more
 * [SavedPhoto]s that the user has attached over time.
 *
 * # Why subjects (not flat photos)
 *
 * V1 of image memory had one entry = one photo with a unique name.
 * "Onyx" was a single photo. Trying to remember a SECOND photo of Onyx
 * (different angle, different lighting) hit the duplicate-name guard
 * and was rejected. That's wrong: real-world identity needs multiple
 * reference photos to be reliable.
 *
 * V2 (this model): "Onyx" is a Subject. The first attempt creates the
 * subject and adds one photo. Subsequent "remember as Onyx" calls add
 * more photos to the same subject. The compare_image tool picks the
 * best-matching saved photo to compare against the user's new one.
 *
 * # Why categories
 *
 * Subjects of the same kind get grouped on disk and (eventually) in the
 * UI. Pets together, people together, etc. Right now this just changes
 * the disk layout (image_memories/<category>/<subject_id>/<photo_id>.jpg)
 * which makes manual inspection saner if a user ever pokes around their
 * app data.
 *
 * # Identity rules
 *
 * - Subject names are unique CASE-INSENSITIVELY across the whole library.
 *   "Onyx" and "onyx" are the same subject. The first capitalisation
 *   wins. Avoids the awkward "is this onyx or Onyx" model question.
 *
 * - Subject ids are stable opaque strings (timestamp + random suffix)
 *   used in disk paths. Renaming a subject doesn't change its id.
 *
 * - Photo ids are likewise stable and used in disk filenames within the
 *   subject's directory.
 */
data class ImageSubject(
    val id: String,
    val name: String,
    val category: ImageCategory,
    val description: String,
    val photos: List<SavedPhoto>,
    val createdMs: Long
) {
    /** Most recent photo date, used for sort-by-recency in the UI. */
    val lastPhotoMs: Long get() = photos.maxOfOrNull { it.createdMs } ?: createdMs
}

/**
 * A single saved photo within a Subject. The bytes live on disk; this
 * is the metadata pointer.
 *
 *  - [filename]: bare filename within the subject's directory, e.g.
 *    "img_1715174000.jpg". Full path is built by ImageMemoryManager.
 *  - [phash]: 64-bit dHash of the photo at save time. Used both for
 *    duplicate detection AND for picking the best-matching reference
 *    when comparing.
 *  - [description]: per-photo caption written at save time, capturing
 *    what's distinctive about THIS shot (pose, location, mood). Distinct
 *    from the subject-level description, which captures the subject's
 *    identity (breed, distinguishing features). Empty for legacy photos
 *    saved before this field existed.
 */
data class SavedPhoto(
    val id: String,
    val phash: Long,
    val filename: String,
    val createdMs: Long,
    val description: String = ""
) {
    companion object {
        /** Hamming distance threshold for treating two photos as the
         *  same image (e.g. user re-attaching exactly what they already
         *  saved). Strict; 5 bits ~= 92% agreement. */
        const val PHASH_DUP_THRESHOLD = 5
    }
}

/**
 * Category for a Subject. Used for disk-layout grouping and (when the
 * UI catches up) for filtering. The model picks one when calling
 * remember_image; OTHER is the catch-all when nothing else fits.
 *
 * The string [folderName] is what we use as a directory name on disk;
 * lowercase ASCII so it works on every filesystem.
 */
enum class ImageCategory(val folderName: String, val displayName: String) {
    PET("pet", "Pet"),
    PERSON("person", "Person"),
    VEHICLE("vehicle", "Vehicle"),
    PLACE("place", "Place"),
    OBJECT("object", "Object"),
    OTHER("other", "Other");

    companion object {
        /** Look up by either folderName or displayName, case-insensitive.
         *  Falls back to OTHER if no match - so the model passing a
         *  garbage string doesn't crash. */
        fun fromString(s: String?): ImageCategory {
            if (s.isNullOrBlank()) return OTHER
            val lower = s.trim().lowercase()
            return entries.firstOrNull {
                it.folderName == lower || it.displayName.lowercase() == lower
            } ?: OTHER
        }
    }
}
