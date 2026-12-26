using Pkshell.Core.Screen;

namespace Pkshell.Tests;

public class FocusRulesTests
{
    [Theory]
    [InlineData("CASCADIA_HOSTING_WINDOW_CLASS", "TermControl", "Text")] // Windows Terminal ("번호:" prompt)
    [InlineData("ConsoleWindowClass", null, "Pane")]                    // conhost
    [InlineData("PseudoConsoleWindow", null, null)]
    [InlineData("SomeHost", "TermControl", "Text")]                     // a terminal control hosted elsewhere
    public void ConsolesTakeText(string window, string? element, string? type) =>
        Assert.True(FocusRules.Editable(window, element, type, null));

    [Fact]
    public void EditTakesTextUnlessReadOnly()
    {
        Assert.True(FocusRules.Editable("Chrome_WidgetWin_1", "", "Edit", false)); // web <input>
        Assert.True(FocusRules.Editable("Notepad", "RichEditD2DPT", "Edit", null)); // no value pattern
        Assert.False(FocusRules.Editable("Chrome_WidgetWin_1", "", "Edit", true));
    }

    [Fact]
    public void DocumentOnlyWithAWritableValue()
    {
        Assert.False(FocusRules.Editable("Chrome_WidgetWin_1", "", "Document", true)); // a web page itself
        Assert.True(FocusRules.Editable("Chrome_WidgetWin_1", "", "Document", false)); // contenteditable
        Assert.Null(FocusRules.Editable("Chrome_WidgetWin_1", "", "Document", null));
    }

    [Theory]
    [InlineData("Button")]
    [InlineData("Text")]
    [InlineData("Pane")]
    [InlineData(null)]
    public void OtherControlsDoNot(string? type) => Assert.False(FocusRules.Editable("CabinetWClass", "", type, false));
}
