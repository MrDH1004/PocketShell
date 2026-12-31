using System.Formats.Tar;
using System.IO.Compression;

namespace Pkshell.Core.Files.Archives;

/// <summary>
/// Compresses files and folders into a staging file, renamed when complete. The sources are only read. What cannot be
/// opened is left out and named in the result; links to other folders are not followed.
/// </summary>
internal static class ArchiveWriter
{
    private sealed record Item(string Path, string Name, bool Dir, long Size);

    private static readonly HashSet<string> Packed = new(StringComparer.OrdinalIgnoreCase)
    {
        ".zip", ".7z", ".rar", ".gz", ".tgz", ".xz", ".zst", ".apk", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".mp4", ".mkv", ".mov",
        ".webm", ".avi", ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".docx", ".xlsx", ".pptx",
    };

    /// <summary>"backup" or "backup.zip" → "backup.zip".</summary>
    public static string FileName(string name, string format) => name.EndsWith("." + format, StringComparison.OrdinalIgnoreCase) ? name : name + "." + format;

    public static void Run(ArchiveJob job, IReadOnlyList<string> sources, string name, string format)
    {
        var items = Plan(job, sources); // before the staging folder exists: the archive cannot contain itself
        if (items.Count == 0) throw new ArchiveException(ArchiveException.Failed, "압축할 항목이 없음");
        if (format == "7z" && items.Where(i => !WindowsTar.TakesName(i.Name)).Take(4).ToList() is { Count: > 0 } bad)
            throw new ArchiveException(ArchiveException.Unsupported, $"7z로 넣을 수 없는 이름(이모지 등): {string.Join(", ", bad.Take(3).Select(b => b.Name))}{(bad.Count > 3 ? " …" : "")} · ZIP은 가능");
        job.Total = items.Sum(i => i.Size);
        using var staging = new Staging(job.Dir, job.Ledger);
        var part = Path.Combine(staging.Path, "out");
        var space = new SpaceGuard(staging.Path);
        space.Need(0);
        job.Phase = ArchiveJob.Working;
        switch (format)
        {
            case "zip": WriteZip(job, items, part, space); break;
            case "7z": Write7z(job, items, part, staging.Path, space); break;
            default:
                using (var file = NewFile(part))
                using (var gzip = new GZipStream(file, CompressionLevel.Optimal))
                    WriteTar(job, items, gzip, space);
                break;
        }
        if (job.Items == 0 && items.Any(i => !i.Dir)) throw new ArchiveException(ArchiveException.Failed, $"읽을 수 있는 파일이 없음: {job.Notes.ToList().FirstOrDefault()}");
        job.Token.ThrowIfCancellationRequested();
        job.Phase = ArchiveJob.Finishing;
        job.Result = ArchiveExtractor.Place(part, job.Dir, FileName(name, format));
        job.Name = Path.GetFileName(job.Result);
    }

    private static FileStream NewFile(string path) => new(path, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None, 1 << 17);

    private static List<Item> Plan(ArchiveJob job, IReadOnlyList<string> sources)
    {
        var items = new List<Item>();
        var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var todo = new Stack<(DirectoryInfo Dir, string Name)>();
        foreach (var raw in sources)
        {
            var path = Path.TrimEndingDirectorySeparator(raw);
            var plain = Path.GetFileName(path);
            if (plain.Length == 0) throw new ArchiveException(ArchiveException.Failed, $"드라이브는 압축할 수 없음: {raw}");
            var dir = new DirectoryInfo(path);
            if (!dir.Exists && !File.Exists(path)) throw new ArchiveException(ArchiveException.Failed, $"없습니다: {path}");
            // Found in different folders (search results), several may have one name.
            var name = plain;
            for (var i = 2; !names.Add(name); i++)
            {
                var ext = dir.Exists ? "" : Path.GetExtension(plain);
                name = $"{plain[..^ext.Length]} ({i}){ext}";
            }
            Add(dir.Exists ? dir : new FileInfo(path), name);
        }
        while (todo.TryPop(out var at))
        {
            job.Token.ThrowIfCancellationRequested();
            List<FileSystemInfo> children;
            try { children = [.. at.Dir.EnumerateFileSystemInfos("*", new EnumerationOptions { AttributesToSkip = 0, IgnoreInaccessible = false })]; }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { LeftOut(at.Name, ex); continue; }
            var before = items.Count + todo.Count;
            foreach (var c in children.OrderBy(c => c.Name, StringComparer.OrdinalIgnoreCase)) Add(c, at.Name + "/" + c.Name);
            if (items.Count + todo.Count == before) items.Add(new Item(at.Dir.FullName, at.Name + "/", true, 0)); // an empty folder is kept
        }
        return items;

        void Add(FileSystemInfo info, string name)
        {
            try
            {
                // Links, not OneDrive's cloud files, which are reparse points too.
                if ((info.Attributes & FileAttributes.ReparsePoint) != 0 && info.LinkTarget != null) { job.Notes.Add($"링크 제외: {name}"); return; }
                if (info is DirectoryInfo d)
                {
                    if (!Staging.IsStaging(d.FullName)) todo.Push((d, name)); // another job's half-written result
                }
                else items.Add(new Item(info.FullName, name, false, ((FileInfo)info).Length));
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { LeftOut(name, ex); }
        }

        void LeftOut(string name, Exception ex) => job.Notes.Add($"빠짐: {name} ({ex.Message})");
    }

    /// <summary>The file opened and its first bytes read, or null when that fails (reported): nothing has been written for it yet.</summary>
    private static (FileStream File, int Read)? OpenSource(ArchiveJob job, Item item, byte[] buffer)
    {
        FileStream? file = null;
        try
        {
            file = new FileStream(item.Path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1, FileOptions.SequentialScan);
            return (file, file.Read(buffer));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            file?.Dispose();
            job.Notes.Add($"빠짐: {item.Name} ({ex.Message})");
            return null;
        }
    }

    private static DateTime Modified(string path, DateTime min, DateTime max)
    {
        var t = File.GetLastWriteTime(path);
        return t < min ? min : t > max ? max : t;
    }

    private static void WriteZip(ArchiveJob job, List<Item> items, string part, SpaceGuard space)
    {
        var buffer = new byte[1 << 17];
        using var file = NewFile(part);
        using var zip = new ZipArchive(file, ZipArchiveMode.Create);
        foreach (var item in items)
        {
            job.Token.ThrowIfCancellationRequested();
            var time = Modified(item.Path, new DateTime(1980, 1, 1), new DateTime(2107, 12, 31));
            if (item.Dir)
            {
                zip.CreateEntry(item.Name).LastWriteTime = time;
                continue;
            }
            if (OpenSource(job, item, buffer) is not var (input, n)) continue;
            using var _ = input;
            var entry = zip.CreateEntry(item.Name, Packed.Contains(Path.GetExtension(item.Name)) ? CompressionLevel.NoCompression : CompressionLevel.Optimal);
            entry.LastWriteTime = time;
            using var output = entry.Open();
            for (; n > 0; n = Next(input, buffer, item))
            {
                job.Token.ThrowIfCancellationRequested();
                output.Write(buffer, 0, n);
                job.Bytes += n;
                space.Wrote(n);
            }
            job.Items++;
        }
    }

    private static int Next(FileStream input, byte[] buffer, Item item)
    {
        try { return input.Read(buffer); }
        catch (IOException ex) { throw new ArchiveException(ArchiveException.Failed, $"읽는 중 오류: {item.Name} ({ex.Message})", ex); }
    }

    private static void Write7z(ArchiveJob job, List<Item> items, string part, string tempDir, SpaceGuard space)
    {
        using var tar = WindowsTar.Create7z(tempDir, job.Token);
        using var file = NewFile(part);
        var output = Task.Run(() => tar.Output.CopyTo(file, 1 << 17));
        Exception? broken = null;
        try
        {
            WriteTar(job, items, tar.Input, space);
            tar.Input.Dispose();
        }
        catch (IOException ex) { broken = ex; } // tar.exe stopped reading: its exit code says why
        try { output.Wait(); }
        catch (AggregateException ex) { broken ??= ex.InnerException; }
        job.Token.ThrowIfCancellationRequested();
        if (broken != null) tar.Input.Dispose();
        foreach (var warning in tar.Finish(null)) job.Notes.Add("빠짐: " + warning);
        if (broken != null) throw new ArchiveException(ArchiveException.Failed, broken.Message, broken);
        WindowsTar.Trim7z(file);
    }

    private static void WriteTar(ArchiveJob job, List<Item> items, Stream output, SpaceGuard space)
    {
        var buffer = new byte[1 << 17];
        using var tar = new TarWriter(output, TarEntryFormat.Pax, leaveOpen: true);
        foreach (var item in items)
        {
            job.Token.ThrowIfCancellationRequested();
            var time = Modified(item.Path, new DateTime(1970, 1, 2), new DateTime(2107, 12, 31));
            if (item.Dir)
            {
                tar.WriteEntry(new PaxTarEntry(TarEntryType.Directory, item.Name) { ModificationTime = time });
                continue;
            }
            if (OpenSource(job, item, buffer) is not var (input, n)) continue;
            using var _ = input;
            using var data = new SizedStream(input, buffer.AsMemory(0, n), item.Name, read =>
            {
                job.Token.ThrowIfCancellationRequested();
                job.Bytes += read;
                space.Wrote(read);
            });
            tar.WriteEntry(new PaxTarEntry(TarEntryType.RegularFile, item.Name) { ModificationTime = time, DataStream = data });
            if (data.Shrunk) job.Notes.Add($"압축하는 동안 줄어듦, 뒤는 0으로 채움: {item.Name}");
            job.Items++;
        }
    }

    /// <summary>
    /// A file as long as it was when opened: TAR writes the size first, and a log may grow or shrink meanwhile.
    /// <paramref name="head"/> has been read already.
    /// </summary>
    private sealed class SizedStream(FileStream file, ReadOnlyMemory<byte> head, string name, Action<int> progress) : Stream
    {
        private readonly long _length = Math.Max(file.Length, head.Length);
        private long _position;

        public bool Shrunk { get; private set; }

        public override int Read(Span<byte> buffer)
        {
            var want = (int)Math.Min(buffer.Length, _length - _position);
            if (want == 0) return 0;
            int n;
            if (_position < head.Length)
            {
                n = Math.Min(want, head.Length - (int)_position);
                head.Span.Slice((int)_position, n).CopyTo(buffer);
            }
            else
            {
                try { n = file.Read(buffer[..want]); }
                catch (IOException ex) { throw new ArchiveException(ArchiveException.Failed, $"읽는 중 오류: {name} ({ex.Message})", ex); }
                if (n == 0)
                {
                    Shrunk = true;
                    n = want;
                    buffer[..n].Clear();
                }
            }
            _position += n;
            progress(n);
            return n;
        }

        public override int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));
        public override long Length => _length;
        public override long Position { get => _position; set => throw new NotSupportedException(); }
        public override bool CanRead => true;
        public override bool CanSeek => true; // TarWriter asks for the length
        public override bool CanWrite => false;
        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }
}
