package com.neststudio.pocketshell.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageButton
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.Dictation
import com.neststudio.pocketshell.core.PromptBox
import com.neststudio.pocketshell.core.VoiceSend
import com.termux.terminal.WcWidth
import com.termux.view.TerminalView

/**
 * The mic lying on the terminal just above the AI CLI's prompt ([PromptBox]): tap, speak, tap, and the words are sent
 * with Enter ([VoiceSend]). Without a prompt on screen it sits at the bottom right. The top bar's mic only types.
 */
class PromptMic(
    private val activity: Activity,
    private val zoom: ZoomPanLayout,
    private val terminal: TerminalView,
    private val host: Host,
) {
    interface Host {
        val session: String
        val connected: Boolean
        val running: Boolean
        val agent: String?
        val asking: Boolean
        /** The user reads older output (an external console's history; the terminal's own is asked here). */
        val scrolledBack: Boolean
        /** The top bar's mic is listening. */
        val busy: Boolean
        /** Asks for the microphone when needed, then [start]s. */
        fun requestStart()
        fun write(bytes: ByteArray)
        fun paste(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val group: View = activity.findViewById(R.id.promptMic)
    private val button: ImageButton = activity.findViewById(R.id.promptMicButton)
    private val cancel: View = activity.findViewById(R.id.promptMicCancel)
    private val voice = VoiceDictation(
        activity, button, activity.findViewById(R.id.topBar), R.string.voice_send, R.string.voice_send_listening, ended = ::heard,
    ) {}
    private var spokenTo = ""

    val active: Boolean get() = voice.active

    /** Text that was not sent, until the user decides (kept over a restart of the screen; the mic is amber meanwhile). */
    var held: String? = null
        private set
    private var dialog: AlertDialog? = null
    private var gate: Runnable? = null

    init {
        button.setOnClickListener {
            when {
                voice.active -> voice.stop() // a second tap while the last words come in does nothing
                voice.justEnded -> {}
                held != null -> ask(VoiceSend.place(screen()).why)
                !host.connected || !host.running -> toast(R.string.voice_not_connected)
                else -> host.requestStart()
            }
        }
        cancel.setOnClickListener {
            voice.discard()
            update()
            toast(R.string.voice_send_cancelled)
        }
        zoom.viewTreeObserver.addOnPreDrawListener(ViewTreeObserver.OnPreDrawListener { watch(); true })
    }

    fun start() {
        if (voice.active || !host.connected) return
        spokenTo = host.session
        voice.start()
        update()
    }

    /** The screen or the session is left: the words are kept, never sent. */
    fun leave() = voice.cancel()

    fun release() {
        voice.release()
        main.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        if (activity.isFinishing) copyHeld()
    }

    // ---------------------------------------------------------------- sending

    private fun screen() = VoiceSend.Screen(host.session, host.connected, host.running, host.agent, host.asking, PromptBox.find(rows()))

    private fun heard(h: Dictation.Heard) {
        update()
        val plan = VoiceSend.plan(h, spokenTo, screen())
        Log.i(TAG, "voice send: ${plan.act} ${plan.why} (${h.text.length} chars, end=${h.end}, complete=${h.complete})")
        if (plan.act == VoiceSend.Act.NOTHING) {
            if (h.end == Dictation.End.USER) toast(R.string.voice_send_empty)
        } else act(plan, h.text)
    }

    private fun act(plan: VoiceSend.Plan, text: String) {
        when (plan.act) {
            VoiceSend.Act.NOTHING -> {}
            VoiceSend.Act.HOLD -> hold(text, plan.why)
            VoiceSend.Act.INSERT -> {
                type(text)
                when (plan.why) {
                    VoiceSend.Why.SHELL -> toast(R.string.voice_send_shell)
                    VoiceSend.Why.UNKNOWN_PROMPT -> toast(R.string.voice_send_unknown)
                    else -> {}
                }
            }
            VoiceSend.Act.SEND -> {
                val before = PromptBox.find(rows())?.text.orEmpty()
                type(text)
                pressEnterWhenShown(VoiceSend.EnterGate(host.session, before, text, SystemClock.uptimeMillis()))
            }
        }
    }

    /** Types [text] after what is in the prompt already. */
    private fun type(text: String) {
        val rows = rows()
        val emulator = terminal.mEmulator
        val lead = PromptBox.find(rows)?.takeIf { emulator != null }
            ?.let { PromptBox.lead(rows, it, emulator!!.cursorRow, emulator.cursorCol) { c -> WcWidth.width(c) } }
        if (lead?.toEnd == true) host.write(byteArrayOf(CTRL_E))
        host.paste(lead?.space.orEmpty() + text)
        terminal.resetImeLine()
    }

    private fun pressEnterWhenShown(enter: VoiceSend.EnterGate) {
        gate?.let(main::removeCallbacks)
        val poll = object : Runnable {
            override fun run() {
                when (enter.check(screen(), SystemClock.uptimeMillis())) {
                    VoiceSend.EnterGate.Step.WAIT -> main.postDelayed(this, GATE_POLL_MS)
                    VoiceSend.EnterGate.Step.PRESS -> {
                        gate = null
                        host.write(byteArrayOf('\r'.code.toByte()))
                        terminal.resetImeLine()
                    }
                    VoiceSend.EnterGate.Step.GIVE_UP -> {
                        gate = null
                        Log.w(TAG, "voice send: the prompt never showed the text, no Enter")
                        toast(R.string.voice_send_no_enter)
                    }
                    VoiceSend.EnterGate.Step.DONE -> gate = null
                }
            }
        }
        gate = poll
        main.postDelayed(poll, GATE_POLL_MS)
    }

    /** Keeps [text] that was not sent and asks what to do with it; a text still waiting comes first. */
    fun hold(text: String, why: VoiceSend.Why) {
        held = listOfNotNull(held, text).joinToString(" ")
        if (activity.isFinishing) copyHeld() else ask(why)
        update()
    }

    /** What the user picks for [held] is checked against the screen again. */
    private fun ask(why: VoiceSend.Why) {
        val text = held ?: return
        dialog?.dismiss()
        fun choose(enter: Boolean) {
            held = null
            act(VoiceSend.place(screen(), enter), text)
            update()
        }
        val b = AlertDialog.Builder(activity)
            .setTitle(R.string.voice_send_held)
            .setMessage(activity.getString(reason(why)) + "\n\n" + text)
            .setCancelable(false)
            .setNegativeButton(R.string.voice_send_discard) { _, _ -> held = null; update() }
        when (why) {
            // Nowhere to put it any more.
            VoiceSend.Why.ENDED -> b.setNeutralButton(R.string.link_copy) { _, _ -> copyHeld(); update() }
            // The question must be answered first: the text waits behind the mic.
            VoiceSend.Why.MENU, VoiceSend.Why.OFFLINE -> b.setNeutralButton(R.string.voice_send_later) { _, _ -> update() }
            else -> b.setNeutralButton(R.string.voice_send_insert) { _, _ -> choose(false) }
        }
        if (host.agent != null && why != VoiceSend.Why.ENDED) b.setPositiveButton(R.string.voice_send_now) { _, _ -> choose(true) }
        dialog = b.show()
    }

    private fun copyHeld() {
        val text = held ?: return
        held = null
        activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("voice", text))
        toast(R.string.voice_send_copied)
    }

    private fun reason(why: VoiceSend.Why): Int = when (why) {
        VoiceSend.Why.MENU -> R.string.voice_send_why_menu
        VoiceSend.Why.OFFLINE -> R.string.voice_send_why_offline
        VoiceSend.Why.ENDED -> R.string.voice_send_why_ended
        VoiceSend.Why.OTHER_SESSION -> R.string.voice_send_why_session
        VoiceSend.Why.NOT_FINAL -> R.string.voice_send_why_not_final
        VoiceSend.Why.NONE, VoiceSend.Why.SHELL, VoiceSend.Why.UNKNOWN_PROMPT -> R.string.voice_send_why_waiting
        VoiceSend.Why.LEFT -> R.string.voice_send_why_left
        else -> R.string.voice_send_why_stopped
    }

    private fun toast(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    // ---------------------------------------------------------------- place

    /** [up]: pixels from the bottom of the terminal area to the button's lower edge. */
    private data class Spot(val up: Int, val onPrompt: Boolean, val covers: Boolean)

    private var shown: Spot? = null
    private var candidate: Spot? = null
    private var candidateSince = 0L
    private var pending = false

    // What the last frame was drawn with: scrolling, zoom and resizing do not go through onScreenChanged.
    private var topRow = 0
    private var scale = 1f
    private var panY = 0f
    private var height = 0
    private var hidden = false

    private val look = Runnable {
        pending = false
        settle(SystemClock.uptimeMillis())
    }

    /** New output: looked at a moment later, once for a burst. */
    fun onScreenChanged() {
        if (pending) return
        pending = true
        main.postDelayed(look, LOOK_MS)
    }

    /** Every frame (cheap): follows what moved the picture and shows or hides at once. */
    private fun watch() {
        val hide = hides()
        if (hide != hidden) update()
        if (topRow == terminal.topRow && scale == zoom.scale && panY == zoom.panY && height == zoom.height) return
        topRow = terminal.topRow
        scale = zoom.scale
        panY = zoom.panY
        height = zoom.height
        val spot = find()
        if (spot != null && (spot.onPrompt || shown == null)) show(spot) else onScreenChanged()
    }

    private fun scrolledBack() = terminal.topRow != 0 || host.scrolledBack

    private fun hides(): Boolean =
        !host.running || host.busy || !voice.active && (shown == null || scrolledBack() || terminal.isSelectingText)

    /** Shows / hides the button and its cancel. */
    fun update() {
        hidden = hides()
        group.visibility = if (hidden) View.GONE else View.VISIBLE
        if (!voice.active) {
            button.imageTintList = ColorStateList.valueOf(activity.getColor(if (held != null) R.color.attention else R.color.keybar_text))
            button.contentDescription = activity.getString(if (held != null) R.string.voice_send_held_open else R.string.voice_send)
        }
        cancel.visibility = if (voice.active) View.VISIBLE else View.GONE
        fade()
    }

    /** A place is taken only once it held for a moment: output is drawn in pieces and must not make the button jump. */
    private fun settle(now: Long) {
        val spot = find() ?: return
        if (spot == shown) {
            candidate = null
            return
        }
        if (spot != candidate) {
            candidate = spot
            candidateSince = now
        }
        val hold = when {
            shown == null -> 0L
            shown?.onPrompt == true && !spot.onPrompt -> LOST_MS
            else -> HOLD_MS
        }
        if (now - candidateSince >= hold) show(spot) else onScreenChanged()
    }

    private fun show(spot: Spot) {
        candidate = null
        shown = spot
        group.translationY = -spot.up.toFloat()
        update()
    }

    /** Over text it is see-through; never while listening. */
    private fun fade() {
        group.alpha = if (shown?.covers == true && !voice.active) COVERING_ALPHA else 1f
    }

    private fun find(): Spot? {
        val emulator = terminal.mEmulator ?: return null
        if (!host.connected && shown == null || zoom.height == 0) return null
        val rows = rows()
        val top = terminal.topRow
        val rowHeight = terminal.getPointY(top + 1).toFloat()
        val size = button.layoutParams.height
        val box = if (scrolledBack()) null else PromptBox.find(rows)
        val y = if (box == null) zoom.height.toFloat() else zoom.panY + zoom.scale * rowHeight * (box.top + RULE_IN_ROW)
        // Kept inside the area: a zoomed picture may have the prompt outside, a tall prompt may leave no room above.
        val up = (zoom.height - y).toInt().coerceIn(0, maxOf(0, zoom.height - size))
        // Text under the button, in the picture's own rows and columns.
        val lower = zoom.height - up
        fun rowAt(py: Int) = ((py - zoom.panY) / zoom.scale / rowHeight).toInt()
        val left = terminal.getCursorX((zoom.width - size - zoom.panX) / zoom.scale)
        val covers = (rowAt(lower - size)..rowAt(lower - 1)).any { r ->
            r != box?.top && r in rows.indices && PromptBox.cells(rows[r].trimEnd()) { WcWidth.width(it) } > left
        } && emulator.mColumns > 0
        return Spot(up, box != null, covers)
    }

    /** The live screen's rows as text (also while scrolled back). */
    private fun rows(): List<String> {
        val emulator = terminal.mEmulator ?: return emptyList()
        val buffer = emulator.screen
        return (0 until emulator.mRows).map { r ->
            val line = buffer.allocateFullLineIfNecessary(buffer.externalToInternalRow(r))
            String(line.mText, 0, line.spaceUsed)
        }
    }

    private companion object {
        const val TAG = "PshVoice"
        const val CTRL_E: Byte = 5
        const val GATE_POLL_MS = 50L
        const val LOOK_MS = 80L
        const val HOLD_MS = 120L
        const val LOST_MS = 800L
        const val COVERING_ALPHA = 0.45f
        /** The rule is drawn in the middle of its row; the button's lower edge touches it. */
        const val RULE_IN_ROW = 0.5f
    }
}
