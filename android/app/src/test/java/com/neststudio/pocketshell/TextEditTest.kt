package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.EditRefusal
import com.neststudio.pocketshell.core.EditSession
import com.neststudio.pocketshell.core.LineEnding
import com.neststudio.pocketshell.core.Sha256
import com.neststudio.pocketshell.core.TextEdit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextEditTest {
    private val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    @Test
    fun crlfFileComesBackAsCrlf() {
        val bytes = "a\r\n가\r\n".toByteArray()
        val f = TextEdit.decode(bytes)!!
        assertEquals("a\n가\n", f.text)
        assertEquals(LineEnding.CRLF, f.lineEnding)
        assertFalse(f.bom)
        assertArrayEquals(bytes, TextEdit.encode(f.text, f.bom, f.lineEnding))
        assertArrayEquals("a\r\n가\r\nnew\r\n".toByteArray(), TextEdit.encode(f.text + "new\n", f.bom, f.lineEnding))
    }

    @Test
    fun lfFileStaysLf() {
        val f = TextEdit.decode("x\ny".toByteArray())!!
        assertEquals(LineEnding.LF, f.lineEnding)
        assertArrayEquals("x\ny!".toByteArray(), TextEdit.encode(f.text + "!", f.bom, f.lineEnding))
        assertEquals(LineEnding.LF, TextEdit.decode("one line".toByteArray())!!.lineEnding)
    }

    @Test
    fun bomIsKept() {
        val bytes = bom + "hi\r\n".toByteArray()
        val f = TextEdit.decode(bytes)!!
        assertTrue(f.bom)
        assertEquals("hi\n", f.text) // the BOM is not part of the text
        assertArrayEquals(bytes, TextEdit.encode(f.text, f.bom, f.lineEnding))
    }

    @Test
    fun mixedEndingsUseTheMoreCommonOne() {
        val f = TextEdit.decode("a\r\nb\r\nc\n".toByteArray())!!
        assertTrue(f.mixed)
        assertEquals(LineEnding.CRLF, f.lineEnding)
        assertEquals(LineEnding.LF, TextEdit.decode("a\r\nb\nc\n".toByteArray())!!.lineEnding)
    }

    @Test
    fun refusesNonUtf8BinaryAndLarge() {
        val cp949 = byteArrayOf(0xB0.toByte(), 0xA1.toByte()) // "가" in CP949
        assertNull(TextEdit.decode(cp949))
        assertEquals(EditRefusal.NOT_UTF8, TextEdit.refusal(cp949))
        assertEquals(EditRefusal.BINARY, TextEdit.refusal(byteArrayOf(1, 0, 2, 0)))
        assertEquals(EditRefusal.TOO_LARGE, TextEdit.refusal(ByteArray(TextEdit.MAX_BYTES + 1) { 'a'.code.toByte() }))
        assertNull(TextEdit.refusal("ok".toByteArray()))
    }

    @Test
    fun shaIsOfTheLoadedBytes() {
        val bytes = bom + "x".toByteArray()
        assertEquals(Sha256.hash(bytes.inputStream()), TextEdit.decode(bytes)!!.sha256)
    }

    @Test
    fun editSessionTracksDirtyAndMovesItsBaselineOnSave() {
        val s = EditSession(TextEdit.decode("a\r\n".toByteArray())!!)
        assertFalse(s.dirty)
        s.current = "a\nb\n"
        assertTrue(s.dirty)
        assertArrayEquals("a\r\nb\r\n".toByteArray(), s.bytes())
        s.saved("newsha", s.current)
        assertFalse(s.dirty)
        assertEquals("newsha", s.file.sha256)
        assertEquals(LineEnding.CRLF, s.file.lineEnding)
        s.current = "a\n"
        assertTrue(s.dirty)
    }

    @Test
    fun textTypedWhileSavingStaysUnsaved() {
        val s = EditSession(TextEdit.decode("a".toByteArray())!!)
        s.current = "ab"
        val sent = s.current
        s.current = "abc" // typed while the save was on its way
        s.saved("sha", sent)
        assertTrue(s.dirty)
        assertEquals("ab", s.file.text)
    }

    @Test
    fun aCarriageReturnBeforeALineEndIsKept() {
        val bytes = "a\r\r\nb\r\n".toByteArray()
        val f = TextEdit.decode(bytes)!!
        assertArrayEquals(bytes, TextEdit.encode(f.text, f.bom, f.lineEnding))
    }

    @Test
    fun conflictWithOurOwnBytesIsASave() {
        val sent = "mine".toByteArray()
        val ours = Sha256.hash(sent.inputStream())
        assertTrue(TextEdit.conflictIsOurs("""{"error":"x","code":"changed","sha256":"$ours"}""", sent))
        assertFalse(TextEdit.conflictIsOurs("""{"error":"x","code":"changed","sha256":"abc"}""", sent))
        assertFalse(TextEdit.conflictIsOurs("not json", sent))
    }
}
