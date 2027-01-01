namespace Pkshell.Core.Sessions;

public sealed class ClientDto
{
    public string Id { get; set; } = "";
    public string Type { get; set; } = "";
    public int Cols { get; set; }
    public int Rows { get; set; }
}

/// <summary>Session JSON contract (DESIGN §3). Also the on-disk meta.json format.</summary>
public sealed class SessionDto
{
    public string Id { get; set; } = "";
    public string Kind { get; set; } = "host";
    public string Title { get; set; } = "";
    public string Shell { get; set; } = "";
    public string Cwd { get; set; } = "";
    public string State { get; set; } = "running";
    public string CreatedAt { get; set; } = "";
    public string LastActivity { get; set; } = "";
    public int Cols { get; set; }
    public int Rows { get; set; }
    public List<ClientDto> Clients { get; set; } = new();
    public int? Pid { get; set; }
    public string? ResumedFrom { get; set; }
    /// <summary>AI CLI ("claude" | "gpt"): running in an external console, or running in a host session when the host
    /// ended it (history; resume continues it). Else null.</summary>
    public string? Agent { get; set; }
    /// <summary>Live AI CLI sessions only: "working" | "waiting" | "done" (<see cref="AgentStates"/>), null when unknown.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public string? AgentState { get; set; }
    /// <summary>When <see cref="AgentState"/> began (ISO UTC).</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public string? AgentStateSince { get; set; }
    /// <summary>The question shown while <see cref="AgentState"/> is "waiting".</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public PromptDto? Prompt { get; set; }
    /// <summary>The session's folder may be deleted with it (DELETE ...?folder=1): a folder right under a project root.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingDefault)]
    public bool FolderDeletable { get; set; }
    /// <summary>Web servers running in the session's folder right now (listening ports, 0.2.88+); null when none.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public List<int>? WebPorts { get; set; }
    /// <summary>People this session is shared with right now, open invitations included (owner's list only, 0.2.95+).</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingDefault)]
    public int Shares { get; set; }
    /// <summary>Answer to a new AI session request (0.2.136+): an AI CLI was already open in that folder, so this is that
    /// session (PocketShell's or a console opened on the PC) instead of a new one.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingDefault)]
    public bool Reused { get; set; }
    /// <summary>Git branch of the session's folder (owner's list only, 0.2.193+); null when not in a repository.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public string? Branch { get; set; }
    /// <summary>The folder is a linked git worktree (0.2.193+): "worktree 정리" can remove it once nothing runs there.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingDefault)]
    public bool Worktree { get; set; }
    /// <summary>Admin terminal (0.2.239+, DESIGN §20): the phone (device id) that opened it and alone may use it.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public string? AdminDevice { get; set; }
    /// <summary>Admin terminal: its id at the broker, which the phone signs to attach again.</summary>
    [System.Text.Json.Serialization.JsonIgnore(Condition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull)]
    public string? AdminSid { get; set; }
    /// <summary>What the agent wrote last (for the "done" event); not part of the session JSON.</summary>
    [System.Text.Json.Serialization.JsonIgnore]
    public string? AgentPreview { get; set; }

    /// <summary>PC windows: an AI CLI runs or ran in it, as far as this snapshot tells (its title counts too, for one
    /// inside WSL or ssh). Not part of the session JSON.</summary>
    [System.Text.Json.Serialization.JsonIgnore]
    public bool AiSeen { get; set; }

    public SessionDto Clone() => new()
    {
        Id = Id, Kind = Kind, Title = Title, Shell = Shell, Cwd = Cwd, State = State,
        CreatedAt = CreatedAt, LastActivity = LastActivity, Cols = Cols, Rows = Rows,
        Clients = Clients.Select(c => new ClientDto { Id = c.Id, Type = c.Type, Cols = c.Cols, Rows = c.Rows }).ToList(),
        Pid = Pid, ResumedFrom = ResumedFrom, Agent = Agent,
        AgentState = AgentState, AgentStateSince = AgentStateSince, Prompt = Prompt, FolderDeletable = FolderDeletable, AiSeen = AiSeen,
        AdminDevice = AdminDevice, AdminSid = AdminSid,
    };

    /// <summary>Copies a tracker's state into this snapshot.</summary>
    public SessionDto WithAgentState(ActivityTracker t)
    {
        AgentState = t.State;
        AgentStateSince = t.State == null ? null : Util.Ids.IsoUtc(t.StateSince);
        Prompt = t.Prompt;
        AgentPreview = t.Preview;
        return this;
    }
}

public sealed class CreateSessionRequest
{
    public string? Shell { get; set; }
    public string? Cwd { get; set; }
    public string? Title { get; set; }
    public int? Cols { get; set; }
    public int? Rows { get; set; }
    /// <summary>AI CLI to start in the new session ("claude" | "codex", see ProjectStore.DetectAgents); null = shell only.</summary>
    public string? Agent { get; set; }
}

/// <summary>POST /api/files/run.</summary>
public sealed class RunFileRequest
{
    public string? Path { get; set; }
    public int? Cols { get; set; }
    public int? Rows { get; set; }
}

public sealed class RunCommandRequest
{
    public string? Command { get; set; }
    /// <summary>"powershell" (default), "cmd" or "bash".</summary>
    public string? Shell { get; set; }
    public int? Cols { get; set; }
    public int? Rows { get; set; }
}

public static class ControlMessages
{
    public static string Size(int cols, int rows) => $"{{\"type\":\"size\",\"cols\":{cols},\"rows\":{rows}}}";
    public static string Exit(int code) => $"{{\"type\":\"exit\",\"code\":{code}}}";
    /// <summary>External consoles: lines that scrolled off the window before this client attached (oldest first, VtFrame row bodies).</summary>
    public static string History(IReadOnlyList<string> lines) =>
        System.Text.Json.JsonSerializer.Serialize(new { type = "history", lines });
    /// <summary>Admin terminal: the broker did not accept what the phone typed (wrong key or order); it must connect again.</summary>
    public const string InputRefused = "{\"type\":\"input-refused\"}";
    public const string ReplayEnd = "{\"type\":\"replay-end\"}";
    public static string Hello(SessionDto s) =>
        "{\"type\":\"hello\",\"session\":" + System.Text.Json.JsonSerializer.Serialize(s, Util.Json.Options) + "}";
}
