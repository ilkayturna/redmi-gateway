package com.ilkay.redmigateway.ui

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator

/**
 * Shared motion tokens and accessibility-aware motion helpers matching MASTER.md.
 * Every animation honors system ANIMATOR_DURATION_SCALE == 0 (reduced motion).
 */
internal object UiMotion {
    const val DRAWER_DURATION_MS = 200L
    const val PRESS_DURATION_MS = 100L
    const val INDEX_PILL_DURATION_MS = 120L
    const val PRESS_SCALE = 0.96f

    val EASE_OUT: PathInterpolator = PathInterpolator(0.23f, 1f, 0.32f, 1f)

    fun isReducedMotion(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

    /**
     * Subtle 0.96x press feedback for primary circular call buttons.
     * Never attach to DTMF or dialpad keys where instant key-down response is mandatory.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressScale(vararg views: View) {
        for (view in views) {
            view.setOnTouchListener { target, event ->
                if (isReducedMotion(target.context)) {
                    if (target.scaleX != 1f || target.scaleY != 1f) {
                        target.scaleX = 1f
                        target.scaleY = 1f
                    }
                    return@setOnTouchListener false
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (target.isEnabled) {
                        target.animate().cancel()
                        target.animate()
                            .scaleX(PRESS_SCALE)
                            .scaleY(PRESS_SCALE)
                            .setDuration(PRESS_DURATION_MS)
                            .setInterpolator(EASE_OUT)
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        target.animate().cancel()
                        target.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(PRESS_DURATION_MS)
                            .setInterpolator(EASE_OUT)
                            .start()
                    }
                }
                false
            }
        }
    }
}
