/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
object KeystoreSecretHelper {
    private const val ALIAS = "fcitx5_clipcascade_local_secret"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    private val keyLock = Any()

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun getOrCreateKeyLocked(forceRecreate: Boolean = false): SecretKey {
        val ks = loadKeyStore()
        if (forceRecreate) {
            runCatching { ks.deleteEntry(ALIAS) }
        } else {
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    private fun isKeyCorrupted(t: Throwable): Boolean =
        t is UnrecoverableKeyException ||
            t is InvalidKeyException ||
            t is KeyPermanentlyInvalidatedException

    fun encrypt(plain: String): Result<String> {
        if (plain.isEmpty()) return Result.success("")
        return synchronized(keyLock) {
            runCatching { encryptWithKey(plain, getOrCreateKeyLocked(forceRecreate = false)) }
                .recoverCatching { err ->
                    if (isKeyCorrupted(err)) {
                        encryptWithKey(plain, getOrCreateKeyLocked(forceRecreate = true))
                    } else {
                        throw err
                    }
                }
        }
    }

    private fun encryptWithKey(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == GCM_IV_LEN) { "Unexpected Keystore GCM IV length: ${iv.size}" }
        val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encode(iv + enc)
    }

    fun decrypt(encoded: String): Result<String> {
        if (encoded.isEmpty()) return Result.success("")
        return synchronized(keyLock) {
            runCatching {
                val raw = Base64.decode(encoded.filterNot { it.isWhitespace() })
                require(raw.size > GCM_IV_LEN) { "Invalid encrypted blob" }
                val iv = raw.copyOfRange(0, GCM_IV_LEN)
                val body = raw.copyOfRange(GCM_IV_LEN, raw.size)
                val key = getOrCreateKeyLocked(forceRecreate = false)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(body), Charsets.UTF_8)
            }.onFailure { err ->
                if (isKeyCorrupted(err)) {
                    runCatching { loadKeyStore().deleteEntry(ALIAS) }
                }
            }
        }
    }
}
