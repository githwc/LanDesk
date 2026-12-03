using System.Runtime.InteropServices;
using System.Threading;
using System.Windows;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Host;

public partial class App : System.Windows.Application
{
    private Mutex? _singleInstanceMutex;

    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr dpiContext);

    public void ReleaseSingleInstanceMutexForRestart()
    {
        try { _singleInstanceMutex?.ReleaseMutex(); } catch { }
        try { _singleInstanceMutex?.Dispose(); } catch { }
        _singleInstanceMutex = null;
    }

    protected override void OnStartup(StartupEventArgs e)
    {
        // Mode 1: Windows System Service (Session 0, boots BEFORE Lock Screen login!)
        if (e.Args.Any(a => string.Equals(a, "--service", StringComparison.OrdinalIgnoreCase)))
        {
            WindowsServiceHost.RunAsWindowsService();
            Shutdown(0);
            return;
        }

        // Guarantee Per-Monitor DPI v2 BEFORE WPF / DXGI initializes so 4K @ 150%/200% scaling maps 1:1!
        try { SetProcessDpiAwarenessContext(new IntPtr(-4)); } catch { }
        SystemPerformanceHelper.ApplyHostRealtimeOptimizations();

        // Mode 2: Headless LocalSystem Interactive-Session Agent (spawned by LanDeskService!)
        if (e.Args.Any(a => string.Equals(a, "--agent", StringComparison.OrdinalIgnoreCase)))
        {
            using var agentMutex = new Mutex(true, @"Global\LanDeskHost_Agent_Mutex_v1", out bool agentCreated);
            if (!agentCreated)
            {
                Shutdown(0);
                return;
            }
            using var runner = new BackgroundAgentRunner();
            runner.RunBlocking();
            Shutdown(0);
            return;
        }

        base.OnStartup(e);

        // Mode 3: Interactive Desktop GUI Window
        // If LanDeskService (--agent) is NOT already running in background AND we aren't elevated yet,
        // automatically elevate once by default so full Admin control is ALWAYS enabled without manual clicking!
        bool noElevate = e.Args.Any(a => string.Equals(a, "--no-elevate", StringComparison.OrdinalIgnoreCase));
        bool agentAlreadyRunning = HostIpcClient.SendCommand("status", timeoutMs: 250)?.AgentRunning == true;

        if (!agentAlreadyRunning && !FirewallHelper.IsAdministrator() && !noElevate)
        {
            string passArgs = e.Args.Any(a => string.Equals(a, "--minimized", StringComparison.OrdinalIgnoreCase))
                ? "--minimized --wait-mutex --no-elevate"
                : "--wait-mutex --no-elevate";
            if (FirewallHelper.RestartAsAdministrator(passArgs))
            {
                Shutdown(0);
                return;
            }
        }

        bool waitForOld = e.Args.Any(a => string.Equals(a, "--wait-mutex", StringComparison.OrdinalIgnoreCase));
        bool createdNew = false;

        int attempts = waitForOld ? 40 : 1;
        for (int i = 0; i < attempts; i++)
        {
            _singleInstanceMutex = new Mutex(true, "LanDeskHost_SingleInstance_Mutex_v1", out createdNew);
            if (createdNew) break;
            try { _singleInstanceMutex.Dispose(); } catch { }
            _singleInstanceMutex = null;
            if (waitForOld) Thread.Sleep(100);
        }

        if (!createdNew)
        {
            System.Windows.MessageBox.Show(
                "LanDesk 远程控制已在后台运行，请在右下角系统托盘双击图标打开主界面。",
                "LanDesk 远程控制",
                MessageBoxButton.OK,
                MessageBoxImage.Information);
            Shutdown();
            return;
        }

        bool startMinimized = e.Args.Any(a => string.Equals(a, "--minimized", StringComparison.OrdinalIgnoreCase));
        var mainWindow = new MainWindow(startMinimized);
        MainWindow = mainWindow;
        if (!startMinimized)
        {
            mainWindow.Show();
        }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        ReleaseSingleInstanceMutexForRestart();
        base.OnExit(e);
    }
}
