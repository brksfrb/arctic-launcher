package com.arcticlauncher.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.arcticlauncher.android.Core
import com.arcticlauncher.android.ui.Theme.add
import com.arcticlauncher.android.ui.Theme.dp
import com.arcticlauncher.android.ui.Theme.grow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Logs (the desktop's Logs tab): the launcher's log, each game's output (with the graphics
 * driver's messages), Minecraft's latest.log, crash reports and Android's log of a game that
 * crashed. Lines go through the desktop's log parser in arctic-core.
 *
 * [extraDirs]: the app's own log folders. [saveAs] asks the system where to save a file.
 */
class LogsPage(context: Context, private val extraDirs: List<String>, private val saveAs: (String, String) -> Unit) :
    LinearLayout(context) {

    private data class Source(val kind: String, val label: String, val path: String)
    private data class Line(val level: Int, val text: String)

    private var sources: List<Source> = emptyList()
    private var current: Source? = null
    private var wanted: String? = null
    private var minLevel = 1
    private var lines: List<Line> = emptyList()
    private var reading = false

    private val picker = Picker(context) { pick(it) }
    private val levels = Picker(context) { minLevel = it; read() }
    private val search = field(context, T.t("common.search"))
    private val note = Theme.muted(context, "", 13f)
    private val adapter = object : BaseAdapter() {
        override fun getCount() = lines.size
        override fun getItem(position: Int) = lines[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView as? TextView ?: TextView(context).apply {
                typeface = Theme.mono
                textSize = 12f
                setPadding(dp(10), dp(1), dp(10), dp(1))
                setTextIsSelectable(false)
            }
            val line = lines[position]
            view.text = line.text
            view.setTextColor(when (line.level) {
                3 -> Theme.ERROR
                2 -> Theme.WARN
                0 -> Theme.MUTED
                else -> Theme.TEXT
            })
            return view
        }
    }
    private val list = ListView(context).apply {
        adapter = this@LogsPage.adapter
        divider = null
        isFastScrollEnabled = true
        transcriptMode = ListView.TRANSCRIPT_MODE_NORMAL
        background = Theme.rounded(Theme.CARD_FILL, 12, Theme.CARD_STROKE)
    }

    init {
        orientation = VERTICAL
        setPadding(dp(24), dp(20), dp(24), dp(16))
        add(Theme.title(context, T.t("nav.logs")))
        add(Theme.muted(context, T.t("android.logs_subtitle")), top = 2)
        add(picker, top = 14)
        levels.set(listOf(T.t("android.level_all"), T.t("android.level_info"), T.t("android.level_warn"), T.t("android.level_error")), minLevel)
        val actions = Theme.row(context,
            levels.apply { layoutParams = LayoutParams(dp(150), LayoutParams.WRAP_CONTENT) },
            search.grow(),
            Theme.button(context, T.t("common.refresh")) { read() },
            Theme.button(context, T.t("common.copy")) { copy() },
            Theme.button(context, T.t("android.save_file")) { current?.let { saveAs(fileName(it), it.path) } },
        )
        add(actions, top = 10)
        add(note, top = 6)
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                Tasks.ui.removeCallbacks(searchLater)
                Tasks.ui.postDelayed(searchLater, 300)
            }
        })
    }

    private val searchLater = Runnable { read() }

    /** Opens [path] next time the sources are listed (a failed game's log). */
    fun open(path: String?) {
        wanted = path
    }

    fun refresh() {
        Tasks.run({ Core.call("log_sources", JSONObject().put("extra", JSONArray(extraDirs))) }) { r ->
            r.onSuccess { reply ->
                val arr = reply.getJSONArray("sources")
                sources = (0 until arr.length()).map { arr.getJSONObject(it) }.map {
                    Source(it.getString("kind"), it.getString("label"), it.getString("path"))
                }
                val keep = wanted ?: current?.path
                wanted = null
                // A game log first: it's what a player looking here wants to see.
                val index = sources.indexOfFirst { it.path == keep }.takeIf { it >= 0 }
                    ?: sources.indexOfFirst { it.kind == "game" }.takeIf { it >= 0 } ?: 0
                picker.set(sources.map { label(it) }, index)
                current = sources.getOrNull(index)
                if (current == null) {
                    lines = emptyList()
                    adapter.notifyDataSetChanged()
                    note.text = T.t("android.no_logs")
                } else {
                    read()
                }
            }.onFailure { note.text = Tasks.message(it) }
        }
    }

    private fun label(s: Source): String = when (s.kind) {
        "launcher" -> T.t("android.log_launcher")
        "game" -> T.t("android.log_game", "name" to s.label)
        "latest" -> T.t("android.log_latest", "name" to s.label)
        "android" -> T.t("android.log_android", "name" to s.label)
        "crash" -> T.t("android.log_crash", "name" to s.label)
        else -> T.t("android.log_app", "name" to s.label)
    }

    private fun fileName(s: Source) = s.path.substringAfterLast('/')

    private fun pick(index: Int) {
        current = sources.getOrNull(index)
        read()
    }

    private fun read() {
        val source = current ?: return
        if (reading) return
        reading = true
        val args = JSONObject().put("path", source.path).put("minLevel", minLevel)
            .put("query", search.text.toString()).put("roots", JSONArray(extraDirs))
        Tasks.run({ Core.call("log_read", args) }) { r ->
            reading = false
            r.onSuccess { reply ->
                val arr = reply.getJSONArray("lines")
                val atEnd = list.lastVisiblePosition >= lines.size - 2
                lines = (0 until arr.length()).map { arr.getJSONArray(it) }.map { Line(it.getInt(0), it.getString(1)) }
                adapter.notifyDataSetChanged()
                if (atEnd || lines.size < 200) list.setSelection(lines.size - 1)
                val shown = T.t("android.log_lines", "shown" to lines.size, "total" to reply.optInt("total"))
                note.text = if (reply.optBoolean("truncated")) shown + " · " + T.t("android.log_too_long") else shown
            }.onFailure { note.text = Tasks.message(it) }
        }
    }

    private fun copy() {
        val text = lines.joinToString("\n") { it.text }
        // The clipboard has a size limit (about 1 MB through Binder): keep the end.
        val clip = if (text.length > 400_000) text.takeLast(400_000) else text
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("log", clip))
        toast(context, T.t("common.copied"))
    }
}
