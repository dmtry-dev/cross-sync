package ru.chuvsu.crosssync.android.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.chuvsu.crosssync.core.transport.TransportDefaults

data class TrustedServerConfig(
    val serverDeviceId: String,
    val serverName: String = "",
    val host: String,
    val port: Int = TransportDefaults.DEFAULT_PORT,
    val pairedAtMs: Long = System.currentTimeMillis(),
) {
    init {
        require(DEVICE_ID_REGEX.matches(serverDeviceId)) {
            "serverDeviceId must be a 64-char SHA-256 hex string"
        }
        require(port in 1..65535) {
            "port must be in 1..65535, got $port"
        }
        require(host.isNotBlank()) {
            "host must not be blank"
        }
    }

    companion object {
        internal val DEVICE_ID_REGEX = Regex("^[0-9a-fA-F]{64}$")
    }
}

class TrustedServerStore private constructor(
    appContext: Context,
) {
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _serverFlow = MutableStateFlow(readFromPrefs())
    val serverFlow: StateFlow<TrustedServerConfig?> = _serverFlow.asStateFlow()

    fun get(): TrustedServerConfig? = _serverFlow.value

    fun isPaired(): Boolean = _serverFlow.value != null

    /**
     * Сохраняет параметры доверенного ПК.
     * Одноразовый pairing-токен намеренно не сохраняется.
     */
    fun save(config: TrustedServerConfig): TrustedServerConfig {
        val normalized = config.copy(
            serverDeviceId = config.serverDeviceId.lowercase(),
            serverName = config.serverName.trim(),
            host = config.host.trim(),
        )

        synchronized(lock) {
            writeToPrefs(normalized)
            _serverFlow.value = normalized
        }
        return normalized
    }

    fun clear() {
        synchronized(lock) {
            prefs.edit().clear().apply()
            _serverFlow.value = null
        }
    }

    private fun writeToPrefs(config: TrustedServerConfig) {
        prefs.edit()
            .remove(LEGACY_KEY_HOSTS_JSON)
            .putString(KEY_SERVER_DEVICE_ID, config.serverDeviceId)
            .putString(KEY_SERVER_NAME, config.serverName)
            .putString(KEY_HOST, config.host)
            .putInt(KEY_PORT, config.port)
            .putLong(KEY_PAIRED_AT_MS, config.pairedAtMs)
            .apply()
    }

    private fun readFromPrefs(): TrustedServerConfig? {
        val deviceId = prefs.getString(KEY_SERVER_DEVICE_ID, null)?.lowercase() ?: return null
        val host = prefs.getString(KEY_HOST, null)?.trim().orEmpty()
        if (host.isEmpty()) return null

        val port = prefs.getInt(KEY_PORT, TransportDefaults.DEFAULT_PORT)
        val serverName = prefs.getString(KEY_SERVER_NAME, "").orEmpty()
        val pairedAtMs = prefs.getLong(KEY_PAIRED_AT_MS, 0L)

        return runCatching {
            TrustedServerConfig(
                serverDeviceId = deviceId,
                serverName = serverName,
                host = host,
                port = port,
                pairedAtMs = pairedAtMs,
            )
        }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "crosssync_trusted_server"
        private const val KEY_SERVER_DEVICE_ID = "server_device_id"
        private const val KEY_SERVER_NAME = "server_name"
        private const val KEY_HOST = "host"
        private const val LEGACY_KEY_HOSTS_JSON = "hosts_json"
        private const val KEY_PORT = "port"
        private const val KEY_PAIRED_AT_MS = "paired_at_ms"

        @Volatile
        private var instance: TrustedServerStore? = null

        fun getInstance(context: Context): TrustedServerStore =
            instance ?: synchronized(this) {
                instance ?: TrustedServerStore(context.applicationContext).also { instance = it }
            }
    }
}