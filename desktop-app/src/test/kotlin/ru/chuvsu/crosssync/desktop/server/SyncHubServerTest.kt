package ru.chuvsu.crosssync.desktop.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.IdentityManager
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.pairing.PairingTokenManager
import ru.chuvsu.crosssync.core.transport.TlsClientTransport
import ru.chuvsu.crosssync.desktop.db.DesktopDatabase
import ru.chuvsu.crosssync.desktop.db.StoredNotification
import ru.chuvsu.crosssync.desktop.net.NetworkInterfaces
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.NotificationEvent
import ru.chuvsu.crosssync.protocol.PairRequest
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class SyncHubServerTest {

    @Test
    fun `network interfaces filter out loopback addresses`() {
        val addresses = NetworkInterfaces.getLocalIpv4Addresses()
        assertTrue(addresses.none { it.ip.startsWith("127.") || it.ip.startsWith("169.254.") })
        assertTrue(NetworkInterfaces.getHostDisplayName().isNotBlank())
    }

    @Test
    fun `untrusted device sending notification without pairing is blocked`() = runBlocking {
        withTimeout(15_000) {
            val serverIdentity = IdentityManager.generateInMemory(commonName = "Hub")
            val rogueIdentity = IdentityManager.generateInMemory(commonName = "Rogue")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            DesktopDatabase.openInMemory().use { db ->
                val received = CopyOnWriteArrayList<Pair<String, StoredNotification>>()
                val server = SyncHubServer(
                    identity = serverIdentity,
                    database = db,
                    port = 0,
                    bindAddress = InetAddress.getLoopbackAddress(),
                    onNotificationReceived = { devName, notif -> received += devName to notif },
                )

                server.use {
                    server.start(scope)
                    val port = awaitBoundPort(server)

                    val client = TlsClientTransport(
                        identity = rogueIdentity,
                        trustPolicy = PeerTrustPolicy.pinnedDevice(serverIdentity.deviceId),
                    )
                    client.connect("127.0.0.1", port).use { conn ->
                        conn.send(buildNotificationEnvelope(rogueIdentity, 1, "Telegram", "Spam", "Hi"))

                        val response = conn.receive()
                        assertNotNull(response)
                        assertEquals(Envelope.PayloadCase.PAIR_RESPONSE, response!!.envelope.payloadCase)
                        assertFalse(response.envelope.pairResponse.accepted)

                        // Сервер должен закрыть соединение сразу после отказа
                        val eof = runCatching { conn.receive() }.getOrNull()
                        assertEquals(null, eof)
                    }

                    assertFalse(db.isTrusted(rogueIdentity.deviceId))
                    assertTrue(db.getNotifications(includeRemoved = true).isEmpty())
                    assertTrue(received.isEmpty())
                    assertEquals(0, server.sessionRegistry.size())
                }
            }
            scope.cancel()
        }
    }

    @Test
    fun `two phones pair via one-time tokens, send notifications concurrently, and revoke disconnects immediately`() =
        runBlocking {
            withTimeout(20_000) {
                val serverIdentity = IdentityManager.generateInMemory(commonName = "Hub")
                val phone1 = IdentityManager.generateInMemory(commonName = "Pixel 8")
                val phone2 = IdentityManager.generateInMemory(commonName = "Samsung S24")
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

                DesktopDatabase.openInMemory().use { db ->
                    val callbacks = CopyOnWriteArrayList<Pair<String, StoredNotification>>()
                    val server = SyncHubServer(
                        identity = serverIdentity,
                        database = db,
                        port = 0,
                        bindAddress = InetAddress.getLoopbackAddress(),
                        onNotificationReceived = { devName, notif -> callbacks += devName to notif },
                    )

                    server.use {
                        server.start(scope)
                        val port = awaitBoundPort(server)

                        val client1 = TlsClientTransport(phone1, PeerTrustPolicy.pinnedDevice(serverIdentity.deviceId))
                        val client2 = TlsClientTransport(phone2, PeerTrustPolicy.pinnedDevice(serverIdentity.deviceId))

                        // 1. Сопряжение телефона 1
                        val offer1 = server.createPairingOffer("127.0.0.1")
                        val conn1 = client1.connect("127.0.0.1", port)
                        conn1.send(buildPairEnvelope(phone1, offer1.token.value, "Pixel 8"))
                        val pairResp1 = conn1.receive()
                        assertNotNull(pairResp1)
                        assertTrue(pairResp1!!.envelope.pairResponse.accepted)

                        // 2. Попытка повторного использования того же токена телефоном 2 -> отказ
                        client2.connect("127.0.0.1", port).use { rejectedConn ->
                            rejectedConn.send(buildPairEnvelope(phone2, offer1.token.value, "Samsung S24"))
                            val resp = rejectedConn.receive()
                            assertNotNull(resp)
                            assertFalse(resp!!.envelope.pairResponse.accepted)
                        }
                        assertFalse(db.isTrusted(phone2.deviceId))

                        // 3. Сопряжение телефона 2 по новому токену (2+ клиента одновременно онлайн)
                        val offer2 = server.createPairingOffer("127.0.0.1")
                        val conn2 = client2.connect("127.0.0.1", port)
                        conn2.send(buildPairEnvelope(phone2, offer2.token.value, "Samsung S24"))
                        val pairResp2 = conn2.receive()
                        assertNotNull(pairResp2)
                        assertTrue(pairResp2!!.envelope.pairResponse.accepted)

                        awaitCondition { server.onlineDeviceIds.value == setOf(phone1.deviceId, phone2.deviceId) }

                        // 4. Оба телефона шлют уведомления с одинаковым notification_id = 100
                        conn1.send(buildNotificationEnvelope(phone1, 100, "Telegram", "Иван", "С первого телефона"))
                        conn2.send(buildNotificationEnvelope(phone2, 100, "WhatsApp", "Анна", "Со второго телефона"))

                        awaitCondition { server.notifications.value.size == 2 && callbacks.size == 2 }
                        assertEquals(setOf("Pixel 8", "Samsung S24"), callbacks.map { it.first }.toSet())

                        // 5. Отзыв доступа у телефона 1 -> разрыв сессии + удаление из БД и уведомлений
                        assertTrue(server.revokeDevice(phone1.deviceId))
                        awaitCondition { server.onlineDeviceIds.value == setOf(phone2.deviceId) }
                        assertFalse(db.isTrusted(phone1.deviceId))
                        assertEquals(1, server.notifications.value.size)
                        assertEquals(phone2.deviceId, server.notifications.value.first().deviceId)

                        // Соединение телефона 1 должно закрыться
                        val afterRevoke = runCatching { conn1.receive() }.getOrNull()
                        assertEquals(null, afterRevoke)
                        conn1.close()

                        // Повторное подключение отозванного телефона без токена блокируется
                        client1.connect("127.0.0.1", port).use { retryConn ->
                            retryConn.send(buildNotificationEnvelope(phone1, 101, "Mail", "Retry", "Blocked"))
                            val resp = retryConn.receive()
                            assertNotNull(resp)
                            assertFalse(resp!!.envelope.pairResponse.accepted)
                        }

                        conn2.close()
                    }
                }
                scope.cancel()
            }
        }

    @Test
    fun `expired pairing token is rejected`() = runBlocking {
        withTimeout(15_000) {
            var fakeNow = 100_000L
            val tokenManager = PairingTokenManager(ttlMs = 60_000L, clock = { fakeNow })
            val serverIdentity = IdentityManager.generateInMemory(commonName = "Hub")
            val phone = IdentityManager.generateInMemory(commonName = "Phone")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            DesktopDatabase.openInMemory().use { db ->
                val server = SyncHubServer(
                    identity = serverIdentity,
                    database = db,
                    port = 0,
                    bindAddress = InetAddress.getLoopbackAddress(),
                    tokenManager = tokenManager,
                )
                server.use {
                    server.start(scope)
                    val port = awaitBoundPort(server)
                    val offer = server.createPairingOffer("127.0.0.1")

                    // Проходит 61 секунда
                    fakeNow += 61_000L

                    val client = TlsClientTransport(phone, PeerTrustPolicy.pinnedDevice(serverIdentity.deviceId))
                    client.connect("127.0.0.1", port).use { conn ->
                        conn.send(buildPairEnvelope(phone, offer.token.value, "Late Phone"))
                        val resp = conn.receive()
                        assertNotNull(resp)
                        assertFalse(resp!!.envelope.pairResponse.accepted)
                        assertTrue(resp.envelope.pairResponse.reason.contains("expired", ignoreCase = true))
                    }
                    assertFalse(db.isTrusted(phone.deviceId))
                }
            }
            scope.cancel()
        }
    }

    private suspend fun awaitBoundPort(server: SyncHubServer): Int {
        repeat(100) {
            val port = server.boundPort
            if (port > 0) return port
            delay(20)
        }
        error("Server did not bind a port in time")
    }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        repeat(150) {
            if (condition()) return
            delay(20)
        }
        error("Condition was not met within timeout")
    }

    private fun buildPairEnvelope(identity: DeviceIdentity, token: String, name: String): Envelope =
        Envelope.newBuilder()
            .setMessageId(UUID.randomUUID().toString())
            .setTimestampMs(System.currentTimeMillis())
            .setOriginDeviceId(identity.deviceId)
            .setPairRequest(
                PairRequest.newBuilder()
                    .setOneTimeToken(token)
                    .setDeviceName(name)
                    .build(),
            )
            .build()

    private fun buildNotificationEnvelope(
        identity: DeviceIdentity,
        notificationId: Int,
        appName: String,
        title: String,
        text: String,
        isRemoved: Boolean = false,
    ): Envelope =
        Envelope.newBuilder()
            .setMessageId(UUID.randomUUID().toString())
            .setTimestampMs(System.currentTimeMillis())
            .setOriginDeviceId(identity.deviceId)
            .setNotification(
                NotificationEvent.newBuilder()
                    .setNotificationId(notificationId)
                    .setPackageName("com.example.${appName.lowercase()}")
                    .setAppName(appName)
                    .setTitle(title)
                    .setText(text)
                    .setIsRemoved(isRemoved)
                    .build(),
            )
            .build()
}