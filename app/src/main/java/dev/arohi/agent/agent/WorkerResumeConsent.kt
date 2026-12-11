package dev.arohi.agent.agent

import android.content.Context
import dev.arohi.agent.data.ArohiJson
import dev.arohi.agent.data.Worker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * What the app remembers about the app-start resume question.
 *
 * A question is asked once per app run, and a decline stays remembered across runs so the same
 * worker is never asked about twice. An approval is one-use and never survives a restart.
 */
@Serializable
data class WorkerResumeConsentState(
    val prompted: Set<String> = emptySet(),
    val declined: Set<String> = emptySet(),
    val approved: Set<String> = emptySet(),
    val consumed: Set<String> = emptySet(),
    /** Workers and runs already reported in this app run, so recovery does not repeat itself. */
    val informed: Set<String> = emptySet(),
    /** Work the user explicitly chose to leave as it is; that choice is kept across restarts. */
    val handled: Set<String> = emptySet(),
    val pendingId: String? = null,
)

fun interface WorkerResumeConsentPersistence {
    fun save(state: WorkerResumeConsentState)
}

/** Stores the durable part of the consent state in the app's own preferences. */
class WorkerResumeConsent(context: Context) : WorkerResumeConsentPersistence {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(loadPersisted())
    val state: StateFlow<WorkerResumeConsentState> = _state
    private val controller = WorkerResumeConsentController(_state.value, this)

    fun startWatching(context: Context) {
        WorkerResumeScheduler.ensureScheduled(context.applicationContext)
    }

    /** Claims at most one unasked interrupted worker for the app's own question. */
    @Synchronized
    fun claimPrompt(workers: List<Worker>): Worker? = controller.claimPrompt(workers)

    @Synchronized
    fun acceptReply(text: String): WorkerResumeConsentController.Reply = controller.acceptReply(text)

    @Synchronized
    fun acceptReply(text: String, workerId: String): WorkerResumeConsentController.Reply =
        controller.acceptReply(text, workerId)

    fun hasPendingQuestion(): Boolean = controller.snapshot().pendingId != null

    /** True when the model may resume this worker right now. */
    @Synchronized
    fun canResume(workerId: String): Boolean = controller.canResume(workerId)

    /** Uses up this worker's one-time approval. */
    @Synchronized
    fun consumeApproval(workerId: String) = controller.consumeApproval(workerId)

    @Synchronized
    fun approvedWorkerId(): String? = controller.snapshot().approved.firstOrNull()

    fun clearNotification(context: Context) {
        WorkerResumeScheduler.clearNotification(context)
    }

    fun snapshot(): WorkerResumeConsentState = controller.snapshot()

    @Synchronized
    fun markInformed(ids: Set<String>) = controller.markInformed(ids)

    /** Persists a user decision not to resume this worker. */
    @Synchronized
    fun markDeclined(workerId: String) = controller.markDeclined(workerId)

    /** Remembers a user decision to leave this worker or run as it is. */
    @Synchronized
    fun markHandled(key: String) = controller.markHandled(key)

    /** Stops waiting for an answer about this worker, e.g. after the user chose to keep it. */
    @Synchronized
    fun clearPending(workerId: String) = controller.clearPending(workerId)

    /** Reads durable decline/consumption choices; unresolved prompts are eligible again after restart. */
    private fun loadPersisted(): WorkerResumeConsentState {
        val saved = runCatching {
            prefs.getString(STATE_KEY, null)?.let { ArohiJson.decodeFromString(WorkerResumeConsentState.serializer(), it) }
        }.getOrNull() ?: return WorkerResumeConsentState()
        // "Already reported" is session state; an explicit keep and a decline are kept across restarts.
        return WorkerResumeConsentState(declined = saved.declined, consumed = saved.consumed, handled = saved.handled)
    }

    @Synchronized
    override fun save(state: WorkerResumeConsentState) {
        val durable = state.copy(prompted = emptySet(), approved = emptySet(), informed = emptySet(), pendingId = null)
        prefs.edit().putString(STATE_KEY, ArohiJson.encodeToString(WorkerResumeConsentState.serializer(), durable)).apply()
        _state.value = state
    }

    private companion object {
        const val PREFS_NAME = "worker_resume_consent"
        const val STATE_KEY = "state"
    }
}

/** Pure decision logic, separate from Android storage so it can be tested as a unit. */
class WorkerResumeConsentController(
    initial: WorkerResumeConsentState = WorkerResumeConsentState(),
    private val persist: WorkerResumeConsentPersistence = WorkerResumeConsentPersistence {},
) {
    private var state = initial

    /** Claims at most one unasked interrupted worker for an app-start question. */
    @Synchronized
    fun claimPrompt(workers: List<Worker>): Worker? {
        val interrupted = workers.filter { it.status == Worker.INTERRUPTED }
        val pendingId = state.pendingId
        if (pendingId != null) {
            // One question at a time: wait for the reply unless that worker is gone.
            if (interrupted.any { it.id == pendingId }) return null
            update(state.copy(pendingId = null))
        }
        val next = interrupted.firstOrNull { it.id !in state.declined && it.id !in state.prompted } ?: return null
        update(state.copy(prompted = state.prompted + next.id, pendingId = next.id))
        return next
    }

    /** Accepts an ordinary natural agreement or refusal while the app's own question is pending. */
    @Synchronized
    fun acceptReply(text: String): Reply {
        val id = state.pendingId ?: return Reply.NONE
        return acceptReply(text, id)
    }

    /** A natural-language reply is applied only to the worker whose question is currently pending. */
    @Synchronized
    fun acceptReply(text: String, workerId: String): Reply {
        val id = state.pendingId ?: return Reply.NONE
        if (id != workerId) return Reply.NONE
        val normalized = normalize(text)
        if (normalized.isEmpty()) return Reply.NONE
        if (isNegative(normalized)) {
            update(state.copy(declined = state.declined + id, pendingId = null))
            return Reply.DECLINED
        }
        if (isAffirmative(normalized, text.contains('?') || text.contains('؟'))) {
            update(state.copy(approved = state.approved + id, pendingId = null))
            return Reply.APPROVED
        }
        return Reply.NONE
    }

    /** A startup-asked worker needs the app's recorded approval; every other worker keeps the old flow. */
    @Synchronized
    fun canResume(workerId: String): Boolean {
        if (workerId in state.declined) return false
        if (workerId in state.approved) return true
        // One answer approves one worker; a pending approval must not authorize a different one.
        if (state.approved.isNotEmpty()) return false
        if (workerId !in state.prompted) return true
        return false
    }

    /** Spends the one-time approval, so the same yes can never resume twice. */
    @Synchronized
    fun consumeApproval(workerId: String) {
        val approved = state.approved - workerId
        val consumed = if (workerId in state.approved) state.consumed + workerId else state.consumed
        val pending = if (state.pendingId == workerId) null else state.pendingId
        if (approved != state.approved || consumed != state.consumed || pending != state.pendingId) {
            update(state.copy(approved = approved, consumed = consumed, pendingId = pending))
        }
    }

    /** Remembers that the user was told about these workers/runs, so the same fact is not repeated. */
    @Synchronized
    fun markInformed(ids: Set<String>) {
        val fresh = ids - state.informed
        if (fresh.isNotEmpty()) update(state.copy(informed = state.informed + fresh))
    }

    /** Persists an explicit user choice to leave a failed or interrupted item unchanged. */
    @Synchronized
    fun markHandled(key: String) {
        if (key !in state.handled) update(state.copy(handled = state.handled + key))
    }

    /** Persists a refusal, so the same worker is never offered for resume again. */
    @Synchronized
    fun markDeclined(workerId: String) {
        if (workerId !in state.declined) update(state.copy(declined = state.declined + workerId))
    }

    @Synchronized
    fun clearPending(workerId: String) {
        if (state.pendingId == workerId) update(state.copy(pendingId = null))
    }

    @Synchronized
    fun snapshot(): WorkerResumeConsentState = state

    private fun update(value: WorkerResumeConsentState) {
        state = value
        persist.save(value)
    }

    enum class Reply { NONE, APPROVED, DECLINED }

    private fun normalize(value: String): String = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    /** Only a direct refusal or a command explicitly negated is a no. */
    private fun isNegative(value: String): Boolean {
        val tokens = value.split(' ')
        // "হ্যাঁ না" and "চালু করো না" end in a refusal; a leading "না," refuses the whole request.
        if (tokens.lastOrNull()?.let { it in NEGATIVE_WORDS } == true) return true
        if (value.startsWith("না ") || value.startsWith("no ") || value.startsWith("no, ")) return true
        return NEGATIVE_PHRASES.any { value.contains(it) }
    }

    /**
     * Consent is about meaning, not a magic token. A clear yes or an ordinary imperative can appear
     * inside a longer sentence; unrelated question words elsewhere must not erase that agreement.
     * An isolated question like "করে দিতে পারো?" is not consent.
     */
    private fun isAffirmative(value: String, hasQuestionMark: Boolean): Boolean {
        val tokens = value.split(' ')
        if (isNegative(value)) return false
        if (tokens.any { it in YES_WORDS }) return true
        if (hasQuestionMark || tokens.any { it in QUESTION_WORDS }) return false
        if (COMMAND_PHRASES.any { value.contains(it) }) return true
        return tokens.size <= 3 && tokens.any { it in BARE_COMMANDS }
    }

    private companion object {
        val YES_WORDS = setOf(
            "হ্যাঁ", "হ্যা", "হাঁ", "হা", "জি", "জ্বি", "আচ্ছা", "ঠিক", "ওকে", "হবে", "ok", "okay", "yes", "yeah", "yep", "sure", "alright",
        )
        val NEGATIVE_WORDS = setOf(
            "না", "নাহ", "নাই", "নেই", "থাম", "থামো", "থাক", "থাকবে", "বাদ", "বাতিল", "পরে",
            "no", "nope", "stop", "cancel", "later", "wait",
        )
        val NEGATIVE_PHRASES = listOf(
            "করো না", "কর না", "চালু করো না", "চালিও না", "দিও না", "দিয়ো না", "লাগবে না",
            "দরকার নেই", "এখন না", "বাদ দাও", "no thanks", "do not", "not now",
        )
        val QUESTION_WORDS = setOf(
            "কী", "কি", "কেন", "কেমনে", "কীভাবে", "কিভাবে", "কোথায়", "কখন", "কে", "কত", "কোনটা",
        )
        val COMMAND_PHRASES = listOf(
            "করে দাও", "করে দে", "করে দিও", "করে দেবে", "করে দিন", "করে ফেল", "কর দাও",
            "চালু করে", "চালু কর", "শুরু করে", "শুরু কর", "চালিয়ে যাও", "পারিস", "পারো",
            "go ahead", "do it", "carry on", "let s go", "resume", "start", "continue",
        )
        val BARE_COMMANDS = setOf("কর", "করো", "করে", "করতে", "কোরো", "চালু", "শুরু", "দাও", "দে", "চালাও")
    }
}
