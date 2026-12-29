using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.Schedule;

/// <summary>A program to run: fixed arguments only; user text (the prompt) goes in through stdin.</summary>
/// <param name="Talk">Set: gets the program's stdin, writes to it while the program runs (<paramref name="Stdin"/> included) and closes it.</param>
public sealed record ProcessSpec(string FileName, IReadOnlyList<string> Args, string WorkingDirectory, string? Stdin, Action<TextWriter>? Talk = null);

/// <summary>Starts a process and copies its stdout/stderr to <c>output</c>; returns the exit code.</summary>
public interface IProcessRunner
{
    /// <summary>Cancelling <paramref name="ct"/> kills the process tree and throws <see cref="OperationCanceledException"/>.</summary>
    Task<int> RunAsync(ProcessSpec spec, TextWriter output, CancellationToken ct);
}

public sealed class SystemProcessRunner : IProcessRunner
{
    public async Task<int> RunAsync(ProcessSpec spec, TextWriter output, CancellationToken ct)
    {
        var psi = new ProcessStartInfo(spec.FileName)
        {
            WorkingDirectory = spec.WorkingDirectory,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
            StandardInputEncoding = new UTF8Encoding(false),
        };
        foreach (var a in spec.Args) psi.ArgumentList.Add(a);
        using var p = new Process { StartInfo = psi };
        var gate = new object();
        void Line(string? s) { if (s != null) lock (gate) output.WriteLine(s); }
        p.OutputDataReceived += (_, e) => Line(e.Data);
        p.ErrorDataReceived += (_, e) => Line(e.Data);
        p.Start();
        p.BeginOutputReadLine();
        p.BeginErrorReadLine();
        try
        {
            if (spec.Talk != null) spec.Talk(p.StandardInput);
            else
            {
                if (spec.Stdin != null) await p.StandardInput.WriteAsync(spec.Stdin);
                p.StandardInput.Close();
            }
        }
        catch (IOException) { /* exited before reading its input; the exit code tells */ }
        try
        {
            await p.WaitForExitAsync(ct);
        }
        catch (OperationCanceledException)
        {
            try { p.Kill(entireProcessTree: true); }
            catch (InvalidOperationException) { /* already exited */ }
            p.WaitForExit(5000);
            throw;
        }
        p.WaitForExit(); // flushes the redirected output
        return p.ExitCode;
    }
}

/// <summary>
/// Runs scheduled entries: one run per entry at a time (a second start while one runs is skipped), a time limit, the
/// output in a per-run log, the run recorded in the store and <c>onFinished</c> called (the phone notification).
/// </summary>
public sealed class ScheduleRunner
{
    /// <summary>Largest log kept per run; output past it is dropped.</summary>
    public const long MaxLogBytes = 5L << 20;
    private const int SummaryLines = 5;
    private const int SummaryChars = 400;

    private readonly ScheduleStore _store;
    private readonly IProcessRunner _proc;
    private readonly Func<ScheduleEntry, ProcessSpec?> _specFor;
    private readonly Action<ScheduleEntry, ScheduleRun> _onFinished;
    private readonly ConcurrentDictionary<string, byte> _running = new();
    private readonly CancellationToken _stopping;

    public ScheduleRunner(ScheduleStore store, IProcessRunner proc, Func<ScheduleEntry, ProcessSpec?> specFor,
        Action<ScheduleEntry, ScheduleRun> onFinished, CancellationToken stopping = default)
    {
        _store = store;
        _proc = proc;
        _specFor = specFor;
        _onFinished = onFinished;
        _stopping = stopping;
    }

    public bool IsRunning(string entryId) => _running.ContainsKey(entryId);

    /// <summary>Starts a run in the background; null (nothing started) when this entry is already running.</summary>
    public Task<ScheduleRun>? TryStart(ScheduleEntry e, string trigger)
    {
        if (!_running.TryAdd(e.Id, 0)) return null;
        var run = new ScheduleRun { Id = Ids.NewHexId(16), EntryId = e.Id, Trigger = trigger, Start = Ids.IsoNow() };
        try { _store.SaveRun(run); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _running.TryRemove(e.Id, out _);
            throw;
        }
        return Task.Run(() => RunAsync(e, run));
    }

    private async Task<ScheduleRun> RunAsync(ScheduleEntry e, ScheduleRun run)
    {
        try
        {
            Log.Info($"schedule {e.Id} ({e.Name}): run {run.Id} started ({run.Trigger}) in {e.Folder}");
            using (var log = new RunLog(_store.NewLogPath(e.Id, run.Id), MaxLogBytes))
            {
                log.Note($"# {e.Name} | {e.Agent} | {e.Folder} | {run.Trigger} | {DateTime.Now:yyyy-MM-dd HH:mm:ss}");
                var spec = Directory.Exists(e.Folder) ? _specFor(e) : null;
                if (spec == null)
                {
                    run.Status = RunStatuses.Error;
                    run.Summary = Directory.Exists(e.Folder) ? $"PC에서 {e.Agent} CLI를 찾을 수 없습니다" : $"폴더가 없습니다: {e.Folder}";
                    log.Note(run.Summary);
                }
                else
                {
                    using var limit = CancellationTokenSource.CreateLinkedTokenSource(_stopping);
                    limit.CancelAfter(TimeSpan.FromMinutes(e.TimeoutMinutes));
                    try
                    {
                        run.ExitCode = await _proc.RunAsync(spec, log, limit.Token);
                        run.Status = run.ExitCode == 0 ? RunStatuses.Ok : RunStatuses.Failed;
                        run.Summary = log.Summary(SummaryLines, SummaryChars);
                    }
                    catch (OperationCanceledException)
                    {
                        run.Status = _stopping.IsCancellationRequested ? RunStatuses.Error : RunStatuses.Timeout;
                        run.Summary = _stopping.IsCancellationRequested ? "PC 서버가 멈춰 실행을 중단했습니다" : $"{e.TimeoutMinutes}분 제한 시간을 넘겨 중단했습니다";
                        log.Note("# " + run.Summary);
                    }
                    catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or InvalidOperationException or IOException)
                    {
                        run.Status = RunStatuses.Error;
                        run.Summary = "실행하지 못했습니다: " + ex.Message;
                        log.Note("# " + run.Summary);
                    }
                }
                log.Note($"# end: {run.Status}{(run.ExitCode is { } c ? $" (exit {c})" : "")} {DateTime.Now:yyyy-MM-dd HH:mm:ss}");
            }
            run.End = Ids.IsoNow();
            _store.SaveRun(run);
            Log.Info($"schedule {e.Id} ({e.Name}): run {run.Id} {run.Status}{(run.ExitCode is { } x ? $" exit {x}" : "")}");
            _onFinished(e, run);
            return run;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log.Error($"schedule {e.Id}: run {run.Id} could not be recorded: {ex.Message}");
            run.Status = RunStatuses.Error;
            run.Summary = ex.Message;
            return run;
        }
        finally
        {
            _running.TryRemove(e.Id, out _);
        }
    }

    /// <summary>The command for an entry's AI CLI (DESIGN §15): prompt on stdin, the CLI's default permission mode.</summary>
    public static ProcessSpec? AgentSpec(ScheduleEntry e)
    {
        string? Find(string name) => ShellLauncher.FindOnPath(name + ".exe") ?? ShellLauncher.FindOnPath(name + ".cmd");
        return e.Agent switch
        {
            // claude -p: print mode (non-interactive); with no prompt argument it reads the prompt from stdin.
            "claude" => Find("claude") is { } c ? new ProcessSpec(c, ["-p"], e.Folder, e.Prompt) : null,
            // codex exec -: non-interactive; "-" reads the instructions from stdin.
            "codex" => Find("codex") is { } x ? new ProcessSpec(x, ["exec", "-"], e.Folder, e.Prompt) : null,
            _ => null,
        };
    }

    /// <summary>Log writer with a size cap that also keeps the first output lines for the summary.</summary>
    private sealed class RunLog : TextWriter
    {
        private readonly StreamWriter _w;
        private readonly long _max;
        private readonly List<string> _first = new();
        private const int SummaryKeep = 20;
        private readonly object _sync = new();
        private bool _cut;

        public RunLog(string path, long max)
        {
            _w = new StreamWriter(new FileStream(path, FileMode.Create, FileAccess.Write, FileShare.Read), new UTF8Encoding(false)) { AutoFlush = true };
            _max = max;
        }

        public override Encoding Encoding => Encoding.UTF8;

        private readonly StringBuilder _pending = new();

        /// <summary>Character writes are collected into lines.</summary>
        public override void Write(char value)
        {
            if (value == '\n') { WriteLine(_pending.ToString()); _pending.Clear(); }
            else if (value != '\r') _pending.Append(value);
        }

        /// <summary>Process output: logged, and the first lines kept for the summary.</summary>
        public override void WriteLine(string? value)
        {
            value ??= "";
            lock (_sync)
            {
                if (_first.Count < SummaryKeep && value.Trim().Length > 0) _first.Add(value.TrimEnd());
                AppendLocked(value);
            }
        }

        /// <summary>A line from the host itself (header, result): logged only.</summary>
        public void Note(string value) => Append(value);

        private void Append(string value)
        {
            lock (_sync) AppendLocked(value);
        }

        private void AppendLocked(string value)
        {
            if (_cut) return;
            if (_w.BaseStream.Length + value.Length * 3 > _max)
            {
                _cut = true;
                _w.WriteLine("# (log truncated)");
                return;
            }
            _w.WriteLine(value);
        }

        public string? Summary(int lines, int chars)
        {
            lock (_sync) return SummaryLocked(lines, chars);
        }

        private string? SummaryLocked(int lines, int chars)
        {
            if (_first.Count == 0) return null;
            var s = string.Join("\n", _first.Take(lines));
            return s.Length > chars ? s[..(chars - 1)] + "…" : s;
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                if (_pending.Length > 0) WriteLine(_pending.ToString());
                // Output can still arrive from a killed process tree's pipes: drop it instead of writing to a closed file.
                lock (_sync) { _cut = true; _w.Dispose(); }
            }
            base.Dispose(disposing);
        }
    }
}
