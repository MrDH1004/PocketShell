using Pkshell.Core.Screen;
using Xunit;
using Xunit.Abstractions;

namespace Pkshell.Tests;

/// <summary><see cref="StreamPacer"/> on a simulated connection (virtual time): one bottleneck, a fixed distance.</summary>
public sealed class StreamPacerTests(ITestOutputHelper log)
{
    private sealed class Link(double kbps, double tripMs)
    {
        public double Kbps = kbps, Trip = tripMs, Now = 1000, Jitter;
        private readonly Random _random = new(7);
        private double _last;
        public readonly StreamPacer Pacer = new(12_000_000, 1000);
        private readonly PriorityQueue<(long Ts, double Arrived), double> _acks = new();
        private double _free;
        private long _ts;
        public readonly List<(double Sent, double Delay, int Bytes)> Frames = new();
        public bool Answers = true;

        /// <summary>The ping that goes out before the first picture.</summary>
        public Link Ping() { Pacer.Sent(0, 60, Now); _acks.Enqueue((0, Now), Now + Trip); return this; }

        /// <summary>Something moves for <paramref name="ms"/>; pictures have the size the bitrate asks for (<paramref name="size"/> = times that).</summary>
        public void Move(double ms, double size = 1, int first = 0)
        {
            double end = Now + ms, next = Now;
            for (; Now < end; Now++)
            {
                while (_acks.TryPeek(out var a, out var at) && at <= Now) { _acks.Dequeue(); if (Answers) Pacer.Acked(a.Ts, 0, Now); }
                if (Now < next || size == 0 || !Pacer.MaySend(Now)) continue;
                int fps = Pacer.Fps(Now), bytes = first > 0 ? first : (int)(Pacer.Bitrate / 8.0 / fps * size);
                first = 0;
                next = Now + 1000.0 / fps;
                Pacer.Sent(++_ts, bytes, Now);
                _free = Math.Max(_free, Now) + bytes * 8 / Kbps;
                // Answers come in order, each a little late (timers, radio, the phone's own work), now and then a lot.
                double late = Jitter * -Math.Log(1 - _random.NextDouble()) + (Jitter > 0 && _random.Next(40) == 0 ? 60 : 0);
                _last = Math.Max(_last, _free + Trip + late);
                _acks.Enqueue((_ts, _free), _last);
                Frames.Add((Now, _free + Trip / 2 - Now, bytes));
            }
        }

        public (double Median, double P95, double Kbps, double Fps) Since(double t)
        {
            var f = Frames.Where(x => x.Sent >= t).ToList();
            var d = f.Select(x => x.Delay).Order().ToList();
            return (d[d.Count / 2], d[(int)(d.Count * 0.95)], f.Sum(x => x.Bytes) * 8 / (Now - t), f.Count / (Now - t) * 1000);
        }
    }

    [Theory]
    [InlineData(700, 200)]
    [InlineData(2000, 150)]
    [InlineData(10_000, 40)]
    public void UsesTheConnectionWithoutAQueue(double kbps, double trip)
    {
        var l = new Link(kbps, trip).Ping();
        l.Move(8000, first: 300_000);
        double t = l.Now;
        l.Move(20_000);
        var s = l.Since(t);
        log.WriteLine($"{kbps} kbps {trip} ms: median {s.Median:F0} p95 {s.P95:F0} ms, {s.Kbps:F0} kbps, {s.Fps:F0} fps, rate {l.Pacer.Bitrate}");
        Assert.InRange(s.Median, 0, trip / 2 + 120);
        Assert.InRange(s.P95, 0, trip / 2 + 200);
        Assert.InRange(s.Kbps, kbps * 0.6, kbps * 1.01);
    }

    [Theory]
    [InlineData(700, 200)]
    [InlineData(2000, 150)]
    [InlineData(10_000, 40)]
    public void AnswersThatComeUnevenlyDoNotMakeTheLineLookSlow(double kbps, double trip)
    {
        var l = new Link(kbps, trip) { Jitter = 12 }.Ping();
        l.Move(8000, first: 300_000);
        double t = l.Now;
        l.Move(30_000);
        var s = l.Since(t);
        log.WriteLine($"uneven {kbps} kbps {trip} ms: median {s.Median:F0} p95 {s.P95:F0} ms, {s.Kbps:F0} kbps, {s.Fps:F0} fps, rate {l.Pacer.Bitrate}");
        Assert.InRange(s.Median, 0, trip / 2 + 120);
        Assert.InRange(s.P95, 0, trip / 2 + 250);
        Assert.InRange(s.Kbps, kbps * 0.55, kbps * 1.01);
    }

    [Fact]
    public void FastConnectionGetsTheMostAnd60Fps()
    {
        var l = new Link(200_000, 4).Ping();
        l.Move(6000, first: 500_000);
        Assert.Equal(12_000_000, l.Pacer.Bitrate);
        Assert.Equal(60, l.Pacer.Fps(l.Now));
        Assert.Equal(30, SlowPhone(l));

        static int SlowPhone(Link l) { l.Pacer.Sent(1 << 30, 100, l.Now); l.Pacer.Acked(1 << 30, 5, l.Now + 1); return l.Pacer.Fps(l.Now + 1); }
    }

    [Fact]
    public void APhoneThatCannotDo60IsAskedLessAndLess()
    {
        var l = new Link(200_000, 4).Ping();
        l.Move(6000);
        int tries = 0, fps = 60;
        for (double end = l.Now + 600_000; l.Now < end; )
        {
            l.Move(500);
            int f = l.Pacer.Fps(l.Now);
            if (f == 60)
            {
                if (fps == 30) tries++;
                l.Pacer.Sent(1 << 30, 100, l.Now);
                l.Pacer.Acked(1 << 30, 5, l.Now); // it falls behind every time
            }
            fps = f;
        }
        Assert.InRange(tries, 2, 7); // every 10 s it would be 57
    }

    [Fact]
    public void GoesDownAtOnceAndUpSlowly()
    {
        var l = new Link(10_000, 40);
        l.Move(10_000);
        l.Kbps = 1500; // the phone left the Wi-Fi's good spot
        l.Move(1500);
        log.WriteLine($"1.5 s after the drop: {l.Pacer.Bitrate}");
        Assert.InRange(l.Pacer.Bitrate, 700_000, 1_900_000);
        double t = l.Now;
        l.Move(3000);
        Assert.InRange(l.Since(t).P95, 0, 260);
        l.Kbps = 10_000;
        l.Move(2000);
        Assert.InRange(l.Pacer.Bitrate, 0, 4_000_000);
        l.Move(40_000);
        log.WriteLine($"42 s after it came back: {l.Pacer.Bitrate}");
        Assert.InRange(l.Pacer.Bitrate, 6_000_000, 12_000_000);
    }

    [Fact]
    public void OneHugePictureDoesNotMakeTheLineLookSlow()
    {
        var l = new Link(2000, 150).Ping();
        l.Move(5000);
        l.Move(3000, size: 0);
        l.Move(4000, first: 400_000); // a page opens, then scrolls
        double t = l.Now;
        l.Move(5000);
        var s = l.Since(t);
        log.WriteLine($"2000 kbps after a huge one: median {s.Median:F0} ms: {s.Kbps:F0} kbps, {s.Fps:F0} fps, rate {l.Pacer.Bitrate}");
        Assert.InRange(s.Kbps, 1400, 2020);
        Assert.InRange(s.Median, 0, 200);
    }

    [Fact]
    public void AStillPictureChangesNothing()
    {
        var l = new Link(2000, 150);
        l.Move(5000);
        int rate = l.Pacer.Bitrate;
        l.Move(20_000, size: 0.05);
        Assert.InRange(l.Pacer.Bitrate, rate * 0.9, rate * 1.3); // at most the step that was due
    }

    [Fact]
    public void ALongerWayIsNotACrowdedOne()
    {
        var l = new Link(10_000, 20);
        l.Move(8000);
        l.Trip = 220; // Wi-Fi to mobile data
        l.Move(45_000);
        Assert.InRange(l.Pacer.Bitrate, 5_000_000, 12_000_000);
    }

    [Fact]
    public void APhoneThatStopsAnsweringDoesNotStopTheStream()
    {
        var l = new Link(10_000, 40);
        l.Move(1000);
        l.Answers = false;
        l.Move(1000);
        int n = l.Frames.Count;
        l.Move(1500);
        Assert.Equal(n, l.Frames.Count); // nothing piles up
        l.Move(20_000);
        Assert.InRange(l.Frames.Count - n, 4, 400);
        Assert.Equal(StreamPacer.MinBitrate, l.Pacer.Bitrate);
    }
}
