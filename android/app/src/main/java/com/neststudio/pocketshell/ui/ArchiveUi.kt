package com.neststudio.pocketshell.ui

import android.app.NotificationManager
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ArchiveJob
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.notify.AgentWatchService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/**
 * The PC's compressions and extractions in the file browser: a row for each running one (progress, 취소) and, once, how
 * each ended. The jobs belong to the PC: leaving the screen stops only the asking; [resume] picks up what ended meanwhile.
 */
class ArchiveJobsBar(
    private val activity: AppCompatActivity,
    private val api: ApiClient,
    private val pcId: String,
    private val box: LinearLayout,
    /** A job is over: the folder it wrote to. */
    private val changed: (String) -> Unit,
) {
    private var poll: Job? = null

    fun resume() {
        visiblePc = pcId
        watch()
    }

    fun pause() {
        visiblePc = null
        poll?.cancel()
    }

    /** Asks the PC until no job is left. */
    fun watch() {
        poll?.cancel()
        poll = activity.lifecycleScope.launch {
            while (true) {
                val jobs = try {
                    api.archiveJobs()
                } catch (e: ApiException) {
                    return@launch render(emptyList()) // an older PC, or no longer paired
                } catch (e: IOException) {
                    null // the network is away for a moment; the PC goes on
                } catch (e: JSONException) {
                    return@launch
                }
                if (jobs != null) {
                    val (over, active) = jobs.partition { it.isOver }
                    render(active)
                    over.forEach { ended(it) }
                    if (active.isEmpty()) return@launch
                }
                delay(if (jobs == null) RETRY_MS else TICK_MS)
            }
        }
    }

    private fun render(jobs: List<ArchiveJob>) {
        val shown = jobs.take(MAX_ROWS)
        while (box.childCount > shown.size) box.removeViewAt(box.childCount - 1)
        while (box.childCount < shown.size) activity.layoutInflater.inflate(R.layout.item_archive_job, box, true)
        shown.forEachIndexed { i, j -> bind(box.getChildAt(i), j, if (i == shown.lastIndex) jobs.size - shown.size else 0) }
        box.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun bind(row: View, j: ArchiveJob, others: Int) {
        row.findViewById<TextView>(R.id.jobName).text = activity.getString(if (j.compress) R.string.arc_job_compress else R.string.arc_job_extract, j.name)
        val permille = j.permille
        row.findViewById<TextView>(R.id.jobPercent).text = if (permille != null) "${permille / 10}%" else ""
        row.findViewById<LinearProgressIndicator>(R.id.jobProgress).apply {
            if (isIndeterminate != (permille == null)) {
                visibility = View.INVISIBLE // the indicator only changes its kind while hidden
                isIndeterminate = permille == null
                visibility = View.VISIBLE
            }
            if (permille != null) setProgressCompat(permille, true)
        }
        val detail = when {
            j.state == ArchiveJob.QUEUED -> activity.getString(R.string.arc_waiting)
            permille != null -> activity.getString(R.string.arc_progress, FilePreview.humanSize(j.done), FilePreview.humanSize(j.total)) +
                if (j.items > 0) " · " + activity.getString(R.string.arc_files, j.items) else ""
            j.phase == "finishing" -> activity.getString(R.string.arc_finishing)
            else -> activity.getString(R.string.arc_preparing)
        }
        row.findViewById<TextView>(R.id.jobDetail).text = if (others > 0) activity.getString(R.string.arc_more_jobs, detail, others) else detail
        row.findViewById<View>(R.id.jobCancel).setOnClickListener {
            it.isEnabled = false
            forget(j.id) // still running: stops it; the next answer says "cancelled"
        }
        if (row.tag != j.id) row.findViewById<View>(R.id.jobCancel).isEnabled = true
        row.tag = j.id
    }

    private fun forget(id: String) {
        activity.lifecycleScope.launch {
            try {
                api.removeArchiveJob(id)
            } catch (e: IOException) {
                activity.runOnUiThread { rows().firstOrNull { it.tag == id }?.findViewById<View>(R.id.jobCancel)?.isEnabled = true }
            }
        }
    }

    private fun rows() = (0 until box.childCount).map { box.getChildAt(it) }

    private val told = HashSet<String>()

    private fun ended(j: ArchiveJob) {
        forget(j.id)
        if (!told.add(j.id) || activity.isFinishing) return
        activity.getSystemService(NotificationManager::class.java)
            ?.cancel(AgentWatchService.notificationId(pcId, AgentWatchService.ARCHIVE_PREFIX + j.id))
        changed(j.dir)
        val what = activity.getString(if (j.compress) R.string.arc_compress else R.string.arc_extract)
        when {
            j.state == ArchiveJob.CANCELLED -> toast(activity.getString(R.string.arc_cancelled, what))
            j.state == ArchiveJob.FAILED -> dialog(activity.getString(R.string.arc_failed, what), "${j.name}\n\n${j.error.orEmpty()}")
            j.noteCount > 0 -> {
                val more = if (j.noteCount > NOTES_SHOWN) "\n" + activity.getString(R.string.arc_notes_more, j.noteCount - NOTES_SHOWN) else ""
                dialog(
                    activity.getString(R.string.arc_done_notes, what, j.noteCount),
                    activity.getString(R.string.arc_done, PcPath.name(j.result.orEmpty()), j.items) + "\n\n" + j.notes.take(NOTES_SHOWN).joinToString("\n") + more,
                )
            }
            else -> toast(what + " " + activity.getString(R.string.arc_done, PcPath.name(j.result.orEmpty()), j.items))
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun dialog(title: String, text: String) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }

    companion object {
        private const val TICK_MS = 600L
        private const val RETRY_MS = 3000L
        private const val MAX_ROWS = 3
        private const val NOTES_SHOWN = 30

        /** The PC whose jobs are on screen: their end needs no notification. */
        @Volatile var visiblePc: String? = null
            private set
    }
}

/** The two questions before a job: what to call an archive, where to extract one. */
object ArchiveDialogs {
    fun compress(activity: AppCompatActivity, name: String, formats: List<String>, start: (name: String, format: String) -> Unit) {
        val input = EditText(activity).apply {
            setText(name)
            hint = activity.getString(R.string.files_name_hint)
            isSingleLine = true
            selectAll()
        }
        val group = RadioGroup(activity).apply { orientation = RadioGroup.HORIZONTAL }
        formats.forEachIndexed { i, f -> group.addView(RadioButton(activity).apply { id = i + 1; text = f.uppercase(); textSize = 15f; setPadding(paddingLeft, 0, dp(activity, 16), 0) }) }
        group.check(1)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.arc_compress)
            .setView(form(activity, input, group))
            .setPositiveButton(R.string.arc_compress) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) start(text, formats[(group.checkedRadioButtonId - 1).coerceIn(formats.indices)])
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    /** [start] gets null for a new folder in [dest], else "rename" | "skip" | "overwrite" for files that are already there. */
    fun extract(activity: AppCompatActivity, dest: String, pickFolder: () -> Unit, start: (conflict: String?) -> Unit): AlertDialog {
        val where = TextView(activity).apply {
            text = activity.getString(R.string.arc_where, dest)
            textSize = 15f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        val newFolder = CheckBox(activity).apply { setText(R.string.arc_new_folder); isChecked = true; textSize = 15f }
        val choices = listOf("rename" to R.string.arc_conflict_rename, "skip" to R.string.arc_conflict_skip, "overwrite" to R.string.arc_conflict_overwrite)
        val conflict = RadioGroup(activity).apply { visibility = View.GONE }
        conflict.addView(TextView(activity).apply { setText(R.string.arc_conflict); textSize = 13f; setTextColor(ContextCompat.getColor(activity, R.color.text_muted)) })
        choices.forEachIndexed { i, (_, label) -> conflict.addView(RadioButton(activity).apply { id = i + 1; setText(label); textSize = 15f }) }
        conflict.check(1)
        newFolder.setOnCheckedChangeListener { _, on -> conflict.visibility = if (on) View.GONE else View.VISIBLE }
        return AlertDialog.Builder(activity)
            .setTitle(R.string.arc_extract)
            .setView(android.widget.ScrollView(activity).apply { addView(form(activity, where, newFolder, conflict)) })
            .setPositiveButton(R.string.arc_extract) { _, _ -> start(if (newFolder.isChecked) null else choices[(conflict.checkedRadioButtonId - 1).coerceIn(choices.indices)].first) }
            .setNeutralButton(R.string.arc_other_folder) { _, _ -> pickFolder() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun form(activity: AppCompatActivity, vararg views: View) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(activity, 24), dp(activity, 8), dp(activity, 24), 0)
        for (v in views) addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 8) })
    }

    private fun dp(activity: AppCompatActivity, n: Int) = (activity.resources.displayMetrics.density * n).toInt()
}
