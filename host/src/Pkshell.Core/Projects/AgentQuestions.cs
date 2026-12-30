using System.Diagnostics;
using System.Text.Json;

namespace Pkshell.Core.Projects;

/// <summary>One thing the person asked in a session's AI conversation.</summary>
/// <param name="Id">The same id as in the chat view (<see cref="ChatMessage.Id"/>), so the phone can go there.</param>
/// <param name="Earlier">From the conversation this one was continued from: not in the chat view.</param>
public sealed record AgentQuestion(string Id, string Text, string? Time, int Images, bool Earlier);

/// <summary>All questions of a conversation, oldest first, or how far reading got (<see cref="Percent"/>) when it needs another call.</summary>
public sealed record QuestionList(bool Done, int Percent, List<AgentQuestion> Questions);

/// <summary>
/// Everything the person asked in a transcript, from its beginning (the chat view reads only the end). What counts as a
/// question is the chat view's rule (<see cref="AgentChat"/>). Transcripts reach hundreds of MB and only grow: each file
/// is read once, then only what was appended. Kept in memory only, for the few conversations looked at last.
/// </summary>
public sealed class AgentQuestions
{
    private const int MaxFiles = 8;
    private const int BlockBytes = 4 << 20;
    /// <summary>A longer line is skipped (the longest seen are pictures of a few MB).</summary>
    private const int MaxLineBytes = 64 << 20;
    /// <summary>How many conversations back a continued one is followed.</summary>
    private const int MaxEarlier = 10;
    /// <summary>The same words this close together are one message recorded twice.</summary>
    private static readonly TimeSpan SameMessage = TimeSpan.FromSeconds(5);

    private readonly object _gate = new();
    private readonly LinkedList<Index> _recent = new();

    /// <summary>Reads for about <paramref name="budget"/>; not Done = call again, it goes on from there.</summary>
    public QuestionList Read(TranscriptRef t, TimeSpan budget)
    {
        var clock = Stopwatch.StartNew();
        var index = For(t.Path, t.Format);
        lock (index)
        {
            if (!index.Advance(clock, budget)) return new QuestionList(false, index.Percent, []);
            var own = index.Questions;
            var earlier = new List<AgentQuestion>();
            if (t.Format == ChatFormat.Claude && !Earlier(index, clock, budget, earlier)) return new QuestionList(false, 99, []);
            return new QuestionList(true, 100, [.. earlier, .. own.Select(q => q.Question)]);
        }
    }

    private Index For(string path, ChatFormat format)
    {
        lock (_gate)
        {
            var node = _recent.First;
            while (node != null && !node.Value.Path.Equals(path, StringComparison.OrdinalIgnoreCase)) node = node.Next;
            if (node != null) _recent.Remove(node);
            var index = node?.Value ?? new Index(path, format);
            _recent.AddFirst(index);
            while (_recent.Count > MaxFiles) _recent.RemoveLast();
            return index;
        }
    }

    /// <summary>
    /// Questions of the conversations <paramref name="index"/> was continued from that it has no copy of. Followed only when
    /// both files say so: this one names the other as its origin, and the other ends with "continued in" this one. (A
    /// conversation started over with /clear names its origin too, but is another conversation.)
    /// </summary>
    private bool Earlier(Index index, Stopwatch clock, TimeSpan budget, List<AgentQuestion> into)
    {
        var known = index.Questions.Select(q => q.Uuid).OfType<string>().ToHashSet(StringComparer.Ordinal);
        var visited = new HashSet<string>(StringComparer.Ordinal) { index.SessionId };
        var at = index;
        for (int depth = 0; depth < MaxEarlier; depth++)
        {
            Index? parent = null;
            foreach (var id in at.Origins)
            {
                if (visited.Contains(id) || Find(at.Path, id) is not { } path) continue;
                var candidate = For(path, ChatFormat.Claude);
                // Another request may hold that file while it waits for this one: never wait for it.
                if (!Monitor.TryEnter(candidate)) return false;
                try
                {
                    if (!candidate.Advance(clock, budget)) return false;
                    if (!candidate.ContinuedIn.TryGetValue(at.SessionId, out int count)) continue;
                    var own = candidate.Questions.Take(count).Where(q => q.Uuid == null || known.Add(q.Uuid));
                    into.InsertRange(0, own.Select(q => q.Question with { Earlier = true }));
                    parent = candidate;
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { continue; }
                finally { Monitor.Exit(candidate); }
                break;
            }
            if (parent == null) return true;
            visited.Add(parent.SessionId);
            at = parent;
        }
        return true;
    }

    /// <summary>The transcript of session <paramref name="id"/>: beside <paramref name="near"/>, or in another project folder.</summary>
    private static string? Find(string near, string id)
    {
        if (!Guid.TryParse(id, out _)) return null;
        var dir = Path.GetDirectoryName(near);
        if (dir == null) return null;
        var beside = Path.Combine(dir, id + ".jsonl");
        if (File.Exists(beside)) return beside;
        try
        {
            return Path.GetDirectoryName(dir) is { } projects
                ? Directory.EnumerateDirectories(projects).Select(d => Path.Combine(d, id + ".jsonl")).FirstOrDefault(File.Exists)
                : null;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return null; }
    }

    private sealed record Entry(AgentQuestion Question, string? Uuid);

    /// <summary>One transcript, read up to <see cref="_at"/>. Used under its own lock.</summary>
    private sealed class Index(string path, ChatFormat format)
    {
        private long _at;
        private long _length;

        public string Path { get; } = path;
        public string SessionId { get; } = System.IO.Path.GetFileNameWithoutExtension(path);
        public List<Entry> Questions { get; } = [];
        /// <summary>Conversations this one was forked from.</summary>
        public HashSet<string> Origins { get; } = new(StringComparer.Ordinal);
        /// <summary>Conversations that go on from this one, and how many questions this one had then.</summary>
        public Dictionary<string, int> ContinuedIn { get; } = new(StringComparer.Ordinal);
        public int Percent => _length > 0 ? (int)(_at * 100 / _length) : 100;

        /// <summary>Reads what was appended since the last call; false when the budget ran out before the end.</summary>
        public bool Advance(Stopwatch clock, TimeSpan budget)
        {
            using var fs = new FileStream(Path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1, FileOptions.SequentialScan);
            _length = fs.Length;
            if (_length < _at) Reset(); // another file by now
            if (_at >= _length) return true;
            fs.Position = _at;
            var buf = new byte[Math.Min(BlockBytes, _length - _at + 1)];
            int have = 0;
            int n;
            while ((n = fs.Read(buf, have, buf.Length - have)) > 0)
            {
                int searched = have;
                have += n;
                int pos = 0;
                while (true)
                {
                    int from = Math.Max(pos, searched);
                    int nl = buf.AsSpan(from, have - from).IndexOf((byte)'\n');
                    if (nl < 0) break;
                    int end = from + nl;
                    Line(buf.AsMemory(pos, end - pos), _at + pos);
                    pos = end + 1;
                }
                if (pos > 0) Buffer.BlockCopy(buf, pos, buf, 0, have - pos);
                _at += pos;
                have -= pos;
                if (have == buf.Length)
                {
                    if (buf.Length < MaxLineBytes) Array.Resize(ref buf, Math.Max(buf.Length * 2, 64 * 1024));
                    else
                    {
                        long after = AgentChat.SkipLine(fs, fs.Position);
                        if (after >= fs.Length) return true; // still being written
                        fs.Position = _at = after;
                        have = 0;
                    }
                }
                if (clock.Elapsed > budget && fs.Position < _length) return false; // a line begun is read again
            }
            return true; // the rest is a line still being written
        }

        private void Reset()
        {
            _at = 0;
            Questions.Clear();
            Origins.Clear();
            ContinuedIn.Clear();
        }

        private void Line(ReadOnlyMemory<byte> line, long offset)
        {
            if (!Wanted(line.Span)) return;
            try
            {
                using var doc = JsonDocument.Parse(line);
                var e = doc.RootElement;
                if (e.ValueKind != JsonValueKind.Object) return;
                if (format == ChatFormat.Claude && e.TryGetProperty("type", out var type) && type.ValueKind == JsonValueKind.String)
                {
                    if (type.ValueEquals("derived-from")) { Derived(e); return; }
                    if (type.ValueEquals("continued-in"))
                    {
                        if (Str(e, "continuedInSessionId") is { } next) ContinuedIn[next] = Questions.Count;
                        return;
                    }
                }
                var found = new List<ChatMessage>();
                AgentChat.Parse(format, e, offset, found);
                foreach (var m in found)
                    if (m.Role == "user") Add(m);
            }
            catch (JsonException) { } // a torn or foreign line
        }

        /// <summary>Most of a transcript is answers, tool output and hook records: those are not even parsed.</summary>
        private bool Wanted(ReadOnlySpan<byte> line)
        {
            if (format == ChatFormat.Codex) return line.IndexOf("\"UserMessage\""u8) >= 0 || line.IndexOf("\"user_message\""u8) >= 0;
            if (line.IndexOf("\"type\":\"user\""u8) >= 0)
                return line.IndexOf("\"type\":\"tool_result\""u8) < 0 || line.IndexOf("\"type\":\"text\""u8) >= 0;
            return line.IndexOf("\"queued_command\""u8) >= 0 || line.IndexOf("\"derived-from\""u8) >= 0 || line.IndexOf("\"continued-in\""u8) >= 0;
        }

        private void Derived(JsonElement e)
        {
            if (!e.TryGetProperty("sessions", out var sessions) || sessions.ValueKind != JsonValueKind.Array) return;
            foreach (var s in sessions.EnumerateArray())
                if (Str(s, "via") == "fork" && Str(s, "id") is { } id && id != SessionId) Origins.Add(id);
        }

        private void Add(ChatMessage m)
        {
            var text = m.Images == 0 ? m.Text : string.Join('\n', m.Text.Split('\n').Where(l => l != AgentChat.ImageMark)).Trim();
            if (m.Uuid != null && Questions.Any(q => q.Uuid == m.Uuid)) return;
            if (Questions.Count > 0 && Questions[^1].Question is var last && last.Text == text && last.Images == m.Images
                && DateTimeOffset.TryParse(last.Time, out var a) && DateTimeOffset.TryParse(m.Time, out var b) && (b - a).Duration() < SameMessage) return;
            Questions.Add(new Entry(new AgentQuestion(m.Id, text, m.Time, m.Images, false), m.Uuid));
        }

        private static string? Str(JsonElement e, string name) =>
            e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
    }
}
