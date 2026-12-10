package com.arcticlauncher.android.update

import org.json.JSONArray
import org.json.JSONObject

/** latest.json: what a release offers. */
data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val url: String,
    val sha256: String,
    val notes: String,
)

/** The release picked from the GitHub list: its tag and where its latest.json is. */
data class ReleaseRef(val tag: String, val manifestUrl: String)

/** Pure update decisions (no Android classes, so they run in plain JVM tests). */
object UpdateLogic {
    internal fun matchesInstallSession(activeId: Int?, reportedId: Int): Boolean =
        activeId != null && reportedId >= 0 && activeId == reportedId

    private val SHA256 = Regex("[0-9a-fA-F]{64}")

    fun isNewer(remoteCode: Int, installedCode: Long) = remoteCode > installedCode

    /** Compares dotted versions numerically ("0.10.0" > "0.9.9"); a pre-release suffix sorts below the release. */
    fun compareVersionNames(a: String, b: String): Int {
        fun parts(v: String): Pair<List<Int>, Boolean> {
            val core = v.trim().removePrefix("v").substringBefore('+')
            val pre = core.contains('-')
            return core.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 } to pre
        }
        val (pa, preA) = parts(a)
        val (pb, preB) = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val c = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return when {
            preA == preB -> 0
            preA -> -1
            else -> 1
        }
    }

    /** Parses latest.json; null when it isn't JSON or a field is missing/invalid (url must be https). */
    fun parseManifest(text: String): UpdateManifest? = try {
        val o = JSONObject(text)
        val code = o.optInt("versionCode", -1)
        val name = o.optString("versionName", "").trim()
        val url = o.optString("url", "").trim()
        val sha = o.optString("sha256", "").trim()
        if (code <= 0 || name.isEmpty() || !url.startsWith("https://") || !SHA256.matches(sha)) null
        else UpdateManifest(code, name, url, sha.lowercase(), o.optString("notes", ""))
    } catch (e: Exception) {
        null
    }

    /**
     * The newest non-draft, non-prerelease release whose tag is [prefix] + a version and that has a
     * [asset] with an https download URL. "Newest" is by the version in the tag.
     */
    fun pickRelease(json: String, prefix: String = UpdateConfig.TAG_PREFIX, asset: String = UpdateConfig.MANIFEST_ASSET): ReleaseRef? = try {
        val list = JSONArray(json)
        var best: ReleaseRef? = null
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val tag = r.optString("tag_name", "")
            if (!tag.startsWith(prefix) || !Regex("""\d+(\.\d+)*(-[0-9A-Za-z.]+)?""").matches(tag.removePrefix(prefix))) continue
            val assets = r.optJSONArray("assets") ?: continue
            var url: String? = null
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                if (a.optString("name") == asset) url = a.optString("browser_download_url", "").takeIf { it.startsWith("https://") }
            }
            if (url == null) continue
            val cur = best
            if (cur == null || compareVersionNames(tag.removePrefix(prefix), cur.tag.removePrefix(prefix)) > 0) best = ReleaseRef(tag, url)
        }
        best
    } catch (e: Exception) {
        null
    }
}
