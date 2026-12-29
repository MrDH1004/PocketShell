package com.neststudio.pocketshell.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChatList
import com.neststudio.pocketshell.core.AiChatSummary
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * The 챗 tab of the first screen: search, the chat list (pinned first), long press for 이름 바꾸기 / 고정 / 터미널로
 * 이어가기 / 삭제, and 새 챗 (the FAB while this tab shows).
 */
class AiChatListController(
    private val activity: AppCompatActivity,
    root: View,
    private val api: () -> ApiClient?,
    /** A session to open (터미널로 이어가기). */
    private val openSession: (com.neststudio.pocketshell.core.SessionInfo) -> Unit,
) {
    private val search: EditText = root.findViewById(R.id.chatSearch)
    private val swipe: SwipeRefreshLayout = root.findViewById(R.id.chatSwipe)
    private val list: RecyclerView = root.findViewById(R.id.chatListView)
    private val empty: TextView = root.findViewById(R.id.chatEmpty)
    private val adapter = Adapter()
    private var chats: List<AiChatSummary> = emptyList()
    private var engines: List<String> = emptyList()
    private var loop: Job? = null
    private var searchJob: Job? = null

    init {
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter
        swipe.setOnRefreshListener { refresh() }
        search.doAfterTextChanged {
            searchJob?.cancel()
            searchJob = activity.lifecycleScope.launch {
                delay(SEARCH_DELAY_MS)
                refresh()
            }
        }
    }

    /** Shown (tab picked, screen resumed): load now and keep the running badges current. */
    fun start() {
        loop?.cancel()
        loop = activity.lifecycleScope.launch {
            while (true) {
                refresh()
                delay(REFRESH_MS)
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
    }

    fun refresh() {
        val a = api() ?: return
        val query = search.text.toString().trim()
        activity.lifecycleScope.launch {
            try {
                val r = a.aiChats(query)
                if (query != search.text.toString().trim()) return@launch // typed on meanwhile
                chats = r.chats
                engines = r.engines
                show(if (chats.isEmpty()) activity.getString(if (query.isEmpty()) R.string.aichat_empty else R.string.aichat_no_match) else null)
            } catch (e: ApiException) {
                show(activity.getString(if (e.code == 404) R.string.aichat_old_host else R.string.aichat_load_failed, e.message))
            } catch (e: IOException) {
                if (chats.isEmpty()) show(activity.getString(R.string.aichat_load_failed, e.message ?: e.javaClass.simpleName))
            } catch (e: JSONException) {
                show(activity.getString(R.string.aichat_old_host))
            } finally {
                swipe.isRefreshing = false
            }
        }
    }

    private fun show(message: String?) {
        empty.text = message.orEmpty()
        empty.visibility = if (message != null) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    /** 새 챗: pick the engine (only those on the PC), then the chat opens. */
    fun showNewChat() {
        val a = api() ?: return
        activity.lifecycleScope.launch {
            val list = try {
                engines.ifEmpty { a.aiChats().engines }
            } catch (e: IOException) {
                toast(activity.getString(R.string.aichat_load_failed, e.message ?: ""))
                return@launch
            } catch (e: JSONException) {
                toast(activity.getString(R.string.aichat_old_host))
                return@launch
            }
            if (list.isEmpty()) {
                toast(activity.getString(R.string.aichat_no_engine))
                return@launch
            }
            // Each engine with its permission line under the name (Codex reads the whole PC: the user should know).
            val muted = androidx.core.content.ContextCompat.getColor(activity, R.color.text_muted)
            val names = list.map {
                val codex = it == AiChatView.ENGINE_CODEX
                val name = activity.getString(if (codex) R.string.aichat_engine_codex else R.string.aichat_engine_claude)
                val notice = activity.getString(if (codex) R.string.aichat_notice_codex else R.string.aichat_notice_claude)
                android.text.SpannableStringBuilder(name).append("\n").also { sb ->
                    val start = sb.length
                    sb.append(notice)
                    sb.setSpan(android.text.style.RelativeSizeSpan(0.8f), start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(android.text.style.ForegroundColorSpan(muted), start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.aichat_new_title)
                .setItems(names.toTypedArray<CharSequence>()) { _, which -> create(a, list[which]) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun create(a: ApiClient, engine: String) {
        activity.lifecycleScope.launch {
            try {
                val c = a.createAiChat(engine)
                activity.startActivity(AiChatActivity.intent(activity, c.id))
            } catch (e: IOException) {
                toast(activity.getString(R.string.aichat_load_failed, e.message ?: ""))
            } catch (e: JSONException) {
                toast(activity.getString(R.string.aichat_old_host))
            }
        }
    }

    private fun showActions(c: AiChatSummary) {
        val actions = listOf<Pair<Int, () -> Unit>>(
            R.string.aichat_rename to { AiChatActions.rename(activity, api(), c.id, c.title) { refresh() } },
            (if (c.pinned) R.string.aichat_unpin else R.string.aichat_pin) to { setPinned(c, !c.pinned) },
            R.string.aichat_terminal to { AiChatActions.terminal(activity, api(), c.id, openSession) },
            R.string.aichat_delete to { AiChatActions.delete(activity, api(), c.id, c.title) { refresh() } },
        )
        AlertDialog.Builder(activity)
            .setTitle(c.title)
            .setItems(actions.map { activity.getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun setPinned(c: AiChatSummary, pinned: Boolean) {
        val a = api() ?: return
        // Moves at once; the PC's answer (or the next refresh) confirms it.
        chats = AiChatList.ordered(chats.map { if (it.id == c.id) it.copy(pinned = pinned) else it })
        adapter.notifyDataSetChanged()
        activity.lifecycleScope.launch {
            try {
                a.updateAiChat(c.id, pinned = pinned)
            } catch (e: IOException) {
                toast(activity.getString(R.string.aichat_load_failed, e.message ?: ""))
            } catch (e: JSONException) {
                toast(activity.getString(R.string.aichat_old_host))
            }
            refresh()
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun timeOf(iso: String): String = try {
        com.neststudio.pocketshell.core.SessionTime.short(OffsetDateTime.parse(iso).toInstant(), java.time.Instant.now(), ZoneId.systemDefault())
    } catch (e: DateTimeParseException) {
        ""
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = chats.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_ai_chat, parent, false)) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val c = chats[position]
            val v = holder.itemView
            v.findViewById<TextView>(R.id.title).text = c.title
            v.findViewById<TextView>(R.id.time).text = timeOf(c.updated)
            v.findViewById<TextView>(R.id.badge).apply {
                val badge = when {
                    c.running -> R.string.aichat_running_badge
                    c.pinned -> R.string.aichat_pinned_badge
                    else -> 0
                }
                visibility = if (badge != 0) View.VISIBLE else View.GONE
                if (badge != 0) setText(badge)
            }
            v.findViewById<TextView>(R.id.detail).text =
                AiChatView.engineName(c.engine) + (c.preview?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            v.setOnClickListener { activity.startActivity(AiChatActivity.intent(activity, c.id)) }
            v.setOnLongClickListener { showActions(c); true }
        }
    }

    private companion object {
        const val REFRESH_MS = 5000L
        const val SEARCH_DELAY_MS = 300L
    }
}

/** Chat actions shared by the list (long press) and the chat screen (⋮). */
object AiChatActions {
    fun rename(activity: AppCompatActivity, api: ApiClient?, id: String, current: String, done: (String) -> Unit) {
        val a = api ?: return
        val input = EditText(activity).apply {
            setText(current)
            setSelection(text.length)
            isSingleLine = true
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(activity)
            .setTitle(R.string.aichat_rename)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val title = input.text.toString().trim()
                if (title.isEmpty()) return@setPositiveButton
                activity.lifecycleScope.launch {
                    try {
                        done(a.updateAiChat(id, title = title).title)
                    } catch (e: IOException) {
                        Toast.makeText(activity, activity.getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    } catch (e: JSONException) {
                        Toast.makeText(activity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun delete(activity: AppCompatActivity, api: ApiClient?, id: String, title: String, done: () -> Unit) {
        val a = api ?: return
        AlertDialog.Builder(activity)
            .setMessage(activity.getString(R.string.aichat_delete_confirm, title))
            .setPositiveButton(R.string.aichat_delete) { _, _ ->
                activity.lifecycleScope.launch {
                    try {
                        a.deleteAiChat(id)
                        done()
                    } catch (e: IOException) {
                        Toast.makeText(activity, activity.getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun terminal(activity: AppCompatActivity, api: ApiClient?, id: String, open: (com.neststudio.pocketshell.core.SessionInfo) -> Unit) {
        val a = api ?: return
        activity.lifecycleScope.launch {
            try {
                open(a.aiChatTerminal(id))
            } catch (e: IOException) {
                Toast.makeText(activity, activity.getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            } catch (e: JSONException) {
                Toast.makeText(activity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
            }
        }
    }
}
