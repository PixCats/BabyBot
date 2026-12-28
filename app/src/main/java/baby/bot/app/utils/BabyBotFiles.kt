package baby.bot.app.utils

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import baby.bot.app.model.GeneratedFile
import java.io.File
import java.io.FileOutputStream

/**
 * Read / list / edit / delete operations for files in Downloads/BabyBot/.
 *
 * Counterpart to [FileWriter] which only handles creates. Same Android-version
 * split:
 *   - API 29+: MediaStore.Downloads with RELATIVE_PATH "Download/BabyBot"
 *   - API 28-: Direct File access in /sdcard/Download/BabyBot/
 *
 * All public methods take a bare filename (no path - the model isn't trusted
 * to send valid paths) and resolve it inside the BabyBot dir. Path traversal
 * attempts ('../etc/passwd') are stripped via the same sanitizer FileWriter
 * uses.
 *
 * Hard cap on read size (1 MB) - if the model wrote a 10MB file by accident
 * we shouldn't pull all of it into memory at once.
 */
object BabyBotFiles {

    private const val MAX_READ_BYTES = 1 * 1024 * 1024  // 1 MB

    sealed class ReadResult {
        data class Success(val content: String, val sizeBytes: Long, val truncated: Boolean) : ReadResult()
        data class Failure(val reason: String) : ReadResult()
    }

    sealed class ListResult {
        data class Success(val files: List<FileInfo>) : ListResult()
        data class Failure(val reason: String) : ListResult()
    }

    sealed class EditResult {
        data class Success(val file: GeneratedFile, val matchCount: Int) : EditResult()
        data class Failure(val reason: String) : EditResult()
    }

    sealed class DeleteResult {
        data class Success(val name: String) : DeleteResult()
        data class Failure(val reason: String) : DeleteResult()
    }

    data class FileInfo(
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val mimeType: String
    )

    /**
     * Does a file or folder exist at this relative path inside the
     * granted area? Checks all sources in priority order: SAF tree,
     * filesystem, MediaStore. Cheap - used by callers that want to
     * decide whether to read or to take a not-found branch (the email
     * template loader, mainly).
     */
    fun exists(ctx: Context, relativePath: String): Boolean {
        val safe = sanitizePath(relativePath) ?: return false
        if (SafFolderManager.findDocument(ctx, safe) != null) return true
        if (runCatching { File(babybotDir(), safe).exists() }.getOrDefault(false)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (runCatching { locateMediaStoreFile(ctx, safe) != null }.getOrDefault(false)) return true
        }
        return false
    }

    /**
     * List files in a SPECIFIC subfolder of the granted area.
     * subfolderRelativePath="" means the root (same as list()).
     * Use this when something only cares about one subfolder - the
     * email template loader scanning templates/, a project tool
     * inspecting src/, etc. Falls back to filesystem when no SAF
     * grant is live, mirroring list()'s behavior.
     */
    fun listSubfolder(ctx: Context, subfolderRelativePath: String): ListResult {
        val safe = if (subfolderRelativePath.isBlank()) "" else
            (sanitizePath(subfolderRelativePath) ?: return ListResult.Failure(
                "Invalid subfolder path '$subfolderRelativePath'"
            ))

        // SAF first when granted - sees files OTHER apps placed in the
        // subfolder, which is the whole reason callers ask for paths.
        val safList = SafFolderManager.listSubfolder(ctx, safe)
        if (safList != null) {
            val files = safList.filter { !it.isDirectory }.map { e ->
                FileInfo(
                    name = e.relativePath,
                    sizeBytes = e.sizeBytes,
                    lastModifiedMs = e.lastModified,
                    mimeType = mimeFor(e.relativePath)
                )
            }
            return ListResult.Success(files.sortedByDescending { it.lastModifiedMs })
        }

        // No SAF grant - filesystem walk of the subfolder.
        val dir = if (safe.isEmpty()) babybotDir() else File(babybotDir(), safe)
        if (!dir.exists() || !dir.isDirectory) return ListResult.Success(emptyList())
        val out = mutableListOf<FileInfo>()
        try {
            dir.walkTopDown().maxDepth(6).filter { it.isFile }.forEach { f ->
                val rel = f.absolutePath
                    .removePrefix(babybotDir().absolutePath)
                    .trimStart('/')
                out.add(
                    FileInfo(
                        name = rel,
                        sizeBytes = f.length(),
                        lastModifiedMs = f.lastModified(),
                        mimeType = mimeFor(rel)
                    )
                )
            }
        } catch (_: Exception) { /* best effort */ }
        return ListResult.Success(out.sortedByDescending { it.lastModifiedMs })
    }

    // ---------- RAW BYTES (binary documents: pdf/docx/xlsx/pptx) ----------

    sealed class BytesResult {
        data class Success(val bytes: ByteArray, val sizeBytes: Long) : BytesResult()
        data class Failure(val reason: String) : BytesResult()
    }

    /** Cap for binary document reads - bigger would OOM the extractors. */
    private const val MAX_BINARY_BYTES = 25L * 1024 * 1024

    /**
     * Read a file's raw bytes (no text decoding, no 1MB text cap).
     * Same path-resolution and permission rules as [read].
     */
    fun readBytes(ctx: Context, filename: String): BytesResult {
        val safe = sanitizePath(filename)
            ?: return BytesResult.Failure("Invalid path '$filename'")
        // NOTE 2026-06-12: the ALL_FILES_ACCESS gate that used to sit here
        // was removed with MANAGE_EXTERNAL_STORAGE (Play policy). The
        // filesystem attempt below now simply misses on R+ and the
        // MediaStore path serves files this install created - which is
        // every file BabyBot makes.
        // Filesystem attempt isolated in runCatching: a FUSE-visible but
        // unreadable file (EACCES) must fall through to SAF/MediaStore.
        runCatching {
            val fsFile = File(babyBotDirFs(), safe)
            if (fsFile.exists() && fsFile.isFile) {
                if (fsFile.length() > MAX_BINARY_BYTES) {
                    return BytesResult.Failure("File too large (${fsFile.length()} bytes, max $MAX_BINARY_BYTES)")
                }
                return BytesResult.Success(fsFile.readBytes(), fsFile.length())
            }
        }

        // SAF tree grant: covers files other apps placed in the folder.
        SafFolderManager.findDocument(ctx, safe)?.let { doc ->
            val size = SafFolderManager.documentSize(ctx, doc)
            if (size > MAX_BINARY_BYTES) {
                return BytesResult.Failure("File too large ($size bytes, max $MAX_BINARY_BYTES)")
            }
            SafFolderManager.readBytes(ctx, doc, MAX_BINARY_BYTES.toInt())?.let { (bytes, _) ->
                return BytesResult.Success(bytes, bytes.size.toLong())
            }
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val located = locateMediaStoreFile(ctx, safe)
                    ?: return BytesResult.Failure("File not found: $safe")
                val (uri, sizeBytes) = located
                if (sizeBytes > MAX_BINARY_BYTES) {
                    return BytesResult.Failure("File too large ($sizeBytes bytes, max $MAX_BINARY_BYTES)")
                }
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return BytesResult.Failure("Couldn't open: $safe")
                BytesResult.Success(bytes, bytes.size.toLong())
            } else {
                BytesResult.Failure("File not found: $safe")
            }
        } catch (e: Exception) {
            BytesResult.Failure("Failed to read file: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Overwrite an EXISTING file with new bytes, atomically where the
     * filesystem allows (temp + rename). Used for in-place document
     * editing - preserves the file path and updates MediaStore.
     * Returns null on success, or an error message.
     */
    fun overwriteBytes(ctx: Context, filename: String, bytes: ByteArray): String? {
        val safe = sanitizePath(filename) ?: return "Invalid path '$filename'"
        return try {
            val fsFile = File(babyBotDirFs(), safe)
            if (fsFile.exists() && fsFile.isFile) {
                val tmp = File(fsFile.parentFile, fsFile.name + ".tmp")
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(fsFile)) {
                    // Rename across FUSE sometimes refuses; fall back to
                    // a direct truncating write.
                    tmp.delete()
                    FileOutputStream(fsFile).use { it.write(bytes) }
                }
                // Trigger MediaStore scan so file viewers see the update
                try {
                    android.media.MediaScannerConnection.scanFile(
                        ctx,
                        arrayOf(fsFile.absolutePath),
                        arrayOf("application/pdf"),
                        null
                    )
                } catch (_: Exception) { /* best effort */ }
                return null
            }
            // SAF tree grant: lets us overwrite files other apps created
            // (a user-placed docx being edited in place, for example).
            SafFolderManager.findDocument(ctx, safe)?.let { doc ->
                if (SafFolderManager.overwrite(ctx, doc, bytes)) return null
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val located = locateMediaStoreFile(ctx, safe)
                    ?: return "File not found: $safe"
                ctx.contentResolver.openOutputStream(located.first, "wt")?.use { it.write(bytes) }
                    ?: return "Couldn't open for writing: $safe"
                return null
            }
            "File not found: $safe"
        } catch (e: Exception) {
            "Failed to write: ${e.message ?: "unknown error"}"
        }
    }

    private fun babyBotDirFs(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "BabyBot"
    )

    // ---------- READ ----------

    fun read(ctx: Context, filename: String): ReadResult {
        // Accept both bare filenames and relative paths. sanitizePath
        // handles both cases - "main.py" stays "main.py", "src/main.py"
        // stays "src/main.py", "../etc/passwd" gets rejected.
        val safe = sanitizePath(filename)
            ?: return ReadResult.Failure("Invalid path '$filename'")

        // Without broad-access permission, scoped storage hides files

        // Three paths, in order:
        //  1. Filesystem - works below R, and for FUSE-visible own files.
        //     Wrapped in runCatching because on R+ a manually-placed file
        //     can be VISIBLE (exists()=true) but unreadable (EACCES on
        //     open) - that exception must fall through to the next path,
        //     not abort the whole read (it used to: 2026-06-12 log shows
        //     "EACCES" surfacing to the model with MediaStore never tried).
        //  2. SAF tree grant - sees EVERYTHING in the folder regardless of
        //     which app created it. This is what serves user-placed files
        //     since MANAGE_EXTERNAL_STORAGE was removed.
        //  3. MediaStore - own files, works without any grant.
        val fsResult = runCatching { readViaFilesystem(safe) }
            .getOrElse { ReadResult.Failure("fs: ${it.message}") }
        if (fsResult is ReadResult.Success) return fsResult

        readViaSaf(ctx, safe)?.let { return it }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                readViaMediaStore(ctx, safe)
            } else {
                fsResult
            }
        } catch (e: Exception) {
            ReadResult.Failure("Failed to read file: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Read through the persisted SAF folder grant. Returns null when the
     * grant is absent or the file isn't in the tree, so the caller falls
     * through to MediaStore. Only a definite read (success or a
     * too-large refusal) short-circuits.
     */
    private fun readViaSaf(ctx: Context, filename: String): ReadResult? {
        val doc = SafFolderManager.findDocument(ctx, filename) ?: return null
        val (bytes, truncated) = SafFolderManager.readBytes(ctx, doc, MAX_READ_BYTES)
            ?: return null
        return ReadResult.Success(
            content = String(bytes, Charsets.UTF_8),
            sizeBytes = SafFolderManager.documentSize(ctx, doc).takeIf { it >= 0 }
                ?: bytes.size.toLong(),
            truncated = truncated
        )
    }

    private fun readViaMediaStore(ctx: Context, filename: String): ReadResult {
        val (uri, sizeBytes) = locateMediaStoreFile(ctx, filename)
            ?: return ReadResult.Failure("File not found: $filename")

        val cap = MAX_READ_BYTES
        val truncated = sizeBytes > cap
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { stream ->
            val buf = ByteArray(cap)
            var total = 0
            while (total < cap) {
                val n = stream.read(buf, total, cap - total)
                if (n <= 0) break
                total += n
            }
            buf.copyOf(total)
        } ?: return ReadResult.Failure("Couldn't open $filename for reading")

        return ReadResult.Success(
            content = String(bytes, Charsets.UTF_8),
            sizeBytes = sizeBytes,
            truncated = truncated
        )
    }

    private fun readViaFilesystem(filename: String): ReadResult {
        val target = File(babybotDir(), filename)
        if (!target.exists()) return ReadResult.Failure("File not found: $filename")
        val sizeBytes = target.length()
        val cap = MAX_READ_BYTES
        val truncated = sizeBytes > cap
        val bytes = target.inputStream().use { stream ->
            val buf = ByteArray(cap)
            var total = 0
            while (total < cap) {
                val n = stream.read(buf, total, cap - total)
                if (n <= 0) break
                total += n
            }
            buf.copyOf(total)
        }
        return ReadResult.Success(
            content = String(bytes, Charsets.UTF_8),
            sizeBytes = sizeBytes,
            truncated = truncated
        )
    }

    // ---------- LIST ----------

    fun list(ctx: Context): ListResult {
        return try {
            // NOTE 2026-06-12: the ALL_FILES_ACCESS hard-fail that lived
            // here was removed with MANAGE_EXTERNAL_STORAGE (Play policy).
            // The MediaStore listing below sees every file this install
            // created - which is every file BabyBot makes. Files from a
            // previous install or placed by other apps stay invisible
            // under scoped storage; that is the accepted trade-off.

            // Trigger a MediaScanner sweep so any files placed manually
            // (or from a previous install) get indexed. Async, best-effort.
            triggerMediaScan(ctx)

            // Filesystem first - now that we have All Files Access, this
            // sees everything in Downloads/BabyBot/ on disk including
            // pre-existing files and files placed via file managers.
            val fsResult = listViaFilesystem()
            val fsFiles = (fsResult as? ListResult.Success)?.files.orEmpty()
            val msFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (listViaMediaStore(ctx) as? ListResult.Success)?.files.orEmpty()
            } else emptyList()
            android.util.Log.d(
                "BabyBotFiles",
                "list() fs=${fsFiles.size} ms=${msFiles.size}"
            )
            // SAF tree grant: the only path that sees files OTHER apps
            // placed in the folder (file managers, PC transfers, previous
            // installs) now that MANAGE_EXTERNAL_STORAGE is gone.
            val safFiles = SafFolderManager.listAll(ctx).orEmpty()
                .filter { !it.isDirectory }
                .map { e ->
                    FileInfo(
                        name = e.relativePath,
                        sizeBytes = e.sizeBytes,
                        lastModifiedMs = e.lastModified,
                        mimeType = mimeFor(e.relativePath)
                    )
                }
            if (safFiles.isNotEmpty()) {
                android.util.Log.d("BabyBotFiles", "list() saf=${safFiles.size}")
            }
            val byName = linkedMapOf<String, FileInfo>()
            for (f in fsFiles) byName[f.name] = f
            for (f in safFiles) if (f.name !in byName) byName[f.name] = f
            for (f in msFiles) if (f.name !in byName) byName[f.name] = f
            ListResult.Success(byName.values.sortedByDescending { it.lastModifiedMs })
        } catch (e: Exception) {
            ListResult.Failure("Failed to list files: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Ask Android's MediaScanner to (re)index the BabyBot folder. This
     * is asynchronous and best-effort - it picks up files that exist on
     * disk but aren't in MediaStore yet (e.g. files placed via a file
     * manager, or from an old version of the app). Subsequent list()
     * calls benefit; the current call doesn't.
     */
    private fun triggerMediaScan(ctx: Context) {
        try {
            val dir = babybotDir()
            if (!dir.exists()) return
            val paths = mutableListOf<String>()
            // Walk the dir and gather all file paths to scan. We can't
            // scan a directory directly with MediaScanner - it wants
            // individual file paths.
            collectPathsForScan(dir, paths, depth = 0)
            if (paths.isEmpty()) {
                android.util.Log.d("BabyBotFiles", "triggerMediaScan: no paths to scan")
                return
            }
            android.util.Log.d("BabyBotFiles", "triggerMediaScan: requesting scan of ${paths.size} paths")
            android.media.MediaScannerConnection.scanFile(
                ctx,
                paths.toTypedArray(),
                null,  // let MediaScanner figure out MIME types
                null   // no callback - fire and forget
            )
        } catch (e: Exception) {
            android.util.Log.w("BabyBotFiles", "triggerMediaScan failed: ${e.message}")
        }
    }

    private fun collectPathsForScan(dir: File, out: MutableList<String>, depth: Int) {
        if (depth > 10) return
        val entries = dir.listFiles() ?: run {
            android.util.Log.d(
                "BabyBotFiles",
                "collectPathsForScan: listFiles() returned null for $dir (likely scoped-storage block)"
            )
            return
        }
        for (entry in entries) {
            if (entry.name.startsWith(".")) continue
            when {
                entry.isFile -> out.add(entry.absolutePath)
                entry.isDirectory -> collectPathsForScan(entry, out, depth + 1)
            }
        }
    }


    private fun listViaMediaStore(ctx: Context): ListResult {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.DATE_MODIFIED,
            MediaStore.Downloads.MIME_TYPE,
            MediaStore.Downloads.RELATIVE_PATH
        )
        // Match files whose RELATIVE_PATH contains "/BabyBot" anywhere.
        // Previously hardcoded "Download/BabyBot" but on some Samsung
        // builds the top-level dir resolves as "Downloads/BabyBot",
        // missing all files. The /BabyBot fragment is the unique part.
        val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val selArgs = arrayOf("%/BabyBot%")
        val sortOrder = "${MediaStore.Downloads.DATE_MODIFIED} DESC"

        val files = mutableListOf<FileInfo>()
        val cursor = ctx.contentResolver.query(collection, projection, selection, selArgs, sortOrder)
        if (cursor == null) {
            android.util.Log.w("BabyBotFiles", "listViaMediaStore: cursor was null - resolver returned no cursor")
            return ListResult.Success(emptyList())
        }
        cursor.use { c ->
            android.util.Log.d("BabyBotFiles", "listViaMediaStore: cursor has ${c.count} rows matching '%/BabyBot%'")
            val nameIdx = c.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            val sizeIdx = c.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
            val dateIdx = c.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
            val mimeIdx = c.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
            val pathIdx = c.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH)
            while (c.moveToNext()) {
                val displayName = c.getString(nameIdx) ?: continue
                if (displayName.startsWith(".")) continue
                val relativePath = c.getString(pathIdx) ?: ""
                android.util.Log.d(
                    "BabyBotFiles",
                    "listViaMediaStore row: name='$displayName' relpath='$relativePath'"
                )
                // Find the "BabyBot" segment and strip everything up to
                // and including it, then trim slashes. Result: whatever
                // subfolder lives under BabyBot, or "" for top-level.
                // Works for "Download/BabyBot/", "Downloads/BabyBot/foo/",
                // etc.
                val babyIdx = relativePath.indexOf("BabyBot")
                val subfolder = if (babyIdx < 0) "" else
                    relativePath.substring(babyIdx + "BabyBot".length).trim('/')
                val fullName = if (subfolder.isEmpty()) displayName
                    else "$subfolder/$displayName"
                files.add(
                    FileInfo(
                        name = fullName,
                        sizeBytes = c.getLong(sizeIdx),
                        // DATE_MODIFIED is in seconds since epoch, convert to ms
                        lastModifiedMs = c.getLong(dateIdx) * 1000L,
                        mimeType = c.getString(mimeIdx) ?: "application/octet-stream"
                    )
                )
            }
        }
        android.util.Log.d("BabyBotFiles", "listViaMediaStore returning ${files.size} files")
        return ListResult.Success(files)
    }

    private fun listViaFilesystem(): ListResult {
        val root = babybotDir()
        if (!root.exists()) return ListResult.Success(emptyList())
        val files = mutableListOf<FileInfo>()
        walkFiles(root, root, depth = 0, out = files)
        return ListResult.Success(files.sortedByDescending { it.lastModifiedMs })
    }

    /**
     * Recursively collect files under [current], building names as paths
     * relative to [root]. Caps depth at 10 to avoid runaway traversal if
     * the user has linked weird stuff into the BabyBot folder.
     *
     * Dotfiles are skipped (our .placeholder markers + anything else the
     * user hides). The model doesn't need to see them.
     */
    private fun walkFiles(root: File, current: File, depth: Int, out: MutableList<FileInfo>) {
        if (depth > 10) return
        val entries = current.listFiles() ?: return
        for (entry in entries) {
            if (entry.name.startsWith(".")) continue  // dotfiles invisible
            when {
                entry.isFile -> {
                    val relPath = entry.relativeTo(root).path.replace('\\', '/')
                    out.add(
                        FileInfo(
                            name = relPath,
                            sizeBytes = entry.length(),
                            lastModifiedMs = entry.lastModified(),
                            mimeType = mimeFor(entry.name)
                        )
                    )
                }
                entry.isDirectory -> walkFiles(root, entry, depth + 1, out)
            }
        }
    }

    // ---------- EDIT ----------

    /**
     * Replace the entire contents of [filename] with [newContent]. File is
     * written atomically via temp file + rename so a crash mid-write doesn't
     * corrupt the original. Returns Success with a fresh GeneratedFile (so
     * the chat UI can re-render the chip with updated size).
     */
    fun replaceAll(ctx: Context, filename: String, newContent: String): EditResult {
        val safe = sanitizePath(filename)
            ?: return EditResult.Failure("Invalid path '$filename'")
        // Verify the file exists before clobbering - "edit" should fail loudly
        // on unknown filenames rather than silently creating a new file.
        return when (val read = read(ctx, safe)) {
            is ReadResult.Failure -> EditResult.Failure(read.reason)
            is ReadResult.Success -> writeReplacement(ctx, safe, newContent, matchCount = 1)
        }
    }

    /**
     * String replacement edit. Reads the current file, replaces all occurrences
     * of [oldStr] with [newStr], writes it back. Returns Success with the
     * number of replacements made.
     *
     * Returns Failure if [oldStr] doesn't appear in the file at all - tells the
     * model to re-read and try again with the actual text.
     */
    fun replaceText(
        ctx: Context,
        filename: String,
        oldStr: String,
        newStr: String
    ): EditResult {
        val safe = sanitizePath(filename)
            ?: return EditResult.Failure("Invalid path '$filename'")
        if (oldStr.isEmpty()) return EditResult.Failure("oldStr cannot be empty")

        val current = when (val r = read(ctx, safe)) {
            is ReadResult.Failure -> return EditResult.Failure(r.reason)
            is ReadResult.Success -> {
                if (r.truncated) return EditResult.Failure(
                    "File is too large (>1MB) for text-replace edits. Use replace_all instead."
                )
                r.content
            }
        }

        // Count occurrences first - if zero, fail loud so the model knows.
        val matchCount = current.split(oldStr).size - 1
        if (matchCount == 0) {
            return EditResult.Failure(
                "oldStr not found in $safe. Read the file first to get the exact text " +
                    "(whitespace, line endings, capitalization must match exactly)."
            )
        }
        val updated = current.replace(oldStr, newStr)
        return writeReplacement(ctx, safe, updated, matchCount)
    }

    private fun writeReplacement(
        ctx: Context,
        filename: String,
        newContent: String,
        matchCount: Int
    ): EditResult {
        return try {
            // Filesystem first - mirrors read/list. If the file exists on
            // disk (which it does for both BabyBot-created AND user-placed
            // files), do the atomic temp+rename and notify MediaStore.
            // Only fall back to MediaStore if the file isn't on disk (rare
            // FUSE-restricted case on API 29+).
            val fsTarget = File(babybotDir(), filename)
            val (uri, sizeBytes) = if (fsTarget.exists()) {
                // runCatching: a user-placed file is VISIBLE through FUSE
                // (exists()=true) but writing it throws EACCES - that
                // exception must reach the SAF fallback below, not the
                // outer catch (observed 2026-06-12 23:43: message.txt
                // readable via the folder grant but every edit failing).
                val pair = runCatching { writeAtomicFilesystem(filename, newContent) }
                    .getOrElse { null to 0L }
                // After writing on disk, ask the system MediaScanner to
                // pick up the change so apps querying MediaStore see the
                // new size/mtime. Fire-and-forget.
                if (pair.first != null) {
                    try {
                        android.media.MediaScannerConnection.scanFile(
                            ctx,
                            arrayOf(fsTarget.absolutePath),
                            arrayOf(mimeFor(filename)),
                            null
                        )
                    } catch (_: Exception) { /* best effort */ }
                }
                pair
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                writeAtomicMediaStore(ctx, filename, newContent)
            } else {
                null to 0L
            }
            if (uri == null) {
                // SAF tree grant: the only writer with standing for files
                // OTHER apps placed in the folder (filesystem = EACCES,
                // MediaStore = not ours). Same grant that already serves
                // reads of these files.
                val doc = SafFolderManager.findDocument(ctx, filename)
                if (doc != null) {
                    val bytes = newContent.toByteArray(Charsets.UTF_8)
                    if (SafFolderManager.overwrite(ctx, doc, bytes)) {
                        return EditResult.Success(
                            file = GeneratedFile(
                                name = filename,
                                mimeType = mimeFor(filename),
                                sizeBytes = bytes.size.toLong(),
                                uri = doc.toString()
                            ),
                            matchCount = matchCount
                        )
                    }
                }
                return EditResult.Failure("Couldn't write $filename")
            }
            EditResult.Success(
                file = GeneratedFile(
                    name = filename,
                    mimeType = mimeFor(filename),
                    sizeBytes = sizeBytes,
                    uri = uri.toString()
                ),
                matchCount = matchCount
            )
        } catch (e: Exception) {
            EditResult.Failure("Failed to write file: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Atomic write via MediaStore: locate existing entry, open output stream,
     * write new content. MediaStore opens output streams in TRUNCATE mode by
     * default so the existing file gets fully replaced. We can't easily do
     * write-tmp+rename across MediaStore URIs but the API itself flushes
     * atomically when the stream closes.
     */
    private fun writeAtomicMediaStore(
        ctx: Context,
        filename: String,
        newContent: String
    ): Pair<Uri?, Long> {
        val (uri, _) = locateMediaStoreFile(ctx, filename)
            ?: return null to 0L
        val bytes = newContent.toByteArray(Charsets.UTF_8)
        // Mark as pending while we rewrite, then unmark when done. This is
        // MediaStore's mechanism for "this file is in flux, don't read it yet"
        // and is the closest analog to atomic rename.
        val pendingValues = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        ctx.contentResolver.update(uri, pendingValues, null, null)

        ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
            ?: return null to 0L

        val finalValues = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
            put(MediaStore.Downloads.SIZE, bytes.size.toLong())
        }
        ctx.contentResolver.update(uri, finalValues, null, null)

        return uri to bytes.size.toLong()
    }

    /**
     * Atomic write via filesystem: write to .tmp file then rename. Standard
     * crash-safe pattern. If the JVM dies mid-write the .tmp is orphaned but
     * the original is intact.
     */
    private fun writeAtomicFilesystem(filename: String, newContent: String): Pair<Uri?, Long> {
        val target = File(babybotDir(), filename)
        if (!target.exists()) return null to 0L
        // Ensure parent exists (paranoia - it should, since we just confirmed
        // target exists, but cheap to check).
        target.parentFile?.mkdirs()
        // tmp lives next to target, sharing its parent directory. Using
        // target.name (the leaf) avoids "$filename.tmp" producing a path
        // with slashes in its leaf segment when filename = "src/main.py".
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val bytes = newContent.toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { it.write(bytes) }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            return null to 0L
        }
        return Uri.fromFile(target) to bytes.size.toLong()
    }

    // ---------- DELETE ----------

    fun delete(ctx: Context, filename: String): DeleteResult {
        val safe = sanitizePath(filename)
            ?: return DeleteResult.Failure("Invalid path '$filename'")
        return try {
            // Filesystem first - same policy as read/list/edit. If the file
            // is on disk, delete it directly and ask MediaScanner to refresh
            // (a missing file triggers a remove from the MediaStore index).
            // Fall back to MediaStore-only path if it's not on disk.
            val fsTarget = File(babybotDir(), safe)
            if (fsTarget.exists()) {
                if (!fsTarget.delete()) {
                    // FUSE-visible but not ours: File.delete() returns
                    // false (no exception) on EACCES for files another
                    // app placed here. The SAF grant is the deleter with
                    // standing - same pattern as edit's writeReplacement
                    // (observed 2026-06-12 23:48: edit fixed, delete
                    // still short-circuiting before SAF).
                    val safDoc = SafFolderManager.findDocument(ctx, safe)
                    if (safDoc != null && SafFolderManager.delete(ctx, safDoc)) {
                        return DeleteResult.Success(safe)
                    }
                    return DeleteResult.Failure("Couldn't delete $safe")
                }
                try {
                    android.media.MediaScannerConnection.scanFile(
                        ctx,
                        arrayOf(fsTarget.absolutePath),
                        arrayOf(mimeFor(safe)),
                        null
                    )
                } catch (_: Exception) { /* best effort */ }
                DeleteResult.Success(safe)
            } else {
                // SAF tree grant: deletes files other apps placed here.
                val safDoc = SafFolderManager.findDocument(ctx, safe)
                if (safDoc != null && SafFolderManager.delete(ctx, safDoc)) {
                    DeleteResult.Success(safe)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // locateMediaStoreFile now handles paths-with-folders.
                    deleteViaMediaStore(ctx, safe)
                } else {
                    DeleteResult.Failure("File not found: $safe")
                }
            }
        } catch (e: Exception) {
            DeleteResult.Failure("Failed to delete $safe: ${e.message ?: "unknown error"}")
        }
    }

    private fun deleteViaMediaStore(ctx: Context, filename: String): DeleteResult {
        val (uri, _) = locateMediaStoreFile(ctx, filename)
            ?: return DeleteResult.Failure("File not found: $filename")
        val deleted = ctx.contentResolver.delete(uri, null, null)
        return if (deleted > 0) DeleteResult.Success(filename)
        else DeleteResult.Failure("Couldn't delete $filename (maybe locked or permissions denied)")
    }

    // ---------- CREATE DIRECTORY ----------

    sealed class DirectoryResult {
        data class Success(val path: String, val alreadyExisted: Boolean) : DirectoryResult()
        data class Failure(val reason: String) : DirectoryResult()
    }

    /**
     * Create a subdirectory inside Downloads/BabyBot/. Parent directories
     * are created as needed (mkdir -p semantics).
     *
     * On API 29+ MediaStore: directories only exist while a file lives in
     * them. To make the directory visible (and to make subsequent
     * read/list operations find it), we drop a small ".placeholder" file
     * inside it. The placeholder is invisible to most file managers and
     * doesn't get in the model's way.
     *
     * Idempotent: if the directory already exists, returns Success with
     * alreadyExisted=true.
     */
    fun createDirectory(ctx: Context, path: String): DirectoryResult {
        val safe = sanitizePath(path)
            ?: return DirectoryResult.Failure(
                "Invalid path '$path'. Use relative paths only (e.g. 'project/src'), no '..' segments, no absolute paths."
            )

        return try {
            // Filesystem mkdir works on all API levels - this is the
            // canonical "create the folder on disk" call. On API 29+
            // we ALSO need a placeholder so MediaStore knows about it.
            val target = File(babybotDir(), safe)
            val alreadyExisted = target.exists()
            if (!alreadyExisted) {
                if (!target.mkdirs()) {
                    return DirectoryResult.Failure(
                        "Couldn't create directory '$safe'. " +
                        "The parent may not be writable."
                    )
                }
            }

            // On API 29+, drop a placeholder so MediaStore registers
            // the path. Without this, list_files won't see the empty
            // folder.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                placeMediaStorePlaceholder(ctx, safe)
            }

            DirectoryResult.Success(path = safe, alreadyExisted = alreadyExisted)
        } catch (e: Exception) {
            DirectoryResult.Failure("Failed to create '$safe': ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Drop a .placeholder file inside the given subdir via MediaStore so
     * the empty directory becomes visible. Best effort - failure is
     * non-fatal because the filesystem mkdirs already happened.
     */
    private fun placeMediaStorePlaceholder(ctx: Context, relativeSubpath: String) {
        try {
            val placeholderFile = File(babybotDir(), "$relativeSubpath/.placeholder")
            if (placeholderFile.exists()) return  // already there, nothing to do
            // Use direct filesystem write for the placeholder - quicker
            // than MediaStore and the file is intentionally hidden.
            placeholderFile.parentFile?.mkdirs()
            placeholderFile.writeText("BabyBot directory marker. Safe to delete.")
        } catch (_: Exception) { /* best effort */ }
    }

    // ---------- HELPERS ----------

    /**
     * Find a file by name in the BabyBot Downloads dir via MediaStore.
     * Returns (uri, sizeBytes) or null if not found.
     */
    /**
     * Locate a file in MediaStore by its relative path under BabyBot/.
     * [path] is "main.py" for top-level files or "myproject/src/main.py"
     * for files in subfolders. We split into leaf (DISPLAY_NAME) and
     * subfolder, then query MediaStore for an exact match.
     *
     * Returns (uri, sizeBytes) or null if not found.
     */
    private fun locateMediaStoreFile(ctx: Context, path: String): Pair<Uri, Long>? {
        val lastSlash = path.lastIndexOf('/')
        val leaf = if (lastSlash >= 0) path.substring(lastSlash + 1) else path
        val subfolder = if (lastSlash >= 0) path.substring(0, lastSlash) else ""
        // MediaStore's RELATIVE_PATH ends with "/BabyBot/<subfolder>/"
        // but the prefix ("Download" vs "Downloads") varies by OEM.
        // Match with LIKE %/BabyBot/<subfolder>/ to be portable.
        val targetSuffix = if (subfolder.isEmpty()) "%/BabyBot/"
            else "%/BabyBot/$subfolder/"

        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.SIZE
        )
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
            "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val selArgs = arrayOf(leaf, targetSuffix)
        ctx.contentResolver.query(collection, projection, selection, selArgs, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE))
                val uri = android.content.ContentUris.withAppendedId(collection, id)
                return uri to size
            }
        }
        return null
    }

    private fun babybotDir(): File {
        val downloads = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        return File(downloads, "BabyBot")
    }

    private fun sanitize(raw: String): String {
        val noPath = raw.substringAfterLast('/').substringAfterLast('\\')
        return noPath
            .replace(Regex("""[<>:"|?*\x00-\x1f]"""), "_")
            .trim()
            .take(120)
    }

    /**
     * Sanitize a relative path inside Downloads/BabyBot/. Unlike [sanitize]
     * which strips folder segments, this accepts and preserves them so the
     * model can write "myproject/src/main.py".
     *
     * Safety rules enforced:
     *  - Leading slashes stripped (no absolute paths)
     *  - Windows-style backslashes converted to forward slashes
     *  - Empty segments collapsed ("foo//bar" -> "foo/bar")
     *  - ".." segments REJECTED entirely (returns null) - no path traversal
     *  - "." segments dropped
     *  - Each segment individually sanitized (illegal chars, length cap)
     *  - Total depth capped at 10 levels (anything deeper is suspicious)
     *  - Total path length capped at 500 chars
     *
     * Returns the sanitized relative path with forward-slash separators,
     * or null if the input couldn't be made safe.
     *
     * Examples:
     *   "src/main.py"           -> "src/main.py"
     *   "/abs/path/file.txt"    -> "abs/path/file.txt"
     *   "../etc/passwd"         -> null  (rejected)
     *   "a/b/../c/d"            -> null  (rejected anywhere)
     *   "a//b///c"              -> "a/b/c"
     *   "C:\\Users\\file.txt"   -> "C/Users/file.txt"
     */
    fun sanitizePath(raw: String): String? {
        if (raw.isBlank()) return null
        // Normalize separators and drop leading slash/whitespace.
        val normalized = raw
            .replace('\\', '/')
            .trim()
            .trimStart('/')
        if (normalized.isEmpty()) return null

        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (segments.size > 10) return null  // suspiciously deep

        val safeSegments = mutableListOf<String>()
        for (seg in segments) {
            when (seg) {
                "." -> continue  // current-dir reference, drop
                ".." -> return null  // path traversal attempt, refuse
                else -> {
                    val cleaned = seg
                        .replace(Regex("""[<>:"|?*\x00-\x1f]"""), "_")
                        .trim()
                        .take(120)
                    if (cleaned.isBlank()) return null
                    safeSegments.add(cleaned)
                }
            }
        }
        if (safeSegments.isEmpty()) return null

        val result = safeSegments.joinToString("/")
        if (result.length > 500) return null
        return result
    }

    private fun mimeFor(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "kt", "kts" -> "text/x-kotlin"
                "py", "pyx" -> "text/x-python"
                "rs" -> "text/x-rust"
                "go" -> "text/x-go"
                "swift" -> "text/x-swift"
                "ts", "tsx" -> "text/typescript"
                "yaml", "yml" -> "application/x-yaml"
                "toml" -> "application/toml"
                "md" -> "text/markdown"
                else -> "text/plain"
            }
    }
}
