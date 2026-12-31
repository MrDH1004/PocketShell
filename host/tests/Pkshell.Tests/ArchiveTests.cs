using System.Formats.Tar;
using System.IO.Compression;
using System.Text;
using Pkshell.Core.Auth;
using Pkshell.Core.Files;
using Pkshell.Core.Files.Archives;

namespace Pkshell.Tests;

public class ArchiveTests : IDisposable
{
    private readonly string _root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-archive-" + Guid.NewGuid().ToString("N"))).FullName;
    private readonly string _home;
    private readonly ArchiveJobs _jobs;

    public ArchiveTests()
    {
        _home = Dir("home");
        _jobs = new ArchiveJobs(_home);
    }

    public void Dispose()
    {
        _jobs.Dispose();
        try { Directory.Delete(_root, recursive: true); } catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }

    // 7z files made elsewhere: names tar.exe would keep as they are, and py7zr's encryption and emoji names.
    private const string Up7z = "N3q8ryccAANEZK2QCwAAAAAAAABSAAAAAAAAADTrZx8APUH7////4AAAAAEEBgABCQsABwsBAAEjAwEBBV0AAIAADAEACAoBr3fSYgAABQERFQAuAC4ALwB1AHAALgB0AHgAdAAAABQKAQAAgD7V3rGdARUGAQAggKSBAAA=", Abs7z = "N3q8ryccAAOXAhy/CwAAAAAAAABQAAAAAAAAABw2dDYAPUH7////4AAAAAEEBgABCQsABwsBAAEjAwEBBV0AAIAADAEACAoBr3fSYgAABQEREwAvAGEAYgBzAC4AdAB4AHQAAAAUCgEAAIA+1d6xnQEVBgEAIICkgQAA", Drive7z = "N3q8ryccAAM53HKmCwAAAAAAAABQAAAAAAAAAGX8pkMAPUH7////4AAAAAEEBgABCQsABwsBAAEjAwEBBV0AAIAADAEACAoBr3fSYgAABQEREwBDADoALwB4AC4AdAB4AHQAAAAUCgEAAIA+1d6xnQEVBgEAIICkgQAA", Stream7z = "N3q8ryccAANBI8FMCwAAAAAAAABOAAAAAAAAADgk2MUAPUH7////4AAAAAEEBgABCQsABwsBAAEjAwEBBV0AAIAADAEACAoBr3fSYgAABQEREQBhAC4AdAB4AHQAOgBzAAAAFAoBAACAPtXesZ0BFQYBACCApIEAAA==", Device7z = "N3q8ryccAAMV1xk1CwAAAAAAAABSAAAAAAAAANoe5PAAPUH7////4AAAAAEEBgABCQsABwsBAAEjAwEBBV0AAIAADAEACAoBr3fSYgAABQERFQBkAC8ATgBVAEwALgB0AHgAdAAAABQKAQAAgD7V3rGdARUGAQAggKSBAAA=", Link7z = "N3q8ryccAAPBOPHrDwAAAAAAAABEAAAAAAAAAEb5crkAF2C6EI5xC9Y///eCkAABBAYAAQkPAAcLAQABIwMBAQVdAACAAAwHAAgKAW+29sEAAAUBEQcAbABuAAAAFAoBAACAPtXesZ0BFQYBACCApKEAAA==";
    private const string Encrypted7z = "N3q8ryccAARFmI7BeQAAAAAAAAAUAAAAAAAAAIHWvcqY+ysFvOTzD6/GF6dTdBAbAQBkAQQGAAEJEAoB/dJ3pAAHCwEAAiQG8QcBElMPxJHJSt7Jp1KnzMtH7j9KCSEhARgBAAwJBQAICgGGphA2AAAFARENAACsLgB0AHgAdAAAABQKAQBwqJTm3JjdARUGAQAggICBAAAAFwYQAQlpAAcLAQABISEBGAxlAAA=", HiddenNames7z = "N3q8ryccAASodAiygAAAAAAAAAAoAAAAAAAAAPIJobs3W70CuBOR358Gzn+KxOWPFXpDHGyglHsAbDon+YndNkO2aA9wbvTD3yOszkp+e31jkT8Hcuh5xU0DSmliDZjM2409/8tXXvM1gf6n7aQt9S0rh2u62FmRjNSwT1aVv1JEdNVl2vAOW4WulOvS83k/L8FHWXTUgTVs8tfIhF42VBcGEAEJcAAHCwEAASQG8QcBElMPFmr/1OhWE5VuzNbne3EwAgxlAAA=", Emoji7z = "N3q8ryccAAR0FGPudAAAAAAAAAAUAAAAAAAAAK36Tf8BAAV4aGVsbG8A4AByAGJdAACBMweuD85vVl756sDh8hK5fKk3GmoNiA19ZZACPfAFvbuoWaZ3pLzZ3jJ+TLDLwA5mf0lU1KE++GZBIw3ifcVMz50+ZrSVqhxERUDg/Qj5V22wz0MCPmssEt1K1e3m4AAAABcGCgEJagAHCwEAASEhARgMcwAA";

    private string Dir(string rel) => Directory.CreateDirectory(Path.Combine(_root, rel)).FullName;

    private string FileAt(string rel, string text = "x")
    {
        var p = Path.Combine(_root, rel);
        Directory.CreateDirectory(Path.GetDirectoryName(p)!);
        File.WriteAllText(p, text);
        return p;
    }

    private string Bytes(string rel, byte[] data)
    {
        var p = Path.Combine(_root, rel);
        File.WriteAllBytes(p, data);
        return p;
    }

    private static ArchiveJob Wait(ArchiveJob job)
    {
        Assert.True(SpinWait.SpinUntil(() => job.IsOver, TimeSpan.FromSeconds(60)), "job did not end");
        return job;
    }

    private ArchiveJob Pack(string format, string name, string dir, params string[] sources) => Wait(_jobs.Compress(sources, dir, name, format, null));
    private ArchiveJob Unpack(string archive, string dir, ArchiveConflict? conflict = null) => Wait(_jobs.Extract(archive, dir, conflict, null));

    /// <summary>Failed, with the reason, and nothing is left: no result, no staging folder, an empty ledger.</summary>
    private void Refused(ArchiveJob job, string dir, string code)
    {
        Assert.Equal((ArchiveJob.Failed, code), (job.State, job.Code));
        Assert.False(string.IsNullOrWhiteSpace(job.Error));
        Assert.Empty(Directory.GetFileSystemEntries(dir));
        Assert.Equal("", File.ReadAllText(Path.Combine(_home, "archive-staging.txt")).Trim());
    }

    private static Dictionary<string, string> Tree(string dir) => Directory.GetFiles(dir, "*", SearchOption.AllDirectories)
        .ToDictionary(f => Path.GetRelativePath(dir, f).Replace('\\', '/'), File.ReadAllText);

    private string Zip(string rel, params (string Name, string Text)[] entries)
    {
        var p = Path.Combine(_root, rel);
        using var zip = ZipFile.Open(p, ZipArchiveMode.Create);
        foreach (var (name, text) in entries)
        {
            var e = zip.CreateEntry(name);
            if (name.EndsWith('/')) continue;
            using var w = new StreamWriter(e.Open());
            w.Write(text);
        }
        return p;
    }

    /// <summary>A stored ZIP entry written by hand: raw name bytes, flags, sizes and checksum as given.</summary>
    private static byte[] RawZip(byte[] name, byte[] data, ushort flags = 0, uint? crc = null, uint? size = null, uint attributes = 0)
    {
        var c = new Crc32();
        c.Add(data);
        var sum = crc ?? c.Value;
        var real = size ?? (uint)data.Length;
        var ms = new MemoryStream();
        var w = new BinaryWriter(ms);
        w.Write(0x04034b50); w.Write((ushort)20); w.Write(flags); w.Write((ushort)0); w.Write(0x58210000);
        w.Write(sum); w.Write((uint)data.Length); w.Write(real); w.Write((ushort)name.Length); w.Write((ushort)0); w.Write(name); w.Write(data);
        var dir = (uint)ms.Position;
        w.Write(0x02014b50); w.Write((ushort)0x0314); w.Write((ushort)20); w.Write(flags); w.Write((ushort)0); w.Write(0x58210000);
        w.Write(sum); w.Write((uint)data.Length); w.Write(real); w.Write((ushort)name.Length); w.Write((ushort)0); w.Write((ushort)0);
        w.Write((ushort)0); w.Write((ushort)0); w.Write(attributes); w.Write(0u); w.Write(name);
        var dirSize = (uint)ms.Position - dir;
        w.Write(0x06054b50); w.Write(0u); w.Write((ushort)1); w.Write((ushort)1); w.Write(dirSize); w.Write(dir); w.Write((ushort)0);
        return ms.ToArray();
    }

    private string Tar(string rel, bool gzip, params TarEntry[] entries)
    {
        var p = Path.Combine(_root, rel);
        using Stream file = gzip ? new GZipStream(File.Create(p), CompressionLevel.Fastest) : File.Create(p);
        using var tar = new TarWriter(file, TarEntryFormat.Pax);
        foreach (var e in entries) tar.WriteEntry(e);
        return p;
    }

    private static PaxTarEntry TarFile(string name, string text) => new(TarEntryType.RegularFile, name) { DataStream = new MemoryStream(Encoding.UTF8.GetBytes(text)) };
    private static PaxTarEntry TarLink(TarEntryType type, string name, string target) => new(type, name) { LinkName = target };

    // ---- both ways

    [Fact]
    public void ThisPcMakesAndReadsEveryFormat()
    {
        var (create, extract) = ArchiveJobs.Formats();
        Assert.Equal(["zip", "7z", "tar.gz"], create);
        Assert.Equal([".zip", ".tar", ".tar.gz", ".tgz", ".7z", ".rar"], extract);
    }

    [Theory]
    [InlineData("zip")]
    [InlineData("7z")]
    [InlineData("tar.gz")]
    public void RoundTripKeepsNamesContentsAndEmptyFolders(string format)
    {
        FileAt("src/한글 폴더/문서 é.txt", "안녕");
        FileAt("src/-rf.txt", "dash");
        FileAt("src/@list.txt", "at");
        FileAt("src/빈 파일.txt", "");
        Dir("src/빈 폴더");
        var longName = "src/" + string.Join('/', Enumerable.Repeat(new string('긴', 60), 5)) + "/끝.txt";
        FileAt(longName, "long");
        var time = new DateTime(2020, 3, 4, 5, 6, 8);
        File.SetLastWriteTime(Path.Combine(_root, "src/-rf.txt"), time);
        var before = Tree(Path.Combine(_root, "src"));

        var packed = Pack(format, "묶음", Dir("out"), Path.Combine(_root, "src"));
        Assert.Equal((ArchiveJob.Done, null), (packed.State, packed.Error));
        Assert.Equal(Path.Combine(_root, "out", "묶음." + format), packed.Result);
        Assert.Equal(before.Count, packed.Items);
        Assert.Equal(packed.Total, packed.Bytes);
        Assert.Empty(packed.Notes.ToList());
        Assert.Equal(before, Tree(Path.Combine(_root, "src")));

        var listing = ArchiveSource.List(packed.Result!, TimeSpan.FromSeconds(20), default);
        Assert.Equal((before.Count, false, null), (listing.Files, listing.Partial, listing.Problem));
        Assert.Contains(listing.Entries, e => e.Name == "src/한글 폴더/문서 e.txt" || e.Name == "src/한글 폴더/문서 é.txt");
        Assert.Contains(listing.Entries, e => e is { Name: "src/빈 폴더", Dir: true });

        var back = Unpack(packed.Result!, Dir("back"));
        Assert.Equal((ArchiveJob.Done, null), (back.State, back.Error));
        Assert.Equal(Path.Combine(_root, "back", "src"), back.Result); // the single top folder, not 묶음\src
        Assert.Equal(before, Tree(back.Result!));
        Assert.True(Directory.Exists(Path.Combine(back.Result!, "빈 폴더")));
        Assert.Equal(time, File.GetLastWriteTime(Path.Combine(back.Result!, "-rf.txt")), TimeSpan.FromSeconds(2));
        Assert.Single(Directory.GetFileSystemEntries(Path.Combine(_root, "back")));
        Assert.Single(Directory.GetFileSystemEntries(Path.Combine(_root, "out")));
    }

    [Theory]
    [InlineData("zip")]
    [InlineData("7z")]
    [InlineData("tar.gz")]
    public void AnExistingArchiveIsKept(string format)
    {
        var a = FileAt("a.txt");
        var old = FileAt("out/a." + format, "old");
        var job = Pack(format, "a." + format, Dir("out"), a);
        Assert.Equal($"a (2).{format}", Path.GetFileName(job.Result));
        Assert.Equal("old", File.ReadAllText(old));
    }

    [Fact]
    public void SeveralFilesGoIntoAFolderNamedAfterTheArchive()
    {
        var zip = Zip("v1.2 자료.zip", ("a.txt", "1"), ("b/c.txt", "2"));
        var dest = Dir("dest");
        Assert.Equal("v1.2 자료", Path.GetFileName(Unpack(zip, dest).Result));
        var second = Unpack(zip, dest);
        Assert.Equal("v1.2 자료 (2)", Path.GetFileName(second.Result));
        Assert.Equal(new Dictionary<string, string> { ["a.txt"] = "1", ["b/c.txt"] = "2" }, Tree(second.Result!));
    }

    [Theory]
    [InlineData(ArchiveConflict.Skip, "old", 1)]
    [InlineData(ArchiveConflict.Rename, "old", 2)]
    [InlineData(ArchiveConflict.Overwrite, "new", 2)]
    public void IntoAnExistingFolderFollowsTheChoice(ArchiveConflict conflict, string kept, int items)
    {
        var zip = Zip("z.zip", ("sub/a.txt", "new"), ("sub/b.txt", "b"));
        var dest = Dir("dest");
        FileAt("dest/sub/a.txt", "old");
        FileAt("dest/mine.txt", "mine");
        var job = Unpack(zip, dest, conflict);
        Assert.Equal((ArchiveJob.Done, dest, items), (job.State, job.Result, job.Items));
        var tree = Tree(dest);
        Assert.Equal((kept, "b", "mine"), (tree["sub/a.txt"], tree["sub/b.txt"], tree["mine.txt"]));
        if (conflict == ArchiveConflict.Rename) Assert.Equal("new", tree["sub/a (2).txt"]);
        if (conflict == ArchiveConflict.Skip) Assert.Equal("건너뜀: sub\\a.txt", job.Notes.ToList().Single());
    }

    [Fact]
    public void ALinkInTheChosenFolderIsNotWrittenThrough()
    {
        var outside = Dir("outside");
        var dest = Dir("dest");
        Junction(Path.Combine(dest, "sub"), outside);
        var job = Unpack(Zip("z.zip", ("sub/a.txt", "new"), ("b.txt", "b")), dest, ArchiveConflict.Overwrite);
        Assert.Equal((ArchiveJob.Done, 1), (job.State, job.Items));
        Assert.Contains("링크 폴더", job.Notes.ToList().Single());
        Assert.Empty(Directory.GetFileSystemEntries(outside));
    }

    private static void Junction(string link, string target)
    {
        using var p = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("cmd.exe", $"/c mklink /J \"{link}\" \"{target}\"") { CreateNoWindow = true, RedirectStandardOutput = true })!;
        p.WaitForExit();
        Assert.Equal(0, p.ExitCode);
    }

    // ---- names that would leave the folder

    [Theory]
    [InlineData("../up.txt")]
    [InlineData("a/../../up.txt")]
    [InlineData("a\\..\\..\\up.txt")]
    [InlineData("a/.. /up.txt")]
    [InlineData("a/.../up.txt")]
    [InlineData("/abs.txt")]
    [InlineData("\\abs.txt")]
    [InlineData("C:/x.txt")]
    [InlineData("C:x.txt")]
    [InlineData("\\\\server\\share\\x.txt")]
    [InlineData("//server/share/x.txt")]
    [InlineData("\\\\?\\C:\\x.txt")]
    [InlineData("a.txt:stream")]
    [InlineData("NUL")]
    [InlineData("d/con.txt")]
    [InlineData("COM1 .log")]
    [InlineData("lpt¹")]
    public void UnsafeNamesRefuseTheWholeArchive(string name)
    {
        var dest = Dir("dest");
        var zip = Zip("evil.zip", ("ok.txt", "ok"), (name, "evil"));
        Assert.NotNull(ArchiveSource.List(zip, TimeSpan.FromSeconds(5), default).Problem);
        Refused(Unpack(zip, dest), dest, ArchiveException.Unsafe);
        Refused(Unpack(zip, dest, ArchiveConflict.Overwrite), dest, ArchiveException.Unsafe);
        Refused(Unpack(Tar("evil.tar.gz", true, TarFile("ok.txt", "ok"), TarFile(name, "evil")), dest), dest, ArchiveException.Unsafe);
    }

    [Theory]
    [InlineData(Up7z)]
    [InlineData(Abs7z)]
    [InlineData(Drive7z)]
    [InlineData(Stream7z)]
    [InlineData(Device7z)]
    [InlineData(Link7z)]
    public void UnsafeNamesIn7zToo(string base64)
    {
        var dest = Dir("dest");
        Refused(Unpack(Bytes("evil.7z", Convert.FromBase64String(base64)), dest), dest, ArchiveException.Unsafe);
    }

    [Theory]
    [InlineData(TarEntryType.SymbolicLink, "a/ln", "../../out")]
    [InlineData(TarEntryType.SymbolicLink, "ln", "/etc/passwd")]
    [InlineData(TarEntryType.SymbolicLink, "ln", "C:\\Windows")]
    [InlineData(TarEntryType.HardLink, "ln", "../out")]
    [InlineData(TarEntryType.HardLink, "ln", "C:\\Windows\\win.ini")]
    public void LinksToTheOutsideRefuseTheArchive(TarEntryType type, string name, string target)
    {
        var dest = Dir("dest");
        Refused(Unpack(Tar("l.tar", false, TarFile("a.txt", "a"), TarLink(type, name, target)), dest), dest, ArchiveException.Unsafe);
    }

    [Fact]
    public void LinksInsideAreLeftOutOrCopied()
    {
        var tar = Tar("l.tar", false, TarFile("d/a.txt", "a"), TarLink(TarEntryType.SymbolicLink, "d/s", "../d/a.txt"), TarLink(TarEntryType.HardLink, "h.txt", "d/a.txt"));
        var job = Unpack(tar, Dir("dest"));
        Assert.Equal(new Dictionary<string, string> { ["d/a.txt"] = "a", ["h.txt"] = "a" }, Tree(job.Result!));
        Assert.Equal("링크 제외: d/s", job.Notes.ToList().Single());
    }

    [Fact]
    public void AZipLinkToTheOutsideRefusesTheArchive()
    {
        var dest = Dir("dest");
        Refused(Unpack(Bytes("l.zip", RawZip("ln"u8.ToArray(), "../../out"u8.ToArray(), attributes: 0xA1FF0000)), dest), dest, ArchiveException.Unsafe);
    }

    [Fact]
    public void VeryDeepFoldersAreRefused()
    {
        var dest = Dir("dest");
        Refused(Unpack(Zip("deep.zip", (string.Concat(Enumerable.Repeat("a/", 1500)) + "x", "x")), dest), dest, ArchiveException.Unsafe);
    }

    [Fact]
    public void NamesThatOnlyDifferInCaseOrAreTakenTwiceBothStay()
    {
        var job = Unpack(Zip("c.zip", ("A.txt", "1"), ("a.txt", "2"), ("A.txt", "3"), ("q?.txt", "4"), ("dot.", "5")), Dir("dest"));
        Assert.Equal(new Dictionary<string, string> { ["A.txt"] = "1", ["a (2).txt"] = "2", ["A (3).txt"] = "3", ["q_.txt"] = "4", ["dot_"] = "5" }, Tree(job.Result!));
        Assert.Equal(4, job.Notes.Count);
    }

    // ---- damaged, encrypted, too big

    [Fact]
    public void KoreanZipNamesWithoutTheUtf8Flag()
    {
        var cp949 = CodePagesEncodingProvider.Instance.GetEncoding(949)!;
        foreach (var (file, raw, flags) in new[] { ("a.zip", cp949.GetBytes("한글 문서.txt"), 0), ("b.zip", Encoding.UTF8.GetBytes("한글 문서.txt"), 0), ("c.zip", Encoding.UTF8.GetBytes("한글 문서.txt"), 0x800) })
        {
            var zip = Bytes(file, RawZip(raw, "x"u8.ToArray(), (ushort)flags));
            Assert.Equal("한글 문서.txt", ArchiveSource.List(zip, TimeSpan.FromSeconds(5), default).Entries.Single().Name);
            Assert.True(File.Exists(Path.Combine(Unpack(zip, Dir("dest")).Result!, "한글 문서.txt")));
        }
    }

    [Fact]
    public void EncryptedArchivesSaySo()
    {
        var dest = Dir("dest");
        Refused(Unpack(Bytes("e.zip", RawZip("a.txt"u8.ToArray(), new byte[20], flags: 1)), dest), dest, ArchiveException.Encrypted);
        Refused(Unpack(Bytes("e.7z", Convert.FromBase64String(Encrypted7z)), dest), dest, ArchiveException.Encrypted);
        Refused(Unpack(Bytes("h.7z", Convert.FromBase64String(HiddenNames7z)), dest), dest, ArchiveException.Encrypted);
        Assert.Equal(ArchiveException.Encrypted, Assert.Throws<ArchiveException>(() => ArchiveSource.List(Path.Combine(_root, "h.7z"), TimeSpan.FromSeconds(5), default)).Code);
    }

    [Fact]
    public void A7zNameTheWindowsToolCannotTakeSaysSo()
    {
        var dest = Dir("dest");
        var file = Bytes("emoji.7z", Convert.FromBase64String(Emoji7z));
        Refused(Unpack(file, dest), dest, ArchiveException.Unsupported);
        Assert.NotNull(ArchiveSource.List(file, TimeSpan.FromSeconds(5), default).Problem);
        var a = FileAt("😀.txt");
        var job = Pack("7z", "a", dest, a);
        Refused(job, dest, ArchiveException.Unsupported);
        Assert.Contains("ZIP", job.Error);
        Assert.Equal(ArchiveJob.Done, Pack("zip", "a", dest, a).State);
    }

    [Fact]
    public void AnArchiveWithAnEmojiOrLongPathStillOpens()
    {
        var made = Pack("7z", "a", Dir("m"), FileAt("a.txt", "in"));
        foreach (var dir in new[] { Dir("😀"), Dir(string.Join('/', Enumerable.Repeat(new string('d', 80), 4))) })
        {
            var moved = Path.Combine(dir, "a.7z");
            File.Copy(made.Result!, moved);
            Assert.Equal(1, ArchiveSource.List(moved, TimeSpan.FromSeconds(5), default).Files);
            var job = Unpack(moved, dir);
            Assert.Equal((ArchiveJob.Done, null), (job.State, job.Error));
            Assert.Equal("in", File.ReadAllText(Path.Combine(job.Result!, "a.txt")));
            Assert.Equal(ArchiveJob.Done, Pack("7z", "b", dir, moved).State);
        }
    }

    [Fact]
    public void AWrongChecksumLeavesNothing()
    {
        var dest = Dir("dest");
        Refused(Unpack(Bytes("c.zip", RawZip("a.txt"u8.ToArray(), "hello"u8.ToArray(), crc: 1)), dest), dest, ArchiveException.Damaged);
    }

    [Theory]
    [InlineData("zip")]
    [InlineData("7z")]
    [InlineData("tar.gz")]
    public void ACutOrChangedArchiveLeavesNothing(string format)
    {
        var random = new byte[300_000];
        new Random(1).NextBytes(random);
        for (var i = 0; i < 4; i++) Bytes(Path.Combine(Dir("src"), $"r{i}.bin"), random);
        var good = File.ReadAllBytes(Pack(format, "g", Dir("out"), Path.Combine(_root, "src")).Result!);
        var dest = Dir("dest");
        foreach (var keep in new[] { 0.3, 0.7, 0.999 })
        {
            var cut = Bytes("cut." + format, good[..(int)(good.Length * keep)]);
            Refused(Unpack(cut, dest), dest, ArchiveException.Damaged);
        }
        var changed = (byte[])good.Clone();
        for (var i = 0; i < 50; i++) changed[changed.Length / 2 + i] ^= 0x55;
        Refused(Unpack(Bytes("changed." + format, changed), dest), dest, ArchiveException.Damaged);
    }

    [Fact]
    public void ATarCutBetweenTwoEntriesSaysSo()
    {
        var whole = File.ReadAllBytes(Tar("w.tar", false, TarFile("a.txt", "a"), TarFile("b.txt", "b")));
        Assert.Equal(0, Unpack(Path.Combine(_root, "w.tar"), Dir("d1")).Notes.Count);
        var job = Unpack(Bytes("c.tar", whole[..((whole.Length - 1024) / 2)]), Dir("d2"));
        Assert.Equal((ArchiveJob.Done, null), (job.State, job.Error));
        Assert.Equal(["a.txt"], Tree(job.Result!).Keys);
        Assert.Contains("잘린", job.Notes.ToList().Single());
        var gz = Path.Combine(_root, "c.tar.gz");
        using (var g = new GZipStream(File.Create(gz), CompressionLevel.Fastest)) g.Write(whole, 0, (whole.Length - 1024) / 2);
        var dest = Dir("d3");
        Refused(Unpack(gz, dest), dest, ArchiveException.Damaged);
    }

    [Fact]
    public void AHugeNameRecordIsNotReadIntoMemory()
    {
        // A pax header that says 1.5 GB, followed by zeros: tiny as TAR.GZ.
        var head = new byte[512];
        Encoding.ASCII.GetBytes("x").CopyTo(head, 0);
        Encoding.ASCII.GetBytes("0000644\0" + "0000000\0" + "0000000\0" + "13140000000\0" + "00000000000\0").CopyTo(head, 100);
        head[156] = (byte)'x';
        Encoding.ASCII.GetBytes("ustar\0" + "00").CopyTo(head, 257);
        for (var i = 148; i < 156; i++) head[i] = (byte)' ';
        Encoding.ASCII.GetBytes(Convert.ToString(head.Sum(b => b), 8).PadLeft(6, '0') + "\0 ").CopyTo(head, 148);
        var gz = Path.Combine(_root, "x.tar.gz");
        using (var g = new GZipStream(File.Create(gz), CompressionLevel.Fastest))
        {
            g.Write(head);
            g.Write(new byte[8 << 20]);
        }
        var dest = Dir("dest");
        var job = Unpack(gz, dest);
        Refused(job, dest, ArchiveException.Damaged);
        Assert.Contains("name record", job.Error);
    }

    [Fact]
    public void RarStoredByHand()
    {
        // "폴더/한글.txt" and the self-test's sample: this PC has no program that makes RAR.
        var job = Unpack(Bytes("r.rar", Convert.FromBase64String("UmFyIRoHAQDFGjMyAwEAACbNywgeAgIGBAYganhpggAAEe2PtOuNlC/tlZzquIAudHh07JWI64WVGbI6NQMFAAA=")), Dir("dest"));
        Assert.Equal((ArchiveJob.Done, null), (job.State, job.Error));
        Assert.Equal(new Dictionary<string, string> { ["한글.txt"] = "안녕" }, Tree(job.Result!));
        var dest = Dir("evil");
        Refused(Unpack(Bytes("e.rar", Convert.FromBase64String("UmFyIRoHAQDFGjMyAwEAAINDs5YSAgIBBAEgQ7636AAABWEudHh0YX2bMTkYAgIBBAEgr3fSYgAACy4uL2V2aWwudHh0ehmyOjUDBQAA")), dest), dest, ArchiveException.Unsafe);
    }

    [Fact]
    public void WhatIsNotAnArchiveIsRefused()
    {
        var dest = Dir("dest");
        Refused(Unpack(FileAt("t.zip", "just text"), dest), dest, ArchiveException.Unsupported);
        Refused(Unpack(FileAt("e.7z", ""), dest), dest, ArchiveException.Unsupported);
        // mtree: a text format libarchive reads whose "contents" are other files of the PC.
        var secret = FileAt("secret.txt", "secret").Replace('\\', '/');
        Refused(Unpack(FileAt("m.7z", $"#mtree\n./a.txt type=file size=6 contents={secret}\n"), dest), dest, ArchiveException.Unsupported);
        Refused(Unpack(FileAt("m.tar", $"#mtree\n./a.txt type=file size=6 contents={secret}\n" + new string('#', 600)), dest), dest, ArchiveException.Unsupported);
    }

    [Fact]
    public void AnArchiveLargerThanTheDriveIsRefusedBeforeWriting()
    {
        var dest = Dir("dest");
        // 5 bytes that claim to be 4 GB, many times over.
        var entry = RawZip("a.bin"u8.ToArray(), "hello"u8.ToArray(), size: uint.MaxValue - 1);
        Refused(Unpack(Bytes("b.zip", entry), dest), dest, ArchiveException.Damaged); // fits, but the size is a lie
        var space = new SpaceGuard(dest, _ => (Free: 9L << 29, Total: 100L << 30));
        Assert.Equal(ArchiveException.Space, Assert.Throws<ArchiveException>(() => space.Need(uint.MaxValue)).Code);
        space.Need(3L << 30);
    }

    [Fact]
    public void WritingStopsWhenTheDriveFillsUp()
    {
        long free = 2L << 30;
        var space = new SpaceGuard(_root, _ => (free, 100L << 30));
        space.Wrote(40 << 20);
        free = 1L << 29; // below the 1 GB that stays free
        space.Wrote(1 << 20);
        Assert.Equal(ArchiveException.Space, Assert.Throws<ArchiveException>(() => space.Wrote(40 << 20)).Code);
        // A small stick keeps a twentieth free, not 1 GB.
        new SpaceGuard(_root, _ => (100L << 20, 1L << 30)).Need(40 << 20);
    }

    // ---- compressing

    [Theory]
    [InlineData("zip")]
    [InlineData("7z")]
    public void LockedFilesAndLinksAreNamedInTheResult(string format)
    {
        FileAt("src/a.txt", "a");
        var locked = FileAt("src/locked.txt");
        var shared = FileAt("src/shared.txt", "s");
        FileAt("outside/o.txt");
        Junction(Path.Combine(_root, "src", "link"), Path.Combine(_root, "outside"));
        using var hold = new FileStream(locked, FileMode.Open, FileAccess.ReadWrite, FileShare.None);
        using var other = new FileStream(shared, FileMode.Open, FileAccess.ReadWrite, FileShare.Read);
        var job = Pack(format, "s", Dir("out"), Path.Combine(_root, "src"));
        Assert.Equal((ArchiveJob.Done, 2, 2), (job.State, job.Items, job.Notes.Count));
        Assert.Contains(job.Notes.ToList(), n => n.StartsWith("빠짐: src/locked.txt"));
        Assert.Contains("링크 제외: src/link", job.Notes.ToList());
        Assert.Equal(["src/a.txt", "src/shared.txt"], ArchiveSource.List(job.Result!, TimeSpan.FromSeconds(5), default).Entries.Select(e => e.Name));
    }

    [Fact]
    public void OnlyLockedFilesMeansFailure()
    {
        var locked = FileAt("l.txt");
        using var hold = new FileStream(locked, FileMode.Open, FileAccess.ReadWrite, FileShare.None);
        var dest = Dir("dest");
        Refused(Pack("zip", "l", dest, locked), dest, ArchiveException.Failed);
    }

    [Fact]
    public void AnArchiveMadeInsideItsOwnFolderDoesNotHoldItself()
    {
        FileAt("src/a.txt");
        var src = Path.Combine(_root, "src");
        Dir("src/.psh-" + new string('a', 32) + ".part"); // another job's
        var job = Pack("zip", "self", src, src);
        Assert.Equal(["src/a.txt"], ArchiveSource.List(job.Result!, TimeSpan.FromSeconds(5), default).Entries.Select(e => e.Name));
    }

    [Fact]
    public void SameNamesFromDifferentFoldersBothGoIn()
    {
        var job = Pack("zip", "two", Dir("out"), FileAt("x/a.txt", "1"), FileAt("y/a.txt", "2"));
        Assert.Equal(["a.txt", "a (2).txt"], ArchiveSource.List(job.Result!, TimeSpan.FromSeconds(5), default).Entries.Select(e => e.Name));
    }

    // ---- jobs

    [Theory]
    [InlineData("zip")]
    [InlineData("7z")]
    public void CancelRemovesTheHalfWrittenArchive(string format)
    {
        var big = Path.Combine(_root, "big.bin");
        using (var f = File.Create(big))
        {
            var block = new byte[1 << 20];
            var r = new Random(2);
            for (var i = 0; i < 300; i++) { r.NextBytes(block); f.Write(block); }
        }
        var dest = Dir("dest");
        var job = _jobs.Compress([big], dest, "big", format, "phone");
        Assert.True(SpinWait.SpinUntil(() => job.Bytes > 10 << 20, TimeSpan.FromSeconds(30)));
        Assert.Single(Directory.GetDirectories(dest));
        Assert.False(_jobs.Remove(job.Id, "another phone"));
        Assert.True(_jobs.Remove(job.Id, "phone"));
        Assert.Equal((ArchiveJob.Cancelled, null), (Wait(job).State, job.Result));
        Assert.Empty(Directory.GetFileSystemEntries(dest));
        Assert.True(File.Exists(big));
        Assert.Single(_jobs.List("phone"));
        Assert.True(_jobs.Remove(job.Id, "phone")); // shown: forgotten
        Assert.Empty(_jobs.List("phone"));
    }

    [Fact]
    public void TwoJobsRunAndTheOthersWait()
    {
        using var go = new ManualResetEventSlim();
        var jobs = Enumerable.Range(0, 4).Select(i => _jobs.Start("test", "j" + i, _root, null, j => go.Wait(j.Token))).ToList();
        Assert.True(SpinWait.SpinUntil(() => jobs.Count(j => j.State == ArchiveJob.Running) == 2, 5000));
        Thread.Sleep(100);
        Assert.Equal(2, jobs.Count(j => j.State == ArchiveJob.Queued));
        jobs.First(j => j.State == ArchiveJob.Queued).Cancel();
        Assert.True(SpinWait.SpinUntil(() => _jobs.Active == 3, 5000));
        go.Set();
        Assert.True(SpinWait.SpinUntil(() => _jobs.Active == 0, 5000));
    }

    [Fact]
    public void StoppingTheHostCleansUpAndTheNextStartRemovesLeftovers()
    {
        var dest = Dir("dest");
        var job = _jobs.Start("test", "j", dest, null, j =>
        {
            using var s = new Staging(dest, j.Ledger);
            File.WriteAllText(Path.Combine(s.Path, "half"), "x");
            j.Bytes = 1;
            j.Token.WaitHandle.WaitOne();
            j.Token.ThrowIfCancellationRequested();
        });
        Assert.True(SpinWait.SpinUntil(() => job.Bytes == 1, 5000));
        _jobs.StopAll();
        Assert.Equal((ArchiveJob.Failed, ArchiveException.Interrupted), (job.State, job.Code));
        Assert.Empty(Directory.GetFileSystemEntries(dest));

        var left = new Staging(dest, Path.Combine(_home, "archive-staging.txt")).Path; // killed: never disposed
        File.WriteAllText(Path.Combine(left, "half"), "x");
        var mine = Dir("dest/mine");
        File.AppendAllText(Path.Combine(_home, "archive-staging.txt"), mine + "\n"); // not one of ours: never deleted
        new ArchiveJobs(_home).CleanLeftovers();
        Assert.Equal([mine], Directory.GetFileSystemEntries(dest));
        Assert.Equal("", File.ReadAllText(Path.Combine(_home, "archive-staging.txt")).Trim());
    }

    [Fact]
    public void AJobCutOffByARestartIsToldOnceAndAnEndNotShownIsKept()
    {
        using var go = new ManualResetEventSlim();
        var done = Pack("zip", "a", Dir("dest"), FileAt("a.txt"));
        var cut = _jobs.Start(ArchiveJob.Extract, "b.zip", _root, "phone", j => go.Wait(j.Token));
        Assert.True(SpinWait.SpinUntil(() => cut.State == ArchiveJob.Running, 5000));

        // Killed: nothing of the first host runs any more, only its files are there.
        var told = new List<ArchiveJob>();
        using (var next = new ArchiveJobs(_home, told.Add))
        {
            var job = Assert.Single(next.List("phone"));
            Assert.Equal((cut.Id, ArchiveJob.Failed, ArchiveException.Interrupted, true), (job.Id, job.State, job.Code, job.IsOver));
            Assert.Equal((done.Id, ArchiveJob.Done, done.Result), (next.List(null)[0].Id, next.List(null)[0].State, next.List(null)[0].Result));
            Assert.Equal(0, next.Active);
            next.TellInterrupted();
            Assert.Equal([cut.Id], told.Select(j => j.Id));
        }
        using var third = new ArchiveJobs(_home, told.Add);
        third.TellInterrupted();
        Assert.Single(told);
        Assert.True(third.Remove(cut.Id, "phone"));
        Assert.Empty(new ArchiveJobs(_home).List("phone"));
        go.Set();
        Wait(cut);
        _jobs.StopAll();

        File.WriteAllText(Path.Combine(_home, "archive-jobs.json"), "[{");
        Assert.Empty(new ArchiveJobs(_home).List(null)); // broken file: starts empty
    }

    [Fact]
    public void TheInternetMarkIsPassedOn()
    {
        var zip = Zip("z.zip", ("a.txt", "a"));
        File.WriteAllText(zip + ":Zone.Identifier", "[ZoneTransfer]\r\nZoneId=3\r\nHostUrl=https://example.invalid/\r\n");
        var job = Unpack(zip, Dir("dest"));
        Assert.Equal("[ZoneTransfer]\r\nZoneId=3\r\n", File.ReadAllText(Path.Combine(job.Result!, "a.txt") + ":Zone.Identifier"));
    }

    [Theory]
    [InlineData("a.zip", "a")]
    [InlineData("a.tar.gz", "a")]
    [InlineData("a.b.TGZ", "a.b")]
    [InlineData("con.zip", "_con")]
    [InlineData(".zip", "압축 해제")]
    [InlineData("끝 .7z", "끝")]
    public void FolderNames(string archive, string folder) => Assert.Equal(folder, ArchiveNames.FolderFor(archive));

    [Fact]
    public void GuestsGetNothing()
    {
        foreach (var readOnly in new[] { true, false })
            foreach (var (method, path) in new[] { ("GET", "/api/archive"), ("GET", "/api/archive/list"), ("GET", "/api/archive/jobs"), ("POST", "/api/archive/compress"), ("POST", "/api/archive/extract"), ("DELETE", "/api/archive/jobs/1") })
                Assert.False(ShareAccess.Allows(method, path, "s1", readOnly));
    }
}
