using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Capture;

/// <summary>
/// Captures the real Windows PC desktop wallpaper (supporting custom PNG/JPG/BMP wallpapers,
/// Windows TranscodedWallpaper, and optional live desktop fallback) and encodes a crisp HD
/// DPI-matched JPEG (default 1600x900 @ q92) cached in memory per resolution for razor-sharp
/// phone Home/Detail previews and PC Hero banners!
/// </summary>
public static class WallpaperCapturer
{
    private static readonly object _lock = new();
    private static readonly Dictionary<(int w, int h), byte[]> _cachedBySize = new();
    private static string _cachedSourcePath = "";
    private static DateTime _cachedSourceWriteUtc = DateTime.MinValue;
    private static DateTime _lastCheckUtc = DateTime.MinValue;

    public static byte[]? GetWallpaperThumbnailJpeg(int targetWidth = 1600, int targetHeight = 900, long quality = 92L)
    {
        lock (_lock)
        {
            var key = (targetWidth, targetHeight);
            bool recentlyChecked = (DateTime.UtcNow - _lastCheckUtc).TotalSeconds < 25;
            if (recentlyChecked && _cachedBySize.TryGetValue(key, out var quickHit))
                return quickHit;

            _lastCheckUtc = DateTime.UtcNow;

            string? path = ResolveWallpaperPath();
            if (string.IsNullOrEmpty(path) || !File.Exists(path))
                return _cachedBySize.TryGetValue(key, out var prev) ? prev : null;

            DateTime writeUtc;
            try { writeUtc = File.GetLastWriteTimeUtc(path); }
            catch { writeUtc = DateTime.UtcNow; }

            if (path != _cachedSourcePath || writeUtc != _cachedSourceWriteUtc)
            {
                _cachedBySize.Clear();
                _cachedSourcePath = path;
                _cachedSourceWriteUtc = writeUtc;
            }
            else if (_cachedBySize.TryGetValue(key, out var cached))
            {
                return cached;
            }

            try
            {
                // Load via FileStream with ReadWrite sharing so locked TranscodedWallpaper files never fail
                using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
                using var srcImg = Image.FromStream(fs, useEmbeddedColorManagement: false, validateImageData: false);
                // Never upscale beyond source resolution if source is smaller than target
                int outW = Math.Min(targetWidth, Math.Max(320, srcImg.Width));
                int outH = Math.Min(targetHeight, Math.Max(180, srcImg.Height));
                var jpeg = RenderCoverThumbnailJpeg(srcImg, outW, outH, quality: quality);
                if (jpeg != null && jpeg.Length > 200)
                {
                    _cachedBySize[key] = jpeg;
                    return jpeg;
                }
            }
            catch { }

            return _cachedBySize.TryGetValue(key, out var fallback) ? fallback : null;
        }
    }

    public static string? ResolveWallpaperPath()
    {
        // 1. Active user's HKCU\Control Panel\Desktop\WallPaper (works even under LocalSystem Service!)
        try
        {
            using var key = DesktopSwitchHelper.OpenActiveUserSubKey(@"Control Panel\Desktop");
            if (key?.GetValue("WallPaper") is string regWp)
            {
                string p = Environment.ExpandEnvironmentVariables(regWp.Trim('\0', ' '));
                if (!string.IsNullOrEmpty(p) && File.Exists(p))
                    return p;
            }
        }
        catch { }

        // 2. Standard Win32 SystemParametersInfoW (interactive user session)
        try
        {
            var sb = new StringBuilder(1024);
            if (SystemParametersInfoW(SPI_GETDESKWALLPAPER, (uint)sb.Capacity, sb, 0))
            {
                string p = sb.ToString().Trim('\0', ' ');
                if (!string.IsNullOrEmpty(p) && File.Exists(p))
                    return p;
            }
        }
        catch { }

        // 3. Active user's TranscodedWallpaper fallback (works for Spotlight / Slideshow / deleted source file)
        try
        {
            string? profDir = DesktopSwitchHelper.GetActiveUserProfileDirectory();
            if (!string.IsNullOrEmpty(profDir))
            {
                string userTranscoded = Path.Combine(profDir, "AppData", "Roaming", "Microsoft", "Windows", "Themes", "TranscodedWallpaper");
                if (File.Exists(userTranscoded))
                    return userTranscoded;
            }

            string transcoded = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "Microsoft", "Windows", "Themes", "TranscodedWallpaper");
            if (File.Exists(transcoded))
                return transcoded;
        }
        catch { }

        return null;
    }

    private static byte[]? RenderCoverThumbnailJpeg(Image src, int dstW, int dstH, long quality)
    {
        if (src.Width <= 0 || src.Height <= 0) return null;

        // Center-crop aspect-fill ("cover") so ultrawide/4K/portrait wallpapers look crisp with zero black bars
        double srcRatio = (double)src.Width / src.Height;
        double dstRatio = (double)dstW / dstH;
        RectangleF srcRect;
        if (srcRatio > dstRatio)
        {
            float cropW = (float)(src.Height * dstRatio);
            srcRect = new RectangleF((src.Width - cropW) / 2f, 0f, cropW, src.Height);
        }
        else
        {
            float cropH = (float)(src.Width / dstRatio);
            srcRect = new RectangleF(0f, (src.Height - cropH) / 2f, src.Width, cropH);
        }

        using var dst = new Bitmap(dstW, dstH, PixelFormat.Format24bppRgb);
        using (var g = Graphics.FromImage(dst))
        {
            g.CompositingQuality = CompositingQuality.HighQuality;
            g.InterpolationMode = InterpolationMode.HighQualityBicubic;
            g.SmoothingMode = SmoothingMode.HighQuality;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            g.DrawImage(src, new RectangleF(0, 0, dstW, dstH), srcRect, GraphicsUnit.Pixel);
        }

        var jpegCodec = ImageCodecInfo.GetImageEncoders().FirstOrDefault(c => c.FormatID == ImageFormat.Jpeg.Guid);
        using var ms = new MemoryStream(24 * 1024);
        if (jpegCodec != null)
        {
            using var ep = new EncoderParameters(1);
            ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, quality);
            dst.Save(ms, jpegCodec, ep);
        }
        else
        {
            dst.Save(ms, ImageFormat.Jpeg);
        }
        return ms.ToArray();
    }

    private const uint SPI_GETDESKWALLPAPER = 0x0073;

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool SystemParametersInfoW(uint uiAction, uint uiParam, StringBuilder pvParam, uint fWinIni);
}
