package baby.bot.app.managers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import baby.bot.app.model.ImageCategory
import baby.bot.app.model.ImageSubject
import baby.bot.app.model.SavedPhoto
import baby.bot.app.utils.PerceptualHash
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Manages the user's image memory bank, organised as Subjects (people,
 * pets, things) each containing one or more SavedPhotos.
 *
 * # Storage layout
 *
 *   Metadata (subjects + photo pointers): DataStore JSON, loaded on init.
 *   Image bytes:
 *     {filesDir}/image_memories/<category>/<subject_id>/<photo_id>.jpg
 *
 * Why subdirs by category: makes manual inspection saner (a user poking
 * around app data sees pet/, person/, etc. instead of one mega-folder),
 * and gives us a clean place to put per-category metadata or thumbnails
 * later if we want.
 *
 * # Concurrency
 *
 * All mutations go through [mutex] so concurrent saves can't clobber
 * each other. Disk writes happen on Dispatchers.IO. The StateFlow is
 * the single source of truth for UI; persistence is write-through after
 * each mutation.
 *
 * # API verbs
 *
 *  - addPhoto(...)       create-or-append: subject exists -> add photo;
 *                        new -> create subject + add first photo
 *  - updateSubject(...)  rename/recategorize/redescribe (no photo change)
 *  - deletePhoto(...)    remove one photo from a subject
 *  - deleteSubject(...)  remove whole subject + all its photos
 *  - findSubject(...)    case-insensitive name lookup
 *  - bestMatchPhoto(...) given a target pHash, find the closest saved
 *                        photo of a subject (for compare_image)
 */
object ImageMemoryManager {

    private const val ROOT_DIR = "image_memories"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _subjects = MutableStateFlow<List<ImageSubject>>(emptyList())
    val subjects: StateFlow<List<ImageSubject>> = _subjects.asStateFlow()

    private var initialised = false

    fun init(ctx: Context) {
        if (initialised) return
        initialised = true
        val appCtx = ctx.applicationContext
        scope.launch {
            _subjects.value = PersistenceManager.loadImageSubjects(appCtx)
        }
    }

    fun getAll(): List<ImageSubject> = _subjects.value

    /**
     * Case-insensitive subject lookup by name. Returns null if no
     * subject has that name.
     */
    fun findSubject(name: String): ImageSubject? {
        val target = name.trim().lowercase()
        return _subjects.value.firstOrNull { it.name.lowercase() == target }
    }

    /**
     * Add a photo. Creates the subject if it doesn't exist; appends
     * the photo to it if it does. The category and description are
     * applied only on subject creation - a "remember another photo
     * of Onyx" call won't change the existing description, even if a
     * new one is passed.
     *
     * Returns one of:
     *   AddResult.SubjectCreated - new subject made, photo added
     *   AddResult.PhotoAppended - existing subject got a new photo
     *   AddResult.Duplicate - this photo's pHash matches an existing one
     *   AddResult.Failure - couldn't write to disk or invalid input
     */
    suspend fun addPhoto(
        ctx: Context,
        name: String,
        category: ImageCategory,
        description: String,
        compressedJpeg: ByteArray,
        phash: Long,
        photoDescription: String = "",
        /** The same photo at up to 2560 px, if there is one: only for drawing references. */
        sharpJpeg: ByteArray? = null
    ): AddResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cleanName = name.trim()
            if (cleanName.isEmpty()) {
                return@withLock AddResult.Failure("Name can't be empty.")
            }

            val current = _subjects.value
            val existingSubject = current.firstOrNull {
                it.name.lowercase() == cleanName.lowercase()
            }

            // Photo-level duplicate check: if this exact image is already
            // saved (anywhere - even under a different subject), reject.
            // Catches "user just saved this same photo to the wrong subject".
            current.forEach { subj ->
                subj.photos.firstOrNull {
                    PerceptualHash.hammingDistance(it.phash, phash) <= SavedPhoto.PHASH_DUP_THRESHOLD
                }?.let {
                    return@withLock AddResult.Duplicate(
                        existingSubjectName = subj.name,
                        message = "This same photo is already saved under '${subj.name}'."
                    )
                }
            }

            val photoId = "img_${System.currentTimeMillis()}_${(0..999).random()}"
            val photoFilename = "$photoId.jpg"

            val subjectToWrite = existingSubject ?: ImageSubject(
                id = "subj_${System.currentTimeMillis()}_${(0..999).random()}",
                name = cleanName,
                category = category,
                description = description.trim(),
                photos = emptyList(),
                createdMs = System.currentTimeMillis()
            )

            // Write the photo file BEFORE updating in-memory state, so a
            // disk failure doesn't leave a phantom metadata entry.
            val targetDir = subjectDir(ctx, subjectToWrite.category, subjectToWrite.id)
            val target = File(targetDir, photoFilename)
            try {
                FileOutputStream(target).use { it.write(compressedJpeg) }
            } catch (e: Exception) {
                return@withLock AddResult.Failure("Couldn't write image: ${e.message}")
            }
            if (sharpJpeg != null) try { sharpFile(targetDir, photoFilename).writeBytes(sharpJpeg) } catch (_: Exception) { /* the normal one is enough */ }

            val newPhoto = SavedPhoto(
                id = photoId,
                phash = phash,
                filename = photoFilename,
                createdMs = System.currentTimeMillis(),
                description = photoDescription.trim()
            )
            val updatedSubject = subjectToWrite.copy(
                photos = subjectToWrite.photos + newPhoto
            )

            val newList = if (existingSubject == null) {
                current + updatedSubject
            } else {
                current.map { if (it.id == existingSubject.id) updatedSubject else it }
            }
            _subjects.value = newList
            PersistenceManager.saveImageSubjects(ctx.applicationContext, newList)

            if (existingSubject == null) {
                AddResult.SubjectCreated(updatedSubject, newPhoto)
            } else {
                AddResult.PhotoAppended(updatedSubject, newPhoto)
            }
        }
    }

    /**
     * Edit an existing subject's metadata (name, category, description).
     * Photos are unchanged. If the new name conflicts with another
     * subject's name (case-insensitive), returns Failure.
     *
     * Note: changing category MOVES the photo files on disk to the new
     * category folder. We do this so the disk layout stays consistent
     * with the metadata. Move failures roll back the metadata change.
     */
    suspend fun updateSubject(
        ctx: Context,
        id: String,
        newName: String,
        newCategory: ImageCategory,
        newDescription: String
    ): UpdateResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = _subjects.value
            val target = list.firstOrNull { it.id == id }
                ?: return@withLock UpdateResult.Failure("Subject not found.")

            val cleanName = newName.trim()
            if (cleanName.isEmpty()) {
                return@withLock UpdateResult.Failure("Name can't be empty.")
            }
            val nameLower = cleanName.lowercase()
            val conflict = list.firstOrNull {
                it.id != id && it.name.lowercase() == nameLower
            }
            if (conflict != null) {
                return@withLock UpdateResult.Failure(
                    "Another subject is already called '${conflict.name}'."
                )
            }

            // If category changed, move the subject's directory to the
            // new category folder before updating metadata. Best-effort:
            // if the move fails we keep the old category (so on-disk
            // and metadata stay in sync).
            val effectiveCategory = if (newCategory != target.category) {
                val oldDir = subjectDir(ctx, target.category, target.id)
                val newDir = subjectDir(ctx, newCategory, target.id)
                try {
                    if (oldDir.exists() && oldDir.absolutePath != newDir.absolutePath) {
                        // Move contents
                        oldDir.listFiles()?.forEach { f ->
                            val dest = File(newDir, f.name)
                            f.copyTo(dest, overwrite = true)
                            f.delete()
                        }
                        oldDir.delete()
                    }
                    newCategory
                } catch (_: Exception) {
                    // Couldn't move; keep old category to maintain consistency.
                    target.category
                }
            } else {
                newCategory
            }

            val updated = target.copy(
                name = cleanName,
                category = effectiveCategory,
                description = newDescription.trim()
            )
            val newList = list.map { if (it.id == id) updated else it }
            _subjects.value = newList
            PersistenceManager.saveImageSubjects(ctx.applicationContext, newList)
            UpdateResult.Success(updated)
        }
    }

    /**
     * Delete a single photo from a subject. If the subject ends up with
     * zero photos, the subject is also removed (otherwise we'd have a
     * useless empty entry).
     */
    suspend fun deletePhoto(
        ctx: Context,
        subjectId: String,
        photoId: String
    ): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = _subjects.value
            val subject = list.firstOrNull { it.id == subjectId } ?: return@withLock
            val photo = subject.photos.firstOrNull { it.id == photoId } ?: return@withLock

            try {
                File(subjectDir(ctx, subject.category, subject.id), photo.filename).delete()
                sharpFile(subjectDir(ctx, subject.category, subject.id), photo.filename).delete()
            } catch (_: Exception) { /* file may already be gone */ }

            val updatedPhotos = subject.photos.filterNot { it.id == photoId }
            val newList = if (updatedPhotos.isEmpty()) {
                // Last photo gone, delete the empty subject directory too
                try {
                    subjectDir(ctx, subject.category, subject.id).delete()
                } catch (_: Exception) { /* ignore */ }
                list.filterNot { it.id == subjectId }
            } else {
                list.map {
                    if (it.id == subjectId) it.copy(photos = updatedPhotos) else it
                }
            }
            _subjects.value = newList
            PersistenceManager.saveImageSubjects(ctx.applicationContext, newList)
        }
    }

    /**
     * Update the per-photo description of a single saved photo.
     * No-op if subject or photo not found.
     */
    suspend fun updatePhotoDescription(
        ctx: Context,
        subjectId: String,
        photoId: String,
        newDescription: String
    ): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = _subjects.value
            val subject = list.firstOrNull { it.id == subjectId } ?: return@withLock
            val photo = subject.photos.firstOrNull { it.id == photoId } ?: return@withLock

            val updatedPhoto = photo.copy(description = newDescription.trim())
            val updatedSubject = subject.copy(
                photos = subject.photos.map { if (it.id == photoId) updatedPhoto else it }
            )
            val newList = list.map { if (it.id == subjectId) updatedSubject else it }
            _subjects.value = newList
            PersistenceManager.saveImageSubjects(ctx.applicationContext, newList)
        }
    }

    /**
     * Delete a whole subject and all its photos.
     */
    suspend fun deleteSubject(ctx: Context, subjectId: String): Unit =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val list = _subjects.value
                val subject = list.firstOrNull { it.id == subjectId } ?: return@withLock

                try {
                    val dir = subjectDir(ctx, subject.category, subject.id)
                    dir.listFiles()?.forEach { it.delete() }
                    dir.delete()
                } catch (_: Exception) { /* ignore */ }

                val newList = list.filterNot { it.id == subjectId }
                _subjects.value = newList
                PersistenceManager.saveImageSubjects(ctx.applicationContext, newList)
            }
        }

    /**
     * Pick the saved photo of [subject] whose pHash is closest to
     * [targetPhash]. This is what compare_image uses to decide which
     * reference photo to put side-by-side with the user's new image -
     * showing the most-similar reference gives the model the strongest
     * basis for a match decision.
     *
     * Returns the first photo if there's only one (no choice to make)
     * or null if the subject has no photos (shouldn't happen in normal
     * use - empty subjects get auto-deleted).
     */
    fun bestMatchPhoto(subject: ImageSubject, targetPhash: Long): SavedPhoto? {
        if (subject.photos.isEmpty()) return null
        if (subject.photos.size == 1) return subject.photos.first()
        return subject.photos.minByOrNull {
            PerceptualHash.hammingDistance(it.phash, targetPhash)
        }
    }

    /**
     * Search EVERY saved photo across EVERY subject for matches against
     * [targetPhash]. Returns the top candidates, ranked by similarity
     * (closest pHash first). Used by the find_matching_memory tool so
     * the model can identify "who is this?" in a single tool call
     * instead of looping list_image_memories + compare_image per subject.
     *
     * Similarity score is 1.0 - (hamming / 64.0), so:
     *   - 0 bits different = 1.0 (identical-or-near-identical photo)
     *   - 10 bits different = 0.84 (very similar)
     *   - 20 bits different = 0.69 (probably same subject, different shot)
     *   - 32 bits different = 0.50 (essentially random)
     *
     * [minSimilarity] filters out obvious non-matches; default 0.55 keeps
     * the model focused on real candidates. [limit] caps the result list
     * size; default 5 candidates is usually enough for the model to
     * decide.
     */
    fun findMatches(
        targetPhash: Long,
        minSimilarity: Float = 0.55f,
        limit: Int = 5
    ): List<Match> {
        val results = mutableListOf<Match>()
        for (subject in _subjects.value) {
            // Best photo per subject - we don't want 3 photos of the
            // same cat hogging the top of the candidate list. The
            // model gets ONE reference shot per subject and picks the
            // most plausible identity.
            val bestPhoto = bestMatchPhoto(subject, targetPhash) ?: continue
            val ham = PerceptualHash.hammingDistance(bestPhoto.phash, targetPhash)
            val similarity = 1.0f - (ham / 64.0f)
            if (similarity >= minSimilarity) {
                results.add(Match(subject, bestPhoto, similarity, ham))
            }
        }
        return results
            .sortedByDescending { it.similarity }
            .take(limit)
    }

    /**
     * One candidate match from [findMatches].
     */
    data class Match(
        val subject: ImageSubject,
        val photo: SavedPhoto,
        /** 0.0 (different) to 1.0 (identical). */
        val similarity: Float,
        /** Raw pHash hamming distance, 0-64. Lower = more similar. */
        val hammingDistance: Int
    )

    /**
     * Read the JPEG bytes for a specific photo. Returns null if the
     * file is missing on disk.
     */
    private fun sharpFile(dir: File, filename: String) = File(dir, filename.removeSuffix(".jpg") + ".sharp")

    /** The sharpest version there is, for drawing references. */
    suspend fun loadSharpPhotoBytes(ctx: Context, subject: ImageSubject, photo: SavedPhoto): ByteArray? = withContext(Dispatchers.IO) {
        try { sharpFile(subjectDir(ctx, subject.category, subject.id), photo.filename).takeIf { it.exists() }?.readBytes() } catch (_: Exception) { null }
    } ?: loadPhotoBytes(ctx, subject, photo)

    suspend fun loadPhotoBytes(
        ctx: Context,
        subject: ImageSubject,
        photo: SavedPhoto
    ): ByteArray? = withContext(Dispatchers.IO) {
        val file = File(subjectDir(ctx, subject.category, subject.id), photo.filename)
        if (!file.exists()) return@withContext null
        try {
            file.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Convenience: load and decode to Bitmap.
     */
    suspend fun loadPhotoBitmap(
        ctx: Context,
        subject: ImageSubject,
        photo: SavedPhoto
    ): Bitmap? = withContext(Dispatchers.IO) {
        val bytes = loadPhotoBytes(ctx, subject, photo) ?: return@withContext null
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Build the path to a subject's photo directory. Creates parent
     * directories as needed. Layout:
     *   filesDir/image_memories/<category>/<subject_id>/
     */
    private fun subjectDir(ctx: Context, category: ImageCategory, subjectId: String): File {
        val dir = File(
            File(File(ctx.applicationContext.filesDir, ROOT_DIR), category.folderName),
            subjectId
        )
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    sealed class AddResult {
        data class SubjectCreated(val subject: ImageSubject, val photo: SavedPhoto) : AddResult()
        data class PhotoAppended(val subject: ImageSubject, val photo: SavedPhoto) : AddResult()
        data class Duplicate(val existingSubjectName: String, val message: String) : AddResult()
        data class Failure(val reason: String) : AddResult()
    }

    sealed class UpdateResult {
        data class Success(val subject: ImageSubject) : UpdateResult()
        data class Failure(val reason: String) : UpdateResult()
    }
}
