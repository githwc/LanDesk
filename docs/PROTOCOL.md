# LanDesk Binary Protocol & Architecture Specification (v5.9)

> High-performance, ultra-low-latency remote desktop protocol engineered for Windows (`DXGI + AMD AMF / NVIDIA NVENC / Intel QSV`) and Android (`MediaCodec` hardware decode + Glisse Liquid Glass UI).
>
> **Open-Source LAN-First Design**: Works out-of-the-box over pure LAN (`TCP 21118` + `UDP 21119` + Multicast `239.255.211.19`) with **zero external server dependency**. Optional self-hosted signaling / relay server fields (`0x60`–`0x68`) are left blank by default for users who wish to deploy their own WAN infrastructure.

---

## 1. Transport Layer Abstraction (`ITransport` / `RemoteTransport`)

All framed binary packets travel transparently over a bidirectional reliable byte stream:

| Transport | Usage | Default Port | Notes |
|---|---|---|---|
| **LAN Direct TCP** | Same-LAN / Wi-Fi / Ethernet | `TCP 21118` | `TCP_NODELAY = true`, coalesced header+payload writes, physical NIC binding (bypasses VPN/TUN proxies). |
| **LAN Discovery** | Auto-discovery | `UDP 21119` + Multicast `239.255.211.19` + `/24 TCP 21118` | Triple-channel discovery resilient against router broadcast isolation and TUN adapters. |
| **Direct IPv6 TCP** | Direct dual-stack WAN (when available) | `TCP 21118` | Native IPv6 listening socket (`DualMode = true`). |
| **Optional Custom Relay / P2P** | User-configured self-hosted server | Configurable (default `18443`) | Blank & disabled by default in the open-source edition; supports STUN + UDP NAT hole-punching (`UdpP2pTransport`) and optional fallback relay. |

---

## 2. LAN Auto-Discovery (UDP `21119` & TCP `0x06`)

### Client Probe Packet (UTF-8 JSON over UDP)
```json
{
  "magic": "LANDESK_DISCOVER_V1",
  "clientName": "AndroidPhone",
  "nonce": "a1b2c3d4"
}
```

### Host Beacon / Reply Packet (UTF-8 JSON over UDP or `DISCOVERY_QUERY 0x06`)
```json
{
  "magic": "LANDESK_HOST_V1",
  "deviceId": "842-915-307",
  "hostName": "LanDesk-Workstation",
  "ips": ["192.168.1.100"],
  "macAddress": "00:11:22:33:44:55",
  "port": 21118,
  "screenWidth": 3840,
  "screenHeight": 2160,
  "monitorCount": 2,
  "requiresPin": false,
  "version": "5.9.0"
}
```

---

## 3. Binary Packet Framing (Big-Endian)

Every message uses a fixed **12-byte big-endian header** followed by `PayloadLength` bytes:

| Offset | Size | Type | Field | Description |
|---|---|---|---|---|
| `0` | 4 | `uint32` | `PayloadLength` | Payload size in bytes (`0 .. 33,554,432`) |
| `4` | 1 | `uint8` | `PacketType` | Packet opcode (see table below) |
| `5` | 1 | `uint8` | `Flags` | Packet-specific bitflags |
| `6` | 2 | `uint16` | `Aux` | Auxiliary field (e.g. 16-bit video sequence counter for loss tracking) |
| `8` | 4 | `uint32` | `TimestampMs` | Sender monotonic timestamp (ms) |
| `12` | N | `bytes` | `Payload` | Binary or UTF-8 JSON payload |

---

## 4. Packet Types

| Opcode | Name | Direction | Payload Format |
|---|---|---|---|
| `0x01` | `HELLO` | Client → Host | JSON handshake (`clientName`, `preferredCodec`, `maxWidth`, `fps`, `bitrateKbps`, `audioEnabled`, `sessionType`, `hideRemoteCursor`) |
| `0x02` | `HELLO_ACK` | Host → Client | JSON (`accepted`, `authRequired`, `authNonce`, `hostName`, `deviceId`, `displays[]`, `activeDisplayId`, `codec`, `videoWidth`, `videoHeight`, `fps`, `capabilities`) |
| `0x03` | `AUTH_RESPONSE` | Client → Host | JSON `{ "proof": "<sha256(nonce:pin)>" }` |
| `0x04` | `STREAM_CONFIG` | Client → Host | Dynamic live reconfiguration (`displayId`, `maxWidth`, `fps`, `bitrateKbps`, `codec`, `audioEnabled`, `privacyScreen`, `muteHostAudio`, `hideRemoteCursor`, `matchClientWidth/Height`, `restoreDisplayMode`) |
| `0x05` | `REQUEST_KEYFRAME` | Client → Host | Empty (triggers immediate SPS/PPS/VPS + IDR frame) |
| `0x06` | `DISCOVERY_QUERY` | Client ↔ Host | TCP unicast discovery query/response (bypasses router UDP isolation) |
| `0x07` | `WALLPAPER_QUERY` | Client → Host | Requests PC desktop wallpaper thumbnail (`0x53`) without opening a full stream |
| `0x10` | `VIDEO_FRAME` | Host → Client | `[uint16 width][uint16 height][uint8 codec: 1=H264, 2=JPEG, 3=HEVC][uint8 frameFlags: bit0=IDR, bit1=CONFIG][uint16 displayId][bytes bitstream]` |
| `0x11` | `AUDIO_FRAME` | Host → Client | `[uint32 sampleRate][uint8 channels][uint8 bitsPerSample][uint16 reserved][bytes pcm16le]` (48 kHz stereo WASAPI loopback) |
| `0x20` | `INPUT_MOUSE` | Client → Host | 16B binary: `[uint8 action][uint8 button][int16 wheelDelta][float32 normX][float32 normY][int16 relDx][int16 relDy]` |
| `0x21` | `INPUT_KEY` | Client → Host | 8B binary: `[uint8 action: 1=Down,2=Up,3=Tap][uint8 modifiers][uint16 vkCode][uint16 scanCode][uint16 reserved]` |
| `0x22` | `INPUT_TEXT` | Client → Host | UTF-8 text injected directly via Win32 `SendInput` (`KEYEVENTF_UNICODE`) |
| `0x23` | `INPUT_SHORTCUT` | Client → Host | UTF-8 JSON `{ "name": "WIN" \| "ALT_TAB" \| "CTRL_C" \| "LOCK_PC" \| ... }` |
| `0x24` | `INPUT_GAMEPAD` | Client → Host | 16B binary Xbox 360 state (`buttons uint16`, `lt/rt uint8`, `lx/ly/rx/ry int16`) injected via ViGEmBus |
| `0x30` | `CLIPBOARD_SYNC` | Bidirectional | UTF-8 clipboard text |
| `0x40` | `PING` | Client → Host | 8–12B epoch ms + last measured RTT |
| `0x41` | `PONG` | Host → Client | Echoes client timestamp for real-time RTT telemetry |
| `0x50` | `DISPLAY_LIST` | Host → Client | JSON display geometry & active display ID |
| `0x51` | `HOST_NOTICE` | Host → Client | UTF-8 status notice banner (e.g. Privacy Screen / Audio Mute status) |
| `0x52` | `CURSOR_SHAPE` | Host → Client | `[uint16 w][uint16 h][uint16 hotX][uint16 hotY][uint8 visible][uint8 fmt=1(PNG)][bytes png]` |
| `0x53` | `WALLPAPER_THUMB` | Host → Client | JPEG desktop wallpaper preview (1600×900) |
| `0x60`–`0x68` | `RELAY_*` | Optional | Self-hosted WAN rendezvous & UDP P2P hole-punching signaling (disabled when server host/token are blank) |
| `0x70`–`0x76` | `FILE_*` | Bidirectional | Resumable chunked file browser & transfer (`FILE_LIST_REQ/RESP`, `FILE_OFFER/ACCEPT`, `FILE_CHUNK`, `FILE_COMPLETE`, `FILE_CONTROL`) |
| `0xFF` | `DISCONNECT` | Bidirectional | Optional UTF-8 disconnect reason |

---

## 5. Mouse Action Codes (`INPUT_MOUSE`, 16 bytes)

| Code | Action | Description |
|---|---|---|
| `1` | `MOVE_ABSOLUTE` | Move to normalized `[0.0, 1.0]` coordinates on active display |
| `2` | `MOVE_RELATIVE` | Relative delta `(relDx, relDy)` for trackpad / virtual mouse mode |
| `3` | `BUTTON_DOWN` | Press `1=Left`, `2=Right`, `3=Middle` |
| `4` | `BUTTON_UP` | Release button |
| `5` | `WHEEL_VERTICAL` | Vertical scroll (`120` = 1 notch) |
| `6` | `WHEEL_HORIZONTAL` | Horizontal scroll |
| `7` | `CLICK_ABSOLUTE` | Move to `(normX, normY)` and click |
| `8` | `CLICK_CURRENT` | Click at current cursor location |
| `9` | `DOUBLE_CLICK_CURRENT` | Double-click at current cursor location |
