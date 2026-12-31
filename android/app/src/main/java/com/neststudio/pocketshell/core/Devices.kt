package com.neststudio.pocketshell.core

import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** One device paired with the PC. [lastSeen] null: the PC has not seen it since it keeps a record (0.2.230). */
data class PairedDevice(
    val id: String, val name: String, val created: Instant?, val revoked: Boolean, val connected: Boolean, val lastSeen: Instant?,
    val self: Boolean, val guest: Boolean, val sessionTitle: String,
)

/** `GET /api/devices` (DESIGN §2). [now] is the PC's clock, so "3분 전" is right when the phone's differs. */
data class DeviceList(
    val now: Instant, val devices: List<PairedDevice>,
    /** This phone may disconnect devices (host 0.2.231+); false = only at the PC. */
    val canRevoke: Boolean = false,
) {
    /** Paired ones: connected first, then by last seen, no record last. */
    val active: List<PairedDevice> get() = devices.filter { !it.revoked }.sortedWith(ORDER)
    val revoked: List<PairedDevice> get() = devices.filter { it.revoked }.sortedWith(ORDER)

    /** "방금 전", "3분 전", then as in the session list; null = no record. */
    fun seen(d: PairedDevice, zone: ZoneId): String? {
        val at = d.lastSeen ?: return null
        val minutes = Duration.between(at, now).toMinutes()
        return when {
            minutes < 1 -> "방금 전"
            minutes < 60 -> "${minutes}분 전"
            else -> SessionTime.short(at, now, zone)
        }
    }

    companion object {
        private val ORDER = compareByDescending<PairedDevice> { it.connected }
            .thenByDescending { it.lastSeen ?: Instant.MIN }.thenByDescending { it.created ?: Instant.MIN }
        private val PAIRED = DateTimeFormatter.ofPattern("yyyy/M/d HH:mm")

        /** With the time: the same phone paired twice in a day gives two rows that differ in nothing else. */
        fun paired(d: PairedDevice, zone: ZoneId): String = d.created?.let { PAIRED.format(it.atZone(zone)) }.orEmpty()

        fun parse(text: String, phoneNow: Instant): DeviceList {
            val o = JSONObject(text)
            val arr = o.getJSONArray("devices")
            return DeviceList(time(o, "now") ?: phoneNow, (0 until arr.length()).map { i ->
                val d = arr.getJSONObject(i)
                PairedDevice(
                    d.getString("id"), d.optString("name"), time(d, "createdAt"), d.optBoolean("revoked"), d.optBoolean("connected"),
                    time(d, "lastSeenAt"), d.optBoolean("self"), d.optBoolean("guest"), if (d.isNull("sessionTitle")) "" else d.optString("sessionTitle"),
                )
            }, o.optBoolean("canRevoke"))
        }

        private fun time(o: JSONObject, key: String): Instant? = if (o.isNull(key)) null else try {
            Instant.parse(o.optString(key))
        } catch (e: DateTimeParseException) {
            null
        }
    }
}
