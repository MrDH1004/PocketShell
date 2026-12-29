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
    /// <summary>The phone's id of a user message: sent again after a lost connection, it is not asked twice.</summary>
    public string? Key { get; set; }
    /// <summary>The model id an assistant message was answered with ("sonnet", a Codex slug); null = Codex default or older answers.</summary>
    public string? Model { get; set; }
    /// <summary>Files the AI created or changed for this answer (result cards); on the last assistant message of a run.</summary>
    public List<ChatOutput>? Outputs { get; set; }
    /// <summary>Claude's id of this answer in the chat's session: an edit after it resumes from here. null = Codex, stopped, or older answers.</summary>
    public string? Anchor { get; set; }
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
    /// <summary>생각 수준 (<see cref="ChatEfforts"/>); null = the CLI's default.</summary>
    public string? Effort { get; set; }
    /// <summary>답변 스타일 (<see cref="ChatStyles"/>); null = none.</summary>
    public string? Style { get; set; }
    /// <summary>The project the chat belongs to (<see cref="ChatProjects"/>); null or a deleted one = none.</summary>
    public string? ProjectId { get; set; }
    /// <summary>
    /// Set by an edit / new answer until its run has its own session: continue <see cref="SessionId"/> only up to this
    /// message, as a copy (Claude). The dropped turns are not in the copy.
    /// </summary>
    public string? ResumeAt { get; set; }
    public List<ChatMessage> Messages { get; set; } = new();
}

public sealed record ChatSummary(string Id, string Title, string Engine, string Created, string Updated, bool Pinned, int Count, string? Preview, string? ProjectId = null);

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

    /// <summary>%USERPROFILE%\PocketShell\chats, or $PKSHELL_CHATS.</summary>
    public static string DefaultRoot() => EnvVars.Get("CHATS") is { Length: > 0 } dev ? Path.GetFullPath(dev) : // a development host's own chats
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

    public ChatRecord Create(string engine, string? title = null, string? projectId = null)
    {
        if (!ChatEngines.Valid(engine)) throw new ArgumentException("engine must be claude or codex", nameof(engine));
        lock (_gate)
        {
            string id;
            do id = $"{DateTime.Now:yyyyMMdd-HHmmss}-{Ids.NewHexId(4)}"; while (Directory.Exists(Path.Combine(Root, id)));
            var folder = Path.Combine(Root, id);
            Directory.CreateDirectory(Path.Combine(folder, FilesDir));
            var now = Ids.IsoNow();
            var chat = new ChatRecord { Id = id, Title = CleanTitle(title) ?? "", Engine = engine, ProjectId = projectId, Created = now, Updated = now };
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
            c.Messages.Count(m => m.Role != ChatRoles.Tool), preview, c.ProjectId);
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

    /// <summary>Sets the thinking level ("" = default); false when the chat's model does not offer it.</summary>
    public bool SetEffort(string id, string effort) =>
        Update(id, c =>
        {
            if (!ChatEfforts.For(c).Any(o => o.Id == effort)) return false;
            c.Effort = effort.Length > 0 ? effort : null;
            return true;
        }, touch: false);

    /// <summary>Sets the answer style ("" = default); false for an unknown one.</summary>
    public bool SetStyle(string id, string style) =>
        ChatStyles.Valid(style) && Update(id, c => { c.Style = style.Length > 0 ? style : null; return true; }, touch: false);

    public bool SetProject(string id, string? projectId) => Update(id, c => { c.ProjectId = projectId; return true; }, touch: false);

    /// <summary>The conversations kept by edits and new answers, newest first.</summary>
    public List<ChatVersion> Versions(string id)
    {
        lock (_gate) return ValidId(id) ? ChatVersions.Load(VersionsFile(id)) : [];
    }

    /// <summary>
    /// Goes back to just before the question <paramref name="messageId"/>, keeping the conversation as an earlier version.
    /// The next run then remembers only what is left: Claude continues a copy of its session up to the answer before the
    /// question (<see cref="ChatRecord.ResumeAt"/>), otherwise a new session starts from the kept transcript
    /// (<see cref="ChatRecord.SessionId"/> null). Returns the question, or null when there is no such one.
    /// </summary>
    internal ChatMessage? CutBefore(string id, string messageId)
    {
        ChatMessage? question = null;
        Update(id, c =>
        {
            var at = c.Messages.FindIndex(m => m.Id == messageId && m.Role == ChatRoles.User);
            if (at < 0) return false;
            question = c.Messages[at];
            var versions = ChatVersions.Load(VersionsFile(id));
            ChatVersions.Keep(versions, c);
            ChatVersions.Save(VersionsFile(id), versions);
            if (at == 0 && c.Title == TitleFrom(question.Text)) c.Title = ""; // named again from the new first question
            c.Messages.RemoveRange(at, c.Messages.Count - at);
            c.ResumeAt = c.SessionId != null && at > 0 ? c.Messages[at - 1].Anchor : null;
            if (c.ResumeAt == null) c.SessionId = null;
            return true;
        });
        return question;
    }

    /// <summary>Swaps the conversation with an earlier version (the present one is kept in its place).</summary>
    public bool Restore(string id, string versionId) =>
        Update(id, c =>
        {
            var versions = ChatVersions.Load(VersionsFile(id));
            var v = versions.Find(x => x.Id == versionId);
            if (v == null) return false;
            versions.Remove(v);
            ChatVersions.Keep(versions, c);
            ChatVersions.Save(VersionsFile(id), versions);
            (c.SessionId, c.ResumeAt, c.Messages) = (v.SessionId, v.ResumeAt, v.Messages);
            return true;
        });

    // --- settings for all chats --------------------------------------------------------------------------------

    private sealed class SettingsFile { public string Instructions { get; set; } = ""; }

    private string SettingsPath => Path.Combine(Root, "_settings.json");

    /// <summary>모든 챗 지침: the user's instructions added to every chat ("" = none).</summary>
    public string PersonalInstructions()
    {
        lock (_gate)
        {
            if (!File.Exists(SettingsPath)) return "";
            try { return JsonSerializer.Deserialize<SettingsFile>(File.ReadAllText(SettingsPath, Encoding.UTF8), Json.Options)?.Instructions ?? ""; }
            catch (Exception ex) when (ex is JsonException or IOException)
            {
                Log.Warn($"{SettingsPath} unreadable: {ex.Message}");
                return "";
            }
        }
    }

    /// <summary>false when longer than <see cref="ChatInstructions.MaxChars"/>.</summary>
    public bool SetPersonalInstructions(string text)
    {
        if (text.Length > ChatInstructions.MaxChars) return false;
        lock (_gate) AtomicFile.WriteAllText(SettingsPath, JsonSerializer.Serialize(new SettingsFile { Instructions = text.Trim() }, Json.Indented));
        return true;
    }

    /// <summary>Where the files a CLI reads at start are written (outside every chat folder: the AI cannot change them).</summary>
    internal string RunFile(string name) => Path.Combine(Root, "_run", name);

    /// <summary>Copies of files outside the chat folder from before the AI changed them; removed with the chat.</summary>
    internal string BackupFolder(string id) => Path.Combine(Root, "_backup", id);

    private string VersionsFile(string id) => Path.Combine(Root, "_versions", id + ".json");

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
            foreach (var f in new[] { RunFile(id + ".md"), VersionsFile(id) })
                if (File.Exists(f)) File.Delete(f);
            if (Directory.Exists(BackupFolder(id))) Directory.Delete(BackupFolder(id), recursive: true);
            return true;
        }
    }

    private static string? CleanTitle(string? title) => CleanLine(title, MaxTitleChars);

    /// <summary>One line, spaces folded, cut at <paramref name="max"/>; null when nothing is left.</summary>
    internal static string? CleanLine(string? text, int max)
    {
        var t = Regex.Replace(text ?? "", @"\s+", " ").Trim();
        return t.Length == 0 ? null : Cut(t, max);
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
