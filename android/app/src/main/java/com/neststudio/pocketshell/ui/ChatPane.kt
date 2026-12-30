package com.neststudio.pocketshell.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AgentPrompts
import com.neststudio.pocketshell.core.ChatLog
import com.neststudio.pocketshell.core.ChatMessage
import com.neststudio.pocketshell.core.ChatPage
import com.neststudio.pocketshell.core.ShareTargets
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/**
 * The chat view of an AI session (terminal ⋮ → 채팅으로 보기): the conversation from the PC's transcript of the AI CLI
 * as bubbles (answers rendered as markdown, tool calls one line each), polled while shown. Text typed below goes into
 * the session the way the Git screen's notes do (one bracketed paste, then Enter).
 */
class ChatPane(
    private val activity: AppCompatActivity,
    root: View,
    private val api: () -> ApiClient?,
    private val sessionId: () -> String,
    readOnly: Boolean,
    /** The session's connection is up; when not, a sent message is queued instead ([queue]). */
    private val connected: () -> Boolean = { true },
    private val queue: (String) -> Unit = {},
    private val openLink: (String) -> Unit = {},
) {
    private val list: RecyclerView = root.findViewById(R.id.chatList)
    private val status: TextView = root.findViewById(R.id.chatStatus)
    private val input: EditText = root.findViewById(R.id.chatInput)
    private val send: View = root.findViewById(R.id.chatSend)
    private val log = ChatLog()
    private val adapter = Adapter()
    private var poll: Job? = null
    /** Scroll to the end with the next update (opened, or just sent): the answer should be in view. */
    private var stickToEnd = true
    private var loaded = false

    /** Same answer rendering as the 챗 screen (tables, type scale, highlighted code, selection). */
    private val renderer by lazy { ChatRenderer(activity, filePaths = false, openLink) }
    private val expanded = HashSet<String>()

    init {
        list.layoutManager = LinearLayoutManager(activity).apply { stackFromEnd = true }
        list.adapter = adapter
        list.itemAnimator = null // rows only ever get appended; no flashing on each poll
        if (readOnly) root.findViewById<View>(R.id.chatInputRow).visibility = View.GONE
        send.setOnClickListener { sendTyped() }
    }

    /** Starts polling (shown, screen resumed). */
    fun start() {
        poll?.cancel()
        poll = activity.lifecycleScope.launch {
            while (true) {
                val more = fetch()
                if (!more) delay(POLL_MS)
            }
        }
    }

    fun stop() {
        poll?.cancel()
        poll = null
    }

    /** One read; true when the PC has more right away. */
    private suspend fun fetch(): Boolean {
        val a = api() ?: return false
        return try {
            val page = a.chat(sessionId(), log.cursor)
            show(page)
            page.ok && page.more
        } catch (e: ApiException) {
            // 404 without the host's "session not found": a PC from before the chat view.
            showStatus(if (e.code == 404 && !e.body.contains("session not found")) R.string.chat_old_host else R.string.chat_unknown)
            false
        } catch (e: IOException) {
            false // offline: the terminal's connection status says so; keep what is shown
        } catch (e: JSONException) {
            showStatus(R.string.chat_old_host)
            false
        }
    }

    private fun show(page: ChatPage) {
        val atEnd = stickToEnd || !list.canScrollVertically(1)
        val before = log.messages.size
        val firstId = log.messages.firstOrNull()?.id
        val changed = log.apply(page)
        loaded = true
        when {
            !page.ok -> showStatus(
                when {
                    page.status == ChatPage.STATUS_NONE -> R.string.chat_none
                    page.reason == ChatPage.REASON_NO_CONVERSATION -> R.string.chat_not_started // CLI started, nothing sent yet
                    page.reason?.startsWith(ChatPage.REASON_NOT_RECORDED) == true -> R.string.chat_not_recorded // waiting at a start prompt?
                    else -> R.string.chat_unknown
                },
            )
            log.messages.isEmpty() -> showStatus(R.string.chat_empty)
            else -> status.visibility = View.GONE
        }
        if (!changed) return
        val appended = !page.reset && firstId == log.messages.firstOrNull()?.id && log.messages.size > before
        if (appended) adapter.notifyItemRangeInserted(before, log.messages.size - before)
        else adapter.notifyDataSetChanged()
        // Follow new lines only for someone already at the end; reading further up is left alone.
        if (atEnd && log.messages.isNotEmpty()) {
            list.scrollToPosition(log.messages.size - 1)
            stickToEnd = false
        }
    }

    private fun showStatus(text: Int) {
        status.setText(text)
        status.visibility = View.VISIBLE
        if (text != R.string.chat_empty && log.messages.isNotEmpty()) {
            log.clear()
            adapter.notifyDataSetChanged()
        }
    }

    /** Shown again: the status line says "loading" until the first answer. */
    fun showLoading() {
        if (!loaded) {
            status.setText(R.string.chat_loading)
            status.visibility = View.VISIBLE
        }
        stickToEnd = true
    }

    private fun sendTyped() {
        val text = input.text.toString()
        if (text.isBlank()) return
        val message = AgentPrompts.inputText(text)
        val a = api()
        if (a == null || !connected()) {
            // Reconnecting: kept in the queue and sent once the PC is back (if the session still runs).
            queue(message)
            input.setText("")
            return
        }
        send.isEnabled = false
        activity.lifecycleScope.launch {
            try {
                a.sendInput(sessionId(), message, enter = true)
                input.setText("")
                if (!AgentPrompts.fits(text)) toast(activity.getString(R.string.chat_send_cut, ShareTargets.MAX_TEXT))
                stickToEnd = true
                if (poll != null) start() // read the echo right away
            } catch (e: ApiException) {
                toast(ErrorText.of(activity, R.string.chat_send_failed, e))
            } catch (e: IOException) {
                // Never reached the PC: queue it. Cut off after connecting, it may have arrived: say so, do not resend.
                if (com.neststudio.pocketshell.core.OutboxRules.undelivered(e)) {
                    queue(message)
                    input.setText("")
                } else {
                    toast(ErrorText.of(activity, R.string.chat_send_failed, e))
                }
            } finally {
                send.isEnabled = true
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun copy(text: String) {
        activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("chat", text))
        Toast.makeText(activity, R.string.chat_tool_copied, Toast.LENGTH_SHORT).show()
    }

    /** [text] for user and tool rows, [body] (filled by [ChatRenderer]) for answers. */
    private inner class Holder(val frame: FrameLayout, val text: TextView?, val body: LinearLayout?) : RecyclerView.ViewHolder(frame)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount(): Int = log.messages.size

        override fun getItemViewType(position: Int): Int {
            val m = log.messages[position]
            return when {
                m.isUser -> TYPE_USER
                m.isTool -> TYPE_TOOL
                else -> TYPE_AI
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val d = parent.resources.displayMetrics.density
            val frame = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val side = (d * 10).toInt()
            if (viewType == TYPE_AI) {
                // Full width: markdown's list margins and tables need it.
                val body = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_bubble_ai)
                    setPadding((d * 14).toInt(), (d * 10).toInt(), (d * 14).toInt(), (d * 12).toInt())
                }
                frame.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(side, (d * 4).toInt(), side, (d * 4).toInt())
                })
                return Holder(frame, null, body)
            }
            val tv = TextView(parent.context).apply {
                setTextColor(ContextCompat.getColor(context, if (viewType == TYPE_TOOL) R.color.text_muted else R.color.text_primary))
                if (viewType == TYPE_TOOL) {
                    textSize = ChatRenderer.TOOL_SP
                    setPadding((d * 16).toInt(), (d * 2).toInt(), (d * 16).toInt(), (d * 2).toInt())
                } else {
                    textSize = ChatRenderer.BODY_SP
                    setLineSpacing(0f, ChatRenderer.LINE_SPACING)
                    setBackgroundResource(R.drawable.bg_bubble_user)
                    setPadding((d * 14).toInt(), (d * 10).toInt(), (d * 14).toInt(), (d * 10).toInt())
                    maxWidth = (parent.resources.displayMetrics.widthPixels * 0.86f).toInt()
                }
            }
            val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (viewType == TYPE_USER) Gravity.END else Gravity.START
                setMargins(side, (d * if (viewType == TYPE_TOOL) 1 else 4).toInt(), side, (d * if (viewType == TYPE_TOOL) 1 else 4).toInt())
            }
            frame.addView(tv, lp)
            return Holder(frame, tv, null)
        }

        override fun onViewAttachedToWindow(holder: Holder) {
            holder.body?.let(renderer::reattach)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val m = log.messages[position]
            val body = h.body
            if (body != null) {
                renderer.bind(body, m.text)
                return
            }
            val text = h.text ?: return
            WebLinks.touch(text, openLink) { copy(m.text) }
            when {
                m.isTool -> {
                    val open = m.id in expanded
                    text.text = WebLinks.mark(activity, (if (open) "▾ " else "▸ ") + m.text)
                    text.maxLines = if (open) Int.MAX_VALUE else 1
                    text.ellipsize = if (open) null else TextUtils.TruncateAt.END
                    text.setOnClickListener {
                        if (!expanded.add(m.id)) expanded.remove(m.id)
                        notifyItemChanged(h.bindingAdapterPosition)
                    }
                }
                else -> {
                    text.setOnClickListener(null)
                    text.text = WebLinks.mark(activity, m.text)
                }
            }
        }
    }

    private companion object {
        const val POLL_MS = 1500L
        const val TYPE_USER = 0
        const val TYPE_AI = 1
        const val TYPE_TOOL = 2
    }
}
