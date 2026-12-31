namespace Pkshell.Core.Files.Archives;

/// <summary>A file of the archive is already in the chosen folder.</summary>
public enum ArchiveConflict { Skip, Rename, Overwrite }

/// <summary>
/// Extracts into a staging folder next to the target and moves the result into place when everything was read and
/// checked. Only plain files and folders are ever created; links are left out and reported.
/// </summary>
internal static class ArchiveExtractor
{
    public static void Run(ArchiveJob job, string archive, ArchiveConflict? conflict)
    {
        var ct = job.Token;
        using var staging = new Staging(job.Dir, job.Ledger);
        var root = Directory.CreateDirectory(Path.Combine(staging.Path, "out")).FullName;
        using (var source = ArchiveSource.Open(archive, ct))
        {
            var space = new SpaceGuard(staging.Path);
            var total = source.Total;
            if (total > 0) space.Need(total);
            job.Total = total >= 0 ? total : source.Packed;
            job.Phase = ArchiveJob.Working;
            Unpack(job, source, root, total, space, ZoneOf(archive));
            foreach (var n in source.Notes.ToList()) job.Notes.Add(n);
        }
        if (job.Items == 0 && !Directory.EnumerateFileSystemEntries(root).Any())
            throw new ArchiveException(ArchiveException.Unsupported, job.Notes.Count > 0 ? "풀 수 있는 항목이 없음" : "빈 압축 파일");
        ct.ThrowIfCancellationRequested();
        job.Phase = ArchiveJob.Finishing;
        if (conflict is { } policy)
        {
            Merge(job, root, job.Dir, policy);
            job.Result = job.Dir;
            return;
        }
        // Everything inside one folder already: that folder is the result, not a folder in a folder.
        var top = Directory.GetFileSystemEntries(root);
        var single = top.Length == 1 && Directory.Exists(top[0]);
        job.Result = Place(single ? top[0] : root, job.Dir, single ? Path.GetFileName(top[0]) : ArchiveNames.FolderFor(archive));
    }

    private static void Unpack(ArchiveJob job, ArchiveSource source, string root, long total, SpaceGuard space, string? zone)
    {
        var ct = job.Token;
        var buffer = new byte[1 << 17];
        var folders = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { root };
        // Where each file really went: a hard link names an earlier one.
        var written = new Dictionary<string, string>(StringComparer.Ordinal);
        long bytes = 0;
        foreach (var e in source.Entries())
        {
            ct.ThrowIfCancellationRequested();
            var parts = ArchiveNames.Parts(e.Name, out var changed);
            if (parts.Count == 0)
            {
                if (e.Kind == EntryKind.Folder) continue; // "./"
                throw new ArchiveException(ArchiveException.Damaged, "이름 없는 항목이 있음");
            }
            var shown = string.Join('/', parts);
            Stream? data = null;
            switch (e.Kind)
            {
                case EntryKind.Folder:
                    MakeFolder(root, parts, folders, job.Notes);
                    continue;
                case EntryKind.Symlink:
                    ArchiveNames.CheckLink(e.Name, e.Target, fromRoot: false);
                    job.Notes.Add($"링크 제외: {shown}");
                    continue;
                case EntryKind.Other:
                    job.Notes.Add($"특수 항목 제외: {shown}");
                    continue;
                case EntryKind.Hardlink:
                    ArchiveNames.CheckLink(e.Name, e.Target, fromRoot: true);
                    if (!written.TryGetValue(string.Join('/', ArchiveNames.Parts(e.Target, out _)), out var first))
                    {
                        job.Notes.Add($"링크 제외: {shown}");
                        continue;
                    }
                    data = File.OpenRead(first); // the second name of a file: a copy of it
                    break;
            }
            var dir = MakeFolder(root, parts.GetRange(0, parts.Count - 1), folders, job.Notes);
            var input = data ?? source.Guard(e.Open);
            using var close = data != null || source is ZipSource ? input : null; // a TAR entry is a part of the one stream that is still being read
            using var output = CreateNew(dir, parts[^1], out var path);
            var crc = new Crc32();
            long size = 0;
            while (true)
            {
                ct.ThrowIfCancellationRequested();
                var n = source.Guard(() => input.Read(buffer));
                if (n == 0) break;
                output.Write(buffer, 0, n);
                size += n;
                bytes += n;
                if (e.Crc != null) crc.Add(buffer.AsSpan(0, n));
                // The list said how much there is; an archive that keeps on giving is a trap or broken.
                if (e.Kind == EntryKind.File && size > e.Size || total >= 0 && e.Kind == EntryKind.File && bytes > total)
                    throw new ArchiveException(ArchiveException.Damaged, $"목록에 적힌 크기보다 큼: {shown}");
                space.Wrote(n);
                job.Bytes = total >= 0 ? bytes : source.Position;
            }
            if (e.Kind == EntryKind.File && size != e.Size || e.Crc is { } want && want != crc.Value)
                throw new ArchiveException(ArchiveException.Damaged, $"손상된 압축 파일: {shown}");
            output.Dispose();
            if (zone != null) SetZone(path, zone);
            if (e.Modified is { Year: >= 1980 and < 2200 } time)
            {
                try { File.SetLastWriteTime(path, time); }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { /* only the date */ }
            }
            written[shown] = path;
            job.Items++;
            var got = Path.GetFileName(path);
            if (!string.Equals(got, parts[^1], StringComparison.Ordinal)) job.Notes.Add($"같은 이름이 있어 바꿈: {shown} → {got}");
            else if (changed) job.Notes.Add($"쓸 수 없는 글자를 _로 바꿈: {shown}");
        }
    }

    private static string MakeFolder(string root, List<string> parts, HashSet<string> known, ArchiveNotes notes)
    {
        var dir = root;
        foreach (var part in parts)
        {
            dir = Path.Combine(dir, part);
            if (!known.Add(dir)) continue;
            if (File.Exists(dir)) throw new ArchiveException(ArchiveException.Damaged, $"파일과 폴더의 이름이 같음: {Path.GetRelativePath(root, dir)}");
            Directory.CreateDirectory(dir);
        }
        return dir;
    }

    /// <summary>A new file, never an existing one: "A.txt" next to "a.txt" becomes "A (2).txt".</summary>
    private static FileStream CreateNew(string dir, string name, out string path)
    {
        var unique = name;
        for (var i = 0; ; i++)
        {
            path = Path.Combine(dir, unique);
            try { return new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1 << 16); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException && i < 10 && (File.Exists(path) || Directory.Exists(path)))
            {
                unique = FileOps.UniqueName(dir, name, copy: false);
            }
        }
    }

    /// <summary>Moves a finished file or folder into <paramref name="dir"/> under its name or the next free one.</summary>
    internal static string Place(string from, string dir, string name)
    {
        var isDir = Directory.Exists(from);
        for (var i = 0; ; i++)
        {
            var to = Path.Combine(dir, FreeName(dir, name, isDir));
            try
            {
                if (isDir) Directory.Move(from, to); else File.Move(from, to);
                return to;
            }
            // Taken in the meantime, or a virus scanner still reads a new file.
            catch (Exception ex) when (i < 20 && ex is IOException or UnauthorizedAccessException && i < 20) { Thread.Sleep(150); }
        }
    }

    /// <summary>"a (2).zip"; a folder keeps the dots of its name ("v1.2 (2)"), also when a file has that name.</summary>
    private static string FreeName(string dir, string name, bool isDir)
    {
        bool Taken(string n) => File.Exists(Path.Combine(dir, n)) || Directory.Exists(Path.Combine(dir, n));
        if (!Taken(name)) return name;
        var ext = isDir ? "" : name.EndsWith(".tar.gz", StringComparison.OrdinalIgnoreCase) ? name[^7..] : Path.GetExtension(name);
        var stem = name[..^ext.Length];
        for (var i = 2; ; i++) if (!Taken($"{stem} ({i}){ext}")) return $"{stem} ({i}){ext}";
    }

    /// <summary>Moves the checked files into an existing folder. Each file goes whole or stays out and is reported.</summary>
    private static void Merge(ArchiveJob job, string from, string to, ArchiveConflict policy)
    {
        var root = from;
        var todo = new Stack<(string From, string To)>();
        todo.Push((from, to));
        while (todo.TryPop(out var at))
        {
            foreach (var file in Directory.EnumerateFiles(at.From).ToList())
            {
                var name = Path.GetFileName(file);
                var target = Path.Combine(at.To, name);
                var shown = Path.GetRelativePath(root, file);
                try
                {
                    if (Directory.Exists(target) && policy == ArchiveConflict.Overwrite) { Lost(shown, "같은 이름의 폴더가 있음"); continue; }
                    if (File.Exists(target) || Directory.Exists(target))
                    {
                        if (policy == ArchiveConflict.Skip) { job.Items--; job.Notes.Add($"건너뜀: {shown}"); continue; }
                        if (policy == ArchiveConflict.Rename) target = Path.Combine(at.To, FileOps.UniqueName(at.To, name, copy: false));
                    }
                    File.Move(file, target, overwrite: policy == ArchiveConflict.Overwrite);
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Lost(shown, ex.Message); }
            }
            foreach (var dir in Directory.EnumerateDirectories(at.From).ToList())
            {
                var target = Path.Combine(at.To, Path.GetFileName(dir));
                var shown = Path.GetRelativePath(root, dir);
                try
                {
                    // A folder link inside the chosen folder would take the files somewhere else.
                    if (new DirectoryInfo(target) is { Exists: true, LinkTarget: not null }) { Leave(dir, shown, "대상이 링크 폴더"); continue; }
                    if (File.Exists(target)) { Leave(dir, shown, "같은 이름의 파일이 있음"); continue; }
                    Directory.CreateDirectory(target);
                    todo.Push((dir, target));
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Leave(dir, shown, ex.Message); }
            }
        }

        void Lost(string name, string why) { job.Items--; job.Notes.Add($"풀지 못함: {name} ({why})"); }
        void Leave(string dir, string name, string why)
        {
            job.Items -= Directory.EnumerateFiles(dir, "*", SearchOption.AllDirectories).Count();
            job.Notes.Add($"풀지 못함: {name} ({why})");
        }
    }

    /// <summary>The "from the internet" mark of a downloaded archive, passed on to its files as Explorer does.</summary>
    private static string? ZoneOf(string archive)
    {
        try
        {
            var line = File.ReadLines(archive + ":Zone.Identifier").Take(20).FirstOrDefault(l => l.StartsWith("ZoneId=", StringComparison.OrdinalIgnoreCase));
            return line != null && int.TryParse(line[7..], out var zone) && zone is >= 3 and <= 4 ? $"[ZoneTransfer]\r\nZoneId={zone}\r\n" : null;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or NotSupportedException or ArgumentException) { return null; }
    }

    private static void SetZone(string path, string zone)
    {
        try { File.WriteAllText(path + ":Zone.Identifier", zone); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or NotSupportedException or ArgumentException) { /* FAT, exFAT: no such mark there */ }
    }
}
