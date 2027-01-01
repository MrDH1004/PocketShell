using System.Text;
using Pkshell.Core.Auth;
using Pkshell.Core.Projects;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

/// <summary>A command confirmed on the phone runs in a new session exactly as written (real ConPTY and shells; only echo-like commands).</summary>
public sealed class CommandRunTests : IDisposable
{
    private readonly string _root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-cmd-" + Guid.NewGuid().ToString("N"))).FullName;
    private readonly string _work;
    private readonly SessionManager _sessions;

    static CommandRunTests() => Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);

    public CommandRunTests()
    {
        _sessions = new SessionManager(Path.Combine(_root, "home"));
        _work = Directory.CreateDirectory(Path.Combine(_root, "작업 a&b")).FullName;
    }

    public void Dispose()
    {
        _sessions.Dispose();
        for (int i = 0; ; i++)
        {
            try { Directory.Delete(_root, true); return; }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { if (i >= 20) return; Thread.Sleep(100); }
        }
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

    private HostSession Run(string command, string shell) => _sessions.RunCommand(command, shell, _work, 200, 40);

    private string Out => Path.Combine(_work, "out.txt");

    private async Task<string> Written()
    {
        for (int i = 0; i < 300 && !(File.Exists(Out) && new FileInfo(Out).Length > 0); i++) await Task.Delay(100);
        await Task.Delay(200);
        return File.Exists(Out) ? File.ReadAllText(Out).TrimEnd('\r', '\n') : "(nothing)";
    }

    private const string Save = " | Set-Content -Encoding UTF8 out.txt";

    [Theory]
    [InlineData("'a & b | c; d < e > f ^ g % h ! i'", "a & b | c; d < e > f ^ g % h ! i")]
    [InlineData("\"q\"\"uote ' `$x `` $(1+1)\"", "q\"uote ' $x ` 2")]
    [InlineData("'%PATH% %TEMP% ''x'' !analyze -v; q'", "%PATH% %TEMP% 'x' !analyze -v; q")]
    [InlineData("'한글 경로 C:\\새 폴더\\a.txt'", "한글 경로 C:\\새 폴더\\a.txt")]
    [InlineData("\"left[$env:PKSHELL_RUN_COMMAND$env:PKSHELL_RUN_DIR]\"", "left[]")]
    [InlineData("'end\\'", "end\\")]
    public async Task PowerShellRunsItAsWritten(string expression, string result)
    {
        var s = Run(expression + Save, "powershell");
        Assert.Equal(result, await Written());
        var shown = await Screen(s, t => t.TrimEnd().EndsWith('>'));
        Assert.Contains(expression, shown); // what ran is on the screen
        Assert.True(s.IsRunning);
        Assert.Equal(_work, s.Snapshot().Cwd);
    }

    [Fact]
    public async Task TheCallOperatorWithAQuotedPathGetsItsArguments()
    {
        var dir = Directory.CreateDirectory(Path.Combine(_root, "Program Files (x86)", "Kits & 10")).FullName;
        File.Copy(Path.Combine(Environment.SystemDirectory, "cmd.exe"), Path.Combine(dir, "my tool.exe"));
        Run($"& \"{dir}\\my tool.exe\" /d /c \"echo !analyze -v; q>out.txt\"", "powershell");
        Assert.Equal("!analyze -v; q", await Written());
    }

    [Fact]
    public async Task SeveralLinesRunInOrderAndKeepTheirBlocks()
    {
        Run("$a = 1..3 | ForEach-Object {\n    $_ * 2\n}\n$t = @'\nline one\n  line two\n'@\n\"$a|$t\"" + Save, "powershell");
        Assert.Equal("2 4 6|line one\n  line two", (await Written()).Replace("\r\n", "\n"));
    }

    [Theory]
    [InlineData("echo \"a & b\" ^& c ! 'd' ; e $x `y 한글>out.txt", "\"a & b\" & c ! 'd' ; e $x `y 한글")]
    [InlineData("for %i in (1 2) do @echo n%i>>out.txt", "n1\r\nn2")]
    [InlineData("(echo %OS%)>out.txt && echo ok", "Windows_NT")]
    [InlineData("echo one>out.txt\necho two>>out.txt", "one\r\ntwo")]
    public async Task CmdRunsItAsTyped(string command, string result)
    {
        var s = Run(command, "cmd");
        Assert.Equal("cmd", s.Snapshot().Shell);
        await Written();
        await Task.Delay(500);
        Assert.Equal(result, File.ReadAllText(Out, Encoding.GetEncoding(949)).TrimEnd('\r', '\n'));
    }

    [Theory]
    [InlineData("printf '%s' \"a & b !analyze\" '$HOME' `echo x` 한글 > out.txt", "a & b !analyze$HOMEx한글")]
    [InlineData("for i in 1 2; do\n  printf \"$i\" >> out.txt\ndone", "12")]
    [InlineData("printf \"[$PKSHELL_RUN_COMMAND$PKSHELL_PROMPT]\" > out.txt", "[]")]
    public async Task GitBashRunsItAsWritten(string command, string result)
    {
        HostSession s;
        try { s = Run(command, "bash"); }
        catch (BatchRunException ex) when (ex.Status == 409) { return; } // no Git Bash here
        Assert.Equal(result, await Written());
        Assert.True(s.IsRunning);
    }

    [Fact]
    public void TheCommandIsNeverInTheCommandLine()
    {
        foreach (var shell in new[] { "powershell", "cmd" })
            Assert.DoesNotContain("secret", CommandRun.Launch(shell, "echo secret", _work).Launch.CommandLine);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("  ")]
    [InlineData("echo a\u001b[2K")]
    [InlineData("echo a\rb")]
    [InlineData("echo a\tb")]
    [InlineData("echo \u202Eab")]
    [InlineData("echo a\u200Bb")]
    [InlineData("echo a\u2028b")]
    [InlineData("echo a\u0003")]
    public void RefusesEmptyAndHidden(string? command)
    {
        Assert.Equal(400, Assert.Throws<BatchRunException>(() => Run(command!, "powershell")).Status);
        Assert.Empty(_sessions.All);
    }

    [Fact]
    public void RefusesAnUnknownShellAndTooLong()
    {
        Assert.Equal(400, Assert.Throws<BatchRunException>(() => Run("echo a", @"C:\x.exe")).Status);
        Assert.Equal(413, Assert.Throws<BatchRunException>(() => Run(new string('a', CommandRun.MaxLength + 1), "cmd")).Status);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void GuestsReadCodeButRunNothing(bool readOnly)
    {
        Assert.True(ShareAccess.Allows("GET", "/api/sessions/s1/code", "s1", readOnly));
        Assert.False(ShareAccess.Allows("GET", "/api/sessions/s2/code", "s1", readOnly));
        Assert.False(ShareAccess.Allows("POST", "/api/sessions/s1/run", "s1", readOnly));
    }

    // ---- AgentCode

    private static IEnumerable<string> Texts(string md) => AgentCode.Find(md).Select(c => (c.Block ? $"[{c.Lang}]" : "") + c.Text);

    [Fact]
    public void FindsInlineCodeAndBlocksAsWritten()
    {
        const string command = @"& ""C:\Program Files (x86)\Windows Kits\10\Debuggers\x64\cdb.exe"" -z C:\Windows\Minidump\010127-10250-01.dmp -c ""!analyze -v; q""";
        var md = "1. 덤프 분석:\n   `" + command + "`\n   결과의 `IMAGE_NAME`, `` a`b ``\n\n   ```powershell\n   Get-Process |\n     Sort-Object CPU\n   ```\n\n| a | b |\n|---|---|\n| `x \\| y` | z |\n";
        Assert.Equal([command, "IMAGE_NAME", "a`b", "[powershell]Get-Process |\n  Sort-Object CPU", "x | y"], Texts(md));
    }

    [Theory]
    [InlineData("a ` b", new string[0])]
    [InlineData("one `git\nstatus` two", new[] { "git status" })]
    [InlineData("one `a\n\nb` two", new string[0])]
    [InlineData("~~~\n```\nx\n```\n~~~", new[] { "[]```\nx\n```" })]
    [InlineData("````md\n```sh\nls\n```\n````", new[] { "[md]```sh\nls\n```" })]
    [InlineData("> ```cmd\n> dir /b\n> ```", new[] { "[cmd]dir /b" })]
    [InlineData("```sh\nnot closed", new[] { "[sh]not closed" })]
    [InlineData("\\`no\\` `yes`", new[] { "yes" })]
    public void Markdown(string md, string[] expected) => Assert.Equal(expected, Texts(md));

    [Fact]
    public void NewestAnswerFirstEachOnceOnlyAnswers()
    {
        ChatMessage M(string role, string text) => new("0.0", role, text, null);
        var code = AgentCode.Of([M("assistant", "`old` `both`"), M("user", "`mine`"), M("tool", "`tool`"), M("assistant", "`new` `both`")]);
        Assert.Equal(["new", "both", "old"], code.Select(c => c.Text));
    }
}
