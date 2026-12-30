using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using Pkshell.Core.Projects;

namespace Pkshell.Core.External;

/// <summary>
/// Which consoles the 최근 list remembers (0.2.197+). Tapping an entry reopens a session at once, so only useful ones
/// are kept: a console where an AI CLI ran (anywhere but the temp folder), or a shell in a project folder (in a git
/// repo, or registered in projects.json / favorites.json). Shells in the profile root, Desktop, Documents, Downloads,
/// Windows, Program Files, AppData, temp or a drive root are never kept, even when those are inside a repo.
/// </summary>
public static class RecentFilter
{
    /// <param name="Exact">Folders excluded themselves (profile root, Desktop, Documents, Downloads).</param>
    /// <param name="Trees">Folders excluded with everything below them (Windows, Program Files, AppData).</param>
    /// <param name="Temp">Temp folders: excluded with everything below them, AI CLI or not.</param>
    public sealed record KnownFolders(IReadOnlyList<string> Exact, IReadOnlyList<string> Trees, IReadOnlyList<string> Temp);

    private static readonly TimeSpan GitCacheTtl = TimeSpan.FromMinutes(5);

    public static bool ShouldRemember(string cwd, string? agent, KnownFolders known, Func<string, bool> isProjectFolder)
    {
        var dir = Norm(cwd);
        if (dir.Length == 0) return false;
        if (known.Temp.Any(t => Under(dir, t))) return false;
        if (agent != null) return true;
        if (IsDriveRoot(dir) || known.Exact.Any(f => Same(dir, f)) || known.Trees.Any(t => Under(dir, t))) return false;
        return isProjectFolder(dir);
    }

    /// <summary>The folder is a favorite, or is (or is under) a project root saved in projects.json.</summary>
    public static bool IsRegistered(string cwd, IEnumerable<string> roots, IEnumerable<string> favorites)
    {
        var dir = Norm(cwd);
        return dir.Length > 0 && (favorites.Any(f => Same(dir, f)) || roots.Any(r => Under(dir, r)));
    }

    /// <summary>The filter for this PC: its known folders, the git check (cached a few minutes) and the registered folders.</summary>
    public static Func<string, string?, bool> ForThisPc(string home)
    {
        var known = ThisPc();
        var git = new ConcurrentDictionary<string, (bool InRepo, DateTime At)>(StringComparer.OrdinalIgnoreCase);
        bool InRepoCached(string dir)
        {
            var now = DateTime.UtcNow;
            if (git.TryGetValue(dir, out var c) && now - c.At < GitCacheTtl) return c.InRepo;
            var inRepo = InGitRepo(dir);
            git[dir] = (inRepo, now);
            return inRepo;
        }
        bool IsProject(string dir)
        {
            if (InRepoCached(dir)) return true;
            var settings = ProjectStore.Load(home);
            return IsRegistered(dir, settings.IsDefault ? Array.Empty<string>() : settings.Roots, Favorites.Load(home));
        }
        return (cwd, agent) => ShouldRemember(cwd, agent, known, IsProject);
    }

    /// <summary>
    /// The folder is in the user's profile (or a Desktop moved out of it, e.g. to OneDrive): not listed under 최근
    /// (0.2.223+). Short 8.3 names are expanded first ("DESKTO~1").
    /// </summary>
    public static bool InProfile(string? cwd) => InAny(cwd, ProfileTrees.Value);

    internal static bool InAny(string? cwd, IEnumerable<string> trees) => trees.Any(t => ProjectFolders.IsInside(t, cwd));

    private static readonly Lazy<List<string>> ProfileTrees = new(() => new[]
    {
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
        Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
    }.Where(p => p.Length > 0).ToList());

    public static KnownFolders ThisPc()
    {
        static string F(Environment.SpecialFolder f) => Environment.GetFolderPath(f);
        var local = F(Environment.SpecialFolder.LocalApplicationData);
        var exact = new[]
        {
            F(Environment.SpecialFolder.UserProfile), F(Environment.SpecialFolder.DesktopDirectory),
            F(Environment.SpecialFolder.MyDocuments), DownloadsFolder(),
        };
        var trees = new[]
        {
            F(Environment.SpecialFolder.Windows), F(Environment.SpecialFolder.ProgramFiles),
            F(Environment.SpecialFolder.ProgramFilesX86), F(Environment.SpecialFolder.ApplicationData), local,
            Path.GetDirectoryName(local) ?? "", // AppData itself (LocalLow too)
        };
        var temp = new[] { Path.GetTempPath() };
        static List<string> Clean(IEnumerable<string> list) => list.Where(p => !string.IsNullOrWhiteSpace(p)).Select(Norm).Distinct(StringComparer.OrdinalIgnoreCase).ToList();
        return new KnownFolders(Clean(exact), Clean(trees), Clean(temp));
    }

    /// <summary>The folder or one above it holds <c>.git</c> (a folder, or a file in worktrees and submodules).</summary>
    public static bool InGitRepo(string dir)
    {
        try
        {
            for (var d = new DirectoryInfo(dir); d != null; d = d.Parent)
            {
                var dotGit = Path.Combine(d.FullName, ".git");
                if (Directory.Exists(dotGit) || File.Exists(dotGit)) return true;
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            // unreadable or invalid path: not a project
        }
        return false;
    }

    private static string Norm(string path) => path.Trim().Replace('/', '\\').TrimEnd('\\');

    private static bool IsDriveRoot(string dir) => dir.Length == 2 && dir[1] == ':';

    private static bool Same(string dir, string folder) => string.Equals(dir, Norm(folder), StringComparison.OrdinalIgnoreCase);

    private static bool Under(string dir, string root)
    {
        var r = Norm(root);
        return r.Length > 0 && (string.Equals(dir, r, StringComparison.OrdinalIgnoreCase)
            || dir.StartsWith(r + "\\", StringComparison.OrdinalIgnoreCase));
    }

    // Downloads has no Environment.SpecialFolder; the known-folder API also follows a moved (e.g. OneDrive) folder.
    private static readonly Guid FolderIdDownloads = new("374DE290-123F-4565-9164-39C4925E467B");

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern int SHGetKnownFolderPath(in Guid rfid, uint dwFlags, IntPtr hToken, out IntPtr ppszPath);

    private static string DownloadsFolder()
    {
        int hr = SHGetKnownFolderPath(FolderIdDownloads, 0, IntPtr.Zero, out var p);
        try
        {
            return hr == 0 ? Marshal.PtrToStringUni(p) ?? "" : "";
        }
        finally
        {
            Marshal.FreeCoTaskMem(p); // also when the call failed (p is then null, which is allowed)
        }
    }
}
