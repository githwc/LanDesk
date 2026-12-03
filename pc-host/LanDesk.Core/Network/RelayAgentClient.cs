using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using LanDesk.Core.Capture;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Network;

public sealed record RelayAgentStatus(bool Connected, bool SignalingOnly, string Message);

/// <summary>
/// Maintains a lightweight outbound signaling connection to the Rendezvous/P2P/Relay server (~50B heartbeat / 15s):
///   1) Registers identity + physical LAN IPv4 endpoints + global public IPv6 endpoints + MAC address (for WOL)
///      so authorized clients connect DIRECTLY via LAN IPv4 or public IPv6 TCP (zero media traffic on self-hosted relay!).
///   2) Handles RELAY_P2P_OFFER: binds physical-NIC IPv6 &amp; IPv4 UDP sockets (bypassing Clash TUN!),
///      runs RFC 5389 STUN discovery, replies RELAY_P2P_ANSWER, executes simultaneous bidirectional UDP NAT
///      hole punching, and hands off the uncapped high-speed Reliable UDP P2P transport straight into RemoteHostServer!
///   3) Last-resort fallback: if BOTH server and host allow relay data and all direct/P2P paths are blocked,
///      opens a rate-limited bridged socket on RELAY_INCOMING.
/// </summary>
public sealed class RelayAgentClient : IDisposable
{
    private readonly HostSettings _settings;
    private readonly ScreenCaptureEngine _capture;
    private readonly RemoteHostServer _hostServer;
    private readonly Action<string> _log;

    private CancellationTokenSource? _cts;
    private Task? _loopTask;

    // Pre-warmed standby UDP P2P socket bundle: eliminates 750-950ms PC STUN wait on EVERY incoming P2P connection!
    private sealed class StandbyP2pBundle : IDisposable
    {
        public required List<Socket> CandidateSockets { get; init; }
        public required Socket? V4Socket { get; init; }
        public required List<string> HostEndpoints { get; init; }
        public required StunNatProbeResult V4Probe { get; init; }
        public required IPAddress? PrimaryLanIp { get; init; }
        public required string EndpointSignature { get; init; }
        public long LastVerifiedTickMs { get; set; }

        public void Dispose()
        {
            foreach (var s in CandidateSockets)
            {
                try { s.Close(); s.Dispose(); } catch { }
            }
        }
    }

    private readonly object _standbyLock = new();
    private StandbyP2pBundle? _standbyBundle;
    private int _standbyWarmingFlag = 0;
    private volatile string _cachedFastestStunV4 = "";
    private volatile string _cachedHostNatType = "unknown";
    private int _cachedHostPortDelta = 0;

    public event Action<RelayAgentStatus>? StatusChanged;

    public RelayAgentClient(HostSettings settings, ScreenCaptureEngine capture, RemoteHostServer hostServer, Action<string> log)
    {
        _settings = settings;
        _capture = capture;
        _hostServer = hostServer;
        _log = log;
    }

    public void Restart()
    {
        Stop();
        var cfg = _settings.Relay;
        if (!cfg.Enabled || string.IsNullOrWhiteSpace(cfg.ServerHost) || string.IsNullOrWhiteSpace(cfg.SecretKey))
        {
            StatusChanged?.Invoke(new RelayAgentStatus(false, true, "局域网极速直连就绪"));
            return;
        }

        _cts = new CancellationTokenSource();
        _loopTask = Task.Run(() => RunLoopAsync(_cts.Token));
    }

    private object BuildRegisterPayload(string token, bool allowRelayData, out string endpointSignature)
    {
        var displays = _capture.GetDisplays();
        var active = _capture.GetActiveDisplay();
        var lanEndpoints = NetworkHelper.GetActiveLanInterfaces()
            .Where(i => !i.IsVirtual)
            .Select(i => $"{i.IpAddress}:{_settings.TcpPort}")
            .Distinct()
            .ToList();
        var ipv6Endpoints = NetworkHelper.GetGlobalIpv6Addresses()
            .Select(ip => $"[{ip}]:{_settings.TcpPort}")
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();

        endpointSignature = string.Join("|", lanEndpoints) + "##" + string.Join("|", ipv6Endpoints);

        return new
        {
            token,
            deviceId = _settings.DeviceId,
            hostName = Environment.MachineName,
            lanEndpoints,
            ipv6Endpoints,
            macAddress = NetworkHelper.GetPrimaryPhysicalMacAddress() ?? "",
            screenWidth = active.Width,
            screenHeight = active.Height,
            monitorCount = displays.Count,
            requiresPin = _settings.RequirePin,
            allowRelayData,
            p2pCapable = true
        };
    }

    private async Task RunLoopAsync(CancellationToken ct)
    {
        bool wasConnected = false;
        while (!ct.IsCancellationRequested)
        {
            var cfg = _settings.Relay;
            string host = cfg.ServerHost?.Trim() ?? "";
            int port = cfg.ServerPort > 0 ? cfg.ServerPort : ProtocolConstants.BuiltInRelayPort;
            string token = cfg.SecretKey?.Trim() ?? "";

            if (!cfg.Enabled || string.IsNullOrWhiteSpace(host) || string.IsNullOrWhiteSpace(token))
            {
                StatusChanged?.Invoke(new RelayAgentStatus(false, true, "局域网极速直连就绪"));
                return;
            }

            TcpClient? tcp = null;
            try
            {
                tcp = new TcpClient { NoDelay = true };
                LanTcpTransport.EnableTcpKeepAlive(tcp.Client, keepAliveSec: 10, intervalSec: 3, retryCount: 3);
                using var connCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                connCts.CancelAfter(TimeSpan.FromSeconds(6));
                await tcp.ConnectAsync(host, port, connCts.Token).ConfigureAwait(false);

                var stream = tcp.GetStream();
                using var sigWriteLock = new SemaphoreSlim(1, 1);

                var regPayload = BuildRegisterPayload(token, cfg.AllowRelayData, out string lastEpSig);
                await PacketCodec.WriteJsonAsync(stream, PacketType.RelayRegister, regPayload, 0, ct).ConfigureAwait(false);

                using var ackTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
                ackTimeout.CancelAfter(TimeSpan.FromSeconds(8));
                var ackPkt = await PacketCodec.ReadPacketAsync(stream, ackTimeout.Token).ConfigureAwait(false);
                if (ackPkt == null || ackPkt.Value.Type != PacketType.RelayAck)
                {
                    throw new IOException("在线服务未响应");
                }

                using var ackDoc = JsonDocument.Parse(ackPkt.Value.Payload);
                var root = ackDoc.RootElement;
                bool ok = root.TryGetProperty("ok", out var okProp) && okProp.GetBoolean();
                if (!ok)
                {
                    string errMsg = root.TryGetProperty("message", out var mProp) ? (mProp.GetString() ?? "鉴权失败") : "鉴权失败";
                    StatusChanged?.Invoke(new RelayAgentStatus(false, true, "本地直连就绪"));
                    _log($"[{DateTime.Now:HH:mm:ss}] 云端在线服务校验失败: {errMsg}");
                    await Task.Delay(TimeSpan.FromSeconds(30), ct).ConfigureAwait(false);
                    continue;
                }

                bool serverSignalingOnly = !root.TryGetProperty("signalingOnly", out var soProp) || soProp.GetBoolean();
                bool effectiveSignalingOnly = serverSignalingOnly || !cfg.AllowRelayData;
                var v6Count = NetworkHelper.GetGlobalIpv6Addresses().Count;

                if (!wasConnected)
                {
                    _log(v6Count > 0
                        ? $"[{DateTime.Now:HH:mm:ss}] 全网直连与 P2P 穿透服务已就绪（已上报 {v6Count} 个公网 IPv6 + UDP 打洞穿透，5G/异网满速直连）"
                        : $"[{DateTime.Now:HH:mm:ss}] 全网直连与 P2P 穿透服务已就绪（同网极速直连 · 5G/异网自动 UDP P2P 打洞）");
                }
                wasConnected = true;
                StatusChanged?.Invoke(new RelayAgentStatus(true, effectiveSignalingOnly,
                    v6Count > 0 ? "全网在线 · IPv6+P2P 满速直连" : "全网在线 · P2P 直连就绪"));

                // Immediately pre-warm a standby UDP P2P socket bundle so incoming phone P2P connects in ~0ms STUN time!
                _ = Task.Run(() => EnsureStandbyBundleAsync(stunV4Hint: null, ct), ct);

                // Heartbeat + Pong watchdog + automatic IPv6/LAN address change sync + standby UDP NAT keepalive!
                using var sessionCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                long lastRxTickMs = Environment.TickCount64;
                int pingCycles = 0;
                var pingTask = Task.Run(async () =>
                {
                    try
                    {
                        while (!sessionCts.IsCancellationRequested)
                        {
                            await Task.Delay(TimeSpan.FromSeconds(15), sessionCts.Token).ConfigureAwait(false);
                            long idleMs = Environment.TickCount64 - Volatile.Read(ref lastRxTickMs);
                            if (idleMs > 48_000)
                            {
                                _log($"[{DateTime.Now:HH:mm:ss}] 后台在线心跳超时 ({idleMs / 1000}s 无响应)，自动重建连接...");
                                sessionCts.Cancel();
                                try { tcp.Close(); } catch { }
                                break;
                            }

                            // Keep the pre-warmed standby UDP NAT mapping hot every 15s (tiny 20-byte STUN keepalive!)
                            _ = Task.Run(() => KeepStandbyWarmAsync(sessionCts.Token), sessionCts.Token);

                            pingCycles++;
                            await sigWriteLock.WaitAsync(sessionCts.Token).ConfigureAwait(false);
                            try
                            {
                                // Every ~3 minutes, re-sync IPv6/LAN addresses in case ISP rotated dynamic IPv6 prefix!
                                if (pingCycles % 12 == 0)
                                {
                                    var refreshed = BuildRegisterPayload(token, cfg.AllowRelayData, out string newSig);
                                    if (!string.Equals(newSig, lastEpSig, StringComparison.Ordinal))
                                    {
                                        lastEpSig = newSig;
                                        await PacketCodec.WriteJsonAsync(stream, PacketType.RelayRegister, refreshed, 0, sessionCts.Token).ConfigureAwait(false);
                                        continue;
                                    }
                                }
                                await PacketCodec.WritePacketAsync(stream, PacketType.Ping, Array.Empty<byte>(), 0, 0, 0, sessionCts.Token).ConfigureAwait(false);
                            }
                            finally
                            {
                                sigWriteLock.Release();
                            }
                        }
                    }
                    catch { }
                }, sessionCts.Token);

                while (!sessionCts.IsCancellationRequested)
                {
                    var pkt = await PacketCodec.ReadPacketAsync(stream, sessionCts.Token).ConfigureAwait(false);
                    if (pkt == null) break;
                    Volatile.Write(ref lastRxTickMs, Environment.TickCount64);

                    if (pkt.Value.Type == PacketType.RelayP2pOffer)
                    {
                        using var doc = JsonDocument.Parse(pkt.Value.Payload);
                        var r = doc.RootElement;
                        string sessionToken = r.TryGetProperty("sessionToken", out var st) ? (st.GetString() ?? "") : "";
                        string clientName = r.TryGetProperty("clientName", out var cn) ? (cn.GetString() ?? "Android") : "Android";
                        string clientIp = r.TryGetProperty("clientIp", out var ci) ? (ci.GetString() ?? "") : "";
                        var clientEndpoints = ReadStringList(r, "clientEndpoints");
                        string clientNatType = r.TryGetProperty("clientNatType", out var cnt) ? (cnt.GetString() ?? "unknown") : "unknown";
                        int clientPortDelta = r.TryGetProperty("clientPortDelta", out var cpd) && cpd.TryGetInt32(out int dv) ? dv : 0;
                        var stunV4 = ReadStringList(r, "stunServersV4");
                        var stunV6 = ReadStringList(r, "stunServersV6");
                        if (!string.IsNullOrEmpty(sessionToken))
                        {
                            // Note: pass sessionCts.Token ONLY for signaling write, and outer `ct` for P2P session lifetime
                            // so a later self-hosted relay blip NEVER interrupts an already-established direct P2P stream!
                            _ = Task.Run(() => HandleP2pOfferAsync(
                                stream, sigWriteLock, token, sessionToken, clientName, clientIp,
                                clientEndpoints, clientNatType, clientPortDelta, stunV4, stunV6, sessionCts.Token, ct), ct);
                        }
                    }
                    else if (pkt.Value.Type == PacketType.RelayIncoming && cfg.AllowRelayData)
                    {
                        using var doc = JsonDocument.Parse(pkt.Value.Payload);
                        var r = doc.RootElement;
                        string sessionToken = r.TryGetProperty("sessionToken", out var st) ? (st.GetString() ?? "") : "";
                        string clientIp = r.TryGetProperty("clientIp", out var ci) ? (ci.GetString() ?? "remote") : "remote";
                        int maxKbps = r.TryGetProperty("maxRelayKbps", out var mk) ? mk.GetInt32() : 1500;
                        if (!string.IsNullOrEmpty(sessionToken))
                        {
                            _ = Task.Run(() => OpenRelayDataBridgeAsync(host, port, token, sessionToken, clientIp, maxKbps, ct), ct);
                        }
                    }
                }

                sessionCts.Cancel();
                try { await pingTask; } catch { }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                if (wasConnected)
                {
                    wasConnected = false;
                    _log($"[{DateTime.Now:HH:mm:ss}] 后台在线服务连接波动，正在静默重连...");
                }
                StatusChanged?.Invoke(new RelayAgentStatus(false, true, "本地直连就绪"));
            }
            finally
            {
                try { tcp?.Close(); } catch { }
            }

            try { await Task.Delay(TimeSpan.FromSeconds(5), ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
        }
    }

    private async Task<StandbyP2pBundle?> BuildFreshP2pBundleAsync(
        List<string>? stunV4,
        bool fastSingleReply,
        CancellationToken ct)
    {
        var candidateSockets = new List<Socket>();
        Socket? v6PrimarySock = null;
        Socket? v6AnySock = null;
        Socket? v4Sock = null;
        try
        {
            var globalV6s = NetworkHelper.GetGlobalIpv6Addresses();
            if (globalV6s.Count > 0)
            {
                if (IPAddress.TryParse(globalV6s[0], out var primaryV6Ip))
                {
                    try
                    {
                        v6PrimarySock = new Socket(AddressFamily.InterNetworkV6, SocketType.Dgram, ProtocolType.Udp);
                        v6PrimarySock.DualMode = false;
                        v6PrimarySock.Bind(new IPEndPoint(primaryV6Ip, 0));
                        DisableUdpConnReset(v6PrimarySock);
                        candidateSockets.Add(v6PrimarySock);
                    }
                    catch
                    {
                        try { v6PrimarySock?.Dispose(); } catch { }
                        v6PrimarySock = null;
                    }
                }
                try
                {
                    v6AnySock = new Socket(AddressFamily.InterNetworkV6, SocketType.Dgram, ProtocolType.Udp);
                    v6AnySock.DualMode = false;
                    v6AnySock.Bind(new IPEndPoint(IPAddress.IPv6Any, 0));
                    DisableUdpConnReset(v6AnySock);
                    candidateSockets.Add(v6AnySock);
                }
                catch
                {
                    try { v6AnySock?.Dispose(); } catch { }
                    v6AnySock = null;
                }
            }

            // Explicitly bind IPv4 UDP socket to physical LAN NIC so Clash/Mihomo TUN NEVER hijacks STUN or P2P traffic!
            var primaryLan = NetworkHelper.GetActiveLanInterfaces().FirstOrDefault(i => !i.IsVirtual);
            try
            {
                v4Sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                v4Sock.Bind(new IPEndPoint(primaryLan?.IpAddress ?? IPAddress.Any, 0));
                DisableUdpConnReset(v4Sock);
                candidateSockets.Add(v4Sock);
            }
            catch
            {
                try { v4Sock?.Dispose(); } catch { }
                v4Sock = null;
            }

            // NOTE: IPv6 has ZERO NAT (globalV6s + localPort are already exact public endpoints in 0ms!).
            // Never block 750ms waiting on unreachable overseas IPv6 STUN servers!
            string? prefStun = string.IsNullOrEmpty(_cachedFastestStunV4) ? null : _cachedFastestStunV4;
            string? knownNat = fastSingleReply && _cachedHostNatType != "unknown" ? _cachedHostNatType : null;
            var v4Probe = v4Sock != null
                ? await StunClient.ProbeNatMappingAsync(
                    v4Sock,
                    stunV4 is { Count: > 0 } ? stunV4 : null,
                    timeoutMs: fastSingleReply ? 450 : 750,
                    ct: ct,
                    preferredFirstServer: prefStun,
                    fastKnownNatType: knownNat,
                    fastKnownPortDelta: Volatile.Read(ref _cachedHostPortDelta)).ConfigureAwait(false)
                : new StunNatProbeResult(null, null, "unknown", 0);

            if (!string.IsNullOrEmpty(v4Probe.FastestServer)) _cachedFastestStunV4 = v4Probe.FastestServer;
            if (v4Probe.NatType is "cone" or "symmetric")
            {
                _cachedHostNatType = v4Probe.NatType;
                Volatile.Write(ref _cachedHostPortDelta, v4Probe.PortDelta);
            }

            var hostEndpoints = new List<string>();
            void AddEp(string ep)
            {
                if (!string.IsNullOrWhiteSpace(ep) && !hostEndpoints.Contains(ep, StringComparer.OrdinalIgnoreCase))
                    hostEndpoints.Add(ep);
            }

            if (v6PrimarySock?.LocalEndPoint is IPEndPoint v6PriLocal && v6PriLocal.Port > 0)
            {
                AddEp($"[{v6PriLocal.Address}]:{v6PriLocal.Port}");
            }
            if (v6AnySock?.LocalEndPoint is IPEndPoint v6AnyLocal && v6AnyLocal.Port > 0)
            {
                foreach (var g6 in globalV6s)
                    AddEp($"[{g6}]:{v6AnyLocal.Port}");
            }
            if (v4Probe.PrimaryMapped != null) AddEp(StunClient.FormatEndpoint(v4Probe.PrimaryMapped));
            if (v4Probe.SecondaryMapped != null) AddEp(StunClient.FormatEndpoint(v4Probe.SecondaryMapped));
            if (v4Sock?.LocalEndPoint is IPEndPoint v4Local && primaryLan != null && v4Local.Port > 0)
            {
                AddEp($"{primaryLan.IpAddress}:{v4Local.Port}");
            }

            string epSig = (primaryLan?.IpAddress.ToString() ?? "") + "##" + string.Join("|", globalV6s);
            return new StandbyP2pBundle
            {
                CandidateSockets = candidateSockets,
                V4Socket = v4Sock,
                HostEndpoints = hostEndpoints,
                V4Probe = v4Probe,
                PrimaryLanIp = primaryLan?.IpAddress,
                EndpointSignature = epSig,
                LastVerifiedTickMs = Environment.TickCount64
            };
        }
        catch
        {
            foreach (var s in candidateSockets)
            {
                try { s.Close(); s.Dispose(); } catch { }
            }
            return null;
        }
    }

    private async Task EnsureStandbyBundleAsync(List<string>? stunV4Hint, CancellationToken ct)
    {
        if (Interlocked.CompareExchange(ref _standbyWarmingFlag, 1, 0) != 0) return;
        try
        {
            lock (_standbyLock)
            {
                if (_standbyBundle != null && Environment.TickCount64 - _standbyBundle.LastVerifiedTickMs < 45_000)
                    return;
            }
            var built = await BuildFreshP2pBundleAsync(stunV4Hint, fastSingleReply: false, ct).ConfigureAwait(false);
            if (built == null) return;
            StandbyP2pBundle? old;
            lock (_standbyLock)
            {
                old = _standbyBundle;
                _standbyBundle = built;
            }
            old?.Dispose();
        }
        catch { }
        finally
        {
            Volatile.Write(ref _standbyWarmingFlag, 0);
        }
    }

    private async Task KeepStandbyWarmAsync(CancellationToken ct)
    {
        StandbyP2pBundle? cur;
        lock (_standbyLock) { cur = _standbyBundle; }
        if (cur == null || cur.V4Socket == null)
        {
            await EnsureStandbyBundleAsync(null, ct).ConfigureAwait(false);
            return;
        }
        try
        {
            // Check if local NIC/IPv6 changed; if so rebuild cleanly
            var primaryLan = NetworkHelper.GetActiveLanInterfaces().FirstOrDefault(i => !i.IsVirtual);
            string liveSig = (primaryLan?.IpAddress.ToString() ?? "") + "##" + string.Join("|", NetworkHelper.GetGlobalIpv6Addresses());
            if (!string.Equals(liveSig, cur.EndpointSignature, StringComparison.Ordinal))
            {
                lock (_standbyLock)
                {
                    if (_standbyBundle == cur) _standbyBundle = null;
                }
                cur.Dispose();
                await EnsureStandbyBundleAsync(null, ct).ConfigureAwait(false);
                return;
            }
            // Send lightweight 1-RTT STUN keepalive on the standby v4 socket to keep NAT3 port binding alive!
            var ping = await StunClient.ProbeNatMappingAsync(
                cur.V4Socket,
                null,
                timeoutMs: 450,
                ct: ct,
                preferredFirstServer: string.IsNullOrEmpty(_cachedFastestStunV4) ? null : _cachedFastestStunV4,
                fastKnownNatType: cur.V4Probe.NatType,
                fastKnownPortDelta: cur.V4Probe.PortDelta).ConfigureAwait(false);
            if (ping.PrimaryMapped != null)
            {
                string mappedStr = StunClient.FormatEndpoint(ping.PrimaryMapped);
                if (cur.HostEndpoints.Contains(mappedStr, StringComparer.OrdinalIgnoreCase))
                {
                    cur.LastVerifiedTickMs = Environment.TickCount64;
                    return;
                }
            }
            // Mapping drifted or expired -> replace standby bundle cleanly
            lock (_standbyLock)
            {
                if (_standbyBundle == cur) _standbyBundle = null;
            }
            cur.Dispose();
            await EnsureStandbyBundleAsync(null, ct).ConfigureAwait(false);
        }
        catch { }
    }

    private StandbyP2pBundle? TryTakeFreshStandbyBundle()
    {
        lock (_standbyLock)
        {
            var b = _standbyBundle;
            if (b == null) return null;
            _standbyBundle = null;
            if (Environment.TickCount64 - b.LastVerifiedTickMs > 55_000)
            {
                b.Dispose();
                return null;
            }
            return b;
        }
    }

    private async Task HandleP2pOfferAsync(
        NetworkStream sigStream,
        SemaphoreSlim sigWriteLock,
        string token,
        string sessionToken,
        string clientName,
        string clientIp,
        List<string> clientEndpoints,
        string clientNatType,
        int clientPortDelta,
        List<string> stunV4,
        List<string> stunV6,
        CancellationToken sigCt,
        CancellationToken serviceCt)
    {
        var prepSw = System.Diagnostics.Stopwatch.StartNew();
        var candidateSockets = new List<Socket>();
        try
        {
            // Pop pre-warmed standby socket bundle in 0ms! (Falls back to 1-RTT ~20ms cold STUN if already consumed)
            bool usedStandby = false;
            var bundle = TryTakeFreshStandbyBundle();
            if (bundle != null)
            {
                usedStandby = true;
            }
            else
            {
                bundle = await BuildFreshP2pBundleAsync(stunV4, fastSingleReply: true, serviceCt).ConfigureAwait(false);
            }

            if (bundle == null || bundle.CandidateSockets.Count == 0)
            {
                _log($"[{DateTime.Now:HH:mm:ss}] P2P 准备本地套接字失败");
                return;
            }

            candidateSockets.AddRange(bundle.CandidateSockets);
            var hostEndpoints = bundle.HostEndpoints;
            var v4Probe = bundle.V4Probe;
            var primaryLanIp = bundle.PrimaryLanIp;
            long prepMs = prepSw.ElapsedMilliseconds;

            // Immediately replenish next standby bundle in background for future reconnects!
            _ = Task.Run(async () =>
            {
                try { await Task.Delay(250, serviceCt).ConfigureAwait(false); } catch { return; }
                await EnsureStandbyBundleAsync(stunV4, serviceCt).ConfigureAwait(false);
            }, serviceCt);

            // Reply RELAY_P2P_ANSWER to self-hosted signaling server immediately (<2ms when pre-warmed!) so phone starts punching simultaneously!
            await sigWriteLock.WaitAsync(sigCt).ConfigureAwait(false);
            try
            {
                await PacketCodec.WriteJsonAsync(sigStream, PacketType.RelayP2pAnswer, new
                {
                    token,
                    sessionToken,
                    hostEndpoints,
                    hostNatType = v4Probe.NatType,
                    hostPortDelta = v4Probe.PortDelta
                }, 0, sigCt).ConfigureAwait(false);
            }
            finally
            {
                sigWriteLock.Release();
            }

            var peerEps = new List<IPEndPoint>();
            foreach (var raw in clientEndpoints)
            {
                var ep = StunClient.ParseEndpoint(raw);
                if (ep != null) peerEps.Add(ep);
            }

            bool peerSymmetric = string.Equals(clientNatType, "symmetric", StringComparison.OrdinalIgnoreCase);
            bool wideStridePeer = peerSymmetric && Math.Abs(clientPortDelta) > 64;
            _log($"[{DateTime.Now:HH:mm:ss}] 收到 {clientName} 公网 P2P 请求 ({(usedStandby ? $"预热秒出 {prepMs}ms" : $"冷探测 {prepMs}ms")} | 对端NAT={clientNatType}/d={clientPortDelta}{(wideStridePeer ? " 宽域极速梳状" : "")} -> 本机NAT={v4Probe.NatType}/d={v4Probe.PortDelta})...");

            var punchOptions = new UdpPunchOptions(
                LocalIsSymmetric: v4Probe.IsSymmetric,
                PeerIsSymmetric: peerSymmetric,
                PeerPortDelta: clientPortDelta,
                LocalV4BindAddress: primaryLanIp,
                ExtraSymmetricSockets: v4Probe.IsSymmetric && Math.Abs(v4Probe.PortDelta) > 64 ? 140 : 32,
                BirthdaySprayCount: wideStridePeer ? 900 : 320,
                LocalPortDelta: v4Probe.PortDelta);

            var punchResult = await UdpP2pPuncher.PunchAsync(
                candidateSockets,
                peerEps,
                sessionToken,
                isHost: true,
                options: punchOptions,
                timeoutMs: wideStridePeer ? 5200 : 4200,
                ct: serviceCt).ConfigureAwait(false);

            if (punchResult != null)
            {
                // Winning socket is now owned by UdpP2pTransport (losing sockets already disposed by PunchAsync)
                var transport = new UdpP2pTransport(punchResult.Socket, punchResult.RemoteEndPoint, sessionToken, isHost: true);
                _log($"[{DateTime.Now:HH:mm:ss}] ⚡ 公网 P2P 打洞成功 ({transport.TransportName}, 总耗时 {prepSw.ElapsedMilliseconds}ms) -> {transport.RemoteEndpointDescription}");
                await _hostServer.AcceptExternalTransportAsync(transport, bitrateCapKbps: null, serviceCt).ConfigureAwait(false);
                return;
            }

            _log($"[{DateTime.Now:HH:mm:ss}] P2P 打洞超时 ({clientName} / {clientIp} | 对端NAT={clientNatType} 本机NAT={v4Probe.NatType})，等待客户端自动切换保底通道");
            foreach (var s in candidateSockets)
            {
                try { s.Close(); s.Dispose(); } catch { }
            }
        }
        catch (Exception ex)
        {
            _log($"[{DateTime.Now:HH:mm:ss}] P2P 打洞异常: {ex.Message}");
            foreach (var s in candidateSockets)
            {
                try { s.Close(); s.Dispose(); } catch { }
            }
        }
    }

    private static void DisableUdpConnReset(Socket sock)
    {
        try
        {
            const int SIO_UDP_CONNRESET = -1744830452;
            sock.IOControl((IOControlCode)SIO_UDP_CONNRESET, new byte[] { 0 }, null);
        }
        catch { }
    }

    private static List<string> ReadStringList(JsonElement root, string propName)
    {
        var list = new List<string>();
        if (root.TryGetProperty(propName, out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in arr.EnumerateArray())
            {
                var s = item.GetString();
                if (!string.IsNullOrWhiteSpace(s)) list.Add(s.Trim());
            }
        }
        return list;
    }

    private async Task OpenRelayDataBridgeAsync(string host, int port, string token, string sessionToken, string clientIp, int maxRelayKbps, CancellationToken ct)
    {
        TcpClient? dataTcp = null;
        try
        {
            dataTcp = new TcpClient { NoDelay = true };
            LanTcpTransport.EnableTcpKeepAlive(dataTcp.Client, keepAliveSec: 10, intervalSec: 3, retryCount: 3);
            await dataTcp.ConnectAsync(host, port, ct).ConfigureAwait(false);
            var stream = dataTcp.GetStream();

            await PacketCodec.WriteJsonAsync(stream, PacketType.RelayBind, new
            {
                token,
                sessionToken
            }, 0, ct).ConfigureAwait(false);

            var ack = await PacketCodec.ReadPacketAsync(stream, ct).ConfigureAwait(false);
            if (ack == null || ack.Value.Type != PacketType.RelayAck)
            {
                dataTcp.Close();
                return;
            }
            using var doc = JsonDocument.Parse(ack.Value.Payload);
            if (!doc.RootElement.TryGetProperty("ok", out var okProp) || !okProp.GetBoolean())
            {
                dataTcp.Close();
                return;
            }

            _log($"[{DateTime.Now:HH:mm:ss}] 已建立云端保底中转通道 (限速 {maxRelayKbps} kbps)");
            var transport = new LanTcpTransport(dataTcp, "Cloud-Bridge", $"Remote({clientIp})");
            await _hostServer.AcceptExternalTransportAsync(transport, maxRelayKbps, ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log($"[{DateTime.Now:HH:mm:ss}] 建立远程通道失败: {ex.Message}");
            try { dataTcp?.Close(); } catch { }
        }
    }

    public void Stop()
    {
        try { _cts?.Cancel(); } catch { }
        _cts?.Dispose();
        _cts = null;
        StandbyP2pBundle? old;
        lock (_standbyLock)
        {
            old = _standbyBundle;
            _standbyBundle = null;
        }
        old?.Dispose();
    }

    public void Dispose() => Stop();
}
