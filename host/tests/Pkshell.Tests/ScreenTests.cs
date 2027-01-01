using Pkshell.Core.Screen;
using Xunit.Abstractions;

namespace Pkshell.Tests;

public class ScreenProtocolTests
{
    [Fact]
    public void HeaderRoundTrips()
    {
        var h = new ScreenProtocol.FrameHeader(Key: true, Config: true, Width: 1920, Height: 1080, TimestampUs: 123_456_789_012L);
        var msg = ScreenProtocol.Pack(h, new byte[] { 0, 0, 0, 1, 0x65, 0xAA });
        Assert.Equal(ScreenProtocol.HeaderSize + 6, msg.Length);
        Assert.True(ScreenProtocol.TryReadHeader(msg, out var back));
        Assert.Equal(h, back);
        Assert.Equal(new byte[] { 0, 0, 0, 1, 0x65, 0xAA }, msg[ScreenProtocol.HeaderSize..]);
    }

    [Fact]
    public void HeaderIsBigEndianWithFlags()
    {
        var buf = new byte[ScreenProtocol.HeaderSize];
        ScreenProtocol.WriteHeader(buf, new ScreenProtocol.FrameHeader(Key: false, Config: true, Width: 0x0780, Height: 0x0438, TimestampUs: 0x0102030405060708L));
        Assert.Equal(new byte[] { 1, 2, 0x07, 0x80, 0x04, 0x38, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8 }, buf);
    }

    [Fact]
    public void HeaderRejectsShortOrOtherVersion()
    {
        Assert.False(ScreenProtocol.TryReadHeader(new byte[15], out _));
        var buf = new byte[ScreenProtocol.HeaderSize];
        buf[0] = 2;
        Assert.False(ScreenProtocol.TryReadHeader(buf, out _));
    }

    [Theory]
    [InlineData(2560, 1440, 1920, 1920, 1080)]
    [InlineData(1920, 1080, 1920, 1920, 1080)]
    [InlineData(1280, 720, 1920, 1280, 720)]   // never scaled up
    [InlineData(1440, 2560, 1280, 720, 1280)]  // portrait: the long side is the height
    [InlineData(1366, 768, 1000, 1000, 562)]   // even sizes
    [InlineData(3840, 2160, 100, 320, 180)]    // max is clamped to the allowed range
    public void FitSizeKeepsAspectAndEvenSizes(int w, int h, int max, int ew, int eh)
    {
        Assert.Equal((ew, eh), ScreenProtocol.FitSize(w, h, max));
    }
}

public class AnnexBTests
{
    private static readonly byte[] Sps = { 0x67, 0x42, 0xC0, 0x1F };
    private static readonly byte[] Pps = { 0x68, 0xCE, 0x3C, 0x80 };
    private static readonly byte[] Idr = { 0x65, 0x88, 0x84, 0x00, 0x21 };
    private static readonly byte[] Slice = { 0x41, 0x9A, 0x02 };

    private static byte[] Join(params byte[][] parts) => parts.SelectMany(p => p).ToArray();
    private static readonly byte[] Sc4 = { 0, 0, 0, 1 };
    private static readonly byte[] Sc3 = { 0, 0, 1 };

    [Fact]
    public void SplitsThreeAndFourByteStartCodes()
    {
        var au = Join(Sc4, new byte[] { 0x09, 0xF0 }, Sc4, Sps, Sc3, Pps, Sc3, Idr);
        Assert.Equal(new[] { 9, 7, 8, 5 }, AnnexB.NalTypes(au));
        var nals = AnnexB.Split(au);
        Assert.Equal(4, nals.Count);
        Assert.Equal(Idr, au.AsSpan(nals[3].Offset, nals[3].Length).ToArray());
        Assert.Equal(Sps, au.AsSpan(nals[1].Offset, nals[1].Length).ToArray());
    }

    [Fact]
    public void IdrKeepsItsTrailingZeroAtTheEnd()
    {
        // The last NAL ends at the buffer end: its bytes (even a 0x00) are not trimmed.
        var au = Join(Sc4, new byte[] { 0x65, 0x10, 0x00 });
        var nals = AnnexB.Split(au);
        Assert.Single(nals);
        Assert.Equal(3, nals[0].Length);
        // Between NALs, zero bytes before the next start code are trailing_zero padding and are dropped.
        var two = Join(Sc4, new byte[] { 0x65, 0x10, 0x00 }, Sc4, Slice);
        Assert.Equal(2, AnnexB.Split(two)[0].Length);
    }

    [Fact]
    public void EmptyOrNoStartCodeHasNoNals()
    {
        Assert.Empty(AnnexB.Split(ReadOnlySpan<byte>.Empty));
        Assert.Empty(AnnexB.Split(new byte[] { 1, 2, 3, 4 }));
    }

    [Fact]
    public void ParameterSetsAreExtracted()
    {
        var au = Join(Sc3, Sps, Sc3, Pps, Sc4, Idr);
        Assert.Equal(Join(Sc4, Sps, Sc4, Pps), AnnexB.ParameterSets(au));
        Assert.Empty(AnnexB.ParameterSets(Join(Sc4, Slice)));
        Assert.True(AnnexB.Contains(au, AnnexB.NalIdr));
        Assert.False(AnnexB.Contains(au, 1));
    }

    [Fact]
    public void IdrWithoutSpsGetsTheCachedOnes()
    {
        var sets = Join(Sc4, Sps, Sc4, Pps);
        var idrOnly = Join(Sc4, Idr);
        Assert.Equal(new[] { 7, 8, 5 }, AnnexB.NalTypes(AnnexB.WithParameterSets(idrOnly, sets)));
        // Already complete, or not a key frame: unchanged (same array).
        var full = Join(sets, Sc4, Idr);
        Assert.Same(full, AnnexB.WithParameterSets(full, sets));
        var delta = Join(Sc4, Slice);
        Assert.Same(delta, AnnexB.WithParameterSets(delta, sets));
        Assert.Same(idrOnly, AnnexB.WithParameterSets(idrOnly, ReadOnlySpan<byte>.Empty));
    }
}

public class ScreenFrameQueueTests
{
    private static ScreenPacket Frame(bool key, byte tag = 0) => new(new[] { tag }, false, key);

    [Fact]
    public void NewViewerWaitsForAKeyFrame()
    {
        var q = new ScreenFrameQueue(3);
        Assert.Equal(OfferResult.DroppedWaitingKey, q.Offer(Frame(false)));
        Assert.Equal(OfferResult.Queued, q.Offer(Frame(true)));
        Assert.Equal(OfferResult.Queued, q.Offer(Frame(false)));
        Assert.Equal(2, q.Count);
        Assert.False(q.WaitingForKey);
    }

    [Fact]
    public void FullQueueDropsDeltasUntilTheNextKeyFrame()
    {
        var q = new ScreenFrameQueue(3);
        q.Offer(Frame(true, 1));
        q.Offer(Frame(false, 2));
        q.Offer(Frame(false, 3));
        Assert.Equal(OfferResult.DroppedNeedKey, q.Offer(Frame(false, 4)));
        Assert.True(q.WaitingForKey);
        // The viewer drains, but deltas after the dropped one stay dropped: they reference it.
        while (q.TryTake(out _)) { }
        Assert.Equal(OfferResult.DroppedWaitingKey, q.Offer(Frame(false, 5)));
        Assert.Equal(OfferResult.Queued, q.Offer(Frame(true, 6)));
        Assert.Equal(OfferResult.Queued, q.Offer(Frame(false, 7)));
        Assert.True(q.TryTake(out var a));
        Assert.Equal(6, a!.Data[0]);
    }

    [Fact]
    public void KeyFrameReplacesAFullQueueButKeepsControlMessages()
    {
        var q = new ScreenFrameQueue(2);
        q.Offer(Frame(true, 1));
        q.Offer(ScreenPacket.Control("{\"type\":\"state\"}"));
        q.Offer(Frame(false, 2));
        Assert.Equal(OfferResult.Queued, q.Offer(Frame(true, 3)));
        Assert.True(q.TryTake(out var first));
        Assert.True(first!.Text);
        Assert.True(q.TryTake(out var second));
        Assert.Equal(3, second!.Data[0]);
        Assert.False(q.TryTake(out _));
    }

    [Fact]
    public void ControlMessagesAreNeverDropped()
    {
        var q = new ScreenFrameQueue(1);
        for (int i = 0; i < 10; i++) Assert.Equal(OfferResult.Queued, q.Offer(ScreenPacket.Control("{}")));
        Assert.Equal(10, q.Count);
    }

    [Fact]
    public async Task WaitCompletesAfterAnOffer()
    {
        var q = new ScreenFrameQueue();
        var wait = q.WaitAsync(CancellationToken.None);
        Assert.False(wait.IsCompleted);
        q.Offer(Frame(true));
        await wait.WaitAsync(TimeSpan.FromSeconds(1));
    }

    [Fact]
    public async Task CloseWakesTheWaiterAndRefusesMore()
    {
        var q = new ScreenFrameQueue();
        q.Offer(ScreenPacket.Control("{}"));
        Assert.True(q.TryTake(out _));
        var wait = q.WaitAsync(CancellationToken.None);
        Assert.False(q.Closed);
        q.Close();
        await wait.WaitAsync(TimeSpan.FromSeconds(1));
        Assert.True(q.Closed);
        Assert.NotEqual(OfferResult.Queued, q.Offer(Frame(true)));
        Assert.False(q.TryTake(out _));
    }

    // 3x2 desktop as seen:  1 2 3 / 4 5 6.
    [Theory]
    [InlineData(1, 3, 2, new uint[] { 1, 2, 3, 4, 5, 6 })]
    [InlineData(2, 2, 3, new uint[] { 3, 6, 2, 5, 1, 4 })] // panel turned clockwise 90 gives 1 2 3 / 4 5 6
    [InlineData(3, 3, 2, new uint[] { 6, 5, 4, 3, 2, 1 })]
    [InlineData(4, 2, 3, new uint[] { 4, 1, 5, 2, 6, 3 })]
    public void GdiPictureIsTurnedBackToThePanelOrientation(int rotation, int pw, int ph, uint[] expected)
    {
        var panel = new uint[pw * ph];
        DesktopCapture.RotateToPanel(new uint[] { 1, 2, 3, 4, 5, 6 }, 3, 2, panel, rotation);
        Assert.Equal(expected, panel);
        // Turning the panel clockwise by the rotation gives the desktop back (what the video processor does).
        Assert.Equal(new uint[] { 1, 2, 3, 4, 5, 6 }, Clockwise(panel, pw, ph, rotation));
        Assert.Equal(rotation is 1 ? (int?)null : rotation - 1, (int?)DesktopCapture.VpRotation(rotation));
    }

    private static uint[] Clockwise(uint[] src, int w, int h, int rotation)
    {
        for (int turn = 1; turn < rotation; turn++)
        {
            var dst = new uint[w * h];
            // Clockwise 90: (x, y) -> (h-1-y, x) in an h x w picture.
            for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
                dst[x * h + (h - 1 - y)] = src[y * w + x];
            src = dst;
            (w, h) = (h, w);
        }
        return src;
    }

    [Fact]
    public void OptionsAreClamped()
    {
        var o = new ScreenOptions(Monitor: -3, MaxSize: 99_999, Fps: 500, Bitrate: 1).Clamped();
        Assert.Equal(new ScreenOptions(0, ScreenProtocol.MaxMaxSize, 30, 500_000), o);
        // Only a phone that acknowledges frames gets past the old limits.
        Assert.Equal((30, 8_000_000), (new ScreenOptions(Fps: 60, Bitrate: 50_000_000).Clamped() is var f ? (f.Fps, f.Bitrate) : default));
        Assert.Equal((60, 20_000_000), (new ScreenOptions(Fps: 99, Bitrate: 50_000_000, Adaptive: true).Clamped() is var a ? (a.Fps, a.Bitrate) : default));
    }
}

/// <summary>Runs only when PKSHELL_SCREEN_TEST=1: needs an unlocked interactive desktop and a GPU / Media Foundation.</summary>
public sealed class ScreenCaptureFactAttribute : FactAttribute
{
    public ScreenCaptureFactAttribute()
    {
        if (Environment.GetEnvironmentVariable("PKSHELL_SCREEN_TEST") != "1")
            Skip = "set PKSHELL_SCREEN_TEST=1 to capture and encode this PC's screen";
    }
}

public class ScreenCaptureIntegrationTests(ITestOutputHelper output)
{
    [ScreenCaptureFact]
    public void HardwareOrBestEncoderProducesAStream() => CaptureAndCheck(allowHardware: true);

    [ScreenCaptureFact]
    public void SoftwareEncoderProducesAStream() => CaptureAndCheck(allowHardware: false);

    /// <summary>
    /// Monitor switches while the hardware encoder still has frames in flight: before the encoder drained on release,
    /// its Media Foundation work items ran on after it was gone and the process died (access violation in
    /// nvEncMFTH264x, v0.2.197). Needs two or more monitors; every switch must bring a hello for that monitor.
    /// </summary>
    [ScreenCaptureFact]
    public void SwitchingMonitorsRepeatedlyKeepsStreaming()
    {
        using var streamer = new ScreenStreamer(() => false);
        var viewer = streamer.Join(new ScreenOptions());
        int monitors = 1, switches = 0, frames = 0;
        var seen = new HashSet<int>();
        var sw = System.Diagnostics.Stopwatch.StartNew();
        long nextSwitch = 1500;
        while (sw.ElapsedMilliseconds < 12_000)
        {
            viewer.Queue.WaitAsync(CancellationToken.None).Wait(50);
            while (viewer.Queue.TryTake(out var p) && p != null)
            {
                if (!p.Text) { frames++; continue; }
                using var doc = System.Text.Json.JsonDocument.Parse(p.Data);
                var root = doc.RootElement;
                if (root.GetProperty("type").GetString() != "hello") continue;
                monitors = root.GetProperty("monitors").GetArrayLength();
                seen.Add(root.GetProperty("index").GetInt32());
            }
            if (monitors > 1 && sw.ElapsedMilliseconds >= nextSwitch)
            {
                streamer.SetMonitor(++switches % monitors);
                nextSwitch = sw.ElapsedMilliseconds + 150 + switches % 4 * 100; // 150..450 ms: mid-encode
            }
        }
        streamer.Leave(viewer);
        output.WriteLine($"encoder: {streamer.Encoder}, monitors={monitors} switches={switches} frames={frames} seen={string.Join(",", seen)}");
        if (monitors < 2) return; // one monitor: nothing to switch
        Assert.True(frames > 0);
        Assert.Equal(monitors, seen.Count);
    }

    private void CaptureAndCheck(bool allowHardware)
    {
        using var streamer = new ScreenStreamer(() => false);
        Assert.False(streamer.Running); // nothing exists before a viewer
        var viewer = streamer.Join(new ScreenOptions(AllowHardware: allowHardware));
        var types = new SortedSet<int>();
        int frames = 0, keys = 0;
        long bytes = 0;
        bool firstIsKey = false;
        string? hello = null;
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (sw.Elapsed < TimeSpan.FromSeconds(4))
        {
            viewer.Queue.WaitAsync(CancellationToken.None).Wait(200);
            while (viewer.Queue.TryTake(out var p) && p != null)
            {
                if (p.Text)
                {
                    var text = System.Text.Encoding.UTF8.GetString(p.Data);
                    if (text.Contains("\"hello\"", StringComparison.Ordinal)) hello = text;
                    continue;
                }
                Assert.True(ScreenProtocol.TryReadHeader(p.Data, out var h));
                if (frames == 0) firstIsKey = h.Key;
                var au = p.Data.AsSpan(ScreenProtocol.HeaderSize);
                foreach (var t in AnnexB.NalTypes(au)) types.Add(t);
                Assert.Equal(h.Key, AnnexB.Contains(au, AnnexB.NalIdr));
                frames++;
                if (h.Key) keys++;
                bytes += au.Length;
            }
        }
        streamer.Leave(viewer);
        var stopWait = System.Diagnostics.Stopwatch.StartNew();
        while (streamer.Running && stopWait.Elapsed < TimeSpan.FromSeconds(5)) Thread.Sleep(20);

        output.WriteLine($"encoder: {streamer.Encoder}");
        output.WriteLine($"hello: {hello}");
        output.WriteLine($"frames={frames} keys={keys} nal types={string.Join(",", types)} fps={frames / 4.0:0.0} kbps={bytes * 8 / 4000}");
        Assert.NotNull(hello);
        Assert.True(frames > 0, "no frames");
        Assert.True(firstIsKey, "the first frame a viewer gets is a key frame");
        Assert.Contains(AnnexB.NalSps, types);
        Assert.Contains(AnnexB.NalPps, types);
        Assert.Contains(AnnexB.NalIdr, types);
        Assert.StartsWith(allowHardware ? "" : "sw:", streamer.Encoder);
        Assert.False(streamer.Running, "the capture is released after the last viewer leaves");
    }
}
