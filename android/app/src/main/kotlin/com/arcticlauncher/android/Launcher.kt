package com.arcticlauncher.android

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import com.arcticlauncher.android.ui.T
import com.arcticlauncher.android.ui.Tasks
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Starts games and tells how the last one ended. Preparing (downloads, Fabric, the Arctic
 * Client) is arctic-core's `prepare`; the game itself runs in [GameActivity]'s own process and
 * leaves `<log>.exit` behind when it ends by itself.
 */
class Launcher(private val activity: Activity) {
    var busy = false
        private set
    var status = ""
        private set
    /** 0..1 while downloading, below 0 when the amount of work isn't known. */
    var progress = -1f
        private set
    /** What went wrong with the last game, until the next one starts. */
    var lastProblem: String? = null
        private set
    var onState: () -> Unit = {}

    private val prefs get() = activity.getSharedPreferences("arctic", Context.MODE_PRIVATE)

    private fun update(text: String, fraction: Float = -1f) = Tasks.ui.post {
        status = text
        progress = fraction
        onState()
    }

    /** The most heap the game gets here: 40% of the device's memory, between 1 and 3 GB. */
    fun maxMemoryMb(): Int = (totalMemoryMb() * 2 / 5).coerceIn(1024, 3072)

    fun totalMemoryMb(): Int {
        val info = ActivityManager.MemoryInfo()
        (activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return (info.totalMem / (1024 * 1024)).toInt()
    }

    /** [server]: an address to join straight after the game starts (Discover). */
    fun play(instance: String?, server: String? = null) {
        if (busy || instance == null) return
        busy = true
        lastProblem = null
        prefs.edit().remove(PREF_PROBLEM_LOG).apply()
        update(T.t("play.starting"))
        thread(name = "arctic-launch") {
            val result = runCatching { prepareAndStart(instance, server) }
            Tasks.ui.post {
                busy = false
                progress = -1f
                status = result.fold({ "" }, { Tasks.message(it) })
                if (result.isFailure) lastProblem = T.t("tasks.launch_failed") + ": " + status
                onState()
            }
        }
    }

    private fun prepareAndStart(instance: String, server: String?) {
        val rt = RuntimeInstaller.ensure(activity) { count ->
            update(if (count == 0) T.t("android.unpacking") else T.t("android.unpacking_n", "count" to count))
        }
        val tmp = File(activity.cacheDir, "game-tmp").apply { mkdirs() }
        val driver = prefs.getString(PREF_DRIVER, "zink")!!
        val runtime = JSONObject()
            .put("javaHome", File(rt, "jdk").path)
            .put("natives", File(rt, "natives").path)
            .put("tmpDir", tmp.path)
            .put("driver", driver)
            .put("forceGl", prefs.getBoolean(PREF_FORCE_GL, false))
        update(T.t("android.preparing", "name" to instance))
        val poll = thread(name = "arctic-progress") {
            try {
                while (true) {
                    Thread.sleep(300)
                    val p = Core.call("progress")
                    if (!p.has("stage")) continue
                    val total = p.optLong("total")
                    val bytes = p.optLong("bytesTotal")
                    val text = if (bytes > 0) {
                        T.t("android.progress_mb", "stage" to p.getString("stage"), "done" to p.optLong("done"), "total" to total,
                            "mb" to p.optLong("bytesDone") / 1_000_000, "total_mb" to bytes / 1_000_000)
                    } else {
                        T.t("android.progress", "stage" to p.getString("stage"), "done" to p.optLong("done"), "total" to total)
                    }
                    val fraction = when {
                        bytes > 0 -> p.optLong("bytesDone").toFloat() / bytes
                        total > 0 -> p.optLong("done").toFloat() / total
                        else -> -1f
                    }
                    update(text, fraction)
                }
            } catch (_: InterruptedException) {
            }
        }
        val prepared = try {
            val args = JSONObject().put("instance", instance).put("runtime", runtime).put("maxMemoryMb", maxMemoryMb())
            if (server != null) args.put("server", server)
            Core.call("prepare", args)
        } finally {
            poll.interrupt()
            poll.join()
        }
        val log = prepared.getString("logFile")
        // A new game, a new log: the Logs tab shows this run only.
        File(log).delete()
        File("$log.exit").delete()
        File(logcatFile(log)).delete()
        prefs.edit().putString(PREF_RUNNING_LOG, log).putString(PREF_RUNNING_INSTANCE, instance)
            .putString(PREF_RUNNING_SERVER, server).apply()
        update(T.t("play.starting"))
        Tasks.ui.post {
            activity.startActivity(Intent(activity, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_LAUNCH, prepared.getString("launchFile"))
                .putExtra(GameActivity.EXTRA_LOG, log)
                .putExtra(GameActivity.EXTRA_RUNTIME, rt.path)
                .putExtra(GameActivity.EXTRA_SCALE, prefs.getFloat(PREF_SCALE, 0.75f)))
        }
    }

    private fun gameRunning(): Boolean {
        val manager = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.runningAppProcesses.orEmpty().any { it.processName == activity.packageName + ":game" }
    }

    /**
     * Called when the launcher comes back to the front: if a game was started and its process
     * is gone, read how it ended. A game that didn't leave an exit code was killed or crashed
     * in native code, which only Android's own log explains, so that is saved next to the game
     * log for the Logs tab.
     */
    fun checkLastGame() {
        val log = prefs.getString(PREF_RUNNING_LOG, null) ?: return
        if (gameRunning()) return
        prefs.edit().remove(PREF_RUNNING_LOG).apply()
        // The driver offers a lower OpenGL version than the game asks for (Zink on many Mali
        // and older Adreno drivers): start once more with the version forced, and keep that on
        // for this device. Settings can turn it off again.
        val retry = File("$log.glretry")
        if (retry.isFile) {
            val offered = runCatching { retry.readText().trim() }.getOrDefault("?")
            retry.delete()
            if (!prefs.getBoolean(PREF_FORCE_GL, false)) {
                prefs.edit().putBoolean(PREF_FORCE_GL, true).apply()
                val instance = prefs.getString(PREF_RUNNING_INSTANCE, null)
                com.arcticlauncher.android.ui.toast(activity, T.t("android.gl_retry", "version" to offered))
                play(instance, prefs.getString(PREF_RUNNING_SERVER, null))
                return
            }
        }
        val code = runCatching { File("$log.exit").readText().trim().toInt() }.getOrNull()
        if (code == 0) return
        lastProblem = if (code == null) T.t("android.game_closed_badly") else T.t("android.game_exit_code", "code" to code)
        prefs.edit().putString(PREF_PROBLEM_LOG, log).apply()
        onState()
        thread(name = "arctic-logcat") { saveLogcat(logcatFile(log)) }
    }

    /** The game log to open first in the Logs tab after a failed game. */
    fun problemLog(): String? = prefs.getString(PREF_PROBLEM_LOG, null)

    private fun logcatFile(gameLog: String) = gameLog.removeSuffix(".log") + ".logcat.txt"

    /** An app may read its own processes' lines of the system log. */
    private fun saveLogcat(path: String) {
        runCatching {
            val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "3000")
                .redirectErrorStream(true).redirectOutput(File(path)).start()
            process.waitFor()
        }
    }

    companion object {
        const val PREF_DRIVER = "driver"
        const val PREF_SCALE = "scale"
        const val PREF_FORCE_GL = "forceGl"
        private const val PREF_RUNNING_LOG = "runningLog"
        private const val PREF_PROBLEM_LOG = "problemLog"
        private const val PREF_RUNNING_INSTANCE = "runningInstance"
        private const val PREF_RUNNING_SERVER = "runningServer"
    }
}
