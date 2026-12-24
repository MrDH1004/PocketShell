package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.LinkHistory
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkHistoryTest {
    @Test
    fun newestFirstWithoutDuplicates() {
        var list = LinkHistory.add(emptyList(), "http://a")
        list = LinkHistory.add(list, "http://b")
        list = LinkHistory.add(list, " http://a ")
        assertEquals(listOf("http://a", "http://b"), list)
        assertEquals(list, LinkHistory.add(list, "  "))
    }

    @Test
    fun keepsTheNewestMax() {
        var list = emptyList<String>()
        for (i in 1..5) list = LinkHistory.add(list, "http://$i", max = 3)
        assertEquals(listOf("http://5", "http://4", "http://3"), list)
        assertEquals(LinkHistory.MAX, (1..150).fold(emptyList<String>()) { l, i -> LinkHistory.add(l, "u$i") }.size)
    }

    @Test
    fun roundTripAndRemove() {
        val list = listOf("http://a", "http://b")
        assertEquals(list, LinkHistory.parse(LinkHistory.toText(list)))
        assertEquals(emptyList<String>(), LinkHistory.parse(""))
        assertEquals(listOf("http://a"), LinkHistory.parse("http://a\n\nhttp://a"))
        assertEquals(listOf("http://b"), LinkHistory.remove(list, "http://a"))
    }
}
