using System.Text;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Pkshell.Core.Chats;
using Pkshell.Core.Projects;
using Pkshell.Core.Sessions;
using Pkshell.Core.Util;

namespace Pkshell.Server;

/// <summary>
/// General chat (DESIGN §16): ChatGPT-like conversations answered by the PC's Claude Code / Codex CLI, one folder per
/// chat. Guests never get here (ShareAccess lists no /api/chats path). Prompt text is never logged, only lengths.
/// </summary>
public sealed partial class HostServer
{
    /// <summary>Longest a live poll waits for a change (under the phone's 15 s read timeout).</summary>
    private static readonly TimeSpan ChatPollWait = TimeSpan.FromSeconds(10);

    private sealed class ChatCreateRequest
    {
        public string? Engine { get; set; }
        public string? Title { get; set; }
        public string? Project { get; set; }
    }

    private sealed class ChatRedoRequest
    {
        /// <summary>The question to replace.</summary>
        public string? MessageId { get; set; }
        /// <summary>The edited question; null = answer the same one again.</summary>
        public string? Text { get; set; }
        public List<string>? Files { get; set; }
    }

    private sealed class ChatApprovalRequest
    {
        /// <summary>The request shown to the user (<c>live.approvals[].id</c>).</summary>
        public string? Id { get; set; }
        public bool? Approve { get; set; }
    }

    private sealed class ChatSettingsRequest
    {
        public string? Instructions { get; set; }
    }

    private sealed class ChatProjectRequest
    {
        public string? Name { get; set; }
        public string? Instructions { get; set; }
    }

    private sealed class ChatSendRequest
    {
        public string? Text { get; set; }
        public List<string>? Files { get; set; }
        public string? Key { get; set; }
    }

    private sealed class ChatUpdateRequest
    {
        public string? Title { get; set; }
        public bool? Pinned { get; set; }
        /// <summary>A model id from the chat's <c>models</c> ("" = Codex default); null = unchanged.</summary>
        public string? Model { get; set; }
        /// <summary>An id from the chat's <c>efforts</c> ("" = default); null = unchanged.</summary>
        public string? Effort { get; set; }
        /// <summary>An id from the chat's <c>styles</c> ("" = default); null = unchanged.</summary>
        public string? Style { get; set; }
        /// <summary>A project id, "" = no project; null = unchanged.</summary>
        public string? Project { get; set; }
    }

    /// <summary>Session id prefix of a finished chat answer in GET /api/events.</summary>
    private const string ChatEventPrefix = "chat-";

    /// <summary>A finished (or failed) answer goes to the phones like a finished AI turn.</summary>
    private void RecordChatEvent(ChatRecord c, string? status)
    {
        var text = c.Messages.LastOrDefault(m => m.Role == ChatRoles.Assistant)?.Text ?? "";
        _events.Add(new AgentEventDto
        {
            SessionId = ChatEventPrefix + c.Id, Title = c.Title, Agent = c.Engine, State = AgentStates.Done,
            Preview = (status == ChatStatuses.Error ? "오류: " : "") + (text.Length > 400 ? text[..400] + "…" : text), Time = Ids.IsoNow(),
        });
    }

    /// <summary>A tool call that waits for the user, shown like an AI CLI's own permission prompt (chat-aware phones only).</summary>
    private void RecordChatApproval(ChatRecord c, ChatApproval a) => _events.Add(new AgentEventDto
    {
        SessionId = ChatEventPrefix + c.Id, Title = c.Title, Agent = c.Engine, State = AgentStates.Waiting, Prompt = a.Prompt(), Time = Ids.IsoNow(),
    });

    private static readonly IReadOnlyDictionary<string, string> ChatNotices = new Dictionary<string, string>
    {
        [ChatEngines.Claude] = "Claude: PC 파일은 바로 읽고 씀 · 명령(이동·삭제·실행)은 폰에서 승인",
        [ChatEngines.Codex] = "Codex: PC 파일 읽기 가능 · 쓰기는 챗 폴더만 · 명령은 인터넷 없음\nPC 파일 정리·수정은 Claude 챗에서",
    };

    private object ProjectView(ChatProject p)
    {
        var folder = _chatProjects.FilesFolder(p.Id)!;
        return new
        {
            p.Id, p.Name, p.Instructions, folder,
            files = Directory.Exists(folder)
                ? new DirectoryInfo(folder).EnumerateFiles().OrderBy(f => f.Name, StringComparer.OrdinalIgnoreCase).Select(f => new { f.Name, size = f.Length }).ToList()
                : [],
        };
    }

    private object ChatView(ChatRecord c) => new
    {
        c.Id, c.Title, c.Engine, c.Created, c.Updated, c.Pinned, c.SessionId, c.Messages,
        model = ChatModels.Effective(c) ?? "",
        models = ChatModels.For(c.Engine),
        effort = ChatEfforts.Effective(c) ?? "",
        efforts = ChatEfforts.For(c),
        style = c.Style ?? "",
        styles = ChatStyles.All,
        project = _chatProjects.Get(c.ProjectId) is { } p ? new { p.Id, p.Name } : null,
        versions = _chats.Versions(c.Id).Select(v => new
        {
            v.Id, v.Time, count = v.Messages.Count(m => m.Role == ChatRoles.User),
            preview = ChatStreamParsers.OneLine(v.Messages.LastOrDefault(m => m.Role == ChatRoles.User)?.Text, 80),
        }),
        folder = _chats.Folder(c.Id),
        notice = ChatNotices.GetValueOrDefault(c.Engine),
        live = _chatRunner.Live(c.Id)?.Snapshot(),
    };

    private object ChatSummaryView(ChatSummary s) => new
    {
        s.Id, s.Title, s.Engine, s.Created, s.Updated, s.Pinned, s.Count, s.Preview, project = s.ProjectId,
        running = _chatRunner.IsRunning(s.Id),
        waiting = _chatRunner.Live(s.Id)?.Snapshot() is { Running: true, Approvals.Count: > 0 },
    };

    private static List<string> ChatEnginesInstalled() =>
        ProjectStore.DetectAgents().Select(a => a.Id).Where(ChatEngines.Valid).ToList();

    private void MapChats(WebApplication app)
    {
        app.MapGet("/api/chats", (string? q) => Json(new
        {
            chats = _chats.List(q).Select(ChatSummaryView).ToList(),
            engines = ChatEnginesInstalled(),
            projects = _chatProjects.List().Select(p => new { p.Id, p.Name }).ToList(),
            root = _chats.Root,
            notices = ChatNotices,
        }));

        app.MapPost("/api/chats", async (HttpContext ctx) =>
        {
            var req = await ReadBody<ChatCreateRequest>(ctx);
            var engine = req?.Engine?.Trim().ToLowerInvariant();
            if (!ChatEngines.Valid(engine)) return Error(400, "engine은 claude 또는 codex입니다");
            if (!ChatEnginesInstalled().Contains(engine!)) return Error(400, $"PC에서 {engine} CLI를 찾을 수 없습니다");
            var project = string.IsNullOrEmpty(req?.Project) ? null : req.Project;
            if (project != null && _chatProjects.Get(project) == null) return Error(400, "프로젝트가 없습니다");
            try
            {
                var c = _chats.Create(engine!, req?.Title, project);
                Log.Info($"chat {c.Id} created ({c.Engine}) by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(ChatView(c));
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Error(500, "챗 폴더를 만들지 못했습니다: " + ex.Message);
            }
        });

        app.MapGet("/api/chats/{id}", (string id) =>
            _chats.Get(id) is { } c ? Json(ChatView(c)) : Error(404, "챗이 없습니다"));

        // Live answer: returns at once when it changed since rev `since`, else waits up to ChatPollWait.
        app.MapGet("/api/chats/{id}/live", async (HttpContext ctx, string id, long? since) =>
        {
            if (!ChatStore.ValidId(id)) return Error(404, "챗이 없습니다");
            var run = _chatRunner.Live(id);
            if (run == null) return Json(new { rev = 0, running = false, parts = Array.Empty<object>() });
            try { return Json(await run.WaitAsync(since ?? -1, ChatPollWait, ctx.RequestAborted)); }
            catch (OperationCanceledException) { return Results.StatusCode(499); }
        });

        app.MapPost("/api/chats/{id}/send", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<ChatSendRequest>(ctx);
            if (req == null) return Error(400, "요청 본문이 없습니다");
            if (_chats.Get(id) == null) return Error(404, "챗이 없습니다");
            var (run, status, error) = _chatRunner.Start(id, req.Text ?? "", req.Files, key: req.Key);
            if (run == null) return Error(status, error ?? "보내지 못했습니다");
            return Json(run.Snapshot());
        });

        // 질문 편집 / 다시 답변: replaces an earlier question; the conversation from it on is kept as an earlier version.
        app.MapPost("/api/chats/{id}/redo", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<ChatRedoRequest>(ctx);
            if (string.IsNullOrEmpty(req?.MessageId)) return Error(400, "messageId가 필요합니다");
            var (run, status, error) = _chatRunner.Start(id, req.Text, req.Files, req.MessageId);
            return run == null ? Error(status, error ?? "보내지 못했습니다") : Json(run.Snapshot());
        });

        // 이전 버전으로: swaps the conversation (and the AI's memory of it) with a kept one.
        app.MapPost("/api/chats/{id}/versions/{version}", (HttpContext ctx, string id, string version) =>
        {
            if (_chatRunner.IsRunning(id)) return Error(409, "답변이 끝난 뒤에 바꿀 수 있습니다");
            if (!_chats.Restore(id, version) || _chats.Get(id) is not { } c) return Error(404, "이전 버전이 없습니다");
            Log.Info($"chat {id}: earlier version {version} by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(ChatView(c));
        });

        // A small picture for the conversation (PNG / JPEG / GIF / BMP in the chat folder); 415 when Windows cannot read it.
        app.MapGet("/api/chats/{id}/thumb", (string id, string? path) =>
        {
            if (_chats.Folder(id) is not { } folder || ChatRunner.AttachmentPath(folder, path ?? "") is not { } rel) return Error(404, "그림이 없습니다");
            return ChatThumbs.Jpeg(Path.Combine(folder, rel)) is { } jpeg ? Results.Bytes(jpeg, "image/jpeg") : Error(415, "작은 그림을 만들 수 없습니다");
        });

        // 모든 챗 지침. (The fixed "settings" path wins over /api/chats/{id}; chat ids start with a date.)
        app.MapGet("/api/chats/settings", () => Json(new { instructions = _chats.PersonalInstructions() }));
        app.MapPut("/api/chats/settings", async (HttpContext ctx) =>
        {
            var req = await ReadBody<ChatSettingsRequest>(ctx);
            if (req?.Instructions == null) return Error(400, "instructions가 필요합니다");
            if (!_chats.SetPersonalInstructions(req.Instructions)) return Error(400, $"지침은 {ChatInstructions.MaxChars}자까지입니다");
            Log.Info($"chats: instructions ({req.Instructions.Length} chars) by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { instructions = _chats.PersonalInstructions() });
        });

        app.MapPost("/api/chat-projects", async (HttpContext ctx) =>
        {
            var req = await ReadBody<ChatProjectRequest>(ctx);
            if (_chatProjects.Create(req?.Name) is not { } p) return Error(400, "프로젝트 이름을 입력하세요");
            Log.Info($"chat project {p.Id} created by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(ProjectView(p));
        });
        app.MapGet("/api/chat-projects/{pid}", (string pid) =>
            _chatProjects.Get(pid) is { } p ? Json(ProjectView(p)) : Error(404, "프로젝트가 없습니다"));
        app.MapPut("/api/chat-projects/{pid}", async (HttpContext ctx, string pid) =>
        {
            var req = await ReadBody<ChatProjectRequest>(ctx);
            if (_chatProjects.Get(pid) == null) return Error(404, "프로젝트가 없습니다");
            if (!_chatProjects.Update(pid, req?.Name, req?.Instructions)) return Error(400, $"이름을 입력하고 지침은 {ChatInstructions.MaxChars}자까지 쓰세요");
            return _chatProjects.Get(pid) is { } p ? Json(ProjectView(p)) : Error(404, "프로젝트가 없습니다");
        });
        app.MapDelete("/api/chat-projects/{pid}", (HttpContext ctx, string pid) =>
        {
            try
            {
                if (!_chatProjects.Delete(pid)) return Error(404, "프로젝트가 없습니다");
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Error(409, "프로젝트를 지우지 못했습니다(열려 있는 파일?): " + ex.Message);
            }
            Log.Info($"chat project {pid} deleted by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { deleted = true });
        });

        // 승인 / 거절 of one waiting tool call; 409 when that very request no longer waits (answered, timed out, stopped).
        app.MapPost("/api/chats/{id}/approval", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<ChatApprovalRequest>(ctx);
            if (string.IsNullOrEmpty(req?.Id) || req.Approve is not { } approve) return Error(400, "id와 approve가 필요합니다");
            if (_chatRunner.Live(id)?.Answer(req.Id, approve ? ChatAnswer.Approved : ChatAnswer.Refused) != true)
                return Error(409, "이미 답했거나 끝난 요청입니다");
            Log.Info($"chat {id}: request {req.Id} {(approve ? "approved" : "refused")} by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { answered = true });
        });

        app.MapPost("/api/chats/{id}/stop", (HttpContext ctx, string id) =>
        {
            if (!_chatRunner.Stop(id)) return Json(new { stopped = false });
            Log.Info($"chat {id}: stop by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { stopped = true });
        });

        app.MapPut("/api/chats/{id}", async (HttpContext ctx, string id) =>
        {
            var req = await ReadBody<ChatUpdateRequest>(ctx);
            if (req == null) return Error(400, "요청 본문이 없습니다");
            if (_chats.Get(id) == null) return Error(404, "챗이 없습니다");
            if (req.Title != null && !_chats.Rename(id, req.Title)) return Error(400, "이름을 입력하세요");
            if (req.Pinned is { } pin) _chats.SetPinned(id, pin);
            if (req.Model != null)
            {
                if (!_chats.SetModel(id, req.Model)) return Error(400, "이 챗에서 쓸 수 없는 모델입니다");
                Log.Info($"chat {id}: model {(req.Model.Length > 0 ? req.Model : "default")} by {AuthOf(ctx).DeviceId ?? "local"}");
            }
            if (req.Effort != null && !_chats.SetEffort(id, req.Effort)) return Error(400, "이 모델에서 쓸 수 없는 생각 수준입니다");
            if (req.Style != null && !_chats.SetStyle(id, req.Style)) return Error(400, "없는 답변 스타일입니다");
            if (req.Project != null)
            {
                if (req.Project.Length > 0 && _chatProjects.Get(req.Project) == null) return Error(400, "프로젝트가 없습니다");
                _chats.SetProject(id, req.Project.Length > 0 ? req.Project : null);
            }
            return _chats.Get(id) is { } c ? Json(ChatView(c)) : Error(404, "챗이 없습니다");
        });

        app.MapDelete("/api/chats/{id}", async (HttpContext ctx, string id) =>
        {
            if (_chats.Get(id) == null) return Error(404, "챗이 없습니다");
            await _chatRunner.StopAndWaitAsync(id, TimeSpan.FromSeconds(10));
            try
            {
                if (!_chats.Delete(id)) return Error(404, "챗이 없습니다");
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Error(409, "챗 폴더를 지우지 못했습니다(열려 있는 파일?): " + ex.Message);
            }
            Log.Info($"chat {id} deleted by {AuthOf(ctx).DeviceId ?? "local"}");
            return Json(new { deleted = true });
        });

        // 터미널로 이어가기: a normal terminal session in the chat folder continuing the same CLI conversation.
        app.MapPost("/api/chats/{id}/terminal", (HttpContext ctx, string id) =>
        {
            var c = _chats.Get(id);
            var folder = _chats.Folder(id);
            if (c == null || folder == null) return Error(404, "챗이 없습니다");
            if (_chatRunner.IsRunning(id)) return Error(409, "답변이 끝난 뒤에 터미널로 이어갈 수 있습니다");
            try
            {
                var s = _sessions.Create(new CreateSessionRequest { Cwd = folder, Title = c.Title.Length > 0 ? c.Title : "챗" });
                s.WriteWhenSized(Encoding.UTF8.GetBytes(ChatRunner.TerminalCommand(c) + "\r"));
                Log.Info($"chat {id}: continued in terminal session {s.Id} by {AuthOf(ctx).DeviceId ?? "local"}");
                return Json(s.Snapshot());
            }
            catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception)
            {
                Log.Error($"chat {id}: terminal failed: {ex.Message}");
                return Error(400, ex.Message);
            }
        });
    }
}
