using System.Diagnostics;
using System.Formats.Tar;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;

namespace Pkshell.Core.Files.Archives;

/// <summary>
/// Windows' own System32\tar.exe (bsdtar / libarchive) for 7z and RAR. It only converts between a tar stream on its
/// standard input or output and the archive: it never gets a file name to write or a list of files, so entry names
/// cannot become options and nothing it does can land outside the staging folder.
/// </summary>
internal sealed partial class WindowsTar : IDisposable
{
    public static readonly string Exe = Path.Combine(Environment.SystemDirectory, "tar.exe");

    /// <summary>What this PC's tar.exe proved to do, tried once (Windows versions differ).</summary>
    public static (bool Write7z, bool Read7z, bool ReadRar) Can => Tested.Value;
    private static readonly Lazy<(bool, bool, bool)> Tested = new(SelfTest);

    /// <summary>Level 1: on text ten times as fast as the default, 11 % bigger.</summary>
    private static readonly string[] Write7zArgs = ["--options", "7zip:compression-level=1", "-cf", "-", "--format", "7zip", "@-"];

    private const int AccessViolation = unchecked((int)0xC0000005);
    private const string BadName = "Windows 압축 도구가 다루지 못하는 이름(이모지 등)이 들어 있음";

    private readonly Process _process;
    private readonly StringBuilder _errors = new();
    private readonly CancellationTokenRegistration _kill;

    private WindowsTar(IEnumerable<string> args, string? tempDir, CancellationToken ct)
    {
        var psi = new ProcessStartInfo(Exe)
        {
            UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = Environment.SystemDirectory,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardErrorEncoding = Ansi, StandardOutputEncoding = Ansi,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        psi.Environment.Remove("TAR_READER_OPTIONS");
        psi.Environment.Remove("TAR_WRITER_OPTIONS");
        if (tempDir != null) psi.Environment["TMP"] = psi.Environment["TEMP"] = tempDir; // libarchive collects a 7z there
        _process = Process.Start(psi) ?? throw new IOException("tar.exe");
        try { _process.PriorityClass = ProcessPriorityClass.BelowNormal; }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { /* already done */ }
        _process.ErrorDataReceived += (_, e) => { if (e.Data != null) lock (_errors) if (_errors.Length < 8000) _errors.AppendLine(e.Data); };
        _process.BeginErrorReadLine();
        _kill = ct.Register(Kill);
    }

    /// <summary>The ANSI code page tar.exe talks in.</summary>
    private static Encoding Ansi => CodePagesEncodingProvider.Instance.GetEncoding(0) ?? Encoding.UTF8;

    public Stream Input => _process.StandardInput.BaseStream;
    public Stream Output => _process.StandardOutput.BaseStream;

    /// <summary>Takes a tar stream on <see cref="Input"/>, gives a 7z on <see cref="Output"/> (padded, see <see cref="Trim7z"/>).</summary>
    public static WindowsTar Create7z(string tempDir, CancellationToken ct) => new(Write7zArgs, tempDir, ct);

    /// <summary>
    /// The archive's entries as a pax tar on <see cref="Output"/>. -P keeps the names as they are (they are checked here,
    /// not quietly changed).
    /// </summary>
    public static WindowsTar Read(string archive, CancellationToken ct) => new(["-P", "-cf", "-", "--format", "pax", "@" + archive], null, ct);

    private static WindowsTar List(string archive, CancellationToken ct) => new(["-P", "-tvf", archive], null, ct);

    /// <summary>Names and sizes from the archive's own directory, without unpacking. A name outside the ANSI code page shows its nearest letters.</summary>
    public static IEnumerable<(string Name, bool Dir, long Size)> ListEntries(string archive, CancellationToken ct)
    {
        using var tar = List(archive, ct);
        while (tar._process.StandardOutput.ReadLine() is { } line)
        {
            var m = ListLine().Match(line);
            if (!m.Success) continue;
            var name = Unescape(m.Groups["name"].Value);
            if (m.Groups["type"].Value == "l" && name.IndexOf(" -> ", StringComparison.Ordinal) is > 0 and var i) name = name[..i];
            yield return (name, m.Groups["type"].Value == "d", long.TryParse(m.Groups["size"].Value, out var size) ? size : 0);
        }
        ct.ThrowIfCancellationRequested();
        tar.Finish(null);
    }

    [GeneratedRegex(@"^(?<type>.)\S{9,10}\s+\d+\s+\S+\s+\S+\s+(?<size>\d+)\s+\S+\s+\S+\s+\S+\s(?<name>.+)$")]
    private static partial Regex ListLine();

    /// <summary>bsdtar prints a backslash as "\\" and what is not printable in octal ("\012").</summary>
    private static string Unescape(string s) => !s.Contains('\\') ? s
        : Escape().Replace(s, m => m.Value == @"\\" ? @"\" : ((char)Convert.ToInt32(m.Value[1..], 8)).ToString());

    [GeneratedRegex(@"\\\\|\\[0-7]{3}")]
    private static partial Regex Escape();

    /// <summary>
    /// Waits for the end and throws when tar.exe reported a problem; <paramref name="archive"/> (reading): asked again
    /// what is wrong with it when it gave no reason. Returns its warnings (entries it could not take).
    /// </summary>
    public List<string> Finish(string? archive)
    {
        _process.WaitForExit();
        string text;
        lock (_errors) text = _errors.ToString();
        if (_process.ExitCode == 0) return [.. text.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).Select(Clean)];
        if (_process.ExitCode == AccessViolation || text.Contains("unreadable filename", StringComparison.Ordinal))
            throw new ArchiveException(ArchiveException.Unsupported, BadName);
        if (archive != null && text.Contains("(null)", StringComparison.Ordinal)) text = Diagnose(archive);
        if (text.Contains("ncrypt", StringComparison.Ordinal))
            throw new ArchiveException(ArchiveException.Encrypted, "암호가 걸린 압축 파일: 지원하지 않음");
        var why = Clean(text.Split('\n').FirstOrDefault(l => l.Trim().Length > 0) ?? $"tar.exe {_process.ExitCode}");
        throw new ArchiveException(ArchiveException.Damaged, $"손상되었거나 지원하지 않는 압축 파일 ({why})");
    }

    private static string Clean(string line) => line.Trim().Replace("tar.exe: ", "");

    /// <summary>Copying gives no reason for a refused entry; unpacking to nowhere does. Stopped after a few seconds.</summary>
    private static string Diagnose(string archive)
    {
        using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        using var tar = new WindowsTar(["-P", "-xOf", archive], null, stop.Token);
        try { tar.Output.CopyTo(Stream.Null); }
        catch (IOException) { /* stopped */ }
        tar._process.WaitForExit();
        lock (tar._errors) return tar._errors.ToString();
    }

    private void Kill()
    {
        try { _process.Kill(); }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { /* already gone */ }
    }

    public void Dispose()
    {
        _kill.Dispose();
        Kill();
        _process.WaitForExit(5000); // its files in the staging folder are closed after this
        _process.Dispose();
    }

    /// <summary>bsdtar fills its last output block with zeros; the 7z header says where the archive ends.</summary>
    public static void Trim7z(FileStream file)
    {
        var head = new byte[32];
        file.Position = 0;
        file.ReadExactly(head);
        if (!Magic7z.SequenceEqual(head.AsSpan(0, 6))) throw new IOException("tar.exe did not write a 7z file");
        var end = 32 + BitConverter.ToInt64(head, 12) + BitConverter.ToInt64(head, 20);
        if (end < 32 || end > file.Length) throw new IOException("7z file is incomplete");
        file.SetLength(end);
    }

    public static ReadOnlySpan<byte> Magic7z => [0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C];
    public static ReadOnlySpan<byte> MagicRar => "Rar!\u001a\u0007"u8;

    /// <summary>A path tar.exe can open: its arguments are in the ANSI code page and it knows no long paths.</summary>
    public static bool TakesPath(string path) => path.Length < 240 && FitsAnsi(path, exact: true);

    /// <summary>False for a name that stops tar.exe: characters its code page has nothing for (emoji on Korean Windows).</summary>
    public static bool TakesName(string name) => FitsAnsi(name, exact: false);

    private static bool FitsAnsi(string s, bool exact)
    {
        if (GetACP() == 65001) return true;
        const uint noBestFit = 0x400;
        return WideCharToMultiByte(0, exact ? noBestFit : 0, s, s.Length, null, 0, IntPtr.Zero, out var lost) > 0 && !lost;
    }

    [DllImport("kernel32.dll")]
    private static extern uint GetACP();

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern int WideCharToMultiByte(uint codePage, uint flags, string wide, int wideLength, byte[]? bytes, int byteLength, IntPtr defaultChar, out bool usedDefault);

    // "a.txt" ("ok", stored) in a RAR 5 archive: tar.exe cannot make one to try itself with.
    private const string RarSample = "UmFyIRoHAQDFGjMyAwEAABaww/0SAgICBAIgR93ceQAABWEudHh0b2sZsjo1AwUAAA==";

    private static (bool, bool, bool) SelfTest()
    {
        if (!File.Exists(Exe)) return (false, false, false);
        DirectoryInfo? dir = null;
        try
        {
            dir = Directory.CreateTempSubdirectory("psh-tar-test-");
            using var limit = new CancellationTokenSource(TimeSpan.FromSeconds(20));
            var file = Path.Combine(dir.FullName, "t.7z");
            var seven = Try(() =>
            {
                using (var tar = Create7z(dir.FullName, limit.Token))
                {
                    using (var w = new TarWriter(tar.Input, TarEntryFormat.Pax))
                        w.WriteEntry(new PaxTarEntry(TarEntryType.RegularFile, "폴더/a.txt") { DataStream = new MemoryStream("ok"u8.ToArray()) });
                    using var f = new FileStream(file, FileMode.Create, FileAccess.ReadWrite);
                    tar.Output.CopyTo(f);
                    tar.Finish(null);
                    Trim7z(f);
                }
                return Reads(file, "폴더/a.txt", limit.Token);
            });
            var rar = Path.Combine(dir.FullName, "t.rar");
            File.WriteAllBytes(rar, Convert.FromBase64String(RarSample));
            return (seven, seven, Try(() => Reads(rar, "a.txt", limit.Token)));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return (false, false, false); }
        finally
        {
            try { dir?.Delete(recursive: true); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { /* temp folder */ }
        }
    }

    private static bool Try(Func<bool> test)
    {
        try { return test(); }
        catch (Exception ex) when (ex is IOException or ArchiveException or InvalidDataException or System.ComponentModel.Win32Exception or OperationCanceledException) { return false; }
    }

    private static bool Reads(string file, string name, CancellationToken ct)
    {
        using var tar = Read(file, ct);
        using var reader = new TarReader(tar.Output);
        var e = reader.GetNextEntry();
        if (e?.Name != name || e.DataStream == null) return false;
        using var text = new StreamReader(e.DataStream);
        if (text.ReadToEnd() != "ok") return false;
        tar.Output.CopyTo(Stream.Null);
        tar.Finish(null);
        return ListEntries(file, ct).Any(l => l.Name == name && l.Size == 2);
    }
}
