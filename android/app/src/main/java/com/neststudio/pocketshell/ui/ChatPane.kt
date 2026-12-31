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
    private val files: Boolean = true,
    private val openLink: OnLink = { _, _ -> },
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
    /** Shown and resumed (between [start] and [stop]). */
    private var active = false
    /** At an old place of the conversation ([goTo]): its end is not loaded, nothing is polled until reading gets there. */
    private var past = false
    private var pastJob: Job? = null
    private var olderJob: Job? = null
    private val flash = QuestionFlash()
    private val toBottom: View = root.findViewById(R.id.chatToBottom)

    /** Same answer rendering as the 챗 screen (tables, type scale, highlighted code, selection). */
    private val renderer by lazy { ChatRenderer(activity, files, openLink) }
    private val expanded = HashSet<String>()

    init {
        list.layoutManager = LinearLayoutManager(activity).apply { stackFromEnd = true }
        list.adapter = adapter
        list.itemAnimator = null // rows only ever get appended; no flashing on each poll
        if (readOnly) root.findViewById<View>(R.id.chatInputRow).visibility = View.GONE
        send.setOnClickListener { sendTyped() }
        toBottom.setOnClickListener { toEnd() }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // Later: this may come from the middle of a layout, where a view shown now would get no place.
                list.post {
                    updateToBottom()
                    if (dy != 0) loadAround()
                }
            }
        })
    }

    /** Starts polling (shown, screen resumed). */
    fun start() {
        active = true
        poll?.cancel()
        if (past || pastJob?.isActive == true) return
        poll = activity.lifecycleScope.launch {
            while (true) {
                val more = fetch()
                if (!more) delay(POLL_MS)
            }
        }
    }

    fun stop() {
        active = false
        poll?.cancel()
        poll = null
    }

    /** One read; true when the PC has more right away. */
    private suspend fun fetch(): Boolean {
        val a = api() ?: return false
        return try {
            val page = a.chat(sessionId(), log.cursor)
            olderJob?.join() // one change of the list at a time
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
        val changed = log.apply(page, trim = atEnd)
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
        if (!changed) return updateToBottom()
        val appended = !page.reset && firstId == log.messages.firstOrNull()?.id && log.messages.size > before
        if (appended) adapter.notifyItemRangeInserted(before, log.messages.size - before)
        else adapter.notifyDataSetChanged()
        list.post { updateToBottom() }
        // Follow new lines only for someone already at the end; reading further up is left alone.
        if (atEnd && log.messages.isNotEmpty()) {
            list.scrollToPosition(log.messages.size - 1)
            stickToEnd = false
        }
    }

    private fun updateToBottom() {
        toBottom.visibility = if (log.messages.isNotEmpty() && (past || list.canScrollVertically(1))) View.VISIBLE else View.GONE
    }

    /** ↓: the newest messages, read again when an old place is shown. */
    private fun toEnd() {
        pastJob?.cancel()
        if (past) {
            past = false
            log.clear()
            adapter.notifyDataSetChanged()
            loaded = false
            showLoading()
            updateToBottom()
            if (active) start()
        } else if (log.messages.isNotEmpty()) {
            list.scrollToPosition(log.messages.size - 1)
            list.post { list.scrollBy(0, TO_END_PX) } // the rest of a tall answer
        }
    }

    /**
     * Shows message [id] of [transcript] and lights it up: scrolls when it is loaded, else reads the conversation around
     * it. [failed] = could not (another conversation by now, no connection).
     */
    fun goTo(id: String, transcript: String?, failed: (Int) -> Unit) {
        poll?.cancel()
        poll = null
        pastJob?.cancel()
        stickToEnd = false
        if (transcript != null && transcript == log.key && reveal(id)) {
            if (active) start()
            return
        }
        pastJob = activity.lifecycleScope.launch {
            var problem = 0
            try {
                val a = api()
                val place = "$transcript:${id.substringBefore('.')}"
                val from = a?.chat(sessionId(), place)
                if (from == null) problem = R.string.questions_go_failed
                else if (!from.ok || from.reset) problem = R.string.questions_moved
                else {
                    val above = a.chatBefore(sessionId(), place)
                    olderJob?.cancel()
                    log.open(above, from)
                    past = from.more
                    loaded = true
                    status.visibility = View.GONE
                    adapter.notifyDataSetChanged()
                    if (!reveal(id)) problem = R.string.questions_go_failed
                }
            } catch (e: IOException) {
                problem = if (e is ApiException && e.code == 409) R.string.questions_moved else R.string.questions_go_failed
            } catch (e: JSONException) {
                problem = R.string.questions_go_failed
            }
            pastJob = null
            if (problem != 0) {
                if (log.messages.isEmpty()) stickToEnd = true
                failed(problem)
            }
            if (active) start()
        }
    }

    private fun reveal(id: String): Boolean {
        val at = log.messages.indexOfFirst { it.id == id }
        if (at < 0) return false
        flash.start(id)
        adapter.notifyItemChanged(at)
        list.showAtTop(at)
        list.post { updateToBottom() }
        return true
    }

    /** Reading near the top or, at an old place, near the bottom of what is loaded: gets more. */
    private fun loadAround() {
        if (olderJob?.isActive == true || pastJob?.isActive == true || log.messages.isEmpty()) return
        val lm = list.layoutManager as LinearLayoutManager
        val older = log.older
        val up = older != null && lm.findFirstVisibleItemPosition() in 0 until NEAR
        val down = past && lm.findLastVisibleItemPosition() >= log.messages.size - NEAR
        if (!up && !down) return
        val key = log.key
        olderJob = activity.lifecycleScope.launch {
            val a = api() ?: return@launch
            try {
                if (up) {
                    val page = a.chatBefore(sessionId(), older!!)
                    if (!page.ok || log.key != key) return@launch
                    val added = log.prepend(page)
                    if (added > 0) adapter.notifyItemRangeInserted(0, added)
                } else {
                    val page = a.chat(sessionId(), log.cursor)
                    if (!page.ok || log.key != key || !past) return@launch
                    if (page.reset) return@launch toEnd() // another conversation by now
                    val had = log.messages.size
                    log.apply(page, trim = false)
                    adapter.notifyItemRangeInserted(had, log.messages.size - had)
                    if (!page.more) {
                        past = false
                        updateToBottom()
                        list.post { if (active) start() }
                    }
                }
            } catch (e: IOException) {
                delay(POLL_MS) // offline: the next scroll asks again
            } catch (e: JSONException) {
                delay(POLL_MS)
            }
        }
    }

    /** 다시 입력: into the message box after what is there; sending stays with the person. */
    fun write(text: String) {
        input.setText(com.neststudio.pocketshell.core.Questions.appended(input.text.toString(), text))
        input.setSelection(input.length())
        input.requestFocus()
        input.postDelayed({ activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(input, 0) }, 200)
    }

    private fun showStatus(text: Int) {
        status.setText(text)
        status.visibility = View.VISIBLE
        if (text != R.string.chat_empty && log.messages.isNotEmpty()) {
            log.clear()
            adapter.notifyDataSetChanged()
        }
        updateToBottom()
    }

    /** Shown again: the status line says "loading" until the first answer. */
    fun showLoading() {
        if (!loaded) {
            status.setText(R.string.chat_loading)
            status.visibility = View.VISIBLE
        }
        stickToEnd = !past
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
                if (past) toEnd() // the answer comes at the end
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
                    text.text = WebLinks.mark(activity, (if (open) "▾ " else "▸ ") + m.text, files)
                    text.maxLines = if (open) Int.MAX_VALUE else 1
                    text.ellipsize = if (open) null else TextUtils.TruncateAt.END
                    text.setOnClickListener {
                        if (!expanded.add(m.id)) expanded.remove(m.id)
                        notifyItemChanged(h.bindingAdapterPosition)
                    }
                }
                else -> {
                    text.setOnClickListener(null)
                    text.text = WebLinks.mark(activity, m.text, files)
                    flash.bind(h.frame, m.id)
                }
            }
        }
    }

    private companion object {
        const val POLL_MS = 1500L
        /** Rows from the end of what is loaded where more is read. */
        const val NEAR = 10
        const val TO_END_PX = 1_000_000
        const val TYPE_USER = 0
        const val TYPE_AI = 1
        const val TYPE_TOOL = 2
    }
}
