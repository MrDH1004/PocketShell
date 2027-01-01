using System.Text;
using System.Text.Json;
using Pkshell.Core.Pty;
using Pkshell.Core.Util;

namespace Pkshell.Core.Sessions;

/// <summary>A ConPTY-backed session (running) or its persisted remains (history).</summary>
public sealed class HostSession : IDisposable
{
    private readonly SessionDto _meta;          // guarded by Hub.SyncRoot
    private readonly List<ClientDto> _clients = new();
    private readonly OscCwdParser _cwdParser = new();
    private readonly ScrollbackFile _scrollback;
    private IPty? _pty;
    private int? _exitCode;
    private volatile bool _dirty;
    private readonly ActivityTracker _activity = new();   // guarded by Hub.SyncRoot
    /// <summary>What the output leaves on screen, for reading what the agent shows when it stops (AI sessions only).</summary>
    private VtScreen? _screen;
    private int _screenPrint;

    public string Id { get; }
    public string Dir { get; }
    public OutputHub Hub { get; }
    public event Action<HostSession>? Exited;

    public bool IsRunning { get { lock (Hub.SyncRoot) return _meta.State == "running"; } }
    /// <summary>Admin terminal: the phone that opened it; else null. Never changes.</summary>
    public string? AdminDevice { get; }
    public int? ShellPid => _pty?.Pid;
    /// <summary>The shell runs in a holder process and keeps running through a host update (see <see cref="Detach"/>).</summary>
    public bool SurvivesHost => _pty?.SurvivesHost == true && IsRunning;

    private HostSession(string dir, SessionDto meta)
    {
        Dir = dir;
        Id = meta.Id;
        AdminDevice = meta.AdminDevice;
        _meta = meta;
        _scrollback = new ScrollbackFile(meta.AdminDevice != null ? null : Path.Combine(dir, "output.vt"));
        Hub = new OutputHub(_scrollback);
    }

    public static string MetaPath(string dir) => Path.Combine(dir, "meta.json");

    /// <summary>
    /// Loads a persisted session from disk. A session a previous host left running whose holder still answers is
    /// reattached (running); anything else becomes history (any non-exited state is converted to exited).
    /// </summary>
    public static HostSession? LoadHistory(string dir, IPtyLauncher? launcher = null)
    {
        var metaPath = MetaPath(dir);
        if (!File.Exists(metaPath)) return null;
        SessionDto? meta;
        try { meta = JsonSerializer.Deserialize<SessionDto>(File.ReadAllText(metaPath, Encoding.UTF8), Json.Options); }
        catch (JsonException ex) { Log.Warn($"skip session {dir}: bad meta.json ({ex.Message})"); return null; }
        if (meta == null || string.IsNullOrEmpty(meta.Id)) return null;
        if (meta.AdminDevice != null)
        {
            // Ended with the host that had it; what it printed is not kept.
            try { Directory.Delete(dir, true); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"failed to delete {dir}: {ex.Message}"); }
            return null;
        }
        if (meta.State == "running" && launcher != null && Reattach(dir, meta, launcher) is { } live) return live;
        HolderPtyLauncher.TryDelete(PtySpec.PathIn(dir));
        meta.State = "exited";
        meta.Kind = "history";
        meta.Clients = new();
        meta.Pid = null;
        var s = new HostSession(dir, meta);
        s.SaveMeta();
        return s;
    }

    private static HostSession? Reattach(string dir, SessionDto meta, IPtyLauncher launcher)
    {
        meta.Kind = "host";
        meta.Clients = new();
        meta.Pid = null;
        var s = new HostSession(dir, meta);
        // What the screen showed before the handoff: the end of the output, so the AI state reads right at once.
        var tail = s._scrollback.ReadAll();
        s._screen = new VtScreen(meta.Cols, meta.Rows);
        if (tail.Length > 0) s._screen.Feed(tail.AsSpan(Math.Max(0, tail.Length - 65536)).ToArray());
        s._screenPrint = s._screen.Fingerprint();
        var pty = launcher.Reattach(dir, s.OnOutput, s.OnExit);
        if (pty == null)
        {
            s.Dispose();
            return null;
        }
        s._pty = pty;
        Log.Info($"session {meta.Id} reattached: shell pid {pty.Pid} kept running through the host restart");
        return s;
    }

    /// <summary>Creates and starts a new ConPTY session.</summary>
    public static HostSession Start(string sessionsRoot, ShellLaunch launch, string title, int cols, int rows, string? resumedFrom, byte[]? initialOutput,
        IPtyLauncher? launcher = null, Admin.AdminRequest? admin = null)
    {
        var id = Ids.NewHexId(12);
        var dir = Path.Combine(sessionsRoot, id);
        Directory.CreateDirectory(dir);
        var now = Ids.IsoNow();
        var meta = new SessionDto
        {
            Id = id, Kind = "host", Title = title, Shell = launch.Shell, Cwd = launch.WorkingDirectory,
            State = "running", CreatedAt = now, LastActivity = now, Cols = cols, Rows = rows,
            ResumedFrom = resumedFrom, AdminDevice = admin?.Device, AdminSid = admin?.Nonce,
        };
        var s = new HostSession(dir, meta);
        if (initialOutput is { Length: > 0 }) s._scrollback.Append(initialOutput);
        s.SaveMeta();
        try
        {
            s._pty = (launcher ?? InProcessPtyLauncher.Instance).Start(dir, launch.CommandLine, launch.WorkingDirectory, launch.Env, cols, rows, s.OnOutput, s.OnExit);
        }
        catch
        {
            s.Dispose();
            try { Directory.Delete(dir, true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
            throw;
        }
        Log.Info($"session {id} started: shell={launch.Shell} pid={s._pty.Pid} cwd={launch.WorkingDirectory} size={cols}x{rows} cmd={launch.CommandLine}");
        return s;
    }

    private void OnOutput(byte[] chunk)
    {
        lock (Hub.SyncRoot)
        {
            Hub.Publish(chunk);
            _meta.LastActivity = Ids.IsoNow();
            // The pseudoconsole repaints everything after a resize, so a screen of the new size starts empty.
            if (_screen == null || _screen.Cols != _meta.Cols || _screen.Rows != _meta.Rows) _screen = new VtScreen(_meta.Cols, _meta.Rows);
            _screen.Feed(chunk);
            // Only output that changes the text on screen is activity: a CLI that blinks its window title while it
            // waits (Codex: "[ ! ] Action Required") writes all the time and shows the same screen.
            int print = _screen.Fingerprint();
            if (print != _screenPrint)
            {
                _screenPrint = print;
                _activity.Change(DateTime.UtcNow);
            }
            var cwd = _cwdParser.Feed(chunk);
            if (cwd != null && cwd != _meta.Cwd) _meta.Cwd = cwd;
            _dirty = true;
        }
    }

    private void OnExit(int code)
    {
        lock (Hub.SyncRoot)
        {
            _exitCode = code;
            _meta.State = "exited";
            _meta.Kind = "history";
            _meta.Pid = null;
            _meta.LastActivity = Ids.IsoNow();
            _clients.Clear();
            _meta.Clients = new();
            Hub.PublishText(ControlMessages.Exit(code));
        }
        SaveMeta();
        HolderPtyLauncher.TryDelete(PtySpec.PathIn(Dir));
        Log.Info($"session {Id} exited with code {code}");
        _pty?.Dispose();
        try { Exited?.Invoke(this); }
        catch (Exception ex) { Log.Error($"session {Id} exit handler failed: {ex}"); }
    }

    public SessionDto Snapshot()
    {
        lock (Hub.SyncRoot)
        {
            var dto = _meta.Clone();
            dto.Kind = dto.State == "running" ? "host" : "history";
            if (dto.State == "running" && dto.Agent != null) dto.WithAgentState(_activity);
            dto.Clients = _clients.Select(c => new ClientDto { Id = c.Id, Type = c.Type, Cols = c.Cols, Rows = c.Rows }).ToList();
            return dto;
        }
    }

    public sealed record Attachment(SessionDto Hello, byte[] Replay, Subscriber Subscriber, ClientDto Client, int? ExitCode);

    /// <summary>Atomically registers the client, recomputes PTY size, snapshots scrollback and subscribes to live output.</summary>
    public Attachment Attach(string clientType, int cols, int rows)
    {
        lock (Hub.SyncRoot)
        {
            var client = new ClientDto { Id = Ids.NewHexId(8), Type = clientType, Cols = cols, Rows = rows };
            bool running = _meta.State == "running";
            if (running)
            {
                _clients.Add(client);
                // A phone opening the session is the window in use: the PTY takes its size at once, so a session last
                // typed in on the PC (its wide tab active) is redrawn for the phone instead of showing PC-width rows.
                if (clientType == SizePolicy.PhoneClient && cols > 0 && rows > 0) _active = client;
                ApplySizePolicyLocked();
                ArmStartLocked();
            }
            var (replay, sub) = Hub.Subscribe();
            var hello = Snapshot();
            // Size notice for the new client follows replay-end (queued behind nothing: queue is fresh).
            if (_exitCode is int code) sub.Enqueue(OutMessage.Text(ControlMessages.Exit(code)));
            return new Attachment(hello, replay, sub, client, _exitCode);
        }
    }

    public void Detach(Attachment a)
    {
        lock (Hub.SyncRoot)
        {
            Hub.Unsubscribe(a.Subscriber);
            bool removed = _clients.Remove(a.Client);
            if (ReferenceEquals(_active, a.Client)) _active = null;
            if (removed && _meta.State == "running") ApplySizePolicyLocked();
        }
    }

    public void ResizeClient(ClientDto client, int cols, int rows)
    {
        lock (Hub.SyncRoot)
        {
            client.Cols = cols;
            client.Rows = rows;
            if (_meta.State == "running" && _clients.Contains(client))
            {
                ApplySizePolicyLocked();
                ArmStartLocked();
            }
        }
    }

    public (int Cols, int Rows) CurrentSize { get { lock (Hub.SyncRoot) return (_meta.Cols, _meta.Rows); } }

    /// <summary>The attached window that typed last; the PTY follows its size (SizePolicy.ComputePreferred).</summary>
    private ClientDto? _active;

    /// <summary>Input from an attached window: that window becomes the one the size follows.</summary>
    public void WriteInputFrom(ClientDto client, ReadOnlySpan<byte> data)
    {
        lock (Hub.SyncRoot)
        {
            // A terminal answering the program's queries (or reporting focus) is not someone typing in it.
            if (!ReferenceEquals(_active, client) && _clients.Contains(client) && !TerminalReports.IsOnlyReports(data))
            {
                _active = client;
                if (_meta.State == "running") ApplySizePolicyLocked();
            }
        }
        WriteInput(data);
    }

    private void ApplySizePolicyLocked()
    {
        var active = _active != null && _clients.Contains(_active) ? (_active.Cols, _active.Rows) : ((int, int)?)null;
        var (c, r) = SizePolicy.ComputePreferred(active, _clients.Select(x => (x.Type, x.Cols, x.Rows)).ToList(), (_meta.Cols, _meta.Rows));
        if (c == _meta.Cols && r == _meta.Rows) return;
        _meta.Cols = c;
        _meta.Rows = r;
        _dirty = true;
        _pty?.Resize(c, r);
        Hub.PublishText(ControlMessages.Size(c, r));
    }

    public bool HasClientOfType(string type)
    {
        lock (Hub.SyncRoot) return _clients.Any(c => c.Type == type);
    }

    /// <summary>Quiet time after the last attach or resize before a deferred start command is typed.</summary>
    public static TimeSpan StartSettle { get; set; } = TimeSpan.FromMilliseconds(700);
    /// <summary>The deferred start command is typed at the latest this long after it was asked for.</summary>
    public static TimeSpan StartDeadline { get; set; } = TimeSpan.FromSeconds(4);

    private byte[]? _pendingStart;
    private DateTime _startBy;
    private Timer? _startTimer;

    /// <summary>
    /// Types <paramref name="data"/> (an AI CLI start command) once the window size is settled: a client attached and
    /// no attach or resize for <see cref="StartSettle"/>, or at <see cref="StartDeadline"/>. A full-screen CLI started
    /// at the default 120 columns and resized right after (phone 63, PC tab 48) draws its input box and indentation
    /// for the old width.
    /// </summary>
    public void WriteWhenSized(byte[] data)
    {
        lock (Hub.SyncRoot)
        {
            _pendingStart = data;
            _startBy = DateTime.UtcNow + StartDeadline;
            ArmStartLocked();
        }
    }

    private void ArmStartLocked()
    {
        if (_pendingStart == null) return;
        var left = _startBy - DateTime.UtcNow;
        var wait = _clients.Count == 0 ? left : (StartSettle < left ? StartSettle : left);
        if (wait < TimeSpan.Zero) wait = TimeSpan.Zero;
        _startTimer?.Dispose();
        _startTimer = new Timer(_ => FlushStart(), null, wait, Timeout.InfiniteTimeSpan);
    }

    private void FlushStart()
    {
        byte[]? data;
        lock (Hub.SyncRoot)
        {
            data = _pendingStart;
            _pendingStart = null;
            _startTimer?.Dispose();
            _startTimer = null;
        }
        if (data != null) WriteInput(data);
    }

    /// <summary>Admin terminal: a frame sealed by its phone, passed on as it is (<see cref="Admin.AdminInput"/>).</summary>
    public void WriteSealed(byte[] frame)
    {
        var pty = _pty;
        if (pty == null || AdminDevice == null || !IsRunning) return;
        pty.Write(frame);
        lock (Hub.SyncRoot) { _meta.LastActivity = Ids.IsoNow(); _dirty = true; }
    }

    public void WriteInput(ReadOnlySpan<byte> data)
    {
        var pty = _pty;
        if (pty == null || AdminDevice != null || !IsRunning) return; // admin: only its phone types (the broker would refuse this too)
        pty.Write(EscapeKey.ForConPty(data));
        lock (Hub.SyncRoot) { _meta.LastActivity = Ids.IsoNow(); _dirty = true; _activity.Input(DateTime.UtcNow); }
    }

    public void Kill() => _pty?.Kill();

    /// <summary>The screen as plain text rows, as the host reads it for the agent state (DESIGN §14).</summary>
    public string ScreenText()
    {
        lock (Hub.SyncRoot) return _screen?.Text() ?? "";
    }

    /// <summary>Claims the prompt the agent waits on for an answer (<see cref="ActivityTracker.ClaimAnswer"/>), reading the screen now.</summary>
    public PromptOptionDto? ClaimPromptAnswer(string promptId, int option, out PromptAnswerRefusal refusal)
    {
        lock (Hub.SyncRoot)
        {
            refusal = PromptAnswerRefusal.NotWaiting;
            if (_meta.State != "running" || _meta.Agent == null) return null;
            return _activity.ClaimAnswer(promptId, option, _screen?.Text() ?? "", DateTime.UtcNow, out refusal);
        }
    }

    /// <summary>
    /// Re-evaluates what the AI CLI in this session is doing. Returns the snapshot when it just stopped (the moment to
    /// notify), else null.
    /// </summary>
    public SessionDto? EvaluateAgent(DateTime now)
    {
        lock (Hub.SyncRoot)
        {
            if (_meta.State != "running" || _meta.Agent == null)
            {
                _activity.Reset(now);
                return null;
            }
            if (!_activity.Evaluate(now, () => _screen?.Text() ?? "")) return null;
            return _meta.Clone().WithAgentState(_activity);
        }
    }

    /// <summary>Remembers the AI CLI running in this session (resume continues it). Returns true when it changed.</summary>
    public bool NoteAgent(string? agent)
    {
        lock (Hub.SyncRoot)
        {
            if (_meta.Agent == agent) return false;
            _meta.Agent = agent;
            _dirty = true;
            return true;
        }
    }

    public byte[] ReadScrollback()
    {
        lock (Hub.SyncRoot) return _scrollback.ReadAll();
    }

    public void FlushMetaIfDirty()
    {
        if (_dirty) SaveMeta();
    }

    public void SaveMeta()
    {
        string json;
        lock (Hub.SyncRoot)
        {
            _dirty = false;
            var dto = _meta.Clone();
            dto.Clients = new();
            json = JsonSerializer.Serialize(dto, Json.Indented);
        }
        try { AtomicFile.WriteAllText(MetaPath(Dir), json); }
        catch (IOException ex) { Log.Error($"session {Id}: failed to write meta.json: {ex.Message}"); }
        catch (UnauthorizedAccessException ex) { Log.Error($"session {Id}: failed to write meta.json: {ex.Message}"); }
    }

    /// <summary>
    /// Update handoff: lets go of the holder (the shell keeps running), saves meta.json as still running and closes the
    /// session's files, so the next host reattaches it. Attached windows are disconnected and reconnect to that host.
    /// </summary>
    public void Detach()
    {
        lock (Hub.SyncRoot)
        {
            _clients.Clear();
            _startTimer?.Dispose();
            _startTimer = null;
        }
        if (_pty is RemotePty remote) remote.Detach();
        SaveMeta();
        Hub.CompleteAll();
        lock (Hub.SyncRoot) _scrollback.Dispose();
    }

    public void Dispose()
    {
        Hub.CompleteAll();
        _pty?.Dispose();
        lock (Hub.SyncRoot) _scrollback.Dispose();
    }
}
