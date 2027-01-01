using System.Collections.Concurrent;
using System.IO.Pipes;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Pkshell.Core.Native;
using Pkshell.Core.Pty;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.Admin;

/// <summary>
/// The elevated side of admin terminals: serves the pipe, lets <see cref="AdminGate"/> decide, and owns the shells. A
/// session lives exactly as long as the connection it was opened on (the host's) and its shell's job. The process ends
/// by itself when nothing is open for a while.
/// </summary>
/// <remarks>Frames are <see cref="PtyFrames"/>: one Request (JSON), one Answer, then for "open" the same as a pty holder,
/// with input sealed by the phone (<see cref="AdminInput"/>).</remarks>
public sealed class AdminBroker
{
    public const int MaxSessions = 4;
    private const int MaxRequestBytes = 16 * 1024, MaxInputBytes = 1024 * 1024;

    private int _refusals;

    /// <summary>Any program of the user can ask: a flood of refusals must not push the record of opened sessions out of the log.</summary>
    private void Refused(string what)
    {
        int n = Interlocked.Increment(ref _refusals);
        if (n <= 100) Log.Warn(what + (n == 100 ? " (further refusals of this run are not logged)" : ""));
    }

    public sealed class Limits
    {
        /// <summary>No typing and no output for this long closes a session.</summary>
        public TimeSpan Quiet { get; init; } = TimeSpan.FromMinutes(15);
        /// <summary>No typing for this long closes it even while it prints.</summary>
        public TimeSpan Untouched { get; init; } = TimeSpan.FromHours(2);
        public TimeSpan Warning { get; init; } = TimeSpan.FromMinutes(1);
        public TimeSpan Tick { get; init; } = TimeSpan.FromSeconds(10);
        /// <summary>The broker ends after this long without sessions and requests.</summary>
        public TimeSpan Linger { get; init; } = TimeSpan.FromMinutes(5);
        public TimeSpan FirstFrame { get; init; } = TimeSpan.FromSeconds(10);
    }

    public delegate IPty ShellStarter(AdminShells.Launch launch, int cols, int rows, Action<byte[]> onOutput, Action<int> onExit);

    private readonly AdminPlace _place;
    private readonly AdminConfig _config;
    private readonly Limits _limits;
    private readonly ShellStarter _start;
    private readonly AdminGate _gate;
    private readonly ConcurrentDictionary<string, Session> _sessions = new(StringComparer.Ordinal);
    private readonly object _openGate = new();
    private readonly CancellationTokenSource _stop = new();
    private long _lastUse = Environment.TickCount64;

    public AdminBroker(AdminPlace place, AdminConfig config, Limits? limits = null, ShellStarter? start = null)
    {
        _place = place;
        _config = config;
        _limits = limits ?? new Limits();
        _start = start ?? StartInJob;
        _gate = new AdminGate(place.Devices);
    }

    public void Stop() => _stop.Cancel();

    /// <summary>Serves until stopped or unused. Throws when the pipe name is already taken.</summary>
    public void Run()
    {
        var server = AdminPipe.CreateServer(_place, first: true);
        using var timer = new Timer(_ => Tick(), null, _limits.Tick, _limits.Tick);
        try
        {
            while (true)
            {
                try { server.WaitForConnectionAsync(_stop.Token).GetAwaiter().GetResult(); }
                catch (OperationCanceledException) { return; }
                catch (IOException) // the client left before it was accepted
                {
                    Replace(ref server);
                    continue;
                }
                var conn = server;
                // The next end exists before this one is used, so the name never disappears while the broker runs.
                server = NextServer();
                Task.Factory.StartNew(() => Serve(conn), TaskCreationOptions.LongRunning);
            }
        }
        finally
        {
            server.Dispose();
            foreach (var s in _sessions.Values) s.End("broker stops");
        }
    }

    private void Replace(ref NamedPipeServerStream server)
    {
        var old = server;
        server = NextServer();
        old.Dispose();
    }

    private NamedPipeServerStream NextServer()
    {
        for (int i = 0; ; i++)
        {
            try { return AdminPipe.CreateServer(_place, first: false); }
            catch (System.ComponentModel.Win32Exception ex) when (ex.NativeErrorCode == 231 && i < 600) { Thread.Sleep(100); } // all ends in use
        }
    }

    private void Tick()
    {
        foreach (var s in _sessions.Values) s.CheckIdle(_limits);
        if (!_sessions.IsEmpty) Volatile.Write(ref _lastUse, Environment.TickCount64);
        else if (Environment.TickCount64 - Volatile.Read(ref _lastUse) > _limits.Linger.TotalMilliseconds) _stop.Cancel();
    }

    private void Serve(NamedPipeServerStream conn)
    {
        try
        {
            using (conn)
            {
                Volatile.Write(ref _lastUse, Environment.TickCount64);
                // Only a hint (a program of the same user can take over psh.exe itself); what counts is the signature.
                if (_config.HostExe.Length > 0 && AdminPipe.ClientImage(conn) is { } image && !string.Equals(image, _config.HostExe, StringComparison.OrdinalIgnoreCase))
                {
                    Refused($"refused a connection from {image}");
                    return;
                }
                (byte Type, byte[] Payload)? first;
                using (new Timer(_ => conn.Dispose(), null, _limits.FirstFrame, Timeout.InfiniteTimeSpan)) first = PtyFrames.Read(conn, MaxRequestBytes);
                if (first is not { Type: PtyFrames.Request } f) return;
                AdminRequest? r;
                try { r = JsonSerializer.Deserialize(f.Payload, AdminJson.Default.AdminRequest); }
                catch (JsonException) { r = null; }
                if (r == null || Missing(r)) { Refuse(conn, AdminErrors.BadRequest); return; }
                switch (r.Op)
                {
                    case AdminProtocol.OpChallenge:
                        var (nonce, expires) = _gate.Challenge();
                        Answer(conn, new AdminAnswer { Ok = true, Nonce = nonce, Expires = expires });
                        break;
                    case AdminProtocol.OpRevoke: Revoke(r.Device); Answer(conn, new AdminAnswer { Ok = true }); break;
                    case AdminProtocol.OpOpen: Open(conn, r); break;
                    case AdminProtocol.OpAttach: Attach(conn, r); break;
                    default: Refuse(conn, AdminErrors.BadRequest); break;
                }
            }
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidDataException or InvalidOperationException or UnauthorizedAccessException)
        {
            Log.Warn($"connection ended: {ex.Message}");
        }
        catch (Exception ex)
        {
            Log.Error($"request failed: {ex}"); // one bad request must not end the other sessions
        }
    }

    // JSON null overrides the property defaults.
    private static bool Missing(AdminRequest r) =>
        r.Op == null || r.Nonce == null || r.Device == null || r.Shell == null || r.Cwd == null || r.Sid == null || r.Pub == null || r.Sig == null;

    private static void Answer(Stream conn, AdminAnswer a) => PtyFrames.Write(conn, PtyFrames.Answer, JsonSerializer.SerializeToUtf8Bytes(a, AdminJson.Default.AdminAnswer));

    private static void Refuse(Stream conn, string error, string? detail = null) => Answer(conn, new AdminAnswer { Error = error, Detail = detail });

    private string NameOf(string device) =>
        AdminProtocol.IsDeviceId(device) ? $"{AdminProtocol.CleanName(_place.Devices().FirstOrDefault(d => d.Id == device)?.Name)} ({device})" : "(invalid device id)";

    private void Open(NamedPipeServerStream conn, AdminRequest r)
    {
        var dev = _gate.Check(r, out var error);
        if (dev == null)
        {
            Refused($"refused to open for {NameOf(r.Device)}: {error}");
            Refuse(conn, error);
            return;
        }
        var launch = AdminShells.Resolve(r.Shell, r.Cwd, out error, out var detail);
        if (launch == null)
        {
            Refused($"refused to open for {NameOf(r.Device)}: {error}");
            Refuse(conn, error, detail);
            return;
        }
        Session s;
        string pub;
        lock (_openGate)
        {
            if (_sessions.Count >= MaxSessions)
            {
                Refused($"refused to open for {NameOf(r.Device)}: {MaxSessions} sessions are open");
                Refuse(conn, AdminErrors.Limit);
                return;
            }
            var key = NewKey(r, out pub);
            s = new Session(r.Nonce, dev.Id, $"{AdminProtocol.CleanName(dev.Name)} ({dev.Id})", conn, key);
            try { s.Start(_start, launch, Math.Clamp(r.Cols, 20, 1000), Math.Clamp(r.Rows, 5, 500), new AdminAnswer { Ok = true, Sid = s.Id, Pub = pub, Cwd = launch.Cwd }); }
            catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException or IOException)
            {
                Log.Error($"shell did not start for {NameOf(r.Device)}: {ex.Message}");
                s.End("did not start");
                Refuse(conn, AdminErrors.Start, ex.Message);
                return;
            }
            _sessions[s.Id] = s;
        }
        Log.Info($"opened {r.Shell} in {launch.Cwd} for {s.Owner}: session {s.Tag}");
        // Revoked between the check and here.
        if (_place.Devices().All(d => d.Id != dev.Id)) s.End("device revoked");
        try { s.ReadHost(MaxInputBytes); }
        finally
        {
            _sessions.TryRemove(s.Id, out _);
            s.End("host disconnected");
            Volatile.Write(ref _lastUse, Environment.TickCount64);
        }
    }

    /// <summary>A new input key for a session of the same phone (its app was restarted and lost the old one).</summary>
    private void Attach(NamedPipeServerStream conn, AdminRequest r)
    {
        var dev = _gate.Check(r, out var error);
        if (dev == null)
        {
            Refused($"refused to attach for {NameOf(r.Device)}: {error}");
            Refuse(conn, error);
            return;
        }
        if (!_sessions.TryGetValue(r.Sid, out var s) || s.Device != dev.Id)
        {
            Refuse(conn, AdminErrors.NoSession);
            return;
        }
        s.Rekey(NewKey(r, out var pub));
        Log.Info($"attached {s.Owner} to session {s.Tag} again");
        Answer(conn, new AdminAnswer { Ok = true, Sid = s.Id, Pub = pub });
    }

    private static byte[] NewKey(AdminRequest r, out string pub)
    {
        using var mine = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
        pub = Convert.ToBase64String(mine.ExportSubjectPublicKeyInfo());
        return AdminProtocol.InputKey(mine, AdminProtocol.P256Key(r.Pub) ?? throw new InvalidOperationException("key"), r.Nonce);
    }

    /// <summary>Taking a right away needs no proof: it can only make things safer.</summary>
    private void Revoke(string device)
    {
        if (!AdminProtocol.IsDeviceId(device)) return;
        var name = NameOf(device);
        bool had = false;
        if (_place.Devices().Any(d => d.Id == device)) _place.UpdateDevices(list => had = list.RemoveAll(d => d.Id == device) > 0);
        foreach (var s in _sessions.Values.Where(s => s.Device == device)) s.End("device revoked");
        if (had) Log.Info($"revoked {name}");
    }

    /// <summary>The shell in its own job: everything started from it ends with the session.</summary>
    private static IPty StartInJob(AdminShells.Launch l, int cols, int rows, Action<byte[]> onOutput, Action<int> onExit)
    {
        var job = new KillJob();
        try { return new JobPty(PseudoConsoleProcess.StartExact(l.Exe, l.CommandLine, l.Cwd, l.Env, job.Handle, cols, rows, onOutput, onExit), job); }
        catch
        {
            job.Dispose();
            throw;
        }
    }

    private sealed class JobPty(IPty pty, KillJob job) : IPty
    {
        public int Pid => pty.Pid;
        public bool SurvivesHost => false;
        public void Write(ReadOnlySpan<byte> data) => pty.Write(data);
        public void Resize(int cols, int rows) => pty.Resize(cols, rows);
        public void Kill() => job.Kill();
        public void Dispose()
        {
            job.Dispose();
            pty.Dispose();
        }
    }

    private sealed class Session(string id, string device, string owner, NamedPipeServerStream conn, byte[] key)
    {
        private readonly object _out = new();
        private volatile AdminInputOpener _input = new(key);
        private IPty? _pty;
        private long _typed = Environment.TickCount64, _printed = Environment.TickCount64;
        private int _ended, _warned, _badInput;

        public string Id => id;
        public string Device => device;
        public string Owner => owner;
        /// <summary>For the log.</summary>
        public string Tag => id[..8];

        public void Start(ShellStarter start, AdminShells.Launch launch, int cols, int rows, AdminAnswer hello)
        {
            lock (_out) // output waits until the answer is out
            {
                _pty = start(launch, cols, rows, OnOutput, OnExit);
                hello.Pid = _pty.Pid;
                Answer(conn, hello);
            }
        }

        public void Rekey(byte[] key) => _input = new AdminInputOpener(key);

        private void OnOutput(byte[] chunk)
        {
            Volatile.Write(ref _printed, Environment.TickCount64);
            Send(PtyFrames.Output, chunk);
        }

        private void OnExit(int code)
        {
            Log.Info($"session {Tag} of {owner}: shell exited ({code})");
            Interlocked.Exchange(ref _ended, 1);
            _pty?.Kill(); // what the shell left running
            // The host closes the connection on Exit; not waiting forever for one that stopped reading.
            _ = Task.Delay(TimeSpan.FromSeconds(5)).ContinueWith(_ => conn.Dispose());
            Send(PtyFrames.Exit, PtyFrames.Ints(code));
        }

        private void Send(byte type, byte[] payload)
        {
            lock (_out)
            {
                try { PtyFrames.Write(conn, type, payload); }
                catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidOperationException) { }
            }
        }

        /// <summary>Serves the host's frames until it goes away.</summary>
        public void ReadHost(int maxFrame)
        {
            try
            {
                while (PtyFrames.Read(conn, maxFrame) is { } f)
                {
                    switch (f.Type)
                    {
                        case PtyFrames.Input:
                            var data = _input.Open(f.Payload);
                            if (data == null)
                            {
                                if (Interlocked.Increment(ref _badInput) <= 20) Log.Warn($"session {Tag} of {owner}: input without a valid seal dropped");
                                Send(PtyFrames.BadInput, []);
                                break;
                            }
                            Volatile.Write(ref _typed, Environment.TickCount64);
                            Volatile.Write(ref _warned, 0);
                            _pty?.Write(EscapeKey.ForConPty(data));
                            break;
                        case PtyFrames.Resize: _pty?.Resize(Math.Clamp(PtyFrames.Int(f.Payload, 0), 1, 1000), Math.Clamp(PtyFrames.Int(f.Payload, 1), 1, 1000)); break;
                        case PtyFrames.KillShell: End("closed"); break;
                    }
                }
            }
            catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidDataException or InvalidOperationException) { }
            finally { _pty?.Dispose(); }
        }

        public void CheckIdle(Limits l)
        {
            long now = Environment.TickCount64, typed = Volatile.Read(ref _typed), last = Math.Max(typed, Volatile.Read(ref _printed));
            double left = Math.Min(l.Quiet.TotalMilliseconds - (now - last), l.Untouched.TotalMilliseconds - (now - typed));
            if (left <= 0) End("idle");
            else if (left <= l.Warning.TotalMilliseconds && Interlocked.Exchange(ref _warned, 1) == 0)
                // Not on this thread: a host that stopped reading must not stop the check that closes the session.
                _ = Task.Run(() => Send(PtyFrames.Output, Encoding.UTF8.GetBytes("\r\n\x1b[0;31m[관리자 세션: 입력이 없어 곧 자동으로 닫힙니다]\x1b[0m\r\n")));
            else if (left > l.Warning.TotalMilliseconds) Volatile.Write(ref _warned, 0);
        }

        public void End(string why)
        {
            if (Interlocked.Exchange(ref _ended, 1) != 0) return;
            Log.Info($"session {Tag} of {owner} ends: {why}");
            _pty?.Kill();
        }
    }
}
