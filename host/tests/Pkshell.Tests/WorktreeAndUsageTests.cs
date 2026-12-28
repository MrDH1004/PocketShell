using System.Text.Json;
using Pkshell.Core.Files;
using Pkshell.Core.Projects;

namespace Pkshell.Tests;

public class WorktreeTests
{
    /// <summary>Records git calls and answers from a script (first matching prefix).</summary>
    private sealed class FakeGit : IGitRunner
    {
        public readonly List<(string Dir, string Args)> Calls = new();
        public readonly List<(string Prefix, GitRun Result)> Script = new();

        public GitRun Run(string dir, params string[] args)
        {
            var joined = string.Join(' ', args);
            Calls.Add((dir, joined));
            foreach (var (prefix, result) in Script)
                if (joined.StartsWith(prefix, StringComparison.Ordinal)) return result;
            return new GitRun(0, "", "");
        }
    }

    private static string Temp(string tag)
    {
        var d = Path.Combine(Path.GetTempPath(), $"pkshell-{tag}-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(d);
        return d;
    }

    [Theory]
    [InlineData("fix-login", "fix-login")]
    [InlineData("  Fix Login Bug ", "fix-login-bug")]
    [InlineData("v2.1_api", "v2.1_api")]
    public void SlugNormalizesValidNames(string input, string expected)
    {
        var (slug, why) = GitWorktrees.Slug(input);
        Assert.Null(why);
        Assert.Equal(expected, slug);
    }

    [Theory]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("로그인")]
    [InlineData("-leading")]
    [InlineData("a..b")]
    [InlineData("trailing.")]
    [InlineData("name.lock")]
    [InlineData("has/slash")]
    [InlineData("tilde~1")]
    [InlineData("colon:x")]
    public void SlugRejectsUnsafeNames(string input)
    {
        var (slug, why) = GitWorktrees.Slug(input);
        Assert.Null(slug);
        Assert.False(string.IsNullOrEmpty(why));
    }

    [Fact]
    public void SlugRejectsTooLong() => Assert.Null(GitWorktrees.Slug(new string('a', GitWorktrees.MaxSlug + 1)).Slug);

    [Fact]
    public void WorktreePathIsASiblingNamedAfterTheRepo()
    {
        Assert.Equal(@"E:\AIWork\UTIL\PocketShell-fix-login", GitWorktrees.WorktreePath(@"E:\AIWork\UTIL\PocketShell\", "fix-login"));
    }

    [Fact]
    public void AddRunsWorktreeAddFromHeadBesideTheMainCheckout()
    {
        var tmp = Temp("wt");
        try
        {
            var main = Path.Combine(tmp, "repo");
            var sub = Directory.CreateDirectory(Path.Combine(main, "src")).FullName;
            var git = new FakeGit();
            git.Script.Add(("rev-parse --path-format=absolute --git-common-dir", new GitRun(0, main.Replace('\\', '/') + "/.git\n", "")));
            git.Script.Add(("rev-parse --verify -q HEAD", new GitRun(0, "abc\n", "")));
            var path = GitWorktrees.Add(git, sub, "task-1", _ => false);
            Assert.Equal(Path.Combine(tmp, "repo-task-1"), path);
            var add = Assert.Single(git.Calls, c => c.Args.StartsWith("worktree", StringComparison.Ordinal));
            Assert.Equal(sub, add.Dir); // HEAD of the folder the person picked
            Assert.Equal($"worktree add -b task-1 {path} HEAD", add.Args);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public void AddRefusesAnExistingFolderBeforeRunningGit()
    {
        var tmp = Temp("wt");
        try
        {
            var git = new FakeGit();
            git.Script.Add(("rev-parse --path-format=absolute --git-common-dir", new GitRun(0, Path.Combine(tmp, "repo", ".git"), "")));
            var ex = Assert.Throws<WorktreeException>(() => GitWorktrees.Add(git, tmp, "x", _ => true));
            Assert.Equal(409, ex.Status);
            Assert.DoesNotContain(git.Calls, c => c.Args.StartsWith("worktree", StringComparison.Ordinal));
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public void AddPassesGitsErrorOn()
    {
        var tmp = Temp("wt");
        try
        {
            var git = new FakeGit();
            git.Script.Add(("rev-parse --path-format=absolute --git-common-dir", new GitRun(0, Path.Combine(tmp, "repo", ".git"), "")));
            git.Script.Add(("worktree add", new GitRun(128, "", "fatal: a branch named 'x' already exists\n")));
            var ex = Assert.Throws<WorktreeException>(() => GitWorktrees.Add(git, tmp, "x", _ => false));
            Assert.Equal(409, ex.Status);
            Assert.Contains("a branch named 'x' already exists", ex.Message);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public void AddOutsideARepositoryIs400()
    {
        var tmp = Temp("wt");
        try
        {
            var git = new FakeGit();
            git.Script.Add(("rev-parse", new GitRun(128, "", "fatal: not a git repository")));
            Assert.Equal(400, Assert.Throws<WorktreeException>(() => GitWorktrees.Add(git, tmp, "x", _ => false)).Status);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public void RemoveRunsInTheMainCheckoutWithoutForce()
    {
        var git = new FakeGit();
        git.Script.Add(("rev-parse --path-format=absolute --git-common-dir", new GitRun(0, "C:/r/repo/.git", "")));
        git.Script.Add(("worktree remove", new GitRun(128, "", "fatal: 'C:/r/repo-x' contains modified or untracked files, use --force to delete it")));
        var ex = Assert.Throws<WorktreeException>(() => GitWorktrees.Remove(git, @"C:\r\repo-x"));
        Assert.Equal(409, ex.Status);
        Assert.Contains("modified or untracked", ex.Message);
        var rm = Assert.Single(git.Calls, c => c.Args.StartsWith("worktree", StringComparison.Ordinal));
        Assert.Equal(@"C:\r\repo", rm.Dir);
        Assert.Equal(@"worktree remove C:\r\repo-x", rm.Args);
        Assert.DoesNotContain("--force", rm.Args);
        Assert.DoesNotContain(git.Calls, c => c.Args.StartsWith("branch", StringComparison.Ordinal));
    }

    [Theory]
    [InlineData("ref: refs/heads/main\n", "main")]
    [InlineData("ref: refs/heads/feature/x", "feature/x")]
    [InlineData("0123456789abcdef0123456789abcdef01234567\n", "0123456")]
    [InlineData("garbage", null)]
    public void ParseHead(string text, string? expected) => Assert.Equal(expected, GitWorktrees.ParseHead(text));

    [Fact]
    public void HeadReadsMainCheckoutsAndLinkedWorktrees()
    {
        var tmp = Temp("head");
        try
        {
            // Main checkout: .git folder.
            var main = Path.Combine(tmp, "repo");
            var gitDir = Directory.CreateDirectory(Path.Combine(main, ".git")).FullName;
            File.WriteAllText(Path.Combine(gitDir, "HEAD"), "ref: refs/heads/main\n");
            var deep = Directory.CreateDirectory(Path.Combine(main, "a", "b")).FullName;
            var h = GitWorktrees.Head(deep);
            Assert.NotNull(h);
            Assert.Equal("main", h.Branch);
            Assert.False(h.Worktree);
            Assert.Equal(main, h.Top);

            // Linked worktree: .git file → .git\worktrees\<name> with commondir.
            var wtGit = Directory.CreateDirectory(Path.Combine(gitDir, "worktrees", "repo-x")).FullName;
            File.WriteAllText(Path.Combine(wtGit, "HEAD"), "ref: refs/heads/x\n");
            File.WriteAllText(Path.Combine(wtGit, "commondir"), "../..\n");
            var wt = Directory.CreateDirectory(Path.Combine(tmp, "repo-x")).FullName;
            File.WriteAllText(Path.Combine(wt, ".git"), "gitdir: " + wtGit.Replace('\\', '/') + "\n");
            var w = GitWorktrees.Head(wt);
            Assert.NotNull(w);
            Assert.Equal("x", w.Branch);
            Assert.True(w.Worktree);

            // Submodule: .git file without commondir is not a worktree.
            var modGit = Directory.CreateDirectory(Path.Combine(gitDir, "modules", "lib")).FullName;
            File.WriteAllText(Path.Combine(modGit, "HEAD"), "ref: refs/heads/dev\n");
            var lib = Directory.CreateDirectory(Path.Combine(main, "lib")).FullName;
            File.WriteAllText(Path.Combine(lib, ".git"), "gitdir: ../.git/modules/lib\n");
            var m = GitWorktrees.Head(lib);
            Assert.NotNull(m);
            Assert.Equal("dev", m.Branch);
            Assert.False(m.Worktree);

            Assert.Null(GitWorktrees.Head(Path.Combine(tmp, "missing")));
        }
        finally { Directory.Delete(tmp, true); }
    }
}

public class AgentUsageTests
{
    private static readonly DateTime Now = new(2026, 12, 26, 7, 30, 0, DateTimeKind.Utc);

    private static ClaudeUsageEntry E(DateTime t, long output, string? key = null, long cacheRead = 0) =>
        new(t, key, 1, output, 0, cacheRead);

    private static string AssistantLine(DateTime t, string msg, string req, int input, int output, int cacheWrite = 0, int cacheRead = 0) =>
        JsonSerializer.Serialize(new
        {
            type = "assistant",
            timestamp = t.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'"),
            requestId = req,
            message = new
            {
                id = msg, model = "test-model", content = new[] { new { type = "text", text = "synthetic" } },
                usage = new { input_tokens = input, output_tokens = output, cache_creation_input_tokens = cacheWrite, cache_read_input_tokens = cacheRead },
            },
        });

    [Fact]
    public void ParsesAssistantUsageAndIgnoresOtherLines()
    {
        Assert.True(ClaudeUsageScanner.TryParseClaude(AssistantLine(Now, "m1", "r1", 3, 40, 500, 7000), out var e));
        Assert.NotNull(e);
        Assert.Equal(Now, e.Time);
        Assert.Equal("m1:r1", e.Key);
        Assert.Equal((3, 40, 500, 7000), (e.Input, e.Output, e.CacheWrite, e.CacheRead));
        Assert.False(ClaudeUsageScanner.TryParseClaude(JsonSerializer.Serialize(new { type = "user", message = new { content = "usage" } }), out _));
        Assert.False(ClaudeUsageScanner.TryParseClaude("{\"type\":\"assistant\",\"usage\":", out _));
    }

    [Fact]
    public void DuplicateMessageLinesCountOnce()
    {
        var s = ClaudeUsageScanner.Summarize(new[] { E(Now.AddMinutes(-5), 100, "a:1"), E(Now.AddMinutes(-4), 100, "a:1"), E(Now.AddMinutes(-3), 50, "b:1") },
            Now, Now.Date);
        Assert.NotNull(s);
        Assert.Equal(150, s.Today.Output);
    }

    [Fact]
    public void TodayStartsAtLocalMidnight()
    {
        var midnight = new DateTime(2026, 12, 25, 15, 0, 0, DateTimeKind.Utc); // 00:00 KST
        var s = ClaudeUsageScanner.Summarize(new[] { E(midnight.AddMinutes(-1), 1000), E(midnight.AddMinutes(1), 10) }, Now, midnight);
        Assert.NotNull(s);
        Assert.Equal(10, s.Today.Output);
    }

    [Fact]
    public void WindowStartsAtTheHourOfTheFirstMessageAndEndsFiveHoursLater()
    {
        var s = ClaudeUsageScanner.Summarize(new[] { E(Now.AddHours(-2).AddMinutes(-10), 5), E(Now.AddMinutes(-1), 7) }, Now, Now.Date);
        Assert.NotNull(s);
        var w = s.Window;
        Assert.NotNull(w);
        Assert.Equal("2026-12-26T05:00:00.000Z", w.Start); // 05:20 floored
        Assert.Equal("2026-12-26T10:00:00.000Z", w.End);
        Assert.Equal(12, w.Tokens.Output);
    }

    [Fact]
    public void AMessageAfterTheBlockEndOpensANewBlock()
    {
        // 00:10 → block 00:00–05:00; 05:20 is after it → new block at 05:00 (that hour is not inside the old block).
        var entries = new[] { E(new DateTime(2026, 12, 26, 0, 10, 0, DateTimeKind.Utc), 100), E(new DateTime(2026, 12, 26, 5, 20, 0, DateTimeKind.Utc), 3) };
        var w = ClaudeUsageScanner.Summarize(entries, Now, Now.Date)?.Window;
        Assert.NotNull(w);
        Assert.Equal("2026-12-26T05:00:00.000Z", w.Start);
        Assert.Equal(3, w.Tokens.Output);
    }

    [Fact]
    public void BlocksChainWhileUseContinues()
    {
        // 20:10 → block 20:00–01:00; 01:30 is past it → 01:00–06:00; 06:01 → 06:00–11:00 (the active one at 07:30).
        var a = new DateTime(2026, 12, 25, 20, 0, 0, DateTimeKind.Utc);
        var entries = new[] { E(a.AddMinutes(10), 1), E(a.AddHours(5).AddMinutes(30), 2), E(a.AddHours(10).AddMinutes(1), 4) };
        var w = ClaudeUsageScanner.Summarize(entries, Now, Now.Date)?.Window;
        Assert.NotNull(w);
        Assert.Equal("2026-12-26T06:00:00.000Z", w.Start);
        Assert.Equal("2026-12-26T11:00:00.000Z", w.End);
        Assert.Equal(4, w.Tokens.Output);
    }

    [Fact]
    public void NoWindowAfterTheBlockEnds()
    {
        var s = ClaudeUsageScanner.Summarize(new[] { E(Now.AddHours(-6), 9) }, Now, Now.Date);
        Assert.NotNull(s); // today still has tokens
        Assert.Null(s.Window);
        Assert.Null(ClaudeUsageScanner.Summarize(new[] { E(Now.AddHours(-26), 9) }, Now, Now.Date));
        Assert.Null(ClaudeUsageScanner.Summarize(Array.Empty<ClaudeUsageEntry>(), Now, Now.Date));
    }

    [Fact]
    public void ScannerReadsRecentEntriesAndThenOnlyAppendedLines()
    {
        var tmp = Path.Combine(Path.GetTempPath(), "pkshell-usage-" + Guid.NewGuid().ToString("N"));
        var dir = Directory.CreateDirectory(Path.Combine(tmp, "projects", "C--proj")).FullName;
        try
        {
            var f = Path.Combine(dir, "s.jsonl");
            var now = DateTime.UtcNow;
            var lines = new List<string>
            {
                AssistantLine(now.AddHours(-40), "old", "r", 1, 1000), // before the lookback
                JsonSerializer.Serialize(new { type = "user", message = new { content = new string('x', 5000) } }),
                AssistantLine(now.AddHours(-1), "m1", "r1", 1, 10),
                AssistantLine(now.AddHours(-1), "m1", "r1", 1, 10), // same message, another content block
            };
            File.WriteAllText(f, string.Join("\n", lines) + "\n");
            var sc = new ClaudeUsageScanner();
            var first = sc.Scan(tmp, now);
            Assert.Equal(2, first.Count);
            Assert.Equal(10, ClaudeUsageScanner.Summarize(first, now, now.AddHours(-12))?.Today.Output);

            // Appended: one complete line and one still being written.
            File.AppendAllText(f, AssistantLine(now.AddMinutes(-1), "m2", "r2", 1, 5) + "\n" + "{\"type\":\"assistant\",\"usa");
            var second = sc.Scan(tmp, now);
            Assert.Equal(3, second.Count);
            Assert.True(sc.LastBytesRead < 2000);
            Assert.Equal(15, ClaudeUsageScanner.Summarize(second, now, now.AddHours(-12))?.Today.Output);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public void ScannerSkipsFilesNotWrittenRecently()
    {
        var tmp = Path.Combine(Path.GetTempPath(), "pkshell-usage-" + Guid.NewGuid().ToString("N"));
        var dir = Directory.CreateDirectory(Path.Combine(tmp, "projects", "C--proj")).FullName;
        try
        {
            var f = Path.Combine(dir, "s.jsonl");
            File.WriteAllText(f, AssistantLine(DateTime.UtcNow, "m", "r", 1, 1) + "\n");
            File.SetLastWriteTimeUtc(f, DateTime.UtcNow.AddDays(-3));
            var sc = new ClaudeUsageScanner();
            Assert.Empty(sc.Scan(tmp, DateTime.UtcNow));
            Assert.Equal(0, sc.LastBytesRead);
        }
        finally { Directory.Delete(tmp, true); }
    }

    private static string TokenCount(object? rateLimits) => JsonSerializer.Serialize(new
    {
        timestamp = "2026-12-26T07:00:00.000Z",
        type = "event_msg",
        payload = new { type = "token_count", info = new { total_token_usage = new { input_tokens = 10 } }, rate_limits = rateLimits },
    });

    [Fact]
    public void CodexRateLimitsParsePrimaryAndSecondary()
    {
        var reset1 = new DateTimeOffset(Now.AddHours(2)).ToUnixTimeSeconds();
        var reset2 = new DateTimeOffset(Now.AddDays(3)).ToUnixTimeSeconds();
        var line = TokenCount(new
        {
            limit_id = "codex",
            primary = new { used_percent = 34.0, window_minutes = 300, resets_at = reset1 },
            secondary = new { used_percent = 12.5, window_minutes = 10080, resets_at = reset2 },
            plan_type = "plus",
        });
        var d = CodexUsage.ParseRateLimits(line, Now);
        Assert.NotNull(d);
        Assert.Equal("plus", d.Plan);
        Assert.Equal("2026-12-26T07:00:00.000Z", d.At);
        Assert.Equal(2, d.Limits.Count);
        Assert.Equal(("primary", 34.0, 300), (d.Limits[0].Name, d.Limits[0].UsedPercent, d.Limits[0].WindowMinutes));
        Assert.Equal(("secondary", 12.5, 10080), (d.Limits[1].Name, d.Limits[1].UsedPercent, d.Limits[1].WindowMinutes));
        Assert.Equal("2026-12-26T09:30:00.000Z", d.Limits[0].ResetsAt);
    }

    [Fact]
    public void CodexShowsAWindowAlreadyResetAsZeroAndSkipsNullSecondary()
    {
        var line = TokenCount(new
        {
            primary = new { used_percent = 95.0, window_minutes = 10080, resets_at = new DateTimeOffset(Now.AddMinutes(-1)).ToUnixTimeSeconds() },
            secondary = (object?)null,
        });
        var d = CodexUsage.ParseRateLimits(line, Now);
        Assert.NotNull(d);
        var l = Assert.Single(d.Limits);
        Assert.Equal((0.0, 10080, (string?)null), (l.UsedPercent, l.WindowMinutes, l.ResetsAt));
        Assert.Equal("rollout", d.Source);
    }

    // The shape of GET https://chatgpt.com/backend-api/wham/usage (ids and credit fields left out; no real values).
    private static string WhamUsage(long reset, string secondary = "null") => $$"""
        {"user_id":"user-test","account_id":"acct-test","plan_type":"pro",
         "rate_limit":{"allowed":true,"limit_reached":false,
          "primary_window":{"used_percent":4,"limit_window_seconds":604800,"reset_after_seconds":553283,"reset_at":{{reset}}},
          "secondary_window":{{secondary}}},
         "code_review_rate_limit":null,"additional_rate_limits":null,"credits":{"has_credits":false},"rate_limit_reached_type":null}
        """;

    [Fact]
    public void CodexLiveResponseParses()
    {
        long reset = new DateTimeOffset(Now.AddDays(6)).ToUnixTimeSeconds();
        long reset5h = new DateTimeOffset(Now.AddHours(2)).ToUnixTimeSeconds();
        var d = CodexLiveUsage.Parse(WhamUsage(reset, $$"""{"used_percent":37,"limit_window_seconds":18000,"reset_after_seconds":7200,"reset_at":{{reset5h}}}"""), Now);
        Assert.NotNull(d);
        Assert.Equal(("pro", "live"), (d.Plan, d.Source));
        Assert.Equal(2, d.Limits.Count);
        Assert.Equal(("primary", 4.0, 10080), (d.Limits[0].Name, d.Limits[0].UsedPercent, d.Limits[0].WindowMinutes));
        Assert.Equal(Pkshell.Core.Util.Ids.IsoUtc(DateTimeOffset.FromUnixTimeSeconds(reset).UtcDateTime), d.Limits[0].ResetsAt);
        Assert.Equal(("secondary", 37.0, 300), (d.Limits[1].Name, d.Limits[1].UsedPercent, d.Limits[1].WindowMinutes));
    }

    [Fact]
    public void CodexLiveOddResponsesAreNull()
    {
        Assert.Null(CodexLiveUsage.Parse("""{"plan_type":"free","rate_limit":null}""", Now));
        Assert.Null(CodexLiveUsage.Parse("""{"plan_type":"pro","rate_limit":{"primary_window":null,"secondary_window":null}}""", Now));
        Assert.Null(CodexLiveUsage.Parse("""{"detail":"Unauthorized"}""", Now));
        Assert.Null(CodexLiveUsage.Parse("<html>", Now));
    }

    private sealed class FakeHandler(Func<HttpRequestMessage, HttpResponseMessage> respond) : HttpMessageHandler
    {
        public int Calls;
        public HttpRequestMessage? LastRequest;
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            Calls++;
            LastRequest = request;
            return Task.FromResult(respond(request));
        }
    }

    private static string CodexDirWithRollout(string tmp, double percent)
    {
        var dir = Directory.CreateDirectory(Path.Combine(tmp, "sessions", "2026", "12", "24")).FullName;
        long reset = new DateTimeOffset(DateTime.UtcNow.AddDays(2)).ToUnixTimeSeconds();
        File.WriteAllLines(Path.Combine(dir, "rollout-a.jsonl"), new[] { TokenCount(new { primary = new { used_percent = percent, window_minutes = 10080, resets_at = reset } }) });
        return tmp;
    }

    private static void WriteAuth(string codexDir, string json) => File.WriteAllText(Path.Combine(codexDir, "auth.json"), json);

    [Fact]
    public async Task CodexLiveIsUsedWithTheLoginHeaders()
    {
        var tmp = Path.Combine(Path.GetTempPath(), "pkshell-codexlive-" + Guid.NewGuid().ToString("N"));
        try
        {
            CodexDirWithRollout(tmp, 77);
            WriteAuth(tmp, """{"auth_mode":"chatgpt","OPENAI_API_KEY":null,"tokens":{"id_token":"x","access_token":"test-access","refresh_token":"r","account_id":"acct-test"}}""");
            long reset = new DateTimeOffset(DateTime.UtcNow.AddDays(6)).ToUnixTimeSeconds();
            var h = new FakeHandler(_ => new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new StringContent(WhamUsage(reset)) });
            var svc = new AgentUsageService(() => Path.Combine(tmp, "noclaude"), () => tmp, new CodexLiveUsage(h));
            var u = await svc.GetAsync();
            Assert.NotNull(u.Codex);
            Assert.Equal("live", u.Codex.Source);
            Assert.Equal(4, Assert.Single(u.Codex.Limits).UsedPercent);
            Assert.NotNull(h.LastRequest);
            Assert.Equal(CodexLiveUsage.Url, h.LastRequest.RequestUri?.ToString());
            Assert.Equal("Bearer test-access", h.LastRequest.Headers.Authorization?.ToString());
            Assert.Equal("acct-test", Assert.Single(h.LastRequest.Headers.GetValues("chatgpt-account-id")));
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public async Task CodexLiveFailureFallsBackToTheRolloutAndBacksOff()
    {
        var tmp = Path.Combine(Path.GetTempPath(), "pkshell-codexlive-" + Guid.NewGuid().ToString("N"));
        try
        {
            CodexDirWithRollout(tmp, 77);
            WriteAuth(tmp, """{"auth_mode":"chatgpt","tokens":{"access_token":"expired","account_id":"acct-test"}}""");
            var h = new FakeHandler(_ => new HttpResponseMessage(System.Net.HttpStatusCode.Unauthorized));
            var live = new CodexLiveUsage(h);
            var now = DateTime.UtcNow;
            Assert.Null(await live.GetAsync(tmp, now));
            Assert.Equal("HTTP 401", live.LastError);
            Assert.Null(await live.GetAsync(tmp, now.AddMinutes(1)));
            Assert.Equal(1, h.Calls); // backing off: no second request
            Assert.Null(await live.GetAsync(tmp, now.AddMinutes(6)));
            Assert.Equal(2, h.Calls);
            Assert.Null(await live.GetAsync(tmp, now.AddMinutes(12)));
            Assert.Equal(2, h.Calls); // the wait doubled to 10 min

            var svc = new AgentUsageService(() => Path.Combine(tmp, "noclaude"), () => tmp, new CodexLiveUsage(h));
            var u = await svc.GetAsync();
            Assert.NotNull(u.Codex);
            Assert.Equal("rollout", u.Codex.Source);
            Assert.Equal(77, Assert.Single(u.Codex.Limits).UsedPercent);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Theory]
    [InlineData(null, "no auth.json")]
    [InlineData("""{"auth_mode":"apikey","OPENAI_API_KEY":"sk-test"}""", "API-key login (no ChatGPT plan)")]
    [InlineData("""{"auth_mode":"chatgpt","tokens":{"refresh_token":"r"}}""", "no ChatGPT login in auth.json")]
    [InlineData("not json", "auth.json format")]
    public async Task CodexLiveWithoutAChatGptLoginSendsNothing(string? auth, string reason)
    {
        var tmp = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-codexlive-" + Guid.NewGuid().ToString("N"))).FullName;
        try
        {
            if (auth != null) WriteAuth(tmp, auth);
            var h = new FakeHandler(_ => throw new InvalidOperationException("no request expected"));
            var live = new CodexLiveUsage(h);
            Assert.Null(await live.GetAsync(tmp, DateTime.UtcNow));
            Assert.Equal(reason, live.LastError);
            Assert.Equal(0, h.Calls);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public async Task CodexLiveNetworkErrorAndTimeoutAreFailures()
    {
        var tmp = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-codexlive-" + Guid.NewGuid().ToString("N"))).FullName;
        try
        {
            WriteAuth(tmp, """{"tokens":{"access_token":"a"}}""");
            var down = new CodexLiveUsage(new FakeHandler(_ => throw new HttpRequestException("down")));
            Assert.Null(await down.GetAsync(tmp, DateTime.UtcNow));
            Assert.StartsWith("network", down.LastError);
            var slow = new CodexLiveUsage(new FakeHandler(_ => throw new TaskCanceledException()));
            Assert.Null(await slow.GetAsync(tmp, DateTime.UtcNow));
            Assert.Equal("timeout", slow.LastError);
            var odd = new CodexLiveUsage(new FakeHandler(_ => new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new StringContent("{\"rate_limit\":null}") }));
            Assert.Null(await odd.GetAsync(tmp, DateTime.UtcNow));
            Assert.Equal("unexpected response format", odd.LastError);
        }
        finally { Directory.Delete(tmp, true); }
    }

    [Fact]
    public void CodexWithoutRateLimitsIsNull()
    {
        Assert.Null(CodexUsage.ParseRateLimits(TokenCount(null), Now));
        Assert.Null(CodexUsage.ParseRateLimits("{\"type\":\"event_msg\",\"payload\":{\"type\":\"agent_message\"}}", Now));
        Assert.Null(CodexUsage.ParseRateLimits("not json", Now));
    }

    [Fact]
    public void CodexLatestReadsTheNewestRollout()
    {
        var tmp = Path.Combine(Path.GetTempPath(), "pkshell-codexu-" + Guid.NewGuid().ToString("N"));
        var dir = Directory.CreateDirectory(Path.Combine(tmp, "sessions", "2026", "12", "26")).FullName;
        try
        {
            var now = DateTime.UtcNow;
            long reset = new DateTimeOffset(now.AddHours(3)).ToUnixTimeSeconds();
            string Limits(double p) => TokenCount(new { primary = new { used_percent = p, window_minutes = 300, resets_at = reset } });
            var older = Path.Combine(dir, "rollout-a.jsonl");
            File.WriteAllLines(older, new[] { Limits(80) });
            File.SetLastWriteTimeUtc(older, now.AddHours(-1));
            var newer = Path.Combine(dir, "rollout-b.jsonl");
            File.WriteAllLines(newer, new[] { Limits(10), Limits(20), "{\"type\":\"event_msg\",\"payload\":{\"type\":\"agent_message\"}}" });
            var d = CodexUsage.Latest(tmp, now);
            Assert.NotNull(d);
            Assert.Equal(20, Assert.Single(d.Limits).UsedPercent);
        }
        finally { Directory.Delete(tmp, true); }
    }

    private static long Ms(DateTime t) => new DateTimeOffset(t).ToUnixTimeMilliseconds();

    [Fact]
    public void HudCacheGivesTheRealWeeklyLimit()
    {
        var json = $$"""
            {"timestamp":{{Ms(Now.AddMinutes(-3))}},"data":{"weeklyPercent":78,"weeklyResetsAt":"2026-12-31T01:00:00.000Z",
             "scopedWeeklyBuckets":[{"id":"fable","label":"Fable","percent":7,"resetsAt":"2026-12-31T01:00:00.000Z","isActive":false}]},
             "error":false,"source":"anthropic","lastSuccessAt":{{Ms(Now.AddMinutes(-3))}},"credentialIdentity":"secret-id"}
            """;
        var d = ClaudeHudUsage.Parse(json, Now);
        Assert.NotNull(d);
        Assert.Equal(78, d.WeeklyPercent);
        Assert.Equal("2026-12-31T01:00:00.000Z", d.WeeklyResetsAt);
        Assert.Null(d.FiveHourPercent);
        var b = Assert.Single(d.Buckets);
        Assert.Equal(("Fable", 7.0), (b.Label, b.Percent));
        Assert.Equal(ClaudeHudUsage.SourceName, d.Source);
        // The credential is never copied to what the phone gets.
        Assert.DoesNotContain("secret-id", JsonSerializer.Serialize(d, Pkshell.Core.Util.Json.Options));
    }

    [Fact]
    public void HudCacheFiveHourFieldsAreReadUnderEitherSpelling()
    {
        string Wrap(string data) => "{\"lastSuccessAt\":" + Ms(Now) + ",\"data\":{" + data + "}}";
        var flat = ClaudeHudUsage.Parse(Wrap("\"fiveHourPercent\":37.5,\"fiveHourResetsAt\":\"2026-12-26T09:00:00Z\""), Now);
        Assert.Equal(37.5, flat?.FiveHourPercent);
        Assert.Equal("2026-12-26T09:00:00.000Z", flat?.FiveHourResetsAt);
        Assert.Null(flat?.WeeklyPercent);
        var nested = ClaudeHudUsage.Parse(Wrap("\"fiveHour\":{\"utilization\":140,\"resets_at\":\"2026-12-26T09:00:00Z\"},\"weeklyPercent\":5"), Now);
        Assert.Equal(100, nested?.FiveHourPercent); // clamped
        Assert.Equal(5, nested?.WeeklyPercent);
        // A window that already reset is not shown (its percent is from before the reset).
        var reset = ClaudeHudUsage.Parse(Wrap("\"fiveHourPercent\":90,\"fiveHourResetsAt\":\"2026-12-26T07:00:00Z\",\"weeklyPercent\":5"), Now);
        Assert.Null(reset?.FiveHourPercent);
        Assert.Equal(5, reset?.WeeklyPercent);
    }

    [Fact]
    public void StaleOrOddHudCacheIsIgnored()
    {
        string At(DateTime t) => $$$"""{"lastSuccessAt":{{{Ms(t)}}},"data":{"weeklyPercent":50}}""";
        Assert.NotNull(ClaudeHudUsage.Parse(At(Now.AddMinutes(-29)), Now));
        Assert.Null(ClaudeHudUsage.Parse(At(Now.AddMinutes(-31)), Now));      // stale
        Assert.Null(ClaudeHudUsage.Parse(At(Now.AddHours(2)), Now));          // from the future
        Assert.Null(ClaudeHudUsage.Parse("""{"data":{"weeklyPercent":50}}""", Now)); // no time at all
        Assert.Null(ClaudeHudUsage.Parse($$$"""{"lastSuccessAt":{{{Ms(Now)}}},"data":{"weeklyPercent":"78"}}""", Now)); // not a number
        Assert.Null(ClaudeHudUsage.Parse($$$"""{"lastSuccessAt":{{{Ms(Now)}}},"data":null}""", Now));
        Assert.Null(ClaudeHudUsage.Parse($$$"""{"lastSuccessAt":99999999999999999,"data":{"weeklyPercent":1}}""", Now));
        Assert.Null(ClaudeHudUsage.Parse("not json", Now));
        Assert.Null(ClaudeHudUsage.Parse("[]", Now));
        // Without lastSuccessAt, a timestamp counts only when the cache says there was no error.
        Assert.NotNull(ClaudeHudUsage.Parse($$$"""{"timestamp":{{{Ms(Now)}}},"error":false,"data":{"weeklyPercent":1}}""", Now));
        Assert.Null(ClaudeHudUsage.Parse($$$"""{"timestamp":{{{Ms(Now)}}},"error":true,"data":{"weeklyPercent":1}}""", Now));
    }

    [Fact]
    public void HudCacheFileIsReadOnlyWhenPresent()
    {
        var tmp = Path.Combine(Path.GetTempPath(), "pkshell-hud-" + Guid.NewGuid().ToString("N"));
        try
        {
            Assert.Null(ClaudeHudUsage.Read(tmp, Now)); // missing folder
            var path = ClaudeHudUsage.CachePath(tmp);
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.WriteAllText(path, $$$"""{"lastSuccessAt":{{{Ms(Now)}}},"data":{"weeklyPercent":12}}""");
            Assert.Equal(12, ClaudeHudUsage.Read(tmp, Now)?.WeeklyPercent);
        }
        finally { if (Directory.Exists(tmp)) Directory.Delete(tmp, true); }
    }
}
