using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.External;

/// <summary>
/// External consoles seen while the host runs, remembered after they close (recent-externals.json) so the phone's
/// 최근 list can reopen the folder and continue the AI CLI. Entries are per console window (pid + start time) while
/// alive, and every closed one is kept (newest <see cref="MaxEntries"/>) that passes the filter (<see cref="RecentFilter"/>).
/// </summary>
public sealed class RecentExternals
{
    public const int MaxEntries = 200;
    public const string IdPrefix = "rec-";
    public const string Kind = "recent";

    public sealed class Entry
    {
        public string Id { get; set; } = "";
        public string Title { get; set; } = "";
        public string Shell { get; set; } = "";
        public string Cwd { get; set; } = "";
        public string? Agent { get; set; }
        public string LastSeen { get; set; } = "";
        /// <summary>An AI showed in the window's title although no CLI of ours was found (WSL, ssh).</summary>
        [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingDefault)]
        public bool AiSeen { get; set; }

        internal string? FilterAgent => Agent ?? (AiSeen ? "ai" : null);
    }

    private readonly string _path;
    private readonly object _gate = new();
    private readonly Dictionary<string, Entry> _entries = new(StringComparer.Ordinal);
    private HashSet<string> _alive = new(StringComparer.Ordinal);
    private readonly Func<string, string?, bool> _keep;

    /// <param name="shouldRemember">(cwd, agent) =&gt; keep the console (<see cref="RecentFilter.ForThisPc"/>); null keeps all.</param>
    public RecentExternals(string path, Func<string, string?, bool>? shouldRemember = null)
    {
        _path = path;
        _keep = shouldRemember ?? ((_, _) => true);
        Load();
    }

    public static string FileIn(string home) => Path.Combine(home, "recent-externals.json");

    /// <summary>Stable id for a folder + AI CLI (case-insensitive folder, trailing separator ignored).</summary>
    public static string IdFor(string cwd, string? agent)
    {
        var key = Path.TrimEndingDirectorySeparator(cwd.Trim()).ToUpperInvariant() + "|" + (agent ?? "");
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(key));
        return IdPrefix + Convert.ToHexString(hash, 0, 6).ToLowerInvariant();
    }

    /// <summary>Stable id for one console window: its pid + process start time (pids are reused).</summary>
    public static string IdForConsole(int pid, string startTime)
    {
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes($"console|{pid}|{startTime}"));
        return IdPrefix + Convert.ToHexString(hash, 0, 6).ToLowerInvariant();
    }

    /// <summary>Per console when its pid and start time are known, else per folder + AI CLI.</summary>
    public static string KeyFor(SessionDto s) =>
        s.Pid is int pid && !string.IsNullOrEmpty(s.CreatedAt) ? IdForConsole(pid, s.CreatedAt) : IdFor(s.Cwd, s.Agent);

    /// <summary>Drops the status glyphs AI CLIs put in front of the console title ("✳ name", braille spinners).</summary>
    public static string CleanTitle(string title)
    {
        int i = 0;
        while (i < title.Length && (char.IsSymbol(title[i]) || char.IsWhiteSpace(title[i]))) i++;
        return title[i..].Trim();
    }

    /// <summary>The status glyph Claude Code and Codex keep in front of the window title ("✳ name", braille spinner).</summary>
    public static bool IsAiTitle(string? title) =>
        title is { Length: > 2 } && title[1] == ' ' && (title[0] == '\u2733' || title[0] is >= '\u2801' and <= '\u28FF');

    /// <summary>
    /// The PC window (open or closed) runs or once ran an AI CLI. Only those are listed (0.2.223+); plain windows are
    /// still recorded and come back with "AI 없는 PC 창 보기".
    /// </summary>
    public bool HadAi(SessionDto s)
    {
        if (s.Agent != null || s.AiSeen) return true;
        lock (_gate) return _entries.TryGetValue(s.Kind == Kind ? s.Id : KeyFor(s), out var e) && e.FilterAgent != null;
    }

    /// <summary>Command typed into the reopened shell to continue the folder's last AI conversation, or null.</summary>
    public static string? ResumeCommand(string? agent) => agent switch
    {
        "claude" => "claude --continue",
        "gpt" => "codex resume --last", // codex filters sessions by cwd unless --all
        "qwen" => "qwen --continue", // most recent session of the current project
        _ => null,
    };

    private static string FolderName(string cwd)
    {
        var name = Path.GetFileName(Path.TrimEndingDirectorySeparator(cwd));
        return string.IsNullOrEmpty(name) ? cwd : name;
    }

    /// <summary>
    /// Records the consoles alive now. A console missing from <paramref name="alive"/> that was alive before is
    /// treated as closed; its entry then shows in <see cref="Closed"/>. Titles may be empty (light snapshot): the
    /// known title is kept.
    /// </summary>
    public void Observe(IEnumerable<SessionDto> alive)
    {
        var now = Ids.IsoNow();
        lock (_gate)
        {
            bool dirty = false;
            var aliveIds = new HashSet<string>(StringComparer.Ordinal);
            foreach (var s in alive)
            {
                if (string.IsNullOrWhiteSpace(s.Cwd)) continue;
                var id = KeyFor(s);
                _entries.TryGetValue(id, out var e);
                if (!_keep(s.Cwd, s.Agent ?? e?.FilterAgent ?? (s.AiSeen ? "ai" : null)))
                {
                    // not useful (yet): an AI CLI starting later or a cd into a project records it then
                    if (e != null) { _entries.Remove(id); dirty = true; }
                    continue;
                }
                aliveIds.Add(id);
                var title = CleanTitle(s.Title);
                if (e == null)
                {
                    _entries[id] = e = new Entry { Id = id, Cwd = s.Cwd, Agent = s.Agent, Title = title.Length > 0 ? title : FolderName(s.Cwd) };
                    dirty = true;
                }
                else if (title.Length > 0 && !string.Equals(e.Title, title, StringComparison.Ordinal))
                {
                    e.Title = title;
                    dirty = true;
                }
                if (!string.Equals(e.Shell, s.Shell, StringComparison.Ordinal)) { e.Shell = s.Shell; dirty = true; }
                // The console may cd elsewhere; an AI CLI seen once stays remembered (reopening continues it).
                if (!string.Equals(e.Cwd, s.Cwd, StringComparison.OrdinalIgnoreCase)) { e.Cwd = s.Cwd; dirty = true; }
                if (s.Agent != null && !string.Equals(e.Agent, s.Agent, StringComparison.Ordinal)) { e.Agent = s.Agent; dirty = true; }
                if (s.AiSeen && !e.AiSeen && e.Agent == null) { e.AiSeen = true; dirty = true; }
                e.LastSeen = now;
            }
            if (_alive.Any(id => !aliveIds.Contains(id))) dirty = true; // closed: persist its last-seen time
            _alive = aliveIds;
            dirty |= Trim();
            if (dirty) Save();
        }
    }

    /// <summary>Entries whose console is not running now, newest first, as kind=recent sessions.</summary>
    public List<SessionDto> Closed()
    {
        lock (_gate)
        {
            return _entries.Values.Where(e => !_alive.Contains(e.Id))
                .OrderByDescending(e => e.LastSeen, StringComparer.Ordinal)
                .Select(e => new SessionDto
                {
                    Id = e.Id, Kind = Kind, Title = e.Title, Shell = e.Shell, Cwd = e.Cwd, State = "exited",
                    CreatedAt = e.LastSeen, LastActivity = e.LastSeen, Agent = e.Agent, AiSeen = e.FilterAgent != null,
                })
                .ToList();
        }
    }

    public Entry? Get(string id)
    {
        lock (_gate)
        {
            if (!_entries.TryGetValue(id, out var e)) return null;
            return new Entry { Id = e.Id, Title = e.Title, Shell = e.Shell, Cwd = e.Cwd, Agent = e.Agent, LastSeen = e.LastSeen, AiSeen = e.AiSeen };
        }
    }

    public bool Remove(string id)
    {
        lock (_gate)
        {
            if (!_entries.Remove(id)) return false;
            Save();
            return true;
        }
    }

    /// <summary>Writes the current last-seen times (called on shutdown).</summary>
    public void Flush()
    {
        lock (_gate) Save();
    }

    /// <summary>
    /// Every closed console is kept (0.2.97+; before, only the newest per folder), up to the newest
    /// <see cref="MaxEntries"/>; windows without an AI go first.
    /// </summary>
    private bool Trim()
    {
        var closed = _entries.Values.Where(e => !_alive.Contains(e.Id)).ToList();
        if (closed.Count <= MaxEntries) return false;
        foreach (var e in closed.OrderByDescending(e => e.FilterAgent != null).ThenByDescending(e => e.LastSeen, StringComparer.Ordinal).Skip(MaxEntries).ToList())
            _entries.Remove(e.Id);
        return true;
    }

    private void Load()
    {
        if (!File.Exists(_path)) return;
        try
        {
            var list = JsonSerializer.Deserialize<List<Entry>>(File.ReadAllText(_path, Encoding.UTF8), Json.Options);
            if (list == null) return;
            foreach (var e in list.Where(e => !string.IsNullOrWhiteSpace(e.Cwd)))
            {
                if (string.IsNullOrEmpty(e.Id)) e.Id = IdFor(e.Cwd, e.Agent);
                _entries[e.Id] = e;
            }
        }
        catch (Exception ex) when (ex is JsonException or IOException or UnauthorizedAccessException)
        {
            Log.Error($"recent-externals.json unreadable, starting empty: {ex.Message}");
            return;
        }
        RemoveUnwanted();
    }

    /// <summary>
    /// Drops saved entries the filter rejects (cleans files written before 0.2.197), after copying the file to
    /// recent-externals.json.bak-&lt;time&gt;. Nothing to drop: no backup, no write.
    /// </summary>
    private void RemoveUnwanted()
    {
        var drop = _entries.Values.Where(e => !_keep(e.Cwd, e.FilterAgent)).Select(e => e.Id).ToList();
        if (drop.Count == 0) return;
        int total = _entries.Count;
        var backup = $"{_path}.bak-{DateTime.Now:yyyyMMdd-HHmmss}";
        try
        {
            File.Copy(_path, backup, overwrite: true);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log.Error($"recent-externals.json backup failed, keeping all entries: {ex.Message}");
            return;
        }
        foreach (var id in drop) _entries.Remove(id);
        Save();
        Log.Info($"recent-externals: removed {drop.Count} of {total} entries (no AI CLI and no project folder, or in temp); backup {Path.GetFileName(backup)}");
    }

    private void Save()
    {
        try
        {
            var dir = Path.GetDirectoryName(_path);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            var tmp = _path + ".tmp";
            var list = _entries.Values.OrderByDescending(e => e.LastSeen, StringComparer.Ordinal).ToList();
            File.WriteAllText(tmp, JsonSerializer.Serialize(list, Json.Indented), new UTF8Encoding(false));
            File.Move(tmp, _path, overwrite: true);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log.Error($"recent-externals.json save failed: {ex.Message}");
        }
    }
}
