using Pkshell.Core.Schedule;

namespace Pkshell.Tests;

public class ScheduleMathTests
{
    private static ScheduleEntry Daily(string time, bool enabled = true) => new() { Kind = ScheduleKinds.Daily, Time = time, Enabled = enabled };
    private static ScheduleEntry Weekdays(string time) => new() { Kind = ScheduleKinds.Weekdays, Time = time };
    private static ScheduleEntry Once(string at) => new() { Kind = ScheduleKinds.Once, At = at };
    private static DateTime T(string s) => DateTime.ParseExact(s, "yyyy-MM-dd HH:mm:ss", System.Globalization.CultureInfo.InvariantCulture);

    [Fact]
    public void DailyIsTodayWhenStillAheadElseTomorrow()
    {
        Assert.Equal(T("2026-12-26 09:30:00"), ScheduleMath.Next(Daily("09:30"), T("2026-12-26 09:00:00")));
        Assert.Equal(T("2026-12-27 09:30:00"), ScheduleMath.Next(Daily("09:30"), T("2026-12-26 09:30:00"))); // strictly after
        Assert.Equal(T("2027-01-01 00:00:00"), ScheduleMath.Next(Daily("00:00"), T("2026-12-31 23:59:59")));
    }

    [Fact]
    public void WeekdaysSkipSaturdayAndSunday()
    {
        // 2026-12-25 is a Friday.
        Assert.Equal(DayOfWeek.Friday, T("2026-12-25 00:00:00").DayOfWeek);
        Assert.Equal(T("2026-12-28 08:00:00"), ScheduleMath.Next(Weekdays("08:00"), T("2026-12-25 09:00:00"))); // Fri after → Mon
        Assert.Equal(T("2026-12-28 08:00:00"), ScheduleMath.Next(Weekdays("08:00"), T("2026-12-26 07:00:00"))); // Sat → Mon
        Assert.Equal(T("2026-12-25 08:00:00"), ScheduleMath.Next(Weekdays("08:00"), T("2026-12-25 07:59:00")));
        Assert.Equal(T("2026-12-29 08:00:00"), ScheduleMath.Next(Weekdays("08:00"), T("2026-12-28 08:00:00"))); // Mon → Tue
    }

    [Fact]
    public void OnceOnlyBeforeItsTime()
    {
        Assert.Equal(T("2026-12-31 18:00:00"), ScheduleMath.Next(Once("2026-12-31T18:00"), T("2026-12-26 10:00:00")));
        Assert.Null(ScheduleMath.Next(Once("2026-12-31T18:00"), T("2026-12-31 18:00:00")));
        Assert.Null(ScheduleMath.Next(Once("not a date"), T("2026-12-26 10:00:00")));
    }

    [Fact]
    public void LocalWallClockIsUsedAsIs()
    {
        // Unspecified-kind local times: no UTC conversion or DST shift is applied (Korea has no DST).
        var after = new DateTime(2026, 3, 29, 1, 0, 0, DateTimeKind.Unspecified);
        Assert.Equal(new DateTime(2026, 3, 29, 2, 30, 0), ScheduleMath.Next(Daily("02:30"), after));
    }

    [Fact]
    public void DueOnlyInsideTheTickWindowAndGrace()
    {
        var e = Daily("09:00");
        Assert.True(ScheduleMath.Due(e, T("2026-12-26 08:59:50"), T("2026-12-26 09:00:05")));
        Assert.False(ScheduleMath.Due(e, T("2026-12-26 09:00:05"), T("2026-12-26 09:00:20"))); // already fired last tick
        Assert.False(ScheduleMath.Due(e, T("2026-12-26 08:59:30"), T("2026-12-26 08:59:45")));
        // PC asleep from 08:00 to 10:00: the 09:00 run was missed and is not run late.
        Assert.False(ScheduleMath.Due(e, T("2026-12-26 08:00:00"), T("2026-12-26 10:00:00")));
        Assert.False(ScheduleMath.Due(Daily("09:00", enabled: false), T("2026-12-26 08:59:50"), T("2026-12-26 09:00:05")));
    }

    [Fact]
    public void ValidateNormalizesAndRejects()
    {
        var dir = Path.GetTempPath();
        var ok = new ScheduleEntry { Name = " nightly ", Folder = dir, Agent = "Claude", Prompt = "p", Kind = ScheduleKinds.Daily, Time = "23:15", At = "2026-01-01T00:00" };
        Assert.Null(ScheduleMath.Validate(ok));
        Assert.Equal("nightly", ok.Name);
        Assert.Equal("claude", ok.Agent);
        Assert.Null(ok.At); // only what the kind uses
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = "relative", Prompt = "p", Time = "10:00" }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = Path.Combine(dir, Guid.NewGuid().ToString("N")), Prompt = "p", Time = "10:00" }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = dir, Agent = "qwen", Prompt = "p", Time = "10:00" }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = dir, Prompt = " ", Time = "10:00" }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = dir, Prompt = "p", Time = "25:00" }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = dir, Prompt = "p", Kind = "hourly", Time = "10:00" }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = dir, Prompt = "p", Time = "10:00", TimeoutMinutes = 0 }));
        Assert.NotNull(ScheduleMath.Validate(new ScheduleEntry { Name = "a", Folder = dir, Prompt = "p", Kind = ScheduleKinds.Once, At = "2026-13-01T00:00" }));
    }
}

public class ScheduleRunnerTests : IDisposable
{
    private readonly string _home = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-sched-" + Guid.NewGuid().ToString("N"))).FullName;

    public void Dispose()
    {
        try { Directory.Delete(_home, recursive: true); } catch (IOException) { }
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

    private ScheduleEntry Entry(ScheduleStore store, int timeout = 30) =>
        store.Add(new ScheduleEntry { Name = "job", Folder = _home, Agent = "claude", Prompt = "do it", Kind = ScheduleKinds.Daily, Time = "09:00", TimeoutMinutes = timeout });

    private static ProcessSpec Spec(ScheduleEntry e) => new("fake.exe", ["-p"], e.Folder, e.Prompt);

    [Fact]
    public async Task CapturesOutputToTheRunLogAndNotifies()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store);
        var fake = new FakeRunner(async (spec, o, ct) =>
        {
            await o.WriteLineAsync("first line");
            o.WriteLine("# a markdown heading is output too");
            o.WriteLine("error: something on stderr");
            return 3;
        });
        var finished = new List<ScheduleRun>();
        var runner = new ScheduleRunner(store, fake, Spec, (_, r) => finished.Add(r));
        var run = await runner.TryStart(e, "manual")!;
        Assert.Equal(RunStatuses.Failed, run.Status);
        Assert.Equal(3, run.ExitCode);
        Assert.StartsWith("first line\n# a markdown heading", run.Summary);
        Assert.Single(finished);
        Assert.Equal("do it", fake.Calls.Single().Stdin); // the prompt goes in on stdin, not on the command line
        var log = File.ReadAllText(store.LogPath(e.Id, run.Id)!);
        Assert.Contains("first line", log);
        Assert.Contains("error: something on stderr", log);
        Assert.Contains("# end: failed (exit 3)", log);
        Assert.Equal(RunStatuses.Failed, store.Runs(e.Id).Single().Status);
        Assert.False(runner.IsRunning(e.Id));
    }

    [Fact]
    public async Task TimeoutCancelsTheProcess()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store, timeout: 1);
        e.TimeoutMinutes = 0; // not valid through the API; a test hook for an immediate limit
        var fake = new FakeRunner(async (spec, o, ct) =>
        {
            o.WriteLine("working");
            await Task.Delay(Timeout.Infinite, ct);
            return 0;
        });
        var runner = new ScheduleRunner(store, fake, Spec, (_, _) => { });
        var run = await runner.TryStart(e, "schedule")!.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.Equal(RunStatuses.Timeout, run.Status);
        Assert.Null(run.ExitCode);
        Assert.Contains("제한 시간", File.ReadAllText(store.LogPath(e.Id, run.Id)!));
    }

    [Fact]
    public async Task ASecondStartWhileRunningIsSkipped()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store);
        var release = new TaskCompletionSource();
        var fake = new FakeRunner(async (spec, o, ct) => { await release.Task; return 0; });
        var runner = new ScheduleRunner(store, fake, Spec, (_, _) => { });
        var first = runner.TryStart(e, "schedule");
        Assert.NotNull(first);
        Assert.True(runner.IsRunning(e.Id));
        Assert.Null(runner.TryStart(e, "manual"));
        release.SetResult();
        Assert.Equal(RunStatuses.Ok, (await first!).Status);
        Assert.Single(fake.Calls);
        Assert.NotNull(runner.TryStart(e, "manual")); // free again
    }

    [Fact]
    public async Task MissingCliIsAnErrorRunWithoutStartingAnything()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store);
        var fake = new FakeRunner((_, _, _) => Task.FromResult(0));
        var runner = new ScheduleRunner(store, fake, _ => null, (_, _) => { });
        var run = await runner.TryStart(e, "manual")!;
        Assert.Equal(RunStatuses.Error, run.Status);
        Assert.Empty(fake.Calls);
    }

    [Fact]
    public async Task KeepsTheLast20RunsAndTheirLogs()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store);
        var runner = new ScheduleRunner(store, new FakeRunner((_, o, _) => { o.WriteLine("x"); return Task.FromResult(0); }), Spec, (_, _) => { });
        for (int i = 0; i < 23; i++) await runner.TryStart(e, "manual")!;
        var runs = store.Runs(e.Id);
        Assert.Equal(ScheduleStore.KeepRuns, runs.Count);
        Assert.Equal(ScheduleStore.KeepRuns, Directory.GetFiles(Path.Combine(_home, "schedules", e.Id), "*.log").Length);
    }

    [Fact]
    public void LogPathOnlyForKnownRunIds()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store);
        Assert.Null(store.LogPath(e.Id, "..\\..\\config"));
        Assert.Null(store.LogPath("..", "0123456789abcdef"));
        Assert.Null(store.LogPath(e.Id, "0123456789abcdef")); // well-formed but not a run of this entry
        Assert.Null(store.Get("..\\x"));
    }

    [Fact]
    public void InterruptedRunsAreMarkedAtStart()
    {
        var store = new ScheduleStore(_home);
        var e = Entry(store);
        store.SaveRun(new ScheduleRun { Id = "00112233445566ff", EntryId = e.Id, Start = "t" });
        new ScheduleStore(_home).MarkInterrupted();
        Assert.Equal(RunStatuses.Error, store.Runs(e.Id).Single().Status);
    }

    [Fact]
    public async Task RealProcessRunnerCapturesAHarmlessCommand()
    {
        var sb = new StringWriter();
        var code = await new SystemProcessRunner().RunAsync(new ProcessSpec("cmd.exe", ["/d", "/c", "echo hi"], _home, null), sb, CancellationToken.None);
        Assert.Equal(0, code);
        Assert.Contains("hi", sb.ToString());
    }
}
