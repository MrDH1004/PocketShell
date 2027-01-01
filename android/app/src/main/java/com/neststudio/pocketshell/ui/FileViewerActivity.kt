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
import com.neststudio.pocketshell.core.EditDrafts
import com.neststudio.pocketshell.core.EditRefusal
import com.neststudio.pocketshell.core.EditSession
import com.neststudio.pocketshell.core.Sha256
import com.neststudio.pocketshell.core.TextEdit
import com.neststudio.pocketshell.core.ViewerMode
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

        mode = ViewerMode(FilePreview.isMarkdown(name))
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
                    MENU_MARKDOWN -> switchTo { mode.toggleSource() }
                    MENU_EDIT -> startEdit()
                    MENU_VIEW -> switchTo { mode.view() }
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
            addView(unsavedBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        root.applySystemInsets(includeIme = true)
        // From the editor back to the view; leaving with unsaved edits asks first.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val line = topLine()
                when (mode.back(dirty())) {
                    ViewerMode.Back.VIEW -> showMode(line)
                    ViewerMode.Back.ASK -> confirmLeave()
                    ViewerMode.Back.CLOSE -> finish()
                }
            }
        })
        savedInstanceState?.getString(STATE_MODE)?.let { mode = ViewerMode(mode.markdown, ViewerMode.Mode.valueOf(it)) }
        restoredLine = savedInstanceState?.getFloat(STATE_LINE, -1f)?.takeIf { it >= 0 }
        drafts.purge(System.currentTimeMillis())
        if (savedInstanceState?.containsKey(STATE_DRAFT) == true && restoreDraft(savedInstanceState)) return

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
        if (isFinishing) draftKey?.let(drafts::delete)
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
        loadedBytes = bytes
        shownText = text
        val line = intent.getIntExtra(EXTRA_LINE, 0)
        val restored = restoredLine
        when {
            // The editor was open, without changes, when Android dropped the screen.
            mode.mode == ViewerMode.Mode.EDIT -> { mode.view(); showMode(restored ?: 0f); startEdit(restored ?: 0f) }
            restored != null -> showMode(restored)
            line > 0 -> {
                if (mode.mode == ViewerMode.Mode.RENDERED) mode.toggleSource() // a line was asked for: the text, where lines are numbered
                showMode(0f)
                scrollToLine(line - 1f, above = 0.25f)
            }
            else -> showMode(0f)
        }
    }

    /** Rendered page, text or editor, and what the toolbar offers in each. */
    private var mode = ViewerMode(false)
    private var mdView: MdView? = null
    private var restoredLine: Float? = null

    private fun dirty(): Boolean = edit?.let { syncEdit(); it.dirty } == true

    /** What the views show: the text being edited, or the file's. */
    private fun currentText(): String = edit?.current ?: shownText.orEmpty()

    private fun switchTo(change: () -> Unit) {
        val line = topLine()
        if (mode.mode != ViewerMode.Mode.EDIT && viewMoved()) leftEditorAt = -1 // the next view starts unscrolled, the reader did move
        syncEdit()
        change()
        showMode(line)
    }

    /** Shows [mode]'s view with source line [line] (0-based, with a fraction) at the top. */
    private fun showMode(line: Float) {
        syncMenu()
        if (mode.mode != ViewerMode.Mode.EDIT) {
            editor?.let { getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
        }
        when (mode.mode) {
            ViewerMode.Mode.RENDERED -> showMarkdown(currentText(), line)
            ViewerMode.Mode.TEXT -> { showRawText(currentText()); scrollToLine(line) }
            ViewerMode.Mode.EDIT -> showEditor(line)
        }
    }

    private fun syncMenu() {
        for (id in listOf(MENU_EDIT, MENU_VIEW, MENU_SAVE, MENU_MARKDOWN)) toolbar.menu.removeItem(id)
        fun add(id: Int, title: Int, icon: Int) = toolbar.menu.add(0, id, 0, title).setIcon(icon).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        // Editing: not for a session shared with this phone (the PC refuses guests anyway).
        for (b in mode.buttons(canEdit = url == null && (application as PkshellApp).pairing()?.share == null)) when (b) {
            ViewerMode.Button.EDIT -> add(MENU_EDIT, R.string.edit_file, R.drawable.ic_edit)
            ViewerMode.Button.VIEW -> add(MENU_VIEW, R.string.edit_view, R.drawable.ic_visibility)
            ViewerMode.Button.SAVE -> add(MENU_SAVE, R.string.edit_save, R.drawable.ic_check)
            ViewerMode.Button.SOURCE -> add(MENU_MARKDOWN, R.string.files_markdown_raw, R.drawable.ic_code)
            ViewerMode.Button.RENDERED -> add(MENU_MARKDOWN, R.string.files_markdown_rendered, R.drawable.ic_visibility)
        }
        unsavedBar.visibility = if (mode.unsavedBar(edit?.dirty == true)) View.VISIBLE else View.GONE
    }

    /** "저장 안 됨" over a view that shows edits the PC does not have yet. */
    private val unsavedBar by lazy {
        val d = resources.displayMetrics.density
        LinearLayout(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(context, R.color.ink_2))
            setPadding((d * 16).toInt(), 0, (d * 4).toInt(), 0)
            addView(TextView(context).apply {
                setText(R.string.edit_unsaved_bar)
                textSize = 13f
                setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.attention))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(com.google.android.material.button.MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                setText(R.string.edit_save)
                setOnClickListener { save(force = false) }
            })
        }
    }

    /** The source line at the top of what is shown now (0-based, with a fraction). */
    private fun topLine(): Float = when (mode.mode) {
        ViewerMode.Mode.RENDERED -> mdView?.topLine() ?: 0f
        ViewerMode.Mode.EDIT -> editor?.let { lineAt(it, it.scrollY) } ?: 0f
        ViewerMode.Mode.TEXT -> rawText()?.let { (scroll, tv) -> lineAt(tv, scroll.scrollY) } ?: 0f
    }

    // Neither the text view nor the editor wraps: a layout line is a source line.
    private fun lineAt(tv: TextView, y: Int): Float {
        val layout = tv.layout ?: return 0f
        if (y <= 0) return 0f
        val i = layout.getLineForVertical(y - tv.paddingTop)
        val h = (layout.getLineBottom(i) - layout.getLineTop(i)).coerceAtLeast(1)
        return i + ((y - tv.paddingTop - layout.getLineTop(i)).toFloat() / h).coerceIn(0f, 0.99f)
    }

    private fun yOf(tv: TextView, line: Float): Int {
        val layout = tv.layout ?: return 0
        if (line <= 0f) return 0
        val i = line.toInt().coerceIn(0, layout.lineCount - 1)
        return tv.paddingTop + layout.getLineTop(i) + ((layout.getLineBottom(i) - layout.getLineTop(i)) * (line - i).coerceIn(0f, 1f)).toInt()
    }

    private fun rawText(): Pair<ScrollView, TextView>? {
        val scroll = body.getChildAt(0) as? ScrollView ?: return null
        val tv = ((scroll.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? HorizontalScrollView)?.getChildAt(0) as? TextView ?: return null
        return scroll to tv
    }

    /** Scrolls the text so [line] (0-based) is at the top, or [above] of the screen below it, once it is laid out. */
    private fun scrollToLine(line: Float, above: Float = 0f) {
        val (scroll, tv) = rawText() ?: return
        scroll.post {
            scroll.scrollTo(0, (yOf(tv, line) - (scroll.height * above).toInt()).coerceAtLeast(0))
            rawLandedAt = scroll.scrollY
        }
    }

    /** The bytes loaded (editing starts from these and sends their SHA-256 as the expected version). */
    private var loadedBytes: ByteArray? = null
    private var edit: EditSession? = null
    private var editor: EditText? = null
    private var saving = false

    private fun startEdit(line: Float = topLine()) {
        if (edit != null) { mode.edit(); return showMode(line) } // the edits so far go on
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
        mode.edit()
        showMode(line)
    }

    /** Where the editor was when the view took its place, and the line the view then showed. */
    private var leftEditorAt = -1

    private fun showEditor(line: Float) {
        val s = edit ?: return
        val kept = editor
        val et = kept ?: newEditor(s.current).also { editor = it }
        toolbarSubtitle(getString(R.string.edit_mode, if (s.file.bom) "UTF-8 BOM" else "UTF-8", s.file.lineEnding.name))
        // The view was only looked at, not scrolled: exactly where the cursor was. Else the line being read.
        val back = leftEditorAt.takeIf { kept != null && it >= 0 && !viewMoved() }
        body.removeAllViews()
        body.addView(et, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        et.requestFocus()
        et.post {
            val y = back ?: yOf(et, line)
            if (back == null) et.layout?.let { l -> et.setSelection(l.getLineStart(kotlin.math.ceil(line).toInt().coerceIn(0, l.lineCount - 1))) }
            // After the cursor has been brought into view.
            et.post { et.scrollTo(et.scrollX, y.coerceAtMost(maxOf(0, (et.layout?.height ?: 0) + et.paddingTop + et.paddingBottom - et.height))) }
        }
    }

    /** Where the text view was put; elsewhere means the reader scrolled it. */
    private var rawLandedAt = -1
    private fun viewMoved(): Boolean = mdView?.takeIf { it.parent != null }?.moved ?: (rawText()?.first?.scrollY != rawLandedAt && rawLandedAt >= 0)

    private fun newEditor(text: String): EditText {
        val pad = (resources.displayMetrics.density * 12).toInt()
        return EditText(this).apply {
            typeface = TerminalFont.of(com.neststudio.pocketshell.data.UiPrefs(this@FileViewerActivity).fontId).typeface(this@FileViewerActivity)
            textSize = 13f
            setLineSpacing(0f, 1.15f)
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setHorizontallyScrolling(true)
            background = null
            setPadding(pad, pad, pad, pad)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(text)
            setTextColor(androidx.core.content.ContextCompat.getColor(this@FileViewerActivity, R.color.text_primary))
            if (mode.markdown) MdSourceColors(this)
        }
    }

    private val drafts by lazy { EditDrafts(File(filesDir, "edit-drafts")) }
    private var draftKey: String? = null

    /** Android may drop this screen in the background: the mode, the place and unsaved edits come back with it. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (shownText == null) return // not a text, or not loaded yet
        outState.putString(STATE_MODE, mode.mode.name)
        outState.putFloat(STATE_LINE, topLine())
        val s = edit
        val base = loadedBytes
        if (s == null || base == null || !dirty()) return
        val key = draftKey ?: java.util.UUID.randomUUID().toString().also { draftKey = it }
        if (drafts.write(key, base, s.current)) outState.putString(STATE_DRAFT, key)
        else android.util.Log.w("FileViewer", "unsaved edits not kept")
    }

    /** False when the draft is gone: the file is loaded as usual. */
    private fun restoreDraft(state: Bundle): Boolean {
        val key = state.getString(STATE_DRAFT) ?: return false
        val draft = drafts.read(key) ?: return false
        val file = TextEdit.decode(draft.base) ?: return false
        draftKey = key
        loadedBytes = draft.base
        shownText = file.text
        edit = EditSession(file).apply { current = draft.text }
        showMode(restoredLine ?: 0f)
        return true
    }

    /** Copies the editor's text into the edit state. */
    private fun syncEdit() {
        val s = edit ?: return
        if (mode.mode == ViewerMode.Mode.EDIT) editor?.let { s.current = it.text.toString() }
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
        syncMenu()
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

    /** The file's text as loaded or last saved. */
    private var shownText: String? = null

    /** Links of a PC file: web addresses and file paths. A web document has only its addresses. */
    private val filePaths get() = url == null

    /** A relative path is looked for next to this file, then in the folders above (paths in a repository's docs start at its root). */
    private fun openLink(link: com.neststudio.pocketshell.core.TerminalLinks.Link, ask: Boolean) = PcLinks.open(this, api, link, ask) {
        generateSequence(PcPath.parentOrTop(path)) { PcPath.parentOrTop(it) }.takeWhile { it.isNotEmpty() }.take(LINK_FOLDERS).toList()
    }

    /** Rendered markdown ([MdView]); one that cannot be drawn (nested too deep) shows its text instead. */
    private fun showMarkdown(text: String, line: Float) {
        keepEditorPlace()
        val v = mdView ?: MdView(this, filePaths, ::openLink).also { mdView = it }
        toolbarSubtitle(getString(R.string.files_lines, text.count { it == '\n' } + 1))
        body.removeAllViews()
        body.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        v.show(lifecycleScope, text, line) {
            if (mode.mode == ViewerMode.Mode.RENDERED) switchTo { mode.toggleSource() }
        }
    }

    private fun keepEditorPlace() {
        editor?.takeIf { it.parent != null }?.let { leftEditorAt = it.scrollY }
    }

    private fun showRawText(text: String) {
        keepEditorPlace()
        rawLandedAt = -1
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
        private const val MENU_VIEW = 8
        private const val STATE_MODE = "mode"
        private const val STATE_LINE = "line"
        private const val STATE_DRAFT = "draft"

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
