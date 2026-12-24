package memo.backend

import memo.ui.BackendException

/** Render trees need the most: 32 quotes and lists of up to four levels each. */
private const val MAX_DEPTH = 256

/** Minimal RFC 8259 JSON AST, parser, and serializer shared across native clients. */
class JsonException(message: String) : BackendException("bad_server", message)

class JsonObj(val map: Map<String, Any?> = emptyMap()) {
    fun isNull(key: String): Boolean = map[key] == null

    fun str(key: String): String? = map[key] as? String

    fun reqStr(key: String): String =
        (map[key] as? String) ?: throw JsonException("missing string '$key'")

    fun reqObj(key: String): JsonObj =
        (map[key] as? JsonObj) ?: throw JsonException("missing object '$key'")

    fun optObj(key: String): JsonObj? = map[key] as? JsonObj

    fun reqArr(key: String): JsonArr =
        (map[key] as? JsonArr) ?: throw JsonException("missing array '$key'")

    fun optArr(key: String): JsonArr? = map[key] as? JsonArr

    fun reqBool(key: String): Boolean =
        (map[key] as? Boolean) ?: throw JsonException("missing boolean '$key'")

    fun optBool(key: String, default: Boolean = false): Boolean = (map[key] as? Boolean) ?: default

    fun reqInt(key: String): Int =
        (map[key] as? Number)?.toInt() ?: throw JsonException("missing int '$key'")

    fun optInt(key: String, default: Int = 0): Int = (map[key] as? Number)?.toInt() ?: default

    fun reqLong(key: String): Long =
        (map[key] as? Number)?.toLong() ?: throw JsonException("missing long '$key'")

    fun optLong(key: String): Long? = (map[key] as? Number)?.toLong()

    fun stringify(): String = Json.stringify(this)

    override fun equals(other: Any?): Boolean = other is JsonObj && map == other.map

    override fun hashCode(): Int = map.hashCode()

    override fun toString(): String = stringify()
}

class JsonArr(val list: List<Any?> = emptyList()) {
    val size: Int get() = list.size

    fun <T> mapObjects(f: (JsonObj) -> T): List<T> =
        list.map { f((it as? JsonObj) ?: throw JsonException("expected object in array")) }

    fun strings(): List<String> =
        list.map { (it as? String) ?: throw JsonException("expected string in array") }

    fun ints(): List<Int> =
        list.map { (it as? Number)?.toInt() ?: throw JsonException("expected int in array") }

    fun longs(): List<Long> =
        list.map { (it as? Number)?.toLong() ?: throw JsonException("expected long in array") }

    fun arrays(): List<JsonArr> =
        list.map { (it as? JsonArr) ?: throw JsonException("expected nested array") }

    fun stringify(): String = Json.stringify(this)

    override fun equals(other: Any?): Boolean = other is JsonArr && list == other.list

    override fun hashCode(): Int = list.hashCode()

    override fun toString(): String = stringify()
}

fun jsonObj(vararg pairs: Pair<String, Any?>): JsonObj = JsonObj(linkedMapOf(*pairs))

fun jsonArr(vararg items: Any?): JsonArr = JsonArr(items.toList())

object Json {
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWs()
        if (!parser.eof()) throw JsonException("trailing content at index ${parser.pos}")
        return value
    }

    fun parseObj(text: String): JsonObj =
        (parse(text) as? JsonObj) ?: throw JsonException("expected JSON object")

    fun parseArr(text: String): JsonArr =
        (parse(text) as? JsonArr) ?: throw JsonException("expected JSON array")

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        write(out, value)
        return out.toString()
    }

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(if (value) "true" else "false")
            is Number -> out.append(value.toString())
            is String -> writeString(out, value)
            is JsonObj -> writeMap(out, value.map)
            is JsonArr -> writeList(out, value.list)
            is Map<*, *> -> writeMap(out, value)
            is Iterable<*> -> writeList(out, value)
            else -> throw JsonException("unsupported JSON value: ${value::class}")
        }
    }

    private fun writeMap(out: StringBuilder, map: Map<*, *>) {
        out.append('{')
        var first = true
        for ((k, v) in map) {
            if (!first) out.append(',')
            first = false
            writeString(out, k.toString())
            out.append(':')
            write(out, v)
        }
        out.append('}')
    }

    private fun writeList(out: StringBuilder, items: Iterable<*>) {
        out.append('[')
        var first = true
        for (item in items) {
            if (!first) out.append(',')
            first = false
            write(out, item)
        }
        out.append(']')
    }

    private fun writeString(out: StringBuilder, s: String) {
        out.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        out.append("\\u")
                        val hex = ch.code.toString(16)
                        repeat(4 - hex.length) { out.append('0') }
                        out.append(hex)
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val s: String) {
        var pos = 0
        private var depth = 0

        fun eof(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length) {
                when (s[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(): Any? {
            skipWs()
            if (eof()) throw JsonException("unexpected end of JSON")
            return when (s[pos]) {
                '{' -> nested(::parseObject)
                '[' -> nested(::parseArray)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonException("unexpected char '${s[pos]}' at $pos")
            }
        }

        private fun <T> nested(parse: () -> T): T {
            if (++depth > MAX_DEPTH) throw JsonException("nested too deeply at $pos")
            return parse().also { depth-- }
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (!s.startsWith(expected, pos)) throw JsonException("expected '$expected' at $pos")
            pos += expected.length
            return result
        }

        private fun parseObject(): JsonObj {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (!eof() && s[pos] == '}') {
                pos++
                return JsonObj(map)
            }
            while (true) {
                skipWs()
                if (eof() || s[pos] != '"') throw JsonException("expected object key at $pos")
                val key = parseString()
                skipWs()
                if (eof() || s[pos] != ':') throw JsonException("expected ':' at $pos")
                pos++
                map[key] = parseValue()
                skipWs()
                if (eof()) throw JsonException("unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonObj(map)
                    }
                    else -> throw JsonException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): JsonArr {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (!eof() && s[pos] == ']') {
                pos++
                return JsonArr(list)
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (eof()) throw JsonException("unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonArr(list)
                    }
                    else -> throw JsonException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val out = StringBuilder()
            while (pos < s.length) {
                val ch = s[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (eof()) throw JsonException("unterminated escape")
                        when (val esc = s[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JsonException("truncated \\u escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16)
                                    ?: throw JsonException("invalid \\u escape at $pos")
                                pos += 4
                                out.append(code.toChar())
                            }
                            else -> throw JsonException("invalid escape '\\$esc' at ${pos - 1}")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) throw JsonException("unescaped control char at ${pos - 1}")
                        out.append(ch)
                    }
                }
            }
            throw JsonException("unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            var isFloat = false
            if (s[pos] == '-') pos++
            if (eof()) throw JsonException("invalid number at $start")
            if (s[pos] == '0') {
                pos++
            } else if (s[pos] in '1'..'9') {
                while (!eof() && s[pos] in '0'..'9') pos++
            } else {
                throw JsonException("invalid number at $start")
            }
            if (!eof() && s[pos] == '.') {
                isFloat = true
                pos++
                if (eof() || s[pos] !in '0'..'9') throw JsonException("invalid fraction at $pos")
                while (!eof() && s[pos] in '0'..'9') pos++
            }
            if (!eof() && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (!eof() && (s[pos] == '+' || s[pos] == '-')) pos++
                if (eof() || s[pos] !in '0'..'9') throw JsonException("invalid exponent at $pos")
                while (!eof() && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw JsonException("invalid float '$token'")
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull() ?: throw JsonException("invalid number '$token'")
            }
        }
    }
}
