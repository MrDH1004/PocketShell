package com.neststudio.pocketshell.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.HtmlPage
import com.neststudio.pocketshell.core.PageLink
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * An HTML file of the PC as a page (0.2.214+). The page is untrusted and may use the internet, so it gets an opaque origin:
 * its scripts can show the PC's files but read only data files beside it ([HtmlPage.mayRead]). The app itself fetches those files (the device token
 * stays in [ApiClient]); there is no JavaScript bridge. Cookies and storage are apart from the 로컬창 (own WebView profile).
 */
class HtmlViewerActivity : AppCompatActivity() {
    private lateinit var api: ApiClient
    private lateinit var first: String
    private lateinit var root: String
    private lateinit var toolbar: MaterialToolbar
    private lateinit var progress: ProgressBar
    private lateinit var body: FrameLayout
    private var web: WebView? = null
    private var dialog: AlertDialog? = null
    private var dialogs = 0
    private var hung = false

    /** Downloads for the page; cancelled when the screen closes. */
    private val loads = Job()
    private val sizes = ConcurrentHashMap<String, Long>()

    /** Behind another screen (e.g. the 로컬창, whose proxy covers every WebView): the page gets nothing. */
    @Volatile private var stopped = false

    /**
     * Set once PC data was handed to a script, for as long as this screen is open (`window.name` outlives a page). From then
     * on only public CDNs are reachable, so the page can not simply send the data to a server of its own.
     */
    @Volatile private var dataRead = false

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) FileTransfers.download(this, api, shownPath(), uri, PcPath.name(shownPath()))
    }

    /** The source was saved: show the page as it is now. */
    private val source = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) web?.reload()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        first = intent.getStringExtra(EXTRA_PATH).orEmpty()
        api = (application as PkshellApp).api() ?: return finish()
        if (first.isEmpty()) return finish()
        root = HtmlPage.root(first)
        sizes[first] = intent.getLongExtra(EXTRA_SIZE, 0)
        toolbar = MaterialToolbar(this).apply {
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
            menu.add(0, MENU_DOWNLOAD, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, MENU_SOURCE, 1, R.string.html_source).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            menu.add(0, MENU_RELOAD, 2, R.string.html_reload).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            if (ChatWith.offered(this@HtmlViewerActivity)) menu.add(0, MENU_CHAT, 3, R.string.chatwith).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_CHAT -> ChatWith.start(this@HtmlViewerActivity, ChatWith.Item.PcFiles(listOf(shownPath())))
                    MENU_DOWNLOAD -> { TailscaleControl.holdForPicker(); save.launch(PcPath.name(shownPath())) }
                    MENU_SOURCE -> source.launch(FileViewerActivity.intent(this@HtmlViewerActivity, shownPath(),
                        PcPath.name(shownPath()), sizes[shownPath()] ?: -1))
                    MENU_RELOAD -> if (web == null || hung) { endRenderer(); recreate() } else web?.reload()
                }
                true
            }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.accent))
        }
        body = FrameLayout(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.density * 2).toInt()))
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(layout)
        layout.applySystemInsets(includeIme = true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val w = web
                if (w != null && !hung && w.canGoBack()) w.goBack() else { finish(); endRenderer() }
            }
        })
        showTitle(first)
        showPage()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showPage() {
        val view = WebView(this)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) WebViewCompat.setProfile(view, PROFILE)
        view.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(false)
            useWideViewPort = true // a page without a viewport tag is laid out wide, then fitted to the screen
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(view, MEMORY_STORAGE, setOf("*"))
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
            WebViewCompat.setWebViewRenderProcessClient(view, object : WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) { hung = true }
                override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) { hung = false }
            })
        }
        view.webViewClient = client
        view.webChromeClient = chrome
        view.setDownloadListener { url, _, _, _, _ ->
            when (val link = HtmlPage.classify(url, root)) {
                is PageLink.PcFile -> if (!stopped) PcLinks.openPcFile(this, api, link.path)
                else -> Toast.makeText(this, R.string.web_no_download, Toast.LENGTH_SHORT).show()
            }
        }
        web = view
        body.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.loadUrl(HtmlPage.url(first, root))
    }

    /** The page on screen (links move to others). */
    private fun shownPath(): String = (web?.url?.let { HtmlPage.classify(it, root) } as? PageLink.Page)?.path ?: first

    private fun showTitle(path: String) {
        toolbar.title = PcPath.name(path)
        toolbar.subtitle = sizes[path]?.takeIf { it > 0 }?.let { FilePreview.humanSize(it) }
    }

    override fun onStart() {
        super.onStart()
        stopped = false
        web?.onResume()
    }

    override fun onStop() {
        stopped = true
        web?.onPause()
        super.onStop()
    }

    override fun onDestroy() {
        loads.cancel()
        dialog?.dismiss()
        closeWeb()
        super.onDestroy()
    }

    /**
     * Ends the page's process. Pages share one, so a script stuck in a loop would otherwise freeze the next HTML file too.
     * Only with a profile of its own: without one the 로컬창 lives in the same process.
     */
    private fun endRenderer() {
        val w = web ?: return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.GET_WEB_VIEW_RENDERER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) {
            WebViewCompat.getWebViewRenderProcess(w)?.terminate()
        }
    }

    private fun closeWeb() {
        val w = web ?: return
        web = null
        body.removeView(w)
        w.destroy()
    }

    private val client = object : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            dialogs = 0
            showTitle(shownPath())
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val link = HtmlPage.classify(url, root)
            if (link is PageLink.Page) return false
            if (!request.isForMainFrame) return request.url.scheme != "https"
            if (!request.hasGesture() || stopped) return true // only a tap opens another screen, not a script
            when (link) {
                is PageLink.PcFile -> PcLinks.openPcFile(this@HtmlViewerActivity, api, link.path)
                is PageLink.Web -> PcLinks.open(this@HtmlViewerActivity, api, com.neststudio.pocketshell.core.TerminalLinks.Link(0, 0, link.url))
                else -> Toast.makeText(this@HtmlViewerActivity, R.string.html_bad_link, Toast.LENGTH_SHORT).show()
            }
            return true
        }

        /** Called on a WebView worker thread. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (stopped) return refused()
            val url = request.url.toString()
            if (!url.startsWith(HtmlPage.ORIGIN)) {
                // Other sites (CDN scripts, fonts, images) load directly, over https, and never as the page itself.
                return when {
                    request.isForMainFrame || request.url.scheme == "http" -> refused()
                    dataRead && request.url.scheme == "https" && !HtmlPage.isStaticCdn(request.url.host) -> refused()
                    else -> null
                }
            }
            val path = HtmlPage.resolve(url, root)
            if (path != null && !request.isForMainFrame && HtmlPage.dataMime(path) != null) return data(path, request.method)
            val mime = path?.let { HtmlPage.mime(it) }
            if (path == null || mime == null || request.method != "GET" || (request.isForMainFrame && !HtmlPage.isPage(path))) {
                Log.w(TAG, "refused ${request.method}")
                return if (request.isForMainFrame) errorPage(getString(R.string.html_bad_link)) else refused()
            }
            return try {
                load(path, mime)
            } catch (e: IOException) {
                Log.w(TAG, "load failed: ${e.javaClass.simpleName}")
                if (request.isForMainFrame) errorPage(errorText(e, path)) else refused()
            } catch (e: CancellationException) {
                refused() // the screen closed
            } catch (e: OutOfMemoryError) {
                if (request.isForMainFrame) errorPage(getString(R.string.html_too_large)) else refused()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "renderer gone, crashed=${detail.didCrash()}")
            if (view === web && !isFinishing) {
                closeWeb()
                val pad = (resources.displayMetrics.density * 24).toInt()
                body.addView(TextView(this@HtmlViewerActivity).apply {
                    setText(R.string.html_crashed)
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    setPadding(pad, pad, pad, pad)
                })
            }
            return true
        }
    }

    /** A data file for a script; refused or missing, the page's fetch / XHR simply fails. */
    private fun data(path: String, method: String): WebResourceResponse {
        if (!HtmlPage.mayRead(path, first) || (method != "GET" && method != "HEAD")) {
            Log.w(TAG, "refused data")
            return refused()
        }
        return try {
            val bytes = fetch(path) { it.readBytes() }
            val mime = HtmlPage.dataMime(path)!!
            dataRead = true
            // "null" is the origin of the sandboxed page itself.
            WebResourceResponse(mime, HtmlPage.charset(bytes, mime), 200, "OK", mapOf("Access-Control-Allow-Origin" to "null",
                "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"),
                (if (method == "HEAD") ByteArray(0) else bytes).inputStream())
        } catch (e: IOException) {
            Log.w(TAG, "data failed: ${e.javaClass.simpleName}")
            refused()
        } catch (e: CancellationException) {
            refused()
        } catch (e: OutOfMemoryError) {
            refused()
        }
    }

    private fun load(path: String, mime: String): WebResourceResponse = fetch(path) { tmp ->
        if (HtmlPage.isPage(path)) sizes[path] = tmp.length()
        if (HtmlPage.isText(mime)) {
            val bytes = tmp.readBytes()
            ok(mime, HtmlPage.charset(bytes, mime), bytes.inputStream())
        } else ok(mime, null, tmp.inputStream()) // still readable once deleted
    }

    /** [path] from the PC through a temporary file (nothing stays on the phone, a large image does not fill memory). */
    private fun <T> fetch(path: String, use: (File) -> T): T {
        val tmp = File.createTempFile("page", null, cacheDir)
        try {
            runBlocking(loads) {
                tmp.outputStream().use { out ->
                    api.download(path, out) { done, total -> if (maxOf(done, total) > HtmlPage.MAX_BYTES) throw TooLargeException() }
                }
            }
            return use(tmp)
        } finally {
            tmp.delete()
        }
    }

    /**
     * No `Access-Control-Allow-Origin`, so scripts can not read the answer; fonts are the exception (browsers load them no
     * other way). `nosniff`: a file only runs or styles as the kind its extension says.
     */
    private fun ok(mime: String, charset: String?, data: InputStream) = WebResourceResponse(mime, charset, 200, "OK",
        buildMap {
            put("Content-Security-Policy", HtmlPage.CSP)
            put("X-Content-Type-Options", "nosniff")
            put("Cache-Control", "no-store")
            if (HtmlPage.isFont(mime)) put("Access-Control-Allow-Origin", "*")
        }, data)

    private fun refused() = WebResourceResponse("text/plain", "utf-8", 403, "Refused", emptyMap(), "".byteInputStream())

    private fun errorText(e: IOException, path: String): String = when {
        e is TooLargeException -> getString(R.string.html_too_large)
        e is ApiException && e.code == 404 -> getString(R.string.html_missing, PcPath.name(path))
        e is ApiException -> getString(R.string.html_refused, e.message.orEmpty())
        else -> getString(R.string.html_offline)
    }

    /** Shown in place of the page, so Back and 새로고침 work as for any page. */
    private fun errorPage(text: String) = WebResourceResponse("text/html", "utf-8", 404, "Not Found",
        mapOf("Content-Security-Policy" to HtmlPage.CSP),
        ("<!doctype html><meta name=viewport content='width=device-width'><body style='font:14px/1.5 sans-serif;margin:24px;" +
            "color:#A3A9B2;background:#0E1013'>" + android.text.TextUtils.htmlEncode(text)).byteInputStream())

    private class TooLargeException : IOException()

    private val chrome = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress.progress = newProgress
            progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.INVISIBLE
        }

        override fun onPermissionRequest(request: PermissionRequest) = request.deny()

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult) = ask(message, result, cancel = false)
        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) = ask(message, result, cancel = true)

        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean {
            result.confirm() // leaving is always allowed
            return true
        }
    }

    /** A page's alert / confirm under the file's name; past [MAX_DIALOGS] per page they answer themselves (alert loops). */
    private fun ask(message: String, result: JsResult, cancel: Boolean): Boolean {
        if (stopped || isFinishing || ++dialogs > MAX_DIALOGS) {
            result.cancel()
            return true
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(PcPath.name(shownPath()))
            .setMessage(message.take(2000))
            .setPositiveButton(R.string.confirm) { _, _ -> result.confirm() }
            .apply { if (cancel) setNegativeButton(R.string.cancel) { _, _ -> result.cancel() } }
            .setOnCancelListener { result.cancel() }
            .show()
        return true
    }

    companion object {
        private const val TAG = "HtmlViewer"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_SIZE = "size"
        private const val MENU_DOWNLOAD = 1
        private const val MENU_SOURCE = 2
        private const val MENU_RELOAD = 3
        private const val MENU_CHAT = 4
        private const val PROFILE = "html"
        private const val MAX_DIALOGS = 5

        /**
         * An opaque origin has no localStorage / sessionStorage / cookies, and touching them throws, which would stop reports
         * that only remember a theme or a tab. They get ones that last until the page is left.
         */
        private const val MEMORY_STORAGE = """(function () {
  class Store {
    getItem(k) { return Object.prototype.hasOwnProperty.call(this, k) ? this[k] : null }
    setItem(k, v) { this[k] = String(v) }
    removeItem(k) { delete this[k] }
    clear() { Object.keys(this).forEach(k => delete this[k]) }
    key(i) { const k = Object.keys(this)[i]; return k === undefined ? null : k }
    get length() { return Object.keys(this).length }
  }
  for (const name of ['localStorage', 'sessionStorage']) {
    try { window[name] } catch (e) { Object.defineProperty(window, name, { value: new Store(), configurable: true }) }
  }
  try { document.cookie } catch (e) { Object.defineProperty(document, 'cookie', { get: () => '', set: () => {}, configurable: true }) }
})()"""

        fun intent(context: Context, path: String, size: Long): Intent =
            Intent(context, HtmlViewerActivity::class.java).putExtra(EXTRA_PATH, path).putExtra(EXTRA_SIZE, size)
    }
}
