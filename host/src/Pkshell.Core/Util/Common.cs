using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Pkshell.Core.Util;

/// <summary>PKSHELL_* environment variables.</summary>
public static class EnvVars
{
    public const string Prefix = "PKSHELL_";

    public static string? Get(string name) => Environment.GetEnvironmentVariable(Prefix + name);
}

/// <summary>Product names (the exe names are also part of the update asset contract).</summary>
public static class Brand
{
    public const string Name = "PocketShell";
    /// <summary>Server + CLI (`psh serve`, `psh attach` ...).</summary>
    public const string CliExe = "psh.exe";
    /// <summary>Tray app the user starts; it starts/stops `psh serve`.</summary>
    public const string TrayExe = "PocketShell.exe";
    /// <summary>Native AOT helper (`psh-helper pty-hold` / `console-reader` / `console-info`): a few MB per process instead of a .NET runtime.</summary>
    public const string HelperExe = "psh-helper.exe";

    /// <summary>psh-helper.exe next to <paramref name="cliExe"/> when present (installs), else psh.exe itself (dev builds, tests).</summary>
    public static string HelperNextTo(string cliExe)
    {
        var helper = Path.Combine(Path.GetDirectoryName(cliExe) ?? ".", HelperExe);
        return File.Exists(helper) ? helper : cliExe;
    }

    /// <summary>Named objects shared by `psh serve` and the tray (per port, so QA hosts on other ports are separate).</summary>
    public static string ServeMutexName(int port) => $@"Local\PocketShell.Serve.{port}";
    public static string StopEventName(int port) => $@"Local\PocketShell.Stop.{port}";
    /// <summary>Created by the tray; set by a new `psh serve` once its update is committed so the tray restarts on the new files.</summary>
    public static string TrayRestartEventName(int port) => $@"Local\PocketShell.TrayRestart.{port}";
    /// <summary>Set by the server when a phone starts controlling the PC (PC 화면); the tray shows a notification.</summary>
    public static string RemoteControlEventName(int port) => $@"Local\PocketShell.RemoteControl.{port}";
    /// <summary>Set by the server when a phone asks to be registered for admin terminals; the tray shows it.</summary>
    public static string AdminRequestEventName(int port) => $@"Local\PocketShell.AdminRequest.{port}";
}

/// <summary>
/// Smaller GC gen0 budget for `psh serve` (default follows the CPU cache size: tens of MB of garbage kept). The runtime
/// reads it from the environment only, so whoever starts serve sets it, and serve drops it at once so the shells, AI CLIs
/// and Windows Terminal tabs it starts do not inherit it.
/// </summary>
public static class ServeGc
{
    public const string Var = "DOTNET_GCgen0size";
    public const string Value = "400000"; // hex: 4 MB

    public static void Set(System.Diagnostics.ProcessStartInfo psi) => psi.Environment[Var] = Value;

    public static void DropInherited()
    {
        if (Environment.GetEnvironmentVariable(Var) == Value) Environment.SetEnvironmentVariable(Var, null);
    }
}

public static class PkshellPaths
{
    public static string Home
    {
        get
        {
            var env = Pkshell.Core.Util.EnvVars.Get("HOME");
            if (!string.IsNullOrWhiteSpace(env)) return Path.GetFullPath(env);
            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), Brand.Name);
        }
    }

    public static string ConfigFile(string home) => Path.Combine(home, "config.json");
    public static string CertFile(string home) => Path.Combine(home, "cert.pfx");
    public static string CertFingerprintFile(string home) => Path.Combine(home, "cert.sha256");
    public static string LocalTokenFile(string home) => Path.Combine(home, "local.token");
    public static string DevicesFile(string home) => Path.Combine(home, "devices.json");
    public static string SessionsDir(string home) => Path.Combine(home, "sessions");
    public static string LogsDir(string home) => Path.Combine(home, "logs");
}

public sealed class PkshellConfig
{
    public const int DefaultPort = 7380;
    public int Port { get; set; } = DefaultPort;
    /// <summary>"auto" (default) | "notify" | "off" (DESIGN §11.3).</summary>
    public string AutoUpdate { get; set; } = "auto";
    /// <summary>Releases feed URL; empty = GitHub default. Env PKSHELL_UPDATE_URL takes precedence.</summary>
    public string? UpdateUrl { get; set; }
    /// <summary>UDP LAN discovery port (DESIGN §12.2); 0 disables discovery.</summary>
    public int DiscoveryPort { get; set; } = 7381;
    /// <summary>PC 화면 remote control (mouse / keyboard from a paired phone); false = view only.</summary>
    public bool RemoteControl { get; set; } = true;

    public static PkshellConfig LoadOrCreate(string home)
    {
        var path = PkshellPaths.ConfigFile(home);
        if (File.Exists(path))
        {
            try
            {
                var cfg = JsonSerializer.Deserialize<PkshellConfig>(File.ReadAllText(path, Encoding.UTF8), Json.Options);
                if (cfg != null && cfg.Port > 0 && cfg.Port < 65536) return cfg;
            }
            catch (JsonException ex)
            {
                Log.Error($"config.json invalid, using defaults: {ex.Message}");
            }
            return new PkshellConfig();
        }
        var created = new PkshellConfig();
        Directory.CreateDirectory(home);
        File.WriteAllText(path, JsonSerializer.Serialize(created, Json.Options), new UTF8Encoding(false));
        return created;
    }
}

public static class Json
{
    public static readonly JsonSerializerOptions Options = new(JsonSerializerDefaults.Web)
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.Never,
        WriteIndented = false,
    };

    public static readonly JsonSerializerOptions Indented = new(JsonSerializerDefaults.Web)
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.Never,
        WriteIndented = true,
    };
}

public static class Ids
{
    public static string NewHexId(int hexChars = 12)
    {
        var bytes = RandomNumberGenerator.GetBytes((hexChars + 1) / 2);
        return Convert.ToHexString(bytes).ToLowerInvariant()[..hexChars];
    }

    public static string NewToken() => Base64Url(RandomNumberGenerator.GetBytes(32));

    public static string Base64Url(byte[] data) =>
        Convert.ToBase64String(data).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    public static string Sha256Hex(string s) => Sha256Hex(Encoding.UTF8.GetBytes(s));

    public static string Sha256Hex(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    public static string IsoNow() => IsoUtc(DateTimeOffset.UtcNow);

    public static string IsoUtc(DateTimeOffset t) => t.UtcDateTime.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'", System.Globalization.CultureInfo.InvariantCulture);
}

/// <summary>Simple logger: stdout + logs/host.log (enabled by <see cref="InitFile"/>).</summary>
public static class Log
{
    private static readonly object Gate = new();
    private static StreamWriter? _file;
    public static bool Quiet { get; set; }
    private const long MaxLogBytes = 2 * 1024 * 1024;

    public static void InitFile(string home)
    {
        var dir = PkshellPaths.LogsDir(home);
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, "host.log");
        // Keep the log bounded: past MaxLogBytes the old file becomes host.log.1 (one generation) at the next start.
        try
        {
            if (File.Exists(path) && new FileInfo(path).Length > MaxLogBytes) File.Move(path, path + ".1", overwrite: true);
        }
        catch (IOException) { /* still open in the process that is handing over (update): rotate next start */ }
        catch (UnauthorizedAccessException) { }
        lock (Gate)
        {
            _file = new StreamWriter(new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite), new UTF8Encoding(false))
            {
                AutoFlush = true,
            };
        }
    }

    /// <summary>Logs to <paramref name="path"/> only (helper processes such as <c>psh pty-hold</c>).</summary>
    public static void InitFileAt(string path)
    {
        try
        {
            if (File.Exists(path) && new FileInfo(path).Length > 256 * 1024) File.Delete(path);
            lock (Gate)
            {
                _file = new StreamWriter(new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite | FileShare.Delete), new UTF8Encoding(false)) { AutoFlush = true };
            }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    public static void Info(string msg) => Write("INFO", msg);
    public static void Warn(string msg) => Write("WARN", msg);
    public static void Error(string msg) => Write("ERROR", msg);

    private static void Write(string level, string msg)
    {
        var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{level}] {msg}";
        lock (Gate)
        {
            if (!Quiet)
            {
                if (level == "ERROR") Console.Error.WriteLine(line); else Console.WriteLine(line);
            }
            try { _file?.WriteLine(line); } catch (IOException) { /* log file unavailable; stdout already has it */ }
        }
    }
}

public static class AtomicFile
{
    public static void WriteAllText(string path, string content)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        var tmp = path + ".tmp";
        File.WriteAllText(tmp, content, new UTF8Encoding(false));
        File.Move(tmp, path, overwrite: true);
    }
}
