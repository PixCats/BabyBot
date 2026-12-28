package baby.bot.app.utils.fileformats

import java.io.InputStream
import java.io.OutputStream

/**
 * Plain text and text-like files. The widest catchment of all handlers -
 * covers source code, config, markup, data, etc. Anything that opens
 * meaningfully in a text editor.
 *
 * # Binary sniff
 *
 * The extension list is permissive (~80 extensions) but that doesn't
 * guarantee the file IS text - somebody could have ".txt" on a binary
 * blob. We check for null bytes in the first 8KB; text files don't have
 * these, binary files almost always do. This catches misclassified files
 * before we hand garbage to the LLM.
 *
 * # Why no separate handlers per code language
 *
 * The LLM doesn't need us to label content as Kotlin vs Python. It can
 * tell from the syntax. So one handler covers all text-shaped formats.
 * The format-specific handlers (Docx, Xlsx, etc) are for cases where
 * the bytes themselves aren't human-readable text.
 */
class PlainTextHandler : FileFormatHandler {

    override val name = "Plain text"

    override val extensions: Set<String> = setOf(
        // Plain text and notes
        "txt", "md", "markdown", "rst", "log",
        // Configuration
        "json", "yaml", "yml", "toml", "ini", "conf", "config", "properties", "env",
        // Web
        "html", "htm", "xml", "svg", "css", "scss", "sass", "less",
        // Data
        "csv", "tsv",
        // Code - Kotlin / Java family
        "kt", "kts", "java", "scala", "groovy",
        // Code - Python family
        "py", "pyx", "pyi",
        // Code - JS family
        "js", "jsx", "ts", "tsx", "mjs", "cjs",
        // Code - Other languages
        "rb", "go", "rs", "swift",
        "c", "h", "cpp", "cc", "cxx", "hpp", "hxx", "m", "mm",
        "cs", "fs", "vb",
        "php", "lua", "pl", "r", "dart",
        // Code - Shell
        "sh", "bash", "zsh", "fish", "ps1", "bat", "cmd",
        // Code - Query / data
        "sql", "graphql", "gql", "proto",
        // Build files
        "gradle", "cmake", "make", "makefile", "dockerfile",
        // Misc text
        "tex", "bib", "diff", "patch"
    )

    override val mimeTypes: Set<String> = setOf(
        "application/json",
        "application/xml",
        "application/javascript"
        // text/* is handled by prefix check in registry, not listed here
    )

    override fun extract(input: InputStream, fileName: String, maxChars: Int): ExtractResult {
        return try {
            val bytes = input.readBytes()

            // Binary sniff: if the first 8KB contains a null byte, this is
            // almost certainly binary content with a misleading extension.
            // Real text files (any encoding we care about) don't contain
            // null bytes naturally.
            val sniffSize = minOf(bytes.size, 8192)
            for (i in 0 until sniffSize) {
                if (bytes[i] == 0.toByte()) {
                    return ExtractResult.Failure(
                        "$fileName looks like a binary file - can't read as text."
                    )
                }
            }

            val full = bytes.toString(Charsets.UTF_8)
            val (text, truncated) = if (full.length > maxChars) {
                full.substring(0, maxChars) to true
            } else {
                full to false
            }
            ExtractResult.Success(text = text, truncated = truncated)
        } catch (e: Exception) {
            ExtractResult.Failure("Couldn't read $fileName: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Plain text writes are trivial - just dump UTF-8 bytes. This is the
     * one format where write IS implemented today, because the existing
     * FileWriter already handles plain text writes for create_file.
     */
    override fun write(content: WriteContent, output: OutputStream): WriteResult {
        return try {
            output.write(content.text.toByteArray(Charsets.UTF_8))
            output.flush()
            WriteResult.Success
        } catch (e: Exception) {
            WriteResult.Failure("Failed to write file: ${e.message ?: "unknown error"}")
        }
    }
}
