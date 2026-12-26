using System.Collections.Concurrent;
using System.ComponentModel;
using System.Diagnostics;
using System.Text;
using System.Text.RegularExpressions;

namespace Pkshell.Core.Files;

/// <summary>One git command's outcome. <see cref="ExitCode"/> -1 = git could not be started or timed out (see Stderr).</summary>
public sealed record GitRun(int ExitCode, string Stdout, string Stderr)
{
    public bool Ok => ExitCode == 0;
    /// <summary>git's own message for the phone (stderr, else stdout), one paragraph.</summary>
    public string Message => (Stderr.Trim().Length > 0 ? Stderr : Stdout).Trim();
}

/// <summary>Runs git (a seam for tests).</summary>
public interface IGitRunner
{
    GitRun Run(string dir, params string[] args);
}

/// <summary>git as a child process: no window, no prompts, a timeout, stdout and stderr captured.</summary>
public sealed class ProcessGitRunner : IGitRunner
{
    public static readonly ProcessGitRunner Instance = new();
    private static readonly TimeSpan Timeout = TimeSpan.FromSeconds(30);

    public GitRun Run(string dir, params string[] args)
    {
        var psi = new ProcessStartInfo("git")
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = new UTF8Encoding(false),
            StandardErrorEncoding = new UTF8Encoding(false),
            WorkingDirectory = dir,
        };
        foreach (var a in new[] { "-c", "core.quotepath=false", "-c", "color.ui=false" }) psi.ArgumentList.Add(a);
        foreach (var a in args) psi.ArgumentList.Add(a);
        psi.Environment["GIT_TERMINAL_PROMPT"] = "0";
        Process? p;
        try { p = Process.Start(psi); }
        catch (Win32Exception) { return new GitRun(-1, "", "이 PC에 Git이 설치되어 있지 않습니다 (PATH에 git 없음)"); }
        if (p == null) return new GitRun(-1, "", "Git을 실행하지 못했습니다");
        using (p)
        {
            var outTask = p.StandardOutput.ReadToEndAsync();
            var errTask = p.StandardError.ReadToEndAsync();
            if (!p.WaitForExit(Timeout))
            {
                try { p.Kill(entireProcessTree: true); } catch (InvalidOperationException) { }
                return new GitRun(-1, "", "Git이 " + (int)Timeout.TotalSeconds + "초 안에 끝나지 않았습니다");
            }
            p.WaitForExit(); // stdout / stderr drained
            return new GitRun(p.ExitCode, outTask.Result, errTask.Result);
        }
    }
}

/// <summary>Branch of a folder, read from <c>.git</c> / <c>HEAD</c> without running git.</summary>
/// <param name="Branch">Branch name, or the short commit id when HEAD is detached.</param>
/// <param name="Worktree">The folder is a linked worktree (<c>git worktree add</c>), not the main checkout.</param>
public sealed record GitHead(string Branch, bool Worktree, string Top);

/// <summary>Thrown with an HTTP status and a message for the phone.</summary>
public sealed class WorktreeException : Exception
{
    public int Status { get; }
    public WorktreeException(int status, string message) : base(message) { Status = status; }
}

/// <summary>
/// Parallel tasks in git worktrees: <c>git worktree add -b &lt;task&gt; &lt;repo&gt;-&lt;task&gt; HEAD</c> next to the main
/// checkout, and <c>git worktree remove</c> (never forced, never deleting a branch) when the task is over.
/// </summary>
public static class GitWorktrees
{
    public const int MaxSlug = 40;
    private static readonly Regex SlugShape = new("^[a-z0-9][a-z0-9._-]*$", RegexOptions.CultureInvariant);

    /// <summary>
    /// The task name as a branch and folder suffix: trimmed, lower case, spaces → '-'. Null + why when it cannot be
    /// one (ASCII letters, digits, '-', '_', '.' only; git ref rules).
    /// </summary>
    public static (string? Slug, string? Why) Slug(string? name)
    {
        var s = Regex.Replace((name ?? "").Trim().ToLowerInvariant(), @"\s+", "-");
        if (s.Length == 0) return (null, "작업 이름을 입력하세요");
        if (s.Length > MaxSlug) return (null, $"작업 이름은 {MaxSlug}자 이하로 입력하세요");
        if (!SlugShape.IsMatch(s)) return (null, "작업 이름은 영문 소문자·숫자·-·_·.만 쓸 수 있습니다 (영문·숫자로 시작)");
        if (s.Contains("..", StringComparison.Ordinal) || s.EndsWith('.') || s.EndsWith(".lock", StringComparison.Ordinal))
            return (null, "Git 브랜치 이름으로 쓸 수 없는 작업 이름입니다");
        return (s, null);
    }

    /// <summary>The new worktree's folder: beside the main checkout, "&lt;repo name&gt;-&lt;slug&gt;".</summary>
    public static string WorktreePath(string mainTop, string slug)
    {
        var top = Path.GetFullPath(mainTop).TrimEnd('\\', '/');
        var parent = Path.GetDirectoryName(top) ?? throw new WorktreeException(400, "드라이브 맨 위의 저장소에는 worktree를 만들 수 없습니다");
        return Path.Combine(parent, Path.GetFileName(top) + "-" + slug);
    }

    /// <summary>Main checkout of the repository holding <paramref name="dir"/> (also when it is a linked worktree).</summary>
    internal static string MainTop(IGitRunner git, string dir)
    {
        var common = git.Run(dir, "rev-parse", "--path-format=absolute", "--git-common-dir");
        if (!common.Ok) throw new WorktreeException(common.ExitCode == -1 ? 503 : 400, NotRepo(dir, common));
        var c = Path.GetFullPath(common.Stdout.Trim().Replace('/', '\\')).TrimEnd('\\');
        // <main>\.git for a normal repository; a bare one (no main checkout) has no folder to put a sibling next to.
        if (!string.Equals(Path.GetFileName(c), ".git", StringComparison.OrdinalIgnoreCase))
            throw new WorktreeException(400, "작업 폴더가 없는 저장소(bare)에는 worktree를 만들 수 없습니다");
        return Path.GetDirectoryName(c) ?? throw new WorktreeException(400, "저장소 폴더를 찾지 못했습니다: " + dir);
    }

    private static string NotRepo(string dir, GitRun r) =>
        r.ExitCode == -1 ? r.Message : "Git 저장소가 아닙니다: " + dir + (r.Message.Length > 0 ? " (" + r.Message + ")" : "");

    /// <summary>
    /// Adds the worktree for <paramref name="slug"/> from <paramref name="dir"/>'s current HEAD and returns its folder.
    /// Uncommitted changes in <paramref name="dir"/> stay there (the new branch starts from HEAD).
    /// </summary>
    public static string Add(IGitRunner git, string dir, string slug, Func<string, bool>? exists = null)
    {
        exists ??= p => Directory.Exists(p) || File.Exists(p);
        if (!Directory.Exists(dir)) throw new WorktreeException(400, "폴더가 없습니다: " + dir);
        var main = MainTop(git, dir);
        var path = WorktreePath(main, slug);
        if (exists(path)) throw new WorktreeException(409, "이미 있는 폴더입니다: " + path);
        var head = git.Run(dir, "rev-parse", "--verify", "-q", "HEAD");
        if (!head.Ok) throw new WorktreeException(400, "커밋이 없는 저장소입니다. 먼저 커밋한 뒤 worktree를 만드세요");
        var add = git.Run(dir, "worktree", "add", "-b", slug, path, "HEAD");
        if (!add.Ok) throw new WorktreeException(add.ExitCode == -1 ? 503 : 409, "git worktree add 실패: " + add.Message);
        return path;
    }

    /// <summary>
    /// <c>git worktree remove</c> of a linked worktree (run in the main checkout). Without --force git refuses a worktree
    /// with changes or untracked files; that message goes back as is. The branch stays.
    /// </summary>
    public static void Remove(IGitRunner git, string top)
    {
        var main = MainTop(git, top);
        var rm = git.Run(main, "worktree", "remove", top);
        if (!rm.Ok) throw new WorktreeException(rm.ExitCode == -1 ? 503 : 409, "git worktree remove 실패: " + rm.Message);
    }

    // ---- branch of a folder (session cards), from the files git keeps

    /// <summary>
    /// Branch of the checkout holding <paramref name="dir"/>: the nearest <c>.git</c> folder or file above it, then that
    /// git folder's <c>HEAD</c>. Null when not in a repository (or unreadable).
    /// </summary>
    public static GitHead? Head(string? dir)
    {
        if (string.IsNullOrWhiteSpace(dir) || dir.StartsWith('/')) return null;
        try
        {
            var d = new DirectoryInfo(Path.GetFullPath(dir));
            if (!d.Exists) return null;
            for (int depth = 0; d != null && depth < 32; depth++, d = d.Parent)
            {
                var dotGit = Path.Combine(d.FullName, ".git");
                if (Directory.Exists(dotGit)) return Read(dotGit, d.FullName, worktree: false);
                if (File.Exists(dotGit))
                {
                    // "gitdir: <path>": a linked worktree (its git folder has commondir) or a submodule (it has not).
                    var line = File.ReadLines(dotGit).FirstOrDefault() ?? "";
                    if (!line.StartsWith("gitdir:", StringComparison.Ordinal)) return null;
                    var gitDir = line[7..].Trim();
                    if (!Path.IsPathRooted(gitDir)) gitDir = Path.Combine(d.FullName, gitDir);
                    gitDir = Path.GetFullPath(gitDir);
                    return Read(gitDir, d.FullName, worktree: File.Exists(Path.Combine(gitDir, "commondir")));
                }
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException
                                       or System.Security.SecurityException) { }
        return null;
    }

    private static GitHead? Read(string gitDir, string top, bool worktree)
    {
        var headFile = Path.Combine(gitDir, "HEAD");
        if (!File.Exists(headFile)) return null;
        var branch = ParseHead(File.ReadAllText(headFile));
        return branch == null ? null : new GitHead(branch, worktree, top);
    }

    /// <summary>HEAD file text → branch ("ref: refs/heads/x" → "x") or a short commit id (detached); null otherwise.</summary>
    public static string? ParseHead(string text)
    {
        var t = text.Trim();
        const string refHeads = "ref: refs/heads/";
        if (t.StartsWith(refHeads, StringComparison.Ordinal)) return t[refHeads.Length..].Trim() is { Length: > 0 } b ? b : null;
        if (t.StartsWith("ref: ", StringComparison.Ordinal)) return t[5..].Trim() is { Length: > 0 } r ? r : null;
        if (t.Length >= 7 && t.All(Uri.IsHexDigit)) return t[..7];
        return null;
    }

    private static readonly ConcurrentDictionary<string, (GitHead? Head, DateTime At)> HeadCache = new(StringComparer.OrdinalIgnoreCase);
    private static readonly TimeSpan HeadTtl = TimeSpan.FromSeconds(10);

    /// <summary><see cref="Head"/>, remembered per folder for a few seconds (the session list asks every few seconds).</summary>
    public static GitHead? CachedHead(string? dir)
    {
        if (string.IsNullOrWhiteSpace(dir)) return null;
        var now = DateTime.UtcNow;
        if (HeadCache.TryGetValue(dir, out var c) && now - c.At < HeadTtl) return c.Head;
        if (HeadCache.Count > 2000) HeadCache.Clear();
        var h = Head(dir);
        HeadCache[dir] = (h, now);
        return h;
    }

    /// <summary>Forgets a folder's cached branch (after adding or removing a worktree there).</summary>
    public static void Forget(string dir) => HeadCache.TryRemove(dir, out _);
}
