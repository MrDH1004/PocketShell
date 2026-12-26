using Pkshell.Core.External;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

public sealed class RecentExternalsTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "psh-recent-" + Guid.NewGuid().ToString("N"));
    private string FilePath => Path.Combine(_dir, "recent-externals.json");

    public void Dispose()
    {
        if (Directory.Exists(_dir)) Directory.Delete(_dir, recursive: true);
    }

    private static SessionDto Ext(string cwd, string? agent = null, string title = "") =>
        new() { Kind = "external", Cwd = cwd, Agent = agent, Title = title, Shell = "cmd" };

    [Fact]
    public void ClosedConsoleAppearsAndAliveOneDoesNot()
    {
        var r = new RecentExternals(FilePath);
        r.Observe(new[] { Ext(@"E:\Work\a", "claude", "✳ alpha"), Ext(@"E:\Work\b") });
        Assert.Empty(r.Closed());

        r.Observe(new[] { Ext(@"E:\Work\b") });
        var closed = Assert.Single(r.Closed());
        Assert.Equal(RecentExternals.Kind, closed.Kind);
        Assert.Equal("alpha", closed.Title);
        Assert.Equal("claude", closed.Agent);
        Assert.Equal(@"E:\Work\a", closed.Cwd);
        Assert.Equal(RecentExternals.IdFor(@"E:\Work\a", "claude"), closed.Id);
    }

    [Fact]
    public void PersistsAcrossInstancesAndRemoveDeletes()
    {
        var r = new RecentExternals(FilePath);
        r.Observe(new[] { Ext(@"E:\Work\a", "gpt") });
        r.Observe(Array.Empty<SessionDto>());

        var reloaded = new RecentExternals(FilePath);
        var e = Assert.Single(reloaded.Closed());
        Assert.Equal("a", e.Title); // no console title seen: folder name
        Assert.True(reloaded.Remove(e.Id));
        Assert.Empty(new RecentExternals(FilePath).Closed());
        Assert.False(reloaded.Remove(e.Id));
    }

    [Fact]
    public void EmptyTitleKeepsKnownTitle()
    {
        var r = new RecentExternals(FilePath);
        r.Observe(new[] { Ext(@"E:\Work\a", null, "my console") });
        r.Observe(new[] { Ext(@"E:\Work\a") }); // light snapshot (no title)
        r.Observe(Array.Empty<SessionDto>());
        Assert.Equal("my console", Assert.Single(r.Closed()).Title);
    }

    [Fact]
    public void IdIgnoresCaseAndTrailingSeparatorButNotAgent()
    {
        Assert.Equal(RecentExternals.IdFor(@"E:\Work\A\", "claude"), RecentExternals.IdFor(@"e:\work\a", "claude"));
        Assert.NotEqual(RecentExternals.IdFor(@"E:\Work\a", "claude"), RecentExternals.IdFor(@"E:\Work\a", null));
        Assert.StartsWith(RecentExternals.IdPrefix, RecentExternals.IdFor(@"E:\Work\a", null), StringComparison.Ordinal);
    }

    [Fact]
    public void EveryClosedConsoleIsKept()
    {
        static SessionDto Win(int pid, string start, string? agent, string cwd = @"E:\Work\a") =>
            new() { Kind = "external", Cwd = cwd, Agent = agent, Shell = "cmd", Pid = pid, CreatedAt = start };
        var r = new RecentExternals(FilePath);
        r.Observe(new[] { Win(10, "2026-11-08T01:00:00Z", "claude"), Win(20, "2026-11-08T02:00:00Z", null) });
        r.Observe(new[] { Win(20, "2026-11-08T02:00:00Z", null) });
        // window 10 closed: listed although its folder is still open in window 20
        Assert.Equal(RecentExternals.IdForConsole(10, "2026-11-08T01:00:00Z"), Assert.Single(r.Closed()).Id);
        r.Observe(Array.Empty<SessionDto>());
        Assert.Equal(2, r.Closed().Count);

        // the same folder opened and closed again adds a record, the earlier ones stay
        r.Observe(new[] { Win(30, "2026-11-08T03:00:00Z", "claude", @"e:\work\A\") });
        r.Observe(Array.Empty<SessionDto>());
        var closed = new RecentExternals(FilePath).Closed();
        Assert.Equal(3, closed.Count);
        Assert.Equal(RecentExternals.IdForConsole(30, "2026-11-08T03:00:00Z"), closed[0].Id);
        // pid reused by a later process = another window
        Assert.NotEqual(RecentExternals.IdForConsole(10, "a"), RecentExternals.IdForConsole(10, "b"));
    }

    [Fact]
    public void AgentSeenOnceIsKeptAndCwdFollowsTheConsole()
    {
        var w = new SessionDto { Kind = "external", Cwd = @"E:\Work\a", Agent = "claude", Shell = "cmd", Pid = 5, CreatedAt = "t" };
        var r = new RecentExternals(FilePath);
        r.Observe(new[] { w });
        r.Observe(new[] { new SessionDto { Kind = "external", Cwd = @"E:\Work\b", Agent = null, Shell = "cmd", Pid = 5, CreatedAt = "t" } });
        r.Observe(Array.Empty<SessionDto>());
        var e = Assert.Single(new RecentExternals(FilePath).Closed()); // id survives a reload
        Assert.Equal("claude", e.Agent);
        Assert.Equal(@"E:\Work\b", e.Cwd);
    }

    [Fact]
    public void KeepsNewestEntriesOnly()
    {
        var r = new RecentExternals(FilePath);
        for (int i = 0; i < RecentExternals.MaxEntries + 5; i++)
        {
            r.Observe(new[] { Ext($@"E:\Work\p{i}") });
            Thread.Sleep(2); // distinct last-seen times (ms resolution)
        }
        r.Observe(Array.Empty<SessionDto>());
        var closed = r.Closed();
        Assert.Equal(RecentExternals.MaxEntries, closed.Count);
        Assert.Equal($@"E:\Work\p{RecentExternals.MaxEntries + 4}", closed[0].Cwd);
    }

    [Theory]
    [InlineData("✳ kaia_axsprint", "kaia_axsprint")]
    [InlineData("⠂ flowdesk", "flowdesk")]
    [InlineData("plain title", "plain title")]
    [InlineData("✳", "")]
    public void CleanTitleDropsLeadingGlyphs(string raw, string expected) => Assert.Equal(expected, RecentExternals.CleanTitle(raw));

    [Fact]
    public void ResumeCommandPerAgent()
    {
        Assert.Equal("claude --continue", RecentExternals.ResumeCommand("claude"));
        Assert.Equal("codex resume --last", RecentExternals.ResumeCommand("gpt"));
        Assert.Equal("qwen --continue", RecentExternals.ResumeCommand("qwen"));
        Assert.Null(RecentExternals.ResumeCommand(null));
    }
    // ---- filter (0.2.197)

    private static readonly RecentFilter.KnownFolders Known = new(
        Exact: new[] { @"C:\Users\me", @"C:\Users\me\OneDrive\바탕 화면", @"C:\Users\me\OneDrive\Documents", @"C:\Users\me\Downloads" },
        Trees: new[] { @"C:\Windows", @"C:\Program Files", @"C:\Program Files (x86)", @"C:\Users\me\AppData" },
        Temp: new[] { @"C:\Users\me\AppData\Local\Temp\" });

    // E:\Work\repo is a git repo (subfolders too); the home folder and Documents are inside one as well
    private static bool IsProject(string dir) =>
        dir.StartsWith(@"E:\Work\repo", StringComparison.OrdinalIgnoreCase) || dir.StartsWith(@"C:\Users\me", StringComparison.OrdinalIgnoreCase);

    [Theory]
    [InlineData(@"C:\Users\me\OneDrive\바탕 화면", null, false)] // .bat run from the desktop
    [InlineData(@"C:\Windows\System32", null, false)]
    [InlineData(@"C:\Windows\SysWOW64", null, false)]
    [InlineData(@"C:\Users\me", null, false)]
    [InlineData(@"C:\Users\me\OneDrive\Documents", null, false)]
    [InlineData(@"C:\Users\me\Downloads", null, false)]
    [InlineData(@"C:\Users\me\AppData\Local\Temp\x1", null, false)]
    [InlineData(@"C:\Users\me\AppData\Local\Programs\Microsoft VS Code", null, false)]
    [InlineData(@"C:\Program Files\Git", null, false)]
    [InlineData(@"C:\Program Files (x86)\Steam", null, false)]
    [InlineData(@"D:\", null, false)]
    [InlineData(@"D:", null, false)]
    [InlineData(@"E:\Work\repo", null, true)]
    [InlineData(@"E:\Work\repo\src", null, true)]
    [InlineData(@"C:\Users\me\OneDrive\Desktop2\proj", null, true)] // a project below an excluded exact folder
    [InlineData(@"E:\Work\plain", null, false)]
    [InlineData(@"E:\Work\plain", "claude", true)]
    [InlineData(@"C:\Users\me", "claude", true)] // AI CLIs are kept anywhere...
    [InlineData(@"C:\Windows\System32", "gpt", true)]
    [InlineData(@"D:\", "qwen", true)]
    [InlineData(@"C:\Users\me\AppData\Local\Temp\x1", "claude", false)] // ...but in temp
    [InlineData(@"c:\windows\system32\", null, false)] // case and trailing separators ignored
    [InlineData(@"c:/users/ME/", null, false)]
    [InlineData(@"c:\users\me\appdata\local\temp", "claude", false)]
    [InlineData(@"e:\work\REPO\", null, true)]
    [InlineData(@"C:\Windowsx\tool", null, false)] // not under C:\Windows (and not a project)
    [InlineData("  ", "claude", false)]
    public void FilterKeepsOnlyUsefulFolders(string cwd, string? agent, bool keep) =>
        Assert.Equal(keep, RecentFilter.ShouldRemember(cwd, agent, Known, IsProject));

    [Fact]
    public void RegisteredFoldersCountAsProjects()
    {
        var roots = new[] { @"E:\Projects\" };
        var favs = new[] { @"F:\Notes" };
        Assert.True(RecentFilter.IsRegistered(@"E:\Projects", roots, favs));
        Assert.True(RecentFilter.IsRegistered(@"e:\projects\new-app\", roots, favs));
        Assert.True(RecentFilter.IsRegistered(@"f:\notes\", roots, favs));
        Assert.False(RecentFilter.IsRegistered(@"F:\Notes\sub", roots, favs)); // favorites are exact folders
        Assert.False(RecentFilter.IsRegistered(@"E:\ProjectsOld", roots, favs));
        bool registered(string d) => RecentFilter.IsRegistered(d, roots, favs);
        Assert.True(RecentFilter.ShouldRemember(@"E:\Projects\app", null, Known, registered));
        Assert.False(RecentFilter.ShouldRemember(@"E:\Other", null, Known, registered));
    }

    [Fact]
    public void GitCheckFindsDotGitFolderOrFileAbove()
    {
        var repo = Path.Combine(_dir, "repo");
        var wt = Path.Combine(_dir, "wt");
        var plain = Path.Combine(_dir, "plain");
        Directory.CreateDirectory(Path.Combine(repo, ".git"));
        Directory.CreateDirectory(Path.Combine(repo, "src", "deep"));
        Directory.CreateDirectory(wt);
        File.WriteAllText(Path.Combine(wt, ".git"), "gitdir: x");
        Directory.CreateDirectory(plain);
        Assert.True(RecentFilter.InGitRepo(repo));
        Assert.True(RecentFilter.InGitRepo(Path.Combine(repo, "src", "deep")));
        Assert.True(RecentFilter.InGitRepo(wt));
        Assert.Equal(RecentFilter.InGitRepo(Path.GetTempPath()), RecentFilter.InGitRepo(plain)); // nothing added by plain itself
    }

    private static bool Keep(string cwd, string? agent) => RecentFilter.ShouldRemember(cwd, agent, Known, IsProject);

    [Fact]
    public void ObserveSkipsJunkAndRecordsOnceAnAgentAppears()
    {
        var r = new RecentExternals(FilePath, Keep);
        var desk = new SessionDto { Kind = "external", Cwd = @"C:\Users\me\OneDrive\바탕 화면", Shell = "cmd", Pid = 1, CreatedAt = "t1" };
        r.Observe(new[] { desk, Ext(@"E:\Work\repo"), Ext(@"C:\Windows\System32") });
        r.Observe(Array.Empty<SessionDto>());
        Assert.Equal(@"E:\Work\repo", Assert.Single(r.Closed()).Cwd);

        desk.Agent = "claude"; // an AI CLI started on the desktop: worth reopening
        desk.CreatedAt = "t2";
        r.Observe(new[] { desk });
        r.Observe(Array.Empty<SessionDto>());
        Assert.Equal(2, r.Closed().Count);
    }

    [Fact]
    public void ConsoleMovingIntoJunkIsForgotten()
    {
        static SessionDto W(string cwd) => new() { Kind = "external", Cwd = cwd, Shell = "pwsh", Pid = 7, CreatedAt = "t" };
        var r = new RecentExternals(FilePath, Keep);
        r.Observe(new[] { W(@"E:\Work\repo") });
        r.Observe(new[] { W(@"C:\Program Files") });
        r.Observe(Array.Empty<SessionDto>());
        Assert.Empty(r.Closed());
    }

    [Fact]
    public void LoadRemovesJunkOnceWithBackup()
    {
        var all = new RecentExternals(FilePath); // no filter: writes the old-style file
        all.Observe(new[] { Ext(@"C:\Users\me"), Ext(@"C:\Windows\System32"), Ext(@"E:\Work\repo"), Ext(@"E:\Work\plain", "claude"), Ext(@"C:\Users\me\AppData\Local\Temp\a", "gpt") });
        all.Observe(Array.Empty<SessionDto>());
        Assert.Equal(5, all.Closed().Count);

        var cleaned = new RecentExternals(FilePath, Keep);
        Assert.Equal(new[] { @"E:\Work\plain", @"E:\Work\repo" }, cleaned.Closed().Select(e => e.Cwd).OrderBy(c => c, StringComparer.Ordinal));
        var backup = Assert.Single(Directory.GetFiles(_dir, "recent-externals.json.bak-*"));
        Assert.Equal(5, new RecentExternals(backup).Closed().Count);
        Assert.Equal(2, new RecentExternals(FilePath).Closed().Count); // saved

        _ = new RecentExternals(FilePath, Keep); // second load: nothing to drop, no new backup
        Assert.Single(Directory.GetFiles(_dir, "recent-externals.json.bak-*"));
    }
}
