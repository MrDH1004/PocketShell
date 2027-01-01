namespace Pkshell.Core.Screen;

/// <summary>
/// Fits the screen stream to one viewer's connection. The phone acknowledges every frame, so the PC knows what is still on
/// the way: a new picture is only encoded while little is, which keeps the delay short (whatever changed meanwhile is in
/// the next, newest picture, nothing old is sent), and the bitrate follows what the connection really delivers, down at
/// once and up slowly. Times are milliseconds of any steady clock. Thread-safe.
/// </summary>
public sealed class StreamPacer
{
    public const int MinBitrate = 300_000;
    /// <summary>What may wait on the way besides what the distance itself needs.</summary>
    private const double SlackMs = 60, SlowMs = 10_000;
    private const double QueueHighMs = 60, QueueLowMs = 30;
    /// <summary>No answer for this long: count what was sent as lost, so a phone that stops answering still gets a picture now and then.</summary>
    private const double LostMs = 3000;

    private readonly object _gate = new();
    private readonly Queue<(long Ts, int Bytes, double At, bool Alone)> _way = new();
    /// <summary>Acknowledged lately: when, how much, and how long it kept the line busy.</summary>
    private readonly Queue<(double At, int Bytes, double Busy)> _got = new();
    private double _arrived = double.MinValue, _cutAt = double.MinValue, _capacity;
    /// <summary>The shortest round trip of this and of the last period: the distance, without waiting.</summary>
    private double _near = double.MaxValue, _nearBefore = double.MaxValue, _nearSince;
    private const double NearPeriodMs = 10_000;
    /// <summary>
    /// Only what was sent onto an empty line tells the distance. When nothing was for a period, or going down does not
    /// shorten the wait (another network?), sending pauses once until the line is empty.
    /// </summary>
    private bool _measured, _drain;
    private int _cuts;
    private readonly int _max;
    private double _rate;
    private long _bytes;
    private double _changed, _slowUntil, _slowFor = SlowMs;
    private long _sentSince;
    private int _fps = 30;

    public StreamPacer(int maxBitrate, double now)
    {
        _max = Math.Max(MinBitrate, maxBitrate);
        _rate = Math.Min(_max, 3_000_000);
        _nearSince = _changed = now;
    }

    public int Bitrate { get { lock (_gate) return (int)_rate; } }

    /// <summary>Bytes sent and not yet acknowledged.</summary>
    public long OnTheWay { get { lock (_gate) return _bytes; } }

    private double Near => Math.Min(_near, _nearBefore) is var n && n < 10_000 ? n : 100;

    public void Sent(long ts, int bytes, double now)
    {
        lock (_gate)
        {
            _way.Enqueue((ts, bytes, now, _way.Count == 0 && (_drain || bytes * 8000.0 / _rate < 50)));
            _bytes += bytes;
            _sentSince += bytes;
        }
    }

    /// <summary>The phone has the frame of <paramref name="ts"/> and so every one before it; <paramref name="waiting"/> = frames its decoder is behind.</summary>
    public void Acked(long ts, int waiting, double now)
    {
        lock (_gate)
        {
            if (waiting > 3)
            {
                // Behind again soon after the last try at 60: this phone cannot do it, so the next try comes later each time.
                if (now >= _slowUntil) _slowFor = _slowUntil > 0 && now - _slowUntil < 30_000 ? Math.Min(_slowFor * 2, 600_000) : SlowMs;
                _slowUntil = now + _slowFor;
            }
            double trip = -1, sentAt = 0;
            int bytes = 0, last = 0;
            bool alone = false;
            while (_way.TryPeek(out var f) && f.Ts <= ts)
            {
                _way.Dequeue();
                _bytes -= f.Bytes;
                bytes += f.Bytes;
                if (trip < 0) sentAt = f.At;
                (trip, alone, last) = (now - f.At, f.Alone, f.Bytes);
            }
            if (trip < 0) return;
            // It was on the line from when the one before it was through, or from when it got there.
            _got.Enqueue((now, bytes, Math.Max(0, now - Math.Max(_arrived, sentAt + Near))));
            _arrived = now;
            while (_got.Peek().At < now - 500) _got.Dequeue();
            if (alone && _drain)
            {
                // At a low rate every picture is long: waiting for a short one would never end. Its own length is not distance.
                if (last * 8000.0 / _rate >= 50) trip = Math.Max(1, trip - last * 8000.0 / _rate);
                (_near, _nearBefore, _nearSince, _measured, _drain, _cuts) = (trip, trip, now, true, false, 0);
                Changed(now);
                return;
            }
            _measured |= alone;
            _near = Math.Min(_near, trip);
            if (now - _nearSince > NearPeriodMs)
            {
                if (!_measured) _drain = true;
                else (_nearBefore, _near, _nearSince, _measured) = (_near, double.MaxValue, now, false);
            }
            if (!_drain) Adapt(trip - Near - Math.Min(40, last * 8000.0 / _rate), now); // its own length on the line is no wait
        }
    }

    /// <summary>
    /// What the connection carries: the bytes of the last half second over the time they kept the line busy. Independent of
    /// how little was sent, and right after a single large picture too. Infinite when it took no time that could be measured.
    /// </summary>
    private double Capacity()
    {
        double bytes = 0, busy = 0;
        foreach (var g in _got) (bytes, busy) = (bytes + g.Bytes, busy + g.Busy);
        return busy < 2 ? double.MaxValue : bytes * 8000 / busy;
    }

    /// <summary>Under the gate.</summary>
    private void Adapt(double queue, double now)
    {
        _capacity = Capacity();
        if (queue > QueueHighMs && _capacity < _rate * 0.95 && now - _changed > Near + 100)
        {
            _rate = Math.Max(Math.Max(MinBitrate, _rate * 0.35), _capacity * 0.9);
            _cutAt = now;
            if (++_cuts >= 3) _drain = true;
            Changed(now);
        }
        else if (now - _changed >= 500)
        {
            // Up only when what was sent says something about it: a still picture proves nothing.
            bool used = _sentSince * 8000.0 / (now - _changed) > _rate * 0.4;
            if (used && queue < QueueLowMs && _capacity > _rate * 1.08)
            {
                _rate = Math.Min(_max, _rate * (_capacity < _rate * 1.5 ? 1.05 : now - _cutAt < 5000 ? 1.1 : 1.25));
                _cuts = 0;
            }
            Changed(now);
        }
    }

    private void Changed(double now) => (_changed, _sentSince) = (now, 0);

    /// <summary>Whether another picture should go out now.</summary>
    public bool MaySend(double now)
    {
        lock (_gate)
        {
            if (!_way.TryPeek(out var oldest)) return true;
            if (now - oldest.At > Math.Max(LostMs, Near * 4))
            {
                _way.Clear();
                _bytes = 0;
                _drain = false;
                _rate = Math.Max(MinBitrate, _rate * 0.5);
                Changed(now);
                return true;
            }
            return !_drain && _bytes * 8000.0 / Math.Clamp(_capacity * 0.9, _rate, _max) < Near + SlackMs;
        }
    }

    /// <summary>
    /// Pictures a second: 60 when the connection carries sharp ones and the phone keeps up, fewer and better ones when it is slow.
    /// </summary>
    public int Fps(double now)
    {
        lock (_gate)
        {
            double up = 1.2; // comes back a little later than it goes
            _fps = _rate >= 5_000_000 * (_fps >= 60 ? 1 : up) && now >= _slowUntil ? 60
                : _rate >= 1_000_000 * (_fps >= 30 ? 1 : up) ? 30
                : 15;
            return _fps;
        }
    }
}
