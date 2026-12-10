package ru.chuvsu.crosssync.android.service

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.NotificationEvent
import java.util.UUID

sealed interface SyncConnectionState {
    data object Disconnected : SyncConnectionState

    data object Unpaired : SyncConnectionState

    data class Connecting(
        val serverName: String,
        val host: String,
        val port: Int,
    ) : SyncConnectionState

    data class Connected(
        val serverName: String,
        val host: String,
        val port: Int,
        val connectedAtMs: Long = System.currentTimeMillis(),
    ) : SyncConnectionState

    data class Reconnecting(
        val serverName: String,
        val attempt: Int,
        val nextDelayMs: Long,
        val lastError: String? = null,
    ) : SyncConnectionState
}

object SyncRuntime {
    private const val OUTGOING_QUEUE_CAPACITY = 64

    private val _connectionState = MutableStateFlow<SyncConnectionState>(
        SyncConnectionState.Disconnected,
    )
    val connectionState: StateFlow<SyncConnectionState> = _connectionState.asStateFlow()

    private val _lastRttMs = MutableStateFlow<Long?>(null)
    val lastRttMs: StateFlow<Long?> = _lastRttMs.asStateFlow()

    private val outgoingChannel = Channel<Envelope>(
        capacity = OUTGOING_QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    internal val outgoingEnvelopes: ReceiveChannel<Envelope>
        get() = outgoingChannel

    fun enqueueEnvelope(envelope: Envelope): Boolean {
        return outgoingChannel.trySend(envelope).isSuccess
    }

    /**
     * Помещает NotificationEvent в очередь отправки.
     * Поле origin_device_id заполняется сервисом автоматически, если оно пустое.
     */
    fun enqueueNotification(event: NotificationEvent): Boolean {
        val envelope = Envelope.newBuilder()
            .setMessageId(UUID.randomUUID().toString())
            .setTimestampMs(System.currentTimeMillis())
            .setNotification(event)
            .build()
        return enqueueEnvelope(envelope)
    }

    internal fun updateState(state: SyncConnectionState) {
        _connectionState.value = state
        if (state !is SyncConnectionState.Connected) {
            _lastRttMs.value = null
        }
    }

    internal fun updateRtt(rttMs: Long) {
        _lastRttMs.value = rttMs
    }
}