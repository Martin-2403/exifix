package com.example.exifix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that runs scan, apply and undo jobs so they keep going with the screen
 * off. Progress goes to [Session.progress] and to an ongoing notification with a Cancel action.
 * Cancel is cooperative: the current file is always finished, never interrupted mid-write.
 */
class JobService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running = false
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Session.cancelRequested = true
            Session.progress.value = Session.progress.value.copy(message = "Cancelling after the current file…")
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        val request = Session.pendingJob
        Session.pendingJob = null
        createChannels()
        ServiceCompat.startForeground(
            this,
            ONGOING_ID,
            progressNotification("Starting…", 0, 0, ""),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (request == null || running) {
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        running = true
        Session.cancelRequested = false
        scope.launch {
            val runner = JobRunner(applicationContext, ::report)
            val summary = try {
                // An interrupted photo write (app killed, power loss) is settled before anything else.
                report("Checking for interrupted writes", 0, 0, "")
                val recovery = runner.recover(request as? JobRequest.Recover)
                when {
                    request is JobRequest.Recover -> recovery ?: JobSummary(JobSummary.Kind.RECOVER, "Nothing to repair")
                    recovery?.kind == JobSummary.Kind.FAILED && request !is JobRequest.Scan -> recovery.copy(
                        title = "Write blocked",
                        note = recovery.note + " Settle it first (see the dialog).",
                    )
                    else -> {
                        val result = when (request) {
                            is JobRequest.Scan -> runner.scan(request)
                            is JobRequest.Apply -> runner.apply(request)
                            is JobRequest.Undo -> runner.undo()
                            is JobRequest.Recover -> error("handled above")
                        }
                        if (recovery == null) result else result.copy(
                            recoveryNote = "${recovery.title}: ${recovery.note}",
                            recoveryOk = recovery.kind != JobSummary.Kind.FAILED,
                        )
                    }
                }
            } catch (ex: Exception) {
                Log.e("Exifix", "job failed", ex)
                JobSummary(JobSummary.Kind.FAILED, "Job failed", note = ex.message ?: ex.javaClass.simpleName)
            }
            Session.lastResult = summary
            Session.progress.value = Progress(running = false, message = summary.asText())
            Session.cancelRequested = false
            notifyDone(summary.asText())
            running = false
            ServiceCompat.stopForeground(this@JobService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun report(title: String, done: Int, total: Int, message: String) {
        Session.progress.value = Progress(true, title, done, total, message)
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotify > 400) {
            lastNotify = now
            getSystemService(NotificationManager::class.java)
                .notify(ONGOING_ID, progressNotification(title, done, total, message))
        }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(title: String, done: Int, total: Int, message: String): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, JobService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_exifix)
            .setContentTitle(if (total > 0) "$title  $done / $total" else title)
            .setContentText(message)
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(contentIntent())
            .addAction(0, "Cancel", cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notifyDone(summary: String) {
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_exifix)
            .setContentTitle("Exifix finished")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        getSystemService(NotificationManager::class.java).notify(DONE_ID, n)
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_PROGRESS, "Progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished jobs", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_CANCEL = "com.example.exifix.CANCEL"
        private const val CHANNEL_PROGRESS = "progress"
        private const val CHANNEL_DONE = "done"
        private const val ONGOING_ID = 1
        private const val DONE_ID = 2

        fun start(context: Context, request: JobRequest) {
            Session.pendingJob = request
            Session.cancelRequested = false
            Session.progress.value = Progress(running = true, title = "Starting…")
            ContextCompat.startForegroundService(context, Intent(context, JobService::class.java))
        }
    }
}
