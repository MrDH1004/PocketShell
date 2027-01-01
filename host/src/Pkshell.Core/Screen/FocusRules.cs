namespace Pkshell.Core.Screen;

/// <summary>
/// Whether the PC's focused element takes text, from what UI Automation read (pure: the reads stay in the host).
/// Consoles (conhost, Windows Terminal) always do: their focused element is a Text control without a value pattern.
/// Edit: unless its value is read-only. Document (a web page, a rich editor): only with a writable value; without a
/// value pattern it is unknown. Anything else does not.
/// </summary>
public static class FocusRules
{
    public static bool IsConsole(string? windowClass, string? elementClass) =>
        windowClass is "ConsoleWindowClass" or "CASCADIA_HOSTING_WINDOW_CLASS" or "PseudoConsoleWindow"
        || elementClass is "TermControl";

    /// <param name="controlType">UI Automation control type name without the prefix ("Edit", "Document", ...).</param>
    /// <param name="readOnly">The value pattern's IsReadOnly; null = no value pattern.</param>
    /// <param name="textReadOnly">The text pattern's read-only attribute at the caret; null = no text pattern (or mixed).</param>
    /// <returns>Null = UI Automation alone does not tell: a visible caret decides (Chromium / Electron windows that do
    /// not expose their content show up as a bare pane, yet keep a caret while a text field has the focus).</returns>
    public static bool? Editable(string? windowClass, string? elementClass, string? controlType, bool? readOnly, bool? textReadOnly = null)
    {
        if (IsConsole(windowClass, elementClass)) return true;
        return controlType switch
        {
            "Edit" => readOnly != true,
            "Document" => readOnly is { } ro ? !ro : textReadOnly is { } tro ? !tro : null,
            // A combo box one can type in has a text pattern; a plain drop-down list has none.
            "ComboBox" => readOnly != true && textReadOnly == false,
            // Excel: a selected cell takes typing at once.
            "DataItem" => windowClass == "XLMAIN",
            "Pane" or "Window" or "Custom" or "Group" => null,
            _ => false,
        };
    }
}
