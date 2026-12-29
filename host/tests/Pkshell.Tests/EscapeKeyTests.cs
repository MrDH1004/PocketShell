using System.Text;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

/// <summary>ESC from the phone keeps working after a key typed in the PC window (real ConPTY).</summary>
public class EscapeKeyTests
{
    [Fact]
    public async Task EscReachesTheProgramAfterAWin32EncodedKey()
    {
        var root = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "pkshell-esc-" + Guid.NewGuid().ToString("N"))).FullName;
        using var s = HostSession.Start(root, ShellLauncher.Resolve("powershell", root), "t", 80, 25, null, null);
        async Task Shows(string mark)
        {
            for (int i = 0; i < 100 && !s.ScreenText().Contains(mark, StringComparison.Ordinal); i++) await Task.Delay(100);
            Assert.Contains(mark, s.ScreenText());
        }
        try
        {
            s.WriteInput("$n=0; 'REA'+'DY'; while($true){ $k=[Console]::ReadKey($true).Key; $n++; \"key$n=$k\" }\r"u8);
            await Shows("READY");
            var phone = s.Attach("android", 80, 25);
            var pc = s.Attach("cli", 80, 25);
            s.WriteInputFrom(phone.Client, "\u001b"u8);
            await Shows("key1=Escape");
            // Windows Terminal encodes each key like this once the program's output asked for mode ?9001.
            s.WriteInputFrom(pc.Client, "\u001b[65;30;97;1;0;1_\u001b[65;30;97;0;0;1_"u8);
            await Shows("key2=A");
            s.WriteInputFrom(phone.Client, "\u001b"u8);
            await Shows("key3=Escape");
            s.WriteInputFrom(phone.Client, "\u001b[B"u8);
            await Shows("key4=DownArrow");
            s.WriteInputFrom(phone.Client, "\u001b\u001b"u8); // ALT + ESC on the key bar
            await Shows("key6=Escape");
        }
        finally
        {
            s.Kill();
        }
    }

    [Theory]
    [InlineData("\u001b[A")]
    [InlineData("\u001bv")]
    [InlineData("a\u001b")]
    [InlineData("a")]
    [InlineData("")]
    public void OtherInputIsUntouched(string text)
    {
        var data = Encoding.UTF8.GetBytes(text);
        Assert.Equal(data, EscapeKey.ForConPty(data).ToArray());
    }
}
