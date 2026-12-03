using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace LanDesk.Core.SystemUtils;

/// <summary>
/// Standard Windows Service ("LanDeskService") running under LocalSystem (Session 0):
/// - Automatically starts on Windows boot BEFORE the user logs in on the Lock Screen!
/// - Launches and supervises "LanDeskHost.exe --agent" inside the active console session
///   (WTSGetActiveConsoleSessionId) using a duplicated LocalSystem token with TokenSessionId,
///   giving full pre-login Winlogon Lock Screen capture + input + default Admin control over all games/UAC windows!
/// </summary>
public static class WindowsServiceHost
{
    public const string ServiceName = "LanDeskService";
    public const string ServiceDisplayName = "LanDesk 极速远程控制后台服务";
    public const string ServiceDescription = "提供开机锁屏前自动上线、默认管理员级全窗口控制与零延迟串流服务。";

    private const uint SERVICE_WIN32_OWN_PROCESS = 0x00000010;
    private const uint SERVICE_START_PENDING = 0x00000002;
    private const uint SERVICE_STOP_PENDING = 0x00000003;
    private const uint SERVICE_RUNNING = 0x00000004;
    private const uint SERVICE_STOPPED = 0x00000001;
    private const uint SERVICE_ACCEPT_STOP = 0x00000001;
    private const uint SERVICE_ACCEPT_SHUTDOWN = 0x00000004;
    private const uint SERVICE_ACCEPT_SESSIONCHANGE = 0x00000080;
    private const uint SERVICE_CONTROL_STOP = 0x00000001;
    private const uint SERVICE_CONTROL_SHUTDOWN = 0x00000005;
    private const uint SERVICE_CONTROL_SESSIONCHANGE = 0x0000000E;

    private static IntPtr _statusHandle = IntPtr.Zero;
    private static SERVICE_STATUS _serviceStatus;
    private static CancellationTokenSource? _serviceCts;
    private static ServiceMainDelegate? _serviceMainKeepAlive;
    private static HandlerExDelegate? _handlerKeepAlive;
    private static int _agentProcessId;
    private static uint _agentSessionId = 0xFFFFFFFF;
    private static readonly object _agentLock = new();

    public static void RunAsWindowsService()
    {
        _serviceMainKeepAlive = ServiceMain;
        IntPtr namePtr = Marshal.StringToHGlobalUni(ServiceName);
        try
        {
            var table = new SERVICE_TABLE_ENTRY[2];
            table[0] = new SERVICE_TABLE_ENTRY { lpServiceName = namePtr, lpServiceProc = _serviceMainKeepAlive };
            table[1] = new SERVICE_TABLE_ENTRY { lpServiceName = IntPtr.Zero, lpServiceProc = null };
            StartServiceCtrlDispatcherW(table);
        }
        finally
        {
            Marshal.FreeHGlobal(namePtr);
        }
    }

    private static void ServiceMain(uint dwArgc, IntPtr lpszArgv)
    {
        _handlerKeepAlive = ControlHandler;
        _statusHandle = RegisterServiceCtrlHandlerExW(ServiceName, _handlerKeepAlive, IntPtr.Zero);
        if (_statusHandle == IntPtr.Zero) return;

        ReportStatus(SERVICE_START_PENDING, 0, 5000);
        _serviceCts = new CancellationTokenSource();

        // Ensure SoftwareSASGeneration registry policy allows future remote Ctrl+Alt+Del on Lock Screen
        // (Registry-only! NEVER call TrySendCtrlAltDel/SendSAS on service startup or upgrades trigger the Ctrl+Alt+Del security screen!)
        try { DesktopSwitchHelper.EnsureSoftwareSasPolicy(); } catch { }

        ReportStatus(SERVICE_RUNNING, 0, 0);

        try
        {
            SuperviseInteractiveAgentLoop(_serviceCts.Token);
        }
        catch { }
        finally
        {
            TerminateCurrentAgent();
            ReportStatus(SERVICE_STOPPED, 0, 0);
        }
    }

    private static uint ControlHandler(uint dwControl, uint dwEventType, IntPtr lpEventData, IntPtr lpContext)
    {
        switch (dwControl)
        {
            case SERVICE_CONTROL_STOP:
            case SERVICE_CONTROL_SHUTDOWN:
                ReportStatus(SERVICE_STOP_PENDING, 0, 5000);
                try { _serviceCts?.Cancel(); } catch { }
                TerminateCurrentAgent();
                return 0;

            case SERVICE_CONTROL_SESSIONCHANGE:
                // Immediately trigger agent re-check when active console session switches
                return 0;

            default:
                return 0;
        }
    }

    private static void ReportStatus(uint currentState, uint win32ExitCode, uint waitHint)
    {
        if (_statusHandle == IntPtr.Zero) return;
        _serviceStatus.dwServiceType = SERVICE_WIN32_OWN_PROCESS;
        _serviceStatus.dwCurrentState = currentState;
        _serviceStatus.dwWin32ExitCode = win32ExitCode;
        _serviceStatus.dwWaitHint = waitHint;
        _serviceStatus.dwControlsAccepted = currentState == SERVICE_RUNNING
            ? (SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN | SERVICE_ACCEPT_SESSIONCHANGE)
            : 0;
        SetServiceStatus(_statusHandle, ref _serviceStatus);
    }

    private static void SuperviseInteractiveAgentLoop(CancellationToken ct)
    {
        string exePath = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "LanDeskHost.exe");
        while (!ct.IsCancellationRequested)
        {
            try
            {
                uint consoleSession = DesktopSwitchHelper.WTSGetActiveConsoleSessionId();
                if (consoleSession != 0xFFFFFFFF)
                {
                    bool needSpawn = false;
                    lock (_agentLock)
                    {
                        if (_agentProcessId <= 0 || _agentSessionId != consoleSession)
                        {
                            needSpawn = true;
                        }
                        else
                        {
                            try
                            {
                                using var p = Process.GetProcessById(_agentProcessId);
                                if (p.HasExited) needSpawn = true;
                            }
                            catch
                            {
                                needSpawn = true;
                            }
                        }
                    }

                    if (needSpawn)
                    {
                        TerminateCurrentAgent();
                        int pid = SpawnSystemProcessInSession(exePath, "--agent", consoleSession);
                        lock (_agentLock)
                        {
                            _agentProcessId = pid;
                            _agentSessionId = pid > 0 ? consoleSession : 0xFFFFFFFF;
                        }
                    }
                }
            }
            catch { }

            try { Task.Delay(1500, ct).Wait(ct); } catch { break; }
        }
    }

    private static void TerminateCurrentAgent()
    {
        int pid;
        lock (_agentLock)
        {
            pid = _agentProcessId;
            _agentProcessId = 0;
            _agentSessionId = 0xFFFFFFFF;
        }
        if (pid <= 0) return;
        try
        {
            using var p = Process.GetProcessById(pid);
            if (!p.HasExited)
            {
                p.Kill(entireProcessTree: false);
                p.WaitForExit(2500);
            }
        }
        catch { }
    }

    /// <summary>
    /// Documented Windows Service pattern (used by UU Remote / ToDesk / Sunshine / RustDesk):
    /// Duplicates the LocalSystem process token, assigns TokenSessionId = active console session,
    /// and starts the interactive capture/input agent on winsta0\default (works on Lock Screen too!).
    /// </summary>
    private static int SpawnSystemProcessInSession(string exePath, string args, uint sessionId)
    {
        IntPtr selfToken = IntPtr.Zero;
        IntPtr dupToken = IntPtr.Zero;
        try
        {
            if (!OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, out selfToken))
                return 0;

            if (!DuplicateTokenEx(selfToken, TOKEN_ALL_ACCESS, IntPtr.Zero, SecurityIdentification, TokenPrimary, out dupToken))
                return 0;

            uint sess = sessionId;
            if (!SetTokenInformation(dupToken, TokenSessionId, ref sess, sizeof(uint)))
                return 0;

            uint uiAccess = 1;
            SetTokenInformation(dupToken, TokenUIAccess, ref uiAccess, sizeof(uint));

            var si = new STARTUPINFO
            {
                cb = Marshal.SizeOf<STARTUPINFO>(),
                lpDesktop = @"winsta0\default"
            };
            string cmdLine = $"\"{exePath}\" {args}";
            string workDir = Path.GetDirectoryName(exePath) ?? AppContext.BaseDirectory;

            bool ok = CreateProcessAsUserW(
                dupToken,
                exePath,
                cmdLine,
                IntPtr.Zero,
                IntPtr.Zero,
                false,
                CREATE_NO_WINDOW | HIGH_PRIORITY_CLASS,
                IntPtr.Zero,
                workDir,
                ref si,
                out var pi);

            if (!ok) return 0;

            int pid = (int)pi.dwProcessId;
            if (pi.hThread != IntPtr.Zero) CloseHandle(pi.hThread);
            if (pi.hProcess != IntPtr.Zero) CloseHandle(pi.hProcess);
            return pid;
        }
        catch
        {
            return 0;
        }
        finally
        {
            if (dupToken != IntPtr.Zero) CloseHandle(dupToken);
            if (selfToken != IntPtr.Zero) CloseHandle(selfToken);
        }
    }

    // ==================== SERVICE MANAGEMENT (FOR INSTALLER & SETTINGS UI) ====================

    public static bool IsServiceInstalled()
    {
        try
        {
            var (code, output) = RunSc($"query {ServiceName}");
            return code == 0 && output.Contains("SERVICE_NAME", StringComparison.OrdinalIgnoreCase);
        }
        catch { return false; }
    }

    public static bool IsServiceRunning()
    {
        try
        {
            var (code, output) = RunSc($"query {ServiceName}");
            return code == 0 && output.Contains("RUNNING", StringComparison.OrdinalIgnoreCase);
        }
        catch { return false; }
    }

    public static bool InstallAndStartService(string? exePath = null)
    {
        exePath ??= Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "LanDeskHost.exe");
        if (string.IsNullOrWhiteSpace(exePath) || !File.Exists(exePath)) return false;

        try
        {
            string binPath = $"\\\"{exePath}\\\" --service";
            if (IsServiceInstalled())
            {
                RunSc($"config {ServiceName} binPath= \"{binPath}\" start= auto DisplayName= \"{ServiceDisplayName}\"");
            }
            else
            {
                RunSc($"create {ServiceName} binPath= \"{binPath}\" start= auto DisplayName= \"{ServiceDisplayName}\"");
            }
            RunSc($"description {ServiceName} \"{ServiceDescription}\"");
            RunSc($"failure {ServiceName} reset= 86400 actions= restart/3000/restart/5000/restart/10000");
            var (startCode, startOut) = RunSc($"start {ServiceName}");
            return startCode == 0 || startOut.Contains("1056") || IsServiceRunning(); // 1056 = already running
        }
        catch
        {
            return false;
        }
    }

    public static bool StopAndRemoveService()
    {
        try
        {
            RunSc($"stop {ServiceName}");
            Thread.Sleep(600);
            RunSc($"delete {ServiceName}");
            return true;
        }
        catch { return false; }
    }

    private static (int ExitCode, string Output) RunSc(string arguments)
    {
        var psi = new ProcessStartInfo("sc.exe", arguments)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        using var p = Process.Start(psi);
        if (p == null) return (-1, "");
        string stdout = p.StandardOutput.ReadToEnd();
        string stderr = p.StandardError.ReadToEnd();
        p.WaitForExit(12000);
        return (p.ExitCode, stdout + "\n" + stderr);
    }

    // ==================== WIN32 SERVICE & PROCESS INTEROP ====================

    private const uint TOKEN_ALL_ACCESS = 0xF01FF;
    private const int SecurityIdentification = 2;
    private const int TokenPrimary = 1;
    private const int TokenSessionId = 12;
    private const int TokenUIAccess = 26;
    private const uint CREATE_NO_WINDOW = 0x08000000;
    private const uint NORMAL_PRIORITY_CLASS = 0x00000020;
    private const uint HIGH_PRIORITY_CLASS = 0x00000080;

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate void ServiceMainDelegate(uint dwArgc, IntPtr lpszArgv);

    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate uint HandlerExDelegate(uint dwControl, uint dwEventType, IntPtr lpEventData, IntPtr lpContext);

    [StructLayout(LayoutKind.Sequential)]
    private struct SERVICE_TABLE_ENTRY
    {
        public IntPtr lpServiceName;
        public ServiceMainDelegate? lpServiceProc;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SERVICE_STATUS
    {
        public uint dwServiceType;
        public uint dwCurrentState;
        public uint dwControlsAccepted;
        public uint dwWin32ExitCode;
        public uint dwServiceSpecificExitCode;
        public uint dwCheckPoint;
        public uint dwWaitHint;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct STARTUPINFO
    {
        public int cb;
        public string? lpReserved;
        public string? lpDesktop;
        public string? lpTitle;
        public uint dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
        public ushort wShowWindow, cbReserved2;
        public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION
    {
        public IntPtr hProcess, hThread;
        public uint dwProcessId, dwThreadId;
    }

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool StartServiceCtrlDispatcherW([In] SERVICE_TABLE_ENTRY[] lpServiceTable);

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr RegisterServiceCtrlHandlerExW(string lpServiceName, HandlerExDelegate lpHandlerProc, IntPtr lpContext);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool SetServiceStatus(IntPtr hServiceStatus, ref SERVICE_STATUS lpServiceStatus);

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool OpenProcessToken(IntPtr ProcessHandle, uint DesiredAccess, out IntPtr TokenHandle);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool DuplicateTokenEx(IntPtr hExistingToken, uint dwDesiredAccess, IntPtr lpTokenAttributes, int ImpersonationLevel, int TokenType, out IntPtr phNewToken);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool SetTokenInformation(IntPtr TokenHandle, int TokenInformationClass, ref uint TokenInformation, uint TokenInformationLength);

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcessAsUserW(
        IntPtr hToken, string? lpApplicationName, string lpCommandLine,
        IntPtr lpProcessAttributes, IntPtr lpThreadAttributes, bool bInheritHandles,
        uint dwCreationFlags, IntPtr lpEnvironment, string lpCurrentDirectory,
        ref STARTUPINFO lpStartupInfo, out PROCESS_INFORMATION lpProcessInformation);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);
}
