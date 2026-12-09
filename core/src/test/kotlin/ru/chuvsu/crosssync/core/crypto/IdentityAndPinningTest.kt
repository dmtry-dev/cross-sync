package ru.chuvsu.crosssync.core.crypto

import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigInteger
import java.net.Socket
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import javax.net.ssl.SSLEngine

class IdentityAndPinningTest {

    @Test
    fun `generates ECDSA P-256 self-signed cert with matching SPKI device_id in SAN`() {
        val identity = IdentityManager.generateInMemory(commonName = "Test PC")

        assertEquals(64, identity.deviceId.length)
        assertTrue(identity.deviceId.matches(Regex("^[0-9a-f]{64}$")))
        assertTrue(identity.publicKey is ECPublicKey)
        assertEquals(256, (identity.publicKey as ECPublicKey).params.order.bitLength())
        assertEquals(identity.deviceId, IdentityManager.computeDeviceId(identity.certificate))
        assertEquals(identity.deviceId, IdentityManager.extractSanDeviceId(identity.certificate))
        assertDoesNotThrow { identity.certificate.verify(identity.publicKey) }
        assertDoesNotThrow { identity.createKeyManagerFactory() }
    }

    @Test
    fun `loadOrCreate persists PKCS12 keystore and reloads identical identity`(@TempDir tempDir: Path) {
        val keystoreFile = tempDir.resolve("identity.p12")

        val created = IdentityManager.loadOrCreate(keystoreFile, commonName = "Pixel 8")
        val reloaded = IdentityManager.loadOrCreate(keystoreFile, commonName = "Ignored On Reload")

        assertEquals(created.deviceId, reloaded.deviceId)
        assertEquals(created.certificate, reloaded.certificate)
        assertEquals(created.publicKey, reloaded.publicKey)
    }

    @Test
    fun `pinning trust manager accepts pinned device and rejects unknown MITM device`() {
        val server = IdentityManager.generateInMemory(commonName = "Server")
        val attacker = IdentityManager.generateInMemory(commonName = "MITM")

        val trustManager = PinningTrustManager(PeerTrustPolicy.pinnedDevice(server.deviceId))

        assertDoesNotThrow {
            trustManager.checkServerTrusted(arrayOf(server.certificate), "ECDHE_ECDSA", null as Socket?)
            trustManager.checkServerTrusted(arrayOf(server.certificate), "ECDHE_ECDSA", null as SSLEngine?)
        }

        assertThrows(CertificateException::class.java) {
            trustManager.checkServerTrusted(arrayOf(attacker.certificate), "ECDHE_ECDSA")
        }
    }

    @Test
    fun `post-handshake policy accepts any valid self-signed peer cert`() {
        val clientA = IdentityManager.generateInMemory(commonName = "Phone A")
        val clientB = IdentityManager.generateInMemory(commonName = "Phone B")
        val serverTm = PinningTrustManager(PeerTrustPolicy.ACCEPT_FOR_POST_HANDSHAKE_AUTH)

        assertDoesNotThrow {
            serverTm.checkClientTrusted(arrayOf(clientA.certificate), "ECDHE_ECDSA")
            serverTm.checkClientTrusted(arrayOf(clientB.certificate), "ECDHE_ECDSA")
        }
        assertEquals(0, serverTm.acceptedIssuers.size)
    }

    @Test
    fun `dynamic TOFU set trusts device after pinning`() {
        val trustedIds = mutableSetOf<String>()
        val phone = IdentityManager.generateInMemory(commonName = "Phone")
        val tm = PinningTrustManager(PeerTrustPolicy.pinnedDevices { trustedIds })

        assertThrows(CertificateException::class.java) {
            tm.checkClientTrusted(arrayOf(phone.certificate), "ECDHE_ECDSA")
        }

        trustedIds.add(phone.deviceId)

        assertDoesNotThrow {
            tm.checkClientTrusted(arrayOf(phone.certificate), "ECDHE_ECDSA")
        }
    }

    @Test
    fun `rejects empty chain, expired cert, and mismatched SAN`() {
        val tm = PinningTrustManager(PeerTrustPolicy.ACCEPT_FOR_POST_HANDSHAKE_AUTH)

        assertThrows(CertificateException::class.java) {
            tm.checkClientTrusted(emptyArray(), "ECDHE_ECDSA")
        }

        val expiredCert = buildCustomSelfSignedCert(
            notBefore = Instant.now().minus(10, ChronoUnit.DAYS),
            notAfter = Instant.now().minus(1, ChronoUnit.DAYS),
            overrideSan = null,
        )
        assertThrows(CertificateException::class.java) {
            tm.checkClientTrusted(arrayOf(expiredCert), "ECDHE_ECDSA")
        }

        val wrongSanCert = buildCustomSelfSignedCert(
            notBefore = Instant.now().minus(1, ChronoUnit.DAYS),
            notAfter = Instant.now().plus(10, ChronoUnit.DAYS),
            overrideSan = "${IdentityManager.SAN_URI_PREFIX}${"0".repeat(64)}",
        )
        assertThrows(CertificateException::class.java) {
            tm.checkClientTrusted(arrayOf(wrongSanCert), "ECDHE_ECDSA")
        }
    }

    private fun buildCustomSelfSignedCert(
        notBefore: Instant,
        notAfter: Instant,
        overrideSan: String?,
    ): X509Certificate {
        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }
        val kp = kpg.generateKeyPair()
        val subject = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "Custom").build()
        val sanUri = overrideSan ?: "${IdentityManager.SAN_URI_PREFIX}${IdentityManager.computeDeviceId(kp.public)}"

        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(42),
            Date.from(notBefore),
            Date.from(notAfter),
            subject,
            kp.public,
        )
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, sanUri)),
        )
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }
}