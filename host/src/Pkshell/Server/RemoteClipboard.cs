using System.Runtime.InteropServices;
using Pkshell.Core.Screen;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>The PC's text clipboard for PC 화면's two clipboard buttons. OLE clipboard calls need an STA thread. Nothing of the text is logged.</summary>
internal sealed class RemoteClipboard : IRemoteClipboard
{
    public (string Text, string? Error) Get()
    {
        string text = "";
        var error = OnSta(() => text = System.Windows.Forms.Clipboard.ContainsText() ? System.Windows.Forms.Clipboard.GetText() : "");
        return error == null ? (text, null) : ("", error);
    }

    public string? Set(string text) =>
        OnSta(() => System.Windows.Forms.Clipboard.SetDataObject(new System.Windows.Forms.DataObject(System.Windows.Forms.DataFormats.UnicodeText, text),
            copy: true, retryTimes: 5, retryDelay: 100));

    private static string? OnSta(Action action)
    {
        string? error = null;
        var thread = new Thread(() =>
        {
            try { action(); }
            catch (ExternalException ex) { error = $"clipboard is busy: 0x{ex.ErrorCode:X8}"; }
        }) { IsBackground = true, Name = "clipboard-text" };
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        if (!thread.Join(TimeSpan.FromSeconds(3))) error = "clipboard did not respond";
        if (error != null) Log.Warn("screen: " + error);
        return error;
    }
}
