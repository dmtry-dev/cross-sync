package ru.chuvsu.crosssync.desktop.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.chuvsu.crosssync.core.transport.FrameIO
import ru.chuvsu.crosssync.core.codec.MessageCodec
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.pairing.PairingToken
import ru.chuvsu.crosssync.core.pairing.PairingTokenManager
import ru.chuvsu.crosssync.core.pairing.PairingTokenStatus
import ru.chuvsu.crosssync.core.pairing.QrPayload
import ru.chuvsu.crosssync.core.session.DeviceSession
import ru.chuvsu.crosssync.core.session.SessionRegistry
import ru.chuvsu.crosssync.core.transport.Frame
import ru.chuvsu.crosssync.core.transport.PeerConnection
import ru.chuvsu.crosssync.core.transport.TlsServerTransport
import ru.chuvsu.crosssync.core.transport.TransportDefaults
import ru.chuvsu.crosssync.desktop.db.DesktopDatabase
import ru.chuvsu.crosssync.desktop.db.StoredNotification
import ru.chuvsu.crosssync.desktop.db.TrustedDeviceRecord
import ru.chuvsu.crosssync.desktop.net.NetworkInterfaces
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.NotificationEvent
import ru.chuvsu.crosssync.protocol.PairRequest
import ru.chuvsu.crosssync.protocol.PairResponse
import ru.chuvsu.crosssync.protocol.Ping
import java.io.Closeable
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.UUID

data class PairingOffer(
    val qrPayload: QrPayload,
    val token: PairingToken,
)

/**
 * Центральный сервер-хаб («звезда») для :desktop-app.
 * Принимает 2+ клиентов по TLS 1.3 mTLS, проверяет доверие/токен сопряжения,
 * сохраняет уведомления в SQLite и предоставляет реактивное состояние для UI.
 */
class SyncHubServer(
    val identity: DeviceIdentity,
    private val database: DesktopDatabase,
    private val port: Int = TransportDefaults.DEFAULT_PORT,
    private val bindAddress: InetAddress? = null,
    private val tokenManager: PairingTokenManager = PairingTokenManager(),
    val sessionRegistry: SessionRegistry = SessionRegistry(),
    private val pairingAuthTimeoutMs: Long = DEFAULT_PAIRING_AUTH_TIMEOUT_MS,
    val serverName: String = NetworkInterfaces.getHostDisplayName(),
    private val onNotificationReceived: (deviceName: String, notification: StoredNotification) -> Unit = { _, _ -> },
    private val onServerError: (Throwable) -> Unit = {},
) : Closeable {

    private var transport: TlsServerTransport? = null
    private var serverJob: Job? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _trustedDevices = MutableStateFlow<List<TrustedDeviceRecord>>(emptyList())
    val trustedDevices: StateFlow<List<TrustedDeviceRecord>> = _trustedDevices.asStateFlow()

    private val _onlineDeviceIds = MutableStateFlow<Set<String>>(emptySet())
    val onlineDeviceIds: StateFlow<Set<String>> = _onlineDeviceIds.asStateFlow()

    private val _notifications = MutableStateFlow<List<StoredNotification>>(emptyList())
    val notifications: StateFlow<List<StoredNotification>> = _notifications.asStateFlow()

    val boundPort: Int
        get() = transport?.boundPort ?: -1

    init {
        refreshTrustedDevices()
        refreshNotifications()
    }

    @Synchronized
    fun start(scope: CoroutineScope): Job {
        if (_isRunning.value) {
            return serverJob ?: error("Server is marked running without an active job")
        }

        val tlsTransport = TlsServerTransport(
            identity = identity,
            port = port,
            bindAddress = bindAddress,
            trustPolicy = PeerTrustPolicy.ACCEPT_FOR_POST_HANDSHAKE_AUTH,
            onHandshakeError = onServerError,
        )
        transport = tlsTransport

        val job = tlsTransport.start(scope) { connection ->
            handleConnection(connection)
        }
        serverJob = job
        _isRunning.value = true

        job.invokeOnCompletion {
            _isRunning.value = false
            _onlineDeviceIds.value = emptySet()
        }

        return job
    }

    /**
     * Выпускает одноразовый токен (60 с) и формирует QR-полезную нагрузку для подключения Android-клиента.
     */
    fun createPairingOffer(host: String): PairingOffer {
        val activePort = boundPort.takeIf { it > 0 } ?: port
        val token = tokenManager.issueToken(invalidatePrevious = true)
        val payload = QrPayload(
            host = host,
            port = activePort,
            serverDeviceId = identity.deviceId,
            token = token.value,
            serverName = serverName,
            expiresAtMs = token.expiresAtMs,
        )
        return PairingOffer(qrPayload = payload, token = token)
    }

    fun cancelActivePairingTokens() {
        tokenManager.revokeAll()
    }

    /**
     * Отзывает доверие устройству: удаляет запись из SQLite (каскадно с уведомлениями)
     * и немедленно закрывает его активную mTLS-сессию.
     */
    fun revokeDevice(deviceId: String): Boolean {
        val removedFromDb = database.revokeTrustedDevice(deviceId)
        val activeSession = sessionRegistry.get(deviceId)
        val unregistered = sessionRegistry.unregister(deviceId)
        activeSession?.connection?.close()

        refreshTrustedDevices()
        refreshOnlineDevices()
        refreshNotifications()
        return removedFromDb || unregistered
    }

    fun clearNotifications(deviceId: String? = null) {
        database.clearNotifications(deviceId)
        refreshNotifications()
    }

    @Synchronized
    override fun close() {
        _isRunning.value = false
        tokenManager.revokeAll()
        sessionRegistry.closeAll()
        runCatching { transport?.close() }
        transport = null
        serverJob?.cancel()
        serverJob = null
        refreshOnlineDevices()
    }

    private suspend fun handleConnection(connection: PeerConnection) {
        val peerDeviceId = connection.peerDeviceId
        val peerCertFp = computeCertSha256(connection.peerCertificate)
        var registered = false

        try {
            var trustedRecord = withContext(Dispatchers.IO) {
                database.getTrustedDevice(peerDeviceId)
            }

            if (trustedRecord != null) {
                // Проверка отпечатка сертификата против подмены сертификата при совпадении ключа
                if (!trustedRecord.certFp.equals(peerCertFp, ignoreCase = true)) {
                    return
                }
            } else {
                // Недоверенное устройство: допускается только PairRequest с валидным одноразовым токеном
                trustedRecord = performPairingHandshake(connection, peerDeviceId, peerCertFp)
                    ?: return
            }

            val session = DeviceSession(
                deviceId = peerDeviceId,
                deviceName = trustedRecord.name,
                connection = connection,
            )
            sessionRegistry.register(session)
            registered = true
            refreshOnlineDevices()

            receiveLoop(connection, peerDeviceId, trustedRecord.name)
        } catch (t: Throwable) {
            if (!connection.isClosed && _isRunning.value) {
                onServerError(t)
            }
        } finally {
            if (registered) {
                sessionRegistry.unregister(peerDeviceId, connection)
                refreshOnlineDevices()
            }
            connection.close()
        }
    }

    private suspend fun performPairingHandshake(
        connection: PeerConnection,
        peerDeviceId: String,
        peerCertFp: String,
    ): TrustedDeviceRecord? {
        val firstFrame = withTimeoutOrNull(pairingAuthTimeoutMs) {
            connection.receive()
        } ?: return null

        val replyCodec = FrameIO.codecFor(firstFrame.codecType)
        val envelope = firstFrame.envelope

        if (envelope.payloadCase != Envelope.PayloadCase.PAIR_REQUEST) {
            sendPairResponse(
                connection = connection,
                codec = replyCodec,
                accepted = false,
                reason = "Device is not trusted. Pairing required.",
            )
            return null
        }

        return processPairRequest(
            connection = connection,
            replyCodec = replyCodec,
            peerDeviceId = peerDeviceId,
            peerCertFp = peerCertFp,
            request = envelope.pairRequest,
        )
    }

    private suspend fun processPairRequest(
        connection: PeerConnection,
        replyCodec: MessageCodec,
        peerDeviceId: String,
        peerCertFp: String,
        request: PairRequest,
    ): TrustedDeviceRecord? {
        return when (tokenManager.consume(request.oneTimeToken)) {
            PairingTokenStatus.VALID -> {
                val cleanName = request.deviceName.trim().ifBlank {
                    "Android (${peerDeviceId.take(8)})"
                }
                val record = TrustedDeviceRecord(
                    deviceId = peerDeviceId,
                    name = cleanName,
                    certFp = peerCertFp,
                    createdAt = System.currentTimeMillis(),
                )
                withContext(Dispatchers.IO) {
                    database.upsertTrustedDevice(record)
                }
                refreshTrustedDevices()
                sendPairResponse(
                    connection = connection,
                    codec = replyCodec,
                    accepted = true,
                    reason = "Paired successfully",
                )
                record
            }

            PairingTokenStatus.EXPIRED -> {
                sendPairResponse(
                    connection = connection,
                    codec = replyCodec,
                    accepted = false,
                    reason = "Pairing token expired",
                )
                null
            }

            PairingTokenStatus.INVALID -> {
                sendPairResponse(
                    connection = connection,
                    codec = replyCodec,
                    accepted = false,
                    reason = "Invalid pairing token",
                )
                null
            }
        }
    }

    private suspend fun receiveLoop(
        connection: PeerConnection,
        peerDeviceId: String,
        initialDeviceName: String,
    ) {
        var currentDeviceName = initialDeviceName

        while (!connection.isClosed) {
            val frame: Frame = connection.receive() ?: break

            // Повторная проверка доверия на случай гонки с revokeDevice()
            val stillTrusted = withContext(Dispatchers.IO) {
                database.isTrusted(peerDeviceId)
            }
            if (!stillTrusted) {
                break
            }

            val envelope = frame.envelope
            val replyCodec = FrameIO.codecFor(frame.codecType)

            when (envelope.payloadCase) {
                Envelope.PayloadCase.NOTIFICATION -> {
                    handleNotification(
                        peerDeviceId = peerDeviceId,
                        deviceName = currentDeviceName,
                        timestampMs = envelope.timestampMs,
                        event = envelope.notification,
                    )
                }

                Envelope.PayloadCase.PING -> {
                    val pong = Envelope.newBuilder()
                        .setMessageId(UUID.randomUUID().toString())
                        .setTimestampMs(System.currentTimeMillis())
                        .setOriginDeviceId(identity.deviceId)
                        .setPing(
                            Ping.newBuilder()
                                .setSentAtNs(envelope.ping.sentAtNs)
                                .build(),
                        )
                        .build()
                    connection.send(pong, replyCodec)
                }

                Envelope.PayloadCase.PAIR_REQUEST -> {
                    val updated = processPairRequest(
                        connection = connection,
                        replyCodec = replyCodec,
                        peerDeviceId = peerDeviceId,
                        peerCertFp = computeCertSha256(connection.peerCertificate),
                        request = envelope.pairRequest,
                    )
                    if (updated != null) {
                        currentDeviceName = updated.name
                        sessionRegistry.register(
                            DeviceSession(
                                deviceId = peerDeviceId,
                                deviceName = currentDeviceName,
                                connection = connection,
                            ),
                        )
                    }
                }

                Envelope.PayloadCase.CLIPBOARD,
                Envelope.PayloadCase.PAIR_RESPONSE,
                Envelope.PayloadCase.PAYLOAD_NOT_SET,
                null,
                    -> {
                    // Уровень 1 MVP: буфер обмена и прочие типы пока игнорируются
                }
            }
        }
    }

    private suspend fun handleNotification(
        peerDeviceId: String,
        deviceName: String,
        timestampMs: Long,
        event: NotificationEvent,
    ) {
        if (event.isRemoved) {
            withContext(Dispatchers.IO) {
                database.markNotificationRemoved(peerDeviceId, event.notificationId)
            }
            refreshNotifications()
            return
        }

        val stored = StoredNotification(
            deviceId = peerDeviceId,
            notificationId = event.notificationId,
            packageName = event.packageName,
            appName = event.appName.ifBlank { event.packageName },
            title = event.title,
            text = event.text,
            receivedAt = if (timestampMs > 0L) timestampMs else System.currentTimeMillis(),
            isRemoved = false,
        )

        withContext(Dispatchers.IO) {
            database.upsertNotification(stored)
        }
        refreshNotifications()
        runCatching { onNotificationReceived(deviceName, stored) }
    }

    private suspend fun sendPairResponse(
        connection: PeerConnection,
        codec: MessageCodec,
        accepted: Boolean,
        reason: String,
    ) {
        val response = Envelope.newBuilder()
            .setMessageId(UUID.randomUUID().toString())
            .setTimestampMs(System.currentTimeMillis())
            .setOriginDeviceId(identity.deviceId)
            .setPairResponse(
                PairResponse.newBuilder()
                    .setAccepted(accepted)
                    .setReason(reason)
                    .build(),
            )
            .build()

        runCatching { connection.send(response, codec) }
    }

    private fun refreshTrustedDevices() {
        _trustedDevices.value = database.getAllTrustedDevices()
    }

    private fun refreshOnlineDevices() {
        _onlineDeviceIds.value = sessionRegistry.connectedDeviceIds()
    }

    private fun refreshNotifications() {
        _notifications.value = database.getNotifications(includeRemoved = false)
    }

    companion object {
        const val DEFAULT_PAIRING_AUTH_TIMEOUT_MS: Long = 15_000L
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun computeCertSha256(certificate: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }
    }
}