package io.github.metoohard.vidcomp

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

class Source(val uri: Uri, val name: String, val size: Long, val audio: Boolean) {
    var cut: Cut? = null

    /** "MP4 video". Long names often hide their ending. */
    val type get() = (name.substringAfterLast('.', "").takeIf { it.length in 2..5 }?.let { it.uppercase(Locale.ROOT) + " " } ?: "") + if (audio) "audio" else "video"
}

/**
 * The part of a file to keep. [start] and [end] are the first and last kept frames, as shown, [kept] how long that is.
 * Media3 is given [fromUs] to [toUs], half a frame wider, so rounding can never pick a neighbouring frame;
 * [seconds] is how long that is.
 */
class Cut(val start: Double, val end: Double, val kept: Double, val fromUs: Long, val toUs: Long, val seconds: Double) {
    val text get() = "Keeping ${clock(start)} to ${clock(end)}, ${clock(kept)} long"
}

enum class State { WAITING, RUNNING, DONE, STOPPED }

/**
 * One file to work on, and afterwards its result. Each has its own folder inside the app.
 * [targetMb] 0 leaves the size as it is. With [extract] only the sound is kept, saved as [format].
 */
class Job(val name: String, val size: Long, val uri: Uri?, val targetMb: Double, val folder: File, val cut: Cut? = null,
          val audio: Boolean = false, val extract: Boolean = false, val format: Format = Format.AUTO) {
    @Volatile var state = State.WAITING
    @Volatile var text = "Waiting"
    @Volatile var percent = 0
    @Volatile var cancelled = false
    @Volatile var file: File? = null
    @Volatile var mime = "video/mp4"
    @Volatile var saved = false
    var picture: Bitmap? = null   // for the list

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
    var pending: List<Source> = emptyList()   // the task being set up: received, but not started yet
        set(value) { field = value; replaces = null }
    var replaces: Job? = null                 // the stopped file this task came from. The task stands in for it, or gives it back if another task takes over
    var onTask = false                        // its page is open. Otherwise it waits on the main page
    var extract = false                       // and what to do with their sound
    var format = Format.AUTO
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

    /** Newest on top. */
    @Synchronized fun add(sources: List<Source>, mb: Double) {
        replaces?.let { remove(it) }
        jobs.addAll(0, sources.map { Job(it.name, it.size, it.uri, mb, File(root, UUID.randomUUID().toString()), it.cut, it.audio, extract, format) })
    }

    @Synchronized fun remove(job: Job) {
        jobs.remove(job)
        job.folder.deleteRecursively()
    }

    /** Whether a task that is not finished still reads this result. */
    @Synchronized fun uses(uri: Uri) = pending.any { it.uri == uri } || jobs.any { it.uri == uri && (it.state == State.WAITING || it.state == State.RUNNING) }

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

/** 75.4 becomes 1:15.40. */
fun clock(seconds: Double): String {
    val hundredths = Math.round(maxOf(0.0, seconds) * 100)
    val s = hundredths / 100
    val rest = String.format(Locale.ROOT, "%02d.%02d", s % 60, hundredths % 100)
    return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:", s / 3600, s / 60 % 60) + rest else "${s / 60}:" + rest
}

fun size(bytes: Long) = if (bytes < 1_000_000) "${bytes / 1000} KB" else String.format(Locale.ROOT, "%.1f MB", bytes / 1e6)
