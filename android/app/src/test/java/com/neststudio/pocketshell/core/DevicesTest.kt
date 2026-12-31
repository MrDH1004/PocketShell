package com.neststudio.pocketshell.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class DevicesTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private val phoneNow = Instant.parse("2027-01-05T00:00:00Z")

    private fun list(vararg rows: String, now: String = "\"2026-12-31T03:00:00.000Z\"") =
        DeviceList.parse("""{"now":$now,"devices":[${rows.joinToString(",")}]}""", phoneNow)

    private fun row(id: String, seen: String? = null, connected: Boolean = false, revoked: Boolean = false, created: String = "2026-12-01T00:00:00.000Z", more: String = "") =
        """{"id":"$id","name":"samsung SM-S948N","createdAt":"$created","revoked":$revoked,"connected":$connected,"lastSeenAt":${seen?.let { "\"$it\"" }}$more}"""

    @Test
    fun connectedFirstThenLastSeenAndRevokedApart() {
        val l = list(
            row("none"), row("noneNewer", created = "2026-12-02T00:00:00.000Z"), row("gone", "2026-12-31T02:59:00.000Z", revoked = true),
            row("seen", "2026-12-30T00:00:00.000Z"), row("seen2", "2026-12-31T00:00:00.000Z"),
            row("live", "2026-12-31T03:00:00.000Z", connected = true, more = ""","self":true"""),
        )
        assertEquals(listOf("live", "seen2", "seen", "noneNewer", "none"), l.active.map { it.id })
        assertEquals(listOf("gone"), l.revoked.map { it.id })
        assertTrue(l.active[0].self)
    }

    @Test
    fun lastSeenByThePcClock() {
        val l = list(row("a"))
        fun seen(at: String?) = l.seen(l.devices[0].copy(lastSeen = at?.let(Instant::parse)), seoul)
        assertNull(seen(null))
        assertEquals("방금 전", seen("2026-12-31T03:00:20Z"))
        assertEquals("방금 전", seen("2026-12-31T02:59:30Z"))
        assertEquals("3분 전", seen("2026-12-31T02:57:00Z"))
        assertEquals("09:10", seen("2026-12-31T00:10:00Z"))
        assertEquals("어제 21:25", seen("2026-12-30T12:25:00Z"))
        assertEquals("2025/3/2", seen("2025-03-02T03:00:00Z"))
        assertEquals("2026/12/1 09:00", DeviceList.paired(l.devices[0], seoul))
    }

    @Test
    fun missingAndNullFields() {
        val l = DeviceList.parse("""{"devices":[{"id":"a","name":"n","createdAt":"x","revoked":false,"sessionTitle":null}]}""", phoneNow)
        assertEquals(phoneNow, l.now)
        assertEquals(false, l.canRevoke) // host 0.2.230
        assertEquals(true, DeviceList.parse("""{"canRevoke":true,"devices":[]}""", phoneNow).canRevoke)
        assertEquals(PairedDevice("a", "n", null, false, false, null, false, false, ""), l.devices[0])
        assertEquals("", DeviceList.paired(l.devices[0], seoul))
    }
}
