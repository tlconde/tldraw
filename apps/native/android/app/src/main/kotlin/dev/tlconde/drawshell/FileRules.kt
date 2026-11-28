package dev.tlconde.drawshell

/**
 * Pure helpers for the file bridge (SPEC.md section 7). No Android types, so they are covered by
 * JVM unit tests.
 */
object FileRules {

    /** Export size cap for the script bridge (SPEC.md section 7.2). */
    const val MAX_EXPORT_BYTES: Long = 100L * 1024 * 1024

    fun copyImport(input: java.io.InputStream, output: java.io.OutputStream, limit: Long = MAX_EXPORT_BYTES) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return
            total += count
            if (count == 0 || total > limit) throw java.io.IOException("Import exceeds limit or stalled")
            output.write(buffer, 0, count)
        }
    }

    const val FALLBACK_NAME = "tldraw-home-export"
    const val MAX_NAME_LENGTH = 120
    private const val MAX_EXTENSION_LENGTH = 16

    /** Path separators, characters that common file systems reject, and control characters. */
    private val UNSAFE = Regex("[/\\\\:*?\"<>|\\u0000-\\u001F\\u007F]")

    /**
     * Makes a page-supplied file name safe to offer in a save dialog or to use in Downloads:
     * no path separators, no leading dots, at most [MAX_NAME_LENGTH] characters (the extension is
     * kept when the name is shortened), and [FALLBACK_NAME] when nothing usable is left.
     */
    fun sanitizeFileName(raw: String?): String {
        if (raw == null) return FALLBACK_NAME
        // Only the last path segment counts, whichever separator the page used.
        val lastSegment = raw.substringAfterLast('/').substringAfterLast('\\')
        var name = UNSAFE.replace(lastSegment, "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimStart('.', ' ')
            .trimEnd('.', ' ')
        if (name.isEmpty() || name.all { it == '_' }) return FALLBACK_NAME

        if (name.length > MAX_NAME_LENGTH) {
            val dot = name.lastIndexOf('.')
            val extension = if (dot > 0 && name.length - dot <= MAX_EXTENSION_LENGTH + 1) name.substring(dot) else ""
            name = name.substring(0, MAX_NAME_LENGTH - extension.length).trimEnd('.', ' ') + extension
        }
        return name
    }

    /**
     * The longest header (`data:` up to the comma) the page script accepts in a `data:` export.
     * Real exports carry a MIME type and `;base64`, far below this.
     */
    const val MAX_DATA_URL_HEADER_CHARS = 1024

    /**
     * Maximum raw character length scanned for a `data:` URL before rejecting in O(1): the header
     * cap plus 3 chars per byte of [MAX_EXPORT_BYTES] (covering even a 100% percent-encoded payload
     * or whitespace-wrapped base64). Decoded bytes are then counted exactly by
     * [dataUrlDecodedSize] (and the matching loop in [ExportScript]) so multi-byte UTF-8
     * characters and unpadded base64 can never slip past [MAX_EXPORT_BYTES].
     */
    const val MAX_DATA_URL_CHARS: Long = MAX_DATA_URL_HEADER_CHARS + MAX_EXPORT_BYTES * 3L

    /** Outcome of counting the decoded payload bytes of a `data:` URL before calling Fetch. */
    sealed class DataUrlSize {
        data class Ok(val bytes: Long) : DataUrlSize()
        data object TooLarge : DataUrlSize()
        data object Invalid : DataUrlSize()
    }

    // C0 controls like \f (0x0C) are percent-encoded (%0C) by URL parsing and are NOT treated as
    // ASCII whitespace by Fetch's data: processor. Only literal space (0x20) may surround `base64`
    // without turning the URL into a non-base64 payload. A header with tab, LF or CR never gets
    // here: see [dataUrlDecodedSize].
    private val BASE64_HEADER = Regex("; *[bB][aA][sS][eE]64 *\\z")

    /**
     * Counts the decoded byte size of a `data:` URL payload (matching WHATWG URL + Fetch `data:`
     * processing) without copying or decoding the payload, refusing payloads at or above
     * [maxBytes] (default [MAX_EXPORT_BYTES]) before submitting the URL to Fetch. Mirrors the
     * pre-Fetch check in [ExportScript].
     *
     * Engines disagree about ASCII tab, LF and CR inside a `data:` URL: the URL standard strips
     * them, Chromium keeps them as `%09`, `%0A`, `%0D` (measured in Chrome 158, where
     * `data:text/plain;\tbase64,AAAA` is the four bytes `AAAA`). So the count is never below either
     * reading: before the comma they are refused, in a plain payload each counts as one byte and
     * splits a percent escape, and in a base64 payload they are whitespace in both readings. For a
     * URL without them the count is exact.
     */
    fun dataUrlDecodedSize(raw: CharSequence, maxBytes: Long = MAX_EXPORT_BYTES): DataUrlSize {
        val rawLen = raw.length
        var start = 0
        while (start < rawLen && raw[start] <= ' ') start++
        if (rawLen - start < 5) return DataUrlSize.Invalid
        if (!raw.subSequence(start, start + 5).toString().equals("data:", ignoreCase = true)) {
            return DataUrlSize.Invalid
        }
        var end = rawLen
        while (end > start + 5 && raw[end - 1] <= ' ') end--
        if ((end - start).toLong() > MAX_DATA_URL_CHARS) return DataUrlSize.TooLarge

        val headerLimit = minOf(end, start + MAX_DATA_URL_HEADER_CHARS + 1)
        var comma = -1
        for (idx in (start + 5) until headerLimit) {
            val ch = raw[idx]
            // '?' starts a query, where URL parsing encodes the space in `; base64`.
            if (ch == '#' || ch == '?' || ch == '\t' || ch == '\n' || ch == '\r') return DataUrlSize.Invalid
            if (ch == ',') {
                comma = idx
                break
            }
        }
        if (comma < 0) return DataUrlSize.Invalid

        val header = raw.subSequence(start + 5, comma).toString()
        if (header.startsWith("/")) return DataUrlSize.Invalid
        val isBase64 = BASE64_HEADER.containsMatchIn(header)

        // The value of a percent escape whose two hex digits directly follow the '%' at [pos], or -1.
        fun escapeAt(pos: Int): Int {
            if (pos + 2 >= end) return -1
            val hi = NavigationPolicy.ParsedUrl.asciiHex(raw[pos + 1])
            val lo = NavigationPolicy.ParsedUrl.asciiHex(raw[pos + 2])
            return if (hi >= 0 && lo >= 0) (hi shl 4) or lo else -1
        }

        if (isBase64) {
            var digits = 0L
            var pad = 0
            var i = comma + 1
            while (i < end) {
                val c = raw[i]
                if (c == '#') break
                val byteVal: Int
                if (c == '%') {
                    byteVal = escapeAt(i)
                    if (byteVal < 0) return DataUrlSize.Invalid
                    i += 3
                } else if (c.code < 0x80) {
                    byteVal = c.code
                    i++
                } else {
                    return DataUrlSize.Invalid
                }
                when {
                    byteVal == 0x09 || byteVal == 0x0A || byteVal == 0x0C || byteVal == 0x0D || byteVal == 0x20 -> Unit
                    byteVal == '='.code -> {
                        pad++
                        if (pad > 2) return DataUrlSize.Invalid
                    }
                    isBase64Digit(byteVal) -> {
                        if (pad > 0) return DataUrlSize.Invalid
                        digits++
                        if ((digits * 3L) / 4L >= maxBytes) return DataUrlSize.TooLarge
                    }
                    else -> return DataUrlSize.Invalid
                }
            }
            if (digits % 4L == 1L) return DataUrlSize.Invalid
            if (pad > 0 && (digits + pad) % 4L != 0L) return DataUrlSize.Invalid
            val decoded = (digits * 3L) / 4L
            return if (decoded >= maxBytes) DataUrlSize.TooLarge else DataUrlSize.Ok(decoded)
        }

        var bytes = 0L
        var i = comma + 1
        while (i < end) {
            val c = raw[i]
            if (c == '#') break
            if (c == '%' && escapeAt(i) >= 0) {
                bytes += 1
                i += 3
            } else if (c.code < 0x80) {
                // Includes tab, LF and CR: one byte each where the engine keeps them.
                bytes += 1
                i++
            } else if (c.code < 0x800) {
                bytes += 2
                i++
            } else if (c.code in 0xD800..0xDBFF && i + 1 < end && raw[i + 1].code in 0xDC00..0xDFFF) {
                bytes += 4
                i += 2
            } else {
                // BMP U+0800..U+FFFF (3 UTF-8 bytes, e.g. '€') or lone surrogate (U+FFFD -> 3 bytes).
                bytes += 3
                i++
            }
            if (bytes >= maxBytes) return DataUrlSize.TooLarge
        }
        return if (bytes >= maxBytes) DataUrlSize.TooLarge else DataUrlSize.Ok(bytes)
    }

    private fun isBase64Digit(b: Int): Boolean =
        b in 'A'.code..'Z'.code || b in 'a'.code..'z'.code || b in '0'.code..'9'.code || b == '+'.code || b == '/'.code

    /** What the system file picker should be asked for. */
    data class PickerFilter(val type: String, val extraMimeTypes: List<String>)

    /**
     * Turns the `accept` tokens of an `<input type="file">` into a picker filter. Tokens are MIME
     * types (`image/png`, `image/ *`) or extensions (`.tldr`). An extension that [mimeForExtension]
     * cannot map means the picker must show everything, or that file could never be chosen.
     */
    fun pickerFilter(acceptTypes: Array<String>?, mimeForExtension: (String) -> String?): PickerFilter {
        val tokens = acceptTypes.orEmpty()
            .flatMap { it.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return PickerFilter("*/*", emptyList())

        val mimes = LinkedHashSet<String>()
        for (token in tokens) {
            val mime = when {
                token.startsWith(".") -> mimeForExtension(token.substring(1))
                token.contains('/') -> token
                else -> null
            } ?: return PickerFilter("*/*", emptyList())
            if (mime == "*/*") return PickerFilter("*/*", emptyList())
            mimes.add(mime)
        }
        return if (mimes.size == 1) PickerFilter(mimes.first(), emptyList()) else PickerFilter("*/*", mimes.toList())
    }
}
