package com.arcticlauncher.android

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/** The launcher screen: account, version, renderer, Play. */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var accountLabel: TextView
    private lateinit var versions: Spinner
    private lateinit var renderer: Spinner
    private lateinit var scale: Spinner
    private lateinit var play: Button
    private lateinit var logView: TextView
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Arctic Launcher"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
        })
        accountLabel = TextView(this).apply { textSize = 16f; setPadding(0, pad, 0, pad / 2) }
        root.addView(accountLabel)

        val accountRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        accountRow.addView(Button(this).apply { text = "Sign in with Microsoft"; setOnClickListener { signIn() } })
        val offlineName = EditText(this).apply { hint = "Offline name"; setSingleLine(); minEms = 7 }
        accountRow.addView(offlineName)
        accountRow.addView(Button(this).apply {
            text = "Offline"
            setOnClickListener { offline(offlineName.text.toString()) }
        })
        root.addView(accountRow)

        root.addView(label("Version"))
        versions = Spinner(this)
        root.addView(versions)
        root.addView(label("Renderer"))
        renderer = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Zink (Vulkan)", "Software (very slow, for testing)"))
        }
        root.addView(renderer)
        root.addView(label("Render scale"))
        scale = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("50%", "75%", "100%"))
        }
        root.addView(scale)

        play = Button(this).apply {
            text = "Play"
            textSize = 20f
            setOnClickListener { play() }
        }
        root.addView(play, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = pad })
        status = TextView(this).apply { setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(status)
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 10f }
        root.addView(logView)
        setContentView(ScrollView(this).apply { addView(root) })

        background("Starting…") {
            Core.json(Core.init(applicationContext, File(filesDir, "arctic").path))
            refreshAccount()
            val v = Core.json(Core.versions())
            val list = v.getJSONArray("releases").let { a -> (0 until a.length()).map { a.getString(it) } }
            ui.post {
                versions.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list)
                // 1.21.11 is the version the first Android build was tested with.
                versions.setSelection(list.indexOf("1.21.11").coerceAtLeast(0))
            }
            "Ready"
        }
    }

    override fun onResume() {
        super.onResume()
        showLastLog()
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
    }

    private fun background(start: String, work: () -> String) {
        if (busy) return
        busy = true
        play.isEnabled = false
        status.text = start
        thread(name = "arctic-task") {
            val msg = try { work() } catch (e: Throwable) { "Error: ${e.message}" }
            ui.post { busy = false; play.isEnabled = true; status.text = msg }
        }
    }

    private fun refreshAccount() {
        val a = Core.json(Core.account())
        val text = if (a.has("name")) "Signed in: ${a.getString("name")} (${a.getString("kind")})" else "Not signed in"
        ui.post { accountLabel.text = text }
    }

    private fun offline(name: String) = background("Adding offline account…") {
        Core.json(Core.addOffline(name.trim()))
        refreshAccount()
        "Offline account ready"
    }

    private fun signIn() = background("Contacting Microsoft…") {
        val code = Core.json(Core.msaStart())
        val user = code.getString("code")
        val uri = code.getString("uri")
        ui.post {
            status.text = "Enter code $user at $uri (opening the browser)"
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$uri?otc=$user")))
        }
        val done = Core.json(Core.msaFinish())
        refreshAccount()
        "Signed in as ${done.getString("name")}"
    }

    private fun play() {
        val version = versions.selectedItem as? String ?: return
        val driver = if (renderer.selectedItemPosition == 1) "softpipe" else "zink"
        val renderScale = listOf(0.5f, 0.75f, 1f)[scale.selectedItemPosition]
        background("Preparing $version…") {
            val rt = RuntimeInstaller.ensure(this) { msg -> ui.post { status.text = msg } }
            val tmp = File(cacheDir, "game-tmp").apply { mkdirs() }
            val runtime = JSONObject()
                .put("javaHome", File(rt, "jdk").path)
                .put("natives", File(rt, "natives").path)
                .put("tmpDir", tmp.path)
                .put("driver", driver)
            val poll = thread(name = "arctic-progress") {
                try {
                    while (true) {
                        Thread.sleep(300)
                        val p = JSONObject(Core.progress())
                        if (p.has("stage")) {
                            val mb = p.optLong("bytesTotal") / 1_000_000
                            val text = "${p.getString("stage")}: ${p.optLong("done")}/${p.optLong("total")} files" +
                                if (mb > 0) ", ${p.optLong("bytesDone") / 1_000_000}/$mb MB" else ""
                            ui.post { status.text = text }
                        }
                    }
                } catch (_: InterruptedException) {
                }
            }
            val prepared = try {
                Core.json(Core.prepare(version, runtime.toString()))
            } finally {
                poll.interrupt()
            }
            val log = prepared.getString("logFile")
            File(log).delete()
            getSharedPreferences("arctic", MODE_PRIVATE).edit().putString("lastLog", log).apply()
            ui.post {
                startActivity(Intent(this, GameActivity::class.java)
                    .putExtra(GameActivity.EXTRA_LAUNCH, prepared.getString("launchFile"))
                    .putExtra(GameActivity.EXTRA_LOG, log)
                    .putExtra(GameActivity.EXTRA_RUNTIME, rt.path)
                    .putExtra(GameActivity.EXTRA_SCALE, renderScale))
            }
            "Started $version"
        }
    }

    /** The end of the last game's log, so a failed start shows why. */
    private fun showLastLog() {
        val path = getSharedPreferences("arctic", MODE_PRIVATE).getString("lastLog", null) ?: return
        val f = File(path)
        if (!f.isFile) return
        val lines = f.readLines().takeLast(40).joinToString("\n")
        logView.text = lines
        logView.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
        logView.gravity = Gravity.START
    }
}
