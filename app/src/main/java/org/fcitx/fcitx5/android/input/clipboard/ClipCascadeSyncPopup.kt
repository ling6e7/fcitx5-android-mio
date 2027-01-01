/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.animation.ObjectAnimator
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
import android.view.animation.LinearInterpolator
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.sync.clipcascade.ClipCascadeManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.ConnectionPhase
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.NavDotTone
import org.fcitx.fcitx5.android.input.clipboard.ClipCascadeSyncMenuModel.Snapshot
import splitties.dimensions.dp
import kotlin.math.max

/**
 * Material 3 Compact Bento Tonal popover (Plan B) for ClipCascade clipboard sync:
 *  - Row 1: Tonal status pill (clean status label, no server URL clutter) + circular reconnect/settings button
 *  - Row 2: Auto-sync Quick Settings tonal tile with authentic Material 3 switch
 *  - Row 3: Full-width M3 Filled Tonal primary push button (or Configure Server when unconfigured)
 */
class ClipCascadeSyncPopup(
    private val context: Context,
    private val theme: Theme,
    private val scope: CoroutineScope,
    private val onToggleAutoSync: (Boolean) -> Unit,
    private val onManualPush: suspend () -> Boolean,
    private val onReconnect: () -> Unit,
    private val onOpenSettings: () -> Unit,
    private val onDismissed: () -> Unit = {}
) {
    private val isDark = theme.isDark
    private val cardWidthPx = context.dp(244)
    private val outerPadPx = context.dp(8)

    private val surfaceColor = theme.clipboardEntryColor
    private val onSurfaceColor = theme.keyTextColor
    private val primaryColor = theme.genericActiveBackgroundColor
    private val onPrimaryColor = theme.genericActiveForegroundColor

    private val primaryContainerBg = if (isDark) {
        ColorUtils.blendARGB(surfaceColor, primaryColor, 0.28f)
    } else {
        ColorUtils.blendARGB(Color.WHITE, primaryColor, 0.18f)
    }
    private val primaryTonalSoftBg = if (isDark) {
        ColorUtils.blendARGB(surfaceColor, primaryColor, 0.18f)
    } else {
        ColorUtils.blendARGB(Color.WHITE, primaryColor, 0.10f)
    }
    private val onPrimaryContainerColor = if (isDark) {
        ColorUtils.blendARGB(Color.WHITE, primaryColor, 0.22f)
    } else {
        ColorUtils.blendARGB(primaryColor, Color.BLACK, 0.34f)
    }
    private val tonalMutedBg = if (isDark) {
        ColorUtils.blendARGB(surfaceColor, Color.WHITE, 0.07f)
    } else {
        ColorUtils.blendARGB(surfaceColor, onSurfaceColor, 0.055f)
    }
    private val onSurfaceVariant = ColorUtils.setAlphaComponent(onSurfaceColor, if (isDark) 186 else 168)

    private val statusOnlineBg = if (isDark) 0xFF1A3828.toInt() else 0xFFE2F6EA.toInt()
    private val statusOnlineFg = if (isDark) 0xFF6EE7A8.toInt() else 0xFF137333.toInt()
    private val statusOnlineDot = if (isDark) 0xFF34D399.toInt() else 0xFF1E8E3E.toInt()

    private val statusOfflineBg = if (isDark) 0xFF422224.toInt() else 0xFFFCE8E6.toInt()
    private val statusOfflineFg = if (isDark) 0xFFFCA5A5.toInt() else 0xFFC5221F.toInt()
    private val statusOfflineDot = if (isDark) 0xFFF87171.toInt() else 0xFFD93025.toInt()

    // --- Row 1 views ---
    private val statusDot = View(context)
    private val statusLabel = TextView(context).apply {
        textSize = 13.5f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val statusPill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(36)
        setPadding(context.dp(12), 0, context.dp(14), 0)
        val dotSize = context.dp(8.5f).toInt()
        addView(statusDot, LinearLayout.LayoutParams(dotSize, dotSize).apply {
            marginEnd = context.dp(8)
        })
        addView(statusLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private val reconnectIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_baseline_sync_24)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val reconnectBtn = FrameLayout(context).apply {
        isClickable = true
        isFocusable = true
        val iconSize = context.dp(18)
        addView(reconnectIcon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
    }
    private var spinAnimator: ObjectAnimator? = null

    // --- Row 2 views (Auto-Sync Bento Tile + M3 Switch) ---
    private val tileIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_baseline_cloud_24)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val tileTitle = TextView(context).apply {
        text = context.getString(R.string.clipcascade_popup_auto_sync)
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
    }
    private val tileSub = TextView(context).apply {
        textSize = 11f
        maxLines = 1
    }
    private val m3Switch = M3SwitchView(context, primaryColor, isDark)
    private val autoSyncTile = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        setPadding(context.dp(14), context.dp(11), context.dp(12), context.dp(11))

        val iconSize = context.dp(20)
        addView(tileIcon, LinearLayout.LayoutParams(iconSize, iconSize).apply {
            marginEnd = context.dp(10)
        })

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(tileTitle, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(tileSub, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = context.dp(1)
            })
        }
        addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(m3Switch, LinearLayout.LayoutParams(context.dp(48), context.dp(28)))
    }

    // --- Row 3 views (Full-Width Tonal Push Button) ---
    private val pushIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_baseline_arrow_upward_24)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val pushLabel = TextView(context).apply {
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pushBtn = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        val iconSize = context.dp(18)
        addView(pushIcon, LinearLayout.LayoutParams(iconSize, iconSize).apply {
            marginEnd = context.dp(8)
        })
        addView(pushLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private val cardView = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(26).toFloat()
            setColor(surfaceColor)
            setStroke(
                max(1, context.dp(0.8f).toInt()),
                ColorUtils.setAlphaComponent(onSurfaceColor, if (isDark) 32 else 18)
            )
        }
        elevation = context.dp(3f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val softShadow = ColorUtils.setAlphaComponent(Color.BLACK, if (isDark) 52 else 26)
            outlineAmbientShadowColor = softShadow
            outlineSpotShadowColor = softShadow
        }
        clipToOutline = true

        // Row 1
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusPill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                context.dp(36)
            ))
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            val btnSize = context.dp(36)
            addView(reconnectBtn, LinearLayout.LayoutParams(btnSize, btnSize))
        }
        addView(topRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // Row 2
        addView(autoSyncTile, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = context.dp(10)
        })

        // Row 3
        addView(pushBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            context.dp(46)
        ).apply {
            topMargin = context.dp(10)
        })
    }

    private val rootView = FrameLayout(context).apply {
        setPadding(outerPadPx, outerPadPx / 2, outerPadPx, outerPadPx)
        clipChildren = false
        clipToPadding = false
        addView(cardView, FrameLayout.LayoutParams(cardWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private var collectJob: Job? = null
    private var pushFeedbackJob: Job? = null
    private var showingPushSuccess = false
    private var latestSnapshot: Snapshot? = null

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
            pushFeedbackJob?.cancel()
            pushFeedbackJob = null
            stopSpinning()
            onDismissed()
        }
    }

    init {
        statusPill.setOnClickListener {
            val phase = latestSnapshot?.phase
            if (phase == ConnectionPhase.AUTH_ERROR || phase == ConnectionPhase.UNCONFIGURED) {
                dismiss()
                onOpenSettings()
            }
        }

        reconnectBtn.setOnClickListener {
            val snap = latestSnapshot ?: return@setOnClickListener
            if (snap.isUnconfigured) {
                dismiss()
                onOpenSettings()
            } else if (!snap.isSpinningReconnect) {
                onReconnect()
            }
        }

        autoSyncTile.setOnClickListener {
            val snap = latestSnapshot ?: return@setOnClickListener
            if (snap.isUnconfigured) {
                dismiss()
                onOpenSettings()
                return@setOnClickListener
            }
            onToggleAutoSync(!snap.autoSyncEnabled)
        }

        pushBtn.setOnClickListener {
            val snap = latestSnapshot ?: return@setOnClickListener
            if (snap.isUnconfigured) {
                dismiss()
                onOpenSettings()
                return@setOnClickListener
            }
            if (!snap.canManualPush || showingPushSuccess) return@setOnClickListener
            pushFeedbackJob?.cancel()
            pushFeedbackJob = scope.launch {
                val sent = onManualPush()
                if (sent && popupWindow.isShowing) {
                    showingPushSuccess = true
                    latestSnapshot?.let { renderPushButton(it) }
                    delay(1100L)
                    showingPushSuccess = false
                    if (popupWindow.isShowing) {
                        latestSnapshot?.let { renderPushButton(it) }
                    }
                }
            }
        }
    }

    val isShowing: Boolean
        get() = popupWindow.isShowing

    fun show(anchor: View) {
        if (!ClipCascadeManager.isInitialized()) return
        showingPushSuccess = false
        render(currentSnapshot())

        val totalWidth = cardWidthPx + outerPadPx * 2
        val anchorLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        val windowWidth = anchor.rootView?.width?.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels
        val desiredRight = (anchorLoc[0] + anchor.width + context.dp(66))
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
                ClipCascadeManager.settings
            ) { state, quiet, settings ->
                ClipCascadeSyncMenuModel.build(
                    state = state,
                    pausedByQuietHours = quiet,
                    settings = settings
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
            pushFeedbackJob?.cancel()
            pushFeedbackJob = null
            stopSpinning()
        }
    }

    private fun currentSnapshot(): Snapshot = ClipCascadeSyncMenuModel.build(
        state = ClipCascadeManager.connectionState.value,
        pausedByQuietHours = ClipCascadeManager.pausedByQuietHours.value,
        settings = ClipCascadeManager.settings.value
    )

    private fun render(snapshot: Snapshot) {
        latestSnapshot = snapshot
        renderTopRow(snapshot)
        renderAutoSyncTile(snapshot)
        renderPushButton(snapshot)
    }

    private fun renderTopRow(snapshot: Snapshot) {
        val (pillBg, pillFg, dotColor, titleRes) = when (snapshot.phase) {
            ConnectionPhase.ONLINE -> Quad(
                statusOnlineBg,
                statusOnlineFg,
                statusOnlineDot,
                R.string.clipcascade_popup_status_connected
            )
            ConnectionPhase.CONNECTING -> Quad(
                primaryTonalSoftBg,
                primaryColor,
                primaryColor,
                R.string.clipcascade_popup_status_connecting
            )
            ConnectionPhase.QUIET_PAUSED -> Quad(
                tonalMutedBg,
                onSurfaceVariant,
                navDotColor(NavDotTone.PAUSED, isDark),
                R.string.clipcascade_popup_status_quiet_paused
            )
            ConnectionPhase.AUTH_ERROR -> Quad(
                statusOfflineBg,
                statusOfflineFg,
                statusOfflineDot,
                R.string.clipcascade_popup_status_auth_error
            )
            ConnectionPhase.UNCONFIGURED -> Quad(
                statusOfflineBg,
                statusOfflineFg,
                statusOfflineDot,
                R.string.clipcascade_popup_status_unconfigured
            )
            ConnectionPhase.OFFLINE -> Quad(
                statusOfflineBg,
                statusOfflineFg,
                statusOfflineDot,
                R.string.clipcascade_popup_status_disconnected
            )
        }

        statusPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(999).toFloat()
            setColor(pillBg)
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        statusLabel.text = context.getString(titleRes)
        statusLabel.setTextColor(pillFg)
        statusPill.isClickable = snapshot.phase == ConnectionPhase.AUTH_ERROR ||
            snapshot.phase == ConnectionPhase.UNCONFIGURED

        // Circular reconnect / settings icon button
        val isSettingsAction = snapshot.isUnconfigured
        reconnectIcon.setImageResource(
            if (isSettingsAction) R.drawable.ic_baseline_settings_24 else R.drawable.ic_baseline_sync_24
        )
        reconnectBtn.contentDescription = context.getString(
            if (isSettingsAction) R.string.clipcascade_menu_configure_server
            else R.string.clipcascade_menu_reconnect_now
        )
        val btnBgColor = if (snapshot.highlightReconnect) primaryColor else tonalMutedBg
        val btnIconTint = if (snapshot.highlightReconnect) onPrimaryColor else onSurfaceVariant
        reconnectBtn.background = createTonalRipple(btnBgColor, context.dp(999).toFloat())
        reconnectIcon.imageTintList = ColorStateList.valueOf(btnIconTint)

        if (snapshot.isSpinningReconnect) {
            startSpinning()
        } else {
            stopSpinning()
        }
    }

    private fun renderAutoSyncTile(snapshot: Snapshot) {
        val isOn = snapshot.autoSyncEnabled && !snapshot.isUnconfigured
        val tileBg = if (isOn) primaryTonalSoftBg else tonalMutedBg
        autoSyncTile.background = createTonalRipple(tileBg, context.dp(18).toFloat())
        autoSyncTile.alpha = if (snapshot.isUnconfigured) 0.55f else 1f

        tileIcon.imageTintList = ColorStateList.valueOf(
            if (isOn) onPrimaryContainerColor else onSurfaceVariant
        )
        tileTitle.setTextColor(if (isOn) onPrimaryContainerColor else onSurfaceColor)
        tileSub.text = context.getString(
            when {
                snapshot.isUnconfigured -> R.string.clipcascade_popup_auto_sync_unconfigured
                snapshot.phase == ConnectionPhase.QUIET_PAUSED -> R.string.clipcascade_popup_auto_sync_quiet
                isOn -> R.string.clipcascade_popup_auto_sync_on
                else -> R.string.clipcascade_popup_auto_sync_off
            }
        )
        tileSub.setTextColor(
            if (isOn) ColorUtils.setAlphaComponent(onPrimaryContainerColor, 200)
            else ColorUtils.setAlphaComponent(onSurfaceColor, 145)
        )
        m3Switch.setChecked(isOn)
    }

    private fun renderPushButton(snapshot: Snapshot) {
        when {
            snapshot.isUnconfigured -> {
                pushBtn.isEnabled = true
                pushBtn.background = createTonalRipple(primaryContainerBg, context.dp(18).toFloat())
                pushIcon.setImageResource(R.drawable.ic_baseline_settings_24)
                pushIcon.imageTintList = ColorStateList.valueOf(onPrimaryContainerColor)
                pushLabel.text = context.getString(R.string.clipcascade_menu_configure_server)
                pushLabel.setTextColor(onPrimaryContainerColor)
            }
            showingPushSuccess && snapshot.canManualPush -> {
                pushBtn.isEnabled = true
                pushBtn.background = createTonalRipple(statusOnlineBg, context.dp(18).toFloat())
                pushIcon.setImageResource(R.drawable.ic_baseline_check_24)
                pushIcon.imageTintList = ColorStateList.valueOf(statusOnlineFg)
                pushLabel.text = context.getString(R.string.clipcascade_popup_pushed_latest)
                pushLabel.setTextColor(statusOnlineFg)
            }
            snapshot.canManualPush -> {
                pushBtn.isEnabled = true
                pushBtn.background = createTonalRipple(primaryContainerBg, context.dp(18).toFloat())
                pushIcon.setImageResource(R.drawable.ic_baseline_arrow_upward_24)
                pushIcon.imageTintList = ColorStateList.valueOf(onPrimaryContainerColor)
                pushLabel.text = context.getString(R.string.clipcascade_menu_push_latest)
                pushLabel.setTextColor(onPrimaryContainerColor)
            }
            else -> {
                pushBtn.isEnabled = false
                pushBtn.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = context.dp(18).toFloat()
                    setColor(tonalMutedBg)
                }
                val disabledColor = ColorUtils.setAlphaComponent(onSurfaceColor, 102)
                pushIcon.setImageResource(R.drawable.ic_baseline_arrow_upward_24)
                pushIcon.imageTintList = ColorStateList.valueOf(disabledColor)
                pushLabel.text = context.getString(R.string.clipcascade_menu_push_latest)
                pushLabel.setTextColor(disabledColor)
            }
        }
    }

    private fun createTonalRipple(@ColorInt fillColor: Int, radiusPx: Float): RippleDrawable {
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(Color.WHITE)
        }
        val rippleColor = ColorUtils.setAlphaComponent(onSurfaceColor, if (isDark) 42 else 28)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), fill, mask)
    }

    private fun startSpinning() {
        if (spinAnimator?.isRunning == true) return
        spinAnimator = ObjectAnimator.ofFloat(reconnectIcon, View.ROTATION, 0f, 360f).apply {
            duration = 750L
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopSpinning() {
        spinAnimator?.cancel()
        spinAnimator = null
        reconnectIcon.rotation = 0f
    }

    private data class Quad(
        @ColorInt val bg: Int,
        @ColorInt val fg: Int,
        @ColorInt val dot: Int,
        val titleRes: Int
    )

    /**
     * Lightweight, self-contained Material 3 Switch view (48x28dp) with checkmark thumb
     * that renders consistently inside IME contexts without requiring a Material3 Activity theme.
     */
    private class M3SwitchView(
        context: Context,
        @ColorInt private val activeColor: Int,
        private val isDark: Boolean
    ) : FrameLayout(context) {

        private val trackOffFill = if (isDark) 0xFF474B54.toInt() else 0xFFE2E7F0.toInt()
        private val trackOffStroke = if (isDark) 0xFF9CA3AF.toInt() else 0xFF74777F.toInt()
        private val thumbOffColor = if (isDark) 0xFFC7CBD4.toInt() else 0xFF74777F.toInt()

        private val checkIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_baseline_check_24)
            imageTintList = ColorStateList.valueOf(activeColor)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        private val thumb = FrameLayout(context).apply {
            val iconSize = context.dp(12)
            addView(checkIcon, LayoutParams(iconSize, iconSize, Gravity.CENTER))
        }

        init {
            isClickable = false
            isFocusable = false
            addView(thumb, LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER_VERTICAL))
        }

        fun setChecked(checked: Boolean) {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(999).toFloat()
                setColor(if (checked) activeColor else trackOffFill)
                setStroke(context.dp(2), if (checked) activeColor else trackOffStroke)
            }
            val thumbSize = context.dp(if (checked) 22 else 14)
            val lp = thumb.layoutParams as LayoutParams
            lp.width = thumbSize
            lp.height = thumbSize
            lp.marginStart = context.dp(if (checked) 23 else 7)
            thumb.layoutParams = lp
            thumb.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (checked) Color.WHITE else thumbOffColor)
            }
            checkIcon.isVisible = checked
        }
    }

    companion object {
        @ColorInt
        fun navDotColor(tone: NavDotTone, isDark: Boolean): Int = when (tone) {
            NavDotTone.ONLINE -> if (isDark) 0xFF34D399.toInt() else 0xFF1E8E3E.toInt()
            NavDotTone.CONNECTING -> if (isDark) 0xFF60A5FA.toInt() else 0xFF1A73E8.toInt()
            NavDotTone.PAUSED -> if (isDark) 0xFF9CA3AF.toInt() else 0xFF7C8B9E.toInt()
            NavDotTone.OFFLINE -> if (isDark) 0xFFF87171.toInt() else 0xFFD93025.toInt()
        }
    }
}
