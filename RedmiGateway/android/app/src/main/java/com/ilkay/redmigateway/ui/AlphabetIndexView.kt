package com.ilkay.redmigateway.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.ilkay.redmigateway.R
import java.text.Collator
import java.util.Locale

/**
 * Pure-Kotlin Turkish alphabet index helpers for the Contacts fast scrubber.
 */
object AlphabetIndex {
    val TURKISH_LOCALE: Locale = Locale("tr", "TR")

    val LETTERS: List<String> = listOf(
        "A", "B", "C", "Ç", "D", "E", "F", "G", "H", "I", "İ",
        "J", "K", "L", "M", "N", "O", "Ö", "P", "R", "S", "Ş",
        "T", "U", "Ü", "V", "Y", "Z", "#",
    )

    private val LETTER_INDEX: Map<String, Int> = LETTERS.withIndex().associate { (index, letter) -> letter to index }

    /**
     * Maps a contact display name to its Turkish A–Z / # index bucket.
     * Handles Turkish casing explicitly (i -> İ, ı -> I, ç -> Ç, ğ -> G, ö -> Ö, ş -> Ş, ü -> Ü).
     */
    fun bucketFor(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "#"
        val ch = trimmed[0]
        val mapped = when (ch) {
            'i', 'İ', 'î', 'Î' -> "İ"
            'ı', 'I' -> "I"
            'ç', 'Ç' -> "Ç"
            'ğ', 'Ğ' -> "G"
            'ö', 'Ö' -> "Ö"
            'ş', 'Ş' -> "Ş"
            'ü', 'Ü' -> "Ü"
            'â', 'Â' -> "A"
            'û', 'Û' -> "U"
            else -> ch.toString().uppercase(TURKISH_LOCALE)
        }
        return if (mapped in LETTER_INDEX) mapped else "#"
    }

    /** Zero-based position of [letter] in [LETTERS], defaulting to the trailing '#' bucket. */
    fun bucketOrder(letter: String): Int = LETTER_INDEX[letter] ?: (LETTERS.size - 1)

    /**
     * Turkish-locale comparator that orders letters A..Z first in exact Turkish alphabetical order
     * and groups numeric/symbol ('#') contacts at the end so scrubber jumps stay monotonic.
     */
    fun compareNames(a: String, b: String, collator: Collator = Collator.getInstance(TURKISH_LOCALE)): Int {
        val bucketDiff = bucketOrder(bucketFor(a)).compareTo(bucketOrder(bucketFor(b)))
        if (bucketDiff != 0) return bucketDiff
        return collator.compare(a.trim(), b.trim())
    }

    /**
     * Resolves the ListView position to jump to for [letter] given [sectionPositions].
     * Prefers an exact match, then the nearest following populated letter, then the nearest preceding one.
     */
    fun targetPosition(letter: String, sectionPositions: Map<String, Int>): Int? {
        if (sectionPositions.isEmpty()) return null
        sectionPositions[letter]?.let { return it }
        val startIdx = bucketOrder(letter)
        for (i in (startIdx + 1) until LETTERS.size) {
            sectionPositions[LETTERS[i]]?.let { return it }
        }
        for (i in (startIdx - 1) downTo 0) {
            sectionPositions[LETTERS[i]]?.let { return it }
        }
        return sectionPositions.values.minOrNull()
    }
}

/**
 * Slim right-edge Turkish A–Z fast scrubber for the Contacts tab.
 * Pure Android View with zero external dependencies.
 */
internal class AlphabetIndexView(context: Context) : View(context) {
    var onLetterSelected: ((letter: String, centerYInView: Float) -> Unit)? = null
    var onScrubEnd: (() -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)

    private val normalColor = ContextCompat.getColor(context, R.color.text_secondary)
    private val activeColor = ContextCompat.getColor(context, R.color.accent)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = mediumTypeface
        textSize = sp(10.5f)
        color = normalColor
    }

    private var activeIndex = -1

    init {
        contentDescription = "A'dan Z'ye hızlı kişi gezgini"
        isClickable = true
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val letters = AlphabetIndex.LETTERS
        val availableHeight = (height - paddingTop - paddingBottom).toFloat()
        if (availableHeight <= 0f || letters.isEmpty()) return

        val slotHeight = availableHeight / letters.size
        // Keep text size compact enough to never collide vertically on shorter displays.
        val maxTextPx = (slotHeight * 0.78f).coerceIn(sp(8.5f), sp(11f))
        val centerX = width - (12f * density)

        for (i in letters.indices) {
            val isActive = i == activeIndex
            paint.color = if (isActive) activeColor else normalColor
            paint.textSize = if (isActive) maxTextPx * 1.15f else maxTextPx
            paint.isFakeBoldText = isActive
            val fm = paint.fontMetrics
            val slotCenterY = paddingTop + slotHeight * (i + 0.5f)
            val baseline = slotCenterY - (fm.ascent + fm.descent) / 2f
            canvas.drawText(letters[i], centerX, baseline, paint)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val letters = AlphabetIndex.LETTERS
        val availableHeight = (height - paddingTop - paddingBottom).toFloat()
        if (availableHeight <= 0f || letters.isEmpty()) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val clampedY = (event.y - paddingTop).coerceIn(0f, availableHeight - 0.01f)
                val index = ((clampedY / availableHeight) * letters.size).toInt().coerceIn(0, letters.lastIndex)
                val slotCenterY = paddingTop + (availableHeight / letters.size) * (index + 0.5f)
                if (index != activeIndex) {
                    activeIndex = index
                    val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        HapticFeedbackConstants.TEXT_HANDLE_MOVE
                    } else {
                        HapticFeedbackConstants.CLOCK_TICK
                    }
                    performHapticFeedback(haptic)
                    invalidate()
                }
                onLetterSelected?.invoke(letters[index], slotCenterY)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (activeIndex != -1) {
                    activeIndex = -1
                    invalidate()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    performClick()
                }
                onScrubEnd?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
