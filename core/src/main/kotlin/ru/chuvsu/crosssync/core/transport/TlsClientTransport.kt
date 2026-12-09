package ru.chuvsu.crosssync.core.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.PeerTrustPolicy
import ru.chuvsu.crosssync.core.crypto.PinningTrustManager
import java.net.InetSocketAddress
import javax.net.ssl.SSLSocket

class TlsClientTransport(
    identity: DeviceIdentity,
    trustPolicy: PeerTrustPolicy,
    private val handshakeTimeoutMs: Int = TransportDefaults.DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val maxPayloadBytes: Int = FrameIO.DEFAULT_MAX_PAYLOAD_BYTES,
) : ClientTransport {

    private val sslContext = TlsContextFactory.createTls13Context(
        identity = identity,
        trustManager = PinningTrustManager(trustPolicy),
    )

    override suspend fun connect(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
    ): PeerConnection = withContext(Dispatchers.IO) {
        val socket = sslContext.socketFactory.createSocket() as SSLSocket
        try {
            socket.tcpNoDelay = true
            socket.enabledProtocols = arrayOf(TransportDefaults.TLS_PROTOCOL)
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.soTimeout = handshakeTimeoutMs
            socket.startHandshake()
            socket.soTimeout = 0
            TlsPeerConnection.fromHandshakedSocket(socket, maxPayloadBytes)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }
}