using System.Diagnostics;
using System.Runtime.InteropServices;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Safe Windows display wake &amp; unattended remote power management:
/// - WakeDisplay(): wakes DPMS-asleep monitors on remote connect so DXGI Desktop Duplication never returns a black screen!
/// - Lock / Sleep / Restart / Shutdown with clean Windows APIs.
/// - Wake-on-LAN (WOL) standard 102-byte Magic Packet builder &amp; MAC validator.
/// </summary>
public static class PowerControlHelper
{
    private const uint ES_CONTINUOUS = 0x80000000u;
    private const uint ES_SYSTEM_REQUIRED = 0x00000001u;
    private const uint ES_DISPLAY_REQUIRED = 0x00000002u;

    private static readonly IntPtr HWND_BROADCAST = new(0xFFFF);
    private const uint WM_SYSCOMMAND = 0x0112;
    private const int SC_MONITORPOWER = 0xF170;
    private const uint SMTO_ABORTIFHUNG = 0x0002;

    /// <summary>
    /// Wakes a DPMS-sleeping physical monitor without moving the user's cursor noticeably,
    /// eliminating the classic "black screen when connecting to an idle PC" bug!
    /// </summary>
    public static void WakeDisplay()
    {
        try
        {
            SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED);
        }
        catch { }

        // Fire broadcast monitor-on & idle-timer reset asynchronously so connecting to an already-awake PC
        // NEVER stalls 100-400ms inside SendMessageTimeout(HWND_BROADCAST) during HELLO -> HELLO_ACK!
        _ = Task.Run(() =>
        {
            try
            {
                SendMessageTimeout(HWND_BROADCAST, WM_SYSCOMMAND, (IntPtr)SC_MONITORPOWER, (IntPtr)(-1), SMTO_ABORTIFHUNG, 300, out _);
            }
            catch { }

            try
            {
                var inputs = new INPUT[]
                {
                    new() { type = 0, mi = new MOUSEINPUT { dx = 1, dy = 0, dwFlags = 0x0001 } },
                    new() { type = 0, mi = new MOUSEINPUT { dx = -1, dy = 0, dwFlags = 0x0001 } }
                };
                SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());
            }
            catch { }
        });
    }

    public static bool LockPc()
    {
        try { return LockWorkStation(); } catch { return false; }
    }

    public static bool SleepPc()
    {
        try
        {
            // Suspend (S3 / Modern Standby), non-forced
            return SetSuspendState(hibernate: false, forceCritical: false, disableWakeEvent: false);
        }
        catch { return false; }
    }

    public static bool RestartPc(int delaySeconds = 3)
    {
        try
        {
            Process.Start(new ProcessStartInfo("shutdown.exe", $"/r /t {Math.Clamp(delaySeconds, 0, 60)} /c \"LanDesk 远程重启\"")
            {
                UseShellExecute = false,
                CreateNoWindow = true
            });
            return true;
        }
        catch { return false; }
    }

    public static bool ShutdownPc(int delaySeconds = 3)
    {
        try
        {
            Process.Start(new ProcessStartInfo("shutdown.exe", $"/s /t {Math.Clamp(delaySeconds, 0, 60)} /c \"LanDesk 远程关机\"")
            {
                UseShellExecute = false,
                CreateNoWindow = true
            });
            return true;
        }
        catch { return false; }
    }

    /// <summary>
    /// Builds a standard 102-byte Wake-on-LAN Magic Packet (6×0xFF + 16×6-byte MAC).
    /// Returns null if the MAC address string is invalid.
    /// </summary>
    public static byte[]? BuildWolMagicPacket(string? macAddress)
    {
        if (string.IsNullOrWhiteSpace(macAddress)) return null;
        string clean = macAddress.Replace(":", "").Replace("-", "").Replace(" ", "").Trim();
        if (clean.Length != 12) return null;

        byte[] mac = new byte[6];
        for (int i = 0; i < 6; i++)
        {
            if (!byte.TryParse(clean.AsSpan(i * 2, 2), System.Globalization.NumberStyles.HexNumber, null, out mac[i]))
                return null;
        }

        byte[] packet = new byte[102];
        for (int i = 0; i < 6; i++) packet[i] = 0xFF;
        for (int rep = 0; rep < 16; rep++)
            Buffer.BlockCopy(mac, 0, packet, 6 + rep * 6, 6);
        return packet;
    }

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint esFlags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr SendMessageTimeout(
        IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam,
        uint fuFlags, uint uTimeout, out IntPtr lpdwResult);

    [DllImport("user32.dll")]
    private static extern bool LockWorkStation();

    [DllImport("powrprof.dll", SetLastError = true)]
    private static extern bool SetSuspendState(bool hibernate, bool forceCritical, bool disableWakeEvent);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Explicit, Size = 40)]
    private struct INPUT
    {
        [FieldOffset(0)] public uint type;
        [FieldOffset(8)] public MOUSEINPUT mi;
    }
}
