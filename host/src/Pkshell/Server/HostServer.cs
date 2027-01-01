using System.Collections.Concurrent;
using System.Diagnostics;
using System.Security.Cryptography.X509Certificates;
using System.Net;
using System.Net.Security;
using System.Net.NetworkInformation;
using System.Net.WebSockets;
using System.Reflection;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.AspNetCore.Server.Kestrel.Https;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Pkshell.Core.Auth;
using Pkshell.Core.External;
using Pkshell.Core.Files;
using Pkshell.Core.Net;
using Pkshell.Core.Projects;
using Pkshell.Core.Schedule;
using Pkshell.Core.Screen;
using Pkshell.Core.Sessions;
using Pkshell.Core.Update;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>A WebSocket connection with serialized sends; tracked so device revocation can close it with 4401.</summary>
internal sealed class WsConn
{
    private readonly SemaphoreSlim _send = new(1, 1);
    public WebSocket Ws { get; }
    public string? DeviceId { get; }

    /// <summary>A view-only guest: what it sends is dropped.</summary>
    public bool ReadOnly { get; init; }

    public WsConn(WebSocket ws, string? deviceId) { Ws = ws; DeviceId = deviceId; }

    public async Task SendAsync(ReadOnlyMemory<byte> data, bool text, CancellationToken ct)
    {
        await _send.WaitAsync(ct);
        try
        {
            if (Ws.State != WebSocketState.Open) return;
            await Ws.SendAsync(data, text ? WebSocketMessageType.Text : WebSocketMessageType.Binary, true, ct);
        }
        finally { _send.Release(); }
    }

    public Task SendTextAsync(string s, CancellationToken ct) => SendAsync(Encoding.UTF8.GetBytes(s), true, ct);

    public async Task SendChunkedAsync(byte[] data, CancellationToken ct)
    {
        const int chunk = 64 * 1024;
        for (int off = 0; off < data.Length; off += chunk)
            await SendAsync(data.AsMemory(off, Math.Min(chunk, data.Length - off)), false, ct);
    }

    public async Task CloseAsync(int code, string reason)
    {
        // Abort if the peer does not complete the close handshake promptly. Scheduled first so a send
        // blocked on a stalled peer (holding _send) is faulted and cannot hang the close.
        _ = Task.Delay(2000).ContinueWith(_ => { if (Ws.State != WebSocketState.Closed) Ws.Abort(); });
        try
        {
            await _send.WaitAsync();
            try
            {
                if (Ws.State is WebSocketState.Open or WebSocketState.CloseReceived)
                    await Ws.CloseOutputAsync((WebSocketCloseStatus)code, reason, CancellationToken.None);
            }
            finally { _send.Release(); }
        }
        catch (Exception ex) when (ex is WebSocketException or ObjectDisposedException or OperationCanceledException) { }
    }
}

public sealed partial class HostServer : IDisposable
{
    /// <summary>Set by the updating (old) process on the new `pkshell serve` it launches (DESIGN §11.3 handoff).</summary>
    public const string UpdateParentPidEnv = "PKSHELL_UPDATE_PARENT_PID";

    private readonly string _home;
    private readonly int _port;
    /// <summary>Replaced (never mutated) when the interface addresses change, see WatchAddressesAsync.</summary>
    private volatile List<IPAddress> _binds;
    /// <summary>No --bind given: follow the interface addresses (e.g. Tailscale coming up after the host started).</summary>
    private readonly bool _autoBinds;
    private volatile bool _rebindPending;
    private volatile List<IPAddress>? _rebindFrom;
    private readonly SemaphoreSlim _addressChanged = new(0, 1);
    private readonly IReadOnlyList<string> _serveArgs;
    private readonly int _discoveryPort;
    private readonly ConcurrentDictionary<WsConn, byte> _conns = new();
    /// <summary>Devices waiting in the event long poll (the phone's notification service), with what ends the wait.</summary>
    private readonly ConcurrentDictionary<CancellationTokenSource, string> _polls = new();

    private SessionManager _sessions = null!;
    private ExternalConsoles _externals = null!;
    private RecentExternals _recent = null!;
    private readonly AgentEventLog _events = new();
    private readonly CancellationTokenSource _bgCts = new();
    private ScheduleStore _schedules = null!;
    private ScheduleRunner _scheduleRunner = null!;
    private Pkshell.Core.Chats.ChatStore _chats = null!;
    private Pkshell.Core.Chats.ChatRunner _chatRunner = null!;
    private Pkshell.Core.Chats.ChatProjects _chatProjects = null!;
    private TokenAuthenticator _auth = null!;
    private WebForward? _web;
    private PairingManager _pairing = null!;
    private PinPairing _pins = null!;
    private ClaimRateLimiter _claimLimiter = null!;
    private readonly ShareInvites _shareInvites = new();
    private WtTabLauncher _wt = null!;
    /// <summary>PC 화면: holds nothing until a phone opens <c>/ws/screen</c>.</summary>
#if REMOTE_TEST
    private readonly IScreenSaver _saver = new RemoteTest.Saver();
#else
    private readonly IScreenSaver _saver = new Win32ScreenSaver();
#endif
    private ScreenStreamer _screen = null!;
    /// <summary>PC 화면 remote control (one controlling phone at a time; config.json <c>remoteControl</c>).</summary>
    private RemoteControl _remote = null!;
    private UpdateService _update = null!;
    private readonly Pkshell.Core.Native.SystemStats _stats = new();
    private readonly AgentUsageService _usage = new(AgentHistory.ClaudeDir, AgentHistory.CodexDir);
    private DiscoveryResponder? _discovery;
    private X509Certificate2 _cert = null!;
    /// <summary>Tailscale name certificate for browsers (SNI = that name); null when unavailable. See TailscaleCert.</summary>
    private volatile TailscaleCert.Issued? _tsCert;
    private string _fp = "";
    private string _fpShort = "";
    private string _installDir = "";
    private string _exe = "";
    private string _localToken = "";

    /// <summary>Set when the tray signalled the stop event (no update handoff after that).</summary>
    private volatile bool _stopRequested;
    // Update handoff state (see RunAsync / HandoffAsync).
    private WebApplication? _app;
    private int _applyBusy;
    private volatile bool _handoffPending;
    private string? _handoffStaging;
    private bool _handoffForce;
    private bool _disposed;

    /// <param name="serveArgs">Arguments after `serve`, replayed verbatim to the new process on update.</param>
    public HostServer(string home, int port, List<IPAddress> binds, IReadOnlyList<string> serveArgs, int discoveryPort, bool autoBinds = false)
    {
        _home = home;
        _port = port;
        _binds = binds;
        _autoBinds = autoBinds;
        _serveArgs = serveArgs;
        _discoveryPort = discoveryPort;
    }

    public static string Version => typeof(HostServer).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion.Split('+')[0] ?? "0.0.0";

    private List<string> PublicHosts() => _binds.Where(ip => !IPAddress.IsLoopback(ip)).Select(ip => ip.ToString()).ToList();

    /// <summary>Running sessions an update would end (shells held by a holder process keep running through it).</summary>
    /// <remarks>An archive job counts too: an update waits for it instead of throwing its work away.</remarks>
    private int RunningSessions() => _sessions.BlockingUpdate + _archives.Active;

    private SessionManager NewSessionManager() => new(_home, new Pkshell.Core.Pty.HolderPtyLauncher(Brand.HelperNextTo(_exe)));

    public async Task<int> RunAsync()
    {
        Directory.CreateDirectory(_home);
        Log.InitFile(_home);
        var (cert, fp) = CertManager.LoadOrCreate(_home);
        _cert = cert;
        _fp = fp;
        _fpShort = PinPairing.FpShort(fp);
        _localToken = TokenAuthenticator.LoadOrCreateLocalToken(_home);
        _auth = new TokenAuthenticator(_localToken, new DeviceStore(PkshellPaths.DevicesFile(_home)));
        _web = new WebForward(() => _binds, SelectCert, id => id == "local" || _auth.Devices.IsActive(id), _port);
        _pairing = new PairingManager();
        _pins = new PinPairing();
        _claimLimiter = new ClaimRateLimiter();
        _exe = Environment.ProcessPath ?? throw new InvalidOperationException("cannot determine psh.exe path");
        _installDir = Path.GetDirectoryName(_exe)!;
        _sessions = NewSessionManager();
        _externals = new ExternalConsoles(Brand.HelperNextTo(_exe), Path.Combine(_home, "external-scrollback")) { TabNames = TerminalTabs.Read };
        _recent = new RecentExternals(RecentExternals.FileIn(_home), RecentFilter.ForThisPc(_home));
        _hidden = new HiddenRecents(_home);
        _created = new CreatedFolders(_home);
        _archives = new Pkshell.Core.Files.Archives.ArchiveJobs(_home, ArchiveEnded);
        _ = Task.Run(() => WatchRecentAsync(_bgCts.Token));
        _ = Task.Run(() => WatchAgentsAsync(_bgCts.Token));
        _ = Task.Run(() => WatchGuestsAsync(_bgCts.Token));
        _ = Task.Run(() => WatchTailscaleCertAsync(_bgCts.Token));
        _schedules = new ScheduleStore(_home);
        _scheduleRunner = new ScheduleRunner(_schedules, new SystemProcessRunner(), ScheduleRunner.AgentSpec, RecordScheduleEvent, _bgCts.Token);
        _ = Task.Run(() => WatchSchedulesAsync(_bgCts.Token));
        _chats = new Pkshell.Core.Chats.ChatStore(Pkshell.Core.Chats.ChatStore.DefaultRoot());
        _chatRunner = new Pkshell.Core.Chats.ChatRunner(_chats, new SystemProcessRunner(), Pkshell.Core.Chats.ChatRunner.EngineSpec, _bgCts.Token, RecordChatEvent,
            RecordChatApproval, Pkshell.Core.Chats.ChatPlaces.ForThisPc([_home, PkshellPaths.Home, AppContext.BaseDirectory, _chats.Root, Pkshell.Core.Chats.ChatStore.DefaultRoot()]));
        _chatProjects = new Pkshell.Core.Chats.ChatProjects(_chats.Root);
        var attachArgs = new List<string> { "--port", _port.ToString(System.Globalization.CultureInfo.InvariantCulture) };
        if (!string.IsNullOrWhiteSpace(Pkshell.Core.Util.EnvVars.Get("HOME"))) { attachArgs.Add("--home"); attachArgs.Add(_home); }
        _wt = new WtTabLauncher(_exe, attachArgs);
        StartAdmin();

        // Launched by an updating predecessor: the update is not committed until that process has exited (it may still
        // roll back and needs every *.old), so clean only after it is gone; tolerate a briefly busy port.
        int? parentPid = int.TryParse(Pkshell.Core.Util.EnvVars.Get("UPDATE_PARENT_PID"), out var pp) ? pp : null;
        Environment.SetEnvironmentVariable(UpdateParentPidEnv, null); // not inherited by shells / later children
        if (parentPid == null) CleanupOldInstallFiles("startup");
        else _ = Task.Run(() => CleanupAfterParentExit(parentPid.Value));
        SyncInstalledVersion();

        var cfg = PkshellConfig.LoadOrCreate(_home);
        var envUrl = Pkshell.Core.Util.EnvVars.Get("UPDATE_URL");
        var feed = !string.IsNullOrWhiteSpace(envUrl) ? envUrl.Trim() : !string.IsNullOrWhiteSpace(cfg.UpdateUrl) ? cfg.UpdateUrl.Trim() : ReleaseFeed.DefaultUrl;
        var interval = int.TryParse(Pkshell.Core.Util.EnvVars.Get("UPDATE_INTERVAL_SEC"), out var isec) && isec > 0
            ? TimeSpan.FromSeconds(isec) : TimeSpan.FromHours(3);
        var current = SemVer.TryParse(Version, out var cv) ? cv : SemVer.Parse("0.0.0");
        _update = new UpdateService(_home, current, feed, cfg.AutoUpdate, interval, RunningSessions);
        _screen = new ScreenStreamer(ClipboardImage.IsSessionLocked, _saver);
#if REMOTE_TEST
        var fake = RemoteTest.Start(_home, _port);
        (IInputSink sink, IRemoteClipboard clipboard, bool test) = (fake, fake, true);
#else
        (IInputSink sink, IRemoteClipboard clipboard, bool test) = (new Win32InputSink(ScreenFocus.Read), new RemoteClipboard(), false);
#endif
        _remote = new RemoteControl(sink, () => _screen.CurrentMonitor, ClipboardImage.IsSessionLocked,
            cfg.RemoteControl, (_, _) => SignalTrayRemoteControl(), deviceActive: who => who == "local" || _auth.Devices.IsActive(who),
            clipboard: clipboard, test: test, saver: _saver, saverGone: _screen.Retry);
        _screen.MonitorChanged += _remote.MonitorChanged;
        _update.AutoApply = () => { TryBeginApply(force: false, killWorking: false); return Task.CompletedTask; };

        Log.Info($"{Brand.Name} {Version} data dir: {_home}");
        Log.Info($"cert fingerprint (sha256): {fp} (short {_fpShort})");
        int exitCode = 0;
        // The tray sees "running" while this mutex exists and asks for a graceful stop through the event.
        using var serveMutex = new Mutex(false, Brand.ServeMutexName(_port));
        using var stopEvent = new EventWaitHandle(false, EventResetMode.AutoReset, Brand.StopEventName(_port));
        var stopWait = ThreadPool.RegisterWaitForSingleObject(stopEvent, (_, _) =>
        {
            Log.Info("stop requested (tray)");
            _stopRequested = true;
            _app?.Lifetime.StopApplication();
        }, null, Timeout.Infinite, executeOnlyOnce: true);
        try
        {
            _update.Start();
            if (_autoBinds)
            {
                NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
                _ = Task.Run(() => WatchAddressesAsync(_bgCts.Token));
            }
            // Normally one iteration. An update handoff stops Kestrel (releasing the port) and, if the new process
            // fails, rolls the files back and loops to re-open the listeners in this same process (sessions kept).
            // An address change (WatchAddressesAsync) also loops here to re-open the listeners on the new set.
            bool retryBind = parentPid != null;
            List<IPAddress>? previousBinds = null;
            while (true)
            {
                var app = BuildApp();
                var startErr = await StartWithRetry(app, retryBind ? TimeSpan.FromSeconds(previousBinds != null ? 5 : 20) : TimeSpan.Zero);
                if (startErr != null && previousBinds != null)
                {
                    Log.Warn($"cannot listen on the new addresses ({startErr}); keeping {string.Join(", ", previousBinds)}");
                    await app.DisposeAsync();
                    _binds = previousBinds;
                    previousBinds = null;
                    continue;
                }
                previousBinds = null;
                if (startErr != null)
                {
                    Log.Error($"cannot listen on port {_port}: {startErr}");
                    await app.DisposeAsync();
                    exitCode = 1;
                    break;
                }
                _app = app;
                if (_stopRequested) app.Lifetime.StopApplication(); // stop arrived while the listeners were starting
                StartDiscovery();
                _ = Task.Run(RecoverArchives);
                Log.Info($"{Brand.Name} {Version} serving https/wss on port {_port}: {string.Join(", ", _binds)}");
                await app.WaitForShutdownAsync();
                StopDiscovery();
                if (_web != null) await _web.StopAllAsync(); // free the web view ports (an update's new process takes them)
                _app = null;
                await app.DisposeAsync();
                FlushDevicesSeen(); // before a handoff: the new process reads the file
                if (_stopRequested) break;
                if (_rebindPending && !_handoffPending)
                {
                    _rebindPending = false;
                    previousBinds = _rebindFrom;
                    retryBind = true;
                    continue;
                }
                if (!_handoffPending) break;
                _handoffPending = false;
                if (await HandoffAsync()) break;
                retryBind = true; // rolled back: re-open listeners (port was just released by us)
            }
        }
        finally
        {
            stopWait.Unregister(null);
            Log.Info("shutting down");
            Dispose();
        }
        return exitCode;
    }

    /// <summary>Stops discovery and releases the update service, external consoles and sessions. Idempotent.</summary>
    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_autoBinds) NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        StopDiscovery();
        _bgCts.Cancel();
        _bgCts.Dispose();
        // Null when RunAsync never got far enough to create them.
        _archives?.Dispose();
        _recent?.Flush();
        _update?.Dispose();
        _stats.Dispose();
        _externals?.Dispose();
        _sessions?.Dispose();
        _screen?.Dispose();
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        try { _addressChanged.Release(); }
        catch (SemaphoreFullException) { /* a check is already queued */ }
    }

    /// <summary>
    /// Listeners are bound per address, so an interface that comes up after start (Tailscale connecting after login,
    /// Wi-Fi changing) is unreachable until they are re-opened. On an address change (or every 30 s as a fallback),
    /// re-resolve the bind set and, if it differs, stop Kestrel so RunAsync re-opens it on the new set. Sessions keep
    /// running; phones reconnect.
    /// </summary>
    private async Task WatchAddressesAsync(CancellationToken ct)
    {
        try
        {
            while (true)
            {
                await _addressChanged.WaitAsync(TimeSpan.FromSeconds(30), ct);
                await Task.Delay(TimeSpan.FromSeconds(3), ct); // let DHCP / Tailscale settle
                var app = _app;
                if (app == null || _handoffPending || _rebindPending || _stopRequested) continue;
                var current = _binds;
                List<IPAddress> fresh;
                try { fresh = HostAddresses.ResolveBindAddresses(Array.Empty<string>()); }
                catch (NetworkInformationException ex) { Log.Warn($"address check failed: {ex.Message}"); continue; }
                if (HostAddresses.SameSet(current, fresh)) continue;
                Log.Info($"network addresses changed: {string.Join(", ", current)} -> {string.Join(", ", fresh)}; re-opening listeners");
                _rebindFrom = current;
                _binds = fresh;
                _rebindPending = true;
                await Task.WhenAll(_conns.Keys.ToList().Select(c => c.CloseAsync(1012, "host network changed")));
                app.Lifetime.StopApplication();
            }
        }
        catch (OperationCanceledException) { /* shutting down */ }
        catch (ObjectDisposedException) { /* shutting down */ }
    }

    /// <summary>
    /// Follows what the AI CLIs are doing (DESIGN §14): once a second re-evaluates every AI session and records an event
    /// when one stops (waiting on a question, or done), which phones pick up from GET /api/events.
    /// </summary>
    private async Task WatchAgentsAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
        int tick = 0;
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
            {
                try
                {
                    if (tick++ % 10 == 0) _externals.WatchNewAgents();
                    var now = DateTime.UtcNow;
                    foreach (var s in _sessions.All)
                    {
                        var stopped = s.EvaluateAgent(now);
                        if (stopped != null) RecordAgentEvent(stopped);
                    }
                    foreach (var stopped in _externals.EvaluateAgents(now)) RecordAgentEvent(stopped);
                }
                catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException or IOException)
                {
                    Log.Error($"agent watch: {ex.Message}");
                }
            }
        }
        catch (OperationCanceledException) { /* shutting down */ }
    }

    private void RecordAgentEvent(SessionDto s)
    {
        if (s.AgentState == null) return;
        _events.Add(new AgentEventDto
        {
            SessionId = s.Id, Title = s.Title, Cwd = s.Cwd ?? "", Agent = s.Agent, State = s.AgentState, Prompt = s.Prompt, Preview = s.AgentPreview,
            Time = Ids.IsoNow(),
        });
        Log.Info($"agent {s.Id} ({s.Agent}): {s.AgentState}{(s.Prompt != null ? $" [{s.Prompt.Options.Count} choices]" : "")}");
    }

    /// <summary>
    /// Scheduled tasks (DESIGN §15): every 15 s starts the enabled entries whose time came since the last tick. Times
    /// missed while the PC was off or asleep (more than <see cref="ScheduleMath.Grace"/> ago) are not run afterwards.
    /// </summary>
    private async Task WatchSchedulesAsync(CancellationToken ct)
    {
        try { _schedules.MarkInterrupted(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Error($"schedules: {ex.Message}"); }
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(15));
        var last = DateTime.Now;
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
            {
                var now = DateTime.Now;
                try
                {
                    foreach (var e in _schedules.List().Where(e => ScheduleMath.Due(e, last, now)))
                    {
                        if (_scheduleRunner.TryStart(e, "schedule") == null) Log.Info($"schedule {e.Id} ({e.Name}): still running, this time skipped");
                    }
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Error($"schedules: {ex.Message}"); }
                last = now;
            }
        }
        catch (OperationCanceledException) { /* shutting down */ }
    }

    /// <summary>A finished scheduled run goes to the phones like a finished AI turn (session id "sched-&lt;entry id&gt;").</summary>
    private void RecordScheduleEvent(ScheduleEntry e, ScheduleRun run)
    {
        var status = run.Status switch
        {
            RunStatuses.Ok => "완료",
            RunStatuses.Timeout => "시간 초과",
            RunStatuses.Failed => "실패",
            _ => "오류",
        } + (run.ExitCode is { } c ? $" (exit {c})" : "");
        _events.Add(new AgentEventDto
        {
            SessionId = "sched-" + e.Id, Title = e.Name, Cwd = e.Folder, Agent = e.Agent, State = AgentStates.Done,
            Preview = string.IsNullOrWhiteSpace(run.Summary) ? status : status + "\n" + run.Summary, Time = Ids.IsoNow(),
        });
    }

    /// <summary>How many AI sessions are working / waiting / done right now.</summary>
    private object AgentSummary()
    {
        var states = _sessions.All.Select(s => s.Snapshot().AgentState).Concat(_externals.AgentStates()).ToList();
        return new
        {
            working = states.Count(s => s == AgentStates.Working),
            waiting = states.Count(s => s == AgentStates.Waiting),
            done = states.Count(s => s == AgentStates.Done),
        };
    }

    /// <summary>
    /// Ends session shares that ran out (time up, or the session ended / its console closed) every 15 s and closes the
    /// guests' connections. A console's id is its pid, so a share must not outlive the console (a new process could get
    /// the same pid).
    /// </summary>
    private async Task WatchGuestsAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(15));
        int ticks = 0;
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
            {
                if (++ticks % 20 == 0 && _app != null) FlushDevicesSeen(); // every 5 minutes
                try { await EndGuestsAsync(_auth.Devices.PruneGuests(sid => !SessionAlive(sid)), "share ended"); }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidOperationException or System.ComponentModel.Win32Exception)
                {
                    Log.Warn($"share check failed: {ex.Message}");
                }
            }
        }
        catch (OperationCanceledException) { /* shutting down */ }
    }

    private SslStreamCertificateContext? _ownCertContext;

    /// <summary>By the Tailscale name: that certificate with its intermediates; otherwise the PC's own (pinned by the phone app).</summary>
    private SslStreamCertificateContext SelectCert(string? sniName)
    {
        var ts = _tsCert;
        if (ts != null && sniName != null && string.Equals(sniName.TrimEnd('.'), ts.Domain, StringComparison.OrdinalIgnoreCase)) return ts.Context;
        return _ownCertContext ??= SslStreamCertificateContext.Create(_cert, additionalCertificates: null, offline: true);
    }

    /// <summary>Browser address with a trusted certificate (installable web app), or null.</summary>
    private string? WebUrl() => _tsCert is { } ts ? $"https://{ts.Domain}:{_port}/" : null;

    /// <summary>Wakes WatchTailscaleCertAsync early: an interface address changed (Tailscale installed or connected).</summary>
    private readonly SemaphoreSlim _tsRecheck = new(0, 1);

    private void OnAddressChangedForCert(object? sender, EventArgs e)
    {
        try { _tsRecheck.Release(); }
        catch (SemaphoreFullException) { /* a check is already queued */ }
        catch (ObjectDisposedException) { /* shutting down */ }
    }

    /// <summary>
    /// Gets the Tailscale certificate at start and checks it twice a day (tailscale renews it near expiry). Until it has
    /// one (Tailscale installed, signed in or HTTPS turned on after the host started) it tries again after 1 min, backing
    /// off to 30 min, and right away when an interface address changes.
    /// </summary>
    private async Task WatchTailscaleCertAsync(CancellationToken ct)
    {
        var tc = new TailscaleCert(_home);
        string? lastWhy = null;
        var retry = TimeSpan.FromMinutes(1);
        NetworkChange.NetworkAddressChanged += OnAddressChangedForCert;
        try
        {
            do
            {
                var issued = await tc.LoadAsync(w =>
                {
                    if (w != lastWhy) Log.Info($"web app certificate: {w}");
                    lastWhy = w;
                }, ct);
                if (issued != null)
                {
                    var old = _tsCert;
                    if (old == null || old.Cert.Thumbprint != issued.Cert.Thumbprint)
                    {
                        _tsCert = issued;
                        lastWhy = null;
                        Log.Info($"web app certificate: {issued.Domain} (Tailscale, until {issued.Cert.NotAfter:yyyy-MM-dd}) -> https://{issued.Domain}:{_port}/");
                    }
                    else issued.Cert.Dispose();
                }
                if (_tsCert != null) await Task.Delay(TimeSpan.FromHours(12), ct);
                else
                {
                    if (await _tsRecheck.WaitAsync(retry, ct))
                    {
                        retry = TimeSpan.FromMinutes(1);
                        await Task.Delay(TimeSpan.FromSeconds(5), ct); // let Tailscale finish coming up
                    }
                    else retry = TimeSpan.FromMinutes(Math.Min(retry.TotalMinutes * 2, 30));
                }
            }
            while (true);
        }
        catch (OperationCanceledException) { /* shutting down */ }
        finally { NetworkChange.NetworkAddressChanged -= OnAddressChangedForCert; }
    }

    /// <summary>A running host session, or a PC console that is still open.</summary>
    private bool SessionAlive(string id) =>
        TryExtPid(id, out var pid) ? _externals.Get(pid) != null : _sessions.Get(id)?.IsRunning == true;

    private async Task EndGuestsAsync(IReadOnlyCollection<string> deviceIds, string reason)
    {
        if (deviceIds.Count == 0) return;
        int closed = await CutOffAsync(deviceIds, reason);
        Log.Info($"share: {reason} for {deviceIds.Count} guest(s) (closed {closed} connection(s))");
    }

    /// <summary>Closes what these devices have open (sockets with 4401, event polls); returns how many.</summary>
    private async Task<int> CutOffAsync(IReadOnlyCollection<string> deviceIds, string reason)
    {
        var polls = _polls.Where(p => deviceIds.Contains(p.Value)).Select(p => p.Key).ToList();
        foreach (var p in polls)
        {
            try { p.Cancel(); }
            catch (ObjectDisposedException) { /* it has just ended by itself */ }
        }
        var victims = _conns.Keys.Where(c => c.DeviceId != null && deviceIds.Contains(c.DeviceId)).ToList();
        await Task.WhenAll(victims.Select(c => c.CloseAsync(4401, reason)));
        return polls.Count + victims.Count;
    }

    /// <summary>Devices with something open right now: a terminal / screen / web tunnel socket or a waiting event poll.</summary>
    private HashSet<string> ConnectedDevices()
    {
        var ids = _conns.Keys.Where(c => c.DeviceId != null && c.Ws.State == WebSocketState.Open).Select(c => c.DeviceId!).ToHashSet(StringComparer.Ordinal);
        ids.UnionWith(_polls.Values);
        return ids;
    }

    /// <summary>
    /// Last-seen times to devices.json. Only while serving: during an update handoff the new process owns the file.
    /// </summary>
    private void FlushDevicesSeen()
    {
        foreach (var id in ConnectedDevices()) _auth.Devices.Touch(id);
        try { _auth.Devices.FlushSeen(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"cannot write last-seen times: {ex.Message}"); }
    }

    /// <summary>How many people a session is shared with (guests that can connect + open invitations).</summary>
    private int ShareCount(string sessionId) => _auth.Devices.Guests(sessionId).Count + _shareInvites.Open(sessionId).Count;

    /// <summary>Keeps the 최근 list current while no phone is polling: a light console snapshot every 10 s
    /// (short: an AI CLI must be seen at least once for its window to count as an AI window).</summary>
    private async Task WatchRecentAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(10));
        try
        {
            do
            {
                try
                {
                    _recent.Observe(ExternalConsoles.Peek());
                    _sessions.NoteRunningAgents();
                }
                catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException or IOException)
                {
                    Log.Error($"recent consoles: {ex.Message}");
                }
            }
            while (await timer.WaitForNextTickAsync(ct));
        }
        catch (OperationCanceledException) { /* shutting down */ }
    }

    /// <summary>최근 PC console → new host session in its folder, continuing the AI conversation it ran.</summary>

    /// <summary>A live session in [cwd] running an AI CLI (PocketShell's first, then a console opened on the PC), marked
    /// <see cref="SessionDto.Reused"/>; null when there is none. Folders compare the Windows way (case, trailing separator).</summary>
    private SessionDto? OpenAgentSessionIn(string? cwd)
    {
        var key = Favorites.Key(cwd);
        if (key.Length == 0) return null;
        var hit = _sessions.All.Select(s => s.Snapshot())
            .Where(s => s.State == "running").OrderByDescending(s => s.LastActivity, StringComparer.Ordinal)
            .Concat(_externals.List().OrderByDescending(s => s.LastActivity, StringComparer.Ordinal))
            .FirstOrDefault(s => !string.IsNullOrEmpty(s.Agent) && Favorites.Key(s.Cwd) == key);
        if (hit == null) return null;
        var dto = hit.Clone();
        dto.Reused = true;
        return dto;
    }
    private IResult ResumeRecent(string id)
    {
        var e = _recent.Get(id);
        if (e == null) return Error(404, "session not found");
        // The entry stays: the list leaves it out while the folder is gone, and a drive may come back.
        if (!Directory.Exists(e.Cwd)) return Error(400, $"폴더가 없습니다: {e.Cwd}");
        try
        {
            var s = _sessions.Create(new CreateSessionRequest { Shell = e.Shell.Length > 0 ? e.Shell : null, Cwd = e.Cwd, Title = e.Title });
            var cmd = RecentExternals.ResumeCommand(e.Agent);
            if (cmd != null) s.WriteInput(Encoding.UTF8.GetBytes(cmd + "\r"));
            _recent.Remove(id);
            Log.Info($"recent: reopened {e.Cwd} ({e.Agent ?? "shell"}) as session {s.Id}");
            return Json(s.Snapshot());
        }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
        {
            Log.Error($"reopen {id} failed: {ex.Message}");
            return Error(400, ex.Message);
        }
    }

    private WebApplication BuildApp()
    {
        var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions { Args = Array.Empty<string>(), ContentRootPath = AppContext.BaseDirectory });
        builder.Logging.ClearProviders();
        builder.Logging.AddSimpleConsole(o => o.SingleLine = true);
        builder.Logging.SetMinimumLevel(LogLevel.Warning);
        builder.Services.Configure<HostOptions>(o => o.ShutdownTimeout = TimeSpan.FromSeconds(5));
        builder.WebHost.ConfigureKestrel(k =>
        {
            foreach (var ip in _binds)
                k.Listen(ip, _port, lo =>
                {
                    lo.Protocols = HttpProtocols.Http1;
                    // By IP (the phone app, which pins it): the PC's own certificate. By the Tailscale name (browser /
                    // installed web app): the trusted Tailscale one.
                    lo.UseHttps(new TlsHandshakeCallbackOptions
                    {
                        OnConnection = c => ValueTask.FromResult(new SslServerAuthenticationOptions
                        {
                            ServerCertificateContext = SelectCert(c.ClientHelloInfo.ServerName),
                            ApplicationProtocols = new List<SslApplicationProtocol> { SslApplicationProtocol.Http11 },
                        }),
                    });
                });
        });

        var app = builder.Build();
        app.UseWebSockets(new WebSocketOptions { KeepAliveInterval = TimeSpan.FromSeconds(20) });
        app.Use(AuthMiddleware);
        app.Use(AdminSessionGuard);
        MapApi(app);
        MapAdmin(app);
        app.Map("/ws/sessions/{id}", HandleWs);
        app.Map("/ws/tunnel", HandleTunnel);
        app.Map("/ws/screen", HandleScreen);
        // PC 화면 remote control state for the tray (icon / tooltip / 원격 조작 끊기); this PC only.
        app.MapGet("/api/screen/control", (HttpContext ctx) =>
        {
            if (!AuthOf(ctx).IsLocal) return Error(401, "local token required");
            var c = _remote.Controller;
            var name = c == null ? null : _auth.Devices.List().FirstOrDefault(d => d.Id == c.Who)?.Name;
            return Json(new { active = c != null, device = c?.Who, name });
        });
        app.MapPost("/api/screen/control/stop", (HttpContext ctx) =>
        {
            if (!AuthOf(ctx).IsLocal) return Error(401, "local token required");
            bool stopped = _remote.Disconnect();
            if (stopped) Log.Info("screen: remote control ended from this PC");
            return Json(new { stopped });
        });
        return app;
    }

    /// <summary>Starts Kestrel; on "address in use" retries until <paramref name="retryFor"/> elapses. Returns null or the error.</summary>
    private static async Task<string?> StartWithRetry(WebApplication app, TimeSpan retryFor)
    {
        var deadline = DateTime.UtcNow + retryFor;
        while (true)
        {
            try
            {
                await app.StartAsync();
                return null;
            }
            catch (IOException ex)
            {
                if (DateTime.UtcNow >= deadline) return ex.Message;
                Log.Warn($"bind failed ({ex.Message}); retrying");
                await Task.Delay(500);
            }
        }
    }

    private void StartDiscovery()
    {
        if (_discoveryPort <= 0) return;
        var addrs = DiscoveryResponder.SelectAddresses(_binds);
        if (addrs.Count == 0) return;
        _discovery = new DiscoveryResponder(DiscoveryResponder.BuildReply(Environment.MachineName, PublicHosts(), _port, _fpShort));
        _discovery.Start(addrs, _discoveryPort);
    }

    private void StopDiscovery()
    {
        _discovery?.Dispose();
        _discovery = null;
    }

    /// <summary>
    /// Installed with PocketShell-Setup: Windows' app list shows the version the installer wrote. Auto-updates replace
    /// the files without the installer, so keep that entry's version current (only when it is this install folder).
    /// </summary>
    private void SyncInstalledVersion()
    {
        const string key = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\{6B0E4C1F-6A63-4C8B-9B53-5C2E1E7A9D41}_is1"; // AppId in installer\PocketShell.iss
        try
        {
            using var k = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(key, writable: true);
            if (k?.GetValue("InstallLocation") is not string location) return;
            if (!string.Equals(location.TrimEnd('\\'), _installDir.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase)) return;
            if (k.GetValue("DisplayVersion") as string == Version) return;
            k.SetValue("DisplayVersion", Version);
            Log.Info($"installed apps entry: version set to {Version}");
        }
        catch (Exception ex) when (ex is System.Security.SecurityException or UnauthorizedAccessException or IOException)
        {
            Log.Warn("installed apps entry not updated: " + ex.Message);
        }
    }

    /// <summary>Returns how many backups are still locked.</summary>
    private int CleanupOldInstallFiles(string when)
    {
        var (deleted, remaining) = InstallTransaction.CleanupOld(_installDir);
        if (deleted + remaining > 0) Log.Info($"update cleanup ({when}): deleted {deleted} *.old file(s), {remaining} still locked");
        try
        {
            int obsolete = InstallTransaction.RemoveObsolete(_installDir);
            if (obsolete > 0) Log.Info($"update cleanup ({when}): deleted {obsolete} file(s) this version no longer ships");
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"update cleanup ({when}): {ex.Message}"); }
        return remaining;
    }

    private async Task CleanupAfterParentExit(int pid)
    {
        try
        {
            using var p = Process.GetProcessById(pid);
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(60));
            await p.WaitForExitAsync(cts.Token);
        }
        catch (ArgumentException) { /* already gone */ }
        catch (InvalidOperationException) { }
        catch (OperationCanceledException)
        {
            // Still alive = handoff not committed (it could roll back); leave the backups for the next start.
            Log.Warn($"update: previous host pid {pid} still running after 60s; keeping *.old backups");
            return;
        }
        await Task.Delay(300);
        // The update is committed now. The tray still runs the previous build and holds its *.old files: hint it to
        // restart on the new files, then clean up. Retry for a few minutes: without the hint (older tray, other port)
        // the tray restarts on its own once the new build has been installed for 60 s.
        SignalTrayRestart();
        await Task.Delay(TimeSpan.FromSeconds(5));
        if (CleanupOldInstallFiles("after tray restart") == 0) return;
        foreach (var wait in new[] { 15, 30, 60, 90 })
        {
            await Task.Delay(TimeSpan.FromSeconds(wait));
            if (CleanupOldInstallFiles("retry") == 0) return;
        }
    }

    /// <summary>Remote control started or ended: the tray re-reads GET /api/screen/control (no tray running: the log line is all there is).</summary>
    private void SignalTrayRemoteControl()
    {
        if (!EventWaitHandle.TryOpenExisting(Brand.RemoteControlEventName(_port), out var ev)) return;
        using (ev) ev.Set();
    }

    private void SignalTrayRestart()
    {
        if (!EventWaitHandle.TryOpenExisting(Brand.TrayRestartEventName(_port), out var ev))
        {
            Log.Info("update: no tray restart listener (tray not running, older than 0.2.4, or on another port)");
            return;
        }
        using (ev) ev.Set();
        Log.Info("update: asked the tray to restart on the new version");
    }

    // ------------------------------------------------------------------ update apply / handoff (DESIGN §11.3)

    /// <summary>Validates and starts an apply in the background. Returns the HTTP status + body for POST /api/update/apply.</summary>
    /// <remarks>
    /// Applying ends the host sessions whose shell runs in this process (not in a holder), so it is refused (409, with the sessions it would end) unless
    /// <paramref name="force"/> is set; and when an AI CLI is in the middle of a turn in one of them, unless
    /// <paramref name="killWorking"/> is set too: a second, separate yes.
    /// </remarks>
    private (int Status, object Body) TryBeginApply(bool force, bool killWorking)
    {
        if (!_update.HasNewer) return (400, new { error = "no update available", update = _update.Status });
        var running = _sessions.All.Where(s => s.IsRunning && !s.SurvivesHost).Select(s => s.Snapshot()).ToList();
        int working = running.Count(s => s.AgentState == AgentStates.Working);
        var archives = _archives.ActiveNames; // a forced apply stops these too
        int stops = running.Count + archives.Count;
        object Refused(string error) => new
        {
            error,
            runningSessions = stops,
            workingAgents = working,
            sessions = running.Select(s => new { id = s.Id, title = (s.AdminDevice != null ? "관리자: " : "") + s.Title, agent = s.Agent, agentState = s.AgentState })
                .Concat(archives.Select(a => new { id = "archive", title = "압축 작업: " + a, agent = (string?)null, agentState = (string?)null })),
        };
        if (stops > 0 && !force) return (409, Refused($"{running.Count} host session(s) and {archives.Count} archive job(s) running; close them or use force"));
        if (working > 0 && !killWorking) return (409, Refused($"{working} AI session(s) are in the middle of a turn; wait for them or confirm with killWorking"));
        if (Interlocked.CompareExchange(ref _applyBusy, 1, 0) != 0) return (200, _update.Status);
        _ = Task.Run(() => ApplyFlowAsync(force));
        return (200, _update.Status);
    }

    private async Task ApplyFlowAsync(bool force)
    {
        bool handedToLoop = false;
        try
        {
            var staging = await _update.EnsureStagedAsync();
            if (staging == null) return; // state=error (or nothing newer) already recorded
            if (!force && RunningSessions() > 0)
            {
                Log.Info("update: a session started before apply; waiting for idle");
                _update.MarkReady();
                return;
            }
            _update.MarkApplying();
            Log.Info($"update: applying {_update.Status.Latest} (force={force}); releasing port {_port}");
            await Task.Delay(300); // let the apply HTTP response flush
            _handoffStaging = staging;
            _handoffForce = force;
            _handoffPending = true;
            handedToLoop = true;
            // Close WebSockets first so Kestrel's graceful stop does not wait for long-lived connections.
            await Task.WhenAll(_conns.Keys.ToList().Select(c => c.CloseAsync(1012, "host updating")));
            var app = _app;
            if (app != null) app.Lifetime.StopApplication();
        }
        catch (Exception ex)
        {
            _update.MarkError($"apply failed: {ex.Message}");
        }
        finally
        {
            if (!handedToLoop) Interlocked.Exchange(ref _applyBusy, 0);
        }
    }

    /// <summary>
    /// Runs with Kestrel stopped (port free): swap install files (old → *.old), launch the new `pkshell serve` with the same
    /// arguments, and wait until it answers /api/info with the new version. Returns true when this process should exit.
    /// On failure the new process is killed, files are restored and false is returned so listeners re-open here.
    /// </summary>
    private async Task<bool> HandoffAsync()
    {
        var staging = _handoffStaging!;
        var expected = _update.Status.Latest ?? "";
        bool success = false, released = false;
        try
        {
            // Kestrel is stopped now, so no session can start any more; re-check (one may have started during the stop).
            int running = RunningSessions();
            if (running > 0 && !_handoffForce)
            {
                Log.Info("update: a session started while stopping; re-opening listeners and waiting for idle");
                _update.MarkReady();
                return false;
            }
            // Release session files (output.vt is held open) so the new process can load the sessions directory.
            // Shells in holder processes keep running and the new process reattaches them; with force, shells running
            // in this process are terminated here.
            _archives.StopAll(); // force: half-written archives are removed before the new process looks for leftovers
            _sessions.Detach();
            released = true;
            if (running > 0) Log.Info($"update: force -> terminated {running} session(s)");

            InstallTransaction tx;
            try { tx = InstallTransaction.Apply(staging, _installDir); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                _update.MarkError($"install failed ({ex.Message}); previous files restored");
                return false;
            }
            Log.Info($"update: replaced {tx.Targets.Count} file(s) in {_installDir}; starting new host");

            Process? child = null;
            string? err;
            try
            {
                var psi = new ProcessStartInfo(_exe) { UseShellExecute = false, WorkingDirectory = Environment.CurrentDirectory };
                psi.ArgumentList.Add("serve");
                foreach (var a in _serveArgs) psi.ArgumentList.Add(a);
                ServeGc.Set(psi);
                psi.Environment[UpdateParentPidEnv] = Environment.ProcessId.ToString(System.Globalization.CultureInfo.InvariantCulture);
                child = Process.Start(psi);
                err = child == null ? "Process.Start returned null" : await WaitForNewHost(child, expected, TimeSpan.FromSeconds(30));
            }
            catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException)
            {
                err = "launch failed: " + ex.Message;
            }
            if (err == null)
            {
                Log.Info($"update: new host {expected} (pid {child!.Id}) is serving on port {_port}; exiting old process {Version}");
                child.Dispose();
                success = true;
                return true;
            }

            if (child != null)
            {
                try
                {
                    if (!child.HasExited) child.Kill(entireProcessTree: true);
                    child.WaitForExit(5000);
                }
                catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { }
                child.Dispose();
            }
            var failures = tx.Rollback();
            _update.MarkApplyFailed(expected);
            _update.MarkError($"new version {expected} failed to start ({err}); rolled back to {Version}" +
                              (failures.Count > 0 ? $"; restore problems: {string.Join("; ", failures)}" : ""));
            return false;
        }
        finally
        {
            if (!success && released) _sessions = NewSessionManager(); // keep serving: reload sessions from disk (held shells reattach)
            Interlocked.Exchange(ref _applyBusy, 0);
        }
    }

    /// <summary>Polls the new process's /api/info (pinned TLS, local token). Null = serving the expected version.</summary>
    private async Task<string?> WaitForNewHost(Process child, string expected, TimeSpan timeout)
    {
        var probe = _binds.FirstOrDefault(IPAddress.IsLoopback) ?? _binds[0];
        var handler = new SocketsHttpHandler();
        handler.SslOptions.RemoteCertificateValidationCallback = (_, c, _, _) => c != null && CertManager.Fingerprint(c) == _fp;
        using var http = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(3) };
        http.DefaultRequestHeaders.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", _localToken);
        var host = probe.AddressFamily == System.Net.Sockets.AddressFamily.InterNetworkV6 ? $"[{probe}]" : probe.ToString();
        var url = $"https://{host}:{_port}/api/info";
        var deadline = DateTime.UtcNow + timeout;
        string last = "no response";
        while (DateTime.UtcNow < deadline)
        {
            if (child.HasExited) return $"new process exited with code {child.ExitCode}";
            try
            {
                using var resp = await http.GetAsync(url);
                var body = await resp.Content.ReadAsStringAsync();
                if (resp.IsSuccessStatusCode)
                {
                    using var doc = JsonDocument.Parse(body);
                    var v = doc.RootElement.TryGetProperty("version", out var ve) ? ve.GetString() ?? "" : "";
                    if (SemVer.TryParse(v, out var got) && SemVer.TryParse(expected, out var want) && got.Equals(want)) return null;
                    return $"new process reports version '{v}', expected '{expected}'";
                }
                last = $"HTTP {(int)resp.StatusCode}";
            }
            catch (Exception ex) when (ex is HttpRequestException or TaskCanceledException or IOException or JsonException)
            {
                last = ex.Message;
            }
            await Task.Delay(300);
        }
        return $"no /api/info from new process within {timeout.TotalSeconds:0}s ({last})";
    }

    private async Task AuthMiddleware(HttpContext ctx, Func<Task> next)
    {
        var path = ctx.Request.Path;
        if (path.StartsWithSegments("/api/pair/claim")) { await next(); return; }
        bool isApi = path.StartsWithSegments("/api");
        bool isWs = path.StartsWithSegments("/ws");
        if (!isApi && !isWs)
        {
            // The browser client's page files (no token: they hold no data); anything else is 404.
            if (!await WebUi.TryServe(ctx)) ctx.Response.StatusCode = 404;
            return;
        }
        string? token = TokenAuthenticator.ParseBearer(ctx.Request.Headers.Authorization.ToString());
        if (token == null && isWs) token = ctx.Request.Query["token"].ToString();
        var auth = _auth.Authenticate(token, ctx.Connection.RemoteIpAddress);
        if (auth == null)
        {
            ctx.Response.StatusCode = 401;
            await ctx.Response.WriteAsJsonAsync(new { error = "unauthorized" });
            return;
        }
        if (auth.IsGuest && !ShareAccess.Allows(ctx.Request.Method, path.Value ?? "", auth.SharedSession!, auth.ReadOnly))
        {
            ctx.Response.StatusCode = 403;
            // Typing into the shared session while watching only, or anything outside it.
            bool typing = auth.ReadOnly && ShareAccess.Allows(ctx.Request.Method, path.Value ?? "", auth.SharedSession!, readOnly: false);
            await ctx.Response.WriteAsJsonAsync(new { error = typing ? "view-only share: watching, not typing" : "shared session only" });
            return;
        }
        ctx.Items["auth"] = auth;
        if (auth.DeviceId == null) { await next(); return; }
        _auth.Devices.Touch(auth.DeviceId);
        if (!isWs) { await next(); return; }
        try { await next(); }
        finally { _auth.Devices.Touch(auth.DeviceId); } // it was here until the socket closed
    }

    private static AuthResult AuthOf(HttpContext ctx) => (AuthResult)ctx.Items["auth"]!;

    private static IResult Json(object o, int status = 200) => Results.Json(o, Pkshell.Core.Util.Json.Options, statusCode: status);
    private static IResult Error(int status, string msg) => Results.Json(new { error = msg }, Pkshell.Core.Util.Json.Options, statusCode: status);

    private void MapApi(WebApplication app)
    {
        app.MapGet("/api/info", (HttpContext ctx) =>
        {
            var auth = AuthOf(ctx);
            if (!auth.IsGuest)
                return Json(new { name = Environment.MachineName, version = Version, fp = _fp, port = _port, hosts = PublicHosts(), update = _update.Status, agents = AgentSummary(), webUrl = WebUrl() });
            // A guest sees the shared session only: no update state (it cannot apply one), agents of that session.
            var sid = auth.SharedSession!;
            var state = TryExtPid(sid, out var spid) ? _externals.Get(spid)?.AgentState : _sessions.Get(sid)?.Snapshot().AgentState;
            return Json(new
            {
                name = Environment.MachineName, version = Version, fp = _fp, port = _port, hosts = PublicHosts(),
                agents = new { working = state == AgentStates.Working ? 1 : 0, waiting = state == AgentStates.Waiting ? 1 : 0, done = state == AgentStates.Done ? 1 : 0 },
                share = ShareJson(auth),
            });
        });

        // Long poll: events after `after` (a seq from an earlier reply), waiting up to `wait` seconds for the first one.
        // A different `epoch` than the caller remembers means the host restarted and seq started over.
        app.MapGet("/api/events", async (HttpContext ctx) =>
        {
            long after = long.TryParse(ctx.Request.Query["after"].ToString(), out var a) ? a : -1;
            int wait = int.TryParse(ctx.Request.Query["wait"].ToString(), out var w) ? Math.Clamp(w, 0, 50) : 0;
            var auth = AuthOf(ctx);
            // Finished chat answers only for an app that knows them (chats=1): an older one would show them as a session.
            bool chats = ctx.Request.Query["chats"].ToString() == "1";
            // The same for archive jobs (archives=1), and only the phone that started one is told.
            bool archives = ctx.Request.Query["archives"].ToString() == "1";
            bool Want(AgentEventDto e) => auth.IsGuest ? e.SessionId == auth.SharedSession
                : e.SessionId.StartsWith(ArchiveEventPrefix, StringComparison.Ordinal) ? archives && e.DeviceId == auth.DeviceId
                : chats || !e.SessionId.StartsWith(ChatEventPrefix, StringComparison.Ordinal);
            // First call (after < 0): only tell where the log is now, never replay old events.
            if (after < 0) return Json(new { epoch = _events.Epoch, seq = _events.LastSeq, events = new List<AgentEventDto>() });
            using var poll = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted);
            if (auth.DeviceId != null && wait > 0) _polls[poll] = auth.DeviceId;
            try
            {
                // Revoked between AuthMiddleware and registration: see HandleWs.
                if (auth.DeviceId != null && !_auth.Devices.IsActive(auth.DeviceId)) return Error(401, "unauthorized");
                var events = await _events.WaitAfterAsync(after, TimeSpan.FromSeconds(wait), poll.Token, Want);
                return Json(new { epoch = _events.Epoch, seq = _events.LastSeq, events });
            }
            catch (OperationCanceledException) when (!ctx.RequestAborted.IsCancellationRequested)
            {
                return Error(401, "unauthorized"); // the device was revoked while waiting
            }
            finally
            {
                _polls.TryRemove(poll, out _);
                if (auth.DeviceId != null) _auth.Devices.Touch(auth.DeviceId);
            }
        });

        app.MapGet("/api/update", () => Json(_update.Status));

        // PC load for the session list (host >= 0.2.105): CPU %, GPU % (busiest engine, null without GPU counters), RAM bytes.
        app.MapGet("/api/system", async () =>
        {
            var s = await _stats.ReadAsync();
            return Json(new { cpu = s.Cpu, gpu = s.Gpu, memUsed = s.MemUsed, memTotal = s.MemTotal });
        });
        // AI CLI usage (0.2.193+): Claude Code tokens today and in the estimated 5-hour block, Codex plan limits; from
        // the local transcripts only (no network), computed at most every 45 s. Not for share guests (like /api/system).
        app.MapGet("/api/usage", async () => Json(await _usage.GetAsync()));
        app.MapPost("/api/update/check", async () => Json(await _update.CheckAsync()));
        app.MapPost("/api/update/apply", async (HttpContext ctx) =>
        {
            var req = await ReadBody<ApplyRequest>(ctx);
            var auth = AuthOf(ctx);
            // Who asked matters afterwards: a forced apply ends the running sessions.
            Log.Info($"update: apply requested by {(auth.IsLocal ? "this PC (tray / psh update)" : $"device {auth.DeviceId}")} (force={req?.Force == true}, killWorking={req?.KillWorking == true})");
            var (status, body) = TryBeginApply(req?.Force == true, req?.KillWorking == true);
            return Json(body, status);
        });

        app.MapGet("/api/sessions", (HttpContext ctx) =>
        {
            var auth = AuthOf(ctx);
            if (auth.IsGuest)
            {
                // Only the shared session, without what belongs to the owner (folder deletion, web servers).
                var sid = auth.SharedSession!;
                var only = TryExtPid(sid, out var spid) ? _externals.Get(spid) : _sessions.Get(sid)?.Snapshot();
                return Json(new { sessions = only != null && (only.State == "running" || only.Kind == "external") ? new[] { only } : Array.Empty<SessionDto>() });
            }
            var list = _sessions.All.Select(s => s.Snapshot())
                .OrderByDescending(s => s.State == "running").ThenByDescending(s => s.LastActivity, StringComparer.Ordinal)
                .ToList();
            var externals = _externals.List();
            _recent.Observe(externals);
            list.AddRange(externals);
            list.AddRange(_recent.Closed());
            KeepListed(list, all: ctx.Request.Query["all"].ToString() == "1" || ExternalConsoles.IncludeAll);
            var roots = ProjectStore.Load(_home).Roots;
            if (roots.Count > 0)
            {
                foreach (var s in list)
                    s.FolderDeletable = s.Kind != "external" && ProjectFolders.WhyNotDeletable(roots, s.Cwd) == null;
            }
            // Project web servers (dev servers started in the session's folder): a globe on the phone's card.
            var listeners = Pkshell.Core.Projects.WebServers.Listeners(_port);
            foreach (var s in list)
            {
                if (s.State != "running" && s.Kind != "external") continue;
                var ports = Pkshell.Core.Projects.WebServers.Pages(Pkshell.Core.Projects.WebServers.For(s.Cwd, listeners));
                s.WebPorts = ports.Count > 0 ? ports : null;
            }
            foreach (var s in list)
                if (s.State == "running" || s.Kind == "external") s.Shares = ShareCount(s.Id);
            // Git branch of each folder (from .git / HEAD, cached a few seconds): shown on the card; worktrees can be cleaned up.
            foreach (var s in list)
            {
                if (GitWorktrees.CachedHead(s.Cwd) is not { } head) continue;
                s.Branch = head.Branch;
                s.Worktree = head.Worktree;
            }
            return Json(new { sessions = list, favorites = Favorites.Load(_home), recentClean = true });
        });

        // Starred project folders: shown above 최근 on the phone app and the web app.
        app.MapPost("/api/favorites", async (HttpContext ctx) =>
        {
            var req = await ReadBody<FavoriteRequest>(ctx);
            var cwd = req?.Cwd?.Trim() ?? "";
            if (cwd.Length == 0 || cwd.Length > 1024) return Error(400, "cwd required");
            var list = Favorites.Set(_home, cwd, req?.On != false);
            Log.Info($"favorite {(req?.On != false ? "added" : "removed")}: {cwd} by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { favorites = list });
        });

        app.MapGet("/api/sessions/{id}", (string id) =>
        {
            if (TryExtPid(id, out var pid))
            {
                var ext = _externals.Get(pid);
                return ext != null ? Json(ext) : Error(404, "session not found");
            }
            var s = _sessions.Get(id);
            return s != null ? Json(s.Snapshot()) : Error(404, "session not found");
        });

        // The screen as the host reads it for the agent state: plain text rows (to check what a prompt looked like).
        app.MapGet("/api/sessions/{id}/screen", (string id) =>
        {
            string? text = TryExtPid(id, out var pid) ? _externals.ScreenText(pid) : _sessions.Get(id)?.ScreenText();
            return text != null ? Results.Text(text, "text/plain", Encoding.UTF8) : Error(404, "session not found (or a console that is not being read)");
        });

        // Chat view (0.2.192+): the AI CLI's conversation from its own transcript file, read incrementally.
        // before = "<key>:<offset>": the messages above that place (0.2.226+), for going to an old question.
        app.MapGet("/api/sessions/{id}/chat", (HttpContext ctx, string id, string? since, string? before) =>
        {
            // A guest sees what the shared screen shows: the end of the conversation, not a way back through it.
            if (before != null && AuthOf(ctx).IsGuest) return Error(403, "공유받은 세션에서는 이전 대화를 볼 수 없습니다");
            if (SessionTranscript(id, out var match) is { } refused) return refused;
            var t = match.Transcript!;
            if (before != null)
            {
                if (before.LastIndexOf(':') is not (int cut and > 0) || !long.TryParse(before[(cut + 1)..], out var end) || end < 0) return Error(400, "before must be <transcript>:<offset>");
                if (before[..cut] != t.Key) return Error(409, "the session shows another conversation now");
                try
                {
                    var older = AgentChat.ReadBefore(t.Path, t.Format, end);
                    return Json(new { status = "ok", agent = match.Agent, transcript = t.Key, start = older.Start, messages = older.Messages });
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    return Json(new { status = "unknown", agent = match.Agent, reason = "cannot read the conversation: " + ex.Message });
                }
            }

            // since = "<key>:<offset>" from the previous answer; another key (a new conversation) starts over.
            long? from = null;
            if (since is { Length: > 0 } && since.LastIndexOf(':') is int colon and > 0
                && since[..colon] == t.Key && long.TryParse(since[(colon + 1)..], out var off) && off >= 0) from = off;
            ChatChunk chunk;
            try { chunk = AgentChat.Read(t.Path, t.Format, from); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Json(new { status = "unknown", agent = match.Agent, reason = "cannot read the conversation: " + ex.Message });
            }
            return Json(new
            {
                status = "ok", agent = match.Agent, transcript = t.Key, reset = from == null,
                cursor = $"{t.Key}:{chunk.Next}", more = chunk.More, messages = chunk.Messages,
            });
        });

        // The code in the recent answers as written (0.2.242+): what a tap or a selection on the wrapped screen stands for.
        // From the same part of the conversation as the chat view, so a guest may ask too. since = the last answer's cursor.
        app.MapGet("/api/sessions/{id}/code", (string id, string? since) =>
        {
            if (SessionTranscript(id, out var match) is { } refused) return refused;
            var t = match.Transcript!;
            try
            {
                var cursor = $"{t.Key}:{new FileInfo(t.Path).Length}";
                if (since == cursor) return Json(new { status = "ok", cursor, same = true });
                return Json(new { status = "ok", cursor, same = false, code = AgentCode.Of(AgentChat.Read(t.Path, t.Format, null).Messages) });
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Json(new { status = "unknown", agent = match.Agent, reason = "cannot read the conversation: " + ex.Message });
            }
        });

        // A command from this session's AI, confirmed on the phone (0.2.242+): a new session in the same folder runs it.
        // Its own route, so an older PC answers 404. Guests never get here (ShareAccess has no such path).
        app.MapPost("/api/sessions/{id}/run", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<RunCommandRequest>(ctx);
            string? cwd;
            if (TryExtPid(id, out var ext)) { if (_externals.Get(ext) is not { } e) return Error(404, "세션이 없습니다"); cwd = e.Cwd; }
            else if (_sessions.Get(id) is { } from) cwd = from.Snapshot().Cwd;
            else return Error(404, "세션이 없습니다");
            try
            {
                var s = _sessions.RunCommand(req?.Command, req?.Shell, cwd, req?.Cols, req?.Rows);
                Log.Info($"command from {id} runs in session {s.Id} ({s.Snapshot().Shell}) by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(s.Snapshot());
            }
            catch (BatchRunException ex) { return Error(ex.Status, ex.Message); }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"command from {id} failed to start: {ex.Message}");
                return Error(500, "셸을 시작하지 못했습니다: " + ex.Message);
            }
        });

        // 내 질문 (0.2.226+): everything the person asked in this conversation, from its beginning. The first read of a
        // very long one takes several calls (more = true, percent). Guests are refused by ShareAccess (not in its list).
        app.MapGet("/api/sessions/{id}/questions", (string id) =>
        {
            if (SessionTranscript(id, out var match) is { } refused) return refused;
            var t = match.Transcript!;
            try
            {
                var q = _questions.Read(t, QuestionBudget);
                return Json(new { status = "ok", agent = match.Agent, transcript = t.Key, more = !q.Done, percent = q.Percent, questions = q.Questions });
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Json(new { status = "unknown", agent = match.Agent, reason = "cannot read the conversation: " + ex.Message });
            }
        });

        // Quick reply without opening the terminal (notification buttons): text typed into the session, optional Enter.
        app.MapPost("/api/sessions/{id}/input", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<InputRequest>(ctx);
            var text = req?.Text ?? "";
            bool enter = req?.Enter == true;
            if ((text.Length == 0 && !enter) || text.Length > 4000) return Error(400, "text must be 0..4000 characters (or enter)");
            Func<byte[], bool> write;
            if (TryExtPid(id, out var pid)) write = d => _externals.TryWriteInput(pid, d);
            else
            {
                var s = _sessions.Get(id);
                if (s == null || !s.IsRunning) return Error(404, "session not found");
                write = d => { s.WriteInput(d); return true; };
            }
            if (text.Length > 0 && !write(Encoding.UTF8.GetBytes(text))) return Error(404, "session not found");
            if (enter)
            {
                // Enter goes separately, a moment later: a TUI reading "text + CR" in one chunk takes it for a paste and
                // keeps the line break instead of submitting.
                if (text.Length > 0) await Task.Delay(150);
                if (!write(Encoding.UTF8.GetBytes("\r"))) return Error(404, "session not found");
            }
            return Results.NoContent();
        });

        // Answer the prompt the agent waits on (0.2.195+, the permission buttons): only the prompt the phone was shown
        // (its id), only while the screen still shows it; claimed under the session lock, so a second answer is refused.
        // Guests are refused by ShareAccess (not in its list).
        app.MapPost("/api/sessions/{id}/answer", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<AnswerRequest>(ctx);
            if (req == null || string.IsNullOrEmpty(req.PromptId) || req.Option < 0) return Error(400, "promptId and option are required");
            PromptOptionDto? picked;
            PromptAnswerRefusal refusal;
            Func<byte[], bool> write;
            if (TryExtPid(id, out var pid))
            {
                picked = _externals.ClaimPromptAnswer(pid, req.PromptId, req.Option, out refusal);
                write = d => _externals.TryWriteInput(pid, d);
            }
            else
            {
                var s = _sessions.Get(id);
                if (s == null || !s.IsRunning) return Error(404, "session not found");
                picked = s.ClaimPromptAnswer(req.PromptId, req.Option, out refusal);
                write = d => { s.WriteInput(d); return true; };
            }
            var who = AuthOf(ctx).DeviceId ?? "local";
            if (picked == null)
            {
                Log.Info($"answer {id} by {who}: refused ({refusal}, prompt {req.PromptId}, option {req.Option})");
                return Json(new
                {
                    error = refusal switch
                    {
                        PromptAnswerRefusal.ScreenChanged => "화면이 바뀌어 보내지 않았습니다. 세션을 열어 확인하세요",
                        PromptAnswerRefusal.NoSuchOption => "없는 선택지입니다",
                        _ => "이미 답했거나 더 이상 묻지 않는 질문이라 보내지 않았습니다",
                    },
                    reason = refusal switch
                    {
                        PromptAnswerRefusal.ScreenChanged => "screen-changed",
                        PromptAnswerRefusal.NoSuchOption => "no-such-option",
                        _ => "not-waiting",
                    },
                }, 409);
            }
            Log.Info($"answer {id} by {who}: option {req.Option} \"{picked.Label}\" (prompt {req.PromptId})");
            if (picked.Key.Length > 0 && !write(Encoding.UTF8.GetBytes(picked.Key))) return Error(404, "session not found");
            if (picked.Enter)
            {
                if (picked.Key.Length > 0) await Task.Delay(150);
                if (!write(Encoding.UTF8.GetBytes("\r"))) return Error(404, "session not found");
            }
            return Results.NoContent();
        });

        app.MapPost("/api/sessions", async (HttpContext ctx) =>
        {
            var req = await ReadBody<CreateSessionRequest>(ctx) ?? new CreateSessionRequest();
            if (!string.IsNullOrWhiteSpace(req.Cwd) && !req.Cwd.StartsWith('/') && !Directory.Exists(req.Cwd))
                return Error(400, $"폴더가 없습니다: {req.Cwd}");
            Pkshell.Core.Projects.ProjectAgent? agent = null;
            if (!string.IsNullOrWhiteSpace(req.Agent))
            {
                agent = ProjectStore.DetectAgents().FirstOrDefault(a => string.Equals(a.Id, req.Agent, StringComparison.OrdinalIgnoreCase));
                if (agent == null) return Error(400, "PC에서 선택한 AI CLI를 찾을 수 없습니다");
            }
            // One AI session per folder: an AI CLI already open there (PocketShell's or a PC console) is opened instead.
            if (agent != null && OpenAgentSessionIn(req.Cwd) is { } open)
            {
                Log.Info($"new {agent.Id} session in {req.Cwd}: {open.Id} is already open there, reused (by {AuthOf(ctx).DeviceId ?? "local"})");
                return Json(open);
            }
            try
            {
                var s = _sessions.Create(req);
                if (agent != null)
                {
                    s.WriteWhenSized(Encoding.UTF8.GetBytes(agent.Command + "\r")); // once the phone / PC tab sizes settle
                    Log.Info($"session {s.Id}: started {agent.Id} in {req.Cwd} by {AuthOf(ctx).DeviceId ?? "local"}");
                }
                return Json(s.Snapshot());
            }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"create session failed: {ex.Message}");
                return Error(400, ex.Message);
            }
        });

        app.MapGet("/api/projects", () =>
        {
            var settings = ProjectStore.Load(_home);
            return Json(new
            {
                roots = settings.Roots,
                isDefault = settings.IsDefault, // no folder set in the tray: Documents
                agents = ProjectStore.DetectAgents().Select(a => new { id = a.Id, name = a.Name }),
            });
        });

        // New project: <root>\<name> folder (created if missing) + a host session there running the chosen AI CLI.
        app.MapPost("/api/projects", async (HttpContext ctx) =>
        {
            var req = await ReadBody<CreateProjectRequest>(ctx) ?? new CreateProjectRequest();
            var settings = ProjectStore.Load(_home);
            if (settings.Roots.Count == 0) return Error(400, "PC 앱(트레이)에서 프로젝트 폴더를 먼저 추가하세요");
            var root = ProjectStore.FindRoot(settings, req.Root);
            if (root == null) return Error(400, "등록된 프로젝트 폴더가 아닙니다");
            if (!Directory.Exists(root)) return Error(400, $"프로젝트 폴더가 없습니다: {root}");
            var name = req.Name ?? "";
            var invalid = ProjectStore.ValidateName(name);
            if (invalid != null) return Error(400, invalid);
            var agent = ProjectStore.DetectAgents().FirstOrDefault(a => string.Equals(a.Id, req.Agent, StringComparison.OrdinalIgnoreCase));
            if (agent == null) return Error(400, "PC에서 선택한 AI CLI를 찾을 수 없습니다");

            var dir = Path.Combine(root, name);
            bool existed = Directory.Exists(dir);
            if (existed && OpenAgentSessionIn(dir) is { } open)
            {
                Log.Info($"project: {dir} already has {open.Id} open, reused (by {AuthOf(ctx).DeviceId ?? "local"})");
                return Json(open);
            }
            try
            {
                if (!existed)
                {
                    if (NewFolder.Create(dir)) _created.Add(dir, "project"); // 최근 정리 may recycle what PocketShell made itself
                    else if (!Directory.Exists(dir)) return Error(400, $"같은 이름의 파일이 있습니다: {dir}");
                    else existed = true;
                }
                var s = _sessions.Create(new CreateSessionRequest { Cwd = dir, Title = name, Cols = req.Cols, Rows = req.Rows });
                s.WriteWhenSized(Encoding.UTF8.GetBytes(agent.Command + "\r")); // once the phone / PC tab sizes settle
                Log.Info($"project: {(existed ? "opened" : "created")} {dir} with {agent.Id} (session {s.Id}) by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(s.Snapshot());
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"project create failed ({dir}): {ex.Message}");
                return Error(400, ex.Message);
            }
        });

        // Parallel task (0.2.193+): `git worktree add -b <task> <repo>-<task> HEAD` beside the repository of `cwd`, then
        // a host session there running the chosen AI CLI. Uncommitted changes stay in the original folder.
        app.MapPost("/api/worktrees", async (HttpContext ctx) =>
        {
            var req = await ReadBody<WorktreeRequest>(ctx) ?? new WorktreeRequest();
            var cwd = req.Cwd?.Trim() ?? "";
            if (cwd.Length == 0 || cwd.StartsWith('/') || !Directory.Exists(cwd)) return Error(400, $"폴더가 없습니다: {cwd}");
            var (slug, why) = GitWorktrees.Slug(req.Name);
            if (slug == null) return Error(400, why ?? "작업 이름을 확인하세요");
            var agent = ProjectStore.DetectAgents().FirstOrDefault(a => string.Equals(a.Id, req.Agent, StringComparison.OrdinalIgnoreCase));
            if (agent == null) return Error(400, "PC에서 선택한 AI CLI를 찾을 수 없습니다");
            var by = AuthOf(ctx).DeviceId ?? "local";
            string path;
            try { path = await Task.Run(() => GitWorktrees.Add(ProcessGitRunner.Instance, cwd, slug)); }
            catch (WorktreeException ex)
            {
                Log.Warn($"worktree {slug} from {cwd} failed (by {by}): {ex.Message}");
                return Error(ex.Status, ex.Message);
            }
            GitWorktrees.Forget(path);
            Log.Info($"worktree: added {path} (branch {slug}) from {cwd} by {by}");
            try
            {
                var s = _sessions.Create(new CreateSessionRequest { Cwd = path, Title = Path.GetFileName(path), Cols = req.Cols, Rows = req.Rows });
                s.WriteWhenSized(Encoding.UTF8.GetBytes(agent.Command + "\r")); // once the phone / PC tab sizes settle
                Log.Info($"worktree: session {s.Id} with {agent.Id} in {path}");
                return Json(s.Snapshot());
            }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"worktree session failed ({path}): {ex.Message}");
                return Error(400, $"worktree는 만들었지만 세션을 시작하지 못했습니다: {ex.Message}");
            }
        });

        // Removes a linked worktree once nothing runs there: `git worktree remove` without --force (git refuses one with
        // changes or untracked files; its message is passed on). The branch is kept.
        app.MapPost("/api/worktrees/remove", async (HttpContext ctx) =>
        {
            var req = await ReadBody<WorktreeRequest>(ctx);
            var cwd = req?.Cwd?.Trim() ?? "";
            if (GitWorktrees.Head(cwd) is not { Worktree: true } head) return Error(400, $"git worktree 폴더가 아닙니다: {cwd}");
            var top = head.Top;
            var users = _sessions.All.Where(s => s.IsRunning).Select(s => s.Snapshot())
                .Concat(_externals.List())
                .Where(s => ProjectFolders.IsInside(top, s.Cwd))
                .Select(s => s.Title.Length > 0 ? s.Title : s.Id).ToList();
            if (users.Count > 0) return Error(409, $"이 worktree를 쓰는 세션이 있습니다: {string.Join(", ", users)}. 먼저 종료하세요");
            var by = AuthOf(ctx).DeviceId ?? "local";
            try { await Task.Run(() => GitWorktrees.Remove(ProcessGitRunner.Instance, top)); }
            catch (WorktreeException ex)
            {
                Log.Warn($"worktree remove {top} refused (by {by}): {ex.Message}");
                return Error(ex.Status, ex.Message);
            }
            GitWorktrees.Forget(cwd);
            GitWorktrees.Forget(top);
            Log.Info($"worktree: removed {top} (branch {head.Branch} kept) by {by}");
            return Json(new { removed = top, branch = head.Branch });
        });

        app.MapPost("/api/sessions/{id}/resume", (string id) =>
        {
            if (id.StartsWith(RecentExternals.IdPrefix, StringComparison.Ordinal)) return ResumeRecent(id);
            var s = _sessions.Get(id);
            if (s == null) return Error(404, "session not found");
            if (s.IsRunning) return Error(409, "session is running; only history sessions can be resumed");
            try { return Json(_sessions.Resume(id).Snapshot()); }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"resume {id} failed: {ex.Message}");
                return Error(400, ex.Message);
            }
        });

        // Ends a live session and keeps its record: a host session moves to 최근 (reopen continues it); for a console
        // opened on the PC the shell and everything started from it is terminated.
        app.MapPost("/api/sessions/{id}/end", async (HttpContext ctx, string id) =>
        {
            var by = AuthOf(ctx).DeviceId ?? "local";
            if (TryExtPid(id, out var pid))
            {
                if (_externals.Get(pid) == null) return Error(404, "session not found");
                var err = await Task.Run(() => EndExternal(pid));
                if (err != null) return Error(409, err);
                Log.Info($"external console {pid} ended by {by}");
                return Results.NoContent();
            }
            var ended = await Task.Run(() => _sessions.End(id));
            if (ended == null) return Error(404, "session not found");
            if (ended == false) return Error(409, "세션이 실행 중이 아니거나 5초 안에 종료되지 않았습니다");
            Log.Info($"session {id} ended by {by}");
            return Results.NoContent();
        });

        // ?folder=1 (apps before 0.2.224, web): the whole project instead, as /api/folders/delete.
        app.MapDelete("/api/sessions/{id}", async (HttpContext ctx, string id, string? folder) =>
        {
            if (TryExtPid(id, out _)) return Error(400, "external sessions cannot be deleted");
            var by = AuthOf(ctx).DeviceId ?? "local";
            bool recent = id.StartsWith(RecentExternals.IdPrefix, StringComparison.Ordinal);
            if (folder == "1")
            {
                var cwd = recent ? _recent.Get(id)?.Cwd : _sessions.Get(id)?.Snapshot().Cwd;
                return cwd == null ? Error(404, "session not found") : await DeleteFolderAsync(cwd, by);
            }
            if (recent)
            {
                if (!_recent.Remove(id)) return Error(404, "session not found");
                Log.Info($"recent {id} deleted by {by}");
            }
            else
            {
                // A running session is terminated and its history removed (waits for the shell to exit).
                if (!await Task.Run(() => _sessions.Delete(id))) return Error(404, "session not found");
                Log.Info($"session {id} deleted by {by}");
            }
            return Results.NoContent();
        });

        // Browser web view (WebForward): the PC's localhost web pages, and opening one through its own HTTPS port.
        app.MapGet("/api/web/ports", () =>
        {
            var ports = WebServers.PagesOnly(WebServers.Listeners(_port).Select(l => l.Port).Distinct().OrderBy(p => p));
            return Json(new { ports });
        });
        app.MapPost("/api/web/open", async (HttpContext ctx) =>
        {
            if (_web == null) return Error(503, "starting");
            int target;
            try
            {
                using var doc = await JsonDocument.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted);
                target = doc.RootElement.TryGetProperty("port", out var p) && p.TryGetInt32(out var v) ? v : 0;
            }
            catch (JsonException) { return Error(400, "bad json"); }
            if (target is < 1 or > 65535 || target == _port) return Error(400, "port 1-65535");
            int port;
            try { port = await _web.OpenAsync(target); }
            catch (IOException ex) { return Error(500, ex.Message); }
            var secret = _web.SecretFor(AuthOf(ctx).DeviceId ?? "local");
            ctx.Response.Cookies.Append(WebForward.CookieName, secret, new CookieOptions
            {
                Path = "/", Secure = true, HttpOnly = true, SameSite = SameSiteMode.Lax, IsEssential = true,
            });
            Log.Info($"web view localhost:{target} (port {port}) by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { target, port });
        });

        // Phone → PC clipboard image; the phone then sends Alt+V (ESC v) on the session so Claude Code attaches it.
        app.MapPost("/api/clipboard/image", async (HttpContext ctx) =>
        {
            var image = await ClipboardImage.ReadBodyAsync(ctx.Request.Body, ctx.RequestAborted);
            if (image == null) return Error(413, $"image larger than {ClipboardImage.MaxBytes >> 20} MB");
            if (image.Length == 0) return Error(400, "empty body");
            var err = await Task.Run(() => ClipboardImage.Set(image));
            if (err != null)
            {
                if (err.StartsWith("not a supported", StringComparison.Ordinal)) return Error(400, err);
                if (ClipboardImage.IsSessionLocked())
                {
                    Log.Warn("clipboard: pc locked");
                    return Results.Json(new { error = "PC 화면이 잠겨 있음. PC에서 로그인(잠금 해제) 필요", code = "pc_locked" }, Pkshell.Core.Util.Json.Options, statusCode: 423);
                }
                if (ctx.Request.Query["fallback"] != "1") return Error(503, err);
                // PC clipboard unusable: keep the image as a file; the phone types its path into the session.
                try
                {
                    var saved = ClipboardImage.SaveTemp(image);
                    Log.Info($"clipboard: unavailable, image saved as file {saved} ({image.Length} bytes) by {AuthOf(ctx).DeviceId ?? "local"}");
                    return Json(new { ok = true, bytes = image.Length, path = saved, clipboard = false });
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    return Error(503, err + " / " + ex.Message);
                }
            }
            Log.Info($"clipboard: image set ({image.Length} bytes) by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { ok = true, bytes = image.Length });
        });

        // Phone app update over the LAN (DESIGN.md §11.4): the APK shipped next to psh.exe in the release zip.
        // 의견 보내기: one JSON file per report, in the shared OneDrive apppatch folder when this PC syncs it.
        app.MapPost("/api/feedback", async (HttpContext ctx) =>
        {
            var auth = AuthOf(ctx);
            if (auth.IsGuest) return Error(403, "공유받은 세션에서는 보낼 수 없습니다");
            var limit = ctx.Features.Get<Microsoft.AspNetCore.Http.Features.IHttpMaxRequestBodySizeFeature>();
            if (limit is { IsReadOnly: false }) limit.MaxRequestBodySize = Feedback.MaxRequestBytes;
            var req = await ReadBody<FeedbackRequest>(ctx) ?? new FeedbackRequest();
            var invalid = Feedback.Validate(req);
            if (invalid != null) return Error(400, invalid);
            var deviceName = auth.DeviceId == null ? null : _auth.Devices.List().FirstOrDefault(d => d.Id == auth.DeviceId)?.Name;
            try
            {
                var (file, shared) = Feedback.Save(_home, req, Version, auth.DeviceId, deviceName);
                Log.Info($"feedback: {req.Category} ({req.Images?.Count ?? 0} images) from {deviceName ?? auth.DeviceId ?? "local"} -> {file}");
                return Json(new { saved = true, shared, file = Path.GetFileName(file) });
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                Log.Error($"feedback save failed: {ex.Message}");
                return Error(500, "의견을 저장하지 못했습니다: " + ex.Message);
            }
        });

        app.MapGet("/api/app/android", () =>
        {
            var apk = Pkshell.Core.Update.AndroidApk.Find(AppContext.BaseDirectory);
            if (apk == null) return Error(404, "이 PC 서버에는 폰 앱 설치 파일이 없습니다. PC 서버를 업데이트하세요");
            return Json(new { version = apk.Version, name = apk.Name, size = apk.Size, sha256 = apk.Sha256 });
        });
        app.MapGet("/api/app/android/apk", () =>
        {
            var apk = Pkshell.Core.Update.AndroidApk.Find(AppContext.BaseDirectory);
            if (apk == null) return Error(404, "이 PC 서버에는 폰 앱 설치 파일이 없습니다. PC 서버를 업데이트하세요");
            return Results.File(apk.Path, "application/vnd.android.package-archive", apk.Name, enableRangeProcessing: true);
        });

        // Phone PC browser start ("내 PC"): well-known folders, project folders and drives.
        app.MapGet("/api/drives", () => Json(new { places = ProjectFiles.Places(ProjectStore.Load(_home).Roots) }));

        // Phone project file browser (DESIGN.md §4): list / download / upload by absolute PC path.
        app.MapGet("/api/files", (string? path) =>
        {
            var dir = ProjectFiles.Normalize(path);
            if (dir == null) return Error(400, "절대 경로가 필요합니다");
            try { return Json(ProjectFiles.List(dir)); }
            catch (DirectoryNotFoundException) { return Error(404, $"폴더가 없습니다: {dir}"); }
            catch (UnauthorizedAccessException) { return Error(403, $"접근 권한이 없습니다: {dir}"); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        // 탐색기 찾기 (0.2.202+): file names in the folder and all its subfolders (capped, time-limited). Guests are
        // refused by ShareAccess (not in its list), like the rest of /api/files.
        app.MapGet("/api/files/search", (string? path, string? q, HttpContext ctx) =>
        {
            var dir = ProjectFiles.Normalize(path);
            if (dir == null) return Error(400, "절대 경로가 필요합니다");
            if (string.IsNullOrWhiteSpace(q)) return Error(400, "검색어가 필요합니다");
            try { return Json(FileSearch.Search(dir, q, ctx.RequestAborted)); }
            catch (OperationCanceledException) { return Results.StatusCode(499); } // the phone moved on (new query)
            catch (DirectoryNotFoundException) { return Error(404, $"폴더가 없습니다: {dir}"); }
            catch (UnauthorizedAccessException) { return Error(403, $"접근 권한이 없습니다: {dir}"); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        // Uncommitted changes of the project the folder is in (0.2.96+): read-only git status / diff.
        app.MapGet("/api/git", (string? path) =>
        {
            var dir = ProjectFiles.Normalize(path);
            if (dir == null) return Error(400, "절대 경로가 필요합니다");
            try { return Json(GitChanges.Status(dir)); }
            catch (GitException ex) { return Error(ex.Status, ex.Message); }
        });

        app.MapGet("/api/git/diff", (string? path, string? file, string? untracked) =>
        {
            var dir = ProjectFiles.Normalize(path);
            if (dir == null || string.IsNullOrWhiteSpace(file)) return Error(400, "path(절대 경로)와 file이 필요합니다");
            try { return Json(GitChanges.Diff(dir, file, untracked == "1")); }
            catch (GitException ex) { return Error(ex.Status, ex.Message); }
            catch (UnauthorizedAccessException) { return Error(403, "접근 권한이 없습니다: " + file); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        app.MapGet("/api/files/content", (string? path) =>
        {
            var file = ProjectFiles.Normalize(path);
            if (file == null) return Error(400, "절대 경로가 필요합니다");
            if (!File.Exists(file)) return Error(404, $"파일이 없습니다: {file}");
            // Range requests (206 / 416) let the phone's video player stream and seek without downloading the whole file.
            return Results.File(file, ProjectFiles.ContentType(file), Path.GetFileName(file), enableRangeProcessing: true);
        });

        app.MapPost("/api/files/upload", async (HttpContext ctx, string? dir, string? name, string? overwrite) =>
        {
            var folder = ProjectFiles.Normalize(dir);
            if (folder == null) return Error(400, "절대 경로가 필요합니다");
            var invalid = ProjectFiles.ValidateName(name);
            if (invalid != null || name == null) return Error(400, invalid ?? "파일 이름이 없습니다");
            var limit = ctx.Features.Get<Microsoft.AspNetCore.Http.Features.IHttpMaxRequestBodySizeFeature>();
            if (limit is { IsReadOnly: false }) limit.MaxRequestBodySize = ProjectFiles.MaxUploadBytes;
            try
            {
                var saved = await ProjectFiles.SaveAsync(folder, name, ctx.Request.Body, overwrite == "1", ctx.RequestAborted);
                var size = new FileInfo(saved).Length;
                _chatRunner.NoteUserFile(saved);
                Log.Info($"files: uploaded {saved} ({size} bytes) by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(new { path = saved, size });
            }
            catch (FileExistsException ex) { return Error(409, ex.Message); }
            catch (DirectoryNotFoundException) { return Error(404, $"폴더가 없습니다: {folder}"); }
            catch (InvalidDataException ex) { return Error(413, ex.Message); }
            catch (UnauthorizedAccessException) { return Error(403, $"쓰기 권한이 없습니다: {folder}"); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        // Text edit from the phone's file viewer (0.2.196+): conflict check against the loaded version, atomic replace.
        // Guests never get here (ShareAccess has no PUT).
        app.MapPut("/api/files/content", async (HttpContext ctx, string? path, string? expected, string? force) =>
        {
            var file = ProjectFiles.Normalize(path);
            if (file == null) return Error(400, "절대 경로가 필요합니다");
            var buf = new MemoryStream();
            var chunk = new byte[81920];
            int n;
            while ((n = await ctx.Request.Body.ReadAsync(chunk, ctx.RequestAborted)) > 0)
            {
                buf.Write(chunk, 0, n);
                if (buf.Length > TextFileEdit.MaxBytes) return Error(413, $"{TextFileEdit.MaxBytes >> 20} MB보다 큰 파일은 편집할 수 없습니다");
            }
            bool overwrite = force == "1";
            var who = AuthOf(ctx).DeviceId ?? "local";
            try
            {
                var r = TextFileEdit.Write(file, buf.ToArray(), expected, overwrite);
                _chatRunner.NoteUserFile(file);
                Log.Info($"files: edited {file} ({r.Size} bytes{(overwrite ? ", overwrite after conflict" : "")}) by {who}");
                return Json(r);
            }
            catch (FileChangedException ex)
            {
                Log.Info($"files: edit of {file} refused, changed since loaded (by {who})");
                return Json(new { error = ex.Message, code = "changed", sha256 = ex.CurrentSha256 }, 409);
            }
            catch (ArgumentException ex) { return Error(400, ex.Message); }
            catch (FileNotFoundException ex) { return Error(404, ex.Message); }
            catch (DirectoryNotFoundException) { return Error(404, $"폴더가 없습니다: {file}"); }
            catch (InvalidDataException ex) { return Error(413, ex.Message); }
            catch (UnauthorizedAccessException) { return Error(403, $"쓰기 권한이 없습니다(읽기 전용?): {file}"); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        // A tapped .bat / .cmd (0.2.235+): a new PowerShell session in its folder that runs it. Its own route, so an older
        // PC answers 404 instead of opening an empty session. Guests never get here (ShareAccess has no such path).
        app.MapPost("/api/files/run", async (HttpContext ctx) =>
        {
            var req = await ReadBody<RunFileRequest>(ctx);
            try
            {
                var s = _sessions.RunBatch(req?.Path ?? "", req?.Cols, req?.Rows);
                Log.Info($"files: running {req?.Path} in session {s.Id} by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(s.Snapshot());
            }
            catch (BatchRunException ex) { return Error(ex.Status, ex.Message); }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"files: run {req?.Path} failed: {ex.Message}");
                return Error(400, ex.Message);
            }
        });

        // Phone file browser Explorer basics: copy / move / delete (Recycle Bin) / rename / new folder.
        app.MapPost("/api/files/op", async (HttpContext ctx) =>
        {
            var req = await ReadBody<FileOpRequest>(ctx);
            if (req == null) return Error(400, "요청 본문이 없습니다");
            var paths = (req.Paths ?? []).Select(ProjectFiles.Normalize).ToList();
            if (paths.Any(p => p == null)) return Error(400, "절대 경로가 필요합니다");
            var sources = paths.Select(p => p!).ToList();
            var who = AuthOf(ctx).DeviceId ?? "local";
            try
            {
                switch (req.Op)
                {
                    case "copy" or "move":
                    {
                        var dest = ProjectFiles.Normalize(req.Dest);
                        if (dest == null) return Error(400, "대상 폴더 경로가 필요합니다");
                        if (sources.Count == 0) return Error(400, "항목이 없습니다");
                        var r = req.Op == "copy" ? FileOps.Copy(sources, dest) : FileOps.Move(sources, dest);
                        r.Paths.ForEach(_chatRunner.NoteUserFile);
                        Log.Info($"files: {req.Op} {r.Done}/{sources.Count} to {dest} by {who}");
                        return Json(r);
                    }
                    case "delete":
                    {
                        if (sources.Count == 0) return Error(400, "항목이 없습니다");
                        var r = FileOps.Delete(sources, Pkshell.Core.Projects.RecycleBin.Send);
                        Log.Info($"files: recycled {r.Done}/{sources.Count} by {who}: {string.Join(", ", r.Paths)}");
                        return Json(r);
                    }
                    case "rename":
                    {
                        if (sources.Count != 1) return Error(400, "이름을 바꿀 항목 하나가 필요합니다");
                        var invalid = ProjectFiles.ValidateName(req.Name);
                        if (invalid != null || req.Name == null) return Error(400, invalid ?? "이름이 없습니다");
                        var to = FileOps.Rename(sources[0], req.Name);
                        Log.Info($"files: renamed {sources[0]} -> {to} by {who}");
                        return Json(new FileOpResult(1, [to], []));
                    }
                    case "mkdir":
                    {
                        var dest = ProjectFiles.Normalize(req.Dest);
                        if (dest == null) return Error(400, "대상 폴더 경로가 필요합니다");
                        if (!string.IsNullOrWhiteSpace(req.Name) && ProjectFiles.ValidateName(req.Name) is { } bad) return Error(400, bad);
                        var made = FileOps.MakeDir(dest, req.Name);
                        _created.Add(made, "folder");
                        Log.Info($"files: new folder {made} by {who}");
                        return Json(new FileOpResult(1, [made], []));
                    }
                    default:
                        return Error(400, $"모르는 작업입니다: {req.Op}");
                }
            }
            catch (FileExistsException ex) { return Error(409, ex.Message); }
            catch (FileNotFoundException ex) { return Error(404, ex.Message); }
            catch (DirectoryNotFoundException ex) { return Error(404, $"폴더가 없습니다: {ex.Message}"); }
            catch (UnauthorizedAccessException) { return Error(403, "접근 권한이 없습니다"); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        // Scheduled tasks (DESIGN §15). Guests never get here (not in ShareAccess).
        object ScheduleView(ScheduleEntry e)
        {
            var next = e.Enabled ? ScheduleMath.Next(e, DateTime.Now) : null;
            return new
            {
                e.Id, e.Name, e.Folder, e.Agent, e.Prompt, e.Kind, e.At, e.Time, e.Enabled, e.TimeoutMinutes, e.CreatedAt,
                next = next?.ToString(ScheduleMath.AtFormat, System.Globalization.CultureInfo.InvariantCulture),
                running = _scheduleRunner.IsRunning(e.Id),
                last = _schedules.Runs(e.Id).FirstOrDefault(),
            };
        }

        app.MapGet("/api/schedules", () => Json(new { entries = _schedules.List().Select(ScheduleView).ToList() }));

        app.MapPost("/api/schedules", async (HttpContext ctx) =>
        {
            var e = await ReadBody<ScheduleEntry>(ctx);
            if (e == null) return Error(400, "요청 본문이 없습니다");
            if (ScheduleMath.Validate(e) is { } bad) return Error(400, bad);
            var added = _schedules.Add(e);
            Log.Info($"schedule {added.Id} ({added.Name}) added: {added.Kind} {added.At ?? added.Time} {added.Agent} in {added.Folder} by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(ScheduleView(added));
        });

        app.MapPut("/api/schedules/{id}", async (HttpContext ctx, string id) =>
        {
            var e = await ReadBody<ScheduleEntry>(ctx);
            if (e == null) return Error(400, "요청 본문이 없습니다");
            if (_schedules.Get(id) == null) return Error(404, "예약 작업이 없습니다");
            e.Id = id;
            if (ScheduleMath.Validate(e) is { } bad) return Error(400, bad);
            if (!_schedules.Update(e)) return Error(404, "예약 작업이 없습니다");
            Log.Info($"schedule {id} ({e.Name}) updated: {e.Kind} {e.At ?? e.Time} enabled={e.Enabled} by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(ScheduleView(e));
        });

        app.MapDelete("/api/schedules/{id}", (HttpContext ctx, string id) =>
        {
            if (_scheduleRunner.IsRunning(id)) return Error(409, "실행 중인 예약 작업은 끝난 뒤에 지울 수 있습니다");
            if (!_schedules.Delete(id)) return Error(404, "예약 작업이 없습니다");
            Log.Info($"schedule {id} deleted by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { deleted = true });
        });

        app.MapPost("/api/schedules/{id}/run", (HttpContext ctx, string id) =>
        {
            var e = _schedules.Get(id);
            if (e == null) return Error(404, "예약 작업이 없습니다");
            try
            {
                if (_scheduleRunner.TryStart(e, "manual") == null) return Error(409, "이미 실행 중입니다");
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return Error(500, "실행 기록을 저장하지 못했습니다: " + ex.Message); }
            Log.Info($"schedule {id} ({e.Name}): run now by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { started = true });
        });

        app.MapGet("/api/schedules/{id}/runs", (string id) =>
            _schedules.Get(id) == null ? Error(404, "예약 작업이 없습니다") : Json(new { runs = _schedules.Runs(id) }));

        app.MapGet("/api/schedules/{id}/runs/{runId}/log", (string id, string runId) =>
        {
            var log = _schedules.LogPath(id, runId);
            if (log == null || !File.Exists(log)) return Error(404, "실행 기록이 없습니다");
            // A running log is still being written: share it.
            var fs = new FileStream(log, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            return Results.File(fs, "text/plain; charset=utf-8");
        });

        MapChats(app);
        MapRecents(app);
        MapArchives(app);
        MapFolders(app);

        app.MapPost("/api/external/{pid:int}/adopt", (int pid) =>
        {
            var ext = _externals.Get(pid);
            if (ext == null) return Error(404, "external console not found");
            var cwd = ProcessCwd.TryGet(pid);
            try
            {
                var s = _sessions.Create(new CreateSessionRequest
                {
                    Shell = ext.Shell,
                    Cwd = cwd ?? ShellLauncher.UserHome,
                    Title = string.IsNullOrWhiteSpace(ext.Title) ? ext.Shell : ext.Title,
                    Cols = ext.Cols > 0 ? ext.Cols : null,
                    Rows = ext.Rows > 0 ? ext.Rows : null,
                });
                return Json(s.Snapshot());
            }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                return Error(400, ex.Message);
            }
        });

        // Session share (0.2.95+): a PIN for one person, who pairs with it and reaches this one session only.
        app.MapPost("/api/sessions/{id}/share", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<ShareRequest>(ctx) ?? new ShareRequest();
            if (req.Hours is < 1 or > 168) return Error(400, "hours must be 1..168");
            string? title;
            if (TryExtPid(id, out var pid))
            {
                var ext = _externals.Get(pid);
                if (ext == null) return Error(404, "session not found");
                title = SessionName(ext);
            }
            else
            {
                var s = _sessions.Get(id);
                if (s == null || !s.IsRunning) return Error(404, "session not found (only a running session can be shared)");
                title = SessionName(s.Snapshot());
            }
            var invite = _shareInvites.Start(id, req.ReadOnly, TimeSpan.FromHours(req.Hours), title);
            Log.Info($"share: PIN issued for {id} ({(req.ReadOnly ? "view" : "edit")}, {req.Hours} h) by {AuthOf(ctx).DeviceId ?? "local"}, expires {Ids.IsoUtc(invite.ExpiresAt)}");
            return Json(new
            {
                pin = invite.Pin, expiresAt = Ids.IsoUtc(invite.ExpiresAt), fpShort = _fpShort, hosts = PublicHosts(), port = _port,
                readOnly = req.ReadOnly, hours = req.Hours, title,
            });
        });

        app.MapGet("/api/shares", (string? session) =>
        {
            var guests = _auth.Devices.Guests(session).Select(d => new
            {
                d.Id, d.Name, sessionId = d.SessionId, d.ReadOnly, d.ExpiresAt, d.CreatedAt, title = d.SessionTitle,
                connected = _conns.Keys.Any(c => c.DeviceId == d.Id),
            }).ToList();
            var invites = _shareInvites.Open(session).Select(i => new { sessionId = i.SessionId, i.ReadOnly, expiresAt = Ids.IsoUtc(i.ExpiresAt), i.Title }).ToList();
            return Json(new { guests, invites });
        });

        // Stop sharing a session: every guest of it is cut off and its open PINs stop working.
        app.MapDelete("/api/sessions/{id}/share", async (HttpContext ctx, string id) =>
        {
            int cancelled = _shareInvites.Cancel(id);
            var guests = _auth.Devices.Guests(id).Select(d => d.Id).ToList();
            foreach (var g in guests) _auth.Devices.Revoke(g);
            await EndGuestsAsync(guests, "share stopped");
            Log.Info($"share: stopped for {id} by {AuthOf(ctx).DeviceId ?? "local"} ({guests.Count} guest(s), {cancelled} open PIN(s))");
            return Json(new { guests = guests.Count, invites = cancelled });
        });

        app.MapPost("/api/pair/start", async (HttpContext ctx) =>
        {
            if (!AuthOf(ctx).IsLocal) return Error(401, "local token required");
            var req = await ReadBody<PairStartRequest>(ctx);
            if (string.Equals(req?.Mode, "pin", StringComparison.OrdinalIgnoreCase))
            {
                var (pin, pexp) = _pins.Start();
                Log.Info($"pairing PIN issued (fp {_fpShort}), expires {Ids.IsoUtc(pexp)}");
                return Json(new { pin, expiresAt = Ids.IsoUtc(pexp), fpShort = _fpShort, hosts = PublicHosts(), port = _port, webUrl = WebUrl() });
            }
            // Code mode: no UI uses it any more (phones pair by PIN), but local tooling (QA E2E) mints device tokens with it.
            var (code, exp) = _pairing.Start();
            Log.Info($"pairing code issued, expires {Ids.IsoUtc(exp)}");
            return Json(new { code, expiresAt = Ids.IsoUtc(exp) });
        });

        app.MapPost("/api/pair/claim", async (HttpContext ctx) =>
        {
            var remote = ctx.Connection.RemoteIpAddress;
            if (remote is { IsIPv4MappedToIPv6: true }) remote = remote.MapToIPv4();
            var ip = remote?.ToString() ?? "?";
            if (_claimLimiter.IsLimited(ip))
            {
                Log.Warn($"pairing claim from {ip} rejected: too many failures (429)");
                return Error(429, "too many failed pairing attempts; try again later");
            }
            var body = await ReadBody<ClaimRequest>(ctx);
            bool byPin = !string.IsNullOrEmpty(body?.Pin);
            // A session share PIN first (several may be open); it pairs a guest that reaches that session only.
            var invite = byPin && _shareInvites.Open().Count > 0 ? _shareInvites.TryConsume(body!.Pin) : null;
            if (invite != null)
            {
                if (!SessionAlive(invite.SessionId)) return Error(410, "the shared session has ended");
                var until = DateTimeOffset.UtcNow + invite.Duration;
                var (guest, guestToken) = _auth.Devices.AddGuest(body!.DeviceName ?? "guest", invite.SessionId, invite.ReadOnly, until, invite.Title);
                Log.Info($"share: guest {guest.Id} ({guest.Name}) joined {invite.SessionId} ({(invite.ReadOnly ? "view" : "edit")}) from {ip} until {guest.ExpiresAt}");
                var ga = new AuthResult(false, guest.Id, guest.SessionId, guest.ReadOnly, guest.ExpiresAt, guest.SessionTitle);
                return Json(new { deviceId = guest.Id, token = guestToken, fp = _fp, share = ShareJson(ga) });
            }
            bool ok = body != null && (byPin ? _pins.TryConsume(body.Pin) == PinClaimResult.Ok : _pairing.TryConsume(body.Code));
            if (!ok)
            {
                _claimLimiter.RecordFailure(ip);
                Log.Warn($"pairing claim failed from {ip} ({(byPin ? "pin" : "code")})");
                return Error(401, byPin ? "invalid or expired PIN" : "invalid or expired pairing code");
            }
            var (dev, token) = _auth.Devices.Add(body!.DeviceName ?? "device");
            Log.Info($"device paired: {dev.Id} ({dev.Name}) via {(byPin ? "pin" : "code")} from {ip}");
            return Json(new { deviceId = dev.Id, token, fp = _fp });
        });

        app.MapGet("/api/devices", (HttpContext ctx) =>
        {
            // Paired devices may look (0.2.230; guests get 403 from AuthMiddleware). canRevoke: whether this caller may DELETE.
            var self = AuthOf(ctx).DeviceId;
            var live = ConnectedDevices();
            var now = Ids.IsoNow();
            var list = _auth.Devices.List().Select(d =>
            {
                bool connected = !d.Revoked && live.Contains(d.Id);
                return new
                {
                    d.Id, d.Name, d.CreatedAt, d.Revoked, connected, lastSeenAt = connected ? now : d.LastSeenAt,
                    self = d.Id == self, guest = d.IsGuest, d.SessionTitle, d.ExpiresAt,
                };
            }).ToList();
            return Json(new { now, canRevoke = !FromBrowser(ctx), devices = list }); // now: "3분 전" by the PC's clock, not the phone's
        });

        app.MapDelete("/api/devices/{id}", async (HttpContext ctx, string id) =>
        {
            // This PC, and since 0.2.231 any paired phone: its app asks for the phone's own lock first (DESIGN §2). A browser
            // cannot ask for that, so it may not. Guests get 403 from AuthMiddleware.
            var auth = AuthOf(ctx);
            string Named(string dev) => $"{dev} ({_auth.Devices.List().FirstOrDefault(d => d.Id == dev)?.Name})";
            var by = auth.DeviceId == null ? "this PC" : "device " + Named(auth.DeviceId);
            if (!auth.IsLocal && FromBrowser(ctx))
            {
                Log.Warn($"device revoke of {id} refused: asked from a browser by {by}");
                return Error(403, "브라우저에서는 기기를 해제할 수 없습니다. 폰 앱이나 PC에서 해제하세요");
            }
            var result = _auth.Devices.Revoke(id, auth.DeviceId);
            if (result == RevokeResult.NotAllowed) return Error(401, "unauthorized"); // revoked itself a moment ago
            if (result == RevokeResult.NotFound) return Error(404, "device not found");
            _remote.EndForDevice(id); // before the sockets close: no more input from it from now on
            int closed = await CutOffAsync([id], "device revoked");
            _ = Task.Run(() => RevokeAdmin(id));
            Log.Info($"device revoked: {Named(id)} by {by} (closed {closed} connection(s))");
            return Results.NoContent();
        });
    }

    /// <summary>
    /// A web page asks (browser client): browsers put Origin on every DELETE and Sec-Fetch-Site on every https request, and
    /// page scripts can neither set nor drop them. The apps send neither.
    /// </summary>
    private static bool FromBrowser(HttpContext ctx) => ctx.Request.Headers.ContainsKey("Origin") || ctx.Request.Headers.ContainsKey("Sec-Fetch-Site");

    private sealed class ShareRequest
    {
        public bool ReadOnly { get; set; }
        public int Hours { get; set; } = 4;
    }

    private static object ShareJson(AuthResult a) => new { sessionId = a.SharedSession, readOnly = a.ReadOnly, expiresAt = a.ExpiresAt, title = a.SessionTitle };

    /// <summary>The name the phone shows for a session: its folder, else its title.</summary>
    private static string SessionName(SessionDto s)
    {
        var dir = s.Cwd.Trim().TrimEnd('\\', '/');
        var name = dir.Length > 0 ? dir[(Math.Max(dir.LastIndexOf('\\'), dir.LastIndexOf('/')) + 1)..] : "";
        return name.Length > 0 ? name : (s.Title.Length > 0 ? s.Title : s.Id);
    }

    private sealed class ClaimRequest
    {
        public string? Code { get; set; }
        public string? Pin { get; set; }
        public string? DeviceName { get; set; }
    }

    private sealed class PairStartRequest
    {
        public string? Mode { get; set; }
    }

    private sealed class ApplyRequest
    {
        public bool Force { get; set; }
        /// <summary>With <see cref="Force"/>: also end sessions whose AI CLI is working right now.</summary>
        public bool KillWorking { get; set; }
    }

    private sealed class InputRequest
    {
        public string? Text { get; set; }
        public bool Enter { get; set; }
    }

    private sealed class AnswerRequest
    {
        /// <summary><see cref="PromptDto.Id"/> of the prompt the phone showed.</summary>
        public string? PromptId { get; set; }
        /// <summary>Index into its options.</summary>
        public int Option { get; set; } = -1;
    }

    private sealed class WorktreeRequest
    {
        public string? Cwd { get; set; }
        /// <summary>Task name → branch and folder suffix (<see cref="GitWorktrees.Slug"/>).</summary>
        public string? Name { get; set; }
        public string? Agent { get; set; }
        public int? Cols { get; set; }
        public int? Rows { get; set; }
    }

    private sealed class FavoriteRequest
    {
        public string? Cwd { get; set; }
        /// <summary>false unstars; omitted stars.</summary>
        public bool? On { get; set; }
    }

    private static async Task<T?> ReadBody<T>(HttpContext ctx) where T : class
    {
        try
        {
            using var reader = new StreamReader(ctx.Request.Body, Encoding.UTF8);
            var text = await reader.ReadToEndAsync();
            if (string.IsNullOrWhiteSpace(text)) return null;
            return JsonSerializer.Deserialize<T>(text, Pkshell.Core.Util.Json.Options);
        }
        catch (JsonException) { return null; }
    }

    /// <summary>Terminates a PC console's shell and what it started. Returns null on success, else the reason.</summary>
    private static string? EndExternal(int pid)
    {
        // A console this server itself was started from would take the server down with it.
        var procs = ExternalConsoles.SnapshotProcesses().ToDictionary(p => p.Pid, p => p.ParentPid);
        for (int p = Environment.ProcessId, hops = 0; hops < 32 && procs.TryGetValue(p, out var parent); p = parent, hops++)
        {
            if (parent == pid) return "이 콘솔에서 PocketShell 서버가 실행 중이라 여기서는 종료할 수 없습니다";
        }
        try
        {
            using var proc = Process.GetProcessById(pid);
            proc.Kill(entireProcessTree: true);
            return proc.WaitForExit(5000) ? null : "5초 안에 종료되지 않았습니다";
        }
        catch (ArgumentException) { return null; } // already gone
        catch (InvalidOperationException) { return null; }
        catch (System.ComponentModel.Win32Exception ex) { return "종료하지 못했습니다: " + ex.Message; }
    }

    /// <summary>Codex matches (a folder scan) kept per session and CLI process for a few seconds; the phone polls every ~1.5 s.</summary>
    private readonly ConcurrentDictionary<string, (int AgentPid, TranscriptMatch Match, DateTime At)> _chatCache = new();

    /// <summary>Longest one question read takes (the phone gives up on a call after 15 s).</summary>
    private static readonly TimeSpan QuestionBudget = TimeSpan.FromSeconds(4);
    private readonly AgentQuestions _questions = new();

    /// <summary>The conversation session <paramref name="id"/> shows, or the answer that says why there is none (then not null).</summary>
    private IResult? SessionTranscript(string id, out TranscriptMatch match)
    {
        match = new TranscriptMatch(null, null, null);
        int shellPid;
        string? cwd;
        if (TryExtPid(id, out var pid))
        {
            var ext = _externals.Get(pid);
            if (ext == null) return Error(404, "session not found");
            shellPid = pid;
            cwd = ext.Cwd;
        }
        else
        {
            var s = _sessions.Get(id);
            if (s == null) return Error(404, "session not found");
            if (!s.IsRunning || s.ShellPid is not int sp) return Json(new { status = "none", reason = "session is not running" });
            shellPid = sp;
            cwd = s.Snapshot().Cwd;
        }
        match = ChatTranscript(id, shellPid, cwd);
        if (match.Agent == null) return Json(new { status = "none", reason = match.Why });
        return match.Transcript == null ? Json(new { status = "unknown", agent = match.Agent, reason = match.Why }) : null;
    }

    /// <summary>The transcript of the AI CLI under <paramref name="shellPid"/> (see <see cref="AgentTranscripts"/>).</summary>
    private TranscriptMatch ChatTranscript(string sessionId, int shellPid, string? cwd)
    {
        var procs = ExternalConsoles.SnapshotProcesses();
        var agentPid = ExternalConsoles.AgentProcessUnder(shellPid, procs)?.Proc.Pid;
        var now = DateTime.UtcNow;
        if (agentPid != null && _chatCache.TryGetValue(sessionId, out var c) && c.AgentPid == agentPid && now - c.At < TimeSpan.FromSeconds(10))
            return c.Match;
        var match = AgentTranscripts.Resolve(shellPid, cwd, procs, StartTimeUtc, ProcessCwd.TryGet, AgentHistory.ClaudeDir(), AgentHistory.CodexDir());
        if (agentPid != null && match.Agent == "codex" && match.Transcript != null) _chatCache[sessionId] = (agentPid.Value, match, now);
        else _chatCache.TryRemove(sessionId, out _);
        return match;
    }

    private static DateTime? StartTimeUtc(int pid)
    {
        try
        {
            using var p = Process.GetProcessById(pid);
            return p.StartTime.ToUniversalTime();
        }
        catch (ArgumentException) { return null; }
        catch (InvalidOperationException) { return null; }
        catch (System.ComponentModel.Win32Exception) { return null; }
    }

    private static bool TryExtPid(string id, out int pid)
    {
        pid = 0;
        return id.StartsWith("ext-", StringComparison.Ordinal) && int.TryParse(id.AsSpan(4), out pid);
    }

    /// <summary>Positive query dimension clamped to SizePolicy bounds; 0 when absent/invalid (= size not reported).</summary>
    private static int QueryDim(HttpContext ctx, string key) => int.TryParse(ctx.Request.Query[key].ToString(), out var v) && v > 0 ? SizePolicy.Clamp(v) : 0;

    /// <summary>Non-negative query count (capped at 1,000,000); 0 when absent or invalid.</summary>
    private static int QueryCount(HttpContext ctx, string key) =>
        int.TryParse(ctx.Request.Query[key].ToString(), out var v) && v > 0 ? Math.Min(v, 1_000_000) : 0;

    private async Task HandleWs(HttpContext ctx, string id)
    {
        if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
        var clientType = ctx.Request.Query["client"].ToString();
        if (clientType is not ("android" or "web" or "cli" or "qa")) clientType = "qa";
        int cols = QueryDim(ctx, "cols"), rows = QueryDim(ctx, "rows");
        bool openPcTab = ctx.Request.Query["openPcTab"].ToString() != "0";
        // Phone option (0.2.109): how much past output to send on connect; absent or 0 = all of it.
        int replayKb = QueryCount(ctx, "replayKb"), historyLines = QueryCount(ctx, "historyLines");

        HostSession? host = null;
        ExternalBridge? bridge = null;
        SessionDto? extInfo = null;
        if (TryExtPid(id, out var pid))
        {
            extInfo = _externals.Get(pid);
            if (extInfo == null) { ctx.Response.StatusCode = 404; return; }
        }
        else
        {
            host = _sessions.Get(id);
            if (host == null) { ctx.Response.StatusCode = 404; return; }
        }

        var auth = AuthOf(ctx);
        // A guest never opens a tab on this PC; a view-only guest neither types nor sizes the session (no size = no vote).
        if (auth.IsGuest) openPcTab = false;
        if (auth.ReadOnly) cols = rows = 0;
        using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
        var conn = new WsConn(ws, auth.DeviceId) { ReadOnly = auth.ReadOnly };
        _conns[conn] = 0;
        // Revoke may have happened between AuthMiddleware and registration; the revoke endpoint only closes
        // connections already in _conns, so re-check now that this one is registered.
        if (conn.DeviceId != null && !_auth.Devices.IsActive(conn.DeviceId))
        {
            _conns.TryRemove(conn, out _);
            await conn.CloseAsync(4401, "device revoked");
            return;
        }
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted);
        try
        {
            if (host?.AdminDevice != null) await RunAdminWs(conn, host, cols, rows, replayKb, cts);
            else if (host != null) await RunHostWs(conn, host, clientType, cols, rows, openPcTab, replayKb, cts);
            else
            {
                bridge = _externals.Bridge(pid, extInfo!);
                await RunExternalWs(conn, bridge, extInfo!, clientType, cols, rows, historyLines, cts);
            }
        }
        catch (Exception ex) when (ex is WebSocketException or OperationCanceledException or IOException)
        {
            Log.Info($"ws {id} ({clientType}) ended: {ex.GetType().Name}: {ex.Message}");
        }
        finally
        {
            _conns.TryRemove(conn, out _);
            cts.Cancel();
        }
    }

    /// <summary>
    /// Phone web view relay (0.2.81+): `/ws/tunnel?host=H&amp;port=P` opens a TCP connection from this PC to H:P and
    /// relays raw bytes both ways as binary WebSocket messages. The phone's in-app proxy sends each WebView
    /// connection (HTTP or an HTTPS CONNECT tunnel) through one of these, so pages on networks only the PC reaches
    /// (company intranet) work unmodified: links, cookies and TLS are end to end between WebView and the site.
    /// Same device auth as the rest (a paired device already has a shell on this PC, so this adds no reach).
    /// A failed connect answers 502 before the upgrade.
    /// </summary>
    private async Task HandleTunnel(HttpContext ctx)
    {
        if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
        var target = ctx.Request.Query["host"].ToString();
        if (string.IsNullOrWhiteSpace(target) || target.Length > 255 || target.Any(char.IsWhiteSpace)
            || !int.TryParse(ctx.Request.Query["port"], out var port) || port is < 1 or > 65535)
        {
            ctx.Response.StatusCode = 400;
            return;
        }
        var who = AuthOf(ctx).DeviceId ?? "local";
        using var tcp = new System.Net.Sockets.TcpClient();
        try
        {
            using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted);
            connectCts.CancelAfter(TimeSpan.FromSeconds(10));
            await tcp.ConnectAsync(target, port, connectCts.Token);
        }
        catch (Exception ex) when (ex is System.Net.Sockets.SocketException or OperationCanceledException or ArgumentException)
        {
            Log.Info($"web tunnel {target}:{port} by {who} failed: {ex.Message}");
            ctx.Response.StatusCode = 502;
            await ctx.Response.WriteAsync(ex is OperationCanceledException ? "timed out" : ex.Message);
            return;
        }
        tcp.NoDelay = true;
        using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
        var conn = new WsConn(ws, AuthOf(ctx).DeviceId);
        _conns[conn] = 0;
        if (conn.DeviceId != null && !_auth.Devices.IsActive(conn.DeviceId))
        {
            _conns.TryRemove(conn, out _);
            await conn.CloseAsync(4401, "device revoked");
            return;
        }
        Log.Info($"web tunnel {target}:{port} opened by {who}");
        long up = 0, down = 0;
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted);
        var stream = tcp.GetStream();
        try
        {
            var fromPc = Task.Run(async () =>
            {
                var buf = new byte[64 * 1024];
                int n;
                while ((n = await stream.ReadAsync(buf, cts.Token)) > 0)
                {
                    down += n;
                    await conn.SendAsync(buf.AsMemory(0, n), false, cts.Token);
                }
            });
            var toPc = Task.Run(async () =>
            {
                var buf = new byte[64 * 1024];
                while (!cts.IsCancellationRequested)
                {
                    var res = await ws.ReceiveAsync(buf, cts.Token);
                    if (res.MessageType == WebSocketMessageType.Close) break;
                    if (res.Count > 0)
                    {
                        up += res.Count;
                        await stream.WriteAsync(buf.AsMemory(0, res.Count), cts.Token);
                    }
                }
            });
            await Task.WhenAny(fromPc, toPc);
        }
        catch (Exception ex) when (ex is WebSocketException or OperationCanceledException or IOException) { }
        finally
        {
            cts.Cancel();
            _conns.TryRemove(conn, out _);
            try { await conn.CloseAsync((int)WebSocketCloseStatus.NormalClosure, "done"); }
            catch (Exception ex) when (ex is WebSocketException or ObjectDisposedException) { }
            Log.Info($"web tunnel {target}:{port} closed ({up} B up, {down} B down)");
        }
    }

    /// <summary>
    /// PC 화면: `/ws/screen?max=1920&amp;fps=30&amp;monitor=0` streams the desktop as H.264 (see <see cref="ScreenProtocol"/>
    /// for the message format). Paired devices only (a share guest gets 403 from AuthMiddleware). A locked PC answers
    /// 423 pc_locked before the upgrade, like the clipboard route; locking while watching sends a <c>state</c> message
    /// instead. The phone may send <c>{"type":"keyframe"}</c>, <c>{"type":"monitor","index":n}</c> and the remote
    /// control messages (<see cref="RemoteControl"/>: control / mouse / key / text / clip / saver).
    /// </summary>
    private async Task HandleScreen(HttpContext ctx)
    {
        if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
        // AuthMiddleware already refuses guests (ShareAccess has no /ws/screen); checked here too since a share must never see the desktop.
        if (AuthOf(ctx).IsGuest) { ctx.Response.StatusCode = 403; return; }
        if (ClipboardImage.IsSessionLocked())
        {
            Log.Warn("screen: pc locked");
            ctx.Response.StatusCode = 423;
            await ctx.Response.WriteAsJsonAsync(new { error = "PC 화면이 잠겨 있음. PC에서 로그인(잠금 해제) 필요", code = "pc_locked" });
            return;
        }
        static int Q(HttpContext c, string key, int fallback) => int.TryParse(c.Request.Query[key].ToString(), out var v) ? v : fallback;
        // A phone that acknowledges frames gets a stream that follows its connection; fps and kbps are the fixed values of the others.
        bool acks = ctx.Request.Query["ack"] == "1";
        var options = new ScreenOptions(
            Monitor: Q(ctx, "monitor", 0),
            MaxSize: Q(ctx, "max", ScreenProtocol.DefaultMaxSize),
            Fps: Q(ctx, acks ? "maxfps" : "fps", ScreenProtocol.DefaultFps),
            Bitrate: Math.Clamp(Q(ctx, acks ? "maxkbps" : "kbps", ScreenProtocol.DefaultBitrate / 1000), 0, 1_000_000) * 1000,
            Adaptive: acks).Clamped();
        var who = AuthOf(ctx).DeviceId ?? "local";
        using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
        var conn = new WsConn(ws, AuthOf(ctx).DeviceId);
        _conns[conn] = 0;
        if (conn.DeviceId != null && !_auth.Devices.IsActive(conn.DeviceId))
        {
            _conns.TryRemove(conn, out _);
            await conn.CloseAsync(4401, "device revoked");
            return;
        }
        ScreenViewer viewer;
        try
        {
            viewer = _screen.Join(options);
        }
        catch (ObjectDisposedException)
        {
            // The host is shutting down.
            _conns.TryRemove(conn, out _);
            await conn.CloseAsync((int)WebSocketCloseStatus.EndpointUnavailable, "host stopping");
            return;
        }
        Log.Info($"screen: viewer {who} joined ({options.MaxSize}px, {options.Fps} fps, monitor {options.Monitor}); {_screen.ViewerCount} watching");
        var client = new RemoteClient(who, json => viewer.Queue.Offer(ScreenPacket.Control(json)));
        client.Send(_remote.StateJson(client));
        // Alone on the line, so its answer tells how far the phone is before the first large picture goes out.
        if (viewer.Pacer is { } pace)
        {
            pace.Sent(0, 60, ScreenStreamer.NowMs);
            client.Send("""{"type":"ping","ts":0}""");
        }
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted);
        long sent = 0, frames = 0;
        Task? fromPhone = null;
        try
        {
            var toPhone = Task.Run(async () =>
            {
                while (!cts.IsCancellationRequested)
                {
                    await viewer.Queue.WaitAsync(cts.Token);
                    while (viewer.Queue.TryTake(out var p) && p != null)
                    {
                        await conn.SendAsync(p.Data, p.Text, cts.Token);
                        if (!p.Text) { sent += p.Data.Length; frames++; }
                    }
                    if (viewer.Queue.Closed) break; // the stream ended for good (its error message went out above)
                }
            });
            var reader = Task.Run(async () =>
            {
                var buf = new byte[4096];
                var msg = new MemoryStream();
                long lastKey = 0;
                while (!cts.IsCancellationRequested)
                {
                    var res = await ws.ReceiveAsync(buf, cts.Token);
                    if (res.MessageType == WebSocketMessageType.Close) break;
                    if (res.MessageType != WebSocketMessageType.Text) continue;
                    // Large enough for a clipboard text (MaxClip characters, JSON escaped); anything longer is dropped whole.
                    const int maxMessage = RemoteControl.MaxClip * 6 + 1024;
                    if (msg.Length + res.Count <= maxMessage) msg.Write(buf, 0, res.Count);
                    else msg.SetLength(maxMessage + 1);
                    if (!res.EndOfMessage) continue;
                    var text = msg.Length <= maxMessage ? msg.ToArray() : null;
                    msg.SetLength(0);
                    if (text == null) continue;
                    JsonDocument doc;
                    try { doc = JsonDocument.Parse(text); }
                    catch (JsonException) { continue; }
                    using (doc)
                    {
                        var root = doc.RootElement;
                        var type = root.ValueKind == JsonValueKind.Object && root.TryGetProperty("type", out var t) && t.ValueKind == JsonValueKind.String
                            ? t.GetString() : null;
                        if (type == "keyframe")
                        {
                            // Key frames are large: one per viewer every 500 ms at most, whatever the phone sends.
                            if (Environment.TickCount64 - lastKey < 500) continue;
                            lastKey = Environment.TickCount64;
                            _screen.RequestKeyFrame();
                        }
                        else if (type == "ack")
                        {
                            if (root.TryGetProperty("ts", out var ts) && ts.ValueKind == JsonValueKind.Number && ts.TryGetInt64(out var us))
                                viewer.Pacer?.Acked(us, root.TryGetProperty("q", out var q) && q.ValueKind == JsonValueKind.Number && q.TryGetInt32(out var n) ? n : 0, ScreenStreamer.NowMs);
                        }
                        else if (type == "monitor")
                        {
                            // While a phone controls, only it switches (a drag's coordinates belong to the monitor).
                            if (root.TryGetProperty("index", out var ix) && ix.TryGetInt32(out var index) && _remote.MaySwitchMonitor(client))
                            {
                                Log.Info($"screen: viewer {who} switched to monitor {index}");
                                _remote.MonitorChanged();
                                _screen.SetMonitor(index);
                            }
                        }
                        else _remote.Handle(client, root);
                    }
                }
            });
            fromPhone = reader;
            await Task.WhenAny(toPhone, reader);
        }
        catch (Exception ex) when (ex is WebSocketException or OperationCanceledException or IOException) { }
        finally
        {
            cts.Cancel();
            // The reader may still be inside RemoteControl.Handle: let it finish before control ends, so no input
            // goes in after Leave released the buttons.
            if (fromPhone != null)
            {
                try { await fromPhone; }
                catch (Exception ex) when (ex is WebSocketException or OperationCanceledException or IOException or ObjectDisposedException) { }
            }
            _remote.Leave(client);
            _screen.Leave(viewer);
            _conns.TryRemove(conn, out _);
            await conn.CloseAsync((int)WebSocketCloseStatus.NormalClosure, "done");
            Log.Info($"screen: viewer {who} left ({frames} frames, {sent / 1024} KB); {_screen.ViewerCount} watching");
        }
    }

    private async Task RunHostWs(WsConn conn, HostSession s, string clientType, int cols, int rows, bool openPcTab, int replayKb, CancellationTokenSource cts)
    {
        var a = s.Attach(clientType, cols, rows);
        var replay = ScrollbackFile.Tail(a.Replay, replayKb * 1024L);
        Log.Info($"ws attach {s.Id}: client={clientType}/{a.Client.Id} {cols}x{rows} replay {replay.Length}/{a.Replay.Length} B");
        try
        {
            if (clientType == "cli") _wt.ClearPending(s.Id);
            else if (clientType == "android" && openPcTab && s.IsRunning)
                _wt.MaybeOpen(s.Id, a.Hello.Title, s.HasClientOfType("cli"));

            await conn.SendTextAsync(ControlMessages.Hello(a.Hello), cts.Token);
            await conn.SendChunkedAsync(replay, cts.Token);
            await conn.SendTextAsync(ControlMessages.ReplayEnd, cts.Token);
            var (c, r) = s.CurrentSize;
            await conn.SendTextAsync(ControlMessages.Size(c, r), cts.Token);

            var sender = PumpAsync(conn, a.Subscriber, cts.Token);
            await ReceiveLoop(conn,
                data => { if (!conn.ReadOnly) s.WriteInputFrom(a.Client, data); },
                (nc, nr) => { if (!conn.ReadOnly) s.ResizeClient(a.Client, nc, nr); },
                cts.Token);
            cts.Cancel();
            try { await sender; } catch (OperationCanceledException) { }
        }
        finally
        {
            s.Detach(a);
            Log.Info($"ws detach {s.Id}: client={clientType}/{a.Client.Id}");
            // The PC window (psh attach) went away without Ctrl+] d: the PC decides, the session ends shortly unless
            // a window comes back (attach reconnecting through a host update, a new tab).
            if (clientType == "cli" && conn.Ws.CloseStatusDescription != "detach" && s.IsRunning && !s.HasClientOfType("cli"))
                _ = EndWithoutPcWindowAsync(s.Id);
        }
    }

    /// <summary>How long a host session may run without its PC window before it ends (moves to 최근).</summary>
    internal static readonly TimeSpan PcWindowGrace = TimeSpan.FromSeconds(20);

    private async Task EndWithoutPcWindowAsync(string id)
    {
        await Task.Delay(PcWindowGrace);
        if (_stopRequested || _app?.Lifetime.ApplicationStopping.IsCancellationRequested == true) return; // host update: pty-hold keeps it
        var s = _sessions.Get(id);
        if (s == null || !s.IsRunning || s.HasClientOfType("cli") || _wt.IsPending(id)) return;
        var ended = await Task.Run(() => _sessions.End(id));
        Log.Info($"session {id} ended: its PC window closed ({PcWindowGrace.TotalSeconds:0} s without one), ended={ended}");
    }

    private static async Task RunExternalWs(WsConn conn, ExternalBridge b, SessionDto info, string clientType, int cols, int rows, int historyLines, CancellationTokenSource cts)
    {
        var a = b.Attach(clientType, cols, rows);
        try
        {
            var hello = info.Clone();
            hello.Clients = b.Clients();
            await conn.SendTextAsync(ControlMessages.Hello(hello), cts.Token);
            if (a.Size is var (sc, sr)) await conn.SendTextAsync(ControlMessages.Size(sc, sr), cts.Token);
            var history = historyLines > 0 && a.History.Count > historyLines ? a.History.GetRange(a.History.Count - historyLines, historyLines) : a.History;
            if (history.Count > 0) await conn.SendTextAsync(ControlMessages.History(history), cts.Token);
            if (a.Replay.Length > 0) await conn.SendChunkedAsync(a.Replay, cts.Token);
            await conn.SendTextAsync(ControlMessages.ReplayEnd, cts.Token);
            var sender = PumpAsync(conn, a.Subscriber, cts.Token);
            await ReceiveLoop(conn, data => { if (!conn.ReadOnly) b.WriteInput(data); }, (_, _) => { /* size policy not applied to external consoles */ }, cts.Token);
            cts.Cancel();
            try { await sender; } catch (OperationCanceledException) { }
        }
        finally { b.Detach(a); }
    }

    private static async Task PumpAsync(WsConn conn, Subscriber sub, CancellationToken ct)
    {
        // Slow consumer: the output queue overflowed. Drop the socket so the client reconnects and gets replay.
        _ = sub.Overflowed.ContinueWith(_ =>
        {
            Log.Warn("ws: subscriber queue overflow; closing with 4408 (slow consumer)");
            return conn.CloseAsync(4408, "slow consumer");
        }, CancellationToken.None, TaskContinuationOptions.OnlyOnRanToCompletion, TaskScheduler.Default);
        await foreach (var m in sub.Reader.ReadAllAsync(ct))
            await conn.SendAsync(m.Data, m.IsText, ct);
    }

    /// <summary>Largest accepted inbound WS message; larger ones close the socket with 1009 (message too big).</summary>
    internal const int MaxInboundMessageBytes = 1024 * 1024;

    /// <summary>PKSHELL_LOG_INPUT=1 logs every inbound input frame (hex + text) — for diagnosing client input problems only.</summary>
    private static readonly bool LogInput = Pkshell.Core.Util.EnvVars.Get("LOG_INPUT") == "1";

    private static async Task ReceiveLoop(WsConn conn, Action<byte[]> onInput, Action<int, int> onResize, CancellationToken ct, bool logInput = true)
    {
        var buf = new byte[64 * 1024];
        using var msg = new MemoryStream();
        while (!ct.IsCancellationRequested)
        {
            var res = await conn.Ws.ReceiveAsync(buf, ct);
            if (res.MessageType == WebSocketMessageType.Close)
            {
                await conn.CloseAsync((int)WebSocketCloseStatus.NormalClosure, "bye");
                return;
            }
            if (msg.Length + res.Count > MaxInboundMessageBytes)
            {
                Log.Warn($"ws: inbound message exceeds {MaxInboundMessageBytes} bytes; closing with 1009");
                await conn.CloseAsync((int)WebSocketCloseStatus.MessageTooBig, "message too big");
                return;
            }
            msg.Write(buf, 0, res.Count);
            if (!res.EndOfMessage) continue;
            var data = msg.ToArray();
            msg.SetLength(0);
            if (res.MessageType == WebSocketMessageType.Binary)
            {
                if (LogInput && logInput && data.Length > 0)
                    Log.Info($"input ({conn.DeviceId ?? "local"}): {Convert.ToHexString(data)} {System.Text.Json.JsonSerializer.Serialize(Encoding.UTF8.GetString(data))}");
                if (data.Length > 0) onInput(data);
                continue;
            }
            try
            {
                using var doc = JsonDocument.Parse(data);
                var root = doc.RootElement;
                if (root.TryGetProperty("type", out var t) && t.GetString() == "resize"
                    && root.TryGetProperty("cols", out var c) && root.TryGetProperty("rows", out var r)
                    && c.TryGetInt32(out var cols) && r.TryGetInt32(out var rows) && cols > 0 && rows > 0)
                    onResize(SizePolicy.Clamp(cols), SizePolicy.Clamp(rows));
            }
            catch (JsonException) { Log.Warn("ws: ignoring malformed text message"); }
        }
    }
}
