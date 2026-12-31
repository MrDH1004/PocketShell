using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Pkshell.Core.Files;
using Pkshell.Core.Files.Archives;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>압축 / 압축 풀기 (DESIGN §18): formats, contents and background jobs. Guests never get here (ShareAccess lists none of it).</summary>
public sealed partial class HostServer
{
    private const string ArchiveEventPrefix = "arc-";
    /// <summary>Shorter jobs end while the phone still shows them: no notification.</summary>
    private static readonly TimeSpan ArchiveNotifyAfter = TimeSpan.FromSeconds(10);

    private ArchiveJobs _archives = null!;
    private bool _archivesCleaned;

    private sealed class CompressRequest
    {
        public List<string>? Paths { get; set; }
        /// <summary>Folder the archive goes to.</summary>
        public string? Dest { get; set; }
        public string? Name { get; set; }
        /// <summary>One of GET /api/archive "create".</summary>
        public string? Format { get; set; }
    }

    private sealed class ExtractRequest
    {
        public string? Path { get; set; }
        public string? Dest { get; set; }
        /// <summary>Missing = into a new folder in <see cref="Dest"/>; "skip" | "rename" | "overwrite" = straight into it.</summary>
        public string? Conflict { get; set; }
    }

    /// <summary>
    /// Called when the port is ours: a second host started by mistake never gets here, so it cannot take the running
    /// one's jobs for leftovers. Cleaning up is for the first time only; a rolled back update comes here again.
    /// </summary>
    private void RecoverArchives()
    {
        try
        {
            if (!_archivesCleaned && _archives.CleanLeftovers() is > 0 and var n) Log.Info($"archive: removed {n} unfinished result(s) of an earlier run");
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { Log.Warn($"archive: cleaning up: {ex.Message}"); }
        _archivesCleaned = true;
        _archives.TellInterrupted();
    }

    private void MapArchives(WebApplication app)
    {
        // What this PC can do. An older host answers 404: the phone then hides the commands.
        app.MapGet("/api/archive", async () =>
        {
            var (create, extract) = await Task.Run(ArchiveJobs.Formats);
            return Json(new { create, extract });
        });

        app.MapGet("/api/archive/list", async (string? path, HttpContext ctx) =>
        {
            var file = ProjectFiles.Normalize(path);
            if (file == null) return Error(400, "절대 경로가 필요합니다");
            try { return Json(await Task.Run(() => ArchiveJobs.Contents(file, ctx.RequestAborted))); }
            catch (OperationCanceledException) { return Results.StatusCode(499); }
            catch (ArchiveException ex) { return Json(new { error = ex.Message, code = ex.Code }, 422); }
            catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException) { return Error(404, $"파일이 없습니다: {file}"); }
            catch (UnauthorizedAccessException) { return Error(403, $"접근 권한이 없습니다: {file}"); }
            catch (IOException ex) { return Error(400, ex.Message); }
        });

        app.MapPost("/api/archive/compress", async (HttpContext ctx) =>
        {
            var req = await ReadBody<CompressRequest>(ctx);
            var paths = (req?.Paths ?? []).Select(ProjectFiles.Normalize).ToList();
            var dest = ProjectFiles.Normalize(req?.Dest);
            if (req == null || dest == null || paths.Count == 0 || paths.Any(p => p == null)) return Error(400, "절대 경로가 필요합니다");
            if (ProjectFiles.ValidateName(req.Name) is { } bad) return Error(400, bad);
            var (create, _) = await Task.Run(ArchiveJobs.Formats);
            if (req.Format == null || !create.Contains(req.Format)) return Error(400, $"이 PC에서 만들 수 없는 형식입니다: {req.Format}");
            return StartArchive(ctx, dest, owner => _archives.Compress(paths.Select(p => p!).ToList(), dest, req.Name!, req.Format, owner));
        });

        app.MapPost("/api/archive/extract", async (HttpContext ctx) =>
        {
            var req = await ReadBody<ExtractRequest>(ctx);
            var file = ProjectFiles.Normalize(req?.Path);
            var dest = ProjectFiles.Normalize(req?.Dest);
            if (file == null || dest == null) return Error(400, "절대 경로가 필요합니다");
            ArchiveConflict? conflict = null;
            if (req!.Conflict != null)
            {
                conflict = req.Conflict switch { "skip" => ArchiveConflict.Skip, "rename" => ArchiveConflict.Rename, "overwrite" => ArchiveConflict.Overwrite, _ => null };
                if (conflict == null) return Error(400, $"모르는 값입니다: {req.Conflict}");
            }
            if (!File.Exists(file)) return Error(404, $"파일이 없습니다: {file}");
            return StartArchive(ctx, dest, owner => _archives.Extract(file, dest, conflict, owner));
        });

        // The phone's own jobs: running ones and those it has not shown the end of.
        app.MapGet("/api/archive/jobs", (HttpContext ctx) => Json(new { jobs = _archives.List(AuthOf(ctx).DeviceId).Select(j => j.View()).ToList() }));

        // Cancels a job that is not over; a finished one is forgotten (its end was shown).
        app.MapDelete("/api/archive/jobs/{id}", (HttpContext ctx, string id) =>
            _archives.Remove(id, AuthOf(ctx).DeviceId) ? Json(new { ok = true }) : Error(404, "작업이 없습니다"));
    }

    private IResult StartArchive(HttpContext ctx, string dest, Func<string?, ArchiveJob> start)
    {
        if (!Directory.Exists(dest)) return Error(404, $"폴더가 없습니다: {dest}");
        var owner = AuthOf(ctx).DeviceId;
        try
        {
            var job = start(owner);
            Log.Info($"archive: {job.Kind} {job.Name} in {dest} started by {owner ?? "local"}");
            return Json(job.View());
        }
        catch (ArchiveException ex) { return Error(409, ex.Message); }
    }

    private void ArchiveEnded(ArchiveJob job)
    {
        Log.Info($"archive: {job.Kind} {job.Name}: {job.State}, {job.Items} file(s), {job.Notes.Count} note(s){(job.Result != null ? " -> " + job.Result : "")}{(job.Error != null ? ": " + job.Error : "")}");
        if (job.State == ArchiveJob.Done && job.Result != null) _chatRunner.NoteUserFile(job.Result);
        if (job.State == ArchiveJob.Cancelled || job.Owner == null || (job.Ended - job.Started < ArchiveNotifyAfter && job.Code != ArchiveException.Interrupted)) return;
        var what = job.Kind == ArchiveJob.Compress ? "압축" : "압축 풀기";
        _events.Add(new AgentEventDto
        {
            SessionId = ArchiveEventPrefix + job.Id, Title = job.Name, Cwd = job.Dir, State = AgentStates.Done, DeviceId = job.Owner,
            Failed = job.State == ArchiveJob.Failed ? true : null,
            Preview = job.State == ArchiveJob.Failed ? $"{what} 실패: {job.Error}"
                : $"{what} 완료 · 파일 {job.Items}개" + (job.Notes.Count > 0 ? $" · 확인할 항목 {job.Notes.Count}개" : ""),
            Time = Ids.IsoNow(),
        });
    }
}
