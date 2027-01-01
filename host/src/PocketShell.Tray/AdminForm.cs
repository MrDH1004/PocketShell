using System.ComponentModel;
using System.Diagnostics;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json;
using Pkshell.Core.Admin;
using Pkshell.Core.Util;

namespace PocketShell.Tray;

/// <summary>A phone in the admin terminal list: approved, or (Pending) waiting for it.</summary>
internal sealed record AdminPhone(string Id, string Name, string Code, string Key, bool Pending);

internal sealed record AdminStatus(string State, List<AdminPhone> Phones)
{
    public static async Task<AdminStatus?> ReadAsync(string home, int port)
    {
        var (status, body) = await LocalApi.SendAsync(home, port, HttpMethod.Get, "api/admin", timeout: TimeSpan.FromSeconds(5));
        if (status != 200) return null;
        var phones = new List<AdminPhone>();
        foreach (var (list, pending) in new[] { ("pending", true), ("devices", false) })
            if (body.TryGetProperty(list, out var a) && a.ValueKind == JsonValueKind.Array)
                phones.AddRange(a.EnumerateArray().Select(e => new AdminPhone(LocalApi.Str(e, "id"), LocalApi.Str(e, "name"), LocalApi.Str(e, "code"), LocalApi.Str(e, "key"), pending)));
        return new AdminStatus(LocalApi.Str(body, "state"), phones);
    }
}

/// <summary>
/// "관리자 터미널": turns the feature on and off and approves phones (DESIGN §20). Every step that gives a right is a UAC
/// prompt; this program itself is never elevated.
/// </summary>
internal sealed class AdminForm : Form
{
    private readonly string _home;
    private readonly int _port;
    private readonly string _cliPath;
    private readonly AdminPlace _place = AdminPlace.Current();
    private readonly Label _state;
    private readonly ListView _list;
    private readonly Button _power, _approve, _remove;
    private readonly System.Windows.Forms.Timer _timer;
    private AdminStatus? _status;
    private bool _busy, _loading;

    public AdminForm(string home, int port, string cliPath)
    {
        _home = home;
        _port = port;
        _cliPath = cliPath;
        Text = $"{Brand.Name} — 관리자 터미널";
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(620, 400);
        Font = SystemFonts.MessageBoxFont ?? Control.DefaultFont;

        var help = new Label
        {
            AutoSize = false, Location = new Point(12, 10), Size = new Size(596, 124),
            Text = "켜 두면 승인한 폰에서 지문이나 화면 잠금을 확인한 뒤 관리자 권한 터미널을 열 수 있습니다. PC 앞에 아무도 없어도 열립니다.\n\n" +
                   "1. [켜기]를 누르고 Windows의 확인 창에서 [예]를 누릅니다 (한 번만).\n" +
                   "2. 폰의 새 세션 창에서 '관리자 권한으로 열기'를 켜고 등록을 요청합니다.\n" +
                   "3. 아래 목록에서 그 폰을 골라 [승인]을 누르고, 폰과 확인 코드가 같은지 봅니다 (폰마다 한 번).",
        };
        _state = new Label { AutoSize = false, Location = new Point(12, 140), Size = new Size(596, 22), Text = "확인하는 중…" };
        _state.Font = new Font(Font, FontStyle.Bold);
        _list = new ListView
        {
            Location = new Point(12, 166), Size = new Size(596, 176), View = View.Details, FullRowSelect = true, MultiSelect = false,
            HideSelection = false, HeaderStyle = ColumnHeaderStyle.Nonclickable,
        };
        foreach (var name in new[] { "폰", "확인 코드", "상태" }) _list.Columns.Add(name);
        _list.SelectedIndexChanged += (_, _) => UpdateButtons();
        _power = new Button { Location = new Point(12, 356), Size = new Size(120, 30), Enabled = false, Text = "켜기…" };
        _power.Click += async (_, _) => await PowerAsync();
        _approve = new Button { Location = new Point(300, 356), Size = new Size(100, 30), Enabled = false, Text = "승인…" };
        _approve.Click += async (_, _) => await ApproveAsync();
        _remove = new Button { Location = new Point(406, 356), Size = new Size(100, 30), Enabled = false, Text = "등록 해제" };
        _remove.Click += async (_, _) => await RemoveAsync();
        var close = new Button { Location = new Point(512, 356), Size = new Size(96, 30), Text = "닫기" };
        close.Click += (_, _) => Close();
        Controls.AddRange(new Control[] { help, _state, _list, _power, _approve, _remove, close });
        CancelButton = close;

        _timer = new System.Windows.Forms.Timer { Interval = 3000 };
        _timer.Tick += async (_, _) => await ReloadAsync();
        Shown += async (_, _) =>
        {
            SizeColumns();
            _timer.Start();
            await ReloadAsync();
        };
        DpiChanged += (_, _) => BeginInvoke(SizeColumns);
        FormClosed += (_, _) => _timer.Dispose();
    }

    private void SizeColumns()
    {
        int[] widths = { 250, 190, 130 };
        for (int i = 0; i < widths.Length; i++) _list.Columns[i].Width = LogicalToDeviceUnits(widths[i]);
    }

    public async Task ReloadAsync()
    {
        if (_loading || _busy) return;
        _loading = true;
        try
        {
            var s = await AdminStatus.ReadAsync(_home, _port);
            if (IsDisposed) return;
            _status = s;
            Render(s == null ? "서버가 관리자 터미널을 지원하지 않습니다. 업데이트하세요." : null);
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            if (IsDisposed) return;
            _status = null;
            Render("서버에 연결하지 못했습니다. 서버가 실행 중인지 확인하세요.");
        }
        finally { _loading = false; }
    }

    private void Render(string? problem)
    {
        _state.Text = problem ?? _status!.State switch
        {
            AdminClient.Ready => "켜짐",
            AdminClient.NeedsUpdate => "업데이트 필요: [업데이트]를 눌러 한 번 승인하세요. 등록한 폰은 그대로입니다.",
            _ => "꺼짐",
        };
        _power.Text = _status?.State switch { AdminClient.Ready => "끄기…", AdminClient.NeedsUpdate => "업데이트…", _ => "켜기…" };
        var phones = _status?.Phones ?? new();
        var rows = _list.Items.Cast<ListViewItem>().Select(i => (AdminPhone)i.Tag!);
        if (!rows.SequenceEqual(phones))
        {
            var selected = Selected()?.Id;
            _list.Items.Clear();
            foreach (var p in phones)
                _list.Items.Add(new ListViewItem(new[] { p.Name, p.Code, p.Pending ? "승인 대기" : "승인됨" }) { Tag = p, Selected = p.Id == selected || (selected == null && p.Pending) });
        }
        UpdateButtons();
    }

    private AdminPhone? Selected() => _list.SelectedItems.Count > 0 ? (AdminPhone)_list.SelectedItems[0].Tag! : null;

    private void UpdateButtons()
    {
        _power.Enabled = !_busy && _status != null;
        _approve.Enabled = !_busy && _status?.State == AdminClient.Ready && Selected() is { Pending: true };
        _remove.Enabled = !_busy && Selected() != null;
    }

    private async Task PowerAsync()
    {
        if (_status?.State == AdminClient.Ready)
        {
            if (MessageBox.Show(this, "관리자 터미널을 끌까요?\n\n열린 관리자 세션이 바로 끝나고, 폰 등록과 설치한 구성요소가 모두 지워집니다.", Text,
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
            if (AdminSetup.UninstallArguments(_place) is { } off) await RunAsync("turn off", AdminSetup.Cmd, off, hidden: true);
            return;
        }
        if (MessageBox.Show(this,
                "이 PC에서 관리자 터미널을 켤까요?\n\n" +
                "승인한 폰으로 이 PC의 모든 것을 바꿀 수 있게 됩니다. 폰은 열 때마다 지문이나 화면 잠금을 확인합니다.\n\n" +
                "남는 위험: 이 PC에서 내 계정으로 실행되는 나쁜 프로그램은, 내가 폰으로 관리자 터미널을 쓰는 동안 화면을 엿보거나 열기 요청을 가로챌 수 있습니다. 쓰지 않을 때는 꺼 두세요.\n\n" +
                "다음에 나오는 Windows 확인 창에는 'Windows 명령 처리기'라고 나옵니다. 구성요소를 Program Files로 복사하고 작업을 등록합니다.",
                Text, MessageBoxButtons.OKCancel, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) != DialogResult.OK) return;
        await InstallAsync();
    }

    private async Task InstallAsync()
    {
        var source = Path.Combine(AppContext.BaseDirectory, AdminPlace.ExeName);
        var want = typeof(AdminForm).Assembly.GetCustomAttributes<AssemblyMetadataAttribute>().FirstOrDefault(a => a.Key == "AdminBrokerSha256")?.Value;
        FileStream hold;
        try { hold = new FileStream(source, FileMode.Open, FileAccess.Read, FileShare.Read); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Tell($"{AdminPlace.ExeName}을 읽지 못했습니다: {ex.Message}", MessageBoxIcon.Error);
            return;
        }
        // Held open (nobody can write, rename or replace it) from the check until the copy is made.
        using (hold)
        {
            if (string.IsNullOrEmpty(want) || !string.Equals(Convert.ToHexString(SHA256.HashData(hold)), want, StringComparison.OrdinalIgnoreCase))
            {
                TrayLog.Write(_home, $"admin terminal: {source} is not the file this version was released with");
                Tell("설치 파일이 이 버전의 것이 아니라서 켜지 않았습니다. PocketShell을 다시 설치하세요.", MessageBoxIcon.Error);
                return;
            }
            var args = AdminSetup.InstallArguments(_place, source, _cliPath, want);
            if (args == null)
            {
                Tell("설치 폴더 이름에 쓸 수 없는 글자(%)가 있어 켤 수 없습니다.", MessageBoxIcon.Error);
                return;
            }
            await RunAsync("turn on", AdminSetup.Cmd, args, hidden: true);
        }
    }

    private async Task ApproveAsync()
    {
        if (Selected() is not { Pending: true } p) return;
        int? code = await RunAsync($"approve {p.Id}", _place.Exe, AdminSetup.ApproveArguments(p.Id, p.Key, p.Name), hidden: false);
        if (code is AdminSetup.Ok or AdminSetup.Declined) await PostAsync("api/admin/dismiss", p.Id);
        await ReloadAsync();
    }

    private async Task RemoveAsync()
    {
        if (Selected() is not { } p) return;
        if (!p.Pending && MessageBox.Show(this, $"{p.Name}\n\n이 폰의 관리자 터미널 등록을 해제할까요? 이 폰이 연 관리자 세션도 바로 끝납니다.", Text,
                MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
        await PostAsync(p.Pending ? "api/admin/dismiss" : "api/admin/revoke", p.Id);
        await ReloadAsync();
    }

    private async Task PostAsync(string path, string id)
    {
        try
        {
            var (status, body) = await LocalApi.SendAsync(_home, _port, HttpMethod.Post, path, JsonSerializer.Serialize(new { id }), TimeSpan.FromSeconds(40));
            if (status is not (200 or 204) && !IsDisposed) Tell(LocalApi.Str(body, "error"), MessageBoxIcon.Error);
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            if (!IsDisposed) Tell("서버에 연결하지 못했습니다: " + ex.Message, MessageBoxIcon.Error);
        }
    }

    /// <summary>Runs <paramref name="exe"/> through UAC and tells when it failed. Null when the prompt was declined.</summary>
    private async Task<int?> RunAsync(string what, string exe, string args, bool hidden)
    {
        _busy = true;
        UpdateButtons();
        try
        {
            using var p = Process.Start(new ProcessStartInfo(exe, args)
            {
                UseShellExecute = true, Verb = "runas", WorkingDirectory = Environment.SystemDirectory,
                WindowStyle = hidden ? ProcessWindowStyle.Hidden : ProcessWindowStyle.Normal,
            });
            if (p == null) return null;
            await p.WaitForExitAsync();
            TrayLog.Write(_home, $"admin terminal: {what}: exit {p.ExitCode}");
            if (p.ExitCode is not (AdminSetup.Ok or AdminSetup.Declined) && !IsDisposed) Tell(AdminSetup.Korean(p.ExitCode), MessageBoxIcon.Error);
            return p.ExitCode;
        }
        catch (Win32Exception ex)
        {
            TrayLog.Write(_home, $"admin terminal: {what}: {ex.Message}");
            if (ex.NativeErrorCode != 1223 /* ERROR_CANCELLED: 아니요 */ && !IsDisposed) Tell("실행하지 못했습니다: " + ex.Message, MessageBoxIcon.Error);
            return null;
        }
        finally
        {
            _busy = false;
            if (!IsDisposed) await ReloadAsync();
        }
    }

    private void Tell(string text, MessageBoxIcon icon) => MessageBox.Show(this, text, Text, MessageBoxButtons.OK, icon);
}
