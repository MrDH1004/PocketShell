using System.Diagnostics;
using System.Security.Principal;
using System.Text;

namespace Pkshell.Tests;

/// <summary>
/// The tests' own items in the Recycle Bin, found by their original path ($I files) under a folder the test made.
/// Nothing else in the bin is touched.
/// </summary>
internal static class TestBin
{
    /// <param name="Info">$I… file (original path).</param>
    /// <param name="Data">$R… the folder itself.</param>
    public sealed record Item(string Info, string Data, string Original);

    private static string BinOf(string path) =>
        Path.Combine(Path.GetPathRoot(path)!, "$Recycle.Bin", WindowsIdentity.GetCurrent().User!.Value);

    public static List<Item> Items(string under)
    {
        var bin = BinOf(under);
        var found = new List<Item>();
        if (!Directory.Exists(bin)) return found;
        var prefix = under.TrimEnd('\\') + "\\";
        foreach (var info in Directory.GetFiles(bin, "$I*"))
        {
            byte[] b;
            try { b = File.ReadAllBytes(info); }
            catch (IOException) { continue; } // another item, being written or emptied right now
            if (b.Length < 28 || BitConverter.ToInt64(b, 0) != 2) continue; // version 2: int length at 24, then the path
            int chars = BitConverter.ToInt32(b, 24);
            if (chars <= 1 || 28 + chars * 2 > b.Length) continue;
            var original = Encoding.Unicode.GetString(b, 28, (chars - 1) * 2);
            if (original.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                found.Add(new Item(info, Path.Combine(bin, "$R" + Path.GetFileName(info)[2..]), original));
        }
        return found;
    }

    public static void Restore(Item i)
    {
        Directory.Move(i.Data, i.Original);
        File.Delete(i.Info);
    }

    public static void Purge(string under)
    {
        foreach (var i in Items(under))
        {
            DeleteTree(i.Data);
            File.Delete(i.Info);
        }
    }

    public static void DeleteTree(string dir)
    {
        if (!Directory.Exists(dir)) return;
        foreach (var f in Directory.EnumerateFiles(dir, "*", new EnumerationOptions { RecurseSubdirectories = true, AttributesToSkip = FileAttributes.ReparsePoint }))
            File.SetAttributes(f, FileAttributes.Normal); // git's read-only objects
        Directory.Delete(dir, recursive: true);
    }

    public static void Junction(string link, string target)
    {
        using var p = Process.Start(new ProcessStartInfo("cmd.exe", $"/c mklink /J \"{link}\" \"{target}\"") { CreateNoWindow = true, UseShellExecute = false, RedirectStandardOutput = true })!;
        p.WaitForExit();
        if (p.ExitCode != 0) throw new IOException("mklink failed");
    }
}
