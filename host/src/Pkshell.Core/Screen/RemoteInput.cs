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

    /// <summary>Read-only look at the focused element: does it take text, and where it and its caret are.</summary>
    RemoteFocus Focus();
}

/// <summary>A rectangle on the virtual desktop in physical pixels.</summary>
public readonly record struct PixelRect(int X, int Y, int Width, int Height);

/// <summary><see cref="Editable"/>: takes text (edit box, document, console); null = unknown. Never holds any content.</summary>
public readonly record struct RemoteFocus(bool? Editable, PixelRect? Caret = null, PixelRect? Field = null);

/// <summary>The PC's text clipboard. The real one is WinForms' (Server/RemoteClipboard.cs); tests use a fake.</summary>
public interface IRemoteClipboard
{
    /// <summary>The clipboard's text; "" when it holds none. Error = why it could not be read.</summary>
    (string Text, string? Error) Get();

    /// <summary>Null on success, else why not.</summary>
    string? Set(string text);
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
    /// <summary>Most characters one clipboard transfer carries, either way.</summary>
    public const int MaxClip = 100_000;
    /// <summary>A drag whose phone said it reports in (<c>alive</c>) is let go after this long without a message from it.</summary>
    public const int AliveMs = 3000;
    /// <summary>What this host understands beyond 0.2.188 (sent in the control state; older phones ignore it).</summary>
    private static readonly string[] BaseFeatures = ["mouseMods", "alive", "caret"];
    private const string ElevatedNotice = "관리자 권한 창은 조작할 수 없음 (PocketShell을 관리자 권한으로 실행하면 가능)";

    private readonly IInputSink _sink;
    private readonly Func<MonitorInfo?> _monitor;
    private readonly Func<bool> _locked;
    private readonly Func<string, bool> _deviceActive;
    private readonly Action<RemoteClient, bool>? _changed;
    private readonly TimeSpan _focusDelay;
    private readonly Func<long> _clockMs;
    /// <summary>
    /// Guards the controller, the held buttons, the rate limit and every SendInput batch: a message is checked and
    /// injected under it, so nothing goes in after the controller left (or was replaced).
    /// </summary>
    private readonly object _gate = new();
    private readonly HashSet<MouseButton> _held = new();
    private RemoteClient? _controller;
    private readonly IRemoteClipboard? _clipboard;
    private readonly string[] _features;
    private readonly TimeSpan _watchInterval;
    private readonly IScreenSaver? _saver;
    private readonly Action? _saverGone;
    /// <summary>Under <see cref="_gate"/>: the saver is being closed; until this time input is still meant for it.</summary>
    private bool _saverClosing;
    private long _saverQuietUntil = long.MinValue;
    /// <summary>Pointer moves and the wheel on one budget, clicks / keys / text on another: a flood of moves never costs a click.</summary>
    private readonly Budget _moves, _actions;
    private bool _heldAlive;
    private long _lastMessage;
    private long _lastNotice = long.MinValue / 2;
    private int _focusSeq;

    /// <param name="deviceActive">Whether a controller's device (<see cref="RemoteClient.Who"/>) is still paired; a revoked one loses control.</param>
    /// <param name="changed">Control started (true) or ended (false) for a client: log / notify the PC's user.</param>
    /// <param name="watchInterval">How often the focus is read again while it is on a text field (caret moved, focus gone).</param>
    /// <param name="saver">The PC's screen saver, which a phone that may control can end; <paramref name="saverGone"/> = it did.</param>
    /// <param name="test">A test build's recording sink is behind this: says so to the phone.</param>
    /// <param name="focusDelay">Wait after a click before reading the focused element (the app needs a moment to move focus);
    /// when it is not a text field yet, it is read again after twice as long.</param>
    public RemoteControl(IInputSink sink, Func<MonitorInfo?> monitor, Func<bool> locked, bool allowed,
        Action<RemoteClient, bool>? changed = null, TimeSpan? focusDelay = null, Func<long>? clockMs = null,
        Func<string, bool>? deviceActive = null, IRemoteClipboard? clipboard = null, TimeSpan? watchInterval = null, bool test = false,
        IScreenSaver? saver = null, Action? saverGone = null)
    {
        _sink = sink;
        _monitor = monitor;
        _locked = locked;
        Allowed = allowed;
        _changed = changed;
        _deviceActive = deviceActive ?? (_ => true);
        _focusDelay = focusDelay ?? TimeSpan.FromMilliseconds(150);
        _clockMs = clockMs ?? (() => Environment.TickCount64);
        _clipboard = clipboard;
        _saver = saver;
        _saverGone = saverGone;
        _watchInterval = watchInterval ?? TimeSpan.FromMilliseconds(700);
        _features = [.. BaseFeatures, .. clipboard != null ? ["clipboard"] : Array.Empty<string>(),
            .. saver != null ? ["saver"] : Array.Empty<string>(), .. test ? ["test"] : Array.Empty<string>()];
        _moves = new Budget(_clockMs());
        _actions = new Budget(_clockMs());
    }

    /// <summary>Token bucket of <see cref="RatePerSecond"/>; used under <see cref="_gate"/>.</summary>
    private sealed class Budget(long now)
    {
        private double _tokens = RatePerSecond;
        private long _last = now;

        public void Fill() => _tokens = RatePerSecond;

        public bool Take(int cost, long now)
        {
            _tokens = Math.Min(RatePerSecond, _tokens + (now - _last) * RatePerSecond / 1000.0);
            _last = now;
            if (_tokens < cost) return false;
            _tokens -= cost;
            return true;
        }
    }

    /// <summary>config.json <c>remoteControl</c>: false = the stream stays view only.</summary>
    public bool Allowed { get; }

    public RemoteClient? Controller { get { lock (_gate) return _controller; } }

    /// <summary>The state message for a viewer (sent when it joins and whenever its control changes).</summary>
    /// <param name="code">Why it is not active: busy (another device), disabled (config), ended (PC / revoke / handover).</param>
    public string StateJson(RemoteClient c, string? message = null, string? code = null)
    {
        bool active;
        lock (_gate) active = ReferenceEquals(_controller, c);
        return JsonSerializer.Serialize(new { type = "control", allowed = Allowed, active, message, code, features = _features });
    }

    /// <summary>
    /// Handles one control message from <paramref name="c"/> (types control / mouse / key / text / clip / saver). False when the
    /// type is not a remote-control one (the caller handles keyframe / monitor).
    /// </summary>
    public bool Handle(RemoteClient c, JsonElement msg)
    {
        if (msg.ValueKind != JsonValueKind.Object || !msg.TryGetProperty("type", out var t) || t.ValueKind != JsonValueKind.String) return false;
        var type = t.GetString();
        switch (type)
        {
            case "control":
                if (Bool(msg, "on")) Start(c);
                else Stop(c, null);
                return true;
            case "saver":
                EndSaver(c);
                return true;
            case "mouse":
            case "key":
            case "text":
            case "clip":
                if (!_deviceActive(c.Who))
                {
                    End(c, "기기 등록이 취소됨", "ended");
                    return true;
                }
                if (type == "clip")
                {
                    Clip(c, msg);
                    return true;
                }
                lock (_gate)
                {
                    if (!ReferenceEquals(_controller, c)) return true; // view only: ignored
                    _lastMessage = _clockMs();
                    // A button release always goes through: not rate limited, not dropped for a monitor switch.
                    if (type == "mouse" && Str(msg, "action") == "up")
                    {
                        MouseUp(c, msg);
                        return true;
                    }
                    if (_locked()) return true; // lock screen / secure desktop: never inject
                    if (SaverTakes(c)) return true;
                    switch (type)
                    {
                        case "mouse":
                            var budget = Str(msg, "action") is "move" or "wheel" ? _moves : _actions;
                            if (budget.Take(1, _lastMessage)) Mouse(c, msg);
                            break;
                        case "key": if (_actions.Take(1, _lastMessage)) Key(c, msg); break;
                        default: Text(c, msg); break;
                    }
                }
                return true;
            default:
                return false;
        }
    }

    /// <summary>The viewer left (socket closed): its control ends and held buttons are released.</summary>
    public void Leave(RemoteClient c) => Stop(c, null, reply: false);

    /// <summary>The PC's user ends control (tray 원격 조작 끊기); false when nobody controls.</summary>
    public bool Disconnect()
    {
        var c = Controller;
        return c != null && End(c, "PC에서 원격 조작을 끊음", "ended");
    }

    /// <summary>A device was revoked: if it controls, control ends now.</summary>
    public void EndForDevice(string who)
    {
        var c = Controller;
        if (c != null && c.Who == who) End(c, "기기 등록이 취소됨", "ended");
    }

    /// <summary>
    /// The streamed monitor changes (switch, or a viewer joined with another one): coordinates of a drag no longer
    /// match, so the held buttons are released.
    /// </summary>
    public void MonitorChanged()
    {
        lock (_gate) ReleaseHeld();
    }

    /// <summary>Only the controller may switch monitors while someone controls (anyone when nobody does).</summary>
    public bool MaySwitchMonitor(RemoteClient c)
    {
        lock (_gate) return _controller == null || ReferenceEquals(_controller, c);
    }

    private void Start(RemoteClient c)
    {
        string? refused = null, code = null;
        bool started = false;
        RemoteClient? replaced = null;
        lock (_gate)
        {
            if (!Allowed) (refused, code) = ("PC 설정에서 원격 조작이 꺼져 있음", "disabled");
            else if (_controller != null && !ReferenceEquals(_controller, c) && _controller.Who != c.Who)
                (refused, code) = ("다른 기기가 조작 중", "busy");
            else if (!ReferenceEquals(_controller, c))
            {
                // Same device again (a new connection while the old one is still half open): it takes over.
                replaced = _controller;
                ReleaseHeld();
                _controller = c;
                _moves.Fill();
                _actions.Fill();
                started = replaced == null;
            }
        }
        if (replaced != null)
        {
            Log.Info($"screen: remote control of {c.Who} moved to its new connection");
            replaced.Send(StateJson(replaced, "새 연결로 넘어감", "ended"));
        }
        c.Send(StateJson(c, refused, code));
        if (started)
        {
            Log.Info($"screen: remote control started by {c.Who}");
            _changed?.Invoke(c, true);
        }
        // Opening the screen to control the PC is like touching its mouse.
        lock (_gate) if (ReferenceEquals(_controller, c) && !_locked()) SaverTakes(c);
    }

    /// <summary>The button of a phone that only watches: any paired device, as long as the PC allows control and no other one has it.</summary>
    private void EndSaver(RemoteClient c)
    {
        if (_saver == null || !_deviceActive(c.Who)) return;
        string? refused = null;
        lock (_gate)
        {
            if (!Allowed) refused = "PC 설정에서 원격 조작이 꺼져 있음";
            else if (_controller != null && _controller.Who != c.Who) refused = "다른 기기가 조작 중";
            else if (_locked() || !SaverTakes(c)) return;
        }
        if (refused != null) SaverStays(c, "screensaver", refused);
    }

    /// <summary>
    /// Under <see cref="_gate"/>: true when what the phone sent belongs to the screen saver, as at the PC itself: it ends the saver and
    /// does nothing else, nor does what follows within a moment.
    /// </summary>
    private bool SaverTakes(RemoteClient c)
    {
        if (_saver == null) return false;
        if (_saverClosing || _clockMs() < _saverQuietUntil) return true;
        if (!_saver.Running) return false;
        _saverClosing = true;
        ReleaseHeld();
        Log.Info($"screen saver: to be ended for {c.Who}");
        _ = Task.Run(() =>
        {
            var result = SaverEnd.Failed;
            try { result = _saver.End(); }
            catch (Exception ex) { Log.Error($"screen saver: {ex.GetType().Name} 0x{ex.HResult:X8} {ex.Message}"); } // thread boundary
            finally
            {
                lock (_gate)
                {
                    _saverClosing = false;
                    _saverQuietUntil = _clockMs() + (result is SaverEnd.Ended or SaverEnd.NotRunning ? 400 : 2000);
                }
            }
            if (result == SaverEnd.Secure) SaverStays(c, "locked", null);
            else if (result == SaverEnd.Failed) SaverStays(c, "screensaver", "화면 보호기를 끄지 못함. PC에서 마우스를 움직이면 꺼짐");
            else _saverGone?.Invoke();
        });
        return true;
    }

    /// <summary>The phone shows that it is being ended: back to what it is.</summary>
    private static void SaverStays(RemoteClient c, string state, string? notice)
    {
        c.Send(JsonSerializer.Serialize(new { type = "state", state, message = notice }));
        if (notice != null) c.Send(JsonSerializer.Serialize(new { type = "notice", message = notice }));
    }

    private void Stop(RemoteClient c, string? message, bool reply = true)
    {
        bool stopped = Release(c);
        if (reply) c.Send(StateJson(c, message));
        if (stopped) Ended(c);
    }

    /// <summary>Ends control of <paramref name="c"/> from the PC side and tells it why; false when it did not control.</summary>
    private bool End(RemoteClient c, string message, string code)
    {
        if (!Release(c)) return false;
        c.Send(StateJson(c, message, code));
        Ended(c);
        return true;
    }

    private bool Release(RemoteClient c)
    {
        lock (_gate)
        {
            if (!ReferenceEquals(_controller, c)) return false;
            ReleaseHeld();
            _controller = null;
            return true;
        }
    }

    private void Ended(RemoteClient c)
    {
        Log.Info($"screen: remote control ended for {c.Who}");
        _changed?.Invoke(c, false);
    }

    /// <summary>Under <see cref="_gate"/>: lets go of every button a drag still holds.</summary>
    private void ReleaseHeld()
    {
        if (_held.Count == 0) return;
        var ups = _held.Select(b => InputEvent.Mouse(b, false)).ToList();
        _held.Clear();
        _sink.Send(ups);
    }

    /// <summary>
    /// A phone that dropped off the network leaves its socket half open for a while: a drag it promised to report on
    /// (<c>alive</c>) is let go once it has been silent for <see cref="AliveMs"/>. False when nothing is watched any more.
    /// </summary>
    internal bool CheckAlive()
    {
        lock (_gate)
        {
            if (_held.Count == 0 || !_heldAlive) return false;
            if (_clockMs() - _lastMessage < AliveMs) return true;
            Log.Info("screen: drag released (the phone went silent)");
            ReleaseHeld();
            return false;
        }
    }

    private void WatchAlive() => _ = Task.Run(async () =>
    {
        do await Task.Delay(500).ConfigureAwait(false);
        while (CheckAlive());
    });

    /// <summary>
    /// Clipboard, only when the phone's user asks: <c>set</c> puts text on the PC's clipboard and presses Ctrl+V, <c>get</c>
    /// answers with the PC's text. Runs on the caller's thread, so what the phone sends next stays behind it.
    /// </summary>
    private void Clip(RemoteClient c, JsonElement msg)
    {
        if (_clipboard == null) return;
        bool MayUse() => ReferenceEquals(_controller, c) && !_locked();
        lock (_gate)
        {
            if (!MayUse() || !_actions.Take(10, _clockMs())) return;
        }
        // The clipboard may be slow (another app holds it): never under the gate, which a button release needs.
        switch (Str(msg, "action"))
        {
            case "get":
                var (text, error) = _clipboard.Get();
                bool cut = text.Length > MaxClip;
                lock (_gate) if (!MayUse()) return;
                c.Send(JsonSerializer.Serialize(new { type = "clip", text = Cut(text, MaxClip), truncated = cut, error }));
                break;
            case "set":
                var put = Str(msg, "text");
                if (string.IsNullOrEmpty(put)) return;
                lock (_gate) if (!MayUse() || SaverTakes(c)) return;
                if (put.Length > MaxClip || _clipboard.Set(put) is not null)
                {
                    c.Send(JsonSerializer.Serialize(new { type = "notice", message = put.Length > MaxClip ? "글이 너무 길어 붙여넣지 않음" : "PC 클립보드가 사용 중이라 붙여넣지 못함" }));
                    return;
                }
                lock (_gate)
                {
                    if (!MayUse()) return;
                    if (_sink.Blocked(null, null)) Notice(c, ElevatedNotice);
                    Inject(c, Around([Vk.Control], [InputEvent.Key(0x56, true), InputEvent.Key(0x56, false)]));
                }
                break;
        }
    }

    /// <summary><paramref name="inner"/> with the modifiers pressed before and released after it.</summary>
    private static List<InputEvent> Around(List<ushort> mods, IEnumerable<InputEvent> inner)
    {
        var ev = mods.Select(m => InputEvent.Key(m, true)).ToList();
        ev.AddRange(inner);
        for (int i = mods.Count - 1; i >= 0; i--) ev.Add(InputEvent.Key(mods[i], false));
        return ev;
    }

    private static MouseButton ButtonOf(JsonElement msg) =>
        Str(msg, "button") switch { "right" => MouseButton.Right, "middle" => MouseButton.Middle, _ => MouseButton.Left };

    /// <summary>Under <see cref="_gate"/>. Moves first when the coordinates are usable, releases in any case.</summary>
    private void MouseUp(RemoteClient c, JsonElement msg)
    {
        var button = ButtonOf(msg);
        if (!_held.Remove(button)) return;
        var ev = new List<InputEvent>();
        if (Point(msg) is { } p) ev.Add(InputEvent.MoveTo(p.Ax, p.Ay));
        ev.Add(InputEvent.Mouse(button, false));
        Inject(c, ev);
        CheckFocusLater(c);
    }

    /// <summary>The message's point on the streamed monitor (physical and SendInput coordinates); null when unusable.</summary>
    private (int Px, int Py, int Ax, int Ay)? Point(JsonElement msg)
    {
        var m = _monitor();
        if (m == null) return null;
        // Coordinates are relative to the monitor the phone saw; one sent just before a monitor switch is dropped.
        if (msg.TryGetProperty("monitor", out var mi) && mi.TryGetInt32(out var idx) && idx != m.Index) return null;
        if (!TryNum(msg, "x", out var nx) || !TryNum(msg, "y", out var ny)) return null;
        var (px, py) = ToDesktop(m, nx, ny);
        var (ax, ay) = ToAbsolute(_sink.VirtualScreen(), px, py);
        return (px, py, ax, ay);
    }

    /// <summary>Under <see cref="_gate"/>.</summary>
    private void Mouse(RemoteClient c, JsonElement msg)
    {
        if (Point(msg) is not { } p) return;
        var button = ButtonOf(msg);
        var ev = new List<InputEvent>();
        var mods = new List<ushort>(); // Ctrl+click, Shift+click, Ctrl+wheel; not for a drag (nothing held over messages)
        bool press = false, focus = false;
        switch (Str(msg, "action"))
        {
            case "move":
                break;
            case "down":
                if (!_held.Add(button)) return;
                ev.Add(InputEvent.Mouse(button, true));
                press = true;
                _heldAlive = Bool(msg, "alive");
                if (_heldAlive) WatchAlive();
                break;
            case "click":
                // A click while a drag holds the button finishes that drag first.
                if (_held.Remove(button)) ev.Add(InputEvent.Mouse(button, false));
                mods = Mods(msg);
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
                mods = Mods(msg);
                break;
            default:
                return;
        }
        if (press && _sink.Blocked(p.Px, p.Py)) Notice(c, ElevatedNotice);
        ev = Around(mods, ev);
        ev.Insert(0, InputEvent.MoveTo(p.Ax, p.Ay));
        Inject(c, ev);
        if (focus) CheckFocusLater(c);
    }

    /// <summary>Under <see cref="_gate"/>.</summary>
    private void Key(RemoteClient c, JsonElement msg)
    {
        int vk = Int(msg, "vk", 0);
        if (!AllowedVk(vk)) return;
        var mods = Mods(msg);
        var ev = Around(mods, [InputEvent.Key((ushort)vk, true), InputEvent.Key((ushort)vk, false)]);
        if (_sink.Blocked(null, null)) Notice(c, ElevatedNotice);
        Inject(c, ev);
        // Tab / Enter / Esc / Alt+Tab move the focus: tell the phone whether it is on a text field now.
        if (vk is Vk.Tab or Vk.Return or Vk.Escape || mods.Count > 0) CheckFocusLater(c);
    }

    /// <summary>Under <see cref="_gate"/>. Costs one rate-limit token per started 50 characters.</summary>
    private void Text(RemoteClient c, JsonElement msg)
    {
        var text = Str(msg, "text");
        if (string.IsNullOrEmpty(text)) return;
        text = Cut(text, MaxText);
        if (!_actions.Take(1 + (text.Length - 1) / 50, _clockMs())) return;
        var ev = TextEvents(text);
        if (ev.Count == 0) return;
        if (_sink.Blocked(null, null)) Notice(c, ElevatedNotice);
        Inject(c, ev);
    }

    /// <summary>At most <paramref name="max"/> UTF-16 units, never splitting a surrogate pair.</summary>
    internal static string Cut(string text, int max)
    {
        if (text.Length <= max) return text;
        return char.IsHighSurrogate(text[max - 1]) ? text[..(max - 1)] : text[..max];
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

    /// <summary>Under <see cref="_gate"/>.</summary>
    private void Inject(RemoteClient c, List<InputEvent> ev)
    {
        int sent = _sink.Send(ev);
        if (sent >= ev.Count) return;
        // A partial batch may have left keys (modifiers) or buttons down: release them so nothing stays pressed.
        var ups = Unreleased(ev, Math.Max(0, sent));
        _held.Clear();
        if (ups.Count > 0) _sink.Send(ups);
        Notice(c, "PC가 입력을 받지 않음 (잠금·보안 화면 또는 권한)");
    }

    /// <summary>Releases for what the first <paramref name="sent"/> events pressed and did not release, plus held buttons.</summary>
    private List<InputEvent> Unreleased(List<InputEvent> ev, int sent)
    {
        var keys = new List<ushort>();
        var buttons = new HashSet<MouseButton>(_held);
        foreach (var e in ev.Take(sent))
        {
            if (e.Kind == InputKind.Key)
            {
                if (e.Down) { if (!keys.Contains(e.Vk)) keys.Add(e.Vk); }
                else keys.Remove(e.Vk);
            }
            else if (e.Kind == InputKind.Button)
            {
                if (e.Down) buttons.Add(e.Button);
                else buttons.Remove(e.Button);
            }
        }
        var ups = new List<InputEvent>();
        for (int i = keys.Count - 1; i >= 0; i--) ups.Add(InputEvent.Key(keys[i], false));
        foreach (var b in buttons) ups.Add(InputEvent.Mouse(b, false));
        return ups;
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

    /// <summary>
    /// After a click or a focus-moving key (the latest only), reads whether a text field has the focus and tells the
    /// phone (<c>focus</c>). While it has, it is read again now and then: <c>caret</c> when the caret moved (the phone
    /// keeps it visible above its keyboard), <c>focus</c> false once the focus left without a click from the phone.
    /// </summary>
    private void CheckFocusLater(RemoteClient c)
    {
        int seq = Interlocked.Increment(ref _focusSeq);
        bool Current() => seq == Volatile.Read(ref _focusSeq) && ReferenceEquals(Controller, c);
        _ = Task.Run(async () =>
        {
            // The app may take a moment to move the focus after the click: not a text field yet = read again once later.
            RemoteFocus f = default;
            foreach (var wait in new[] { _focusDelay, _focusDelay * 2 })
            {
                await Task.Delay(wait).ConfigureAwait(false);
                if (!Current() || ReadFocus() is not { } read) return;
                f = read;
                if (f.Editable == true) break;
            }
            if (f.Editable is not { } e || !Current()) return;
            var (caret, field) = (Relative(f.Caret), Relative(f.Field));
            c.Send(JsonSerializer.Serialize(new { type = "focus", editable = e, caret, field }));
            int away = 0; // a menu or a popup may take the focus for a moment: two reads in a row count
            while (e && away < 2)
            {
                await Task.Delay(_watchInterval).ConfigureAwait(false);
                if (!Current() || ReadFocus() is not { } now) return;
                if (now.Editable is not { } still) continue;
                away = still ? 0 : away + 1;
                if (!still || Relative(now.Caret) is not { } moved || caret != null && moved.AsSpan().SequenceEqual(caret)) continue;
                caret = moved;
                c.Send(JsonSerializer.Serialize(new { type = "caret", caret, field = Relative(now.Field) }));
            }
            if (e && Current()) c.Send(JsonSerializer.Serialize(new { type = "focus", editable = false }));
        });
    }

    /// <summary>Null when the read failed. Fire-and-forget task boundary: an unobserved exception would only vanish, so log whatever it is.</summary>
    private RemoteFocus? ReadFocus()
    {
        try { return _sink.Focus(); }
        catch (Exception ex)
        {
            Log.Warn($"screen: focus check failed ({ex.GetType().Name}): {ex.Message}");
            return null;
        }
    }

    /// <summary>x, y, width, height in 0..1 of the streamed monitor; null when it is not (mostly) on it.</summary>
    private double[]? Relative(PixelRect? rect)
    {
        if (rect is not { } r || _monitor() is not { Width: > 0, Height: > 0 } m) return null;
        double cx = r.X + r.Width / 2.0, cy = r.Y + r.Height / 2.0;
        if (cx < m.Left || cx >= m.Left + m.Width || cy < m.Top || cy >= m.Top + m.Height) return null;
        return [Math.Round((double)(r.X - m.Left) / m.Width, 4), Math.Round((double)(r.Y - m.Top) / m.Height, 4),
            Math.Round((double)r.Width / m.Width, 4), Math.Round((double)r.Height / m.Height, 4)];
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
        // Windows maps an absolute coordinate back to pixel floor(a * size / 65536): the smallest a that lands on
        // pixel p is ceil(p * 65536 / size).
        static int Norm(int p, int origin, int size) =>
            size <= 0 ? 0 : (int)Math.Clamp(((long)(p - origin) * 65536 + size - 1) / size, 0, 65535);
        return (Norm(px, vs.X, vs.Width), Norm(py, vs.Y, vs.Height));
    }

    /// <summary>Keyboard keys only: no mouse-button VKs, nothing outside 0x08..0xFE, no VK_SLEEP (puts the PC to sleep), no VK_PACKET (text has its own message).</summary>
    internal static bool AllowedVk(int vk) => vk is >= 0x08 and <= 0xFE and not 0x5F and not 0xE7;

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
