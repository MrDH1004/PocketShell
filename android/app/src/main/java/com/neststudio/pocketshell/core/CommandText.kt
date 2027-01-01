package com.neststudio.pocketshell.core

/**
 * Text that will run on the PC but was written by someone else (an AI answer, the clipboard): what is shown must be what
 * runs. Characters nobody can see, or that turn the reading direction around, are taken out and counted.
 */
object CommandText {
    data class Cleaned(val text: String, val removed: Int)

    fun clean(raw: String): Cleaned {
        val s = StringBuilder(raw.length)
        var removed = 0
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '\r'.code -> s.append('\n').also { if (i < raw.length && raw[i] == '\n') i++ }
                cp == '\n'.code -> s.append('\n')
                cp == '\t'.code -> s.append("    ") // a shell would complete a file name on it
                invisible(cp) -> removed++
                cp != ' '.code && isSpace(cp) -> s.append(' ')
                else -> s.appendCodePoint(cp)
            }
        }
        val text = s.toString().split('\n').joinToString("\n") { it.trimEnd() }.trim('\n')
        return Cleaned(if ('\n' in text) text else text.trim(), removed)
    }

    /** Shows nothing, or changes how the text around it is shown. */
    fun invisible(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
        Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
        // Hangul fillers, blank Braille, joiners and variation selectors are letters or marks by name only.
        else -> cp == 0x034F || cp == 0x115F || cp == 0x1160 || cp == 0x17B4 || cp == 0x17B5 || cp in 0x180B..0x180F || cp == 0x2800 ||
            cp == 0x3164 || cp == 0xFFA0 || cp == 0xFFFD || cp in 0xFE00..0xFE0F || cp in 0xE0000..0xE0FFF
    }

    fun isSpace(cp: Int): Boolean = Character.isSpaceChar(cp) || cp in 9..13

    /** [text] with only what can be seen: how the same words compare whatever way a screen broke them. */
    fun visible(text: String): String {
        val s = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!isSpace(cp) && !invisible(cp)) s.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return s.toString()
    }
}

/** Is a piece of text a command, and for which shell. Strict: an ordinary word of code must not look like one. */
object Commands {
    enum class Shell(val id: String, val label: String) { POWERSHELL("powershell", "PowerShell"), CMD("cmd", "CMD"), BASH("bash", "Git Bash") }

    private val PS_LANG = setOf("powershell", "ps1", "pwsh", "ps", "posh")
    private val CMD_LANG = setOf("cmd", "bat", "batch", "dos", "batchfile", "winbatch")
    private val BASH_LANG = setOf("bash", "sh", "zsh", "ksh")
    /** Says "a shell" but not which one. */
    private val ANY_LANG = setOf("shell", "console", "terminal", "shellsession", "shell-session", "commandline")
    private val TEXT_LANG = setOf("text", "txt", "plain", "plaintext", "none")

    private val VERBS = ("add|clear|close|copy|enter|exit|find|format|get|hide|join|lock|move|new|open|optimize|pop|push|redo|remove|rename|reset|resize|search|select|set|show|skip|split|step|switch|undo|unlock|watch|" +
        "backup|checkpoint|compare|compress|convert|convertfrom|convertto|dismount|edit|expand|export|group|import|initialize|limit|merge|mount|out|publish|restore|save|sync|unpublish|update|" +
        "debug|measure|ping|repair|resolve|test|trace|connect|disconnect|read|receive|send|write|block|grant|protect|revoke|unblock|unprotect|use|" +
        "approve|assert|build|complete|confirm|deny|deploy|disable|enable|install|invoke|register|request|restart|resume|start|stop|submit|suspend|uninstall|unregister|wait|where|foreach|sort|tee")
    private val CMDLET = Regex("^(?:$VERBS)-[A-Za-z][A-Za-z0-9]{2,}$", RegexOption.IGNORE_CASE)
    private val PIPED_CMDLET = Regex("""[|;(]\s*(?:$VERBS)-[A-Z][A-Za-z0-9]{2,}""")

    /** Programs that are commands with anything after them. */
    private val TOOLS = ("git gh npm npx pnpm yarn bun bunx deno node python python3 py pip pip3 pipx uv uvx poetry conda dotnet msbuild nuget cargo rustup rustc javac java mvn gradle gradlew adb fastboot sdkmanager emulator flutter dart " +
        "docker docker-compose kubectl helm terraform aws az gcloud ssh scp sftp rsync curl wget tar 7z winget choco scoop wsl psh claude codex gemini ollama ffmpeg ffprobe yt-dlp magick tailscale vercel netlify firebase supabase prisma tsc vite eslint prettier jest vitest pytest ruff black mypy " +
        "ipconfig ping tracert pathping netstat nslookup netsh arp route getmac nbtstat tasklist taskkill systeminfo sfc dism chkdsk diskpart defrag fsutil cipher manage-bde bcdedit bootrec powercfg shutdown logoff schtasks reg regedit regsvr32 rundll32 sc wmic wevtutil gpupdate gpresult driverquery pnputil verifier " +
        "icacls takeown cacls attrib robocopy xcopy certutil msiexec cdb windbg kd dumpbin signtool w32tm quser query vssadmin wbadmin bitsadmin cscript wscript mstsc explorer notepad powershell pwsh cmd bash clip findstr openssl sqlcmd mysql psql sqlite3 redis-cli pm2 nodemon serve http-server ng nx turbo cmake ninja gcc g++ clang sudo chmod chown apt apt-get brew systemctl")
        .split(' ').toSet()

    /** Programs that do something useful alone. */
    private val ALONE = setOf("ipconfig", "systeminfo", "tasklist", "netstat", "whoami", "hostname", "getmac", "driverquery", "gpresult", "gpupdate", "quser", "mdsched", "msinfo32", "winver", "dxdiag", "msconfig", "cleanmgr", "perfmon", "resmon", "taskmgr", "ver")

    /** English words as well: only with an argument that no sentence has. */
    private val WORDS = setOf("cd", "dir", "ls", "cat", "type", "del", "erase", "rd", "rmdir", "rm", "md", "mkdir", "copy", "cp", "move", "mv", "ren", "start", "call", "find", "where", "more", "sort", "for", "if", "set", "setx", "echo", "pushd", "popd", "title", "tree", "code", "go", "net", "mklink", "assoc", "ftype", "fc", "comp", "kill", "ps", "iex", "iwr", "irm", "sudo", "export", "source", "chmod", "chown", "touch", "grep", "egrep", "sed", "awk", "head", "tail", "which", "xargs", "unzip", "zip", "ln", "df", "du", "env", "nohup", "printf")
    private val SUBCOMMANDS = mapOf(
        "go" to setOf("build", "run", "test", "mod", "get", "install", "fmt", "vet", "generate", "env", "version", "clean", "work", "list"),
        "net" to setOf("start", "stop", "user", "use", "localgroup", "share", "session", "view", "accounts", "config", "statistics"),
        "make" to setOf("all", "clean", "install", "test", "build", "run", "check", "dist"),
    )
    private val BASH_FIRST = setOf("sudo", "export", "source", "chmod", "chown", "touch", "grep", "egrep", "sed", "awk", "head", "tail", "which", "xargs", "unzip", "zip", "ln", "df", "du", "env", "nohup", "printf", "apt", "apt-get", "brew", "systemctl")
    private val CMD_FIRST = setOf("sc", "where", "fc", "set", "find", "mklink", "assoc", "ftype", "title", "ver", "for", "if", "call", "wmic", "erase", "comp", "curl", "wget")
    /** In PowerShell these are aliases that know nothing of `/x` options. */
    private val CMD_WITH_SLASH = setOf("dir", "del", "rd", "rmdir", "copy", "move", "start", "md", "mkdir", "ren", "type", "echo", "cd")
    private val RUNS = Regex("""\.(?:exe|com|cmd|bat|ps1|msi|msc|vbs|py|sh)$""", RegexOption.IGNORE_CASE)
    private val DROPPED = Regex("""\.(?:exe|com|cmd|bat|msc)$""", RegexOption.IGNORE_CASE)
    private val OPTION = Regex("""^(?:--?[A-Za-z][\w-]*(?:[=:].*)?|/[A-Za-z?][\w-]*(?::.*)?)$""")
    private val DASH_OPTION = Regex("""^--?[A-Za-z][\w-]*(?:[=:].*)?$""")
    private val NAME = Regex("""^[a-z][a-z0-9+._-]*$""")
    private val PROMPT = Regex("""^(?:PS [^>\n]*> ?|\$ (?=[\w./~"'])|[A-Za-z]:\\[^>\n|<"]*>(?=\S))""")
    private val DRIVE = Regex("""(?<![\w"'])[A-Za-z]:\\""")

    private val EMPTY_PROMPT = Regex("""^(?:PS )?[A-Za-z]:\\[^>|<"]*> ?$""")

    /** Is [line] a PowerShell or cmd prompt with nothing after it. */
    fun emptyPrompt(line: String): Boolean = EMPTY_PROMPT.matches(line)

    /** [text] without the prompt a shell shows before a command. */
    fun withoutPrompt(text: String): String = text.lines().joinToString("\n") { PROMPT.replaceFirst(it, "") }

    /** The shell for the command [text], or null when it is none. [lang]: of the code block it fills ([block]). */
    fun shellOf(text: String, block: Boolean = false, lang: String? = null): Shell? {
        val t = withoutPrompt(text).trim()
        if (t.isEmpty() || t.length > MAX) return null
        val first = t.lines().firstOrNull { it.isNotBlank() && !isComment(it) }?.trim() ?: return null
        if (block && lang != null) when (lang) {
            in PS_LANG -> return Shell.POWERSHELL
            in CMD_LANG -> return Shell.CMD
            in BASH_LANG -> return if (DRIVE.containsMatchIn(t) || isPowerShell(first)) decide(first, t) else Shell.BASH
            in ANY_LANG -> return decide(first, t)
            !in TEXT_LANG -> return null
        }
        return if (isCommand(first)) decide(first, t) else null
    }

    private const val MAX = 8000

    private fun isComment(line: String) = line.trimStart().let { it.startsWith("#") || it.startsWith("::") || it.startsWith("rem ", true) }

    private fun isPowerShell(line: String): Boolean {
        val word = line.substringBefore(' ')
        return CALL.containsMatchIn(line) || ASSIGN.containsMatchIn(line) || TYPE.containsMatchIn(line) || CMDLET.matches(word) || PIPED_CMDLET.containsMatchIn(line) ||
            (word.startsWith("(") && CMDLET.matches(word.drop(1))) || word.lowercase() in setOf("iex", "iwr", "irm")
    }

    private val CALL = Regex("""^[&.]\s*["'$({]|^&\s*[A-Za-z.]""")
    private val ASSIGN = Regex("""^\$(?:env:|global:|script:)?\w+\s*(?:=|\+=|\|)|^\$\w+\.\w+\(""", RegexOption.IGNORE_CASE)
    private val TYPE = Regex("""^\[[\w.]+]::\w+\(""")
    private val BASH_VAR = Regex("""^[A-Za-z_]\w*=\S*\s+[a-z./]""")

    /** The words of [line]; a quoted one keeps its quotes. */
    private fun words(line: String): List<String> {
        val out = mutableListOf<String>()
        val w = StringBuilder()
        var quote = '\u0000'
        for (c in line) {
            if (quote != '\u0000') { w.append(c); if (c == quote) quote = '\u0000' }
            else if (c == '"' || (c == '\'' && w.isEmpty())) { w.append(c); quote = c }
            else if (c == ' ') { if (w.isNotEmpty()) out += w.toString(); w.clear() }
            else w.append(c)
        }
        if (w.isNotEmpty()) out += w.toString()
        return out
    }

    private fun isCommand(line: String): Boolean {
        val words = words(line)
        val raw = words.firstOrNull() ?: return false
        val args = words.drop(1)
        if (CMDLET.matches(raw)) return args.isNotEmpty() || raw.startsWith("Get-", true)
        if (isPowerShell(line)) return CALL.containsMatchIn(line) || args.isNotEmpty() || '(' in line
        val path = raw.trim('"', '\'')
        val name = path.substringAfterLast('\\').substringAfterLast('/')
        if (raw.startsWith("\"") || raw.startsWith("'")) return RUNS.containsMatchIn(path) && args.isNotEmpty()
        if (path != name) return args.isNotEmpty() && (RUNS.containsMatchIn(name) || (path.startsWith("./") || path.startsWith(".\\")) && NAME.matches(name))
        val key = DROPPED.replace(name, "").lowercase()
        if (args.isEmpty()) return key in ALONE && (name == name.lowercase() || RUNS.containsMatchIn(name))
        if (BASH_VAR.containsMatchIn(line)) return isCommand(line.substringAfter(' ').trim())
        val plain = args.none { it.length == 1 && it[0] in "=+" } // `x = y`
        if (!plain && key != "set") return false
        if (name != name.lowercase() && !RUNS.containsMatchIn(name) && name != name.uppercase()) return false // `Git is …`
        if (name.length > 1 && name == name.uppercase() && key !in WORDS && key !in TOOLS) return false
        if (args.any { a -> a.any { it in '가'..'힣' } } && args.none { it.startsWith("-") || it.any { c -> c in "\"'\\/.=%$<>|&" } }) return false // a sentence
        SUBCOMMANDS[key]?.let { subs -> return args[0] in subs || args[0].let { it.startsWith("-") || '.' in it || '/' in it } }
        if (key in TOOLS) return true
        if (key in WORDS) return args.any { a -> OPTION.matches(a) || a.any { it in "\"'\\/.=%$<>|&*~" || it.isDigit() } } && !line.endsWith('.') || (key == "echo" || key == "cd") && args.size == 1
        if (RUNS.containsMatchIn(name)) return true
        return NAME.matches(name) && args.any { DASH_OPTION.matches(it) } && args.none { it.length == 1 && it[0] in "{}()<>" }
    }

    private fun decide(first: String, all: String): Shell {
        if (all.lines().any { isPowerShell(it.trim()) }) return Shell.POWERSHELL
        val raw = first.substringBefore(' ')
        val key = DROPPED.replace(raw, "").lowercase()
        val bare = unquoted(all)
        if (key in BASH_FIRST || raw.startsWith("./") || raw.endsWith(".sh") || BASH_VAR.containsMatchIn(first) || "/dev/null" in bare || "<<" in bare ||
            Regex("""\\\n""").containsMatchIn(all) || Regex("""\bdone\b|\bfi\b""").containsMatchIn(bare) && '\n' in all ||
            (key == "ls" || key == "rm" || key == "cp" || key == "mkdir" || key == "ps" || key == "cat") && Regex("""\s-[a-zA-Z]+\b""").containsMatchIn(bare)
        ) return Shell.BASH
        val cmd = raw.startsWith("\"") || key in CMD_FIRST && !(raw.endsWith(".exe", true)) ||
            key in CMD_WITH_SLASH && Regex("""\s/[A-Za-z?]""").containsMatchIn(bare) ||
            Regex("""%[A-Za-z_]\w*%|%%?[a-zA-Z] in\b|[12]?>\s*nul\b""", RegexOption.IGNORE_CASE).containsMatchIn(all) ||
            "&&" in bare || "||" in bare || Regex("""\s&\s*\S""").containsMatchIn(bare) || Regex("""\^\n""").containsMatchIn(all) ||
            '$' !in all && bare.any { it in "(){}^" }
        return if (cmd) Shell.CMD else Shell.POWERSHELL
    }

    /** [s] with what stands in double quotes left out. */
    private fun unquoted(s: String): String {
        val out = StringBuilder()
        var inside = false
        for (c in s) if (c == '"') inside = !inside else if (!inside) out.append(c)
        return out.toString()
    }
}
