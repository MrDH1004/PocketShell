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
    public static bool? Editable(string? windowClass, string? elementClass, string? controlType, bool? readOnly)
    {
        if (IsConsole(windowClass, elementClass)) return true;
        return controlType switch
        {
            "Edit" => readOnly != true,
            "Document" => readOnly is { } ro ? !ro : null,
            _ => false,
        };
    }
}
