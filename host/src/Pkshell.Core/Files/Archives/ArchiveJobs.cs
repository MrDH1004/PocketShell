using System.Collections.Concurrent;
using System.Text.Json;
using Pkshell.Core.Util;

namespace Pkshell.Core.Files.Archives;

/// <summary>What the phone is told about a job (GET /api/archive/jobs).</summary>
public sealed record ArchiveJobView(string Id, string Kind, string Name, string Dir, string State, string Phase, long Done, long Total, int Items,
    string? Result, string? Error, string? Code, List<string> Notes, int NoteCount);

/// <summary>One compression or extraction: its progress while running, its outcome afterwards.</summary>
public sealed class ArchiveJob
{
    public const string Compress = "compress", Extract = "extract";
    public const string Queued = "queued", Running = "running", Done = "done", Failed = "failed", Cancelled = "cancelled";
    /// <summary>Phases of a running job: looking at the input, reading and writing, putting the result in its place.</summary>
    public const string Preparing = "preparing", Working = "working", Finishing = "finishing";

    private readonly CancellationTokenSource _cts;
    private long _bytes;
    private int _items;

    internal ArchiveJob(string kind, string name, string dir, string? owner, CancellationToken stop)
    {
        (Kind, Name, Dir, Owner) = (kind, name, dir, owner);
        _cts = CancellationTokenSource.CreateLinkedTokenSource(stop);
        Token = _cts.Token;
    }

    /// <summary>A job of an earlier run of the host. One that was not over then never will be.</summary>
    internal ArchiveJob(SavedJob saved) : this(saved.View.Kind, saved.View.Name, saved.View.Dir, saved.Owner, CancellationToken.None)
    {
        var v = saved.View;
        (Id, Started, Told, State, Phase, Result, Error, Code) = (v.Id, saved.Started, saved.Told, v.State, v.Phase, v.Result, v.Error, v.Code);
        (Bytes, Total, Items, Notes) = (v.Done, v.Total, v.Items, new ArchiveNotes(v.Notes, v.NoteCount));
        if (saved.Ended == null) Interrupt();
        Ended = saved.Ended ?? DateTime.UtcNow;
    }

    internal void Interrupt() => (State, Error, Code) = (Failed, "작업 중에 PC의 PocketShell이 종료되어 중단됨", ArchiveException.Interrupted);

    public string Id { get; } = Guid.NewGuid().ToString("N");
    public string Kind { get; }
    /// <summary>The archive's name.</summary>
    public string Name { get; internal set; }
    /// <summary>The folder the result goes to.</summary>
    public string Dir { get; }
    /// <summary>The device that started it (null = this PC).</summary>
    public string? Owner { get; }
    public DateTime Started { get; } = DateTime.UtcNow;
    public DateTime? Ended { get; internal set; }
    public string State { get; internal set; } = Queued;
    public string Phase { get; internal set; } = Preparing;
    /// <summary>The file or folder made.</summary>
    public string? Result { get; internal set; }
    public string? Error { get; internal set; }
    public string? Code { get; internal set; }
    public ArchiveNotes Notes { get; } = new();
    /// <summary>Its end was announced (the "ended" callback ran).</summary>
    internal bool Told { get; set; }
    /// <summary>Stopped by the user, not by the host going away.</summary>
    internal bool ByUser { get; private set; }
    public bool IsOver => Ended != null;

    /// <summary>Bytes to go through, 0 when unknown.</summary>
    internal long Total { get; set; }
    internal long Bytes { get => Interlocked.Read(ref _bytes); set => Interlocked.Exchange(ref _bytes, value); }
    public int Items { get => _items; internal set => _items = value; }
    internal CancellationToken Token { get; }
    internal string? Ledger { get; init; }

    internal void Cancel()
    {
        ByUser = true;
        _cts.Cancel();
    }

    public ArchiveJobView View() => new(Id, Kind, Name, Dir, State, Phase, Bytes, Total, Items, Result, Error, Code, Notes.ToList(), Notes.Count);
}

/// <summary>A job as archive-jobs.json keeps it.</summary>
internal sealed record SavedJob(ArchiveJobView View, string? Owner, DateTime Started, DateTime? Ended, bool Told);

/// <summary>
/// Compressions and extractions on the PC, independent of the phone's connection: <see cref="Parallel"/> at a time, the
/// others wait. A finished job is kept until its phone has shown it (<see cref="Remove"/>) or for <see cref="Keep"/>,
/// also over a restart of the host: a job that a restart cut off is told as interrupted, not lost.
/// </summary>
public sealed class ArchiveJobs : IDisposable
{
    public const int Parallel = 2;
    public const int MaxWaiting = 20;
    public static readonly TimeSpan Keep = TimeSpan.FromHours(24);

    private readonly ConcurrentDictionary<string, ArchiveJob> _jobs = new();
    private readonly ConcurrentDictionary<string, Task> _tasks = new();
    private readonly SemaphoreSlim _slots = new(Parallel, Parallel);
    private readonly string _ledger;
    private readonly List<string> _left;
    private readonly string _file;
    private readonly object _saving = new();
    private readonly Action<ArchiveJob> _ended;
    private CancellationTokenSource _stop = new();

    /// <param name="home">Data folder: keeps the list of unfinished staging folders.</param>
    /// <param name="ended">Called once for each job that is over.</param>
    public ArchiveJobs(string home, Action<ArchiveJob>? ended = null)
    {
        _ledger = Path.Combine(home, "archive-staging.txt");
        _left = Staging.ReadLedger(_ledger);
        _file = Path.Combine(home, "archive-jobs.json");
        _ended = ended ?? (_ => { });
        try
        {
            if (File.Exists(_file))
                foreach (var s in JsonSerializer.Deserialize<List<SavedJob>>(File.ReadAllText(_file), Json.Options) ?? []) _jobs[s.View.Id] = new ArchiveJob(s);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or NullReferenceException) { Log.Warn($"archive: {_file}: {ex.Message}"); }
    }

    /// <summary>File endings this PC can extract, and the formats it can make.</summary>
    public static (List<string> Create, List<string> Extract) Formats()
    {
        var can = WindowsTar.Can;
        List<string> create = ["zip"], extract = [".zip", ".tar", ".tar.gz", ".tgz"];
        if (can.Write7z) create.Add("7z");
        create.Add("tar.gz");
        if (can.Read7z) extract.Add(".7z");
        if (can.ReadRar) extract.Add(".rar");
        return (create, extract);
    }

    /// <summary>The archive's entries; a big TAR.GZ only as far as <see cref="ArchiveSource.ListLimit"/> gets.</summary>
    public static ArchiveListing Contents(string path, CancellationToken ct) => ArchiveSource.List(path, ArchiveSource.ListLimit, ct);

    /// <summary>Jobs waiting or running.</summary>
    public int Active => _jobs.Values.Count(j => !j.IsOver);

    public List<string> ActiveNames => [.. _jobs.Values.Where(j => !j.IsOver).Select(j => j.Name)];

    /// <summary>Removes what a killed host left half-written (as noted when this one started: never a job of this run).</summary>
    public int CleanLeftovers() => Staging.CleanLeftovers(_ledger, _left);

    /// <summary>Announces the jobs that the end of a host cut off.</summary>
    public void TellInterrupted()
    {
        foreach (var job in _jobs.Values.Where(j => j is { IsOver: true, Told: false, Code: ArchiveException.Interrupted }).ToList()) Tell(job);
    }

    private void Tell(ArchiveJob job)
    {
        job.Told = true;
        Save();
        _ended(job);
    }

    private void Save()
    {
        lock (_saving)
        {
            try
            {
                AtomicFile.WriteAllText(_file, JsonSerializer.Serialize(_jobs.Values.Select(j => new SavedJob(j.View(), j.Owner, j.Started, j.Ended, j.Told)).ToList(), Json.Options));
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"archive: {_file}: {ex.Message}"); }
        }
    }

    /// <summary>The device's own jobs, oldest first.</summary>
    public List<ArchiveJob> List(string? owner)
    {
        foreach (var old in _jobs.Values.Where(j => j.Ended is { } e && DateTime.UtcNow - e > Keep).ToList()) _jobs.TryRemove(old.Id, out _);
        return [.. _jobs.Values.Where(j => j.Owner == owner).OrderBy(j => j.Started)];
    }

    /// <summary>Stops a job that is not over, forgets one that is. False when the device has no such job.</summary>
    public bool Remove(string id, string? owner)
    {
        if (!_jobs.TryGetValue(id, out var job) || job.Owner != owner) return false;
        if (job.IsOver)
        {
            _jobs.TryRemove(id, out _);
            Save();
        }
        else job.Cancel();
        return true;
    }

    public ArchiveJob Compress(IReadOnlyList<string> sources, string dir, string name, string format, string? owner) =>
        Start(ArchiveJob.Compress, name, dir, owner, job => ArchiveWriter.Run(job, sources, name, format));

    /// <param name="conflict">null = into a new folder; else what happens to a file that is already in <paramref name="dir"/>.</param>
    public ArchiveJob Extract(string archive, string dir, ArchiveConflict? conflict, string? owner) =>
        Start(ArchiveJob.Extract, Path.GetFileName(archive), dir, owner, job => ArchiveExtractor.Run(job, archive, conflict));

    internal ArchiveJob Start(string kind, string name, string dir, string? owner, Action<ArchiveJob> work)
    {
        if (Active >= Parallel + MaxWaiting) throw new ArchiveException(ArchiveException.Failed, "기다리는 압축 작업이 너무 많음");
        var job = new ArchiveJob(kind, name, dir, owner, _stop.Token) { Ledger = _ledger };
        _jobs[job.Id] = job;
        Save();
        _tasks[job.Id] = Task.Factory.StartNew(() => Run(job, work), CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
        return job;
    }

    private void Run(ArchiveJob job, Action<ArchiveJob> work)
    {
        string state;
        try
        {
            _slots.Wait(job.Token);
            try
            {
                job.State = ArchiveJob.Running;
                work(job);
                state = ArchiveJob.Done;
            }
            finally { _slots.Release(); }
        }
        catch (Exception ex) when (job.Token.IsCancellationRequested && job.Result == null)
        {
            if (ex is not OperationCanceledException) Log.Info($"archive: cancelled {job.Name} ({ex.Message})");
            state = ArchiveJob.Cancelled;
            if (!job.ByUser)
            {
                job.Interrupt();
                state = job.State;
            }
        }
        catch (ArchiveException ex)
        {
            (job.Error, job.Code, state) = (ex.Message, ex.Code, ArchiveJob.Failed);
        }
        catch (Exception ex) // a job runs on its own thread: anything not caught here would end the host
        {
            if (ex is not (IOException or UnauthorizedAccessException)) Log.Error($"archive: {job.Kind} {job.Name}: {ex}");
            (job.Error, job.Code, state) = (ex is UnauthorizedAccessException ? "접근 권한이 없음: " + ex.Message : ex.Message, ArchiveException.Failed, ArchiveJob.Failed);
        }
        job.State = state;
        job.Ended = DateTime.UtcNow;
        if (job.Code == ArchiveException.Interrupted) Save(); // announced by the next start: this one is going away
        else Tell(job);
        _tasks.TryRemove(job.Id, out _);
    }

    /// <summary>Cancels everything and waits until the half-written files are gone.</summary>
    public void StopAll()
    {
        var old = Interlocked.Exchange(ref _stop, new CancellationTokenSource());
        old.Cancel();
        if (!Task.WaitAll([.. _tasks.Values], TimeSpan.FromSeconds(15))) Log.Warn("archive: a job did not stop in time");
    }

    public void Dispose() => StopAll();
}
