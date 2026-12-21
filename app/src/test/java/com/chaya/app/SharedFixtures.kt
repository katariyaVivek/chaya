package com.chaya.app

import java.io.File

internal object SharedFixtures {
    private val fixturesDir = File("../desktop/core/tests/fixtures")

    fun load(name: String): JsonObj {
        val file = File(fixturesDir, name)
        check(file.isFile) { "Missing shared fixture: ${file.canonicalPath}" }
        val parsed = Parser(file.readText()).parseValue()
        return parsed as? JsonObj
            ?: error("Expected JSON object at root of ${file.canonicalPath}")
    }
}

internal class JsonObj(private val map: Map<String, Any?>) {
    fun contains(key: String): Boolean = map.containsKey(key)

    fun isNull(key: String): Boolean = map[key] == null

    fun str(key: String): String =
        map[key] as? String ?: error("Expected string for '$key', got ${map[key]}")

    fun optStr(key: String): String? = map[key]?.let {
        it as? String ?: error("Expected string or null for '$key', got $it")
    }

    fun int(key: String): Int =
        (map[key] as? Number)?.toInt() ?: error("Expected int for '$key', got ${map[key]}")

    fun optInt(key: String): Int? = map[key]?.let {
        (it as? Number)?.toInt() ?: error("Expected int or null for '$key', got $it")
    }

    fun long(key: String): Long =
        (map[key] as? Number)?.toLong() ?: error("Expected long for '$key', got ${map[key]}")

    fun optLong(key: String): Long? = map[key]?.let {
        (it as? Number)?.toLong() ?: error("Expected long or null for '$key', got $it")
    }

    fun double(key: String): Double =
        (map[key] as? Number)?.toDouble() ?: error("Expected double for '$key', got ${map[key]}")

    fun optDouble(key: String): Double? = map[key]?.let {
        (it as? Number)?.toDouble() ?: error("Expected double or null for '$key', got $it")
    }

    fun bool(key: String): Boolean =
        map[key] as? Boolean ?: error("Expected boolean for '$key', got ${map[key]}")

    fun obj(key: String): JsonObj =
        map[key] as? JsonObj ?: error("Expected object for '$key', got ${map[key]}")

    fun optObj(key: String): JsonObj? = map[key]?.let {
        it as? JsonObj ?: error("Expected object or null for '$key', got $it")
    }

    fun arr(key: String): List<Any?> {
        val value = map[key]
        if (value !is List<*>) error("Expected array for '$key', got $value")
        return value
    }

    fun objList(key: String): List<JsonObj> = arr(key).map {
        it as? JsonObj ?: error("Expected object element in '$key', got $it")
    }

    fun strList(key: String): List<String> = arr(key).map {
        it as? String ?: error("Expected string element in '$key', got $it")
    }

    fun optStrList(key: String): List<String>? = map[key]?.let { value ->
        if (value !is List<*>) error("Expected array or null for '$key', got $value")
        value.map { it as? String ?: error("Expected string element in '$key', got $it") }
    }

    fun intList(key: String): List<Int> = arr(key).map {
        (it as? Number)?.toInt() ?: error("Expected int element in '$key', got $it")
    }

    fun longList(key: String): List<Long> = arr(key).map {
        (it as? Number)?.toLong() ?: error("Expected long element in '$key', got $it")
    }

    fun optLongList(key: String): List<Long>? = map[key]?.let { value ->
        if (value !is List<*>) error("Expected array or null for '$key', got $value")
        value.map { (it as? Number)?.toLong() ?: error("Expected long element in '$key', got $it") }
    }

    fun doubleList(key: String): List<Double> = arr(key).map {
        (it as? Number)?.toDouble() ?: error("Expected double element in '$key', got $it")
    }

    fun toJsonString(): String = buildString { appendJson(this@JsonObj, this) }

    companion object {
        private fun appendJson(value: Any?, out: StringBuilder) {
            when (value) {
                null -> out.append("null")
                is Boolean, is Number -> out.append(value.toString())
                is String -> appendString(value, out)
                is JsonObj -> {
                    out.append('{')
                    var first = true
                    for ((k, v) in value.map) {
                        if (!first) out.append(',')
                        first = false
                        appendString(k, out)
                        out.append(':')
                        appendJson(v, out)
                    }
                    out.append('}')
                }
                is List<*> -> {
                    out.append('[')
                    for (i in value.indices) {
                        if (i > 0) out.append(',')
                        appendJson(value[i], out)
                    }
                    out.append(']')
                }
                else -> error("Unsupported JSON value: $value")
            }
        }

        private fun appendString(s: String, out: StringBuilder) {
            out.append('"')
            for (c in s) {
                when (c) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> if (c.code < 0x20) {
                        out.append("\\u")
                        out.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(c)
                    }
                }
            }
            out.append('"')
        }
    }
}

private class Parser(private val text: String) {
    private var pos = 0

    fun parseValue(): Any? {
        skipWhitespace()
        if (pos >= text.length) error("Unexpected end of JSON")
        return when (text[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> consume("true", true)
            'f' -> consume("false", false)
            'n' -> consume("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> error("Unexpected character '${text[pos]}' at position $pos")
        }
    }

    private fun parseObject(): JsonObj {
        pos++ // '{'
        skipWhitespace()
        val result = LinkedHashMap<String, Any?>()
        if (pos < text.length && text[pos] == '}') {
            pos++
            return JsonObj(result)
        }
        while (true) {
            skipWhitespace()
            if (pos >= text.length || text[pos] != '"') {
                error("Expected object key at position $pos")
            }
            val key = parseString()
            skipWhitespace()
            expect(':')
            val value = parseValue()
            result[key] = value
            skipWhitespace()
            when {
                pos < text.length && text[pos] == ',' -> pos++
                pos < text.length && text[pos] == '}' -> {
                    pos++
                    return JsonObj(result)
                }
                else -> error("Expected ',' or '}' at position $pos")
            }
        }
    }

    private fun parseArray(): List<Any?> {
        pos++ // '['
        skipWhitespace()
        val result = ArrayList<Any?>()
        if (pos < text.length && text[pos] == ']') {
            pos++
            return result
        }
        while (true) {
            result.add(parseValue())
            skipWhitespace()
            when {
                pos < text.length && text[pos] == ',' -> pos++
                pos < text.length && text[pos] == ']' -> {
                    pos++
                    return result
                }
                else -> error("Expected ',' or ']' at position $pos")
            }
        }
    }

    private fun parseString(): String {
        pos++ // '"'
        val out = StringBuilder()
        while (pos < text.length) {
            val c = text[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= text.length) error("Unterminated escape at position $pos")
                    when (val esc = text[pos++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) error("Truncated unicode escape at $pos")
                            val hex = text.substring(pos, pos + 4)
                            out.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> error("Unknown escape '\\$esc' at position $pos")
                    }
                }
                else -> out.append(c)
            }
        }
        error("Unterminated string")
    }

    private fun parseNumber(): Number {
        val start = pos
        if (text[pos] == '-') pos++
        while (pos < text.length && text[pos] in '0'..'9') pos++
        var isFloat = false
        if (pos < text.length && text[pos] == '.') {
            isFloat = true
            pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
            isFloat = true
            pos++
            if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        val slice = text.substring(start, pos)
        return if (isFloat) slice.toDouble() else slice.toLong()
    }

    private fun <T> consume(literal: String, value: T): T {
        if (!text.startsWith(literal, pos)) {
            error("Expected '$literal' at position $pos")
        }
        pos += literal.length
        return value
    }

    private fun expect(expected: Char) {
        if (pos >= text.length || text[pos] != expected) {
            error("Expected '$expected' at position $pos")
        }
        pos++
    }

    private fun skipWhitespace() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }
}
