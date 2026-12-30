using System.Globalization;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;
using Pkshell.Core.Util;

namespace Pkshell.Core.Projects;

/// <summary>What tells one directory from another at the same path: the volume, its 128-bit file id, its creation time.</summary>
public sealed record FolderIdentity(string Volume, string FileId, string Created)
{
    /// <summary>Of the directory itself (a link is not followed); null when it cannot be read or the drive has no file ids.</summary>
    public static FolderIdentity? Of(string folder)
    {
        using var h = CreateFileW(NewFolder.Extended(folder), 0, FileShareAll, IntPtr.Zero, OpenExisting, BackupSemantics | OpenReparsePoint, IntPtr.Zero);
        if (h.IsInvalid || !GetFileInformationByHandleEx(h, FileIdInfoClass, out var id, (uint)Marshal.SizeOf<FILE_ID_INFO>())) return null;
        if ((id.IdLow == 0 && id.IdHigh == 0) || (id.IdLow == ulong.MaxValue && id.IdHigh == ulong.MaxValue)) return null;
        try
        {
            var made = new DirectoryInfo(folder);
            if (!made.Exists) return null;
            return new FolderIdentity(id.Volume.ToString("x16", CultureInfo.InvariantCulture),
                id.IdHigh.ToString("x16", CultureInfo.InvariantCulture) + id.IdLow.ToString("x16", CultureInfo.InvariantCulture),
                made.CreationTimeUtc.Ticks.ToString(CultureInfo.InvariantCulture));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return null; }
    }

    private const uint FileShareAll = 1 | 2 | 4;
    private const uint OpenExisting = 3;
    private const uint BackupSemantics = 0x02000000;
    private const uint OpenReparsePoint = 0x00200000;
    private const int FileIdInfoClass = 18; // FILE_INFO_BY_HANDLE_CLASS.FileIdInfo

    [StructLayout(LayoutKind.Sequential)]
    private struct FILE_ID_INFO
    {
        public ulong Volume;
        public ulong IdLow;
        public ulong IdHigh;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern SafeFileHandle CreateFileW(string name, uint access, uint share, IntPtr security, uint disposition, uint flags, IntPtr template);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetFileInformationByHandleEx(SafeFileHandle h, int infoClass, out FILE_ID_INFO info, uint size);
}

/// <summary>Makes one directory and says whether this call made it (Directory.CreateDirectory does not tell).</summary>
public static class NewFolder
{
    private const int ErrorPathNotFound = 3;
    private const int ErrorAccessDenied = 5;
    private const int ErrorAlreadyExists = 183;

    /// <returns>True when the directory is new; false when something with that name was already there.</returns>
    public static bool Create(string folder)
    {
        if (CreateDirectoryW(Extended(folder), IntPtr.Zero)) return true;
        int err = Marshal.GetLastWin32Error();
        if (err == ErrorAlreadyExists) return false;
        var why = $"폴더를 만들지 못했습니다: {new System.ComponentModel.Win32Exception(err).Message}";
        throw err switch
        {
            ErrorPathNotFound => new DirectoryNotFoundException(why),
            ErrorAccessDenied => new UnauthorizedAccessException(why),
            _ => new IOException(why, unchecked((int)0x80070000) | err),
        };
    }

    /// <summary>The path in the form without the 260 character limit.</summary>
    internal static string Extended(string path)
    {
        if (path.StartsWith(@"\\?\", StringComparison.Ordinal)) return path;
        var full = Path.GetFullPath(path);
        return full.StartsWith(@"\\", StringComparison.Ordinal) ? @"\\?\UNC\" + full[2..] : @"\\?\" + full;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreateDirectoryW(string path, IntPtr security);
}

/// <summary>
/// created-folders.json: the folders PocketShell itself made as new ("새 프로젝트", "새 폴더"). Only these may go to the
/// Recycle Bin from 최근 정리. Written only when the call really made the directory; folders from before this file have
/// no record and count as the user's.
/// </summary>
public sealed class CreatedFolders
{
    private const int MaxEntries = 2000;

    public sealed class Entry
    {
        public string Path { get; set; } = "";
        public FolderIdentity? Identity { get; set; }
        /// <summary>When it was made (ISO UTC) and how ("project" | "folder"): for reading the file by hand.</summary>
        public string At { get; set; } = "";
        public string Via { get; set; } = "";
    }

    private readonly string _path;
    private readonly object _gate = new();

    public CreatedFolders(string home) { _path = FileIn(home); }

    public static string FileIn(string home) => Path.Combine(home, "created-folders.json");

    /// <summary>Call right after <see cref="NewFolder.Create"/> returned true.</summary>
    public void Add(string folder, string via)
    {
        var full = ProjectFolders.Normalize(folder);
        var id = full == null ? null : FolderIdentity.Of(full);
        if (full == null || id == null)
        {
            Log.Info($"created folder {folder} not recorded: no file id on this drive");
            return;
        }
        lock (_gate)
        {
            // Unreadable: leave the file as it is rather than replace every earlier record with this one.
            if (Load() is not { } list) return;
            list.RemoveAll(e => Same(e.Path, full));
            list.Add(new Entry { Path = full, Identity = id, At = Ids.IsoNow(), Via = via });
            if (list.Count > MaxEntries) list.RemoveRange(0, list.Count - MaxEntries);
            try { AtomicFile.WriteAllText(_path, JsonSerializer.Serialize(list, Json.Indented)); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Error($"created-folders.json save failed: {ex.Message}"); }
        }
    }

    public Entry? Find(string? folder)
    {
        var full = ProjectFolders.Normalize(folder);
        return full == null ? null : All().LastOrDefault(e => Same(e.Path, full));
    }

    public List<Entry> All()
    {
        lock (_gate) return Load() ?? [];
    }

    private static bool Same(string a, string b) => string.Equals(a, b, StringComparison.OrdinalIgnoreCase);

    private List<Entry>? Load()
    {
        if (!File.Exists(_path)) return [];
        try { return JsonSerializer.Deserialize<List<Entry>>(File.ReadAllText(_path, Encoding.UTF8), Json.Options) ?? []; }
        catch (Exception ex) when (ex is JsonException or IOException or UnauthorizedAccessException)
        {
            Log.Error($"created-folders.json unreadable: {ex.Message}");
            return null;
        }
    }
}
