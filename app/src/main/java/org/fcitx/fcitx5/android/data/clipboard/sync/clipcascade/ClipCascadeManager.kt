/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.clipboard.sync.ClipboardSyncCoordinator
import org.fcitx.fcitx5.android.data.clipboard.sync.ClipboardSyncProtocol
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.utils.clipboardManager
import timber.log.Timber
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.spec.SecretKeySpec

object ClipCascadeManager {

    sealed class PushOutcome {
        data object Sent : PushOutcome()
        data object Queued : PushOutcome()
        data object Failed : PushOutcome()
        data class Blocked(val reason: String) : PushOutcome()
        data object Empty : PushOutcome()
        data object NotConfigured : PushOutcome()
        data class QuietHours(val endLabel: String) : PushOutcome()
    }

    private enum class SendOutcome {
        SENT,
        QUEUED,
        FAILED
    }

    private const val DEDUP_WINDOW_MS = 2_000L
    private const val ECHO_GUARD_WINDOW_MS = 2_500L
    private const val MAX_OUTBOX_RETRIES = 5
    private const val OUTBOX_TTL_MS = 7L * 24L * 3600L * 1000L
    private const val QUIET_ALARM_REQ_CODE = 4071
    private const val IME_HEALTH_COOLDOWN_MS = 30_000L
    private const val NETWORK_DEBOUNCE_MS = 500L
    private const val MAX_RAW_WIRE_BYTES = 16L * 1024L * 1024L
    const val CLIP_LABEL = "ClipCascade"

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.w(throwable, "ClipCascade background coroutine error")
        ClipCascadeDiagnosticLogger.log(
            ClipCascadeLogCategory.WARN,
            "Engine error: ${throwable.message ?: throwable.javaClass.simpleName}"
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val initialized = AtomicBoolean(false)
    private lateinit var appContext: Context
    private lateinit var settingsStore: ClipCascadeSettingsStore
    private val outboxDb: ClipCascadeOutboxDb by lazy { ClipCascadeOutboxDb(appContext) }
    private lateinit var p2sClient: ClipCascadeP2SClient
    private val outboxPendingCountFallback = MutableStateFlow(0)
    @Volatile
    private var outboxDbInitialized = false

    private val _pausedByQuietHours = MutableStateFlow(false)
    val pausedByQuietHours: StateFlow<Boolean> = _pausedByQuietHours.asStateFlow()

    @Volatile
    private var quietOverrideActive: Boolean = false

    @Volatile
    private var sessionRevision: Long = 0L

    @Volatile
    private var derivedAesKey: SecretKeySpec? = null

    @Volatile
    private var lastDerivedKeySpec: String = ""

    @Volatile
    private var lastPushedHash: String = ""

    @Volatile
    private var lastPushedAtMs: Long = 0L

    @Volatile
    private var lastImeHealthCheckElapsedMs: Long = 0L

    private val keyDerivationMutex = Mutex()
    private val outboxFlushMutex = Mutex()

    private var periodicCheckJob: Job? = null
    private var quietHoursJob: Job? = null
    private var networkDebounceJob: Job? = null
    private var observersRegistered = false
    private var lastNetworkValidated = false
    private var lastActiveNetworkHandle: Long? = null

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (!isActive()) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    scope.launch {
                        p2sClient.performHealthCheck(forceProbe = false)
                    }
                }
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                    reevaluateQuietHours()
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = network.networkHandle
            val prev = lastActiveNetworkHandle
            lastActiveNetworkHandle = handle
            if (prev != handle || !lastNetworkValidated) {
                scheduleNetworkReconnect()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val becameValidated = !lastNetworkValidated && validated
            lastNetworkValidated = validated
            if (becameValidated) {
                scheduleNetworkReconnect()
            }
        }

        override fun onLost(network: Network) {
            if (lastActiveNetworkHandle == network.networkHandle) {
                lastActiveNetworkHandle = null
            }
            lastNetworkValidated = false
            if (isActive()) {
                p2sClient.onNetworkLost()
            }
        }
    }

    @Keep
    private val clipboardListeningListener = ManagedPreference.OnChangeListener<Boolean> { _, _ ->
        syncLifecycleWithPrefs()
    }

    @Keep
    private val protocolListener = ManagedPreference.OnChangeListener<ClipboardSyncProtocol> { _, _ ->
        syncLifecycleWithPrefs()
    }

    val settings: StateFlow<ClipCascadeSettings>
        get() = settingsStore.settings

    val connectionState: StateFlow<ClipCascadeConnectionState>
        get() = p2sClient.connectionState

    val rttMs: StateFlow<Long?>
        get() = p2sClient.rttMs

    val lastError: StateFlow<String?>
        get() = p2sClient.lastError

    val pendingOutboxCount: StateFlow<Int>
        get() = if (outboxDbInitialized || (initialized.get() && settingsStore.settings.value.enabled)) {
            ensureOutboxDb().pendingCount
        } else {
            outboxPendingCountFallback.asStateFlow()
        }

    private fun ensureOutboxDb(): ClipCascadeOutboxDb {
        val db = outboxDb
        outboxDbInitialized = true
        return db
    }

    val keystoreUnavailable: StateFlow<Boolean>
        get() = settingsStore.keystoreUnavailable

    fun isInitialized(): Boolean = initialized.get()

    fun init(context: Context) {
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return
        if (!initialized.compareAndSet(false, true)) return

        appContext = context.applicationContext
        settingsStore = ClipCascadeSettingsStore(appContext)
        p2sClient = ClipCascadeP2SClient(
            scope = scope,
            settingsStore = settingsStore,
            onConnected = {
                scope.launch {
                    if (settingsStore.settings.value.autoUpload) {
                        flushOfflineOutbox()
                    }
                }
            },
            onPayloadReceived = { rawBody, isCurrent ->
                handleRemoteWireMessage(rawBody, isCurrent)
            }
        )

        val clipPrefs = AppPrefs.getInstance().clipboard
        clipPrefs.clipboardListening.registerOnChangeListener(clipboardListeningListener)
        clipPrefs.clipboardSyncProtocol.registerOnChangeListener(protocolListener)

        scope.launch {
            settingsStore.settings
                .map { it.enabled to ClipCascadeFilter.outboxOwner(it) }
                .distinctUntilChanged()
                .collect { (enabled, owner) ->
                    if (enabled || outboxDbInitialized) {
                        withContext(Dispatchers.IO) {
                            ensureOutboxDb().setActiveOwner(owner)
                        }
                    }
                }
        }

        scope.launch {
            settingsStore.settings
                .map {
                    listOf(
                        it.e2eeEnabled,
                        it.e2eeSalt,
                        it.e2eeIterations,
                        it.username,
                        it.password,
                        it.normalizedBaseUrl(),
                        it.normalizedWsPath()
                    )
                }
                .distinctUntilChanged()
                .collect {
                    if (isActive()) {
                        ensureDerivedKey()
                        if (settingsStore.settings.value.autoUpload &&
                            p2sClient.connectionState.value == ClipCascadeConnectionState.CONNECTED &&
                            (!settingsStore.settings.value.e2eeEnabled || derivedAesKey != null)
                        ) {
                            flushOfflineOutbox()
                        }
                    } else {
                        derivedAesKey = null
                        lastDerivedKeySpec = ""
                    }
                }
        }

        scope.launch {
            settingsStore.settings
                .map { it.periodicCheckMin }
                .distinctUntilChanged()
                .collect { minutes ->
                    if (isActive()) restartPeriodicCheck(minutes) else periodicCheckJob?.cancel()
                }
        }

        scope.launch {
            settingsStore.settings
                .map {
                    listOf(
                        it.enabled,
                        it.quietHoursEnabled,
                        it.quietStartMinute,
                        it.quietEndMinute,
                        it.serverUrl,
                        it.username
                    )
                }
                .distinctUntilChanged()
                .collect {
                    quietOverrideActive = false
                    restartQuietHoursScheduler()
                }
        }

        ClipCascadeDiagnosticLogger.log(ClipCascadeLogCategory.WS, "ClipCascade engine initialized")
        syncLifecycleWithPrefs()
    }

    fun isActive(): Boolean {
        if (!initialized.get()) return false
        val app = runCatching { FcitxApplication.getInstance() }.getOrNull()
        if (app != null && app.isDirectBootMode) return false
        val clipPrefs = AppPrefs.getInstance().clipboard
        return clipPrefs.clipboardListening.getValue() &&
            clipPrefs.clipboardSyncProtocol.getValue() == ClipboardSyncProtocol.ClipCascade &&
            settingsStore.settings.value.enabled
    }

    fun currentSettings(): ClipCascadeSettings =
        if (initialized.get()) settingsStore.settings.value else ClipCascadeSettings()

    fun updateSettings(
        reconnectIfChanged: Boolean = false,
        transform: (ClipCascadeSettings) -> ClipCascadeSettings
    ): ClipCascadeSettings {
        if (!initialized.get()) return ClipCascadeSettings()
        val prev = settingsStore.settings.value
        val candidate = transform(prev)

        val cryptoChanged = !ClipCascadeFilter.isSameSyncCryptoContext(prev, candidate) ||
            prev.password != candidate.password
        if (cryptoChanged) {
            // Bump revision & clear key BEFORE emitting updated settings so collectors on
            // Dispatchers.Main.immediate derive with the new revision instead of discarding it.
            sessionRevision++
            derivedAesKey = null
            lastDerivedKeySpec = ""
        }

        val next = settingsStore.update { candidate }

        val prevUrl = prev.normalizedBaseUrl()
        val nextUrl = next.normalizedBaseUrl()
        val switchedToDifferentServer = prevUrl.isNotBlank() && nextUrl.isNotBlank() && prevUrl != nextUrl
        val configuredChanged = prev.isConfigured() != next.isConfigured()

        val connectionParamChanged = prevUrl != nextUrl ||
            prev.normalizedWsPath() != next.normalizedWsPath() ||
            prev.username != next.username ||
            prev.password != next.password ||
            prev.customCaPem != next.customCaPem ||
            prev.customHeaders != next.customHeaders ||
            prev.heartbeatSec != next.heartbeatSec ||
            prev.connectTimeoutSec != next.connectTimeoutSec

        when {
            prev.enabled != next.enabled || configuredChanged -> {
                syncLifecycleWithPrefs()
            }
            switchedToDifferentServer && isActive() -> {
                // Do not automatically send previous credentials/headers to a newly edited host.
                p2sClient.pause("Server URL changed; verify credentials and reconnect manually")
            }
            isActive() && (reconnectIfChanged || connectionParamChanged) -> {
                connectOrPauseForQuietHours(
                    next,
                    clearCookiesFirst = prev.username != next.username || prev.password != next.password
                )
            }
            !isActive() -> {
                stopEnginePreservingCredentials()
            }
        }
        return next
    }

    fun syncLifecycleWithPrefs() {
        if (!initialized.get()) return
        if (!isActive()) {
            stopEnginePreservingCredentials()
            return
        }
        val current = settingsStore.settings.value
        if (!current.isConfigured()) {
            unregisterSystemObservers()
            periodicCheckJob?.cancel()
            quietHoursJob?.cancel()
            cancelQuietBoundaryAlarm()
            p2sClient.stopWithoutClearingCredentials()
            return
        }
        registerSystemObservers()
        restartPeriodicCheck(current.periodicCheckMin)
        restartQuietHoursScheduler()
        val state = p2sClient.connectionState.value
        if (state == ClipCascadeConnectionState.UNCONFIGURED) {
            connectOrPauseForQuietHours(current, clearCookiesFirst = false)
        }
    }

    private fun stopEnginePreservingCredentials() {
        unregisterSystemObservers()
        networkDebounceJob?.cancel()
        periodicCheckJob?.cancel()
        quietHoursJob?.cancel()
        cancelQuietBoundaryAlarm()
        _pausedByQuietHours.value = false
        quietOverrideActive = false
        p2sClient.stopWithoutClearingCredentials()
    }

    private fun connectOrPauseForQuietHours(settings: ClipCascadeSettings, clearCookiesFirst: Boolean) {
        if (!isActive() || !settings.isConfigured()) return
        scope.launch {
            ensureDerivedKey()
            val cur = settingsStore.settings.value
            if (!isActive() || !cur.isConfigured()) return@launch
            if (isCurrentlyInQuietWindow(cur) && !quietOverrideActive) {
                _pausedByQuietHours.value = true
                val endLabel = QuietHoursSchedule.formatMinutes(cur.quietEndMinute)
                p2sClient.pause("Quiet hours active; will auto-resume at $endLabel")
                return@launch
            }
            _pausedByQuietHours.value = false
            p2sClient.connect(cur, resetBackoff = true, clearCookiesFirst = clearCookiesFirst)
        }
    }

    fun reconnectNow() {
        if (!isActive()) return
        val cur = settingsStore.settings.value
        if (!cur.isConfigured()) return
        if (quietBlocksSync(cur)) {
            quietOverrideActive = true
            _pausedByQuietHours.value = false
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WS,
                "Temporarily resumed sync during quiet hours"
            )
        }
        scope.launch {
            ensureDerivedKey()
            if (isActive()) {
                p2sClient.reconnectNow(settingsStore.settings.value)
            }
        }
    }

    fun togglePauseResume(): Boolean {
        if (!initialized.get() || !isActive()) return false
        return when (p2sClient.connectionState.value) {
            ClipCascadeConnectionState.CONNECTED,
            ClipCascadeConnectionState.RECONNECTING -> {
                _pausedByQuietHours.value = false
                quietOverrideActive = false
                p2sClient.pause("Sync paused by user")
                false // now paused
            }
            ClipCascadeConnectionState.PAUSED,
            ClipCascadeConnectionState.AUTH_ERROR,
            ClipCascadeConnectionState.UNCONFIGURED -> {
                val cur = settingsStore.settings.value
                val wasQuiet = _pausedByQuietHours.value || isCurrentlyInQuietWindow(cur)
                _pausedByQuietHours.value = false
                if (wasQuiet) {
                    quietOverrideActive = true
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WS,
                        "Temporarily resumed sync during quiet hours"
                    )
                }
                reconnectNow()
                true // now connecting/resumed
            }
        }
    }

    fun isPaused(): Boolean =
        initialized.get() && p2sClient.connectionState.value == ClipCascadeConnectionState.PAUSED

    /**
     * Toggles background auto-upload/auto-receive independently of WebSocket connectivity.
     * Turning off preserves the active connection so manual push remains available;
     * turning on also resumes if currently paused or blocked by quiet hours.
     */
    fun setAutoSyncEnabled(enabled: Boolean): Boolean {
        if (!initialized.get() || !isActive()) return false
        val next = updateSettings(reconnectIfChanged = false) {
            it.copy(autoUpload = enabled, autoReceive = enabled)
        }
        if (enabled) {
            when {
                _pausedByQuietHours.value -> resumeFromQuietHoursOverride()
                p2sClient.connectionState.value == ClipCascadeConnectionState.PAUSED -> reconnectNow()
                p2sClient.connectionState.value == ClipCascadeConnectionState.CONNECTED -> {
                    scope.launch {
                        if (next.autoUpload) {
                            flushOfflineOutbox()
                        }
                    }
                }
            }
        }
        return enabled
    }

    fun resumeFromQuietHoursOverride() {
        if (!isActive()) return
        quietOverrideActive = true
        _pausedByQuietHours.value = false
        ClipCascadeDiagnosticLogger.log(
            ClipCascadeLogCategory.WS,
            "Temporarily resumed sync during quiet hours"
        )
        reconnectNow()
    }

    fun disconnectAndClear() {
        if (!initialized.get()) return
        sessionRevision++
        lastPushedHash = ""
        lastPushedAtMs = 0L
        derivedAesKey = null
        lastDerivedKeySpec = ""
        _pausedByQuietHours.value = false
        quietOverrideActive = false
        unregisterSystemObservers()
        networkDebounceJob?.cancel()
        periodicCheckJob?.cancel()
        quietHoursJob?.cancel()
        cancelQuietBoundaryAlarm()
        p2sClient.disconnectAndClear()
        settingsStore.clearCredentialsAndSession()
        scope.launch(Dispatchers.IO) {
            if (outboxDbInitialized) {
                outboxFlushMutex.withLock {
                    ensureOutboxDb().clearAll()
                }
            }
        }
        ClipCascadeDiagnosticLogger.log(
            ClipCascadeLogCategory.WS,
            "Logged out and cleared credentials, cookies, and outbox"
        )
    }

    suspend fun testConnection(overrideSettings: ClipCascadeSettings? = null): Result<Long> {
        if (!initialized.get()) {
            return Result.failure(IllegalStateException("ClipCascade not initialized"))
        }
        val target = overrideSettings ?: settingsStore.settings.value
        return p2sClient.testConnection(target)
    }

    fun onClipboardWindowOpened() {
        if (!isActive()) return
        val cur = settingsStore.settings.value
        if (!cur.isConfigured()) return
        if (quietBlocksSync(cur) || p2sClient.connectionState.value == ClipCascadeConnectionState.PAUSED ||
            p2sClient.connectionState.value == ClipCascadeConnectionState.AUTH_ERROR
        ) return
        scope.launch {
            if (p2sClient.connectionState.value == ClipCascadeConnectionState.UNCONFIGURED) {
                connectOrPauseForQuietHours(cur, clearCookiesFirst = false)
            } else {
                p2sClient.performHealthCheck(forceProbe = false)
            }
        }
    }

    fun onImeWindowShown() {
        if (!isActive()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastImeHealthCheckElapsedMs < IME_HEALTH_COOLDOWN_MS) return
        lastImeHealthCheckElapsedMs = now
        val cur = settingsStore.settings.value
        if (!cur.isConfigured()) return
        if (quietBlocksSync(cur) || p2sClient.connectionState.value == ClipCascadeConnectionState.PAUSED ||
            p2sClient.connectionState.value == ClipCascadeConnectionState.AUTH_ERROR
        ) return
        scope.launch {
            if (p2sClient.connectionState.value == ClipCascadeConnectionState.UNCONFIGURED) {
                connectOrPauseForQuietHours(cur, clearCookiesFirst = false)
            } else {
                p2sClient.performHealthCheck(forceProbe = false)
            }
        }
    }

    fun onLocalClipCaptured(entry: ClipboardEntry) {
        if (!isActive()) return
        if (entry.sensitive) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.FILTER,
                "Skipped sensitive clipboard entry"
            )
            return
        }
        val cur = settingsStore.settings.value
        if (!cur.isConfigured() || !cur.autoUpload) return
        if (quietBlocksSync(cur) || isPaused()) return

        val text = entry.text
        if (text.isBlank()) return

        val now = System.currentTimeMillis()
        val rawHash = ClipCrypto.sha256Hex(text)
        if (ClipCascadeFilter.isDuplicateWithinWindow(rawHash, lastPushedHash, lastPushedAtMs, now, DEDUP_WINDOW_MS)) {
            return
        }

        val err = ClipCascadeFilter.outgoingTextError(cur, text, checkAutoUpload = true)
        if (err != null) {
            ClipCascadeDiagnosticLogger.log(ClipCascadeLogCategory.FILTER, err)
            return
        }

        lastPushedHash = rawHash
        lastPushedAtMs = now
        scope.launch {
            dispatchValidatedText(text, rawHash, cur)
        }
    }

    /**
     * Manual push from ClipboardWindow menu: prefers current system primaryClip (if non-sensitive & non-blank),
     * falling back to ClipboardManager.latestByTimestamp().
     */
    suspend fun pushLatestLocalClip(context: Context): PushOutcome {
        if (!isActive()) return PushOutcome.NotConfigured
        val cur = settingsStore.settings.value
        if (!cur.isConfigured()) return PushOutcome.NotConfigured
        if (quietBlocksSync(cur)) {
            return PushOutcome.QuietHours(QuietHoursSchedule.formatMinutes(cur.quietEndMinute))
        }

        val candidateText = readSystemPrimaryTextOrNull(context)
            ?: ClipboardManager.latestByTimestamp()
                ?.takeUnless { it.sensitive }
                ?.text
                ?.takeIf { it.isNotBlank() }
            ?: return PushOutcome.Empty

        val err = ClipCascadeFilter.outgoingTextError(cur, candidateText, checkAutoUpload = false)
        if (err != null) {
            ClipCascadeDiagnosticLogger.log(ClipCascadeLogCategory.FILTER, err)
            return PushOutcome.Blocked(err)
        }

        val rawHash = ClipCrypto.sha256Hex(candidateText)
        lastPushedHash = rawHash
        lastPushedAtMs = System.currentTimeMillis()
        return when (dispatchValidatedText(candidateText, rawHash, cur, allowWhilePaused = true)) {
            SendOutcome.SENT -> PushOutcome.Sent
            SendOutcome.QUEUED -> PushOutcome.Queued
            SendOutcome.FAILED -> PushOutcome.Failed
        }
    }

    private suspend fun readSystemPrimaryTextOrNull(context: Context): String? =
        withContext(Dispatchers.Main) {
            runCatching {
                val clip = context.clipboardManager.primaryClip ?: return@withContext null
                if (clip.itemCount == 0) return@withContext null
                val sensitiveKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ClipDescription.EXTRA_IS_SENSITIVE
                } else {
                    "android.content.extra.IS_SENSITIVE"
                }
                if (clip.description.extras?.getBoolean(sensitiveKey, false) == true) {
                    return@withContext null
                }
                clip.getItemAt(0).coerceToText(context)?.toString()?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

    fun flushOutboxNow() {
        if (!isActive()) return
        scope.launch {
            if (p2sClient.connectionState.value != ClipCascadeConnectionState.CONNECTED) {
                reconnectNow()
            } else {
                flushOfflineOutbox()
            }
        }
    }

    fun clearOutbox() {
        if (!initialized.get()) return
        val owner = ClipCascadeFilter.outboxOwner(settingsStore.settings.value)
        scope.launch(Dispatchers.IO) {
            outboxFlushMutex.withLock {
                ensureOutboxDb().clearOwner(owner)
            }
            ClipCascadeDiagnosticLogger.log(ClipCascadeLogCategory.SYNC, "Cleared offline outbox")
        }
    }

    fun isCurrentlyInQuietWindow(s: ClipCascadeSettings = currentSettings()): Boolean {
        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return QuietHoursSchedule.isInQuietWindow(
            s.quietHoursEnabled,
            s.quietStartMinute,
            s.quietEndMinute,
            nowMin
        )
    }

    fun reevaluateQuietHours() {
        if (!initialized.get()) return
        restartQuietHoursScheduler()
    }

    private fun quietBlocksSync(s: ClipCascadeSettings): Boolean =
        _pausedByQuietHours.value || (!quietOverrideActive && isCurrentlyInQuietWindow(s))

    private fun restartQuietHoursScheduler() {
        quietHoursJob?.cancel()
        val s = settingsStore.settings.value
        if (!isActive() || !s.isConfigured() || !s.quietHoursEnabled || s.quietStartMinute == s.quietEndMinute) {
            cancelQuietBoundaryAlarm()
            quietOverrideActive = false
            if (_pausedByQuietHours.value) {
                _pausedByQuietHours.value = false
                if (isActive() && p2sClient.connectionState.value == ClipCascadeConnectionState.PAUSED) {
                    reconnectNow()
                }
            }
            return
        }
        quietHoursJob = scope.launch {
            while (true) {
                val cur = settingsStore.settings.value
                if (!isActive() || !cur.quietHoursEnabled || cur.quietStartMinute == cur.quietEndMinute) break
                val cal = Calendar.getInstance()
                val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
                val nowSec = cal.get(Calendar.SECOND)
                val inQuiet = QuietHoursSchedule.isInQuietWindow(
                    true,
                    cur.quietStartMinute,
                    cur.quietEndMinute,
                    nowMin
                )
                if (inQuiet) {
                    if (!quietOverrideActive && !_pausedByQuietHours.value) {
                        val st = p2sClient.connectionState.value
                        if (st == ClipCascadeConnectionState.CONNECTED || st == ClipCascadeConnectionState.RECONNECTING) {
                            _pausedByQuietHours.value = true
                            val endLabel = QuietHoursSchedule.formatMinutes(cur.quietEndMinute)
                            p2sClient.pause("Quiet hours started; will auto-resume at $endLabel")
                        }
                    }
                } else {
                    quietOverrideActive = false
                    if (_pausedByQuietHours.value) {
                        _pausedByQuietHours.value = false
                        if (p2sClient.connectionState.value == ClipCascadeConnectionState.PAUSED) {
                            ClipCascadeDiagnosticLogger.log(
                                ClipCascadeLogCategory.WS,
                                "Quiet hours ended; resuming sync"
                            )
                            reconnectNow()
                        }
                    }
                }
                val waitMs = QuietHoursSchedule.millisUntilNextBoundary(
                    true,
                    cur.quietStartMinute,
                    cur.quietEndMinute,
                    nowMin,
                    nowSec
                )
                scheduleQuietBoundaryAlarm(System.currentTimeMillis() + waitMs)
                delay(waitMs)
            }
        }
    }

    private fun quietAlarmPendingIntent(): PendingIntent {
        val intent = Intent(appContext, QuietHoursReceiver::class.java).apply {
            action = QuietHoursReceiver.ACTION_QUIET_BOUNDARY
        }
        return PendingIntent.getBroadcast(
            appContext,
            QUIET_ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun scheduleQuietBoundaryAlarm(triggerAtMs: Long) {
        runCatching {
            val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, quietAlarmPendingIntent())
        }
    }

    private fun cancelQuietBoundaryAlarm() {
        runCatching {
            val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(quietAlarmPendingIntent())
        }
    }

    private fun restartPeriodicCheck(minutes: Int) {
        periodicCheckJob?.cancel()
        if (minutes <= 0 || !isActive()) return
        periodicCheckJob = scope.launch {
            while (true) {
                delay(minutes.coerceAtLeast(1) * 60_000L)
                if (!isActive()) break
                p2sClient.performHealthCheck(forceProbe = false)
            }
        }
    }

    private fun scheduleNetworkReconnect() {
        if (!isActive()) return
        networkDebounceJob?.cancel()
        networkDebounceJob = scope.launch {
            delay(NETWORK_DEBOUNCE_MS)
            if (!isActive()) return@launch
            val cur = settingsStore.settings.value
            if (!cur.isConfigured() || quietBlocksSync(cur)) return@launch
            p2sClient.onNetworkChanged(cur)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerSystemObservers() {
        if (observersRegistered) return
        observersRegistered = true
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.registerDefaultNetworkCallback(networkCallback)
        }.onFailure { err ->
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WARN,
                "Failed to register NetworkCallback: ${err.message ?: err.javaClass.simpleName}"
            )
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        // Do NOT use ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED) because
        // DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION is stripped from AndroidManifest.xml.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(systemReceiver, filter)
            }
        }.onFailure { err ->
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WARN,
                "Failed to register system receiver: ${err.message ?: err.javaClass.simpleName}"
            )
        }
    }

    private fun unregisterSystemObservers() {
        if (!observersRegistered) return
        observersRegistered = false
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(networkCallback)
        }
        runCatching {
            appContext.unregisterReceiver(systemReceiver)
        }
    }

    private suspend fun ensureDerivedKey() = keyDerivationMutex.withLock {
        val s = settingsStore.settings.value
        val revision = sessionRevision
        val username = s.username
        val password = s.password
        val salt = s.e2eeSalt
        val iterations = s.e2eeIterations

        fun stillCurrent(): Boolean =
            revision == sessionRevision &&
                ClipCascadeFilter.isSameSyncCryptoContext(s, settingsStore.settings.value) &&
                password == settingsStore.settings.value.password

        if (!s.e2eeEnabled) {
            derivedAesKey = null
            lastDerivedKeySpec = ""
            settingsStore.clearCachedDerivedKey()
            return@withLock
        }
        if (username.isBlank() || password.isBlank()) {
            derivedAesKey = null
            lastDerivedKeySpec = ""
            return@withLock
        }

        val specHash = ClipCrypto.sha256Hex("$username\u0000$password\u0000$salt\u0000$iterations")
        if (specHash == lastDerivedKeySpec && derivedAesKey != null) return@withLock

        derivedAesKey = null
        val cachedBytes = withContext(Dispatchers.IO) { settingsStore.getCachedDerivedKey(specHash) }
        if (!stillCurrent()) return@withLock
        if (cachedBytes != null) {
            derivedAesKey = SecretKeySpec(cachedBytes, "AES")
            lastDerivedKeySpec = specHash
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.SYNC,
                "Reused Keystore-cached E2EE key"
            )
            return@withLock
        }

        val derived = withContext(Dispatchers.Default) {
            ClipCrypto.deriveKey(username, password, salt, iterations)
        }
        if (!stillCurrent()) return@withLock
        derivedAesKey = derived
        lastDerivedKeySpec = specHash
        withContext(Dispatchers.IO) {
            settingsStore.saveCachedDerivedKey(specHash, derived.encoded)
        }
        ClipCascadeDiagnosticLogger.log(
            ClipCascadeLogCategory.SYNC,
            "Derived E2EE key (PBKDF2 $iterations rounds)"
        )
    }

    private suspend fun dispatchValidatedText(
        text: String,
        rawHash: String,
        snapshot: ClipCascadeSettings,
        allowWhilePaused: Boolean = false
    ): SendOutcome {
        val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
        val revision = sessionRevision
        val owner = ClipCascadeFilter.outboxOwner(snapshot)
        val current = settingsStore.settings.value
        if (!isActive() ||
            owner != ClipCascadeFilter.outboxOwner(current) ||
            quietBlocksSync(current) ||
            (!allowWhilePaused && isPaused())
        ) {
            return SendOutcome.FAILED
        }
        if (current.e2eeEnabled && derivedAesKey == null) {
            ensureDerivedKey()
        }
        val sent = sendTextOverWire(text, bytes, settingsStore.settings.value)
        if (revision != sessionRevision || quietBlocksSync(settingsStore.settings.value)) {
            return SendOutcome.FAILED
        }
        lastPushedHash = rawHash
        lastPushedAtMs = System.currentTimeMillis()

        if (!sent) {
            if (!allowWhilePaused && isPaused()) return SendOutcome.FAILED
            val queued = withContext(Dispatchers.IO) {
                outboxFlushMutex.withLock {
                    val latest = settingsStore.settings.value
                    revision == sessionRevision &&
                        !quietBlocksSync(latest) &&
                        (allowWhilePaused || !isPaused()) &&
                        ClipCascadeFilter.stillAllowsText(snapshot, latest, text) &&
                        ensureOutboxDb().enqueue(owner, text)
                }
            }
            if (queued && revision == sessionRevision) {
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.SYNC,
                    "Queued text in offline outbox (${bytes}B)"
                )
                if (settingsStore.settings.value.autoUpload &&
                    p2sClient.connectionState.value == ClipCascadeConnectionState.CONNECTED &&
                    (!settingsStore.settings.value.e2eeEnabled || derivedAesKey != null)
                ) {
                    flushOfflineOutbox()
                }
                return SendOutcome.QUEUED
            }
            return SendOutcome.FAILED
        }

        ClipCascadeDiagnosticLogger.log(
            ClipCascadeLogCategory.SYNC,
            "↑ Sent text (${bytes}B)${if (settingsStore.settings.value.e2eeEnabled) " · E2EE" else ""}"
        )
        return SendOutcome.SENT
    }

    private fun isSendContextCurrent(revision: Long, original: ClipCascadeSettings): Boolean {
        val current = settingsStore.settings.value
        return revision == sessionRevision &&
            ClipCascadeFilter.isSameSyncCryptoContext(original, current) &&
            !quietBlocksSync(current)
    }

    private suspend fun sendTextOverWire(
        text: String,
        bytes: Long,
        s: ClipCascadeSettings
    ): Boolean {
        if (p2sClient.connectionState.value != ClipCascadeConnectionState.CONNECTED || quietBlocksSync(s)) {
            return false
        }
        val revision = sessionRevision
        val payload = withContext(Dispatchers.Default) { encodePayload(text, bytes, s) } ?: return false
        if (!isSendContextCurrent(revision, s) || !ClipCascadeFilter.stillAllowsText(s, settingsStore.settings.value, text)) {
            return false
        }
        return p2sClient.sendClipboardPayload(payload)
    }

    private fun encodePayload(text: String, bytes: Long, s: ClipCascadeSettings): String? {
        val aesKey = derivedAesKey
        if (s.e2eeEnabled && aesKey == null) return null
        val wirePayload = runCatching {
            if (s.e2eeEnabled && aesKey != null) {
                ClipCrypto.encrypt(text.toByteArray(Charsets.UTF_8), aesKey)
            } else {
                text
            }
        }.getOrNull() ?: return null

        return runCatching {
            json.encodeToString(
                WireClipboardMessage.serializer(),
                WireClipboardMessage(
                    payload = wirePayload,
                    type = "text",
                    metadata = WireClipboardMetadata(contentSizeBytes = bytes)
                )
            )
        }.getOrNull()
    }

    private suspend fun flushOfflineOutbox() = outboxFlushMutex.withLock {
        val db = ensureOutboxDb()
        val expiredCount = withContext(Dispatchers.IO) { db.purgeExpired(OUTBOX_TTL_MS) }
        if (expiredCount > 0) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WARN,
                "Purged $expiredCount expired outbox entries"
            )
        }
        val revision = sessionRevision
        val owner = ClipCascadeFilter.outboxOwner(settingsStore.settings.value)
        val pending = withContext(Dispatchers.IO) { db.getEntries(owner) }
        if (pending.isEmpty()) return@withLock
        var flushed = 0

        for (entry in pending) {
            val s = settingsStore.settings.value
            if (!isActive() ||
                revision != sessionRevision ||
                p2sClient.connectionState.value != ClipCascadeConnectionState.CONNECTED ||
                quietBlocksSync(s)
            ) break
            if (ClipCascadeFilter.outboxOwner(s) != owner) break
            if (entry.retryCount >= MAX_OUTBOX_RETRIES) {
                withContext(Dispatchers.IO) { db.removeEntry(entry.id) }
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "Dropped outbox entry after $MAX_OUTBOX_RETRIES retries"
                )
                continue
            }
            if (entry.content.isBlank()) {
                withContext(Dispatchers.IO) { db.removeEntry(entry.id) }
                continue
            }
            val bytes = entry.content.toByteArray(Charsets.UTF_8).size.toLong()
            if (ClipCascadeFilter.outgoingTextError(s, entry.content, checkAutoUpload = false) != null) {
                withContext(Dispatchers.IO) { db.removeEntry(entry.id) }
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.FILTER,
                    "Dropped outbox entry blocked by current policy (${bytes}B)"
                )
                continue
            }
            if (s.e2eeEnabled && derivedAesKey == null) break

            val sent = sendTextOverWire(entry.content, bytes, s)
            if (sent) {
                lastPushedHash = ClipCrypto.sha256Hex(entry.content)
                lastPushedAtMs = System.currentTimeMillis()
                withContext(Dispatchers.IO) { db.removeEntry(entry.id) }
                flushed++
            } else {
                if (!isSendContextCurrent(revision, s)) break
                if (!ClipCascadeFilter.stillAllowsText(s, settingsStore.settings.value, entry.content)) {
                    withContext(Dispatchers.IO) { db.removeEntry(entry.id) }
                    continue
                }
                val dropped = withContext(Dispatchers.IO) {
                    db.incrementRetryOrDrop(entry.id, MAX_OUTBOX_RETRIES)
                }
                if (dropped) {
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Dropped outbox entry after repeated send failures"
                    )
                    continue
                }
                break
            }
        }
        if (flushed > 0) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.SYNC,
                "↑ Flushed $flushed queued outbox item(s)"
            )
        }
    }

    private fun handleRemoteWireMessage(rawBody: String, isCurrent: () -> Boolean) {
        if (!isActive()) return
        val s = settingsStore.settings.value
        if (!isCurrent() || quietBlocksSync(s)) return
        if (!s.autoReceive) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.FILTER,
                "Ignored remote clip: auto-receive is disabled"
            )
            return
        }

        val parsed = runCatching {
            json.decodeFromString(WireClipboardMessage.serializer(), rawBody)
        }.getOrNull()

        // Guard BEFORE decrypting so huge remote images/files cannot trigger OOM.
        val wireType = parsed?.type?.lowercase() ?: "text"
        if (wireType != "text") {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.FILTER,
                "Ignored unsupported remote type '$wireType' (text-only mode)"
            )
            return
        }

        val rawPayload = parsed?.payload ?: rawBody
        val maxRawBytes = if (s.textMaxBytes() == Long.MAX_VALUE) {
            MAX_RAW_WIRE_BYTES
        } else {
            minOf(MAX_RAW_WIRE_BYTES, s.textMaxBytes() * 4L + 8_192L)
        }
        if (rawPayload.length.toLong() > maxRawBytes) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.FILTER,
                "Ignored oversized remote payload (${rawPayload.length} chars)"
            )
            return
        }

        val plainText = if (s.e2eeEnabled) {
            val aesKey = derivedAesKey
            if (aesKey == null) {
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "Received E2EE payload but local key is not ready"
                )
                return
            }
            runCatching {
                String(ClipCrypto.decrypt(rawPayload, aesKey), Charsets.UTF_8)
            }.getOrElse { err ->
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "E2EE decrypt failed (${err.javaClass.simpleName}); check password/salt/iterations"
                )
                return
            }
        } else {
            rawPayload
        }

        if (plainText.isBlank()) return
        val bytes = plainText.toByteArray(Charsets.UTF_8).size.toLong()
        if (ClipCascadeFilter.exceedsTextSizeLimit(s, bytes)) {
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.FILTER,
                "Ignored remote text (${bytes}B): exceeds max size limit"
            )
            return
        }

        val now = System.currentTimeMillis()
        val plainHash = ClipCrypto.sha256Hex(plainText)
        if (ClipCascadeFilter.isDuplicateWithinWindow(plainHash, lastPushedHash, lastPushedAtMs, now, ECHO_GUARD_WINDOW_MS)) {
            return
        }

        scope.launch {
            val current = settingsStore.settings.value
            if (!isActive() ||
                !isCurrent() ||
                p2sClient.connectionState.value != ClipCascadeConnectionState.CONNECTED ||
                quietBlocksSync(current) ||
                !current.autoReceive ||
                !ClipCascadeFilter.isSameSyncCryptoContext(s, current) ||
                ClipCascadeFilter.exceedsTextSizeLimit(current, bytes)
            ) return@launch

            ClipboardManager.insertOrUpdateFromSync(
                text = plainText,
                updateSystemClipboard = current.writeSystemClipboard,
                sourceLabel = CLIP_LABEL
            )
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.SYNC,
                "↓ Received text (${bytes}B)${if (s.e2eeEnabled) " · E2EE" else ""}"
            )
        }
    }
}
