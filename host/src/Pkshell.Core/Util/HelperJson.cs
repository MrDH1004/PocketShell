using System.Text.Json;
using System.Text.Json.Serialization;
using Pkshell.Core.External;
using Pkshell.Core.Pty;

namespace Pkshell.Core.Util;

/// <summary>Source-generated JSON for what psh-helper (Native AOT, no reflection) reads and writes. Same shape as <see cref="Json.Options"/>.</summary>
[JsonSourceGenerationOptions(JsonSerializerDefaults.Web)]
[JsonSerializable(typeof(PtySpec))]
[JsonSerializable(typeof(List<ConsoleInfo>))]
internal partial class HelperJson : JsonSerializerContext;
