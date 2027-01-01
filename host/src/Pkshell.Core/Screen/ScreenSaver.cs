using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32;
using Pkshell.Core.Util;

namespace Pkshell.Core.Screen;

public enum SaverEnd { NotRunning, Ended, Secure, Failed }

/// <summary>The PC's screen saver. <see cref="RemoteControl"/> decides who may end it.</summary>
public interface IScreenSaver
{
    bool Running { get; }
    /// <summary>Windows asks for the password after it: it is left alone.</summary>
    bool Secure { get; }
    /// <summary>Closes it and waits until it is gone (up to a few seconds).</summary>
    SaverEnd End();
}

/// <summary>
/// A running screen saver has its own desktop ("Screen-saver"), which cannot be duplicated and gets no input from ours.
/// It is ended the way Microsoft describes (KB 140723): open that desktop and post WM_CLOSE to the visible windows there;
/// without such a desktop the saver is on ours. Only windows of a .scr program get the message. A saver that asks for
/// the password is never touched, and no setting of the user is changed.
/// </summary>
public sealed class Win32ScreenSaver : IScreenSaver
{
    private readonly string _desktop;
    private readonly Func<uint, string?> _program;
    private readonly Func<bool> _running, _secure;
    private readonly TimeSpan _wait;

    public Win32ScreenSaver() : this("Screen-saver", ProgramOf, IsRunning, IsSecure, TimeSpan.FromSeconds(3)) { }

    /// <summary>For tests: another desktop, and no look at the real saver.</summary>
    internal Win32ScreenSaver(string desktop, Func<uint, string?> program, Func<bool> running, Func<bool> secure, TimeSpan wait) =>
        (_desktop, _program, _running, _secure, _wait) = (desktop, program, running, secure, wait);

    public bool Running => _running();
    public bool Secure => _secure();

    public SaverEnd End()
    {
        if (!Running) return SaverEnd.NotRunning;
        if (Secure)
        {
            Log.Info("screen saver: asks for the password, left alone");
            return SaverEnd.Secure;
        }
        int closed = 0;
        // Messages go between threads of one desktop: a thread of its own joins the saver's (it has no window or hook yet).
        var t = new Thread(() => closed = Close()) { IsBackground = true, Name = "screen-saver-end" };
        t.Start();
        t.Join();
        var until = Environment.TickCount64 + (long)_wait.TotalMilliseconds;
        while (Running && Environment.TickCount64 < until) Thread.Sleep(50);
        bool gone = !Running;
        Log.Info($"screen saver: {closed} window(s) closed, {(gone ? "ended" : "STILL RUNNING")}");
        return gone ? SaverEnd.Ended : SaverEnd.Failed;
    }

    private int Close()
    {
        var desktop = OpenDesktopW(_desktop, 0, false, DesktopReadObjects | DesktopWriteObjects);
        int error = Marshal.GetLastWin32Error();
        try
        {
            if (desktop != IntPtr.Zero)
            {
                bool joined = SetThreadDesktop(desktop);
                Log.Info($"screen saver: desktop \"{_desktop}\" opened{(joined ? "" : $", not joined ({Error(Marshal.GetLastWin32Error())})")}");
            }
            else
            {
                Log.Info($"screen saver: desktop \"{_desktop}\" not opened ({Error(error)})");
                if (error != ErrorFileNotFound) return 0;
            }
            int closed = 0;
            bool listed = EnumDesktopWindows(desktop, (hwnd, _) => // no handle = the calling thread's desktop, ours
            {
                if (!IsWindowVisible(hwnd)) return true;
                GetWindowThreadProcessId(hwnd, out var pid);
                var program = _program(pid);
                if (program?.EndsWith(".scr", StringComparison.OrdinalIgnoreCase) != true)
                {
                    if (desktop != IntPtr.Zero) Log.Info($"screen saver: window of {Path.GetFileName(program) ?? $"process {pid}"} left alone");
                    return true;
                }
                bool posted = PostMessageW(hwnd, WmClose, IntPtr.Zero, IntPtr.Zero);
                Log.Info($"screen saver: WM_CLOSE to {Path.GetFileName(program)} {(posted ? "posted" : $"failed ({Error(Marshal.GetLastWin32Error())})")}");
                if (posted) closed++;
                return true;
            }, IntPtr.Zero);
            if (!listed && closed == 0) Log.Warn($"screen saver: windows not listed ({Error(Marshal.GetLastWin32Error())})");
            return closed;
        }
        finally
        {
            // The thread ends right after; a desktop it still uses cannot be closed by it.
            if (desktop != IntPtr.Zero && !CloseDesktop(desktop)) _ = Task.Delay(1000).ContinueWith(_ => CloseDesktop(desktop));
        }
    }

    private static string Error(int code) => $"{code} {new Win32Exception(code).Message}";

    public static bool IsRunning() => SystemParametersInfoW(SpiGetScreenSaverRunning, 0, out var on, 0) && on != 0;

    /// <summary>The password setting, the user's or a policy's; true when it cannot be read.</summary>
    public static bool IsSecure()
    {
        if (!SystemParametersInfoW(SpiGetScreenSaveSecure, 0, out var on, 0) || on != 0) return true;
        using var policy = Registry.CurrentUser.OpenSubKey(@"Software\Policies\Microsoft\Windows\Control Panel\Desktop");
        return policy?.GetValue("ScreenSaverIsSecure")?.ToString() == "1";
    }

    private static string? ProgramOf(uint pid)
    {
        var h = OpenProcess(ProcessQueryLimitedInformation, false, pid);
        if (h == IntPtr.Zero) return null;
        try
        {
            var sb = new StringBuilder(1024);
            int size = sb.Capacity;
            return QueryFullProcessImageNameW(h, 0, sb, ref size) ? sb.ToString() : null;
        }
        finally { CloseHandle(h); }
    }

    private const uint DesktopReadObjects = 0x0001, DesktopWriteObjects = 0x0080;
    private const uint WmClose = 0x0010, ProcessQueryLimitedInformation = 0x1000;
    private const uint SpiGetScreenSaverRunning = 0x0072, SpiGetScreenSaveSecure = 0x0076;
    private const int ErrorFileNotFound = 2;

    private delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr param);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr OpenDesktopW(string name, uint flags, bool inherit, uint access);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool SetThreadDesktop(IntPtr desktop);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool EnumDesktopWindows(IntPtr desktop, EnumWindowsProc each, IntPtr param);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool PostMessageW(IntPtr hwnd, uint msg, IntPtr w, IntPtr l);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool SystemParametersInfoW(uint action, uint param, out int value, uint winIni);
    [DllImport("kernel32.dll", SetLastError = true)] private static extern IntPtr OpenProcess(uint access, bool inherit, uint pid);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool QueryFullProcessImageNameW(IntPtr process, uint flags, StringBuilder name, ref int size);
    [DllImport("kernel32.dll")] private static extern bool CloseHandle(IntPtr h);
}
