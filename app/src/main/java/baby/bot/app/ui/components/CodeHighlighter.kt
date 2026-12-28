package baby.bot.app.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle

/**
 * Lightweight code syntax highlighter for chat code blocks.
 *
 * Pure Kotlin, zero deps - no library is brought in because (a) APK
 * size matters, and (b) chat code blocks don't need IDE-level accuracy.
 * Some edge cases (template string interpolation, regex literals,
 * multi-line preprocessor) may render imperfectly; that's fine for
 * read-only display.
 *
 * Languages supported: kotlin, java, python, javascript/typescript,
 * c/cpp, bash, sql, json. Anything else falls back to plain
 * monospace text via AnnotatedString(code).
 *
 * Palette: One Dark-inspired, tuned for readability on a near-black
 * code-block background. Keyword purple / type yellow / string green /
 * number orange / comment gray / function blue / annotation red.
 */
object CodeHighlighter {

    private val COLOR_KEYWORD = Color(0xFFC678DD)    // purple
    private val COLOR_TYPE = Color(0xFFE5C07B)       // yellow
    private val COLOR_STRING = Color(0xFF98C379)     // green
    private val COLOR_NUMBER = Color(0xFFD19A66)     // orange
    private val COLOR_COMMENT = Color(0xFF7F848E)    // muted gray
    private val COLOR_FUNCTION = Color(0xFF61AFEF)   // blue
    private val COLOR_ANNOTATION = Color(0xFFE06C75) // red
    private val COLOR_DEFAULT = Color(0xFFABB2BF)    // light gray

    /**
     * Highlight [code] for [language] tag (case-insensitive, common
     * aliases like py/js/kt accepted). If [language] is null/unknown,
     * auto-detect from the code's content. Falls back to unstyled
     * text only when detection has no confident guess.
     */
    fun highlight(code: String, language: String?): AnnotatedString {
        val lang = normaliseLanguage(language) ?: detectLanguage(code)
            ?: return AnnotatedString(code)
        val spec = LANG_SPECS[lang] ?: return AnnotatedString(code)
        return tokenise(code, spec)
    }

    private fun normaliseLanguage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return when (raw.lowercase().trim()) {
            "kotlin", "kt", "kts" -> "kotlin"
            "java" -> "java"
            "python", "py" -> "python"
            "javascript", "js", "jsx", "typescript", "ts", "tsx" -> "javascript"
            "c", "cpp", "c++", "cxx", "h", "hpp", "cc" -> "cpp"
            "bash", "sh", "shell", "zsh" -> "bash"
            "sql", "postgresql", "mysql", "sqlite" -> "sql"
            "json", "jsonc" -> "json"
            else -> null
        }
    }

    /**
     * Keyword-frequency + structural-fingerprint detection. Cheap, and
     * works well for snippets that don't fence with a language tag. If
     * no language scores meaningfully, return null and the caller
     * renders plain text.
     */
    private fun detectLanguage(code: String): String? {
        if (code.length < 4) return null

        // JSON: extremely distinctive structurally. Detect first so we
        // don't waste keyword scoring on what's obviously JSON.
        val trimmed = code.trim()
        if (trimmed.length >= 2 &&
            (trimmed.first() == '{' || trimmed.first() == '[') &&
            (trimmed.last() == '}' || trimmed.last() == ']') &&
            trimmed.contains("\":")
        ) return "json"

        val idents = Regex("""[A-Za-z_][A-Za-z0-9_]*""").findAll(code)
            .map { it.value }.toList()
        if (idents.isEmpty()) return null

        val scores = mutableMapOf(
            "kotlin" to idents.count { it in KOTLIN_KEYWORDS },
            "java" to idents.count { it in JAVA_KEYWORDS },
            "python" to idents.count { it in PYTHON_KEYWORDS },
            "javascript" to idents.count { it in JS_KEYWORDS },
            "cpp" to idents.count { it in CPP_KEYWORDS },
            "bash" to idents.count { it in BASH_KEYWORDS },
            "sql" to idents.count { it in SQL_KEYWORDS }
        )

        // Structural-fingerprint bonuses. Each match adds enough to tip
        // the scales when keyword counts are close. Patterns are
        // distinctive enough that false positives are rare.
        fun bump(k: String, n: Int) { scores[k] = (scores[k] ?: 0) + n }
        if (Regex("""\bfun\s+\w+\s*\(""").containsMatchIn(code)) bump("kotlin", 5)
        if (Regex("""\bval\s+\w+""").containsMatchIn(code)) bump("kotlin", 3)
        if (Regex("""\bdef\s+\w+\s*\(""").containsMatchIn(code)) bump("python", 5)
        if (Regex("""^\s*(?:import|from)\s+\w""", RegexOption.MULTILINE)
                .containsMatchIn(code)) bump("python", 3)
        if (Regex("""\bfunction\s+\w+\s*\(""").containsMatchIn(code)) bump("javascript", 5)
        if (Regex("""=>\s*[\{(]""").containsMatchIn(code)) bump("javascript", 3)
        if (Regex("""^\s*#include\b""", RegexOption.MULTILINE)
                .containsMatchIn(code)) bump("cpp", 5)
        if (Regex("""\bpublic\s+(?:static\s+)?(?:void|class)\b""")
                .containsMatchIn(code)) bump("java", 5)
        if (Regex("""^\s*#!""").containsMatchIn(code)) bump("bash", 5)
        if (Regex("""\b(?:SELECT|select)\b\s+\w""").containsMatchIn(code)) bump("sql", 5)

        val winner = scores.maxByOrNull { it.value } ?: return null
        return if (winner.value >= 2) winner.key else null
    }

    /**
     * Tokenisation rule: a regex pattern paired with the colour to
     * apply when it matches. Rules are tried in order at each cursor
     * position; first match wins. Order matters - longer/more-specific
     * patterns (multi-line comments, triple-quoted strings) must come
     * BEFORE shorter ones (single-line comments, plain strings) so
     * they take priority.
     */
    private data class Rule(val pattern: Regex, val color: Color)
    private data class LangSpec(val rules: List<Rule>, val keywords: Set<String>)

    private val LANG_SPECS: Map<String, LangSpec> by lazy {
        mapOf(
            "kotlin" to LangSpec(kotlinRules(), KOTLIN_KEYWORDS),
            "java" to LangSpec(kotlinRules(), JAVA_KEYWORDS),
            "python" to LangSpec(pythonRules(), PYTHON_KEYWORDS),
            "javascript" to LangSpec(javascriptRules(), JS_KEYWORDS),
            "cpp" to LangSpec(cppRules(), CPP_KEYWORDS),
            "bash" to LangSpec(bashRules(), BASH_KEYWORDS),
            "sql" to LangSpec(sqlRules(), SQL_KEYWORDS),
            "json" to LangSpec(jsonRules(), emptySet())
        )
    }

    private fun kotlinRules(): List<Rule> = listOf(
        Rule(Regex("""\A//[^\n]*"""), COLOR_COMMENT),
        Rule(Regex("""\A/\*[\s\S]*?\*/"""), COLOR_COMMENT),
        Rule(Regex("\\A\"\"\"[\\s\\S]*?\"\"\""), COLOR_STRING),
        Rule(Regex("\\A\"(?:\\\\.|[^\"\\\\\\n])*\""), COLOR_STRING),
        Rule(Regex("""\A'(?:\\.|[^'\\\n])'"""), COLOR_STRING),
        Rule(Regex("""\A@[A-Za-z_][A-Za-z0-9_]*"""), COLOR_ANNOTATION),
        Rule(Regex("""\A\b0[xX][0-9A-Fa-f]+[lL]?\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?[fFlLdD]?\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[A-Z][A-Za-z0-9_]*\b"""), COLOR_TYPE),
        Rule(Regex("""\A\b([a-z_][A-Za-z0-9_]*)(?=\s*\()"""), COLOR_FUNCTION),
        Rule(Regex("""\A\b[A-Za-z_][A-Za-z0-9_]*\b"""), COLOR_DEFAULT)
    )

    private fun pythonRules(): List<Rule> = listOf(
        Rule(Regex("""\A#[^\n]*"""), COLOR_COMMENT),
        Rule(Regex("\\A(?:[rRbBuUfF]|[rR][bB]|[bB][rR]|[fF][rR]|[rR][fF])?\"\"\"[\\s\\S]*?\"\"\""), COLOR_STRING),
        Rule(Regex("\\A(?:[rRbBuUfF]|[rR][bB]|[bB][rR]|[fF][rR]|[rR][fF])?'''[\\s\\S]*?'''"), COLOR_STRING),
        Rule(Regex("\\A(?:[rRbBuUfF]|[rR][bB]|[bB][rR]|[fF][rR]|[rR][fF])?\"(?:\\\\.|[^\"\\\\\\n])*\""), COLOR_STRING),
        Rule(Regex("""\A(?:[rRbBuUfF]|[rR][bB]|[bB][rR]|[fF][rR]|[rR][fF])?'(?:\\.|[^'\\\n])*'"""), COLOR_STRING),
        Rule(Regex("""\A@[A-Za-z_][A-Za-z0-9_.]*"""), COLOR_ANNOTATION),
        Rule(Regex("""\A\b0[xX][0-9A-Fa-f]+\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?[jJ]?\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[A-Z][A-Za-z0-9_]*\b"""), COLOR_TYPE),
        Rule(Regex("""\A\b([a-z_][A-Za-z0-9_]*)(?=\s*\()"""), COLOR_FUNCTION),
        Rule(Regex("""\A\b[A-Za-z_][A-Za-z0-9_]*\b"""), COLOR_DEFAULT)
    )

    private fun javascriptRules(): List<Rule> = listOf(
        Rule(Regex("""\A//[^\n]*"""), COLOR_COMMENT),
        Rule(Regex("""\A/\*[\s\S]*?\*/"""), COLOR_COMMENT),
        Rule(Regex("\\A`(?:\\\\.|[^`\\\\])*`"), COLOR_STRING),
        Rule(Regex("\\A\"(?:\\\\.|[^\"\\\\\\n])*\""), COLOR_STRING),
        Rule(Regex("""\A'(?:\\.|[^'\\\n])*'"""), COLOR_STRING),
        Rule(Regex("""\A\b0[xX][0-9A-Fa-f]+[nN]?\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?[nN]?\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[A-Z][A-Za-z0-9_]*\b"""), COLOR_TYPE),
        Rule(Regex("""\A\b([a-z_$][A-Za-z0-9_$]*)(?=\s*\()"""), COLOR_FUNCTION),
        Rule(Regex("""\A\b[A-Za-z_$][A-Za-z0-9_$]*\b"""), COLOR_DEFAULT)
    )

    private fun cppRules(): List<Rule> = listOf(
        Rule(Regex("""\A//[^\n]*"""), COLOR_COMMENT),
        Rule(Regex("""\A/\*[\s\S]*?\*/"""), COLOR_COMMENT),
        Rule(Regex("""\A#[ \t]*[A-Za-z_]+[^\n]*"""), COLOR_ANNOTATION),
        Rule(Regex("\\A\"(?:\\\\.|[^\"\\\\\\n])*\""), COLOR_STRING),
        Rule(Regex("""\A'(?:\\.|[^'\\\n])'"""), COLOR_STRING),
        Rule(Regex("""\A\b0[xX][0-9A-Fa-f]+[uUlL]*\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?[uUlLfF]*\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[A-Z][A-Za-z0-9_]*\b"""), COLOR_TYPE),
        Rule(Regex("""\A\b([a-z_][A-Za-z0-9_]*)(?=\s*\()"""), COLOR_FUNCTION),
        Rule(Regex("""\A\b[A-Za-z_][A-Za-z0-9_]*\b"""), COLOR_DEFAULT)
    )

    private fun bashRules(): List<Rule> = listOf(
        Rule(Regex("""\A#[^\n]*"""), COLOR_COMMENT),
        Rule(Regex("\\A\"(?:\\\\.|[^\"\\\\])*\""), COLOR_STRING),
        Rule(Regex("""\A'[^'\n]*'"""), COLOR_STRING),
        Rule(Regex("""\A\$\{[^}\n]*\}"""), COLOR_FUNCTION),
        Rule(Regex("""\A\$[A-Za-z_][A-Za-z0-9_]*"""), COLOR_FUNCTION),
        Rule(Regex("""\A--?[A-Za-z][A-Za-z0-9-]*"""), COLOR_ANNOTATION),
        Rule(Regex("""\A\b[0-9]+\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b[A-Za-z_][A-Za-z0-9_]*\b"""), COLOR_DEFAULT)
    )

    private fun sqlRules(): List<Rule> = listOf(
        Rule(Regex("""\A--[^\n]*"""), COLOR_COMMENT),
        Rule(Regex("""\A/\*[\s\S]*?\*/"""), COLOR_COMMENT),
        Rule(Regex("""\A'(?:''|[^'\n])*'"""), COLOR_STRING),
        Rule(Regex("\\A\"(?:[^\"\\\\\\n])*\""), COLOR_STRING),
        Rule(Regex("""\A\b[0-9]+(?:\.[0-9]+)?\b"""), COLOR_NUMBER),
        Rule(Regex("""\A\b([A-Za-z_][A-Za-z0-9_]*)(?=\s*\()"""), COLOR_FUNCTION),
        Rule(Regex("""\A\b[A-Za-z_][A-Za-z0-9_]*\b"""), COLOR_DEFAULT)
    )

    private fun jsonRules(): List<Rule> = listOf(
        Rule(Regex("\\A\"(?:\\\\.|[^\"\\\\\\n])*\"(?=\\s*:)"), COLOR_FUNCTION),
        Rule(Regex("\\A\"(?:\\\\.|[^\"\\\\\\n])*\""), COLOR_STRING),
        Rule(Regex("""\A\b(?:true|false|null)\b"""), COLOR_KEYWORD),
        Rule(Regex("""\A-?\b[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?\b"""), COLOR_NUMBER)
    )

    /**
     * Walk through [code] left-to-right. At each cursor, try the rules
     * in order against the remaining substring; first match wins. Emit
     * a coloured span and advance the cursor.
     *
     * Keyword recolouring on top: if the matched rule had COLOR_DEFAULT
     * (i.e. it was the identifier rule) AND the matched text is in the
     * language's keyword set, swap to COLOR_KEYWORD. Avoids needing a
     * giant alternation regex of 80 keywords.
     *
     * EVERY chunk - including unmatched characters - is wrapped in an
     * explicit SpanStyle. There's a Compose quirk where if Text(color=X)
     * is set AND the AnnotatedString has some spans without explicit
     * colour, the no-colour portions get X but the styled spans
     * inconsistently override. Wrapping everything in SpanStyle removes
     * the ambiguity - the AnnotatedString fully controls all colours.
     */
    private fun tokenise(code: String, spec: LangSpec): AnnotatedString {
        return buildAnnotatedString {
            var i = 0
            while (i < code.length) {
                val rest = code.substring(i)
                val matched = spec.rules.firstNotNullOfOrNull { rule ->
                    val m = rule.pattern.find(rest)
                    if (m != null && m.range.first == 0) rule to m.value else null
                }
                if (matched != null) {
                    val (rule, token) = matched
                    val color =
                        if (rule.color == COLOR_DEFAULT && token in spec.keywords) {
                            COLOR_KEYWORD
                        } else {
                            rule.color
                        }
                    withStyle(SpanStyle(color = color)) { append(token) }
                    i += token.length
                } else {
                    withStyle(SpanStyle(color = COLOR_DEFAULT)) { append(code[i]) }
                    i++
                }
            }
        }
    }

    // ---------- keyword sets ----------

    private val KOTLIN_KEYWORDS = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for",
        "fun", "if", "in", "interface", "is", "null", "object", "package",
        "return", "super", "this", "throw", "true", "try", "typealias",
        "typeof", "val", "var", "when", "while", "by", "catch", "constructor",
        "delegate", "dynamic", "field", "file", "finally", "get", "import",
        "init", "param", "property", "receiver", "set", "setparam", "value",
        "where", "abstract", "actual", "annotation", "companion", "const",
        "crossinline", "data", "enum", "expect", "external", "final", "infix",
        "inline", "inner", "internal", "lateinit", "noinline", "open",
        "operator", "out", "override", "private", "protected", "public",
        "reified", "sealed", "suspend", "tailrec", "vararg"
    )
    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch",
        "char", "class", "const", "continue", "default", "do", "double",
        "else", "enum", "extends", "final", "finally", "float", "for",
        "goto", "if", "implements", "import", "instanceof", "int", "interface",
        "long", "native", "new", "null", "package", "private", "protected",
        "public", "return", "short", "static", "strictfp", "super", "switch",
        "synchronized", "this", "throw", "throws", "transient", "true", "false",
        "try", "void", "volatile", "while", "yield", "record", "sealed",
        "permits", "var"
    )
    private val PYTHON_KEYWORDS = setOf(
        "False", "None", "True", "and", "as", "assert", "async", "await",
        "break", "class", "continue", "def", "del", "elif", "else", "except",
        "finally", "for", "from", "global", "if", "import", "in", "is",
        "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try",
        "while", "with", "yield", "match", "case"
    )
    private val JS_KEYWORDS = setOf(
        "break", "case", "catch", "class", "const", "continue", "debugger",
        "default", "delete", "do", "else", "export", "extends", "false",
        "finally", "for", "function", "if", "import", "in", "instanceof",
        "new", "null", "of", "return", "super", "switch", "this", "throw",
        "true", "try", "typeof", "var", "void", "while", "with", "yield",
        "async", "await", "let", "static", "enum", "implements", "interface",
        "package", "private", "protected", "public", "abstract", "as",
        "declare", "from", "is", "namespace", "readonly", "type", "boolean",
        "number", "string", "any", "unknown", "never", "undefined"
    )
    private val CPP_KEYWORDS = setOf(
        "alignas", "alignof", "and", "and_eq", "asm", "auto", "bitand",
        "bitor", "bool", "break", "case", "catch", "char", "char16_t",
        "char32_t", "class", "compl", "concept", "const", "constexpr",
        "const_cast", "continue", "decltype", "default", "delete", "do",
        "double", "dynamic_cast", "else", "enum", "explicit", "export",
        "extern", "false", "float", "for", "friend", "goto", "if", "inline",
        "int", "long", "mutable", "namespace", "new", "noexcept", "not",
        "not_eq", "nullptr", "operator", "or", "or_eq", "private",
        "protected", "public", "register", "reinterpret_cast", "requires",
        "return", "short", "signed", "sizeof", "static", "static_assert",
        "static_cast", "struct", "switch", "template", "this", "thread_local",
        "throw", "true", "try", "typedef", "typeid", "typename", "union",
        "unsigned", "using", "virtual", "void", "volatile", "wchar_t",
        "while", "xor", "xor_eq", "override", "final", "import", "module"
    )
    private val BASH_KEYWORDS = setOf(
        "if", "then", "else", "elif", "fi", "case", "esac", "for", "select",
        "while", "until", "do", "done", "in", "function", "time", "coproc",
        "echo", "exit", "return", "export", "source", "local", "readonly",
        "declare", "typeset", "set", "unset", "alias", "shift", "trap", "wait"
    )
    // SQL is conventionally either all-upper or all-lower; provide both
    // so coloring works regardless of which convention the snippet uses.
    private val SQL_KEYWORDS = setOf(
        "select", "from", "where", "and", "or", "not", "in", "is", "null",
        "like", "between", "exists", "all", "any", "some", "case", "when",
        "then", "else", "end", "as", "on", "join", "inner", "left", "right",
        "full", "outer", "cross", "union", "intersect", "except", "order",
        "by", "group", "having", "asc", "desc", "limit", "offset", "insert",
        "into", "values", "update", "delete", "set", "create", "drop",
        "alter", "table", "view", "index", "primary", "key", "foreign",
        "references", "unique", "constraint", "default", "check", "with",
        "recursive", "distinct", "true", "false", "begin", "commit",
        "rollback", "transaction",
        "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL",
        "LIKE", "BETWEEN", "EXISTS", "ALL", "ANY", "SOME", "CASE", "WHEN",
        "THEN", "ELSE", "END", "AS", "ON", "JOIN", "INNER", "LEFT", "RIGHT",
        "FULL", "OUTER", "CROSS", "UNION", "INTERSECT", "EXCEPT", "ORDER",
        "BY", "GROUP", "HAVING", "ASC", "DESC", "LIMIT", "OFFSET", "INSERT",
        "INTO", "VALUES", "UPDATE", "DELETE", "SET", "CREATE", "DROP",
        "ALTER", "TABLE", "VIEW", "INDEX", "PRIMARY", "KEY", "FOREIGN",
        "REFERENCES", "UNIQUE", "CONSTRAINT", "DEFAULT", "CHECK", "WITH",
        "RECURSIVE", "DISTINCT", "TRUE", "FALSE", "BEGIN", "COMMIT",
        "ROLLBACK", "TRANSACTION"
    )
}
