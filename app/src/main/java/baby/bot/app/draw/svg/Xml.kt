package baby.bot.draw.svg

// Tiny forgiving XML reader for SVG import. Handles elements,
// attributes (quoted or not), text, CDATA, comments, processing
// instructions, DOCTYPE and the five XML entities plus numeric ones.
// Unclosed tags at EOF are closed implicitly (truncated model output).

class XmlEl(val name: String, val attrs: Map<String, String>, val children: MutableList<XmlEl> = mutableListOf()) {
    var text = StringBuilder()
    fun attr(k: String): String? = attrs[k] ?: attrs.entries.firstOrNull { it.key.substringAfter(':') == k }?.value
}

object Xml {

    fun parse(src: String): XmlEl? {
        var i = 0
        val n = src.length
        val root = XmlEl("#root", emptyMap())
        val stack = ArrayList<XmlEl>().apply { add(root) }

        fun decode(s: String): String {
            if ('&' !in s) return s
            val sb = StringBuilder()
            var k = 0
            while (k < s.length) {
                val c = s[k]
                if (c == '&') {
                    val e = s.indexOf(';', k)
                    if (e > k && e - k < 10) {
                        val ent = s.substring(k + 1, e)
                        val rep = when {
                            ent == "amp" -> "&"; ent == "lt" -> "<"; ent == "gt" -> ">"; ent == "quot" -> "\""; ent == "apos" -> "'"
                            ent == "nbsp" -> " "
                            ent.startsWith("#x") -> ent.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                            ent.startsWith("#") -> ent.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                            else -> null
                        }
                        if (rep != null) { sb.append(rep); k = e + 1; continue }
                    }
                }
                sb.append(c); k++
            }
            return sb.toString()
        }

        while (i < n) {
            val c = src[i]
            if (c != '<') {
                val e = src.indexOf('<', i).let { if (it < 0) n else it }
                stack.last().text.append(decode(src.substring(i, e)))
                i = e
                continue
            }
            if (src.startsWith("<!--", i)) { val e = src.indexOf("-->", i + 4); i = if (e < 0) n else e + 3; continue }
            if (src.startsWith("<![CDATA[", i)) {
                val e = src.indexOf("]]>", i + 9)
                stack.last().text.append(src.substring(i + 9, if (e < 0) n else e))
                i = if (e < 0) n else e + 3
                continue
            }
            if (src.startsWith("<?", i) || src.startsWith("<!", i)) { val e = src.indexOf('>', i); i = if (e < 0) n else e + 1; continue }
            if (src.startsWith("</", i)) {
                val e = src.indexOf('>', i)
                val name = src.substring(i + 2, if (e < 0) n else e).trim()
                // pop to the matching element (forgiving about mismatches)
                val idx = stack.indexOfLast { it.name == name }
                if (idx > 0) while (stack.size > idx) stack.removeAt(stack.size - 1)
                i = if (e < 0) n else e + 1
                continue
            }
            // start tag
            i++
            val ns = i
            while (i < n && !src[i].isWhitespace() && src[i] != '>' && src[i] != '/') i++
            val name = src.substring(ns, i)
            val attrs = LinkedHashMap<String, String>()
            var selfClose = false
            while (i < n) {
                while (i < n && src[i].isWhitespace()) i++
                if (i >= n) break
                if (src[i] == '>') { i++; break }
                if (src[i] == '/') { selfClose = true; i++; continue }
                val ks = i
                while (i < n && !src[i].isWhitespace() && src[i] != '=' && src[i] != '>' && src[i] != '/') i++
                val key = src.substring(ks, i)
                while (i < n && src[i].isWhitespace()) i++
                var value = ""
                if (i < n && src[i] == '=') {
                    i++
                    while (i < n && src[i].isWhitespace()) i++
                    if (i < n && (src[i] == '"' || src[i] == '\'')) {
                        val q = src[i]
                        val e = src.indexOf(q, i + 1).let { if (it < 0) n else it }
                        value = src.substring(i + 1, e)
                        i = minOf(n, e + 1)
                    } else {
                        val vs = i
                        while (i < n && !src[i].isWhitespace() && src[i] != '>') i++
                        value = src.substring(vs, i)
                    }
                }
                if (key.isNotEmpty()) attrs[key] = decode(value)
            }
            val el = XmlEl(name, attrs)
            stack.last().children.add(el)
            if (!selfClose) stack.add(el)
        }
        return root.children.firstOrNull { it.name.substringAfter(':') == "svg" } ?: root.children.firstOrNull()
    }
}
