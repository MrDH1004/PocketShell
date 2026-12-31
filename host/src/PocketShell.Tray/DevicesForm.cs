using Pkshell.Core.Auth;
using Pkshell.Core.Util;

namespace PocketShell.Tray;

/// <summary>
/// "연결된 기기": who is paired with this PC, connected now or last seen when, and 연결 해제 (DELETE /api/devices/{id},
/// which only this PC may call). Reads the list again every few seconds while open.
/// </summary>
internal sealed class DevicesForm : Form
{
    private static readonly int[] ColumnWidths = { 250, 130, 140, 150 };

    private readonly string _home;
    private readonly int _port;
    private readonly ListView _list;
    private readonly CheckBox _showRevoked;
    private readonly Button _revoke;
    private readonly Label _note;
    private readonly System.Windows.Forms.Timer _timer;
    private List<DeviceRow> _rows = new();
    private bool _loading;

    public DevicesForm(string home, int port)
    {
        _home = home;
        _port = port;
        Text = $"{Brand.Name} — 연결된 기기";
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(720, 400);
        Font = SystemFonts.MessageBoxFont ?? Control.DefaultFont;

        var help = new Label
        {
            AutoSize = false, Location = new Point(12, 10), Size = new Size(696, 40),
            Text = "이 PC에 연결(페어링)한 휴대폰과 브라우저입니다. 다시 연결한 기기는 이름이 같은 줄이 여러 개일 수 있습니다.\n" +
                   "안 쓰는 줄은 마지막 접속과 연결한 날을 보고 골라 연결 해제하세요.",
        };
        _list = new ListView
        {
            Location = new Point(12, 56), Size = new Size(696, 268), View = View.Details, FullRowSelect = true, MultiSelect = false,
            HideSelection = false, HeaderStyle = ColumnHeaderStyle.Nonclickable, ShowItemToolTips = true,
        };
        foreach (var name in new[] { "기기", "마지막 접속", "연결한 날", "구분" }) _list.Columns.Add(name);
        _list.SelectedIndexChanged += (_, _) => UpdateButtons();
        _note = new Label { AutoSize = false, Location = new Point(12, 330), Size = new Size(696, 22), ForeColor = SystemColors.GrayText };
        _showRevoked = new CheckBox { Location = new Point(12, 360), Size = new Size(330, 26), Text = "해제된 기기도 보기" };
        _showRevoked.CheckedChanged += (_, _) => Render();
        _revoke = new Button { Text = "연결 해제…", Location = new Point(502, 358), Size = new Size(104, 30), Enabled = false };
        _revoke.Click += async (_, _) => await RevokeSelectedAsync();
        var close = new Button { Text = "닫기", Location = new Point(612, 358), Size = new Size(96, 30) };
        close.Click += (_, _) => Close();
        Controls.AddRange(new Control[] { help, _list, _note, _showRevoked, _revoke, close });
        CancelButton = close;

        _timer = new System.Windows.Forms.Timer { Interval = 5000 };
        _timer.Tick += async (_, _) => await ReloadAsync();
        Shown += async (_, _) =>
        {
            SizeColumns();
            _note.Text = "불러오는 중…";
            _timer.Start();
            await ReloadAsync();
        };
        DpiChanged += (_, _) => BeginInvoke(SizeColumns);
        FormClosed += (_, _) => _timer.Dispose();
    }

    /// <summary>List columns do not follow AutoScaleMode.</summary>
    private void SizeColumns()
    {
        for (int i = 0; i < ColumnWidths.Length; i++) _list.Columns[i].Width = LogicalToDeviceUnits(ColumnWidths[i]);
    }

    private async Task ReloadAsync()
    {
        if (_loading) return;
        _loading = true;
        try
        {
            var (status, body) = await LocalApi.SendAsync(_home, _port, HttpMethod.Get, "api/devices");
            if (IsDisposed) return;
            if (status != 200) { Failed($"HTTP {status} {LocalApi.Str(body, "error")}"); return; }
            _rows = DeviceList.Order(DeviceList.Parse(body));
            Render();
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            if (!IsDisposed) Failed(ex.Message);
        }
        finally { _loading = false; }
    }

    private void Failed(string why)
    {
        _note.Text = "목록을 불러오지 못했습니다. 서버가 실행 중인지 확인하세요. " + why;
        _revoke.Enabled = false;
    }

    private void Render()
    {
        var now = DateTimeOffset.Now;
        var shown = _rows.Where(d => !d.Revoked || _showRevoked.Checked).ToList();
        var selected = Selected()?.Id;
        // The same rows in the same order: only their texts, so the selection and the scroll position stay.
        bool same = _list.Items.Cast<ListViewItem>().Select(i => ((DeviceRow)i.Tag!).Id).SequenceEqual(shown.Select(d => d.Id));
        _list.BeginUpdate();
        if (!same)
        {
            _list.Items.Clear();
            foreach (var d in shown) _list.Items.Add(new ListViewItem(new[] { "", "", "", "" }) { Tag = d, Selected = d.Id == selected });
        }
        for (int i = 0; i < shown.Count; i++)
        {
            var d = shown[i];
            var item = _list.Items[i];
            item.Tag = d;
            item.ForeColor = d.Revoked ? SystemColors.GrayText : SystemColors.WindowText;
            Set(item, 0, d.Name);
            Set(item, 1, (d.Connected ? "● " : "") + DeviceList.SeenText(d, now));
            Set(item, 2, Paired(d));
            Set(item, 3, d.Revoked ? "해제됨" : d.Guest ? $"세션 공유 손님 {(d.SessionTitle is { Length: > 0 } t ? $"({t})" : "")}" : "");
        }
        _list.EndUpdate();
        int active = _rows.Count(d => !d.Revoked), revoked = _rows.Count - active;
        _note.Text = active == 0 ? "연결된 기기가 없습니다. 트레이 메뉴의 휴대폰 연결 (PIN)으로 연결하세요."
            : $"기기 {active}개 · 지금 연결 {_rows.Count(d => d.Connected)}개" + (_rows.Any(d => !d.Revoked && !d.Connected && d.LastSeen == null)
                ? " · '기록 없음'은 v0.2.230부터 접속한 적이 없는 기기" : "");
        _showRevoked.Text = $"해제된 기기도 보기 ({revoked}개)";
        _showRevoked.Enabled = revoked > 0;
        UpdateButtons();
    }

    private static void Set(ListViewItem item, int column, string text)
    {
        if (item.SubItems[column].Text != text) item.SubItems[column].Text = text;
    }

    private static string Paired(DeviceRow d) => d.Created is { } c ? c.LocalDateTime.ToString("yyyy'/'M'/'d HH:mm", System.Globalization.CultureInfo.InvariantCulture) : "";

    private DeviceRow? Selected() => _list.SelectedItems.Count > 0 ? (DeviceRow)_list.SelectedItems[0].Tag! : null;

    private void UpdateButtons() => _revoke.Enabled = Selected() is { Revoked: false };

    private async Task RevokeSelectedAsync()
    {
        if (Selected() is not { Revoked: false } d) return;
        var ask = MessageBox.Show(this,
            $"{d.Name}\n연결한 날: {Paired(d)}\n마지막 접속: {DeviceList.SeenText(d, DateTimeOffset.Now)}\n\n이 기기의 연결을 해제할까요?\n" +
            (d.Connected ? "지금 연결되어 있으며 바로 끊깁니다. " : "") +
            (d.Guest ? "다시 들어오려면 새로 공유해야 합니다." : "다시 쓰려면 PIN으로 새로 연결해야 합니다."),
            $"{Brand.Name} — 연결 해제", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2);
        if (ask != DialogResult.Yes || IsDisposed) return;
        _revoke.Enabled = false;
        try
        {
            var (status, body) = await LocalApi.SendAsync(_home, _port, HttpMethod.Delete, "api/devices/" + Uri.EscapeDataString(d.Id));
            TrayLog.Write(_home, $"device {d.Id} ({d.Name}) revoked from the tray: HTTP {status}");
            if (status is not (204 or 404) && !IsDisposed) ShowError($"HTTP {status} {LocalApi.Str(body, "error")}");
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TaskCanceledException or UnauthorizedAccessException)
        {
            if (!IsDisposed) ShowError(ex.Message);
        }
        if (IsDisposed) return;
        UpdateButtons();
        await ReloadAsync();
    }

    private void ShowError(string why) =>
        MessageBox.Show(this, "연결을 해제하지 못했습니다: " + why, Brand.Name, MessageBoxButtons.OK, MessageBoxIcon.Error);
}
