package io.github.metoohard.vidcomp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.util.UnstableApi
import kotlin.concurrent.thread

/** Works through the jobs, also while the window is closed or the screen is off. */
@UnstableApi
class CompressService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private lateinit var awake: PowerManager.WakeLock
    private var working = false

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        Jobs.open(this)
        notifications.createNotificationChannel(NotificationChannel("progress", "Progress", NotificationManager.IMPORTANCE_LOW))
        notifications.createNotificationChannel(NotificationChannel("done", "Finished", NotificationManager.IMPORTANCE_DEFAULT))
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vidcomp:work")
        awake.setReferenceCounted(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, progress("Starting...", 0), if (Build.VERSION.SDK_INT >= 35)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        notifications.cancel(2)
        work()
        return START_NOT_STICKY
    }

    private fun work() {
        if (working) return
        working = true
        awake.acquire(6 * 60 * 60 * 1000L)
        thread {
            while (true) {
                val job = Jobs.next() ?: break
                Jobs.changed()
                main.post { follow(job) }
                try {
                    Compressor(this, job).run()
                } catch (e: Throwable) {
                    if (e !is Cancelled) Log.e("VidComp", "Failed", e)
                    job.text = if (e is Cancelled) "Cancelled" else "Failed: " + (e.message ?: e.javaClass.simpleName)
                    job.state = State.STOPPED
                    job.folder.deleteRecursively()
                }
                Jobs.changed()
            }
            main.post {
                working = false
                if (Jobs.all.any { it.state == State.WAITING }) work()   // added in the last moment
                else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    if (Jobs.listener == null) notifications.notify(2, finished())
                    stopSelf()
                }
            }
        }
    }

    private fun follow(job: Job) {
        if (job.state != State.RUNNING) return
        notifications.notify(1, progress(job.name, job.percent))
        main.postDelayed({ follow(job) }, 1000)
    }

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun progress(title: String, percent: Int) = Notification.Builder(this, "progress").setSmallIcon(R.drawable.notification)
        .setContentTitle(title).setContentText("Compressing").setProgress(100, percent, percent == 0).setOngoing(true).setContentIntent(open()).build()

    private fun finished() = Notification.Builder(this, "done").setSmallIcon(R.drawable.notification)
        .setContentTitle("Finished compressing").setContentText("Tap to share or save").setAutoCancel(true).setContentIntent(open()).build()

    // Android allows six hours of this a day.
    override fun onTimeout(startId: Int, fgsType: Int) {
        Jobs.all.forEach { it.cancelled = true }
        stopSelf()
    }

    override fun onDestroy() {
        awake.release()
        super.onDestroy()
    }
}
