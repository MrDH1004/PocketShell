package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** One run of a scheduled task (`GET /api/schedules/{id}/runs`). */
data class ScheduleRun(
    val id: String,
    val trigger: String,
    val start: String,
    val end: String?,
    val status: String,
    val exitCode: Int?,
    val summary: String?,
) {
    companion object {
        fun parse(o: JSONObject) = ScheduleRun(
            o.optString("id"), o.optString("trigger"), o.optString("start"),
            o.optString("end").ifBlank { null }.takeUnless { o.isNull("end") },
            o.optString("status"),
            if (o.has("exitCode") && !o.isNull("exitCode")) o.optInt("exitCode") else null,
            o.optString("summary").takeUnless { o.isNull("summary") || it.isBlank() },
        )

        /** `{runs:[...]}`, newest first. */
        fun parseList(text: String): List<ScheduleRun> {
            val a = JSONObject(text).optJSONArray("runs") ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::parse) }
        }
    }
}

/** A scheduled task (DESIGN §15): an AI CLI run with a prompt in a PC folder, once / daily / weekdays. */
data class ScheduleEntry(
    val id: String = "",
    val name: String = "",
    val folder: String = "",
    val agent: String = "claude",
    val prompt: String = "",
    val kind: String = KIND_DAILY,
    /** once: "yyyy-MM-ddTHH:mm" (PC local time). */
    val at: String? = null,
    /** daily / weekdays: "HH:mm". */
    val time: String? = null,
    val enabled: Boolean = true,
    val timeoutMinutes: Int = 30,
    /** Next fire time from the PC ("yyyy-MM-ddTHH:mm"), null when there is none. */
    val next: String? = null,
    val running: Boolean = false,
    val last: ScheduleRun? = null,
) {
    /** Body for POST / PUT /api/schedules. */
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("folder", folder).put("agent", agent).put("prompt", prompt).put("kind", kind)
        .put("at", at ?: JSONObject.NULL).put("time", time ?: JSONObject.NULL)
        .put("enabled", enabled).put("timeoutMinutes", timeoutMinutes)

    companion object {
        const val KIND_ONCE = "once"
        const val KIND_DAILY = "daily"
        const val KIND_WEEKDAYS = "weekdays"

        private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).ifBlank { null }

        fun parse(o: JSONObject) = ScheduleEntry(
            o.optString("id"), o.optString("name"), o.optString("folder"), o.optString("agent", "claude"),
            o.optString("prompt"), o.optString("kind", KIND_DAILY), o.str("at"), o.str("time"),
            o.optBoolean("enabled", true), o.optInt("timeoutMinutes", 30), o.str("next"), o.optBoolean("running"),
            o.optJSONObject("last")?.let(ScheduleRun::parse),
        )

        fun parseList(text: String): List<ScheduleEntry> {
            val a: JSONArray = JSONObject(text).optJSONArray("entries") ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::parse) }
        }
    }
}

/** Texts for the 예약 작업 screen. */
object ScheduleFormat {
    private val AT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
    private val ISO_OUT = DateTimeFormatter.ofPattern("M/d HH:mm")

    fun parseAt(s: String?): LocalDateTime? = try {
        s?.let { LocalDateTime.parse(it, AT) }
    } catch (e: DateTimeParseException) {
        null
    }

    fun formatAt(t: LocalDateTime): String = AT.format(t)

    /** "매일 09:00", "평일 08:30", "한 번 2026-12-31 18:00". */
    fun rule(e: ScheduleEntry): String = when (e.kind) {
        ScheduleEntry.KIND_ONCE -> "한 번 " + (e.at?.replace('T', ' ') ?: "?")
        ScheduleEntry.KIND_WEEKDAYS -> "평일 " + (e.time ?: "?")
        else -> "매일 " + (e.time ?: "?")
    }

    /** "다음: 오늘 09:00" / "내일 09:00" / "12/31 (목) 18:00"; "꺼짐" / "다음 실행 없음". */
    fun next(e: ScheduleEntry, today: LocalDate): String {
        if (!e.enabled) return "꺼짐"
        val t = parseAt(e.next) ?: return "다음 실행 없음"
        val hm = String.format(java.util.Locale.ROOT, "%02d:%02d", t.hour, t.minute)
        val day = when (t.toLocalDate()) {
            today -> "오늘"
            today.plusDays(1) -> "내일"
            else -> "${t.monthValue}/${t.dayOfMonth} (${weekday(t.dayOfWeek.value)})"
        }
        return "다음: $day $hm"
    }

    fun status(status: String): String = when (status) {
        "ok" -> "완료"
        "failed" -> "실패"
        "timeout" -> "시간 초과"
        "running" -> "실행 중"
        else -> "오류"
    }

    /** "지난 실행: 완료 (exit 0) · 12/26 09:00" or null before the first run. */
    fun last(run: ScheduleRun?, zone: java.time.ZoneId): String? {
        run ?: return null
        val exit = run.exitCode?.let { " (exit $it)" }.orEmpty()
        return "지난 실행: ${status(run.status)}$exit · ${time(run.start, zone)}"
    }

    /** An ISO UTC time from the PC in the phone's zone ("12/26 09:00"), or the raw text. */
    fun time(iso: String, zone: java.time.ZoneId): String = try {
        ISO_OUT.withZone(zone).format(java.time.Instant.parse(iso))
    } catch (e: DateTimeParseException) {
        iso
    }

    /** "HH:mm" when valid (00:00–23:59), else null. */
    fun parseTime(s: String): String? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").find(s.trim()) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        return if (h in 0..23 && min in 0..59) String.format(java.util.Locale.ROOT, "%02d:%02d", h, min) else null
    }

    private fun weekday(isoDay: Int) = "월화수목금토일"[isoDay - 1].toString()
}
