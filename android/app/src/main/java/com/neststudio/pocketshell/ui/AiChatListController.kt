package com.neststudio.pocketshell.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChat
import com.neststudio.pocketshell.core.AiChatList
import com.neststudio.pocketshell.core.AiChatProject
import com.neststudio.pocketshell.core.AiChatProjectRef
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
 * The 챗 tab of the first screen: search, project chips (filter; new chats go into the picked one), the chat list (pinned first), long press for 이름 바꾸기 / 고정 / 터미널로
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
    private var notices: Map<String, String> = emptyMap()
    private val projectScroll: View = root.findViewById(R.id.chatProjectScroll)
    private val projectRow: LinearLayout = root.findViewById(R.id.chatProjects)
    /** null: the PC is older than projects. */
    private var projects: List<AiChatProjectRef>? = null
    /** Only this project's chats, and new chats go into it; null = 전체. */
    private var project: String? = null
    private val shown get() = if (project == null) chats else chats.filter { it.project == project }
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
                notices = r.notices
                if (projects != r.projects) {
                    projects = r.projects
                    if (r.projects.orEmpty().none { it.id == project }) project = null
                    showProjects()
                }
                showChats()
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

    private fun showChats() {
        val message = when {
            shown.isNotEmpty() -> null
            search.text.isNotBlank() -> R.string.aichat_no_match
            project != null -> R.string.aichat_project_empty
            else -> R.string.aichat_empty
        }
        show(message?.let(activity::getString))
    }

    /** 전체 / one chip per project / + 프로젝트; the picked project is followed by the way into its settings. */
    private fun showProjects() {
        val list = projects
        projectScroll.visibility = if (list == null) View.GONE else View.VISIBLE
        projectRow.removeAllViews()
        if (list == null) return
        if (list.isNotEmpty()) chip(activity.getString(R.string.aichat_project_all), project == null) { pick(null) }
        for (p in list) {
            chip(p.name, p.id == project) { pick(p.id) }.setOnLongClickListener { openProject(p.id); true }
            if (p.id == project) chip(activity.getString(R.string.aichat_project_settings), false) { openProject(p.id) }
        }
        chip(activity.getString(R.string.aichat_project_new), false) {
            AiChatActions.newProject(activity, api()) {
                project = it.id
                projects = projects.orEmpty() + AiChatProjectRef(it.id, it.name)
                showProjects()
                showChats()
                openProject(it.id)
            }
        }
    }

    private fun pick(id: String?) {
        project = id
        showProjects()
        showChats()
    }

    private fun openProject(id: String) = activity.startActivity(AiChatProjectActivity.intent(activity, id))

    private fun chip(label: String, on: Boolean, click: () -> Unit): TextView {
        val d = activity.resources.displayMetrics.density
        return TextView(activity).apply {
            text = label
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            isSingleLine = true
            maxWidth = (200 * d).toInt()
            ellipsize = android.text.TextUtils.TruncateAt.END
            isSelected = on
            setTextColor(androidx.core.content.ContextCompat.getColor(activity, if (on) R.color.accent_on_container else R.color.text_secondary))
            setBackgroundResource(if (on) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
            setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
            setOnClickListener { click() }
            projectRow.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (36 * d).toInt()).apply { marginEnd = (6 * d).toInt() })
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
                engines.ifEmpty { a.aiChats().also { notices = it.notices }.engines }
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
                val notice = notices[it] ?: activity.getString(if (codex) R.string.aichat_notice_codex else R.string.aichat_notice_claude)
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
                activity.startActivity(AiChatActivity.intent(activity, AiChatActions.unusedOrNew(activity, a, engine, project)))
            } catch (e: IOException) {
                toast(activity.getString(R.string.aichat_load_failed, e.message ?: ""))
            } catch (e: JSONException) {
                toast(activity.getString(R.string.aichat_old_host))
            }
        }
    }

    private fun showActions(c: AiChatSummary) {
        val actions = listOfNotNull<Pair<Int, () -> Unit>>(
            R.string.aichat_rename to { AiChatActions.rename(activity, api(), c.id, c.title) { refresh() } },
            (if (c.pinned) R.string.aichat_unpin else R.string.aichat_pin) to { setPinned(c, !c.pinned) },
            if (projects == null) null else R.string.aichat_project_move to { AiChatActions.moveToProject(activity, api(), c.id, c.project) { refresh() } },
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
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_ai_chat, parent, false)) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val c = shown[position]
            val v = holder.itemView
            v.findViewById<TextView>(R.id.title).text = c.title
            v.findViewById<TextView>(R.id.time).text = timeOf(c.updated)
            v.findViewById<TextView>(R.id.badge).apply {
                val badge = when {
                    c.waiting -> R.string.aichat_waiting_badge
                    c.running -> R.string.aichat_running_badge
                    c.pinned -> R.string.aichat_pinned_badge
                    else -> 0
                }
                visibility = if (badge != 0) View.VISIBLE else View.GONE
                if (badge != 0) setText(badge)
            }
            v.findViewById<TextView>(R.id.detail).text =
                AiChatView.engineName(c.engine) + (if (project != null) "" else projects?.firstOrNull { it.id == c.project }?.let { " · " + it.name }.orEmpty()) + (c.preview?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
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
    /** An unused chat of the same kind (nothing being written in it) is opened again: leaving one without asking does not pile up 새 챗 entries. */
    suspend fun unusedOrNew(context: Context, a: ApiClient, engine: String, project: String?): String {
        val untitled = context.getString(R.string.aichat_new)
        val pcId = (context.applicationContext as PkshellApp).pairing()?.id.orEmpty()
        val unused = a.aiChats().chats.firstOrNull { !ChatDrafts.has(context, pcId, it.id) && it.count == 0 && it.engine == engine && it.project == project && !it.pinned && it.title == untitled }
        return unused?.id ?: a.createAiChat(engine, project).id
    }

    /** One line of text; [done] gets it when it is not blank. */
    fun askText(activity: AppCompatActivity, title: Int, current: String, done: (String) -> Unit) {
        val input = EditText(activity).apply {
            setText(current)
            setSelection(text.length)
            isSingleLine = true
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun newProject(activity: AppCompatActivity, api: ApiClient?, done: (AiChatProject) -> Unit) {
        val a = api ?: return
        askText(activity, R.string.aichat_project_new_title, "") { name ->
            activity.lifecycleScope.launch {
                try {
                    done(a.createAiChatProject(name))
                } catch (e: IOException) {
                    Toast.makeText(activity, activity.getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                } catch (e: JSONException) {
                    Toast.makeText(activity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** 프로젝트로 이동: 없음, one of the projects, or a new one; [done] gets the chat as it is then. */
    fun moveToProject(activity: AppCompatActivity, api: ApiClient?, id: String, current: String?, done: (AiChat) -> Unit) {
        val a = api ?: return
        fun failed(e: Exception) = Toast.makeText(activity, activity.getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
        fun move(to: String) = activity.lifecycleScope.launch {
            try {
                done(a.updateAiChat(id, project = to))
            } catch (e: IOException) {
                failed(e)
            } catch (e: JSONException) {
                failed(e)
            }
        }
        activity.lifecycleScope.launch {
            val list = try {
                a.aiChats("").projects.orEmpty()
            } catch (e: IOException) {
                failed(e)
                return@launch
            } catch (e: JSONException) {
                failed(e)
                return@launch
            }
            if (activity.isFinishing) return@launch
            val labels = listOf(activity.getString(R.string.aichat_project_none)) + list.map { it.name } + activity.getString(R.string.aichat_project_new)
            val checked = if (current.isNullOrEmpty()) 0 else list.indexOfFirst { it.id == current } + 1
            AlertDialog.Builder(activity)
                .setTitle(R.string.aichat_project_move)
                .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                    d.dismiss()
                    when {
                        which == checked -> Unit
                        which == 0 -> move("")
                        which <= list.size -> move(list[which - 1].id)
                        else -> newProject(activity, a) { move(it.id) }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    fun rename(activity: AppCompatActivity, api: ApiClient?, id: String, current: String, done: (String) -> Unit) {
        val a = api ?: return
        askText(activity, R.string.aichat_rename, current) { title ->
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
    }

    fun delete(activity: AppCompatActivity, api: ApiClient?, id: String, title: String, done: () -> Unit) {
        val a = api ?: return
        AlertDialog.Builder(activity)
            .setMessage(activity.getString(R.string.aichat_delete_confirm, title))
            .setPositiveButton(R.string.aichat_delete) { _, _ ->
                activity.lifecycleScope.launch {
                    try {
                        a.deleteAiChat(id)
                        ChatDrafts.chatDeleted(activity, (activity.application as PkshellApp).pairing()?.id.orEmpty(), id)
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
