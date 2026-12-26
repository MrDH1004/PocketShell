package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AgentPrompts
import com.neststudio.pocketshell.core.DiffLineKind
import com.neststudio.pocketshell.core.DiffLines
import com.neststudio.pocketshell.core.DiffNote
import com.neststudio.pocketshell.core.DiffNoteStore
import com.neststudio.pocketshell.core.DiffPos
import com.neststudio.pocketshell.core.DiffPositions
import com.neststudio.pocketshell.core.GitFile
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Uncommitted changes of the project a session runs in: branch and the changed files, then one file's diff with added /
 * removed lines coloured. Opened once per screen: list mode without [EXTRA_FILE], diff mode with it. Nothing runs git
 * here: a long-pressed diff line takes a note, and the notes (or "commit") are typed into the project's AI session.
 */
class GitChangesActivity : AppCompatActivity() {

    private lateinit var header: TextView
    private lateinit var message: TextView
    private lateinit var swipe: SwipeRefreshLayout
    private val adapter = FileAdapter { openDiff(it) }
    private var dir = ""
    private var root = ""
    private var file: String? = null
    private lateinit var actions: View
    /** Diff mode: the diff's lines and where each sits in the file. */
    private var diffLines: List<String> = emptyList()
    private var positions: List<DiffPos?> = emptyList()
    private var touchY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_git)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = false)
        dir = intent.getStringExtra(EXTRA_DIR).orEmpty()
        val file = intent.getStringExtra(EXTRA_FILE)
        this.file = file
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = if (file != null) file.substringAfterLast('/') else getString(R.string.git_title)
            subtitle = if (file != null) file.substringBeforeLast('/', "").ifBlank { null } else intent.getStringExtra(EXTRA_TITLE)
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationContentDescription(R.string.back)
            setNavigationOnClickListener { finish() }
            if (file == null) {
                menu.add(0, MENU_REFRESH, 0, R.string.refresh).setIcon(R.drawable.ic_refresh)
                    .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
                setOnMenuItemClickListener { if (it.itemId == MENU_REFRESH) load(); true }
            }
        }
        header = findViewById(R.id.header)
        message = findViewById(R.id.message)
        swipe = findViewById(R.id.swipe)
        actions = findViewById(R.id.actions)
        findViewById<View>(R.id.notesCount).setOnClickListener { showNotes() }
        findViewById<View>(R.id.notesSend).setOnClickListener { sendNotes() }
        findViewById<View>(R.id.commit).apply {
            visibility = if (file == null) View.VISIBLE else View.GONE
            setOnClickListener { askCommit() }
        }
        if (file == null) {
            val list = findViewById<RecyclerView>(R.id.list)
            list.layoutManager = LinearLayoutManager(this)
            list.adapter = adapter
            swipe.setOnRefreshListener { load() }
            load()
        } else {
            root = dir
            swipe.visibility = View.GONE
            findViewById<View>(R.id.diffScroll).visibility = View.VISIBLE
            loadDiff(file, intent.getBooleanExtra(EXTRA_UNTRACKED, false))
        }
    }

    override fun onResume() {
        super.onResume()
        updateActions() // notes added on a diff screen show on the list when coming back
        (application as PkshellApp).pairing()?.id?.let { com.neststudio.pocketshell.data.OutboxStore.flushLater(this, it) }
    }

    private fun showMessage(text: String?) {
        message.text = text
        message.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun load() {
        val api = (application as PkshellApp).api() ?: return finish()
        swipe.isRefreshing = true
        lifecycleScope.launch {
            try {
                val s = api.gitStatus(dir)
                root = s.root
                updateActions()
                val parts = buildList {
                    add(getString(R.string.git_branch, s.branch.ifBlank { "?" }))
                    if (s.ahead > 0) add(getString(R.string.git_ahead, s.ahead))
                    if (s.behind > 0) add(getString(R.string.git_behind, s.behind))
                    if (s.files.isNotEmpty()) add(getString(R.string.git_summary, s.files.size, s.totalAdded, s.totalRemoved))
                }
                header.text = parts.joinToString("  ·  ") + "\n" + s.root
                header.visibility = View.VISIBLE
                adapter.submit(s.files)
                showMessage(
                    when {
                        s.files.isEmpty() -> getString(R.string.git_clean)
                        s.truncated -> getString(R.string.git_truncated, s.files.size)
                        else -> null
                    },
                )
            } catch (e: ApiException) {
                // The PC says why (not a git repository, git not installed): its own words. A 404 without them is an
                // older PC that has no such route.
                val reason = pcReason(e)
                showMessage(
                    when {
                        reason != null && e.code != 401 -> reason
                        e.code == 404 || e.code == 405 -> getString(R.string.git_old_pc)
                        else -> ErrorText.of(this@GitChangesActivity, R.string.git_failed, e)
                    },
                )
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@GitChangesActivity, R.string.git_failed, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@GitChangesActivity, R.string.git_failed, e))
            } finally {
                swipe.isRefreshing = false
            }
        }
    }

    private fun pcReason(e: ApiException): String? = try {
        org.json.JSONObject(e.body).optString("error", "").ifBlank { null }
    } catch (x: org.json.JSONException) {
        null
    }

    private fun openDiff(f: GitFile) {
        startActivity(
            Intent(this, GitChangesActivity::class.java)
                .putExtra(EXTRA_DIR, root)
                .putExtra(EXTRA_FILE, f.path)
                .putExtra(EXTRA_UNTRACKED, f.isUntracked),
        )
    }

    private fun loadDiff(file: String, untracked: Boolean) {
        val api = (application as PkshellApp).api() ?: return finish()
        val view = findViewById<TextView>(R.id.diff)
        view.setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) touchY = e.y
            false
        }
        view.setOnLongClickListener { noteAt(view, file); true }
        lifecycleScope.launch {
            try {
                val d = api.gitDiff(root, file, untracked)
                diffLines = d.diff.trimEnd('\n').split('\n')
                positions = DiffPositions.of(diffLines)
                view.text = colour(file)
                updateActions()
                if (!tipShown && positions.any { it != null }) {
                    tipShown = true // once per app start
                    Toast.makeText(this@GitChangesActivity, R.string.git_note_tip, Toast.LENGTH_SHORT).show()
                }
                showMessage(
                    when {
                        d.binary -> getString(R.string.git_binary)
                        d.truncated -> getString(R.string.git_diff_truncated)
                        d.diff.isBlank() -> getString(R.string.git_no_diff)
                        else -> null
                    },
                )
            } catch (e: ApiException) {
                showMessage(pcReason(e)?.takeIf { e.code != 401 } ?: ErrorText.of(this@GitChangesActivity, R.string.git_failed, e))
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@GitChangesActivity, R.string.git_failed, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@GitChangesActivity, R.string.git_failed, e))
            }
        }
    }

    // ---- line notes and requests to the AI session (nothing runs git on the PC by itself)

    private fun notes(): DiffNoteStore? {
        val pc = (application as PkshellApp).pairing() ?: return null
        return if (root.isBlank()) null else DiffNoteStore.of(pc.id, root)
    }

    /** The bottom bar: pending notes (count, send) and, on the file list, the commit request. */
    private fun updateActions() {
        val n = notes()?.size ?: 0
        val count = findViewById<Button>(R.id.notesCount)
        count.text = getString(R.string.git_notes_count, n)
        count.visibility = if (n > 0) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.notesSend).visibility = if (n > 0) View.VISIBLE else View.GONE
        actions.visibility = if (n > 0 || (file == null && root.isNotBlank())) View.VISIBLE else View.GONE
    }

    /** Long press on the diff: the line under the finger gets a note (file lines only, not hunk headers). */
    private fun noteAt(view: TextView, path: String) {
        val layout = view.layout ?: return
        val y = (touchY - view.totalPaddingTop).toInt().coerceAtLeast(0)
        val offset = layout.getLineStart(layout.getLineForVertical(y))
        val text = view.text
        var index = 0
        for (i in 0 until minOf(offset, text.length)) if (text[i] == '\n') index++
        val pos = positions.getOrNull(index)
        if (pos == null) {
            Toast.makeText(this, R.string.git_note_no_line, Toast.LENGTH_SHORT).show()
            return
        }
        val store = notes() ?: return
        editNote(store, store.get(path, pos) ?: DiffNote(path, pos.line, pos.deleted, diffLines[index], ""))
    }

    private fun editNote(store: DiffNoteStore, n: DiffNote, then: () -> Unit = {}) {
        val pad = (resources.displayMetrics.density * 20).toInt()
        val input = android.widget.EditText(this).apply {
            setText(n.note)
            setSelection(text.length)
            hint = getString(R.string.git_note_hint)
            minLines = 2
            maxLines = 6
        }
        val box = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val b = AlertDialog.Builder(this)
            .setTitle(if (n.deleted) getString(R.string.git_note_deleted_line, n.path, n.line) else "${n.path}:${n.line}")
            .setMessage(n.code.trimEnd().take(AgentPrompts.MAX_CODE * 2))
            .setView(box)
            .setPositiveButton(R.string.git_note_save) { _, _ ->
                store.put(n.copy(note = input.text.toString()))
                noteChanged()
                then()
            }
            .setNegativeButton(R.string.cancel, null)
        if (n.note.isNotBlank()) b.setNeutralButton(R.string.git_note_delete) { _, _ ->
            store.remove(n)
            noteChanged()
            then()
        }
        val d = b.create()
        d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        d.show()
        input.requestFocus()
    }

    private fun noteChanged() {
        updateActions()
        val f = file ?: return
        if (diffLines.isNotEmpty()) findViewById<TextView>(R.id.diff).text = colour(f)
    }

    /** All pending notes: tap one to edit or delete it. */
    private fun showNotes() {
        val store = notes() ?: return
        val all = store.all()
        if (all.isEmpty()) return updateActions()
        val labels = all.map { n -> "${n.path}:${n.line}${if (n.deleted) "(-)" else ""} — ${n.note}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.git_notes_title)
            .setItems(labels) { _, which -> editNote(store, all[which]) { showNotes() } }
            .setPositiveButton(R.string.git_notes_send) { _, _ -> sendNotes() }
            .setNeutralButton(R.string.git_notes_clear) { _, _ ->
                store.clear()
                noteChanged()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun sendNotes() {
        val store = notes() ?: return
        val all = store.all()
        if (all.isEmpty()) return
        sendToAgent(AgentPrompts.notes(all)) {
            all.forEach(store::remove)
            noteChanged()
        }
    }

    private fun askCommit() {
        val choices = arrayOf(getString(R.string.git_commit_only), getString(R.string.git_commit_push))
        AlertDialog.Builder(this)
            .setTitle(R.string.git_commit_title)
            .setItems(choices) { _, which -> sendToAgent(AgentPrompts.commit(push = which == 1)) {} }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Types [message] into a live AI session of this project and submits it: the only one, or the one picked when
     * there are several. No AI session running there: says so.
     */
    private fun sendToAgent(message: String, sent: () -> Unit) {
        val api = (application as PkshellApp).api() ?: return
        val folder = root.ifBlank { dir }
        lifecycleScope.launch {
            val targets = try {
                AgentPrompts.targets(api.sessions(), folder)
            } catch (e: IOException) {
                return@launch toast(ErrorText.of(this@GitChangesActivity, R.string.git_send_failed, e))
            } catch (e: org.json.JSONException) {
                return@launch toast(ErrorText.of(this@GitChangesActivity, R.string.git_send_failed, e))
            }
            if (isFinishing) return@launch
            when (targets.size) {
                0 -> AlertDialog.Builder(this@GitChangesActivity)
                    .setMessage(R.string.git_no_agent)
                    .setPositiveButton(R.string.confirm, null)
                    .show()
                1 -> deliver(targets[0], message, sent)
                else -> AlertDialog.Builder(this@GitChangesActivity)
                    .setTitle(R.string.git_pick_session)
                    .setItems(targets.map(::targetLabel).toTypedArray()) { _, which -> deliver(targets[which], message, sent) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
    }

    /** Several AI sessions in one folder share its name: the conversation's title tells them apart. */
    private fun targetLabel(s: SessionInfo): String {
        val label = sessionPickLabel(this, s, null)
        val title = s.title.trim()
        return if (title.isEmpty() || title == s.displayTitle) label else "$label\n$title"
    }

    private fun deliver(s: SessionInfo, message: String, sent: () -> Unit) {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            try {
                api.sendInput(s.id, AgentPrompts.inputText(message), enter = true)
                sent()
                toast(
                    if (AgentPrompts.fits(message)) getString(R.string.git_sent, s.displayTitle)
                    else getString(R.string.git_send_cut, com.neststudio.pocketshell.core.ShareTargets.MAX_TEXT),
                )
            } catch (e: ApiException) {
                toast(ErrorText.of(this@GitChangesActivity, R.string.git_send_failed, e))
            } catch (e: IOException) {
                val pcId = (application as PkshellApp).pairing()?.id
                // The PC could not be reached at all: the notes wait in the queue and go once it can (same session only).
                if (pcId != null && com.neststudio.pocketshell.core.OutboxRules.undelivered(e)) {
                    com.neststudio.pocketshell.data.OutboxStore.enqueue(this@GitChangesActivity, pcId, s, AgentPrompts.inputText(message), true, "notes")
                    sent()
                    toast(getString(R.string.outbox_queued))
                } else {
                    toast(ErrorText.of(this@GitChangesActivity, R.string.git_send_failed, e))
                }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /**
     * Added lines green, removed red (with a faint background), hunk headers blue, git's own lines dim; lines with a
     * pending note get the accent background.
     */
    private fun colour(path: String): CharSequence {
        val store = notes()
        val add = ContextCompat.getColor(this, R.color.diff_add)
        val del = ContextCompat.getColor(this, R.color.diff_del)
        val addBg = ContextCompat.getColor(this, R.color.diff_add_bg)
        val delBg = ContextCompat.getColor(this, R.color.diff_del_bg)
        val hunk = ContextCompat.getColor(this, R.color.accent)
        val meta = ContextCompat.getColor(this, R.color.text_muted)
        val noted = ContextCompat.getColor(this, R.color.accent_container)
        val out = SpannableStringBuilder()
        for ((i, line) in diffLines.withIndex()) {
            val start = out.length
            out.append(line).append('\n')
            val end = out.length
            fun span(o: Any) = out.setSpan(o, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            when (DiffLines.kind(line)) {
                DiffLineKind.ADD -> { span(ForegroundColorSpan(add)); span(BackgroundColorSpan(addBg)) }
                DiffLineKind.DEL -> { span(ForegroundColorSpan(del)); span(BackgroundColorSpan(delBg)) }
                DiffLineKind.HUNK -> span(ForegroundColorSpan(hunk))
                DiffLineKind.META -> span(ForegroundColorSpan(meta))
                DiffLineKind.CONTEXT -> {}
            }
            val pos = positions.getOrNull(i)
            if (pos != null && store?.get(path, pos) != null) span(BackgroundColorSpan(noted))
        }
        return out
    }

    private class FileAdapter(private val onClick: (GitFile) -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var files: List<GitFile> = emptyList()

        @Suppress("NotifyDataSetChanged")
        fun submit(list: List<GitFile>) {
            files = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = files.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_git_file, parent, false)) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val f = files[position]
            val v = holder.itemView
            val ctx = v.context
            val status = v.findViewById<TextView>(R.id.status)
            status.text = if (f.isUntracked) "N" else f.status
            status.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when (f.status) {
                        "?", "A" -> R.color.diff_add
                        "D" -> R.color.diff_del
                        "U" -> R.color.attention
                        else -> R.color.accent
                    },
                ),
            )
            v.findViewById<TextView>(R.id.name).text = f.name
            val folder = buildList {
                if (f.folder.isNotEmpty()) add(f.folder)
                f.from?.let { add(ctx.getString(R.string.git_renamed_from, it)) }
                if (f.staged) add(ctx.getString(R.string.git_staged))
            }.joinToString(" · ")
            v.findViewById<TextView>(R.id.folder).apply {
                text = folder
                visibility = if (folder.isEmpty()) View.GONE else View.VISIBLE
            }
            val counts = v.findViewById<TextView>(R.id.counts)
            val sb = SpannableStringBuilder()
            f.added?.let { sb.append("+$it", ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.diff_add)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            f.removed?.let {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append("−$it", ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.diff_del)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            counts.text = sb
            v.setOnClickListener { onClick(f) }
        }
    }

    companion object {
        private const val EXTRA_DIR = "dir"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_FILE = "file"
        private const val EXTRA_UNTRACKED = "untracked"
        private const val MENU_REFRESH = 1
        private var tipShown = false

        /** The changes of the repository [dir] is in; [title] (the session's name) goes under the screen title. */
        fun intent(context: Context, dir: String, title: String): Intent =
            Intent(context, GitChangesActivity::class.java).putExtra(EXTRA_DIR, dir).putExtra(EXTRA_TITLE, title)
    }
}
