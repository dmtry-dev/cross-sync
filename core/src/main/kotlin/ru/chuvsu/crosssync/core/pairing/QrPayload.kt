package ru.chuvsu.crosssync.core.pairing

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import ru.chuvsu.crosssync.core.transport.TransportDefaults

class QrPayloadException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

@Serializable
data class QrPayload(
    @SerialName("v") val version: Int = CURRENT_VERSION,
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int = TransportDefaults.DEFAULT_PORT,
    @SerialName("device_id") val serverDeviceId: String,
    @SerialName("token") val token: String,
    @SerialName("name") val serverName: String = "",
    @SerialName("exp") val expiresAtMs: Long = 0L,
) {
    init {
        validate()
    }

    fun toQrString(): String = json.encodeToString(serializer(), this)

    private fun validate() {
        if (version != CURRENT_VERSION) {
            throw QrPayloadException("Unsupported QR payload version: $version (expected $CURRENT_VERSION)")
        }
        if (host.isBlank()) {
            throw QrPayloadException("QR payload host must not be blank")
        }
        if (port !in 1..65535) {
            throw QrPayloadException("QR payload port out of range: $port")
        }
        if (!DEVICE_ID_REGEX.matches(serverDeviceId)) {
            throw QrPayloadException("QR payload serverDeviceId must be a 64-char SHA-256 hex string")
        }
        if (token.isBlank()) {
            throw QrPayloadException("QR payload token must not be blank")
        }
        if (expiresAtMs < 0L) {
            throw QrPayloadException("QR payload expiresAtMs must not be negative")
        }
    }

    companion object {
        const val CURRENT_VERSION: Int = 1
        private val DEVICE_ID_REGEX = Regex("^[0-9a-fA-F]{64}$")

        private val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        fun fromQrString(raw: String): QrPayload {
            if (raw.isBlank()) {
                throw QrPayloadException("QR payload string is blank")
            }
            return try {
                val decoded = json.decodeFromString(serializer(), raw)
                decoded.copy(serverDeviceId = decoded.serverDeviceId.lowercase())
            } catch (e: QrPayloadException) {
                throw e
            } catch (e: SerializationException) {
                throw QrPayloadException("Malformed QR payload JSON", e)
            } catch (e: IllegalArgumentException) {
                throw QrPayloadException("Invalid QR payload fields", e)
            }
        }
    }
}