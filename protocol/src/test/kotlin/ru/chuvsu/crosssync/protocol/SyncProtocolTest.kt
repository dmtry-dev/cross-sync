package ru.chuvsu.crosssync.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncProtocolTest {

    @Test
    fun `notification envelope round-trip via Kotlin DSL`() {
        val original = envelope {
            messageId = "msg-001"
            timestampMs = 1_733_650_000_000L
            originDeviceId = "a1b2c3d4"
            notification = notificationEvent {
                notificationId = 42
                packageName = "org.telegram.messenger"
                appName = "Telegram"
                title = "Иван"
                text = "Привет! Проверка синхронизации."
                isRemoved = false
            }
        }

        val parsed = Envelope.parseFrom(original.toByteArray())

        assertEquals(original, parsed)
        assertEquals(Envelope.PayloadCase.NOTIFICATION, parsed.payloadCase)
        assertTrue(parsed.hasNotification())
        assertEquals(42, parsed.notification.notificationId)
        assertEquals("Telegram", parsed.notification.appName)
        assertFalse(parsed.notification.isRemoved)
    }

    @Test
    fun `all remaining payload variants serialize cleanly`() {
        val pairReq = envelope {
            messageId = "msg-pair-req"
            pairRequest = pairRequest {
                oneTimeToken = "TOKEN-123"
                deviceName = "Pixel 8"
            }
        }
        val pairResp = envelope {
            messageId = "msg-pair-resp"
            pairResponse = pairResponse {
                accepted = true
                reason = ""
            }
        }
        val clipboard = envelope {
            messageId = "msg-clip"
            clipboard = clipboardEvent {
                text = "https://example.com"
                contentHash = "deadbeef"
            }
        }
        val ping = envelope {
            messageId = "msg-ping"
            ping = ping {
                sentAtNs = 987_654_321L
            }
        }

        assertEquals(Envelope.PayloadCase.PAIR_REQUEST, Envelope.parseFrom(pairReq.toByteArray()).payloadCase)
        assertEquals(Envelope.PayloadCase.PAIR_RESPONSE, Envelope.parseFrom(pairResp.toByteArray()).payloadCase)
        assertEquals(Envelope.PayloadCase.CLIPBOARD, Envelope.parseFrom(clipboard.toByteArray()).payloadCase)
        assertEquals(Envelope.PayloadCase.PING, Envelope.parseFrom(ping.toByteArray()).payloadCase)
    }
}