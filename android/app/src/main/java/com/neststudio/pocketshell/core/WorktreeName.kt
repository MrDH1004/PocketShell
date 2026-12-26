package com.neststudio.pocketshell.core

/** The PC's worktree task-name rule (host `GitWorktrees.Slug`), checked on the phone before sending. */
object WorktreeName {
    const val MAX = 40
    private val shape = Regex("^[a-z0-9][a-z0-9._-]*$")

    /** Branch / folder suffix for [name], or null and why (same messages as the PC). */
    fun slug(name: String?): Pair<String?, String?> {
        val s = (name ?: "").trim().lowercase().replace(Regex("\\s+"), "-")
        if (s.isEmpty()) return null to "작업 이름을 입력하세요"
        if (s.length > MAX) return null to "작업 이름은 ${MAX}자 이하로 입력하세요"
        if (!shape.matches(s)) return null to "작업 이름은 영문 소문자·숫자·-·_·.만 쓸 수 있습니다 (영문·숫자로 시작)"
        if (s.contains("..") || s.endsWith('.') || s.endsWith(".lock")) return null to "Git 브랜치 이름으로 쓸 수 없는 작업 이름입니다"
        return s to null
    }
}
