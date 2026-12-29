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
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.net.TailscaleControl
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * View-only HWP / HWPX: assets/hwp (rhwp, WebAssembly) draws the pages in a WebView. The document is untrusted, so the
 * WebView gets only the files in [FILES] and the document itself; every other request is refused and never reaches the
 * network. The page reports back through its title only (no JavaScript bridge).
 */
class HwpViewerActivity : AppCompatActivity() {
    private lateinit var file: File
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
        val toolbar = MaterialToolbar(this).apply {
            title = name()
            subtitle = FilePreview.humanSize(file.length())
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
            menu.add(0, MENU_DOWNLOAD, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, MENU_EXTERNAL, 1, R.string.files_open_external).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_DOWNLOAD -> { TailscaleControl.holdForPicker(); save.launch(name()) }
                    MENU_EXTERNAL -> ExternalOpen.openFile(this@HwpViewerActivity, file)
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
        view.loadUrl(BASE + "index.html")
    }

    /** The page's title: hwp:page:<n>:<count> or hwp:error:<reason> (see viewer.js). */
    private fun onState(title: String) {
        val parts = title.split(':')
        if (web == null || parts[0] != "hwp") return
        when (parts.getOrNull(1)) {
            "page" -> {
                position.text = getString(R.string.files_image_position, parts[2].toInt(), parts[3].toInt())
                position.visibility = View.VISIBLE
                web?.visibility = View.VISIBLE
                loading.visibility = View.GONE
            }
            "error" -> body.post { fail(if (parts[2] == "locked") R.string.hwp_locked else R.string.hwp_broken) } // not from its own callback
        }
    }

    private fun fail(text: Int) {
        closeWeb()
        message(getString(text))
    }

    private fun message(text: String): View {
        val pad = (resources.displayMetrics.density * 24).toInt()
        val view = TextView(this).apply {
            this.text = text
            textSize = 14f
            setLineSpacing(0f, 1.15f)
            setTextColor(ContextCompat.getColor(this@HwpViewerActivity, R.color.text_secondary))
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
            val mime = FILES[name]
            if (mime == null) Log.w(TAG, "refused ${request.url.scheme}://${request.url.host}")
            return try {
                when (mime) {
                    null -> refused()
                    else -> ok(mime, if (name == DOCUMENT) file.inputStream() else assets.open("hwp/$name"))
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
            if (view === web) fail(R.string.hwp_crashed)
            return true
        }
    }

    private fun ok(mime: String, data: InputStream) = WebResourceResponse(mime, "utf-8", data)

    private fun refused() = WebResourceResponse("text/plain", "utf-8", 403, "Refused", emptyMap(), "".byteInputStream())

    companion object {
        private const val TAG = "HwpViewer"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_FILE = "file"
        private const val MENU_DOWNLOAD = 1
        private const val MENU_EXTERNAL = 2

        /** A host reserved for app assets (androidx.webkit WebViewAssetLoader): nothing is served there. */
        private const val BASE = "https://appassets.androidplatform.net/hwp/"
        private const val DOCUMENT = "document"
        private val FILES = mapOf(
            "index.html" to "text/html",
            "viewer.css" to "text/css",
            "viewer.js" to "text/javascript",
            "rhwp.js" to "text/javascript",
            "rhwp_bg.wasm" to "application/wasm",
            DOCUMENT to "application/octet-stream",
        )

        /** [path] on the PC, already copied to [file]. */
        fun intent(context: Context, path: String, name: String, file: File): Intent =
            Intent(context, HwpViewerActivity::class.java)
                .putExtra(EXTRA_PATH, path).putExtra(EXTRA_NAME, name).putExtra(EXTRA_FILE, file.path)
    }
}
