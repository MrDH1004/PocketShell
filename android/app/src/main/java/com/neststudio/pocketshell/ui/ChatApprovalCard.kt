package com.neststudio.pocketshell.ui

import android.view.View
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChatApproval

/**
 * The tool call a chat waits on, above the message field: the whole command (or path and content), its folder and
 * 거절 / 승인. 승인 works only once all of the text was on screen, and not in the first moment after the card changed (a
 * double tap must not reach the next request).
 */
class ChatApprovalCard(private val card: View, private val answer: (String, Boolean) -> Unit) {
    private val title: TextView = card.findViewById(R.id.approvalTitle)
    private val body: TextView = card.findViewById(R.id.approvalText)
    private val scroll: NestedScrollView = card.findViewById(R.id.approvalScroll)
    private val approve: MaterialButton = card.findViewById(R.id.approvalYes)
    private val refuse: MaterialButton = card.findViewById(R.id.approvalNo)
    private var shown: AiChatApproval? = null
    private var ready = false
    private var sent = false
    private var readToEnd = false

    init {
        approve.setOnClickListener { send(true) }
        refuse.setOnClickListener { send(false) }
        scroll.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, _, _, _ -> update() })
        body.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            body.post {
                // As tall as the text, up to a third of the screen; the rest scrolls.
                val height = minOf(body.height, card.resources.displayMetrics.heightPixels * 3 / 10)
                if (scroll.layoutParams.height != height) {
                    scroll.layoutParams = scroll.layoutParams.apply { this.height = height }
                    scroll.post { update() }
                } else update()
            }
        }
    }

    fun show(waiting: List<AiChatApproval>) {
        val next = waiting.firstOrNull()
        card.visibility = if (next == null) View.GONE else View.VISIBLE
        if (next == null) {
            shown = null
            return
        }
        val c = card.context
        val head = c.getString(
            when (next.kind) {
                "command" -> R.string.aichat_approval_command
                "write" -> R.string.aichat_approval_write
                "read" -> R.string.aichat_approval_read
                else -> R.string.aichat_approval_search
            },
        )
        title.text = if (waiting.size > 1) c.getString(R.string.aichat_approval_more, head, waiting.size - 1) else head
        if (next.id == shown?.id) return
        shown = next
        ready = false
        sent = false
        readToEnd = false
        body.text = listOfNotNull(
            next.text,
            if (next.isCommand) c.getString(R.string.aichat_approval_folder, next.folder) else null,
            next.reason?.let { c.getString(R.string.aichat_approval_reason, it) },
            next.detail,
        ).joinToString("\n\n")
        scroll.scrollTo(0, 0)
        update()
        val id = next.id
        card.postDelayed({
            if (shown?.id == id) {
                ready = true
                update()
            }
        }, READY_MS)
    }

    /** The answer did not reach the PC. */
    fun retry() {
        sent = false
        update()
    }

    private fun send(yes: Boolean) {
        val id = shown?.id ?: return
        if (!ready || sent) return
        sent = true
        update()
        answer(id, yes)
    }

    private fun update() {
        // Only counted while laid out: before that nothing can be scrolled and everything looks read.
        if (ready && scroll.height > 0 && body.height > 0 && !scroll.canScrollVertically(1)) readToEnd = true
        refuse.isEnabled = ready && !sent
        approve.isEnabled = ready && !sent && readToEnd
        approve.setText(if (ready && !readToEnd) R.string.aichat_approval_scroll else R.string.aichat_approve)
    }

    private companion object {
        const val READY_MS = 700L
    }
}
