package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * General chat (챗 tab, host `/api/chats`, 0.2.206+): a ChatGPT-like conversation answered by the PC's Claude Code
 * or Codex CLI, one PC folder per chat.
 */
data class AiChatSummary(
    val id: String,
    val title: String,
    val engine: String,
    val updated: String,
    val pinned: Boolean,
    val count: Int,
    val preview: String?,
    val running: Boolean,
    /** Its project's id, or null. */
    val project: String? = null,
    /** A command or file waits for 승인 (host 0.2.217+). */
    val waiting: Boolean = false,
)

/** `GET /api/chats`: the chats, the engines installed on the PC ("claude", "codex"). */
data class AiChatList(
    val chats: List<AiChatSummary>,
    val engines: List<String>,
    /** null from a host before projects (0.2.216). */
    val projects: List<AiChatProjectRef>? = null,
    /** Each engine's permission line; empty from a host before 0.2.217. */
    val notices: Map<String, String> = emptyMap(),
) {
    companion object {
        fun parse(text: String): AiChatList {
            val o = JSONObject(text)
            val chats = ArrayList<AiChatSummary>()
            o.optJSONArray("chats")?.let { a ->
                for (i in 0 until a.length()) {
                    val c = a.optJSONObject(i) ?: continue
                    val id = c.optString("id")
                    if (id.isEmpty()) continue
                    chats += AiChatSummary(
                        id, c.optString("title"), c.optString("engine"), c.optString("updated"), c.optBoolean("pinned"),
                        c.optInt("count"), c.str("preview"), c.optBoolean("running"), c.str("project"), c.optBoolean("waiting"),
                    )
                }
            }
            val projects = if (o.has("projects")) o.optJSONArray("projects").objects().map { AiChatProjectRef(it.optString("id"), it.optString("name")) } else null
            return AiChatList(chats, o.optJSONArray("engines").strings(), projects,
                o.optJSONObject("notices")?.let { n -> n.keys().asSequence().associateWith { n.optString(it) } }.orEmpty())
        }

        /** The list order: pinned first, then the most recently updated (as the PC sorts; used after a local change). */
        fun ordered(list: List<AiChatSummary>): List<AiChatSummary> =
            list.sortedWith(compareByDescending<AiChatSummary> { it.pinned }.thenByDescending { it.updated })
    }
}

data class AiChatMessage(
    val id: String,
    val role: String,
    val text: String,
    /** null, "stopped" or "error". */
    val status: String?,
    val files: List<String>,
    /** When the PC saved it (ISO UTC): a question when it was sent, answer parts when the answer ended. */
    val time: String? = null,
    /** The model id an answer was written with ("sonnet", a Codex slug); null = Codex default or an older answer. */
    val model: String? = null,
    /** Files the AI created or changed for this answer (result cards). */
    val outputs: List<AiChatFile> = emptyList(),
) {
    val isUser: Boolean get() = role == ChatMessage.ROLE_USER
    val isTool: Boolean get() = role == ChatMessage.ROLE_TOOL
}

/** The answer being written: [parts] are text pieces and tool lines in order; [rev] goes back as `since`. */
data class AiChatLive(val rev: Long, val running: Boolean, val parts: List<AiChatMessage>, val status: String?, val error: String?, val thinking: Boolean = false,
    val approvals: List<AiChatApproval> = emptyList()) {
    companion object {
        fun parse(o: JSONObject): AiChatLive {
            val parts = ArrayList<AiChatMessage>()
            o.optJSONArray("parts")?.let { a ->
                for (i in 0 until a.length()) {
                    val p = a.optJSONObject(i) ?: continue
                    parts += AiChatMessage("live-$i", p.optString("role"), p.optString("text"), null, emptyList())
                }
            }
            return AiChatLive(o.optLong("rev"), o.optBoolean("running"), parts, o.str("status"), o.str("error"), o.optBoolean("thinking"),
                o.optJSONArray("approvals").objects().mapNotNull(AiChatApproval::parse))
        }

        fun parse(text: String): AiChatLive = parse(JSONObject(text))
    }
}

data class AiChat(
    val id: String,
    val title: String,
    val engine: String,
    val pinned: Boolean,
    val sessionId: String?,
    /** The chat's PC folder (files panel, relative links). */
    val folder: String,
    val messages: List<AiChatMessage>,
    val live: AiChatLive?,
    /** The model for the next answers ("" = Codex default); "" from a host before 0.2.210. */
    val model: String = "",
    /** The models this chat can switch to (⋮ 모델 변경), the default first; empty from an older host. */
    val models: List<AiChatModel> = emptyList(),
    val effort: String = "",
    /** 생각 수준 choices for the present model; empty from a host before 0.2.216. */
    val efforts: List<AiChatOption> = emptyList(),
    val style: String = "",
    val styles: List<AiChatOption> = emptyList(),
    val project: AiChatProjectRef? = null,
    val versions: List<AiChatVersion> = emptyList(),
    /** What this chat may do on the PC; null from a host before 0.2.217. */
    val notice: String? = null,
) {
    /** The PC can edit / answer again, and knows effort, styles and projects (0.2.216+). */
    val extended: Boolean get() = efforts.isNotEmpty()

    companion object {
        fun parse(text: String): AiChat {
            val o = JSONObject(text)
            val msgs = ArrayList<AiChatMessage>()
            o.optJSONArray("messages")?.let { a ->
                for (i in 0 until a.length()) {
                    val m = a.optJSONObject(i) ?: continue
                    msgs += AiChatMessage(m.optString("id"), m.optString("role"), m.optString("text"), m.str("status"), m.optJSONArray("files").strings(), m.str("time"), m.str("model"),
                        m.optJSONArray("outputs").objects().map { AiChatFile(it.optString("path"), it.optLong("size", -1)) })
                }
            }
            val live = o.optJSONObject("live")?.let(AiChatLive::parse)
            val models = ArrayList<AiChatModel>()
            o.optJSONArray("models")?.let { a ->
                for (i in 0 until a.length()) {
                    val m = a.optJSONObject(i) ?: continue
                    models += AiChatModel(m.optString("id"), m.optString("name").ifEmpty { m.optString("id") })
                }
            }
            return AiChat(
                o.getString("id"), o.optString("title"), o.optString("engine"), o.optBoolean("pinned"), o.str("sessionId"),
                o.optString("folder"), msgs, live, o.optString("model"), models,
                o.optString("effort"), o.optJSONArray("efforts").options(), o.optString("style"), o.optJSONArray("styles").options(),
                o.optJSONObject("project")?.let { AiChatProjectRef(it.optString("id"), it.optString("name")) },
                o.optJSONArray("versions").objects().map { AiChatVersion(it.optString("id"), it.optString("time"), it.optInt("count"), it.optString("preview")) },
                o.str("notice"),
            )
        }
    }
}

object AiChatView {
    const val ENGINE_CLAUDE = "claude"
    const val ENGINE_CODEX = "codex"
    const val STATUS_STOPPED = "stopped"
    const val STATUS_ERROR = "error"
    const val SOURCE = "aichat"

    /** What the screen shows: the saved messages, then the answer being written (if a run is under way). */
    fun rows(saved: List<AiChatMessage>, live: AiChatLive?): List<AiChatMessage> =
        if (live == null || !live.running) saved else saved + live.parts.filter { it.text.isNotEmpty() }

    /** The title the PC gives a new chat from its first question (shown at once, before the PC answers). */
    fun titleFrom(text: String): String {
        val line = text.replace("\r", "").split('\n').map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?.replace(Regex("\\s+"), " ") ?: return "새 챗"
        val cps = line.codePointCount(0, line.length)
        if (cps <= TITLE_CHARS) return line
        return line.substring(0, line.offsetByCodePoints(0, TITLE_CHARS)).trimEnd() + "…"
    }

    fun engineName(engine: String): String = if (engine == ENGINE_CODEX) "Codex" else "Claude"

    /** A model id as shown: its name from [models], else the id with a capital ("opus" → "Opus"); "" = "기본". */
    fun modelName(id: String, models: List<AiChatModel>): String =
        models.firstOrNull { it.id == id }?.name ?: if (id.isEmpty()) "기본" else id.replaceFirstChar { it.uppercaseChar() }

    /** The top bar under the title: "Claude · Sonnet · 높음 · 여행"; just the engine from a host without models. */
    fun subtitle(chat: AiChat): String = listOfNotNull(
        engineName(chat.engine),
        if (chat.models.isEmpty()) null else modelName(chat.model, chat.models),
        chat.efforts.firstOrNull { it.id == chat.effort && it.id.isNotEmpty() }?.name,
        chat.project?.name,
    ).joinToString(" · ")

    /** The question 다시 답변 repeats: the last one, once the PC has saved it (not the local copy just sent). */
    fun lastQuestion(messages: List<AiChatMessage>): AiChatMessage? = messages.lastOrNull { it.isUser }?.takeUnless { it.id.startsWith(LOCAL) }

    /** Id prefix of a question shown before the PC's copy of it arrived. */
    const val LOCAL = "local-"

    /** The text sent with attachments, as the user sees it in the bubble. */
    fun attachLine(files: List<String>): String = "첨부: " + files.joinToString(", ") { it.substringAfterLast('/') }

    const val TITLE_CHARS = 30

    /**
     * The screen's rows with each run of tool lines folded into one [AiChatItem.Tools]. The run at the very end of
     * an answer being written is [AiChatItem.Tools.live] (shows the latest tool as "웹 검색 중: …").
     */
    fun items(rows: List<AiChatMessage>, running: Boolean, thinking: Boolean = false): List<AiChatItem> {
        val out = ArrayList<AiChatItem>()
        var tools = ArrayList<AiChatMessage>()
        fun flush(last: Boolean) {
            if (tools.isEmpty()) return
            out += AiChatItem.Tools(tools.first().id, tools, running && last)
            tools = ArrayList()
        }
        for (m in rows) {
            if (m.isTool) tools += m
            else {
                flush(false)
                out += AiChatItem.Message(m)
            }
        }
        flush(true)
        // "생각하는 중…" / "답을 만드는 중…" unless a tool at the end already says what is happening.
        if (running && (thinking || rows.lastOrNull()?.isUser != false)) out += AiChatItem.Status(thinking)
        return out
    }

    /** A folded run of tools: "도구 6개 사용"; one tool shows its own line. */
    fun toolsLabel(tools: List<AiChatMessage>): String = if (tools.size == 1) tools[0].text else "도구 ${tools.size}개 사용"

    /** A tool line as it happens: "웹 검색: x" → "웹 검색 중: x" (the PC's lines name the finished action). */
    fun liveToolLabel(tool: String): String {
        val head = tool.substringBefore(": ")
        val rest = if (tool.contains(": ")) tool.substringAfter(": ") else ""
        if (head.endsWith("거절됨")) return tool
        val verb = when (head) {
            "파일 읽음" -> "파일 읽는 중"
            "파일 씀" -> "파일 쓰는 중"
            "파일 수정" -> "파일 수정 중"
            "파일 삭제" -> "파일 삭제 중"
            "파일 찾기" -> "파일 찾는 중"
            "내용 검색" -> "내용 검색 중"
            "웹 검색" -> "웹 검색 중"
            "웹 페이지" -> "웹 페이지 여는 중"
            "명령 실행" -> "명령 실행 중"
            "도구" -> "도구 사용 중"
            else -> "$head 중"
        }
        return if (rest.isEmpty()) verb else "$verb: $rest"
    }

    /**
     * The footer under each finished answer, keyed by the id of the turn's last answer bubble: local time it ended,
     * how long it took (question sent → answer saved; both are in chat.json) and the turn's whole answer as markdown
     * for the copy button. The turn still being written has none.
     */
    fun footers(
        rows: List<AiChatMessage>, running: Boolean, zone: java.time.ZoneId, models: List<AiChatModel> = emptyList(),
    ): Map<String, AnswerFooter> {
        val out = HashMap<String, AnswerFooter>()
        var question: AiChatMessage? = null
        var turn = ArrayList<AiChatMessage>()
        fun close(live: Boolean) {
            val answers = turn.filter { !it.isUser && !it.isTool }
            val last = answers.lastOrNull()
            if (last != null && !live) {
                val end = instant(last.time)
                val start = instant(question?.time)
                val seconds = if (end != null && start != null && !end.isBefore(start)) java.time.Duration.between(start, end).seconds else null
                val clock = end?.atZone(zone)?.toLocalTime()?.let { String.format(Locale.ROOT, "%02d:%02d", it.hour, it.minute) }
                val model = last.model?.takeIf { it.isNotEmpty() }?.let { modelName(it, models) }
                out[last.id] = AnswerFooter(clock, seconds, answers.joinToString("\n\n") { it.text.trim() }.trim(), last.status, model)
            }
            turn = ArrayList()
        }
        for (m in rows) {
            if (m.isUser) {
                close(false)
                question = m
            } else turn += m
        }
        close(running)
        return out
    }

    /** "24초", "3분 5초", "1시간 2분". */
    fun duration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return when {
            s < 60 -> "${s}초"
            s < 3600 -> if (s % 60 == 0L) "${s / 60}분" else "${s / 60}분 ${s % 60}초"
            else -> if (s / 60 % 60 == 0L) "${s / 3600}시간" else "${s / 3600}시간 ${s / 60 % 60}분"
        }
    }

    /** The footer line: "13:52 · 24초 · Sonnet", plus the stopped / error mark when there is one. */
    fun footerLine(f: AnswerFooter, mark: String?): String =
        listOfNotNull(f.time, f.seconds?.let(::duration), f.model, mark).joinToString(" · ")

    /** ⋮ 대화 내보내기: the whole chat as one markdown document. */
    fun exportMarkdown(chat: AiChat, zone: java.time.ZoneId): String {
        val sb = StringBuilder("# ").append(chat.title.ifBlank { "챗" }).append("\n\n")
        val engine = engineName(chat.engine)
        sb.append("_").append(engine).append(" · PocketShell 챗_\n")
        var inAnswer = false
        var inTools = false
        for (m in chat.messages) {
            when {
                m.isUser -> {
                    val at = instant(m.time)?.atZone(zone)?.let {
                        String.format(Locale.ROOT, " · %04d-%02d-%02d %02d:%02d", it.year, it.monthValue, it.dayOfMonth, it.hour, it.minute)
                    }.orEmpty()
                    sb.append("\n---\n\n**나**").append(at).append("\n\n")
                    if (m.text.isNotBlank()) sb.append(m.text.trim()).append("\n")
                    if (m.files.isNotEmpty()) sb.append("\n").append(attachLine(m.files)).append("\n")
                    inAnswer = false
                    inTools = false
                }
                else -> {
                    if (!inAnswer) {
                        sb.append("\n**").append(engine).append("**\n")
                        inAnswer = true
                    }
                    if (m.isTool) {
                        if (!inTools) sb.append("\n")
                        sb.append("> ").append(m.text.replace("\n", " ")).append("\n")
                        inTools = true
                    } else {
                        if (m.text.isNotBlank()) sb.append("\n").append(m.text.trim()).append("\n")
                        if (m.outputs.isNotEmpty()) sb.append("\n").append("만든 파일: ").append(m.outputs.joinToString(", ") { it.name }).append("\n")
                        when (m.status) {
                            STATUS_STOPPED -> sb.append("\n_(멈춤)_\n")
                            STATUS_ERROR -> sb.append("\n_(오류)_\n")
                        }
                        inTools = false
                    }
                }
            }
        }
        return sb.toString()
    }

    /** 챗 폴더에 저장: `chat-export-20261229-1352.md` (in the chat's files folder). */
    fun exportFileName(now: java.time.LocalDateTime): String =
        String.format(Locale.ROOT, "chat-export-%04d%02d%02d-%02d%02d.md", now.year, now.monthValue, now.dayOfMonth, now.hour, now.minute)

    private fun instant(iso: String?): java.time.Instant? =
        if (iso.isNullOrBlank()) null else try { java.time.Instant.parse(iso) } catch (e: java.time.format.DateTimeParseException) { null }
}

/** A row of the 챗 screen: a message bubble, or a folded run of tool lines. */
sealed class AiChatItem {
    data class Message(val m: AiChatMessage) : AiChatItem()
    /** [key] stays the same while the run grows (its first tool's id): the expanded state follows it. */
    data class Tools(val key: String, val tools: List<AiChatMessage>, val live: Boolean) : AiChatItem()
    /** The quiet line at the end while an answer is on its way. */
    data class Status(val thinking: Boolean) : AiChatItem()
}

/** Under a finished answer: [time] "13:52" (local), [seconds] it took, [copy] the turn's answer markdown, [model] its name. */
data class AnswerFooter(val time: String?, val seconds: Long?, val copy: String, val status: String?, val model: String? = null)

/** A model a chat can use: [id] for the PC ("" = Codex default), [name] to show. */
data class AiChatModel(val id: String, val name: String)

internal fun JSONObject.str(name: String): String? = if (has(name) && !isNull(name)) optString(name) else null

private fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { i -> optString(i).takeIf { it.isNotEmpty() } }
}
