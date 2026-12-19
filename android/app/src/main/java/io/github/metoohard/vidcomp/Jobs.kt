package io.github.metoohard.vidcomp

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

class Source(val uri: Uri, val name: String, val size: Long)

enum class State { WAITING, RUNNING, DONE, STOPPED }

/** One file to compress, and afterwards its result. Each has its own folder inside the app. */
class Job(val name: String, val size: Long, val uri: Uri?, val targetMb: Double, val folder: File) {
    @Volatile var state = State.WAITING
    @Volatile var text = "Waiting"
    @Volatile var percent = 0
    @Volatile var cancelled = false
    @Volatile var file: File? = null
    @Volatile var mime = "video/mp4"
    @Volatile var saved = false

    /** Remembers a finished result, so it is still there if Android closes the app. */
    fun remember() {
        val file = file ?: return
        File(folder, INFO).writeText(JSONObject().put("name", name).put("size", size).put("text", text)
            .put("mime", mime).put("saved", saved).put("file", file.name).toString())
    }

    companion object {
        const val INFO = "info.json"

        fun recall(folder: File): Job? = try {
            val o = JSONObject(File(folder, INFO).readText())
            val file = File(folder, o.getString("file"))
            if (!file.exists()) null else Job(o.getString("name"), o.getLong("size"), null, 0.0, folder).apply {
                state = State.DONE
                text = o.getString("text")
                mime = o.getString("mime")
                saved = o.getBoolean("saved")
                this.file = file
            }
        } catch (e: Exception) { null }
    }
}

/** Shared by the window and the service, which keeps working while the window is closed. */
object Jobs {
    private const val KEEP_MS = 24 * 60 * 60 * 1000L
    private val main = Handler(Looper.getMainLooper())
    private val jobs = ArrayList<Job>()
    private var root: File? = null
    var pending: List<Source> = emptyList()   // received, but no size chosen yet
    var listener: (() -> Unit)? = null

    @get:Synchronized val all: List<Job> get() = jobs.toList()

    /** Brings back results of the last day, and deletes older or unfinished ones. */
    @Synchronized fun open(context: Context) {
        if (root != null) return
        val folder = File(context.filesDir, "results").apply { mkdirs() }
        root = folder
        for (f in folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            val job = if (System.currentTimeMillis() - f.lastModified() < KEEP_MS) Job.recall(f) else null
            if (job != null) jobs.add(job) else f.deleteRecursively()
        }
    }

    /** Newest on top. Files that were stopped or failed make room. */
    @Synchronized fun add(sources: List<Source>, mb: Double) {
        jobs.filter { it.state == State.STOPPED }.forEach { remove(it) }
        jobs.addAll(0, sources.map { Job(it.name, it.size, it.uri, mb, File(root, UUID.randomUUID().toString())) })
    }

    @Synchronized fun remove(job: Job) {
        jobs.remove(job)
        job.folder.deleteRecursively()
    }

    @Synchronized fun next(): Job? = jobs.firstOrNull { it.state == State.WAITING }?.also { it.state = State.RUNNING }

    fun changed() { main.post { listener?.invoke() } }
}

/** A size offered as a button. Saved as "20|Discord", like in the Windows version. */
class Preset(val name: String, val mb: Double) {
    companion object {
        const val MAX = 12
        val defaults = listOf(Preset("Discord", 20.0), Preset("Discord Nitro Basic", 50.0))

        private fun store(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

        fun load(c: Context): List<Preset> = store(c).getString("presets", null)?.lines()?.mapNotNull { line ->
            val mb = line.substringBefore('|').toDoubleOrNull()
            if (mb == null || mb <= 0 || '|' !in line) null else Preset(line.substringAfter('|'), mb)
        } ?: defaults

        fun save(c: Context, presets: List<Preset>) =
            store(c).edit().putString("presets", presets.joinToString("\n") { "${plain(it.mb)}|${it.name}" }).apply()

        fun lastSize(c: Context): String = store(c).getString("last", "20")!!
        fun setLastSize(c: Context, mb: Double) = store(c).edit().putString("last", plain(mb)).apply()
    }
}

/** 20.0 becomes 20, 8.50 becomes 8.5. */
fun plain(x: Double): String = String.format(Locale.ROOT, "%.2f", x).trimEnd('0').trimEnd('.')

fun size(bytes: Long) = if (bytes < 1_000_000) "${bytes / 1000} KB" else String.format(Locale.ROOT, "%.1f MB", bytes / 1e6)
