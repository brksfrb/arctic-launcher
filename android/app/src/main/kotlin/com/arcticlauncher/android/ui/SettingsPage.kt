package com.arcticlauncher.android.ui

import android.content.Context
import android.os.Build
import android.widget.Switch
import com.arcticlauncher.android.BuildConfig
import com.arcticlauncher.android.Launcher
import com.arcticlauncher.android.update.UpdateUi
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.grow

/** Settings the Android app adds: renderer, render scale, the OpenGL override; and device info. */
class SettingsPage(context: Context, launcher: Launcher, version: String) :
    Page(context, T.t("nav.settings"), T.t("android.settings_subtitle")) {

    private val prefs = context.getSharedPreferences("arctic", Context.MODE_PRIVATE)

    init {
        val drivers = listOf("zink" to T.t("android.renderer_zink"), "softpipe" to T.t("android.renderer_software"))
        val scales = listOf(0.5f, 0.75f, 1f)

        val graphics = Theme.card(context)
        graphics.add(Theme.caption(context, T.t("android.renderer")).apply { setPadding(0, 0, 0, Theme.dp(6)) })
        graphics.add(Picker(context) { prefs.edit().putString(Launcher.PREF_DRIVER, drivers[it].first).apply() }.apply {
            set(drivers.map { it.second }, drivers.indexOfFirst { it.first == prefs.getString(Launcher.PREF_DRIVER, "zink") })
        })
        graphics.add(Theme.muted(context, T.t("android.renderer_hint"), 13f), top = 6)

        graphics.add(Theme.caption(context, T.t("android.render_scale")))
        val scale = prefs.getFloat(Launcher.PREF_SCALE, 0.75f)
        graphics.add(Picker(context) { prefs.edit().putFloat(Launcher.PREF_SCALE, scales[it]).apply() }.apply {
            set(scales.map { "${(it * 100).toInt()}%" }, scales.indexOfFirst { it == scale }.coerceAtLeast(0))
        })
        graphics.add(Theme.muted(context, T.t("android.render_scale_hint"), 13f), top = 6)

        val force = Switch(context).apply {
            isChecked = prefs.getBoolean(Launcher.PREF_FORCE_GL, false)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(Launcher.PREF_FORCE_GL, on).apply() }
            minimumHeight = Theme.dp(Theme.TOUCH)
        }
        graphics.add(Theme.row(context, Theme.text(context, T.t("android.force_gl"), 16f).grow(), force), top = 14)
        graphics.add(Theme.muted(context, T.t("android.force_gl_hint"), 13f), top = 2)
        content.add(graphics)

        val memory = Theme.card(context)
        memory.add(Theme.caption(context, T.t("instances.memory")).apply { setPadding(0, 0, 0, Theme.dp(6)) })
        memory.add(Theme.text(context, T.t("android.memory_auto", "mb" to launcher.maxMemoryMb(), "total" to launcher.totalMemoryMb())))
        content.add(memory, top = 14)

        val about = Theme.card(context)
        about.add(Theme.caption(context, T.t("nav.about")).apply { setPadding(0, 0, 0, Theme.dp(6)) })
        about.add(Theme.text(context, "Arctic Launcher $version"))
        about.add(Theme.muted(context, T.t("android.about_device", "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "release" to Build.VERSION.RELEASE, "sdk" to Build.VERSION.SDK_INT)), top = 4)
        content.add(about, top = 14)
        if (BuildConfig.SELF_UPDATE) UpdateUi.addCard(context, content, version)
    }
}
