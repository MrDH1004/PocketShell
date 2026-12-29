using System.Text;
using System.Text.Json;
using Pkshell.Core.Util;

namespace Pkshell.Core.Chats;

/// <summary>A conversation as it was before a question was edited or answered again, with the CLI session that remembers it.</summary>
public sealed class ChatVersion
{
    public string Id { get; set; } = "";
    public string Time { get; set; } = "";
    public string? SessionId { get; set; }
    public string? ResumeAt { get; set; }
    public List<ChatMessage> Messages { get; set; } = new();
}

/// <summary>
/// 이전 버전: <c>&lt;chats root&gt;\_versions\&lt;chat id&gt;.json</c>, outside the chat folder: the AI reads that one, and what an edit
/// dropped must stay forgotten. Newest first, the oldest dropped beyond <see cref="Max"/>. Only used under the
/// <see cref="ChatStore"/> lock.
/// </summary>
internal static class ChatVersions
{
    public const int Max = 10;

    public static List<ChatVersion> Load(string path)
    {
        if (!File.Exists(path)) return [];
        try { return JsonSerializer.Deserialize<List<ChatVersion>>(File.ReadAllText(path, Encoding.UTF8), Json.Options) ?? []; }
        catch (JsonException ex)
        {
            Log.Warn($"{path} unreadable: {ex.Message}");
            return [];
        }
    }

    /// <summary>Puts the chat's present conversation in front.</summary>
    public static void Keep(List<ChatVersion> list, ChatRecord c)
    {
        list.Insert(0, new ChatVersion
        {
            Id = Ids.NewHexId(8), Time = Ids.IsoNow(), SessionId = c.SessionId, ResumeAt = c.ResumeAt, Messages = c.Messages.ToList(),
        });
        if (list.Count > Max) list.RemoveRange(Max, list.Count - Max);
    }

    public static void Save(string path, List<ChatVersion> list) =>
        AtomicFile.WriteAllText(path, JsonSerializer.Serialize(list, Json.Indented));
}
