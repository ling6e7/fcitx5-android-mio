/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.clipcascade

import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
class ClipCryptoTest {

    @Test
    fun sha3_512MatchesFips202Vectors() {
        // FIPS 202 SHA3-512("")
        assertEquals(
            "a69f73cca23a9ac5c8b567dc185a756e97c982164fe25859e0d1dcc1475c80a615b2123af1f5f94c11e3e9402c3ac558f500199d95b6d3e301758586281dcd26",
            ClipCrypto.sha3_512Hex("")
        )
        // FIPS 202 SHA3-512("abc")
        assertEquals(
            "b751850b1a57168a5693cd924b6b096e08f621827444f70d884f5d0240d2712e10e116e9192af3c91a7ec57647e3934057340b4cf408d5a56592f8274eec53f0",
            ClipCrypto.sha3_512Hex("abc")
        )
    }

    @Test
    fun pbkdf2FallbackMatchesJdkImplementationByteForByte() {
        val username = "alice"
        val password = "correct-horse-battery-staple"
        val salt = "extra-salt"
        val iterations = 1_000

        val jdkKey = ClipCrypto.deriveKey(username, password, salt, iterations).encoded
        val fallbackKey = ClipCrypto.deriveKeyPbkdf2HmacSha256Fallback(
            passwordBytes = password.toByteArray(Charsets.UTF_8),
            salt = (username + password + salt).toByteArray(Charsets.UTF_8),
            iterations = iterations,
            keyLengthBytes = 32
        )

        assertEquals(32, jdkKey.size)
        assertArrayEquals(jdkKey, fallbackKey)
    }

    @Test
    fun aesGcmRoundtripAndNonDeterministicNonce() {
        val key = ClipCrypto.deriveKey("user", "pass", "", 1_000)
        val plain = "Hello ClipCascade 世界 🚀\nLine 2".toByteArray(Charsets.UTF_8)

        val enc1 = ClipCrypto.encrypt(plain, key)
        val enc2 = ClipCrypto.encrypt(plain, key)
        assertNotEquals(enc1, enc2)
        assertArrayEquals(plain, ClipCrypto.decrypt(enc1, key))
        assertArrayEquals(plain, ClipCrypto.decrypt(enc2, key))
    }

    @Test
    fun decryptSupports16ByteDesktopNonce() {
        val key = ClipCrypto.deriveKey("user", "pass", "", 1_000)
        val plain = "From PyCryptodome desktop".toByteArray(Charsets.UTF_8)
        val nonce16 = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce16))
        val combined = cipher.doFinal(plain)
        val ct = combined.copyOfRange(0, combined.size - 16)
        val tag = combined.copyOfRange(combined.size - 16, combined.size)

        val envelope = """{"nonce":"${Base64.encode(nonce16)}","ciphertext":"${Base64.encode(ct)}","tag":"${Base64.encode(tag)}"}"""
        assertArrayEquals(plain, ClipCrypto.decrypt(envelope, key))

        // Verify pure-Kotlin NIST SP 800-38D fallback (used on Android Conscrypt for 16-byte nonces)
        assertArrayEquals(plain, ClipCrypto.decryptAesGcmArbitraryNonceFallback(key, nonce16, ct, tag))
    }

    @Test
    fun arbitraryNonceFallbackMatchesJdkFor12And16ByteNoncesAndMultiBlockData() {
        val key = ClipCrypto.deriveKey("desktop", "secret-pass", "salt", 1_000)
        val samples = listOf(
            ByteArray(0),
            "short".toByteArray(Charsets.UTF_8),
            ("ClipCascade multi-block UTF-8 剪贴板同步 🚀 ".repeat(25)).toByteArray(Charsets.UTF_8)
        )
        for (nonceLen in intArrayOf(12, 16)) {
            for (plain in samples) {
                val nonce = ByteArray(nonceLen).also { SecureRandom().nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
                val combined = cipher.doFinal(plain)
                val ct = combined.copyOfRange(0, combined.size - 16)
                val tag = combined.copyOfRange(combined.size - 16, combined.size)

                assertArrayEquals(
                    plain,
                    ClipCrypto.decryptAesGcmArbitraryNonceFallback(key, nonce, ct, tag)
                )
            }
        }
    }

    @Test(expected = javax.crypto.AEADBadTagException::class)
    fun arbitraryNonceFallbackRejectsTamperedTag() {
        val key = ClipCrypto.deriveKey("desktop", "secret-pass", "", 1_000)
        val plain = "integrity check".toByteArray(Charsets.UTF_8)
        val nonce16 = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce16))
        val combined = cipher.doFinal(plain)
        val ct = combined.copyOfRange(0, combined.size - 16)
        val tag = combined.copyOfRange(combined.size - 16, combined.size)
        tag[0] = (tag[0].toInt() xor 0xFF).toByte()

        ClipCrypto.decryptAesGcmArbitraryNonceFallback(key, nonce16, ct, tag)
    }

    @Test(expected = Exception::class)
    fun decryptRejectsTamperedCiphertext() {
        val key = ClipCrypto.deriveKey("user", "pass", "", 1_000)
        val enc = ClipCrypto.encrypt("secret".toByteArray(Charsets.UTF_8), key)
        val tampered = enc.replaceFirst("\"ciphertext\":\"", "\"ciphertext\":\"AA")
        ClipCrypto.decrypt(tampered, key)
    }

    @Test
    fun encodePemCertificateWrapsInStandardHeaders() {
        val pem = ClipCrypto.encodePemCertificate(ByteArray(100) { it.toByte() })
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(pem.endsWith("\n-----END CERTIFICATE-----\n"))
    }
}
