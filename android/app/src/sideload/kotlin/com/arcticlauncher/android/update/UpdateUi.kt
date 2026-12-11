package com.arcticlauncher.android.update

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView
import com.arcticlauncher.android.ui.T
import com.arcticlauncher.android.ui.Theme
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Tasks
import com.arcticlauncher.android.ui.dialog
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The sideloaded build's self-updater: finds the newest android-v* GitHub release ([UpdateConfig]),
 * downloads its APK, checks its sha256 and that it is signed by the same certificate as this app,
 * then installs it through a PackageInstaller session. Every failure is caught and shown as a short
 * message (manual check) or ignored (launch check).
 */
object UpdateUi {
    private const val ACTION_STATUS = "com.arcticlauncher.android.UPDATE_STATUS"
    private const val PREFS = "arctic"
    private const val PREF_LAST_CHECK = "update_last_check"

    @Volatile private var busy = false
    /** Set while waiting for the user to allow "Install unknown apps"; onResume continues. */
    private var resumeInstall: (() -> Unit)? = null
    @Volatile private var installSessionId: Int? = null
    private var status: TextView? = null

    private class Fail(message: String) : Exception(message)

    private fun updateDir(context: Context) = File(context.cacheDir, "update")
    private fun cleanup(context: Context) { runCatching { updateDir(context).deleteRecursively() } }

    // ---- entry points ----

    fun checkOnLaunch(activity: Activity) {
        cleanup(activity.applicationContext)
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(PREF_LAST_CHECK, 0) < UpdateConfig.CHECK_INTERVAL_MS) return
        prefs.edit().putLong(PREF_LAST_CHECK, now).apply()
        check(activity, manual = false)
    }

    fun onResume(activity: Activity) {
        val go = resumeInstall ?: return
        if (activity.packageManager.canRequestPackageInstalls()) { resumeInstall = null; go() }
    }

    fun addCard(context: Context, content: LinearLayout, version: String) {
        val card = Theme.card(context)
        card.add(Theme.caption(context, T.t("android.update_title")).apply { setPadding(0, 0, 0, Theme.dp(6)) })
        val code = installedCode(context)
        card.add(Theme.text(context, T.t("android.update_current", "version" to version, "code" to code)))
        val line = Theme.muted(context, "", 13f)
        status = line
        card.add(Theme.primaryButton(context, T.t("android.update_check")) {
            if (context is Activity) check(context, manual = true)
        }, top = 10)
        card.add(line, top = 8)
        content.add(card, top = 14)
    }

    // ---- check ----

    private fun check(activity: Activity, manual: Boolean) {
        if (busy || resumeInstall != null || installSessionId != null) return
        busy = true
        if (manual) say(T.t("android.update_checking"))
        Tasks.run({ fetchManifest() }) { r ->
            busy = false
            val m = r.getOrNull()
            when {
                r.isFailure -> if (manual) say(T.t("android.update_failed"))
                m == null || !UpdateLogic.isNewer(m.versionCode, installedCode(activity)) ->
                    if (manual) say(T.t("android.update_none"))
                activity.isFinishing || activity.isDestroyed -> {}
                else -> { say(""); offer(activity, m) }
            }
        }
    }

    private fun say(text: String) { status?.text = text }

    /** The newest release's manifest; null when there is none. Throws on network errors. */
    private fun fetchManifest(): UpdateManifest? {
        val release = UpdateLogic.pickRelease(httpText(UpdateConfig.RELEASES_URL)) ?: return null
        return UpdateLogic.parseManifest(httpText(release.manifestUrl))
    }

    private fun open(url: String): HttpURLConnection {
        if (!url.startsWith("https://")) throw Fail("https only")
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = UpdateConfig.CONNECT_TIMEOUT_MS
            readTimeout = UpdateConfig.READ_TIMEOUT_MS
            instanceFollowRedirects = true // the JDK never follows https -> http
            setRequestProperty("User-Agent", "ArcticAndroid")
            setRequestProperty("Accept", "application/vnd.github+json, application/json, application/octet-stream")
        }
    }

    private fun httpText(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode != 200) throw Fail("HTTP ${c.responseCode}")
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { copy(it, out, UpdateConfig.MAX_JSON_BYTES.toLong()) {} }
            return out.toString("UTF-8")
        } finally { c.disconnect() }
    }

    private fun copy(input: InputStream, out: java.io.OutputStream, limit: Long, progress: (Long) -> Unit) {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) throw Fail("too large")
            out.write(buf, 0, n)
            progress(total)
        }
    }

    // ---- offer, download, verify ----

    private fun offer(activity: Activity, m: UpdateManifest) {
        dialog(activity, T.t("android.update_available", "name" to m.versionName)) { body, close ->
            if (m.notes.isNotBlank()) body.add(Theme.muted(activity, m.notes.take(2000)), top = 10)
            val line = Theme.muted(activity, "", 13f)
            body.add(line, top = 10)
            val buttons = Theme.row(activity,
                Theme.button(activity, T.t("android.update_later")) { close() },
                Theme.primaryButton(activity, T.t("android.update_now")) {
                    close()
                    download(activity, m)
                },
            ).apply { gravity = android.view.Gravity.END }
            body.add(buttons, top = 16)
        }
    }

    private fun download(activity: Activity, m: UpdateManifest) {
        if (busy || resumeInstall != null || installSessionId != null) return
        busy = true
        val app = activity.applicationContext
        val file = File(updateDir(app), "arctic-update.apk")
        var lastShown = 0L
        Tasks.run({
            file.parentFile!!.mkdirs()
            val c = open(m.url)
            try {
                if (c.responseCode != 200) throw Fail("HTTP ${c.responseCode}")
                val size = c.contentLengthLong
                val md = MessageDigest.getInstance("SHA-256")
                FileOutputStream(file).use { out ->
                    c.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > UpdateConfig.MAX_APK_BYTES) throw Fail("too large")
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            val now = System.currentTimeMillis()
                            if (now - lastShown > 250) {
                                lastShown = now
                                val text = T.t("android.update_downloading", "mb" to total / 1_000_000, "total" to if (size > 0) size / 1_000_000 else 0)
                                Tasks.ui.post { say(text) }
                            }
                        }
                    }
                }
                val actual = md.digest().joinToString("") { "%02x".format(it) }
                if (actual != m.sha256) throw Fail(T.t("android.update_bad_checksum"))
            } finally { c.disconnect() }
            verifySignature(app, file, m)
        }) { r ->
            busy = false
            r.onSuccess {
                say(T.t("android.update_verified"))
                install(activity, file)
            }.onFailure {
                cleanup(app)
                say(failText(it))
            }
        }
    }

    private fun failText(e: Throwable): String =
        if (e is Fail && e.message?.contains("HTTP") != true && e.message != "https only" && e.message != "too large") e.message ?: T.t("android.update_failed")
        else T.t("android.update_failed")

    private fun installedCode(context: Context): Long = @Suppress("DEPRECATION") // long code is API 28+, minSdk is 29
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private fun signers(info: android.content.pm.PackageInfo?): Set<String> =
        info?.signingInfo?.apkContentsSigners?.map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }?.toSet() ?: emptySet()

    /** The APK must be this app (same package, the offered version) signed with this app's certificate. */
    private fun verifySignature(context: Context, apk: File, m: UpdateManifest) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val theirs = pm.getPackageArchiveInfo(apk.path, flags) ?: throw Fail(T.t("android.update_bad_signature"))
        val ours = pm.getPackageInfo(context.packageName, flags)
        val a = signers(theirs)
        if (theirs.packageName != context.packageName || a.isEmpty() || a != signers(ours)) throw Fail(T.t("android.update_bad_signature"))
        if (theirs.longVersionCode != m.versionCode.toLong()) throw Fail(T.t("android.update_bad_signature"))
    }

    // ---- install ----

    private fun install(activity: Activity, file: File) {
        val app = activity.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
            resumeInstall = { install(activity, file) }
            dialog(activity, T.t("android.update_permission_title"), onDismiss = {}) { body, close ->
                body.add(Theme.muted(activity, T.t("android.update_permission_text")), top = 10)
                body.add(Theme.row(activity,
                    Theme.button(activity, T.t("common.cancel")) { close(); resumeInstall = null; cleanup(app) },
                    Theme.primaryButton(activity, T.t("android.update_open_settings")) {
                        close()
                        runCatching {
                            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
                        }.onFailure { resumeInstall = null; say(T.t("android.update_failed")) }
                    },
                ).apply { gravity = android.view.Gravity.END }, top = 16)
            }
            return
        }
        busy = true
        say(T.t("android.update_installing"))
        Tasks.run({ commit(app, file) }) { r ->
            busy = false
            r.onFailure { cleanup(app); say(T.t("android.update_failed")) }
        }
    }

    private fun commit(app: Context, file: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(file.length())
        }
        val id = installer.createSession(params)
        installSessionId = id
        try {
            installer.openSession(id).use { session ->
                session.openWrite("arctic.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(app, InstallStatusReceiver::class.java).setAction(ACTION_STATUS)
                val pi = PendingIntent.getBroadcast(app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                try {
                    session.commit(pi.intentSender)
                } catch (e: Exception) {
                    pi.cancel()
                    throw e
                }
            }
        } catch (e: Exception) {
            installSessionId = null
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    internal fun onInstallStatus(context: Context, intent: Intent) {
        if (intent.action != ACTION_STATUS || !UpdateLogic.matchesInstallSession(
                installSessionId, intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
            )
        ) return
        val result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (result == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val launched = runCatching {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    ?: throw Fail("missing install confirmation")
                val component = context.packageManager.resolveActivity(confirm, PackageManager.MATCH_SYSTEM_ONLY)
                    ?.activityInfo ?: throw Fail("no system install confirmation")
                if (component.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0) throw Fail("unexpected install confirmation")
                confirm.component = ComponentName(component.packageName, component.name)
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            if (launched.isSuccess) return
            installSessionId?.let { id ->
                runCatching { context.packageManager.packageInstaller.abandonSession(id) }
            }
        }
        cleanup(context)
        installSessionId = null
        if (result != PackageInstaller.STATUS_SUCCESS) say(T.t("android.update_failed"))
    }
}

class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = UpdateUi.onInstallStatus(context, intent)
}
