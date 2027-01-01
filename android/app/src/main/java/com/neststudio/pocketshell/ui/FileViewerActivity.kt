package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.graphics.Typeface
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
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
import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.FileSort
import com.neststudio.pocketshell.core.ImageNav
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.PreviewKind
import com.neststudio.pocketshell.core.ExternalDocs
import com.neststudio.pocketshell.core.OpenRoute
import com.neststudio.pocketshell.core.EditRefusal
import com.neststudio.pocketshell.core.EditSession
import com.neststudio.pocketshell.core.Sha256
import com.neststudio.pocketshell.core.TextEdit
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Preview of a PC file: text (UTF-8 / CP949), image or PDF; anything else offers a download. UTF-8 text up to 1 MB can
 * be edited and saved back (BOM and line endings kept; the PC refuses the save when its file changed since loading).
 * With a web address ([webIntent], a terminal link to an image or document) the file is fetched through the PC
 * instead: view only (no download, edit or prev / next).
 */
class FileViewerActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var path: String
    private lateinit var name: String
    /** Web address shown instead of a PC file (fetched through the PC), or null. */
    private var url: String? = null
    private var webProxy: com.neststudio.pocketshell.net.LocalWebProxy? = null
    private lateinit var body: FrameLayout
    private lateinit var stage: FrameLayout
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
        url = intent.getStringExtra(EXTRA_URL)
        url?.let { path = it }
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
            url?.let { address -> menu.add(0, MENU_COPY_URL, 8, R.string.term_link_copy).setOnMenuItemClickListener { WebLinks.copy(this@FileViewerActivity, address); true } }
            if (url == null) menu.add(0, MENU_DOWNLOAD, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            if (url == null && com.neststudio.pocketshell.core.BatchFiles.isBatch(name) && BatchRunner.offered(this@FileViewerActivity)) {
                menu.add(0, MENU_RUN, 0, R.string.batch_run).setIcon(R.drawable.ic_play).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            if (url == null && ChatWith.offered(this@FileViewerActivity)) menu.add(0, MENU_CHAT, 9, R.string.chatwith)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_CHAT -> ChatWith.start(this@FileViewerActivity, ChatWith.Item.PcFiles(listOf(path)))
                    MENU_DOWNLOAD -> { com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); save.launch(name) }
                    MENU_MARKDOWN -> toggleMarkdown()
                    MENU_EDIT -> startEdit()
                    MENU_SAVE -> save(force = false)
                    MENU_RUN -> runBatch()
                }
                true
            }
        }
        body = FrameLayout(this)
        // Image prev / next controls sit above the body, so they stay while the next image loads (or fails to).
        stage = FrameLayout(this).apply {
            addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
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
            PreviewKind.NONE -> noPreview()
            PreviewKind.PDF -> loadPdf()
            PreviewKind.IMAGE -> { load(kind); if (url == null) loadImageList() }
            else -> load(kind)
        }
    }

    /** The folder's images in the browser's order (◀ ▶ and swipe); empty until listed or when listing failed. */
    private var images: List<FileEntry> = emptyList()
    private var imageIndex = -1
    private var prevButton: View? = null
    private var nextButton: View? = null
    private var positionView: TextView? = null

    private fun loadImageList() {
        val folder = PcPath.parentOrTop(path).ifEmpty { return }
        lifecycleScope.launch {
            val entries = try {
                api.listFiles(folder).entries
            } catch (e: IOException) {
                return@launch // no prev / next: the image itself still shows
            } catch (e: org.json.JSONException) {
                return@launch
            }
            val prefs = com.neststudio.pocketshell.data.UiPrefs(this@FileViewerActivity)
            images = ImageNav.images(entries, FileSort.of(prefs.fileSort), prefs.fileSortReverse)
            imageIndex = images.indexOfFirst { it.name == name }
            if (images.size > 1 && imageIndex >= 0) addImageControls()
        }
    }

    private fun addImageControls() {
        val d = resources.displayMetrics.density
        fun button(icon: Int, label: Int, delta: Int, side: Int) = ImageButton(this).apply {
            setImageResource(icon)
            imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
            val circle = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x66000000)
            }
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), circle, null)
            contentDescription = getString(label)
            setOnClickListener { showNeighbor(delta) }
            val size = (d * 48).toInt()
            stage.addView(this, FrameLayout.LayoutParams(size, size, side or Gravity.CENTER_VERTICAL).apply {
                marginStart = (d * 8).toInt()
                marginEnd = (d * 8).toInt()
            })
        }
        prevButton = button(R.drawable.ic_chevron_left, R.string.files_image_prev, -1, Gravity.START)
        nextButton = button(R.drawable.ic_chevron_right, R.string.files_image_next, 1, Gravity.END)
        positionView = TextView(this).apply {
            textSize = 13f
            setTextColor(android.graphics.Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = d * 14
                setColor(0x99000000.toInt())
            }
            setPadding((d * 12).toInt(), (d * 4).toInt(), (d * 12).toInt(), (d * 4).toInt())
            stage.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (d * 16).toInt() })
        }
        updateImageControls()
    }

    /** Position "3 / 12"; no ◀ on the first image, no ▶ on the last (no wrap). */
    private fun updateImageControls() {
        prevButton?.visibility = if (ImageNav.step(imageIndex, -1, images.size) != null) View.VISIBLE else View.INVISIBLE
        nextButton?.visibility = if (ImageNav.step(imageIndex, 1, images.size) != null) View.VISIBLE else View.INVISIBLE
        positionView?.text = getString(R.string.files_image_position, imageIndex + 1, images.size)
    }

    private var loadJob: Job? = null

    /** Switches this viewer to the image [delta] steps away in the folder; the current one stays until it loads. */
    private fun showNeighbor(delta: Int) {
        val i = ImageNav.step(imageIndex, delta, images.size) ?: return
        val e = images[i]
        imageIndex = i
        path = PcPath.child(PcPath.parentOrTop(path), e.name)
        name = e.name
        intent.putExtra(EXTRA_PATH, path).putExtra(EXTRA_NAME, name).putExtra(EXTRA_SIZE, e.size)
        toolbar.title = name
        toolbarSubtitle(getString(R.string.files_loading))
        updateImageControls()
        load(PreviewKind.IMAGE, keepShown = true)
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
        webProxy?.stop()
    }

    /** The shown file's bytes into [out]: the PC file, or the web address fetched through the PC (the 로컬창's proxy). */
    private suspend fun fetch(from: String, out: java.io.OutputStream) {
        if (url == null) return api.download(from, out)
        withContext(Dispatchers.IO) {
            val p = webProxy ?: com.neststudio.pocketshell.net.LocalWebProxy { host, port -> api.openTunnel(host, port) }
                .also { it.start(); webProxy = it }
            val client = okhttp3.OkHttpClient.Builder()
                .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", p.port)))
                .proxyAuthenticator { _, resp ->
                    if (resp.request.header("Proxy-Authorization") != null) null
                    else resp.request.newBuilder().header("Proxy-Authorization", okhttp3.Credentials.basic(p.user, p.secret)).build()
                }
                .build()
            client.newCall(okhttp3.Request.Builder().url(from).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("빈 응답")
                body.byteStream().use { it.copyTo(out) }
            }
        }
    }

    /** PDF: saved to a cache file (PdfRenderer reads a file descriptor), pages listed top to bottom, pinch to zoom. */
    private fun loadPdf() {
        message(getString(R.string.files_loading))
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { pdfFile.outputStream().use { fetch(path, it) } }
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
                message(getString(R.string.files_file_failed, e.message ?: e.javaClass.simpleName, path))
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

    private fun load(kind: PreviewKind, keepShown: Boolean = false) {
        if (!keepShown) message(getString(R.string.files_loading))
        loadJob?.cancel()
        val want = path
        loadJob = lifecycleScope.launch {
            try {
                val bytes = ByteArrayOutputStream().use { out -> fetch(want, out); out.toByteArray() }
                if (want != path) return@launch // moved on to another image meanwhile
                if (kind == PreviewKind.IMAGE) showImage(bytes) else showText(bytes)
            } catch (e: IOException) {
                message(getString(R.string.files_file_failed, e.message ?: e.javaClass.simpleName, path))
            } catch (e: OutOfMemoryError) {
                noPreview()
            }
        }
    }

    private suspend fun showText(bytes: ByteArray) {
        if (FilePreview.looksBinary(bytes)) {
            noPreview()
            return
        }
        val text = withContext(Dispatchers.Default) { FilePreview.decodeText(bytes) }
        shownText = text
        loadedBytes = bytes
        // Editing: not for a session shared with this phone (the PC refuses guests anyway).
        if (url == null && (application as PkshellApp).pairing()?.share == null) {
            toolbar.menu.add(0, MENU_EDIT, 0, R.string.edit_file).setIcon(R.drawable.ic_edit)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        val line = intent.getIntExtra(EXTRA_LINE, 0)
        if (FilePreview.isMarkdown(name)) {
            toolbar.menu.add(0, MENU_MARKDOWN, 0, R.string.files_markdown_raw).setIcon(R.drawable.ic_code)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            if (line > 0) toggleMarkdown() // a line was asked for: the raw text, where lines are numbered
            else showMarkdown(text)
        } else showRawText(text)
        if (line > 0) scrollToLine(line)
    }

    /** Scrolls the raw text so line [line] (1-based) is near the top, once it is laid out. */
    private fun scrollToLine(line: Int) {
        val scroll = body.getChildAt(0) as? ScrollView ?: return
        scroll.post {
            val tv = (scroll.getChildAt(0) as? LinearLayout)?.let { row ->
                ((row.getChildAt(1) as? HorizontalScrollView)?.getChildAt(0)) as? TextView
            } ?: return@post
            val layout = tv.layout ?: return@post
            val i = (line - 1).coerceIn(0, layout.lineCount - 1)
            scroll.scrollTo(0, (tv.paddingTop + layout.getLineTop(i) - scroll.height / 4).coerceAtLeast(0))
        }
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
        setResult(RESULT_OK) // the page this is the source of reloads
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

    /** The PC runs the saved file: with unsaved edits it asks to save them first. */
    private fun runBatch() {
        if (edit?.let { syncEdit(); it.dirty } != true) return BatchRunner.run(this, api, path)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setMessage(R.string.batch_unsaved)
            .setPositiveButton(R.string.batch_save_run) { _, _ -> save(force = false) { BatchRunner.run(this, api, path) } }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
            .usePlugin(object : io.noties.markwon.AbstractMarkwonPlugin() {
                override fun configureTheme(builder: io.noties.markwon.core.MarkwonTheme.Builder) {
                    builder.linkColor(WebLinks.color(this@FileViewerActivity))
                }

                // Marked while rendering: a table's cells cannot be reached afterwards.
                override fun configure(registry: io.noties.markwon.MarkwonPlugin.Registry) {
                    registry.require(io.noties.markwon.core.CorePlugin::class.java) { core ->
                        core.addOnTextAddedListener { visitor, text, start -> markLinks(visitor, text, start) }
                    }
                }

                // Inline code as the core plugin renders it, plus its links.
                override fun configureVisitor(builder: io.noties.markwon.MarkwonVisitor.Builder) {
                    builder.on(org.commonmark.node.Code::class.java) { visitor, code ->
                        val start = visitor.length()
                        visitor.builder().append('\u00a0').append(code.literal).append('\u00a0')
                        visitor.setSpansForNodeOptional(code, start)
                        markLinks(visitor, code.literal, start + 1)
                    }
                }

                private fun markLinks(visitor: io.noties.markwon.MarkwonVisitor, text: String, start: Int) {
                    for (l in WebLinks.find(text, filePaths)) {
                        visitor.builder().setSpan(WebLinks.Span(l, WebLinks.color(this@FileViewerActivity)), start + l.start, start + l.end)
                    }
                }
            })
            .build()
    }

    /** Links of a PC file: web addresses and file paths. A web document has only its addresses. */
    private val filePaths get() = url == null

    /** A relative path is looked for next to this file, then in the folders above (paths in a repository's docs start at its root). */
    private fun openLink(link: com.neststudio.pocketshell.core.TerminalLinks.Link, ask: Boolean) = PcLinks.open(this, api, link, ask) {
        generateSequence(PcPath.parentOrTop(path)) { PcPath.parentOrTop(it) }.takeWhile { it.isNotEmpty() }.take(LINK_FOLDERS).toList()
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

    /** Rendered markdown (Markwon): wrapped to the screen, links open in the app ([WebLinks]). */
    private suspend fun showMarkdown(text: String) {
        val spanned = withContext(Dispatchers.Default) {
            android.text.SpannableStringBuilder(markwon.toMarkdown(if (filePaths) com.neststudio.pocketshell.core.TerminalLinks.protectMarkdown(text) else text)).also { WebLinks.addToMarkdown(this@FileViewerActivity, it, filePaths) }
        }
        if (markdownRaw) return // switched to the raw text while rendering
        val pad = (resources.displayMetrics.density * 16).toInt()
        val tv = TextView(this).apply {
            textSize = 15f
            setLineSpacing(0f, 1.2f)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_primary))
            setPadding(pad, pad, pad, pad)
        }
        markwon.setParsedMarkdown(tv, spanned)
        tv.movementMethod = null // Markwon set one: it selects the link under a finger; WebLinks does the taps
        tv.isClickable = true
        WebLinks.touch(tv, ::openLink)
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
            WebLinks.touch(this, ::openLink)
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
        lifecycleScope.launch {
            val links = withContext(Dispatchers.Default) { WebLinks.find(text, filePaths) }
            WebLinks.addShown(tv, v, links)
        }
        body.removeAllViews()
        body.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private suspend fun showImage(bytes: ByteArray) {
        val want = path
        val maxSide = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 2
        val bitmap = withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) // fills bounds only (returns null)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        if (want != path) return
        if (bitmap == null) {
            noPreview()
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
        // Swipe left / right for the next / previous image, only at 1x (zoomed in, one finger pans instead).
        val d = resources.displayMetrics.density
        val swipe = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                if (zoomBox.scale > 1f || kotlin.math.abs(dx) < d * 48 || kotlin.math.abs(dx) < kotlin.math.abs(e2.y - start.y) * 1.5f) return false
                showNeighbor(if (dx < 0) 1 else -1)
                return true
            }
        })
        @Suppress("ClickableViewAccessibility") // the ◀ ▶ buttons do the same
        iv.setOnTouchListener { _, ev -> swipe.onTouchEvent(ev) }
        body.removeAllViews()
        body.addView(zoomBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Subtitle: size, plus what the preview adds (line count, image size). */
    private fun toolbarSubtitle(extra: String) {
        val size = intent.getLongExtra(EXTRA_SIZE, -1)
        toolbar.subtitle = listOfNotNull(if (size >= 0) FilePreview.humanSize(size) else null, extra).joinToString(" · ")
    }

    /** Nothing here shows this file: another app on the phone may. */
    private fun noPreview() {
        message(getString(R.string.files_no_preview))
        if (url != null) return
        val pad = (resources.displayMetrics.density * 16).toInt()
        val open = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.files_open_external)
            setOnClickListener { ExternalOpen.open(this@FileViewerActivity, api, path, name, intent.getLongExtra(EXTRA_SIZE, -1), "") }
        }
        body.addView(open, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.END).apply { setMargins(pad, pad, pad, pad) })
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
        private const val EXTRA_URL = "url"
        private const val EXTRA_LINE = "line"
        private const val MENU_DOWNLOAD = 1
        private const val MENU_MARKDOWN = 2

        /** How many folders up a relative path in a file is looked for. */
        private const val LINK_FOLDERS = 5
        private const val MENU_EDIT = 3
        private const val MENU_SAVE = 4
        private const val MENU_CHAT = 5
        private const val MENU_COPY_URL = 6
        private const val MENU_RUN = 7

        fun intent(context: Context, path: String, name: String, size: Long): Intent =
            Intent(context, FileViewerActivity::class.java)
                .putExtra(EXTRA_PATH, path).putExtra(EXTRA_NAME, name).putExtra(EXTRA_SIZE, size)

        /** An image or document at a web address, fetched through the PC. */
        fun webIntent(context: Context, url: String, name: String): Intent =
            Intent(context, FileViewerActivity::class.java).putExtra(EXTRA_URL, url).putExtra(EXTRA_NAME, name).putExtra(EXTRA_SIZE, -1L)

        /**
         * A tap on a PC file: the video player for videos, the music player for music, the page itself for HTML (its source when a line is asked for), the document viewer for HWP / Word / Excel /
         * PowerPoint, an app on the phone for other office documents ([modified] keeps the cached copies current), this viewer for the rest. [line] > 0: a text file opens scrolled to that line.
         */
        fun open(context: Context, path: String, name: String, size: Long, line: Int = 0, modified: String = "") {
            when (ExternalDocs.route(name)) {
                OpenRoute.VIDEO -> context.startActivity(VideoPlayerActivity.intent(context, path, name, size))
                OpenRoute.AUDIO -> context.startActivity(AudioPlayerActivity.intent(context, path, name, size, modified))
                OpenRoute.HTML -> context.startActivity(if (line > 0) intent(context, path, name, size).putExtra(EXTRA_LINE, line)
                    else HtmlViewerActivity.intent(context, path, size))
                OpenRoute.EXTERNAL -> {
                    val activity = context as? AppCompatActivity ?: return
                    val api = (context.applicationContext as PkshellApp).api() ?: return
                    ExternalOpen.open(activity, api, path, name, size, modified)
                }
                OpenRoute.DOCUMENT -> {
                    val activity = context as? AppCompatActivity ?: return
                    val api = (context.applicationContext as PkshellApp).api() ?: return
                    ExternalOpen.download(activity, api, path, name, size, modified, R.string.files_loading) {
                        activity.startActivity(DocViewerActivity.intent(activity, path, name, it))
                    }
                }
                OpenRoute.VIEWER -> context.startActivity(intent(context, path, name, size).putExtra(EXTRA_LINE, line))
            }
        }
    }
}
