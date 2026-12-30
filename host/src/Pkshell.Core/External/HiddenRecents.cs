using System.Text;
using System.Text.Json;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Core.External;

/// <summary>
/// hidden-recents.json: past sessions the user cleaned off 최근. Only the list entry goes; the record and the AI
/// conversation stay. A record is hidden as it was (id + last activity), so the folder comes back by itself once it is
/// used again: that makes a new record, or a later activity.
/// </summary>
public sealed class HiddenRecents
{
    /// <summary>Far above the records the host keeps (200 sessions + 200 consoles); the oldest marks go first.</summary>
    private const int MaxEntries = 2000;

    public sealed class Entry
    {
        public string Id { get; set; } = "";
        public string Cwd { get; set; } = "";
        public string LastActivity { get; set; } = "";
    }

    private readonly string _path;
    private readonly object _gate = new();
    private List<Entry> _entries = [];

    public HiddenRecents(string home)
    {
        _path = Path.Combine(home, "hidden-recents.json");
        if (!File.Exists(_path)) return;
        try { _entries = JsonSerializer.Deserialize<List<Entry>>(File.ReadAllText(_path, Encoding.UTF8), Json.Options) ?? []; }
        catch (Exception ex) when (ex is JsonException or IOException or UnauthorizedAccessException)
        {
            Log.Error($"hidden-recents.json unreadable, showing every record: {ex.Message}");
        }
    }

    public Func<SessionDto, bool> Filter()
    {
        lock (_gate)
        {
            var marks = _entries.GroupBy(e => e.Id, StringComparer.Ordinal).ToDictionary(g => g.Key, g => g.Last().LastActivity, StringComparer.Ordinal);
            return s => marks.TryGetValue(s.Id, out var at) && string.CompareOrdinal(s.LastActivity, at) <= 0;
        }
    }

    /// <summary>Throws IOException / UnauthorizedAccessException when it cannot be saved (nothing is hidden then).</summary>
    public void Hide(IReadOnlyCollection<SessionDto> records)
    {
        var ids = records.Select(r => r.Id).ToHashSet(StringComparer.Ordinal);
        Change(list =>
        {
            list.RemoveAll(e => ids.Contains(e.Id));
            list.AddRange(records.Select(r => new Entry { Id = r.Id, Cwd = r.Cwd, LastActivity = r.LastActivity }));
            if (list.Count > MaxEntries) list.RemoveRange(0, list.Count - MaxEntries);
        });
    }

    /// <summary>실행 취소. Returns how many marks were taken away.</summary>
    public int Restore(IReadOnlyCollection<string> ids)
    {
        var set = ids.ToHashSet(StringComparer.Ordinal);
        int n = 0;
        Change(list => n = list.RemoveAll(e => set.Contains(e.Id)));
        return n;
    }

    private void Change(Action<List<Entry>> edit)
    {
        lock (_gate)
        {
            var next = new List<Entry>(_entries);
            edit(next);
            AtomicFile.WriteAllText(_path, JsonSerializer.Serialize(next, Json.Indented));
            _entries = next;
        }
    }
}
