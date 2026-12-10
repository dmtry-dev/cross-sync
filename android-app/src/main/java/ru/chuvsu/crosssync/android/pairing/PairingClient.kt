package ru.chuvsu.crosssync.android.pairing

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import ru.chuvsu.crosssync.android.data.DeviceIdentityStore
import ru.chuvsu.crosssync.android.data.TrustedServerConfig
import ru.chuvsu.crosssync.android.data.TrustedServerStore
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.pairing.QrPayload
import ru.chuvsu.crosssync.core.pairing.QrPayloadException
import ru.chuvsu.crosssync.core.transport.TlsClientTransport
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.PairRequest
import java.util.UUID
import javax.net.ssl.SSLException

sealed interface PairingResult {
    data class Success(val server: TrustedServerConfig) : PairingResult
    data class Failure(val message: String) : PairingResult
}

class PairingClient(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val identityStore = DeviceIdentityStore.getInstance(appContext)
    private val serverStore = TrustedServerStore.getInstance(appContext)

    suspend fun pairFromQr(
        rawQr: String,
        onProgress: (String) -> Unit = {},
    ): PairingResult = withContext(Dispatchers.IO) {
        val qr = try {
            QrPayload.fromQrString(rawQr)
        } catch (e: QrPayloadException) {
            return@withContext PairingResult.Failure(
                "Некорректный QR-код CrossSync: ${e.message}",
            )
        }

        if (qr.expiresAtMs > 0L && System.currentTimeMillis() > qr.expiresAtMs) {
            return@withContext PairingResult.Failure(
                "Срок действия QR-кода истёк. Обновите QR на ПК и повторите.",
            )
        }

        val host = qr.host.trim()
        val identity = identityStore.getOrCreate()
        val transport = TlsClientTransport(
            identity = identity,
            trustPolicy = PeerTrustPolicy.pinnedDevice(qr.serverDeviceId),
            handshakeTimeoutMs = HANDSHAKE_TIMEOUT_MS,
        )

        onProgress("Подключение к $host:${qr.port}...")
        val connection = try {
            Log.i(TAG, "Connecting mTLS to $host:${qr.port} (expected=${qr.serverDeviceId.take(12)})")
            transport.connect(
                host = host,
                port = qr.port,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SSLException) {
            Log.w(TAG, "TLS/pinning failed for $host:${qr.port}", e)
            return@withContext PairingResult.Failure(
                "Ошибка TLS/отпечатка сертификата ($host:${qr.port}): ${e.message ?: e::class.simpleName}",
            )
        } catch (e: Exception) {
            Log.w(TAG, "Connect failed for $host:${qr.port}", e)
            return@withContext PairingResult.Failure(
                "Не удалось подключиться к $host:${qr.port}: ${e.message ?: e::class.simpleName}",
            )
        }

        connection.use { conn ->
            if (!conn.peerDeviceId.equals(qr.serverDeviceId, ignoreCase = true)) {
                return@withContext PairingResult.Failure(
                    "Отпечаток сертификата ПК не совпадает с QR-кодом.",
                )
            }

            onProgress("Отправка запроса сопряжения...")
            val pairEnvelope = Envelope.newBuilder()
                .setMessageId(UUID.randomUUID().toString())
                .setTimestampMs(System.currentTimeMillis())
                .setOriginDeviceId(identity.deviceId)
                .setPairRequest(
                    PairRequest.newBuilder()
                        .setOneTimeToken(qr.token)
                        .setDeviceName(identityStore.deviceDisplayName())
                        .build(),
                )
                .build()

            try {
                conn.send(pairEnvelope)

                val responseFrame = withTimeout(PAIR_RESPONSE_TIMEOUT_MS) {
                    conn.receive()
                } ?: return@withContext PairingResult.Failure(
                    "ПК закрыл соединение без ответа на запрос сопряжения.",
                )

                val envelope = responseFrame.envelope
                if (!envelope.hasPairResponse()) {
                    return@withContext PairingResult.Failure(
                        "Неожиданный ответ сервера: ${envelope.payloadCase}",
                    )
                }

                val pairResponse = envelope.pairResponse
                if (!pairResponse.accepted) {
                    val reason = pairResponse.reason.ifBlank { "отклонено сервером" }
                    return@withContext PairingResult.Failure("Сопряжение отклонено: $reason")
                }

                val saved = serverStore.save(
                    TrustedServerConfig(
                        serverDeviceId = qr.serverDeviceId,
                        serverName = qr.serverName.ifBlank { host },
                        host = host,
                        port = qr.port,
                    ),
                )
                Log.i(
                    TAG,
                    "Paired successfully with '${saved.serverName}' (${saved.serverDeviceId.take(12)}) at $host:${saved.port}",
                )
                PairingResult.Success(saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Pairing exchange failed", e)
                PairingResult.Failure(
                    "Ошибка обмена при сопряжении: ${e.message ?: e::class.simpleName}",
                )
            }
        }
    }

    companion object {
        private const val TAG = "CrossSyncPairing"
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val PAIR_RESPONSE_TIMEOUT_MS = 10_000L
    }
}