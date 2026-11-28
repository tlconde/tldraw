package dev.tlconde.drawshell

/**
 * A small strict JSON reader for the shared test vectors. The app has no JSON dependency and
 * `org.json` in the unit-test `android.jar` is a stub, so the tests carry their own reader.
 * Objects become `Map<String, Any?>`, arrays `List<Any?>`, numbers `Double`.
 */
internal class MiniJson private constructor(private val text: String) {
    private var pos = 0

    companion object {
        fun parse(text: String): Any? {
            val reader = MiniJson(text)
            val value = reader.readValue()
            reader.skipWhitespace()
            require(reader.pos == text.length) { "Trailing data at ${reader.pos}" }
            return value
        }
    }

    private fun readValue(): Any? {
        skipWhitespace()
        require(pos < text.length) { "Unexpected end of JSON" }
        return when (val c = text[pos]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> if (c == '-' || c.isDigit()) readNumber() else error("Unexpected '$c' at $pos")
        }
    }

    private fun readObject(): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        pos++
        skipWhitespace()
        if (peek() == '}') { pos++; return result }
        while (true) {
            skipWhitespace()
            val key = readString()
            skipWhitespace()
            expect(':')
            result[key] = readValue()
            skipWhitespace()
            when (next()) {
                ',' -> continue
                '}' -> return result
                else -> error("Expected , or } at ${pos - 1}")
            }
        }
    }

    private fun readArray(): List<Any?> {
        val result = ArrayList<Any?>()
        pos++
        skipWhitespace()
        if (peek() == ']') { pos++; return result }
        while (true) {
            result.add(readValue())
            skipWhitespace()
            when (next()) {
                ',' -> continue
                ']' -> return result
                else -> error("Expected , or ] at ${pos - 1}")
            }
        }
    }

    private fun readString(): String {
        expect('"')
        val sb = StringBuilder()
        while (true) {
            val c = next()
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> when (val e = next()) {
                    '"', '\\', '/' -> sb.append(e)
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        require(pos + 4 <= text.length) { "Bad \\u escape" }
                        sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                        pos += 4
                    }
                    else -> error("Bad escape \\$e")
                }
                c < ' ' -> error("Control character in string at ${pos - 1}")
                else -> sb.append(c)
            }
        }
    }

    private fun readNumber(): Double {
        val start = pos
        while (pos < text.length && (text[pos].isDigit() || text[pos] in "+-.eE")) pos++
        return text.substring(start, pos).toDouble()
    }

    private fun literal(word: String, value: Any?): Any? {
        require(text.startsWith(word, pos)) { "Bad literal at $pos" }
        pos += word.length
        return value
    }

    private fun skipWhitespace() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }

    private fun peek(): Char? = text.getOrNull(pos)

    private fun next(): Char {
        require(pos < text.length) { "Unexpected end of JSON" }
        return text[pos++]
    }

    private fun expect(c: Char) {
        val got = next()
        require(got == c) { "Expected '$c' but got '$got' at ${pos - 1}" }
    }
}
