using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using Pkshell.Core.Util;

namespace PocketShell.Tray;

/// <summary>
/// "의견 보내기": kind (버그 수정 · 개선 · 의견 · 문의) + text + up to <see cref="Feedback.MaxImages"/> pictures, saved by
/// <see cref="Feedback.Save"/> straight from the tray, so it works while the server is stopped too.
/// </summary>
internal sealed class FeedbackForm : Form
{
    private static readonly Color Bg = Color.FromArgb(14, 20, 38);
    private static readonly Color Panel = Color.FromArgb(24, 33, 60);
    private static readonly Color Muted = Color.FromArgb(150, 160, 185);

    private readonly string _home;
    private readonly string _version;
    private readonly List<(RadioButton Button, string Id)> _kinds = new();
    private readonly TextBox _text;
    private readonly Label _status;
    private readonly FlowLayoutPanel _thumbs;
    private readonly Label _photoLabel;
    /// <summary>Picked pictures as JPEG (longest side 1920 px) with their previews.</summary>
    private readonly List<(byte[] Jpeg, Image Thumb)> _images = new();
    private const int ImageSide = 1920;

    public FeedbackForm(string home, string version)
    {
        _home = home;
        _version = version;
        Text = $"{Brand.Name} — 의견 보내기";
        using (var s = typeof(FeedbackForm).Assembly.GetManifestResourceStream("app.ico"))
            if (s != null) Icon = new Icon(s);
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        MinimizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        AutoScaleMode = AutoScaleMode.Dpi;
        BackColor = Bg;
        ForeColor = Color.White;
        Font = new Font("Segoe UI", 10f);
        ClientSize = new Size(480, 560);

        var title = new Label { Text = "버그 · 개선 · 의견 · 문의", Font = new Font("Segoe UI Semibold", 14f), AutoSize = true, Location = new Point(24, 20) };
        var shared = Feedback.SharedDir();
        var help = new Label
        {
            Text = shared != null ? "보낸 내용은 공유 폴더에 저장됩니다." : "공유 폴더(OneDrive apppatch)가 없어 이 PC 데이터 폴더에 저장됩니다.",
            ForeColor = Muted, Location = new Point(24, 56), Size = new Size(432, 22),
        };
        var x = 24;
        foreach (var (id, label) in Feedback.Categories)
        {
            var rb = new RadioButton { Text = label, Location = new Point(x, 88), AutoSize = true, Checked = _kinds.Count == 0 };
            _kinds.Add((rb, id));
            Controls.Add(rb);
            x += 108;
        }
        _text = new TextBox
        {
            Multiline = true, ScrollBars = ScrollBars.Vertical, AcceptsReturn = true, MaxLength = Feedback.MaxMessageLength,
            Location = new Point(24, 124), Size = new Size(432, 200), BackColor = Panel, ForeColor = Color.White,
            BorderStyle = BorderStyle.FixedSingle, PlaceholderText = "무엇이 어떻게 됐는지, 바라는 점을 적어 주세요",
        };
        _photoLabel = new Label { ForeColor = Muted, Location = new Point(24, 336), Size = new Size(300, 24), TextAlign = ContentAlignment.MiddleLeft };
        var addPhoto = MakeButton("사진 추가", new Point(360, 332));
        addPhoto.Size = new Size(96, 30);
        addPhoto.Click += (_, _) => PickImages();
        _thumbs = new FlowLayoutPanel
        {
            Location = new Point(24, 366), Size = new Size(432, 124), AutoScroll = true, BackColor = Panel, Padding = new Padding(4),
        };
        _status = new Label { ForeColor = Muted, Location = new Point(24, 500), Size = new Size(220, 40), TextAlign = ContentAlignment.MiddleLeft };
        var send = MakeButton("보내기", new Point(256, 502));
        send.Click += (_, _) => Send();
        var close = MakeButton("닫기", new Point(360, 502));
        close.Click += (_, _) => Close();
        Controls.AddRange(new Control[] { title, help, _text, _photoLabel, addPhoto, _thumbs, _status, send, close });
        FormClosed += (_, _) => { foreach (var (_, t) in _images) t.Dispose(); };
        RefreshThumbs();
        AcceptButton = null;
        CancelButton = close;
    }

    private static Button MakeButton(string text, Point at) => new()
    {
        Text = text, Location = at, Size = new Size(96, 34), FlatStyle = FlatStyle.Flat,
        BackColor = Color.FromArgb(36, 48, 84), ForeColor = Color.White,
        FlatAppearance = { BorderColor = Color.FromArgb(70, 84, 124) },
    };

    private void PickImages()
    {
        using var dlg = new OpenFileDialog
        {
            Title = "첨부할 사진", Multiselect = true,
            Filter = "사진|*.jpg;*.jpeg;*.png;*.gif;*.bmp;*.webp|모든 파일|*.*",
        };
        if (dlg.ShowDialog(this) != DialogResult.OK) return;
        var room = Feedback.MaxImages - _images.Count;
        var bad = new List<string>();
        foreach (var file in dlg.FileNames.Take(room))
        {
            try { _images.Add(Shrink(file)); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or OutOfMemoryException or ExternalException)
            {
                bad.Add(Path.GetFileName(file));
            }
        }
        _status.ForeColor = Color.FromArgb(240, 150, 150);
        _status.Text = dlg.FileNames.Length > room ? $"사진은 {Feedback.MaxImages}장까지입니다"
            : bad.Count > 0 ? "읽지 못함: " + string.Join(", ", bad) : "";
        RefreshThumbs();
    }

    /// <summary>The picture as JPEG 85 with its longest side at most <see cref="ImageSide"/>, plus a 96 px preview.</summary>
    private static (byte[] Jpeg, Image Thumb) Shrink(string file)
    {
        using var src = Image.FromFile(file);
        var k = Math.Min(1.0, (double)ImageSide / Math.Max(src.Width, src.Height));
        using var bmp = Draw(src, Math.Max(1, (int)Math.Round(src.Width * k)), Math.Max(1, (int)Math.Round(src.Height * k)));
        using var ms = new MemoryStream();
        var codec = ImageCodecInfo.GetImageEncoders().First(c => c.FormatID == ImageFormat.Jpeg.Guid);
        using var ep = new EncoderParameters(1);
        ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 85L);
        bmp.Save(ms, codec, ep);
        var t = Math.Min(1.0, 96.0 / Math.Max(bmp.Width, bmp.Height));
        return (ms.ToArray(), Draw(bmp, Math.Max(1, (int)(bmp.Width * t)), Math.Max(1, (int)(bmp.Height * t))));
    }

    private static Bitmap Draw(Image src, int w, int h)
    {
        var bmp = new Bitmap(w, h);
        using var g = Graphics.FromImage(bmp);
        g.Clear(Color.White); // transparent areas
        g.InterpolationMode = InterpolationMode.HighQualityBicubic;
        g.DrawImage(src, 0, 0, w, h);
        return bmp;
    }

    private void RefreshThumbs()
    {
        _thumbs.SuspendLayout();
        foreach (Control c in _thumbs.Controls.Cast<Control>().ToList()) c.Dispose();
        _thumbs.Controls.Clear();
        for (var i = 0; i < _images.Count; i++)
        {
            var index = i;
            var box = new PictureBox
            {
                Image = _images[i].Thumb, SizeMode = PictureBoxSizeMode.Zoom, Size = new Size(96, 96), Margin = new Padding(4),
                Cursor = Cursors.Hand, BackColor = Bg,
            };
            new ToolTip().SetToolTip(box, "눌러서 빼기");
            box.Click += (_, _) =>
            {
                _images[index].Thumb.Dispose();
                _images.RemoveAt(index);
                RefreshThumbs();
            };
            _thumbs.Controls.Add(box);
        }
        _thumbs.ResumeLayout();
        _photoLabel.Text = $"사진 {_images.Count}/{Feedback.MaxImages}  (눌러서 빼기)";
    }

    private void Send()
    {
        var req = new FeedbackRequest
        {
            Category = _kinds.FirstOrDefault(k => k.Button.Checked).Id,
            Message = _text.Text,
            Source = "pc",
            AppVersion = _version,
            Images = _images.Select(i => Convert.ToBase64String(i.Jpeg)).ToList(),
        };
        var invalid = Feedback.Validate(req);
        if (invalid != null)
        {
            _status.ForeColor = Color.FromArgb(240, 150, 150);
            _status.Text = invalid;
            return;
        }
        try
        {
            var (_, shared) = Feedback.Save(_home, req, _version);
            MessageBox.Show(this, shared ? "보냈습니다. 고맙습니다." : "이 PC 데이터 폴더의 feedback에 저장했습니다.", Text,
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            Close();
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _status.ForeColor = Color.FromArgb(240, 150, 150);
            _status.Text = "저장 실패: " + ex.Message;
        }
    }
}
