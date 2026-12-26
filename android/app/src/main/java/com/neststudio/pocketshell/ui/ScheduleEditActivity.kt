package com.neststudio.pocketshell.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ScheduleEntry
import com.neststudio.pocketshell.core.ScheduleFormat
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** Create / edit form of a scheduled task: name, PC folder (picked in the PC browser), AI, prompt, schedule. */
class ScheduleEditActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var original: ScheduleEntry
    private lateinit var name: EditText
    private lateinit var folder: TextView
    private lateinit var agents: RadioGroup
    private lateinit var prompt: EditText
    private lateinit var kinds: RadioGroup
    private lateinit var dateButton: Button
    private lateinit var timeButton: Button
    private lateinit var timeout: EditText
    private lateinit var enabled: MaterialSwitch
    private var folderPath = ""
    private var date: LocalDate = LocalDate.now()
    private var time: LocalTime = LocalTime.of(9, 0)
    private var saving = false
    /** The form as it opened (leaving without a change asks nothing). */
    private var baseline: ScheduleEntry? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(FileBrowserActivity.RESULT_PATH)
        if (r.resultCode == RESULT_OK && !path.isNullOrBlank()) {
            folderPath = path
            folder.text = path
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as PkshellApp
        val client = app.api()
        if (client == null || app.pairing()?.share != null) {
            finish()
            return
        }
        api = client
        original = intent.getStringExtra(EXTRA_ENTRY)?.let {
            try { ScheduleEntry.parse(JSONObject(it)) } catch (e: JSONException) { null }
        } ?: ScheduleEntry()

        val toolbar = MaterialToolbar(this).apply {
            setTitle(if (original.id.isEmpty()) R.string.schedule_add else R.string.schedule_edit)
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
            menu.add(0, MENU_SAVE, 0, R.string.save).setIcon(R.drawable.ic_check)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { if (it.itemId == MENU_SAVE) save(); true }
        }
        val pad = (resources.displayMetrics.density * 16).toInt()
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad)
        }
        fun label(res: Int) = form.addView(TextView(this).apply {
            setText(res)
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@ScheduleEditActivity, R.color.text_secondary))
            setPadding(0, pad, 0, pad / 4)
        })
        fun radio(group: RadioGroup, id: Int, text: String) = group.addView(RadioButton(this).apply { this.id = id; this.text = text })

        label(R.string.schedule_name)
        name = EditText(this).apply { setSingleLine(); setText(original.name) }
        form.addView(name)

        label(R.string.schedule_folder)
        folderPath = original.folder
        folder = TextView(this).apply {
            text = folderPath.ifEmpty { getString(R.string.schedule_need_folder) }
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@ScheduleEditActivity, R.color.text_primary))
        }
        form.addView(folder)
        form.addView(Button(this).apply {
            setText(R.string.schedule_folder_pick)
            setOnClickListener {
                pickFolder.launch(FileBrowserActivity.pickFolderIntent(this@ScheduleEditActivity, app.pairing()?.displayName.orEmpty()))
            }
        })

        label(R.string.schedule_agent)
        agents = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        radio(agents, ID_CLAUDE, "Claude")
        radio(agents, ID_CODEX, "Codex")
        agents.check(if (original.agent == "codex") ID_CODEX else ID_CLAUDE)
        form.addView(agents)

        label(R.string.schedule_prompt)
        prompt = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 4
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setText(original.prompt)
        }
        form.addView(prompt)

        kinds = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        radio(kinds, ID_DAILY, getString(R.string.schedule_kind_daily))
        radio(kinds, ID_WEEKDAYS, getString(R.string.schedule_kind_weekdays))
        radio(kinds, ID_ONCE, getString(R.string.schedule_kind_once))
        kinds.check(when (original.kind) {
            ScheduleEntry.KIND_ONCE -> ID_ONCE
            ScheduleEntry.KIND_WEEKDAYS -> ID_WEEKDAYS
            else -> ID_DAILY
        })
        form.addView(kinds)
        ScheduleFormat.parseAt(original.at)?.let { date = it.toLocalDate(); time = it.toLocalTime() }
        original.time?.let { ScheduleFormat.parseTime(it) }?.let { time = LocalTime.parse(it) }
        if (original.id.isEmpty()) date = LocalDate.now()
        dateButton = Button(this).apply {
            setOnClickListener {
                DatePickerDialog(this@ScheduleEditActivity, { _, y, m, d -> date = LocalDate.of(y, m + 1, d); updateButtons() },
                    date.year, date.monthValue - 1, date.dayOfMonth).show()
            }
        }
        timeButton = Button(this).apply {
            setOnClickListener {
                TimePickerDialog(this@ScheduleEditActivity, { _, h, m -> time = LocalTime.of(h, m); updateButtons() },
                    time.hour, time.minute, true).show()
            }
        }
        form.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(dateButton)
            addView(timeButton)
        })
        kinds.setOnCheckedChangeListener { _, _ -> updateButtons() }

        label(R.string.schedule_timeout)
        timeout = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setText(original.timeoutMinutes.toString())
        }
        form.addView(timeout)

        enabled = MaterialSwitch(this).apply {
            setText(R.string.schedule_enabled)
            isChecked = original.enabled
        }
        form.addView(enabled)

        form.addView(TextView(this).apply {
            setText(R.string.schedule_permission_note)
            textSize = 12f
            setLineSpacing(0f, 1.15f)
            setTextColor(ContextCompat.getColor(this@ScheduleEditActivity, R.color.text_muted))
            setPadding(0, pad, 0, 0)
        })
        updateButtons()
        baseline = build()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(ScrollView(this@ScheduleEditActivity).apply { addView(form) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        root.applySystemInsets(includeIme = true)

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (build() == baseline) finish()
                else AlertDialog.Builder(this@ScheduleEditActivity)
                    .setTitle(R.string.edit_unsaved_title)
                    .setPositiveButton(R.string.save) { _, _ -> save() }
                    .setNegativeButton(R.string.edit_discard) { _, _ -> finish() }
                    .setNeutralButton(R.string.cancel, null)
                    .show()
            }
        })
    }

    private fun kind() = when (kinds.checkedRadioButtonId) {
        ID_ONCE -> ScheduleEntry.KIND_ONCE
        ID_WEEKDAYS -> ScheduleEntry.KIND_WEEKDAYS
        else -> ScheduleEntry.KIND_DAILY
    }

    private fun updateButtons() {
        val once = kind() == ScheduleEntry.KIND_ONCE
        dateButton.visibility = if (once) android.view.View.VISIBLE else android.view.View.GONE
        dateButton.text = getString(R.string.schedule_date) + " " + date
        timeButton.text = getString(R.string.schedule_time) + " " + String.format(java.util.Locale.ROOT, "%02d:%02d", time.hour, time.minute)
    }

    /** The entry as the form says now. */
    private fun build(): ScheduleEntry {
        val k = kind()
        val hm = String.format(java.util.Locale.ROOT, "%02d:%02d", time.hour, time.minute)
        return original.copy(
            name = name.text.toString().trim(),
            folder = folderPath,
            agent = if (agents.checkedRadioButtonId == ID_CODEX) "codex" else "claude",
            prompt = prompt.text.toString(),
            kind = k,
            at = if (k == ScheduleEntry.KIND_ONCE) ScheduleFormat.formatAt(LocalDateTime.of(date, time)) else null,
            time = if (k == ScheduleEntry.KIND_ONCE) null else hm,
            enabled = enabled.isChecked,
            timeoutMinutes = timeout.text.toString().trim().toIntOrNull() ?: -1,
            next = null, running = false, last = null,
        )
    }

    private fun save() {
        if (saving) return
        val e = build()
        val problem = when {
            e.name.isEmpty() -> R.string.schedule_need_name
            e.folder.isEmpty() -> R.string.schedule_need_folder
            e.prompt.isBlank() -> R.string.schedule_need_prompt
            e.timeoutMinutes !in 1..240 -> R.string.schedule_bad_timeout
            else -> 0
        }
        if (problem != 0) {
            AlertDialog.Builder(this).setMessage(problem).setPositiveButton(R.string.confirm, null).show()
            return
        }
        saving = true
        lifecycleScope.launch {
            try {
                api.saveSchedule(e)
                setResult(RESULT_OK)
                finish()
            } catch (ex: IOException) {
                AlertDialog.Builder(this@ScheduleEditActivity).setMessage(getString(R.string.schedule_failed, ex.message.orEmpty()))
                    .setPositiveButton(R.string.confirm, null).show()
            } catch (ex: JSONException) {
                AlertDialog.Builder(this@ScheduleEditActivity).setMessage(getString(R.string.schedule_failed, ex.message.orEmpty()))
                    .setPositiveButton(R.string.confirm, null).show()
            } finally {
                saving = false
            }
        }
    }

    companion object {
        private const val EXTRA_ENTRY = "entry"
        private const val MENU_SAVE = 1
        private const val ID_CLAUDE = 101
        private const val ID_CODEX = 102
        private const val ID_DAILY = 201
        private const val ID_WEEKDAYS = 202
        private const val ID_ONCE = 203

        /** [entry] null = a new task. */
        fun intent(context: Context, entry: ScheduleEntry?): Intent {
            val i = Intent(context, ScheduleEditActivity::class.java)
            if (entry != null) i.putExtra(EXTRA_ENTRY, entry.toJson().put("id", entry.id).toString())
            return i
        }
    }
}
