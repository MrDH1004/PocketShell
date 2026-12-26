package com.neststudio.pocketshell.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WorktreeNameTest {
    @Test
    fun slugs() {
        assertEquals("fix-login" to null, WorktreeName.slug("  Fix  Login "))
        assertEquals("v1.2_x", WorktreeName.slug("v1.2_x").first)
        assertEquals("a".repeat(40), WorktreeName.slug("a".repeat(40)).first)
    }

    @Test
    fun rejectsLikeThePc() {
        for (bad in listOf("", "   ", "테스트", "새 브랜치 테스트", "-x", ".x", "a..b", "a.", "a.lock", "a/b", "a".repeat(41))) {
            val (slug, why) = WorktreeName.slug(bad)
            assertNull(bad, slug)
            assertNotNull(bad, why)
        }
    }
}
