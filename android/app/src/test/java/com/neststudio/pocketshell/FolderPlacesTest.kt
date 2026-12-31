package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.FolderPlaces
import com.neststudio.pocketshell.core.FolderPlaces.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderPlacesTest {
    @Test fun roundTrip() {
        val p = Place("C:\\a\\새 폴더", "C:\\a", "사진 1.jpg", 12, -34, 1767150000000)
        assertEquals(p, FolderPlaces.decode(FolderPlaces.encode(p)))
        val pcTop = Place("", "")
        assertEquals(pcTop, FolderPlaces.decode(FolderPlaces.encode(pcTop)))
        assertNull(FolderPlaces.decode(null))
        assertNull(FolderPlaces.decode("x"))
        assertNull(FolderPlaces.decode("a\tb\tc\td\te\tf"))
    }

    @Test fun rootOfAReturnedPlace() {
        val p = Place("C:\\work\\src\\deep", "C:\\work")
        assertEquals("C:\\work", FolderPlaces.rootFor(p, "C:\\work"))
        assertEquals("C:\\work\\src", FolderPlaces.rootFor(p, "C:\\work\\src")) // the shell moved down, still above it
        assertEquals("C:\\work", FolderPlaces.rootFor(p, "C:\\work\\docs")) // moved beside it
        assertEquals("C:\\work", FolderPlaces.rootFor(p, "D:\\other"))
        assertNull(FolderPlaces.rootFor(Place("D:\\x", "C:\\work"), "C:\\work"))
    }

    @Test fun forgetsTheLongestUnused() {
        val all = mapOf("old" to Place("a", "a", at = 1), "bad" to null, "new" to Place("b", "b", at = 9), "mid" to Place("c", "c", at = 5))
        assertEquals(listOf("old", "bad"), FolderPlaces.excess(all, 2))
        assertEquals(emptyList<String>(), FolderPlaces.excess(all))
    }
}
