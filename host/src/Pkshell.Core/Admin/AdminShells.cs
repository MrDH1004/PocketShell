using System.Runtime.InteropServices;
using Microsoft.Win32;
using Pkshell.Core.Sessions;

namespace Pkshell.Core.Admin;

/// <summary>
/// What an admin terminal may start: Windows' own shells by full path, without anything a program without administrator
/// rights could have changed: no profile scripts, no cmd AutoRun, no user PATH or module folders, no user environment.
/// </summary>
/// <remarks>
/// PowerShell 7 is not offered: it always puts Documents\PowerShell\Modules first in its module path (about_PSModulePath,
/// "PowerShell 7 startup") and loads PSReadLine from there by itself, so any program of the user could run code in it.
/// </remarks>
public static class AdminShells
{
    public static readonly string[] Names = { "powershell", "cmd" };

    public sealed record Launch(string Exe, string CommandLine, string Cwd, Dictionary<string, string> Env);

    /// <summary>Null (and why: <see cref="AdminErrors"/>) when the shell or folder is refused.</summary>
    public static Launch? Resolve(string shell, string cwd, out string error, out string? detail)
    {
        detail = null;
        error = AdminErrors.Shell;
        if (!Names.Contains(shell, StringComparer.Ordinal)) return null;
        error = AdminErrors.Folder;
        var folder = Folder(cwd, out detail);
        if (folder == null) return null;
        error = "";
        var env = Environment();
        var sys = System.Environment.SystemDirectory;
        if (shell == "cmd")
        {
            env["PROMPT"] = "$E]9;9;$P$E\\$P$G";
            var cmd = Path.Combine(sys, "cmd.exe");
            return new Launch(cmd, $"\"{cmd}\" /D /K", folder, env); // /D: no AutoRun commands from the registry
        }
        var ps = Path.Combine(sys, @"WindowsPowerShell\v1.0\powershell.exe");
        // The process starts with the Program Files modules only: a PSModulePath with the system folder in it would get
        // Documents\WindowsPowerShell\Modules put before it. The script adds the system folder before the first prompt.
        var script = "$env:PSModulePath += ';' + $PSHOME + '\\Modules'; " + ShellLauncher.PwshPromptScript;
        return new Launch(ps, $"\"{ps}\" -NoLogo -NoProfile -NoExit -Command \"{script}\"", folder, env);
    }

    /// <summary>An existing folder on a local drive in plain "C:\..." form, or null. Empty = the user's profile folder.</summary>
    public static string? Folder(string cwd, out string? why)
    {
        why = cwd;
        if (cwd.Length == 0)
        {
            why = null;
            return System.Environment.GetFolderPath(System.Environment.SpecialFolder.UserProfile);
        }
        if (cwd.Length > 240 || cwd.Length < 3 || !char.IsAsciiLetter(cwd[0]) || cwd[1] != ':' || cwd[2] != '\\') return null;
        if (cwd.AsSpan(2).IndexOfAny("\"/:*?<>|%") >= 0 || cwd.Any(char.IsControl)) return null;
        string full;
        try { full = Path.GetFullPath(cwd); }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException) { return null; }
        // Only the spelling that was signed: no "..", trailing dots or spaces that Windows would quietly change.
        if (!string.Equals(full.TrimEnd('\\'), cwd.TrimEnd('\\'), StringComparison.Ordinal)) return null;
        if (new DriveInfo(full[..1]).DriveType is not (DriveType.Fixed or DriveType.Removable)) return null;
        if (!Directory.Exists(full)) return null;
        why = null;
        return full;
    }

    /// <summary>The machine's environment (HKLM, written by administrators) plus who the user is; nothing from HKCU or a caller.</summary>
    public static Dictionary<string, string> Environment()
    {
        string Dir(System.Environment.SpecialFolder f) => System.Environment.GetFolderPath(f);
        var env = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        var windir = WindowsDir();
        env["SystemRoot"] = windir;
        env["SystemDrive"] = windir[..2];
        env["ProgramFiles"] = Dir(System.Environment.SpecialFolder.ProgramFiles);
        env["ProgramW6432"] = env["ProgramFiles"];
        env["ProgramFiles(x86)"] = Dir(System.Environment.SpecialFolder.ProgramFilesX86);
        env["CommonProgramFiles"] = Dir(System.Environment.SpecialFolder.CommonProgramFiles);
        env["CommonProgramW6432"] = env["CommonProgramFiles"];
        env["CommonProgramFiles(x86)"] = Dir(System.Environment.SpecialFolder.CommonProgramFilesX86);
        env["ProgramData"] = Dir(System.Environment.SpecialFolder.CommonApplicationData);
        env["ALLUSERSPROFILE"] = env["ProgramData"];

        using (var k = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Control\Session Manager\Environment"))
        {
            if (k != null)
                foreach (var name in k.GetValueNames())
                    if (name.Length > 0 && k.GetValue(name, null, RegistryValueOptions.DoNotExpandEnvironmentNames) is string v)
                        env[name] = Expand(v, env);
        }
        // Names whose order in the registry left a %reference% open.
        foreach (var name in env.Keys.ToList()) env[name] = Expand(env[name], env);

        var profile = Dir(System.Environment.SpecialFolder.UserProfile);
        env["USERPROFILE"] = profile;
        env["HOMEDRIVE"] = profile.Length > 2 ? profile[..2] : windir[..2];
        env["HOMEPATH"] = profile.Length > 2 ? profile[2..] : "\\";
        env["APPDATA"] = Dir(System.Environment.SpecialFolder.ApplicationData);
        env["LOCALAPPDATA"] = Dir(System.Environment.SpecialFolder.LocalApplicationData);
        env["USERNAME"] = System.Environment.UserName;
        env["USERDOMAIN"] = System.Environment.UserDomainName;
        env["COMPUTERNAME"] = System.Environment.MachineName;
        env["PUBLIC"] = Path.Combine(Path.GetDirectoryName(profile) ?? windir[..3], "Public");
        env["PSModulePath"] = Path.Combine(env["ProgramFiles"], @"WindowsPowerShell\Modules");
        // cmd: a program in the start folder does not run in place of a Windows command (".\name" still works).
        env["NoDefaultCurrentDirectoryInExePath"] = "1";
        return env;
    }

    private static string Expand(string v, Dictionary<string, string> env)
    {
        foreach (var (name, value) in env)
            if (v.Contains('%')) v = v.Replace("%" + name + "%", value.Contains('%') ? "%" + name + "%" : value, StringComparison.OrdinalIgnoreCase);
        return v;
    }

    private static string WindowsDir()
    {
        // Not %windir% / %SystemRoot%: a user environment variable of that name would win.
        var sb = new char[260];
        uint n = GetSystemWindowsDirectory(sb, 260);
        if (n is 0 or >= 260) throw new InvalidOperationException("GetSystemWindowsDirectory failed");
        return new string(sb, 0, (int)n);
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, EntryPoint = "GetSystemWindowsDirectoryW", SetLastError = true)]
    private static extern uint GetSystemWindowsDirectory([Out] char[] lpBuffer, uint uSize);
}
