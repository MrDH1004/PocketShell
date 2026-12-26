using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Pkshell.Core.Files;
using Pkshell.Core.Util;

namespace Pkshell.Core.Schedule;

public static class ScheduleKinds
{
    /// <summary>Once, at <see cref="ScheduleEntry.At"/> ("yyyy-MM-ddTHH:mm", PC local time).</summary>
    public const string Once = "once";
    /// <summary>Every day at <see cref="ScheduleEntry.Time"/> ("HH:mm").</summary>
    public const string Daily = "daily";
    /// <summary>Monday to Friday at <see cref="ScheduleEntry.Time"/>.</summary>
    public const string Weekdays = "weekdays";
}

/// <summary>One scheduled task (schedules.json): a non-interactive AI CLI run with a prompt in a folder.</summary>
public sealed class ScheduleEntry
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Folder { get; set; } = "";
    /// <summary>"claude" or "codex".</summary>
    public string Agent { get; set; } = "claude";
    public string Prompt { get; set; } = "";
    public string Kind { get; set; } = ScheduleKinds.Daily;
    public string? At { get; set; }
    public string? Time { get; set; }
    public bool Enabled { get; set; } = true;
    public int TimeoutMinutes { get; set; } = 30;
    public string CreatedAt { get; set; } = "";
}

public static class RunStatuses
{
    public const string Running = "running";
    public const string Ok = "ok";
    public const string Failed = "failed";
    public const string Timeout = "timeout";
    /// <summary>Could not start (CLI missing, folder gone) or the host stopped mid-run.</summary>
    public const string Error = "error";
}

/// <summary>One run of an entry (schedules/&lt;id&gt;/runs.json); its output is schedules/&lt;id&gt;/&lt;run id&gt;.log.</summary>
public sealed class ScheduleRun
{
    public string Id { get; set; } = "";
    public string EntryId { get; set; } = "";
    /// <summary>"schedule" or "manual" (run now).</summary>
    public string Trigger { get; set; } = "schedule";
    public string Start { get; set; } = "";
    public string? End { get; set; }
    public string Status { get; set; } = RunStatuses.Running;
    public int? ExitCode { get; set; }
    /// <summary>First lines of the output (the phone's notification and the history list).</summary>
    public string? Summary { get; set; }
}

/// <summary>When entries fire, and what makes an entry valid. Local wall-clock time (Korea has no DST).</summary>
public static class ScheduleMath
{
    public const string AtFormat = "yyyy-MM-dd'T'HH:mm";
    public const string TimeFormat = "HH:mm";
    public const int MaxTimeoutMinutes = 240;
    public const int MaxPromptChars = 20000;

    /// <summary>
    /// How late a due time may still start. The timer ticks every 15 s; anything older was missed because the PC was
    /// off, asleep or the server was not running, and missed times are never run afterwards.
    /// </summary>
    public static readonly TimeSpan Grace = TimeSpan.FromMinutes(2);

    /// <summary>The first fire time strictly after <paramref name="after"/>, or null (once and already past, or invalid).</summary>
    public static DateTime? Next(ScheduleEntry e, DateTime after)
    {
        if (e.Kind == ScheduleKinds.Once)
        {
            if (!TryParseAt(e.At, out var at)) return null;
            return at > after ? at : null;
        }
        if (!TryParseTime(e.Time, out var time)) return null;
        bool weekdays = e.Kind == ScheduleKinds.Weekdays;
        if (!weekdays && e.Kind != ScheduleKinds.Daily) return null;
        for (int d = 0; d <= 7; d++)
        {
            var t = after.Date.AddDays(d) + time;
            if (t <= after) continue;
            if (weekdays && t.DayOfWeek is DayOfWeek.Saturday or DayOfWeek.Sunday) continue;
            return t;
        }
        return null;
    }

    /// <summary>
    /// True when an enabled entry has a fire time in (<paramref name="lastTick"/>, <paramref name="now"/>] that is at
    /// most <see cref="Grace"/> old.
    /// </summary>
    public static bool Due(ScheduleEntry e, DateTime lastTick, DateTime now)
    {
        if (!e.Enabled) return false;
        var next = Next(e, lastTick);
        return next != null && next <= now && now - next <= Grace;
    }

    public static bool TryParseAt(string? s, out DateTime at) =>
        DateTime.TryParseExact(s, AtFormat, CultureInfo.InvariantCulture, DateTimeStyles.None, out at);

    public static bool TryParseTime(string? s, out TimeSpan time)
    {
        time = default;
        if (!DateTime.TryParseExact(s, TimeFormat, CultureInfo.InvariantCulture, DateTimeStyles.None, out var t)) return false;
        time = t.TimeOfDay;
        return true;
    }

    /// <summary>
    /// Checks and normalizes <paramref name="e"/> in place (trimmed name, full folder path, only the fields its kind
    /// uses). The folder rule is the one for opening a session: an existing absolute folder. Returns the reason or null.
    /// </summary>
    public static string? Validate(ScheduleEntry e)
    {
        e.Name = (e.Name ?? "").Trim();
        if (e.Name.Length == 0) return "이름을 입력하세요";
        if (e.Name.Length > 100) return "이름이 너무 깁니다 (100자 이하)";
        var folder = ProjectFiles.Normalize(e.Folder);
        if (folder == null) return "폴더는 절대 경로여야 합니다";
        if (!Directory.Exists(folder)) return $"폴더가 없습니다: {folder}";
        e.Folder = folder;
        e.Agent = (e.Agent ?? "").Trim().ToLowerInvariant();
        if (e.Agent is not ("claude" or "codex")) return "AI는 claude 또는 codex만 됩니다";
        if (string.IsNullOrWhiteSpace(e.Prompt)) return "프롬프트를 입력하세요";
        if (e.Prompt.Length > MaxPromptChars) return $"프롬프트가 너무 깁니다 ({MaxPromptChars}자 이하)";
        if (e.TimeoutMinutes < 1 || e.TimeoutMinutes > MaxTimeoutMinutes) return $"제한 시간은 1~{MaxTimeoutMinutes}분입니다";
        switch (e.Kind)
        {
            case ScheduleKinds.Once:
                if (!TryParseAt(e.At, out _)) return "실행 일시가 올바르지 않습니다 (yyyy-MM-ddTHH:mm)";
                e.Time = null;
                break;
            case ScheduleKinds.Daily or ScheduleKinds.Weekdays:
                if (!TryParseTime(e.Time, out _)) return "실행 시각이 올바르지 않습니다 (HH:mm)";
                e.At = null;
                break;
            default:
                return "반복은 once, daily, weekdays 중 하나입니다";
        }
        return null;
    }
}

/// <summary>
/// schedules.json plus per-entry run history under schedules/&lt;id&gt;/ in the data folder. Ids in paths come only
/// from entries/runs this store created (hex), never straight from a request.
/// </summary>
public sealed partial class ScheduleStore
{
    public const int KeepRuns = 20;
    private readonly object _gate = new();
    private readonly string _home;

    public ScheduleStore(string home) { _home = home; }

    private string FilePath => Path.Combine(_home, "schedules.json");
    private string EntryDir(string id) => Path.Combine(_home, "schedules", id);
    private string RunsPath(string id) => Path.Combine(EntryDir(id), "runs.json");

    [GeneratedRegex("^[0-9a-f]{8,32}$")]
    private static partial Regex HexId();

    public List<ScheduleEntry> List()
    {
        lock (_gate) return LoadUnlocked();
    }

    public ScheduleEntry? Get(string id)
    {
        if (!HexId().IsMatch(id)) return null;
        lock (_gate) return LoadUnlocked().FirstOrDefault(e => e.Id == id);
    }

    /// <summary>Adds a validated entry (new id); returns it.</summary>
    public ScheduleEntry Add(ScheduleEntry e)
    {
        lock (_gate)
        {
            var list = LoadUnlocked();
            e.Id = Ids.NewHexId(12);
            e.CreatedAt = Ids.IsoNow();
            list.Add(e);
            SaveUnlocked(list);
            return e;
        }
    }

    /// <summary>Replaces the entry with the same id (keeps its id and creation time); false when there is none.</summary>
    public bool Update(ScheduleEntry e)
    {
        lock (_gate)
        {
            var list = LoadUnlocked();
            int i = list.FindIndex(x => x.Id == e.Id);
            if (i < 0) return false;
            e.CreatedAt = list[i].CreatedAt;
            list[i] = e;
            SaveUnlocked(list);
            return true;
        }
    }

    /// <summary>Removes the entry and its run logs; false when there is none.</summary>
    public bool Delete(string id)
    {
        lock (_gate)
        {
            var list = LoadUnlocked();
            if (list.RemoveAll(x => x.Id == id) == 0) return false;
            SaveUnlocked(list);
            try { if (Directory.Exists(EntryDir(id))) Directory.Delete(EntryDir(id), recursive: true); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"schedule {id}: logs not removed: {ex.Message}"); }
            return true;
        }
    }

    /// <summary>Newest first.</summary>
    public List<ScheduleRun> Runs(string id)
    {
        if (!HexId().IsMatch(id)) return new List<ScheduleRun>();
        lock (_gate) return LoadRunsUnlocked(id);
    }

    /// <summary>Log file of a run this store knows, else null.</summary>
    public string? LogPath(string id, string runId)
    {
        if (!HexId().IsMatch(id) || !HexId().IsMatch(runId)) return null;
        lock (_gate) return LoadRunsUnlocked(id).Any(r => r.Id == runId) ? Path.Combine(EntryDir(id), runId + ".log") : null;
    }

    /// <summary>Path for a new run's log (the folder is created).</summary>
    public string NewLogPath(string id, string runId)
    {
        Directory.CreateDirectory(EntryDir(id));
        return Path.Combine(EntryDir(id), runId + ".log");
    }

    /// <summary>Adds or updates <paramref name="run"/>; keeps the newest <see cref="KeepRuns"/> and deletes older logs.</summary>
    public void SaveRun(ScheduleRun run)
    {
        lock (_gate)
        {
            var runs = LoadRunsUnlocked(run.EntryId);
            int i = runs.FindIndex(r => r.Id == run.Id);
            if (i >= 0) runs[i] = run; else runs.Insert(0, run);
            foreach (var old in runs.Skip(KeepRuns).ToList())
            {
                runs.Remove(old);
                try { File.Delete(Path.Combine(EntryDir(run.EntryId), old.Id + ".log")); }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"schedule {run.EntryId}: old log not removed: {ex.Message}"); }
            }
            Directory.CreateDirectory(EntryDir(run.EntryId));
            AtomicFile.WriteAllText(RunsPath(run.EntryId), JsonSerializer.Serialize(runs, Json.Indented));
        }
    }

    /// <summary>At start: runs still marked running were cut off when the server stopped.</summary>
    public void MarkInterrupted()
    {
        foreach (var e in List())
        {
            foreach (var r in Runs(e.Id).Where(r => r.Status == RunStatuses.Running))
            {
                r.Status = RunStatuses.Error;
                r.End ??= Ids.IsoNow();
                r.Summary = "PC 서버가 멈춰 실행이 끊겼습니다";
                SaveRun(r);
            }
        }
    }

    private List<ScheduleEntry> LoadUnlocked()
    {
        if (!File.Exists(FilePath)) return new List<ScheduleEntry>();
        try
        {
            var d = JsonSerializer.Deserialize<Doc>(File.ReadAllText(FilePath, Encoding.UTF8), Json.Options);
            return (d?.Entries ?? new List<ScheduleEntry>()).Where(e => HexId().IsMatch(e.Id ?? "")).ToList();
        }
        catch (JsonException ex)
        {
            Log.Error($"schedules.json invalid, ignoring it: {ex.Message}");
            return new List<ScheduleEntry>();
        }
    }

    private void SaveUnlocked(List<ScheduleEntry> list)
    {
        if (File.Exists(FilePath) && LoadUnlockedIsBroken()) File.Copy(FilePath, FilePath + ".bad", overwrite: true);
        AtomicFile.WriteAllText(FilePath, JsonSerializer.Serialize(new Doc { Entries = list }, Json.Indented));
    }

    /// <summary>An unreadable schedules.json is kept as .bad before the first save replaces it.</summary>
    private bool LoadUnlockedIsBroken()
    {
        try { JsonSerializer.Deserialize<Doc>(File.ReadAllText(FilePath, Encoding.UTF8), Json.Options); return false; }
        catch (JsonException) { return true; }
    }

    private List<ScheduleRun> LoadRunsUnlocked(string id)
    {
        var path = RunsPath(id);
        if (!File.Exists(path)) return new List<ScheduleRun>();
        try { return JsonSerializer.Deserialize<List<ScheduleRun>>(File.ReadAllText(path, Encoding.UTF8), Json.Options) ?? new List<ScheduleRun>(); }
        catch (JsonException ex)
        {
            Log.Error($"schedule {id}: runs.json invalid, ignoring it: {ex.Message}");
            return new List<ScheduleRun>();
        }
    }

    private sealed class Doc
    {
        public List<ScheduleEntry> Entries { get; set; } = new();
    }
}
