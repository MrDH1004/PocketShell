using Pkshell.Core.Auth;
using Pkshell.Core.Chats;
using Pkshell.Core.Schedule;

namespace Pkshell.Tests;

public class ChatStoreTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "pkshell-chats-" + Guid.NewGuid().ToString("N"));

    public void Dispose()
    {
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    [Fact]
    public void CreateMakesFolderWithChatJsonAndFiles()
    {
        var store = new ChatStore(_root);
        var c = store.Create(ChatEngines.Codex);
        Assert.Matches("^[a-z0-9-]+$", c.Id);
        Assert.True(File.Exists(Path.Combine(_root, c.Id, ChatStore.FileName)));
        Assert.True(Directory.Exists(Path.Combine(_root, c.Id, ChatStore.FilesDir)));
        var back = store.Get(c.Id);
        Assert.NotNull(back);
        Assert.Equal(ChatEngines.Codex, back.Engine);
        Assert.Throws<ArgumentException>(() => store.Create("qwen"));
    }

    [Fact]
    public void ListPinsFirstThenNewestAndSearchesTitlesAndText()
    {
        var store = new ChatStore(_root);
        var a = store.Create(ChatEngines.Claude, "장보기 목록");
        var b = store.Create(ChatEngines.Claude, "여행 계획");
        var c = store.Create(ChatEngines.Codex, "코드 질문");
        store.Update(a.Id, x => { x.Messages.Add(new ChatMessage { Id = "1", Role = ChatRoles.User, Text = "우유와 계란" }); return true; });
        store.Update(b.Id, x => { x.Messages.Add(new ChatMessage { Id = "2", Role = ChatRoles.Tool, Text = "파일 읽음: 우유.md" }); return true; });
        Assert.True(store.SetPinned(c.Id, true));

        var all = store.List();
        Assert.Equal(c.Id, all[0].Id); // pinned
        Assert.Equal(new[] { c.Id, b.Id, a.Id }, all.Select(s => s.Id)); // then newest update (b after a)

        Assert.Equal(new[] { a.Id }, store.List("우유").Select(s => s.Id)); // message text, not tool lines
        Assert.Equal(new[] { b.Id }, store.List("여행").Select(s => s.Id)); // title
        Assert.Equal(new[] { c.Id }, store.List("코드").Select(s => s.Id));
        Assert.Empty(store.List("없는말"));
    }

    [Fact]
    public void RenamePinDelete()
    {
        var store = new ChatStore(_root);
        var c = store.Create(ChatEngines.Claude);
        Assert.True(store.Rename(c.Id, "  새   이름  "));
        Assert.Equal("새 이름", store.Get(c.Id)!.Title);
        Assert.False(store.Rename(c.Id, "   "));
        Assert.True(store.SetPinned(c.Id, true));
        Assert.True(store.Get(c.Id)!.Pinned);
        File.WriteAllText(Path.Combine(_root, c.Id, ChatStore.FilesDir, "note.md"), "x");
        Assert.True(store.Delete(c.Id));
        Assert.False(Directory.Exists(Path.Combine(_root, c.Id)));
        Assert.False(store.Delete(c.Id));
        Assert.False(store.Rename(c.Id, "x"));
    }

    [Theory]
    [InlineData("..")]
    [InlineData("../x")]
    [InlineData("a\\b")]
    [InlineData("a/b")]
    [InlineData("C:")]
    [InlineData("Abc")]
    [InlineData("-abc")]
    [InlineData("a.b")]
    [InlineData("")]
    [InlineData(null)]
    public void InvalidIdsAreRefused(string? id)
    {
        var store = new ChatStore(_root);
        Assert.False(ChatStore.ValidId(id));
        Assert.Null(store.Folder(id));
        Assert.Null(store.Get(id));
    }

    [Fact]
    public void ValidIdStaysUnderRoot()
    {
        var store = new ChatStore(_root);
        Assert.True(ChatStore.ValidId("20261229-120000-ab12"));
        Assert.Equal(Path.Combine(_root, "20261229-120000-ab12"), store.Folder("20261229-120000-ab12"));
    }

    [Fact]
    public void SetModelValidatesAndKeepsBackwardCompatibleJson()
    {
        var store = new ChatStore(_root);
        var c = store.Create(ChatEngines.Claude);
        Assert.Null(store.Get(c.Id)!.Model);
        Assert.True(store.SetModel(c.Id, "opus"));
        Assert.Equal("opus", store.Get(c.Id)!.Model);
        Assert.False(store.SetModel(c.Id, "gpt-6"));
        Assert.False(store.SetModel(c.Id, ""));
        Assert.Equal("opus", store.Get(c.Id)!.Model);
        Assert.False(store.SetModel("nochat", "opus"));

        // An older chat.json without "model" still loads and answers with Sonnet.
        var old = store.Create(ChatEngines.Claude);
        var path = Path.Combine(_root, old.Id, ChatStore.FileName);
        File.WriteAllText(path, $$"""{"id":"{{old.Id}}","title":"t","engine":"claude","messages":[{"id":"1","role":"assistant","text":"a"}]}""");
        var loaded = store.Get(old.Id)!;
        Assert.Null(loaded.Model);
        Assert.Null(loaded.Messages[0].Model);
        Assert.Equal("sonnet", ChatModels.Effective(loaded));

        var codex = store.Create(ChatEngines.Codex);
        Assert.True(store.SetModel(codex.Id, ""));
        Assert.Null(store.Get(codex.Id)!.Model);
    }

    [Fact]
    public void TitleFromFirstLineCutShort()
    {
        Assert.Equal("안녕, 1+1은?", ChatStore.TitleFrom("\n  안녕,   1+1은?  \n두 번째 줄"));
        Assert.Equal("새 챗", ChatStore.TitleFrom("   "));
        var t = ChatStore.TitleFrom(new string('가', 50));
        Assert.Equal(ChatStore.TitleFromTextChars + 1, t.Length);
        Assert.EndsWith("…", t);
    }
}

public class ChatStreamTests
{
    private const string Folder = @"C:\chat";

    private static string Sample(string name) => Path.Combine(AppContext.BaseDirectory, "ChatSamples", name);

    private static List<ChatEvent> ParseAll(IChatStreamParser p, string file) =>
        File.ReadLines(Sample(file)).SelectMany(p.Parse).ToList();

    [Fact]
    public void ClaudeStreamsTextSessionAndToolLines()
    {
        var events = ParseAll(new ClaudeStreamParser(Folder), "claude-write.jsonl");
        var sessions = events.OfType<ChatSessionEvent>().ToList();
        Assert.Single(sessions);
        Assert.Equal("c8197340-37fb-4842-8bb3-6d1751472d57", sessions[0].Id);
        Assert.Contains(new ChatToolEvent("파일 씀: files/note.md"), events);
        var text = string.Concat(events.OfType<ChatTextDelta>().Select(d => d.Text));
        Assert.Equal("2 × 3 = 6입니다. `files/note.md` 파일도 만들어 '테스트'라고 써 두었습니다.", text);
        Assert.Empty(events.OfType<ChatTextBlock>()); // deltas seen: the whole message is not added again
        Assert.Empty(events.OfType<ChatFailedEvent>());
    }

    [Fact]
    public void ClaudeDeniedReadIsAToolLineNotAFailure()
    {
        var events = ParseAll(new ClaudeStreamParser(Folder), "claude-denied.jsonl");
        Assert.Contains(new ChatToolEvent(@"파일 읽음: C:/Windows/win.ini"), events);
        Assert.Empty(events.OfType<ChatFailedEvent>());
        Assert.Contains("--restricted", string.Concat(events.OfType<ChatTextDelta>().Select(d => d.Text)));
    }

    [Fact]
    public void ClaudeErrorResultFails()
    {
        var p = new ClaudeStreamParser(Folder);
        var e = p.Parse("""{"type":"result","subtype":"error_during_execution","is_error":true,"session_id":"s1","errors":["boom"]}""");
        Assert.Contains(new ChatSessionEvent("s1"), e);
        Assert.Contains(new ChatFailedEvent("boom"), e);
        Assert.Empty(p.Parse("not json"));
        Assert.Empty(p.Parse(""));
    }

    [Fact]
    public void ClaudeWithoutPartialMessagesUsesWholeText()
    {
        var p = new ClaudeStreamParser(Folder);
        var e = p.Parse("""{"type":"assistant","message":{"content":[{"type":"text","text":"전체"},{"type":"tool_use","name":"WebSearch","input":{"query":"날씨"}}]}}""");
        Assert.Equal(new ChatEvent[] { new ChatTextBlock("전체"), new ChatToolEvent("웹 검색: 날씨") }, e);
    }

    [Fact]
    public void CodexMessagesCommandsAndWarnings()
    {
        var events = ParseAll(new CodexStreamParser(Folder), "codex-write.jsonl");
        Assert.Equal("01a2bfec-1f43-7ca2-8bd1-c20fae69ee66", events.OfType<ChatSessionEvent>().Single().Id);
        var blocks = events.OfType<ChatTextBlock>().Select(b => b.Text).ToList();
        Assert.Equal(2, blocks.Count);
        Assert.Contains("**6**", blocks[1]);
        var tool = events.OfType<ChatToolEvent>().Single().Line;
        Assert.StartsWith("명령 실행: [IO.Directory]::CreateDirectory", tool);
        Assert.Empty(events.OfType<ChatFailedEvent>()); // "error" items are config warnings
    }

    [Fact]
    public void CodexShellSampleShowsEachCommand()
    {
        var events = ParseAll(new CodexStreamParser(Folder), "codex-shell.jsonl");
        Assert.Contains(new ChatToolEvent("명령 실행: whoami"), events);
        Assert.Contains(new ChatToolEvent("명령 실행: Get-Content C:/Windows/win.ini -TotalCount 1"), events);
    }

    [Fact]
    public void CodexFileChangeSearchAndFailure()
    {
        var p = new CodexStreamParser(Folder);
        Assert.Equal(new ChatEvent[] { new ChatToolEvent("파일 씀: files/a.md"), new ChatToolEvent("파일 수정: b.txt") },
            p.Parse("""{"type":"item.completed","item":{"type":"file_change","changes":[{"path":"C:\\chat\\files\\a.md","kind":"add"},{"path":"b.txt","kind":"update"}]}}"""));
        Assert.Equal(new ChatEvent[] { new ChatToolEvent("웹 검색: 서울 날씨") },
            p.Parse("""{"type":"item.completed","item":{"type":"web_search","query":"서울 날씨"}}"""));
        Assert.Equal(new ChatEvent[] { new ChatFailedEvent("quota") }, p.Parse("""{"type":"turn.failed","error":{"message":"quota"}}"""));
        Assert.Empty(p.Parse("""{"type":"item.completed","item":{"type":"reasoning","text":"..."}}"""));
    }

    [Fact]
    public void ArgsKeepPermissionsAndResume()
    {
        static List<string> Args(ChatRecord c) => ChatRunner.ClaudeArgs(new ChatTurn(c, "f", "p", [], "sys.md", "set.json"));
        var a = Args(new ChatRecord { SessionId = "abc-1", Model = "opus", Effort = "high" });
        Assert.Contains("--restricted", a);
        Assert.Contains("--strict-mcp-config", a);
        Assert.Equal("manual", a[a.IndexOf("--permission-mode") + 1]);
        Assert.Equal("host", a[a.IndexOf("--permission-prompts") + 1]);
        Assert.Equal("stdio", a[a.IndexOf("--permission-prompt-tool") + 1]);
        Assert.DoesNotContain("--allowedTools", a); // every call is decided by the host, none is pre-approved
        Assert.Equal(ChatRunner.ClaudeTools, a[a.IndexOf("--tools") + 1]);
        Assert.DoesNotContain("Bash", ChatRunner.ClaudeTools);
        Assert.Equal("abc-1", a[a.IndexOf("--resume") + 1]);
        Assert.Equal("opus", a[a.IndexOf("--model") + 1]);
        Assert.Equal("high", a[a.IndexOf("--effort") + 1]);
        Assert.Equal("sys.md", a[a.IndexOf("--append-system-prompt-file") + 1]);
        Assert.Equal("off", a[a.IndexOf("--system-prompt-snapshot") + 1]); // else a resumed chat keeps its first instructions
        Assert.Equal("set.json", a[a.IndexOf("--settings") + 1]);
        Assert.DoesNotContain("--fork-session", a);
        Assert.Equal(Path.GetPathRoot(Environment.SystemDirectory), a[a.IndexOf("--add-dir") + 1]);
        var plain = Args(new ChatRecord { Effort = "high; calc" });
        Assert.DoesNotContain("--resume", plain);
        Assert.DoesNotContain("--effort", plain); // not on the list: never passed
        var cut = Args(new ChatRecord { SessionId = "abc-1", ResumeAt = "u-1" });
        Assert.Equal("u-1", cut[cut.IndexOf("--resume-session-at") + 1]);
        Assert.Contains("--fork-session", cut); // the original session stays as it was
        Assert.DoesNotContain("--resume", Args(new ChatRecord { SessionId = "--bare" })); // chat.json is in the AI's reach

        var x = ChatRunner.CodexArgs("t-1", "gpt-x", [@"C:\chat\files\a.png"]);
        Assert.Equal("gpt-x", x[x.IndexOf("-m") + 1]);
        Assert.True(x.IndexOf("-m") < x.IndexOf("resume")); // an exec option, before the resume subcommand
        Assert.Equal("workspace-write", x[x.IndexOf("-s") + 1]);
        Assert.Equal("approval_policy=never", x[x.IndexOf("-c") + 1]);
        Assert.Equal("t-1", x[x.IndexOf("resume") + 1]);
        Assert.Equal(@"C:\chat\files\a.png", x[x.IndexOf("-i") + 1]);
        Assert.Equal("-", x[^1]);
        Assert.DoesNotContain("resume", ChatRunner.CodexArgs(null, null, []));
        Assert.DoesNotContain("-m", ChatRunner.CodexArgs(null, null, []));
        Assert.Contains("model_reasoning_effort=high", ChatRunner.CodexArgs(null, null, [], "high"));
    }

    [Fact]
    public void TerminalCommandOnlyWithSafeIds()
    {
        Assert.Equal("claude --resume abc-1 --model sonnet", ChatRunner.TerminalCommand(new ChatRecord { Engine = "claude", SessionId = "abc-1" }));
        Assert.Equal("claude --resume abc-1 --model opus", ChatRunner.TerminalCommand(new ChatRecord { Engine = "claude", SessionId = "abc-1", Model = "opus" }));
        Assert.Equal("codex resume abc-1", ChatRunner.TerminalCommand(new ChatRecord { Engine = "codex", SessionId = "abc-1" }));
        Assert.Equal("claude --model sonnet", ChatRunner.TerminalCommand(new ChatRecord { Engine = "claude", SessionId = "x; rm -rf" }));
        Assert.Equal("claude --model sonnet", ChatRunner.TerminalCommand(new ChatRecord { Engine = "claude", Model = "opus; calc" })); // never typed
        Assert.Equal("codex", ChatRunner.TerminalCommand(new ChatRecord { Engine = "codex" }));
    }

    [Fact]
    public void ClaudeModelsAreAnAllowlistWithSonnetDefault()
    {
        Assert.Equal(new[] { "sonnet", "opus", "haiku", "fable" }, ChatModels.For(ChatEngines.Claude).Select(m => m.Id));
        Assert.Equal("sonnet", ChatModels.Effective(new ChatRecord { Engine = "claude" })); // old chats without a model
        Assert.Equal("haiku", ChatModels.Effective(new ChatRecord { Engine = "claude", Model = "haiku" }));
        Assert.Equal("sonnet", ChatModels.Effective(new ChatRecord { Engine = "claude", Model = "--dangerous" }));
        Assert.True(ChatModels.TryNormalize("claude", " Opus ", out var s) && s == "opus");
        Assert.False(ChatModels.TryNormalize("claude", "", out _));
        Assert.False(ChatModels.TryNormalize("claude", "claude-opus-5-6", out _));
        Assert.False(ChatModels.TryNormalize("claude", "opus --tools Bash", out _));
        Assert.True(ChatModels.TryNormalize("codex", "", out var d) && d == null); // "" = Codex default
        Assert.False(ChatModels.TryNormalize("codex", "sonnet", out _));
        Assert.Equal(ChatModels.CodexDefault, ChatModels.For(ChatEngines.Codex)[0]);
        Assert.Null(ChatModels.Effective(new ChatRecord { Engine = "codex", Model = "not-listed-xyz" }));
    }

    [Fact]
    public void CodexModelsComeFromTheVisibleCacheEntries()
    {
        var json = """
            {"fetched_at":"x","models":[
              {"slug":"gpt-a","display_name":"GPT-A","visibility":"list"},
              {"slug":"hidden-one","display_name":"H","visibility":"hide"},
              {"slug":"Bad Slug; x","display_name":"B","visibility":"list"},
              {"slug":"gpt-b.1","visibility":"list"},
              {"slug":"gpt-a","display_name":"dup","visibility":"list"}]}
            """;
        var list = ChatModels.ParseCodexCache(json);
        Assert.Equal(new[] { new ChatModel("gpt-a", "GPT-A"), new ChatModel("gpt-b.1", "gpt-b.1") }, list);
        Assert.Empty(ChatModels.ParseCodexCache("{}"));
    }
}

public class ChatRunnerTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "pkshell-chatrun-" + Guid.NewGuid().ToString("N"));

    public void Dispose()
    {
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private sealed class FakeRunner(Func<ProcessSpec, TextWriter, CancellationToken, Task<int>> run) : IProcessRunner
    {
        public List<ProcessSpec> Calls { get; } = new();
        public Task<int> RunAsync(ProcessSpec spec, TextWriter output, CancellationToken ct)
        {
            lock (Calls) Calls.Add(spec);
            return run(spec, output, ct);
        }
    }

    private static ProcessSpec Spec(ChatTurn t) => new("fake", ChatRunner.ClaudeArgs(t), t.Folder, t.Prompt);

    private static async Task<ChatLive> Finished(ChatRun run)
    {
        var live = run.Snapshot();
        for (int i = 0; i < 100 && live.Running; i++) live = await run.WaitAsync(live.Rev, TimeSpan.FromSeconds(1), CancellationToken.None);
        Assert.False(live.Running);
        return live;
    }

    [Fact]
    public async Task AnswerIsSavedWithSessionAndToolLinesAndResumesNextTime()
    {
        var store = new ChatStore(_root);
        var chat = store.Create(ChatEngines.Claude);
        var sample = Path.Combine(AppContext.BaseDirectory, "ChatSamples", "claude-write.jsonl");
        var proc = new FakeRunner(async (spec, output, ct) =>
        {
            // The recorded paths point at C:\chat; here the chat folder is a temp one.
            foreach (var line in File.ReadLines(sample))
            {
                output.WriteLine(line.Replace(@"C:\\chat", spec.WorkingDirectory.Replace(@"\", @"\\")));
                // The recording is from before the hook that reports each call (DESIGN §16.2).
                if (line.Contains("\"tool_use\"", StringComparison.Ordinal) && line.StartsWith("{\"type\":\"assistant\"", StringComparison.Ordinal))
                    output.WriteLine("""{"type":"control_request","request_id":"h","request":{"subtype":"hook_callback","callback_id":"pocketshell","input":{"tool_name":"Write","tool_use_id":"t","tool_input":{"file_path":"files/note.md","content":"x"}}}}""");
            }
            await Task.Yield();
            return 0;
        });
        var runner = new ChatRunner(store, proc, Spec);
        var (run, status, error) = runner.Start(chat.Id, "  안녕, 1+1은?  ", null);
        Assert.Null(error);
        Assert.Equal(200, status);
        var live = await Finished(run!);
        Assert.Null(live.Status);

        var saved = store.Get(chat.Id)!;
        Assert.Equal("안녕, 1+1은?", saved.Title); // auto title from the first question
        Assert.Equal("c8197340-37fb-4842-8bb3-6d1751472d57", saved.SessionId);
        Assert.Equal(new[] { ChatRoles.User, ChatRoles.Tool, ChatRoles.Assistant }, saved.Messages.Select(m => m.Role));
        Assert.Equal("파일 씀: files/note.md", saved.Messages[1].Text);
        Assert.StartsWith("2 × 3 = 6", saved.Messages[2].Text);
        Assert.Equal("안녕, 1+1은?", proc.Calls[0].Stdin);
        Assert.Equal(Path.Combine(_root, chat.Id), proc.Calls[0].WorkingDirectory);
        Assert.DoesNotContain("--resume", proc.Calls[0].Args);
        Assert.Equal("sonnet", proc.Calls[0].Args[proc.Calls[0].Args.ToList().IndexOf("--model") + 1]);
        Assert.Equal("sonnet", saved.Messages[2].Model);
        Assert.Null(saved.Messages[1].Model); // tool lines carry no model

        Assert.True(store.SetModel(chat.Id, "opus")); // applies from the next question, same conversation
        var (run2, _, _) = runner.Start(chat.Id, "다음", null);
        await Finished(run2!);
        var args2 = proc.Calls[1].Args.ToList();
        Assert.Equal("c8197340-37fb-4842-8bb3-6d1751472d57", args2[args2.IndexOf("--resume") + 1]);
        Assert.Equal("opus", args2[args2.IndexOf("--model") + 1]);
        Assert.Equal("opus", store.Get(chat.Id)!.Messages[^1].Model);
    }

    [Fact]
    public async Task StopKillsAndKeepsPartialAnswerMarkedStopped()
    {
        var store = new ChatStore(_root);
        var chat = store.Create(ChatEngines.Claude);
        var started = new TaskCompletionSource();
        var proc = new FakeRunner(async (spec, output, ct) =>
        {
            output.WriteLine("""{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text","text":""}}}""");
            output.WriteLine("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"절반까지"}}}""");
            started.SetResult();
            await Task.Delay(Timeout.Infinite, ct); // a real runner kills the process tree here and throws
            return 0;
        });
        var runner = new ChatRunner(store, proc, Spec);
        var (run, _, _) = runner.Start(chat.Id, "긴 답", null);
        await started.Task;
        Assert.True(runner.IsRunning(chat.Id));
        Assert.Equal(409, runner.Start(chat.Id, "또", null).Status); // one run per chat
        Assert.True(runner.Stop(chat.Id));
        var live = await Finished(run!);
        Assert.Equal(ChatStatuses.Stopped, live.Status);
        Assert.False(runner.IsRunning(chat.Id));
        var last = store.Get(chat.Id)!.Messages[^1];
        Assert.Equal("절반까지", last.Text);
        Assert.Equal(ChatStatuses.Stopped, last.Status);
        Assert.False(runner.Stop(chat.Id));
    }

    [Fact]
    public async Task FailureAndMissingCliAreSavedAsErrors()
    {
        var store = new ChatStore(_root);
        var chat = store.Create(ChatEngines.Codex);
        var proc = new FakeRunner((spec, output, ct) =>
        {
            output.WriteLine("Error: not logged in");
            return Task.FromResult(1);
        });
        var runner = new ChatRunner(store, proc, Spec);
        var live = await Finished(runner.Start(chat.Id, "q", null).Run!);
        Assert.Equal(ChatStatuses.Error, live.Status);
        Assert.Contains("not logged in", live.Error);
        Assert.Equal(ChatStatuses.Error, store.Get(chat.Id)!.Messages[^1].Status);

        var none = new ChatRunner(store, proc, _ => null);
        var live2 = await Finished(none.Start(chat.Id, "q", null).Run!);
        Assert.Contains("CLI", live2.Error);
    }

    [Fact]
    public void StartRefusesBadInput()
    {
        var store = new ChatStore(_root);
        var chat = store.Create(ChatEngines.Claude);
        var runner = new ChatRunner(store, new FakeRunner((_, _, _) => Task.FromResult(0)), Spec);
        Assert.Equal(404, runner.Start("../evil", "q", null).Status);
        Assert.Equal(404, runner.Start("nochat", "q", null).Status);
        Assert.Equal(400, runner.Start(chat.Id, "  ", null).Status);
        Assert.Equal(400, runner.Start(chat.Id, "q", [@"C:\Windows\win.ini"]).Status);
        Assert.Equal(400, runner.Start(chat.Id, "q", ["../../x.txt"]).Status);
    }

    [Fact]
    public async Task AttachmentsGoInThePromptAndImagesToTheSpec()
    {
        var store = new ChatStore(_root);
        var chat = store.Create(ChatEngines.Codex);
        File.WriteAllText(Path.Combine(_root, chat.Id, "files", "p.png"), "x");
        IReadOnlyList<string>? seenImages = null;
        var proc = new FakeRunner((_, _, _) => Task.FromResult(0));
        var runner = new ChatRunner(store, proc, t => { seenImages = t.Images; return new ProcessSpec("fake", [], t.Folder, t.Prompt); });
        await Finished(runner.Start(chat.Id, "이거 뭐야", ["files/p.png"]).Run!);
        Assert.Contains("- files/p.png", proc.Calls[0].Stdin);
        Assert.Equal(new[] { Path.Combine(_root, chat.Id, "files", "p.png") }, seenImages);
        Assert.Equal(new List<string> { "files/p.png" }, store.Get(chat.Id)!.Messages[0].Files);
    }

    [Fact]
    public async Task RealProcessStopKillsTheTree()
    {
        // A real child process (ping waits ~30 s) killed through the same SystemProcessRunner the host uses.
        var store = new ChatStore(_root);
        var chat = store.Create(ChatEngines.Claude);
        var ping = Path.Combine(Environment.SystemDirectory, "PING.EXE");
        var runner = new ChatRunner(store, new SystemProcessRunner(), t => new ProcessSpec(ping, ["-n", "30", "127.0.0.1"], t.Folder, null));
        var (run, _, _) = runner.Start(chat.Id, "q", null);
        await Task.Delay(500);
        var sw = System.Diagnostics.Stopwatch.StartNew();
        runner.Stop(chat.Id);
        var live = await Finished(run!);
        Assert.True(sw.Elapsed < TimeSpan.FromSeconds(10));
        Assert.Equal(ChatStatuses.Stopped, live.Status);
    }

    [Theory]
    [InlineData("GET", "/api/chats")]
    [InlineData("POST", "/api/chats")]
    [InlineData("GET", "/api/chats/20261229-120000-ab12")]
    [InlineData("GET", "/api/chats/20261229-120000-ab12/live")]
    [InlineData("POST", "/api/chats/20261229-120000-ab12/send")]
    [InlineData("POST", "/api/chats/20261229-120000-ab12/stop")]
    [InlineData("POST", "/api/chats/20261229-120000-ab12/approval")]
    [InlineData("PUT", "/api/chats/20261229-120000-ab12")]
    [InlineData("DELETE", "/api/chats/20261229-120000-ab12")]
    [InlineData("POST", "/api/chats/20261229-120000-ab12/terminal")]
    [InlineData("POST", "/api/chats/20261229-120000-ab12/redo")]
    [InlineData("POST", "/api/chats/20261229-120000-ab12/versions/abcd")]
    [InlineData("GET", "/api/chats/20261229-120000-ab12/thumb")]
    [InlineData("GET", "/api/chats/settings")]
    [InlineData("PUT", "/api/chats/settings")]
    [InlineData("POST", "/api/chat-projects")]
    [InlineData("GET", "/api/chat-projects/20261229-120000-ab12")]
    [InlineData("PUT", "/api/chat-projects/20261229-120000-ab12")]
    [InlineData("DELETE", "/api/chat-projects/20261229-120000-ab12")]
    public void GuestsGetNoChatApi(string method, string path)
    {
        // The auth middleware answers 403 for every path ShareAccess does not allow.
        Assert.False(ShareAccess.Allows(method, path, "s1", readOnly: false));
        Assert.False(ShareAccess.Allows(method, path, "s1", readOnly: true));
    }
}
