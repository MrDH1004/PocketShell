using System.Collections.Concurrent;
using System.Text;
using Pkshell.Core.Pty;
using Pkshell.Core.Util;

namespace Pkshell.Core.Sessions;

public sealed class SessionManager : IDisposable
{
    public const int MaxHistory = 200;
    public const int DefaultCols = 120;
    public const int DefaultRows = 30;

    private readonly ConcurrentDictionary<string, HostSession> _sessions = new(StringComparer.Ordinal);
    private readonly string _root;
    private readonly Timer _flushTimer;
    private readonly object _historyGate = new();
    private readonly IPtyLauncher _launcher;

    /// <param name="launcher">How shells are started; default in this process (they end with it).</param>
    public SessionManager(string home, IPtyLauncher? launcher = null)
    {
        _launcher = launcher ?? InProcessPtyLauncher.Instance;
        _root = PkshellPaths.SessionsDir(home);
        Directory.CreateDirectory(_root);
        LoadHistory();
        _flushTimer = new Timer(_ => FlushAll(), null, TimeSpan.FromSeconds(5), TimeSpan.FromSeconds(5));
    }

    private void LoadHistory()
    {
        foreach (var dir in Directory.EnumerateDirectories(_root))
        {
            var s = HostSession.LoadHistory(dir, _launcher);
            if (s == null) continue;
            if (s.IsRunning) s.Exited += OnSessionExited;
            _sessions[s.Id] = s;
        }
        EnforceHistoryCap();
        int live = _sessions.Values.Count(s => s.IsRunning);
        Log.Info($"loaded {_sessions.Count - live} history session(s) and reattached {live} running from {_root}");
    }

    public IEnumerable<HostSession> All => _sessions.Values;

    public HostSession? Get(string id) => _sessions.TryGetValue(id, out var s) ? s : null;

    /// <summary>Running sessions an update would end: those whose shell runs in this process (not in a holder).</summary>
    public int BlockingUpdate => _sessions.Values.Count(s => s.IsRunning && !s.SurvivesHost);

    public IReadOnlyCollection<int> RunningShellPids =>
        _sessions.Values.Where(s => s.IsRunning).Select(s => s.ShellPid).OfType<int>().ToList();

    public HostSession Create(CreateSessionRequest req) => Create(req, null, null);

    private HostSession Create(CreateSessionRequest req, string? resumedFrom, byte[]? initialOutput)
    {
        return Start(ShellLauncher.Resolve(req.Shell, req.Cwd), req, resumedFrom, initialOutput);
    }

    /// <summary>A PowerShell session that runs the .bat / .cmd <paramref name="file"/> (<see cref="BatchRun"/>) in its folder.</summary>
    public HostSession RunBatch(string file, int? cols, int? rows)
    {
        file = BatchRun.Check(file);
        return Start(BatchRun.Launch(file), new CreateSessionRequest { Title = Path.GetFileName(file), Cols = cols, Rows = rows }, null, null);
    }

    /// <summary>A session in <paramref name="cwd"/> that runs <paramref name="command"/> once (<see cref="CommandRun"/>) and stays at its prompt.</summary>
    public HostSession RunCommand(string? command, string? shell, string? cwd, int? cols, int? rows)
    {
        command = CommandRun.Check(command);
        var (launch, typed) = CommandRun.Launch(shell, command, cwd);
        var title = command.ReplaceLineEndings(" ").Trim();
        var s = Start(launch, new CreateSessionRequest { Title = title.Length <= 60 ? title : title[..59] + "…", Cols = cols, Rows = rows }, null, null);
        if (typed != null) s.WriteInput(System.Text.Encoding.UTF8.GetBytes(typed));
        return s;
    }

    /// <summary>
    /// An admin terminal (DESIGN §20): the shell runs in the elevated broker, which checks <paramref name="signed"/>.
    /// Throws <see cref="Admin.AdminRefusedException"/>. It leaves no history and ends with this host.
    /// </summary>
    public (HostSession Session, Admin.AdminAnswer Answer) CreateAdmin(Admin.AdminClient client, Admin.AdminRequest signed, string? title, int cols, int rows)
    {
        cols = cols > 0 ? SizePolicy.Clamp(cols) : DefaultCols;
        rows = rows > 0 ? SizePolicy.Clamp(rows) : DefaultRows;
        var launcher = new Admin.AdminPtyLauncher(client, signed);
        var launch = new ShellLaunch(signed.Shell, "(admin broker)", signed.Cwd.Length > 0 ? signed.Cwd : ShellLauncher.UserHome, new());
        var s = HostSession.Start(_root, launch, string.IsNullOrWhiteSpace(title) ? signed.Shell : title.Trim(), cols, rows, null, null, launcher, signed);
        launcher.BadInput = () => s.Hub.PublishText(ControlMessages.InputRefused);
        s.Exited += OnSessionExited;
        _sessions[s.Id] = s;
        if (!s.IsRunning) OnSessionExited(s); // ended before anyone listened
        return (s, launcher.Answer!);
    }

    private HostSession Start(ShellLaunch launch, CreateSessionRequest req, string? resumedFrom, byte[]? initialOutput)
    {
        int cols = req.Cols is > 0 ? SizePolicy.Clamp(req.Cols.Value) : DefaultCols;
        int rows = req.Rows is > 0 ? SizePolicy.Clamp(req.Rows.Value) : DefaultRows;
        var title = string.IsNullOrWhiteSpace(req.Title) ? launch.Shell : req.Title!;
        var s = HostSession.Start(_root, launch, title, cols, rows, resumedFrom, initialOutput, _launcher);
        s.Exited += OnSessionExited;
        _sessions[s.Id] = s;
        return s;
    }

    private void OnSessionExited(HostSession s)
    {
        if (s.AdminDevice != null && !_disposed) DeleteHistory(s); // what an administrator saw stays nowhere
        EnforceHistoryCap();
    }

    /// <summary>history → new host session with the same shell/cwd/title; old output replayed first.</summary>
    public HostSession Resume(string historyId)
    {
        var old = Get(historyId) ?? throw new KeyNotFoundException(historyId);
        if (old.IsRunning) throw new InvalidOperationException("session is running; only history sessions can be resumed");
        var meta = old.Snapshot();
        var prev = old.ReadScrollback();
        var marker = Encoding.UTF8.GetBytes($"\r\n\x1b[0m\x1b[2m── resumed {Ids.IsoNow()} ──\x1b[0m\r\n");
        var initial = new byte[prev.Length + marker.Length];
        Buffer.BlockCopy(prev, 0, initial, 0, prev.Length);
        Buffer.BlockCopy(marker, 0, initial, prev.Length, marker.Length);
        var s = Create(new CreateSessionRequest { Shell = meta.Shell, Cwd = meta.Cwd, Title = meta.Title, Cols = meta.Cols, Rows = meta.Rows }, historyId, initial);
        DeleteHistory(old);
        // Ended by a host update/restart while an AI CLI ran: continue that conversation (not a fresh one).
        var cmd = External.RecentExternals.ResumeCommand(meta.Agent);
        if (cmd != null)
        {
            s.WriteInput(Encoding.UTF8.GetBytes(cmd + "\r"));
            // Kept until a check sees the CLI gone: ending this session before the 20 s check still resumes it again.
            s.NoteAgent(meta.Agent);
            Log.Info($"session {s.Id}: resumed from {historyId} with `{cmd}`");
        }
        return s;
    }

    /// <summary>
    /// Deletes a session completely: a running one is terminated first, then its history (output, meta) is removed,
    /// so it does not come back under 최근. Returns false if not found.
    /// </summary>
    public bool Delete(string id)
    {
        var s = Get(id);
        if (s == null) return false;
        if (s.IsRunning && !Terminate(s)) Log.Warn($"session {id}: still running 5 s after terminate; history removed anyway");
        DeleteHistory(s);
        return true;
    }

    /// <summary>
    /// Ends a running session's shell and keeps what it printed: it moves to 최근 and can be reopened there.
    /// Returns null if not found, false if it was not running (or did not exit within 5 s).
    /// </summary>
    public bool? End(string id)
    {
        var s = Get(id);
        if (s == null) return null;
        if (!s.IsRunning) return false;
        NoteAgents(new List<HostSession> { s }); // the 20 s check may not have run yet
        return Terminate(s);
    }

    /// <summary>Kills the shell and waits up to 5 s for it to be gone.</summary>
    private static bool Terminate(HostSession s)
    {
        s.Kill();
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (s.IsRunning && DateTime.UtcNow < deadline) Thread.Sleep(50);
        return !s.IsRunning;
    }

    /// <summary>
    /// Records, for every running session, the AI CLI (claude/codex) running in it now, so a session that ends
    /// without the user quitting it (host update/restart, crash) continues that conversation on resume. Called
    /// periodically and on shutdown.
    /// </summary>
    public void NoteRunningAgents() => NoteAgents(_sessions.Values.Where(s => s.IsRunning).ToList());

    private void DeleteHistory(HostSession s)
    {
        _sessions.TryRemove(s.Id, out _);
        s.Dispose();
        try { Directory.Delete(s.Dir, true); }
        catch (IOException ex) { Log.Warn($"failed to delete {s.Dir}: {ex.Message}"); }
        catch (UnauthorizedAccessException ex) { Log.Warn($"failed to delete {s.Dir}: {ex.Message}"); }
    }

    private void EnforceHistoryCap()
    {
        lock (_historyGate)
        {
            var history = _sessions.Values.Where(s => !s.IsRunning)
                .Select(s => (s, last: s.Snapshot().LastActivity))
                .OrderByDescending(x => x.last, StringComparer.Ordinal)
                .ToList();
            foreach (var (s, _) in history.Skip(MaxHistory))
            {
                Log.Info($"history cap: removing {s.Id}");
                DeleteHistory(s);
            }
        }
    }

    private void FlushAll()
    {
        foreach (var s in _sessions.Values)
        {
            try { s.FlushMetaIfDirty(); }
            catch (Exception ex) { Log.Error($"meta flush {s.Id} failed: {ex.Message}"); }
        }
    }

    private static void NoteAgents(List<HostSession> running)
    {
        running = running.Where(s => s.AdminDevice == null).ToList();
        if (running.Count == 0) return;
        var procs = External.ExternalConsoles.SnapshotProcesses(); // empty (logged) if the snapshot fails
        if (procs.Count == 0) return; // keep what is known rather than clearing every agent
        foreach (var s in running)
        {
            if (s.ShellPid is not int pid) continue;
            var agent = External.ExternalConsoles.AgentUnder(pid, procs);
            // Called every 20 s for running sessions: log only when the agent changes, not on every pass.
            if (s.NoteAgent(agent)) Log.Info(agent != null
                ? $"session {s.Id}: {agent} is running; resume will continue it"
                : $"session {s.Id}: AI CLI no longer running");
        }
    }

    private bool _disposed;

    /// <summary>
    /// Update handoff: sessions held by a holder process are let go and keep running (the next host reattaches them);
    /// shells running in this process are terminated as in <see cref="Dispose"/>. Closes every session's files.
    /// </summary>
    public void Detach()
    {
        if (_disposed) return;
        _disposed = true;
        _flushTimer.Dispose();
        var running = _sessions.Values.Where(s => s.IsRunning).ToList();
        NoteAgents(running);
        var held = running.Where(s => s.SurvivesHost).ToList();
        var local = running.Except(held).ToList();
        foreach (var s in held) s.Detach();
        foreach (var s in local) s.Kill();
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (local.Any(s => s.IsRunning) && DateTime.UtcNow < deadline) Thread.Sleep(50);
        FlushAll();
        foreach (var s in _sessions.Values.Except(held)) s.Dispose();
        if (held.Count > 0) Log.Info($"update: {held.Count} session(s) keep running in their holder for the next host");
    }

    /// <summary>Terminates running shells (they become history) and closes every session's files (output.vt), so another
    /// process — e.g. the new host after a self-update handoff — can open the sessions directory.</summary>
    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _flushTimer.Dispose();
        // Terminate running shells so they become history entries with a clean meta.json. The AI CLI each one was
        // running (claude/codex) is recorded first, so reopening it later continues that conversation.
        var running = _sessions.Values.Where(s => s.IsRunning).ToList();
        NoteAgents(running);
        foreach (var s in running) s.Kill();
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (running.Any(s => s.IsRunning) && DateTime.UtcNow < deadline) Thread.Sleep(50);
        FlushAll();
        foreach (var s in _sessions.Values) s.Dispose();
    }
}
