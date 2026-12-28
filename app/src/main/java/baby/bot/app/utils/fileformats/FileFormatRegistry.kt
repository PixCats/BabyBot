package baby.bot.app.utils.fileformats

/**
 * Single source of truth for "which handler handles which file".
 *
 * Lookup priority:
 *   1. Extension match (most reliable - file pickers always preserve them)
 *   2. MIME type match (fallback when extension is missing or generic)
 *   3. text MIME prefix -> PlainTextHandler (catches text/csv etc. that
 *      we didn't list explicitly)
 *
 * Returns null if no handler matches - caller should report unsupported.
 */
object FileFormatRegistry {

    /**
     * Order matters here only for documentation; lookup is map-based and
     * O(1). The list reflects roughly "most common attachments first".
     */
    private val handlers: List<FileFormatHandler> = listOf(
        PdfHandler(),
        DocxHandler(),
        XlsxHandler(),
        PptxHandler(),
        PlainTextHandler()  // last because its extension list is the longest
    )

    /**
     * Built once at object init. Maps each extension string (lowercase, no
     * dot) to the handler that owns it.
     *
     * If two handlers ever claim the same extension, the LATER one wins
     * (last write to the map). Today no overlap exists; if it ever does
     * we'll see it in tests.
     */
    private val byExtension: Map<String, FileFormatHandler> by lazy {
        val map = mutableMapOf<String, FileFormatHandler>()
        handlers.forEach { handler ->
            handler.extensions.forEach { ext -> map[ext.lowercase()] = handler }
        }
        map
    }

    private val byMimeType: Map<String, FileFormatHandler> by lazy {
        val map = mutableMapOf<String, FileFormatHandler>()
        handlers.forEach { handler ->
            handler.mimeTypes.forEach { mime -> map[mime.lowercase()] = handler }
        }
        map
    }

    /**
     * Find a handler for the given file. Tries extension first, then MIME.
     * Returns null if nothing matches.
     */
    fun findHandler(fileName: String, mimeType: String?): FileFormatHandler? {
        // Extract extension from filename (lowercase, no dot, empty if none)
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            byExtension[ext]?.let { return it }
        }

        if (mimeType != null) {
            val mt = mimeType.lowercase()
            byMimeType[mt]?.let { return it }

            // text/* prefix catches text/css, text/html, text/csv, etc
            // that we didn't list explicitly. PlainTextHandler is the
            // catch-all for anything textual.
            if (mt.startsWith("text/")) {
                return handlers.firstOrNull { it is PlainTextHandler }
            }
        }

        return null
    }

    /**
     * Returns true if we recognize the file as something we can read at
     * all. Used by the attachment-picker UI to validate before opening
     * the read pipeline.
     */
    fun isSupported(fileName: String, mimeType: String?): Boolean {
        return findHandler(fileName, mimeType) != null
    }

    /**
     * Human-readable list of supported formats - used in error messages.
     * Returns something like "PDF, Word document, Excel spreadsheet, ..."
     */
    fun describeSupported(): String {
        return handlers.joinToString(", ") { it.name }
    }
}