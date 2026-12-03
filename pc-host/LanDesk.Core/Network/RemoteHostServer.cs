using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Audio;
using LanDesk.Core.Capture;
using LanDesk.Core.Codecs;
using LanDesk.Core.Input;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Network;

public sealed record AssistRequest(
    string ClientName,
    string ClientEndpoint,
    string AssistCode);

public sealed record AssistDecision(
    bool Approved,
    bool AllowControl = true,
    bool AllowAudio = true,
    bool AllowClipboard = true);

public sealed record SessionTelemetry(
    bool Connected,
    string ClientName,
    string ClientEndpoint,
    string CodecName,
    string CaptureBackend,
    int VideoWidth,
    int VideoHeight,
    double Fps,
    double BitrateMbps,
    bool AudioActive,
    bool PrivacyScreenActive = false,
    bool HostAudioMuted = false,
    bool DisplayModeMatched = false);

public sealed class RemoteHostServer : IDisposable
{
    private readonly record struct OutboundPacket(
        PacketType Type,
        byte[] Payload,
        byte Flags = 0,
        ushort Aux = 0,
        uint TimestampMs = 0);

    private readonly HostSettings _settings;
    private readonly ScreenCaptureEngine _capture;
    private readonly Win32InputInjector _input = new();
    private readonly PrivacyScreenController _privacyScreen = new();
    private readonly HostAudioMuteController _hostAudioMute = new();
    private readonly DisplayModeController _displayMode = new();
    private readonly HostCursorHider _cursorHider = new();

    private TcpListener? _listener;
    private CancellationTokenSource? _serverCts;
    private CancellationTokenSource? _activeSessionCts;
    private Task? _acceptTask;
    private readonly object _sessionLock = new();

    public event Action<string>? LogMessage;
    public event Action<SessionTelemetry>? TelemetryUpdated;
    public Func<AssistRequest, CancellationToken, Task<AssistDecision>>? AssistApprovalHandler { get; set; }

    public bool IsRunning => _listener != null;
    public bool HasActiveClient { get; private set; }
    public bool IsPrivacyScreenActive => _privacyScreen.IsActive;
    public bool IsHostAudioMuted => _hostAudioMute.IsHostMuted;
    public bool IsDisplayModeMatched => _displayMode.IsModified;

    public bool SetPrivacyScreen(bool enabled)
    {
        bool ok = _privacyScreen.SetEnabled(enabled, out var msg);
        EmitLog(msg);
        return ok;
    }

    public RemoteHostServer(HostSettings settings, ScreenCaptureEngine capture)
    {
        _settings = settings;
        _capture = capture;
    }

    public void Start()
    {
        Stop();
        _serverCts = new CancellationTokenSource();
        bool dualStack = false;
        try
        {
            // Dual-Stack IPv6 + IPv4 listener: accepts BOTH local LAN IPv4 AND public WAN IPv6 direct connections!
            _listener = TcpListener.Create(_settings.TcpPort);
            _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _listener.Start();
            dualStack = true;
        }
        catch
        {
            _listener = new TcpListener(IPAddress.Any, _settings.TcpPort);
            _listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _listener.Start();
        }
        _acceptTask = Task.Run(() => AcceptLoopAsync(_serverCts.Token));
        EmitLog($"远程服务已监听 TCP 端口 {_settings.TcpPort} ({(dualStack ? "IPv4+IPv6 双栈直连" : "IPv4 直连")} + GPU 硬件 H.264/HEVC + 48kHz 音频)");
    }

    public void DisconnectCurrentClient()
    {
        lock (_sessionLock)
        {
            try { _activeSessionCts?.Cancel(); } catch { }
        }
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _listener != null)
        {
            try
            {
                var tcpClient = await _listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                bool isDirectIpv6 = false;
                if (tcpClient.Client.RemoteEndPoint is IPEndPoint rep &&
                    rep.AddressFamily == AddressFamily.InterNetworkV6 &&
                    !rep.Address.IsIPv4MappedToIPv6 &&
                    !IPAddress.IsLoopback(rep.Address))
                {
                    isDirectIpv6 = true;
                }
                var transport = new LanTcpTransport(tcpClient, isDirectIpv6 ? "Direct-IPv6" : "LAN-TCP");
                _ = Task.Run(() => DispatchIncomingConnectionAsync(transport, ct));
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception ex)
            {
                EmitLog($"接收连接异常: {ex.Message}");
                await Task.Delay(200, ct).ConfigureAwait(false);
            }
        }
    }

    private async Task DispatchIncomingConnectionAsync(IRemoteTransport transport, CancellationToken serverCt)
    {
        PacketFrame? firstPacket;
        try
        {
            using var firstTimeout = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
            firstTimeout.CancelAfter(TimeSpan.FromSeconds(8));
            firstPacket = await PacketCodec.ReadPacketAsync(transport.Stream, firstTimeout.Token).ConfigureAwait(false);
        }
        catch
        {
            await transport.DisposeAsync().ConfigureAwait(false);
            return;
        }

        if (firstPacket == null)
        {
            await transport.DisposeAsync().ConfigureAwait(false);
            return;
        }

        if (firstPacket.Value.Type == PacketType.DiscoveryQuery)
        {
            try
            {
                var displays = _capture.GetDisplays();
                var active = _capture.GetActiveDisplay();
                var dto = new DiscoveryHostDto
                {
                    Magic = ProtocolConstants.DiscoveryHostMagic,
                    DeviceId = _settings.DeviceId,
                    HostName = Environment.MachineName,
                    Ips = NetworkHelper.GetOrderedLanIps(),
                    MacAddress = NetworkHelper.GetPrimaryPhysicalMacAddress(),
                    Port = _settings.TcpPort,
                    ScreenWidth = active.Width,
                    ScreenHeight = active.Height,
                    MonitorCount = displays.Count,
                    RequiresPin = _settings.RequirePin,
                    Version = "5.9.0"
                };
                await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.DiscoveryQuery, dto, 0, serverCt).ConfigureAwait(false);
            }
            catch { }
            finally
            {
                await transport.DisposeAsync().ConfigureAwait(false);
            }
            return;
        }

        if (firstPacket.Value.Type == PacketType.WallpaperQuery)
        {
            try
            {
                var wpBytes = WallpaperCapturer.GetWallpaperThumbnailJpeg() ?? Array.Empty<byte>();
                await PacketCodec.WritePacketAsync(transport.Stream, PacketType.WallpaperThumb, wpBytes, 0, 0, 0, serverCt).ConfigureAwait(false);
            }
            catch { }
            finally
            {
                await transport.DisposeAsync().ConfigureAwait(false);
            }
            return;
        }

        if (firstPacket.Value.Type != PacketType.Hello)
        {
            await transport.DisposeAsync().ConfigureAwait(false);
            return;
        }

        CancellationTokenSource sessionCts;
        lock (_sessionLock)
        {
            try { _activeSessionCts?.Cancel(); } catch { }
            sessionCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
            _activeSessionCts = sessionCts;
        }

        await HandleSessionAsync(transport, firstPacket.Value, sessionCts.Token).ConfigureAwait(false);
    }

    public async Task AcceptExternalTransportAsync(IRemoteTransport transport, int? bitrateCapKbps, CancellationToken serverCt)
    {
        CancellationTokenSource sessionCts;
        lock (_sessionLock)
        {
            try { _activeSessionCts?.Cancel(); } catch { }
            sessionCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
            _activeSessionCts = sessionCts;
        }
        await HandleSessionAsync(transport, null, sessionCts.Token, bitrateCapKbps).ConfigureAwait(false);
    }

    public async Task HandleSessionAsync(IRemoteTransport transport, PacketFrame? preReadHello, CancellationToken ct, int? bitrateCapKbps = null)
    {
        WasapiAudioCapturer? audioCapturer = null;
        IVideoEncoder? encoder = null;
        VirtualGamepadInjector? gamepadInjector = null;
        FileTransferEngine? fileEngine = null;
        string clientName = "未知设备";
        bool timerBoosted = false;
        Action<string>? uipiHandler = null;
        Action<List<DisplayInfoDto>, int>? displaysChangedHandler = null;

        // Priority outbound queues (ZERO lock contention with receiveTask!)
        var controlQueue = new ConcurrentQueue<OutboundPacket>();
        var audioQueue = new ConcurrentQueue<OutboundPacket>();
        var fileQueue = new ConcurrentQueue<OutboundPacket>();
        var videoQueue = new ConcurrentQueue<OutboundPacket>();
        // Depth-8 zero-bubble video pipeline: overlaps 2-thread DXGI capture, Dual-VCN 4K async AMD AMF encode (inFlight=6),
        // and Wi-Fi 6 AMPDU bursts cleanly at 4K/2K 120-144 FPS without stalling while AIMD pins RTT low!
        var videoSlotFree = new SemaphoreSlim(8, 8);
        var writerSignal = new SemaphoreSlim(0, int.MaxValue);
        int liveClientRttMs = 0;
        long lastVideoWriteMs = 0;
        long totalVideoBytesSentWindow = 0;
        long congestionDrainPauseUntilMs = 0;
        long lastActivityTickMs = Environment.TickCount64;
        string? lastSyncedClipboard = null;

        void EnqueueControl(PacketType type, byte[] payload, byte flags = 0, ushort aux = 0, uint ts = 0)
        {
            controlQueue.Enqueue(new OutboundPacket(type, payload, flags, aux, ts));
            writerSignal.Release();
        }

        void EnqueueControlJson<T>(PacketType type, T obj)
        {
            var bytes = JsonSerializer.SerializeToUtf8Bytes(obj, PacketCodec.JsonOptions);
            EnqueueControl(type, bytes);
        }

        void EnqueueAudio(byte[] payload)
        {
            // Keep at most 3 queued audio chunks (60ms) so audio never lags behind video
            while (audioQueue.Count >= 3) audioQueue.TryDequeue(out _);
            audioQueue.Enqueue(new OutboundPacket(PacketType.AudioFrame, payload));
            writerSignal.Release();
        }

        Task<bool> EnqueueFileAsync(PacketType type, byte[] payload, CancellationToken token)
        {
            if (token.IsCancellationRequested) return Task.FromResult(false);
            // Smooth pacing so large file transfers never starve input/video
            return Task.Run(async () =>
            {
                while (fileQueue.Count >= 16 && !token.IsCancellationRequested)
                    await Task.Delay(4, token).ConfigureAwait(false);
                if (token.IsCancellationRequested) return false;
                fileQueue.Enqueue(new OutboundPacket(type, payload));
                writerSignal.Release();
                return true;
            }, token);
        }

        try
        {
            EmitLog($"收到连接请求: {transport.RemoteEndpointDescription} ({transport.TransportName})");

            // 1. Read HELLO
            PacketFrame? firstPacket = preReadHello;
            if (firstPacket == null)
            {
                using var handshakeTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
                handshakeTimeout.CancelAfter(TimeSpan.FromSeconds(10));
                firstPacket = await PacketCodec.ReadPacketAsync(transport.Stream, handshakeTimeout.Token).ConfigureAwait(false);
            }
            if (firstPacket == null || firstPacket.Value.Type != PacketType.Hello)
            {
                EmitLog("握手失败: 未收到 HELLO 包");
                return;
            }

            var hello = PacketCodec.DeserializeJson<HelloDto>(firstPacket.Value.Payload) ?? new HelloDto();
            clientName = string.IsNullOrWhiteSpace(hello.ClientName) ? "Android" : hello.ClientName;

            bool grantedControl = true;
            bool grantedAudio = true;
            bool grantedClipboard = _settings.AllowClipboardSync;

            // 2. Authentication (synchronous single writer phase before streaming starts)
            bool isAssistSession = string.Equals(hello.SessionType, "assist", StringComparison.OrdinalIgnoreCase);
            if (isAssistSession)
            {
                if (!string.IsNullOrWhiteSpace(hello.TargetDeviceId))
                {
                    string normTarget = hello.TargetDeviceId.Replace("-", "").Replace(" ", "");
                    string normSelf = _settings.DeviceId.Replace("-", "").Replace(" ", "");
                    if (!string.Equals(normTarget, normSelf, StringComparison.OrdinalIgnoreCase))
                    {
                        await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
                        {
                            Accepted = false,
                            ErrorCode = "DEVICE_ID_MISMATCH",
                            ErrorMessage = "设备 ID 不匹配，请核对电脑端 9 位设备码"
                        }, 0, ct).ConfigureAwait(false);
                        return;
                    }
                }

                if (!_settings.ValidateAssistCode(hello.AssistCode))
                {
                    await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
                    {
                        Accepted = false,
                        ErrorCode = "INVALID_ASSIST_CODE",
                        ErrorMessage = "临时协助验证码错误或已过期，请查看电脑端最新验证码"
                    }, 0, ct).ConfigureAwait(false);
                    return;
                }

                await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
                {
                    Accepted = false,
                    WaitingApproval = true,
                    ApprovalMessage = "验证码已通过，正在等待电脑端确认本次协助权限...",
                    HostName = Environment.MachineName,
                    DeviceId = _settings.DeviceId
                }, 0, ct).ConfigureAwait(false);
                EmitLog($"收到临时协助申请: {clientName} ({transport.RemoteEndpointDescription})，等待本机确认...");

                AssistDecision decision;
                if (AssistApprovalHandler != null)
                {
                    using var approveCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    approveCts.CancelAfter(TimeSpan.FromSeconds(45));
                    try
                    {
                        decision = await AssistApprovalHandler(
                            new AssistRequest(clientName, transport.RemoteEndpointDescription, hello.AssistCode ?? ""),
                            approveCts.Token).ConfigureAwait(false);
                    }
                    catch { decision = new AssistDecision(false); }
                }
                else decision = new AssistDecision(true);

                if (!decision.Approved)
                {
                    await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
                    {
                        Accepted = false,
                        ErrorCode = "ASSIST_REJECTED",
                        ErrorMessage = "电脑端已拒绝本次临时协助申请（或确认超时）"
                    }, 0, ct).ConfigureAwait(false);
                    return;
                }

                grantedControl = decision.AllowControl;
                grantedAudio = decision.AllowAudio;
                grantedClipboard = decision.AllowClipboard;
                _settings.RefreshAssistCode();
            }
            else if (_settings.RequirePin)
            {
                bool authed = !string.IsNullOrEmpty(hello.DirectPin) &&
                              string.Equals(hello.DirectPin.Trim(), _settings.Pin.Trim(), StringComparison.Ordinal);

                if (!authed)
                {
                    string nonce = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();
                    await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
                    {
                        Accepted = false,
                        AuthRequired = true,
                        AuthNonce = nonce,
                        HostName = Environment.MachineName,
                        DeviceId = _settings.DeviceId
                    }, 0, ct).ConfigureAwait(false);

                    using var authTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    authTimeout.CancelAfter(TimeSpan.FromSeconds(60));

                    PacketFrame? authPacket = null;
                    while (!authTimeout.IsCancellationRequested)
                    {
                        var candidate = await PacketCodec.ReadPacketAsync(transport.Stream, authTimeout.Token).ConfigureAwait(false);
                        if (candidate == null || candidate.Value.Type == PacketType.Disconnect)
                        {
                            authPacket = null;
                            break;
                        }
                        if (candidate.Value.Type == PacketType.AuthResponse)
                        {
                            authPacket = candidate;
                            break;
                        }
                        if (candidate.Value.Type == PacketType.Ping)
                        {
                            await PacketCodec.WritePacketAsync(transport.Stream, PacketType.Pong, candidate.Value.Payload, 0, 0, 0, authTimeout.Token).ConfigureAwait(false);
                        }
                    }

                    if (authPacket == null) return;
                    var authResp = PacketCodec.DeserializeJson<AuthResponseDto>(authPacket.Value.Payload);
                    string expectedProof = HostSettings.ComputePinProof(nonce, _settings.Pin);
                    if (authResp == null || !string.Equals(authResp.Proof, expectedProof, StringComparison.OrdinalIgnoreCase))
                    {
                        await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
                        {
                            Accepted = false,
                            ErrorCode = "INVALID_PIN",
                            ErrorMessage = "连接密码错误，请核对电脑端 6 位密码"
                        }, 0, ct).ConfigureAwait(false);
                        return;
                    }
                }
            }

            // 3. Negotiate capture, GPU hardware encoder & stream settings
            SystemPerformanceHelper.ApplyHostRealtimeOptimizations();
            if (TimeBeginPeriod(1) == 0) timerBoosted = true;
            // Actively wake DPMS-asleep monitor BEFORE DXGI Desktop Duplication init -> eliminates black screen on idle PC!
            PowerControlHelper.WakeDisplay();

            var displays = _capture.RefreshDisplays();
            var activeDisplay = _capture.GetActiveDisplay();
            var hostCaps = HardwareCapabilityProbe.Probe(displays);

            // Warm up DXGI D3D11 device so HardwareMfVideoEncoder binds the exact same GPU for Zero-Copy VRAM encoding!
            _capture.EnsureDxgiDeviceReady();

            int maxWidth = Math.Clamp(hello.MaxWidth > 0 ? hello.MaxWidth : _settings.DefaultMaxWidth, 480, 3840);
            int targetFps = Math.Clamp(hello.Fps > 0 ? hello.Fps : _settings.DefaultFps, 10, 144);
            int bitrateKbps = Math.Clamp(hello.BitrateKbps > 0 ? hello.BitrateKbps : _settings.DefaultBitrateKbps, 500, 500_000);
            if (bitrateCapKbps.HasValue && bitrateCapKbps.Value > 0)
            {
                bitrateKbps = Math.Min(bitrateKbps, Math.Max(400, bitrateCapKbps.Value - 200));
                maxWidth = Math.Min(maxWidth, 1280);
                targetFps = Math.Min(targetFps, 25);
            }
            int jpegQuality = Math.Clamp(hello.JpegQuality > 0 ? hello.JpegQuality : 72, 25, 96);
            bool audioWanted = hello.AudioEnabled && _settings.EnableAudio && grantedAudio;
            string wantedCodec = NormalizeCodecPreference(hello.PreferredCodec, _settings.PreferHardwareOrH264);
            bool sessionClipboardEnabled = grantedClipboard;

            // Snapshot real system/custom .ani cursor shapes BEFORE blanking the PC cursor for Virtual Mouse!
            using var cursorCapturer = new CursorShapeCapturer();

            // Honor Virtual Mouse cursor-hide immediately on initial handshake (zero double-cursor on connect!)
            if (hello.HideRemoteCursor)
            {
                _capture.HideCursorInVideo = true;
                _cursorHider.SetHidden(true);
                cursorCapturer.IsSystemCursorHiddenByHost = _cursorHider.IsHidden;
            }
            else
            {
                _capture.HideCursorInVideo = false;
                _cursorHider.SetHidden(false);
                cursorCapturer.IsSystemCursorHiddenByHost = false;
            }

            var (videoW, videoH) = _capture.ComputeOutputSize(activeDisplay.Width, activeDisplay.Height, maxWidth);
            encoder = CreateEncoderWithFallback(wantedCodec, videoW, videoH, targetFps, bitrateKbps, jpegQuality);

            string negotiatedCodec = encoder.CodecId switch
            {
                ProtocolConstants.VideoCodecHevc => "hevc",
                ProtocolConstants.VideoCodecH264 => "h264",
                _ => "jpeg"
            };

            await PacketCodec.WriteJsonAsync(transport.Stream, PacketType.HelloAck, new HelloAckDto
            {
                Accepted = true,
                AuthRequired = false,
                HostName = Environment.MachineName,
                DeviceId = _settings.DeviceId,
                Displays = displays,
                ActiveDisplayId = activeDisplay.Id,
                Codec = negotiatedCodec,
                VideoWidth = videoW,
                VideoHeight = videoH,
                Fps = targetFps,
                AudioEnabled = audioWanted,
                IsElevated = FirewallHelper.IsAdministrator(),
                ViewOnlyGranted = !grantedControl,
                ClipboardGranted = grantedClipboard,
                Capabilities = hostCaps
            }, 0, ct).ConfigureAwait(false);

            using var sessionLinked = CancellationTokenSource.CreateLinkedTokenSource(ct);
            var sessionToken = sessionLinked.Token;
            var swClock = Stopwatch.StartNew();

            uipiHandler = msg =>
            {
                EmitLog($"⚠️ {msg}");
                EnqueueControl(PacketType.HostNotice, Encoding.UTF8.GetBytes(msg));
            };
            _input.InputWarning += uipiHandler;

            gamepadInjector = new VirtualGamepadInjector(_input, EmitLog);
            fileEngine = new FileTransferEngine(
                (type, data) => EnqueueFileAsync(type, data, sessionToken),
                EmitLog,
                _settings.FileTransferDirectory);

            HasActiveClient = true;
            EmitLog($"已连接: {clientName} ({transport.RemoteEndpointDescription}) | 编码: {encoder.CodecName} | {videoW}x{videoH} @{targetFps}fps {bitrateKbps / 1000.0:0.0}Mbps");

            // 4. Dedicated Single Outbound Socket Writer Task (Priority: Control > Audio > Video > File)
            var writerTask = Task.Run(async () =>
            {
                try
                {
                    while (!sessionToken.IsCancellationRequested)
                    {
                        await writerSignal.WaitAsync(sessionToken).ConfigureAwait(false);

                        while (!sessionToken.IsCancellationRequested)
                        {
                            if (controlQueue.TryDequeue(out var ctrl))
                            {
                                await PacketCodec.WritePacketAsync(transport.Stream, ctrl.Type, ctrl.Payload, ctrl.Flags, ctrl.Aux, ctrl.TimestampMs, sessionToken).ConfigureAwait(false);
                                continue;
                            }

                            if (audioQueue.TryDequeue(out var aud))
                            {
                                await PacketCodec.WritePacketAsync(transport.Stream, aud.Type, aud.Payload, 0, 0, 0, sessionToken).ConfigureAwait(false);
                                continue;
                            }

                            if (videoQueue.TryDequeue(out var vid))
                            {
                                long wt0 = Stopwatch.GetTimestamp();
                                try
                                {
                                    await PacketCodec.WritePacketAsync(transport.Stream, vid.Type, vid.Payload, vid.Flags, vid.Aux, vid.TimestampMs, sessionToken).ConfigureAwait(false);
                                }
                                finally
                                {
                                    long writeMs = (Stopwatch.GetTimestamp() - wt0) * 1000L / Stopwatch.Frequency;
                                    Volatile.Write(ref lastVideoWriteMs, writeMs);
                                    Interlocked.Add(ref totalVideoBytesSentWindow, vid.Payload.Length);
                                    videoSlotFree.Release();
                                }
                                continue;
                            }

                            if (fileQueue.TryDequeue(out var fl))
                            {
                                await PacketCodec.WritePacketAsync(transport.Stream, fl.Type, fl.Payload, fl.Flags, fl.Aux, fl.TimestampMs, sessionToken).ConfigureAwait(false);
                                continue;
                            }

                            break;
                        }
                    }
                }
                catch (OperationCanceledException) { }
                catch (Exception)
                {
                    sessionLinked.Cancel();
                }
            }, sessionToken);

            // Mutable live stream config
            var cfgLock = new object();
            bool configDirty = false;
            bool forceImmediateFrame = true;
            bool forceCursorResend = true;
            bool audioRunning = false;

            // Push real PC desktop wallpaper thumbnail asynchronously right after connect (for 5G/cloud & offline cache!)
            _ = Task.Run(() =>
            {
                try
                {
                    var wpBytes = WallpaperCapturer.GetWallpaperThumbnailJpeg();
                    if (wpBytes != null && wpBytes.Length > 200 && !sessionToken.IsCancellationRequested)
                    {
                        EnqueueControl(PacketType.WallpaperThumb, wpBytes, 0, 0, (uint)swClock.ElapsedMilliseconds);
                    }
                }
                catch { }
            }, sessionToken);

            void StartOrStopAudio(bool enable)
            {
                if (enable && !audioRunning)
                {
                    audioCapturer = new WasapiAudioCapturer();
                    audioCapturer.AudioDeviceChanged += newDev =>
                    {
                        EmitLog($"音频播放设备自动切换: {newDev}");
                    };
                    audioCapturer.AudioChunkReady += pcm =>
                    {
                        if (sessionToken.IsCancellationRequested) return;
                        var payload = PacketCodec.BuildAudioFramePayload(
                            WasapiAudioCapturer.TargetSampleRate,
                            WasapiAudioCapturer.TargetChannels,
                            WasapiAudioCapturer.TargetBitsPerSample,
                            pcm);
                        EnqueueAudio(payload);
                    };
                    audioRunning = audioCapturer.TryStart();
                    if (!audioRunning)
                    {
                        audioCapturer.Dispose();
                        audioCapturer = null;
                    }
                }
                else if (!enable && audioRunning)
                {
                    audioCapturer?.Dispose();
                    audioCapturer = null;
                    audioRunning = false;
                }
            }

            StartOrStopAudio(audioWanted);

            // Auto-notify phone whenever Windows resolution / fullscreen game / monitor layout changes!
            displaysChangedHandler = (newDisplays, newActiveId) =>
            {
                if (sessionToken.IsCancellationRequested) return;
                lock (cfgLock)
                {
                    configDirty = true;
                    forceImmediateFrame = true;
                }
                EnqueueControlJson(PacketType.DisplayList, new
                {
                    displays = newDisplays,
                    activeDisplayId = newActiveId
                });
            };
            _capture.DisplaysChanged += displaysChangedHandler;

            // 5. TRUE 2-THREAD DECOUPLED ASYNC VIDEO PIPELINE (120 / 144 FPS Locked!):
            //    Thread A (LanDesk-VideoCaptureSubmit): DXGI Capture + 3D Shader NV12 (0.2ms) + Non-Blocking AMF Submit (0.1ms) + Exact HighResTimer Pacing
            //    Thread B (LanDesk-VideoEncodeDrain):   Dedicated Native AMF QueryOutput drain -> videoQueue -> Socket Writer
            //    Result: Zero serial capture-vs-encode blocking; DWM VSync, GPU 3D Shader, VCN Encode, and Wi-Fi send 100% overlap!
            var videoTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var videoThread = new Thread(() =>
            {
                IntPtr mmcssHandle = IntPtr.Zero;
                IntPtr hiResTimer = SystemPerformanceHelper.CreateHighResTimer();
                CancellationTokenSource? asyncDrainCts = null;
                Thread? asyncDrainThread = null;
                NativeAmfVideoEncoder? asyncDrainBoundEncoder = null;

                int framesInWindow = 0;
                long bytesInWindow = 0;
                int videoSeqCounter = 0;
                int lastSubmittedDisplayId = _capture.GetActiveDisplay().Id;
                long lastEmitTickMs = Environment.TickCount64;

                void EnqueueEncodedPacketFromAnyThread(EncodedVideoPacket pkt, int dispId)
                {
                    var payload = PacketCodec.BuildVideoFramePayload(
                        (ushort)pkt.Width,
                        (ushort)pkt.Height,
                        pkt.CodecId,
                        pkt.Flags,
                        (ushort)dispId,
                        pkt.Data);

                    ushort seq = (ushort)Interlocked.Increment(ref videoSeqCounter);
                    videoQueue.Enqueue(new OutboundPacket(
                        PacketType.VideoFrame,
                        payload,
                        pkt.Flags,
                        seq,
                        (uint)swClock.ElapsedMilliseconds));
                    writerSignal.Release();

                    Interlocked.Increment(ref framesInWindow);
                    Interlocked.Add(ref bytesInWindow, payload.Length);
                    Volatile.Write(ref lastEmitTickMs, Environment.TickCount64);
                }

                void StopAsyncDrain()
                {
                    var ctsLocal = asyncDrainCts;
                    var thrLocal = asyncDrainThread;
                    asyncDrainCts = null;
                    asyncDrainThread = null;
                    asyncDrainBoundEncoder = null;
                    if (ctsLocal != null)
                    {
                        try { ctsLocal.Cancel(); } catch { }
                    }
                    if (thrLocal != null && thrLocal.IsAlive)
                    {
                        try { thrLocal.Join(300); } catch { }
                    }
                    try { ctsLocal?.Dispose(); } catch { }
                }

                void EnsureAsyncDrain(NativeAmfVideoEncoder amf)
                {
                    if (ReferenceEquals(asyncDrainBoundEncoder, amf) && asyncDrainThread?.IsAlive == true) return;
                    StopAsyncDrain();
                    var drainCts = CancellationTokenSource.CreateLinkedTokenSource(sessionToken);
                    var dCt = drainCts.Token;
                    asyncDrainCts = drainCts;
                    asyncDrainBoundEncoder = amf;
                    asyncDrainThread = new Thread(() =>
                    {
                        IntPtr drainMmcss = IntPtr.Zero;
                        try
                        {
                            uint idx = 0;
                            try { drainMmcss = AvSetMmThreadCharacteristicsW("Games", ref idx); } catch { }
                            while (!dCt.IsCancellationRequested)
                            {
                                var pkt = amf.WaitForNextEncodedPacket(dCt);
                                if (pkt == null || pkt.Data.Length == 0) continue;
                                videoSlotFree.Wait(dCt);
                                EnqueueEncodedPacketFromAnyThread(pkt, Volatile.Read(ref lastSubmittedDisplayId));
                            }
                        }
                        catch (OperationCanceledException) { }
                        catch { }
                        finally
                        {
                            if (drainMmcss != IntPtr.Zero) { try { AvRevertMmThreadCharacteristics(drainMmcss); } catch { } }
                        }
                    })
                    {
                        Name = "LanDesk-VideoEncodeDrain",
                        IsBackground = true,
                        Priority = ThreadPriority.AboveNormal
                    };
                    asyncDrainThread.Start();
                }

                try
                {
                    uint mmcssIdx = 0;
                    try { mmcssHandle = AvSetMmThreadCharacteristicsW("Games", ref mmcssIdx); } catch { }
                    var statSw = Stopwatch.StartNew();
                    long nextFrameDeadlineTicks = Stopwatch.GetTimestamp();
                    bool isWanDirect = transport.TransportName.Contains("IPv6", StringComparison.OrdinalIgnoreCase) ||
                                       transport.TransportName.Contains("P2P", StringComparison.OrdinalIgnoreCase);
                    // On 5G WAN Direct/P2P, start initial IDR cleanly at <= 60 Mbps then ramp immediately up to full user bitrate (100-500 Mbps)!
                    int effectiveBitrateKbps = isWanDirect && !bitrateCapKbps.HasValue
                        ? Math.Min(bitrateKbps, 60_000)
                        : bitrateKbps;
                    int lastUserBitrateKbps = bitrateKbps;
                    int vcnWarmupBurstRemaining = (videoW >= 3840 && targetFps >= 90) ? 6 : 0;
                    int baselineRttMs = 0;
                    double emaWriteMs = 0;
                    long lastCcCheckMs = 0;
                    long lastCongestionMs = 0;
                    long ccByteWindowStartMs = swClock.ElapsedMilliseconds;

                    while (!sessionToken.IsCancellationRequested)
                    {
                        int curMaxW, curFps, curBitrate, curJpegQ;
                        string curCodec;
                        bool rebuild;
                        bool forceNow;

                        lock (cfgLock)
                        {
                            curMaxW = maxWidth;
                            curFps = targetFps;
                            curBitrate = bitrateKbps;
                            curJpegQ = jpegQuality;
                            curCodec = wantedCodec;
                            rebuild = configDirty;
                            forceNow = forceImmediateFrame;
                            configDirty = false;
                            forceImmediateFrame = false;
                        }

                        if (curBitrate != lastUserBitrateKbps)
                        {
                            lastUserBitrateKbps = curBitrate;
                            effectiveBitrateKbps = curBitrate;
                        }

                        // Real-time Anti-Bufferbloat Congestion Controller (Baseline-RTT-Aware AIMD for LAN Wi-Fi AND 5G WAN P2P/IPv6!)
                        long nowElapsedMs = swClock.ElapsedMilliseconds;
                        if (nowElapsedMs < Volatile.Read(ref congestionDrainPauseUntilMs))
                        {
                            Thread.Sleep(6);
                            continue;
                        }

                        if (nowElapsedMs - lastCcCheckMs >= 250 && encoder != null && !bitrateCapKbps.HasValue)
                        {
                            long dtWindow = Math.Max(1, nowElapsedMs - ccByteWindowStartMs);
                            long sentBytes = Interlocked.Exchange(ref totalVideoBytesSentWindow, 0);
                            ccByteWindowStartMs = nowElapsedMs;
                            lastCcCheckMs = nowElapsedMs;

                            int actualWireKbps = (int)Math.Clamp(sentBytes * 8L / dtWindow, 1000L, 500_000L);
                            long wMs = Volatile.Read(ref lastVideoWriteMs);
                            emaWriteMs = emaWriteMs * 0.55 + wMs * 0.45;
                            int rttMs = Volatile.Read(ref liveClientRttMs);
                            if (rttMs > 0)
                            {
                                if (baselineRttMs == 0 || rttMs < baselineRttMs)
                                    baselineRttMs = Math.Clamp(rttMs, 2, isWanDirect ? 75 : 20);
                            }
                            int queueDelayMs = (rttMs > 0 && baselineRttMs > 0) ? Math.Max(0, rttMs - baselineRttMs) : rttMs;
                            int severeQueueThresh = isWanDirect ? 105 : 95;
                            int mildQueueThresh = isWanDirect ? 55 : 48;
                            int cleanQueueThresh = isWanDirect ? 28 : 22;
                            long severeWriteThresh = isWanDirect ? 75 : 85;
                            long mildWriteThresh = isWanDirect ? 32 : 28;

                            if (queueDelayMs >= severeQueueThresh || wMs >= severeWriteThresh || emaWriteMs >= (isWanDirect ? 45.0 : 42.0))
                            {
                                int wireSafe = Math.Max(6_000, (int)(actualWireKbps * 0.78));
                                int stepped = Math.Max(6_000, effectiveBitrateKbps * 68 / 100);
                                int nextBr = Math.Min(effectiveBitrateKbps, Math.Min(wireSafe, stepped));
                                if (nextBr != effectiveBitrateKbps)
                                {
                                    effectiveBitrateKbps = nextBr;
                                    encoder.UpdateDynamicBitrate(effectiveBitrateKbps);
                                }
                                lastCongestionMs = nowElapsedMs;
                                // Only pause encoding when standing RTT queue is genuinely backed up (never on a single 4K IDR burst!)
                                if (queueDelayMs >= severeQueueThresh || emaWriteMs >= 45.0)
                                    Volatile.Write(ref congestionDrainPauseUntilMs, nowElapsedMs + 14);
                            }
                            else if (queueDelayMs >= mildQueueThresh || wMs >= mildWriteThresh || emaWriteMs >= (isWanDirect ? 22.0 : 18.0))
                            {
                                int wireSafe = Math.Max(8_000, (int)(actualWireKbps * 0.90));
                                int stepped = Math.Max(8_000, effectiveBitrateKbps * 82 / 100);
                                int nextBr = Math.Min(effectiveBitrateKbps, Math.Min(wireSafe, stepped));
                                if (nextBr != effectiveBitrateKbps)
                                {
                                    effectiveBitrateKbps = nextBr;
                                    encoder.UpdateDynamicBitrate(effectiveBitrateKbps);
                                }
                                lastCongestionMs = nowElapsedMs;
                            }
                            else if (effectiveBitrateKbps < curBitrate &&
                                     (queueDelayMs <= cleanQueueThresh) &&
                                     emaWriteMs <= (isWanDirect ? 10.0 : 7.5) &&
                                     (nowElapsedMs - lastCongestionMs) >= (isWanDirect ? 850 : 1200))
                            {
                                int nextBr = Math.Min(curBitrate, Math.Max(effectiveBitrateKbps + 16_000, effectiveBitrateKbps * 135 / 100));
                                effectiveBitrateKbps = nextBr;
                                encoder.UpdateDynamicBitrate(effectiveBitrateKbps);
                                lastCongestionMs = nowElapsedMs - 400;
                            }
                        }

                        bool frameSubmittedOrSent = false;

                        if (rebuild && encoder != null)
                        {
                            StopAsyncDrain();
                            var disp = _capture.GetActiveDisplay();
                            var (rw, rh) = _capture.ComputeOutputSize(disp.Width, disp.Height, curMaxW);
                            encoder.Dispose();
                            encoder = CreateEncoderWithFallback(curCodec, rw, rh, curFps, curBitrate, curJpegQ);
                            vcnWarmupBurstRemaining = (rw >= 3840 && curFps >= 90) ? 6 : 0;
                            forceNow = true;
                        }

                        // DWM-Synchronized Early-Wake Active-Cadence Pacing (True Glass-Smooth 2K/4K @ 120/144 FPS!):
                        // - Prevents Xiaomi HyperOS / Samsung LTPO AMOLED from dropping 120Hz -> 60/90Hz while active (< 3s).
                        // - Eliminates 160Hz-vs-120fps duplicate/skip beat-frequency aliasing: we wake up 1.5ms BEFORE
                        //   nextFrameDeadlineTicks and pass dxgiTimeout=2ms to AcquireNextFrame so DXGI wakes on the EXACT
                        //   microsecond DWM presents a brand-new unique frame (zero missed VSyncs, zero stale duplicates!).
                        long nowTick64 = Environment.TickCount64;
                        bool recentlyActive = !bitrateCapKbps.HasValue && curFps >= 90 && (nowTick64 - Volatile.Read(ref lastActivityTickMs)) < 3000;
                        bool wantGpuNv12 = encoder?.PrefersGpuNv12 == true;
                        bool skipUnchanged = !forceNow && !recentlyActive && (nowTick64 - Volatile.Read(ref lastEmitTickMs)) < 250;
                        int frameIntervalMs = Math.Max(4, 1000 / Math.Max(10, curFps));
                        int dxgiTimeout = recentlyActive ? 2 : (curFps >= 90 ? 2 : Math.Min(frameIntervalMs, 8));

                        var frame = _capture.CaptureFrame(
                            curMaxW,
                            dxgiTimeoutMs: dxgiTimeout,
                            preferGpuNv12: wantGpuNv12,
                            skipIfUnchanged: skipUnchanged);

                        if (_capture.LastFrameHadDesktopOrCursorChange)
                        {
                            Volatile.Write(ref lastActivityTickMs, nowTick64);
                        }

                        if (frame == null && encoder != null && asyncDrainThread == null)
                        {
                            // Synchronous encoder flush on idle
                            var flushed = encoder.TryFlushPendingOutput();
                            if (flushed != null && flushed.Data.Length > 0)
                            {
                                videoSlotFree.Wait(sessionToken);
                                EnqueueEncodedPacketFromAnyThread(flushed, _capture.GetActiveDisplay().Id);
                                frameSubmittedOrSent = true;
                            }
                        }
                        else if (frame != null)
                        {
                            var liveD3D = frame.D3DDevice ?? _capture.SharedD3DDevice;
                            bool needDeviceRebind = liveD3D != null && encoder is NativeAmfVideoEncoder amfChk && amfChk.BoundD3DDevice != liveD3D;
                            if (encoder == null || encoder.Width != frame.Width || encoder.Height != frame.Height || needDeviceRebind)
                            {
                                StopAsyncDrain();
                                encoder?.Dispose();
                                encoder = CreateEncoderWithFallback(curCodec, frame.Width, frame.Height, curFps, curBitrate, curJpegQ);
                                if (frame.BgraData == null && !encoder.PrefersGpuNv12)
                                {
                                    frame = _capture.CaptureFrame(curMaxW, 8, preferGpuNv12: false, skipIfUnchanged: false);
                                }
                            }

                            if (frame != null && encoder is NativeAmfVideoEncoder amfAsync)
                            {
                                // FAST PATH: TRUE 2-THREAD ASYNC AMF PIPELINE (~0.15ms submit, zero QueryOutput stall!)
                                Volatile.Write(ref lastSubmittedDisplayId, frame.DisplayId);
                                EnsureAsyncDrain(amfAsync);
                                if (amfAsync.SubmitFrameOnly(frame, swClock.Elapsed.Ticks, sessionToken))
                                {
                                    frameSubmittedOrSent = true;
                                }
                            }
                            else if (frame != null && encoder != null)
                            {
                                // Synchronous fallback path (HardwareMfVideoEncoder / Software H.264 / JPEG)
                                videoSlotFree.Wait(sessionToken);
                                bool slotHandedOff = false;
                                try
                                {
                                    EncodedVideoPacket? encoded = null;
                                    try
                                    {
                                        encoded = encoder.EncodeFrame(frame, swClock.Elapsed.Ticks);
                                    }
                                    catch (Exception ex)
                                    {
                                        EmitLog($"编码器 ({encoder.CodecName}) 异常，自动回退: {ex.Message}");
                                        var prevCodecId = encoder.CodecId;
                                        StopAsyncDrain();
                                        encoder.Dispose();
                                        if (prevCodecId == ProtocolConstants.VideoCodecHevc)
                                        {
                                            lock (cfgLock) { wantedCodec = "h264"; }
                                            encoder = CreateEncoderWithFallback("h264", frame.Width, frame.Height, curFps, curBitrate, curJpegQ);
                                        }
                                        else if (encoder is NativeAmfVideoEncoder)
                                        {
                                            encoder = new HardwareMfVideoEncoder(frame.Width, frame.Height, curFps, curBitrate, useHevc: false, sharedD3D: _capture.SharedD3DDevice);
                                        }
                                        else if (encoder is HardwareMfVideoEncoder)
                                        {
                                            encoder = new MediaFoundationH264Encoder(frame.Width, frame.Height, curFps, curBitrate);
                                        }
                                        else
                                        {
                                            lock (cfgLock) { wantedCodec = "jpeg"; }
                                            encoder = new JpegVideoEncoder(curJpegQ);
                                        }
                                        var retryFrame = (frame.BgraData == null && !encoder.PrefersGpuNv12)
                                            ? _capture.CaptureFrame(curMaxW, 8, preferGpuNv12: false, skipIfUnchanged: false)
                                            : frame;
                                        if (retryFrame != null)
                                            encoded = encoder.EncodeFrame(retryFrame, swClock.Elapsed.Ticks);
                                    }

                                    if (encoded != null && encoded.Data.Length > 0)
                                    {
                                        EnqueueEncodedPacketFromAnyThread(encoded, frame.DisplayId);
                                        slotHandedOff = true;
                                        frameSubmittedOrSent = true;
                                    }
                                }
                                finally
                                {
                                    if (!slotHandedOff) videoSlotFree.Release();
                                }
                            }
                        }

                        if (statSw.ElapsedMilliseconds >= 1000)
                        {
                            double sec = statSw.Elapsed.TotalSeconds;
                            int fCount = Interlocked.Exchange(ref framesInWindow, 0);
                            long bCount = Interlocked.Exchange(ref bytesInWindow, 0);
                            double fpsActual = fCount / sec;
                            double mbps = bCount * 8.0 / sec / 1_000_000.0;
                            TelemetryUpdated?.Invoke(new SessionTelemetry(
                                true,
                                clientName,
                                transport.RemoteEndpointDescription,
                                encoder?.CodecName ?? "-",
                                _capture.ActiveCaptureBackend,
                                encoder?.Width ?? videoW,
                                encoder?.Height ?? videoH,
                                fpsActual,
                                mbps,
                                audioRunning,
                                _privacyScreen.IsActive,
                                _hostAudioMute.IsHostMuted,
                                _displayMode.IsModified));
                            statSw.Restart();
                        }

                        // Sub-millisecond DWM-Synchronized Early-Wake Pacing:
                        // Anchors nextFrameDeadlineTicks on a crystal-steady targetFps grid (only resyncing if > 2 frames behind),
                        // and wakes 1.5ms early when curFps >= 90 so AcquireNextFrame(2) catches DWM VSync with zero beat-aliasing!
                        if (!frameSubmittedOrSent)
                        {
                            nextFrameDeadlineTicks = Stopwatch.GetTimestamp();
                            continue;
                        }

                        // Cold-start VCN DPM boost burst: submitting the first 6 frames of a 4K >= 90fps session
                        // back-to-back drives AMD RDNA3 SMU out of low-power video clock into full 2400MHz VCN P-state!
                        if (vcnWarmupBurstRemaining > 0)
                        {
                            vcnWarmupBurstRemaining--;
                            nextFrameDeadlineTicks = Stopwatch.GetTimestamp();
                            continue;
                        }

                        long framePeriodTicks = Stopwatch.Frequency / Math.Max(10, curFps);
                        long nowTicks = Stopwatch.GetTimestamp();
                        nextFrameDeadlineTicks += framePeriodTicks;
                        if (nowTicks - nextFrameDeadlineTicks > framePeriodTicks * 2)
                            nextFrameDeadlineTicks = nowTicks;

                        long earlyWakeLeadTicks = (curFps >= 90 && recentlyActive)
                            ? (long)(Stopwatch.Frequency * 0.0015) // 1.5ms early wake into AcquireNextFrame(2)
                            : 0L;
                        long sleepTargetTicks = nextFrameDeadlineTicks - earlyWakeLeadTicks;
                        long remainingTicks = sleepTargetTicks - nowTicks;
                        if (remainingTicks > 0)
                        {
                            double remainingMs = remainingTicks * 1000.0 / Stopwatch.Frequency;
                            if (curFps >= 90)
                            {
                                double coarseMs = remainingMs - 1.15;
                                if (coarseMs >= 0.8) SystemPerformanceHelper.WaitHighResTimer(hiResTimer, coarseMs);
                                var spin = new SpinWait();
                                while (!sessionToken.IsCancellationRequested && Stopwatch.GetTimestamp() < sleepTargetTicks)
                                {
                                    spin.SpinOnce(-1);
                                }
                            }
                            else
                            {
                                SystemPerformanceHelper.WaitHighResTimer(hiResTimer, remainingMs);
                            }
                        }
                    }
                }
                catch (OperationCanceledException) { }
                catch (Exception ex)
                {
                    EmitLog($"视频采集编码循环结束: {ex.Message}");
                }
                finally
                {
                    StopAsyncDrain();
                    SystemPerformanceHelper.CloseTimer(hiResTimer);
                    if (mmcssHandle != IntPtr.Zero) { try { AvRevertMmThreadCharacteristics(mmcssHandle); } catch { } }
                    videoTcs.TrySetResult();
                }
            })
            {
                Name = "LanDesk-VideoCaptureSubmit",
                IsBackground = true,
                Priority = ThreadPriority.AboveNormal
            };
            videoThread.Start();
            var videoTask = videoTcs.Task;

            // 6. ZERO-BLOCKING Inbound Input / Control / File Receive Loop + 14s Zombie-Client Watchdog
            long lastClientPacketTickMs = Environment.TickCount64;
            var watchdogTask = Task.Run(async () =>
            {
                try
                {
                    while (!sessionToken.IsCancellationRequested)
                    {
                        await Task.Delay(2000, sessionToken).ConfigureAwait(false);
                        long idleMs = Environment.TickCount64 - Volatile.Read(ref lastClientPacketTickMs);
                        if (idleMs > 14_000)
                        {
                            EmitLog($"客户端心跳超时 ({idleMs / 1000}s 无数据包)，自动释放会话并恢复电脑状态");
                            sessionLinked.Cancel();
                            break;
                        }
                    }
                }
                catch { }
            }, sessionToken);

            var receiveTask = Task.Run(async () =>
            {
                while (!sessionToken.IsCancellationRequested)
                {
                    var pkt = await PacketCodec.ReadPacketAsync(transport.Stream, sessionToken).ConfigureAwait(false);
                    if (pkt == null) break;
                    Volatile.Write(ref lastClientPacketTickMs, Environment.TickCount64);

                    switch (pkt.Value.Type)
                    {
                        case PacketType.InputMouse:
                            // 100% LOCK-FREE display snapshot + non-blocking input worker!
                            Volatile.Write(ref lastActivityTickMs, Environment.TickCount64);
                            if (grantedControl) _input.HandleMousePacket(pkt.Value.Payload, _capture.GetActiveDisplay());
                            break;

                        case PacketType.InputKey:
                            Volatile.Write(ref lastActivityTickMs, Environment.TickCount64);
                            if (grantedControl) _input.HandleKeyPacket(pkt.Value.Payload);
                            break;

                        case PacketType.InputText:
                            Volatile.Write(ref lastActivityTickMs, Environment.TickCount64);
                            if (grantedControl)
                            {
                                var txt = Encoding.UTF8.GetString(pkt.Value.Payload);
                                _input.HandleUnicodeText(txt);
                            }
                            break;

                        case PacketType.InputShortcut:
                            Volatile.Write(ref lastActivityTickMs, Environment.TickCount64);
                            if (grantedControl)
                            {
                                var sc = PacketCodec.DeserializeJson<ShortcutDto>(pkt.Value.Payload);
                                if (sc != null && !string.IsNullOrWhiteSpace(sc.Name))
                                    _input.HandleShortcut(sc.Name);
                            }
                            break;

                        case PacketType.InputGamepad:
                            Volatile.Write(ref lastActivityTickMs, Environment.TickCount64);
                            if (grantedControl)
                            {
                                gamepadInjector?.HandleGamepadPacket(pkt.Value.Payload);
                            }
                            break;

                        case PacketType.FileListReq:
                        case PacketType.FileOffer:
                        case PacketType.FileAccept:
                        case PacketType.FileChunk:
                        case PacketType.FileComplete:
                        case PacketType.FileControl:
                            if (fileEngine != null)
                            {
                                await fileEngine.HandlePacketAsync(pkt.Value).ConfigureAwait(false);
                            }
                            break;

                        case PacketType.ClipboardSync:
                            if (sessionClipboardEnabled)
                            {
                                var clip = Encoding.UTF8.GetString(pkt.Value.Payload);
                                Volatile.Write(ref lastSyncedClipboard, clip);
                                SetWindowsClipboardText(clip);
                                EmitLog($"已同步手机剪贴板 ({clip.Length} 字符)");
                            }
                            break;

                        case PacketType.RequestKeyframe:
                            encoder?.RequestKeyframe();
                            lock (cfgLock) { forceImmediateFrame = true; }
                            break;

                        case PacketType.StreamConfig:
                            var scfg = PacketCodec.DeserializeJson<StreamConfigDto>(pkt.Value.Payload);
                            if (scfg != null)
                            {
                                if (scfg.ClipboardEnabled.HasValue && grantedClipboard)
                                {
                                    sessionClipboardEnabled = scfg.ClipboardEnabled.Value;
                                    EmitLog($"当前会话剪贴板同步已{(sessionClipboardEnabled ? "开启" : "关闭")}");
                                }

                                if (scfg.HideRemoteCursor.HasValue)
                                {
                                    bool hideCur = scfg.HideRemoteCursor.Value;
                                    _capture.HideCursorInVideo = hideCur;
                                    _cursorHider.SetHidden(hideCur);
                                    lock (cfgLock)
                                    {
                                        forceImmediateFrame = true;
                                        if (hideCur) forceCursorResend = true;
                                    }
                                }

                                if (scfg.PrivacyScreen.HasValue && grantedControl)
                                {
                                    _privacyScreen.SetEnabled(scfg.PrivacyScreen.Value, out var pMsg);
                                    EmitLog(pMsg);
                                    EnqueueControl(PacketType.HostNotice, Encoding.UTF8.GetBytes(pMsg));
                                }

                                if (scfg.MuteHostAudio.HasValue && grantedControl)
                                {
                                    _hostAudioMute.SetHostMuted(scfg.MuteHostAudio.Value, out var mMsg);
                                    audioCapturer?.ForceRebindDefaultDevice();
                                    EmitLog(mMsg);
                                    EnqueueControl(PacketType.HostNotice, Encoding.UTF8.GetBytes(mMsg));
                                }

                                if (scfg.RestoreDisplayMode == true && grantedControl)
                                {
                                    _displayMode.RestoreOriginalMode(out var rMsg);
                                    await Task.Delay(250, sessionToken).ConfigureAwait(false);
                                    var restoredDisplays = _capture.RefreshDisplays();
                                    EmitLog(rMsg);
                                    EnqueueControl(PacketType.HostNotice, Encoding.UTF8.GetBytes(rMsg));
                                    EnqueueControlJson(PacketType.DisplayList, new
                                    {
                                        displays = restoredDisplays,
                                        activeDisplayId = _capture.GetActiveDisplay().Id
                                    });
                                    lock (cfgLock) { configDirty = true; forceImmediateFrame = true; }
                                }
                                else if (scfg.MatchClientWidth.HasValue && scfg.MatchClientHeight.HasValue && grantedControl)
                                {
                                    if (scfg.MatchClientWidth.Value > 0 && scfg.MatchClientHeight.Value > 0)
                                    {
                                        _displayMode.TryMatchClientResolution(scfg.MatchClientWidth.Value, scfg.MatchClientHeight.Value, out _, out var dMsg);
                                        await Task.Delay(300, sessionToken).ConfigureAwait(false);
                                        var matchedDisplays = _capture.RefreshDisplays();
                                        EmitLog(dMsg);
                                        EnqueueControl(PacketType.HostNotice, Encoding.UTF8.GetBytes(dMsg));
                                        EnqueueControlJson(PacketType.DisplayList, new
                                        {
                                            displays = matchedDisplays,
                                            activeDisplayId = _capture.GetActiveDisplay().Id
                                        });
                                        lock (cfgLock) { configDirty = true; forceImmediateFrame = true; }
                                    }
                                    else
                                    {
                                        _displayMode.RestoreOriginalMode(out var dMsg);
                                        await Task.Delay(250, sessionToken).ConfigureAwait(false);
                                        var restoredDisplays = _capture.RefreshDisplays();
                                        EmitLog(dMsg);
                                        EnqueueControl(PacketType.HostNotice, Encoding.UTF8.GetBytes(dMsg));
                                        EnqueueControlJson(PacketType.DisplayList, new
                                        {
                                            displays = restoredDisplays,
                                            activeDisplayId = _capture.GetActiveDisplay().Id
                                        });
                                        lock (cfgLock) { configDirty = true; forceImmediateFrame = true; }
                                    }
                                }

                                if (scfg.TabletExtendedMode == true)
                                {
                                    HardwareCapabilityProbe.SwitchToExtendedDisplayTopology();
                                    await Task.Delay(500, sessionToken).ConfigureAwait(false);
                                    var updatedDisplays = _capture.RefreshDisplays();
                                    var secondary = updatedDisplays.FirstOrDefault(d => !d.IsPrimary) ?? updatedDisplays.FirstOrDefault();
                                    if (secondary != null)
                                    {
                                        _capture.SetActiveDisplay(secondary.Id);
                                        EmitLog($"平板无线副屏已切换至: {secondary.Name} ({secondary.Width}x{secondary.Height})");
                                    }
                                    EnqueueControlJson(PacketType.DisplayList, new
                                    {
                                        displays = updatedDisplays,
                                        activeDisplayId = secondary?.Id ?? 0
                                    });
                                }
                                else if (scfg.DisplayId.HasValue)
                                {
                                    _capture.SetActiveDisplay(scfg.DisplayId.Value);
                                }

                                bool anyEncoderChange = false;
                                lock (cfgLock)
                                {
                                    if (scfg.MaxWidth.HasValue)
                                    {
                                        int nw = Math.Clamp(scfg.MaxWidth.Value, 480, 3840);
                                        if (nw != maxWidth) { maxWidth = nw; anyEncoderChange = true; }
                                    }
                                    if (scfg.Fps.HasValue)
                                    {
                                        int nf = Math.Clamp(scfg.Fps.Value, 10, 144);
                                        if (nf != targetFps) { targetFps = nf; anyEncoderChange = true; }
                                    }
                                    if (scfg.BitrateKbps.HasValue)
                                    {
                                        int nb = Math.Clamp(scfg.BitrateKbps.Value, 500, 500_000);
                                        if (nb != bitrateKbps) { bitrateKbps = nb; anyEncoderChange = true; }
                                    }
                                    if (scfg.JpegQuality.HasValue)
                                    {
                                        int nq = Math.Clamp(scfg.JpegQuality.Value, 25, 96);
                                        if (nq != jpegQuality) { jpegQuality = nq; anyEncoderChange = true; }
                                    }
                                    if (!string.IsNullOrWhiteSpace(scfg.Codec))
                                    {
                                        string nc = NormalizeCodecPreference(scfg.Codec, true);
                                        if (nc != wantedCodec) { wantedCodec = nc; anyEncoderChange = true; }
                                    }
                                    if (string.Equals(scfg.ColorMode, "444", StringComparison.OrdinalIgnoreCase))
                                    {
                                        if (wantedCodec != "jpeg" || jpegQuality != 95)
                                        {
                                            wantedCodec = "jpeg";
                                            jpegQuality = 95;
                                            anyEncoderChange = true;
                                        }
                                    }
                                    else if (string.Equals(scfg.ColorMode, "420", StringComparison.OrdinalIgnoreCase) && string.IsNullOrWhiteSpace(scfg.Codec))
                                    {
                                        if (wantedCodec == "jpeg") { wantedCodec = "h264"; anyEncoderChange = true; }
                                    }
                                    if (anyEncoderChange || scfg.DisplayId.HasValue || scfg.TabletExtendedMode == true)
                                    {
                                        configDirty = true;
                                        forceImmediateFrame = true;
                                    }
                                }

                                if (scfg.AudioEnabled.HasValue)
                                    StartOrStopAudio(scfg.AudioEnabled.Value && _settings.EnableAudio && grantedAudio);

                                if (anyEncoderChange || scfg.DisplayId.HasValue || scfg.TabletExtendedMode == true)
                                {
                                    EmitLog($"流参数更新: 屏幕={_capture.GetActiveDisplay().Name}, 编码={wantedCodec.ToUpper()}, MaxW={maxWidth}, {targetFps}fps, {bitrateKbps / 1000.0:0.0}Mbps");
                                }
                            }
                            break;

                        case PacketType.Ping:
                            // Extract phone's real-time measured RTT (optional bytes 8..12) for live congestion control!
                            if (pkt.Value.Payload.Length >= 12)
                            {
                                int reportedRtt = System.Buffers.Binary.BinaryPrimitives.ReadInt32BigEndian(pkt.Value.Payload.AsSpan(8, 4));
                                if (reportedRtt >= 0 && reportedRtt <= 10000)
                                    Volatile.Write(ref liveClientRttMs, reportedRtt);
                            }
                            // Instant non-blocking Pong enqueue -> NEVER stalls input!
                            EnqueueControl(PacketType.Pong, pkt.Value.Payload, 0, 0, (uint)swClock.ElapsedMilliseconds);
                            break;

                        case PacketType.Disconnect:
                            EmitLog($"客户端主动断开: {clientName}");
                            sessionLinked.Cancel();
                            break;
                    }
                }
            }, sessionToken);

            // 7. Windows Clipboard Watcher (echo-suppressed so Android->PC clips never bounce back!)
            var clipboardTask = Task.Run(async () =>
            {
                Volatile.Write(ref lastSyncedClipboard, GetWindowsClipboardText());
                while (!sessionToken.IsCancellationRequested)
                {
                    await Task.Delay(1000, sessionToken).ConfigureAwait(false);
                    if (!sessionClipboardEnabled) continue;
                    var current = GetWindowsClipboardText();
                    var prev = Volatile.Read(ref lastSyncedClipboard);
                    if (!string.IsNullOrEmpty(current) && current != prev && current.Length <= 65536)
                    {
                        Volatile.Write(ref lastSyncedClipboard, current);
                        EnqueueControl(PacketType.ClipboardSync, Encoding.UTF8.GetBytes(current), 0, 0, (uint)swClock.ElapsedMilliseconds);
                    }
                }
            }, sessionToken);

            // 8. Live Windows Custom Cursor Shape Sync (captures custom anime/color/animated .ani cursors & I-beam!)
            var cursorShapeTask = Task.Run(async () =>
            {
                cursorCapturer.IsSystemCursorHiddenByHost = _cursorHider.IsHidden;
                while (!sessionToken.IsCancellationRequested)
                {
                    try
                    {
                        cursorCapturer.IsSystemCursorHiddenByHost = _cursorHider.IsHidden;
                        bool sendForced;
                        lock (cfgLock) { sendForced = forceCursorResend; forceCursorResend = false; }
                        var shapePkt = cursorCapturer.PollShapePacketIfChanged(forceSend: sendForced);
                        if (shapePkt != null)
                        {
                            EnqueueControl(PacketType.CursorShape, shapePkt, 0, 0, (uint)swClock.ElapsedMilliseconds);
                        }
                    }
                    catch { }
                    await Task.Delay(55, sessionToken).ConfigureAwait(false);
                }
            }, sessionToken);

            await Task.WhenAny(videoTask, receiveTask, writerTask, watchdogTask).ConfigureAwait(false);
            sessionLinked.Cancel();
            try { await Task.WhenAll(videoTask, receiveTask, writerTask, watchdogTask, clipboardTask, cursorShapeTask).WaitAsync(TimeSpan.FromSeconds(2)); } catch { }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            EmitLog($"会话结束 ({clientName}): {ex.Message}");
        }
        finally
        {
            HasActiveClient = false;
            _capture.HideCursorInVideo = false;
            _cursorHider.SetHidden(false);
            if (displaysChangedHandler != null) _capture.DisplaysChanged -= displaysChangedHandler;
            if (uipiHandler != null) _input.InputWarning -= uipiHandler;
            // GUARANTEED AUTO-RESTORE: Never leave PC stuck black, stuck muted, wrong resolution, or with stuck keys!
            if (_privacyScreen.IsActive) { _privacyScreen.SetEnabled(false, out var pm); EmitLog(pm); }
            if (_hostAudioMute.IsHostMuted) { _hostAudioMute.SetHostMuted(false, out var am); EmitLog(am); }
            if (_displayMode.IsModified) { _displayMode.RestoreOriginalMode(out var dm); EmitLog(dm); _capture.RefreshDisplays(); }
            _input.ReleaseAllPressed();
            gamepadInjector?.Dispose();
            fileEngine?.Dispose();
            audioCapturer?.Dispose();
            encoder?.Dispose();
            videoSlotFree.Dispose();
            writerSignal.Dispose();
            if (timerBoosted) { try { TimeEndPeriod(1); } catch { } }
            try { SetThreadExecutionState(ES_CONTINUOUS); } catch { }
            await transport.DisposeAsync().ConfigureAwait(false);
            TelemetryUpdated?.Invoke(new SessionTelemetry(false, "-", "-", "-", _capture.ActiveCaptureBackend, 0, 0, 0, 0, false, false, false, false));
            EmitLog($"连接已断开: {clientName}");
        }
    }

    private static string NormalizeCodecPreference(string? requested, bool allowH264)
    {
        if (!allowH264) return "jpeg";
        if (string.Equals(requested, "jpeg", StringComparison.OrdinalIgnoreCase)) return "jpeg";
        if (string.Equals(requested, "hevc", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(requested, "h265", StringComparison.OrdinalIgnoreCase)) return "hevc";
        return "h264";
    }

    private IVideoEncoder CreateEncoderWithFallback(string codecPref, int w, int h, int fps, int bitrateKbps, int jpegQuality)
    {
        var sharedD3D = _capture.SharedD3DDevice;

        // 1. Direct Native AMD AMF (amfrt64.dll) Zero-Copy D3D11 VRAM -> unlocks 150-165+ FPS at 4K + true dynamic VBR!
        if (codecPref is "hevc" or "h264" && NativeAmfVideoEncoder.IsAvailable())
        {
            if (codecPref == "hevc")
            {
                try
                {
                    return new NativeAmfVideoEncoder(w, h, fps, bitrateKbps, useHevc: true, sharedD3D: sharedD3D);
                }
                catch (Exception ex)
                {
                    EmitLog($"原生 AMD AMF HEVC 初始化失败，尝试 AMF H.264: {ex.Message}");
                }
            }
            try
            {
                return new NativeAmfVideoEncoder(w, h, fps, bitrateKbps, useHevc: false, sharedD3D: sharedD3D);
            }
            catch (Exception ex)
            {
                EmitLog($"原生 AMD AMF H.264 初始化失败，尝试通用 GPU MFT: {ex.Message}");
            }
        }

        // 2. Universal Hardware Media Foundation MFT (NVIDIA NVENC / Intel QSV / AMD fallback)
        if (codecPref == "hevc")
        {
            try
            {
                return new HardwareMfVideoEncoder(w, h, fps, bitrateKbps, useHevc: true, sharedD3D: sharedD3D);
            }
            catch (Exception ex)
            {
                EmitLog($"硬件 HEVC 初始化失败，尝试硬件 H.264: {ex.Message}");
            }
        }

        if (codecPref is "h264" or "hevc")
        {
            try
            {
                return new HardwareMfVideoEncoder(w, h, fps, bitrateKbps, useHevc: false, sharedD3D: sharedD3D);
            }
            catch (Exception ex)
            {
                EmitLog($"硬件 GPU H.264 初始化失败，回退至软件 H.264: {ex.Message}");
            }

            try
            {
                return new MediaFoundationH264Encoder(w, h, fps, bitrateKbps);
            }
            catch (Exception ex)
            {
                EmitLog($"H.264 初始化失败，自动启用 JPEG 兼容模式: {ex.Message}");
            }
        }

        return new JpegVideoEncoder(jpegQuality);
    }

    private static string? GetWindowsClipboardText()
    {
        if (DesktopSwitchHelper.IsCurrentlyOnSecureDesktop()) return null;
        string? result = null;
        try
        {
            var t = new Thread(() =>
            {
                try
                {
                    if (System.Windows.Forms.Clipboard.ContainsText())
                        result = System.Windows.Forms.Clipboard.GetText();
                }
                catch { }
            });
            t.SetApartmentState(ApartmentState.STA);
            t.Start();
            t.Join(400);
        }
        catch { }
        return result;
    }

    private static void SetWindowsClipboardText(string text)
    {
        try
        {
            var t = new Thread(() =>
            {
                try { System.Windows.Forms.Clipboard.SetText(text); } catch { }
            });
            t.SetApartmentState(ApartmentState.STA);
            t.Start();
            t.Join(400);
        }
        catch { }
    }

    private void EmitLog(string message) => LogMessage?.Invoke($"[{DateTime.Now:HH:mm:ss}] {message}");

    public void Stop()
    {
        DisconnectCurrentClient();
        try { _serverCts?.Cancel(); } catch { }
        try { _listener?.Stop(); } catch { }
        _listener = null;
        _serverCts?.Dispose();
        _serverCts = null;
    }

    public void Dispose()
    {
        Stop();
        _cursorHider.Dispose();
        _privacyScreen.Dispose();
        _hostAudioMute.Dispose();
        _displayMode.Dispose();
        _input.Dispose();
    }

    private const uint ES_CONTINUOUS = 0x80000000u;
    private const uint ES_SYSTEM_REQUIRED = 0x00000001u;
    private const uint ES_DISPLAY_REQUIRED = 0x00000002u;

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint esFlags);

    [DllImport("avrt.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr AvSetMmThreadCharacteristicsW(string taskName, ref uint taskIndex);

    [DllImport("avrt.dll")]
    private static extern bool AvRevertMmThreadCharacteristics(IntPtr avrtHandle);

    [DllImport("winmm.dll", EntryPoint = "timeBeginPeriod")]
    private static extern uint TimeBeginPeriod(uint uPeriod);

    [DllImport("winmm.dll", EntryPoint = "timeEndPeriod")]
    private static extern uint TimeEndPeriod(uint uPeriod);
}
