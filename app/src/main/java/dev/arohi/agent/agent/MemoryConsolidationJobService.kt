package dev.arohi.agent.agent

import android.app.job.JobParameters
import android.app.job.JobService
import dev.arohi.agent.ArohiApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import java.time.ZonedDateTime

/** Runs durable, charging-constrained memory consolidation outside a broadcast callback. */
class MemoryConsolidationJobService : JobService() {
    private val stateLock = Any()
    private val jobs = mutableMapOf<Int, Job>()
    private val parameters = mutableMapOf<Int, JobParameters>()

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as ArohiApp
        val jobId = params.jobId
        val runningJob = app.scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (NightConsolidationWindow.isNight(ZonedDateTime.now())) {
                    if (!app.consolidateMemorySessions()) {
                        // Failed extractions stay retryable through memory_jobs; the next window continues.
                        app.log.warn(TAG, "Night memory consolidation will continue in the next window")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.log.error(TAG, "Night memory consolidation failed", e)
            } finally {
                val ownsJob = synchronized(stateLock) {
                    if (jobs[jobId] === coroutineContext[Job]) {
                        jobs.remove(jobId)
                        parameters.remove(jobId)
                        true
                    } else {
                        false
                    }
                }
                // onStopJob won ownership when the system stopped the job; it reschedules on its own.
                if (ownsJob) {
                    val scheduled = MemoryConsolidationScheduler.scheduleNext(this@MemoryConsolidationJobService, jobId)
                    jobFinished(params, !scheduled)
                }
            }
        }
        synchronized(stateLock) {
            jobs.remove(jobId)?.cancel()
            parameters[jobId] = params
            jobs[jobId] = runningJob
        }
        runningJob.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        synchronized(stateLock) {
            if (parameters[jobId] == params) {
                jobs.remove(jobId)?.cancel()
                parameters.remove(jobId)
            }
        }
        // Keep the job pending so the system runs it again when charging is available.
        return true
    }

    private companion object {
        const val TAG = "MemoryPower"
    }
}
