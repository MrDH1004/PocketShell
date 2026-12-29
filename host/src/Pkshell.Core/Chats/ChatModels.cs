using System.Text.Json;
using System.Text.RegularExpressions;
using Pkshell.Core.Util;

namespace Pkshell.Core.Chats;

/// <summary>A model a chat can answer with: the id passed to the CLI and the name shown on the phone.</summary>
public sealed record ChatModel(string Id, string Name);

/// <summary>
/// The models a chat may use (DESIGN §16). Only ids on these lists ever reach the CLI's <c>--model</c> / <c>-m</c>.
/// <para>Claude: the Claude Code aliases (<c>claude --help</c>: "an alias for the latest model"), default Sonnet.</para>
/// <para>Codex: "" = the CLI default (config.toml), plus the models Codex lists in its own picker cache
/// (<c>~/.codex/models_cache.json</c>, <c>visibility:"list"</c>).</para>
/// </summary>
public static class ChatModels
{
    public const string ClaudeDefault = "sonnet";

    public static readonly IReadOnlyList<ChatModel> Claude =
    [
        new("sonnet", "Sonnet"), new("opus", "Opus"), new("haiku", "Haiku"), new("fable", "Fable"),
    ];

    public static readonly ChatModel CodexDefault = new("", "기본");

    private static readonly Regex SafeId = new("^[a-z0-9][a-z0-9._-]{0,63}$", RegexOptions.CultureInvariant);
    private static readonly object CacheGate = new();
    private static DateTime _cacheTime;
    private static IReadOnlyList<ChatModel> _codexCached = [];
    private static Dictionary<string, List<string>> _codexEfforts = new();

    /// <summary>The choices for an engine, the default first.</summary>
    public static IReadOnlyList<ChatModel> For(string engine) =>
        engine == ChatEngines.Codex ? [CodexDefault, .. CodexListed()] : Claude;

    /// <summary>
    /// The value to store for a requested model: the id when allowed, "" → null (Codex default), or false when
    /// the model is not on the engine's list.
    /// </summary>
    public static bool TryNormalize(string engine, string? requested, out string? stored)
    {
        var id = requested?.Trim().ToLowerInvariant() ?? "";
        stored = id.Length == 0 ? null : id;
        if (id.Length == 0) return engine == ChatEngines.Codex;
        return For(engine).Any(m => m.Id == id);
    }

    /// <summary>The model a chat's next answer uses: Claude falls back to Sonnet (old chats), Codex to its default (null).</summary>
    public static string? Effective(ChatRecord chat)
    {
        if (chat.Engine == ChatEngines.Claude)
            return chat.Model != null && Claude.Any(m => m.Id == chat.Model) ? chat.Model : ClaudeDefault;
        return chat.Model != null && SafeId.IsMatch(chat.Model) && CodexListed().Any(m => m.Id == chat.Model) ? chat.Model : null;
    }

    /// <summary>The visible models in a Codex models_cache.json, in its order; unsafe ids are dropped.</summary>
    public static List<ChatModel> ParseCodexCache(string json)
    {
        var list = new List<ChatModel>();
        using var doc = JsonDocument.Parse(json);
        if (!doc.RootElement.TryGetProperty("models", out var models) || models.ValueKind != JsonValueKind.Array) return list;
        foreach (var m in models.EnumerateArray())
        {
            if (m.ValueKind != JsonValueKind.Object) continue;
            var slug = m.TryGetProperty("slug", out var s) && s.ValueKind == JsonValueKind.String ? s.GetString() : null;
            var vis = m.TryGetProperty("visibility", out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
            if (slug == null || vis != "list" || !SafeId.IsMatch(slug) || list.Any(x => x.Id == slug)) continue;
            var name = m.TryGetProperty("display_name", out var d) && d.ValueKind == JsonValueKind.String ? d.GetString() : null;
            list.Add(new ChatModel(slug, string.IsNullOrWhiteSpace(name) ? slug : name.Trim()));
        }
        return list;
    }

    /// <summary>The reasoning efforts per listed model (<c>supported_reasoning_levels</c>) in a Codex models_cache.json.</summary>
    public static Dictionary<string, List<string>> ParseCodexEfforts(string json)
    {
        var map = new Dictionary<string, List<string>>();
        var listed = ParseCodexCache(json).Select(m => m.Id).ToHashSet();
        using var doc = JsonDocument.Parse(json);
        foreach (var m in doc.RootElement.Arr("models"))
        {
            if (m.Str("slug") is { } slug && listed.Contains(slug))
                map[slug] = m.Arr("supported_reasoning_levels").Select(l => l.Str("effort")).OfType<string>().ToList();
        }
        return map;
    }

    /// <summary>The efforts a Codex model takes; for the CLI's default model (null) those every listed model takes.</summary>
    internal static IReadOnlyCollection<string> CodexEfforts(string? model)
    {
        CodexListed();
        lock (CacheGate)
        {
            if (model != null) return _codexEfforts.TryGetValue(model, out var own) ? own : [];
            return _codexEfforts.Count == 0 ? [] : _codexEfforts.Values.Aggregate((IEnumerable<string>)_codexEfforts.Values.First(), (a, b) => a.Intersect(b)).ToList();
        }
    }

    /// <summary>Codex's listed models from its cache file (re-read when the file changes); empty when there is none.</summary>
    private static IReadOnlyList<ChatModel> CodexListed()
    {
        var home = Environment.GetEnvironmentVariable("CODEX_HOME");
        if (string.IsNullOrWhiteSpace(home))
            home = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".codex");
        var path = Path.Combine(home, "models_cache.json");
        lock (CacheGate)
        {
            try
            {
                var time = File.Exists(path) ? File.GetLastWriteTimeUtc(path) : default;
                if (time == default) return _codexCached = [];
                if (time == _cacheTime) return _codexCached;
                var json = File.ReadAllText(path);
                _codexCached = ParseCodexCache(json);
                _codexEfforts = ParseCodexEfforts(json);
                _cacheTime = time;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
            {
                Log.Warn($"codex models_cache.json unreadable: {ex.Message}");
            }
            return _codexCached;
        }
    }
}
