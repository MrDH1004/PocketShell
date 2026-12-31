package com.neststudio.pocketshell.core

/**
 * What to do with speech from the prompt mic (pure logic, unit tested): sent with Enter only into an AI CLI's prompt
 * that is on screen, in the session it was spoken to, and only a final result the user ended by a tap.
 */
object VoiceSend {
    /** The terminal at one moment. [agent]: the AI CLI running, null = a plain shell. [asking]: the PC says it waits on a question. */
    data class Screen(
        val session: String,
        val connected: Boolean,
        val running: Boolean,
        val agent: String?,
        val asking: Boolean,
        val box: PromptBox.Box?,
    )

    enum class Act { NOTHING, SEND, INSERT, HOLD }

    enum class Why {
        NONE,
        /** INSERT: a shell would run a misheard command. */
        SHELL,
        /** INSERT: an AI CLI whose prompt is not recognised. */
        UNKNOWN_PROMPT,
        /** HOLD: a question or menu instead of the prompt; typed text could pick an answer. */
        MENU,
        OFFLINE,
        ENDED,
        OTHER_SESSION,
        /** HOLD: the recognizer never confirmed all of the words. */
        NOT_FINAL,
        /** HOLD: ended by the time limit or an error, not by the user. */
        STOPPED,
        /** HOLD: the screen was left while listening. */
        LEFT,
    }

    data class Plan(val act: Act, val why: Why = Why.NONE)

    /** AI CLIs whose prompt [PromptBox] knows: none on screen means a dialog is. */
    private val KNOWN = setOf("claude", "gpt")

    fun plan(heard: Dictation.Heard, spokenTo: String, now: Screen): Plan = when {
        heard.text.isBlank() -> Plan(Act.NOTHING)
        !now.running -> Plan(Act.HOLD, Why.ENDED)
        now.session != spokenTo -> Plan(Act.HOLD, Why.OTHER_SESSION)
        else -> unfit(heard)?.let { Plan(Act.HOLD, it) } ?: place(now)
    }

    /** Why [heard] itself must not be sent without a look at it, or null (the 챗's mic asks the same). */
    fun unfit(heard: Dictation.Heard): Why? = when {
        heard.end == Dictation.End.LEFT -> Why.LEFT
        heard.end != Dictation.End.USER -> Why.STOPPED
        !heard.complete -> Why.NOT_FINAL
        else -> null
    }

    /** The same for text the user chose to send (or, not [enter], only to insert) from the kept-text dialog. */
    fun place(now: Screen, enter: Boolean = true): Plan = when {
        !now.running -> Plan(Act.HOLD, Why.ENDED)
        !now.connected -> Plan(Act.HOLD, Why.OFFLINE)
        now.agent == null || now.box?.shell == true -> Plan(Act.INSERT, Why.SHELL)
        now.box != null -> if (enter) Plan(Act.SEND) else Plan(Act.INSERT)
        now.asking || now.agent in KNOWN -> Plan(Act.HOLD, Why.MENU)
        else -> Plan(Act.INSERT, Why.UNKNOWN_PROMPT)
    }

    /**
     * After the text was typed: Enter is pressed once, when the prompt shows the text. Enter in the same burst as the
     * text would be taken for a pasted line break, and Enter without the text could answer something else.
     */
    class EnterGate(private val session: String, private val before: String, said: String, private val startedAt: Long) {
        enum class Step { WAIT, PRESS, GIVE_UP, DONE }

        private val tail = squash(said).takeLast(TAIL)
        private var over = false

        fun check(s: Screen, now: Long): Step {
            if (over) return Step.DONE
            val box = s.box
            if (s.session != session || !s.connected || !s.running || s.agent == null || box?.shell == true) return end(Step.GIVE_UP)
            if (box != null && now - startedAt >= MIN_MS && landed(box.text)) return end(Step.PRESS)
            return if (now - startedAt >= MAX_MS) end(Step.GIVE_UP) else Step.WAIT
        }

        private fun end(step: Step): Step {
            over = true
            return step
        }

        private fun landed(text: String): Boolean =
            squash(text) != squash(before) && (tail in squash(text) || PASTED.findAll(text).count() > PASTED.findAll(before).count())
    }

    /** Wrapping puts breaks and indents anywhere. */
    private fun squash(s: String) = s.filterNot { it.isWhitespace() }

    /** A long text shows as "[Pasted text #1]" (Claude Code) / "[Pasted Content 1200 chars]" (Codex). */
    private val PASTED = Regex("""\[Pasted""")
    private const val TAIL = 12
    const val MIN_MS = 150L
    const val MAX_MS = 4000L
}
