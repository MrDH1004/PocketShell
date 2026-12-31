using System.Runtime.InteropServices;
using System.Text;

namespace Pkshell.Core.Files.Archives;

/// <summary>An archive job or listing that cannot go on; the message is shown on the phone as it is.</summary>
public sealed class ArchiveException(string code, string message, Exception? inner = null) : Exception(message, inner)
{
    public const string Encrypted = "encrypted", Damaged = "damaged", Unsafe = "unsafe", Unsupported = "unsupported", Space = "space", Failed = "failed", Interrupted = "interrupted";

    public string Code { get; } = code;
}

/// <summary>Notes about single entries (left out, renamed, not written): all counted, the first <see cref="Max"/> kept.</summary>
public sealed class ArchiveNotes
{
    public const int Max = 200;
    private readonly List<string> _list = [];

    public int Count { get; private set; }

    public ArchiveNotes() { }

    internal ArchiveNotes(IEnumerable<string> kept, int count) => (_list, Count) = ([.. kept], count);

    public void Add(string note)
    {
        lock (_list)
        {
            Count++;
            if (_list.Count < Max) _list.Add(note);
        }
    }

    public List<string> ToList() { lock (_list) return [.. _list]; }
}

/// <summary>Entry names of an archive, which anyone may have written, turned into paths below the extraction folder.</summary>
public static class ArchiveNames
{
    /// <summary>Folders in folders: far above real archives, far below what a recursive delete can take.</summary>
    public const int MaxDepth = 128;
    private const int MaxLength = 4000;

    private static readonly HashSet<string> Devices = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$", "CLOCK$",
        "COM0", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "COM¹", "COM²", "COM³",
        "LPT0", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9", "LPT¹", "LPT²", "LPT³",
    };

    /// <summary>
    /// The path parts of an entry name (none = the archive's own root, "./"). A name that could leave the folder or
    /// reach something that is not a plain file (absolute, "..", drive or stream ":", device name) refuses the whole
    /// archive. Characters Windows does not take, and a dot or space at the end, become "_" (<paramref name="changed"/>).
    /// </summary>
    public static List<string> Parts(string name, out bool changed)
    {
        changed = false;
        if (name.Length > MaxLength) throw Unsafe(name[..60] + "…", "이름이 너무 김");
        if (name.StartsWith('/') || name.StartsWith('\\')) throw Unsafe(name, "절대 경로");
        var parts = new List<string>();
        foreach (var raw in name.Split('/', '\\'))
        {
            if (raw is "" or ".") continue;
            if (raw.Contains(':')) throw Unsafe(name, "드라이브 또는 스트림 이름");
            var bare = raw.TrimEnd(' ', '.');
            if (bare.Length == 0) throw Unsafe(name, "상위 폴더");
            if (IsDevice(bare)) throw Unsafe(name, "Windows 예약 이름");
            var part = new StringBuilder(raw.Length);
            foreach (var c in raw) part.Append(c < ' ' || "<>\"|?*".Contains(c) ? '_' : c);
            for (var i = part.Length - 1; i >= 0 && part[i] is ' ' or '.'; i--) part[i] = '_';
            var clean = part.ToString();
            if (clean.Length > 255) throw Unsafe(name[..60] + "…", "이름이 너무 김");
            changed |= clean != raw;
            parts.Add(clean);
        }
        if (parts.Count > MaxDepth) throw Unsafe(name[..Math.Min(60, name.Length)] + "…", "폴더가 너무 깊음");
        return parts;
    }

    private static bool IsDevice(string part)
    {
        var dot = part.IndexOf('.');
        return Devices.Contains((dot < 0 ? part : part[..dot]).TrimEnd(' '));
    }

    /// <summary>Refuses a link whose target is outside the archive (links inside it are only left out).</summary>
    public static void CheckLink(string name, string target, bool fromRoot)
    {
        if (target.StartsWith('/') || target.StartsWith('\\') || target.Contains(':')) throw Unsafe(name, "바깥을 가리키는 링크");
        var depth = fromRoot ? 0 : name.TrimEnd('/', '\\').Split('/', '\\').Count(p => p is not ("" or ".")) - 1;
        foreach (var p in target.Split('/', '\\'))
        {
            if (p is "" or ".") continue;
            depth += p.TrimEnd(' ') == ".." ? -1 : 1;
            if (depth < 0) throw Unsafe(name, "바깥을 가리키는 링크");
        }
    }

    private static ArchiveException Unsafe(string name, string why) =>
        new(ArchiveException.Unsafe, $"안전하지 않은 항목이 있어 풀지 않음: {name} ({why})");

    /// <summary>"backup.tar.gz" → "backup": the folder an archive is extracted into.</summary>
    public static string FolderFor(string archive)
    {
        var name = Path.GetFileName(archive);
        foreach (var ext in new[] { ".tar.gz", Path.GetExtension(name) })
        {
            if (ext.Length > 0 && name.EndsWith(ext, StringComparison.OrdinalIgnoreCase)) { name = name[..^ext.Length]; break; }
        }
        name = name.TrimEnd(' ', '.');
        return name.Length == 0 ? "압축 해제" : IsDevice(name) ? "_" + name : name;
    }
}

/// <summary>
/// Names in a ZIP without the UTF-8 flag: UTF-8 when the bytes are valid UTF-8 (macOS and others leave the flag out),
/// else CP949, which Korean Windows programs write.
/// </summary>
internal sealed class LegacyZipNames : Encoding
{
    private static readonly Encoding Utf8Strict = new UTF8Encoding(false, throwOnInvalidBytes: true);
    private static readonly Encoding Cp949 = CodePagesEncodingProvider.Instance.GetEncoding(949) ?? Latin1;

    private static string Decode(byte[] bytes, int index, int count)
    {
        try { return Utf8Strict.GetString(bytes, index, count); }
        catch (DecoderFallbackException) { return Cp949.GetString(bytes, index, count); }
    }

    public override string GetString(byte[] bytes, int index, int count) => Decode(bytes, index, count);
    public override int GetCharCount(byte[] bytes, int index, int count) => Decode(bytes, index, count).Length;
    public override int GetChars(byte[] bytes, int byteIndex, int byteCount, char[] chars, int charIndex)
    {
        var s = Decode(bytes, byteIndex, byteCount);
        s.CopyTo(0, chars, charIndex, s.Length);
        return s.Length;
    }

    public override int GetByteCount(char[] chars, int index, int count) => UTF8.GetByteCount(chars, index, count);
    public override int GetBytes(char[] chars, int charIndex, int charCount, byte[] bytes, int byteIndex) => UTF8.GetBytes(chars, charIndex, charCount, bytes, byteIndex);
    public override int GetMaxByteCount(int charCount) => UTF8.GetMaxByteCount(charCount);
    public override int GetMaxCharCount(int byteCount) => byteCount + 1;
}

/// <summary>CRC-32 of ZIP entries: .NET 8 reads a ZIP without checking it.</summary>
internal struct Crc32
{
    private static readonly uint[] Table = MakeTable();
    private uint _state = uint.MaxValue;

    public Crc32() { }

    public readonly uint Value => ~_state;

    public void Add(ReadOnlySpan<byte> data)
    {
        var s = _state;
        foreach (var b in data) s = Table[(byte)(s ^ b)] ^ (s >> 8);
        _state = s;
    }

    private static uint[] MakeTable()
    {
        var t = new uint[256];
        for (uint i = 0; i < 256; i++)
        {
            var c = i;
            for (var k = 0; k < 8; k++) c = (c & 1) != 0 ? 0xEDB88320 ^ (c >> 1) : c >> 1;
            t[i] = c;
        }
        return t;
    }
}

/// <summary>Stops a job before it fills the drive of <paramref name="dir"/>: a part of it always stays free.</summary>
internal sealed class SpaceGuard
{
    private const long Step = 32L << 20;
    private readonly string _dir;
    private readonly long _reserve;
    private readonly Func<string, (long Free, long Total)?> _read;
    private long _since;

    public SpaceGuard(string dir, Func<string, (long Free, long Total)?>? read = null)
    {
        _dir = dir;
        _read = read ?? Read;
        _reserve = _read(dir) is { } d ? Math.Min(1L << 30, d.Total / 20) : 0;
    }

    /// <summary>Refuses <paramref name="bytes"/> more bytes when they do not fit.</summary>
    public void Need(long bytes)
    {
        if (_read(_dir) is { } d && (bytes > d.Free || d.Free - bytes < _reserve))
            throw new ArchiveException(ArchiveException.Space, $"디스크 공간 부족: {Mb(bytes)} 필요, {Mb(Math.Max(0, d.Free - _reserve))} 사용 가능");
    }

    /// <summary>Counts written bytes; looks at the drive again every <see cref="Step"/>.</summary>
    public void Wrote(long bytes)
    {
        _since += bytes;
        if (_since < Step) return;
        _since = 0;
        Need(0);
    }

    private static string Mb(long bytes) => bytes >= 1L << 30 ? $"{bytes / (double)(1L << 30):0.0} GB" : $"{(bytes + (1 << 20) - 1) >> 20} MB";

    private static (long, long)? Read(string dir) =>
        GetDiskFreeSpaceEx(dir.EndsWith('\\') ? dir : dir + "\\", out var free, out var total, out _) ? ((long)Math.Min(free, long.MaxValue), (long)Math.Min(total, long.MaxValue)) : null;

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true, EntryPoint = "GetDiskFreeSpaceExW")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetDiskFreeSpaceEx(string dir, out ulong free, out ulong total, out ulong totalFree);
}

/// <summary>
/// The hidden half of a job: a folder of its own next to the result (".psh-&lt;id&gt;.part"), renamed out of it only when
/// complete and deleted in every other case. The ledger in the data folder remembers it, so the next start removes what
/// a killed host or a power cut left behind.
/// </summary>
internal sealed class Staging : IDisposable
{
    private const string Prefix = ".psh-", Suffix = ".part";
    private static readonly object Gate = new();
    private readonly string? _ledger;

    public string Path { get; }

    public Staging(string dir, string? ledger)
    {
        if (!Directory.Exists(dir)) throw new DirectoryNotFoundException(dir);
        _ledger = ledger;
        Path = System.IO.Path.Combine(dir, $"{Prefix}{Guid.NewGuid():N}{Suffix}");
        Edit(ledger, l => l.Add(Path)); // first: a host killed right after this line still leaves a trace
        try { Directory.CreateDirectory(Path); }
        catch { Edit(ledger, l => l.Remove(Path)); throw; }
    }

    public void Dispose()
    {
        if (Remove(Path)) Edit(_ledger, l => l.Remove(Path));
    }

    /// <summary>Deletes what earlier runs left. A folder on a drive that is not there now stays listed.</summary>
    public static int CleanLeftovers(string ledger, List<string> left)
    {
        var done = left.Where(p => !IsStaging(p) || (Directory.Exists(System.IO.Path.GetPathRoot(p)) && Remove(p))).ToList();
        if (done.Count > 0) Edit(ledger, l => l.RemoveAll(done.Contains));
        return done.Count;
    }

    internal static bool IsStaging(string path)
    {
        var name = System.IO.Path.GetFileName(path);
        return System.IO.Path.IsPathFullyQualified(path) && name.Length == Prefix.Length + 32 + Suffix.Length
            && name.StartsWith(Prefix, StringComparison.Ordinal) && name.EndsWith(Suffix, StringComparison.Ordinal)
            && Guid.TryParseExact(name[Prefix.Length..^Suffix.Length], "N", out _);
    }

    private static bool Remove(string path)
    {
        for (var i = 0; ; i++) // a virus scanner may hold a new file for a moment
        {
            try
            {
                if (Directory.Exists(path)) Directory.Delete(path, recursive: true);
                return true;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                if (i == 10) return false; // stays in the ledger for the next start
                Thread.Sleep(200);
            }
        }
    }

    public static List<string> ReadLedger(string ledger)
    {
        lock (Gate) return File.Exists(ledger) ? [.. File.ReadAllLines(ledger).Where(l => l.Length > 0)] : [];
    }

    private static void Edit(string? ledger, Action<List<string>> change)
    {
        if (ledger == null) return;
        lock (Gate)
        {
            var list = ReadLedger(ledger);
            change(list);
            File.WriteAllLines(ledger, list);
        }
    }
}
