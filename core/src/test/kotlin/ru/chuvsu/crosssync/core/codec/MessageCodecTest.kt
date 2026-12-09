package ru.chuvsu.crosssync.core.codec

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.clipboardEvent
import ru.chuvsu.crosssync.protocol.envelope
import ru.chuvsu.crosssync.protocol.notificationEvent
import ru.chuvsu.crosssync.protocol.pairRequest
import ru.chuvsu.crosssync.protocol.pairResponse
import ru.chuvsu.crosssync.protocol.ping

class MessageCodecTest {

    private val allCodecs: List<MessageCodec> = listOf(ProtobufCodec, JsonCodec)

    private fun sampleEnvelopes(): List<Pair<String, Envelope>> = listOf(
        "PairRequest" to envelope {
            messageId = "550e8400-e29b-41d4-a716-446655440001"
            timestampMs = 1_733_650_000_000L
            originDeviceId = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
            pairRequest = pairRequest {
                oneTimeToken = "9F4A-7C2E-81B0"
                deviceName = "Pixel 8 Pro"
            }
        },
        "PairResponse" to envelope {
            messageId = "550e8400-e29b-41d4-a716-446655440002"
            timestampMs = 1_733_650_000_120L
            originDeviceId = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff"
            pairResponse = pairResponse {
                accepted = true
                reason = ""
            }
        },
        "NotificationEvent" to envelope {
            messageId = "550e8400-e29b-41d4-a716-446655440003"
            timestampMs = 1_733_650_001_500L
            originDeviceId = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
            notification = notificationEvent {
                notificationId = 1042
                packageName = "org.telegram.messenger"
                appName = "Telegram"
                title = "Алексей Петров"
                text = "Встречаемся в 15:30 в аудитории И-204, захвати ноутбук."
                isRemoved = false
            }
        },
        "ClipboardEvent" to envelope {
            messageId = "550e8400-e29b-41d4-a716-446655440004"
            timestampMs = 1_733_650_002_000L
            originDeviceId = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
            clipboard = clipboardEvent {
                text = "https://github.com/chuvsu/cross-sync/pull/42"
                contentHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            }
        },
        "Ping" to envelope {
            messageId = "550e8400-e29b-41d4-a716-446655440005"
            timestampMs = 1_733_650_003_000L
            originDeviceId = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
            ping = ping {
                sentAtNs = 123_456_789_012_345L
            }
        },
        "EmptyPayload" to envelope {
            messageId = "550e8400-e29b-41d4-a716-446655440006"
            timestampMs = 1_733_650_004_000L
            originDeviceId = "deadbeef"
        },
    )

    @Test
    fun `both codecs perform lossless round-trip for every payload variant`() {
        for ((name, original) in sampleEnvelopes()) {
            for (codec in allCodecs) {
                val encoded = codec.encode(original)
                val decoded = codec.decode(encoded)
                assertEquals(original, decoded, "Mismatch for $name using ${codec.type}")
                assertEquals(original.payloadCase, decoded.payloadCase, "PayloadCase mismatch for $name using ${codec.type}")
            }
        }
    }

    @Test
    fun `default-valued oneof payload preserves payload case in both codecs`() {
        val defaultRejected = envelope {
            messageId = "msg-default"
            pairResponse = pairResponse {
                accepted = false
                reason = ""
            }
        }

        for (codec in allCodecs) {
            val decoded = codec.decode(codec.encode(defaultRejected))
            assertEquals(Envelope.PayloadCase.PAIR_RESPONSE, decoded.payloadCase)
            assertTrue(decoded.hasPairResponse())
            assertEquals(defaultRejected, decoded)
        }
    }

    @Test
    fun `protobuf is strictly smaller than json across typical protocol messages`() {
        for ((name, msg) in sampleEnvelopes()) {
            val protoSize = ProtobufCodec.encode(msg).size
            val jsonSize = JsonCodec.encode(msg).size
            val savingPct = (1.0 - protoSize.toDouble() / jsonSize.toDouble()) * 100.0
            println(String.format("%-18s | Protobuf: %3d B | JSON: %3d B | Экономия: %.1f%%", name, protoSize, jsonSize, savingPct))
            assertTrue(
                protoSize < jsonSize,
                "Expected Protobuf ($protoSize B) < JSON ($jsonSize B) for $name"
            )
        }
    }

    @Test
    fun `codecs reject malformed payloads and unknown wire ids`() {
        assertThrows(CodecException::class.java) {
            ProtobufCodec.decode(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        }
        assertThrows(CodecException::class.java) {
            JsonCodec.decode("{invalid json".encodeToByteArray())
        }
        assertThrows(CodecException::class.java) {
            JsonCodec.decode("""{"ping":{},"clipboard":{}}""".encodeToByteArray())
        }
        assertThrows(CodecException::class.java) {
            CodecType.fromWireId(0x99.toByte())
        }

        assertEquals(CodecType.PROTOBUF, CodecType.fromWireId(0x01))
        assertEquals(CodecType.JSON, CodecType.fromWireId(0x02))
    }
}