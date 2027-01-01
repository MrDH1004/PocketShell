using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Automation;
using Pkshell.Core.Screen;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>
/// Read-only: does the PC's focused element take text, and where are it and its caret? Used after a remote click so the
/// phone can open its keyboard by itself and keep the caret in view (PC 화면 원격 조작). Consoles (conhost, Windows
/// Terminal) always do; otherwise UI Automation's focused element by <see cref="FocusRules"/>; where that does not tell,
/// a visible caret counts. Only the kind, state and position of the element are read, never its name, value or text
/// (so nothing of a password field either). Null = unknown (UI Automation slow or unavailable).
/// </summary>
internal static class ScreenFocus
{
    public static RemoteFocus Read()
    {
        // UI Automation and MSAA call into the focused app: a hung app must not hold the caller. One probe at a time:
        // while an earlier one still hangs, the answer is unknown (no pile of blocked threads).
        Task<RemoteFocus> probe;
        lock (Gate)
        {
            if (_probe is { IsCompleted: false }) return default;
            _probe = probe = Task.Run(Probe);
        }
        return probe.Wait(TimeSpan.FromSeconds(1)) ? probe.Result : default;
    }

    private static readonly object Gate = new();
    private static Task<RemoteFocus>? _probe;

    private static RemoteFocus Probe()
    {
        var fg = GetForegroundWindow();
        if (fg == IntPtr.Zero) return new RemoteFocus(false);
        var old = SetThreadDpiAwarenessContext(new IntPtr(-4)); // per-monitor aware v2: physical pixels, as the stream's monitors
        try
        {
            return Of(fg, () => AutomationElement.FocusedElement);
        }
        finally { SetThreadDpiAwarenessContext(old); }
    }

    /// <summary>The focus inside top-level window <paramref name="window"/>; <paramref name="focused"/> reads its focused element.</summary>
    internal static RemoteFocus Of(IntPtr window, Func<AutomationElement?> focused)
    {
        var cls = new StringBuilder(64);
        GetClassNameW(window, cls, cls.Capacity);
        var caret = Caret(window);
        if (FocusRules.IsConsole(cls.ToString(), null)) return new RemoteFocus(true, caret);
        bool read = false;
        try
        {
            var el = focused();
            if (el != null)
            {
                var type = el.Current.ControlType.ProgrammaticName.Replace("ControlType.", "", StringComparison.Ordinal);
                bool? readOnly = el.TryGetCurrentPattern(ValuePattern.Pattern, out var v) && v is ValuePattern vp ? vp.Current.IsReadOnly : null;
                bool? textReadOnly = type is "Document" or "ComboBox" && readOnly != true ? TextReadOnly(el) : null;
                var editable = FocusRules.Editable(cls.ToString(), el.Current.ClassName, type, readOnly, textReadOnly);
                read = true;
                if (editable is { } e) return new RemoteFocus(e, e ? caret : null, e ? Rect(el.Current.BoundingRectangle) : null);
            }
        }
        catch (Exception ex) when (ex is ElementNotAvailableException or InvalidOperationException or COMException or TimeoutException)
        {
            Log.Warn($"screen: UI Automation focus read failed: {ex.GetType().Name}");
        }
        // UI Automation does not know: a caret means text input.
        return new RemoteFocus(caret != null ? true : read ? false : null, caret);
    }

    /// <summary>Whether the text at the caret is read-only (Word and other rich editors have no value pattern); null = unknown.</summary>
    private static bool? TextReadOnly(AutomationElement el)
    {
        if (!el.TryGetCurrentPattern(TextPattern.Pattern, out var t) || t is not TextPattern tp) return null;
        var at = tp.GetSelection().FirstOrDefault();
        return at?.GetAttributeValue(TextPattern.IsReadOnlyAttribute) as bool?;
    }

    private static PixelRect? Rect(System.Windows.Rect r) =>
        r.IsEmpty || double.IsInfinity(r.Width) || r.Width < 1 || r.Height < 1 ? null : new PixelRect((int)r.X, (int)r.Y, (int)r.Width, (int)r.Height);

    /// <summary>
    /// The visible caret of the window's thread through MSAA (OBJID_CARET): the system caret, and the one Chromium
    /// reports without exposing anything else. Null when there is none.
    /// </summary>
    private static PixelRect? Caret(IntPtr window)
    {
        uint thread = GetWindowThreadProcessId(window, out _);
        var info = new GuiThreadInfo { Size = (uint)Marshal.SizeOf<GuiThreadInfo>() };
        if (thread == 0 || !GetGUIThreadInfo(thread, ref info)) return null;
        var hwnd = info.Caret != IntPtr.Zero ? info.Caret : info.Focus;
        if (hwnd == IntPtr.Zero) return null;
        var iid = new Guid("618736E0-3C3D-11CF-810C-00AA00389B71"); // IAccessible
        if (AccessibleObjectFromWindow(hwnd, ObjIdCaret, ref iid, out var o) != 0 || o is not Accessibility.IAccessible acc) return null;
        try
        {
            if (acc.get_accState(0) is int state && (state & StateInvisible) != 0) return null;
            acc.accLocation(out int x, out int y, out int w, out int h, 0);
            return h <= 0 ? null : new PixelRect(x, y, Math.Max(1, w), h);
        }
        catch (Exception ex) when (ex is COMException or NotImplementedException or ArgumentException or InvalidCastException)
        {
            return null; // the window went away, or has no caret object
        }
        finally { Marshal.ReleaseComObject(acc); }
    }

    private const uint ObjIdCaret = 0xFFFFFFF8;
    private const int StateInvisible = 0x8000;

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
    [DllImport("user32.dll")] private static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    [DllImport("oleacc.dll")]
    private static extern int AccessibleObjectFromWindow(IntPtr hwnd, uint objectId, ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object? acc);
}
