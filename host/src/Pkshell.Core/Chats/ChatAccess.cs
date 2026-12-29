using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Win32.SafeHandles;

namespace Pkshell.Core.Chats;

public enum ChatVerdict { Allow, Ask, Deny }

/// <summary>What a tool call may do. <see cref="WritePath"/>: the real path of the file it is about to write.
/// <see cref="Input"/>: what to run instead of the input as given.</summary>
public sealed record ChatDecision(ChatVerdict Verdict, string? Reason = null, string? WritePath = null, JsonNode? Input = null);

/// <summary>Places on this PC the rules name by location; everything else is told by folder and file names.</summary>
public sealed record ChatPlaces(IReadOnlyList<string> RunsLater, IReadOnlyList<string> Credentials, IReadOnlyList<string> PocketShell, IReadOnlyList<string> PathDirs)
{
    /// <param name="own">PocketShell's data and install folders and the chats root.</param>
    public static ChatPlaces ForThisPc(IEnumerable<string> own)
    {
        string F(Environment.SpecialFolder f, params string[] rest)
        {
            var root = Environment.GetFolderPath(f);
            return root.Length == 0 ? "" : Path.Combine([root, .. rest]);
        }
        const Environment.SpecialFolder roaming = Environment.SpecialFolder.ApplicationData, local = Environment.SpecialFolder.LocalApplicationData;
        List<string> Clean(IEnumerable<string?> dirs) => dirs.Where(d => !string.IsNullOrWhiteSpace(d) && Path.IsPathFullyQualified(d))
            .Select(d => ChatPaths.Real(d!) ?? Path.GetFullPath(d!)).Select(d => d.TrimEnd('\\')).Distinct(StringComparer.OrdinalIgnoreCase).ToList();
        return new ChatPlaces(
            Clean([
                F(Environment.SpecialFolder.Startup), F(Environment.SpecialFolder.CommonStartup), F(Environment.SpecialFolder.Windows),
                F(Environment.SpecialFolder.ProgramFiles), F(Environment.SpecialFolder.ProgramFilesX86), F(local, "Programs"),
                F(Environment.SpecialFolder.MyDocuments, "PowerShell"), F(Environment.SpecialFolder.MyDocuments, "WindowsPowerShell"),
                F(roaming, "Claude"), F(Environment.SpecialFolder.CommonApplicationData, "ClaudeCode"),
                Environment.GetEnvironmentVariable("CLAUDE_CONFIG_DIR"), Environment.GetEnvironmentVariable("CODEX_HOME"),
            ]),
            Clean([
                F(Environment.SpecialFolder.UserProfile, ".ssh"), F(Environment.SpecialFolder.UserProfile, ".claude"), F(Environment.SpecialFolder.UserProfile, ".codex"),
                F(roaming, "gcloud"), F(roaming, "GitHub CLI"),
                F(roaming, "Microsoft", "Credentials"), F(roaming, "Microsoft", "Protect"), F(roaming, "Microsoft", "Crypto"), F(roaming, "Microsoft", "Vault"),
                F(local, "Microsoft", "Credentials"), F(local, "Microsoft", "Vault"),
                F(local, "Google", "Chrome", "User Data"), F(local, "Microsoft", "Edge", "User Data"), F(local, "Naver", "Naver Whale", "User Data"),
                F(local, "BraveSoftware", "Brave-Browser", "User Data"), F(local, "Vivaldi", "User Data"), F(roaming, "Opera Software"), F(roaming, "Mozilla", "Firefox"),
            ]),
            Clean(own),
            Clean((Environment.GetEnvironmentVariable("PATH") ?? "").Split(';')));
    }
}

/// <summary>Where a path really leads.</summary>
public static class ChatPaths
{
    /// <summary>
    /// The real path: '..', 8.3 names, junctions and links resolved for the part that exists. Null for anything whose place
    /// cannot be told for sure: network and device paths, alternate streams ("a.txt:x"), links that lead nowhere, no access.
    /// </summary>
    public static string? Real(string path)
    {
        try
        {
            var full = Path.GetFullPath(path);
            if (full.Length < 3 || full[1] != ':' || full.IndexOf(':', 2) >= 0) return null;
            var at = full.TrimEnd('\\') is { Length: > 2 } t ? t : full;
            var missing = new Stack<string>();
            while (!Exists(at))
            {
                missing.Push(Path.GetFileName(at).TrimEnd('.', ' ')); // Windows drops these when it creates the file
                if (Path.GetDirectoryName(at) is not { } up) return null;
                at = up;
            }
            if (Final(at) is not { } real) return null;
            foreach (var m in missing) real = Path.Combine(real, m);
            return real;
        }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or IOException or UnauthorizedAccessException) { return null; }
    }

    private static bool Exists(string path)
    {
        try { File.GetAttributes(path); return true; }
        catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException) { return false; }
    }

    private static string? Final(string path)
    {
        const uint shareAll = 7, openExisting = 3, backupSemantics = 0x02000000;
        using var h = CreateFileW(path, 0, shareAll, 0, openExisting, backupSemantics, 0);
        if (h.IsInvalid) return null;
        var sb = new StringBuilder(1024);
        var n = GetFinalPathNameByHandleW(h, sb, (uint)sb.Capacity, 0);
        if (n > sb.Capacity)
        {
            sb.Capacity = (int)n;
            n = GetFinalPathNameByHandleW(h, sb, (uint)sb.Capacity, 0);
        }
        const string prefix = @"\\?\";
        var s = sb.ToString();
        if (n == 0 || n > sb.Capacity || !s.StartsWith(prefix, StringComparison.Ordinal) || s.Length < 7 || s[5] != ':') return null; // \\?\UNC\...: on another PC
        return s[prefix.Length..];
    }

    /// <summary><paramref name="path"/> is <paramref name="dir"/> or inside it.</summary>
    public static bool In(string path, string dir) =>
        path.StartsWith(dir, StringComparison.OrdinalIgnoreCase) && (path.Length == dir.Length || path[dir.Length] == '\\' || dir.EndsWith('\\'));

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern SafeFileHandle CreateFileW(string name, uint access, uint share, nint security, uint disposition, uint flags, nint template);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern uint GetFinalPathNameByHandleW(SafeFileHandle file, StringBuilder path, uint length, uint flags);
}

/// <summary>
/// The rules for a Claude chat (DESIGN §16.2): files anywhere are read, created and edited without asking; commands ask, and so
/// do writes to places that run later and reads of credential stores. The project's copy and chat.json are never written.
/// A path whose real place cannot be told is asked about too.
/// </summary>
public sealed class ChatAccess
{
    private readonly string _folder;
    private readonly ChatPlaces _places;

    public ChatAccess(string chatFolder, ChatPlaces places)
    {
        _folder = ChatPaths.Real(chatFolder) ?? Path.GetFullPath(chatFolder);
        _places = places;
    }

    // Folder names that hold what a tool runs or is configured by, wherever they are.
    private static readonly HashSet<string> RunFolders = new(StringComparer.OrdinalIgnoreCase)
    {
        ".git", ".githooks", ".husky", ".claude", ".codex", ".agents", ".cursor", ".vscode",
    };
    private static readonly HashSet<string> RunFiles = new(StringComparer.OrdinalIgnoreCase)
    {
        ".mcp.json", ".claude.json", ".gitconfig", ".bashrc", ".bash_profile", ".bash_login", ".bash_logout", ".profile",
        ".zshrc", ".zprofile", ".zshenv", ".npmrc", ".wslconfig",
    };
    private static readonly HashSet<string> SecretFolders = new(StringComparer.OrdinalIgnoreCase)
    {
        ".ssh", ".gnupg", ".aws", ".azure", ".kube", ".docker",
    };
    private static readonly HashSet<string> SecretFiles = new(StringComparer.OrdinalIgnoreCase)
    {
        ".credentials.json", ".claude.json", ".git-credentials", ".netrc", "_netrc", ".npmrc", ".pypirc", "local.token",
        "Login Data", "Login Data For Account", "Cookies", "Web Data", "Local State", "logins.json", "key4.db", "cookies.sqlite",
        "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa",
    };
    private static readonly HashSet<string> SecretExts = new(StringComparer.OrdinalIgnoreCase)
    {
        ".pem", ".key", ".ppk", ".pfx", ".p12", ".kdbx", ".jks", ".keystore",
    };

    /// <param name="cwd">The working folder of the call (an approved "cd" stays): relative paths start there.</param>
    public ChatDecision Decide(string tool, JsonElement input, string? cwd = null)
    {
        if (string.IsNullOrEmpty(cwd) || !Path.IsPathFullyQualified(cwd)) cwd = _folder;
        switch (tool)
        {
            case "Read":
                return Read(input.Str("file_path"), cwd);
            case "Write" or "Edit":
                return Write(input.Str("file_path"), cwd);
            case "Grep":
                return Search(input, cwd);
            case "Glob" or "WebSearch" or "WebFetch":
                return new(ChatVerdict.Allow);
            case "PowerShell":
                return new(ChatVerdict.Ask);
            default:
                return new(ChatVerdict.Deny, "This tool is not available in this chat.");
        }
    }

    private const string Unclear = "실제 위치를 확인할 수 없는 경로";

    private ChatDecision Read(string? path, string cwd)
    {
        if (Resolve(path, cwd) is not { } p) return new(ChatVerdict.Ask, Unclear);
        return p.Any(Secret) ? new(ChatVerdict.Ask, "로그인 정보·키가 있는 위치") : new(ChatVerdict.Allow);
    }

    /// <summary>
    /// A content search shows lines of every file below its folder: one that covers a credential store of this PC asks.
    /// Credential files elsewhere below it (told by name) are left out of the search.
    /// </summary>
    private ChatDecision Search(JsonElement input, string cwd)
    {
        var path = input.Str("path");
        if (Resolve(string.IsNullOrEmpty(path) ? cwd : path, cwd) is not { } p) return new(ChatVerdict.Ask, Unclear);
        var covers = _places.Credentials.Concat(_places.PocketShell.Where(d => !ChatPaths.In(_folder, d))).Any(c => p.Any(x => ChatPaths.In(c, x)));
        if (covers || p.Any(Secret)) return new(ChatVerdict.Ask, "검색 범위에 로그인 정보·키가 있는 위치가 들어감");
        var changed = JsonObject.Create(input)!;
        changed["glob"] = (input.Str("glob") + " " + NoSecrets).Trim(); // ripgrep: the last glob that matches decides
        return new(ChatVerdict.Allow, Input: changed);
    }

    /// <summary>"!name" for every credential folder, file and extension, in any case; '?' stands for a space (it separates globs).</summary>
    internal static readonly string NoSecrets = string.Join(' ', SecretFolders.Concat(SecretFiles).Concat(SecretExts.Select(e => "*" + e)).Append("auth.json")
        .Select(n => "!" + string.Concat(n.Select(c => c == ' ' ? "?" : char.IsAsciiLetter(c) ? $"[{char.ToLowerInvariant(c)}{char.ToUpperInvariant(c)}]" : c.ToString()))));

    private ChatDecision Write(string? path, string cwd)
    {
        if (Resolve(path, cwd) is not { } p) return new(ChatVerdict.Ask, Unclear);
        var real = p[^1];
        if (p.Any(x => ChatPaths.In(x, Path.Combine(_folder, ChatProjects.MirrorDir))))
            return new(ChatVerdict.Deny, "Project reference files are read-only copies. Save a changed version under files/ instead.");
        if (p.Any(x => ChatPaths.In(x, Path.Combine(_folder, ChatStore.FileName)))) return new(ChatVerdict.Deny, "This file is the app's own record of the chat.");
        string? why =
            p.Any(Secret) ? "로그인 정보·키가 있는 위치"
            : p.Any(x => _places.PocketShell.Any(d => ChatPaths.In(x, d)) && !ChatPaths.In(x, _folder)) ? "PocketShell의 데이터·설치 폴더"
            : p.Any(RunsLater) ? "나중에 자동으로 실행되거나 도구 설정으로 쓰이는 위치"
            : null;
        return new(why == null ? ChatVerdict.Allow : ChatVerdict.Ask, why, real);
    }

    /// <summary>The path as written (made absolute) and where it really leads; null when that cannot be told.</summary>
    private static string[]? Resolve(string? path, string cwd)
    {
        if (string.IsNullOrWhiteSpace(path)) return null;
        // Spellings the CLI understands: "~/x" and "/c/x". Any other path from the current drive's root is unclear.
        if (path == "~" || path.StartsWith("~/", StringComparison.Ordinal) || path.StartsWith("~\\", StringComparison.Ordinal))
            path = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile) + "\\" + path[1..];
        else if (path[0] == '/' && path.Length >= 2 && char.IsAsciiLetter(path[1]) && (path.Length == 2 || path[2] == '/')) path = path[1] + ":\\" + path[2..];
        else if (path[0] is '/' or '\\') return null;
        try
        {
            var full = Path.GetFullPath(path, cwd);
            return ChatPaths.Real(full) is { } real ? [full, real] : null;
        }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or IOException) { return null; }
    }

    private bool Secret(string path)
    {
        var parts = path.Split('\\');
        var name = parts[^1];
        return parts.Any(SecretFolders.Contains) || SecretFiles.Contains(name) || SecretExts.Contains(Path.GetExtension(name))
            || (parts.Contains(".codex", StringComparer.OrdinalIgnoreCase) && name.Equals("auth.json", StringComparison.OrdinalIgnoreCase))
            // .claude and .codex are listed for searches; single files in them (settings, notes) may be read.
            || _places.Credentials.Any(d => ChatPaths.In(path, d) && !RunFolders.Contains(Path.GetFileName(d)))
            // PocketShell's data folder holds its tokens; the chats are the user's own.
            || _places.PocketShell.Any(d => ChatPaths.In(path, d) && !ChatPaths.In(_folder, d));
    }

    private bool RunsLater(string path)
    {
        var parts = path.Split('\\');
        var name = parts[^1];
        return parts.Any(RunFolders.Contains) || RunFiles.Contains(name) || name.EndsWith("profile.ps1", StringComparison.OrdinalIgnoreCase)
            || _places.RunsLater.Any(d => ChatPaths.In(path, d))
            || _places.PathDirs.Any(d => string.Equals(Path.GetDirectoryName(path)?.TrimEnd('\\'), d, StringComparison.OrdinalIgnoreCase));
    }
}
