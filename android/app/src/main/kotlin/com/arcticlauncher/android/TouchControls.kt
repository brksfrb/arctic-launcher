package com.arcticlauncher.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Arctic's touch controls, drawn over the game. Two modes follow the game's cursor:
 *  - in a world (cursor captured): a movement stick on the left, drag anywhere else to look,
 *    tap to use/place, hold to attack/break, and buttons for jump, sneak, inventory, chat, …
 *  - in menus (cursor visible): the finger is the mouse (tap = click, long press = right click,
 *    two fingers = scroll).
 * A connected mouse is the game's mouse (buttons, wheel; captured while in a world so it turns
 * the view without leaving the screen), and a hardware keyboard goes straight to the game
 * ([GameActivity.dispatchKeyEvent]).
 */
class TouchControls(context: Context) : View(context) {
    private class Button(val label: String, val key: Int, val toggle: Boolean = false, val action: (() -> Unit)? = null) {
        val rect = RectF()
        var down = false
        var pointer = -1
    }

    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 255, 255) }
    private val pressed = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(140, 120, 190, 255) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13 * density
        textAlign = Paint.Align.CENTER
    }

    private val gameButtons = listOf(
        Button("Jump", Keys.SPACE),
        Button("Sneak", Keys.LEFT_SHIFT, toggle = true),
        Button("Inv", Keys.E),
        Button("Drop", Keys.Q),
        Button("Chat", Keys.T),
        Button("View", Keys.F5),
        Button("◀", -1) { scroll(1.0) },
        Button("▶", -1) { scroll(-1.0) },
    )
    private val alwaysButtons = listOf(
        Button("Esc", Keys.ESCAPE),
        Button("⌨", -1) { toggleKeyboard() },
    )

    // Movement stick
    private val stickCenter = FloatArray(2)
    private var stickRadius = 0f
    private var stickPointer = -1
    private var stickKnob = FloatArray(2)
    private val held = mutableSetOf<Int>()

    // Look / mouse pointer
    private var lookPointer = -1
    private var lookLast = FloatArray(2)
    private var lookStart = FloatArray(2)
    private var lookDownAt = 0L
    private var lookMoved = false
    private var attacking = false
    private var guiRightClickSent = false
    private var twoFingerY = Float.NaN

    private val sensitivity = 1.6

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        postInvalidateOnAnimation()
    }

    private fun inGame() = GameBridge.nativeCursorMode() != GameBridge.CURSOR_NORMAL

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val size = 54 * density
        val gap = 8 * density
        stickRadius = 70 * density
        stickCenter[0] = stickRadius + 28 * density
        stickCenter[1] = h - stickRadius - 28 * density
        stickKnob = stickCenter.clone()
        // Right column, bottom up: Jump big, then the rest in two columns.
        gameButtons[0].rect.set(w - size * 1.6f - gap, h - size * 1.6f - gap, w - gap, h - gap)
        var i = 0
        for (b in gameButtons.drop(1)) {
            val col = i % 2
            val row = i / 2
            val right = w - gap - col * (size + gap)
            val bottom = h - size * 1.6f - 2 * gap - row * (size + gap)
            b.rect.set(right - size, bottom - size, right, bottom)
            i++
        }
        alwaysButtons[0].rect.set(gap, gap, gap + size, gap + size * 0.8f)
        alwaysButtons[1].rect.set(gap * 2 + size, gap, gap * 2 + size * 2, gap + size * 0.8f)
    }

    override fun onDraw(canvas: Canvas) {
        val game = inGame()
        if (game) {
            canvas.drawCircle(stickCenter[0], stickCenter[1], stickRadius, fill)
            canvas.drawCircle(stickKnob[0], stickKnob[1], stickRadius * 0.4f, if (stickPointer >= 0) pressed else fill)
            for (b in gameButtons) drawButton(canvas, b)
        }
        for (b in alwaysButtons) drawButton(canvas, b)
        followCapture()
        postInvalidateDelayed(100) // follow the game's menu/world switches
    }

    private fun drawButton(canvas: Canvas, b: Button) {
        val r = 10 * density
        canvas.drawRoundRect(b.rect, r, r, if (b.down) pressed else fill)
        canvas.drawText(b.label, b.rect.centerX(), b.rect.centerY() + text.textSize / 3, text)
    }

    private fun buttons(): List<Button> = if (inGame()) gameButtons + alwaysButtons else alwaysButtons

    // ---- A connected mouse ------------------------------------------------------------------
    private var mouseButtons = 0
    private var mouseSeen = false
    private var captured = false

    private fun isMouse(e: MotionEvent) =
        e.isFromSource(InputDevice.SOURCE_MOUSE) || e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

    /** Android's button bits to GLFW's left, right and middle. */
    private fun mouseButtonsChanged(state: Int) {
        val map = listOf(MotionEvent.BUTTON_PRIMARY to 0, MotionEvent.BUTTON_SECONDARY to 1, MotionEvent.BUTTON_TERTIARY to 2)
        for ((bit, button) in map) {
            val was = mouseButtons and bit != 0
            val now = state and bit != 0
            if (was != now) GameBridge.nativeButton(button, if (now) GameBridge.PRESS else GameBridge.RELEASE, 0)
        }
        mouseButtons = state
    }

    private fun mouse(e: MotionEvent, relative: Boolean): Boolean {
        mouseSeen = true
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL ->
                GameBridge.nativeScroll(e.getAxisValue(MotionEvent.AXIS_HSCROLL).toDouble(), e.getAxisValue(MotionEvent.AXIS_VSCROLL).toDouble())
            MotionEvent.ACTION_CANCEL -> mouseButtonsChanged(0)
            else -> {
                if (relative) {
                    if (e.x != 0f || e.y != 0f) GameBridge.nativeCursorDelta(e.x.toDouble(), e.y.toDouble())
                } else {
                    GameBridge.nativeCursor(e.x.toDouble(), e.y.toDouble())
                }
                mouseButtonsChanged(e.buttonState)
            }
        }
        followCapture()
        return true
    }

    /** In a world the mouse is captured (relative movement, no pointer); in menus it is free. */
    private fun followCapture() {
        if (!mouseSeen) return
        val want = inGame() && hasWindowFocus()
        if (want == captured) return
        if (want) requestPointerCapture() else releasePointerCapture()
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        captured = hasCapture
    }

    override fun onCapturedPointerEvent(e: MotionEvent): Boolean = mouse(e, relative = true)

    override fun onGenericMotionEvent(e: MotionEvent): Boolean =
        if (isMouse(e)) mouse(e, relative = false) else super.onGenericMotionEvent(e)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (isMouse(e)) return mouse(e, relative = false)
        val idx = e.actionIndex
        val id = e.getPointerId(idx)
        val x = e.getX(idx)
        val y = e.getY(idx)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> down(id, x, y, e)
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) move(e.getPointerId(i), e.getX(i), e.getY(i), e)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> up(id, x, y)
            MotionEvent.ACTION_CANCEL -> for (i in 0 until e.pointerCount) up(e.getPointerId(i), e.getX(i), e.getY(i))
        }
        invalidate()
        return true
    }

    private fun down(id: Int, x: Float, y: Float, e: MotionEvent) {
        buttons().firstOrNull { it.rect.contains(x, y) }?.let { b ->
            b.pointer = id
            if (b.action != null) { b.action.invoke(); b.down = true; return }
            if (b.toggle) {
                b.down = !b.down
                GameBridge.nativeKey(b.key, b.key, if (b.down) GameBridge.PRESS else GameBridge.RELEASE, 0)
            } else {
                b.down = true
                GameBridge.nativeKey(b.key, b.key, GameBridge.PRESS, 0)
            }
            return
        }
        val game = inGame()
        if (game && hypot(x - stickCenter[0], y - stickCenter[1]) < stickRadius * 1.3f && stickPointer < 0) {
            stickPointer = id
            moveStick(x, y)
            return
        }
        if (!game && e.pointerCount == 2) {
            twoFingerY = (e.getY(0) + e.getY(1)) / 2
            return
        }
        if (lookPointer < 0) {
            lookPointer = id
            lookLast = floatArrayOf(x, y)
            lookStart = floatArrayOf(x, y)
            lookDownAt = SystemClock.uptimeMillis()
            lookMoved = false
            guiRightClickSent = false
            if (!game) GameBridge.nativeCursor(x.toDouble(), y.toDouble())
            postDelayed({ longPress(id) }, LONG_PRESS_MS)
        }
    }

    private fun longPress(id: Int) {
        if (lookPointer != id || lookMoved) return
        if (inGame()) {
            attacking = true
            GameBridge.nativeButton(0, GameBridge.PRESS, 0) // hold to break
        } else {
            guiRightClickSent = true
            GameBridge.nativeButton(1, GameBridge.PRESS, 0)
            GameBridge.nativeButton(1, GameBridge.RELEASE, 0)
        }
    }

    private fun move(id: Int, x: Float, y: Float, e: MotionEvent) {
        if (id == stickPointer) { moveStick(x, y); return }
        if (!twoFingerY.isNaN() && e.pointerCount == 2) {
            val ny = (e.getY(0) + e.getY(1)) / 2
            val dy = ny - twoFingerY
            if (abs(dy) > 24 * density) { scroll(if (dy > 0) 1.0 else -1.0); twoFingerY = ny }
            return
        }
        if (id != lookPointer) return
        if (hypot(x - lookStart[0], y - lookStart[1]) > 12 * density) lookMoved = true
        if (inGame()) {
            GameBridge.nativeCursorDelta((x - lookLast[0]) * sensitivity, (y - lookLast[1]) * sensitivity)
        } else {
            GameBridge.nativeCursor(x.toDouble(), y.toDouble())
        }
        lookLast = floatArrayOf(x, y)
    }

    private fun up(id: Int, x: Float, y: Float) {
        buttons().firstOrNull { it.pointer == id }?.let { b ->
            b.pointer = -1
            if (b.action != null) { b.down = false; return }
            if (!b.toggle) {
                b.down = false
                GameBridge.nativeKey(b.key, b.key, GameBridge.RELEASE, 0)
            }
            return
        }
        if (id == stickPointer) {
            stickPointer = -1
            stickKnob = stickCenter.clone()
            setMovement(emptySet())
            return
        }
        twoFingerY = Float.NaN
        if (id != lookPointer) return
        lookPointer = -1
        val quick = SystemClock.uptimeMillis() - lookDownAt < LONG_PRESS_MS
        if (inGame()) {
            if (attacking) {
                attacking = false
                GameBridge.nativeButton(0, GameBridge.RELEASE, 0)
            } else if (quick && !lookMoved) {
                GameBridge.nativeButton(1, GameBridge.PRESS, 0) // tap to use/place
                GameBridge.nativeButton(1, GameBridge.RELEASE, 0)
            }
        } else if (!guiRightClickSent && !lookMoved) {
            GameBridge.nativeCursor(x.toDouble(), y.toDouble())
            GameBridge.nativeButton(0, GameBridge.PRESS, 0)
            GameBridge.nativeButton(0, GameBridge.RELEASE, 0)
        }
    }

    private fun moveStick(x: Float, y: Float) {
        var dx = x - stickCenter[0]
        var dy = y - stickCenter[1]
        val len = hypot(dx, dy)
        if (len > stickRadius) { dx = dx / len * stickRadius; dy = dy / len * stickRadius }
        stickKnob = floatArrayOf(stickCenter[0] + dx, stickCenter[1] + dy)
        val dead = stickRadius * 0.25f
        val want = mutableSetOf<Int>()
        if (dy < -dead) want += Keys.W
        if (dy > dead) want += Keys.S
        if (dx < -dead) want += Keys.A
        if (dx > dead) want += Keys.D
        setMovement(want)
    }

    private fun setMovement(want: Set<Int>) {
        for (k in held - want) GameBridge.nativeKey(k, k, GameBridge.RELEASE, 0)
        for (k in want - held) GameBridge.nativeKey(k, k, GameBridge.PRESS, 0)
        held.clear()
        held.addAll(want)
    }

    private fun scroll(dy: Double) = GameBridge.nativeScroll(0.0, dy)

    // ---- Soft keyboard: committed text becomes GLFW char events ----------------------------
    private var keyboardShown = false

    private fun toggleKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        keyboardShown = !keyboardShown
        if (keyboardShown) { requestFocus(); imm.showSoftInput(this, 0) } else imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_DONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(t: CharSequence, newCursorPosition: Int): Boolean {
                t.codePoints().forEach { GameBridge.nativeChar(it, 0) }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(1)) { tapKey(Keys.BACKSPACE) }
                return true
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                tapKey(Keys.ENTER)
                return true
            }
        }
    }

    private fun tapKey(key: Int) {
        GameBridge.nativeKey(key, key, GameBridge.PRESS, 0)
        GameBridge.nativeKey(key, key, GameBridge.RELEASE, 0)
    }

    companion object {
        const val LONG_PRESS_MS = 300L
    }
}
