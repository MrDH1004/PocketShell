using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.Json;
using Pkshell.Core.Util;
using SharpGen.Runtime;
using Vortice.MediaFoundation;

namespace Pkshell.Core.Screen;

/// <summary>What a viewer asks for; the stream follows the most recent viewer's choice.</summary>
public sealed record ScreenOptions(int Monitor = 0, int MaxSize = ScreenProtocol.DefaultMaxSize, int Fps = ScreenProtocol.DefaultFps,
    int Bitrate = ScreenProtocol.DefaultBitrate, bool AllowHardware = true, bool Adaptive = false)
{
    public ScreenOptions Clamped() => this with
    {
        Monitor = Math.Clamp(Monitor, 0, 15),
        MaxSize = Math.Clamp(MaxSize, ScreenProtocol.MinMaxSize, ScreenProtocol.MaxMaxSize),
        Fps = Math.Clamp(Fps, 5, Adaptive ? 60 : 30),
        Bitrate = Math.Clamp(Bitrate, 500_000, Adaptive ? 20_000_000 : 8_000_000),
    };
}

public sealed class ScreenViewer(ScreenOptions options, StreamPacer? pacer = null)
{
    public ScreenOptions Options { get; } = options;
    /// <summary>A paced viewer's queue is kept short by not encoding; dropping a frame there would cost it a key frame.</summary>
    public ScreenFrameQueue Queue { get; } = new(pacer == null ? 3 : 60);
    /// <summary>Set when the phone acknowledges frames (<see cref="ScreenOptions.Adaptive"/>).</summary>
    public StreamPacer? Pacer { get; } = pacer;
}

/// <summary>
/// The PC screen stream, shared by every viewer. Nothing is created until the first viewer joins: then one worker
/// thread captures (DXGI desktop duplication), converts (D3D11 video processor) and encodes (Media Foundation H.264)
/// and hands each access unit to every viewer's bounded queue. When the last viewer leaves the worker releases all
/// of it (devices, encoder, Media Foundation) and ends. A viewer that joins gets a key frame right away.
/// Lock screen / UAC prompt (secure desktop): the duplication is recreated (backing off to every 2 s) until it works again,
/// meanwhile viewers get a <c>state</c> message (<c>locked</c>, <c>screensaver</c> or <c>paused</c>).
/// </summary>
public sealed class ScreenStreamer : IDisposable
{
    private readonly Func<bool> _isSessionLocked;
    /// <summary>It runs on its own desktop, which cannot be duplicated.</summary>
    private readonly IScreenSaver? _saver;
    private readonly object _gate = new();
    private readonly List<ScreenViewer> _viewers = new();
    private readonly AutoResetEvent _wake = new(false);
    private Thread? _worker;
    /// <summary>The newest worker thread (possibly still releasing everything); the next one waits for it.</summary>
    private Thread? _lastWorker;
    private ScreenOptions _options = new();
    private int _keyRequested;
    private string? _hello;
    private string? _state;
    private bool _disposed;
    /// <summary>When the last pipeline (and its encoder) was released, for <see cref="EncoderGapMs"/>; any worker thread.</summary>
    private long _pipelineEnded = long.MinValue / 2;
    private const int EncoderGapMs = 300;
    /// <summary>Failures in a row (worker thread only); cleared once a pipeline delivers a frame.</summary>
    private int _failures, _unavailable;

    public ScreenStreamer(Func<bool> isSessionLocked, IScreenSaver? saver = null) => (_isSessionLocked, _saver) = (isSessionLocked, saver);

    /// <summary>The desktop may be back (the screen saver ended): try again now instead of after the pause.</summary>
    public void Retry()
    {
        _unavailable = 0; // the desktop may take a moment more: short pauses again
        Wake();
    }

    /// <summary>"hw: name" / "sw: name" of the encoder in use (or last used); null before the first start.</summary>
    public string? Encoder { get; private set; }

    /// <summary>Frames encoded since this streamer was created (all runs).</summary>
    public long FramesEncoded => Interlocked.Read(ref _frames);
    private long _frames;

    public bool Running { get { lock (_gate) return _worker != null; } }

    public int ViewerCount { get { lock (_gate) return _viewers.Count; } }

    /// <summary>The monitor being streamed (physical pixels); null while nothing streams. Remote input maps onto it.</summary>
    public MonitorInfo? CurrentMonitor { get { lock (_gate) return _monitor; } }
    private MonitorInfo? _monitor;

    /// <summary>The streamed monitor became another one (worker thread): remote input releases a drag in progress.</summary>
    public event Action? MonitorChanged;

    /// <summary>Switches every viewer to another monitor (the stream follows the latest choice, like a new viewer's).</summary>
    public void SetMonitor(int monitor)
    {
        lock (_gate)
        {
            if (_disposed) return;
            _options = (_options with { Monitor = monitor }).Clamped();
        }
        Interlocked.Exchange(ref _keyRequested, 1);
        Wake();
    }

    public ScreenViewer Join(ScreenOptions options)
    {
        options = options.Clamped();
        var v = new ScreenViewer(options, options.Adaptive ? new StreamPacer(options.Bitrate, NowMs) : null);
        lock (_gate)
        {
            ObjectDisposedException.ThrowIf(_disposed, this);
            _options = options;
            if (_hello != null) v.Queue.Offer(ScreenPacket.Control(_hello));
            if (_state != null) v.Queue.Offer(ScreenPacket.Control(_state));
            _viewers.Add(v);
            Interlocked.Exchange(ref _keyRequested, 1);
            if (_worker == null)
            {
                var previous = _lastWorker;
                _worker = new Thread(() => Run(previous)) { IsBackground = true, Name = "screen-stream" };
                _lastWorker = _worker;
                _worker.Start();
            }
        }
        Wake();
        return v;
    }

    public void Leave(ScreenViewer v)
    {
        lock (_gate)
        {
            bool newest = _viewers.Count > 0 && ReferenceEquals(_viewers[^1], v);
            _viewers.Remove(v);
            // The one that stays gets its own stream back, on the monitor shown now.
            if (newest && _viewers.Count > 0) _options = _viewers[^1].Options with { Monitor = _options.Monitor };
        }
        Wake();
    }

    public void RequestKeyFrame()
    {
        Interlocked.Exchange(ref _keyRequested, 1);
        Wake();
    }

    private void Wake()
    {
        try { _wake.Set(); }
        catch (ObjectDisposedException) { /* after Dispose: the worker is gone */ }
    }

    /// <summary>True when the worker should end (no viewer left); also hands it the options to use.</summary>
    private bool ShouldEnd(out ScreenOptions options)
    {
        lock (_gate)
        {
            options = _options;
            if (_viewers.Count > 0 && !_disposed) return false;
            _worker = null;
            _hello = null;
            _state = null;
            _monitor = null;
            return true;
        }
    }

    /// <summary>The clock of every <see cref="StreamPacer"/>.</summary>
    public static double NowMs => Stopwatch.GetTimestamp() * 1000.0 / Stopwatch.Frequency;

    /// <summary>The stream is fitted to the newest viewer (its options are the ones in use); null = fixed rate.</summary>
    private StreamPacer? Pacer { get { lock (_gate) return _viewers.Count > 0 ? _viewers[^1].Pacer : null; } }

    private bool OptionsChanged(ScreenOptions current)
    {
        lock (_gate) return _viewers.Count == 0 || _disposed || _options != current;
    }

    [DllImport("ole32.dll")]
    private static extern int CoInitializeEx(IntPtr reserved, uint coInit);

    [DllImport("ole32.dll")]
    private static extern void CoUninitialize();

    [DllImport("user32.dll")]
    private static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);

    private const uint EsSystemRequired = 0x00000001, EsDisplayRequired = 0x00000002, EsContinuous = 0x80000000;

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint flags);

    [DllImport("winmm.dll")]
    private static extern uint timeBeginPeriod(uint ms);

    [DllImport("winmm.dll")]
    private static extern uint timeEndPeriod(uint ms);

    private void Run(Thread? previous)
    {
        // A worker that is still releasing everything from the last viewer finishes first.
        previous?.Join();
        int coHr = CoInitializeEx(IntPtr.Zero, 0); // COINIT_MULTITHREADED
        // Physical pixels for the GDI fallback, matching the duplication's desktop coordinates.
        SetThreadDpiAwarenessContext(new IntPtr(-4)); // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2
        bool mfStarted = false;
        // Waits otherwise last up to a 15.6 ms timer tick, and every picture goes out that much later. Only while someone watches.
        bool fineTimer = timeBeginPeriod(1) == 0;
        // Someone watches: display and PC stay on for the whole time, also while there is no picture and between pipelines.
        // (Microsoft does not promise that this holds back the screen saver too; RemoteControl can end one.)
        SetThreadExecutionState(EsContinuous | EsDisplayRequired | EsSystemRequired);
        try
        {
            MediaFactory.MFStartup(useLightVersion: true).CheckError(); // MFSTARTUP_LITE: no network sources
            mfStarted = true;
            _failures = _unavailable = 0;
            while (!ShouldEnd(out var options))
            {
                // The NVIDIA encoder MFT still runs work of the one just released for a moment: a new one created
                // meanwhile (monitor switch) crashed the process (access violation in nvEncMFTH264x). Leave a gap.
                long gap = EncoderGapMs - (Environment.TickCount64 - Interlocked.Read(ref _pipelineEnded));
                if (gap > 0) Thread.Sleep((int)gap);
                try
                {
                    try { RunPipeline(options); }
                    finally { Interlocked.Exchange(ref _pipelineEnded, Environment.TickCount64); }
                    _failures = _unavailable = 0;
                }
                catch (DesktopUnavailableException ex)
                {
                    // ACCESS_LOST also comes with a display mode change or a full-screen switch: those work again at
                    // once, so only a second failure in a row is reported to the viewers.
                    if (++_unavailable == 1) Log.Info($"screen: desktop duplication unavailable ({ex.Message}); retrying");
                    else
                    {
                        var (state, text) = ex.NoDisplay ? ("nodisplay", "PC에 출력 중인 화면 없음(모니터 연결 해제·원격 데스크톱 연결 끊김 등)")
                            : _isSessionLocked() ? ("locked", "PC가 잠겨 있음")
                            : _saver?.Running == true ? _saver.Secure ? ("locked", "PC가 잠겨 있음, PC에서 잠금 해제 필요") : ("screensaver", "PC 화면 보호기 실행 중")
                            : ("paused", "PC 보안 화면(사용자 계정 컨트롤 등) 표시 중");
                        SetState(state, text, $"desktop unavailable ({ex.Message})");
                    }
                    // Each try creates a D3D device: back off to every 2 s while the PC stays locked.
                    _wake.WaitOne(_unavailable == 1 ? 100 : Math.Min(2000, 250 * _unavailable));
                }
                catch (Exception ex)
                {
                    // Worker thread boundary: anything escaping here would end the host process. D3D/MF errors
                    // (SharpGenException with the HRESULT) are the expected ones; the stream retries with back-off.
                    _failures++;
                    Log.Error($"screen: capture/encode failed ({ex.GetType().Name} 0x{ex.HResult:X8}): {ex.Message}");
                    SetState("error", ex.Message, null);
                    _wake.WaitOne(TimeSpan.FromSeconds(Math.Min(10, _failures * 2)));
                }
            }
        }
        catch (SharpGenException ex)
        {
            // Terminal: without Media Foundation nothing can be streamed. Every viewer gets the error and is closed.
            Log.Error($"screen: Media Foundation start failed: 0x{ex.HResult:X8} {ex.Message}");
            var error = ScreenPacket.Control(StateJson("error", ex.Message));
            List<ScreenViewer> viewers;
            lock (_gate)
            {
                _worker = null;
                _hello = null;
                _state = null;
                viewers = _viewers.ToList();
                _viewers.Clear();
            }
            foreach (var v in viewers)
            {
                v.Queue.Offer(error);
                v.Queue.Close();
            }
        }
        finally
        {
            SetThreadExecutionState(EsContinuous);
            if (fineTimer) timeEndPeriod(1);
            if (mfStarted) MediaFactory.MFShutdown();
            if (coHr >= 0) CoUninitialize();
            Log.Info("screen: stopped (no viewers)");
        }
    }

    private void RunPipeline(ScreenOptions options)
    {
        using var cap = new DesktopCapture(options.Monitor, options.MaxSize);
        using var enc = H264Encoder.Create(cap.Device, cap.Context, cap.Width, cap.Height, options.Fps, options.Bitrate, options.AllowHardware,
            Log.Warn, keySeconds: options.Adaptive ? 60 : 4, buffer: options.Adaptive ? EncoderBuffer : 0);
        Encoder = $"{(enc.Hardware ? "hw" : "sw")}: {enc.Name}";
        Log.Info($"screen: started {cap.MonitorName} {cap.SourceWidth}x{cap.SourceHeight} -> {cap.Width}x{cap.Height} @{options.Fps} fps, "
                 + $"{options.Bitrate / 1000} kbps, encoder {Encoder}");
        var hello = JsonSerializer.Serialize(new
        {
            type = "hello",
            encoder = enc.Hardware ? "hw" : "sw",
            name = enc.Name,
            width = cap.Width,
            height = cap.Height,
            fps = options.Fps,
            monitor = cap.MonitorName,
            index = cap.Monitor.Index,
            monitors = cap.Monitors.Select(m => new
            {
                index = m.Index, name = m.Name, x = m.Left, y = m.Top, width = m.Width, height = m.Height, primary = m.Primary, rotation = m.Rotation,
            }),
        });
        bool changed;
        lock (_gate)
        {
            _hello = hello;
            changed = _monitor != null && _monitor != cap.Monitor;
            _monitor = cap.Monitor;
        }
        if (changed) MonitorChanged?.Invoke();
        Broadcast(ScreenPacket.Control(hello));
        SetState("live", null, null);

        var output = new List<EncodedFrame>();
        long freq = Stopwatch.Frequency, interval = freq / options.Fps;
        long start = Stopwatch.GetTimestamp(), lastEncode = long.MinValue / 2;
        // After the last change the same picture goes out again and again: each one is sharper, until nothing is left to add.
        long changedAt = start;
        // Mobile data and the saving mode ask for little: sharpening must not cost them more than the change itself did.
        bool frugal = options.Bitrate <= 1_000_000;
        int settleBytes = frugal ? SettleBytes / 8 : SettleBytes;
        int settling = 0, small = 0, added = 0, bitrate = options.Bitrate;
        void Settle(int bytes)
        {
            if (bytes == 0) return;
            // The encoder saves up in between: only a row of next to empty pictures means that it is done.
            small = bytes < 600 ? small + 1 : 0;
            added += bytes;
            if (small >= 30 || added > settleBytes) settling = 0;
        }
#if REMOTE_TEST
        Log.Info($"screen: clock {start / (double)freq:F6}"); // capture times + this = QueryPerformanceCounter seconds
#endif
        long lastGdi = long.MinValue / 2, lastWake = long.MinValue / 2;
        bool dirty = false, key = true, gdiWarned = false, delivered = false;
        long lastCursor = long.MinValue / 2;
        CursorSample? cursor = null;
        while (!OptionsChanged(options))
        {
            long now = Stopwatch.GetTimestamp();
            // The video has no pointer: its position goes out as a control message (~20 Hz, only when it changed).
            if (now - lastCursor >= freq / 20)
            {
                lastCursor = now;
                var c = CursorSample.Read(cap.Monitor);
                if (c != cursor)
                {
                    cursor = c;
                    Broadcast(ScreenPacket.Control(c.Json()));
                }
            }
            // A monitor in power saving shows nothing new (DWM stops composing): turn it on and keep it on while
            // someone watches (ES_DISPLAY_REQUIRED without ES_CONTINUOUS = display on, idle timer back to zero).
            if (now - lastWake >= 30 * freq)
            {
                lastWake = now;
                SetThreadExecutionState(EsDisplayRequired);
            }
            // While the encoder works on a frame, look often: the finished picture must not wait for the next desktop change.
            // A change goes out at once unless the last picture is less than one interval old.
            // (A little early is fine: the screen's own rhythm would otherwise be missed every few pictures.)
            long due = lastEncode + interval - freq / 500;
            int most = enc.InFlight > 0 || dirty || settling > 0 ? 2 : 16;
            if (cap.TryAcquire(now < due ? (int)Math.Min((due - now) * 1000 / freq, most) : most))
            {
                dirty = true;
                changedAt = now;
            }
            enc.Pump(output);
            Settle(Dispatch(output, cap.Width, cap.Height));
            now = Stopwatch.GetTimestamp();
            if (now < due) continue;
            if (Interlocked.Exchange(ref _keyRequested, 0) == 1) key = true;
            // A still screen sends no duplication frame: take the first picture with GDI.
            if (!cap.HasImage && now - start >= freq / 5 && now - lastGdi >= freq)
            {
                lastGdi = now;
                if (cap.CaptureGdi()) dirty = true;
                else if (!gdiWarned)
                {
                    gdiWarned = true;
                    Log.Warn("screen: GDI read of the first picture failed (waiting for the first desktop update)");
                }
            }
            var pacer = Pacer;
            bool settle = settling > 0 && now - changedAt > freq / 8; // not between the pictures of a film
            if (!cap.HasImage || !(dirty || key || settle || now - lastEncode >= (pacer == null ? freq : 5 * freq))) continue;
            if (pacer != null)
            {
                double ms = NowMs;
                int fps = Math.Min(options.Fps, enc.Hardware ? pacer.Fps(ms) : Math.Min(30, pacer.Fps(ms)));
                interval = freq / fps;
                // The encoder shares the bitrate out over the frame rate it was opened with.
                // A picture that stands still may take more: nothing newer waits behind it, and MaySend keeps to the connection.
                int want = (int)Math.Min(100_000_000, (long)pacer.Bitrate * options.Fps / fps * (settle && !dirty && !frugal ? 2 : 1));
                if (Math.Abs(want - bitrate) > bitrate / 20 && enc.SetBitrate(want)) bitrate = want;
                if (!pacer.MaySend(ms)) continue;
            }
            // The hardware encoder reads the NV12 texture later, on its own thread: never convert into a pool texture
            // it may still hold. An encoder that stops returning frames is recreated.
            if (enc.InFlight >= DesktopCapture.NvTexturePool - 2)
            {
                if (now - lastEncode > 3 * freq) throw new InvalidOperationException($"encoder stalled ({enc.InFlight} frames in flight)");
                continue;
            }
            if (!enc.Ready) continue;
            var nv12 = cap.ConvertToNv12();
            long ts100 = (now - start) * 10_000_000 / freq;
            if (enc.Encode(nv12, ts100, key, output))
            {
                settling = dirty || key ? 150 : Math.Max(0, settling - 1);
                if (dirty || key) small = added = 0;
                dirty = false;
                key = false;
                lastEncode = now;
                Interlocked.Increment(ref _frames);
            }
            if (!delivered && output.Count > 0)
            {
                delivered = true;
                _failures = _unavailable = 0; // working again: the next failure backs off from the start
            }
            Settle(Dispatch(output, cap.Width, cap.Height));
        }
    }

    /// <summary>Bits. Keeps a whole new page after a still picture at about 150 KB in one picture; without it, 1.1 MB (5 s at 2 Mbps).</summary>
    private const int EncoderBuffer = 200_000;

    /// <summary>More than this adds nothing one could see on a phone.</summary>
    private const int SettleBytes = 500_000;

    /// <summary>The mouse pointer relative to the streamed monitor (0..1, 4 decimals); hidden when off it or not shown.</summary>
    internal readonly record struct CursorSample(double X, double Y, bool Visible, string Shape = "")
    {
        [StructLayout(LayoutKind.Sequential)]
        private struct CursorInfo
        {
            public uint Size, Flags;
            public IntPtr Cursor;
            public int X, Y;
        }

        [DllImport("user32.dll")]
        private static extern bool GetCursorInfo(ref CursorInfo info);

        [DllImport("user32.dll")]
        private static extern IntPtr LoadCursorW(IntPtr instance, IntPtr name);

        /// <summary>The system's own pointers have one handle for every program; anything else is shown as the arrow (empty).</summary>
        private static readonly Dictionary<IntPtr, string> Shapes = SystemShapes();

        private static Dictionary<IntPtr, string> SystemShapes()
        {
            var d = new Dictionary<IntPtr, string>();
            // winuser.h: IDC_IBEAM, IDC_HAND, IDC_SIZEWE, IDC_SIZENS, IDC_SIZENWSE, IDC_SIZENESW
            foreach (var (id, shape) in new[] { (32513, "text"), (32649, "hand"), (32644, "ew"), (32645, "ns"), (32642, "nwse"), (32643, "nesw") })
                if (LoadCursorW(IntPtr.Zero, id) is var h && h != IntPtr.Zero) d[h] = shape;
            return d;
        }

        /// <summary>Physical pixels: the capture thread is per-monitor DPI aware.</summary>
        public static CursorSample Read(MonitorInfo m)
        {
#if REMOTE_TEST
            var (sx, sy) = SyntheticDesktop.Current.Pointer;
            return Relative(m, sx, sy, true) with { Shape = SyntheticDesktop.Current.PointerShape };
#else
            var ci = new CursorInfo { Size = (uint)Marshal.SizeOf<CursorInfo>() };
            if (!GetCursorInfo(ref ci)) return new CursorSample(0, 0, false);
            var at = Relative(m, ci.X, ci.Y, (ci.Flags & 1) != 0); // CURSOR_SHOWING
            return at.Visible && Shapes.TryGetValue(ci.Cursor, out var shape) ? at with { Shape = shape } : at;
#endif
        }

        public static CursorSample Relative(MonitorInfo m, int x, int y, bool showing)
        {
            bool inside = x >= m.Left && x < m.Left + m.Width && y >= m.Top && y < m.Top + m.Height;
            if (!showing || !inside || m.Width <= 0 || m.Height <= 0) return new CursorSample(0, 0, false);
            return new CursorSample(Math.Round((x - m.Left + 0.5) / m.Width, 4), Math.Round((y - m.Top + 0.5) / m.Height, 4), true);
        }

        public string Json() => JsonSerializer.Serialize(new { type = "cursor", x = X, y = Y, visible = Visible, shape = Shape });
    }

    /// <summary>Returns the size of the last one (0 = none).</summary>
    private int Dispatch(List<EncodedFrame> frames, int width, int height)
    {
        int last = 0;
        foreach (var f in frames)
        {
            var packet = new ScreenPacket(ScreenProtocol.Pack(
                new ScreenProtocol.FrameHeader(f.Key, AnnexB.Contains(f.AnnexB, AnnexB.NalSps), width, height, f.TimestampUs), f.AnnexB), false, f.Key);
            foreach (var v in Snapshot())
            {
                var r = v.Queue.Offer(packet);
                if (r == OfferResult.Queued) v.Pacer?.Sent(f.TimestampUs, packet.Data.Length, NowMs);
                else if (r == OfferResult.DroppedNeedKey) Interlocked.Exchange(ref _keyRequested, 1);
            }
            last = packet.Data.Length;
        }
        frames.Clear();
        return last;
    }

    private void SetState(string state, string? message, string? log)
    {
        var json = StateJson(state, message);
        lock (_gate)
        {
            if (_state == json) return;
            _state = json;
        }
        if (log != null) Log.Warn($"screen: {state}: {log}");
        Broadcast(ScreenPacket.Control(json));
    }

    private static string StateJson(string state, string? message) => JsonSerializer.Serialize(new { type = "state", state, message });

    private void Broadcast(ScreenPacket p)
    {
        foreach (var v in Snapshot()) v.Queue.Offer(p);
    }

    private List<ScreenViewer> Snapshot()
    {
        lock (_gate) return _viewers.ToList();
    }

    /// <summary>Drops every viewer and waits (up to 5 s) for the worker to release everything.</summary>
    public void Dispose()
    {
        Thread? t;
        lock (_gate)
        {
            _disposed = true;
            _viewers.Clear();
            t = _lastWorker;
        }
        Wake();
        // A worker that does not end in time still waits on _wake: it is only released once the worker is gone.
        if (t == null || t.Join(TimeSpan.FromSeconds(5))) _wake.Dispose();
    }
}
