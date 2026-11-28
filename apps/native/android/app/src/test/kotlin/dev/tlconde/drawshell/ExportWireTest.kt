package dev.tlconde.drawshell

import dev.tlconde.drawshell.ExportWire.FailReason
import dev.tlconde.drawshell.ExportWire.PageMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportWireTest {

    private val id = "0123456789abcdef0123456789abcdef"
    private val otherId = "fedcba9876543210fedcba9876543210"

    private fun parse(text: String) = ExportWire.parse(text)

    @Test
    fun parsesEveryValidMessage() {
        assertEquals(PageMessage.Open(id), parse("open|$id"))
        assertEquals(PageMessage.Chunk(id, "AAEC/w=="), parse("chunk|$id|AAEC/w=="))
        assertEquals(PageMessage.Chunk(id, "aGk+"), parse("chunk|$id|aGk+"))
        assertEquals(
            PageMessage.End(id, 4, "Untitled file.tldr", "application/json"),
            parse("end|$id|4|Untitled%20file.tldr|application%2Fjson"),
        )
        assertEquals(PageMessage.End(id, 0, "", ""), parse("end|$id|0||"))
        assertEquals(PageMessage.Fail(id, FailReason.TOO_LARGE), parse("fail|$id|large"))
        assertEquals(PageMessage.Fail(id, FailReason.NETWORK), parse("fail|$id|net"))
        assertEquals(PageMessage.Fail(id, FailReason.OTHER), parse("fail|$id|error"))
        assertEquals(PageMessage.Busy, parse("busy"))
    }

    @Test
    fun keepsTheIdSoTheCallerCanMatchItToTheActiveOperation() {
        // The parser does not know the active operation; it hands back the id for the caller to
        // compare. Two different ids never compare equal.
        val a = parse("chunk|$id|AAAA") as PageMessage.Chunk
        val b = parse("chunk|$otherId|AAAA") as PageMessage.Chunk
        assertEquals(id, a.id)
        assertEquals(otherId, b.id)
        assertFalse(a.id == b.id)
    }

    @Test
    fun rejectsMalformedIds() {
        for (bad in listOf("", "0123", id.uppercase(), id + "0", id.dropLast(1), id.replaceFirst('0', 'g'), "../$id".take(32))) {
            assertNull("id '$bad'", parse("open|$bad"))
            assertNull("id '$bad'", parse("chunk|$bad|AAAA"))
            assertNull("id '$bad'", parse("fail|$bad|large"))
        }
    }

    @Test
    fun rejectsWrongFieldCounts() {
        assertNull(parse(""))
        assertNull(parse("open"))
        assertNull(parse("open|$id|extra"))
        assertNull(parse("chunk|$id"))
        assertNull(parse("chunk|$id|AAAA|AAAA"))
        assertNull(parse("end|$id|4|name"))
        assertNull(parse("end|$id|4|name|mime|more"))
        assertNull(parse("end|$id|4|a|b|c|d|e|f|g"))
        assertNull(parse("fail|$id"))
        assertNull(parse("busy|$id"))
        assertNull(parse("|"))
        assertNull(parse("||||||||"))
    }

    @Test
    fun rejectsUnknownTypesAndReasons() {
        assertNull(parse("start|$id"))
        assertNull(parse("OPEN|$id"))
        assertNull(parse(" open|$id"))
        assertNull(parse("{\"t\":\"open\",\"op\":\"$id\"}"))
        assertNull(parse("fail|$id|timeout"))
        assertNull(parse("fail|$id|"))
    }

    @Test
    fun rejectsBadChunks() {
        assertNull(parse("chunk|$id|"))
        assertNull(parse("chunk|$id|AAA"))
        assertNull(parse("chunk|$id|AA=A"))
        assertNull(parse("chunk|$id|A==="))
        assertNull(parse("chunk|$id|AA-_"))
        assertNull(parse("chunk|$id|AA A"))
        assertNull(parse("chunk|$id|AA%3D"))
    }

    @Test
    fun rejectsBadEndFields() {
        assertNull(parse("end|$id|-1|a|b"))
        assertNull(parse("end|$id|+4|a|b"))
        assertNull(parse("end|$id|04|a|b"))
        assertNull(parse("end|$id||a|b"))
        assertNull(parse("end|$id|4x|a|b"))
        assertNull(parse("end|$id|${FileRules.MAX_EXPORT_BYTES + 1}|a|b"))
        assertNull(parse("end|$id|99999999999999999999|a|b"))
        // Percent-encoding must be strict and decode to UTF-8.
        assertNull(parse("end|$id|4|a b|x"))
        assertNull(parse("end|$id|4|a+b|x"))
        assertNull(parse("end|$id|4|%zz|x"))
        assertNull(parse("end|$id|4|%4|x"))
        assertNull(parse("end|$id|4|%|x"))
        assertNull(parse("end|$id|4|%C0%AE|x"))
        assertNull(parse("end|$id|4|%ED%A0%80|x")) // a lone surrogate
        assertNull(parse("end|$id|4|a/b|x"))
        assertEquals(
            PageMessage.End(id, FileRules.MAX_EXPORT_BYTES, "é😀|,", "image/png"),
            parse("end|$id|${FileRules.MAX_EXPORT_BYTES}|%C3%A9%F0%9F%98%80%7C%2C|image%2Fpng"),
        )
    }

    @Test
    fun lengthIsCheckedFirst() {
        // A full chunk: CHUNK_BYTES bytes, which in base64 ends in two padding characters.
        val fullChunk = "A".repeat(ExportWire.MAX_CHUNK_CHARS - 2) + "=="
        val atLimit = "chunk|$id|$fullChunk"
        assertEquals(ExportWire.MAX_MESSAGE_CHARS, atLimit.length)
        assertEquals(PageMessage.Chunk(id, fullChunk), parse(atLimit))
        // The same length without padding would decode to two bytes more than a chunk may hold.
        assertNull(parse("chunk|$id|" + "A".repeat(ExportWire.MAX_CHUNK_CHARS)))
        assertNull(parse("chunk|$id|" + "A".repeat(ExportWire.MAX_CHUNK_CHARS - 1) + "="))
        // One character more is refused even though it is otherwise well formed base64.
        assertNull(parse("chunk|$id|${fullChunk}AAAA".take(ExportWire.MAX_MESSAGE_CHARS + 1)))
        assertNull(parse("chunk|$id|${fullChunk}AAAA"))
        // A huge message full of separators is refused without being split.
        assertNull(parse("|".repeat(10_000_000)))
        assertNull(parse("open|$id" + " ".repeat(ExportWire.MAX_MESSAGE_CHARS)))
    }

    @Test
    fun endFieldsAreBounded() {
        val name = "a".repeat(ExportWire.MAX_NAME_FIELD_CHARS)
        assertTrue(parse("end|$id|1|$name|x") is PageMessage.End)
        assertNull(parse("end|$id|1|${name}a|x"))
        val mime = "a".repeat(ExportWire.MAX_MIME_FIELD_CHARS)
        assertTrue(parse("end|$id|1|x|$mime") is PageMessage.End)
        assertNull(parse("end|$id|1|x|${mime}a"))
        // The largest end message the script can produce fits the overall limit.
        val longest = "end|$id|${FileRules.MAX_EXPORT_BYTES}|$name|$mime"
        assertTrue(longest.length <= ExportWire.MAX_MESSAGE_CHARS)
    }

    @Test
    fun chunkSizesMatchTheCap() {
        assertEquals(349_528, ExportWire.MAX_CHUNK_CHARS)
        assertTrue(ExportWire.CHUNK_BYTES < FileRules.MAX_EXPORT_BYTES)
    }

    @Test
    fun repliesAreTwoShortFields() {
        assertEquals("ack|$id", ExportWire.reply(ExportWire.Reply.ACK, id))
        assertEquals("done|$id", ExportWire.reply(ExportWire.Reply.DONE, id))
        assertEquals("abort|$id", ExportWire.reply(ExportWire.Reply.ABORT, id))
        for (r in ExportWire.Reply.entries) {
            assertTrue(ExportWire.reply(r, id).length <= ExportWire.MAX_REPLY_CHARS)
        }
    }

    @Test
    fun percentDecodeIsTheInverseOfEncodeUriComponent() {
        // encodeURIComponent leaves exactly these unescaped.
        assertEquals("AZaz09-_.!~*'()", ExportWire.percentDecode("AZaz09-_.!~*'()"))
        assertEquals("a b", ExportWire.percentDecode("a%20b"))
        assertEquals("%", ExportWire.percentDecode("%25"))
        assertNull(ExportWire.percentDecode("a%2"))
        assertNull(ExportWire.percentDecode("é"))
    }
}
