using System.IO;
using System.Runtime.InteropServices;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Truly hides the Windows system mouse cursor across DWM / DXGI Desktop Duplication — even when
/// custom animated .ani cursor themes or "Enable pointer shadow" cause Windows DWM to bake the cursor
/// directly into the desktop framebuffer!
///
/// CRITICAL LocalSystem Service Fix (v6.0.0):
/// Calling raw SystemParametersInfo(SPI_SETCURSORS) from a LocalSystem service agent reads
/// HKEY_USERS\.DEFAULT\Control Panel\Cursors (Windows default white arrows!) instead of the logged-in
/// user's custom .ani cursor scheme &amp; CursorBaseSize!
/// To guarantee 100% exact restoration of the user's custom theme (e.g. animated .ani packs + CursorBaseSize):
///   1. When running as normal user: calls SPI_SETCURSORS directly.
///   2. When running as LocalSystem service agent:
///      - Primary: launches a 15ms hidden `LanDeskHost.exe --restore-cursors` helper under the active console
///        user's OWN primary token (`CreateProcessAsUserW`), so Windows natively reloads the user's exact
///        HKCU\Control Panel\Cursors scheme, .ani animations, CursorBaseSize, colors &amp; accessibility settings!
///      - Fallback: impersonates the active console user for SPI_SETCURSORS AND explicitly reloads every
///        custom .ani/.cur file from HKEY_USERS\&lt;UserSID&gt;\Control Panel\Cursors with exact CursorBaseSize!
/// </summary>
public sealed class HostCursorHider : IDisposable
{
    private static readonly object _globalLock = new();
    private static readonly string _crashRecoveryFlagPath =
        Path.Combine(Path.GetTempPath(), "LanDesk_cursor_hidden.flag");

    private static readonly (string RegValueName, uint OcrId)[] StandardCursorSlots =
    {
        ("Arrow",       32512), // OCR_NORMAL
        ("IBeam",       32513), // OCR_IBEAM
        ("Wait",        32514), // OCR_WAIT
        ("Crosshair",   32515), // OCR_CROSS
        ("UpArrow",     32516), // OCR_UP
        ("SizeNWSE",    32642), // OCR_SIZENWSE
        ("SizeNESW",    32643), // OCR_SIZENESW
        ("SizeWE",      32644), // OCR_SIZEWE
        ("SizeNS",      32645), // OCR_SIZENS
        ("SizeAll",     32646), // OCR_SIZEALL
        ("No",          32648), // OCR_NO
        ("Hand",        32649), // OCR_HAND
        ("AppStarting", 32650), // OCR_APPSTARTING
        ("Help",        32651), // OCR_HELP
        ("Pin",         32671), // OCR_PIN
        ("Person",      32672)  // OCR_PERSON
    };

    private volatile bool _isHidden;
    private bool _disposed;

    public bool IsHidden => _isHidden;

    static HostCursorHider()
    {
        // Crash-recovery guard: if a previous LanDeskHost process was force-killed while cursor was hidden,
        // immediately restore the logged-in user's EXACT Windows cursor scheme on startup!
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
                foreach (var (_, ocrId) in StandardCursorSlots)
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

    /// <summary>
    /// Called directly inside a normal user process OR inside the 15ms `--restore-cursors` user-token helper.
    /// </summary>
    public static void RestoreSystemCursorsDirectInCurrentUserToken()
    {
        try
        {
            SystemParametersInfo(SPI_SETCURSORS, 0, IntPtr.Zero, 0);
        }
        catch { }
    }

    /// <summary>
    /// Restores the logged-in interactive user's EXACT custom cursor theme (never overwriting with SYSTEM .DEFAULT!).
    /// </summary>
    public static void RestoreSystemCursorsNative()
    {
        try
        {
            if (!DesktopSwitchHelper.IsRunningAsLocalSystem())
            {
                // Running under the logged-in user's own token -> native SPI_SETCURSORS restores 100% accurately!
                RestoreSystemCursorsDirectInCurrentUserToken();
                return;
            }

            // Running as LocalSystem service agent:
            // Step 1 (Best): Execute SPI_SETCURSORS inside a 15ms hidden process carrying the active user's OWN primary token!
            string? selfExe = Environment.ProcessPath;
            bool userProcOk = !string.IsNullOrWhiteSpace(selfExe) &&
                              Path.GetFileName(selfExe).Equals("LanDeskHost.exe", StringComparison.OrdinalIgnoreCase) &&
                              DesktopSwitchHelper.TryRunInActiveUserProcess(selfExe, "--restore-cursors", waitMs: 2500);

            if (userProcOk)
            {
                return;
            }

            // Step 2 (Fallback): Impersonate the active user for SPI_SETCURSORS, then explicitly reload every
            // custom .ani/.cur file from HKEY_USERS\<UserSID>\Control Panel\Cursors honoring CursorBaseSize!
            DesktopSwitchHelper.TryRunImpersonatingActiveUser(() =>
            {
                SystemParametersInfo(SPI_SETCURSORS, 0, IntPtr.Zero, 0);
            });
            ReloadCustomCursorsFromActiveUserRegistry();
        }
        catch { }
    }

    /// <summary>
    /// Explicitly loads and applies custom .ani / .cur cursor files from the active console user's
    /// HKEY_USERS\&lt;SID&gt;\Control Panel\Cursors hive, honoring CursorBaseSize and user env vars.
    /// Returns the number of custom cursor slots restored.
    /// </summary>
    public static int ReloadCustomCursorsFromActiveUserRegistry()
    {
        int restored = 0;
        try
        {
            using var key = DesktopSwitchHelper.OpenActiveUserSubKey(@"Control Panel\Cursors");
            if (key == null) return 0;

            int baseSize = 32;
            try
            {
                object? szObj = key.GetValue("CursorBaseSize");
                if (szObj != null)
                {
                    int parsed = Convert.ToInt32(szObj);
                    if (parsed is >= 16 and <= 256) baseSize = parsed;
                }
            }
            catch { }

            int dpi = 96;
            try
            {
                uint sysDpi = GetDpiForSystem();
                if (sysDpi is >= 96 and <= 480) dpi = (int)sysDpi;
            }
            catch { }

            // Compute Windows DPI-scaled pixel dimension when user customized CursorBaseSize > 32
            int desiredPx = baseSize > 32 ? (int)Math.Round(baseSize * (dpi / 96.0)) : 0;
            uint loadFlags = LR_LOADFROMFILE | (desiredPx == 0 ? LR_DEFAULTSIZE : 0u);
            string? userProfile = DesktopSwitchHelper.GetActiveUserProfileDirectory();

            foreach (var (regName, ocrId) in StandardCursorSlots)
            {
                string? rawPath = key.GetValue(regName) as string;
                if (string.IsNullOrWhiteSpace(rawPath)) continue;

                string expanded = ExpandActiveUserPath(rawPath.Trim(), userProfile);
                if (!File.Exists(expanded)) continue;

                IntPtr hCur = LoadImageW(IntPtr.Zero, expanded, IMAGE_CURSOR, desiredPx, desiredPx, loadFlags);
                if (hCur == IntPtr.Zero && desiredPx != 0)
                {
                    hCur = LoadImageW(IntPtr.Zero, expanded, IMAGE_CURSOR, 0, 0, LR_LOADFROMFILE | LR_DEFAULTSIZE);
                }
                if (hCur == IntPtr.Zero) continue;

                if (SetSystemCursor(hCur, ocrId))
                {
                    restored++;
                }
                else
                {
                    DestroyCursor(hCur);
                }
            }
        }
        catch { }
        return restored;
    }

    internal static string ExpandActiveUserPath(string rawPath, string? userProfileDir)
    {
        string p = rawPath;
        if (!string.IsNullOrWhiteSpace(userProfileDir))
        {
            p = p.Replace("%USERPROFILE%", userProfileDir, StringComparison.OrdinalIgnoreCase);
            p = p.Replace("%LOCALAPPDATA%", Path.Combine(userProfileDir, "AppData", "Local"), StringComparison.OrdinalIgnoreCase);
            p = p.Replace("%APPDATA%", Path.Combine(userProfileDir, "AppData", "Roaming"), StringComparison.OrdinalIgnoreCase);
        }
        return Environment.ExpandEnvironmentVariables(p);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        SetHidden(false);
    }

    private const uint SPI_SETCURSORS = 0x0057;
    private const uint IMAGE_CURSOR = 2;
    private const uint LR_LOADFROMFILE = 0x00000010;
    private const uint LR_DEFAULTSIZE = 0x00000040;

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr CreateCursor(
        IntPtr hInst,
        int xHotSpot,
        int yHotSpot,
        int nWidth,
        int nHeight,
        byte[] pvANDPlane,
        byte[] pvXORPlane);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr LoadImageW(
        IntPtr hInst,
        string lpszName,
        uint uType,
        int cxDesired,
        int cyDesired,
        uint fuLoad);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetSystemCursor(IntPtr hcur, uint id);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool DestroyCursor(IntPtr hCursor);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SystemParametersInfo(uint uiAction, uint uiParam, IntPtr pvParam, uint fWinIni);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForSystem();
}
