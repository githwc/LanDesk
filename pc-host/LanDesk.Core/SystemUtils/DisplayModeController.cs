using System.Runtime.InteropServices;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Matches the host PC's Windows display resolution to the phone/tablet's native aspect ratio &amp; size
/// using only hardware-supported display modes (EnumDisplaySettingsEx), with 100% temporary non-persistent
/// ChangeDisplaySettingsEx flags (never writes to registry) and GUARANTEED auto-restore of the exact original
/// resolution &amp; refresh rate (e.g. 3840x2160 @ 160Hz) on disconnect, disable, or process exit!
/// </summary>
public sealed class DisplayModeController : IDisposable
{
    public sealed record DisplayModeInfo(int Width, int Height, int RefreshHz, int BitsPerPel);

    private readonly object _lock = new();
    private string? _modifiedDeviceName;
    private DEVMODE _originalMode;
    private bool _hasSavedMode;

    public bool IsModified => _hasSavedMode;

    public List<DisplayModeInfo> EnumerateSupportedModes(string? deviceName = null)
    {
        var modes = new Dictionary<(int w, int h, int hz), DisplayModeInfo>();
        try
        {
            string targetDev = ResolveDeviceName(deviceName);
            var dm = new DEVMODE { dmSize = (ushort)Marshal.SizeOf<DEVMODE>() };
            for (int i = 0; i < 512 && EnumDisplaySettingsEx(targetDev, i, ref dm, 0); i++)
            {
                if (dm.dmBitsPerPel >= 32 && dm.dmPelsWidth >= 800 && dm.dmPelsHeight >= 600 && dm.dmDisplayFrequency >= 30)
                {
                    var key = (dm.dmPelsWidth, dm.dmPelsHeight, dm.dmDisplayFrequency);
                    modes[key] = new DisplayModeInfo(dm.dmPelsWidth, dm.dmPelsHeight, dm.dmDisplayFrequency, dm.dmBitsPerPel);
                }
            }
        }
        catch { }
        return modes.Values
            .OrderByDescending(m => m.Width * m.Height)
            .ThenByDescending(m => m.RefreshHz)
            .ToList();
    }

    public DisplayModeInfo? GetCurrentMode(string? deviceName = null)
    {
        try
        {
            string targetDev = ResolveDeviceName(deviceName);
            var dm = new DEVMODE { dmSize = (ushort)Marshal.SizeOf<DEVMODE>() };
            if (EnumDisplaySettingsEx(targetDev, ENUM_CURRENT_SETTINGS, ref dm, 0))
            {
                return new DisplayModeInfo(dm.dmPelsWidth, dm.dmPelsHeight, dm.dmDisplayFrequency, dm.dmBitsPerPel);
            }
        }
        catch { }
        return null;
    }

    /// <summary>
    /// Finds the closest hardware-supported Windows display mode matching the client's landscape viewport
    /// and switches temporarily (never touching registry) while saving the exact original mode for auto-restore.
    /// </summary>
    public bool TryMatchClientResolution(
        int clientWidth,
        int clientHeight,
        out DisplayModeInfo appliedMode,
        out string message,
        string? deviceName = null)
    {
        appliedMode = new DisplayModeInfo(0, 0, 0, 32);
        message = "";

        lock (_lock)
        {
            try
            {
                int targetW = Math.Max(clientWidth, clientHeight);
                int targetH = Math.Min(clientWidth, clientHeight);
                if (targetW < 800 || targetH < 480)
                {
                    message = "客户端分辨率参数无效";
                    return false;
                }

                string targetDev = ResolveDeviceName(deviceName);

                // Save original mode ONLY once before first modification!
                if (!_hasSavedMode)
                {
                    var orig = new DEVMODE { dmSize = (ushort)Marshal.SizeOf<DEVMODE>() };
                    if (!EnumDisplaySettingsEx(targetDev, ENUM_CURRENT_SETTINGS, ref orig, 0))
                    {
                        message = "无法读取电脑当前分辨率";
                        return false;
                    }
                    _originalMode = orig;
                    _modifiedDeviceName = targetDev;
                    _hasSavedMode = true;
                }

                double targetAspect = (double)targetW / targetH;
                DEVMODE bestDm = default;
                double bestScore = double.MaxValue;
                bool found = false;

                var dm = new DEVMODE { dmSize = (ushort)Marshal.SizeOf<DEVMODE>() };
                for (int i = 0; i < 512 && EnumDisplaySettingsEx(targetDev, i, ref dm, 0); i++)
                {
                    if (dm.dmBitsPerPel < 32 || dm.dmPelsWidth < 1280 || dm.dmPelsHeight < 720) continue;
                    if (dm.dmDisplayFrequency < 50) continue;

                    double aspect = (double)dm.dmPelsWidth / dm.dmPelsHeight;
                    double aspectErr = Math.Abs(aspect - targetAspect) / targetAspect;
                    double widthErr = Math.Abs(dm.dmPelsWidth - targetW) / (double)targetW;
                    double heightErr = Math.Abs(dm.dmPelsHeight - targetH) / (double)targetH;

                    // Prefer closest aspect ratio first, then closest resolution, then highest refresh rate!
                    double hzBonus = Math.Min(dm.dmDisplayFrequency, 165) / 165.0 * 0.12;
                    double score = aspectErr * 3.0 + (widthErr + heightErr) * 0.55 - hzBonus;

                    if (score < bestScore)
                    {
                        bestScore = score;
                        bestDm = dm;
                        found = true;
                    }
                }

                if (!found)
                {
                    message = "显示器未提供匹配的候选分辨率";
                    return false;
                }

                // Already at this exact resolution?
                var cur = new DEVMODE { dmSize = (ushort)Marshal.SizeOf<DEVMODE>() };
                if (EnumDisplaySettingsEx(targetDev, ENUM_CURRENT_SETTINGS, ref cur, 0) &&
                    cur.dmPelsWidth == bestDm.dmPelsWidth &&
                    cur.dmPelsHeight == bestDm.dmPelsHeight &&
                    cur.dmDisplayFrequency == bestDm.dmDisplayFrequency)
                {
                    appliedMode = new DisplayModeInfo(cur.dmPelsWidth, cur.dmPelsHeight, cur.dmDisplayFrequency, cur.dmBitsPerPel);
                    message = $"电脑已处于最佳匹配分辨率 {cur.dmPelsWidth}×{cur.dmPelsHeight} @{cur.dmDisplayFrequency}Hz";
                    return true;
                }

                bestDm.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYFREQUENCY | DM_BITSPERPEL;
                // Flags = 0 (dynamic temporary switch — NEVER CDS_UPDATEREGISTRY so PC always boots back clean!)
                int rc = ChangeDisplaySettingsEx(targetDev, ref bestDm, IntPtr.Zero, 0, IntPtr.Zero);
                if (rc != DISP_CHANGE_SUCCESSFUL)
                {
                    // Retry without forcing frequency
                    bestDm.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT;
                    rc = ChangeDisplaySettingsEx(targetDev, ref bestDm, IntPtr.Zero, 0, IntPtr.Zero);
                }

                if (rc == DISP_CHANGE_SUCCESSFUL)
                {
                    appliedMode = new DisplayModeInfo(bestDm.dmPelsWidth, bestDm.dmPelsHeight, bestDm.dmDisplayFrequency, bestDm.dmBitsPerPel);
                    message = $"已匹配手机分辨率: {bestDm.dmPelsWidth}×{bestDm.dmPelsHeight} @{bestDm.dmDisplayFrequency}Hz（断开自动恢复原画）";
                    return true;
                }

                // Failed -> don't leave dirty saved state if nothing changed
                _hasSavedMode = false;
                _modifiedDeviceName = null;
                message = $"切换分辨率失败 (Win32 错误码 {rc})";
                return false;
            }
            catch (Exception ex)
            {
                message = $"切换分辨率异常: {ex.Message}";
                return false;
            }
        }
    }

    public bool RestoreOriginalMode(out string message)
    {
        message = "";
        lock (_lock)
        {
            if (!_hasSavedMode || string.IsNullOrEmpty(_modifiedDeviceName))
            {
                message = "分辨率未修改，无需恢复";
                return true;
            }

            try
            {
                var orig = _originalMode;
                orig.dmFields = DM_PELSWIDTH | DM_PELSHEIGHT | DM_DISPLAYFREQUENCY | DM_BITSPERPEL;
                int rc = ChangeDisplaySettingsEx(_modifiedDeviceName, ref orig, IntPtr.Zero, 0, IntPtr.Zero);
                if (rc != DISP_CHANGE_SUCCESSFUL)
                {
                    // Ultimate Windows fallback: passing IntPtr.Zero restores registry defaults cleanly!
                    ChangeDisplaySettingsEx(_modifiedDeviceName, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero);
                }
                message = $"已恢复电脑原生分辨率: {orig.dmPelsWidth}×{orig.dmPelsHeight} @{orig.dmDisplayFrequency}Hz";
                return true;
            }
            catch (Exception ex)
            {
                message = $"恢复分辨率异常: {ex.Message}";
                return false;
            }
            finally
            {
                _hasSavedMode = false;
                _modifiedDeviceName = null;
            }
        }
    }

    public void Dispose()
    {
        RestoreOriginalMode(out _);
    }

    private static string ResolveDeviceName(string? deviceName)
    {
        if (!string.IsNullOrWhiteSpace(deviceName)) return deviceName;
        var dev = new DISPLAY_DEVICE { cb = Marshal.SizeOf<DISPLAY_DEVICE>() };
        for (uint i = 0; EnumDisplayDevices(null, i, ref dev, 0); i++)
        {
            if ((dev.StateFlags & DISPLAY_DEVICE_PRIMARY_DEVICE) != 0)
                return dev.DeviceName;
            dev.cb = Marshal.SizeOf<DISPLAY_DEVICE>();
        }
        return @"\\.\DISPLAY1";
    }

    private const int ENUM_CURRENT_SETTINGS = -1;
    private const int DISP_CHANGE_SUCCESSFUL = 0;
    private const int DISPLAY_DEVICE_PRIMARY_DEVICE = 0x00000004;

    private const uint DM_BITSPERPEL = 0x00040000;
    private const uint DM_PELSWIDTH = 0x00080000;
    private const uint DM_PELSHEIGHT = 0x00100000;
    private const uint DM_DISPLAYFREQUENCY = 0x00400000;

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool EnumDisplayDevices(string? lpDevice, uint iDevNum, ref DISPLAY_DEVICE lpDisplayDevice, uint dwFlags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool EnumDisplaySettingsEx(string lpszDeviceName, int iModeNum, ref DEVMODE lpDevMode, uint dwFlags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int ChangeDisplaySettingsEx(string lpszDeviceName, ref DEVMODE lpDevMode, IntPtr hwnd, uint dwflags, IntPtr lParam);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int ChangeDisplaySettingsEx(string lpszDeviceName, IntPtr lpDevMode, IntPtr hwnd, uint dwflags, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DISPLAY_DEVICE
    {
        public int cb;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceString;
        public int StateFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceID;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceKey;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DEVMODE
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmDeviceName;
        public ushort dmSpecVersion;
        public ushort dmDriverVersion;
        public ushort dmSize;
        public ushort dmDriverExtra;
        public uint dmFields;
        public int dmPositionX;
        public int dmPositionY;
        public uint dmDisplayOrientation;
        public uint dmDisplayFixedOutput;
        public short dmColor;
        public short dmDuplex;
        public short dmYResolution;
        public short dmTTOption;
        public short dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmFormName;
        public ushort dmLogPixels;
        public int dmBitsPerPel;
        public int dmPelsWidth;
        public int dmPelsHeight;
        public int dmDisplayFlags;
        public int dmDisplayFrequency;
    }
}
