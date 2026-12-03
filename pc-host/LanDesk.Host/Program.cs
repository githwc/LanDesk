using System.Runtime.InteropServices;
using System.Threading;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Host;

public static class Program
{
    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr dpiContext);

    [STAThread]
    public static int Main(string[] args)
    {
        // Mode 0: 15ms Active-User Token Cursor Restorer (spawned by LocalSystem --agent so SPI_SETCURSORS
        // reads the real logged-in user's HKCU\Control Panel\Cursors custom .ani theme instead of .DEFAULT!)
        if (args.Any(a => string.Equals(a, "--restore-cursors", StringComparison.OrdinalIgnoreCase)))
        {
            HostCursorHider.RestoreSystemCursorsDirectInCurrentUserToken();
            return 0;
        }

        // Mode 1: Windows System Service (Session 0 — starts at boot BEFORE Windows Lock Screen login!)
        if (args.Any(a => string.Equals(a, "--service", StringComparison.OrdinalIgnoreCase)))
        {
            WindowsServiceHost.RunAsWindowsService();
            return 0;
        }

        // Guarantee Per-Monitor DPI v2 & disable Windows 11 EcoQoS/background timer throttling immediately!
        try { SetProcessDpiAwarenessContext(new IntPtr(-4)); } catch { }
        SystemPerformanceHelper.ApplyHostRealtimeOptimizations();

        // Mode 2: Headless LocalSystem Interactive-Session Agent (spawned by LanDeskService inside Session 1!)
        if (args.Any(a => string.Equals(a, "--agent", StringComparison.OrdinalIgnoreCase)))
        {
            using var agentMutex = new Mutex(true, @"Global\LanDeskHost_Agent_Mutex_v1", out bool created);
            if (!created) return 0;
            using var runner = new BackgroundAgentRunner();
            runner.RunBlocking();
            return 0;
        }

        // Mode 2b: Headless XAML & ResourceDictionary startup smoke test (used by build verification!)
        if (args.Any(a => string.Equals(a, "--verify-xaml", StringComparison.OrdinalIgnoreCase)))
        {
            var verifyApp = new App();
            verifyApp.InitializeComponent();
            var _ = new ManualConnectDialog();
            var __ = new UpdateDialog("6.3.0", new OtaManifestDto { Version = "6.3.1", Changelog = "smoke" });
            return 0;
        }

        // Mode 3: Interactive NetEase UU-Style Desktop GUI Application
        try
        {
            var app = new App();
            app.InitializeComponent();
            return app.Run();
        }
        catch (Exception ex)
        {
            try
            {
                string logDir = System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "LanDesk");
                System.IO.Directory.CreateDirectory(logDir);
                System.IO.File.AppendAllText(
                    System.IO.Path.Combine(logDir, "crash.log"),
                    $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss}] Startup fatal error:\n{ex}\n\n");
            }
            catch { }
            System.Windows.Forms.MessageBox.Show(
                $"LanDesk 启动遇到异常：\n\n{ex.Message}\n\n详细日志已保存至 %LOCALAPPDATA%\\LanDesk\\crash.log",
                "LanDesk 启动失败",
                System.Windows.Forms.MessageBoxButtons.OK,
                System.Windows.Forms.MessageBoxIcon.Error);
            return -1;
        }
    }
}
