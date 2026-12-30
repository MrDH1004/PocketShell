package com.neststudio.pocketshell.core

import org.json.JSONObject
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * One thing the person asked (내 질문). [id] is the message's id in the chat view; [earlier] = from the conversation
 * this one was continued from, which the chat view does not have.
 */
data class Question(val id: String, val text: String, val time: String?, val images: Int = 0, val files: Int = 0, val earlier: Boolean = false)

/** `GET /api/sessions/{id}/questions` (host ≥ 0.2.226), oldest first. [more]: the PC is still reading ([percent]), ask again. */
data class QuestionPage(
    val status: String,
    val agent: String?,
    val reason: String?,
    val transcript: String?,
    val more: Boolean,
    val percent: Int,
    val questions: List<Question>,
) {
    val ok: Boolean get() = status == ChatPage.STATUS_OK

    companion object {
        /** Start of the host's reason for an AI whose conversation file it cannot read (Qwen). */
        const val REASON_UNSUPPORTED = "chat view does not support"
        const val REASON_TWO_CODEX = "another Codex CLI runs in this folder"

        fun parse(text: String): QuestionPage {
            val o = JSONObject(text)
            fun str(name: String) = if (o.has(name) && !o.isNull(name)) o.optString(name) else null
            val list = ArrayList<Question>()
            o.optJSONArray("questions")?.let { a ->
                for (i in 0 until a.length()) {
                    val q = a.optJSONObject(i) ?: continue
                    val id = q.optString("id")
                    if (id.isEmpty()) continue
                    list += Question(id, q.optString("text"), if (q.isNull("time")) null else q.optString("time"), q.optInt("images"), earlier = q.optBoolean("earlier"))
                }
            }
            return QuestionPage(o.optString("status", ChatPage.STATUS_UNKNOWN), str("agent"), str("reason"), str("transcript"), o.optBoolean("more"), o.optInt("percent"), list)
        }
    }
}

/** The list as shown: newest first, a header where the day changes. */
sealed interface QuestionRow {
    data class Day(val date: LocalDate) : QuestionRow
    data class Item(val q: Question, val at: ZonedDateTime?) : QuestionRow
}

object Questions {
    private val IMAGE_MARK = Regex("""\[Image #\d+]\s?""")
    private const val LEAD = 30
    private const val FAR = 80
    private val DAY = DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN)
    private val DAY_YEAR = DateTimeFormatter.ofPattern("yyyy년 M월 d일 (E)", Locale.KOREAN)

    /** The questions of a 챗. */
    fun ofChat(messages: List<AiChatMessage>): List<Question> =
        messages.filter { it.isUser }.map { Question(it.id, it.text, it.time, files = it.files.size) }

    fun words(query: String): List<String> = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** Every word of [query] somewhere in the question. */
    fun matches(q: Question, query: String): Boolean = words(query).all { q.text.contains(it, ignoreCase = true) }

    /** [questions] (oldest first) as rows for [query]. */
    fun rows(questions: List<Question>, query: String, zone: ZoneId): List<QuestionRow> {
        val out = ArrayList<QuestionRow>()
        var day: LocalDate? = null
        for (q in questions.asReversed()) {
            if (!matches(q, query)) continue
            val at = at(q.time, zone)
            val d = at?.toLocalDate()
            if (d != null && d != day) {
                out += QuestionRow.Day(d)
                day = d
            }
            out += QuestionRow.Item(q, at)
        }
        return out
    }

    fun at(time: String?, zone: ZoneId): ZonedDateTime? = try {
        time?.let { OffsetDateTime.parse(it).atZoneSameInstant(zone) }
    } catch (e: DateTimeParseException) {
        null
    }

    fun dayLabel(date: LocalDate, today: LocalDate): String {
        val label = (if (date.year == today.year) DAY else DAY_YEAR).format(date)
        return when (date) {
            today -> "오늘 · $label"
            today.minusDays(1) -> "어제 · $label"
            else -> label
        }
    }

    /** The row's text: without empty lines, and from near the first match when that is further down. */
    fun preview(text: String, query: String): String {
        val t = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        val first = words(query).map { t.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: return t
        return if (first > FAR) "…" + t.substring(first - LEAD) else t
    }

    /** Where [query]'s words are in [text], for marking them. */
    fun marks(text: String, query: String): List<IntRange> = words(query).flatMap { w ->
        generateSequence(text.indexOf(w, ignoreCase = true)) { text.indexOf(w, it + w.length, ignoreCase = true) }
            .takeWhile { it >= 0 }.take(50).map { it until it + w.length }.toList()
    }

    /** What goes back into the message box: the pictures of then are not attached any more, so their marks go too. */
    fun again(q: Question): String = q.text.replace(IMAGE_MARK, "").trim()

    /** [again] after what is already being written ([draft]). */
    fun appended(draft: String, again: String): String = if (draft.isBlank()) again else draft.trimEnd() + "\n" + again
}
