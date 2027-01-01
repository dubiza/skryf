package com.dubiza.skryf.core.network

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object CryptoHelpers {
    private val secureRandom = SecureRandom()

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun base64UrlNoPadding(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun randomBase64Url(byteLength: Int): String {
        val buf = ByteArray(byteLength)
        secureRandom.nextBytes(buf)
        return base64UrlNoPadding(buf)
    }

    fun generatePkcePair(): Pair<String, String> {
        val verifier = randomBase64Url(32)
        val challenge = base64UrlNoPadding(sha256Bytes(verifier.toByteArray(StandardCharsets.US_ASCII)))
        return verifier to challenge
    }
}
