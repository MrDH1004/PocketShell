package com.neststudio.pocketshell.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.PopupWindow
import android.widget.TextView
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.Dictation
import java.util.Locale

/**
 * In-app voice input: tap the mic to start, tap again to stop ([Dictation] keeps it going through pauses). The mic
 * turns red and pulses while listening; the words heard so far show in a small strip under the top bar. Everything
 * heard is handed to [deliver] once, when it stops. With [ended] (the prompt mic) that is told instead, always once,
 * with how it ended; [idleLabel] and [hint] are then its own button text and first line of the strip.
 */
class VoiceDictation(
    private val activity: Activity,
    private val button: ImageButton,
    private val anchor: View,
    private val idleLabel: Int = R.string.voice_input,
    private val hint: Int = R.string.voice_listening,
    private val ended: ((Dictation.Heard) -> Unit)? = null,
    private val deliver: (String) -> Unit,
) : RecognitionListener {
    private val main = Handler(Looper.getMainLooper())
    private val logic = Dictation(keepUnconfirmed = ended != null)
    private var recognizer: SpeechRecognizer? = null
    private var pulse: ObjectAnimator? = null
    private var popup: PopupWindow? = null
    private var transcript: TextView? = null
    private val audio = activity.getSystemService(AudioManager::class.java)
    private var muted = false
    private var runs = 0
    /** The current run returned segments (segmented session): its onResults, if any, repeats them. */
    private var segmentedRun = false
    /** A recognizer run is in progress (between startListening and its result / error). */
    private var running = false
    private val finishNow = Runnable { complete(stopEnd, answered = false) }
    private val expire = Runnable { if (logic.state == Dictation.State.LISTENING) stop(Dictation.End.LIMIT) }
    private var stopEnd = Dictation.End.USER
    private val restart = Runnable { listen() }
    private val muteTones = Runnable { if (active) mute(true) }

    /** Told when listening starts and when it ended. */
    var onActive: (() -> Unit)? = null
    val active: Boolean get() = logic.state != Dictation.State.IDLE
    /** Ended a moment ago: a tap now is the second of a double tap on stop, not a new start. */
    val justEnded: Boolean get() = !active && SystemClock.uptimeMillis() - endedAt < DOUBLE_TAP_MS
    private var endedAt = -DOUBLE_TAP_MS

    fun start() {
        if (!logic.start(SystemClock.uptimeMillis())) return
        runs = 0
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(activity).also {
            it.setRecognitionListener(this)
            recognizer = it
        }
        Log.i(TAG, "start (segmented=${Build.VERSION.SDK_INT >= 33}, recognizer=$r)")
        showRecording(true)
        main.postDelayed(expire, Dictation.MAX_MILLIS)
        listen()
    }

    /** User tapped stop: the run in progress gets a moment to return its last words. */
    fun stop() = stop(Dictation.End.USER)

    private fun stop(end: Dictation.End) {
        if (logic.state != Dictation.State.LISTENING) return
        stopEnd = end
        logic.stop()
        main.removeCallbacks(restart)
        if (!running) {
            complete(stopEnd) // between two runs: nothing more to wait for
            return
        }
        recognizer?.stopListening()
        main.postDelayed(finishNow, if (ended != null) SEND_WAIT_MS else STOP_WAIT_MS)
    }

    /** Leaving the screen / another session: ends at once, still handing over what was heard. */
    fun cancel() {
        if (!active) return
        recognizer?.cancel()
        complete(Dictation.End.LEFT)
    }

    /** The user threw the recording away: nothing is handed over. */
    fun discard() {
        if (!active) return
        recognizer?.cancel()
        complete(null)
    }

    fun release() {
        cancel()
        recognizer?.destroy()
        recognizer = null
    }

    private fun listen() {
        val r = recognizer ?: return
        if (logic.state != Dictation.State.LISTENING) return
        segmentedRun = false
        running = true
        runs++
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
        if (Build.VERSION.SDK_INT >= 33) {
            // Long-form dictation: results come per pause (onSegmentResults) and the session lasts until stopped.
            // Recognizers that ignore it end the run on a pause as usual and are restarted.
            intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SEGMENT_SILENCE_MS)
        }
        try {
            r.startListening(intent)
        } catch (e: RuntimeException) {
            Log.w(TAG, "startListening failed", e)
            onError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    private fun runEnded(error: Int?) {
        running = false
        if (logic.state == Dictation.State.STOPPING) {
            complete(stopEnd)
            return
        }
        if (logic.state != Dictation.State.LISTENING) return
        val next = logic.runEnded(error, SystemClock.uptimeMillis())
        Log.i(TAG, "run $runs ended (error=$error) -> $next")
        when (next) {
            Dictation.Next.RESTART -> {
                // Silence ends a run cleanly; any other error leaves the service in a state worth resetting first.
                val clean = error == null || error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                if (!clean) recognizer?.cancel()
                main.postDelayed(restart, if (clean) RESTART_MS else RESTART_AFTER_ERROR_MS)
            }
            Dictation.Next.FINISH -> complete(Dictation.End.LIMIT)
            Dictation.Next.FAIL -> {
                complete(Dictation.End.FAILED)
                android.widget.Toast.makeText(activity, activity.getString(R.string.voice_failed, error ?: 0), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** [end] null = discarded. Not [answered]: the recognizer did not finish in time, its words may be cut short. */
    private fun complete(end: Dictation.End?, answered: Boolean = true) {
        if (!active) return
        main.removeCallbacks(finishNow)
        main.removeCallbacks(expire)
        main.removeCallbacks(restart)
        main.removeCallbacks(muteTones)
        val heard = logic.finish(end ?: Dictation.End.LEFT).let { if (answered) it else it.copy(complete = false) }
        running = false
        endedAt = SystemClock.uptimeMillis()
        recognizer?.cancel()
        mute(false)
        showRecording(false)
        Log.i(TAG, "finished after $runs run(s), ${heard.text.length} chars, end=$end, complete=${heard.complete}")
        if (end == null) return
        if (ended != null) ended.invoke(heard) else if (heard.text.isNotEmpty()) deliver(heard.text)
    }

    private fun mute(on: Boolean) {
        if (on == muted) return
        // Already silent (muted by the user, silent/vibrate mode): leave it alone, and so never unmute it later.
        if (on && audio?.isStreamMute(AudioManager.STREAM_NOTIFICATION) != false) return
        try {
            audio?.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
            muted = on
        } catch (e: SecurityException) {
            // Do Not Disturb: the stream cannot be changed (and is silent anyway).
            Log.w(TAG, "mute $on refused", e)
        }
    }

    private fun showRecording(on: Boolean) {
        onActive?.invoke()
        pulse?.cancel()
        pulse = null
        button.alpha = 1f
        if (on) {
            button.imageTintList = ColorStateList.valueOf(activity.getColor(R.color.recording))
            button.contentDescription = activity.getString(R.string.voice_stop)
            pulse = ObjectAnimator.ofFloat(button, View.ALPHA, 1f, 0.35f).apply {
                duration = 700
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
            showTranscript(activity.getString(hint))
        } else {
            button.imageTintList = ColorStateList.valueOf(activity.getColor(R.color.keybar_text))
            button.contentDescription = activity.getString(idleLabel)
            popup?.dismiss()
        }
    }

    private fun showTranscript(text: String) {
        val view = transcript ?: TextView(activity).apply {
            setBackgroundResource(R.drawable.bg_keybar)
            setTextColor(activity.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.START
            gravity = Gravity.START
        }.also { transcript = it }
        view.text = text
        val p = popup ?: PopupWindow(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            // Never takes focus or touches: the terminal keeps the keyboard.
            isTouchable = false
            isFocusable = false
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        }.also { popup = it }
        if (!p.isShowing && anchor.windowToken != null) p.showAsDropDown(anchor)
    }

    private fun live() {
        if (!active) return
        val t = logic.text()
        showTranscript(t.ifEmpty { activity.getString(hint) })
    }

    private fun firstResult(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    // ---------------------------------------------------------------- RecognitionListener (main thread)

    override fun onReadyForSpeech(params: Bundle?) {
        Log.i(TAG, "run $runs ready")
        // The recognizer plays a tone (notification stream) at the start and end of every run, so each restart
        // would beep twice. The first start tone is the useful cue; after it the stream stays muted until the end.
        if (runs == 1) main.postDelayed(muteTones, FIRST_TONE_MS)
    }

    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onPartialResults(partialResults: Bundle?) {
        logic.partial(firstResult(partialResults))
        live()
    }

    override fun onSegmentResults(segmentResults: Bundle) {
        segmentedRun = true
        logic.final(firstResult(segmentResults))
        live()
    }

    override fun onEndOfSegmentedSession() {
        Log.i(TAG, "run $runs: end of segmented session")
        runEnded(null)
    }

    override fun onResults(results: Bundle?) {
        if (!segmentedRun) logic.final(firstResult(results))
        live()
        runEnded(null)
    }

    override fun onError(error: Int) {
        runEnded(error)
    }

    companion object {
        private const val TAG = "PshVoice"
        private const val STOP_WAIT_MS = 2000L
        /** The prompt mic sends what comes back, so it waits longer for the final words. */
        private const val SEND_WAIT_MS = 5000L
        private const val DOUBLE_TAP_MS = 500L
        private const val RESTART_MS = 100L
        private const val RESTART_AFTER_ERROR_MS = 500L
        private const val FIRST_TONE_MS = 800L
        private const val SEGMENT_SILENCE_MS = 2000L
    }
}
