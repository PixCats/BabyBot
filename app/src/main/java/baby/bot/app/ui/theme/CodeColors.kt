package baby.bot.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Color palette for the code editor. Single source of truth so the
 * SyntaxHighlighter and the editor UI both pull from here.
 *
 * Picked to read clearly on the BabyBot dark theme (BabyBotBlack 0x0A0A0A)
 * - we don't honour the user-selected accent here because syntax colors
 * need stable hue relationships (string vs number vs keyword can't all
 * shift with the theme accent). The editor accent (gutter highlight,
 * dirty dot etc.) DOES use BabyBotAccent for theme consistency.
 */
object CodeColors {
    val Background = Color(0xFF0F0F0F)
    val GutterBg   = Color(0xFF141414)
    val GutterText = Color(0xFF666666)
    val LineHighlight = Color(0xFF1C1C1C)

    val Default  = Color(0xFFEEEEEE)
    val Keyword  = Color(0xFFC58AFF) // soft purple
    val Type     = Color(0xFF7FB8FF) // class/type names, light blue
    val Function = Color(0xFFFFD479) // yellow-orange
    val Strng    = Color(0xFF98E07A) // warm green for strings
    val Number   = Color(0xFFF59E9E) // soft pink-red
    val Comment  = Color(0xFF6A8A6A) // muted grey-green
    val Operator = Color(0xFFEEEEEE) // = same as default to reduce noise
    val Punct    = Color(0xFFAAAAAA) // brackets/punctuation: dimmed
    val Constant = Color(0xFFFFB070) // true/false/null/None - warm orange
    val Tag      = Color(0xFF7FB8FF) // html/xml tag names
    val Attribute= Color(0xFFFFD479) // html/xml attribute names
    val Meta     = Color(0xFFC58AFF) // markdown headings, json keys, yaml keys
}

/**
 * Lookup of file-extension -> Language enum. Drives both the intent-filter
 * registration (manifest pathPatterns generated from this list) and the
 * SyntaxHighlighter dispatch.
 *
 * The "no highlighting" case isn't represented here - extensions not in
 * this map fall back to plain text rendering in the editor.
 */
enum class CodeLanguage {
    PYTHON, JAVASCRIPT, TYPESCRIPT, KOTLIN, JAVA, GO, RUST, SWIFT, C, CPP, CSHARP,
    SCALA, DART, RUBY, SHELL, SQL,
    JSON, YAML, TOML, XML, HTML, CSS, MARKDOWN,
    DOCKERFILE, GRADLE, PROPERTIES, INI, CONF, ENV, GITIGNORE,
    PLAIN
}

object LanguageRegistry {
    /**
     * Map of lowercased extension (no leading dot) to language.
     * Order doesn't matter; this is a lookup table.
     */
    val byExtension: Map<String, CodeLanguage> = mapOf(
        // Brace-family languages
        "kt"     to CodeLanguage.KOTLIN,
        "kts"    to CodeLanguage.KOTLIN,
        "java"   to CodeLanguage.JAVA,
        "js"     to CodeLanguage.JAVASCRIPT,
        "mjs"    to CodeLanguage.JAVASCRIPT,
        "cjs"    to CodeLanguage.JAVASCRIPT,
        "jsx"    to CodeLanguage.JAVASCRIPT,
        "ts"     to CodeLanguage.TYPESCRIPT,
        "tsx"    to CodeLanguage.TYPESCRIPT,
        "go"     to CodeLanguage.GO,
        "rs"     to CodeLanguage.RUST,
        "swift"  to CodeLanguage.SWIFT,
        "c"      to CodeLanguage.C,
        "h"      to CodeLanguage.C,
        "cpp"    to CodeLanguage.CPP,
        "cc"     to CodeLanguage.CPP,
        "cxx"    to CodeLanguage.CPP,
        "hpp"    to CodeLanguage.CPP,
        "hh"     to CodeLanguage.CPP,
        "cs"     to CodeLanguage.CSHARP,
        "scala"  to CodeLanguage.SCALA,
        "dart"   to CodeLanguage.DART,

        // Indent-family
        "py"     to CodeLanguage.PYTHON,
        "pyw"    to CodeLanguage.PYTHON,
        "rb"     to CodeLanguage.RUBY,

        // Shell
        "sh"     to CodeLanguage.SHELL,
        "bash"   to CodeLanguage.SHELL,
        "zsh"    to CodeLanguage.SHELL,

        // Data / markup
        "json"   to CodeLanguage.JSON,
        "jsonc"  to CodeLanguage.JSON,
        "yaml"   to CodeLanguage.YAML,
        "yml"    to CodeLanguage.YAML,
        "toml"   to CodeLanguage.TOML,
        "xml"    to CodeLanguage.XML,
        "html"   to CodeLanguage.HTML,
        "htm"    to CodeLanguage.HTML,
        "css"    to CodeLanguage.CSS,
        "scss"   to CodeLanguage.CSS,
        "less"   to CodeLanguage.CSS,
        "md"     to CodeLanguage.MARKDOWN,
        "markdown" to CodeLanguage.MARKDOWN,
        "sql"    to CodeLanguage.SQL,

        // Config files
        "dockerfile" to CodeLanguage.DOCKERFILE,
        "gradle"   to CodeLanguage.GRADLE,
        "properties" to CodeLanguage.PROPERTIES,
        "ini"      to CodeLanguage.INI,
        "conf"     to CodeLanguage.CONF,
        "cfg"      to CodeLanguage.CONF,
        "env"      to CodeLanguage.ENV,
        "gitignore" to CodeLanguage.GITIGNORE,

        // Plain text - still openable, just no highlighting
        "txt"    to CodeLanguage.PLAIN,
        "log"    to CodeLanguage.PLAIN,
        "csv"    to CodeLanguage.PLAIN,
        "tsv"    to CodeLanguage.PLAIN
    )

    /**
     * Detect language from a filename. Special-cased for the dotfiles and
     * extensionless files: "Dockerfile", ".gitignore", ".env", "Makefile".
     */
    fun detect(filename: String): CodeLanguage {
        val name = filename.substringAfterLast('/').lowercase()
        // Special exact-name matches first
        when (name) {
            "dockerfile" -> return CodeLanguage.DOCKERFILE
            ".gitignore", "gitignore" -> return CodeLanguage.GITIGNORE
            ".env", "env" -> return CodeLanguage.ENV
            "makefile" -> return CodeLanguage.SHELL  // close enough, shell-like syntax
        }
        // Then extension lookup
        val ext = name.substringAfterLast('.', missingDelimiterValue = "")
        return byExtension[ext] ?: CodeLanguage.PLAIN
    }

    /**
     * All registered file extensions (without leading dot). Used to
     * generate the manifest intent-filter pathPatterns programmatically
     * via [allPathPatterns] below.
     */
    val allExtensions: List<String> get() = byExtension.keys.toList()
}
