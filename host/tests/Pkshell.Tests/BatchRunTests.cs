using System.Text;
using Pkshell.Core.Auth;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

/// <summary>A tapped .bat / .cmd runs in a new PowerShell session: exactly that file, whatever its path is made of (real ConPTY + PowerShell + cmd).</summary>
public sealed class BatchRunTests : IDisposable
{
    private readonly string _root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-bat-" + Guid.NewGuid().ToString("N"))).FullName;
    private readonly SessionManager _sessions;

    static BatchRunTests() => Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);

    public BatchRunTests() => _sessions = new SessionManager(Path.Combine(_root, "home"));

    public void Dispose()
    {
        _sessions.Dispose();
        for (int i = 0; ; i++)
        {
            try { Directory.Delete(_root, true); return; }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { if (i >= 20) return; Thread.Sleep(100); }
        }
    }

    private string Bat(string folder, string name, params string[] lines)
    {
        var dir = Directory.CreateDirectory(Path.Combine(_root, "work", folder)).FullName;
        var file = Path.Combine(dir, name);
        File.WriteAllText(file, string.Join("\r\n", lines) + "\r\n", Encoding.GetEncoding(949));
        return file;
    }

    private HostSession Run(string file)
    {
        var s = _sessions.RunBatch(file, 100, 30);
        return s;
    }

    private static async Task<string> Screen(HostSession s, Func<string, bool> ready)
    {
        for (int i = 0; i < 300; i++)
        {
            var text = s.ScreenText();
            if (ready(text)) return text;
            await Task.Delay(100);
        }
        return s.ScreenText();
    }

    [Theory]
    [InlineData("plain", "run.bat")]
    [InlineData("plain", "RUN.CMD")]
    [InlineData("with space", "my script.bat")]
    [InlineData("한글 폴더", "실행 파일.bat")]
    [InlineData("a & b", "x & y.bat")]
    [InlineData("a&b", "x&y.bat")]
    [InlineData("caret ^ c", "x^y.bat")]
    [InlineData("%TEMP%", "%USERNAME% 100%.bat")]
    [InlineData("p%PKSHELL_RUN_DIR%", "%PKSHELL_RUN_FILE%.bat")]
    [InlineData("bang!", "hi!USERNAME!.bat")]
    [InlineData("paren (1)", "copy (2).bat")]
    [InlineData("paren)", "x(y.bat")]
    [InlineData("it's", "don't.bat")]
    [InlineData("back`tick", "a`b.bat")]
    [InlineData("$HOME", "$(whoami).bat")]
    [InlineData("[ab]", "x[1].bat")]
    [InlineData("semi;colon,comma", "a;b,c=d.bat")]
    [InlineData("@at #hash +plus", "@x.bat")]
    [InlineData(" lead", "-dash.bat")]
    [InlineData("a & copy nul HACK.txt & rem", "b & copy nul HACK.txt & c.bat")]
    [InlineData("q", "a & echo HACK.bat")]
    [InlineData("q'; New-Item HACK.txt; '", "x'; New-Item HACK.txt; '.bat")]
    public async Task RunsExactlyThatFileInItsFolder(string folder, string name)
    {
        var file = Bat(folder, name, "@echo off", "echo ran>>ran.txt", "echo \"%~f0\">>which.txt", "echo THE_END");
        var dir = Path.GetDirectoryName(file)!;
        // What a broken command line would run instead.
        foreach (var decoy in new[] { "x.bat", "y.bat", "a.bat", "b.bat", "c.bat", "x.cmd", "a.cmd", "HACK.bat", Environment.UserName + " 100%.bat", "hi" + Environment.UserName + ".bat" })
            if (!File.Exists(Path.Combine(dir, decoy))) File.WriteAllText(Path.Combine(dir, decoy), "@copy nul HACK.txt\r\n");

        var s = Run(file);
        var shown = await Screen(s, t => t.Contains("THE_END") && t.TrimEnd().EndsWith('>'));

        Assert.Contains("THE_END", shown);
        Assert.Equal(new[] { "ran" }, File.ReadAllLines(Path.Combine(dir, "ran.txt"))); // once, and with the file's folder as working directory
        Assert.Equal($"\"{file}\"", File.ReadAllText(Path.Combine(dir, "which.txt"), Encoding.GetEncoding(949)).Trim());
        Assert.Empty(Directory.GetFiles(_root, "HACK.txt", SearchOption.AllDirectories));
        Assert.True(s.IsRunning); // back at the PowerShell prompt
        var dto = s.Snapshot();
        Assert.Equal(name, dto.Title);
        Assert.Equal(dir, dto.Cwd);
        Assert.Contains(dto.Shell, new[] { "powershell", "pwsh" });
        Assert.Equal("host", dto.Kind);
    }

    [Fact]
    public async Task UncPathRunsThatFile()
    {
        var file = Bat("unc & share", "x & y.bat", "@echo off", "echo ran>>\"%~dp0ran.txt\"", "echo THE_END");
        var unc = @"\\localhost\" + file[0] + "$" + file[2..];
        if (!File.Exists(unc)) return; // no administrative share here
        var s = Run(unc);
        Assert.Contains("THE_END", await Screen(s, t => t.Contains("THE_END")));
        Assert.Equal(new[] { "ran" }, File.ReadAllLines(Path.Combine(Path.GetDirectoryName(file)!, "ran.txt")));
    }

    [Fact]
    public async Task KoreanOutputInputAndPauseWorkAndTheWindowStays()
    {
        var file = Bat("입력", "질문.bat", "@echo off", "echo 한글 출력", "set /p NAME=이름: ", "echo 안녕 %NAME% 끝", "pause", "echo AFTER_PAUSE", "exit 3");
        var s = Run(file);
        Assert.Contains("한글 출력", await Screen(s, t => t.Contains("이름:")));
        s.WriteInput("홍길동\r"u8);
        Assert.Contains("안녕 홍길동 끝", await Screen(s, t => t.Contains("끝")));
        await Task.Delay(500);
        Assert.DoesNotContain("AFTER_PAUSE", s.ScreenText());
        s.WriteInput(" "u8);
        await Screen(s, t => t.Contains("AFTER_PAUSE") && t.TrimEnd().EndsWith('>'));
        // `exit` ends the script's cmd only; the variables that carried the path are gone.
        s.WriteInput("\"left[$env:PKSHELL_RUN_FILE$env:PKSHELL_RUN_DIR]\"\r"u8);
        Assert.Contains("left[]", await Screen(s, t => t.Contains("left[]")));
        Assert.True(s.IsRunning);
    }

    [Theory]
    [InlineData(null, 400)]
    [InlineData("", 400)]
    [InlineData("run.bat", 400)]
    [InlineData(@"C:run.bat", 400)]
    [InlineData(@"C:\Windows\notepad.exe", 400)]
    [InlineData(@"C:\x\a.ps1", 400)]
    [InlineData(@"C:\x\a.bat.txt", 400)]
    [InlineData(@"C:\x\a.txt:b.bat", 400)]
    [InlineData(@"\\?\C:\x\a.bat", 400)]
    [InlineData("C:\\x\\a\" & b.bat", 400)]
    [InlineData(@"C:\no-such-folder-pk\a.bat", 404)]
    [InlineData("C:\\x\\a\r\nb.bat", 404)]
    public void RefusesWhatIsNotAnExistingBatchFile(string? path, int status)
    {
        Assert.Equal(status, Assert.Throws<BatchRunException>(() => _sessions.RunBatch(path!, null, null)).Status);
        Assert.Empty(_sessions.All);
    }

    [Fact]
    public void AFolderNamedLikeABatchFileIsRefused()
    {
        var dir = Directory.CreateDirectory(Path.Combine(_root, "folder.bat")).FullName;
        Assert.Equal(404, Assert.Throws<BatchRunException>(() => BatchRun.Check(dir)).Status);
    }

    [Fact]
    public void ThePathIsNeverInTheCommandLine()
    {
        var launch = BatchRun.Launch(@"C:\secret & name\x.bat");
        Assert.DoesNotContain("secret", launch.CommandLine);
        Assert.Equal("\"C:\\secret & name\\x.bat\"", launch.Env[BatchRun.FileVar]);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void GuestsMayNotRunFiles(bool readOnly) => Assert.False(ShareAccess.Allows("POST", "/api/files/run", "s1", readOnly));
}
