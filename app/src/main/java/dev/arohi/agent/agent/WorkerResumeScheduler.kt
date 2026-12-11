package dev.arohi.agent.agent

import android.app.job.JobParameters
import android.app.job.JobService
import android.app.job.JobScheduler
import android.content.Context

/**
 * Worker resume is intentionally app-open and consent-only. The old persisted notification job
 * is cancelled on startup; it must never prompt for or resume a worker from the background.
 */
object WorkerResumeScheduler {
    const val JOB_ID = 741_031
    const val NOTIFICATION_ID = 741_031

    fun ensureScheduled(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        clearNotification(context)
    }

    fun clearNotification(context: Context) {
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        notifications?.cancel(NOTIFICATION_ID)
        notifications?.cancel(JOB_ID)
    }
}

/** Legacy persisted jobs are inert if Android delivers one that was already queued. */
class WorkerResumeJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean = false

    override fun onStopJob(params: JobParameters): Boolean = false
}
