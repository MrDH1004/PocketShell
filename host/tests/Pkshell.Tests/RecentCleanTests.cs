using Pkshell.Core.External;
using Pkshell.Core.Files;
using Pkshell.Core.Projects;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

/// <summary>최근 정리: what is hidden, and which folder may go to the Recycle Bin (nothing is deleted here).</summary>
public sealed class RecentCleanTests : IDisposable
{
    private readonly string _root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "psh-clean-" + Guid.NewGuid().ToString("N"))).FullName;
    private string Home => Path.Combine(_root, "home");

    public void Dispose() => TestBin.DeleteTree(_root);

    private static SessionDto Rec(string id, string cwd, string at) => new() { Id = id, Kind = "history", State = "exited", Cwd = cwd, LastActivity = at };

    // ---- hidden records

    [Fact]
    public void ACleanedRecordStaysHiddenAcrossRestartsUntilTheFolderIsUsedAgain()
    {
        var old = Rec("a1", @"E:\w\한글 앱", "2026-01-01T00:00:00.000Z");
        new HiddenRecents(_root).Hide([old]);

        var h = new HiddenRecents(_root); // restarted
        Assert.True(h.Filter()(old));
        Assert.False(h.Filter()(Rec("b2", old.Cwd, "2026-01-02T00:00:00.000Z")));       // a new session there
        Assert.False(h.Filter()(Rec("a1", old.Cwd, "2026-01-02T00:00:00.000Z")));       // the same window used again
        Assert.False(h.Filter()(Rec("c3", @"E:\w\other", "2025-01-01T00:00:00.000Z")));

        Assert.Equal(1, h.Restore(["a1", "nope"]));
        Assert.False(h.Filter()(old));
        Assert.False(new HiddenRecents(_root).Filter()(old));
    }

    [Fact]
    public void ABrokenFileShowsEverything()
    {
        File.WriteAllText(Path.Combine(_root, "hidden-recents.json"), "{oops");
        Assert.False(new HiddenRecents(_root).Filter()(Rec("a1", @"E:\w", "2026")));
    }

    [Fact]
    public void OnlyAFolderThatIsReallyMissingIsGone()
    {
        Assert.False(FolderCleanup.IsGone(_root));
        Assert.True(FolderCleanup.IsGone(Path.Combine(_root, "없음")));
        Assert.True(FolderCleanup.IsGone(Path.Combine(_root, "없음", "sub")));
        var free = "ZYXWVUTSRQPONMLKJIHGFEDCBA".First(c => !DriveInfo.GetDrives().Any(d => d.Name[0] == c));
        Assert.False(FolderCleanup.IsGone($@"{free}:\work\app")); // the drive is not connected
        Assert.False(FolderCleanup.IsGone(@"\\server\share\app"));
        Assert.False(FolderCleanup.IsGone("/home/me"));
        Assert.False(FolderCleanup.IsGone(""));
    }

    // ---- PC windows without an AI

    private static SessionDto Win(int pid, string cwd, string? agent = null, bool ai = false) =>
        new() { Id = "ext-" + pid, Kind = "external", State = "running", Pid = pid, CreatedAt = "2026-01-01T00:00:00.000Z", Cwd = cwd, Shell = "cmd", Agent = agent, AiSeen = ai };

    [Fact]
    public void OnlyWindowsThatRanAnAiCount()
    {
        var file = Path.Combine(_root, "recent-externals.json");
        var r = new RecentExternals(file);
        var plain = Win(1, @"E:\w\ops");
        var late = Win(2, @"E:\w\app");
        r.Observe([plain, late, Win(3, @"E:\w\wsl", ai: true)]);
        Assert.False(r.HadAi(plain));
        Assert.False(r.HadAi(late));
        Assert.True(r.HadAi(Win(2, @"E:\w\app", "claude"))); // at once, before it is recorded

        r.Observe([plain, Win(2, @"E:\w\app", "claude"), Win(3, @"E:\w\wsl")]);
        Assert.True(r.HadAi(late)); // the AI was quit, the window is still open
        r.Observe([]);

        var closed = new RecentExternals(file).Closed();
        Assert.Equal(3, closed.Count); // the plain window's record is kept, only not listed
        Assert.Equal([@"E:\w\app", @"E:\w\wsl"], closed.Where(r.HadAi).Select(s => s.Cwd).Order());
    }

    [Theory]
    [InlineData("✳ 작업 이름", true)]
    [InlineData("⠐ building", true)]
    [InlineData("unity", false)]
    [InlineData("KAIA NAS 폴더 연결", false)]
    [InlineData("", false)]
    [InlineData(null, false)]
    public void TheTitleGlyphMarksAnAi(string? title, bool ai) => Assert.Equal(ai, RecentExternals.IsAiTitle(title));

    [Fact]
    public void PlainWindowsMakeRoomFirst()
    {
        var r = new RecentExternals(Path.Combine(_root, "recent-externals.json"));
        r.Observe([Win(1, @"E:\w\ai", "claude")]);
        r.Observe([]);
        for (int i = 0; i < RecentExternals.MaxEntries; i++) r.Observe([Win(100 + i, @"E:\w\ops")]);
        r.Observe([]);
        Assert.Equal(RecentExternals.MaxEntries, r.Closed().Count);
        Assert.Contains(r.Closed(), s => s.Agent == "claude");
    }

    // ---- folders PocketShell made

    private static FolderCleanup.Surroundings Around(string[]? prot = null, string[]? trees = null, string[]? projects = null, (string, string)[]? use = null, string[]? sched = null) =>
        new(prot ?? [], trees ?? [], projects ?? [], use ?? [], sched ?? []);

    private FolderCleanup Cleanup(FolderCleanup.Surroundings? a = null) => new(new CreatedFolders(Home), a ?? Around());

    private string Ours(string name)
    {
        var dir = Path.Combine(_root, name);
        Assert.True(NewFolder.Create(dir));
        new CreatedFolders(Home).Add(dir, "project");
        return dir;
    }

    [Fact]
    public void CreateTellsWhetherItMadeTheFolder()
    {
        var dir = Path.Combine(_root, "새 앱");
        Assert.True(NewFolder.Create(dir));
        Assert.False(NewFolder.Create(dir));
        File.WriteAllText(Path.Combine(_root, "file"), "");
        Assert.False(NewFolder.Create(Path.Combine(_root, "file")));
        Assert.Throws<DirectoryNotFoundException>(() => NewFolder.Create(Path.Combine(_root, "a", "b")));
        var deep = _root;
        while (deep.Length < 300) Assert.True(NewFolder.Create(deep = Path.Combine(deep, new string('d', 50))));
        Assert.NotNull(FolderIdentity.Of(deep));
    }

    [Theory]
    [InlineData("app")]
    [InlineData("한글 이름 앱")]
    public void OnlyTheRecordedDirectoryItselfQualifies(string name)
    {
        var dir = Ours(name);
        Assert.Null(Cleanup().WhyNot(dir));
        Assert.Null(Cleanup().WhyNot(dir.ToUpperInvariant() + "\\"));

        var theirs = Directory.CreateDirectory(Path.Combine(_root, "existing")).FullName;
        Assert.Equal(FolderCleanup.NotOurs, Cleanup().WhyNot(theirs));
        Assert.Equal(FolderCleanup.NotOurs, Cleanup().WhyNot(Path.Combine(dir, "sub")));

        // Another directory at the same path (made within the 15 s in which NTFS hands on the old creation time).
        Directory.Delete(dir);
        Directory.CreateDirectory(dir);
        Assert.False(Cleanup().IsOurs(dir));
        Assert.Equal(FolderCleanup.NotOurs, Cleanup().WhyNot(dir));

        // Moved away and another folder moved in.
        Directory.Delete(dir);
        Directory.Move(theirs, dir);
        Assert.False(Cleanup().IsOurs(dir));
    }

    [Fact]
    public void AJunctionPutWhereTheFolderWasIsRefused()
    {
        var dir = Ours("linked");
        var moved = Path.Combine(_root, "moved");
        Directory.Move(dir, moved);
        TestBin.Junction(dir, moved);
        Assert.Equal(FolderCleanup.NotOurs, Cleanup().WhyNot(dir));
        Directory.Delete(dir);
    }

    [Fact]
    public void ABrokenRecordFileMeansNothingIsOursAndIsNotOverwritten()
    {
        var dir = Ours("app");
        File.WriteAllText(CreatedFolders.FileIn(Home), "[broken");
        Assert.Equal(FolderCleanup.NotOurs, Cleanup().WhyNot(dir));
        Ours("app2");
        Assert.Equal("[broken", File.ReadAllText(CreatedFolders.FileIn(Home)));
    }

    [Fact]
    public void WhatIsAroundTheFolderCanKeepIt()
    {
        var dir = Ours("app");
        var sub = Directory.CreateDirectory(Path.Combine(dir, "sub")).FullName;
        void Refused(FolderCleanup.Surroundings a, string word) => Assert.Contains(word, Cleanup(a).WhyNot(dir));

        Refused(Around(prot: [dir]), "루트");
        Refused(Around(prot: [sub]), "루트");
        Refused(Around(trees: [_root]), "루트");
        Refused(Around(use: [(dir, "세션 가")]), "세션 가");
        Refused(Around(use: [(sub, "세션 나")]), "세션 나");
        Refused(Around(sched: [sub]), "예약");
        Refused(Around(projects: [dir, sub]), "sub");

        Assert.Null(Cleanup(Around(prot: [_root], projects: [dir, Path.Combine(dir, "gone"), _root + @"\app2"], use: [(_root, "위")])).WhyNot(dir));
        Assert.Contains("드라이브", Cleanup().WhyNot(@"C:\"));
        Assert.NotNull(Cleanup().WhyNot("app"));
        Assert.NotNull(Cleanup().WhyNot(null));

        var inner = Path.Combine(dir, "inner"); // another folder PocketShell made, inside this one
        Assert.True(NewFolder.Create(inner));
        new CreatedFolders(Home).Add(inner, "folder");
        Assert.Contains("inner", Cleanup().WhyNot(dir));
    }

    [Fact]
    public void ThisPcsOwnFoldersAreProtected()
    {
        var (exact, trees) = FolderCleanup.ThisPc();
        foreach (var f in new[] { Environment.SpecialFolder.UserProfile, Environment.SpecialFolder.DesktopDirectory, Environment.SpecialFolder.MyDocuments, Environment.SpecialFolder.LocalApplicationData })
            Assert.Contains(exact, p => ProjectFolders.IsInside(p, Environment.GetFolderPath(f)));
        Assert.Contains(trees, p => ProjectFolders.IsInside(p, Environment.SystemDirectory));
    }

    private static void Git(string dir, params string[] args)
    {
        var r = ProcessGitRunner.Instance.Run(dir, ["-c", "user.name=t", "-c", "user.email=t@example.com", .. args]);
        Assert.True(r.Ok, r.Message);
    }

    [Fact]
    public void GitWorktreesAreRefusedAndUnsavedWorkIsCounted()
    {
        var dir = Ours("repo");
        FolderContents Look() => FolderCleanup.Look(dir, TimeSpan.FromSeconds(30));
        File.WriteAllText(Path.Combine(dir, "a.txt"), "12345");
        var plain = Look();
        Assert.Equal((1, 5, true), (plain.Files, plain.Bytes, plain.Complete));
        Assert.Null(FolderCleanup.Git(dir, plain, ProcessGitRunner.Instance));

        Git(dir, "init", "-q");
        var g = FolderCleanup.Git(dir, Look(), ProcessGitRunner.Instance); // no commit yet
        Assert.Equal(new FolderGit(1, 0, 0, false), g);
        Git(dir, "add", ".");
        Git(dir, "commit", "-q", "-m", "one");
        File.WriteAllText(Path.Combine(dir, "a.txt"), "changed");
        Git(dir, "stash");
        File.WriteAllText(Path.Combine(dir, "b.txt"), "new");
        Assert.Equal(new FolderGit(1, 1, 1, false), FolderCleanup.Git(dir, Look(), ProcessGitRunner.Instance));
        Assert.Null(FolderCleanup.WhyNot(dir, Look()));

        var tree = Path.Combine(_root, "repo-task");
        Git(dir, "worktree", "add", "-q", "-b", "task", tree);
        Assert.Contains("연결된 git worktree", FolderCleanup.WhyNot(dir, Look()));
        Assert.Contains("worktree 폴더", FolderCleanup.WhyNot(tree, FolderCleanup.Look(tree, TimeSpan.FromSeconds(30))));
        var outer = Path.Combine(_root, "outer"); // a worktree somewhere below
        Directory.CreateDirectory(outer);
        Directory.Move(tree, Path.Combine(outer, "wt"));
        Assert.Contains("(wt)", FolderCleanup.WhyNot(outer, FolderCleanup.Look(outer, TimeSpan.FromSeconds(30))));
    }

    [Fact]
    public void PushedWorkIsNotCountedAndABrokenRepositoryIsUnknown()
    {
        var dir = Ours("clone");
        var remote = Directory.CreateDirectory(Path.Combine(_root, "remote.git")).FullName;
        Git(remote, "init", "-q", "--bare");
        Git(dir, "init", "-q", "-b", "main");
        File.WriteAllText(Path.Combine(dir, "a"), "1");
        Git(dir, "add", ".");
        Git(dir, "commit", "-q", "-m", "one");
        Git(dir, "remote", "add", "origin", remote);
        Git(dir, "push", "-q", "origin", "main");
        FolderContents Look() => FolderCleanup.Look(dir, TimeSpan.FromSeconds(30));
        Assert.Null(FolderCleanup.Git(dir, Look(), ProcessGitRunner.Instance));

        File.Delete(Path.Combine(dir, ".git", "HEAD"));
        Assert.True(FolderCleanup.Git(dir, Look(), ProcessGitRunner.Instance)!.Unknown);
    }

    [Fact]
    public void LookStopsAtItsLimitAndDoesNotFollowLinks()
    {
        var dir = Ours("links");
        var big = Directory.CreateDirectory(Path.Combine(_root, "big")).FullName;
        File.WriteAllText(Path.Combine(big, "x"), "123456789");
        TestBin.Junction(Path.Combine(dir, "to-big"), big);
        var c = FolderCleanup.Look(dir, TimeSpan.FromSeconds(30));
        Assert.Equal((0, 0, true), (c.Files, c.Bytes, c.Complete));
        Assert.False(FolderCleanup.Look(dir, TimeSpan.FromTicks(-1)).Complete);
        Directory.Delete(Path.Combine(dir, "to-big"));
    }
}
