package dev.spektracam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * 1.5.195 (Tom: "a reminder can pop up later"): photos that are still not developed [AFTER_MS] after Safelight was left
 * (Android stopped it, or Develop later is on) are brought up once. A tap opens the camera and develops them as they were shot.
 */
object DevelopReminder {
    const val EXTRA = "developWaiting"
    const val AFTER_MS = 30L * 60 * 1000
    private const val JOB_ID = 7105
    const val NOTE_ID = 7106
    private const val CHANNEL = "develop"

    /** (Re)starts the wait. */
    fun schedule(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java) ?: return
        runCatching {
            js.schedule(JobInfo.Builder(JOB_ID, ComponentName(c, DevelopReminderJob::class.java))
                .setMinimumLatency(AFTER_MS).setOverrideDeadline(2 * AFTER_MS).setPersisted(true).build())
        }
    }

    fun cancel(c: Context) {
        c.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        c.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID)
    }

    /** The reminder, if photos still wait. While Safelight is open the shoot screen shows them itself. */
    fun remind(c: Context) {
        val n = ShotStore.list(ShotStore.root(c)).size
        if (n == 0 || Updater.inForeground) return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, Tr.t("Photos to develop"), NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(c, MainActivity::class.java).putExtra(EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(c, NOTE_ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = Tr.t("Tap to develop them with the look and settings they were shot with")
        runCatching {
            nm.notify(NOTE_ID, Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_update)
                .setContentTitle(Tr.t("Photos to develop") + ": $n").setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(tap).setAutoCancel(true).build())
        }
    }
}

class DevelopReminderJob : android.app.job.JobService() {
    override fun onStartJob(p: android.app.job.JobParameters): Boolean { DevelopReminder.remind(applicationContext); return false }
    override fun onStopJob(p: android.app.job.JobParameters) = false
}
