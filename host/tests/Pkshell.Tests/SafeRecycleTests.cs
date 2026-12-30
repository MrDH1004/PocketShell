using Pkshell.Core.Projects;

namespace Pkshell.Tests;

/// <summary>Real Recycle Bin moves of folders made here; each one is taken out of the bin again (<see cref="TestBin"/>).</summary>
public sealed class SafeRecycleTests : IDisposable
{
    private readonly string _root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "psh-recycle-" + Guid.NewGuid().ToString("N"))).FullName;

    public void Dispose()
    {
        TestBin.Purge(_root);
        TestBin.DeleteTree(_root);
    }

    private string Make(string name, params string[] files)
    {
        var dir = Path.Combine(_root, name);
        Directory.CreateDirectory(dir);
        foreach (var f in files)
        {
            var p = Path.Combine(dir, f);
            Directory.CreateDirectory(Path.GetDirectoryName(p)!);
            File.WriteAllText(p, f);
        }
        return dir;
    }

    [Theory]
    [InlineData("plain")]
    [InlineData("한글 폴더 이름")]
    [InlineData("report_files")] // a "connected" folder of report.htm next to it
    public void GoesToTheBinInOnePieceAndComesBack(string name)
    {
        var dir = Make(name, "a.txt", @"안쪽 폴더\b.txt");
        File.WriteAllText(Path.Combine(_root, "report.htm"), "stays");
        var before = FolderIdentity.Of(dir);

        Assert.Null(SafeRecycle.Send(dir));
        Assert.False(Directory.Exists(dir));
        Assert.True(File.Exists(Path.Combine(_root, "report.htm")));

        var item = Assert.Single(TestBin.Items(_root));
        Assert.Equal(dir, item.Original, ignoreCase: true);
        TestBin.Restore(item);
        Assert.Equal(@"안쪽 폴더\b.txt", File.ReadAllText(Path.Combine(dir, @"안쪽 폴더\b.txt")));
        Assert.Equal(before, FolderIdentity.Of(dir)); // the same directory, so the record still fits
    }

    [Fact]
    public void AFileInUseLeavesTheFolderComplete()
    {
        var dir = Make("busy", "a.txt", @"sub\open.txt", "z.txt");
        using (new FileStream(Path.Combine(dir, @"sub\open.txt"), FileMode.Open, FileAccess.Read, FileShare.Read))
        {
            Assert.NotNull(SafeRecycle.Send(dir));
            Assert.Equal(3, Directory.GetFiles(dir, "*", SearchOption.AllDirectories).Length);
        }
        Assert.Empty(TestBin.Items(_root));
        Assert.Single(Directory.GetDirectories(_root)); // renamed back
    }

    [Fact]
    public void LongPathsInsideSurviveAndAJunctionTargetIsLeftAlone()
    {
        var dir = Make("deep", "a.txt");
        var deep = dir;
        while (deep.Length < 320) deep = Path.Combine(deep, "긴이름-" + new string('x', 40));
        Directory.CreateDirectory(deep);
        File.WriteAllText(Path.Combine(deep, "end.txt"), "end");
        var target = Make("target", "keep.txt");
        TestBin.Junction(Path.Combine(dir, "link"), target);

        Assert.Null(SafeRecycle.Send(dir));
        Assert.True(File.Exists(Path.Combine(target, "keep.txt")));
        TestBin.Restore(Assert.Single(TestBin.Items(_root)));
        Assert.Equal("end", File.ReadAllText(Path.Combine(deep, "end.txt")));
        Directory.Delete(Path.Combine(dir, "link")); // the junction only
    }

    [Fact]
    public void TheLastCheckStopsIt()
    {
        var dir = Make("stop", "a.txt");
        Assert.Equal("no", SafeRecycle.Send(dir, () => "no"));
        Assert.True(File.Exists(Path.Combine(dir, "a.txt")));
        Assert.Empty(TestBin.Items(_root));
    }

    [Fact]
    public void WhatTheBinCannotTakeIsRefused()
    {
        var ok = new SafeRecycle.BinSettings(false, 1000);
        Assert.Null(SafeRecycle.WhyNot(@"C:\a\b", 1000, DriveType.Fixed, ok));
        Assert.Contains("보다 큽니다", SafeRecycle.WhyNot(@"C:\a\b", 1001, DriveType.Fixed, ok));
        Assert.Contains("네트워크", SafeRecycle.WhyNot(@"Z:\a\b", 1, DriveType.Network, ok));
        Assert.Contains("네트워크", SafeRecycle.WhyNot(@"\\server\share\b", 1, DriveType.Unknown, ok));
        Assert.NotNull(SafeRecycle.WhyNot(@"F:\b", 1, DriveType.Removable, ok));
        Assert.Contains("쓰지 않도록", SafeRecycle.WhyNot(@"C:\a\b", 1, DriveType.Fixed, new SafeRecycle.BinSettings(true, null)));
        Assert.Contains("너무 길어", SafeRecycle.WhyNot(@"C:\" + new string('a', 270), 1, DriveType.Fixed, ok));
        Assert.Null(SafeRecycle.WhyNot(_root, 1)); // this PC's own drive and settings
    }
}
