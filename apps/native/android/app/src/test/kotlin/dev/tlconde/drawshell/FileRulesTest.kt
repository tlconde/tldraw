package dev.tlconde.drawshell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileRulesTest {

    @Test
    fun keepsOrdinaryNames() {
        assertEquals("My board.png", FileRules.sanitizeFileName("My board.png"))
        assertEquals("shapes.tldr", FileRules.sanitizeFileName("shapes.tldr"))
    }

    @Test
    fun dropsPathSegments() {
        assertEquals("passwd", FileRules.sanitizeFileName("../../etc/passwd"))
        assertEquals("evil.svg", FileRules.sanitizeFileName("C:\\Users\\x\\evil.svg"))
    }

    @Test
    fun removesLeadingDots() {
        assertEquals("bashrc", FileRules.sanitizeFileName(".bashrc"))
        assertEquals("hidden.png", FileRules.sanitizeFileName("...hidden.png"))
    }

    @Test
    fun replacesUnsafeCharacters() {
        assertEquals("a_b_c_.png", FileRules.sanitizeFileName("a:b*c?.png"))
        assertEquals("line_break.svg", FileRules.sanitizeFileName("line\nbreak.svg"))
    }

    @Test
    fun fallsBackWhenEmpty() {
        assertEquals(FileRules.FALLBACK_NAME, FileRules.sanitizeFileName(null))
        assertEquals(FileRules.FALLBACK_NAME, FileRules.sanitizeFileName(""))
        assertEquals(FileRules.FALLBACK_NAME, FileRules.sanitizeFileName("   "))
        assertEquals(FileRules.FALLBACK_NAME, FileRules.sanitizeFileName("..."))
        assertEquals(FileRules.FALLBACK_NAME, FileRules.sanitizeFileName("a/b/"))
    }

    @Test
    fun capsLengthAndKeepsExtension() {
        val long = "x".repeat(500) + ".png"
        val name = FileRules.sanitizeFileName(long)
        assertEquals(FileRules.MAX_NAME_LENGTH, name.length)
        assertTrue(name.endsWith(".png"))
    }

    @Test
    fun dataUrlRawCeilingFitsJsAndJvmIntegers() {
        assertEquals(FileRules.MAX_DATA_URL_HEADER_CHARS + FileRules.MAX_EXPORT_BYTES * 3L, FileRules.MAX_DATA_URL_CHARS)
        assertTrue(FileRules.MAX_DATA_URL_CHARS < (1L shl 53))
        assertTrue(FileRules.MAX_DATA_URL_CHARS < Int.MAX_VALUE)
    }

    @Test
    fun queryInDataHeaderIsRejectedRegardlessOfPayloadSize() {
        val header = "data:text/plain?x; base64,"
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize(header + "AAAA"))
        for (delta in -1..1) {
            val length = FileRules.MAX_EXPORT_BYTES.toInt() + delta
            assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize(repeated(header, 'A', length)))
        }
        assertEquals(FileRules.DataUrlSize.Ok(4), FileRules.dataUrlDecodedSize("data:,A?AA"))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:/bad; base64,AAAA"))
        assertEquals(FileRules.DataUrlSize.Ok(4), FileRules.dataUrlDecodedSize("data:text/plain;baſe64,AAAA"))
    }

    @Test
    fun importCopyChecksBytesBeforeWriting() {
        for (size in 9..11) {
            val bytes = ByteArray(size) { it.toByte() }
            val output = java.io.ByteArrayOutputStream()
            val copy = runCatching { FileRules.copyImport(bytes.inputStream(), output, limit = 10) }
            if (size <= 10) {
                copy.getOrThrow()
                org.junit.Assert.assertArrayEquals(bytes, output.toByteArray())
            } else {
                assertTrue(copy.exceptionOrNull() is java.io.IOException)
                assertTrue(output.size() <= 10)
            }
        }
    }

    private fun repeated(prefix: String, ch: Char, count: Int, suffix: String = ""): CharSequence =
        object : CharSequence {
            override val length: Int = prefix.length + count + suffix.length
            override fun get(index: Int): Char = when {
                index < prefix.length -> prefix[index]
                index < prefix.length + count -> ch
                else -> suffix[index - prefix.length - count]
            }

            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
                val sb = StringBuilder(endIndex - startIndex)
                for (i in startIndex until endIndex) sb.append(this[i])
                return sb.toString()
            }
        }

    @Test
    fun dataUrlBase64CountsDecodedBytesAndRejectsAtOrAbove100MiB() {
        val header = "data:application/octet-stream;base64,"
        // 139,810,132 base64 digits = 104,857,599 bytes (1 byte below 100 MiB): allowed.
        assertEquals(
            FileRules.DataUrlSize.Ok(104_857_599L),
            FileRules.dataUrlDecodedSize(repeated(header, 'A', 139_810_132)),
        )
        // Exact 100 MiB (104,857,600 bytes) with == padding (length 139,810,136): refused.
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated(header, 'A', 139_810_134, "==")),
        )
        // 104,857,601 bytes with = padding (same length 139,810,136): refused.
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated(header, 'A', 139_810_135, "=")),
        )
        // Unpadded 139,810,136 base64 digits = 104,857,602 bytes (two above 100 MiB): refused.
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated(header, 'A', 139_810_136)),
        )
    }

    @Test
    fun dataUrlNonBase64CountsUtf8AndPercentDecodedBytesNotJsLength() {
        val header = "data:text/plain;charset=utf-8,"
        // One euro sign is 1 UTF-16 unit but 3 UTF-8 bytes:
        // 34,952,533 euro signs = 104,857,599 bytes (< 100 MiB): allowed.
        assertEquals(
            FileRules.DataUrlSize.Ok(104_857_599L),
            FileRules.dataUrlDecodedSize(repeated(header, '€', 34_952_533)),
        )
        // 34,952,533 euro signs + 'a' = 104,857,600 bytes (at 100 MiB): refused.
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated(header, '€', 34_952_533, "a")),
        )
        // 34,952,534 euro signs = 34.95M JS units, 104,857,602 bytes (> 100 MiB): refused.
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated(header, '€', 34_952_534)),
        )

        // Small-cap checks for every UTF-8 width, percent escapes, whitespace stripping, and fragments.
        assertEquals(FileRules.DataUrlSize.Ok(9L), FileRules.dataUrlDecodedSize("data:text/plain,€€€", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.TooLarge, FileRules.dataUrlDecodedSize("data:text/plain,€€€a", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(2L), FileRules.dataUrlDecodedSize("data:text/plain,é", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(4L), FileRules.dataUrlDecodedSize("data:text/plain,\uD83D\uDE00", maxBytes = 10))
        // Lone surrogate becomes U+FFFD (3 UTF-8 bytes).
        assertEquals(FileRules.DataUrlSize.Ok(3L), FileRules.dataUrlDecodedSize("data:text/plain,\uD83D", maxBytes = 10))
        // Percent-encoded sequence decodes to 1 byte; # starts fragment. A newline inside an escape
        // is counted, and breaks the escape, as in an engine that keeps it (6 bytes, not 3).
        assertEquals(FileRules.DataUrlSize.Ok(3L), FileRules.dataUrlDecodedSize("data:text/plain,%20%20a#€€€€€€€€", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(6L), FileRules.dataUrlDecodedSize("data:text/plain,%20%\n20a#€€€€€€€€", maxBytes = 10))
        // Base64 forgiving whitespace, percent escapes, unpadded valid, and invalid inputs.
        assertEquals(FileRules.DataUrlSize.Ok(1L), FileRules.dataUrlDecodedSize("data:text/plain;base64, A A %3D = ", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(2L), FileRules.dataUrlDecodedSize("data:text/plain;base64,AAA", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:text/plain;base64,A", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:text/plain;base64,AA=", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:text/plain;base64,€€€€", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:text/plain#no,comma", maxBytes = 10))
    }

    @Test
    fun dataUrlFormFeedAdjacentToBase64IsCountedAsNonBase64LikeFetch() {
        // URL parsing percent-encodes \f (0x0C) to %0C, so Fetch treats `;\fbase64` and `;base64\f`
        // as non-base64 (4 bytes for "AAAA", not 3). Literal space (0x20) is allowed around
        // `base64` (3 bytes for "AAAA").
        assertEquals(FileRules.DataUrlSize.Ok(4L), FileRules.dataUrlDecodedSize("data:text/plain;\u000Cbase64,AAAA", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(4L), FileRules.dataUrlDecodedSize("data:text/plain;base64\u000C,AAAA", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(3L), FileRules.dataUrlDecodedSize("data:text/plain; base64 ,AAAA", maxBytes = 10))

        // At the 100 MiB boundary: 104,857,600 'A's with `;\fbase64` decodes to 104,857,600 bytes
        // in Fetch (not 78,643,200) and must be refused before Fetch.
        assertEquals(
            FileRules.DataUrlSize.Ok(104_857_599L),
            FileRules.dataUrlDecodedSize(repeated("data:text/plain;\u000Cbase64,", 'A', 104_857_599)),
        )
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated("data:text/plain;\u000Cbase64,", 'A', 104_857_600)),
        )
    }

    @Test
    fun dataUrlTabAndNewlineAreNeverUnderCounted() {
        // The URL standard strips tab/LF/CR; Chromium keeps them in a data: URL as %09/%0A/%0D
        // (Chrome 158: fetch of "data:text/plain;\tbase64,AAAA" returns the 4 bytes "AAAA", and
        // "data:text/plain,a\tb\nc\rd" returns 7 bytes). The guard must cover both readings.
        for (header in listOf(
            "data:text/plain;\tbase64,", "data:text/plain;\nbase64,", "data:text/plain;\rbase64,",
            "data:text/plain;base64\t,", "data:text/plain;base64\n,", "data:text/plain; base64 \r,",
            "data:text/plain;ba\tse64,", "data:\ntext/plain;base64,", "data:text/plain\r,",
        )) {
            assertEquals(header, FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize(header + "AAAA", maxBytes = 10))
        }
        // At the 100 MiB boundary a tab beside the marker is refused whatever the payload size.
        for (delta in -1..1) {
            val length = FileRules.MAX_EXPORT_BYTES.toInt() + delta
            assertEquals(
                FileRules.DataUrlSize.Invalid,
                FileRules.dataUrlDecodedSize(repeated("data:text/plain;\tbase64,", 'A', length)),
            )
        }

        // Plain payload: each tab/LF/CR is one byte, and an escape split by one is not an escape.
        assertEquals(FileRules.DataUrlSize.Ok(7L), FileRules.dataUrlDecodedSize("data:text/plain,a\tb\nc\rd", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.TooLarge, FileRules.dataUrlDecodedSize("data:text/plain,a\tb\nc\rd", maxBytes = 7))
        assertEquals(FileRules.DataUrlSize.Ok(4L), FileRules.dataUrlDecodedSize("data:text/plain,%\n41", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(7L), FileRules.dataUrlDecodedSize("data:text/plain,\uD83D\n\uDE00", maxBytes = 10))
        // Leading and trailing whitespace is trimmed by every engine and is not counted.
        assertEquals(FileRules.DataUrlSize.Ok(2L), FileRules.dataUrlDecodedSize("\n data:text/plain,ab\t\n", maxBytes = 10))
        // 104,857,598 tabs + "a" = 104,857,599 bytes where tabs are kept: allowed. One more: refused.
        assertEquals(
            FileRules.DataUrlSize.Ok(104_857_599L),
            FileRules.dataUrlDecodedSize(repeated("data:text/plain,", '\t', 104_857_598, "a")),
        )
        assertEquals(
            FileRules.DataUrlSize.TooLarge,
            FileRules.dataUrlDecodedSize(repeated("data:text/plain,", '\t', 104_857_599, "a")),
        )

        // Base64 payload: tab/LF/CR are whitespace in both readings; a split escape is refused.
        assertEquals(FileRules.DataUrlSize.Ok(3L), FileRules.dataUrlDecodedSize("data:text/plain;base64,AA\tA\r\nA", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Ok(3L), FileRules.dataUrlDecodedSize("data:text/plain;base64,AAA%41", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:text/plain;base64,AAA%\n41", maxBytes = 10))
        assertEquals(FileRules.DataUrlSize.Invalid, FileRules.dataUrlDecodedSize("data:text/plain;base64,AAA%4", maxBytes = 10))
    }

    private val mimeMap = mapOf("png" to "image/png", "svg" to "image/svg+xml", "jpg" to "image/jpeg")

    private fun filter(vararg accept: String) = FileRules.pickerFilter(arrayOf(*accept)) { mimeMap[it] }

    @Test
    fun pickerWithoutAcceptShowsEverything() {
        assertEquals(FileRules.PickerFilter("*/*", emptyList()), FileRules.pickerFilter(null) { null })
        assertEquals(FileRules.PickerFilter("*/*", emptyList()), filter(""))
    }

    @Test
    fun pickerWithOneType() {
        assertEquals(FileRules.PickerFilter("image/*", emptyList()), filter("image/*"))
        assertEquals(FileRules.PickerFilter("image/png", emptyList()), filter(".PNG"))
    }

    @Test
    fun pickerWithSeveralTypes() {
        assertEquals(
            FileRules.PickerFilter("*/*", listOf("image/png", "image/svg+xml")),
            filter("image/png,.svg", ".png"),
        )
    }

    @Test
    fun pickerWithUnknownExtensionShowsEverything() {
        assertEquals(FileRules.PickerFilter("*/*", emptyList()), filter("image/png", ".tldr"))
    }
}
