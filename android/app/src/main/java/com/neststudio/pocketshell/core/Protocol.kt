package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Session model (DESIGN.md §3). Only fields the app uses are kept. */
data class SessionInfo(
    val id: String,
    val kind: String,
    val title: String,
    val shell: String,
    val cwd: String,
    val state: String,
    val createdAt: String,
    val lastActivity: String,
    val cols: Int,
    val rows: Int,
    val pid: Int?,
    val resumedFrom: String?,
    /** External only: AI CLI running in the console ("claude" | "gpt" | "qwen"). */
    val agent: String? = null,
    /** Live AI sessions: [AgentState] value, null when the host does not know (or is older than 0.2.59). */
    val agentState: String? = null,
    /** The question shown while [agentState] is waiting. */
    val prompt: AgentPrompt? = null,
    /** The host may delete this session's folder with it (a folder right under a project root; host ≥ 0.2.62). */
    val folderDeletable: Boolean = false,
    /** Web servers running in the session's folder (listening ports, host ≥ 0.2.88). */
    val webPorts: List<Int> = emptyList(),
    /** People the session is shared with, open PINs included (owner's list, host ≥ 0.2.95). */
    val shares: Int = 0,
    /** Answer to a new AI session: one was already open in that folder, this is it (host ≥ 0.2.136). */
    val reused: Boolean = false,
    /** Git branch of the folder (owner's list, host ≥ 0.2.193); null outside a repository. */
    val branch: String? = null,
    /** The folder is a linked git worktree (host ≥ 0.2.193). */
    val worktree: Boolean = false,
    /** Admin terminal (host ≥ 0.2.239): the device id of the phone that opened it and alone may use it. */
    val adminDevice: String? = null,
    /** Admin terminal: what this phone signs to type in it again. */
    val adminSid: String? = null,
) {
    val isAdmin: Boolean get() = adminDevice != null

    val isExternal: Boolean get() = kind == KIND_EXTERNAL

    /**
     * Name shown for the session (list card, terminal top bar): the project folder's name when the folder is known.
     * Claude Code / Codex set the window title to the conversation's topic ("✳ 조작 가능한 모든 것 MCP"), which says
     * little about where it runs. Without a folder: the title, then the shell, then the id.
     */
    val displayTitle: String
        get() = title.takeIf { (kind == KIND_HOST || kind == KIND_HISTORY) && BatchFiles.isBatch(it) } // a .bat run from the files: its name
            ?: projectName(cwd) ?: title.ifBlank { shell.ifBlank { id } }

    /** Shown under 최근; opening it POSTs resume (host history, or a closed PC console reopened in its folder). */
    val isHistory: Boolean get() = kind == KIND_HISTORY || kind == KIND_RECENT || (kind == KIND_HOST && state == STATE_EXITED)
    val isRunningHost: Boolean get() = kind == KIND_HOST && state == STATE_RUNNING
    /** A starred folder with no session or record left: opening it starts a new session there. */
    val isFavoriteStub: Boolean get() = kind == KIND_FAVORITE

    companion object {
        const val KIND_HOST = "host"
        const val KIND_EXTERNAL = "external"
        const val KIND_HISTORY = "history"
        /** A PC console that was closed (host ≥ 0.2.13). */
        const val KIND_RECENT = "recent"
        /** Made by the app (not the host): a starred folder without any session ([isFavoriteStub]). */
        const val KIND_FAVORITE = "favorite"
        const val STATE_RUNNING = "running"
        const val STATE_EXITED = "exited"

        /** Last folder name of a PC path ("E:\AIWork\flowdesk\" → "flowdesk", "C:\" → "C:"), null when blank. */
        fun projectName(cwd: String): String? =
            cwd.trim().trimEnd('\\', '/').substringAfterLast('\\').substringAfterLast('/').ifBlank { null }

        fun fromJson(o: JSONObject): SessionInfo = SessionInfo(
            id = o.getString("id"),
            kind = o.optString("kind", KIND_HOST),
            title = o.optString("title", ""),
            shell = o.optString("shell", ""),
            cwd = o.optString("cwd", ""),
            state = o.optString("state", STATE_RUNNING),
            createdAt = o.optString("createdAt", ""),
            lastActivity = o.optString("lastActivity", ""),
            cols = o.optInt("cols", 0),
            rows = o.optInt("rows", 0),
            pid = if (o.has("pid") && !o.isNull("pid")) o.optInt("pid") else null,
            resumedFrom = if (o.has("resumedFrom") && !o.isNull("resumedFrom")) o.optString("resumedFrom") else null,
            agent = if (o.has("agent") && !o.isNull("agent")) o.optString("agent") else null,
            agentState = if (o.has("agentState") && !o.isNull("agentState")) o.optString("agentState") else null,
            prompt = AgentPrompt.fromJson(o.optJSONObject("prompt")),
            folderDeletable = o.optBoolean("folderDeletable", false),
            webPorts = o.optJSONArray("webPorts")?.let { a -> (0 until a.length()).map { a.optInt(it) }.filter { it in 1..65535 } }.orEmpty(),
            shares = o.optInt("shares", 0).coerceAtLeast(0),
            reused = o.optBoolean("reused", false),
            branch = if (o.has("branch") && !o.isNull("branch")) o.optString("branch").ifBlank { null } else null,
            worktree = o.optBoolean("worktree", false),
            adminDevice = if (o.has("adminDevice") && !o.isNull("adminDevice")) o.optString("adminDevice") else null,
            adminSid = if (o.has("adminSid") && !o.isNull("adminSid")) o.optString("adminSid") else null,
        )

        /** Starred folders in `GET /api/sessions` (host ≥ 0.2.133; older hosts: none). */
        fun favoritesFromJson(text: String): List<String> {
            val arr = JSONObject(text).optJSONArray("favorites") ?: return emptyList()
            return (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
        }

        /** A starred folder that has no session: [isFavoriteStub]. */
        fun favoriteStub(cwd: String): SessionInfo =
            SessionInfo(id = "fav:" + SessionSections.dirKey(cwd), kind = KIND_FAVORITE, title = "", shell = "", cwd = cwd,
                state = "", createdAt = "", lastActivity = "", cols = 0, rows = 0, pid = null, resumedFrom = null)

        /** Parses `GET /api/sessions` → `{sessions:[...]}`. */
        fun listFromJson(text: String): List<SessionInfo> {
            val arr: JSONArray = JSONObject(text).optJSONArray("sessions") ?: return emptyList()
            return (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        }
    }
}

/** What a long press on a session row offers. */
enum class SessionAction { GIT, WORKTREE_NEW, WORKTREE_REMOVE, END, NEW_TERMINAL, FAVORITE, CLEAN, SELECT, DELETE, DELETE_WITH_FOLDER }

object SessionActions {
    /**
     * A running session can be ended (its record stays under 최근) or deleted; a record can be deleted. A console
     * opened on the PC can only be ended. Deleting the folder too is offered only when the host allows it. A session with a folder offers
     * that project's git changes. [canClean] (host ≥ 0.2.224): the host checks any project folder and says why one
     * cannot be deleted, so that is always offered; a row under 최근 ([inRecent]) can also be cleaned or selected.
     */
    fun of(s: SessionInfo, canClean: Boolean = false, inRecent: Boolean = false): List<SessionAction> = buildList {
        if (s.isFavoriteStub) {
            add(SessionAction.FAVORITE)
            if (canClean) add(SessionAction.DELETE_WITH_FOLDER)
            return@buildList
        }
        if (s.isAdmin) { // leaves no record: ending is all there is
            add(SessionAction.END)
            return@buildList
        }
        // 세션 종료 comes first: it is what a long press on a live session is most often for.
        if (s.isExternal || s.isRunningHost) {
            add(SessionAction.END)
            if (s.isExternal) add(SessionAction.NEW_TERMINAL) // a new PocketShell terminal in that console's folder
        }
        if (s.cwd.isNotBlank()) add(SessionAction.GIT)
        // A git folder: a parallel task in a new worktree; an ended worktree session: remove that worktree.
        if (s.branch != null && s.cwd.isNotBlank()) add(SessionAction.WORKTREE_NEW)
        if (s.worktree && s.isHistory && s.cwd.isNotBlank()) add(SessionAction.WORKTREE_REMOVE)
        if (s.cwd.isNotBlank()) add(SessionAction.FAVORITE) // 즐겨찾기 추가 / 해제
        if (canClean && inRecent) {
            add(SessionAction.CLEAN)
            add(SessionAction.SELECT)
        }
        addAll(manage(s, canClean))
    }

    private fun manage(s: SessionInfo, anyFolder: Boolean): List<SessionAction> = when {
        s.isExternal -> emptyList()
        else -> buildList {
            add(SessionAction.DELETE)
            if ((s.folderDeletable || anyFolder) && s.cwd.isNotBlank()) add(SessionAction.DELETE_WITH_FOLDER)
        }
    }
}

/** Session list split into the UI sections (실행 중 / 외부 / 즐겨찾기 / 최근). */
data class SessionSections(
    val running: List<SessionInfo>,
    val external: List<SessionInfo>,
    val recent: List<SessionInfo>,
    /** One row per starred folder, in the order starred: shown right above 최근. */
    val favorites: List<SessionInfo> = emptyList(),
) {
    companion object {
        /** 최근 shows every past session the PC remembers. */
        const val RECENT_ALL = Int.MAX_VALUE
        const val DEFAULT_RECENT_LIMIT = RECENT_ALL

        /**
         * [recentLimit]: newest N entries under 최근 ([RECENT_ALL] = all, 0 hides the section). Every folder worked in
         * is listed once (its newest record), newest first, also when that folder is open above.
         */
        fun of(all: List<SessionInfo>, recentLimit: Int = DEFAULT_RECENT_LIMIT, favorites: List<String> = emptyList()): SessionSections {
            val sessions = all.filterNot { isPlainCmd(it) || isSystem32Console(it) }
            val running = sessions.filter { it.isRunningHost }.sortedByDescending { it.lastActivity }
            val external = sessions.filter { it.isExternal }.sortedBy { it.pid ?: Int.MAX_VALUE }
            val history = sessions.filter { it.isHistory }.sortedByDescending { it.lastActivity }.distinctBy(::folderKey)
            // 즐겨찾기: per starred folder its newest record, else a stub that starts one there. A folder with a live
            // session is left out: that session is already listed above under 실행 중.
            val starred = favorites.map(::dirKey).filter { it.isNotEmpty() }.distinct()
            val open = (running + external).map { dirKey(it.cwd) }.toSet()
            val favs = favorites.filter { dirKey(it).isNotEmpty() }.distinctBy(::dirKey).filterNot { dirKey(it) in open }.map { f ->
                val key = dirKey(f)
                history.firstOrNull { dirKey(it.cwd) == key } ?: SessionInfo.favoriteStub(f)
            }
            val recent = history.filterNot { dirKey(it.cwd) in starred }.take(recentLimit.coerceAtLeast(0))
            return SessionSections(running, external, recent, favs)
        }

        /** [cwd] is one of the starred [favorites] (folder compared the Windows way). */
        fun isFavorite(favorites: List<String>, cwd: String): Boolean {
            val key = dirKey(cwd)
            return key.isNotEmpty() && favorites.any { dirKey(it) == key }
        }

        /**
         * A PC console still titled with cmd's own path ("C:\WINDOWS\System32\cmd.exe", "관리자: …"): nothing named
         * runs in it, so it is not listed under 외부 or 최근.
         */
        private fun isPlainCmd(s: SessionInfo): Boolean =
            (s.isExternal || s.kind == SessionInfo.KIND_RECENT) &&
                s.title.trim().endsWith("\\system32\\cmd.exe", ignoreCase = true)

        /**
         * A PC console sitting in C:\Windows\System32 (where an administrator terminal opens): no project there, so
         * it is not listed under 외부 or 최근. A live console with Claude/GPT running in it still shows.
         */
        private fun isSystem32Console(s: SessionInfo): Boolean =
            !s.isRunningHost && !(s.isExternal && s.agent != null) && SYSTEM32.matches(s.cwd.trim().trimEnd('\\', '/'))

        private val SYSTEM32 = Regex("""^[A-Za-z]:\\windows\\system32$""", RegexOption.IGNORE_CASE)

        /** The folder, case and trailing separator ignored (as on Windows); no folder → the session's own id. */
        private fun folderKey(s: SessionInfo): String {
            val dir = dirKey(s.cwd)
            return if (dir.isEmpty()) "id:" + s.id else dir
        }

        /** A PC folder compared the Windows way: case and trailing separator ignored. */
        fun dirKey(cwd: String): String = cwd.trim().trimEnd('\\', '/').lowercase()

        /**
         * What a home screen shortcut to a project folder opens: a live session there (newest activity first), else
         * the newest closed one (opening it resumes), else null.
         */
        fun forFolder(all: List<SessionInfo>, cwd: String): SessionInfo? {
            val key = dirKey(cwd)
            if (key.isEmpty()) return null
            val here = all.filter { dirKey(it.cwd) == key }
            return here.filter { it.isRunningHost || it.isExternal }.maxByOrNull { it.lastActivity }
                ?: here.filter { it.isHistory }.maxByOrNull { it.lastActivity }
        }
    }
}

/** Server → client text control messages on the WebSocket (DESIGN.md §5). */
sealed class ServerMessage {
    data class Hello(val session: SessionInfo?) : ServerMessage()
    data class Size(val cols: Int, val rows: Int) : ServerMessage()
    data class Exit(val code: Int) : ServerMessage()
    data object ReplayEnd : ServerMessage()
    /** Admin terminal: the PC did not accept what was typed on this connection (key or order). */
    data object InputRefused : ServerMessage()
    /** External consoles: lines that scrolled off the PC window before this connection (oldest first). */
    data class History(val lines: List<String>) : ServerMessage()
    data class Unknown(val type: String) : ServerMessage()

    companion object {
        /** Returns null for text that is not a JSON object with a "type" string. */
        fun parse(text: String): ServerMessage? {
            val o = try {
                JSONObject(text)
            } catch (e: JSONException) {
                return null
            }
            val type = o.optString("type", "")
            if (type.isEmpty()) return null
            return when (type) {
                "hello" -> Hello(o.optJSONObject("session")?.let { runCatching { SessionInfo.fromJson(it) }.getOrNull() })
                "size" -> Size(o.optInt("cols", 0), o.optInt("rows", 0))
                "exit" -> Exit(o.optInt("code", 0))
                "replay-end" -> ReplayEnd
                "input-refused" -> InputRefused
                "history" -> History(o.optJSONArray("lines")?.let { a -> (0 until a.length()).map { a.optString(it, "") } } ?: emptyList())
                else -> Unknown(type)
            }
        }
    }
}

/** Client → server messages and the WebSocket URL. */
object ClientProtocol {
    fun resizeMessage(cols: Int, rows: Int): String =
        JSONObject().put("type", "resize").put("cols", cols).put("rows", rows).toString()

    /**
     * `wss://host:port/ws/sessions/{id}?client=android&cols=N&rows=N&openPcTab=1`.
     * The token is sent only in the `Authorization: Bearer` header, never in the URL (keeps it out of logs).
     */
    /** [history]: how much past output to replay (hosts before 0.2.109 ignore it and send everything). */
    fun webSocketUrl(
        host: String, port: Int, sessionId: String, cols: Int, rows: Int, openPcTab: Boolean,
        history: TerminalHistory = TerminalHistory.ALL,
    ): String {
        val limit = if (history.replayKb > 0) "&replayKb=${history.replayKb}&historyLines=${history.historyLines}" else ""
        return "wss://${authority(host, port)}/ws/sessions/${urlEncode(sessionId)}" +
            "?client=android&cols=$cols&rows=$rows&openPcTab=${if (openPcTab) 1 else 0}" + limit
    }

    /** `wss://host:port/ws/tunnel?host=T&port=P` (host ≥ 0.2.81): a TCP connection from the PC to T:P. */
    fun tunnelUrl(host: String, port: Int, target: String, targetPort: Int): String {
        return "wss://${authority(host, port)}/ws/tunnel?host=${urlEncode(target)}&port=$targetPort"
    }

    /** PC 화면 (view only): H.264 frames of the PC desktop, see [ScreenProtocol]. */
    fun screenUrl(host: String, port: Int, quality: ScreenQuality.Ask, monitor: Int = 0): String =
        "wss://${authority(host, port)}/ws/screen?${ScreenProtocol.query(quality, monitor)}"

    fun baseUrl(host: String, port: Int): String = "https://${authority(host, port)}"

    /**
     * A stored host entry may carry its own port (`myhome.iptime.org:17380`, `[fd7a::1]:7380`: a router port forward
     * whose outside port differs from the PC's); a plain entry (`192.168.0.5`, `fd7a::1`) uses [defaultPort].
     */
    fun endpoint(entry: String, defaultPort: Int): Pair<String, Int> {
        val s = entry.trim()
        val explicit = (s.startsWith("[") && s.contains("]:")) || (!s.startsWith("[") && s.count { it == ':' } == 1)
        val a = HostAddress.parse(s) ?: return s.removePrefix("[").removeSuffix("]") to defaultPort
        return a.host to (if (explicit) a.port else defaultPort)
    }

    /** Host entry with [port] (only when it differs from [defaultPort]) as stored in Pairing.hosts. */
    fun entry(host: String, port: Int, defaultPort: Int): String {
        if (port == defaultPort) return host
        return (if (host.contains(':')) "[$host]" else host) + ":" + port
    }

    private fun authority(entry: String, defaultPort: Int): String {
        val (host, port) = endpoint(entry, defaultPort)
        val h = if (host.contains(':')) "[$host]" else host
        return "$h:$port"
    }

    private fun urlEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
