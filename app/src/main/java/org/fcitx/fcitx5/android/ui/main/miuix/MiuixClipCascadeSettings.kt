/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.miuix

import android.content.ClipData
import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeBackoffMode
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeConnectionState
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeCustomHeader
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeDiagnosticLogger
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeFilter
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeLogCategory
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeManager
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeRegexRule
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCrypto
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.MAX_CA_CERT_BYTES
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.MAX_CONNECT_TIMEOUT_SEC
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.QuietHoursSchedule
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.parseE2eeIterations
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.validHeader
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.validServerUrl
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.ui.main.settings.miuix.FieldSpec
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixActionButton
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixDiagnosticLogEntry
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixDialogState
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixIconKind
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixItem
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixMenuItem
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixPageState
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixSection
import org.fcitx.fcitx5.android.ui.main.settings.miuix.MiuixSettingsController
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.fcitx.fcitx5.android.utils.queryFileName
import org.fcitx.fcitx5.android.utils.toast
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID

internal class MiuixClipCascadeSettings(
    private val activity: AppCompatActivity,
    private val controller: MiuixSettingsController,
    private val scope: CoroutineScope,
    private val navigate: (SettingsRoute) -> Unit,
    private val launchCaCertPicker: (onImported: () -> Unit) -> Unit,
) {
    private val cancelStr get() = activity.getString(android.R.string.cancel)
    private val okStr get() = activity.getString(android.R.string.ok)
    private val deleteStr get() = activity.getString(R.string.delete)

    fun statusLabel(state: ClipCascadeConnectionState, pausedByQuiet: Boolean): String = when (state) {
        ClipCascadeConnectionState.CONNECTED -> activity.getString(R.string.clipcascade_status_connected)
        ClipCascadeConnectionState.RECONNECTING -> activity.getString(R.string.clipcascade_status_reconnecting)
        ClipCascadeConnectionState.PAUSED -> if (pausedByQuiet) {
            activity.getString(R.string.clipcascade_status_paused_quiet)
        } else {
            activity.getString(R.string.clipcascade_status_paused)
        }
        ClipCascadeConnectionState.AUTH_ERROR -> activity.getString(R.string.clipcascade_status_auth_error)
        ClipCascadeConnectionState.UNCONFIGURED -> activity.getString(R.string.clipcascade_status_unconfigured)
    }

    fun statusSummary(
        state: ClipCascadeConnectionState,
        rttMs: Long?,
        pendingOutbox: Int,
        pausedByQuiet: Boolean,
        keystoreUnavailable: Boolean,
    ): String {
        val label = statusLabel(state, pausedByQuiet)
        val base = if (rttMs != null && state == ClipCascadeConnectionState.CONNECTED) {
            activity.getString(R.string.clipcascade_status_summary_rtt, label, rttMs, pendingOutbox)
        } else {
            activity.getString(R.string.clipcascade_status_summary_no_rtt, label, pendingOutbox)
        }
        return if (keystoreUnavailable) {
            "$base\n${activity.getString(R.string.clipcascade_keystore_warning)}"
        } else {
            base
        }
    }

    fun buildMainClipCascadeItems(
        listeningEnabled: Boolean,
        testing: Boolean,
        onStartTest: () -> Unit,
        onEndTest: () -> Unit,
        onRefresh: () -> Unit,
    ): Pair<List<MiuixItem>, List<MiuixSection>> {
        val initialized = ClipCascadeManager.isInitialized()
        val settings = ClipCascadeManager.currentSettings()
        val active = listeningEnabled && initialized && settings.enabled
        val state = if (initialized) ClipCascadeManager.connectionState.value else ClipCascadeConnectionState.UNCONFIGURED
        val rtt = if (initialized) ClipCascadeManager.rttMs.value else null
        val pending = if (initialized) ClipCascadeManager.pendingOutboxCount.value else 0
        val pausedQuiet = if (initialized) ClipCascadeManager.pausedByQuietHours.value else false
        val ksUnavailable = if (initialized) ClipCascadeManager.keystoreUnavailable.value else false

        val primaryItems = buildList {
            add(
                MiuixItem.Switch(
                    id = "cc_enable",
                    title = activity.getString(R.string.clipcascade_enable),
                    checked = settings.enabled,
                    enabled = listeningEnabled && initialized,
                    onCheckedChange = { checked ->
                        ClipCascadeManager.updateSettings { it.copy(enabled = checked) }
                        onRefresh()
                    },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_status",
                    title = activity.getString(R.string.clipcascade_status_title),
                    summary = statusSummary(state, rtt, pending, pausedQuiet, ksUnavailable),
                    enabled = active,
                    onClick = { navigate(SettingsRoute.ClipCascadeDiagnostics) },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_server_url",
                    title = activity.getString(R.string.clipcascade_server_url),
                    summary = settings.serverUrl.ifBlank { null },
                    enabled = active,
                    onClick = {
                        controller.dialogState = MiuixDialogState.TextInput(
                            title = activity.getString(R.string.clipcascade_server_url),
                            initialValue = settings.serverUrl,
                            hint = "https://clipcascade.example.com",
                            cancelText = cancelStr,
                            okText = okStr,
                            validator = { raw ->
                                if (raw.isNotBlank() && !validServerUrl(raw)) {
                                    activity.getString(R.string.clipcascade_invalid_url)
                                } else null
                            },
                            onDismiss = { controller.dialogState = null },
                            onConfirm = { raw ->
                                controller.dialogState = null
                                ClipCascadeManager.updateSettings(reconnectIfChanged = true) {
                                    it.copy(serverUrl = raw.trim())
                                }
                                onRefresh()
                            },
                        )
                    },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_username",
                    title = activity.getString(R.string.clipcascade_username),
                    summary = settings.username.ifBlank { null },
                    enabled = active,
                    onClick = {
                        controller.dialogState = MiuixDialogState.TextInput(
                            title = activity.getString(R.string.clipcascade_username),
                            initialValue = settings.username,
                            cancelText = cancelStr,
                            okText = okStr,
                            onDismiss = { controller.dialogState = null },
                            onConfirm = { raw ->
                                controller.dialogState = null
                                ClipCascadeManager.updateSettings(reconnectIfChanged = true) {
                                    it.copy(username = raw.trim())
                                }
                                onRefresh()
                            },
                        )
                    },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_password",
                    title = activity.getString(R.string.clipcascade_password),
                    summary = if (settings.password.isEmpty()) {
                        activity.getString(R.string.sync_clipboard_password_not_set)
                    } else {
                        "••••••"
                    },
                    enabled = active,
                    onClick = {
                        controller.dialogState = MiuixDialogState.TextInput(
                            title = activity.getString(R.string.clipcascade_password),
                            initialValue = settings.password,
                            isPassword = true,
                            cancelText = cancelStr,
                            okText = okStr,
                            onDismiss = { controller.dialogState = null },
                            onConfirm = { raw ->
                                controller.dialogState = null
                                ClipCascadeManager.updateSettings(reconnectIfChanged = true) {
                                    it.copy(password = raw)
                                }
                                onRefresh()
                            },
                        )
                    },
                )
            )

            add(
                MiuixItem.Switch(
                    id = "cc_auto_upload",
                    title = activity.getString(R.string.clipcascade_auto_upload),
                    checked = settings.autoUpload,
                    enabled = active,
                    onCheckedChange = { checked ->
                        ClipCascadeManager.updateSettings { it.copy(autoUpload = checked) }
                        onRefresh()
                    },
                )
            )

            add(
                MiuixItem.Switch(
                    id = "cc_auto_receive",
                    title = activity.getString(R.string.clipcascade_auto_receive),
                    checked = settings.autoReceive,
                    enabled = active,
                    onCheckedChange = { checked ->
                        ClipCascadeManager.updateSettings { it.copy(autoReceive = checked) }
                        onRefresh()
                    },
                )
            )

            add(
                MiuixItem.Switch(
                    id = "cc_write_system",
                    title = activity.getString(R.string.clipcascade_write_system),
                    checked = settings.writeSystemClipboard,
                    enabled = active,
                    onCheckedChange = { checked ->
                        ClipCascadeManager.updateSettings { it.copy(writeSystemClipboard = checked) }
                        onRefresh()
                    },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_test_connection",
                    title = activity.getString(R.string.clipcascade_test_connection),
                    summary = activity.getString(R.string.clipcascade_test_connection_summary),
                    enabled = active && !testing,
                    onClick = {
                        val cur = ClipCascadeManager.currentSettings()
                        if (!cur.isConfigured()) {
                            showInfoDialog(
                                activity.getString(R.string.clipcascade_test_connection),
                                activity.getString(R.string.clipcascade_not_configured)
                            )
                            return@Arrow
                        }
                        onStartTest()
                        scope.launch {
                            val result = ClipCascadeManager.testConnection(cur)
                            onEndTest()
                            val msg = result.fold(
                                onSuccess = { handshakeMs ->
                                    activity.getString(R.string.clipcascade_test_success, handshakeMs)
                                },
                                onFailure = { err ->
                                    activity.getString(
                                        R.string.clipcascade_test_failed,
                                        err.localizedMessage ?: err.javaClass.simpleName
                                    )
                                }
                            )
                            showInfoDialog(activity.getString(R.string.clipcascade_test_connection), msg)
                        }
                    },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_reconnect",
                    title = activity.getString(R.string.clipcascade_reconnect_now),
                    enabled = active && settings.isConfigured(),
                    showArrow = false,
                    onClick = {
                        ClipCascadeManager.reconnectNow()
                        activity.toast(R.string.clipcascade_reconnecting_toast)
                    },
                )
            )

            val isPaused = state == ClipCascadeConnectionState.PAUSED
            add(
                MiuixItem.Arrow(
                    id = "cc_pause_resume",
                    title = activity.getString(
                        if (isPaused) R.string.clipcascade_resume_sync else R.string.clipcascade_pause_sync
                    ),
                    enabled = active && settings.isConfigured(),
                    showArrow = false,
                    onClick = {
                        ClipCascadeManager.togglePauseResume()
                        onRefresh()
                    },
                )
            )

            add(
                MiuixItem.Arrow(
                    id = "cc_logout_clear",
                    title = activity.getString(R.string.clipcascade_logout_clear),
                    summary = activity.getString(R.string.clipcascade_logout_clear_summary),
                    enabled = initialized && (settings.serverUrl.isNotBlank() || settings.username.isNotBlank() || pending > 0),
                    showArrow = false,
                    onClick = {
                        controller.dialogState = MiuixDialogState.Confirm(
                            title = activity.getString(R.string.clipcascade_logout_clear),
                            summary = activity.getString(R.string.clipcascade_logout_confirm),
                            confirmText = okStr,
                            cancelText = cancelStr,
                            onDismiss = { controller.dialogState = null },
                            onConfirm = {
                                controller.dialogState = null
                                ClipCascadeManager.disconnectAndClear()
                                onRefresh()
                            },
                        )
                    },
                )
            )
        }

        val subPageSections = if (active) {
            listOf(
                MiuixSection(
                    title = activity.getString(R.string.clipcascade_advanced_section),
                    items = listOf(
                        MiuixItem.Arrow(
                            id = "cc_nav_advanced",
                            title = activity.getString(R.string.clipcascade_advanced_title),
                            summary = activity.getString(R.string.clipcascade_advanced_summary),
                            onClick = { navigate(SettingsRoute.ClipCascadeAdvanced) },
                        ),
                        MiuixItem.Arrow(
                            id = "cc_nav_quiet_hours",
                            title = activity.getString(R.string.clipcascade_quiet_hours_title),
                            summary = if (settings.quietHoursEnabled) {
                                activity.getString(
                                    R.string.clipcascade_quiet_hours_window_summary,
                                    QuietHoursSchedule.formatMinutes(settings.quietStartMinute),
                                    QuietHoursSchedule.formatMinutes(settings.quietEndMinute)
                                )
                            } else {
                                activity.getString(R.string.clipcascade_quiet_hours_summary)
                            },
                            onClick = { navigate(SettingsRoute.ClipCascadeQuietHours) },
                        ),
                        MiuixItem.Arrow(
                            id = "cc_nav_privacy_outbox",
                            title = activity.getString(R.string.clipcascade_privacy_outbox_title),
                            summary = activity.getString(R.string.clipcascade_privacy_outbox_summary),
                            onClick = { navigate(SettingsRoute.ClipCascadePrivacyOutbox) },
                        ),
                        MiuixItem.Arrow(
                            id = "cc_nav_diagnostics",
                            title = activity.getString(R.string.clipcascade_diagnostics_title),
                            summary = activity.getString(R.string.clipcascade_diagnostics_summary),
                            onClick = { navigate(SettingsRoute.ClipCascadeDiagnostics) },
                        ),
                    ),
                )
            )
        } else {
            emptyList()
        }

        return primaryItems to subPageSections
    }

    fun observeMainStatus(onChange: () -> Unit): Job? {
        if (!ClipCascadeManager.isInitialized()) return null
        return scope.launch {
            combine(
                ClipCascadeManager.connectionState,
                ClipCascadeManager.rttMs,
                ClipCascadeManager.pendingOutboxCount,
                ClipCascadeManager.pausedByQuietHours,
                ClipCascadeManager.keystoreUnavailable,
            ) { _, _, _, _, _ -> Unit }.collect {
                onChange()
            }
        }
    }

    fun renderAdvancedPage(): Job? {
        val title = activity.getString(R.string.clipcascade_advanced_title)

        fun rebuild() {
            val s = ClipCascadeManager.currentSettings()
            val invalidNum = activity.getString(R.string.clipcascade_invalid_number)

            val serverSection = MiuixSection(
                title = activity.getString(R.string.clipcascade_ca_section),
                items = buildList {
                    add(
                        MiuixItem.Arrow(
                            id = "cc_ws_path",
                            title = activity.getString(R.string.clipcascade_ws_path),
                            summary = s.normalizedWsPath(),
                            onClick = {
                                controller.dialogState = MiuixDialogState.TextInput(
                                    title = activity.getString(R.string.clipcascade_ws_path),
                                    initialValue = s.wsPath,
                                    hint = "/clipsocket",
                                    cancelText = cancelStr,
                                    okText = okStr,
                                    onDismiss = { controller.dialogState = null },
                                    onConfirm = { raw ->
                                        controller.dialogState = null
                                        ClipCascadeManager.updateSettings(reconnectIfChanged = true) {
                                            it.copy(wsPath = raw.trim().ifBlank { "/clipsocket" })
                                        }
                                        rebuild()
                                    },
                                )
                            },
                        )
                    )
                    add(
                        MiuixItem.Arrow(
                            id = "cc_ca_import",
                            title = activity.getString(R.string.clipcascade_ca_import),
                            summary = s.customCaName.ifBlank { activity.getString(R.string.clipcascade_ca_none) },
                            onClick = { launchCaCertPicker(::rebuild) },
                        )
                    )
                    if (s.customCaPem.isNotBlank()) {
                        add(
                            MiuixItem.Arrow(
                                id = "cc_ca_clear",
                                title = activity.getString(R.string.clipcascade_ca_clear),
                                showArrow = false,
                                onClick = {
                                    ClipCascadeManager.updateSettings(reconnectIfChanged = true) {
                                        it.copy(customCaPem = "", customCaName = "")
                                    }
                                    rebuild()
                                },
                            )
                        )
                    }
                },
            )

            val headersSection = MiuixSection(
                title = activity.getString(R.string.clipcascade_headers_section),
                items = buildList {
                    add(
                        MiuixItem.Arrow(
                            id = "cc_header_add",
                            title = activity.getString(R.string.clipcascade_headers_add),
                            onClick = { showHeaderDialog(existing = null, onSaved = ::rebuild) },
                        )
                    )
                    if (s.customHeaders.isEmpty()) {
                        add(
                            MiuixItem.Arrow(
                                id = "cc_header_empty",
                                title = activity.getString(R.string.clipcascade_headers_empty),
                                enabled = false,
                                showArrow = false,
                                onClick = {},
                            )
                        )
                    } else {
                        s.customHeaders.forEach { header ->
                            add(
                                MiuixItem.Arrow(
                                    id = "cc_header_${header.id}",
                                    title = header.key,
                                    summary = "••••••",
                                    endActions = listOf(
                                        MiuixActionButton(
                                            icon = MiuixIconKind.Delete,
                                            contentDescription = deleteStr,
                                            onClick = {
                                                ClipCascadeManager.updateSettings(reconnectIfChanged = true) { cur ->
                                                    cur.copy(customHeaders = cur.customHeaders.filterNot { it.id == header.id })
                                                }
                                                rebuild()
                                            },
                                        )
                                    ),
                                    onClick = { showHeaderDialog(existing = header, onSaved = ::rebuild) },
                                )
                            )
                        }
                    }
                },
            )

            val e2eeSection = MiuixSection(
                title = activity.getString(R.string.clipcascade_e2ee_section),
                items = listOf(
                    MiuixItem.Switch(
                        id = "cc_e2ee_enable",
                        title = activity.getString(R.string.clipcascade_e2ee_enable),
                        checked = s.e2eeEnabled,
                        onCheckedChange = { checked ->
                            ClipCascadeManager.updateSettings { it.copy(e2eeEnabled = checked) }
                            rebuild()
                        },
                    ),
                    MiuixItem.Arrow(
                        id = "cc_e2ee_salt",
                        title = activity.getString(R.string.clipcascade_e2ee_salt),
                        summary = s.e2eeSalt.ifEmpty { activity.getString(R.string.clipcascade_e2ee_salt_empty) },
                        enabled = s.e2eeEnabled,
                        onClick = {
                            controller.dialogState = MiuixDialogState.TextInput(
                                title = activity.getString(R.string.clipcascade_e2ee_salt),
                                initialValue = s.e2eeSalt,
                                cancelText = cancelStr,
                                okText = okStr,
                                onDismiss = { controller.dialogState = null },
                                onConfirm = { raw ->
                                    controller.dialogState = null
                                    ClipCascadeManager.updateSettings { it.copy(e2eeSalt = raw) }
                                    rebuild()
                                },
                            )
                        },
                    ),
                    MiuixItem.Arrow(
                        id = "cc_e2ee_iterations",
                        title = activity.getString(R.string.clipcascade_e2ee_iterations),
                        summary = s.e2eeIterations.toString(),
                        enabled = s.e2eeEnabled,
                        onClick = {
                            controller.dialogState = MiuixDialogState.TextInput(
                                title = activity.getString(R.string.clipcascade_e2ee_iterations),
                                initialValue = s.e2eeIterations.toString(),
                                isNumber = true,
                                cancelText = cancelStr,
                                okText = okStr,
                                validator = { raw ->
                                    if (parseE2eeIterations(raw) == null) {
                                        activity.getString(R.string.clipcascade_e2ee_iterations_invalid)
                                    } else null
                                },
                                onDismiss = { controller.dialogState = null },
                                onConfirm = { raw ->
                                    val parsed = parseE2eeIterations(raw) ?: return@TextInput
                                    controller.dialogState = null
                                    ClipCascadeManager.updateSettings { it.copy(e2eeIterations = parsed) }
                                    rebuild()
                                },
                            )
                        },
                    ),
                ),
            )

            val backoffLabels = listOf(
                activity.getString(R.string.clipcascade_backoff_exponential),
                activity.getString(R.string.clipcascade_backoff_fixed),
            )
            val tuningSection = MiuixSection(
                title = activity.getString(R.string.clipcascade_tuning_section),
                items = listOf(
                    intNumberItem(
                        id = "cc_text_max_size",
                        titleRes = R.string.clipcascade_text_max_size,
                        current = s.textMaxSizeKiB,
                        min = 0,
                        max = 65_536,
                        invalidMsg = invalidNum,
                        onSave = { v -> ClipCascadeManager.updateSettings { it.copy(textMaxSizeKiB = v) }; rebuild() },
                    ),
                    intNumberItem(
                        id = "cc_heartbeat",
                        titleRes = R.string.clipcascade_heartbeat_sec,
                        current = s.heartbeatSec,
                        min = 5,
                        max = 300,
                        invalidMsg = invalidNum,
                        onSave = { v ->
                            ClipCascadeManager.updateSettings(reconnectIfChanged = true) { it.copy(heartbeatSec = v) }
                            rebuild()
                        },
                    ),
                    MiuixItem.Dropdown(
                        id = "cc_backoff_mode",
                        title = activity.getString(R.string.clipcascade_backoff_mode),
                        items = backoffLabels,
                        selectedIndex = if (s.backoffMode == ClipCascadeBackoffMode.EXPONENTIAL) 0 else 1,
                        onSelectedIndexChange = { idx ->
                            val mode = if (idx == 0) ClipCascadeBackoffMode.EXPONENTIAL else ClipCascadeBackoffMode.FIXED
                            ClipCascadeManager.updateSettings { it.copy(backoffMode = mode) }
                            rebuild()
                        },
                    ),
                    intNumberItem(
                        id = "cc_initial_retry",
                        titleRes = R.string.clipcascade_initial_retry_sec,
                        current = s.initialRetrySec,
                        min = 1,
                        max = 300,
                        invalidMsg = invalidNum,
                        onSave = { v -> ClipCascadeManager.updateSettings { it.copy(initialRetrySec = v) }; rebuild() },
                    ),
                    intNumberItem(
                        id = "cc_max_retry",
                        titleRes = R.string.clipcascade_max_retry_sec,
                        current = s.maxRetrySec,
                        min = 5,
                        max = 3600,
                        invalidMsg = invalidNum,
                        onSave = { v -> ClipCascadeManager.updateSettings { it.copy(maxRetrySec = v) }; rebuild() },
                    ),
                    intNumberItem(
                        id = "cc_max_retries",
                        titleRes = R.string.clipcascade_max_retries,
                        current = s.maxRetries,
                        min = 0,
                        max = 1000,
                        invalidMsg = invalidNum,
                        onSave = { v -> ClipCascadeManager.updateSettings { it.copy(maxRetries = v) }; rebuild() },
                    ),
                    intNumberItem(
                        id = "cc_connect_timeout",
                        titleRes = R.string.clipcascade_connect_timeout_sec,
                        current = s.connectTimeoutSec,
                        min = 3,
                        max = minOf(MAX_CONNECT_TIMEOUT_SEC, 300),
                        invalidMsg = invalidNum,
                        onSave = { v ->
                            ClipCascadeManager.updateSettings(reconnectIfChanged = true) { it.copy(connectTimeoutSec = v) }
                            rebuild()
                        },
                    ),
                    intNumberItem(
                        id = "cc_periodic_check",
                        titleRes = R.string.clipcascade_periodic_check_min,
                        current = s.periodicCheckMin,
                        min = 0,
                        max = 1440,
                        invalidMsg = invalidNum,
                        onSave = { v -> ClipCascadeManager.updateSettings { it.copy(periodicCheckMin = v) }; rebuild() },
                    ),
                ),
            )

            controller.pageState = MiuixPageState.StandardList(
                title = title,
                sections = listOf(serverSection, headersSection, e2eeSection, tuningSection),
            )
        }

        rebuild()
        return null
    }

    fun renderQuietHoursPage(): Job? {
        val title = activity.getString(R.string.clipcascade_quiet_hours_title)

        fun rebuild() {
            val s = ClipCascadeManager.currentSettings()
            val pausedQuiet = ClipCascadeManager.isInitialized() && ClipCascadeManager.pausedByQuietHours.value
            val startStr = QuietHoursSchedule.formatMinutes(s.quietStartMinute)
            val endStr = QuietHoursSchedule.formatMinutes(s.quietEndMinute)

            val items = buildList {
                add(
                    MiuixItem.Switch(
                        id = "cc_quiet_enable",
                        title = activity.getString(R.string.clipcascade_quiet_hours_enable),
                        summary = activity.getString(R.string.clipcascade_quiet_hours_window_summary, startStr, endStr),
                        checked = s.quietHoursEnabled,
                        onCheckedChange = { checked ->
                            ClipCascadeManager.updateSettings { it.copy(quietHoursEnabled = checked) }
                            rebuild()
                        },
                    )
                )
                add(
                    MiuixItem.Arrow(
                        id = "cc_quiet_start",
                        title = activity.getString(R.string.clipcascade_quiet_hours_start),
                        summary = startStr,
                        enabled = s.quietHoursEnabled,
                        onClick = {
                            showTimePickerDialog(
                                title = activity.getString(R.string.clipcascade_quiet_hours_start),
                                initialMinuteOfDay = s.quietStartMinute,
                            ) { minOfDay ->
                                ClipCascadeManager.updateSettings { it.copy(quietStartMinute = minOfDay) }
                                rebuild()
                            }
                        },
                    )
                )
                add(
                    MiuixItem.Arrow(
                        id = "cc_quiet_end",
                        title = activity.getString(R.string.clipcascade_quiet_hours_end),
                        summary = endStr,
                        enabled = s.quietHoursEnabled,
                        onClick = {
                            showTimePickerDialog(
                                title = activity.getString(R.string.clipcascade_quiet_hours_end),
                                initialMinuteOfDay = s.quietEndMinute,
                            ) { minOfDay ->
                                ClipCascadeManager.updateSettings { it.copy(quietEndMinute = minOfDay) }
                                rebuild()
                            }
                        },
                    )
                )
                if (pausedQuiet) {
                    add(
                        MiuixItem.Arrow(
                            id = "cc_quiet_resume_now",
                            title = activity.getString(R.string.clipcascade_quiet_hours_resume_now),
                            summary = activity.getString(R.string.clipcascade_quiet_hours_resume_summary),
                            showArrow = false,
                            onClick = {
                                ClipCascadeManager.resumeFromQuietHoursOverride()
                                rebuild()
                            },
                        )
                    )
                }
            }

            controller.pageState = MiuixPageState.StandardList(
                title = title,
                sections = listOf(MiuixSection(items = items)),
            )
        }

        rebuild()
        return if (ClipCascadeManager.isInitialized()) {
            scope.launch {
                ClipCascadeManager.pausedByQuietHours.collect { rebuild() }
            }
        } else {
            null
        }
    }

    fun renderPrivacyOutboxPage(): Job? {
        val title = activity.getString(R.string.clipcascade_privacy_outbox_title)

        fun rebuild() {
            val s = ClipCascadeManager.currentSettings()
            val pending = if (ClipCascadeManager.isInitialized()) ClipCascadeManager.pendingOutboxCount.value else 0

            val outboxSection = MiuixSection(
                title = activity.getString(R.string.clipcascade_outbox_section),
                items = listOf(
                    MiuixItem.Arrow(
                        id = "cc_outbox_count",
                        title = activity.getString(R.string.clipcascade_outbox_count, pending),
                        enabled = false,
                        showArrow = false,
                        onClick = {},
                    ),
                    MiuixItem.Arrow(
                        id = "cc_outbox_flush",
                        title = activity.getString(R.string.clipcascade_outbox_flush),
                        enabled = pending > 0,
                        showArrow = false,
                        onClick = {
                            ClipCascadeManager.flushOutboxNow()
                        },
                    ),
                    MiuixItem.Arrow(
                        id = "cc_outbox_clear",
                        title = activity.getString(R.string.clipcascade_outbox_clear),
                        enabled = pending > 0,
                        showArrow = false,
                        onClick = {
                            ClipCascadeManager.clearOutbox()
                        },
                    ),
                ),
            )

            val regexSection = MiuixSection(
                title = activity.getString(R.string.clipcascade_regex_section),
                items = buildList {
                    add(
                        MiuixItem.Arrow(
                            id = "cc_regex_test",
                            title = activity.getString(R.string.clipcascade_regex_test),
                            summary = activity.getString(R.string.clipcascade_regex_test_summary),
                            onClick = {
                                val rules = ClipCascadeManager.currentSettings().regexRules
                                controller.dialogState = MiuixDialogState.LiveEvalInput(
                                    title = activity.getString(R.string.clipcascade_regex_test),
                                    hint = activity.getString(R.string.clipcascade_regex_test_hint),
                                    closeText = activity.getString(R.string.close),
                                    evaluator = { sample ->
                                        if (sample.isEmpty()) {
                                            activity.getString(R.string.clipcascade_regex_test_empty)
                                        } else {
                                            val matched = ClipCascadeFilter.matchingRegexRuleNames(sample, rules)
                                            if (matched.isEmpty()) {
                                                activity.getString(R.string.clipcascade_regex_test_no_match)
                                            } else {
                                                activity.getString(
                                                    R.string.clipcascade_regex_test_matched,
                                                    matched.joinToString(", ")
                                                )
                                            }
                                        }
                                    },
                                    onDismiss = { controller.dialogState = null },
                                )
                            },
                        )
                    )
                    s.regexRules.forEach { rule ->
                        add(
                            MiuixItem.Checkbox(
                                id = "cc_regex_${rule.id}",
                                title = rule.name,
                                summary = rule.pattern,
                                checked = rule.enabled,
                                endActions = listOf(
                                    MiuixActionButton(
                                        icon = MiuixIconKind.Edit,
                                        contentDescription = activity.getString(R.string.edit),
                                        onClick = { showRegexRuleDialog(existing = rule, onSaved = ::rebuild) },
                                    ),
                                    MiuixActionButton(
                                        icon = MiuixIconKind.Delete,
                                        contentDescription = deleteStr,
                                        onClick = {
                                            ClipCascadeManager.updateSettings { cur ->
                                                cur.copy(regexRules = cur.regexRules.filterNot { it.id == rule.id })
                                            }
                                            rebuild()
                                        },
                                    ),
                                ),
                                onCheckedChange = { checked ->
                                    ClipCascadeManager.updateSettings { cur ->
                                        cur.copy(
                                            regexRules = cur.regexRules.map {
                                                if (it.id == rule.id) it.copy(enabled = checked) else it
                                            }
                                        )
                                    }
                                    rebuild()
                                },
                            )
                        )
                    }
                },
            )

            controller.pageState = MiuixPageState.StandardList(
                title = title,
                sections = listOf(outboxSection, regexSection),
                fabAction = { showRegexRuleDialog(existing = null, onSaved = ::rebuild) },
            )
        }

        rebuild()
        return if (ClipCascadeManager.isInitialized()) {
            scope.launch {
                ClipCascadeManager.pendingOutboxCount.collect { rebuild() }
            }
        } else {
            null
        }
    }

    fun renderDiagnosticsPage(): Job? {
        val title = activity.getString(R.string.clipcascade_diagnostics_title)
        var logsExpanded = true
        var selectedFilterIdx = 0
        val categories: List<ClipCascadeLogCategory?> = listOf(
            null,
            ClipCascadeLogCategory.WS,
            ClipCascadeLogCategory.SYNC,
            ClipCascadeLogCategory.FILTER,
            ClipCascadeLogCategory.WARN,
        )
        val filterLabels = listOf(
            activity.getString(R.string.clipcascade_logs_filter_all),
            "WS",
            "SYNC",
            "FILTER",
            "WARN",
        )

        fun rebuild() {
            val initialized = ClipCascadeManager.isInitialized()
            val state = if (initialized) ClipCascadeManager.connectionState.value else ClipCascadeConnectionState.UNCONFIGURED
            val rtt = if (initialized) ClipCascadeManager.rttMs.value else null
            val pending = if (initialized) ClipCascadeManager.pendingOutboxCount.value else 0
            val pausedQuiet = if (initialized) ClipCascadeManager.pausedByQuietHours.value else false
            val ksUnavailable = if (initialized) ClipCascadeManager.keystoreUnavailable.value else false
            val lastErr = if (initialized) ClipCascadeManager.lastError.value else null

            val filterCat = categories.getOrNull(selectedFilterIdx)
            val allLogs = ClipCascadeDiagnosticLogger.logs.value
            val filtered = if (filterCat == null) allLogs else allLogs.filter { it.category == filterCat }

            val statusItems = buildList {
                add(
                    MiuixItem.Arrow(
                        id = "cc_diag_state",
                        title = activity.getString(R.string.clipcascade_status_title),
                        summary = statusSummary(state, rtt, pending, pausedQuiet, ksUnavailable) +
                            if (!lastErr.isNullOrBlank()) "\n$lastErr" else "",
                        showArrow = false,
                        onClick = {},
                    )
                )
                add(
                    MiuixItem.Arrow(
                        id = "cc_diag_reconnect",
                        title = activity.getString(R.string.clipcascade_reconnect_now),
                        enabled = ClipCascadeManager.isActive() && ClipCascadeManager.currentSettings().isConfigured(),
                        showArrow = false,
                        onClick = { ClipCascadeManager.reconnectNow() },
                    )
                )
            }

            controller.pageState = MiuixPageState.DiagnosticLogPage(
                title = title,
                statusSections = listOf(MiuixSection(items = statusItems)),
                logsSectionTitle = activity.getString(R.string.clipcascade_logs_section),
                logsExpanded = logsExpanded,
                toggleLogsLabel = activity.getString(
                    if (logsExpanded) R.string.clipcascade_logs_collapse else R.string.clipcascade_logs_expand
                ),
                filterLabels = filterLabels,
                selectedFilterIndex = selectedFilterIdx,
                entries = filtered.map {
                    MiuixDiagnosticLogEntry(
                        id = it.id,
                        timeLabel = it.timeLabel,
                        category = it.category.name,
                        message = it.message,
                    )
                },
                emptyLogsText = activity.getString(R.string.clipcascade_logs_empty),
                topActions = listOf(
                    MiuixActionButton(
                        icon = MiuixIconKind.Refresh,
                        contentDescription = activity.getString(R.string.clipcascade_reconnect_now),
                        enabled = ClipCascadeManager.isActive() && ClipCascadeManager.currentSettings().isConfigured(),
                        onClick = { ClipCascadeManager.reconnectNow() },
                    ),
                ),
                overflowMenu = listOf(
                    MiuixMenuItem(activity.getString(R.string.clipcascade_logs_copy)) {
                        val text = ClipCascadeDiagnosticLogger.formatLogs(filterCat)
                        if (text.isNotBlank()) {
                            activity.clipboardManager.setPrimaryClip(
                                ClipData.newPlainText("ClipCascadeLogs", text)
                            )
                            activity.toast(R.string.clipcascade_logs_copied)
                        }
                    },
                    MiuixMenuItem(activity.getString(R.string.clipcascade_logs_clear)) {
                        ClipCascadeDiagnosticLogger.clear()
                    },
                ),
                onToggleLogsExpanded = {
                    logsExpanded = !logsExpanded
                    rebuild()
                },
                onSelectFilter = { idx ->
                    selectedFilterIdx = idx
                    rebuild()
                },
            )
        }

        rebuild()
        return scope.launch {
            if (ClipCascadeManager.isInitialized()) {
                combine(
                    ClipCascadeManager.connectionState,
                    ClipCascadeManager.rttMs,
                    ClipCascadeManager.pendingOutboxCount,
                    ClipCascadeManager.pausedByQuietHours,
                    ClipCascadeDiagnosticLogger.logs,
                ) { _, _, _, _, _ -> Unit }.collect {
                    rebuild()
                }
            } else {
                ClipCascadeDiagnosticLogger.logs.collect { rebuild() }
            }
        }
    }

    fun handleImportedCaUri(uri: Uri, onImported: () -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val cr = activity.contentResolver
                    val displayName = cr.queryFileName(uri) ?: "custom-ca.pem"
                    val bytes = cr.openInputStream(uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_CA_CERT_BYTES) {
                                error("Certificate file exceeds ${MAX_CA_CERT_BYTES / 1024} KiB")
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: error("Cannot read file")

                    val cf = CertificateFactory.getInstance("X.509")
                    val certs = cf.generateCertificates(ByteArrayInputStream(bytes))
                        .filterIsInstance<X509Certificate>()
                    if (certs.isEmpty()) error("No valid X.509 certificate found")
                    val pem = certs.joinToString("\n") { ClipCrypto.encodePemCertificate(it.encoded) }
                    displayName to pem
                }
            }
            result.fold(
                onSuccess = { (name, pem) ->
                    ClipCascadeManager.updateSettings(reconnectIfChanged = true) {
                        it.copy(customCaPem = pem, customCaName = name)
                    }
                    activity.toast(activity.getString(R.string.clipcascade_ca_import_success, name))
                    onImported()
                },
                onFailure = { err ->
                    showInfoDialog(
                        activity.getString(R.string.clipcascade_ca_import),
                        activity.getString(
                            R.string.clipcascade_ca_import_failed,
                            err.localizedMessage ?: err.javaClass.simpleName
                        )
                    )
                },
            )
        }
    }

    private fun intNumberItem(
        id: String,
        titleRes: Int,
        current: Int,
        min: Int,
        max: Int,
        invalidMsg: String,
        onSave: (Int) -> Unit,
    ): MiuixItem.Arrow {
        val title = activity.getString(titleRes)
        return MiuixItem.Arrow(
            id = id,
            title = title,
            summary = current.toString(),
            onClick = {
                controller.dialogState = MiuixDialogState.TextInput(
                    title = title,
                    initialValue = current.toString(),
                    isNumber = true,
                    cancelText = cancelStr,
                    okText = okStr,
                    validator = { raw ->
                        val v = raw.trim().toIntOrNull()
                        if (v == null || v !in min..max) invalidMsg else null
                    },
                    onDismiss = { controller.dialogState = null },
                    onConfirm = { raw ->
                        val v = raw.trim().toIntOrNull() ?: return@TextInput
                        controller.dialogState = null
                        onSave(v)
                    },
                )
            },
        )
    }

    private fun showHeaderDialog(existing: ClipCascadeCustomHeader?, onSaved: () -> Unit) {
        controller.dialogState = MiuixDialogState.MultiFieldInput(
            title = activity.getString(R.string.clipcascade_headers_add),
            fields = listOf(
                FieldSpec(activity.getString(R.string.clipcascade_headers_key_hint), existing?.key.orEmpty(), singleLine = true),
                FieldSpec(activity.getString(R.string.clipcascade_headers_value_hint), existing?.value.orEmpty(), singleLine = true),
            ),
            cancelText = cancelStr,
            okText = okStr,
            deleteButtonText = existing?.let { deleteStr },
            onDeleteButton = existing?.let { target ->
                {
                    controller.dialogState = null
                    ClipCascadeManager.updateSettings(reconnectIfChanged = true) { cur ->
                        cur.copy(customHeaders = cur.customHeaders.filterNot { it.id == target.id })
                    }
                    onSaved()
                }
            },
            validator = { vals ->
                val k = vals.getOrElse(0) { "" }.trim()
                val v = vals.getOrElse(1) { "" }.trim()
                if (!validHeader(k, v)) activity.getString(R.string.clipcascade_headers_invalid) else null
            },
            onDismiss = { controller.dialogState = null },
            onConfirm = { vals ->
                val k = vals[0].trim()
                val v = vals[1].trim()
                controller.dialogState = null
                ClipCascadeManager.updateSettings(reconnectIfChanged = true) { cur ->
                    val updated = if (existing == null) {
                        cur.customHeaders + ClipCascadeCustomHeader(UUID.randomUUID().toString(), k, v)
                    } else {
                        cur.customHeaders.map {
                            if (it.id == existing.id) it.copy(key = k, value = v) else it
                        }
                    }
                    cur.copy(customHeaders = updated)
                }
                onSaved()
            },
        )
    }

    private fun showRegexRuleDialog(existing: ClipCascadeRegexRule?, onSaved: () -> Unit) {
        controller.dialogState = MiuixDialogState.MultiFieldInput(
            title = activity.getString(
                if (existing == null) R.string.clipcascade_regex_add else R.string.clipcascade_regex_edit
            ),
            fields = listOf(
                FieldSpec(activity.getString(R.string.clipcascade_regex_name_hint), existing?.name.orEmpty(), singleLine = true),
                FieldSpec(activity.getString(R.string.clipcascade_regex_pattern_hint), existing?.pattern.orEmpty(), singleLine = false),
            ),
            cancelText = cancelStr,
            okText = okStr,
            deleteButtonText = existing?.let { deleteStr },
            onDeleteButton = existing?.let { target ->
                {
                    controller.dialogState = null
                    ClipCascadeManager.updateSettings { cur ->
                        cur.copy(regexRules = cur.regexRules.filterNot { it.id == target.id })
                    }
                    onSaved()
                }
            },
            validator = { vals ->
                val name = vals.getOrElse(0) { "" }.trim()
                val pattern = vals.getOrElse(1) { "" }.trim()
                val regexValid = pattern.isNotEmpty() && runCatching { Regex(pattern) }.isSuccess
                if (name.isEmpty() || !regexValid) {
                    activity.getString(R.string.clipcascade_regex_invalid)
                } else null
            },
            onDismiss = { controller.dialogState = null },
            onConfirm = { vals ->
                val name = vals[0].trim()
                val pattern = vals[1].trim()
                controller.dialogState = null
                ClipCascadeManager.updateSettings { cur ->
                    val updated = if (existing == null) {
                        cur.regexRules + ClipCascadeRegexRule(UUID.randomUUID().toString(), name, pattern, true)
                    } else {
                        cur.regexRules.map {
                            if (it.id == existing.id) it.copy(name = name, pattern = pattern) else it
                        }
                    }
                    cur.copy(regexRules = updated)
                }
                onSaved()
            },
        )
    }

    private fun showTimePickerDialog(
        title: String,
        initialMinuteOfDay: Int,
        onConfirm: (Int) -> Unit,
    ) {
        val norm = QuietHoursSchedule.normalizeMinute(initialMinuteOfDay)
        controller.dialogState = MiuixDialogState.TimePickerInput(
            title = title,
            initialHour = norm / 60,
            initialMinute = norm % 60,
            hourLabel = activity.getString(R.string.clipcascade_quiet_hours_hour_label),
            minuteLabel = activity.getString(R.string.clipcascade_quiet_hours_minute_label),
            invalidRangeError = activity.getString(R.string.clipcascade_quiet_hours_time_invalid),
            cancelText = cancelStr,
            okText = okStr,
            onDismiss = { controller.dialogState = null },
            onConfirm = { hour, minute ->
                controller.dialogState = null
                onConfirm(hour * 60 + minute)
            },
        )
    }

    private fun showInfoDialog(title: String, message: String) {
        controller.dialogState = MiuixDialogState.Confirm(
            title = title,
            summary = message,
            confirmText = okStr,
            onDismiss = { controller.dialogState = null },
            onConfirm = { controller.dialogState = null },
        )
    }
}
