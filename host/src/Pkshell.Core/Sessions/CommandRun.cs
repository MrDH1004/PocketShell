using System.Globalization;
using System.Text;

namespace Pkshell.Core.Sessions;

/// <summary>
/// Running a command the phone's user confirmed (POST /api/sessions/{id}/run, 0.2.241+): a new session in the folder of
/// the session whose AI wrote it. Like <see cref="BatchRun"/>, the command never becomes part of a command line:
/// PowerShell and Git Bash take it from an environment variable and run it as if typed; cmd has no such way that keeps
/// %, ^ and &amp; (it would read them once more or not at all), so there it is typed.
/// </summary>
public static class CommandRun
{
    internal const string CommandVar = "PKSHELL_RUN_COMMAND";
    internal const string DirVar = "PKSHELL_RUN_DIR";
    public const int MaxLength = 8_000;

    // The variables are gone before it runs: its programs do not inherit them. No double quotes (see ShellLauncher.PwshPromptScript).
    // Dot-sourced parts stay in the global scope, as at the prompt.
    private const string PsScript =
        "Set-Location -LiteralPath $env:" + DirVar + "; " +
        "$global:__pkshellRun = $env:" + CommandVar + "; " +
        "Remove-Item Env:" + CommandVar + ", Env:" + DirVar + "; " +
        "Write-Host ('PS ' + $PWD.ProviderPath + '> ' + $global:__pkshellRun); " +
        "Invoke-Expression $global:__pkshellRun";

    private const string BashCommand =
        "PROMPT_COMMAND=$PKSHELL_PROMPT; __pk=$" + CommandVar + "; unset " + CommandVar + " PKSHELL_PROMPT; " +
        "printf '$ %s\\n' \"$__pk\"; eval \"$__pk\"; unset __pk; eval \"$PROMPT_COMMAND\"";

    /// <summary>The command to run, unchanged. Throws <see cref="BatchRunException"/> for what the phone never sends: hidden or control characters.</summary>
    public static string Check(string? command)
    {
        if (string.IsNullOrWhiteSpace(command)) throw new BatchRunException(400, "명령이 비어 있습니다");
        if (command.Length > MaxLength) throw new BatchRunException(413, $"명령이 너무 깁니다 ({MaxLength}자까지)");
        foreach (var r in command.EnumerateRunes())
            if (r.Value != '\n' && Rune.GetUnicodeCategory(r) is UnicodeCategory.Control or UnicodeCategory.Format or UnicodeCategory.Surrogate
                    or UnicodeCategory.LineSeparator or UnicodeCategory.ParagraphSeparator || r == Rune.ReplacementChar)
                throw new BatchRunException(400, "명령에 보이지 않는 글자가 있습니다");
        return command;
    }

    /// <summary>The shell for <paramref name="shell"/> ("powershell", "cmd", "bash") with <paramref name="command"/> (from <see cref="Check"/>); <c>Typed</c>: what to type into it, null when it runs by itself.</summary>
    public static (ShellLaunch Launch, string? Typed) Launch(string? shell, string command, string? cwd)
    {
        switch (shell)
        {
            case null or "" or "powershell":
            {
                var launch = ShellLauncher.Resolve(null, cwd, PsScript);
                launch.Env[CommandVar] = command;
                launch.Env[DirVar] = launch.WorkingDirectory;
                return (launch, null);
            }
            case "cmd":
                return (ShellLauncher.Resolve("cmd", cwd), command.Replace('\n', '\r') + "\r");
            case "bash":
            {
                ShellLaunch launch;
                try { launch = ShellLauncher.Resolve("bash", cwd); }
                catch (InvalidOperationException) { throw new BatchRunException(409, "PC에 Git Bash가 없습니다"); }
                launch.Env["PKSHELL_PROMPT"] = ShellLauncher.BashPromptCommand;
                launch.Env["PROMPT_COMMAND"] = BashCommand;
                launch.Env[CommandVar] = command;
                return (launch, null);
            }
            default:
                throw new BatchRunException(400, $"모르는 셸입니다: {shell}");
        }
    }
}
