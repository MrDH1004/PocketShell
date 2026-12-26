package com.neststudio.pocketshell.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Line ending of a file being edited: the editor works with "\n", saving writes this one back. */
enum class LineEnding(val text: String) { LF("\n"), CRLF("\r\n") }

/**
 * A text file opened for editing: UTF-8 text (BOM kept as it was) with "\n" line ends, plus what is needed to write
 * it back the same way and the SHA-256 of the loaded bytes (the PC refuses a save when the file is no longer that).
 */
data class EditableText(
    val text: String,
    val bom: Boolean,
    val lineEnding: LineEnding,
    /** Both CRLF and lone LF were found; saving writes [lineEnding] everywhere. */
    val mixed: Boolean,
    val sha256: String,
)

/** Why a file cannot be edited on the phone. */
enum class EditRefusal { TOO_LARGE, BINARY, NOT_UTF8 }

/** Text file editing in the file viewer (DESIGN §4 PUT /api/files/content). */
object TextEdit {
    /** Same limit as the PC (TextFileEdit.MaxBytes). */
    const val MAX_BYTES = 1024 * 1024

    private val BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    /** Why [bytes] cannot be edited, or null when it can. */
    fun refusal(bytes: ByteArray): EditRefusal? = when {
        bytes.size > MAX_BYTES -> EditRefusal.TOO_LARGE
        FilePreview.looksBinary(bytes) -> EditRefusal.BINARY
        decode(bytes) == null -> EditRefusal.NOT_UTF8
        else -> null
    }

    /** Strict UTF-8 (with or without BOM); null when the bytes are not valid UTF-8. */
    fun decode(bytes: ByteArray): EditableText? {
        val bom = bytes.size >= 3 && bytes[0] == BOM[0] && bytes[1] == BOM[1] && bytes[2] == BOM[2]
        val raw = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, if (bom) 3 else 0, bytes.size - if (bom) 3 else 0))
                .toString()
        } catch (e: CharacterCodingException) {
            return null
        }
        val crlf = countCrlf(raw)
        val lf = raw.count { it == '\n' } - crlf
        // The file's own style; a file without line breaks (or LF only) stays LF. Mixed: the more common one.
        val ending = if (crlf > 0 && crlf >= lf) LineEnding.CRLF else LineEnding.LF
        return EditableText(raw.replace("\r\n", "\n"), bom, ending, crlf > 0 && lf > 0, Sha256.hash(bytes.inputStream()))
    }

    /** Bytes to save: [text] (edited, "\n" line ends) with the original's line ending and BOM. */
    fun encode(text: String, bom: Boolean, ending: LineEnding): ByteArray {
        // No re-normalizing: a CR the file had before a line end ("\r\r\n") is text and stays.
        val body = (if (ending == LineEnding.CRLF) text.replace("\n", "\r\n") else text).toByteArray(Charsets.UTF_8)
        return if (bom) BOM + body else body
    }

    /**
     * A save answered 409 changed: true when the PC's file is exactly the bytes we sent (an earlier save that seemed to
     * fail did arrive), so it is saved, not a conflict.
     */
    fun conflictIsOurs(body409: String, sent: ByteArray): Boolean {
        val current = try {
            org.json.JSONObject(body409).optString("sha256")
        } catch (e: org.json.JSONException) {
            return false
        }
        return current.isNotEmpty() && current.equals(Sha256.hash(sent.inputStream()), ignoreCase = true)
    }

    private fun countCrlf(s: String): Int {
        var n = 0
        var i = s.indexOf("\r\n")
        while (i >= 0) {
            n++
            i = s.indexOf("\r\n", i + 2)
        }
        return n
    }
}

/**
 * The viewer's edit state: the text as loaded (or last saved) and the version the PC has. [dirty] decides the
 * unsaved-changes warning; [saved] moves the baseline after a save.
 */
class EditSession(loaded: EditableText) {
    var file: EditableText = loaded
        private set

    /** The text as it is in the editor now. */
    var current: String = loaded.text

    val dirty: Boolean get() = current != file.text

    /** Bytes to send for the current text. */
    fun bytes(): ByteArray = TextEdit.encode(current, file.bom, file.lineEnding)

    /**
     * After a save: [sha256] is the PC's new version (from the save reply) and [sent] (the text that was sent, not what
     * was typed meanwhile) becomes the baseline.
     */
    fun saved(sha256: String, sent: String) {
        file = file.copy(text = sent, sha256 = sha256, mixed = false)
    }
}
