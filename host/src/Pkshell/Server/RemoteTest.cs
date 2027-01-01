#if REMOTE_TEST
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using Pkshell.Core.Screen;
using Pkshell.Core.Util;
using Vk = Pkshell.Core.Screen.RemoteControl.Vk;

namespace Pkshell.Server;

/// <summary>
/// Test builds only (<c>-p:RemoteTest=true</c>, Debug): a pretend desktop with two monitors that answers the phone's
/// input, so remote control can be tried end to end while nothing reaches this PC's real screen, mouse, keyboard or
/// clipboard. Every event is appended to remote-test.log in the (test) data folder.
/// </summary>
internal sealed class RemoteTest : IInputSink, IRemoteClipboard, ISyntheticDesktop
{
    private sealed class Box(int monitor, Rectangle r, string name, bool field)
    {
        public readonly int Monitor = monitor;
        public Rectangle R = r;
        public readonly string Name = name;
        public readonly bool Field = field;
        public string Text = "";
    }

    /// <summary>Started by two boxes on the pretend desktop: one that can be ended, one that asks for the password (gone after 8 s).</summary>
    public sealed class Saver : IScreenSaver
    {
        public static volatile bool On;
        public static long SecureUntil;
        public bool Secure => Environment.TickCount64 < SecureUntil;
        public bool Running => On || Secure;
        public SaverEnd End()
        {
            if (Secure) return SaverEnd.Secure;
            if (!On) return SaverEnd.NotRunning;
            Thread.Sleep(700);
            On = false;
            Log.Info("screen saver: (test) ended");
            return SaverEnd.Ended;
        }
    }

    private readonly object _gate = new();
    private readonly string _log;
    private readonly List<Box> _boxes =
    [
        new(0, new(300, 190, 1500, 54), "주소", true),
        new(0, new(300, 300, 1100, 520), "메모", true),
        new(0, new(300, 1240, 1100, 60), "아래쪽 입력칸", true),
        new(0, new(300, 1330, 220, 64), "확인", false),
        new(0, new(560, 1330, 300, 64), "보안 화면 (6초)", false),
        new(0, new(900, 1330, 240, 64), "화면 보호기", false),
        new(0, new(1180, 1330, 260, 64), "보호기 (암호)", false),
        new(0, new(300, 860, 200, 150), "끌기", false),
        new(1, new(-1800, 400, 900, 60), "왼쪽 모니터 입력", true),
        new(1, new(-1800, 520, 20, 20), "작은 단추", false),
    ];
    private readonly HashSet<ushort> _down = new();
    private Box? _focus, _drag;
    private Point _menu = Point.Empty;
    private (int X, int Y) _pointer = (1280, 720);
    private int _scroll, _scrollX, _clicks;
    private string _last = "(없음)", _clip = "PC 클립보드에 있던 글";
    private long _version = 1, _lastUpAt, _secureUntil;

    public static RemoteTest Start(string home, int port)
    {
        if (port == PkshellConfig.DefaultPort || string.IsNullOrWhiteSpace(EnvVars.Get("HOME")) && !Environment.GetCommandLineArgs().Contains("--home"))
            throw new InvalidOperationException("a remote test build runs only with its own --home and another port");
        var t = new RemoteTest(home);
        SyntheticDesktop.Current = t;
        Log.Warn("REMOTE TEST BUILD: recording input sink, fake clipboard, synthetic screen; nothing reaches this PC");
        return t;
    }

    private RemoteTest(string home) => _log = Path.Combine(home, "remote-test.log");

    private void Record(string line) =>
        File.AppendAllText(_log, $"{DateTime.Now:HH:mm:ss.fff} {line}\n");

    // ---- IInputSink
    public (int X, int Y, int Width, int Height) VirtualScreen() => (-1920, 0, 4480, 1440);
    public bool Blocked(int? x, int? y) => false;

    public int Send(IReadOnlyList<InputEvent> events)
    {
        lock (_gate)
        {
            foreach (var e in events) Apply(e);
            _version++;
            Monitor.PulseAll(_gate);
            Record(string.Join(" | ", events.Select(Describe)));
            return events.Count;
        }
    }

    private static string Describe(InputEvent e) => e.Kind switch
    {
        InputKind.Move => $"move {Px(e.X, -1920, 4480)},{Px(e.Y, 0, 1440)}",
        InputKind.Button => $"{e.Button}{(e.Down ? "+" : "-")}",
        InputKind.Wheel => $"{(e.Horizontal ? "hwheel" : "wheel")} {e.Data}",
        InputKind.Key => $"vk{e.Vk:X2}{(e.Down ? "+" : "-")}",
        _ => e.Down ? $"char {(int)e.Ch:X4}" : "-",
    };

    private static int Px(int a, int origin, int size) => origin + (int)((long)a * size / 65536);

    private void Apply(InputEvent e)
    {
        switch (e.Kind)
        {
            case InputKind.Move:
                var to = (Px(e.X, -1920, 4480), Px(e.Y, 0, 1440));
                _drag?.R.Offset(to.Item1 - _pointer.X, to.Item2 - _pointer.Y);
                _pointer = to;
                break;
            case InputKind.Button:
                var hit = _boxes.LastOrDefault(b => b.R.Contains(_pointer.X, _pointer.Y));
                if (e.Down)
                {
                    _menu = e.Button == MouseButton.Right ? new Point(_pointer.X, _pointer.Y) : Point.Empty;
                    if (e.Button == MouseButton.Left) _focus = hit is { Field: true } ? hit : null;
                    if (hit?.Name == "끌기" && e.Button == MouseButton.Left) _drag = hit;
                    _last = $"{e.Button} 누름 {hit?.Name}{(_down.Count > 0 ? " + 수정 키" : "")}";
                }
                else
                {
                    _drag = null;
                    _clicks = Environment.TickCount64 - _lastUpAt < 500 ? _clicks + 1 : 1;
                    _lastUpAt = Environment.TickCount64;
                    _last = $"{e.Button} 클릭 {_clicks}번 {hit?.Name}";
                    if (hit?.Name == "화면 보호기") Saver.On = true;
                    if (hit?.Name.StartsWith("보호기", StringComparison.Ordinal) == true) Saver.SecureUntil = Environment.TickCount64 + 8000;
                    if (hit?.Name.StartsWith("보안", StringComparison.Ordinal) == true) _secureUntil = Environment.TickCount64 + 6000;
                }
                break;
            case InputKind.Wheel:
                if (e.Horizontal) _scrollX += e.Data; else _scroll -= e.Data;
                _last = $"휠 {e.Data}{(e.Horizontal ? " 가로" : "")}";
                break;
            case InputKind.Key:
                if (!e.Down) { _down.Remove(e.Vk); break; }
                if (e.Vk is Vk.Control or Vk.Menu or Vk.Shift or Vk.LWin) { _down.Add(e.Vk); break; }
                _last = $"키 {string.Join("+", _down.Select(k => k switch { Vk.Control => "Ctrl", Vk.Menu => "Alt", Vk.Shift => "Shift", _ => "Win" }).Append(e.Vk.ToString("X2")))}";
                if (_focus == null) break;
                if (_down.Contains(Vk.Control)) { if (e.Vk == 0x56) _focus.Text += _clip; else if (e.Vk == 0x43) _clip = _focus.Text; }
                else if (e.Vk == 0x08 && _focus.Text.Length > 0) _focus.Text = _focus.Text[..^(char.IsLowSurrogate(_focus.Text[^1]) ? 2 : 1)];
                else if (e.Vk == Vk.Return) _focus.Text += "\n";
                break;
            case InputKind.Unicode:
                if (e.Down && _focus != null) _focus.Text += e.Ch;
                break;
        }
    }

    public RemoteFocus Focus()
    {
        lock (_gate)
        {
            if (_focus is not { } f) return new RemoteFocus(false);
            var (x, y) = CaretAt(f);
            return new RemoteFocus(true, new PixelRect(x, y, 2, 34), new PixelRect(f.R.X, f.R.Y, f.R.Width, f.R.Height));
        }
    }

    private static (int X, int Y) CaretAt(Box f)
    {
        var lines = f.Text.Split('\n');
        return (Math.Min(f.R.Right - 10, f.R.X + 12 + lines[^1].Sum(c => c < 0x1100 ? 16 : 30)), f.R.Y + 10 + 42 * (lines.Length - 1));
    }

    // ---- Moving pictures for measurements: clipboard text "scene:scroll" (a page of text, 1200 px/s), "scene:burst" (1 s of
    // that, then 2 s still), "scene:video" (everything changes), "scene:still" (back to the desktop).
    private const int PageHeight = 7200;
    private string _scene = "still";
    private long _sceneStart;
    private uint[]? _page;

    private int SceneTick()
    {
        if (_scene == "still") return 0;
        long ms = (long)System.Diagnostics.Stopwatch.GetElapsedTime(_sceneStart).TotalMilliseconds;
        if (_scene == "burst") ms = ms / 3000 * 1000 + Math.Min(ms % 3000, 1000);
        return (int)(ms * 60 / 1000);
    }

    private void StartScene(string name)
    {
        lock (_gate)
        {
            if (name is not "still" && _page == null)
            {
                _page = new uint[2560 * PageHeight];
                var pin = GCHandle.Alloc(_page, GCHandleType.Pinned);
                try
                {
                    using var bmp = new Bitmap(2560, PageHeight, 2560 * 4, System.Drawing.Imaging.PixelFormat.Format32bppRgb, pin.AddrOfPinnedObject());
                    using var g = Graphics.FromImage(bmp);
                    g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.ClearTypeGridFit;
                    g.Clear(Color.White);
                    using var font = new Font("Malgun Gothic", 20, GraphicsUnit.Pixel);
                    var rnd = new Random(7);
                    for (int y = 0; y < PageHeight; y += 30)
                        for (int x = 40; x < 2400; x += 420)
                            g.DrawString($"{y / 30 + 1:000} {(char)('가' + rnd.Next(11000))}{(char)('가' + rnd.Next(11000))} line {rnd.Next(100000)} value {rnd.Next(1000)}", font, Brushes.Black, x, y);
                }
                finally { pin.Free(); }
            }
            _scene = name;
            _sceneStart = System.Diagnostics.Stopwatch.GetTimestamp();
            _version++;
            Monitor.PulseAll(_gate);
        }
    }

    private void RenderScene(uint[] pixels)
    {
        int w = 2560, h = 1440, t = SceneTick();
        if (_scene == "video")
        {
            System.Threading.Tasks.Parallel.For(0, h, y =>
            {
                int src = (y * 3 + t * 9) % PageHeight * w;
                for (int x = 0; x < w; x++)
                {
                    uint wave = (uint)(128 + 90 * MathF.Sin((x + t * 11) * 0.008f) * MathF.Cos((y - t * 7) * 0.011f));
                    pixels[y * w + x] = wave << 16 | (wave + (uint)(x >> 5)) % 256 << 8 | (uint)((y + t * 5) >> 3) & 255 | (_page![src + x] & 0x00303030);
                }
            });
            return;
        }
        int off = t * 20 % PageHeight, first = Math.Min(h, PageHeight - off);
        Array.Copy(_page!, off * w, pixels, 0, first * w);
        if (first < h) Array.Copy(_page!, 0, pixels, first * w, (h - first) * w);
    }

    // ---- IRemoteClipboard
    public (string Text, string? Error) Get() { lock (_gate) { Record("clipboard read"); return (_clip, null); } }
    public string? Set(string text) { if (text.StartsWith("scene:", StringComparison.Ordinal)) { StartScene(text[6..]); return null; } lock (_gate) { _clip = text; Record($"clipboard set ({text.Length})"); return null; } }

    // ---- ISyntheticDesktop
    public IReadOnlyList<MonitorInfo> Monitors { get; } =
        [new(0, "TEST1", 0, 0, 2560, 1440, true, 1), new(1, "TEST2", -1920, 200, 1920, 1080, false, 1)];
    public long Version { get { lock (_gate) return _version + ((long)SceneTick() << 20); } }
    public bool WaitForChange(long seen, int timeoutMs)
    {
        if (_scene == "still")
            lock (_gate) return Version != seen || timeoutMs > 0 && Monitor.Wait(_gate, timeoutMs) && Version != seen;
        long end = Environment.TickCount64 + timeoutMs;
        while (Version == seen)
        {
            if (Environment.TickCount64 >= end) return false;
            Thread.Sleep(1);
        }
        return true;
    }
    public bool Secure => Environment.TickCount64 < _secureUntil || Saver.On || Environment.TickCount64 < Saver.SecureUntil;
    public (int X, int Y) Pointer { get { lock (_gate) return _pointer; } }
    public string PointerShape { get { lock (_gate) return _boxes.LastOrDefault(b => b.R.Contains(_pointer.X, _pointer.Y)) is not { } b ? "" : b.Field ? "text" : b.Name == "끌기" ? "nwse" : "hand"; } }

    public void Render(int monitor, uint[] pixels)
    {
        if (_scene != "still" && monitor == 0) { RenderScene(pixels); return; }
        var m = Monitors[monitor];
        var pin = GCHandle.Alloc(pixels, GCHandleType.Pinned);
        try
        {
            using var bmp = new Bitmap(m.Width, m.Height, m.Width * 4, System.Drawing.Imaging.PixelFormat.Format32bppRgb, pin.AddrOfPinnedObject());
            using var g = Graphics.FromImage(bmp);
            g.TextRenderingHint = System.Drawing.Text.TextRenderingHint.ClearTypeGridFit;
            g.TranslateTransform(-m.Left, -m.Top);
            lock (_gate) Paint(g, m);
        }
        finally { pin.Free(); }
    }

    private void Paint(Graphics g, MonitorInfo m)
    {
        using var font = new Font("Malgun Gothic", 22, GraphicsUnit.Pixel);
        using var small = new Font("Malgun Gothic", 18, GraphicsUnit.Pixel);
        g.Clear(monitorColor(m.Index));
        g.FillRectangle(Brushes.White, m.Left + 60, m.Top + 90, m.Width - 120, m.Height - 190);
        g.FillRectangle(Brushes.SteelBlue, m.Left + 60, m.Top + 90, m.Width - 120, 56);
        g.DrawString($"시험용 바탕 화면 - 모니터 {m.Index + 1}   마지막 입력: {_last}", font, Brushes.White, m.Left + 80, m.Top + 102);
        g.FillRectangle(Brushes.Black, m.Left, m.Top + m.Height - 56, m.Width, 56);
        g.DrawString("시작", font, Brushes.White, m.Left + 24, m.Top + m.Height - 44);
        foreach (var b in _boxes.Where(b => b.Monitor == m.Index))
        {
            if (b.Field)
            {
                using var pen = new Pen(b == _focus ? Color.DodgerBlue : Color.Gray, b == _focus ? 4 : 1);
                g.DrawRectangle(pen, b.R);
                g.DrawString(b.Text.Length == 0 && b != _focus ? b.Name : b.Text, font, b.Text.Length == 0 ? Brushes.Gray : Brushes.Black, b.R.X + 8, b.R.Y + 10);
                if (b == _focus)
                {
                    var (x, y) = CaretAt(b);
                    g.FillRectangle(Brushes.Black, x, y, 2, 34);
                }
            }
            else
            {
                g.FillRectangle(Brushes.Gainsboro, b.R);
                g.DrawRectangle(Pens.Gray, b.R);
                g.DrawString(b.Name, small, Brushes.Black, b.R.X + 12, b.R.Y + 18);
            }
        }
        if (m.Index == 0)
        {
            var list = new Rectangle(1480, 300, 940, 1000);
            g.DrawRectangle(Pens.Gray, list);
            var clip = g.Save();
            g.SetClip(list);
            int offset = _scroll / 2, first = Math.Max(0, offset / 46);
            for (int i = first; i < first + 24; i++)
                g.DrawString($"목록 {i + 1}   파일 이름 예시 {i * 37 % 101}.txt", font, Brushes.Black, list.X + 20 - _scrollX / 2, list.Y + 10 + i * 46 - offset);
            g.Restore(clip);
        }
        if (_menu != Point.Empty)
        {
            g.FillRectangle(Brushes.WhiteSmoke, _menu.X, _menu.Y, 260, 150);
            g.DrawRectangle(Pens.Gray, _menu.X, _menu.Y, 260, 150);
            for (int i = 0; i < 3; i++) g.DrawString(new[] { "열기", "복사", "속성" }[i], font, Brushes.Black, _menu.X + 20, _menu.Y + 12 + i * 44);
        }

        static Color monitorColor(int i) => i == 0 ? Color.FromArgb(38, 70, 83) : Color.FromArgb(84, 60, 82);
    }
}
#endif
