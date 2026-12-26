package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ScheduleEntry
import com.neststudio.pocketshell.core.ScheduleFormat
import com.neststudio.pocketshell.core.ScheduleRun
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ScheduleFormatTest {
    private val today = LocalDate.of(2026, 12, 26) // Saturday
    private val seoul = ZoneId.of("Asia/Seoul")

    @Test
    fun rules() {
        assertEquals("매일 09:00", ScheduleFormat.rule(ScheduleEntry(kind = ScheduleEntry.KIND_DAILY, time = "09:00")))
        assertEquals("평일 08:30", ScheduleFormat.rule(ScheduleEntry(kind = ScheduleEntry.KIND_WEEKDAYS, time = "08:30")))
        assertEquals("한 번 2026-12-31 18:00", ScheduleFormat.rule(ScheduleEntry(kind = ScheduleEntry.KIND_ONCE, at = "2026-12-31T18:00")))
    }

    @Test
    fun nextRun() {
        assertEquals("다음: 오늘 21:00", ScheduleFormat.next(ScheduleEntry(next = "2026-12-26T21:00"), today))
        assertEquals("다음: 내일 09:00", ScheduleFormat.next(ScheduleEntry(next = "2026-12-27T09:00"), today))
        assertEquals("다음: 12/28 (월) 08:00", ScheduleFormat.next(ScheduleEntry(next = "2026-12-28T08:00"), today))
        assertEquals("다음 실행 없음", ScheduleFormat.next(ScheduleEntry(next = null), today))
        assertEquals("꺼짐", ScheduleFormat.next(ScheduleEntry(enabled = false, next = "2026-12-27T09:00"), today))
    }

    @Test
    fun lastResult() {
        assertNull(ScheduleFormat.last(null, seoul))
        val run = ScheduleRun("r", "schedule", "2026-12-26T00:00:00.000Z", null, "failed", 2, null)
        assertEquals("지난 실행: 실패 (exit 2) · 12/26 09:00", ScheduleFormat.last(run, seoul))
        assertEquals("시간 초과", ScheduleFormat.status("timeout"))
    }

    @Test
    fun timeInput() {
        assertEquals("07:05", ScheduleFormat.parseTime("7:05"))
        assertNull(ScheduleFormat.parseTime("24:00"))
        assertNull(ScheduleFormat.parseTime("9"))
    }

    @Test
    fun parsesTheListAndSendsOnlyEditableFields() {
        val list = ScheduleEntry.parseList(
            """{"entries":[{"id":"abc123def456","name":"n","folder":"E:\\p","agent":"codex","prompt":"do","kind":"once",
            "at":"2026-12-31T18:00","time":null,"enabled":false,"timeoutMinutes":45,"next":null,"running":true,
            "last":{"id":"r1","trigger":"manual","start":"2026-12-26T00:00:00Z","end":null,"status":"ok","exitCode":0,"summary":"hi"}}]}""",
        )
        val e = list.single()
        assertEquals("codex", e.agent)
        assertNull(e.time)
        assertNull(e.next)
        assertFalse(e.enabled)
        assertTrue(e.running)
        assertEquals(0, e.last!!.exitCode)
        assertNull(e.last!!.end)
        val body: JSONObject = e.toJson()
        assertFalse(body.has("next"))
        assertFalse(body.has("id"))
        assertEquals(45, body.getInt("timeoutMinutes"))
        assertTrue(body.isNull("time"))
    }
}
