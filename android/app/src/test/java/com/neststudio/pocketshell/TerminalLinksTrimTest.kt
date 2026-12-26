package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.TerminalLinks
import org.junit.Assert.assertEquals
import org.junit.Test

/** What follows an address in Korean text is not part of it (the 로컬창 주소 기록 caught `…:8767/)에`). */
class TerminalLinksTrimTest {
    private fun urls(text: String) = TerminalLinks.all(text).map { it.url }

    @Test
    fun closingParenAndParticleAfterTheAddressAreCut() {
        assertEquals(listOf("http://192.168.18.67:8767/"), urls("주소(http://192.168.18.67:8767/)에 접속"))
        assertEquals(listOf("http://192.168.18.67:8767/"), urls("http://192.168.18.67:8767/)에"))
        assertEquals(listOf("http://localhost:3000/a"), urls("[http://localhost:3000/a]로"))
        assertEquals(listOf("http://localhost:3000/"), urls("{localhost:3000/}"))
    }

    @Test
    fun trailingPunctuationIsCut() {
        assertEquals(listOf("https://example.com/x"), urls("see https://example.com/x."))
        assertEquals(listOf("https://example.com/x"), urls("https://example.com/x, then"))
        assertEquals(listOf("https://example.com/x"), urls("https://example.com/x!?"))
        assertEquals(listOf("http://127.0.0.1:8000/docs"), urls("127.0.0.1:8000/docs;"))
    }

    @Test
    fun balancedBracketsAndKoreanPathsStay() {
        assertEquals(listOf("https://en.wikipedia.org/wiki/Foo_(bar)"), urls("https://en.wikipedia.org/wiki/Foo_(bar)"))
        assertEquals(listOf("https://en.wikipedia.org/wiki/Foo_(bar)"), urls("(https://en.wikipedia.org/wiki/Foo_(bar))에서"))
        assertEquals(listOf("http://localhost:8767/사이트"), urls("http://localhost:8767/사이트"))
        assertEquals(listOf("http://host/a?q=[1]"), urls("http://host/a?q=[1]"))
    }

    @Test
    fun cutStopsAtTheFirstUnbalancedClose() {
        assertEquals("http://h/", TerminalLinks.cutAtUnbalancedClose("http://h/)에"))
        assertEquals("http://h/(a)", TerminalLinks.cutAtUnbalancedClose("http://h/(a))b"))
        assertEquals("http://h/a", TerminalLinks.cutAtUnbalancedClose("http://h/a"))
    }
}
