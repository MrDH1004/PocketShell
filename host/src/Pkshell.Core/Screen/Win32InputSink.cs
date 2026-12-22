using System.Runtime.InteropServices;

namespace Pkshell.Core.Screen;

/// <summary>
/// The real <see cref="IInputSink"/>: SendInput on the interactive desktop. Every call runs per-monitor DPI aware, so
/// the virtual desktop, the window-under-point lookup and SendInput's absolute coordinates are all physical pixels
/// (the same space as the monitor rectangles the capture thread reads). Never used by the tests.
/// </summary>
public sealed class Win32InputSink(Func<bool?> focusEditable) : IInputSink
{
    private static readonly bool SelfElevated = Environment.IsPrivilegedProcess;

    public (int X, int Y, int Width, int Height) VirtualScreen()
    {
        var old = SetThreadDpiAwarenessContext(PerMonitorAwareV2);
        try
        {
            return (GetSystemMetrics(SmXVirtualScreen), GetSystemMetrics(SmYVirtualScreen),
                GetSystemMetrics(SmCxVirtualScreen), GetSystemMetrics(SmCyVirtualScreen));
        }
        finally { SetThreadDpiAwarenessContext(old); }
    }

    public int Send(IReadOnlyList<InputEvent> events)
    {
        if (events.Count == 0) return 0;
        var inputs = new Input[events.Count];
        for (int i = 0; i < events.Count; i++) inputs[i] = ToInput(events[i]);
        var old = SetThreadDpiAwarenessContext(PerMonitorAwareV2);
        try
        {
            return (int)SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<Input>());
        }
        finally { SetThreadDpiAwarenessContext(old); }
    }

    public bool Blocked(int? x, int? y)
    {
        if (SelfElevated) return false;
        var old = SetThreadDpiAwarenessContext(PerMonitorAwareV2);
        try
        {
            IntPtr hwnd = x is { } px && y is { } py ? WindowFromPoint(new Point { X = px, Y = py }) : GetForegroundWindow();
            if (hwnd == IntPtr.Zero) return false;
            hwnd = GetAncestor(hwnd, GaRoot);
            if (GetWindowThreadProcessId(hwnd, out var pid) == 0 || pid == 0) return false;
            return IsElevated(pid);
        }
        finally { SetThreadDpiAwarenessContext(old); }
    }

    public bool? FocusEditable() => focusEditable();

    /// <summary>TokenElevation of another process; false when it cannot be read (protected processes).</summary>
    private static bool IsElevated(uint pid)
    {
        IntPtr process = OpenProcess(ProcessQueryLimitedInformation, false, pid);
        if (process == IntPtr.Zero) return false;
        try
        {
            if (!OpenProcessToken(process, TokenQuery, out var token)) return false;
            try
            {
                return GetTokenInformation(token, TokenElevationClass, out int elevated, sizeof(int), out _) && elevated != 0;
            }
            finally { CloseHandle(token); }
        }
        finally { CloseHandle(process); }
    }

    private static Input ToInput(InputEvent e)
    {
        var input = new Input();
        switch (e.Kind)
        {
            case InputKind.Move:
                input.Type = InputMouse;
                input.U.Mouse = new MouseInput { Dx = e.X, Dy = e.Y, Flags = MouseMove | MouseAbsolute | MouseVirtualDesk };
                break;
            case InputKind.Button:
                input.Type = InputMouse;
                input.U.Mouse = new MouseInput
                {
                    Flags = (e.Button, e.Down) switch
                    {
                        (MouseButton.Left, true) => 0x0002u,
                        (MouseButton.Left, false) => 0x0004u,
                        (MouseButton.Right, true) => 0x0008u,
                        (MouseButton.Right, false) => 0x0010u,
                        (MouseButton.Middle, true) => 0x0020u,
                        _ => 0x0040u,
                    },
                };
                break;
            case InputKind.Wheel:
                input.Type = InputMouse;
                input.U.Mouse = new MouseInput { MouseData = unchecked((uint)e.Data), Flags = e.Horizontal ? 0x1000u : 0x0800u }; // HWHEEL / WHEEL
                break;
            case InputKind.Key:
                input.Type = InputKeyboard;
                input.U.Keyboard = new KeybdInput
                {
                    Vk = e.Vk,
                    Scan = (ushort)MapVirtualKeyW(e.Vk, 0), // MAPVK_VK_TO_VSC: some apps read the scan code
                    Flags = (Extended(e.Vk) ? KeyExtended : 0) | (e.Down ? 0 : KeyUp),
                };
                break;
            case InputKind.Unicode:
                input.Type = InputKeyboard;
                input.U.Keyboard = new KeybdInput { Scan = e.Ch, Flags = KeyUnicode | (e.Down ? 0 : KeyUp) };
                break;
        }
        return input;
    }

    /// <summary>Navigation keys and the right-hand / Windows keys need KEYEVENTF_EXTENDEDKEY (else they act as the numpad keys).</summary>
    private static bool Extended(ushort vk) => vk is >= 0x21 and <= 0x28 or 0x2D or 0x2E or 0x5B or 0x5C or 0x5D or 0x6F or 0x90 or 0xA3 or 0xA5;

    private const uint InputMouse = 0, InputKeyboard = 1;
    private const uint MouseMove = 0x0001, MouseAbsolute = 0x8000, MouseVirtualDesk = 0x4000;
    private const uint KeyExtended = 0x0001, KeyUp = 0x0002, KeyUnicode = 0x0004;
    private const int SmXVirtualScreen = 76, SmYVirtualScreen = 77, SmCxVirtualScreen = 78, SmCyVirtualScreen = 79;
    private const uint GaRoot = 2;
    private const uint ProcessQueryLimitedInformation = 0x1000, TokenQuery = 0x0008;
    private const int TokenElevationClass = 20;
    private static readonly IntPtr PerMonitorAwareV2 = new(-4);

    [StructLayout(LayoutKind.Sequential)]
    private struct MouseInput
    {
        public int Dx, Dy;
        public uint MouseData, Flags, Time;
        public IntPtr ExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct KeybdInput
    {
        public ushort Vk, Scan;
        public uint Flags, Time;
        public IntPtr ExtraInfo;
    }

    [StructLayout(LayoutKind.Explicit)]
    private struct InputUnion
    {
        [FieldOffset(0)] public MouseInput Mouse;
        [FieldOffset(0)] public KeybdInput Keyboard;
    }

    internal static int InputSize => Marshal.SizeOf<Input>();

    /// <summary>INPUT: 40 bytes on x64 (type + padding + the 32-byte MOUSEINPUT union).</summary>
    [StructLayout(LayoutKind.Sequential)]
    private struct Input
    {
        public uint Type;
        public InputUnion U;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Point
    {
        public int X, Y;
    }

    [DllImport("user32.dll", SetLastError = true)] private static extern uint SendInput(uint count, Input[] inputs, int size);
    [DllImport("user32.dll")] private static extern int GetSystemMetrics(int index);
    [DllImport("user32.dll")] private static extern uint MapVirtualKeyW(uint code, uint mapType);
    [DllImport("user32.dll")] private static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll")] private static extern IntPtr WindowFromPoint(Point p);
    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] private static extern IntPtr GetAncestor(IntPtr hwnd, uint flags);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
    [DllImport("kernel32.dll", SetLastError = true)] private static extern IntPtr OpenProcess(uint access, bool inherit, uint pid);
    [DllImport("advapi32.dll", SetLastError = true)] private static extern bool OpenProcessToken(IntPtr process, uint access, out IntPtr token);
    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool GetTokenInformation(IntPtr token, int infoClass, out int info, int length, out int returned);
    [DllImport("kernel32.dll")] private static extern bool CloseHandle(IntPtr handle);
}
