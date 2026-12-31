using System.Text.Json;
using Pkshell.Core.Auth;

namespace Pkshell.Tests;

public class DeviceListTests : IDisposable
{
    private readonly string _dir = Directory.CreateTempSubdirectory("pkdev-").FullName;
    private string File_ => Path.Combine(_dir, "devices.json");
    public void Dispose() => Directory.Delete(_dir, true);

    [Fact]
    public void OldFileLoadsAsUnknown_AndTouchIsWrittenOnlyByFlush()
    {
        // As written by a host before 0.2.230.
        File.WriteAllText(File_, """[{"id":"a","name":"폰","tokenSha256":"x","createdAt":"2026-01-01T00:00:00.000Z","revoked":false,"sessionId":null,"readOnly":false,"expiresAt":null,"sessionTitle":null,"isGuest":false}]""");
        var now = new DateTimeOffset(2026, 12, 31, 1, 2, 3, TimeSpan.Zero);
        var store = new DeviceStore(File_, () => now);
        Assert.Null(Assert.Single(store.List()).LastSeenAt);
        Assert.False(store.FlushSeen());

        var before = File.ReadAllText(File_);
        for (int i = 0; i < 100; i++) store.Touch("a");
        store.Touch("nobody");
        Assert.Equal(before, File.ReadAllText(File_));
        Assert.Equal("2026-12-31T01:02:03.000Z", store.List()[0].LastSeenAt);

        Assert.True(store.FlushSeen());
        Assert.False(store.FlushSeen());
        Assert.Equal("2026-12-31T01:02:03.000Z", new DeviceStore(File_).List()[0].LastSeenAt);
        Assert.False(File.Exists(File_ + ".tmp"));
    }

    [Fact]
    public void ADeviceRevokesOnlyWhileItIsPairedItself()
    {
        var store = new DeviceStore(File_);
        var (a, _) = store.Add("A");
        var (b, _) = store.Add("B");
        var (guest, _) = store.AddGuest("G", "s1", false, DateTimeOffset.UtcNow.AddHours(1), null);
        Assert.Equal(RevokeResult.NotAllowed, store.Revoke(a.Id, guest.Id));
        Assert.Equal(RevokeResult.NotAllowed, store.Revoke(a.Id, "nobody"));
        Assert.Equal(RevokeResult.NotFound, store.Revoke("nobody", a.Id));
        Assert.Equal(RevokeResult.Done, store.Revoke(b.Id, a.Id));
        Assert.Equal(RevokeResult.Done, store.Revoke(b.Id, a.Id)); // already done
        Assert.Equal(RevokeResult.NotAllowed, store.Revoke(a.Id, b.Id)); // the loser of two at once
        Assert.True(store.IsActive(a.Id));
        Assert.Equal(RevokeResult.Done, store.Revoke(a.Id, a.Id)); // itself
        Assert.Equal(RevokeResult.NotAllowed, store.Revoke(guest.Id, a.Id));
        Assert.True(store.Revoke(guest.Id)); // the PC
    }

    private sealed class OldRecord
    {
        public string Id { get; set; } = "";
        public string Name { get; set; } = "";
        public string TokenSha256 { get; set; } = "";
        public string CreatedAt { get; set; } = "";
        public bool Revoked { get; set; }
        public string? SessionId { get; set; }
    }

    [Fact]
    public void OlderHostReadsTheNewFile()
    {
        var store = new DeviceStore(File_);
        var (dev, _) = store.Add("폰");
        store.Touch(dev.Id);
        store.Revoke(dev.Id); // any write carries the time along
        var old = Assert.Single(JsonSerializer.Deserialize<List<OldRecord>>(File.ReadAllText(File_), Pkshell.Core.Util.Json.Options)!);
        Assert.Equal((dev.Id, "폰", true), (old.Id, old.Name, old.Revoked));
        Assert.NotNull(new DeviceStore(File_).List()[0].LastSeenAt);
    }

    [Fact]
    public void ConnectedFirstThenLastSeen_UnknownAfter_RevokedLast()
    {
        using var doc = JsonDocument.Parse("""
            {"devices":[
              {"id":"old","name":"n","createdAt":"2026-01-01T00:00:00Z","revoked":false},
              {"id":"new","name":"n","createdAt":"2026-02-01T00:00:00Z","revoked":false,"connected":false,"lastSeenAt":null},
              {"id":"gone","name":"n","createdAt":"2026-03-01T00:00:00Z","revoked":true,"lastSeenAt":"2026-12-31T00:00:00Z"},
              {"id":"seen","name":"n","createdAt":"2026-01-01T00:00:00Z","revoked":false,"lastSeenAt":"2026-12-30T00:00:00Z"},
              {"id":"seen2","name":"n","createdAt":"2026-01-01T00:00:00Z","revoked":false,"lastSeenAt":"2026-12-31T00:00:00Z"},
              {"id":"live","name":"n","createdAt":"2026-01-01T00:00:00Z","revoked":false,"connected":true,"lastSeenAt":"2026-12-31T00:00:01Z","guest":true,"sessionTitle":"s"}
            ]}
            """);
        var rows = DeviceList.Order(DeviceList.Parse(doc.RootElement));
        Assert.Equal(["live", "seen2", "seen", "new", "old", "gone"], rows.Select(r => r.Id));
        Assert.True(rows[0].Guest);
    }

    [Theory]
    [InlineData(null, false, "기록 없음")]
    [InlineData("2026-12-31T12:00:00+09:00", true, "연결됨")]
    [InlineData("2026-12-31T12:00:30+09:00", false, "방금 전")] // a clock set back
    [InlineData("2026-12-31T11:59:30+09:00", false, "방금 전")]
    [InlineData("2026-12-31T11:57:00+09:00", false, "3분 전")]
    [InlineData("2026-12-31T00:10:00Z", false, "09:10")]
    [InlineData("2026-12-30T21:25:00+09:00", false, "어제 21:25")]
    [InlineData("2026-12-03T09:10:00+09:00", false, "12/3 09:10")]
    [InlineData("2025-03-02T09:10:00+09:00", false, "2025/3/2")]
    public void SeenText(string? seen, bool connected, string text)
    {
        var now = DateTimeOffset.Parse("2026-12-31T12:00:00+09:00", System.Globalization.CultureInfo.InvariantCulture);
        DateTimeOffset? at = seen == null ? null : DateTimeOffset.Parse(seen, System.Globalization.CultureInfo.InvariantCulture);
        Assert.Equal(text, DeviceList.SeenText(new DeviceRow("a", "n", null, false, connected, at, false, null), now));
    }
}
