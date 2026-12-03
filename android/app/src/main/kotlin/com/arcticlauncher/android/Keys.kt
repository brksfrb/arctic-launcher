package com.arcticlauncher.android

import android.view.KeyEvent

/** Android key codes to GLFW key codes (GLFW 3 values), for hardware keyboards. */
object Keys {
    const val SPACE = 32
    const val ESCAPE = 256
    const val ENTER = 257
    const val TAB = 258
    const val BACKSPACE = 259
    const val LEFT_SHIFT = 340
    const val LEFT_CONTROL = 341
    const val W = 87
    const val A = 65
    const val S = 83
    const val D = 68
    const val E = 69
    const val Q = 81
    const val T = 84
    const val F5 = 294

    fun glfw(code: Int): Int = when (code) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 65 + (code - KeyEvent.KEYCODE_A)
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 48 + (code - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 290 + (code - KeyEvent.KEYCODE_F1)
        KeyEvent.KEYCODE_SPACE -> SPACE
        KeyEvent.KEYCODE_ESCAPE -> ESCAPE
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> ENTER
        KeyEvent.KEYCODE_TAB -> TAB
        KeyEvent.KEYCODE_DEL -> BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> 261
        KeyEvent.KEYCODE_DPAD_RIGHT -> 262
        KeyEvent.KEYCODE_DPAD_LEFT -> 263
        KeyEvent.KEYCODE_DPAD_DOWN -> 264
        KeyEvent.KEYCODE_DPAD_UP -> 265
        KeyEvent.KEYCODE_PAGE_UP -> 266
        KeyEvent.KEYCODE_PAGE_DOWN -> 267
        KeyEvent.KEYCODE_MOVE_HOME -> 268
        KeyEvent.KEYCODE_MOVE_END -> 269
        KeyEvent.KEYCODE_SHIFT_LEFT -> LEFT_SHIFT
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 344
        KeyEvent.KEYCODE_CTRL_LEFT -> LEFT_CONTROL
        KeyEvent.KEYCODE_CTRL_RIGHT -> 345
        KeyEvent.KEYCODE_ALT_LEFT -> 342
        KeyEvent.KEYCODE_ALT_RIGHT -> 346
        KeyEvent.KEYCODE_APOSTROPHE -> 39
        KeyEvent.KEYCODE_COMMA -> 44
        KeyEvent.KEYCODE_MINUS -> 45
        KeyEvent.KEYCODE_PERIOD -> 46
        KeyEvent.KEYCODE_SLASH -> 47
        KeyEvent.KEYCODE_SEMICOLON -> 59
        KeyEvent.KEYCODE_EQUALS -> 61
        KeyEvent.KEYCODE_LEFT_BRACKET -> 91
        KeyEvent.KEYCODE_BACKSLASH -> 92
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 93
        KeyEvent.KEYCODE_GRAVE -> 96
        else -> -1
    }

    fun mods(e: KeyEvent): Int =
        (if (e.isShiftPressed) 1 else 0) or (if (e.isCtrlPressed) 2 else 0) or (if (e.isAltPressed) 4 else 0)
}
