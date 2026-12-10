package com.arcticlauncher.android.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.arcticlauncher.android.Core
import com.arcticlauncher.android.Launcher
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import com.arcticlauncher.android.ui.Theme.grow
import org.json.JSONObject

/** Play: the selected instance, its version, and the Play button (the desktop's Play tab). */
class PlayPage(context: Context, private val launcher: Launcher, private val go: (String) -> Unit) :
    Page(context, T.t("nav.play"), T.t("play.pick_an_instance_and_jump_in")) {

    private val instanceName = Theme.text(context, "", 22f, bold = true)
    private val instanceKind = Theme.muted(context, "")
    private val instances = Picker(context) { pickInstance(it) }
    private val versions = Picker(context) { pickVersion(it) }
    private val versionCaption = Theme.caption(context, T.t("play.version"))
    private val account = Theme.button(context, "") { go("accounts") }
    private val play = Theme.primaryButton(context, T.t("play.play").uppercase(), big = true) { launcher.play(selected) }
    private val status = Theme.muted(context, "", 15f)
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = android.content.res.ColorStateList.valueOf(Theme.ACCENT)
        visibility = View.GONE
    }
    private val notice = Theme.card(context)
    private val noticeText = Theme.text(context, "", 15f, Theme.WARN)

    private var list: List<JSONObject> = emptyList()
    private var releases: List<String> = emptyList()
    private var selected: String? = null
    private var hasAccount = false

    init {
        val icon = FrameLayout(context).apply {
            background = Theme.rounded(Theme.SURFACE, 12, Theme.CARD_STROKE)
            addView(SnowflakeView(context), FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        }
        val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        names.add(instanceName)
        names.add(instanceKind)
        val card = Theme.card(context)
        card.add(Theme.row(context, icon.apply { layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)) }, names.grow(), account, gap = 14))
        card.add(Theme.caption(context, T.t("play.instance")))
        card.add(instances)
        card.add(versionCaption)
        card.add(versions)
        content.add(card)

        content.add(Theme.row(context, play, status.grow(), gap = 16), top = 18)
        content.add(bar, top = 10)

        notice.visibility = View.GONE
        notice.add(noticeText)
        notice.add(Theme.button(context, T.t("play.view_its_log")) { go("logs") }, top = 10, fullWidth = false)
        content.add(notice, top = 18)
        content.add(Theme.muted(context, T.t("android.only_new_versions") + " " + T.t("android.touch_hint"), 13f), top = 18)

        launcher.onState = { render() }
    }

    override fun refresh() {
        Tasks.run({
            Triple(Core.call("instances"), Core.call("accounts"), Core.call("versions", JSONObject().put("cached", true)))
        }) { r ->
            r.onSuccess { (i, a, v) -> show(i, a, v) }.onFailure { status.text = Tasks.message(it) }
        }
        // Mojang's current list, when it can be reached.
        Tasks.run({ Core.call("versions") }) { r -> r.onSuccess { showVersions(it) } }
    }

    private fun show(i: JSONObject, a: JSONObject, v: JSONObject) {
        val arr = i.getJSONArray("instances")
        list = (0 until arr.length()).map { arr.getJSONObject(it) }
        selected = i.getString("selected")
        val accounts = a.getJSONArray("accounts")
        val active = (0 until accounts.length()).map { accounts.getJSONObject(it) }.firstOrNull { it.getBoolean("active") }
        hasAccount = active != null
        account.text = active?.getString("name") ?: T.t("play.add_account")
        showVersions(v)
    }

    private fun showVersions(v: JSONObject) {
        val arr = v.getJSONArray("releases")
        if (arr.length() > 0 || releases.isEmpty()) releases = (0 until arr.length()).map { arr.getString(it) }
        render()
    }

    private fun current(): JSONObject? = list.firstOrNull { it.getString("id") == selected }

    private fun render() {
        val now = current()
        instances.set(list.map { it.getString("name") }, list.indexOfFirst { it.getString("id") == selected })
        instanceName.text = now?.getString("name") ?: ""
        val builtin = now?.optBoolean("builtin") == true
        val version = now?.optString("version").orEmpty().ifEmpty { releases.firstOrNull().orEmpty() }
        instanceKind.text = when {
            now == null -> ""
            builtin -> T.t("play.default_instance")
            else -> T.t("instances.minecraft_2", "label" to now.getString("kind"), "loader" to "", "game" to version).replace("  ", " ")
        }
        // Only the Arctic instance follows a version picked here; the others have their own.
        versionCaption.visibility = if (builtin) View.VISIBLE else View.GONE
        versions.visibility = versionCaption.visibility
        versions.set(releases, releases.indexOf(version).coerceAtLeast(0))

        val busy = launcher.busy
        val supported = now?.optBoolean("supported", true) != false
        play.isEnabled = !busy && hasAccount && supported && now != null
        play.alpha = if (play.isEnabled) 1f else 0.5f
        status.text = when {
            busy -> launcher.status
            !hasAccount -> T.t("play.add_an_account_to_play")
            !supported -> T.t("android.cant_run_version", "version" to version)
            launcher.status.isNotEmpty() -> launcher.status
            else -> T.t("android.newest_first_run")
        }
        bar.visibility = if (busy) View.VISIBLE else View.GONE
        bar.isIndeterminate = launcher.progress < 0
        if (launcher.progress >= 0) bar.progress = (launcher.progress * 1000).toInt()
        val problem = launcher.lastProblem
        notice.visibility = if (problem == null || busy) View.GONE else View.VISIBLE
        noticeText.text = problem.orEmpty()
    }

    private fun pickInstance(index: Int) {
        val id = list.getOrNull(index)?.getString("id") ?: return
        selected = id
        render()
        Tasks.run({ Core.call("select", JSONObject().put("instance", id)) }) { r -> r.onSuccess { refresh() } }
    }

    private fun pickVersion(index: Int) {
        val version = releases.getOrNull(index) ?: return
        Tasks.run({ Core.call("select", JSONObject().put("version", version)) }) { r ->
            r.onSuccess { i -> val arr = i.getJSONArray("instances"); list = (0 until arr.length()).map { arr.getJSONObject(it) }; render() }
        }
    }
}
