using System.Runtime.InteropServices;
using System.Security;
using System.Security.AccessControl;
using System.Security.Principal;

namespace Pkshell.Core.Admin;

/// <summary>
/// The on-demand scheduled task that starts the broker elevated for its user without a UAC prompt. Plain vtable calls
/// (slots from taskschd.h, SDK 10.0.22621): Native AOT has no built-in COM.
/// </summary>
public static unsafe class AdminTask
{
    private static readonly Guid ClsidTaskScheduler = new("0f87369f-a4e5-4cfc-bd3e-73e6154572dd");
    private static readonly Guid IidTaskService = new("2faba4c7-4da9-4013-9697-20cc3fd40f85");
    private const int TASK_VALIDATE_ONLY = 0x1, TASK_CREATE_OR_UPDATE = 0x6, TASK_DONT_ADD_PRINCIPAL_ACE = 0x10;
    private const int TASK_LOGON_INTERACTIVE_TOKEN = 3;
    private const int OWNER_AND_DACL = 0x1 | 0x4;

    /// <summary>The user may look at and start the task, not change it.</summary>
    public static string Sddl(string userSid) => $"O:BAG:BAD:P(A;;FA;;;SY)(A;;FA;;;BA)(A;;GRGX;;;{userSid})";

    /// <summary>Why the security descriptor a task really got is not safe, or null: only Windows and administrators may own or change it.</summary>
    public static string? SddlProblem(string sddl, string userSid)
    {
        var sd = new CommonSecurityDescriptor(false, false, sddl);
        static bool Trusted(SecurityIdentifier? s) => s != null && (s.IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid) || s.IsWellKnown(WellKnownSidType.LocalSystemSid));
        if (!Trusted(sd.Owner)) return $"owner {sd.Owner}";
        if (sd.DiscretionaryAcl == null) return "no access list";
        foreach (var ace in sd.DiscretionaryAcl)
        {
            if (ace is not CommonAce { AceQualifier: AceQualifier.AccessAllowed } a || Trusted(a.SecurityIdentifier)) continue;
            // FILE_GENERIC_READ | FILE_GENERIC_EXECUTE, or their generic forms: look and start.
            if ((a.AccessMask & ~unchecked((int)(0x001200A9 | 0xA0000000))) != 0) return $"{a.SecurityIdentifier} has 0x{a.AccessMask:X}";
        }
        return null;
    }

    public static string Xml(string exe, string userSid) => $"""
        <?xml version="1.0" encoding="UTF-16"?>
        <Task version="1.3" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
          <RegistrationInfo>
            <Author>PocketShell</Author>
            <Description>PocketShell: 승인된 폰이 여는 관리자 터미널. 트레이 메뉴에서 끌 수 있습니다.</Description>
          </RegistrationInfo>
          <Triggers />
          <Principals>
            <Principal id="Author">
              <UserId>{SecurityElement.Escape(userSid)}</UserId>
              <LogonType>InteractiveToken</LogonType>
              <RunLevel>HighestAvailable</RunLevel>
            </Principal>
          </Principals>
          <Settings>
            <AllowStartOnDemand>true</AllowStartOnDemand>
            <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
            <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
            <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
            <AllowHardTerminate>true</AllowHardTerminate>
            <StartWhenAvailable>false</StartWhenAvailable>
            <Enabled>true</Enabled>
            <Hidden>false</Hidden>
            <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
            <Priority>5</Priority>
          </Settings>
          <Actions Context="Author">
            <Exec>
              <Command>{SecurityElement.Escape(exe)}</Command>
              <Arguments>broker</Arguments>
              <WorkingDirectory>{SecurityElement.Escape(Environment.SystemDirectory)}</WorkingDirectory>
            </Exec>
          </Actions>
        </Task>
        """;

    /// <summary>Registers (or replaces) the task and returns the security descriptor it got.</summary>
    public static string Register(string name, string xml, string userSid) => InRoot(root =>
    {
        using var n = new Bstr(name);
        using var x = new Bstr(xml);
        using var u = new Bstr(userSid);
        using var s = new Bstr(Sddl(userSid));
        IntPtr task;
        Check(((delegate* unmanaged[Stdcall]<IntPtr, IntPtr, IntPtr, int, Variant, Variant, int, Variant, IntPtr*, int>)Slot(root, 16))(
            root, n.P, x.P, TASK_CREATE_OR_UPDATE | TASK_DONT_ADD_PRINCIPAL_ACE, Variant.Of(u), default, TASK_LOGON_INTERACTIVE_TOKEN, Variant.Of(s), &task), "RegisterTask");
        try { return SddlOf(task); }
        finally { Release(task); }
    });

    /// <summary>Lets the Task Scheduler check the XML without registering anything.</summary>
    public static void Validate(string name, string xml, string userSid) => InRoot(root =>
    {
        using var n = new Bstr(name);
        using var x = new Bstr(xml);
        using var u = new Bstr(userSid);
        IntPtr task;
        Check(((delegate* unmanaged[Stdcall]<IntPtr, IntPtr, IntPtr, int, Variant, Variant, int, Variant, IntPtr*, int>)Slot(root, 16))(
            root, n.P, x.P, TASK_VALIDATE_ONLY, Variant.Of(u), default, TASK_LOGON_INTERACTIVE_TOKEN, default, &task), "RegisterTask(validate)");
        Release(task);
        return 0;
    });

    /// <summary>Starts the task. False when there is none.</summary>
    public static bool Run(string name) => WithTask(name, task =>
    {
        IntPtr running;
        Check(((delegate* unmanaged[Stdcall]<IntPtr, Variant, IntPtr*, int>)Slot(task, 12))(task, default, &running), "Run");
        Release(running);
    });

    public static bool Stop(string name) => WithTask(name, task => Check(((delegate* unmanaged[Stdcall]<IntPtr, int, int>)Slot(task, 23))(task, 0), "Stop"));

    public static string? SecurityOf(string name)
    {
        string? sddl = null;
        return WithTask(name, task => sddl = SddlOf(task)) ? sddl : null;
    }

    public static void Delete(string name) => InRoot(root =>
    {
        using var n = new Bstr(name);
        int hr = ((delegate* unmanaged[Stdcall]<IntPtr, IntPtr, int, int>)Slot(root, 15))(root, n.P, 0);
        if (!IsMissing(hr)) Check(hr, "DeleteTask");
        return 0;
    });

    private static string SddlOf(IntPtr task)
    {
        IntPtr b;
        Check(((delegate* unmanaged[Stdcall]<IntPtr, int, IntPtr*, int>)Slot(task, 21))(task, OWNER_AND_DACL, &b), "GetSecurityDescriptor");
        try { return Marshal.PtrToStringBSTR(b); }
        finally { SysFreeString(b); }
    }

    private static bool WithTask(string name, Action<IntPtr> use) => InRoot(root =>
    {
        using var n = new Bstr(name);
        IntPtr task;
        int hr = ((delegate* unmanaged[Stdcall]<IntPtr, IntPtr, IntPtr*, int>)Slot(root, 13))(root, n.P, &task);
        if (IsMissing(hr)) return false;
        Check(hr, "GetTask");
        try { use(task); }
        finally { Release(task); }
        return true;
    });

    private static T InRoot<T>(Func<IntPtr, T> use)
    {
        // Own thread: its COM apartment is ours whatever the caller's is (the tray's UI thread is STA).
        T result = default!;
        Exception? failed = null;
        var t = new Thread(() =>
        {
            int init = CoInitializeEx(IntPtr.Zero, 0 /* COINIT_MULTITHREADED */);
            try
            {
                Check(init, "CoInitializeEx");
                Guid cls = ClsidTaskScheduler, iid = IidTaskService;
                Check(CoCreateInstance(&cls, IntPtr.Zero, 1 /* CLSCTX_INPROC_SERVER */, &iid, out var service), "CoCreateInstance(TaskScheduler)");
                try
                {
                    Check(((delegate* unmanaged[Stdcall]<IntPtr, Variant, Variant, Variant, Variant, int>)Slot(service, 10))(service, default, default, default, default), "Connect");
                    using var path = new Bstr("\\");
                    IntPtr root;
                    Check(((delegate* unmanaged[Stdcall]<IntPtr, IntPtr, IntPtr*, int>)Slot(service, 7))(service, path.P, &root), "GetFolder");
                    try { result = use(root); }
                    finally { Release(root); }
                }
                finally { Release(service); }
            }
            catch (Exception ex) when (ex is COMException or InvalidOperationException) { failed = ex; }
            finally { if (init >= 0) CoUninitialize(); }
        });
        t.SetApartmentState(ApartmentState.MTA);
        t.Start();
        t.Join();
        return failed == null ? result : throw new InvalidOperationException(failed.Message, failed);
    }

    /// <summary>ERROR_FILE_NOT_FOUND / ERROR_PATH_NOT_FOUND as HRESULT.</summary>
    private static bool IsMissing(int hr) => hr is unchecked((int)0x80070002) or unchecked((int)0x80070003);

    private static IntPtr Slot(IntPtr obj, int i) => (*(IntPtr**)obj)[i];

    private static void Release(IntPtr obj)
    {
        if (obj != IntPtr.Zero) ((delegate* unmanaged[Stdcall]<IntPtr, uint>)Slot(obj, 2))(obj);
    }

    private static void Check(int hr, string what)
    {
        if (hr < 0) throw new COMException($"{what}: 0x{hr:X8} {Marshal.GetPInvokeErrorMessage(hr)}", hr);
    }

    /// <summary>VARIANT, 24 bytes on x64: VT_EMPTY (0) or VT_BSTR (8).</summary>
    [StructLayout(LayoutKind.Sequential)]
    private struct Variant
    {
        public ushort Vt, R1, R2, R3;
        public IntPtr Value, Value2;
        public static Variant Of(Bstr b) => new() { Vt = 8, Value = b.P };
    }

    private sealed class Bstr : IDisposable
    {
        public IntPtr P { get; }
        public Bstr(string s) => P = Marshal.StringToBSTR(s);
        public void Dispose() => SysFreeString(P);
    }

    [DllImport("ole32.dll")] private static extern int CoInitializeEx(IntPtr reserved, uint flags);
    [DllImport("ole32.dll")] private static extern void CoUninitialize();
    [DllImport("ole32.dll")] private static extern int CoCreateInstance(Guid* clsid, IntPtr outer, uint context, Guid* iid, out IntPtr obj);
    [DllImport("oleaut32.dll")] private static extern void SysFreeString(IntPtr b);
}
