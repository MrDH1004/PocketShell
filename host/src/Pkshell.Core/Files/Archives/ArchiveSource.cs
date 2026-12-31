using System.Formats.Tar;
using System.IO.Compression;

namespace Pkshell.Core.Files.Archives;

internal enum EntryKind { File, Folder, Symlink, Hardlink, Other }

/// <summary>One entry as the archive names it. <see cref="Open"/> is valid until the next entry is read.</summary>
internal sealed record ArchiveEntry(string Name, EntryKind Kind, long Size, DateTime? Modified, string Target, uint? Crc, Func<Stream> Open);

/// <summary>One line of a contents list.</summary>
public sealed record ArchiveListEntry(string Name, bool Dir, long Size);

/// <summary>
/// What an archive holds: counts and size of everything, the first <see cref="ArchiveSource.MaxListed"/> entries
/// (<see cref="More"/>: there are others), <see cref="Partial"/> when reading took too long and the counts are of a part,
/// <see cref="Problem"/> when it will not be extracted.
/// </summary>
public sealed record ArchiveListing(string Path, string Format, int Files, int Folders, long Size, long PackedSize, List<ArchiveListEntry> Entries, bool More, bool Partial, string? Problem);

/// <summary>
/// Reads an archive front to back. The kind is told by the first bytes, not by the name: ZIP, TAR and TAR.GZ with .NET,
/// 7z and RAR through Windows' tar.exe. tar.exe never gets anything else: it also knows formats that name other files
/// of the PC as their contents (mtree).
/// </summary>
internal abstract class ArchiveSource : IDisposable
{
    public const int MaxListed = 3000;
    /// <summary>Entries one archive may have (each becomes a file on the disk).</summary>
    public const int MaxEntries = 1_000_000;
    public static readonly TimeSpan ListLimit = TimeSpan.FromSeconds(20);

    public abstract string Format { get; }
    public ArchiveNotes Notes { get; init; } = new();

    /// <summary>Bytes to be written, or -1 when only reading everything would tell; then <see cref="Position"/> of <see cref="Packed"/> is the progress.</summary>
    public virtual long Total => -1;
    public virtual long Packed => 0;
    public virtual long Position => 0;

    protected abstract IEnumerable<ArchiveEntry> Read();
    /// <summary>After the last entry: throws when the archive turned out damaged.</summary>
    protected virtual void Finish() { }
    /// <summary>The real reason behind a read error, when the source knows more.</summary>
    protected virtual void Explain() { }
    public abstract void Dispose();

    /// <summary>The entries; whatever goes wrong while reading them is an <see cref="ArchiveException"/>.</summary>
    public IEnumerable<ArchiveEntry> Entries()
    {
        using var it = Read().GetEnumerator();
        for (var n = 0; Guard(it.MoveNext); n++)
        {
            if (n >= MaxEntries) throw new ArchiveException(ArchiveException.Unsafe, $"항목이 {MaxEntries:N0}개를 넘어 풀지 않음");
            yield return it.Current;
        }
        Guard(() => { Finish(); return true; });
    }

    public T Guard<T>(Func<T> read)
    {
        try { return read(); }
        catch (Exception ex) when (ex is InvalidDataException or IOException or FormatException or ArgumentException or NotSupportedException or OverflowException or InvalidOperationException)
        {
            Explain();
            throw new ArchiveException(ArchiveException.Damaged, $"손상되었거나 지원하지 않는 압축 파일 ({ex.Message})", ex);
        }
    }

    public static ArchiveSource Open(string path, CancellationToken ct)
    {
        FileStream file;
        try { file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete, 1 << 16, FileOptions.SequentialScan); }
        catch (IOException ex) when (ex is not (FileNotFoundException or DirectoryNotFoundException)) { throw new ArchiveException(ArchiveException.Failed, $"압축 파일을 열 수 없음: {ex.Message}", ex); }
        try
        {
            var kind = Sniff(file);
            switch (kind)
            {
                case "zip": return new ZipSource(file, ct);
                case "tar": case "tar.gz": return new TarSource(file, kind == "tar.gz", ct);
                case "7z" when WindowsTar.Can.Read7z:
                case "rar" when WindowsTar.Can.ReadRar:
                    return new WindowsTarSource(path, kind, file, ct);
                default:
                    throw new ArchiveException(ArchiveException.Unsupported, kind == null ? "압축 파일이 아니거나 지원하지 않는 형식" : $"이 PC의 Windows는 {kind} 파일을 풀 수 없음");
            }
        }
        catch { file.Dispose(); throw; }
    }

    private static string? Sniff(FileStream file)
    {
        var head = new byte[512];
        var n = file.ReadAtLeast(head, head.Length, throwOnEndOfStream: false);
        file.Position = 0;
        var h = head.AsSpan(0, n);
        if (h.StartsWith("PK\x3\x4"u8) || h.StartsWith("PK\x5\x6"u8)) return "zip";
        if (h.StartsWith(WindowsTar.Magic7z)) return "7z";
        if (h.StartsWith(WindowsTar.MagicRar)) return "rar";
        if (h.StartsWith((ReadOnlySpan<byte>)[0x1F, 0x8B])) return "tar.gz";
        return n == 512 && IsTarHeader(h) ? "tar" : null;
    }

    /// <summary>A tar header carries the sum of its own bytes (old ones have no "ustar" mark).</summary>
    private static bool IsTarHeader(ReadOnlySpan<byte> h)
    {
        var sum = 0;
        for (var i = 0; i < 512; i++) sum += i is >= 148 and < 156 ? ' ' : h[i];
        var stored = 0;
        var any = false;
        foreach (var b in h.Slice(148, 8))
        {
            if (b is >= (byte)'0' and <= (byte)'7') { stored = stored * 8 + b - '0'; any = true; }
            else if (any) break;
        }
        return any && stored == sum;
    }

    /// <summary>Contents for the phone; reading stops after <paramref name="limit"/> (a big TAR.GZ has no directory).</summary>
    public static ArchiveListing List(string path, TimeSpan limit, CancellationToken ct)
    {
        using var time = CancellationTokenSource.CreateLinkedTokenSource(ct);
        time.CancelAfter(limit);
        int files = 0, folders = 0;
        long size = 0;
        var listed = new List<ArchiveListEntry>();
        var partial = false;
        string? problem = null;
        using var source = Open(path, time.Token);
        void Note(string name, bool dir, long bytes)
        {
            if (dir) folders++; else files++;
            size += bytes;
            if (listed.Count < MaxListed) listed.Add(new ArchiveListEntry(name.Replace('\\', '/').TrimEnd('/'), dir, bytes));
            if (problem != null) return;
            try { ArchiveNames.Parts(name, out _); }
            catch (ArchiveException ex) { problem = ex.Message; }
        }
        try
        {
            if (source is WindowsTarSource tar)
                foreach (var (name, dir, bytes) in tar.List()) Note(name, dir, bytes);
            else
                foreach (var e in source.Entries())
                {
                    time.Token.ThrowIfCancellationRequested();
                    Note(e.Name, e.Kind == EntryKind.Folder, e.Size);
                }
        }
        catch (Exception ex) when (ex is OperationCanceledException or ArchiveException && time.IsCancellationRequested)
        {
            ct.ThrowIfCancellationRequested();
            partial = true;
        }
        catch (ArchiveException ex) when (ex.Code != ArchiveException.Encrypted && listed.Count > 0) { problem = ex.Message; }
        return new ArchiveListing(path, source.Format, files, folders, size, new FileInfo(path).Length, listed, files + folders > listed.Count, partial, problem);
    }
}

internal sealed class ZipSource : ArchiveSource
{
    private readonly ZipArchive _zip;

    public ZipSource(FileStream file, CancellationToken ct)
    {
        _zip = Guard(() => new ZipArchive(file, ZipArchiveMode.Read, leaveOpen: false, new LegacyZipNames()));
        long total = 0;
        foreach (var e in Guard(() => _zip.Entries))
        {
            ct.ThrowIfCancellationRequested();
            if (e.IsEncrypted) throw new ArchiveException(ArchiveException.Encrypted, "암호가 걸린 압축 파일: 지원하지 않음");
            total = e.Length > long.MaxValue - total ? long.MaxValue : total + e.Length;
        }
        Total = total;
    }

    public override string Format => "zip";
    public override long Total { get; }

    protected override IEnumerable<ArchiveEntry> Read()
    {
        foreach (var e in _zip.Entries)
        {
            const int link = 0xA000, typeMask = 0xF000;
            // The upper half is the Unix mode, when a Unix tool wrote it.
            var kind = ((e.ExternalAttributes >> 16) & typeMask) == link ? EntryKind.Symlink
                : e.FullName.EndsWith('/') || e.FullName.EndsWith('\\') ? EntryKind.Folder : EntryKind.File;
            var target = "";
            if (kind == EntryKind.Symlink)
            {
                using var s = e.Open();
                var text = new byte[4096];
                target = System.Text.Encoding.UTF8.GetString(text, 0, s.ReadAtLeast(text, text.Length, throwOnEndOfStream: false));
            }
            yield return new ArchiveEntry(e.FullName, kind, e.Length, e.LastWriteTime.DateTime, target, e.Crc32, e.Open);
        }
    }

    public override void Dispose() => _zip.Dispose();
}

internal sealed class TarSource : ArchiveSource
{
    private const long MaxTail = 64L << 20;
    private readonly FileStream _file;
    private readonly GZipStream? _gzip;
    private readonly CancellationToken _ct;

    public TarSource(FileStream file, bool gzip, CancellationToken ct)
    {
        _file = file;
        _ct = ct;
        if (gzip) _gzip = new GZipStream(file, CompressionMode.Decompress);
    }

    public override string Format => _gzip != null ? "tar.gz" : "tar";
    public override long Packed => _file.Length;
    public override long Position => _file.Position;

    protected override IEnumerable<ArchiveEntry> Read() => ReadTar(_gzip != null ? _gzip : _file, _ct);

    public static IEnumerable<ArchiveEntry> ReadTar(Stream stream, CancellationToken ct)
    {
        using var reader = new TarReader(new SmallReads(stream), leaveOpen: true);
        while (reader.GetNextEntry() is { } e)
        {
            ct.ThrowIfCancellationRequested();
            var kind = e.EntryType switch
            {
                TarEntryType.RegularFile or TarEntryType.V7RegularFile or TarEntryType.ContiguousFile =>
                    e.Name.EndsWith('/') ? EntryKind.Folder : EntryKind.File, // the oldest tars mark a folder only by its name
                TarEntryType.Directory => EntryKind.Folder,
                TarEntryType.SymbolicLink => EntryKind.Symlink,
                TarEntryType.HardLink => EntryKind.Hardlink,
                TarEntryType.GlobalExtendedAttributes => (EntryKind?)null, // about the archive (git archive writes one)
                _ => EntryKind.Other,
            };
            if (kind is not { } k) continue;
            var data = e.DataStream;
            yield return new ArchiveEntry(e.Name, k, k == EntryKind.File ? e.Length : 0, e.ModificationTime.LocalDateTime, e.LinkName ?? "", null, () => data ?? Stream.Null);
        }
    }

    /// <summary>
    /// A plain TAR cut between two entries reads like a whole one, but a whole one ends with empty blocks (some programs
    /// leave them out, so it is only a note). Behind a TAR.GZ's last entry is the checksum of everything.
    /// </summary>
    protected override void Finish()
    {
        var buf = new byte[1 << 16];
        if (_gzip == null)
        {
            _file.Position = Math.Max(0, _file.Position - 512);
            var n = _file.ReadAtLeast(buf.AsSpan(0, 512), 512, throwOnEndOfStream: false);
            if (n < 512 || buf.AsSpan(0, n).IndexOfAnyExcept((byte)0) >= 0) Notes.Add("끝 표시가 없음: 잘린 파일일 수 있음");
            return;
        }
        long rest = 0;
        for (int n; rest < MaxTail && (n = _gzip.Read(buf)) > 0; rest += n) _ct.ThrowIfCancellationRequested();
    }

    public override void Dispose()
    {
        _gzip?.Dispose();
        _file.Dispose();
    }
}

/// <summary>
/// TarReader reads a name record whole, however long the archive says it is (up to 2 GB). Real ones are a few hundred
/// bytes and file contents are read in pieces, so one big read is such a record: refused before it fills the memory.
/// </summary>
internal sealed class SmallReads(Stream inner) : Stream
{
    private const int Max = 1 << 20;

    public override int Read(Span<byte> buffer) =>
        buffer.Length <= Max ? inner.Read(buffer) : throw new InvalidDataException("name record too long");

    public override int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));
    public override bool CanRead => true;
    public override bool CanSeek => inner.CanSeek;
    public override bool CanWrite => false;
    public override long Length => inner.Length;
    public override long Position { get => inner.Position; set => inner.Position = value; }
    public override void Flush() { }
    public override long Seek(long offset, SeekOrigin origin) => inner.Seek(offset, origin);
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
}

/// <summary>7z and RAR: tar.exe turns them into a tar stream, read like any other.</summary>
internal sealed class WindowsTarSource : ArchiveSource
{
    private readonly FileStream _file;
    private readonly CancellationToken _ct;
    private readonly string _path;
    private readonly DirectoryInfo? _copyDir;
    private WindowsTar? _tar;
    private long? _total;

    public WindowsTarSource(string path, string format, FileStream file, CancellationToken ct)
    {
        Format = format;
        _file = file; // held open: nobody replaces the archive between looking and reading
        _ct = ct;
        _path = path;
        if (WindowsTar.TakesPath(path)) return;
        _copyDir = Directory.CreateTempSubdirectory("psh-archive-");
        try
        {
            _path = Path.Combine(_copyDir.FullName, "in");
            new SpaceGuard(_copyDir.FullName).Need(file.Length);
            using var copy = new FileStream(_path, FileMode.CreateNew);
            file.CopyToAsync(copy, 1 << 20, ct).GetAwaiter().GetResult();
        }
        catch { DeleteCopy(); throw; }
    }

    public override string Format { get; }
    public override long Total => _total ??= List().Sum(e => e.Size);

    public IEnumerable<(string Name, bool Dir, long Size)> List() => WindowsTar.ListEntries(_path, _ct);

    protected override IEnumerable<ArchiveEntry> Read()
    {
        _tar = WindowsTar.Read(_path, _ct);
        return TarSource.ReadTar(_tar.Output, _ct);
    }

    protected override void Finish()
    {
        if (_tar == null) return;
        _tar.Output.CopyTo(Stream.Null);
        _ct.ThrowIfCancellationRequested();
        foreach (var warning in _tar.Finish(_path)) Notes.Add("빠짐: " + warning);
    }

    /// <summary>The tar stream broke off because tar.exe failed: say why it did.</summary>
    protected override void Explain()
    {
        _ct.ThrowIfCancellationRequested();
        if (_tar == null) return;
        try { _tar.Output.CopyTo(Stream.Null); }
        catch (IOException) { /* it is gone */ }
        _tar.Finish(_path);
    }

    public override void Dispose()
    {
        _tar?.Dispose();
        _file.Dispose();
        DeleteCopy();
    }

    private void DeleteCopy()
    {
        try { _copyDir?.Delete(recursive: true); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { /* temp folder */ }
    }
}
