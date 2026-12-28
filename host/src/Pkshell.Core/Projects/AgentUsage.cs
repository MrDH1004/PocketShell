using System.Diagnostics;
using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Pkshell.Core.Projects;

/// <summary>Token counts of Claude Code API calls (the <c>message.usage</c> of assistant entries).</summary>
public sealed class TokenCountsDto
{
    public long Input { get; set; }
    public long Output { get; set; }
    public long CacheWrite { get; set; }
    public long CacheRead { get; set; }
    /// <summary>All four added up (what ccusage calls total tokens).</summary>
    public long Total => Input + Output + CacheWrite + CacheRead;

    internal void Add(ClaudeUsageEntry e)
    {
        Input += e.Input;
        Output += e.Output;
        CacheWrite += e.CacheWrite;
        CacheRead += e.CacheRead;
    }
}

/// <summary>The current 5-hour block, estimated the way ccusage does (Claude's real window is not written locally).</summary>
public sealed class ClaudeWindowDto
{
    public string Start { get; set; } = "";
    /// <summary>Estimated reset (start + 5 h).</summary>
    public string End { get; set; } = "";
    public TokenCountsDto Tokens { get; set; } = new();
}

public sealed class ClaudeUsageDto
{
    public TokenCountsDto Today { get; set; } = new();
    /// <summary>Null when the last block has ended (no Claude Code call in the last 5 h window).</summary>
    public ClaudeWindowDto? Window { get; set; }
    /// <summary>Always true: <see cref="Window"/> is an estimate from the local logs.</summary>
    public bool Estimated { get; set; } = true;
    /// <summary>Real plan limits from the oh-my-claudecode HUD cache (0.2.195+), null when there is no fresh cache.</summary>
    public ClaudeLimitsDto? Limits { get; set; }
}

/// <summary>Claude plan usage as Anthropic reported it to the oh-my-claudecode HUD (its cache file, read-only).</summary>
public sealed class ClaudeLimitsDto
{
    public double? WeeklyPercent { get; set; }
    public string? WeeklyResetsAt { get; set; }
    public double? FiveHourPercent { get; set; }
    public string? FiveHourResetsAt { get; set; }
    /// <summary>Per-model weekly limits ("Fable 7%").</summary>
    public List<ClaudeLimitBucketDto> Buckets { get; set; } = new();
    /// <summary>When the HUD last got these numbers (ISO UTC).</summary>
    public string At { get; set; } = "";
    /// <summary>Where the numbers come from: "hud-cache".</summary>
    public string Source { get; set; } = ClaudeHudUsage.SourceName;
}

public sealed class ClaudeLimitBucketDto
{
    public string Label { get; set; } = "";
    public double Percent { get; set; }
    public string? ResetsAt { get; set; }
}

/// <summary>One Codex rate-limit window (<c>rate_limits.primary|secondary</c> of the newest token_count event).</summary>
public sealed class CodexLimitDto
{
    /// <summary>"primary" | "secondary".</summary>
    public string Name { get; set; } = "";
    public double UsedPercent { get; set; }
    public int WindowMinutes { get; set; }
    /// <summary>When the window resets (ISO UTC).</summary>
    public string? ResetsAt { get; set; }
}

public sealed class CodexUsageDto
{
    public List<CodexLimitDto> Limits { get; set; } = new();
    public string? Plan { get; set; }
    /// <summary>When these numbers were current (ISO UTC): the live fetch, or the last Codex reply for "rollout".</summary>
    public string? At { get; set; }
    /// <summary>"live" (OpenAI's usage endpoint) or "rollout" (the newest local Codex session file).</summary>
    public string Source { get; set; } = CodexUsage.SourceRollout;
}

public sealed class UsageDto
{
    public ClaudeUsageDto? Claude { get; set; }
    public CodexUsageDto? Codex { get; set; }
    /// <summary>When this was computed (ISO UTC).</summary>
    public string At { get; set; } = "";
}

/// <param name="Key">message.id + requestId (Claude Code writes one line per content block with the same usage); null = no dedup.</param>
public sealed record ClaudeUsageEntry(DateTime Time, string? Key, long Input, long Output, long CacheWrite, long CacheRead);

/// <summary>
/// Claude Code usage from the local transcripts (<c>&lt;claude&gt;\projects\**\*.jsonl</c>), read-only and incrementally:
/// files not written within <see cref="Lookback"/> are skipped, a new file is read backwards from its end only until
/// entries older than that, and later scans read only what was appended.
/// </summary>
public sealed class ClaudeUsageScanner
{
    public static readonly TimeSpan Lookback = TimeSpan.FromHours(30);
    public static readonly TimeSpan BlockLength = TimeSpan.FromHours(5);
    private const int Chunk = 4 << 20;
    /// <summary>A single line longer than this is skipped (never a usage line).</summary>
    private const int MaxLine = 64 << 20;

    private sealed class FileState
    {
        public long ReadTo;
        public long Length;
        public List<ClaudeUsageEntry> Entries = new();
    }

    private readonly Dictionary<string, FileState> _files = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>Bytes read by the last <see cref="Scan"/> (for the log).</summary>
    public long LastBytesRead { get; private set; }

    /// <summary>All entries from the last <see cref="Lookback"/> of every transcript under <paramref name="claudeDir"/>.</summary>
    public List<ClaudeUsageEntry> Scan(string claudeDir, DateTime nowUtc)
    {
        LastBytesRead = 0;
        var cutoff = nowUtc - Lookback;
        var root = Path.Combine(claudeDir, "projects");
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var all = new List<ClaudeUsageEntry>();
        IEnumerable<string> files;
        try { files = Directory.Exists(root) ? Directory.EnumerateFiles(root, "*.jsonl", SearchOption.AllDirectories).ToList() : new List<string>(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { files = new List<string>(); }
        foreach (var f in files)
        {
            try
            {
                var info = new FileInfo(f);
                if (!info.Exists || info.LastWriteTimeUtc < cutoff) continue;
                seen.Add(f);
                if (!_files.TryGetValue(f, out var st) || info.Length < st.Length)
                {
                    st = new FileState();
                    _files[f] = st;
                    ReadBackward(f, st, cutoff);
                }
                else if (info.Length > st.ReadTo)
                {
                    ReadForward(f, st);
                }
                st.Length = info.Length;
                st.Entries.RemoveAll(e => e.Time < cutoff);
                all.AddRange(st.Entries);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { _files.Remove(f); }
        }
        foreach (var gone in _files.Keys.Where(k => !seen.Contains(k)).ToList()) _files.Remove(gone);
        return all;
    }

    /// <summary>First read of a file: from its last complete line backwards, until an entry older than <paramref name="cutoff"/>.</summary>
    private void ReadBackward(string path, FileState st, DateTime cutoff)
    {
        using var fs = Open(path);
        long len = fs.Length;
        st.ReadTo = LastLineEnd(fs, len);
        long end = st.ReadTo;
        byte[] carry = Array.Empty<byte>(); // the start of a line whose beginning is in the next (earlier) block
        var found = new List<ClaudeUsageEntry>();
        while (end > 0)
        {
            long start = Math.Max(0, end - Chunk);
            var buf = new byte[(int)(end - start) + carry.Length];
            fs.Position = start;
            fs.ReadExactly(buf, 0, (int)(end - start));
            LastBytesRead += end - start;
            carry.CopyTo(buf, (int)(end - start));
            int first = 0;
            if (start > 0)
            {
                int nl = Array.IndexOf(buf, (byte)'\n');
                if (nl < 0)
                {
                    carry = buf.Length > MaxLine ? Array.Empty<byte>() : buf;
                    end = start;
                    continue;
                }
                first = nl + 1;
            }
            var block = new List<ClaudeUsageEntry>();
            DateTime oldest = DateTime.MaxValue;
            ForEachLine(buf, first, buf.Length, (b, o, n) =>
            {
                if (TryParseClaude(b, o, n, out var e))
                {
                    if (e.Time < oldest) oldest = e.Time;
                    if (e.Time >= cutoff) block.Add(e);
                }
            });
            found.InsertRange(0, block);
            carry = buf[..first];
            end = start;
            if (oldest < cutoff) break; // appended in time order: everything before is older still
        }
        st.Entries = found;
    }

    /// <summary>Later reads: only the complete lines appended since the last one.</summary>
    private void ReadForward(string path, FileState st)
    {
        using var fs = Open(path);
        long len = fs.Length;
        long pos = st.ReadTo;
        while (pos < len)
        {
            int n = (int)Math.Min(Chunk, len - pos);
            var buf = new byte[n];
            fs.Position = pos;
            fs.ReadExactly(buf);
            LastBytesRead += n;
            int last = Array.LastIndexOf(buf, (byte)'\n');
            if (last < 0)
            {
                if (pos + n >= len) break; // a line still being written
                pos = SkipLine(fs, pos + n); // longer than a chunk: not a usage line
                continue;
            }
            ForEachLine(buf, 0, last + 1, (b, o, c) =>
            {
                if (TryParseClaude(b, o, c, out var e)) st.Entries.Add(e);
            });
            pos += last + 1;
        }
        st.ReadTo = pos;
    }

    private static FileStream Open(string path) =>
        new(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1, FileOptions.None);

    /// <summary>Position after the last '\n' (0 when none): a last line without one is still being written.</summary>
    private static long LastLineEnd(FileStream fs, long len)
    {
        long end = len;
        var block = new byte[64 * 1024];
        while (end > 0)
        {
            long start = Math.Max(0, end - block.Length);
            int n = (int)(end - start);
            fs.Position = start;
            fs.ReadExactly(block, 0, n);
            int nl = Array.LastIndexOf(block, (byte)'\n', n - 1);
            if (nl >= 0) return start + nl + 1;
            end = start;
        }
        return 0;
    }

    private static long SkipLine(FileStream fs, long at)
    {
        fs.Position = at;
        var block = new byte[64 * 1024];
        int n;
        while ((n = fs.Read(block, 0, block.Length)) > 0)
        {
            int nl = Array.IndexOf(block, (byte)'\n', 0, n);
            if (nl >= 0) return fs.Position - n + nl + 1;
        }
        return fs.Length;
    }

    private delegate void LineAction(byte[] buf, int offset, int count);

    private static void ForEachLine(byte[] buf, int from, int to, LineAction action)
    {
        int pos = from;
        while (pos < to)
        {
            int nl = Array.IndexOf(buf, (byte)'\n', pos, to - pos);
            int stop = nl < 0 ? to : nl;
            int n = stop - pos;
            if (n > 0 && buf[stop - 1] == '\r') n--;
            if (n > 0) action(buf, pos, n);
            pos = stop + 1;
        }
    }

    private static readonly byte[] AssistantMark = Encoding.UTF8.GetBytes("\"assistant\"");
    private static readonly byte[] UsageMark = Encoding.UTF8.GetBytes("\"usage\"");

    /// <summary>An assistant entry with usage, else false (also for torn or foreign lines).</summary>
    public static bool TryParseClaude(string line, [System.Diagnostics.CodeAnalysis.NotNullWhen(true)] out ClaudeUsageEntry? entry)
    {
        var b = Encoding.UTF8.GetBytes(line);
        return TryParseClaude(b, 0, b.Length, out entry);
    }

    private static bool TryParseClaude(byte[] buf, int offset, int count, [System.Diagnostics.CodeAnalysis.NotNullWhen(true)] out ClaudeUsageEntry? entry)
    {
        entry = null;
        var span = new ReadOnlySpan<byte>(buf, offset, count);
        // Most bytes are tool results in user lines: skip anything that cannot be an assistant entry with usage.
        if (span.IndexOf(UsageMark) < 0 || span.IndexOf(AssistantMark) < 0) return false;
        try
        {
            using var doc = JsonDocument.Parse(new ReadOnlyMemory<byte>(buf, offset, count));
            var r = doc.RootElement;
            if (r.ValueKind != JsonValueKind.Object) return false;
            if (!r.TryGetProperty("type", out var t) || t.ValueKind != JsonValueKind.String || t.GetString() != "assistant") return false;
            if (!r.TryGetProperty("timestamp", out var ts) || ts.ValueKind != JsonValueKind.String
                || !DateTimeOffset.TryParse(ts.GetString(), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var time)) return false;
            if (!r.TryGetProperty("message", out var m) || m.ValueKind != JsonValueKind.Object) return false;
            if (!m.TryGetProperty("usage", out var u) || u.ValueKind != JsonValueKind.Object) return false;
            string? id = m.TryGetProperty("id", out var mid) && mid.ValueKind == JsonValueKind.String ? mid.GetString() : null;
            string? req = r.TryGetProperty("requestId", out var rq) && rq.ValueKind == JsonValueKind.String ? rq.GetString() : null;
            entry = new ClaudeUsageEntry(time.UtcDateTime, id != null && req != null ? id + ":" + req : null,
                Num(u, "input_tokens"), Num(u, "output_tokens"), Num(u, "cache_creation_input_tokens"), Num(u, "cache_read_input_tokens"));
            return true;
        }
        catch (JsonException) { return false; }
    }

    private static long Num(JsonElement o, string name) =>
        o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out var n) && n > 0 ? n : 0;

    /// <summary>
    /// Today's totals (since <paramref name="todayStartUtc"/>, local midnight) and the active 5-hour block, ccusage's
    /// way: entries in time order (duplicates by message + request id once); an entry after the current block's end
    /// opens a new block starting at its hour (or at the entry itself when that hour is still inside the previous
    /// block); the block is active while <paramref name="nowUtc"/> is before its end. Null when there is no data.
    /// </summary>
    public static ClaudeUsageDto? Summarize(IEnumerable<ClaudeUsageEntry> entries, DateTime nowUtc, DateTime todayStartUtc)
    {
        var keys = new HashSet<string>(StringComparer.Ordinal);
        var list = entries.Where(e => e.Time <= nowUtc && (e.Key == null || keys.Add(e.Key))).OrderBy(e => e.Time).ToList();
        var today = new TokenCountsDto();
        DateTime? blockStart = null, blockEnd = null, first = null;
        var block = new TokenCountsDto();
        foreach (var e in list)
        {
            if (e.Time >= todayStartUtc) today.Add(e);
            if (blockEnd == null || e.Time > blockEnd)
            {
                var hour = new DateTime(e.Time.Year, e.Time.Month, e.Time.Day, e.Time.Hour, 0, 0, DateTimeKind.Utc);
                var start = blockEnd != null && hour < blockEnd ? e.Time : hour;
                blockStart = start;
                blockEnd = start + BlockLength;
                first = e.Time;
                block = new TokenCountsDto();
            }
            block.Add(e);
        }
        ClaudeWindowDto? window = null;
        if (blockStart is { } bs && blockEnd is { } be && first <= nowUtc && nowUtc < be)
            window = new ClaudeWindowDto { Start = Util.Ids.IsoUtc(bs), End = Util.Ids.IsoUtc(be), Tokens = block };
        if (today.Total == 0 && window == null) return null;
        return new ClaudeUsageDto { Today = today, Window = window };
    }
}

/// <summary>
/// The oh-my-claudecode HUD's cache of Anthropic's usage numbers (<c>&lt;claude&gt;\plugins\oh-my-claudecode\.usage-cache-anthropic.json</c>),
/// read-only: <c>{timestamp, data:{weeklyPercent, weeklyResetsAt, scopedWeeklyBuckets[], fiveHour…}, error, lastSuccessAt}</c>.
/// Only fields named here are read (never <c>credentialIdentity</c>).
/// </summary>
public static class ClaudeHudUsage
{
    public const string SourceName = "hud-cache";
    /// <summary>A cache whose last success is older than this is not shown.</summary>
    public static readonly TimeSpan MaxAge = TimeSpan.FromMinutes(30);
    private const int MaxBytes = 64 << 10;

    public static string CachePath(string claudeDir) => Path.Combine(claudeDir, "plugins", "oh-my-claudecode", ".usage-cache-anthropic.json");

    /// <summary>The cache's numbers, null when the file is missing, unreadable, odd or stale.</summary>
    public static ClaudeLimitsDto? Read(string claudeDir, DateTime nowUtc)
    {
        var path = CachePath(claudeDir);
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists || info.Length > MaxBytes) return null;
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            using var reader = new StreamReader(fs, Encoding.UTF8);
            return Parse(reader.ReadToEnd(), nowUtc);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return null; }
    }

    public static ClaudeLimitsDto? Parse(string json, DateTime nowUtc)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var r = doc.RootElement;
            if (r.ValueKind != JsonValueKind.Object || !r.TryGetProperty("data", out var d) || d.ValueKind != JsonValueKind.Object) return null;
            // Freshness: the last successful fetch (an error after it keeps the old numbers in "data").
            var at = Millis(r, "lastSuccessAt") ?? (r.TryGetProperty("error", out var err) && err.ValueKind == JsonValueKind.False ? Millis(r, "timestamp") : null);
            if (at is not { } when || when > nowUtc.AddMinutes(5) || nowUtc - when > MaxAge) return null;
            var dto = new ClaudeLimitsDto { At = Util.Ids.IsoUtc(when) };
            (dto.WeeklyPercent, dto.WeeklyResetsAt) = Window(d, nowUtc, "weekly", "sevenDay");
            (dto.FiveHourPercent, dto.FiveHourResetsAt) = Window(d, nowUtc, "fiveHour", "session");
            if (d.TryGetProperty("scopedWeeklyBuckets", out var buckets) && buckets.ValueKind == JsonValueKind.Array)
            {
                foreach (var b in buckets.EnumerateArray())
                {
                    if (b.ValueKind != JsonValueKind.Object || Percent(b, "percent", "utilization") is not { } p) continue;
                    var reset = Time(b, "resetsAt", "resets_at");
                    if (reset != null && reset <= nowUtc) continue;
                    var label = Str(b, "label") ?? Str(b, "id");
                    if (string.IsNullOrWhiteSpace(label)) continue;
                    dto.Buckets.Add(new ClaudeLimitBucketDto { Label = label.Trim(), Percent = p, ResetsAt = reset is { } rt ? Util.Ids.IsoUtc(rt) : null });
                }
            }
            return dto.WeeklyPercent == null && dto.FiveHourPercent == null && dto.Buckets.Count == 0 ? null : dto;
        }
        catch (Exception ex) when (ex is JsonException or ArgumentOutOfRangeException) { return null; }
    }

    /// <summary>
    /// A limit window under any of the known spellings: <c>{name}Percent</c> + <c>{name}ResetsAt</c>, or an object
    /// <c>{name}: {percent|utilization, resetsAt|resets_at}</c>. A window that has already reset is dropped.
    /// </summary>
    private static (double?, string?) Window(JsonElement d, DateTime nowUtc, params string[] names)
    {
        foreach (var n in names)
        {
            double? p = Percent(d, n + "Percent", n + "Utilization");
            DateTime? reset = Time(d, n + "ResetsAt", n + "ResetAt");
            if (p == null && d.TryGetProperty(n, out var o) && o.ValueKind == JsonValueKind.Object)
            {
                p = Percent(o, "percent", "utilization", "usedPercent");
                reset = Time(o, "resetsAt", "resets_at", "resetAt");
            }
            if (p == null) continue;
            if (reset != null && reset <= nowUtc) return (null, null);
            return (p, reset is { } rt ? Util.Ids.IsoUtc(rt) : null);
        }
        return (null, null);
    }

    private static double? Percent(JsonElement o, params string[] names)
    {
        foreach (var n in names)
            if (o.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetDouble(out var p) && double.IsFinite(p))
                return Math.Clamp(p, 0, 100);
        return null;
    }

    private static DateTime? Time(JsonElement o, params string[] names)
    {
        foreach (var n in names)
        {
            if (!o.TryGetProperty(n, out var v)) continue;
            if (v.ValueKind == JsonValueKind.String && DateTimeOffset.TryParse(v.GetString(), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var t))
                return t.UtcDateTime;
            if (v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out var ms) && ms > 0)
                return ms > 100_000_000_000 ? DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime : DateTimeOffset.FromUnixTimeSeconds(ms).UtcDateTime;
        }
        return null;
    }

    private static DateTime? Millis(JsonElement o, string name) =>
        o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out var ms) && ms > 0 && ms < 253_402_300_799_000
            ? DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime : null;

    private static string? Str(JsonElement o, string name) => o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
}

/// <summary>Codex plan limits: the <c>rate_limits</c> of the newest <c>token_count</c> event in the rollouts.</summary>
public static class CodexUsage
{
    public const string SourceRollout = "rollout";
    private const int TailBytes = 2 << 20;
    private const int FilesToTry = 3;

    /// <summary>Limits from the most recently written rollouts (tail only), windows already reset shown as 0% with no reset time. Null when none.</summary>
    public static CodexUsageDto? Latest(string codexDir, DateTime nowUtc)
    {
        var root = Path.Combine(codexDir, "sessions");
        if (!Directory.Exists(root)) return null;
        List<(string Path, DateTime Written)> files;
        try
        {
            files = Directory.EnumerateFiles(root, "rollout-*.jsonl", SearchOption.AllDirectories)
                .Select(f => (f, File.GetLastWriteTimeUtc(f))).OrderByDescending(x => x.Item2).Take(FilesToTry).ToList();
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return null; }
        foreach (var (path, _) in files)
        {
            string text;
            try { text = Tail(path); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { continue; }
            var lines = text.Split('\n');
            for (int i = lines.Length - 1; i >= 0; i--)
            {
                if (!lines[i].Contains("\"rate_limits\"", StringComparison.Ordinal)) continue;
                if (ParseRateLimits(lines[i], nowUtc) is { } dto) return dto.Limits.Count > 0 ? dto : null;
            }
        }
        return null;
    }

    private static string Tail(string path)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        long start = Math.Max(0, fs.Length - TailBytes);
        var buf = new byte[fs.Length - start];
        fs.Position = start;
        fs.ReadExactly(buf);
        return Encoding.UTF8.GetString(buf);
    }

    /// <summary>
    /// A token_count event line → its limits; null when the line is not one or has no rate_limits (older Codex).
    /// A window whose reset time has passed shows 0% with no reset time (its percent was from before the reset; the next
    /// reset is unknown until Codex runs again).
    /// </summary>
    public static CodexUsageDto? ParseRateLimits(string line, DateTime nowUtc)
    {
        try
        {
            using var doc = JsonDocument.Parse(line);
            var r = doc.RootElement;
            if (r.ValueKind != JsonValueKind.Object || !r.TryGetProperty("payload", out var p) || p.ValueKind != JsonValueKind.Object) return null;
            if (!p.TryGetProperty("type", out var t) || t.ValueKind != JsonValueKind.String || t.GetString() != "token_count") return null;
            if (!p.TryGetProperty("rate_limits", out var rl) || rl.ValueKind != JsonValueKind.Object) return null;
            var dto = new CodexUsageDto
            {
                Plan = rl.TryGetProperty("plan_type", out var pt) && pt.ValueKind == JsonValueKind.String ? pt.GetString() : null,
                At = r.TryGetProperty("timestamp", out var ts) && ts.ValueKind == JsonValueKind.String
                     && DateTimeOffset.TryParse(ts.GetString(), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var at)
                    ? Util.Ids.IsoUtc(at.UtcDateTime) : null,
            };
            foreach (var name in new[] { "primary", "secondary" })
            {
                if (!rl.TryGetProperty(name, out var w) || w.ValueKind != JsonValueKind.Object) continue;
                if (!w.TryGetProperty("used_percent", out var up) || up.ValueKind != JsonValueKind.Number) continue;
                var limit = new CodexLimitDto
                {
                    Name = name,
                    UsedPercent = Math.Clamp(up.GetDouble(), 0, 100),
                    WindowMinutes = w.TryGetProperty("window_minutes", out var wm) && wm.ValueKind == JsonValueKind.Number && wm.TryGetInt32(out var m) ? m : 0,
                };
                if (w.TryGetProperty("resets_at", out var ra) && ra.ValueKind == JsonValueKind.Number && ra.TryGetInt64(out var sec))
                {
                    var reset = DateTimeOffset.FromUnixTimeSeconds(sec).UtcDateTime;
                    if (reset <= nowUtc) limit.UsedPercent = 0;
                    else limit.ResetsAt = Util.Ids.IsoUtc(reset);
                }
                dto.Limits.Add(limit);
            }
            return dto;
        }
        catch (Exception ex) when (ex is JsonException or ArgumentOutOfRangeException or FormatException) { return null; }
    }
}

/// <summary>
/// Codex plan limits straight from OpenAI, as Codex CLI's <c>/status</c> gets them (codex-rs backend-client
/// <c>rate_limit_status_url</c>): <c>GET https://chatgpt.com/backend-api/wham/usage</c> with the ChatGPT login of
/// <c>&lt;codex&gt;\auth.json</c> (<c>Authorization: Bearer tokens.access_token</c>, <c>chatgpt-account-id: tokens.account_id</c>).
/// auth.json is only read (never refreshed or written) and the token is never logged. A result is kept for
/// <see cref="Ttl"/>; after a failure the next try waits <see cref="Ttl"/>, doubling up to <see cref="MaxBackoff"/>.
/// </summary>
public sealed class CodexLiveUsage
{
    public const string SourceName = "live";
    public const string Url = "https://chatgpt.com/backend-api/wham/usage";
    public static readonly TimeSpan Ttl = TimeSpan.FromMinutes(5);
    public static readonly TimeSpan MaxBackoff = TimeSpan.FromMinutes(60);
    private const int MaxAuthBytes = 64 << 10;
    private const int MaxBodyBytes = 256 << 10;

    private readonly HttpClient _http;
    private CodexUsageDto? _last;
    private DateTime _lastAt;
    private DateTime _nextTry;
    private TimeSpan _backoff = Ttl;

    /// <summary>Why the last try failed (no secrets), null after a success.</summary>
    public string? LastError { get; private set; }

    public CodexLiveUsage(HttpMessageHandler? handler = null)
    {
        _http = handler == null ? new HttpClient() : new HttpClient(handler, disposeHandler: false);
        _http.Timeout = TimeSpan.FromSeconds(5);
    }

    /// <summary>The live limits, from cache within <see cref="Ttl"/>; null when unavailable (see <see cref="LastError"/>).</summary>
    public async Task<CodexUsageDto?> GetAsync(string codexDir, DateTime nowUtc)
    {
        if (_last != null && nowUtc - _lastAt < Ttl) return _last;
        if (nowUtc < _nextTry) return null;
        string? error;
        CodexUsageDto? dto = null;
        if (ReadAuth(Path.Combine(codexDir, "auth.json"), out var token, out var account, out error))
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, Url);
                req.Headers.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", token);
                if (!string.IsNullOrEmpty(account)) req.Headers.TryAddWithoutValidation("chatgpt-account-id", account);
                req.Headers.TryAddWithoutValidation("User-Agent", "codex-cli");
                using var res = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false);
                if (!res.IsSuccessStatusCode) error = "HTTP " + (int)res.StatusCode;
                else if (res.Content.Headers.ContentLength > MaxBodyBytes) error = "response too large";
                else
                {
                    var body = await res.Content.ReadAsStringAsync().ConfigureAwait(false);
                    dto = body.Length > MaxBodyBytes ? null : Parse(body, nowUtc);
                    if (dto == null) error = "unexpected response format";
                }
            }
            catch (TaskCanceledException) { error = "timeout"; }
            catch (HttpRequestException ex) { error = "network: " + (ex.HttpRequestError == HttpRequestError.Unknown ? ex.GetType().Name : ex.HttpRequestError.ToString()); }
        }
        if (dto != null)
        {
            _last = dto;
            _lastAt = nowUtc;
            _backoff = Ttl;
            LastError = null;
            return dto;
        }
        _last = null;
        LastError = error;
        _nextTry = nowUtc + _backoff;
        _backoff = TimeSpan.FromTicks(Math.Min(_backoff.Ticks * 2, MaxBackoff.Ticks));
        return null;
    }

    /// <summary>The ChatGPT login's access token and account id; false (with a reason) for no file, an API-key login, or an odd file.</summary>
    private static bool ReadAuth(string path, out string token, out string? account, out string? error)
    {
        token = "";
        account = null;
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists) { error = "no auth.json"; return false; }
            if (info.Length > MaxAuthBytes) { error = "auth.json too large"; return false; }
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            using var doc = JsonDocument.Parse(fs);
            var r = doc.RootElement;
            if (r.ValueKind != JsonValueKind.Object) { error = "auth.json format"; return false; }
            if (r.TryGetProperty("auth_mode", out var mode) && mode.ValueKind == JsonValueKind.String
                && string.Equals(mode.GetString(), "apikey", StringComparison.OrdinalIgnoreCase)) { error = "API-key login (no ChatGPT plan)"; return false; }
            if (!r.TryGetProperty("tokens", out var t) || t.ValueKind != JsonValueKind.Object
                || !t.TryGetProperty("access_token", out var at) || at.ValueKind != JsonValueKind.String || string.IsNullOrWhiteSpace(at.GetString()))
            { error = "no ChatGPT login in auth.json"; return false; }
            token = at.GetString()!.Trim();
            account = t.TryGetProperty("account_id", out var ac) && ac.ValueKind == JsonValueKind.String ? ac.GetString() : null;
            error = null;
            return true;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { error = "auth.json unreadable"; return false; }
        catch (JsonException) { error = "auth.json format"; return false; }
    }

    /// <summary>
    /// The usage response (<c>{plan_type, rate_limit:{primary_window, secondary_window:{used_percent, limit_window_seconds,
    /// reset_at}}}</c>, codex-backend-openapi-models <c>RateLimitStatusPayload</c>) → limits; null when there is no window.
    /// A window whose reset has passed shows 0% with no reset time, as for the rollouts.
    /// </summary>
    public static CodexUsageDto? Parse(string json, DateTime nowUtc)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var r = doc.RootElement;
            if (r.ValueKind != JsonValueKind.Object || !r.TryGetProperty("rate_limit", out var rl) || rl.ValueKind != JsonValueKind.Object) return null;
            var dto = new CodexUsageDto
            {
                Plan = r.TryGetProperty("plan_type", out var pt) && pt.ValueKind == JsonValueKind.String ? pt.GetString() : null,
                At = Util.Ids.IsoUtc(nowUtc),
                Source = SourceName,
            };
            foreach (var name in new[] { "primary", "secondary" })
            {
                if (!rl.TryGetProperty(name + "_window", out var w) || w.ValueKind != JsonValueKind.Object) continue;
                if (!w.TryGetProperty("used_percent", out var up) || up.ValueKind != JsonValueKind.Number || !up.TryGetDouble(out var pct) || !double.IsFinite(pct)) continue;
                long secs = w.TryGetProperty("limit_window_seconds", out var ws) && ws.ValueKind == JsonValueKind.Number && ws.TryGetInt64(out var s) ? s : 0;
                var limit = new CodexLimitDto
                {
                    Name = name,
                    UsedPercent = Math.Clamp(pct, 0, 100),
                    WindowMinutes = secs > 0 ? (int)Math.Min(int.MaxValue, (secs + 59) / 60) : 0, // codex-rs window_minutes_from_seconds
                };
                if (w.TryGetProperty("reset_at", out var ra) && ra.ValueKind == JsonValueKind.Number && ra.TryGetInt64(out var sec) && sec > 0)
                {
                    var reset = DateTimeOffset.FromUnixTimeSeconds(sec).UtcDateTime;
                    if (reset <= nowUtc) limit.UsedPercent = 0;
                    else limit.ResetsAt = Util.Ids.IsoUtc(reset);
                }
                dto.Limits.Add(limit);
            }
            return dto.Limits.Count > 0 ? dto : null;
        }
        catch (Exception ex) when (ex is JsonException or ArgumentOutOfRangeException) { return null; }
    }
}

/// <summary>
/// <c>GET /api/usage</c>: Claude Code tokens (today, current 5-hour block estimate) and Codex plan limits, computed at
/// most every <see cref="Ttl"/> (callers in between get the last result).
/// </summary>
public sealed class AgentUsageService
{
    public static readonly TimeSpan Ttl = TimeSpan.FromSeconds(45);
    private readonly ClaudeUsageScanner _claude = new();
    private readonly SemaphoreSlim _gate = new(1, 1);
    private UsageDto? _last;
    private DateTime _lastAt;
    private readonly Func<string> _claudeDir, _codexDir;
    private readonly CodexLiveUsage _codexLive;
    private string? _codexLogged;

    public AgentUsageService(Func<string> claudeDir, Func<string> codexDir, CodexLiveUsage? codexLive = null)
    {
        _claudeDir = claudeDir;
        _codexDir = codexDir;
        _codexLive = codexLive ?? new CodexLiveUsage();
    }

    public async Task<UsageDto> GetAsync()
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            var now = DateTime.UtcNow;
            if (_last != null && now - _lastAt < Ttl) return _last;
            var live = await _codexLive.GetAsync(_codexDir(), now).ConfigureAwait(false);
            _last = await Task.Run(() => Compute(now, live)).ConfigureAwait(false);
            _lastAt = now;
            return _last;
        }
        finally { _gate.Release(); }
    }

    private UsageDto Compute(DateTime nowUtc, CodexUsageDto? live)
    {
        var sw = Stopwatch.StartNew();
        var entries = _claude.Scan(_claudeDir(), nowUtc);
        long claudeMs = sw.ElapsedMilliseconds;
        var claude = ClaudeUsageScanner.Summarize(entries, nowUtc, DateTime.Today.ToUniversalTime());
        if (ClaudeHudUsage.Read(_claudeDir(), nowUtc) is { } limits)
        {
            claude ??= new ClaudeUsageDto();
            claude.Limits = limits;
        }
        var codex = live ?? CodexUsage.Latest(_codexDir(), nowUtc);
        // Logged when the source or the failure reason changes (not every 45 s).
        var how = live != null ? "live" : $"{(codex != null ? "rollout" : "none")} (live failed: {_codexLive.LastError})";
        if (how != _codexLogged)
        {
            Util.Log.Info("usage: codex source " + how);
            _codexLogged = how;
        }
        if (sw.ElapsedMilliseconds > 500 || _last == null)
            Util.Log.Info($"usage: scanned in {sw.ElapsedMilliseconds} ms (claude {claudeMs} ms, {_claude.LastBytesRead / 1048576.0:F1} MB read, {entries.Count} entries)");
        return new UsageDto { Claude = claude, Codex = codex, At = Util.Ids.IsoUtc(nowUtc) };
    }
}
