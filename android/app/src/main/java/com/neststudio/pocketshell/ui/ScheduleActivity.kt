package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.ScheduleEntry
import com.neststudio.pocketshell.core.ScheduleFormat
import com.neststudio.pocketshell.core.ScheduleRun
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/** 예약 작업 (DESIGN §15): the PC's scheduled AI runs, with next run, last result, an on/off switch, run now and history. */
class ScheduleActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as PkshellApp
        // From a "scheduled task finished" notification: that PC.
        intent.getStringExtra(EXTRA_PC_ID)?.let { id -> if (app.store.get(id) != null) app.select(id) }
        val client = app.api()
        if (client == null || app.pairing()?.share != null) { // guests: the PC refuses them anyway
            finish()
            return
        }
        api = client
        val toolbar = MaterialToolbar(this).apply {
            setTitle(R.string.schedules_title)
            subtitle = app.pairing()?.displayName
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { finish() }
            menu.add(0, MENU_ADD, 0, R.string.schedule_add).setIcon(R.drawable.ic_add)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, MENU_REFRESH, 1, R.string.refresh)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_ADD -> startActivity(ScheduleEditActivity.intent(this@ScheduleActivity, null))
                    MENU_REFRESH -> refresh()
                }
                true
            }
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(ScrollView(this@ScheduleActivity).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        root.applySystemInsets(includeIme = false)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            try {
                show(api.schedules())
            } catch (e: ApiException) {
                message(if (e.code == 404) getString(R.string.schedules_host_old) else getString(R.string.schedules_load_failed, e.message.orEmpty()))
            } catch (e: IOException) {
                message(getString(R.string.schedules_load_failed, e.message.orEmpty()))
            } catch (e: JSONException) {
                message(getString(R.string.schedules_load_failed, e.message.orEmpty()))
            }
        }
    }

    private val pad get() = (resources.displayMetrics.density * 16).toInt()

    private fun message(text: String) {
        list.removeAllViews()
        list.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setLineSpacing(0f, 1.2f)
            setTextColor(ContextCompat.getColor(this@ScheduleActivity, R.color.text_secondary))
            setPadding(pad, pad, pad, pad)
        })
    }

    private fun show(entries: List<ScheduleEntry>) {
        if (entries.isEmpty()) {
            message(getString(R.string.schedules_empty))
            return
        }
        list.removeAllViews()
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        for (e in entries) {
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = e.name
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                })
                val lines = listOfNotNull(
                    "${ScheduleFormat.rule(e)} · ${e.agent} · ${PcPath.name(e.folder)}",
                    if (e.running) getString(R.string.schedule_running) else ScheduleFormat.next(e, today),
                    ScheduleFormat.last(e.last, zone),
                )
                addView(TextView(context).apply {
                    text = lines.joinToString("\n")
                    textSize = 13f
                    setLineSpacing(0f, 1.15f)
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                })
            }
            val toggle = MaterialSwitch(this).apply {
                isChecked = e.enabled
                contentDescription = getString(R.string.schedule_enabled)
                setOnCheckedChangeListener { v, on -> if (on != e.enabled) setEnabled(e, on) { v.isChecked = e.enabled } }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(pad, pad * 3 / 4, pad, pad * 3 / 4)
                isClickable = true
                isFocusable = true
                val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                background = ta.getDrawable(0)
                ta.recycle()
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(toggle)
                setOnClickListener { actions(e) }
            }
            list.addView(row)
        }
    }

    private fun setEnabled(e: ScheduleEntry, on: Boolean, revert: () -> Unit) {
        lifecycleScope.launch {
            try {
                api.saveSchedule(e.copy(enabled = on))
            } catch (ex: IOException) {
                revert()
                failed(ex)
            } catch (ex: JSONException) {
                revert()
                failed(ex)
            }
            refresh()
        }
    }

    private fun actions(e: ScheduleEntry) {
        val items = arrayOf(getString(R.string.schedule_run_now), getString(R.string.schedule_history), getString(R.string.schedule_edit), getString(R.string.schedule_delete))
        AlertDialog.Builder(this)
            .setTitle(e.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runNow(e)
                    1 -> history(e)
                    2 -> startActivity(ScheduleEditActivity.intent(this, e))
                    else -> AlertDialog.Builder(this)
                        .setMessage(getString(R.string.schedule_delete_confirm, e.name))
                        .setPositiveButton(R.string.schedule_delete) { _, _ -> delete(e) }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runNow(e: ScheduleEntry) {
        lifecycleScope.launch {
            try {
                api.runSchedule(e.id)
                Toast.makeText(this@ScheduleActivity, R.string.schedule_started, Toast.LENGTH_LONG).show()
            } catch (ex: IOException) {
                failed(ex)
            }
            refresh()
        }
    }

    private fun delete(e: ScheduleEntry) {
        lifecycleScope.launch {
            try {
                api.deleteSchedule(e.id)
            } catch (ex: IOException) {
                failed(ex)
            }
            refresh()
        }
    }

    private fun history(e: ScheduleEntry) {
        lifecycleScope.launch {
            val runs = try {
                api.scheduleRuns(e.id)
            } catch (ex: IOException) {
                failed(ex)
                return@launch
            } catch (ex: JSONException) {
                failed(ex)
                return@launch
            }
            if (isFinishing) return@launch
            if (runs.isEmpty()) {
                Toast.makeText(this@ScheduleActivity, R.string.schedule_history_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val zone = ZoneId.systemDefault()
            val labels = runs.map { r -> runLabel(r, zone) }.toTypedArray()
            AlertDialog.Builder(this@ScheduleActivity)
                .setTitle(getString(R.string.schedule_history) + " · " + e.name)
                .setItems(labels) { _, which -> showLog(e, runs[which]) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun runLabel(r: ScheduleRun, zone: ZoneId): String {
        val exit = r.exitCode?.let { " (exit $it)" }.orEmpty()
        val first = r.summary?.lineSequence()?.firstOrNull()?.take(80)?.let { "\n$it" }.orEmpty()
        return "${ScheduleFormat.time(r.start, zone)} · ${ScheduleFormat.status(r.status)}$exit$first"
    }

    private fun showLog(e: ScheduleEntry, r: ScheduleRun) {
        lifecycleScope.launch {
            try {
                val text = api.scheduleLog(e.id, r.id)
                // Very long logs: the end is what matters (the result is printed last).
                val shown = if (text.length > LOG_MAX_CHARS) "…\n" + text.takeLast(LOG_MAX_CHARS) else text
                startActivity(TerminalTextActivity.intent(this@ScheduleActivity, getString(R.string.schedule_log) + " · " + e.name, shown, search = false, folder = e.folder))
            } catch (ex: IOException) {
                Toast.makeText(this@ScheduleActivity, getString(R.string.schedule_log_failed, ex.message.orEmpty()), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun failed(e: Exception) {
        if (isFinishing) return
        AlertDialog.Builder(this).setMessage(getString(R.string.schedule_failed, e.message.orEmpty())).setPositiveButton(R.string.confirm, null).show()
    }

    companion object {
        private const val MENU_ADD = 1
        private const val MENU_REFRESH = 2
        private const val LOG_MAX_CHARS = 200_000
        const val EXTRA_PC_ID = "pcId"

        fun intent(context: Context): Intent = Intent(context, ScheduleActivity::class.java)
    }
}
