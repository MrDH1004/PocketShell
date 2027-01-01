using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using Pkshell.Core.Native;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.External;

public sealed record ProcEntry(int Pid, int ParentPid, string Exe);

/// <summary>Enumerates external (not host-owned) shell consoles and bridges them through helper processes.</summary>
public sealed class ExternalConsoles : IDisposable
{
    private static readonly HashSet<string> ShellExes = new(StringComparer.OrdinalIgnoreCase) { "cmd.exe", "powershell.exe", "pwsh.exe" };

    private readonly string _helperExe;
    private readonly ConcurrentDictionary<int, ExternalBridge> _bridges = new();
    /// <summary>Per console pid; outlives bridges so a phone reopening a console gets the earlier lines.</summary>
    private readonly ConcurrentDictionary<int, ConsoleScrollback> _scrollbacks = new();
    private readonly ConsoleActivity _activity = new();
    private readonly object _cacheGate = new();
    private DateTime _cacheTime = DateTime.MinValue;
    private List<SessionDto> _cache = new();

    /// <summary>Where scrollbacks are kept across host restarts (null = memory only).</summary>
    private readonly string? _scrollbackDir;
    private readonly Timer? _saveTimer;

    public ExternalConsoles(string helperExe, string? scrollbackDir = null)
    {
        _helperExe = helperExe;
        _scrollbackDir = scrollbackDir;
        if (scrollbackDir != null) _saveTimer = new Timer(_ => SaveScrollbacks(), null, TimeSpan.FromSeconds(10), TimeSpan.FromSeconds(10));
    }

    private void SaveScrollbacks()
    {
        foreach (var sb in _scrollbacks.Values) sb.Save();
    }

    /// <summary>File for console <paramref name="pid"/> started at <paramref name="started"/> (pid alone can be reused).</summary>
    public static string ScrollbackFile(string dir, int pid, string started)
    {
        var key = new string(started.Where(char.IsAsciiLetterOrDigit).ToArray());
        return Path.Combine(dir, $"{pid}-{key}.log");
    }

    private ConsoleScrollback NewScrollback(int pid, SessionDto info) =>
        _scrollbackDir == null || string.IsNullOrEmpty(info.CreatedAt)
            ? new ConsoleScrollback()
            : new ConsoleScrollback(ScrollbackFile(_scrollbackDir, pid, info.CreatedAt));

    private bool _prunedFiles;

    /// <summary>Deletes saved scrollbacks of consoles that no longer exist (pid gone or reused by another process).</summary>
    private void PruneScrollbackFiles(List<SessionDto> list)
    {
        if (_scrollbackDir == null || !Directory.Exists(_scrollbackDir)) return;
        var keep = list.Where(s => s.Pid != null && !string.IsNullOrEmpty(s.CreatedAt))
            .Select(s => ScrollbackFile(_scrollbackDir, s.Pid!.Value, s.CreatedAt))
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        try
        {
            foreach (var f in Directory.EnumerateFiles(_scrollbackDir))
                if (!keep.Contains(f)) File.Delete(f);
        }
        catch (IOException ex) { Log.Warn($"scrollback prune: {ex.Message}"); }
        catch (UnauthorizedAccessException ex) { Log.Warn($"scrollback prune: {ex.Message}"); }
    }

    /// <summary>Tab names per Windows Terminal window handle (set by the server; reading WT's UI needs UI Automation).</summary>
    public Func<IReadOnlyDictionary<long, IReadOnlyList<string>>>? TabNames { get; set; }

    /// <summary>PKSHELL_EXTERNAL_ALL=1 lists every top-level shell console (used by QA, whose test console has no launcher parent).</summary>
    public static readonly bool IncludeAll = Pkshell.Core.Util.EnvVars.Get("EXTERNAL_ALL") == "1";

    /// <summary>PKSHELL_EXTERNAL=0: the PC's own console windows are neither listed nor attached to (test hosts next to the installed one).</summary>
    public static bool Disabled => Pkshell.Core.Util.EnvVars.Get("EXTERNAL") == "0";

    private static List<Candidate> Candidates() =>
        Disabled ? [] : FindCandidates(SnapshotProcesses(), Environment.ProcessId, IncludeAll);

    public static List<ProcEntry> SnapshotProcesses()
    {
        var list = new List<ProcEntry>();
        IntPtr snap = Win32.CreateToolhelp32Snapshot(Win32.TH32CS_SNAPPROCESS, 0);
        if (snap == IntPtr.Zero || snap == new IntPtr(-1))
        {
            Log.Error(Win32.LastError("CreateToolhelp32Snapshot").Message);
            return list;
        }
        try
        {
            var pe = new Win32.PROCESSENTRY32W { dwSize = (uint)Marshal.SizeOf<Win32.PROCESSENTRY32W>() };
            if (!Win32.Process32First(snap, ref pe)) return list;
            do list.Add(new ProcEntry((int)pe.th32ProcessID, (int)pe.th32ParentProcessID, pe.szExeFile));
            while (Win32.Process32Next(snap, ref pe));
        }
        finally { Win32.CloseHandle(snap); }
        return list;
    }

    /// <summary>Parents that mean "a person opened this terminal": terminal apps, Explorer/Run, IDE terminals.</summary>
    private static readonly HashSet<string> TerminalLaunchers = new(StringComparer.OrdinalIgnoreCase)
    {
        "WindowsTerminal.exe", "OpenConsole.exe", "explorer.exe", "Code.exe", "Cursor.exe",
        "idea64.exe", "rider64.exe", "pycharm64.exe", "wezterm-gui.exe", "alacritty.exe", "Tabby.exe",
    };

    /// <summary>AI coding CLIs shown with a tag; a shell running one is listed whatever started it.</summary>
    private static readonly Dictionary<string, string> AgentExes = new(StringComparer.OrdinalIgnoreCase)
    {
        ["claude.exe"] = "claude",
        ["codex.exe"] = "gpt",
    };

    /// <summary>
    /// AI CLIs that run as a Node script (node.exe), told apart by the script path in the command line.
    /// Claude Code installed with npm starts the same way (npm's codex starts codex.exe). Qwen Code: npm's qwen.cmd runs `node …\node_modules\@qwen-code\qwen-code\cli-entry.js`.
    /// </summary>
    private static readonly (string Marker, string Agent)[] NodeAgents = { ("@qwen-code", "qwen"), (@"@anthropic-ai\claude-code\", "claude") };

    /// <summary>Command line of a process, or null (no access / gone). Replaceable for tests.</summary>
    public static Func<int, string?> CommandLineOf { get; set; } = ReadCommandLine;

    private static string? AgentOf(ProcEntry p)
    {
        if (AgentExes.TryGetValue(p.Exe, out var agent)) return agent;
        if (!p.Exe.Equals("node.exe", StringComparison.OrdinalIgnoreCase)) return null;
        var cmd = CommandLineOf(p.Pid);
        if (cmd == null) return null;
        foreach (var (marker, a) in NodeAgents)
            if (cmd.Replace('/', '\\').Contains(marker, StringComparison.OrdinalIgnoreCase)) return a;
        return null;
    }

    private static string? ReadCommandLine(int pid)
    {
        IntPtr h = Win32.OpenProcess(Win32.PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (h == IntPtr.Zero) return null;
        try
        {
            var buf = new byte[4096];
            for (int attempt = 0; attempt < 2; attempt++)
            {
                int status = Win32.NtQueryInformationProcessBuffer(h, Win32.ProcessCommandLineInformation, buf, buf.Length, out int needed);
                if (status == 0)
                {
                    int len = BinaryPrimitives.ReadUInt16LittleEndian(buf); // UNICODE_STRING.Length (bytes)
                    int off = IntPtr.Size == 8 ? 16 : 8;                     // text follows the struct
                    return len > 0 && off + len <= buf.Length ? Encoding.Unicode.GetString(buf, off, len) : null;
                }
                if (needed <= buf.Length) return null;
                buf = new byte[needed];
            }
            return null;
        }
        finally { Win32.CloseHandle(h); }
    }

    public sealed record Candidate(ProcEntry Proc, string? Agent);

    /// <summary>
    /// Top-level shells (parent is not a shell), not descended from this process (host sessions, helpers), not self.
    /// Unless <paramref name="includeAll"/>, only shells a person opened (parent is a terminal launcher) or that run an
    /// AI CLI are kept — this drops background shells spawned by tools (MCP servers, agents' tool shells, native hosts).
    /// </summary>
    public static List<Candidate> FindCandidates(IReadOnlyList<ProcEntry> procs, int selfPid, bool includeAll = false)
    {
        var byPid = new Dictionary<int, ProcEntry>();
        var children = new Dictionary<int, List<ProcEntry>>();
        foreach (var p in procs)
        {
            byPid[p.Pid] = p;
            if (!children.TryGetValue(p.ParentPid, out var l)) children[p.ParentPid] = l = new();
            l.Add(p);
        }
        var result = new List<Candidate>();
        foreach (var p in procs)
        {
            if (!ShellExes.Contains(p.Exe) || p.Pid == selfPid) continue;
            byPid.TryGetValue(p.ParentPid, out var parent);
            if (parent != null && ShellExes.Contains(parent.Exe)) continue;
            if (IsDescendantOf(p, selfPid, byPid)) continue;
            // A host session's shell held by `psh pty-hold` (after an update its holder is not under this process).
            if (parent != null && (string.Equals(parent.Exe, Brand.CliExe, StringComparison.OrdinalIgnoreCase)
                || string.Equals(parent.Exe, Brand.HelperExe, StringComparison.OrdinalIgnoreCase))) continue;
            var agent = FindAgent(p.Pid, children);
            bool launchedByPerson = parent != null && TerminalLaunchers.Contains(parent.Exe);
            if (includeAll || launchedByPerson || agent != null) result.Add(new Candidate(p, agent));
        }
        return result;
    }

    /// <summary>AI CLI ("claude" | "gpt" | "qwen") running under <paramref name="pid"/> in <paramref name="procs"/>, else null.</summary>
    public static string? AgentUnder(int pid, IReadOnlyList<ProcEntry> procs) => AgentProcessUnder(pid, procs)?.Agent;

    /// <summary>The AI CLI process running under <paramref name="pid"/> (nearest first) and its agent name, else null.</summary>
    public static (ProcEntry Proc, string Agent)? AgentProcessUnder(int pid, IReadOnlyList<ProcEntry> procs)
    {
        var children = new Dictionary<int, List<ProcEntry>>();
        foreach (var p in procs)
        {
            if (!children.TryGetValue(p.ParentPid, out var l)) children[p.ParentPid] = l = new();
            l.Add(p);
        }
        return FindAgentProcess(pid, children);
    }

    /// <summary>First AI CLI found among the descendants of <paramref name="pid"/> (breadth-first).</summary>
    private static string? FindAgent(int pid, Dictionary<int, List<ProcEntry>> children) => FindAgentProcess(pid, children)?.Agent;

    private static (ProcEntry Proc, string Agent)? FindAgentProcess(int pid, Dictionary<int, List<ProcEntry>> children)
    {
        var queue = new Queue<int>();
        var seen = new HashSet<int> { pid };
        queue.Enqueue(pid);
        while (queue.Count > 0)
        {
            if (!children.TryGetValue(queue.Dequeue(), out var kids)) continue;
            foreach (var k in kids)
            {
                if (AgentOf(k) is { } agent) return (k, agent);
                if (seen.Add(k.Pid)) queue.Enqueue(k.Pid);
            }
        }
        return null;
    }

    private static bool IsDescendantOf(ProcEntry p, int ancestor, Dictionary<int, ProcEntry> byPid)
    {
        var seen = new HashSet<int>();
        int cur = p.ParentPid;
        while (cur != 0 && seen.Add(cur))
        {
            if (cur == ancestor) return true;
            if (!byPid.TryGetValue(cur, out var e)) return false;
            cur = e.ParentPid;
        }
        return false;
    }

    public static string ShellKind(string exe) => exe.ToLowerInvariant() switch
    {
        "cmd.exe" => "cmd",
        "pwsh.exe" => "pwsh",
        "powershell.exe" => "powershell",
        _ => Path.GetFileNameWithoutExtension(exe),
    };

    private Dictionary<int, string> TabTitlesFor(List<ConsoleInfo> infos)
    {
        var source = TabNames;
        if (source == null || !infos.Any(i => i.OwnerWindow != 0)) return new Dictionary<int, string>();
        return TerminalTabTitles.Assign(infos, source());
    }

    /// <summary>
    /// Light snapshot for <see cref="RecentExternals"/>: candidate consoles with folder, shell and AI CLI only. No
    /// console-info helper and no bridges, so it is cheap to poll; titles are empty. CreatedAt = process start time
    /// (identifies the window for RecentExternals, as in <see cref="List"/>).
    /// </summary>
    public static List<SessionDto> Peek()
    {
        var candidates = Candidates();
        return candidates.Select(c => new SessionDto
        {
            Id = "ext-" + c.Proc.Pid,
            Kind = "external",
            Shell = ShellKind(c.Proc.Exe),
            Cwd = ProcessCwd.TryGet(c.Proc.Pid) ?? "",
            CreatedAt = TryStartTime(c.Proc.Pid) ?? "",
            Pid = c.Proc.Pid,
            Agent = c.Agent,
        }).ToList();
    }

    /// <summary>External sessions (kind=external, id=ext-pid). Cached for 2 seconds.</summary>
    public List<SessionDto> List()
    {
        lock (_cacheGate)
        {
            if (DateTime.UtcNow - _cacheTime < TimeSpan.FromSeconds(2)) return _cache.Select(s => WithClients(s.Clone())).ToList();
        }
        var candidates = Candidates();
        var infos = candidates.Count == 0 ? new List<ConsoleInfo>() : QueryConsoleInfo(candidates.Select(c => c.Proc.Pid));
        var now = Ids.IsoNow();
        var tabTitles = TabTitlesFor(infos);
        var list = new List<SessionDto>();
        foreach (var info in infos)
        {
            var cand = candidates.FirstOrDefault(c => c.Proc.Pid == info.Pid);
            if (cand == null) continue;
            var proc = cand.Proc;
            var title = tabTitles.TryGetValue(info.Pid, out var tab) && !string.IsNullOrWhiteSpace(tab) ? tab : info.Title;
            var cwd = ProcessCwd.TryGet(info.Pid) ?? "";
            var started = TryStartTime(info.Pid) ?? "";
            var screen = _scrollbacks.TryGetValue(info.Pid, out var sb) ? sb.LastChange : null;
            list.Add(new SessionDto
            {
                Id = "ext-" + info.Pid,
                Kind = "external",
                Title = title,
                Shell = ShellKind(proc.Exe),
                Cwd = cwd,
                State = "running",
                CreatedAt = started, // also the RecentExternals key: must be stable
                LastActivity = _activity.Observe(info.Pid, title + "\n" + cwd, started, screen, now),
                Cols = info.Cols,
                Rows = info.Rows,
                Pid = info.Pid,
                Agent = cand.Agent,
                AiSeen = cand.Agent != null || RecentExternals.IsAiTitle(info.Title) || RecentExternals.IsAiTitle(title),
            });
        }
        lock (_cacheGate)
        {
            _cache = list;
            _cacheTime = DateTime.UtcNow;
        }
        _activity.Prune(list.Where(s => s.Pid != null).Select(s => s.Pid!.Value).ToHashSet());
        WatchAgents(list);
        return list.Select(s => WithClients(s.Clone())).ToList();
    }

    /// <summary>
    /// Consoles running Claude/GPT are read even with no client attached so their scrollback (ConsoleScrollback) is
    /// complete when a phone opens them; scrollbacks of consoles that are gone are dropped.
    /// </summary>
    private void WatchAgents(List<SessionDto> list)
    {
        var alive = list.Where(s => s.Pid != null).Select(s => s.Pid!.Value).ToHashSet();
        foreach (var pid in _scrollbacks.Keys)
            if (!alive.Contains(pid) && _scrollbacks.TryRemove(pid, out var gone)) gone.DeleteFile();
        if (!_prunedFiles && list.Count > 0)
        {
            _prunedFiles = true; // once per host run: files of consoles closed while the host was down
            PruneScrollbackFiles(list);
        }
        foreach (var s in list)
        {
            if (s.Agent == null || s.Pid is not int pid) continue;
            _bridges.GetOrAdd(pid, p => NewBridge(p, s)).Watch();
        }
    }

    private ExternalBridge NewBridge(int pid, SessionDto info) =>
        new(_helperExe, pid, info, _scrollbacks.GetOrAdd(pid, p => NewScrollback(p, info)), () => _bridges.TryRemove(pid, out _));

    public SessionDto? Get(int pid)
    {
        var s = List().FirstOrDefault(x => x.Pid == pid);
        if (s != null) return s;
        // Not in cache yet (e.g. just started): query directly.
        lock (_cacheGate) _cacheTime = DateTime.MinValue;
        return List().FirstOrDefault(x => x.Pid == pid);
    }

    private SessionDto WithClients(SessionDto s)
    {
        if (s.Pid is int pid && _bridges.TryGetValue(pid, out var b))
        {
            s.Clients = b.Clients();
            if (s.Agent != null) b.WithAgentState(s);
        }
        return s;
    }

    /// <summary>
    /// Starts watching AI consoles opened since the last listing, so their state is tracked with no phone polling.
    /// Cheap unless there is a new one (then one full <see cref="List"/>).
    /// </summary>
    public void WatchNewAgents()
    {
        var candidates = Candidates();
        List<SessionDto> known;
        lock (_cacheGate) known = _cache;
        // A window already open on a phone has a bridge before its AI starts: the last listing decides, not the bridge.
        if (candidates.Any(c => c.Agent != null && (!_bridges.ContainsKey(c.Proc.Pid) || known.FirstOrDefault(s => s.Pid == c.Proc.Pid)?.Agent == null)))
        {
            lock (_cacheGate) _cacheTime = DateTime.MinValue;
            List();
        }
    }

    /// <summary>Sends input to a console that is already being read (watched or open on a phone). False if it is not.</summary>
    public bool TryWriteInput(int pid, ReadOnlySpan<byte> data)
    {
        if (!_bridges.TryGetValue(pid, out var b)) return false;
        b.WriteInput(data);
        return true;
    }

    /// <summary>Claims the prompt a watched AI console waits on for an answer; null (NotWaiting) when it is not being read.</summary>
    public PromptOptionDto? ClaimPromptAnswer(int pid, string promptId, int option, out PromptAnswerRefusal refusal)
    {
        refusal = PromptAnswerRefusal.NotWaiting;
        return _bridges.TryGetValue(pid, out var b) ? b.ClaimPromptAnswer(promptId, option, out refusal) : null;
    }

    /// <summary>The window of a console that is being read, as plain text rows; null when it is not.</summary>
    public string? ScreenText(int pid) => _bridges.TryGetValue(pid, out var b) ? b.ScreenText() : null;

    /// <summary>Agent state of every watched AI console (for the per-PC summary).</summary>
    public List<string?> AgentStates()
    {
        var list = new List<string?>();
        List<SessionDto> cache;
        lock (_cacheGate) cache = _cache;
        // Not a plain window that is only being looked at.
        foreach (var (pid, bridge) in _bridges)
            if ((cache.FirstOrDefault(s => s.Pid == pid) ?? bridge.Info).Agent != null) list.Add(bridge.WithAgentState(new SessionDto()).AgentState);
        return list;
    }

    /// <summary>PKSHELL_IGNORE_LOCAL_INPUT=1: track AI consoles even while this PC's keyboard / mouse is in use (QA).</summary>
    private static bool IgnoreLocalInput => EnvVars.Get("IGNORE_LOCAL_INPUT") == "1";

    /// <summary>True when the person at this PC is typing in a terminal right now (so console changes are their echo).</summary>
    public static bool LocalTerminalInput()
    {
        if (IgnoreLocalInput) return false;
        var exe = Win32.ForegroundExeIfInputWithin(ActivityTracker.EchoWindow);
        if (exe == null || exe.Equals("explorer.exe", StringComparison.OrdinalIgnoreCase)) return false;
        return TerminalLaunchers.Contains(exe) || exe.Equals("conhost.exe", StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>
    /// Re-evaluates every watched AI console (call about once a second). Returns the consoles whose agent just stopped,
    /// as snapshots with state and prompt: the moment to notify.
    /// </summary>
    public List<SessionDto> EvaluateAgents(DateTime now)
    {
        var stopped = new List<SessionDto>();
        if (_bridges.IsEmpty) return stopped;
        bool typing = LocalTerminalInput();
        List<SessionDto> cache;
        lock (_cacheGate) cache = _cache;
        foreach (var (pid, bridge) in _bridges)
        {
            if (typing) bridge.NoteLocalInput(now);
            if (!bridge.EvaluateAgent(now)) continue;
            var info = cache.FirstOrDefault(s => s.Pid == pid) ?? bridge.Info;
            if (info.Agent == null) continue;
            stopped.Add(bridge.WithAgentState(info.Clone()));
        }
        return stopped;
    }

    private static string? TryStartTime(int pid)
    {
        try
        {
            using var p = Process.GetProcessById(pid);
            return Ids.IsoUtc(new DateTimeOffset(p.StartTime.ToUniversalTime(), TimeSpan.Zero));
        }
        catch (ArgumentException) { return null; }
        catch (InvalidOperationException) { return null; }
        catch (System.ComponentModel.Win32Exception) { return null; }
    }

    private List<ConsoleInfo> QueryConsoleInfo(IEnumerable<int> pids)
    {
        var psi = new ProcessStartInfo(_helperExe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
        };
        psi.ArgumentList.Add("console-info");
        foreach (var pid in pids) psi.ArgumentList.Add(pid.ToString(System.Globalization.CultureInfo.InvariantCulture));
        try
        {
            using var p = Process.Start(psi) ?? throw new InvalidOperationException("console-info helper failed to start");
            var stderrTask = p.StandardError.ReadToEndAsync();
            var stdoutTask = p.StandardOutput.ReadToEndAsync();
            if (!p.WaitForExit(10000))
            {
                Log.Warn("console-info helper timed out");
                try { p.Kill(); } catch (InvalidOperationException) { }
                return new();
            }
            var json = stdoutTask.GetAwaiter().GetResult();
            var err = stderrTask.GetAwaiter().GetResult();
            if (p.ExitCode != 0) Log.Warn($"console-info exit {p.ExitCode}: {err.Trim()}");
            return JsonSerializer.Deserialize<List<ConsoleInfo>>(json, Json.Options) ?? new();
        }
        catch (Exception ex) when (ex is JsonException or System.ComponentModel.Win32Exception or InvalidOperationException)
        {
            Log.Error($"console-info failed: {ex.Message}");
            return new();
        }
    }

    public ExternalBridge Bridge(int pid, SessionDto info)
    {
        while (true)
        {
            var b = _bridges.GetOrAdd(pid, p => NewBridge(p, info));
            if (b.TryAcquire()) return b;
            _bridges.TryRemove(new KeyValuePair<int, ExternalBridge>(pid, b)); // stopping; create a fresh one
        }
    }

    public void Dispose()
    {
        _saveTimer?.Dispose();
        foreach (var b in _bridges.Values) b.Stop();
        SaveScrollbacks();
    }
}

/// <summary>One `pkshell console-reader &lt;pid&gt;` helper shared by all WS clients of ext-&lt;pid&gt;.</summary>
public sealed class ExternalBridge
{
    private readonly string _helperExe;
    private readonly int _pid;
    private readonly Action _onStopped;
    private readonly OutputHub _hub = new(null);
    private readonly List<ClientDto> _clients = new();
    private readonly object _inputLock = new();
    private Process? _proc;
    private byte[]? _lastFrame;
    private (int Cols, int Rows)? _size;
    private int? _exitCode;
    private int _refs;
    private bool _stopped;
    /// <summary>Keep reading with no client (agent consoles, for the scrollback); stops only when the helper exits.</summary>
    private bool _keepAlive;
    private readonly ConsoleScrollback _scrollback;
    private readonly ActivityTracker _activity = new();   // guarded by _hub.SyncRoot

    public SessionDto Info { get; }

    /// <summary>The console's own keyboard (not ours) was used just now: screen changes are the echo of typing.</summary>
    public void NoteLocalInput(DateTime now)
    {
        lock (_hub.SyncRoot) _activity.Input(now);
    }

    public SessionDto WithAgentState(SessionDto dto)
    {
        lock (_hub.SyncRoot) return dto.WithAgentState(_activity);
    }

    public string ScreenText() => _scrollback.WindowText();

    public PromptOptionDto? ClaimPromptAnswer(string promptId, int option, out PromptAnswerRefusal refusal)
    {
        lock (_hub.SyncRoot)
        {
            refusal = PromptAnswerRefusal.NotWaiting;
            if (_exitCode != null) return null;
            return _activity.ClaimAnswer(promptId, option, _scrollback.WindowText(), DateTime.UtcNow, out refusal);
        }
    }

    /// <summary>True when the agent in this console just stopped (the moment to notify).</summary>
    public bool EvaluateAgent(DateTime now)
    {
        lock (_hub.SyncRoot) return _exitCode == null && _activity.Evaluate(now, _scrollback.WindowText);
    }

    public ExternalBridge(string helperExe, int pid, SessionDto info, ConsoleScrollback scrollback, Action onStopped)
    {
        _helperExe = helperExe;
        _pid = pid;
        Info = info;
        _scrollback = scrollback;
        _onStopped = onStopped;
    }

    /// <summary>Starts reading without a client and keeps the helper running after the last client leaves.</summary>
    internal void Watch()
    {
        lock (_hub.SyncRoot)
        {
            if (_stopped || _keepAlive) return;
            _keepAlive = true;
            if (_proc == null && _exitCode == null) StartHelper();
        }
    }

    internal bool TryAcquire()
    {
        lock (_hub.SyncRoot)
        {
            if (_stopped) return false;
            _refs++;
            if (_proc == null && _exitCode == null) StartHelper();
            return true;
        }
    }

    private void StartHelper()
    {
        var psi = new ProcessStartInfo(_helperExe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardInput = true,
            RedirectStandardError = true,
        };
        psi.ArgumentList.Add("console-reader");
        psi.ArgumentList.Add(_pid.ToString(System.Globalization.CultureInfo.InvariantCulture));
        try
        {
            _proc = Process.Start(psi) ?? throw new InvalidOperationException("console-reader failed to start");
        }
        catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException)
        {
            Log.Error($"ext-{_pid}: {ex.Message}");
            _exitCode = -1;
            _hub.PublishText(ControlMessages.Exit(-1));
            return;
        }
        Log.Info($"ext-{_pid}: console-reader helper pid={_proc.Id}");
        var proc = _proc;
        _ = Task.Run(async () =>
        {
            string err = await proc.StandardError.ReadToEndAsync();
            if (err.Length > 0) Log.Warn($"ext-{_pid} helper stderr: {err.Trim()}");
        });
        Task.Factory.StartNew(() => ReadLoop(proc), TaskCreationOptions.LongRunning);
    }

    private void ReadLoop(Process proc)
    {
        var stream = proc.StandardOutput.BaseStream;
        var lenBuf = new byte[4];
        try
        {
            while (ReadExact(stream, lenBuf))
            {
                int len = BinaryPrimitives.ReadInt32LittleEndian(lenBuf);
                if (len < 0 || len > 16 << 20) { Log.Error($"ext-{_pid}: bad frame length {len}"); break; }
                var payload = new byte[len];
                if (!ReadExact(stream, payload)) break;
                if (!ReaderFrame.TryDecode(payload, out int cols, out int rows, out var frame))
                {
                    Log.Error($"ext-{_pid}: bad frame header ({len} bytes)");
                    break;
                }
                var changedBefore = _scrollback.LastChange;
                _scrollback.Accept(frame);
                bool changed = !ReferenceEquals(changedBefore, _scrollback.LastChange);
                lock (_hub.SyncRoot)
                {
                    if (changed) _activity.Change(DateTime.UtcNow);
                    // Clients render at the console's size (their own size cannot resize it): announce changes before the frame.
                    if (_size != (cols, rows))
                    {
                        _size = (cols, rows);
                        _hub.PublishText(ControlMessages.Size(cols, rows));
                    }
                    _lastFrame = frame;
                    _hub.Publish(frame);
                }
            }
        }
        catch (IOException ex) { Log.Info($"ext-{_pid}: helper stream closed: {ex.Message}"); }
        int code = -1;
        try { proc.WaitForExit(3000); if (proc.HasExited) code = proc.ExitCode; }
        catch (InvalidOperationException) { }
        bool unused;
        lock (_hub.SyncRoot)
        {
            _exitCode = code;
            _hub.PublishText(ControlMessages.Exit(code));
            unused = _refs <= 0;
        }
        Log.Info($"ext-{_pid}: helper exited with code {code}");
        if (unused) Stop(); // a watched console went away: drop the bridge so a later attach starts fresh
    }

    /// <param name="Size">Console window size of <paramref name="Replay"/>; null until the first frame arrives.</param>
    /// <param name="History">Lines that scrolled off the window so far (oldest first), sent before the replay.</param>
    public sealed record Attachment(byte[] Replay, (int Cols, int Rows)? Size, List<string> History, Subscriber Subscriber, ClientDto Client);

    public Attachment Attach(string clientType, int cols, int rows)
    {
        lock (_hub.SyncRoot)
        {
            var client = new ClientDto { Id = Ids.NewHexId(8), Type = clientType, Cols = cols, Rows = rows };
            _clients.Add(client);
            var (_, sub) = _hub.Subscribe();
            if (_exitCode is int code) sub.Enqueue(OutMessage.Text(ControlMessages.Exit(code)));
            return new Attachment(_lastFrame ?? Array.Empty<byte>(), _size, _scrollback.Snapshot(), sub, client);
        }
    }

    public List<ClientDto> Clients()
    {
        lock (_hub.SyncRoot) return _clients.Select(c => new ClientDto { Id = c.Id, Type = c.Type, Cols = c.Cols, Rows = c.Rows }).ToList();
    }

    public void Detach(Attachment a)
    {
        bool stop;
        lock (_hub.SyncRoot)
        {
            _hub.Unsubscribe(a.Subscriber);
            _clients.Remove(a.Client);
            _refs--;
            stop = _refs <= 0 && (!_keepAlive || _exitCode != null);
        }
        if (stop) Stop();
    }

    public void WriteInput(ReadOnlySpan<byte> data)
    {
        var p = _proc;
        if (p == null || data.Length == 0) return;
        lock (_hub.SyncRoot) _activity.Input(DateTime.UtcNow);
        var len = new byte[4];
        BinaryPrimitives.WriteInt32LittleEndian(len, data.Length);
        try
        {
            lock (_inputLock)
            {
                var s = p.StandardInput.BaseStream;
                s.Write(len);
                s.Write(data);
                s.Flush();
            }
        }
        catch (IOException ex) { Log.Warn($"ext-{_pid}: input write failed: {ex.Message}"); }
        catch (InvalidOperationException) { }
    }

    public void Stop()
    {
        Process? p;
        lock (_hub.SyncRoot)
        {
            if (_stopped) return;
            _stopped = true;
            p = _proc;
            _hub.CompleteAll();
        }
        _onStopped();
        if (p == null) return;
        try
        {
            p.StandardInput.Close(); // helper exits on stdin EOF
            if (!p.WaitForExit(2000)) p.Kill();
        }
        catch (Exception ex) when (ex is InvalidOperationException or IOException or System.ComponentModel.Win32Exception)
        {
            Log.Warn($"ext-{_pid}: stop helper: {ex.Message}");
        }
        finally { p.Dispose(); }
    }

    private static bool ReadExact(Stream s, byte[] buf)
    {
        int off = 0;
        while (off < buf.Length)
        {
            int n = s.Read(buf, off, buf.Length - off);
            if (n <= 0) return false;
            off += n;
        }
        return true;
    }
}

/// <summary>Best-effort current directory of another (64-bit) process via its PEB.</summary>
public static class ProcessCwd
{
    // x64 offsets: PEB.ProcessParameters @0x20 (winternl.h layout); in RTL_USER_PROCESS_PARAMETERS the UNICODE_STRINGs
    // CurrentDirectory.DosPath @0x38 and CommandLine @0x70: Length(u16) @+0, Buffer(ptr) @+8.
    public static string? TryGet(int pid)
    {
        var path = ReadParam(pid, 0x38, 4096);
        if (path == null) return null;
        if (path.Length > 3 && path.EndsWith('\\')) path = path.TrimEnd('\\');
        return Directory.Exists(path) ? path : null;
    }

    /// <summary>Best-effort command line of another (64-bit) process.</summary>
    public static string? TryGetCommandLine(int pid) => ReadParam(pid, 0x70, 65534);

    private static string? ReadParam(int pid, int offset, int maxBytes)
    {
        if (!Environment.Is64BitProcess) return null;
        IntPtr h = Win32.OpenProcess(Win32.PROCESS_QUERY_INFORMATION | Win32.PROCESS_VM_READ, false, pid);
        if (h == IntPtr.Zero) return null;
        try
        {
            var pbi = new Win32.PROCESS_BASIC_INFORMATION();
            int status = Win32.NtQueryInformationProcess(h, 0, ref pbi, Marshal.SizeOf<Win32.PROCESS_BASIC_INFORMATION>(), out _);
            if (status != 0 || pbi.PebBaseAddress == IntPtr.Zero) return null;
            var ptr = new byte[8];
            if (!Win32.ReadProcessMemory(h, pbi.PebBaseAddress + 0x20, ptr, 8, out _)) return null;
            var paramsAddr = new IntPtr(BitConverter.ToInt64(ptr, 0));
            var us = new byte[16];
            if (!Win32.ReadProcessMemory(h, paramsAddr + offset, us, 16, out _)) return null;
            int len = BitConverter.ToUInt16(us, 0);
            var buf = new IntPtr(BitConverter.ToInt64(us, 8));
            if (len == 0 || len > maxBytes || buf == IntPtr.Zero) return null;
            var str = new byte[len];
            if (!Win32.ReadProcessMemory(h, buf, str, len, out _)) return null;
            return Encoding.Unicode.GetString(str);
        }
        finally { Win32.CloseHandle(h); }
    }
}
