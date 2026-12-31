/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.ActionId
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.ActionSpec
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.Snapshot
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.StatusTone
import splitties.dimensions.dp
import kotlin.math.max

/**
 * Refined, theme-aware floating popover for ClipCascade sync status and state-adaptive actions.
 * Avoids the heavy default Material PopupMenu drop shadow in favor of a crisp hairline border
 * and subtle elevation that matches the IME clipboard surface.
 */
class ClipCascadeSyncPopup(
    private val context: Context,
    private val theme: Theme,
    private val scope: CoroutineScope,
    private val onAction: (ActionId) -> Unit,
    private val onDismissed: () -> Unit = {}
) {
    private val cardWidthPx = context.dp(224)
    private val outerPadPx = context.dp(6)
    private val surfaceColor = theme.clipboardEntryColor
    private val primaryTextColor = theme.keyTextColor

    private val statusDot = View(context)
    private val statusTitleView = TextView(context).apply {
        textSize = 13.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(primaryTextColor)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val statusBadgeView = TextView(context).apply {
        textSize = 10.5f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        visibility = View.GONE
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
    }
    private val subtitleView = TextView(context).apply {
        textSize = 11.5f
        setTextColor(ColorUtils.setAlphaComponent(primaryTextColor, 152))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val actionsContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(6), context.dp(5), context.dp(6), context.dp(6))
    }

    private val cardView = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(14).toFloat()
            setColor(surfaceColor)
            setStroke(
                max(1, context.dp(0.8f).toInt()),
                ColorUtils.setAlphaComponent(primaryTextColor, if (theme.isDark) 36 else 22)
            )
        }
        elevation = context.dp(1.5f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val softShadow = ColorUtils.setAlphaComponent(Color.BLACK, if (theme.isDark) 44 else 22)
            outlineAmbientShadowColor = softShadow
            outlineSpotShadowColor = softShadow
        }
        clipToOutline = true

        // Status header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(12), context.dp(10))

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val dotSize = context.dp(8)
                addView(statusDot, LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    marginEnd = context.dp(8)
                })
                addView(statusTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(statusBadgeView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = context.dp(6)
                })
            }
            addView(topRow, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(subtitleView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = context.dp(3)
                marginStart = context.dp(16)
            })
        }
        addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // Hairline divider
        val divider = View(context).apply {
            setBackgroundColor(ColorUtils.setAlphaComponent(primaryTextColor, if (theme.isDark) 28 else 16))
        }
        addView(divider, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            max(1, context.dp(0.6f).toInt())
        ).apply {
            marginStart = context.dp(12)
            marginEnd = context.dp(12)
        })

        // Dynamic actions
        addView(actionsContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private val rootView = FrameLayout(context).apply {
        setPadding(outerPadPx, outerPadPx / 2, outerPadPx, outerPadPx)
        clipChildren = false
        clipToPadding = false
        addView(cardView, FrameLayout.LayoutParams(cardWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private var collectJob: Job? = null

    private val popupWindow = PopupWindow(
        rootView,
        cardWidthPx + outerPadPx * 2,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        false
    ).apply {
        isOutsideTouchable = true
        isClippingEnabled = true
        elevation = 0f
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setOnDismissListener {
            collectJob?.cancel()
            collectJob = null
            onDismissed()
        }
    }

    val isShowing: Boolean
        get() = popupWindow.isShowing

    fun show(anchor: View) {
        if (!ClipCascadeManager.isInitialized()) return
        render(currentSnapshot())

        val totalWidth = cardWidthPx + outerPadPx * 2
        val anchorLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        val windowWidth = anchor.rootView?.width?.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels
        // Align right edge cleanly near the right side of the anchor/toolbar without hugging screen edge
        val desiredRight = (anchorLoc[0] + anchor.width + context.dp(44))
            .coerceAtMost(windowWidth - context.dp(6))
        val desiredLeft = (desiredRight - totalWidth).coerceAtLeast(context.dp(6))
        val xOff = desiredLeft - anchorLoc[0]
        val yOff = context.dp(2)

        popupWindow.showAsDropDown(anchor, xOff, yOff)

        collectJob?.cancel()
        collectJob = scope.launch {
            combine(
                ClipCascadeManager.connectionState,
                ClipCascadeManager.pausedByQuietHours,
                ClipCascadeManager.rttMs,
                ClipCascadeManager.lastError,
                ClipCascadeManager.pendingOutboxCount,
                ClipCascadeManager.settings
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                ClipCascadeSyncMenuModel.build(
                    state = values[0] as org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeConnectionState,
                    pausedByQuietHours = values[1] as Boolean,
                    rttMs = values[2] as Long?,
                    lastError = values[3] as String?,
                    pendingOutboxCount = values[4] as Int,
                    settings = values[5] as org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeSettings
                )
            }.collect { snapshot ->
                if (popupWindow.isShowing) {
                    render(snapshot)
                }
            }
        }
    }

    fun dismiss() {
        if (popupWindow.isShowing) {
            popupWindow.dismiss()
        } else {
            collectJob?.cancel()
            collectJob = null
        }
    }

    private fun currentSnapshot(): Snapshot = ClipCascadeSyncMenuModel.build(
        state = ClipCascadeManager.connectionState.value,
        pausedByQuietHours = ClipCascadeManager.pausedByQuietHours.value,
        rttMs = ClipCascadeManager.rttMs.value,
        lastError = ClipCascadeManager.lastError.value,
        pendingOutboxCount = ClipCascadeManager.pendingOutboxCount.value,
        settings = ClipCascadeManager.settings.value
    )

    private fun render(snapshot: Snapshot) {
        val toneColor = toneColor(snapshot.tone, theme.isDark)
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(toneColor)
        }
        statusTitleView.text = context.getString(
            when (snapshot.tone) {
                StatusTone.CONNECTED -> R.string.clipcascade_popup_status_connected
                StatusTone.CONNECTING -> R.string.clipcascade_popup_status_connecting
                StatusTone.QUIET_PAUSED -> R.string.clipcascade_popup_status_quiet_paused
                StatusTone.PAUSED -> R.string.clipcascade_popup_status_paused
                StatusTone.ERROR -> R.string.clipcascade_popup_status_auth_error
                StatusTone.UNCONFIGURED -> R.string.clipcascade_popup_status_unconfigured
            }
        )

        val badgeText = when {
            snapshot.rttMs != null -> "${snapshot.rttMs} ms"
            snapshot.pendingOutboxCount > 0 ->
                context.getString(R.string.clipcascade_popup_outbox_badge, snapshot.pendingOutboxCount)
            else -> null
        }
        statusBadgeView.isVisible = badgeText != null
        if (badgeText != null) {
            statusBadgeView.text = badgeText
            statusBadgeView.setTextColor(toneColor)
            statusBadgeView.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(999).toFloat()
                setColor(ColorUtils.setAlphaComponent(toneColor, if (theme.isDark) 42 else 28))
            }
        }

        val subtitle = buildSubtitle(snapshot)
        subtitleView.text = subtitle
        subtitleView.isVisible = subtitle.isNotEmpty()

        actionsContainer.removeAllViews()
        snapshot.actions.forEach { spec ->
            actionsContainer.addView(buildActionRow(spec, snapshot.tone))
        }
    }

    private fun buildSubtitle(snapshot: Snapshot): String = when (snapshot.tone) {
        StatusTone.CONNECTED -> {
            val parts = buildList {
                if (snapshot.hostLabel.isNotEmpty()) add(snapshot.hostLabel)
                if (snapshot.e2eeEnabled) add(context.getString(R.string.clipcascade_popup_e2ee_tag))
                if (snapshot.rttMs != null && snapshot.pendingOutboxCount > 0) {
                    add(context.getString(R.string.clipcascade_popup_outbox_badge, snapshot.pendingOutboxCount))
                }
            }
            parts.joinToString(" · ")
        }
        StatusTone.CONNECTING -> {
            snapshot.errorDetail
                ?: snapshot.hostLabel.ifEmpty { context.getString(R.string.clipcascade_popup_subtitle_connecting) }
        }
        StatusTone.QUIET_PAUSED -> {
            val end = snapshot.quietEndLabel
            if (end != null) context.getString(R.string.clipcascade_popup_subtitle_quiet, end)
            else snapshot.hostLabel
        }
        StatusTone.PAUSED -> {
            if (snapshot.hostLabel.isNotEmpty()) {
                context.getString(R.string.clipcascade_popup_subtitle_paused_host, snapshot.hostLabel)
            } else {
                context.getString(R.string.clipcascade_popup_subtitle_paused)
            }
        }
        StatusTone.ERROR -> {
            snapshot.errorDetail ?: context.getString(R.string.clipcascade_popup_subtitle_auth_error)
        }
        StatusTone.UNCONFIGURED -> {
            context.getString(R.string.clipcascade_popup_subtitle_unconfigured)
        }
    }

    private fun buildActionRow(spec: ActionSpec, tone: StatusTone): View {
        val (iconRes, labelRes) = actionPresentation(spec.id, tone)
        val accentColor = theme.genericActiveBackgroundColor
        val iconTint = if (spec.primary) {
            accentColor
        } else {
            ColorUtils.setAlphaComponent(primaryTextColor, 192)
        }
        val textColor = if (spec.primary) {
            primaryTextColor
        } else {
            ColorUtils.setAlphaComponent(primaryTextColor, 224)
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = context.dp(38)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = createRowRipple()

            val iconView = ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(iconTint)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val iconSize = context.dp(17)
            addView(iconView, LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginEnd = context.dp(10)
            })

            val labelView = TextView(context).apply {
                text = context.getString(labelRes)
                textSize = 13.5f
                typeface = if (spec.primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(textColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(labelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            setOnClickListener {
                dismiss()
                onAction(spec.id)
            }
        }
    }

    private fun createRowRipple(): RippleDrawable {
        val radius = context.dp(9).toFloat()
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(theme.keyPressHighlightColor),
            null,
            mask
        )
    }

    private fun actionPresentation(id: ActionId, tone: StatusTone): Pair<Int, Int> = when (id) {
        ActionId.PUSH_LATEST -> R.drawable.ic_baseline_arrow_upward_24 to R.string.clipcascade_menu_push_latest
        ActionId.QUEUE_AND_PUSH_LATEST -> R.drawable.ic_baseline_arrow_upward_24 to R.string.clipcascade_menu_queue_push_latest
        ActionId.RECONNECT_NOW -> R.drawable.ic_baseline_sync_24 to R.string.clipcascade_menu_reconnect_now
        ActionId.RETRY_CONNECT -> R.drawable.ic_baseline_sync_24 to R.string.clipcascade_menu_retry_connect
        ActionId.RETRY_LOGIN -> R.drawable.ic_baseline_sync_24 to R.string.clipcascade_menu_retry_login
        ActionId.PAUSE_SYNC -> R.drawable.ic_baseline_pause_24 to R.string.clipcascade_menu_pause
        ActionId.RESUME_SYNC -> R.drawable.ic_baseline_play_arrow_24 to R.string.clipcascade_menu_resume_connect
        ActionId.RESUME_QUIET_HOURS -> R.drawable.ic_baseline_play_arrow_24 to R.string.clipcascade_menu_resume_quiet_now
        ActionId.OPEN_SETTINGS -> R.drawable.ic_baseline_settings_24 to when (tone) {
            StatusTone.UNCONFIGURED -> R.string.clipcascade_menu_configure_server
            StatusTone.ERROR -> R.string.clipcascade_menu_check_settings
            else -> R.string.clipcascade_menu_open_settings
        }
    }

    companion object {
        @ColorInt
        fun toneColor(tone: StatusTone, isDark: Boolean): Int = when (tone) {
            StatusTone.CONNECTED -> if (isDark) 0xFF22C55E.toInt() else 0xFF16A34A.toInt()
            StatusTone.CONNECTING -> if (isDark) 0xFFF59E0B.toInt() else 0xFFD97706.toInt()
            StatusTone.QUIET_PAUSED -> if (isDark) 0xFF818CF8.toInt() else 0xFF6366F1.toInt()
            StatusTone.PAUSED -> if (isDark) 0xFF9CA3AF.toInt() else 0xFF8E95A2.toInt()
            StatusTone.ERROR -> if (isDark) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
            StatusTone.UNCONFIGURED -> if (isDark) 0xFF9CA3AF.toInt() else 0xFF8E95A2.toInt()
        }
    }
}
