package io.github.wsimon98.baktraq.util

/**
 * A small JSON reader and writer in plain Kotlin (no Android classes), so code that uses it can be
 * tested on the JVM. Objects become [Map], arrays [List], numbers [Long] or [Double].
 */
object Json {
    class ParseException(msg: String) : IllegalArgumentException(msg)

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value(0)
        p.ws()
        if (p.i != text.length) throw ParseException("Extra text after JSON")
        return v
    }

    /** The text as a JSON object, or null if it is not one. */
    fun obj(text: String): Map<String, Any?>? =
        runCatching { parse(text) }.getOrNull()?.let { asObj(it) }

    @Suppress("UNCHECKED_CAST")
    fun asObj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    /** Write maps, lists, strings, numbers, booleans and null. */
    fun write(v: Any?): String = when (v) {
        null -> "null"
        is String -> quote(v)
        is Boolean, is Int, is Long -> v.toString()
        is Number -> v.toDouble().let { d -> if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) d.toLong().toString() else d.toString() }
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + write(it.value) }
        is Iterable<*> -> v.joinToString(",", "[", "]") { write(it) }
        else -> quote(v.toString())
    }

    private class Parser(val s: String) {
        var i = 0

        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }

        fun fail(what: String): Nothing = throw ParseException("$what at $i")

        fun value(depth: Int): Any? {
            if (depth > 64) fail("Too deep")
            if (i >= s.length) fail("Unexpected end")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else fail("Unexpected character")
            }
        }

        fun word(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) fail("Bad word")
            i += w.length
            return v
        }

        fun obj(depth: Int): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++; ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("Expected a key")
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') fail("Expected ':'")
                i++; ws()
                m[k] = value(depth + 1)
                ws()
                if (i >= s.length) fail("Unexpected end")
                when (s[i]) { ',' -> i++; '}' -> { i++; return m }; else -> fail("Expected ',' or '}'") }
            }
        }

        fun arr(depth: Int): List<Any?> {
            val l = ArrayList<Any?>()
            i++; ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                ws()
                l += value(depth + 1)
                ws()
                if (i >= s.length) fail("Unexpected end")
                when (s[i]) { ',' -> i++; ']' -> { i++; return l }; else -> fail("Expected ',' or ']'") }
            }
        }

        fun str(): String {
            val b = StringBuilder()
            i++
            while (true) {
                if (i >= s.length) fail("Unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail("Bad escape")
                        when (val e = s[i++]) {
                            '"' -> b.append('"'); '\\' -> b.append('\\'); '/' -> b.append('/')
                            'b' -> b.append('\b'); 'f' -> b.append('\u000c'); 'n' -> b.append('\n')
                            'r' -> b.append('\r'); 't' -> b.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("Bad escape")
                                b.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("Bad escape"))
                                i += 4
                            }
                            else -> fail("Bad escape '$e'")
                        }
                    }
                    else -> b.append(c)
                }
            }
        }

        fun num(): Any {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val t = s.substring(start, i)
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: fail("Bad number")
        }
    }
}

/** Typed reads from a parsed JSON object. Missing or wrong-typed fields give the default. */
fun Map<String, Any?>.string(k: String): String = this[k] as? String ?: ""
fun Map<String, Any?>.long(k: String, default: Long = 0): Long = (this[k] as? Number)?.toLong() ?: default
fun Map<String, Any?>.int(k: String, default: Int = 0): Int = (this[k] as? Number)?.toInt() ?: default
fun Map<String, Any?>.bool(k: String): Boolean = this[k] as? Boolean ?: false
fun Map<String, Any?>.list(k: String): List<Any?> = this[k] as? List<Any?> ?: emptyList()
fun Map<String, Any?>.obj(k: String): Map<String, Any?>? = Json.asObj(this[k])
