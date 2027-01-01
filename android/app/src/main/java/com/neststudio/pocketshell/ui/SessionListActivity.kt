package com.neststudio.pocketshell.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.neststudio.pocketshell.core.PcLoad
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.neststudio.pocketshell.BuildConfig
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.HostUpdateStatus
import com.neststudio.pocketshell.core.ProjectOptions
import com.neststudio.pocketshell.core.SessionAction
import com.neststudio.pocketshell.core.SessionActions
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.core.SessionSections
import com.neststudio.pocketshell.core.UpdateRefusal
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** Session list with 실행 중 / 외부 / 최근 sections, pull-to-refresh and new session dialog (AC-9, AC-19). */
class SessionListActivity : AppCompatActivity() {

    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var message: TextView
    private lateinit var hostUpdateBar: View
    private lateinit var hostUpdateText: TextView
    private lateinit var hostUpdateApply: Button
    private var hostUpdateStatus: HostUpdateStatus? = null
    private val adapter = SessionAdapter(::openSession, ::showSessionActions)
    private val adminFlow = AdminFlow(this)
    /** 최근 정리: selection, swipe, folder deletion. Null for a guest. */
    private var cleaner: RecentCleaner? = null
    private val appUpdate = AppUpdateController(this)
    private var autoRefresh: kotlinx.coroutines.Job? = null
    private var loadRefresh: kotlinx.coroutines.Job? = null
    private lateinit var pcLoad: View
    private var usageRefresh: kotlinx.coroutines.Job? = null
    private lateinit var agentUsage: TextView
    private var lastUsage: com.neststudio.pocketshell.core.AgentUsage? = null
    /** Sessions of the last list (folders for "worktree로 새 작업"). */
    private var lastSessions: List<SessionInfo> = emptyList()
    private var loading = false
    /** 챗 mode (null for a guest); [tab] 0 = 세션 mode, 1 = 챗 mode (top bar toggle). */
    private var chatList: AiChatListController? = null
    private var tab = 0

    /** This PC shared one session with this phone: only that session, nothing of the owner's (no new sessions, files). */
    private var guest: com.neststudio.pocketshell.core.ShareGrant? = null
    /** The shared session opens by itself once, when the list first shows it. */
    private var guestOpened = false
    /** App restarted: the session shown last, reopened once if the first list still has it live. */
    private var restoreSession: String? = null

    /** PC 탐색기 → a folder picked to open: a session there (terminal or the chosen AI CLI). */
    private val pcBrowser = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        val path = r.data?.getStringExtra(FileBrowserActivity.RESULT_PATH)
        if (r.resultCode == RESULT_OK && !path.isNullOrBlank()) openFolder(path, r.data?.getStringExtra(FileBrowserActivity.RESULT_AGENT))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_MAIN) {
            // App icon: start at the PC list (this activity remains the launcher component for existing icons). A fresh
            // start (the process was killed) reopens the PC shown last, and its session if still live.
            val app = application as PkshellApp
            val last = com.neststudio.pocketshell.core.LastScreen.restore(UiPrefs(this).lastScreen, app.pcs().map { it.id })
            val pcList = Intent(this, PcListActivity::class.java)
            if (last == null) startActivity(pcList)
            else {
                app.select(last.pcId)
                startActivities(arrayOf(pcList, Intent(this, SessionListActivity::class.java).putExtra(EXTRA_RESTORE_SESSION, last.sessionId)))
            }
            finish()
            return
        }
        val app = application as PkshellApp
        if (app.pairing() == null) {
            finish() // back to the PC list
            return
        }
        setContentView(R.layout.activity_sessions)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = false)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        guest = app.pairing()?.share
        guestOpened = savedInstanceState?.getBoolean(STATE_GUEST_OPENED) ?: false
        if (savedInstanceState == null) restoreSession = intent.getStringExtra(EXTRA_RESTORE_SESSION)
        // One line: the PC's name (no "세션" title above it), so the bar keeps its normal height.
        toolbar.title = guest?.let { g ->
            getString(R.string.guest_subtitle, app.pairing()?.displayName.orEmpty(),
                getString(if (g.readOnly) R.string.collab_mode_view_short else R.string.collab_mode_edit_short), untilText(g))
        } ?: app.pairing()?.displayName
        toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        toolbar.setNavigationContentDescription(R.string.pcs_back)
        toolbar.setNavigationOnClickListener { if (cleaner?.onNavigation() != true) finish() }
        // 세션 / 챗 mode toggle (0.2.207): the icon shows the current mode, a tap switches.
        toolbar.menu.add(0, MENU_MODE, 0, R.string.mode_sessions).setIcon(R.drawable.ic_code)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_PC_BROWSER, 0, R.string.pc_browser).setIcon(R.drawable.ic_folder_open)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_WEB, 0, R.string.web_view).setIcon(R.drawable.ic_language)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        // Everything else (알림, 보기, 세션 목록, 업데이트, 도움말) lives in 설정.
        toolbar.menu.add(0, MENU_REFRESH, 0, R.string.refresh)
        toolbar.menu.add(0, MENU_PC_SCREEN, 0, R.string.pc_screen)
        toolbar.menu.add(0, MENU_SCHEDULES, 0, R.string.schedules_title)
        toolbar.menu.add(0, MENU_DEVICES, 0, R.string.devices_title)
        toolbar.menu.add(0, MENU_SHOW_HIDDEN, 0, R.string.show_hidden).setCheckable(true).setChecked(UiPrefs(this).showHidden)
        toolbar.menu.add(0, MENU_SETTINGS, 1, R.string.settings_title)
        appUpdate.addMenuItems(toolbar.menu, 1)
        toolbar.menu.add(0, MENU_UNPAIR, 2, R.string.unpair)
        if (BuildConfig.DEBUG) toolbar.menu.add(0, MENU_DEBUG_UPDATE_URL, 5, R.string.update_debug_url)
        if (guest != null) listOf(MENU_MODE, MENU_PC_BROWSER, MENU_WEB, MENU_PC_SCREEN, MENU_SCHEDULES, MENU_DEVICES, MENU_SHOW_HIDDEN).forEach { toolbar.menu.removeItem(it) }
        toolbar.setOnMenuItemClickListener {
            if (appUpdate.onMenuItem(it) || cleaner?.onMenuItem(it) == true) return@setOnMenuItemClickListener true
            when (it.itemId) {
                MENU_MODE -> switchMode(if (tab == TAB_CHATS) TAB_SESSIONS else TAB_CHATS)
                MENU_PC_BROWSER -> pcBrowser.launch(FileBrowserActivity.pcBrowserIntent(this, app.pairing()?.displayName.orEmpty()))
                MENU_WEB -> startActivity(WebActivity.intent(this))
                MENU_PC_SCREEN -> startActivity(ScreenActivity.intent(this))
                MENU_SCHEDULES -> startActivity(ScheduleActivity.intent(this))
                MENU_DEVICES -> app.pairing()?.let { p -> startActivity(DevicesActivity.intent(this, p.id)) }
                MENU_REFRESH -> refresh()
                MENU_SHOW_HIDDEN -> {
                    it.isChecked = !it.isChecked
                    UiPrefs(this).showHidden = it.isChecked
                    refresh()
                }
                MENU_SETTINGS -> startActivity(SettingsActivity.intent(this))
                MENU_UNPAIR -> confirmUnpair()
                MENU_DEBUG_UPDATE_URL -> appUpdate.showDebugUrlDialog()
            }
            true
        }

        message = findViewById(R.id.message)
        swipe = findViewById(R.id.swipe)
        swipe.setOnRefreshListener { refresh() }
        val list = findViewById<RecyclerView>(R.id.list)
        // Wide screens (tablet, landscape): session cards in columns, section titles across the full width.
        val columns = WideScreen.columns(this)
        list.layoutManager = GridLayoutManager(this, columns).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (adapter.getItemViewType(position) in listOf(1, 3)) 1 else columns
            }
        }
        if (columns > 1) {
            // Cards keep 16dp to the screen edge and get 16dp between columns (8dp list padding + 8dp margins).
            val pad = (8 * resources.displayMetrics.density).toInt()
            list.setPaddingRelative(pad, list.paddingTop, pad, list.paddingBottom)
            adapter.compact = true
        }
        adapter.guest = guest != null
        list.adapter = adapter
        // At the very bottom (the 더보기 hint in view), pulling up once more loads the next page of 최근.
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING && !rv.canScrollVertically(1)) adapter.onReachedEnd(rv)
            }
        })
        findViewById<FloatingActionButton>(R.id.fab).apply {
            setOnClickListener { if (tab == TAB_CHATS) chatList?.showNewChat() else showNewChooser() }
            visibility = if (guest != null) View.GONE else View.VISIBLE
        }
        setUpTabs()
        if (guest == null) {
            cleaner = RecentCleaner(this, toolbar, findViewById(R.id.fab), { app.api() }, adapter::redraw, { refresh() }, { swipe.isRefreshing = it || loading })
                .also { it.restore(savedInstanceState) }
            adapter.cleaner = cleaner
        }

        hostUpdateBar = findViewById(R.id.hostUpdateBar)
        hostUpdateText = findViewById(R.id.hostUpdateText)
        hostUpdateApply = findViewById(R.id.hostUpdateApply)
        hostUpdateApply.setOnClickListener { confirmHostUpdate() }
        pcLoad = findViewById(R.id.pcLoad)
        agentUsage = findViewById(R.id.agentUsage)
        agentUsage.setOnClickListener { showUsageDetail() }
        listOf(R.id.loadCpu to "CPU", R.id.loadGpu to "GPU", R.id.loadRam to "RAM").forEach { (id, name) ->
            pcLoad.findViewById<View>(id).findViewById<TextView>(R.id.loadName).text = name
        }
    }

    override fun onResume() {
        super.onResume()
        if ((application as PkshellApp).pairing() == null) { // this PC was forgotten from a screen above (연결된 기기)
            finish()
            return
        }
        appUpdate.autoCheck() // at most every 15 minutes (UpdatePolicy); a newer version shows the floating update pill
        (application as PkshellApp).pairing()?.let { UiPrefs(this).lastScreen = com.neststudio.pocketshell.core.LastScreen(it.id, null) }
        if ((application as PkshellApp).pairing() != null) refresh()
        // A PC paired just now lands here without passing the PC list: make sure its notifications are being watched.
        com.neststudio.pocketshell.notify.AgentWatchService.apply(this)
        startPcLoad()
        startUsage()
        if (tab == TAB_CHATS) chatList?.start()
        // Agent states (작업 중 / 입력 대기) change on their own: keep the cards current while the list is shown.
        autoRefresh = lifecycleScope.launch {
            while (true) {
                delay(AUTO_REFRESH_MS)
                refresh(silent = true)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Backing out to the PC list: the next start begins there, not on this PC.
        if (isFinishing) UiPrefs(this).lastScreen = null
        autoRefresh?.cancel()
        autoRefresh = null
        loadRefresh?.cancel()
        loadRefresh = null
        usageRefresh?.cancel()
        usageRefresh = null
        chatList?.stop()
    }

    /** 세션 / 챗 mode (not for a guest); the mode picked last comes back. */
    private fun setUpTabs() {
        if (guest != null) return
        chatList = AiChatListController(this, findViewById(R.id.chatTab), { (application as PkshellApp).api() }, ::openSession)
        tab = UiPrefs(this).mainTab.coerceIn(TAB_SESSIONS, TAB_CHATS)
        showTab(tab)
    }

    private fun switchMode(which: Int) {
        tab = which
        UiPrefs(this).mainTab = tab
        showTab(tab)
        if (tab == TAB_CHATS) {
            showMessage(null) // "세션이 없습니다" is not for this mode; a connection error comes back with the next refresh
            chatList?.start()
        } else {
            chatList?.stop()
            refresh(silent = true)
        }
    }

    private fun showTab(which: Int) {
        val chats = which == TAB_CHATS
        swipe.visibility = if (chats) View.GONE else View.VISIBLE
        findViewById<View>(R.id.chatTab).visibility = if (chats) View.VISIBLE else View.GONE
        findViewById<FloatingActionButton>(R.id.fab).contentDescription = getString(if (chats) R.string.aichat_new else R.string.new_session)
        findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(MENU_MODE)?.apply {
            setIcon(if (chats) R.drawable.ic_chat else R.drawable.ic_code)
            setTitle(if (chats) R.string.mode_chats else R.string.mode_sessions)
            contentDescription = getString(if (chats) R.string.mode_chats else R.string.mode_sessions)
        }
    }

    /**
     * AI usage under the PC load (same ⋮ toggle, not for a guest): `GET /api/usage` every [USAGE_REFRESH_MS]. Hidden
     * when the PC has no data or is older than 0.2.193.
     */
    private fun startUsage() {
        usageRefresh?.cancel()
        usageRefresh = null
        val api = (application as PkshellApp).api()
        if (api == null || guest != null || !UiPrefs(this).pcLoad) {
            showUsage(null)
            return
        }
        usageRefresh = lifecycleScope.launch {
            while (true) {
                try {
                    showUsage(api.usage())
                } catch (e: ApiException) {
                    showUsage(null)
                    if (e.code == 404 || e.code == 403) return@launch // host before 0.2.193, or not allowed
                } catch (e: IOException) {
                    // PC unreachable for a moment: keep the last line
                } catch (e: org.json.JSONException) {
                    showUsage(null)
                    return@launch
                }
                delay(USAGE_REFRESH_MS)
            }
        }
    }

    private fun showUsage(u: com.neststudio.pocketshell.core.AgentUsage?) {
        lastUsage = u
        val line = u?.let { com.neststudio.pocketshell.core.AgentUsage.compact(it, System.currentTimeMillis(), ZoneId.systemDefault()) }.orEmpty()
        agentUsage.text = line
        agentUsage.contentDescription = getString(R.string.usage_desc, line)
        agentUsage.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showUsageDetail() {
        val u = lastUsage ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.usage_title)
            .setMessage(com.neststudio.pocketshell.core.AgentUsage.detail(u, System.currentTimeMillis(), ZoneId.systemDefault()))
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    /** PC load above the sessions, every [LOAD_REFRESH_MS] while shown. Off (⋮ menu), a guest or an older host: hidden. */
    private fun startPcLoad() {
        loadRefresh?.cancel()
        loadRefresh = null
        val api = (application as PkshellApp).api()
        if (api == null || guest != null || !UiPrefs(this).pcLoad) {
            showPcLoad(null)
            return
        }
        loadRefresh = lifecycleScope.launch {
            while (true) {
                try {
                    showPcLoad(api.pcLoad())
                } catch (e: ApiException) {
                    showPcLoad(null)
                    if (e.code == 404 || e.code == 403) return@launch // host before 0.2.105, or not allowed
                } catch (e: IOException) {
                    // PC unreachable for a moment: keep the last values
                } catch (e: org.json.JSONException) {
                    showPcLoad(null)
                    return@launch
                }
                delay(LOAD_REFRESH_MS)
            }
        }
    }

    private fun showPcLoad(l: PcLoad?) {
        val visible = l != null
        if ((pcLoad.visibility == View.VISIBLE) != visible) {
            pcLoad.visibility = if (visible) View.VISIBLE else View.GONE
            adapter.tightTop = visible
        }
        if (l == null) return
        fun meter(id: Int, p: Double?, desc: String, extra: String? = null) {
            val v = pcLoad.findViewById<View>(id)
            val value = v.findViewById<TextView>(R.id.loadValue)
            value.text = PcLoad.percentText(p) + (extra?.let { " ($it)" } ?: "")
            val high = (p ?: 0.0) >= LOAD_HIGH
            value.setTextColor(androidx.core.content.ContextCompat.getColor(this, if (high) R.color.attention else R.color.text_primary))
            v.contentDescription = desc
        }
        meter(R.id.loadCpu, l.cpu, "CPU " + PcLoad.percentText(l.cpu))
        meter(R.id.loadGpu, l.gpu, "GPU " + PcLoad.percentText(l.gpu))
        val gb = PcLoad.gbText(l.memUsed, l.memTotal).takeIf { l.memTotal > 0 }
        meter(R.id.loadRam, l.memPercent, getString(R.string.pc_load_ram_desc, PcLoad.percentText(l.memPercent), gb ?: "–"), gb)
    }

    /** [silent]: the periodic refresh. No spinner, no host update check, and a failure leaves the list as it is. */
    private fun refresh(silent: Boolean = false) {
        val api = (application as PkshellApp).api() ?: return
        if (loading) return
        if (silent && adapter.swiping) return // a row is under the finger: the next refresh will do
        loading = true
        if (!silent) swipe.isRefreshing = true
        lifecycleScope.launch {
            try {
                if (silent) {
                    try {
                        val (list, favs, canClean) = api.sessionList(UiPrefs(this@SessionListActivity).showHidden)
                        favorites = favs
                        lastSessions = list
                        submit(sectionsOf(list, favs), canClean)
                    } catch (e: IOException) {
                        // keep showing what we have
                    } catch (e: org.json.JSONException) {
                    }
                    return@launch
                }

                val (all, favs, canClean) = api.sessionList(UiPrefs(this@SessionListActivity).showHidden)
                favorites = favs
                lastSessions = all
                // The PC answers again: send what was typed while it could not be reached.
                (application as PkshellApp).pairing()?.id?.let { com.neststudio.pocketshell.data.OutboxStore.flushLater(this@SessionListActivity, it) }
                submit(sectionsOf(all, favs), canClean)
                val empty = if (guest != null) R.string.guest_session_closed else R.string.sessions_empty
                showMessage(if (adapter.itemCount == 0 && tab == TAB_SESSIONS) getString(empty) else null) // the 챗 tab has its own
                // Shared session: open it right away the first time (the list only has it).
                val shared = guest?.let { g -> all.firstOrNull { it.id == g.sessionId } }
                if (shared != null && !guestOpened) {
                    guestOpened = true
                    openSession(shared)
                }
                restoreSession?.let { id ->
                    restoreSession = null
                    val s = com.neststudio.pocketshell.core.LastScreen.session(id, all)
                    if (s != null && shared == null) openSession(s)
                    else if (s == null) Toast.makeText(this@SessionListActivity, R.string.restore_session_ended, Toast.LENGTH_SHORT).show()
                }
                refreshHostUpdate()
            } catch (e: ApiException) {
                // A guest whose share ran out (or was stopped) gets 401: say so instead of a pairing error.
                showMessage(if (guest != null && e.code == 401) getString(R.string.guest_ended) else ErrorText.of(this@SessionListActivity, R.string.err_load_sessions, e))
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_load_sessions, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_load_sessions, e))
            } finally {
                loading = false
                swipe.isRefreshing = false
            }
        }
    }

    /** Starred folders from the last list (host favorites.json). */
    private var favorites: List<String> = emptyList()

    /**
     * 최근 목록 개수 is the first page, not a cap: the rest comes in by pulling up at the bottom.
     * 0 hides 최근; 전체 starts with [RECENT_PAGE] rows.
     */
    private fun sectionsOf(list: List<SessionInfo>, favs: List<String>): SessionSections {
        val limit = UiPrefs(this).recentLimit
        adapter.firstPage = if (limit == SessionSections.RECENT_ALL) RECENT_PAGE else limit
        return SessionSections.of(list, if (limit == 0) 0 else SessionSections.RECENT_ALL, favs)
    }

    private fun submit(sections: SessionSections, canClean: Boolean) {
        cleaner?.update(sections, canClean)
        // An older PC leaves nothing out.
        if (cleaner?.selecting == false) findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(MENU_SHOW_HIDDEN)?.isVisible = canClean
        adapter.submit(
            sections, getString(R.string.section_running),
            getString(R.string.section_favorites), getString(R.string.section_recent),
        )
    }

    private fun toggleFavorite(s: SessionInfo) {
        val on = !SessionSections.isFavorite(favorites, s.cwd)
        runSessionAction(R.string.err_favorite) { api ->
            favorites = api.setFavorite(s.cwd, on)
            android.widget.Toast.makeText(this, if (on) R.string.favorite_added else R.string.favorite_removed, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** Shows `/api/info.update`; hosts without the field (pre-0.1.1) simply hide the bar. */
    private suspend fun refreshHostUpdate() {
        val api = (application as PkshellApp).api() ?: return
        val status = try {
            HostUpdateStatus.fromInfo(api.info())
        } catch (e: IOException) {
            null
        }
        if (status == null || !status.isVisible) {
            hostUpdateBar.visibility = View.GONE
            return
        }
        val stateText = when (status.state) {
            HostUpdateStatus.STATE_AVAILABLE -> getString(R.string.host_update_state_available)
            HostUpdateStatus.STATE_DOWNLOADING -> getString(R.string.host_update_state_downloading)
            HostUpdateStatus.STATE_READY -> getString(R.string.host_update_state_ready)
            HostUpdateStatus.STATE_APPLYING -> getString(R.string.host_update_state_applying)
            HostUpdateStatus.STATE_ERROR -> getString(R.string.host_update_state_error, status.error ?: "")
            else -> status.state
        }
        hostUpdateStatus = status
        hostUpdateText.text = getString(R.string.host_update_status, status.current, status.latest.ifBlank { "?" }, stateText)
        hostUpdateApply.visibility = if (status.canApply) View.VISIBLE else View.GONE
        hostUpdateBar.visibility = View.VISIBLE
    }

    private fun confirmHostUpdate() {
        AlertDialog.Builder(this)
            .setTitle(R.string.host_update_apply)
            .setMessage(getString(R.string.host_update_apply_confirm, hostUpdateStatus?.current ?: "?", hostUpdateStatus?.latest?.ifBlank { "?" } ?: "?"))
            .setPositiveButton(R.string.confirm) { _, _ -> applyHostUpdate(force = false) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applyHostUpdate(force: Boolean, killWorking: Boolean = false) {
        val api = (application as PkshellApp).api() ?: return
        hostUpdateApply.isEnabled = false
        lifecycleScope.launch {
            try {
                api.applyHostUpdate(force, killWorking)
                showMessage(getString(R.string.host_update_applying_message))
                // The host restarts; give it a moment before reloading the list.
                delay(HOST_RESTART_WAIT_MS)
                refresh()
            } catch (e: ApiException) {
                val refusal = if (e.code == 409) UpdateRefusal.parse(e.body) else null
                when {
                    refusal != null && !force -> confirmForceHostUpdate(refusal)
                    // Forced, and an AI is in the middle of a turn: the host wants a second, separate yes.
                    refusal != null && !killWorking && refusal.working > 0 -> confirmKillWorking(refusal)
                    else -> showMessage(getString(R.string.host_update_failed, e.message ?: ""))
                }
            } catch (e: IOException) {
                showMessage(getString(R.string.host_update_failed, e.message ?: ""))
            } finally {
                hostUpdateApply.isEnabled = true
            }
        }
    }

    private fun confirmForceHostUpdate(refusal: UpdateRefusal) {
        if (isFinishing) return
        val running = refusal.running
        val msg = if (running != null) getString(R.string.host_update_running_n, running)
        else getString(R.string.host_update_running)
        AlertDialog.Builder(this)
            .setTitle(R.string.host_update_running_title)
            .setMessage(withSessionLines(msg, refusal))
            .setPositiveButton(R.string.host_update_force) { _, _ -> applyHostUpdate(force = true) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmKillWorking(refusal: UpdateRefusal) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(R.string.host_update_working_title)
            .setMessage(withSessionLines(getString(R.string.host_update_working_n, refusal.working), refusal))
            .setPositiveButton(R.string.host_update_kill_working) { _, _ -> applyHostUpdate(force = true, killWorking = true) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** [message] followed by the sessions the update would end, one per line (at most eight). */
    private fun withSessionLines(message: String, refusal: UpdateRefusal): String {
        if (refusal.sessions.isEmpty()) return message
        val lines = refusal.sessions.take(UPDATE_SESSION_LINES).map { s ->
            "· " + when (s.agentState) {
                com.neststudio.pocketshell.core.AgentState.WORKING -> getString(R.string.host_update_session_working, s.title)
                com.neststudio.pocketshell.core.AgentState.WAITING -> getString(R.string.host_update_session_waiting, s.title)
                else -> s.title
            }
        }.toMutableList()
        val more = refusal.sessions.size - UPDATE_SESSION_LINES
        if (more > 0) lines.add("· " + getString(R.string.host_update_more, more))
        return message + "\n\n" + lines.joinToString("\n")
    }

    private fun showMessage(text: String?) {
        message.text = text
        message.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun openSession(s: SessionInfo) {
        if (s.isFavoriteStub) {
            // A starred folder with nothing left in it: a new session there.
            val api = (application as PkshellApp).api() ?: return
            lifecycleScope.launch {
                try {
                    openSession(api.createSession(null, null, null, null, cwd = s.cwd))
                } catch (e: IOException) {
                    showMessage(ErrorText.of(this@SessionListActivity, R.string.err_new_terminal, e))
                } catch (e: org.json.JSONException) {
                    showMessage(ErrorText.of(this@SessionListActivity, R.string.err_new_terminal, e))
                }
            }
            return
        }
        if (s.isAdmin && s.adminDevice != (application as PkshellApp).pairing()?.deviceId) {
            Toast.makeText(this, R.string.admin_other_phone, Toast.LENGTH_LONG).show()
            return
        }
        startActivity(TerminalActivity.intent(this, s))
        // The app icon's long-press list: the folders opened last (not for a session shared by someone else).
        val pc = (application as PkshellApp).pairing()
        if (pc != null && pc.share == null && !s.isAdmin) ShortcutActivity.noteOpened(this, pc.id, s)
    }

    /** POST /api/external/{pid}/adopt: a new host session in the console's folder (the running program stays put). */
    private fun newTerminalHere(s: SessionInfo) {
        val api = (application as PkshellApp).api() ?: return
        val pid = s.pid ?: s.id.removePrefix("ext-").toIntOrNull()
        if (pid == null) {
            showMessage(getString(R.string.err_external_pid))
            return
        }
        lifecycleScope.launch {
            try {
                openSession(api.newTerminalHere(pid))
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_new_terminal, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_new_terminal, e))
            }
        }
    }

    private fun showNewChooser() {
        AlertDialog.Builder(this)
            .setItems(arrayOf(getString(R.string.new_project), getString(R.string.worktree_new), getString(R.string.new_terminal))) { _, which ->
                when (which) {
                    0 -> loadProjectOptions()
                    1 -> startWorktree(null)
                    else -> showNewSessionDialog()
                }
            }
            .show()
    }

    /** Git folders of the listed sessions ([preferred] first), one per folder. */
    private fun repoFolders(preferred: String?): List<String> {
        val seen = HashSet<String>()
        return (listOfNotNull(preferred) + lastSessions.filter { it.branch != null && it.cwd.isNotBlank() }.map { it.cwd })
            .filter { seen.add(SessionSections.dirKey(it)) }
    }

    /** "worktree로 새 작업": the AI CLIs from /api/projects, then the dialog. */
    private fun startWorktree(cwd: String?) {
        val repos = repoFolders(cwd)
        if (repos.isEmpty()) {
            AlertDialog.Builder(this).setTitle(R.string.worktree_new).setMessage(R.string.worktree_no_repos).setPositiveButton(R.string.confirm, null).show()
            return
        }
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            val agents = try {
                api.projectOptions().agents
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_project_options, e))
                return@launch
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_project_options, e))
                return@launch
            }
            if (agents.isEmpty()) {
                AlertDialog.Builder(this@SessionListActivity).setTitle(R.string.worktree_new).setMessage(R.string.project_no_agents)
                    .setPositiveButton(R.string.confirm, null).show()
                return@launch
            }
            showWorktreeDialog(repos, agents)
        }
    }

    private fun showWorktreeDialog(repos: List<String>, agents: List<com.neststudio.pocketshell.core.ProjectAgent>) {
        if (isFinishing) return
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_new_project, null)
        view.findViewById<TextView>(R.id.rootLabel).setText(R.string.worktree_repo)
        val repoSpinner = view.findViewById<Spinner>(R.id.rootSpinner)
        repoSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, repos)
        val nameInput = view.findViewById<EditText>(R.id.nameInput)
        nameInput.setHint(R.string.worktree_name_hint)
        val preview = view.findViewById<TextView>(R.id.pathPreview)
        val agentGroup = view.findViewById<RadioGroup>(R.id.agentGroup)
        agents.forEachIndexed { i, a ->
            agentGroup.addView(RadioButton(this).apply { id = View.generateViewId(); text = a.name; tag = a.id; isChecked = i == 0 })
        }
        fun selectedRepo(): String = repos[repoSpinner.selectedItemPosition.coerceIn(0, repos.size - 1)]
        var dialog: AlertDialog? = null
        fun updatePreview() {
            // The PC decides the real names (repository root); this is the likely result. Same name rule as the PC.
            val text = nameInput.text?.toString().orEmpty()
            val (slug, why) = com.neststudio.pocketshell.core.WorktreeName.slug(text)
            nameInput.error = if (text.isBlank()) null else why
            dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = slug != null
            val shown = slug ?: "…"
            preview.text = getString(R.string.worktree_preview, shown, selectedRepo().trimEnd('\\', '/') + "-" + shown)
        }
        nameInput.doAfterTextChanged { updatePreview() }
        repoSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) = updatePreview()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.worktree_new)
            .setView(view)
            .setPositiveButton(R.string.create) { _, _ ->
                val agent = agentGroup.findViewById<RadioButton>(agentGroup.checkedRadioButtonId)?.tag as? String ?: agents[0].id
                createWorktree(selectedRepo(), nameInput.text?.toString()?.trim().orEmpty(), agent)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        updatePreview()
    }

    private fun createWorktree(cwd: String, name: String, agent: String) {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            try {
                val s = api.createWorktree(cwd, name, agent, UiPrefs(this@SessionListActivity).lastGrid)
                Toast.makeText(this@SessionListActivity, getString(R.string.worktree_started, s.cwd), Toast.LENGTH_LONG).show()
                openSession(s)
            } catch (e: ApiException) {
                // git's own message (branch exists, not a repository …) or the host's reason.
                val text = if (e.code == 404 || e.code == 405) getString(R.string.err_format, getString(R.string.err_create_worktree), getString(R.string.err_hint_update_pc))
                    else e.message?.takeIf { it.isNotBlank() } ?: ErrorText.of(this@SessionListActivity, R.string.err_create_worktree, e)
                AlertDialog.Builder(this@SessionListActivity).setTitle(R.string.err_create_worktree).setMessage(text).setPositiveButton(R.string.confirm, null).show()
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_worktree, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_worktree, e))
            }
        }
    }

    private fun confirmRemoveWorktree(s: SessionInfo) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.worktree_remove_title, nameOf(s)))
            .setMessage(getString(R.string.worktree_remove_message, s.branch ?: "?"))
            .setPositiveButton(R.string.worktree_remove_confirm) { _, _ ->
                runSessionAction(R.string.err_remove_worktree) {
                    it.removeWorktree(s.cwd)
                    Toast.makeText(this, R.string.worktree_removed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun loadProjectOptions() {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            val options = try {
                api.projectOptions()
            } catch (e: ApiException) {
                showMessage(if (e.code == 404) getString(R.string.project_host_old) else ErrorText.of(this@SessionListActivity, R.string.err_project_options, e))
                return@launch
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_project_options, e))
                return@launch
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_project_options, e))
                return@launch
            }
            when {
                options.roots.isEmpty() -> showInfo(getString(R.string.project_no_roots))
                options.agents.isEmpty() -> showInfo(getString(R.string.project_no_agents))
                else -> showNewProjectDialog(options)
            }
        }
    }

    private fun showInfo(text: String) {
        if (isFinishing) return
        AlertDialog.Builder(this).setTitle(R.string.new_project).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }

    private fun showNewProjectDialog(options: ProjectOptions) {
        if (isFinishing) return
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_new_project, null)
        val rootSpinner = view.findViewById<Spinner>(R.id.rootSpinner)
        rootSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, options.roots)
        val nameInput = view.findViewById<EditText>(R.id.nameInput)
        val preview = view.findViewById<TextView>(R.id.pathPreview)
        val agentGroup = view.findViewById<RadioGroup>(R.id.agentGroup)
        options.agents.forEachIndexed { i, a ->
            agentGroup.addView(RadioButton(this).apply { id = View.generateViewId(); text = a.name; tag = a.id; isChecked = i == 0 })
        }
        fun selectedRoot(): String = options.roots[rootSpinner.selectedItemPosition.coerceIn(0, options.roots.size - 1)]
        fun updatePreview() {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            val path = getString(R.string.project_path_preview, selectedRoot().trimEnd('\\') + "\\" + name.ifEmpty { "…" })
            preview.text = if (options.isDefault) path + "\n" + getString(R.string.project_default_root) else path
        }
        nameInput.doAfterTextChanged { updatePreview() }
        rootSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) = updatePreview()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        updatePreview()
        AlertDialog.Builder(this)
            .setTitle(R.string.new_project)
            .setView(view)
            .setPositiveButton(R.string.create) { _, _ ->
                val agent = agentGroup.findViewById<RadioButton>(agentGroup.checkedRadioButtonId)?.tag as? String
                    ?: options.agents[0].id
                createProject(selectedRoot(), nameInput.text?.toString()?.trim().orEmpty(), agent)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun createProject(root: String, name: String, agent: String) {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            try {
                val s = api.createProject(root, name, agent, UiPrefs(this@SessionListActivity).lastGrid)
                val note = if (s.reused) getString(R.string.session_reused) else getString(R.string.project_started_in, root.trimEnd('\\') + "\\" + name)
                Toast.makeText(this@SessionListActivity, note, Toast.LENGTH_LONG).show()
                openSession(s)
            } catch (e: ApiException) {
                // The host explains why (folder exists, bad name …); show it as is when it says something.
                showInfo(e.message?.takeIf { it.isNotBlank() } ?: ErrorText.of(this@SessionListActivity, R.string.err_create_project, e))
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_project, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_project, e))
            }
        }
    }

    private fun showNewSessionDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_new_session, null)
        val group = view.findViewById<RadioGroup>(R.id.shellGroup)
        group.check(R.id.shellPwsh)
        val titleInput = view.findViewById<EditText>(R.id.titleInput)
        val admin = view.findViewById<android.widget.CheckBox>(R.id.adminCheck)
        offerAdmin(admin, view.findViewById(R.id.adminNote), group)
        AlertDialog.Builder(this)
            .setTitle(R.string.new_session)
            .setView(view)
            .setPositiveButton(R.string.create) { _, _ ->
                val shell = when (group.checkedRadioButtonId) {
                    R.id.shellPowershell -> "powershell"
                    R.id.shellCmd -> "cmd"
                    R.id.shellBash -> "bash"
                    else -> "pwsh"
                }
                if (admin.isChecked) createAdminSession(shell, titleInput.text?.toString()) else createSession(shell, titleInput.text?.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** "관리자 권한으로 열기": shown once the PC says it knows admin terminals. Checked: only the shells it opens that way. */
    private fun offerAdmin(box: android.widget.CheckBox, note: View, shells: RadioGroup) {
        val api = (application as PkshellApp).api() ?: return
        if (guest != null) return
        val others = listOf(R.id.shellPwsh, R.id.shellBash).map { shells.findViewById<View>(it) }
        var before = shells.checkedRadioButtonId
        box.setOnCheckedChangeListener { _, on ->
            note.visibility = if (on) View.VISIBLE else View.GONE
            others.forEach { it.isEnabled = !on }
            if (on) {
                before = shells.checkedRadioButtonId
                if (others.any { it.id == before }) shells.check(R.id.shellPowershell)
            } else shells.check(before)
        }
        lifecycleScope.launch {
            try {
                api.adminStatus()
                box.visibility = View.VISIBLE
            } catch (e: IOException) {
                // an older host (404) or no connection: no box
            } catch (e: org.json.JSONException) {
            }
        }
    }

    private fun createAdminSession(shell: String, title: String?) {
        val app = application as PkshellApp
        val api = app.api() ?: return
        val pc = app.pairing() ?: return
        lifecycleScope.launch {
            try {
                adminFlow.open(api, pc.id, shell, title, UiPrefs(this@SessionListActivity).lastGrid)?.let(::openSession)
            } catch (e: ApiException) {
                showInfo(e.message?.takeIf { it.isNotBlank() } ?: getString(R.string.admin_err_open))
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.admin_err_open, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.admin_err_open, e))
            }
        }
    }

    private fun createSession(shell: String, title: String?) {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            try {
                val grid = UiPrefs(this@SessionListActivity).lastGrid
                val s = api.createSession(shell, title, grid?.first, grid?.second)
                openSession(s)
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_session, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_session, e))
            }
        }
    }

    private fun openFolder(path: String, agent: String?) {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            try {
                // Start at the phone's last grid: an AI CLI draws for the size it starts at.
                val grid = UiPrefs(this@SessionListActivity).lastGrid
                val s = api.createSession(null, com.neststudio.pocketshell.core.PcPath.name(path), grid?.first, grid?.second, cwd = path, agent = agent)
                if (s.reused) Toast.makeText(this@SessionListActivity, R.string.session_reused, Toast.LENGTH_LONG).show()
                openSession(s)
            } catch (e: ApiException) {
                showInfo(e.message?.takeIf { it.isNotBlank() } ?: ErrorText.of(this@SessionListActivity, R.string.err_create_session, e))
            } catch (e: IOException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_session, e))
            } catch (e: org.json.JSONException) {
                showMessage(ErrorText.of(this@SessionListActivity, R.string.err_create_session, e))
            }
        }
    }

    private fun nameOf(s: SessionInfo) = s.displayTitle

    /** Long press: 세션 종료 / 삭제 / 폴더까지 삭제, whichever apply to this row. Each asks before it acts. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_GUEST_OPENED, guestOpened)
        cleaner?.save(outState)
    }

    /** "11/17 15:30까지" for a share's end ("" when the PC did not say). */
    private fun untilText(g: com.neststudio.pocketshell.core.ShareGrant): String {
        val ms = g.expiresAtMillis ?: return ""
        val t = java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
        return getString(R.string.guest_until, DateTimeFormatter.ofPattern("M/d HH:mm").format(t))
    }

    private fun showSessionActions(s: SessionInfo) {
        if (guest != null) return // a shared session belongs to its owner
        val canClean = cleaner?.supported == true
        val actions = SessionActions.of(s, canClean, inRecent = s.isHistory && !SessionSections.isFavorite(favorites, s.cwd))
        val sheet = BottomSheetDialog(this)
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (d * 8).toInt(), 0, (d * 16).toInt())
        }
        box.addView(TextView(this).apply {
            text = nameOf(s)
            textSize = 16f
            maxLines = 2
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding((d * 24).toInt(), (d * 12).toInt(), (d * 24).toInt(), (d * 4).toInt())
        })
        box.addView(TextView(this).apply {
            text = s.cwd
            textSize = 12f
            maxLines = 2
            visibility = if (s.cwd.isBlank()) View.GONE else View.VISIBLE
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            setPadding((d * 24).toInt(), 0, (d * 24).toInt(), (d * 12).toInt())
        })
        for (action in actions) {
            val (icon, label) = when (action) {
                SessionAction.GIT -> R.drawable.ic_git to R.string.git_menu
                SessionAction.WORKTREE_NEW -> R.drawable.ic_git to R.string.worktree_new
                SessionAction.WORKTREE_REMOVE -> R.drawable.ic_folder_delete to R.string.worktree_remove
                SessionAction.END -> R.drawable.ic_stop to R.string.session_end
                SessionAction.NEW_TERMINAL -> R.drawable.ic_new_terminal_here to R.string.new_terminal_here
                SessionAction.FAVORITE -> if (SessionSections.isFavorite(favorites, s.cwd)) R.drawable.ic_star to R.string.favorite_remove
                    else R.drawable.ic_star_border to R.string.favorite_add
                SessionAction.CLEAN -> R.drawable.ic_archive to R.string.recent_clean_one
                SessionAction.SELECT -> R.drawable.ic_checklist to R.string.files_select_many
                SessionAction.DELETE -> R.drawable.ic_delete to (if (s.isRunningHost) R.string.session_delete else R.string.session_delete_record)
                SessionAction.DELETE_WITH_FOLDER -> R.drawable.ic_folder_delete to R.string.session_delete_folder
            }
            val row = layoutInflater.inflate(R.layout.item_sheet_action, box, false)
            row.findViewById<ImageView>(R.id.actionIcon).setImageResource(icon)
            row.findViewById<TextView>(R.id.actionLabel).setText(label)
            row.setOnClickListener {
                sheet.dismiss()
                when (action) {
                    SessionAction.GIT -> startActivity(GitChangesActivity.intent(this, s.cwd, nameOf(s)))
                    SessionAction.WORKTREE_NEW -> startWorktree(s.cwd)
                    SessionAction.WORKTREE_REMOVE -> confirmRemoveWorktree(s)
                    SessionAction.END -> confirmEnd(s)
                    SessionAction.NEW_TERMINAL -> newTerminalHere(s)
                    SessionAction.FAVORITE -> toggleFavorite(s)
                    SessionAction.DELETE -> confirmDelete(s)
                    SessionAction.CLEAN -> cleaner?.cleanOne(s)
                    SessionAction.SELECT -> cleaner?.start(s)
                    SessionAction.DELETE_WITH_FOLDER -> if (canClean) cleaner?.confirmDeleteFolder(s) else confirmDeleteWithFolder(s)
                }
            }
            box.addView(row)
        }
        sheet.setContentView(box)
        sheet.show()
    }

    /** Runs a session action and reloads the list; a refusal from the PC is shown with the PC's own reason. */
    private fun runSessionAction(failed: Int, call: suspend (com.neststudio.pocketshell.net.ApiClient) -> Unit) {
        val api = (application as PkshellApp).api() ?: return
        lifecycleScope.launch {
            try {
                call(api)
                showMessage(null)
            } catch (e: ApiException) {
                showActionError(
                    failed,
                    when (e.code) {
                        // The PC answered and said why (folder in use, not a project folder, git refused, ...): no generic hint.
                        400, 409, 500 -> getString(failed) + ErrorText.cause(this@SessionListActivity, e.message)
                        404, 405 -> getString(R.string.err_format, getString(failed), getString(R.string.err_hint_update_pc))
                        else -> ErrorText.of(this@SessionListActivity, failed, e)
                    },
                )
            } catch (e: IOException) {
                showActionError(failed, ErrorText.of(this@SessionListActivity, failed, e))
            }
            refresh()
        }
    }

    /** In a dialog: the list refresh after the action would clear the message line right away. */
    private fun showActionError(failed: Int, text: String) {
        if (isFinishing) return
        AlertDialog.Builder(this).setTitle(failed).setMessage(text).setPositiveButton(R.string.confirm, null).show()
    }

    private fun confirmEnd(s: SessionInfo) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.end_title, nameOf(s)))
            .setMessage(if (s.isExternal) R.string.end_external_confirm else if (s.isAdmin) R.string.admin_end_confirm else R.string.end_host_confirm)
            .setPositiveButton(R.string.end_action) { _, _ -> runSessionAction(R.string.err_end_session) { it.end(s.id) } }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(s: SessionInfo) {
        if (s.isExternal) return
        AlertDialog.Builder(this)
            .setTitle(getString(if (s.isRunningHost) R.string.delete_running_title else R.string.delete_history_title, nameOf(s)))
            .setMessage(if (s.isRunningHost) R.string.delete_running_confirm else R.string.delete_history_confirm)
            .setPositiveButton(if (s.isRunningHost) R.string.delete_running_action else R.string.delete_history_action) { _, _ ->
                runSessionAction(R.string.err_delete_session) { it.delete(s.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Hosts before 0.2.224; newer ones: [RecentCleaner.confirmDeleteFolder]. */
    private fun confirmDeleteWithFolder(s: SessionInfo) {
        if (s.isExternal) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_folder_title, nameOf(s)))
            .setMessage(getString(if (s.isRunningHost) R.string.delete_folder_running_confirm else R.string.delete_folder_confirm, s.cwd))
            .setPositiveButton(R.string.delete_folder_action) { _, _ ->
                runSessionAction(R.string.err_delete_folder) { it.delete(s.id, withFolder = true) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmUnpair() {
        AlertDialog.Builder(this)
            .setTitle(R.string.unpair)
            .setMessage(R.string.unpair_confirm)
            .setPositiveButton(R.string.unpair) { _, _ ->
                (application as PkshellApp).unpair()
                finish()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private companion object {
        const val TAB_SESSIONS = 0
        const val TAB_CHATS = 1
        const val STATE_GUEST_OPENED = "guestOpened"
        const val EXTRA_RESTORE_SESSION = "restoreSession"
        const val MENU_REFRESH = 1
        const val MENU_UNPAIR = 2
        const val MENU_SETTINGS = 3
        const val MENU_DEBUG_UPDATE_URL = 4
        const val MENU_PC_BROWSER = 7
        const val MENU_WEB = 8
        const val MENU_PC_SCREEN = 9
        const val MENU_SCHEDULES = 10
        const val MENU_MODE = 11
        const val MENU_SHOW_HIDDEN = 12
        const val MENU_DEVICES = 13
        const val HOST_RESTART_WAIT_MS = 5000L
        const val AUTO_REFRESH_MS = 5000L
        const val LOAD_REFRESH_MS = 2000L
        /** The PC recomputes usage at most every 45 s. */
        const val USAGE_REFRESH_MS = 60_000L
        /** A value at or above this percent turns amber. */
        const val LOAD_HIGH = 85.0
    }
}

private sealed class Row {
    /** [clean]: 최근 with its 정리 button. */
    data class Header(val title: String, val clean: Boolean = false) : Row()
    /** [recent]: can be swiped and selected ([SwipeRevealLayout], [RecentCleaner]). */
    data class Item(val session: SessionInfo, val recent: Boolean = false) : Row()
    /** End of a paged 최근: the rest of it ([left] more). Reaching it loads the next page by itself. */
    data class More(val left: Int) : Row()
}

/** The red shield before the text, [sizeDp] high. */
internal fun TextView.setAdminShield(sizeDp: Int) {
    val px = (sizeDp * resources.displayMetrics.density).toInt()
    setCompoundDrawablesRelative(ContextCompat.getDrawable(context, R.drawable.ic_shield_admin)?.apply { setBounds(0, 0, px, px) }, null, null, null)
}

private class SessionAdapter(
    private val onClick: (SessionInfo) -> Unit,
    private val onLongClick: (SessionInfo) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<Row> = emptyList()

    /** Grid mode: 8dp side margins on cards (the list adds 8dp padding), section titles shifted to match. */
    var compact = false

    /** A shared session on someone else's PC: no per-row owner actions (new terminal, web, long press). */
    var guest = false

    /** The PC load bar sits above the list: the first section title drops most of its top gap. */
    var tightTop = false
        set(value) {
            if (field == value) return
            field = value
            if (rows.isNotEmpty()) notifyItemChanged(0)
        }

    var cleaner: RecentCleaner? = null

    /** A 최근 row is being swiped. */
    val swiping get() = list?.let { rv -> (0 until rv.childCount).any { (rv.getChildAt(it) as? SwipeRevealLayout)?.dragging == true } } ?: false

    /** Selection mode or marks changed. Selecting shows all of 최근 at once: 모두 선택 then marks nothing unseen. */
    fun redraw() {
        if (cleaner?.selecting == true) recentShown = Int.MAX_VALUE
        last?.invoke()
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    private fun closeSwiped() {
        val rv = list ?: return
        for (i in 0 until rv.childCount) (rv.getChildAt(i) as? SwipeRevealLayout)?.takeIf { it.isOpen }?.setOpen(false, animate = true)
    }

    private var last: (() -> Unit)? = null

    /** 최근 shows this many rows; scrolling down to the 더보기 line (or tapping it) adds [RECENT_MORE]. */
    private var recentShown = RECENT_PAGE

    /** Rows of 최근 before 더보기 (설정 > 최근 목록 개수); a change starts paging over. */
    var firstPage = RECENT_PAGE
        set(value) {
            if (field == value) return
            field = value
            recentShown = value
        }

    /** The 더보기 line reads 불러오는 중 for a moment before the next page comes in, so the line is seen. */
    private var loadingMore = false

    fun submit(s: SessionSections, running: String, favorites: String, recent: String) {
        last = { submit(s, running, favorites, recent) }
        val out = ArrayList<Row>()
        val clean = cleaner?.supported == true
        fun section(title: String, items: List<SessionInfo>, total: Int = items.size, recents: Boolean = false) {
            if (items.isEmpty()) return
            out.add(Row.Header(if (total > items.size) "$title $total" else title, recents && clean))
            items.forEach { out.add(Row.Item(it, recents && clean)) }
        }
        // 실행 중: PocketShell's sessions and consoles opened on the PC together, newest first (the latter marked PC).
        section(running, (s.running + s.external).sortedByDescending { it.lastActivity })
        section(favorites, s.favorites)
        section(recent, s.recent.take(recentShown), s.recent.size, recents = true)
        if (s.recent.size > recentShown) out.add(Row.More(s.recent.size - recentShown))
        if (out == rows) return // periodic refresh with nothing new: leave the list (and any press in progress) alone
        val old = rows
        rows = out
        // 더보기 page: everything up to the 더보기 line is unchanged, the new rows go in where it stood.
        val at = old.size - 1
        if (old.lastOrNull() is Row.More && out.size > at && out.subList(0, at) == old.subList(0, at)) {
            revealFrom = at
            notifyItemRemoved(at)
            notifyItemRangeInserted(at, out.size - at)
            glideToReveal()
            return
        }
        revealFrom = -1
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    private var list: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        list = recyclerView
        // Rows animate themselves (see [reveal]); the stock fades would fight them.
        recyclerView.itemAnimator = null
        // A sideways swipe is not a tap: without this it would open the session of a card that does not slide.
        val slop = android.view.ViewConfiguration.get(recyclerView.context).scaledTouchSlop
        recyclerView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var downX = 0f
            private var downY = 0f
            override fun onInterceptTouchEvent(rv: RecyclerView, e: android.view.MotionEvent): Boolean {
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    downX = e.x
                    downY = e.y
                }
                if (e.actionMasked != android.view.MotionEvent.ACTION_MOVE) return false
                val dx = e.x - downX
                if (kotlin.math.abs(dx) <= 2 * slop || kotlin.math.abs(dx) < 1.5f * kotlin.math.abs(e.y - downY)) return false
                val row = rv.findChildViewUnder(downX, downY) as? SwipeRevealLayout
                return row == null || !row.swipeable || (dx > 0 && !row.isOpen)
            }
        })
        // Scrolling away from a swiped row closes it.
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_DRAGGING || cleaner?.openId == null) return
                cleaner?.openId = null
                closeSwiped()
            }
        })
    }

    /** First row of the page just added by 더보기, or -1: those rows rise and fade in one after another. */
    private var revealFrom = -1

    private fun reveal(v: View, position: Int) {
        if (revealFrom < 0 || position < revealFrom) return
        val d = v.resources.displayMetrics.density
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = 28 * d
        v.animate().alpha(1f).translationY(0f)
            .setStartDelay((position - revealFrom) * REVEAL_STAGGER_MS)
            .setDuration(REVEAL_MS).setInterpolator(EASE_OUT).start()
    }

    /** After a page comes in, the list glides up so the first new rows come into view. */
    private fun glideToReveal() {
        val rv = list ?: return
        rv.post {
            val d = rv.resources.displayMetrics.density
            rv.smoothScrollBy(0, (GLIDE_DP * d).toInt(), EASE_OUT, GLIDE_MS)
            rv.postDelayed({ revealFrom = -1 }, REVEAL_MS + RECENT_MORE * REVEAL_STAGGER_MS)
        }
    }

    override fun getItemCount() = rows.size

    /** 1 and 3 are cards (one column each), the rest spans the width. */
    override fun getItemViewType(position: Int) = when (val row = rows[position]) {
        is Row.Header -> if (row.clean) 4 else 0
        is Row.Item -> if (row.recent) 3 else 1
        is Row.More -> 2
    }

    private fun showMore() {
        loadingMore = false
        recentShown += RECENT_MORE
        last?.invoke()
    }

    /** The user pulled up at the end of the list: if it ends with 더보기, the spinner turns a moment, then the next page. */
    fun onReachedEnd(list: RecyclerView) {
        if (loadingMore || rows.lastOrNull() !is Row.More) return
        loadingMore = true
        list.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        notifyItemChanged(rows.size - 1)
        list.postDelayed({ if (loadingMore) showMore() }, MORE_DELAY_MS)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        if (viewType == 2) {
            val d = parent.resources.displayMetrics.density
            // Hint line at the very end: "↑ 위로 쓸어 올려 더보기 (n개 더)"; pulling up there spins and loads the next page.
            val row = android.widget.LinearLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
                minimumHeight = (48 * d).toInt()
                // The list's own bottom padding keeps it clear of the + button; extra room here would make the
                // end look reached while the list can still scroll, so the first pull would only scroll.
                setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
            }
            val spin = com.google.android.material.progressindicator.CircularProgressIndicator(parent.context).apply {
                isIndeterminate = true
                indicatorSize = (18 * d).toInt()
                trackThickness = (2 * d).toInt()
                setIndicatorColor(androidx.core.content.ContextCompat.getColor(parent.context, R.color.text_muted))
                layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = (10 * d).toInt() }
                visibility = View.GONE
                tag = "spin"
            }
            val t = TextView(parent.context).apply {
                textSize = 13f
                setTextColor(androidx.core.content.ContextCompat.getColor(parent.context, R.color.text_muted))
                tag = "text"
            }
            row.addView(spin)
            row.addView(t)
            return object : RecyclerView.ViewHolder(row) {}
        }
        val layout = when (viewType) { 0 -> R.layout.item_section; 4 -> R.layout.item_section_clean; else -> R.layout.item_session }
        val view = inflater.inflate(layout, parent, false)
        if (compact) {
            val d = parent.resources.displayMetrics.density
            if (viewType == 4) {
                view.findViewById<View>(R.id.sectionTitle).setPaddingRelative((12 * d).toInt(), 0, (8 * d).toInt(), 0)
            } else if (viewType == 0) {
                view.setPaddingRelative((12 * d).toInt(), view.paddingTop, (12 * d).toInt(), view.paddingBottom)
            } else {
                (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                    it.marginStart = (8 * d).toInt()
                    it.marginEnd = (8 * d).toInt()
                }
            }
        }
        if (viewType == 3) return object : RecyclerView.ViewHolder(SwipeRevealLayout(parent.context, view)) {}
        return object : RecyclerView.ViewHolder(view) {}
    }

    /** A 최근 card: swipe to the trash button, or a check box while selecting. */
    private fun bindRecent(box: SwipeRevealLayout, s: SessionInfo) {
        val c = cleaner
        val selecting = c?.selecting == true
        val on = c?.isSelected(s) == true
        val blocked = c?.isBlocked(s) == true
        val card = box.card
        card.findViewById<android.widget.CheckBox>(R.id.pick).apply {
            visibility = if (selecting) View.VISIBLE else View.GONE
            isChecked = on
            isEnabled = !blocked
        }
        card.findViewById<View>(R.id.stateDot).visibility = if (selecting) View.GONE else View.VISIBLE
        card.setBackgroundResource(if (selecting && on) R.drawable.bg_card_selected else R.drawable.bg_card)
        card.isSelected = selecting && on // for screen readers
        card.alpha = if (selecting && blocked) 0.5f else 1f
        box.swipeable = c != null && !selecting && !blocked
        box.setOpen(box.swipeable && c?.openId == s.id, animate = false)
        box.onOpenChanged = { open ->
            if (open) {
                closeOthers(box)
                c?.openId = s.id
            } else if (c?.openId == s.id) c.openId = null
        }
        box.trash.setOnClickListener { c?.cleanOne(s) }
        if (selecting) {
            card.setOnClickListener { c?.toggle(s) }
            card.setOnLongClickListener { c?.toggle(s); true }
        }
    }

    private fun closeOthers(keep: SwipeRevealLayout) {
        val rv = list ?: return
        for (i in 0 until rv.childCount) (rv.getChildAt(i) as? SwipeRevealLayout)?.takeIf { it !== keep && it.isOpen }?.setOpen(false, animate = true)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.More -> holder.itemView.apply {
                val spin = findViewWithTag<View>("spin")
                val t = findViewWithTag<TextView>("text")
                t.text = if (loadingMore) context.getString(R.string.recent_loading) else context.getString(R.string.recent_more, row.left)
                if (loadingMore && spin.visibility != View.VISIBLE) {
                    // The line lifts a little and the spinner grows in, as the pull is answered.
                    val d = resources.displayMetrics.density
                    spin.visibility = View.VISIBLE
                    spin.alpha = 0f
                    spin.scaleX = 0.4f
                    spin.scaleY = 0.4f
                    spin.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(LIFT_MS).setInterpolator(EASE_OUT).start()
                    translationY = 16 * d
                    animate().translationY(0f).setDuration(LIFT_MS).setInterpolator(EASE_OUT).start()
                } else if (!loadingMore) {
                    spin.visibility = View.GONE
                }
                setOnClickListener { list?.let { onReachedEnd(it) } ?: showMore() }
                reveal(this, position)
            }
            is Row.Header -> if (row.clean) {
                holder.itemView.findViewById<TextView>(R.id.sectionTitle).text = row.title
                holder.itemView.findViewById<View>(R.id.sectionClean).apply {
                    visibility = if (cleaner?.selecting == true) View.INVISIBLE else View.VISIBLE
                    setOnClickListener { cleaner?.start() }
                }
            } else (holder.itemView as TextView).apply {
                text = row.title
                val d = resources.displayMetrics.density
                setPaddingRelative(paddingStart, ((if (position == 0 && tightTop) 8 else 24) * d).toInt(), paddingEnd, paddingBottom)
            }
            is Row.Item -> {
                val s = row.session
                val swipe = holder.itemView as? SwipeRevealLayout
                val v = swipe?.card ?: holder.itemView
                reveal(holder.itemView, position)
                v.findViewById<TextView>(R.id.title).text = s.displayTitle
                v.findViewById<View>(R.id.pcBadge).visibility = if (s.isExternal) View.VISIBLE else View.GONE
                v.findViewById<TextView>(R.id.adminBadge).apply {
                    visibility = if (s.isAdmin) View.VISIBLE else View.GONE
                    if (s.isAdmin) setAdminShield(11)
                }
                val live = s.isExternal || s.isRunningHost
                v.findViewById<View>(R.id.stateDot).backgroundTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(v.context, if (live) R.color.live else R.color.text_muted),
                )
                // Under the name: the AI CLI's mark (one colour) and the folder; the shell only when there is no folder.
                val mark = v.findViewById<android.widget.ImageView>(R.id.agentMark)
                val markRes = when (s.agent) {
                    "claude" -> R.drawable.ic_agent_claude
                    "gpt" -> R.drawable.ic_agent_gpt
                    "qwen" -> R.drawable.ic_agent_qwen
                    else -> 0
                }
                mark.visibility = if (markRes == 0) View.GONE else View.VISIBLE
                if (markRes != 0) mark.setImageResource(markRes)
                v.findViewById<TextView>(R.id.branch).apply {
                    text = s.branch.orEmpty()
                    visibility = if (s.branch != null) View.VISIBLE else View.GONE
                    contentDescription = s.branch?.let { context.getString(R.string.branch_desc, it) }
                }
                val detail = v.findViewById<TextView>(R.id.detail)
                detail.text = if (s.isFavoriteStub) s.cwd + " · " + v.context.getString(R.string.favorite_no_record)
                    else s.cwd.ifBlank { if (s.isExternal) "" else s.shell }
                detail.contentDescription = listOfNotNull(
                    when (s.agent) { "claude" -> "Claude"; "gpt" -> "GPT"; "qwen" -> "Qwen"; else -> null }, detail.text.toString().ifBlank { null },
                ).joinToString(", ")
                val state = v.findViewById<TextView>(R.id.agentState)
                val (label, color) = when (s.agentState) {
                    com.neststudio.pocketshell.core.AgentState.WAITING -> R.string.agent_waiting to R.color.attention
                    com.neststudio.pocketshell.core.AgentState.WORKING -> R.string.agent_working to R.color.accent
                    com.neststudio.pocketshell.core.AgentState.DONE -> R.string.agent_done to R.color.text_secondary
                    else -> 0 to 0
                }
                if (label == 0 || !live) {
                    state.visibility = View.GONE
                } else {
                    state.visibility = View.VISIBLE
                    state.setText(label)
                    state.setTextColor(androidx.core.content.ContextCompat.getColor(v.context, color))
                }
                val time = v.findViewById<TextView>(R.id.time)
                // External consoles: the host reports the last title/folder/screen change (older hosts: always now).
                time.text = formatTime(s.lastActivity)
                time.visibility = if (time.text.isNullOrBlank()) View.GONE else View.VISIBLE
                // A web server runs in this project's folder (host ≥ 0.2.88): open it in the web view.
                val webHere = v.findViewById<View>(R.id.webHere)
                val selecting = cleaner?.selecting == true
                webHere.visibility = if (s.webPorts.isNotEmpty() && !guest && !selecting) View.VISIBLE else View.GONE
                webHere.setOnClickListener { openProjectWeb(v.context, s) }
                // Selecting is for 최근 only: a tap on another card must not open it by mistake.
                v.setOnClickListener { if (!selecting) onClick(s) }
                v.setOnLongClickListener { if (!selecting) onLongClick(s); true }
                if (swipe != null) bindRecent(swipe, s) else if (cleaner?.supported == true) v.alpha = if (selecting) 0.5f else 1f
            }
        }
    }

    /** The project's web server in the web view (http://localhost:port, opened by the PC); several → pick one. */
    private fun openProjectWeb(context: android.content.Context, s: SessionInfo) {
        val ports = s.webPorts
        fun open(port: Int) = context.startActivity(WebActivity.intent(context, "http://localhost:$port"))
        if (ports.size == 1) {
            open(ports[0])
            return
        }
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.web_project_pick, s.displayTitle))
            .setItems(ports.map { "localhost:$it" }.toTypedArray()) { _, which -> open(ports[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun formatTime(iso: String): String {
        if (iso.isBlank()) return ""
        return try {
            com.neststudio.pocketshell.core.SessionTime.short(OffsetDateTime.parse(iso).toInstant(), java.time.Instant.now(), ZoneId.systemDefault())
        } catch (e: DateTimeParseException) {
            iso
        }
    }
}

/** 최근 rows shown first in the session list, then added per 더보기. */
private const val RECENT_PAGE = 20
private const val RECENT_MORE = 10

/** How long the spinner turns before the next page of 최근 comes in. */
private const val MORE_DELAY_MS = 750L

/** 더보기 motion: one ease-out curve (fast start, long soft landing) for every part. */
private val EASE_OUT = android.view.animation.PathInterpolator(0.16f, 1f, 0.3f, 1f)
private const val LIFT_MS = 320L
private const val REVEAL_MS = 520L
private const val REVEAL_STAGGER_MS = 55L
private const val GLIDE_MS = 700
private const val GLIDE_DP = 160

/** Sessions listed in the update confirmation before "and n more". */
private const val UPDATE_SESSION_LINES = 8
