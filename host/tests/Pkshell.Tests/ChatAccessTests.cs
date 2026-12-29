using System.Diagnostics;
using System.Text.Json;
using Pkshell.Core.Chats;
using Pkshell.Core.Schedule;

namespace Pkshell.Tests;

/// <summary>What a Claude chat may do (DESIGN §16.2): the path rules, and the approval dialog against a scripted CLI.</summary>
public class ChatAccessTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "pkshell-access-" + Guid.NewGuid().ToString("N"));
    private readonly string _chat, _pc, _startup, _keys, _own, _bin;
    private readonly ChatPlaces _places;
    private readonly ChatAccess _access;

    public ChatAccessTests()
    {
        string Dir(params string[] p) => Directory.CreateDirectory(Path.Combine([_root, .. p])).FullName;
        _chat = Dir("chats", "c1");
        _pc = Dir("docs");
        _startup = Dir("Start Menu", "Startup");
        _keys = Dir("browser", "User Data");
        _own = Dir("app data");
        _bin = Dir("bin");
        _places = new ChatPlaces([_startup], [_keys], [_own, Path.Combine(_root, "chats")], [_bin]);
        _access = new ChatAccess(_chat, _places);
    }

    public void Dispose()
    {
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private static JsonElement Input(object o) => JsonSerializer.SerializeToElement(o);
    private ChatVerdict Write(string path) => _access.Decide("Write", Input(new { file_path = path })).Verdict;
    private ChatVerdict Read(string path) => _access.Decide("Read", Input(new { file_path = path })).Verdict;
    private ChatVerdict Grep(string? path) => _access.Decide("Grep", Input(new { pattern = "x", path })).Verdict;

    private static void Junction(string link, string target)
    {
        using var p = Process.Start(new ProcessStartInfo("cmd.exe", ["/c", "mklink", "/J", link, target]) { CreateNoWindow = true, RedirectStandardOutput = true })!;
        p.WaitForExit();
        Assert.Equal(0, p.ExitCode);
    }

    [Fact]
    public void OrdinaryFilesAnywhereAreDirectAndCommandsAlwaysAsk()
    {
        Assert.Equal(ChatVerdict.Allow, Write(Path.Combine(_pc, "보고서.docx")));
        Assert.Equal(ChatVerdict.Allow, Write(Path.Combine(_pc, "new", "deep", "a.txt")));
        Assert.Equal(ChatVerdict.Allow, Write("files/a.md"));
        Assert.Equal(ChatVerdict.Allow, Read(Path.Combine(_pc, "a.txt")));
        Assert.Equal(ChatVerdict.Allow, Grep(null));
        Assert.Equal(ChatVerdict.Allow, Grep(_pc));
        foreach (var command in new[] { "Get-Location", "dir", "Remove-Item x" })
            Assert.Equal(ChatVerdict.Ask, _access.Decide("PowerShell", Input(new { command })).Verdict);
        foreach (var tool in new[] { "Bash", "Task", "mcp__x__y", "NotebookEdit", "" })
            Assert.Equal(ChatVerdict.Deny, _access.Decide(tool, Input(new { })).Verdict);
    }

    [Fact]
    public void PlacesThatRunLaterAsk()
    {
        foreach (var p in new[]
        {
            Path.Combine(_startup, "a.cmd"), Path.Combine(_startup, "sub", "a.lnk"), Path.Combine(_bin, "git.exe"), Path.Combine(_own, "config.json"),
            Path.Combine(_root, "chats", "other", "chat.json"), Path.Combine(_root, "chats", "_run", "c1.md"),
            Path.Combine(_pc, "repo", ".git", "hooks", "pre-commit"), Path.Combine(_pc, "repo", ".GIT", "config"),
            Path.Combine(_pc, ".claude", "settings.json"), Path.Combine(_pc, ".mcp.json"), Path.Combine(_pc, ".codex", "config.toml"),
            Path.Combine(_pc, "Microsoft.PowerShell_profile.ps1"), Path.Combine(_pc, ".bashrc"), Path.Combine(_chat, ".claude", "settings.json"),
            "~/.gitconfig",
        })
            Assert.True(Write(p) == ChatVerdict.Ask, p);
        Assert.Equal(ChatVerdict.Allow, Write(Path.Combine(_bin, "docs", "a.txt"))); // only what is found on PATH itself
        Assert.Equal(ChatVerdict.Allow, Read(Path.Combine(_pc, "repo", ".git", "config")));
    }

    [Fact]
    public void CredentialStoresAsk()
    {
        foreach (var p in new[]
        {
            Path.Combine(_keys, "Default", "Login Data"), Path.Combine(_pc, ".ssh", "config"), "~/.ssh/id_ed25519", "~\\.claude\\.credentials.json",
            "~/.codex/auth.json", Path.Combine(_own, "local.token"), Path.Combine(_own, "devices.json"), Path.Combine(_pc, "server.pem"), Path.Combine(_pc, ".git-credentials"),
        })
            Assert.True(Read(p) == ChatVerdict.Ask && Write(p) == ChatVerdict.Ask, p);
        Assert.Equal(ChatVerdict.Ask, Grep(_keys));
        Assert.Equal(ChatVerdict.Ask, Grep(_root)); // the search would go through the store below it
        Assert.Equal(ChatVerdict.Allow, Read(Path.Combine(_root, "chats", "other", "files", "a.md")));
        // After an approved "cd" into it.
        Assert.Equal(ChatVerdict.Ask, _access.Decide("Grep", Input(new { pattern = "x" }), _keys).Verdict);
        Assert.Equal(ChatVerdict.Ask, _access.Decide("Read", Input(new { file_path = "Default/x" }), _keys).Verdict);
        // Elsewhere: left out of the search, after the globs the AI gave.
        var search = _access.Decide("Grep", Input(new { pattern = "x", path = _pc, glob = "**/*" })).Input!;
        Assert.Equal("x", (string?)search["pattern"]);
        var glob = ((string?)search["glob"])!.Split(' ');
        Assert.Equal("**/*", glob[0]);
        Assert.Contains("!.[sS][sS][hH]", glob);
        Assert.Contains("!*.[pP][eE][mM]", glob);
        Assert.Contains("![lL][oO][gG][iI][nN]?[dD][aA][tT][aA]", glob);
    }

    [Fact]
    public void ReadOnlyCopiesAreRefusedHoweverTheyAreSpelled()
    {
        var copy = Directory.CreateDirectory(Path.Combine(_chat, "_project")).FullName;
        File.WriteAllText(Path.Combine(copy, "ref.md"), "x");
        Junction(Path.Combine(_pc, "link"), copy);
        foreach (var p in new[] { "_project/ref.md", "_PROJECT/new.md", "files/../_project/ref.md", Path.Combine(copy, "ref.md"), Path.Combine(_pc, "link", "ref.md"), "chat.json" })
            Assert.True(Write(p) == ChatVerdict.Deny, p);
        Assert.Equal(ChatVerdict.Allow, Read("_project/ref.md"));
    }

    [Fact]
    public void OtherSpellingsOfASensitivePathDoNotPass()
    {
        Junction(Path.Combine(_pc, "innocent"), _startup);
        Junction(Path.Combine(_pc, "photos"), _keys);
        var spellings = new List<string>
        {
            Path.Combine(_pc, "innocent", "a.cmd"), Path.Combine(_pc, "innocent", "new", "a.cmd"),
            Path.Combine(_pc, "..", "Start Menu", "Startup", "a.cmd"), _startup.ToUpperInvariant() + "\\a.cmd", _startup.Replace('\\', '/') + "/a.cmd",
            "/" + char.ToLowerInvariant(_startup[0]) + _startup[2..].Replace('\\', '/') + "/a.cmd",
            _startup + ".\\a.cmd", _startup + " \\a.cmd", @"\\?\" + _startup + "\\a.cmd", @"\\localhost\" + _startup[0] + "$" + _startup[2..] + "\\a.cmd",
            Path.Combine(_pc, "a.txt:hidden"), Path.Combine(_pc, "a.txt::$DATA"), @"\\server\share\a.txt", @"\\.\PhysicalDrive0", @"\Windows\a.txt", "",
        };
        var shortName = ShortPath(_startup);
        if (!shortName.Equals(_startup, StringComparison.OrdinalIgnoreCase)) spellings.Add(shortName + "\\a.cmd"); // 8.3 names may be off on a drive
        foreach (var p in spellings) Assert.True(Write(p) == ChatVerdict.Ask, p);
        Assert.Equal(ChatVerdict.Ask, Read(Path.Combine(_pc, "photos", "Default", "x")));
        Assert.Equal(ChatVerdict.Ask, Grep(Path.Combine(_pc, "photos")));
    }

    private static string ShortPath(string path)
    {
        var sb = new System.Text.StringBuilder(500);
        return GetShortPathName(path, sb, (uint)sb.Capacity) > 0 ? sb.ToString() : path;
    }

    [System.Runtime.InteropServices.DllImport("kernel32.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern uint GetShortPathName(string path, System.Text.StringBuilder result, uint length);

    [Fact]
    public void HiddenCharactersAreSpelledOutAndLongRequestsHaveNoButtonsInTheNotification()
    {
        Assert.Equal("a[U+202E]b[U+200B]c[U+000D]d\ne[U+001B]", ChatApproval.Visible("a\u202Eb\u200Bc\rd\r\ne\u001b"));
        var shortOne = new ChatApproval("1", "command", "del a.txt", @"C:\x", null, null, "").Prompt();
        Assert.Contains("del a.txt", shortOne.Permission!.Detail);
        Assert.Null(new ChatApproval("1", "command", new string('a', 400), @"C:\x", null, null, "").Prompt().Permission);
        Assert.Null(new ChatApproval("1", "command", "dir" + new string('\n', 40) + "del a.txt", @"C:\x", null, null, "").Prompt().Permission);
    }

    // --- the dialog -------------------------------------------------------------------------------------------

    /// <summary>Speaks the CLI's side: every line the host writes lands in <see cref="Host"/>.</summary>
    private sealed class ScriptedCli(Func<ScriptedCli, Task> script) : IProcessRunner
    {
        private readonly System.Threading.Channels.Channel<string> _in = System.Threading.Channels.Channel.CreateUnbounded<string>();
        public TextWriter Out { get; private set; } = TextWriter.Null;
        public CancellationToken Killed { get; private set; }
        public List<string> Ran { get; } = new();

        public async Task<int> RunAsync(ProcessSpec spec, TextWriter output, CancellationToken ct)
        {
            (Out, Killed) = (output, ct);
            spec.Talk!(new LineWriter(_in.Writer));
            await script(this);
            return 0;
        }

        public async Task<JsonElement> Next() => JsonDocument.Parse(await _in.Reader.ReadAsync(Killed)).RootElement;

        public async Task Begin()
        {
            var init = await Next();
            Assert.Equal("initialize", init.GetProperty("request").GetProperty("subtype").GetString());
            Assert.False(_in.Reader.TryRead(out _)); // the question waits until the hook is confirmed
            Out.WriteLine("""{"type":"control_response","response":{"subtype":"success","request_id":"init","response":{}}}""");
            Assert.Equal("user", (await Next()).GetProperty("type").GetString());
        }

        /// <summary>One tool call the way Claude Code makes it; true when it may run.</summary>
        public async Task<bool> Call(string tool, object input, string id)
        {
            Out.WriteLine(JsonSerializer.Serialize(new
            {
                type = "control_request", request_id = "h" + id,
                request = new { subtype = "hook_callback", callback_id = "pocketshell", input = new { tool_name = tool, tool_input = input, tool_use_id = id } },
            }));
            var d = (await Next()).GetProperty("response").GetProperty("response").GetProperty("hookSpecificOutput").GetProperty("permissionDecision").GetString();
            if (d != "ask") return d == "allow";
            Out.WriteLine(JsonSerializer.Serialize(new { type = "control_request", request_id = "p" + id, request = new { subtype = "can_use_tool", tool_name = tool, input, tool_use_id = id } }));
            var r = (await Next()).GetProperty("response");
            Assert.Equal("p" + id, r.GetProperty("request_id").GetString());
            var ok = r.GetProperty("response").GetProperty("behavior").GetString() == "allow";
            if (ok) Ran.Add(r.GetProperty("response").GetProperty("updatedInput").GetRawText());
            return ok;
        }

        public void End() => Out.WriteLine("""{"type":"result","subtype":"success","is_error":false,"session_id":"s"}""");

        private sealed class LineWriter(System.Threading.Channels.ChannelWriter<string> to) : TextWriter
        {
            public override System.Text.Encoding Encoding => System.Text.Encoding.UTF8;
            public override void Write(string? value) => to.TryWrite(value!);
        }
    }

    private (ChatRunner Runner, ChatStore Store, string Id, ScriptedCli Cli) Chat(Func<ScriptedCli, Task> script, TimeSpan? wait = null, List<ChatApproval>? told = null)
    {
        var store = new ChatStore(Path.Combine(_root, "chats"));
        var cli = new ScriptedCli(script);
        var runner = new ChatRunner(store, cli, t => new ProcessSpec("fake", [], t.Folder, t.Prompt), places: _places, approvalWait: wait,
            asking: (_, a) => told?.Add(a));
        return (runner, store, store.Create(ChatEngines.Claude).Id, cli);
    }

    private static async Task<ChatLive> Until(ChatRun run, Func<ChatLive, bool> done)
    {
        var live = run.Snapshot();
        for (int i = 0; i < 200 && !done(live); i++) live = await run.WaitAsync(live.Rev, TimeSpan.FromMilliseconds(100), CancellationToken.None);
        Assert.True(done(live));
        return live;
    }

    [Fact]
    public async Task ACommandRunsOnlyAfterApprovalOfThatVeryRequest()
    {
        var results = new List<bool>();
        var told = new List<ChatApproval>();
        var (runner, _, id, cli) = Chat(async c =>
        {
            await c.Begin();
            results.Add(await c.Call("PowerShell", new { command = "Move-Item a b" }, "1"));
            results.Add(await c.Call("PowerShell", new { command = "Remove-Item b" }, "2"));
            c.End();
        }, told: told);
        var run = runner.Start(id, "정리해줘", null).Run!;
        var first = (await Until(run, l => l.Approvals!.Count == 1)).Approvals![0];
        Assert.Equal(("command", "Move-Item a b"), (first.Kind, first.Text));
        Assert.Empty(cli.Ran);
        Assert.False(run.Answer("other", ChatAnswer.Approved));
        Assert.True(run.Answer(first.Id, ChatAnswer.Approved));
        Assert.False(run.Answer(first.Id, ChatAnswer.Approved)); // twice does nothing
        var second = (await Until(run, l => l.Approvals!.Count == 1)).Approvals![0];
        Assert.NotEqual(first.Id, second.Id); // the first approval does not cover the next command
        Assert.True(run.Answer(second.Id, ChatAnswer.Refused));
        var end = await Until(run, l => !l.Running);
        Assert.Equal(new[] { true, false }, results);
        Assert.Equal("""{"command":"Move-Item a b"}""", Assert.Single(cli.Ran));
        Assert.Equal(new[] { "명령 실행: Move-Item a b", "명령 실행 거절됨: Remove-Item b" }, end.Parts.Select(p => p.Text));
        Assert.Equal(new[] { first.Id, second.Id }, told.Select(a => a.Id));
        Assert.False(run.Answer(second.Id, ChatAnswer.Approved));
    }

    [Fact]
    public async Task NoAnswerCountsAsRefusedAndStopCancels()
    {
        var ok = true;
        var (runner, _, id, _) = Chat(async c => { await c.Begin(); ok = await c.Call("PowerShell", new { command = "x" }, "1"); c.End(); }, TimeSpan.FromMilliseconds(200));
        var end = await Until(runner.Start(id, "q", null).Run!, l => !l.Running);
        Assert.False(ok);
        Assert.Contains("시간 초과", end.Parts[^1].Text);

        var (runner2, store, id2, cli) = Chat(async c => { await c.Begin(); await c.Call("PowerShell", new { command = "x" }, "1"); });
        var run = runner2.Start(id2, "q", null).Run!;
        var asked = (await Until(run, l => l.Approvals!.Count == 1)).Approvals![0];
        runner2.Stop(id2);
        Assert.False(run.Answer(asked.Id, ChatAnswer.Approved)); // an approval that arrives after 멈추기
        Assert.Empty((await Until(run, l => !l.Running)).Approvals!);
        Assert.Empty(cli.Ran);
        Assert.Equal(ChatStatuses.Stopped, store.Get(id2)!.Messages[^1].Status);
    }

    [Fact]
    public async Task FilesOutsideAreCopiedFirstAndShownAsResults()
    {
        var file = Path.Combine(_pc, "a.txt");
        File.WriteAllText(file, "before");
        var (runner, store, id, _) = Chat(async c =>
        {
            await c.Begin();
            Assert.True(await c.Call("Edit", new { file_path = file, old_string = "before", new_string = "after" }, "1"));
            File.WriteAllText(file, "after");
            Assert.True(await c.Call("Write", new { file_path = file, content = "again" }, "2"));
            File.WriteAllText(file, "again");
            Assert.True(await c.Call("Write", new { file_path = Path.Combine(_pc, "never.txt"), content = "x" }, "3")); // allowed, but it failed
            c.End();
        });
        var end = await Until(runner.Start(id, "고쳐줘", null).Run!, l => !l.Running);
        Assert.Null(end.Error);
        Assert.Equal(file, Assert.Single(store.Get(id)!.Messages[^1].Outputs!).Path, ignoreCase: true);
        Assert.Equal("before", File.ReadAllText(Assert.Single(Directory.GetFiles(Path.Combine(_root, "chats", "_backup", id))))); // the original, once
        store.Delete(id);
        Assert.False(Directory.Exists(Path.Combine(_root, "chats", "_backup", id)));
    }

    [Fact]
    public async Task WithoutTheHookNothingIsAsked()
    {
        var (runner, _, id, _) = Chat(async c =>
        {
            await c.Next();
            c.Out.WriteLine("""{"type":"control_response","response":{"subtype":"error","request_id":"init","error":"unknown"}}""");
        });
        var end = await Until(runner.Start(id, "q", null).Run!, l => !l.Running);
        Assert.Equal(ChatStatuses.Error, end.Status);
        Assert.Contains("권한 확인", end.Error);
    }
}
