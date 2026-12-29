using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;

namespace Pkshell.Server;

/// <summary>Small JPEGs of a chat's pictures, so the phone does not load whole photos to list them (DESIGN §16).</summary>
internal static class ChatThumbs
{
    private const int MaxSide = 640;
    private const long MaxFileBytes = 50L << 20;
    private const int ExifOrientation = 0x0112;

    /// <summary>null when the file is no picture GDI+ reads (webp, svg), is damaged or too large.</summary>
    public static byte[]? Jpeg(string path)
    {
        try
        {
            if (new FileInfo(path).Length > MaxFileBytes) return null;
            using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            using var image = Image.FromStream(stream, useEmbeddedColorManagement: false, validateImageData: false);
            var scale = Math.Min(1.0, (double)MaxSide / Math.Max(image.Width, image.Height));
            using var small = new Bitmap(Math.Max(1, (int)(image.Width * scale)), Math.Max(1, (int)(image.Height * scale)), PixelFormat.Format24bppRgb);
            using (var g = Graphics.FromImage(small))
            {
                g.Clear(Color.White);
                g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                g.DrawImage(image, new Rectangle(Point.Empty, small.Size));
            }
            if (image.PropertyIdList.Contains(ExifOrientation) && image.GetPropertyItem(ExifOrientation)?.Value is { Length: > 0 } o)
            {
                small.RotateFlip(o[0] switch
                {
                    2 => RotateFlipType.RotateNoneFlipX, 3 => RotateFlipType.Rotate180FlipNone, 4 => RotateFlipType.RotateNoneFlipY,
                    5 => RotateFlipType.Rotate90FlipX, 6 => RotateFlipType.Rotate90FlipNone, 7 => RotateFlipType.Rotate270FlipX,
                    8 => RotateFlipType.Rotate270FlipNone, _ => RotateFlipType.RotateNoneFlipNone,
                });
            }
            using var buffer = new MemoryStream();
            small.Save(buffer, ImageFormat.Jpeg);
            return buffer.ToArray();
        }
        // GDI+ reports an unreadable picture as ArgumentException, OutOfMemoryException or ExternalException.
        catch (Exception ex) when (ex is ArgumentException or OutOfMemoryException or System.Runtime.InteropServices.ExternalException or IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }
}
