package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.graphics.Typeface
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.PreviewKind
import com.neststudio.pocketshell.core.EditRefusal
import com.neststudio.pocketshell.core.EditSession
import com.neststudio.pocketshell.core.Sha256
import com.neststudio.pocketshell.core.TextEdit
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Preview of a PC file: text (UTF-8 / CP949), image or PDF; anything else offers a download. UTF-8 text up to 1 MB can
 * be edited and saved back (BOM and line endings kept; the PC refuses the save when its file changed since loading).
 */
class FileViewerActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var path: String
    private lateinit var name: String
    private lateinit var body: FrameLayout
    private lateinit var toolbar: MaterialToolbar

    /** Open PDF (Android's built-in PdfRenderer: one page open at a time, so every use holds [pdfLock]). */
    private var pdf: PdfRenderer? = null
    private var pdfFd: ParcelFileDescriptor? = null
    private val pdfLock = Any()
    private val pdfFile by lazy { File(cacheDir, "preview.pdf") }

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) FileTransfers.download(this, api, path, uri, name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val apiClient = (application as PkshellApp).api()
        path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val size = intent.getLongExtra(EXTRA_SIZE, -1)
        if (apiClient == null || path.isEmpty()) {
            finish()
            return
        }
        api = apiClient

        toolbar = MaterialToolbar(this).apply {
            title = name
            subtitle = if (size >= 0) FilePreview.humanSize(size) else null
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
            menu.add(0, MENU_DOWNLOAD, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_DOWNLOAD -> { com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); save.launch(name) }
                    MENU_MARKDOWN -> toggleMarkdown()
                    MENU_EDIT -> startEdit()
                    MENU_SAVE -> save(force = false)
                }
                true
            }
        }
        body = FrameLayout(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        root.applySystemInsets(includeIme = true)
        // Unsaved edits: ask before leaving.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (edit?.let { syncEdit(); it.dirty } == true) confirmLeave() else finish()
            }
        })

        val kind = FilePreview.kind(name, if (size >= 0) size else 0)
        when (kind) {
            PreviewKind.NONE -> message(getString(R.string.files_no_preview))
            PreviewKind.PDF -> loadPdf()
            else -> load(kind)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        synchronized(pdfLock) {
            pdf?.close()
            pdf = null
            pdfFd?.close()
            pdfFd = null
        }
        if (isFinishing) pdfFile.delete()
    }

    /** PDF: saved to a cache file (PdfRenderer reads a file descriptor), pages listed top to bottom, pinch to zoom. */
    private fun loadPdf() {
        message(getString(R.string.files_loading))
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { pdfFile.outputStream().use { api.download(path, it) } }
                // Page sizes up front, so each page keeps its height while it renders (no jumping while scrolling).
                val sizes = withContext(Dispatchers.IO) {
                    val fd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
                    val r = try {
                        PdfRenderer(fd)
                    } catch (e: Exception) {
                        fd.close()
                        throw e
                    }
                    synchronized(pdfLock) {
                        pdf = r
                        pdfFd = fd
                        (0 until r.pageCount).map { i -> r.openPage(i).use { it.width to it.height } }
                    }
                }
                showPdf(sizes)
            } catch (e: SecurityException) {
                message(getString(R.string.files_pdf_locked)) // password protected
            } catch (e: IOException) {
                message(getString(R.string.files_load_failed, "${e.javaClass.simpleName}: ${e.message}"))
            }
        }
    }

    private fun showPdf(sizes: List<Pair<Int, Int>>) {
        val width = resources.displayMetrics.widthPixels
        val gap = (resources.displayMetrics.density * 8).toInt()
        toolbarSubtitle(getString(R.string.files_pages, sizes.size))
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@FileViewerActivity)
            setBackgroundColor(android.graphics.Color.DKGRAY)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = sizes.size
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(
                    ImageView(parent.context).apply { scaleType = ImageView.ScaleType.FIT_XY }) {}

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val (pw, ph) = sizes[position]
                    val h = (width.toLong() * ph / pw.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                    val iv = holder.itemView as ImageView
                    iv.layoutParams = RecyclerView.LayoutParams(width, h).apply { bottomMargin = gap }
                    iv.setImageBitmap(null)
                    iv.setBackgroundColor(android.graphics.Color.WHITE)
                    lifecycleScope.launch {
                        val bmp = withContext(Dispatchers.IO) { renderPage(position, width, h) }
                        if (bmp != null && holder.bindingAdapterPosition == position) iv.setImageBitmap(bmp)
                    }
                }

                override fun onViewRecycled(holder: RecyclerView.ViewHolder) = (holder.itemView as ImageView).setImageBitmap(null)
            }
        }
        // Pinch to zoom, one finger to pan while zoomed; at 1x the list scrolls.
        val zoomBox = ZoomPanLayout(this).apply {
            setBackgroundColor(android.graphics.Color.DKGRAY)
            addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        body.removeAllViews()
        body.addView(zoomBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** One page at the screen width (white paper); null once the viewer closed. */
    private fun renderPage(index: Int, w: Int, h: Int): Bitmap? = synchronized(pdfLock) {
        val r = pdf ?: return null
        try {
            r.openPage(index).use { page ->
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(android.graphics.Color.WHITE)
                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun load(kind: PreviewKind) {
        message(getString(R.string.files_loading))
        lifecycleScope.launch {
            try {
                val bytes = ByteArrayOutputStream().use { out -> api.download(path, out); out.toByteArray() }
                if (kind == PreviewKind.IMAGE) showImage(bytes) else showText(bytes)
            } catch (e: IOException) {
                message(getString(R.string.files_load_failed, "${e.javaClass.simpleName}: ${e.message}"))
            } catch (e: OutOfMemoryError) {
                message(getString(R.string.files_no_preview))
            }
        }
    }

    private suspend fun showText(bytes: ByteArray) {
        if (FilePreview.looksBinary(bytes)) {
            message(getString(R.string.files_no_preview))
            return
        }
        val text = withContext(Dispatchers.Default) { FilePreview.decodeText(bytes) }
        shownText = text
        loadedBytes = bytes
        // Editing: not for a session shared with this phone (the PC refuses guests anyway).
        if ((application as PkshellApp).pairing()?.share == null) {
            toolbar.menu.add(0, MENU_EDIT, 0, R.string.edit_file).setIcon(R.drawable.ic_edit)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        if (FilePreview.isMarkdown(name)) {
            toolbar.menu.add(0, MENU_MARKDOWN, 0, R.string.files_markdown_raw).setIcon(R.drawable.ic_code)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            showMarkdown(text)
        } else showRawText(text)
    }

    /** The bytes loaded (editing starts from these and sends their SHA-256 as the expected version). */
    private var loadedBytes: ByteArray? = null
    private var edit: EditSession? = null
    private var editor: EditText? = null
    private var saving = false

    private fun startEdit() {
        val bytes = loadedBytes ?: return
        val refusal = TextEdit.refusal(bytes)
        if (refusal != null) {
            info(getString(when (refusal) {
                EditRefusal.TOO_LARGE -> R.string.edit_too_large
                EditRefusal.BINARY -> R.string.edit_binary
                EditRefusal.NOT_UTF8 -> R.string.edit_not_utf8
            }))
            return
        }
        val file = TextEdit.decode(bytes) ?: return
        edit = EditSession(file)
        if (file.mixed) Toast.makeText(this, getString(R.string.edit_mixed_endings, file.lineEnding.name), Toast.LENGTH_LONG).show()
        toolbar.menu.removeItem(MENU_EDIT)
        toolbar.menu.removeItem(MENU_MARKDOWN)
        toolbar.menu.add(0, MENU_SAVE, 0, R.string.edit_save).setIcon(R.drawable.ic_check)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        val pad = (resources.displayMetrics.density * 12).toInt()
        val et = EditText(this).apply {
            typeface = TerminalFont.of(com.neststudio.pocketshell.data.UiPrefs(this@FileViewerActivity).fontId).typeface(this@FileViewerActivity)
            textSize = 13f
            setLineSpacing(0f, 1.15f)
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setHorizontallyScrolling(true)
            background = null
            setPadding(pad, pad, pad, pad)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(file.text)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_primary))
        }
        editor = et
        toolbarSubtitle(getString(R.string.edit_mode, if (file.bom) "UTF-8 BOM" else "UTF-8", file.lineEnding.name))
        body.removeAllViews()
        body.addView(et, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        et.requestFocus()
    }

    /** Copies the editor's text into the edit state. */
    private fun syncEdit() {
        val s = edit ?: return
        editor?.let { s.current = it.text.toString() }
    }

    private fun save(force: Boolean, mixedOk: Boolean = false, then: (() -> Unit)? = null) {
        val s = edit ?: return
        if (saving) return
        syncEdit()
        if (s.file.mixed && s.dirty && !mixedOk) {
            // Saving rewrites every line end, not just the edited lines: say so first.
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(getString(R.string.edit_mixed_endings, s.file.lineEnding.name))
                .setPositiveButton(R.string.edit_save) { _, _ -> save(force, mixedOk = true, then = then) }
                .setNegativeButton(R.string.cancel, null).show()
            return
        }
        if (!s.dirty && !force) {
            Toast.makeText(this, R.string.edit_no_changes, Toast.LENGTH_SHORT).show()
            then?.invoke()
            return
        }
        val sent = s.current
        val bytes = s.bytes()
        if (bytes.size > TextEdit.MAX_BYTES) {
            info(getString(R.string.edit_too_large))
            return
        }
        saving = true
        lifecycleScope.launch {
            try {
                val sha = api.saveText(path, bytes, s.file.sha256, force)
                savedAs(s, sha, sent, bytes)
                if (doneEditing(s)) then?.invoke()
            } catch (e: com.neststudio.pocketshell.net.ApiException) {
                when {
                    e.code == 409 && TextEdit.conflictIsOurs(e.body, bytes) -> {
                        savedAs(s, Sha256.hash(bytes.inputStream()), sent, bytes)
                        if (doneEditing(s)) then?.invoke()
                    }
                    e.code == 409 -> conflict()
                    else -> info(getString(R.string.edit_save_failed, e.message.orEmpty()))
                }
            } catch (e: com.neststudio.pocketshell.core.MaybeDeliveredException) {
                info(getString(R.string.edit_save_unknown))
            } catch (e: IOException) {
                info(getString(R.string.edit_save_failed, e.message.orEmpty()))
            } finally {
                saving = false
            }
        }
    }

    private fun savedAs(s: EditSession, sha: String, sent: String, bytes: ByteArray) {
        s.saved(sha, sent)
        shownText = sent
        loadedBytes = bytes
        Toast.makeText(this, R.string.edit_saved, Toast.LENGTH_SHORT).show()
    }

    /** After a save: false when more was typed while it was on its way (then "save and leave" stays). */
    private fun doneEditing(s: EditSession): Boolean {
        syncEdit()
        return !s.dirty
    }

    /** The PC's file changed since loading: reload (dropping the edits), copy the edited text, or overwrite (confirmed). */
    private fun conflict() {
        if (isFinishing) return
        val items = arrayOf(getString(R.string.edit_conflict_reload), getString(R.string.edit_conflict_copy), getString(R.string.edit_conflict_overwrite))
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.edit_conflict_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> androidx.appcompat.app.AlertDialog.Builder(this)
                        .setMessage(R.string.edit_conflict_reload_confirm)
                        .setPositiveButton(R.string.edit_conflict_reload) { _, _ -> reload() }
                        .setNegativeButton(R.string.cancel, null).show()
                    1 -> copyEdited()
                    else -> androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle(R.string.edit_conflict_overwrite)
                        .setMessage(getString(R.string.edit_conflict_overwrite_confirm, name))
                        .setPositiveButton(R.string.edit_conflict_overwrite) { _, _ -> save(force = true, mixedOk = true) }
                        .setNegativeButton(R.string.cancel, null).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun copyEdited() {
        syncEdit()
        val text = edit?.current ?: return
        getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText(name, text))
        Toast.makeText(this, R.string.edit_copied, Toast.LENGTH_SHORT).show()
    }

    /** Back to the PC's current file (the edits are dropped). */
    private fun reload() {
        edit = null
        startActivity(intent)
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    private fun confirmLeave() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.edit_unsaved_title)
            .setMessage(R.string.edit_unsaved_text)
            .setPositiveButton(R.string.edit_save) { _, _ -> save(force = false) { finish() } }
            .setNegativeButton(R.string.edit_discard) { _, _ -> finish() }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    private fun info(text: String) {
        if (isFinishing) return
        androidx.appcompat.app.AlertDialog.Builder(this).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }

    /** Text shown in this preview (a markdown file switches between rendered and raw). */
    private var shownText: String? = null
    private var markdownRaw = false
    private val markwon by lazy {
        io.noties.markwon.Markwon.builder(this)
            .usePlugin(io.noties.markwon.ext.tables.TablePlugin.create(this))
            .usePlugin(io.noties.markwon.ext.strikethrough.StrikethroughPlugin.create())
            .build()
    }

    private fun toggleMarkdown() {
        val text = shownText ?: return
        markdownRaw = !markdownRaw
        toolbar.menu.findItem(MENU_MARKDOWN)?.apply {
            setTitle(if (markdownRaw) R.string.files_markdown_rendered else R.string.files_markdown_raw)
            setIcon(if (markdownRaw) R.drawable.ic_visibility else R.drawable.ic_code)
        }
        if (markdownRaw) showRawText(text) else lifecycleScope.launch { showMarkdown(text) }
    }

    /** Rendered markdown (Markwon): wrapped to the screen, links open in the browser. */
    private suspend fun showMarkdown(text: String) {
        val spanned = withContext(Dispatchers.Default) { markwon.toMarkdown(text) }
        if (markdownRaw) return // switched to the raw text while rendering
        val pad = (resources.displayMetrics.density * 16).toInt()
        val tv = TextView(this).apply {
            textSize = 15f
            setLineSpacing(0f, 1.2f)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_primary))
            setLinkTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.accent))
            setPadding(pad, pad, pad, pad)
        }
        markwon.setParsedMarkdown(tv, spanned)
        toolbarSubtitle(getString(R.string.files_lines, text.count { it == '\n' } + 1))
        body.removeAllViews()
        body.addView(ScrollView(this).apply { addView(tv) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showRawText(text: String) {
        val pad = (resources.displayMetrics.density * 16).toInt()
        val tv = TextView(this).apply {
            // Same font as the terminal (보기 설정), so code reads the same in both places.
            typeface = TerminalFont.of(com.neststudio.pocketshell.data.UiPrefs(this@FileViewerActivity).fontId).typeface(this@FileViewerActivity)
            textSize = 13f
            setLineSpacing(0f, 1.15f)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_primary))
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
            this.text = text
        }
        // Line numbers: a gutter with the same font/size/spacing so rows line up (no wrapping on either side).
        val lineCount = text.count { it == '\n' } + 1
        val gutter = TextView(this).apply {
            typeface = tv.typeface
            textSize = 13f
            setLineSpacing(0f, 1.15f)
            gravity = android.view.Gravity.END
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_muted))
            setPadding(pad, pad, pad / 2, pad)
            this.text = (1..lineCount).joinToString("\n")
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.ink_1))
        }
        toolbarSubtitle(getString(R.string.files_lines, lineCount))
        val h = HorizontalScrollView(this).apply { addView(tv) }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(gutter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(h, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val v = ScrollView(this).apply { addView(row) }
        body.removeAllViews()
        body.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private suspend fun showImage(bytes: ByteArray) {
        val maxSide = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 2
        val bitmap = withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) // fills bounds only (returns null)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        if (bitmap == null) {
            message(getString(R.string.files_no_preview))
            return
        }
        val iv = ImageView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
        }
        toolbarSubtitle("${bitmap.width}×${bitmap.height}")
        // Pinch to zoom, one finger to pan while zoomed (same as the terminal).
        val zoomBox = ZoomPanLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        body.removeAllViews()
        body.addView(zoomBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Subtitle: size, plus what the preview adds (line count, image size). */
    private fun toolbarSubtitle(extra: String) {
        val size = intent.getLongExtra(EXTRA_SIZE, -1)
        toolbar.subtitle = listOfNotNull(if (size >= 0) FilePreview.humanSize(size) else null, extra).joinToString(" · ")
    }

    private fun message(text: String) {
        val pad = (resources.displayMetrics.density * 24).toInt()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_secondary))
            setPadding(pad, pad, pad, pad)
        }
        body.removeAllViews()
        body.addView(tv)
        tv.visibility = View.VISIBLE
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val MENU_DOWNLOAD = 1
        private const val MENU_MARKDOWN = 2
        private const val MENU_EDIT = 3
        private const val MENU_SAVE = 4

        fun intent(context: Context, path: String, name: String, size: Long): Intent =
            Intent(context, FileViewerActivity::class.java)
                .putExtra(EXTRA_PATH, path).putExtra(EXTRA_NAME, name).putExtra(EXTRA_SIZE, size)
    }
}
