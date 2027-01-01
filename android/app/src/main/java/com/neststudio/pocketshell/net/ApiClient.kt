package com.neststudio.pocketshell.net

import com.neststudio.pocketshell.core.AgentEvents
import com.neststudio.pocketshell.core.ClaimResult
import com.neststudio.pocketshell.core.ClientProtocol
import com.neststudio.pocketshell.core.FileListing
import com.neststudio.pocketshell.core.FingerprintHostnameVerifier
import com.neststudio.pocketshell.core.FingerprintTrustManager
import com.neststudio.pocketshell.core.ProjectOptions
import com.neststudio.pocketshell.core.RecentClean
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.core.serverErrorText
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/** Non-2xx HTTP response. [body] is the raw response body (e.g. the 409 `{error, runningSessions}`). */
class ApiException(val code: Int, message: String, val body: String = "") : IOException(message)

object PinnedHttp {
    /** OkHttp client that trusts only the certificate with [fingerprint] (DESIGN.md §2). */
    fun client(fingerprint: String): OkHttpClient {
        val tm = FingerprintTrustManager(fingerprint)
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(null, arrayOf(tm), SecureRandom())
        return OkHttpClient.Builder()
            .socketFactory(NoDelaySockets)
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier(FingerprintHostnameVerifier(fingerprint))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Small messages leave at once: with Nagle's algorithm (Java's default) a click or a typed character sent right after
 * another one waits until the PC acknowledged that one, which Windows puts off for up to 200 ms.
 */
private object NoDelaySockets : javax.net.SocketFactory() {
    private val base = getDefault()
    private fun java.net.Socket.quick() = apply { tcpNoDelay = true }
    override fun createSocket() = base.createSocket().quick()
    override fun createSocket(host: String, port: Int) = base.createSocket(host, port).quick()
    override fun createSocket(host: String, port: Int, local: java.net.InetAddress, localPort: Int) = base.createSocket(host, port, local, localPort).quick()
    override fun createSocket(host: java.net.InetAddress, port: Int) = base.createSocket(host, port).quick()
    override fun createSocket(host: java.net.InetAddress, port: Int, local: java.net.InetAddress, localPort: Int) =
        base.createSocket(host, port, local, localPort).quick()
}

/**
 * REST client for the host (DESIGN.md §4). Each request tries the hosts in [HostSelector] order (Tailscale first
 * when it is on, then same LAN) and moves to the next host only on a connection-level failure.
 */
class ApiClient(
    val hosts: HostSelector,
    private val port: Int,
    private val token: String?,
    val http: OkHttpClient,
) {
    constructor(hosts: List<String>, port: Int, token: String?, http: OkHttpClient) :
        this(HostSelector.fixed(hosts), port, token, http)

    suspend fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        auth: Boolean = true,
        rawBody: RequestBody? = null,
        client: OkHttpClient = http,
        /**
         * Typed into a terminal (input, prompt answers): after a failure that may have reached the PC (anything but a
         * failed connect) it is not sent again to another address or on a later pass; [MaybeDeliveredException] instead.
         */
        once: Boolean = false,
    ): String {
        val reqBody = when {
            rawBody != null -> rawBody
            body != null -> body.toString().toRequestBody(JSON)
            method == "POST" -> "{}".toRequestBody(JSON)
            else -> null
        }
        return call(method, path, reqBody, auth, client, once) { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw ApiException(resp.code, httpErrorMessage(resp.code, text), text)
            text
        }
    }

    /**
     * Sends the request to the hosts in order and hands the first response to [handle]. Only a failure to get a
     * response moves to the next host; an error inside [handle] (e.g. a download cut off) is not retried, since it
     * may already have written data.
     */
    private suspend fun <T> call(
        method: String,
        path: String,
        reqBody: RequestBody?,
        auth: Boolean,
        client: OkHttpClient,
        once: Boolean = false,
        handle: (Response) -> T,
    ): T = withContext(Dispatchers.IO) {
        var attempt = 0
        while (true) {
            val failures = ArrayList<String>()
            var lastError: IOException? = null
            var allRefused = true
            for (host in hosts.ordered()) {
                val builder = Request.Builder().url(ClientProtocol.baseUrl(host, port) + path)
                if (auth && token != null) builder.header("Authorization", "Bearer $token")
                builder.method(method, reqBody)
                // Cancelling the coroutine (the transfer's 취소 button, leaving the screen) cancels the call, so a blocked
                // read or write stops at once and the network goes quiet.
                val httpCall = client.newCall(builder.build())
                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { if (!finished.get()) httpCall.cancel() }
                }
                try {
                    val resp = try {
                        httpCall.execute()
                    } catch (e: IOException) {
                        ensureActive()
                        lastError = e
                        if (e !is ConnectException) allRefused = false
                        if (once && !com.neststudio.pocketshell.core.OutboxRules.undelivered(e)) {
                            throw com.neststudio.pocketshell.core.MaybeDeliveredException("$host: ${e.message ?: e.javaClass.simpleName}", e)
                        }
                        failures.add("$host: ${e.message ?: e.javaClass.simpleName}")
                        warn("$method $path via $host failed", e)
                        continue
                    }
                    hosts.reportSuccess(host)
                    return@withContext try {
                        resp.use(handle)
                    } catch (e: IOException) {
                        ensureActive() // cut off by a cancel: a CancellationException, not an error to show
                        throw e
                    }
                } finally {
                    finished.set(true)
                    watcher.cancel()
                }
            }
            // Every address refused at once: the phone's network is mid-change (Wi-Fi handover). Or the app has just
            // turned Tailscale back on: until the tunnel is up, connects go out over mobile data and time out or are
            // aborted (ECONNABORTED) when the VPN comes up. Drop pooled connections and try again shortly.
            if (failures.isNotEmpty() && (allRefused || networkSettling()) && attempt < RETRY_DELAYS_MS.size) {
                client.connectionPool.evictAll()
                delay(RETRY_DELAYS_MS[attempt++])
                continue
            }
            if (failures.size <= 1) throw lastError ?: IOException("접속할 호스트가 없습니다")
            throw IOException(failures.joinToString("\n"), lastError)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun q(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    suspend fun session(id: String): SessionInfo = SessionInfo.fromJson(JSONObject(request("GET", "/api/sessions/$id")))

    /** `GET /api/files?path=` — folder listing (hosts older than 0.2.20 answer 404). */
    suspend fun listFiles(path: String): FileListing = FileListing.parse(request("GET", "/api/files?path=${q(path)}"))

    /** `GET /api/files/search?path=&q=` (host ≥ 0.2.202): file names in [path] and all its subfolders. */
    suspend fun searchFiles(path: String, query: String): com.neststudio.pocketshell.core.FileSearchResult =
        com.neststudio.pocketshell.core.FileSearchResult.parse(request("GET", "/api/files/search?path=${q(path)}&q=${q(query)}"))

    /** `GET /api/files/content?path=` streamed into [out]; [progress] gets (bytes so far, total or -1). */
    suspend fun download(path: String, out: OutputStream, progress: (Long, Long) -> Unit = { _, _ -> }) {
        val slow = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        call("GET", com.neststudio.pocketshell.core.FilePreview.contentPath(path), null, true, slow) { resp ->
            if (!resp.isSuccessful) {
                val text = resp.body?.string().orEmpty()
                throw ApiException(resp.code, httpErrorMessage(resp.code, text), text)
            }
            val body = resp.body ?: throw IOException("빈 응답")
            val total = body.contentLength()
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    progress(done, total)
                }
            }
        }
    }

    /**
     * URL of `GET /api/files/content` for a player that makes its own requests (Range, seeking): on the host that
     * answered last (the file browser has just listed the folder), so there is no per-request host fallback.
     */
    fun contentUrl(path: String): String? =
        hosts.ordered().firstOrNull()?.let { ClientProtocol.baseUrl(it, port) + com.neststudio.pocketshell.core.FilePreview.contentPath(path) }

    /** Headers the host wants on every request (the device token). */
    fun authHeaders(): Map<String, String> = token?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap()

    /** `GET /api/app/android` — the phone app the PC host ships (version, name, size, sha256); 404 when it has none. */
    suspend fun androidApp(): String = request("GET", "/api/app/android")

    /** `GET /api/app/android/apk` handed to [handle] as (stream, length or -1). */
    suspend fun <T> androidApk(handle: (java.io.InputStream, Long) -> T): T {
        val slow = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        return call("GET", "/api/app/android/apk", null, true, slow) { resp ->
            if (!resp.isSuccessful) {
                val text = resp.body?.string().orEmpty()
                throw ApiException(resp.code, httpErrorMessage(resp.code, text), text)
            }
            val body = resp.body ?: throw IOException("빈 응답")
            body.byteStream().use { handle(it, body.contentLength()) }
        }
    }

    /** `POST /api/files/upload?dir=&name=[&overwrite=1]`; 409 when the file exists and !overwrite. */
    suspend fun upload(dir: String, name: String, body: RequestBody, overwrite: Boolean) {
        val slow = http.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
        val ow = if (overwrite) "&overwrite=1" else ""
        request("POST", "/api/files/upload?dir=${q(dir)}&name=${q(name)}$ow", rawBody = body, client = slow)
    }

    /**
     * `PUT /api/files/content?path=&expected=[&force=1]` (host ≥ 0.2.196): saves an edited text file. [expected] is the
     * SHA-256 of the bytes loaded; 409 `{code:"changed", sha256}` when the PC's file is no longer that. Sent once (no
     * retry on another address after it may have arrived). Returns the saved file's SHA-256.
     */
    suspend fun saveText(path: String, bytes: ByteArray, expected: String, force: Boolean): String {
        val f = if (force) "&force=1" else ""
        val text = request(
            "PUT", "/api/files/content?path=${q(path)}&expected=${q(expected)}$f",
            rawBody = bytes.toRequestBody("text/plain; charset=utf-8".toMediaType()), once = true,
        )
        return JSONObject(text).getString("sha256")
    }

    /** `GET /api/schedules` (host ≥ 0.2.196). */
    suspend fun schedules(): List<com.neststudio.pocketshell.core.ScheduleEntry> =
        com.neststudio.pocketshell.core.ScheduleEntry.parseList(request("GET", "/api/schedules"))

    /** Creates ([ScheduleEntry.id] empty) or replaces a scheduled task; returns it as the PC saved it. */
    suspend fun saveSchedule(e: com.neststudio.pocketshell.core.ScheduleEntry): com.neststudio.pocketshell.core.ScheduleEntry {
        val text = if (e.id.isEmpty()) request("POST", "/api/schedules", e.toJson(), once = true) else request("PUT", "/api/schedules/${q(e.id)}", e.toJson())
        return com.neststudio.pocketshell.core.ScheduleEntry.parse(JSONObject(text))
    }

    suspend fun deleteSchedule(id: String) {
        request("DELETE", "/api/schedules/${q(id)}")
    }

    /** Starts the task now; 409 while it is running. */
    suspend fun runSchedule(id: String) {
        request("POST", "/api/schedules/${q(id)}/run", once = true)
    }

    suspend fun scheduleRuns(id: String): List<com.neststudio.pocketshell.core.ScheduleRun> =
        com.neststudio.pocketshell.core.ScheduleRun.parseList(request("GET", "/api/schedules/${q(id)}/runs"))

    suspend fun scheduleLog(id: String, runId: String): String = request("GET", "/api/schedules/${q(id)}/runs/${q(runId)}/log")

    /**
     * Long poll for "an agent stopped" events after [after] (-1 = only ask where the log is). The host answers as soon
     * as there is one, or after [waitSeconds]; [client] must allow a read that long.
     */
    suspend fun events(after: Long, waitSeconds: Int, client: OkHttpClient): AgentEvents =
        AgentEvents.parse(request("GET", "/api/events?after=$after&wait=$waitSeconds&chats=1&archives=1", client = client))

    /** `GET /api/sessions/{id}/chat` (host ≥ 0.2.192): the AI CLI's conversation after [since] (null = its tail). */
    suspend fun chat(id: String, since: String?): com.neststudio.pocketshell.core.ChatPage {
        val q = if (since != null) "?since=${q(since)}" else ""
        return com.neststudio.pocketshell.core.ChatPage.parse(request("GET", "/api/sessions/$id/chat$q"))
    }

    /** The messages above [before] ("<transcript>:<offset>", host ≥ 0.2.226); an older host answers with the tail and no `start`. */
    suspend fun chatBefore(id: String, before: String): com.neststudio.pocketshell.core.ChatPage =
        com.neststudio.pocketshell.core.ChatPage.parse(request("GET", "/api/sessions/$id/chat?before=${q(before)}"))

    /** 내 질문 (host ≥ 0.2.226): what the person asked in the session's conversation, from its beginning. */
    suspend fun questions(id: String): com.neststudio.pocketshell.core.QuestionPage =
        com.neststudio.pocketshell.core.QuestionPage.parse(request("GET", "/api/sessions/$id/questions"))

    /** `GET /api/chats[?q=]` (general chat, host ≥ 0.2.206): [query] searches titles and message text. */
    suspend fun aiChats(query: String? = null): com.neststudio.pocketshell.core.AiChatList {
        val q = if (!query.isNullOrBlank()) "?q=${q(query.trim())}" else ""
        return com.neststudio.pocketshell.core.AiChatList.parse(request("GET", "/api/chats$q"))
    }

    suspend fun createAiChat(engine: String, project: String? = null): com.neststudio.pocketshell.core.AiChat =
        com.neststudio.pocketshell.core.AiChat.parse(request("POST", "/api/chats", JSONObject().put("engine", engine).putOpt("project", project)))

    /**
     * 질문 편집 / 다시 답변 (host ≥ 0.2.216): replaces the question [messageId] and forgets what came after it; [text] null
     * asks the same question again. Sent once.
     */
    suspend fun redoAiChat(id: String, messageId: String, text: String?, files: List<String>): com.neststudio.pocketshell.core.AiChatLive {
        val body = JSONObject().put("messageId", messageId)
        if (text != null) body.put("text", text).put("files", org.json.JSONArray(files))
        return com.neststudio.pocketshell.core.AiChatLive.parse(request("POST", "/api/chats/${q(id)}/redo", body, once = true))
    }

    /** Swaps the conversation with an earlier version (the present one is kept in its place). */
    suspend fun restoreAiChat(id: String, version: String): com.neststudio.pocketshell.core.AiChat =
        com.neststudio.pocketshell.core.AiChat.parse(request("POST", "/api/chats/${q(id)}/versions/${q(version)}", once = true))

    /** A small JPEG of a picture in the chat folder; 415 when the PC cannot make one. */
    suspend fun aiChatThumb(id: String, path: String): ByteArray = call("GET", "/api/chats/${q(id)}/thumb?path=${q(path)}", null, true, http) { resp ->
        if (!resp.isSuccessful) throw ApiException(resp.code, httpErrorMessage(resp.code, resp.body?.string().orEmpty()))
        resp.body?.bytes() ?: throw IOException("빈 응답")
    }

    /** 모든 챗 지침: the instructions added to every chat. */
    suspend fun aiChatInstructions(): String = JSONObject(request("GET", "/api/chats/settings")).optString("instructions")

    suspend fun setAiChatInstructions(text: String) {
        request("PUT", "/api/chats/settings", JSONObject().put("instructions", text))
    }

    suspend fun createAiChatProject(name: String): com.neststudio.pocketshell.core.AiChatProject =
        com.neststudio.pocketshell.core.AiChatProject.parse(request("POST", "/api/chat-projects", JSONObject().put("name", name), once = true))

    suspend fun aiChatProject(id: String): com.neststudio.pocketshell.core.AiChatProject =
        com.neststudio.pocketshell.core.AiChatProject.parse(request("GET", "/api/chat-projects/${q(id)}"))

    suspend fun updateAiChatProject(id: String, name: String? = null, instructions: String? = null): com.neststudio.pocketshell.core.AiChatProject =
        com.neststudio.pocketshell.core.AiChatProject.parse(
            request("PUT", "/api/chat-projects/${q(id)}", JSONObject().putOpt("name", name).putOpt("instructions", instructions)),
        )

    /** The project and its reference files; its chats stay. */
    suspend fun deleteAiChatProject(id: String) {
        request("DELETE", "/api/chat-projects/${q(id)}")
    }

    /** Uploads under [name], or "name-2.ext" … when the folder has one already (never overwrites); returns the name used. */
    suspend fun uploadUnique(dir: String, name: String, body: RequestBody): String {
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var n = 1
        while (true) {
            val candidate = if (n == 1) name else "$base-$n$ext"
            try {
                upload(dir, candidate, body, overwrite = false)
                return candidate
            } catch (e: ApiException) {
                if (e.code != 409 || n >= 50) throw e
                n++
            }
        }
    }

    suspend fun aiChat(id: String): com.neststudio.pocketshell.core.AiChat =
        com.neststudio.pocketshell.core.AiChat.parse(request("GET", "/api/chats/${q(id)}"))

    /** The answer being written; the PC holds the call up to 10 s until it changes from [since]. */
    suspend fun aiChatLive(id: String, since: Long): com.neststudio.pocketshell.core.AiChatLive =
        com.neststudio.pocketshell.core.AiChatLive.parse(request("GET", "/api/chats/${q(id)}/live?since=$since"))

    /** Sends a question ([files] = attachments already uploaded, relative to the chat folder); sent once. */
    /** [key]: the PC takes the same key only once. */
    suspend fun sendAiChat(id: String, text: String, files: List<String>, key: String? = null): com.neststudio.pocketshell.core.AiChatLive {
        val body = JSONObject().put("text", text).put("files", org.json.JSONArray(files)).putOpt("key", key)
        return com.neststudio.pocketshell.core.AiChatLive.parse(request("POST", "/api/chats/${q(id)}/send", body, once = true))
    }

    /** 승인 / 거절 of the waiting tool call [approvalId]; 409 when it no longer waits (answered, timed out, stopped). */
    suspend fun answerAiChat(id: String, approvalId: String, approve: Boolean) {
        request("POST", "/api/chats/${q(id)}/approval", JSONObject().put("id", approvalId).put("approve", approve), once = true)
    }

    suspend fun stopAiChat(id: String) {
        request("POST", "/api/chats/${q(id)}/stop")
    }

    /** Changes what is given; [effort], [style] "" = default, [project] "" = none (these three: host ≥ 0.2.216). */
    suspend fun updateAiChat(
        id: String, title: String? = null, pinned: Boolean? = null, model: String? = null,
        effort: String? = null, style: String? = null, project: String? = null,
    ): com.neststudio.pocketshell.core.AiChat {
        val body = JSONObject()
        if (title != null) body.put("title", title)
        if (pinned != null) body.put("pinned", pinned)
        if (model != null) body.put("model", model)
        if (effort != null) body.put("effort", effort)
        if (style != null) body.put("style", style)
        if (project != null) body.put("project", project)
        return com.neststudio.pocketshell.core.AiChat.parse(request("PUT", "/api/chats/${q(id)}", body))
    }

    suspend fun deleteAiChat(id: String) {
        request("DELETE", "/api/chats/${q(id)}")
    }

    /** 터미널로 이어가기: a terminal session in the chat folder continuing the same CLI conversation. */
    suspend fun aiChatTerminal(id: String): SessionInfo = SessionInfo.fromJson(JSONObject(request("POST", "/api/chats/${q(id)}/terminal")))

    /** Types [text] into a session without opening it (quick reply); [enter] adds the Enter key. */
    suspend fun sendInput(id: String, text: String, enter: Boolean) {
        request("POST", "/api/sessions/$id/input", JSONObject().put("text", text).put("enter", enter), once = true)
    }

    /**
     * `POST /api/sessions/{id}/answer` (host ≥ 0.2.195): picks [option] of the prompt [promptId] only if the session
     * still waits on exactly that prompt; otherwise 409 (the reason in the body) and nothing is typed.
     */
    suspend fun answerPrompt(id: String, promptId: String, option: Int) {
        request("POST", "/api/sessions/$id/answer", JSONObject().put("promptId", promptId).put("option", option), once = true)
    }

    /** `GET /api/system` (host ≥ 0.2.105; older hosts answer 404): CPU / GPU / RAM. */
    suspend fun pcLoad(): com.neststudio.pocketshell.core.PcLoad =
        com.neststudio.pocketshell.core.PcLoad.parse(request("GET", "/api/system"))

    suspend fun sessions(): List<SessionInfo> = SessionInfo.listFromJson(request("GET", "/api/sessions"))

    /**
     * Sessions, the starred folders and what the host can do with 최근. [all]: also what the host leaves out (PC windows
     * without an AI, past sessions in the user's profile; host ≥ 0.2.224, older ones list everything anyway).
     */
    suspend fun sessionList(all: Boolean = false): com.neststudio.pocketshell.core.SessionList =
        com.neststudio.pocketshell.core.SessionList.parse(request("GET", if (all) "/api/sessions?all=1" else "/api/sessions"))

    /** Counting files and moving a folder to the Recycle Bin can take a while. */
    private fun patient(): OkHttpClient = http.newBuilder().readTimeout(5, TimeUnit.MINUTES).build()

    /** `POST /api/recents/check`: what cleaning these 최근 rows would do; changes nothing. */
    suspend fun checkRecents(ids: List<String>): List<com.neststudio.pocketshell.core.RecentCheckItem> =
        RecentClean.parseCheck(request("POST", "/api/recents/check", RecentClean.request(ids), client = patient()))

    /** `POST /api/recents/clean`: off the list; [recycle] = the items whose folder goes to the PC's Recycle Bin too. */
    suspend fun cleanRecents(ids: List<String>, recycle: List<com.neststudio.pocketshell.core.RecentCheckItem>): com.neststudio.pocketshell.core.RecentCleanResult =
        RecentClean.parseResult(request("POST", "/api/recents/clean", RecentClean.request(ids, recycle), client = patient(), once = true))

    /** `POST /api/recents/restore`: 실행 취소 of a list-only clean-up ([records] from its result). */
    suspend fun restoreRecents(records: List<String>) {
        request("POST", "/api/recents/restore", RecentClean.request(records))
    }

    /** `POST /api/folders/check`: whether this project folder can be deleted, else why not, and what is in it. */
    suspend fun checkFolder(cwd: String): com.neststudio.pocketshell.core.RecentFolder =
        RecentClean.parseFolder(JSONObject(request("POST", "/api/folders/check", JSONObject().put("cwd", cwd), client = patient())))

    /** `POST /api/folders/delete`: the folder and its AI conversations to the Recycle Bin, its rows off the list. */
    suspend fun deleteFolder(path: String) {
        request("POST", "/api/folders/delete", JSONObject().put("cwd", path), client = patient(), once = true)
    }

    /** Stars ([on]) or unstars a project folder; returns the starred folders after the change. */
    suspend fun setFavorite(cwd: String, on: Boolean): List<String> =
        SessionInfo.favoritesFromJson(request("POST", "/api/favorites", JSONObject().put("cwd", cwd).put("on", on)))

    /** `GET /api/drives`: where the PC browser starts (host ≥ 0.2.73; older hosts answer 404). */
    /**
     * `POST /api/files/op` (host ≥ 0.2.76): [op] "copy" | "move" | "delete" | "rename" | "mkdir" on [paths], into
     * [dest] (copy, move, mkdir), with [name] (rename, mkdir).
     */
    suspend fun fileOp(op: String, paths: List<String>, dest: String? = null, name: String? = null): com.neststudio.pocketshell.core.FileOpResult {
        val body = JSONObject().put("op", op).put("paths", org.json.JSONArray(paths))
        if (dest != null) body.put("dest", dest)
        if (name != null) body.put("name", name)
        val slow = http.newBuilder().readTimeout(10, TimeUnit.MINUTES).build() // a big folder copy takes a while
        return com.neststudio.pocketshell.core.FileOpResult.parse(request("POST", "/api/files/op", body, client = slow))
    }

    /** `GET /api/archive` (DESIGN §18), or null on a PC that does not have it yet. */
    suspend fun archiveSupport(): com.neststudio.pocketshell.core.ArchiveSupport? = try {
        com.neststudio.pocketshell.core.ArchiveSupport.parse(request("GET", "/api/archive"))
    } catch (e: ApiException) {
        if (e.code == 404) null else throw e
    }

    /** What the archive [path] holds. The PC reads a big TAR.GZ for up to 20 s. */
    suspend fun archiveContents(path: String): com.neststudio.pocketshell.core.ArchiveContents =
        com.neststudio.pocketshell.core.ArchiveContents.parse(request("GET", "/api/archive/list?path=${q(path)}", client = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()))

    /** Starts a compression of [paths] into [dest]\\[name].[format] on the PC (a taken name gets " (2)"). */
    suspend fun compress(paths: List<String>, dest: String, name: String, format: String) {
        request("POST", "/api/archive/compress", JSONObject().put("paths", org.json.JSONArray(paths)).put("dest", dest).put("name", name).put("format", format), once = true)
    }

    /** Starts an extraction into a new folder in [dest], or with [conflict] ("skip" | "rename" | "overwrite") into [dest] itself. */
    suspend fun extractArchive(path: String, dest: String, conflict: String?) {
        val body = JSONObject().put("path", path).put("dest", dest)
        if (conflict != null) body.put("conflict", conflict)
        request("POST", "/api/archive/extract", body, once = true)
    }

    /** This phone's jobs on the PC: running ones and those whose end was not shown yet. */
    suspend fun archiveJobs(): List<com.neststudio.pocketshell.core.ArchiveJob> = com.neststudio.pocketshell.core.ArchiveJob.parseList(request("GET", "/api/archive/jobs"))

    /** Stops a running job; a finished one is taken off the list. */
    suspend fun removeArchiveJob(id: String) {
        request("DELETE", "/api/archive/jobs/${q(id)}")
    }

    /** A TCP connection from the PC to [target]:[targetPort] for the web view (blocking, host ≥ 0.2.81). */
    fun openTunnel(target: String, targetPort: Int): WebTunnel = WebTunnel.open(http, hosts, port, token, target, targetPort)

    /** PC 화면 (`/ws/screen`): blocking, see [ScreenSocket.open]. */
    fun openScreen(quality: com.neststudio.pocketshell.core.ScreenQuality.Ask, monitor: Int, listener: ScreenSocket.Listener): ScreenSocket =
        ScreenSocket.open(http, hosts, port, token, quality, monitor, listener)

    suspend fun places(): List<com.neststudio.pocketshell.core.PcPlace> =
        com.neststudio.pocketshell.core.PcPlace.parseList(request("GET", "/api/drives"))

    /**
     * New session; [shell] null = the host's default shell, [cwd] the folder it starts in, [agent] an AI CLI id
     * ("claude" | "codex") the host starts in it (host ≥ 0.2.73).
     */
    suspend fun createSession(
        shell: String?, title: String?, cols: Int?, rows: Int?, cwd: String? = null, agent: String? = null,
    ): SessionInfo {
        val body = JSONObject()
        if (!shell.isNullOrBlank()) body.put("shell", shell)
        if (!cwd.isNullOrBlank()) body.put("cwd", cwd)
        if (!agent.isNullOrBlank()) body.put("agent", agent)
        if (!title.isNullOrBlank()) body.put("title", title)
        if (cols != null && rows != null) body.put("cols", cols).put("rows", rows)
        return SessionInfo.fromJson(JSONObject(request("POST", "/api/sessions", body)))
    }

    /** Admin terminals (host ≥ 0.2.239, DESIGN.md §20); older hosts answer 404. */
    suspend fun adminStatus(): com.neststudio.pocketshell.core.AdminStatus =
        com.neststudio.pocketshell.core.AdminStatus.parse(request("GET", "/api/admin"))

    /** Asks the PC to approve this phone's [key] (SubjectPublicKeyInfo, base64). */
    suspend fun adminRegister(key: String) {
        request("POST", "/api/admin/register", JSONObject().put("key", key))
    }

    /** The PC may have to start its elevated part first. */
    suspend fun adminChallenge(): JSONObject = JSONObject(request("POST", "/api/admin/challenge", client = patient()))

    /** Signed requests work once: never sent twice. */
    suspend fun adminOpen(body: JSONObject): JSONObject = JSONObject(request("POST", "/api/admin/sessions", body, client = patient(), once = true))

    suspend fun adminAttach(id: String, body: JSONObject): JSONObject =
        JSONObject(request("POST", "/api/admin/sessions/$id/attach", body, client = patient(), once = true))

    /** `POST /api/files/run` (host ≥ 0.2.235): a new PowerShell session in the folder of the .bat / .cmd [path] that runs it. Never sent twice. */
    suspend fun runBatch(path: String, grid: Pair<Int, Int>?): SessionInfo {
        val body = JSONObject().put("path", path)
        if (grid != null) body.put("cols", grid.first).put("rows", grid.second)
        return SessionInfo.fromJson(JSONObject(request("POST", "/api/files/run", body, once = true)))
    }

    /** `GET /api/sessions/{id}/code` (host ≥ 0.2.241): the code in the AI's recent answers as written; null = the same as at [since] or none to be had. */
    suspend fun sessionCode(id: String, since: String?): Pair<String, List<com.neststudio.pocketshell.core.CodeText>>? {
        val text = request("GET", "/api/sessions/$id/code" + if (since != null) "?since=${q(since)}" else "")
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { com.neststudio.pocketshell.core.CodeText.parse(text) }
    }

    /** `POST /api/sessions/{id}/run` (host ≥ 0.2.241): a new [shell] session in the folder of session [id] that runs [command]. Never sent twice. */
    suspend fun runCommand(id: String, command: String, shell: String, grid: Pair<Int, Int>?): SessionInfo {
        val body = JSONObject().put("command", command).put("shell", shell)
        if (grid != null) body.put("cols", grid.first).put("rows", grid.second)
        return SessionInfo.fromJson(JSONObject(request("POST", "/api/sessions/$id/run", body, once = true)))
    }

    /** `GET /api/projects`; hosts older than 0.2.9 answer 404. */
    suspend fun projectOptions(): ProjectOptions = ProjectOptions.parse(request("GET", "/api/projects"))

    /** `POST /api/projects`: `<root>\<name>` (created if missing) + a session there running the agent CLI. */
    suspend fun createProject(root: String, name: String, agent: String, grid: Pair<Int, Int>? = null): SessionInfo {
        val body = JSONObject().put("root", root).put("name", name).put("agent", agent)
        if (grid != null) body.put("cols", grid.first).put("rows", grid.second)
        return SessionInfo.fromJson(JSONObject(request("POST", "/api/projects", body)))
    }

    /** `POST /api/worktrees` (host ≥ 0.2.193): a git worktree for [name] beside [cwd]'s repository + an AI session in it. */
    suspend fun createWorktree(cwd: String, name: String, agent: String, grid: Pair<Int, Int>? = null): SessionInfo {
        val body = JSONObject().put("cwd", cwd).put("name", name).put("agent", agent)
        if (grid != null) body.put("cols", grid.first).put("rows", grid.second)
        return SessionInfo.fromJson(JSONObject(request("POST", "/api/worktrees", body)))
    }

    /** `POST /api/worktrees/remove`: `git worktree remove` (never forced; the branch stays). */
    suspend fun removeWorktree(cwd: String) {
        request("POST", "/api/worktrees/remove", JSONObject().put("cwd", cwd))
    }

    /** `GET /api/usage` (host ≥ 0.2.193): Claude Code tokens and Codex plan limits from the PC's local records. */
    suspend fun usage(): com.neststudio.pocketshell.core.AgentUsage =
        com.neststudio.pocketshell.core.AgentUsage.parse(request("GET", "/api/usage"))

    suspend fun resume(historyId: String): SessionInfo =
        SessionInfo.fromJson(JSONObject(request("POST", "/api/sessions/${historyId}/resume")))


    /** New host session with an external console's shell, folder and size (`POST /api/external/{pid}/adopt`). */
    suspend fun newTerminalHere(pid: Int): SessionInfo =
        SessionInfo.fromJson(JSONObject(request("POST", "/api/external/$pid/adopt")))

    /** Deletes a session (a running one is ended first); [withFolder] also moves its folder to the PC's Recycle Bin. */
    suspend fun delete(id: String, withFolder: Boolean = false) {
        request("DELETE", "/api/sessions/$id" + if (withFolder) "?folder=1" else "")
    }

    /** Uncommitted changes of the git repository [path] is in (host ≥ 0.2.96). */
    suspend fun gitStatus(path: String): com.neststudio.pocketshell.core.GitStatus =
        com.neststudio.pocketshell.core.GitStatus.parse(request("GET", "/api/git?path=${q(path)}"))

    /** One file's diff against HEAD; an untracked file comes back as all added lines. */
    suspend fun gitDiff(root: String, file: String, untracked: Boolean): com.neststudio.pocketshell.core.GitDiff =
        com.neststudio.pocketshell.core.GitDiff.parse(
            request("GET", "/api/git/diff?path=${q(root)}&file=${q(file)}" + if (untracked) "&untracked=1" else ""),
        )

    /** Ends a live session; a host session stays under 최근, a PC console's programs are terminated. */
    suspend fun end(id: String) {
        request("POST", "/api/sessions/$id/end")
    }

    /**
     * PIN claim (DESIGN.md §12.1): `{pin, deviceName}` → `{deviceId, token, fp}`. This client must already be
     * pinned to the fingerprint the user confirmed; the caller also checks the returned fp against it.
     */
    suspend fun claimPin(pin: String, deviceName: String): ClaimResult {
        val text = request("POST", "/api/pair/claim", JSONObject().put("pin", pin).put("deviceName", deviceName), auth = false)
        return try {
            ClaimResult.parse(text)
        } catch (e: IllegalArgumentException) {
            throw IOException(e.message, e)
        }
    }

    /** Raw `GET /api/devices` JSON ([com.neststudio.pocketshell.core.DeviceList]). */
    suspend fun devices(): String = request("GET", "/api/devices")

    /** Ends a device's access (host 0.2.231+). The caller has asked for the phone's lock first. */
    suspend fun revokeDevice(id: String) {
        request("DELETE", "/api/devices/${q(id)}")
    }

    /** Raw `GET /api/info` JSON (`{name, version, fp, port, hosts, update?}`). */
    suspend fun info(): String = request("GET", "/api/info")

    /**
     * `POST /api/update/apply {force, killWorking}`; throws [ApiException] 409 while host sessions are running and
     * ![force], and (hosts from 0.2.61) while an AI CLI is mid-turn in one of them and ![killWorking]. The 409 body
     * lists the sessions (UpdateRefusal).
     */
    suspend fun applyHostUpdate(force: Boolean, killWorking: Boolean = false) {
        request("POST", "/api/update/apply", JSONObject().put("force", force).put("killWorking", killWorking))
    }

    /**
     * `POST /api/clipboard/image` (PNG/JPEG body): the PC puts it on its clipboard for an Alt+V paste. Images are
     * MBs, so the upload gets longer timeouts than the 15 s of the small REST calls (slow Tailscale relay / mobile).
     */
    suspend fun postClipboardImage(image: ByteArray, jpeg: Boolean): String? {
        val slow = http.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        // fallback=1: when the PC clipboard is blocked the host saves a file and returns its path (hosts ≥ this version).
        val text = request("POST", "/api/clipboard/image?fallback=1", rawBody = image.toRequestBody(if (jpeg) JPEG else PNG), client = slow)
        return try { JSONObject(text).optString("path").ifEmpty { null } } catch (e: org.json.JSONException) { null }
    }

    private fun httpErrorMessage(code: Int, body: String): String = when (code) {
        401 -> "인증 실패 (401) — 기기 등록이 취소되었거나 코드가 만료되었습니다"
        404 -> "찾을 수 없음 (404)"
        409 -> serverErrorText(body) ?: "요청 충돌 (409) ${body.take(200)}"
        429 -> "시도 횟수 초과 (429) — 잠시 후 다시 시도하세요"
        400 -> serverErrorText(body) ?: "잘못된 요청 (400) ${body.take(200)}"
        else -> serverErrorText(body) ?: "서버 오류 ($code) ${body.take(200)}"
    }

    companion object {
        const val TAG = "ApiClient"

        /** Failed attempts (the next host is tried); the Android app sends them to logcat, the desktop app to its log. */
        @Volatile var warn: (String, Throwable) -> Unit = { _, _ -> }

        /** True while the phone's VPN is coming back on (set by the Android app); failures then are retried. */
        @Volatile var networkSettling: () -> Boolean = { false }
        val JSON = "application/json; charset=utf-8".toMediaType()
        val PNG = "image/png".toMediaType()
        val JPEG = "image/jpeg".toMediaType()

        /** Waits before the retries of a request every address refused (network switching), ~3 s in all. */
        private val RETRY_DELAYS_MS = longArrayOf(1_000, 2_000)
    }
}
