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
import android.widget.TextView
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
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Read-only preview of a PC file: text (UTF-8 / CP949), image or PDF; anything else offers a download. */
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
            setNavigationOnClickListener { finish() }
            menu.add(0, MENU_DOWNLOAD, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_DOWNLOAD -> { com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); save.launch(name) }
                    MENU_MARKDOWN -> toggleMarkdown()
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
        root.applySystemInsets(includeIme = false)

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
        if (FilePreview.isMarkdown(name)) {
            toolbar.menu.add(0, MENU_MARKDOWN, 0, R.string.files_markdown_raw).setIcon(R.drawable.ic_code)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            showMarkdown(text)
        } else showRawText(text)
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

        fun intent(context: Context, path: String, name: String, size: Long): Intent =
            Intent(context, FileViewerActivity::class.java)
                .putExtra(EXTRA_PATH, path).putExtra(EXTRA_NAME, name).putExtra(EXTRA_SIZE, size)
    }
}
