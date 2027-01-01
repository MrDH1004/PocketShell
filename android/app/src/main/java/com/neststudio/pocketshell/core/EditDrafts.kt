package com.neststudio.pocketshell.core

import java.io.File
import java.io.IOException

/**
 * Unsaved edits of the file viewer, kept in app-private files while Android may drop the screen (too big for the
 * saved instance state): the loaded bytes the edits are based on, and the edited text.
 */
class EditDrafts(private val dir: File) {
    class Draft(val base: ByteArray, val text: String)

    /** False when it could not be written (the edits then live only as long as the screen). */
    fun write(key: String, base: ByteArray, text: String): Boolean = try {
        dir.mkdirs()
        // The text goes last, whole or not at all: a draft without it does not count.
        file(key, TEXT).delete()
        file(key, BASE).writeBytes(base)
        val part = File(dir, "$key.part")
        part.writeBytes(text.toByteArray(Charsets.UTF_8))
        part.renameTo(file(key, TEXT))
    } catch (e: IOException) {
        false
    }

    fun read(key: String): Draft? = try {
        if (file(key, TEXT).isFile) Draft(file(key, BASE).readBytes(), file(key, TEXT).readText(Charsets.UTF_8)) else null
    } catch (e: IOException) {
        null
    }

    fun delete(key: String) {
        file(key, BASE).delete()
        file(key, TEXT).delete()
    }

    /** Drafts whose screen never came back. */
    fun purge(now: Long) {
        dir.listFiles()?.forEach { if (now - it.lastModified() > MAX_AGE_MS) it.delete() }
    }

    private fun file(key: String, ext: String) = File(dir, "$key.$ext")

    companion object {
        private const val BASE = "base"
        private const val TEXT = "text"
        private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }
}
