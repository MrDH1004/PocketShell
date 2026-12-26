using System.Text;
using System.Text.Json;
using Pkshell.Core.External;
using Pkshell.Core.Projects;

namespace Pkshell.Tests;

public class AgentChatParserTests
{
    private static List<ChatMessage> Parse(ChatFormat f, params string[] lines)
    {
        var list = new List<ChatMessage>();
        for (int i = 0; i < lines.Length; i++) AgentChat.ParseLine(f, lines[i], i * 1000, list);
        return list;
    }

    private static string J(object o) => JsonSerializer.Serialize(o);

    [Fact]
    public void ClaudeKeepsTypedTextAnswersAndToolCalls()
    {
        var msgs = Parse(ChatFormat.Claude,
            J(new { type = "permission-mode", permissionMode = "default" }),
            J(new { type = "user", timestamp = "2026-01-01T00:00:00.000Z", message = new { role = "user", content = "fix the build" } }),
            J(new { type = "user", isMeta = true, message = new { role = "user", content = "<local-command-caveat>x</local-command-caveat>" } }),
            J(new { type = "user", rowSource = "recorded", message = new { role = "user", content = "<task-notification>done</task-notification>" } }),
            J(new { type = "user", message = new { role = "user", content = "<command-name>/model</command-name>\n<command-message>model</command-message>\n<command-args>opus</command-args>" } }),
            J(new { type = "user", message = new { role = "user", content = "<local-command-stdout>ok</local-command-stdout>" } }),
            J(new { type = "assistant", message = new { role = "assistant", content = new object[] { new { type = "thinking", thinking = "hmm" } } } }),
            J(new { type = "assistant", message = new { role = "assistant", content = new object[] { new { type = "tool_use", id = "t1", name = "Bash", input = new { command = "dotnet  build\n -v q", description = "Build" } } } } }),
            J(new { type = "user", message = new { role = "user", content = new object[] { new { type = "tool_result", tool_use_id = "t1", content = "Build succeeded" } } } }),
            J(new { type = "assistant", isSidechain = true, message = new { role = "assistant", content = new object[] { new { type = "text", text = "sub-agent talk" } } } }),
            J(new { type = "assistant", timestamp = "2026-01-01T00:00:05.000Z", message = new { role = "assistant", content = new object[] { new { type = "text", text = "Fixed **it**." }, new { type = "tool_use", name = "Read", input = new { file_path = @"C:\p\a.cs" } } } } }),
            J(new { type = "user", message = new { role = "user", content = new object[] { new { type = "text", text = "look" }, new { type = "image", source = new { type = "base64", data = "AAAA" } } } } }),
            "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"te", // torn line
            J(new { type = "some-future-entry", payload = 1 }));

        Assert.Equal(new[]
        {
            ("user", "fix the build"),
            ("user", "/model opus"),
            ("tool", "Bash dotnet build -v q"),
            ("assistant", "Fixed **it**."),
            ("tool", @"Read C:\p\a.cs"),
            ("user", "look\n[이미지]"),
        }, msgs.Select(m => (m.Role, m.Text)).ToArray());
        Assert.Equal("2026-01-01T00:00:00.000Z", msgs[0].Time);
        Assert.Equal("Bash", msgs[2].Tool);
        Assert.Equal("10000.0", msgs[3].Id); // line offset + block index
        Assert.Equal("10000.1", msgs[4].Id);
        Assert.Null(msgs[3].Tool);
    }

    [Fact]
    public void CodexReadsCompletedItemsAndOlderEvents()
    {
        static string Item(object item) => J(new { timestamp = "2026-01-02T00:00:00.000Z", type = "event_msg", payload = new { type = "item_completed", item } });
        var msgs = Parse(ChatFormat.Codex,
            J(new { type = "session_meta", payload = new { id = "x", cwd = @"C:\p" } }),
            J(new { type = "response_item", payload = new { type = "message", role = "user", content = new[] { new { type = "input_text", text = "# AGENTS.md instructions" } } } }),
            Item(new { type = "UserMessage", content = new object[] { new { type = "text", text = "make a video" }, new { type = "local_image", path = "x.png" } } }),
            Item(new { type = "Reasoning", summary_text = Array.Empty<string>() }),
            Item(new { type = "CommandExecution", command = new[] { @"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe", "-Command", "git status" } }),
            Item(new { type = "FileChange", changes = new Dictionary<string, object> { [@"C:\p\a.py"] = new { type = "add" }, [@"C:\p\b.py"] = new { type = "update" } } }),
            Item(new { type = "McpToolCall", server = "video", tool = "get_metadata" }),
            Item(new { type = "AgentMessage", content = new[] { new { type = "Text", text = "Done. See `out.mp4`." } }, phase = "final" }),
            Item(new { type = "BrandNewThing", id = "1" }),
            J(new { type = "event_msg", payload = new { type = "token_count" } }),
            J(new { type = "event_msg", payload = new { type = "user_message", message = "old style question" } }),
            J(new { type = "event_msg", payload = new { type = "exec_command_begin", command = new[] { "bash", "-lc", "ls -la" } } }),
            J(new { type = "event_msg", payload = new { type = "agent_message", message = "old style answer" } }));

        Assert.Equal(new[]
        {
            ("user", "make a video\n[이미지]"),
            ("tool", "Shell git status"),
            ("tool", "Edit a.py, b.py"),
            ("tool", "MCP video.get_metadata"),
            ("assistant", "Done. See `out.mp4`."),
            ("tool", "BrandNewThing"),
            ("user", "old style question"),
            ("tool", "Shell ls -la"),
            ("assistant", "old style answer"),
        }, msgs.Select(m => (m.Role, m.Text)).ToArray());
        Assert.Equal("2026-01-02T00:00:00.000Z", msgs[0].Time);
    }

    [Fact]
    public void LongToolArgumentsAreCutToOneLine()
    {
        var msgs = Parse(ChatFormat.Claude,
            J(new { type = "assistant", message = new { content = new object[] { new { type = "tool_use", name = "Bash", input = new { command = new string('x', 500) + "\n" + "y" } } } } }));
        Assert.Single(msgs);
        Assert.True(msgs[0].Text.Length <= AgentChat.MaxSummary);
        Assert.DoesNotContain('\n', msgs[0].Text);
        Assert.EndsWith("…", msgs[0].Text);
    }
}

public sealed class AgentChatReadTests : IDisposable
{
    private readonly string _dir = Directory.CreateTempSubdirectory("pkchat").FullName;
    public void Dispose() { try { Directory.Delete(_dir, true); } catch (IOException) { } }

    private static string User(string text) => JsonSerializer.Serialize(new { type = "user", message = new { role = "user", content = text } });

    private string File(params string[] lines)
    {
        var p = Path.Combine(_dir, Guid.NewGuid() + ".jsonl");
        System.IO.File.WriteAllText(p, string.Concat(lines.Select(l => l + "\n")));
        return p;
    }

    private static void Append(string path, string text) => System.IO.File.AppendAllText(path, text);

    [Fact]
    public void ReadsOnlyWhatWasAppendedAndWaitsForAWholeLine()
    {
        var p = File(User("one"), User("two"));
        var first = AgentChat.Read(p, ChatFormat.Claude, null);
        Assert.Equal(new[] { "one", "two" }, first.Messages.Select(m => m.Text));
        Assert.Equal(new FileInfo(p).Length, first.Next);
        Assert.False(first.More);

        var again = AgentChat.Read(p, ChatFormat.Claude, first.Next);
        Assert.Empty(again.Messages);
        Assert.Equal(first.Next, again.Next);

        var three = User("three");
        Append(p, three[..10]); // the CLI is in the middle of writing a line
        var partial = AgentChat.Read(p, ChatFormat.Claude, first.Next);
        Assert.Empty(partial.Messages);
        Assert.Equal(first.Next, partial.Next);

        Append(p, three[10..] + "\r\n");
        var done = AgentChat.Read(p, ChatFormat.Claude, partial.Next);
        Assert.Equal("three", Assert.Single(done.Messages).Text);
        Assert.Equal(new FileInfo(p).Length, done.Next);
        Assert.Equal(first.Next.ToString() + ".0", done.Messages[0].Id);
    }

    [Fact]
    public void FirstReadTakesTheTailFromALineStart()
    {
        var lines = Enumerable.Range(0, 50).Select(i => User("m" + i.ToString("00"))).ToArray();
        var p = File(lines);
        int lineBytes = Encoding.UTF8.GetByteCount(lines[0]) + 1;
        // A window of 10.5 lines: the cut line is dropped, the 10 whole lines after it are kept.
        var tail = AgentChat.Read(p, ChatFormat.Claude, null, tailBytes: lineBytes * 10 + lineBytes / 2);
        Assert.Equal(Enumerable.Range(40, 10).Select(i => "m" + i.ToString("00")), tail.Messages.Select(m => m.Text));
        // A window that starts exactly on a line keeps that line.
        var exact = AgentChat.Read(p, ChatFormat.Claude, null, tailBytes: lineBytes * 10);
        Assert.Equal(Enumerable.Range(40, 10).Select(i => "m" + i.ToString("00")), exact.Messages.Select(m => m.Text));
        // A cursor past the end (the file was replaced): starts over from the tail.
        var reset = AgentChat.Read(p, ChatFormat.Claude, new FileInfo(p).Length + 100);
        Assert.Equal(50, reset.Messages.Count);
    }

    [Fact]
    public void BigBacklogComesInChunksAndAGiantLineIsSkipped()
    {
        var giant = JsonSerializer.Serialize(new { type = "user", message = new { content = new string('z', 5000) } });
        var p = File(User("a"), User("b"), giant, User("c"));
        var seen = new List<string>();
        long? from = 0;
        int reads = 0;
        while (true)
        {
            var c = AgentChat.Read(p, ChatFormat.Claude, from, chunkBytes: 200);
            seen.AddRange(c.Messages.Select(m => m.Text));
            from = c.Next;
            if (!c.More || ++reads > 50) break;
        }
        Assert.Equal(new[] { "a", "b", "c" }, seen);
        Assert.Equal(new FileInfo(p).Length, from);
    }
}

public sealed class AgentTranscriptMappingTests : IDisposable
{
    private readonly string _root = Directory.CreateTempSubdirectory("pkmap").FullName;
    private string ClaudeDir => Path.Combine(_root, "claude");
    private string CodexDir => Path.Combine(_root, "codex");
    private static readonly DateTime Start = new(2026, 12, 1, 10, 0, 0, DateTimeKind.Utc);
    private const string Cwd = @"C:\work\app";

    public void Dispose() { try { Directory.Delete(_root, true); } catch (IOException) { } }

    // shell 100 -> node 150 -> claude.exe 200 ; shell 300 -> codex.exe 400 -> codex.exe 401 (helper) ; shell 500 (nothing)
    private static readonly List<ProcEntry> Procs = new()
    {
        new(100, 1, "pwsh.exe"), new(150, 100, "node.exe"), new(200, 150, "claude.exe"),
        new(300, 1, "pwsh.exe"), new(400, 300, "codex.exe"), new(401, 400, "codex.exe"),
        new(500, 1, "cmd.exe"),
    };

    private TranscriptMatch Resolve(int shell, List<ProcEntry>? procs = null, Func<int, string?>? cwdOf = null) =>
        AgentTranscripts.Resolve(shell, Cwd, procs ?? Procs, _ => Start, cwdOf ?? (_ => Cwd), ClaudeDir, CodexDir);

    private void ClaudeRecord(int pid, string sessionId, DateTime start, string cwd = Cwd)
    {
        var dir = Directory.CreateDirectory(Path.Combine(ClaudeDir, "sessions")).FullName;
        System.IO.File.WriteAllText(Path.Combine(dir, pid + ".json"),
            JsonSerializer.Serialize(new { pid, sessionId, cwd, procStart = start.ToFileTimeUtc().ToString() }));
    }

    private string ClaudeTranscript(string projectName, string sessionId)
    {
        var dir = Directory.CreateDirectory(Path.Combine(ClaudeDir, "projects", projectName)).FullName;
        var f = Path.Combine(dir, sessionId + ".jsonl");
        System.IO.File.WriteAllText(f, "{}\n");
        return f;
    }

    private string Rollout(string name, object meta, DateTime written)
    {
        var dir = Directory.CreateDirectory(Path.Combine(CodexDir, "sessions", "2026", "12", "01")).FullName;
        var f = Path.Combine(dir, $"rollout-{name}.jsonl");
        System.IO.File.WriteAllText(f, JsonSerializer.Serialize(new { type = "session_meta", payload = meta }) + "\n");
        System.IO.File.SetLastWriteTimeUtc(f, written);
        return f;
    }

    [Fact]
    public void ClaudeFollowsItsSessionRecord()
    {
        ClaudeRecord(200, "aaaaaaaa-1111", Start);
        var f = ClaudeTranscript(AgentHistory.ClaudeName(Cwd), "aaaaaaaa-1111");
        ClaudeTranscript(AgentHistory.ClaudeName(Cwd), "bbbbbbbb-2222"); // another conversation of the folder
        var m = Resolve(100);
        Assert.Equal("claude", m.Agent);
        Assert.Equal(f, m.Transcript?.Path);
        Assert.Equal("aaaaaaaa-1111", m.Transcript?.Key);
        Assert.Equal(ChatFormat.Claude, m.Transcript?.Format);
    }

    [Fact]
    public void ClaudeFindsAShortenedProjectFolder()
    {
        ClaudeRecord(200, "aaaaaaaa-1111", Start);
        var f = ClaudeTranscript("C--work-ap-123abc", "aaaaaaaa-1111");
        Assert.Equal(f, Resolve(100).Transcript?.Path);
    }

    [Fact]
    public void ClaudeRecordOfAnEarlierProcessWithTheSamePidIsNotUsed()
    {
        ClaudeRecord(200, "aaaaaaaa-1111", Start.AddHours(-3));
        ClaudeTranscript(AgentHistory.ClaudeName(Cwd), "aaaaaaaa-1111");
        var m = Resolve(100);
        Assert.Equal("claude", m.Agent);
        Assert.Null(m.Transcript);
        Assert.NotNull(m.Why);
    }

    [Fact]
    public void ClaudeWithoutRecordOrTranscriptIsUnknown()
    {
        Assert.Null(Resolve(100).Transcript); // no sessions\200.json
        ClaudeRecord(200, "aaaaaaaa-1111", Start);
        Assert.Null(Resolve(100).Transcript); // nothing written yet
        ClaudeRecord(200, @"..\..\evil", Start);
        Assert.Null(Resolve(100).Transcript); // not an id: never a path
    }

    [Fact]
    public void CodexPicksTheNewestInteractiveRolloutOfItsFolderSinceItStarted()
    {
        Rollout("old", new { cwd = Cwd, originator = "codex-tui", source = "cli" }, Start.AddHours(-1));
        var mine = Rollout("mine", new { cwd = Cwd, originator = "codex-tui", source = "cli" }, Start.AddMinutes(5));
        Rollout("earlier-in-this-run", new { cwd = Cwd.ToUpperInvariant() + @"\", originator = "codex-tui" }, Start.AddMinutes(1));
        Rollout("sub", new { cwd = Cwd, originator = "codex-tui", source = new { subagent = new { depth = 1 } }, thread_source = "subagent" }, Start.AddMinutes(9));
        Rollout("exec", new { cwd = Cwd, originator = "codex_exec", source = "exec" }, Start.AddMinutes(9));
        Rollout("desktop", new { cwd = Cwd, originator = "Codex Desktop", source = "vscode" }, Start.AddMinutes(9));
        Rollout("elsewhere", new { cwd = @"C:\work\other", originator = "codex-tui" }, Start.AddMinutes(9));

        var m = Resolve(300);
        Assert.Equal("codex", m.Agent);
        Assert.Equal(mine, m.Transcript?.Path);
        Assert.Equal("rollout-mine", m.Transcript?.Key);
        Assert.Equal(ChatFormat.Codex, m.Transcript?.Format);
    }

    [Fact]
    public void CodexWithNothingWrittenSinceItStartedIsUnknown()
    {
        Rollout("old", new { cwd = Cwd, originator = "codex-tui" }, Start.AddHours(-1));
        var m = Resolve(300);
        Assert.Equal("codex", m.Agent);
        Assert.Null(m.Transcript);
    }

    [Fact]
    public void TwoCodexCliInOneFolderAreUnknown()
    {
        Rollout("mine", new { cwd = Cwd, originator = "codex-tui" }, Start.AddMinutes(5));
        var procs = new List<ProcEntry>(Procs) { new(600, 1, "pwsh.exe"), new(700, 600, "codex.exe") };
        Assert.Null(Resolve(300, procs).Transcript);
        // The other one works elsewhere: no doubt.
        Assert.NotNull(Resolve(300, procs, pid => pid == 700 ? @"C:\work\other" : Cwd).Transcript);
        // Its own helper process (codex.exe under codex.exe) is not another CLI.
        Assert.NotNull(Resolve(300).Transcript);
    }

    [Fact]
    public void PlainShellHasNoAgent()
    {
        var m = Resolve(500);
        Assert.Null(m.Agent);
        Assert.Null(m.Transcript);
    }
}
