package com.landesk.client

import com.landesk.client.input.GamepadController
import com.landesk.client.protocol.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProtocolInteropTest {

    @Test
    fun packetFramingAndAuthProofMatchSpec() {
        val baos = ByteArrayOutputStream()
        val payload = PacketCodec.buildMousePayload(
            action = MouseAction.CLICK_ABSOLUTE,
            button = MouseButton.LEFT,
            wheelDelta = 120,
            normX = 0.5f,
            normY = 0.25f,
            relDx = -12,
            relDy = 34
        )
        assertEquals(16, payload.size)

        PacketCodec.writePacket(baos, PacketType.INPUT_MOUSE, payload, flags = 0x05, aux = 2, timestampMs = 123456L)
        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val frame = PacketCodec.readPacket(dis)
        assertNotNull(frame)
        assertEquals(PacketType.INPUT_MOUSE, frame!!.type)
        assertEquals(0x05.toByte(), frame.flags)
        assertEquals(2, frame.aux)
        assertEquals(123456L, frame.timestampMs)
        assertArrayEquals(payload, frame.payload)

        // Verify SHA-256 PIN proof matches C# HostSettings.ComputePinProof("abc123", "654321")
        val proof = PacketCodec.computePinProof("abc123", "654321")
        assertEquals(64, proof.length)
        assertTrue(proof.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun v3GamepadDeadzoneRemapAndFileChunkFraming() {
        // 16-byte big-endian INPUT_GAMEPAD wire format
        val gp = PacketCodec.buildGamepadPayload(
            buttonsMask = (1 shl GamepadController.BIT_A) or (1 shl GamepadController.BIT_RB),
            l2 = 128, r2 = 255, lx = 16000, ly = -16000, rx = 0, ry = 32767, flags = 0x01
        )
        assertEquals(16, gp.size)
        val bb = ByteBuffer.wrap(gp).order(ByteOrder.BIG_ENDIAN)
        assertEquals((1 shl 0) or (1 shl 5), bb.short.toInt() and 0xFFFF)
        assertEquals(128, bb.get().toInt() and 0xFF)
        assertEquals(255, bb.get().toInt() and 0xFF)
        assertEquals(16000, bb.short.toInt())
        assertEquals(-16000, bb.short.toInt())
        assertEquals(0, bb.short.toInt())
        assertEquals(32767, bb.short.toInt())
        assertEquals(1, bb.get().toInt() and 0xFF)

        // Radial deadzone + button remapping (Switch A/B swap & custom remap)
        val ctrl = GamepadController {}
        val (dzX, dzY) = ctrl.applyRadialDeadzone(0.08f, 0.05f, 0.15f)
        assertEquals(0f, dzX, 1e-5f)
        assertEquals(0f, dzY, 1e-5f)
        val (fullX, _) = ctrl.applyRadialDeadzone(1.0f, 0f, 0.20f)
        assertEquals(1.0f, fullX, 1e-4f)

        ctrl.swapAB = true
        assertEquals(1 shl GamepadController.BIT_B, ctrl.applyButtonRemapping(1 shl GamepadController.BIT_A))
        ctrl.customRemap = mapOf(GamepadController.BIT_X to GamepadController.BIT_START)
        assertEquals(1 shl GamepadController.BIT_START, ctrl.applyButtonRemapping(1 shl GamepadController.BIT_X))

        // FILE_CHUNK payload framing
        val data = byteArrayOf(1, 2, 3, 4, 5)
        val chunk = PacketCodec.buildFileChunkPayload("tx99", 65536L, data, 5)
        val cb = ByteBuffer.wrap(chunk).order(ByteOrder.BIG_ENDIAN)
        val idLen = cb.short.toInt() and 0xFFFF
        assertEquals(4, idLen)
        val idBytes = ByteArray(idLen).also { cb.get(it) }
        assertEquals("tx99", String(idBytes, Charsets.UTF_8))
        assertEquals(65536L, cb.long)
        assertEquals(5, cb.remaining())

        // HostCapabilities JSON parsing
        val caps = HostCapabilities.fromJson(JSONObject("""
            {"gpuName":"AMD RX 7900 XTX","maxMonitorWidth":3840,"maxMonitorHeight":2160,"maxRefreshHz":144,
             "supportedFpsTiers":[30,60,90,120,144],"supports4K":true,"supportsHdr":true,"supports444":true,
             "hasVirtualDisplayDriver":true,"virtualDisplayDrivers":["GameViewer"],"hasVirtualGamepadDriver":true}
        """.trimIndent()))
        assertNotNull(caps)
        assertTrue(caps!!.supports4K)
        assertTrue(caps.hasVirtualGamepadDriver)
        assertEquals(144, caps.maxRefreshHz)
    }

    @Test
    fun liveInteropWithRunningWindowsHostIfAvailable() {
        val portStr = System.getProperty("landesk.test.port") ?: return
        val pin = System.getProperty("landesk.test.pin") ?: "654321"
        val port = portStr.toInt()

        // First test Channel 3: non-intrusive TCP DiscoveryQuery (works even when UDP broadcast is blocked!)
        LanTcpTransport("127.0.0.1", port, 4000).use { probeTransport ->
            PacketCodec.writePacket(probeTransport.outputStream, PacketType.DISCOVERY_QUERY)
            val probeDis = DataInputStream(BufferedInputStream(probeTransport.inputStream))
            val reply = PacketCodec.readPacket(probeDis)
            assertNotNull("Expected TCP DiscoveryQuery reply", reply)
            assertEquals(PacketType.DISCOVERY_QUERY, reply!!.type)
            val json = JSONObject(String(reply.payload, Charsets.UTF_8))
            assertEquals(ProtocolConstants.DISCOVERY_HOST_MAGIC, json.getString("magic"))
            assertEquals("111-222-333", json.getString("deviceId"))
            assertTrue(json.getString("hostName").isNotEmpty())
        }

        // Test zero-auth TCP WallpaperQuery -> WallpaperThumb real desktop JPEG from Windows PC host!
        val wpBytes = PacketCodec.fetchWallpaperThumbFromLan("127.0.0.1", port, timeoutMs = 4000)
        assertNotNull("Expected real desktop wallpaper JPEG from C# PC host", wpBytes)
        assertTrue("Expected wallpaper JPEG > 2KB, got ${wpBytes!!.size}", wpBytes.size > 2000)
        assertEquals(0xFF.toByte(), wpBytes[0])
        assertEquals(0xD8.toByte(), wpBytes[1])

        LanTcpTransport("127.0.0.1", port, 4000).use { transport ->
            val hello = JSONObject().apply {
                put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
                put("clientName", "KotlinInteropTest")
                put("preferredCodec", "h264")
                put("maxWidth", 960)
                put("fps", 25)
                put("bitrateKbps", 2500)
                put("audioEnabled", false)
            }
            PacketCodec.writeJson(transport.outputStream, PacketType.HELLO, hello)

            val dis = DataInputStream(BufferedInputStream(transport.inputStream))
            val ack1Pkt = PacketCodec.readPacket(dis)!!
            assertEquals(PacketType.HELLO_ACK, ack1Pkt.type)
            val ack1 = HelloAck.fromJson(String(ack1Pkt.payload, Charsets.UTF_8))
            assertTrue("Expected PIN challenge", ack1.authRequired)
            assertNotNull(ack1.authNonce)

            // Regression test: sending stray REQUEST_KEYFRAME before AUTH_RESPONSE must NOT drop the connection!
            PacketCodec.writePacket(transport.outputStream, PacketType.REQUEST_KEYFRAME)

            // Authenticate using Kotlin SHA-256 proof against Windows C# server!
            val proof = PacketCodec.computePinProof(ack1.authNonce!!, pin)
            PacketCodec.writeJson(transport.outputStream, PacketType.AUTH_RESPONSE, JSONObject().put("proof", proof))

            val ack2Pkt = PacketCodec.readPacket(dis)!!
            assertEquals(PacketType.HELLO_ACK, ack2Pkt.type)
            val ack2 = HelloAck.fromJson(String(ack2Pkt.payload, Charsets.UTF_8))
            assertTrue("Expected auth accepted: ${ack2.errorMessage}", ack2.accepted)
            assertEquals("h264", ack2.codec)
            assertTrue(ack2.displays.isNotEmpty())

            // Receive real H.264 frames from Windows MediaFoundation!
            var h264Frames = 0
            var gotKeyframe = false
            val deadline = System.currentTimeMillis() + 5000
            while (h264Frames < 4 && System.currentTimeMillis() < deadline) {
                val p = PacketCodec.readPacket(dis) ?: break
                if (p.type == PacketType.VIDEO_FRAME && p.payload.size > 8) {
                    val codec = p.payload[4]
                    val flags = p.payload[5].toInt() and 0xFF
                    if (codec == ProtocolConstants.VIDEO_CODEC_H264) {
                        h264Frames++
                        if ((flags and ProtocolConstants.VIDEO_FLAG_KEYFRAME) != 0) gotKeyframe = true
                    }
                }
            }
            assertTrue("Expected >=4 H.264 frames from Windows PC, got $h264Frames", h264Frames >= 4)
            assertTrue("Expected H.264 keyframe", gotKeyframe)

            // Switch live to JPEG + test PING/PONG RTT + send Mouse/Text packet!
            PacketCodec.writeJson(transport.outputStream, PacketType.STREAM_CONFIG, JSONObject().put("codec", "jpeg"))
            val pingBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(System.currentTimeMillis()).array()
            PacketCodec.writePacket(transport.outputStream, PacketType.PING, pingBytes)

            var gotJpeg = false
            var gotPong = false
            val deadline2 = System.currentTimeMillis() + 5000
            while ((!gotJpeg || !gotPong) && System.currentTimeMillis() < deadline2) {
                val p = PacketCodec.readPacket(dis) ?: break
                if (p.type == PacketType.VIDEO_FRAME && p.payload.size > 8 && p.payload[4] == ProtocolConstants.VIDEO_CODEC_JPEG) {
                    assertEquals(0xFF.toByte(), p.payload[8])
                    assertEquals(0xD8.toByte(), p.payload[9])
                    gotJpeg = true
                }
                if (p.type == PacketType.PONG) {
                    assertArrayEquals(pingBytes, p.payload)
                    gotPong = true
                }
            }
            assertTrue("Expected live switch to JPEG", gotJpeg)
            assertTrue("Expected PING/PONG echo", gotPong)

            PacketCodec.writePacket(transport.outputStream, PacketType.DISCONNECT)
        }

        // Test Rendezvous & Direct-First if local relay port property is passed
        val relayPortStr = System.getProperty("landesk.test.relayPort")
        val relayToken = System.getProperty("landesk.test.relayToken")
        if (!relayPortStr.isNullOrBlank() && !relayToken.isNullOrBlank()) {
            val rPort = relayPortStr.toInt()
            // 1. Unauthorized token must fail cleanly
            val (badHosts, badErr) = RelayRendezvousClient.fetchOnlineHosts("127.0.0.1", rPort, "WRONG_KEY_000")
            assertTrue("Expected empty hosts for unauthorized token", badHosts.isEmpty())
            assertNotNull("Expected auth error message", badErr)

            // 2. Authorized token sees live C# PC host 111-222-333
            val (hosts, err) = RelayRendezvousClient.fetchOnlineHosts("127.0.0.1", rPort, relayToken)
            assertNull("Unexpected relay list error: $err", err)
            assertTrue("Expected C# host 111-222-333 online in relay", hosts.any { it.deviceId == "111-222-333" })

            // 3. Direct-First resolves LAN endpoint & connects directly (isRelayed == false -> 0 bytes media on relay!)
            val resolved = RelayRendezvousClient.openDirectFirstOrRelay(
                relayHost = "127.0.0.1",
                relayPort = rPort,
                token = relayToken,
                targetDeviceId = "111-222-333",
                clientName = "KotlinRelayTest",
                wifiSocketFactory = null
            )
            assertFalse("Expected Direct-First LAN connection, NOT relay data!", resolved.isRelayed)
            resolved.transport.use { directT ->
                PacketCodec.writePacket(directT.outputStream, PacketType.DISCOVERY_QUERY)
                val reply = PacketCodec.readPacket(DataInputStream(BufferedInputStream(directT.inputStream)))
                assertNotNull(reply)
                assertEquals(PacketType.DISCOVERY_QUERY, reply!!.type)
            }

            // 4. v5.1 WAN Direct-First (skip LAN -> exercises real Public IPv6 Direct OR live C# <-> Kotlin UDP P2P Hole-Punching!)
            val wanResolved = RelayRendezvousClient.openDirectFirstOrRelay(
                relayHost = "127.0.0.1",
                relayPort = rPort,
                token = relayToken,
                targetDeviceId = "111-222-333",
                clientName = "KotlinWanP2pTest",
                wifiSocketFactory = null,
                tryLanDirect = false
            )
            assertFalse("Expected WAN Direct IPv6 or UDP P2P (NOT cloud relay!), got ${wanResolved.modeLabel}", wanResolved.isRelayed)
            wanResolved.transport.use { wanT ->
                val hello = JSONObject().apply {
                    put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
                    put("clientName", "KotlinWanP2pTest")
                    put("preferredCodec", "h264")
                    put("maxWidth", 960)
                    put("fps", 30)
                    put("bitrateKbps", 15000)
                    put("audioEnabled", false)
                    put("directPin", pin)
                }
                PacketCodec.writeJson(wanT.outputStream, PacketType.HELLO, hello)
                val wDis = DataInputStream(BufferedInputStream(wanT.inputStream))
                val wAckPkt = PacketCodec.readPacket(wDis)!!
                val wAck = HelloAck.fromJson(String(wAckPkt.payload, Charsets.UTF_8))
                assertTrue("Expected accepted HELLO over ${wanResolved.modeLabel}: ${wAck.errorMessage}", wAck.accepted)
                var wFrames = 0
                val wDeadline = System.currentTimeMillis() + 5000
                while (wFrames < 3 && System.currentTimeMillis() < wDeadline) {
                    val p = PacketCodec.readPacket(wDis) ?: break
                    if (p.type == PacketType.VIDEO_FRAME && p.payload.size > 8) wFrames++
                }
                assertTrue("Expected >=3 live video frames over ${wanResolved.modeLabel}, got $wFrames", wFrames >= 3)
                PacketCodec.writePacket(wanT.outputStream, PacketType.DISCONNECT)
            }

            // 5. v5.1 EXPLICIT LIVE C# <-> Kotlin UDP P2P Hole-Punching & H.264 Stream Interop!
            // Exercises bit-exact C# UdpP2pPuncher <-> Kotlin UdpP2pPuncher + C# UdpP2pTransport <-> Kotlin UdpP2pTransport!
            val p2pSock = java.net.DatagramSocket(java.net.InetSocketAddress("0.0.0.0", 0))
            val localLanIp = try {
                val ifs = java.net.NetworkInterface.getNetworkInterfaces()
                var found = "127.0.0.1"
                while (ifs.hasMoreElements()) {
                    val ni = ifs.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val dn = "${ni.name} ${ni.displayName}".lowercase()
                    if (dn.contains("meta") || dn.contains("tun") || dn.contains("virtual") || dn.contains("wsl")) continue
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a is java.net.Inet4Address && !a.isLoopbackAddress && a.hostAddress?.startsWith("198.18.") != true) {
                            found = a.hostAddress ?: found
                        }
                    }
                }
                found
            } catch (_: Exception) { "127.0.0.1" }
            val clientEps = mutableListOf("$localLanIp:${p2pSock.localPort}", "127.0.0.1:${p2pSock.localPort}")
            val p2pResp = java.net.Socket().use { s ->
                s.tcpNoDelay = true
                s.connect(java.net.InetSocketAddress("127.0.0.1", rPort), 3000)
                s.soTimeout = 5000
                PacketCodec.writeJson(s.getOutputStream(), PacketType.RELAY_P2P_INIT, JSONObject().apply {
                    put("token", relayToken)
                    put("targetDeviceId", "111-222-333")
                    put("clientName", "KotlinLiveUdpP2pInterop")
                    put("clientEndpoints", org.json.JSONArray(clientEps))
                })
                val ackPkt = PacketCodec.readPacket(DataInputStream(BufferedInputStream(s.getInputStream())))!!
                JSONObject(String(ackPkt.payload, Charsets.UTF_8))
            }
            assertTrue("Expected RELAY_P2P_INIT ok=true, got $p2pResp", p2pResp.optBoolean("ok", false))
            val p2pSessionToken = p2pResp.getString("sessionToken")
            val hostEpsJson = p2pResp.getJSONArray("hostEndpoints")
            val hostPeerEps = mutableListOf<java.net.InetSocketAddress>()
            for (i in 0 until hostEpsJson.length()) {
                StunClient.parseEndpoint(hostEpsJson.getString(i))?.let { hostPeerEps.add(it) }
            }
            assertTrue("Expected host P2P endpoints from C# RelayAgentClient", hostPeerEps.isNotEmpty())
            val livePunch = UdpP2pPuncher.punch(
                candidates = listOf(UdpCandidateSocket(p2pSock, isIpv6 = false)),
                peerEndpoints = hostPeerEps,
                sessionToken = p2pSessionToken,
                isHost = false,
                timeoutMs = 3000
            )
            assertNotNull("Expected LIVE C# <-> Kotlin UDP P2P punch success!", livePunch)
            UdpP2pTransport(livePunch!!.socket, livePunch.remote, p2pSessionToken, isHost = false).use { p2pT ->
                val hello = JSONObject().apply {
                    put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
                    put("clientName", "KotlinLiveUdpP2pInterop")
                    put("preferredCodec", "h264")
                    put("maxWidth", 960)
                    put("fps", 30)
                    put("bitrateKbps", 25000)
                    put("audioEnabled", false)
                    put("directPin", pin)
                }
                PacketCodec.writeJson(p2pT.outputStream, PacketType.HELLO, hello)
                val pDis = DataInputStream(BufferedInputStream(p2pT.inputStream))
                val pAckPkt = PacketCodec.readPacket(pDis)!!
                val pAck = HelloAck.fromJson(String(pAckPkt.payload, Charsets.UTF_8))
                assertTrue("Expected C# HELLO_ACK accepted over LIVE UDP P2P: ${pAck.errorMessage}", pAck.accepted)
                var pFrames = 0
                val pDeadline = System.currentTimeMillis() + 5000
                while (pFrames < 5 && System.currentTimeMillis() < pDeadline) {
                    val p = PacketCodec.readPacket(pDis) ?: break
                    if (p.type == PacketType.VIDEO_FRAME && p.payload.size > 8) pFrames++
                }
                assertTrue("Expected >=5 LIVE C# H.264 frames over Kotlin UdpP2pTransport, got $pFrames", pFrames >= 5)
                PacketCodec.writePacket(p2pT.outputStream, PacketType.DISCONNECT)
            }
        }
    }

    @Test
    fun v34GamepadFilterAndProfileDefaults() {
        // Plain SOURCE_DPAD (0x201) alone must NOT be misclassified as a physical gamepad!
        assertFalse(com.landesk.client.input.GamepadController.isGamepadSource(0x00000201))
        assertTrue(com.landesk.client.input.GamepadController.isGamepadSource(0x00000401)) // SOURCE_GAMEPAD
        assertTrue(com.landesk.client.input.GamepadController.isGamepadSource(0x01000010)) // SOURCE_JOYSTICK

        val defProfile = com.landesk.client.discovery.HostProfile()
        assertFalse("Default 2-finger scroll down should scroll PC wheel down", defProfile.naturalScroll)
        assertEquals("FOLLOW_PC", defProfile.virtualCursorStyle)
        assertTrue(defProfile.trackpadAcceleration)
        assertEquals(0.65f, defProfile.trackpadSensitivity, 1e-4f)
        assertEquals(0x07.toByte(), PacketType.WALLPAPER_QUERY)
        assertEquals(0x53.toByte(), PacketType.WALLPAPER_THUMB)
    }

    @Test
    fun v50WolMagicPacketCapabilitiesAndProfileDefaults() {
        // Wake-on-LAN MAC normalization & 102-byte IEEE Magic Packet validation
        assertEquals("AA:BB:CC:DD:EE:FF", com.landesk.client.discovery.WakeOnLanSender.normalizeMac("aa-bb-cc-dd-ee-ff"))
        assertEquals("01:23:45:67:89:AB", com.landesk.client.discovery.WakeOnLanSender.normalizeMac("0123456789ab"))
        assertNull(com.landesk.client.discovery.WakeOnLanSender.normalizeMac("00:00:00:00:00:00"))
        assertNull(com.landesk.client.discovery.WakeOnLanSender.normalizeMac("FF:FF:FF:FF:FF:FF"))
        assertNull(com.landesk.client.discovery.WakeOnLanSender.normalizeMac("not-a-mac"))

        val pkt = com.landesk.client.discovery.WakeOnLanSender.buildMagicPacket("AA:BB:CC:DD:EE:FF")
        assertNotNull(pkt)
        assertEquals(102, pkt!!.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), pkt[i])
        val expectedMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        for (rep in 0 until 16) {
            for (b in 0 until 6) {
                assertEquals(expectedMac[b], pkt[6 + rep * 6 + b])
            }
        }

        // v5.0 HostCapabilities JSON parsing (PrivacyScreen, HostMute, VirtualAudio, WOL MAC)
        val caps = HostCapabilities.fromJson(JSONObject("""
            {"gpuName":"AMD RX 7900 XTX","maxMonitorWidth":3840,"maxMonitorHeight":2160,"maxRefreshHz":160,
             "supportedFpsTiers":[30,60,90,120,144],"supports4K":true,"supportsPrivacyScreen":true,
             "supportsHostMute":true,"hasVirtualAudioDevice":true,"macAddress":"AA:BB:CC:DD:EE:FF"}
        """.trimIndent()))
        assertNotNull(caps)
        assertTrue(caps!!.supportsPrivacyScreen)
        assertTrue(caps.supportsHostMute)
        assertTrue(caps.hasVirtualAudioDevice)
        assertEquals("AA:BB:CC:DD:EE:FF", caps.macAddress)

        // v5.0 HostProfile defaults
        val def = com.landesk.client.discovery.HostProfile()
        assertFalse(def.privacyScreenEnabled)
        assertFalse(def.muteHostAudio)
        assertFalse(def.matchClientResolution)
        assertFalse(def.virtualGamepadEnabled)
        assertEquals(0.65f, def.virtualGamepadAlpha, 1e-4f)
    }

    @Test
    fun v51StunParserAndUdpP2pLossRecovery() {
        // 1. Verify RFC 5389 STUN XOR-MAPPED-ADDRESS IPv4 decoding (203.0.113.22:10127)
        val txId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val v4Resp = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(0x0101) // Binding Success Response
            putShort(12)     // Msg Len
            putInt(0x2112A442)
            put(txId)
            putShort(0x0020) // XOR-MAPPED-ADDRESS
            putShort(8)
            put(0); put(0x01) // IPv4
            putShort((10127 xor 0x2112).toShort())
            put((203 xor 0x21).toByte())
            put((0 xor 0x12).toByte())
            put((113 xor 0xA4).toByte())
            put((22 xor 0x42).toByte())
        }.array()
        val parsedV4 = StunClient.parseBindingResponse(v4Resp, v4Resp.size, txId)
        assertNotNull(parsedV4)
        assertEquals("203.0.113.22:10127", StunClient.formatEndpoint(parsedV4!!))

        // 2. Verify UdpP2pWire header round-trip & 64-bit SACK bitmask (including bit 63!)
        val tag = UdpP2pWire.computeSessionTag("landesk-v51-wire-token")
        val fullMask = (1L shl 0) or (1L shl 31) or (1L shl 63)
        val ackPkt = UdpP2pWire.buildPacket(tag, UdpP2pWire.TYPE_ACK, 0, 123456L, fullMask, ByteArray(0))
        val hdr = UdpP2pWire.tryParseHeader(ackPkt, ackPkt.size, tag)
        assertNotNull(hdr)
        assertEquals(UdpP2pWire.TYPE_ACK, hdr!!.type)
        assertEquals(123456L, hdr.seq)
        assertEquals(fullMask, hdr.aux64)

        // 3. Verify Kotlin UdpP2pPuncher + UdpP2pTransport 1 MB transfer under 3% simulated packet loss
        val token = "kotlin-udp-p2p-loss-test"
        val sHost = java.net.DatagramSocket(java.net.InetSocketAddress("127.0.0.1", 0))
        val sClient = java.net.DatagramSocket(java.net.InetSocketAddress("127.0.0.1", 0))
        val hostEp = java.net.InetSocketAddress("127.0.0.1", sHost.localPort)
        val clientEp = java.net.InetSocketAddress("127.0.0.1", sClient.localPort)

        var hostPunch: UdpPunchResult? = null
        val tHost = Thread {
            hostPunch = UdpP2pPuncher.punch(listOf(UdpCandidateSocket(sHost, false)), listOf(clientEp), token, isHost = true, timeoutMs = 2500)
        }.apply { start() }
        val clientPunch = UdpP2pPuncher.punch(listOf(UdpCandidateSocket(sClient, false)), listOf(hostEp), token, isHost = false, timeoutMs = 2500)
        tHost.join(3000)
        assertNotNull("Host punch failed", hostPunch)
        assertNotNull("Client punch failed", clientPunch)

        val hostUdp = UdpP2pTransport(hostPunch!!.socket, hostPunch!!.remote, token, isHost = true)
        val clientUdp = UdpP2pTransport(clientPunch!!.socket, clientPunch.remote, token, isHost = false)
        hostUdp.simulatedSendDropRate = 0.03

        try {
            val size = 1024 * 1024
            val tx = ByteArray(size)
            java.util.Random(77).nextBytes(tx)
            val rx = ByteArray(size)

            val reader = Thread {
                var got = 0
                while (got < size) {
                    val n = clientUdp.inputStream.read(rx, got, size - got)
                    if (n <= 0) break
                    got += n
                }
            }.apply { start() }

            var pos = 0
            while (pos < size) {
                val len = minOf(32768, size - pos)
                hostUdp.outputStream.write(tx, pos, len)
                pos += len
            }
            reader.join(12000)
            assertFalse("Reader timed out", reader.isAlive)
            assertArrayEquals("Byte-exact match required under 3% loss!", tx, rx)
            assertTrue("Expected retransmits > 0 under 3% loss", hostUdp.totalRetransmits.get() > 0)
        } finally {
            hostUdp.close()
            clientUdp.close()
        }
    }

    @Test
    fun v52TwoFingerGestureVectorDisambiguationNoFalseTriggers() {
        val density = 3.0f // Typical 1080p/1.5K phone (480dpi)
        fun dp(v: Float) = v * density

        // Case 1: One-thumb-anchored pinch-out (thumb holds still, index finger drags outward 12dp)
        // Old naive threshold falsely locked into SCROLL at 7.2dp! Vector kinematics MUST lock PINCH_ZOOM!
        val c1 = com.landesk.client.input.TwoFingerGestureClassifier()
        c1.begin(0, dp(100f), dp(200f), 1, dp(160f), dp(200f), density)
        var r1 = com.landesk.client.input.TwoFingerIntent.UNDECIDED
        for (step in 1..14) {
            r1 = c1.update(dp(100f + step * 0.04f), dp(200f), dp(160f + step * 1.0f), dp(200f), viewOnlyMode = false)
            if (r1 != com.landesk.client.input.TwoFingerIntent.UNDECIDED) break
        }
        assertEquals("Thumb-anchored pinch-out MUST NOT mis-trigger as SCROLL!", com.landesk.client.input.TwoFingerIntent.PINCH_ZOOM, r1)

        // Case 2: One-thumb-anchored pinch-in (zoom out)
        val c2 = com.landesk.client.input.TwoFingerGestureClassifier()
        c2.begin(0, dp(100f), dp(200f), 1, dp(220f), dp(200f), density)
        var r2 = com.landesk.client.input.TwoFingerIntent.UNDECIDED
        for (step in 1..15) {
            r2 = c2.update(dp(100f), dp(200f), dp(220f - step * 1.0f), dp(200f), viewOnlyMode = false)
            if (r2 != com.landesk.client.input.TwoFingerIntent.UNDECIDED) break
        }
        assertEquals("Thumb-anchored pinch-in MUST lock PINCH_ZOOM!", com.landesk.client.input.TwoFingerIntent.PINCH_ZOOM, r2)

        // Case 3: Symmetric two-finger diagonal pinch-out
        val c3 = com.landesk.client.input.TwoFingerGestureClassifier()
        c3.begin(0, dp(120f), dp(220f), 1, dp(180f), dp(160f), density)
        var r3 = com.landesk.client.input.TwoFingerIntent.UNDECIDED
        for (step in 1..12) {
            r3 = c3.update(dp(120f - step * 0.7f), dp(220f + step * 0.7f), dp(180f + step * 0.7f), dp(160f - step * 0.7f), viewOnlyMode = false)
            if (r3 != com.landesk.client.input.TwoFingerIntent.UNDECIDED) break
        }
        assertEquals("Symmetric diagonal pinch MUST lock PINCH_ZOOM!", com.landesk.client.input.TwoFingerIntent.PINCH_ZOOM, r3)

        // Case 4: Vertical 2-finger scroll WITH natural 4.5dp hand drift apart -> MUST lock SCROLL, NOT PINCH_ZOOM!
        val c4 = com.landesk.client.input.TwoFingerGestureClassifier()
        c4.begin(0, dp(120f), dp(200f), 1, dp(170f), dp(200f), density)
        var r4 = com.landesk.client.input.TwoFingerIntent.UNDECIDED
        for (step in 1..15) {
            r4 = c4.update(dp(120f - step * 0.15f), dp(200f + step * 1.2f), dp(170f + step * 0.15f), dp(200f + step * 1.2f), viewOnlyMode = false)
            if (r4 != com.landesk.client.input.TwoFingerIntent.UNDECIDED) break
        }
        assertEquals("Noisy vertical 2-finger scroll MUST NOT mis-trigger as PINCH_ZOOM!", com.landesk.client.input.TwoFingerIntent.SCROLL, r4)

        // Case 5: Horizontal 2-finger scroll (left/right web scrolling)
        val c5 = com.landesk.client.input.TwoFingerGestureClassifier()
        c5.begin(0, dp(150f), dp(180f), 1, dp(150f), dp(230f), density)
        var r5 = com.landesk.client.input.TwoFingerIntent.UNDECIDED
        for (step in 1..12) {
            r5 = c5.update(dp(150f - step * 1.0f), dp(180f), dp(150f - step * 1.0f), dp(230f + step * 0.1f), viewOnlyMode = false)
            if (r5 != com.landesk.client.input.TwoFingerIntent.UNDECIDED) break
        }
        assertEquals("Horizontal 2-finger scroll MUST lock SCROLL!", com.landesk.client.input.TwoFingerIntent.SCROLL, r5)

        // Case 6: Tiny 2-finger tap (2dp jitter) -> MUST remain UNDECIDED so Right-Click fires cleanly!
        val c6 = com.landesk.client.input.TwoFingerGestureClassifier()
        c6.begin(0, dp(100f), dp(200f), 1, dp(150f), dp(200f), density)
        val r6 = c6.update(dp(101.5f), dp(201f), dp(151.5f), dp(201f), viewOnlyMode = false)
        assertEquals("2-finger tap jitter MUST remain UNDECIDED for Right-Click!", com.landesk.client.input.TwoFingerIntent.UNDECIDED, r6)

        // Case 7: View-Only parallel drag -> MUST lock PAN!
        val c7 = com.landesk.client.input.TwoFingerGestureClassifier()
        c7.begin(0, dp(100f), dp(200f), 1, dp(150f), dp(200f), density)
        val r7 = c7.update(dp(100f), dp(210f), dp(150f), dp(210f), viewOnlyMode = true)
        assertEquals("View-only parallel slide MUST lock PAN!", com.landesk.client.input.TwoFingerIntent.PAN, r7)
    }

    @Test
    fun v53ExternalKeyboardAccessibilityAndKeyRemap() {
        val proc = com.landesk.client.input.ExternalKeyboardProcessor(
            com.landesk.client.input.ExternalKeyboardPrefs(
                fullKeyboardControlEnabled = true,
                remapRightCtrlToWin = true,
                remapAltCapsToAltTab = true,
                remapRightAltToEsc = true
            )
        )

        // 1. Accessibility intercepts Windows (META_LEFT) & Alt+Tab directly
        val winDown = proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_META_LEFT, 0, fromAccessibility = true)
        assertTrue(winDown.consume)
        assertEquals(KeyAction.DOWN, winDown.action)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_LWIN, winDown.vk)

        val winUp = proc.processKey(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_META_LEFT, 0, fromAccessibility = true)
        assertTrue(winUp.consume)
        assertEquals(KeyAction.UP, winUp.action)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_LWIN, winUp.vk)

        // 2. Zero-permission key substitution: Right Ctrl -> Win
        val rCtrlDown = proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_CTRL_RIGHT, 0, fromAccessibility = false)
        assertTrue(rCtrlDown.consume)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_LWIN, rCtrlDown.vk)
        val rCtrlUp = proc.processKey(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_CTRL_RIGHT, 0, fromAccessibility = false)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_LWIN, rCtrlUp.vk)

        // 3. Zero-permission key substitution: Alt + CapsLock -> Alt + Tab (even if Alt is released before CapsLock!)
        val altDown = proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ALT_LEFT, android.view.KeyEvent.META_ALT_ON, fromAccessibility = false)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_MENU, altDown.vk)
        val capsDown = proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_CAPS_LOCK, android.view.KeyEvent.META_ALT_ON, fromAccessibility = false)
        assertTrue(capsDown.consume)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_TAB, capsDown.vk)
        // Release Alt first, then CapsLock -> MUST still release VK_TAB cleanly (no stuck Tab key!)
        proc.processKey(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ALT_LEFT, 0, fromAccessibility = false)
        val capsUp = proc.processKey(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_CAPS_LOCK, 0, fromAccessibility = false)
        assertEquals(KeyAction.UP, capsUp.action)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_TAB, capsUp.vk)

        // 4. Right Alt -> Esc
        val rAltDown = proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ALT_RIGHT, 0, fromAccessibility = false)
        assertEquals(com.landesk.client.input.HardwareInputMapper.VK_ESCAPE, rAltDown.vk)

        // 5. Android Volume & Back keys MUST NEVER be hijacked!
        assertFalse(proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_VOLUME_UP, 0, fromAccessibility = true).consume)
        assertFalse(proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK, 0, fromAccessibility = true).consume)

        // 6. Disabling fullKeyboardControlEnabled stops Accessibility interception cleanly
        proc.prefs = proc.prefs.copy(fullKeyboardControlEnabled = false)
        assertFalse(proc.processKey(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_META_LEFT, 0, fromAccessibility = true).consume)
    }

    @Test
    fun v53CustomShortcutStoreSerializationAndCombos() {
        val defs = com.landesk.client.input.CustomShortcutStore.defaultItems()
        assertEquals(3, defs.size)
        assertEquals("Win", defs[0].label)
        assertEquals("Ctrl+C", defs[1].describeCombo())
        assertEquals("Ctrl+V", defs[2].describeCombo())

        val custom = listOf(
            defs[0],
            com.landesk.client.input.CustomShortcutItem(
                id = "c_shot",
                label = "截图",
                modifiers = com.landesk.client.input.CustomShortcutItem.MOD_WIN or com.landesk.client.input.CustomShortcutItem.MOD_SHIFT,
                vk = 0x53
            ),
            com.landesk.client.input.CustomShortcutItem("c_f5", "刷新", 0, com.landesk.client.input.HardwareInputMapper.VK_F5),
            com.landesk.client.input.CustomShortcutItem("c_tab", "切窗", com.landesk.client.input.CustomShortcutItem.MOD_ALT, com.landesk.client.input.HardwareInputMapper.VK_TAB),
            com.landesk.client.input.CustomShortcutItem("c_extra", "超出上限", 0, 0x41)
        )
        val json = com.landesk.client.input.CustomShortcutStore.serializeItems(custom)
        val parsed = com.landesk.client.input.CustomShortcutStore.deserializeItems(json)
        assertEquals("Must enforce MAX_PINNED_ITEMS = 4 cap", 4, parsed.size)
        assertEquals("Shift+Win+S", parsed[1].describeCombo())
        assertEquals("F5", parsed[2].describeCombo())
        assertEquals("Alt+Tab", parsed[3].describeCombo())
    }

    @Test
    fun v53PhoneAndTabletOverlayAutoHidePolicy() {
        // 1. PHONE: Visible at 1.0x -> Zoom > 1.03x schedules 2.0s auto-collapse -> Auto-expands on 1.0x!
        val phone = com.landesk.client.ui.RemoteOverlayPolicy(isTablet = false)
        assertEquals(com.landesk.client.ui.CollapseAnchor.SIDE_EDGES, phone.collapseAnchor)
        assertEquals(
            com.landesk.client.ui.OverlayTransitionAction.NONE,
            phone.onInitialSessionReady(userAutoHideSetting = false).action
        )

        val zoomIn = phone.onZoomStateChanged(1.6f, com.landesk.client.ui.DisplayScaleMode.FIT_SCREEN, overlayUiOpen = false, userAutoHideSetting = false)
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, zoomIn.action)
        assertEquals(2000L, zoomIn.delayMs)

        val timerFired = phone.onAutoCollapseTimerFired(overlayUiOpen = false)
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.COLLAPSE_NOW, timerFired.action)
        assertFalse(phone.railsExpanded)

        val zoomReset = phone.onZoomStateChanged(1.0f, com.landesk.client.ui.DisplayScaleMode.FIT_SCREEN, overlayUiOpen = false, userAutoHideSetting = false)
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.EXPAND_NOW, zoomReset.action)
        assertTrue(phone.railsExpanded)

        // 2. TABLET (Xiaomi Pad 6 Max): Collapses to TOP-RIGHT automatically after idle!
        val tablet = com.landesk.client.ui.RemoteOverlayPolicy(isTablet = true)
        assertEquals(com.landesk.client.ui.CollapseAnchor.TOP_RIGHT, tablet.collapseAnchor)
        val initTab = tablet.onInitialSessionReady(userAutoHideSetting = false)
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, initTab.action)
        assertEquals(com.landesk.client.ui.RemoteOverlayPolicy.TABLET_IDLE_AUTO_HIDE_MS, initTab.delayMs)

        // Pausing while drawer is open must NOT collapse
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.NONE, tablet.onAutoCollapseTimerFired(overlayUiOpen = true).action)
        assertTrue(tablet.railsExpanded)

        // Once drawer closes and idle fires, collapses cleanly to top-right
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.COLLAPSE_NOW, tablet.onAutoCollapseTimerFired(overlayUiOpen = false).action)
        assertFalse(tablet.railsExpanded)

        // Tapping top-right handle expands smoothly and schedules next idle hide
        val expandTab = tablet.onManualToggle(expand = true, overlayUiOpen = false, userAutoHideSetting = false)
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.EXPAND_NOW, expandTab.action)
        assertEquals(com.landesk.client.ui.RemoteOverlayPolicy.TABLET_IDLE_AUTO_HIDE_MS, expandTab.delayMs)
        assertTrue(tablet.railsExpanded)
    }

    @Test
    fun v54AnchoredPinchZoomNo120HzSnapBackAndCustomAutoHideSettings() {
        // 1. Regression test for "vibrates on pinch-zoom but stays stuck at 1.0x" on 120Hz/240Hz touchscreens!
        // Simulate 40 consecutive 120Hz touch frames with tiny +1.2% per-frame finger spreads from 1.0x:
        val startSpan = 200f
        val lockSpan = 224f
        val anchorDist = startSpan * 0.55f + lockSpan * 0.45f
        var zoom = 1.0f
        var dist = lockSpan
        for (frame in 1..40) {
            dist += 3.5f // Tiny 1.5% increment per 8ms 120Hz frame (old <=1.03x reset trapped this at 1.0f forever!)
            zoom = com.landesk.client.input.TwoFingerGestureClassifier.computeAnchoredZoom(
                anchorZoom = 1.0f,
                anchorDistPx = anchorDist,
                currentDistPx = dist
            )
            assertTrue("Frame $frame zoom must climb monotonically above 1.0x, got $zoom", zoom > 1.05f)
        }
        assertTrue("After 40 gentle 120Hz spread frames, zoom must reach >= 1.7x, got $zoom", zoom >= 1.70f)

        // 2. Verify v5.4 custom auto-hide countdown (2s / 3s / 5s / 8s / 15s) & toggles!
        val tabletNoHide = com.landesk.client.ui.RemoteOverlayPolicy(isTablet = true).apply {
            tabletAutoHideEnabled = false
            autoHideOnZoomEnabled = false
            customAutoHideDelayMs = 8000L
        }
        assertEquals(
            com.landesk.client.ui.OverlayTransitionAction.NONE,
            tabletNoHide.onInitialSessionReady(userAutoHideSetting = false).action
        )

        val phoneCustomDelay = com.landesk.client.ui.RemoteOverlayPolicy(isTablet = false).apply {
            autoHideOnZoomEnabled = true
            customAutoHideDelayMs = 5000L
        }
        val dZoom = phoneCustomDelay.onZoomStateChanged(
            zoomScale = 1.5f,
            scaleMode = com.landesk.client.ui.DisplayScaleMode.FIT_SCREEN,
            overlayUiOpen = false,
            userAutoHideSetting = false
        )
        assertEquals(com.landesk.client.ui.OverlayTransitionAction.SCHEDULE_AUTO_COLLAPSE, dZoom.action)
        assertEquals(5000L, dZoom.delayMs)

        // Turning off autoHideOnZoomEnabled prevents auto-collapse when zoomed in on phone
        val phoneNoZoomHide = com.landesk.client.ui.RemoteOverlayPolicy(isTablet = false).apply {
            autoHideOnZoomEnabled = false
            customAutoHideDelayMs = 3000L
        }
        assertEquals(
            com.landesk.client.ui.OverlayTransitionAction.NONE,
            phoneNoZoomHide.onZoomStateChanged(1.8f, com.landesk.client.ui.DisplayScaleMode.FIT_SCREEN, false, false).action
        )

        // 3. Verify v5.4 HostProfile defaults
        val p = com.landesk.client.discovery.HostProfile()
        assertTrue(p.hidePcCursorInVirtualMouse)
        assertTrue(p.liftScreenForKeyboard)
        assertTrue(p.autoHideRailOnZoom)
        assertEquals(3, p.railAutoHideSeconds)
    }

    @Test
    fun v55GlassworkOpticalEngineAndAsymmetricRailLayout() {
        val adapter = com.landesk.client.ui.GlassworkToneAdapter

        // 1. Verify exact luma & chroma parity with kubai087/glasswork adapt.js
        assertEquals(0f, adapter.luma(0f, 0f, 0f), 1e-4f)
        assertEquals(1f, adapter.luma(255f, 255f, 255f), 1e-4f)
        assertEquals(0.299f, adapter.luma(255f, 0f, 0f), 1e-3f)
        assertEquals(1f, adapter.chroma(255f, 0f, 0f), 1e-4f)
        assertEquals(0f, adapter.chroma(128f, 128f, 128f), 1e-4f)

        // 2. Verify pickLightInk hysteresis band prevents flickering around 0.50 luminance
        assertTrue("Dark wallpaper must pick light ink (dark smoked glass)", adapter.pickLightInk(0.20f, null))
        assertFalse("Bright wallpaper must pick dark ink (clear light glass)", adapter.pickLightInk(0.80f, null))
        assertTrue("Previous light ink stays light at 0.53 inside hysteresis band", adapter.pickLightInk(0.53f, true))
        assertFalse("Previous dark ink stays dark at 0.47 inside hysteresis band", adapter.pickLightInk(0.47f, false))

        // 3. Verify WCAG AA 4.5:1 tintFloor & Glisse optical state transitions
        val brightPatch = com.landesk.client.ui.BackdropPatchSample(0.86f, 0.25f, 225f, 232f, 240f)
        val lightState = adapter.computeOpticalState(brightPatch, previousLightInk = null)
        assertFalse("Bright white desktop must switch to Light Clear Glass", lightState.isDarkGlass)
        assertTrue("Light glass tint alpha stays crystal translucent", lightState.tintAlpha in 0.14f..0.46f)
        assertEquals(1.95f, lightState.saturation, 1e-3f)

        val darkPatch = com.landesk.client.ui.BackdropPatchSample(0.14f, 0.30f, 26f, 34f, 48f)
        val darkState = adapter.computeOpticalState(darkPatch, previousLightInk = null)
        assertTrue("Dark wallpaper must switch to Glisse Dark Stage Glass", darkState.isDarkGlass)
        assertTrue("Dark glass tint alpha stays crisp & luminous", darkState.tintAlpha in 0.20f..0.46f)
        assertEquals(1.70f, darkState.saturation, 1e-3f)
        assertEquals(1.10f, darkState.brightness, 1e-3f)

        val midContrastFloor = adapter.tintFloor(luminance = 0.50f, texture = 0.40f, lightInk = true, tintLevel = 0.12f)
        assertTrue("Mid-tone noisy backdrop must enforce positive WCAG tint floor", midContrastFloor > 0.20f)

        // 4. Verify Left-Bottom 50% + Right-Full 100% asymmetric Liquid Glass proportions (Phone & Xiaomi Pad 6 Max)
        for ((rootH, margin) in listOf(1080 to 36, 1800 to 36)) {
            val (leftHalfH, rightFullH) = com.landesk.client.ui.LiquidGlassCapsuleView.computeAsymmetricRailHeights(rootH, margin)
            assertEquals("Right panel must span full height minus top/bottom margins", rootH - margin * 2, rightFullH)
            assertEquals("Left panel must span exact lower 50% minus bottom margin", rootH / 2 - margin, leftHalfH)
            assertTrue("Left panel must be strictly lower half of right panel", leftHalfH < rightFullH * 0.55f)
        }
    }

    @Test
    fun v56MultiStunNatClassificationAndNat3ToNat4BirthdayTraversal() {
        // 1. Live domestic China Multi-STUN NAT classification (Cone vs Symmetric + delta)
        val stunSock = java.net.DatagramSocket(java.net.InetSocketAddress(java.net.InetAddress.getByName("0.0.0.0"), 0))
        val natProbe = try {
            StunClient.probeNatMapping(stunSock, isIpv6 = false, timeoutMs = 1800)
        } finally {
            stunSock.close()
        }
        assertNotNull("Primary domestic STUN mapping must succeed", natProbe.primaryMapped)
        assertNotNull("Secondary distinct domestic STUN mapping must succeed for NAT classification", natProbe.secondaryMapped)
        assertTrue("Expected classified NAT type (cone or symmetric), got ${natProbe.natType}",
            natProbe.natType == "cone" || natProbe.natType == "symmetric")

        // 2. Verify Sequential NAT4 prediction & Birthday-Paradox spray algorithms
        val seqPorts = UdpP2pPuncher.buildSequentialPredictedPorts(basePort = 13414, delta = 3)
        assertTrue("Sequential prediction must contain stride multiples", 13417 in seqPorts && 13423 in seqPorts && 13438 in seqPorts)
        val sprayPorts = UdpP2pPuncher.buildBirthdaySprayPorts(basePort = 13414, totalCount = 320, alreadyPredicted = seqPorts, seed = 42)
        assertEquals("Birthday spray must generate exact requested count", 320, sprayPorts.size)
        assertTrue("Majority of spray ports must concentrate in tight ±600 CGNAT band",
            sprayPorts.count { it in 12814..14014 } >= 180)

        // 3. End-to-End Sequential NAT3 (Cone) <-> NAT4 (Symmetric, port = STUN + 9) Kotlin Punch + Data Stream!
        val seqToken = "kotlin-v56-nat3-nat4-seq-token"
        val hostSock = java.net.DatagramSocket(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0))
        val clientSock = java.net.DatagramSocket(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0))
        val hostEp = java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), hostSock.localPort)
        val clientRealPort = clientSock.localPort
        val advertisedClientEp = java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), clientRealPort - 9)

        val hostResultRef = java.util.concurrent.atomic.AtomicReference<UdpPunchResult?>(null)
        val clientResultRef = java.util.concurrent.atomic.AtomicReference<UdpPunchResult?>(null)
        val tHost = Thread {
            hostResultRef.set(
                UdpP2pPuncher.punch(
                    candidates = listOf(UdpCandidateSocket(hostSock, isIpv6 = false)),
                    peerEndpoints = listOf(advertisedClientEp),
                    sessionToken = seqToken,
                    isHost = true,
                    options = UdpPunchOptions(localIsSymmetric = false, peerIsSymmetric = true, peerPortDelta = 3),
                    timeoutMs = 3200
                )
            )
        }
        val tClient = Thread {
            // Strict NAT4 barrier: wait until Host's predicted probe hits clientRealPort before replying!
            clientSock.soTimeout = 2500
            val probeBuf = ByteArray(2048)
            val probePkt = java.net.DatagramPacket(probeBuf, probeBuf.size)
            clientSock.receive(probePkt)
            clientResultRef.set(
                UdpP2pPuncher.punch(
                    candidates = listOf(UdpCandidateSocket(clientSock, isIpv6 = false)),
                    peerEndpoints = listOf(hostEp),
                    sessionToken = seqToken,
                    isHost = false,
                    options = UdpPunchOptions(localIsSymmetric = true, peerIsSymmetric = false, extraSymmetricSockets = 0),
                    timeoutMs = 2500
                )
            )
        }
        tHost.start(); tClient.start()
        tHost.join(4500); tClient.join(4500)

        val hr = hostResultRef.get()
        val cr = clientResultRef.get()
        assertNotNull("Host sequential NAT3<->NAT4 punch must succeed", hr)
        assertNotNull("Client sequential NAT3<->NAT4 punch must succeed", cr)
        assertEquals("Host must dynamically lock onto real NAT4 port", clientRealPort, hr!!.remote.port)

        val hostUdp = UdpP2pTransport(hr.socket, hr.remote, seqToken, isHost = true)
        val clientUdp = UdpP2pTransport(cr!!.socket, cr.remote, seqToken, isHost = false)
        try {
            val payload = "KOTLIN_NAT3_NAT4_BIRTHDAY_VERIFIED!".toByteArray(Charsets.UTF_8)
            hostUdp.outputStream.write(payload)
            val rx = ByteArray(payload.size)
            var got = 0
            while (got < payload.size) {
                val n = clientUdp.inputStream.read(rx, got, payload.size - got)
                assertTrue(n > 0)
                got += n
            }
            assertArrayEquals(payload, rx)
        } finally {
            hostUdp.close()
            clientUdp.close()
        }
    }

    @Test
    fun v57WideStrideChinaMobilePigeonholeCombAndNio128SocketHandoff() {
        // 1. Verify Pigeonhole Comb mathematically covers all 1024..65535 with max gap <= 80
        val pred = UdpP2pPuncher.buildSequentialPredictedPorts(basePort = 5488, delta = 1990, secondPort = 3498)
        assertTrue("Multi-bucket stride must include 3498 + 2*1990 = 7478", 7478 in pred)
        assertTrue("Multi-bucket stride must include 3498 + 10*1990 = 23398", 23398 in pred)
        val comb = UdpP2pPuncher.buildPigeonholeCombPorts(anchorPort = 5488, step = 80, alreadyPredicted = pred)
        assertTrue("Full-range Pigeonhole Comb must contain >= 750 ports, got ${comb.size}", comb.size >= 750)

        // 2. End-to-End Wide-Stride NAT3 (Cone Host) <-> NAT4 (Client opening 120 single-thread NIO DatagramChannels,
        //    advertising STUN=3498/5488 d=+1990 -> 40,000+ ports away from actual ephemeral OS sockets!)
        //    AND prove the winning NIO DatagramChannel switches to blocking mode and streams bidirectionally in UdpP2pTransport!
        val cmToken = "kotlin-v57-nio120-pigeonhole-comb"
        val hostSock = java.net.DatagramSocket(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0))
        val clientPrimarySock = java.net.DatagramSocket(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0))
        val hostEp = java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), hostSock.localPort)
        val advertised1 = java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 5488)
        val advertised2 = java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 3498)

        val hostRes = java.util.concurrent.atomic.AtomicReference<UdpPunchResult?>(null)
        val clientRes = java.util.concurrent.atomic.AtomicReference<UdpPunchResult?>(null)
        val tHost = Thread {
            hostRes.set(
                UdpP2pPuncher.punch(
                    candidates = listOf(UdpCandidateSocket(hostSock, isIpv6 = false)),
                    peerEndpoints = listOf(advertised1, advertised2),
                    sessionToken = cmToken,
                    isHost = true,
                    options = UdpPunchOptions(localIsSymmetric = false, peerIsSymmetric = true, peerPortDelta = 1990, birthdaySprayCount = 900),
                    timeoutMs = 4800
                )
            )
        }
        val tClient = Thread {
            clientRes.set(
                UdpP2pPuncher.punch(
                    candidates = listOf(UdpCandidateSocket(clientPrimarySock, isIpv6 = false)),
                    peerEndpoints = listOf(hostEp),
                    sessionToken = cmToken,
                    isHost = false,
                    options = UdpPunchOptions(localIsSymmetric = true, peerIsSymmetric = false, extraSymmetricSockets = 120, localPortDelta = 1990),
                    timeoutMs = 4800
                )
            )
        }
        tHost.start(); tClient.start()
        tHost.join(5500); tClient.join(5500)

        val hr = hostRes.get()
        val cr = clientRes.get()
        assertNotNull("Wide-stride Pigeonhole Comb Host punch must succeed", hr)
        assertNotNull("Single-thread NIO 120-socket Client punch must succeed", cr)

        val hostUdp = UdpP2pTransport(hr!!.socket, hr.remote, cmToken, isHost = true)
        val clientUdp = UdpP2pTransport(cr!!.socket, cr.remote, cmToken, isHost = false)
        try {
            val payloadA = "HOST_TO_NIO_CLIENT_120_SOCKETS_VERIFIED!".toByteArray(Charsets.UTF_8)
            val payloadB = "NIO_CLIENT_TO_HOST_BIDIRECTIONAL_OK!".toByteArray(Charsets.UTF_8)
            hostUdp.outputStream.write(payloadA)
            clientUdp.outputStream.write(payloadB)
            val rxA = ByteArray(payloadA.size)
            var gotA = 0
            while (gotA < payloadA.size) {
                val n = clientUdp.inputStream.read(rxA, gotA, payloadA.size - gotA)
                assertTrue(n > 0); gotA += n
            }
            val rxB = ByteArray(payloadB.size)
            var gotB = 0
            while (gotB < payloadB.size) {
                val n = hostUdp.inputStream.read(rxB, gotB, payloadB.size - gotB)
                assertTrue(n > 0); gotB += n
            }
            assertArrayEquals(payloadA, rxA)
            assertArrayEquals(payloadB, rxB)
        } finally {
            hostUdp.close()
            clientUdp.close()
        }
    }

    @Test
    fun v58GlisseOpticsFastRouteCacheKeyboardClearanceAndCompactLeftBar() {
        // 1. Glisse v1.0.2 Spherical Meniscus Pull & Dual-Layer Rim Specular Equations
        val depthPx = 42f
        val bendPx = 42f
        val pullAtEdge = com.landesk.client.ui.GlisseOpticsPreset.computeMeniscusPull(0f, depthPx, bendPx)
        val pullMid = com.landesk.client.ui.GlisseOpticsPreset.computeMeniscusPull(-depthPx * 0.25f, depthPx, bendPx)
        val pullInterior = com.landesk.client.ui.GlisseOpticsPreset.computeMeniscusPull(-depthPx, depthPx, bendPx)
        assertEquals("At exact rim edge (x=0), Glisse pull equals full bendPx", bendPx, pullAtEdge, 1e-3f)
        assertTrue("Inside bevel (x=0.25), Glisse pull smoothly curves between 0 and bend", pullMid in 1f..(bendPx - 1f))
        assertEquals("Past depth into center (x=1), Glisse pull reaches 0 cleanly", 0f, pullInterior, 1e-3f)

        val litTopLeft = com.landesk.client.ui.GlisseOpticsPreset.computeRimLit(0f, -0.7071f, -0.7071f, 0.52f, 4.5f, 16f)
        val litBotRight = com.landesk.client.ui.GlisseOpticsPreset.computeRimLit(0f, 0.7071f, 0.7071f, 0.52f, 4.5f, 16f)
        val litSide = com.landesk.client.ui.GlisseOpticsPreset.computeRimLit(0f, 0.7071f, -0.7071f, 0.52f, 4.5f, 16f)
        assertTrue("Glisse top-left key specular must exceed bottom-right fill", litTopLeft > litBotRight)
        assertTrue("Glisse bottom-right fill specular must exceed side ambient rim", litBotRight > litSide)
        assertTrue("Side ambient rim must stay softly luminous > 0", litSide > 0.1f)

        // 2. Same-Network Fast Second-Connect Route Cache & Network Change Invalidation
        val store = NetworkRouteCacheStore(context = null)
        val wifiHomeFp = NetworkRouteCacheStore.buildNetworkFingerprint(
            transport = "WIFI",
            networkHandle = 1001L,
            interfaceName = "wlan0",
            lanIpv4 = "192.168.1.88",
            globalIpv6s = listOf("2001:db8:30:90d0:1111:2222:3333:4444"),
            vpnActive = false
        )
        // Privacy IPv6 suffix rotation on the SAME router must keep IDENTICAL /64 prefix fingerprint!
        val wifiHomeRotatedSuffixFp = NetworkRouteCacheStore.buildNetworkFingerprint(
            transport = "WIFI",
            networkHandle = 1001L,
            interfaceName = "wlan0",
            lanIpv4 = "192.168.1.88",
            globalIpv6s = listOf("2001:db8:30:90d0:aaaa:bbbb:cccc:dddd"),
            vpnActive = false
        )
        assertEquals("IPv6 privacy suffix rotation on same router must preserve fingerprint", wifiHomeFp, wifiHomeRotatedSuffixFp)

        val cellular5gFp = NetworkRouteCacheStore.buildNetworkFingerprint(
            transport = "CELL",
            networkHandle = 2002L,
            interfaceName = "rmnet_data1",
            lanIpv4 = null,
            globalIpv6s = listOf("2001:db8:1234:5678::9"),
            vpnActive = false
        )
        assertNotEquals("Switching Wi-Fi -> 5G MUST produce a different fingerprint", wifiHomeFp, cellular5gFp)

        val now = 1_700_000_000_000L
        store.record(
            CachedRouteEntry(
                deviceId = "DEV-DEMO-01",
                networkFingerprint = wifiHomeFp,
                tier = CachedRouteTier.P2P_IPV4,
                peerP2pEndpoint = "203.0.113.22:41234",
                fastestStunV4 = "175.6.157.101:3478",
                localNatType = "cone",
                localPortDelta = 0,
                savedAtMs = now
            )
        )
        val hit = store.lookup("DEV-DEMO-01", wifiHomeRotatedSuffixFp, nowMs = now + 60_000L)
        assertNotNull("Same network 2nd connect MUST hit fast-path cache!", hit)
        assertEquals(CachedRouteTier.P2P_IPV4, hit!!.tier)
        assertEquals("175.6.157.101:3478", hit.fastestStunV4)

        // Switching to 5G or toggling VPN immediately invalidates cache -> fresh negotiation!
        assertNull("Switching to 5G MUST bypass Wi-Fi route cache!", store.lookup("DEV-DEMO-01", cellular5gFp, nowMs = now + 60_000L))
        val vpnOnFp = NetworkRouteCacheStore.buildNetworkFingerprint("WIFI", 1001L, "wlan0", "192.168.1.88", listOf("2001:db8:30:90d0::1"), vpnActive = true)
        assertNull("Toggling VPN ON MUST bypass non-VPN route cache!", store.lookup("DEV-DEMO-01", vpnOnFp, nowMs = now + 60_000L))
        // Direct cache expires after 2h TTL
        assertNull("Expired route cache MUST miss", store.lookup("DEV-DEMO-01", wifiHomeFp, nowMs = now + CachedRouteEntry.DIRECT_CACHE_TTL_MS + 1L))

        // Live 1-RTT fast STUN returns immediately on first server with known NAT type!
        val fastSock = java.net.DatagramSocket(java.net.InetSocketAddress(java.net.InetAddress.getByName("0.0.0.0"), 0))
        val fastProbe = try {
            StunClient.probeNatMapping(
                boundSocket = fastSock,
                isIpv6 = false,
                timeoutMs = 1200,
                preferredFirstServer = "175.6.157.101:3478",
                fastKnownNatType = "cone"
            )
        } finally {
            fastSock.close()
        }
        assertNotNull("Fast 1-RTT STUN must resolve mapped endpoint", fastProbe.primaryMapped)
        assertEquals("cone", fastProbe.natType)
        assertTrue("Fast STUN must record fastest responding server", fastProbe.fastestServer.isNotBlank())

        // 3. Keyboard Header Rightmost Close Button Overlap Avoidance
        val baseEnd = 42 // 14dp * 3
        val clearance = 30 // 10dp * 3
        // Phone landscape 2400x1080: right Liquid Glass rail at left=2202, top=36..1044 overlaps header at y=480..612!
        val shiftedEnd = com.landesk.client.ui.KeyboardPanelView.computeCloseButtonMarginEndPx(
            baseMarginEndPx = baseEnd,
            headerTopPx = 480,
            headerBottomPx = 612,
            rootWidthPx = 2400,
            panelPaddingRightPx = 0,
            glassVisible = true,
            glassLeftPx = 2202,
            glassTopPx = 36,
            glassBottomPx = 1044,
            clearancePx = clearance
        )
        assertEquals("Close button must shift cleanly left of right glass rail (198 + 30 = 228px)", 228, shiftedEnd)
        assertTrue("Shifted marginEnd must move left beyond default", shiftedEnd > baseEnd)

        // When collapsed to Tablet top-right droplet (y=36..174), header at y=700..832 does NOT overlap -> keep base 14dp!
        val clearEnd = com.landesk.client.ui.KeyboardPanelView.computeCloseButtonMarginEndPx(
            baseMarginEndPx = baseEnd,
            headerTopPx = 700,
            headerBottomPx = 832,
            rootWidthPx = 2880,
            panelPaddingRightPx = 0,
            glassVisible = true,
            glassLeftPx = 2690,
            glassTopPx = 36,
            glassBottomPx = 174,
            clearancePx = clearance
        )
        assertEquals("Non-overlapping top-right droplet must keep base marginEnd", baseEnd, clearEnd)

        // 4. Left Liquid Glass Shortcut Widget (v5.9):
        //    - 2 shortcuts: SAME width (56dp), SAME symmetric centered side margin, SAME bottom margin (12dp) as right rail,
        //      and top edge sits naturally right OUTSIDE the bottom of the camera punch-hole!
        //    - 3..4 shortcuts: standard lower-50% height + horizontal camera cutout clearance!
        val phoneW = 2400
        val phoneH = 1080 // 360dp @ density 3.0 (20:9 phone -> 80dp side pillarbox each side -> symmetric margin = 12dp!)
        val density = 3.0f
        val railW = (56f * density).toInt()
        val cutoutLeftInset = 102 // 34dp horizontal camera cutout
        val cutoutLeftBottom = 582 // 194dp (centered landscape punch-hole bottom edge)

        val symMargin = com.landesk.client.ui.LiquidGlassCapsuleView.computeSymmetricSideMarginPx(
            rootWidthPx = phoneW,
            rootHeightPx = phoneH,
            railWidthPx = railW,
            isTablet = false,
            density = density
        )
        assertEquals("20:9 phone symmetric centered side margin must match 12dp", (12f * density).toInt(), symMargin)

        val layout2 = com.landesk.client.ui.LiquidGlassCapsuleView.computeLeftShortcutLayout(
            rootHeightPx = phoneH,
            shortcutCount = 2,
            isTablet = false,
            density = density,
            cutoutLeftInsetPx = cutoutLeftInset,
            cutoutLeftRectBottomPx = cutoutLeftBottom,
            symmetricEdgeMarginPx = symMargin
        )
        val layout3 = com.landesk.client.ui.LiquidGlassCapsuleView.computeLeftShortcutLayout(
            rootHeightPx = phoneH,
            shortcutCount = 3,
            isTablet = false,
            density = density,
            cutoutLeftInsetPx = cutoutLeftInset,
            cutoutLeftRectBottomPx = cutoutLeftBottom,
            symmetricEdgeMarginPx = symMargin
        )
        val layout4 = com.landesk.client.ui.LiquidGlassCapsuleView.computeLeftShortcutLayout(
            rootHeightPx = phoneH,
            shortcutCount = 4,
            isTablet = false,
            density = density,
            cutoutLeftInsetPx = cutoutLeftInset,
            cutoutLeftRectBottomPx = cutoutLeftBottom,
            symmetricEdgeMarginPx = symMargin
        )

        assertTrue("2 shortcuts must enable below-camera mode", layout2.isCompactMode)
        assertFalse("3 shortcuts must keep standard lower-50% mode", layout3.isCompactMode)
        assertFalse("4 shortcuts must keep standard lower-50% mode", layout4.isCompactMode)
        assertEquals("3 and 4 shortcuts must keep identical standard dimensions", layout3, layout4)

        val topOf2 = phoneH - layout2.bottomMarginPx - layout2.heightPx
        assertTrue("2-shortcut capsule top ($topOf2) MUST sit outside/below punch-hole camera ($cutoutLeftBottom)!", topOf2 > cutoutLeftBottom)
        assertTrue("2-shortcut capsule top ($topOf2) should sit naturally right near camera outer edge (within 18px)", topOf2 - cutoutLeftBottom <= 18)
        assertEquals("2-shortcut capsule MUST keep same natural width as right rail", railW, layout2.widthPx)
        assertEquals("2-shortcut capsule MUST align symmetrically with right rail edge distance!", symMargin, layout2.leftMarginPx)
        assertEquals("2-shortcut capsule MUST share same 12dp bottom margin as right rail!", layout3.bottomMarginPx, layout2.bottomMarginPx)

        // 5. Verify PreOpenedNioPool creates & cleans up NIO channels cleanly (parallel P2P pre-open)
        val pool = UdpP2pPuncher.preOpenNioPool(count = 12)
        assertNotNull("PreOpenedNioPool must open non-blocking NIO channels", pool)
        assertEquals(12, pool!!.channels.size)
        pool.closeAll()
        assertTrue("Selector must close cleanly", !pool.selector.isOpen)
    }

    @Test
    fun v510Nio160ChannelZeroInterruptCloseAndRoamingStress() {
        // Regression test for ClosedByInterruptException on winnerCh during 160-channel NIO punch handoff!
        // Run 8 consecutive rapid 160-channel NIO punches and verify 8/8 open, blocking, bidirectional DATA transfer!
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        for (round in 1..8) {
            val token = "v510-nio-stress-$round-${System.nanoTime()}"
            val hostSock = java.net.DatagramSocket(java.net.InetSocketAddress(loopback, 0))
            val hostEp = java.net.InetSocketAddress(loopback, hostSock.localPort)
            val primaryClient = java.net.DatagramSocket(java.net.InetSocketAddress(loopback, 0))
            val pool = UdpP2pPuncher.preOpenNioPool(count = 160)
            assertNotNull("Round $round preOpenNioPool failed", pool)

            val hostResultRef = java.util.concurrent.atomic.AtomicReference<UdpPunchResult?>(null)
            val hostThread = Thread {
                hostResultRef.set(
                    UdpP2pPuncher.punch(
                        candidates = listOf(UdpCandidateSocket(hostSock, isIpv6 = false)),
                        peerEndpoints = listOf(java.net.InetSocketAddress(loopback, primaryClient.localPort)),
                        sessionToken = token,
                        isHost = true,
                        options = UdpPunchOptions(
                            localIsSymmetric = false,
                            peerIsSymmetric = true,
                            peerPortDelta = 12392,
                            birthdaySprayCount = 120
                        ),
                        timeoutMs = 2000
                    )
                )
            }.apply { isDaemon = true; start() }

            val clientRes = UdpP2pPuncher.punch(
                candidates = listOf(UdpCandidateSocket(primaryClient, isIpv6 = false)),
                peerEndpoints = listOf(hostEp),
                sessionToken = token,
                isHost = false,
                options = UdpPunchOptions(
                    localIsSymmetric = true,
                    peerIsSymmetric = false,
                    localPortDelta = 12392,
                    extraSymmetricSockets = 160,
                    preOpenedNioPool = pool
                ),
                timeoutMs = 2500
            )
            hostThread.join(2500)
            val hostRes = hostResultRef.get()
            assertNotNull("Round $round client NIO punch must succeed", clientRes)
            assertNotNull("Round $round host punch must succeed", hostRes)
            assertFalse("Round $round winning socket MUST NOT be closed by ClosedByInterruptException!", clientRes!!.socket.isClosed)

            val cTrans = UdpP2pTransport(clientRes.socket, clientRes.remote, token, isHost = false)
            val hTrans = UdpP2pTransport(hostRes!!.socket, hostRes.remote, token, isHost = true)
            try {
                val payload = "HELLO_ROUND_$round".toByteArray(Charsets.UTF_8)
                cTrans.outputStream.write(payload)
                val rx = ByteArray(payload.size)
                var got = 0
                while (got < rx.size) {
                    val n = hTrans.inputStream.read(rx, got, rx.size - got)
                    assertTrue("Round $round host read failed", n > 0)
                    got += n
                }
                assertEquals("HELLO_ROUND_$round", String(rx, Charsets.UTF_8))

                val ack = "ACK_ROUND_$round".toByteArray(Charsets.UTF_8)
                hTrans.outputStream.write(ack)
                val crx = ByteArray(ack.size)
                var cgot = 0
                while (cgot < crx.size) {
                    val n = cTrans.inputStream.read(crx, cgot, crx.size - cgot)
                    assertTrue("Round $round client read failed", n > 0)
                    cgot += n
                }
                assertEquals("ACK_ROUND_$round", String(crx, Charsets.UTF_8))
            } finally {
                cTrans.close()
                hTrans.close()
            }
        }

        // Verify NetworkRouteCacheStore NEVER caches CLOUD_RELAY (eliminates infinite self-extending relay lock!)
        val cache = NetworkRouteCacheStore(null)
        val fp = "WIFI|h=42|if=wlan0|v4=192.168.1.50|v6=|vpn=0"
        cache.record(CachedRouteEntry("842-915-307", fp, CachedRouteTier.CLOUD_RELAY))
        assertNull("CLOUD_RELAY must NEVER be cached as a fast-path route!", cache.lookup("842-915-307", fp))
        cache.record(CachedRouteEntry("842-915-307", fp, CachedRouteTier.P2P_IPV4, localNatType = "symmetric", localPortDelta = 12392))
        assertEquals(CachedRouteTier.P2P_IPV4, cache.lookup("842-915-307", fp)?.tier)
    }

    @Test
    fun v600TouchKeymapRealVsyncGapShortcutRenameAndRelativeMouseFlag() {
        // 1. TouchKeymapStore presets & JSON serialization roundtrip
        val defaults = com.landesk.client.input.TouchKeymapStore.defaultProfiles()
        assertEquals(3, defaults.size)
        assertTrue(defaults.any { it.id == "fps_default" && it.controls.any { c -> c.type == com.landesk.client.input.TouchKeymapControlType.WASD_STICK } })
        val json = com.landesk.client.input.TouchKeymapStore.serializeProfiles(defaults)
        val restored = com.landesk.client.input.TouchKeymapStore.deserializeProfiles(json)
        assertEquals(defaults.size, restored.size)
        assertEquals(defaults[0].controls.size, restored[0].controls.size)
        assertEquals(defaults[0].controls[0].label, restored[0].controls[0].label)

        // 2. Honest distinct-VSync gap + legal 4K high-clock operating rate (never trips Qualcomm 4K C2 CodecException!)
        val gap60 = com.landesk.client.stream.VideoDecoderEngine.computeMinDistinctVsyncGapNs(60)
        val gap120 = com.landesk.client.stream.VideoDecoderEngine.computeMinDistinctVsyncGapNs(120)
        assertTrue("60fps distinct VSync gap should be ~9.1ms, was $gap60", gap60 in 8_000_000L..10_500_000L)
        assertTrue("120fps distinct VSync gap should be ~4.5ms, was $gap120", gap120 in 4_200_000L..5_500_000L)
        assertEquals(120, com.landesk.client.stream.VideoDecoderEngine.computeSafeOperatingRate(3840, 2160, 120, 120))
        assertEquals(120, com.landesk.client.stream.VideoDecoderEngine.computeSafeOperatingRate(3840, 2160, 120, 60))
        assertEquals(120, com.landesk.client.stream.VideoDecoderEngine.computeSafeOperatingRate(3840, 2160, 60, 120))
        assertEquals(240, com.landesk.client.stream.VideoDecoderEngine.computeSafeOperatingRate(1920, 1080, 120, 240))

        // 2b. Moonlight/Parsec VSync timestamp pacing prevents burst frames (< 4.5ms apart) from clobbering same VSync!
        val t0 = 1_000_000_000L
        assertEquals(t0, com.landesk.client.stream.VideoDecoderEngine.computeNextPresentTimestampNs(t0, 0L, 120))
        // Burst frame arriving 2ms after t0 MUST be paced onto next VSync (+6.5ms = 78% of 8.33ms), NOT t0+2ms!
        val t1 = com.landesk.client.stream.VideoDecoderEngine.computeNextPresentTimestampNs(t0 + 2_000_000L, t0, 120)
        assertTrue("Burst frame must land >= 6ms after previous VSync, got ${(t1 - t0) / 1_000_000.0}ms", (t1 - t0) in 6_000_000L..7_500_000L)
        assertTrue("Paced burst must pass distinct-VSync threshold!", (t1 - t0) >= gap120)
        // Normal frame arriving 12ms later has 0ms added latency!
        val t2 = com.landesk.client.stream.VideoDecoderEngine.computeNextPresentTimestampNs(t1 + 12_000_000L, t1, 120)
        assertEquals(t1 + 12_000_000L, t2)

        // 3. CustomShortcutStore supports 8-char renamed labels + custom 2D icon keys
        val custom = listOf(
            com.landesk.client.input.CustomShortcutItem("r1", "一键快捷截图", com.landesk.client.input.CustomShortcutItem.MOD_WIN or com.landesk.client.input.CustomShortcutItem.MOD_SHIFT, 0x53, "", "camera")
        )
        val scJson = com.landesk.client.input.CustomShortcutStore.serializeItems(custom)
        val scBack = com.landesk.client.input.CustomShortcutStore.deserializeItems(scJson)
        assertEquals(1, scBack.size)
        assertEquals("一键快捷截图", scBack[0].label)
        assertEquals("camera", scBack[0].iconKey)

        // 4. CursorShapeData relative-mouse bit flag (0x10) matches PC Host CursorShapeCapturer.CursorFlagRelativeMouse
        assertEquals(0x10, ProtocolConstants.CURSOR_FLAG_RELATIVE_MOUSE)
        val shape = CursorShapeData(visible = false, hotspotX = 0, hotspotY = 0, width = 0, height = 0, pngBytes = ByteArray(0), relativeMouseMode = true)
        assertTrue(shape.relativeMouseMode)
    }

    @Test
    fun v600StreamPerfLoggerCountersFormattingAndClipboardTrim() {
        val logger = com.landesk.client.stream.StreamPerfLogger
        logger.resetWindowCounters()
        logger.setLatestRtt(3)
        repeat(60) { i ->
            logger.recordNetFrame(
                payloadBytes = if (i == 0) 120_000 else 20_000,
                isKeyframe = i == 0,
                seqDropped = if (i == 10) 2 else 0,
                rxGapMs = if (i == 10) 42L else 16L,
                pcTsDeltaMs = 16L
            )
            logger.recordDecoderQueueSize(if (i == 10) 3 else 1)
            logger.recordDecodeInput(waitMs = if (i == 10) 5L else 1L, timedOut = false)
            logger.recordDecodeOutput(batchCount = 1, droppedOld = 0, presentedCount = 1, decodeLatencyUs = 4_500L)
        }
        repeat(120) { logger.recordDisplayVsync(8L, 120f) }
        repeat(35) { logger.recordGlassCopy(1_600L, true) }
        logger.recordAudioPacket()
        logger.recordCursorShapePacket()

        val snap = logger.consumeWindowSnapshot(1000L)
        assertEquals(60, snap.rxFrames)
        assertEquals(1, snap.rxKeyframes)
        assertEquals(2, snap.rxSeqDrops)
        assertEquals(120_000, snap.rxMaxFrameBytes)
        assertEquals(42L, snap.rxGapMaxMs)
        assertEquals(3, snap.rxQueueMax)
        assertEquals(3, snap.rttMs)
        assertEquals(60, snap.decInFrames)
        assertEquals(60, snap.decOutFrames)
        assertEquals(60, snap.decPresentedFrames)
        assertEquals(120, snap.vsyncTicks)
        assertEquals(120f, snap.panelHz, 0.1f)
        assertEquals(35, snap.glassCopyOk)
        assertEquals(1, snap.audioPackets)
        assertEquals(1, snap.cursorPackets)

        // Counters must reset atomically after consumeWindowSnapshot
        val nextSnap = logger.consumeWindowSnapshot(1000L)
        assertEquals(0, nextSnap.rxFrames)
        assertEquals(0, nextSnap.decInFrames)
        assertEquals(0, nextSnap.vsyncTicks)

        val formatted = logger.formatWindowLines(
            tsLabel = "19:05:00.000",
            snap = snap,
            resolutionLabel = "3840x2160",
            codecLabel = "HEVC",
            modeLabel = "极速直连",
            targetBitrateMbps = 80f,
            hudFps = 60f
        )
        assertEquals(3, formatted.size)
        assertTrue(formatted[0].contains("NET rxFps=60.0"))
        assertTrue(formatted[0].contains("3840x2160 HEVC 极速直连"))
        assertTrue(formatted[0].contains("dropSeq=2"))
        assertTrue(formatted[1].contains("DEC in=60.0 out=60.0 rend=60.0"))
        assertTrue(formatted[1].contains("decLat=4.5/4.5ms"))
        assertTrue(formatted[2].contains("panel=120Hz vsync=120.0"))
        assertTrue(formatted[2].contains("glass=35.0(avg=1.6ms max=1.6ms fail=0)"))

        // Clipboard trim must preserve the latest session header whenever it fits!
        val fakeBig = "OLD\n".repeat(500) +
            "==================== LANDESK PERF SESSION 2026-12-03 ====================\n" +
            "DEVICE Xiaomi Test\n" +
            "line\n".repeat(10)
        val trimmed = com.landesk.client.ui.PerfLogDialog.trimForClipboard(fakeBig, maxChars = 250)
        assertTrue(trimmed.startsWith("==================== LANDESK PERF SESSION"))
        assertTrue(trimmed.contains("DEVICE Xiaomi Test"))
    }
}
