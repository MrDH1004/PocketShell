using System.Buffers.Binary;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Serialization;
using Pkshell.Core.Util;

namespace Pkshell.Core.Admin;

/// <summary>
/// Admin terminals (DESIGN §20). <c>psh-admin.exe</c> in Program Files ("the broker") runs elevated and opens a shell only
/// for a request signed by a phone key that was approved at this PC. `psh serve` only carries the messages: it is not
/// elevated and is not trusted by the broker.
/// </summary>
public static class AdminProtocol
{
    /// <summary>Wire protocol of the broker. A change that old brokers cannot serve raises it (one more UAC approval at the PC), and so
    /// does a security fix in the broker, together with <see cref="MinVersion"/>: updates never replace the installed one.</summary>
    public const int Version = 1;
    /// <summary>Oldest installed broker this host works with.</summary>
    public const int MinVersion = 1;

    private const string Domain = "PocketShell admin request v1";
    private const string InputInfo = "PocketShell admin input v1";
    public const string OpOpen = "open", OpAttach = "attach", OpChallenge = "challenge", OpRevoke = "revoke";
    public const int NonceBytes = 32;

    /// <summary>
    /// What the phone signs: every field as int32 BE length + UTF-8, so no two different requests give the same bytes.
    /// </summary>
    public static byte[] Canonical(AdminRequest r)
    {
        using var ms = new MemoryStream();
        Span<byte> len = stackalloc byte[4];
        foreach (var f in new[] { Domain, r.Op, r.Nonce, r.Device, r.Shell, r.Cwd, r.Sid, r.Expires.ToString(CultureInfo.InvariantCulture), r.Pub })
        {
            var b = Encoding.UTF8.GetBytes(f);
            BinaryPrimitives.WriteInt32BigEndian(len, b.Length);
            ms.Write(len);
            ms.Write(b);
        }
        return ms.ToArray();
    }

    // SubjectPublicKeyInfo of an uncompressed P-256 point: fixed header (id-ecPublicKey, prime256v1), 0x04, X, Y.
    private static readonly byte[] P256Header = Convert.FromHexString("3059301306072A8648CE3D020106082A8648CE3D03010703420004");

    /// <summary>The key's DER bytes when <paramref name="base64"/> is exactly a P-256 public key on the curve, else null.</summary>
    public static byte[]? P256Key(string? base64)
    {
        if (base64 is not { Length: > 0 and < 200 }) return null;
        try
        {
            var der = Convert.FromBase64String(base64);
            if (der.Length != 91 || !der.AsSpan(0, P256Header.Length).SequenceEqual(P256Header)) return null;
            using var key = ECDsa.Create();
            key.ImportSubjectPublicKeyInfo(der, out int read); // refuses a point that is not on the curve
            return read == der.Length ? der : null;
        }
        catch (Exception ex) when (ex is FormatException or CryptographicException or PlatformNotSupportedException) { return null; } // the last: how CNG reports a point that is not on the curve
    }

    /// <summary>Code people compare on phone and PC: first 8 bytes of the key's SHA-256, "XXXX-XXXX-XXXX-XXXX".</summary>
    public static string KeyCode(byte[] der)
    {
        var h = Convert.ToHexString(SHA256.HashData(der).AsSpan(0, 8));
        return $"{h[..4]}-{h[4..8]}-{h[8..12]}-{h[12..]}";
    }

    public static bool Verify(byte[] keyDer, AdminRequest r)
    {
        try
        {
            var sig = Convert.FromBase64String(r.Sig);
            using var key = ECDsa.Create();
            key.ImportSubjectPublicKeyInfo(keyDer, out _);
            return key.VerifyData(Canonical(r), sig, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
        }
        catch (Exception ex) when (ex is FormatException or CryptographicException) { return false; }
    }

    /// <summary>
    /// Key for the input of one session: ECDH of the broker's fresh key with the phone key named in the signed request.
    /// The host in between learns neither private key, so it can pass input on but not make any.
    /// </summary>
    public static byte[] InputKey(ECDiffieHellman mine, byte[] theirDer, string nonce)
    {
        using var other = ECDiffieHellman.Create();
        other.ImportSubjectPublicKeyInfo(theirDer, out _);
        using var pub = other.PublicKey;
        var secret = mine.DeriveRawSecretAgreement(pub);
        try { return HKDF.DeriveKey(HashAlgorithmName.SHA256, secret, 32, Encoding.UTF8.GetBytes(nonce), Encoding.UTF8.GetBytes(InputInfo)); }
        finally { CryptographicOperations.ZeroMemory(secret); }
    }

    /// <summary>A device name as shown in approval windows and logs: one short line without control or direction characters.</summary>
    public static string CleanName(string? name)
    {
        var sb = new StringBuilder();
        foreach (var c in name ?? "")
        {
            if (sb.Length >= 40) break;
            var cat = char.GetUnicodeCategory(c);
            if (cat is UnicodeCategory.Control or UnicodeCategory.Format or UnicodeCategory.Surrogate or UnicodeCategory.PrivateUse
                or UnicodeCategory.OtherNotAssigned or UnicodeCategory.LineSeparator or UnicodeCategory.ParagraphSeparator) continue;
            sb.Append(c);
        }
        var s = sb.ToString().Trim();
        return s.Length > 0 ? s : "?";
    }

    /// <summary>Ids this host makes for paired devices: 16 lowercase hex digits.</summary>
    public static bool IsDeviceId(string? id) => id is { Length: 16 } && id.All(c => c is (>= '0' and <= '9') or (>= 'a' and <= 'f'));
}

/// <summary>First frame on a broker connection. Only what is in <see cref="AdminProtocol.Canonical"/> is signed.</summary>
public sealed class AdminRequest
{
    public int V { get; set; } = AdminProtocol.Version;
    public string Op { get; set; } = "";
    public string Nonce { get; set; } = "";
    public string Device { get; set; } = "";
    public string Shell { get; set; } = "";
    /// <summary>Start folder; empty = the user's profile folder.</summary>
    public string Cwd { get; set; } = "";
    /// <summary>attach: the session (the nonce it was opened with).</summary>
    public string Sid { get; set; } = "";
    /// <summary>The challenge's end, Unix milliseconds by the PC's clock.</summary>
    public long Expires { get; set; }
    /// <summary>The phone's key for this session's input (P-256 SubjectPublicKeyInfo, base64).</summary>
    public string Pub { get; set; } = "";
    public string Sig { get; set; } = "";
    public int Cols { get; set; }
    public int Rows { get; set; }
}

public sealed class AdminAnswer
{
    public int V { get; set; } = AdminProtocol.Version;
    public bool Ok { get; set; }
    /// <summary>One of <see cref="AdminErrors"/> when not ok.</summary>
    public string? Error { get; set; }
    public string? Detail { get; set; }
    public string? Nonce { get; set; }
    public long Expires { get; set; }
    /// <summary>The broker's key for this session's input.</summary>
    public string? Pub { get; set; }
    public string? Sid { get; set; }
    public int Pid { get; set; }
    public string? Cwd { get; set; }
}

public static class AdminErrors
{
    public const string BadRequest = "bad-request", Version = "version", UnknownDevice = "unknown-device", Nonce = "nonce", Expired = "expired",
        Signature = "signature", Shell = "shell", Folder = "folder", Limit = "limit", NoSession = "no-session", Start = "start";

    public static string Korean(string? error, string? detail) => error switch
    {
        UnknownDevice => "이 폰은 관리자 터미널에 등록되어 있지 않습니다. 다시 등록하세요",
        Nonce or Expired => "확인 시간이 지났습니다. 다시 시도하세요",
        Signature => "폰의 서명이 맞지 않습니다. 관리자 터미널 등록을 다시 하세요",
        Shell => "관리자로 열 수 없는 셸입니다",
        Folder => "관리자로 열 수 없는 폴더입니다: " + detail,
        Limit => "관리자 세션이 너무 많습니다. 쓰지 않는 세션을 먼저 끝내세요",
        NoSession => "관리자 세션이 끝났습니다",
        Version => "PC의 관리자 구성요소를 업데이트해야 합니다. PC의 트레이 메뉴에서 승인하세요",
        Start => "관리자 셸을 시작하지 못했습니다" + (string.IsNullOrEmpty(detail) ? "" : ": " + detail),
        _ => "관리자 터미널 요청이 거부되었습니다",
    };
}

/// <summary>A phone whose key was approved at this PC (devices.json in the broker's folder; only administrators can write it).</summary>
public sealed class AdminDevice
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    /// <summary>P-256 SubjectPublicKeyInfo, base64.</summary>
    public string Key { get; set; } = "";
    public string AddedAt { get; set; } = "";
}

/// <summary>config.json in the broker's folder.</summary>
public sealed class AdminConfig
{
    public int Protocol { get; set; }
    public string Version { get; set; } = "";
    /// <summary>The Windows user this was set up for.</summary>
    public string UserSid { get; set; } = "";
    /// <summary>psh.exe that may connect.</summary>
    public string HostExe { get; set; } = "";
}

[JsonSourceGenerationOptions(PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase, PropertyNameCaseInsensitive = true, WriteIndented = false)]
[JsonSerializable(typeof(AdminRequest))]
[JsonSerializable(typeof(AdminAnswer))]
[JsonSerializable(typeof(AdminConfig))]
[JsonSerializable(typeof(List<AdminDevice>))]
internal partial class AdminJson : JsonSerializerContext;
