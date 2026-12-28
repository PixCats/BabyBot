package baby.bot.draw.core

// ============================================================
// Minimal JSON tree + LENIENT parser, written for LLM output.
//
// No Gson / org.json on purpose: the engine core stays pure Kotlin
// (JVM-testable, reusable off Android) and we need tolerance that
// strict parsers refuse:
//   - // and /* */ comments, trailing commas, missing commas
//   - single-quoted strings, unquoted keys
//   - True/False/None (python-isms), NaN/Infinity
//   - numbers with units (24px, 90deg) and percentages (50% -> "50%")
//   - truncated output (model hit its token limit): auto-closed
// Every tolerance is reported through the Diagnostics sink so the
// model learns what it did wrong.
// ============================================================

sealed class JV {
    data class Obj(val map: LinkedHashMap<String, JV> = LinkedHashMap()) : JV()
    data class Arr(val list: MutableList<JV> = mutableListOf()) : JV()
    data class Str(val v: String) : JV()
    data class Num(val v: Double) : JV()
    data class Bool(val v: Boolean) : JV()
    object Null : JV()

    fun deepCopy(): JV = when (this) {
        is Obj -> Obj(LinkedHashMap<String, JV>().also { m -> map.forEach { (k, v) -> m[k] = v.deepCopy() } })
        is Arr -> Arr(list.mapTo(mutableListOf()) { it.deepCopy() })
        else -> this
    }

    fun toJson(pretty: Boolean = false): String {
        val sb = StringBuilder()
        write(sb, if (pretty) 0 else -1)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, indent: Int) {
        val nl = indent >= 0
        fun pad(n: Int) { if (nl) { sb.append('\n'); repeat(n) { sb.append("  ") } } }
        when (this) {
            is Obj -> {
                if (map.isEmpty()) { sb.append("{}"); return }
                sb.append('{')
                var first = true
                for ((k, v) in map) {
                    if (!first) sb.append(',')
                    first = false
                    pad(indent + 1)
                    quote(sb, k)
                    sb.append(if (nl) ": " else ":")
                    v.write(sb, if (nl) indent + 1 else -1)
                }
                pad(indent)
                sb.append('}')
            }
            is Arr -> {
                if (list.isEmpty()) { sb.append("[]"); return }
                val simple = list.all { it !is Obj && it !is Arr }
                sb.append('[')
                list.forEachIndexed { i, v ->
                    if (i > 0) sb.append(if (simple && nl) ", " else ",")
                    if (!simple) pad(indent + 1)
                    v.write(sb, if (nl) indent + 1 else -1)
                }
                if (!simple) pad(indent)
                sb.append(']')
            }
            is Str -> quote(sb, v)
            is Num -> sb.append(fmtNum(v))
            is Bool -> sb.append(if (v) "true" else "false")
            Null -> sb.append("null")
        }
    }

    companion object {
        fun fmtNum(d: Double): String {
            if (d.isNaN() || d.isInfinite()) return "0"
            val l = d.toLong()
            return if (d == l.toDouble() && kotlin.math.abs(d) < 1e15) l.toString()
            else {
                val s = "%.4f".format(java.util.Locale.US, d).trimEnd('0').trimEnd('.')
                if (s == "-0") "0" else s
            }
        }

        fun quote(sb: StringBuilder, s: String) {
            sb.append('"')
            for (c in s) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
                }
            }
            sb.append('"')
        }
    }
}

// ---- accessors used everywhere --------------------------------

fun JV?.obj(): JV.Obj? = this as? JV.Obj
fun JV?.arr(): JV.Arr? = this as? JV.Arr
fun JV?.str(): String? = when (this) {
    is JV.Str -> v
    is JV.Num -> JV.fmtNum(v)
    is JV.Bool -> v.toString()
    else -> null
}
fun JV?.num(): Double? = when (this) {
    is JV.Num -> v
    is JV.Str -> v.trim().removeSuffix("px").removeSuffix("deg").trim().toDoubleOrNull()
    is JV.Bool -> if (v) 1.0 else 0.0
    else -> null
}
fun JV?.bool(): Boolean? = when (this) {
    is JV.Bool -> v
    is JV.Num -> v != 0.0
    is JV.Str -> when (v.trim().lowercase()) { "true", "yes", "1", "on" -> true; "false", "no", "0", "off" -> false; else -> null }
    else -> null
}
operator fun JV.Obj.get(k: String): JV? = map[k]

// ============================================================
// Parser
// ============================================================

class LenientJson(private val src: String, private val diag: Diagnostics) {
    private var i = 0
    private var depth = 0
    private val maxDepth = 64

    companion object {
        // Pull the first JSON object out of model chatter / code fences
        // and parse it. Returns null (with an error) if there is none.
        fun parseObject(raw: String, diag: Diagnostics): JV.Obj? {
            val start = raw.indexOf('{')
            if (start < 0) {
                diag.error("", "no_json", "No JSON object found.", "Send one JSON object starting with {")
                return null
            }
            if (start > 0 && raw.substring(0, start).isNotBlank()) {
                val pre = raw.substring(0, start).trim()
                if (!pre.startsWith("```") || pre.length > 12) diag.info("", "text_ignored", "Ignored text before the JSON object.")
            }
            val p = LenientJson(raw.substring(start), diag)
            val v = p.value()
            p.skipWs()
            if (p.i < p.src.length) {
                val rest = p.src.substring(p.i).trim().trimStart('`').trim()
                if (rest.isNotEmpty()) diag.info("", "text_ignored", "Ignored text after the JSON object.")
            }
            return v as? JV.Obj ?: run {
                diag.error("", "not_object", "Top level must be a JSON object.", null)
                null
            }
        }

        fun parseAny(raw: String, diag: Diagnostics): JV? {
            val start = raw.indexOfFirst { it == '{' || it == '[' }
            if (start < 0) return null
            return LenientJson(raw.substring(start), diag).value()
        }
    }

    private fun peek(): Char = if (i < src.length) src[i] else '\u0000'

    fun skipWs() {
        while (i < src.length) {
            val c = src[i]
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '﻿') { i++; continue }
            if (c == '/' && i + 1 < src.length && src[i + 1] == '/') {
                while (i < src.length && src[i] != '\n') i++
                continue
            }
            if (c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                val end = src.indexOf("*/", i + 2)
                i = if (end < 0) src.length else end + 2
                continue
            }
            if (c == '#') { // python/yaml-ish comment
                while (i < src.length && src[i] != '\n') i++
                continue
            }
            break
        }
    }

    fun value(): JV {
        skipWs()
        if (i >= src.length) {
            diag.warn("", "truncated", "JSON ended early (output cut off?) - closed it automatically.", null)
            return JV.Null
        }
        return when (val c = peek()) {
            '{' -> obj()
            '[' -> arr()
            '"', '\'' -> JV.Str(string(c))
            else -> bare()
        }
    }

    private fun obj(): JV {
        i++ // {
        if (++depth > maxDepth) {
            diag.error("", "too_deep", "JSON nested deeper than $maxDepth levels.", null)
            skipBalanced('{', '}')
            depth--
            return JV.Obj()
        }
        val out = JV.Obj()
        while (true) {
            skipWs()
            if (i >= src.length) {
                diag.warn("", "truncated", "JSON object not closed (output cut off?) - closed it automatically.", null)
                break
            }
            val c = peek()
            if (c == '}') { i++; break }
            if (c == ',') { i++; continue }
            val key = when (c) {
                '"', '\'' -> string(c)
                else -> {
                    val s = i
                    while (i < src.length && (src[i].isLetterOrDigit() || src[i] in "_-$.")) i++
                    if (i == s) {
                        diag.warn("", "bad_char", "Unexpected '${src[i]}' in object - skipped.", null)
                        i++
                        continue
                    }
                    src.substring(s, i)
                }
            }
            skipWs()
            if (peek() == ':' || peek() == '=') i++
            else diag.warn(key, "missing_colon", "Missing ':' after key '$key'.", null)
            val v = value()
            if (out.map.containsKey(key)) diag.warn(key, "duplicate_key", "Key '$key' appears twice - kept the last one.", null)
            out.map[key] = v
            skipWs()
            when (peek()) {
                ',' -> i++
                '}' -> {}
                '\u0000' -> {}
                else -> {
                    // missing comma - tolerate if a new key follows
                    if (peek() == '"' || peek() == '\'' || peek().isLetter()) {
                        diag.info(key, "missing_comma", "Missing comma after '$key'.")
                    }
                }
            }
        }
        depth--
        return out
    }

    private fun arr(): JV {
        i++ // [
        if (++depth > maxDepth) {
            diag.error("", "too_deep", "JSON nested deeper than $maxDepth levels.", null)
            skipBalanced('[', ']')
            depth--
            return JV.Arr()
        }
        val out = JV.Arr()
        while (true) {
            skipWs()
            if (i >= src.length) {
                diag.warn("", "truncated", "JSON array not closed (output cut off?) - closed it automatically.", null)
                break
            }
            val c = peek()
            if (c == ']') { i++; break }
            if (c == ',') { i++; continue }
            if (c == '}') { // mismatched bracket from a sloppy model
                diag.warn("", "bad_bracket", "Found '}' where ']' was expected - treated as ']'.", null)
                i++
                break
            }
            val v = value()
            skipWs()
            // "key": value inside an array = the model closed an object one '}' too
            // early ({...}},"effects":[...]) - give the key back to that object
            if (v is JV.Str && peek() == ':') {
                i++
                val v2 = value()
                val prev = out.list.lastOrNull() as? JV.Obj
                if (prev != null) {
                    if (!prev.map.containsKey(v.v)) prev.map[v.v] = v2
                    diag.info("", "stray_key", "'${v.v}' was outside its object (an extra '}') - put it back into the previous object.")
                } else out.list.add(JV.Obj(linkedMapOf(v.v to v2)))
                // more stray keys may follow; the '}' after them was meant for that object
                skipWs()
                if (peek() == '}') i++
                continue
            }
            out.list.add(v)
        }
        depth--
        return out
    }

    private fun skipBalanced(open: Char, close: Char) {
        var d = 0
        while (i < src.length) {
            val c = src[i]
            if (c == '"' || c == '\'') { string(c); continue }
            if (c == open) d++
            if (c == close) { d--; if (d == 0) { i++; return } }
            i++
        }
    }

    private fun string(q: Char): String {
        i++ // opening quote
        val sb = StringBuilder()
        while (i < src.length) {
            val c = src[i]
            if (c == q) { i++; return sb.toString() }
            if (c == '\\' && i + 1 < src.length) {
                val n = src[i + 1]
                i += 2
                when (n) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    '/' -> sb.append('/')
                    'u' -> {
                        val hex = src.substring(i, minOf(i + 4, src.length))
                        val cp = hex.toIntOrNull(16)
                        if (cp != null && hex.length == 4) { sb.append(cp.toChar()); i += 4 } else sb.append("\\u")
                    }
                    else -> sb.append(n)
                }
                continue
            }
            sb.append(c)
            i++
        }
        diag.warn("", "truncated", "String not closed (output cut off?).", null)
        return sb.toString()
    }

    private fun bare(): JV {
        val s = i
        var paren = 0
        while (i < src.length) {
            val ch = src[i]
            if (ch == '(') paren++
            else if (ch == ')') { if (paren > 0) paren-- }
            else if (paren == 0 && (ch in ",:]}\n\r" || (ch == '/' && i + 1 < src.length && (src[i + 1] == '/' || src[i + 1] == '*')))) break
            i++
        }
        val tok = src.substring(s, i).trim()
        if (tok.isEmpty()) {
            diag.warn("", "bad_char", "Unexpected '${peek()}' - skipped.", null)
            if (i < src.length) i++
            return JV.Null
        }
        when (tok) {
            "true", "True", "TRUE" -> return JV.Bool(true)
            "false", "False", "FALSE" -> return JV.Bool(false)
            "null", "None", "nil", "undefined" -> return JV.Null
            "NaN", "Infinity", "-Infinity" -> {
                diag.warn("", "bad_number", "'$tok' is not a usable number - used 0.", null)
                return JV.Num(0.0)
            }
        }
        val m = NUM_RE.matchEntire(tok)
        if (m != null) {
            val n = m.groupValues[1].toDoubleOrNull() ?: 0.0
            val unit = m.groupValues[2].lowercase()
            return when (unit) {
                "" -> JV.Num(n)
                "%" -> JV.Str("${JV.fmtNum(n)}%")
                "px", "pt", "dp", "sp", "deg", "u" -> JV.Num(n)
                else -> JV.Str(tok)
            }
        }
        // unquoted string value (e.g. fill: red) - tolerate
        return JV.Str(tok)
    }

    private val NUM_RE = Regex("^([-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?)\\s*([a-zA-Z%]*)$")
}
