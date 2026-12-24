package com.neststudio.pocketshell.core

/** Web addresses opened from a terminal in the web view (로컬창), newest first, one per line, no duplicates. */
object LinkHistory {
    const val MAX = 100

    fun parse(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun toText(list: List<String>): String = list.joinToString("\n")

    /** Puts [url] at the top; an existing entry is moved up, not repeated. Keeps the newest [max]. */
    fun add(list: List<String>, url: String, max: Int = MAX): List<String> {
        val u = url.trim()
        if (u.isEmpty()) return list
        return (listOf(u) + list.filter { it != u }).take(max)
    }

    fun remove(list: List<String>, url: String): List<String> = list.filter { it != url }
}
