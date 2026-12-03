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

        // Mode 3: Interactive NetEase UU-Style Desktop GUI Application
        var app = new App();
        app.InitializeComponent();
        return app.Run();
    }
}
