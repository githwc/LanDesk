using System.IO;
using System.Runtime.InteropServices;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Truly hides the Windows system mouse cursor across DWM / DXGI Desktop Duplication — even when
/// custom animated .ani cursor themes or "Enable pointer shadow" cause Windows DWM to bake the cursor
/// directly into the desktop framebuffer!
/// Replaces all standard OCR_* system cursor slots with a 32x32 100%-transparent cursor and guarantees
/// instant restoration of the user's exact Windows cursor scheme via SPI_SETCURSORS on toggle-off,
/// disconnect, Dispose, ProcessExit, or crash recovery flag on next startup.
/// </summary>
public sealed class HostCursorHider : IDisposable
{
    private static readonly object _globalLock = new();
    private static readonly string _crashRecoveryFlagPath =
        Path.Combine(Path.GetTempPath(), "LanDesk_cursor_hidden.flag");

    private static readonly uint[] StandardOcrIds =
    {
        32512, // OCR_NORMAL (Arrow)
        32513, // OCR_IBEAM
        32514, // OCR_WAIT
        32515, // OCR_CROSS
        32516, // OCR_UP
        32642, // OCR_SIZENWSE
        32643, // OCR_SIZENESW
        32644, // OCR_SIZEWE
        32645, // OCR_SIZENS
        32646, // OCR_SIZEALL
        32648, // OCR_NO
        32649, // OCR_HAND
        32650, // OCR_APPSTARTING
        32651, // OCR_HELP
        32671, // OCR_PIN
        32672  // OCR_PERSON
    };

    private volatile bool _isHidden;
    private bool _disposed;

    public bool IsHidden => _isHidden;

    static HostCursorHider()
    {
        // Crash-recovery guard: if a previous LanDeskHost process was force-killed while cursor was hidden,
        // immediately restore the user's Windows cursor scheme on startup!
        try
        {
            if (File.Exists(_crashRecoveryFlagPath))
            {
                RestoreSystemCursorsNative();
                File.Delete(_crashRecoveryFlagPath);
            }
        }
        catch { }

        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            try
            {
                if (File.Exists(_crashRecoveryFlagPath))
                {
                    RestoreSystemCursorsNative();
                    File.Delete(_crashRecoveryFlagPath);
                }
            }
            catch { }
        };
    }

    public bool SetHidden(bool hide)
    {
        lock (_globalLock)
        {
            if (_disposed && hide) return false;
            if (_isHidden == hide) return true;

            if (hide)
            {
                // Do not modify cursors while on Winlogon secure desktop
                if (DesktopSwitchHelper.IsCurrentlyOnSecureDesktop()) return false;

                var andMask = new byte[128]; // 32x32 1bpp: all 1s = transparent (preserve screen)
                Array.Fill(andMask, (byte)0xFF);
                var xorMask = new byte[128]; // 32x32 1bpp: all 0s = no XOR inversion

                int replaced = 0;
                foreach (uint ocrId in StandardOcrIds)
                {
                    IntPtr blank = CreateCursor(IntPtr.Zero, 0, 0, 32, 32, andMask, xorMask);
                    if (blank == IntPtr.Zero) continue;
                    // Windows takes ownership and destroys `blank` on success!
                    if (SetSystemCursor(blank, ocrId))
                    {
                        replaced++;
                    }
                    else
                    {
                        DestroyCursor(blank);
                    }
                }

                if (replaced > 0)
                {
                    _isHidden = true;
                    try { File.WriteAllText(_crashRecoveryFlagPath, Environment.ProcessId.ToString()); } catch { }
                    return true;
                }
                return false;
            }
            else
            {
                RestoreSystemCursorsNative();
                _isHidden = false;
                try { if (File.Exists(_crashRecoveryFlagPath)) File.Delete(_crashRecoveryFlagPath); } catch { }
                return true;
            }
        }
    }

    public static void RestoreSystemCursorsNative()
    {
        try
        {
            SystemParametersInfo(SPI_SETCURSORS, 0, IntPtr.Zero, 0);
        }
        catch { }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        SetHidden(false);
    }

    private const uint SPI_SETCURSORS = 0x0057;

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr CreateCursor(
        IntPtr hInst,
        int xHotSpot,
        int yHotSpot,
        int nWidth,
        int nHeight,
        byte[] pvANDPlane,
        byte[] pvXORPlane);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetSystemCursor(IntPtr hcur, uint id);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool DestroyCursor(IntPtr hCursor);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SystemParametersInfo(uint uiAction, uint uiParam, IntPtr pvParam, uint fWinIni);
}
