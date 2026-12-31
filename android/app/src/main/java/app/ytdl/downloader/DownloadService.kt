package app.ytdl.downloader

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Foreground service so the download keeps going when the screen is off or the app is in the background. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    // Both are touched only on the main thread.
    private var lastStartId = 0
    private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            Downloader.cancel()
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        // Must be called for every startForegroundService(), otherwise Android kills the app.
        startForeground(NOTIF_PROGRESS, progressNotification("Подготовка…", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val url = intent?.getStringExtra(EXTRA_URL)
        if (url == null) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        val previous = job
        if (previous?.isActive == true && Downloader.state.value.busy) return START_NOT_STICKY
        val audio = intent.getBooleanExtra(EXTRA_AUDIO, false)
        val quality = Quality.entries.getOrElse(intent.getIntExtra(EXTRA_QUALITY, 0)) { Quality.Best }

        val myGeneration = ++generation
        job = scope.launch {
            previous?.join()
            val watcher = launch {
                Downloader.state.collectLatest { s ->
                    if (s.busy) {
                        val title = s.title.ifBlank { s.message }
                        val pct = (s.progress * 100).toInt()
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIF_PROGRESS, progressNotification(title, pct, s.phase != Phase.Downloading))
                    }
                }
            }
            Downloader.run(this@DownloadService, url, audio, quality)
            val s = Downloader.state.value
            watcher.cancelAndJoin()
            if (s.phase == Phase.Done || s.phase == Phase.Error) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(
                    NOTIF_DONE,
                    NotificationCompat.Builder(this@DownloadService, App.CH_DONE)
                        .setSmallIcon(R.drawable.ic_notification)
                        .setContentTitle(if (s.phase == Phase.Done) "Загрузка завершена" else "Ошибка загрузки")
                        .setContentText(if (s.phase == Phase.Done) s.title.ifBlank { s.message } else s.message)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(s.message))
                        .setContentIntent(openAppIntent())
                        .setAutoCancel(true)
                        .build(),
                )
            }
            withContext(Dispatchers.Main) {
                // Leave the service running if a newer download has already been accepted.
                if (myGeneration == generation) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(lastStartId)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ limits dataSync services to 6 hours a day; stop cleanly instead of crashing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Downloader.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(text: String, percent: Int, indeterminate: Boolean): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, App.CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Скачивание")
            .setContentText(text)
            .setProgress(100, percent, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Отмена", cancel)
            .build()
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_AUDIO = "audio"
        private const val EXTRA_QUALITY = "quality"
        private const val ACTION_CANCEL = "app.ytdl.downloader.CANCEL"
        private const val NOTIF_PROGRESS = 1
        private const val NOTIF_DONE = 2

        fun start(ctx: Context, url: String, audio: Boolean, quality: Quality) {
            val i = Intent(ctx, DownloadService::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_AUDIO, audio)
                .putExtra(EXTRA_QUALITY, quality.ordinal)
            ctx.startForegroundService(i)
        }
    }
}
