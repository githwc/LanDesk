using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;
using LanDesk.Core.Client;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Host;

public partial class RemoteViewerWindow : Window
{
    private const int WM_KEYDOWN = 0x0100;
    private const int WM_KEYUP = 0x0101;
    private const int WM_SYSKEYDOWN = 0x0104;
    private const int WM_SYSKEYUP = 0x0105;
    private const int WM_CLIPBOARDUPDATE = 0x031D;

    private readonly RemotePeerInfo _peer;
    private readonly HostSettings _localSettings;
    private PcClientConnectOptions _options;

    private readonly D3D11VideoRenderer _renderer = new();
    private readonly PcAudioPlayer _audioPlayer = new();
    private readonly PcVideoDecoderEngine _decoder;
    private readonly VideoSurfaceHwndHost _videoHost;
    private ViewerTelemetryHudWindow? _hudWindow;
    private PcRemoteClientSession? _session;

    private HwndSource? _hwndSource;
    private bool _clipboardListenerAdded;
    private string _lastAppliedRemoteClipboard = "";
    private bool _videoVisible;
    private bool _isFullscreen;
    private bool _isPipMode;
    private bool _isMuted;
    private bool _fpsPriorityMode;
    private bool _sendSystemShortcuts = true;
    private bool _syncClipboard = true;
    private bool _showHud = true;
    private bool _hideTopBarInFullscreen = true;
    private bool _autoLockOnDisconnect;
    private bool _hostMuted;
    private bool _hostPrivacy;
    private bool _hideRemoteCursor = true;
    private bool _autoFollowRelativeMouse = true;

    private List<DisplayInfoDto> _remoteDisplays = new();
    private int _activeDisplayId;
    private string _activeCodec = "hevc";
    private int _targetFps = 120;
    private int _targetBitrateKbps = 100_000;
    private int _targetMaxWidth = 3840;
    private long _lastDiagLogTickMs;
    private long _lastLoggedMouseTx;
    private long _lastLoggedKeyTx;
    private bool _updatingSliders = true;

    private WindowState _savedWindowState = WindowState.Normal;
    private ResizeMode _savedResizeMode = ResizeMode.CanResize;
    private double _savedWidth = 1360;
    private double _savedHeight = 820;
    private readonly DispatcherTimer _fullscreenBarHideTimer;

    public RemoteViewerWindow(RemotePeerInfo peer, HostSettings localSettings, PcClientConnectOptions options)
    {
        InitializeComponent();

        _peer = peer;
        _localSettings = localSettings;
        _options = options;
        _activeCodec = options.PreferredCodec;
        _targetFps = options.TargetFps;
        _targetBitrateKbps = options.BitrateKbps;
        _targetMaxWidth = options.MaxWidth;
        _fpsPriorityMode = string.Equals(options.StreamPriority, "fps", StringComparison.OrdinalIgnoreCase);
        _isMuted = !options.AudioEnabled;
        _hideRemoteCursor = options.HideRemoteCursor;
        _syncClipboard = localSettings.AllowClipboardSync;

        Title = $"LanDesk · {peer.HostName}";
        TxtPeerName.Text = peer.HostName;

        _videoHost = new VideoSurfaceHwndHost(_renderer);
        _decoder = new PcVideoDecoderEngine(_renderer);
        _decoder.RequestKeyframeNeeded += () => _session?.RequestKeyframe();
        _decoder.CodecFallbackRequested += OnDecoderCodecFallback;
        _decoder.ResolutionOrDecoderChanged += (w, h, name) =>
        {
            PcClientDiagLogger.Info("Decoder", $"Active='{name}' video={w}x{h} surface={_renderer.SurfaceWidth}x{_renderer.SurfaceHeight}");
            Dispatcher.BeginInvoke(() =>
            {
                if (!_videoVisible)
                {
                    _videoVisible = true;
                    StatusOverlay.Visibility = Visibility.Collapsed;
                    VideoHostContainer.Visibility = Visibility.Visible;
                    _videoHost.FocusSurface();
                    UpdateHudVisibility();
                }
            });
        };

        _videoHost.SurfaceCreated += (hwnd, w, h) =>
        {
            bool ok = _renderer.Initialize(hwnd, w, h);
            PcClientDiagLogger.Info("Renderer", $"D3D11 init ok={ok} hwnd=0x{hwnd.ToInt64():X} size={w}x{h}");
        };
        _videoHost.MouseEvent += (action, btn, wheel, nx, ny, dx, dy) =>
        {
            _session?.SendMouse(action, btn, wheel, nx, ny, dx, dy);
        };
        _videoHost.RawKeyEvent += (isDown, vk, scan, isExt) =>
        {
            HandleKeyboardMessage(isDown, vk, scan, isExt);
        };
        _videoHost.SurfaceClicked += () =>
        {
            if (!IsActive) Activate();
            if (ControlCenterMenu.IsOpen) ControlCenterMenu.IsOpen = false;
        };
        _videoHost.SurfaceTopHoverY += y =>
        {
            if (_isFullscreen && _hideTopBarInFullscreen && y <= 6 && ToolbarRow.Height.Value < 10)
            {
                Dispatcher.BeginInvoke(ShowFullscreenToolbar);
            }
        };
        VideoHostContainer.Child = _videoHost;

        _fullscreenBarHideTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(900) };
        _fullscreenBarHideTimer.Tick += (_, _) =>
        {
            _fullscreenBarHideTimer.Stop();
            if (_isFullscreen && _hideTopBarInFullscreen && !TopToolbar.IsMouseOver && !ControlCenterMenu.IsOpen)
            {
                ToolbarRow.Height = new GridLength(0);
            }
        };

        InitMenuStates();

        Loaded += (_, _) =>
        {
            _hudWindow = new ViewerTelemetryHudWindow(this);
            StartSession();
        };
        LocationChanged += (_, _) => _hudWindow?.RepositionOverOwner(this);
        SizeChanged += (_, _) => _hudWindow?.RepositionOverOwner(this);
        StateChanged += (_, _) =>
        {
            bool max = WindowState == WindowState.Maximized && !_isFullscreen;
            RootViewerGrid.Margin = max ? new Thickness(7) : new Thickness(0);
            UpdateHudVisibility();
        };
        Deactivated += (_, _) =>
        {
            if (_videoHost.IsRelativeMouseLocked)
            {
                _videoHost.SetRelativeMouseLock(false);
                SyncMouseModeCheckmarks();
            }
            _session?.SendShortcut("RELEASE_ALL_INPUT");
        };
    }

    private void InitMenuStates()
    {
        _updatingSliders = true;
        SldCustomBitrate.Value = Math.Clamp(_targetBitrateKbps / 1000, 8, 500);
        TxtCustomBitrateVal.Text = $"{(int)SldCustomBitrate.Value} Mbps";
        SldWindowOpacity.Value = 100;
        SldRemoteAudioGain.Value = 100;
        _updatingSliders = false;

        SyncQualityCheckmarks();
        SyncAudioVisuals();
        MiSyncClipboard.IsChecked = _syncClipboard;
        MiSendSysKeys.IsChecked = _sendSystemShortcuts;
        MiHideRemoteCursor.IsChecked = _hideRemoteCursor;
        MiShowHud.IsChecked = _showHud;
        MiHideBarInFs.IsChecked = _hideTopBarInFullscreen;
        SyncMouseModeCheckmarks();
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        var hwnd = new WindowInteropHelper(this).Handle;
        if (hwnd != IntPtr.Zero)
        {
            try
            {
                int pref = 2; // DWMWCP_ROUND
                DwmSetWindowAttribute(hwnd, 33, ref pref, sizeof(int));
            }
            catch { }
            _hwndSource = HwndSource.FromHwnd(hwnd);
            _hwndSource?.AddHook(WindowMessageHook);
            try { _clipboardListenerAdded = AddClipboardFormatListener(hwnd); } catch { }
        }
    }

    private IntPtr WindowMessageHook(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WM_CLIPBOARDUPDATE)
        {
            OnLocalClipboardChanged();
            return IntPtr.Zero;
        }

        if (_videoVisible && _session?.IsAuthenticated == true &&
            (msg == WM_KEYDOWN || msg == WM_KEYUP || msg == WM_SYSKEYDOWN || msg == WM_SYSKEYUP))
        {
            bool isDown = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
            ushort vk = (ushort)(wParam.ToInt64() & 0xFFFF);
            ushort scan = (ushort)((lParam.ToInt64() >> 16) & 0xFF);
            bool isExt = (lParam.ToInt64() & (1L << 24)) != 0;
            if (HandleKeyboardMessage(isDown, vk, scan, isExt))
            {
                handled = true;
                return IntPtr.Zero;
            }
        }
        return IntPtr.Zero;
    }

    private bool HandleKeyboardMessage(bool isDown, ushort vk, ushort scan, bool isExtended)
    {
        if (!_videoVisible || _session?.IsAuthenticated != true) return false;

        bool ctrlDown = (GetKeyState(0x11) & 0x8000) != 0;
        bool altDown = (GetKeyState(0x12) & 0x8000) != 0;

        // Viewer hotkeys (matching UU Remote!)
        if (isDown && vk == 0x77) // F8: toggle 3D game relative mouse lock
        {
            _autoFollowRelativeMouse = false;
            _videoHost.SetRelativeMouseLock(!_videoHost.IsRelativeMouseLocked);
            SyncMouseModeCheckmarks();
            return true;
        }
        if (isDown && _videoHost.IsRelativeMouseLocked && ctrlDown && altDown && (vk == 0x11 || vk == 0x12))
        {
            _videoHost.SetRelativeMouseLock(false);
            SyncMouseModeCheckmarks();
            return true;
        }
        if (isDown && (vk == 0x7A || (ctrlDown && altDown && vk == 0x46))) // F11 or Ctrl+Alt+F: Fullscreen
        {
            ToggleFullscreen();
            return true;
        }
        if (isDown && ctrlDown && altDown && vk == 0x55) // Ctrl+Alt+U: PiP small window mode
        {
            TogglePipMode();
            return true;
        }
        if (isDown && ctrlDown && altDown && vk == 0x47) // Ctrl+Alt+G: Toggle fullscreen toolbar hide
        {
            _hideTopBarInFullscreen = !_hideTopBarInFullscreen;
            MiHideBarInFs.IsChecked = _hideTopBarInFullscreen;
            if (_isFullscreen) ToolbarRow.Height = new GridLength(_hideTopBarInFullscreen ? 0 : 38);
            return true;
        }
        if (isDown && ctrlDown && altDown && vk == 0x27) // Ctrl+Alt+Right: Switch next display
        {
            CycleNextDisplay();
            return true;
        }

        // Respect "发送系统快捷键到被控端" toggle for Alt+Tab & Win keys
        if (!_sendSystemShortcuts && (vk == 0x5B || vk == 0x5C || (altDown && vk == 0x09)))
        {
            return false;
        }

        byte mods = 0;
        if (ctrlDown) mods |= 0x01;
        if (altDown) mods |= 0x02;
        if ((GetKeyState(0x10) & 0x8000) != 0) mods |= 0x04;
        if ((GetKeyState(0x5B) & 0x8000) != 0 || (GetKeyState(0x5C) & 0x8000) != 0) mods |= 0x08;
        if (isExtended) scan |= 0xE000;

        _session.SendKey(isDown ? KeyAction.Down : KeyAction.Up, mods, vk, scan);
        return true;
    }

    private void StartSession()
    {
        StopSessionOnly();

        _videoVisible = false;
        VideoHostContainer.Visibility = Visibility.Collapsed;
        StatusOverlay.Visibility = Visibility.Visible;
        PinPromptPanel.Visibility = Visibility.Collapsed;
        ErrorButtonsPanel.Visibility = Visibility.Collapsed;
        TxtOverlayTitle.Text = $"正在连接 {_peer.HostName}...";
        TxtOverlayDetail.Text = "正在探测局域网极速直连与公网 IPv6 / P2P 通道...";
        TxtTopTimer.Text = "00:00:00";
        UpdateHudVisibility();

        _decoder.Start();
        _audioPlayer.Muted = _isMuted;

        var session = new PcRemoteClientSession(
            _peer,
            _localSettings,
            _options,
            renderedFramesConsumer: () => _decoder.ConsumeRenderedFrameCount());
        _session = session;

        session.StatusChanged += status =>
        {
            Dispatcher.BeginInvoke(() =>
            {
                if (!_videoVisible) TxtOverlayDetail.Text = status;
            });
        };

        session.PinRequired += (hostName, deviceId, nonce) =>
        {
            PcClientDiagLogger.Info("Auth", $"PIN required by '{hostName}' ({deviceId})");
            Dispatcher.BeginInvoke(() =>
            {
                TxtOverlayTitle.Text = $"需要输入连接密码 · {hostName}";
                TxtOverlayDetail.Text = "目标电脑已开启 6 位连接密码保护";
                PinPromptPanel.Visibility = Visibility.Visible;
                ErrorButtonsPanel.Visibility = Visibility.Collapsed;
                PwdPinInput.Clear();
                PwdPinInput.Focus();
            });
        };

        session.Connected += (ack, modeLabel) =>
        {
            PcClientDiagLogger.Info("Session", $"Connected OK: host='{ack.HostName}' mode='{modeLabel}' codec='{ack.Codec}' {ack.VideoWidth}x{ack.VideoHeight}@{ack.Fps} displays={ack.Displays?.Count ?? 0} elevated={ack.IsElevated}");
            Dispatcher.BeginInvoke(() =>
            {
                Title = $"LanDesk · {ack.HostName} ({modeLabel})";
                TxtPeerName.Text = ack.HostName;
                TxtOverlayTitle.Text = $"已连接到 {ack.HostName}";
                TxtOverlayDetail.Text = "正在初始化 D3D11 硬件零拷贝画面...";
                PinPromptPanel.Visibility = Visibility.Collapsed;
                RouteBadgeDot.ToolTip = $"当前通道：{modeLabel}";
                UpdateDisplaysList(ack.Displays ?? new List<DisplayInfoDto>(), ack.ActiveDisplayId);
            });
        };

        session.DisplaysUpdated += (displays, activeId) =>
        {
            Dispatcher.BeginInvoke(() => UpdateDisplaysList(displays, activeId));
        };

        session.VideoFrameReceived += frame =>
        {
            if (!_videoVisible)
            {
                Dispatcher.BeginInvoke(() =>
                {
                    if (!_videoVisible)
                    {
                        _videoVisible = true;
                        StatusOverlay.Visibility = Visibility.Collapsed;
                        VideoHostContainer.Visibility = Visibility.Visible;
                        _videoHost.FocusSurface();
                        UpdateHudVisibility();
                    }
                });
            }
            _decoder.SubmitFrame(frame);
        };

        session.AudioFrameReceived += (sr, ch, pcm) =>
        {
            if (!_isMuted) _audioPlayer.SubmitPcm(sr, ch, pcm);
        };

        session.ClipboardReceived += text =>
        {
            if (!_syncClipboard || string.IsNullOrEmpty(text)) return;
            Dispatcher.BeginInvoke(() =>
            {
                try
                {
                    _lastAppliedRemoteClipboard = text;
                    System.Windows.Clipboard.SetText(text);
                }
                catch { }
            });
        };

        session.RelativeMouseModeChanged += relativeActive =>
        {
            if (!_autoFollowRelativeMouse) return;
            Dispatcher.BeginInvoke(() =>
            {
                if (IsActive && _videoVisible)
                {
                    _videoHost.SetRelativeMouseLock(relativeActive);
                    SyncMouseModeCheckmarks();
                }
            });
        };

        session.StatsUpdated += stats =>
        {
            long now = Environment.TickCount64;
            if (now - _lastDiagLogTickMs >= 3000)
            {
                _lastDiagLogTickMs = now;
                long mTx = session.MousePacketsSent;
                long kTx = session.KeyPacketsSent;
                long mDelta = mTx - _lastLoggedMouseTx;
                long kDelta = kTx - _lastLoggedKeyTx;
                _lastLoggedMouseTx = mTx;
                _lastLoggedKeyTx = kTx;
                var vp = _renderer.CurrentViewport;
                PcClientDiagLogger.Info("Stats",
                    $"mode={stats.ModeLabel} rxFps={stats.RxFps:0.0} rendFps={stats.RenderFps:0.0} br={stats.BitrateMbps:0.0}M rtt={stats.LatencyMs}ms video={stats.VideoWidth}x{stats.VideoHeight} codec={stats.CodecLabel} vp={vp.Left:0},{vp.Top:0},{vp.Width:0}x{vp.Height:0} mouseRx={_videoHost.MouseEventsReceived} mouseTx={mTx}(+{mDelta}) keyTx={kTx}(+{kDelta}) lastXY=({_videoHost.LastNormX:0.00},{_videoHost.LastNormY:0.00})");
            }

            Dispatcher.BeginInvoke(() =>
            {
                var ts = TimeSpan.FromSeconds(stats.DurationSec);
                string timeStr = $"{(int)ts.TotalHours:00}:{ts.Minutes:00}:{ts.Seconds:00}";
                TxtTopTimer.Text = timeStr;

                // Signal bars color based on RTT
                var barColor = stats.LatencyMs <= 20
                    ? System.Windows.Media.Color.FromRgb(16, 185, 129)
                    : (stats.LatencyMs <= 60 ? System.Windows.Media.Color.FromRgb(245, 158, 11) : System.Windows.Media.Color.FromRgb(239, 68, 68));
                var barBrush = new SolidColorBrush(barColor);
                SigBar1.Background = barBrush;
                SigBar2.Background = barBrush;
                SigBar3.Background = stats.LatencyMs <= 80 ? barBrush : new SolidColorBrush(System.Windows.Media.Color.FromRgb(203, 213, 225));
                SigBar4.Background = stats.LatencyMs <= 30 ? barBrush : new SolidColorBrush(System.Windows.Media.Color.FromRgb(203, 213, 225));

                double fps = stats.RenderFps > 0.5 ? stats.RenderFps : stats.RxFps;
                string bitrateText = stats.BitrateMbps >= 1.0
                    ? $"{stats.BitrateMbps:0.0} Mbps"
                    : $"{stats.BitrateMbps * 1000:0.0} Kbps";
                double frmMs = fps > 1.0 ? 1000.0 / fps : 0.0;
                string routeShort = stats.ModeLabel.Contains("极速") ? "LAN Direct"
                    : (stats.ModeLabel.Contains("IPv6") ? "IPv6 Direct"
                    : (stats.ModeLabel.Contains("P2P") ? "UDP P2P" : "Cloud Relay"));

                _hudWindow?.UpdateText(
                    $"{timeStr}\n" +
                    $"{routeShort}\n" +
                    $"{fps:0} fps\n" +
                    $"{bitrateText}\n" +
                    $"{stats.LatencyMs} ms\n" +
                    $"{frmMs:0} ms frm.\n" +
                    $"{stats.LossPercent:0.0}% loss\n" +
                    $"{_targetBitrateKbps / 1000} Mbps");
                _hudWindow?.RepositionOverOwner(this);
            });
        };

        session.Disconnected += reason =>
        {
            PcClientDiagLogger.Warn("Session", $"Disconnected: {reason}");
            Dispatcher.BeginInvoke(() =>
            {
                if (!ReferenceEquals(_session, session)) return;
                _videoHost.SetRelativeMouseLock(false);
                _videoVisible = false;
                VideoHostContainer.Visibility = Visibility.Collapsed;
                StatusOverlay.Visibility = Visibility.Visible;
                PinPromptPanel.Visibility = Visibility.Collapsed;
                ErrorButtonsPanel.Visibility = Visibility.Visible;
                TxtOverlayTitle.Text = "远程连接已结束";
                TxtOverlayDetail.Text = reason;
                UpdateHudVisibility();
            });
        };

        session.Start();
    }

    private void OnDecoderCodecFallback(byte failedCodecId, string reason)
    {
        PcClientDiagLogger.Warn("Decoder", $"Codec fallback requested from codecId={failedCodecId}: {reason}");
        Dispatcher.BeginInvoke(() =>
        {
            string nextCodec = failedCodecId == ProtocolConstants.VideoCodecHevc
                ? "h264"
                : (failedCodecId == ProtocolConstants.VideoCodecH264 ? "jpeg" : "");
            if (string.IsNullOrEmpty(nextCodec) || string.Equals(_activeCodec, nextCodec, StringComparison.OrdinalIgnoreCase))
                return;

            _activeCodec = nextCodec;
            SyncQualityCheckmarks();
            PushStreamConfig();
        });
    }

    private void UpdateDisplaysList(List<DisplayInfoDto> displays, int activeId)
    {
        _remoteDisplays = displays;
        _activeDisplayId = activeId;

        var cur = displays.FirstOrDefault(d => d.Id == activeId) ?? displays.FirstOrDefault();
        string tabLabel = cur != null ? $"显示屏 {cur.Id + 1} ({cur.Width}×{cur.Height})" : "显示屏 1";
        BtnDisplayTab.Content = tabLabel;
        MiDisplayRoot.Header = tabLabel;

        int localW = (int)SystemParameters.PrimaryScreenWidth;
        int localH = (int)SystemParameters.PrimaryScreenHeight;
        try
        {
            var dpi = VisualTreeHelper.GetDpi(this);
            localW = (int)Math.Round(SystemParameters.PrimaryScreenWidth * dpi.DpiScaleX);
            localH = (int)Math.Round(SystemParameters.PrimaryScreenHeight * dpi.DpiScaleY);
        }
        catch { }
        MiMatchLocalDisplay.Header = $"跟随当前显示屏 ({localW} × {localH})";
        if (cur != null) MiMatchRemoteDisplay.Header = $"跟随被控端 ({cur.Width} × {cur.Height})";

        MiDisplaysSubList.Items.Clear();
        foreach (var d in displays)
        {
            var mi = new MenuItem
            {
                Header = $"显示屏 {d.Id + 1}{(d.IsPrimary ? " (主屏)" : "")} · {d.Width}×{d.Height}",
                Style = (Style)FindResource("UuMenuItem"),
                IsChecked = d.Id == activeId,
                Tag = d.Id
            };
            mi.Click += (_, _) =>
            {
                _activeDisplayId = d.Id;
                PushStreamConfig();
            };
            MiDisplaysSubList.Items.Add(mi);
        }
        MiDisplaysSubList.Visibility = displays.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void CycleNextDisplay()
    {
        if (_remoteDisplays.Count <= 1) return;
        int idx = _remoteDisplays.FindIndex(d => d.Id == _activeDisplayId);
        int nextIdx = (idx + 1) % _remoteDisplays.Count;
        _activeDisplayId = _remoteDisplays[nextIdx].Id;
        PushStreamConfig();
    }

    private void PushStreamConfig(int? matchW = null, int? matchH = null, bool? restoreDisplay = null)
    {
        if (_session == null || !_session.IsAuthenticated) return;
        _options = _options with
        {
            PreferredCodec = _activeCodec,
            MaxWidth = _targetMaxWidth,
            TargetFps = _targetFps,
            BitrateKbps = _targetBitrateKbps,
            AudioEnabled = !_isMuted,
            StreamPriority = _fpsPriorityMode ? "fps" : "quality",
            HideRemoteCursor = _hideRemoteCursor
        };

        _session.UpdateStreamConfig(new StreamConfigDto
        {
            Codec = _activeCodec,
            MaxWidth = _targetMaxWidth,
            Fps = _targetFps,
            BitrateKbps = _targetBitrateKbps,
            AudioEnabled = !_isMuted,
            DisplayId = _activeDisplayId,
            StreamPriority = _fpsPriorityMode ? "fps" : "quality",
            FpsPriorityFloor = 60,
            HideRemoteCursor = _hideRemoteCursor,
            PrivacyScreen = _hostPrivacy,
            MuteHostAudio = _hostMuted,
            MatchClientWidth = matchW,
            MatchClientHeight = matchH,
            RestoreDisplayMode = restoreDisplay
        });
    }

    private void SyncQualityCheckmarks()
    {
        MiQualAuto.IsChecked = _targetBitrateKbps == 50_000;
        MiQual200.IsChecked = _targetBitrateKbps == 200_000;
        MiQual100.IsChecked = _targetBitrateKbps == 100_000;
        MiQual20.IsChecked = _targetBitrateKbps == 20_000;

        MiFps144.IsChecked = _targetFps == 144;
        MiFps120.IsChecked = _targetFps == 120;
        MiFps90.IsChecked = _targetFps == 90;
        MiFps60.IsChecked = _targetFps == 60;
        MiFps30.IsChecked = _targetFps == 30;

        MiCodecHevc.IsChecked = _activeCodec == "hevc";
        MiCodecH264.IsChecked = _activeCodec == "h264";
        MiCodecJpeg.IsChecked = _activeCodec == "jpeg";

        MiFpsPriority.IsChecked = _fpsPriorityMode;
    }

    private void SyncAudioVisuals()
    {
        IconAudioOn.Visibility = _isMuted ? Visibility.Collapsed : Visibility.Visible;
        IconAudioOff.Visibility = _isMuted ? Visibility.Visible : Visibility.Collapsed;
        MiSoundEnabled.IsChecked = !_isMuted;
    }

    private void SyncMouseModeCheckmarks()
    {
        MiMouseAuto.IsChecked = _autoFollowRelativeMouse;
        MiMouseRelative.IsChecked = !_autoFollowRelativeMouse && _videoHost.IsRelativeMouseLocked;
        MiMouseAbsolute.IsChecked = !_autoFollowRelativeMouse && !_videoHost.IsRelativeMouseLocked;
    }

    private void UpdateHudVisibility()
    {
        if (_hudWindow == null) return;
        bool shouldShow = _showHud && _videoVisible && WindowState != WindowState.Minimized && IsVisible;
        if (shouldShow)
        {
            if (!_hudWindow.IsVisible) _hudWindow.Show();
            _hudWindow.RepositionOverOwner(this);
        }
        else
        {
            if (_hudWindow.IsVisible) _hudWindow.Hide();
        }
    }

    private void OnLocalClipboardChanged()
    {
        if (!_syncClipboard || _session?.IsAuthenticated != true) return;
        try
        {
            if (!System.Windows.Clipboard.ContainsText()) return;
            string text = System.Windows.Clipboard.GetText();
            if (string.IsNullOrEmpty(text) || text.Length > 64_000) return;
            if (string.Equals(text, _lastAppliedRemoteClipboard, StringComparison.Ordinal)) return;
            _lastAppliedRemoteClipboard = text;
            _session.SendClipboard(text);
        }
        catch { }
    }

    // ==================== CHROME & CONTROL CENTER HANDLERS ====================

    private void BtnControlCenter_Click(object sender, RoutedEventArgs e)
    {
        ControlCenterMenu.PlacementTarget = BtnControlCenter;
        ControlCenterMenu.IsOpen = !ControlCenterMenu.IsOpen;
    }

    private void BtnDisplayTab_Click(object sender, RoutedEventArgs e) => CycleNextDisplay();

    private void BtnNewConnection_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new ManualConnectDialog { Owner = this };
        if (dlg.ShowDialog() == true && dlg.ResolvedPeer != null)
        {
            var opts = _options with { InitialPin = dlg.EnteredPin, ForceRelayOnly = dlg.ForceRelayOnly };
            new RemoteViewerWindow(dlg.ResolvedPeer, _localSettings, opts).Show();
        }
    }

    private void SignalTimer_MouseLeftButtonUp(object sender, MouseButtonEventArgs e)
    {
        _showHud = !_showHud;
        MiShowHud.IsChecked = _showHud;
        UpdateHudVisibility();
    }

    private void BtnQuickAudio_Click(object sender, RoutedEventArgs e)
    {
        _isMuted = !_isMuted;
        _audioPlayer.Muted = _isMuted;
        SyncAudioVisuals();
        PushStreamConfig();
    }

    private void SldRemoteAudioGain_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_updatingSliders) return;
        _audioPlayer.VolumeGain = (float)(e.NewValue / 100.0);
    }

    private void MiMatchLocalDisplay_Click(object sender, RoutedEventArgs e)
    {
        var dpi = VisualTreeHelper.GetDpi(this);
        int w = (int)Math.Round(SystemParameters.PrimaryScreenWidth * dpi.DpiScaleX);
        int h = (int)Math.Round(SystemParameters.PrimaryScreenHeight * dpi.DpiScaleY);
        _targetMaxWidth = Math.Max(1280, w);
        MiMatchLocalDisplay.IsChecked = true;
        MiMatchRemoteDisplay.IsChecked = false;
        PushStreamConfig(matchW: w, matchH: h);
    }

    private void MiMatchRemoteDisplay_Click(object sender, RoutedEventArgs e)
    {
        _targetMaxWidth = 3840;
        MiMatchLocalDisplay.IsChecked = false;
        MiMatchRemoteDisplay.IsChecked = true;
        PushStreamConfig(restoreDisplay: true);
    }

    private void MiCustomResolution_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem mi && mi.Tag is string tag)
        {
            var parts = tag.Split('x');
            if (parts.Length == 2 && int.TryParse(parts[0], out int w) && int.TryParse(parts[1], out int h))
            {
                _targetMaxWidth = w;
                MiMatchLocalDisplay.IsChecked = false;
                MiMatchRemoteDisplay.IsChecked = false;
                PushStreamConfig(matchW: w, matchH: h);
            }
        }
    }

    private void MiNextDisplay_Click(object sender, RoutedEventArgs e) => CycleNextDisplay();

    private void MiBitratePreset_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem mi && int.TryParse(mi.Tag?.ToString(), out int kbps))
        {
            _targetBitrateKbps = kbps;
            _updatingSliders = true;
            SldCustomBitrate.Value = Math.Clamp(kbps / 1000, 8, 500);
            TxtCustomBitrateVal.Text = $"{kbps / 1000} Mbps";
            _updatingSliders = false;
            SyncQualityCheckmarks();
            PushStreamConfig();
        }
    }

    private void SldCustomBitrate_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_updatingSliders) return;
        int mbps = (int)Math.Round(e.NewValue);
        TxtCustomBitrateVal.Text = $"{mbps} Mbps";
        _targetBitrateKbps = mbps * 1000;
        SyncQualityCheckmarks();
        PushStreamConfig();
    }

    private void MiFpsPreset_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem mi && int.TryParse(mi.Tag?.ToString(), out int fps))
        {
            _targetFps = fps;
            SyncQualityCheckmarks();
            PushStreamConfig();
        }
    }

    private void MiCodec_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem mi && mi.Tag is string codec)
        {
            _activeCodec = codec;
            SyncQualityCheckmarks();
            PushStreamConfig();
        }
    }

    private void MiFpsPriority_Click(object sender, RoutedEventArgs e)
    {
        _fpsPriorityMode = !_fpsPriorityMode;
        SyncQualityCheckmarks();
        PushStreamConfig();
    }

    private void MiWinFit_Click(object sender, RoutedEventArgs e)
    {
        MiWinFit.IsChecked = true;
        MiWinActual.IsChecked = false;
        if (_isPipMode) TogglePipMode();
    }

    private void MiWinActual_Click(object sender, RoutedEventArgs e)
    {
        MiWinFit.IsChecked = false;
        MiWinActual.IsChecked = true;
        if (_isPipMode) TogglePipMode();
        if (WindowState != WindowState.Maximized) WindowState = WindowState.Maximized;
    }

    private void MiWinPip_Click(object sender, RoutedEventArgs e) => TogglePipMode();

    private void TogglePipMode()
    {
        if (_isFullscreen) ToggleFullscreen();
        _isPipMode = !_isPipMode;
        MiWinPip.IsChecked = _isPipMode;
        if (_isPipMode)
        {
            _savedWidth = Width;
            _savedHeight = Height;
            WindowState = WindowState.Normal;
            Topmost = true;
            Width = 680;
            Height = 410;
        }
        else
        {
            Topmost = false;
            Width = Math.Max(900, _savedWidth);
            Height = Math.Max(560, _savedHeight);
            Opacity = 1.0;
            _updatingSliders = true;
            SldWindowOpacity.Value = 100;
            _updatingSliders = false;
        }
    }

    private void SldWindowOpacity_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_updatingSliders) return;
        Opacity = Math.Clamp(e.NewValue / 100.0, 0.35, 1.0);
    }

    private void MiAutoLockAfterEnd_Click(object sender, RoutedEventArgs e)
    {
        _autoLockOnDisconnect = !_autoLockOnDisconnect;
        MiAutoLockAfterEnd.IsChecked = _autoLockOnDisconnect;
    }

    private void MiHostMuteRun_Click(object sender, RoutedEventArgs e)
    {
        _hostMuted = !_hostMuted;
        MiHostMuteRun.IsChecked = _hostMuted;
        PushStreamConfig();
    }

    private void MiHostPrivacy_Click(object sender, RoutedEventArgs e)
    {
        _hostPrivacy = !_hostPrivacy;
        MiHostPrivacy.IsChecked = _hostPrivacy;
        PushStreamConfig();
    }

    private void MiSendSysKeys_Click(object sender, RoutedEventArgs e)
    {
        _sendSystemShortcuts = !_sendSystemShortcuts;
        MiSendSysKeys.IsChecked = _sendSystemShortcuts;
    }

    private void MiSyncClipboard_Click(object sender, RoutedEventArgs e)
    {
        _syncClipboard = !_syncClipboard;
        MiSyncClipboard.IsChecked = _syncClipboard;
    }

    private void MiMouseAuto_Click(object sender, RoutedEventArgs e)
    {
        _autoFollowRelativeMouse = true;
        _videoHost.SetRelativeMouseLock(false);
        SyncMouseModeCheckmarks();
    }

    private void MiMouseAbsolute_Click(object sender, RoutedEventArgs e)
    {
        _autoFollowRelativeMouse = false;
        _videoHost.SetRelativeMouseLock(false);
        SyncMouseModeCheckmarks();
    }

    private void MiMouseRelative_Click(object sender, RoutedEventArgs e)
    {
        _autoFollowRelativeMouse = false;
        _videoHost.SetRelativeMouseLock(true);
        SyncMouseModeCheckmarks();
    }

    private void MenuShortcut_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem mi && mi.Tag is string tag)
        {
            _session?.SendShortcut(tag);
        }
    }

    private void MenuRefreshKeyframe_Click(object sender, RoutedEventArgs e) => _session?.RequestKeyframe();

    private void MiShowHud_Click(object sender, RoutedEventArgs e)
    {
        _showHud = !_showHud;
        MiShowHud.IsChecked = _showHud;
        UpdateHudVisibility();
    }

    private void MiHideBarInFs_Click(object sender, RoutedEventArgs e)
    {
        _hideTopBarInFullscreen = !_hideTopBarInFullscreen;
        MiHideBarInFs.IsChecked = _hideTopBarInFullscreen;
        if (_isFullscreen) ToolbarRow.Height = new GridLength(_hideTopBarInFullscreen ? 0 : 38);
    }

    private void MiOpenDiagLog_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            string path = PcClientDiagLogger.LogFilePath;
            if (!File.Exists(path)) PcClientDiagLogger.Info("Diag", "User opened PC client diagnostic log.");
            Process.Start(new ProcessStartInfo(path) { UseShellExecute = true });
        }
        catch { }
    }

    private void MiCopyDiagLog_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            System.Windows.Clipboard.SetText(PcClientDiagLogger.ReadTailText());
        }
        catch { }
    }

    private void BtnMinimize_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void BtnMaximize_Click(object sender, RoutedEventArgs e)
    {
        if (_isFullscreen) ToggleFullscreen();
        else WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;
    }

    private void BtnFullscreen_Click(object sender, RoutedEventArgs e) => ToggleFullscreen();

    private void MiHideRemoteCursor_Click(object sender, RoutedEventArgs e)
    {
        _hideRemoteCursor = !_hideRemoteCursor;
        MiHideRemoteCursor.IsChecked = _hideRemoteCursor;
        PushStreamConfig();
    }

    private void ToggleFullscreen()
    {
        if (!_isFullscreen)
        {
            _savedWindowState = WindowState;
            _savedResizeMode = ResizeMode;
            if (_isPipMode) { _isPipMode = false; Topmost = false; MiWinPip.IsChecked = false; }

            ViewerChrome.CaptionHeight = 0;
            ViewerChrome.ResizeBorderThickness = new Thickness(0);
            ResizeMode = ResizeMode.NoResize;
            WindowStyle = WindowStyle.None;
            WindowState = WindowState.Maximized;
            RootViewerGrid.Margin = new Thickness(0);
            _isFullscreen = true;
            MiFullscreen.Header = "退出全屏";
            IconFsEnter.Visibility = Visibility.Collapsed;
            IconFsExit.Visibility = Visibility.Visible;
            if (_hideTopBarInFullscreen)
            {
                _fullscreenBarHideTimer.Stop();
                ToolbarRow.Height = new GridLength(0);
            }
        }
        else
        {
            _fullscreenBarHideTimer.Stop();
            _isFullscreen = false;
            ToolbarRow.Height = new GridLength(38);
            ViewerChrome.CaptionHeight = 38;
            ViewerChrome.ResizeBorderThickness = new Thickness(6);
            WindowStyle = WindowStyle.SingleBorderWindow;
            ResizeMode = _savedResizeMode;
            WindowState = _savedWindowState;
            MiFullscreen.Header = "全屏";
            IconFsEnter.Visibility = Visibility.Visible;
            IconFsExit.Visibility = Visibility.Collapsed;
        }
        UpdateHudVisibility();
    }

    private void ShowFullscreenToolbar()
    {
        ToolbarRow.Height = new GridLength(38);
        _fullscreenBarHideTimer.Stop();
        _fullscreenBarHideTimer.Start();
    }

    private void TopToolbar_MouseEnter(object sender, System.Windows.Input.MouseEventArgs e)
    {
        if (_isFullscreen) _fullscreenBarHideTimer.Stop();
    }

    private void TopToolbar_MouseLeave(object sender, System.Windows.Input.MouseEventArgs e)
    {
        if (_isFullscreen && _hideTopBarInFullscreen)
        {
            _fullscreenBarHideTimer.Stop();
            _fullscreenBarHideTimer.Start();
        }
    }

    private void BtnSubmitPin_Click(object sender, RoutedEventArgs e) => SubmitEnteredPin();

    private void PwdPinInput_KeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == Key.Enter) SubmitEnteredPin();
    }

    private void SubmitEnteredPin()
    {
        string pin = PwdPinInput.Password.Trim();
        if (string.IsNullOrEmpty(pin)) return;
        PinPromptPanel.Visibility = Visibility.Collapsed;
        TxtOverlayDetail.Text = "正在验证密码...";
        _session?.SubmitPin(pin);
    }

    private void BtnReconnect_Click(object sender, RoutedEventArgs e) => StartSession();

    private void BtnDisconnect_Click(object sender, RoutedEventArgs e) => Close();

    private void StopSessionOnly()
    {
        var s = _session;
        _session = null;
        if (s != null)
        {
            try { s.SendShortcut("RELEASE_ALL_INPUT"); } catch { }
            if (_autoLockOnDisconnect && s.IsAuthenticated)
            {
                try { s.SendShortcut("LOCK_PC"); Thread.Sleep(40); } catch { }
            }
            try { s.Dispose(); } catch { }
        }
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        _fullscreenBarHideTimer.Stop();
        _videoHost.SetRelativeMouseLock(false);
        StopSessionOnly();

        if (_hudWindow != null)
        {
            try { _hudWindow.Close(); } catch { }
            _hudWindow = null;
        }

        if (_clipboardListenerAdded)
        {
            try
            {
                var hwnd = new WindowInteropHelper(this).Handle;
                if (hwnd != IntPtr.Zero) RemoveClipboardFormatListener(hwnd);
            }
            catch { }
            _clipboardListenerAdded = false;
        }
        _hwndSource?.RemoveHook(WindowMessageHook);

        try { _decoder.Dispose(); } catch { }
        try { _audioPlayer.Dispose(); } catch { }
        try { _renderer.Dispose(); } catch { }
        base.OnClosing(e);
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    [DllImport("user32.dll")]
    private static extern short GetKeyState(int nVirtKey);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool AddClipboardFormatListener(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);
}
