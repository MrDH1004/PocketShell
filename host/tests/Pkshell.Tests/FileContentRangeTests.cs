using System.Net;
using System.Net.Http.Headers;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Pkshell.Core.Files;

namespace Pkshell.Tests;

/// <summary>
/// <c>GET /api/files/content</c> answers Range requests (the phone's video player streams and seeks with them). The
/// route here returns the same <c>Results.File</c> HostServer does, on a real Kestrel at a free loopback port.
/// </summary>
public sealed class FileContentRangeTests : IAsyncLifetime
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "pkshell-range-" + Guid.NewGuid().ToString("N"));
    private readonly byte[] _data = Enumerable.Range(0, 10_000).Select(i => (byte)(i % 251)).ToArray();
    private WebApplication? _app;
    private readonly HttpClient _http = new();

    public async Task InitializeAsync()
    {
        Directory.CreateDirectory(_dir);
        File.WriteAllBytes(Path.Combine(_dir, "clip.mp4"), _data);
        var builder = WebApplication.CreateSlimBuilder();
        builder.WebHost.UseUrls("http://127.0.0.1:0");
        _app = builder.Build();
        _app.MapGet("/api/files/content", (string? path) =>
        {
            var file = ProjectFiles.Normalize(path);
            if (file == null || !File.Exists(file)) return Results.NotFound();
            return Results.File(file, ProjectFiles.ContentType(file), Path.GetFileName(file), enableRangeProcessing: true);
        });
        await _app.StartAsync();
        var address = _app.Urls.First(); // the bound port once started
        _http.BaseAddress = new Uri(address);
    }

    public async Task DisposeAsync()
    {
        _http.Dispose();
        if (_app != null) await _app.DisposeAsync();
        if (Directory.Exists(_dir)) Directory.Delete(_dir, recursive: true);
    }

    private Task<HttpResponseMessage> Get(string? range)
    {
        var req = new HttpRequestMessage(HttpMethod.Get, "/api/files/content?path=" + Uri.EscapeDataString(Path.Combine(_dir, "clip.mp4")));
        if (range != null) req.Headers.Range = RangeHeaderValue.Parse(range);
        return _http.SendAsync(req);
    }

    [Fact]
    public async Task WholeFileAdvertisesRangesAndVideoType()
    {
        using var resp = await Get(null);
        Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
        Assert.Equal("bytes", string.Join(",", resp.Headers.AcceptRanges));
        Assert.Equal("video/mp4", resp.Content.Headers.ContentType?.MediaType);
        Assert.Equal(_data, await resp.Content.ReadAsByteArrayAsync());
    }

    [Fact]
    public async Task RangeAnswersPartialContent()
    {
        using var resp = await Get("bytes=1000-1999");
        Assert.Equal(HttpStatusCode.PartialContent, resp.StatusCode);
        var cr = resp.Content.Headers.ContentRange;
        Assert.NotNull(cr);
        Assert.Equal(1000, cr.From);
        Assert.Equal(1999, cr.To);
        Assert.Equal(_data.Length, cr.Length);
        Assert.Equal(1000, resp.Content.Headers.ContentLength);
        Assert.Equal(_data.Skip(1000).Take(1000).ToArray(), await resp.Content.ReadAsByteArrayAsync());
    }

    [Fact]
    public async Task OpenEndedAndSuffixRanges()
    {
        using (var resp = await Get("bytes=9990-"))
        {
            Assert.Equal(HttpStatusCode.PartialContent, resp.StatusCode);
            Assert.Equal(_data.Skip(9990).ToArray(), await resp.Content.ReadAsByteArrayAsync());
        }
        using (var resp = await Get("bytes=-5"))
        {
            Assert.Equal(HttpStatusCode.PartialContent, resp.StatusCode);
            Assert.Equal(_data.Skip(_data.Length - 5).ToArray(), await resp.Content.ReadAsByteArrayAsync());
        }
    }

    [Fact]
    public async Task RangePastTheEndIsNotSatisfiable()
    {
        using var resp = await Get("bytes=20000-20010");
        Assert.Equal(HttpStatusCode.RequestedRangeNotSatisfiable, resp.StatusCode);
        Assert.Equal(_data.Length, resp.Content.Headers.ContentRange?.Length);
    }

    [Theory]
    [InlineData(@"C:\v\a.mp4", "video/mp4")]
    [InlineData(@"C:\v\a.MOV", "video/quicktime")]
    [InlineData(@"C:\v\a.webm", "video/webm")]
    [InlineData(@"C:\v\a.mkv", "video/x-matroska")]
    [InlineData(@"C:\v\a.txt", "application/octet-stream")]
    [InlineData(@"C:\v\noext", "application/octet-stream")]
    public void ContentTypeByExtension(string path, string type) => Assert.Equal(type, ProjectFiles.ContentType(path));
}
