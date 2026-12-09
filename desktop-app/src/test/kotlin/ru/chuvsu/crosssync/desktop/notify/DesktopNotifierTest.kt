package ru.chuvsu.crosssync.desktop.notify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.chuvsu.crosssync.desktop.db.StoredNotification
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DesktopNotifierTest {

    @Test
    fun `formatNotification includes source phone name, app, title and text`() {
        val notification = StoredNotification(
            deviceId = "a".repeat(64),
            notificationId = 1,
            packageName = "org.telegram.messenger",
            appName = "Telegram",
            title = "Иван",
            text = "Привет, встреча в 16:00",
        )

        val formatted = DesktopNotifier.formatNotification("Pixel 8", notification)

        assertEquals("[Pixel 8] Telegram", formatted.caption)
        assertEquals("Иван\nПривет, встреча в 16:00", formatted.body)
    }

    @Test
    fun `formatNotification avoids duplicating appName when title matches and truncates long text`() {
        val longText = "А".repeat(300)
        val notification = StoredNotification(
            deviceId = "b".repeat(64),
            notificationId = 2,
            packageName = "com.example.mail",
            appName = "Mail",
            title = "Mail",
            text = longText,
        )

        val formatted = DesktopNotifier.formatNotification(
            "Samsung Galaxy S24 Ultra Personal Work Phone Very Long Device Name",
            notification,
        )

        assertTrue(formatted.caption.length <= DesktopNotifier.MAX_CAPTION_LENGTH)
        assertTrue(formatted.caption.endsWith("…"))
        assertTrue(formatted.body.length <= DesktopNotifier.MAX_BODY_LENGTH)
        assertTrue(formatted.body.endsWith("…"))
    }

    @Test
    fun `linux backend builds safe notify-send command with double-dash separator`() {
        val captured = AtomicReference<List<String>>()
        val backend = LinuxNotifySendBackend { cmd ->
            captured.set(cmd)
            0
        }

        backend.show("[Pixel 8] Mail", "-urgent message")

        assertEquals(
            listOf("notify-send", "-a", "CrossSync", "-u", "normal", "--", "[Pixel 8] Mail", "-urgent message"),
            captured.get(),
        )
    }

    @Test
    fun `notifier dispatches asynchronously and reports backend failures without throwing`() {
        val delivered = AtomicReference<Pair<String, String>>()
        val deliveredLatch = CountDownLatch(1)
        val errorLatch = CountDownLatch(1)
        val capturedError = AtomicReference<Throwable>()

        val fakeBackend = object : NotificationBackend {
            var shouldFail = false
            override fun show(caption: String, body: String) {
                if (shouldFail) error("Tray unavailable")
                delivered.set(caption to body)
                deliveredLatch.countDown()
            }
        }

        DesktopNotifier(
            backend = fakeBackend,
            onError = { err ->
                capturedError.set(err)
                errorLatch.countDown()
            },
        ).use { notifier ->
            notifier.notify(
                "Pixel 8",
                StoredNotification("a".repeat(64), 10, "pkg", "WhatsApp", "Анна", "Ок"),
            )
            assertTrue(deliveredLatch.await(3, TimeUnit.SECONDS))
            assertEquals("[Pixel 8] WhatsApp" to "Анна\nОк", delivered.get())

            fakeBackend.shouldFail = true
            notifier.notifyRaw("Test", "Fail")
            assertTrue(errorLatch.await(3, TimeUnit.SECONDS))
            assertEquals("Tray unavailable", capturedError.get()?.message)
        }
    }

    @Test
    fun `os detection maps windows and linux correctly`() {
        assertEquals(DesktopOs.WINDOWS, DesktopOs.detect("Windows 11"))
        assertEquals(DesktopOs.LINUX, DesktopOs.detect("Linux"))
        assertEquals(DesktopOs.OTHER, DesktopOs.detect("Mac OS X"))
    }
}