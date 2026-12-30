using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;

namespace Pkshell.Core.Projects;

/// <summary>One line of the chat view: what the person typed, what the AI CLI answered, or a tool call (one line).</summary>
/// <param name="Id">Stable within one transcript file: "&lt;byte offset of the line&gt;.&lt;block&gt;".</param>
/// <param name="Role">"user" | "assistant" | "tool".</param>
/// <param name="Tool">Tool name for role "tool" (Bash, Read, MCP ...), else null.</param>
/// <param name="Images">Pictures sent with a user message (each also stands in Text as <see cref="AgentChat.ImageMark"/>); not sent to the phone here.</param>
/// <param name="Uuid">Claude's id of the entry: a continued conversation's copy has the same one.</param>
public sealed record ChatMessage(string Id, string Role, string Text, string? Time, string? Tool = null,
    [property: JsonIgnore] int Images = 0, [property: JsonIgnore] string? Uuid = null);

public enum ChatFormat { Claude, Codex }

/// <summary>A read of a transcript: the messages found, where the next read starts, and whether more is already there.</summary>
public sealed record ChatChunk(List<ChatMessage> Messages, long Next, bool More);

/// <summary>Messages before a position: <see cref="Start"/> is where the next older read ends, 0 = nothing older.</summary>
public sealed record ChatOlder(List<ChatMessage> Messages, long Start);

/// <summary>
/// Reads Claude Code transcripts (<c>~\.claude\projects\&lt;dir&gt;\&lt;session&gt;.jsonl</c>) and Codex rollouts
/// (<c>~\.codex\sessions\YYYY\MM\DD\rollout-*.jsonl</c>) into chat messages. Both are JSON lines appended by the CLI;
/// entry types this does not know are skipped, so new CLI versions degrade to "fewer lines", not errors.
/// </summary>
public static class AgentChat
{
    public const int MaxText = 32_000;
    public const int MaxSummary = 200;
    /// <summary>First read of a file: only its last part (Claude transcripts reach hundreds of MB).</summary>
    public const int TailBytes = 4 << 20;
    /// <summary>One later read takes at most this much; the rest comes with <see cref="ChatChunk.More"/>.</summary>
    public const int ChunkBytes = 4 << 20;
    public const int MaxTailMessages = 300;
    public const int MaxOlderMessages = 100;
    /// <summary>One older read goes back at most this far looking for a message.</summary>
    public const int MaxOlderBytes = 64 << 20;
    public const string ImageMark = "[이미지]";

    /// <summary>
    /// Messages of <paramref name="path"/>: from byte <paramref name="from"/> (a previous <see cref="ChatChunk.Next"/>)
    /// or, when null or past the end (file replaced), the last <see cref="MaxTailMessages"/> of its tail. A line still
    /// being written is left for the next read.
    /// </summary>
    public static ChatChunk Read(string path, ChatFormat format, long? from, int tailBytes = TailBytes, int chunkBytes = ChunkBytes)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        long len = fs.Length;
        bool tail = from == null || from < 0 || from > len;
        long start = tail ? Math.Max(0, len - tailBytes) : from!.Value;
        long end = tail ? len : Math.Min(len, start + chunkBytes);
        var messages = new List<ChatMessage>();
        if (start >= end) return new ChatChunk(messages, start, false);

        // A tail window starting mid-file begins inside a line: start one byte early so a window that happens to
        // start on a line boundary keeps that line, then drop everything up to the first line break.
        bool skipFirst = tail && start > 0;
        if (skipFirst) start--;
        var buf = new byte[end - start];
        fs.Position = start;
        fs.ReadExactly(buf);

        int pos = 0;
        if (skipFirst)
        {
            int nl = Array.IndexOf(buf, (byte)'\n');
            if (nl < 0) return new ChatChunk(messages, end, end < len); // one giant line fills the window
            pos = nl + 1;
        }
        int last = Array.LastIndexOf(buf, (byte)'\n');
        if (last < pos)
        {
            // No complete line. Still being written (at the end), or longer than a whole chunk: skip that line.
            if (end >= len) return new ChatChunk(messages, start + pos, false);
            long after = SkipLine(fs, end);
            return new ChatChunk(messages, after, after < len);
        }
        while (pos <= last)
        {
            int nl = Array.IndexOf(buf, (byte)'\n', pos);
            int stop = nl > pos && buf[nl - 1] == '\r' ? nl - 1 : nl;
            if (stop > pos) ParseLine(format, Encoding.UTF8.GetString(buf, pos, stop - pos), start + pos, messages);
            pos = nl + 1;
        }
        if (tail && messages.Count > MaxTailMessages) messages.RemoveRange(0, messages.Count - MaxTailMessages);
        long next = start + last + 1;
        return new ChatChunk(messages, next, !tail && end < len);
    }

    /// <summary>
    /// The last <paramref name="max"/> messages of the lines before byte <paramref name="before"/> (a message's line
    /// offset or a previous <see cref="ChatOlder.Start"/>). A line's messages are never split between two reads.
    /// </summary>
    public static ChatOlder ReadBefore(string path, ChatFormat format, long before, int max = MaxOlderMessages, int chunkBytes = ChunkBytes)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        long end = Math.Clamp(before, 0, fs.Length);
        long limit = Math.Max(0, end - MaxOlderBytes);
        int window = chunkBytes;
        while (end > limit)
        {
            long start = Math.Max(0, end - window);
            long from = start > 0 ? start - 1 : 0; // see Read: keeps a line that begins exactly at start
            var buf = new byte[end - from];
            fs.Position = from;
            fs.ReadExactly(buf);
            int pos = 0;
            if (start > 0)
            {
                int nl = Array.IndexOf(buf, (byte)'\n');
                if (nl < 0 || nl == buf.Length - 1)
                {
                    // One line fills the window: look further back, or step over it when it is longer than a read may be.
                    if (window >= MaxOlderBytes) return new ChatOlder([], start);
                    window *= 2;
                    continue;
                }
                pos = nl + 1;
            }
            long first = from + pos;
            var messages = new List<ChatMessage>();
            var lines = new List<(long Offset, int Index)>();
            while (pos < buf.Length)
            {
                int nl = Array.IndexOf(buf, (byte)'\n', pos);
                if (nl < 0) nl = buf.Length;
                int stop = nl > pos && buf[nl - 1] == '\r' ? nl - 1 : nl;
                int had = messages.Count;
                if (stop > pos) ParseLine(format, Encoding.UTF8.GetString(buf, pos, stop - pos), from + pos, messages);
                if (messages.Count > had) lines.Add((from + pos, had));
                pos = nl + 1;
            }
            if (messages.Count > max)
            {
                var cut = lines.Last(l => l.Index <= messages.Count - max);
                messages.RemoveRange(0, cut.Index);
                return new ChatOlder(messages, cut.Offset);
            }
            if (messages.Count > 0) return new ChatOlder(messages, first);
            end = first;
        }
        return new ChatOlder([], end);
    }

    /// <summary>Position after the next line break at or after <paramref name="at"/> (end of file when none).</summary>
    internal static long SkipLine(FileStream fs, long at)
    {
        fs.Position = at;
        var block = new byte[64 * 1024];
        int n;
        while ((n = fs.Read(block, 0, block.Length)) > 0)
        {
            int nl = Array.IndexOf(block, (byte)'\n', 0, n);
            if (nl >= 0) return fs.Position - n + nl + 1;
        }
        return fs.Length;
    }

    public static void ParseLine(ChatFormat format, string line, long offset, List<ChatMessage> into)
    {
        try
        {
            using var doc = JsonDocument.Parse(line);
            Parse(format, doc.RootElement, offset, into);
        }
        catch (JsonException) { } // a torn or foreign line: not a message
    }

    internal static void Parse(ChatFormat format, JsonElement entry, long offset, List<ChatMessage> into)
    {
        if (entry.ValueKind != JsonValueKind.Object) return;
        if (format == ChatFormat.Claude) ParseClaude(entry, offset, into);
        else ParseCodex(entry, offset, into);
    }

    // ------------------------------------------------------------------ Claude Code

    private static readonly Regex CommandName = new("<command-name>(.*?)</command-name>", RegexOptions.Singleline | RegexOptions.CultureInvariant);
    private static readonly Regex CommandArgs = new("<command-args>(.*?)</command-args>", RegexOptions.Singleline | RegexOptions.CultureInvariant);
    private static readonly Regex BashInput = new("<bash-input>(.*?)</bash-input>", RegexOptions.Singleline | RegexOptions.CultureInvariant);

    /// <summary>Text the CLI writes into the conversation itself (outputs, reminders, notifications), not typed by a person.</summary>
    private static readonly string[] ClaudeNoise =
    {
        "<local-command-stdout>", "<local-command-stderr>", "<local-command-caveat>", "<bash-stdout>", "<bash-stderr>",
        "<task-notification>", "<system-reminder>", "[Image: source:", "[Request interrupted",
        // Other sessions and agents, hooks, and the summary a compacted conversation starts with (older versions: no flag).
        "Another Claude session sent a message:", "[Cross-session", "<teammate-message", "<user-prompt-submit-hook>", "Stop hook feedback:",
        "This session is being continued from a previous conversation",
    };
    /// <summary>The CLI wraps long pasted text in this; the text is the person's.</summary>
    private static readonly Regex PastedTag = new("</?pasted_content[^>]*>\\n?", RegexOptions.CultureInvariant);

    private static void ParseClaude(JsonElement e, long offset, List<ChatMessage> into)
    {
        var type = Str(e, "type");
        if (type == "attachment")
        {
            QueuedClaude(e, offset, into);
            return;
        }
        if (type != "user" && type != "assistant") return;
        if (True(e, "isMeta") || True(e, "isSidechain") || True(e, "isCompactSummary") || True(e, "isVisibleInTranscriptOnly")) return;
        // Lines the CLI recorded on its own (task notifications, reminders) or added itself (interruptions).
        if (Str(e, "rowSource") is "recorded" or "harness" or "hook") return;
        if (!e.TryGetProperty("message", out var msg) || msg.ValueKind != JsonValueKind.Object) return;
        if (!msg.TryGetProperty("content", out var content)) return;
        var time = Str(e, "timestamp");

        if (type == "user")
        {
            if (FromPerson(e)) AddUser(content, e, time, offset, into);
            return;
        }

        if (content.ValueKind == JsonValueKind.String)
        {
            if (content.GetString() is { Length: > 0 } s) into.Add(new ChatMessage($"{offset}.0", "assistant", Cap(s), time));
            return;
        }
        if (content.ValueKind != JsonValueKind.Array) return;
        int i = 0;
        foreach (var block in content.EnumerateArray())
        {
            switch (Str(block, "type"))
            {
                case "text":
                    if (Str(block, "text") is { } s && s.Trim().Length > 0) into.Add(new ChatMessage($"{offset}.{i}", "assistant", Cap(s.Trim()), time));
                    break;
                case "tool_use":
                    var name = Str(block, "name") ?? "tool";
                    into.Add(new ChatMessage($"{offset}.{i}", "tool", ClaudeToolSummary(name, block), time, name));
                    break;
            }
            i++;
        }
    }

    /// <summary>False when the entry names another origin than the person (another session, a task, a sub-agent).</summary>
    private static bool FromPerson(JsonElement e) =>
        !e.TryGetProperty("origin", out var o) || o.ValueKind != JsonValueKind.Object || Str(o, "kind") is null or "human";

    /// <summary>A message typed while Claude was working and taken up in the same turn: recorded as an attachment, not as a user entry.</summary>
    private static void QueuedClaude(JsonElement e, long offset, List<ChatMessage> into)
    {
        if (!e.TryGetProperty("attachment", out var a) || Str(a, "type") != "queued_command" || Str(a, "commandMode") is not (null or "prompt")) return;
        if (True(e, "isSidechain") || True(e, "isMeta") || True(a, "isMeta") || !FromPerson(a)) return;
        if (a.TryGetProperty("prompt", out var prompt)) AddUser(prompt, e, Str(a, "timestamp") ?? Str(e, "timestamp"), offset, into);
    }

    private static void AddUser(JsonElement content, JsonElement entry, string? time, long offset, List<ChatMessage> into)
    {
        var sb = new StringBuilder();
        int images = 0;
        if (content.ValueKind == JsonValueKind.String) sb.Append(UserText(content.GetString() ?? ""));
        else if (content.ValueKind == JsonValueKind.Array)
        {
            foreach (var block in content.EnumerateArray())
            {
                switch (Str(block, "type"))
                {
                    case "text":
                        if (UserText(Str(block, "text") ?? "") is { Length: > 0 } t) Append(sb, t);
                        break;
                    case "image":
                        Append(sb, ImageMark);
                        images++;
                        break;
                }
            }
        }
        if (sb.Length > 0) into.Add(new ChatMessage($"{offset}.0", "user", Cap(sb.ToString()), time, Images: images, Uuid: Str(entry, "uuid")));
    }

    /// <summary>What the person typed, from a user entry's text; null for text the CLI injected.</summary>
    internal static string? UserText(string text)
    {
        var t = text.Trim();
        if (t.Length == 0) return null;
        var cmd = CommandName.Match(t);
        if (cmd.Success)
        {
            var name = cmd.Groups[1].Value.Trim();
            var args = CommandArgs.Match(t) is { Success: true } a ? a.Groups[1].Value.Trim() : "";
            return args.Length > 0 ? $"{name} {args}" : name;
        }
        var bash = BashInput.Match(t);
        if (bash.Success) return "! " + bash.Groups[1].Value.Trim();
        foreach (var n in ClaudeNoise)
            if (t.StartsWith(n, StringComparison.Ordinal)) return null;
        return t.StartsWith("<pasted_content", StringComparison.Ordinal) || t.Contains("\n<pasted_content", StringComparison.Ordinal) ? PastedTag.Replace(t, "").Trim() : t;
    }

    /// <summary>"Read src\a.cs", "Bash git status": the tool's main argument.</summary>
    internal static string ClaudeToolSummary(string name, JsonElement block)
    {
        if (!block.TryGetProperty("input", out var input) || input.ValueKind != JsonValueKind.Object) return name;
        string? arg = name switch
        {
            "Bash" or "PowerShell" => Str(input, "command"),
            "Read" or "Write" or "Edit" or "MultiEdit" or "NotebookEdit" => Str(input, "file_path") ?? Str(input, "notebook_path"),
            "Grep" or "Glob" => Str(input, "pattern"),
            "Task" or "Agent" => Str(input, "description"),
            "WebFetch" => Str(input, "url"),
            "WebSearch" => Str(input, "query"),
            "Skill" => Str(input, "skill"),
            _ => null,
        };
        arg ??= FirstString(input);
        return Summary(name, arg);
    }

    // ------------------------------------------------------------------ Codex

    private static void ParseCodex(JsonElement e, long offset, List<ChatMessage> into)
    {
        if (Str(e, "type") != "event_msg" || !e.TryGetProperty("payload", out var p) || p.ValueKind != JsonValueKind.Object) return;
        var time = Str(e, "timestamp");
        var id = $"{offset}.0";
        switch (Str(p, "type"))
        {
            case "item_completed": // current format: one finished item per line
                if (p.TryGetProperty("item", out var item) && item.ValueKind == JsonValueKind.Object && CodexItem(item, id, time) is { } m) into.Add(m);
                break;
            // Older Codex versions (event per action).
            case "user_message":
                if (Str(p, "message") is { } u && u.Trim() is { Length: > 0 } typed && !CodexInjected(typed)) into.Add(new ChatMessage(id, "user", Cap(typed), time));
                break;
            case "agent_message":
                if (Str(p, "message") is { } a && a.Trim().Length > 0) into.Add(new ChatMessage(id, "assistant", Cap(a.Trim()), time));
                break;
            case "exec_command_begin":
                into.Add(new ChatMessage(id, "tool", Summary("Shell", CommandText(p)), time, "Shell"));
                break;
            case "mcp_tool_call_begin":
                var inv = p.TryGetProperty("invocation", out var iv) && iv.ValueKind == JsonValueKind.Object ? iv : p;
                into.Add(new ChatMessage(id, "tool", Summary("MCP", $"{Str(inv, "server")}.{Str(inv, "tool")}"), time, "MCP"));
                break;
            case "patch_apply_begin":
                into.Add(new ChatMessage(id, "tool", Summary("Edit", ChangedFiles(p)), time, "Edit"));
                break;
            case "web_search_end":
                into.Add(new ChatMessage(id, "tool", Summary("WebSearch", Str(p, "query")), time, "WebSearch"));
                break;
        }
    }

    /// <summary>Context Codex puts into the conversation as if the user had said it.</summary>
    private static bool CodexInjected(string text) => CodexNoise.Any(n => text.StartsWith(n, StringComparison.Ordinal));

    private static readonly string[] CodexNoise =
    {
        "<environment_context>", "<user_instructions>", "<turn_aborted>", "<subagent_notification>", "<skill>", "# AGENTS.md instructions for ",
    };

    private static ChatMessage? CodexItem(JsonElement item, string id, string? time)
    {
        var type = Str(item, "type") ?? "";
        switch (type)
        {
            case "UserMessage":
            {
                var t = JoinText(item, "text", ImageMark);
                int images = item.TryGetProperty("content", out var c) && c.ValueKind == JsonValueKind.Array
                    ? c.EnumerateArray().Count(b => (Str(b, "type") ?? "").Contains("image", StringComparison.OrdinalIgnoreCase)) : 0;
                return t.Length > 0 && !CodexInjected(t) ? new ChatMessage(id, "user", Cap(t), time, Images: images) : null;
            }
            case "AgentMessage":
            {
                var t = JoinText(item, "text", null);
                return t.Length > 0 ? new ChatMessage(id, "assistant", Cap(t), time) : null;
            }
            case "Reasoning" or "ContextCompaction":
                return null;
            case "CommandExecution":
                return new ChatMessage(id, "tool", Summary("Shell", CommandText(item)), time, "Shell");
            case "McpToolCall":
                return new ChatMessage(id, "tool", Summary("MCP", $"{Str(item, "server")}.{Str(item, "tool")}"), time, "MCP");
            case "FileChange":
                return new ChatMessage(id, "tool", Summary("Edit", ChangedFiles(item)), time, "Edit");
            case "Extension":
            {
                var kind = Str(item, "kind") ?? "Extension";
                return new ChatMessage(id, "tool", Summary(kind, Str(item, "query") ?? FirstString(item, "id", "type", "kind")), time, kind);
            }
            case "ImageView":
                return new ChatMessage(id, "tool", Summary("ImageView", FileName(Str(item, "path"))), time, "ImageView");
            case "SubAgentActivity":
                return Str(item, "kind") == "started"
                    ? new ChatMessage(id, "tool", Summary("Agent", Str(item, "agent_path")), time, "Agent")
                    : null;
            default:
                return type.Length > 0 ? new ChatMessage(id, "tool", Summary(type, null), time, type) : null;
        }
    }

    /// <summary>The command a shell call ran: the script after -Command / -c / /c, else the words joined.</summary>
    private static string? CommandText(JsonElement e)
    {
        if (!e.TryGetProperty("command", out var c)) return null;
        if (c.ValueKind == JsonValueKind.String) return c.GetString();
        if (c.ValueKind != JsonValueKind.Array) return null;
        var words = c.EnumerateArray().Where(w => w.ValueKind == JsonValueKind.String).Select(w => w.GetString() ?? "").ToList();
        for (int i = 0; i < words.Count - 1; i++)
            if (words[i] is "-Command" or "-command" or "-c" or "/c" or "/C" or "-lc") return words[i + 1];
        return string.Join(' ', words);
    }

    private static string? ChangedFiles(JsonElement e)
    {
        if (!e.TryGetProperty("changes", out var ch) || ch.ValueKind != JsonValueKind.Object) return null;
        var names = ch.EnumerateObject().Select(f => FileName(f.Name)).ToList();
        return names.Count == 0 ? null : string.Join(", ", names);
    }

    private static string? FileName(string? path)
    {
        if (string.IsNullOrEmpty(path)) return null;
        var p = path.TrimEnd('/', '\\');
        int cut = p.LastIndexOfAny(new[] { '/', '\\' });
        return cut >= 0 ? p[(cut + 1)..] : p;
    }

    /// <summary>Text blocks of a Codex item's "content" (types text / Text / input_text / output_text) joined.</summary>
    private static string JoinText(JsonElement item, string field, string? imageMark)
    {
        if (!item.TryGetProperty("content", out var content) || content.ValueKind != JsonValueKind.Array) return "";
        var sb = new StringBuilder();
        foreach (var block in content.EnumerateArray())
        {
            var type = Str(block, "type") ?? "";
            if (type.Contains("image", StringComparison.OrdinalIgnoreCase)) { if (imageMark != null) Append(sb, imageMark); }
            else if (Str(block, field) is { } t && t.Trim().Length > 0) Append(sb, t.Trim());
        }
        return sb.ToString();
    }

    // ------------------------------------------------------------------ helpers

    private static void Append(StringBuilder sb, string t)
    {
        if (sb.Length > 0) sb.Append('\n');
        sb.Append(t);
    }

    private static string Summary(string name, string? arg)
    {
        if (string.IsNullOrWhiteSpace(arg)) return name;
        var one = Regex.Replace(arg.Trim(), @"\s+", " ");
        var s = $"{name} {one}";
        return s.Length <= MaxSummary ? s : s[..(MaxSummary - 1)] + "…";
    }

    private static string Cap(string t) => t.Length <= MaxText ? t : t[..MaxText] + "…";

    private static string? Str(JsonElement e, string name) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static bool True(JsonElement e, string name) =>
        e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.True;

    private static string? FirstString(JsonElement obj, params string[] skip)
    {
        foreach (var p in obj.EnumerateObject())
            if (p.Value.ValueKind == JsonValueKind.String && !skip.Contains(p.Name) && p.Value.GetString() is { Length: > 0 } s) return s;
        return null;
    }
}
