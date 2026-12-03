package com.arcticlauncher.android.ui

import android.content.Context
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.arcticlauncher.android.Core
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import com.arcticlauncher.android.ui.Theme.grow
import org.json.JSONObject

/** Instances: the built-in Arctic instance and the player's own (the desktop's Instances tab). */
class InstancesPage(context: Context, private val play: (String) -> Unit) :
    Page(context, T.t("instances.instances"), T.t("android.instances_subtitle")) {

    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val status = Theme.muted(context, "")
    private var releases: List<String> = emptyList()

    init {
        content.add(Theme.primaryButton(context, "+ " + T.t("instances.new_instance")) { create() }, fullWidth = false)
        content.add(status, top = 8)
        content.add(list, top = 14)
    }

    override fun refresh() {
        Tasks.run({ Core.call("instances") }) { r -> r.onSuccess { show(it) }.onFailure { status.text = Tasks.message(it) } }
        Tasks.run({ runCatching { Core.call("versions") }.getOrElse { Core.call("versions", JSONObject().put("cached", true)) } }) { r ->
            r.onSuccess { v -> val a = v.getJSONArray("releases"); releases = (0 until a.length()).map { a.getString(it) } }
        }
    }

    private fun show(reply: JSONObject) {
        list.removeAllViews()
        val arr = reply.getJSONArray("instances")
        for (i in 0 until arr.length()) {
            val inst = arr.getJSONObject(i)
            val id = inst.getString("id")
            val builtin = inst.optBoolean("builtin")
            val version = inst.optString("version").takeIf { it.isNotEmpty() && it != "null" }
            val card = Theme.card(context)
            val icon = FrameLayout(context).apply {
                background = Theme.rounded(Theme.SURFACE, 10, Theme.CARD_STROKE)
                if (builtin) addView(SnowflakeView(context), FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
                else addView(Theme.text(context, inst.getString("name").take(1).uppercase(), 20f, Theme.ACCENT, bold = true).apply {
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(-1, -1))
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            }
            val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val title = inst.getString("name") + if (inst.optBoolean("selected")) "  ●" else ""
            names.add(Theme.text(context, title, 18f, bold = true))
            val kind = if (builtin) T.t("play.default_instance") else inst.getString("kind")
            names.add(Theme.muted(context, listOfNotNull(kind, version?.let { T.t("instances.minecraft", "game" to it) }).joinToString(" · ")))
            if (!inst.optBoolean("supported", true)) {
                names.add(Theme.text(context, T.t("android.cant_run_version", "version" to version.orEmpty()), 13f, Theme.WARN))
            }
            val buttons = mutableListOf<android.view.View>(icon, names.grow(),
                Theme.button(context, T.t("play.play")) { select(id) { play(id) } })
            if (!builtin) {
                buttons += Theme.dangerButton(context, T.t("common.delete")) {
                    confirm(context, T.t("android.delete_instance", "name" to inst.getString("name")), T.t("instances.delete_for_good")) {
                        Tasks.run({ Core.call("instance_remove", JSONObject().put("id", id)) }) { r ->
                            r.onSuccess { show(it) }.onFailure { toast(context, T.t("instances.could_not_remove_instance") + ": " + Tasks.message(it)) }
                        }
                    }
                }
            }
            card.add(Theme.row(context, *buttons.toTypedArray(), gap = 12))
            list.add(card, top = if (i == 0) 0 else 10)
        }
    }

    private fun select(id: String, then: () -> Unit) {
        Tasks.run({ Core.call("select", JSONObject().put("instance", id)) }) { r ->
            r.onSuccess { then() }.onFailure { toast(context, Tasks.message(it)) }
        }
    }

    private fun create() {
        if (releases.isEmpty()) {
            toast(context, T.t("instances.loading_versions"))
            refresh()
            return
        }
        val loaders = listOf("fabric" to T.t("android.loader_fabric"), "vanilla" to "Vanilla")
        dialog(context, T.t("instances.new_instance")) { body, close ->
            val name = field(context, T.t("instances.name"))
            var version = 0
            var loader = 0
            body.add(Theme.caption(context, T.t("instances.name")))
            body.add(name)
            body.add(Theme.caption(context, T.t("instances.minecraft_version")))
            body.add(Picker(context) { version = it }.apply { set(releases, 0) })
            body.add(Theme.caption(context, T.t("instances.mod_loader")))
            body.add(Picker(context) { loader = it }.apply { set(loaders.map { it.second }, 0) })
            body.add(Theme.muted(context, T.t("android.only_new_versions"), 13f), top = 10)
            val create = Theme.primaryButton(context, T.t("instances.create_instance")) {}
            create.setOnClickListener {
                val wanted = name.text.toString().trim().ifEmpty { "Minecraft ${releases[version]}" }
                create.isEnabled = false
                val args = JSONObject().put("name", wanted).put("version", releases[version]).put("loader", loaders[loader].first)
                Tasks.run({ Core.call("instance_create", args) }) { r ->
                    create.isEnabled = true
                    r.onSuccess { close(); show(it); toast(context, T.t("instances.created", "name" to wanted)) }
                        .onFailure { toast(context, T.t("instances.could_not_create_instance") + ": " + Tasks.message(it)) }
                }
            }
            body.add(Theme.row(context, Theme.button(context, T.t("common.cancel")) { close() }, create).apply { gravity = Gravity.END }, top = 20)
        }
    }
}
