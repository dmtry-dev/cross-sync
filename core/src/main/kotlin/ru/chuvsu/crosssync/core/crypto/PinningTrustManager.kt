package ru.chuvsu.crosssync.core.crypto

import java.net.Socket
import java.security.GeneralSecurityException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager

fun interface PeerTrustPolicy {
    fun isTrusted(deviceId: String, certificate: X509Certificate): Boolean

    companion object {
        /**
         * Принимает любой структурно и криптографически валидный самоподписанный сертификат CrossSync.
         * Используется на сервере с needClientAuth = true: доверие проверяется сразу после TLS-хендшейка
         * (через таблицу trusted_devices или одноразовый QR-токен).
         */
        val ACCEPT_FOR_POST_HANDSHAKE_AUTH: PeerTrustPolicy = PeerTrustPolicy { _, _ -> true }

        /**
         * Строгий пиннинг на конкретный device_id (например, полученный из QR-кода при сопряжении).
         */
        fun pinnedDevice(expectedDeviceId: String): PeerTrustPolicy {
            val normalized = expectedDeviceId.lowercase()
            return PeerTrustPolicy { deviceId, _ ->
                deviceId.equals(normalized, ignoreCase = true)
            }
        }

        /**
         * Проверка по актуальному набору доверенных device_id (TOFU-хранилище).
         */
        fun pinnedDevices(trustedIdsProvider: () -> Set<String>): PeerTrustPolicy =
            PeerTrustPolicy { deviceId, _ ->
                trustedIdsProvider().any { it.equals(deviceId, ignoreCase = true) }
            }
    }
}

class PinningTrustManager(
    private val policy: PeerTrustPolicy,
) : X509ExtendedTrustManager() {

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyPeer(chain)
    }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?,
    ) {
        verifyPeer(chain)
    }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?,
    ) {
        verifyPeer(chain)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyPeer(chain)
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?,
    ) {
        verifyPeer(chain)
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?,
    ) {
        verifyPeer(chain)
    }

    /**
     * Пустой список CA-эмитентов: в TLS 1.3 CertificateRequest клиент сможет
     * отправить свой самоподписанный сертификат без фильтрации по CA.
     */
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    fun asTrustManagers(): Array<TrustManager> = arrayOf(this)

    private fun verifyPeer(chain: Array<out X509Certificate>?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Peer certificate chain is empty")
        }

        val leaf = chain[0]

        // 1. Проверка срока действия сертификата
        leaf.checkValidity()

        // 2. Проверка криптографической самоподписи
        try {
            leaf.verify(leaf.publicKey)
        } catch (e: GeneralSecurityException) {
            throw CertificateException("Peer self-signed certificate signature is invalid", e)
        }

        // 3. Проверка консистентности device_id = SHA-256(DER(SPKI)) и SAN URI
        val computedDeviceId = IdentityManager.computeDeviceId(leaf)
        val sanDeviceId = IdentityManager.extractSanDeviceId(leaf)
        if (sanDeviceId == null || !sanDeviceId.equals(computedDeviceId, ignoreCase = true)) {
            throw CertificateException(
                "Peer SAN device_id ($sanDeviceId) does not match SPKI SHA-256 ($computedDeviceId)"
            )
        }

        // 4. Применение политики доверия (TOFU / pin / post-handshake)
        if (!policy.isTrusted(computedDeviceId, leaf)) {
            throw CertificateException("Untrusted peer device_id: $computedDeviceId")
        }
    }
}