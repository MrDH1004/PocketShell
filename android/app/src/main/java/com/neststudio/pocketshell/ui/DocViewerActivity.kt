package com.neststudio.pocketshell.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ExternalDocs
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.net.TailscaleControl
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * View-only documents in a WebView, one asset folder per kind ([ExternalDocs.viewer]): hwp (rhwp, WebAssembly), word
 * (docx-preview), excel (SheetJS), slides (pptx-renderer). The document is untrusted, so the WebView gets only the files
 * of that folder, the shared ones in common and the document itself; every other request is refused and never reaches the network. The page reports
 * back through its title only (no JavaScript bridge).
 */
class DocViewerActivity : AppCompatActivity() {
    private lateinit var file: File
    private lateinit var folder: String
    private lateinit var bundled: List<String>
    private lateinit var body: FrameLayout
    private lateinit var position: TextView
    private lateinit var loading: View
    private var web: WebView? = null

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val api = (application as PkshellApp).api()
        if (uri != null && api != null) FileTransfers.download(this, api, intent.getStringExtra(EXTRA_PATH).orEmpty(), uri, name())
    }

    private fun name() = intent.getStringExtra(EXTRA_NAME).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        file = File(intent.getStringExtra(EXTRA_FILE).orEmpty())
        if (!file.isFile) { // the cache was cleared meanwhile
            finish()
            return
        }
        folder = ExternalDocs.viewer(name()) ?: return finish()
        bundled = listOf(folder, "common").flatMap { dir -> assets.list(dir).orEmpty().map { "$dir/$it" } }
        val toolbar = MaterialToolbar(this).apply {
            title = name()
            subtitle = FilePreview.humanSize(file.length())
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
            menu.add(0, MENU_DOWNLOAD, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, MENU_EXTERNAL, 1, R.string.files_open_external).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            if (ChatWith.offered(this@DocViewerActivity)) menu.add(0, MENU_CHAT, 2, R.string.chatwith).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_CHAT -> ChatWith.start(this@DocViewerActivity, ChatWith.Item.PcFiles(listOf(intent.getStringExtra(EXTRA_PATH).orEmpty())))
                    MENU_DOWNLOAD -> { TailscaleControl.holdForPicker(); save.launch(name()) }
                    MENU_EXTERNAL -> ExternalOpen.openFile(this@DocViewerActivity, file)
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
        showDocument()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showDocument() {
        val d = resources.displayMetrics.density
        val view = WebView(this).apply {
            visibility = View.INVISIBLE // the loading text shows until the page count is known
            setBackgroundColor(Color.DKGRAY)
            settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true // [client] answers everything already; this also covers what it is not asked about
                setGeolocationEnabled(false)
                builtInZoomControls = true
                displayZoomControls = false
                textZoom = 100
                minimumFontSize = 1 // small print is laid out at its own size, then zoomed
                minimumLogicalFontSize = 1
                if (folder == "word") { // laid out at the paper's width, zoomed out to fit
                    useWideViewPort = true
                    loadWithOverviewMode = true
                }
            }
            webViewClient = client
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView, title: String) = onState(title)
            }
        }
        web = view
        position = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = d * 14
                setColor(0x99000000.toInt())
            }
            setPadding((d * 12).toInt(), (d * 4).toInt(), (d * 12).toInt(), (d * 4).toInt())
            visibility = View.GONE
        }
        loading = message(getString(R.string.files_loading))
        body.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(position, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (d * 16).toInt() })
        view.loadUrl("$BASE$folder/index.html")
    }

    /** The page's title: doc:page:<n>:<count>, doc:ready (no page numbers) or doc:error:<reason> (see each viewer.js). */
    private fun onState(title: String) {
        val parts = title.split(':')
        if (web == null || parts[0] != "doc") return
        when (parts.getOrNull(1)) {
            "page" -> {
                position.text = getString(R.string.files_image_position, parts[2].toInt(), parts[3].toInt())
                position.visibility = View.VISIBLE
                reveal()
            }
            "ready" -> reveal()
            "error" -> body.post { fail(if (parts[2] == "locked") R.string.doc_locked else R.string.doc_broken) } // not from its own callback
        }
    }

    private fun reveal() {
        web?.visibility = View.VISIBLE
        loading.visibility = View.GONE
    }

    private fun fail(text: Int) {
        closeWeb()
        message(getString(text))
        val pad = (resources.displayMetrics.density * 16).toInt()
        val open = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(R.string.files_open_external)
            setOnClickListener { ExternalOpen.openFile(this@DocViewerActivity, file) }
        }
        body.addView(open, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END).apply { setMargins(pad, pad, pad, pad) })
    }

    private fun message(text: String): View {
        val pad = (resources.displayMetrics.density * 24).toInt()
        val view = TextView(this).apply {
            this.text = text
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setTextColor(ContextCompat.getColor(this@DocViewerActivity, R.color.text_secondary))
            setPadding(pad, pad, pad, pad)
        }
        body.removeAllViews()
        body.addView(view)
        return view
    }

    private fun closeWeb() {
        val w = web ?: return
        web = null
        body.removeView(w)
        w.destroy()
    }

    override fun onDestroy() {
        closeWeb()
        super.onDestroy()
    }

    private val client = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val name = request.url.toString().removePrefix(BASE)
            return try {
                when (name) {
                    "$folder/$DOCUMENT" -> ok("application/octet-stream", file.inputStream())
                    in bundled -> ok(MIME[name.substringAfterLast('.')] ?: "application/octet-stream", assets.open(name))
                    else -> {
                        Log.w(TAG, "refused ${request.url.scheme}://${request.url.host}")
                        refused()
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, name, e)
                refused()
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true // never leaves the page

        /** Out of memory in the page's own process: this screen says so, the app goes on. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "renderer gone, crashed=${detail.didCrash()}")
            if (view === web) fail(R.string.doc_crashed)
            return true
        }
    }

    /** Pages carry their own policy (a meta tag); this one is for the Excel worker, which inherits none. */
    private fun ok(mime: String, data: InputStream) = WebResourceResponse(mime, "utf-8", 200, "OK",
        if (mime == MIME["js"]) mapOf("Content-Security-Policy" to "default-src 'none'; script-src 'self'") else emptyMap(), data)

    private fun refused() = WebResourceResponse("text/plain", "utf-8", 403, "Refused", emptyMap(), "".byteInputStream())

    companion object {
        private const val TAG = "DocViewer"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_FILE = "file"
        private const val MENU_DOWNLOAD = 1
        private const val MENU_EXTERNAL = 2
        private const val MENU_CHAT = 3

        /** A host reserved for app assets (androidx.webkit WebViewAssetLoader): nothing is served there. */
        private const val BASE = "https://appassets.androidplatform.net/"
        private const val DOCUMENT = "document"
        private val MIME = mapOf("html" to "text/html", "css" to "text/css", "js" to "text/javascript", "wasm" to "application/wasm")

        /** [path] on the PC, already copied to [file]. */
        fun intent(context: Context, path: String, name: String, file: File): Intent =
            Intent(context, DocViewerActivity::class.java)
                .putExtra(EXTRA_PATH, path).putExtra(EXTRA_NAME, name).putExtra(EXTRA_FILE, file.path)
    }
}
