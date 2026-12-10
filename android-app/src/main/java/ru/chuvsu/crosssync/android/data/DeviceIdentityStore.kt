package ru.chuvsu.crosssync.android.data

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.IdentityManager
import java.nio.file.Path

class DeviceIdentityStore private constructor(
    appContext: Context,
) {
    val keystorePath: Path = appContext.filesDir.toPath().resolve(KEYSTORE_FILE_NAME)

    private val lock = Any()

    @Volatile
    private var cachedIdentity: DeviceIdentity? = null

    /**
     * Загружает существующий identity.p12 или создаёт новый EC P-256 сертификат.
     * Выполняет дисковый ввод-вывод — из UI вызывать через suspend-версию [getOrCreate].
     */
    fun getOrCreateBlocking(): DeviceIdentity {
        cachedIdentity?.let { return it }
        return synchronized(lock) {
            cachedIdentity?.let { return it }
            val identity = IdentityManager.loadOrCreate(
                keystorePath = keystorePath,
                commonName = deviceDisplayName(),
            )
            cachedIdentity = identity
            identity
        }
    }

    suspend fun getOrCreate(): DeviceIdentity = withContext(Dispatchers.IO) {
        getOrCreateBlocking()
    }

    /**
     * Человекочитаемое имя телефона для CN сертификата и поля PairRequest.device_name.
     */
    fun deviceDisplayName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val combined = when {
            model.isEmpty() && manufacturer.isEmpty() -> DEFAULT_DEVICE_NAME
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return combined.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase() else ch.toString()
        }
    }

    companion object {
        private const val KEYSTORE_FILE_NAME = "identity.p12"
        private const val DEFAULT_DEVICE_NAME = "CrossSync Android"

        @Volatile
        private var instance: DeviceIdentityStore? = null

        fun getInstance(context: Context): DeviceIdentityStore =
            instance ?: synchronized(this) {
                instance ?: DeviceIdentityStore(context.applicationContext).also { instance = it }
            }

        fun shortDeviceId(deviceId: String): String = deviceId.take(12)
    }
}