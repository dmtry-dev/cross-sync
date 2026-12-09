package ru.chuvsu.crosssync.core.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.crypto.PinningTrustManager
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class TlsServerTransport(
    identity: DeviceIdentity,
    private val port: Int = TransportDefaults.DEFAULT_PORT,
    private val bindAddress: InetAddress? = null,
    trustPolicy: PeerTrustPolicy = PeerTrustPolicy.ACCEPT_FOR_POST_HANDSHAKE_AUTH,
    private val handshakeTimeoutMs: Int = TransportDefaults.DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val maxPayloadBytes: Int = FrameIO.DEFAULT_MAX_PAYLOAD_BYTES,
    private val onHandshakeError: (Throwable) -> Unit = {},
) : ServerTransport {

    private val sslContext = TlsContextFactory.createTls13Context(
        identity = identity,
        trustManager = PinningTrustManager(trustPolicy),
    )
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var serverSocket: SSLServerSocket? = null

    @Volatile
    private var acceptJob: Job? = null

    override val boundPort: Int
        get() = serverSocket?.localPort
            ?: error("TlsServerTransport has not been started")

    /**
     * Синхронно биндит серверный сокет (после возврата boundPort уже доступен, в т.ч. при port = 0)
     * и запускает цикл приёма подключений в переданном CoroutineScope.
     * Соединение автоматически закрывается при завершении onConnection.
     */
    override fun start(
        scope: CoroutineScope,
        onConnection: suspend (PeerConnection) -> Unit,
    ): Job {
        check(!closed.get()) { "TlsServerTransport is already closed" }
        check(started.compareAndSet(false, true)) { "TlsServerTransport is already started" }

        val socket = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            enabledProtocols = arrayOf(TransportDefaults.TLS_PROTOCOL)
            needClientAuth = true
            val address = if (bindAddress != null) {
                InetSocketAddress(bindAddress, port)
            } else {
                InetSocketAddress(port)
            }
            bind(address)
        }
        serverSocket = socket

        val job = scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed.get()) {
                    val clientSocket = try {
                        socket.accept() as SSLSocket
                    } catch (e: IOException) {
                        if (closed.get() || !isActive) break
                        onHandshakeError(e)
                        continue
                    }

                    launch(Dispatchers.IO) {
                        handleAcceptedSocket(clientSocket, onConnection)
                    }
                }
            } finally {
                runCatching { socket.close() }
            }
        }

        job.invokeOnCompletion {
            close()
        }
        acceptJob = job
        return job
    }

    private suspend fun handleAcceptedSocket(
        clientSocket: SSLSocket,
        onConnection: suspend (PeerConnection) -> Unit,
    ) {
        val connection = try {
            clientSocket.tcpNoDelay = true
            clientSocket.enabledProtocols = arrayOf(TransportDefaults.TLS_PROTOCOL)
            clientSocket.needClientAuth = true
            clientSocket.soTimeout = handshakeTimeoutMs
            clientSocket.startHandshake()
            clientSocket.soTimeout = 0
            TlsPeerConnection.fromHandshakedSocket(clientSocket, maxPayloadBytes)
        } catch (e: CancellationException) {
            runCatching { clientSocket.close() }
            throw e
        } catch (t: Throwable) {
            runCatching { clientSocket.close() }
            onHandshakeError(t)
            return
        }

        connection.use { peer ->
            onConnection(peer)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { serverSocket?.close() }
            acceptJob?.cancel()
        }
    }
}