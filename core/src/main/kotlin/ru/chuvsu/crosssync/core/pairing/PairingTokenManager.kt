package ru.chuvsu.crosssync.core.pairing

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class PairingToken(
    val value: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs > expiresAtMs
}

enum class PairingTokenStatus {
    VALID,
    EXPIRED,
    INVALID,
}

/**
 * Управляет одноразовыми токенами сопряжения (TTL по умолчанию 60 с).
 * Потокобезопасен; использует криптостойкий генератор и constant-time сравнение.
 */
class PairingTokenManager(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
    }

    private val lock = Any()
    private val tokens = LinkedHashMap<String, PairingToken>()

    /**
     * Выпускает новый одноразовый токен.
     * По умолчанию аннулирует предыдущие неиспользованные токены (актуально при перегенерации QR).
     */
    fun issueToken(invalidatePrevious: Boolean = true): PairingToken = synchronized(lock) {
        val now = clock()
        if (invalidatePrevious) {
            tokens.clear()
        } else {
            purgeExpiredLocked(now)
        }

        val value = generateTokenValue()
        val token = PairingToken(
            value = value,
            issuedAtMs = now,
            expiresAtMs = now + ttlMs,
        )
        tokens[value] = token
        token
    }

    /**
     * Атомарно проверяет и сжигает токен (одноразовое использование).
     */
    fun consume(candidate: String): PairingTokenStatus = synchronized(lock) {
        if (candidate.isBlank()) {
            return@synchronized PairingTokenStatus.INVALID
        }

        val now = clock()
        val candidateBytes = candidate.encodeToByteArray()

        var matchedKey: String? = null
        var matchedToken: PairingToken? = null
        for ((key, token) in tokens) {
            if (MessageDigest.isEqual(key.encodeToByteArray(), candidateBytes)) {
                matchedKey = key
                matchedToken = token
            }
        }

        if (matchedKey == null || matchedToken == null) {
            purgeExpiredLocked(now)
            return@synchronized PairingTokenStatus.INVALID
        }

        tokens.remove(matchedKey)
        purgeExpiredLocked(now)

        if (matchedToken.isExpired(now)) {
            PairingTokenStatus.EXPIRED
        } else {
            PairingTokenStatus.VALID
        }
    }

    fun revokeAll() = synchronized(lock) {
        tokens.clear()
    }

    fun activeTokenCount(): Int = synchronized(lock) {
        purgeExpiredLocked(clock())
        tokens.size
    }

    private fun purgeExpiredLocked(nowMs: Long) {
        val iterator = tokens.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.isExpired(nowMs)) {
                iterator.remove()
            }
        }
    }

    private fun generateTokenValue(): String {
        val bytes = ByteArray(TOKEN_ENTROPY_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 60_000L
        private const val TOKEN_ENTROPY_BYTES: Int = 18 // 144 бита -> 24 символа URL-safe Base64
    }
}