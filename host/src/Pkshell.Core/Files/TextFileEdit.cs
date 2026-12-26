using System.Text;
using Pkshell.Core.Util;

namespace Pkshell.Core.Files;

/// <summary>The file is not the version the phone loaded (someone else changed it). <see cref="CurrentSha256"/> is what it is now.</summary>
public sealed class FileChangedException(string currentSha256)
    : IOException("불러온 뒤에 PC에서 파일이 바뀌었습니다")
{
    public string CurrentSha256 { get; } = currentSha256;
}

/// <summary>Reply of <c>PUT /api/files/content</c>: the saved file's new version.</summary>
public sealed record TextWriteResult(string Path, string Sha256, long Size, string Modified);

/// <summary>
/// Saves a text file edited on the phone (DESIGN §4). The phone sends the exact bytes to write (it keeps the BOM and
/// line endings) and the SHA-256 of the bytes it loaded; a different file on disk is a conflict, never overwritten
/// unless <c>force</c>. The new bytes go to a temp file in the same folder that then replaces the original, so a
/// failure leaves the original untouched.
/// </summary>
public static class TextFileEdit
{
    /// <summary>Largest file that can be edited (the phone checks the same).</summary>
    public const int MaxBytes = 1 << 20;

    private static readonly UTF8Encoding StrictUtf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: true);

    public static TextWriteResult Write(string path, byte[] content, string? expectedSha256, bool force)
    {
        if (!force && string.IsNullOrWhiteSpace(expectedSha256)) throw new ArgumentException("불러온 파일의 버전(expected)이 필요합니다");
        if (content.Length > MaxBytes) throw new InvalidDataException($"{MaxBytes >> 20} MB보다 큰 파일은 편집할 수 없습니다");
        try { StrictUtf8.GetCharCount(content); }
        catch (DecoderFallbackException) { throw new ArgumentException("UTF-8 텍스트만 저장할 수 있습니다"); }

        // A link is edited at its target (size check and replace apply to the real file, the link stays).
        if (new FileInfo(path).LinkTarget != null && File.ResolveLinkTarget(path, returnFinalTarget: true) is { } target) path = target.FullName;
        var info = new FileInfo(path);
        // Edits only: an existing file, never a folder; a big file is never replaced by a phone edit, even when forced.
        if (!info.Exists) throw new FileNotFoundException($"파일이 없습니다: {path}");
        if (info.Length > MaxBytes) throw new InvalidDataException($"{MaxBytes >> 20} MB보다 큰 파일은 편집할 수 없습니다");
        lock (Gate) return WriteChecked(path, info, content, expectedSha256, force);
    }

    /// <summary>One save at a time: two phones saving the same version cannot both pass the check.</summary>
    private static readonly object Gate = new();

    private static TextWriteResult WriteChecked(string path, FileInfo info, byte[] content, string? expectedSha256, bool force)
    {
        if (!force)
        {
            var current = Ids.Sha256Hex(File.ReadAllBytes(path));
            if (!string.Equals(current, expectedSha256!.Trim(), StringComparison.OrdinalIgnoreCase)) throw new FileChangedException(current);
        }

        var dir = info.DirectoryName ?? throw new DirectoryNotFoundException(path);
        var tmp = System.IO.Path.Combine(dir, $".{info.Name}.{Guid.NewGuid():N}.pkedit");
        try
        {
            using (var fs = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                fs.Write(content);
                fs.Flush(flushToDisk: true);
            }
            try
            {
                // Replace keeps the original's attributes, ACL and creation time.
                File.Replace(tmp, path, destinationBackupFileName: null, ignoreMetadataErrors: true);
            }
            catch (PlatformNotSupportedException)
            {
                File.Move(tmp, path, overwrite: true);
            }
        }
        finally
        {
            if (File.Exists(tmp))
            {
                // ReplaceFile can fail after removing the original (ERROR_UNABLE_TO_MOVE_REPLACEMENT): then the temp file
                // holds the only copy and becomes the file.
                if (File.Exists(path)) File.Delete(tmp);
                else File.Move(tmp, path);
            }
        }
        var saved = new FileInfo(path);
        return new TextWriteResult(saved.FullName, Ids.Sha256Hex(content), saved.Length, saved.LastWriteTimeUtc.ToString("o"));
    }
}
