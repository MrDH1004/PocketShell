using System.Text;
using Pkshell.Core.Auth;
using Pkshell.Core.Files;
using Pkshell.Core.Util;

namespace Pkshell.Tests;

public class TextFileEditTests : IDisposable
{
    private readonly string _root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-edit-" + Guid.NewGuid().ToString("N"))).FullName;

    public void Dispose()
    {
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { }
    }

    private string FileWith(byte[] bytes, string name = "a.txt")
    {
        var p = Path.Combine(_root, name);
        File.WriteAllBytes(p, bytes);
        return p;
    }

    private static readonly byte[] Bom = [0xEF, 0xBB, 0xBF];

    [Fact]
    public void SavesWhenTheFileIsTheLoadedVersion()
    {
        var old = Encoding.UTF8.GetBytes("one\r\ntwo\r\n");
        var p = FileWith(old);
        var content = Encoding.UTF8.GetBytes("one\r\nTWO\r\n");
        var r = TextFileEdit.Write(p, content, Ids.Sha256Hex(old), force: false);
        Assert.Equal(content, File.ReadAllBytes(p));
        Assert.Equal(Ids.Sha256Hex(content), r.Sha256);
        Assert.Equal(content.Length, r.Size);
    }

    [Fact]
    public void ChangedSinceLoadIsAConflictAndTheFileStaysAsItIs()
    {
        var loaded = Encoding.UTF8.GetBytes("v1");
        var p = FileWith(Encoding.UTF8.GetBytes("v2 from the PC"));
        var ex = Assert.Throws<FileChangedException>(() => TextFileEdit.Write(p, Encoding.UTF8.GetBytes("phone"), Ids.Sha256Hex(loaded), force: false));
        Assert.Equal(Ids.Sha256Hex(Encoding.UTF8.GetBytes("v2 from the PC")), ex.CurrentSha256);
        Assert.Equal("v2 from the PC", File.ReadAllText(p));
    }

    [Fact]
    public void ForceOverwritesAfterAConflict()
    {
        var p = FileWith(Encoding.UTF8.GetBytes("v2"));
        TextFileEdit.Write(p, Encoding.UTF8.GetBytes("phone"), "0000", force: true);
        Assert.Equal("phone", File.ReadAllText(p));
    }

    [Fact]
    public void NoExpectedVersionWithoutForceIsRefused()
    {
        var p = FileWith(Encoding.UTF8.GetBytes("x"));
        Assert.Throws<ArgumentException>(() => TextFileEdit.Write(p, Encoding.UTF8.GetBytes("y"), null, force: false));
        Assert.Equal("x", File.ReadAllText(p));
    }

    [Fact]
    public void BomAndCrlfBytesAreWrittenExactly()
    {
        var old = Bom.Concat(Encoding.UTF8.GetBytes("가\r\n")).ToArray();
        var p = FileWith(old);
        var content = Bom.Concat(Encoding.UTF8.GetBytes("가나\r\n다\r\n")).ToArray();
        TextFileEdit.Write(p, content, Ids.Sha256Hex(old), force: false);
        Assert.Equal(content, File.ReadAllBytes(p));
    }

    [Fact]
    public void AtomicReplaceLeavesNoTempFileAndKeepsAttributes()
    {
        var old = Encoding.UTF8.GetBytes("x");
        var p = FileWith(old);
        File.SetAttributes(p, FileAttributes.Archive | FileAttributes.Hidden);
        TextFileEdit.Write(p, Encoding.UTF8.GetBytes("y"), Ids.Sha256Hex(old), force: false);
        Assert.Equal("y", File.ReadAllText(p));
        Assert.True(File.GetAttributes(p).HasFlag(FileAttributes.Hidden));
        Assert.Equal([p], Directory.GetFiles(_root));
    }

    [Fact]
    public void AFailedWriteLeavesTheOriginalAndNoTempFile()
    {
        var old = Encoding.UTF8.GetBytes("keep me");
        var p = FileWith(old);
        File.SetAttributes(p, FileAttributes.ReadOnly);
        try
        {
            Assert.ThrowsAny<UnauthorizedAccessException>(() => TextFileEdit.Write(p, Encoding.UTF8.GetBytes("new"), Ids.Sha256Hex(old), force: false));
            Assert.Equal("keep me", File.ReadAllText(p));
            Assert.Equal([p], Directory.GetFiles(_root));
        }
        finally { File.SetAttributes(p, FileAttributes.Normal); }
    }

    [Fact]
    public void NonUtf8ContentIsRefused()
    {
        var old = Encoding.UTF8.GetBytes("x");
        var p = FileWith(old);
        Assert.Throws<ArgumentException>(() => TextFileEdit.Write(p, [0xB0, 0xA1, 0xFF], Ids.Sha256Hex(old), force: false));
        Assert.Equal("x", File.ReadAllText(p));
    }

    [Fact]
    public void TooLargeContentOrFileIsRefused()
    {
        var old = Encoding.UTF8.GetBytes("x");
        var p = FileWith(old);
        Assert.Throws<InvalidDataException>(() => TextFileEdit.Write(p, new byte[TextFileEdit.MaxBytes + 1], Ids.Sha256Hex(old), force: false));
        var big = FileWith(new byte[TextFileEdit.MaxBytes + 1], "big.txt");
        Assert.Throws<InvalidDataException>(() => TextFileEdit.Write(big, Encoding.UTF8.GetBytes("y"), null, force: true));
        Assert.Equal(TextFileEdit.MaxBytes + 1, new FileInfo(big).Length);
    }

    [Fact]
    public void MissingFileOrAFolderIsNotCreated()
    {
        var missing = Path.Combine(_root, "nope.txt");
        Assert.Throws<FileNotFoundException>(() => TextFileEdit.Write(missing, Encoding.UTF8.GetBytes("y"), null, force: true));
        Assert.False(File.Exists(missing));
        var dir = Directory.CreateDirectory(Path.Combine(_root, "sub")).FullName;
        Assert.Throws<FileNotFoundException>(() => TextFileEdit.Write(dir, Encoding.UTF8.GetBytes("y"), null, force: true));
    }

    [Theory]
    [InlineData("relative\\a.txt")]
    [InlineData("..\\a.txt")]
    [InlineData("C:a.txt")]
    [InlineData("")]
    public void PathsThatAreNotFullyQualifiedAreRejected(string path) =>
        Assert.Null(ProjectFiles.Normalize(path)); // the PUT endpoint answers 400 for these, like the read/upload APIs

    [Fact]
    public void GuestsCannotWriteFilesOrTouchSchedules()
    {
        foreach (bool readOnly in new[] { true, false })
        {
            Assert.False(ShareAccess.Allows("PUT", "/api/files/content", "s1", readOnly));
            Assert.False(ShareAccess.Allows("GET", "/api/files/content", "s1", readOnly));
            Assert.False(ShareAccess.Allows("GET", "/api/schedules", "s1", readOnly));
            Assert.False(ShareAccess.Allows("POST", "/api/schedules", "s1", readOnly));
            Assert.False(ShareAccess.Allows("POST", "/api/schedules/abcdef012345/run", "s1", readOnly));
        }
    }
}
