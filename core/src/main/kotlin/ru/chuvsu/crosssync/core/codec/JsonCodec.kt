package ru.chuvsu.crosssync.core.codec

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import ru.chuvsu.crosssync.protocol.ClipboardEvent
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.NotificationEvent
import ru.chuvsu.crosssync.protocol.PairRequest
import ru.chuvsu.crosssync.protocol.PairResponse
import ru.chuvsu.crosssync.protocol.Ping
import ru.chuvsu.crosssync.protocol.clipboardEvent
import ru.chuvsu.crosssync.protocol.envelope
import ru.chuvsu.crosssync.protocol.notificationEvent
import ru.chuvsu.crosssync.protocol.pairRequest
import ru.chuvsu.crosssync.protocol.pairResponse
import ru.chuvsu.crosssync.protocol.ping
import java.nio.charset.CharacterCodingException

object JsonCodec : MessageCodec {

    override val type: CodecType = CodecType.JSON

    private val json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    override fun encode(envelope: Envelope): ByteArray {
        val dto = envelope.toDto()
        return json.encodeToString(EnvelopeDto.serializer(), dto).encodeToByteArray()
    }

    override fun decode(bytes: ByteArray): Envelope {
        return try {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val dto = json.decodeFromString(EnvelopeDto.serializer(), text)
            dto.toProto()
        } catch (e: SerializationException) {
            throw CodecException("Failed to decode JSON Envelope", e)
        } catch (e: CharacterCodingException) {
            throw CodecException("Invalid UTF-8 in JSON Envelope", e)
        } catch (e: IllegalArgumentException) {
            throw CodecException("Invalid JSON Envelope payload", e)
        }
    }

    private fun Envelope.toDto(): EnvelopeDto = EnvelopeDto(
        messageId = messageId,
        timestampMs = timestampMs,
        originDeviceId = originDeviceId,
        pairRequest = if (hasPairRequest()) pairRequest.toDto() else null,
        pairResponse = if (hasPairResponse()) pairResponse.toDto() else null,
        notification = if (hasNotification()) notification.toDto() else null,
        clipboard = if (hasClipboard()) clipboard.toDto() else null,
        ping = if (hasPing()) ping.toDto() else null,
    )

    private fun PairRequest.toDto() = PairRequestDto(
        oneTimeToken = oneTimeToken,
        deviceName = deviceName,
    )

    private fun PairResponse.toDto() = PairResponseDto(
        accepted = accepted,
        reason = reason,
    )

    private fun NotificationEvent.toDto() = NotificationEventDto(
        notificationId = notificationId,
        packageName = packageName,
        appName = appName,
        title = title,
        text = text,
        isRemoved = isRemoved,
    )

    private fun ClipboardEvent.toDto() = ClipboardEventDto(
        text = text,
        contentHash = contentHash,
    )

    private fun Ping.toDto() = PingDto(
        sentAtNs = sentAtNs,
    )

    private fun EnvelopeDto.toProto(): Envelope {
        val payloadCount = listOfNotNull(
            pairRequest,
            pairResponse,
            notification,
            clipboard,
            ping,
        ).size
        require(payloadCount <= 1) {
            "Envelope JSON must contain at most one payload variant, found $payloadCount"
        }

        return envelope {
            messageId = this@toProto.messageId
            timestampMs = this@toProto.timestampMs
            originDeviceId = this@toProto.originDeviceId

            this@toProto.pairRequest?.let { src ->
                pairRequest = pairRequest {
                    oneTimeToken = src.oneTimeToken
                    deviceName = src.deviceName
                }
            }
            this@toProto.pairResponse?.let { src ->
                pairResponse = pairResponse {
                    accepted = src.accepted
                    reason = src.reason
                }
            }
            this@toProto.notification?.let { src ->
                notification = notificationEvent {
                    notificationId = src.notificationId
                    packageName = src.packageName
                    appName = src.appName
                    title = src.title
                    text = src.text
                    isRemoved = src.isRemoved
                }
            }
            this@toProto.clipboard?.let { src ->
                clipboard = clipboardEvent {
                    text = src.text
                    contentHash = src.contentHash
                }
            }
            this@toProto.ping?.let { src ->
                ping = ping {
                    sentAtNs = src.sentAtNs
                }
            }
        }
    }

    @Serializable
    private data class EnvelopeDto(
        @SerialName("message_id") val messageId: String = "",
        @SerialName("timestamp_ms") val timestampMs: Long = 0L,
        @SerialName("origin_device_id") val originDeviceId: String = "",
        @SerialName("pair_request") val pairRequest: PairRequestDto? = null,
        @SerialName("pair_response") val pairResponse: PairResponseDto? = null,
        @SerialName("notification") val notification: NotificationEventDto? = null,
        @SerialName("clipboard") val clipboard: ClipboardEventDto? = null,
        @SerialName("ping") val ping: PingDto? = null,
    )

    @Serializable
    private data class PairRequestDto(
        @SerialName("one_time_token") val oneTimeToken: String = "",
        @SerialName("device_name") val deviceName: String = "",
    )

    @Serializable
    private data class PairResponseDto(
        @SerialName("accepted") val accepted: Boolean = false,
        @SerialName("reason") val reason: String = "",
    )

    @Serializable
    private data class NotificationEventDto(
        @SerialName("notification_id") val notificationId: Int = 0,
        @SerialName("package_name") val packageName: String = "",
        @SerialName("app_name") val appName: String = "",
        @SerialName("title") val title: String = "",
        @SerialName("text") val text: String = "",
        @SerialName("is_removed") val isRemoved: Boolean = false,
    )

    @Serializable
    private data class ClipboardEventDto(
        @SerialName("text") val text: String = "",
        @SerialName("content_hash") val contentHash: String = "",
    )

    @Serializable
    private data class PingDto(
        @SerialName("sent_at_ns") val sentAtNs: Long = 0L,
    )
}