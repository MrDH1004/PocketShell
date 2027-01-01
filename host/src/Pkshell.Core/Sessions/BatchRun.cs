using Pkshell.Core.Files;

namespace Pkshell.Core.Sessions;

/// <summary>The phone may not run this file; <see cref="Status"/> is the HTTP status to answer with.</summary>
public sealed class BatchRunException(int status, string message) : Exception(message)
{
    public int Status { get; } = status;
}

/// <summary>
/// Running a .bat / .cmd file the phone tapped (POST /api/files/run, 0.2.235+): a PowerShell session in the file's folder
/// that runs it through cmd.exe and then stays at its prompt.
///
/// The path never becomes part of a command text. It travels as an environment variable holding the quoted path, and the
/// fixed command is <c>cmd.exe /c %PKSHELL_RUN_FILE%</c>: cmd expands it once, before it parses the line, and does not
/// expand the result again. A Windows file name cannot contain a quote, so inside them &amp; ^ % ! ( ) ; , stay plain
/// characters. Letting PowerShell start the .bat itself is not safe: the path is then part of cmd's line, so
/// <c>x%OS%.bat</c> runs <c>xWindows_NT.bat</c> (measured with Windows PowerShell 5.1).
/// </summary>
public static class BatchRun
{
    internal const string FileVar = "PKSHELL_RUN_FILE";
    internal const string DirVar = "PKSHELL_RUN_DIR";

    // Set-Location again: a PowerShell profile may have gone elsewhere. No double quotes (see ShellLauncher.PwshPromptScript).
    private const string Script =
        "Set-Location -LiteralPath $env:" + DirVar + "; " +
        "& ($env:SystemRoot + '\\System32\\cmd.exe') /v:off /c '%" + FileVar + "%'; " +
        "Remove-Item Env:" + FileVar + ", Env:" + DirVar;

    public static bool IsBatch(string path) =>
        Path.GetExtension(path) is { } e && (e.Equals(".bat", StringComparison.OrdinalIgnoreCase) || e.Equals(".cmd", StringComparison.OrdinalIgnoreCase));

    /// <summary>The file to run: an absolute path by the file browser's rules, .bat / .cmd, existing. Throws <see cref="BatchRunException"/>.</summary>
    public static string Check(string? path)
    {
        var file = ProjectFiles.Normalize(path) ?? throw new BatchRunException(400, "절대 경로가 필요합니다");
        // \\?\ and \\.\ paths (cmd cannot run them) and alternate data streams (a.txt:b.bat) are not files the browser lists.
        if (file.StartsWith(@"\\?\", StringComparison.Ordinal) || file.StartsWith(@"\\.\", StringComparison.Ordinal)
            || file.IndexOf(':', 2) >= 0 || file.Contains('"'))
            throw new BatchRunException(400, $"실행할 수 없는 경로입니다: {file}");
        if (!IsBatch(file)) throw new BatchRunException(400, $"bat, cmd 파일만 실행할 수 있습니다: {Path.GetFileName(file)}");
        if (!File.Exists(file)) throw new BatchRunException(404, $"파일이 없습니다: {file}");
        return file;
    }

    /// <summary>The PowerShell that runs <paramref name="file"/> (from <see cref="Check"/>) and stays open.</summary>
    public static ShellLaunch Launch(string file)
    {
        var dir = Path.GetDirectoryName(file) ?? throw new BatchRunException(400, $"실행할 수 없는 경로입니다: {file}");
        var launch = ShellLauncher.Resolve(null, dir, Script);
        launch.Env[FileVar] = "\"" + file + "\"";
        launch.Env[DirVar] = dir;
        return launch;
    }
}
