package com.arcticlauncher.android

import android.view.Surface

/** The :game process's native side (libarctic_runtime.so): the JVM, and input/surface for the game's window library. */
object GameBridge {
    init {
        System.loadLibrary("arctic_runtime")
    }

    @JvmStatic external fun nativePreload(path: String): Int
    /** Our GLFW, or SDL3 when the launch file names it (Minecraft 26.3 and newer). */
    @JvmStatic external fun nativeLoadWindow(glfwPath: String, launchFile: String): Int
    @JvmStatic external fun nativeStart(launchFile: String, logFile: String): Int
    @JvmStatic external fun nativeSetSurface(surface: Surface?, width: Int, height: Int)
    @JvmStatic external fun nativeSetScale(scale: Float)
    @JvmStatic external fun nativeKey(key: Int, scancode: Int, action: Int, mods: Int)
    @JvmStatic external fun nativeChar(codepoint: Int, mods: Int)
    @JvmStatic external fun nativeButton(button: Int, action: Int, mods: Int)
    @JvmStatic external fun nativeCursor(x: Double, y: Double)
    @JvmStatic external fun nativeCursorDelta(dx: Double, dy: Double)
    @JvmStatic external fun nativeScroll(dx: Double, dy: Double)
    @JvmStatic external fun nativeFocus(focused: Boolean)
    @JvmStatic external fun nativeClose()
    @JvmStatic external fun nativeCursorMode(): Int

    const val PRESS = 1
    const val RELEASE = 0
    const val CURSOR_NORMAL = 0x00034001
}
