package com.arcticlauncher.android.ui

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.LinearLayout
import com.arcticlauncher.android.Core
import com.arcticlauncher.android.Launcher
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import com.arcticlauncher.android.ui.Theme.grow
import org.json.JSONObject

/**
 * Discover servers: the Arctic server's public list in a new random order each time (the
 * desktop's Discover), with search, the premium/cracked filter and sorting. A server can be
 * joined with the instance selected on the Play page, or put on that instance's server list.
 */
class DiscoverPage(context: Context, private val launcher: Launcher, private val go: (String) -> Unit) :
    Page(context, T.t("instances.discover_servers"), T.t("android.discover_subtitle")) {

    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val status = Theme.muted(context, "")
    private val search = field(context, T.t("common.search"))
    private var servers: List<JSONObject> = emptyList()
    private var access = 0
    private var sort = 0
    private var loaded = false
    /** The instance selected on the Play page: the one a server is joined with. */
    private var instance: JSONObject? = null

    init {
        val filters = listOf(T.t("android.level_all"), T.t("instances.premium"), T.t("instances.cracked"), T.t("android.partners"))
        val sorts = listOf("instances.sort.random", "instances.sort.most_players", "instances.sort.fewest_players", "instances.sort.name")
            .map { T.t(it) }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = render()
        })
        content.add(search)
        content.add(Theme.row(context,
            Picker(context) { access = it; render() }.apply { set(filters, 0) }.grow(),
            Picker(context) { sort = it; render() }.apply { set(sorts, 0) }.grow(),
            Theme.button(context, T.t("instances.surprise_me")) { surprise() },
            Theme.button(context, "⟳") { load() },
        ), top = 10)
        content.add(status, top = 10)
        content.add(list, top = 8)
    }

    override fun refresh() {
        Tasks.run({ Core.call("instances") }) { r ->
            r.onSuccess { i ->
                val arr = i.getJSONArray("instances")
                instance = (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optBoolean("selected") }
                render()
            }
        }
        if (!loaded) load()
    }

    private fun load() {
        status.text = T.t("android.loading")
        Tasks.run({ Core.call("discover") }) { r ->
            r.onSuccess {
                loaded = true
                val arr = it.getJSONArray("servers")
                servers = (0 until arr.length()).map { i -> arr.getJSONObject(i) }
                render()
            }.onFailure { status.text = T.t("android.discover_failed") + ": " + Tasks.message(it) }
        }
    }

    /** The desktop's `Access::allows`: hosted partners are on their own tab only. */
    private fun allowed(s: JSONObject): Boolean {
        val tier = s.optString("partnerTier")
        val hosted = tier == "hosted"
        val cracked = if (s.isNull("cracked")) null else s.optBoolean("cracked")
        return when (access) {
            1 -> cracked == false && !hosted
            2 -> cracked == true && !hosted
            3 -> tier.isNotEmpty()
            else -> !hosted
        }
    }

    private fun shown(): List<JSONObject> {
        val query = search.text.toString().trim().lowercase()
        val out = servers.filter { allowed(it) }.filter { s ->
            query.isEmpty() || listOf("name", "address", "description", "tags").any { s.optString(it).lowercase().contains(query) }
        }
        return when (sort) {
            1 -> out.sortedWith(compareBy({ !it.optBoolean("online") }, { -it.optInt("players") }))
            2 -> out.sortedWith(compareBy({ !it.optBoolean("online") }, { it.optInt("players") }))
            3 -> out.sortedBy { it.optString("name").lowercase() }
            else -> out
        }
    }

    private fun render(first: JSONObject? = null) {
        if (!loaded) return
        var rows = shown()
        if (first != null) rows = listOf(first) + rows.filter { it !== first }
        status.text = if (rows.isEmpty()) T.t("android.discover_none") else T.t("android.discover_count", "count" to rows.size)
        list.removeAllViews()
        // A long list of views is slow to build on a phone: the first hundred, search for more.
        for ((i, s) in rows.take(100).withIndex()) list.add(card(s), top = if (i == 0) 0 else 10)
    }

    private fun surprise() {
        val rows = shown().filter { it.optBoolean("online") }.ifEmpty { shown() }
        if (rows.isNotEmpty()) render(rows.random())
    }

    private fun card(s: JSONObject): LinearLayout {
        val name = s.optString("name")
        val address = s.optString("address")
        val card = Theme.card(context)
        val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val partner = s.optString("partner")
        names.add(Theme.text(context, name + if (partner.isNotEmpty()) "  ★" else "", 18f, bold = true))
        names.add(Theme.muted(context, address))
        val online = s.optBoolean("online")
        val players = if (online) T.t("android.players", "players" to s.optInt("players"), "max" to s.optInt("maxPlayers")) else T.t("android.server_offline")
        val right = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        right.add(Theme.text(context, players, 15f, if (online) Theme.ACCENT else Theme.MUTED, bold = true).apply { gravity = Gravity.END })
        val kind = when {
            s.isNull("cracked") -> ""
            s.optBoolean("cracked") -> T.t("instances.cracked")
            else -> T.t("instances.premium")
        }
        val facts = listOf(kind, s.optString("version")).filter { it.isNotEmpty() }.joinToString(" · ")
        if (facts.isNotEmpty()) right.add(Theme.muted(context, facts, 13f).apply { gravity = Gravity.END })
        card.add(Theme.row(context, names.grow(), right, gap = 12))
        val description = s.optString("description")
        if (description.isNotEmpty()) card.add(Theme.text(context, description, 14f).apply { maxLines = 3 }, top = 8)
        val tags = s.optJSONArray("tags")
        if (tags != null && tags.length() > 0) {
            card.add(Theme.muted(context, (0 until minOf(tags.length(), 5)).joinToString("  ") { "#" + tags.getString(it) }, 13f), top = 6)
        }
        card.add(Theme.row(context,
            Theme.primaryButton(context, T.t("instances.join")) { join(name, address) },
            Theme.button(context, T.t("social.add_to_list")) { add(name, address, quiet = false) },
        ), top = 12)
        return card
    }

    private fun add(name: String, address: String, quiet: Boolean, then: () -> Unit = {}) {
        val inst = instance ?: return toast(context, T.t("android.loading"))
        val args = JSONObject().put("instance", inst.getString("id")).put("name", name).put("address", address)
        Tasks.run({ Core.call("server_add", args) }) { r ->
            r.onSuccess {
                if (!quiet) {
                    toast(context, T.t(if (it.optBoolean("added")) "android.server_added" else "android.server_already", "name" to name, "instance" to inst.getString("name")))
                }
                then()
            }.onFailure { toast(context, Tasks.message(it)) }
        }
    }

    /** Starts the selected instance and joins the server; it also goes on that instance's list. */
    private fun join(name: String, address: String) {
        val inst = instance ?: return toast(context, T.t("android.loading"))
        if (launcher.busy) return
        if (!inst.optBoolean("supported", true)) {
            return toast(context, T.t("android.cant_run_version", "version" to inst.optString("version")))
        }
        add(name, address, quiet = true) {
            toast(context, T.t("android.joining", "name" to name, "instance" to inst.getString("name")))
            launcher.play(inst.getString("id"), address)
            go("play")
        }
    }
}
