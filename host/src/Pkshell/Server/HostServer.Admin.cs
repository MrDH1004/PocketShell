using System.Collections.Concurrent;
using System.Net.WebSockets;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Pkshell.Core.Admin;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>
/// Admin terminals (DESIGN §20, 0.2.239+). This host is not elevated and decides nothing: it passes the phone's signed
/// requests to the broker and carries the session's output and sealed input. What it does decide is who may look: only
/// the phone that opened a session gets its terminal.
/// </summary>
public sealed partial class HostServer
{
    private AdminClient _admin = null!;

    private sealed record AdminPending(string Id, string Name, string Key, string Code, DateTime Until);
    /// <summary>Phones waiting for the approval at this PC (the tray shows them).</summary>
    private readonly ConcurrentDictionary<string, AdminPending> _adminPending = new(StringComparer.Ordinal);
    private static readonly TimeSpan AdminPendingFor = TimeSpan.FromMinutes(10);
    /// <summary>The one connection an admin session has.</summary>
    private readonly ConcurrentDictionary<string, WsConn> _adminConns = new(StringComparer.Ordinal);

    private sealed class AdminRegisterRequest
    {
        public string? Key { get; set; }
    }

    private sealed class AdminDeviceRequest
    {
        public string? Id { get; set; }
    }

    private sealed class AdminOpenRequest
    {
        public string? Title { get; set; }
        public string? Shell { get; set; }
        public string? Cwd { get; set; }
        public string? Nonce { get; set; }
        public long Expires { get; set; }
        public string? Pub { get; set; }
        public string? Sig { get; set; }
        public int Cols { get; set; }
        public int Rows { get; set; }
    }

    private void StartAdmin()
    {
        _admin = new AdminClient(AdminPlace.Current(), _exe);
        // A phone removed while the broker could not be told.
        _ = Task.Run(() =>
        {
            var gone = _auth.Devices.List().Where(d => d.Revoked).Select(d => d.Id).ToHashSet(StringComparer.Ordinal);
            foreach (var d in _admin.Devices().Where(d => gone.Contains(d.Id))) RevokeAdmin(d.Id);
        });
    }

    /// <summary>
    /// The only calls that may touch an admin session, whatever else exists under its id (input, answer, share, screen,
    /// chat, resume, PC window): look at its entry, end it, and for its own phone the terminal.
    /// </summary>
    private async Task AdminSessionGuard(HttpContext ctx, Func<Task> next)
    {
        if (ctx.GetRouteValue("id") is not string id || _sessions.Get(id)?.AdminDevice is not { } owner) { await next(); return; }
        var route = (ctx.GetEndpoint() as RouteEndpoint)?.RoutePattern.RawText ?? "";
        var auth = AuthOf(ctx);
        bool allowed = !auth.IsGuest && ((ctx.Request.Method, route) switch
        {
            ("GET" or "DELETE", "/api/sessions/{id}") => true,
            ("POST", "/api/sessions/{id}/end") => true,
            ("POST", "/api/admin/sessions/{id}/attach") or ("GET", "/ws/sessions/{id}") => auth.DeviceId == owner && !FromBrowser(ctx),
            _ => false,
        });
        if (allowed) { await next(); return; }
        ctx.Response.StatusCode = 403;
        await ctx.Response.WriteAsJsonAsync(new { error = "관리자 세션은 연 폰에서만 볼 수 있습니다", reason = "admin-session" });
    }

    private void MapAdmin(WebApplication app)
    {
        // Phone: whether the PC offers it, and whether this phone (with the key it has) is approved. Tray: the phones.
        app.MapGet("/api/admin", (HttpContext ctx) =>
        {
            var auth = AuthOf(ctx);
            var devices = _admin.Devices();
            string? Code(AdminDevice? d) => d != null && AdminProtocol.P256Key(d.Key) is { } k ? AdminProtocol.KeyCode(k) : null;
            foreach (var p in _adminPending.Values)
                if (p.Until < DateTime.UtcNow || devices.Any(d => d.Id == p.Id && d.Key == p.Key)) _adminPending.TryRemove(p.Id, out _);
            if (auth.IsLocal)
                return Json(new
                {
                    state = _admin.State(),
                    devices = devices.Select(d => new { d.Id, d.Name, code = Code(d), d.AddedAt }),
                    pending = _adminPending.Values.Select(p => new { p.Id, p.Name, key = p.Key, code = p.Code }),
                });
            return Json(new
            {
                state = _admin.State(),
                shells = AdminShells.Names,
                device = auth.DeviceId,
                code = Code(devices.FirstOrDefault(d => d.Id == auth.DeviceId)),
                pending = auth.DeviceId != null && _adminPending.ContainsKey(auth.DeviceId),
            });
        });

        app.MapPost("/api/admin/register", async (HttpContext ctx) =>
        {
            if (AdminPhone(ctx, out var dev) is { } no) return no;
            var key = AdminProtocol.P256Key((await ReadBody<AdminRegisterRequest>(ctx))?.Key);
            if (key == null) return Error(400, "key must be a P-256 public key");
            if (_admin.State() == AdminClient.Off) return Error(409, "PC에서 관리자 터미널이 꺼져 있습니다");
            var name = AdminProtocol.CleanName(_auth.Devices.List().FirstOrDefault(d => d.Id == dev)?.Name);
            var p = new AdminPending(dev, name, Convert.ToBase64String(key), AdminProtocol.KeyCode(key), DateTime.UtcNow + AdminPendingFor);
            _adminPending[dev] = p;
            Log.Info($"admin: {name} ({dev}) asks to be registered, code {p.Code}");
            if (EventWaitHandle.TryOpenExisting(Brand.AdminRequestEventName(_port), out var ev)) using (ev) ev.Set();
            return Json(new { code = p.Code });
        });

        // The tray: answered (either way), do not show it again.
        app.MapPost("/api/admin/dismiss", async (HttpContext ctx) =>
        {
            if (!AuthOf(ctx).IsLocal) return Error(401, "local token required");
            return Json(new { removed = _adminPending.TryRemove((await ReadBody<AdminDeviceRequest>(ctx))?.Id ?? "", out _) });
        });

        // Takes a phone's right away (the tray; needs no UAC).
        app.MapPost("/api/admin/revoke", async (HttpContext ctx) =>
        {
            if (!AuthOf(ctx).IsLocal) return Error(401, "local token required");
            var id = (await ReadBody<AdminDeviceRequest>(ctx))?.Id ?? "";
            return await Task.Run(() => RevokeAdmin(id)) ? Results.NoContent() : Error(503, "PC의 관리자 터미널이 응답하지 않습니다. 잠시 뒤 다시 시도하세요");
        });

        app.MapPost("/api/admin/challenge", async (HttpContext ctx) =>
        {
            if (AdminPhone(ctx, out _) is { } no) return no;
            try
            {
                var a = await Task.Run(_admin.Challenge);
                return Json(new { nonce = a.Nonce, expires = a.Expires });
            }
            catch (AdminRefusedException ex) { return Refused(ex); }
        });

        app.MapPost("/api/admin/sessions", async (HttpContext ctx) =>
        {
            if (AdminPhone(ctx, out var dev) is { } no) return no;
            var req = await ReadBody<AdminOpenRequest>(ctx) ?? new AdminOpenRequest();
            var signed = Signed(AdminProtocol.OpOpen, dev, req, "");
            try
            {
                var (s, a) = await Task.Run(() => _sessions.CreateAdmin(_admin, signed, req.Title, req.Cols, req.Rows));
                // Revoked while it was being opened (the revoke only ends sessions it can see).
                if (!_auth.Devices.IsActive(dev))
                {
                    s.Kill();
                    return Error(401, "unauthorized");
                }
                Log.Info($"admin: session {s.Id} ({req.Shell}) opened by {dev}");
                return Json(new { session = s.Snapshot(), pub = a.Pub });
            }
            catch (AdminRefusedException ex)
            {
                Log.Warn($"admin: open by {dev} refused: {ex.Reason}");
                return Refused(ex);
            }
        });

        // The app was restarted and has no input key any more: a new one, signed for like opening.
        app.MapPost("/api/admin/sessions/{id}/attach", async (HttpContext ctx, string id) =>
        {
            if (AdminPhone(ctx, out var dev) is { } no) return no;
            var s = _sessions.Get(id);
            if (s is not { IsRunning: true, AdminDevice: not null }) return Error(404, "session not found");
            var req = await ReadBody<AdminOpenRequest>(ctx) ?? new AdminOpenRequest();
            try
            {
                var a = await Task.Run(() => _admin.Attach(Signed(AdminProtocol.OpAttach, dev, req, s.Snapshot().AdminSid ?? "")));
                Log.Info($"admin: session {id} attached again by {dev}");
                return Json(new { pub = a.Pub });
            }
            catch (AdminRefusedException ex) { return Refused(ex); }
        });
    }

    private static AdminRequest Signed(string op, string device, AdminOpenRequest r, string sid) => new()
    {
        Op = op, Device = device, Sid = sid, Nonce = r.Nonce ?? "", Expires = r.Expires, Pub = r.Pub ?? "", Sig = r.Sig ?? "",
        Shell = op == AdminProtocol.OpOpen ? r.Shell ?? "" : "", Cwd = op == AdminProtocol.OpOpen ? r.Cwd ?? "" : "",
    };

    /// <summary>A paired phone's app, or the answer that refuses anything else (browser, this PC; guests never get here).</summary>
    private static IResult? AdminPhone(HttpContext ctx, out string device)
    {
        device = AuthOf(ctx).DeviceId ?? "";
        return device.Length == 0 || AuthOf(ctx).IsGuest || FromBrowser(ctx) ? Error(403, "관리자 터미널은 등록한 폰의 앱에서만 열 수 있습니다") : null;
    }

    private static IResult Refused(AdminRefusedException ex) => Json(new { error = ex.Message, reason = ex.Reason }, ex.Reason == "unavailable" ? 503 : 409);

    /// <summary>Ends the phone's admin sessions and has its key removed from the broker. False when the broker could not be told.</summary>
    private bool RevokeAdmin(string id)
    {
        _adminPending.TryRemove(id, out _);
        foreach (var s in _sessions.All.Where(s => s.AdminDevice == id)) s.Kill();
        if (_admin.Devices().All(d => d.Id != id)) return true;
        try
        {
            _admin.Revoke(id);
            Log.Info($"admin: {id} removed from the admin terminal");
            return true;
        }
        catch (AdminRefusedException ex)
        {
            Log.Error($"admin: {id} is still registered with the broker: {ex.Message}");
            return false;
        }
    }

    /// <summary>The terminal of an admin session: like <see cref="RunHostWs"/>, but input frames are the phone's sealed ones and there is one connection.</summary>
    private async Task RunAdminWs(WsConn conn, HostSession s, int cols, int rows, int replayKb, CancellationTokenSource cts)
    {
        WsConn? old = null;
        _adminConns.AddOrUpdate(s.Id, conn, (_, was) => { old = was; return conn; });
        if (old != null) await old.CloseAsync(4409, "opened again");
        var a = s.Attach(SizePolicy.PhoneClient, cols, rows);
        Log.Info($"ws attach {s.Id} (admin): {conn.DeviceId} {cols}x{rows}");
        try
        {
            await conn.SendTextAsync(ControlMessages.Hello(a.Hello), cts.Token);
            await conn.SendChunkedAsync(ScrollbackFile.Tail(a.Replay, replayKb * 1024L), cts.Token);
            await conn.SendTextAsync(ControlMessages.ReplayEnd, cts.Token);
            var (c, r) = s.CurrentSize;
            await conn.SendTextAsync(ControlMessages.Size(c, r), cts.Token);
            var sender = PumpAsync(conn, a.Subscriber, cts.Token);
            await ReceiveLoop(conn, s.WriteSealed, (nc, nr) => s.ResizeClient(a.Client, nc, nr), cts.Token, logInput: false);
            cts.Cancel();
            try { await sender; } catch (OperationCanceledException) { }
        }
        finally
        {
            _adminConns.TryRemove(KeyValuePair.Create(s.Id, conn));
            s.Detach(a);
            Log.Info($"ws detach {s.Id} (admin)");
        }
    }
}
