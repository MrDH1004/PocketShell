using System.Diagnostics;
using System.IO.Pipes;
using System.Text.Json;
using Pkshell.Core.Pty;
using Pkshell.Core.Util;

namespace Pkshell.Core.Admin;

/// <summary>A request the broker refused (or could not be asked): <see cref="Reason"/> is one of <see cref="AdminErrors"/> or "off" / "unavailable".</summary>
public sealed class AdminRefusedException(string reason, string message) : Exception(message)
{
    public string Reason { get; } = reason;
}

/// <summary>The non-elevated side of admin terminals, in `psh serve`: starts the broker when needed and passes requests on.</summary>
public sealed class AdminClient
{
    public const string Off = "off", Ready = "ready", NeedsUpdate = "update";

    private readonly AdminPlace _place;
    private readonly string _hostExe;
    private readonly object _startGate = new();

    /// <param name="hostExe">This host's program; a broker set up for another one (a dev build next to the installed host) is not ours.</param>
    public AdminClient(AdminPlace place, string hostExe)
    {
        _place = place;
        _hostExe = hostExe;
    }

    public string State()
    {
        var c = _place.Config();
        if (c == null || !string.Equals(c.UserSid, _place.UserSid, StringComparison.Ordinal) || !string.Equals(c.HostExe, _hostExe, StringComparison.OrdinalIgnoreCase)) return Off;
        return c.Protocol < AdminProtocol.MinVersion ? NeedsUpdate : Ready;
    }

    public List<AdminDevice> Devices() => State() == Off ? new() : _place.Devices();

    public AdminAnswer Challenge() => Ask(new AdminRequest { Op = AdminProtocol.OpChallenge });

    public AdminAnswer Attach(AdminRequest r) => Ask(r);

    public void Revoke(string deviceId) => Ask(new AdminRequest { Op = AdminProtocol.OpRevoke, Device = deviceId });

    private AdminAnswer Ask(AdminRequest r)
    {
        using var pipe = Connect();
        return Exchange(pipe, r);
    }

    /// <summary>Opens a session; the returned pty is the connection to it.</summary>
    public (AdminAnswer Answer, IPty Pty) Open(AdminRequest r, Action<byte[]> onOutput, Action<int> onExit, Action onBadInput)
    {
        var pipe = Connect();
        try
        {
            var a = Exchange(pipe, r);
            return (a, RemotePty.ForAdmin(pipe, a.Pid, onOutput, onExit, onBadInput));
        }
        catch
        {
            pipe.Dispose();
            throw;
        }
    }

    private static AdminAnswer Exchange(NamedPipeClientStream pipe, AdminRequest r)
    {
        try
        {
            PtyFrames.Write(pipe, PtyFrames.Request, JsonSerializer.SerializeToUtf8Bytes(r, AdminJson.Default.AdminRequest));
            // A broker that hangs must not hang the request.
            (byte Type, byte[] Payload)? f;
            using (new Timer(_ => pipe.Dispose(), null, TimeSpan.FromSeconds(20), Timeout.InfiniteTimeSpan)) f = PtyFrames.Read(pipe, 64 * 1024);
            var a = f is { Type: PtyFrames.Answer } x ? JsonSerializer.Deserialize(x.Payload, AdminJson.Default.AdminAnswer) : null;
            if (a == null) throw Unavailable("no answer");
            if (!a.Ok) throw new AdminRefusedException(a.Error ?? AdminErrors.BadRequest, AdminErrors.Korean(a.Error, a.Detail));
            return a;
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or InvalidDataException or JsonException or InvalidOperationException) { throw Unavailable(ex.Message); }
    }

    private static AdminRefusedException Unavailable(string why)
    {
        Log.Warn($"admin broker: {why}");
        return new AdminRefusedException("unavailable", "PC의 관리자 터미널이 응답하지 않습니다. 잠시 뒤 다시 시도하세요");
    }

    private NamedPipeClientStream Connect()
    {
        switch (State())
        {
            case Off: throw new AdminRefusedException(Off, "PC에서 관리자 터미널이 꺼져 있습니다");
            case NeedsUpdate: throw new AdminRefusedException(NeedsUpdate, AdminErrors.Korean(AdminErrors.Version, null));
        }
        try
        {
            if (AdminPipe.Connect(_place) is { } open) return open;
            lock (_startGate)
            {
                // Twice: a broker that was just ending may have swallowed the first start.
                for (int round = 0; round < 2; round++)
                {
                    Start();
                    for (var until = Environment.TickCount64 + 7000; Environment.TickCount64 < until; Thread.Sleep(100))
                        if (AdminPipe.Connect(_place) is { } pipe) return pipe;
                }
            }
        }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception or IOException or UnauthorizedAccessException) { throw Unavailable(ex.Message); }
        throw Unavailable("did not start");
    }

    private void Start()
    {
        if (_place.Secure)
        {
            if (!AdminTask.Run(AdminPlace.TaskName)) throw new InvalidOperationException("the scheduled task is missing");
            return;
        }
#if ADMIN_TEST
        Process.Start(new ProcessStartInfo(_place.Exe, "broker") { UseShellExecute = false })?.Dispose();
#endif
    }
}

/// <summary>Starts exactly one session: the signed request it was made for.</summary>
public sealed class AdminPtyLauncher(AdminClient client, AdminRequest request) : IPtyLauncher
{
    public AdminAnswer? Answer { get; private set; }
    /// <summary>The broker did not accept input (see <see cref="AdminInput"/>).</summary>
    public Action? BadInput { get; set; }

    public IPty Start(string sessionDir, string commandLine, string? cwd, Dictionary<string, string>? env, int cols, int rows, Action<byte[]> onOutput, Action<int> onExit)
    {
        request.Cols = cols;
        request.Rows = rows;
        var (answer, pty) = client.Open(request, onOutput, onExit, () => BadInput?.Invoke());
        Answer = answer;
        return pty;
    }

    public IPty? Reattach(string sessionDir, Action<byte[]> onOutput, Action<int> onExit) => null;
}
