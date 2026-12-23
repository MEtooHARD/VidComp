package io.github.metoohard.vidcomp

import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.VideoView
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/** Choose the part of a file to keep, before it is compressed. Works like the trim window of the Windows version. */
@UnstableApi
internal class Trim(private val app: MainActivity, private val source: Source, private val done: () -> Unit) {
    private val grey = 0xFFB4B4BC.toInt()
    private val dialog = Dialog(app, android.R.style.Theme_Black_NoTitleBar)
    private val video = VideoView(app)
    private val badge = app.badge()
    private val note = app.label("♪", 120f, 0xFF3A3A40.toInt())
    private val bar = TrimBar(app)
    private val keep = app.label("Reading...", 14f, Color.WHITE)
    private val at = app.label("", 13f, grey)
    private val controls = ArrayList<View>()   // usable once the file has been read
    private val upright = ArrayList<View>()    // left out when the phone is held sideways, so the picture gets the room
    private lateinit var keepAll: View
    private var player: MediaPlayer? = null
    private var closed = false
    private var unreadable = false   // Android could not read the file's details, so go by the player

    private var duration = 0.0   // seconds, 0 until known
    private var frame = 0.0      // one frame's length, 0 for sound
    private var last = 0.0       // the last frame's time
    private var start = 0.0
    private var end = 0.0
    private var position = 0.0   // where the white line is: the frame on screen
    private var playing = false
    private var seeking = false
    private var seekSent = 0L
    private var wanted = -1L     // a seek waiting for the one before it to finish, in ms

    private val tick = object : Runnable {
        override fun run() {
            if (playing && player != null) {
                val now = video.currentPosition / 1000.0
                if (now >= end + frame / 2) stopAt(end)   // the end handle's frame was the last one
                else position = snap(now)
                update()
            }
            video.postDelayed(this, 30)
        }
    }

    fun show() {
        val title = LinearLayout(app).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(app.label(source.name, 16f, Color.WHITE, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(app.label("✕", 20f, Color.WHITE).apply {
                contentDescription = "Close"
                gravity = Gravity.CENTER
                setOnClickListener { close() }
            }, LinearLayout.LayoutParams(app.dp(48), app.dp(48)).apply { marginEnd = -app.dp(12) })
        }
        val screen = FrameLayout(app).apply {
            contentDescription = "Play or pause"
            addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(note, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            addView(badge, FrameLayout.LayoutParams(app.dp(64), app.dp(64), Gravity.CENTER))
            setOnClickListener { toggle() }
        }
        app.show(note, false)
        val info = LinearLayout(app).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(keep, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(at)
        }
        val marks = LinearLayout(app).apply {
            addView(app.button("Start here", false) { setStart() }.also { controls += it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = app.dp(8) })
            addView(app.button("End here", false) { setEnd() }.also { controls += it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        keepAll = app.button("Keep all", false) { start = 0.0; end = last; update() }
        val buttons = LinearLayout(app).apply {
            addView(keepAll, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = app.dp(8) })
            addView(app.button("Done", true) { finish() }.also { controls += it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        controls += listOf(bar, keepAll)
        controls.forEach { it.isEnabled = false }
        upright += listOf(title, info, buttons)
        val page = app.column().apply {
            setBackgroundColor(Color.BLACK)
            keepScreenOn = true
            addView(title)
            addView(screen, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = app.dp(4); bottomMargin = app.dp(12) })
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, app.dp(64)))
            addView(info, app.margins(top = 8))
            addView(marks, app.margins(top = 8))
            addView(buttons, app.margins(top = 8))
        }
        app.keepClear(page, 16)
        bar.moved = ::moved

        // Also comes here when the app is opened again: the player is gone by then and starts over.
        video.setOnPreparedListener {
            player = it
            seeking = false
            it.setOnSeekCompleteListener { seeking = false; nextSeek() }
            if (unreadable) begin(it.duration / 1000.0, 0.0, 0.0, it.videoWidth > 0)
            seek(position)
        }
        video.setOnCompletionListener { stopAt(end) }
        video.setOnErrorListener { _, _, _ ->
            app.toast("This phone cannot play that file")
            close()
            true
        }
        dialog.setContentView(page)
        dialog.setOnDismissListener {
            closed = true
            video.removeCallbacks(tick)
            video.stopPlayback()
            app.closed(this)
        }
        arrange()
        dialog.show()
        // White clock and battery on the black background.
        val window = dialog.window!!
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.setSystemBarsAppearance(0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        else @Suppress("DEPRECATION") { window.decorView.systemUiVisibility = 0 }
        video.setVideoURI(source.uri)
        video.post(tick)
        read()
    }

    /** Length, frame rate, and small pictures along the timeline, read in the background. */
    private fun read() = thread {
        try {
            MediaMetadataRetriever().use { r ->
                r.setDataSource(app, source.uri)
                fun number(key: Int) = r.extractMetadata(key)?.toDoubleOrNull() ?: 0.0
                val seconds = number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000
                val picture = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
                val frames = if (picture) number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT) else 0.0
                var fps = if (frames > 0) frames / (pictureSeconds().takeIf { it > 0 } ?: seconds) else 0.0
                if (picture && fps !in 1.0..1000.0) fps = 30.0
                if (seconds <= 0) throw Exception("no length")
                app.runOnUiThread { if (!closed) begin(seconds, fps, frames, picture) }
                if (!picture) return@thread
                for (i in bar.strip.indices) {
                    if (closed) return@thread
                    val b = try { r.getScaledFrameAtTime(((i + 0.5) * seconds / bar.strip.size * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 192, 192) } catch (e: Exception) { null }
                    app.runOnUiThread { bar.strip[i] = b; bar.invalidate() }
                }
            }
        } catch (e: Exception) {
            app.runOnUiThread {
                unreadable = true
                player?.let { begin(it.duration / 1000.0, 0.0, 0.0, it.videoWidth > 0) }
            }
        }
    }

    // The picture's own length: the file's can include sound that runs on longer.
    private fun pictureSeconds() = try {
        val x = MediaExtractor()
        try {
            x.setDataSource(app, source.uri, null)
            (0 until x.trackCount).map { x.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true && it.containsKey(MediaFormat.KEY_DURATION) }
                ?.getLong(MediaFormat.KEY_DURATION)?.div(1e6) ?: 0.0
        } finally { x.release() }
    } catch (e: Exception) { 0.0 }

    private fun begin(seconds: Double, fps: Double, frames: Double, picture: Boolean) {
        if (duration > 0 || seconds <= 0) return
        duration = seconds
        frame = if (fps > 0) 1 / fps else 0.0
        last = when {
            frame <= 0 -> duration
            frames > 0 -> min((frames - 1) * frame, duration)
            else -> max(0.0, Math.floor(duration / frame - 1 + 1e-6) * frame)
        }
        val cut = source.cut
        start = snap(cut?.start ?: 0.0)
        end = snap(cut?.end ?: duration)
        position = start
        bar.duration = duration
        app.show(note, !picture)
        controls.forEach { it.isEnabled = true }
        seek(position)
        update()
    }

    // On video every time is a frame's time, so what is shown is exactly what is kept.
    private fun snap(t: Double): Double {
        val x = t.coerceIn(0.0, last)
        return if (frame > 0) min(last, Math.round(x / frame) * frame) else x
    }

    private val atStart get() = start < max(frame / 2, 0.0005)
    private val atEnd get() = end >= last - max(frame / 2, 0.0005)
    private val kept get() = end + frame - start

    private fun update() {
        if (duration <= 0) return
        bar.start = start
        bar.end = end
        bar.position = position
        bar.invalidate()
        keep.text = if (atStart && atEnd) "Keeping all of it" else Cut(start, end, kept, 0, 0, 0.0).text
        at.text = "${clock(position)} / ${clock(duration)}"
        keepAll.isEnabled = !(atStart && atEnd)
        keepAll.alpha = if (keepAll.isEnabled) 1f else 0.5f
    }

    private fun moved(what: Int, t: Double) {
        if (duration <= 0) return
        pause()
        when (what) {
            0 -> { start = snap(min(t, end - SHORTEST)); position = start }
            1 -> { end = snap(max(t, start + SHORTEST)); position = end }
            else -> position = snap(t)
        }
        seek(position)
        update()
    }

    // Seeks that come in while one is running replace each other, so dragging never builds a backlog.
    private fun seek(t: Double) {
        wanted = ms(t)
        if (!seeking || SystemClock.uptimeMillis() - seekSent > 1000) nextSeek()
    }

    // Android shows the first frame at or after the time asked for. Half a frame early, as the trim itself is given,
    // so the picture is the frame that is kept: the frame's own time can be a fraction of a millisecond earlier than shown.
    private fun ms(t: Double) = max(0L, Math.round((t - frame / 2) * 1000))

    private fun nextSeek() {
        val p = player ?: return
        if (wanted < 0) return
        seeking = true
        seekSent = SystemClock.uptimeMillis()
        p.seekTo(wanted, MediaPlayer.SEEK_CLOSEST)   // exactly that frame, not the nearest full picture
        wanted = -1
    }

    private fun now() = if (playing) snap(video.currentPosition / 1000.0) else position

    // Also while playing: tap Start here when the good part begins.
    private fun setStart() {
        val t = now()
        if (t > end - SHORTEST) end = last
        start = snap(min(t, end - SHORTEST))
        update()
    }

    private fun setEnd() {
        val t = now()
        pause()
        if (t < start + SHORTEST) start = 0.0
        end = snap(max(t, start + SHORTEST))
        position = end
        seek(end)
        update()
    }

    private fun toggle() {
        if (player == null || duration <= 0) return
        if (playing) return pause()
        if (position < start - 0.0005 || position > end - max(frame, 0.05)) position = start   // at the end: from the start again
        playing = true
        wanted = -1
        player?.seekTo(ms(position), MediaPlayer.SEEK_CLOSEST)
        video.start()
        app.show(badge, false)
    }

    private fun pause() {
        if (!playing) return
        stopAt(now())
    }

    private fun stopAt(t: Double) {
        playing = false
        video.pause()
        position = t
        seek(t)   // lands exactly on the frame the line shows
        app.show(badge, true)
        update()
    }

    private fun finish() {
        if (duration <= 0) return
        pause()
        val half = frame / 2
        val from = if (atStart) 0.0 else max(0.0, start - half)
        source.cut = if (atStart && atEnd) null
            else Cut(start, end, kept, (from * 1e6).toLong(), if (atEnd) C.TIME_END_OF_SOURCE else ((end + half) * 1e6).toLong(),
                (if (atEnd) duration else end + half) - from)
        close()
        done()
    }

    /** The app is left: Android takes the player away. */
    fun leave() {
        pause()
        player = null
    }

    fun close() = dialog.dismiss()

    fun arrange() {
        val sideways = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        upright.forEach { app.show(it, !sideways) }
    }

    private companion object {
        const val SHORTEST = 0.1
    }
}

/** The timeline: handles around the part to keep, small pictures behind it, and a white line where the picture is from. */
@UnstableApi
internal class TrimBar(private val app: MainActivity) : View(app) {
    var duration = 1.0
    var start = 0.0
    var end = 1.0
    var position = 0.0
    val strip = arrayOfNulls<Bitmap>(10)
    var moved: ((Int, Double) -> Unit)? = null   // 0: start handle, 1: end handle, 2: the white line
    private val grip = app.dp(18).toFloat()
    private val reach = app.dp(14).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pictures = Paint(Paint.FILTER_BITMAP_FLAG)
    private var dragging = -1
    private var grabbed = 0f

    init { contentDescription = "Part to keep" }

    private val left get() = grip
    private val right get() = width - grip
    private fun x(t: Double) = (left + t / duration * (right - left)).toFloat()
    private fun time(x: Float) = ((x - left) / (right - left) * duration).coerceIn(0.0, duration)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // Dragging a handle near the screen's edge must not count as the back gesture.
        if (Build.VERSION.SDK_INT >= 29) systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
    }

    override fun onDraw(c: Canvas) {
        val top = app.dp(4).toFloat()
        val bottom = height - top
        val xs = x(start)
        val xe = x(end)
        paint.color = 0xFF3A3A40.toInt()
        c.drawRect(left, top, right, bottom, paint)
        val cell = (right - left) / strip.size
        for ((i, b) in strip.withIndex()) if (b != null) {
            val box = RectF(left + i * cell, top, left + (i + 1) * cell, bottom)
            val scale = max(box.width() / b.width, box.height() / b.height)   // fill the cell, cutting off the sides
            val w = box.width() / scale
            val h = box.height() / scale
            c.drawBitmap(b, Rect(((b.width - w) / 2).toInt(), ((b.height - h) / 2).toInt(), ((b.width + w) / 2).toInt(), ((b.height + h) / 2).toInt()), box, pictures)
        }
        if (!isEnabled) return

        paint.color = 0xB0000000.toInt()   // what is cut off is darker
        c.drawRect(left, top, xs, bottom, paint)
        c.drawRect(xe, top, right, bottom, paint)
        paint.color = app.accent
        val border = app.dp(3).toFloat()
        val round = app.dp(6).toFloat()
        c.drawRect(xs, top, xe, top + border, paint)
        c.drawRect(xs, bottom - border, xe, bottom, paint)
        c.drawRoundRect(xs - grip, top, xs, bottom, round, round, paint)
        c.drawRect(xs - round, top, xs, bottom, paint)
        c.drawRoundRect(xe, top, xe + grip, bottom, round, round, paint)
        c.drawRect(xe, top, xe + round, bottom, paint)
        paint.color = Color.WHITE
        val mark = app.dp(1).toFloat()
        val middle = height / 2f
        c.drawRect(xs - grip / 2 - mark, middle - app.dp(9), xs - grip / 2 + mark, middle + app.dp(9), paint)
        c.drawRect(xe + grip / 2 - mark, middle - app.dp(9), xe + grip / 2 + mark, middle + app.dp(9), paint)
        val xp = x(position)
        c.drawRoundRect(xp - mark * 1.5f, 0f, xp + mark * 1.5f, height.toFloat(), mark, mark, paint)
    }

    // 0: start handle, 1: end handle, 2: neither. Close together, the side touched decides.
    private fun hit(x: Float): Int {
        val xs = x(start)
        val xe = x(end)
        val nearStart = x in (xs - grip - reach)..(xs + reach)
        val nearEnd = x in (xe - reach)..(xe + grip + reach)
        return if (nearStart && nearEnd) (if (x < (xs + xe) / 2) 0 else 1) else if (nearStart) 0 else if (nearEnd) 1 else 2
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = hit(e.x)
                grabbed = when (dragging) { 0 -> e.x - x(start); 1 -> e.x - x(end); else -> 0f }   // a handle does not jump under the finger
                parent.requestDisallowInterceptTouchEvent(true)
                moved?.invoke(dragging, time(e.x - grabbed))
            }
            MotionEvent.ACTION_MOVE -> if (dragging >= 0) moved?.invoke(dragging, time(e.x - grabbed))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = -1
        }
        return true
    }
}
