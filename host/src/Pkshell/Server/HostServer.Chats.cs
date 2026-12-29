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
    }

    private sealed class ChatSendRequest
    {
        public string? Text { get; set; }
        public List<string>? Files { get; set; }
    }

    private sealed class ChatUpdateRequest
    {
        public string? Title { get; set; }
        public bool? Pinned { get; set; }
        /// <summary>A model id from the chat's <c>models</c> ("" = Codex default); null = unchanged.</summary>
        public string? Model { get; set; }
    }

    private object ChatView(ChatRecord c) => new
    {
        c.Id, c.Title, c.Engine, c.Created, c.Updated, c.Pinned, c.SessionId, c.Messages,
        model = ChatModels.Effective(c) ?? "",
        models = ChatModels.For(c.Engine),
        folder = _chats.Folder(c.Id),
        live = _chatRunner.Live(c.Id)?.Snapshot(),
    };

    private object ChatSummaryView(ChatSummary s) => new
    {
        s.Id, s.Title, s.Engine, s.Created, s.Updated, s.Pinned, s.Count, s.Preview,
        running = _chatRunner.IsRunning(s.Id),
    };

    private static List<string> ChatEnginesInstalled() =>
        ProjectStore.DetectAgents().Select(a => a.Id).Where(ChatEngines.Valid).ToList();

    private void MapChats(WebApplication app)
    {
        app.MapGet("/api/chats", (string? q) => Json(new
        {
            chats = _chats.List(q).Select(ChatSummaryView).ToList(),
            engines = ChatEnginesInstalled(),
            root = _chats.Root,
        }));

        app.MapPost("/api/chats", async (HttpContext ctx) =>
        {
            var req = await ReadBody<ChatCreateRequest>(ctx);
            var engine = req?.Engine?.Trim().ToLowerInvariant();
            if (!ChatEngines.Valid(engine)) return Error(400, "engine은 claude 또는 codex입니다");
            if (!ChatEnginesInstalled().Contains(engine!)) return Error(400, $"PC에서 {engine} CLI를 찾을 수 없습니다");
            try
            {
                var c = _chats.Create(engine!, req?.Title);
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
            var (run, status, error) = _chatRunner.Start(id, req.Text ?? "", req.Files);
            if (run == null) return Error(status, error ?? "보내지 못했습니다");
            return Json(run.Snapshot());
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
