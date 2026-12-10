package com.arcticlauncher.android.ui

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * The launcher's texts. Everything the desktop launcher already says comes from its own
 * catalogs (crates/arctic-app/locales, packed into the APK as assets), in the device's
 * language. Texts only the Android app has are in [ANDROID] and are English for now.
 */
object T {
    private val ANDROID = mapOf(
        "android.sign_in_microsoft" to "Sign in with Microsoft",
        "android.no_account" to "Not signed in",
        "android.in_use" to "In use",
        "android.use" to "Use",
        "android.offline_name" to "Offline name",
        "android.offline_hint" to "Test builds only: a name without a Microsoft account.",
        "android.enter_code" to "Enter this code at {uri}",
        "android.waiting_for_sign_in" to "Waiting for you to finish signing in…",
        "android.no_browser" to "No browser found. Open {uri} on any device and enter the code.",
        "android.unpacking" to "Unpacking the game runtime…",
        "android.unpacking_n" to "Unpacking the game runtime… {count} files",
        "android.preparing" to "Preparing {name}…",
        "android.progress" to "{stage}: {done} of {total}",
        "android.progress_mb" to "{stage}: {done} of {total} · {mb} / {total_mb} MB",
        "android.game_closed_badly" to "The game closed unexpectedly.",
        "android.game_exit_code" to "The game stopped with an error (exit code {code}).",
        "android.only_new_versions" to "This Android build starts Minecraft 1.8 to 1.12, 1.14 to 1.21 and 26.1 to 26.3.",
        "android.cant_run_version" to "Minecraft {version} can't run on Android yet.",
        "android.loader_fabric" to "Fabric",
        "android.renderer" to "Renderer",
        "android.renderer_zink" to "Zink (Vulkan)",
        "android.renderer_software" to "Software (very slow, for testing)",
        "android.renderer_hint" to "Zink draws the game's OpenGL with this device's Vulkan driver.",
        "android.render_scale" to "Render scale",
        "android.render_scale_hint" to "Lower is faster: the game is drawn smaller and stretched to the screen.",
        "android.force_gl" to "Force the OpenGL version",
        "android.force_gl_hint" to "Turns on by itself when this device's driver offers a lower OpenGL version than the game asks for: the game then starts, maybe with glitches. Turn it off to try without.",
        "android.memory_auto" to "Up to {mb} MB for the game on this device ({total} MB of RAM).",
        "android.about_device" to "{model} · Android {release} (API {sdk})",
        "android.save_file" to "Save to a file",
        "android.saved" to "Saved",
        "android.accounts_subtitle" to "Who plays. Microsoft accounts sign in with a code in any browser.",
        "android.instances_subtitle" to "Your Minecraft setups, each with its own worlds and mods.",
        "android.delete_instance" to "Delete {name} with its worlds?",
        "android.open_browser" to "Open the browser",
        "android.logs_subtitle" to "What the launcher and your games wrote. Errors are red.",
        "android.settings_subtitle" to "Graphics and memory on this device.",
        "android.level_all" to "All",
        "android.level_info" to "Info and up",
        "android.level_warn" to "Warnings",
        "android.level_error" to "Errors",
        "android.log_launcher" to "Launcher",
        "android.gl_retry" to "This device's graphics driver offers OpenGL {version}. Starting again with the OpenGL version forced…",
        "android.log_lines" to "{shown} of {total} lines",
        "android.log_too_long" to "Showing the end of a long log. Save it to a file for all of it.",
        "android.no_logs" to "No logs yet. Play once and the game's log appears here.",
        "android.log_game" to "Game: {name}",
        "android.log_latest" to "Minecraft latest.log: {name}",
        "android.log_android" to "Android system log: {name}",
        "android.log_crash" to "Crash report: {name}",
        "android.log_app" to "App: {name}",
        "android.newest_first_run" to "The first start downloads the game (about 1 GB).",
        "android.update_title" to "Updates",
        "android.update_current" to "Arctic {version} (build {code})",
        "android.update_check" to "Check for updates",
        "android.update_checking" to "Checking…",
        "android.update_none" to "No update found. You have the newest version.",
        "android.update_failed" to "Couldn't check or install the update.",
        "android.update_available" to "Update {name} is available",
        "android.update_now" to "Update",
        "android.update_later" to "Later",
        "android.update_downloading" to "Downloading… {mb} / {total} MB",
        "android.update_verified" to "Download checked.",
        "android.update_bad_checksum" to "The download is damaged (checksum mismatch).",
        "android.update_bad_signature" to "The download isn't signed like this app, so it was not installed.",
        "android.update_permission_title" to "Allow installing updates",
        "android.update_permission_text" to "Android needs your OK for Arctic to install its own updates. Turn on \"Allow from this source\" on the next screen, then come back.",
        "android.update_open_settings" to "Open settings",
        "android.update_installing" to "Installing… confirm the Android prompt.",
        "android.nav_discover" to "Discover",
        "android.discover_subtitle" to "Public servers in a new random order each time. Nothing paid or pinned.",
        "android.discover_failed" to "The server list couldn't be loaded",
        "android.discover_none" to "No servers match.",
        "android.discover_count" to "{count} servers",
        "android.partners" to "Partners",
        "android.loading" to "Loading…",
        "android.players" to "{players} / {max} online",
        "android.server_offline" to "Offline",
        "android.server_added" to "{name} is now on {instance}'s server list.",
        "android.server_already" to "{name} is already on {instance}'s server list.",
        "android.joining" to "Starting {instance} to join {name}…",
        "android.edit_instance" to "Edit {name}",
        "android.memory_default" to "Automatic",
        "android.memory_mb" to "{mb} MB",
        "android.memory_hint" to "The most memory the game may use. Never more than this device allows ({mb} MB).",
        "android.touch_hint" to "In a world: left stick moves, drag to look, tap to use, hold to break.",
    )

    private var texts: Map<String, String> = emptyMap()
    private var english: Map<String, String> = emptyMap()

    fun load(context: Context) {
        if (english.isNotEmpty()) return
        english = catalog(context, "en")
        val lang = Locale.getDefault().language
        texts = if (lang == "en") english else catalog(context, lang)
    }

    private fun catalog(context: Context, lang: String): Map<String, String> {
        val out = HashMap<String, String>()
        val files = try { context.assets.list("locales/$lang") } catch (_: Exception) { null } ?: return out
        for (name in files) {
            if (!name.endsWith(".json")) continue
            try {
                val o = JSONObject(context.assets.open("locales/$lang/$name").bufferedReader().use { it.readText() })
                for (k in o.keys()) out[k] = o.getString(k)
            } catch (_: Exception) {
                // A catalog that can't be read leaves its keys to English.
            }
        }
        return out
    }

    /** The text for [key], with `{name}` placeholders filled from [args]. */
    fun t(key: String, vararg args: Pair<String, Any?>): String {
        var s = texts[key] ?: english[key] ?: ANDROID[key] ?: key
        for ((name, value) in args) s = s.replace("{$name}", value.toString())
        return s
    }
}
