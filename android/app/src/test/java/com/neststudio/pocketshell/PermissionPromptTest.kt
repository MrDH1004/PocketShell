package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.AgentEvents
import com.neststudio.pocketshell.core.AgentPrompt
import com.neststudio.pocketshell.core.PermissionInfo
import com.neststudio.pocketshell.core.PromptAnswerText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionPromptTest {
    private val claude = """
        {"id":"a1b2c3","question":"Do you want to proceed?",
         "options":[{"key":"1","enter":false,"label":"Yes"},{"key":"2","enter":false,"label":"Yes, and don't ask again for git push"},
                    {"key":"3","enter":false,"label":"No, and tell Claude what to do (esc)"}],
         "permission":{"tool":"Bash","detail":"git push origin main","allow":0,"always":1,"deny":2}}
    """.trimIndent()

    @Test
    fun permissionPromptGivesThreeAnswerButtons() {
        val p = AgentPrompt.fromJson(JSONObject(claude))!!
        assertTrue(p.answerable)
        assertEquals("a1b2c3", p.id)
        assertEquals("Bash: git push origin main", p.permission?.summary)
        assertEquals(
            listOf(PermissionInfo.Button("허용", 0), PermissionInfo.Button("항상 허용", 1), PermissionInfo.Button("거부", 2)),
            p.permission?.buttons(),
        )
    }

    @Test
    fun withoutAlwaysOnlyAllowAndDeny() {
        val p = AgentPrompt.fromJson(JSONObject("""{"id":"x","question":"Allow?","options":[{"key":"1","label":"Yes"},{"key":"2","label":"No"}],"permission":{"tool":"","detail":"","allow":0,"always":null,"deny":1}}"""))!!
        assertEquals(listOf("허용", "거부"), p.permission?.buttons()?.map { it.label })
        assertEquals("", p.permission?.summary)
    }

    @Test
    fun oldHostsAndOddPermissionsGiveNoAnswerButtons() {
        // Host before 0.2.195: no id, no permission → the old numbered buttons.
        val old = AgentPrompt.fromJson(JSONObject("""{"question":"Do you want to proceed?","options":[{"key":"1","label":"Yes"},{"key":"2","label":"No"}]}"""))!!
        assertFalse(old.answerable)
        // A permission without an id cannot be checked by the PC: not offered.
        val noId = AgentPrompt.fromJson(JSONObject(claude.replace("\"id\":\"a1b2c3\",", "")))!!
        assertFalse(noId.answerable)
        // Indexes out of range or the same choice for allow and deny: no permission.
        assertNull(AgentPrompt.fromJson(JSONObject(claude.replace("\"deny\":2", "\"deny\":5")))!!.permission)
        assertNull(AgentPrompt.fromJson(JSONObject(claude.replace("\"deny\":2", "\"deny\":0")))!!.permission)
        // "always" pointing at allow is dropped, the rest stays.
        assertNull(AgentPrompt.fromJson(JSONObject(claude.replace("\"always\":1", "\"always\":0")))!!.permission?.always)
        // A choice the phone could not read (no key, no enter) shifts the indexes: no permission.
        val dropped = claude.replace("{\"key\":\"2\",\"enter\":false,", "{\"key\":\"\",\"enter\":false,")
        assertNull(AgentPrompt.fromJson(JSONObject(dropped))!!.permission)
    }

    @Test
    fun eventsCarryThePromptId() {
        val events = AgentEvents.parse("""{"epoch":"e","seq":3,"events":[{"seq":3,"sessionId":"s1","title":"t","agent":"claude","state":"waiting","prompt":$claude}]}""")
        assertEquals("a1b2c3", events.events.single().prompt?.id)
        assertTrue(events.events.single().prompt?.answerable == true)
    }

    @Test
    fun refusalsAreExplained() {
        assertEquals("화면이 바뀌어 보내지 않았습니다. 세션을 열어 확인하세요", PromptAnswerText.failure(409, "화면이 바뀌어 보내지 않았습니다. 세션을 열어 확인하세요"))
        assertTrue(PromptAnswerText.failure(409, null).contains("보내지 않았습니다"))
        assertTrue(PromptAnswerText.failure(403, "x").contains("공유받은"))
        assertTrue(PromptAnswerText.failure(404, "x").contains("PC 업데이트"))
        assertEquals("PC에 연결하지 못해 보내지 않았습니다: timeout", PromptAnswerText.failure(null, "timeout"))
    }
}
