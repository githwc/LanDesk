using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Client;

public sealed record PcClientStreamStats(
    long DurationSec,
    string ModeLabel,
    double RxFps,
    double RenderFps,
    double BitrateMbps,
    int LatencyMs,
    double LossPercent,
    int VideoWidth,
    int VideoHeight,
    string CodecLabel,
    string RemoteEndpoint);

public sealed record IncomingPcVideoFrame(
    int Width,
    int Height,
    byte CodecId,
    byte Flags,
    int DisplayId,
    byte[] Data,
    uint TimestampMs);

public sealed record PcClientConnectOptions(
    string PreferredCodec = "hevc",
    int MaxWidth = 3840,
    int TargetFps = 120,
    int BitrateKbps = 100_000,
    bool AudioEnabled = true,
    string StreamPriority = "quality",
    int FpsPriorityFloor = 60,
    bool ForceRelayOnly = false,
    string? InitialPin = null,
    bool HideRemoteCursor = true);

/// <summary>
/// Full-featured PC-to-PC Remote Control Session Client speaking the exact LanDesk binary protocol:
/// - Connects over LAN TCP / Public IPv6 / UDP P2P / Cloud Relay via PcPeerConnector
/// - Supports 6-digit PIN SHA-256 auth, live stream reconfiguration, multi-monitor switch,
///   absolute + relative 3D game mouse, full keyboard &amp; shortcut pass-through, clipboard sync,
///   48kHz stereo audio, and real-time RTT congestion feedback!
/// </summary>
public sealed class PcRemoteClientSession : IDisposable
{
    private readonly RemotePeerInfo _peer;
    private readonly HostSettings _localSettings;
    private readonly PcClientConnectOptions _options;
    private readonly Func<int>? _renderedFramesConsumer;

    private readonly ConcurrentQueue<(PacketType Type, byte[] Payload)> _ctrlQueue = new();
    private readonly ConcurrentQueue<(PacketType Type, byte[] Payload)> _inputQueue = new();
    private readonly SemaphoreSlim _writeSignal = new(0, int.MaxValue);

    private CancellationTokenSource? _cts;
    private IRemoteTransport? _transport;
    private string? _pendingNonce;
    private volatile bool _authenticated;
    private volatile bool _disposed;
    private int _lastRttMs;
    private long _mousePacketsSent;
    private long _keyPacketsSent;

    public long MousePacketsSent => Interlocked.Read(ref _mousePacketsSent);
    public long KeyPacketsSent => Interlocked.Read(ref _keyPacketsSent);

    public event Action<string>? StatusChanged;
    public event Action<string, string, string>? PinRequired; // hostName, deviceId, nonce
    public event Action<HelloAckDto, string>? Connected;      // ack, modeLabel
    public event Action<IncomingPcVideoFrame>? VideoFrameReceived;
    public event Action<int, int, byte[]>? AudioFrameReceived;
    public event Action<List<DisplayInfoDto>, int>? DisplaysUpdated;
    public event Action<string>? ClipboardReceived;
    public event Action<string>? HostNoticeReceived;
    public event Action<bool>? RelativeMouseModeChanged;
    public event Action<PcClientStreamStats>? StatsUpdated;
    public event Action<string>? Disconnected;

    public bool IsAuthenticated => _authenticated;
    public string ActiveModeLabel { get; private set; } = "连接中";
    public string RemoteEndpoint { get; private set; } = "";

    public PcRemoteClientSession(
        RemotePeerInfo peer,
        HostSettings localSettings,
        PcClientConnectOptions options,
        Func<int>? renderedFramesConsumer = null)
    {
        _peer = peer;
        _localSettings = localSettings;
        _options = options;
        _renderedFramesConsumer = renderedFramesConsumer;
    }

    public void Start()
    {
        if (_disposed || _cts != null) return;
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;
        _ = Task.Run(() => RunSessionAsync(ct), ct);
    }

    public void SubmitPin(string pin)
    {
        string? nonce = _pendingNonce;
        if (string.IsNullOrEmpty(nonce)) return;
        string proof = HostSettings.ComputePinProof(nonce, pin.Trim());
        var payload = JsonSerializer.SerializeToUtf8Bytes(new { proof }, PacketCodec.JsonOptions);
        EnqueueControl(PacketType.AuthResponse, payload);
    }

    public void SendMouse(
        MouseAction action,
        MouseButtonCode button = MouseButtonCode.None,
        short wheelDelta = 0,
        float normX = -1f,
        float normY = -1f,
        short relDx = 0,
        short relDy = 0)
    {
        if (!_authenticated || _disposed) return;
        if ((action is MouseAction.MoveAbsolute or MouseAction.MoveRelative) && _inputQueue.Count > 28)
            return;

        var buf = new byte[16];
        buf[0] = (byte)action;
        buf[1] = (byte)button;
        BinaryPrimitives.WriteInt16BigEndian(buf.AsSpan(2, 2), wheelDelta);
        BinaryPrimitives.WriteSingleBigEndian(buf.AsSpan(4, 4), normX);
        BinaryPrimitives.WriteSingleBigEndian(buf.AsSpan(8, 4), normY);
        BinaryPrimitives.WriteInt16BigEndian(buf.AsSpan(12, 2), relDx);
        BinaryPrimitives.WriteInt16BigEndian(buf.AsSpan(14, 2), relDy);
        Interlocked.Increment(ref _mousePacketsSent);
        EnqueueInput(PacketType.InputMouse, buf);
    }

    public void SendKey(KeyAction action, byte modifiers, ushort vkCode, ushort scanCode = 0)
    {
        if (!_authenticated || _disposed) return;
        var buf = new byte[8];
        buf[0] = (byte)action;
        buf[1] = modifiers;
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(2, 2), vkCode);
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(4, 2), scanCode);
        Interlocked.Increment(ref _keyPacketsSent);
        EnqueueInput(PacketType.InputKey, buf);
    }

    public void SendShortcut(string name)
    {
        if (!_authenticated || _disposed || string.IsNullOrWhiteSpace(name)) return;
        var payload = JsonSerializer.SerializeToUtf8Bytes(new { name }, PacketCodec.JsonOptions);
        EnqueueControl(PacketType.InputShortcut, payload);
    }

    public void SendClipboard(string text)
    {
        if (!_authenticated || _disposed || string.IsNullOrEmpty(text)) return;
        EnqueueControl(PacketType.ClipboardSync, Encoding.UTF8.GetBytes(text));
    }

    public void RequestKeyframe()
    {
        if (!_authenticated || _disposed) return;
        EnqueueControl(PacketType.RequestKeyframe, Array.Empty<byte>());
    }

    public void UpdateStreamConfig(StreamConfigDto cfg)
    {
        if (!_authenticated || _disposed) return;
        var payload = JsonSerializer.SerializeToUtf8Bytes(cfg, PacketCodec.JsonOptions);
        EnqueueControl(PacketType.StreamConfig, payload);
    }

    public void Disconnect()
    {
        if (_disposed) return;
        _authenticated = false;
        try
        {
            EnqueueControl(PacketType.Disconnect, Array.Empty<byte>());
            Thread.Sleep(30);
        }
        catch { }
        try { _cts?.Cancel(); } catch { }
        var t = _transport;
        _transport = null;
        if (t != null)
        {
            _ = Task.Run(async () => { try { await t.DisposeAsync(); } catch { } });
        }
    }

    private void EnqueueControl(PacketType type, byte[] payload)
    {
        _ctrlQueue.Enqueue((type, payload));
        try { _writeSignal.Release(); } catch { }
    }

    private void EnqueueInput(PacketType type, byte[] payload)
    {
        _inputQueue.Enqueue((type, payload));
        try { _writeSignal.Release(); } catch { }
    }

    private async Task RunSessionAsync(CancellationToken ct)
    {
        string endReason = "连接已断开";
        try
        {
            PcClientDiagLogger.Info("Session", $"Start connect -> peer='{_peer.HostName}' id='{_peer.DeviceId}' lan=[{string.Join(",", _peer.LanEndpoints)}] v6=[{string.Join(",", _peer.Ipv6Endpoints)}] codec={_options.PreferredCodec} maxW={_options.MaxWidth} fps={_options.TargetFps} br={_options.BitrateKbps}k");
            StatusChanged?.Invoke($"正在连接 {_peer.HostName}...");
            var resolved = await PcPeerConnector.ConnectAsync(
                _peer,
                _localSettings,
                _options.ForceRelayOnly,
                msg => StatusChanged?.Invoke(msg),
                ct).ConfigureAwait(false);

            _transport = resolved.Transport;
            ActiveModeLabel = resolved.ModeLabel;
            RemoteEndpoint = resolved.Transport.RemoteEndpointDescription;
            PcClientDiagLogger.Info("Session", $"Transport connected: mode='{ActiveModeLabel}' ep='{RemoteEndpoint}' relayed={resolved.IsRelayed} cap={resolved.RelayCapKbps}k");

            int effMaxW = _options.MaxWidth;
            int effFps = _options.TargetFps;
            int effBr = _options.BitrateKbps;
            if (resolved.IsRelayed && resolved.RelayCapKbps > 0)
            {
                effBr = Math.Min(effBr, Math.Max(400, resolved.RelayCapKbps - 200));
                effMaxW = Math.Min(effMaxW, 1280);
                effFps = Math.Min(effFps, 25);
            }

            using var sessionCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            var sCt = sessionCts.Token;

            // Dedicated outbound writer loop (Control > Input)
            var writerTask = Task.Run(async () =>
            {
                try
                {
                    while (!sCt.IsCancellationRequested)
                    {
                        await _writeSignal.WaitAsync(sCt).ConfigureAwait(false);
                        while (!sCt.IsCancellationRequested)
                        {
                            if (_ctrlQueue.TryDequeue(out var c))
                            {
                                await PacketCodec.WritePacketAsync(_transport.Stream, c.Type, c.Payload, 0, 0, 0, sCt).ConfigureAwait(false);
                                if (c.Type == PacketType.Disconnect) return;
                                continue;
                            }
                            if (_inputQueue.TryDequeue(out var inp))
                            {
                                await PacketCodec.WritePacketAsync(_transport.Stream, inp.Type, inp.Payload, 0, 0, 0, sCt).ConfigureAwait(false);
                                continue;
                            }
                            break;
                        }
                    }
                }
                catch { sessionCts.Cancel(); }
            }, sCt);

            // Send HELLO
            var hello = new HelloDto
            {
                ProtocolVersion = ProtocolConstants.ProtocolVersion,
                ClientName = $"{Environment.MachineName} (PC)",
                PreferredCodec = _options.PreferredCodec,
                MaxWidth = effMaxW,
                Fps = effFps,
                BitrateKbps = effBr,
                JpegQuality = 78,
                AudioEnabled = _options.AudioEnabled,
                DirectPin = string.IsNullOrWhiteSpace(_options.InitialPin) ? null : _options.InitialPin.Trim(),
                TransportMode = resolved.IsRelayed ? "relay" : "lan",
                SessionType = "personal",
                TargetDeviceId = string.IsNullOrWhiteSpace(_peer.DeviceId) ? null : _peer.DeviceId.Trim(),
                HideRemoteCursor = _options.HideRemoteCursor,
                StreamPriority = _options.StreamPriority,
                FpsPriorityFloor = _options.FpsPriorityFloor
            };
            EnqueueControl(PacketType.Hello, JsonSerializer.SerializeToUtf8Bytes(hello, PacketCodec.JsonOptions));

            long lastRxMs = Environment.TickCount64;
            Task? pingTask = null;
            var sessionSw = Stopwatch.StartNew();
            var winSw = Stopwatch.StartNew();
            int rxFramesWin = 0;
            long rxBytesWin = 0;
            int lastSeq = -1;
            int expectedWin = 0;
            int droppedWin = 0;
            int lastW = 0, lastH = 0;
            string lastCodec = _options.PreferredCodec.ToUpperInvariant();
            bool lastRelMouse = false;

            while (!sCt.IsCancellationRequested)
            {
                var pkt = await PacketCodec.ReadPacketAsync(_transport.Stream, sCt).ConfigureAwait(false);
                if (pkt == null) break;
                Volatile.Write(ref lastRxMs, Environment.TickCount64);

                switch (pkt.Value.Type)
                {
                    case PacketType.HelloAck:
                    {
                        var ack = PacketCodec.DeserializeJson<HelloAckDto>(pkt.Value.Payload);
                        if (ack == null) break;
                        if (ack.WaitingApproval)
                        {
                            StatusChanged?.Invoke(ack.ApprovalMessage ?? "等待对方电脑确认...");
                        }
                        else if (ack.AuthRequired && !string.IsNullOrEmpty(ack.AuthNonce))
                        {
                            _pendingNonce = ack.AuthNonce;
                            StatusChanged?.Invoke("请输入对方电脑 6 位安全密码");
                            PinRequired?.Invoke(ack.HostName, ack.DeviceId, ack.AuthNonce);
                        }
                        else if (ack.Accepted)
                        {
                            _authenticated = true;
                            lastW = ack.VideoWidth;
                            lastH = ack.VideoHeight;
                            lastCodec = ack.Codec.ToUpperInvariant();
                            StatusChanged?.Invoke($"已连接 {ack.HostName} ({ActiveModeLabel})");
                            Connected?.Invoke(ack, ActiveModeLabel);

                            pingTask ??= Task.Run(async () =>
                            {
                                try
                                {
                                    while (!sCt.IsCancellationRequested)
                                    {
                                        await Task.Delay(600, sCt).ConfigureAwait(false);
                                        long idle = Environment.TickCount64 - Volatile.Read(ref lastRxMs);
                                        if (idle > 10_000)
                                        {
                                            endReason = $"连接超时 ({idle / 1000}s 无响应)";
                                            sessionCts.Cancel();
                                            break;
                                        }
                                        var pBuf = new byte[12];
                                        BinaryPrimitives.WriteInt64BigEndian(pBuf.AsSpan(0, 8), DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                                        BinaryPrimitives.WriteInt32BigEndian(pBuf.AsSpan(8, 4), Volatile.Read(ref _lastRttMs));
                                        EnqueueControl(PacketType.Ping, pBuf);
                                    }
                                }
                                catch { }
                            }, sCt);
                        }
                        else
                        {
                            endReason = ack.ErrorMessage ?? $"对方拒绝连接 ({ack.ErrorCode ?? "REJECTED"})";
                            sessionCts.Cancel();
                        }
                        break;
                    }

                    case PacketType.VideoFrame:
                    {
                        var payload = pkt.Value.Payload;
                        if (payload.Length > 8)
                        {
                            int w = BinaryPrimitives.ReadUInt16BigEndian(payload.AsSpan(0, 2));
                            int h = BinaryPrimitives.ReadUInt16BigEndian(payload.AsSpan(2, 2));
                            byte codec = payload[4];
                            byte flags = payload[5];
                            int dispId = BinaryPrimitives.ReadUInt16BigEndian(payload.AsSpan(6, 2));
                            var raw = new byte[payload.Length - 8];
                            Buffer.BlockCopy(payload, 8, raw, 0, raw.Length);

                            int seq = pkt.Value.Aux;
                            if (lastSeq >= 0)
                            {
                                int delta = (seq - lastSeq) & 0xFFFF;
                                if (delta is >= 1 and <= 1000)
                                {
                                    expectedWin += delta;
                                    if (delta > 1) droppedWin += delta - 1;
                                }
                                else expectedWin++;
                            }
                            else expectedWin++;
                            lastSeq = seq;

                            lastW = w;
                            lastH = h;
                            lastCodec = codec switch
                            {
                                ProtocolConstants.VideoCodecHevc => "HEVC",
                                ProtocolConstants.VideoCodecH264 => "H.264",
                                _ => "JPEG"
                            };

                            VideoFrameReceived?.Invoke(new IncomingPcVideoFrame(w, h, codec, flags, dispId, raw, pkt.Value.TimestampMs));

                            rxFramesWin++;
                            rxBytesWin += payload.Length;
                            if (winSw.ElapsedMilliseconds >= 1000 && _authenticated)
                            {
                                double sec = winSw.Elapsed.TotalSeconds;
                                int rendered = _renderedFramesConsumer?.Invoke() ?? -1;
                                double rxFps = rxFramesWin / sec;
                                double rendFps = rendered >= 0 ? rendered / sec : rxFps;
                                double mbps = rxBytesWin * 8.0 / sec / 1_000_000.0;
                                double loss = expectedWin > 0 ? Math.Clamp(droppedWin * 100.0 / expectedWin, 0, 100) : 0;
                                StatsUpdated?.Invoke(new PcClientStreamStats(
                                    (long)sessionSw.Elapsed.TotalSeconds,
                                    ActiveModeLabel,
                                    rxFps,
                                    rendFps,
                                    mbps,
                                    Volatile.Read(ref _lastRttMs),
                                    loss,
                                    lastW,
                                    lastH,
                                    lastCodec,
                                    RemoteEndpoint));
                                rxFramesWin = 0;
                                rxBytesWin = 0;
                                expectedWin = 0;
                                droppedWin = 0;
                                winSw.Restart();
                            }
                        }
                        break;
                    }

                    case PacketType.AudioFrame:
                    {
                        var payload = pkt.Value.Payload;
                        if (payload.Length > 8)
                        {
                            int sr = (int)BinaryPrimitives.ReadUInt32BigEndian(payload.AsSpan(0, 4));
                            int ch = payload[4];
                            var pcm = new byte[payload.Length - 8];
                            Buffer.BlockCopy(payload, 8, pcm, 0, pcm.Length);
                            AudioFrameReceived?.Invoke(sr, ch, pcm);
                        }
                        break;
                    }

                    case PacketType.DisplayList:
                    {
                        try
                        {
                            using var doc = JsonDocument.Parse(pkt.Value.Payload);
                            var root = doc.RootElement;
                            var list = root.TryGetProperty("displays", out var dEl)
                                ? (JsonSerializer.Deserialize<List<DisplayInfoDto>>(dEl.GetRawText(), PacketCodec.JsonOptions) ?? new())
                                : new List<DisplayInfoDto>();
                            int actId = root.TryGetProperty("activeDisplayId", out var aEl) && aEl.TryGetInt32(out int v) ? v : 0;
                            DisplaysUpdated?.Invoke(list, actId);
                        }
                        catch { }
                        break;
                    }

                    case PacketType.ClipboardSync:
                        ClipboardReceived?.Invoke(Encoding.UTF8.GetString(pkt.Value.Payload));
                        break;

                    case PacketType.HostNotice:
                    {
                        string msg = Encoding.UTF8.GetString(pkt.Value.Payload);
                        if (!string.IsNullOrWhiteSpace(msg)) HostNoticeReceived?.Invoke(msg);
                        break;
                    }

                    case PacketType.CursorShape:
                    {
                        if (pkt.Value.Payload.Length >= 10)
                        {
                            bool vis = pkt.Value.Payload[8] != 0;
                            byte fmtFlags = pkt.Value.Payload[9];
                            bool rel = !vis || (fmtFlags & 0x10) != 0;
                            if (rel != lastRelMouse)
                            {
                                lastRelMouse = rel;
                                RelativeMouseModeChanged?.Invoke(rel);
                            }
                        }
                        break;
                    }

                    case PacketType.Pong:
                    {
                        if (pkt.Value.Payload.Length >= 8)
                        {
                            long sent = BinaryPrimitives.ReadInt64BigEndian(pkt.Value.Payload.AsSpan(0, 8));
                            int rtt = (int)Math.Clamp(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - sent, 0, 9999);
                            Volatile.Write(ref _lastRttMs, rtt);
                        }
                        break;
                    }

                    case PacketType.Disconnect:
                        endReason = pkt.Value.Payload.Length > 0 ? Encoding.UTF8.GetString(pkt.Value.Payload) : "对方电脑已断开连接";
                        sessionCts.Cancel();
                        break;
                }
            }

            sessionCts.Cancel();
            try { await writerTask.WaitAsync(TimeSpan.FromMilliseconds(300)); } catch { }
            if (pingTask != null) { try { await pingTask.WaitAsync(TimeSpan.FromMilliseconds(200)); } catch { } }
        }
        catch (OperationCanceledException)
        {
            endReason = "已断开连接";
        }
        catch (Exception ex)
        {
            endReason = $"连接失败: {ex.Message}";
        }
        finally
        {
            _authenticated = false;
            var t = _transport;
            _transport = null;
            if (t != null) { try { await t.DisposeAsync(); } catch { } }
            Disconnected?.Invoke(endReason);
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        Disconnect();
        try { _cts?.Dispose(); } catch { }
        try { _writeSignal.Dispose(); } catch { }
    }
}
