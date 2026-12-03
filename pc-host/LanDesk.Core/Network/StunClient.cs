using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;

namespace LanDesk.Core.Network;

public sealed record StunNatProbeResult(
    IPEndPoint? PrimaryMapped,
    IPEndPoint? SecondaryMapped,
    string NatType,
    int PortDelta,
    string FastestServer = "")
{
    public bool IsSymmetric => string.Equals(NatType, "symmetric", StringComparison.OrdinalIgnoreCase);
}

/// <summary>
/// Pure-C# RFC 5389 STUN Binding client (IPv4 &amp; IPv6):
/// - Uses fast verified mainland China + global numeric STUN endpoints (plus physical-NIC binding) so
///   Clash/Mihomo TUN Fake-IP DNS hijacking (198.18.x.x) NEVER interferes with public NAT mapping discovery!
/// - Probes >=2 distinct STUN servers concurrently over the SAME bound UDP socket to classify
///   Cone NAT vs Symmetric NAT4 and measure sequential port-stride delta in ~25-60ms.
/// </summary>
public static class StunClient
{
    public static readonly string[] DefaultStunV4 =
    [
        "175.6.157.101:3478",     // stun.hitv.com (CN ~19ms)
        "106.12.251.31:3478",     // stun.chat.bilibili.com #1 (CN ~25ms)
        "180.76.162.88:3478",     // stun.chat.bilibili.com #2 (CN ~25ms, distinct IP for NAT-type check)
        "118.253.141.179:18000",  // stun.douyucdn.cn (CN ~34ms)
        "162.159.207.0:3478"      // stun.cloudflare.com (global backup)
    ];

    public static readonly string[] DefaultStunV6 =
    [
        "[2606:4700:49::]:3478",             // stun.cloudflare.com
        "[2a01:4f8:200:1053::2]:3478",       // stun.hot-chilli.net
        "[2a01:4f8:1c1e:d769::1]:443",       // stun.nextcloud.com
        "[2001:4860:4864:5:8000::1]:19302"   // stun.l.google.com
    ];

    private const uint StunMagicCookie = 0x2112A442u;

    public static IPEndPoint? ParseEndpoint(string? text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        string s = text.Trim();
        try
        {
            if (s.StartsWith('['))
            {
                int close = s.IndexOf(']');
                if (close <= 1 || close + 2 > s.Length || s[close + 1] != ':') return null;
                string ipPart = s.Substring(1, close - 1);
                if (!int.TryParse(s.Substring(close + 2), out int port) || port <= 0 || port > 65535) return null;
                if (!IPAddress.TryParse(ipPart, out var ip)) return null;
                return new IPEndPoint(ip, port);
            }
            else
            {
                int colon = s.LastIndexOf(':');
                if (colon <= 0 || colon == s.Length - 1) return null;
                string ipPart = s.Substring(0, colon);
                if (!int.TryParse(s.Substring(colon + 1), out int port) || port <= 0 || port > 65535) return null;
                if (!IPAddress.TryParse(ipPart, out var ip)) return null;
                return new IPEndPoint(ip, port);
            }
        }
        catch
        {
            return null;
        }
    }

    public static string FormatEndpoint(IPEndPoint ep)
    {
        return ep.AddressFamily == AddressFamily.InterNetworkV6
            ? $"[{ep.Address}]:{ep.Port}"
            : $"{ep.Address}:{ep.Port}";
    }

    /// <summary>
    /// Queries public STUN servers over the provided already-bound UDP socket to discover its
    /// external NAT-mapped IP:Port without closing or changing the local port.
    /// </summary>
    public static async Task<IPEndPoint?> DiscoverMappedEndpointAsync(
        Socket boundUdpSocket,
        IEnumerable<string>? stunServerEndpoints = null,
        int timeoutMs = 1100,
        CancellationToken ct = default)
    {
        var probe = await ProbeNatMappingAsync(boundUdpSocket, stunServerEndpoints, timeoutMs, ct).ConfigureAwait(false);
        return probe.PrimaryMapped;
    }

    /// <summary>
    /// Queries >=2 distinct STUN servers concurrently over the SAME bound UDP socket using unique
    /// transaction IDs per server to discover BOTH the reflexive public IP:Port AND NAT mapping behavior
    /// (Cone vs Symmetric NAT4 + sequential port delta).
    /// When <paramref name="fastKnownNatType"/> is already known ("cone" or "symmetric"), returns on the
    /// VERY FIRST STUN reply (~18-25ms, 1-RTT!) instead of waiting 180ms for a 2nd server.
    /// </summary>
    public static async Task<StunNatProbeResult> ProbeNatMappingAsync(
        Socket boundUdpSocket,
        IEnumerable<string>? stunServerEndpoints = null,
        int timeoutMs = 1100,
        CancellationToken ct = default,
        string? preferredFirstServer = null,
        string? fastKnownNatType = null,
        int fastKnownPortDelta = 0)
    {
        bool isV6 = boundUdpSocket.AddressFamily == AddressFamily.InterNetworkV6;
        var candidates = new List<IPEndPoint>();
        void TryAdd(string? raw)
        {
            var ep = ParseEndpoint(raw);
            if (ep != null && ep.AddressFamily == boundUdpSocket.AddressFamily &&
                !candidates.Any(c => c.Address.Equals(ep.Address) && c.Port == ep.Port))
            {
                candidates.Add(ep);
            }
        }
        TryAdd(preferredFirstServer);
        var list = stunServerEndpoints ?? (isV6 ? DefaultStunV6 : DefaultStunV4);
        foreach (var raw in list) TryAdd(raw);
        if (candidates.Count == 0)
        {
            foreach (var raw in (isV6 ? DefaultStunV6 : DefaultStunV4)) TryAdd(raw);
        }
        if (candidates.Count == 0)
            return new StunNatProbeResult(null, null, "unknown", 0);

        bool useFastSingleReply = !string.IsNullOrWhiteSpace(fastKnownNatType) &&
            (string.Equals(fastKnownNatType, "cone", StringComparison.OrdinalIgnoreCase) ||
             string.Equals(fastKnownNatType, "symmetric", StringComparison.OrdinalIgnoreCase));

        // Distinct 12-byte txId per STUN server so we know unambiguously which distinct server answered!
        int maxProbes = useFastSingleReply ? 3 : 5;
        var probes = new List<(IPEndPoint Server, byte[] TxId)>(candidates.Count);
        foreach (var target in candidates.Take(maxProbes))
        {
            byte[] txId = RandomNumberGenerator.GetBytes(12);
            byte[] req = BuildBindingRequest(txId);
            probes.Add((target, txId));
            try
            {
                await boundUdpSocket.SendToAsync(req, SocketFlags.None, target, ct).ConfigureAwait(false);
            }
            catch { }
        }

        byte[] recvBuf = new byte[1024];
        EndPoint anyRemote = isV6 ? new IPEndPoint(IPAddress.IPv6Any, 0) : new IPEndPoint(IPAddress.Any, 0);
        var answeredIndices = new HashSet<int>();
        var observed = new List<IPEndPoint>(2);
        string fastestServer = "";

        var overallDeadline = DateTime.UtcNow.AddMilliseconds(timeoutMs);
        DateTime? secondReplyDeadline = null;

        while (!ct.IsCancellationRequested)
        {
            var now = DateTime.UtcNow;
            var activeDeadline = secondReplyDeadline.HasValue && secondReplyDeadline.Value < overallDeadline
                ? secondReplyDeadline.Value
                : overallDeadline;
            var remaining = activeDeadline - now;
            if (remaining <= TimeSpan.Zero) break;

            using var stepCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            stepCts.CancelAfter(remaining);
            try
            {
                var res = await boundUdpSocket.ReceiveFromAsync(recvBuf, SocketFlags.None, anyRemote, stepCts.Token).ConfigureAwait(false);
                if (res.ReceivedBytes < 20) continue;

                for (int i = 0; i < probes.Count; i++)
                {
                    if (answeredIndices.Contains(i)) continue;
                    var mapped = ParseBindingResponse(recvBuf.AsSpan(0, res.ReceivedBytes), probes[i].TxId);
                    if (mapped != null)
                    {
                        answeredIndices.Add(i);
                        observed.Add(mapped);
                        if (string.IsNullOrEmpty(fastestServer))
                        {
                            fastestServer = FormatEndpoint(probes[i].Server);
                        }
                        if (observed.Count == 1)
                        {
                            secondReplyDeadline = DateTime.UtcNow.AddMilliseconds(isV6 ? 120 : 180);
                        }
                        break;
                    }
                }

                if (observed.Count >= 2 || ((isV6 || useFastSingleReply) && observed.Count >= 1) || answeredIndices.Count >= probes.Count)
                    break;
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException)
            {
                if (ct.IsCancellationRequested) break;
                continue;
            }
            catch { break; }
        }

        if (observed.Count == 0)
            return new StunNatProbeResult(null, null, "unknown", 0, fastestServer);

        if (observed.Count == 1)
        {
            string nat = isV6 ? "cone" : (useFastSingleReply ? fastKnownNatType!.ToLowerInvariant() : "unknown");
            int d = (useFastSingleReply && nat == "symmetric") ? fastKnownPortDelta : 0;
            return new StunNatProbeResult(observed[0], null, nat, d, fastestServer);
        }

        var first = observed[0];
        var second = observed[1];
        if (first.Address.Equals(second.Address) && first.Port == second.Port)
        {
            return new StunNatProbeResult(first, second, "cone", 0, fastestServer);
        }

        int delta = second.Port - first.Port;
        return new StunNatProbeResult(second, first, "symmetric", delta, fastestServer);
    }

    public static byte[] BuildBindingRequest(ReadOnlySpan<byte> transactionId12)
    {
        byte[] req = new byte[20];
        BinaryPrimitives.WriteUInt16BigEndian(req.AsSpan(0, 2), 0x0001); // Binding Request
        BinaryPrimitives.WriteUInt16BigEndian(req.AsSpan(2, 2), 0x0000); // Message Length = 0
        BinaryPrimitives.WriteUInt32BigEndian(req.AsSpan(4, 4), StunMagicCookie);
        transactionId12.Slice(0, 12).CopyTo(req.AsSpan(8, 12));
        return req;
    }

    public static IPEndPoint? ParseBindingResponse(ReadOnlySpan<byte> resp, ReadOnlySpan<byte> expectedTxId)
    {
        if (resp.Length < 20) return null;
        ushort msgType = BinaryPrimitives.ReadUInt16BigEndian(resp.Slice(0, 2));
        if (msgType != 0x0101) return null; // Binding Success Response
        if (BinaryPrimitives.ReadUInt32BigEndian(resp.Slice(4, 4)) != StunMagicCookie) return null;
        if (!resp.Slice(8, 12).SequenceEqual(expectedTxId)) return null;

        int msgLen = BinaryPrimitives.ReadUInt16BigEndian(resp.Slice(2, 2));
        int end = Math.Min(resp.Length, 20 + msgLen);
        int pos = 20;
        IPEndPoint? fallbackMapped = null;

        while (pos + 4 <= end)
        {
            ushort attrType = BinaryPrimitives.ReadUInt16BigEndian(resp.Slice(pos, 2));
            ushort attrLen = BinaryPrimitives.ReadUInt16BigEndian(resp.Slice(pos + 2, 2));
            int valStart = pos + 4;
            if (valStart + attrLen > end) break;

            if ((attrType == 0x0020 || attrType == 0x0001) && attrLen >= 8)
            {
                bool xor = attrType == 0x0020;
                byte family = resp[valStart + 1];
                int port = BinaryPrimitives.ReadUInt16BigEndian(resp.Slice(valStart + 2, 2));
                if (xor) port ^= (int)(StunMagicCookie >> 16);

                if (family == 0x01 && attrLen >= 8)
                {
                    byte[] ip = resp.Slice(valStart + 4, 4).ToArray();
                    if (xor)
                    {
                        ip[0] ^= 0x21; ip[1] ^= 0x12; ip[2] ^= 0xA4; ip[3] ^= 0x42;
                    }
                    var ep = new IPEndPoint(new IPAddress(ip), port);
                    if (xor) return ep;
                    fallbackMapped = ep;
                }
                else if (family == 0x02 && attrLen >= 20)
                {
                    byte[] ip = resp.Slice(valStart + 4, 16).ToArray();
                    if (xor)
                    {
                        ip[0] ^= 0x21; ip[1] ^= 0x12; ip[2] ^= 0xA4; ip[3] ^= 0x42;
                        for (int i = 0; i < 12; i++) ip[4 + i] ^= expectedTxId[i];
                    }
                    var ep = new IPEndPoint(new IPAddress(ip), port);
                    if (xor) return ep;
                    fallbackMapped = ep;
                }
            }

            pos = valStart + ((attrLen + 3) & ~3);
        }

        return fallbackMapped;
    }
}
