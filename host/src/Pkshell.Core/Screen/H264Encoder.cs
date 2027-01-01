using System.Runtime.InteropServices;
using SharpGen.Runtime;
using Vortice.Direct3D11;
using Vortice.MediaFoundation;

namespace Pkshell.Core.Screen;

/// <summary>One encoded access unit (Annex-B) of the screen stream.</summary>
public sealed record EncodedFrame(byte[] AnnexB, bool Key, long TimestampUs);

/// <summary>
/// Media Foundation H.264 encoder MFT for the screen stream: the GPU's hardware encoder (async MFT fed D3D11 NV12
/// textures through the MF DXGI device manager) when there is one that accepts this device, else Microsoft's software
/// encoder (sync MFT fed NV12 copied to system memory). Low-latency CBR, High profile without B-frames (decoders
/// output each frame at once), key frames on request. Every key frame leaves here with its SPS/PPS in front.
/// Media Foundation must be started (MFStartup) on the calling thread's process; all calls come from one thread.
/// </summary>
public sealed unsafe class H264Encoder : IDisposable
{
    // mfapi.h / mftransform.h / codecapi.h (Windows SDK 10.0.22621).
    private static readonly Guid MftCategoryVideoEncoder = new(0xf79eac7d, 0xe545, 0x4387, 0xbd, 0xee, 0xd6, 0x47, 0xd7, 0xbd, 0xe4, 0x2a);
    private static readonly Guid MediaTypeVideo = new(0x73646976, 0x0000, 0x0010, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71);
    private static readonly Guid FormatNv12 = new(0x3231564E, 0x0000, 0x0010, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71);
    private static readonly Guid FormatH264 = new(0x34363248, 0x0000, 0x0010, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71);
    private static readonly Guid MtMajorType = new(0x48eba18e, 0xf8c9, 0x4687, 0xbf, 0x11, 0x0a, 0x74, 0xc9, 0xf9, 0x6a, 0x8f);
    private static readonly Guid MtSubtype = new(0xf7e34c9a, 0x42e8, 0x4714, 0xb7, 0x4b, 0xcb, 0x29, 0xd7, 0x2c, 0x35, 0xe5);
    private static readonly Guid MtFrameSize = new(0x1652c33d, 0xd6b2, 0x4012, 0xb8, 0x34, 0x72, 0x03, 0x08, 0x49, 0xa3, 0x7d);
    private static readonly Guid MtFrameRate = new(0xc459a2e8, 0x3d2c, 0x4e44, 0xb1, 0x32, 0xfe, 0xe5, 0x15, 0x6c, 0x7b, 0xb0);
    private static readonly Guid MtPixelAspectRatio = new(0xc6376a1e, 0x8d0a, 0x4027, 0xbe, 0x45, 0x6d, 0x9a, 0x0a, 0xd3, 0x9b, 0xb6);
    private static readonly Guid MtAvgBitrate = new(0x20332624, 0xfb0d, 0x4d9e, 0xbd, 0x0d, 0xcb, 0xf6, 0x78, 0x6c, 0x10, 0x2e);
    private static readonly Guid MtInterlaceMode = new(0xe2724bb8, 0xe676, 0x4806, 0xb4, 0xb2, 0xa8, 0xd6, 0xef, 0xb4, 0x4c, 0xcd);
    private static readonly Guid MtMpeg2Profile = new(0xad76a80b, 0x2d5c, 0x4e0b, 0xb3, 0x75, 0x64, 0xe5, 0x20, 0x13, 0x70, 0x36);
    private static readonly Guid MtSequenceHeader = new(0x3c036de7, 0x3ad0, 0x4c9e, 0x92, 0x16, 0xee, 0x6d, 0x6a, 0xc2, 0x1c, 0xb3);
    private static readonly Guid MtYuvMatrix = new(0x3e23d450, 0x2c75, 0x4d25, 0xa0, 0x0e, 0xb9, 0x16, 0x70, 0xd1, 0x23, 0x27);
    private static readonly Guid MtNominalRange = new(0xc21b8ee5, 0xb956, 0x4071, 0x8d, 0xaf, 0x32, 0x5e, 0xdf, 0x5c, 0xab, 0x11);
    private static readonly Guid MtVideoPrimaries = new(0xdbfbe4d7, 0x0740, 0x4ee0, 0x81, 0x92, 0x85, 0x0a, 0xb0, 0xe2, 0x19, 0x35);
    private static readonly Guid MtTransferFunction = new(0x5fb0fce9, 0xbe5c, 0x4935, 0xa8, 0x11, 0xec, 0x83, 0x8f, 0x8e, 0xed, 0x93);
    private static readonly Guid TransformAsync = new(0xf81a699a, 0x649a, 0x497d, 0x8c, 0x73, 0x29, 0xf8, 0xfe, 0xd6, 0xad, 0x7a);
    private static readonly Guid TransformAsyncUnlock = new(0xe5666d6b, 0x3422, 0x4eb6, 0xa4, 0x21, 0xda, 0x7d, 0xb1, 0xf8, 0xe2, 0x07);
    private static readonly Guid SaD3D11Aware = new(0x206b4fc8, 0xfcf9, 0x4c51, 0xaf, 0xe3, 0x97, 0x64, 0x36, 0x9e, 0x33, 0xa0);
    private static readonly Guid LowLatency = new(0x9c27891a, 0xed7a, 0x40e1, 0x88, 0xe8, 0xb2, 0x27, 0x27, 0xa0, 0x24, 0xee);
    private static readonly Guid FriendlyName = new(0x314ffbae, 0x5b41, 0x4c95, 0x9c, 0x19, 0x4e, 0x7d, 0x58, 0x6f, 0xac, 0xe3);
    private static readonly Guid IidCodecApi = new("901db4c7-31ce-41a2-85dc-8fa0bf41b8da");
    private static readonly Guid IidEventGenerator = new("2CD0BD52-BCD5-4B89-B62C-EADC0C031E7D");
    private static readonly Guid IidTransform = new("bf94c121-5b05-4e6f-8000-ba598961414d");
    private static readonly Guid IidTexture2D = new("6f15aaf2-d208-4e89-9ab4-489535d34f9c");
    private static readonly Guid CodecLowLatencyMode = LowLatency; // CODECAPI_AVLowLatencyMode has the same GUID
    private static readonly Guid CodecRateControlMode = new(0x1c0608e9, 0x370c, 0x4710, 0x8a, 0x58, 0xcb, 0x61, 0x81, 0xc4, 0x24, 0x23);
    private static readonly Guid CodecBufferSize = new(0x0db96574, 0xb6a4, 0x4c8b, 0x81, 0x06, 0x37, 0x73, 0xde, 0x03, 0x10, 0xcd); // CODECAPI_AVEncCommonBufferSize, bits
    private static readonly Guid CodecMeanBitRate = new(0xf7222374, 0x2144, 0x4815, 0xb5, 0x50, 0xa3, 0x7f, 0x8e, 0x12, 0xee, 0x52);
    private static readonly Guid CodecGopSize = new(0x95f31b26, 0x95a4, 0x41aa, 0x93, 0x03, 0x24, 0x6a, 0x7f, 0xc6, 0xee, 0xf1);
    private static readonly Guid CodecBPictureCount = new(0x8d390aac, 0xdc5c, 0x4200, 0xb5, 0x7f, 0x81, 0x4d, 0x04, 0xba, 0xba, 0xb2);
    private static readonly Guid CodecForceKeyFrame = new(0x398c1b98, 0x8353, 0x475a, 0x9e, 0xf2, 0x8f, 0x26, 0x5d, 0x26, 0x03, 0x45);

    private const uint EnumSyncMft = 0x1, EnumHardware = 0x4, EnumLocalMft = 0x10, EnumSortAndFilter = 0x40;
    private const uint MessageCommandDrain = 0x1, MessageSetD3DManager = 0x2, MessageBeginStreaming = 0x10000000,
        MessageEndStreaming = 0x10000001, MessageEndOfStream = 0x10000002, MessageStartOfStream = 0x10000003;
    private const uint EventNeedInput = 601, EventHaveOutput = 602, EventDrainComplete = 603;
    private const uint EventFlagNoWait = 1;
    private const uint ProfileHigh = 100; // eAVEncH264VProfile_High: about 1 dB better on text than Baseline at the same rate
    private const int ENotImpl = unchecked((int)0x80004001);
    public const int NeedMoreInput = unchecked((int)0xC00D6D72);
    public const int StreamChange = unchecked((int)0xC00D6D61);
    public const int NoEventsAvailable = unchecked((int)0xC00D3E80);
    public const int NotAccepting = unchecked((int)0xC00D36B5);
    private const int OutputProvidesSamples = 0x100, OutputCanProvideSamples = 0x200;

    [StructLayout(LayoutKind.Sequential)]
    private struct OutputBuffer
    {
        public uint StreamId;
        public IntPtr Sample;
        public uint Status;
        public IntPtr Events;
    }

    [DllImport("ole32.dll")]
    private static extern void CoTaskMemFree(IntPtr p);

    private readonly ID3D11Device _device;
    private readonly ID3D11DeviceContext _context;
    private readonly int _width, _height, _fps, _keySeconds, _buffer;
    private IMFActivate? _activate;
    private IMFTransform? _mft;
    private IMFDXGIDeviceManager? _manager;
    private IntPtr _events;
    private IntPtr _codecApi;
    private ID3D11Texture2D? _staging;
    private bool _providesSamples;
    private int _outputSize;
    private int _needInput;
    private int _inFlight;
    private bool _streaming;
    private byte[] _parameterSets = Array.Empty<byte>();

    public string Name { get; private set; } = "";
    public bool Hardware { get; private set; }

    /// <summary>It takes a picture now (after <see cref="Pump"/>); asked before the picture is converted for it.</summary>
    public bool Ready => !Hardware || _needInput > 0;

    /// <summary>Frames given to the hardware encoder whose output has not come back yet (it may still read their texture).</summary>
    public int InFlight => _inFlight;

    private H264Encoder(ID3D11Device device, ID3D11DeviceContext context, int width, int height, int fps, int keySeconds, int buffer)
    {
        _device = device;
        _context = context;
        _width = width;
        _height = height;
        _fps = fps;
        _keySeconds = keySeconds;
        _buffer = buffer;
    }

    /// <summary>
    /// The first hardware encoder that takes this device and the size, else the software one. Every failed candidate
    /// is reported to <paramref name="log"/> with its HRESULT. Throws when none works.
    /// </summary>
    public static H264Encoder Create(ID3D11Device device, ID3D11DeviceContext context, int width, int height, int fps, int bitrate,
        bool allowHardware, Action<string> log, int keySeconds = 4, int buffer = 0)
    {
        var errors = new List<string>();
        foreach (bool hw in allowHardware ? new[] { true, false } : new[] { false })
        {
            var candidates = Enumerate(hw ? EnumHardware | EnumSortAndFilter : EnumSyncMft | EnumLocalMft | EnumSortAndFilter);
            for (int i = 0; i < candidates.Count; i++)
            {
                // The encoder owns its activation object from here on (released by Dispose).
                var enc = new H264Encoder(device, context, width, height, fps, keySeconds, buffer) { Hardware = hw, _activate = candidates[i] };
                string name = "?";
                try
                {
                    name = candidates[i].GetAllocatedString(FriendlyName) ?? "?";
                    enc.Name = name;
                    enc.Open(bitrate);
                    for (int j = i + 1; j < candidates.Count; j++) candidates[j].Dispose();
                    return enc;
                }
                catch (Exception ex)
                {
                    // Any failure only rules out this candidate: it is released at once (hardware encoder sessions
                    // are limited) and the next one is tried, so every candidate ends up returned or disposed.
                    errors.Add($"{name}: 0x{ex.HResult:X8} {ex.Message}");
                    log($"screen: encoder {name} ({(hw ? "hw" : "sw")}) unusable: {ex.GetType().Name} 0x{ex.HResult:X8} {ex.Message}");
                    enc.Dispose();
                }
            }
        }
        throw new InvalidOperationException("no usable H.264 encoder" + (errors.Count > 0 ? ": " + string.Join("; ", errors) : ""));
    }

    private static List<IMFActivate> Enumerate(uint flags)
    {
        var input = new RegisterTypeInfo { GuidMajorType = MediaTypeVideo, GuidSubtype = FormatNv12 };
        var output = new RegisterTypeInfo { GuidMajorType = MediaTypeVideo, GuidSubtype = FormatH264 };
        MediaFactory.MFTEnumEx(MftCategoryVideoEncoder, flags, input, output, out IntPtr array, out uint count);
        var list = new List<IMFActivate>((int)count);
        try
        {
            for (int i = 0; i < count; i++) list.Add(new IMFActivate(Marshal.ReadIntPtr(array, i * IntPtr.Size)));
        }
        finally { if (array != IntPtr.Zero) CoTaskMemFree(array); }
        return list;
    }

    private void Open(int bitrate)
    {
        _mft = _activate!.ActivateObject<IMFTransform>(IidTransform);
        using (var attrs = _mft.Attributes)
        {
            if (Hardware)
            {
                if (attrs.GetUInt32(TransformAsync, out var isAsync).Failure || isAsync == 0) throw new InvalidOperationException("not an async MFT");
                if (attrs.GetUInt32(SaD3D11Aware, out var aware).Failure || aware == 0) throw new InvalidOperationException("not D3D11 aware");
                attrs.Set(TransformAsyncUnlock, 1u);
            }
            attrs.Set(LowLatency, 1u);
        }
        if (Hardware)
        {
            _manager = MediaFactory.MFCreateDXGIDeviceManager();
            _manager.ResetDevice(_device);
            _mft.ProcessMessage((TMessageType)MessageSetD3DManager, (UIntPtr)(ulong)_manager.NativePointer);
            Check(Marshal.QueryInterface(_mft.NativePointer, in IidEventGenerator, out _events), "IMFMediaEventGenerator");
        }
        if (Marshal.QueryInterface(_mft.NativePointer, in IidCodecApi, out _codecApi) < 0) _codecApi = IntPtr.Zero;
        // Rate control is read when the output type is set: before it, and again after (some encoders want it later).
        SetCodecValues(bitrate);

        using (var outType = MediaFactory.MFCreateMediaType())
        {
            outType.Set(MtMajorType, MediaTypeVideo);
            outType.Set(MtSubtype, FormatH264);
            outType.Set(MtAvgBitrate, (uint)bitrate);
            outType.Set(MtFrameSize, Pack(_width, _height));
            outType.Set(MtFrameRate, Pack(_fps, 1));
            outType.Set(MtPixelAspectRatio, Pack(1, 1));
            outType.Set(MtInterlaceMode, 2u); // MFVideoInterlace_Progressive
            outType.Set(MtMpeg2Profile, ProfileHigh);
            SetColor(outType);
            _mft.SetOutputType(0, outType, 0);
        }
        using (var inType = MediaFactory.MFCreateMediaType())
        {
            inType.Set(MtMajorType, MediaTypeVideo);
            inType.Set(MtSubtype, FormatNv12);
            inType.Set(MtFrameSize, Pack(_width, _height));
            inType.Set(MtFrameRate, Pack(_fps, 1));
            inType.Set(MtPixelAspectRatio, Pack(1, 1));
            inType.Set(MtInterlaceMode, 2u);
            SetColor(inType);
            _mft.SetInputType(0, inType, 0);
        }
        SetCodecValues(bitrate);
        ReadSequenceHeader();

        var info = _mft.GetOutputStreamInfo(0);
        _providesSamples = (info.Flags & (OutputProvidesSamples | OutputCanProvideSamples)) != 0;
        _outputSize = Math.Max(info.Size, _width * _height * 3 / 2);
        if (!Hardware)
        {
            _staging = _device.CreateTexture2D(new Texture2DDescription
            {
                Width = (uint)_width,
                Height = (uint)_height,
                MipLevels = 1,
                ArraySize = 1,
                Format = Vortice.DXGI.Format.NV12,
                SampleDescription = new Vortice.DXGI.SampleDescription(1, 0),
                Usage = ResourceUsage.Staging,
                CPUAccessFlags = CpuAccessFlags.Read,
            });
        }
        _mft.ProcessMessage((TMessageType)MessageBeginStreaming, UIntPtr.Zero);
        _mft.ProcessMessage((TMessageType)MessageStartOfStream, UIntPtr.Zero);
        _streaming = true;
    }

    private static void SetColor(IMFMediaType t)
    {
        t.Set(MtYuvMatrix, 1u);        // MFVideoTransferMatrix_BT709
        t.Set(MtNominalRange, 2u);     // MFNominalRange_16_235
        t.Set(MtVideoPrimaries, 2u);   // MFVideoPrimaries_BT709
        t.Set(MtTransferFunction, 5u); // MFVideoTransFunc_709
    }

    private void SetCodecValues(int bitrate)
    {
        if (_codecApi == IntPtr.Zero) return;
        SetCodecValue(CodecLowLatencyMode, VtBool, 1);
        SetCodecValue(CodecRateControlMode, VtUi4, 0); // eAVEncCommonRateControlMode_CBR
        SetCodecValue(CodecMeanBitRate, VtUi4, (uint)bitrate);
        // NVIDIA's encoder reads this only here, before the media types (later it answers S_OK and ignores it; AVEncVideoMinQP always).
        if (_buffer > 0) SetCodecValue(CodecBufferSize, VtUi4, (uint)_buffer);
        SetCodecValue(CodecBPictureCount, VtUi4, 0);
        // A key frame now and then even when no viewer asks: a decoder that missed one recovers by itself.
        SetCodecValue(CodecGopSize, VtUi4, (uint)(_fps * _keySeconds));
    }

    /// <summary>Another bitrate from the next frame on (a dynamic property of the encoder MFTs); false when this one does not take it.</summary>
    public bool SetBitrate(int bitrate) => _codecApi != IntPtr.Zero && SetCodecValue(CodecMeanBitRate, VtUi4, (uint)bitrate) >= 0;

    private const ushort VtBool = 11, VtUi4 = 19;

    /// <summary>ICodecAPI::SetValue (vtable slot 9: IUnknown 0-2, IsSupported, IsModifiable, GetParameterRange,
    /// GetParameterValues, GetDefaultValue, GetValue, SetValue). Returns the HRESULT; unsupported values are ignored.</summary>
    private int SetCodecValue(Guid api, ushort vt, uint value)
    {
        var variant = stackalloc byte[24]; // VARIANT on x64: vt + 3 reserved WORDs, then a 16-byte union
        new Span<byte>(variant, 24).Clear();
        *(ushort*)variant = vt;
        if (vt == VtBool) *(short*)(variant + 8) = (short)(value != 0 ? -1 : 0); // VARIANT_TRUE
        else *(uint*)(variant + 8) = value;
        var fn = (delegate* unmanaged[Stdcall]<IntPtr, Guid*, void*, int>)(*(*(void***)_codecApi + 9));
        return fn(_codecApi, &api, variant);
    }

    private void ReadSequenceHeader()
    {
        try
        {
            using var t = _mft!.GetOutputCurrentType(0);
            if (t.GetBlobSize(MtSequenceHeader, out var size).Success && size > 0)
                _parameterSets = AnnexB.ParameterSets(t.GetBlob(MtSequenceHeader));
        }
        catch (SharpGenException) { /* not available before the first frame on some encoders: taken from the stream */ }
    }

    /// <summary>Handles the hardware encoder's pending events: input credits and finished frames go to <paramref name="output"/>.</summary>
    public void Pump(List<EncodedFrame> output)
    {
        if (!Hardware) return;
        var getEvent = (delegate* unmanaged[Stdcall]<IntPtr, uint, IntPtr*, int>)(*(*(void***)_events + 3));
        while (true)
        {
            IntPtr evPtr;
            int hr = getEvent(_events, EventFlagNoWait, &evPtr);
            if (hr == NoEventsAvailable) return;
            Check(hr, "GetEvent");
            using var ev = new IMFMediaEvent(evPtr);
            var type = (uint)ev.EventType;
            var status = ev.Status;
            if (status.Failure) throw new SharpGenException(status, $"encoder event {type}: 0x{status.Code:X8}");
            if (type == EventNeedInput) _needInput++;
            else if (type == EventHaveOutput) ProcessOutput(output);
        }
    }

    /// <summary>
    /// Encodes <paramref name="nv12"/> (from the capture's device). False when the hardware encoder cannot take input
    /// right now (the frame is skipped; a requested key frame must be asked for again).
    /// </summary>
    public bool Encode(ID3D11Texture2D nv12, long timestamp100ns, bool keyFrame, List<EncodedFrame> output)
    {
        if (Hardware)
        {
            Pump(output);
            if (_needInput == 0) return false;
        }
        using var sample = MediaFactory.MFCreateSample();
        using (var buffer = Hardware ? SurfaceBuffer(nv12) : CopyToMemory(nv12)) sample.AddBuffer(buffer);
        sample.SampleTime = timestamp100ns;
        sample.SampleDuration = 10_000_000L / _fps;
        if (keyFrame && _codecApi != IntPtr.Zero) SetCodecValue(CodecForceKeyFrame, VtUi4, 1);
        var processInput = (delegate* unmanaged[Stdcall]<IntPtr, uint, IntPtr, uint, int>)(*(*(void***)_mft!.NativePointer + 24));
        int hr = processInput(_mft.NativePointer, 0, sample.NativePointer, 0);
        if (hr == NotAccepting) return false;
        Check(hr, "ProcessInput");
        if (Hardware)
        {
            _needInput--;
            _inFlight++;
            Pump(output);
        }
        else
        {
            while (ProcessOutput(output)) { }
        }
        return true;
    }

    private IMFMediaBuffer SurfaceBuffer(ID3D11Texture2D nv12)
    {
        var buffer = MediaFactory.MFCreateDXGISurfaceBuffer(IidTexture2D, nv12, 0, false);
        using var b2 = buffer.QueryInterface<IMF2DBuffer>();
        buffer.CurrentLength = (int)b2.ContiguousLength;
        return buffer;
    }

    private IMFMediaBuffer CopyToMemory(ID3D11Texture2D nv12)
    {
        _context.CopyResource(_staging!, nv12);
        var map = _context.Map(_staging!, 0, MapMode.Read, Vortice.Direct3D11.MapFlags.None);
        try
        {
            int size = _width * _height * 3 / 2;
            var buffer = MediaFactory.MFCreateMemoryBuffer(size);
            buffer.Lock(out var dst, out _, out _);
            try
            {
                byte* s = (byte*)map.DataPointer, d = (byte*)dst;
                int pitch = (int)map.RowPitch;
                // NV12 staging: Y rows, then the interleaved UV rows (half height) right after Height rows of pitch.
                for (int y = 0; y < _height; y++) Buffer.MemoryCopy(s + y * pitch, d + y * _width, _width, _width);
                byte* uvSrc = s + _height * pitch;
                byte* uvDst = d + _width * _height;
                for (int y = 0; y < _height / 2; y++) Buffer.MemoryCopy(uvSrc + y * pitch, uvDst + y * _width, _width, _width);
            }
            finally { buffer.Unlock(); }
            buffer.CurrentLength = size;
            return buffer;
        }
        finally { _context.Unmap(_staging!, 0); }
    }

    /// <summary>One ProcessOutput call. False when the encoder needs more input.</summary>
    private bool ProcessOutput(List<EncodedFrame> output)
    {
        IMFSample? own = null;
        try
        {
            var buf = new OutputBuffer();
            if (!_providesSamples)
            {
                own = MediaFactory.MFCreateSample();
                using var mem = MediaFactory.MFCreateMemoryBuffer(_outputSize);
                own.AddBuffer(mem);
                buf.Sample = own.NativePointer;
            }
            uint status;
            var processOutput = (delegate* unmanaged[Stdcall]<IntPtr, uint, uint, OutputBuffer*, uint*, int>)(*(*(void***)_mft!.NativePointer + 25));
            int hr = processOutput(_mft.NativePointer, 0, 1, &buf, &status);
            if (buf.Events != IntPtr.Zero) Marshal.Release(buf.Events);
            if (hr == NeedMoreInput) return false;
            if (hr == StreamChange)
            {
                // The encoder changed its output format (seen with some hardware encoders before the first frame).
                using var t = _mft.GetOutputAvailableType(0, 0);
                _mft.SetOutputType(0, t, 0);
                ReadSequenceHeader();
                return true;
            }
            Check(hr, "ProcessOutput");
            if (buf.Sample == IntPtr.Zero) return true;
            if (_inFlight > 0) _inFlight--;
            IMFSample sample = own ?? new IMFSample(buf.Sample);
            try
            {
                long ts = sample.SampleTime;
                using var cb = sample.ConvertToContiguousBuffer();
                cb.Lock(out var p, out _, out var len);
                byte[] data;
                try { data = new ReadOnlySpan<byte>((void*)p, len).ToArray(); }
                finally { cb.Unlock(); }
                if (data.Length == 0) return true;
                var sets = AnnexB.ParameterSets(data);
                if (sets.Length > 0) _parameterSets = sets;
                bool key = AnnexB.Contains(data, AnnexB.NalIdr);
                if (key) data = AnnexB.WithParameterSets(data, _parameterSets);
                output.Add(new EncodedFrame(data, key, ts / 10));
            }
            finally { if (own == null) sample.Dispose(); }
            return true;
        }
        finally { own?.Dispose(); }
    }

    private static ulong Pack(int hi, int lo) => ((ulong)(uint)hi << 32) | (uint)lo;

    private static void Check(int hr, string what)
    {
        if (hr < 0) throw new SharpGenException(new Result(hr), $"{what}: 0x{hr:X8}");
    }

    /// <summary>
    /// The hardware encoder works on Media Foundation work-queue threads: releasing it while a frame is still being
    /// encoded there crashed the process (access violation in nvEncMFTH264x on an RTWorkQ thread after a monitor
    /// switch). Drain first and wait (up to 1 s) for METransformDrainComplete, consuming the last outputs, so no work
    /// item of this encoder is left when its D3D device goes away (the last one may still be on its way out: see <see cref="Dispose"/>).
    /// </summary>
    private void Drain()
    {
        if (!Hardware || !_streaming || _mft == null || _events == IntPtr.Zero) return;
        _streaming = false;
        try
        {
            _mft.ProcessMessage((TMessageType)MessageEndOfStream, UIntPtr.Zero);
            _mft.ProcessMessage((TMessageType)MessageCommandDrain, UIntPtr.Zero);
            var getEvent = (delegate* unmanaged[Stdcall]<IntPtr, uint, IntPtr*, int>)(*(*(void***)_events + 3));
            var discard = new List<EncodedFrame>();
            long deadline = Environment.TickCount64 + 1000;
            while (Environment.TickCount64 < deadline)
            {
                IntPtr evPtr;
                int hr = getEvent(_events, EventFlagNoWait, &evPtr);
                if (hr == NoEventsAvailable) { Thread.Sleep(2); continue; }
                if (hr < 0) break;
                uint type;
                using (var ev = new IMFMediaEvent(evPtr)) type = (uint)ev.EventType;
                if (type == EventDrainComplete) break;
                if (type == EventHaveOutput)
                {
                    discard.Clear();
                    ProcessOutput(discard);
                }
            }
            _mft.ProcessMessage((TMessageType)MessageEndStreaming, UIntPtr.Zero);
        }
        catch (SharpGenException) { /* the encoder failed already: released below either way */ }
    }

    /// <summary>
    /// How long a hardware encoder that has finished stays in memory. NVIDIA's reports "drain complete" from inside its
    /// last work item, and that item locks a critical section of the encoder afterwards: releasing it at once still crashed
    /// the whole host now and then (two dumps: nvEncMFTH264x on an RTWorkQ thread, when the last viewer left). Not longer:
    /// the driver allows only a few encoders at a time.
    /// </summary>
    private const int ReleaseDelayMs = 1000;

    public void Dispose()
    {
        Drain();
        _staging?.Dispose();
        _staging = null;
        var (mft, activate, manager, codecApi, events) = (_mft, _activate, _manager, _codecApi, _events);
        (_mft, _activate, _manager, _codecApi, _events) = (null, null, null, IntPtr.Zero, IntPtr.Zero);
        // Media Foundation stays up until then (it counts its users). The manager keeps the D3D device alive.
        if (Hardware && mft != null && MediaFactory.MFStartup(true).Success)
        {
            _ = Task.Delay(ReleaseDelayMs).ContinueWith(_ =>
            {
                try { Release(); }
                catch (Exception ex) { Util.Log.Warn($"screen: releasing the encoder failed: {ex.Message}"); }
                finally { MediaFactory.MFShutdown(); }
            }, TaskScheduler.Default);
        }
        else Release();

        void Release()
        {
            if (codecApi != IntPtr.Zero) Marshal.Release(codecApi);
            if (events != IntPtr.Zero) Marshal.Release(events);
            mft?.Dispose();
            // Releases the encoder object itself (the hardware encoder session) even if something still holds a reference.
            try { activate?.ShutdownObject(); }
            catch (SharpGenException ex) when (ex.HResult == ENotImpl) { }
            activate?.Dispose();
            manager?.Dispose();
        }
    }
}
