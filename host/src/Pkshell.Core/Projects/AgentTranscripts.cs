using System.Collections.Concurrent;
using System.Text.Json;
using System.Text.RegularExpressions;
using Pkshell.Core.External;

namespace Pkshell.Core.Projects;

/// <summary>The conversation file of a running AI CLI. <see cref="Key"/> names it to the phone (no path leaves the PC).</summary>
public sealed record TranscriptRef(string Path, string Key, ChatFormat Format);

/// <summary>Which transcript a session shows, or why none: Agent = "claude" | "codex" | null (no AI CLI running).</summary>
public sealed record TranscriptMatch(string? Agent, TranscriptRef? Transcript, string? Why);

/// <summary>
/// Finds the transcript of the AI CLI running in a session's shell, so the chat view never shows another session's
/// conversation: when the answer is not certain it says so (Transcript null) instead of guessing.
/// <list type="bullet">
/// <item>Claude Code writes <c>&lt;claude&gt;\sessions\&lt;pid&gt;.json</c> {sessionId, cwd, procStart} for each running
/// CLI (procStart = the process creation FILETIME, so a reused pid is told apart); the transcript is
/// <c>projects\&lt;cwd as name&gt;\&lt;sessionId&gt;.jsonl</c>. /clear switches sessionId there, so each read follows it.</item>
/// <item>Codex has no such file: the rollout is the newest <c>sessions\**\rollout-*.jsonl</c> whose session_meta cwd is the
/// CLI's folder, written since the CLI started (a new conversation or a resumed one), from the interactive CLI (not
/// `codex exec`, a sub-agent or the desktop app). Two Codex CLIs in one folder cannot be told apart: unknown.</item>
/// </list>
/// </summary>
public static class AgentTranscripts
{
    private static readonly Regex SessionIdShape = new("^[0-9A-Za-z-]{8,64}$", RegexOptions.CultureInvariant);
    /// <summary>A file written this long before the process start still counts (clock granularity).</summary>
    private static readonly TimeSpan StartSlack = TimeSpan.FromSeconds(2);

    /// <summary>
    /// The transcript for the session whose shell is <paramref name="shellPid"/>: the first AI CLI under it in
    /// <paramref name="procs"/>. <paramref name="startOf"/> = process creation time (UTC), <paramref name="cwdOf"/> =
    /// process working folder; both null when unknown.
    /// </summary>
    public static TranscriptMatch Resolve(int shellPid, string? sessionCwd, IReadOnlyList<ProcEntry> procs,
        Func<int, DateTime?> startOf, Func<int, string?> cwdOf, string claudeDir, string codexDir)
    {
        var found = ExternalConsoles.AgentProcessUnder(shellPid, procs);
        if (found == null) return new TranscriptMatch(null, null, "no AI CLI running in this session");
        var (proc, agent) = found.Value;
        if (agent == "claude")
        {
            if (startOf(proc.Pid) is not { } start) return new TranscriptMatch("claude", null, "cannot read the CLI's start time");
            var (t, why) = Claude(claudeDir, proc.Pid, start);
            return new TranscriptMatch("claude", t, why);
        }
        if (agent == "gpt")
        {
            if (startOf(proc.Pid) is not { } start) return new TranscriptMatch("codex", null, "cannot read the CLI's start time");
            var cwd = cwdOf(proc.Pid) ?? sessionCwd;
            if (string.IsNullOrEmpty(cwd)) return new TranscriptMatch("codex", null, "unknown folder");
            var key = Dir(cwd);
            bool another = procs.Any(p => p.Pid != proc.Pid && IsCodex(p, procs) && Dir(cwdOf(p.Pid)) == key);
            if (another) return new TranscriptMatch("codex", null, "another Codex CLI runs in this folder");
            var (t, why) = Codex(codexDir, cwd, start);
            return new TranscriptMatch("codex", t, why);
        }
        return new TranscriptMatch(agent, null, $"chat view does not support {agent}");
    }

    /// <summary>A Codex CLI process (codex.exe not started by another codex.exe, which would be its helper).</summary>
    private static bool IsCodex(ProcEntry p, IReadOnlyList<ProcEntry> procs) =>
        p.Exe.Equals("codex.exe", StringComparison.OrdinalIgnoreCase)
        && !procs.Any(q => q.Pid == p.ParentPid && q.Exe.Equals("codex.exe", StringComparison.OrdinalIgnoreCase));

    private static string? Dir(string? path) => ProjectFolders.Normalize(path)?.ToUpperInvariant();

    /// <summary>Claude Code: from its <c>sessions\&lt;pid&gt;.json</c>, checked against the process start.</summary>
    public static (TranscriptRef? Transcript, string? Why) Claude(string claudeDir, int pid, DateTime startUtc)
    {
        var info = Path.Combine(claudeDir, "sessions", pid + ".json");
        string? sessionId, cwd;
        long? procStart;
        try
        {
            using var doc = JsonDocument.Parse(File.ReadAllText(info));
            var root = doc.RootElement;
            sessionId = root.TryGetProperty("sessionId", out var s) && s.ValueKind == JsonValueKind.String ? s.GetString() : null;
            cwd = root.TryGetProperty("cwd", out var c) && c.ValueKind == JsonValueKind.String ? c.GetString() : null;
            procStart = root.TryGetProperty("procStart", out var ps) ? ps.ValueKind switch
            {
                JsonValueKind.String when long.TryParse(ps.GetString(), out var v) => v,
                JsonValueKind.Number when ps.TryGetInt64(out var v) => v,
                _ => null,
            } : null;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            return (null, "Claude Code did not record this session (needs a recent Claude Code)");
        }
        // The file of an earlier process that had the same pid: its conversation is not this one.
        if (procStart is not { } fileTime || Math.Abs(fileTime - startUtc.ToFileTimeUtc()) > TimeSpan.TicksPerSecond)
            return (null, "Claude Code's session record belongs to another process");
        if (sessionId == null || !SessionIdShape.IsMatch(sessionId)) return (null, "Claude Code's session record has no session id");

        var projects = Path.Combine(claudeDir, "projects");
        var file = sessionId + ".jsonl";
        if (cwd != null)
        {
            var direct = Path.Combine(projects, AgentHistory.ClaudeName(cwd), file);
            if (File.Exists(direct)) return (new TranscriptRef(direct, sessionId, ChatFormat.Claude), null);
        }
        // Long folder names are shortened by Claude Code: look for the session file in every project folder.
        try
        {
            foreach (var dir in Directory.EnumerateDirectories(projects))
            {
                var p = Path.Combine(dir, file);
                if (File.Exists(p)) return (new TranscriptRef(p, sessionId, ChatFormat.Claude), null);
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
        return (null, "no conversation yet");
    }

    private sealed record CodexMeta(string? Cwd, bool Interactive);

    /// <summary>session_meta of each rollout (its first line never changes), by path.</summary>
    private static readonly ConcurrentDictionary<string, CodexMeta> MetaCache = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>Codex: the newest interactive rollout of <paramref name="cwd"/> written since <paramref name="startUtc"/>.</summary>
    public static (TranscriptRef? Transcript, string? Why) Codex(string codexDir, string cwd, DateTime startUtc)
    {
        var root = Path.Combine(codexDir, "sessions");
        var key = Dir(cwd);
        if (!Directory.Exists(root) || key == null) return (null, "no conversation yet");
        List<string> files;
        try { files = Directory.EnumerateFiles(root, "rollout-*.jsonl", SearchOption.AllDirectories).ToList(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return (null, "cannot list Codex conversations"); }
        if (MetaCache.Count > 20_000) MetaCache.Clear();

        string? best = null;
        DateTime bestTime = DateTime.MinValue;
        var since = startUtc - StartSlack;
        foreach (var f in files)
        {
            DateTime written;
            // Asked per file: a directory listing can show an older time for a file the CLI keeps open.
            try { written = File.GetLastWriteTimeUtc(f); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { continue; }
            if (written < since || written <= bestTime) continue;
            var meta = MetaCache.GetOrAdd(f, ReadCodexMeta);
            if (!meta.Interactive || Dir(meta.Cwd) != key) continue;
            best = f;
            bestTime = written;
        }
        return best != null
            ? (new TranscriptRef(best, Path.GetFileNameWithoutExtension(best), ChatFormat.Codex), null)
            : (null, "no conversation yet");
    }

    private static CodexMeta ReadCodexMeta(string file)
    {
        try
        {
            using var fs = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            using var r = new StreamReader(fs);
            var first = r.ReadLine();
            if (first == null) return new CodexMeta(null, false);
            using var doc = JsonDocument.Parse(first);
            var e = doc.RootElement;
            if (!e.TryGetProperty("payload", out var p) || p.ValueKind != JsonValueKind.Object) return new CodexMeta(null, false);
            var cwd = p.TryGetProperty("cwd", out var c) && c.ValueKind == JsonValueKind.String ? c.GetString() : null;
            return new CodexMeta(cwd, IsInteractive(p));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            return new CodexMeta(null, false);
        }
    }

    /// <summary>The terminal CLI's own conversation: not `codex exec`, not a sub-agent thread, not the desktop app.</summary>
    internal static bool IsInteractive(JsonElement payload)
    {
        if (payload.TryGetProperty("source", out var src))
        {
            if (src.ValueKind == JsonValueKind.Object) return false; // {"subagent": ...}
            if (src.ValueKind == JsonValueKind.String && src.GetString() is "exec" or "mcp") return false;
        }
        if (payload.TryGetProperty("thread_source", out var ts) && ts.ValueKind == JsonValueKind.String && ts.GetString() == "subagent") return false;
        if (payload.TryGetProperty("parent_thread_id", out var parent) && parent.ValueKind == JsonValueKind.String) return false;
        if (payload.TryGetProperty("originator", out var o) && o.ValueKind == JsonValueKind.String)
        {
            var origin = o.GetString() ?? "";
            if (origin.Contains("exec", StringComparison.OrdinalIgnoreCase) || origin.Contains("Desktop", StringComparison.OrdinalIgnoreCase)) return false;
        }
        return true;
    }
}
