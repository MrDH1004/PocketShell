package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChatFile
import com.neststudio.pocketshell.core.AiChatProject
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/** 챗 프로젝트 (DESIGN §16): instructions and reference files every chat of the project gets; name and delete in ⋮. */
class AiChatProjectActivity : AppCompatActivity() {
    private lateinit var api: ApiClient
    private lateinit var projectId: String
    private lateinit var toolbar: MaterialToolbar
    private lateinit var instructions: EditText
    private lateinit var files: LinearLayout
    private var project: AiChatProject? = null
    /** The instructions field was filled from the PC (or restored); later refreshes leave the typing alone. */
    private var filled = false

    private val pickPhone = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) add(ChatWith.Item.Phone(uris)) }
    private val pickPc = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(FileBrowserActivity.RESULT_FILES)?.takeIf { it.isNotEmpty() }?.let { add(ChatWith.Item.PcFiles(it)) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(res: Int) = ContextCompat.getColor(this, res)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        projectId = intent.getStringExtra(EXTRA_ID) ?: return finish()
        api = (application as PkshellApp).api() ?: return finish()
        toolbar = MaterialToolbar(this).apply {
            subtitle = getString(R.string.aichat_project)
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
            menu.add(0, MENU_SAVE, 0, R.string.save).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, MENU_RENAME, 1, R.string.aichat_rename)
            menu.add(0, MENU_DELETE, 2, R.string.aichat_delete)
            setOnMenuItemClickListener {
                val p = project ?: return@setOnMenuItemClickListener true
                when (it.itemId) {
                    MENU_SAVE -> save { Toast.makeText(this@AiChatProjectActivity, R.string.aichat_saved, Toast.LENGTH_SHORT).show() }
                    MENU_RENAME -> AiChatActions.askText(this@AiChatProjectActivity, R.string.aichat_rename, p.name) { name -> change { api.updateAiChatProject(projectId, name = name) } }
                    MENU_DELETE -> confirmDelete(p)
                }
                true
            }
        }
        instructions = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_address)
            setHint(R.string.aichat_project_instructions_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            gravity = Gravity.TOP
            minLines = 5
            maxLines = 12
            textSize = 15f
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_muted))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        savedInstanceState?.getString(STATE_TEXT)?.let { instructions.setText(it); filled = true }
        files = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(24))
            addView(label(R.string.aichat_project_instructions))
            addView(instructions, wide())
            addView(label(R.string.aichat_project_files))
            addView(files, wide())
            addView(MaterialButton(this@AiChatProjectActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                setText(R.string.aichat_project_add_file)
                setOnClickListener { chooseFile() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            addView(TextView(this@AiChatProjectActivity).apply {
                setText(R.string.aichat_project_note)
                textSize = 13f
                setLineSpacing(0f, 1.15f)
                setTextColor(color(R.color.text_muted))
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, wide())
            addView(ScrollView(this@AiChatProjectActivity).apply { addView(column) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        root.applySystemInsets(includeIme = true)
        // Typed instructions are kept without asking: leaving saves them.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (changed()) save { finish() } else finish()
            }
        })
        change { api.aiChatProject(projectId) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (filled) outState.putString(STATE_TEXT, instructions.text.toString())
    }

    private fun wide() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun label(text: Int) = TextView(this).apply {
        setText(text)
        textSize = 13f
        setTextColor(color(R.color.text_muted))
        setPadding(dp(4), dp(20), dp(4), dp(8))
    }

    private fun changed(): Boolean = project?.let { filled && it.instructions != instructions.text.toString().trim() } == true

    private fun save(done: () -> Unit) {
        val text = instructions.text.toString().trim()
        lifecycleScope.launch {
            try {
                show(api.updateAiChatProject(projectId, instructions = text))
                done()
            } catch (e: IOException) {
                failed(e) { finish() }
            } catch (e: JSONException) {
                failed(e) { finish() }
            }
        }
    }

    private fun change(call: suspend () -> AiChatProject) {
        lifecycleScope.launch {
            try {
                show(call())
            } catch (e: IOException) {
                failed(e, null)
            } catch (e: JSONException) {
                failed(e, null)
            }
        }
    }

    private fun failed(e: Exception, leave: (() -> Unit)?) {
        if (isFinishing) return
        val message = getString(R.string.aichat_failed, e.message ?: e.javaClass.simpleName)
        if (leave == null) return Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        AlertDialog.Builder(this).setMessage(message)
            .setPositiveButton(R.string.confirm, null)
            .setNegativeButton(R.string.aichat_leave_unsaved) { _, _ -> leave() }
            .show()
    }

    private fun show(p: AiChatProject) {
        project = p
        toolbar.title = p.name
        if (!filled) {
            instructions.setText(p.instructions)
            filled = true
        }
        files.removeAllViews()
        for (f in p.files) files.addView(row(p, f), wide())
    }

    private fun row(p: AiChatProject, f: AiChatFile): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.bg_row)
        minimumHeight = dp(52)
        setPadding(dp(4), 0, 0, 0)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = f.name
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setTextColor(color(R.color.text_primary))
            })
            addView(TextView(context).apply {
                text = f.detail
                textSize = 12f
                setTextColor(color(R.color.text_muted))
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(color(R.color.text_muted))
            contentDescription = getString(R.string.aichat_project_remove_file, f.name)
            setBackgroundResource(R.drawable.bg_row)
            setOnClickListener { confirmRemove(p, f) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        setOnClickListener { PcLinks.openPcFile(this@AiChatProjectActivity, api, PcPath.child(p.folder, f.name)) }
    }

    private fun confirmRemove(p: AiChatProject, f: AiChatFile) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.aichat_project_remove_confirm, f.name))
            .setPositiveButton(R.string.aichat_delete) { _, _ ->
                change {
                    api.fileOp("delete", listOf(PcPath.child(p.folder, f.name))).errors.firstOrNull()?.let { throw IOException(it) }
                    api.aiChatProject(projectId)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun chooseFile() {
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_project_add_file)
            .setItems(arrayOf(getString(R.string.aichat_attach_file), getString(R.string.aichat_attach_pc))) { _, which ->
                if (which == 0) {
                    TailscaleControl.holdForPicker()
                    pickPhone.launch(arrayOf("*/*"))
                } else pickPc.launch(FileBrowserActivity.pickFilesIntent(this, project?.name.orEmpty()))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun add(item: ChatWith.Item) = change {
        val folder = (project ?: api.aiChatProject(projectId)).folder
        Toast.makeText(this, R.string.chatwith_copying, Toast.LENGTH_SHORT).show()
        ChatWith.copyIn(contentResolver, api, folder, item)
        api.aiChatProject(projectId)
    }

    private fun confirmDelete(p: AiChatProject) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.aichat_project_delete_confirm, p.name))
            .setPositiveButton(R.string.aichat_delete) { _, _ ->
                lifecycleScope.launch {
                    try {
                        api.deleteAiChatProject(projectId)
                        finish()
                    } catch (e: IOException) {
                        failed(e, null)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        private const val EXTRA_ID = "projectId"
        private const val STATE_TEXT = "text"
        private const val MENU_SAVE = 1
        private const val MENU_RENAME = 2
        private const val MENU_DELETE = 3

        fun intent(context: Context, id: String): Intent = Intent(context, AiChatProjectActivity::class.java).putExtra(EXTRA_ID, id)
    }
}
