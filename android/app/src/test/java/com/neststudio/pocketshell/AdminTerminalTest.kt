package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AdminSealer
import com.neststudio.pocketshell.core.AdminStatus
import com.neststudio.pocketshell.core.AdminStatus.Step
import com.neststudio.pocketshell.core.AdminTerminal
import com.neststudio.pocketshell.core.ServerMessage
import com.neststudio.pocketshell.core.SessionAction
import com.neststudio.pocketshell.core.SessionActions
import com.neststudio.pocketshell.core.SessionInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class AdminTerminalTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun canonical(cwd: String = "C:\\작업\\a b") =
        AdminTerminal.canonical("open", "bm9uY2U", "0123456789abcdef", "powershell", cwd, "", 1767312000123, "UFVC")

    // The values are the host's (AdminVectors.cs): both sides must produce the same bytes.
    @Test fun signedBytesAreTheHosts() =
        assertEquals("fd543e10f44abc1326d302fb1932a8a4c459a49beaf4bb210aa6e45041f6bace", hex(MessageDigest.getInstance("SHA-256").digest(canonical())))

    @Test fun fieldsCannotRunIntoEachOther() {
        val a = AdminTerminal.canonical("open", "n", "ab", "c", "", "", 1, "p")
        val b = AdminTerminal.canonical("open", "n", "a", "bc", "", "", 1, "p")
        assertNotEquals(hex(a), hex(b))
    }

    @Test fun sealedBytesAreTheHosts() {
        val s = AdminSealer(ByteArray(32) { it.toByte() })
        repeat(3) { s.newConnection() }
        repeat(7) { s.seal(byteArrayOf(1)) }
        assertEquals("0000000300000007cae7613f6b1d053fc74ef294a5ca8afb1370ba6d67fc4151f0496f1da640542c6c730d", hex(s.seal("ls\r".toByteArray())))
    }

    @Test fun aNewConnectionRaisesTheEpochAndRestartsTheNumbers() {
        val s = AdminSealer(ByteArray(32))
        s.newConnection()
        s.seal(byteArrayOf(1)); s.seal(byteArrayOf(1))
        s.newConnection()
        assertEquals("0000000200000000", hex(s.seal(byteArrayOf(1)).copyOf(8)))
    }

    @Test fun inputKeyIsTheHosts() {
        val f = KeyFactory.getInstance("EC")
        fun priv(s: String) = f.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(s)))
        val a = priv("MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgTF4d1gxzAxI6jeETOX8YwkdIkpLg7R+09DZpgiQPM6ahRANCAATl4eDPnjse08nkmh//YlRBv49kUmGFPojhXp3sAjwIS/2ZzGZpRsT4aZ8DEOZQSyO6Np4IUCoxwjrcdPTcDB+q")
        val pubB = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE8Ugja224seFdU/PVXgw198jhH1AlS9EueN40MQOa2BNXko5z73eO2aDKLYdWwbn+7fYTgKJk+urkey+2m/e2Yg=="
        val b = f.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pubB)))
        assertEquals("6be65a7cf1ae6c02b6eb250ea38a6f24cdb9a58724ef09e9f511005f4b0cccf9", hex(AdminTerminal.inputKey(KeyPair(b, a), pubB, "bm9uY2U")))
        assertEquals("B41C-D463-2DB1-E56B", AdminTerminal.keyCode(Base64.getDecoder().decode(pubB)))
    }

    @Test fun newPairsAreInTheFormTheHostTakes() {
        assertEquals(91, AdminTerminal.newInputPair().public.encoded.size)
    }

    private fun status(state: String, code: String? = null) = AdminStatus(state, code, false, "d")

    @Test fun steps() {
        assertEquals(Step.OFF, status("off").step(true, null))
        assertEquals(Step.OFF, status("something new").step(true, "A"))
        assertEquals(Step.UPDATE, status("update", "A").step(true, "A"))
        assertEquals(Step.NO_LOCK, status("ready").step(false, null))
        assertEquals(Step.NO_LOCK, status("ready", "A").step(false, "A"))
        assertEquals(Step.REGISTER, status("ready").step(true, null))
        assertEquals(Step.REGISTER, status("ready").step(true, "A"))
        assertEquals(Step.REGISTER, status("ready", "B").step(true, "A"))
        assertEquals(Step.REGISTER, status("ready", "A").step(true, null)) // key gone with the lock
        assertEquals(Step.READY, status("ready", "A").step(true, "A"))
    }

    @Test fun parsesStatusAndReasons() {
        val s = AdminStatus.parse("""{"state":"ready","shells":["cmd"],"device":"ab","code":null,"pending":true}""")
        assertEquals("ready", s.state); assertNull(s.code); assertTrue(s.pending); assertEquals("ab", s.device)
        assertEquals("X", AdminStatus.parse("""{"state":"ready","code":"X"}""").code)
        assertTrue(AdminStatus.needsRegister(AdminStatus.reason("""{"error":"e","reason":"unknown-device"}""")))
        assertFalse(AdminStatus.needsRegister(AdminStatus.reason("""{"error":"e","reason":"expired"}""")))
        assertNull(AdminStatus.reason("not json"))
    }

    @Test fun adminSessionsOnlyOfferEnding() {
        val base = """{"id":"a","kind":"host","title":"t","shell":"cmd","cwd":"C:\\x","state":"running"%s}"""
        val admin = SessionInfo.fromJson(JSONObject(base.format(""","adminDevice":"ab","adminSid":"cd"""")))
        assertTrue(admin.isAdmin)
        assertEquals("cd", admin.adminSid)
        assertFalse(SessionInfo.fromJson(JSONObject(base.format(""))).isAdmin)
        assertEquals(ServerMessage.InputRefused, ServerMessage.parse("""{"type":"input-refused"}"""))
    }
}
