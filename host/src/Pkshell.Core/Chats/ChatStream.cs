using System.Text.Json;

namespace Pkshell.Core.Chats;

/// <summary>What one output line of an AI CLI run means for the chat.</summary>
public abstract record ChatEvent;

/// <summary>The CLI's conversation id (continue with it next time).</summary>
public sealed record ChatSessionEvent(string Id) : ChatEvent;

/// <summary>A new piece of answer text starts (Claude: a text content block).</summary>
public sealed record ChatTextStart : ChatEvent;

/// <summary>More characters of the current answer text.</summary>
public sealed record ChatTextDelta(string Text) : ChatEvent;

/// <summary>A whole piece of answer text at once (Codex messages; Claude without partial messages).</summary>
public sealed record ChatTextBlock(string Text) : ChatEvent;

/// <summary>A tool the AI used, as one line ("파일 읽음: files/a.md").</summary>
public sealed record ChatToolEvent(string Line) : ChatEvent;

/// <summary>The AI is thinking (nothing of it is shown but a status line).</summary>
public sealed record ChatThinkingEvent : ChatEvent;

/// <summary>Claude's id of a message it finished: the run's last one marks where an edit can resume from.</summary>
public sealed record ChatAnchorEvent(string Id) : ChatEvent;

/// <summary>The run failed; the message is shown on the answer.</summary>
public sealed record ChatFailedEvent(string Message) : ChatEvent;

/// <summary>Turns a CLI's JSON lines into <see cref="ChatEvent"/>s. One instance per run (Claude's parser keeps state).</summary>
public interface IChatStreamParser
{
    IReadOnlyList<ChatEvent> Parse(string line);
}

public static class ChatStreamParsers
{
    public static IChatStreamParser For(string engine, string folder) =>
        engine == ChatEngines.Codex ? new CodexStreamParser(folder) : new ClaudeStreamParser(folder);

    internal static JsonElement? Object(string line)
    {
        var t = line.TrimStart();
        if (t.Length == 0 || t[0] != '{') return null; // stderr text mixed into the output
        try
        {
            using var doc = JsonDocument.Parse(t);
            return doc.RootElement.ValueKind == JsonValueKind.Object ? doc.RootElement.Clone() : null;
        }
        catch (JsonException) { return null; }
    }

    internal static string? Str(this JsonElement e, string name) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    internal static JsonElement? Obj(this JsonElement e, string name) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Object ? v : null;

    internal static IEnumerable<JsonElement> Arr(this JsonElement e, string name) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Array ? v.EnumerateArray() : [];

    /// <summary><paramref name="path"/> relative to the chat folder when it is inside it ("files/a.md"), else as given.</summary>
    internal static string Rel(string? path, string folder)
    {
        if (string.IsNullOrEmpty(path)) return "";
        try
        {
            var full = Path.GetFullPath(Path.IsPathRooted(path) ? path : Path.Combine(folder, path));
            var root = Path.GetFullPath(folder).TrimEnd('\\', '/') + Path.DirectorySeparatorChar;
            if (full.StartsWith(root, StringComparison.OrdinalIgnoreCase)) return full[root.Length..].Replace('\\', '/');
        }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException) { }
        return path;
    }

    public static string OneLine(string? s, int max = 120)
    {
        var t = (s ?? "").Replace("\r", " ").Replace('\n', ' ').Trim();
        return t.Length > max ? t[..(max - 1)] + "…" : t;
    }
}

/// <summary>
/// <c>claude -p --output-format stream-json --verbose --include-partial-messages</c>: <c>system/init</c> (session_id),
/// <c>stream_event</c> (content_block_start / text_delta: the answer as it is written), <c>assistant</c> (whole
/// messages: tool_use blocks with their full input), <c>result</c> (end; is_error).
/// </summary>
public sealed class ClaudeStreamParser : IChatStreamParser
{
    private readonly string _folder;
    private bool _sawDelta;
    private bool _session;

    public ClaudeStreamParser(string folder) { _folder = folder; }

    public IReadOnlyList<ChatEvent> Parse(string line)
    {
        if (ChatStreamParsers.Object(line) is not { } o) return [];
        var list = new List<ChatEvent>();
        switch (o.Str("type"))
        {
            case "system":
                if (o.Str("subtype") == "init" && o.Str("session_id") is { Length: > 0 } sid) Session(list, sid);
                break;
            case "stream_event":
                if (o.Obj("event") is not { } ev) break;
                if (ev.Str("type") == "content_block_start" && ev.Obj("content_block")?.Str("type") == "text") list.Add(new ChatTextStart());
                else if (ev.Str("type") == "content_block_start" && ev.Obj("content_block")?.Str("type") is "thinking" or "redacted_thinking") list.Add(new ChatThinkingEvent());
                else if (ev.Str("type") == "content_block_delta" && ev.Obj("delta") is { } d && d.Str("type") == "text_delta"
                    && d.Str("text") is { Length: > 0 } t)
                {
                    _sawDelta = true;
                    list.Add(new ChatTextDelta(t));
                }
                break;
            case "assistant":
                if (o.Obj("message") is not { } msg) break;
                if (o.Str("uuid") is { Length: > 0 } uuid) list.Add(new ChatAnchorEvent(uuid));
                foreach (var c in msg.Arr("content"))
                {
                    var kind = c.Str("type");
                    if (kind == "tool_use") list.Add(new ChatToolEvent(Tool(c.Str("name") ?? "?", c.Obj("input"), _folder)));
                    else if (kind == "text" && !_sawDelta && c.Str("text") is { Length: > 0 } text) list.Add(new ChatTextBlock(text));
                }
                break;
            case "result":
                if (o.Str("session_id") is { Length: > 0 } rs) Session(list, rs);
                bool err = o.TryGetProperty("is_error", out var ie) && ie.ValueKind == JsonValueKind.True;
                if (!err && o.Str("subtype") is null or "success") break;
                var m = o.Str("result");
                if (string.IsNullOrWhiteSpace(m)) m = string.Join(" ", o.Arr("errors").Select(x => x.ValueKind == JsonValueKind.String ? x.GetString() : x.ToString()));
                if (string.IsNullOrWhiteSpace(m)) m = o.Str("subtype") ?? "error";
                list.Add(new ChatFailedEvent(ChatStreamParsers.OneLine(m, 300)));
                break;
        }
        return list;
    }

    private void Session(List<ChatEvent> list, string id)
    {
        if (_session) return;
        _session = true;
        list.Add(new ChatSessionEvent(id));
    }

    internal static string Tool(string name, JsonElement? input, string folder)
    {
        var i = input ?? default;
        string P(string key) => ChatStreamParsers.Rel(i.Str(key), folder);
        return name switch
        {
            "Read" => "파일 읽음: " + P("file_path"),
            "Write" => "파일 씀: " + P("file_path"),
            "Edit" or "MultiEdit" => "파일 수정: " + P("file_path"),
            "NotebookEdit" => "파일 수정: " + P("notebook_path"),
            "Glob" => "파일 찾기: " + ChatStreamParsers.OneLine(i.Str("pattern")),
            "Grep" => "내용 검색: " + ChatStreamParsers.OneLine(i.Str("pattern")),
            "WebSearch" => "웹 검색: " + ChatStreamParsers.OneLine(i.Str("query")),
            "WebFetch" => "웹 페이지: " + ChatStreamParsers.OneLine(i.Str("url")),
            "PowerShell" => "명령 실행: " + ChatStreamParsers.OneLine(i.Str("command")),
            _ => "도구: " + name,
        };
    }
}

/// <summary>
/// <c>codex exec --json</c>: <c>thread.started</c> (thread_id), <c>item.completed</c> (agent_message, command_execution,
/// file_change, web_search, mcp_tool_call; "error" items are warnings), <c>turn.failed</c> / <c>error</c> (failure).
/// Codex sends each message whole, not character by character.
/// </summary>
public sealed class CodexStreamParser : IChatStreamParser
{
    private readonly string _folder;

    public CodexStreamParser(string folder) { _folder = folder; }

    public IReadOnlyList<ChatEvent> Parse(string line)
    {
        if (ChatStreamParsers.Object(line) is not { } o) return [];
        var list = new List<ChatEvent>();
        switch (o.Str("type"))
        {
            case "thread.started":
                if (o.Str("thread_id") is { Length: > 0 } id) list.Add(new ChatSessionEvent(id));
                break;
            case "item.completed":
                if (o.Obj("item") is { } item) Item(item, list);
                break;
            case "turn.failed":
                list.Add(new ChatFailedEvent(ChatStreamParsers.OneLine(o.Obj("error")?.Str("message") ?? "turn failed", 300)));
                break;
            case "error":
                list.Add(new ChatFailedEvent(ChatStreamParsers.OneLine(o.Str("message") ?? "error", 300)));
                break;
        }
        return list;
    }

    private void Item(JsonElement item, List<ChatEvent> list)
    {
        switch (item.Str("type"))
        {
            case "agent_message":
                if (item.Str("text") is { Length: > 0 } t) list.Add(new ChatTextBlock(t));
                break;
            case "command_execution":
                list.Add(new ChatToolEvent("명령 실행: " + ChatStreamParsers.OneLine(Command(item.Str("command")))));
                break;
            case "file_change":
                foreach (var c in item.Arr("changes"))
                {
                    var verb = c.Str("kind") switch { "add" => "파일 씀: ", "delete" => "파일 삭제: ", _ => "파일 수정: " };
                    list.Add(new ChatToolEvent(verb + ChatStreamParsers.Rel(c.Str("path"), _folder)));
                }
                break;
            case "web_search":
                list.Add(new ChatToolEvent("웹 검색: " + ChatStreamParsers.OneLine(item.Str("query") ?? item.Obj("action")?.Str("query"))));
                break;
            case "mcp_tool_call":
                list.Add(new ChatToolEvent("도구: " + item.Str("server") + "." + item.Str("tool")));
                break;
        }
    }

    /// <summary>The command inside Codex's shell wrapper (<c>"...powershell.exe" -Command 'whoami'</c> → <c>whoami</c>).</summary>
    internal static string Command(string? command)
    {
        var c = command ?? "";
        foreach (var flag in new[] { " -Command ", " -lc " })
        {
            var at = c.IndexOf(flag, StringComparison.OrdinalIgnoreCase);
            if (at < 0) continue;
            c = c[(at + flag.Length)..].Trim();
            break;
        }
        if (c.Length >= 2 && (c[0] == '\'' || c[0] == '"') && c[^1] == c[0]) c = c[1..^1];
        return c;
    }
}
