package com.neststudio.pocketshell.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.util.Log
import android.view.View
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ChatVoice
import com.neststudio.pocketshell.core.Dictation

/**
 * The mic just above the message field of a 챗: tap, speak, tap, and the question is sent ([ChatVoice]). Looks like the
 * terminal's [PromptMic]; here the message field (and its draft) keeps whatever is not sent, and the mic is amber then.
 */
class ChatMic(private val activity: Activity, anchor: View, private val host: Host) {
    interface Host {
        /** The mic in the message field is listening. */
        val busy: Boolean
        /** Scrolled up from the end: ↓ is in the mic's corner then. */
        val readingUp: Boolean
        /** The mic lies on a suggestion of the empty chat. */
        val covering: Boolean
        /** The message field. */
        val text: String
        fun now(online: Boolean): ChatVoice.Now
        /** Asks for the microphone when needed, then [start]s. */
        fun requestStart()
        fun beforeListening()
        /** Puts [words] after the text in the message field. */
        fun write(words: String)
        /** Sends the message field if the PC is there and free, else [keep]. */
        fun send()
    }

    private val group: View = activity.findViewById(R.id.promptMic)
    private val button: ImageButton = activity.findViewById(R.id.promptMicButton)
    private val cancel: View = activity.findViewById(R.id.promptMicCancel)
    private val voice = VoiceDictation(activity, button, anchor, R.string.voice_send, R.string.voice_send_listening, ended = ::heard) {}
    private var dialog: AlertDialog? = null

    val active: Boolean get() = voice.active

    /** What was heard last. */
    private var last = ""
    private var spoken: String? = null
    /** Words that were not sent, as long as they are in the message field. */
    val kept: String? get() = spoken?.takeIf { it in host.text }

    init {
        button.setOnClickListener {
            when {
                voice.active -> voice.stop() // a second tap while the last words come in does nothing
                voice.justEnded -> {}
                kept != null -> ask()
                else -> host.requestStart()
            }
        }
        cancel.setOnClickListener {
            voice.discard()
            update()
            toast(activity.getString(R.string.voice_send_cancelled))
        }
        update()
    }

    fun start() {
        if (voice.active) return
        host.beforeListening()
        voice.start()
        update()
    }

    /** The screen is left: the words go into the message field, never out. */
    fun leave() = voice.cancel()

    fun release() {
        voice.release()
        dialog?.dismiss()
    }

    fun restore(words: String) {
        spoken = words
        update()
    }

    private fun heard(h: Dictation.Heard) {
        val why = ChatVoice.hold(h, host.now(online = true))
        Log.i(TAG, "chat voice: ${why ?: "send"} (${h.text.length} chars, end=${h.end}, complete=${h.complete})")
        if (h.text.isBlank()) {
            if (h.end == Dictation.End.USER) toast(activity.getString(R.string.voice_send_empty))
        } else {
            host.write(h.text)
            last = h.text
            if (why != null) keep(why) else host.send()
        }
        update()
    }

    /** The words stay in the message field: says why. */
    fun keep(why: ChatVoice.Why) {
        spoken = last
        update()
        toast(activity.getString(R.string.aichat_voice_kept, activity.getString(reason(why))))
    }

    /** The amber mic: send what is in the message field now, or say more. */
    private fun ask() {
        val why = ChatVoice.place(host.now(online = true)) ?: ChatVoice.Why.READY
        dialog?.dismiss()
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.voice_send_held)
            .setMessage(activity.getString(reason(why)) + "\n\n" + host.text.trim())
            .setPositiveButton(R.string.voice_send_now) { _, _ ->
                val now = ChatVoice.place(host.now(online = true))
                last = kept ?: return@setPositiveButton
                if (now != null) keep(now) else host.send()
            }
            .setNeutralButton(R.string.aichat_voice_more) { _, _ -> host.requestStart() }
            .setNegativeButton(R.string.voice_send_later, null)
            .show()
    }

    private fun reason(why: ChatVoice.Why): Int = when (why) {
        ChatVoice.Why.READY -> R.string.aichat_voice_why_ready
        ChatVoice.Why.LEFT -> R.string.voice_send_why_left
        ChatVoice.Why.STOPPED -> R.string.voice_send_why_stopped
        ChatVoice.Why.NOT_FINAL -> R.string.voice_send_why_not_final
        ChatVoice.Why.OFFLINE -> R.string.voice_send_why_offline
        ChatVoice.Why.APPROVAL -> R.string.aichat_voice_why_approval
        ChatVoice.Why.RUNNING -> R.string.aichat_voice_why_running
        ChatVoice.Why.FAILED -> R.string.aichat_voice_why_failed
        ChatVoice.Why.UPLOADING -> R.string.aichat_voice_why_uploading
        ChatVoice.Why.ON_WAY -> R.string.aichat_voice_why_on_way
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    /** Shows / hides the button and its ×, amber while words wait. */
    fun update() {
        if (host.text.isBlank()) spoken = null
        group.visibility = if (voice.active || !host.busy && !host.readingUp) View.VISIBLE else View.GONE
        group.alpha = if (host.covering && !voice.active) COVERING_ALPHA else 1f
        cancel.visibility = if (voice.active) View.VISIBLE else View.GONE
        if (voice.active) return
        button.imageTintList = ColorStateList.valueOf(activity.getColor(if (kept != null) R.color.attention else R.color.keybar_text))
        button.contentDescription = activity.getString(if (kept != null) R.string.aichat_voice_open else R.string.voice_send)
    }

    private companion object {
        const val TAG = "PshVoice"
        const val COVERING_ALPHA = 0.45f
    }
}
