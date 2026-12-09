package ru.chuvsu.crosssync.core.session

import ru.chuvsu.crosssync.core.codec.MessageCodec
import ru.chuvsu.crosssync.core.codec.ProtobufCodec
import ru.chuvsu.crosssync.core.transport.PeerConnection
import ru.chuvsu.crosssync.protocol.Envelope
import java.util.concurrent.ConcurrentHashMap

data class DeviceSession(
    val deviceId: String,
    val deviceName: String,
    val connection: PeerConnection,
    val connectedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Потокобезопасный реестр активных клиентских сессий для топологии «звезда».
 */
class SessionRegistry {

    private val sessions = ConcurrentHashMap<String, DeviceSession>()

    /**
     * Регистрирует сессию устройства. Если устройство уже было подключено,
     * закрывает предыдущее соединение и возвращает заменённую сессию.
     */
    fun register(session: DeviceSession): DeviceSession? {
        val previous = sessions.put(session.deviceId, session)
        if (previous != null && previous.connection !== session.connection) {
            runCatching { previous.connection.close() }
        }
        return previous
    }

    /**
     * Удаляет сессию. Если передан конкретный connection, удаление происходит только
     * при совпадении ссылки — это защищает новую сессию от гонки при закрытии старого сокета.
     */
    fun unregister(deviceId: String, connection: PeerConnection? = null): Boolean {
        if (connection == null) {
            return sessions.remove(deviceId) != null
        }
        val current = sessions[deviceId] ?: return false
        if (current.connection !== connection) {
            return false
        }
        return sessions.remove(deviceId, current)
    }

    fun get(deviceId: String): DeviceSession? = sessions[deviceId]

    fun allSessions(): List<DeviceSession> = sessions.values.toList()

    fun connectedDeviceIds(): Set<String> = sessions.keys.toSet()

    fun size(): Int = sessions.size

    fun contains(deviceId: String): Boolean = sessions.containsKey(deviceId)

    /**
     * Рассылает сообщение всем подключённым устройствам (кроме excludeDeviceId).
     * Возвращает карту ошибок доставки (deviceId -> Throwable), не прерывая рассылку остальным.
     */
    suspend fun broadcast(
        envelope: Envelope,
        codec: MessageCodec = ProtobufCodec,
        excludeDeviceId: String? = null,
    ): Map<String, Throwable> {
        val failures = LinkedHashMap<String, Throwable>()
        for (session in sessions.values) {
            if (excludeDeviceId != null && session.deviceId == excludeDeviceId) {
                continue
            }
            try {
                session.connection.send(envelope, codec)
            } catch (t: Throwable) {
                failures[session.deviceId] = t
            }
        }
        return failures
    }

    fun closeAll() {
        val snapshot = sessions.values.toList()
        sessions.clear()
        for (session in snapshot) {
            runCatching { session.connection.close() }
        }
    }
}