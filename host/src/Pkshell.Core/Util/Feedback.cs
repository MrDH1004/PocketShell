using System.Text.Encodings.Web;
using System.Text.Json;

namespace Pkshell.Core.Util;

/// <summary>Body of <c>POST /api/feedback</c> and of the tray's 의견 보내기 form.</summary>
public sealed class FeedbackRequest
{
    /// <summary>One of <see cref="Feedback.Categories"/>.</summary>
    public string? Category { get; set; }
    public string? Message { get; set; }
    /// <summary>"android" | "pc" | "web" (the browser client, 0.2.145+) | "desktop" (Mac/Windows desktop app, 0.2.151+).</summary>
    public string? Source { get; set; }
    /// <summary>Phone app version (the phone sends it).</summary>
    public string? AppVersion { get; set; }
    /// <summary>Phone model and Android version (the phone sends it).</summary>
    public string? Device { get; set; }
    /// <summary>Attached pictures, base64 (a <c>data:image/...;base64,</c> prefix is allowed), up to <see cref="Feedback.MaxImages"/>.</summary>
    public List<string>? Images { get; set; }
    /// <summary>The phone app's diagnostic log (0.2.162+), saved next to the report as <c>&lt;name&gt;.log</c>.</summary>
    public string? Log { get; set; }
}

/// <summary>
/// Bug reports, improvement ideas, opinions and questions, saved one JSON file each (attached pictures next to it as
/// <c>&lt;name&gt;-1.jpg</c>, … listed in <c>images</c>). The folder is the shared
/// OneDrive <c>apppatch\PocketShell\feedback</c> when this PC syncs it, else <c>&lt;home&gt;\feedback</c>.
/// </summary>
public static class Feedback
{
    public const int MaxMessageLength = 5000;
    public const int MaxImages = 10;
    /// <summary>Diagnostic log text attached to a report (the phone keeps about this much).</summary>
    public const int MaxLogLength = 512 * 1024;
    /// <summary>Per picture after decoding; clients shrink photos first (longest side 1920 px, JPEG).</summary>
    public const int MaxImageBytes = 8 * 1024 * 1024;
    /// <summary>Request body limit for <c>POST /api/feedback</c>: all pictures as base64 plus the text.</summary>
    public const long MaxRequestBytes = (long)MaxImages * MaxImageBytes * 4 / 3 + 1024 * 1024;

    /// <summary>Category id → label shown to people (and kept in the file).</summary>
    public static readonly IReadOnlyDictionary<string, string> Categories = new Dictionary<string, string>(StringComparer.Ordinal)
    {
        ["bug"] = "버그 수정",
        ["improve"] = "개선",
        ["opinion"] = "의견",
        ["question"] = "문의",
    };

    private static readonly JsonSerializerOptions FileJson = new(JsonSerializerDefaults.Web)
    {
        WriteIndented = true,
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping, // Korean stays readable in the file
    };

    /// <summary>Null when the request is fine, else the reason (Korean, shown to the user).</summary>
    public static string? Validate(FeedbackRequest req)
    {
        if (req.Category == null || !Categories.ContainsKey(req.Category)) return "종류를 고르세요 (버그 수정 · 개선 · 의견 · 문의)";
        var msg = req.Message?.Trim() ?? "";
        if (msg.Length == 0) return "내용을 적어 주세요";
        if (msg.Length > MaxMessageLength) return $"내용은 {MaxMessageLength}자까지입니다";
        if (req.Log?.Length > MaxLogLength) return $"진단 로그가 너무 깁니다 ({MaxLogLength / 1024}KB까지)";
        var images = req.Images ?? new List<string>();
        if (images.Count > MaxImages) return $"사진은 {MaxImages}장까지입니다";
        for (var i = 0; i < images.Count; i++)
        {
            var bytes = DecodeImage(images[i]);
            if (bytes == null) return $"{i + 1}번째 사진을 읽을 수 없습니다 (JPEG · PNG · GIF · WebP)";
            if (bytes.Length > MaxImageBytes) return $"{i + 1}번째 사진이 너무 큽니다 ({MaxImageBytes / 1024 / 1024}MB까지)";
        }
        return null;
    }

    /// <summary>Base64 picture (optionally a data URL) → bytes, or null when it is not base64 or not a supported image.</summary>
    public static byte[]? DecodeImage(string? data)
    {
        if (string.IsNullOrWhiteSpace(data)) return null;
        var s = data.Trim();
        if (s.StartsWith("data:", StringComparison.OrdinalIgnoreCase))
        {
            var comma = s.IndexOf(',');
            if (comma < 0) return null;
            s = s[(comma + 1)..];
        }
        byte[] bytes;
        try { bytes = Convert.FromBase64String(s); }
        catch (FormatException) { return null; }
        return ImageExtension(bytes) == null ? null : bytes;
    }

    /// <summary>".jpg" | ".png" | ".gif" | ".webp" from the file signature, else null.</summary>
    public static string? ImageExtension(byte[] b)
    {
        if (b.Length >= 3 && b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF) return ".jpg";
        if (b.Length >= 8 && b[0] == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47 && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) return ".png";
        if (b.Length >= 6 && b[0] == 0x47 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x38) return ".gif";
        if (b.Length >= 12 && b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46 && b[8] == 0x57 && b[9] == 0x45 && b[10] == 0x42 && b[11] == 0x50) return ".webp";
        return null;
    }

    /// <summary>
    /// The shared folder feedback goes to: PKSHELL_FEEDBACK_DIR, else &lt;PKSHELL_RELEASE_COPY_DIR&gt;\feedback, else
    /// &lt;a OneDrive folder under the user profile&gt;\apppatch\PocketShell\feedback when that apppatch folder exists.
    /// Null when this PC has none of them.
    /// </summary>
    public static string? SharedDir(string? userProfile = null, Func<string, string?>? env = null)
    {
        env ??= UserEnv;
        var explicitDir = env("PKSHELL_FEEDBACK_DIR");
        if (!string.IsNullOrWhiteSpace(explicitDir)) return explicitDir.Trim();
        var release = env("PKSHELL_RELEASE_COPY_DIR");
        if (!string.IsNullOrWhiteSpace(release) && Directory.Exists(release.Trim())) return Path.Combine(release.Trim(), "feedback");
        var profile = userProfile ?? Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        if (string.IsNullOrEmpty(profile) || !Directory.Exists(profile)) return null;
        try
        {
            foreach (var od in Directory.EnumerateDirectories(profile, "OneDrive*").OrderBy(d => d, StringComparer.OrdinalIgnoreCase))
            {
                var app = Path.Combine(od, "apppatch", "PocketShell");
                if (Directory.Exists(app)) return Path.Combine(app, "feedback");
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
        return null;
    }

    /// <summary>Writes one feedback file. Returns its path and whether it went to the shared folder.</summary>
    public static (string Path, bool Shared) Save(string home, FeedbackRequest req, string hostVersion, string? deviceId = null,
        string? deviceName = null, DateTimeOffset? now = null, string? sharedDir = null)
    {
        var when = now ?? DateTimeOffset.Now;
        var shared = sharedDir ?? SharedDir();
        var dir = shared ?? Path.Combine(home, "feedback");
        Directory.CreateDirectory(dir);
        var id = Guid.NewGuid().ToString("N")[..8];
        var category = req.Category ?? "opinion";
        var baseName = $"{when:yyyyMMdd-HHmmss}-{category}-{id}";
        var imageFiles = new List<string>();
        foreach (var data in req.Images ?? new List<string>())
        {
            var bytes = DecodeImage(data);
            if (bytes == null) continue; // Validate rejects these; the tray calls Save after Validate too
            var name = $"{baseName}-{imageFiles.Count + 1}{ImageExtension(bytes)}";
            File.WriteAllBytes(Path.Combine(dir, name), bytes);
            imageFiles.Add(name);
        }
        string? logFile = null;
        if (!string.IsNullOrWhiteSpace(req.Log))
        {
            logFile = baseName + ".log";
            File.WriteAllText(Path.Combine(dir, logFile), req.Log, new System.Text.UTF8Encoding(false));
        }
        var item = new
        {
            id,
            time = when.ToString("yyyy-MM-ddTHH:mm:sszzz"),
            category,
            categoryLabel = Categories.TryGetValue(category, out var label) ? label : category,
            message = req.Message?.Trim() ?? "",
            source = req.Source is "pc" or "web" or "desktop" ? req.Source : "android",
            appVersion = req.AppVersion,
            device = req.Device,
            deviceId,
            deviceName,
            pc = Environment.MachineName,
            user = Environment.UserName,
            hostVersion,
            images = imageFiles,
            log = logFile,
        };
        var path = Path.Combine(dir, baseName + ".json");
        File.WriteAllText(path, JsonSerializer.Serialize(item, FileJson), new System.Text.UTF8Encoding(false));
        return (path, shared != null);
    }

    private static string? UserEnv(string name) =>
        Environment.GetEnvironmentVariable(name) ?? Environment.GetEnvironmentVariable(name, EnvironmentVariableTarget.User);
}
