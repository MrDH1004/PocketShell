using System.Collections.Concurrent;
using System.Text;
using Pkshell.Core.Schedule;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.Chats;

/// <summary>One piece of a running answer: text being written, or a tool line.</summary>
public sealed record ChatPart(string Role, string Text);

/// <summary>What a run looks like right now (the phone's live view).</summary>
public sealed record ChatLive(long Rev, bool Running, IReadOnlyList<ChatPart> Parts, string? Status, string? Error);

/// <summary>
/// The answer being produced for one chat. Every change bumps <see cref="Rev"/> (unique across all runs) and wakes the
/// long polls waiting on it.
/// </summary>
public sealed class ChatRun
{
    private static long _revs;
    private readonly object _gate = new();
    private readonly List<(string Role, StringBuilder Text)> _parts = new();
    private TaskCompletionSource _changed = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private long _rev = Interlocked.Increment(ref _revs);
    private bool _running = true;
    private string? _status;
    private string? _error;

    internal CancellationTokenSource Cancel { get; } = new();
    internal Task Done { get; set; } = Task.CompletedTask;
    internal bool StopRequested { get; set; }

    public ChatLive Snapshot()
    {
        lock (_gate)
            return new ChatLive(_rev, _running, _parts.Select(p => new ChatPart(p.Role, p.Text.ToString())).ToList(), _status, _error);
    }

    /// <summary>Returns once <see cref="Rev"/> differs from <paramref name="since"/>, or after <paramref name="wait"/>.</summary>
    public async Task<ChatLive> WaitAsync(long since, TimeSpan wait, CancellationToken ct)
    {
        Task changed;
        lock (_gate)
        {
            if (_rev != since || !_running) return Snapshot();
            changed = _changed.Task;
        }
        try { await changed.WaitAsync(wait, ct); }
        catch (TimeoutException) { }
        return Snapshot();
    }

    internal void Apply(ChatEvent e)
    {
        lock (_gate)
        {
            switch (e)
            {
                case ChatTextStart:
                    if (_parts.Count == 0 || _parts[^1].Role != ChatRoles.Assistant || _parts[^1].Text.Length > 0)
                        _parts.Add((ChatRoles.Assistant, new StringBuilder()));
                    break;
                case ChatTextDelta d:
                    if (_parts.Count == 0 || _parts[^1].Role != ChatRoles.Assistant) _parts.Add((ChatRoles.Assistant, new StringBuilder()));
                    _parts[^1].Text.Append(d.Text);
                    break;
                case ChatTextBlock b:
                    if (_parts.Count > 0 && _parts[^1].Role == ChatRoles.Assistant && _parts[^1].Text.Length == 0) _parts[^1].Text.Append(b.Text);
                    else _parts.Add((ChatRoles.Assistant, new StringBuilder(b.Text)));
                    break;
                case ChatToolEvent t:
                    _parts.Add((ChatRoles.Tool, new StringBuilder(t.Line)));
                    break;
                case ChatFailedEvent f:
                    _error ??= f.Message;
                    break;
                default:
                    return;
            }
            ChangedLocked();
        }
    }

    internal void Finish(string? status, string? error)
    {
        lock (_gate)
        {
            _running = false;
            _status = status;
            _error = error;
            ChangedLocked();
        }
    }

    internal string? Error { get { lock (_gate) return _error; } }

    private void ChangedLocked()
    {
        _rev = Interlocked.Increment(ref _revs);
        var old = _changed;
        _changed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        old.TrySetResult();
    }
}

/// <summary>
/// Runs a chat's AI CLI for one question at a time (DESIGN §16): the question and the answer are saved in chat.json,
/// the answer streams through <see cref="ChatRun"/>, stop kills the process tree and keeps what was written.
/// The run does not depend on the phone: it finishes and saves even when nobody is watching.
/// </summary>
public sealed class ChatRunner
{
    public const int MaxTextChars = 20000;
    public const int MaxFiles = 10;
    private const int StderrKeep = 5;

    private readonly ChatStore _store;
    private readonly IProcessRunner _proc;
    private readonly Func<ChatRecord, string, string, IReadOnlyList<string>, ProcessSpec?> _specFor;
    private readonly CancellationToken _stopping;
    private readonly ConcurrentDictionary<string, ChatRun> _runs = new();

    /// <param name="specFor">(chat, folder, prompt, image paths) → the command; null when the CLI is not installed.</param>
    public ChatRunner(ChatStore store, IProcessRunner proc, Func<ChatRecord, string, string, IReadOnlyList<string>, ProcessSpec?> specFor,
        CancellationToken stopping = default)
    {
        _store = store;
        _proc = proc;
        _specFor = specFor;
        _stopping = stopping;
    }

    public ChatRun? Live(string id) => _runs.TryGetValue(id, out var r) ? r : null;

    public bool IsRunning(string id) => _runs.ContainsKey(id);

    /// <summary>
    /// Saves the question and starts the answer in the background. Returns the run, or an error text (no such chat,
    /// already answering, bad input) with the HTTP status to answer.
    /// </summary>
    public (ChatRun? Run, int Status, string? Error) Start(string id, string text, IReadOnlyList<string>? files)
    {
        text = text.Trim();
        files ??= [];
        var folder = _store.Folder(id);
        if (folder == null) return (null, 404, "챗이 없습니다");
        if (text.Length == 0 && files.Count == 0) return (null, 400, "보낼 내용이 없습니다");
        if (text.Length > MaxTextChars) return (null, 400, $"{MaxTextChars}자까지 보낼 수 있습니다");
        if (files.Count > MaxFiles) return (null, 400, $"파일은 {MaxFiles}개까지 첨부할 수 있습니다");
        var attached = new List<string>();
        foreach (var f in files)
        {
            var rel = AttachmentPath(folder, f);
            if (rel == null) return (null, 400, "챗 폴더 밖의 파일은 첨부할 수 없습니다: " + f);
            attached.Add(rel);
        }

        var run = new ChatRun();
        if (!_runs.TryAdd(id, run)) return (null, 409, "답변을 만드는 중입니다. 끝나거나 멈춘 뒤에 보내세요");
        ChatRecord? chat = null;
        try
        {
            var ok = _store.Update(id, c =>
            {
                if (c.Title.Length == 0) c.Title = ChatStore.TitleFrom(text.Length > 0 ? text : Path.GetFileName(attached[0]));
                c.Messages.Add(new ChatMessage
                {
                    Id = Ids.NewHexId(12), Role = ChatRoles.User, Text = text, Time = Ids.IsoNow(),
                    Files = attached.Count > 0 ? attached : null,
                });
                chat = c;
                return true;
            });
            if (!ok || chat == null)
            {
                _runs.TryRemove(id, out _);
                return (null, 404, "챗이 없습니다");
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _runs.TryRemove(id, out _);
            return (null, 500, "챗을 저장하지 못했습니다: " + ex.Message);
        }
        Log.Info($"chat {id}: question ({text.Length} chars, {attached.Count} files) to {chat.Engine}");
        run.Done = Task.Run(() => RunAsync(chat, folder, text, attached, run));
        return (run, 200, null);
    }

    /// <summary>Stops the answer in progress (kills the CLI); false when nothing runs.</summary>
    public bool Stop(string id)
    {
        if (!_runs.TryGetValue(id, out var run)) return false;
        run.StopRequested = true;
        run.Cancel.Cancel();
        return true;
    }

    /// <summary>Stops a run and waits for it to save (before deleting the chat).</summary>
    public async Task StopAndWaitAsync(string id, TimeSpan wait)
    {
        if (!_runs.TryGetValue(id, out var run)) return;
        Stop(id);
        try { await run.Done.WaitAsync(wait); }
        catch (TimeoutException) { Log.Warn($"chat {id}: run did not end within {wait.TotalSeconds:0}s"); }
    }

    /// <summary>A file the phone attached: inside the chat folder only; returned relative with '/' ("files/a.jpg").</summary>
    internal static string? AttachmentPath(string folder, string file)
    {
        if (string.IsNullOrWhiteSpace(file)) return null;
        string full;
        try { full = Path.GetFullPath(Path.IsPathRooted(file) ? file : Path.Combine(folder, file)); }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException) { return null; }
        var root = Path.GetFullPath(folder).TrimEnd('\\', '/') + Path.DirectorySeparatorChar;
        if (!full.StartsWith(root, StringComparison.OrdinalIgnoreCase) || !File.Exists(full)) return null;
        return full[root.Length..].Replace('\\', '/');
    }

    private static readonly HashSet<string> ImageExts = new(StringComparer.OrdinalIgnoreCase) { ".png", ".jpg", ".jpeg", ".gif", ".webp" };

    /// <summary>The prompt sent on stdin: the question, then the attached files by path (the AI opens them itself).</summary>
    internal static string Prompt(string text, IReadOnlyList<string> files)
    {
        if (files.Count == 0) return text;
        var sb = new StringBuilder(text);
        if (sb.Length > 0) sb.Append("\n\n");
        sb.Append("[첨부 파일 — 이 폴더 기준 경로, 필요하면 열어서 확인]\n");
        foreach (var f in files) sb.Append("- ").Append(f).Append('\n');
        return sb.ToString();
    }

    private async Task RunAsync(ChatRecord chat, string folder, string text, List<string> files, ChatRun run)
    {
        string? status = null;
        string? error = null;
        var model = ChatModels.Effective(chat);
        try
        {
            var images = files.Where(f => ImageExts.Contains(Path.GetExtension(f))).Select(f => Path.Combine(folder, f.Replace('/', '\\'))).ToList();
            var spec = Directory.Exists(folder) ? _specFor(chat, folder, Prompt(text, files), images) : null;
            if (spec == null)
            {
                status = ChatStatuses.Error;
                error = Directory.Exists(folder) ? $"PC에서 {chat.Engine} CLI를 찾을 수 없습니다" : "챗 폴더가 없습니다";
            }
            else
            {
                using var both = CancellationTokenSource.CreateLinkedTokenSource(_stopping, run.Cancel.Token);
                var sink = new LineSink(ChatStreamParsers.For(chat.Engine, folder), run, sid => SaveSession(chat.Id, sid));
                try
                {
                    var exit = await _proc.RunAsync(spec, sink, both.Token);
                    sink.FlushPending();
                    if (run.Error is { } failed) { status = ChatStatuses.Error; error = failed; }
                    else if (exit != 0)
                    {
                        status = ChatStatuses.Error;
                        error = $"{chat.Engine} 종료 코드 {exit}" + (sink.Stderr.Count > 0 ? ": " + string.Join(" / ", sink.Stderr) : "");
                    }
                }
                catch (OperationCanceledException)
                {
                    sink.FlushPending();
                    status = run.StopRequested ? ChatStatuses.Stopped : ChatStatuses.Error;
                    error = run.StopRequested ? null : "PC 서버가 멈춰 답변을 중단했습니다";
                }
                catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException or IOException)
                {
                    status = ChatStatuses.Error;
                    error = "실행하지 못했습니다: " + ex.Message;
                }
            }
        }
        finally
        {
            try { SaveAnswer(chat.Id, run, status, error, model); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                Log.Error($"chat {chat.Id}: answer could not be saved: {ex.Message}");
            }
            run.Finish(status, error);
            _runs.TryRemove(chat.Id, out _);
            Log.Info($"chat {chat.Id}: answer {status ?? "done"}{(error != null ? " (" + ChatStreamParsers.OneLine(error, 200) + ")" : "")}");
        }
    }

    private void SaveSession(string id, string sessionId)
    {
        try { _store.Update(id, c => { if (c.SessionId == sessionId) return false; c.SessionId = sessionId; return true; }, touch: false); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"chat {id}: session id not saved: {ex.Message}"); }
    }

    /// <summary>The run's parts become messages; the last answer carries the stopped / error mark.</summary>
    private void SaveAnswer(string id, ChatRun run, string? status, string? error, string? model)
    {
        var parts = run.Snapshot().Parts.Where(p => p.Text.Trim().Length > 0).ToList();
        _store.Update(id, c =>
        {
            var now = Ids.IsoNow();
            ChatMessage? lastAnswer = null;
            foreach (var p in parts)
            {
                var m = new ChatMessage { Id = Ids.NewHexId(12), Role = p.Role, Text = p.Role == ChatRoles.Assistant ? p.Text.Trim() : p.Text, Time = now };
                if (p.Role == ChatRoles.Assistant) m.Model = model;
                c.Messages.Add(m);
                if (p.Role == ChatRoles.Assistant) lastAnswer = m;
            }
            if (status != null)
            {
                if (status == ChatStatuses.Error || lastAnswer == null || !ReferenceEquals(c.Messages[^1], lastAnswer))
                {
                    lastAnswer = new ChatMessage { Id = Ids.NewHexId(12), Role = ChatRoles.Assistant, Text = error ?? "", Time = now, Model = model };
                    c.Messages.Add(lastAnswer);
                }
                lastAnswer.Status = status;
            }
            return true;
        });
    }

    /// <summary>
    /// The command for a chat's engine (DESIGN §16). Prompt on stdin, cwd = the chat folder, no permission prompt can
    /// ever wait (headless):
    /// <para>Claude: <c>--restricted</c> confines the file tools to the chat folder and drops the command tools;
    /// <c>--tools</c> offers only file tools and web search / fetch, <c>--permission-mode dontAsk</c> +
    /// <c>--permission-prompts none</c> deny anything not pre-approved, <c>--strict-mcp-config</c> loads no MCP server.</para>
    /// <para>Codex: <c>-s workspace-write</c> (commands run in Codex's sandbox: writes only in the chat folder, no network
    /// for commands), <c>approval_policy=never</c> (never asks; refused actions fail).</para>
    /// </summary>
    public static ProcessSpec? EngineSpec(ChatRecord chat, string folder, string prompt, IReadOnlyList<string> images)
    {
        string? Find(string name) => ShellLauncher.FindOnPath(name + ".exe") ?? ShellLauncher.FindOnPath(name + ".cmd");
        if (chat.Engine == ChatEngines.Claude)
        {
            if (Find("claude") is not { } exe) return null;
            return new ProcessSpec(exe, ClaudeArgs(chat.SessionId, ChatModels.Effective(chat)), folder, prompt);
        }
        if (chat.Engine == ChatEngines.Codex)
        {
            if (Find("codex") is not { } exe) return null;
            return new ProcessSpec(exe, CodexArgs(chat.SessionId, ChatModels.Effective(chat), images), folder, prompt);
        }
        return null;
    }

    public const string ClaudeTools = "Read,Write,Edit,Glob,Grep,WebSearch,WebFetch";

    /// <param name="model">An allowlisted id (<see cref="ChatModels"/>); null = the CLI default.</param>
    public static List<string> ClaudeArgs(string? sessionId, string? model)
    {
        var a = new List<string>
        {
            "-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
            "--restricted", "--strict-mcp-config",
            "--tools", ClaudeTools, "--allowedTools", ClaudeTools,
            "--permission-mode", "dontAsk", "--permission-prompts", "none",
        };
        if (!string.IsNullOrEmpty(model)) { a.Add("--model"); a.Add(model); }
        if (!string.IsNullOrEmpty(sessionId)) { a.Add("--resume"); a.Add(sessionId); }
        return a;
    }

    /// <param name="model">An allowlisted Codex model id; null = Codex's own default (config.toml).</param>
    public static List<string> CodexArgs(string? sessionId, string? model, IReadOnlyList<string> images)
    {
        var a = new List<string> { "exec", "--json", "--skip-git-repo-check", "-s", "workspace-write", "-c", "approval_policy=never" };
        if (!string.IsNullOrEmpty(model)) { a.Add("-m"); a.Add(model); }
        if (!string.IsNullOrEmpty(sessionId)) { a.Add("resume"); a.Add(sessionId); }
        foreach (var img in images) { a.Add("-i"); a.Add(img); }
        a.Add("-"); // the prompt from stdin
        return a;
    }

    /// <summary>The command typed into a terminal session in the chat folder to go on with the same conversation.</summary>
    public static string TerminalCommand(ChatRecord chat)
    {
        var codex = chat.Engine == ChatEngines.Codex;
        var model = ChatModels.Effective(chat); // allowlisted ids only: safe to type into a shell
        var modelArg = model == null ? "" : (codex ? " -m " : " --model ") + model;
        if (string.IsNullOrEmpty(chat.SessionId) || !IsSafeId(chat.SessionId)) return (codex ? "codex" : "claude") + modelArg;
        return codex ? $"codex resume {chat.SessionId}{modelArg}" : $"claude --resume {chat.SessionId}{modelArg}";
    }

    /// <summary>A CLI conversation id typed into a shell: letters, digits and '-' only (UUIDs).</summary>
    private static bool IsSafeId(string id) => id.Length <= 80 && id.All(ch => char.IsAsciiLetterOrDigit(ch) || ch == '-');

    /// <summary>Process output line by line into the parser and the run; non-JSON lines (stderr) kept for errors.</summary>
    private sealed class LineSink : TextWriter
    {
        private readonly IChatStreamParser _parser;
        private readonly ChatRun _run;
        private readonly Action<string> _onSession;
        private readonly StringBuilder _pending = new();
        private readonly object _gate = new();
        public List<string> Stderr { get; } = new();

        public LineSink(IChatStreamParser parser, ChatRun run, Action<string> onSession)
        {
            _parser = parser;
            _run = run;
            _onSession = onSession;
        }

        public override Encoding Encoding => Encoding.UTF8;

        public override void Write(char value)
        {
            lock (_gate)
            {
                if (value == '\n') { var s = _pending.ToString(); _pending.Clear(); LineLocked(s); }
                else if (value != '\r') _pending.Append(value);
            }
        }

        public override void WriteLine(string? value)
        {
            lock (_gate)
            {
                if (_pending.Length > 0) { value = _pending + (value ?? ""); _pending.Clear(); }
                LineLocked(value ?? "");
            }
        }

        /// <summary>A last line without a newline (the process ended).</summary>
        public void FlushPending()
        {
            lock (_gate)
            {
                if (_pending.Length == 0) return;
                var s = _pending.ToString();
                _pending.Clear();
                LineLocked(s);
            }
        }

        private void LineLocked(string line)
        {
            var events = _parser.Parse(line);
            if (events.Count == 0)
            {
                var t = line.Trim();
                if (t.Length > 0 && t[0] != '{')
                {
                    Stderr.Add(ChatStreamParsers.OneLine(t, 200));
                    if (Stderr.Count > StderrKeep) Stderr.RemoveAt(0);
                }
                return;
            }
            foreach (var e in events)
            {
                if (e is ChatSessionEvent s) _onSession(s.Id);
                else _run.Apply(e);
            }
        }
    }
}
