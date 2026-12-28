using System.Diagnostics;
using System.Text.RegularExpressions;

namespace Pkshell.Core.Files;

/// <summary>A file found by <see cref="FileSearch"/>: <c>Folder</c> is relative to the searched folder ("" = that folder).</summary>
public sealed record SearchHit(string Name, string Folder, long Size, string Modified);

/// <summary>
/// Reply of <c>GET /api/files/search</c>. <c>More</c>: stopped at <see cref="FileSearch.MaxHits"/>; <c>TimedOut</c>:
/// stopped at the time limit (the hits so far are kept).
/// </summary>
public sealed record SearchResult(string Path, List<SearchHit> Hits, bool More, bool TimedOut);

/// <summary>
/// File name search in a folder and all its subfolders (the phone's 탐색기 찾기). Folders like .git, node_modules,
/// bin / obj and hidden or system folders are skipped, as are links (junctions) so a loop cannot trap it.
/// </summary>
public static class FileSearch
{
    public const int MaxHits = 500;
    public static readonly TimeSpan TimeLimit = TimeSpan.FromSeconds(10);

    private static readonly HashSet<string> SkipFolders = new(StringComparer.OrdinalIgnoreCase)
    {
        ".git", ".svn", ".hg", "node_modules", "bin", "obj", ".vs", ".idea", "__pycache__", ".gradle",
    };

    /// <summary>
    /// Name test for <paramref name="query"/>: with <c>*</c> / <c>?</c> a wildcard over the whole name (<c>*.png</c>);
    /// <c>.png</c> = that extension; anything else (<c>png</c>, <c>report</c>) = part of the name. Case-insensitive.
    /// Null for an empty query.
    /// </summary>
    public static Func<string, bool>? Matcher(string? query)
    {
        var q = query?.Trim() ?? "";
        if (q.Length == 0) return null;
        if (q.Contains('*') || q.Contains('?'))
        {
            var re = new Regex("^" + Regex.Escape(q).Replace(@"\*", ".*").Replace(@"\?", ".") + "$",
                RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
            return name => re.IsMatch(name);
        }
        if (q.Length > 1 && q[0] == '.' && q.IndexOf('.', 1) < 0)
            return name => name.EndsWith(q, StringComparison.OrdinalIgnoreCase);
        return name => name.Contains(q, StringComparison.OrdinalIgnoreCase);
    }

    public static SearchResult Search(string root, string query, CancellationToken ct = default) =>
        Search(root, query, MaxHits, TimeLimit, ct);

    public static SearchResult Search(string root, string query, int maxHits, TimeSpan timeLimit, CancellationToken ct = default)
    {
        var info = new DirectoryInfo(root);
        if (!info.Exists) throw new DirectoryNotFoundException(root);
        var match = Matcher(query) ?? throw new ArgumentException("검색어가 필요합니다", nameof(query));
        var options = new EnumerationOptions { IgnoreInaccessible = true, AttributesToSkip = 0 };
        var hits = new List<SearchHit>();
        var clock = Stopwatch.StartNew();
        // Breadth first: files near the searched folder come first.
        var queue = new Queue<DirectoryInfo>();
        queue.Enqueue(info);
        while (queue.Count > 0)
        {
            ct.ThrowIfCancellationRequested();
            if (clock.Elapsed > timeLimit) return new SearchResult(info.FullName, hits, false, true);
            var dir = queue.Dequeue();
            List<FileSystemInfo> entries;
            try { entries = dir.EnumerateFileSystemInfos("*", options).ToList(); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { continue; }
            entries.Sort((a, b) => StringComparer.OrdinalIgnoreCase.Compare(a.Name, b.Name));
            var folder = Path.GetRelativePath(info.FullName, dir.FullName);
            if (folder == ".") folder = "";
            foreach (var e in entries)
            {
                try
                {
                    var attrs = e.Attributes;
                    if ((attrs & FileAttributes.Directory) != 0)
                    {
                        if (!Skipped(e.Name, attrs)) queue.Enqueue((DirectoryInfo)e);
                        continue;
                    }
                    if (!match(e.Name)) continue;
                    if (hits.Count == maxHits) return new SearchResult(info.FullName, hits, true, false);
                    hits.Add(new SearchHit(e.Name, folder, ((FileInfo)e).Length, e.LastWriteTimeUtc.ToString("o")));
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { /* vanished or locked */ }
            }
        }
        return new SearchResult(info.FullName, hits, false, false);
    }

    private static bool Skipped(string name, FileAttributes attrs) =>
        SkipFolders.Contains(name) ||
        (attrs & (FileAttributes.Hidden | FileAttributes.System | FileAttributes.ReparsePoint)) != 0;
}
