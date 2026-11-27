package com.ilkay.redmigateway.ui

import android.content.Context
import androidx.core.content.ContextCompat
import com.ilkay.redmigateway.R
import java.util.Locale

/**
 * High-contrast avatar colors shared between PhoneViews and CallActivity so the same
 * contact always receives the same calm, WCAG-AA (>= 4.5:1 against white) circular badge.
 * All concrete color values live in res/values/colors.xml (avatar_palette_0..7).
 */
internal object AvatarPalette {
    private val TURKISH = Locale("tr", "TR")

    const val PALETTE_SIZE = 8

    private val COLOR_RES = intArrayOf(
        R.color.avatar_palette_0,
        R.color.avatar_palette_1,
        R.color.avatar_palette_2,
        R.color.avatar_palette_3,
        R.color.avatar_palette_4,
        R.color.avatar_palette_5,
        R.color.avatar_palette_6,
        R.color.avatar_palette_7,
    )

    /** Returns the uppercase Turkish initial when the caller has a letter-led name, else null. */
    fun initialLetter(name: String?): String? {
        val ch = name?.trim()?.firstOrNull { it.isLetterOrDigit() } ?: return null
        if (!ch.isLetter()) return null
        return ch.toString().uppercase(TURKISH)
    }

    /** Deterministic palette bucket index [0, PALETTE_SIZE) for [name] (pure JVM, unit-testable). */
    fun colorIndexFor(name: String): Int = (name.hashCode() and 0x7fffffff) % PALETTE_SIZE

    /** Color resource ID for [name]. */
    fun colorResFor(name: String): Int = COLOR_RES[colorIndexFor(name)]

    /** Resolved color integer for [name] from @color/avatar_palette_*. */
    fun colorFor(context: Context, name: String): Int = ContextCompat.getColor(context, colorResFor(name))
}
