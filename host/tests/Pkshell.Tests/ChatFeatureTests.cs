using Pkshell.Core.Chats;
using Pkshell.Core.Schedule;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

/// <summary>Chat features of the Claude-app kind (DESIGN §16): result cards, edit / answer again, effort, styles, projects.</summary>
public class ChatFeatureTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "pkshell-chatfeat-" + Guid.NewGuid().ToString("N"));
    private readonly ChatStore _store;

    public ChatFeatureTests() { _store = new ChatStore(_root); }

    public void Dispose()
    {
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    /// <summary>A CLI that answers "답 N" in session sN with anchor uN; <see cref="Before"/> runs in its place first.</summary>
    private sealed class FakeCli : IProcessRunner
    {
        public List<ProcessSpec> Calls { get; } = new();
        public Func<ProcessSpec, TextWriter, int?>? Before { get; set; }

        public Task<int> RunAsync(ProcessSpec spec, TextWriter output, CancellationToken ct)
        {
            Calls.Add(spec);
            if (Before?.Invoke(spec, output) is { } exit) return Task.FromResult(exit);
            int n = Calls.Count;
            output.WriteLine($$"""{"type":"system","subtype":"init","session_id":"s{{n}}"}""");
            output.WriteLine($$$"""{"type":"assistant","uuid":"u{{{n}}}","message":{"content":[{"type":"text","text":"답 {{{n}}}"}]}}""");
            output.WriteLine($$"""{"type":"result","subtype":"success","is_error":false,"session_id":"s{{n}}"}""");
            return Task.FromResult(0);
        }
    }

    private static ProcessSpec Spec(ChatTurn t) =>
        new("fake", t.Chat.Engine == ChatEngines.Claude ? ChatRunner.ClaudeArgs(t) : ChatRunner.CodexArgs(t.Chat.SessionId, null, t.Images), t.Folder, t.Prompt);

    private static async Task<ChatLive> Done((ChatRun? Run, int Status, string? Error) started)
    {
        Assert.True(started.Run != null, started.Error);
        var live = started.Run.Snapshot();
        for (int i = 0; i < 100 && live.Running; i++) live = await started.Run.WaitAsync(live.Rev, TimeSpan.FromSeconds(1), CancellationToken.None);
        Assert.False(live.Running);
        return live;
    }

    private static string? After(ProcessSpec s, string flag) => s.Args.ToList().IndexOf(flag) is var i and >= 0 ? s.Args[i + 1] : null;

    private async Task<(ChatRunner Runner, FakeCli Cli, ChatRecord Chat)> TwoTurns(string engine = ChatEngines.Claude)
    {
        var cli = new FakeCli();
        var runner = new ChatRunner(_store, cli, Spec);
        var chat = _store.Create(engine);
        await Done(runner.Start(chat.Id, "첫 질문", null));
        await Done(runner.Start(chat.Id, "둘째 질문", null));
        return (runner, cli, _store.Get(chat.Id)!);
    }

    [Fact]
    public async Task AQuestionSentAgainAfterALostConnectionIsAskedOnce()
    {
        var cli = new FakeCli();
        var runner = new ChatRunner(_store, cli, Spec);
        var chat = _store.Create(ChatEngines.Claude);
        Directory.CreateDirectory(Path.Combine(_store.Folder(chat.Id)!, "files"));
        File.WriteAllText(Path.Combine(_store.Folder(chat.Id)!, "files", "a.jpg"), "x");

        var first = runner.Start(chat.Id, "", ["files/a.jpg"], key: "k1");
        var twin = runner.Start(chat.Id, "", ["files/a.jpg"], key: "k1");
        Assert.Equal(200, twin.Status);
        await Done(first);
        var late = runner.Start(chat.Id, "", ["files/a.jpg"], key: "k1");
        Assert.Equal(200, late.Status);
        Assert.False(late.Run!.Snapshot().Running);
        Assert.Single(cli.Calls);
        Assert.Single(_store.Get(chat.Id)!.Messages, m => m.Role == ChatRoles.User);

        // A picture without words: the AI is told to answer, the user's bubble stays empty.
        Assert.Contains("글 없이 파일만", cli.Calls[0].Stdin);
        Assert.Equal("", _store.Get(chat.Id)!.Messages[0].Text);

        await Done(runner.Start(chat.Id, "또", ["files/a.jpg"], key: "k2"));
        Assert.Equal(2, cli.Calls.Count);
        Assert.DoesNotContain("글 없이 파일만", cli.Calls[1].Stdin);
        Assert.Equal(400, runner.Start(chat.Id, "x", null, key: new string('k', 65)).Status);
    }

    [Fact]
    public async Task EditResumesClaudeAtTheAnswerBeforeAndKeepsTheOldVersion()
    {
        var (runner, cli, chat) = await TwoTurns();
        Assert.Equal(new[] { "u1", "u2" }, chat.Messages.Where(m => m.Role == ChatRoles.Assistant).Select(m => m.Anchor));

        await Done(runner.Start(chat.Id, "고친 질문", null, redo: chat.Messages[2].Id));
        var call = cli.Calls[^1];
        Assert.Equal("s2", After(call, "--resume"));
        Assert.Equal("u1", After(call, "--resume-session-at"));
        Assert.Contains("--fork-session", call.Args);
        Assert.Equal("고친 질문", call.Stdin); // the kept turns are in the session, not repeated
        var now = _store.Get(chat.Id)!;
        Assert.Equal(new[] { "첫 질문", "답 1", "고친 질문", "답 3" }, now.Messages.Select(m => m.Text));
        Assert.Equal("s3", now.SessionId);
        Assert.Null(now.ResumeAt);

        var old = Assert.Single(_store.Versions(chat.Id));
        Assert.Equal("s2", old.SessionId);
        Assert.True(_store.Restore(chat.Id, old.Id));
        now = _store.Get(chat.Id)!;
        Assert.Equal(new[] { "첫 질문", "답 1", "둘째 질문", "답 2" }, now.Messages.Select(m => m.Text));
        Assert.Equal("s2", now.SessionId);
        Assert.Equal("답 3", Assert.Single(_store.Versions(chat.Id)).Messages[^1].Text); // swapped, nothing lost
        Assert.False(_store.Restore(chat.Id, "nothere"));
        // The dropped turns are nowhere the AI can read them.
        Assert.DoesNotContain(Directory.EnumerateFiles(_store.Folder(chat.Id)!, "*", SearchOption.AllDirectories), f => File.ReadAllText(f).Contains("답 3"));
    }

    [Fact]
    public async Task EditingTheFirstQuestionStartsAFreshSessionAndTitle()
    {
        var (runner, cli, chat) = await TwoTurns();
        await Done(runner.Start(chat.Id, "처음부터 다시", null, redo: chat.Messages[0].Id));
        Assert.DoesNotContain("--resume", cli.Calls[^1].Args);
        Assert.Equal("처음부터 다시", cli.Calls[^1].Stdin);
        Assert.Equal("처음부터 다시", _store.Get(chat.Id)!.Title);
    }

    [Fact]
    public async Task CodexAnswersAgainFromTheKeptTranscriptOnly()
    {
        var (runner, cli, chat) = await TwoTurns(ChatEngines.Codex);
        // The fake speaks Claude's stream: give the chat what a Codex run would have saved.
        _store.Update(chat.Id, c =>
        {
            c.SessionId = "t2";
            c.Messages =
            [
                new() { Id = "a", Text = "첫 질문", Files = ["files/a.png"] }, new() { Id = "b", Role = ChatRoles.Assistant, Text = "첫 답" },
                new() { Id = "c", Text = "둘째 질문" }, new() { Id = "d", Role = ChatRoles.Assistant, Text = "둘째 답" },
            ];
            return true;
        });
        await Done(runner.Start(chat.Id, null, null, redo: "c"));
        var call = cli.Calls[^1];
        Assert.DoesNotContain("resume", call.Args);
        Assert.Contains("첫 답", call.Stdin);
        Assert.Contains("files/a.png", call.Stdin);
        Assert.EndsWith("둘째 질문", call.Stdin);
        Assert.DoesNotContain("둘째 답", call.Stdin);
        Assert.StartsWith("<instructions>", call.Stdin);
    }

    [Fact]
    public async Task AFailedResumeFallsBackToTheTranscript()
    {
        var (runner, cli, chat) = await TwoTurns();
        cli.Before = (spec, output) =>
        {
            if (!spec.Args.Contains("--resume-session-at")) return null;
            output.WriteLine("No message found with message.uuid of: u1");
            output.WriteLine("""{"type":"result","subtype":"error_during_execution","is_error":true,"session_id":"junk"}""");
            return 1;
        };
        var live = await Done(runner.Start(chat.Id, "고친 질문", null, redo: chat.Messages[2].Id));
        Assert.Null(live.Error);
        Assert.DoesNotContain("--resume", cli.Calls[^1].Args); // not the failed run's session id either
        Assert.Contains("답 1", cli.Calls[^1].Stdin);
        Assert.DoesNotContain("둘째 질문", cli.Calls[^1].Stdin);
        Assert.Equal("답 4", _store.Get(chat.Id)!.Messages[^1].Text);
    }

    [Fact]
    public async Task RedoOfAMissingQuestionChangesNothing()
    {
        var (runner, _, chat) = await TwoTurns();
        Assert.Equal(400, runner.Start(chat.Id, "x", null, redo: "nope").Status);
        Assert.Equal(400, runner.Start(chat.Id, "x", null, redo: chat.Messages[1].Id).Status); // an answer, not a question
        Assert.Equal(4, _store.Get(chat.Id)!.Messages.Count);
        Assert.Empty(_store.Versions(chat.Id));
    }

    [Fact]
    public void TranscriptKeepsTheLatestWithinTheLimit()
    {
        Assert.Equal("", ChatRunner.Transcript([]));
        var big = new string('x', ChatRunner.MaxTranscriptChars - 100);
        var t = ChatRunner.Transcript(
        [
            new() { Text = "아주 오래된 질문" + new string('y', 200) }, new() { Role = ChatRoles.Assistant, Text = big },
            new() { Role = ChatRoles.Tool, Text = "웹 검색: z" }, new() { Role = ChatRoles.Assistant, Text = "quota", Status = ChatStatuses.Error },
            new() { Text = "최근 질문" },
        ]);
        Assert.Contains("최근 질문", t);
        Assert.Contains("(앞부분 생략)", t);
        Assert.DoesNotContain("아주 오래된", t);
        Assert.DoesNotContain("quota", t);
        Assert.DoesNotContain("웹 검색", t);
    }

    [Fact]
    public async Task ResultCardsAreTheFilesTheAnswerMadeNotTheUsersUploads()
    {
        var chat = _store.Create(ChatEngines.Claude);
        var folder = _store.Folder(chat.Id)!;
        File.WriteAllText(Path.Combine(folder, "files", "old.md"), "1");
        File.WriteAllText(Path.Combine(folder, "files", "same.md"), "1");
        ChatRunner? runner = null;
        var cli = new FakeCli
        {
            Before = (_, _) =>
            {
                File.WriteAllText(Path.Combine(folder, "files", "report.html"), "<p>hi</p>");
                File.WriteAllText(Path.Combine(folder, "files", "old.md"), "changed");
                File.WriteAllText(Path.Combine(folder, "files", "photo.jpg"), "user's");
                runner!.NoteUserFile(Path.Combine(folder, "files", "photo.jpg"));
                Directory.CreateDirectory(Path.Combine(folder, "node_modules"));
                File.WriteAllText(Path.Combine(folder, "node_modules", "x.js"), "x");
                return null;
            },
        };
        ChatRecord? told = null;
        runner = new ChatRunner(_store, cli, Spec, finished: (c, _) => told = c);
        await Done(runner.Start(chat.Id, "보고서", null));
        var answer = _store.Get(chat.Id)!.Messages[^1];
        Assert.Equal(new[] { "files/old.md", "files/report.html" }, answer.Outputs!.Select(o => o.Path).Order());
        Assert.Equal(9, answer.Outputs!.Single(o => o.Path == "files/report.html").Size);
        for (int i = 0; i < 50 && told == null; i++) await Task.Delay(20); // told right after the last live change
        Assert.Equal(chat.Id, told?.Id);
    }

    [Fact]
    public void EffortAndStyleAreAllowlists()
    {
        var c = _store.Create(ChatEngines.Claude);
        Assert.True(_store.SetEffort(c.Id, "xhigh"));
        Assert.Equal("xhigh", ChatEfforts.Effective(_store.Get(c.Id)!));
        Assert.False(_store.SetEffort(c.Id, "ultra"));
        Assert.False(_store.SetEffort(c.Id, "low --bare"));
        Assert.True(_store.SetEffort(c.Id, ""));
        Assert.Null(ChatEfforts.Effective(_store.Get(c.Id)!));
        Assert.True(_store.SetStyle(c.Id, "concise"));
        Assert.False(_store.SetStyle(c.Id, "rude"));
        Assert.All(ChatStyles.All, s => Assert.Equal(s.Id.Length == 0, ChatStyles.Instruction(s.Id) == null));

        var map = ChatModels.ParseCodexEfforts("""
            {"models":[{"slug":"m-1","visibility":"list","supported_reasoning_levels":[{"effort":"low"},{"effort":"ultra"}]},
                       {"slug":"m-2","visibility":"hide","supported_reasoning_levels":[{"effort":"low"}]},{"slug":"m-3","visibility":"list"}]}
            """);
        Assert.Equal(new[] { "low", "ultra" }, map["m-1"]);
        Assert.Empty(map["m-3"]);
        Assert.False(map.ContainsKey("m-2"));
    }

    [Fact]
    public async Task InstructionsReachTheCliThroughAFileOutsideTheChat()
    {
        var projects = new ChatProjects(_root);
        var p = projects.Create("  여행   계획 ")!;
        Assert.Equal("여행 계획", p.Name);
        Assert.True(projects.Update(p.Id, null, "PROJECT-RULE"));
        File.WriteAllText(Path.Combine(projects.FilesFolder(p.Id)!, "ref.md"), "REF");
        Assert.True(_store.SetPersonalInstructions("PERSONAL-RULE"));
        Assert.False(_store.SetPersonalInstructions(new string('x', ChatInstructions.MaxChars + 1)));
        var chat = _store.Create(ChatEngines.Claude, null, p.Id);
        _store.SetStyle(chat.Id, "explain");
        var cli = new FakeCli();
        var runner = new ChatRunner(_store, cli, Spec);
        await Done(runner.Start(chat.Id, "q", null));

        var spec = cli.Calls[0];
        var file = After(spec, "--append-system-prompt-file")!;
        Assert.False(file.StartsWith(_store.Folder(chat.Id)!, StringComparison.OrdinalIgnoreCase));
        var text = File.ReadAllText(file);
        foreach (var part in new[] { "files/", "PERSONAL-RULE", "PROJECT-RULE", "- _project/ref.md", "patient teacher" }) Assert.Contains(part, text);
        Assert.DoesNotContain(spec.Args, a => a.Contains("RULE")); // never on the command line
        Assert.Contains("Edit(_project/**)", File.ReadAllText(After(spec, "--settings")!));
        Assert.Null(_store.Get(chat.Id)!.Messages[^1].Outputs); // the copied reference files are no results
        Assert.Single(_store.List()); // _projects, _run are no chats
        Assert.True(_store.Delete(chat.Id));
        Assert.False(File.Exists(file));
    }

    [Fact]
    public void MirrorFollowsTheProjectAndNeverTouchesTheOriginals()
    {
        var projects = new ChatProjects(_root);
        var p = projects.Create("p")!;
        var src = projects.FilesFolder(p.Id)!;
        Directory.CreateDirectory(Path.Combine(src, "sub"));
        File.WriteAllText(Path.Combine(src, "a.md"), "A");
        File.WriteAllText(Path.Combine(src, "sub", "b.md"), "B");
        File.SetAttributes(Path.Combine(src, "a.md"), FileAttributes.ReadOnly);
        var chat = _store.Folder(_store.Create(ChatEngines.Codex).Id)!;
        Assert.Equal(new[] { "_project/a.md", "_project/sub/b.md" }, projects.Mirror(chat, p.Id));

        // Whatever happens to the copy, the original stays and the next answer sees it again.
        var copy = Path.Combine(chat, "_project");
        File.WriteAllText(Path.Combine(copy, "a.md"), "HACKED");
        File.WriteAllText(Path.Combine(copy, "extra.md"), "x");
        File.Delete(Path.Combine(copy, "sub", "b.md"));
        projects.Mirror(chat, p.Id);
        Assert.Equal("A", File.ReadAllText(Path.Combine(copy, "a.md")));
        Assert.Equal("B", File.ReadAllText(Path.Combine(copy, "sub", "b.md")));
        Assert.False(File.Exists(Path.Combine(copy, "extra.md")));
        Assert.Equal("A", File.ReadAllText(Path.Combine(src, "a.md")));

        File.SetAttributes(Path.Combine(src, "a.md"), FileAttributes.Normal);
        Assert.Empty(projects.Mirror(chat, null)); // moved out of the project
        Assert.False(Directory.Exists(copy));
        projects.Mirror(chat, p.Id);
        Assert.True(projects.Delete(p.Id));
        Assert.Empty(projects.Mirror(chat, p.Id));
        Assert.Null(projects.Get("../x"));
        Assert.Null(projects.Create("  "));
    }

    [Fact]
    public void AChatJsonFromBeforeLoadsUnchanged()
    {
        var folder = Path.Combine(_root, "20261201-120000-ab12");
        Directory.CreateDirectory(folder);
        File.WriteAllText(Path.Combine(folder, "chat.json"), """
            {"id":"20261201-120000-ab12","title":"옛 챗","engine":"claude","created":"c","updated":"u","pinned":false,"sessionId":"s","model":"opus",
             "messages":[{"id":"a","role":"user","text":"q","time":"t","status":null,"files":null},{"id":"b","role":"assistant","text":"a","time":"t","model":"opus"}]}
            """);
        var c = _store.Get("20261201-120000-ab12")!;
        Assert.Equal(("옛 챗", "s", 2), (c.Title, c.SessionId, c.Messages.Count));
        Assert.Null(ChatEfforts.Effective(c));
        Assert.Empty(_store.Versions(c.Id));
        // Editing after an answer from before has no point to resume at: the transcript is used.
        _store.Update(c.Id, x => { x.Messages.Add(new ChatMessage { Id = "c", Text = "q2" }); return true; });
        Assert.NotNull(_store.CutBefore(c.Id, "c"));
        Assert.Null(_store.Get(c.Id)!.SessionId);
    }

    [Fact]
    public void ClaudeThinkingIsAStatusNotText()
    {
        var run = new ChatRun();
        var p = new ClaudeStreamParser("f");
        foreach (var e in p.Parse("""{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}}""")) run.Apply(e);
        Assert.True(run.Snapshot().Thinking);
        Assert.Empty(run.Snapshot().Parts);
        foreach (var e in p.Parse("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"답"}}}""")) run.Apply(e);
        Assert.False(run.Snapshot().Thinking);
    }

    [Fact]
    public async Task EventsNotWantedDoNotEndTheWait()
    {
        var log = new AgentEventLog();
        log.Add(new AgentEventDto { SessionId = "chat-1" });
        var sw = System.Diagnostics.Stopwatch.StartNew();
        Assert.Empty(await log.WaitAfterAsync(0, TimeSpan.FromMilliseconds(300), CancellationToken.None, e => e.SessionId != "chat-1"));
        Assert.True(sw.ElapsedMilliseconds >= 250);
        Assert.Single(await log.WaitAfterAsync(0, TimeSpan.FromSeconds(5), CancellationToken.None));
    }
}
