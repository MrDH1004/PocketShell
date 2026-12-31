package com.neststudio.pocketshell.core

/**
 * Tap-to-start / tap-to-stop dictation over a recognizer that ends on its own after a pause (pure logic, unit tested).
 * Each recognizer run that ends while still listening is restarted; the final text of every run is kept, so one
 * session spans any number of pauses until the user stops it (or [maxMillis] passes).
 * [keepUnconfirmed]: words a failed run showed but never confirmed stay in the text (and [Heard.complete] is false).
 */
class Dictation(private val maxMillis: Long = MAX_MILLIS, private val keepUnconfirmed: Boolean = false) {
    enum class State { IDLE, LISTENING, STOPPING }

    /** What to do after a recognizer run ended. */
    enum class Next { RESTART, FINISH, FAIL }

    /** What ended the dictation: the user's tap, the time limit, an error, or leaving the screen. */
    enum class End { USER, LIMIT, FAILED, LEFT }

    /** Everything heard. [complete]: the recognizer confirmed all of it (no words that were only shown live). */
    data class Heard(val text: String, val end: End, val complete: Boolean)

    var state = State.IDLE
        private set
    private val segments = mutableListOf<String>()
    private var partial = ""
    private var startedAt = 0L
    /** Runs in a row that ended in an error other than silence; reset by any recognized text. */
    private var failures = 0
    private var unconfirmed = false

    fun start(now: Long): Boolean {
        if (state != State.IDLE) return false
        segments.clear()
        partial = ""
        unconfirmed = false
        failures = 0
        startedAt = now
        state = State.LISTENING
        return true
    }

    /** Live (not yet final) words of the current run. */
    fun partial(text: String) {
        if (state == State.IDLE) return
        partial = text.trim()
        if (partial.isNotEmpty()) failures = 0
    }

    /** A finished piece of speech (a run's result or one segment of a segmented session). */
    fun final(text: String) {
        if (state == State.IDLE) return
        val t = text.trim()
        if (t.isNotEmpty()) {
            segments += t
            failures = 0
        }
        partial = ""
    }

    /**
     * A recognizer run ended: normally ([error] null) or with a SpeechRecognizer ERROR_* code. While listening the
     * dictation goes on with a new run; silence (no speech / no match) never ends it, other errors only when they repeat.
     */
    fun runEnded(error: Int?, now: Long): Next {
        if (state != State.LISTENING) return Next.FINISH
        if (keepUnconfirmed && partial.isNotEmpty()) {
            segments += partial
            partial = ""
            unconfirmed = true
        }
        if (now - startedAt >= maxMillis) return Next.FINISH
        if (error == null || error in SILENCE) return Next.RESTART
        if (error in FATAL) return Next.FAIL
        return if (++failures >= MAX_FAILURES) Next.FAIL else Next.RESTART
    }

    /** User tapped stop: waits for the current run's last result (or [finish] after a short timeout). */
    fun stop() {
        if (state == State.LISTENING) state = State.STOPPING
    }

    /** Ends the dictation and returns everything heard, the last run's unfinished words included. */
    fun finish(): String {
        val out = text()
        state = State.IDLE
        segments.clear()
        partial = ""
        return out
    }

    /** [finish], with how it ended and whether every word was confirmed. */
    fun finish(end: End): Heard {
        val complete = partial.isEmpty() && !unconfirmed
        return Heard(finish(), end, complete)
    }

    /** Words so far, for the live transcript. */
    fun text(): String = (if (partial.isEmpty()) segments else segments + partial).joinToString(" ")

    companion object {
        const val MAX_MILLIS = 5 * 60_000L
        const val MAX_FAILURES = 5
        // SpeechRecognizer.ERROR_SPEECH_TIMEOUT (6), ERROR_NO_MATCH (7): a pause, not a failure.
        private val SILENCE = setOf(6, 7)
        // ERROR_AUDIO (3), ERROR_INSUFFICIENT_PERMISSIONS (9), ERROR_LANGUAGE_NOT_SUPPORTED (12), ERROR_LANGUAGE_UNAVAILABLE (13).
        private val FATAL = setOf(3, 9, 12, 13)
    }
}
