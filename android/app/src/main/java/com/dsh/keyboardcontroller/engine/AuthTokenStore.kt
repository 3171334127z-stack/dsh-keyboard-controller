package com.dsh.keyboardcontroller.engine

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Generates and verifies cryptographically random local Bearer tokens using constant-time comparison.
 */
object AuthTokenHelper {
    private val secureRandom = SecureRandom()

    fun generateToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun constantTimeEquals(expected: String, actual: String): Boolean {
        if (expected.isEmpty() || actual.isEmpty()) return false
        val a = expected.toByteArray(StandardCharsets.UTF_8)
        val b = actual.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(a, b)
    }

    fun verifyBearerHeader(authorizationHeader: String?, expectedToken: String): Boolean {
        if (authorizationHeader.isNullOrBlank()) return false
        val prefix = "Bearer "
        if (!authorizationHeader.startsWith(prefix, ignoreCase = true)) return false
        val presented = authorizationHeader.substring(prefix.length).trim()
        return constantTimeEquals(expectedToken, presented)
    }

    fun maskToken(token: String): String {
        if (token.length <= 8) return "••••••••"
        return "${token.take(4)}••••••••${token.takeLast(4)}"
    }
}
