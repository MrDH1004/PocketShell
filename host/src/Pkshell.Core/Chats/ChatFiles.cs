namespace Pkshell.Core.Chats;

/// <summary>A file the AI created or changed during an answer: relative to the chat folder, size when the answer ended.</summary>
public sealed record ChatOutput(string Path, long Size);

/// <summary>The files of a chat folder at one moment, to see what an answer created or changed (result cards).</summary>
public sealed class ChatFiles
{
    public const int MaxOutputs = 20;
    private const int MaxFiles = 5000;
    private static readonly HashSet<string> SkipDirs = new(StringComparer.OrdinalIgnoreCase) { "node_modules", "__pycache__", ChatProjects.MirrorDir };
    private static readonly HashSet<string> OwnFiles = new(StringComparer.OrdinalIgnoreCase)
    {
        ChatStore.FileName, ChatStore.FileName + ".tmp",
    };

    private readonly Dictionary<string, (long Size, DateTime Time)> _files = new(StringComparer.OrdinalIgnoreCase);

    public static ChatFiles Read(string folder)
    {
        var s = new ChatFiles();
        if (Directory.Exists(folder)) s.Add(folder, "");
        return s;
    }

    private void Add(string dir, string prefix)
    {
        foreach (var f in new DirectoryInfo(dir).EnumerateFiles())
        {
            if (_files.Count >= MaxFiles) return;
            if (prefix.Length == 0 && OwnFiles.Contains(f.Name)) continue;
            if (!f.Name.StartsWith('.')) _files[prefix + f.Name] = (f.Length, f.LastWriteTimeUtc);
        }
        foreach (var d in new DirectoryInfo(dir).EnumerateDirectories())
        {
            if (d.Name.StartsWith('.') || SkipDirs.Contains(d.Name) || (d.Attributes & FileAttributes.ReparsePoint) != 0) continue;
            Add(d.FullName, prefix + d.Name + "/");
        }
    }

    /// <summary>
    /// New and changed files since <paramref name="before"/>, oldest first, without <paramref name="byUser"/> (uploaded or
    /// copied in by the user meanwhile); the newest <see cref="MaxOutputs"/> when there are more.
    /// </summary>
    public List<ChatOutput> ChangedSince(ChatFiles before, IReadOnlyCollection<string> byUser) =>
        _files.Where(f => (!before._files.TryGetValue(f.Key, out var old) || old != f.Value) && !byUser.Contains(f.Key, StringComparer.OrdinalIgnoreCase))
            .OrderBy(f => f.Value.Time).ThenBy(f => f.Key, StringComparer.Ordinal)
            .TakeLast(MaxOutputs).Select(f => new ChatOutput(f.Key, f.Value.Size)).ToList();
}
