namespace Pkshell.Core.Screen;

/// <summary>One message for a screen viewer: an encoded frame (binary) or a JSON control message (text).</summary>
public sealed record ScreenPacket(byte[] Data, bool Text, bool Key)
{
    public static ScreenPacket Control(string json) => new(System.Text.Encoding.UTF8.GetBytes(json), true, false);
}

public enum OfferResult
{
    Queued,
    /// <summary>Dropped: the viewer is waiting for a key frame (a frame before it could not be decoded).</summary>
    DroppedWaitingKey,
    /// <summary>Dropped because the queue was full; the viewer now waits for a key frame, so ask the encoder for one.</summary>
    DroppedNeedKey,
}

/// <summary>
/// Per-viewer bounded queue of the screen stream. A slow viewer never makes frames pile up: when the queue is full
/// a delta frame is dropped, and since the frames after it reference it, every delta frame is dropped until the next
/// key frame (which the caller requests from the encoder). A key frame is always taken (it replaces a full queue).
/// A new viewer starts out waiting for a key frame. Control messages are always queued.
/// </summary>
public sealed class ScreenFrameQueue
{
    private readonly object _gate = new();
    private readonly Queue<ScreenPacket> _q = new();
    private readonly int _capacity;
    private readonly SemaphoreSlim _signal = new(0, 1);
    private bool _waitKey = true;
    private int _frames;
    private bool _closed;

    public ScreenFrameQueue(int capacity = 3)
    {
        if (capacity < 1) throw new ArgumentOutOfRangeException(nameof(capacity));
        _capacity = capacity;
    }

    public bool WaitingForKey { get { lock (_gate) return _waitKey; } }

    public int Count { get { lock (_gate) return _q.Count; } }

    /// <summary>The stream ended for good (see <see cref="Close"/>): send what is queued, then close the connection.</summary>
    public bool Closed { get { lock (_gate) return _closed; } }

    /// <summary>Ends the stream for this viewer: nothing more is queued and a waiter wakes up.</summary>
    public void Close()
    {
        lock (_gate) _closed = true;
        Signal();
    }

    public OfferResult Offer(ScreenPacket p)
    {
        lock (_gate)
        {
            if (_closed) return OfferResult.DroppedWaitingKey;
            if (p.Text) Enqueue(p);
            else if (p.Key)
            {
                if (_frames >= _capacity) DropFrames();
                Enqueue(p);
                _waitKey = false;
            }
            else if (_waitKey) return OfferResult.DroppedWaitingKey;
            else if (_frames >= _capacity)
            {
                _waitKey = true;
                return OfferResult.DroppedNeedKey;
            }
            else Enqueue(p);
        }
        Signal();
        return OfferResult.Queued;
    }

    private void Signal()
    {
        if (_signal.CurrentCount == 0)
        {
            try { _signal.Release(); } catch (SemaphoreFullException) { /* raced with another offer: already signalled */ }
        }
    }

    public bool TryTake(out ScreenPacket? p)
    {
        lock (_gate)
        {
            if (!_q.TryDequeue(out p)) return false;
            if (!p.Text) _frames--;
            return true;
        }
    }

    /// <summary>Completes when something may have been queued since the last wait.</summary>
    public Task WaitAsync(CancellationToken ct) => _signal.WaitAsync(ct);

    private void Enqueue(ScreenPacket p)
    {
        _q.Enqueue(p);
        if (!p.Text) _frames++;
    }

    private void DropFrames()
    {
        var keep = _q.Where(x => x.Text).ToList();
        _q.Clear();
        foreach (var x in keep) _q.Enqueue(x);
        _frames = 0;
    }
}
