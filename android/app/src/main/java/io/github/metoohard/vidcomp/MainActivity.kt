package io.github.metoohard.vidcomp

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.content.FileProvider
import androidx.media3.common.util.UnstableApi
import java.io.File
import kotlin.concurrent.thread

@UnstableApi
class MainActivity : Activity() {
    private lateinit var scroller: ScrollView
    private lateinit var place: TextView      // which page this is, after the name
    private lateinit var header: LinearLayout    // choosing files or a size
    private lateinit var list: LinearLayout   // what is being compressed, and results
    private lateinit var footer: LinearLayout
    private val rows = LinkedHashMap<Job, Row>()
    private var preview: Preview? = null
    private var trim: Trim? = null
    private var back: OnBackInvokedCallback? = null   // set while the back gesture is handled here

    private val night get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    internal val accent = 0xFFD13F2A.toInt()
    private val surface get() = if (night) 0xFF232327.toInt() else 0xFFF3F3F6.toInt()
    private val ink get() = if (night) 0xFFECECEF.toInt() else 0xFF1B1B1F.toInt()
    private val faint get() = if (night) 0xFFA8A8B0.toInt() else 0xFF5C5C66.toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Jobs.open(this)
        header = column()
        list = column()
        footer = column()
        place = label("", 30f, faint)
        val page = column().apply {
            addView(LinearLayout(this@MainActivity).apply {
                addView(label("VidComp", 30f, ink, bold = true))
                addView(place)
                setOnClickListener { if (Jobs.onTask) leaveTask() }
            }, margins(bottom = 16))
            addView(header)
            addView(list)
            addView(footer)
        }
        scroller = ScrollView(this).apply {
            setBackgroundColor(if (night) 0xFF121214.toInt() else Color.WHITE)
            clipToPadding = false
            addView(page)
            keepClear(this, 20)
        }
        setContentView(scroller)
        if (!readable(Jobs.pending)) Jobs.pending = emptyList()   // the window was closed for good in the meantime
        if (state == null) receive(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun onStart() {
        super.onStart()
        Jobs.listener = ::showJobs
        showTop()
        showJobs()
    }

    override fun onStop() {
        Jobs.listener = null
        preview?.leave()
        trim?.leave()
        super.onStop()
    }

    override fun onConfigurationChanged(new: Configuration) {
        super.onConfigurationChanged(new)
        preview?.arrange()
        trim?.arrange()
    }

    override fun onDestroy() {
        preview?.close()
        trim?.close()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- getting files

    @Suppress("DEPRECATION")
    private fun receive(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return   // reopened from recent apps: already handled
        take(when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> return
        })
    }

    private fun take(uris: List<Uri>) {
        val sources = uris.filter { it.scheme == "content" }.mapNotNull { uri ->
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) Source(uri, it.getString(0) ?: "file", it.getLong(1), contentResolver.getType(uri).orEmpty().startsWith("audio/")) else null
                }
            } catch (e: Exception) { null }
        }
        if (sources.isEmpty()) return toast("Could not open that file")
        Jobs.pending = sources
        Jobs.extract = false
        Jobs.format = Format.AUTO
        openTask()
    }

    private fun choose() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
        .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "audio/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request != 1 || result != RESULT_OK || data == null) return
        val many = data.clipData
        take(if (many != null) List(many.itemCount) { many.getItemAt(it).uri } else listOfNotNull(data.data))
    }

    // ---------------------------------------------------------------- choosing what to do

    private fun openTask() {
        Jobs.onTask = true
        showTop()
        scroller.scrollTo(0, 0)
    }

    /** To the main page, where the task waits until it is continued or removed. */
    private fun leaveTask() {
        Jobs.onTask = false
        showTop()
        showJobs()
        scroller.scrollTo(0, 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {   // before Android 13
        @Suppress("DEPRECATION")
        if (handlesBack()) goBack() else super.onBackPressed()
    }

    // Android lets the app read a shared file only until this window is closed. So with files still to be started, it goes to the background instead.
    private fun handlesBack() = Jobs.pending.isNotEmpty() || Jobs.all.any { it.state == State.STOPPED && it.uri != null }
    private fun goBack() { if (Jobs.onTask) leaveTask() else moveTaskToBack(true) }

    private fun catchBack() {
        val on = handlesBack()
        if (Build.VERSION.SDK_INT < 33 || on == (back != null)) return
        if (on) back = OnBackInvokedCallback { goBack() }.also { onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it) }
        else { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back!!); back = null }
    }

    private fun deleteDraft() {
        Jobs.replaces?.let { Jobs.remove(it) }
        Jobs.pending = emptyList()
        showTop()
        showJobs()
    }

    /** The task that was left before it was started. */
    private fun draft(files: List<Source>) = column().apply {
        background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(surface) }
        setPadding(dp(16), dp(6), dp(16), dp(14))
        addView(LinearLayout(this@MainActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(if (files.size == 1) files[0].name else "${files.size} files", 16f, ink, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(label("✕", 18f, faint).apply {
                contentDescription = "Remove"
                gravity = Gravity.CENTER
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setMessage("This task is not started. Delete it?")
                        .setPositiveButton("Delete") { _, _ -> deleteDraft() }.setNegativeButton("Keep", null).show()
                }
            }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = -dp(12) })
        })
        val audio = if (Jobs.extract) "Audio" + (if (Jobs.format == Format.AUTO) " only" else " as ${Jobs.format.title}") else null
        addView(label(listOfNotNull("Not started", audio, files.singleOrNull()?.cut?.text).joinToString("\n"), 14f, faint))
        addView(button("Continue", true) { openTask() }, margins(top = 10))
    }

    private fun showTop() {
        header.removeAllViews()
        footer.removeAllViews()
        val files = Jobs.pending
        if (files.isEmpty()) Jobs.onTask = false
        catchBack()
        place.text = if (Jobs.onTask) " › Task" else ""
        show(list, !Jobs.onTask)
        if (!Jobs.onTask) {
            header.addView(button("Choose videos or audio", true) { choose() }, margins(bottom = 8))
            header.addView(label("Or tap Share on a video in your gallery and pick VidComp.", 14f, faint), margins(bottom = 20))
            if (files.isNotEmpty()) header.addView(draft(files), margins(bottom = 12))
            footer.addView(button("Edit presets", false) { editPresets() }, margins(top = 4))
            return
        }
        header.addView(label(if (files.size == 1) files[0].name else "${files.size} files", 16f, ink, bold = true))
        header.addView(label((if (files.size == 1) files[0].type + ", " else "") + size(files.sumOf { it.size }) + if (files.size > 1) " in total. The size below is for each file." else "", 14f, faint), margins(bottom = 16))
        files.singleOrNull()?.let { one ->
            val cut = one.cut
            if (cut != null) header.addView(label(cut.text, 14f, ink), margins(bottom = 8))
            header.addView(button(if (cut == null) "Trim" else "Change trim", false) { openTrim(one) }, margins(bottom = 16))
        }
        addSound(files)
        header.addView(label("Target size", 14f, faint), margins(bottom = 6))
        // Only when there is something else to do. An audio file already is only sound, so "Automatic" does nothing to it.
        if (files.any { it.cut != null || (Jobs.extract && (Jobs.format != Format.AUTO || !it.audio)) })
            header.addView(button("As is, no limit", true) { start(0.0) }, margins(bottom = 8))
        for (p in Preset.load(this)) header.addView(button(if (p.name == "") "${plain(p.mb)} MB" else "${p.name} (${plain(p.mb)} MB)", true) { start(p.mb) }, margins(bottom = 8))
        header.addView(button("Custom size...", false) { customSize() }, margins(bottom = 8))
        header.addView(button("Back", false) { leaveTask() })
    }

    /** The switch for keeping only the sound, and what to save it as. */
    private fun addSound(files: List<Source>) {
        val audio = files.count { it.audio }
        header.addView(Switch(this).apply {
            text = if (audio == 0) "Extract audio" else if (audio == files.size) "Convert audio" else "Extract or convert audio"
            textSize = 16f
            setTextColor(ink)
            minHeight = dp(48)
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, 0xFFF1F1F1.toInt()))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0x66D13F2A, 0x66808080))
            isChecked = Jobs.extract
            setOnCheckedChangeListener { _, on -> Jobs.extract = on; if (!on) Jobs.format = Format.AUTO; showTop() }
        }, margins(bottom = if (Jobs.extract) 4 else 16))
        if (!Jobs.extract) return
        header.addView(LinearLayout(this).apply {
            for (f in Format.choices) addView(button(f.title, f == Jobs.format) { Jobs.format = f; showTop() }.apply {
                textSize = 14f
                maxLines = 1
                setPadding(0, 0, 0, 0)
                isSelected = f == Jobs.format
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, if (f == Format.AUTO) 1.5f else 1f).apply { if (f != Format.choices.last()) marginEnd = dp(6) })
        })
        header.addView(label(when {
            Jobs.format == Format.WAV -> "WAV cannot be made smaller, so it can end up over the size."
            Jobs.format != Format.AUTO -> "Only converted when it has to be."
            audio == files.size -> "Choose a type."
            else -> "The original sound if it fits, or else M4A."
        }, 14f, faint), margins(top = 6, bottom = 16))
    }

    private fun openTrim(source: Source) {
        if (trim == null && preview == null) trim = Trim(this, source) { showTop() }.also { it.show() }
    }

    private fun customSize() {
        val input = numberField(Preset.lastSize(this)).apply { hint = "Size in MB"; selectAll() }
        val dialog = AlertDialog.Builder(this).setTitle("Fit under how many MB?").setView(padded(input))
            .setPositiveButton("Start", null).setNegativeButton("Back", null).create()
        dialog.window!!.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val mb = megabytes(input)
            if (mb == null) input.error = "Use a number like 20 or 8.5"
            else {
                dialog.dismiss()
                Preset.setLastSize(this, mb)
                start(mb)
            }
        }
    }

    private fun megabytes(field: EditText) = field.text.toString().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.01..100000.0 }

    private fun readable(files: List<Source>) = files.all {
        try { contentResolver.openFileDescriptor(it.uri, "r")!!.close(); true } catch (e: Exception) { false }
    }

    private fun start(mb: Double) {
        val files = Jobs.pending
        if (files.isEmpty()) return
        if (!readable(files)) {
            Jobs.pending = emptyList()
            leaveTask()
            return toast("VidComp may no longer read this file. Please choose or share it again.")
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        Jobs.add(files, mb)
        Jobs.pending = emptyList()
        Jobs.onTask = false
        // Passing the files along lets the service keep reading them after this window is closed.
        val clip = ClipData.newRawUri("", files[0].uri)
        files.drop(1).forEach { clip.addItem(ClipData.Item(it.uri)) }
        startForegroundService(Intent(this, CompressService::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = clip })
        showTop()
        showJobs()
        scroller.scrollTo(0, 0)
    }

    // ---------------------------------------------------------------- progress and results

    private inner class Row(val job: Job) {
        val status = label("", 14f, faint)
        val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply { progressTintList = ColorStateList.valueOf(accent) }
        val cancel = button("Cancel", false) { cancel(job) }
        val save = button("Save", false) { save(job) }
        val again = button("Change and start again", false) { again(job) }
        val result = LinearLayout(this@MainActivity).apply {
            addView(button("Share", true) { share(listOf(job)) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(save, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val reuse = button("Use in a new task", false) { reuse(job) }
        val picture = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val look = FrameLayout(this@MainActivity).apply {
            contentDescription = "Preview"
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xFF3A3A40.toInt()) }
            clipToOutline = true
            addView(picture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(badge(), FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
            setOnClickListener { if (preview == null && job.file != null) preview = Preview(this@MainActivity, job).also { it.show() } }
        }
        val remove = label("✕", 18f, faint).apply {
            contentDescription = "Remove"
            gravity = Gravity.CENTER
            setOnClickListener { remove(job) }
        }
        val view = column().apply {
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(surface) }
            setPadding(dp(16), dp(6), dp(16), dp(14))
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(44)
                addView(label(job.name, 16f, ink, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(remove, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = -dp(12) })
            })
            addView(status)
            addView(bar, margins(top = 8))
            addView(cancel, margins(top = 8))
            addView(again, margins(top = 8))
            addView(look, margins(top = 10))
            addView(result, margins(top = 10))
            addView(reuse, margins(top = 8))
        }
        private var loaded = false

        // The first frame that Android finds worth showing. Audio gets a low strip with only the play sign.
        private fun load(file: File) {
            loaded = true
            val audio = job.mime.startsWith("audio/")
            look.layoutParams = look.layoutParams.apply { height = dp(if (audio) 68 else 180) }
            if (audio) return
            job.picture?.let { return picture.setImageBitmap(it) }
            thread {
                val frame = try { ThumbnailUtils.createVideoThumbnail(file, Size(720, 720), null) } catch (e: Exception) { null }
                runOnUiThread { job.picture = frame; picture.setImageBitmap(frame) }
            }
        }

        fun update() {
            val busy = job.state == State.RUNNING || job.state == State.WAITING
            status.text = job.text + if (job.file != null && !job.saved) "\nNot saved. Stays here for a day." else ""
            bar.progress = job.percent
            show(bar, job.state == State.RUNNING)
            show(cancel, busy)
            show(again, job.state == State.STOPPED && job.uri != null)
            show(look, job.file != null)
            show(result, job.file != null)
            show(reuse, job.file != null)
            show(remove, !busy)
            showSaved(save, job)
            if (!loaded) job.file?.let { load(it) }
        }
    }

    internal fun closed(p: Preview) { if (preview === p) preview = null }
    internal fun closed(t: Trim) { if (trim === t) trim = null }

    internal fun showSaved(button: Button, job: Job) {
        button.isEnabled = !job.saved
        button.text = if (job.saved) "Saved" else "Save"
        button.alpha = if (job.saved) 0.6f else 1f
    }

    internal fun show(v: View, yes: Boolean) { v.visibility = if (yes) View.VISIBLE else View.GONE }

    private fun showJobs() {
        val jobs = Jobs.all.filter { it !== Jobs.replaces }
        if (rows.keys.toList() != jobs) {
            list.removeAllViews()
            rows.clear()
            list.addView(LinearLayout(this).apply {
                tag = "all"
                addView(button("Share all", true) { share(Jobs.all.filter { it.file != null }) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                addView(button("Save all", false) { Jobs.all.filter { it.file != null && !it.saved }.forEach { save(it) } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, margins(bottom = 12))
            for (job in jobs) list.addView(Row(job).also { rows[job] = it }.view, margins(bottom = 12))
        }
        rows.values.forEach { it.update() }
        catchBack()
        preview?.refresh()
        list.findViewWithTag<View>("all")?.let { show(it, jobs.count { j -> j.file != null } > 1) }   // not there before the first file
    }

    private fun cancel(job: Job) {
        if (job.state == State.WAITING) {
            job.state = State.STOPPED
            job.text = "Cancelled"
            return showJobs()
        }
        AlertDialog.Builder(this).setMessage("Stop working on ${job.name}?")
            .setPositiveButton("Stop") { _, _ -> job.cancelled = true }.setNegativeButton("Keep going", null).show()
    }

    private fun uri(job: Job) = FileProvider.getUriForFile(this, "$packageName.files", job.file!!)

    /** Starts from a result, saved or not. For example, to compress sound after listening to it. */
    internal fun reuse(job: Job) {
        val file = job.file ?: return
        Jobs.pending = listOf(Source(uri(job), file.name, file.length(), job.mime.startsWith("audio/")))
        Jobs.extract = false
        Jobs.format = Format.AUTO
        openTask()
    }

    /** Back to the choices for a file that was cancelled or failed, as they were. */
    private fun again(job: Job) {
        Jobs.pending = listOf(Source(job.uri!!, job.name, job.size, job.audio).apply { cut = job.cut })
        Jobs.replaces = job
        Jobs.extract = job.extract
        Jobs.format = job.format
        openTask()
    }

    private fun remove(job: Job) {
        fun now() { Jobs.remove(job); showJobs() }
        if (job.file != null && Jobs.uses(uri(job))) return toast("Another task still needs this file")
        if (job.file == null || job.saved) return now()
        AlertDialog.Builder(this).setMessage("This result is not saved. Delete it?")
            .setPositiveButton("Delete") { _, _ -> now() }.setNegativeButton("Keep", null).show()
    }

    internal fun share(jobs: List<Job>) {
        val uris = ArrayList(jobs.map { uri(it) })
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.type = jobs.map { it.mime }.distinct().singleOrNull() ?: "*/*"
        send.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        startActivity(Intent.createChooser(send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(componentName)))
    }

    /** Copies the result to the gallery or music folder. */
    internal fun save(job: Job) {
        val file = job.file ?: return
        job.saved = true   // at once, so a second tap does not save it twice
        showJobs()
        thread {
            val audio = job.mime.startsWith("audio/")
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            var uri: Uri? = null
            try {
                uri = contentResolver.insert(if (audio) MediaStore.Audio.Media.getContentUri(volume) else MediaStore.Video.Media.getContentUri(volume), ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, job.mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, if (audio) "Music/VidComp" else "Movies/VidComp")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })!!
                contentResolver.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                job.remember()
                runOnUiThread { toast(if (audio) "Saved to Music/VidComp" else "Saved to Movies/VidComp") }
            } catch (e: Exception) {
                uri?.let { contentResolver.delete(it, null, null) }
                job.saved = false
                runOnUiThread { toast("Could not save: ${e.message}") }
            }
            Jobs.changed()
        }
    }

    // ---------------------------------------------------------------- presets

    private fun editPresets() {
        val fields = ArrayList<Pair<EditText, EditText>>()
        val lines = column()
        fun add(p: Preset?) {
            val name = EditText(this).apply { hint = "Name (optional)"; setText(p?.name); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
            val mb = numberField(p?.let { plain(it.mb) } ?: "").apply { hint = "MB" }
            val pair = name to mb
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            line.addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            line.addView(mb, LinearLayout.LayoutParams(dp(72), WRAP_CONTENT))
            line.addView(label("✕", 18f, faint).apply {
                contentDescription = "Remove"
                gravity = Gravity.CENTER
                setOnClickListener { lines.removeView(line); fields.remove(pair) }
            }, LinearLayout.LayoutParams(dp(44), dp(48)))
            fields += pair
            lines.addView(line)
        }
        Preset.load(this).forEach { add(it) }
        val content = column().apply {
            addView(lines)
            addView(button("Add a size", false) { if (fields.size < Preset.MAX) add(null) else toast("There is room for ${Preset.MAX} sizes") }, margins(top = 8))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Presets").setView(ScrollView(this).apply { addView(padded(content)) })
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).setNeutralButton("Reset", null).create()
        dialog.show()
        // Dialogs made this way hide the keyboard unless told that they contain text fields.
        dialog.window!!.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            lines.removeAllViews()
            fields.clear()
            Preset.defaults.forEach { add(it) }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val used = fields.filter { (name, mb) -> name.text.isNotBlank() || mb.text.isNotBlank() }
            val wrong = used.firstOrNull { (_, mb) -> megabytes(mb) == null }
            if (wrong != null) {
                wrong.second.error = "Use a number like 20 or 8.5"
                wrong.second.requestFocus()
            } else {
                Preset.save(this, used.map { (name, mb) -> Preset(name.text.toString().trim().replace('\n', ' '), megabytes(mb)!!) })
                dialog.dismiss()
                showTop()
            }
        }
    }

    // ---------------------------------------------------------------- building blocks

    /** Keeps content away from the status bar, camera hole and gesture bar, plus a margin. */
    internal fun keepClear(v: View, margin: Int) = v.setOnApplyWindowInsetsListener { _, insets ->
        val m = dp(margin)
        if (Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(i.left + m, i.top + m, i.right + m, i.bottom + m)
        } else @Suppress("DEPRECATION") v.setPadding(insets.systemWindowInsetLeft + m, insets.systemWindowInsetTop + m,
            insets.systemWindowInsetRight + m, insets.systemWindowInsetBottom + m)
        insets
    }

    internal fun badge() = ImageView(this).apply { setImageResource(R.drawable.play) }
    internal fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    internal fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    internal fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    internal fun margins(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun padded(v: View) = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

    private fun numberField(value: String) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        setText(value)
    }

    internal fun label(value: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    internal fun button(value: String, primary: Boolean, click: () -> Unit) = Button(this).apply {
        text = value
        textSize = 16f
        isAllCaps = false
        stateListAnimator = null
        minHeight = dp(52)
        setTextColor(if (primary) Color.WHITE else ink)
        val shape = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(if (primary) accent else if (night) 0xFF3A3A40.toInt() else 0xFFE1E1E7.toInt()) }
        background = RippleDrawable(ColorStateList.valueOf(0x33808080), shape, null)
        setOnClickListener { click() }
    }
}
