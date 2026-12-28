package baby.bot.app.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log

/**
 * Persistent Storage-Access-Framework grant on the Downloads/BabyBot
 * folder - the Play-policy-compliant replacement for the removed
 * MANAGE_EXTERNAL_STORAGE permission.
 *
 * How it works: the user picks the folder ONCE via the system folder
 * picker (ACTION_OPEN_DOCUMENT_TREE, surfaced from Settings). We take a
 * persistable read/write URI permission on that tree and remember the
 * tree URI in SharedPreferences. From then on - across app restarts and
 * device reboots - BabyBot can list, read, write, and delete EVERY file
 * in that folder, including files dropped there by a file manager, a PC
 * transfer, other apps, or a previous install. None of that is visible
 * through MediaStore (which only shows files THIS install created).
 *
 * No manifest permission, no Play Console declaration - SAF is the
 * mechanism Google's own policy text tells apps to use instead of
 * All Files Access.
 *
 * Implementation note: everything is raw DocumentsContract rather than
 * the androidx DocumentFile helper, so no new gradle dependency is
 * needed. The price is manual tree walking - documented inline.
 */
object SafFolderManager {

    private const val TAG = "SafFolderManager"
    private const val PREFS = "saf_folder"
    private const val KEY_TREE_URI = "tree_uri"

    /**
     * Named tree slots. The original single grant (Downloads/BabyBot)
     * keeps the legacy preference key so existing grants survive the
     * update; additional purposes get their own keys.
     */
    const val TREE_BABYBOT = KEY_TREE_URI          // Downloads/BabyBot (files)
    // TREE_DCIM removed 2026-06-13 - the only consumer was the screenshot
    // detector, which Modifier.contentReceiver superseded.
    // TREE_PICTURES (Samsung screenshots) removed 2026-06-13 - Gboard's
    // OnReceiveContentListener handles the screenshot-suggestion flow
    // natively, so no SAF tree on Pictures is needed any more.

    // ------------------------------------------------------------------
    // Grant lifecycle
    // ------------------------------------------------------------------

    /**
     * The persisted tree URI, but ONLY if the system still honours the
     * grant. The user can revoke a SAF permission from system settings
     * at any time, and uninstalling+reinstalling clears all grants - so
     * the preference alone proves nothing; the cross-check against
     * contentResolver.persistedUriPermissions is what makes this
     * trustworthy.
     */
    fun grantedTreeUri(ctx: Context, key: String = TREE_BABYBOT): Uri? {
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        val uri = Uri.parse(saved)
        val live = ctx.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        return if (live) uri else null
    }

    fun isGranted(ctx: Context, key: String = TREE_BABYBOT): Boolean = grantedTreeUri(ctx, key) != null

    /**
     * Call from the OpenDocumentTree activity-result with the URI the
     * user picked. Takes the persistable permission (this is the step
     * that makes the grant survive reboots) and remembers the tree.
     */
    fun persistGrant(ctx: Context, treeUri: Uri, key: String = TREE_BABYBOT) {
        ctx.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, treeUri.toString()).apply()
        Log.d(TAG, "persisted folder grant [$key]: $treeUri")
    }

    fun releaseGrant(ctx: Context, key: String = TREE_BABYBOT) {
        grantedTreeUri(ctx, key)?.let { uri ->
            try {
                ctx.contentResolver.releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Already revoked from system settings - nothing to do.
            }
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(key).apply()
    }

    /**
     * Initial URI for the picker so it opens ALREADY POINTING at
     * Download/BabyBot - the user just taps "Use this folder" instead
     * of navigating. Android refuses to grant the Download ROOT, but
     * subfolders like Download/BabyBot are grantable.
     */
    fun pickerInitialUri(path: String = "Download/BabyBot"): Uri =
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:$path"
        )

    // ------------------------------------------------------------------
    // Tree operations (raw DocumentsContract)
    // ------------------------------------------------------------------

    /** One entry from a tree listing. */
    data class Entry(
        /** Path relative to the granted folder, e.g. "notes.md" or "src/main.py". */
        val relativePath: String,
        val documentUri: Uri,
        val sizeBytes: Long,
        val lastModified: Long,
        val isDirectory: Boolean,
    )

    /**
     * Recursively list everything under the granted tree. Directories
     * are included (so callers can show structure) but carry size 0.
     * Returns null when no grant is live.
     */
    fun listAll(ctx: Context, key: String = TREE_BABYBOT): List<Entry>? {
        val tree = grantedTreeUri(ctx, key) ?: return null
        val rootDocId = DocumentsContract.getTreeDocumentId(tree)
        val out = mutableListOf<Entry>()
        listInto(ctx, tree, rootDocId, prefix = "", out = out, depth = 0)
        return out
    }

    /**
     * List the contents of a SPECIFIC subfolder under the granted tree.
     * Pass an empty string for the root. Recursive within the subfolder
     * itself. Returns null when the grant is missing or the subfolder
     * doesn't exist - so the caller can fall through to filesystem.
     * Use this when something only cares about one subtree (the email
     * template loader scanning Download/BabyBot/templates/, say) -
     * cheaper than listAll for the whole grant.
     */
    fun listSubfolder(
        ctx: Context,
        subfolderRelativePath: String,
        key: String = TREE_BABYBOT
    ): List<Entry>? {
        val tree = grantedTreeUri(ctx, key) ?: return null
        val startDocId = if (subfolderRelativePath.isBlank()) {
            DocumentsContract.getTreeDocumentId(tree)
        } else {
            findDocumentIdInTree(ctx, tree, subfolderRelativePath) ?: return null
        }
        val out = mutableListOf<Entry>()
        // Pass the subfolder path as the prefix so returned entries
        // carry full relative paths from the GRANT root, consistent
        // with listAll - callers can hand the path straight to read().
        val prefix = subfolderRelativePath.trim('/').trim()
        listInto(ctx, tree, startDocId, prefix = prefix, out = out, depth = 0)
        return out
    }

    /**
     * Walk the tree segment-by-segment and return the document ID of
     * the named folder (not the URI). Used by listSubfolder to start
     * its recursion at the right point without re-walking from root.
     * Mid-path non-folder segments fail.
     */
    private fun findDocumentIdInTree(ctx: Context, tree: Uri, relativePath: String): String? {
        var parentDocId = DocumentsContract.getTreeDocumentId(tree)
        val segments = relativePath.split('/').filter { it.isNotBlank() }
        for (segment in segments) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
            val proj = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            var foundDocId: String? = null
            try {
                ctx.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        if (c.getString(1)?.equals(segment, ignoreCase = true) == true) {
                            if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                                foundDocId = c.getString(0)
                            }
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "findDocumentIdInTree failed: ${e.message}")
                return null
            }
            parentDocId = foundDocId ?: return null
        }
        return parentDocId
    }

    /**
     * Given an arbitrary document URI obtained from elsewhere (the
     * system picker, an attachment in a chat), return the URI of the
     * folder that CONTAINS it - but ONLY if that URI lives under one of
     * our persisted tree grants. Otherwise null.
     *
     * Used by the attachment-save path: when a user attaches a file
     * from a folder BabyBot has access to, we want to save BabyBot's
     * edits back to THAT folder, not the default Downloads/BabyBot.
     */
    fun parentTreeFolderOf(ctx: Context, documentUri: Uri): Uri? {
        // The grant URIs are TREE URIs (DocumentsContract.isTreeUri).
        // A child document URI built from a tree is recognizable by
        // containing the tree's document id as a prefix in its path
        // segments. We just check each persisted grant.
        val candidates = ctx.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri }
        val uriStr = documentUri.toString()
        return candidates.firstOrNull { tree ->
            // Both URIs come from the same provider authority (e.g.
            // com.android.externalstorage.documents). The tree URI's
            // string is a strict prefix of any child built from it via
            // buildDocumentUriUsingTree.
            uriStr.startsWith(tree.toString().substringBeforeLast("/tree/") + "/tree/" +
                    Uri.encode(DocumentsContract.getTreeDocumentId(tree)) + "/document/")
        }
    }

    private fun listInto(
        ctx: Context,
        tree: Uri,
        parentDocId: String,
        prefix: String,
        out: MutableList<Entry>,
        depth: Int,
    ) {
        // Defensive depth cap: a symlinked or pathological tree must not
        // recurse forever. 6 levels is far beyond anything BabyBot creates.
        if (depth > 6) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        try {
            ctx.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val docId = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val modified = if (c.isNull(4)) 0L else c.getLong(4)
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    out.add(
                        Entry(
                            relativePath = rel,
                            documentUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId),
                            sizeBytes = size,
                            lastModified = modified,
                            isDirectory = isDir,
                        )
                    )
                    if (isDir) listInto(ctx, tree, docId, rel, out, depth + 1)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "listInto failed at '$prefix': ${e.message}")
        }
    }

    /**
     * Resolve a relative path ("notes.md", "src/main.py") to its
     * document URI by walking the tree one segment at a time. Display
     * names are matched case-insensitively because FAT/exFAT cards are
     * case-insensitive and users type names from memory.
     * Returns null if the grant is missing or the path doesn't exist.
     */
    fun findDocument(ctx: Context, relativePath: String): Uri? {
        val tree = grantedTreeUri(ctx) ?: return null
        var parentDocId = DocumentsContract.getTreeDocumentId(tree)
        val segments = relativePath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        for ((i, segment) in segments.withIndex()) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
            val proj = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            var foundDocId: String? = null
            var foundIsDir = false
            try {
                ctx.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        if (c.getString(1)?.equals(segment, ignoreCase = true) == true) {
                            foundDocId = c.getString(0)
                            foundIsDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "findDocument query failed: ${e.message}")
                return null
            }
            val docId = foundDocId ?: return null
            val isLast = i == segments.size - 1
            if (isLast) {
                return DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            }
            if (!foundIsDir) return null  // mid-path segment isn't a folder
            parentDocId = docId
        }
        return null
    }

    /**
     * Find a document anywhere in the named tree by DISPLAY NAME alone.
     * Built for the picker-to-original bridge: the photo picker serves
     * GPS-redacted bytes, but it does reveal the file's display name -
     * which we can locate in a granted DCIM tree and read the ORIGINAL
     * with full EXIF. Breadth-limited recursive walk; a camera folder
     * with a few thousand photos resolves in one cursor pass per
     * directory. Returns null when the grant is absent or no file with
     * that name exists in the tree.
     */
    fun findDocumentByName(ctx: Context, key: String, displayName: String): Uri? {
        val tree = grantedTreeUri(ctx, key) ?: return null
        return findByNameIn(ctx, tree, DocumentsContract.getTreeDocumentId(tree), displayName, 0)
    }

    private fun findByNameIn(
        ctx: Context,
        tree: Uri,
        parentDocId: String,
        displayName: String,
        depth: Int,
    ): Uri? {
        if (depth > 4) return null
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val subdirs = mutableListOf<String>()
        try {
            ctx.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val docId = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    if (!isDir && name.equals(displayName, ignoreCase = true)) {
                        return DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                    }
                    if (isDir) subdirs.add(docId)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "findByNameIn failed: ${e.message}")
            return null
        }
        for (d in subdirs) {
            findByNameIn(ctx, tree, d, displayName, depth + 1)?.let { return it }
        }
        return null
    }

    /** Size of a document in bytes, or -1 when unknown. */
    fun documentSize(ctx: Context, documentUri: Uri): Long = try {
        ctx.contentResolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_SIZE),
            null, null, null
        )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
    } catch (_: Exception) { -1L }

    /** Read up to [cap] bytes. Returns bytes + whether the file was truncated, or null on failure. */
    fun readBytes(ctx: Context, documentUri: Uri, cap: Int): Pair<ByteArray, Boolean>? = try {
        val size = documentSize(ctx, documentUri)
        ctx.contentResolver.openInputStream(documentUri)?.use { stream ->
            val buf = ByteArray(cap)
            var total = 0
            while (total < cap) {
                val n = stream.read(buf, total, cap - total)
                if (n <= 0) break
                total += n
            }
            buf.copyOf(total) to (size > cap)
        }
    } catch (e: Exception) {
        Log.w(TAG, "readBytes failed: ${e.message}")
        null
    }

    /** Overwrite an existing document's content in place. Returns true on success. */
    fun overwrite(ctx: Context, documentUri: Uri, bytes: ByteArray): Boolean = try {
        // "wt" = write + truncate. Without the truncate flag, writing
        // fewer bytes than the old length leaves the tail of the old
        // content appended to the new - silent corruption.
        ctx.contentResolver.openOutputStream(documentUri, "wt")?.use { it.write(bytes) } != null
    } catch (e: Exception) {
        Log.w(TAG, "overwrite failed: ${e.message}")
        false
    }

    /** Delete a document. Returns true on success. */
    fun delete(ctx: Context, documentUri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(ctx.contentResolver, documentUri)
    } catch (e: Exception) {
        Log.w(TAG, "delete failed: ${e.message}")
        false
    }
}
