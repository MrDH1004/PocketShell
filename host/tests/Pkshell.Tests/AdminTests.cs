using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Text;
using Pkshell.Core.Admin;
using Pkshell.Core.Pty;
using Pkshell.Core.Sessions;

namespace Pkshell.Tests;

/// <summary>A phone: signing key (Keystore) and input key, as the app does it.</summary>
internal sealed class FakePhone
{
    public readonly ECDsa Signing = ECDsa.Create(ECCurve.NamedCurves.nistP256);
    public ECDiffieHellman Input = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
    public string Id = "0123456789abcdef";
    public AdminDevice Device => new() { Id = Id, Name = "내 폰", Key = Convert.ToBase64String(Signing.ExportSubjectPublicKeyInfo()) };

    public AdminRequest Sign(AdminRequest r)
    {
        r.Device = r.Device.Length > 0 ? r.Device : Id;
        Input = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
        r.Pub = Convert.ToBase64String(Input.ExportSubjectPublicKeyInfo());
        r.Sig = Convert.ToBase64String(Signing.SignData(AdminProtocol.Canonical(r), HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence));
        return r;
    }

    public byte[] KeyWith(AdminAnswer a, AdminRequest r) => AdminProtocol.InputKey(Input, AdminProtocol.P256Key(a.Pub)!, r.Nonce);
}

public class AdminGateTests
{
    private DateTimeOffset _now = new(2027, 1, 2, 0, 0, 0, TimeSpan.Zero);
    private readonly FakePhone _phone = new();
    private readonly List<AdminDevice> _devices = new();
    private readonly AdminGate _gate;

    public AdminGateTests()
    {
        _devices.Add(_phone.Device);
        _gate = new AdminGate(() => _devices, () => _now);
    }

    private AdminRequest Request()
    {
        var (nonce, expires) = _gate.Challenge();
        return new AdminRequest { Op = AdminProtocol.OpOpen, Nonce = nonce, Expires = expires, Shell = "cmd", Cwd = @"C:\work" };
    }

    private string Refusal(AdminRequest r)
    {
        Assert.Null(_gate.Check(r, out var error));
        return error;
    }

    [Fact]
    public void AcceptsASignedRequestOnce()
    {
        var r = _phone.Sign(Request());
        Assert.Equal(_phone.Id, _gate.Check(r, out _)?.Id);
        Assert.Equal(AdminErrors.Nonce, Refusal(r)); // replay
    }

    [Fact]
    public void AFailedTryUsesTheChallengeUp()
    {
        var r = Request();
        var good = _phone.Sign(r).Sig;
        r.Sig = "AAAA";
        Assert.Equal(AdminErrors.Signature, Refusal(r));
        r.Sig = good;
        Assert.Equal(AdminErrors.Nonce, Refusal(r));
    }

    [Fact]
    public void RefusesAfterTheEnd()
    {
        var r = _phone.Sign(Request());
        _now += AdminGate.ChallengeLifetime;
        Assert.Equal(AdminErrors.Expired, Refusal(r));
    }

    [Fact]
    public void RefusesALaterEndThanGiven()
    {
        var r = Request();
        r.Expires += 3600_000;
        Assert.Equal(AdminErrors.Expired, Refusal(_phone.Sign(r)));
    }

    [Fact]
    public void RefusesAnUnknownNonce()
    {
        var r = Request();
        r.Nonce = Convert.ToBase64String(new byte[32]);
        Assert.Equal(AdminErrors.Nonce, Refusal(_phone.Sign(r)));
    }

    [Theory]
    [InlineData("op")] [InlineData("shell")] [InlineData("cwd")] [InlineData("sid")] [InlineData("pub")]
    public void RefusesAnyChangedField(string field)
    {
        var r = _phone.Sign(Request());
        switch (field)
        {
            case "op": r.Op = AdminProtocol.OpAttach; break;
            case "shell": r.Shell = "powershell"; break;
            case "cwd": r.Cwd = @"C:\wor"; r.Sid = "k"; break; // moved over a field border
            case "sid": r.Sid = "x"; break;
            case "pub": r.Pub = Convert.ToBase64String(ECDsa.Create(ECCurve.NamedCurves.nistP256).ExportSubjectPublicKeyInfo()); break;
        }
        Assert.Equal(AdminErrors.Signature, Refusal(r));
    }

    [Fact]
    public void RefusesOtherDevices()
    {
        var other = new FakePhone { Id = "fedcba9876543210" };
        Assert.Equal(AdminErrors.UnknownDevice, Refusal(other.Sign(Request())));
        // Another phone's key under an approved id, and an approved phone under another approved id.
        other.Id = _phone.Id;
        Assert.Equal(AdminErrors.Signature, Refusal(other.Sign(Request())));
        other.Id = "fedcba9876543210";
        _devices.Add(other.Device);
        var r = Request();
        r.Device = other.Id;
        Assert.Equal(AdminErrors.Signature, Refusal(_phone.Sign(r)));
        _devices.Clear();
        Assert.Equal(AdminErrors.UnknownDevice, Refusal(_phone.Sign(Request())));
    }

    [Fact]
    public void RefusesAnotherProtocolAndNonsense()
    {
        var r = _phone.Sign(Request());
        r.V = 2;
        Assert.Equal(AdminErrors.Version, Refusal(r));
        r = _phone.Sign(Request());
        r.Op = "run";
        Assert.Equal(AdminErrors.BadRequest, Refusal(r));
        r = _phone.Sign(Request());
        r.Pub = "x";
        Assert.Equal(AdminErrors.BadRequest, Refusal(r));
    }

    [Fact]
    public void KeepsABoundedNumberOfChallenges()
    {
        var first = _phone.Sign(Request());
        for (int i = 0; i < AdminGate.MaxOpen; i++) _gate.Challenge();
        Assert.Equal(AdminErrors.Nonce, Refusal(first));
    }
}

public class AdminProtocolTests
{
    /// <summary>The same values are in the app's AdminTerminalTest: both sides build the same bytes.</summary>
    [Fact]
    public void SharedVectors()
    {
        var r = new AdminRequest { Op = "open", Nonce = "bm9uY2U", Device = "0123456789abcdef", Shell = "powershell", Cwd = @"C:\작업\a b", Expires = 1767312000123, Pub = "UFVC" };
        Assert.Equal(Vectors.Canonical, Hex(SHA256.HashData(AdminProtocol.Canonical(r))));
        var key = Enumerable.Range(0, 32).Select(i => (byte)i).ToArray();
        Assert.Equal(Vectors.Sealed, Hex(AdminInput.Seal(key, 3, 7, "ls\r"u8)));

        using var a = ECDiffieHellman.Create();
        a.ImportPkcs8PrivateKey(Convert.FromBase64String(Vectors.PrivateA), out _);
        using var b = ECDiffieHellman.Create();
        b.ImportPkcs8PrivateKey(Convert.FromBase64String(Vectors.PrivateB), out _);
        var ab = AdminProtocol.InputKey(a, b.ExportSubjectPublicKeyInfo(), "bm9uY2U");
        Assert.Equal(Vectors.InputKey, Hex(ab));
        Assert.Equal(ab, AdminProtocol.InputKey(b, a.ExportSubjectPublicKeyInfo(), "bm9uY2U"));
        Assert.Equal(Vectors.PublicB, Convert.ToBase64String(b.ExportSubjectPublicKeyInfo()));
        Assert.Equal(Vectors.CodeB, AdminProtocol.KeyCode(b.ExportSubjectPublicKeyInfo()));
    }

    private static string Hex(byte[] b) => Convert.ToHexString(b).ToLowerInvariant();

    [Fact]
    public void OnlyP256Keys()
    {
        using var ok = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var der = ok.ExportSubjectPublicKeyInfo();
        Assert.NotNull(AdminProtocol.P256Key(Convert.ToBase64String(der)));
        using var p384 = ECDsa.Create(ECCurve.NamedCurves.nistP384);
        Assert.Null(AdminProtocol.P256Key(Convert.ToBase64String(p384.ExportSubjectPublicKeyInfo())));
        Assert.Null(AdminProtocol.P256Key(Convert.ToBase64String([.. der, 0])));
        der[^1] ^= 1; // not on the curve
        Assert.Null(AdminProtocol.P256Key(Convert.ToBase64String(der)));
        Assert.Null(AdminProtocol.P256Key(null));
        Assert.Null(AdminProtocol.P256Key("!"));
    }

    [Theory]
    [InlineData("갤럭시 A17", "갤럭시 A17")]
    [InlineData("a\nb\u202Ec\u200B", "abc")]
    [InlineData("", "?")]
    [InlineData(null, "?")]
    public void CleansNames(string? name, string clean) => Assert.Equal(clean, AdminProtocol.CleanName(name));

    [Fact]
    public void NamesAreShort() => Assert.Equal(40, AdminProtocol.CleanName(new string('x', 500)).Length);

    [Fact]
    public void NormalBuildsUseTheRealPlace()
    {
        var p = AdminPlace.Current();
        Assert.True(p.Secure);
        Assert.Equal(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "PocketShellAdmin"), p.Dir);
    }
}

public class AdminInputTests
{
    private readonly byte[] _key = RandomNumberGenerator.GetBytes(32);
    private readonly AdminInputOpener _open;
    public AdminInputTests() => _open = new AdminInputOpener(_key);
    private string? Open(uint epoch, uint seq, string s = "x") => _open.Open(AdminInput.Seal(_key, epoch, seq, Encoding.UTF8.GetBytes(s))) is { } b ? Encoding.UTF8.GetString(b) : null;

    [Fact]
    public void TakesFramesInOrderOnly()
    {
        Assert.Equal("a", Open(1, 0, "a"));
        Assert.Equal("b", Open(1, 1, "b"));
        Assert.Null(Open(1, 1)); // repeated
        Assert.Null(Open(1, 3)); // one left out
        Assert.Equal("c", Open(1, 2, "c"));
        Assert.Null(Open(1, 0));
        Assert.Null(Open(2, 1)); // a new connection starts at 0
        Assert.Equal("d", Open(5, 0, "d"));
        Assert.Null(Open(1, 3)); // the old connection is over
        Assert.Equal("e", Open(5, 1, "e"));
    }

    [Fact]
    public void RefusesAnythingNotSealedWithTheKey()
    {
        Assert.Null(_open.Open([]));
        Assert.Null(_open.Open("rm -r"u8.ToArray()));
        Assert.Null(_open.Open(AdminInput.Seal(RandomNumberGenerator.GetBytes(32), 1, 0, "x"u8)));
        for (int i = 0; i < AdminInput.HeaderBytes + 1; i++)
        {
            var f = AdminInput.Seal(_key, 1, 0, "x"u8);
            f[i] ^= 1;
            Assert.Null(_open.Open(f));
        }
        Assert.Equal("x", Open(1, 0));
    }

    [Fact]
    public void EpochZeroIsNeverValid() => Assert.Null(Open(0, 0));
}

public class AdminShellsTests
{
    [Theory]
    [InlineData("pwsh")] [InlineData("bash")] [InlineData("CMD")] [InlineData("cmd.exe")] [InlineData("")] [InlineData(@"C:\x\cmd")]
    public void OnlyTheFixedShells(string shell)
    {
        Assert.Null(AdminShells.Resolve(shell, "", out var error, out _));
        Assert.Equal(AdminErrors.Shell, error);
    }

    [Fact]
    public void FullSystemPaths()
    {
        foreach (var shell in AdminShells.Names)
        {
            var l = AdminShells.Resolve(shell, "", out _, out _);
            Assert.NotNull(l);
            Assert.StartsWith(Environment.SystemDirectory + "\\", l.Exe, StringComparison.OrdinalIgnoreCase);
            Assert.True(File.Exists(l.Exe));
            Assert.StartsWith($"\"{l.Exe}\" ", l.CommandLine);
            Assert.Equal(ShellLauncher.UserHome, l.Cwd);
        }
    }

    [Theory]
    [InlineData(@"\\server\share")] [InlineData(@"\\?\C:\Windows")] [InlineData(@"\\.\C:\")] [InlineData("C:")] [InlineData("C:Windows")]
    [InlineData(@"\Windows")] [InlineData("C:/Windows")] [InlineData(@"C:\Windows\..\Windows")] [InlineData("C:\\Windows\" & calc")]
    [InlineData(@"C:\Windows.")] [InlineData(@"C:\Windows ")] [InlineData("C:\\Windows\n")] [InlineData(@"C:\%windir%")] [InlineData(@"C:\does-not-exist-pk")]
    [InlineData(@"C:\Windows:stream")] [InlineData(@"C:\Windows\notepad.exe")]
    public void RefusesOtherFolders(string cwd)
    {
        Assert.Null(AdminShells.Resolve("cmd", cwd, out var error, out var detail));
        Assert.Equal(AdminErrors.Folder, error);
        Assert.Equal(cwd, detail);
    }

    [Fact]
    public void TakesLocalFolders()
    {
        Assert.Equal(@"C:\Windows", AdminShells.Resolve("cmd", @"C:\Windows", out _, out _)?.Cwd);
        Assert.Equal(@"C:\", AdminShells.Resolve("cmd", @"C:\", out _, out _)?.Cwd);
    }

    [Fact]
    public void EnvironmentHasNothingOfTheCallerOrTheUser()
    {
        Environment.SetEnvironmentVariable("PKSHELL_ADMIN_TEST_LEAK", "1");
        var env = AdminShells.Environment();
        Assert.DoesNotContain("PKSHELL_ADMIN_TEST_LEAK", env.Keys);
        using (var user = Microsoft.Win32.Registry.CurrentUser.OpenSubKey("Environment"))
        {
            var userPath = (user?.GetValue("Path") as string ?? "").Split(';', StringSplitOptions.RemoveEmptyEntries).Select(Environment.ExpandEnvironmentVariables).ToList();
            using var machine = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Control\Session Manager\Environment");
            var machinePath = (machine?.GetValue("Path") as string ?? "").Split(';');
            foreach (var p in userPath.Except(machinePath, StringComparer.OrdinalIgnoreCase)) Assert.DoesNotContain(p, env["Path"].Split(';'), StringComparer.OrdinalIgnoreCase);
        }
        Assert.Contains("System32", env["Path"], StringComparison.OrdinalIgnoreCase);
        Assert.DoesNotContain("%", env["Path"]);
        Assert.Equal(Environment.GetFolderPath(Environment.SpecialFolder.Windows), env["SystemRoot"], ignoreCase: true);
        Assert.Equal(ShellLauncher.UserHome, env["USERPROFILE"]);
        Assert.DoesNotContain("Users", env["PSModulePath"]);
        foreach (var bad in new[] { "COR_PROFILER", "COR_ENABLE_PROFILING", "DOTNET_STARTUP_HOOKS", "__COMPAT_LAYER" }) Assert.DoesNotContain(bad, env.Keys);
    }
}

public class AdminAclTests
{
    private static FileSystemSecurity Sec(string sddl)
    {
        var s = new DirectorySecurity();
        s.SetSecurityDescriptorSddlForm(sddl);
        return s;
    }

    [Fact]
    public void OurFolderIsSafe() => Assert.Null(AdminAcl.Problem(Sec(AdminAcl.FolderSddl)));

    [Theory]
    [InlineData("O:S-1-5-21-1-2-3-1001G:BAD:P(A;;FA;;;SY)(A;;FA;;;BA)")] // owned by the user
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;FA;;;S-1-5-21-1-2-3-1001)")]
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;0x2;;;BU)")] // add files
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;0x4;;;AU)")] // add folders
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;0x40;;;BU)")] // delete children
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;SD;;;BU)")]
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;WD;;;BU)")]
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;;WO;;;WD)")]
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;OICIIO;GW;;;BU)")]
    [InlineData("O:BAG:BAD:P(A;;FA;;;BA)(A;OICIIO;GA;;;IU)")]
    public void FindsWritersAndOwners(string sddl) => Assert.NotNull(AdminAcl.Problem(Sec(sddl)));

    [Fact]
    public void RealFolders()
    {
        Assert.Null(AdminAcl.Problem(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles)));
        Assert.Null(AdminAcl.Problem(Path.Combine(Environment.SystemDirectory, "cmd.exe")));
        var dir = Directory.CreateTempSubdirectory("pk-acl").FullName;
        try
        {
            Assert.NotNull(AdminAcl.Problem(dir));
            Assert.NotNull(AdminAcl.FolderProblem(dir));
            Assert.NotNull(AdminAcl.Problem(Path.Combine(dir, "missing")));
        }
        finally { Directory.Delete(dir); }
        // A junction Windows has itself: never followed.
        Assert.Contains("link", AdminAcl.Problem(@"C:\Documents and Settings"));
    }
}

public class AdminTaskTests
{
    private const string Exe = @"C:\Program Files\PocketShellAdmin\psh-admin.exe";

    /// <summary>TASK_VALIDATE_ONLY: Windows checks the XML, nothing is registered.</summary>
    [Fact]
    public void WindowsAcceptsTheTaskXml()
    {
        var sid = AdminPlace.CurrentSid();
        AdminTask.Validate("PocketShell Admin xunit", AdminTask.Xml(Exe, sid), sid);
        Assert.Null(AdminTask.SecurityOf("PocketShell Admin xunit"));
        Assert.False(AdminTask.Run("PocketShell Admin xunit"));
        Assert.Throws<InvalidOperationException>(() => AdminTask.Validate("PocketShell Admin xunit", "<Task/>", sid));
    }

    [Fact]
    public void TheTaskRunsOnlyTheInstalledBroker()
    {
        var xml = AdminTask.Xml(Exe, "S-1-5-21-1");
        Assert.Contains($"<Command>{Exe}</Command>", xml);
        Assert.Contains("<Arguments>broker</Arguments>", xml);
        Assert.Contains("<RunLevel>HighestAvailable</RunLevel>", xml);
        Assert.Contains("<LogonType>InteractiveToken</LogonType>", xml);
        Assert.DoesNotContain("Trigger>", xml);
        Assert.Contains("&amp;", AdminTask.Xml(@"C:\a&b\x.exe", "S-1-5-21-1"));
    }

    [Fact]
    public void TaskSecurity()
    {
        const string u = "S-1-5-21-1-2-3-1001";
        Assert.Null(AdminTask.SddlProblem(AdminTask.Sddl(u), u));
        Assert.Null(AdminTask.SddlProblem($"O:BAG:BAD:P(A;;FA;;;SY)(A;;FA;;;BA)(A;;0x1200a9;;;{u})", u));
        Assert.NotNull(AdminTask.SddlProblem($"O:{u}G:BAD:P(A;;FA;;;BA)", u));
        Assert.NotNull(AdminTask.SddlProblem($"O:BAG:BAD:P(A;;FA;;;BA)(A;;FA;;;{u})", u));
        Assert.NotNull(AdminTask.SddlProblem($"O:BAG:BAD:P(A;;FA;;;BA)(A;;GW;;;{u})", u));
    }
}

public class AdminSetupTests
{
    private static readonly AdminPlace Place = new(@"C:\Program Files\PocketShellAdmin", "x", "S-1-5-21-1-2-3-1001", true);

    [Fact]
    public void InstallCopiesThenRunsTheCopy()
    {
        var a = AdminSetup.InstallArguments(Place, @"C:\Users\a & b\PocketShell\psh-admin.exe", @"C:\x\psh.exe", new string('A', 64))!;
        Assert.StartsWith("/D /E:ON /V:OFF /S /C \"", a);
        Assert.Contains("copy /b /y \"C:\\Users\\a & b\\PocketShell\\psh-admin.exe\" \"C:\\Program Files\\PocketShellAdmin\\psh-admin-setup.exe\" >nul && ", a);
        Assert.Contains($" /i /x {new string('A', 64)} >nul && \"C:\\Program Files\\PocketShellAdmin\\psh-admin-setup.exe\" install S-1-5-21-1-2-3-1001 ", a);
    }

    [Theory]
    [InlineData(@"C:\%TEMP%\psh-admin.exe")] [InlineData("C:\\a\" & calc & \"\\psh-admin.exe")] [InlineData(@"\\srv\x\psh-admin.exe")] [InlineData("psh-admin.exe")]
    public void RefusesPathsCmdWouldReadDifferently(string source) => Assert.Null(AdminSetup.InstallArguments(Place, source, @"C:\x\psh.exe", new string('A', 64)));

    /// <summary>The same commands for real, without elevation, in a folder of the test: a stand-in program gets the arguments.</summary>
    [Fact]
    public void TheCommandLinesWork()
    {
        var root = Directory.CreateTempSubdirectory("pk setup & (x) ^").FullName;
        try
        {
            var place = Place with { Dir = Path.Combine(root, "Admin dir") };
            var src = Path.Combine(root, "source & co.exe");
            File.Copy(Path.Combine(Environment.SystemDirectory, "find.exe"), src); // exits 2 for these arguments
            var sha = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(File.ReadAllBytes(src)));
            Assert.Equal(1, Run(AdminSetup.InstallArguments(place, src, @"C:\x\psh.exe", new string('0', 64))!)); // another file: does not run
            Assert.Null(AdminSetup.InstallArguments(place, src, @"C:\x\psh.exe", "0 & calc"));
            Assert.Equal(2, Run(AdminSetup.InstallArguments(place, src, @"C:\x\psh.exe", sha)!));
            Assert.Equal(new FileInfo(src).Length, new FileInfo(Path.Combine(place.Dir, "psh-admin-setup.exe")).Length);
            File.Copy(Path.Combine(Environment.SystemDirectory, "whoami.exe"), place.Exe);
            Assert.NotEqual(0, Run(AdminSetup.UninstallArguments(place)!)); // failed: everything stays
            Assert.True(Directory.Exists(place.Dir));
            File.Copy(Path.Combine(Environment.SystemDirectory, "rundll32.exe"), place.Exe, overwrite: true); // exit 0
            Assert.Equal(0, Run(AdminSetup.UninstallArguments(place)!));
            Assert.False(Directory.Exists(place.Dir));
        }
        finally { Directory.Delete(root, true); }
    }

    private static int Run(string args)
    {
        using var p = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(AdminSetup.Cmd, args)
        {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardError = true, RedirectStandardOutput = true,
        })!;
        Assert.True(p.WaitForExit(15000));
        return p.ExitCode;
    }
}

/// <summary>Broker and host side together over a real pipe (not elevated), with real shells.</summary>
public sealed class AdminBrokerTests : IDisposable
{
    private readonly string _dir = Directory.CreateTempSubdirectory("pk-admin").FullName;
    private readonly AdminPlace _place;
    private readonly FakePhone _phone = new();
    private readonly AdminClient _client;
    private readonly List<AdminBroker> _brokers = new();
    private readonly SessionManager _sessions;
    private const string HostExe = @"C:\x\psh.exe";

    public AdminBrokerTests()
    {
        _place = new AdminPlace(_dir, "pk-admin-test-" + Guid.NewGuid().ToString("N"), AdminPlace.CurrentSid(), Secure: false);
        File.WriteAllText(_place.Exe, "");
        _place.WriteConfig(new AdminConfig { Protocol = 1, UserSid = _place.UserSid, HostExe = HostExe });
        _place.UpdateDevices(l => l.Add(_phone.Device));
        _client = new AdminClient(_place, HostExe);
        _sessions = new SessionManager(Path.Combine(_dir, "home"));
    }

    private AdminBroker Serve(AdminBroker.Limits? limits = null)
    {
        var b = new AdminBroker(_place, new AdminConfig(), limits); // no HostExe: the test runner is the client
        _brokers.Add(b);
        Task.Run(b.Run);
        Until(() => File.Exists(@"\\.\pipe\" + _place.PipeName) || Directory.GetFiles(@"\\.\pipe\").Any(f => f.EndsWith(_place.PipeName)));
        return b;
    }

    public void Dispose()
    {
        foreach (var b in _brokers) b.Stop();
        _sessions.Dispose();
        try { Directory.Delete(_dir, true); } catch (IOException) { }
    }

    private static void Until(Func<bool> done, int ms = 15000)
    {
        for (var end = Environment.TickCount64 + ms; !done(); Thread.Sleep(30)) Assert.True(Environment.TickCount64 < end, "timed out");
    }

    private AdminRequest Request(string shell = "cmd", string cwd = @"C:\Windows")
    {
        var c = _client.Challenge();
        return _phone.Sign(new AdminRequest { Op = AdminProtocol.OpOpen, Nonce = c.Nonce!, Expires = c.Expires, Shell = shell, Cwd = cwd });
    }

    private static string Text(HostSession s) => Encoding.UTF8.GetString(s.ReadScrollback());

    [Theory]
    [InlineData("cmd")] [InlineData("powershell")]
    public void OpensTypesResizesAndEnds(string shell)
    {
        Serve();
        var r = Request(shell);
        var (s, a) = _sessions.CreateAdmin(_client, r, null, 100, 30);
        Assert.Equal(_phone.Id, s.AdminDevice);
        Assert.False(s.SurvivesHost);
        Assert.Equal(1, _sessions.BlockingUpdate);
        var key = _phone.KeyWith(a, r);
        Until(() => Text(s).Contains(@"C:\Windows>"));
        s.WriteInput("echo from-host\r"u8); // the host cannot type
        s.WriteSealed(AdminInput.Seal(key, 1, 0, "echo one-%USERNAME%-$env:USERNAME\r"u8));
        Until(() => Text(s).Contains("one-" + (shell == "cmd" ? Environment.UserName : "%USERNAME%-" + Environment.UserName)));
        s.WriteSealed("echo forged\r"u8.ToArray());
        s.WriteSealed(AdminInput.Seal(key, 2, 0, "echo two-two\r"u8));
        Until(() => Text(s).Contains("two-two"));
        Assert.DoesNotContain("forged", Text(s));
        Assert.DoesNotContain("from-host", Text(s));
        int pid = s.ShellPid!.Value;
        Assert.True(_sessions.End(s.Id));
        Until(() => _sessions.Get(s.Id) == null);
        Assert.False(Directory.Exists(s.Dir)); // nothing is kept
        Until(() => Gone(pid));
    }

    private static bool Gone(int pid)
    {
        try { using var p = System.Diagnostics.Process.GetProcessById(pid); return p.HasExited; }
        catch (ArgumentException) { return true; }
    }

    [Fact]
    public void ABadFrameIsReportedAndTypingGoesOn()
    {
        Serve();
        var r = Request();
        var (s, a) = _sessions.CreateAdmin(_client, r, null, 100, 30);
        var at = s.Attach("android", 100, 30);
        s.WriteSealed(new byte[50]);
        Until(() => Drain(at).Contains("input-refused"));
        s.WriteSealed(AdminInput.Seal(_phone.KeyWith(a, r), 1, 0, "echo still-here\r"u8));
        Until(() => Text(s).Contains("still-here"));
    }

    private readonly StringBuilder _drained = new();
    private string Drain(HostSession.Attachment a)
    {
        while (a.Subscriber.Reader.TryRead(out var m)) _drained.Append(Encoding.UTF8.GetString(m.Data));
        return _drained.ToString();
    }

    [Fact]
    public void AttachGivesANewKeyToTheSamePhoneOnly()
    {
        Serve();
        var r = Request();
        var (s, a) = _sessions.CreateAdmin(_client, r, null, 100, 30);
        var oldKey = _phone.KeyWith(a, r);
        var c = _client.Challenge();
        var again = _phone.Sign(new AdminRequest { Op = AdminProtocol.OpAttach, Nonce = c.Nonce!, Expires = c.Expires, Sid = r.Nonce });
        var b = _client.Attach(again);
        s.WriteSealed(AdminInput.Seal(oldKey, 9, 0, "echo old-key\r"u8));
        s.WriteSealed(AdminInput.Seal(_phone.KeyWith(b, again), 1, 0, "echo new-key\r"u8));
        Until(() => Text(s).Contains("new-key"));
        Assert.DoesNotContain("old-key", Text(s));

        var other = new FakePhone { Id = "fedcba9876543210" };
        _place.UpdateDevices(l => l.Add(other.Device));
        c = _client.Challenge();
        var foreign = other.Sign(new AdminRequest { Op = AdminProtocol.OpAttach, Nonce = c.Nonce!, Expires = c.Expires, Sid = r.Nonce });
        Assert.Equal(AdminErrors.NoSession, Assert.Throws<AdminRefusedException>(() => _client.Attach(foreign)).Reason);
    }

    [Fact]
    public void RefusalsLeaveNothingBehind()
    {
        Serve();
        var r = Request();
        _sessions.CreateAdmin(_client, r, null, 100, 30);
        Assert.Equal(AdminErrors.Nonce, Refused(r)); // replay
        r = Request();
        r.Cwd = @"C:\";
        Assert.Equal(AdminErrors.Signature, Refused(r));
        Assert.Equal(AdminErrors.Shell, Refused(Request("pwsh")));
        Assert.Equal(AdminErrors.Folder, Refused(Request("cmd", @"\\srv\x")));
        Assert.Single(_sessions.All);
        for (int i = 1; i < AdminBroker.MaxSessions; i++) _sessions.CreateAdmin(_client, Request(), null, 100, 30);
        Assert.Equal(AdminErrors.Limit, Refused(Request()));
    }

    private string Refused(AdminRequest r) => Assert.Throws<AdminRefusedException>(() => _sessions.CreateAdmin(_client, r, null, 100, 30)).Reason;

    [Fact]
    public void RevokingEndsTheSessionsAndTheRight()
    {
        Serve();
        var (s, _) = _sessions.CreateAdmin(_client, Request(), null, 100, 30);
        _client.Revoke(_phone.Id);
        Until(() => !s.IsRunning);
        Assert.Empty(_place.Devices());
        Assert.Equal(AdminErrors.UnknownDevice, Refused(Request()));
    }

    [Fact]
    public void TheShellEndsWithTheHostAndTakesItsChildrenAlong()
    {
        Serve();
        var r = Request();
        var (s, a) = _sessions.CreateAdmin(_client, r, null, 100, 30);
        int pid = s.ShellPid!.Value;
        s.WriteSealed(AdminInput.Seal(_phone.KeyWith(a, r), 1, 0, "start /b ping -n 60 127.0.0.1\r"u8));
        int child = 0;
        Until(() => (child = Pkshell.Core.External.ExternalConsoles.SnapshotProcesses().FirstOrDefault(p => p.ParentPid == pid && p.Exe.Contains("ping", StringComparison.OrdinalIgnoreCase))?.Pid ?? 0) != 0);
        _sessions.Detach(); // host update
        Until(() => Gone(pid) && Gone(child));
    }

    [Fact]
    public void IdleSessionsAreWarnedAndClosedAndTheBrokerEnds()
    {
        var b = new AdminBroker(_place, new AdminConfig(), new AdminBroker.Limits
        {
            Quiet = TimeSpan.FromSeconds(4), Warning = TimeSpan.FromSeconds(2), Tick = TimeSpan.FromMilliseconds(200), Linger = TimeSpan.FromSeconds(6),
        });
        var run = Task.Run(b.Run);
        Until(() => Directory.GetFiles(@"\\.\pipe\").Any(f => f.EndsWith(_place.PipeName)));
        var (s, _) = _sessions.CreateAdmin(_client, Request(), null, 100, 30);
        var at = s.Attach("android", 100, 30);
        Until(() => Drain(at).Contains("곧 자동으로 닫힙니다"));
        Until(() => !s.IsRunning);
        Until(() => run.IsCompleted);
    }

    [Fact]
    public void ASecondServerOnTheNameFails()
    {
        Serve();
        Assert.ThrowsAny<Exception>(() => AdminPipe.CreateServer(_place, first: true));
    }

    [Fact]
    public void AFakeBrokerIsNotTrusted()
    {
        // A program without elevation took the name first: its pipe cannot be owned by Administrators.
        using var fake = AdminPipe.CreateServer(_place, first: true);
        Assert.Throws<InvalidOperationException>(() => AdminPipe.Connect(_place with { Secure = true }));
    }

    [Fact]
    public void OtherClientProgramsAreDropped()
    {
        var b = new AdminBroker(_place, _place.Config()!);
        _brokers.Add(b);
        Task.Run(b.Run);
        Until(() => Directory.GetFiles(@"\\.\pipe\").Any(f => f.EndsWith(_place.PipeName)));
        Assert.Equal("unavailable", Assert.Throws<AdminRefusedException>(() => _client.Challenge()).Reason);
    }

    [Fact]
    public void StatesOfTheFeature()
    {
        Assert.Equal(AdminClient.Ready, _client.State());
        Assert.Equal(AdminClient.Off, new AdminClient(_place, @"C:\dev\psh.exe").State()); // another host's
        _place.WriteConfig(new AdminConfig { Protocol = 0, UserSid = _place.UserSid, HostExe = HostExe });
        Assert.Equal(AdminClient.NeedsUpdate, _client.State());
        _place.WriteConfig(new AdminConfig { Protocol = 1, UserSid = "S-1-5-21-9", HostExe = HostExe });
        Assert.Equal(AdminClient.Off, _client.State());
        File.Delete(_place.Exe);
        Assert.Equal(AdminClient.Off, _client.State());
        Assert.Equal("off", Assert.Throws<AdminRefusedException>(() => _client.Challenge()).Reason);
    }

    [Fact]
    public void LeftoversOfAnAdminSessionAreNotHistory()
    {
        var home = Path.Combine(_dir, "home2");
        var dir = Path.Combine(home, "sessions", "abcabcabcabc");
        Directory.CreateDirectory(dir);
        File.WriteAllText(Path.Combine(dir, "meta.json"), """{"id":"abcabcabcabc","state":"running","adminDevice":"0123456789abcdef","cwd":"C:\\"}""");
        using var m = new SessionManager(home);
        Assert.Empty(m.All);
        Assert.False(Directory.Exists(dir));
    }
}
