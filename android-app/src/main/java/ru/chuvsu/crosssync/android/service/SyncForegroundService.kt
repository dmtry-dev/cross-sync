package ru.chuvsu.crosssync.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.chuvsu.crosssync.android.MainActivity
import ru.chuvsu.crosssync.android.data.DeviceIdentityStore
import ru.chuvsu.crosssync.android.data.TrustedServerConfig
import ru.chuvsu.crosssync.android.data.TrustedServerStore
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.transport.Frame
import ru.chuvsu.crosssync.core.transport.PeerConnection
import ru.chuvsu.crosssync.core.transport.TlsClientTransport
import ru.chuvsu.crosssync.protocol.Envelope
import ru.chuvsu.crosssync.protocol.Ping
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class SyncForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var identityStore: DeviceIdentityStore
    private lateinit var serverStore: TrustedServerStore
    private lateinit var notificationManager: NotificationManager

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var supervisorJob: Job? = null
    private val reconnectSignal = Channel<Unit>(Channel.CONFLATED)

    override fun onCreate() {
        super.onCreate()
        identityStore = DeviceIdentityStore.getInstance(this)
        serverStore = TrustedServerStore.getInstance(this)
        notificationManager = getSystemService(NotificationManager::class.java)

        createNotificationChannel()
        registerNetworkObserver()
        startConfigSupervisor()
        Log.i(TAG, "SyncForegroundService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Received ACTION_STOP")
                SyncRuntime.updateState(SyncConnectionState.Disconnected)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_RECONNECT -> {
                promoteToForeground("Переподключение к ПК...")
                Log.i(TAG, "Received ACTION_RECONNECT")
                supervisorJob?.cancel()
                startConfigSupervisor()
                reconnectSignal.trySend(Unit)
            }

            else -> {
                promoteToForeground(formatNotificationText(SyncRuntime.connectionState.value))
                if (supervisorJob == null || supervisorJob?.isActive != true) {
                    startConfigSupervisor()
                }
                reconnectSignal.trySend(Unit)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service dataSync timeout reached (startId=$startId)")
        SyncRuntime.updateState(SyncConnectionState.Disconnected)
        stopSelf(startId)
    }

    override fun onDestroy() {
        Log.i(TAG, "SyncForegroundService destroying")
        unregisterNetworkObserver()
        serviceScope.cancel()
        reconnectSignal.close()
        SyncRuntime.updateState(SyncConnectionState.Disconnected)
        super.onDestroy()
    }

    private fun startConfigSupervisor() {
        supervisorJob?.cancel()
        supervisorJob = serviceScope.launch {
            serverStore.serverFlow
                .distinctUntilChangedBy { cfg ->
                    cfg?.let { Triple(it.serverDeviceId, it.port, it.host) }
                }
                .collectLatest { config ->
                    if (config == null) {
                        publishState(SyncConnectionState.Unpaired)
                        return@collectLatest
                    }
                    runReconnectLoop(config)
                }
        }
    }

    private suspend fun runReconnectLoop(config: TrustedServerConfig) {
        val identity = identityStore.getOrCreate()
        var attempt = 0
        var backoffMs = INITIAL_BACKOFF_MS
        val serverLabel = config.serverName.ifBlank { config.host }

        while (serviceScope.isActive) {
            val connection = connectToServer(identity, config, serverLabel)

            if (connection == null) {
                attempt++
                publishState(
                    SyncConnectionState.Reconnecting(
                        serverName = serverLabel,
                        attempt = attempt,
                        nextDelayMs = backoffMs,
                        lastError = "ПК недоступен (${config.host}:${config.port})",
                    ),
                )
                waitBackoffOrSignal(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }

            val connectedAtMs = System.currentTimeMillis()
            publishState(
                SyncConnectionState.Connected(
                    serverName = serverLabel,
                    host = config.host,
                    port = config.port,
                    connectedAtMs = connectedAtMs,
                ),
            )
            Log.i(TAG, "Connected to $serverLabel at ${config.host}:${config.port}")

            val disconnectReason = runSession(identity, connection)
            Log.w(TAG, "Session with $serverLabel closed: $disconnectReason")

            if (System.currentTimeMillis() - connectedAtMs >= STABLE_SESSION_RESET_MS) {
                attempt = 0
                backoffMs = INITIAL_BACKOFF_MS
            } else {
                attempt++
            }

            publishState(
                SyncConnectionState.Reconnecting(
                    serverName = serverLabel,
                    attempt = attempt.coerceAtLeast(1),
                    nextDelayMs = backoffMs,
                    lastError = disconnectReason,
                ),
            )
            waitBackoffOrSignal(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun connectToServer(
        identity: DeviceIdentity,
        config: TrustedServerConfig,
        serverLabel: String,
    ): PeerConnection? {
        val transport = TlsClientTransport(
            identity = identity,
            trustPolicy = PeerTrustPolicy.pinnedDevice(config.serverDeviceId),
            handshakeTimeoutMs = HANDSHAKE_TIMEOUT_MS,
        )

        publishState(
            SyncConnectionState.Connecting(
                serverName = serverLabel,
                host = config.host,
                port = config.port,
            ),
        )
        return try {
            Log.i(TAG, "Connecting mTLS to ${config.host}:${config.port}")
            transport.connect(
                host = config.host,
                port = config.port,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to connect to ${config.host}:${config.port}: ${e.message}")
            null
        }
    }

    private suspend fun runSession(
        identity: DeviceIdentity,
        connection: PeerConnection,
    ): String {
        val lastActivityMs = AtomicLong(System.currentTimeMillis())

        return try {
            connection.use { conn ->
                coroutineScope {
                    val readerJob = launch {
                        while (isActive) {
                            val frame = conn.receive()
                                ?: throw IOException("Сервер закрыл соединение")
                            lastActivityMs.set(System.currentTimeMillis())
                            handleIncomingFrame(frame)
                        }
                    }

                    val writerJob = launch {
                        for (rawEnvelope in SyncRuntime.outgoingEnvelopes) {
                            val ageMs = System.currentTimeMillis() - rawEnvelope.timestampMs
                            if (rawEnvelope.timestampMs > 0L && ageMs > MAX_QUEUED_EVENT_AGE_MS) {
                                continue
                            }
                            val prepared = if (rawEnvelope.originDeviceId.isBlank()) {
                                rawEnvelope.toBuilder()
                                    .setOriginDeviceId(identity.deviceId)
                                    .build()
                            } else {
                                rawEnvelope
                            }
                            conn.send(prepared)
                        }
                    }

                    val heartbeatJob = launch {
                        // Первый Ping отправляем сразу, чтобы быстро замерить RTT
                        // и убедиться, что сервер принял доверенный сертификат.
                        sendPing(conn, identity.deviceId)
                        while (isActive) {
                            delay(PING_INTERVAL_MS)
                            val silentMs = System.currentTimeMillis() - lastActivityMs.get()
                            if (silentMs > PONG_TIMEOUT_MS) {
                                throw IOException("Таймаут ответа Ping (${silentMs} мс)")
                            }
                            sendPing(conn, identity.deviceId)
                        }
                    }

                    readerJob.join()
                    writerJob.cancel()
                    heartbeatJob.cancel()
                }
            }
            "Соединение завершено"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: e::class.simpleName ?: "Ошибка соединения"
        }
    }

    private suspend fun sendPing(conn: PeerConnection, originDeviceId: String) {
        val pingEnvelope = Envelope.newBuilder()
            .setMessageId(UUID.randomUUID().toString())
            .setTimestampMs(System.currentTimeMillis())
            .setOriginDeviceId(originDeviceId)
            .setPing(
                Ping.newBuilder()
                    .setSentAtNs(System.nanoTime())
                    .build(),
            )
            .build()
        conn.send(pingEnvelope)
    }

    private fun handleIncomingFrame(frame: Frame) {
        val envelope = frame.envelope
        when {
            envelope.hasPing() -> {
                val sentAtNs = envelope.ping.sentAtNs
                if (sentAtNs > 0L) {
                    val rttMs = ((System.nanoTime() - sentAtNs) / 1_000_000L).coerceAtLeast(0L)
                    SyncRuntime.updateRtt(rttMs)
                    Log.i(TAG, "Heartbeat pong received: rtt=${rttMs}ms")
                }
            }

            envelope.hasPairResponse() && !envelope.pairResponse.accepted -> {
                val reason = envelope.pairResponse.reason.ifBlank { "доступ отозван" }
                throw IOException("Сервер отклонил устройство: $reason")
            }

            else -> {
                Log.d(TAG, "Received frame payload=${envelope.payloadCase}")
            }
        }
    }

    private suspend fun waitBackoffOrSignal(delayMs: Long) {
        while (reconnectSignal.tryReceive().isSuccess) {
            // Сбрасываем накопленные сигналы до начала ожидания.
        }
        withTimeoutOrNull(delayMs) {
            reconnectSignal.receive()
        }
    }

    private fun publishState(state: SyncConnectionState) {
        SyncRuntime.updateState(state)
        notificationManager.notify(
            NOTIFICATION_ID,
            buildNotification(formatNotificationText(state)),
        )
    }

    private fun promoteToForeground(contentText: String) {
        val notification = buildNotification(contentText)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("CrossSync")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Синхронизация CrossSync",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Постоянное зашифрованное соединение с ПК"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun formatNotificationText(state: SyncConnectionState): String = when (state) {
        SyncConnectionState.Disconnected -> "Синхронизация остановлена"
        SyncConnectionState.Unpaired -> "ПК не сопряжён"
        is SyncConnectionState.Connecting -> "Подключение к ${state.serverName}..."
        is SyncConnectionState.Connected -> "Подключено к ${state.serverName} (${state.host})"
        is SyncConnectionState.Reconnecting ->
            "Переподключение к ${state.serverName} (попытка ${state.attempt})..."
    }

    private fun registerNetworkObserver() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "Network available, waking reconnect loop")
                reconnectSignal.trySend(Unit)
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        runCatching {
            cm.registerNetworkCallback(request, callback)
            connectivityManager = cm
            networkCallback = callback
        }.onFailure { e ->
            Log.w(TAG, "Failed to register network callback", e)
        }
    }

    private fun unregisterNetworkObserver() {
        val cm = connectivityManager ?: return
        val cb = networkCallback ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
        connectivityManager = null
        networkCallback = null
    }

    companion object {
        const val CHANNEL_ID = "crosssync_service_channel"
        const val NOTIFICATION_ID = 1001

        private const val TAG = "CrossSyncService"
        private const val ACTION_START = "ru.chuvsu.crosssync.android.action.START"
        private const val ACTION_RECONNECT = "ru.chuvsu.crosssync.android.action.RECONNECT"
        private const val ACTION_STOP = "ru.chuvsu.crosssync.android.action.STOP"

        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val PING_INTERVAL_MS = 15_000L
        private const val PONG_TIMEOUT_MS = 35_000L
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val STABLE_SESSION_RESET_MS = 5_000L
        private const val MAX_QUEUED_EVENT_AGE_MS = 120_000L

        fun start(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun reconnect(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_RECONNECT)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}