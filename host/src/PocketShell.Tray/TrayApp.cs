using System.Diagnostics;
using System.Reflection;
using Pkshell.Core.Util;

namespace PocketShell.Tray;

/// <summary>
/// Tray icon: keeps `psh serve` running in the background (start on launch, restart if it dies), with start/stop,
/// phone pairing (PIN), data folder and sign-in auto start in the menu.
/// </summary>
internal sealed class TrayApp : ApplicationContext
{
    private readonly string _home;
    private readonly ServerControl _server;
    private readonly NotifyIcon _icon;
    private readonly Icon _runningIcon;
    private readonly Icon _stoppedIcon;
    private readonly ToolStripMenuItem _status;
    /// <summary>One item: "서버 중지" while the server runs, "서버 시작" when it is stopped.</summary>
    private readonly ToolStripMenuItem _serverToggle;
    /// <summary>Top-level "업데이트 설치 (vX)…", shown only once the host knows a newer release.</summary>
    private readonly ToolStripMenuItem _updateNow;
    private readonly ToolStripMenuItem _autoStart;
    /// <summary>"업데이트 확인…", or "업데이트 설치 (vX)…" once the host knows a newer release.</summary>
    private readonly ToolStripMenuItem _updateItem;
    private string? _updateLatest;
    private string? _updateCurrent;
    private string _updateMode = Pkshell.Core.Update.UpdateModes.Auto;
    private bool _updateBusy;
    private UpdateForm? _updateForm;
    /// <summary>While the update window shows "설치 완료": the tray restarts on the new files after this.</summary>
    private DateTime? _restartHoldUntil;
    private bool _restartHinted;
    private static readonly TimeSpan ShowDoneFor = TimeSpan.FromSeconds(3);
    private DateTime _nextUpdatePoll = DateTime.MinValue;
    private static readonly TimeSpan UpdatePollEvery = TimeSpan.FromMinutes(5);
    private readonly System.Windows.Forms.Timer _timer;
    private readonly string _version;
    /// <summary>Full informational version of this build (incl. +commit), compared with the installed PocketShell.dll.</summary>
    private readonly string _buildVersion;
    /// <summary>Hint set by a new `psh serve` after a committed update; a restart still requires a newer installed build.</summary>
    private readonly EventWaitHandle _restartEvent;
    /// <summary>Set by the server when remote control of this PC (PC 화면 조작) starts or ends.</summary>
    private readonly EventWaitHandle _remoteControlEvent;
    /// <summary>The running icon with a red dot: shown for as long as a phone controls the PC.</summary>
    private readonly Icon _controlIcon;
    /// <summary>Set by the server when a phone asks to be registered for admin terminals.</summary>
    private readonly EventWaitHandle _adminEvent;
    /// <summary>"관리자 터미널 승인 대기 (폰)…", only while a phone waits.</summary>
    private readonly ToolStripMenuItem _adminWaiting;
    /// <summary>"원격 조작 끊기 (기기)", only while a phone controls.</summary>
    private readonly ToolStripMenuItem _remoteStop;
    /// <summary>Name of the controlling device; null when nobody controls.</summary>
    private string? _remoteName;
    private int _remoteTicks;
    /// <summary>Since when the installed build differs from this one (fallback restart when the hint was missed).</summary>
    private DateTime? _installedDiffersSince;
    private DateTime _nextRestartTry = DateTime.MinValue;
    private static readonly TimeSpan RestartWithoutHintAfter = TimeSpan.FromSeconds(60);
    private static readonly TimeSpan RestartRetryDelay = TimeSpan.FromSeconds(60);

    /// <summary>The user wants the server up (cleared by "서버 중지"); drives the watchdog restart.</summary>
    private bool _wantRunning = true;
    private bool _busy;
    private bool? _lastRunning;
    private int _downTicks;
    private readonly Queue<DateTime> _restarts = new();
    private PinForm? _pinForm;

    /// <param name="openPin">`--pair` (installer's last step): open 휴대폰 연결 once the server is up.</param>
    /// <param name="afterUpdate">Started by the previous tray after an update was installed: say so once.</param>
    public TrayApp(string home, bool openPin = false, bool afterUpdate = false)
    {
        _home = home;
        _server = new ServerControl(home);
        _buildVersion = typeof(TrayApp).Assembly.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "";
        _version = _buildVersion.Split('+')[0];
        _runningIcon = LoadIcon("tray-running.ico");
        _stoppedIcon = LoadIcon("tray-stopped.ico");
        _controlIcon = WithBadge(_runningIcon);
        _remoteStop = new ToolStripMenuItem("원격 조작 끊기", null, async (_, _) => await StopRemoteAsync()) { Visible = false };

        _status = new ToolStripMenuItem { Enabled = false };
        var bold = new Font(SystemFonts.MenuFont ?? Control.DefaultFont, FontStyle.Bold);
        _serverToggle = new ToolStripMenuItem("서버 중지", null, async (_, _) =>
        {
            if (_server.IsRunning) await StopAsync();
            else await StartAsync(userAction: true);
        });
        var pair = new ToolStripMenuItem("휴대폰 연결 (PIN)…", null, (_, _) => ShowPin()) { Font = bold };
        _autoStart = new ToolStripMenuItem("Windows 시작 시 자동 실행", null, (_, _) => ToggleAutoStart());
        _updateItem = new ToolStripMenuItem("업데이트 확인…", null, async (_, _) => await CheckUpdateAsync());
        _updateNow = new ToolStripMenuItem("업데이트 설치…", null, async (_, _) => await CheckUpdateAsync()) { Font = bold, Visible = false };
        _adminWaiting = new ToolStripMenuItem("관리자 터미널 승인 대기…", null, (_, _) => ShowAdmin()) { Font = bold, Visible = false };
        // Main actions first; settings and help in two submenus (was one long list of 12).
        var settings = new ToolStripMenuItem("설정");
        settings.DropDownItems.AddRange(new ToolStripItem[] { _autoStart, _updateItem, new ToolStripMenuItem("관리자 터미널 허용…", null, (_, _) => ShowAdmin()) });
        var help = new ToolStripMenuItem("도움말");
        help.DropDownItems.AddRange(new ToolStripItem[]
        {
            new ToolStripMenuItem("의견 보내기 (버그 · 개선 · 문의)…", null, (_, _) => ShowFeedback()),
            new ToolStripSeparator(),
            new ToolStripMenuItem("데이터 폴더 열기", null, (_, _) => OpenFolder(_home)),
            new ToolStripMenuItem("로그 폴더 열기", null, (_, _) => OpenFolder(PkshellPaths.LogsDir(_home))),
        });
        var menu = new ContextMenuStrip();
        menu.Items.AddRange(new ToolStripItem[]
        {
            _status, _remoteStop, _adminWaiting, new ToolStripSeparator(),
            pair, new ToolStripMenuItem("연결된 기기…", null, (_, _) => ShowDevices()), new ToolStripMenuItem("프로젝트 폴더…", null, (_, _) => ShowProjects()), _updateNow, new ToolStripSeparator(),
            _serverToggle, settings, help, new ToolStripSeparator(),
            new ToolStripMenuItem("종료 (서버도 중지)", null, async (_, _) => await ExitAsync()),
        });
        menu.Opening += (_, _) => { Refresh(); _ = PollUpdateAsync(); _ = RefreshAdminAsync(announce: false); };

        _icon = new NotifyIcon { Icon = _stoppedIcon, ContextMenuStrip = menu, Visible = true, Text = Brand.Name };
        _icon.DoubleClick += (_, _) => ShowPin();

        FirstRunAutoStart();
        _restartEvent = new EventWaitHandle(false, EventResetMode.AutoReset, Brand.TrayRestartEventName(_server.Port));
        _remoteControlEvent = new EventWaitHandle(false, EventResetMode.AutoReset, Brand.RemoteControlEventName(_server.Port));
        _adminEvent = new EventWaitHandle(false, EventResetMode.AutoReset, Brand.AdminRequestEventName(_server.Port));
        _timer = new System.Windows.Forms.Timer { Interval = 2000 };
        _timer.Tick += async (_, _) => await TickAsync();
        _timer.Start();
        _ = StartupAsync(openPin);
        if (afterUpdate && _version.Length > 0)
            _icon.ShowBalloonTip(4000, Brand.Name, $"업데이트 완료: v{_version}", ToolTipIcon.Info);
    }

    private async Task StartupAsync(bool openPin)
    {
        await StartAsync(userAction: false);
        AskProjectFolderOnce(); // the server is already up meanwhile; it uses Documents until this is answered
        if (!openPin || !_server.IsRunning) return;
        await Task.Delay(1000); // the serve mutex appears just before the listeners open
        ShowPin();
    }

    /// <summary>
    /// First launch without projects.json: asks once where the phone's new projects go. "문서 폴더 사용", closing
    /// the question or cancelling the folder picker all save the Documents folder, so it is not asked again.
    /// </summary>
    private void AskProjectFolderOnce()
    {
        if (Pkshell.Core.Projects.ProjectStore.IsConfigured(_home)) return;
        var docs = Pkshell.Core.Projects.ProjectStore.DefaultRoot;
        var pick = new TaskDialogButton("폴더 선택…");
        var useDocs = new TaskDialogButton("문서 폴더 사용");
        var page = new TaskDialogPage
        {
            Caption = Brand.Name,
            Heading = "PC 작업 폴더를 정하세요",
            Text = "휴대폰에서 새 프로젝트를 만들면 이 폴더 안에 프로젝트 폴더를 만들고 그 폴더에서 세션을 시작합니다.\n\n" +
                   $"정하지 않으면 문서 폴더를 씁니다:\n{docs}\n\n나중에 트레이 아이콘 메뉴 > 프로젝트 폴더에서 바꿀 수 있습니다.",
            Icon = TaskDialogIcon.Information,
            Buttons = { pick, useDocs },
            DefaultButton = pick,
            AllowCancel = true,
        };
        string root = docs;
        if (TaskDialog.ShowDialog(page) == pick)
        {
            using var dlg = new FolderBrowserDialog { Description = "프로젝트를 만들 폴더", UseDescriptionForTitle = true, ShowNewFolderButton = true, InitialDirectory = docs };
            if (dlg.ShowDialog() == DialogResult.OK && !string.IsNullOrWhiteSpace(dlg.SelectedPath)) root = dlg.SelectedPath;
        }
        try
        {
            Pkshell.Core.Projects.ProjectStore.Save(_home, new Pkshell.Core.Projects.ProjectSettings { Roots = { root } });
            TrayLog.Write(_home, "project folder (first run): " + root);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { TrayLog.Write(_home, "cannot save the project folder: " + ex.Message); }
    }

    /// <summary>Reads who controls the PC from the server and shows it (icon, tooltip, menu); a balloon when it starts.</summary>
    private async Task RefreshRemoteAsync()
    {
        string? name = null;
        try
        {
            var (status, body) = await LocalApi.SendAsync(_home, _server.Port, HttpMethod.Get, "api/screen/control", timeout: TimeSpan.FromSeconds(3));
            if (status != 200) return; // an older server: nothing to show
            if (body.TryGetProperty("active", out var a) && a.ValueKind == System.Text.Json.JsonValueKind.True)
            {
                name = LocalApi.Str(body, "name");
                if (name.Length == 0) name = LocalApi.Str(body, "device");
                if (name.Length == 0) name = "휴대폰";
            }
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            return; // server not reachable right now: keep what is shown
        }
        bool started = name != null && _remoteName == null;
        _remoteName = name;
        Refresh();
        if (started) _icon.ShowBalloonTip(5000, Brand.Name, $"폰({name})에서 이 PC를 원격 조작 중입니다. 트레이 메뉴에서 끊을 수 있습니다.", ToolTipIcon.Warning);
    }

    private async Task StopRemoteAsync()
    {
        try
        {
            await LocalApi.SendAsync(_home, _server.Port, HttpMethod.Post, "api/screen/control/stop", "{}", TimeSpan.FromSeconds(3));
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            _icon.ShowBalloonTip(3000, Brand.Name, "원격 조작을 끊지 못했습니다: " + ex.Message, ToolTipIcon.Error);
        }
        await RefreshRemoteAsync();
    }

    /// <summary><paramref name="icon"/> with a red dot in the lower right corner (kept for the app's lifetime).</summary>
    private static Icon WithBadge(Icon icon)
    {
        using var bmp = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            g.DrawIcon(icon, new Rectangle(0, 0, 32, 32));
            g.FillEllipse(Brushes.Red, 17, 17, 14, 14);
            using var pen = new Pen(Color.White, 2);
            g.DrawEllipse(pen, 17, 17, 14, 14);
        }
        return Icon.FromHandle(bmp.GetHicon());
    }

    private static Icon LoadIcon(string name)
    {
        using var s = typeof(TrayApp).Assembly.GetManifestResourceStream(name)
            ?? throw new InvalidOperationException($"embedded icon {name} missing");
        return new Icon(s, SystemInformation.SmallIconSize);
    }

    /// <summary>Auto start defaults to on: enabled once on the first launch, afterwards the menu toggle decides.</summary>
    private void FirstRunAutoStart()
    {
        // The Run entry starts the tray with the default data folder: a tray for another PKSHELL_HOME (a second
        // server, a test copy) must not point it at its own exe — after a reboot that copy would start for the
        // default folder instead of the installed tray.
        if (!string.IsNullOrEmpty(Environment.GetEnvironmentVariable("PKSHELL_HOME"))) return;
        var flag = Path.Combine(_home, "tray-autostart-initialized");
        if (File.Exists(flag)) return;
        try
        {
            AutoStart.Set(true);
            File.WriteAllText(flag, DateTime.Now.ToString("O"));
        }
        catch (UnauthorizedAccessException ex) { TrayLog.Write(_home, "auto start init failed: " + ex.Message); }
        catch (IOException ex) { TrayLog.Write(_home, "auto start init failed: " + ex.Message); }
    }

    private void Refresh()
    {
        var running = _server.IsRunning;
        _status.Text = (running ? "● 실행 중" : "○ 중지됨") + (_version.Length > 0 ? $"  ·  v{_version}" : "") + $"  ·  포트 {_server.Port}";
        _serverToggle.Text = running ? "서버 중지" : "서버 시작";
        _serverToggle.Enabled = !_busy;
        _autoStart.Checked = AutoStart.IsEnabled;
        _updateItem.Enabled = running && !_updateBusy;
        _updateItem.Text = _updateLatest != null ? $"업데이트 설치 (v{_updateLatest})…" : "업데이트 확인…";
        _updateNow.Visible = _updateLatest != null;
        _updateNow.Enabled = running && !_updateBusy;
        _updateNow.Text = $"업데이트 설치 (v{_updateLatest})…";
        if (!running) _remoteName = null;
        _remoteStop.Visible = _remoteName != null;
        _remoteStop.Text = $"원격 조작 끊기 ({_remoteName})";
        _icon.Icon = _remoteName != null ? _controlIcon : running ? _runningIcon : _stoppedIcon;
        var text = $"{Brand.Name} — {(_remoteName != null ? "폰에서 원격 조작 중" : running ? "실행 중" : "중지됨")}";
        _icon.Text = text.Length > 63 ? text[..63] : text;
        _lastRunning = running;
    }

    private async Task TickAsync()
    {
        if (_busy) return;
        // The hint is a one-shot signal: keep it while the update window still shows "설치 완료".
        if (_restartEvent.WaitOne(0)) _restartHinted = true;
        // Remote control changed (event), and every 30 s in case an event was missed (tray restarted meanwhile).
        if (_remoteControlEvent.WaitOne(0) || (_server.IsRunning && ++_remoteTicks % 15 == 0)) await RefreshRemoteAsync();
        if (_adminEvent.WaitOne(0)) await RefreshAdminAsync(announce: true);
        if (ShouldRestartForUpdate(hinted: _restartHinted))
        {
            // An open update window first shows "설치 완료" for a moment; the tray then restarts on the new files.
            if (_restartHoldUntil == null && _updateForm is { IsDisposed: false, Visible: true })
            {
                _updateForm.ShowDone();
                _restartHoldUntil = DateTime.UtcNow + ShowDoneFor;
            }
            if (_restartHoldUntil is { } until && DateTime.UtcNow < until) return;
            RestartForUpdate();
            return;
        }
        var running = _server.IsRunning;
        if (running != _lastRunning) Refresh();
        if (running && DateTime.UtcNow >= _nextUpdatePoll) _ = PollUpdateAsync();
        if (running || !_wantRunning) { _downTicks = 0; return; }
        // Down while wanted (crash, or an update handoff that failed): restart after ~4 s, at most 3 times in 5 min.
        if (++_downTicks < 2) return;
        _downTicks = 0;
        while (_restarts.Count > 0 && DateTime.Now - _restarts.Peek() > TimeSpan.FromMinutes(5)) _restarts.Dequeue();
        if (_restarts.Count >= 3)
        {
            _wantRunning = false;
            _icon.ShowBalloonTip(5000, Brand.Name, "서버가 반복해서 종료되어 자동 재시작을 멈췄습니다. 로그 폴더를 확인하세요.", ToolTipIcon.Error);
            TrayLog.Write(_home, "watchdog gave up after 3 restarts in 5 min");
            return;
        }
        _restarts.Enqueue(DateTime.Now);
        TrayLog.Write(_home, "server not running: watchdog restart");
        await StartAsync(userAction: false);
    }

    private async Task StartAsync(bool userAction)
    {
        if (_busy) return;
        _busy = true;
        _wantRunning = true;
        try
        {
            var err = _server.Start();
            if (err != null)
            {
                TrayLog.Write(_home, "start failed: " + err);
                _icon.ShowBalloonTip(5000, Brand.Name, "서버를 시작하지 못했습니다: " + err, ToolTipIcon.Error);
                return;
            }
            for (int i = 0; i < 40 && !_server.IsRunning; i++) await Task.Delay(250);
            if (userAction && _server.IsRunning) _icon.ShowBalloonTip(2000, Brand.Name, "서버가 실행 중입니다.", ToolTipIcon.Info);
        }
        finally
        {
            _busy = false;
            Refresh();
        }
    }

    private async Task StopAsync()
    {
        if (_busy) return;
        _busy = true;
        _wantRunning = false;
        try
        {
            if (!await _server.StopAsync(TimeSpan.FromSeconds(10)))
                _icon.ShowBalloonTip(5000, Brand.Name, "서버가 10초 안에 종료되지 않았습니다.", ToolTipIcon.Warning);
        }
        finally
        {
            _busy = false;
            Refresh();
        }
    }

    private void ShowPin()
    {
        if (!_server.IsRunning)
        {
            _icon.ShowBalloonTip(3000, Brand.Name, "서버가 중지되어 있습니다. 먼저 서버를 시작하세요.", ToolTipIcon.Warning);
            return;
        }
        if (_pinForm is { IsDisposed: false })
        {
            _pinForm.Activate();
            return;
        }
        _pinForm = new PinForm(_home, _server.Port);
        _pinForm.FormClosed += (_, _) => _pinForm = null;
        _pinForm.Show();
        _pinForm.Activate();
    }

    private DevicesForm? _devicesForm;

    private void ShowDevices()
    {
        if (!_server.IsRunning)
        {
            _icon.ShowBalloonTip(3000, Brand.Name, "서버가 중지되어 있습니다. 먼저 서버를 시작하세요.", ToolTipIcon.Warning);
            return;
        }
        if (_devicesForm is { IsDisposed: false })
        {
            _devicesForm.Activate();
            return;
        }
        _devicesForm = new DevicesForm(_home, _server.Port);
        _devicesForm.FormClosed += (_, _) => _devicesForm = null;
        _devicesForm.Show();
        _devicesForm.Activate();
    }

    private AdminForm? _adminForm;

    private void ShowAdmin()
    {
        if (_adminForm is { IsDisposed: false })
        {
            _adminForm.Activate();
            return;
        }
        _adminForm = new AdminForm(_home, _server.Port, _server.CliPath);
        _adminForm.FormClosed += (_, _) => _adminForm = null;
        _adminForm.Show();
        _adminForm.Activate();
    }

    /// <summary>Which phone waits to be approved for admin terminals: menu item, and a balloon when it just asked.</summary>
    private async Task RefreshAdminAsync(bool announce)
    {
        try
        {
            var waiting = (await AdminStatus.ReadAsync(_home, _server.Port))?.Phones.FirstOrDefault(p => p.Pending);
            _adminWaiting.Visible = waiting != null;
            _adminWaiting.Text = $"관리자 터미널 승인 대기 ({waiting?.Name})…";
            if (waiting == null || !announce) return;
            if (_adminForm is { IsDisposed: false }) await _adminForm.ReloadAsync();
            else _icon.ShowBalloonTip(8000, Brand.Name, $"폰({waiting.Name})이 관리자 터미널 등록을 요청했습니다. 직접 요청했다면 트레이 메뉴에서 승인하세요.", ToolTipIcon.Warning);
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException) { } // server away: nothing to show
    }

    private FeedbackForm? _feedbackForm;

    private void ShowFeedback()
    {
        if (_feedbackForm is { IsDisposed: false })
        {
            _feedbackForm.Activate();
            return;
        }
        _feedbackForm = new FeedbackForm(_home, _version);
        _feedbackForm.FormClosed += (_, _) => _feedbackForm = null;
        _feedbackForm.Show();
        _feedbackForm.Activate();
    }

    private ProjectsForm? _projectsForm;

    private void ShowProjects()
    {
        if (_projectsForm is { IsDisposed: false })
        {
            _projectsForm.Activate();
            return;
        }
        _projectsForm = new ProjectsForm(_home);
        _projectsForm.FormClosed += (_, _) => _projectsForm = null;
        _projectsForm.Show();
        _projectsForm.Activate();
    }

    // ------------------------------------------------------------ updates (the host checks every 3 hours, DESIGN §11.3)

    /// <summary>Reads GET /api/update: menu text, and one balloon per new version the host has found.</summary>
    private async Task PollUpdateAsync()
    {
        _nextUpdatePoll = DateTime.UtcNow + UpdatePollEvery;
        try
        {
            var (status, body) = await LocalApi.SendAsync(_home, _server.Port, HttpMethod.Get, "api/update");
            if (status != 200) return;
            ApplyUpdateStatus(body);
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException) { /* server starting/stopping */ }
    }

    private void ApplyUpdateStatus(System.Text.Json.JsonElement st, bool notify = true)
    {
        var state = LocalApi.Str(st, "state");
        var latest = LocalApi.Str(st, "latest");
        _updateLatest = state is "available" or "downloading" or "ready" && latest.Length > 0 ? latest : null;
        _updateCurrent = LocalApi.Str(st, "current");
        if (LocalApi.Str(st, "mode") is { Length: > 0 } mode) _updateMode = mode;
        // Asked once per version (kept across tray restarts); afterwards the bold menu item is the way in.
        if (_updateLatest != null && notify && _updateLatest != PromptedVersion())
        {
            RememberPrompted(_updateLatest);
            ShowUpdateForm();
        }
        Refresh();
    }

    private string PromptedFile => Path.Combine(_home, "tray-update-prompted");

    private string PromptedVersion()
    {
        try { return File.Exists(PromptedFile) ? File.ReadAllText(PromptedFile).Trim() : ""; }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return ""; }
    }

    private void RememberPrompted(string version)
    {
        try { File.WriteAllText(PromptedFile, version); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { TrayLog.Write(_home, "cannot remember the update prompt: " + ex.Message); }
    }

    /// <summary>Opens the update window for the newest known version ("지금 설치" / "나중에", then progress).</summary>
    private void ShowUpdateForm()
    {
        if (_updateLatest == null) return;
        if (_updateForm is { IsDisposed: false })
        {
            _updateForm.Activate();
            return;
        }
        _updateForm = new UpdateForm(_updateLatest, _updateCurrent ?? _version, _updateMode,
            install: () => ApplyUpdateAsync(force: false), poll: ReadUpdateStatusAsync,
            installedIsNew: () => InstalledBuildVersion() is { } v && _buildVersion.Length > 0 && !string.Equals(v, _buildVersion, StringComparison.Ordinal));
        _updateForm.FormClosed += (_, _) => _updateForm = null;
        _updateForm.Show();
        _updateForm.Activate();
    }

    /// <summary>GET /api/update for the update window; null while the host does not answer (it is swapping files).</summary>
    private async Task<Pkshell.Core.Update.UpdateStatus?> ReadUpdateStatusAsync()
    {
        try
        {
            var (status, body) = await LocalApi.SendAsync(_home, _server.Port, HttpMethod.Get, "api/update", timeout: TimeSpan.FromSeconds(3));
            if (status != 200) return null;
            return System.Text.Json.JsonSerializer.Deserialize<Pkshell.Core.Update.UpdateStatus>(body.GetRawText(), Json.Options);
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException or System.Text.Json.JsonException) { return null; }
    }

    /// <summary>Menu "업데이트 확인…": asks the host to check now, then offers to install a newer release.</summary>
    private async Task CheckUpdateAsync()
    {
        if (_updateBusy) return;
        _updateBusy = true;
        Refresh();
        try
        {
            var (status, st) = await LocalApi.SendAsync(_home, _server.Port, HttpMethod.Post, "api/update/check", timeout: TimeSpan.FromSeconds(60));
            if (status != 200) { ShowError($"업데이트를 확인하지 못했습니다 (HTTP {status}). 잠시 후 다시 시도하세요."); return; }
            ApplyUpdateStatus(st, notify: false); // the dialog below says it
            var current = LocalApi.Str(st, "current");
            var state = LocalApi.Str(st, "state");
            if (state == "error" && _updateLatest == null)
            {
                ShowError($"업데이트를 확인하지 못했습니다: {LocalApi.Str(st, "error")}\n인터넷 연결을 확인하고 다시 시도하세요. 자세한 내용은 로그 폴더에 있습니다.");
                return;
            }
            if (_updateLatest == null)
            {
                MessageBox.Show($"최신 버전을 사용 중입니다 (v{current}).", $"{Brand.Name} 업데이트", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            RememberPrompted(_updateLatest);
            ShowUpdateForm();
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            ShowError($"서버에 연결하지 못했습니다: {ex.Message}\n서버가 실행 중인지 확인하세요.");
        }
        finally
        {
            _updateBusy = false;
            Refresh();
        }
    }

    /// <summary>Asks the host to install; with sessions running it asks the user first. True once the install has started.</summary>
    private async Task<bool> ApplyUpdateAsync(bool force, bool killWorking = false)
    {
        var request = killWorking ? "{\"force\":true,\"killWorking\":true}" : force ? "{\"force\":true}" : "{}";
        var (status, body) = await LocalApi.SendAsync(_home, _server.Port, HttpMethod.Post, "api/update/apply", request);
        if (status == 409)
        {
            var n = body.TryGetProperty("runningSessions", out var r) && r.TryGetInt32(out var c) ? c : 0;
            var working = body.TryGetProperty("workingAgents", out var w) && w.TryGetInt32(out var wc) ? wc : 0;
            var names = UpdateSessionLines(body);
            // Only auto mode installs by itself later; in notify mode "아니요" just leaves it for the menu.
            var later = _updateMode == Pkshell.Core.Update.UpdateModes.Auto ? " '아니요'를 누르면 세션이 모두 끝난 뒤 자동으로 설치됩니다." : "";
            if (force && working > 0)
            {
                // Second, separate question: an AI is in the middle of a turn and would be cut off.
                var sure = MessageBox.Show(
                    $"AI가 작업 중인 세션이 {working}개 있습니다. 지금 설치하면 작업이 중간에 끊깁니다.\n\n{names}\n\n그래도 종료하고 설치할까요?{later}",
                    $"{Brand.Name} 업데이트", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2);
                return sure == DialogResult.Yes && await ApplyUpdateAsync(force: true, killWorking: true);
            }
            var ask = MessageBox.Show(
                $"이 PC에서 연 세션 {n}개가 실행 중입니다. 지금 설치하면 이 세션들이 종료됩니다.\n\n{names}\n\n세션을 종료하고 설치할까요?{later}",
                $"{Brand.Name} 업데이트", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2);
            return ask == DialogResult.Yes && await ApplyUpdateAsync(force: true);
        }
        if (status != 200) { ShowError($"업데이트를 시작하지 못했습니다: {LocalApi.Str(body, "error")}\n잠시 후 다시 시도하세요."); return false; }
        return true;
    }

    /// <summary>The sessions an apply would end, one per line ("· title (AI 작업 중)"), at most eight.</summary>
    private static string UpdateSessionLines(System.Text.Json.JsonElement body)
    {
        if (!body.TryGetProperty("sessions", out var list) || list.ValueKind != System.Text.Json.JsonValueKind.Array) return "";
        var lines = new List<string>();
        foreach (var s in list.EnumerateArray())
        {
            var title = LocalApi.Str(s, "title");
            if (title.Length == 0) title = LocalApi.Str(s, "id");
            var mark = LocalApi.Str(s, "agentState") switch
            {
                "working" => " (AI 작업 중)",
                "waiting" => " (AI 입력 대기)",
                _ => "",
            };
            lines.Add("· " + title + mark);
        }
        const int max = 8;
        if (lines.Count > max) lines = lines.Take(max).Append($"· 외 {lines.Count - max}개").ToList();
        return string.Join("\n", lines);
    }

    private static void ShowError(string text) =>
        MessageBox.Show(text, $"{Brand.Name} 업데이트", MessageBoxButtons.OK, MessageBoxIcon.Warning);

    private void ToggleAutoStart()
    {
        try { AutoStart.Set(!AutoStart.IsEnabled); }
        catch (UnauthorizedAccessException ex) { _icon.ShowBalloonTip(3000, Brand.Name, ex.Message, ToolTipIcon.Error); }
        Refresh();
    }

    private static void OpenFolder(string dir)
    {
        Directory.CreateDirectory(dir);
        Process.Start(new ProcessStartInfo("explorer.exe", $"\"{dir}\"") { UseShellExecute = true })?.Dispose();
    }

    /// <summary>
    /// True when the installed PocketShell.dll is a different build than this process and either the server hinted that
    /// its update is committed or the difference has lasted <see cref="RestartWithoutHintAfter"/> (hint missed, port
    /// changed). A hint alone never restarts the tray, so a stray signal is harmless.
    /// </summary>
    private bool ShouldRestartForUpdate(bool hinted)
    {
        var installed = InstalledBuildVersion();
        if (installed == null || _buildVersion.Length == 0 || string.Equals(installed, _buildVersion, StringComparison.Ordinal))
        {
            if (hinted) TrayLog.Write(_home, $"restart hint ignored: installed={installed ?? "(none)"} running={_buildVersion}");
            _installedDiffersSince = null;
            return false;
        }
        var now = DateTime.UtcNow;
        if (_installedDiffersSince == null) TrayLog.Write(_home, $"installed build {installed} differs from running {_buildVersion} (hinted={hinted})");
        _installedDiffersSince ??= now;
        if (now < _nextRestartTry) return false;
        return hinted || now - _installedDiffersSince.Value >= RestartWithoutHintAfter;
    }

    /// <summary>
    /// Version of the installed psh.dll (same release, same informational version as the tray). Not PocketShell.dll:
    /// for a file loaded in this process, FileVersionInfo keeps returning the loaded (pre-update) image's version.
    /// </summary>
    private static string? InstalledBuildVersion()
    {
        var dll = Path.Combine(AppContext.BaseDirectory, Path.ChangeExtension(Brand.CliExe, ".dll"));
        try
        {
            var v = FileVersionInfo.GetVersionInfo(dll).ProductVersion;
            return string.IsNullOrEmpty(v) ? null : v;
        }
        catch (FileNotFoundException) { return null; } // mid-swap
    }

    /// <summary>
    /// The install dir now holds a newer build while this process still runs (and locks) the previous one: start the
    /// new PocketShell.exe, which waits for this process to exit, and quit without stopping the server.
    /// On failure this tray keeps running and tries again after <see cref="RestartRetryDelay"/>.
    /// </summary>
    private void RestartForUpdate()
    {
        _nextRestartTry = DateTime.UtcNow + RestartRetryDelay;
        var exe = Path.Combine(AppContext.BaseDirectory, Brand.TrayExe);
        var psi = new ProcessStartInfo(exe) { UseShellExecute = false, WorkingDirectory = AppContext.BaseDirectory };
        psi.ArgumentList.Add(Program.WaitPidArg);
        psi.ArgumentList.Add(Environment.ProcessId.ToString(System.Globalization.CultureInfo.InvariantCulture));
        try
        {
            using var p = Process.Start(psi);
            if (p == null) { TrayLog.Write(_home, "update restart: Process.Start returned null; keeping this tray"); return; }
            TrayLog.Write(_home, $"update installed: restarting tray (v{_version} -> new pid {p.Id})");
        }
        catch (System.ComponentModel.Win32Exception ex)
        {
            TrayLog.Write(_home, $"update restart: cannot start {exe}: {ex.Message}; keeping this tray");
            return;
        }
        _timer.Stop();
        _icon.Visible = false;
        _icon.Dispose();
        _pinForm?.Close();
        _projectsForm?.Close();
        _updateForm?.Close();
        _restartEvent.Dispose();
        _remoteControlEvent.Dispose();
        ExitThread();
    }

    private async Task ExitAsync()
    {
        _timer.Stop();
        _icon.Text = $"{Brand.Name} — 종료 중…";
        await _server.StopAsync(TimeSpan.FromSeconds(10));
        _icon.Visible = false;
        _icon.Dispose();
        _pinForm?.Close();
        _projectsForm?.Close();
        ExitThread();
    }
}
