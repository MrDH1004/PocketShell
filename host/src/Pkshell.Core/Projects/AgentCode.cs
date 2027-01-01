using System.Text;

namespace Pkshell.Core.Projects;

/// <summary>Code in an AI answer, exactly as it was written. <see cref="Block"/>: a fenced block, with its <see cref="Lang"/>.</summary>
public sealed record CodeText(string Text, bool Block, string? Lang);

/// <summary>
/// The inline code and code blocks of a conversation's recent answers (0.2.242+). The terminal shows them wrapped and
/// indented; the phone finds the original of what was tapped or selected in this list.
/// </summary>
public static class AgentCode
{
    public const int MaxItems = 400;
    public const int MaxChars = 200_000;
    /// <summary>A longer block is no command to tap.</summary>
    public const int MaxText = 8_000;

    /// <summary>Code of the answers among <paramref name="messages"/>, newest answer first, each text once.</summary>
    public static List<CodeText> Of(IReadOnlyList<ChatMessage> messages)
    {
        var found = new List<CodeText>();
        var seen = new HashSet<(string, bool, string?)>();
        int chars = 0;
        for (int i = messages.Count - 1; i >= 0; i--)
        {
            if (messages[i].Role != "assistant") continue;
            foreach (var c in Find(messages[i].Text))
            {
                if (c.Text.Length > MaxText || !seen.Add((c.Text, c.Block, c.Lang))) continue;
                chars += c.Text.Length;
                if (found.Count >= MaxItems || chars > MaxChars) return found;
                found.Add(c);
            }
        }
        return found;
    }

    /// <summary>Fenced blocks and inline code of a markdown text, in order.</summary>
    public static List<CodeText> Find(string markdown)
    {
        var found = new List<CodeText>();
        var lines = markdown.Replace("\r\n", "\n", StringComparison.Ordinal).Split('\n');
        var prose = new StringBuilder();
        void EndProse()
        {
            Inline(prose.ToString(), found);
            prose.Clear();
        }
        for (int i = 0; i < lines.Length; i++)
        {
            if (Fence(lines[i]) is not { } open)
            {
                // Inline code does not reach over a blank line.
                if (string.IsNullOrWhiteSpace(lines[i])) EndProse();
                else prose.Append(Unquote(lines[i])).Append('\n');
                continue;
            }
            EndProse();
            var body = new List<string>();
            bool quoted = lines[i].TrimStart().StartsWith('>');
            for (i++; i < lines.Length; i++)
            {
                var line = quoted ? Unquote(lines[i]) : lines[i];
                if (Fence(line) is { } close && close.Mark == open.Mark && close.Count >= open.Count && close.Info.Length == 0) break;
                int drop = 0;
                while (drop < open.Indent && drop < line.Length && line[drop] == ' ') drop++;
                body.Add(line[drop..]);
            }
            var text = string.Join('\n', body).Trim('\n');
            var lang = open.Info.Split(' ', '{', ',')[0].ToLowerInvariant();
            if (text.Trim().Length > 0) found.Add(new CodeText(text, true, lang.Length > 0 ? lang : null));
        }
        EndProse();
        return found;
    }

    private readonly record struct FenceLine(char Mark, int Count, int Indent, string Info);

    private static FenceLine? Fence(string line)
    {
        line = Unquote(line);
        int indent = 0;
        while (indent < line.Length && line[indent] == ' ') indent++;
        if (indent == line.Length || line[indent] is not ('`' or '~')) return null;
        char mark = line[indent];
        int end = indent;
        while (end < line.Length && line[end] == mark) end++;
        if (end - indent < 3) return null;
        var info = line[end..].Trim();
        if (mark == '`' && info.Contains('`')) return null; // ```x``` in one line is inline code
        return new FenceLine(mark, end - indent, indent, info);
    }

    /// <summary>A line of a block quote without its "> ".</summary>
    private static string Unquote(string line)
    {
        var t = line.TrimStart();
        return line.Length - t.Length <= 3 && t.StartsWith('>') ? (t.StartsWith("> ", StringComparison.Ordinal) ? t[2..] : t[1..]) : line;
    }

    private static void Inline(string text, List<CodeText> into)
    {
        int i = 0;
        while (i < text.Length)
        {
            if (text[i] == '\\' && i + 1 < text.Length && text[i + 1] == '`') { i += 2; continue; }
            if (text[i] != '`') { i++; continue; }
            int open = Run(text, i);
            int from = i + open;
            int at = from;
            while (at < text.Length && !(text[at] == '`' && Run(text, at) == open)) at += text[at] == '`' ? Run(text, at) : 1;
            if (at >= text.Length) { i = from; continue; } // never closed: plain characters
            var code = text[from..at];
            // A table row's own escape; elsewhere the backslash is part of the code.
            int start = text.LastIndexOf('\n', i) + 1;
            if (text.AsSpan(start).TrimStart().StartsWith("|")) code = code.Replace("\\|", "|", StringComparison.Ordinal);
            code = code.Replace('\n', ' ');
            if (code.Length > 2 && code[0] == ' ' && code[^1] == ' ' && code.Trim().Length > 0) code = code[1..^1];
            if (code.Trim().Length > 0) into.Add(new CodeText(code, false, null));
            i = at + open;
        }
    }

    private static int Run(string text, int at)
    {
        int n = at;
        while (n < text.Length && text[n] == '`') n++;
        return n - at;
    }
}
