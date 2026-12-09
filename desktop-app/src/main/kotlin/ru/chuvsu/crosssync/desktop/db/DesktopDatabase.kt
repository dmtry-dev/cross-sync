package ru.chuvsu.crosssync.desktop.db

import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

data class TrustedDeviceRecord(
    val deviceId: String,
    val name: String,
    val certFp: String,
    val createdAt: Long = System.currentTimeMillis(),
)

data class StoredNotification(
    val deviceId: String,
    val notificationId: Int,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val receivedAt: Long = System.currentTimeMillis(),
    val isRemoved: Boolean = false,
)

/**
 * Потокобезопасная обёртка над локальной SQLite БД для :desktop-app.
 * Хранит доверенные устройства и журнал уведомлений с составным ключом (device_id, notification_id).
 */
class DesktopDatabase private constructor(
    private val connection: Connection,
    inMemory: Boolean,
) : Closeable {

    private val lock = Any()

    init {
        synchronized(lock) {
            configureConnection(inMemory)
            initSchema()
        }
    }

    private fun configureConnection(inMemory: Boolean) {
        connection.createStatement().use { stmt ->
            stmt.execute("PRAGMA foreign_keys = ON;")
            stmt.execute("PRAGMA busy_timeout = 5000;")
            if (!inMemory) {
                stmt.execute("PRAGMA journal_mode = WAL;")
            }
        }
    }

    private fun initSchema() {
        connection.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS trusted_devices (
                    device_id  TEXT    PRIMARY KEY,
                    name       TEXT    NOT NULL,
                    cert_fp    TEXT    NOT NULL,
                    created_at INTEGER NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS notifications (
                    device_id       TEXT    NOT NULL,
                    notification_id INTEGER NOT NULL,
                    package_name    TEXT    NOT NULL,
                    app_name        TEXT    NOT NULL,
                    title           TEXT    NOT NULL,
                    text            TEXT    NOT NULL,
                    received_at     INTEGER NOT NULL,
                    is_removed      INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (device_id, notification_id),
                    FOREIGN KEY (device_id) REFERENCES trusted_devices(device_id) ON DELETE CASCADE
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_notifications_received_at
                ON notifications (received_at DESC);
                """.trimIndent(),
            )
        }
    }

    // --- trusted_devices ---

    fun upsertTrustedDevice(device: TrustedDeviceRecord) = synchronized(lock) {
        val sql = """
            INSERT INTO trusted_devices (device_id, name, cert_fp, created_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(device_id) DO UPDATE SET
                name = excluded.name,
                cert_fp = excluded.cert_fp
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, device.deviceId)
            ps.setString(2, device.name)
            ps.setString(3, device.certFp)
            ps.setLong(4, device.createdAt)
            ps.executeUpdate()
        }
    }

    fun getTrustedDevice(deviceId: String): TrustedDeviceRecord? = synchronized(lock) {
        val sql = """
            SELECT device_id, name, cert_fp, created_at
            FROM trusted_devices
            WHERE device_id = ?
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, deviceId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toTrustedDeviceRecord() else null
            }
        }
    }

    fun isTrusted(deviceId: String): Boolean = synchronized(lock) {
        val sql = "SELECT 1 FROM trusted_devices WHERE device_id = ? LIMIT 1"
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, deviceId)
            ps.executeQuery().use { rs -> rs.next() }
        }
    }

    fun getAllTrustedDevices(): List<TrustedDeviceRecord> = synchronized(lock) {
        val sql = """
            SELECT device_id, name, cert_fp, created_at
            FROM trusted_devices
            ORDER BY created_at DESC
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.executeQuery().use { rs ->
                val result = mutableListOf<TrustedDeviceRecord>()
                while (rs.next()) {
                    result += rs.toTrustedDeviceRecord()
                }
                result
            }
        }
    }

    fun getTrustedDeviceIds(): Set<String> = synchronized(lock) {
        val sql = "SELECT device_id FROM trusted_devices"
        connection.prepareStatement(sql).use { ps ->
            ps.executeQuery().use { rs ->
                val result = LinkedHashSet<String>()
                while (rs.next()) {
                    result += rs.getString(1)
                }
                result
            }
        }
    }

    /**
     * Удаляет доверенное устройство (и каскадно все его уведомления).
     * Возвращает true, если устройство существовало в БД.
     */
    fun revokeTrustedDevice(deviceId: String): Boolean = synchronized(lock) {
        val sql = "DELETE FROM trusted_devices WHERE device_id = ?"
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, deviceId)
            ps.executeUpdate() > 0
        }
    }

    // --- notifications ---

    fun upsertNotification(notification: StoredNotification) = synchronized(lock) {
        val sql = """
            INSERT INTO notifications (
                device_id, notification_id, package_name, app_name, title, text, received_at, is_removed
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(device_id, notification_id) DO UPDATE SET
                package_name = excluded.package_name,
                app_name     = excluded.app_name,
                title        = excluded.title,
                text         = excluded.text,
                received_at  = excluded.received_at,
                is_removed   = excluded.is_removed
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, notification.deviceId)
            ps.setInt(2, notification.notificationId)
            ps.setString(3, notification.packageName)
            ps.setString(4, notification.appName)
            ps.setString(5, notification.title)
            ps.setString(6, notification.text)
            ps.setLong(7, notification.receivedAt)
            ps.setInt(8, if (notification.isRemoved) 1 else 0)
            ps.executeUpdate()
        }
    }

    fun markNotificationRemoved(deviceId: String, notificationId: Int): Boolean = synchronized(lock) {
        val sql = """
            UPDATE notifications
            SET is_removed = 1
            WHERE device_id = ? AND notification_id = ?
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, deviceId)
            ps.setInt(2, notificationId)
            ps.executeUpdate() > 0
        }
    }

    fun getNotifications(
        includeRemoved: Boolean = false,
        limit: Int = 200,
    ): List<StoredNotification> = synchronized(lock) {
        val whereClause = if (includeRemoved) "" else "WHERE is_removed = 0"
        val sql = """
            SELECT device_id, notification_id, package_name, app_name, title, text, received_at, is_removed
            FROM notifications
            $whereClause
            ORDER BY received_at DESC
            LIMIT ?
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.setInt(1, limit)
            ps.executeQuery().use { rs ->
                val result = mutableListOf<StoredNotification>()
                while (rs.next()) {
                    result += rs.toStoredNotification()
                }
                result
            }
        }
    }

    fun getNotificationsByDevice(
        deviceId: String,
        includeRemoved: Boolean = false,
        limit: Int = 200,
    ): List<StoredNotification> = synchronized(lock) {
        val removedFilter = if (includeRemoved) "" else "AND is_removed = 0"
        val sql = """
            SELECT device_id, notification_id, package_name, app_name, title, text, received_at, is_removed
            FROM notifications
            WHERE device_id = ? $removedFilter
            ORDER BY received_at DESC
            LIMIT ?
        """.trimIndent()

        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, deviceId)
            ps.setInt(2, limit)
            ps.executeQuery().use { rs ->
                val result = mutableListOf<StoredNotification>()
                while (rs.next()) {
                    result += rs.toStoredNotification()
                }
                result
            }
        }
    }

    fun clearNotifications(deviceId: String? = null) = synchronized(lock) {
        if (deviceId == null) {
            connection.createStatement().use { stmt ->
                stmt.executeUpdate("DELETE FROM notifications")
            }
        } else {
            connection.prepareStatement("DELETE FROM notifications WHERE device_id = ?").use { ps ->
                ps.setString(1, deviceId)
                ps.executeUpdate()
            }
        }
    }

    override fun close() = synchronized(lock) {
        if (!connection.isClosed) {
            connection.close()
        }
    }

    private fun ResultSet.toTrustedDeviceRecord(): TrustedDeviceRecord = TrustedDeviceRecord(
        deviceId = getString("device_id"),
        name = getString("name"),
        certFp = getString("cert_fp"),
        createdAt = getLong("created_at"),
    )

    private fun ResultSet.toStoredNotification(): StoredNotification = StoredNotification(
        deviceId = getString("device_id"),
        notificationId = getInt("notification_id"),
        packageName = getString("package_name"),
        appName = getString("app_name"),
        title = getString("title"),
        text = getString("text"),
        receivedAt = getLong("received_at"),
        isRemoved = getInt("is_removed") != 0,
    )

    companion object {
        fun open(dbPath: Path): DesktopDatabase {
            dbPath.parent?.let { Files.createDirectories(it) }
            val connection = DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}")
            return DesktopDatabase(connection, inMemory = false)
        }

        fun openInMemory(): DesktopDatabase {
            val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
            return DesktopDatabase(connection, inMemory = true)
        }

        fun defaultDatabasePath(): Path {
            val osName = System.getProperty("os.name").orEmpty().lowercase()
            val baseDir = when {
                osName.contains("win") -> {
                    val localAppData = System.getenv("LOCALAPPDATA")
                    if (!localAppData.isNullOrBlank()) {
                        Paths.get(localAppData, "CrossSync")
                    } else {
                        Paths.get(System.getProperty("user.home"), "AppData", "Local", "CrossSync")
                    }
                }
                else -> {
                    val xdgData = System.getenv("XDG_DATA_HOME")
                    if (!xdgData.isNullOrBlank()) {
                        Paths.get(xdgData, "crosssync")
                    } else {
                        Paths.get(System.getProperty("user.home"), ".local", "share", "crosssync")
                    }
                }
            }
            return baseDir.resolve("crosssync.db")
        }
    }
}