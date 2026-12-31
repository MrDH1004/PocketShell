package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.ChatVoice
import com.neststudio.pocketshell.core.ChatVoice.Why
import com.neststudio.pocketshell.core.Dictation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatVoiceTest {
    private val free = ChatVoice.Now(online = true, running = false, approval = false, uploading = false, failed = false, onWay = false)
    private fun said(end: Dictation.End = Dictation.End.USER, complete: Boolean = true) = Dictation.Heard("안녕", end, complete)

    @Test
    fun aFinalResultGoesOutWhenTheChatIsFree() = assertNull(ChatVoice.hold(said(), free))

    @Test
    fun anythingNotEndedByTheUserOrNotFinalWaits() {
        assertEquals(Why.LEFT, ChatVoice.hold(said(Dictation.End.LEFT), free))
        assertEquals(Why.STOPPED, ChatVoice.hold(said(Dictation.End.FAILED, complete = false), free))
        assertEquals(Why.STOPPED, ChatVoice.hold(said(Dictation.End.LIMIT), free))
        assertEquals(Why.NOT_FINAL, ChatVoice.hold(said(complete = false), free))
    }

    @Test
    fun theChatsStateHoldsItBack() {
        assertEquals(Why.OFFLINE, ChatVoice.hold(said(), free.copy(online = false)))
        assertEquals(Why.RUNNING, ChatVoice.hold(said(), free.copy(running = true)))
        assertEquals("the approval says more than the answer it belongs to", Why.APPROVAL, ChatVoice.place(free.copy(running = true, approval = true)))
        assertEquals(Why.FAILED, ChatVoice.place(free.copy(failed = true, uploading = true)))
        assertEquals(Why.UPLOADING, ChatVoice.place(free.copy(uploading = true)))
        assertEquals(Why.ON_WAY, ChatVoice.place(free.copy(onWay = true)))
    }

    @Test
    fun wordsFollowWhatWasWritten() {
        assertEquals("안녕", ChatVoice.appended("", "안녕"))
        assertEquals("안녕", ChatVoice.appended("  \n", "안녕"))
        assertEquals("쓴 글 안녕", ChatVoice.appended("쓴 글", "안녕"))
        assertEquals("찾아줘: 안녕", ChatVoice.appended("찾아줘: ", "안녕"))
        assertEquals("한 줄\n안녕", ChatVoice.appended("한 줄\n", "안녕"))
    }
}
