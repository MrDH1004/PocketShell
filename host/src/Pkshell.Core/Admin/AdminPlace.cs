using System.Security.Principal;
using System.Text;
using System.Text.Json;
using Pkshell.Core.Util;

namespace Pkshell.Core.Admin;

/// <summary>Where the broker lives and how it is recognised. Fixed in release builds: no setting, variable or argument changes it.</summary>
/// <param name="Secure">The real thing: elevated, in an administrators-only folder, pipe owned by Administrators. False only in tests.</param>
public sealed record AdminPlace(string Dir, string PipeName, string UserSid, bool Secure)
{
    public const string ExeName = "psh-admin.exe";
    public const string TaskName = "PocketShell Admin";

    public string Exe => Path.Combine(Dir, ExeName);
    public string ConfigFile => Path.Combine(Dir, "config.json");
    public string DevicesFile => Path.Combine(Dir, "devices.json");
    public string LogFile => Path.Combine(Dir, "admin.log");

    public static string CurrentSid()
    {
        using var id = WindowsIdentity.GetCurrent();
        return id.User?.Value ?? throw new InvalidOperationException("no user SID");
    }

    public static AdminPlace Current()
    {
        var sid = CurrentSid();
#if ADMIN_TEST
        // Debug test builds only (-p:AdminTest=true): a folder of the test, no elevation, no task.
        var test = Environment.GetEnvironmentVariable("PKSHELL_ADMIN_TEST_DIR");
        if (string.IsNullOrEmpty(test)) test = Path.Combine(Path.GetTempPath(), "psh-admin-test");
        test = Path.GetFullPath(test);
        return new AdminPlace(test, "PocketShell.AdminTest." + Ids.Sha256Hex(test.ToLowerInvariant())[..16], sid, Secure: false);
#else
        return new AdminPlace(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "PocketShellAdmin"),
            "PocketShell.Admin." + sid, sid, Secure: true);
#endif
    }

    /// <summary>The installed broker's settings, or null when the feature is off.</summary>
    public AdminConfig? Config() => File.Exists(Exe) ? Read(ConfigFile, AdminJson.Default.AdminConfig) : null;

    public List<AdminDevice> Devices() => Read(DevicesFile, AdminJson.Default.ListAdminDevice) ?? new();

    /// <summary>Changes the device list under a lock file (the broker and an approval window may both do it).</summary>
    public void UpdateDevices(Action<List<AdminDevice>> change)
    {
        using var hold = Lock();
        var list = Devices();
        change(list);
        AtomicFile.WriteAllText(DevicesFile, JsonSerializer.Serialize(list, AdminJson.Default.ListAdminDevice));
    }

    public void WriteConfig(AdminConfig c) => AtomicFile.WriteAllText(ConfigFile, JsonSerializer.Serialize(c, AdminJson.Default.AdminConfig));

    private FileStream Lock()
    {
        for (int i = 0; ; i++)
        {
            try { return new FileStream(Path.Combine(Dir, "lock"), FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None); }
            catch (IOException) when (i < 50) { Thread.Sleep(100); }
        }
    }

    private static T? Read<T>(string path, System.Text.Json.Serialization.Metadata.JsonTypeInfo<T> type) where T : class
    {
        try { return JsonSerializer.Deserialize(File.ReadAllText(path, Encoding.UTF8), type); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException) { return null; }
    }
}
