using System.Text.Json;
using Pkshell.Core.Util;

namespace Pkshell.Core.Screen;

public enum InputKind { Move, Button, Wheel, Key, Unicode }

public enum MouseButton { Left, Right, Middle }

/// <summary>
/// One synthetic input event. <see cref="Move"/>: absolute position on the whole virtual desktop, normalized 0..65535
/// (X, Y). Button: <see cref="Button"/> + Down. Wheel: Data = delta (120 = one notch), Horizontal. Key: Vk + Down.
/// Unicode: Ch + Down (typed as a character whatever the PC's keyboard layout / IME state).
/// </summary>
public readonly record struct InputEvent(InputKind Kind, int X = 0, int Y = 0, MouseButton Button = MouseButton.Left, bool Down = false,
    int Data = 0, bool Horizontal = false, ushort Vk = 0, char Ch = '\0')
{
    public static InputEvent MoveTo(int x, int y) => new(InputKind.Move, X: x, Y: y);
    public static InputEvent Mouse(MouseButton b, bool down) => new(InputKind.Button, Button: b, Down: down);
    public static InputEvent Wheel(int delta, bool horizontal) => new(InputKind.Wheel, Data: delta, Horizontal: horizontal);
    public static InputEvent Key(ushort vk, bool down) => new(InputKind.Key, Vk: vk, Down: down);
    public static InputEvent Char(char c, bool down) => new(InputKind.Unicode, Ch: c, Down: down);
}

/// <summary>Where remote input goes. The real one (<see cref="Win32InputSink"/>) calls SendInput; tests use a recorder.</summary>
public interface IInputSink
{
    /// <summary>The virtual desktop (all monitors) in physical pixels: X, Y, Width, Height.</summary>
    (int X, int Y, int Width, int Height) VirtualScreen();

    /// <summary>Injects the events in order as one batch; returns how many went in (fewer = blocked, e.g. secure desktop).</summary>
    int Send(IReadOnlyList<InputEvent> events);

    /// <summary>
    /// True when the window that would get the input runs elevated while this process does not (UIPI drops the input
    /// silently). <paramref name="x"/>/<paramref name="y"/> = physical point for mouse input; null = the foreground window.
    /// </summary>
    bool Blocked(int? x, int? y);

    /// <summary>Read-only check whether the focused element takes text (edit box, document, console); null = unknown.</summary>
    bool? FocusEditable();
}

/// <summary>A viewer of the screen stream that may ask for control; <see cref="Send"/> queues a JSON message to it.</summary>
public sealed class RemoteClient(string who, Action<string> send)
{
    public string Who { get; } = who;
    public void Send(string json) => send(json);
}

/// <summary>
/// Remote control over the PC 화면 socket (DESIGN "PC 화면 원격 조작"). One paired-device viewer at a time controls
/// (asks with <c>{"type":"control","on":true}</c>); everything it sends is validated, clamped and rate limited, then
/// turned into <see cref="InputEvent"/>s. Coordinates arrive as 0..1 of the streamed monitor and are mapped onto the
/// virtual desktop. Mouse buttons held for a drag are released when control ends or the socket closes, so nothing
/// stays pressed. Keys are always sent as complete presses (modifiers down, key, modifiers up), so no key is ever held.
/// </summary>
public sealed class RemoteControl
{
    public const int MaxText = 500;
    public const int MaxWheel = 2400;
    /// <summary>Messages per second a controller may send (burst = one second's worth); releases are never limited.</summary>
    public const int RatePerSecond = 120;
    private const string ElevatedNotice = "관리자 권한 창은 조작할 수 없음 (PocketShell을 관리자 권한으로 실행하면 가능)";

    private readonly IInputSink _sink;
    private readonly Func<MonitorInfo?> _monitor;
    private readonly Func<bool> _locked;
    private readonly Action<RemoteClient, bool>? _changed;
    private readonly TimeSpan _focusDelay;
    private readonly Func<long> _clockMs;
    private readonly object _gate = new();
    private readonly HashSet<MouseButton> _held = new();
    private RemoteClient? _controller;
    private double _tokens = RatePerSecond;
    private long _lastRefill;
    private long _lastNotice = long.MinValue / 2;
    private int _focusSeq;

    /// <param name="changed">Control started (true) or ended (false) for a client: log / notify the PC's user.</param>
    /// <param name="focusDelay">Wait after a click before reading the focused element (the app needs a moment to move focus).</param>
    public RemoteControl(IInputSink sink, Func<MonitorInfo?> monitor, Func<bool> locked, bool allowed,
        Action<RemoteClient, bool>? changed = null, TimeSpan? focusDelay = null, Func<long>? clockMs = null)
    {
        _sink = sink;
        _monitor = monitor;
        _locked = locked;
        Allowed = allowed;
        _changed = changed;
        _focusDelay = focusDelay ?? TimeSpan.FromMilliseconds(250);
        _clockMs = clockMs ?? (() => Environment.TickCount64);
        _lastRefill = _clockMs();
    }

    /// <summary>config.json <c>remoteControl</c>: false = the stream stays view only.</summary>
    public bool Allowed { get; }

    public RemoteClient? Controller { get { lock (_gate) return _controller; } }

    /// <summary>The state message for a viewer (sent when it joins and whenever its control changes).</summary>
    public string StateJson(RemoteClient c, string? message = null)
    {
        bool active;
        lock (_gate) active = ReferenceEquals(_controller, c);
        return JsonSerializer.Serialize(new { type = "control", allowed = Allowed, active, message });
    }

    /// <summary>
    /// Handles one control message from <paramref name="c"/> (types control / mouse / key / text). False when the
    /// type is not a remote-control one (the caller handles keyframe / monitor).
    /// </summary>
    public bool Handle(RemoteClient c, JsonElement msg)
    {
        if (msg.ValueKind != JsonValueKind.Object || !msg.TryGetProperty("type", out var t) || t.ValueKind != JsonValueKind.String) return false;
        switch (t.GetString())
        {
            case "control":
                if (Bool(msg, "on")) Start(c);
                else Stop(c, null);
                return true;
            case "mouse":
            case "key":
            case "text":
                lock (_gate)
                {
                    if (!ReferenceEquals(_controller, c)) return true; // view only: ignored
                    bool release = t.GetString() == "mouse" && Str(msg, "action") == "up";
                    if (!release && !TakeToken()) return true;
                }
                if (_locked()) return true; // lock screen / secure desktop: never inject
                switch (t.GetString())
                {
                    case "mouse": Mouse(c, msg); break;
                    case "key": Key(c, msg); break;
                    default: Text(c, msg); break;
                }
                return true;
            default:
                return false;
        }
    }

    /// <summary>The viewer left (socket closed): its control ends and held buttons are released.</summary>
    public void Leave(RemoteClient c) => Stop(c, null, reply: false);

    private void Start(RemoteClient c)
    {
        string? refused = null;
        bool started = false;
        lock (_gate)
        {
            if (!Allowed) refused = "PC 설정에서 원격 조작이 꺼져 있음";
            else if (_controller != null && !ReferenceEquals(_controller, c)) refused = "다른 기기가 조작 중";
            else if (_controller == null)
            {
                _controller = c;
                _tokens = RatePerSecond;
                started = true;
            }
        }
        c.Send(StateJson(c, refused));
        if (started)
        {
            Log.Info($"screen: remote control started by {c.Who}");
            _changed?.Invoke(c, true);
        }
    }

    private void Stop(RemoteClient c, string? message, bool reply = true)
    {
        bool stopped;
        lock (_gate)
        {
            stopped = ReferenceEquals(_controller, c);
            if (stopped)
            {
                ReleaseHeld();
                _controller = null;
            }
        }
        if (reply) c.Send(StateJson(c, message));
        if (stopped)
        {
            Log.Info($"screen: remote control ended by {c.Who}");
            _changed?.Invoke(c, false);
        }
    }

    /// <summary>Under <see cref="_gate"/>: lets go of every button a drag still holds.</summary>
    private void ReleaseHeld()
    {
        if (_held.Count == 0) return;
        var ups = _held.Select(b => InputEvent.Mouse(b, false)).ToList();
        _held.Clear();
        _sink.Send(ups);
    }

    private bool TakeToken()
    {
        long now = _clockMs();
        _tokens = Math.Min(RatePerSecond, _tokens + (now - _lastRefill) * RatePerSecond / 1000.0);
        _lastRefill = now;
        if (_tokens < 1) return false;
        _tokens--;
        return true;
    }

    private void Mouse(RemoteClient c, JsonElement msg)
    {
        var m = _monitor();
        if (m == null) return;
        // Coordinates are relative to the monitor the phone saw; one sent just before a monitor switch is dropped.
        if (msg.TryGetProperty("monitor", out var mi) && mi.TryGetInt32(out var idx) && idx != m.Index) return;
        if (!TryNum(msg, "x", out var nx) || !TryNum(msg, "y", out var ny)) return;
        var (px, py) = ToDesktop(m, nx, ny);
        var vs = _sink.VirtualScreen();
        var (ax, ay) = ToAbsolute(vs, px, py);
        var button = Str(msg, "button") switch { "right" => MouseButton.Right, "middle" => MouseButton.Middle, _ => MouseButton.Left };
        var ev = new List<InputEvent> { InputEvent.MoveTo(ax, ay) };
        bool press = false, focus = false;
        lock (_gate)
        {
            switch (Str(msg, "action"))
            {
                case "move":
                    break;
                case "down":
                    if (!_held.Add(button)) return;
                    ev.Add(InputEvent.Mouse(button, true));
                    press = true;
                    break;
                case "up":
                    if (!_held.Remove(button)) return;
                    ev.Add(InputEvent.Mouse(button, false));
                    focus = true;
                    break;
                case "click":
                    // A click while a drag holds the button finishes that drag first.
                    if (_held.Remove(button)) ev.Add(InputEvent.Mouse(button, false));
                    int count = Math.Clamp(Int(msg, "count", 1), 1, 3);
                    for (int i = 0; i < count; i++)
                    {
                        ev.Add(InputEvent.Mouse(button, true));
                        ev.Add(InputEvent.Mouse(button, false));
                    }
                    press = focus = true;
                    break;
                case "wheel":
                    int dy = Math.Clamp(Int(msg, "dy", 0), -MaxWheel, MaxWheel), dx = Math.Clamp(Int(msg, "dx", 0), -MaxWheel, MaxWheel);
                    if (dy != 0) ev.Add(InputEvent.Wheel(dy, false));
                    if (dx != 0) ev.Add(InputEvent.Wheel(dx, true));
                    break;
                default:
                    return;
            }
        }
        if (press && _sink.Blocked(px, py)) Notice(c, ElevatedNotice);
        Inject(c, ev);
        if (focus) CheckFocusLater(c);
    }

    private void Key(RemoteClient c, JsonElement msg)
    {
        int vk = Int(msg, "vk", 0);
        if (!AllowedVk(vk)) return;
        var mods = Mods(msg);
        var ev = new List<InputEvent>();
        foreach (var m in mods) ev.Add(InputEvent.Key(m, true));
        ev.Add(InputEvent.Key((ushort)vk, true));
        ev.Add(InputEvent.Key((ushort)vk, false));
        for (int i = mods.Count - 1; i >= 0; i--) ev.Add(InputEvent.Key(mods[i], false));
        if (_sink.Blocked(null, null)) Notice(c, ElevatedNotice);
        Inject(c, ev);
        // Tab / Enter / Esc / Alt+Tab move the focus: tell the phone whether it is on a text field now.
        if (vk is Vk.Tab or Vk.Return or Vk.Escape || mods.Count > 0) CheckFocusLater(c);
    }

    private void Text(RemoteClient c, JsonElement msg)
    {
        var text = Str(msg, "text");
        if (string.IsNullOrEmpty(text)) return;
        if (text.Length > MaxText) text = text[..MaxText];
        var ev = TextEvents(text);
        if (ev.Count == 0) return;
        if (_sink.Blocked(null, null)) Notice(c, ElevatedNotice);
        Inject(c, ev);
    }

    /// <summary>
    /// Text as Unicode key presses; line breaks become Enter (CR LF = one), tab = Tab, other control characters are
    /// dropped. Surrogate pairs go as two UTF-16 units, as Windows expects.
    /// </summary>
    internal static List<InputEvent> TextEvents(string text)
    {
        var ev = new List<InputEvent>(text.Length * 2);
        for (int i = 0; i < text.Length; i++)
        {
            char ch = text[i];
            if (ch == '\r' || ch == '\n')
            {
                if (ch == '\r' && i + 1 < text.Length && text[i + 1] == '\n') i++;
                ev.Add(InputEvent.Key(Vk.Return, true));
                ev.Add(InputEvent.Key(Vk.Return, false));
            }
            else if (ch == '\t')
            {
                ev.Add(InputEvent.Key(Vk.Tab, true));
                ev.Add(InputEvent.Key(Vk.Tab, false));
            }
            else if (ch < 0x20 || ch == 0x7F) continue;
            else
            {
                ev.Add(InputEvent.Char(ch, true));
                ev.Add(InputEvent.Char(ch, false));
            }
        }
        return ev;
    }

    private void Inject(RemoteClient c, List<InputEvent> ev)
    {
        int sent = _sink.Send(ev);
        if (sent < ev.Count)
        {
            // A partial batch may have left a button down: release whatever is held so nothing stays pressed.
            lock (_gate) ReleaseHeld();
            Notice(c, "PC가 입력을 받지 않음 (잠금·보안 화면 또는 권한)");
        }
    }

    private void Notice(RemoteClient c, string message)
    {
        long now = _clockMs();
        lock (_gate)
        {
            if (now - _lastNotice < 5000) return;
            _lastNotice = now;
        }
        c.Send(JsonSerializer.Serialize(new { type = "notice", message }));
    }

    /// <summary>After a click or a focus-moving key, reads (once, the latest only) whether a text field has the focus.</summary>
    private void CheckFocusLater(RemoteClient c)
    {
        int seq = Interlocked.Increment(ref _focusSeq);
        _ = Task.Run(async () =>
        {
            await Task.Delay(_focusDelay).ConfigureAwait(false);
            if (seq != Volatile.Read(ref _focusSeq) || !ReferenceEquals(Controller, c)) return;
            bool? editable;
            try { editable = _sink.FocusEditable(); }
            catch (Exception ex) when (ex is InvalidOperationException or System.Runtime.InteropServices.COMException or TimeoutException)
            {
                Log.Warn($"screen: focus check failed: {ex.Message}");
                return;
            }
            if (editable is { } e) c.Send(JsonSerializer.Serialize(new { type = "focus", editable = e }));
        });
    }

    /// <summary>0..1 of the monitor → its physical pixel (clamped onto the monitor).</summary>
    internal static (int X, int Y) ToDesktop(MonitorInfo m, double nx, double ny)
    {
        int x = m.Left + (int)Math.Floor(Math.Clamp(nx, 0, 1) * m.Width);
        int y = m.Top + (int)Math.Floor(Math.Clamp(ny, 0, 1) * m.Height);
        return (Math.Min(x, m.Left + m.Width - 1), Math.Min(y, m.Top + m.Height - 1));
    }

    /// <summary>Physical pixel → SendInput MOUSEEVENTF_ABSOLUTE|VIRTUALDESK coordinates (0..65535 across the virtual desktop).</summary>
    internal static (int X, int Y) ToAbsolute((int X, int Y, int Width, int Height) vs, int px, int py)
    {
        static int Norm(int p, int origin, int size) =>
            size <= 1 ? 0 : (int)Math.Clamp(Math.Round((p - origin) * 65535.0 / (size - 1)), 0, 65535);
        return (Norm(px, vs.X, vs.Width), Norm(py, vs.Y, vs.Height));
    }

    /// <summary>Keyboard keys only: no mouse-button VKs, nothing outside 1..254.</summary>
    internal static bool AllowedVk(int vk) => vk is >= 0x08 and <= 0xFE && vk is not (0x01 or 0x02 or 0x04 or 0x05 or 0x06);

    private static List<ushort> Mods(JsonElement msg)
    {
        var list = new List<ushort>();
        if (!msg.TryGetProperty("mods", out var mods) || mods.ValueKind != JsonValueKind.Array) return list;
        foreach (var m in mods.EnumerateArray())
        {
            ushort vk = (m.ValueKind == JsonValueKind.String ? m.GetString() : null) switch
            {
                "ctrl" => Vk.Control,
                "alt" => Vk.Menu,
                "shift" => Vk.Shift,
                "win" => Vk.LWin,
                _ => 0,
            };
            if (vk != 0 && !list.Contains(vk)) list.Add(vk);
        }
        return list;
    }

    private static string? Str(JsonElement o, string name) =>
        o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static bool Bool(JsonElement o, string name) => o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.True;

    private static int Int(JsonElement o, string name, int fallback) =>
        o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetDouble(out var d) && double.IsFinite(d)
            ? (int)Math.Clamp(d, int.MinValue, int.MaxValue) : fallback;

    private static bool TryNum(JsonElement o, string name, out double value)
    {
        value = 0;
        return o.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetDouble(out value) && double.IsFinite(value);
    }

    /// <summary>The virtual-key codes used here.</summary>
    public static class Vk
    {
        public const ushort Tab = 0x09, Return = 0x0D, Shift = 0x10, Control = 0x11, Menu = 0x12, Escape = 0x1B, LWin = 0x5B;
    }
}
