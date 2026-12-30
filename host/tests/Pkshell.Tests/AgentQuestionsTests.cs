using System.Diagnostics;
using System.Text;
using System.Text.Json;
using Pkshell.Core.Auth;
using Pkshell.Core.Projects;

namespace Pkshell.Tests;

/// <summary>내 질문: everything the person typed in a transcript and nothing else.</summary>
public sealed class AgentQuestionsTests : IDisposable
{
    private static readonly TimeSpan Plenty = TimeSpan.FromSeconds(60);
    private readonly string _dir = Directory.CreateTempSubdirectory("pkquestions").FullName;
    private readonly AgentQuestions _questions = new();
    public void Dispose() { try { Directory.Delete(_dir, true); } catch (IOException) { } }

    private static string J(object o) => JsonSerializer.Serialize(o);
    private static object Human => new { kind = "human" };

    private static string Typed(string text, string? uuid = null, string time = "2026-01-01T00:00:00.000Z") =>
        J(new { type = "user", uuid = uuid ?? Guid.NewGuid().ToString(), timestamp = time, origin = Human, promptSource = "typed", message = new { role = "user", content = text } });

    private static string Queued(object prompt, object? origin = null, string mode = "prompt", bool isMeta = false) =>
        J(new { type = "attachment", uuid = Guid.NewGuid().ToString(), timestamp = "2026-01-01T01:00:00.000Z",
            attachment = new { type = "queued_command", prompt, commandMode = mode, origin = origin ?? Human, isMeta } });

    private TranscriptRef Write(ChatFormat format, string name, params string[] lines)
    {
        var p = Path.Combine(_dir, name + ".jsonl");
        File.WriteAllText(p, string.Concat(lines.Select(l => l + "\n")));
        return new TranscriptRef(p, name, format);
    }

    private List<AgentQuestion> All(TranscriptRef t)
    {
        var list = _questions.Read(t, Plenty);
        Assert.True(list.Done);
        return list.Questions;
    }

    [Fact]
    public void ClaudeListsOnlyWhatThePersonTyped()
    {
        var t = Write(ChatFormat.Claude, "a",
            Typed("first question"),
            J(new { type = "assistant", message = new { content = new object[] { new { type = "text", text = "answer" } } } }),
            J(new { type = "user", message = new { content = new object[] { new { type = "tool_result", tool_use_id = "t", content = "output" } } } }),
            J(new { type = "user", isMeta = true, message = new { content = "expanded skill text" } }),
            J(new { type = "user", isSidechain = true, message = new { content = "sub-agent prompt" } }),
            J(new { type = "user", isCompactSummary = true, message = new { content = "This session is being continued from a previous conversation" } }),
            J(new { type = "user", message = new { content = "This session is being continued from a previous conversation that ran out of context." } }),
            J(new { type = "user", rowSource = "recorded", message = new { content = "Another Claude session sent a message:\nhi" } }),
            J(new { type = "user", message = new { content = "Another Claude session sent a message:\nhi" } }),
            J(new { type = "user", rowSource = "hook", message = new { content = "hook says no" } }),
            J(new { type = "user", origin = new { kind = "peer" }, message = new { content = "from another session" } }),
            J(new { type = "user", origin = new { kind = "task-notification" }, message = new { content = "<task-notification>x</task-notification>" } }),
            J(new { type = "user", message = new { content = "<system-reminder>x</system-reminder>" } }),
            J(new { type = "user", message = new { content = "<local-command-stdout>ok</local-command-stdout>" } }),
            J(new { type = "user", message = new { content = new object[] { new { type = "text", text = "[Request interrupted by user]" } } } }),
            J(new { type = "user", message = new { content = "<command-message>review</command-message>\n<command-name>/review</command-name>\n<command-args>src all</command-args>" } }),
            J(new { type = "user", message = new { content = "<bash-input>git status</bash-input>" } }),
            J(new { type = "queue-operation", operation = "enqueue", content = "typed while busy" }),
            Queued("typed while busy"),
            Queued("<task-notification>x</task-notification>", new { kind = "task-notification" }, "task-notification"),
            Queued("from a peer", new { kind = "peer" }, isMeta: true),
            J(new { type = "user", origin = Human, message = new { content = new object[] { new { type = "text", text = "look [Image #1]" }, new { type = "image", source = new { data = "AAAA" } } } } }),
            J(new { type = "user", origin = Human, message = new { content = new object[] { new { type = "image", source = new { data = "AAAA" } } } } }),
            Typed("<pasted_content id=\"a1\">\nlog line\n</pasted_content>\nwhat is this?"),
            "{\"type\":\"user\",\"message\":{\"content\":\"torn");

        var q = All(t);
        Assert.Equal(new[] { "first question", "/review src all", "! git status", "typed while busy", "look [Image #1]", "", "log line\n\nwhat is this?" },
            q.Select(x => x.Text.Replace("log line\nwhat", "log line\n\nwhat")).ToArray());
        Assert.Equal(new[] { 0, 0, 0, 0, 1, 1, 0 }, q.Select(x => x.Images).ToArray());
        Assert.All(q, x => Assert.False(x.Earlier));
        // The same ids as the chat view: the phone goes to them there.
        var shown = AgentChat.Read(t.Path, t.Format, 0).Messages.Where(m => m.Role == "user").Select(m => m.Id);
        Assert.Equal(shown, q.Select(x => x.Id));
    }

    [Fact]
    public void CodexListsOnlyWhatThePersonTyped()
    {
        static string Item(object item, string time) => J(new { timestamp = time, type = "event_msg", payload = new { type = "item_completed", item } });
        var t = Write(ChatFormat.Codex, "rollout-x",
            J(new { type = "session_meta", payload = new { cwd = @"C:\p" } }),
            J(new { type = "response_item", payload = new { type = "message", role = "user", content = new[] { new { type = "input_text", text = "<environment_context>" } } } }),
            Item(new { type = "UserMessage", content = new object[] { new { type = "text", text = "make it" }, new { type = "local_image", path = "x.png" } } }, "2026-01-01T00:00:00Z"),
            J(new { timestamp = "2026-01-01T00:00:01Z", type = "event_msg", payload = new { type = "user_message", message = "only once" } }),
            Item(new { type = "UserMessage", content = new object[] { new { type = "text", text = "only once" } } }, "2026-01-01T00:00:01.200Z"),
            Item(new { type = "UserMessage", content = new object[] { new { type = "text", text = "<turn_aborted>x" } } }, "2026-01-01T00:00:02Z"),
            Item(new { type = "AgentMessage", content = new object[] { new { type = "Text", text = "\"UserMessage\" is a word" } } }, "2026-01-01T00:00:03Z"),
            Item(new { type = "UserMessage", content = new object[] { new { type = "text", text = "only once" } } }, "2026-01-01T00:10:00Z"));
        var q = All(t);
        Assert.Equal(new[] { "make it", "only once", "only once" }, q.Select(x => x.Text).ToArray());
        Assert.Equal(1, q[0].Images);
    }

    [Fact]
    public void ReadsWhatWasAppendedAndStartsOverForAnotherFile()
    {
        var t = Write(ChatFormat.Claude, "a", Typed("one"));
        Assert.Equal(new[] { "one" }, All(t).Select(q => q.Text));
        var line = Typed("two");
        File.AppendAllText(t.Path, line[..20]);
        Assert.Single(All(t)); // a line still being written
        File.AppendAllText(t.Path, line[20..] + "\n");
        Assert.Equal(new[] { "one", "two" }, All(t).Select(q => q.Text));
        File.WriteAllText(t.Path, Typed("new") + "\n");
        Assert.Equal(new[] { "new" }, All(t).Select(q => q.Text));
    }

    [Fact]
    public void AContinuedConversationBringsWhatItHasNoCopyOf()
    {
        const string old = "11111111-1111-1111-1111-111111111111", now = "22222222-2222-2222-2222-222222222222", cleared = "33333333-3333-3333-3333-333333333333";
        Write(ChatFormat.Claude, old, Typed("copied", "u1"), Typed("not copied", "u2"),
            J(new { type = "continued-in", sessionId = old, continuedInSessionId = now }), Typed("after the fork", "u3"));
        Write(ChatFormat.Claude, cleared, Typed("before /clear"));
        var t = Write(ChatFormat.Claude, now, Typed("copied", "u1"),
            J(new { type = "derived-from", sessions = new object[] { new { id = cleared, via = "clear" }, new { id = old, via = "fork" }, new { id = now, via = "resume" } } }),
            Typed("mine"));
        Assert.Equal(new[] { ("not copied", true), ("copied", false), ("mine", false) }, All(t).Select(q => (q.Text, q.Earlier)));
        Assert.Equal(3, All(t).Count); // again, from memory
    }

    [Fact]
    public void AForkTheOtherConversationDoesNotConfirmIsLeftOut()
    {
        const string old = "11111111-1111-1111-1111-111111111111";
        Write(ChatFormat.Claude, old, Typed("another conversation"));
        var t = Write(ChatFormat.Claude, "22222222-2222-2222-2222-222222222222",
            J(new { type = "derived-from", sessions = new object[] { new { id = old, via = "fork" } } }), Typed("mine"));
        Assert.Equal(new[] { "mine" }, All(t).Select(q => q.Text));
    }

    [Fact]
    public void ALongConversationIsReadInPartsAndFast()
    {
        var path = Path.Combine(_dir, "big.jsonl");
        var tool = Encoding.UTF8.GetBytes(J(new { type = "user", message = new { content = new object[] { new { type = "tool_result", content = new string('x', 200_000) } } } }) + "\n");
        using (var fs = File.Create(path))
        {
            for (int i = 0; i < 600; i++) // about 120 MB
            {
                if (i % 6 == 0) fs.Write(Encoding.UTF8.GetBytes(Typed("question " + i) + "\n"));
                fs.Write(tool);
            }
            fs.Write(Encoding.UTF8.GetBytes(J(new { type = "user", message = new { content = new object[] { new { type = "text", text = "big picture" }, new { type = "image", source = new { data = new string('A', 9 << 20) } } } } }) + "\n"));
        }
        var t = new TranscriptRef(path, "big", ChatFormat.Claude);
        Assert.False(_questions.Read(t, TimeSpan.Zero).Done);
        var clock = Stopwatch.StartNew();
        QuestionList list;
        int calls = 0;
        do { list = _questions.Read(t, TimeSpan.FromMilliseconds(20)); Assert.True(++calls < 10_000); } while (!list.Done);
        Assert.Equal(101, list.Questions.Count);
        Assert.Equal("question 0", list.Questions[0].Text);
        Assert.Equal(1, list.Questions[^1].Images);
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(15), $"took {clock.Elapsed}");
        clock.Restart();
        Assert.Equal(101, All(t).Count);
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(1), $"again took {clock.Elapsed}");
    }

    [Fact]
    public void OlderMessagesComeBackPageByPageWithoutGapsOrRepeats()
    {
        var lines = Enumerable.Range(0, 250).SelectMany(i => new[]
        {
            Typed("q" + i),
            J(new { type = "assistant", message = new { content = new object[] { new { type = "text", text = "a" + i }, new { type = "tool_use", name = "Read", input = new { file_path = "f" + i } } } } }),
            J(new { type = "system", filler = new string('z', i % 40 == 0 ? 9000 : 10) }), // longer than a window
        }).ToArray();
        var t = Write(ChatFormat.Claude, "a", lines);
        var all = AgentChat.Read(t.Path, t.Format, 0).Messages;
        Assert.Equal(750, all.Count);
        foreach (int window in new[] { 1000, 4096, 1 << 20 })
        {
            var got = new List<ChatMessage>();
            long at = new FileInfo(t.Path).Length;
            while (at > 0)
            {
                var older = AgentChat.ReadBefore(t.Path, t.Format, at, 40, window);
                Assert.True(older.Start < at);
                got.InsertRange(0, older.Messages);
                at = older.Start;
            }
            Assert.Equal(all.Select(m => m.Id), got.Select(m => m.Id));
        }
        // From a message's own place: what is above it, the message itself comes with a read from there.
        long place = long.Parse(all[300].Id.Split('.')[0]);
        Assert.Equal(all[299].Id, AgentChat.ReadBefore(t.Path, t.Format, place).Messages[^1].Id);
        Assert.Equal(all[300].Id, AgentChat.Read(t.Path, t.Format, place).Messages[0].Id);
        Assert.Equal(0, AgentChat.ReadBefore(t.Path, t.Format, 0).Start);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void GuestsAreRefused(bool readOnly) =>
        Assert.False(ShareAccess.Allows("GET", "/api/sessions/s1/questions", "s1", readOnly));
}
