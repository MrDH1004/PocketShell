using System.Security.AccessControl;
using System.Security.Principal;

namespace Pkshell.Core.Admin;

/// <summary>Checks that only administrators (and Windows) can change a file or folder.</summary>
public static class AdminAcl
{
    /// <summary>Protected: SYSTEM and Administrators full, Users read and run; owner Administrators (an owner may always change the ACL).</summary>
    public const string FolderSddl = "O:BAG:BAD:PAI(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)(A;OICI;0x1200a9;;;BU)";

    private static readonly SecurityIdentifier TrustedInstaller = new("S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464");
    private static readonly SecurityIdentifier CreatorOwner = new(WellKnownSidType.CreatorOwnerSid, null);

    private static bool Trusted(SecurityIdentifier sid) =>
        sid.IsWellKnown(WellKnownSidType.LocalSystemSid) || sid.IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid) || sid == TrustedInstaller;

    // Anything that changes the content, the name or the ACL; also the generic bits, which appear in inherit-only entries.
    private const int WriteMask = (int)(FileSystemRights.WriteData | FileSystemRights.AppendData | FileSystemRights.WriteExtendedAttributes
        | FileSystemRights.WriteAttributes | FileSystemRights.Delete | FileSystemRights.DeleteSubdirectoriesAndFiles
        | FileSystemRights.ChangePermissions | FileSystemRights.TakeOwnership) | 0x10000000 | 0x40000000;

    /// <summary>Why <paramref name="path"/> is not safe, or null. Links (junctions, symbolic links) are never safe.</summary>
    public static string? Problem(string path)
    {
        try
        {
            var attr = File.GetAttributes(path);
            if ((attr & FileAttributes.ReparsePoint) != 0) return path + " is a link";
            FileSystemSecurity sec = (attr & FileAttributes.Directory) != 0
                ? new DirectoryInfo(path).GetAccessControl(AccessControlSections.Owner | AccessControlSections.Access)
                : new FileInfo(path).GetAccessControl(AccessControlSections.Owner | AccessControlSections.Access);
            var why = Problem(sec);
            return why == null ? null : $"{path}: {why}";
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidOperationException or SystemException) { return $"{path}: {ex.Message}"; }
    }

    internal static string? Problem(FileSystemSecurity sec)
    {
        if (sec.GetOwner(typeof(SecurityIdentifier)) is not SecurityIdentifier owner || !Trusted(owner)) return "owner is not Administrators";
        foreach (FileSystemAccessRule rule in sec.GetAccessRules(true, true, typeof(SecurityIdentifier)))
        {
            if (rule.AccessControlType != AccessControlType.Allow) continue;
            var sid = (SecurityIdentifier)rule.IdentityReference;
            if (Trusted(sid)) continue;
            // Files made inside belong to whoever could make them: only the trusted ones above.
            if (sid == CreatorOwner && (rule.PropagationFlags & PropagationFlags.InheritOnly) != 0) continue;
            if (((int)rule.FileSystemRights & WriteMask) != 0) return $"{sid} can write";
        }
        return null;
    }

    /// <summary>First problem of the folder, its parent and everything in it.</summary>
    public static string? FolderProblem(string dir)
    {
        var parent = Path.GetDirectoryName(dir);
        if (parent == null) return dir + " has no parent";
        foreach (var p in new[] { parent, dir }.Concat(Directory.Exists(dir) ? Directory.EnumerateFileSystemEntries(dir) : []))
            if (Problem(p) is { } why) return why;
        return null;
    }

    /// <summary>Sets <see cref="FolderSddl"/> on the folder and plain inheritance on the files in it. Needs elevation.</summary>
    public static void Protect(string dir)
    {
        if ((File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0) throw new InvalidOperationException(dir + " is a link");
        var sec = new DirectorySecurity();
        sec.SetSecurityDescriptorSddlForm(FolderSddl, AccessControlSections.Owner | AccessControlSections.Group | AccessControlSections.Access);
        new DirectoryInfo(dir).SetAccessControl(sec);
        foreach (var f in Directory.EnumerateFileSystemEntries(dir))
        {
            if ((File.GetAttributes(f) & (FileAttributes.ReparsePoint | FileAttributes.Directory)) != 0) throw new InvalidOperationException("unexpected entry: " + f);
            var fs = new FileSecurity();
            fs.SetSecurityDescriptorSddlForm("O:BAG:BAD:AI", AccessControlSections.Owner | AccessControlSections.Group | AccessControlSections.Access);
            new FileInfo(f).SetAccessControl(fs);
        }
    }
}
