package com.arcticlauncher.android.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import kotlin.concurrent.thread

/** Work off the UI thread, with the result (or the error's text) back on it. */
object Tasks {
    val ui = Handler(Looper.getMainLooper())

    fun <R> run(work: () -> R, done: (Result<R>) -> Unit) {
        thread(name = "arctic-task") {
            val result = runCatching(work)
            ui.post { done(result) }
        }
    }

    fun message(e: Throwable): String = e.message ?: e.javaClass.simpleName
}

fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

/** The sidebar's line icons, drawn like the desktop's. */
class IconView(context: Context, private val kind: Kind) : View(context) {
    enum class Kind { PLAY, INSTANCES, DISCOVER, ACCOUNTS, LOGS, SETTINGS }

    var color: Int = Theme.MUTED
        set(value) { field = value; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        val ox = (width - s) / 2
        val oy = (height - s) / 2
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s
        paint.color = color
        paint.strokeWidth = s * 0.08f
        paint.style = Paint.Style.STROKE
        when (kind) {
            Kind.PLAY -> {
                paint.style = Paint.Style.FILL
                canvas.drawPath(Path().apply { moveTo(x(0.3f), y(0.2f)); lineTo(x(0.8f), y(0.5f)); lineTo(x(0.3f), y(0.8f)); close() }, paint)
            }
            Kind.INSTANCES -> for (i in 0..2) {
                val top = 0.3f + i * 0.17f
                canvas.drawPath(Path().apply {
                    moveTo(x(0.5f), y(top - 0.14f)); lineTo(x(0.85f), y(top)); lineTo(x(0.5f), y(top + 0.14f)); lineTo(x(0.15f), y(top)); close()
                }, paint)
            }
            Kind.DISCOVER -> {
                // A compass.
                canvas.drawCircle(x(0.5f), y(0.5f), s * 0.36f, paint)
                paint.style = Paint.Style.FILL
                canvas.drawPath(Path().apply {
                    moveTo(x(0.66f), y(0.34f)); lineTo(x(0.56f), y(0.56f)); lineTo(x(0.34f), y(0.66f)); lineTo(x(0.44f), y(0.44f)); close()
                }, paint)
            }
            Kind.ACCOUNTS -> {
                canvas.drawCircle(x(0.5f), y(0.33f), s * 0.16f, paint)
                canvas.drawArc(RectF(x(0.2f), y(0.58f), x(0.8f), y(1.1f)), 180f, 180f, false, paint)
            }
            Kind.LOGS -> {
                canvas.drawRoundRect(RectF(x(0.24f), y(0.15f), x(0.76f), y(0.85f)), s * 0.06f, s * 0.06f, paint)
                for (i in 0..2) canvas.drawLine(x(0.36f), y(0.36f + i * 0.14f), x(0.64f), y(0.36f + i * 0.14f), paint)
            }
            Kind.SETTINGS -> for (i in 0..2) {
                val yy = 0.28f + i * 0.22f
                val knob = floatArrayOf(0.65f, 0.35f, 0.55f)[i]
                canvas.drawLine(x(0.18f), y(yy), x(0.82f), y(yy), paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x(knob), y(yy), s * 0.08f, paint)
                paint.style = Paint.Style.STROKE
            }
        }
    }
}

/** A value with a dropdown (version, loader, log), in the desktop's field style. */
class Picker(context: Context, private val onPick: (Int) -> Unit) : TextView(context) {
    private var items: List<String> = emptyList()
    var selected = -1
        private set

    init {
        textSize = 16f
        typeface = Theme.sans
        setTextColor(Theme.TEXT)
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(Theme.TOUCH)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(14), 0, dp(14), 0)
        background = Theme.rounded(Theme.SURFACE, 10, Theme.CARD_STROKE)
        setOnClickListener { open() }
    }

    fun set(items: List<String>, selected: Int) {
        this.items = items
        this.selected = if (items.isEmpty()) -1 else selected.coerceIn(0, items.size - 1)
        text = items.getOrNull(this.selected)?.let { "$it  ▾" } ?: "—"
        isEnabled = items.isNotEmpty()
    }

    private fun open() {
        if (items.isEmpty()) return
        val menu = PopupMenu(context, this)
        items.forEachIndexed { i, label -> menu.menu.add(0, i, i, label) }
        menu.setOnMenuItemClickListener {
            set(items, it.itemId)
            onPick(it.itemId)
            true
        }
        menu.show()
    }
}

fun field(context: Context, hint: String): EditText = EditText(context).apply {
    this.hint = hint
    textSize = 16f
    typeface = Theme.sans
    setTextColor(Theme.TEXT)
    setHintTextColor(Theme.MUTED)
    setSingleLine()
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    minHeight = dp(Theme.TOUCH)
    setPadding(dp(14), 0, dp(14), 0)
    background = Theme.rounded(Theme.SURFACE, 10, Theme.CARD_STROKE)
}

/** A dialog in the launcher's look. [build] fills the body and gets a function that closes it. */
fun dialog(context: Context, title: String, onDismiss: () -> Unit = {}, build: (LinearLayout, () -> Unit) -> Unit): AlertDialog {
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(20), dp(22), dp(20))
        background = Theme.rounded(Theme.SURFACE, 16, Theme.CARD_STROKE)
    }
    body.add(Theme.text(context, title, 20f, bold = true))
    val shown = AlertDialog.Builder(context).setView(ScrollView(context).apply { addView(body) }).create()
    shown.window?.setBackgroundDrawable(Theme.rounded(0, 16))
    shown.setOnDismissListener { onDismiss() }
    build(body) { shown.dismiss() }
    shown.show()
    shown.window?.setLayout(minOf(context.resources.displayMetrics.widthPixels - dp(32), dp(520)), ViewGroup.LayoutParams.WRAP_CONTENT)
    return shown
}

fun confirm(context: Context, title: String, yes: String, action: () -> Unit) = dialog(context, title) { body, close ->
    body.add(Theme.row(context,
        Theme.button(context, T.t("common.cancel")) { close() },
        Theme.dangerButton(context, yes) { close(); action() },
    ).apply { gravity = Gravity.END }, top = 20)
}

/** A page: title, subtitle and scrolling content, as the desktop's `page_header`. */
open class Page(context: Context, title: String, subtitle: String) : FrameLayout(context) {
    protected val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(24))
        }
        column.add(Theme.title(context, title))
        column.add(Theme.muted(context, subtitle), top = 2)
        column.add(content, top = 18)
        addView(ScrollView(context).apply {
            isFillViewport = true
            addView(column)
        })
    }

    /** Called when the page is shown and when its data may have changed. */
    open fun refresh() {}
}
