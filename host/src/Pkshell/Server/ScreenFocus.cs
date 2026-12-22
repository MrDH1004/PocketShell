using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Automation;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>
/// Read-only: does the PC's focused element take text? Used after a remote click so the phone can open its keyboard
/// by itself (PC 화면 원격 조작). Consoles (conhost, Windows Terminal) always do; otherwise UI Automation's focused
/// element: Edit (unless its value is read-only), Document only with a writable value. When UI Automation fails, a
/// system caret in the foreground thread counts. Null = unknown (UI Automation slow or unavailable).
/// </summary>
internal static class ScreenFocus
{
    public static bool? Editable()
    {
        var fg = GetForegroundWindow();
        if (fg == IntPtr.Zero) return false;
        var cls = new StringBuilder(64);
        GetClassNameW(fg, cls, cls.Capacity);
        if (cls.ToString() is "ConsoleWindowClass" or "CASCADIA_HOSTING_WINDOW_CLASS" or "PseudoConsoleWindow") return true;
        // UI Automation calls into the focused app: a hung app must not hold the caller. One probe at a time: while
        // an earlier one still hangs, the answer is unknown (no pile of blocked UIA threads).
        Task<bool?> probe;
        lock (Gate)
        {
            if (_probe is { IsCompleted: false }) return null;
            _probe = probe = Task.Run(FromAutomation);
        }
        if (!probe.Wait(TimeSpan.FromSeconds(1))) return null;
        return probe.Result ?? HasCaret(fg);
    }

    private static readonly object Gate = new();
    private static Task<bool?>? _probe;

    private static bool? FromAutomation()
    {
        try
        {
            var el = AutomationElement.FocusedElement;
            if (el == null) return null;
            var type = el.Current.ControlType;
            if (type != ControlType.Edit && type != ControlType.Document) return false;
            if (el.TryGetCurrentPattern(ValuePattern.Pattern, out var p) && p is ValuePattern vp) return !vp.Current.IsReadOnly;
            // An Edit without a value pattern is still an edit box; a Document without one (a web page) is not known.
            return type == ControlType.Edit ? true : null;
        }
        catch (Exception ex) when (ex is ElementNotAvailableException or InvalidOperationException or COMException)
        {
            Log.Warn($"screen: UI Automation focus read failed: {ex.Message}");
            return null;
        }
    }

    private static bool? HasCaret(IntPtr fg)
    {
        uint thread = GetWindowThreadProcessId(fg, out _);
        var info = new GuiThreadInfo { Size = (uint)Marshal.SizeOf<GuiThreadInfo>() };
        if (thread == 0 || !GetGUIThreadInfo(thread, ref info)) return null;
        return info.Caret != IntPtr.Zero ? true : null;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct GuiThreadInfo
    {
        public uint Size, Flags;
        public IntPtr Active, Focus, Capture, MenuOwner, MoveSize, Caret;
        public int CaretLeft, CaretTop, CaretRight, CaretBottom;
    }

    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int GetClassNameW(IntPtr hwnd, StringBuilder name, int max);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
    [DllImport("user32.dll")] private static extern bool GetGUIThreadInfo(uint thread, ref GuiThreadInfo info);
}
