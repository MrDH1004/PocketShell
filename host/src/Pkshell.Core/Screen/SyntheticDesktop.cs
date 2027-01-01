#if REMOTE_TEST
#if !DEBUG
#error REMOTE_TEST replaces the PC's screen, input and clipboard with fakes: Debug builds only, never a release.
#endif
namespace Pkshell.Core.Screen;

/// <summary>
/// Test builds only (<c>dotnet build -p:RemoteTest=true</c>): what the screen stream shows instead of the real desktop,
/// so nothing of the PC's screen is captured. Set by the host's RemoteTest.
/// </summary>
public interface ISyntheticDesktop
{
    IReadOnlyList<MonitorInfo> Monitors { get; }
    /// <summary>Goes up with every change of the picture.</summary>
    long Version { get; }
    /// <summary>Like AcquireNextFrame: returns at once on a change after <paramref name="seen"/>, else false after the time.</summary>
    bool WaitForChange(long seen, int timeoutMs);
    /// <summary>A secure desktop (UAC) is simulated: nothing can be captured.</summary>
    bool Secure { get; }
    (int X, int Y) Pointer { get; }
    string PointerShape { get; }
    /// <summary>BGRA, top-down.</summary>
    void Render(int monitor, uint[] pixels);
}

public static class SyntheticDesktop
{
    public static ISyntheticDesktop Current { get; set; } = null!;
}
#endif
