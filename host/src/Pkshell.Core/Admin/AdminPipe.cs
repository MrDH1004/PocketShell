using System.ComponentModel;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Principal;
using Microsoft.Win32.SafeHandles;
using Pkshell.Core.Native;

namespace Pkshell.Core.Admin;

/// <summary>
/// The named pipe between `psh serve` and the broker. Constants checked against SDK 10.0.22621 WinBase.h.
/// </summary>
/// <remarks>
/// The user may read and write but not FILE_CREATE_PIPE_INSTANCE (0x4, same bit as FILE_APPEND_DATA and part of
/// GENERIC_WRITE), so nobody else can add a server end to the name; hence the explicit rights on both sides.
/// </remarks>
public static class AdminPipe
{
    private const uint ClientRights = 0x0012019B; // FILE_GENERIC_READ | FILE_GENERIC_WRITE without FILE_APPEND_DATA
    private const uint PIPE_ACCESS_DUPLEX = 0x3, FILE_FLAG_OVERLAPPED = 0x40000000, FILE_FLAG_FIRST_PIPE_INSTANCE = 0x00080000;
    private const uint PIPE_REJECT_REMOTE_CLIENTS = 0x8;
    private const uint SECURITY_SQOS_PRESENT = 0x00100000, SECURITY_IDENTIFICATION = 1 << 16;
    public const int MaxInstances = 20;

    /// <summary>
    /// Owner Administrators (a program without elevation cannot make such an object, so the client can tell a fake), no
    /// network logons, and a medium label so the non-elevated host may write to it.
    /// </summary>
    public static string Sddl(AdminPlace p) => p.Secure
        ? $"O:BAG:BAD:P(D;;GA;;;NU)(A;;GA;;;SY)(A;;GA;;;BA)(A;;0x{ClientRights:x};;;{p.UserSid})S:(ML;;NW;;;ME)"
        : $"D:P(D;;GA;;;NU)(A;;GA;;;{p.UserSid})";

    /// <summary>A new server end. <paramref name="first"/>: fails when the name already exists (somebody took it).</summary>
    public static NamedPipeServerStream CreateServer(AdminPlace p, bool first)
    {
        if (!ConvertStringSecurityDescriptorToSecurityDescriptor(Sddl(p), 1, out var sd, out _)) throw Win32.LastError("ConvertStringSecurityDescriptor");
        try
        {
            var sa = new SECURITY_ATTRIBUTES { nLength = Marshal.SizeOf<SECURITY_ATTRIBUTES>(), lpSecurityDescriptor = sd, bInheritHandle = 0 };
            var h = CreateNamedPipe(@"\\.\pipe\" + p.PipeName, PIPE_ACCESS_DUPLEX | FILE_FLAG_OVERLAPPED | (first ? FILE_FLAG_FIRST_PIPE_INSTANCE : 0),
                PIPE_REJECT_REMOTE_CLIENTS, MaxInstances, 65536, 65536, 0, ref sa);
            if (h.IsInvalid)
            {
                var ex = Win32.LastError("CreateNamedPipe");
                h.Dispose();
                throw ex;
            }
            return new NamedPipeServerStream(PipeDirection.InOut, isAsync: true, isConnected: false, h);
        }
        finally { LocalFree(sd); }
    }

    /// <summary>
    /// Connects and makes sure the other end is the broker. Null when nobody serves the name (or all ends are busy).
    /// Throws <see cref="InvalidOperationException"/> when something else does.
    /// </summary>
    public static NamedPipeClientStream? Connect(AdminPlace p)
    {
        var h = CreateFile(@"\\.\pipe\" + p.PipeName, ClientRights, 0, IntPtr.Zero, Win32.OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, IntPtr.Zero);
        if (h.IsInvalid)
        {
            int err = Marshal.GetLastWin32Error();
            h.Dispose();
            if (err is 2 or 231) return null; // ERROR_FILE_NOT_FOUND, ERROR_PIPE_BUSY
            throw new InvalidOperationException("admin pipe: " + new Win32Exception(err).Message);
        }
        var s = new NamedPipeClientStream(PipeDirection.InOut, isAsync: true, isConnected: true, h);
        try
        {
            if (p.Secure)
            {
                if (s.GetAccessControl().GetOwner(typeof(SecurityIdentifier)) is not SecurityIdentifier owner || !owner.IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid))
                    throw new InvalidOperationException("admin pipe is not owned by Administrators: not the broker");
                if (GetNamedPipeServerProcessId(h, out uint pid) && ImageOf((int)pid) is { } image && !string.Equals(image, p.Exe, StringComparison.OrdinalIgnoreCase))
                    throw new InvalidOperationException($"admin pipe is served by {image}: not the broker");
            }
            return s;
        }
        catch
        {
            s.Dispose();
            throw;
        }
    }

    /// <summary>Program of the process at the client end, or null.</summary>
    public static string? ClientImage(NamedPipeServerStream s) => GetNamedPipeClientProcessId(s.SafePipeHandle, out uint pid) ? ImageOf((int)pid) : null;

    public static string? ImageOf(int pid)
    {
        var h = Win32.OpenProcess(Win32.PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (h == IntPtr.Zero) return null;
        try
        {
            var buf = new char[1024];
            uint n = (uint)buf.Length;
            return QueryFullProcessImageName(h, 0, buf, ref n) ? new string(buf, 0, (int)n) : null;
        }
        finally { Win32.CloseHandle(h); }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SECURITY_ATTRIBUTES
    {
        public int nLength;
        public IntPtr lpSecurityDescriptor;
        public int bInheritHandle;
    }

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true, EntryPoint = "ConvertStringSecurityDescriptorToSecurityDescriptorW")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool ConvertStringSecurityDescriptorToSecurityDescriptor(string sddl, uint revision, out IntPtr sd, out uint size);

    [DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr h);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true, EntryPoint = "CreateNamedPipeW")]
    private static extern SafePipeHandle CreateNamedPipe(string name, uint openMode, uint pipeMode, uint maxInstances, uint outSize, uint inSize, uint timeout, ref SECURITY_ATTRIBUTES sa);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true, EntryPoint = "CreateFileW")]
    private static extern SafePipeHandle CreateFile(string name, uint access, uint share, IntPtr sa, uint disposition, uint flags, IntPtr template);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetNamedPipeServerProcessId(SafePipeHandle pipe, out uint pid);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetNamedPipeClientProcessId(SafePipeHandle pipe, out uint pid);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true, EntryPoint = "QueryFullProcessImageNameW")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool QueryFullProcessImageName(IntPtr process, uint flags, [Out] char[] name, ref uint size);
}
