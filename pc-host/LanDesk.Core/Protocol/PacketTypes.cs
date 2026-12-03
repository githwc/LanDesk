using System.Buffers;
using System.Buffers.Binary;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace LanDesk.Core.Protocol;

public static class ProtocolConstants
{
    public const int ProtocolVersion = 1;
    public const int DefaultTcpPort = 21118;
    public const int DefaultDiscoveryPort = 21119;
    public const int DefaultRelayPort = 18443;

    // Built-in silent background online presence & direct-first relay service
    public const string BuiltInRelayHost = "";
    public const int BuiltInRelayPort = 18443;
    public const string BuiltInRelayToken = "";

    public const int HeaderSize = 12;
    public const int MaxPayloadSize = 32 * 1024 * 1024; // 32 MB cap for 4K 500Mbps IDR frames

    public const string DiscoveryProbeMagic = "LANDESK_DISCOVER_V1";
    public const string DiscoveryHostMagic = "LANDESK_HOST_V1";
    public const string DiscoveryMulticastGroup = "239.255.211.19";

    public const byte VideoCodecH264 = 1;
    public const byte VideoCodecJpeg = 2;
    public const byte VideoCodecHevc = 3;

    public const byte VideoFlagKeyframe = 0x01;
    public const byte VideoFlagConfig = 0x02;
}

public enum PacketType : byte
{
    Hello = 0x01,
    HelloAck = 0x02,
    AuthResponse = 0x03,
    StreamConfig = 0x04,
    RequestKeyframe = 0x05,
    DiscoveryQuery = 0x06,
    WallpaperQuery = 0x07,

    VideoFrame = 0x10,
    AudioFrame = 0x11,

    InputMouse = 0x20,
    InputKey = 0x21,
    InputText = 0x22,
    InputShortcut = 0x23,
    InputGamepad = 0x24,

    ClipboardSync = 0x30,

    Ping = 0x40,
    Pong = 0x41,

    DisplayList = 0x50,
    HostNotice = 0x51,
    CursorShape = 0x52,
    WallpaperThumb = 0x53,

    // Rendezvous, P2P NAT Hole-Punching & Rate-Limited Relay Protocol
    RelayRegister = 0x60,
    RelayDial = 0x61,
    RelayAck = 0x62,
    RelayList = 0x63,
    RelayIncoming = 0x64,
    RelayBind = 0x65,
    RelayP2pInit = 0x66,
    RelayP2pOffer = 0x67,
    RelayP2pAnswer = 0x68,

    // Bidirectional Resumable File Transfer Protocol
    FileListReq = 0x70,
    FileListResp = 0x71,
    FileOffer = 0x72,
    FileAccept = 0x73,
    FileChunk = 0x74,
    FileComplete = 0x75,
    FileControl = 0x76,

    Disconnect = 0xFF
}

public enum MouseAction : byte
{
    MoveAbsolute = 1,
    MoveRelative = 2,
    ButtonDown = 3,
    ButtonUp = 4,
    WheelVertical = 5,
    WheelHorizontal = 6,
    ClickAbsolute = 7,
    ClickCurrent = 8,
    DoubleClickCurrent = 9
}

public enum MouseButtonCode : byte
{
    None = 0,
    Left = 1,
    Right = 2,
    Middle = 3
}

public enum KeyAction : byte
{
    Down = 1,
    Up = 2,
    Tap = 3
}

public readonly struct PacketFrame
{
    public PacketType Type { get; init; }
    public byte Flags { get; init; }
    public ushort Aux { get; init; }
    public uint TimestampMs { get; init; }
    public byte[] Payload { get; init; }
}

public static class PacketCodec
{
    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull
    };

    public static async Task WritePacketAsync(
        Stream stream,
        PacketType type,
        ReadOnlyMemory<byte> payload,
        byte flags = 0,
        ushort aux = 0,
        uint timestampMs = 0,
        CancellationToken ct = default)
    {
        if (payload.Length > ProtocolConstants.MaxPayloadSize)
            throw new InvalidOperationException($"Payload too large: {payload.Length}");

        int totalLen = ProtocolConstants.HeaderSize + payload.Length;
        byte[] pooled = ArrayPool<byte>.Shared.Rent(totalLen);
        try
        {
            BinaryPrimitives.WriteUInt32BigEndian(pooled.AsSpan(0, 4), (uint)payload.Length);
            pooled[4] = (byte)type;
            pooled[5] = flags;
            BinaryPrimitives.WriteUInt16BigEndian(pooled.AsSpan(6, 2), aux);
            BinaryPrimitives.WriteUInt32BigEndian(pooled.AsSpan(8, 4), timestampMs);
            if (payload.Length > 0)
            {
                payload.Span.CopyTo(pooled.AsSpan(ProtocolConstants.HeaderSize));
            }
            // Single coalesced syscall write (eliminates dual TCP_NODELAY segments & halves kernel overhead at 120+ fps!)
            await stream.WriteAsync(pooled.AsMemory(0, totalLen), ct).ConfigureAwait(false);
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(pooled);
        }
    }

    public static Task WriteJsonAsync<T>(
        Stream stream,
        PacketType type,
        T value,
        uint timestampMs = 0,
        CancellationToken ct = default)
    {
        var bytes = JsonSerializer.SerializeToUtf8Bytes(value, JsonOptions);
        return WritePacketAsync(stream, type, bytes, 0, 0, timestampMs, ct);
    }

    public static async Task<PacketFrame?> ReadPacketAsync(Stream stream, CancellationToken ct = default)
    {
        var header = new byte[ProtocolConstants.HeaderSize];
        if (!await ReadExactAsync(stream, header, ct).ConfigureAwait(false))
            return null;

        uint payloadLength = BinaryPrimitives.ReadUInt32BigEndian(header.AsSpan(0, 4));
        if (payloadLength > ProtocolConstants.MaxPayloadSize)
            throw new InvalidDataException($"Invalid packet length: {payloadLength}");

        var payload = payloadLength > 0 ? new byte[payloadLength] : Array.Empty<byte>();
        if (payloadLength > 0)
        {
            if (!await ReadExactAsync(stream, payload, ct).ConfigureAwait(false))
                return null;
        }

        return new PacketFrame
        {
            Type = (PacketType)header[4],
            Flags = header[5],
            Aux = BinaryPrimitives.ReadUInt16BigEndian(header.AsSpan(6, 2)),
            TimestampMs = BinaryPrimitives.ReadUInt32BigEndian(header.AsSpan(8, 4)),
            Payload = payload
        };
    }

    public static T? DeserializeJson<T>(byte[] payload)
    {
        if (payload.Length == 0) return default;
        return JsonSerializer.Deserialize<T>(payload, JsonOptions);
    }

    public static byte[] BuildVideoFramePayload(
        ushort width,
        ushort height,
        byte codec,
        byte frameFlags,
        ushort displayId,
        ReadOnlySpan<byte> frameData)
    {
        var buf = new byte[8 + frameData.Length];
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(0, 2), width);
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(2, 2), height);
        buf[4] = codec;
        buf[5] = frameFlags;
        BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(6, 2), displayId);
        frameData.CopyTo(buf.AsSpan(8));
        return buf;
    }

    public static byte[] BuildAudioFramePayload(
        uint sampleRate,
        byte channels,
        byte bitsPerSample,
        ReadOnlySpan<byte> pcmData)
    {
        var buf = new byte[8 + pcmData.Length];
        BinaryPrimitives.WriteUInt32BigEndian(buf.AsSpan(0, 4), sampleRate);
        buf[4] = channels;
        buf[5] = bitsPerSample;
        buf[6] = 0;
        buf[7] = 0;
        pcmData.CopyTo(buf.AsSpan(8));
        return buf;
    }

    private static async Task<bool> ReadExactAsync(Stream stream, byte[] buffer, CancellationToken ct)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), ct).ConfigureAwait(false);
            if (read == 0) return false;
            offset += read;
        }
        return true;
    }
}

// --- JSON DTOs ---

public sealed class DiscoveryProbeDto
{
    public string Magic { get; set; } = ProtocolConstants.DiscoveryProbeMagic;
    public string ClientName { get; set; } = string.Empty;
    public string Nonce { get; set; } = string.Empty;
}

public sealed class DiscoveryHostDto
{
    public string Magic { get; set; } = ProtocolConstants.DiscoveryHostMagic;
    public string DeviceId { get; set; } = string.Empty;
    public string HostName { get; set; } = string.Empty;
    public List<string> Ips { get; set; } = new();
    public string? MacAddress { get; set; }
    public int Port { get; set; } = ProtocolConstants.DefaultTcpPort;
    public int ScreenWidth { get; set; }
    public int ScreenHeight { get; set; }
    public int MonitorCount { get; set; } = 1;
    public bool RequiresPin { get; set; } = false;
    public string Version { get; set; } = "6.3.0";
}

public sealed class DisplayInfoDto
{
    public int Id { get; set; }
    public string Name { get; set; } = string.Empty;
    public int Left { get; set; }
    public int Top { get; set; }
    public int Width { get; set; }
    public int Height { get; set; }
    public bool IsPrimary { get; set; }
}

public sealed class HelloDto
{
    public int ProtocolVersion { get; set; } = ProtocolConstants.ProtocolVersion;
    public string ClientName { get; set; } = "Android";
    public string PreferredCodec { get; set; } = "h264"; // "h264" or "jpeg"
    public int MaxWidth { get; set; } = 1920;
    public int Fps { get; set; } = 60;
    public int BitrateKbps { get; set; } = 8000;
    public int JpegQuality { get; set; } = 72;
    public bool AudioEnabled { get; set; } = true;
    public string? DirectPin { get; set; }
    public string TransportMode { get; set; } = "lan"; // "lan" or "relay"
    public string SessionType { get; set; } = "personal"; // "personal" or "assist"
    public string? AssistCode { get; set; }
    public string? TargetDeviceId { get; set; }
    public bool HideRemoteCursor { get; set; }
    public string? StreamPriority { get; set; } // "quality" (default) | "fps"
    public int? FpsPriorityFloor { get; set; } // target minimum FPS when StreamPriority == "fps" (e.g. 60)
    public string? AutoUnlockPassword { get; set; } // optional Windows login PIN/password for personal sessions
    public bool? SaveAutoUnlockOnHost { get; set; } // when true, securely persists credential via DPAPI on PC host
}

public sealed class HostCapabilitiesDto
{
    public string GpuName { get; set; } = string.Empty;
    public int MaxMonitorWidth { get; set; } = 1920;
    public int MaxMonitorHeight { get; set; } = 1080;
    public int MaxRefreshHz { get; set; } = 60;
    public List<int> SupportedFpsTiers { get; set; } = new() { 30, 60 };
    public bool Supports4K { get; set; }
    public bool SupportsHdr { get; set; }
    public bool Supports444 { get; set; } = true;
    public bool HasVirtualDisplayDriver { get; set; }
    public List<string> VirtualDisplayDrivers { get; set; } = new();
    public bool IsHeadlessHost { get; set; }
    public bool HasVirtualGamepadDriver { get; set; }
    public bool SupportsPrivacyScreen { get; set; } = true;
    public bool SupportsHostMute { get; set; } = true;
    public bool HasVirtualAudioDevice { get; set; }
    public string? MacAddress { get; set; }
}

public sealed class HelloAckDto
{
    public bool Accepted { get; set; }
    public bool AuthRequired { get; set; }
    public bool WaitingApproval { get; set; }
    public string? ApprovalMessage { get; set; }
    public string? AuthNonce { get; set; }
    public string? ErrorCode { get; set; }
    public string? ErrorMessage { get; set; }
    public string HostName { get; set; } = string.Empty;
    public string DeviceId { get; set; } = string.Empty;
    public List<DisplayInfoDto> Displays { get; set; } = new();
    public int ActiveDisplayId { get; set; }
    public string Codec { get; set; } = "h264";
    public int VideoWidth { get; set; }
    public int VideoHeight { get; set; }
    public int Fps { get; set; }
    public bool AudioEnabled { get; set; }
    public bool IsElevated { get; set; }
    public bool ViewOnlyGranted { get; set; }
    public bool ClipboardGranted { get; set; } = true;
    public HostCapabilitiesDto? Capabilities { get; set; }
    // v6.3.0 Host diagnostics telemetry (100% additive & backward-compatible)
    public string? HostVersion { get; set; }
    public string? EncoderName { get; set; }
    public string? CaptureBackend { get; set; }
    public List<string>? HardwareGpus { get; set; }
    public List<string>? BackgroundVideoEncoders { get; set; }
}

public sealed class AuthResponseDto
{
    public string Proof { get; set; } = string.Empty;
}

public sealed class StreamConfigDto
{
    public int? DisplayId { get; set; }
    public int? MaxWidth { get; set; }
    public int? Fps { get; set; }
    public int? BitrateKbps { get; set; }
    public string? Codec { get; set; }
    public int? JpegQuality { get; set; }
    public bool? AudioEnabled { get; set; }
    public bool? ClipboardEnabled { get; set; }
    public string? ColorMode { get; set; } // "420" or "444"
    public bool? HdrEnabled { get; set; }
    public bool? TabletExtendedMode { get; set; }
    public bool? HideRemoteCursor { get; set; }
    public bool? PrivacyScreen { get; set; }
    public bool? MuteHostAudio { get; set; }
    public int? MatchClientWidth { get; set; }
    public int? MatchClientHeight { get; set; }
    public bool? RestoreDisplayMode { get; set; }
    public string? StreamPriority { get; set; } // "quality" | "fps"
    public int? FpsPriorityFloor { get; set; }
    public string? AutoUnlockPassword { get; set; }
    public bool? AutoUnlockNow { get; set; }
    public bool? SaveAutoUnlockOnHost { get; set; }
}

public sealed class ShortcutDto
{
    public string Name { get; set; } = string.Empty;
}

public sealed class RelayConfigDto
{
    public bool Enabled { get; set; } = false;
    public string ServerHost { get; set; } = ProtocolConstants.BuiltInRelayHost;
    public int ServerPort { get; set; } = ProtocolConstants.BuiltInRelayPort;
    public string SecretKey { get; set; } = ProtocolConstants.BuiltInRelayToken;
    public bool AllowRelayData { get; set; } = false; // Optional self-hosted relay (disabled by default in open-source LAN mode)
}
