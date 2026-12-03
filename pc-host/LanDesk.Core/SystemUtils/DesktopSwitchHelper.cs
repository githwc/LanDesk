using System.IO;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using Microsoft.Win32;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Provides documented Win32 helpers for:
/// 1. Switching capture/input threads seamlessly onto the active Windows Input Desktop
///    (Winlogon Lock Screen / UAC Secure Desktop / User Default Desktop) when running as LocalSystem Service.
/// 2. Triggering Secure Attention Sequence (Ctrl+Alt+Del) via documented sas.dll!SendSAS.
/// 3. Resolving the logged-on console user's Registry hive (HKEY_USERS\&lt;SID&gt;) and profile directory
///    when the service agent runs as LocalSystem so user wallpapers, custom .ani cursors &amp; download paths work 100%!
/// </summary>
public static class DesktopSwitchHelper
{
    private const uint DESKTOP_READOBJECTS = 0x0001;
    private const uint DESKTOP_CREATEWINDOW = 0x0002;
    private const uint DESKTOP_CREATEMENU = 0x0004;
    private const uint DESKTOP_HOOKCONTROL = 0x0008;
    private const uint DESKTOP_JOURNALRECORD = 0x0010;
    private const uint DESKTOP_JOURNALPLAYBACK = 0x0020;
    private const uint DESKTOP_ENUMERATE = 0x0040;
    private const uint DESKTOP_WRITEOBJECTS = 0x0080;
    private const uint DESKTOP_SWITCHDESKTOP = 0x0100;
    private const uint DESKTOP_ALL =
        DESKTOP_READOBJECTS | DESKTOP_CREATEWINDOW | DESKTOP_CREATEMENU |
        DESKTOP_HOOKCONTROL | DESKTOP_JOURNALRECORD | DESKTOP_JOURNALPLAYBACK |
        DESKTOP_ENUMERATE | DESKTOP_WRITEOBJECTS | DESKTOP_SWITCHDESKTOP;

    private const int UOI_NAME = 2;

    /// <summary>
    /// Ensures the calling thread is attached to the currently active Windows input desktop
    /// (e.g. "Default" or "Winlogon" lock screen / UAC prompt).
    /// Returns the desktop name ("Default", "Winlogon", etc.) and whether a switch occurred.
    /// </summary>
    public static bool EnsureThreadOnInputDesktop(out string desktopName, out bool switched)
    {
        desktopName = "Default";
        switched = false;
        IntPtr hInput = IntPtr.Zero;
        try
        {
            hInput = OpenInputDesktop(0, false, DESKTOP_ALL);
            if (hInput == IntPtr.Zero)
                hInput = OpenInputDesktop(0, false, DESKTOP_READOBJECTS | DESKTOP_WRITEOBJECTS | DESKTOP_ENUMERATE | DESKTOP_SWITCHDESKTOP);
            if (hInput == IntPtr.Zero)
                return false;

            string inputName = GetDesktopName(hInput);
            desktopName = string.IsNullOrEmpty(inputName) ? "Default" : inputName;

            IntPtr hCurrent = GetThreadDesktop(GetCurrentThreadId());
            string curName = hCurrent != IntPtr.Zero ? GetDesktopName(hCurrent) : "";

            if (!string.Equals(curName, inputName, StringComparison.OrdinalIgnoreCase))
            {
                if (SetThreadDesktop(hInput))
                {
                    switched = true;
                    return true;
                }
            }
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (hInput != IntPtr.Zero)
            {
                try { CloseDesktop(hInput); } catch { }
            }
        }
    }

    public static bool IsCurrentlyOnSecureDesktop()
    {
        IntPtr hInput = IntPtr.Zero;
        try
        {
            hInput = OpenInputDesktop(0, false, DESKTOP_READOBJECTS);
            if (hInput == IntPtr.Zero) return false;
            string name = GetDesktopName(hInput);
            return !string.IsNullOrEmpty(name) && !name.Equals("Default", StringComparison.OrdinalIgnoreCase);
        }
        catch { return false; }
        finally
        {
            if (hInput != IntPtr.Zero) { try { CloseDesktop(hInput); } catch { } }
        }
    }

    /// <summary>
    /// Sends a real Secure Attention Sequence (Ctrl+Alt+Del) using Windows' documented sas.dll.
    /// Works when running as a LocalSystem service agent or with SoftwareSASGeneration policy enabled.
    /// </summary>
    public static bool TrySendCtrlAltDel()
    {
        try
        {
            // Ensure SoftwareSASGeneration policy allows services/apps to send SAS if running elevated
            try
            {
                using var key = Registry.LocalMachine.CreateSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Policies\System", true);
                if (key != null)
                {
                    int cur = Convert.ToInt32(key.GetValue("SoftwareSASGeneration", 0));
                    if ((cur & 3) != 3) key.SetValue("SoftwareSASGeneration", 3, RegistryValueKind.DWord);
                }
            }
            catch { }

            SendSAS(false);
            return true;
        }
        catch
        {
            return false;
        }
    }

    public static bool IsRunningAsLocalSystem()
    {
        try
        {
            using var id = WindowsIdentity.GetCurrent();
            return id.IsSystem;
        }
        catch { return false; }
    }

    /// <summary>
    /// Opens a subkey under the active interactive console user's HKCU hive even when running as LocalSystem.
    /// Falls back cleanly to Registry.CurrentUser when running in a normal user session.
    /// </summary>
    public static RegistryKey? OpenActiveUserSubKey(string subKeyPath)
    {
        if (!IsRunningAsLocalSystem())
        {
            try { return Registry.CurrentUser.OpenSubKey(subKeyPath, false); } catch { return null; }
        }

        string? sid = GetActiveConsoleUserSid();
        if (!string.IsNullOrEmpty(sid))
        {
            try
            {
                var k = Registry.Users.OpenSubKey($"{sid}\\{subKeyPath}", false);
                if (k != null) return k;
            }
            catch { }
        }

        // Fallback: find the first loaded interactive user profile hive (S-1-5-21-...)
        try
        {
            foreach (var name in Registry.Users.GetSubKeyNames())
            {
                if (name.StartsWith("S-1-5-21-", StringComparison.OrdinalIgnoreCase) && !name.EndsWith("_Classes", StringComparison.OrdinalIgnoreCase))
                {
                    var k = Registry.Users.OpenSubKey($"{name}\\{subKeyPath}", false);
                    if (k != null) return k;
                }
            }
        }
        catch { }

        return null;
    }

    public static string? GetActiveUserProfileDirectory()
    {
        if (!IsRunningAsLocalSystem())
            return Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);

        IntPtr userToken = IntPtr.Zero;
        try
        {
            uint sessId = WTSGetActiveConsoleSessionId();
            if (sessId != 0xFFFFFFFF && WTSQueryUserToken(sessId, out userToken) && userToken != IntPtr.Zero)
            {
                uint len = 512;
                var sb = new StringBuilder((int)len);
                if (GetUserProfileDirectoryW(userToken, sb, ref len))
                {
                    string dir = sb.ToString();
                    if (!string.IsNullOrWhiteSpace(dir) && Directory.Exists(dir)) return dir;
                }
            }
        }
        catch { }
        finally
        {
            if (userToken != IntPtr.Zero) { try { CloseHandle(userToken); } catch { } }
        }

        // Fallback via Registry ProfileList for active user SID
        string? sid = GetActiveConsoleUserSid();
        if (!string.IsNullOrEmpty(sid))
        {
            try
            {
                using var pk = Registry.LocalMachine.OpenSubKey($@"SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\{sid}", false);
                if (pk?.GetValue("ProfileImagePath") is string p && Directory.Exists(p)) return p;
            }
            catch { }
        }
        return null;
    }

    public static string? GetActiveConsoleUserSid()
    {
        IntPtr userToken = IntPtr.Zero;
        try
        {
            uint sessId = WTSGetActiveConsoleSessionId();
            if (sessId == 0xFFFFFFFF) return null;
            if (!WTSQueryUserToken(sessId, out userToken) || userToken == IntPtr.Zero) return null;
            using var id = new WindowsIdentity(userToken);
            return id.User?.Value;
        }
        catch { return null; }
        finally
        {
            if (userToken != IntPtr.Zero) { try { CloseHandle(userToken); } catch { } }
        }
    }

    private static string GetDesktopName(IntPtr hDesktop)
    {
        try
        {
            var buf = new byte[256];
            if (GetUserObjectInformationW(hDesktop, UOI_NAME, buf, (uint)buf.Length, out uint needed) && needed >= 2)
            {
                int charLen = (int)(needed / 2);
                string s = Encoding.Unicode.GetString(buf, 0, Math.Min(buf.Length, charLen * 2));
                return s.TrimEnd('\0');
            }
        }
        catch { }
        return "";
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr OpenInputDesktop(uint dwFlags, bool fInherit, uint dwDesiredAccess);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetThreadDesktop(IntPtr hDesktop);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr GetThreadDesktop(uint dwThreadId);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool CloseDesktop(IntPtr hDesktop);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool GetUserObjectInformationW(IntPtr hObj, int nIndex, byte[] pvInfo, uint nLength, out uint lpnLengthNeeded);

    [DllImport("kernel32.dll")]
    private static extern uint GetCurrentThreadId();

    [DllImport("kernel32.dll")]
    public static extern uint WTSGetActiveConsoleSessionId();

    [DllImport("wtsapi32.dll", SetLastError = true)]
    private static extern bool WTSQueryUserToken(uint sessionId, out IntPtr phToken);

    [DllImport("userenv.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool GetUserProfileDirectoryW(IntPtr hToken, StringBuilder lpProfileDir, ref uint lpcchSize);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);

    [DllImport("sas.dll")]
    private static extern void SendSAS(bool asUser);
}
