/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.InvalidAlgorithmParameterException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
internal data class EncryptedEnvelope(
    val nonce: String,
    val ciphertext: String,
    val tag: String
)

@OptIn(ExperimentalEncodingApi::class)
object ClipCrypto {
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_LEN = 16
    private const val GCM_TAG_BITS = 128
    private const val AES_256_KEY_LEN_BYTES = 32
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Matches upstream ClipCascade key derivation:
     * PBKDF2-HMAC-SHA256(password = UTF8(originalPassword), salt = UTF8(username + originalPassword + extraSalt), iterations, 256-bit).
     * Falls back to pure-Kotlin RFC 2898 HmacSHA256 on Android API 24-25 where PBKDF2WithHmacSHA256 is unavailable.
     */
    fun deriveKey(username: String, password: String, salt: String, iterations: Int): SecretKeySpec {
        val effectiveSalt = (username + password + salt).toByteArray(Charsets.UTF_8)
        val safeIterations = iterations.coerceAtLeast(1)
        val keyBytes = try {
            val spec = PBEKeySpec(password.toCharArray(), effectiveSalt, safeIterations, AES_256_KEY_LEN_BYTES * 8)
            try {
                val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                factory.generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        } catch (_: NoSuchAlgorithmException) {
            deriveKeyPbkdf2HmacSha256Fallback(
                passwordBytes = password.toByteArray(Charsets.UTF_8),
                salt = effectiveSalt,
                iterations = safeIterations,
                keyLengthBytes = AES_256_KEY_LEN_BYTES
            )
        }
        return SecretKeySpec(keyBytes, "AES")
    }

    /**
     * RFC 2898 PBKDF2-HMAC-SHA256 fallback for API 24-25 (and parity-tested in JVM unit tests).
     */
    internal fun deriveKeyPbkdf2HmacSha256Fallback(
        passwordBytes: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLengthBytes: Int = AES_256_KEY_LEN_BYTES
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
        val hLen = mac.macLength
        val blockCount = (keyLengthBytes + hLen - 1) / hLen
        val output = ByteArray(keyLengthBytes)
        val intBlock = ByteArray(4)
        var offset = 0

        for (blockIndex in 1..blockCount) {
            intBlock[0] = (blockIndex ushr 24).toByte()
            intBlock[1] = (blockIndex ushr 16).toByte()
            intBlock[2] = (blockIndex ushr 8).toByte()
            intBlock[3] = blockIndex.toByte()

            mac.reset()
            mac.update(salt)
            mac.update(intBlock)
            var u = mac.doFinal()
            val t = u.copyOf()

            for (i in 1 until iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }

            val toCopy = minOf(hLen, keyLengthBytes - offset)
            System.arraycopy(t, 0, output, offset, toCopy)
            offset += toCopy
        }
        return output
    }

    /**
     * Encrypts and serializes as upstream ClipCascade legacy JSON envelope string:
     * {"nonce":"<base64>","ciphertext":"<base64>","tag":"<base64>"}
     */
    fun encrypt(plainBytes: ByteArray, key: SecretKeySpec): String {
        val nonce = ByteArray(GCM_IV_LEN)
        SecureRandom().nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        val combined = cipher.doFinal(plainBytes)
        require(combined.size >= GCM_TAG_LEN) { "Invalid GCM output" }
        val cipherText = combined.copyOfRange(0, combined.size - GCM_TAG_LEN)
        val tag = combined.copyOfRange(combined.size - GCM_TAG_LEN, combined.size)
        return json.encodeToString(
            EncryptedEnvelope.serializer(),
            EncryptedEnvelope(
                nonce = Base64.encode(nonce),
                ciphertext = Base64.encode(cipherText),
                tag = Base64.encode(tag)
            )
        )
    }

    /**
     * Decrypts upstream ClipCascade {"nonce","ciphertext","tag"} JSON string (supports arbitrary nonce lengths,
     * e.g. 12-byte mobile or 16-byte PyCryptodome desktop), with fallback for raw Base64(iv12 + ct + tag).
     */
    fun decrypt(payload: String, key: SecretKeySpec): ByteArray {
        val trimmed = payload.trim()
        if (trimmed.startsWith("{")) {
            val env = json.decodeFromString(EncryptedEnvelope.serializer(), trimmed)
            val nonce = Base64.decode(env.nonce.filterNot { it.isWhitespace() })
            val cipherText = Base64.decode(env.ciphertext.filterNot { it.isWhitespace() })
            val tag = Base64.decode(env.tag.filterNot { it.isWhitespace() })
            require(nonce.isNotEmpty() && tag.isNotEmpty()) { "Invalid encrypted envelope" }
            val combined = ByteArray(cipherText.size + tag.size)
            System.arraycopy(cipherText, 0, combined, 0, cipherText.size)
            System.arraycopy(tag, 0, combined, cipherText.size, tag.size)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(tag.size * 8, nonce))
                cipher.doFinal(combined)
            } catch (e: Exception) {
                // Android Conscrypt/BoringSSL restricts AES/GCM/NoPadding to 12-byte IVs, while
                // upstream ClipCascade desktop (PyCryptodome) defaults to 16-byte GCM nonces.
                if (nonce.size != GCM_IV_LEN &&
                    (e is InvalidAlgorithmParameterException || e is IllegalArgumentException)
                ) {
                    decryptAesGcmArbitraryNonceFallback(key, nonce, cipherText, tag)
                } else {
                    throw e
                }
            }
        }
        val combined = Base64.decode(trimmed.filterNot { it.isWhitespace() })
        require(combined.size > GCM_IV_LEN) { "Invalid encrypted payload" }
        val iv = combined.copyOfRange(0, GCM_IV_LEN)
        val cipherText = combined.copyOfRange(GCM_IV_LEN, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(cipherText)
    }

    /**
     * NIST SP 800-38D AES-GCM decrypt fallback supporting arbitrary nonce lengths (e.g. 16-byte
     * PyCryptodome nonces on Android Conscrypt). Uses native AES/ECB/NoPadding block cipher.
     */
    internal fun decryptAesGcmArbitraryNonceFallback(
        key: SecretKeySpec,
        nonce: ByteArray,
        cipherText: ByteArray,
        tag: ByteArray
    ): ByteArray {
        require(nonce.isNotEmpty() && tag.size in 12..16) { "Invalid GCM parameters" }
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, key)

        val h = ecb.doFinal(ByteArray(16))
        val j0 = if (nonce.size == 12) {
            ByteArray(16).also {
                System.arraycopy(nonce, 0, it, 0, 12)
                it[15] = 1
            }
        } else {
            val s = (16 - (nonce.size % 16)) % 16
            val buf = ByteArray(nonce.size + s + 16)
            System.arraycopy(nonce, 0, buf, 0, nonce.size)
            writeBe64(buf, buf.size - 8, nonce.size.toLong() * 8L)
            ghash(h, buf)
        }

        // Compute GHASH over AAD (empty) || C || pad || len(AAD)=0 || len(C)
        val cPad = (16 - (cipherText.size % 16)) % 16
        val ghashInput = ByteArray(cipherText.size + cPad + 16)
        System.arraycopy(cipherText, 0, ghashInput, 0, cipherText.size)
        writeBe64(ghashInput, ghashInput.size - 8, cipherText.size.toLong() * 8L)
        val sBlock = ghash(h, ghashInput)
        val eJ0 = ecb.doFinal(j0)
        val expectedFullTag = ByteArray(16) { i -> (sBlock[i].toInt() xor eJ0[i].toInt()).toByte() }
        val expectedTag = expectedFullTag.copyOf(tag.size)
        if (!MessageDigest.isEqual(expectedTag, tag)) {
            throw AEADBadTagException("GCM authentication tag mismatch")
        }

        // GCTR decryption starting from inc32(J0)
        val plain = ByteArray(cipherText.size)
        val counter = j0.copyOf()
        var offset = 0
        while (offset < cipherText.size) {
            inc32(counter)
            val keystream = ecb.doFinal(counter)
            val blockLen = minOf(16, cipherText.size - offset)
            for (i in 0 until blockLen) {
                plain[offset + i] = (cipherText[offset + i].toInt() xor keystream[i].toInt()).toByte()
            }
            offset += blockLen
        }
        return plain
    }

    private fun inc32(block: ByteArray) {
        for (i in 15 downTo 12) {
            val next = (block[i].toInt() and 0xFF) + 1
            block[i] = next.toByte()
            if (next <= 0xFF) break
        }
    }

    private fun writeBe64(dst: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            dst[offset + i] = (value ushr (56 - i * 8)).toByte()
        }
    }

    private fun ghash(h: ByteArray, data: ByteArray): ByteArray {
        var y = ByteArray(16)
        var offset = 0
        while (offset < data.size) {
            for (i in 0 until 16) {
                y[i] = (y[i].toInt() xor data[offset + i].toInt()).toByte()
            }
            y = gf128Mul(y, h)
            offset += 16
        }
        return y
    }

    private fun gf128Mul(x: ByteArray, y: ByteArray): ByteArray {
        var zHi = 0L
        var zLo = 0L
        var vHi = readBe64(y, 0)
        var vLo = readBe64(y, 8)
        val xHi = readBe64(x, 0)
        val xLo = readBe64(x, 8)
        for (bit in 0 until 128) {
            val xBit = if (bit < 64) {
                (xHi ushr (63 - bit)) and 1L
            } else {
                (xLo ushr (127 - bit)) and 1L
            }
            if (xBit != 0L) {
                zHi = zHi xor vHi
                zLo = zLo xor vLo
            }
            val lsb = vLo and 1L
            vLo = (vLo ushr 1) or (vHi shl 63)
            vHi = vHi ushr 1
            if (lsb != 0L) {
                vHi = vHi xor (0xE1L shl 56)
            }
        }
        val out = ByteArray(16)
        writeBe64(out, 0, zHi)
        writeBe64(out, 8, zLo)
        return out
    }

    private fun readBe64(src: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (src[offset + i].toLong() and 0xFFL)
        }
        return v
    }

    fun encodePemCertificate(derBytes: ByteArray): String {
        val b64 = Base64.encode(derBytes)
        val wrapped = b64.chunked(64).joinToString("\n")
        return "-----BEGIN CERTIFICATE-----\n$wrapped\n-----END CERTIFICATE-----\n"
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Pure-Kotlin FIPS 202 SHA3-512 (lowercase 128-char hex), safe across all Android API levels (24+).
     * Upstream ClipCascade /login hashes passwords with sha3_512(password) before POSTing.
     */
    fun sha3_512Hex(text: String): String {
        val input = text.toByteArray(Charsets.UTF_8)
        val rate = 72 // 576 bits
        val st = LongArray(25)
        var offset = 0
        while (offset + rate <= input.size) {
            for (i in 0 until rate / 8) {
                var lane = 0L
                for (b in 0 until 8) {
                    lane = lane or ((input[offset + i * 8 + b].toLong() and 0xFFL) shl (8 * b))
                }
                st[i] = st[i] xor lane
            }
            keccakF1600(st)
            offset += rate
        }
        val block = ByteArray(rate)
        val rem = input.size - offset
        System.arraycopy(input, offset, block, 0, rem)
        block[rem] = 0x06
        block[rate - 1] = (block[rate - 1].toInt() or 0x80).toByte()
        for (i in 0 until rate / 8) {
            var lane = 0L
            for (b in 0 until 8) {
                lane = lane or ((block[i * 8 + b].toLong() and 0xFFL) shl (8 * b))
            }
            st[i] = st[i] xor lane
        }
        keccakF1600(st)

        val sb = StringBuilder(128)
        for (i in 0 until 8) {
            val lane = st[i]
            for (b in 0 until 8) {
                sb.append("%02x".format(((lane ushr (8 * b)) and 0xFFL).toInt()))
            }
        }
        return sb.toString()
    }

    private fun keccakF1600(st: LongArray) {
        val bc = LongArray(5)
        for (round in 0 until 24) {
            for (i in 0 until 5) {
                bc[i] = st[i] xor st[i + 5] xor st[i + 10] xor st[i + 15] xor st[i + 20]
            }
            for (i in 0 until 5) {
                val t = bc[(i + 4) % 5] xor java.lang.Long.rotateLeft(bc[(i + 1) % 5], 1)
                var j = 0
                while (j < 25) {
                    st[j + i] = st[j + i] xor t
                    j += 5
                }
            }
            var t = st[1]
            for (i in 0 until 24) {
                val j = KECCAK_PILN[i]
                bc[0] = st[j]
                st[j] = java.lang.Long.rotateLeft(t, KECCAK_ROTC[i])
                t = bc[0]
            }
            var j = 0
            while (j < 25) {
                for (i in 0 until 5) bc[i] = st[j + i]
                for (i in 0 until 5) {
                    st[j + i] = st[j + i] xor (bc[(i + 1) % 5].inv() and bc[(i + 2) % 5])
                }
                j += 5
            }
            st[0] = st[0] xor KECCAK_RC[round]
        }
    }

    private val KECCAK_RC = longArrayOf(
        0x0000000000000001L, 0x0000000000008082L, -0x7fffffffffff7f76L, -0x7fffffff7fff8000L,
        0x000000000000808BL, 0x0000000080000001L, -0x7fffffff7fff7f7fL, -0x7fffffffffff7ff7L,
        0x000000000000008AL, 0x0000000000000088L, 0x0000000080008009L, 0x000000008000000AL,
        0x000000008000808BL, -0x7fffffffffffff75L, -0x7fffffffffff7f77L, -0x7fffffffffff7ffdL,
        -0x7fffffffffff7ffeL, -0x7fffffffffffff80L, 0x000000000000800AL, -0x7fffffff7ffffff6L,
        -0x7fffffff7fff7f7fL, -0x7fffffffffff7f80L, 0x0000000080000001L, -0x7fffffff7fff7ff8L
    )

    private val KECCAK_ROTC = intArrayOf(
        1, 3, 6, 10, 15, 21, 28, 36, 45, 55, 2, 14,
        27, 41, 56, 8, 25, 43, 62, 18, 39, 61, 20, 44
    )

    private val KECCAK_PILN = intArrayOf(
        10, 7, 11, 17, 18, 3, 5, 16, 8, 21, 24, 4,
        15, 23, 19, 13, 12, 2, 20, 14, 22, 9, 6, 1
    )
}
