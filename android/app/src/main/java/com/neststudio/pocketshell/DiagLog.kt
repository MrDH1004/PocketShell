package com.neststudio.pocketshell

import android.content.Context
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small on-phone diagnostic log (screen/app lifecycle, Tailscale on/off, network changes, failed requests) that
 * 의견 보내기 can attach, for problems that cannot be watched over ADB. Kept under [MAX_BYTES]; the older half is
 * dropped when it grows past that.
 */
object DiagLog {
    private const val MAX_BYTES = 256 * 1024
    private var file: File? = null
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        file = File(context.filesDir, "diag.log")
    }

    @Synchronized
    fun add(line: String) {
        val f = file ?: return
        try {
            f.appendText("${stamp.format(Date())} $line\n")
            if (f.length() > MAX_BYTES) {
                val text = f.readText()
                f.writeText(text.substring(text.indexOf('\n', text.length / 2) + 1))
            }
        } catch (e: IOException) {
            android.util.Log.w("DiagLog", "write failed", e)
        }
    }

    @Synchronized
    fun read(): String = try {
        file?.takeIf { it.exists() }?.readText().orEmpty()
    } catch (e: IOException) {
        ""
    }

    /** "IOException: msg <- ConnectException: msg …" so the real socket error (errno) is kept. */
    fun causes(e: Throwable): String = generateSequence(e) { it.cause }.take(5)
        .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
}
