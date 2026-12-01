package com.arcticlauncher.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * The desktop launcher's default look (crates/arctic-app/src/theme.rs, `DEFAULT`): the same
 * colors, corner sizes and fonts, with touch-sized controls.
 */
object Theme {
    const val BG = 0xff0b1320.toInt()
    const val SURFACE = 0xff16243a.toInt()
    const val SURFACE_HOVER = 0xff1e314d.toInt()
    const val ACCENT = 0xff7dd3fc.toInt()
    const val ACCENT_DEEP = 0xff38bdf8.toInt()
    const val ON_ACCENT = 0xff0b1320.toInt()
    const val TEXT = 0xffe6f1ff.toInt()
    const val MUTED = 0xff8aa4c2.toInt()
    const val WARN = 0xfffbbf24.toInt()
    const val ERROR = 0xfff87171.toInt()
    val CARD_FILL = Color.argb(205, 0x10, 0x1b, 0x2c)
    val CARD_STROKE = Color.argb(56, 0x7d, 0xd3, 0xfc)
    val NAV_FILL = Color.argb(215, 0x07, 0x0f, 0x1c)
    private val SKY = intArrayOf(0xff050a14.toInt(), 0xff0a172b.toInt(), 0xff122e46.toInt())

    /** The smallest side of anything tappable. */
    const val TOUCH = 48

    lateinit var sans: Typeface
        private set
    lateinit var mono: Typeface
        private set
    private var density = 1f

    fun init(context: Context) {
        density = context.resources.displayMetrics.density
        sans = font(context, "fonts/DejaVuSans-Subset.ttf", Typeface.SANS_SERIF)
        mono = font(context, "fonts/DejaVuSansMono-Subset.ttf", Typeface.MONOSPACE)
    }

    private fun font(context: Context, asset: String, fallback: Typeface): Typeface =
        try { Typeface.createFromAsset(context.assets, asset) } catch (_: Exception) { fallback }

    fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    fun dp(v: Float): Float = v * density

    fun rounded(fill: Int, radius: Int, stroke: Int = Color.TRANSPARENT): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius.toFloat())
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    private fun pressable(content: Drawable, radius: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), content, rounded(Color.WHITE, radius))

    /** Frosted-ice card, as on desktop (`theme::card`). */
    fun card(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD_FILL, 12, CARD_STROKE)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    fun text(context: Context, value: CharSequence, sp: Float = 15f, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            textSize = sp
            setTextColor(color)
            typeface = if (bold) Typeface.create(sans, Typeface.BOLD) else sans
        }

    fun title(context: Context, value: CharSequence) = text(context, value, 26f, bold = true)
    fun muted(context: Context, value: CharSequence, sp: Float = 14f) = text(context, value, sp, MUTED)

    /** Small capitals over a control ("VERSION"), as on the desktop Play tab. */
    fun caption(context: Context, value: CharSequence) = text(context, value.toString().uppercase(), 12f, MUTED, bold = true).apply {
        letterSpacing = 0.08f
        setPadding(0, dp(14), 0, dp(6))
    }

    /** The filled accent button (Play, Create, Sign in). */
    fun primaryButton(context: Context, label: CharSequence, big: Boolean = false, onClick: () -> Unit): TextView =
        button(context, label, ACCENT, ON_ACCENT, if (big) 14 else 10, big, onClick)

    /** A quiet button on a card. */
    fun button(context: Context, label: CharSequence, onClick: () -> Unit): TextView =
        button(context, label, SURFACE_HOVER, TEXT, 10, false, onClick)

    fun dangerButton(context: Context, label: CharSequence, onClick: () -> Unit): TextView =
        button(context, label, SURFACE, ERROR, 10, false, onClick)

    private fun button(context: Context, label: CharSequence, fill: Int, ink: Int, radius: Int, big: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = if (big) 20f else 15f
            typeface = Typeface.create(sans, Typeface.BOLD)
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Color.argb(120, Color.red(ink), Color.green(ink), Color.blue(ink)), ink)))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(if (big) 64 else TOUCH)
            minWidth = dp(if (big) 200 else 88)
            setPadding(dp(18), 0, dp(18), 0)
            background = pressable(rounded(fill, radius), radius)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    fun row(context: Context, vararg views: View, gap: Int = 10): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { i, v ->
            val lp = v.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (i > 0) lp.marginStart = dp(gap)
            addView(v, lp)
        }
    }

    /** Takes the free space of a row or column. */
    fun <V : View> V.grow(): V = apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    fun LinearLayout.add(view: View, top: Int = 0, fullWidth: Boolean = true): LinearLayout = apply {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(
            if (fullWidth) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(top)
        addView(view, lp)
    }

    /** The arctic night behind every screen: the desktop scenery's sky and stars, standing still. */
    fun backdrop(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ridge = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            paint.shader = LinearGradient(0f, 0f, 0f, h, SKY, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
            val random = Random(7)
            repeat(90) {
                paint.color = Color.argb(random.nextInt(60, 200), 230, 241, 255)
                canvas.drawCircle(random.nextFloat() * w, random.nextFloat() * h * 0.7f, dp(0.6f) + random.nextFloat() * dp(0.9f), paint)
            }
            // Three mountain ridges, far to near (the desktop scene's colors).
            val ridges = listOf(0xff193452.toInt() to 0.80f, 0xff0f2238.toInt() to 0.87f, 0xff0a1626.toInt() to 0.93f)
            ridges.forEachIndexed { layer, (color, base) ->
                val r = Random(layer + 11)
                val path = Path().apply { moveTo(0f, h) }
                var x = 0f
                while (x <= w + dp(80f)) {
                    path.lineTo(x, h * (base - r.nextFloat() * 0.07f))
                    x += dp(70f) + r.nextFloat() * dp(90f)
                }
                path.lineTo(w, h)
                path.close()
                ridge.color = color
                canvas.drawPath(path, ridge)
            }
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(filter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.OPAQUE
    }
}

/** Arctic's snowflake (the desktop's "Stellar" instance icon), drawn the same way. */
class SnowflakeView(context: Context, private val color: Int = Theme.ACCENT) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f * 0.9f
        paint.color = color
        val stroke = maxOf(radius * 0.08f, 1.1f)
        for (k in 0 until 6) {
            val a = k * PI / 3 - PI / 2
            val dx = cos(a).toFloat()
            val dy = sin(a).toFloat()
            paint.strokeWidth = stroke
            canvas.drawLine(cx, cy, cx + dx * radius, cy + dy * radius, paint)
            paint.strokeWidth = stroke * 0.75f
            for (i in 1..4) {
                val at = 0.25f + i * 0.15f
                val len = radius * (0.2f - i * 0.025f)
                val bx = cx + dx * radius * at
                val by = cy + dy * radius * at
                for (side in listOf(-1f, 1f)) {
                    // ±60° from the arm
                    val ex = -dy * side * 0.866f + dx * 0.5f
                    val ey = dx * side * 0.866f + dy * 0.5f
                    canvas.drawLine(bx, by, bx + ex * len, by + ey * len, paint)
                }
            }
        }
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, radius * 0.12f, paint)
        paint.style = Paint.Style.STROKE
    }
}
