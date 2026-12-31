/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Credential-encrypted storage for ClipCascade configuration & Keystore-protected secrets.
 * Must ONLY be initialized in normal (non-Direct-Boot) mode.
 */
@OptIn(ExperimentalEncodingApi::class)
class ClipCascadeSettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secretPrefs: SharedPreferences =
        context.getSharedPreferences(SECRETS_PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val headersSerializer = ListSerializer(ClipCascadeCustomHeader.serializer())
    private val regexSerializer = ListSerializer(ClipCascadeRegexRule.serializer())

    private val lock = Any()

    private val _keystoreUnavailable = MutableStateFlow(false)
    val keystoreUnavailable: StateFlow<Boolean> = _keystoreUnavailable.asStateFlow()

    private val _settings = MutableStateFlow(loadInitialSettings())
    val settings: StateFlow<ClipCascadeSettings> = _settings.asStateFlow()

    private fun loadInitialSettings(): ClipCascadeSettings {
        val password = readSecret(KEY_PASSWORD_ENC)
        val headers = readSecret(KEY_CUSTOM_HEADERS_ENC)
            .takeIf { it.isNotBlank() }
            ?.let { raw ->
                runCatching { json.decodeFromString(headersSerializer, raw) }.getOrNull()
            }
            ?: emptyList()
        val regexRules = prefs.getString(KEY_REGEX_RULES, null)
            ?.let { raw ->
                runCatching { json.decodeFromString(regexSerializer, raw) }.getOrNull()
            }
            ?: ClipCascadeSettings.defaultRegexRules()
        val backoffMode = prefs.getString(KEY_BACKOFF_MODE, null)
            ?.let { runCatching { ClipCascadeBackoffMode.valueOf(it) }.getOrNull() }
            ?: ClipCascadeBackoffMode.EXPONENTIAL

        return ClipCascadeSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            serverUrl = prefs.getString(KEY_SERVER_URL, "").orEmpty(),
            wsPath = prefs.getString(KEY_WS_PATH, DEFAULT_WS_PATH).orEmpty().ifBlank { DEFAULT_WS_PATH },
            username = prefs.getString(KEY_USERNAME, "").orEmpty(),
            password = password,
            customCaPem = prefs.getString(KEY_CUSTOM_CA_PEM, "").orEmpty(),
            customCaName = prefs.getString(KEY_CUSTOM_CA_NAME, "").orEmpty(),
            customHeaders = headers,
            e2eeEnabled = prefs.getBoolean(KEY_E2EE_ENABLED, true),
            e2eeSalt = prefs.getString(KEY_E2EE_SALT, "").orEmpty(),
            e2eeIterations = prefs.getInt(KEY_E2EE_ITERATIONS, DEFAULT_E2EE_ITERATIONS)
                .coerceAtLeast(MIN_E2EE_ITERATIONS),
            autoUpload = prefs.getBoolean(KEY_AUTO_UPLOAD, true),
            autoReceive = prefs.getBoolean(KEY_AUTO_RECEIVE, true),
            writeSystemClipboard = prefs.getBoolean(KEY_WRITE_SYSTEM, true),
            textMaxSizeKiB = prefs.getInt(KEY_TEXT_MAX_SIZE_KIB, DEFAULT_TEXT_MAX_SIZE_KIB).coerceAtLeast(0),
            quietHoursEnabled = prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, false),
            quietStartMinute = QuietHoursSchedule.normalizeMinute(prefs.getInt(KEY_QUIET_START_MINUTE, 23 * 60)),
            quietEndMinute = QuietHoursSchedule.normalizeMinute(prefs.getInt(KEY_QUIET_END_MINUTE, 7 * 60)),
            heartbeatSec = prefs.getInt(KEY_HEARTBEAT_SEC, 25).coerceIn(5, 300),
            backoffMode = backoffMode,
            initialRetrySec = prefs.getInt(KEY_INITIAL_RETRY_SEC, 3).coerceIn(1, 300),
            maxRetrySec = prefs.getInt(KEY_MAX_RETRY_SEC, 60).coerceIn(5, 3600),
            maxRetries = prefs.getInt(KEY_MAX_RETRIES, 0).coerceAtLeast(0),
            connectTimeoutSec = prefs.getInt(KEY_CONNECT_TIMEOUT_SEC, 15).coerceIn(3, MAX_CONNECT_TIMEOUT_SEC),
            periodicCheckMin = prefs.getInt(KEY_PERIODIC_CHECK_MIN, 15).coerceAtLeast(0),
            regexRules = regexRules
        )
    }

    fun update(transform: (ClipCascadeSettings) -> ClipCascadeSettings): ClipCascadeSettings {
        return synchronized(lock) {
            val prev = _settings.value
            val next = transform(prev)
            persistSettingsLocked(prev, next)
            _settings.value = next
            next
        }
    }

    private fun persistSettingsLocked(prev: ClipCascadeSettings, next: ClipCascadeSettings) {
        prefs.edit().apply {
            putBoolean(KEY_ENABLED, next.enabled)
            putString(KEY_SERVER_URL, next.serverUrl)
            putString(KEY_WS_PATH, next.wsPath)
            putString(KEY_USERNAME, next.username)
            putString(KEY_CUSTOM_CA_PEM, next.customCaPem)
            putString(KEY_CUSTOM_CA_NAME, next.customCaName)
            putBoolean(KEY_E2EE_ENABLED, next.e2eeEnabled)
            putString(KEY_E2EE_SALT, next.e2eeSalt)
            putInt(KEY_E2EE_ITERATIONS, next.e2eeIterations)
            putBoolean(KEY_AUTO_UPLOAD, next.autoUpload)
            putBoolean(KEY_AUTO_RECEIVE, next.autoReceive)
            putBoolean(KEY_WRITE_SYSTEM, next.writeSystemClipboard)
            putInt(KEY_TEXT_MAX_SIZE_KIB, next.textMaxSizeKiB)
            putBoolean(KEY_QUIET_HOURS_ENABLED, next.quietHoursEnabled)
            putInt(KEY_QUIET_START_MINUTE, QuietHoursSchedule.normalizeMinute(next.quietStartMinute))
            putInt(KEY_QUIET_END_MINUTE, QuietHoursSchedule.normalizeMinute(next.quietEndMinute))
            putInt(KEY_HEARTBEAT_SEC, next.heartbeatSec)
            putString(KEY_BACKOFF_MODE, next.backoffMode.name)
            putInt(KEY_INITIAL_RETRY_SEC, next.initialRetrySec)
            putInt(KEY_MAX_RETRY_SEC, next.maxRetrySec)
            putInt(KEY_MAX_RETRIES, next.maxRetries)
            putInt(KEY_CONNECT_TIMEOUT_SEC, next.connectTimeoutSec)
            putInt(KEY_PERIODIC_CHECK_MIN, next.periodicCheckMin)
            putString(KEY_REGEX_RULES, json.encodeToString(regexSerializer, next.regexRules))
        }.apply()

        if (prev.password != next.password) {
            writeSecret(KEY_PASSWORD_ENC, next.password)
        }
        if (prev.customHeaders != next.customHeaders) {
            val encodedHeaders = if (next.customHeaders.isEmpty()) {
                ""
            } else {
                json.encodeToString(headersSerializer, next.customHeaders)
            }
            writeSecret(KEY_CUSTOM_HEADERS_ENC, encodedHeaders)
        }
        if (!ClipCascadeFilter.isSameSyncCryptoContext(prev, next) || prev.password != next.password) {
            clearCachedDerivedKeyLocked()
        }
        if (prev.normalizedBaseUrl() != next.normalizedBaseUrl() ||
            prev.username != next.username ||
            prev.password != next.password
        ) {
            clearEncryptedCookiesLocked()
        }
    }

    fun clearCredentialsAndSession(): ClipCascadeSettings {
        return synchronized(lock) {
            val prev = _settings.value
            val next = prev.copy(
                serverUrl = "",
                username = "",
                password = "",
                customHeaders = emptyList()
            )
            persistSettingsLocked(prev, next)
            secretPrefs.edit()
                .remove(KEY_PASSWORD_ENC)
                .remove(KEY_CUSTOM_HEADERS_ENC)
                .remove(KEY_DERIVED_KEY_SPEC)
                .remove(KEY_DERIVED_KEY_ENC)
                .remove(KEY_COOKIES_ENC)
                .remove(KEY_COOKIES_OWNER)
                .apply()
            _settings.value = next
            next
        }
    }

    fun getCachedDerivedKey(specHash: String): ByteArray? = synchronized(lock) {
        val storedSpec = secretPrefs.getString(KEY_DERIVED_KEY_SPEC, null)
        if (storedSpec != specHash) return null
        val enc = secretPrefs.getString(KEY_DERIVED_KEY_ENC, null).orEmpty()
        if (enc.isBlank()) return null
        val b64 = readSecretRaw(enc) ?: return null
        runCatching { Base64.decode(b64) }.getOrNull()?.takeIf { it.size == 32 }
    }

    fun saveCachedDerivedKey(specHash: String, keyBytes: ByteArray) {
        synchronized(lock) {
            val encoded = Base64.encode(keyBytes)
            KeystoreSecretHelper.encrypt(encoded).onSuccess { cipherText ->
                _keystoreUnavailable.value = false
                secretPrefs.edit()
                    .putString(KEY_DERIVED_KEY_SPEC, specHash)
                    .putString(KEY_DERIVED_KEY_ENC, cipherText)
                    .apply()
            }.onFailure { err ->
                onKeystoreFailure("Failed to cache derived E2EE key", err)
            }
        }
    }

    fun clearCachedDerivedKey() = synchronized(lock) {
        clearCachedDerivedKeyLocked()
    }

    private fun clearCachedDerivedKeyLocked() {
        secretPrefs.edit()
            .remove(KEY_DERIVED_KEY_SPEC)
            .remove(KEY_DERIVED_KEY_ENC)
            .apply()
    }

    fun loadEncryptedCookies(ownerFingerprint: String): String = synchronized(lock) {
        val storedOwner = secretPrefs.getString(KEY_COOKIES_OWNER, null)
        if (storedOwner != ownerFingerprint) return ""
        val enc = secretPrefs.getString(KEY_COOKIES_ENC, null).orEmpty()
        if (enc.isBlank()) return ""
        readSecretRaw(enc).orEmpty()
    }

    fun saveEncryptedCookies(ownerFingerprint: String, rawJson: String) {
        synchronized(lock) {
            if (rawJson.isBlank()) {
                clearEncryptedCookiesLocked()
                return
            }
            KeystoreSecretHelper.encrypt(rawJson).onSuccess { cipherText ->
                _keystoreUnavailable.value = false
                secretPrefs.edit()
                    .putString(KEY_COOKIES_OWNER, ownerFingerprint)
                    .putString(KEY_COOKIES_ENC, cipherText)
                    .apply()
            }.onFailure { err ->
                onKeystoreFailure("Failed to encrypt session cookies", err)
            }
        }
    }

    fun clearEncryptedCookies() = synchronized(lock) {
        clearEncryptedCookiesLocked()
    }

    private fun clearEncryptedCookiesLocked() {
        secretPrefs.edit()
            .remove(KEY_COOKIES_OWNER)
            .remove(KEY_COOKIES_ENC)
            .apply()
    }

    private fun readSecret(key: String): String {
        val enc = secretPrefs.getString(key, null).orEmpty()
        if (enc.isBlank()) return ""
        return readSecretRaw(enc).orEmpty()
    }

    private fun readSecretRaw(enc: String): String? {
        return KeystoreSecretHelper.decrypt(enc).fold(
            onSuccess = {
                _keystoreUnavailable.value = false
                it
            },
            onFailure = { err ->
                onKeystoreFailure("Failed to decrypt Keystore secret", err)
                null
            }
        )
    }

    private fun writeSecret(key: String, plain: String) {
        if (plain.isEmpty()) {
            secretPrefs.edit().remove(key).apply()
            return
        }
        KeystoreSecretHelper.encrypt(plain).onSuccess { cipherText ->
            _keystoreUnavailable.value = false
            secretPrefs.edit().putString(key, cipherText).apply()
        }.onFailure { err ->
            // Never downgrade to plaintext persistence; keep value in RAM for current session only.
            onKeystoreFailure("Keystore unavailable; secret kept in memory only", err)
        }
    }

    private fun onKeystoreFailure(contextMsg: String, err: Throwable) {
        _keystoreUnavailable.value = true
        ClipCascadeDiagnosticLogger.log(
            ClipCascadeLogCategory.WARN,
            "$contextMsg (${err.javaClass.simpleName})"
        )
    }

    companion object {
        const val PREFS_NAME = "clipcascade_prefs"
        const val SECRETS_PREFS_NAME = "clipcascade_secrets"

        private const val KEY_ENABLED = "enabled"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_WS_PATH = "ws_path"
        private const val KEY_USERNAME = "username"
        private const val KEY_CUSTOM_CA_PEM = "custom_ca_pem"
        private const val KEY_CUSTOM_CA_NAME = "custom_ca_name"
        private const val KEY_E2EE_ENABLED = "e2ee_enabled"
        private const val KEY_E2EE_SALT = "e2ee_salt"
        private const val KEY_E2EE_ITERATIONS = "e2ee_iterations"
        private const val KEY_AUTO_UPLOAD = "auto_upload"
        private const val KEY_AUTO_RECEIVE = "auto_receive"
        private const val KEY_WRITE_SYSTEM = "write_system_clipboard"
        private const val KEY_TEXT_MAX_SIZE_KIB = "text_max_size_kib"
        private const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        private const val KEY_QUIET_START_MINUTE = "quiet_start_minute"
        private const val KEY_QUIET_END_MINUTE = "quiet_end_minute"
        private const val KEY_HEARTBEAT_SEC = "heartbeat_sec"
        private const val KEY_BACKOFF_MODE = "backoff_mode"
        private const val KEY_INITIAL_RETRY_SEC = "initial_retry_sec"
        private const val KEY_MAX_RETRY_SEC = "max_retry_sec"
        private const val KEY_MAX_RETRIES = "max_retries"
        private const val KEY_CONNECT_TIMEOUT_SEC = "connect_timeout_sec"
        private const val KEY_PERIODIC_CHECK_MIN = "periodic_check_min"
        private const val KEY_REGEX_RULES = "regex_rules"

        private const val KEY_PASSWORD_ENC = "password_enc"
        private const val KEY_CUSTOM_HEADERS_ENC = "custom_headers_enc"
        private const val KEY_DERIVED_KEY_SPEC = "derived_key_spec"
        private const val KEY_DERIVED_KEY_ENC = "derived_key_enc"
        private const val KEY_COOKIES_ENC = "cookies_enc"
        private const val KEY_COOKIES_OWNER = "cookies_owner"
    }
}
