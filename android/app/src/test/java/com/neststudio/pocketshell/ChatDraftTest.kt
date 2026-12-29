package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.DraftFile
import com.neststudio.pocketshell.core.DraftRules
import com.neststudio.pocketshell.core.DraftRules.Send
import com.neststudio.pocketshell.core.DraftState
import com.neststudio.pocketshell.core.Outgoing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDraftTest {
    private val up = DraftFile("1", "a.jpg", path = "files/a.jpg", local = "file:///x/1", image = true)
    private val going = DraftFile("2", "b \"q\".pdf", local = "content://b")
    private val failed = DraftFile("3", "c.txt", pc = "C:\\c.txt", failed = true)

    @Test
    fun draftSurvivesTheApp() {
        val s = DraftState("줄1\n줄2", listOf(up, going, failed))
        assertEquals(s, DraftState.parse(s.toJson()))
        val going = s.copy(text = "", autoSend = true, outgoing = Outgoing("k", "글", setOf("1", "2"), unsure = true), pc = "pc", chat = "c")
        assertEquals(going, DraftState.parse(going.toJson()))
        assertTrue(going.pending && !s.pending)
        assertTrue(DraftState.parse("{broken").isEmpty)
        assertTrue(DraftState.parse(DraftState().toJson()).isEmpty)
    }

    @Test
    fun whatMayBeSent() {
        fun check(text: String, vararg files: DraftFile) = DraftRules.check(text, files.toList(), listOf("문서를 만들어줘: "), listOf("이 사진을 설명해줘"))
        assertEquals(Send.NOTHING, check(" "))
        assertEquals(Send.OK, check("안녕"))
        assertEquals(Send.OK, check("", up)) // a photo without words
        assertEquals(Send.UPLOADING, check("이 사진을 설명해줘", up, going))
        assertEquals(Send.FAILED, check("질문", up, going, failed))
        assertEquals(Send.NEEDS_TEXT, check("문서를 만들어줘:"))
        assertEquals(Send.OK, check("문서를 만들어줘: 회의록"))
        assertEquals(Send.OK, check("문서를 만들어줘:", up))
        assertEquals(Send.NEEDS_FILE, check("이 사진을 설명해줘"))
        assertEquals(Send.OK, check("이 사진을 설명해줘", up))
    }
}
