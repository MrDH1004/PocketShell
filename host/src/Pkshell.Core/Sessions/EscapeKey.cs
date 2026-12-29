namespace Pkshell.Core.Sessions;

/// <summary>
/// The ESC key as ConPTY always understands it. Once ConPTY has received one win32-input-mode sequence (any key typed
/// in Windows Terminal through `psh attach`), it takes a lone 0x1b for the start of a sequence and holds it: ESC from
/// the phone or the web then never reached the program, while arrows (complete sequences) did.
/// </summary>
public static class EscapeKey
{
    // ESC [ Vk;Sc;Uc;Kd;Cs;Rc _ : VK_ESCAPE, scan code 1, char 27, key down then key up.
    private static ReadOnlySpan<byte> Press => "\u001b[27;1;27;1;0;1_\u001b[27;1;27;0;0;1_"u8;

    /// <summary>Input made only of ESC keys becomes win32-input-mode key presses; anything else is returned as is.</summary>
    public static ReadOnlySpan<byte> ForConPty(ReadOnlySpan<byte> data)
    {
        if (data.IsEmpty || data.ContainsAnyExcept((byte)0x1b)) return data;
        var keys = new byte[Press.Length * data.Length];
        for (var i = 0; i < data.Length; i++) Press.CopyTo(keys.AsSpan(i * Press.Length));
        return keys;
    }
}
