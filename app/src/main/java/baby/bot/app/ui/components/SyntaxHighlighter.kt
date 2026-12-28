package baby.bot.app.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import baby.bot.app.ui.theme.CodeColors
import baby.bot.app.ui.theme.CodeLanguage

/**
 * Pure-Kotlin syntax highlighter.
 *
 * Design notes:
 * - No external library. Just regex-based tokenization with per-language
 *   keyword sets. Keeps the APK small and avoids transitive deps.
 * - Output is an AnnotatedString that Compose's BasicTextField accepts
 *   natively. We DO NOT mutate the underlying text - styling only.
 * - Performance: tokenizers all run in O(n) over the text. For files up
 *   to ~5000 lines this completes in a few ms on a mid-range phone. The
 *   editor debounces calls to highlight() so we don't re-tokenize on
 *   every keystroke; see FileEditorScreen.
 * - We highlight in a single pass that finds non-overlapping token spans
 *   and applies the best style. Untouched chars get the default style.
 *
 * Languages NOT in CodeLanguage are NOT called - the editor falls back to
 * plain rendering via highlight(text, CodeLanguage.PLAIN).
 */
object SyntaxHighlighter {

    private data class Token(val start: Int, val end: Int, val color: Color, val italic: Boolean = false)

    /**
     * Public entrypoint. Returns an AnnotatedString with per-token styling.
     * If language is PLAIN or unrecognised, returns the text wrapped in
     * the default-color style (no parsing work done).
     */
    fun highlight(text: String, language: CodeLanguage): AnnotatedString {
        if (language == CodeLanguage.PLAIN) {
            return AnnotatedString(text, SpanStyle(color = CodeColors.Default))
        }
        val tokens = when (language) {
            CodeLanguage.PYTHON       -> tokenizeBraceFamily(text, PYTHON_KEYWORDS, PYTHON_CONSTANTS, lineComment = "#", blockComment = null)
            CodeLanguage.JAVASCRIPT,
            CodeLanguage.TYPESCRIPT   -> tokenizeBraceFamily(text, JS_KEYWORDS, JS_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.KOTLIN       -> tokenizeBraceFamily(text, KOTLIN_KEYWORDS, KOTLIN_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.JAVA         -> tokenizeBraceFamily(text, JAVA_KEYWORDS, JAVA_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.GO           -> tokenizeBraceFamily(text, GO_KEYWORDS, GO_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.RUST         -> tokenizeBraceFamily(text, RUST_KEYWORDS, RUST_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.SWIFT        -> tokenizeBraceFamily(text, SWIFT_KEYWORDS, SWIFT_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.C,
            CodeLanguage.CPP          -> tokenizeBraceFamily(text, C_KEYWORDS, C_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.CSHARP       -> tokenizeBraceFamily(text, CSHARP_KEYWORDS, JAVA_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.SCALA        -> tokenizeBraceFamily(text, SCALA_KEYWORDS, JS_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.DART         -> tokenizeBraceFamily(text, DART_KEYWORDS, JS_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.RUBY         -> tokenizeBraceFamily(text, RUBY_KEYWORDS, RUBY_CONSTANTS, lineComment = "#", blockComment = null)
            CodeLanguage.SHELL        -> tokenizeShell(text)
            CodeLanguage.SQL          -> tokenizeBraceFamily(text, SQL_KEYWORDS, SQL_CONSTANTS, lineComment = "--", blockComment = "/*" to "*/", caseInsensitiveKeywords = true)
            CodeLanguage.JSON         -> tokenizeJson(text)
            CodeLanguage.YAML         -> tokenizeYaml(text)
            CodeLanguage.TOML         -> tokenizeToml(text)
            CodeLanguage.XML,
            CodeLanguage.HTML         -> tokenizeMarkup(text)
            CodeLanguage.CSS          -> tokenizeCss(text)
            CodeLanguage.MARKDOWN     -> tokenizeMarkdown(text)
            CodeLanguage.DOCKERFILE   -> tokenizeDockerfile(text)
            CodeLanguage.GRADLE       -> tokenizeBraceFamily(text, KOTLIN_KEYWORDS + GRADLE_EXTRA_KEYWORDS, KOTLIN_CONSTANTS, lineComment = "//", blockComment = "/*" to "*/")
            CodeLanguage.PROPERTIES,
            CodeLanguage.INI,
            CodeLanguage.CONF,
            CodeLanguage.ENV          -> tokenizeIni(text)
            CodeLanguage.GITIGNORE    -> tokenizeGitignore(text)
            CodeLanguage.PLAIN        -> emptyList()
        }
        return buildStyled(text, tokens)
    }

    // ----- Builder: applies non-overlapping tokens, fills gaps with default color -----

    private fun buildStyled(text: String, tokens: List<Token>): AnnotatedString {
        // Sort by start, drop any zero-width or overlapping entries by
        // taking the earliest one wins (tokens should already be non-
        // overlapping by construction, but defensive).
        val sorted = tokens.filter { it.end > it.start }.sortedBy { it.start }
        return buildAnnotatedString {
            var cursor = 0
            for (tk in sorted) {
                if (tk.start < cursor) continue  // skip overlap
                if (tk.start > cursor) {
                    withStyle(SpanStyle(color = CodeColors.Default)) {
                        append(text.substring(cursor, tk.start))
                    }
                }
                val style = if (tk.italic) SpanStyle(color = tk.color, fontStyle = FontStyle.Italic)
                            else SpanStyle(color = tk.color)
                withStyle(style) {
                    append(text.substring(tk.start, tk.end))
                }
                cursor = tk.end
            }
            if (cursor < text.length) {
                withStyle(SpanStyle(color = CodeColors.Default)) {
                    append(text.substring(cursor))
                }
            }
        }
    }

    // ===== BRACE-FAMILY TOKENIZER (C-likes, Python, Ruby - all share shape) =====

    private fun tokenizeBraceFamily(
        text: String,
        keywords: Set<String>,
        constants: Set<String>,
        lineComment: String,
        blockComment: Pair<String, String>?,
        caseInsensitiveKeywords: Boolean = false
    ): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]

            // Block comment
            if (blockComment != null && text.startsWith(blockComment.first, i)) {
                val end = text.indexOf(blockComment.second, i + blockComment.first.length)
                val tokenEnd = if (end < 0) n else end + blockComment.second.length
                tokens += Token(i, tokenEnd, CodeColors.Comment, italic = true)
                i = tokenEnd
                continue
            }
            // Line comment
            if (text.startsWith(lineComment, i)) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            // String: double-quote, single-quote, backtick. Handle escape \" inside.
            // Triple-quoted Python/Kotlin strings: """ or ''' span multiple lines.
            if (c == '"' || c == '\'' || c == '`') {
                // Triple-quote check
                if (i + 2 < n && text[i + 1] == c && text[i + 2] == c) {
                    val end = findTripleQuoteEnd(text, i + 3, c)
                    tokens += Token(i, end, CodeColors.Strng)
                    i = end
                    continue
                }
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            // Number: 0x.., 0b.., decimals, scientific, suffixes
            if (c.isDigit() || (c == '.' && i + 1 < n && text[i + 1].isDigit())) {
                val end = readNumber(text, i)
                tokens += Token(i, end, CodeColors.Number)
                i = end
                continue
            }
            // Identifier / keyword / constant / function-call
            if (c.isLetter() || c == '_' || c == '$') {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end)
                val key = if (caseInsensitiveKeywords) word.lowercase() else word
                when {
                    key in keywords -> tokens += Token(i, end, CodeColors.Keyword)
                    key in constants -> tokens += Token(i, end, CodeColors.Constant)
                    // function call: identifier immediately followed by (
                    end < n && text[end] == '(' -> tokens += Token(i, end, CodeColors.Function)
                    // type-ish: starts with capital letter
                    word.isNotEmpty() && word[0].isUpperCase() -> tokens += Token(i, end, CodeColors.Type)
                    else -> { /* default - no token */ }
                }
                i = end
                continue
            }
            // Punctuation we dim slightly
            if (c in "(){}[];,") {
                tokens += Token(i, i + 1, CodeColors.Punct)
                i++
                continue
            }
            i++
        }
        return tokens
    }

    private fun findStringEnd(text: String, from: Int, quote: Char): Int {
        var i = from
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '\\' && i + 1 < n) { i += 2; continue }
            if (c == quote) return i + 1
            if (c == '\n') return i  // unterminated; stop at line end
            i++
        }
        return n
    }

    private fun findTripleQuoteEnd(text: String, from: Int, quote: Char): Int {
        var i = from
        val n = text.length
        while (i < n) {
            if (i + 2 < n && text[i] == quote && text[i + 1] == quote && text[i + 2] == quote) {
                return i + 3
            }
            i++
        }
        return n
    }

    private fun readNumber(text: String, from: Int): Int {
        var i = from
        val n = text.length
        // hex/binary/octal prefix
        if (i + 1 < n && text[i] == '0' && (text[i + 1] == 'x' || text[i + 1] == 'X')) {
            i += 2
            while (i < n && (text[i].isDigit() || text[i] in "abcdefABCDEF_")) i++
            // type suffix (L, u, etc.)
            while (i < n && text[i] in "uUlLfFdD") i++
            return i
        }
        if (i + 1 < n && text[i] == '0' && (text[i + 1] == 'b' || text[i + 1] == 'B')) {
            i += 2
            while (i < n && (text[i] == '0' || text[i] == '1' || text[i] == '_')) i++
            return i
        }
        while (i < n && (text[i].isDigit() || text[i] == '_')) i++
        // decimal point
        if (i < n && text[i] == '.' && i + 1 < n && text[i + 1].isDigit()) {
            i++
            while (i < n && (text[i].isDigit() || text[i] == '_')) i++
        }
        // exponent
        if (i < n && (text[i] == 'e' || text[i] == 'E')) {
            i++
            if (i < n && (text[i] == '+' || text[i] == '-')) i++
            while (i < n && text[i].isDigit()) i++
        }
        // suffix
        while (i < n && text[i] in "uUlLfFdD") i++
        return i
    }

    private fun readIdentifier(text: String, from: Int): Int {
        var i = from
        val n = text.length
        while (i < n && (text[i].isLetterOrDigit() || text[i] == '_' || text[i] == '$')) i++
        return i
    }

    // ===== SHELL =====
    // Shell has its own tokenizer because variables ($FOO, ${BAR}) and
    // command substitution ($(cmd) / `cmd`) need different treatment.

    private fun tokenizeShell(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        // shebang
        if (text.startsWith("#!")) {
            val end = text.indexOf('\n').let { if (it < 0) n else it }
            tokens += Token(0, end, CodeColors.Comment, italic = true)
            i = end
        }
        while (i < n) {
            val c = text[i]
            // Comment
            if (c == '#' && (i == 0 || text[i - 1].isWhitespace() || text[i - 1] == ';')) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            // Strings
            if (c == '"' || c == '\'') {
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            // Variable: $FOO, ${BAR}, $1
            if (c == '$' && i + 1 < n) {
                val nxt = text[i + 1]
                if (nxt == '{') {
                    val end = text.indexOf('}', i + 2).let { if (it < 0) n else it + 1 }
                    tokens += Token(i, end, CodeColors.Constant)
                    i = end
                    continue
                }
                if (nxt.isLetterOrDigit() || nxt == '_') {
                    var j = i + 1
                    while (j < n && (text[j].isLetterOrDigit() || text[j] == '_')) j++
                    tokens += Token(i, j, CodeColors.Constant)
                    i = j
                    continue
                }
            }
            // Number
            if (c.isDigit()) {
                val end = readNumber(text, i)
                tokens += Token(i, end, CodeColors.Number)
                i = end
                continue
            }
            // Keywords / commands
            if (c.isLetter() || c == '_') {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end)
                if (word in SHELL_KEYWORDS) {
                    tokens += Token(i, end, CodeColors.Keyword)
                } else if (word in SHELL_BUILTINS) {
                    tokens += Token(i, end, CodeColors.Function)
                }
                i = end
                continue
            }
            i++
        }
        return tokens
    }

    // ===== JSON =====
    // Two-color: keys (before :) get Meta, strings as values get Strng.
    // Numbers, true/false/null treated as constants.

    private fun tokenizeJson(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '"') {
                val end = findStringEnd(text, i + 1, '"')
                // Is this a key (next non-whitespace char is :) or a value?
                var look = end
                while (look < n && text[look].isWhitespace()) look++
                val isKey = look < n && text[look] == ':'
                tokens += Token(i, end, if (isKey) CodeColors.Meta else CodeColors.Strng)
                i = end
                continue
            }
            if (c.isDigit() || (c == '-' && i + 1 < n && text[i + 1].isDigit())) {
                val end = readNumber(text, if (c == '-') i + 1 else i)
                tokens += Token(i, end, CodeColors.Number)
                i = end
                continue
            }
            if (c.isLetter()) {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end)
                if (word == "true" || word == "false" || word == "null") {
                    tokens += Token(i, end, CodeColors.Constant)
                }
                i = end
                continue
            }
            if (c in "{}[]") {
                tokens += Token(i, i + 1, CodeColors.Punct)
            }
            i++
        }
        return tokens
    }

    // ===== YAML =====
    // Keys (start of line up to first :) are Meta. Strings, numbers,
    // true/false/null are constants. Comments with #.

    private fun tokenizeYaml(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var atLineStart = true
        var lineKeyConsumed = false
        while (i < n) {
            val c = text[i]
            if (c == '\n') {
                atLineStart = true
                lineKeyConsumed = false
                i++
                continue
            }
            if (atLineStart && c == ' ') { i++; continue }  // leading indent
            // Comment
            if (c == '#') {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            // Key detection: when at "logical start of value position" and we
            // haven't yet captured the key for this line, scan ahead to ':'.
            if (atLineStart && !lineKeyConsumed && (c.isLetterOrDigit() || c == '_' || c == '-' || c == '"' || c == '\'')) {
                // Find the colon-end on this line
                val lineEnd = text.indexOf('\n', i).let { if (it < 0) n else it }
                val colonIdx = text.indexOf(':', i).let { if (it < 0 || it > lineEnd) -1 else it }
                if (colonIdx > i) {
                    tokens += Token(i, colonIdx, CodeColors.Meta)
                    i = colonIdx
                    lineKeyConsumed = true
                    atLineStart = false
                    continue
                } else {
                    // List item or scalar continuation - skip key handling
                    atLineStart = false
                }
            }
            atLineStart = false
            // Strings
            if (c == '"' || c == '\'') {
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            // Number
            if (c.isDigit() || (c == '-' && i + 1 < n && text[i + 1].isDigit())) {
                val end = readNumber(text, if (c == '-') i + 1 else i)
                tokens += Token(i, end, CodeColors.Number)
                i = end
                continue
            }
            // true/false/null
            if (c.isLetter()) {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end).lowercase()
                if (word in YAML_CONSTANTS) tokens += Token(i, end, CodeColors.Constant)
                i = end
                continue
            }
            i++
        }
        return tokens
    }

    // ===== TOML =====

    private fun tokenizeToml(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var atLineStart = true
        while (i < n) {
            val c = text[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            if (atLineStart && c == ' ') { i++; continue }
            // Comment
            if (c == '#') {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            // Section header [foo] or [foo.bar]
            if (atLineStart && c == '[') {
                val end = text.indexOf(']', i).let { if (it < 0) n else it + 1 }
                val endNl = text.indexOf('\n', i).let { if (it < 0) n else it }
                val realEnd = minOf(end, endNl)
                tokens += Token(i, realEnd, CodeColors.Meta)
                i = realEnd
                atLineStart = false
                continue
            }
            // Key detection: at line start, read to '='
            if (atLineStart && (c.isLetterOrDigit() || c == '_' || c == '-' || c == '"')) {
                val lineEnd = text.indexOf('\n', i).let { if (it < 0) n else it }
                val eqIdx = text.indexOf('=', i).let { if (it < 0 || it > lineEnd) -1 else it }
                if (eqIdx > i) {
                    tokens += Token(i, eqIdx, CodeColors.Meta)
                    i = eqIdx
                    atLineStart = false
                    continue
                }
            }
            atLineStart = false
            if (c == '"' || c == '\'') {
                // Triple-quoted toml string
                if (i + 2 < n && text[i + 1] == c && text[i + 2] == c) {
                    val end = findTripleQuoteEnd(text, i + 3, c)
                    tokens += Token(i, end, CodeColors.Strng)
                    i = end
                    continue
                }
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            if (c.isDigit() || (c == '-' && i + 1 < n && text[i + 1].isDigit())) {
                val end = readNumber(text, if (c == '-') i + 1 else i)
                tokens += Token(i, end, CodeColors.Number)
                i = end
                continue
            }
            if (c.isLetter()) {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end)
                if (word == "true" || word == "false") tokens += Token(i, end, CodeColors.Constant)
                i = end
                continue
            }
            i++
        }
        return tokens
    }

    // ===== XML / HTML =====
    // Tags get Tag color, attribute names get Attribute, values are Strings.
    // <!-- comments --> are Comment.

    private fun tokenizeMarkup(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            // Comments
            if (c == '<' && text.startsWith("<!--", i)) {
                val end = text.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            // Doctype / processing instruction
            if (c == '<' && i + 1 < n && (text[i + 1] == '!' || text[i + 1] == '?')) {
                val end = text.indexOf('>', i).let { if (it < 0) n else it + 1 }
                tokens += Token(i, end, CodeColors.Meta)
                i = end
                continue
            }
            // Tag open
            if (c == '<') {
                val tagEnd = text.indexOf('>', i).let { if (it < 0) n else it + 1 }
                tokenizeTagInterior(text, i, tagEnd, tokens)
                i = tagEnd
                continue
            }
            i++
        }
        return tokens
    }

    private fun tokenizeTagInterior(text: String, start: Int, end: Int, tokens: MutableList<Token>) {
        // Color '<', '</', '>', '/>'  as Punct; tag name as Tag; attr=value pairs.
        var i = start
        // Opening bracket(s)
        if (text[i] == '<') {
            val bEnd = if (i + 1 < end && text[i + 1] == '/') i + 2 else i + 1
            tokens += Token(i, bEnd, CodeColors.Punct)
            i = bEnd
        }
        // Tag name
        val nameStart = i
        while (i < end && (text[i].isLetterOrDigit() || text[i] == '-' || text[i] == '_' || text[i] == ':')) i++
        if (i > nameStart) tokens += Token(nameStart, i, CodeColors.Tag)
        // Attributes
        while (i < end) {
            val c = text[i]
            if (c == '>' || (c == '/' && i + 1 < end && text[i + 1] == '>')) {
                val len = if (c == '/') 2 else 1
                tokens += Token(i, i + len, CodeColors.Punct)
                i += len
                continue
            }
            if (c.isLetter() || c == '_' || c == ':') {
                val attrStart = i
                while (i < end && (text[i].isLetterOrDigit() || text[i] == '-' || text[i] == '_' || text[i] == ':')) i++
                tokens += Token(attrStart, i, CodeColors.Attribute)
                continue
            }
            if (c == '"' || c == '\'') {
                val sEnd = findStringEnd(text, i + 1, c).coerceAtMost(end)
                tokens += Token(i, sEnd, CodeColors.Strng)
                i = sEnd
                continue
            }
            i++
        }
    }

    // ===== CSS =====
    // selectors -> Tag/Meta, properties -> Attribute, values -> default with
    // strings/numbers/colors highlighted. Comments /* */.

    private fun tokenizeCss(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var inDecl = false  // inside { ... } block, expecting property: value;
        while (i < n) {
            val c = text[i]
            if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                val end = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            if (c == '{') { inDecl = true; tokens += Token(i, i + 1, CodeColors.Punct); i++; continue }
            if (c == '}') { inDecl = false; tokens += Token(i, i + 1, CodeColors.Punct); i++; continue }
            if (c == '"' || c == '\'') {
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            if (c == '#' && i + 1 < n && text[i + 1].isLetterOrDigit()) {
                // Hex color, or ID selector
                var j = i + 1
                while (j < n && (text[j].isLetterOrDigit() || text[j] == '-' || text[j] == '_')) j++
                tokens += Token(i, j, if (inDecl) CodeColors.Number else CodeColors.Meta)
                i = j
                continue
            }
            if (c.isDigit() || (c == '.' && i + 1 < n && text[i + 1].isDigit())) {
                val end = readNumber(text, i)
                // Include unit suffix (px, em, rem, %, vh, vw, deg, s, ms)
                var j = end
                while (j < n && (text[j].isLetter() || text[j] == '%')) j++
                tokens += Token(i, j, CodeColors.Number)
                i = j
                continue
            }
            if (c.isLetter() || c == '-' || c == '_') {
                val end = readCssIdent(text, i)
                tokens += Token(i, end, if (inDecl && propertyColonAhead(text, end)) CodeColors.Attribute else CodeColors.Default)
                i = end
                continue
            }
            i++
        }
        return tokens
    }

    private fun readCssIdent(text: String, from: Int): Int {
        var i = from
        val n = text.length
        while (i < n && (text[i].isLetterOrDigit() || text[i] == '-' || text[i] == '_')) i++
        return i
    }

    private fun propertyColonAhead(text: String, from: Int): Boolean {
        var i = from
        val n = text.length
        while (i < n && text[i] == ' ') i++
        return i < n && text[i] == ':'
    }

    // ===== MARKDOWN =====
    // Headings (#), bold (**), italic (*), inline code (`), code blocks (```),
    // links [text](url), bullets/numbered lists.

    private fun tokenizeMarkdown(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var atLineStart = true
        while (i < n) {
            val c = text[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            // Fenced code block ```
            if (atLineStart && text.startsWith("```", i)) {
                val end = text.indexOf("```", i + 3).let { if (it < 0) n else it + 3 }
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            // Heading
            if (atLineStart && c == '#') {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Meta)
                i = end
                atLineStart = false
                continue
            }
            // Bullet
            if (atLineStart && (c == '-' || c == '*' || c == '+') && i + 1 < n && text[i + 1] == ' ') {
                tokens += Token(i, i + 1, CodeColors.Keyword)
                i++
                atLineStart = false
                continue
            }
            // Numbered list "1. "
            if (atLineStart && c.isDigit()) {
                var j = i
                while (j < n && text[j].isDigit()) j++
                if (j < n && text[j] == '.' && j + 1 < n && text[j + 1] == ' ') {
                    tokens += Token(i, j + 1, CodeColors.Keyword)
                    i = j + 1
                    atLineStart = false
                    continue
                }
            }
            // Blockquote
            if (atLineStart && c == '>') {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            atLineStart = false
            // Inline code `..`
            if (c == '`') {
                val end = text.indexOf('`', i + 1).let { if (it < 0) n else it + 1 }
                // But don't cross a newline
                val nlEnd = text.indexOf('\n', i + 1).let { if (it < 0) n else it }
                val realEnd = minOf(end, nlEnd)
                tokens += Token(i, realEnd, CodeColors.Strng)
                i = realEnd
                continue
            }
            // Bold **..**  — clip at the next blank line (paragraph break)
            // so a stray ** later in the document doesn't paint everything
            // between as bold.
            if (c == '*' && i + 1 < n && text[i + 1] == '*') {
                val paraEnd = paragraphEnd(text, i + 2)
                val close = text.indexOf("**", i + 2).let { if (it < 0 || it >= paraEnd) -1 else it + 2 }
                if (close > 0) {
                    tokens += Token(i, close, CodeColors.Keyword)
                    i = close
                    continue
                }
                // No close in this paragraph — leave the ** as default
                // text rather than painting half the doc.
                i += 2
                continue
            }
            // Italic *..* (don't catch ** which we handled above) or _.._
            // Also clipped to the current paragraph for the same reason.
            if ((c == '*' || c == '_') && i + 1 < n && text[i + 1] != c && !text[i + 1].isWhitespace()) {
                val paraEnd = paragraphEnd(text, i + 1)
                val close = text.indexOf(c, i + 1).let { if (it < 0 || it >= paraEnd) -1 else it + 1 }
                if (close > i + 1) {
                    tokens += Token(i, close, CodeColors.Type, italic = true)
                    i = close
                    continue
                }
            }
            // Link [text](url)
            if (c == '[') {
                val txtEnd = text.indexOf(']', i + 1)
                if (txtEnd > i && txtEnd + 1 < n && text[txtEnd + 1] == '(') {
                    val urlEnd = text.indexOf(')', txtEnd + 2)
                    if (urlEnd > 0) {
                        tokens += Token(i, txtEnd + 1, CodeColors.Function)
                        tokens += Token(txtEnd + 1, urlEnd + 1, CodeColors.Strng)
                        i = urlEnd + 1
                        continue
                    }
                }
            }
            i++
        }
        return tokens
    }

    /**
     * Return the index of the end of the current paragraph starting from
     * [from]. A paragraph ends at the next blank line (\n\n) or at EOF.
     * Used by the markdown bold/italic tokenizers so an unclosed marker
     * doesn't paint half the document.
     */
    private fun paragraphEnd(text: String, from: Int): Int {
        val idx = text.indexOf("\n\n", from)
        return if (idx < 0) text.length else idx
    }

    // ===== DOCKERFILE =====
    private fun tokenizeDockerfile(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var atLineStart = true
        while (i < n) {
            val c = text[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            if (c == '#' && atLineStart) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            if (atLineStart && c.isLetter()) {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end).uppercase()
                if (word in DOCKERFILE_KEYWORDS) {
                    tokens += Token(i, end, CodeColors.Keyword)
                }
                i = end
                atLineStart = false
                continue
            }
            atLineStart = false
            if (c == '"' || c == '\'') {
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            if (c == '$') {
                if (i + 1 < n && text[i + 1] == '{') {
                    val end = text.indexOf('}', i + 2).let { if (it < 0) n else it + 1 }
                    tokens += Token(i, end, CodeColors.Constant)
                    i = end
                    continue
                }
                if (i + 1 < n && (text[i + 1].isLetterOrDigit() || text[i + 1] == '_')) {
                    var j = i + 1
                    while (j < n && (text[j].isLetterOrDigit() || text[j] == '_')) j++
                    tokens += Token(i, j, CodeColors.Constant)
                    i = j
                    continue
                }
            }
            i++
        }
        return tokens
    }

    // ===== INI / PROPERTIES / CONF / ENV =====
    // Section headers [foo], key=value (or key: value). # and ; as comments.

    private fun tokenizeIni(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var atLineStart = true
        while (i < n) {
            val c = text[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            if (atLineStart && (c == ' ' || c == '\t')) { i++; continue }
            if (atLineStart && (c == '#' || c == ';')) {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            if (atLineStart && c == '[') {
                val end = text.indexOf(']', i).let { if (it < 0) n else it + 1 }
                val nlEnd = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, minOf(end, nlEnd), CodeColors.Meta)
                i = minOf(end, nlEnd)
                atLineStart = false
                continue
            }
            if (atLineStart) {
                val nlEnd = text.indexOf('\n', i).let { if (it < 0) n else it }
                val eq1 = text.indexOf('=', i).let { if (it < 0 || it > nlEnd) -1 else it }
                val eq2 = text.indexOf(':', i).let { if (it < 0 || it > nlEnd) -1 else it }
                val eq = when {
                    eq1 > 0 && eq2 > 0 -> minOf(eq1, eq2)
                    eq1 > 0 -> eq1
                    eq2 > 0 -> eq2
                    else -> -1
                }
                if (eq > i) {
                    tokens += Token(i, eq, CodeColors.Meta)
                    i = eq
                    atLineStart = false
                    continue
                }
            }
            atLineStart = false
            if (c == '"' || c == '\'') {
                val end = findStringEnd(text, i + 1, c)
                tokens += Token(i, end, CodeColors.Strng)
                i = end
                continue
            }
            if (c.isDigit()) {
                val end = readNumber(text, i)
                tokens += Token(i, end, CodeColors.Number)
                i = end
                continue
            }
            if (c.isLetter()) {
                val end = readIdentifier(text, i)
                val word = text.substring(i, end).lowercase()
                if (word == "true" || word == "false" || word == "yes" || word == "no" || word == "null" || word == "none") {
                    tokens += Token(i, end, CodeColors.Constant)
                }
                i = end
                continue
            }
            i++
        }
        return tokens
    }

    // ===== .gitignore =====
    // Comments with #, negation with !, paths just default. Very simple.

    private fun tokenizeGitignore(text: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = text.length
        var atLineStart = true
        while (i < n) {
            val c = text[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            if (atLineStart && c == '#') {
                val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                tokens += Token(i, end, CodeColors.Comment, italic = true)
                i = end
                continue
            }
            if (atLineStart && c == '!') {
                tokens += Token(i, i + 1, CodeColors.Keyword)
                atLineStart = false
                i++
                continue
            }
            atLineStart = false
            i++
        }
        return tokens
    }

    // ===== KEYWORD TABLES =====

    private val PYTHON_KEYWORDS = setOf(
        "False", "None", "True", "and", "as", "assert", "async", "await", "break",
        "class", "continue", "def", "del", "elif", "else", "except", "finally",
        "for", "from", "global", "if", "import", "in", "is", "lambda", "nonlocal",
        "not", "or", "pass", "raise", "return", "try", "while", "with", "yield",
        "match", "case"
    )
    private val PYTHON_CONSTANTS = setOf("self", "cls", "__init__", "__name__", "__main__")

    private val JS_KEYWORDS = setOf(
        "abstract", "any", "as", "async", "await", "break", "case", "catch", "class",
        "const", "continue", "debugger", "default", "delete", "do", "else", "enum",
        "export", "extends", "finally", "for", "from", "function", "get", "if",
        "implements", "import", "in", "instanceof", "interface", "let", "new",
        "of", "package", "private", "protected", "public", "readonly", "return",
        "set", "static", "super", "switch", "this", "throw", "try", "type",
        "typeof", "var", "void", "while", "with", "yield"
    )
    private val JS_CONSTANTS = setOf("true", "false", "null", "undefined", "NaN", "Infinity")

    private val KOTLIN_KEYWORDS = setOf(
        "abstract", "actual", "annotation", "as", "break", "by", "catch", "class",
        "companion", "const", "constructor", "continue", "crossinline", "data",
        "delegate", "do", "dynamic", "else", "enum", "expect", "external", "field",
        "file", "final", "finally", "for", "fun", "get", "if", "import", "in",
        "infix", "init", "inline", "inner", "interface", "internal", "is", "lateinit",
        "noinline", "object", "open", "operator", "out", "override", "package",
        "param", "private", "property", "protected", "public", "receiver", "reified",
        "return", "sealed", "set", "setparam", "super", "suspend", "tailrec", "this",
        "throw", "try", "typealias", "typeof", "val", "var", "vararg", "when", "where",
        "while"
    )
    private val KOTLIN_CONSTANTS = setOf("true", "false", "null", "this", "super")

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "break", "case", "catch", "class", "const", "continue",
        "default", "do", "else", "enum", "extends", "final", "finally", "for", "goto",
        "if", "implements", "import", "instanceof", "interface", "native", "new",
        "package", "private", "protected", "public", "return", "static", "strictfp",
        "super", "switch", "synchronized", "this", "throw", "throws", "transient",
        "try", "void", "volatile", "while", "var", "yield", "record", "sealed",
        "non-sealed", "permits",
        "boolean", "byte", "char", "double", "float", "int", "long", "short"
    )
    private val JAVA_CONSTANTS = setOf("true", "false", "null", "this", "super")

    private val CSHARP_KEYWORDS = JAVA_KEYWORDS + setOf(
        "namespace", "using", "delegate", "event", "params", "ref", "out", "in",
        "async", "await", "var", "dynamic", "string", "object", "decimal"
    )

    private val GO_KEYWORDS = setOf(
        "break", "case", "chan", "const", "continue", "default", "defer", "else",
        "fallthrough", "for", "func", "go", "goto", "if", "import", "interface",
        "map", "package", "range", "return", "select", "struct", "switch", "type", "var",
        "bool", "byte", "complex64", "complex128", "error", "float32", "float64",
        "int", "int8", "int16", "int32", "int64", "rune", "string",
        "uint", "uint8", "uint16", "uint32", "uint64", "uintptr"
    )
    private val GO_CONSTANTS = setOf("true", "false", "nil", "iota")

    private val RUST_KEYWORDS = setOf(
        "as", "async", "await", "box", "break", "const", "continue", "crate", "do",
        "dyn", "else", "enum", "extern", "false", "final", "fn", "for", "if", "impl",
        "in", "let", "loop", "macro", "match", "mod", "move", "mut", "override",
        "priv", "pub", "ref", "return", "self", "Self", "static", "struct", "super",
        "trait", "true", "try", "type", "typeof", "union", "unsafe", "unsized", "use",
        "virtual", "where", "while", "yield",
        "bool", "char", "i8", "i16", "i32", "i64", "i128", "isize", "u8", "u16",
        "u32", "u64", "u128", "usize", "f32", "f64", "str", "String", "Vec"
    )
    private val RUST_CONSTANTS = setOf("true", "false", "None", "Some", "Ok", "Err")

    private val SWIFT_KEYWORDS = setOf(
        "associatedtype", "class", "deinit", "enum", "extension", "fileprivate",
        "func", "import", "init", "inout", "internal", "let", "open", "operator",
        "private", "protocol", "public", "rethrows", "static", "struct", "subscript",
        "typealias", "var", "break", "case", "continue", "default", "defer", "do",
        "else", "fallthrough", "for", "guard", "if", "in", "repeat", "return",
        "switch", "where", "while", "as", "catch", "false", "is", "nil", "self",
        "super", "throw", "throws", "true", "try"
    )
    private val SWIFT_CONSTANTS = setOf("true", "false", "nil", "self", "super")

    private val C_KEYWORDS = setOf(
        "auto", "break", "case", "char", "const", "continue", "default", "do",
        "double", "else", "enum", "extern", "float", "for", "goto", "if", "inline",
        "int", "long", "register", "restrict", "return", "short", "signed", "sizeof",
        "static", "struct", "switch", "typedef", "union", "unsigned", "void",
        "volatile", "while",
        // C++ extras
        "class", "namespace", "template", "typename", "public", "private", "protected",
        "virtual", "this", "new", "delete", "try", "catch", "throw", "auto",
        "constexpr", "noexcept", "nullptr", "operator", "using", "friend", "explicit",
        "mutable", "override", "final"
    )
    private val C_CONSTANTS = setOf("NULL", "true", "false", "nullptr")

    private val SCALA_KEYWORDS = setOf(
        "abstract", "case", "catch", "class", "def", "do", "else", "extends",
        "false", "final", "finally", "for", "forSome", "if", "implicit", "import",
        "lazy", "match", "new", "null", "object", "override", "package", "private",
        "protected", "return", "sealed", "super", "this", "throw", "trait", "try",
        "true", "type", "val", "var", "while", "with", "yield",
        "given", "extension", "using"
    )

    private val DART_KEYWORDS = setOf(
        "abstract", "as", "assert", "async", "await", "break", "case", "catch",
        "class", "const", "continue", "default", "deferred", "do", "dynamic",
        "else", "enum", "export", "extends", "extension", "external", "factory",
        "final", "finally", "for", "Function", "get", "hide", "if", "implements",
        "import", "in", "interface", "is", "late", "library", "mixin", "new",
        "null", "on", "operator", "part", "required", "rethrow", "return", "set",
        "show", "static", "super", "switch", "sync", "this", "throw", "true",
        "false", "try", "typedef", "var", "void", "while", "with", "yield",
        "int", "double", "bool", "String", "List", "Map", "Set", "var"
    )

    private val RUBY_KEYWORDS = setOf(
        "BEGIN", "END", "alias", "and", "begin", "break", "case", "class", "def",
        "defined?", "do", "else", "elsif", "end", "ensure", "false", "for", "if",
        "in", "module", "next", "nil", "not", "or", "redo", "rescue", "retry",
        "return", "self", "super", "then", "true", "undef", "unless", "until",
        "when", "while", "yield"
    )
    private val RUBY_CONSTANTS = setOf("true", "false", "nil", "self")

    private val SHELL_KEYWORDS = setOf(
        "if", "then", "else", "elif", "fi", "case", "esac", "for", "while", "do",
        "done", "in", "function", "return", "select", "until", "time", "exit",
        "break", "continue", "local", "export", "declare", "readonly", "trap",
        "unset"
    )
    private val SHELL_BUILTINS = setOf(
        "echo", "printf", "read", "cd", "pwd", "ls", "cp", "mv", "rm", "mkdir",
        "rmdir", "touch", "cat", "grep", "sed", "awk", "find", "chmod", "chown",
        "ln", "test", "kill", "ps", "wait", "exec", "source", "set", "eval"
    )

    private val SQL_KEYWORDS = setOf(
        "select", "from", "where", "and", "or", "not", "in", "like", "between",
        "is", "null", "as", "join", "inner", "left", "right", "full", "outer",
        "on", "group", "by", "having", "order", "asc", "desc", "limit", "offset",
        "insert", "into", "values", "update", "set", "delete", "create", "table",
        "drop", "alter", "add", "primary", "key", "foreign", "references", "index",
        "unique", "default", "constraint", "check", "view", "with", "case", "when",
        "then", "else", "end", "distinct", "union", "all", "exists", "count",
        "sum", "avg", "max", "min", "begin", "commit", "rollback", "transaction"
    )
    private val SQL_CONSTANTS = setOf("true", "false", "null")

    private val YAML_CONSTANTS = setOf("true", "false", "null", "yes", "no", "on", "off", "~")

    private val DOCKERFILE_KEYWORDS = setOf(
        "FROM", "RUN", "CMD", "LABEL", "MAINTAINER", "EXPOSE", "ENV", "ADD",
        "COPY", "ENTRYPOINT", "VOLUME", "USER", "WORKDIR", "ARG", "ONBUILD",
        "STOPSIGNAL", "HEALTHCHECK", "SHELL", "AS"
    )

    private val GRADLE_EXTRA_KEYWORDS = setOf(
        "plugins", "id", "version", "apply", "android", "buildTypes", "dependencies",
        "implementation", "api", "testImplementation", "androidTestImplementation",
        "kapt", "ksp", "compileOnly", "runtimeOnly", "buildscript", "repositories",
        "google", "mavenCentral", "jcenter", "maven", "url", "sourceSets",
        "defaultConfig", "minSdk", "targetSdk", "compileSdk", "applicationId"
    )
}
