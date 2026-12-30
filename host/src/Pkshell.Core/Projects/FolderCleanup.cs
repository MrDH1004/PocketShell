using System.Diagnostics;
using Pkshell.Core.Chats;
using Pkshell.Core.External;
using Pkshell.Core.Files;

namespace Pkshell.Core.Projects;

/// <summary>What is in a folder that may go to the Recycle Bin.</summary>
/// <param name="Complete">False: the time ran out or something could not be read, so the counts are a lower bound.</param>
/// <param name="Repos">Folders holding a <c>.git</c> (this folder or below).</param>
public sealed record FolderContents(long Files, long Bytes, bool Complete, IReadOnlyList<string> Repos);

/// <summary>Git work that exists only in the folder.</summary>
/// <param name="Unknown">A repository could not be checked.</param>
public sealed record FolderGit(int Uncommitted, int Unpushed, int Stashes, bool Unknown);

/// <summary>
/// Decides whether a folder may go to the Recycle Bin: a dedicated project folder, nothing the user could miss with it.
/// Cleaning several 최근 rows at once is stricter: only directories PocketShell made itself
/// (<see cref="CreatedFolders"/>, same path and still the same directory).
/// </summary>
public sealed class FolderCleanup(CreatedFolders created, FolderCleanup.Surroundings around)
{
    /// <summary>What the folder is compared with, as of now.</summary>
    /// <param name="Protected">Never deleted, nor any folder holding one of them (profile, Documents, project roots …).</param>
    /// <param name="ProtectedTrees">Nothing below these either (Windows, Program Files, PocketShell's own data …).</param>
    /// <param name="Projects">Folders with a session or record. One below the folder keeps it, unless both are the same git checkout.</param>
    /// <param name="Marked">Starred folders and other folders that count as a project of their own whatever git says.</param>
    /// <param name="InUse">Folder and name of what runs now.</param>
    /// <param name="Scheduled">Folders of scheduled tasks.</param>
    public sealed record Surroundings(
        IReadOnlyCollection<string> Protected, IReadOnlyCollection<string> ProtectedTrees, IReadOnlyCollection<string> Projects, IReadOnlyCollection<string> Marked,
        IReadOnlyCollection<(string Cwd, string Name)> InUse, IReadOnlyCollection<string> Scheduled);

    public const string NotOurs = "PocketShell이 새로 만든 폴더가 아닙니다";
    private const int MaxRepos = 20;

    /// <summary>PocketShell made this very directory. False for anything without a matching record.</summary>
    public bool IsOurs(string? folder) =>
        ProjectFolders.Normalize(folder) is { } full && created.Find(full)?.Identity is { } id && id == FolderIdentity.Of(full);

    /// <summary>The checks that need no look inside. null = nothing against it, else the reason (Korean).</summary>
    /// <param name="onlyOurs">Also require that PocketShell made it.</param>
    public string? WhyNot(string? folder, bool onlyOurs)
    {
        var full = ProjectFolders.Normalize(folder);
        if (full == null) return "폴더 경로가 올바르지 않습니다";
        if (Path.GetPathRoot(full) is { } root && root.Length >= full.Length) return "드라이브는 지울 수 없습니다";
        if (onlyOurs && !IsOurs(full)) return NotOurs;
        if (full.StartsWith(@"\\", StringComparison.Ordinal)) return "네트워크 폴더입니다";
        try
        {
            if (!Directory.Exists(full)) return "폴더가 이미 없습니다";
            if ((File.GetAttributes(full) & FileAttributes.ReparsePoint) != 0) return "다른 곳을 가리키는 링크 폴더입니다";
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return "폴더를 읽을 수 없습니다"; }
        // Through a junction further up or a subst drive none of the comparisons below would match.
        if (!string.Equals(ChatPaths.Real(full), full, StringComparison.OrdinalIgnoreCase)) return "링크나 대체 드라이브를 거친 경로라 확인할 수 없습니다";
        if (around.Protected.Concat(around.ProtectedTrees).Any(p => ProjectFolders.IsInside(full, p))
            || around.ProtectedTrees.Any(p => ProjectFolders.IsInside(p, full)) || IsSettingsPlace(full)) return "시스템·사용자 기본 폴더 또는 프로젝트 루트입니다";
        var users = around.InUse.Where(u => ProjectFolders.IsInside(full, u.Cwd)).Select(u => u.Name).Distinct().ToList();
        if (users.Count > 0) return $"실행 중인 세션이 있습니다: {string.Join(", ", users)}";
        if (around.Scheduled.Any(s => ProjectFolders.IsInside(full, s))) return "예약 작업이 쓰는 폴더입니다";
        bool Below(string p) => ProjectFolders.IsInside(full, p) && !ProjectFolders.IsInside(p, full) && Directory.Exists(p);
        bool ownRepo = Directory.Exists(Path.Combine(full, ".git"));
        var other = around.Marked.Concat(created.All().Select(e => e.Path)).FirstOrDefault(Below)
            // An AI started in a subfolder of this very checkout is this project, not another one.
            ?? around.Projects.FirstOrDefault(p => Below(p) && !(ownRepo && GitWorktrees.Head(p) is { } h && ProjectFolders.IsInside(h.Top, full)));
        if (other != null) return $"안에 다른 프로젝트 폴더가 있습니다: {Path.GetRelativePath(full, other)}";
        return null;
    }

    /// <summary>AppData (the temp folder is no settings place) and dot folders right under the profile (.ssh, .config).</summary>
    private static bool IsSettingsPlace(string full)
    {
        var profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var appData = Path.GetDirectoryName(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData)) ?? "";
        if (appData.Length > 0 && ProjectFolders.IsInside(appData, full) && !ProjectFolders.IsInside(Path.GetTempPath(), full)) return true;
        return ProjectFolders.IsInside(profile, full) && Path.GetRelativePath(profile, full).StartsWith('.');
    }

    /// <summary>The checks after <see cref="Look"/>: git worktrees, unreadable parts, the Recycle Bin.</summary>
    public static string? WhyNot(string folder, FolderContents c)
    {
        foreach (var repo in c.Repos)
        {
            var name = ProjectFolders.IsInside(repo, folder) ? "" : $" ({Path.GetRelativePath(folder, repo)})";
            switch (Worktrees(repo))
            {
                case WorktreeKind.Linked: return $"git worktree 폴더입니다{name}";
                case WorktreeKind.HasLinked: return $"연결된 git worktree가 있는 저장소입니다{name}";
            }
        }
        return SafeRecycle.WhyNot(folder, c.Bytes);
    }

    private enum WorktreeKind { None, Linked, HasLinked }

    private static WorktreeKind Worktrees(string top)
    {
        var dotGit = Path.Combine(top, ".git");
        try
        {
            if (Directory.Exists(dotGit))
            {
                var linked = Path.Combine(dotGit, "worktrees");
                return Directory.Exists(linked) && Directory.EnumerateFileSystemEntries(linked).Any() ? WorktreeKind.HasLinked : WorktreeKind.None;
            }
            // "gitdir: <repo>/.git/worktrees/<name>"; a submodule points into .git/modules and has no commondir.
            var line = File.ReadLines(dotGit).FirstOrDefault() ?? "";
            var gitDir = line.StartsWith("gitdir:", StringComparison.Ordinal) ? line[7..].Trim().Replace('/', '\\') : "";
            if (gitDir.Contains(@"\worktrees\", StringComparison.OrdinalIgnoreCase)) return WorktreeKind.Linked;
            return gitDir.Length > 0 && File.Exists(Path.Combine(Path.GetFullPath(gitDir, top), "commondir")) ? WorktreeKind.Linked : WorktreeKind.None;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException) { return WorktreeKind.Linked; } // cannot tell: not deleted
    }

    /// <summary>Counts what is inside (links are not followed) and finds the git repositories.</summary>
    public static FolderContents Look(string folder, TimeSpan limit)
    {
        var clock = Stopwatch.StartNew();
        long files = 0, bytes = 0;
        bool complete = true;
        var repos = new List<string>();
        var todo = new Stack<DirectoryInfo>();
        todo.Push(new DirectoryInfo(folder));
        while (todo.Count > 0)
        {
            if (clock.Elapsed > limit) { complete = false; break; }
            var dir = todo.Pop();
            try
            {
                foreach (var e in dir.EnumerateFileSystemInfos())
                {
                    if (e.Name.Equals(".git", StringComparison.OrdinalIgnoreCase)) repos.Add(dir.FullName);
                    if (e is FileInfo f) { files++; bytes += f.Length; }
                    // A cloud (OneDrive) folder can be a reparse point too, but it links to nothing.
                    else if (e is DirectoryInfo d && ((d.Attributes & FileAttributes.ReparsePoint) == 0 || d.LinkTarget == null)) todo.Push(d);
                }
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { complete = false; }
        }
        return new FolderContents(files, bytes, complete, repos);
    }

    /// <summary>Uncommitted changes, commits on no remote and stashes; null when there is no git work to speak of.</summary>
    public static FolderGit? Git(string folder, FolderContents c, IGitRunner git)
    {
        int changed = 0, commits = 0, stashes = 0;
        bool unknown = c.Repos.Count > MaxRepos;
        int Count(string dir, params string[] args)
        {
            var r = git.Run(dir, ["-c", "core.fsmonitor=false", "--no-optional-locks", .. args]);
            if (!r.Ok) { unknown = true; return 0; }
            return r.Stdout.Split('\n', StringSplitOptions.RemoveEmptyEntries).Length;
        }
        foreach (var repo in c.Repos.Take(MaxRepos))
        {
            changed += Count(repo, "status", "--porcelain", "--untracked-files=all");
            bool hasHead = git.Run(repo, "rev-parse", "--verify", "-q", "HEAD").Ok;
            commits += hasHead ? Count(repo, "rev-list", "HEAD", "--branches", "--not", "--remotes") : Count(repo, "rev-list", "--branches", "--not", "--remotes");
            stashes += Count(repo, "stash", "list");
        }
        // A folder inside a larger repository: its own files there. The commits stay in that repository.
        if (!c.Repos.Any(r => ProjectFolders.IsInside(r, folder)) && GitWorktrees.Head(folder) != null)
            changed += Count(folder, "status", "--porcelain", "--untracked-files=all", "--", ".");
        return changed + commits + stashes > 0 || unknown ? new FolderGit(changed, commits, stashes, unknown) : null;
    }

    /// <summary>The folder cannot be reached because it is gone; a drive that is not there now does not count.</summary>
    public static bool IsGone(string? cwd)
    {
        if (string.IsNullOrWhiteSpace(cwd) || !Path.IsPathFullyQualified(cwd) || cwd.StartsWith(@"\\", StringComparison.Ordinal)) return false;
        try
        {
            var drive = new DriveInfo(Path.GetPathRoot(cwd)!);
            if (drive.DriveType == DriveType.Network || !drive.IsReady) return false;
            return (File.GetAttributes(cwd) & FileAttributes.Directory) == 0;
        }
        catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException) { return true; }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException) { return false; }
    }

    /// <summary>This PC's folders that stay whatever a record says.</summary>
    public static (List<string> Exact, List<string> Trees) ThisPc()
    {
        static string F(Environment.SpecialFolder f) => Environment.GetFolderPath(f);
        var known = RecentFilter.ThisPc();
        // AppData is a tree there because plain shells below it are no projects; here only its own folders matter.
        var trees = new[] { F(Environment.SpecialFolder.Windows), F(Environment.SpecialFolder.ProgramFiles), F(Environment.SpecialFolder.ProgramFilesX86), F(Environment.SpecialFolder.CommonApplicationData), AgentHistory.ClaudeDir(), AgentHistory.CodexDir() };
        var exact = known.Exact.Concat(known.Trees).Concat(known.Temp).Concat(
        [
            F(Environment.SpecialFolder.MyMusic), F(Environment.SpecialFolder.MyPictures), F(Environment.SpecialFolder.MyVideos),
            F(Environment.SpecialFolder.CommonDocuments), F(Environment.SpecialFolder.CommonDesktopDirectory),
            Environment.GetEnvironmentVariable("OneDrive") ?? "", Environment.GetEnvironmentVariable("OneDriveCommercial") ?? "",
        ]);
        return (exact.Where(p => p.Length > 0).ToList(), trees.Where(p => p.Length > 0).ToList());
    }
}
