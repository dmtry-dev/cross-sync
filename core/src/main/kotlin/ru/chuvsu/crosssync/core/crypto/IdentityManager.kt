package ru.chuvsu.crosssync.core.crypto

import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import javax.net.ssl.KeyManagerFactory

class DeviceIdentity(
    val deviceId: String,
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val publicKey: PublicKey,
    private val keyStore: KeyStore,
    keyStorePassword: CharArray,
) {
    private val passwordCopy: CharArray = keyStorePassword.copyOf()

    fun createKeyManagerFactory(): KeyManagerFactory {
        return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, passwordCopy)
        }
    }
}

object IdentityManager {

    const val SAN_URI_PREFIX: String = "urn:sync-device:"
    private const val KEYSTORE_TYPE = "PKCS12"
    private const val KEY_ALIAS = "crosssync-identity"
    private const val EC_CURVE = "secp256r1"
    private const val SIGNING_ALGORITHM = "SHA256withECDSA"
    private const val SAN_URI_TYPE = 6
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val DEFAULT_PASSWORD = "crosssync-local-keystore".toCharArray()
    private val secureRandom = SecureRandom()

    fun loadOrCreate(
        keystorePath: Path,
        password: CharArray = DEFAULT_PASSWORD,
        commonName: String = "CrossSync Device",
        validityDays: Long = 3650L,
    ): DeviceIdentity {
        if (Files.exists(keystorePath)) {
            return load(keystorePath, password)
        }

        val identity = generateInMemory(
            password = password,
            commonName = commonName,
            validityDays = validityDays,
        )
        keystorePath.parent?.let { Files.createDirectories(it) }
        Files.newOutputStream(keystorePath).use { out ->
            val ks = buildKeyStore(identity.privateKey, identity.certificate, password)
            ks.store(out, password)
        }
        return identity
    }

    fun load(
        keystorePath: Path,
        password: CharArray = DEFAULT_PASSWORD,
    ): DeviceIdentity {
        val ks = KeyStore.getInstance(KEYSTORE_TYPE)
        Files.newInputStream(keystorePath).use { input ->
            ks.load(input, password)
        }

        val privateKey = ks.getKey(KEY_ALIAS, password) as? PrivateKey
            ?: error("Private key '$KEY_ALIAS' not found in $keystorePath")
        val certificate = ks.getCertificate(KEY_ALIAS) as? X509Certificate
            ?: error("Certificate '$KEY_ALIAS' not found in $keystorePath")

        val deviceId = computeDeviceId(certificate)
        val sanDeviceId = extractSanDeviceId(certificate)
        require(sanDeviceId == deviceId) {
            "SAN device_id ($sanDeviceId) does not match SPKI SHA-256 ($deviceId)"
        }

        return DeviceIdentity(
            deviceId = deviceId,
            certificate = certificate,
            privateKey = privateKey,
            publicKey = certificate.publicKey,
            keyStore = ks,
            keyStorePassword = password,
        )
    }

    fun generateInMemory(
        password: CharArray = DEFAULT_PASSWORD,
        commonName: String = "CrossSync Device",
        validityDays: Long = 3650L,
    ): DeviceIdentity {
        val keyPair = generateEcKeyPair()
        val deviceId = computeDeviceId(keyPair.public)
        val certificate = buildSelfSignedCertificate(
            keyPair = keyPair,
            deviceId = deviceId,
            commonName = commonName,
            validityDays = validityDays,
        )
        val ks = buildKeyStore(keyPair.private, certificate, password)

        return DeviceIdentity(
            deviceId = deviceId,
            certificate = certificate,
            privateKey = keyPair.private,
            publicKey = keyPair.public,
            keyStore = ks,
            keyStorePassword = password,
        )
    }

    /**
     * Вычисляет device_id = SHA-256(DER(SubjectPublicKeyInfo)) в hex (нижний регистр).
     * В JCA метод PublicKey.encoded возвращает именно DER-представление SPKI.
     */
    fun computeDeviceId(publicKey: PublicKey): String {
        val spkiDer = publicKey.encoded
            ?: error("Public key does not support DER SPKI encoding")
        val digest = MessageDigest.getInstance("SHA-256").digest(spkiDer)
        return toLowerHex(digest)
    }

    fun computeDeviceId(certificate: X509Certificate): String =
        computeDeviceId(certificate.publicKey)

    fun extractSanDeviceId(certificate: X509Certificate): String? {
        val sans = certificate.subjectAlternativeNames ?: return null
        for (entry in sans) {
            val type = entry.getOrNull(0) as? Int ?: continue
            val value = entry.getOrNull(1) as? String ?: continue
            if (type == SAN_URI_TYPE && value.startsWith(SAN_URI_PREFIX)) {
                return value.removePrefix(SAN_URI_PREFIX)
            }
        }
        return null
    }

    private fun generateEcKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(EC_CURVE), secureRandom)
        return generator.generateKeyPair()
    }

    private fun buildSelfSignedCertificate(
        keyPair: KeyPair,
        deviceId: String,
        commonName: String,
        validityDays: Long,
    ): X509Certificate {
        val subject = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, commonName)
            .build()

        val now = Instant.now()
        val notBefore = Date.from(now.minus(1, ChronoUnit.DAYS))
        val notAfter = Date.from(now.plus(validityDays, ChronoUnit.DAYS))
        val serial = BigInteger(127, secureRandom).add(BigInteger.ONE)

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public,
        )

        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
        builder.addExtension(
            Extension.extendedKeyUsage,
            false,
            ExtendedKeyUsage(arrayOf(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth)),
        )
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, "$SAN_URI_PREFIX$deviceId")),
        )

        val signer = JcaContentSignerBuilder(SIGNING_ALGORITHM).build(keyPair.private)
        val holder = builder.build(signer)
        return JcaX509CertificateConverter().getCertificate(holder)
    }

    private fun buildKeyStore(
        privateKey: PrivateKey,
        certificate: X509Certificate,
        password: CharArray,
    ): KeyStore {
        return KeyStore.getInstance(KEYSTORE_TYPE).apply {
            load(null, null)
            setKeyEntry(KEY_ALIAS, privateKey, password, arrayOf(certificate))
        }
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}