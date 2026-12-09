package ru.chuvsu.crosssync.core.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.chuvsu.crosssync.core.codec.MessageCodec
import ru.chuvsu.crosssync.core.codec.ProtobufCodec
import ru.chuvsu.crosssync.core.crypto.DeviceIdentity
import ru.chuvsu.crosssync.core.crypto.IdentityManager
import ru.chuvsu.crosssync.core.crypto.PinningTrustManager
import ru.chuvsu.crosssync.protocol.Envelope
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.SocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

object TransportDefaults {
    const val DEFAULT_PORT: Int = 51820
    const val TLS_PROTOCOL: String = "TLSv1.3"
    const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 5_000
    const val DEFAULT_HANDSHAKE_TIMEOUT_MS: Int = 10_000
}

interface PeerConnection : Closeable {
    val peerDeviceId: String
    val peerCertificate: X509Certificate
    val remoteAddress: SocketAddress
    val isClosed: Boolean

    suspend fun send(envelope: Envelope, codec: MessageCodec = ProtobufCodec)

    /**
     * Возвращает следующий кадр или null, если соединение закрыто.
     */
    suspend fun receive(): Frame?
}

interface ServerTransport : Closeable {
    val boundPort: Int

    fun start(
        scope: CoroutineScope,
        onConnection: suspend (PeerConnection) -> Unit,
    ): Job
}

interface ClientTransport {
    suspend fun connect(
        host: String,
        port: Int = TransportDefaults.DEFAULT_PORT,
        connectTimeoutMs: Int = TransportDefaults.DEFAULT_CONNECT_TIMEOUT_MS,
    ): PeerConnection
}

internal object TlsContextFactory {
    private val secureRandom = SecureRandom()

    fun createTls13Context(
        identity: DeviceIdentity,
        trustManager: PinningTrustManager,
    ): SSLContext {
        return SSLContext.getInstance(TransportDefaults.TLS_PROTOCOL).apply {
            init(
                identity.createKeyManagerFactory().keyManagers,
                trustManager.asTrustManagers(),
                secureRandom,
            )
        }
    }
}

internal class TlsPeerConnection(
    private val socket: SSLSocket,
    override val peerCertificate: X509Certificate,
    override val peerDeviceId: String,
    private val maxPayloadBytes: Int = FrameIO.DEFAULT_MAX_PAYLOAD_BYTES,
) : PeerConnection {

    private val closed = AtomicBoolean(false)
    private val writeMutex = Mutex()
    private val readMutex = Mutex()
    private val input = BufferedInputStream(socket.inputStream, 8 * 1024)
    private val output = socket.outputStream

    override val remoteAddress: SocketAddress
        get() = socket.remoteSocketAddress

    override val isClosed: Boolean
        get() = closed.get() || socket.isClosed

    override suspend fun send(envelope: Envelope, codec: MessageCodec) {
        writeMutex.withLock {
            if (isClosed) {
                throw IOException("Connection to $peerDeviceId is closed")
            }
            withContext(Dispatchers.IO) {
                FrameIO.writeFrame(output, envelope, codec, maxPayloadBytes)
            }
        }
    }

    override suspend fun receive(): Frame? {
        return readMutex.withLock {
            if (closed.get()) {
                return@withLock null
            }
            withContext(Dispatchers.IO) {
                try {
                    FrameIO.readFrame(input, maxPayloadBytes)
                } catch (e: IOException) {
                    if (closed.get()) null else throw e
                }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
        }
    }

    companion object {
        fun fromHandshakedSocket(
            socket: SSLSocket,
            maxPayloadBytes: Int = FrameIO.DEFAULT_MAX_PAYLOAD_BYTES,
        ): TlsPeerConnection {
            val cert = socket.session.peerCertificates
                .firstOrNull() as? X509Certificate
                ?: throw IOException("Peer did not present an X.509 certificate")

            val deviceId = IdentityManager.computeDeviceId(cert)
            return TlsPeerConnection(
                socket = socket,
                peerCertificate = cert,
                peerDeviceId = deviceId,
                maxPayloadBytes = maxPayloadBytes,
            )
        }
    }
}