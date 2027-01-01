using System.Security.Cryptography;
using Pkshell.Core.Util;

namespace Pkshell.Core.Admin;

/// <summary>
/// Decides about requests in the broker: one-time challenges and signatures of approved phones. Challenges live in memory
/// only, so nothing signed for an earlier broker process is ever accepted.
/// </summary>
public sealed class AdminGate
{
    public static readonly TimeSpan ChallengeLifetime = TimeSpan.FromMinutes(2);
    public const int MaxOpen = 64;

    private readonly Func<IReadOnlyList<AdminDevice>> _devices;
    private readonly Func<DateTimeOffset> _clock;
    private readonly object _gate = new();
    private readonly List<(string Nonce, long Expires)> _open = new();

    public AdminGate(Func<IReadOnlyList<AdminDevice>> devices, Func<DateTimeOffset>? clock = null)
    {
        _devices = devices;
        _clock = clock ?? (() => DateTimeOffset.UtcNow);
    }

    public (string Nonce, long Expires) Challenge()
    {
        var nonce = Ids.Base64Url(RandomNumberGenerator.GetBytes(AdminProtocol.NonceBytes));
        var c = (nonce, (_clock() + ChallengeLifetime).ToUnixTimeMilliseconds());
        lock (_gate)
        {
            Prune();
            if (_open.Count >= MaxOpen) _open.RemoveAt(0);
            _open.Add(c);
        }
        return c;
    }

    /// <summary>The phone that signed this request, or the reason it is refused. A challenge is used up by the first try.</summary>
    public AdminDevice? Check(AdminRequest r, out string error)
    {
        error = AdminErrors.BadRequest;
        if (r.V != AdminProtocol.Version) { error = AdminErrors.Version; return null; }
        if (r.Op is not (AdminProtocol.OpOpen or AdminProtocol.OpAttach)) return null;
        if (r.Nonce.Length > 100 || r.Shell.Length > 40 || r.Cwd.Length > 1024 || r.Sid.Length > 100 || r.Sig.Length > 200) return null;
        if (!AdminProtocol.IsDeviceId(r.Device) || AdminProtocol.P256Key(r.Pub) == null) return null;
        long expires = 0;
        bool known;
        lock (_gate)
        {
            int i = _open.FindIndex(c => c.Nonce == r.Nonce);
            known = i >= 0;
            if (known)
            {
                expires = _open[i].Expires;
                _open.RemoveAt(i);
            }
        }
        if (!known) { error = AdminErrors.Nonce; return null; }
        if (r.Expires != expires || _clock().ToUnixTimeMilliseconds() >= expires) { error = AdminErrors.Expired; return null; }
        var dev = _devices().FirstOrDefault(d => d.Id == r.Device);
        if (dev == null || AdminProtocol.P256Key(dev.Key) is not { } key) { error = AdminErrors.UnknownDevice; return null; }
        if (!AdminProtocol.Verify(key, r)) { error = AdminErrors.Signature; return null; }
        error = "";
        return dev;
    }

    private void Prune()
    {
        long now = _clock().ToUnixTimeMilliseconds();
        _open.RemoveAll(c => c.Expires <= now);
    }
}
