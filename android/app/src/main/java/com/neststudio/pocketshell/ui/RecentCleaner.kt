package com.neststudio.pocketshell.ui

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.size
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.snackbar.Snackbar
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.RecentCheckItem
import com.neststudio.pocketshell.core.RecentClean
import com.neststudio.pocketshell.core.RecentCleanResult
import com.neststudio.pocketshell.core.RecentFolder
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.core.SessionSections
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/**
 * 최근 정리 on the session list: selecting rows (the toolbar works as in the file browser), the confirmation, 실행 취소.
 * Everything is decided by the PC; this only shows it.
 */
class RecentCleaner(
    private val activity: AppCompatActivity,
    private val toolbar: MaterialToolbar,
    private val fab: View,
    private val api: () -> ApiClient?,
    /** Rows look different (mode, marks): redraw. */
    private val redraw: () -> Unit,
    private val reload: () -> Unit,
    private val busy: (Boolean) -> Unit,
) {
    /** The host can clean; until the list says so nothing is offered. */
    var supported = false
        private set
    var selecting = false
        private set
    /** The row swiped open. */
    var openId: String? = null

    private val selected = linkedSetOf<String>()
    private var blocked: Set<String> = emptySet()
    private var rows: List<SessionInfo> = emptyList()
    private var running = false
    private var baseTitle: CharSequence? = null
    private var hiddenItems: List<MenuItem> = emptyList()

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = stop()
    }

    init {
        activity.onBackPressedDispatcher.addCallback(activity, back)
        toolbar.menu.add(GROUP, MENU_SELECT_ALL, 0, R.string.files_select_all).setIcon(R.drawable.ic_checklist)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(GROUP, MENU_CLEAN, 1, R.string.recent_clean).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.setGroupVisible(GROUP, false)
    }

    fun isSelected(s: SessionInfo) = s.id in selected
    fun isBlocked(s: SessionInfo) = s.id in blocked

    /** A new list: marks of rows that are gone (or running by now) go too. */
    fun update(sections: SessionSections, supported: Boolean) {
        this.supported = supported
        rows = sections.recent
        blocked = RecentClean.blocked(sections)
        val free = rows.map { it.id }.toSet() - blocked
        if (openId !in free) openId = null
        if (!selecting) return
        selected.retainAll(free)
        if (!supported || rows.isEmpty()) stop() else showMode()
    }

    fun start(first: SessionInfo? = null) {
        if (!supported) return
        selecting = true
        openId = null
        if (first != null && !isBlocked(first)) selected.add(first.id)
        showMode()
        redraw()
    }

    fun toggle(s: SessionInfo) {
        if (isBlocked(s)) return toast(R.string.recent_clean_running)
        if (!selected.remove(s.id)) selected.add(s.id)
        showMode()
        redraw()
    }

    fun stop() {
        if (!selecting) return
        selecting = false
        selected.clear()
        showMode()
        redraw()
    }

    /** True when the item belongs to the selection toolbar. */
    fun onMenuItem(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_SELECT_ALL -> {
                val all = rows.map { it.id }.filterNot { it in blocked }
                if (selected.size == all.size) selected.clear() else selected.addAll(all)
                showMode()
                redraw()
            }
            MENU_CLEAN -> {
                val picked = rows.filter { it.id in selected }
                when (picked.size) {
                    0 -> toast(R.string.recent_clean_pick)
                    1 -> cleanOne(picked[0])
                    else -> cleanMany(picked.map { it.id })
                }
            }
            else -> return false
        }
        return true
    }

    /** True while selecting: the ✕ ends that instead of leaving the screen. */
    fun onNavigation(): Boolean = selecting.also { if (it) stop() }

    fun save(out: Bundle) {
        if (selecting) out.putStringArrayList(STATE, ArrayList(selected))
    }

    fun restore(state: Bundle?) {
        selected.addAll(state?.getStringArrayList(STATE) ?: return)
        selecting = true
        showMode()
    }

    private fun showMode() {
        val menu = toolbar.menu
        if (selecting && !back.isEnabled) {
            baseTitle = toolbar.title
            hiddenItems = (0 until menu.size).map(menu::getItem).filter { it.isVisible && it.groupId != GROUP }
            hiddenItems.forEach { it.isVisible = false }
            menu.setGroupVisible(GROUP, true)
            toolbar.setNavigationIcon(R.drawable.ic_close)
            toolbar.setNavigationContentDescription(R.string.files_select_done)
            fab.visibility = View.GONE
        } else if (!selecting && back.isEnabled) {
            menu.setGroupVisible(GROUP, false)
            hiddenItems.forEach { it.isVisible = true }
            toolbar.title = baseTitle
            toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
            toolbar.setNavigationContentDescription(R.string.pcs_back)
            fab.visibility = View.VISIBLE
        }
        back.isEnabled = selecting
        if (selecting) toolbar.title = activity.getString(R.string.files_selected, selected.size)
    }

    // ---- one row

    /**
     * Trash button, menu, or a selection of one: off the list, and only when ticked the folder too. The box fills in
     * once the PC has looked at the folder; 정리 works right away without it.
     */
    fun cleanOne(s: SessionInfo) {
        if (isBlocked(s)) return toast(R.string.recent_clean_running)
        val box = Box()
        box.text(activity.getString(R.string.recent_clean_message), top = 0)
        var folder: RecentFolder? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.recent_clean_title, "'${s.displayTitle}'"))
            .setView(box.scroll)
            .setPositiveButton(R.string.recent_clean) { _, _ ->
                val f = folder
                if (f != null) deleteFolder(f) else call(R.string.err_recent_clean) { clean(it, listOf(s.id), emptyList()) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        if (s.cwd.isBlank()) return
        look(s.cwd, dialog, box) { f ->
            if (f.reason != null) box.text(activity.getString(R.string.recent_folder_stays, f.reason))
            else {
                box.check(activity.getString(R.string.recent_clean_folder)) { on -> folder = if (on) f else null }
                details(box, f, start = 32)
                box.text(conversationsOf(f), 13f, top = 2, start = 32)
            }
        }
    }

    // ---- 세션과 폴더 삭제

    /** Any project folder; the PC says whether it may go and what is in it before the button works. */
    fun confirmDeleteFolder(s: SessionInfo) {
        val box = Box()
        var folder: RecentFolder? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.delete_folder_action) // the path is below: a long name would push the question out of the title
            .setView(box.scroll)
            .setPositiveButton(R.string.delete_folder_action) { _, _ -> folder?.let(::deleteFolder) }
            .setNegativeButton(R.string.cancel, null)
            .show()
        val delete = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        delete.isEnabled = false
        look(s.cwd, dialog, box) { f ->
            if (f.reason != null) {
                box.text(f.path, top = 0)
                box.text(activity.getString(R.string.delete_folder_refused, f.reason), color = R.color.text_primary)
                delete.visibility = View.GONE
                return@look
            }
            details(box, f, start = 0)
            box.text(activity.getString(R.string.delete_folder_what), top = 12)
            box.text(conversationsOf(f), top = 2)
            folder = f
            delete.isEnabled = true
        }
    }

    /** Asks the PC about the folder and hands the answer to [show] while [dialog] is still open. */
    private fun look(cwd: String, dialog: AlertDialog, box: Box, show: (RecentFolder) -> Unit) {
        val client = api() ?: return
        val wait = box.text(activity.getString(R.string.recent_folder_checking), 13f, R.color.text_muted)
        val job = activity.lifecycleScope.launch {
            val answer = try {
                Result.success(client.checkFolder(cwd))
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: JSONException) {
                Result.failure(e)
            }
            box.view.removeView(wait)
            answer.onSuccess(show).onFailure { box.text(activity.getString(R.string.recent_folder_unknown, it.message.orEmpty())) }
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    private fun deleteFolder(f: RecentFolder) = call(R.string.err_delete_folder) { api ->
        try {
            api.deleteFolder(f.path)
        } finally {
            reload()
        }
        openId = null
        stop()
        Snackbar.make(activity.findViewById(R.id.root), R.string.folder_deleted, Snackbar.LENGTH_LONG).setAnchorView(fab).show()
    }

    // ---- several rows

    private fun cleanMany(ids: List<String>) = call(R.string.err_recent_clean) { confirm(it.checkRecents(ids)) }

    private suspend fun clean(api: ApiClient, ids: List<String>, recycle: List<RecentCheckItem>) {
        val result = try {
            api.cleanRecents(ids, recycle)
        } finally {
            reload() // also after a lost answer: the PC may have done it
        }
        openId = null
        stop()
        report(result)
    }

    /** Only the list, except folders PocketShell made itself: those can be ticked one by one. */
    private fun confirm(items: List<RecentCheckItem>) {
        if (activity.isFinishing) return
        val ok = items.filter { it.reason == null }
        val left = items.filter { it.reason != null }.map { it.name to it.reason.orEmpty() }
        val kept = ok.mapNotNull { i -> i.folder?.reason?.let { i.name to it } }
        if (ok.isEmpty()) return info(R.string.recent_clean_none, lines(left))

        val box = Box()
        box.text(activity.getString(R.string.recent_clean_message), top = 0)
        if (left.isNotEmpty()) box.text(activity.getString(R.string.recent_clean_left, left.size) + "\n" + lines(left))
        if (kept.isNotEmpty()) box.text(activity.getString(R.string.recent_clean_kept) + "\n" + lines(kept))
        val ticked = linkedSetOf<RecentCheckItem>()
        val summary = TextView(activity)
        fun sum() {
            summary.text = if (ticked.isEmpty()) activity.getString(R.string.recent_clean_sum_list, ok.size)
                else activity.getString(R.string.recent_clean_sum_both, ok.size - ticked.size, ticked.size)
        }
        for (i in ok) {
            val f = i.folder?.takeIf { it.reason == null } ?: continue
            box.check(activity.getString(R.string.recent_clean_folder_named, i.name)) { on ->
                if (on) ticked.add(i) else ticked.remove(i)
                sum()
            }
            details(box, f, start = 32)
        }
        sum()
        summary.textSize = 14f
        summary.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        summary.setPadding(0, box.dp(16), 0, 0)
        box.view.addView(summary)
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.recent_clean_title, activity.getString(R.string.recent_clean_n, ok.size)))
            .setView(box.scroll)
            .setPositiveButton(R.string.recent_clean) { _, _ ->
                call(R.string.err_recent_clean) { clean(it, ok.map { i -> i.id }, ticked.toList()) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---- dialog parts

    /** The scrolling body of a dialog. */
    private inner class Box {
        private val d = activity.resources.displayMetrics.density
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val scroll = NestedScrollView(activity).apply { addView(view) }

        fun dp(v: Int) = (v * d).toInt()

        fun text(s: CharSequence, size: Float = 14f, color: Int = R.color.text_secondary, top: Int = 8, start: Int = 0) =
            TextView(activity).apply {
                text = s
                textSize = size
                setTextColor(ContextCompat.getColor(activity, color))
                setPaddingRelative(dp(start), dp(top), 0, 0)
                view.addView(this)
            }

        /** Always starts unticked. */
        fun check(label: String, changed: (Boolean) -> Unit) = view.addView(
            CheckBox(activity).apply {
                text = label
                textSize = 15f
                minHeight = dp(48)
                setOnCheckedChangeListener { _, on -> changed(on) }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )
    }

    /** Path, file count and size, then what would be lost: work not pushed, or no git at all. */
    private fun details(box: Box, f: RecentFolder, start: Int) {
        val size = activity.getString(if (f.complete) R.string.recent_clean_size else R.string.recent_clean_size_least, f.files, FilePreview.humanSize(f.bytes))
        box.text(f.path + "\n" + size, 13f, top = 0, start = start)
        val lost = if (!f.repo) activity.getString(R.string.recent_clean_no_git) else listOfNotNull(
            f.uncommitted.takeIf { it > 0 }?.let { activity.getString(R.string.recent_clean_uncommitted, it) },
            f.unpushed.takeIf { it > 0 }?.let { activity.getString(R.string.recent_clean_unpushed, it) },
            f.stashes.takeIf { it > 0 }?.let { activity.getString(R.string.recent_clean_stashes, it) },
            if (f.gitUnknown) activity.getString(R.string.recent_clean_git_unknown) else null,
        ).joinToString(" · ")
        if (lost.isNotEmpty()) box.text(lost, 13f, R.color.attention, top = 2, start = start)
    }

    private fun conversationsOf(f: RecentFolder): String =
        if (f.conversations > 0) activity.getString(R.string.folder_conversations, f.conversations) else activity.getString(R.string.folder_no_conversations)

    private fun report(r: RecentCleanResult) {
        if (r.failed.isNotEmpty()) info(R.string.err_recent_clean, lines(r.failed))
        if (r.cleaned == 0) return
        val said = if (r.recycled == 0) activity.getString(R.string.recent_cleaned, r.cleaned)
            else activity.getString(R.string.recent_cleaned_folders, r.cleaned, r.recycled)
        Snackbar.make(activity.findViewById(R.id.root), said, UNDO_MS).setAnchorView(fab).apply {
            if (r.undo.isNotEmpty()) setAction(if (r.recycled == 0) R.string.undo else R.string.recent_undo_list) { undo(r) }
        }.show()
    }

    private fun undo(r: RecentCleanResult) = call(R.string.err_recent_undo) { api ->
        api.restoreRecents(r.undo)
        reload()
        Toast.makeText(activity, activity.getString(R.string.recent_restored, r.undoRows), Toast.LENGTH_SHORT).show()
    }

    private fun lines(items: List<Pair<String, String>>): String {
        val shown = items.take(MAX_LINES).joinToString("\n") { (name, why) -> if (name.isEmpty()) "· $why" else "· $name: $why" }
        return if (items.size > MAX_LINES) shown + "\n· " + activity.getString(R.string.host_update_more, items.size - MAX_LINES) else shown
    }

    private fun info(title: Int, text: String) {
        if (activity.isFinishing) return
        AlertDialog.Builder(activity).setTitle(title).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }

    private fun toast(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private fun call(failed: Int, block: suspend (ApiClient) -> Unit) {
        val client = api() ?: return
        if (running) return
        running = true
        busy(true)
        activity.lifecycleScope.launch {
            try {
                block(client)
            } catch (e: ApiException) {
                // The PC answered and said why: no generic hint.
                info(failed, if (e.code in intArrayOf(400, 409, 500)) activity.getString(failed) + ErrorText.cause(activity, e.message) else ErrorText.of(activity, failed, e))
            } catch (e: IOException) {
                info(failed, ErrorText.of(activity, failed, e))
            } catch (e: JSONException) {
                info(failed, ErrorText.of(activity, failed, e))
            } finally {
                running = false
                busy(false)
            }
        }
    }

    private companion object {
        const val GROUP = 91
        const val MENU_SELECT_ALL = 9101
        const val MENU_CLEAN = 9102
        const val UNDO_MS = 8000
        const val MAX_LINES = 8
        const val STATE = "recentSelected"
    }
}
