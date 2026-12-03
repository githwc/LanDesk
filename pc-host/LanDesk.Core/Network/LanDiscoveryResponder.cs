using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using LanDesk.Core.Capture;
using LanDesk.Core.Protocol;
using LanDesk.Core.SystemUtils;

namespace LanDesk.Core.Network;

/// <summary>
/// Multi-layer LAN discovery responder designed to punch through Clash/VPN TUN virtual adapters
/// and router broadcast filtering:
///   1) Explicitly binds per-NIC UDP sockets to each physical LAN IPv4 (bypassing Clash Meta 198.18.x.x default route!)
///   2) Joins UDP Multicast group 239.255.211.19:21119 on every physical LAN interface (LocalSend-style)
///   3) Sends periodic beacons to BOTH directed subnet broadcast (e.g. 192.168.31.255), 255.255.255.255, and multicast
///   4) Also builds DiscoveryHostDto for TCP 21118 DiscoveryQuery probes (works even if router drops all UDP!)
/// </summary>
public sealed class LanDiscoveryResponder : IDisposable
{
    private readonly HostSettings _settings;
    private readonly ScreenCaptureEngine _capture;
    private readonly Action<string> _log;
    private readonly List<UdpClient> _listeners = new();
    private CancellationTokenSource? _cts;

    public LanDiscoveryResponder(HostSettings settings, ScreenCaptureEngine capture, Action<string> log)
    {
        _settings = settings;
        _capture = capture;
        _log = log;
    }

    public void Start()
    {
        Stop();
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;

        var mcastAddr = IPAddress.Parse(ProtocolConstants.DiscoveryMulticastGroup);
        var physicalIfaces = NetworkHelper.GetActiveLanInterfaces().Where(i => !i.IsVirtual).ToList();

        // Main wildcard listener on UDP 21119 + join multicast on every physical NIC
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
            _ = Task.Run(() => ListenLoopAsync(mainUdp, null, ct), ct);
        }

        // Also bind a dedicated listener per physical LAN IPv4 to guarantee replies exit the exact LAN NIC
        // even when Clash/Mihomo/VPN TUN holds a metric-0 default route (0.0.0.0/0 -> 198.18.0.1).
        foreach (var iface in physicalIfaces)
        {
            var nicUdp = CreateReusableUdp(iface.IpAddress, _settings.DiscoveryPort);
            if (nicUdp != null)
            {
                _listeners.Add(nicUdp);
                var boundIp = iface.IpAddress;
                _ = Task.Run(() => ListenLoopAsync(nicUdp, boundIp, ct), ct);
            }
        }

        _ = Task.Run(() => BeaconLoopAsync(ct), ct);

        var ipSummary = physicalIfaces.Count > 0
            ? string.Join(", ", physicalIfaces.Select(i => $"{i.AdapterName}:{i.IpAddress}"))
            : "默认网卡";
        _log($"局域网多通道发现已启动 (UDP/组播 {_settings.DiscoveryPort} + TCP {_settings.TcpPort} | 绑定物理网卡: {ipSummary})");
    }

    public void TriggerImmediateBeacon()
    {
        _ = Task.Run(SendBeaconsOnAllPhysicalNicsAsync);
    }

    public DiscoveryHostDto BuildHostDto(IPAddress? preferredPeerIp = null)
    {
        var displays = _capture.GetDisplays();
        var active = _capture.GetActiveDisplay();
        return new DiscoveryHostDto
        {
            Magic = ProtocolConstants.DiscoveryHostMagic,
            DeviceId = _settings.DeviceId,
            HostName = Environment.MachineName,
            Ips = NetworkHelper.GetOrderedLanIps(preferredPeerIp),
            MacAddress = NetworkHelper.GetPrimaryPhysicalMacAddress(preferredPeerIp),
            Port = _settings.TcpPort,
            ScreenWidth = active.Width,
            ScreenHeight = active.Height,
            MonitorCount = displays.Count,
            RequiresPin = _settings.RequirePin,
            Version = "5.9.0"
        };
    }

    private UdpClient? CreateReusableUdp(IPAddress bindIp, int port)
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
        catch
        {
            return null;
        }
    }

    private async Task ListenLoopAsync(UdpClient udp, IPAddress? boundIp, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var res = await udp.ReceiveAsync(ct).ConfigureAwait(false);
                var text = Encoding.UTF8.GetString(res.Buffer);
                if (!text.Contains(ProtocolConstants.DiscoveryProbeMagic, StringComparison.Ordinal))
                    continue;

                var replyBytes = JsonSerializer.SerializeToUtf8Bytes(BuildHostDto(res.RemoteEndPoint.Address), PacketCodec.JsonOptions);

                // Reply via matching physical NIC socket so Windows does NOT route unicast reply into Clash TUN!
                if (boundIp != null)
                {
                    await udp.SendAsync(replyBytes, replyBytes.Length, res.RemoteEndPoint).ConfigureAwait(false);
                }
                else
                {
                    var matchingIface = NetworkHelper.GetActiveLanInterfaces()
                        .FirstOrDefault(i => !i.IsVirtual && NetworkHelper.IsSameSubnet(i.IpAddress, res.RemoteEndPoint.Address, i.SubnetMask));

                    if (matchingIface != null)
                    {
                        using var sender = new UdpClient(new IPEndPoint(matchingIface.IpAddress, 0));
                        await sender.SendAsync(replyBytes, replyBytes.Length, res.RemoteEndPoint).ConfigureAwait(false);
                    }
                    else
                    {
                        await udp.SendAsync(replyBytes, replyBytes.Length, res.RemoteEndPoint).ConfigureAwait(false);
                    }
                }
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch { await Task.Delay(120, ct).ConfigureAwait(false); }
        }
    }

    private async Task BeaconLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await SendBeaconsOnAllPhysicalNicsAsync().ConfigureAwait(false);
            }
            catch (OperationCanceledException) { break; }
            catch { }

            try { await Task.Delay(1800, ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }
        }
    }

    private async Task SendBeaconsOnAllPhysicalNicsAsync()
    {
        var mcastEndpoint = new IPEndPoint(IPAddress.Parse(ProtocolConstants.DiscoveryMulticastGroup), _settings.DiscoveryPort);
        var globalBcastEndpoint = new IPEndPoint(IPAddress.Broadcast, _settings.DiscoveryPort);
        var physicalIfaces = NetworkHelper.GetActiveLanInterfaces().Where(i => !i.IsVirtual).ToList();

        foreach (var iface in physicalIfaces)
        {
            try
            {
                // Explicitly bind sender socket to THIS physical NIC IP!
                // This forces Windows to emit packets directly out Ethernet/Wi-Fi, bypassing Clash/VPN TUN metric-0!
                using var nicSender = new UdpClient(new IPEndPoint(iface.IpAddress, 0));
                nicSender.EnableBroadcast = true;
                try
                {
                    nicSender.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastInterface, iface.IpAddress.GetAddressBytes());
                    nicSender.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastTimeToLive, 2);
                }
                catch { }

                var payload = JsonSerializer.SerializeToUtf8Bytes(BuildHostDto(iface.IpAddress), PacketCodec.JsonOptions);

                // 1) Subnet directed broadcast (e.g., 192.168.31.255:21119)
                try { await nicSender.SendAsync(payload, payload.Length, new IPEndPoint(iface.BroadcastAddress, _settings.DiscoveryPort)).ConfigureAwait(false); } catch { }

                // 2) Limited broadcast forced out this physical NIC (255.255.255.255:21119)
                try { await nicSender.SendAsync(payload, payload.Length, globalBcastEndpoint).ConfigureAwait(false); } catch { }

                // 3) LAN Multicast group (239.255.211.19:21119)
                try { await nicSender.SendAsync(payload, payload.Length, mcastEndpoint).ConfigureAwait(false); } catch { }
            }
            catch { }
        }
    }

    public void Stop()
    {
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
