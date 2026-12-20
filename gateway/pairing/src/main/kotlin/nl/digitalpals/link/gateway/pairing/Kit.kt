package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal enum class Style { filled, tonal, outlined, danger, text, quiet }

/** Wraps its children onto more lines, as the mockup's action rows do at large text sizes. */
internal class Flow(context: Context, private val gap: Int) : ViewGroup(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        var x = 0
        var y = 0
        var line = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
            if (x > 0 && x + child.measuredWidth > width) {
                x = 0
                y += line + gap
                line = 0
            }
            x += child.measuredWidth + gap
            line = maxOf(line, child.measuredHeight)
        }
        setMeasuredDimension(width, y + line)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        var x = 0
        var y = 0
        var line = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            if (x > 0 && x + child.measuredWidth > width) {
                x = 0
                y += line + gap
                line = 0
            }
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            x += child.measuredWidth + gap
            line = maxOf(line, child.measuredHeight)
        }
    }
}

/** Two halves side by side when they fit, otherwise one above the other, both centred. */
internal class Pairs(context: Context, private val gap: Int) : LinearLayout(context) {
    init { gravity = Gravity.CENTER }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        orientation = HORIZONTAL
        val width = MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        var needed = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
            needed += child.measuredWidth + gap
        }
        if (needed > width) orientation = VERTICAL
        // Even margins on both sides, so the gap is the same in either reading direction.
        val half = if (orientation == HORIZONTAL) gap / 2 else 0
        for (i in 0 until childCount) (getChildAt(i).layoutParams as LayoutParams).apply {
            leftMargin = half
            rightMargin = half
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}

/** Small builders for Link's look in platform Views. Every size in dp, text in sp. */
internal class Kit(val context: Context, val p: Palette) {
    private val density = context.resources.displayMetrics.density
    fun dp(n: Int) = (n * density).roundToInt()
    fun dp(n: Float) = (n * density).roundToInt()

    val regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val mono: Typeface = Typeface.MONOSPACE

    fun shape(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke > 0) setStroke(dp(stroke), strokeColor)
    }

    fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    fun lp(width: Int = -1, height: Int = -2, top: Int = 0, bottom: Int = 0, weight: Float = 0f) =
        LinearLayout.LayoutParams(width, height, weight).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun line(gap: Int = 0) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (gap > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(dp(gap), 1); setColor(0) }
        }
    }

    fun text(value: CharSequence, size: Float, color: Int, strong: Boolean = false, code: Boolean = false, spacing: Float = 1.4f) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            typeface = if (code) mono else if (strong) medium else regular
            // Line height as in the mockup's CSS, scaled with the font size setting.
            lineHeight = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size * spacing, resources.displayMetrics).roundToInt()
            isSaveEnabled = false
        }

    fun heading(view: TextView) = view.apply { isAccessibilityHeading = true }

    fun drawable(icon: Int, color: Int, size: Int = 24): Drawable = checkNotNull(context.getDrawable(icon)).mutate().apply {
        setTint(color)
        setBounds(0, 0, dp(size), dp(size))
    }

    /** Decorative: the row or button around it carries the words. */
    fun icon(icon: Int, color: Int, size: Int = 24) = ImageView(context).apply {
        setImageDrawable(drawable(icon, color, size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    fun disc(icon: Int, background: Int, color: Int, size: Int = 40, glyph: Int = 24) = FrameLayout(context).apply {
        this.background = circle(background)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(icon(icon, color, glyph), FrameLayout.LayoutParams(dp(glyph), dp(glyph), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    /** A state with its own icon and word, never colour alone. */
    fun chip(chip: Chip) = line().apply {
        background = shape(p.container(chip.tone), 14f)
        setPadding(dp(6), dp(2), dp(10), dp(2))
        minimumHeight = dp(28)
        addView(icon(chip.icon, p.on(chip.tone), 18))
        addView(text(chip.word, 13f, p.on(chip.tone), strong = true, spacing = 1.1f).apply {
            maxLines = 1
            ellipsize = null
        }, lp(-2, -2).apply { marginStart = dp(4) })
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun status(chip: Chip) = disc(chip.icon, p.container(chip.tone), p.on(chip.tone), 28, 18)

    fun button(label: String, style: Style, small: Boolean = false, icon: Int? = null, action: () -> Unit) =
        Button(context).apply {
            text = label
            isAllCaps = false
            stateListAnimator = null
            textSize = if (small) 14f else 15f
            typeface = medium
            letterSpacing = 0.01f
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            val (fill, ink, stroke) = when (style) {
                Style.filled -> Triple(p.primary, p.onPrimary, 0)
                Style.tonal -> Triple(p.secondaryContainer, p.onSecondaryContainer, 0)
                Style.outlined -> Triple(0, p.primary, p.outline)
                Style.danger -> Triple(0, p.error, p.error)
                Style.text -> Triple(0, p.primary, 0)
                Style.quiet -> Triple(0, p.onSurface, 0)
            }
            setTextColor(ink)
            val visual = if (small) 40 else 48
            val inset = dp((48 - visual) / 2)
            val body = shape(fill, visual / 2f, if (stroke != 0) 1 else 0, stroke)
            val mask = shape(-1, visual / 2f)
            background = InsetDrawable(RippleDrawable(ColorStateList.valueOf(ink and 0x00FFFFFF or 0x1F000000), body, mask),
                0, inset, 0, inset)
            minHeight = dp(48)
            minimumHeight = dp(48)
            minWidth = dp(48)
            minimumWidth = dp(48)
            val side = when {
                style == Style.text || style == Style.quiet -> 12
                small -> 16
                else -> 24
            }
            setPadding(dp(side), dp(4) + inset, dp(side), dp(4) + inset)
            if (icon != null) {
                setCompoundDrawablesRelative(drawable(icon, ink, 20), null, null, null)
                compoundDrawablePadding = dp(8)
            }
            filterTouchesWhenObscured = true
            setOnClickListener { action() }
        }

    /** An icon-only control: 48 dp, labelled for TalkBack. */
    fun iconButton(icon: Int, label: String, action: () -> Unit) = FrameLayout(context).apply {
        contentDescription = label
        isClickable = true
        isFocusable = true
        filterTouchesWhenObscured = true
        background = RippleDrawable(ColorStateList.valueOf(p.onSurface and 0x00FFFFFF or 0x1F000000), null, circle(-1))
        addView(icon(icon, p.onSurfaceVariant), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        accessibilityDelegate = role(Button::class.java.name)
        setOnClickListener { action() }
    }

    fun section(label: String, top: Int = 14) = heading(text(label, 14f, p.primary, strong = true).apply {
        letterSpacing = 0.01f
        setPadding(dp(4), dp(top), dp(4), dp(6))
    })

    fun flow(gap: Int = 8) = Flow(context, dp(gap))

    /** A short note with its icon: the text alone is read. */
    fun note(icon: Int, value: String, size: Float = 13f, color: Int = p.onSurfaceVariant, glyph: Int = 18) = line().apply {
        gravity = Gravity.TOP
        addView(icon(icon, color, glyph).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(1) })
        addView(text(value, size, color, spacing = 1.45f), lp(0, -2, weight = 1f).apply { marginStart = dp(10) })
    }

    fun code(value: String) = text(value, 12.5f, p.onSurface, code = true, spacing = 1.5f).apply {
        background = shape(p.highest, 8f)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setTextIsSelectable(true)
    }

    fun role(name: String, checked: Boolean? = null) = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = name
            if (checked != null) {
                info.isCheckable = true
                info.isChecked = checked
            }
        }
    }

    /** Hide a group's parts so TalkBack reads the group once, by its description. */
    fun single(view: ViewGroup, spoken: String) {
        view.contentDescription = spoken
        view.isFocusable = true
        view.isScreenReaderFocusable = true
        for (i in 0 until view.childCount) {
            view.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }

    fun ripple(view: View, radius: Float = 0f) {
        val mask = if (radius > 0) shape(-1, radius) else GradientDrawable().apply { setColor(-1) }
        view.foreground = RippleDrawable(ColorStateList.valueOf(p.onSurface and 0x00FFFFFF or 0x1F000000), null, mask)
    }
}
