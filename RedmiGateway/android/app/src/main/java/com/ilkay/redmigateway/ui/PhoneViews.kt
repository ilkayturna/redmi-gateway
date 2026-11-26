package com.ilkay.redmigateway.ui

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
import android.net.Uri
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.ilkay.redmigateway.R
import java.util.Locale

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
    private val turkish = Locale("tr", "TR")

    /**
     * Avatar colours. Chosen to sit on the dark phone surface without glowing, while
     * still holding 4.5:1 contrast against the white initial letter on top of them.
     */
    private val palette = intArrayOf(
        0xFF3F6FD8.toInt(), 0xFF1B8A67.toInt(), 0xFF7A54C8.toInt(), 0xFFC2691F.toInt(),
        0xFF4A8231.toInt(), 0xFFB94A62.toInt(), 0xFF227E96.toInt(), 0xFF8A6320.toInt()
    )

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
        val letter = name?.trim()?.firstOrNull { it.isLetterOrDigit() }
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
            letter != null && letter.isLetter() -> {
                avatar.root.background = ColorDrawable(palette[(name.hashCode() and 0x7fffffff) % palette.size])
                avatar.initial.text = letter.toString().uppercase(turkish)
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
        // Time sits on the name's baseline instead of floating in the middle of the row.
        val trailing = TextView(context).apply {
            textSize = 12f
            includeFontPadding = false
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

        // Samsung-style inline expandable action drawer: hidden until the user taps the row.
        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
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
                background = selectable(borderless = false)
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
            setMargins(dp(Metrics.GUTTER), 0, dp(Metrics.GUTTER), dp(8))
        })

        return Row(root, header, avatar, title, icon, subtitle, trailing, action, drawer, drawerActions)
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
