package com.neststudio.pocketshell.core

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Claude Code token counts (`input + output + cache write + cache read` = [total]). */
data class TokenCounts(val input: Long, val output: Long, val cacheWrite: Long, val cacheRead: Long) {
    val total: Long get() = input + output + cacheWrite + cacheRead

    companion object {
        fun parse(o: JSONObject?): TokenCounts = TokenCounts(
            o?.optLong("input", 0) ?: 0, o?.optLong("output", 0) ?: 0,
            o?.optLong("cacheWrite", 0) ?: 0, o?.optLong("cacheRead", 0) ?: 0,
        )
    }
}

/** The 5-hour block the PC estimates (ccusage's way); [endMillis] = estimated reset. */
data class ClaudeWindow(val startMillis: Long, val endMillis: Long, val tokens: TokenCounts)

data class ClaudeUsage(val today: TokenCounts, val window: ClaudeWindow?)

/** One Codex plan limit: [windowMinutes] 300 = 5 hours, 10080 = a week. */
data class CodexLimit(val usedPercent: Double, val windowMinutes: Int, val resetsAtMillis: Long?)

data class CodexUsage(val limits: List<CodexLimit>, val plan: String?, val atMillis: Long?)

/** `GET /api/usage` (host ≥ 0.2.193). An agent the PC has no data for is null. */
data class AgentUsage(val claude: ClaudeUsage?, val codex: CodexUsage?) {
    val isEmpty: Boolean get() = claude == null && (codex == null || codex.limits.isEmpty())

    companion object {
        fun parse(json: String): AgentUsage {
            val o = JSONObject(json)
            val c = o.optJSONObject("claude")?.let { c ->
                val w = c.optJSONObject("window")?.let { w ->
                    val start = iso(w.optString("start"))
                    val end = iso(w.optString("end"))
                    if (start == null || end == null) null else ClaudeWindow(start, end, TokenCounts.parse(w.optJSONObject("tokens")))
                }
                ClaudeUsage(TokenCounts.parse(c.optJSONObject("today")), w)
            }
            val x = o.optJSONObject("codex")?.let { x ->
                val arr = x.optJSONArray("limits")
                val limits = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                    val l = arr?.optJSONObject(i) ?: return@mapNotNull null
                    val p = l.optDouble("usedPercent")
                    if (p.isNaN()) null else CodexLimit(p.coerceIn(0.0, 100.0), l.optInt("windowMinutes", 0), iso(l.optString("resetsAt")))
                }
                CodexUsage(limits, x.optString("plan").ifBlank { null }, iso(x.optString("at")))
            }
            return AgentUsage(c, x)
        }

        private fun iso(s: String?): Long? = try {
            if (s.isNullOrBlank()) null else Instant.parse(s).toEpochMilli()
        } catch (e: java.time.format.DateTimeParseException) {
            null
        }

        /** "950", "34k", "1.2M", "1.5B": one decimal under 10, none above. */
        fun tokens(n: Long): String {
            fun f(v: Double, unit: String) = (if (v < 10) String.format(Locale.US, "%.1f", v).removeSuffix(".0") else v.roundToInt().toString()) + unit
            return when {
                n >= 1_000_000_000 -> f(n / 1e9, "B")
                n >= 1_000_000 -> f(n / 1e6, "M")
                n >= 1_000 -> f(n / 1e3, "k")
                else -> n.coerceAtLeast(0).toString()
            }
        }

        /** "5h", "주" (a week), "24h", or "60m": the length of a Codex limit window. */
        fun windowName(minutes: Int): String = when {
            minutes == 10080 -> "주"
            minutes > 0 && minutes % 1440 == 0 -> "${minutes / 1440}일"
            minutes > 0 && minutes % 60 == 0 -> "${minutes / 60}h"
            minutes > 0 -> "${minutes}m"
            else -> "한도"
        }

        /** "14:00" today, else "12/27 14:00". */
        fun time(millis: Long, nowMillis: Long, zone: ZoneId): String {
            val t = Instant.ofEpochMilli(millis).atZone(zone)
            val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
            return DateTimeFormatter.ofPattern(if (t.toLocalDate() == today) "HH:mm" else "M/d HH:mm").format(t)
        }

        /**
         * The line above the session list, short enough for 360dp:
         * "Claude 5h 1.2M · 리셋 14:00(추정) | Codex 5h 34% · 주 12%". Agents without data are left out; empty when none.
         */
        fun compact(u: AgentUsage, nowMillis: Long, zone: ZoneId): String {
            val parts = mutableListOf<String>()
            u.claude?.let { c ->
                val w = c.window
                parts += if (w != null && w.endMillis > nowMillis) {
                    "Claude 5h ${tokens(w.tokens.total)} · 리셋 ${time(w.endMillis, nowMillis, zone)}(추정)"
                } else {
                    "Claude 오늘 ${tokens(c.today.total)}"
                }
            }
            u.codex?.limits?.filter { it.resetsAtMillis == null || it.resetsAtMillis > nowMillis }?.takeIf { it.isNotEmpty() }?.let { limits ->
                parts += "Codex " + limits.joinToString(" · ") { "${windowName(it.windowMinutes)} ${it.usedPercent.roundToInt()}%" }
            }
            return parts.joinToString("  |  ")
        }

        /** The tap-through dialog's text: every number the PC gave, with what is an estimate said so. */
        fun detail(u: AgentUsage, nowMillis: Long, zone: ZoneId): String = buildString {
            u.claude?.let { c ->
                append("Claude Code (이 PC의 대화 기록 기준)\n")
                append("오늘: ").append(tokens(c.today.total)).append(" 토큰\n")
                append("  ").append(breakdown(c.today)).append('\n')
                val w = c.window
                if (w != null && w.endMillis > nowMillis) {
                    append("현재 5시간 구간: ").append(tokens(w.tokens.total)).append(" 토큰\n")
                    append("  ").append(breakdown(w.tokens)).append('\n')
                    append("  ").append(time(w.startMillis, nowMillis, zone)).append(" 시작 · 리셋 ")
                        .append(time(w.endMillis, nowMillis, zone)).append(" (추정)\n")
                } else {
                    append("현재 5시간 구간: 사용 없음\n")
                }
                append("플랜 한도(%)는 PC에 기록되지 않아 알 수 없음. 구간은 ccusage 방식 추정(첫 메시지 시각의 정시부터 5시간).\n")
            }
            val limits = u.codex?.limits?.filter { it.resetsAtMillis == null || it.resetsAtMillis > nowMillis }.orEmpty()
            if (limits.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("Codex").append(u.codex?.plan?.let { " ($it)" } ?: "").append('\n')
                for (l in limits) {
                    append(windowName(l.windowMinutes)).append(" 한도: ").append(l.usedPercent.roundToInt()).append("% 사용")
                    l.resetsAtMillis?.let { append(" · 리셋 ").append(time(it, nowMillis, zone)) }
                    append('\n')
                }
                u.codex?.atMillis?.let { append("마지막 Codex 응답 ").append(time(it, nowMillis, zone)).append(" 기준\n") }
            }
        }.trimEnd()

        private fun breakdown(t: TokenCounts) =
            "입력 ${tokens(t.input)} · 출력 ${tokens(t.output)} · 캐시 쓰기 ${tokens(t.cacheWrite)} · 캐시 읽기 ${tokens(t.cacheRead)}"
    }
}
