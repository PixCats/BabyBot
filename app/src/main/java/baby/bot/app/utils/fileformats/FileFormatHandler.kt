package baby.bot.app.utils.fileformats

import java.io.InputStream
import java.io.OutputStream

/**
 * Single contract for handling a file format - both reading (extracting text
 * for the LLM to consume) and writing (generating a file from LLM output).
 *
 * One implementation per format: PlainText, Docx, Xlsx, Pptx, Pdf.
 *
 * # Why one interface for read AND write
 *
 * Format knowledge lives in one place per format. When we add write support
 * later, we don't have to re-discover what extensions / MIME types / parsing
 * quirks belong to a given format - it's already on the handler.
 *
 * # Today vs later
 *
 * - extract() is implemented today across all formats
 * - write() is stubbed today (returns Unsupported); we build it out as
 *   editing/generation features land. The interface is in place so the
 *   dispatch layer is final.
 *
 * # Why InputStream / OutputStream not byte arrays
 *
 * PDFs and large XLSX files can be tens of MB. Streaming avoids pulling
 * the whole file into memory. The handlers can buffer internally where
 * the parsing API requires it (POI/PdfBox both want streams or random-
 * access files - InputStream gives us flexibility).
 */
interface FileFormatHandler {

    /**
     * Extensions this handler claims (lowercase, no dot). Used by the
     * registry to dispatch incoming files. Each handler must list at
     * least one; registry guarantees no two handlers claim the same
     * extension.
     */
    val extensions: Set<String>

    /**
     * MIME types this handler also claims, in addition to extensions.
     * Used as a secondary signal when the file picker returns an
     * unhelpful filename ("file.bin") but a clean MIME type
     * ("application/pdf"). Optional - many handlers leave this empty
     * if extension matching is reliable enough.
     */
    val mimeTypes: Set<String> get() = emptySet()

    /**
     * Pull text content out of the file, ready for inclusion in an LLM
     * prompt. Returns ExtractResult.Success on happy path with the text
     * plus metadata about whether truncation happened.
     *
     * Implementations should:
     *  - Read up to maxChars characters, truncate cleanly past that
     *  - Preserve reading order where possible (paragraphs in DOCX,
     *    rows top-to-bottom in XLSX, slides in PPTX, page order in PDF)
     *  - Strip non-text content (images, embedded objects, formulas)
     *  - Return Failure with a human-readable reason on parse errors
     *
     * The InputStream is consumed but NOT closed by this method - the
     * caller owns the stream lifecycle. This lets the caller wrap with
     * `.use { }` blocks idiomatically.
     */
    fun extract(input: InputStream, fileName: String, maxChars: Int): ExtractResult

    /**
     * Generate a file from text content. NOT IMPLEMENTED for most formats
     * today - returns WriteResult.Unsupported by default. Override when
     * adding write support for a specific format.
     *
     * The structure of `content` will evolve: today it's just plain text
     * for the formats that support write (only PlainText for now). When
     * we add rich generation we'll likely change this to a sealed type
     * with paragraph/heading/table/image variants.
     */
    fun write(content: WriteContent, output: OutputStream): WriteResult =
        WriteResult.Unsupported("Writing $name files is not yet supported.")

    /** Display name for the format - used in error messages. */
    val name: String
}

/**
 * Result of extracting text from a file.
 */
sealed class ExtractResult {
    data class Success(
        /** The extracted text, ready to feed an LLM. */
        val text: String,
        /** True if the source file had more content than fit within maxChars. */
        val truncated: Boolean,
        /** Number of pages/sheets/slides in the source, if applicable. Null for plain text. */
        val pageCount: Int? = null
    ) : ExtractResult()

    data class Failure(val reason: String) : ExtractResult()
}

/**
 * Content to write out. Plain text wrapper today; will grow into a richer
 * structured type when we add formatted output.
 */
data class WriteContent(
    /** The text content. For plain-text formats, this is the file body. */
    val text: String,
    /**
     * Optional title/heading if the format supports document properties
     * (DOCX has a title field, XLSX has a sheet name, etc).
     */
    val title: String? = null
)

/**
 * Result of writing a file.
 */
sealed class WriteResult {
    /** File was written successfully. */
    data object Success : WriteResult()
    /** This handler doesn't support writing yet. */
    data class Unsupported(val reason: String) : WriteResult()
    /** Writing was attempted but failed. */
    data class Failure(val reason: String) : WriteResult()
}
