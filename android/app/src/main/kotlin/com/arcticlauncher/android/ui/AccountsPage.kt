package com.arcticlauncher.android.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.arcticlauncher.android.Core
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import com.arcticlauncher.android.ui.Theme.grow
import org.json.JSONObject

/**
 * Accounts: who plays, sign-in and removal (the desktop's Accounts tab). Microsoft sign-in is
 * the device-code flow, the same as desktop: it needs only a browser, on this device or any
 * other, so it works without Google services (Huawei).
 */
class AccountsPage(context: Context, private val changed: () -> Unit) :
    Page(context, T.t("accounts.accounts"), T.t("android.accounts_subtitle")) {

    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val offlineCard = Theme.card(context)
    private val offlineName = field(context, T.t("android.offline_name"))
    private val status = Theme.muted(context, "")

    init {
        content.add(Theme.primaryButton(context, T.t("android.sign_in_microsoft")) { signIn() }, fullWidth = false)
        content.add(status, top = 8)
        content.add(list, top = 14)
        offlineCard.add(Theme.caption(context, T.t("accounts.offline")).apply { setPadding(0, 0, 0, dp(6)) })
        offlineCard.add(Theme.muted(context, T.t("android.offline_hint"), 13f))
        offlineCard.add(Theme.row(context, offlineName.grow(), Theme.button(context, T.t("common.add")) { addOffline() }), top = 10)
        offlineCard.visibility = View.GONE
        content.add(offlineCard, top = 18)
    }

    override fun refresh() {
        Tasks.run({ Core.call("accounts") }) { r -> r.onSuccess { show(it) }.onFailure { status.text = Tasks.message(it) } }
    }

    private fun show(reply: JSONObject) {
        list.removeAllViews()
        val arr = reply.getJSONArray("accounts")
        if (arr.length() == 0) list.add(Theme.muted(context, T.t("android.no_account")))
        for (i in 0 until arr.length()) {
            val a = arr.getJSONObject(i)
            val id = a.getString("id")
            val active = a.getBoolean("active")
            val card = Theme.card(context)
            val names = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            names.add(Theme.text(context, a.getString("name"), 18f, bold = true))
            names.add(Theme.muted(context, a.getString("kind")))
            val use = if (active) {
                Theme.text(context, T.t("android.in_use"), 14f, Theme.ACCENT, bold = true).apply {
                    gravity = Gravity.CENTER
                    minHeight = dp(Theme.TOUCH)
                }
            } else {
                Theme.button(context, T.t("android.use")) { call("account_select", id) }
            }
            val remove = Theme.dangerButton(context, T.t("common.remove")) {
                confirm(context, T.t("accounts.remove_account") + ": " + a.getString("name"), T.t("common.remove")) {
                    call("account_remove", id)
                }
            }
            card.add(Theme.row(context, names.grow(), use, remove))
            list.add(card, top = if (i == 0) 0 else 10)
        }
        offlineCard.visibility = if (reply.optBoolean("offlineAllowed")) View.VISIBLE else View.GONE
    }

    private fun call(method: String, id: String) {
        Tasks.run({ Core.call(method, JSONObject().put("id", id)) }) { r ->
            r.onSuccess { show(it); changed() }.onFailure { toast(context, Tasks.message(it)) }
        }
    }

    private fun addOffline() {
        val name = offlineName.text.toString().trim()
        if (name.isEmpty()) return
        Tasks.run({ Core.call("add_offline", JSONObject().put("name", name)) }) { r ->
            r.onSuccess { offlineName.setText(""); refresh(); changed() }.onFailure { toast(context, Tasks.message(it)) }
        }
    }

    private fun signIn() {
        status.text = T.t("common.loading")
        Tasks.run({ Core.call("msa_start") }) { r ->
            status.text = ""
            r.onSuccess { showCode(it) }.onFailure { status.text = Tasks.message(it) }
        }
    }

    /** The code and where to enter it; waits for Microsoft while it is open. */
    private fun showCode(code: JSONObject) {
        val user = code.getString("code")
        val uri = code.getString("uri")
        var finished = false
        dialog(context, T.t("android.sign_in_microsoft"), onDismiss = { if (!finished) Core.msaCancel() }) { body, close ->
            body.add(Theme.muted(context, T.t("android.enter_code", "uri" to uri)), top = 10)
            body.add(Theme.text(context, user, 34f, Theme.ACCENT, bold = true).apply {
                typeface = android.graphics.Typeface.create(Theme.mono, android.graphics.Typeface.BOLD)
                letterSpacing = 0.12f
                gravity = Gravity.CENTER
            }, top = 12)
            val waiting = Theme.muted(context, T.t("android.waiting_for_sign_in"))
            body.add(waiting, top = 12)
            body.add(Theme.row(context,
                Theme.button(context, T.t("common.copy")) { copy(user) },
                Theme.primaryButton(context, T.t("android.open_browser")) { open(uri, user, waiting) },
            ), top = 16)
            body.add(Theme.row(context, Theme.button(context, T.t("common.cancel")) { close() }).apply { gravity = Gravity.END }, top = 12)
            copy(user)
            Tasks.run({ Core.call("msa_finish") }) { r ->
                finished = true
                r.onSuccess {
                    close()
                    toast(context, T.t("accounts.playing_as", "username" to it.getString("name")))
                    refresh()
                    changed()
                }.onFailure { waiting.text = Tasks.message(it); waiting.setTextColor(Theme.ERROR) }
            }
        }
    }

    private fun copy(text: String) {
        val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText("code", text))
    }

    private fun open(uri: String, code: String, note: android.widget.TextView) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$uri?otc=$code")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            note.text = T.t("android.no_browser", "uri" to uri)
        }
    }
}
