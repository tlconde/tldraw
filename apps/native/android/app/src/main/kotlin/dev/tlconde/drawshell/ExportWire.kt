package dev.tlconde.drawshell

/**
 * The flat wire format between [ExportScript] and [ExportBridge] (SPEC.md section 7.2). No JSON:
 * every message is a fixed number of fields joined by [SEPARATOR], which occurs neither in base64,
 * nor in a hex id, nor in a percent-encoded field. No Android types, so it is covered by JVM tests.
 *
 * Page to native:
 * - `open|<id>`: the user activated a download link and the script took it over. `<id>` is 32
 *   lowercase hex characters the script chose at random; it names the operation from then on.
 * - `chunk|<id>|<base64>`: the next at most [CHUNK_BYTES] bytes.
 * - `end|<id>|<byte count>|<name>|<mime>`: all bytes are sent. Name and MIME type are
 *   percent-encoded UTF-8 (`encodeURIComponent`).
 * - `fail|<id>|<reason>`: the script gave up; reason is one of [FailReason].
 * - `busy`: a download link was activated while the script was still sending another export.
 *
 * Native to page, see [reply]: `ack|<id>` (ready for the next message), `done|<id>` (all bytes
 * are on disk), `abort|<id>` (stop now and release everything).
 *
 * [parse] checks the total length first, then the field count, then the operation id, then the
 * fields. Anything that fails a check is malformed and yields null; the caller drops it without
 * touching any state.
 */
internal object ExportWire {

    const val SEPARATOR = '|'
    const val ID_CHARS = 32

    /** Bytes per chunk. */
    const val CHUNK_BYTES = 256 * 1024

    /** Base64 of one full chunk, padding included. */
    const val MAX_CHUNK_CHARS = (CHUNK_BYTES + 2) / 3 * 4

    /** Characters of the file name and the MIME type the script sends before encoding them. */
    const val MAX_NAME_CHARS = 1024
    const val MAX_MIME_CHARS = 255

    /**
     * `encodeURIComponent` spells one UTF-16 unit in at most nine characters (three UTF-8 bytes,
     * each `%XX`); a surrogate pair takes twelve for two units.
     */
    private const val MAX_ENCODED_PER_CHAR = 9
    const val MAX_NAME_FIELD_CHARS = MAX_NAME_CHARS * MAX_ENCODED_PER_CHAR
    const val MAX_MIME_FIELD_CHARS = MAX_MIME_CHARS * MAX_ENCODED_PER_CHAR

    /** The longest message of any type: a full chunk. */
    const val MAX_MESSAGE_CHARS = "chunk".length + 1 + ID_CHARS + 1 + MAX_CHUNK_CHARS

    /** Native replies are this short; the script ignores anything longer. */
    const val MAX_REPLY_CHARS = 64

    private const val MAX_COUNT_DIGITS = 12

    enum class FailReason(val wire: String) {
        /** Over [FileRules.MAX_EXPORT_BYTES]. */
        TOO_LARGE("large"),

        /** An `https:` fetch failed or was redirected off the site. */
        NETWORK("net"),

        /** Anything else, including the script's own timeouts. */
        OTHER("error"),
    }

    sealed class PageMessage {
        data class Open(val id: String) : PageMessage()
        data class Chunk(val id: String, val base64: String) : PageMessage()
        data class End(val id: String, val byteCount: Long, val name: String, val mime: String) : PageMessage()
        data class Fail(val id: String, val reason: FailReason) : PageMessage()
        data object Busy : PageMessage()
    }

    enum class Reply(val wire: String) { ACK("ack"), DONE("done"), ABORT("abort") }

    fun reply(reply: Reply, id: String): String = "${reply.wire}$SEPARATOR$id"

    fun parse(text: String): PageMessage? {
        if (text.length > MAX_MESSAGE_CHARS) return null
        val fields = splitFields(text, 5) ?: return null
        val type = fields[0]
        val expected = when (type) {
            "open" -> 2
            "chunk" -> 3
            "end" -> 5
            "fail" -> 3
            "busy" -> 1
            else -> return null
        }
        if (fields.size != expected) return null
        if (type == "busy") return PageMessage.Busy
        val id = fields[1]
        if (!isId(id)) return null
        return when (type) {
            "open" -> PageMessage.Open(id)
            "chunk" -> fields[2].takeIf(::isChunk)?.let { PageMessage.Chunk(id, it) }
            "end" -> {
                val count = parseCount(fields[2]) ?: return null
                if (fields[3].length > MAX_NAME_FIELD_CHARS || fields[4].length > MAX_MIME_FIELD_CHARS) return null
                val name = percentDecode(fields[3]) ?: return null
                val mime = percentDecode(fields[4]) ?: return null
                PageMessage.End(id, count, name, mime)
            }
            "fail" -> FailReason.entries.firstOrNull { it.wire == fields[2] }?.let { PageMessage.Fail(id, it) }
            else -> null
        }
    }

    /** Splits [text] at [SEPARATOR]; null when it has more than [max] fields. */
    private fun splitFields(text: String, max: Int): List<String>? {
        val fields = ArrayList<String>(max)
        var start = 0
        while (true) {
            val at = text.indexOf(SEPARATOR, start)
            if (fields.size == max - 1 && at >= 0) return null
            if (at < 0) {
                fields.add(text.substring(start))
                return fields
            }
            fields.add(text.substring(start, at))
            start = at + 1
        }
    }

    fun isId(text: String): Boolean =
        text.length == ID_CHARS && text.all { it in '0'..'9' || it in 'a'..'f' }

    /**
     * Standard base64 with padding, one to [MAX_CHUNK_CHARS] characters, `=` only at the end,
     * decoding to at most [CHUNK_BYTES] bytes.
     */
    private fun isChunk(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_CHUNK_CHARS || text.length % 4 != 0) return false
        val padding = text.length - text.trimEnd('=').length
        if (padding > 2) return false
        if (text.length / 4 * 3 - padding > CHUNK_BYTES) return false
        for (i in 0 until text.length - padding) {
            val c = text[i]
            if (!(c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/')) return false
        }
        return true
    }

    /** A decimal byte count from 0 to [FileRules.MAX_EXPORT_BYTES], no sign, no leading zeros. */
    private fun parseCount(text: String): Long? {
        if (text.isEmpty() || text.length > MAX_COUNT_DIGITS || !text.all { it in '0'..'9' }) return null
        if (text.length > 1 && text[0] == '0') return null
        return text.toLong().takeIf { it <= FileRules.MAX_EXPORT_BYTES }
    }

    /**
     * Strict inverse of `encodeURIComponent`: only its unreserved characters and `%XX` escapes
     * that decode to valid UTF-8. Returns null for anything else.
     */
    fun percentDecode(text: String): String? {
        val bytes = java.io.ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '%' -> {
                    if (i + 2 >= text.length) return null
                    val hi = NavigationPolicy.ParsedUrl.asciiHex(text[i + 1])
                    val lo = NavigationPolicy.ParsedUrl.asciiHex(text[i + 2])
                    if (hi < 0 || lo < 0) return null
                    bytes.write(hi * 16 + lo)
                    i += 3
                }
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-_.!~*'()" -> {
                    bytes.write(c.code)
                    i += 1
                }
                else -> return null
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }
}
