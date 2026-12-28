package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AgentUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AgentUsageTest {
    private val zone = ZoneId.of("Asia/Seoul")
    private val now = Instant.parse("2026-12-26T03:30:00Z").toEpochMilli() // 12:30 KST

    private val json = """
        {"claude":{"today":{"input":10,"output":200000,"cacheWrite":300000,"cacheRead":700000,"total":1200010},
                   "window":{"start":"2026-12-26T00:00:00.000Z","end":"2026-12-26T05:00:00.000Z",
                             "tokens":{"input":5,"output":100000,"cacheWrite":100000,"cacheRead":1000000}},"estimated":true},
         "codex":{"limits":[{"name":"primary","usedPercent":34.4,"windowMinutes":300,"resetsAt":"2026-12-26T06:00:00.000Z"},
                            {"name":"secondary","usedPercent":12.0,"windowMinutes":10080,"resetsAt":"2026-12-30T00:00:00.000Z"}],
                  "plan":"plus","at":"2026-12-26T03:20:00.000Z"},
         "at":"2026-12-26T03:30:00.000Z"}
    """.trimIndent()

    @Test
    fun tokenUnits() {
        assertEquals("950", AgentUsage.tokens(950))
        assertEquals("1k", AgentUsage.tokens(1_000))
        assertEquals("34k", AgentUsage.tokens(34_400))
        assertEquals("1.2M", AgentUsage.tokens(1_200_010))
        assertEquals("41M", AgentUsage.tokens(40_692_770))
        assertEquals("1.5B", AgentUsage.tokens(1_500_000_000))
        assertEquals("0", AgentUsage.tokens(-3))
    }

    @Test
    fun windowNames() {
        assertEquals("5h", AgentUsage.windowName(300))
        assertEquals("주", AgentUsage.windowName(10080))
        assertEquals("1일", AgentUsage.windowName(1440))
        assertEquals("45m", AgentUsage.windowName(45))
    }

    @Test
    fun compactLineWithBothAgents() {
        val u = AgentUsage.parse(json)
        assertEquals("Claude 5h 1.2M · 5h 리셋 26일(토) 추정  |  Codex 5h 34% · 주 12% · 리셋 30일(수)", AgentUsage.compact(u, now, zone))
        assertFalse(u.isEmpty)
    }

    @Test
    fun agentsWithoutDataAreLeftOut() {
        val onlyCodex = AgentUsage.parse("""{"codex":{"limits":[{"usedPercent":95,"windowMinutes":10080,"resetsAt":"2026-12-28T00:00:00Z"}]}}""")
        assertNull(onlyCodex.claude)
        assertEquals("Codex 주 95% · 리셋 28일(월)", AgentUsage.compact(onlyCodex, now, zone))
        val none = AgentUsage.parse("""{"claude":null,"codex":null,"at":"x"}""")
        assertTrue(none.isEmpty)
        assertEquals("", AgentUsage.compact(none, now, zone))
    }

    @Test
    fun claudeWithoutAnActiveWindowShowsToday() {
        val u = AgentUsage.parse("""{"claude":{"today":{"input":0,"output":5000,"cacheWrite":0,"cacheRead":0}}}""")
        assertEquals("Claude 오늘 5k", AgentUsage.compact(u, now, zone))
    }

    @Test
    fun aResetInThePastIsNotShown() {
        val u = AgentUsage.parse("""{"codex":{"limits":[{"usedPercent":50,"windowMinutes":300,"resetsAt":"2026-12-26T03:00:00Z"}]}}""")
        assertEquals("", AgentUsage.compact(u, now, zone))
    }

    @Test
    fun otherDayTimesCarryTheDate() {
        assertEquals("12/30 09:00", AgentUsage.time(Instant.parse("2026-12-30T00:00:00Z").toEpochMilli(), now, zone))
    }

    @Test
    fun lineShowsResetDatesOnly() {
        assertEquals("31일(목)", AgentUsage.date(Instant.parse("2026-12-30T15:00:00Z").toEpochMilli(), zone)) // local date
        val noReset = AgentUsage.parse("""{"codex":{"limits":[{"usedPercent":5,"windowMinutes":300}]}}""")
        assertEquals("Codex 5h 5%", AgentUsage.compact(noReset, now, zone))
    }

    @Test
    fun codexResetWindowStaysAsZeroAndLiveSourceIsNamed() {
        // The PC sends a window that reset with no new data as 0% without a reset time (0.2.203+): the line stays.
        val reset = AgentUsage.parse("""{"codex":{"limits":[{"usedPercent":0,"windowMinutes":10080}],"source":"rollout","at":"2026-12-24T01:00:00Z"}}""")
        assertEquals("Codex 주 0%", AgentUsage.compact(reset, now, zone))
        assertTrue(AgentUsage.detail(reset, now, zone).contains("마지막 Codex 응답"))
        val live = AgentUsage.parse("""{"codex":{"limits":[{"usedPercent":4,"windowMinutes":10080,"resetsAt":"2027-01-04T00:14:23Z"}],"plan":"pro","source":"live","at":"2026-12-26T02:00:00Z"}}""")
        assertEquals("Codex 주 4% · 리셋 4일(월)", AgentUsage.compact(live, now, zone))
        val d = AgentUsage.detail(live, now, zone)
        assertTrue(d, d.contains("OpenAI 조회 11:00 기준"))
    }

    @Test
    fun detailSaysWhatIsEstimated() {
        val d = AgentUsage.detail(AgentUsage.parse(json), now, zone)
        assertTrue(d, d.contains("5h 리셋 14:00 (추정)"))
        assertTrue(d, d.contains("09:00 시작"))
        assertTrue(d, d.contains("Codex (plus)"))
        assertTrue(d, d.contains("주 한도: 12% 사용 · 리셋 12/30 09:00"))
        assertTrue(d, d.contains("알 수 없음"))
    }

    private val withCache = """
        {"claude":{"today":{"input":0,"output":5000,"cacheWrite":0,"cacheRead":0},
                   "window":{"start":"2026-12-26T00:00:00.000Z","end":"2026-12-26T05:00:00.000Z","tokens":{"output":37000000}},
                   "limits":{"weeklyPercent":78,"weeklyResetsAt":"2026-12-31T01:00:00.000Z","fiveHourPercent":null,"fiveHourResetsAt":null,
                             "buckets":[{"label":"Fable","percent":7,"resetsAt":"2026-12-31T01:00:00.000Z"}],
                             "at":"2026-12-26T03:20:00.000Z","source":"hud-cache"}},
         "codex":{"limits":[{"usedPercent":95,"windowMinutes":10080,"resetsAt":"2026-12-28T00:00:00Z"}]}}
    """.trimIndent()

    @Test
    fun hudCacheLimitsReplaceTheEstimateOnTheLine() {
        val u = AgentUsage.parse(withCache)
        assertEquals("Claude 주 78% · 리셋 31일(목)  |  Codex 주 95% · 리셋 28일(월)", AgentUsage.compact(u, now, zone))
        val d = AgentUsage.detail(u, now, zone)
        assertTrue(d, d.contains("출처: oh-my-claudecode HUD 캐시, 12:20 기준"))
        assertTrue(d, d.contains("주 한도: 78% 사용 · 리셋 12/31 10:00"))
        assertTrue(d, d.contains("Fable 주 한도: 7% 사용"))
        assertTrue(d, d.contains("출처: 이 PC의 대화 기록, 추정"))
        assertFalse(d, d.contains("알 수 없음"))
    }

    @Test
    fun fiveHourLimitFromTheCacheIsShownWithTheWeeklyOne() {
        val u = AgentUsage.parse("""{"claude":{"today":{},"limits":{"weeklyPercent":10,"weeklyResetsAt":"2026-12-31T01:00:00Z","fiveHourPercent":42.6,"fiveHourResetsAt":"2026-12-26T05:00:00Z"}}}""")
        assertEquals("Claude 5h 43% · 주 10% · 리셋 31일(목)", AgentUsage.compact(u, now, zone))
        val onlyFive = AgentUsage.parse("""{"claude":{"today":{},"limits":{"fiveHourPercent":42,"fiveHourResetsAt":"2026-12-26T05:00:00Z"}}}""")
        assertEquals("Claude 5h 42% · 리셋 26일(토)", AgentUsage.compact(onlyFive, now, zone))
        assertTrue(AgentUsage.detail(onlyFive, now, zone).contains("5시간 한도: 42% 사용 · 리셋 14:00"))
    }

    @Test
    fun cacheLimitsThatAlreadyResetFallBackToTheEstimate() {
        val u = AgentUsage.parse("""{"claude":{"today":{"output":5000},"window":{"start":"2026-12-26T00:00:00Z","end":"2026-12-26T05:00:00Z","tokens":{"output":37000000}},"limits":{"weeklyPercent":99,"weeklyResetsAt":"2026-12-26T01:00:00Z"}}}""")
        assertEquals("Claude 5h 37M · 5h 리셋 26일(토) 추정", AgentUsage.compact(u, now, zone))
        // Odd limits (no numbers at all) are no limits.
        assertNull(AgentUsage.parse("""{"claude":{"today":{},"limits":{"weeklyPercent":"x","buckets":[{"label":""}]}}}""").claude?.limits)
    }
}
