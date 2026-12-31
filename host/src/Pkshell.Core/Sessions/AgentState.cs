using System.Text;
using System.Text.RegularExpressions;

namespace Pkshell.Core.Sessions;

/// <summary>What an AI CLI session is doing, as far as its screen tells (DESIGN §14).</summary>
public static class AgentStates
{
    /// <summary>The screen keeps changing on its own: the agent is working.</summary>
    public const string Working = "working";
    /// <summary>It stopped on a question with choices (approval prompt).</summary>
    public const string Waiting = "waiting";
    /// <summary>It stopped and shows no question: the turn is finished.</summary>
    public const string Done = "done";
}

public sealed class PromptOptionDto
{
    /// <summary>Keys that pick it: its number ("2"), or arrow keys from the highlighted choice (may be empty).</summary>
    public string Key { get; set; } = "";
    /// <summary>Press Enter after <see cref="Key"/> (lists picked with arrows; a number picks at once).</summary>
    public bool Enter { get; set; }
    public string Label { get; set; } = "";
}

/// <summary>
/// A permission prompt (the agent asks to run a tool or command): which choice allows once, allows from now on, or
/// refuses. Indexes into <see cref="PromptDto.Options"/>.
/// </summary>
public sealed class PermissionDto
{
    /// <summary>The tool asked for ("Bash", "Write", "Shell"), empty when the screen does not say.</summary>
    public string Tool { get; set; } = "";
    /// <summary>What it would run or touch (the command, a file path), empty when unknown.</summary>
    public string Detail { get; set; } = "";
    public int Allow { get; set; }
    /// <summary>"Yes, and don't ask again …"; null when the prompt does not offer it.</summary>
    public int? Always { get; set; }
    public int Deny { get; set; }
}

/// <summary>A question the agent is waiting on.</summary>
public sealed class PromptDto
{
    /// <summary>
    /// This asking of the question (0.2.195+): new every time the session stops on a prompt, even the same one again.
    /// An answer (POST /api/sessions/{id}/answer) names it, so it can only land on the prompt it was shown for.
    /// </summary>
    public string Id { get; set; } = "";
    public string Question { get; set; } = "";
    public List<PromptOptionDto> Options { get; set; } = new();
    /// <summary>Set when this is a tool / command permission prompt (0.2.195+).</summary>
    public PermissionDto? Permission { get; set; }
    /// <summary>Rows with text under the choices when it was read (tells a fresh prompt from one left above newer output).</summary>
    [System.Text.Json.Serialization.JsonIgnore]
    public int RowsBelow { get; set; }

    /// <summary>The same question with the same choices.</summary>
    public bool SameAs(PromptDto other) =>
        Question == other.Question && Options.Select(o => o.Label).SequenceEqual(other.Options.Select(o => o.Label));

    /// <summary>The rows the prompt was read from (the question area down to the last choice), to compare screens.</summary>
    [System.Text.Json.Serialization.JsonIgnore]
    public string Shown { get; set; } = "";

    /// <summary>
    /// The same prompt on the same screen: question, choices, keys (the highlight has not moved, so arrow keys still pick
    /// the same choice) and every row around them (a different command under the same "Do you want to proceed?").
    /// </summary>
    public bool SameKeysAs(PromptDto other) =>
        SameAs(other) && Shown == other.Shown && Options.Select(o => (o.Key, o.Enter)).SequenceEqual(other.Options.Select(o => (o.Key, o.Enter)));
}

/// <summary>Why an answer to a prompt was not sent (POST /api/sessions/{id}/answer → 409).</summary>
public enum PromptAnswerRefusal
{
    /// <summary>Not waiting on that prompt any more: answered already (here, at the PC or by another phone), or a newer one.</summary>
    NotWaiting,
    /// <summary>The screen no longer shows that prompt the way it was read.</summary>
    ScreenChanged,
    /// <summary>The prompt has no such choice.</summary>
    NoSuchOption,
}

/// <summary>One state change worth telling the phone about (GET /api/events).</summary>
public sealed class AgentEventDto
{
    public long Seq { get; set; }
    public string SessionId { get; set; } = "";
    public string Title { get; set; } = "";
    /// <summary>The session's folder (0.2.85+): the phone names the notification after the project, not the title.</summary>
    public string Cwd { get; set; } = "";
    public string? Agent { get; set; }
    public string State { get; set; } = "";
    public PromptDto? Prompt { get; set; }
    /// <summary>"done" only: the last lines the agent wrote (<see cref="AgentPreview"/>).</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public string? Preview { get; set; }
    public string Time { get; set; } = "";
    /// <summary>An archive job that failed or was interrupted: the notification says so in its title.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public bool? Failed { get; set; }
    /// <summary>Set when only this device is told (archive jobs). Not sent.</summary>
    [System.Text.Json.Serialization.JsonIgnore]
    public string? DeviceId { get; set; }
}

/// <summary>
/// The last lines an AI CLI wrote before it stopped, for the "done" notification: the rows right above its input box,
/// without rules, the turn timer ("✻ Cooked for 19s") and the user's own message.
/// </summary>
public static partial class AgentPreview
{
    public const int MaxLines = 5;
    public const int MaxChars = 400;
    /// <summary>Text rows looked at above the input area.</summary>
    private const int LookBack = 30;
    /// <summary>A row starting this far right is a right-aligned hint ("◐ medium · /effort"), not part of the reply.</summary>
    private const int HintIndent = 30;
    private const string RuleChars = "─━═╭╮╰╯┌┐└┘-";
    private const string PromptMarks = "❯›>";
    private const string Bullets = "●•⏺";

    [GeneratedRegex(@"^(?:[^\w\s]\s+)?\S+ for \d+\s*[smh]")]
    private static partial Regex TurnTime();

    public static string? From(string screenText)
    {
        var rows = screenText.Split('\n').Select(r => r.TrimEnd()).ToList();
        var lines = new List<string>(); // bottom first
        for (int i = InputTop(rows) - 1; i >= 0 && lines.Count < LookBack; i--)
        {
            var row = rows[i].TrimStart();
            if (row.Length == 0 || IsRule(row) || TurnTime().IsMatch(row) || rows[i].Length - row.Length >= HintIndent) continue;
            if (IsInput(row)) break; // the user's message: the reply is what came after it
            lines.Add(row);
        }
        if (lines.Count == 0) return null;
        lines.Reverse();
        // The agent's last message starts at its last bullet; what is above it belongs to earlier steps.
        int start = lines.FindLastIndex(l => l.Length > 2 && Bullets.Contains(l[0]) && l[1] == ' ');
        var picked = start >= 0 ? lines.Skip(start).Take(MaxLines).ToList() : lines.Skip(Math.Max(0, lines.Count - MaxLines)).ToList();
        if (start >= 0) picked[0] = picked[0][2..].TrimStart();
        var text = string.Join('\n', picked);
        return text.Length > MaxChars ? text[..MaxChars].TrimEnd() + "…" : text;
    }

    /// <summary>Row where the CLI's input area starts (a box of rules around a prompt, or a bare prompt row near the bottom).</summary>
    private static int InputTop(List<string> rows)
    {
        int first = Math.Max(0, rows.Count - 12);
        for (int i = rows.Count - 1; i >= first; i--)
        {
            if (!IsInput(rows[i].TrimStart())) continue;
            return i > 0 && IsRule(rows[i - 1].Trim()) ? i - 1 : i;
        }
        return rows.Count;
    }

    /// <summary>A horizontal rule (a prompt mark may sit at its end).</summary>
    private static bool IsRule(string row) =>
        row.Count(c => RuleChars.Contains(c)) >= 8 && row.All(c => RuleChars.Contains(c) || PromptMarks.Contains(c));

    private static bool IsInput(string row) => row.Length > 0 && PromptMarks.Contains(row[0]) && (row.Length == 1 || row[1] == ' ' || row[1] == '\u00a0');
}

/// <summary>Plain text of terminal output: escape sequences and control characters removed.</summary>
public static partial class AnsiText
{
    [GeneratedRegex(@"\x1b\[[0-9;?<>=]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[()][0-9A-Za-z]|\x1b[=>78DEHM]")]
    private static partial Regex Escape();

    public static string Strip(string vt)
    {
        var s = Escape().Replace(vt, "");
        var sb = new StringBuilder(s.Length);
        foreach (var c in s)
        {
            if (c == '\r') continue;
            if (c == '\n' || c == '\t' || c >= ' ') sb.Append(c);
        }
        return sb.ToString();
    }
}

/// <summary>
/// Finds the choice list an AI CLI stopped on, at the bottom of a screen (rows as text, indentation kept). The CLI marks
/// the highlighted choice ("❯ 1. Yes"); the other choices line up under its text. Two kinds exist:
/// numbered ("1. Yes / 2. No": typing the number picks it) and plain ("❯ No, exit / Yes, I trust this folder" with
/// an "Enter to confirm" hint: arrows move, Enter picks). A numbered list in an answer has no marker and is not one.
/// </summary>
public static partial class PromptDetector
{
    private const int LookBackRows = 40;
    /// <summary>Rows with text allowed under the choices (key hints, a status line); more means the list is old output.</summary>
    private const int MaxRowsBelow = 6;
    private const int MaxLabel = 60;
    private const string ArrowDown = "\u001b[B";
    private const string ArrowUp = "\u001b[A";

    [GeneratedRegex(@"^(?<indent>\s*)[❯›▶▸]\s+(?<text>\S.*)$")]
    private static partial Regex MarkedRow();

    [GeneratedRegex(@"^(?<n>[1-9])[.)]\s+(?<label>\S.*)$")]
    private static partial Regex Numbered();

    [GeneratedRegex(@"enter to |esc to |↑|↓|arrow keys", RegexOptions.IgnoreCase)]
    private static partial Regex KeyHint();

    public static PromptDto? Detect(string screenText)
    {
        var rows = screenText.Split('\n').Select(Unbox).ToList();
        int first = Math.Max(0, rows.Count - LookBackRows);
        for (int m = rows.Count - 1; m >= first; m--)
        {
            var marked = MarkedRow().Match(rows[m]);
            if (!marked.Success) continue;
            int textCol = marked.Groups["text"].Index;
            // Choices: rows right above and below whose text starts in the same column as the highlighted one. A long
            // choice wraps onto rows indented further ("(shift+tab)"): those belong to the choice above them.
            int top = m, bottom = m;
            var texts = new List<string> { marked.Groups["text"].Value.Trim() };
            for (int r = m + 1; r < rows.Count; r++)
            {
                if (StartsAt(rows[r], textCol)) texts.Add(rows[r].Trim());
                else if (Indent(rows[r]) > textCol) texts[^1] += " " + rows[r].Trim();
                else break;
                bottom = r;
            }
            int at = 0; // index of the highlighted choice
            var wrapped = "";
            for (int r = m - 1; r >= first; r--)
            {
                if (StartsAt(rows[r], textCol))
                {
                    texts.Insert(0, (rows[r].Trim() + " " + wrapped).Trim());
                    wrapped = "";
                    at++;
                    top = r;
                }
                else if (Indent(rows[r]) > textCol) wrapped = (rows[r].Trim() + " " + wrapped).Trim();
                else break;
            }
            if (texts.Count < 2) return null;
            var below = rows.Skip(bottom + 1).Where(HasText).ToList();
            if (below.Count > MaxRowsBelow) return null;

            var options = new List<PromptOptionDto>();
            bool numbered = true;
            for (int i = 0; i < texts.Count && numbered; i++)
            {
                var n = Numbered().Match(texts[i]);
                numbered = n.Success && n.Groups["n"].Value == (i + 1).ToString(System.Globalization.CultureInfo.InvariantCulture);
                if (numbered) options.Add(new PromptOptionDto { Key = n.Groups["n"].Value, Label = Short(n.Groups["label"].Value) });
            }
            if (!numbered)
            {
                // Picked with arrows: only a list that says so (the key hint under it) is taken for a prompt.
                if (!below.Take(3).Any(b => KeyHint().IsMatch(b))) return null;
                options.Clear();
                for (int i = 0; i < texts.Count; i++)
                {
                    var keys = i >= at ? string.Concat(Enumerable.Repeat(ArrowDown, i - at)) : string.Concat(Enumerable.Repeat(ArrowUp, at - i));
                    options.Add(new PromptOptionDto { Key = keys, Enter = true, Label = Short(texts[i]) });
                }
            }
            // The question: the nearest row above that ends in "?" (details such as a file path may sit between it
            // and the choices), else the nearest row with text.
            string question = "";
            for (int q = top - 1; q >= Math.Max(first, top - 12); q--)
            {
                if (!HasText(rows[q])) continue;
                var text = rows[q].Trim();
                if (question.Length == 0) question = Short(text, 160);
                if (!text.EndsWith('?')) continue;
                question = Short(text, 160);
                break;
            }
            var shown = string.Join('\n', rows.Skip(Math.Max(first, top - PermissionPrompt.LookUp)).Take(bottom + 1 - Math.Max(first, top - PermissionPrompt.LookUp)).Select(r => r.TrimEnd()));
            return new PromptDto
            {
                Question = question, Options = options, RowsBelow = below.Count, Shown = shown,
                Permission = PermissionPrompt.Read(rows, first, top, question, options),
            };
        }
        return null;
    }

    private static string Short(string s, int max = MaxLabel) => s.Length > max ? s[..max].TrimEnd() + "…" : s.Trim();

    private static bool StartsAt(string row, int col) => row.Length > col && row[col] != ' ' && row[..col].All(c => c == ' ');

    /// <summary>Leading blanks of a row with text; -1 for a blank row.</summary>
    private static int Indent(string row)
    {
        int i = 0;
        while (i < row.Length && row[i] == ' ') i++;
        return i < row.Length ? i : -1;
    }

    /// <summary>A row with words on it (not blank, not just the lines of a box).</summary>
    private static bool HasText(string row) => row.Any(c => char.IsLetterOrDigit(c));

    /// <summary>Removes the vertical box border CLIs draw around dialogs, keeping the indentation inside it.</summary>
    private static string Unbox(string row)
    {
        var s = row.TrimEnd();
        if (s.Length > 0 && s[^1] is '│' or '┃') s = s[..^1].TrimEnd();
        int i = 0;
        while (i < s.Length && s[i] == ' ') i++;
        if (i < s.Length && s[i] is '│' or '┃') s = s[..i] + " " + s[(i + 1)..];
        return s;
    }
}

/// <summary>
/// Tells a tool / command permission prompt from other questions, for Claude Code ("Do you want to proceed? 1. Yes /
/// 2. Yes, and don't ask again … / 3. No, and tell Claude …") and Codex ("Would you like to run the following command?
/// 1. Yes, proceed (y) / 2. Yes, and don't ask again … (a) / 3. No, and tell Codex … (esc)"). It must ask (the
/// question), and offer a yes and a no; a list like "Update now / Skip" or the folder trust question is not one.
/// </summary>
public static partial class PermissionPrompt
{
    private const int MaxDetail = 200;
    /// <summary>Rows above the choices searched for the tool line.</summary>
    public const int LookUp = 30;

    [GeneratedRegex(@"\b(do you want to|would you like to|allow|approve|permission|proceed)\b", RegexOptions.IgnoreCase)]
    private static partial Regex Asks();

    [GeneratedRegex(@"^(yes|allow|approve)\b", RegexOptions.IgnoreCase)]
    private static partial Regex Yes();

    [GeneratedRegex(@"^(no|deny|reject|don't allow|do not allow)\b", RegexOptions.IgnoreCase)]
    private static partial Regex No();

    [GeneratedRegex(@"don't ask again|do not ask again|always|for this session|during this session|allow all|accept edits|for the rest", RegexOptions.IgnoreCase)]
    private static partial Regex FromNowOn();

    /// <summary>Claude Code's tool line above the dialog: "● Bash(git push origin main)".</summary>
    [GeneratedRegex(@"^\s*[●⏺]\s+(?<tool>[A-Za-z][\w.:-]*)\((?<arg>.*)\)\s*$")]
    private static partial Regex ToolLine();

    public static PermissionDto? Read(List<string> rows, int first, int top, string question, List<PromptOptionDto> options)
    {
        if (!Asks().IsMatch(question)) return null;
        int deny = options.FindIndex(o => No().IsMatch(o.Label));
        int always = options.FindIndex(o => Yes().IsMatch(o.Label) && FromNowOn().IsMatch(o.Label));
        int allow = options.FindIndex(o => Yes().IsMatch(o.Label) && !FromNowOn().IsMatch(o.Label));
        if (allow < 0 || deny < 0) return null;
        var (tool, detail) = What(rows, Math.Max(first, top - LookUp), top, question);
        return new PermissionDto { Tool = tool, Detail = Short(detail), Allow = allow, Always = always >= 0 ? always : null, Deny = deny };
    }

    /// <summary>What is asked for: Claude's tool line, else Codex's "$ command" / "Destination:" rows under the question.</summary>
    private static (string Tool, string Detail) What(List<string> rows, int from, int top, string question)
    {
        int q = -1;
        for (int r = top - 1; r >= from; r--)
            if (rows[r].Trim() == question || (question.EndsWith('…') && rows[r].Trim().StartsWith(question[..^1], StringComparison.Ordinal))) { q = r; break; }
        if (q >= 0)
        {
            for (int r = q + 1; r < top; r++)
            {
                var t = rows[r].Trim();
                if (t.StartsWith("$ ", StringComparison.Ordinal)) return ("Shell", t[2..].Trim());
                if (t.StartsWith("Destination:", StringComparison.OrdinalIgnoreCase))
                {
                    var rest = t["Destination:".Length..].Trim();
                    if (rest.Length == 0) rest = rows.Skip(r + 1).Take(top - r - 1).Select(x => x.Trim()).FirstOrDefault(x => x.Length > 0) ?? "";
                    return ("Edit", rest);
                }
            }
        }
        for (int r = top - 1; r >= from; r--)
        {
            var m = ToolLine().Match(rows[r]);
            if (m.Success) return (m.Groups["tool"].Value, m.Groups["arg"].Value.Trim());
        }
        return ("", "");
    }

    private static string Short(string s) => s.Length > MaxDetail ? s[..MaxDetail].TrimEnd() + "…" : s;
}

/// <summary>
/// Decides working / stopped from when the screen changes. An AI CLI redraws its status line while it works and is
/// still when it waits, whatever words it shows (those change between versions). Changes right after input are the echo
/// of typing, not work. Not thread-safe: callers lock.
/// </summary>
public sealed class ActivityTracker
{
    /// <summary>A change this soon after input is the echo of that input.</summary>
    public static readonly TimeSpan EchoWindow = TimeSpan.FromSeconds(1.5);
    /// <summary>No change for this long = stopped.</summary>
    public static readonly TimeSpan QuietGap = TimeSpan.FromSeconds(6);
    /// <summary>Changes must keep coming for this long (and <see cref="MinChanges"/> times) to count as working.</summary>
    public static readonly TimeSpan MinWork = TimeSpan.FromSeconds(3);
    public const int MinChanges = 3;
    /// <summary>The screen must be still this long before it is read for a question that came without a working spell.</summary>
    public static readonly TimeSpan SettleTime = TimeSpan.FromSeconds(2);

    private DateTime _lastChange = DateTime.MinValue;
    private DateTime _lastRead = DateTime.MinValue;
    private DateTime _lastInput = DateTime.MinValue;
    private DateTime _workStart = DateTime.MinValue;
    private DateTime _lastWork = DateTime.MinValue;
    private int _changes;

    public string? State { get; private set; }
    public DateTime StateSince { get; private set; }
    public PromptDto? Prompt { get; private set; }
    /// <summary>What the agent wrote last, read when it stopped without a question ("done").</summary>
    public string? Preview { get; private set; }
    /// <summary>The prompt that was answered last. A CLI that only scrolls leaves it on screen above what follows.</summary>
    private PromptDto? _answered;

    /// <summary>Input was written to the session (phone, PC tab, or the PC keyboard for a console we only watch).</summary>
    public void Input(DateTime now) => _lastInput = now;

    /// <summary>The screen changed.</summary>
    public void Change(DateTime now)
    {
        _lastChange = now;
        if (now - _lastInput < EchoWindow)
        {
            // Someone answered the prompt or typed after a finished turn: the stopped state no longer describes the
            // screen. (Input alone, e.g. a mouse move at the PC, changes nothing and keeps the state.)
            if (State is AgentStates.Waiting or AgentStates.Done)
            {
                if (Prompt != null) _answered = Prompt;
                Set(null, now, null);
            }
            return;
        }
        if (now - _lastWork > QuietGap) { _workStart = now; _changes = 0; }
        _changes++;
        _lastWork = now;
    }

    /// <summary>
    /// Re-evaluates the state; returns true when the session just stopped (working → waiting / done), which is the
    /// moment to notify. <paramref name="screenText"/> is only read then.
    /// </summary>
    /// <summary>
    /// Claims the prompt <paramref name="promptId"/> for an answer: only while the session still waits on it and
    /// <paramref name="screenText"/> still shows it with the same keys. On success the waiting state ends at once, so a
    /// second answer to the same prompt (a double tap, a second phone) is refused; the caller then types the choice.
    /// </summary>
    public PromptOptionDto? ClaimAnswer(string promptId, int option, string screenText, DateTime now, out PromptAnswerRefusal refusal)
    {
        refusal = PromptAnswerRefusal.NotWaiting;
        if (State != AgentStates.Waiting || Prompt is not { } asked || asked.Id.Length == 0 || asked.Id != promptId) return null;
        if (option < 0 || option >= asked.Options.Count) { refusal = PromptAnswerRefusal.NoSuchOption; return null; }
        var onScreen = PromptDetector.Detect(screenText);
        if (onScreen == null || !onScreen.SameKeysAs(asked) || onScreen.RowsBelow != asked.RowsBelow)
        {
            // What is waiting is out of date: show what the screen asks now (a new id, so it needs a new tap), or nothing.
            refusal = PromptAnswerRefusal.ScreenChanged;
            if (onScreen != null) Set(AgentStates.Waiting, now, onScreen);
            else Set(null, now, null);
            return null;
        }
        _answered = asked;
        Set(null, now, null);
        return asked.Options[option];
    }

    public bool Evaluate(DateTime now, Func<string> screenText)
    {
        bool working = now - _lastWork <= QuietGap && _changes >= MinChanges && _lastWork - _workStart >= MinWork;
        if (working)
        {
            if (State != AgentStates.Working) Set(AgentStates.Working, now, null);
            return false;
        }
        if (State == AgentStates.Working)
        {
            _lastRead = _lastChange;
            // Someone typed after the agent's last move (the next request, already): they are at it, nothing to tell.
            if (_lastInput > _lastWork)
            {
                Set(null, now, null);
                return false;
            }
            var screen = screenText();
            var prompt = ReadPrompt(screen);
            Set(prompt != null ? AgentStates.Waiting : AgentStates.Done, now, prompt, prompt == null ? AgentPreview.From(screen) : null);
            return true;
        }
        // A question can also come at once, with no working spell before it (a quick approval prompt, the folder
        // trust question at start): once the screen has settled after a change, read it.
        if (State == AgentStates.Waiting || _lastChange <= _lastRead || now - _lastChange < SettleTime) return false;
        _lastRead = _lastChange;
        var asked = ReadPrompt(screenText());
        if (asked == null) return false;
        Set(AgentStates.Waiting, now, asked);
        return true;
    }

    private PromptDto? ReadPrompt(string screen)
    {
        var prompt = PromptDetector.Detect(screen);
        // The answered prompt, now with more output under it than when it was asked: old text, not a new question.
        if (prompt != null && _answered != null && prompt.SameAs(_answered) && prompt.RowsBelow > _answered.RowsBelow) return null;
        if (prompt != null) _answered = null;
        return prompt;
    }

    /// <summary>The agent is no longer running in this session.</summary>
    public void Reset(DateTime now)
    {
        if (State != null) Set(null, now, null);
        _changes = 0;
        _lastWork = DateTime.MinValue;
    }

    private void Set(string? state, DateTime now, PromptDto? prompt, string? preview = null)
    {
        if (prompt != null) prompt.Id = Util.Ids.NewHexId(12);
        State = state;
        StateSince = now;
        Prompt = prompt;
        Preview = preview;
    }
}

/// <summary>Recent state changes for long-polling phones. <see cref="Epoch"/> changes when the host restarts.</summary>
public sealed class AgentEventLog
{
    public const int Capacity = 100;
    private readonly object _lock = new();
    private readonly LinkedList<AgentEventDto> _events = new();
    private long _seq;
    private TaskCompletionSource _signal = new(TaskCreationOptions.RunContinuationsAsynchronously);

    public string Epoch { get; } = Util.Ids.NewHexId(8);

    public long LastSeq { get { lock (_lock) return _seq; } }

    public void Add(AgentEventDto e)
    {
        TaskCompletionSource fired;
        lock (_lock)
        {
            e.Seq = ++_seq;
            _events.AddLast(e);
            while (_events.Count > Capacity) _events.RemoveFirst();
            fired = _signal;
            _signal = new(TaskCreationOptions.RunContinuationsAsynchronously);
        }
        fired.TrySetResult();
    }

    public List<AgentEventDto> After(long seq)
    {
        lock (_lock) return _events.Where(e => e.Seq > seq).ToList();
    }

    /// <summary>Events after <paramref name="seq"/>, waiting up to <paramref name="wait"/> for the first one.</summary>
    /// <param name="want">
    /// Only these events count. A caller not told about the others keeps asking after the same seq, so they must not end
    /// the wait (it would ask again at once, over and over).
    /// </param>
    public async Task<List<AgentEventDto>> WaitAfterAsync(long seq, TimeSpan wait, CancellationToken ct, Func<AgentEventDto, bool>? want = null)
    {
        var until = DateTime.UtcNow + wait;
        while (true)
        {
            Task signal;
            lock (_lock)
            {
                var now = _events.Where(e => e.Seq > seq && (want == null || want(e))).ToList();
                if (now.Count > 0) return now;
                signal = _signal.Task;
            }
            var left = until - DateTime.UtcNow;
            if (left <= TimeSpan.Zero) return [];
            try { await signal.WaitAsync(left, ct); }
            catch (TimeoutException) { }
        }
    }
}
