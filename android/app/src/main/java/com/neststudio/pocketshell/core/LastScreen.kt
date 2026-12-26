package com.neststudio.pocketshell.core

/** The PC (and session) the app last showed, reopened when the app starts again after its process was killed. */
data class LastScreen(val pcId: String, val sessionId: String?) {
    companion object {
        /** The screen to reopen: [saved] when its PC is still paired, else nothing. */
        fun restore(saved: LastScreen?, pairedIds: Collection<String>): LastScreen? =
            saved?.takeIf { it.pcId.isNotBlank() && it.pcId in pairedIds }

        /** The session to reopen from the PC's list: the same live session, else null (it ended: the list stays). */
        fun session(id: String?, sessions: List<SessionInfo>): SessionInfo? {
            if (id.isNullOrBlank()) return null
            return sessions.firstOrNull { it.id == id && !it.isHistory && (it.isRunningHost || it.isExternal) }
        }
    }
}
