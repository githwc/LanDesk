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
    /// Distinguishes the Windows Lock / Login Screen (Winlogon + LogonUI.exe) from UAC prompts (consent.exe)
    /// so Boot Auto-Unlock ONLY injects the saved Windows PIN/password on the real lock screen!
    /// </summary>
    public static bool IsWindowsLockScreenActive()
    {
        if (!IsCurrentlyOnSecureDesktop()) return false;
        try
        {
            uint activeSess = WTSGetActiveConsoleSessionId();
            if (activeSess == 0xFFFFFFFF) return false;

            // Never treat a UAC elevation dialog (consent.exe) on the secure desktop as a Windows Lock Screen!
            foreach (var p in System.Diagnostics.Process.GetProcessesByName("consent"))
            {
                try
                {
                    if ((uint)p.SessionId == activeSess) return false;
                }
                catch { }
                finally { p.Dispose(); }
            }

            foreach (var p in System.Diagnostics.Process.GetProcessesByName("LogonUI"))
            {
                try
                {
                    if ((uint)p.SessionId == activeSess) return true;
                }
                catch { }
                finally { p.Dispose(); }
            }
        }
        catch { }
        return false;
    }

    /// <summary>
    /// Ensures SoftwareSASGeneration policy (HKLM\...\Policies\System\SoftwareSASGeneration = 3)
    /// permits services/apps to send Ctrl+Alt+Del when explicitly requested by the user —
    /// WITHOUT firing SendSAS(false)! (Fixes upgrade/service-start accidentally entering Ctrl+Alt+Del screen!)
    /// </summary>
    public static void EnsureSoftwareSasPolicy()
    {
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
    }

    /// <summary>
    /// Sends a real Secure Attention Sequence (Ctrl+Alt+Del) using Windows' documented sas.dll.
    /// Works when running as a LocalSystem service agent or with SoftwareSASGeneration policy enabled.
    /// </summary>
    public static bool TrySendCtrlAltDel()
    {
        try
        {
            EnsureSoftwareSasPolicy();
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

    /// <summary>
    /// Temporarily impersonates the active logged-in console user on the calling thread when running as LocalSystem.
    /// </summary>
    public static bool TryRunImpersonatingActiveUser(Action action)
    {
        if (!IsRunningAsLocalSystem())
        {
            action();
            return true;
        }

        IntPtr userToken = IntPtr.Zero;
        bool impersonating = false;
        try
        {
            uint sessId = WTSGetActiveConsoleSessionId();
            if (sessId == 0xFFFFFFFF) return false;
            if (!WTSQueryUserToken(sessId, out userToken) || userToken == IntPtr.Zero) return false;
            if (!ImpersonateLoggedOnUser(userToken)) return false;
            impersonating = true;
            action();
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (impersonating) { try { RevertToSelf(); } catch { } }
            if (userToken != IntPtr.Zero) { try { CloseHandle(userToken); } catch { } }
        }
    }

    /// <summary>
    /// Spawns a tiny hidden helper process under the active console user's OWN primary token (NOT LocalSystem!),
    /// so Win32 APIs that inspect the primary process token's HKCU (such as SPI_SETCURSORS) read the real user's
    /// custom cursor theme, .ani animations, and CursorBaseSize instead of HKEY_USERS\.DEFAULT!
    /// </summary>
    public static bool TryRunInActiveUserProcess(string exePath, string arguments, int waitMs = 2500)
    {
        if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath)) return false;
        if (!IsRunningAsLocalSystem()) return false;

        IntPtr userToken = IntPtr.Zero;
        IntPtr primaryToken = IntPtr.Zero;
        IntPtr envBlock = IntPtr.Zero;
        var pi = default(PROCESS_INFORMATION);
        try
        {
            uint sessId = WTSGetActiveConsoleSessionId();
            if (sessId == 0xFFFFFFFF) return false;
            if (!WTSQueryUserToken(sessId, out userToken) || userToken == IntPtr.Zero) return false;

            if (!DuplicateTokenEx(
                userToken,
                MAXIMUM_ALLOWED,
                IntPtr.Zero,
                SECURITY_IMPERSONATION,
                TOKEN_PRIMARY,
                out primaryToken) || primaryToken == IntPtr.Zero)
            {
                return false;
            }

            CreateEnvironmentBlock(out envBlock, primaryToken, false);

            var si = new STARTUPINFOW
            {
                cb = Marshal.SizeOf<STARTUPINFOW>(),
                lpDesktop = @"winsta0\default"
            };
            string cmdLine = $"\"{exePath}\" {arguments}";
            uint flags = CREATE_NO_WINDOW | (envBlock != IntPtr.Zero ? CREATE_UNICODE_ENVIRONMENT : 0u);

            if (!CreateProcessAsUserW(
                primaryToken,
                exePath,
                cmdLine,
                IntPtr.Zero,
                IntPtr.Zero,
                false,
                flags,
                envBlock,
                Path.GetDirectoryName(exePath),
                ref si,
                out pi))
            {
                return false;
            }

            if (pi.hProcess != IntPtr.Zero && waitMs > 0)
            {
                uint waitRes = WaitForSingleObject(pi.hProcess, (uint)waitMs);
                if (waitRes != 0) return false;
                if (GetExitCodeProcess(pi.hProcess, out uint exitCode) && exitCode != 0) return false;
            }
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (pi.hThread != IntPtr.Zero) { try { CloseHandle(pi.hThread); } catch { } }
            if (pi.hProcess != IntPtr.Zero) { try { CloseHandle(pi.hProcess); } catch { } }
            if (envBlock != IntPtr.Zero) { try { DestroyEnvironmentBlock(envBlock); } catch { } }
            if (primaryToken != IntPtr.Zero) { try { CloseHandle(primaryToken); } catch { } }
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

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForSingleObject(IntPtr hHandle, uint dwMilliseconds);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetExitCodeProcess(IntPtr hProcess, out uint lpExitCode);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool ImpersonateLoggedOnUser(IntPtr hToken);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool RevertToSelf();

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool DuplicateTokenEx(
        IntPtr hExistingToken,
        uint dwDesiredAccess,
        IntPtr lpTokenAttributes,
        int impersonationLevel,
        int tokenType,
        out IntPtr phNewToken);

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcessAsUserW(
        IntPtr hToken,
        string? lpApplicationName,
        string? lpCommandLine,
        IntPtr lpProcessAttributes,
        IntPtr lpThreadAttributes,
        bool bInheritHandles,
        uint dwCreationFlags,
        IntPtr lpEnvironment,
        string? lpCurrentDirectory,
        ref STARTUPINFOW lpStartupInfo,
        out PROCESS_INFORMATION lpProcessInformation);

    [DllImport("userenv.dll", SetLastError = true)]
    private static extern bool CreateEnvironmentBlock(out IntPtr lpEnvironment, IntPtr hToken, bool bInherit);

    [DllImport("userenv.dll", SetLastError = true)]
    private static extern bool DestroyEnvironmentBlock(IntPtr lpEnvironment);

    private const uint MAXIMUM_ALLOWED = 0x02000000;
    private const int SECURITY_IMPERSONATION = 2;
    private const int TOKEN_PRIMARY = 1;
    private const uint CREATE_NO_WINDOW = 0x08000000;
    private const uint CREATE_UNICODE_ENVIRONMENT = 0x00000400;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct STARTUPINFOW
    {
        public int cb;
        public string? lpReserved;
        public string? lpDesktop;
        public string? lpTitle;
        public uint dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
        public short wShowWindow, cbReserved2;
        public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION
    {
        public IntPtr hProcess, hThread;
        public uint dwProcessId, dwThreadId;
    }

    [DllImport("sas.dll")]
    private static extern void SendSAS(bool asUser);
}
