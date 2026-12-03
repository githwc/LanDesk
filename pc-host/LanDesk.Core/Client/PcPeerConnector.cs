using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using LanDesk.Core.Network;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Client;

public sealed record PcResolvedTransport(
    IRemoteTransport Transport,
    string ModeLabel,
    bool IsRelayed,
    int RelayCapKbps,
    string DiagnosticNote = "");

/// <summary>
/// 4-Tier Direct-First PC-to-PC Connection Waterfall (matches Android client 100%):
///   Tier 1: Same-LAN IPv4 Direct TCP ("极速直连")
///   Tier 2: Public IPv6 Dual-Stack Direct TCP ("公网直连 (IPv6)")
///   Tier 3: Simultaneous Bidirectional IPv6 + IPv4 UDP NAT Hole-Punching ("P2P直连")
///   Tier 4: Built-in Cloud Relay Fallback ("云端中转")
/// </summary>
public static class PcPeerConnector
{
    public static async Task<PcResolvedTransport> ConnectAsync(
        RemotePeerInfo peer,
        HostSettings localSettings,
        bool forceRelayOnly,
        Action<string>? onProgress,
        CancellationToken ct)
    {
        var diag = new List<string>();

        // Tier 1: Direct LAN IPv4 TCP (try known LAN endpoints immediately before touching relay!)
        if (!forceRelayOnly && peer.LanEndpoints.Count > 0)
        {
            onProgress?.Invoke("正在尝试局域网极速直连...");
            var lanWin = await TryConnectTcpParallelAsync(peer.LanEndpoints, "LAN-TCP", timeoutMs: 1100, ct).ConfigureAwait(false);
            if (lanWin != null)
            {
                return new PcResolvedTransport(lanWin, "极速直连", IsRelayed: false, RelayCapKbps: 0);
            }
            diag.Add("局域网直连超时");
        }

        // Tier 2: Direct Public IPv6 TCP (if peer already reported IPv6 endpoints)
        if (!forceRelayOnly && peer.Ipv6Endpoints.Count > 0 && NetworkHelper.GetGlobalIpv6Addresses().Count > 0)
        {
            onProgress?.Invoke("正在尝试公网 IPv6 满速直连...");
            var v6Win = await TryConnectTcpParallelAsync(peer.Ipv6Endpoints, "Direct-IPv6", timeoutMs: 1600, ct).ConfigureAwait(false);
            if (v6Win != null)
            {
                return new PcResolvedTransport(v6Win, "公网直连 (IPv6)", IsRelayed: false, RelayCapKbps: 0);
            }
            diag.Add("IPv6直连超时");
        }

        // If peer has a DeviceId and relay signaling is configured, run full signaling + P2P + relay waterfall!
        var cfg = localSettings.Relay;
        string rHost = string.IsNullOrWhiteSpace(cfg.ServerHost) ? ProtocolConstants.BuiltInRelayHost : cfg.ServerHost.Trim();
        int rPort = cfg.ServerPort > 0 ? cfg.ServerPort : ProtocolConstants.BuiltInRelayPort;
        string token = string.IsNullOrWhiteSpace(cfg.SecretKey) ? ProtocolConstants.BuiltInRelayToken : cfg.SecretKey.Trim();

        if (string.IsNullOrWhiteSpace(peer.DeviceId) || string.IsNullOrWhiteSpace(rHost) || string.IsNullOrWhiteSpace(token))
        {
            throw new InvalidOperationException($"无法直连到 {peer.HostName} ({peer.PrimaryDisplayAddress})：{string.Join(" · ", diag)}");
        }

        onProgress?.Invoke("正在通过信令服务获取最佳直连/P2P 路由...");
        List<string> sigLanEps;
        List<string> sigV6Eps;
        List<string> stunV4;
        List<string> stunV6;
        string hostPubIp;
        string clientObsIp;
        bool p2pCapable;
        bool relayAvailable;
        int relayCapKbps;

        using (var sigTcp = new TcpClient { NoDelay = true })
        {
            using var sCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            sCts.CancelAfter(4500);
            await sigTcp.ConnectAsync(rHost, rPort, sCts.Token).ConfigureAwait(false);
            var stream = sigTcp.GetStream();
            await PacketCodec.WriteJsonAsync(stream, PacketType.RelayDial, new
            {
                token,
                targetDeviceId = peer.DeviceId.Trim(),
                clientName = Environment.MachineName,
                preferDirect = !forceRelayOnly,
                requestRelay = false
            }, 0, sCts.Token).ConfigureAwait(false);

            var ackPkt = await PacketCodec.ReadPacketAsync(stream, sCts.Token).ConfigureAwait(false);
            if (ackPkt == null) throw new InvalidOperationException("在线信令服务响应超时");
            using var doc = JsonDocument.Parse(ackPkt.Value.Payload);
            var root = doc.RootElement;
            if (!root.TryGetProperty("ok", out var okEl) || !okEl.GetBoolean())
            {
                string msg = root.TryGetProperty("message", out var mEl) ? (mEl.GetString() ?? "目标电脑当前不在线") : "目标电脑当前不在线";
                throw new InvalidOperationException(msg);
            }
            sigLanEps = ReadStrList(root, "lanEndpoints");
            sigV6Eps = ReadStrList(root, "ipv6Endpoints");
            stunV4 = ReadStrList(root, "stunServersV4");
            stunV6 = ReadStrList(root, "stunServersV6");
            hostPubIp = root.TryGetProperty("publicIp", out var hp) ? (hp.GetString() ?? "").Trim() : "";
            clientObsIp = root.TryGetProperty("clientObservedIp", out var cp) ? (cp.GetString() ?? "").Trim() : "";
            p2pCapable = root.TryGetProperty("p2pCapable", out var p2) && p2.GetBoolean();
            relayAvailable = root.TryGetProperty("relayAvailable", out var ra) && ra.GetBoolean();
            relayCapKbps = root.TryGetProperty("relayCapKbps", out var rc) && rc.TryGetInt32(out int rcv) ? rcv : 1500;
        }

        // Retry newly discovered LAN endpoints if same public IP
        bool likelySameLan = string.IsNullOrEmpty(hostPubIp) || string.IsNullOrEmpty(clientObsIp) ||
                             string.Equals(hostPubIp, clientObsIp, StringComparison.OrdinalIgnoreCase);
        if (!forceRelayOnly && likelySameLan)
        {
            var freshLan = sigLanEps.Where(e => !peer.LanEndpoints.Contains(e, StringComparer.OrdinalIgnoreCase)).ToList();
            if (freshLan.Count > 0)
            {
                var lanWin2 = await TryConnectTcpParallelAsync(freshLan, "LAN-TCP", timeoutMs: 1000, ct).ConfigureAwait(false);
                if (lanWin2 != null)
                    return new PcResolvedTransport(lanWin2, "极速直连", IsRelayed: false, RelayCapKbps: 0);
            }
        }

        // Retry newly discovered IPv6 endpoints
        if (!forceRelayOnly && sigV6Eps.Count > 0 && NetworkHelper.GetGlobalIpv6Addresses().Count > 0)
        {
            var freshV6 = sigV6Eps.Where(e => !peer.Ipv6Endpoints.Contains(e, StringComparer.OrdinalIgnoreCase)).ToList();
            if (freshV6.Count > 0)
            {
                onProgress?.Invoke("正在尝试公网 IPv6 直连...");
                var v6Win2 = await TryConnectTcpParallelAsync(freshV6, "Direct-IPv6", timeoutMs: 1600, ct).ConfigureAwait(false);
                if (v6Win2 != null)
                    return new PcResolvedTransport(v6Win2, "公网直连 (IPv6)", IsRelayed: false, RelayCapKbps: 0);
            }
        }

        // Tier 3: Simultaneous Bidirectional UDP NAT Hole-Punching (IPv6 + IPv4 STUN + Birthday Paradox!)
        if (!forceRelayOnly && p2pCapable)
        {
            onProgress?.Invoke("正在建立跨网 P2P 满速穿透...");
            var p2p = await TryUdpP2pPunchAsync(rHost, rPort, token, peer.DeviceId.Trim(), stunV4, ct).ConfigureAwait(false);
            if (p2p != null)
            {
                string lbl = p2p.TransportName.Contains("IPv6", StringComparison.OrdinalIgnoreCase) ? "P2P直连 (IPv6)" : "P2P直连 (IPv4)";
                return new PcResolvedTransport(p2p, lbl, IsRelayed: false, RelayCapKbps: 0);
            }
            diag.Add("P2P穿透未建立");
        }

        // Tier 4: Cloud Relay Fallback
        string fb = forceRelayOnly ? "手动强制云端中转" : string.Join(" · ", diag);
        if (!relayAvailable)
        {
            throw new InvalidOperationException($"直连与 P2P 均不可达 ({fb})，且目标电脑未开启云端保底中转");
        }

        onProgress?.Invoke("正在切换云端保底中转通道...");
        var relayTcp = new TcpClient { NoDelay = true };
        try
        {
            using var rCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            rCts.CancelAfter(10_000);
            await relayTcp.ConnectAsync(rHost, rPort, rCts.Token).ConfigureAwait(false);
            var rStream = relayTcp.GetStream();
            await PacketCodec.WriteJsonAsync(rStream, PacketType.RelayDial, new
            {
                token,
                targetDeviceId = peer.DeviceId.Trim(),
                clientName = Environment.MachineName,
                requestRelay = true,
                fallbackReason = fb
            }, 0, rCts.Token).ConfigureAwait(false);

            var rAck = await PacketCodec.ReadPacketAsync(rStream, rCts.Token).ConfigureAwait(false);
            if (rAck == null) throw new InvalidOperationException("云端中转握手超时");
            using var doc = JsonDocument.Parse(rAck.Value.Payload);
            var root = doc.RootElement;
            if (!root.TryGetProperty("ok", out var okEl) || !okEl.GetBoolean())
            {
                string msg = root.TryGetProperty("message", out var mEl) ? (mEl.GetString() ?? "云端中转建连失败") : "云端中转建连失败";
                throw new InvalidOperationException(msg);
            }
            int cap = root.TryGetProperty("maxRelayKbps", out var capEl) && capEl.TryGetInt32(out int cv) ? cv : relayCapKbps;
            var transport = new LanTcpTransport(relayTcp, "Cloud-Relay", $"{rHost}:{rPort}");
            return new PcResolvedTransport(transport, "云端中转", IsRelayed: true, RelayCapKbps: cap, DiagnosticNote: fb);
        }
        catch
        {
            try { relayTcp.Close(); } catch { }
            throw;
        }
    }

    private static async Task<IRemoteTransport?> TryConnectTcpParallelAsync(
        IReadOnlyList<string> endpoints,
        string transportName,
        int timeoutMs,
        CancellationToken ct)
    {
        var parsed = new List<(IPAddress ip, int port, string raw)>();
        foreach (var ep in endpoints)
        {
            if (PcPeerDiscoveryService.TryParseEndpoint(ep, out var ip, out int port))
                parsed.Add((ip, port, ep));
        }
        if (parsed.Count == 0) return null;

        using var raceCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        raceCts.CancelAfter(timeoutMs);
        var winnerTcs = new TaskCompletionSource<IRemoteTransport?>(TaskCreationOptions.RunContinuationsAsynchronously);
        int remaining = parsed.Count;

        foreach (var (ip, port, raw) in parsed)
        {
            _ = Task.Run(async () =>
            {
                TcpClient? client = null;
                try
                {
                    client = new TcpClient(ip.AddressFamily)
                    {
                        NoDelay = true,
                        ReceiveBufferSize = 1536 * 1024,
                        SendBufferSize = 256 * 1024
                    };
                    await client.ConnectAsync(ip, port, raceCts.Token).ConfigureAwait(false);
                    var transport = new LanTcpTransport(client, transportName, raw);
                    if (winnerTcs.TrySetResult(transport))
                    {
                        client = null; // ownership transferred
                        raceCts.Cancel();
                    }
                    else
                    {
                        await transport.DisposeAsync().ConfigureAwait(false);
                        client = null;
                    }
                }
                catch
                {
                    try { client?.Close(); } catch { }
                }
                finally
                {
                    if (Interlocked.Decrement(ref remaining) == 0)
                        winnerTcs.TrySetResult(null);
                }
            }, CancellationToken.None);
        }

        try { return await winnerTcs.Task.ConfigureAwait(false); }
        catch { return null; }
    }

    private static async Task<UdpP2pTransport?> TryUdpP2pPunchAsync(
        string relayHost,
        int relayPort,
        string token,
        string targetDeviceId,
        List<string> stunV4,
        CancellationToken ct)
    {
        var sockets = new List<Socket>();
        Socket? v4Sock = null;
        Socket? v6Sock = null;
        bool handedOff = false;
        try
        {
            var primaryLan = NetworkHelper.GetActiveLanInterfaces().FirstOrDefault(i => !i.IsVirtual);
            var globalV6s = NetworkHelper.GetGlobalIpv6Addresses();

            if (globalV6s.Count > 0)
            {
                try
                {
                    v6Sock = new Socket(AddressFamily.InterNetworkV6, SocketType.Dgram, ProtocolType.Udp) { DualMode = false };
                    v6Sock.Bind(new IPEndPoint(IPAddress.IPv6Any, 0));
                    DisableUdpConnReset(v6Sock);
                    sockets.Add(v6Sock);
                }
                catch { try { v6Sock?.Dispose(); } catch { } v6Sock = null; }
            }

            try
            {
                v4Sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                v4Sock.Bind(new IPEndPoint(primaryLan?.IpAddress ?? IPAddress.Any, 0));
                DisableUdpConnReset(v4Sock);
                sockets.Add(v4Sock);
            }
            catch { try { v4Sock?.Dispose(); } catch { } v4Sock = null; }

            if (sockets.Count == 0) return null;

            var v4Probe = v4Sock != null
                ? await StunClient.ProbeNatMappingAsync(v4Sock, stunV4 is { Count: > 0 } ? stunV4 : null, timeoutMs: 700, ct: ct).ConfigureAwait(false)
                : new StunNatProbeResult(null, null, "unknown", 0);

            var clientEndpoints = new List<string>();
            void AddEp(string ep)
            {
                if (!string.IsNullOrWhiteSpace(ep) && !clientEndpoints.Contains(ep, StringComparer.OrdinalIgnoreCase))
                    clientEndpoints.Add(ep);
            }
            if (v6Sock?.LocalEndPoint is IPEndPoint v6Loc && v6Loc.Port > 0)
            {
                foreach (var g6 in globalV6s) AddEp($"[{g6}]:{v6Loc.Port}");
            }
            if (v4Probe.PrimaryMapped != null) AddEp(StunClient.FormatEndpoint(v4Probe.PrimaryMapped));
            if (v4Probe.SecondaryMapped != null) AddEp(StunClient.FormatEndpoint(v4Probe.SecondaryMapped));
            if (v4Sock?.LocalEndPoint is IPEndPoint v4Loc && primaryLan != null && v4Loc.Port > 0)
                AddEp($"{primaryLan.IpAddress}:{v4Loc.Port}");

            if (clientEndpoints.Count == 0) return null;

            string sessionToken;
            List<string> hostEndpoints;
            string hostNatType;
            int hostPortDelta;

            using (var sigTcp = new TcpClient { NoDelay = true })
            {
                using var sCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                sCts.CancelAfter(5000);
                await sigTcp.ConnectAsync(relayHost, relayPort, sCts.Token).ConfigureAwait(false);
                var s = sigTcp.GetStream();
                await PacketCodec.WriteJsonAsync(s, PacketType.RelayP2pInit, new
                {
                    token,
                    targetDeviceId,
                    clientName = Environment.MachineName,
                    clientEndpoints,
                    clientNatType = v4Probe.NatType,
                    clientPortDelta = v4Probe.PortDelta
                }, 0, sCts.Token).ConfigureAwait(false);

                var ans = await PacketCodec.ReadPacketAsync(s, sCts.Token).ConfigureAwait(false);
                if (ans == null) return null;
                using var doc = JsonDocument.Parse(ans.Value.Payload);
                var root = doc.RootElement;
                if (!root.TryGetProperty("ok", out var okEl) || !okEl.GetBoolean()) return null;
                sessionToken = root.TryGetProperty("sessionToken", out var st) ? (st.GetString() ?? "") : "";
                hostEndpoints = ReadStrList(root, "hostEndpoints");
                hostNatType = root.TryGetProperty("hostNatType", out var hn) ? (hn.GetString() ?? "unknown") : "unknown";
                hostPortDelta = root.TryGetProperty("hostPortDelta", out var hd) && hd.TryGetInt32(out int hdv) ? hdv : 0;
            }

            if (string.IsNullOrWhiteSpace(sessionToken) || hostEndpoints.Count == 0) return null;

            var peerIps = new List<IPEndPoint>();
            foreach (var ep in hostEndpoints)
            {
                if (PcPeerDiscoveryService.TryParseEndpoint(ep, out var ip, out int port))
                    peerIps.Add(new IPEndPoint(ip, port));
            }
            if (peerIps.Count == 0) return null;

            var opts = new UdpPunchOptions(
                LocalIsSymmetric: v4Probe.IsSymmetric,
                PeerIsSymmetric: string.Equals(hostNatType, "symmetric", StringComparison.OrdinalIgnoreCase),
                PeerPortDelta: hostPortDelta,
                LocalV4BindAddress: primaryLan?.IpAddress,
                LocalPortDelta: v4Probe.PortDelta);

            var punched = await UdpP2pPuncher.PunchAsync(sockets, peerIps, sessionToken, isHost: false, opts, timeoutMs: 3600, ct: ct).ConfigureAwait(false);
            if (punched == null) return null;

            handedOff = true;
            return new UdpP2pTransport(punched.Socket, punched.RemoteEndPoint, sessionToken, isHost: false);
        }
        catch
        {
            return null;
        }
        finally
        {
            if (!handedOff)
            {
                foreach (var s in sockets)
                {
                    try { s.Close(); s.Dispose(); } catch { }
                }
            }
        }
    }

    private static List<string> ReadStrList(JsonElement obj, string prop)
    {
        var list = new List<string>();
        if (!obj.TryGetProperty(prop, out var arr) || arr.ValueKind != JsonValueKind.Array) return list;
        foreach (var el in arr.EnumerateArray())
        {
            var s = el.GetString()?.Trim();
            if (!string.IsNullOrEmpty(s)) list.Add(s);
        }
        return list;
    }

    private static void DisableUdpConnReset(Socket s)
    {
        try
        {
            const int SIO_UDP_CONNRESET = -1744830452;
            s.IOControl((IOControlCode)SIO_UDP_CONNRESET, new byte[] { 0 }, null);
        }
        catch { }
    }
}
