package com.neststudio.pocketshell.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.neststudio.pocketshell.core.SpeechText
import java.util.Locale

/** 소리로 듣기: one answer at a time through the phone's text-to-speech engine, started on the first use. */
class SpeechReader(private val context: Context, private val onChange: () -> Unit, private val onUnavailable: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var run = 0

    /** The answer being read, or null. */
    var speaking: String? = null
        private set

    /** Reads [text] of the answer [id]; the same one again stops it. */
    fun toggle(id: String, text: String) {
        if (speaking == id) return stop()
        stop()
        speaking = id
        onChange()
        val engine = tts
        if (engine != null && ready) return speak(engine, text)
        engine?.shutdown()
        val mine = ++run
        tts = TextToSpeech(context.applicationContext) { status ->
            main.post {
                if (mine != run) return@post // stopped or released while the engine was starting
                val t = tts
                if (status == TextToSpeech.SUCCESS && t != null) {
                    ready = true
                    speak(t, text)
                } else fail()
            }
        }
    }

    private fun speak(engine: TextToSpeech, text: String) {
        val language = engine.setLanguage(if (SpeechText.isKorean(text)) Locale.KOREAN else Locale.getDefault())
        if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) return fail()
        val mine = ++run
        val parts = SpeechText.chunks(text)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = ended(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = ended("$mine-${parts.size - 1}")
            private fun ended(utteranceId: String?) {
                if (utteranceId == "$mine-${parts.size - 1}") main.post { if (mine == run) finish() }
            }
        })
        parts.forEachIndexed { i, part -> engine.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$mine-$i") }
    }

    private fun fail() {
        finish()
        onUnavailable()
    }

    private fun finish() {
        if (speaking == null) return
        speaking = null
        onChange()
    }

    fun stop() {
        run++
        if (ready) tts?.stop()
        finish()
    }

    fun release() {
        run++
        speaking = null
        tts?.shutdown()
        tts = null
        ready = false
    }
}
