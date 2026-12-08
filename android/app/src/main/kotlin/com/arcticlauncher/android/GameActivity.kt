package com.arcticlauncher.android

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import java.io.File

/**
 * Runs the game (in the :game process). The surface goes to our GLFW (or SDL3, for Minecraft
 * 26.3 and newer); the JVM starts on the first surface. Touch controls and hardware keys become
 * its events.
 */
class GameActivity : Activity(), SurfaceHolder.Callback {
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android is bringing this screen back after its process ended (the game exited or was
        // killed while in the background). Don't start the game a second time by surprise:
        // return to the launcher, which shows how it ended.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val surface = SurfaceView(this)
        surface.holder.addCallback(this)
        val root = FrameLayout(this)
        root.addView(surface)
        root.addView(TouchControls(this))
        setContentView(root)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            // Android 10 (API 29) has no WindowInsetsController: immersive flags instead.
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        try {
            loadRuntime()
        } catch (e: Throwable) {
            // Nothing of the game ran yet: put the reason where the Logs tab shows it.
            val log = intent.getStringExtra(EXTRA_LOG)!!
            runCatching {
                File(log).appendText("[ArcticRuntime] the game runtime couldn't be loaded: ${android.util.Log.getStackTraceString(e)}\n")
                File("$log.exit").writeText("2\n")
            }
            finish()
        }
    }

    /** Load Mesa and the game's window library (our GLFW, or SDL3) by path before the game asks for them (see arctic_runtime.c). */
    private fun loadRuntime() {
        val rt = File(intent.getStringExtra(EXTRA_RUNTIME)!!)
        val mesa = File(rt, "mesa")
        for (lib in listOf("libgallium-26.3.1.so", "libEGL_mesa.so")) {
            check(GameBridge.nativePreload(File(mesa, lib).path) == 0) { "can't load $lib" }
        }
        check(GameBridge.nativeLoadWindow(File(rt, "natives/libglfw.so").path, intent.getStringExtra(EXTRA_LAUNCH)!!) == 0) {
            "can't load the game's window library (GLFW or SDL3)"
        }
        GameBridge.nativeSetScale(intent.getFloatExtra(EXTRA_SCALE, 0.5f))
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (isFinishing) return
        GameBridge.nativeSetSurface(holder.surface, width, height)
        if (!started) {
            started = true
            val rc = GameBridge.nativeStart(intent.getStringExtra(EXTRA_LAUNCH)!!, intent.getStringExtra(EXTRA_LOG)!!)
            if (rc != 0) {
                // The launch file couldn't be read; the launcher shows it as a failed game.
                java.io.File(intent.getStringExtra(EXTRA_LOG)!! + ".exit").writeText("1\n")
                finish()
            }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        GameBridge.nativeSetSurface(null, 0, 0)
    }

    override fun onResume() {
        super.onResume()
        GameBridge.nativeFocus(true)
    }

    override fun onPause() {
        super.onPause()
        GameBridge.nativeFocus(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        // Leaving the activity ends the game like closing its window would.
        if (isFinishing && started) GameBridge.nativeClose()
    }

    @Deprecated("Back opens the game's menu (Esc).")
    override fun onBackPressed() {
        GameBridge.nativeKey(Keys.ESCAPE, Keys.ESCAPE, GameBridge.PRESS, 0)
        GameBridge.nativeKey(Keys.ESCAPE, Keys.ESCAPE, GameBridge.RELEASE, 0)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = Keys.glfw(event.keyCode)
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (key < 0) return super.dispatchKeyEvent(event)
        val mods = Keys.mods(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                GameBridge.nativeKey(key, key, if (event.repeatCount > 0) 2 else GameBridge.PRESS, mods)
                val ch = event.unicodeChar
                if (ch > 0 && !event.isCtrlPressed) GameBridge.nativeChar(ch, mods)
            }
            KeyEvent.ACTION_UP -> GameBridge.nativeKey(key, key, GameBridge.RELEASE, mods)
        }
        return true
    }

    companion object {
        const val EXTRA_LAUNCH = "launch"
        const val EXTRA_LOG = "log"
        const val EXTRA_RUNTIME = "runtime"
        const val EXTRA_SCALE = "scale"
    }
}
