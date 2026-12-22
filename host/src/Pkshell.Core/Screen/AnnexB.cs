namespace Pkshell.Core.Screen;

/// <summary>H.264 Annex-B byte stream helpers (start codes 00 00 01 / 00 00 00 01).</summary>
public static class AnnexB
{
    public const int NalIdr = 5;
    public const int NalSps = 7;
    public const int NalPps = 8;

    /// <summary>NAL units in <paramref name="data"/> as (offset, length) of the payload after each start code.</summary>
    public static List<(int Offset, int Length)> Split(ReadOnlySpan<byte> data)
    {
        var starts = new List<(int Code, int Payload)>();
        for (int i = 0; i + 2 < data.Length; i++)
        {
            if (data[i] != 0 || data[i + 1] != 0) continue;
            if (data[i + 2] == 1) { starts.Add((i, i + 3)); i += 2; }
            else if (data[i + 2] == 0 && i + 3 < data.Length && data[i + 3] == 1) { starts.Add((i, i + 4)); i += 3; }
        }
        var nals = new List<(int, int)>(starts.Count);
        for (int k = 0; k < starts.Count; k++)
        {
            int end = k + 1 < starts.Count ? starts[k + 1].Code : data.Length;
            // Trailing zero bytes before the next start code belong to neither NAL.
            while (end > starts[k].Payload && data[end - 1] == 0 && k + 1 < starts.Count) end--;
            if (end > starts[k].Payload) nals.Add((starts[k].Payload, end - starts[k].Payload));
        }
        return nals;
    }

    /// <summary>nal_unit_type of every NAL unit, in order.</summary>
    public static List<int> NalTypes(ReadOnlySpan<byte> data)
    {
        var types = new List<int>();
        foreach (var (off, _) in Split(data)) types.Add(data[off] & 0x1F);
        return types;
    }

    public static bool Contains(ReadOnlySpan<byte> data, int nalType)
    {
        foreach (var (off, _) in Split(data))
            if ((data[off] & 0x1F) == nalType) return true;
        return false;
    }

    /// <summary>The SPS and PPS units of <paramref name="data"/> (each behind a 4-byte start code); empty when it has none.</summary>
    public static byte[] ParameterSets(ReadOnlySpan<byte> data)
    {
        using var ms = new MemoryStream();
        foreach (var (off, len) in Split(data))
        {
            int t = data[off] & 0x1F;
            if (t is not (NalSps or NalPps)) continue;
            ms.Write(StartCode);
            ms.Write(data.Slice(off, len));
        }
        return ms.ToArray();
    }

    /// <summary>
    /// An IDR access unit that does not carry its SPS/PPS gets <paramref name="parameterSets"/> in front, so every key
    /// frame can start a decoder on its own. Anything else is returned unchanged.
    /// </summary>
    public static byte[] WithParameterSets(byte[] accessUnit, ReadOnlySpan<byte> parameterSets)
    {
        if (parameterSets.IsEmpty || !Contains(accessUnit, NalIdr) || Contains(accessUnit, NalSps)) return accessUnit;
        var result = new byte[parameterSets.Length + accessUnit.Length];
        parameterSets.CopyTo(result);
        accessUnit.CopyTo(result.AsSpan(parameterSets.Length));
        return result;
    }

    private static ReadOnlySpan<byte> StartCode => new byte[] { 0, 0, 0, 1 };
}
