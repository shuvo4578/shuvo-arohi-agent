package dev.arohi.agent.agent

import android.content.ContentValues
import dev.arohi.agent.chat.Role
import dev.arohi.agent.data.ArohiDb
import dev.arohi.agent.data.LessonStore
import dev.arohi.agent.data.MemoryStore
import dev.arohi.agent.data.SessionStore
import dev.arohi.agent.data.mapRows
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Memory extraction state, including the last concrete failure and endpoint availability. */
data class ExtractionStatus(
    val lastExtractionAt: Long?,
    val completedJobCount: Int,
    val failedJobCount: Int,
    val lastError: String?,
    val configured: Boolean,
)

enum class ExtractionRunState { NO_NEW_INPUT, COMPLETED, FAILED }

data class ExtractionRunResult(
    val state: ExtractionRunState,
    val memoryChanges: Int = 0,
    val error: String? = null,
) {
    val succeeded: Boolean get() = state != ExtractionRunState.FAILED
}

/** Runs durable session extraction away from the voice socket and retries failed jobs. */
class MemoryPipeline(
    private val db: ArohiDb,
    private val sessions: SessionStore,
    private val memory: MemoryStore,
    private val lessons: LessonStore,
    private val extractor: MemoryExtractor,
    private val files: InstructionFiles,
    private val userProfileLimits: suspend () -> dev.arohi.agent.data.FileLimits,
    private val isConfigured: suspend () -> Boolean,
    private val log: dev.arohi.agent.data.AppLog,
) {
    private val mutex = Mutex()

    suspend fun extract(sessionId: String, finalize: Boolean = false, retryJobId: Long? = null): Boolean =
        extractWithResult(sessionId, finalize, retryJobId).succeeded

    suspend fun extractWithResult(
        sessionId: String,
        finalize: Boolean = false,
        retryJobId: Long? = null,
    ): ExtractionRunResult = mutex.withLock {
        val session = withContext(Dispatchers.IO) {
            db.readableDatabase.rawQuery("SELECT extracted_upto_id, summary FROM sessions WHERE id = ?", arrayOf(sessionId)).use {
                if (it.moveToFirst()) it.getLong(0) to it.getString(1) else null
            }
        } ?: return ExtractionRunResult(ExtractionRunState.FAILED, error = "Session not found")
        val pending = sessions.messages(sessionId).filter { it.id > session.first && it.role != Role.SYSTEM }
        if (pending.isEmpty() && !finalize) {
            if (retryJobId != null) withContext(Dispatchers.IO) {
                db.writableDatabase.execSQL(
                    "UPDATE memory_jobs SET status = 'done', last_error = NULL WHERE id = ? AND status = 'retry'",
                    arrayOf<Any>(retryJobId),
                )
            }
            return ExtractionRunResult(ExtractionRunState.NO_NEW_INPUT)
        }
        if (!isConfigured()) {
            if (retryJobId != null) {
                recordFailure(retryJobId, IllegalStateException("Memory LLM endpoint or model is not configured"))
            }
            log.warn(TAG, "Memory extraction skipped: endpoint URL or model is not configured")
            return ExtractionRunResult(ExtractionRunState.FAILED, error = "Memory LLM endpoint or model is not configured")
        }
        val input = pending.joinToString("\n") { "${it.role.name.lowercase()}: ${it.text}" }.take(MAX_INPUT_CHARS)
        val jobId = withContext(Dispatchers.IO) {
            retryJobId?.also { id ->
                db.writableDatabase.execSQL(
                    "UPDATE memory_jobs SET status = 'running', last_error = NULL WHERE id = ? AND status = 'retry'",
                    arrayOf<Any>(id),
                )
            } ?: createJob(sessionId, if (finalize) "finalize" else "extract")
        }
        try {
            val result = if (input.isBlank()) Extraction(session.second, emptyList()) else extractor.extract(input, session.second)
            if (result.rejectedCount > 0) {
                log.warn(TAG, "Memory extraction dropped ${result.rejectedCount} invalid candidate(s)")
            }
            if (result.unknownSourceCount > 0) {
                log.warn(TAG, "Memory extraction treated ${result.unknownSourceCount} unknown source label(s) as conversation")
            }
            val knownTexts = memory.list().map { it.text.trim().lowercase() }.toMutableSet()
            val processedKeys = mutableSetOf<String>()
            var memoryChanges = 0
            val profileFacts = mutableListOf<String>()
            result.memories.forEach { candidate ->
                val cleanText = candidate.text.trim()
                val key = "${candidate.kind}:${candidate.key.trim().lowercase()}"
                if (!processedKeys.add(key)) return@forEach
                val duplicate = cleanText.lowercase() in knownTexts ||
                    memory.search(cleanText, 30, semantic = false, kind = candidate.kind).any { it.text.equals(cleanText, ignoreCase = true) }
                val existing = memory.search(candidate.key, 30, semantic = false, kind = candidate.kind)
                    .firstOrNull { candidate.key in it.tags || it.text.contains(candidate.key, ignoreCase = true) }
                if (!duplicate && (existing == null || !existing.text.equals(cleanText, ignoreCase = true))) {
                    val newId = memory.add(
                        cleanText,
                        (existing?.tags.orEmpty() + candidate.key).distinct(),
                        candidate.kind,
                        candidate.source,
                        trust = if (candidate.source == "user_said" || candidate.source == "conversation") "high" else "low",
                        importance = candidate.importance,
                    )
                    if (existing != null) memory.markSuperseded(existing.id, newId)
                    memoryChanges++
                    knownTexts += cleanText.lowercase()
                }
                if (isUserProfileFact(candidate.kind, candidate.source, candidate.userProfile, cleanText)) {
                    profileFacts += cleanText
                }
            }
            if (profileFacts.isNotEmpty()) files.updateUserProfile(profileFacts, userProfileLimits())
            if (finalize && input.isNotBlank()) {
                val episode = result.summary.ifBlank { input.take(300) }
                if (episode.trim().lowercase() !in knownTexts) {
                    memory.add(episode, listOf("session", sessionId), kind = "episode", source = "conversation", importance = 2)
                    memoryChanges++
                }
            }
            withContext(Dispatchers.IO) {
                val database = db.writableDatabase
                database.beginTransaction()
                try {
                    // A rewind changes the base id. Writing this summary then would describe deleted text.
                    val currentBase = database.rawQuery(
                        "SELECT extracted_upto_id FROM sessions WHERE id = ?",
                        arrayOf(sessionId),
                    ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
                    if (currentBase == session.first) {
                        val cursorId = pending.maxOfOrNull { it.id } ?: session.first
                        database.execSQL(
                            "UPDATE sessions SET summary = ?, extracted_upto_id = ?, finalized = ? WHERE id = ?",
                            arrayOf<Any>(result.summary, cursorId, if (finalize) 1 else 0, sessionId),
                        )
                    } else {
                        log.warn(TAG, "Memory summary for session $sessionId was dropped: the conversation was rewound")
                    }
                    database.execSQL("UPDATE memory_jobs SET status = 'done', last_error = NULL WHERE id = ?", arrayOf<Any>(jobId))
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            }
            ExtractionRunResult(ExtractionRunState.COMPLETED, memoryChanges)
        } catch (e: CancellationException) {
            try {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    db.writableDatabase.execSQL(
                        "UPDATE memory_jobs SET status = 'retry', attempts = attempts + 1, last_error = ?, next_run = ? WHERE id = ?",
                        arrayOf<Any>("Job stopped", System.currentTimeMillis(), jobId),
                    )
                }
            } catch (recordError: Exception) {
                log.error(TAG, "Could not persist retry after cancellation for session $sessionId", recordError)
            }
            throw e
        } catch (e: Exception) {
            recordFailure(jobId, e)
            log.warn(TAG, "Memory extraction failed for session $sessionId: ${e.message}")
            ExtractionRunResult(ExtractionRunState.FAILED, error = e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun status(): ExtractionStatus = withContext(Dispatchers.IO) {
        val counts = db.readableDatabase.rawQuery(
            STATUS_QUERY,
            null,
        ).mapRows { row ->
            ExtractionStatus(
                lastExtractionAt = if (row.isNull(0)) null else row.getLong(0),
                completedJobCount = row.getInt(1),
                failedJobCount = row.getInt(2),
                lastError = if (row.isNull(3)) null else row.getString(3),
                configured = false,
            )
        }.single()
        counts.copy(configured = isConfigured())
    }

    suspend fun retryDue(limit: Int = 4) {
        val jobs = withContext(Dispatchers.IO) {
            db.readableDatabase.rawQuery(
                "SELECT id, session_id, kind FROM memory_jobs WHERE status = 'retry' AND next_run <= ? ORDER BY created LIMIT ?",
                arrayOf(System.currentTimeMillis().toString(), limit.toString()),
            ).use { cursor ->
                buildList { while (cursor.moveToNext()) add(Triple(cursor.getLong(0), cursor.getString(1), cursor.getString(2))) }
            }
        }
        jobs.forEach { (jobId, sessionId, kind) -> extract(sessionId, finalize = kind == "finalize", retryJobId = jobId) }
    }

    suspend fun saveVerifiedLesson(trigger: String, mistake: String, fix: String, evidence: String) {
        lessons.saveVerified(trigger, mistake, fix, evidence)
    }

    private fun createJob(sessionId: String, kind: String): Long {
        val now = System.currentTimeMillis()
        return db.writableDatabase.insertOrThrow("memory_jobs", null, ContentValues().apply {
            put("session_id", sessionId)
            put("kind", kind)
            put("status", "running")
            put("created", now)
            put("next_run", now)
        })
    }

    private fun recordFailure(id: Long, error: Exception) {
        db.writableDatabase.execSQL(
            "UPDATE memory_jobs SET status = 'retry', attempts = attempts + 1, last_error = ?, next_run = ? WHERE id = ?",
            arrayOf<Any>(error.message.orEmpty().take(500), System.currentTimeMillis() + RETRY_DELAY_MS, id),
        )
    }

    internal companion object {
        const val STATUS_QUERY = "SELECT MAX(CASE WHEN status = 'done' THEN created END), COUNT(CASE WHEN status = 'done' THEN 1 END), COUNT(CASE WHEN status = 'retry' THEN 1 END), (SELECT last_error FROM memory_jobs WHERE status = 'retry' ORDER BY created DESC LIMIT 1) FROM memory_jobs"
        const val TAG = "MemoryPipeline"
        const val MAX_INPUT_CHARS = 24_000
        const val RETRY_DELAY_MS = 60_000L
    }
}
