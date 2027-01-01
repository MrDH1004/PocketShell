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
    [InlineData("ListItem")]
    [InlineData("DataItem")]
    [InlineData(null)]
    public void OtherControlsDoNot(string? type) => Assert.False(FocusRules.Editable("CabinetWClass", "", type, false));

    /// <summary>A Chromium / Electron window that exposes nothing is a bare pane: the caret decides, not the rule.</summary>
    [Theory]
    [InlineData("Pane")]
    [InlineData("Window")]
    [InlineData("Custom")]
    [InlineData("Group")]
    public void ContainersAreLeftToTheCaret(string type) => Assert.Null(FocusRules.Editable("Chrome_WidgetWin_1", "", type, null));

    [Fact]
    public void RichEditorsComboBoxesAndExcelCells()
    {
        Assert.True(FocusRules.Editable("OpusApp", "_WwG", "Document", null, false)); // Word: no value pattern
        Assert.False(FocusRules.Editable("OpusApp", "_WwG", "Document", null, true)); // protected view
        Assert.True(FocusRules.Editable("Chrome_WidgetWin_1", "", "ComboBox", false, false)); // search box with suggestions
        Assert.False(FocusRules.Editable("Chrome_WidgetWin_1", "", "ComboBox", false)); // a plain <select>
        Assert.True(FocusRules.Editable("XLMAIN", "", "DataItem", false));
    }
}
