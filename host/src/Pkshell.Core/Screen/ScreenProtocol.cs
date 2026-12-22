using System.Buffers.Binary;

namespace Pkshell.Core.Screen;

/// <summary>
/// Wire format of the PC screen stream (<c>/ws/screen</c>, view only). Each binary WebSocket message is one H.264
/// access unit in Annex-B form behind a 16-byte big-endian header:
/// <code>
/// 0     u8   version (1)
/// 1     u8   flags: 1 = key frame (IDR), 2 = carries SPS/PPS
/// 2-3   u16  width  (coded picture, pixels)
/// 4-5   u16  height
/// 6-7   u16  reserved (0)
/// 8-15  i64  capture time, microseconds (host clock, only differences matter)
/// </code>
/// Text messages are small JSON control messages: host → phone <c>{"type":"hello",...}</c> / <c>{"type":"state",...}</c>,
/// phone → host <c>{"type":"keyframe"}</c>.
/// </summary>
public static class ScreenProtocol
{
    public const int HeaderSize = 16;
    public const byte Version = 1;
    public const byte FlagKey = 1;
    public const byte FlagConfig = 2;

    /// <summary>Default and allowed range of the long side of the streamed picture.</summary>
    public const int DefaultMaxSize = 1920;
    public const int MinMaxSize = 320;
    public const int MaxMaxSize = 3840;
    public const int DefaultFps = 30;
    public const int DefaultBitrate = 3_000_000;

    public readonly record struct FrameHeader(bool Key, bool Config, int Width, int Height, long TimestampUs);

    public static void WriteHeader(Span<byte> dst, FrameHeader h)
    {
        if (dst.Length < HeaderSize) throw new ArgumentException("header buffer too small", nameof(dst));
        dst[0] = Version;
        dst[1] = (byte)((h.Key ? FlagKey : 0) | (h.Config ? FlagConfig : 0));
        BinaryPrimitives.WriteUInt16BigEndian(dst[2..], checked((ushort)h.Width));
        BinaryPrimitives.WriteUInt16BigEndian(dst[4..], checked((ushort)h.Height));
        BinaryPrimitives.WriteUInt16BigEndian(dst[6..], 0);
        BinaryPrimitives.WriteInt64BigEndian(dst[8..], h.TimestampUs);
    }

    /// <summary>False when <paramref name="src"/> is shorter than a header or has another version.</summary>
    public static bool TryReadHeader(ReadOnlySpan<byte> src, out FrameHeader h)
    {
        h = default;
        if (src.Length < HeaderSize || src[0] != Version) return false;
        h = new FrameHeader(
            (src[1] & FlagKey) != 0,
            (src[1] & FlagConfig) != 0,
            BinaryPrimitives.ReadUInt16BigEndian(src[2..]),
            BinaryPrimitives.ReadUInt16BigEndian(src[4..]),
            BinaryPrimitives.ReadInt64BigEndian(src[8..]));
        return true;
    }

    /// <summary>Header + Annex-B access unit, ready to send as one binary message.</summary>
    public static byte[] Pack(FrameHeader h, ReadOnlySpan<byte> accessUnit)
    {
        var msg = new byte[HeaderSize + accessUnit.Length];
        WriteHeader(msg, h);
        accessUnit.CopyTo(msg.AsSpan(HeaderSize));
        return msg;
    }

    /// <summary>
    /// Output size for a <paramref name="w"/>x<paramref name="h"/> desktop with the long side at most
    /// <paramref name="maxLong"/>, aspect kept, both even (NV12 / H.264 4:2:0 need even sizes).
    /// </summary>
    public static (int W, int H) FitSize(int w, int h, int maxLong)
    {
        if (w <= 0 || h <= 0) throw new ArgumentOutOfRangeException(nameof(w), "empty desktop");
        maxLong = Math.Clamp(maxLong, MinMaxSize, MaxMaxSize);
        double scale = Math.Min(1.0, (double)maxLong / Math.Max(w, h));
        int ow = Math.Max(2, (int)Math.Round(w * scale) & ~1);
        int oh = Math.Max(2, (int)Math.Round(h * scale) & ~1);
        return (ow, oh);
    }
}
