package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ArchiveContents
import com.neststudio.pocketshell.core.FileCategory
import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FileKinds
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/** What a PC archive holds, with 압축 풀기 (a job on the PC; the file browser below shows it) and 다운로드. */
class ArchiveActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var path: String
    private lateinit var dest: String
    private lateinit var message: TextView
    private lateinit var extract: View

    private val pickFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringExtra(FileBrowserActivity.RESULT_PATH)?.let { dest = it }
        if (::api.isInitialized) askExtract()
    }
    private val saveDownload = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && ::api.isInitialized) FileTransfers.download(this, api, path, uri, PcPath.name(path))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_archive)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = false)
        WideScreen.limitWidth(findViewById(R.id.list), 840)
        path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        dest = savedInstanceState?.getString(EXTRA_DEST) ?: PcPath.parentOrTop(path)
        api = (application as PkshellApp).api() ?: return finish()
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = PcPath.name(path)
            subtitle = PcPath.parentOrTop(path)
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationContentDescription(R.string.back)
            setNavigationOnClickListener { finish() }
            menu.add(0, 1, 0, R.string.files_download).setIcon(R.drawable.ic_download).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, 2, 1, R.string.files_open_external) // also for what the PC cannot open (a password)
            if (ChatWith.offered(this@ArchiveActivity)) menu.add(0, 3, 2, R.string.chatwith)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> { TailscaleControl.holdForPicker(); saveDownload.launch(PcPath.name(path)) }
                    2 -> ExternalOpen.open(this@ArchiveActivity, api, path, PcPath.name(path), intent.getLongExtra(EXTRA_SIZE, 0), intent.getStringExtra(EXTRA_MODIFIED).orEmpty())
                    3 -> ChatWith.start(this@ArchiveActivity, ChatWith.Item.PcFiles(listOf(path)))
                }
                true
            }
        }
        message = findViewById(R.id.message)
        extract = findViewById(R.id.extract)
        extract.setOnClickListener { askExtract() }
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::dest.isInitialized) outState.putString(EXTRA_DEST, dest)
    }

    private fun load() {
        say(getString(R.string.files_loading))
        lifecycleScope.launch {
            try {
                show(api.archiveContents(path))
            } catch (e: ApiException) {
                say(e.message.orEmpty()) // the PC's own words: encrypted, damaged, not an archive
            } catch (e: IOException) {
                say(getString(R.string.retry_connect_hint) + ErrorText.cause(this@ArchiveActivity, e.message))
            } catch (e: JSONException) {
                say(e.message.orEmpty())
            }
        }
    }

    private fun show(c: ArchiveContents) {
        findViewById<TextView>(R.id.summary).text = listOfNotNull(
            getString(R.string.files_summary, c.folders, c.files),
            getString(R.string.arc_sizes, FilePreview.humanSize(c.size), FilePreview.humanSize(c.packedSize)),
            if (c.partial) getString(R.string.arc_partial) else null,
            if (c.more) getString(R.string.arc_first, c.entries.size) else null,
        ).joinToString(" · ")
        say(c.problem ?: if (c.entries.isEmpty()) getString(R.string.arc_empty) else null)
        extract.isEnabled = c.problem == null && c.entries.isNotEmpty()
        findViewById<ListView>(R.id.list).adapter = object : ArrayAdapter<FileEntry>(this, R.layout.item_file, android.R.id.text1, c.entries) {
            override fun isEnabled(position: Int) = false
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                val e = getItem(position) ?: return v
                val kind = FileKinds.category(e.copy(name = e.name.substringAfterLast('/')))
                v.findViewById<ImageView>(R.id.icon).apply {
                    setImageResource(FileBrowserActivity.iconFor(kind))
                    imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, if (kind == FileCategory.FOLDER) R.color.accent else R.color.text_secondary))
                }
                v.findViewById<TextView>(android.R.id.text1).text = e.name
                v.findViewById<TextView>(android.R.id.text2).text = if (e.dir) "" else FilePreview.humanSize(e.size)
                return v
            }
        }
    }

    private fun say(text: String?) {
        message.text = text
        message.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun askExtract() {
        if (isFinishing) return
        val pc = (application as PkshellApp).pairing()?.displayName.orEmpty()
        ArchiveDialogs.extract(this, dest, { pickFolder.launch(FileBrowserActivity.pickFolderIntent(this, pc, dest)) }) { conflict -> start(conflict) }
    }

    private fun start(conflict: String?) {
        extract.isEnabled = false
        lifecycleScope.launch {
            val error = try {
                api.extractArchive(path, dest, conflict)
                // The browser shows the progress: the one below, or after a link one at the chosen folder.
                if (intent.getBooleanExtra(EXTRA_LINK, false)) (application as PkshellApp).pairing()?.let {
                    startActivity(FileBrowserActivity.atIntent(this@ArchiveActivity, it.id, it.displayName, dest))
                }
                finish()
                return@launch
            } catch (e: IOException) {
                e.message.orEmpty()
            } catch (e: JSONException) {
                e.message.orEmpty()
            }
            extract.isEnabled = true
            if (!isFinishing) AlertDialog.Builder(this@ArchiveActivity).setTitle(getString(R.string.arc_failed, getString(R.string.arc_extract)))
                .setMessage(error).setPositiveButton(R.string.confirm, null).show()
        }
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_DEST = "dest"
        private const val EXTRA_LINK = "link"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_MODIFIED = "modified"

        fun intent(context: Context, path: String, size: Long, modified: String): Intent = Intent(context, ArchiveActivity::class.java)
            .putExtra(EXTRA_PATH, path).putExtra(EXTRA_SIZE, size).putExtra(EXTRA_MODIFIED, modified)

        /** From a path in a terminal or chat: no file browser below. */
        fun linkIntent(context: Context, path: String, size: Long, modified: String): Intent = intent(context, path, size, modified).putExtra(EXTRA_LINK, true)
    }
}
