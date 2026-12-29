using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Pkshell.Core.Util;

namespace Pkshell.Core.Chats;

public static class ChatEngines
{
    public const string Claude = "claude";
    public const string Codex = "codex";

    public static bool Valid(string? engine) => engine is Claude or Codex;
}

public static class ChatRoles
{
    public const string User = "user";
    public const string Assistant = "assistant";
    /// <summary>One line for a tool the AI used ("파일 읽음: x.md").</summary>
    public const string Tool = "tool";
}

public static class ChatStatuses
{
    /// <summary>The user pressed stop: the answer so far is kept.</summary>
    public const string Stopped = "stopped";
    public const string Error = "error";
}

public sealed class ChatMessage
{
    public string Id { get; set; } = "";
    public string Role { get; set; } = ChatRoles.User;
    public string Text { get; set; } = "";
    public string Time { get; set; } = "";
    /// <summary>null (finished normally), "stopped" or "error" (on the last assistant message of a run).</summary>
    public string? Status { get; set; }
    /// <summary>Attachments of a user message, relative to the chat folder ("files/photo.jpg").</summary>
    public List<string>? Files { get; set; }
    /// <summary>The model id an assistant message was answered with ("sonnet", a Codex slug); null = Codex default or older answers.</summary>
    public string? Model { get; set; }
}

/// <summary>A general chat (chat.json in its own folder, DESIGN §16).</summary>
public sealed class ChatRecord
{
    public string Id { get; set; } = "";
    public string Title { get; set; } = "";
    /// <summary>"claude" or "codex".</summary>
    public string Engine { get; set; } = ChatEngines.Claude;
    public string Created { get; set; } = "";
    public string Updated { get; set; } = "";
    public bool Pinned { get; set; }
    /// <summary>The CLI's own conversation id (Claude session_id / Codex thread_id) to continue with; null before the first answer.</summary>
    public string? SessionId { get; set; }
    /// <summary>The model for the next answers (<see cref="ChatModels"/>); null = the engine default (Claude: Sonnet).</summary>
    public string? Model { get; set; }
    public List<ChatMessage> Messages { get; set; } = new();
}

public sealed record ChatSummary(string Id, string Title, string Engine, string Created, string Updated, bool Pinned, int Count, string? Preview);

/// <summary>
/// Chats under one root: <c>&lt;root&gt;\&lt;id&gt;\chat.json</c> plus <c>files\</c> for attachments and outputs. Ids are
/// lowercase letters, digits and '-' only, so an id can never leave the root.
/// </summary>
public sealed class ChatStore
{
    public const string FileName = "chat.json";
    public const string FilesDir = "files";
    public const int MaxTitleChars = 40;
    public const int TitleFromTextChars = 30;

    private static readonly Regex IdPattern = new("^[a-z0-9][a-z0-9-]{0,63}$", RegexOptions.CultureInvariant);
    private readonly object _gate = new();

    public string Root { get; }

    public ChatStore(string root) { Root = root; }

    /// <summary>%USERPROFILE%\PocketShell\chats.</summary>
    public static string DefaultRoot() =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), Brand.Name, "chats");

    public static bool ValidId(string? id) => id != null && IdPattern.IsMatch(id);

    /// <summary>The chat's folder, or null for an invalid id (never a path outside <see cref="Root"/>).</summary>
    public string? Folder(string? id) => ValidId(id) ? Path.Combine(Root, id!) : null;

    /// <summary>A title from the first question: its first line, spaces folded, cut at <see cref="TitleFromTextChars"/>.</summary>
    public static string TitleFrom(string text)
    {
        var line = text.Replace("\r", "").Split('\n').Select(l => l.Trim()).FirstOrDefault(l => l.Length > 0) ?? "";
        line = Regex.Replace(line, @"\s+", " ");
        if (line.Length == 0) return "새 챗";
        return Cut(line, TitleFromTextChars);
    }

    public ChatRecord Create(string engine, string? title = null)
    {
        if (!ChatEngines.Valid(engine)) throw new ArgumentException("engine must be claude or codex", nameof(engine));
        lock (_gate)
        {
            string id;
            do id = $"{DateTime.Now:yyyyMMdd-HHmmss}-{Ids.NewHexId(4)}"; while (Directory.Exists(Path.Combine(Root, id)));
            var folder = Path.Combine(Root, id);
            Directory.CreateDirectory(Path.Combine(folder, FilesDir));
            var now = Ids.IsoNow();
            var chat = new ChatRecord { Id = id, Title = CleanTitle(title) ?? "", Engine = engine, Created = now, Updated = now };
            SaveLocked(chat);
            return chat;
        }
    }

    public ChatRecord? Get(string? id)
    {
        lock (_gate) return LoadLocked(id);
    }

    /// <summary>Pinned first, then the most recently updated. <paramref name="query"/> matches titles and message text.</summary>
    public List<ChatSummary> List(string? query = null)
    {
        var q = query?.Trim();
        var list = new List<ChatRecord>();
        lock (_gate)
        {
            if (!Directory.Exists(Root)) return new List<ChatSummary>();
            foreach (var dir in Directory.EnumerateDirectories(Root))
            {
                var c = LoadLocked(Path.GetFileName(dir));
                if (c != null) list.Add(c);
            }
        }
        return list
            .Where(c => string.IsNullOrEmpty(q) || c.Title.Contains(q, StringComparison.OrdinalIgnoreCase)
                || c.Messages.Any(m => m.Role != ChatRoles.Tool && m.Text.Contains(q, StringComparison.OrdinalIgnoreCase)))
            .OrderByDescending(c => c.Pinned).ThenByDescending(c => c.Updated, StringComparer.Ordinal)
            .Select(Summary).ToList();
    }

    public static ChatSummary Summary(ChatRecord c)
    {
        var last = c.Messages.LastOrDefault(m => m.Role != ChatRoles.Tool && m.Text.Length > 0);
        var preview = last?.Text.Replace("\r", "").Replace('\n', ' ').Trim();
        if (preview is { Length: > 80 }) preview = preview[..80];
        return new ChatSummary(c.Id, c.Title.Length > 0 ? c.Title : "새 챗", c.Engine, c.Created, c.Updated, c.Pinned,
            c.Messages.Count(m => m.Role != ChatRoles.Tool), preview);
    }

    public bool Rename(string id, string title)
    {
        var t = CleanTitle(title);
        return t != null && Update(id, c => { c.Title = t; return true; }, touch: false);
    }

    /// <summary>Sets the model for the next answers; false when the chat is missing or the model is not on its engine's list.</summary>
    public bool SetModel(string id, string? model) =>
        Update(id, c =>
        {
            if (!ChatModels.TryNormalize(c.Engine, model, out var stored)) return false;
            c.Model = stored;
            return true;
        }, touch: false);

    public bool SetPinned(string id, bool pinned) => Update(id, c => { c.Pinned = pinned; return true; }, touch: false);

    /// <summary>Changes a chat under the store lock; false when it does not exist or <paramref name="change"/> says no.</summary>
    public bool Update(string id, Func<ChatRecord, bool> change, bool touch = true)
    {
        lock (_gate)
        {
            var c = LoadLocked(id);
            if (c == null || !change(c)) return false;
            if (touch) c.Updated = Ids.IsoNow();
            SaveLocked(c);
            return true;
        }
    }

    /// <summary>Removes the chat folder with everything in it.</summary>
    public bool Delete(string id)
    {
        lock (_gate)
        {
            var folder = Folder(id);
            if (folder == null || !File.Exists(Path.Combine(folder, FileName))) return false;
            Directory.Delete(folder, recursive: true);
            return true;
        }
    }

    private static string? CleanTitle(string? title)
    {
        var t = Regex.Replace(title ?? "", @"\s+", " ").Trim();
        if (t.Length == 0) return null;
        return Cut(t, MaxTitleChars);
    }

    private ChatRecord? LoadLocked(string? id)
    {
        var folder = Folder(id);
        if (folder == null) return null;
        var path = Path.Combine(folder, FileName);
        if (!File.Exists(path)) return null;
        try
        {
            var c = JsonSerializer.Deserialize<ChatRecord>(File.ReadAllText(path, Encoding.UTF8), Json.Options);
            if (c == null) return null;
            c.Id = id!; // the folder name is the id (a copied folder keeps working)
            return c;
        }
        catch (JsonException ex)
        {
            Log.Warn($"chat {id}: {FileName} unreadable: {ex.Message}");
            return null;
        }
        catch (IOException ex)
        {
            Log.Warn($"chat {id}: {FileName} unreadable: {ex.Message}");
            return null;
        }
    }

    private void SaveLocked(ChatRecord c)
    {
        var folder = Folder(c.Id) ?? throw new ArgumentException("invalid chat id");
        AtomicFile.WriteAllText(Path.Combine(folder, FileName), JsonSerializer.Serialize(c, Json.Indented));
    }

    /// <summary>Cuts at a text-element boundary (never half an emoji or a surrogate pair), adding "…" when cut.</summary>
    private static string Cut(string s, int max)
    {
        var si = new System.Globalization.StringInfo(s);
        return si.LengthInTextElements <= max ? s : si.SubstringByTextElements(0, max).TrimEnd() + "…";
    }
}
