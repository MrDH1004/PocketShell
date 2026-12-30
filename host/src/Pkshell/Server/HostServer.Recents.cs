using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Pkshell.Core.Chats;
using Pkshell.Core.External;
using Pkshell.Core.Files;
using Pkshell.Core.Projects;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>
/// 최근 정리 (DESIGN §17): takes folders off the 최근 list, and moves a folder PocketShell made itself to the Recycle
/// Bin when the user asked for that one; AI conversations are not touched. Deleting one project folder
/// (/api/folders) takes any dedicated folder and its conversations. Guests never get here (ShareAccess lists neither path).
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

    private sealed class FolderRequest
    {
        public string? Cwd { get; set; }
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
    /// What the lists show: no PC windows without an AI and no records in the user's profile (both unless
    /// <paramref name="all"/>, the phone's 숨긴 항목 보기), no cleaned records, no records whose folder is gone. A starred
    /// folder keeps its record; what runs is always shown. Nothing stored is changed.
    /// </summary>
    private void KeepListed(List<SessionDto> list, bool all)
    {
        var starred = Favorites.Load(_home).Select(Favorites.Key).ToHashSet(StringComparer.Ordinal);
        var hidden = _hidden.Filter();
        list.RemoveAll(s =>
        {
            if (s.Kind == "external") return !all && !_recent.HadAi(s);
            if (s.State == "running" || starred.Contains(Favorites.Key(s.Cwd))) return false;
            if (!all && (RecentFilter.InProfile(s.Cwd) || (s.Kind == RecentExternals.Kind && !_recent.HadAi(s)))) return true;
            return hidden(s) || FolderCleanup.IsGone(s.Cwd);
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
        // A project known by a path through a junction or subst drive counts where it really is, too.
        static List<string> AndReal(IEnumerable<string> paths) =>
            paths.Where(p => p.Length > 0).Distinct(StringComparer.OrdinalIgnoreCase)
                .SelectMany(p => p.StartsWith(@"\\", StringComparison.Ordinal) || ChatPaths.Real(p) is not { } real ? [p] : new[] { p, real }).ToList();
        return new FolderCleanup(_created, new FolderCleanup.Surroundings(
            exact, trees,
            // What the lists show: a script's plain PC window does not make its folder a project.
            AndReal(PastSessions().Where(s => s.Kind != RecentExternals.Kind || _recent.HadAi(s)).Select(s => s.Cwd)),
            AndReal(Favorites.Load(_home)),
            running.Select(s => (s.Cwd, s.Kind == "external" ? $"PC 창 {SessionName(s)}" : SessionName(s))).ToList(),
            AndReal(_schedules.List().Select(e => e.Folder))));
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
        var reason = folders.WhyNot(path, onlyOurs: true);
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
        return MoveToBin(path, onlyOurs: true);
    }

    /// <summary>All checks, the look inside, and the first ones once more right before the shell takes the folder.</summary>
    private string? MoveToBin(string path, bool onlyOurs)
    {
        if (NewFolderCleanup().WhyNot(path, onlyOurs) is { } why) return why;
        // The very directory that was looked at, not one swapped in while counting.
        var id = FolderIdentity.Of(path);
        if (id == null) return "폴더를 확인할 수 없습니다";
        var c = FolderCleanup.Look(path, CleanLimit);
        if (!c.Complete) return "폴더 내용을 모두 확인하지 못해 옮기지 않았습니다";
        if (FolderCleanup.WhyNot(path, c) is { } not) return not;
        return SafeRecycle.Send(path, () => FolderIdentity.Of(path) == id ? NewFolderCleanup().WhyNot(path, onlyOurs) : "확인하는 동안 폴더가 바뀌었습니다");
    }

    // ---- one project folder (세션과 폴더 삭제)

    /// <summary>The folder belongs to something PocketShell lists: a session, a past record or a starred folder.</summary>
    private bool IsListedFolder(string cwd)
    {
        var key = Favorites.Key(cwd);
        return key.Length > 0 && _sessions.All.Select(s => s.Snapshot().Cwd).Concat(_recent.Closed().Select(s => s.Cwd)).Concat(Favorites.Load(_home))
            .Any(c => Favorites.Key(c) == key);
    }

    private void MapFolders(WebApplication app)
    {
        // Whether the folder can be deleted (else why not), and what is in it, for the confirmation. Changes nothing.
        app.MapPost("/api/folders/check", async (HttpContext ctx) =>
        {
            var cwd = (await ReadBody<FolderRequest>(ctx))?.Cwd?.Trim() ?? "";
            if (!IsListedFolder(cwd)) return Error(404, "목록에 없는 폴더입니다");
            return await Task.Run(() =>
            {
                var path = ProjectFolders.Normalize(cwd);
                var reason = NewFolderCleanup().WhyNot(path, onlyOurs: false);
                if (path == null || reason != null) return Json(new { path = path ?? cwd, reason });
                var c = FolderCleanup.Look(path, PreviewLimit);
                reason = FolderCleanup.WhyNot(path, c);
                if (reason != null) return Json(new { path, reason });
                return Json(new
                {
                    path, reason, files = c.Files, bytes = c.Bytes, complete = c.Complete,
                    repo = c.Repos.Count > 0 || GitWorktrees.Head(path) != null,
                    git = FolderCleanup.Git(path, c, ProcessGitRunner.Instance),
                    conversations = AgentHistory.Count(AgentHistory.Find(path, AgentHistory.ClaudeDir(), AgentHistory.CodexDir())),
                });
            });
        });

        app.MapPost("/api/folders/delete", async (HttpContext ctx) =>
        {
            var cwd = (await ReadBody<FolderRequest>(ctx))?.Cwd?.Trim() ?? "";
            if (!IsListedFolder(cwd)) return Error(404, "목록에 없는 폴더입니다");
            return await DeleteFolderAsync(cwd, AuthOf(ctx).DeviceId ?? "local");
        });
    }

    private async Task<IResult> DeleteFolderAsync(string cwd, string by)
    {
        await _cleanGate.WaitAsync();
        try { return await Task.Run(() => DeleteFolder(cwd, by)); }
        finally { _cleanGate.Release(); }
    }

    /// <summary>
    /// The project is discarded: folder and its AI conversations to the Recycle Bin, its rows off the list, its star
    /// removed. A refusal (409) leaves everything as it was.
    /// </summary>
    private IResult DeleteFolder(string cwd, string by)
    {
        var path = ProjectFolders.Normalize(cwd);
        var why = path == null ? "폴더 경로가 올바르지 않습니다" : MoveToBin(path, onlyOurs: false);
        if (path == null || why != null)
        {
            Log.Info($"folder {cwd} not deleted for {by}: {why}");
            return Error(409, why!);
        }
        Log.Info($"folder {path} moved to the Recycle Bin by {by}");
        var problems = new List<string>();
        var history = AgentHistory.Find(path, AgentHistory.ClaudeDir(), AgentHistory.CodexDir());
        var left = AgentHistory.Recycle(history);
        Log.Info($"folder {path}: {history.Count - left.Count} AI conversation item(s) moved to the Recycle Bin");
        if (left.Count > 0)
        {
            Log.Warn($"folder {path}: conversations not recycled: {string.Join("; ", left)}");
            problems.Add($"AI 대화 기록 {left.Count}개는 옮기지 못했습니다 (PC의 host.log 참고)");
        }
        try
        {
            var key = Favorites.Key(cwd);
            _hidden.Hide(PastSessions().Where(s => Favorites.Key(s.Cwd) == key).ToList());
            if (Favorites.Load(_home).Any(f => Favorites.Key(f) == key)) Favorites.Set(_home, cwd, on: false);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log.Error($"folder {path}: list not updated: {ex.Message}");
            problems.Add("목록을 저장하지 못했습니다");
        }
        return problems.Count == 0 ? Results.NoContent() : Error(500, $"폴더는 휴지통으로 옮겼습니다. {string.Join(". ", problems)}");
    }
}
