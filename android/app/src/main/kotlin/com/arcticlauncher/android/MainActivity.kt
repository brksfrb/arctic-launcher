package com.arcticlauncher.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.arcticlauncher.android.update.UpdateUi
import com.arcticlauncher.android.ui.AccountsPage
import com.arcticlauncher.android.ui.DiscoverPage
import com.arcticlauncher.android.ui.IconView
import com.arcticlauncher.android.ui.InstancesPage
import com.arcticlauncher.android.ui.LogsPage
import com.arcticlauncher.android.ui.Page
import com.arcticlauncher.android.ui.PlayPage
import com.arcticlauncher.android.ui.SettingsPage
import com.arcticlauncher.android.ui.SnowflakeView
import com.arcticlauncher.android.ui.T
import com.arcticlauncher.android.ui.Tasks
import com.arcticlauncher.android.ui.Theme
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import com.arcticlauncher.android.ui.toast
import java.io.File

/**
 * The launcher: the desktop's sidebar and pages (Play, Instances, Discover, Accounts, Logs, Settings) in
 * the same look, over arctic-core. On a narrow screen the sidebar becomes a bottom bar.
 */
class MainActivity : Activity() {
    private lateinit var launcher: Launcher
    private lateinit var host: FrameLayout
    private val pages = LinkedHashMap<String, View>()
    private val tabs = HashMap<String, Pair<View, IconView>>()
    private var currentTab = ""
    private var ready = false
    private var pendingSave: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appLogs().mkdirs()
        recordCrashes()
        Theme.init(this)
        T.load(this)
        launcher = Launcher(this)
        window.statusBarColor = Theme.BG
        window.navigationBarColor = Theme.BG

        val loading = FrameLayout(this).apply {
            background = Theme.backdrop()
            addView(SnowflakeView(this@MainActivity), FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        }
        setContentView(loading)
        Tasks.run({ Core.init(applicationContext, File(filesDir, "arctic").path).let { Core.json(it) } }) { r ->
            r.onSuccess {
                ready = true
                build(it.optString("version"), savedInstanceState?.getString(STATE_TAB) ?: "play")
                launcher.checkLastGame()
                if (BuildConfig.SELF_UPDATE) UpdateUi.checkOnLaunch(this)
            }.onFailure {
                loading.addView(Theme.text(this, T.t("common.error") + ":\n" + Tasks.message(it), 16f, Theme.ERROR).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(24), dp(140), dp(24), 0)
                }, FrameLayout.LayoutParams(-1, -1))
            }
        }
    }

    private fun build(version: String, tab: String) {
        val wide = resources.configuration.screenWidthDp >= 600
        host = FrameLayout(this)
        val logs = LogsPage(this, listOf(appLogs().path)) { name, path -> saveAs(name, path) }
        pages["play"] = PlayPage(this, launcher) { go(it) }
        pages["instances"] = InstancesPage(this, launcher.maxMemoryMb()) { go("play") }
        pages["discover"] = DiscoverPage(this, launcher) { go(it) }
        pages["accounts"] = AccountsPage(this) { (pages["play"] as Page).refresh() }
        pages["logs"] = logs
        pages["settings"] = SettingsPage(this, launcher, version)

        val nav = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            background = android.graphics.drawable.ColorDrawable(Theme.NAV_FILL)
            setPadding(dp(if (wide) 10 else 2), dp(if (wide) 16 else 4), dp(if (wide) 10 else 2), dp(if (wide) 16 else 4))
        }
        if (wide) {
            val brand = Theme.row(this,
                SnowflakeView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)) },
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    add(Theme.text(this@MainActivity, "Arctic", 22f))
                    add(Theme.muted(this@MainActivity, "LAUNCHER", 10f).apply { letterSpacing = 0.1f })
                })
            nav.add(brand.apply { setPadding(dp(6), 0, 0, dp(18)) })
        }
        val items = listOf(
            Triple("play", IconView.Kind.PLAY, "nav.play"),
            Triple("instances", IconView.Kind.INSTANCES, "nav.instances"),
            Triple("discover", IconView.Kind.DISCOVER, "android.nav_discover"),
            Triple("accounts", IconView.Kind.ACCOUNTS, "nav.accounts"),
            Triple("logs", IconView.Kind.LOGS, "nav.logs"),
            Triple("settings", IconView.Kind.SETTINGS, "nav.settings"),
        )
        for ((key, kind, label) in items) {
            val icon = IconView(this, kind)
            val item = LinearLayout(this).apply {
                orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity = if (wide) Gravity.CENTER_VERTICAL else Gravity.CENTER
                minimumHeight = dp(Theme.TOUCH)
                setPadding(dp(if (wide) 12 else 2), dp(4), dp(if (wide) 12 else 2), dp(4))
                isClickable = true
                setOnClickListener { go(key) }
                addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)))
                addView(TextView(this@MainActivity).apply {
                    text = T.t(label)
                    textSize = if (wide) 16f else 11f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = Theme.sans
                    setTextColor(Theme.TEXT)
                    if (wide) setPadding(dp(14), 0, 0, 0)
                })
            }
            val lp = if (wide) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(4) }
            } else {
                LinearLayout.LayoutParams(0, dp(60), 1f)
            }
            nav.addView(item, lp)
            tabs[key] = item to icon
        }

        val root = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            background = Theme.backdrop()
        }
        if (wide) {
            root.addView(nav, LinearLayout.LayoutParams(dp(210), ViewGroup.LayoutParams.MATCH_PARENT))
            root.addView(host, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            root.addView(host, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            root.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)
        go(tab)
    }

    private fun go(key: String) {
        val page = pages[key] ?: return
        if (key == "logs" && currentTab != "logs") (page as LogsPage).open(launcher.problemLog())
        currentTab = key
        host.removeAllViews()
        host.addView(page, FrameLayout.LayoutParams(-1, -1))
        for ((k, tab) in tabs) {
            val on = k == key
            tab.first.background = if (on) Theme.rounded(0x3338bdf8, 10) else null
            tab.second.color = if (on) Theme.ACCENT else Theme.MUTED
        }
        refresh(page)
    }

    private fun refresh(page: View) {
        when (page) {
            is Page -> page.refresh()
            is LogsPage -> page.refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!ready) return
        if (BuildConfig.SELF_UPDATE) UpdateUi.onResume(this)
        launcher.checkLastGame()
        pages[currentTab]?.let { refresh(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TAB, currentTab)
    }

    /** The system's "save as" (works without any store or file app of Google's). */
    private fun saveAs(name: String, path: String) {
        pendingSave = path
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TITLE, if (name.endsWith(".txt") || name.endsWith(".log")) name else "$name.txt")
        try {
            startActivityForResult(intent, REQUEST_SAVE)
        } catch (e: Exception) {
            toast(this, Tasks.message(e))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val from = pendingSave
        val to = data?.data
        if (requestCode != REQUEST_SAVE || resultCode != RESULT_OK || from == null || to == null) return
        pendingSave = null
        Tasks.run({
            contentResolver.openOutputStream(to)!!.use { out -> File(from).inputStream().use { it.copyTo(out) } }
        }) { r -> toast(this, r.fold({ T.t("android.saved") }, { Tasks.message(it) })) }
    }

    private fun appLogs() = File(filesDir, "app-logs")

    /** A crash of the launcher itself is kept for the Logs tab. */
    private fun recordCrashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                File(appLogs(), "launcher-crash.txt").writeText(
                    "${java.util.Date()} ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} API ${android.os.Build.VERSION.SDK_INT}\n" +
                        "thread ${thread.name}\n" + android.util.Log.getStackTraceString(e))
            }
            previous?.uncaughtException(thread, e)
        }
    }

    companion object {
        private const val REQUEST_SAVE = 41
        private const val STATE_TAB = "tab"
    }
}
