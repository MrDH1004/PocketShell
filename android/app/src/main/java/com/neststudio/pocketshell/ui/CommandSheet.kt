package com.neststudio.pocketshell.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AdminStatus
import com.neststudio.pocketshell.core.AdminTerminal
import com.neststudio.pocketshell.core.CommandHit
import com.neststudio.pocketshell.core.CommandText
import com.neststudio.pocketshell.core.Commands.Shell
import com.neststudio.pocketshell.core.PasteText
import com.neststudio.pocketshell.data.AdminKeys
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * A tapped command of an AI answer (0.2.242+): shown whole and editable, with what can be done with it below. The text
 * was written by others, so nothing runs from the tap, and what runs is what stands in the box.
 */
class CommandSheet(
    private val activity: AppCompatActivity,
    private val api: ApiClient?,
    private val pcId: String,
    /** May run things (the phone's own PC); else only copied. */
    private val runs: Boolean,
    private val adminFlow: AdminFlow,
) {
    interface Actions {
        fun runNew(command: String, shell: Shell)
        fun runAdmin(command: String, shell: Shell)
    }

    /** [look]: asks the PC for the answer's own text when [hit] is only put together. [openPath]: the path that was hit. */
    fun show(hit: CommandHit, actions: Actions, openPath: (() -> Unit)?, look: suspend () -> CommandHit?) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun color(id: Int) = ContextCompat.getColor(activity, id)
        val sheet = BottomSheetDialog(activity)
        var now = hit
        var shell = hit.shell
        var looking = !hit.exact && api != null
        var admin: Pair<Boolean, String> = false to activity.getString(R.string.command_admin_checking)

        val title = TextView(activity).apply {
            textSize = 16f
            setTextColor(color(R.color.text_primary))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(20), dp(16), dp(20), dp(2))
        }
        val note = TextView(activity).apply {
            textSize = 13f
            setTextColor(color(R.color.attention))
            setPadding(dp(20), 0, dp(20), 0)
        }
        val input = EditText(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setTextColor(color(R.color.text_primary))
            setBackgroundResource(R.drawable.shape_card)
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setHorizontallyScrolling(false) // all of it is to be seen, above the buttons
            contentDescription = activity.getString(R.string.command_edit)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            if (!runs) {
                keyListener = null
                setTextIsSelectable(true)
            }
        }
        val buttons = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        /** What stands in the box, or null after taking hidden characters out of it: to be looked at once more. */
        fun command(): String? {
            val text = input.text.toString()
            val clean = CommandText.clean(text)
            if (clean.removed > 0) {
                input.setText(clean.text)
                Toast.makeText(activity, R.string.command_cleaned, Toast.LENGTH_LONG).show()
                return null
            }
            return clean.text.takeIf { it.isNotBlank() }
        }

        fun renderTitle() {
            val lines = input.text.toString().trim('\n').count { it == '\n' } + 1
            title.text = if (lines > 1) activity.getString(R.string.command_title_lines, lines) else activity.getString(R.string.command_title)
        }

        fun render() {
            note.text = listOfNotNull(
                if (looking) activity.getString(R.string.command_looking) else if (!now.exact) activity.getString(R.string.command_unsure) else null,
                if (now.hidden > 0) activity.getString(R.string.command_hidden, now.hidden) else null,
            ).joinToString("\n")
            note.visibility = if (note.text.isEmpty()) View.GONE else View.VISIBLE
            buttons.removeAllViews()
            SettingsCards(activity, buttons).section("") {
                if (runs) {
                    lateinit var anchor: View
                    row(activity.getString(R.string.command_shell), shell.label) {
                        val menu = PopupMenu(activity, anchor, android.view.Gravity.END)
                        Shell.entries.forEachIndexed { i, s -> menu.menu.add(0, i, i, s.label) }
                        menu.setOnMenuItemClickListener { shell = Shell.entries[it.itemId]; render(); true }
                        menu.show()
                    }
                    anchor = buttons
                    val fits = shell.id in AdminTerminal.SHELLS
                    action(activity.getString(R.string.command_admin), if (fits) admin.second else activity.getString(R.string.command_admin_bash), admin.first && fits && !looking) {
                        command()?.let { sheet.dismiss(); actions.runAdmin(it, shell) }
                    }
                    action(activity.getString(R.string.command_new), activity.getString(R.string.command_new_sub, shell.label), !looking) {
                        command()?.let { sheet.dismiss(); actions.runNew(it, shell) }
                    }
                }
                action(activity.getString(R.string.link_copy), null) {
                    command()?.let {
                        activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("command", it))
                        Toast.makeText(activity, R.string.command_copied, Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                    }
                }
                if (openPath != null) action(activity.getString(R.string.command_open_path), null) { sheet.dismiss(); openPath() }
            }
        }

        input.setText(hit.text)
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = renderTitle()
        })
        renderTitle()
        render()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true // the box does not open the keyboard by itself
            setPadding(0, 0, 0, dp(24))
            addView(title)
            addView(note)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(16), dp(10), dp(16), 0) })
            addView(buttons)
        }
        sheet.setContentView(NestedScrollView(activity).apply { addView(box) })
        @Suppress("DEPRECATION")
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.show()

        if (looking) activity.lifecycleScope.launch {
            val found = withTimeoutOrNull(LOOK_MS) { look() }
            if (!sheet.isShowing) return@launch
            looking = false
            // Edited meanwhile: the user's text stays.
            if (found?.exact == true && input.text.toString() == now.text) {
                now = found
                shell = found.shell
                input.setText(found.text)
            }
            render()
        }
        if (runs && api != null) activity.lifecycleScope.launch {
            admin = adminState(api)
            if (sheet.isShowing) render()
        }
    }

    /** Whether the admin terminal can be opened from here, and what to say under it. */
    private suspend fun adminState(api: ApiClient): Pair<Boolean, String> {
        val why = try {
            val step = api.adminStatus().step(adminFlow.hasLock(), AdminKeys(pcId).code())
            when (step) {
                AdminStatus.Step.READY -> return true to activity.getString(R.string.command_admin_sub)
                AdminStatus.Step.OFF -> R.string.command_admin_off
                AdminStatus.Step.UPDATE -> R.string.command_admin_update
                AdminStatus.Step.NO_LOCK -> R.string.command_admin_no_lock
                AdminStatus.Step.REGISTER -> R.string.command_admin_register
            }
        } catch (e: ApiException) {
            if (e.code == 404) R.string.command_admin_old else R.string.command_admin_unknown
        } catch (e: IOException) {
            R.string.command_admin_unknown
        } catch (e: org.json.JSONException) {
            R.string.command_admin_unknown
        }
        return false to activity.getString(why)
    }

    companion object {
        private const val LOOK_MS = 4000L

        /** Text with line breaks for a plain shell: shown both ways before anything is typed. [send] gets what was chosen. */
        fun askLines(activity: AppCompatActivity, text: String, send: (String) -> Unit) {
            val raw = PasteText.forShell(text)
            val joined = PasteText.oneLine(raw)
            val wrapped = PasteText.looksWrapped(raw)
            val d = activity.resources.displayMetrics.density
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0)
            }
            fun label(s: String) = box.addView(TextView(activity).apply {
                this.text = s
                textSize = 13f
                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                setPadding(0, (8 * d).toInt(), 0, (4 * d).toInt())
            })
            fun code(s: String) = box.addView(TextView(activity).apply {
                this.text = s
                textSize = 13f
                typeface = Typeface.MONOSPACE
                textDirection = View.TEXT_DIRECTION_LTR
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                setBackgroundResource(R.drawable.shape_card)
                setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
            })
            label(activity.getString(if (wrapped) R.string.paste_lines_note_wrapped else R.string.paste_lines_note))
            val both = listOf({ label(activity.getString(R.string.paste_lines_joined)); code(joined) }, { label(activity.getString(R.string.paste_lines_raw, raw.lines().size)); code(raw) })
            (if (wrapped) both else both.reversed()).forEach { it() }
            AlertDialog.Builder(activity)
                .setTitle(R.string.paste_lines_title)
                .setView(NestedScrollView(activity).apply { addView(box) })
                .setPositiveButton(if (wrapped) R.string.paste_lines_join else R.string.paste_lines_keep) { _, _ -> send(if (wrapped) joined else raw) }
                .setNegativeButton(if (wrapped) R.string.paste_lines_keep else R.string.paste_lines_join) { _, _ -> send(if (wrapped) raw else joined) }
                .setNeutralButton(R.string.cancel, null)
                .show()
        }
    }
}
