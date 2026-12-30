package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.DraftFile
import com.neststudio.pocketshell.core.DraftRules
import com.neststudio.pocketshell.core.DraftRules.Send
import com.neststudio.pocketshell.core.DraftState
import com.neststudio.pocketshell.core.Outgoing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDraftTest {
    private val up = DraftFile("1", "a.jpg", path = "files/a.jpg", local = "file:///x/1", image = true)
    private val going = DraftFile("2", "b \"q\".pdf", local = "content://b")
    private val failed = DraftFile("3", "c.txt", pc = "C:\\c.txt", failed = true)

    @Test
    fun draftSurvivesTheApp() {
        val s = DraftState("줄1\n줄2", listOf(up.copy(own = true), going, failed))
        assertEquals(s, DraftState.parse(s.toJson()))
        val going = s.copy(text = "", outgoing = Outgoing("k", "글", setOf("1", "2"), unsure = true), pc = "pc", chat = "c")
        assertEquals(going, DraftState.parse(going.toJson()))
        assertTrue(going.pending && !s.pending)
        assertTrue(DraftState.parse("{broken").isEmpty)
        assertTrue(DraftState.parse(DraftState().toJson()).isEmpty)
    }

    /** A draft of 0.2.218 that was to go out by itself, and one whose 보내기 still waited: both only drafts. */
    @Test
    fun restoredDraftWaitsForTheUser() {
        val s = DraftState.parse("""{"text":"글","files":[{"id":"1","name":"a.jpg","path":"files/a.jpg"}],"autoSend":true,"pc":"p","chat":"c"}""")
        assertFalse(s.pending)
        assertEquals("글", s.text)
        assertEquals("files/a.jpg", s.files.single().path)
        assertFalse(s.files.single().own) // not known whose it is: left on the PC
    }

    @Test
    fun sentOnlyWhenPressedAndComplete() {
        assertFalse(DraftRules.due(false, listOf(up)))
        assertFalse(DraftRules.due(true, listOf(up, going)))
        assertFalse(DraftRules.due(true, listOf(up, failed)))
        assertFalse(DraftRules.due(true, emptyList()))
        assertTrue(DraftRules.due(true, listOf(up, up.copy(id = "4"))))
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
