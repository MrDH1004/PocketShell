package com.neststudio.pocketshell

import com.neststudio.pocketshell.core.RecentClean
import com.neststudio.pocketshell.core.SessionAction
import com.neststudio.pocketshell.core.SessionActions
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.core.SessionList
import com.neststudio.pocketshell.core.SessionSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentCleanTest {
    private fun s(id: String, kind: String, cwd: String, state: String = "exited") = SessionInfo(
        id = id, kind = kind, title = "", shell = "cmd", cwd = cwd, state = state, createdAt = "", lastActivity = id,
        cols = 0, rows = 0, pid = null, resumedFrom = null,
    )

    @Test
    fun anOlderHostHasNoCleanUp() {
        assertFalse(SessionList.parse("""{"sessions":[]}""").recentClean)
        val (sessions, favorites, canClean) = SessionList.parse("""{"sessions":[{"id":"a"}],"favorites":["E:\\w"],"recentClean":true}""")
        assertEquals(listOf("a"), sessions.map { it.id })
        assertEquals(listOf("E:\\w"), favorites)
        assertTrue(canClean)
    }

    @Test
    fun rowsOfAFolderInUseCannotBeCleaned() {
        val sections = SessionSections.of(listOf(
            s("1", "host", "E:\\W\\App\\", "running"), s("2", "external", "E:\\w\\pc", "running"),
            s("3", "history", "e:\\w\\app"), s("4", "recent", "E:\\w\\pc"), s("5", "history", "E:\\w\\free"), s("6", "history", ""),
        ))
        assertEquals(setOf("3", "4"), RecentClean.blocked(sections))
    }

    @Test
    fun checkTellsListOnlyFromFolders() {
        val items = RecentClean.parseCheck("""{"items":[
            {"id":"a","name":"앱","cwd":"E:\\w\\앱","reason":null,"folder":{"path":"E:\\w\\앱","reason":null,"files":12,"bytes":3000,"complete":false,
              "git":{"uncommitted":3,"unpushed":2,"stashes":1,"unknown":true}}},
            {"id":"b","name":"kaia","cwd":"C:\\GIT\\kaia","reason":null,"folder":null},
            {"id":"c","name":"busy","cwd":"E:\\w\\busy","reason":"실행 중인 세션이 있습니다","folder":null},
            {"id":"d","name":"wt","cwd":"E:\\w\\wt","reason":null,"folder":{"path":"E:\\w\\wt","reason":"git worktree 폴더입니다"}}],"unknown":[]}""")
        val f = items[0].folder!!
        assertEquals(listOf(3, 2, 1), listOf(f.uncommitted, f.unpushed, f.stashes))
        assertTrue(f.gitUnknown && !f.complete && f.reason == null)
        assertNull(items[1].folder)
        assertEquals("실행 중인 세션이 있습니다", items[2].reason)
        assertEquals("git worktree 폴더입니다", items[3].folder!!.reason)

        val body = RecentClean.request(items.map { it.id }, listOf(items[0], items[1]))
        assertEquals(4, body.getJSONArray("ids").length())
        assertEquals(1, body.getJSONArray("recycle").length()) // nothing without a folder offer
        assertEquals("E:\\w\\앱", body.getJSONArray("recycle").getJSONObject(0).getString("path"))
        assertEquals(0, RecentClean.request(listOf("a")).getJSONArray("recycle").length())
    }

    @Test
    fun undoCoversTheRowsWhoseFolderStayed() {
        val r = RecentClean.parseResult("""{"cleaned":[{"id":"a","folder":false,"records":["a","a2"]},{"id":"b","folder":true,"records":["b"]}],
            "recycled":["E:\\w\\b"],"failed":[{"id":"c","name":"c","error":"왜"}]}""")
        assertEquals(2, r.cleaned)
        assertEquals(1, r.recycled)
        assertEquals(listOf("a", "a2"), r.undo)
        assertEquals(1, r.undoRows)
        assertEquals(listOf("c" to "왜"), r.failed)
    }

    @Test
    fun menuOffersCleaningOnlyWhereItWorks() {
        val rec = s("1", "history", "E:\\AIWork\\DataDetect")
        assertFalse(SessionActions.of(rec).any { it == SessionAction.CLEAN || it == SessionAction.DELETE_WITH_FOLDER })
        assertTrue(SessionActions.of(rec, canClean = true, inRecent = true).containsAll(listOf(SessionAction.CLEAN, SessionAction.SELECT, SessionAction.DELETE_WITH_FOLDER)))
        val starred = SessionActions.of(rec, canClean = true, inRecent = false)
        assertTrue(SessionAction.DELETE_WITH_FOLDER in starred && SessionAction.CLEAN !in starred)
        assertEquals(listOf(SessionAction.FAVORITE, SessionAction.DELETE_WITH_FOLDER), SessionActions.of(SessionInfo.favoriteStub("E:\\w"), canClean = true))
        assertFalse(SessionAction.DELETE_WITH_FOLDER in SessionActions.of(s("e", "external", "E:\\w", "running"), canClean = true))
        assertFalse(SessionAction.DELETE_WITH_FOLDER in SessionActions.of(s("n", "history", ""), canClean = true, inRecent = true))
    }

    @Test
    fun folderAnswerForOneProject() {
        val f = RecentClean.parseFolder(org.json.JSONObject("""{"path":"E:\\w\\a","reason":null,"files":1,"bytes":2,"complete":true,"repo":false,"git":null,"conversations":4}"""))
        assertFalse(f.repo)
        assertEquals(4, f.conversations)
        assertEquals("다른 이유", RecentClean.parseFolder(org.json.JSONObject("""{"path":"E:\\w","reason":"다른 이유"}""")).reason)
    }
}
