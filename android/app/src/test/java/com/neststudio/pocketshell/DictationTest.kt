package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.Dictation
import com.neststudio.pocketshell.core.Dictation.Next
import com.neststudio.pocketshell.core.Dictation.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationTest {
    private val noSpeech = 6 // SpeechRecognizer.ERROR_SPEECH_TIMEOUT
    private val noMatch = 7 // SpeechRecognizer.ERROR_NO_MATCH
    private val network = 2 // SpeechRecognizer.ERROR_NETWORK
    private val permission = 9 // SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS

    @Test
    fun segmentsAcrossRestartsAreJoined() {
        val d = Dictation()
        assertTrue(d.start(0))
        d.partial("안녕")
        d.final("안녕하세요")
        assertEquals(Next.RESTART, d.runEnded(null, 1_000))
        d.final("  ")                       // a run that heard nothing adds nothing
        assertEquals(Next.RESTART, d.runEnded(noMatch, 2_000))
        d.final("git status 실행해 줘")
        assertEquals("안녕하세요 git status 실행해 줘", d.text())
        assertEquals("안녕하세요 git status 실행해 줘", d.finish())
        assertEquals(State.IDLE, d.state)
    }

    @Test
    fun partialShowsLiveAndIsKeptWhenStoppedEarly() {
        val d = Dictation()
        d.start(0)
        d.final("첫 문장")
        d.partial("두 번째")
        assertEquals("첫 문장 두 번째", d.text())
        d.stop()
        assertEquals(State.STOPPING, d.state)
        assertEquals("첫 문장 두 번째", d.finish()) // no last result came: the live words still count
    }

    @Test
    fun finalReplacesPartial() {
        val d = Dictation()
        d.start(0)
        d.partial("커밋")
        d.final("커밋해 줘")
        assertEquals("커밋해 줘", d.text())
    }

    @Test
    fun silenceNeverEndsIt() {
        val d = Dictation()
        d.start(0)
        repeat(50) { assertEquals(Next.RESTART, d.runEnded(if (it % 2 == 0) noSpeech else noMatch, it * 1_000L)) }
        assertEquals(State.LISTENING, d.state)
    }

    @Test
    fun repeatedErrorsFailButTextResetsTheCount() {
        val d = Dictation()
        d.start(0)
        repeat(Dictation.MAX_FAILURES - 1) { assertEquals(Next.RESTART, d.runEnded(network, 0)) }
        d.partial("뭔가")
        repeat(Dictation.MAX_FAILURES - 1) { assertEquals(Next.RESTART, d.runEnded(network, 0)) }
        assertEquals(Next.FAIL, d.runEnded(network, 0))
    }

    @Test
    fun fatalErrorFailsAtOnce() {
        val d = Dictation()
        d.start(0)
        assertEquals(Next.FAIL, d.runEnded(permission, 0))
    }

    @Test
    fun maxDurationFinishes() {
        val d = Dictation(maxMillis = 10_000)
        d.start(1_000)
        assertEquals(Next.RESTART, d.runEnded(null, 10_999))
        assertEquals(Next.FINISH, d.runEnded(null, 11_000))
    }

    @Test
    fun runEndWhileStoppingFinishes() {
        val d = Dictation()
        d.start(0)
        d.stop()
        assertEquals(Next.FINISH, d.runEnded(noMatch, 0))
    }

    @Test
    fun startOnlyFromIdleAndRestartsClean() {
        val d = Dictation()
        assertTrue(d.start(0))
        assertFalse(d.start(0))
        d.final("이전")
        d.finish()
        d.partial("무시됨") // after finish: ignored
        assertEquals("", d.text())
        assertTrue(d.start(0))
        assertEquals("", d.text())
    }
}
