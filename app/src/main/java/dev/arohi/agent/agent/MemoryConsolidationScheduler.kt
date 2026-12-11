package dev.arohi.agent.agent

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import java.time.ZonedDateTime

/** Schedules a persistent charging-constrained job for overnight consolidation. */
object MemoryConsolidationScheduler {
    const val FIRST_JOB_ID = 741_029
    const val SECOND_JOB_ID = 741_030
    private const val TAG = "MemoryPower"

    fun ensureScheduled(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val pending = scheduler.allPendingJobs.map { it.id }
        if (FIRST_JOB_ID in pending || SECOND_JOB_ID in pending) return
        val now = ZonedDateTime.now()
        if (!schedule(context, FIRST_JOB_ID, delayUntilNextRun(now))) {
            schedule(context, SECOND_JOB_ID, delayUntilNextRun(now))
        }
    }

    fun scheduleNext(context: Context, currentJobId: Int): Boolean {
        val nextId = if (currentJobId == FIRST_JOB_ID) SECOND_JOB_ID else FIRST_JOB_ID
        val now = ZonedDateTime.now()
        val delay = delayUntilFollowingWindow(now)
        return schedule(context, nextId, delay)
    }

    private fun delayUntilNextRun(now: ZonedDateTime): Long =
        NightConsolidationWindow.millisUntilNextRun(now)

    private fun delayUntilFollowingWindow(now: ZonedDateTime): Long =
        NightConsolidationWindow.millisUntilFollowingWindow(now)

    private fun schedule(context: Context, jobId: Int, delayMillis: Long): Boolean {
        val builder = JobInfo.Builder(jobId, ComponentName(context, MemoryConsolidationJobService::class.java))
            .setRequiresCharging(true)
            .setPersisted(true)
        if (delayMillis > 0L) builder.setMinimumLatency(delayMillis)
        val result = context.getSystemService(JobScheduler::class.java).schedule(builder.build())
        if (result != JobScheduler.RESULT_SUCCESS) {
            (context.applicationContext as? dev.arohi.agent.ArohiApp)?.log?.error(
                TAG,
                "Could not schedule night memory consolidation",
            )
        }
        return result == JobScheduler.RESULT_SUCCESS
    }
}
