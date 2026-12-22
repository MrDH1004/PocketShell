using System.Text;
using Pkshell.Core.Native;

namespace Pkshell.Core.External;

/// <summary>console-reader → server payload: 2-byte LE cols + 2-byte LE rows of the console window, then the VT frame.</summary>
public static class ReaderFrame
{
    public const int HeaderSize = 4;

    public static byte[] Encode(int cols, int rows, byte[] vt)
    {
        var payload = new byte[HeaderSize + vt.Length];
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16LittleEndian(payload.AsSpan(0, 2), (ushort)cols);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16LittleEndian(payload.AsSpan(2, 2), (ushort)rows);
        vt.CopyTo(payload, HeaderSize);
        return payload;
    }

    /// <summary>Splits a payload; false if it is shorter than the header or the size is zero.</summary>
    public static bool TryDecode(byte[] payload, out int cols, out int rows, out byte[] vt)
    {
        cols = rows = 0;
        vt = Array.Empty<byte>();
        if (payload.Length < HeaderSize) return false;
        cols = System.Buffers.Binary.BinaryPrimitives.ReadUInt16LittleEndian(payload.AsSpan(0, 2));
        rows = System.Buffers.Binary.BinaryPrimitives.ReadUInt16LittleEndian(payload.AsSpan(2, 2));
        if (cols == 0 || rows == 0) return false;
        vt = payload.AsSpan(HeaderSize).ToArray();
        return true;
    }
}

/// <summary>Converts console cell attributes to 16-color SGR and builds full-screen VT frames (DESIGN §5/§6).</summary>
public static class VtFrame
{
    public static int FgCode(ushort attr)
    {
        int idx = ((attr & Win32.FOREGROUND_RED) != 0 ? 1 : 0) | ((attr & Win32.FOREGROUND_GREEN) != 0 ? 2 : 0) | ((attr & Win32.FOREGROUND_BLUE) != 0 ? 4 : 0);
        return ((attr & Win32.FOREGROUND_INTENSITY) != 0 ? 90 : 30) + idx;
    }

    public static int BgCode(ushort attr)
    {
        int idx = ((attr & Win32.BACKGROUND_RED) != 0 ? 1 : 0) | ((attr & Win32.BACKGROUND_GREEN) != 0 ? 2 : 0) | ((attr & Win32.BACKGROUND_BLUE) != 0 ? 4 : 0);
        return ((attr & Win32.BACKGROUND_INTENSITY) != 0 ? 100 : 40) + idx;
    }

    /// <summary>Full SGR for an attribute, e.g. "\x1b[0;97;44;4m".</summary>
    public static string AttrToSgr(ushort attr)
    {
        var sb = new StringBuilder("\x1b[0;");
        sb.Append(FgCode(attr)).Append(';').Append(BgCode(attr));
        if ((attr & Win32.COMMON_LVB_UNDERSCORE) != 0) sb.Append(";4");
        if ((attr & Win32.COMMON_LVB_REVERSE_VIDEO) != 0) sb.Append(";7");
        sb.Append('m');
        return sb.ToString();
    }

    private const ushort ColorMask = 0x00FF | Win32.COMMON_LVB_UNDERSCORE | Win32.COMMON_LVB_REVERSE_VIDEO;

    private const char PromptChar = '❯'; // ❯ (Claude Code input prompt)
    private const char AsciiPrompt = '>';
    private const ushort DefaultColor = 0x07; // white on black
    private const ushort GrayColor = 0x08;    // bright black on black → SGR 90

    /// <summary>
    /// Claude Code draws its suggested prompt in faint (SGR 2), which legacy console attributes cannot express: it reads
    /// back as plain 0x07, the same as typed text. The suggestion is only shown while the input is empty, i.e. the
    /// cursor sits right after "❯ " (or "> ") with text to its right; typed text puts the cursor at its end. In that state the
    /// default-colored cells from the cursor to the input box's bottom border (a row starting with '─') are turned gray.
    /// </summary>
    public static void GrayPromptPlaceholder(char[] chars, ushort[] attrs, int width, int height, int cursorX, int cursorY)
    {
        if (cursorY < 0 || cursorY >= height || cursorX < 2 || cursorX >= width) return;
        int row = cursorY * width;
        char gap = chars[row + cursorX - 1];
        if (gap != ' ' && gap != '\u00a0') return; // Claude Code uses NBSP
        char prompt = chars[row + cursorX - 2];
        // Claude Code draws "❯ ", or "> " in some states (e.g. queued messages). An ASCII '>' only counts at the start
        // of a row right under the input box's top border ('─'), so a shell prompt like "PS C:\> " is left alone.
        bool claudeBox = prompt == AsciiPrompt && cursorX == 2 && cursorY > 0 && chars[row - width] == '─';
        if (prompt != PromptChar && !claudeBox) return;
        for (int y = cursorY; y < height; y++)
        {
            int start = y * width;
            if (y > cursorY && chars[start] == '─') break; // ─ bottom border of the input box
            for (int x = y == cursorY ? cursorX : 0; x < width; x++)
            {
                int i = start + x;
                if ((attrs[i] & 0x00FF) == DefaultColor) attrs[i] = (ushort)((attrs[i] & 0xFF00) | GrayColor);
            }
        }
    }

    private const ushort UserMessageBg = 0x80; // BACKGROUND_INTENSITY alone → SGR 100 (dark gray)

    /// <summary>
    /// Claude Code shows the user's own messages on a gray background, which legacy console attributes lose (it reads
    /// back as black), so on the phone they look like the answer text. They still differ in one way: the message text
    /// is bright white (0x0F) after "❯ ", while answers are 0x07. Such a row, and the rows under it whose text starts in
    /// the same column (also bright white), get the gray background back from the prompt to their last non-blank cell.
    /// </summary>
    public static void ShadeUserMessages(char[] chars, ushort[] attrs, int width, int height)
    {
        int textCol = -1; // column where the current message's text starts; -1 = not inside a message
        for (int y = 0; y < height; y++)
        {
            int row = y * width;
            int first = 0;
            while (first < width && IsBlank(chars[row + first])) first++;
            int start;
            if (first + 2 < width && chars[row + first] == PromptChar && IsBlank(chars[row + first + 1]) && IsBright(row + first + 2))
            {
                start = first;
                textCol = first + 2;
            }
            else if (textCol >= 0 && first == textCol && first < width && IsBright(row + first))
                start = first;
            else
            {
                textCol = -1;
                continue;
            }
            int end = width;
            while (end > start && IsBlank(chars[row + end - 1])) end--;
            for (int x = start; x < end; x++) attrs[row + x] = (ushort)((attrs[row + x] & 0xFF0F) | UserMessageBg);
        }

        bool IsBright(int i) => !IsBlank(chars[i]) && (attrs[i] & 0x00FF) == 0x0F;
    }

    private static bool IsBlank(char c) => c == ' ' || c == '\0' || c == '\u00a0';

    /// <summary>
    /// Frame = ESC[?25l ESC[H, then per row: position, SGR runs + text, ESC[0m ESC[K; then cursor ESC[r;cH and ESC[?25h.
    /// <paramref name="cursorX"/>/<paramref name="cursorY"/> are 0-based relative to the window; cursor is hidden if outside.
    /// </summary>
    public static byte[] Build(char[] chars, ushort[] attrs, int width, int height, int cursorX, int cursorY)
    {
        var sb = new StringBuilder(width * height + 64);
        sb.Append("\x1b[?25l\x1b[H");
        for (int y = 0; y < height; y++)
        {
            int rowStart = y * width;
            // Trim trailing blank cells on black background without underline/reverse; ESC[K clears the rest.
            int end = width;
            while (end > 0)
            {
                int i = rowStart + end - 1;
                ushort a = attrs[i];
                bool blank = (chars[i] == ' ' || chars[i] == '\0') && (a & 0x00F0) == 0 && (a & (Win32.COMMON_LVB_UNDERSCORE | Win32.COMMON_LVB_REVERSE_VIDEO)) == 0;
                if (!blank) break;
                end--;
            }
            sb.Append("\x1b[").Append(y + 1).Append(";1H");
            int current = -1;
            for (int x = 0; x < end; x++)
            {
                int i = rowStart + x;
                ushort a = attrs[i];
                if ((a & Win32.COMMON_LVB_TRAILING_BYTE) != 0) continue; // second half of a wide char
                int colorAttr = a & ColorMask;
                if (colorAttr != current)
                {
                    sb.Append(AttrToSgr((ushort)colorAttr));
                    current = colorAttr;
                }
                char ch = chars[i];
                sb.Append(ch == '\0' || char.IsControl(ch) ? ' ' : ch);
            }
            sb.Append("\x1b[0m\x1b[K");
        }
        if (cursorX >= 0 && cursorY >= 0 && cursorX < width && cursorY < height)
            sb.Append("\x1b[").Append(cursorY + 1).Append(';').Append(cursorX + 1).Append('H').Append("\x1b[?25h");
        return Encoding.UTF8.GetBytes(sb.ToString());
    }
}
