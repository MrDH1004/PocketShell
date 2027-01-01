using System.Diagnostics;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using Pkshell.Core.Admin;
using Pkshell.Core.Native;
using Pkshell.Core.Util;

[assembly: DefaultDllImportSearchPaths(DllImportSearchPath.System32)]

// psh-admin.exe (DESIGN §20). Exit codes are AdminSetup.Result*.
//   install <userSid> <hostExeBase64>                     run from the setup copy in Program Files, elevated
//   uninstall                                             elevated
//   approve <deviceId> <keyBase64> <nameBase64>           elevated; asks in a window of its own
//   broker                                                started by the scheduled task
return Pkshell.Admin.Commands.Run(args);

namespace Pkshell.Admin
{
    internal static class Commands
    {
        private static AdminPlace _place = null!;

        public static int Run(string[] args)
        {
            SetDefaultDllDirectories(0x800); // LOAD_LIBRARY_SEARCH_SYSTEM32
            Log.Quiet = true;
            try
            {
                _place = AdminPlace.Current();
                if (_place.Secure)
                {
                    using var me = WindowsIdentity.GetCurrent();
                    // The filtered token of an administrator has the group for deny only: false there.
                    if (!new WindowsPrincipal(me).IsInRole(WindowsBuiltInRole.Administrator)) return AdminSetup.NotElevated;
                    OwnByAdministrators();
                }
                return args switch
                {
                    ["broker"] => Broker(),
                    ["install", var sid, var host] => Install(sid, Utf8(host)),
                    ["uninstall"] => Uninstall(),
                    ["approve", var id, var key, var name] => Approve(id, key, Utf8(name)),
                    _ => AdminSetup.BadArguments,
                };
            }
            catch (Exception ex)
            {
                Log.Error(ex.ToString());
                return AdminSetup.Failed;
            }
        }

        private static string Utf8(string base64) => Encoding.UTF8.GetString(Convert.FromBase64String(base64));

        /// <summary>The installed folder is as we made it, for this user. Logs to it from here on.</summary>
        private static AdminConfig? Installed()
        {
            if (_place.Secure && AdminAcl.FolderProblem(_place.Dir) is { } why) throw new InvalidOperationException("folder check: " + why);
            OpenLog();
            var c = _place.Config();
            if (c == null || !string.Equals(c.UserSid, _place.UserSid, StringComparison.Ordinal)) return null;
            // Started as the installed program, not as a copy elsewhere.
            return string.Equals(Environment.ProcessPath, _place.Exe, StringComparison.OrdinalIgnoreCase) ? c : null;
        }

        private static void OpenLog()
        {
            // One older file is kept, so that the record of who opened what is not gone at once.
            try { if (new FileInfo(_place.LogFile) is { Exists: true, Length: > 200 * 1024 }) File.Move(_place.LogFile, _place.LogFile + ".1", true); }
            catch (IOException) { }
            Log.InitFileAt(_place.LogFile);
        }

        private static int Broker()
        {
            if (Installed() is not { } config) return AdminSetup.NotInstalled;
            Log.Info($"broker {Version} started");
            new AdminBroker(_place, config).Run();
            Log.Info("broker ended");
            return AdminSetup.Ok;
        }

        private static int Install(string userSid, string hostExe)
        {
            // Another administrator's password in the UAC prompt: it would be set up for the wrong user.
            if (!string.Equals(userSid, _place.UserSid, StringComparison.Ordinal)) return AdminSetup.OtherUser;
            if (hostExe.Length > 400 || !Path.IsPathFullyQualified(hostExe) || hostExe.Any(c => char.IsControl(c) || c == '"')) return AdminSetup.BadArguments;
            var self = Environment.ProcessPath ?? "";
            if (!string.Equals(Path.GetDirectoryName(self), _place.Dir, StringComparison.OrdinalIgnoreCase)) return AdminSetup.BadArguments;
            var old = _place.Config();
            if (old != null && !string.Equals(old.UserSid, userSid, StringComparison.Ordinal)) return AdminSetup.OtherUserInstalled;

            if (_place.Secure) AdminAcl.Protect(_place.Dir);
            OpenLog();
            try
            {
                StopBroker();
                if (old == null) File.Delete(_place.DevicesFile); // left by a setup that failed: maybe another user's phones
                if (!string.Equals(self, _place.Exe, StringComparison.OrdinalIgnoreCase))
                {
                    Retry(() => File.Delete(_place.Exe));
                    File.Move(self, _place.Exe); // a running program may be renamed: nothing is left over
                }
                _place.WriteConfig(new AdminConfig { Protocol = AdminProtocol.Version, Version = Version, UserSid = userSid, HostExe = hostExe });
                if (_place.Secure)
                {
                    AdminAcl.Protect(_place.Dir);
                    if (AdminAcl.FolderProblem(_place.Dir) is { } why) throw new InvalidOperationException("folder check: " + why);
                    var sddl = AdminTask.Register(AdminPlace.TaskName, AdminTask.Xml(_place.Exe, userSid), userSid);
                    if (AdminTask.SddlProblem(sddl, userSid) is { } bad) throw new InvalidOperationException("task check: " + bad);
                }
                Log.Info($"installed {Version} for {userSid}, host {hostExe}");
                return AdminSetup.Ok;
            }
            catch (Exception ex)
            {
                Log.Error($"install failed: {ex}");
                // Half set up is off: without the configuration neither broker nor approval works.
                try { if (_place.Secure) AdminTask.Delete(AdminPlace.TaskName); } catch (InvalidOperationException) { }
                File.Delete(_place.ConfigFile);
                return AdminSetup.Failed;
            }
        }

        /// <summary>The caller deletes the folder afterwards (a program cannot delete itself).</summary>
        private static int Uninstall()
        {
            if (_place.Config() is { } c && !string.Equals(c.UserSid, _place.UserSid, StringComparison.Ordinal)) return AdminSetup.OtherUserInstalled;
            if (_place.Secure) AdminTask.Delete(AdminPlace.TaskName);
            StopBroker();
            File.Delete(_place.DevicesFile);
            File.Delete(_place.ConfigFile);
            return AdminSetup.Ok;
        }

        private static int Approve(string id, string keyText, string name)
        {
            if (Installed() == null) return AdminSetup.NotInstalled;
            if (!AdminProtocol.IsDeviceId(id) || AdminProtocol.P256Key(keyText) is not { } key) return AdminSetup.BadArguments;
            name = AdminProtocol.CleanName(name);
            var code = AdminProtocol.KeyCode(key);
            if (!Ask($"이 폰이 이 PC에서 관리자 권한 터미널을 열 수 있게 할까요?\n\n폰: {name}\n확인 코드: {code}\n\n"
                + "폰 화면에 나온 확인 코드와 같을 때만 [예]를 누르세요.\n허용하면 이 폰은 지문이나 화면 잠금 확인만으로 PC의 모든 것을 바꿀 수 있습니다."))
            {
                Log.Info($"approval of {name} ({id}) declined");
                return AdminSetup.Declined;
            }
            _place.UpdateDevices(list =>
            {
                list.RemoveAll(d => d.Id == id);
                list.Add(new AdminDevice { Id = id, Name = name, Key = Convert.ToBase64String(key), AddedAt = Ids.IsoNow() });
            });
            Log.Info($"approved {name} ({id}), code {code}");
            return AdminSetup.Ok;
        }

        private static bool Ask(string text)
        {
#if ADMIN_TEST
            if (Environment.GetEnvironmentVariable("PKSHELL_ADMIN_TEST_YES") == "1") return true;
#endif
            // MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2 | MB_TOPMOST | MB_SETFOREGROUND; IDYES = 6
            return MessageBox(IntPtr.Zero, text, "PocketShell 관리자 터미널", 0x4 | 0x30 | 0x100 | 0x40000 | 0x10000) == 6;
        }

        private static void StopBroker()
        {
            foreach (var p in Process.GetProcessesByName(Path.GetFileNameWithoutExtension(AdminPlace.ExeName)))
                using (p)
                {
                    if (p.Id == Environment.ProcessId || !string.Equals(AdminPipe.ImageOf(p.Id), _place.Exe, StringComparison.OrdinalIgnoreCase)) continue;
                    try
                    {
                        p.Kill();
                        p.WaitForExit(5000);
                    }
                    catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { Log.Warn($"stop broker {p.Id}: {ex.Message}"); }
                }
        }

        private static void Retry(Action a)
        {
            for (int i = 0; ; i++)
            {
                try { a(); return; }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException && i < 30) { Thread.Sleep(100); }
            }
        }

        private static string Version =>
            (Assembly.GetExecutingAssembly().GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "0").Split('+')[0];

        /// <summary>
        /// Files made from here on belong to Administrators, not to the user: an owner may change the ACL of his file,
        /// also from a program without elevation.
        /// </summary>
        private static unsafe void OwnByAdministrators()
        {
            var sid = new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null);
            var bytes = new byte[sid.BinaryLength];
            sid.GetBinaryForm(bytes, 0);
            fixed (byte* p = bytes)
            {
                IntPtr owner = (IntPtr)p; // TOKEN_OWNER { PSID Owner }
                // The process token itself (WindowsIdentity holds a copy with less access).
                if (!OpenProcessToken(GetCurrentProcess(), 0x0080 /* TOKEN_ADJUST_DEFAULT */, out var token)) throw Win32.LastError("OpenProcessToken");
                try { if (!SetTokenInformation(token, 4 /* TokenOwner */, &owner, sizeof(IntPtr))) throw Win32.LastError("SetTokenInformation(TokenOwner)"); }
                finally { Win32.CloseHandle(token); }
            }
        }

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool SetDefaultDllDirectories(uint flags);

        [DllImport("advapi32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool OpenProcessToken(IntPtr process, uint access, out IntPtr token);

        [DllImport("advapi32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern unsafe bool SetTokenInformation(IntPtr token, int infoClass, void* info, int length);

        [DllImport("kernel32.dll")]
        private static extern IntPtr GetCurrentProcess();

        [DllImport("user32.dll", CharSet = CharSet.Unicode, EntryPoint = "MessageBoxW")]
        private static extern int MessageBox(IntPtr owner, string text, string caption, uint type);
    }
}
