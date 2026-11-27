package com.ilkay.redmigateway.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.ilkay.redmigateway.R

/**
 * Rows, avatars and headers shared by the phone screens.
 *
 * The whole list surface follows one 4dp spacing scale and a two-step type ramp
 * (16sp medium title / 14sp secondary line) so recents, contacts and messages all
 * read as the same product. Trailing metadata (time) is a sibling of the title, so
 * it stays optically aligned with the name no matter how tall the row grows.
 */
internal class PhoneViews(private val context: Context) {
    class Avatar(val root: FrameLayout, val image: ImageView, val initial: TextView)

    class DrawerAction(val root: LinearLayout, val icon: ImageView, val label: TextView)

    class Row(
        val root: LinearLayout,
        val header: LinearLayout,
        val avatar: Avatar,
        val title: TextView,
        val subtitleIcon: ImageView,
        val subtitle: TextView,
        val trailing: TextView,
        val action: ImageButton,
        val drawer: LinearLayout,
        val drawerActions: List<DrawerAction>,
    )

    /** Shared geometry, in dp. Every screen uses these instead of ad-hoc numbers. */
    object Metrics {
        const val GUTTER = 16
        const val ROW_MIN_HEIGHT = 76
        const val AVATAR_SIZE = 48
        const val TOUCH_TARGET = 48
        const val HEADER_TOP = 20
        const val HEADER_BOTTOM = 8
    }

    private val density = context.resources.displayMetrics.density
    private val photos = LruCache<String, Bitmap>(96)
    private val missingPhotos = HashSet<String>()

    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun dp(value: Int) = (value * density).toInt()

    fun color(id: Int) = ContextCompat.getColor(context, id)

    /** The one weight used for titles, nav labels and section headers. */
    fun mediumTypeface(): Typeface = medium

    fun selectable(borderless: Boolean = false): Drawable? {
        val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground
        val value = TypedValue()
        context.theme.resolveAttribute(attr, value, true)
        return ContextCompat.getDrawable(context, value.resourceId)
    }

    /** Rounded ripple drawable matching the concentric inner corner radius (12dp inside 16dp drawer). */
    fun roundedRipple(radiusDp: Int, fillColorRes: Int? = null, strokeColorRes: Int? = null): Drawable {
        val content = if (fillColorRes != null) {
            GradientDrawable().apply {
                cornerRadius = dp(radiusDp).toFloat()
                setColor(color(fillColorRes))
                if (strokeColorRes != null) {
                    setStroke(dp(1), color(strokeColorRes))
                }
            }
        } else {
            null
        }
        val mask = GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(color(R.color.pb_ripple)), content, mask)
    }

    fun avatar(size: Int = Metrics.AVATAR_SIZE): Avatar {
        val root = FrameLayout(context).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
            }
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val initial = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 19f
            includeFontPadding = false
            typeface = medium
        }
        val image = ImageView(context)
        root.addView(initial, FrameLayout.LayoutParams(-1, -1))
        root.addView(image, FrameLayout.LayoutParams(-1, -1))
        return Avatar(root, image, initial)
    }

    /** Photo when the contact has one, else the first letter on a colour of its own, else a person. */
    fun bindAvatar(avatar: Avatar, name: String?, photoUri: String?) {
        val bitmap = photoUri?.let(::photo)
        val letter = AvatarPalette.initialLetter(name)
        when {
            bitmap != null -> {
                avatar.root.background = ColorDrawable(color(R.color.pb_surface_variant))
                avatar.initial.text = ""
                avatar.image.visibility = View.VISIBLE
                avatar.image.imageTintList = null
                avatar.image.setPadding(0, 0, 0, 0)
                avatar.image.scaleType = ImageView.ScaleType.CENTER_CROP
                avatar.image.setImageBitmap(bitmap)
            }
            letter != null && !name.isNullOrBlank() -> {
                avatar.root.background = ColorDrawable(AvatarPalette.colorFor(context, name))
                avatar.initial.text = letter
                avatar.image.visibility = View.GONE
                avatar.image.setImageDrawable(null)
            }
            else -> {
                avatar.root.background = ColorDrawable(color(R.color.pb_surface_variant))
                avatar.initial.text = ""
                avatar.image.visibility = View.VISIBLE
                avatar.image.scaleType = ImageView.ScaleType.FIT_CENTER
                avatar.image.setPadding(dp(12), dp(12), dp(12), dp(12))
                avatar.image.setImageResource(R.drawable.ic_pb_person)
                avatar.image.imageTintList = ColorStateList.valueOf(color(R.color.text_muted))
            }
        }
    }

    private fun photo(uri: String): Bitmap? {
        photos.get(uri)?.let { return it }
        if (uri in missingPhotos) return null
        val bitmap = runCatching {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use(BitmapFactory::decodeStream)
        }.getOrNull()
        if (bitmap == null) missingPhotos.add(uri) else photos.put(uri, bitmap)
        return bitmap
    }

    fun row(): Row {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = AbsListView.LayoutParams(-1, -2)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(Metrics.ROW_MIN_HEIGHT)
            setPadding(dp(Metrics.GUTTER), dp(10), dp(8), dp(10))
            background = selectable()
        }
        val avatar = avatar()
        header.addView(avatar.root, LinearLayout.LayoutParams(dp(Metrics.AVATAR_SIZE), dp(Metrics.AVATAR_SIZE)))

        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(Metrics.GUTTER), 0, dp(8), 0)
        }
        val title = TextView(context).apply {
            textSize = 16f
            typeface = medium
            includeFontPadding = false
            setTextColor(color(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        // Time sits on the name's baseline with tabular numerals so columns align crisply.
        val trailing = TextView(context).apply {
            textSize = 12f
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            setTextColor(color(R.color.text_secondary))
            visibility = View.GONE
        }
        val nameLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nameLine.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        nameLine.addView(trailing, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        texts.addView(nameLine, LinearLayout.LayoutParams(-1, -2))

        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = ImageView(context).apply {
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        line.addView(icon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
        val subtitle = TextView(context).apply {
            textSize = 14f
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            setTextColor(color(R.color.text_secondary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        line.addView(subtitle, LinearLayout.LayoutParams(0, -2, 1f))
        texts.addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        header.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

        val action = ImageButton(context).apply {
            background = selectable(borderless = true)
            imageTintList = ColorStateList.valueOf(color(R.color.text_secondary))
            isFocusable = false
            visibility = View.GONE
        }
        header.addView(action, LinearLayout.LayoutParams(dp(Metrics.TOUCH_TARGET), dp(Metrics.TOUCH_TARGET)))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        // Samsung One UI / Google Phone concentric inline drawer: 16dp outer, 4dp padding -> 12dp inner cells.
        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(color(R.color.pb_surface_variant))
                setStroke(dp(1), color(R.color.pb_divider))
            }
        }
        val drawerActions = List(4) {
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(52)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = roundedRipple(radiusDp = 12)
                isClickable = true
                isFocusable = false
            }
            val cellIcon = ImageView(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val cellLabel = TextView(context).apply {
                textSize = 12f
                typeface = medium
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            cell.addView(cellIcon, LinearLayout.LayoutParams(dp(20), dp(20)))
            cell.addView(cellLabel, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
            drawer.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
            DrawerAction(cell, cellIcon, cellLabel)
        }
        root.addView(drawer, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(Metrics.GUTTER), 0, dp(Metrics.GUTTER), dp(10))
        })

        return Row(root, header, avatar, title, icon, subtitle, trailing, action, drawer, drawerActions)
    }

    /** Applies subtle One UI tonal elevation lift to the currently expanded list row. */
    private fun setRowExpandedVisual(row: Row, expanded: Boolean) {
        if (expanded) {
            row.root.setBackgroundColor(color(R.color.bg_card))
            row.root.elevation = dp(1).toFloat()
        } else {
            row.root.background = null
            row.root.elevation = 0f
        }
    }

    /** Hard-resets a recycled or non-drawer row so no stale animator, height, or alpha ever leaks. */
    fun resetDrawer(row: Row) {
        (row.drawer.getTag(R.id.tag_drawer_animator) as? ValueAnimator)?.cancel()
        row.drawer.setTag(R.id.tag_drawer_animator, null)
        row.drawer.setTag(R.id.tag_drawer_key, null)
        row.drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
        row.drawer.alpha = 1f
        row.drawer.visibility = View.GONE
        setRowExpandedVisual(row, false)
    }

    /**
     * Expands or collapses the inline row drawer with a 200ms height + alpha transition.
     * Cancels any running animator first and resets recycled views instantaneously so fast
     * ListView scrolling never leaves half-height or invisible drawers behind.
     */
    fun setDrawerExpanded(row: Row, itemKey: String, expanded: Boolean, animate: Boolean) {
        val drawer = row.drawer
        (drawer.getTag(R.id.tag_drawer_animator) as? ValueAnimator)?.cancel()
        drawer.setTag(R.id.tag_drawer_animator, null)

        val prevKey = drawer.getTag(R.id.tag_drawer_key) as? String
        drawer.setTag(R.id.tag_drawer_key, itemKey)
        setRowExpandedVisual(row, expanded)

        val shouldAnimate = animate && prevKey == itemKey && !UiMotion.isReducedMotion(context)
        if (!shouldAnimate) {
            drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            drawer.alpha = 1f
            drawer.visibility = if (expanded) View.VISIBLE else View.GONE
            drawer.requestLayout()
            return
        }

        if (expanded) {
            if (drawer.visibility == View.VISIBLE && drawer.height > 0 && drawer.alpha == 1f) {
                drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                drawer.requestLayout()
                return
            }
            val availableWidth = (row.root.width - dp(Metrics.GUTTER * 2)).coerceAtLeast(1)
            drawer.measure(
                View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val targetHeight = drawer.measuredHeight.coerceAtLeast(dp(60))
            drawer.layoutParams.height = 0
            drawer.alpha = 0f
            drawer.visibility = View.VISIBLE
            drawer.requestLayout()

            val animator = ValueAnimator.ofInt(0, targetHeight).apply {
                duration = UiMotion.DRAWER_DURATION_MS
                interpolator = UiMotion.EASE_OUT
                addUpdateListener { anim ->
                    drawer.layoutParams.height = anim.animatedValue as Int
                    drawer.alpha = anim.animatedFraction
                    drawer.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        drawer.setTag(R.id.tag_drawer_animator, null)
                        drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        drawer.alpha = 1f
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        drawer.setTag(R.id.tag_drawer_animator, null)
                        if (!cancelled) {
                            drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                            drawer.alpha = 1f
                            drawer.requestLayout()
                        }
                    }
                })
            }
            drawer.setTag(R.id.tag_drawer_animator, animator)
            animator.start()
        } else {
            val startHeight = drawer.height.takeIf { it > 0 } ?: drawer.measuredHeight
            if (drawer.visibility != View.VISIBLE || startHeight <= 0) {
                drawer.visibility = View.GONE
                drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                drawer.alpha = 1f
                drawer.requestLayout()
                return
            }
            val animator = ValueAnimator.ofInt(startHeight, 0).apply {
                duration = UiMotion.DRAWER_DURATION_MS
                interpolator = UiMotion.EASE_OUT
                addUpdateListener { anim ->
                    drawer.layoutParams.height = anim.animatedValue as Int
                    drawer.alpha = 1f - anim.animatedFraction
                    drawer.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    private var cancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                        drawer.setTag(R.id.tag_drawer_animator, null)
                        drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        drawer.alpha = 1f
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        drawer.setTag(R.id.tag_drawer_animator, null)
                        if (!cancelled) {
                            drawer.visibility = View.GONE
                            drawer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                            drawer.alpha = 1f
                            drawer.requestLayout()
                        }
                    }
                })
            }
            drawer.setTag(R.id.tag_drawer_animator, animator)
            animator.start()
        }
    }

    fun bindDrawerAction(
        slot: DrawerAction,
        iconRes: Int,
        label: String,
        tintColorRes: Int,
        contentDescriptionText: String = label,
        onClick: () -> Unit,
    ) {
        val tint = color(tintColorRes)
        slot.icon.setImageResource(iconRes)
        slot.icon.imageTintList = ColorStateList.valueOf(tint)
        slot.label.text = label
        slot.label.setTextColor(tint)
        slot.root.contentDescription = contentDescriptionText
        slot.root.visibility = View.VISIBLE
        slot.root.setOnClickListener { onClick() }
    }

    /** Section header (day or initial letter). */
    fun header(): TextView = TextView(context).apply {
        textSize = 13f
        typeface = medium
        letterSpacing = 0.06f
        setTextColor(color(R.color.text_muted))
        includeFontPadding = false
        setPadding(dp(Metrics.GUTTER), dp(Metrics.HEADER_TOP), dp(Metrics.GUTTER), dp(Metrics.HEADER_BOTTOM))
        layoutParams = AbsListView.LayoutParams(-1, -2)
        isFocusable = false
    }
}
