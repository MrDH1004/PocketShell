using System.Text;

namespace Pkshell.Core.Admin;

/// <summary>
/// The command lines the tray runs through UAC, and what their exit codes mean. Nothing from the (user-writable) install
/// folder runs elevated: Windows' cmd.exe copies psh-admin.exe into Program Files, and only that copy runs.
/// </summary>
public static class AdminSetup
{
    public const int Ok = 0, Failed = 1, BadArguments = 2, Declined = 3, OtherUser = 4, OtherUserInstalled = 5, NotElevated = 6, NotInstalled = 7;
    private const string SetupName = "psh-admin-setup.exe";

    public static string Cmd => Path.Combine(Environment.SystemDirectory, "cmd.exe");

    // /D no AutoRun, /E:ON /V:OFF fixed (the defaults come from the registry, also the user's part), /S strips only the outer quotes.
    private static string CmdLine(string commands) => $"/D /E:ON /V:OFF /S /C \"{commands}\"";

    /// <summary>
    /// cmd arguments that copy <paramref name="source"/> to the admin folder and run its setup if the copy has the SHA-256
    /// <paramref name="sha256"/> (checked there, where no program of the user can change it any more). Null when a path cannot be quoted safely.
    /// </summary>
    public static string? InstallArguments(AdminPlace place, string source, string hostExe, string sha256)
    {
        if (sha256.Length != 64 || !sha256.All(char.IsAsciiHexDigit) || !Quotable(source) || !Quotable(place.Dir)) return null;
        var setup = Path.Combine(place.Dir, SetupName);
        return CmdLine($"(if not exist \"{place.Dir}\\\" mkdir \"{place.Dir}\") & copy /b /y \"{source}\" \"{setup}\" >nul && \"{Tool("certutil.exe")}\" -hashfile \"{setup}\" SHA256 | \"{Tool("findstr.exe")}\" /i /x {sha256} >nul && \"{setup}\" install {place.UserSid} {Base64(hostExe)}");
    }

    public static string? UninstallArguments(AdminPlace place) =>
        Quotable(place.Dir) ? CmdLine($"\"{place.Exe}\" uninstall && rd /s /q \"{place.Dir}\"") : null;

    public static string ApproveArguments(string deviceId, string key, string name) => $"approve {deviceId} {key} {Base64(name)}";

    private static string Tool(string name) => Path.Combine(Environment.SystemDirectory, name);

    private static string Base64(string s) => Convert.ToBase64String(Encoding.UTF8.GetBytes(s));

    /// <summary>Inside double quotes cmd still reads %name%, and a quote ends them.</summary>
    private static bool Quotable(string path) => Path.IsPathFullyQualified(path) && !path.StartsWith(@"\\", StringComparison.Ordinal)
        && path.IndexOfAny(['%', '"', '\r', '\n']) < 0;

    public static string Korean(int code) => code switch
    {
        Ok => "완료되었습니다.",
        Declined => "허용하지 않았습니다.",
        OtherUser => "지금 로그인한 계정이 관리자가 아니어서 켤 수 없습니다. 관리자 계정으로 로그인한 PC에서만 쓸 수 있습니다.",
        OtherUserInstalled => "이 PC의 다른 사용자가 이미 켜 두었습니다. 그 계정에서 먼저 끄세요.",
        NotInstalled => "관리자 터미널이 켜져 있지 않습니다.",
        _ => $"실패했습니다 (코드 {code}). 자세한 내용: Program Files\\PocketShellAdmin\\admin.log",
    };
}
