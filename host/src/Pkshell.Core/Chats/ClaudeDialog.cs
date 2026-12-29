using System.Globalization;
using System.Text;
using System.Text.Json;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.Chats;

public enum ChatAnswer { Approved, Refused, TimedOut }

/// <summary>
/// One tool call waiting for the user. <see cref="Text"/> is the whole command, or the path; <see cref="Detail"/> what would be
/// written. Characters that could hide something are spelled out (<see cref="Visible"/>).
/// </summary>
/// <param name="Kind">"command", "write", "read" or "search".</param>
public sealed record ChatApproval(string Id, string Kind, string Text, string Folder, string? Detail, string? Reason, string Expires)
{
    private const int MaxInNotification = 300, MaxLinesInNotification = 7;

    /// <summary>Control and invisible formatting characters (right-to-left marks, zero-width) as [U+202E]; line ends as \n.</summary>
    public static string Visible(string text)
    {
        var sb = new StringBuilder(text.Length);
        foreach (var r in text.Replace("\r\n", "\n").EnumerateRunes())
        {
            var hidden = r.Value is not ('\n' or '\t') && Rune.GetUnicodeCategory(r) is UnicodeCategory.Control or UnicodeCategory.Format
                or UnicodeCategory.LineSeparator or UnicodeCategory.ParagraphSeparator;
            if (hidden) sb.Append(CultureInfo.InvariantCulture, $"[U+{r.Value:X4}]");
            else sb.Append(r.ToString());
        }
        return sb.ToString();
    }

    public string Title => Kind switch { "command" => "명령 실행", "write" => "파일 쓰기", "read" => "파일 읽기", _ => "내용 검색" };

    /// <summary>For the phone's notification: answer buttons only when all of the request fits into it.</summary>
    public PromptDto Prompt()
    {
        var all = Text + (Kind == "command" ? "\n폴더: " + Folder : "") + (Detail != null ? "\n" + Detail : "") + (Reason != null ? "\n(" + Reason + ")" : "");
        var fits = all.Length <= MaxInNotification && all.Count(c => c == '\n') < MaxLinesInNotification;
        return new PromptDto
        {
            Id = Id, Question = fits ? "승인할까요?" : Title + ": 챗을 열어 전체 내용을 확인하세요",
            Options = [new() { Key = "1", Label = "승인" }, new() { Key = "2", Label = "거절" }],
            Permission = fits ? new PermissionDto { Tool = Title, Detail = all, Allow = 0, Deny = 1 } : null,
        };
    }
}

/// <summary>
/// The host's side of one <c>claude -p --input-format stream-json</c> run (DESIGN §16.2), the protocol the Agent SDK speaks:
/// a PreToolUse hook reports every tool call and gets allow / deny / ask by <see cref="ChatAccess"/>; "ask" (and anything
/// Claude Code itself wants confirmed) comes back as <c>can_use_tool</c> and waits for the user. The question is only sent once
/// the hook is confirmed, so no tool can run without it.
/// </summary>
internal sealed class ClaudeDialog
{
    private const string HookId = "pocketshell", InitId = "init";
    /// <summary>An absent updatedInput must be absent, not null.</summary>
    private static readonly JsonSerializerOptions Json = new() { DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull };
    private const long MaxBackupBytes = 200L << 20;

    private readonly string _prompt;
    private readonly string _folder;
    private readonly ChatRun _run;
    private readonly ChatAccess _access;
    private readonly string _backups;
    private readonly TimeSpan _wait;
    private readonly CancellationToken _ct;
    private readonly object _gate = new();
    private TextWriter? _in;
    /// <summary>Why the hook asked and the working folder, by tool call.</summary>
    private readonly Dictionary<string, (ChatDecision Decision, string Cwd)> _asked = new();
    /// <summary>Waiting requests: the CLI's request id → the approval's.</summary>
    private readonly Dictionary<string, string> _waiting = new();

    public ClaudeDialog(string prompt, string folder, ChatRun run, ChatAccess access, string backups, TimeSpan wait, CancellationToken ct)
    {
        (_prompt, _folder, _run, _access, _backups, _wait, _ct) = (prompt, folder, run, access, backups, wait, ct);
    }

    public void Start(TextWriter input)
    {
        lock (_gate) _in = input;
        Send(new
        {
            type = "control_request", request_id = InitId,
            request = new { subtype = "initialize", hooks = new { PreToolUse = new[] { new { matcher = (string?)null, hookCallbackIds = new[] { HookId }, timeout = 600 } } } },
        });
    }

    /// <summary>True when the line was part of the dialog and not of the answer.</summary>
    public bool Handle(string line)
    {
        if (!line.Contains("\"control_", StringComparison.Ordinal) && !line.Contains("\"result\"", StringComparison.Ordinal)) return false;
        if (ChatStreamParsers.Object(line) is not { } o) return false;
        switch (o.Str("type"))
        {
            case "result":
                Close(); // the answer is complete: the CLI ends
                return false;
            case "control_response":
                if (o.Obj("response") is not { } r || r.Str("request_id") != InitId) return true;
                if (r.Str("subtype") == "success") Send(new { type = "user", message = new { role = "user", content = _prompt }, parent_tool_use_id = (string?)null, session_id = "" });
                else
                {
                    _run.Apply(new ChatFailedEvent("Claude Code와 권한 확인을 시작하지 못했습니다: " + ChatStreamParsers.OneLine(r.Str("error"))));
                    Close();
                }
                return true;
            case "control_cancel_request":
                if (o.Str("request_id") is { } gone) Cancelled(gone);
                return true;
            case "control_request":
                if (o.Str("request_id") is { } id && o.Obj("request") is { } q) Request(id, q);
                return true;
            default:
                return false;
        }
    }

    private void Request(string id, JsonElement q)
    {
        switch (q.Str("subtype"))
        {
            case "hook_callback":
                Reply(id, Hook(q.Obj("input") ?? default));
                break;
            case "can_use_tool":
                Permission(id, q);
                break;
            default:
                Send(new { type = "control_response", response = new { subtype = "error", request_id = id, error = "not supported" } });
                break;
        }
    }

    private object Hook(JsonElement call)
    {
        ChatDecision d;
        var cwd = call.Str("cwd") is { Length: > 0 } at ? at : _folder;
        var (tool, input) = (call.Str("tool_name") ?? "", call.Obj("tool_input") ?? default);
        try { d = Prepared(_access.Decide(tool, input, cwd)); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or InvalidOperationException)
        {
            Log.Warn($"chat tool call not checked: {ex.Message}");
            d = new ChatDecision(ChatVerdict.Deny, "PocketShell could not check this call.");
        }
        if (d.Verdict == ChatVerdict.Ask && call.Str("tool_use_id") is { } use) lock (_gate) _asked[use] = (d, cwd);
        if (d.Verdict == ChatVerdict.Allow) _run.Apply(new ChatToolEvent(ClaudeStreamParser.Tool(tool, input, _folder)));
        return new
        {
            hookSpecificOutput = new
            {
                hookEventName = "PreToolUse",
                permissionDecision = d.Verdict switch { ChatVerdict.Allow => "allow", ChatVerdict.Ask => "ask", _ => "deny" },
                permissionDecisionReason = d.Reason ?? "",
                updatedInput = d.Input,
            },
        };
    }

    /// <summary>
    /// Before a file outside the chat folder is first changed by this answer, a copy goes to <see cref="_backups"/>. Without
    /// one (too large, unreadable) the change is asked about.
    /// </summary>
    private ChatDecision Prepared(ChatDecision d)
    {
        if (d.WritePath is not { } path || d.Verdict == ChatVerdict.Deny || ChatPaths.In(path, ChatPaths.Real(_folder) ?? _folder)) return d;
        if (!_run.NoteWritten(path) || !File.Exists(path)) return d;
        try
        {
            if (new FileInfo(path).Length > MaxBackupBytes) throw new IOException("too large");
            Directory.CreateDirectory(_backups);
            File.Copy(path, Path.Combine(_backups, $"{DateTime.Now:yyyyMMdd-HHmmss}-{Ids.NewHexId(4)}-{Path.GetFileName(path)}"));
            return d;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log.Warn($"no copy before a change by the AI: {ex.Message}");
            return d with { Verdict = ChatVerdict.Ask, Reason = d.Reason ?? "고치기 전 복사본을 만들지 못함" };
        }
    }

    private void Permission(string id, JsonElement q)
    {
        var tool = q.Str("tool_name") ?? "";
        var input = q.Obj("input") ?? default;
        (ChatDecision? Decision, string Cwd) asked;
        lock (_gate) asked = _asked.Remove(q.Str("tool_use_id") ?? "", out var a) ? a : (null, _folder);
        // Not asked for by the rules: Claude Code's own safety check on a call they allowed.
        var reason = asked.Decision?.Reason ?? (tool == "PowerShell" ? null : "Claude Code가 확인이 필요하다고 표시한 위치");
        var path = input.Str("file_path") ?? input.Str("path") ?? asked.Cwd;
        var (kind, text, detail) = tool switch
        {
            "PowerShell" => ("command", input.Str("command") ?? "", input.TryGetProperty("run_in_background", out var bg) && bg.ValueKind == JsonValueKind.True ? "(백그라운드 실행)" : null),
            "Write" => ("write", path, input.Str("content")),
            "Edit" => ("write", path, "바꾸기 전:\n" + input.Str("old_string") + "\n\n바꾼 뒤:\n" + input.Str("new_string")),
            "Read" => ("read", path, null),
            "Grep" => ("search", path, input.Str("pattern")),
            _ => ("", "", (string?)null),
        };
        if (kind.Length == 0) { Reply(id, new { behavior = "deny", message = "This tool is not available in this chat." }); return; }
        var approval = new ChatApproval(Ids.NewHexId(16), kind, ChatApproval.Visible(text), asked.Cwd, detail == null ? null : ChatApproval.Visible(detail), reason,
            DateTime.UtcNow.Add(_wait).ToString("yyyy-MM-ddTHH:mm:ssZ", CultureInfo.InvariantCulture));
        lock (_gate) _waiting[id] = approval.Id;
        _run.Ask(approval, answer =>
        {
            lock (_gate) _waiting.Remove(id);
            if (answer == ChatAnswer.Approved)
            {
                _run.Apply(new ChatToolEvent(ClaudeStreamParser.Tool(tool, input, _folder)));
                Reply(id, new { behavior = "allow", updatedInput = input }); // exactly what was shown
                return;
            }
            _run.Apply(new ChatToolEvent($"{approval.Title} {(answer == ChatAnswer.TimedOut ? "시간 초과로 거절됨" : "거절됨")}: {ChatStreamParsers.OneLine(approval.Text)}"));
            Reply(id, new
            {
                behavior = "deny",
                message = answer == ChatAnswer.TimedOut
                    ? "Not run: the user did not answer the approval request on the phone in time. Do not retry; say what was not done."
                    : "Not run: the user refused this on the phone. Do not try another way; say what was not done.",
            });
        });
        _ = ExpireAsync(approval.Id);
    }

    private async Task ExpireAsync(string approvalId)
    {
        try { await Task.Delay(_wait, _ct); }
        catch (OperationCanceledException) { return; }
        _run.Answer(approvalId, ChatAnswer.TimedOut);
    }

    /// <summary>The CLI no longer wants an answer.</summary>
    private void Cancelled(string requestId)
    {
        string? approval;
        lock (_gate) _waiting.TryGetValue(requestId, out approval);
        if (approval != null) _run.Answer(approval, ChatAnswer.Refused);
    }

    private void Reply(string id, object response) =>
        Send(new { type = "control_response", response = new { subtype = "success", request_id = id, response } });

    private void Send(object message)
    {
        lock (_gate)
        {
            if (_in == null) return;
            try
            {
                _in.Write(JsonSerializer.Serialize(message, Json) + "\n");
                _in.Flush();
            }
            catch (Exception ex) when (ex is IOException or ObjectDisposedException) { _in = null; } // ended; the exit code tells
        }
    }

    private void Close()
    {
        lock (_gate)
        {
            try { _in?.Close(); }
            catch (IOException) { /* ended already */ }
            _in = null;
        }
    }
}
