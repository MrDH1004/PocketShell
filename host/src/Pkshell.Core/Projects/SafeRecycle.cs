using System.Globalization;
using System.Runtime.InteropServices;
using Microsoft.Win32;
using Pkshell.Core.Util;

namespace Pkshell.Core.Projects;

/// <summary>
/// Folder (or file) → Windows Recycle Bin, never a permanent delete. <see cref="RecycleBin.Send"/> (SHFileOperation) silently
/// deletes for good what the bin cannot take; this one checks first (<see cref="WhyNot"/>), and IFileOperation's sink
/// refuses the item at the last moment when the shell would not recycle it.
/// </summary>
public static class SafeRecycle
{
    /// <summary>The shell's path limit for the item itself (what is inside may be longer).</summary>
    public const int MaxPath = 259;

    /// <summary>Bin settings of a drive: <paramref name="MaxBytes"/> null = no limit known.</summary>
    public sealed record BinSettings(bool Disabled, long? MaxBytes);

    /// <summary>null when a folder of this size can go to the Recycle Bin, else the reason (Korean, shown on the phone).</summary>
    public static string? WhyNot(string folder, long bytes) => WhyNot(folder, bytes, DriveTypeOf(folder), SettingsOf(folder));

    internal static string? WhyNot(string folder, long bytes, DriveType drive, BinSettings bin)
    {
        if (folder.StartsWith(@"\\", StringComparison.Ordinal) || drive == DriveType.Network) return "네트워크 드라이브라 휴지통으로 보낼 수 없습니다";
        if (drive != DriveType.Fixed) return "휴지통이 없는 드라이브입니다";
        if (folder.Length > MaxPath) return "경로가 너무 길어 휴지통으로 보낼 수 없습니다";
        if (bin.Disabled) return "이 드라이브는 휴지통을 쓰지 않도록 설정되어 있습니다";
        if (bin.MaxBytes is { } max && bytes > max) return $"휴지통 용량({Size(max)})보다 큽니다 ({Size(bytes)})";
        return null;
    }

    public static string Size(long bytes)
    {
        string[] units = ["B", "KB", "MB", "GB", "TB"];
        double v = bytes;
        int u = 0;
        while (v >= 1024 && u < units.Length - 1) { v /= 1024; u++; }
        return v.ToString(u == 0 ? "0" : "0.#", CultureInfo.InvariantCulture) + " " + units[u];
    }

    private static DriveType DriveTypeOf(string folder)
    {
        try { return Path.GetPathRoot(folder) is { Length: > 0 } root && !root.StartsWith(@"\\", StringComparison.Ordinal) ? new DriveInfo(root).DriveType : DriveType.Unknown; }
        catch (ArgumentException) { return DriveType.Unknown; }
    }

    /// <summary>
    /// What Explorer's "휴지통 속성" and the policies say for the folder's volume. A volume Explorer has no settings for
    /// yet gets a conservative 5% of the drive (the smallest default Windows uses).
    /// </summary>
    private static BinSettings SettingsOf(string folder)
    {
        const string policies = @"Software\Microsoft\Windows\CurrentVersion\Policies\Explorer";
        const string bitBucket = @"Software\Microsoft\Windows\CurrentVersion\Explorer\BitBucket";
        static bool On(RegistryKey hive, string key, string name)
        {
            using var k = hive.OpenSubKey(key);
            return k?.GetValue(name) is int v && v != 0;
        }
        try
        {
            if (On(Registry.CurrentUser, policies, "NoRecycleFiles") || On(Registry.LocalMachine, policies, "NoRecycleFiles")) return new BinSettings(true, null);
            var mount = new char[1024];
            if (!GetVolumePathNameW(folder, mount, mount.Length)) return new BinSettings(true, null);
            var root = new string(mount).TrimEnd('\0');
            var volume = new char[64];
            if (!GetVolumeNameForVolumeMountPointW(root, volume, volume.Length)) return new BinSettings(true, null); // subst and the like: no bin of its own
            var name = new string(volume).TrimEnd('\0'); // \\?\Volume{guid}\
            var guid = name[name.IndexOf('{', StringComparison.Ordinal)..].TrimEnd('\\');
            using var v = Registry.CurrentUser.OpenSubKey($@"{bitBucket}\Volume\{guid}");
            if (v?.GetValue("NukeOnDelete") is int nuke && nuke != 0) return new BinSettings(true, null);
            if (v?.GetValue("MaxCapacity") is int mb) return new BinSettings(mb == 0, (long)(uint)mb * 1024 * 1024);
            return new BinSettings(false, new DriveInfo(root).TotalSize / 20);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or System.Security.SecurityException or ArgumentException)
        {
            Log.Warn($"recycle bin settings of {folder} unreadable: {ex.Message}");
            return new BinSettings(true, null);
        }
    }

    /// <summary>
    /// Moves the folder to the Recycle Bin in one piece. Returns null on success, else the reason. A folder with a file
    /// in use is refused untouched (the shell would move the other files one by one and leave half a folder behind).
    /// </summary>
    /// <param name="lastCheck">Runs right before the shell takes the folder; a reason stops it.</param>
    public static string? Send(string folder, Func<string?>? lastCheck = null)
    {
        string? result = "휴지통으로 옮기지 못했습니다";
        // The shell's file operation belongs on an STA thread.
        var t = new Thread(() =>
        {
            try { result = SendSta(folder, lastCheck); }
            catch (Exception ex) when (ex is COMException or InvalidCastException or IOException or UnauthorizedAccessException or ArgumentException or NotImplementedException)
            {
                Log.Warn($"recycle {folder}: {ex.GetType().Name} 0x{ex.HResult:X8} {ex.Message}");
                result = $"휴지통으로 옮기지 못했습니다 (오류 0x{ex.HResult:X8})";
            }
        }) { IsBackground = true, Name = "recycle" };
        t.SetApartmentState(ApartmentState.STA);
        t.Start();
        t.Join();
        return result;
    }

    private static string? SendSta(string folder, Func<string?>? lastCheck)
    {
        if (MovableProblem(folder) is { } busy) return busy;
        var iid = typeof(IShellItem).GUID;
        SHCreateItemFromParsingName(folder, IntPtr.Zero, in iid, out var item);
        var op = (IFileOperation)Activator.CreateInstance(Type.GetTypeFromCLSID(new Guid("3AD05575-8857-4850-9277-11B85BDB8E09"), throwOnError: true)!)!;
        try
        {
            op.SetOperationFlags(FOF_ALLOWUNDO | FOF_SILENT | FOF_NOCONFIRMATION | FOF_NOERRORUI | FOF_NOCONFIRMMKDIR | FOF_NO_CONNECTED_ELEMENTS
                | FOFX_RECYCLEONDELETE | FOFX_EARLYFAILURE);
            var sink = new Sink(lastCheck);
            op.DeleteItem(item, sink);
            int rc = op.PerformOperations();
            op.GetAnyOperationsAborted(out bool aborted);
            if (sink.Refused != null) return sink.Refused;
            if (rc != 0 || aborted || sink.Failure != 0)
            {
                Log.Warn($"recycle {folder}: result 0x{rc:X8}, item 0x{sink.Failure:X8}, aborted {aborted}");
                int code = sink.Failure != 0 ? sink.Failure : rc;
                return $"휴지통으로 옮기지 못했습니다 (오류 0x{code:X8})";
            }
            if (Path.Exists(folder)) return "폴더가 아직 남아 있습니다 (다른 프로그램이 쓰고 있을 수 있습니다)";
            if (!sink.InBin) Log.Error($"recycle {folder}: the shell reported no Recycle Bin item"); // cannot happen after PreDeleteItem's check
            return null;
        }
        finally
        {
            Marshal.FinalReleaseComObject(op);
            Marshal.FinalReleaseComObject(item);
        }
    }

    /// <summary>
    /// Renames the folder (Directory.Move takes a file too) to a sibling name and back: Windows refuses that while anything inside is open, which is the
    /// same condition under which the shell could not move it as a whole.
    /// </summary>
    private static string? MovableProblem(string folder)
    {
        const string busy = "다른 프로그램이 이 폴더를 쓰고 있습니다";
        var probe = Path.Combine(Path.GetDirectoryName(folder)!, $".psh-{Guid.NewGuid():N}"[..12]);
        try { Directory.Move(folder, probe); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log.Info($"recycle {folder}: not movable: {ex.Message}");
            return busy;
        }
        for (int i = 0; ; i++)
        {
            try { Directory.Move(probe, folder); return null; }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                // A virus scanner may have opened something in between: it lets go shortly.
                if (i < 50) { Thread.Sleep(100); continue; }
                Log.Error($"recycle: {folder} is now named {probe} and could not be renamed back: {ex.Message}");
                return $"폴더 이름을 되돌리지 못했습니다. 지금 이름: {Path.GetFileName(probe)}";
            }
        }
    }

    private sealed class Sink(Func<string?>? lastCheck) : IFileOperationProgressSink
    {
        private const uint TSF_DELETE_RECYCLE_IF_POSSIBLE = 0x80;
        private const int E_ABORT = unchecked((int)0x80004004);
        private bool _checked;

        public string? Refused { get; private set; }
        public int Failure { get; private set; }
        public bool InBin { get; private set; }

        public int PreDeleteItem(uint flags, IShellItem? item)
        {
            if ((flags & TSF_DELETE_RECYCLE_IF_POSSIBLE) == 0)
            {
                Refused = "이 폴더는 휴지통으로 보낼 수 없습니다 (영구 삭제가 되므로 중단)";
                return E_ABORT;
            }
            if (!_checked)
            {
                _checked = true;
                Refused = lastCheck?.Invoke();
                if (Refused != null) return E_ABORT;
            }
            return 0;
        }

        public int PostDeleteItem(uint flags, IShellItem? item, int hr, IShellItem? newItem)
        {
            if (hr < 0) Failure = hr;
            else if (newItem != null) InBin = true;
            return 0;
        }

        public int StartOperations() => 0;
        public int FinishOperations(int hr) => 0;
        public int PreRenameItem(uint f, IShellItem? i, string? n) => 0;
        public int PostRenameItem(uint f, IShellItem? i, string? n, int hr, IShellItem? c) => 0;
        public int PreMoveItem(uint f, IShellItem? i, IShellItem? d, string? n) => 0;
        public int PostMoveItem(uint f, IShellItem? i, IShellItem? d, string? n, int hr, IShellItem? c) => 0;
        public int PreCopyItem(uint f, IShellItem? i, IShellItem? d, string? n) => 0;
        public int PostCopyItem(uint f, IShellItem? i, IShellItem? d, string? n, int hr, IShellItem? c) => 0;
        public int PreNewItem(uint f, IShellItem? d, string? n) => 0;
        public int PostNewItem(uint f, IShellItem? d, string? n, string? t, uint a, int hr, IShellItem? c) => 0;
        public int UpdateProgress(uint total, uint soFar) => 0;
        public int ResetTimer() => 0;
        public int PauseTimer() => 0;
        public int ResumeTimer() => 0;
    }

    // ---- shellapi.h / ShObjIdl_core.h (SDK 10.0.22621)

    private const uint FOF_SILENT = 0x0004;
    private const uint FOF_NOCONFIRMATION = 0x0010;
    private const uint FOF_ALLOWUNDO = 0x0040;
    private const uint FOF_NOCONFIRMMKDIR = 0x0200;
    private const uint FOF_NOERRORUI = 0x0400;
    private const uint FOF_NO_CONNECTED_ELEMENTS = 0x2000; // "x_files" next to "x.htm" would take each other along
    private const uint FOFX_RECYCLEONDELETE = 0x00080000;
    private const uint FOFX_EARLYFAILURE = 0x00100000;

    [DllImport("shell32.dll", CharSet = CharSet.Unicode, PreserveSig = false)]
    private static extern void SHCreateItemFromParsingName(string path, IntPtr bindCtx, in Guid riid, [MarshalAs(UnmanagedType.Interface)] out IShellItem item);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetVolumePathNameW(string file, [Out] char[] volumePath, int length);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetVolumeNameForVolumeMountPointW(string mountPoint, [Out] char[] volumeName, int length);

    [ComImport, Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IShellItem
    {
        // Only passed around, never called.
    }

    [ComImport, Guid("947AAB5F-0A5C-4C13-B4D6-4BF7836FC9F8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IFileOperation
    {
        uint Advise(IFileOperationProgressSink sink);
        void Unadvise(uint cookie);
        void SetOperationFlags(uint flags);
        void SetProgressMessage([MarshalAs(UnmanagedType.LPWStr)] string message);
        void SetProgressDialog(IntPtr dialog);
        void SetProperties(IntPtr properties);
        void SetOwnerWindow(IntPtr hwnd);
        void ApplyPropertiesToItem(IShellItem item);
        void ApplyPropertiesToItems(IntPtr items);
        void RenameItem(IShellItem item, [MarshalAs(UnmanagedType.LPWStr)] string name, IFileOperationProgressSink? sink);
        void RenameItems(IntPtr items, [MarshalAs(UnmanagedType.LPWStr)] string name);
        void MoveItem(IShellItem item, IShellItem dest, [MarshalAs(UnmanagedType.LPWStr)] string? name, IFileOperationProgressSink? sink);
        void MoveItems(IntPtr items, IShellItem dest);
        void CopyItem(IShellItem item, IShellItem dest, [MarshalAs(UnmanagedType.LPWStr)] string? name, IFileOperationProgressSink? sink);
        void CopyItems(IntPtr items, IShellItem dest);
        void DeleteItem(IShellItem item, IFileOperationProgressSink? sink);
        void DeleteItems(IntPtr items);
        void NewItem(IShellItem dest, uint attributes, [MarshalAs(UnmanagedType.LPWStr)] string name, [MarshalAs(UnmanagedType.LPWStr)] string? template, IFileOperationProgressSink? sink);
        [PreserveSig] int PerformOperations();
        void GetAnyOperationsAborted([MarshalAs(UnmanagedType.Bool)] out bool aborted);
    }

    [ComVisible(true), Guid("04B0F1A7-9490-44BC-96E1-4296A31252E2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IFileOperationProgressSink
    {
        [PreserveSig] int StartOperations();
        [PreserveSig] int FinishOperations(int hr);
        [PreserveSig] int PreRenameItem(uint flags, IShellItem? item, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostRenameItem(uint flags, IShellItem? item, [MarshalAs(UnmanagedType.LPWStr)] string? name, int hr, IShellItem? created);
        [PreserveSig] int PreMoveItem(uint flags, IShellItem? item, IShellItem? dest, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostMoveItem(uint flags, IShellItem? item, IShellItem? dest, [MarshalAs(UnmanagedType.LPWStr)] string? name, int hr, IShellItem? created);
        [PreserveSig] int PreCopyItem(uint flags, IShellItem? item, IShellItem? dest, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostCopyItem(uint flags, IShellItem? item, IShellItem? dest, [MarshalAs(UnmanagedType.LPWStr)] string? name, int hr, IShellItem? created);
        [PreserveSig] int PreDeleteItem(uint flags, IShellItem? item);
        [PreserveSig] int PostDeleteItem(uint flags, IShellItem? item, int hr, IShellItem? newItem);
        [PreserveSig] int PreNewItem(uint flags, IShellItem? dest, [MarshalAs(UnmanagedType.LPWStr)] string? name);
        [PreserveSig] int PostNewItem(uint flags, IShellItem? dest, [MarshalAs(UnmanagedType.LPWStr)] string? name, [MarshalAs(UnmanagedType.LPWStr)] string? template, uint attributes, int hr, IShellItem? created);
        [PreserveSig] int UpdateProgress(uint total, uint soFar);
        [PreserveSig] int ResetTimer();
        [PreserveSig] int PauseTimer();
        [PreserveSig] int ResumeTimer();
    }
}
