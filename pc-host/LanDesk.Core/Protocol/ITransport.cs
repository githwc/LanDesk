using System.IO;
using System.Net;
using System.Net.Sockets;

namespace LanDesk.Core.Protocol;

/// <summary>
/// Transport abstraction so the exact same remote-desktop session engine runs over
/// Phase 1 (LAN Direct TCP) and Phase 2 (Self-Hosted Public Relay Server).
/// </summary>
public interface IRemoteTransport : IAsyncDisposable
{
    string TransportName { get; }
    string RemoteEndpointDescription { get; }
    Stream Stream { get; }
    bool IsConnected { get; }
}

/// <summary>
/// Phase 1 transport: Direct low-latency LAN TCP connection with TCP_NODELAY enabled.
/// </summary>
public sealed class LanTcpTransport : IRemoteTransport
{
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;

    public LanTcpTransport(TcpClient client, string transportName = "LAN-TCP", string? endpointOverride = null)
    {
        _client = client;
        _client.NoDelay = true;
        // Anti-Bufferbloat Lean TCP Buffers:
        // Previous 2 MB SO_SNDBUF allowed 500 Mbps bursts to queue 2 MB of stale frames during momentary Wi-Fi dips
        // (2 MB / 28 Mbps = 574 ms standing RTT!). A lean 192 KB send buffer still saturates 300+ Mbps on 4ms LAN
        // (BDP = 150 KB) while physically capping worst-case standing queue and surfacing backpressure instantaneously!
        bool isCloud = transportName.Contains("Cloud", StringComparison.OrdinalIgnoreCase) ||
                       transportName.Contains("Relay", StringComparison.OrdinalIgnoreCase);
        bool isWanDirect = transportName.Contains("IPv6", StringComparison.OrdinalIgnoreCase) ||
                           transportName.Contains("WAN", StringComparison.OrdinalIgnoreCase);
        // 4K@120fps Burst-Safe Anti-Bufferbloat TCP Buffers:
        // A single 4K HEVC IDR keyframe is 250-500 KB. Previous 192 KB SO_SNDBUF forced Socket.Send to block on every
        // 4K IDR waiting for Wi-Fi ACKs (triggering false 40ms congestion pauses and dropping 4K from 120 -> 80 FPS!).
        // 768 KB on LAN (1 MB on 5G WAN Direct IPv6) fits 4K IDRs in 0.1ms while still bounding worst-case queue (<40ms)
        // well below the old 2 MB / 574ms standing bufferbloat!
        _client.SendBufferSize = isCloud ? 192 * 1024 : (isWanDirect ? 1024 * 1024 : 768 * 1024);
        _client.ReceiveBufferSize = isCloud ? 192 * 1024 : (isWanDirect ? 1024 * 1024 : 512 * 1024);
        // Mark DSCP EF (0xB8) ONLY on native IPv4 sockets (calling IPv4 IP_TOS on an IPv6 socket triggers WSAEINVAL in .NET!)
        if (client.Client.AddressFamily == AddressFamily.InterNetwork)
        {
            try { client.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.TypeOfService, 0xB8); } catch { }
        }
        // Enable aggressive OS TCP KeepAlive so silently dropped Wi-Fi/NAT sockets are detected within ~19s
        // instead of hanging for Windows' default 2-hour zombie TCP timeout!
        EnableTcpKeepAlive(client.Client, keepAliveSec: 10, intervalSec: 3, retryCount: 3);
        _stream = _client.GetStream();
        TransportName = transportName;
        RemoteEndpointDescription = endpointOverride ?? client.Client.RemoteEndPoint?.ToString() ?? "unknown";
    }

    public static void EnableTcpKeepAlive(Socket socket, int keepAliveSec = 10, int intervalSec = 3, int retryCount = 3)
    {
        try
        {
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveTime, keepAliveSec);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveInterval, intervalSec);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveRetryCount, retryCount);
        }
        catch { }
    }

    public string TransportName { get; }
    public string RemoteEndpointDescription { get; }
    public Stream Stream => _stream;
    public bool IsConnected => _client.Connected;

    public ValueTask DisposeAsync()
    {
        try { _stream.Dispose(); } catch { }
        try { _client.Close(); } catch { }
        return ValueTask.CompletedTask;
    }
}

/// <summary>
/// Phase 2 placeholder: Self-Hosted Public Server Relay transport.
/// When Phase 2 is implemented, this dials the Self-Hosted relay server, registers DeviceId,
/// and exposes the bridged Stream to the exact same RemoteSession pipeline.
/// </summary>
public sealed class CloudRelayTransport : IRemoteTransport
{
    private readonly RelayConfigDto _config;

    public CloudRelayTransport(RelayConfigDto config)
    {
        _config = config;
    }

    public string TransportName => "Self-Hosted-Relay";
    public string RemoteEndpointDescription => $"{_config.ServerHost}:{_config.ServerPort}";
    public Stream Stream => throw new NotSupportedException("Self-Hosted Relay transport will be activated in Phase 2.");
    public bool IsConnected => false;

    public ValueTask DisposeAsync() => ValueTask.CompletedTask;
}
