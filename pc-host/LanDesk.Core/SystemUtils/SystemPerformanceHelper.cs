using System.Diagnostics;
using System.Runtime.InteropServices;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Eliminates Windows 11 Background Timer Resolution Throttling (EcoQoS / IgnoreTimerResolution)
/// that silently throttles minimized/background remote-desktop hosts back to 15.625ms (64 FPS)!
/// Also manages high-priority scheduling, 0.5ms kernel timer precision, and prevent-sleep state.
/// </summary>
public static class SystemPerformanceHelper
{
    private const int ProcessPowerThrottling = 4;
    private const uint PROCESS_POWER_THROTTLING_CURRENT_VERSION = 1;
    private const uint PROCESS_POWER_THROTTLING_EXECUTION_SPEED = 0x1;
    private const uint PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION = 0x4;

    private const uint ES_CONTINUOUS = 0x80000000;
    private const uint ES_SYSTEM_REQUIRED = 0x00000001;
    private const uint ES_DISPLAY_REQUIRED = 0x00000002;

    private static bool _applied;

    public static void ApplyHostRealtimeOptimizations()
    {
        if (_applied) return;
        _applied = true;

        try
        {
            // 1. CRITICAL for Windows 11 22H2/23H2/24H2:
            //    Opt out of EcoQoS CPU throttling AND Background Timer Resolution Throttling!
            //    Without this, minimizing LanDesk to tray or running behind a fullscreen game
            //    forces every Sleep(1) / AMF wait to 15.625ms (capping stream at 55-67 FPS!).
            var state = new PROCESS_POWER_THROTTLING_STATE
            {
                Version = PROCESS_POWER_THROTTLING_CURRENT_VERSION,
                ControlMask = PROCESS_POWER_THROTTLING_EXECUTION_SPEED | PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION,
                StateMask = 0 // 0 = explicitly DISABLE both throttling mechanisms
            };
            SetProcessInformation(
                GetCurrentProcess(),
                ProcessPowerThrottling,
                ref state,
                Marshal.SizeOf<PROCESS_POWER_THROTTLING_STATE>());
        }
        catch { }

        try
        {
            // 2. Request 0.5ms kernel timer resolution + 1ms multimedia timer
            timeBeginPeriod(1);
            NtSetTimerResolution(5000, true, out _);
        }
        catch { }

        try
        {
            // 3. High process priority ensures a 100%-load 3D game never starves our 120fps capture/AMF loop
            using var proc = Process.GetCurrentProcess();
            proc.PriorityClass = ProcessPriorityClass.High;
        }
        catch { }
    }

    public static void SetPreventSleep(bool preventSleep, bool keepDisplayOn = false)
    {
        try
        {
            if (preventSleep)
            {
                uint flags = ES_CONTINUOUS | ES_SYSTEM_REQUIRED;
                if (keepDisplayOn) flags |= ES_DISPLAY_REQUIRED;
                SetThreadExecutionState(flags);
            }
            else
            {
                SetThreadExecutionState(ES_CONTINUOUS);
            }
        }
        catch { }
    }

    /// <summary>
    /// Creates a Windows 10/11 High-Resolution Waitable Timer (immune to 15.625ms background timer throttling!).
    /// </summary>
    public static IntPtr CreateHighResTimer()
    {
        try
        {
            IntPtr h = CreateWaitableTimerExW(IntPtr.Zero, null, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
            if (h != IntPtr.Zero) return h;
            return CreateWaitableTimerExW(IntPtr.Zero, null, 0, TIMER_ALL_ACCESS);
        }
        catch
        {
            return IntPtr.Zero;
        }
    }

    public static void WaitHighResTimer(IntPtr timerHandle, double waitMs)
    {
        if (waitMs <= 0.1) return;
        if (timerHandle != IntPtr.Zero)
        {
            long dueTime100Ns = -(long)(waitMs * 10_000.0);
            if (dueTime100Ns < 0 && SetWaitableTimer(timerHandle, ref dueTime100Ns, 0, IntPtr.Zero, IntPtr.Zero, false))
            {
                WaitForSingleObject(timerHandle, 50);
                return;
            }
        }
        int ms = (int)waitMs;
        if (ms >= 1) Thread.Sleep(ms);
    }

    public static void CloseTimer(IntPtr timerHandle)
    {
        if (timerHandle != IntPtr.Zero)
        {
            try { CloseHandle(timerHandle); } catch { }
        }
    }

    private const uint CREATE_WAITABLE_TIMER_HIGH_RESOLUTION = 0x00000002;
    private const uint TIMER_ALL_ACCESS = 0x1F0003;

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_POWER_THROTTLING_STATE
    {
        public uint Version;
        public uint ControlMask;
        public uint StateMask;
    }

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetProcessInformation(
        IntPtr hProcess,
        int processInformationClass,
        ref PROCESS_POWER_THROTTLING_STATE processInformation,
        int processInformationSize);

    [DllImport("winmm.dll")]
    private static extern uint timeBeginPeriod(uint uPeriod);

    [DllImport("ntdll.dll")]
    private static extern int NtSetTimerResolution(uint desiredResolution, bool setResolution, out uint currentResolution);

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint esFlags);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateWaitableTimerExW(IntPtr lpTimerAttributes, string? lpTimerName, uint dwFlags, uint dwDesiredAccess);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetWaitableTimer(IntPtr hTimer, ref long pDueTime, int lPeriod, IntPtr pfnCompletionRoutine, IntPtr lpArgToCompletionRoutine, bool fResume);

    [DllImport("kernel32.dll")]
    private static extern uint WaitForSingleObject(IntPtr hHandle, uint dwMilliseconds);

    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr hObject);
}
