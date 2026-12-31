package com.neststudio.pocketshell.core

/**
 * What to do with speech from the mic above a 챗's message field (pure logic, unit tested). The words always go into the
 * message field; they are sent at once only when nothing speaks against it, else they stay there ([Why] says why).
 */
object ChatVoice {
    /** The chat at one moment. [running]: an answer is being made, 보내기 is 멈추기 then. [onWay]: an earlier question is still being sent. */
    data class Now(
        val online: Boolean, val running: Boolean, val approval: Boolean,
        val uploading: Boolean, val failed: Boolean, val onWay: Boolean,
    )

    enum class Why { READY, LEFT, STOPPED, NOT_FINAL, OFFLINE, APPROVAL, RUNNING, FAILED, UPLOADING, ON_WAY }

    /** Why the words must wait in the message field, or null: they may be sent. */
    fun hold(heard: Dictation.Heard, now: Now): Why? = when (VoiceSend.unfit(heard)) {
        null -> place(now)
        VoiceSend.Why.LEFT -> Why.LEFT
        VoiceSend.Why.NOT_FINAL -> Why.NOT_FINAL
        else -> Why.STOPPED
    }

    /** The same for the message field as it is. */
    fun place(now: Now): Why? = when {
        !now.online -> Why.OFFLINE
        now.approval -> Why.APPROVAL
        now.running -> Why.RUNNING
        now.failed -> Why.FAILED
        now.uploading -> Why.UPLOADING
        now.onWay -> Why.ON_WAY
        else -> null
    }

    /** [words] after what was written already. */
    fun appended(written: String, words: String): String =
        if (written.isBlank()) words else if (written.last().isWhitespace()) written + words else "$written $words"
}
