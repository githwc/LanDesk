using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Forms;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Shapes;
using System.Windows.Threading;
using LanDesk.Core.Capture;
using LanDesk.Core.Client;
using LanDesk.Core.Network;
using LanDesk.Core.SystemUtils;
using Brush = System.Windows.Media.Brush;
using Color = System.Windows.Media.Color;

namespace LanDesk.Host;

public partial class MainWindow : Window
{
    private readonly HostSettings _settings;
    private readonly bool _usingSystemAgent;
    private readonly ScreenCaptureEngine? _capture;
    private readonly LanDiscoveryResponder? _discovery;
    private readonly RemoteHostServer? _server;
    private readonly RelayAgentClient? _relayAgent;
    private readonly PcPeerDiscoveryService _peerDiscovery;
    private readonly DispatcherTimer? _ipcPollTimer;
    private readonly DispatcherTimer _toastHideTimer;

    private RemotePeerInfo? _selectedRemotePeer;
    private string? _selectedRemotePeerKey;
    private byte[]? _lastRenderedPeerWallpaper;

    private NotifyIcon? _trayIcon;
    private bool _isLoadingUi = true;
    private bool _isReallyExiting;
    private bool _devicesGroupExpanded = true;
    private int _currentSettingsTabIndex;
    private string _primaryLanAddress = "127.0.0.1:21118";
    private string? _primaryIpv6;
    private bool _currentPrivacyActive;
    private int _lastIpcLogCount;

    public MainWindow(bool startMinimized = false)
    {
        InitializeComponent();

        _toastHideTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(2100) };
        _toastHideTimer.Tick += (_, _) =>
        {
            _toastHideTimer.Stop();
            HideToast();
        };

        _settings = HostSettings.LoadOrCreate();
        SystemPerformanceHelper.SetPreventSleep(_settings.PreventSleep);

        // One-time auto-enable boot auto-start (prefers LocalSystem Windows Service when elevated!)
        if (!_settings.AutoStartInitialized)
        {
            StartupHelper.SetAutoStart(true);
            _settings.AutoStartInitialized = true;
            _settings.Save();
        }

        // Check if LanDeskService (--agent) is already hosting TCP 21118 / Lock Screen in the background!
        var probe = HostIpcClient.SendCommand("status", timeoutMs: 300);
        _usingSystemAgent = probe?.AgentRunning == true;

        if (_usingSystemAgent)
        {
            _ipcPollTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(750) };
            _ipcPollTimer.Tick += (_, _) => PollSystemAgentStatus();
            _ipcPollTimer.Start();
        }
        else
        {
            _capture = new ScreenCaptureEngine();
            _server = new RemoteHostServer(_settings, _capture);
            _discovery = new LanDiscoveryResponder(_settings, _capture, AppendLog);
            _relayAgent = new RelayAgentClient(_settings, _capture, _server, AppendLog);

            _server.LogMessage += AppendLog;
            _server.TelemetryUpdated += OnTelemetryUpdated;
            _server.AssistApprovalHandler = HandleAssistApprovalAsync;
            _relayAgent.StatusChanged += OnOnlineServiceStatusChanged;
        }

        StateChanged += OnWindowStateChangedAdjustMargin;
        Loaded += (_, _) =>
        {
            string curVer = OtaUpdateService.GetCurrentAppVersion();
            TxtSideVersion.Text = $"LanDesk Host v{curVer}";
            var verParts = curVer.Split('.');
            TxtTopVerBadge.Text = verParts.Length >= 2 ? $"v{verParts[0]}.{verParts[1]}" : $"v{curVer}";
            LoadRealDesktopWallpaper();
            AnimateTabUnderline(TabGeneral, animate: false);
            AnimateEntrance(PageDeviceContent, PageDeviceSlide, 10.0);
            if (_usingSystemAgent && probe != null)
            {
                ApplyAgentSnapshot(probe);
            }
            _ = CheckOtaUpdateAsync(userInitiated: false);
        };

        SetupTrayIcon();
        LoadUiState();

        // Start PC-to-PC peer discovery (same-LAN broadcast/multicast + Cloud Online directory)
        _peerDiscovery = new PcPeerDiscoveryService(_settings);
        _peerDiscovery.PeersUpdated += OnRemotePeersUpdated;
        _peerDiscovery.Start();

        if (!_usingSystemAgent)
        {
            StartInProcessServices();
        }

        if (startMinimized)
        {
            Hide();
        }
    }

    // ==================== TRUE WINDOWS 11 NATIVE ROUNDED CORNERS ====================

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        try
        {
            var hwnd = new WindowInteropHelper(this).Handle;
            if (hwnd != IntPtr.Zero)
            {
                // DWMWA_WINDOW_CORNER_PREFERENCE (33) = DWMWCP_ROUND (2) -> authentic Windows 11 rounded corners + drop shadow!
                int preference = 2;
                DwmSetWindowAttribute(hwnd, 33, ref preference, sizeof(int));
            }
        }
        catch { }
    }

    private void OnWindowStateChangedAdjustMargin(object? sender, EventArgs e)
    {
        bool maximized = WindowState == WindowState.Maximized;
        RootChromeGrid.Margin = maximized ? new Thickness(7) : new Thickness(0);
        IconMaxRect.Visibility = maximized ? Visibility.Collapsed : Visibility.Visible;
        IconRestoreRect.Visibility = maximized ? Visibility.Visible : Visibility.Collapsed;
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    // ==================== FLOATING FROSTED TOAST NOTIFICATION ====================

    private void ShowToast(string message)
    {
        Dispatcher.BeginInvoke(() =>
        {
            TxtToastMsg.Text = message;
            _toastHideTimer.Stop();

            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            ToastHost.BeginAnimation(OpacityProperty, new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(180)) { EasingFunction = ease });
            ToastSlide.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(0.0, TimeSpan.FromMilliseconds(220))
            {
                EasingFunction = new BackEase { EasingMode = EasingMode.EaseOut, Amplitude = 0.25 }
            });

            _toastHideTimer.Start();
        });
    }

    private void HideToast()
    {
        var ease = new CubicEase { EasingMode = EasingMode.EaseIn };
        ToastHost.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, TimeSpan.FromMilliseconds(200)) { EasingFunction = ease });
        ToastSlide.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(14.0, TimeSpan.FromMilliseconds(200)) { EasingFunction = ease });
    }

    // ==================== HERO WALLPAPER HOVER ZOOM & NATIVE-DPI LOADER ====================

    private void HeroWallpaper_MouseEnter(object sender, System.Windows.Input.MouseEventArgs e)
    {
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        HeroWallpaperScale.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(1.028, TimeSpan.FromMilliseconds(420)) { EasingFunction = ease });
        HeroWallpaperScale.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(1.028, TimeSpan.FromMilliseconds(420)) { EasingFunction = ease });
    }

    private void HeroWallpaper_MouseLeave(object sender, System.Windows.Input.MouseEventArgs e)
    {
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        HeroWallpaperScale.BeginAnimation(ScaleTransform.ScaleXProperty, new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(360)) { EasingFunction = ease });
        HeroWallpaperScale.BeginAnimation(ScaleTransform.ScaleYProperty, new DoubleAnimation(1.0, TimeSpan.FromMilliseconds(360)) { EasingFunction = ease });
    }

    private void LoadRealDesktopWallpaper()
    {
        double dpiScale = 1.5;
        try { dpiScale = VisualTreeHelper.GetDpi(this).DpiScaleX; } catch { }
        int targetDecodeWidth = Math.Clamp((int)Math.Round(1000 * dpiScale), 1600, 2560);

        Task.Run(() =>
        {
            try
            {
                BitmapImage? bmp = null;

                // 1. Direct lossless decode from the PC's original wallpaper file (5K/4K PNG/JPG -> crisp DPI-matched decode, ZERO JPEG loss!)
                string? rawPath = WallpaperCapturer.ResolveWallpaperPath();
                if (!string.IsNullOrEmpty(rawPath) && File.Exists(rawPath))
                {
                    try
                    {
                        byte[] rawFile = ReadSharedFileBytes(rawPath);
                        if (rawFile.Length > 200)
                        {
                            using var msRaw = new MemoryStream(rawFile);
                            var direct = new BitmapImage();
                            direct.BeginInit();
                            direct.CacheOption = BitmapCacheOption.OnLoad;
                            direct.DecodePixelWidth = targetDecodeWidth;
                            direct.StreamSource = msRaw;
                            direct.EndInit();
                            direct.Freeze();
                            bmp = direct;
                        }
                    }
                    catch { }
                }

                // 2. Fallback to high-res 1600x900 q94 JPEG thumbnail if wallpaper format is exotic
                if (bmp == null)
                {
                    var bytes = WallpaperCapturer.GetWallpaperThumbnailJpeg(targetWidth: 1600, targetHeight: 900, quality: 94L);
                    if (bytes == null || bytes.Length < 200) return;

                    using var ms = new MemoryStream(bytes);
                    var fallback = new BitmapImage();
                    fallback.BeginInit();
                    fallback.CacheOption = BitmapCacheOption.OnLoad;
                    fallback.StreamSource = ms;
                    fallback.EndInit();
                    fallback.Freeze();
                    bmp = fallback;
                }

                Dispatcher.BeginInvoke(() =>
                {
                    ImgHeroWallpaper.Source = bmp;
                    ImgHeroWallpaper.Opacity = 0;
                    ImgHeroWallpaper.BeginAnimation(OpacityProperty, new DoubleAnimation(0, 1, TimeSpan.FromMilliseconds(280))
                    {
                        EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                    });
                });
            }
            catch { }
        });
    }

    private static byte[] ReadSharedFileBytes(string path)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        using var ms = new MemoryStream((int)Math.Min(fs.Length, 32 * 1024 * 1024));
        fs.CopyTo(ms);
        return ms.ToArray();
    }

    // ==================== ASSIST APPROVAL ====================

    private Task<AssistDecision> HandleAssistApprovalAsync(AssistRequest req, CancellationToken ct)
    {
        var tcs = new TaskCompletionSource<AssistDecision>();
        Dispatcher.BeginInvoke(() =>
        {
            try
            {
                var dlg = new AssistApprovalWindow(req);
                using var reg = ct.Register(() => Dispatcher.BeginInvoke(() => { try { dlg.Close(); } catch { } }));
                dlg.ShowDialog();
                tcs.TrySetResult(dlg.Result);
            }
            catch
            {
                tcs.TrySetResult(new AssistDecision(false));
            }
        });
        return tcs.Task;
    }

    // ==================== INITIAL UI STATE & SERVICES ====================

    private void LoadUiState()
    {
        _isLoadingUi = true;

        string pcName = Environment.MachineName;
        TxtSidePcName.Text = pcName;
        TxtDeviceTitle.Text = pcName;
        TxtDeviceIdDisplay.Text = _settings.DeviceId;

        bool autoStart = StartupHelper.IsAutoStartEnabled();
        ChkAutoStart.IsChecked = autoStart;

        bool noPin = !_settings.RequirePin;
        ChkHomeNoPin.IsChecked = noPin;
        ChkPageNoPin.IsChecked = noPin;

        ChkHomePreventSleep.IsChecked = _settings.PreventSleep;
        ChkPreventSleep.IsChecked = _settings.PreventSleep;
        ChkClipboard.IsChecked = _settings.AllowClipboardSync;
        ChkAudio.IsChecked = _settings.EnableAudio;
        ChkH264.IsChecked = _settings.PreferHardwareOrH264;
        ChkAutoUnlock.IsChecked = _settings.AutoUnlockEnabled;
        UpdateAutoUnlockUiStatus();
        CmbCloseAction.SelectedIndex = _settings.MinimizeToTrayOnClose ? 0 : 1;

        TxtFileRecvPath.Text = string.IsNullOrWhiteSpace(_settings.FileTransferDirectory)
            ? FileTransferEngine.DefaultReceiveFolder
            : _settings.FileTransferDirectory;

        UpdatePrivilegeBadges();
        UpdatePinDisplay(animateReveal: false);
        RefreshNetworkAndDisplays();

        _isLoadingUi = false;
    }

    private void UpdatePrivilegeBadges()
    {
        bool svcRunning = _usingSystemAgent || WindowsServiceHost.IsServiceRunning();
        bool isAdmin = svcRunning || FirewallHelper.IsAdministrator();

        if (svcRunning)
        {
            TxtTopStatus.Text = "系统服务在线 · 锁屏前可连";
            TxtPrivilegeCard.Text = "系统服务 · 锁屏可连";
            TxtPrivilegeCard.Foreground = new SolidColorBrush(Color.FromRgb(5, 150, 105));
            TxtAdminStatusBadge.Text = "SYSTEM 级已生效 ✓";
            TxtServiceAutoStartSub.Text = "系统后台服务 (LanDeskService) 运行中：重启电脑锁屏前即自动上线，手机可直接解锁";
        }
        else if (isAdmin)
        {
            TxtTopStatus.Text = "管理员模式已在线";
            TxtPrivilegeCard.Text = "管理员全窗口 ✓";
            TxtPrivilegeCard.Foreground = new SolidColorBrush(Color.FromRgb(5, 150, 105));
            TxtAdminStatusBadge.Text = "管理员模式已生效 ✓";
            TxtServiceAutoStartSub.Text = "开启后将自动注册 Windows 系统服务，支持电脑重启锁屏前用手机直接输入密码解锁";
        }
        else
        {
            TxtTopStatus.Text = "已在线（标准权限）";
            TxtPrivilegeCard.Text = "标准权限";
            TxtPrivilegeCard.Foreground = new SolidColorBrush(Color.FromRgb(217, 119, 6));
            TxtAdminStatusBadge.Text = "请用安装程序安装服务";
        }
    }

    private void StartInProcessServices()
    {
        try
        {
            _server!.Start();
            _discovery!.Start();
            _relayAgent!.Restart();
            AppendLog($"[{DateTime.Now:HH:mm:ss}] LanDesk v6.3.0 已启动 | 主机: {Environment.MachineName} | 权限: {(FirewallHelper.IsAdministrator() ? "管理员(全窗口)" : "标准")}");
        }
        catch (Exception ex)
        {
            AppendLog($"[{DateTime.Now:HH:mm:ss}] 启动服务失败: {ex.Message}");
            System.Windows.MessageBox.Show(
                $"启动远程服务失败：\n{ex.Message}\n\n请检查端口 {_settings.TcpPort} 是否被占用。",
                "LanDesk 启动失败",
                MessageBoxButton.OK,
                MessageBoxImage.Error);
        }
    }

    private void PollSystemAgentStatus()
    {
        Task.Run(() =>
        {
            var snap = HostIpcClient.SendCommand("status", timeoutMs: 350);
            if (snap != null)
            {
                Dispatcher.BeginInvoke(() => ApplyAgentSnapshot(snap));
            }
        });
    }

    private void ApplyAgentSnapshot(HostStatusSnapshot snap)
    {
        UpdateStreamTelemetryUi(
            connected: snap.HasActiveClient,
            clientName: snap.ClientName,
            codecName: snap.CodecName,
            captureBackend: snap.CaptureBackend,
            videoW: snap.Width,
            videoH: snap.Height,
            fps: snap.Fps,
            mbps: snap.Mbps,
            audioActive: snap.AudioEnabled,
            privacyActive: snap.PrivacyScreenActive,
            hostMuted: snap.HostAudioMuted,
            displayMatched: snap.DisplayModeMatched);

        TxtOnlineChannelHint.Text = snap.CloudOnline
            ? "全网在线已就绪 · 同网直连，5G 自动 IPv6/P2P"
            : $"本地直连已就绪 · {snap.CloudStatusText}";

        if (snap.RecentLogs.Count > 0 && snap.RecentLogs.Count != _lastIpcLogCount)
        {
            _lastIpcLogCount = snap.RecentLogs.Count;
            TxtLog.Text = string.Join(Environment.NewLine, snap.RecentLogs) + Environment.NewLine;
            TxtLog.ScrollToEnd();
        }
    }

    // ==================== FLAGSHIP PAGE, TAB & STAGGERED CARD ANIMATIONS ====================

    private void Nav_Checked(object sender, RoutedEventArgs e)
    {
        if (PageDevice == null || PageSettings == null || PageRemotePeer == null) return;
        bool showDevice = NavDevice.IsChecked == true;
        bool showSettings = NavSettings.IsChecked == true;

        PageDevice.Visibility = showDevice ? Visibility.Visible : Visibility.Collapsed;
        PageSettings.Visibility = showSettings ? Visibility.Visible : Visibility.Collapsed;
        PageRemotePeer.Visibility = (!showDevice && !showSettings) ? Visibility.Visible : Visibility.Collapsed;

        if (showDevice)
        {
            _selectedRemotePeerKey = null;
            AnimateEntrance(PageDeviceContent, PageDeviceSlide, 10.0);
        }
        else if (showSettings)
        {
            _selectedRemotePeerKey = null;
            SettingsScrollViewer?.ScrollToTop();
            var (activeTab, activePanel, tabIdx) = GetActiveSettingsTab();
            _currentSettingsTabIndex = tabIdx;
            AnimateSettingsTabPanel(activePanel, direction: 0);
            Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
            {
                AnimateTabUnderline(activeTab, animate: false);
            });
        }
    }

    private (System.Windows.Controls.RadioButton tab, System.Windows.Controls.StackPanel panel, int index) GetActiveSettingsTab()
    {
        if (TabSecurity.IsChecked == true) return (TabSecurity, PanelSecurity, 1);
        if (TabPerformance.IsChecked == true) return (TabPerformance, PanelPerformance, 2);
        if (TabNetwork.IsChecked == true) return (TabNetwork, PanelNetwork, 3);
        return (TabGeneral, PanelGeneral, 0);
    }

    private void SettingsTab_Checked(object sender, RoutedEventArgs e)
    {
        if (PanelGeneral == null || sender is not System.Windows.Controls.RadioButton rb) return;

        int newIdx = rb == TabGeneral ? 0
            : rb == TabSecurity ? 1
            : rb == TabPerformance ? 2
            : 3;
        int dir = newIdx == _currentSettingsTabIndex ? 0 : (newIdx > _currentSettingsTabIndex ? 1 : -1);
        _currentSettingsTabIndex = newIdx;

        PanelGeneral.Visibility = newIdx == 0 ? Visibility.Visible : Visibility.Collapsed;
        PanelSecurity.Visibility = newIdx == 1 ? Visibility.Visible : Visibility.Collapsed;
        PanelPerformance.Visibility = newIdx == 2 ? Visibility.Visible : Visibility.Collapsed;
        PanelNetwork.Visibility = newIdx == 3 ? Visibility.Visible : Visibility.Collapsed;

        SettingsScrollViewer?.ScrollToTop();
        AnimateTabUnderline(rb, animate: true);

        var activePanel = newIdx switch
        {
            1 => PanelSecurity,
            2 => PanelPerformance,
            3 => PanelNetwork,
            _ => PanelGeneral
        };
        AnimateSettingsTabPanel(activePanel, dir);
    }

    private void AnimateTabUnderline(System.Windows.Controls.RadioButton targetTab, bool animate)
    {
        try
        {
            if (SettingsTabHeaders == null || targetTab == null) return;
            targetTab.UpdateLayout();
            var pt = targetTab.TransformToAncestor(SettingsTabHeaders).Transform(new System.Windows.Point(0, 0));
            double barW = Math.Max(24, targetTab.ActualWidth - 4);
            double targetX = pt.X + (targetTab.ActualWidth - barW) / 2.0;

            if (!animate)
            {
                TabUnderlineBar.BeginAnimation(WidthProperty, null);
                TabUnderlineSlide.BeginAnimation(TranslateTransform.XProperty, null);
                TabUnderlineBar.Width = barW;
                TabUnderlineSlide.X = targetX;
            }
            else
            {
                var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
                TabUnderlineBar.BeginAnimation(WidthProperty, new DoubleAnimation(barW, TimeSpan.FromMilliseconds(230)) { EasingFunction = ease });
                TabUnderlineSlide.BeginAnimation(TranslateTransform.XProperty, new DoubleAnimation(targetX, TimeSpan.FromMilliseconds(240)) { EasingFunction = ease });
            }
        }
        catch { }
    }

    private void AnimateSettingsTabPanel(System.Windows.Controls.StackPanel panel, int direction)
    {
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        SettingsTabBody.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(180)) { EasingFunction = ease });

        if (direction != 0)
        {
            SettingsTabSlide.Y = 0;
            SettingsTabSlide.BeginAnimation(TranslateTransform.YProperty, null);
            SettingsTabSlide.BeginAnimation(TranslateTransform.XProperty, new DoubleAnimation(direction * 18.0, 0.0, TimeSpan.FromMilliseconds(230)) { EasingFunction = ease });
        }
        else
        {
            SettingsTabSlide.X = 0;
            SettingsTabSlide.BeginAnimation(TranslateTransform.XProperty, null);
            SettingsTabSlide.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(10.0, 0.0, TimeSpan.FromMilliseconds(210)) { EasingFunction = ease });
        }

        // Subtle staggered card cascade inside the active secondary menu
        int cardIdx = 0;
        foreach (UIElement child in panel.Children)
        {
            if (child.Visibility != Visibility.Visible) continue;
            if (child is not Border card) continue;

            if (card.RenderTransform is not TranslateTransform tt)
            {
                tt = new TranslateTransform();
                card.RenderTransform = tt;
            }

            var delay = TimeSpan.FromMilliseconds(cardIdx * 24);
            card.Opacity = 0;
            tt.Y = 9;

            card.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(200))
            {
                BeginTime = delay,
                EasingFunction = ease
            });
            tt.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(9.0, 0.0, TimeSpan.FromMilliseconds(220))
            {
                BeginTime = delay,
                EasingFunction = ease
            });
            cardIdx++;
        }
    }

    private static void AnimateEntrance(UIElement element, TranslateTransform transform, double offsetY)
    {
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        element.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(200)) { EasingFunction = ease });
        transform.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(offsetY, 0.0, TimeSpan.FromMilliseconds(220)) { EasingFunction = ease });
    }

    private void BtnToggleMyDevices_Click(object sender, RoutedEventArgs e)
    {
        _devicesGroupExpanded = !_devicesGroupExpanded;
        var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
        ChevronRotate.BeginAnimation(RotateTransform.AngleProperty,
            new DoubleAnimation(_devicesGroupExpanded ? 0.0 : 180.0, TimeSpan.FromMilliseconds(200)) { EasingFunction = ease });

        if (_devicesGroupExpanded)
        {
            SideDevicesList.Visibility = Visibility.Visible;
            SideDevicesList.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(170)) { EasingFunction = ease });
        }
        else
        {
            SideDevicesList.Visibility = Visibility.Collapsed;
        }
    }

    private void BtnJumpPerfSettings_Click(object sender, RoutedEventArgs e)
    {
        NavSettings.IsChecked = true;
        TabPerformance.IsChecked = true;
    }

    private void BtnJumpNetSettings_Click(object sender, RoutedEventArgs e)
    {
        NavSettings.IsChecked = true;
        TabNetwork.IsChecked = true;
    }

    // ==================== SYSTEM TRAY & CLOSE LIFECYCLE ====================

    private void SetupTrayIcon()
    {
        Icon icon;
        try
        {
            var uri = new Uri("pack://application:,,,/Assets/app.ico");
            var streamInfo = System.Windows.Application.GetResourceStream(uri);
            icon = streamInfo != null ? new Icon(streamInfo.Stream) : SystemIcons.Application;
        }
        catch
        {
            icon = SystemIcons.Application;
        }

        var menu = new ContextMenuStrip();
        menu.Items.Add("打开 LanDesk 主界面", null, (_, _) => ShowMainWindow());
        menu.Items.Add("刷新在线状态", null, (_, _) => RefreshOnlineState());
        menu.Items.Add("开启/关闭隐私防窥屏", null, (_, _) => TogglePrivacyScreenFromTray());
        menu.Items.Add("断开当前连接", null, (_, _) => DisconnectActiveClient());
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(_usingSystemAgent ? "关闭桌面控制台（后台服务保持在线）" : "完全退出 LanDesk", null, (_, _) => ExitCompletely());

        _trayIcon = new NotifyIcon
        {
            Icon = icon,
            Text = $"LanDesk · {Environment.MachineName} 在线",
            Visible = true,
            ContextMenuStrip = menu
        };
        _trayIcon.DoubleClick += (_, _) => ShowMainWindow();
    }

    private void TogglePrivacyScreenFromTray()
    {
        if (_usingSystemAgent)
        {
            Task.Run(() => HostIpcClient.SendCommand("toggle_privacy"));
            ShowToast(_currentPrivacyActive ? "已请求关闭隐私防窥屏" : "已请求开启隐私防窥屏");
        }
        else if (_server != null)
        {
            bool next = !_server.IsPrivacyScreenActive;
            _server.SetPrivacyScreen(next);
            ShowToast(next ? "已开启被控端隐私防窥屏" : "已关闭隐私防窥屏");
        }
    }

    private void ShowMainWindow()
    {
        Dispatcher.Invoke(() =>
        {
            Show();
            WindowState = WindowState.Normal;
            Activate();
        });
    }

    private void ExitCompletely()
    {
        _isReallyExiting = true;
        Dispatcher.Invoke(() =>
        {
            Close();
            System.Windows.Application.Current.Shutdown();
        });
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_isReallyExiting && _settings.MinimizeToTrayOnClose)
        {
            e.Cancel = true;
            Hide();
            _trayIcon?.ShowBalloonTip(
                1800,
                "LanDesk 已在后台保持在线",
                "电脑保持可连接状态，随时打开手机即可远程控制。",
                ToolTipIcon.Info);
            return;
        }

        _toastHideTimer.Stop();
        _ipcPollTimer?.Stop();
        _peerDiscovery?.Dispose();
        _relayAgent?.Dispose();
        _discovery?.Dispose();
        _server?.Dispose();
        _capture?.Dispose();
        if (_trayIcon != null)
        {
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            _trayIcon = null;
        }
        base.OnClosing(e);
    }

    // ==================== TELEMETRY, NETWORK & HARDWARE REFRESH ====================

    private void UpdatePinDisplay(bool animateReveal = true)
    {
        string p = _settings.Pin;
        TxtPin.Text = p.Length == 6 ? $"{p[..3]} {p[3..]}" : p;
        bool show = _settings.RequirePin;
        PinOptionalBox.Visibility = show ? Visibility.Visible : Visibility.Collapsed;

        if (show && animateReveal)
        {
            var ease = new CubicEase { EasingMode = EasingMode.EaseOut };
            if (PinOptionalBox.RenderTransform is not TranslateTransform tt)
            {
                tt = new TranslateTransform();
                PinOptionalBox.RenderTransform = tt;
            }
            PinOptionalBox.BeginAnimation(OpacityProperty, new DoubleAnimation(0.0, 1.0, TimeSpan.FromMilliseconds(210)) { EasingFunction = ease });
            tt.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(-8.0, 0.0, TimeSpan.FromMilliseconds(220)) { EasingFunction = ease });
        }
    }

    private void RefreshOnlineState(bool showToast = false)
    {
        Dispatcher.Invoke(() =>
        {
            RefreshIconRotate.BeginAnimation(RotateTransform.AngleProperty,
                new DoubleAnimation(0, 360, TimeSpan.FromMilliseconds(520))
                {
                    EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
                });
            RefreshNetworkAndDisplays();
            LoadRealDesktopWallpaper();
            _peerDiscovery?.TriggerImmediateRefresh();
            if (_usingSystemAgent)
            {
                Task.Run(() => HostIpcClient.SendCommand("refresh_online"));
            }
            else
            {
                _discovery?.TriggerImmediateBeacon();
                _relayAgent?.Restart();
                AppendLog($"[{DateTime.Now:HH:mm:ss}] 已刷新本机在线状态、壁纸与显卡/网络配置");
            }

            if (showToast)
            {
                ShowToast("已刷新在线状态、壁纸与网络通道");
            }
        });
    }

    private void RefreshNetworkAndDisplays()
    {
        var ifaces = NetworkHelper.GetActiveLanInterfaces();
        var primary = ifaces.FirstOrDefault(i => !i.IsVirtual) ?? ifaces.FirstOrDefault();
        var virtuals = ifaces.Where(i => i.IsVirtual).ToList();

        string primaryIp = primary?.IpAddress.ToString() ?? "127.0.0.1";
        string primaryName = primary?.AdapterName ?? "默认网卡";
        _primaryLanAddress = _settings.TcpPort == 21118 ? primaryIp : $"{primaryIp}:{_settings.TcpPort}";
        TxtAddressPill.Text = _primaryLanAddress;

        // Public IPv6 & 5G P2P Direct Readiness
        var globalV6s = NetworkHelper.GetGlobalIpv6Addresses();
        _primaryIpv6 = globalV6s.FirstOrDefault();
        if (globalV6s.Count > 0)
        {
            TxtIpv6Pill.Text = "IPv6 + P2P 满速";
            SideFootStatusTxt.Text = "IPv6 + P2P 满速就绪";
            TxtIpv6List.Text = string.Join("  |  ", globalV6s.Take(2));
            BtnCopyIpv6List.IsEnabled = true;
            BtnCopyIpv6List.Opacity = 1.0;
        }
        else
        {
            TxtIpv6Pill.Text = "5G P2P 打洞就绪";
            SideFootStatusTxt.Text = "5G P2P 打洞直连就绪";
            TxtIpv6List.Text = "当前网络未分配公网 IPv6，5G/异网连接将自动启用 UDP NAT 打洞直连，无中继限速";
            BtnCopyIpv6List.IsEnabled = false;
            BtnCopyIpv6List.Opacity = 0.55;
        }

        if (virtuals.Count > 0)
        {
            string vNames = string.Join(" / ", virtuals.Select(v => $"{v.AdapterName}({v.IpAddress})"));
            TxtProxyBypassStatus.Text = $"已智能旁路虚拟/代理网卡，物理网卡直出 ({primaryIp})";
            TxtProxyBypassDetail.Text = $"检测到虚拟网卡: {vNames}。本地高速直连已自动绑定至 {primaryName} ({primaryIp})，不受代理影响。";
        }
        else
        {
            TxtProxyBypassStatus.Text = $"物理高速直连通道正常 ({primaryName} · {primaryIp})";
            TxtProxyBypassDetail.Text = $"本地双栈端口 {_settings.TcpPort} 正常，同网自动极速直连，5G/异网自动启用 IPv6 / UDP P2P 打洞。";
        }

        AdaptersPanel.Children.Clear();
        foreach (var iface in ifaces)
        {
            var card = new Border
            {
                Background = new SolidColorBrush(Color.FromRgb(248, 250, 252)),
                BorderBrush = new SolidColorBrush(Color.FromRgb(234, 239, 245)),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(10),
                Padding = new Thickness(14, 10, 14, 10),
                Margin = new Thickness(0, 0, 0, 8)
            };
            var grid = new Grid();
            var leftRow = new StackPanel { Orientation = System.Windows.Controls.Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };

            // Clean dot badge instead of raw emoji
            var dotBox = new Border
            {
                Width = 28,
                Height = 28,
                CornerRadius = new CornerRadius(8),
                Background = new SolidColorBrush(iface.IsVirtual ? Color.FromRgb(255, 251, 235) : Color.FromRgb(239, 246, 255)),
                Margin = new Thickness(0, 0, 11, 0),
                VerticalAlignment = VerticalAlignment.Center
            };
            dotBox.Child = new Ellipse
            {
                Width = 8,
                Height = 8,
                Fill = new SolidColorBrush(iface.IsVirtual ? Color.FromRgb(217, 119, 6) : Color.FromRgb(37, 99, 235))
            };
            leftRow.Children.Add(dotBox);

            var left = new StackPanel();
            left.Children.Add(new TextBlock
            {
                Text = $"{iface.AdapterName}  ·  {iface.IpAddress}",
                FontSize = 13,
                FontWeight = FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Color.FromRgb(20, 24, 32))
            });
            left.Children.Add(new TextBlock
            {
                Text = string.IsNullOrEmpty(iface.MacAddress)
                    ? $"广播地址: {iface.BroadcastAddress}   子网掩码: {iface.SubnetMask}"
                    : $"MAC: {iface.MacAddress} (支持 WOL)   广播: {iface.BroadcastAddress}",
                FontSize = 11.5,
                Foreground = new SolidColorBrush(Color.FromRgb(136, 147, 164)),
                Margin = new Thickness(0, 2, 0, 0)
            });
            leftRow.Children.Add(left);
            grid.Children.Add(leftRow);

            var badge = new Border
            {
                HorizontalAlignment = System.Windows.HorizontalAlignment.Right,
                VerticalAlignment = VerticalAlignment.Center,
                CornerRadius = new CornerRadius(7),
                BorderThickness = new Thickness(1),
                BorderBrush = new SolidColorBrush(iface.IsVirtual ? Color.FromRgb(253, 230, 138) : Color.FromRgb(167, 243, 208)),
                Padding = new Thickness(9, 3.5, 9, 3.5),
                Background = new SolidColorBrush(iface.IsVirtual ? Color.FromRgb(255, 251, 235) : Color.FromRgb(236, 253, 245))
            };
            badge.Child = new TextBlock
            {
                Text = iface.IsVirtual ? "虚拟/代理 (已旁路)" : "物理直连 ✓",
                FontSize = 11,
                FontWeight = FontWeights.SemiBold,
                Foreground = new SolidColorBrush(iface.IsVirtual ? Color.FromRgb(217, 119, 6) : Color.FromRgb(5, 150, 105))
            };
            grid.Children.Add(badge);
            card.Child = grid;
            AdaptersPanel.Children.Add(card);
        }

        // Probe monitors & GPU hardware capabilities
        List<LanDesk.Core.Protocol.DisplayInfoDto> displays;
        if (_capture != null)
        {
            displays = _capture.RefreshDisplays();
        }
        else
        {
            using var tmpCap = new ScreenCaptureEngine();
            displays = tmpCap.RefreshDisplays();
        }

        MonitorsPanel.Children.Clear();
        foreach (var d in displays)
        {
            var mCard = new Border
            {
                Width = 216,
                Background = new SolidColorBrush(d.IsPrimary ? Color.FromRgb(245, 249, 255) : Color.FromRgb(248, 250, 252)),
                BorderBrush = new SolidColorBrush(d.IsPrimary ? Color.FromRgb(147, 197, 253) : Color.FromRgb(230, 235, 242)),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(11),
                Padding = new Thickness(14, 12, 14, 12),
                Margin = new Thickness(0, 0, 10, 10)
            };
            var sp = new StackPanel();

            var topHeader = new Grid();
            var nameRow = new StackPanel { Orientation = System.Windows.Controls.Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            nameRow.Children.Add(new System.Windows.Shapes.Path
            {
                Data = Geometry.Parse("M1.5,2.5 H12.5 V9.5 H1.5 Z M4.5,12 H9.5 M7,9.5 V12"),
                Stroke = new SolidColorBrush(d.IsPrimary ? Color.FromRgb(37, 99, 235) : Color.FromRgb(100, 116, 139)),
                StrokeThickness = 1.35,
                Width = 14,
                Height = 13,
                Stretch = Stretch.Uniform,
                Margin = new Thickness(0, 0, 7, 0)
            });
            nameRow.Children.Add(new TextBlock
            {
                Text = d.Name,
                FontSize = 12.5,
                FontWeight = FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Color.FromRgb(20, 24, 32)),
                TextTrimming = TextTrimming.CharacterEllipsis,
                MaxWidth = 118
            });
            topHeader.Children.Add(nameRow);

            if (d.IsPrimary)
            {
                var primaryTag = new Border
                {
                    Background = new SolidColorBrush(Color.FromRgb(219, 234, 254)),
                    CornerRadius = new CornerRadius(5),
                    Padding = new Thickness(6, 1.5, 6, 1.5),
                    HorizontalAlignment = System.Windows.HorizontalAlignment.Right,
                    VerticalAlignment = VerticalAlignment.Center
                };
                primaryTag.Child = new TextBlock
                {
                    Text = "主屏",
                    FontSize = 10.5,
                    FontWeight = FontWeights.Bold,
                    Foreground = new SolidColorBrush(Color.FromRgb(37, 99, 235))
                };
                topHeader.Children.Add(primaryTag);
            }
            sp.Children.Add(topHeader);

            sp.Children.Add(new TextBlock
            {
                Text = $"{d.Width} × {d.Height}",
                FontSize = 16.5,
                FontWeight = FontWeights.Bold,
                FontFamily = new System.Windows.Media.FontFamily("Consolas"),
                Foreground = new SolidColorBrush(Color.FromRgb(37, 99, 235)),
                Margin = new Thickness(0, 8, 0, 2)
            });
            sp.Children.Add(new TextBlock
            {
                Text = $"桌面坐标 ({d.Left}, {d.Top})",
                FontSize = 11,
                Foreground = new SolidColorBrush(Color.FromRgb(136, 147, 164))
            });
            mCard.Child = sp;
            MonitorsPanel.Children.Add(mCard);
        }

        var caps = HardwareCapabilityProbe.Probe(displays);
        bool hasAmf = LanDesk.Core.Codecs.NativeAmfVideoEncoder.IsAvailable();
        string engineTag = hasAmf ? "AMD Native AMF 双线程异步 VBR" : "GPU 硬件零拷贝";
        TxtHeroGpuBadge.Text = $"{caps.GpuName} · {caps.MaxMonitorWidth}×{caps.MaxMonitorHeight} @{caps.MaxRefreshHz}Hz · {engineTag}";
        TxtLiveCodec.Text = hasAmf ? "AMF 零拷贝" : "GPU 硬编";
        TxtHwCapsSummary.Text = $"显卡: {caps.GpuName} · 最高 {caps.MaxMonitorWidth}×{caps.MaxMonitorHeight} @{caps.MaxRefreshHz}Hz · 可用帧率档位: {string.Join("/", caps.SupportedFpsTiers)}fps";

        // Async VCN / AMDRSServ diagnostic hint for AMD Radeon users
        if (hasAmf)
        {
            Task.Run(() =>
            {
                bool amdrsRunning = false;
                try { amdrsRunning = Process.GetProcessesByName("AMDRSServ").Length > 0; } catch { }
                Dispatcher.BeginInvoke(() =>
                {
                    TxtVcnStatusHint.Text = amdrsRunning
                        ? "双线程异步管线与 WDDM 最高 GPU 优先级已启用（2K 稳定 120/144fps）。检测到 AMD 驱动录制服务 AMDRSServ 运行中，如需 4K 满帧建议关闭 Adrenalin 即时回放释放双 VCN 引擎"
                        : "已启用 DXGI+AMF 采集/排水双线程解耦、WDDM 最高 GPU 优先级与 4K 双 VCN 编码，稳定满帧输出 120/144fps";
                });
            });
        }

        void PopulateBadges(WrapPanel target)
        {
            target.Children.Clear();
            void addBadge(string text, bool ok, string? tooltip = null)
            {
                var b = new Border
                {
                    Background = new SolidColorBrush(ok ? Color.FromRgb(240, 253, 249) : Color.FromRgb(246, 248, 252)),
                    BorderBrush = new SolidColorBrush(ok ? Color.FromRgb(167, 243, 208) : Color.FromRgb(226, 232, 240)),
                    BorderThickness = new Thickness(1),
                    CornerRadius = new CornerRadius(8),
                    Padding = new Thickness(9, 4.5, 10, 4.5),
                    Margin = new Thickness(0, 0, 8, 7),
                    ToolTip = tooltip
                };
                var row = new StackPanel { Orientation = System.Windows.Controls.Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
                row.Children.Add(new Ellipse
                {
                    Width = 6,
                    Height = 6,
                    Fill = new SolidColorBrush(ok ? Color.FromRgb(16, 185, 129) : Color.FromRgb(148, 163, 184)),
                    Margin = new Thickness(0, 0, 6, 0),
                    VerticalAlignment = VerticalAlignment.Center
                });
                row.Children.Add(new TextBlock
                {
                    Text = text,
                    FontSize = 11.5,
                    FontWeight = FontWeights.Medium,
                    Foreground = new SolidColorBrush(ok ? Color.FromRgb(4, 120, 87) : Color.FromRgb(100, 116, 139))
                });
                b.Child = row;
                target.Children.Add(b);
            }

            addBadge(hasAmf ? "AMD Native AMF 双线程 120/144fps" : "GPU 硬件加速零拷贝", true, "DXGI 零拷贝着色器 + 双线程异步硬件编码管线");
            addBadge(globalV6s.Count > 0 ? "5G 公网 IPv6 + P2P 满速直连" : "5G 异网 UDP P2P 打洞直连", true, "跨网优先尝试 IPv6 与 UDP NAT 打洞，无服务器带宽瓶颈");
            addBadge("无黑屏隐私防窥", true, "开启后本机显示防窥遮罩，手机端画面不受影响");
            addBadge(caps.HasVirtualAudioDevice ? "虚拟声卡无感静音" : "本地静音控制", true);
            addBadge(!string.IsNullOrEmpty(caps.MacAddress) ? $"WOL 远程开机 ({caps.MacAddress})" : "远程电源管理", !string.IsNullOrEmpty(caps.MacAddress));
            addBadge(caps.HasVirtualGamepadDriver ? "ViGEm Xbox 360 手柄" : "键鼠映射手柄", caps.HasVirtualGamepadDriver);
            addBadge(caps.HasVirtualDisplayDriver ? $"虚拟显示器 ({caps.VirtualDisplayDrivers.Count})" : "物理显示器", caps.HasVirtualDisplayDriver);
            addBadge(caps.Supports4K ? "4K 超清输出" : $"{caps.MaxMonitorWidth}p 输出", caps.Supports4K);
            addBadge("双向断点续传", true);
        }

        PopulateBadges(HomeBadgesPanel);
        PopulateBadges(HwBadgesPanel);
    }

    private void OnOnlineServiceStatusChanged(RelayAgentStatus status)
    {
        Dispatcher.BeginInvoke(() =>
        {
            TxtOnlineChannelHint.Text = status.Connected
                ? "全网在线已就绪 · 同网直连，5G 自动 IPv6/P2P"
                : "本地直连已就绪 · 后台自动监测远程服务";
        });
    }

    private void OnTelemetryUpdated(SessionTelemetry t)
    {
        Dispatcher.BeginInvoke(() => UpdateStreamTelemetryUi(
            t.Connected, t.ClientName, t.CodecName, t.CaptureBackend, t.VideoWidth, t.VideoHeight, t.Fps, t.BitrateMbps, t.AudioActive,
            t.PrivacyScreenActive, t.HostAudioMuted, t.DisplayModeMatched));
    }

    private void UpdateStreamTelemetryUi(
        bool connected, string clientName, string codecName, string captureBackend,
        int videoW, int videoH, double fps, double mbps, bool audioActive,
        bool privacyActive = false, bool hostMuted = false, bool displayMatched = false)
    {
        _currentPrivacyActive = privacyActive;

        if (connected)
        {
            DeviceStatusPill.Background = (Brush)FindResource("UuBlueSoft");
            DeviceStatusDot.Fill = (Brush)FindResource("UuBlue");
            TxtDeviceStatusBadge.Text = privacyActive ? "防窥串流中" : "串流中";
            TxtDeviceStatusBadge.Foreground = (Brush)FindResource("UuBlue");

            TopStatusPill.Background = (Brush)FindResource("UuBlueSoft");
            TopStatusDot.Fill = (Brush)FindResource("UuBlue");
            TopStatusPulseRing.Fill = (Brush)FindResource("UuBlue");
            TxtTopStatus.Text = $"已连接 {clientName} · {fps:0} FPS{(privacyActive ? " · 防窥中" : "")}";
            TxtTopStatus.Foreground = (Brush)FindResource("UuBlue");

            TxtHeroHeadline.Text = $"正在远程控制中：{clientName}";
            var statusTags = new List<string>
            {
                $"{videoW}×{videoH}",
                captureBackend,
                hostMuted ? "被控端已静音" : (audioActive ? "声音同步中" : "静音")
            };
            if (privacyActive) statusTags.Add("隐私防窥已开启");
            if (displayMatched) statusTags.Add("已匹配手机分辨率");
            TxtHeroSubline.Text = string.Join(" · ", statusTags);

            HeroLiveFpsPill.Visibility = Visibility.Visible;
            TxtHeroLiveFps.Text = $"{fps:0.0} FPS · {mbps:0.1} Mbps";
            BtnHeroPrivacy.Visibility = Visibility.Visible;
            TxtHeroPrivacyBtn.Text = privacyActive ? "关闭防窥屏" : "开启隐私防窥";
            BtnHeroDisconnect.Visibility = Visibility.Visible;

            SideOnlineDot.Fill = (Brush)FindResource("UuBlue");
            TxtClientName.Text = clientName;
            TxtLiveFps.Text = $"{fps:0.0} FPS · {mbps:0.1}M";
            TxtLiveCodec.Text = codecName;
            if (_trayIcon != null) _trayIcon.Text = $"LanDesk · 正在串流 {clientName} ({fps:0} FPS)";
        }
        else
        {
            DeviceStatusPill.Background = new SolidColorBrush(Color.FromRgb(20, 24, 32));
            DeviceStatusDot.Fill = new SolidColorBrush(Color.FromRgb(34, 197, 94));
            TxtDeviceStatusBadge.Text = "在线";
            TxtDeviceStatusBadge.Foreground = System.Windows.Media.Brushes.White;

            TopStatusPill.Background = (Brush)FindResource("UuGreenSoft");
            TopStatusDot.Fill = (Brush)FindResource("UuGreen");
            TopStatusPulseRing.Fill = (Brush)FindResource("UuGreen");
            UpdatePrivilegeBadges();

            TxtHeroHeadline.Text = "开机即在线，手机打开 LanDesk 即可一键进入桌面";
            TxtHeroSubline.Text = "同网络极速直连 · 5G/异网 IPv6 + P2P 打洞满速直连 · 锁屏前可远程解锁";
            HeroLiveFpsPill.Visibility = Visibility.Collapsed;
            BtnHeroPrivacy.Visibility = Visibility.Collapsed;
            BtnHeroDisconnect.Visibility = Visibility.Collapsed;

            SideOnlineDot.Fill = (Brush)FindResource("UuGreen");
            TxtClientName.Text = "等待手机连接";
            TxtLiveFps.Text = "-- FPS";
            TxtLiveCodec.Text = LanDesk.Core.Codecs.NativeAmfVideoEncoder.IsAvailable()
                ? "AMF 零拷贝 (待机)"
                : (_settings.PreferHardwareOrH264 ? "GPU 硬件待机" : "JPEG 待机");
            if (_trayIcon != null) _trayIcon.Text = $"LanDesk · {Environment.MachineName} 在线";
        }
    }

    private void AppendLog(string line)
    {
        Dispatcher.BeginInvoke(() =>
        {
            TxtLog.AppendText(line + Environment.NewLine);
            if (TxtLog.Text.Length > 12000)
                TxtLog.Text = TxtLog.Text[^8000..];
            TxtLog.ScrollToEnd();
        });
    }

    private void NotifyAgentSettingsReload()
    {
        if (_usingSystemAgent)
        {
            Task.Run(() => HostIpcClient.SendCommand("reload_settings"));
        }
    }

    private void DisconnectActiveClient()
    {
        if (_usingSystemAgent)
            Task.Run(() => HostIpcClient.SendCommand("disconnect"));
        else
            _server?.DisconnectCurrentClient();
        ShowToast("已断开当前远程连接");
    }

    // ==================== EVENT HANDLERS ====================

    private void BtnMinimize_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void BtnMaximize_Click(object sender, RoutedEventArgs e)
    {
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;
    }

    private void BtnClose_Click(object sender, RoutedEventArgs e) => Close();

    private void BtnRefreshOnline_Click(object sender, RoutedEventArgs e) => RefreshOnlineState(showToast: true);

    private void BtnDisconnect_Click(object sender, RoutedEventArgs e) => DisconnectActiveClient();

    private void BtnHeroPrivacy_Click(object sender, RoutedEventArgs e) => TogglePrivacyScreenFromTray();

    private void BtnCopyAddress_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            System.Windows.Clipboard.SetText(_primaryLanAddress);
            ShowToast($"已复制局域网直连地址：{_primaryLanAddress}");
        }
        catch { }
    }

    private void BtnCopyIpv6_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_primaryIpv6))
        {
            try
            {
                string addr = $"[{_primaryIpv6}]:{_settings.TcpPort}";
                System.Windows.Clipboard.SetText(addr);
                ShowToast("已复制公网 IPv6 直连地址");
            }
            catch { }
        }
        else
        {
            ShowToast("5G/异网将自动启用 UDP NAT 打洞直连");
            BtnJumpNetSettings_Click(sender, e);
        }
    }

    private void BtnCopyIpv6List_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_primaryIpv6)) return;
        try
        {
            System.Windows.Clipboard.SetText($"[{_primaryIpv6}]:{_settings.TcpPort}");
            ShowToast("已复制本机公网 IPv6 直连地址");
        }
        catch { }
    }

    private void BtnCopyDeviceId_Click(object sender, RoutedEventArgs e)
    {
        try { System.Windows.Clipboard.SetText(_settings.DeviceId); } catch { }
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已复制本机设备识别码: {_settings.DeviceId}");
        ShowToast($"已复制本机设备识别码：{_settings.DeviceId}");
    }

    private void ChkNoPin_Changed(object sender, RoutedEventArgs e)
    {
        if (_isLoadingUi) return;
        bool noPin = (sender == ChkHomeNoPin ? ChkHomeNoPin.IsChecked : ChkPageNoPin.IsChecked) ?? true;
        _isLoadingUi = true;
        ChkHomeNoPin.IsChecked = noPin;
        ChkPageNoPin.IsChecked = noPin;
        _isLoadingUi = false;

        _settings.RequirePin = !noPin;
        _settings.Save();
        UpdatePinDisplay(animateReveal: true);
        NotifyAgentSettingsReload();
        _discovery?.TriggerImmediateBeacon();
        _relayAgent?.Restart();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已切换连接验证: {(noPin ? "免密一键连接" : "6位安全密码保护")}");
        ShowToast(noPin ? "已开启个人免密一键直连" : "已开启 6 位安全密码验证");
    }

    private void ChkPreventSleep_Changed(object sender, RoutedEventArgs e)
    {
        if (_isLoadingUi) return;
        bool prevent = (sender == ChkHomePreventSleep ? ChkHomePreventSleep.IsChecked : ChkPreventSleep.IsChecked) ?? true;
        _isLoadingUi = true;
        ChkHomePreventSleep.IsChecked = prevent;
        ChkPreventSleep.IsChecked = prevent;
        _isLoadingUi = false;

        _settings.PreventSleep = prevent;
        _settings.Save();
        SystemPerformanceHelper.SetPreventSleep(prevent);
        NotifyAgentSettingsReload();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 防止电脑休眠已{(prevent ? "开启" : "关闭")}");
        ShowToast(prevent ? "已开启防止电脑休眠" : "已关闭防止电脑休眠");
    }

    private void ChkSetting_Changed(object sender, RoutedEventArgs e)
    {
        if (_isLoadingUi) return;
        _settings.EnableAudio = ChkAudio.IsChecked ?? true;
        _settings.PreferHardwareOrH264 = ChkH264.IsChecked ?? true;
        _settings.AllowClipboardSync = ChkClipboard.IsChecked ?? true;
        _settings.Save();
        NotifyAgentSettingsReload();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 设置已保存 (GPU硬编={_settings.PreferHardwareOrH264}, 声音={_settings.EnableAudio}, 剪贴板={_settings.AllowClipboardSync})");
        ShowToast("配置已实时生效并保存");
    }

    private void CmbCloseAction_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (_isLoadingUi) return;
        _settings.MinimizeToTrayOnClose = CmbCloseAction.SelectedIndex == 0;
        _settings.Save();
        ShowToast(_settings.MinimizeToTrayOnClose ? "关闭窗口时将隐藏至系统托盘" : "关闭窗口时将退出主界面");
    }

    private void ChkAutoStart_Changed(object sender, RoutedEventArgs e)
    {
        if (_isLoadingUi) return;
        bool enable = ChkAutoStart.IsChecked ?? false;
        Task.Run(() =>
        {
            StartupHelper.SetAutoStart(enable);
            Dispatcher.BeginInvoke(() =>
            {
                UpdatePrivilegeBadges();
                AppendLog($"[{DateTime.Now:HH:mm:ss}] 开机自动启动（含锁屏前系统服务）已{(enable ? "开启" : "关闭")}");
                ShowToast(enable ? "已开启开机自动启动" : "已关闭开机自动启动");
            });
        });
    }

    private void BtnCopyPin_Click(object sender, RoutedEventArgs e)
    {
        try { System.Windows.Clipboard.SetText(_settings.Pin); } catch { }
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已复制 6 位连接密码");
        ShowToast("已复制 6 位安全连接密码");
    }

    private void UpdateAutoUnlockUiStatus()
    {
        bool hasPwd = _settings.HasAutoUnlockPassword;
        if (_settings.AutoUnlockEnabled && hasPwd)
        {
            TxtAutoUnlockStatus.Text = "✓ 已加密保存锁屏密码（DPAPI）· 手机远程连接锁屏电脑时将自动输入密码进桌面";
            TxtAutoUnlockStatus.Foreground = new SolidColorBrush(Color.FromRgb(5, 150, 105));
        }
        else if (hasPwd)
        {
            TxtAutoUnlockStatus.Text = "已加密保存锁屏密码，打开上方开关即可启用自动解锁";
            TxtAutoUnlockStatus.Foreground = new SolidColorBrush(Color.FromRgb(217, 119, 6));
        }
        else
        {
            TxtAutoUnlockStatus.Text = "未设置本机锁屏密码（可在此输入保存，或在手机端设置后自动同步）";
            TxtAutoUnlockStatus.Foreground = (Brush)FindResource("TextMuted");
        }
    }

    private void ChkAutoUnlock_Changed(object sender, RoutedEventArgs e)
    {
        if (_isLoadingUi) return;
        _settings.AutoUnlockEnabled = ChkAutoUnlock.IsChecked ?? false;
        _settings.Save();
        UpdateAutoUnlockUiStatus();
        NotifyAgentSettingsReload();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 开机/锁屏自动解锁已{(_settings.AutoUnlockEnabled ? "开启" : "关闭")}");
        ShowToast(_settings.AutoUnlockEnabled ? "已开启锁屏自动解锁" : "已关闭锁屏自动解锁");
    }

    private void BtnSaveAutoUnlockPwd_Click(object sender, RoutedEventArgs e)
    {
        string pwd = PwdAutoUnlock.Password;
        if (string.IsNullOrEmpty(pwd))
        {
            ShowToast("请先输入 Windows 锁屏 PIN 或登录密码");
            return;
        }
        _settings.SetAutoUnlockPassword(pwd);
        _settings.AutoUnlockEnabled = true;
        _settings.Save();
        PwdAutoUnlock.Clear();
        _isLoadingUi = true;
        ChkAutoUnlock.IsChecked = true;
        _isLoadingUi = false;
        UpdateAutoUnlockUiStatus();
        NotifyAgentSettingsReload();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已通过 Windows DPAPI 加密保存开机/锁屏自动解锁密码");
        ShowToast("已加密保存锁屏密码并开启自动解锁");
    }

    private void BtnClearAutoUnlockPwd_Click(object sender, RoutedEventArgs e)
    {
        _settings.SetAutoUnlockPassword(null);
        _settings.AutoUnlockEnabled = false;
        _settings.Save();
        PwdAutoUnlock.Clear();
        _isLoadingUi = true;
        ChkAutoUnlock.IsChecked = false;
        _isLoadingUi = false;
        UpdateAutoUnlockUiStatus();
        NotifyAgentSettingsReload();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已清除已保存的锁屏自动解锁密码");
        ShowToast("已清除保存的锁屏密码");
    }

    private void BtnRefreshPin_Click(object sender, RoutedEventArgs e)
    {
        _settings.Pin = HostSettings.GeneratePin();
        _settings.Save();
        UpdatePinDisplay(animateReveal: false);
        NotifyAgentSettingsReload();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已更换 6 位连接密码");
        ShowToast("已生成新的 6 位连接密码");
    }

    private void BtnFirewall_Click(object sender, RoutedEventArgs e)
    {
        bool ok = FirewallHelper.AddFirewallRulesElevated(_settings.TcpPort, _settings.DiscoveryPort);
        if (ok)
        {
            AppendLog($"[{DateTime.Now:HH:mm:ss}] Windows 防火墙放行成功");
            ShowToast("已成功放行 Windows 防火墙直连规则");
        }
    }

    private void BtnCopyLog_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (!string.IsNullOrWhiteSpace(TxtLog.Text))
            {
                System.Windows.Clipboard.SetText(TxtLog.Text);
                ShowToast("已复制实时诊断日志到剪贴板");
            }
            else
            {
                ShowToast("当前暂无可复制的日志");
            }
        }
        catch { }
    }

    private void BtnClearLog_Click(object sender, RoutedEventArgs e)
    {
        TxtLog.Clear();
        ShowToast("已清空诊断日志");
    }

    private void BtnExtendDisplay_Click(object sender, RoutedEventArgs e)
    {
        HardwareCapabilityProbe.SwitchToExtendedDisplayTopology();
        AppendLog($"[{DateTime.Now:HH:mm:ss}] 已触发 Windows 扩展屏幕模式（适配虚拟显示器与平板无线副屏）");
        ShowToast("已切换至扩展无线副屏模式");
        Task.Delay(1200).ContinueWith(_ => Dispatcher.BeginInvoke(RefreshNetworkAndDisplays));
    }

    private void BtnBrowseRecvFolder_Click(object sender, RoutedEventArgs e)
    {
        using var dlg = new FolderBrowserDialog
        {
            Description = "选择移动设备传输文件的默认存储目录",
            UseDescriptionForTitle = true,
            SelectedPath = TxtFileRecvPath.Text
        };
        if (dlg.ShowDialog() == System.Windows.Forms.DialogResult.OK && !string.IsNullOrWhiteSpace(dlg.SelectedPath))
        {
            _settings.FileTransferDirectory = dlg.SelectedPath;
            _settings.Save();
            TxtFileRecvPath.Text = dlg.SelectedPath;
            NotifyAgentSettingsReload();
            AppendLog($"[{DateTime.Now:HH:mm:ss}] 已更新文件传输存储路径: {dlg.SelectedPath}");
            ShowToast("文件传输存储目录已更新");
        }
    }

    private void BtnOpenRecvFolder_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var dir = string.IsNullOrWhiteSpace(_settings.FileTransferDirectory)
                ? FileTransferEngine.DefaultReceiveFolder
                : _settings.FileTransferDirectory;
            Directory.CreateDirectory(dir);
            Process.Start(new ProcessStartInfo(dir) { UseShellExecute = true });
        }
        catch { }
    }

    // ==================== PC-TO-PC MUTUAL REMOTE CONTROL ====================

    private void OnRemotePeersUpdated(IReadOnlyList<RemotePeerInfo> peers)
    {
        Dispatcher.BeginInvoke(() =>
        {
            if (SideRemotePeersPanel == null) return;
            SideRemotePeersPanel.Children.Clear();

            RemotePeerInfo? refreshedSelected = null;

            foreach (var peer in peers)
            {
                bool isSelected = !string.IsNullOrEmpty(_selectedRemotePeerKey) &&
                                  string.Equals(peer.UniqueKey, _selectedRemotePeerKey, StringComparison.OrdinalIgnoreCase);
                if (isSelected) refreshedSelected = peer;

                var rb = new System.Windows.Controls.RadioButton
                {
                    GroupName = "SideNav",
                    Style = (Style)FindResource("UuSidebarNav"),
                    IsChecked = isSelected,
                    Tag = peer,
                    ToolTip = $"{peer.HostName} ({peer.RouteBadge} · {peer.PrimaryDisplayAddress})"
                };

                var left = new StackPanel { Orientation = System.Windows.Controls.Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };

                // Exact UU Remote sidebar row: Green status dot -> Blue Windows 4-pane square -> HostName (+ short IP)
                left.Children.Add(new Ellipse
                {
                    Width = 6.5,
                    Height = 6.5,
                    Fill = (Brush)FindResource("UuGreen"),
                    Margin = new Thickness(0, 0, 7, 0),
                    VerticalAlignment = VerticalAlignment.Center
                });

                var iconBox = new Border
                {
                    Width = 20,
                    Height = 20,
                    CornerRadius = new CornerRadius(5),
                    Background = new SolidColorBrush(peer.IsLanVisible ? Color.FromRgb(37, 99, 235) : Color.FromRgb(14, 165, 233)),
                    Margin = new Thickness(0, 0, 9, 0)
                };
                var winGrid = new System.Windows.Controls.Primitives.UniformGrid { Rows = 2, Columns = 2, Margin = new Thickness(4) };
                for (int q = 0; q < 4; q++)
                {
                    winGrid.Children.Add(new Border
                    {
                        Background = System.Windows.Media.Brushes.White,
                        CornerRadius = new CornerRadius(0.6),
                        Margin = new Thickness(0.6)
                    });
                }
                iconBox.Child = winGrid;
                left.Children.Add(iconBox);

                string shortAddr = peer.LanEndpoints.FirstOrDefault()?.Split(':')[0] ?? peer.DeviceId;
                var nameCol = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
                nameCol.Children.Add(new TextBlock
                {
                    Text = peer.HostName,
                    TextTrimming = TextTrimming.CharacterEllipsis,
                    MaxWidth = 132,
                    FontSize = 13
                });
                nameCol.Children.Add(new TextBlock
                {
                    Text = $"{(peer.IsLanVisible ? "局域网" : "P2P")} · {shortAddr}",
                    FontSize = 10,
                    Foreground = (Brush)FindResource("TextMuted"),
                    TextTrimming = TextTrimming.CharacterEllipsis,
                    MaxWidth = 132
                });
                left.Children.Add(nameCol);

                rb.Content = left;
                rb.Checked += (_, _) => SelectRemotePeer(peer, animate: true);
                SideRemotePeersPanel.Children.Add(rb);
            }

            if (refreshedSelected != null && PageRemotePeer.Visibility == Visibility.Visible)
            {
                BindRemotePeerDetails(refreshedSelected);
            }
        });
    }

    private void SelectRemotePeer(RemotePeerInfo peer, bool animate)
    {
        _selectedRemotePeer = peer;
        _selectedRemotePeerKey = peer.UniqueKey;
        _lastRenderedPeerWallpaper = null;

        PageDevice.Visibility = Visibility.Collapsed;
        PageSettings.Visibility = Visibility.Collapsed;
        PageRemotePeer.Visibility = Visibility.Visible;

        BindRemotePeerDetails(peer);
        if (animate)
        {
            AnimateEntrance(PageRemotePeerContent, PageRemotePeerSlide, 10.0);
        }
    }

    private void BindRemotePeerDetails(RemotePeerInfo peer)
    {
        _selectedRemotePeer = peer;
        TxtRemotePeerTitle.Text = peer.HostName;
        TxtRemotePeerRoute.Text = peer.RouteBadge;
        string displayIp = peer.LanEndpoints.FirstOrDefault()?.Split(':')[0] ?? peer.PrimaryDisplayAddress;
        TxtRemotePeerAddr.Text = $"（{displayIp}）";
        TxtRemotePeerSpecs.Text = $"{peer.ResolutionLabel} · {Math.Max(1, peer.MonitorCount)} 显示器 · {(peer.RequiresPin ? "需 6 位密码" : "免密直连")}";
        RemotePeerPinCard.Visibility = peer.RequiresPin ? Visibility.Visible : Visibility.Collapsed;

        if (peer.WallpaperJpeg != null && peer.WallpaperJpeg.Length > 200 && !ReferenceEquals(peer.WallpaperJpeg, _lastRenderedPeerWallpaper))
        {
            _lastRenderedPeerWallpaper = peer.WallpaperJpeg;
            var jpg = peer.WallpaperJpeg;
            Task.Run(() =>
            {
                try
                {
                    using var ms = new MemoryStream(jpg);
                    var bmp = new BitmapImage();
                    bmp.BeginInit();
                    bmp.CacheOption = BitmapCacheOption.OnLoad;
                    bmp.StreamSource = ms;
                    bmp.EndInit();
                    bmp.Freeze();
                    Dispatcher.BeginInvoke(() =>
                    {
                        if (ReferenceEquals(_lastRenderedPeerWallpaper, jpg))
                        {
                            ImgRemotePeerWallpaper.Source = bmp;
                        }
                    });
                }
                catch { }
            });
        }
        else if (peer.WallpaperJpeg == null)
        {
            ImgRemotePeerWallpaper.Source = null;
        }
    }

    private PcClientConnectOptions BuildPeerConnectOptions(string? pinOverride = null, bool forceRelayOnly = false)
    {
        int maxW = GetComboIntTag(CmbPeerRes, 3840);
        int fps = GetComboIntTag(CmbPeerFps, 120);
        int br = GetComboIntTag(CmbPeerBitrate, 100_000);
        string codec = (CmbPeerCodec.SelectedItem as ComboBoxItem)?.Tag?.ToString() ?? "hevc";
        bool fpsPrio = ChkPeerFpsPriority.IsChecked == true;
        bool audio = ChkPeerAudio.IsChecked != false;
        string? pin = pinOverride ?? (string.IsNullOrWhiteSpace(PwdRemotePeerPin.Password) ? null : PwdRemotePeerPin.Password.Trim());

        return new PcClientConnectOptions(
            PreferredCodec: codec,
            MaxWidth: maxW,
            TargetFps: fps,
            BitrateKbps: br,
            AudioEnabled: audio,
            StreamPriority: fpsPrio ? "fps" : "quality",
            FpsPriorityFloor: 60,
            ForceRelayOnly: forceRelayOnly,
            InitialPin: pin);
    }

    private static int GetComboIntTag(System.Windows.Controls.ComboBox cmb, int fallback)
    {
        if (cmb.SelectedItem is ComboBoxItem item && int.TryParse(item.Tag?.ToString(), out int v))
            return v;
        return fallback;
    }

    private void BtnStartRemoteControl_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedRemotePeer == null) return;
        var opts = BuildPeerConnectOptions();
        LaunchRemoteViewer(_selectedRemotePeer, opts);
    }

    private void BtnStartRemoteControlRelay_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedRemotePeer == null) return;
        var opts = BuildPeerConnectOptions(forceRelayOnly: true);
        LaunchRemoteViewer(_selectedRemotePeer, opts);
    }

    private void BtnOpenPcDiagLog_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            string path = PcClientDiagLogger.LogFilePath;
            if (!File.Exists(path)) PcClientDiagLogger.Info("Diag", "Opened PC client diagnostic log from MainWindow.");
            Process.Start(new ProcessStartInfo(path) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            ShowToast($"无法打开诊断日志：{ex.Message}");
        }
    }

    private void BtnManualConnectPeer_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new ManualConnectDialog { Owner = this };
        if (dlg.ShowDialog() == true && dlg.ResolvedPeer != null)
        {
            var opts = BuildPeerConnectOptions(dlg.EnteredPin, dlg.ForceRelayOnly);
            LaunchRemoteViewer(dlg.ResolvedPeer, opts);
        }
    }

    private void LaunchRemoteViewer(RemotePeerInfo peer, PcClientConnectOptions options)
    {
        try
        {
            var viewer = new RemoteViewerWindow(peer, _settings, options);
            viewer.Show();
            ShowToast($"正在连接 {peer.HostName}...");
        }
        catch (Exception ex)
        {
            ShowToast($"打开远程控制窗口失败：{ex.Message}");
        }
    }

    // ==================== SELF-HOSTED OTA AUTO-UPDATE ====================

    private bool _otaCheckInFlight;

    private void BtnCheckUpdate_Click(object sender, RoutedEventArgs e)
    {
        _ = CheckOtaUpdateAsync(userInitiated: true);
    }

    private async Task CheckOtaUpdateAsync(bool userInitiated)
    {
        if (_otaCheckInFlight) return;
        _otaCheckInFlight = true;
        try
        {
            if (!userInitiated)
            {
                await Task.Delay(2500);
            }
            else
            {
                Dispatcher.Invoke(() => BtnCheckUpdate.Content = "检查中...");
            }

            string curVer = OtaUpdateService.GetCurrentAppVersion();
            var res = await OtaUpdateService.CheckForUpdateAsync(curVer);

            await Dispatcher.InvokeAsync(() =>
            {
                BtnCheckUpdate.Content = res.HasUpdate ? "有新版本" : "检查更新";

                if (res.HasUpdate && res.Manifest != null)
                {
                    if (!IsVisible)
                    {
                        Show();
                        WindowState = WindowState.Normal;
                        Activate();
                    }
                    var dlg = new UpdateDialog(curVer, res.Manifest) { Owner = this };
                    if (dlg.ShowDialog() == true && dlg.UpdateLaunched)
                    {
                        ExitCompletely();
                    }
                }
                else if (userInitiated)
                {
                    if (!string.IsNullOrWhiteSpace(res.ErrorMessage))
                        ShowToast($"检查更新失败：{res.ErrorMessage}");
                    else
                        ShowToast($"当前已是最新版本 (v{curVer})");
                }
            });
        }
        catch (Exception ex)
        {
            if (userInitiated)
                ShowToast($"检查更新失败：{ex.Message}");
        }
        finally
        {
            _otaCheckInFlight = false;
            _ = Dispatcher.BeginInvoke(() =>
            {
                if (BtnCheckUpdate.Content?.ToString() == "检查中...")
                    BtnCheckUpdate.Content = "检查更新";
            });
        }
    }
}
