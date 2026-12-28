using Pkshell.Core.Files;

namespace Pkshell.Tests;

public sealed class FileSearchTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "pkshell-search-" + Guid.NewGuid().ToString("N"));

    public FileSearchTests() => Directory.CreateDirectory(_dir);

    public void Dispose()
    {
        foreach (var f in Directory.EnumerateFileSystemEntries(_dir, "*", SearchOption.AllDirectories))
            File.SetAttributes(f, FileAttributes.Normal);
        Directory.Delete(_dir, recursive: true);
    }

    private void Touch(string relative)
    {
        var p = Path.Combine(_dir, relative);
        Directory.CreateDirectory(Path.GetDirectoryName(p)!);
        File.WriteAllText(p, "x");
    }

    [Theory]
    [InlineData("report", "Q3-Report.docx", true)]
    [InlineData("REPORT", "q3-report.docx", true)]
    [InlineData("png", "shot.PNG", true)]
    [InlineData(".png", "shot.png", true)]
    [InlineData(".png", "png-notes.txt", false)]
    [InlineData("*.png", "a.png", true)]
    [InlineData("*.png", "a.png.bak", false)]
    [InlineData("img?.jpg", "img1.jpg", true)]
    [InlineData("img?.jpg", "img10.jpg", false)]
    [InlineData("a*b", "a-x-b", true)]
    [InlineData("a+b", "a+b.txt", true)] // regex characters are plain text
    [InlineData("한글", "한글메모.md", true)]
    public void MatchesNamesExtensionsAndWildcards(string query, string name, bool expected) =>
        Assert.Equal(expected, FileSearch.Matcher(query)!(name));

    [Fact]
    public void EmptyQueryHasNoMatcher()
    {
        Assert.Null(FileSearch.Matcher(""));
        Assert.Null(FileSearch.Matcher("   "));
        Assert.Throws<ArgumentException>(() => FileSearch.Search(_dir, " "));
    }

    [Fact]
    public void FindsFilesInSubfoldersWithTheirRelativeFolder()
    {
        Touch("top.png");
        Touch(@"docs\guide.md");
        Touch(@"docs\img\shot.png");
        Touch(@"docs\notes.txt");
        var r = FileSearch.Search(_dir, ".png");
        Assert.Equal(new[] { ("top.png", ""), ("shot.png", @"docs\img") }, r.Hits.Select(h => (h.Name, h.Folder)));
        Assert.False(r.More);
        Assert.False(r.TimedOut);
        Assert.Equal(1, r.Hits[0].Size);
        Assert.Equal(new[] { "guide.md" }, FileSearch.Search(_dir, "GUIDE").Hits.Select(h => h.Name));
    }

    [Fact]
    public void SkipsHeavyHiddenAndSystemFolders()
    {
        Touch(@"src\keep.png");
        foreach (var skip in new[] { ".git", "node_modules", "bin", "obj", @"src\node_modules" }) Touch(Path.Combine(skip, "x.png"));
        Touch(@"hidden\x.png");
        File.SetAttributes(Path.Combine(_dir, "hidden"), FileAttributes.Directory | FileAttributes.Hidden);
        Touch(@"sys\x.png");
        File.SetAttributes(Path.Combine(_dir, "sys"), FileAttributes.Directory | FileAttributes.System);
        Assert.Equal(new[] { "src" }, FileSearch.Search(_dir, "*.png").Hits.Select(h => h.Folder));
    }

    [Fact]
    public void StopsAtTheCapWithMoreFlag()
    {
        for (int i = 0; i < 7; i++) Touch($"f{i}.txt");
        var r = FileSearch.Search(_dir, "txt", maxHits: 5, timeLimit: TimeSpan.FromSeconds(10));
        Assert.Equal(5, r.Hits.Count);
        Assert.True(r.More);
        var exact = FileSearch.Search(_dir, "txt", maxHits: 7, timeLimit: TimeSpan.FromSeconds(10));
        Assert.Equal(7, exact.Hits.Count);
        Assert.False(exact.More);
    }

    [Fact]
    public void StopsAtTheTimeLimitAndOnCancel()
    {
        Touch(@"a\x.txt");
        Assert.True(FileSearch.Search(_dir, "txt", 500, TimeSpan.Zero).TimedOut);
        Assert.Throws<OperationCanceledException>(() => FileSearch.Search(_dir, "txt", 500, TimeSpan.FromSeconds(10), new CancellationToken(true)));
        Assert.Throws<DirectoryNotFoundException>(() => FileSearch.Search(Path.Combine(_dir, "missing"), "x"));
    }
}
