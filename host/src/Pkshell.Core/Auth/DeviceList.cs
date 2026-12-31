using System.Globalization;
using System.Text.Json;

namespace Pkshell.Core.Auth;

/// <summary>One row of `GET /api/devices`. A host before 0.2.230 sends no <see cref="LastSeen"/> / <see cref="Connected"/>.</summary>
public sealed record DeviceRow(string Id, string Name, DateTimeOffset? Created, bool Revoked, bool Connected, DateTimeOffset? LastSeen, bool Guest, string? SessionTitle);

/// <summary>What the tray and `psh devices` make of the device list.</summary>
public static class DeviceList
{
    public static List<DeviceRow> Parse(JsonElement body)
    {
        var rows = new List<DeviceRow>();
        if (!body.TryGetProperty("devices", out var list) || list.ValueKind != JsonValueKind.Array) return rows;
        foreach (var d in list.EnumerateArray())
            rows.Add(new DeviceRow(Str(d, "id") ?? "", Str(d, "name") ?? "", Time(d, "createdAt"), Flag(d, "revoked"), Flag(d, "connected"),
                Time(d, "lastSeenAt"), Flag(d, "guest"), Str(d, "sessionTitle")));
        return rows;
    }

    /// <summary>Connected first, then by last seen (no record last, newest pairing first); revoked ones at the end.</summary>
    public static List<DeviceRow> Order(IEnumerable<DeviceRow> rows) =>
        rows.OrderBy(d => d.Revoked).ThenByDescending(d => d.Connected)
            .ThenByDescending(d => d.LastSeen ?? DateTimeOffset.MinValue).ThenByDescending(d => d.Created ?? DateTimeOffset.MinValue).ToList();

    /// <summary>"연결됨", "3분 전", "어제 21:25", "12/3 09:10", "2025/3/2", or "기록 없음" when the host never saw it.</summary>
    public static string SeenText(DeviceRow d, DateTimeOffset now)
    {
        if (d.Connected) return "연결됨";
        if (d.LastSeen is not { } at) return "기록 없음";
        var ago = now - at;
        if (ago < TimeSpan.FromMinutes(1)) return "방금 전";
        if (ago < TimeSpan.FromHours(1)) return $"{(int)ago.TotalMinutes}분 전";
        var local = at.ToOffset(now.Offset);
        if (local.Date == now.Date) return local.ToString("HH:mm", CultureInfo.InvariantCulture);
        if (local.Date == now.Date.AddDays(-1)) return "어제 " + local.ToString("HH:mm", CultureInfo.InvariantCulture);
        return local.ToString(local.Year == now.Year ? "M'/'d HH:mm" : "yyyy'/'M'/'d", CultureInfo.InvariantCulture);
    }

    private static string? Str(JsonElement e, string key) => e.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static bool Flag(JsonElement e, string key) => e.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.True;

    private static DateTimeOffset? Time(JsonElement e, string key) =>
        DateTimeOffset.TryParse(Str(e, key), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var t) ? t : null;
}
