/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

@Serializable
internal data class PersistedCookie(
    val hostKey: String,
    val name: String,
    val value: String,
    val domain: String,
    val path: String,
    val expiresAt: Long,
    val secure: Boolean,
    val httpOnly: Boolean,
    val hostOnly: Boolean
)

internal fun HttpUrl.isLoginPage(): Boolean =
    encodedPath.trimEnd('/').endsWith("/login", ignoreCase = true)

internal fun sessionMatchesUser(body: String, username: String): Boolean {
    val account = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    val name = account?.get("username") as? JsonPrimitive
    return name != null && name.isString && name.content == username && username.isNotBlank()
}

private enum class SessionProbeResult {
    AUTHENTICATED,
    UNAUTHENTICATED,
    UNAVAILABLE
}

private enum class LoginOutcome {
    AUTHENTICATED,
    AUTH_FAILED,
    TRANSIENT_FAILURE
}

internal interface CookiePersistenceAdapter {
    fun load(ownerFingerprint: String): String
    fun save(ownerFingerprint: String, rawJson: String)
    fun clear()
}

class ClipCascadeP2SClient internal constructor(
    private val scope: CoroutineScope,
    private val cookiePersistence: CookiePersistenceAdapter,
    private val onConnected: () -> Unit = {},
    private val onPayloadReceived: (String, () -> Boolean) -> Unit,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        scope: CoroutineScope,
        settingsStore: ClipCascadeSettingsStore,
        onConnected: () -> Unit = {},
        onPayloadReceived: (String, () -> Boolean) -> Unit
    ) : this(
        scope = scope,
        cookiePersistence = object : CookiePersistenceAdapter {
            override fun load(ownerFingerprint: String): String =
                settingsStore.loadEncryptedCookies(ownerFingerprint)

            override fun save(ownerFingerprint: String, rawJson: String) =
                settingsStore.saveEncryptedCookies(ownerFingerprint, rawJson)

            override fun clear() = settingsStore.clearEncryptedCookies()
        },
        onConnected = onConnected,
        onPayloadReceived = onPayloadReceived
    )

    private val _connectionState = MutableStateFlow(ClipCascadeConnectionState.UNCONFIGURED)
    val connectionState: StateFlow<ClipCascadeConnectionState> = _connectionState.asStateFlow()

    private val _rttMs = MutableStateFlow<Long?>(null)
    val rttMs: StateFlow<Long?> = _rttMs.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val cookieJson = Json { ignoreUnknownKeys = true }
    private val persistedCookieListSerializer = ListSerializer(PersistedCookie.serializer())

    @Volatile
    private var loadedCookiesOwner: String? = null
    private val cookieLoadMutex = Mutex()
    private val socketLock = Any()
    private val clientLock = Any()
    private val connectGeneration = AtomicLong(0L)

    @Volatile
    private var cachedClientEntry: Pair<String, OkHttpClient>? = null

    @Volatile
    private var activeSocket: WebSocket? = null
    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private val retryAttempt = AtomicInteger()

    @Volatile
    private var lastSettings: ClipCascadeSettings? = null

    @Volatile
    private var lastInboundActivityMs: Long = 0L

    @Volatile
    private var negotiatedServerHeartbeatMs: Long = 0L

    private val cookieStore = ConcurrentHashMap<String, List<Cookie>>()
    private var cookieRevision = 0L // guarded by cookieStore

    private fun accountFingerprint(settings: ClipCascadeSettings): String =
        ClipCrypto.sha256Hex("${settings.normalizedBaseUrl()}\u0000${settings.username}")

    private fun cookieJar(gen: Long, ownerFingerprint: String) = SessionCookieJar(
        store = cookieStore,
        isCurrent = { gen == connectGeneration.get() },
        persist = { persistCookies(ownerFingerprint) },
        nowProvider = wallClock
    )

    private fun clearSessionCookies() = synchronized(cookieStore) {
        cookieRevision++
        loadedCookiesOwner = null
        cookieStore.clear()
        cookiePersistence.clear()
    }

    private suspend fun ensureCookiesLoaded(ownerFingerprint: String) {
        if (loadedCookiesOwner == ownerFingerprint) return
        cookieLoadMutex.withLock {
            if (loadedCookiesOwner != ownerFingerprint) {
                val restored = withContext(Dispatchers.IO) { loadPersistedCookies(ownerFingerprint) }
                synchronized(cookieStore) {
                    if (loadedCookiesOwner != ownerFingerprint) {
                        cookieStore.clear()
                        cookieStore.putAll(restored)
                        loadedCookiesOwner = ownerFingerprint
                    }
                }
            }
        }
    }

    fun connect(settings: ClipCascadeSettings, resetBackoff: Boolean = false, clearCookiesFirst: Boolean = false) {
        val baseUrl = settings.normalizedBaseUrl()
        if (baseUrl.isBlank() || settings.username.isBlank()) {
            connectGeneration.incrementAndGet()
            synchronized(socketLock) {
                connectJob?.cancel()
                reconnectJob?.cancel()
            }
            closeActiveSocketSilently("Unconfigured")
            _lastError.value = null
            _connectionState.value = ClipCascadeConnectionState.UNCONFIGURED
            return
        }

        val gen = connectGeneration.incrementAndGet()
        if (resetBackoff || clearCookiesFirst) retryAttempt.set(0)
        if (clearCookiesFirst) clearSessionCookies()
        lastSettings = settings
        _lastError.value = null

        synchronized(socketLock) {
            connectJob?.cancel()
            reconnectJob?.cancel()
        }
        closeActiveSocketSilently("Reconnecting")
        _connectionState.value = ClipCascadeConnectionState.RECONNECTING

        val ownerFingerprint = accountFingerprint(settings)
        val pw = settings.password

        val job = scope.launch(Dispatchers.IO) {
            ensureCookiesLoaded(ownerFingerprint)
            ensureActive()
            if (gen != connectGeneration.get()) return@launch

            val wsClient = getWsHttpClient(settings).newBuilder()
                .cookieJar(cookieJar(gen, ownerFingerprint))
                .build()
            val httpClient = getShortHttpClient(settings, gen, ownerFingerprint)

            when (performCsrfLogin(httpClient, baseUrl, settings, pw, gen, ownerFingerprint)) {
                LoginOutcome.AUTHENTICATED -> Unit
                LoginOutcome.AUTH_FAILED -> {
                    if (gen != connectGeneration.get()) return@launch
                    _lastError.value = "Authentication failed"
                    _connectionState.value = ClipCascadeConnectionState.AUTH_ERROR
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Authentication failed (invalid username or password); auto-reconnect stopped"
                    )
                    return@launch
                }
                LoginOutcome.TRANSIENT_FAILURE -> {
                    if (gen != connectGeneration.get()) return@launch
                    _lastError.value = "Login or network check failed"
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Login or session verification failed; scheduling reconnect"
                    )
                    scheduleReconnect(settings, gen)
                    return@launch
                }
            }

            ensureActive()
            if (gen != connectGeneration.get()) return@launch

            val wsPath = settings.normalizedWsPath()
            val wsUrl = baseUrl
                .replaceFirst("https://", "wss://", ignoreCase = true)
                .replaceFirst("http://", "ws://", ignoreCase = true) + wsPath

            val wsRequest = runCatching {
                Request.Builder().url(wsUrl).applyCustomHeaders(settings).build()
            }.getOrElse { err ->
                _lastError.value = err.message ?: err.javaClass.simpleName
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "Invalid WebSocket URL or header: ${err.message ?: err.javaClass.simpleName}"
                )
                if (gen == connectGeneration.get()) {
                    _connectionState.value = ClipCascadeConnectionState.PAUSED
                }
                return@launch
            }

            val hbMs = settings.heartbeatSec.coerceAtLeast(5) * 1000L
            val listener = object : WebSocketListener() {
                private var connectSentMs = 0L

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val isCurrent = synchronized(socketLock) {
                        gen == connectGeneration.get() && webSocket === activeSocket
                    }
                    if (!isCurrent) {
                        webSocket.close(1000, "Superseded")
                        return
                    }
                    val host = response.request.url.host
                    connectSentMs = clock()
                    webSocket.send(
                        "CONNECT\n" +
                            "accept-version:1.2\n" +
                            "host:$host\n" +
                            "heart-beat:$hbMs,$hbMs\n" +
                            "x-clipcascade-no-self-echo:true\n\n\u0000"
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val receivedMs = clock()
                    synchronized(socketLock) {
                        if (gen != connectGeneration.get() || webSocket !== activeSocket) return
                        lastInboundActivityMs = receivedMs
                    }
                    val frame = StompFrameCodec.parse(text) ?: return
                    when (frame.command) {
                        "CONNECTED" -> {
                            if (!webSocket.send("SUBSCRIBE\nid:sub-0\ndestination:/user/queue/cliptext\nack:auto\n\n\u0000")) return
                            val serverHbMs = StompFrameCodec.negotiatedServerHeartbeatMs(
                                frame.headers["heart-beat"],
                                hbMs
                            )
                            synchronized(socketLock) {
                                if (gen != connectGeneration.get() || webSocket !== activeSocket) return
                                retryAttempt.set(0)
                                negotiatedServerHeartbeatMs = serverHbMs
                                _rttMs.value = (receivedMs - connectSentMs).coerceAtLeast(0L)
                                _lastError.value = null
                                _connectionState.value = ClipCascadeConnectionState.CONNECTED
                                startHeartbeatLocked(webSocket, settings, gen, hbMs, serverHbMs)
                            }
                            ClipCascadeDiagnosticLogger.log(
                                ClipCascadeLogCategory.WS,
                                "P2S WebSocket connected: $wsUrl"
                            )
                            onConnected()
                        }
                        "ERROR" -> {
                            val errMsg = frame.headers["message"] ?: frame.body
                            _lastError.value = errMsg.take(200)
                            ClipCascadeDiagnosticLogger.log(
                                ClipCascadeLogCategory.WARN,
                                "STOMP ERROR: ${errMsg.take(200)}"
                            )
                            webSocket.close(1002, "STOMP ERROR")
                        }
                        "MESSAGE" -> {
                            val body = frame.body
                            if (body.isNotBlank()) {
                                runCatching {
                                    onPayloadReceived(body) {
                                        gen == connectGeneration.get() && webSocket === activeSocket
                                    }
                                }.onFailure { err ->
                                    ClipCascadeDiagnosticLogger.log(
                                        ClipCascadeLogCategory.WARN,
                                        "Failed to process remote message: ${err.message ?: err.javaClass.simpleName}"
                                    )
                                }
                            }
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    synchronized(socketLock) {
                        if (gen != connectGeneration.get() || webSocket !== activeSocket) return
                        detachSocketLocked()
                    }

                    val authRejected = response != null && isAuthRejectedResponse(response)
                    if (authRejected) {
                        val host = response?.request?.url?.host
                        clearCookiesForHost(host, gen, ownerFingerprint)
                        _lastError.value = "WebSocket auth rejected (HTTP ${response?.code})"
                        ClipCascadeDiagnosticLogger.log(
                            ClipCascadeLogCategory.WARN,
                            "WebSocket auth rejected (HTTP ${response?.code}); cleared cookies and reconnecting"
                        )
                        scheduleReconnect(settings, gen)
                        return
                    }

                    _lastError.value = t.message ?: t.javaClass.simpleName
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "WebSocket disconnected: ${t.message ?: "network error"}"
                    )
                    scheduleReconnect(settings, gen)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    val isCurrent = synchronized(socketLock) {
                        gen == connectGeneration.get() && webSocket === activeSocket
                    }
                    if (isCurrent) {
                        webSocket.close(if (code == 1005) 1000 else code, reason)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    synchronized(socketLock) {
                        if (gen != connectGeneration.get() || webSocket !== activeSocket) return
                        detachSocketLocked()
                    }
                    val state = _connectionState.value
                    if (state != ClipCascadeConnectionState.PAUSED &&
                        state != ClipCascadeConnectionState.UNCONFIGURED &&
                        state != ClipCascadeConnectionState.AUTH_ERROR
                    ) {
                        ClipCascadeDiagnosticLogger.log(
                            ClipCascadeLogCategory.WS,
                            "WebSocket closed ($code): $reason"
                        )
                        scheduleReconnect(settings, gen)
                    }
                }
            }

            try {
                synchronized(socketLock) {
                    if (gen != connectGeneration.get()) return@launch
                    val socket = wsClient.newWebSocket(wsRequest, listener)
                    activeSocket = socket
                    heartbeatJob?.cancel()
                    heartbeatJob = scope.launch(Dispatchers.IO) handshake@{
                        delay(settings.connectTimeoutSec.coerceAtLeast(3) * 1_000L)
                        synchronized(socketLock) {
                            if (gen != connectGeneration.get() || socket !== activeSocket ||
                                _connectionState.value != ClipCascadeConnectionState.RECONNECTING
                            ) return@handshake
                            detachSocketLocked()
                        }
                        socket.cancel()
                        _lastError.value = "Handshake timed out"
                        ClipCascadeDiagnosticLogger.log(
                            ClipCascadeLogCategory.WARN,
                            "WebSocket / STOMP handshake timed out"
                        )
                        scheduleReconnect(settings, gen)
                    }
                }
            } catch (err: Exception) {
                _lastError.value = err.message ?: err.javaClass.simpleName
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "Failed to create WebSocket: ${err.message ?: err.javaClass.simpleName}"
                )
                scheduleReconnect(settings, gen)
            }
        }
        synchronized(socketLock) {
            connectJob = job
        }
    }

    fun reconnectNow(settings: ClipCascadeSettings) {
        connect(settings, resetBackoff = true)
    }

    fun pause(reason: String = "Sync paused") {
        connectGeneration.incrementAndGet()
        synchronized(socketLock) {
            connectJob?.cancel()
            reconnectJob?.cancel()
        }
        closeActiveSocketSilently(reason)
        _connectionState.value = ClipCascadeConnectionState.PAUSED
        ClipCascadeDiagnosticLogger.log(ClipCascadeLogCategory.WS, reason)
    }

    fun stopWithoutClearingCredentials() {
        connectGeneration.incrementAndGet()
        synchronized(socketLock) {
            connectJob?.cancel()
            reconnectJob?.cancel()
        }
        closeActiveSocketSilently("Disabled")
        _lastError.value = null
        _connectionState.value = ClipCascadeConnectionState.UNCONFIGURED
    }

    fun disconnectAndClear() {
        connectGeneration.incrementAndGet()
        synchronized(socketLock) {
            connectJob?.cancel()
            reconnectJob?.cancel()
        }
        closeActiveSocketSilently("Logout")
        runCatching { cachedClientEntry?.second?.connectionPool?.evictAll() }
        clearSessionCookies()
        lastSettings = null
        retryAttempt.set(0)
        _lastError.value = null
        _connectionState.value = ClipCascadeConnectionState.UNCONFIGURED
    }

    fun onNetworkChanged(settingsOverride: ClipCascadeSettings? = null) {
        val settings = settingsOverride ?: lastSettings ?: return
        when (_connectionState.value) {
            ClipCascadeConnectionState.RECONNECTING -> {
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WS,
                    "Network changed while reconnecting; retrying immediately"
                )
                reconnectNow(settings)
            }
            ClipCascadeConnectionState.CONNECTED -> {
                val alive = activeSocket?.send("\n") ?: false
                if (!alive) {
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WS,
                        "WebSocket send failed after network change; reconnecting"
                    )
                    reconnectNow(settings)
                }
            }
            else -> Unit
        }
    }

    fun onNetworkLost() {
        val settings = lastSettings ?: return
        if (_connectionState.value != ClipCascadeConnectionState.CONNECTED) return
        val gen = connectGeneration.get()
        val old = synchronized(socketLock) { detachSocketLocked() }
        old?.cancel()
        ClipCascadeDiagnosticLogger.log(ClipCascadeLogCategory.WS, "Network lost; waiting to reconnect")
        scheduleReconnect(settings, gen)
    }

    /**
     * Active health check for wake-up (ACTION_SCREEN_ON, IME shown, ClipboardWindow opened, periodic check).
     * Detects Doze half-open sockets via [lastInboundActivityMs] and optional /whoami probe.
     */
    suspend fun performHealthCheck(forceProbe: Boolean = false) {
        val gen = connectGeneration.get()
        val settings = lastSettings ?: return
        val baseUrl = settings.normalizedBaseUrl()
        if (baseUrl.isBlank()) return
        val ownerFingerprint = accountFingerprint(settings)

        when (_connectionState.value) {
            ClipCascadeConnectionState.RECONNECTING -> {
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WS,
                    "Health check triggered immediate reconnect"
                )
                reconnectNow(settings)
            }
            ClipCascadeConnectionState.CONNECTED -> {
                val checkResult = withContext(Dispatchers.IO) {
                    ensureCookiesLoaded(ownerFingerprint)
                    val idleMs = clock() - lastInboundActivityMs
                    val serverHb = negotiatedServerHeartbeatMs
                    if (lastInboundActivityMs > 0L && StompFrameCodec.isHeartbeatTimedOut(idleMs, serverHb)) {
                        return@withContext SessionProbeResult.UNAVAILABLE to false
                    }
                    val wsAlive = activeSocket?.send("\n") == true
                    if (!wsAlive) return@withContext SessionProbeResult.UNAVAILABLE to false
                    val freshWindowMs = (settings.heartbeatSec.coerceAtLeast(10) * 2L + 10L) * 1_000L
                    if (!forceProbe && lastInboundActivityMs > 0L && idleMs in 0L..freshWindowMs) {
                        return@withContext SessionProbeResult.AUTHENTICATED to true
                    }
                    val probe = probeSessionAuthenticated(
                        getShortHttpClient(settings, gen, ownerFingerprint),
                        baseUrl,
                        settings,
                        gen
                    )
                    probe to true
                }
                if (gen != connectGeneration.get() || _connectionState.value != ClipCascadeConnectionState.CONNECTED) return
                val (probe, wsAlive) = checkResult
                if (!wsAlive) {
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Health check detected stale/dead socket; reconnecting"
                    )
                    reconnectNow(settings)
                } else if (probe == SessionProbeResult.UNAUTHENTICATED) {
                    val host = baseUrl.toHttpUrlOrNull()?.host
                    clearCookiesForHost(host, gen, ownerFingerprint)
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Health check detected expired session; clearing cookies and reconnecting"
                    )
                    reconnectNow(settings)
                }
            }
            else -> Unit
        }
    }

    /**
     * Isolated connection test: performs CSRF/SHA3-512 login, /whoami verification, and a short-lived
     * STOMP CONNECT -> CONNECTED -> DISCONNECT handshake without touching active connection state or cookies.
     * Returns handshake RTT in milliseconds on success.
     */
    suspend fun testConnection(settings: ClipCascadeSettings): Result<Long> = withContext(Dispatchers.IO) {
        val baseUrl = settings.normalizedBaseUrl()
        if (baseUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Server URL is empty"))
        }
        if (settings.username.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Username is empty"))
        }
        if (settings.password.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Password is empty"))
        }
        val timeoutSec = settings.connectTimeoutSec.toLong().coerceAtLeast(3L)
        val tempStore = ConcurrentHashMap<String, List<Cookie>>()
        val tempCookieJar: CookieJar = SessionCookieJar(
            store = tempStore,
            isCurrent = { true },
            persist = {},
            nowProvider = wallClock
        )
        val baseClient = buildHttpClient(settings)
        val shortClient = baseClient.newBuilder()
            .cookieJar(tempCookieJar)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .callTimeout(timeoutSec * 2L, TimeUnit.SECONDS)
            .build()
        val wsClient = baseClient.newBuilder()
            .cookieJar(tempCookieJar)
            .build()

        var tempSocket: WebSocket? = null
        try {
            // Step 1: GET /login
            val getReq = Request.Builder()
                .url("$baseUrl/login")
                .applyCustomHeaders(settings)
                .build()
            var csrfToken: String? = null
            var useSha3_512 = true
            shortClient.newCall(getReq).execute().use { resp ->
                if (!resp.isSuccessful && resp.code !in 300..399) {
                    return@withContext Result.failure(IllegalStateException("GET /login failed (HTTP ${resp.code})"))
                }
                val html = resp.body?.string().orEmpty()
                csrfToken = extractCsrfToken(html)
                useSha3_512 = html.contains("sha3_512", ignoreCase = true)
            }

            // Step 2: POST /login
            val submittedPassword = if (useSha3_512) ClipCrypto.sha3_512Hex(settings.password) else settings.password
            val formBuilder = FormBody.Builder()
                .add("username", settings.username)
                .add("password", submittedPassword)
            if (!csrfToken.isNullOrBlank()) {
                formBuilder.add("_csrf", csrfToken!!)
            }
            val postReq = Request.Builder()
                .url("$baseUrl/login")
                .post(formBuilder.build())
                .applyCustomHeaders(settings)
                .build()
            shortClient.newCall(postReq).execute().use { resp ->
                val targetUrl = if (resp.code in 300..399) {
                    resp.header("Location")?.let { resp.request.url.resolve(it) } ?: resp.request.url
                } else {
                    resp.request.url
                }
                val ok = (resp.isSuccessful || resp.code in 300..399) &&
                    !targetUrl.isLoginPage() &&
                    !targetUrl.encodedPath.trimEnd('/').endsWith("/error", ignoreCase = true) &&
                    "error" !in targetUrl.queryParameterNames
                if (!ok) {
                    return@withContext Result.failure(
                        IllegalStateException("Authentication failed (HTTP ${resp.code})")
                    )
                }
            }

            // Step 3: Verify /whoami
            val whoamiReq = Request.Builder()
                .url("$baseUrl/whoami")
                .applyCustomHeaders(settings)
                .build()
            shortClient.newCall(whoamiReq).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext Result.failure(IllegalStateException("Authentication failed (HTTP ${resp.code})"))
                }
                if (resp.code == 200) {
                    val body = resp.body?.string().orEmpty()
                    if (resp.request.url.isLoginPage() || !sessionMatchesUser(body, settings.username)) {
                        return@withContext Result.failure(IllegalStateException("/whoami user mismatch"))
                    }
                }
            }

            // Step 4: Verify WebSocket + STOMP CONNECT -> CONNECTED -> DISCONNECT
            val wsPath = settings.normalizedWsPath()
            val wsUrl = baseUrl
                .replaceFirst("https://", "wss://", ignoreCase = true)
                .replaceFirst("http://", "ws://", ignoreCase = true) + wsPath
            val wsRequest = Request.Builder().url(wsUrl).applyCustomHeaders(settings).build()

            val handshakeDeferred = CompletableDeferred<Long>()
            val startedMs = clock()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val host = response.request.url.host
                    webSocket.send(
                        "CONNECT\n" +
                            "accept-version:1.2\n" +
                            "host:$host\n" +
                            "heart-beat:0,0\n" +
                            "x-clipcascade-no-self-echo:true\n\n\u0000"
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = StompFrameCodec.parse(text) ?: return
                    when (frame.command) {
                        "CONNECTED" -> {
                            val rtt = (clock() - startedMs).coerceAtLeast(0L)
                            webSocket.send("DISCONNECT\n\n\u0000")
                            webSocket.close(1000, "Test complete")
                            handshakeDeferred.complete(rtt)
                        }
                        "ERROR" -> {
                            val err = frame.headers["message"] ?: frame.body
                            webSocket.close(1002, "STOMP ERROR")
                            handshakeDeferred.completeExceptionally(IllegalStateException("STOMP ERROR: $err"))
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val msg = if (response != null) {
                        "WebSocket failed (HTTP ${response.code}): ${t.message ?: response.message}"
                    } else {
                        t.message ?: t.javaClass.simpleName
                    }
                    handshakeDeferred.completeExceptionally(IllegalStateException(msg, t))
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!handshakeDeferred.isCompleted) {
                        handshakeDeferred.completeExceptionally(
                            IllegalStateException("WebSocket closed before CONNECTED ($code: $reason)")
                        )
                    }
                }
            }

            tempSocket = wsClient.newWebSocket(wsRequest, listener)
            val rtt = withTimeout(timeoutSec * 1_000L) { handshakeDeferred.await() }
            Result.success(rtt)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { tempSocket?.cancel() }
            runCatching { baseClient.connectionPool.evictAll() }
            runCatching { baseClient.dispatcher.executorService.shutdown() }
        }
    }

    fun sendClipboardPayload(payloadJson: String): Boolean = synchronized(socketLock) {
        if (_connectionState.value != ClipCascadeConnectionState.CONNECTED) return false
        val ws = activeSocket ?: return false
        ws.send("SEND\ndestination:/app/cliptext\ncontent-type:application/json\n\n$payloadJson\u0000")
    }

    private fun clearCookiesForHost(host: String?, gen: Long, ownerFingerprint: String) = synchronized(cookieStore) {
        if (gen != connectGeneration.get()) return@synchronized
        if (!host.isNullOrBlank()) {
            cookieStore.keys.filter { domain -> host == domain || host.endsWith(".$domain") }
                .forEach { cookieStore.remove(it) }
        } else {
            cookieStore.clear()
        }
        persistCookies(ownerFingerprint)
    }

    private fun isAuthRejectedResponse(response: Response): Boolean {
        if (response.code == 401 || response.code == 403) return true
        if (response.code in 300..399) {
            val loc = response.header("Location").orEmpty()
            if (response.request.url.resolve(loc)?.isLoginPage() == true) return true
        }
        return response.request.url.isLoginPage()
    }

    private fun persistCookies(ownerFingerprint: String) {
        val revision = ++cookieRevision
        val now = wallClock()
        val list = cookieStore.flatMap { (host, cookies) ->
            cookies.filter { it.expiresAt >= now && it.value.isNotEmpty() }.map { c ->
                PersistedCookie(
                    hostKey = host,
                    name = c.name,
                    value = c.value,
                    domain = c.domain,
                    path = c.path,
                    expiresAt = c.expiresAt,
                    secure = c.secure,
                    httpOnly = c.httpOnly,
                    hostOnly = c.hostOnly
                )
            }
        }
        if (list.isEmpty()) {
            cookiePersistence.clear()
            return
        }
        val raw = cookieJson.encodeToString(persistedCookieListSerializer, list)
        scope.launch(Dispatchers.IO) {
            synchronized(cookieStore) {
                if (revision == cookieRevision) {
                    cookiePersistence.save(ownerFingerprint, raw)
                }
            }
        }
    }

    private fun loadPersistedCookies(ownerFingerprint: String): Map<String, List<Cookie>> {
        val raw = cookiePersistence.load(ownerFingerprint)
        if (raw.isBlank()) return emptyMap()
        val now = wallClock()
        return runCatching {
            val list = cookieJson.decodeFromString(persistedCookieListSerializer, raw)
            list.filter { it.expiresAt >= now && it.value.isNotEmpty() }
                .groupBy { it.domain }
                .mapValues { (_, items) ->
                    items.map { pc ->
                        Cookie.Builder()
                            .name(pc.name)
                            .value(pc.value)
                            .apply {
                                if (pc.hostOnly) hostOnlyDomain(pc.domain) else domain(pc.domain)
                                if (pc.secure) secure()
                                if (pc.httpOnly) httpOnly()
                            }
                            .path(pc.path)
                            .expiresAt(pc.expiresAt)
                            .build()
                    }
                }
        }.getOrDefault(emptyMap())
    }

    private fun detachSocketLocked(): WebSocket? {
        val old = activeSocket
        activeSocket = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        negotiatedServerHeartbeatMs = 0L
        _rttMs.value = null
        return old
    }

    private fun closeActiveSocketSilently(reason: String) {
        val wasConnected = _connectionState.value == ClipCascadeConnectionState.CONNECTED
        val old = synchronized(socketLock) { detachSocketLocked() } ?: return
        if (wasConnected) old.close(1000, reason) else old.cancel()
    }

    private fun startHeartbeatLocked(
        socket: WebSocket,
        settings: ClipCascadeSettings,
        gen: Long,
        intervalMs: Long,
        serverHbMs: Long
    ) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(intervalMs)
                val timeoutMs = synchronized(socketLock) {
                    if (gen != connectGeneration.get() || socket !== activeSocket) return@launch
                    val idleMs = clock() - lastInboundActivityMs
                    if (!StompFrameCodec.isHeartbeatTimedOut(idleMs, serverHbMs)) return@synchronized null
                    detachSocketLocked()
                    idleMs
                }
                if (timeoutMs != null) {
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "STOMP heartbeat timed out (${timeoutMs}ms idle); reconnecting"
                    )
                    socket.cancel()
                    scheduleReconnect(settings, gen)
                    return@launch
                }
                if (!socket.send("\n")) return@launch
            }
        }
    }

    private fun scheduleReconnect(settings: ClipCascadeSettings, gen: Long) {
        synchronized(socketLock) {
            if (gen != connectGeneration.get()) return
            val currentState = _connectionState.value
            if (currentState == ClipCascadeConnectionState.PAUSED ||
                currentState == ClipCascadeConnectionState.UNCONFIGURED ||
                currentState == ClipCascadeConnectionState.AUTH_ERROR
            ) {
                return
            }
            if (ReconnectBackoff.shouldStopRetrying(settings.maxRetries, retryAttempt.get())) {
                _connectionState.value = ClipCascadeConnectionState.PAUSED
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "Max retries reached (${settings.maxRetries}); auto-reconnect paused"
                )
                return
            }
            _connectionState.value = ClipCascadeConnectionState.RECONNECTING
            val attempt = retryAttempt.getAndIncrement()
            val delaySec = ReconnectBackoff.nextDelaySeconds(
                mode = settings.backoffMode,
                initialRetrySec = settings.initialRetrySec,
                maxRetrySec = settings.maxRetrySec,
                retryAttempt = attempt
            )
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WS,
                "Scheduling reconnect #${attempt + 1} in ${delaySec}s"
            )
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(delaySec * 1_000L)
                if (gen == connectGeneration.get()) {
                    connect(settings)
                }
            }
        }
    }

    private fun performCsrfLogin(
        client: OkHttpClient,
        baseUrl: String,
        settings: ClipCascadeSettings,
        pw: String,
        gen: Long,
        ownerFingerprint: String
    ): LoginOutcome {
        return runCatching {
            val host = baseUrl.toHttpUrlOrNull()?.host
            val probeUrl = "$baseUrl/whoami".toHttpUrlOrNull() ?: return LoginOutcome.TRANSIENT_FAILURE
            if (client.cookieJar.loadForRequest(probeUrl).isNotEmpty()) {
                when (probeSessionAuthenticated(client, baseUrl, settings, gen)) {
                    SessionProbeResult.AUTHENTICATED -> return LoginOutcome.AUTHENTICATED
                    SessionProbeResult.UNAUTHENTICATED -> {
                        clearCookiesForHost(host, gen, ownerFingerprint)
                        ClipCascadeDiagnosticLogger.log(
                            ClipCascadeLogCategory.WARN,
                            "Cached session cookie expired; cleared"
                        )
                    }
                    SessionProbeResult.UNAVAILABLE -> {
                        if (pw.isBlank()) return LoginOutcome.TRANSIENT_FAILURE
                    }
                }
            }
            if (pw.isBlank()) {
                return LoginOutcome.AUTH_FAILED
            }
            if (gen != connectGeneration.get()) {
                return LoginOutcome.TRANSIENT_FAILURE
            }

            val getReq = Request.Builder()
                .url("$baseUrl/login")
                .applyCustomHeaders(settings)
                .build()
            var csrfToken: String? = null
            var useSha3_512 = true
            var alreadyLoggedIn = false
            var serverError = false
            client.newCall(getReq).execute().use { resp ->
                if (resp.code in 500..599) {
                    serverError = true
                } else {
                    val html = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && !resp.request.url.isLoginPage() && !html.contains("loginForm")) {
                        alreadyLoggedIn = true
                    } else {
                        csrfToken = extractCsrfToken(html)
                        useSha3_512 = html.contains("sha3_512", ignoreCase = true)
                    }
                }
            }
            if (serverError) return LoginOutcome.TRANSIENT_FAILURE
            if (alreadyLoggedIn && probeSessionAuthenticated(client, baseUrl, settings, gen) != SessionProbeResult.UNAUTHENTICATED) {
                return LoginOutcome.AUTHENTICATED
            }

            if (gen != connectGeneration.get()) return LoginOutcome.TRANSIENT_FAILURE
            val submittedPassword = if (useSha3_512) ClipCrypto.sha3_512Hex(pw) else pw
            val formBuilder = FormBody.Builder()
                .add("username", settings.username)
                .add("password", submittedPassword)
            if (!csrfToken.isNullOrBlank()) {
                formBuilder.add("_csrf", csrfToken!!)
            }

            val postReq = Request.Builder()
                .url("$baseUrl/login")
                .post(formBuilder.build())
                .applyCustomHeaders(settings)
                .build()

            var postOutcome = LoginOutcome.AUTHENTICATED
            client.newCall(postReq).execute().use { resp ->
                val targetUrl = if (resp.code in 300..399) {
                    resp.header("Location")?.let { resp.request.url.resolve(it) } ?: resp.request.url
                } else {
                    resp.request.url
                }
                when {
                    resp.code in 500..599 -> {
                        postOutcome = LoginOutcome.TRANSIENT_FAILURE
                    }
                    resp.code == 401 || resp.code == 403 ||
                        (targetUrl.isLoginPage() && "error" in targetUrl.queryParameterNames) -> {
                        postOutcome = LoginOutcome.AUTH_FAILED
                        ClipCascadeDiagnosticLogger.log(
                            ClipCascadeLogCategory.WARN,
                            "Login rejected by server (HTTP ${resp.code}, path=${targetUrl.encodedPath})"
                        )
                    }
                    !((resp.isSuccessful || resp.code in 300..399) &&
                        !targetUrl.isLoginPage() &&
                        !targetUrl.encodedPath.trimEnd('/').endsWith("/error", ignoreCase = true) &&
                        "error" !in targetUrl.queryParameterNames) -> {
                        postOutcome = LoginOutcome.TRANSIENT_FAILURE
                        ClipCascadeDiagnosticLogger.log(
                            ClipCascadeLogCategory.WARN,
                            "Unexpected login response (HTTP ${resp.code}, path=${targetUrl.encodedPath})"
                        )
                    }
                }
            }
            if (postOutcome != LoginOutcome.AUTHENTICATED) {
                if (postOutcome == LoginOutcome.AUTH_FAILED) {
                    clearCookiesForHost(host, gen, ownerFingerprint)
                }
                return postOutcome
            }

            return when (probeSessionAuthenticated(client, baseUrl, settings, gen)) {
                SessionProbeResult.UNAUTHENTICATED -> {
                    clearCookiesForHost(host, gen, ownerFingerprint)
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Post-login /whoami verification failed"
                    )
                    LoginOutcome.AUTH_FAILED
                }
                SessionProbeResult.AUTHENTICATED, SessionProbeResult.UNAVAILABLE -> LoginOutcome.AUTHENTICATED
            }
        }.getOrElse { err ->
            ClipCascadeDiagnosticLogger.log(
                ClipCascadeLogCategory.WARN,
                "Login request error: ${err.message ?: err.javaClass.simpleName}"
            )
            LoginOutcome.TRANSIENT_FAILURE
        }
    }

    internal fun extractCsrfToken(html: String): String? {
        val patterns = listOf(
            Regex("name=[\"']_csrf[\"'][^>]*value=[\"']([^\"']+)[\"']"),
            Regex("value=[\"']([^\"']+)[\"'][^>]*name=[\"']_csrf[\"']"),
            Regex("<meta[^>]*name=[\"']_csrf[\"'][^>]*content=[\"']([^\"']+)[\"']"),
            Regex("<meta[^>]*content=[\"']([^\"']+)[\"'][^>]*name=[\"']_csrf[\"']")
        )
        return patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1) }
    }

    private fun probeSessionAuthenticated(
        client: OkHttpClient,
        baseUrl: String,
        settings: ClipCascadeSettings,
        gen: Long
    ): SessionProbeResult {
        return runCatching {
            val req = Request.Builder()
                .url("$baseUrl/whoami")
                .applyCustomHeaders(settings)
                .build()
            val startedMs = clock()
            val result = client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404, in 500..599 -> SessionProbeResult.UNAVAILABLE
                    401, 403 -> SessionProbeResult.UNAUTHENTICATED
                    in 300..399 -> {
                        val loc = resp.header("Location").orEmpty()
                        if (resp.request.url.resolve(loc)?.isLoginPage() == true) {
                            SessionProbeResult.UNAUTHENTICATED
                        } else {
                            SessionProbeResult.UNAVAILABLE
                        }
                    }
                    200 -> {
                        val body = resp.body?.string().orEmpty()
                        if (resp.request.url.isLoginPage()) {
                            SessionProbeResult.UNAUTHENTICATED
                        } else if (sessionMatchesUser(body, settings.username)) {
                            SessionProbeResult.AUTHENTICATED
                        } else {
                            SessionProbeResult.UNAUTHENTICATED
                        }
                    }
                    else -> SessionProbeResult.UNAVAILABLE
                }
            }
            if (result == SessionProbeResult.AUTHENTICATED) {
                val elapsedMs = (clock() - startedMs).coerceAtLeast(0L)
                synchronized(socketLock) {
                    if (gen == connectGeneration.get() &&
                        activeSocket != null &&
                        _connectionState.value == ClipCascadeConnectionState.CONNECTED
                    ) {
                        _rttMs.value = elapsedMs
                    }
                }
            }
            result
        }.getOrDefault(SessionProbeResult.UNAVAILABLE)
    }

    private fun Request.Builder.applyCustomHeaders(settings: ClipCascadeSettings): Request.Builder {
        settings.customHeaders.forEach { h ->
            if (h.key.isNotBlank()) {
                runCatching { addHeader(h.key.trim(), h.value) }.onFailure {
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Ignored invalid custom HTTP header '${h.key}'"
                    )
                }
            }
        }
        return this
    }

    private fun getWsHttpClient(settings: ClipCascadeSettings): OkHttpClient {
        val timeoutSec = settings.connectTimeoutSec.toLong().coerceAtLeast(3L)
        val key = "$timeoutSec\u0000${settings.customCaPem}"
        cachedClientEntry?.let { (cachedKey, cachedClient) ->
            if (cachedKey == key) return cachedClient
        }
        var oldClient: OkHttpClient? = null
        val created = synchronized(clientLock) {
            val current = cachedClientEntry
            if (current != null && current.first == key) {
                current.second
            } else {
                oldClient = current?.second
                buildHttpClient(settings).also { fresh ->
                    cachedClientEntry = key to fresh
                }
            }
        }
        oldClient?.let { obsolete ->
            runCatching { obsolete.connectionPool.evictAll() }
            runCatching { obsolete.dispatcher.executorService.shutdown() }
        }
        return created
    }

    private fun getShortHttpClient(
        settings: ClipCascadeSettings,
        gen: Long,
        ownerFingerprint: String
    ): OkHttpClient {
        val timeoutSec = settings.connectTimeoutSec.toLong().coerceAtLeast(3L)
        return getWsHttpClient(settings)
            .newBuilder()
            .cookieJar(cookieJar(gen, ownerFingerprint))
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .callTimeout(timeoutSec * 2L, TimeUnit.SECONDS)
            .build()
    }

    private fun buildHttpClient(settings: ClipCascadeSettings): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .followRedirects(true)
            .connectTimeout(settings.connectTimeoutSec.toLong().coerceAtLeast(3L), TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)

        if (settings.customCaPem.isNotBlank()) {
            runCatching {
                val cf = CertificateFactory.getInstance("X.509")
                val certs = cf.generateCertificates(
                    ByteArrayInputStream(settings.customCaPem.toByteArray(Charsets.UTF_8))
                )
                if (certs.isEmpty()) {
                    ClipCascadeDiagnosticLogger.log(
                        ClipCascadeLogCategory.WARN,
                        "Custom CA certificate contained no valid X.509 certificates"
                    )
                    return@runCatching
                }
                val customKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    certs.forEachIndexed { idx, cert ->
                        setCertificateEntry("custom_ca_$idx", cert)
                    }
                }
                val customTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    .apply { init(customKs) }
                val customTm = customTmf.trustManagers.first { it is X509TrustManager } as X509TrustManager

                val systemTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    .apply { init(null as KeyStore?) }
                val systemTm = systemTmf.trustManagers.firstOrNull { it is X509TrustManager } as? X509TrustManager

                val mergedTm = if (systemTm != null) {
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                            systemTm.checkClientTrusted(chain, authType)
                        }

                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                            try {
                                systemTm.checkServerTrusted(chain, authType)
                            } catch (_: CertificateException) {
                                customTm.checkServerTrusted(chain, authType)
                            }
                        }

                        override fun getAcceptedIssuers(): Array<X509Certificate> =
                            systemTm.acceptedIssuers + customTm.acceptedIssuers
                    }
                } else {
                    customTm
                }

                val sslContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(mergedTm), null) }
                builder.sslSocketFactory(sslContext.socketFactory, mergedTm)
            }.onFailure { err ->
                ClipCascadeDiagnosticLogger.log(
                    ClipCascadeLogCategory.WARN,
                    "Failed to apply custom CA certificate: ${err.message ?: err.javaClass.simpleName}"
                )
            }
        }
        return builder.build()
    }
}
