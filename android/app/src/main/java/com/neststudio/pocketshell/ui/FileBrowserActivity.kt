package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.BatchFiles
import com.neststudio.pocketshell.core.Crumbs
import com.neststudio.pocketshell.core.FileCategory
import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FileClipboard
import com.neststudio.pocketshell.core.FileKinds
import com.neststudio.pocketshell.core.FileOpResult
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.FolderHistory
import com.neststudio.pocketshell.core.FolderPlaces
import com.neststudio.pocketshell.core.FileSort
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.ProjectAgent
import com.neststudio.pocketshell.core.RelativeTime
import com.neststudio.pocketshell.data.FolderPlacesStore
import com.neststudio.pocketshell.data.UiPrefs
import com.google.android.material.bottomsheet.BottomSheetDialog
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import java.time.ZoneId
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONException
import java.io.IOException
import java.time.Instant

/**
 * Project file browser: the session folder on the PC and its subfolders (not above it). Breadcrumbs jump to any
 * parent, back / forward go through visited folders, search filters the folder by name, sort is remembered. Tap a
 * folder to open it, a file to preview it (a .bat / .cmd runs on the PC); long-press for the command sheet (open, new session here, view, download,
 * rename, copy, cut, delete, select, copy path/name). Toolbar: upload a phone file here.
 *
 * The top arrow closes it from any folder; the phone's back goes back a step (or up). [sessionIntent] and
 * [pcBrowserIntent] open it where it was left.
 *
 * PC mode ([pcIntent]): starts at "내 PC" (well-known folders and drives, path "") and may go anywhere; a folder can
 * be opened as a new session there (terminal or an AI CLI), handed back to the caller as the result.
 */
class FileBrowserActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var root: String
    private lateinit var current: String
    private lateinit var adapter: ArrayAdapter<FileEntry>
    private lateinit var crumbsView: LinearLayout
    private lateinit var crumbScroll: HorizontalScrollView
    private lateinit var summaryView: TextView
    private lateinit var prefs: UiPrefs
    private var all: List<FileEntry> = emptyList()
    private var query = ""
    private var sort = FileSort.NAME
    private var sortReverse = false
    private lateinit var messageView: TextView
    private lateinit var swipe: SwipeRefreshLayout
    private var pendingDownload: FileEntry? = null
    private var pcMode = false
    /** PC mode started to pick a folder (예약 작업): "이 폴더 선택" returns the path. */
    private var pickOnly = false
    /** PC mode started to pick files (챗 첨부): a tap on one, or 첨부 on the selected ones, returns [RESULT_FILES]. */
    private var pickFiles = false
    /** PC mode at "내 PC": the place behind each shown name. */
    private var placePaths: Map<String, String> = emptyMap()
    private var agents: List<ProjectAgent>? = null
    private lateinit var toolbar: MaterialToolbar
    /** Names selected in the current folder (selection mode while not empty, or while [picking]). */
    private val selected = linkedSetOf<String>()
    /** Selection mode entered from the toolbar: stays on with nothing selected. */
    private var picking = false
    private var pcId = ""
    private lateinit var list: ListView
    /** Where this browser's last folder is kept (one per session, one for the whole PC); null = opened at a given folder. */
    private var rememberKey: String? = null
    /** The session's own folder; [root] can be another one when the shell moved since the last visit. */
    private var sessionRoot = ""
    /** The last visit's place, until it is shown. */
    private var returning: FolderPlaces.Place? = null
    /** Folder whose entries are listed now. */
    private var loaded: String? = null
    /** What the PC can compress and extract; null (nothing offered) until it answered, and on an older one. */
    private var archives: com.neststudio.pocketshell.core.ArchiveSupport? = null
    private lateinit var archiveJobs: ArchiveJobsBar
    private var baseTitle: CharSequence? = null
    private lateinit var pasteBar: View
    private lateinit var pasteText: TextView
    private val history = FolderHistory()
    private lateinit var navBack: View
    private lateinit var navForward: View
    private lateinit var navUp: View

    private val atTop get() = pcMode && current.isEmpty()
    private val selecting get() = picking || selected.isNotEmpty()

    private val pickUpload = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) upload(uris)
    }
    private val saveDownload = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val e = pendingDownload
        pendingDownload = null
        if (uri != null && e != null) FileTransfers.download(this, api, PcPath.child(current, e.name), uri, e.name)
    }
    /** Several files or a folder on Android 8–9: the user picks a folder once and everything is saved into it. */
    private var pendingDownloads: List<FileTransfers.Item> = emptyList()
    private val saveDownloadsTo = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val items = pendingDownloads
        pendingDownloads = emptyList()
        if (tree != null && items.isNotEmpty()) FileTransfers.downloadAll(this, api, items, tree)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_files)
        WideScreen.limitWidth(findViewById(R.id.list), 840)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = false)

        // From an archive job's notification: that PC, at the folder with the result.
        intent.getStringExtra(EXTRA_PC_ID)?.let { id -> (application as PkshellApp).run { if (store.get(id) != null) select(id) } }
        val apiClient = (application as PkshellApp).api()
        pcMode = intent.getBooleanExtra(EXTRA_PC, false)
        pickOnly = pcMode && intent.getBooleanExtra(EXTRA_PICK, false)
        pickFiles = pcMode && intent.getBooleanExtra(EXTRA_PICK_FILES, false)
        root = if (pcMode) "" else intent.getStringExtra(EXTRA_ROOT).orEmpty()
        if (apiClient == null || (!pcMode && root.isEmpty())) {
            Toast.makeText(this, R.string.files_no_folder, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        api = apiClient
        rememberKey = intent.getStringExtra(EXTRA_REMEMBER)?.let { "${(application as PkshellApp).pairing()?.id}/$it" }
        sessionRoot = root
        val saved = savedInstanceState?.getString(STATE_PATH)
        if (saved != null) root = savedInstanceState.getString(STATE_ROOT) ?: root
        current = saved?.takeIf { pcMode || PcPath.inside(it, root) } ?: intent.getStringExtra(EXTRA_AT) ?: root
        if (saved == null) lastPlace()
        history.restore(savedInstanceState?.getStringArrayList(STATE_BACK), savedInstanceState?.getStringArrayList(STATE_FORWARD))

        toolbar = findViewById(R.id.toolbar)
        toolbar.subtitle = intent.getStringExtra(EXTRA_TITLE)
        if (pcMode) toolbar.setTitle(if (pickFiles) R.string.pc_pick_files else R.string.pc_browser)
        baseTitle = toolbar.title
        pcId = (application as PkshellApp).pairing()?.id.orEmpty()
        toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        toolbar.setNavigationOnClickListener { if (selecting) clearSelection() else finish() }
        prefs = UiPrefs(this)
        sort = FileSort.of(prefs.fileSort)
        sortReverse = prefs.fileSortReverse
        val search = SearchView(this).apply {
            queryHint = getString(R.string.files_search)
            setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(q: String) = true
                override fun onQueryTextChange(q: String): Boolean {
                    val next = q.trim()
                    if (next == this@FileBrowserActivity.query) return true
                    this@FileBrowserActivity.query = next
                    render() // this folder at once; subfolders follow (searchSubfolders)
                    searchSubfolders()
                    return true
                }
            })
        }
        toolbar.menu.add(0, MENU_SEARCH, 0, R.string.files_search).setIcon(R.drawable.ic_search).apply {
            actionView = search
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS or android.view.MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW)
        }
        toolbar.menu.add(0, MENU_SORT, 1, R.string.files_sort).setIcon(R.drawable.ic_sort)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_SELECT, 2, R.string.files_select_many).setIcon(R.drawable.ic_checklist)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_UPLOAD, 2, R.string.files_upload).setIcon(R.drawable.ic_upload)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_NEW_FOLDER, 3, R.string.files_new_folder).setIcon(R.drawable.ic_new_folder)
        toolbar.menu.add(0, MENU_NEW_FILE, 3, R.string.files_new_file).setIcon(R.drawable.ic_add)
        toolbar.menu.add(0, MENU_REFRESH, 4, R.string.refresh)
        if (rememberKey != null && !pcMode) toolbar.menu.add(0, MENU_HOME, 5, R.string.files_session_folder)
        if (pcMode && !pickFiles) {
            toolbar.menu.add(0, MENU_OPEN_HERE, 0, if (pickOnly) R.string.pc_pick_folder else R.string.pc_open_here).setIcon(R.drawable.ic_new_terminal_here)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        // Selection mode (long-press an entry): Explorer basics on the selected items.
        fun selectAction(id: Int, label: Int, icon: Int, always: Boolean) =
            toolbar.menu.add(1, id, 10 + id, label).setIcon(icon)
                .setShowAsAction(if (always) android.view.MenuItem.SHOW_AS_ACTION_ALWAYS else android.view.MenuItem.SHOW_AS_ACTION_NEVER)
        toolbar.menu.add(1, MENU_DOWNLOAD, 16, R.string.files_download).setIcon(R.drawable.ic_download)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        if (chatOffered) selectAction(MENU_CHAT, if (pickFiles) R.string.pc_pick_attach else R.string.chatwith, R.drawable.ic_chat, pickFiles)
        selectAction(MENU_COPY, R.string.files_copy, R.drawable.ic_copy, true)
        selectAction(MENU_CUT, R.string.files_cut, R.drawable.ic_cut, true)
        selectAction(MENU_DELETE, R.string.files_delete, R.drawable.ic_delete, true)
        selectAction(MENU_RENAME, R.string.files_rename, R.drawable.ic_edit, false)
        selectAction(MENU_COMPRESS, R.string.arc_compress, R.drawable.ic_archive, false)
        selectAction(MENU_MORE, R.string.files_more, R.drawable.ic_more_vert, false)
        selectAction(MENU_SELECT_ALL, R.string.files_select_all, R.drawable.ic_check, false)
        toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                MENU_OPEN_HERE -> chooseLaunch(current)
                MENU_SORT -> chooseSort()
                MENU_SELECT -> { picking = true; updateMode() }
                MENU_UPLOAD -> { com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); pickUpload.launch(arrayOf("*/*")) }
                MENU_NEW_FOLDER -> newFolder()
                MENU_NEW_FILE -> newFile()
                MENU_REFRESH -> load()
                MENU_HOME -> { if (!PcPath.inside(sessionRoot, root)) root = sessionRoot; open(sessionRoot) }
                MENU_DOWNLOAD -> downloadSelected()
                MENU_CHAT -> selectedEntries().filter { !it.dir }.map { pathOf(it) }.let { paths ->
                    clearSelection()
                    if (pickFiles) pickedFiles(paths) else ChatWith.start(this, ChatWith.Item.PcFiles(paths))
                }
                MENU_COPY -> toClipboard(cut = false)
                MENU_CUT -> toClipboard(cut = true)
                MENU_DELETE -> confirmDelete()
                MENU_RENAME -> selectedEntries().singleOrNull()?.let { rename(it) }
                MENU_COMPRESS -> compress()
                MENU_MORE -> selectedEntries().singleOrNull()?.let { e -> clearSelection(); fileActions(e) }
                MENU_SELECT_ALL -> {
                    for (i in 0 until adapter.count) adapter.getItem(i)?.let { e -> selected.add(e.name) }
                    updateMode()
                }
            }
            true
        }
        pasteBar = findViewById(R.id.pasteBar)
        pasteText = findViewById(R.id.pasteText)
        findViewById<View>(R.id.pasteCancel).setOnClickListener {
            FileClipboard.clear()
            updatePasteBar()
        }
        findViewById<View>(R.id.pasteHere).setOnClickListener { paste() }

        navBack = findViewById(R.id.navBack)
        navForward = findViewById(R.id.navForward)
        navUp = findViewById(R.id.navUp)
        navBack.setOnClickListener { history.back(current)?.let { go(it) } }
        navForward.setOnClickListener { history.forward(current)?.let { go(it) } }
        navUp.setOnClickListener { parentOf(current)?.let { open(it) } }
        crumbsView = findViewById(R.id.crumbs)
        crumbScroll = findViewById(R.id.crumbScroll)
        summaryView = findViewById(R.id.summary)
        messageView = findViewById(R.id.message)
        swipe = findViewById(R.id.swipe)
        swipe.setOnRefreshListener { load() }

        adapter = object : ArrayAdapter<FileEntry>(this, R.layout.item_file, android.R.id.text1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                val e = getItem(position) ?: return v
                val icon = v.findViewById<ImageView>(R.id.icon)
                val cat = FileKinds.category(e)
                val on = e.name in selected
                icon.setImageResource(if (on) R.drawable.ic_check else iconFor(cat))
                icon.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(context, if (on || cat == FileCategory.FOLDER) R.color.accent else R.color.text_secondary),
                )
                v.setBackgroundResource(if (on) R.drawable.bg_row_selected else R.drawable.bg_row)
                // A search hit is named by its path under this folder: name on top, its folder below.
                val folder = com.neststudio.pocketshell.core.FileSearchResult.folderOf(e.name)
                v.findViewById<TextView>(android.R.id.text1).text = e.name.substringAfterLast('\\')
                v.findViewById<TextView>(android.R.id.text2).text =
                    if (folder.isEmpty()) describe(e) else "$folder · ${describe(e)}"
                return v
            }
        }
        list = findViewById(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val e = adapter.getItem(pos) ?: return@setOnItemClickListener
            when {
                selecting -> toggle(e)
                e.dir -> open(pathOf(e))
                pickFiles -> pickedFiles(listOf(pathOf(e)))
                runs(e) -> runBatch(pathOf(e))
                else -> preview(e)
            }
        }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            val e = adapter.getItem(pos) ?: return@setOnItemLongClickListener true
            if (selecting) toggle(e) else fileActions(e)
            true
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val previous = if (selecting) null else history.back(current)
                when {
                    selecting -> clearSelection()
                    previous != null -> go(previous)
                    else -> goUpOrFinish()
                }
            }
        })
        archiveJobs = ArchiveJobsBar(this, api, pcId, findViewById(R.id.archiveJobs)) { dir -> if (dir.trimEnd('\\').equals(current.trimEnd('\\'), ignoreCase = true)) load() }
        load()
    }

    override fun onResume() {
        super.onResume()
        if (::archiveJobs.isInitialized) archiveJobs.resume()
        if (::pasteBar.isInitialized) updatePasteBar() // copied or cut in another browser screen
        // Back from the lock screen or another app the listing may have failed while the network (Tailscale) was off:
        // load again now, and once more whenever the phone's network changes while this screen is shown.
        // Back from a .bat that ran: it may have made or removed files here.
        if (loadFailed || ranBatch) load()
        ranBatch = false
        watchNetwork(true)
    }

    /** Starts where this browser was left the last time (its session's, or the PC's). */
    private fun lastPlace() {
        val place = rememberKey?.let { FolderPlacesStore(this).get(it) } ?: return
        if (!pcMode) root = FolderPlaces.rootFor(place, root) ?: return
        current = place.path
        returning = place
    }

    private fun rememberPlace() {
        val key = rememberKey ?: return
        if (loaded != current) return // not shown (no connection, or gone): keep the last good one
        // Search hits are not this folder's list: only the folder is kept.
        val i = if (query.isEmpty()) list.firstVisiblePosition else 0
        val name = if (query.isEmpty() && i < adapter.count) adapter.getItem(i)?.name.orEmpty() else ""
        val offset = if (query.isEmpty()) list.getChildAt(0)?.top ?: 0 else 0
        FolderPlacesStore(this).put(key, FolderPlaces.Place(current, root, name, i, offset, System.currentTimeMillis()))
    }

    /** The remembered folder can't be opened any more: the nearest one above it that can, with a note. */
    private fun remembersGone(): Boolean {
        val place = returning ?: return false
        val up = parentOf(current) ?: sessionRoot.takeIf { !PcPath.same(it, current) } ?: return false
        if (parentOf(current) == null) root = sessionRoot
        if (current == place.path) Toast.makeText(this, getString(R.string.files_place_gone, PcPath.name(place.path)), Toast.LENGTH_LONG).show()
        current = up
        load()
        return true
    }

    override fun onPause() {
        if (::list.isInitialized) rememberPlace()
        watchNetwork(false)
        if (::archiveJobs.isInitialized) archiveJobs.pause()
        super.onPause()
    }

    private var loadFailed = false
    private var networkWatch: android.net.ConnectivityManager.NetworkCallback? = null

    private fun watchNetwork(on: Boolean) {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        networkWatch?.let { cm.unregisterNetworkCallback(it) }
        networkWatch = null
        if (!on) return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            private var first = true // registering reports the current network once: not a change
            override fun onAvailable(network: android.net.Network) {
                if (first) { first = false; return }
                runOnUiThread { if (loadFailed && !isFinishing) load() }
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        networkWatch = cb
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::current.isInitialized) {
            outState.putString(STATE_PATH, current)
            outState.putString(STATE_ROOT, root)
        }
        val (b, f) = history.save()
        outState.putStringArrayList(STATE_BACK, b)
        outState.putStringArrayList(STATE_FORWARD, f)
    }

    /** Full PC path of a shown entry (at "내 PC" the place's own path). */
    private fun pathOf(e: FileEntry): String = if (atTop) placePaths[e.name] ?: e.name else PcPath.child(current, e.name)

    private fun describe(e: FileEntry): String {
        if (atTop) return placePaths[e.name].orEmpty()
        val time = runCatching { RelativeTime.format(Instant.parse(e.modified), Instant.now(), ZoneId.systemDefault()) }.getOrDefault("")
        return if (e.dir) time else listOf(FilePreview.humanSize(e.size), time).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** Breadcrumbs: root > a > b; every segment except the last jumps there. */
    private fun renderCrumbs() {
        crumbsView.removeAllViews()
        val crumbs = if (pcMode) Crumbs.ofPc(current, getString(R.string.pc_browser_top)) else Crumbs.of(current, root)
        val d = resources.displayMetrics.density
        crumbs.forEachIndexed { i, (label, path) ->
            if (i > 0) {
                crumbsView.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron_right)
                    imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.text_muted))
                }, LinearLayout.LayoutParams((d * 16).toInt(), (d * 16).toInt()))
            }
            val last = i == crumbs.lastIndex
            crumbsView.addView(TextView(this).apply {
                text = label
                textSize = 14f
                maxLines = 1
                setTextColor(ContextCompat.getColor(context, if (last) R.color.text_primary else R.color.text_secondary))
                if (last) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((d * 8).toInt(), 0, (d * 8).toInt(), 0)
                if (!last) {
                    setBackgroundResource(R.drawable.bg_row)
                    setOnClickListener { open(path) }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (d * 32).toInt()))
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private var searchJob: kotlinx.coroutines.Job? = null

    /** Subfolder search result for the query it was made for; [searchError] when it failed. */
    private var found: Pair<String, com.neststudio.pocketshell.core.FileSearchResult>? = null
    private var searchError: Pair<String, String>? = null

    /**
     * 찾기 in this folder and all its subfolders (on the PC), [SEARCH_DELAY_MS] after typing stops; a newer query
     * cancels the one on its way. Until it answers (or when it fails, e.g. an older PC) this folder's names are shown.
     */
    private fun searchSubfolders() {
        searchJob?.cancel()
        found = null
        searchError = null
        val q = query
        if (q.isEmpty() || atTop) return
        val dir = current
        searchJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(SEARCH_DELAY_MS)
            val error = try {
                val r = api.searchFiles(dir, q)
                if (q == query && dir == current) { found = q to r; render() }
                return@launch
            } catch (e: ApiException) {
                if (e.code == 404 && e.body.isEmpty()) getString(R.string.files_search_host_old) else e.message.orEmpty()
            } catch (e: IOException) {
                e.message ?: e.javaClass.simpleName
            } catch (e: JSONException) {
                e.message.orEmpty()
            }
            if (q == query && dir == current) { searchError = q to error; render() }
        }
    }

    /** Applies search + sort to the loaded folder and updates the summary line. */
    private fun render() {
        val result = found?.takeIf { it.first == query && query.isNotEmpty() && !atTop }?.second
        if (result != null) {
            adapter.clear()
            adapter.addAll(result.hits) // nearest folders first (as the PC found them)
            val n = result.hits.size
            summaryView.text = getString(when {
                result.more -> R.string.files_search_more
                result.timedOut -> R.string.files_search_timeout
                else -> R.string.files_search_results
            }, n)
            if (n == 0) {
                messageView.setText(R.string.files_no_match)
                messageView.visibility = View.VISIBLE
            } else messageView.visibility = View.GONE
            return
        }
        val matching = all.filter { query.isEmpty() || it.name.contains(query, ignoreCase = true) }
        val shown = if (atTop) matching else sort.apply(matching, sortReverse) // places keep the host's order (folders, then drives)
        adapter.clear()
        adapter.addAll(shown)
        val dirs = all.count { it.dir }
        summaryView.text = when {
            query.isEmpty() -> getString(R.string.files_summary, dirs, all.size - dirs)
            atTop -> getString(R.string.files_summary_filtered, shown.size, all.size)
            searchError?.first == query -> getString(R.string.files_search_failed, searchError!!.second, shown.size)
            else -> getString(R.string.files_searching, shown.size)
        }
        if (shown.isEmpty()) {
            messageView.setText(if (all.isEmpty()) R.string.files_empty else R.string.files_no_match)
            messageView.visibility = View.VISIBLE
        } else {
            messageView.visibility = View.GONE
        }
    }

    /** Sort dialog: pick an order (its natural direction); tapping the current one, or 순서 뒤집기, flips it. */
    private fun chooseSort() {
        val modes = FileSort.entries
        val labels = modes.map { m ->
            val name = getString(when (m) {
                FileSort.NAME -> R.string.files_sort_name
                FileSort.MODIFIED -> R.string.files_sort_modified
                FileSort.SIZE -> R.string.files_sort_size
                FileSort.TYPE -> R.string.files_sort_type
            })
            if (m == sort && sortReverse) getString(R.string.files_sort_reversed, name) else name
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.files_sort)
            .setSingleChoiceItems(labels, modes.indexOf(sort)) { dialog, which ->
                val picked = modes[which]
                setSort(picked, if (picked == sort) !sortReverse else false)
                dialog.dismiss()
            }
            .setNeutralButton(R.string.files_sort_flip) { _, _ -> setSort(sort, !sortReverse) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun setSort(mode: FileSort, reverse: Boolean) {
        sort = mode
        sortReverse = reverse
        prefs.fileSort = mode.id
        prefs.fileSortReverse = reverse
        render()
    }

    /** Folder above [path] this browser may show, or null at its top. */
    private fun parentOf(path: String): String? =
        if (pcMode) path.takeIf { it.isNotEmpty() }?.let { PcPath.parentOrTop(it) } else PcPath.parentWithin(path, root)

    private fun goUpOrFinish() {
        val parent = parentOf(current)
        if (parent != null) open(parent) else finish()
    }

    /** Opens [path] as a new step: back returns here. */
    private fun open(path: String) {
        history.visit(current, path)
        go(path)
    }

    /** Shows [path] without touching the history (back / forward). */
    private fun go(path: String) {
        current = path
        returning = null
        picking = false
        selected.clear()
        // A name filter is for one folder: going elsewhere with it would hide the new folder's items.
        toolbar.menu.findItem(MENU_SEARCH)?.collapseActionView()
        query = ""
        searchJob?.cancel()
        found = null
        searchError = null
        load()
    }

    private fun updateNav() {
        fun View.on(enabled: Boolean) { isEnabled = enabled; alpha = if (enabled) 1f else 0.35f }
        navBack.on(history.canBack)
        navForward.on(history.canForward)
        navUp.on(parentOf(current) != null)
    }

    private fun load() {
        renderCrumbs()
        updateNav()
        updateMode()
        swipe.isRefreshing = true
        val dir = current
        lifecycleScope.launch {
            if (archives == null && !pickOnly && !pickFiles) {
                try {
                    archives = api.archiveSupport()
                    updateMode()
                } catch (e: IOException) {
                    // the listing below says what is wrong; asked again with the next folder
                } catch (e: JSONException) {
                }
            }
        }
        lifecycleScope.launch {
            try {
                if (atTop) {
                    val places = api.places()
                    placePaths = places.associate { it.name to it.path }
                    all = places.map { FileEntry(it.name, true, 0, "") }
                } else {
                    all = api.listFiles(current).entries
                }
                loadFailed = false
                loaded = dir
                render()
                returning?.takeIf { dir == current }?.let { p ->
                    if (dir == p.path) {
                        val i = (0 until adapter.count).firstOrNull { adapter.getItem(it)?.name == p.top } ?: p.index
                        list.setSelectionFromTop(i.coerceIn(0, maxOf(0, adapter.count - 1)), p.offset)
                    }
                    returning = null
                }
            } catch (e: ApiException) {
                if (!(e.code == 404 && e.body.isEmpty()) && e.code in GONE && dir == current && remembersGone()) return@launch
                val old = if (atTop) R.string.pc_host_old else R.string.files_host_old
                showMessage(if (e.code == 404 && e.body.isEmpty()) getString(old) else e.message.orEmpty())
            } catch (e: IOException) {
                loadFailed = true
                com.neststudio.pocketshell.DiagLog.add("files: load failed: ${e.javaClass.simpleName}: ${e.message}")
                showMessage(getString(R.string.files_load_failed, e.message.orEmpty()))
            } catch (e: JSONException) {
                showMessage(getString(R.string.files_load_failed, e.message.orEmpty()))
            } finally {
                swipe.isRefreshing = false
            }
        }
    }

    private fun showMessage(text: String) {
        all = emptyList()
        summaryView.text = ""
        adapter.clear()
        messageView.text = text
        messageView.visibility = View.VISIBLE
    }

    /** A .bat / .cmd: a tap runs it on the PC, except while picking something for another screen. */
    private fun runs(e: FileEntry) = !e.dir && !pickOnly && !pickFiles && BatchFiles.isBatch(e.name) && BatchRunner.offered(this)

    private var ranBatch = false

    private fun runBatch(path: String) {
        ranBatch = true
        BatchRunner.run(this, api, path)
    }

    private fun preview(e: FileEntry) {
        if (archives?.canExtract(e.name) == true) return startActivity(ArchiveActivity.intent(this, PcPath.child(current, e.name), e.size, e.modified))
        FileViewerActivity.open(this, PcPath.child(current, e.name), e.name.substringAfterLast('\\'), e.size, modified = e.modified)
    }

    /** Bottom action sheet for a long-pressed entry. */
    private fun fileActions(e: FileEntry) {
        val sheet = BottomSheetDialog(this)
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (d * 8).toInt(), 0, (d * 16).toInt())
        }
        box.addView(TextView(this).apply {
            text = e.name
            textSize = 16f
            maxLines = 2
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding((d * 24).toInt(), (d * 12).toInt(), (d * 24).toInt(), (d * 4).toInt())
        })
        box.addView(TextView(this).apply {
            text = describe(e)
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            setPadding((d * 24).toInt(), 0, (d * 24).toInt(), (d * 12).toInt())
        })
        fun action(icon: Int, label: Int, run: () -> Unit) {
            val row = layoutInflater.inflate(R.layout.item_sheet_action, box, false)
            row.findViewById<ImageView>(R.id.actionIcon).setImageResource(icon)
            row.findViewById<TextView>(R.id.actionLabel).setText(label)
            row.setOnClickListener { sheet.dismiss(); run() }
            box.addView(row)
        }
        val path = pathOf(e)
        if (e.dir) {
            action(R.drawable.ic_folder_open, R.string.files_open) { open(path) }
            if (pcMode && !pickFiles) action(R.drawable.ic_new_terminal_here, if (pickOnly) R.string.pc_pick_folder else R.string.pc_open_here) { chooseLaunch(path) }
        } else {
            if (runs(e)) action(R.drawable.ic_play, R.string.batch_run) { runBatch(path) }
            action(R.drawable.ic_visibility, if (runs(e)) R.string.files_view_content else R.string.files_view) { preview(e) }
            if ('\\' in e.name) action(R.drawable.ic_folder_open, R.string.files_go_to_folder) { open(PcPath.parentOrTop(path)) }
            if (chatOffered && !pickOnly && !pickFiles) action(R.drawable.ic_chat, R.string.chatwith) { ChatWith.start(this, ChatWith.Item.PcFiles(listOf(path))) }
            action(R.drawable.ic_download, R.string.files_download) { startDownload(e) }
        }
        if (e.dir) {
            // Add inside the pressed folder (it is opened, then the name is asked).
            action(R.drawable.ic_new_folder, R.string.files_new_folder_in) { open(path); newFolder() }
            action(R.drawable.ic_add, R.string.files_new_file_in) { open(path); newFile() }
            if (canPaste()) action(R.drawable.ic_paste, R.string.files_paste_into) { paste(path) }
        }
        if (!atTop) { // "내 PC" places are not files to rename, copy or delete
            if (e.dir) action(R.drawable.ic_download, R.string.files_download) { selectOnly(e); downloadSelected() }
            action(R.drawable.ic_edit, R.string.files_rename) { rename(e) }
            action(R.drawable.ic_copy, R.string.files_duplicate) { duplicate(e) }
            action(R.drawable.ic_copy, R.string.files_copy) { selectOnly(e); toClipboard(cut = false) }
            action(R.drawable.ic_cut, R.string.files_cut) { selectOnly(e); toClipboard(cut = true) }
            if (archives != null) action(R.drawable.ic_archive, R.string.arc_compress) { selectOnly(e); compress() }
            action(R.drawable.ic_delete, R.string.files_delete) { selectOnly(e); confirmDelete() }
            action(R.drawable.ic_check, R.string.files_select) { toggle(e) }
            action(R.drawable.ic_file, R.string.files_more) { details(e) }
        }
        action(R.drawable.ic_copy, R.string.files_copy_path) { copy(path) }
        action(R.drawable.ic_copy, R.string.files_copy_name) { copy(e.name) }
        // Many commands: the sheet scrolls instead of cutting the last ones off on a short screen.
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
        sheet.show()
    }

    private fun selectOnly(e: FileEntry) {
        selected.clear()
        selected.add(e.name)
    }

    private fun toggle(e: FileEntry) {
        if (!selected.remove(e.name)) selected.add(e.name)
        updateMode()
    }

    private fun clearSelection() {
        picking = false
        selected.clear()
        updateMode()
    }

    private fun selectedEntries(): List<FileEntry> = all.filter { it.name in selected }

    private fun selectedPaths(): List<String> = selected.map { PcPath.child(current, it) }

    /** Toolbar for the mode (browsing or selection), the selection marks and the paste bar. */
    private fun updateMode() {
        val n = selected.size
        val menu = toolbar.menu
        menu.setGroupVisible(1, selecting)
        // Entered from the toolbar with nothing picked yet: only "select all" applies.
        for (id in intArrayOf(MENU_DOWNLOAD, MENU_COPY, MENU_CUT, MENU_DELETE)) menu.findItem(id)?.isVisible = n > 0
        menu.findItem(MENU_RENAME)?.isVisible = n == 1
        menu.findItem(MENU_COMPRESS)?.isVisible = n > 0 && archives != null
        menu.findItem(MENU_CHAT)?.isVisible = selectedEntries().any { !it.dir }
        menu.findItem(MENU_MORE)?.isVisible = n == 1
        menu.findItem(MENU_SEARCH)?.let { it.isVisible = !selecting || it.isActionViewExpanded }
        menu.findItem(MENU_SORT)?.isVisible = !selecting
        menu.findItem(MENU_REFRESH)?.isVisible = !selecting
        menu.findItem(MENU_HOME)?.isVisible = !selecting
        menu.findItem(MENU_SELECT)?.isVisible = !selecting && !atTop
        menu.findItem(MENU_UPLOAD)?.isVisible = !selecting && !atTop
        menu.findItem(MENU_NEW_FOLDER)?.isVisible = !selecting && !atTop
        menu.findItem(MENU_NEW_FILE)?.isVisible = !selecting && !atTop
        menu.findItem(MENU_OPEN_HERE)?.isVisible = !selecting && !atTop
        toolbar.title = if (selecting) getString(R.string.files_selected, n) else baseTitle
        toolbar.setNavigationIcon(if (selecting) R.drawable.ic_close else R.drawable.ic_arrow_back)
        toolbar.navigationContentDescription = getString(if (selecting) R.string.files_select_done else R.string.back)
        adapter.notifyDataSetChanged()
        updatePasteBar()
    }

    private fun updatePasteBar() {
        val show = !FileClipboard.isEmpty && FileClipboard.pcId == pcId && !atTop && !selecting
        pasteBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val n = FileClipboard.paths.size
            pasteText.text = getString(if (FileClipboard.cut) R.string.files_clip_cut else R.string.files_clip_copied, n)
        }
    }

    private fun toClipboard(cut: Boolean) {
        FileClipboard.put(pcId, selectedPaths(), cut)
        clearSelection()
    }

    private fun canPaste() = !FileClipboard.isEmpty && FileClipboard.pcId == pcId && !atTop

    /** Pastes the copied / cut items into [dest] (default: this folder). */
    private fun paste(dest: String = current) {
        val clip = FileClipboard
        if (clip.cut && clip.allIn(dest)) {
            Toast.makeText(this, R.string.files_clip_same_folder, Toast.LENGTH_SHORT).show()
            return
        }
        val paths = clip.paths
        val cut = clip.cut
        Toast.makeText(this, R.string.files_pasting, Toast.LENGTH_SHORT).show()
        runOp({ api.fileOp(if (cut) "move" else "copy", paths, dest = dest) }) { r ->
            if (cut) FileClipboard.clear() // moved: the old paths are gone (a copy can be pasted again, as in Explorer)
            getString(R.string.files_pasted, r.done)
        }
    }

    private fun confirmDelete() {
        val paths = selectedPaths()
        if (paths.isEmpty()) return
        val message = if (paths.size == 1) getString(R.string.files_delete_one, selected.first())
        else getString(R.string.files_delete_many, paths.size)
        AlertDialog.Builder(this)
            .setTitle(R.string.files_delete_title)
            .setMessage(message)
            .setPositiveButton(R.string.files_delete_confirm) { _, _ ->
                clearSelection()
                runOp({ api.fileOp("delete", paths) }) { r -> getString(R.string.files_deleted, r.done) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 압축: name and format, then a job on the PC; the archive appears in this folder. */
    private fun compress() {
        val formats = archives?.create.orEmpty()
        val paths = selectedPaths()
        if (paths.isEmpty() || formats.isEmpty()) return
        val dir = current
        val name = com.neststudio.pocketshell.core.ArchiveNames.suggest(dir, selected.toList(), all.firstOrNull { it.name == selected.first() })
        ArchiveDialogs.compress(this, name, formats) { chosen, format ->
            clearSelection()
            lifecycleScope.launch {
                try {
                    api.compress(paths, dir, chosen, format)
                    archiveJobs.watch()
                } catch (e: IOException) {
                    opFailed(e.message.orEmpty(), getString(R.string.arc_failed, getString(R.string.arc_compress)))
                }
            }
        }
    }

    private fun rename(e: FileEntry) {
        askName(R.string.files_rename, e.name, selectStem = !e.dir) { name ->
            if (name == e.name) return@askName
            clearSelection()
            runOp({ api.fileOp("rename", listOf(PcPath.child(current, e.name)), name = name) }) { null }
        }
    }

    private fun newFolder() {
        val dir = current
        askName(R.string.files_new_folder, getString(R.string.files_new_folder), selectStem = false) { name ->
            runOp({ api.fileOp("mkdir", emptyList(), dest = dir, name = name) }) { null }
        }
    }

    /** An empty file in this folder (an empty upload: an existing name is refused, not overwritten). */
    private fun newFile() {
        val dir = current
        askName(R.string.files_new_file, getString(R.string.files_new_file_default), selectStem = true) { name ->
            runOp({
                try {
                    api.upload(dir, name, ByteArray(0).toRequestBody(null), overwrite = false)
                    FileOpResult(1, listOf(PcPath.child(dir, name)), emptyList())
                } catch (e: ApiException) {
                    if (e.code != 409) throw e
                    FileOpResult(0, emptyList(), listOf(getString(R.string.files_exists, name)))
                }
            }) { getString(R.string.files_created, name) }
        }
    }

    /** A copy next to the original ("이름 - 복사본"; the host picks a free name). */
    private fun duplicate(e: FileEntry) {
        val dir = current
        runOp({ api.fileOp("copy", listOf(PcPath.child(dir, e.name)), dest = dir) }) { getString(R.string.files_duplicated, e.name) }
    }

    private fun details(e: FileEntry) {
        val path = pathOf(e)
        val modified = runCatching {
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.parse(e.modified))
        }.getOrDefault(e.modified)
        val lines = buildList {
            add(getString(R.string.files_detail_kind, getString(if (e.dir) R.string.files_kind_folder else R.string.files_kind_file)))
            if (!e.dir) add(getString(R.string.files_detail_size, FilePreview.humanSize(e.size), e.size))
            if (modified.isNotEmpty()) add(getString(R.string.files_detail_modified, modified))
            add(getString(R.string.files_detail_path, path))
        }
        AlertDialog.Builder(this)
            .setTitle(e.name)
            .setMessage(lines.joinToString(NL))
            .setPositiveButton(R.string.confirm, null)
            .setNeutralButton(R.string.files_copy_path) { _, _ -> copy(path) }
            .show()
    }

    /** Name dialog; [selectStem] selects the name without its extension (renaming a file). */
    private fun askName(title: Int, initial: String, selectStem: Boolean, done: (String) -> Unit) {
        val d = resources.displayMetrics.density
        val input = android.widget.EditText(this).apply {
            setText(initial)
            hint = getString(R.string.files_name_hint)
            isSingleLine = true
            val dot = initial.lastIndexOf('.')
            if (selectStem && dot > 0) setSelection(0, dot) else selectAll()
        }
        val box = android.widget.FrameLayout(this).apply {
            setPadding((d * 24).toInt(), (d * 8).toInt(), (d * 24).toInt(), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(R.string.confirm) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) done(name)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    /**
     * Runs a file operation, then reloads the folder. [success] gives the toast text (null = none); items that
     * failed are listed in a dialog.
     */
    private fun runOp(block: suspend () -> FileOpResult, success: (FileOpResult) -> String?) {
        val dir = current
        swipe.isRefreshing = true
        lifecycleScope.launch {
            try {
                val r = block()
                success(r)?.let { if (r.done > 0) Toast.makeText(this@FileBrowserActivity, it, Toast.LENGTH_SHORT).show() }
                if (r.errors.isNotEmpty() && !isFinishing) {
                    AlertDialog.Builder(this@FileBrowserActivity)
                        .setTitle(R.string.files_op_failed)
                        .setMessage(r.errors.take(20).joinToString("\n"))
                        .setPositiveButton(R.string.confirm, null)
                        .show()
                }
            } catch (e: ApiException) {
                val text = if (e.code == 404 && e.body.isEmpty()) getString(R.string.files_op_host_old) else e.message.orEmpty()
                opFailed(text)
            } catch (e: IOException) {
                opFailed(getString(R.string.retry_connect_hint) + ErrorText.cause(this@FileBrowserActivity, "${e.javaClass.simpleName}: ${e.message}"))
            } catch (e: JSONException) {
                opFailed(e.message.orEmpty())
            } finally {
                swipe.isRefreshing = false
                if (dir == current) load()
            }
        }
    }

    private fun opFailed(text: String, title: String = getString(R.string.files_op_failed)) {
        if (isFinishing) return
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }

    /** PC mode: 터미널 or an AI CLI found on the PC, then back to the session list, which opens it. */
    private val chatOffered by lazy { ChatWith.offered(this) }

    private fun pickedFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        setResult(RESULT_OK, Intent().putStringArrayListExtra(RESULT_FILES, ArrayList(paths)))
        finish()
    }

    private fun chooseLaunch(path: String) {
        if (path.isEmpty()) return
        if (pickOnly) { // a folder for another screen (예약 작업): just the path
            setResult(RESULT_OK, Intent().putExtra(RESULT_PATH, path))
            finish()
            return
        }
        lifecycleScope.launch {
            val found = agents ?: try {
                api.projectOptions().agents
            } catch (e: ApiException) {
                emptyList()
            } catch (e: IOException) {
                emptyList()
            } catch (e: JSONException) {
                emptyList()
            }.also { agents = it }
            if (isFinishing) return@launch
            val labels = (listOf(getString(R.string.pc_open_terminal)) + found.map { it.name }).toTypedArray()
            AlertDialog.Builder(this@FileBrowserActivity)
                .setTitle(getString(R.string.pc_open_title, PcPath.name(path)))
                .setItems(labels) { _, which ->
                    setResult(RESULT_OK, Intent().putExtra(RESULT_PATH, path).putExtra(RESULT_AGENT, found.getOrNull(which - 1)?.id))
                    finish()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun copy(text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("path", text))
        Toast.makeText(this, R.string.files_copied, Toast.LENGTH_SHORT).show()
    }

    /**
     * Download button in selection mode: one file asks where to save it; several files or folders go to the Download
     * folder, a folder with everything under it (structure kept). With a folder, the count and size are confirmed first.
     */
    private fun downloadSelected() {
        val chosen = selectedEntries()
        if (chosen.isEmpty()) return
        clearSelection()
        if (chosen.size == 1 && !chosen[0].dir) {
            startDownload(chosen[0])
            return
        }
        val base = current
        val hasDir = chosen.any { it.dir }
        lifecycleScope.launch {
            if (hasDir) Toast.makeText(this@FileBrowserActivity, R.string.files_download_scanning, Toast.LENGTH_SHORT).show()
            val items = try {
                FileTransfers.plan(api, base, chosen)
            } catch (e: FileTransfers.TooMany) {
                if (!isFinishing) AlertDialog.Builder(this@FileBrowserActivity).setTitle(R.string.files_download)
                    .setMessage(getString(R.string.files_download_too_many, FileTransfers.MAX_FILES))
                    .setPositiveButton(R.string.confirm, null).show()
                return@launch
            } catch (e: IOException) {
                showError(getString(R.string.files_download_failed), "${e.javaClass.simpleName}: ${e.message}")
                return@launch
            }
            if (isFinishing) return@launch
            if (items.isEmpty()) {
                Toast.makeText(this@FileBrowserActivity, R.string.files_download_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val start = {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    FileTransfers.downloadAll(this@FileBrowserActivity, api, items, null)
                } else {
                    pendingDownloads = items
                    com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); saveDownloadsTo.launch(null)
                }
            }
            if (!hasDir) start()
            else AlertDialog.Builder(this@FileBrowserActivity)
                .setTitle(R.string.files_download)
                .setMessage(getString(R.string.files_download_confirm, items.size, FilePreview.humanSize(items.sumOf { it.size })))
                .setPositiveButton(R.string.files_download) { _, _ -> start() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun startDownload(e: FileEntry) {
        pendingDownload = e
        com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); saveDownload.launch(e.name)
    }

    /**
     * Uploads the picked files one after another into the current folder; asks per file before overwriting. The bar's
     * 취소 cancels the call (the host deletes the half-sent temp file) and skips the files after it.
     */
    private fun upload(uris: List<Uri>) {
        val dir = current
        val many = uris.size > 1
        var done = 0
        val progress = UploadProgress(uris.size)
        val job = lifecycleScope.launch {
            val failed = mutableListOf<String>()
            try {
                for ((index, uri) in uris.withIndex()) {
                    val (name, size) = queryNameAndSize(uri)
                    if (name == null) { failed += getString(R.string.files_upload_no_name); continue }
                    progress.start(name, index, size)
                    var overwrite = false
                    while (true) {
                        try {
                            api.upload(dir, name, uriBody(uri, size, progress), overwrite)
                            done++
                            break
                        } catch (e: ApiException) {
                            if (e.code == 409 && !overwrite && askOverwrite(name)) { overwrite = true; continue }
                            if (e.code != 409) failed += "$name: ${e.message.orEmpty()}"
                            break
                        } catch (e: IOException) {
                            failed += "$name: ${e.javaClass.simpleName}: ${e.message}"
                            break
                        } catch (e: SecurityException) {
                            failed += "$name: ${e.message.orEmpty()}"
                            break
                        }
                    }
                }
            } finally {
                progress.finish() // also on 취소 or leaving the screen
            }
            if (done > 0) {
                val msg = if (many) getString(R.string.files_uploaded_many, done) else getString(R.string.files_uploaded, queryNameAndSize(uris[0]).first.orEmpty())
                Toast.makeText(this@FileBrowserActivity, msg, Toast.LENGTH_SHORT).show()
                if (dir == current) load()
            }
            if (failed.isNotEmpty()) showError(getString(R.string.files_upload_failed), failed.joinToString(NL))
        }
        findViewById<View>(R.id.uploadCancel).setOnClickListener {
            if (!job.isActive) return@setOnClickListener
            job.cancel()
            val msg = if (done > 0) getString(R.string.files_upload_cancelled_many, done) else getString(R.string.files_upload_cancelled)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            if (done > 0 && dir == current) load()
        }
    }

    private suspend fun askOverwrite(name: String): Boolean = suspendCancellableCoroutine { cont ->
        if (isFinishing) { cont.resume(false); return@suspendCancellableCoroutine }
        val d = AlertDialog.Builder(this)
            .setMessage(getString(R.string.files_overwrite_confirm, name))
            .setPositiveButton(R.string.files_overwrite) { _, _ -> if (cont.isActive) cont.resume(true) }
            .setNegativeButton(R.string.cancel) { _, _ -> if (cont.isActive) cont.resume(false) }
            .setOnCancelListener { if (cont.isActive) cont.resume(false) }
            .show()
        cont.invokeOnCancellation { d.dismiss() }
    }

    /** Streams the picked document; reopened on each write so a retry on another host address works. */
    private fun uriBody(uri: Uri, size: Long, progress: UploadProgress): RequestBody = object : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = size
        override fun writeTo(sink: BufferedSink) {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("파일을 열 수 없습니다")
            progress.sent(0)
            input.source().use { src ->
                val buf = okio.Buffer()
                var total = 0L
                while (true) {
                    val n = src.read(buf, UPLOAD_CHUNK)
                    if (n < 0) break
                    sink.write(buf, n)
                    total += n
                    progress.sent(total)
                }
            }
        }
    }

    /**
     * The upload panel above the list: file name, percent, bar and bytes sent (with "i/n개" for several files).
     * [sent] comes from the network thread; the panel is redrawn on the main thread at most every [UPLOAD_TICK_MS].
     */
    private inner class UploadProgress(private val count: Int) {
        private val bar = findViewById<View>(R.id.uploadBar)
        private val nameView = findViewById<TextView>(R.id.uploadName)
        private val percentView = findViewById<TextView>(R.id.uploadPercent)
        private val indicator = findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.uploadProgress)
        private val bytesView = findViewById<TextView>(R.id.uploadBytes)
        private var index = 0
        private var size = -1L
        @Volatile private var bytes = 0L
        private var lastDraw = 0L
        private val draw = Runnable { render() }

        fun start(name: String, index: Int, size: Long) {
            this.index = index
            this.size = size
            bytes = 0
            nameView.text = name
            if (bar.visibility != View.VISIBLE) {
                bar.visibility = View.VISIBLE
                bar.alpha = 0f
                bar.translationY = 24 * resources.displayMetrics.density
                bar.animate().alpha(1f).translationY(0f).setDuration(240).start()
            }
            indicator.setProgressCompat(0, false)
            render()
        }

        fun sent(total: Long) {
            bytes = total
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastDraw < UPLOAD_TICK_MS && total != size) return
            lastDraw = now
            bar.removeCallbacks(draw)
            bar.post(draw)
        }

        private fun render() {
            val b = bytes
            val known = size > 0
            // Unknown size (some providers do not report it): a moving bar and the bytes sent so far.
            indicator.isIndeterminate = !known
            if (known) {
                val permille = (b * 1000 / size).toInt().coerceIn(0, 1000)
                indicator.setProgressCompat(permille, true)
                percentView.text = "${permille / 10}%"
            } else {
                percentView.text = ""
            }
            val total = if (known) FilePreview.humanSize(size) else "?"
            bytesView.text = if (count > 1) getString(R.string.files_upload_bytes_many, FilePreview.humanSize(b), total, index + 1, count)
                else getString(R.string.files_upload_bytes, FilePreview.humanSize(b), total)
        }

        fun finish() {
            bar.removeCallbacks(draw)
            bar.animate().alpha(0f).setDuration(200).withEndAction { bar.visibility = View.GONE }.start()
        }
    }

    private fun queryNameAndSize(uri: Uri): Pair<String?, Long> {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else -1L
                return name to size
            }
        }
        return uri.lastPathSegment to -1L
    }

    private fun showError(title: String, reason: String) {
        if (isFinishing) return
        AlertDialog.Builder(this).setTitle(title)
            .setMessage(getString(R.string.retry_connect_hint) + ErrorText.cause(this, reason))
            .setPositiveButton(R.string.confirm, null).show()
    }

    companion object {
        private const val EXTRA_ROOT = "root"
        private const val EXTRA_TITLE = "title"
        private const val STATE_PATH = "path"
        private const val STATE_ROOT = "root"
        private const val EXTRA_REMEMBER = "remember"
        /** Not there, no access, not readable. */
        private val GONE = setOf(400, 403, 404)
        private const val STATE_BACK = "back"
        private const val STATE_FORWARD = "forward"
        private const val MENU_UPLOAD = 1
        private const val UPLOAD_CHUNK = 64 * 1024L
        private const val UPLOAD_TICK_MS = 100L
        private const val MENU_REFRESH = 2
        private const val MENU_SEARCH = 3
        private const val SEARCH_DELAY_MS = 400L
        private const val MENU_SORT = 4
        private const val MENU_OPEN_HERE = 5
        private const val MENU_NEW_FOLDER = 6
        private const val MENU_COPY = 7
        private const val MENU_CUT = 8
        private const val MENU_DELETE = 9
        private const val MENU_RENAME = 10
        private const val MENU_MORE = 11
        private const val MENU_SELECT_ALL = 12
        private const val MENU_DOWNLOAD = 13
        private const val MENU_NEW_FILE = 14
        private const val MENU_SELECT = 15
        private const val MENU_CHAT = 16
        private const val MENU_HOME = 17
        private const val MENU_COMPRESS = 18
        private const val EXTRA_PC_ID = "pcId"
        private const val EXTRA_AT = "at"

        fun iconFor(c: FileCategory): Int = when (c) {
            FileCategory.FOLDER -> R.drawable.ic_folder
            FileCategory.CODE -> R.drawable.ic_code
            FileCategory.IMAGE -> R.drawable.ic_image
            FileCategory.ARCHIVE -> R.drawable.ic_archive
            FileCategory.MEDIA -> R.drawable.ic_movie
            FileCategory.AUDIO -> R.drawable.ic_music
            FileCategory.TEXT, FileCategory.OTHER -> R.drawable.ic_file
        }

        /** The PC browser of [pcId] at the folder [at] (an archive job's notification). */
        fun atIntent(context: Context, pcId: String, title: String, at: String): Intent =
            pcIntent(context, title).putExtra(EXTRA_PC_ID, pcId).putExtra(EXTRA_AT, at)

        private const val NL = "\n"
        private const val EXTRA_PC = "pc"
        private const val EXTRA_PICK = "pick"
        private const val EXTRA_PICK_FILES = "pickFiles"
        const val RESULT_FILES = "files"
        const val RESULT_PATH = "path"
        const val RESULT_AGENT = "agent"

        fun intent(context: Context, root: String, title: String): Intent =
            Intent(context, FileBrowserActivity::class.java).putExtra(EXTRA_ROOT, root).putExtra(EXTRA_TITLE, title)

        /** A session's files: opens where session [id]'s browser was left, the first time at its folder [root]. */
        fun sessionIntent(context: Context, id: String, root: String, title: String): Intent =
            intent(context, root, title).putExtra(EXTRA_REMEMBER, id)

        /** [pcIntent], opening where it was left on this PC. */
        fun pcBrowserIntent(context: Context, title: String): Intent = pcIntent(context, title).putExtra(EXTRA_REMEMBER, "pc")

        /** The whole PC from "내 PC"; the result carries [RESULT_PATH] and [RESULT_AGENT] (null = terminal). */
        fun pcIntent(context: Context, title: String): Intent =
            Intent(context, FileBrowserActivity::class.java).putExtra(EXTRA_PC, true).putExtra(EXTRA_TITLE, title)

        /** The whole PC, to pick a folder: the result carries only [RESULT_PATH]. */
        fun pickFolderIntent(context: Context, title: String, at: String? = null): Intent = pcIntent(context, title).putExtra(EXTRA_PICK, true).putExtra(EXTRA_AT, at)

        /** The whole PC, to pick files: the result carries [RESULT_FILES]. */
        fun pickFilesIntent(context: Context, title: String): Intent = pcIntent(context, title).putExtra(EXTRA_PICK_FILES, true)
    }
}
