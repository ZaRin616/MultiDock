package com.multidock.app.security

import android.content.Context
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic pairing token (persisted privately), ephemeral 6-digit pairing codes
 * with expiry + brute-force lockout, HMAC-SHA256 challenge-response, and Proxy Basic Auth.
 */
class AuthManager(context: Context? = null, initialToken: String? = null) {
    companion object {
        private const val PREFS_NAME = "multidock_auth_prefs"
        private const val KEY_TOKEN = "pairing_token"
        private const val MAX_PAIR_ATTEMPTS = 3
        private const val DEFAULT_PAIR_TTL_MS = 120_000L
    }

    private val random = SecureRandom()
    private val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    var pairingToken: String = initialToken ?: loadOrCreateToken()
        private set

    @Volatile
    private var activePairCode: String? = null

    @Volatile
    private var pairExpiresAtMs: Long = 0L

    @Volatile
    private var pairFailedAttempts: Int = 0

    private fun loadOrCreateToken(): String {
        val saved = prefs?.getString(KEY_TOKEN, null)
        if (!saved.isNullOrBlank()) return saved
        val fresh = generateToken()
        prefs?.edit()?.putString(KEY_TOKEN, fresh)?.apply()
        return fresh
    }

    fun rotateToken(): String {
        val fresh = generateToken()
        pairingToken = fresh
        prefs?.edit()?.putString(KEY_TOKEN, fresh)?.apply()
        return fresh
    }

    @Synchronized
    fun startPairingWindow(ttlMs: Long = DEFAULT_PAIR_TTL_MS): String {
        val code = "%06d".format(random.nextInt(1_000_000))
        activePairCode = code
        pairExpiresAtMs = System.currentTimeMillis() + ttlMs
        pairFailedAttempts = 0
        return code
    }

    @Synchronized
    fun cancelPairingWindow() {
        activePairCode = null
        pairExpiresAtMs = 0L
        pairFailedAttempts = 0
    }

    @Synchronized
    fun verifyPairingCode(providedCode: String): Boolean {
        val current = activePairCode ?: return false
        if (System.currentTimeMillis() > pairExpiresAtMs) {
            cancelPairingWindow()
            return false
        }
        val normalized = providedCode.replace(Regex("[\\s-]"), "")
        val match = normalized.length == 6 && MessageDigest.isEqual(
            current.toByteArray(StandardCharsets.UTF_8),
            normalized.toByteArray(StandardCharsets.UTF_8),
        )
        if (match) {
            cancelPairingWindow()
            return true
        }
        pairFailedAttempts++
        if (pairFailedAttempts >= MAX_PAIR_ATTEMPTS) {
            cancelPairingWindow()
        }
        return false
    }

    fun generateNonce(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun computeProof(nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairingToken.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(nonce.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verifyProof(nonce: String, proof: String): Boolean {
        if (proof.length != 64) return false
        val expected = computeProof(nonce).toByteArray(StandardCharsets.UTF_8)
        val provided = proof.lowercase().toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expected, provided)
    }

    fun verifyProxyAuthorization(headerValue: String?): Boolean {
        if (headerValue == null || !headerValue.startsWith("Basic ")) return false
        val expectedRaw = "multidock:$pairingToken".toByteArray(StandardCharsets.UTF_8)
        val expectedHeader = "Basic " + Base64.encodeToString(expectedRaw, Base64.NO_WRAP)
        return MessageDigest.isEqual(
            expectedHeader.toByteArray(StandardCharsets.UTF_8),
            headerValue.trim().toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
