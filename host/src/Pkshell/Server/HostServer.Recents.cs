using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Pkshell.Core.External;
using Pkshell.Core.Files;
using Pkshell.Core.Projects;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>
/// 최근 정리 (DESIGN §17): takes folders off the 최근 list, and moves a folder PocketShell made itself to the Recycle
/// Bin when the user asked for that one. AI conversations are never touched. Guests never get here (ShareAccess lists
/// no /api/recents path).
/// </summary>
public sealed partial class HostServer
{
    private const int MaxCleanItems = 1000;
    private static readonly TimeSpan PreviewLimit = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan CleanLimit = TimeSpan.FromMinutes(2);

    private HiddenRecents _hidden = null!;
    private CreatedFolders _created = null!;
    private readonly SemaphoreSlim _cleanGate = new(1, 1);

    private sealed class RecentsRequest
    {
        /// <summary>Records shown under 최근 (one per folder); their folder decides what is cleaned.</summary>
        public List<string>? Ids { get; set; }
        /// <summary>Folders the user ticked, with the path the confirmation named.</summary>
        public List<RecycleChoice>? Recycle { get; set; }
    }

    private sealed class RecycleChoice
    {
        public string? Id { get; set; }
        public string? Path { get; set; }
    }

    /// <summary>One selected 최근 row: its record and every other past record of the same folder.</summary>
    private sealed record CleanItem(string Id, string Cwd, string Name, List<SessionDto> Records);

    private List<SessionDto> PastSessions() =>
        _sessions.All.Where(s => !s.IsRunning).Select(s => s.Snapshot()).Concat(_recent.Closed()).ToList();

    /// <summary>
    /// What the lists show: no PC windows without an AI (unless <paramref name="plain"/>), no cleaned records, no
    /// records whose folder is gone. A starred folder keeps its record. Nothing stored is changed.
    /// </summary>
    private void KeepListed(List<SessionDto> list, bool plain)
    {
        var starred = Favorites.Load(_home).Select(Favorites.Key).ToHashSet(StringComparer.Ordinal);
        var hidden = _hidden.Filter();
        list.RemoveAll(s =>
        {
            if (s.Kind == "external") return !plain && !_recent.HadAi(s);
            if (s.State == "running" || starred.Contains(Favorites.Key(s.Cwd))) return false;
            return (s.Kind == RecentExternals.Kind && !plain && !_recent.HadAi(s)) || hidden(s) || FolderCleanup.IsGone(s.Cwd);
        });
    }

    private (List<CleanItem> Items, List<string> Unknown) FindRecents(IEnumerable<string> ids)
    {
        var past = PastSessions();
        var items = new List<CleanItem>();
        var unknown = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var id in ids.Distinct(StringComparer.Ordinal))
        {
            var hit = past.FirstOrDefault(s => s.Id == id);
            if (hit == null) { unknown.Add(id); continue; }
            var key = Favorites.Key(hit.Cwd);
            if (!seen.Add(key.Length > 0 ? key : id)) continue;
            var name = Path.GetFileName(hit.Cwd.TrimEnd('\\', '/'));
            items.Add(new CleanItem(id, hit.Cwd, name.Length > 0 ? name : hit.Cwd.Length > 0 ? hit.Cwd : hit.Title,
                key.Length > 0 ? past.Where(s => Favorites.Key(s.Cwd) == key).ToList() : [hit]));
        }
        return (items, unknown);
    }

    /// <summary>Why the row stays in the list, or null.</summary>
    private string? WhyNotCleanable(CleanItem item)
    {
        var key = Favorites.Key(item.Cwd);
        if (key.Length == 0) return null;
        if (Favorites.Load(_home).Any(f => Favorites.Key(f) == key)) return "즐겨찾기 폴더입니다";
        bool running = _sessions.All.Where(s => s.IsRunning).Select(s => s.Snapshot()).Concat(_externals.List().Where(_recent.HadAi))
            .Any(s => Favorites.Key(s.Cwd) == key);
        return running ? "실행 중인 세션이 있습니다" : null;
    }

    private FolderCleanup NewFolderCleanup()
    {
        var (exact, trees) = FolderCleanup.ThisPc();
        exact.AddRange(ProjectStore.Load(_home).Roots);
        trees.AddRange([_home, PkshellPaths.Home, _installDir, _chats.Root]);
        // Fresh process snapshot, plain windows included: a shell without an AI uses its folder just the same.
        var running = _sessions.All.Where(s => s.IsRunning).Select(s => s.Snapshot()).Concat(ExternalConsoles.Peek()).ToList();
        return new FolderCleanup(_created, new FolderCleanup.Surroundings(
            exact, trees,
            PastSessions().Select(s => s.Cwd).Concat(Favorites.Load(_home)).ToList(),
            running.Select(s => (s.Cwd, s.Title.Length > 0 ? s.Title : $"PC 창 ({s.Shell})")).ToList(),
            _schedules.List().Select(e => e.Folder).ToList()));
    }

    private void MapRecents(WebApplication app)
    {
        // What cleaning these would do, for the confirmation. Changes nothing.
        app.MapPost("/api/recents/check", async (HttpContext ctx) =>
        {
            var ids = (await ReadBody<RecentsRequest>(ctx))?.Ids ?? [];
            if (ids.Count is 0 or > MaxCleanItems) return Error(400, "정리할 항목이 없습니다");
            return await Task.Run(() =>
            {
                var (items, unknown) = FindRecents(ids);
                var folders = NewFolderCleanup();
                return Json(new
                {
                    items = items.Select(i =>
                    {
                        var reason = WhyNotCleanable(i);
                        return new { id = i.Id, name = i.Name, cwd = i.Cwd, reason, folder = reason == null ? FolderPreview(folders, i.Cwd) : null };
                    }).ToList(),
                    unknown,
                });
            });
        });

        app.MapPost("/api/recents/clean", async (HttpContext ctx) =>
        {
            var req = await ReadBody<RecentsRequest>(ctx);
            var ids = req?.Ids ?? [];
            if (ids.Count is 0 or > MaxCleanItems) return Error(400, "정리할 항목이 없습니다");
            var recycle = (req!.Recycle ?? []).Where(r => r.Id != null).GroupBy(r => r.Id!, StringComparer.Ordinal).ToDictionary(g => g.Key, g => g.First().Path, StringComparer.Ordinal);
            var by = AuthOf(ctx).DeviceId ?? "local";
            await _cleanGate.WaitAsync();
            try { return await Task.Run(() => Clean(ids, recycle, by)); }
            finally { _cleanGate.Release(); }
        });

        // 실행 취소: the records come back. A folder in the Recycle Bin is restored on the PC.
        app.MapPost("/api/recents/restore", async (HttpContext ctx) =>
        {
            var ids = (await ReadBody<RecentsRequest>(ctx))?.Ids ?? [];
            try
            {
                int n = _hidden.Restore(ids);
                Log.Info($"recents: {n} record(s) back in the list by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(new { restored = n });
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return Error(500, $"저장하지 못했습니다: {ex.Message}"); }
        });
    }

    /// <summary>null: not a folder PocketShell made (no option on the phone, nothing to explain).</summary>
    private static object? FolderPreview(FolderCleanup folders, string cwd)
    {
        if (!folders.IsOurs(cwd)) return null;
        var path = ProjectFolders.Normalize(cwd)!;
        var reason = folders.WhyNot(path);
        if (reason != null) return new { path, reason };
        var c = FolderCleanup.Look(path, PreviewLimit);
        reason = FolderCleanup.WhyNot(path, c);
        if (reason != null) return new { path, reason };
        return new { path, reason, files = c.Files, bytes = c.Bytes, complete = c.Complete, git = FolderCleanup.Git(path, c, ProcessGitRunner.Instance) };
    }

    private IResult Clean(List<string> ids, Dictionary<string, string?> recycle, string by)
    {
        var (items, unknown) = FindRecents(ids);
        var cleaned = new List<object>();
        var recycled = new List<string>();
        var failed = unknown.Select(id => new { id, name = "", error = "목록에 없는 항목입니다" }).ToList();
        foreach (var i in items)
        {
            var error = WhyNotCleanable(i);
            bool folder = recycle.TryGetValue(i.Id, out var shown);
            // The folder first: when it cannot go, the row stays too, so nothing is half done.
            if (error == null && folder) error = RecycleFolder(i.Cwd, shown);
            if (error == null)
            {
                try { _hidden.Hide(i.Records); }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    Log.Error($"hidden-recents.json save failed: {ex.Message}");
                    error = folder ? "폴더는 휴지통으로 옮겼지만 목록을 저장하지 못했습니다" : "목록을 저장하지 못했습니다";
                }
            }
            if (error != null)
            {
                Log.Info($"recents: {i.Cwd} not cleaned by {by}: {error}");
                failed.Add(new { id = i.Id, name = i.Name, error });
                continue;
            }
            Log.Info($"recents: {i.Cwd} cleaned off the list by {by}{(folder ? ", folder moved to the Recycle Bin" : "")}");
            if (folder) recycled.Add(i.Cwd);
            cleaned.Add(new { id = i.Id, folder, records = i.Records.Select(r => r.Id).ToList() });
        }
        return Json(new { cleaned, recycled, failed });
    }

    /// <summary>Every check again, now, then the move. <paramref name="shown"/>: the path the user agreed to.</summary>
    private string? RecycleFolder(string cwd, string? shown)
    {
        var path = ProjectFolders.Normalize(cwd);
        if (path == null || !string.Equals(path, ProjectFolders.Normalize(shown), StringComparison.OrdinalIgnoreCase)) return "확인한 폴더와 다릅니다. 다시 시도하세요";
        if (NewFolderCleanup().WhyNot(path) is { } why) return why;
        var c = FolderCleanup.Look(path, CleanLimit);
        if (!c.Complete) return "폴더 내용을 모두 확인하지 못해 옮기지 않았습니다";
        if (FolderCleanup.WhyNot(path, c) is { } not) return not;
        return SafeRecycle.Send(path, () => NewFolderCleanup().WhyNot(path));
    }
}
