package io.github.metoohard.vidcomp

import android.app.Dialog
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.media.MediaPlayer
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.VideoView
import androidx.media3.common.util.UnstableApi

/** Plays a result over the whole screen, so it can be judged before it is shared or saved. */
@UnstableApi
internal class Preview(private val app: MainActivity, private val job: Job) {
    private val grey = 0xFFB4B4BC.toInt()
    private val dialog = Dialog(app, android.R.style.Theme_Black_NoTitleBar)
    private val video = VideoView(app)
    private val badge = app.badge()
    private val bar = SeekBar(app).apply {
        progressTintList = ColorStateList.valueOf(app.accent)
        thumbTintList = ColorStateList.valueOf(app.accent)
    }
    private val time = app.label("", 13f, grey)
    private val save = app.button("Save", false) { app.save(job) }
    private val upright = ArrayList<View>()   // left out when the phone is held sideways, so the picture gets the room
    private var player: MediaPlayer? = null
    private var position = 0
    private var playing = true
    private var dragging = false

    private val tick = object : Runnable {
        override fun run() {
            if (playing && !dragging && video.isPlaying) {
                position = video.currentPosition
                bar.progress = position
            }
            val now = "${clock(bar.progress)} / ${clock(bar.max)}"
            if (time.text.toString() != now) time.text = now
            app.show(badge, !playing)
            video.postDelayed(this, 200)
        }
    }

    fun show() {
        val title = LinearLayout(app).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(app.label(job.name, 16f, Color.WHITE, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(app.label("✕", 20f, Color.WHITE).apply {
                contentDescription = "Close"
                gravity = Gravity.CENTER
                setOnClickListener { close() }
            }, LinearLayout.LayoutParams(app.dp(48), app.dp(48)).apply { marginEnd = -app.dp(12) })
        }
        val screen = FrameLayout(app).apply {
            contentDescription = "Play or pause"
            addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            if (job.mime.startsWith("audio/")) addView(app.label("♪", 120f, 0xFF3A3A40.toInt()), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            addView(badge, FrameLayout.LayoutParams(app.dp(64), app.dp(64), Gravity.CENTER))
            setOnClickListener { toggle() }
        }
        val details = app.label(job.text, 14f, grey)
        val seek = LinearLayout(app).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(bar, LinearLayout.LayoutParams(0, app.dp(48), 1f).apply { marginStart = -app.dp(12) })
            addView(time)
        }
        val buttons = LinearLayout(app).apply {
            addView(app.button("Share", true) { pause(); app.share(listOf(job)) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = app.dp(8) })
            addView(save, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val reuse = app.button("Use in a new task", false) { close(); app.reuse(job) }
        upright += listOf(title, details, buttons, reuse)
        val page = app.column().apply {
            setBackgroundColor(Color.BLACK)
            keepScreenOn = true
            addView(title)
            addView(screen, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = app.dp(4); bottomMargin = app.dp(8) })
            addView(details)
            addView(seek)
            addView(buttons, app.margins(top = 4))
            addView(reuse, app.margins(top = 8))
        }
        app.keepClear(page, 16)

        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(b: SeekBar) { dragging = true }
            override fun onProgressChanged(b: SeekBar, value: Int, byUser: Boolean) {}
            override fun onStopTrackingTouch(b: SeekBar) {
                dragging = false
                position = b.progress
                player?.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)   // small videos have few full pictures, so "near" could be far off
            }
        })
        // Also comes here when the app is opened again: the player is gone by then and starts over.
        video.setOnPreparedListener {
            player = it
            bar.max = it.duration
            it.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
            if (playing) video.start()
        }
        video.setOnCompletionListener {
            playing = false
            position = 0
            bar.progress = bar.max
        }
        video.setOnErrorListener { _, _, _ ->
            app.toast("This phone cannot play the result")
            close()
            true
        }
        dialog.setContentView(page)
        dialog.setOnDismissListener {
            video.removeCallbacks(tick)
            video.stopPlayback()
            app.closed(this)
        }
        arrange()
        refresh()
        dialog.show()
        // White clock and battery on the black background.
        val window = dialog.window!!
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.setSystemBarsAppearance(0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        else @Suppress("DEPRECATION") { window.decorView.systemUiVisibility = 0 }
        video.setVideoPath(job.file!!.path)
        video.post(tick)
    }

    private fun toggle() {
        if (player == null) return
        playing = !playing
        if (playing) video.start() else video.pause()
        app.show(badge, !playing)
    }

    private fun pause() { if (playing) toggle() }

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

    fun refresh() = app.showSaved(save, job)

    private fun clock(ms: Int) = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
}
