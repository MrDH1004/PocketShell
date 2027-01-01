package com.neststudio.pocketshell.core

/** Where a diff line sits in the file: the new file's line number, or the old file's for a removed line. */
data class DiffPos(val line: Int, val deleted: Boolean)

/** A note the user left on one diff line, to be sent to the session's AI. */
data class DiffNote(val path: String, val line: Int, val deleted: Boolean, val code: String, val note: String) {
    val key: String get() = "$path:$line:$deleted"
}

object DiffPositions {
    private val HUNK = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")

    /** File position of each line of a unified diff; null for hunk headers and git's own lines. */
    fun of(lines: List<String>): List<DiffPos?> {
        var old = 0
        var new = 0
        var inHunk = false
        return lines.map { line ->
            when (DiffLines.kind(line)) {
                DiffLineKind.HUNK -> {
                    val m = HUNK.find(line)
                    inHunk = m != null
                    if (m != null) {
                        old = m.groupValues[1].toInt()
                        new = m.groupValues[2].toInt()
                    }
                    null
                }
                DiffLineKind.ADD -> if (inHunk) DiffPos(new++, false) else null
                DiffLineKind.DEL -> if (inHunk) DiffPos(old++, true) else null
                DiffLineKind.CONTEXT -> if (inHunk && line.isNotEmpty()) DiffPos(new++, false).also { old++ } else null
                DiffLineKind.META -> null
            }
        }
    }
}

/** Notes waiting to be sent, one per file line (a second note on the same line replaces the first). */
class DiffNoteStore {
    private val notes = LinkedHashMap<String, DiffNote>()

    val size: Int get() = notes.size

    fun put(n: DiffNote) {
        if (n.note.isBlank()) notes.remove(n.key) else notes[n.key] = n.copy(note = n.note.trim())
    }

    fun get(path: String, pos: DiffPos): DiffNote? = notes["$path:${pos.line}:${pos.deleted}"]

    fun remove(n: DiffNote) {
        notes.remove(n.key)
    }

    fun clear() = notes.clear()

    /** By file, then line. */
    fun all(): List<DiffNote> = notes.values.sortedWith(compareBy<DiffNote> { it.path }.thenBy { it.line }.thenBy { it.deleted })

    companion object {
        private val stores = HashMap<String, DiffNoteStore>()

        /** The pending notes of one repository on one PC (app-wide, so the list and diff screens share them). */
        @Synchronized
        fun of(pcId: String, root: String): DiffNoteStore =
            stores.getOrPut(pcId + "|" + SessionSections.dirKey(root)) { DiffNoteStore() }
    }
}

/** Messages typed into an AI session from the Git changes screen. */
object AgentPrompts {
    /** A diff line is quoted under its note when it is at most this long. */
    const val MAX_CODE = 120

    const val COMMIT = "변경사항 커밋해"
    const val COMMIT_PUSH = "변경사항 커밋하고 푸시해"

    fun commit(push: Boolean): String = if (push) COMMIT_PUSH else COMMIT

    /**
     * "아래 변경 줄에 메모를 남겼어. 반영해줘." then per note `path:123 — note` (a removed line: `path:123(삭제된 줄)`),
     * with the diff line itself under it when short.
     */
    fun notes(notes: List<DiffNote>): String = buildString {
        append("아래 변경 줄에 메모를 남겼어. 확인하고 반영해줘.")
        for (n in notes) {
            append('\n').append(n.path).append(':').append(n.line)
            if (n.deleted) append("(삭제된 줄)")
            append(" — ").append(n.note.replace("\r\n", "\n").replace('\n', ' ').trim())
            val code = n.code.trimEnd()
            if (code.isNotBlank() && code.length <= MAX_CODE) append("\n    ").append(code)
        }
    }

    /**
     * The `/input` text for [message]: several lines go as one bracketed paste (the way the terminal pastes), so the
     * AI CLI takes them as one prompt instead of submitting at the first line break; cut to the host's limit.
     */
    fun inputText(message: String): String {
        val text = message.replace("\r\n", "\n").trim()
        if ('\n' !in text) return ShareTargets.fit(text)
        val start = "\u001b[200~"
        val end = "\u001b[201~"
        val room = ShareTargets.MAX_TEXT - PASTE_MARKS
        var body = text.replace('\n', '\r')
        if (body.length > room) {
            var cut = room
            if (Character.isHighSurrogate(body[cut - 1])) cut--
            body = body.substring(0, cut)
        }
        return start + body + end
    }

    /** False when [inputText] has to cut [message] short. */
    fun fits(message: String): Boolean = message.replace("\r\n", "\n").trim().length <= ShareTargets.MAX_TEXT - PASTE_MARKS

    private const val PASTE_MARKS = 12

    /**
     * Live AI sessions working in [root] (the repository) or a folder inside it, best first. Plain terminals are left
     * out: a shell would run each line of the message as a command.
     */
    fun targets(sessions: List<SessionInfo>, root: String): List<SessionInfo> =
        ShareTargets.order(sessions).filter { s ->
            !s.isAdmin && (s.agent != null || s.agentState != null) && s.cwd.isNotBlank() && root.isNotBlank() && PcPath.inside(s.cwd, root)
        }
}
