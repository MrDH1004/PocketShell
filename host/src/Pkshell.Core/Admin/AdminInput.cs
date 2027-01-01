using System.Buffers.Binary;
using System.Security.Cryptography;

namespace Pkshell.Core.Admin;

/// <summary>
/// Input frames of an admin session: epoch (uint32 BE), sequence (uint32 BE), HMAC-SHA256 over "I" + both + data, data.
/// Every connection of the phone starts a new, higher epoch at sequence 0; within one each number follows the last. So the
/// host in between cannot make, change, repeat or reorder input. Cutting the connection can lose the end of what was typed on it.
/// </summary>
public static class AdminInput
{
    public const int HeaderBytes = 8 + 32;

    public static byte[] Seal(byte[] key, uint epoch, uint seq, ReadOnlySpan<byte> data)
    {
        var f = new byte[HeaderBytes + data.Length];
        BinaryPrimitives.WriteUInt32BigEndian(f, epoch);
        BinaryPrimitives.WriteUInt32BigEndian(f.AsSpan(4), seq);
        Mac(key, f.AsSpan(0, 8), data).CopyTo(f, 8);
        data.CopyTo(f.AsSpan(HeaderBytes));
        return f;
    }

    internal static byte[] Mac(byte[] key, ReadOnlySpan<byte> head, ReadOnlySpan<byte> data)
    {
        using var h = IncrementalHash.CreateHMAC(HashAlgorithmName.SHA256, key);
        h.AppendData("I"u8);
        h.AppendData(head);
        h.AppendData(data);
        return h.GetHashAndReset();
    }
}

/// <summary>Checks the frames of one session (see <see cref="AdminInput"/>).</summary>
public sealed class AdminInputOpener
{
    private readonly byte[] _key;
    private uint _epoch;
    private uint _next;

    public AdminInputOpener(byte[] key) => _key = key;

    /// <summary>The typed bytes, or null when the frame is not the phone's next one.</summary>
    public byte[]? Open(byte[] frame)
    {
        if (frame.Length < AdminInput.HeaderBytes) return null;
        var mac = AdminInput.Mac(_key, frame.AsSpan(0, 8), frame.AsSpan(AdminInput.HeaderBytes));
        if (!CryptographicOperations.FixedTimeEquals(mac, frame.AsSpan(8, 32))) return null;
        uint epoch = BinaryPrimitives.ReadUInt32BigEndian(frame), seq = BinaryPrimitives.ReadUInt32BigEndian(frame.AsSpan(4));
        bool next = epoch == _epoch && _epoch != 0 && seq == _next && seq != 0;
        bool fresh = epoch > _epoch && seq == 0;
        if (!next && !fresh) return null;
        _epoch = epoch;
        _next = seq + 1;
        return frame[AdminInput.HeaderBytes..];
    }
}
