using System.Collections.Concurrent;
using LanDesk.Core.Capture;
using LanDesk.Core.Network;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Host;

/// <summary>
/// Headless LocalSystem interactive-session host engine launched by LanDeskService (--agent).
/// Runs BEFORE Windows Lock Screen login, supports Winlogon capture + unlock input, full Admin/SYSTEM
/// control over every elevated game &amp; UAC window, and exposes real-time telemetry to the Desktop GUI over Named Pipe IPC!
/// </summary>
public sealed class BackgroundAgentRunner : IDisposable
{
    private readonly HostSettings _settings;
    private readonly ScreenCaptureEngine _capture;
    private readonly LanDiscoveryResponder _discovery;
    private readonly RemoteHostServer _server;
    private readonly RelayAgentClient _relay;
    private readonly HostIpcServer _ipc;
    private readonly ManualResetEventSlim _stopEvent = new(false);
    private readonly ConcurrentQueue<string> _recentLogs = new();
    private readonly object _stateLock = new();

    private SessionTelemetry? _lastTelemetry;
    private bool _cloudOnline;
    private string _cloudStatusText = "正在同步在线状态...";
    private HostCapabilitiesDto _caps;

    public BackgroundAgentRunner()
    {
        SystemPerformanceHelper.ApplyHostRealtimeOptimizations();
        _settings = HostSettings.LoadOrCreate();
        SystemPerformanceHelper.SetPreventSleep(_settings.PreventSleep);

        _capture = new ScreenCaptureEngine();
        var displays = _capture.RefreshDisplays();
        _caps = HardwareCapabilityProbe.Probe(displays);

        _discovery = new LanDiscoveryResponder(_settings, _capture, AppendLog);
        _server = new RemoteHostServer(_settings, _capture);
        _server.LogMessage += AppendLog;
        _server.TelemetryUpdated += t =>
        {
            lock (_stateLock) _lastTelemetry = t;
        };

        _relay = new RelayAgentClient(_settings, _capture, _server, AppendLog);
        _relay.StatusChanged += status =>
        {
            lock (_stateLock)
            {
                _cloudOnline = status.Connected;
                _cloudStatusText = status.Message;
            }
        };

        _ipc = new HostIpcServer(HandleIpcCommand);
    }

    public void RunBlocking()
    {
        AppendLog("LanDesk 后台系统服务代理已启动（锁屏前即在线 · 默认管理员级全窗口控制）");
        _discovery.Start();
        _server.Start();
        _relay.Restart();
        _ipc.Start();

        _stopEvent.Wait();
    }

    private HostStatusSnapshot HandleIpcCommand(IpcCommandRequest req)
    {
        switch ((req.Action ?? "status").ToLowerInvariant())
        {
            case "disconnect":
                _server.DisconnectCurrentClient();
                break;
            case "refresh_online":
                _capture.RefreshDisplays();
                _discovery.TriggerImmediateBeacon();
                _relay.Restart();
                AppendLog("已触发重新同步在线状态与显示器列表");
                break;
            case "select_display":
                _capture.SetActiveDisplay(req.IntArg);
                break;
            case "toggle_privacy":
                _server.SetPrivacyScreen(!_server.IsPrivacyScreenActive);
                break;
            case "reload_settings":
                ReloadSettingsFromDisk();
                break;
            case "stop_agent":
                _stopEvent.Set();
                break;
        }

        lock (_stateLock)
        {
            var t = _lastTelemetry;
            bool connected = _server.HasActiveClient && t?.Connected == true;
            return new HostStatusSnapshot
            {
                AgentRunning = true,
                IsSystemService = DesktopSwitchHelper.IsRunningAsLocalSystem(),
                IsElevated = FirewallHelper.IsAdministrator(),
                CloudOnline = _cloudOnline,
                CloudStatusText = _cloudStatusText,
                HasActiveClient = connected,
                ClientName = connected ? (t?.ClientName ?? "") : "",
                Endpoint = connected ? (t?.ClientEndpoint ?? "") : "",
                CodecName = connected ? (t?.CodecName ?? "GPU 硬件待机") : "GPU 硬件待机",
                CaptureBackend = connected ? (t?.CaptureBackend ?? "DXGI 零拷贝") : "DXGI 零拷贝",
                Width = connected ? (t?.VideoWidth ?? 0) : 0,
                Height = connected ? (t?.VideoHeight ?? 0) : 0,
                Fps = connected ? (t?.Fps ?? 0) : 0,
                Mbps = connected ? (t?.BitrateMbps ?? 0) : 0,
                AudioEnabled = connected && (t?.AudioActive == true),
                PrivacyScreenActive = _server.IsPrivacyScreenActive,
                HostAudioMuted = _server.IsHostAudioMuted,
                DisplayModeMatched = _server.IsDisplayModeMatched,
                GpuName = _caps.GpuName,
                MaxRefreshHz = _caps.MaxRefreshHz,
                HasVirtualGamepad = _caps.HasVirtualGamepadDriver,
                HasVirtualDisplay = _caps.HasVirtualDisplayDriver,
                RecentLogs = _recentLogs.ToList()
            };
        }
    }

    private void ReloadSettingsFromDisk()
    {
        try
        {
            var fresh = HostSettings.LoadOrCreate();
            _settings.RequirePin = fresh.RequirePin;
            _settings.Pin = fresh.Pin;
            _settings.EnableAudio = fresh.EnableAudio;
            _settings.PreferHardwareOrH264 = fresh.PreferHardwareOrH264;
            _settings.DefaultMaxWidth = fresh.DefaultMaxWidth;
            _settings.DefaultFps = fresh.DefaultFps;
            _settings.DefaultBitrateKbps = fresh.DefaultBitrateKbps;
            _settings.MinimizeToTrayOnClose = fresh.MinimizeToTrayOnClose;
            _settings.PreventSleep = fresh.PreventSleep;
            _settings.AllowClipboardSync = fresh.AllowClipboardSync;
            _settings.AllowAssist = fresh.AllowAssist;
            _settings.AutoUnlockEnabled = fresh.AutoUnlockEnabled;
            _settings.AutoUnlockPasswordProtected = fresh.AutoUnlockPasswordProtected;
            _settings.FileTransferDirectory = fresh.FileTransferDirectory;
            _settings.Relay = fresh.Relay;

            SystemPerformanceHelper.SetPreventSleep(_settings.PreventSleep);
            AppendLog("已同步最新设置配置");
        }
        catch { }
    }

    private void AppendLog(string msg)
    {
        string line = msg.StartsWith('[') ? msg : $"[{DateTime.Now:HH:mm:ss}] {msg}";
        _recentLogs.Enqueue(line);
        while (_recentLogs.Count > 120) _recentLogs.TryDequeue(out _);
    }

    public void Dispose()
    {
        try { _ipc.Dispose(); } catch { }
        try { _relay.Dispose(); } catch { }
        try { _server.Dispose(); } catch { }
        try { _discovery.Dispose(); } catch { }
        try { _capture.Dispose(); } catch { }
        _stopEvent.Dispose();
    }
}
