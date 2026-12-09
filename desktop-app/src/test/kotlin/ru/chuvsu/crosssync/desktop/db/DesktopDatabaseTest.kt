package ru.chuvsu.crosssync.desktop.db

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class DesktopDatabaseTest {

    @Test
    fun `trusted devices CRUD and upsert preserve created_at`() {
        DesktopDatabase.openInMemory().use { db ->
            val phoneA = TrustedDeviceRecord(
                deviceId = "a".repeat(64),
                name = "Pixel 8",
                certFp = "1".repeat(64),
                createdAt = 1_000L,
            )
            db.upsertTrustedDevice(phoneA)

            assertTrue(db.isTrusted(phoneA.deviceId))
            assertEquals(setOf(phoneA.deviceId), db.getTrustedDeviceIds())
            assertEquals(phoneA, db.getTrustedDevice(phoneA.deviceId))

            // Повторное сопряжение обновляет имя и cert_fp, не меняя created_at
            db.upsertTrustedDevice(phoneA.copy(name = "Pixel 8 Pro", certFp = "2".repeat(64), createdAt = 9_999L))
            val updated = db.getTrustedDevice(phoneA.deviceId)
            assertNotNull(updated)
            assertEquals("Pixel 8 Pro", updated!!.name)
            assertEquals("2".repeat(64), updated.certFp)
            assertEquals(1_000L, updated.createdAt)
        }
    }

    @Test
    fun `notifications composite primary key isolates devices and upserts same id`() {
        DesktopDatabase.openInMemory().use { db ->
            val dev1 = "a".repeat(64)
            val dev2 = "b".repeat(64)
            db.upsertTrustedDevice(TrustedDeviceRecord(dev1, "Phone 1", "f".repeat(64), 100L))
            db.upsertTrustedDevice(TrustedDeviceRecord(dev2, "Phone 2", "e".repeat(64), 200L))

            // Один и тот же notification_id = 42 с двух разных телефонов не конфликтует
            db.upsertNotification(
                StoredNotification(dev1, 42, "org.telegram.messenger", "Telegram", "Иван", "Привет", 1_000L),
            )
            db.upsertNotification(
                StoredNotification(dev2, 42, "com.whatsapp", "WhatsApp", "Анна", "Созвон в 15:00", 2_000L),
            )

            val all = db.getNotifications()
            assertEquals(2, all.size)
            assertEquals(dev2, all[0].deviceId) // сортировка по received_at DESC
            assertEquals(dev1, all[1].deviceId)

            // Обновление существующего (dev1, 42) перезаписывает текст, не плодя дубликаты
            db.upsertNotification(
                StoredNotification(dev1, 42, "org.telegram.messenger", "Telegram", "Иван", "Привет (2 сообщения)", 3_000L),
            )
            val afterUpdate = db.getNotifications()
            assertEquals(2, afterUpdate.size)
            assertEquals(dev1, afterUpdate[0].deviceId)
            assertEquals("Привет (2 сообщения)", afterUpdate[0].text)
        }
    }

    @Test
    fun `markNotificationRemoved hides notification from active feed`() {
        DesktopDatabase.openInMemory().use { db ->
            val dev = "c".repeat(64)
            db.upsertTrustedDevice(TrustedDeviceRecord(dev, "Samsung S24", "d".repeat(64), 100L))
            db.upsertNotification(
                StoredNotification(dev, 7, "com.gmail", "Gmail", "Отчёт", "Готово", 5_000L),
            )

            assertTrue(db.markNotificationRemoved(dev, 7))
            assertTrue(db.getNotifications(includeRemoved = false).isEmpty())

            val withRemoved = db.getNotifications(includeRemoved = true)
            assertEquals(1, withRemoved.size)
            assertTrue(withRemoved[0].isRemoved)
        }
    }

    @Test
    fun `revokeTrustedDevice cascades notification deletion`() {
        DesktopDatabase.openInMemory().use { db ->
            val dev1 = "a".repeat(64)
            val dev2 = "b".repeat(64)
            db.upsertTrustedDevice(TrustedDeviceRecord(dev1, "Phone 1", "1".repeat(64), 100L))
            db.upsertTrustedDevice(TrustedDeviceRecord(dev2, "Phone 2", "2".repeat(64), 200L))

            db.upsertNotification(StoredNotification(dev1, 1, "pkg", "App", "T1", "Body1", 1_000L))
            db.upsertNotification(StoredNotification(dev2, 1, "pkg", "App", "T2", "Body2", 2_000L))

            assertTrue(db.revokeTrustedDevice(dev1))
            assertFalse(db.revokeTrustedDevice(dev1))
            assertFalse(db.isTrusted(dev1))
            assertNull(db.getTrustedDevice(dev1))

            val remaining = db.getNotifications(includeRemoved = true)
            assertEquals(1, remaining.size)
            assertEquals(dev2, remaining[0].deviceId)
        }
    }

    @Test
    fun `file-backed database persists data across restarts`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("crosssync-test.db")
        val devId = "9".repeat(64)

        DesktopDatabase.open(dbFile).use { db ->
            db.upsertTrustedDevice(TrustedDeviceRecord(devId, "Work Phone", "8".repeat(64), 12345L))
            db.upsertNotification(StoredNotification(devId, 10, "pkg", "Mail", "Тема", "Текст", 20000L))
        }

        DesktopDatabase.open(dbFile).use { db ->
            assertEquals("Work Phone", db.getTrustedDevice(devId)?.name)
            val notifications = db.getNotifications()
            assertEquals(1, notifications.size)
            assertEquals("Тема", notifications[0].title)
        }
    }
}