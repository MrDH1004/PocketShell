using System.Text;
using System.Text.Json;
using Pkshell.Core.Util;

namespace Pkshell.Core.Chats;

/// <summary>A named group of chats with its own instructions and reference files (DESIGN §16).</summary>
public sealed class ChatProject
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Instructions { get; set; } = "";
    public string Created { get; set; } = "";
}

/// <summary>
/// Projects under <c>&lt;chats root&gt;\_projects\&lt;id&gt;\</c>: <c>project.json</c> + <c>files\</c> (reference files). '_' keeps the
/// folder out of the chat ids. The AI never gets these paths: each answer works on a copy in the chat's own folder
/// (<see cref="MirrorDir"/>), so the originals stay outside what either CLI may write.
/// </summary>
public sealed class ChatProjects
{
    public const string FolderName = "_projects";
    public const string FileName = "project.json";
    /// <summary>The copy of the reference files inside a chat folder.</summary>
    public const string MirrorDir = "_project";
    public const int MaxNameChars = 40;
    /// <summary>Reference files copied into a chat, in name order, up to this much in all.</summary>
    public const long MaxMirrorBytes = 200L << 20;
    private const int MaxMirrorFiles = 500;

    private readonly object _gate = new();
    public string Root { get; }

    public ChatProjects(string chatsRoot) { Root = Path.Combine(chatsRoot, FolderName); }

    public string? FilesFolder(string? id) => ChatStore.ValidId(id) ? Path.Combine(Root, id!, ChatStore.FilesDir) : null;

    public List<ChatProject> List()
    {
        lock (_gate)
        {
            if (!Directory.Exists(Root)) return [];
            return Directory.EnumerateDirectories(Root).Select(d => LoadLocked(Path.GetFileName(d))).OfType<ChatProject>()
                .OrderBy(p => p.Name, StringComparer.CurrentCultureIgnoreCase).ToList();
        }
    }

    public ChatProject? Get(string? id)
    {
        lock (_gate) return LoadLocked(id);
    }

    /// <summary>null when the name is empty.</summary>
    public ChatProject? Create(string? name)
    {
        var clean = ChatStore.CleanLine(name, MaxNameChars);
        if (clean == null) return null;
        lock (_gate)
        {
            string id;
            do id = $"{DateTime.Now:yyyyMMdd-HHmmss}-{Ids.NewHexId(4)}"; while (Directory.Exists(Path.Combine(Root, id)));
            Directory.CreateDirectory(Path.Combine(Root, id, ChatStore.FilesDir));
            var p = new ChatProject { Id = id, Name = clean, Created = Ids.IsoNow() };
            SaveLocked(p);
            return p;
        }
    }

    /// <summary>Changes what is given; false when the project is missing, the name empty or the instructions too long.</summary>
    public bool Update(string id, string? name, string? instructions)
    {
        lock (_gate)
        {
            var p = LoadLocked(id);
            if (p == null || instructions is { Length: > ChatInstructions.MaxChars }) return false;
            if (name != null)
            {
                if (ChatStore.CleanLine(name, MaxNameChars) is not { } clean) return false;
                p.Name = clean;
            }
            if (instructions != null) p.Instructions = instructions.Trim();
            SaveLocked(p);
            return true;
        }
    }

    /// <summary>Removes the project with its reference files; its chats stay (they then belong to no project).</summary>
    public bool Delete(string id)
    {
        lock (_gate)
        {
            if (LoadLocked(id) == null) return false;
            Directory.Delete(Path.Combine(Root, id), recursive: true);
            return true;
        }
    }

    /// <summary>
    /// Makes <c>_project\</c> in <paramref name="chatFolder"/> a copy of the project's reference files (only what differs is
    /// copied; anything else there is removed) and returns them relative to the chat folder. No project: the copy goes away.
    /// </summary>
    public List<string> Mirror(string chatFolder, string? id)
    {
        var target = Path.Combine(chatFolder, MirrorDir);
        // A link planted there must never lead the copying (or the cleaning up) somewhere else.
        if (Directory.Exists(target) && IsLink(target)) Directory.Delete(target);
        var source = Get(id) != null ? FilesFolder(id) : null;
        var files = source != null && Directory.Exists(source) ? Files(source).Take(MaxMirrorFiles).ToList() : [];
        if (files.Count == 0)
        {
            if (Directory.Exists(target)) Directory.Delete(target, recursive: true);
            return [];
        }
        Directory.CreateDirectory(target);
        var keep = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        long total = 0;
        foreach (var f in files)
        {
            var from = new FileInfo(f);
            if (total + from.Length > MaxMirrorBytes)
            {
                Log.Warn($"chat project {id}: {from.Name} left out (over {MaxMirrorBytes >> 20} MB in all)");
                continue;
            }
            total += from.Length;
            var rel = Path.GetRelativePath(source!, f);
            keep.Add(rel);
        }
        Prune(target, target, keep);
        foreach (var rel in keep)
        {
            var from = new FileInfo(Path.Combine(source!, rel));
            var to = new FileInfo(Path.Combine(target, rel));
            if (to.Exists && to.Length == from.Length && to.LastWriteTimeUtc == from.LastWriteTimeUtc) continue;
            Directory.CreateDirectory(to.DirectoryName!);
            if (to.Exists) to.Attributes = FileAttributes.Normal;
            from.CopyTo(to.FullName, overwrite: true);
            File.SetAttributes(to.FullName, FileAttributes.Normal); // a read-only original must not make the chat undeletable
            File.SetLastWriteTimeUtc(to.FullName, from.LastWriteTimeUtc);
        }
        return keep.Select(r => MirrorDir + "/" + r.Replace('\\', '/')).ToList();
    }

    private static bool IsLink(string dir) => (File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0;

    /// <summary>All files under <paramref name="dir"/> in name order; linked folders and files are left out.</summary>
    private static IEnumerable<string> Files(string dir)
    {
        foreach (var f in Directory.EnumerateFiles(dir).Order(StringComparer.OrdinalIgnoreCase))
            if (!IsLink(f)) yield return f;
        foreach (var d in Directory.EnumerateDirectories(dir).Order(StringComparer.OrdinalIgnoreCase))
        {
            if (IsLink(d)) continue;
            foreach (var f in Files(d)) yield return f;
        }
    }

    private static void Prune(string root, string dir, HashSet<string> keep)
    {
        foreach (var f in Directory.GetFiles(dir))
        {
            if (keep.Contains(Path.GetRelativePath(root, f)) && !IsLink(f)) continue;
            File.SetAttributes(f, FileAttributes.Normal);
            File.Delete(f);
        }
        foreach (var d in Directory.GetDirectories(dir))
        {
            if (IsLink(d)) { Directory.Delete(d); continue; }
            Prune(root, d, keep);
            if (!Directory.EnumerateFileSystemEntries(d).Any()) Directory.Delete(d);
        }
    }

    private ChatProject? LoadLocked(string? id)
    {
        if (!ChatStore.ValidId(id)) return null;
        var path = Path.Combine(Root, id!, FileName);
        if (!File.Exists(path)) return null;
        try
        {
            var p = JsonSerializer.Deserialize<ChatProject>(File.ReadAllText(path, Encoding.UTF8), Json.Options);
            if (p != null) p.Id = id!;
            return p;
        }
        catch (Exception ex) when (ex is JsonException or IOException)
        {
            Log.Warn($"chat project {id}: unreadable: {ex.Message}");
            return null;
        }
    }

    private void SaveLocked(ChatProject p) =>
        AtomicFile.WriteAllText(Path.Combine(Root, p.Id, FileName), JsonSerializer.Serialize(p, Json.Indented));
}
