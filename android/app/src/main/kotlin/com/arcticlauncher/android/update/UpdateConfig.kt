package com.arcticlauncher.android.update

/**
 * Where the sideloaded build looks for updates. The repository hosts several products (desktop
 * launcher, server, ...), so the app lists releases and takes the newest one whose tag starts with
 * [TAG_PREFIX] (tag android-vX.Y.Z) and reads that release's [MANIFEST_ASSET]. See android/UPDATES.md.
 */
object UpdateConfig {
    const val REPO = "brksfrb/arctic-launcher"
    const val TAG_PREFIX = "android-v"
    const val MANIFEST_ASSET = "latest.json"
    const val APK_ASSET = "arctic-android.apk"
    const val RELEASES_URL = "https://api.github.com/repos/$REPO/releases?per_page=30"

    /** Launch checks run at most this often. */
    const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 20_000
    const val MAX_JSON_BYTES = 2 * 1024 * 1024
    const val MAX_APK_BYTES = 600L * 1024 * 1024
}
