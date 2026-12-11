package dev.arohi.agent.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.chat.ChatLog
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.CronJob
import dev.arohi.agent.data.CronStore
import dev.arohi.agent.data.ScriptTask
import dev.arohi.agent.data.SettingsStore
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.ZonedDateTime

/**
 * Runs the saved cron jobs at their time. One system alarm is kept for the earliest job;
 * runs missed while the phone was off are caught up once, the next time the app wakes.
 */
class CronScheduler(
    private val context: Context,
    private val cron: CronStore,
    private val skills: SkillStore,
    private val skillRunner: SkillRunner,
    private val agent: AgentCore,
    private val workers: WorkerRunner,
    private val chat: ChatLog,
    private val settings: SettingsStore,
    private val log: AppLog,
) {
    private val running = Mutex()

    /** Adds or updates a job and sets its next run. Throws [CronFormatException] on a bad schedule. */
    suspend fun save(job: CronJob): CronJob {
        val saved = job.copy(nextRun = if (job.enabled) nextRun(job.schedule) else null)
        cron.save(saved)
        arm()
        return saved
    }

    /** Returns false when the ID is unknown. Throws [CronFormatException] on a bad stored schedule. */
    suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
        val job = cron.get(id) ?: return false
        cron.reschedule(id, enabled, if (enabled) nextRun(job.schedule) else null)
        arm()
        return true
    }

    /** Returns false when the ID is unknown. */
    suspend fun remove(id: String): Boolean {
        val removed = cron.remove(id)
        arm()
        return removed
    }

    /** Runs one job right away, whatever its schedule. Returns false when the ID is unknown. */
    suspend fun runNow(id: String): Boolean {
        val job = cron.get(id) ?: return false
        running.withLock { execute(job) }
        return true
    }

    /** Runs every job whose time has come, then sets the alarm for the next one. */
    suspend fun runDue() {
        running.withLock {
            val now = System.currentTimeMillis()
            cron.list()
                .filter { it.enabled && it.nextRun != null && it.nextRun <= now }
                .forEach { job ->
                    val next = try {
                        nextRun(job.schedule)
                    } catch (e: CronFormatException) {
                        log.error(TAG, "Job '${job.name}' has a bad schedule and was switched off", e)
                        null
                    }
                    // The next run is stored first, so a crash mid-run cannot repeat the job forever.
                    cron.reschedule(job.id, enabled = next != null, nextRun = next)
                    execute(job)
                }
        }
        arm()
    }

    /** Points the system alarm at the earliest next run, or cancels it when no job is on. */
    suspend fun arm() {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, CronAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val next = cron.list().filter { it.enabled }.mapNotNull { it.nextRun }.minOrNull()
        when {
            next == null -> alarms.cancel(intent)
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms() ->
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, intent)
            // Without the exact-alarm permission the run may be some minutes late.
            else -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, intent)
        }
    }

    private suspend fun execute(job: CronJob) {
        var outcome = attempt(job)
        if (outcome.retry) {
            log.warn(TAG, "Job '${job.name}' failed, trying once more: ${outcome.text}")
            delay(RETRY_DELAY_MS)
            outcome = attempt(job)
        }
        cron.recordRun(job.id, System.currentTimeMillis(), outcome.ok, outcome.text)
        if (outcome.ok) {
            log.info(TAG, "Job '${job.name}' ran: ${outcome.text}")
        } else {
            log.error(TAG, "Job '${job.name}' failed: ${outcome.text}")
        }
        val status = if (outcome.ok) tr("ran", "চলেছে") else tr("failed", "ব্যর্থ")
        chat.addNote("${tr("Cron job", "ক্রন জব")} '${job.name}' $status: ${outcome.text}")
    }

    private suspend fun attempt(job: CronJob): Outcome {
        if (settings.current().killSwitch) return Outcome(false, "The kill switch is on")
        return when (job.kind) {
            CronJob.AGENT -> {
                agent.sendText(job.payload)
                Outcome(true, "Prompt sent to the agent")
            }
            CronJob.SCRIPT -> runScript(job.payload)
            CronJob.WORKER -> try {
                val worker = workers.start(job.name.take(MAX_WORKER_NAME_CHARS), job.payload)
                Outcome(true, "Worker ${worker.id} started; this says nothing yet about its task")
            } catch (e: WorkerException) {
                Outcome(false, e.message ?: "The worker could not be started")
            }
            else -> Outcome(false, "Unknown job kind '${job.kind}'")
        }
    }

    private suspend fun runScript(payload: String): Outcome {
        val task = ScriptTask.decode(payload) ?: return Outcome(false, "The job's script details are damaged")
        val skill = skills.get(task.skill) ?: return Outcome(false, "Skill '${task.skill}' is not installed")
        if (!skill.active) return Outcome(false, "Skill '${task.skill}' is switched off")
        return try {
            val result = skillRunner.run(task.skill, task.script, task.args, SCRIPT_TIMEOUT_SECONDS)
            val output = result.output.trim().takeLast(MAX_RESULT_CHARS)
            when (result.exitCode) {
                0 -> Outcome(true, output.ifEmpty { "Finished with no output" })
                null -> Outcome(false, "Timed out after $SCRIPT_TIMEOUT_SECONDS seconds. $output")
                else -> Outcome(false, "Exit code ${result.exitCode}. $output", retry = true)
            }
        } catch (e: SkillException) {
            Outcome(false, e.message ?: "The script could not be found")
        } catch (e: IOException) {
            Outcome(false, "The script could not be started: ${e.message}", retry = true)
        }
    }

    private fun nextRun(schedule: String): Long? =
        CronSchedule.parse(schedule).next(ZonedDateTime.now())?.toInstant()?.toEpochMilli()

    private class Outcome(val ok: Boolean, val text: String, val retry: Boolean = false)

    private companion object {
        const val TAG = "cron"
        const val SCRIPT_TIMEOUT_SECONDS = 300
        const val RETRY_DELAY_MS = 5_000L
        const val MAX_RESULT_CHARS = 500
    }
}

/** Fires when the alarm of the earliest cron job goes off. */
class CronAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = runDueJobs(context, goAsync())
}

/** Sets the alarm again after a restart or an app update, since both clear it. */
class CronBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in WAKE_ACTIONS) runDueJobs(context, goAsync())
    }

    private companion object {
        val WAKE_ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}

/** A receiver may only hold the system for a few seconds; a longer job goes on in the app's own scope. */
private const val RECEIVER_HOLD_MS = 8_000L

private fun runDueJobs(context: Context, pending: BroadcastReceiver.PendingResult) {
    val app = context.applicationContext as ArohiApp
    val work = app.scope.launch { app.cronScheduler.runDue() }
    app.scope.launch {
        try {
            withTimeoutOrNull(RECEIVER_HOLD_MS) { work.join() }
        } finally {
            pending.finish()
        }
    }
}
