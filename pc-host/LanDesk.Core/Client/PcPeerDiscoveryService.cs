using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Client;

public sealed class RemotePeerInfo
{
    public string DeviceId { get; set; } = string.Empty;
    public string HostName { get; set; } = "Windows PC";
    public List<string> LanEndpoints { get; set; } = new();
    public List<string> Ipv6Endpoints { get; set; } = new();
    public string PublicIp { get; set; } = string.Empty;
    public string MacAddress { get; set; } = string.Empty;
    public int Port { get; set; } = ProtocolConstants.DefaultTcpPort;
    public int ScreenWidth { get; set; } = 1920;
    public int ScreenHeight { get; set; } = 1080;
    public int MonitorCount { get; set; } = 1;
    public bool RequiresPin { get; set; }
    public bool IsLanVisible { get; set; }
    public bool IsCloudOnline { get; set; }
    public bool P2pCapable { get; set; }
    public bool RelayAvailable { get; set; }
    public int RelayCapKbps { get; set; }
    public long LastSeenTickMs { get; set; }
    public byte[]? WallpaperJpeg { get; set; }

    public string PrimaryDisplayAddress
    {
        get
        {
            if (LanEndpoints.Count > 0) return LanEndpoints[0];
            if (Ipv6Endpoints.Count > 0) return Ipv6Endpoints[0];
            if (!string.IsNullOrWhiteSpace(DeviceId)) return $"ID {DeviceId}";
            return "未知地址";
        }
    }

    public string ResolutionLabel => (ScreenWidth > 0 && ScreenHeight > 0) ? $"{ScreenWidth}×{ScreenHeight}" : "Windows 桌面";

    public string RouteBadge => IsLanVisible
        ? "局域网极速直连"
        : (Ipv6Endpoints.Count > 0 ? "公网 IPv6 / P2P" : (P2pCapable ? "公网 P2P 直连" : "在线直连"));

    public string UniqueKey => !string.IsNullOrWhiteSpace(DeviceId)
        ? DeviceId.Trim().ToUpperInvariant()
        : (LanEndpoints.FirstOrDefault() ?? HostName).Trim().ToUpperInvariant();
}

/// <summary>
/// Discovers other LanDesk Windows PCs for PC-to-PC mutual remote control across BOTH:
///   1) Multi-NIC LAN UDP Broadcast + Multicast (239.255.211.19:21119) — instant 1ms same-LAN discovery
///   2) Built-in Cloud Online Directory (PacketType.RelayList) — automatic cross-network / 5G / remote PC discovery!
/// Automatically filters out the local machine itself and fetches real desktop wallpaper thumbnails in the background.
/// </summary>
public sealed class PcPeerDiscoveryService : IDisposable
{
    private readonly HostSettings _settings;
    private readonly ConcurrentDictionary<string, RemotePeerInfo> _peers = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, long> _wallpaperLastFetchMs = new(StringComparer.OrdinalIgnoreCase);
    private readonly List<UdpClient> _listeners = new();
    private CancellationTokenSource? _cts;
    private volatile bool _running;

    public event Action<IReadOnlyList<RemotePeerInfo>>? PeersUpdated;

    public PcPeerDiscoveryService(HostSettings settings)
    {
        _settings = settings;
    }

    public IReadOnlyList<RemotePeerInfo> GetSnapshot()
    {
        long now = Environment.TickCount64;
        var list = _peers.Values
            .Where(p => now - p.LastSeenTickMs <= 22_000)
            .OrderByDescending(p => p.IsLanVisible)
            .ThenBy(p => p.HostName, StringComparer.OrdinalIgnoreCase)
            .ToList();
        return list;
    }

    public void Start()
    {
        if (_running) return;
        _running = true;
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;

        // 1. Listen for LAN host beacons & probe responses on UDP 21119 (SO_REUSEADDR shares port cleanly with LanDiscoveryResponder!)
        var mcastAddr = IPAddress.Parse(ProtocolConstants.DiscoveryMulticastGroup);
        var physicalIfaces = NetworkHelper.GetActiveLanInterfaces().Where(i => !i.IsVirtual).ToList();

        var mainUdp = CreateReusableUdp(IPAddress.Any, _settings.DiscoveryPort);
        if (mainUdp != null)
        {
            foreach (var iface in physicalIfaces)
            {
                try
                {
                    mainUdp.Client.SetSocketOption(
                        SocketOptionLevel.IP,
                        SocketOptionName.AddMembership,
                        new MulticastOption(mcastAddr, iface.IpAddress));
                }
                catch { }
            }
            _listeners.Add(mainUdp);
            _ = Task.Run(() => ListenLanBeaconsAsync(mainUdp, ct), ct);
        }

        // 2. Periodic LAN active probe + Cloud RelayList poll
        _ = Task.Run(() => DiscoveryPollLoopAsync(ct), ct);
    }

    public void TriggerImmediateRefresh()
    {
        if (!_running) return;
        var ct = _cts?.Token ?? CancellationToken.None;
        _ = Task.Run(async () =>
        {
            await SendLanProbeAsync().ConfigureAwait(false);
            await RefreshCloudPeersAsync(ct).ConfigureAwait(false);
            NotifySnapshot();
        }, ct);
    }

    private async Task DiscoveryPollLoopAsync(CancellationToken ct)
    {
        // Fast initial burst right on startup
        try
        {
            await SendLanProbeAsync().ConfigureAwait(false);
            await RefreshCloudPeersAsync(ct).ConfigureAwait(false);
            NotifySnapshot();
        }
        catch { }

        int cycle = 0;
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(3200, ct).ConfigureAwait(false);
                cycle++;
                await SendLanProbeAsync().ConfigureAwait(false);
                if (cycle % 2 == 0)
                {
                    await RefreshCloudPeersAsync(ct).ConfigureAwait(false);
                }
                PruneStalePeers();
                NotifySnapshot();
            }
            catch (OperationCanceledException) { break; }
            catch { }
        }
    }

    private async Task ListenLanBeaconsAsync(UdpClient udp, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
                try
                {
                    var res = await udp.ReceiveAsync(ct).ConfigureAwait(false);
                    ProcessLanDiscoveryPacket(res.Buffer, res.RemoteEndPoint.Address, ct);
                }
                catch (OperationCanceledException) { break; }
                catch (ObjectDisposedException) { break; }
                catch { await Task.Delay(120, ct).ConfigureAwait(false); }
            }
        }

        private void ProcessLanDiscoveryPacket(byte[] buffer, IPAddress remoteAddress, CancellationToken ct)
        {
            string text = Encoding.UTF8.GetString(buffer);
            if (!text.Contains(ProtocolConstants.DiscoveryHostMagic, StringComparison.Ordinal))
                return;

            var dto = JsonSerializer.Deserialize<DiscoveryHostDto>(buffer, PacketCodec.JsonOptions);
            if (dto == null || string.IsNullOrWhiteSpace(dto.HostName)) return;
            if (IsSelfDevice(dto.DeviceId, dto.Ips)) return;

            var eps = new List<string>();
            string srcIp = remoteAddress.ToString();
            if (!string.IsNullOrWhiteSpace(srcIp) && srcIp != "0.0.0.0" && !srcIp.StartsWith("127."))
                eps.Add($"{srcIp}:{dto.Port}");
            foreach (var ip in dto.Ips)
            {
                if (string.IsNullOrWhiteSpace(ip) || ip.StartsWith("127.") || ip.StartsWith("198.18.")) continue;
                string ep = ip.Contains(':') ? $"[{ip}]:{dto.Port}" : $"{ip}:{dto.Port}";
                if (!eps.Contains(ep, StringComparer.OrdinalIgnoreCase)) eps.Add(ep);
            }

            string key = !string.IsNullOrWhiteSpace(dto.DeviceId)
                ? dto.DeviceId.Trim().ToUpperInvariant()
                : (eps.FirstOrDefault() ?? dto.HostName).ToUpperInvariant();

            var peer = _peers.AddOrUpdate(
                key,
                _ => new RemotePeerInfo
                {
                    DeviceId = dto.DeviceId.Trim(),
                    HostName = dto.HostName.Trim(),
                    LanEndpoints = eps,
                    MacAddress = dto.MacAddress ?? "",
                    Port = dto.Port > 0 ? dto.Port : ProtocolConstants.DefaultTcpPort,
                    ScreenWidth = dto.ScreenWidth,
                    ScreenHeight = dto.ScreenHeight,
                    MonitorCount = Math.Max(1, dto.MonitorCount),
                    RequiresPin = dto.RequiresPin,
                    IsLanVisible = true,
                    LastSeenTickMs = Environment.TickCount64
                },
                (_, existing) =>
                {
                    existing.HostName = dto.HostName.Trim();
                    if (!string.IsNullOrWhiteSpace(dto.DeviceId)) existing.DeviceId = dto.DeviceId.Trim();
                    existing.LanEndpoints = MergeLists(eps, existing.LanEndpoints);
                    if (!string.IsNullOrWhiteSpace(dto.MacAddress)) existing.MacAddress = dto.MacAddress!;
                    existing.Port = dto.Port > 0 ? dto.Port : existing.Port;
                    if (dto.ScreenWidth > 0) existing.ScreenWidth = dto.ScreenWidth;
                    if (dto.ScreenHeight > 0) existing.ScreenHeight = dto.ScreenHeight;
                    existing.MonitorCount = Math.Max(1, dto.MonitorCount);
                    existing.RequiresPin = dto.RequiresPin;
                    existing.IsLanVisible = true;
                    existing.LastSeenTickMs = Environment.TickCount64;
                    return existing;
                });

            TriggerWallpaperFetchIfNeeded(peer, ct);
            NotifySnapshot();
        }

    private async Task SendLanProbeAsync()
    {
        var probeBytes = JsonSerializer.SerializeToUtf8Bytes(new DiscoveryProbeDto
        {
            Magic = ProtocolConstants.DiscoveryProbeMagic,
            ClientName = Environment.MachineName,
            Nonce = Guid.NewGuid().ToString("N")[..8]
        }, PacketCodec.JsonOptions);

        var mcastEp = new IPEndPoint(IPAddress.Parse(ProtocolConstants.DiscoveryMulticastGroup), _settings.DiscoveryPort);
        var bcastEp = new IPEndPoint(IPAddress.Broadcast, _settings.DiscoveryPort);
        var physicalIfaces = NetworkHelper.GetActiveLanInterfaces().Where(i => !i.IsVirtual).ToList();

        foreach (var iface in physicalIfaces)
        {
            try
            {
                using var sender = new UdpClient(new IPEndPoint(iface.IpAddress, 0));
                sender.EnableBroadcast = true;
                try { await sender.SendAsync(probeBytes, probeBytes.Length, new IPEndPoint(iface.BroadcastAddress, _settings.DiscoveryPort)).ConfigureAwait(false); } catch { }
                try { await sender.SendAsync(probeBytes, probeBytes.Length, mcastEp).ConfigureAwait(false); } catch { }
                try { await sender.SendAsync(probeBytes, probeBytes.Length, bcastEp).ConfigureAwait(false); } catch { }

                // Collect direct unicast replies sent back to this ephemeral probe socket (~220ms window)!
                using var replyCts = new CancellationTokenSource(220);
                while (!replyCts.IsCancellationRequested)
                {
                    try
                    {
                        var r = await sender.ReceiveAsync(replyCts.Token).ConfigureAwait(false);
                        ProcessLanDiscoveryPacket(r.Buffer, r.RemoteEndPoint.Address, _cts?.Token ?? CancellationToken.None);
                    }
                    catch { break; }
                }
            }
            catch { }
        }
    }

    public async Task RefreshCloudPeersAsync(CancellationToken ct)
    {
        var cfg = _settings.Relay;
        if (!cfg.Enabled) return;
        string rHost = string.IsNullOrWhiteSpace(cfg.ServerHost) ? ProtocolConstants.BuiltInRelayHost : cfg.ServerHost.Trim();
        int rPort = cfg.ServerPort > 0 ? cfg.ServerPort : ProtocolConstants.BuiltInRelayPort;
        string token = string.IsNullOrWhiteSpace(cfg.SecretKey) ? ProtocolConstants.BuiltInRelayToken : cfg.SecretKey.Trim();
        if (string.IsNullOrWhiteSpace(rHost) || string.IsNullOrWhiteSpace(token)) return;

        try
        {
            using var tcp = new TcpClient { NoDelay = true };
            using var connCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            connCts.CancelAfter(TimeSpan.FromSeconds(3.5));
            await tcp.ConnectAsync(rHost, rPort, connCts.Token).ConfigureAwait(false);
            var stream = tcp.GetStream();

            await PacketCodec.WriteJsonAsync(stream, PacketType.RelayList, new { token }, 0, connCts.Token).ConfigureAwait(false);
            var reply = await PacketCodec.ReadPacketAsync(stream, connCts.Token).ConfigureAwait(false);
            if (reply == null) return;

            using var doc = JsonDocument.Parse(reply.Value.Payload);
            var root = doc.RootElement;
            if (!root.TryGetProperty("ok", out var okProp) || !okProp.GetBoolean()) return;
            if (!root.TryGetProperty("hosts", out var hostsEl) || hostsEl.ValueKind != JsonValueKind.Array) return;

            var seenCloudKeys = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var h in hostsEl.EnumerateArray())
            {
                string devId = h.TryGetProperty("deviceId", out var dEl) ? (dEl.GetString() ?? "").Trim() : "";
                string name = h.TryGetProperty("hostName", out var nEl) ? (nEl.GetString() ?? "Windows PC").Trim() : "Windows PC";
                var lanEps = ReadStringArray(h, "lanEndpoints");
                var v6Eps = ReadStringArray(h, "ipv6Endpoints");
                if (IsSelfDevice(devId, lanEps.Select(StripPort))) continue;

                string pubIp = h.TryGetProperty("publicIp", out var pi) ? (pi.GetString() ?? "") : "";
                string mac = h.TryGetProperty("macAddress", out var mc) ? (mc.GetString() ?? "") : "";
                int sw = h.TryGetProperty("screenWidth", out var swEl) && swEl.TryGetInt32(out int svw) ? svw : 1920;
                int sh = h.TryGetProperty("screenHeight", out var shEl) && shEl.TryGetInt32(out int svh) ? svh : 1080;
                int monCnt = h.TryGetProperty("monitorCount", out var mEl) && mEl.TryGetInt32(out int mcv) ? Math.Max(1, mcv) : 1;
                bool reqPin = h.TryGetProperty("requiresPin", out var rp) && rp.GetBoolean();
                bool relayAvail = h.TryGetProperty("relayAvailable", out var ra) && ra.GetBoolean();
                int relayCap = h.TryGetProperty("relayCapKbps", out var rc) && rc.TryGetInt32(out int rcv) ? rcv : 1500;
                bool p2p = h.TryGetProperty("p2pCapable", out var p2) && p2.GetBoolean();

                string key = !string.IsNullOrWhiteSpace(devId) ? devId.ToUpperInvariant() : name.ToUpperInvariant();
                seenCloudKeys.Add(key);
                bool sameSubnet = IsAnyEndpointOnLocalSubnet(lanEps);

                var peer = _peers.AddOrUpdate(
                    key,
                    _ => new RemotePeerInfo
                    {
                        DeviceId = devId,
                        HostName = name,
                        LanEndpoints = lanEps,
                        Ipv6Endpoints = v6Eps,
                        PublicIp = pubIp,
                        MacAddress = mac,
                        ScreenWidth = sw,
                        ScreenHeight = sh,
                        MonitorCount = monCnt,
                        RequiresPin = reqPin,
                        IsLanVisible = sameSubnet,
                        IsCloudOnline = true,
                        P2pCapable = p2p,
                        RelayAvailable = relayAvail,
                        RelayCapKbps = relayCap,
                        LastSeenTickMs = Environment.TickCount64
                    },
                    (_, existing) =>
                    {
                        existing.HostName = name;
                        if (!string.IsNullOrWhiteSpace(devId)) existing.DeviceId = devId;
                        existing.LanEndpoints = MergeLists(existing.LanEndpoints, lanEps);
                        existing.Ipv6Endpoints = v6Eps;
                        existing.PublicIp = pubIp;
                        if (!string.IsNullOrWhiteSpace(mac)) existing.MacAddress = mac;
                        if (sw > 0) existing.ScreenWidth = sw;
                        if (sh > 0) existing.ScreenHeight = sh;
                        existing.MonitorCount = monCnt;
                        existing.RequiresPin = reqPin;
                        if (sameSubnet) existing.IsLanVisible = true;
                        existing.IsCloudOnline = true;
                        existing.P2pCapable = p2p;
                        existing.RelayAvailable = relayAvail;
                        existing.RelayCapKbps = relayCap;
                        existing.LastSeenTickMs = Environment.TickCount64;
                        return existing;
                    });

                TriggerWallpaperFetchIfNeeded(peer, ct);
            }

            foreach (var kv in _peers)
            {
                if (!seenCloudKeys.Contains(kv.Key))
                    kv.Value.IsCloudOnline = false;
            }
        }
        catch { }
    }

    private static bool IsAnyEndpointOnLocalSubnet(IEnumerable<string> lanEndpoints)
    {
        try
        {
            var localIfaces = NetworkHelper.GetActiveLanInterfaces().Where(i => !i.IsVirtual).ToList();
            foreach (var ep in lanEndpoints)
            {
                if (!TryParseEndpoint(ep, out var ip, out _)) continue;
                if (ip.AddressFamily != AddressFamily.InterNetwork) continue;
                var pb = ip.GetAddressBytes();
                foreach (var iface in localIfaces)
                {
                    var lb = iface.IpAddress.GetAddressBytes();
                    var mb = iface.SubnetMask.GetAddressBytes();
                    if (pb.Length == 4 && lb.Length == 4 && mb.Length == 4 &&
                        (pb[0] & mb[0]) == (lb[0] & mb[0]) &&
                        (pb[1] & mb[1]) == (lb[1] & mb[1]) &&
                        (pb[2] & mb[2]) == (lb[2] & mb[2]) &&
                        (pb[3] & mb[3]) == (lb[3] & mb[3]))
                    {
                        return true;
                    }
                }
            }
        }
        catch { }
        return false;
    }

    private void TriggerWallpaperFetchIfNeeded(RemotePeerInfo peer, CancellationToken ct)
    {
        if (peer.WallpaperJpeg != null && peer.WallpaperJpeg.Length > 200) return;
        if (peer.LanEndpoints.Count == 0 && peer.Ipv6Endpoints.Count == 0) return;

        long now = Environment.TickCount64;
        if (_wallpaperLastFetchMs.TryGetValue(peer.UniqueKey, out long last) && now - last < 25_000) return;
        _wallpaperLastFetchMs[peer.UniqueKey] = now;

        _ = Task.Run(async () =>
        {
            var targets = peer.LanEndpoints.Concat(peer.Ipv6Endpoints).Take(3).ToList();
            foreach (var ep in targets)
            {
                if (ct.IsCancellationRequested) return;
                if (!TryParseEndpoint(ep, out var ip, out int port)) continue;
                try
                {
                    using var tcp = new TcpClient(ip.AddressFamily) { NoDelay = true };
                    using var tCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                    tCts.CancelAfter(1200);
                    await tcp.ConnectAsync(ip, port, tCts.Token).ConfigureAwait(false);
                    var s = tcp.GetStream();
                    await PacketCodec.WritePacketAsync(s, PacketType.WallpaperQuery, ReadOnlyMemory<byte>.Empty, 0, 0, 0, tCts.Token).ConfigureAwait(false);
                    var pkt = await PacketCodec.ReadPacketAsync(s, tCts.Token).ConfigureAwait(false);
                    if (pkt != null && pkt.Value.Type == PacketType.WallpaperThumb && pkt.Value.Payload.Length > 200)
                    {
                        peer.WallpaperJpeg = pkt.Value.Payload;
                        NotifySnapshot();
                        return;
                    }
                }
                catch { }
            }
        }, ct);
    }

    private bool IsSelfDevice(string? deviceId, IEnumerable<string> ips)
    {
        string myId = (_settings.DeviceId ?? "").Replace("-", "").Replace(" ", "").Trim();
        string otherId = (deviceId ?? "").Replace("-", "").Replace(" ", "").Trim();
        if (!string.IsNullOrEmpty(myId) && !string.IsNullOrEmpty(otherId) &&
            string.Equals(myId, otherId, StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }
        var myIps = NetworkHelper.GetOrderedLanIps();
        foreach (var ip in ips)
        {
            if (myIps.Contains(ip, StringComparer.OrdinalIgnoreCase))
                return true;
        }
        return false;
    }

    private void PruneStalePeers()
    {
        long now = Environment.TickCount64;
        foreach (var kv in _peers)
        {
            if (now - kv.Value.LastSeenTickMs > 25_000)
                _peers.TryRemove(kv.Key, out _);
        }
    }

    private void NotifySnapshot()
    {
        try { PeersUpdated?.Invoke(GetSnapshot()); } catch { }
    }

    private static UdpClient? CreateReusableUdp(IPAddress bindIp, int port)
    {
        try
        {
            var udp = new UdpClient(AddressFamily.InterNetwork);
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            udp.EnableBroadcast = true;
            udp.Client.Bind(new IPEndPoint(bindIp, port));
            try
            {
                const int SIO_UDP_CONNRESET = -1744830452;
                udp.Client.IOControl((IOControlCode)SIO_UDP_CONNRESET, new byte[] { 0 }, null);
            }
            catch { }
            return udp;
        }
        catch { return null; }
    }

    private static List<string> ReadStringArray(JsonElement obj, string prop)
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

    private static List<string> MergeLists(List<string> primary, List<string> secondary)
    {
        var outList = new List<string>(primary);
        foreach (var s in secondary)
        {
            if (!outList.Contains(s, StringComparer.OrdinalIgnoreCase))
                outList.Add(s);
        }
        return outList;
    }

    private static string StripPort(string ep)
    {
        if (string.IsNullOrWhiteSpace(ep)) return "";
        if (ep.StartsWith('['))
        {
            int idx = ep.IndexOf(']');
            return idx > 1 ? ep[1..idx] : ep;
        }
        int colon = ep.LastIndexOf(':');
        return colon > 0 ? ep[..colon] : ep;
    }

    public static bool TryParseEndpoint(string raw, out IPAddress ip, out int port)
    {
        ip = IPAddress.None;
        port = ProtocolConstants.DefaultTcpPort;
        if (string.IsNullOrWhiteSpace(raw)) return false;
        string s = raw.Trim();
        if (s.StartsWith('['))
        {
            int end = s.IndexOf(']');
            if (end <= 1) return false;
            if (!IPAddress.TryParse(s[1..end], out var parsed6)) return false;
            ip = parsed6;
            if (end + 2 < s.Length && s[end + 1] == ':' && int.TryParse(s[(end + 2)..], out int p6) && p6 is > 0 and <= 65535)
                port = p6;
            return true;
        }
        int colon = s.LastIndexOf(':');
        if (colon > 0 && s.IndexOf(':') == colon)
        {
            if (IPAddress.TryParse(s[..colon], out var parsed4) && int.TryParse(s[(colon + 1)..], out int p4) && p4 is > 0 and <= 65535)
            {
                ip = parsed4;
                port = p4;
                return true;
            }
        }
        if (IPAddress.TryParse(s, out var bare))
        {
            ip = bare;
            return true;
        }
        return false;
    }

    public void Stop()
    {
        _running = false;
        try { _cts?.Cancel(); } catch { }
        foreach (var u in _listeners)
        {
            try { u.Close(); u.Dispose(); } catch { }
        }
        _listeners.Clear();
        _cts?.Dispose();
        _cts = null;
    }

    public void Dispose() => Stop();
}
