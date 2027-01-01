using System.Runtime.InteropServices;
using SharpGen.Runtime;
using Vortice.Direct3D;
using Vortice.Direct3D11;
using Vortice.DXGI;

namespace Pkshell.Core.Screen;

/// <summary>The desktop cannot be duplicated right now (secure desktop: lock screen, UAC prompt; mode change).</summary>
public sealed class DesktopUnavailableException(string message, int hresult, bool noDisplay = false) : Exception(message)
{
    public int Code { get; } = hresult;

    /// <summary>Nothing is shown at all (no monitor attached, remote desktop session disconnected), not a secure desktop.</summary>
    public bool NoDisplay { get; } = noDisplay || hresult == DesktopCapture.DxgiSessionDisconnected;
}

/// <summary>
/// A monitor of the desktop as the screen stream numbers them (primary first, then adapter/output order).
/// <see cref="Left"/>..<see cref="Height"/> = its desktop rectangle in physical pixels (rotation applied), read on a
/// per-monitor DPI aware thread; <see cref="Rotation"/> = DXGI_MODE_ROTATION (1 = none).
/// </summary>
public sealed record MonitorInfo(int Index, string Name, int Left, int Top, int Width, int Height, bool Primary, int Rotation);

/// <summary>
/// One monitor through DXGI Desktop Duplication on its own D3D11 device. Each new desktop image is copied into a
/// BGRA texture (so the duplication frame is released at once and the last image can be encoded again, e.g. as a
/// key frame for a viewer who just joined), then the D3D11 video processor scales it and converts it to NV12 for the
/// encoder. Everything is created in the constructor and released in <see cref="Dispose"/>.
/// The duplication only delivers a frame when something on the monitor changes; for a still screen
/// <see cref="CaptureGdi"/> reads the first picture with GDI (BitBlt, ~25 ms for 2560x1440).
/// </summary>
public sealed unsafe class DesktopCapture : IDisposable
{
    public static readonly int DxgiWaitTimeout = unchecked((int)0x887A0027);
    public static readonly int DxgiAccessLost = unchecked((int)0x887A0026);
    public static readonly int EAccessDenied = unchecked((int)0x80070005);
    public static readonly int DxgiSessionDisconnected = unchecked((int)0x887A0028);
    /// <summary>NV12 textures converted into in turn; the hardware encoder may still read the last few (see the caller).</summary>
    public const int NvTexturePool = 8;

    private readonly IDXGIOutputDuplication? _dup;
    private readonly ID3D11Texture2D _bgra;
    private readonly ID3D11VideoDevice _videoDevice;
    private readonly ID3D11VideoContext1 _videoContext;
    private readonly ID3D11VideoProcessorEnumerator _vpEnum;
    private readonly ID3D11VideoProcessor _vp;
    private readonly ID3D11VideoProcessorInputView _input;
    private readonly ID3D11Texture2D[] _nv12 = new ID3D11Texture2D[NvTexturePool];
    private readonly ID3D11VideoProcessorOutputView[] _outputs = new ID3D11VideoProcessorOutputView[NvTexturePool];
    private int _next;
    private readonly Vortice.RawRect _desktopRect;
    /// <summary>DXGI_MODE_ROTATION of the monitor; the duplicated image comes unrotated (the panel's own orientation).</summary>
    private readonly int _rotation;
    /// <summary>Size of the duplicated (unrotated) image.</summary>
    private readonly int _texWidth, _texHeight;
    private IntPtr _gdiDc, _gdiBitmap, _gdiOld, _gdiBits;

    public ID3D11Device Device { get; }
    public ID3D11DeviceContext Context { get; }
    public string MonitorName { get; }
    /// <summary>The monitor being captured (its index after clamping to the attached monitors).</summary>
    public MonitorInfo Monitor { get; }
    /// <summary>Every attached monitor, in <see cref="MonitorInfo.Index"/> order.</summary>
    public IReadOnlyList<MonitorInfo> Monitors { get; }
    /// <summary>The desktop's size as seen on the monitor (rotation applied).</summary>
    public int SourceWidth { get; }
    public int SourceHeight { get; }
    public int Width { get; }
    public int Height { get; }
    /// <summary>A desktop image has been captured (there is something to encode).</summary>
    public bool HasImage { get; private set; }

    public DesktopCapture(int monitor, int maxSize)
    {
        var disposables = new List<IDisposable>();
        try
        {
            using var factory = DXGI.CreateDXGIFactory1<IDXGIFactory1>();
            var (adapter, output, monitors, index) = FindOutput(factory, monitor);
            disposables.Add(adapter);
            disposables.Add(output);
            var od = output.Description;
            MonitorName = od.DeviceName;
            Monitors = monitors;
            Monitor = monitors[index];
            _desktopRect = od.DesktopCoordinates;

            var levels = new[] { FeatureLevel.Level_11_1, FeatureLevel.Level_11_0, FeatureLevel.Level_10_1, FeatureLevel.Level_10_0 };
            D3D11.D3D11CreateDevice(adapter, DriverType.Unknown, DeviceCreationFlags.BgraSupport | DeviceCreationFlags.VideoSupport,
                levels, out ID3D11Device? device, out ID3D11DeviceContext? context).CheckError();
            if (device == null || context == null) throw new InvalidOperationException("D3D11CreateDevice returned no device");
            Device = device;
            Context = context;
            // The hardware encoder uses the device from its own threads (through the MF DXGI device manager).
            using (var mt = Device.QueryInterface<ID3D11Multithread>()) mt.SetMultithreadProtected(true);

#if REMOTE_TEST
            var scene = SyntheticDesktop.Current;
            if (scene.Secure) throw new DesktopUnavailableException("synthetic secure desktop", EAccessDenied);
            Monitors = scene.Monitors;
            Monitor = Monitors[Math.Clamp(monitor, 0, Monitors.Count - 1)];
            MonitorName = Monitor.Name;
            _rotation = 1;
            (_texWidth, _texHeight) = (Monitor.Width, Monitor.Height);
#else
            using var output1 = output.QueryInterface<IDXGIOutput1>();
            try
            {
                _dup = output1.DuplicateOutput(Device);
            }
            catch (SharpGenException ex) when (ex.HResult == EAccessDenied || ex.HResult == DxgiAccessLost || ex.HResult == DxgiSessionDisconnected
                                               || ex.HResult == unchecked((int)0x887A0022) /* NOT_CURRENTLY_AVAILABLE */)
            {
                throw new DesktopUnavailableException($"DuplicateOutput: 0x{ex.HResult:X8}", ex.HResult);
            }
            var dd = _dup.Description;
            _rotation = (int)dd.Rotation;
            _texWidth = (int)dd.ModeDescription.Width;
            _texHeight = (int)dd.ModeDescription.Height;
#endif
            (SourceWidth, SourceHeight) = Sideways(_rotation) ? (_texHeight, _texWidth) : (_texWidth, _texHeight);
            (Width, Height) = ScreenProtocol.FitSize(SourceWidth, SourceHeight, maxSize);

            _bgra = Device.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)_texWidth,
                Height = (uint)_texHeight,
                MipLevels = 1,
                ArraySize = 1,
                Format = Format.B8G8R8A8_UNorm,
                SampleDescription = new SampleDescription(1, 0),
                Usage = ResourceUsage.Default,
                BindFlags = BindFlags.RenderTarget | BindFlags.ShaderResource,
            });

            _videoDevice = Device.QueryInterface<ID3D11VideoDevice>();
            _videoContext = Context.QueryInterface<ID3D11VideoContext1>();
            var content = new VideoProcessorContentDescription
            {
                InputFrameFormat = VideoFrameFormat.Progressive,
                InputFrameRate = new Rational(60, 1),
                InputWidth = (uint)_texWidth,
                InputHeight = (uint)_texHeight,
                OutputFrameRate = new Rational(60, 1),
                OutputWidth = (uint)Width,
                OutputHeight = (uint)Height,
                Usage = VideoUsage.OptimalSpeed,
            };
            _videoDevice.CreateVideoProcessorEnumerator(ref content, out var vpEnum).CheckError();
            _vpEnum = vpEnum!;
            _videoDevice.CreateVideoProcessor(_vpEnum, 0, out var vp).CheckError();
            _vp = vp!;
            _videoDevice.CreateVideoProcessorInputView(_bgra, _vpEnum,
                new VideoProcessorInputViewDescription { ViewDimension = VideoProcessorInputViewDimension.Texture2D },
                out var input).CheckError();
            _input = input!;
            for (int i = 0; i < NvTexturePool; i++)
            {
                _nv12[i] = Device.CreateTexture2D(new Texture2DDescription
                {
                    Width = (uint)Width,
                    Height = (uint)Height,
                    MipLevels = 1,
                    ArraySize = 1,
                    Format = Format.NV12,
                    SampleDescription = new SampleDescription(1, 0),
                    Usage = ResourceUsage.Default,
                    BindFlags = BindFlags.RenderTarget,
                });
                _videoDevice.CreateVideoProcessorOutputView(_nv12[i], _vpEnum,
                    new VideoProcessorOutputViewDescription { ViewDimension = VideoProcessorOutputViewDimension.Texture2D },
                    out var ov).CheckError();
                _outputs[i] = ov!;
            }
            // Desktop: full-range sRGB in, BT.709 studio-range YUV out (what decoders assume for HD video).
            _videoContext.VideoProcessorSetStreamColorSpace1(_vp, 0, ColorSpaceType.RgbFullG22NoneP709);
            _videoContext.VideoProcessorSetOutputColorSpace1(_vp, ColorSpaceType.YcbcrStudioG22LeftP709);
            _videoContext.VideoProcessorSetStreamFrameFormat(_vp, 0, VideoFrameFormat.Progressive);
            _videoContext.VideoProcessorSetStreamAutoProcessingMode(_vp, 0, false);
            _videoContext.VideoProcessorSetStreamSourceRect(_vp, 0, true, new Vortice.RawRect(0, 0, _texWidth, _texHeight));
            // Rotated monitor: turn the panel-oriented image the same way the monitor does (the rects stay in input /
            // output coordinates).
            if (VpRotation(_rotation) is { } r) _videoContext.VideoProcessorSetStreamRotation(_vp, 0, true, r);
            _videoContext.VideoProcessorSetStreamDestRect(_vp, 0, true, new Vortice.RawRect(0, 0, Width, Height));
            _videoContext.VideoProcessorSetOutputTargetRect(_vp, true, new Vortice.RawRect(0, 0, Width, Height));
            disposables.Clear();
            adapter.Dispose();
            output.Dispose();
        }
        catch
        {
            foreach (var d in disposables) d.Dispose();
            DisposeResources();
            throw;
        }
    }

    /// <summary>
    /// Waits up to <paramref name="timeoutMs"/> for a desktop update and copies it. True when the image changed.
    /// Throws <see cref="DesktopUnavailableException"/> on ACCESS_LOST (secure desktop, mode change): recreate then.
    /// </summary>
    public bool TryAcquire(int timeoutMs)
    {
#if REMOTE_TEST
        var scene = SyntheticDesktop.Current;
        if (scene.Secure) throw new DesktopUnavailableException("synthetic secure desktop", DxgiAccessLost);
        for (int waited = 0; scene.Version == _sceneVersion; waited++)
        {
            if (waited >= timeoutMs) return false;
            Thread.Sleep(1);
        }
        _sceneVersion = scene.Version;
        var pixels = _scenePixels ??= new uint[_texWidth * _texHeight];
        scene.Render(Monitor.Index, pixels);
        fixed (uint* p = pixels)
            Context.UpdateSubresource(new MappedSubresource { DataPointer = (IntPtr)p, RowPitch = (uint)(_texWidth * 4) }, _bgra, 0);
        HasImage = true;
        return true;
#else
        var r = _dup!.AcquireNextFrame((uint)Math.Max(0, timeoutMs), out var info, out var resource);
        if (r.Code == DxgiWaitTimeout) return false;
        if (r.Code == DxgiAccessLost || r.Code == EAccessDenied || r.Code == DxgiSessionDisconnected) throw new DesktopUnavailableException($"AcquireNextFrame: 0x{r.Code:X8}", r.Code);
        r.CheckError();
        try
        {
            // Only the mouse moved (no new image): nothing to copy. The pointer is not drawn into the stream.
            if (info.LastPresentTime == 0 || resource == null) return false;
            using var tex = resource.QueryInterface<ID3D11Texture2D>();
            var td = tex.Description;
            if (td.Width != _texWidth || td.Height != _texHeight)
                throw new InvalidOperationException($"desktop image {td.Width}x{td.Height}, expected {_texWidth}x{_texHeight} (rotation {_rotation})");
            Context.CopyResource(_bgra, tex);
            HasImage = true;
            return true;
        }
        finally
        {
            resource?.Dispose();
            _dup.ReleaseFrame();
        }
#endif
    }

#if REMOTE_TEST
    private long _sceneVersion = -1;
    private uint[]? _scenePixels;
#endif

    /// <summary>
    /// Reads the monitor through GDI into the BGRA texture (the duplication has not delivered a picture yet).
    /// GDI reads the desktop as seen (rotated); it is turned back to the panel's orientation like the duplication's image.
    /// False when GDI fails or the monitor's desktop area does not match the duplication's size (DPI).
    /// </summary>
    public bool CaptureGdi()
    {
#if REMOTE_TEST
        return false;
#else
        int w = _desktopRect.Right - _desktopRect.Left, h = _desktopRect.Bottom - _desktopRect.Top;
        if (w != SourceWidth || h != SourceHeight) return false;
        IntPtr screen = GetDC(IntPtr.Zero);
        if (screen == IntPtr.Zero) return false;
        try
        {
            if (_gdiDc == IntPtr.Zero)
            {
                var bi = new BitmapInfoHeader { Size = 40, Width = w, Height = -h, Planes = 1, BitCount = 32 }; // top-down BGRA
                _gdiDc = CreateCompatibleDC(screen);
                _gdiBitmap = CreateDIBSection(screen, &bi, 0, out _gdiBits, IntPtr.Zero, 0);
                if (_gdiDc == IntPtr.Zero || _gdiBitmap == IntPtr.Zero) { ReleaseGdi(); return false; }
                _gdiOld = SelectObject(_gdiDc, _gdiBitmap);
            }
            if (!BitBlt(_gdiDc, 0, 0, w, h, screen, _desktopRect.Left, _desktopRect.Top, 0x00CC0020 /* SRCCOPY */)) return false;
            GdiFlush();
            if (VpRotation(_rotation) == null)
                Context.UpdateSubresource(new MappedSubresource { DataPointer = _gdiBits, RowPitch = (uint)(w * 4) }, _bgra, 0);
            else
            {
                var native = new uint[_texWidth * _texHeight];
                RotateToPanel(new ReadOnlySpan<uint>((void*)_gdiBits, w * h), w, h, native, _rotation);
                fixed (uint* p = native)
                    Context.UpdateSubresource(new MappedSubresource { DataPointer = (IntPtr)p, RowPitch = (uint)(_texWidth * 4) }, _bgra, 0);
            }
            HasImage = true;
            return true;
        }
        finally
        {
            ReleaseDC(IntPtr.Zero, screen);
            ReleaseGdi(); // a one-off read: the 14 MB DIB is not kept
        }
#endif
    }

    private static bool Sideways(int rotation) => rotation is 2 or 4; // DXGI_MODE_ROTATION_ROTATE90 / ROTATE270

    /// <summary>The video processor rotation (clockwise) that shows the panel-oriented image as the desktop; null for none.</summary>
    internal static VideoProcessorRotation? VpRotation(int dxgiRotation) => dxgiRotation switch
    {
        2 => VideoProcessorRotation.Rotation90,
        3 => VideoProcessorRotation.Rotation180,
        4 => VideoProcessorRotation.Rotation270,
        _ => null,
    };

    /// <summary>
    /// The inverse of <see cref="VpRotation"/> on pixels: <paramref name="desktop"/> (<paramref name="dw"/>x<paramref name="dh"/>,
    /// as seen) turned back into the panel's orientation, so that rotating <paramref name="panel"/> clockwise by the
    /// monitor's rotation gives the desktop again.
    /// </summary>
    internal static void RotateToPanel(ReadOnlySpan<uint> desktop, int dw, int dh, Span<uint> panel, int dxgiRotation)
    {
        bool sideways = Sideways(dxgiRotation);
        int pw = sideways ? dh : dw, ph = sideways ? dw : dh;
        for (int y = 0; y < ph; y++)
        for (int x = 0; x < pw; x++)
        {
            // Clockwise 90: panel (x, y) lands on desktop (ph-1-y, x); 180: (pw-1-x, ph-1-y); 270: (y, pw-1-x).
            var (sx, sy) = dxgiRotation switch
            {
                2 => (ph - 1 - y, x),
                3 => (pw - 1 - x, ph - 1 - y),
                4 => (y, pw - 1 - x),
                _ => (x, y),
            };
            panel[y * pw + x] = desktop[sy * dw + sx];
        }
    }

    private void ReleaseGdi()
    {
        if (_gdiDc != IntPtr.Zero && _gdiOld != IntPtr.Zero) SelectObject(_gdiDc, _gdiOld);
        if (_gdiBitmap != IntPtr.Zero) DeleteObject(_gdiBitmap);
        if (_gdiDc != IntPtr.Zero) DeleteDC(_gdiDc);
        _gdiDc = _gdiBitmap = _gdiOld = _gdiBits = IntPtr.Zero;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BitmapInfoHeader
    {
        public uint Size;
        public int Width, Height;
        public ushort Planes, BitCount;
        public uint Compression, SizeImage;
        public int XPelsPerMeter, YPelsPerMeter;
        public uint ClrUsed, ClrImportant;
        private readonly uint _colors; // BITMAPINFO.bmiColors[1] (unused for 32 bpp BI_RGB)
    }

    [DllImport("user32.dll")] private static extern IntPtr GetDC(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern int ReleaseDC(IntPtr hwnd, IntPtr dc);
    [DllImport("gdi32.dll")] private static extern IntPtr CreateCompatibleDC(IntPtr dc);
    [DllImport("gdi32.dll")] private static extern IntPtr CreateDIBSection(IntPtr dc, BitmapInfoHeader* bmi, uint usage, out IntPtr bits, IntPtr section, uint offset);
    [DllImport("gdi32.dll")] private static extern IntPtr SelectObject(IntPtr dc, IntPtr obj);
    [DllImport("gdi32.dll")] private static extern bool BitBlt(IntPtr dst, int x, int y, int w, int h, IntPtr src, int sx, int sy, uint rop);
    [DllImport("gdi32.dll")] private static extern bool GdiFlush();
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(IntPtr obj);
    [DllImport("gdi32.dll")] private static extern bool DeleteDC(IntPtr dc);

    /// <summary>Scales and converts the last image into the next NV12 texture of a small pool and returns it.</summary>
    public ID3D11Texture2D ConvertToNv12()
    {
        int i = _next;
        _next = (_next + 1) % NvTexturePool;
        var stream = new VideoProcessorStream { Enable = true, InputSurface = _input };
        _videoContext.VideoProcessorBlt(_vp, _outputs[i], 0, 1, new[] { stream }).CheckError();
        return _nv12[i];
    }

    private static (IDXGIAdapter1, IDXGIOutput, IReadOnlyList<MonitorInfo>, int) FindOutput(IDXGIFactory1 factory, int monitor)
    {
        // All attached outputs, primary (desktop origin 0,0) first, then in adapter/output order.
        var all = new List<(IDXGIAdapter1 Adapter, IDXGIOutput Output, bool Primary)>();
        for (uint a = 0; factory.EnumAdapters1(a, out var adapter).Success; a++)
        {
            bool used = false;
            for (uint o = 0; adapter.EnumOutputs(o, out var output).Success; o++)
            {
                var d = output.Description;
                if (!d.AttachedToDesktop) { output.Dispose(); continue; }
                all.Add((adapter, output, d.DesktopCoordinates.Left == 0 && d.DesktopCoordinates.Top == 0));
                used = true;
            }
            if (!used) adapter.Dispose();
        }
        var ordered = all.OrderByDescending(x => x.Primary).ToList();
        if (ordered.Count == 0) throw new DesktopUnavailableException("no monitor attached to the desktop", 0, noDisplay: true);
        int index = Math.Clamp(monitor, 0, ordered.Count - 1);
        var pick = ordered[index];
        var infos = ordered.Select((x, i) => Describe(i, x.Output.Description, x.Primary)).ToList();
        // The caller owns the picked pair; every other output and adapter is released here.
        var adapters = new HashSet<IDXGIAdapter1>(ReferenceEqualityComparer.Instance);
        foreach (var x in all)
        {
            if (!ReferenceEquals(x.Output, pick.Output)) x.Output.Dispose();
            if (!ReferenceEquals(x.Adapter, pick.Adapter)) adapters.Add(x.Adapter);
        }
        foreach (var a in adapters) a.Dispose();
        return (pick.Adapter, pick.Output, infos, index);
    }

    /// <summary>
    /// The monitor's rectangle from GetMonitorInfo: physical pixels on a per-monitor DPI aware thread (the capture
    /// thread is one), the same space as SendInput's virtual desktop there. DXGI's own rectangle as a fallback.
    /// </summary>
    private static MonitorInfo Describe(int index, OutputDescription d, bool primary)
    {
        var r = d.DesktopCoordinates;
        var mi = new MonitorInfoW { Size = (uint)sizeof(MonitorInfoW) };
        if (d.Monitor != IntPtr.Zero && GetMonitorInfoW(d.Monitor, ref mi))
            return new MonitorInfo(index, d.DeviceName, mi.Left, mi.Top, mi.Right - mi.Left, mi.Bottom - mi.Top, primary, (int)d.Rotation);
        return new MonitorInfo(index, d.DeviceName, r.Left, r.Top, r.Right - r.Left, r.Bottom - r.Top, primary, (int)d.Rotation);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MonitorInfoW
    {
        public uint Size;
        public int Left, Top, Right, Bottom;
        public int WorkLeft, WorkTop, WorkRight, WorkBottom;
        public uint Flags;
    }

    [DllImport("user32.dll")] private static extern bool GetMonitorInfoW(IntPtr monitor, ref MonitorInfoW info);

    public void Dispose() => DisposeResources();

    private void DisposeResources()
    {
        ReleaseGdi();
        foreach (var o in _outputs) o?.Dispose();
        foreach (var t in _nv12) t?.Dispose();
        _input?.Dispose();
        _vp?.Dispose();
        _vpEnum?.Dispose();
        _videoContext?.Dispose();
        _videoDevice?.Dispose();
        _bgra?.Dispose();
        _dup?.Dispose();
        Context?.ClearState();
        Context?.Flush();
        Context?.Dispose();
        Device?.Dispose();
    }
}
