package ru.chuvsu.crosssync.desktop.notify

import ru.chuvsu.crosssync.desktop.db.StoredNotification
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class FormattedNotification(
    val caption: String,
    val body: String,
)

enum class DesktopOs {
    WINDOWS,
    LINUX,
    OTHER;

    companion object {
        fun detect(osName: String = System.getProperty("os.name").orEmpty()): DesktopOs {
            val normalized = osName.lowercase()
            return when {
                normalized.contains("win") -> WINDOWS
                normalized.contains("nux") || normalized.contains("nix") -> LINUX
                else -> OTHER
            }
        }
    }
}

interface NotificationBackend : Closeable {
    fun show(caption: String, body: String)
    override fun close() {}
}

/**
 * Показывает нативные уведомления ОС с указанием телефона-источника.
 * Работает асинхронно на выделенном daemon-потоке, чтобы не тормозить mTLS receiveLoop.
 */
class DesktopNotifier internal constructor(
    private val backend: NotificationBackend,
    private val onError: (Throwable) -> Unit = {},
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "crosssync-desktop-notifier").apply { isDaemon = true }
    },
) : Closeable {

    constructor(
        os: DesktopOs = DesktopOs.detect(),
        onError: (Throwable) -> Unit = {},
    ) : this(
        backend = createDefaultBackend(os),
        onError = onError,
    )

    fun notify(deviceName: String, notification: StoredNotification) {
        val formatted = formatNotification(deviceName, notification)
        notifyRaw(formatted.caption, formatted.body)
    }

    fun notifyRaw(caption: String, body: String) {
        if (executor.isShutdown) return
        executor.execute {
            runCatching { backend.show(caption, body) }
                .onFailure(onError)
        }
    }

    override fun close() {
        executor.shutdown()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
        runCatching { backend.close() }
    }

    companion object {
        // Лимиты Win32 NOTIFYICONDATAW: szInfoTitle[64], szInfo[256]
        const val MAX_CAPTION_LENGTH: Int = 60
        const val MAX_BODY_LENGTH: Int = 240

        fun formatNotification(
            deviceName: String,
            notification: StoredNotification,
        ): FormattedNotification {
            val sourceDevice = deviceName.trim().ifBlank { "Android" }
            val appLabel = notification.appName.trim()
                .ifBlank { notification.packageName.trim() }
                .ifBlank { "Уведомление" }

            val caption = truncate("[$sourceDevice] $appLabel", MAX_CAPTION_LENGTH)

            val cleanTitle = notification.title.trim()
            val cleanText = notification.text.trim()

            val rawBody = when {
                cleanTitle.isNotEmpty() && cleanText.isNotEmpty() && !cleanTitle.equals(appLabel, ignoreCase = true) ->
                    "$cleanTitle\n$cleanText"
                cleanText.isNotEmpty() -> cleanText
                cleanTitle.isNotEmpty() -> cleanTitle
                else -> "Новое уведомление"
            }

            return FormattedNotification(
                caption = caption,
                body = truncate(rawBody, MAX_BODY_LENGTH),
            )
        }

        internal fun truncate(value: String, maxLength: Int): String {
            if (value.length <= maxLength) return value
            if (maxLength <= 1) return value.take(maxLength)
            return value.take(maxLength - 1).trimEnd() + "…"
        }

        private fun createDefaultBackend(os: DesktopOs): NotificationBackend = when (os) {
            DesktopOs.WINDOWS -> WindowsSystemTrayBackend()
            DesktopOs.LINUX -> LinuxNotifySendBackend()
            DesktopOs.OTHER -> NoOpBackend
        }
    }
}

/**
 * Нативные уведомления Windows 10/11 через SystemTray -> Windows Action Center Toast.
 */
internal class WindowsSystemTrayBackend : NotificationBackend {

    private val lock = Any()
    private var trayIcon: TrayIcon? = null
    private var initAttempted = false

    override fun show(caption: String, body: String) {
        val icon = getOrCreateTrayIcon() ?: return
        icon.displayMessage(caption, body, TrayIcon.MessageType.INFO)
    }

    override fun close() {
        synchronized(lock) {
            val icon = trayIcon ?: return
            trayIcon = null
            runCatching {
                if (SystemTray.isSupported()) {
                    SystemTray.getSystemTray().remove(icon)
                }
            }
        }
    }

    private fun getOrCreateTrayIcon(): TrayIcon? = synchronized(lock) {
        if (trayIcon != null) return trayIcon
        if (initAttempted) return null
        initAttempted = true

        if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
            return null
        }

        val icon = TrayIcon(createTrayBadgeImage(), "CrossSync").apply {
            isImageAutoSize = true
        }
        SystemTray.getSystemTray().add(icon)
        trayIcon = icon
        return icon
    }

    companion object {
        internal fun createTrayBadgeImage(): Image {
            val size = 32
            val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val g: Graphics2D = image.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.color = Color(0x1E, 0x6B, 0xD6)
                g.fillRoundRect(2, 2, size - 4, size - 4, 8, 8)

                g.color = Color.WHITE
                g.font = Font(Font.SANS_SERIF, Font.BOLD, 14)
                val fm = g.fontMetrics
                val label = "CS"
                val x = (size - fm.stringWidth(label)) / 2
                val y = (size - fm.height) / 2 + fm.ascent
                g.drawString(label, x, y)
            } finally {
                g.dispose()
            }
            return image
        }
    }
}

/**
 * Fallback для Linux через утилиту libnotify (`notify-send`).
 */
internal class LinuxNotifySendBackend(
    private val commandExecutor: (List<String>) -> Int = ::runProcess,
) : NotificationBackend {

    override fun show(caption: String, body: String) {
        commandExecutor(buildCommand(caption, body))
    }

    companion object {
        fun buildCommand(caption: String, body: String): List<String> = listOf(
            "notify-send",
            "-a",
            "CrossSync",
            "-u",
            "normal",
            "--",
            caption,
            body,
        )

        private fun runProcess(command: List<String>): Int {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return -1
            }
            return process.exitValue()
        }
    }
}

internal object NoOpBackend : NotificationBackend {
    override fun show(caption: String, body: String) = Unit
}