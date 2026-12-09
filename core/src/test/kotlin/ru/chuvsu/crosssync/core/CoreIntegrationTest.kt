package ru.chuvsu.crosssync.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.chuvsu.crosssync.core.codec.CodecType
import ru.chuvsu.crosssync.core.codec.JsonCodec
import ru.chuvsu.crosssync.core.codec.ProtobufCodec
import ru.chuvsu.crosssync.core.crypto.IdentityManager
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.pairing.PairingTokenManager
import ru.chuvsu.crosssync.core.pairing.PairingTokenStatus
import ru.chuvsu.crosssync.core.pairing.QrPayload
import ru.chuvsu.crosssync.core.pairing.QrPayloadException
import ru.chuvsu.crosssync.core.session.DeviceSession
import ru.chuvsu.crosssync.core.session.SessionRegistry
import ru.chuvsu.crosssync.core.transport.Frame
import ru.chuvsu.crosssync.core.transport.FrameException
import ru.chuvsu.crosssync.core.transport.FrameIO
import ru.chuvsu.crosssync.core.transport.TlsClientTransport
import ru.chuvsu.crosssync.core.transport.TlsServerTransport
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.clipboardEvent
import ru.chuvsu.crosssync.protocol.envelope
import ru.chuvsu.crosssync.protocol.notificationEvent
import ru.chuvsu.crosssync.protocol.pairRequest
import ru.chuvsu.crosssync.protocol.pairResponse
import ru.chuvsu.crosssync.protocol.ping
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLHandshakeException

class CoreIntegrationTest {

    @Test
    fun `pairing token enforces single-use and 60s TTL`() {
        var nowMs = 1_700_000_000_000L
        val manager = PairingTokenManager(
            ttlMs = PairingTokenManager.DEFAULT_TTL_MS,
            clock = { nowMs },
        )

        val token1 = manager.issueToken()
        assertEquals(60_000L, token1.expiresAtMs - token1.issuedAtMs)
        assertEquals(PairingTokenStatus.VALID, manager.consume(token1.value))
        assertEquals(PairingTokenStatus.INVALID, manager.consume(token1.value))

        val token2 = manager.issueToken()
        nowMs += 60_001L
        assertEquals(PairingTokenStatus.EXPIRED, manager.consume(token2.value))
        assertEquals(0, manager.activeTokenCount())

        val token3 = manager.issueToken()
        val token4 = manager.issueToken(invalidatePrevious = true)
        assertEquals(PairingTokenStatus.INVALID, manager.consume(token3.value))
        assertEquals(PairingTokenStatus.VALID, manager.consume(token4.value))
    }

    @Test
    fun `qr payload serializes round-trip and validates fields`() {
        val server = IdentityManager.generateInMemory(commonName = "Desktop Hub")
        val payload = QrPayload(
            host = "192.168.1.42",
            port = 51820,
            serverDeviceId = server.deviceId,
            token = "abc123token",
            serverName = "Workstation",
            expiresAtMs = 1_700_000_060_000L,
        )

        val parsed = QrPayload.fromQrString(payload.toQrString())
        assertEquals(payload, parsed)

        assertThrows(QrPayloadException::class.java) {
            QrPayload.fromQrString("""{"v":2,"host":"127.0.0.1","port":51820,"device_id":"${server.deviceId}","token":"x"}""")
        }
        assertThrows(QrPayloadException::class.java) {
            QrPayload.fromQrString("""{"v":1,"host":"127.0.0.1","port":51820,"device_id":"not-a-sha256","token":"x"}""")
        }
    }

    @Test
    fun `frame IO supports mixed codecs, EOF, truncated frames, and payload limit`() {
        val msg1 = envelope {
            messageId = "m1"
            ping = ping { sentAtNs = 100L }
        }
        val msg2 = envelope {
            messageId = "m2"
            clipboard = clipboardEvent {
                text = "hello"
                contentHash = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
            }
        }

        val out = ByteArrayOutputStream()
        FrameIO.writeFrame(out, msg1, ProtobufCodec)
        FrameIO.writeFrame(out, msg2, JsonCodec)

        val input = ByteArrayInputStream(out.toByteArray())
        val f1 = FrameIO.readFrame(input)
        val f2 = FrameIO.readFrame(input)
        val eof = FrameIO.readFrame(input)

        assertEquals(Frame(CodecType.PROTOBUF, msg1), f1)
        assertEquals(Frame(CodecType.JSON, msg2), f2)
        assertNull(eof)

        val truncated = out.toByteArray().copyOf(FrameIO.HEADER_SIZE + 1)
        assertThrows(EOFException::class.java) {
            FrameIO.readFrame(ByteArrayInputStream(truncated))
        }

        assertThrows(FrameException::class.java) {
            FrameIO.writeFrame(ByteArrayOutputStream(), msg2, JsonCodec, maxPayloadBytes = 8)
        }
    }

    @Test
    fun `multi-client mTLS pairing, mixed-codec messaging, reconnect, and MITM rejection on localhost`() = runBlocking {
        withTimeout(15_000L) {
            val serverIdentity = IdentityManager.generateInMemory(commonName = "Desktop Server")
            val phoneAIdentity = IdentityManager.generateInMemory(commonName = "Phone A")
            val phoneBIdentity = IdentityManager.generateInMemory(commonName = "Phone B")
            val strangerIdentity = IdentityManager.generateInMemory(commonName = "Stranger")

            val tokenManager = PairingTokenManager()
            val trustedDevices = ConcurrentHashMap<String, String>() // deviceId -> deviceName
            val registry = SessionRegistry()
            val receivedByServer = Channel<Pair<String, Frame>>(capacity = Channel.UNLIMITED)
            val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val server = TlsServerTransport(
                identity = serverIdentity,
                port = 0,
                bindAddress = InetAddress.getLoopbackAddress(),
            )

            try {
                server.start(serverScope) { conn ->
                    val peerId = conn.peerDeviceId
                    var deviceName = trustedDevices[peerId]

                    // Пост-хендшейк проверка доверия: неизвестное устройство обязано пройти сопряжение по токену
                    if (deviceName == null) {
                        val firstFrame = conn.receive() ?: return@start
                        val req = if (firstFrame.envelope.hasPairRequest()) firstFrame.envelope.pairRequest else null
                        val status = if (req != null) tokenManager.consume(req.oneTimeToken) else PairingTokenStatus.INVALID

                        if (status != PairingTokenStatus.VALID || req == null) {
                            conn.send(
                                envelope {
                                    messageId = "pair-reject"
                                    originDeviceId = serverIdentity.deviceId
                                    pairResponse = pairResponse {
                                        accepted = false
                                        reason = status.name
                                    }
                                },
                                codec = FrameIO.codecFor(firstFrame.codecType),
                            )
                            return@start
                        }

                        deviceName = req.deviceName.ifBlank { "Unnamed Android" }
                        trustedDevices[peerId] = deviceName
                        conn.send(
                            envelope {
                                messageId = "pair-ok"
                                originDeviceId = serverIdentity.deviceId
                                pairResponse = pairResponse {
                                    accepted = true
                                    reason = "OK"
                                }
                            },
                            codec = FrameIO.codecFor(firstFrame.codecType),
                        )
                    }

                    registry.register(
                        DeviceSession(
                            deviceId = peerId,
                            deviceName = deviceName,
                            connection = conn,
                        )
                    )
                    try {
                        while (true) {
                            val frame = conn.receive() ?: break
                            receivedByServer.send(peerId to frame)
                        }
                    } finally {
                        registry.unregister(peerId, conn)
                    }
                }

                val port = server.boundPort
                assertTrue(port > 0)

                // 1. Сопряжение Phone A через QR-код (Protobuf)
                val tokenA = tokenManager.issueToken()
                val qrA = QrPayload(
                    host = "127.0.0.1",
                    port = port,
                    serverDeviceId = serverIdentity.deviceId,
                    token = tokenA.value,
                    serverName = "Desktop Server",
                    expiresAtMs = tokenA.expiresAtMs,
                )
                val parsedQrA = QrPayload.fromQrString(qrA.toQrString())

                val clientA = TlsClientTransport(
                    identity = phoneAIdentity,
                    trustPolicy = PeerTrustPolicy.pinnedDevice(parsedQrA.serverDeviceId),
                )
                val connA = clientA.connect(parsedQrA.host, parsedQrA.port)
                assertEquals(serverIdentity.deviceId, connA.peerDeviceId)

                connA.send(
                    envelope {
                        messageId = "pair-a"
                        originDeviceId = phoneAIdentity.deviceId
                        pairRequest = pairRequest {
                            oneTimeToken = parsedQrA.token
                            deviceName = "Pixel 8"
                        }
                    },
                    codec = ProtobufCodec,
                )
                val respA = connA.receive()
                assertNotNull(respA)
                assertEquals(CodecType.PROTOBUF, respA!!.codecType)
                assertTrue(respA.envelope.pairResponse.accepted)

                // 2. Попытка чужака переиспользовать уже сожжённый токен Phone A -> отказ
                val strangerClient = TlsClientTransport(
                    identity = strangerIdentity,
                    trustPolicy = PeerTrustPolicy.pinnedDevice(serverIdentity.deviceId),
                )
                strangerClient.connect("127.0.0.1", port).use { strangerConn ->
                    strangerConn.send(
                        envelope {
                            messageId = "pair-replay"
                            originDeviceId = strangerIdentity.deviceId
                            pairRequest = pairRequest {
                                oneTimeToken = parsedQrA.token
                                deviceName = "Attacker"
                            }
                        },
                        codec = ProtobufCodec,
                    )
                    val rejectFrame = strangerConn.receive()
                    assertNotNull(rejectFrame)
                    assertFalse(rejectFrame!!.envelope.pairResponse.accepted)
                    assertEquals(PairingTokenStatus.INVALID.name, rejectFrame.envelope.pairResponse.reason)
                }
                assertFalse(trustedDevices.containsKey(strangerIdentity.deviceId))

                // 3. Сопряжение Phone B вторым токеном (JSON baseline) одновременно с активным Phone A
                val tokenB = tokenManager.issueToken()
                val clientB = TlsClientTransport(
                    identity = phoneBIdentity,
                    trustPolicy = PeerTrustPolicy.pinnedDevice(serverIdentity.deviceId),
                )
                val connB = clientB.connect("127.0.0.1", port)
                connB.send(
                    envelope {
                        messageId = "pair-b"
                        originDeviceId = phoneBIdentity.deviceId
                        pairRequest = pairRequest {
                            oneTimeToken = tokenB.value
                            deviceName = "Galaxy S24"
                        }
                    },
                    codec = JsonCodec,
                )
                val respB = connB.receive()
                assertNotNull(respB)
                assertEquals(CodecType.JSON, respB!!.codecType)
                assertTrue(respB.envelope.pairResponse.accepted)

                // 4. Параллельный обмен событиями от двух телефонов (Protobuf + JSON)
                val notifFromA = envelope {
                    messageId = "notif-1"
                    timestampMs = 1_733_650_000_000L
                    originDeviceId = phoneAIdentity.deviceId
                    notification = notificationEvent {
                        notificationId = 77
                        packageName = "org.telegram.messenger"
                        appName = "Telegram"
                        title = "Чат"
                        text = "Проверка двух устройств"
                    }
                }
                val clipFromB = envelope {
                    messageId = "clip-1"
                    timestampMs = 1_733_650_000_500L
                    originDeviceId = phoneBIdentity.deviceId
                    clipboard = clipboardEvent {
                        text = "CrossSync clipboard"
                        contentHash = "abcd1234"
                    }
                }

                connA.send(notifFromA, ProtobufCodec)
                connB.send(clipFromB, JsonCodec)

                val receivedMap = mutableMapOf<String, Frame>()
                repeat(2) {
                    val (senderId, frame) = receivedByServer.receive()
                    receivedMap[senderId] = frame
                }
                assertEquals(Frame(CodecType.PROTOBUF, notifFromA), receivedMap[phoneAIdentity.deviceId])
                assertEquals(Frame(CodecType.JSON, clipFromB), receivedMap[phoneBIdentity.deviceId])
                assertEquals(2, registry.size())

                // 5. Broadcast от сервера на все телефоны, кроме источника (exclude Phone A -> получает только Phone B)
                val pcClipboard = envelope {
                    messageId = "pc-clip-1"
                    originDeviceId = serverIdentity.deviceId
                    clipboard = clipboardEvent {
                        text = "From Desktop"
                        contentHash = "feedface"
                    }
                }
                val failures = registry.broadcast(pcClipboard, ProtobufCodec, excludeDeviceId = phoneAIdentity.deviceId)
                assertTrue(failures.isEmpty())
                val deliveredToB = connB.receive()
                assertEquals(Frame(CodecType.PROTOBUF, pcClipboard), deliveredToB)

                // 6. Переподключение доверенного Phone A без повторного PairRequest
                connA.close()
                val connAReconnected = clientA.connect("127.0.0.1", port)
                val pingAfterReconnect = envelope {
                    messageId = "ping-reconnect"
                    originDeviceId = phoneAIdentity.deviceId
                    ping = ping { sentAtNs = 999_999L }
                }
                connAReconnected.send(pingAfterReconnect, ProtobufCodec)
                val (reconnectedSender, reconnectedFrame) = receivedByServer.receive()
                assertEquals(phoneAIdentity.deviceId, reconnectedSender)
                assertEquals(Frame(CodecType.PROTOBUF, pingAfterReconnect), reconnectedFrame)
                assertTrue(registry.contains(phoneAIdentity.deviceId))

                // 7. MITM-защита: клиент с пином на другого сервера отклоняется на TLS-хендшейке
                val wrongServerId = IdentityManager.generateInMemory(commonName = "Other Server").deviceId
                val mitmClient = TlsClientTransport(
                    identity = phoneAIdentity,
                    trustPolicy = PeerTrustPolicy.pinnedDevice(wrongServerId),
                )
                val handshakeFailed = CompletableDeferred<Throwable>()
                try {
                    mitmClient.connect("127.0.0.1", port).close()
                } catch (t: Throwable) {
                    handshakeFailed.complete(t)
                }
                assertTrue(handshakeFailed.isCompleted)
                assertTrue(
                    handshakeFailed.await() is SSLHandshakeException,
                    "Expected SSLHandshakeException on mismatched server pin"
                )

                connAReconnected.close()
                connB.close()
            } finally {
                registry.closeAll()
                server.close()
                serverScope.cancel()
            }
        }
    }
}