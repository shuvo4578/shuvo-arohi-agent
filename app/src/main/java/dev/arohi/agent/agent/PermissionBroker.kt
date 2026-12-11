package dev.arohi.agent.agent

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.SystemClock
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.R
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** A risky sandbox command that waits for the user's answer. */
data class PermissionRequest(val id: Long, val title: String, val detail: String)

/** The user's answer for one risky sandbox command. */
enum class SandboxDecision { ALLOW_ONCE, ALLOW_SESSION, DENY }

/**
 * Asks the user about the small set of dangerous commands that run inside the Linux sandbox.
 * Every other agent action is confirmed in ordinary conversation instead, so this broker is
 * deliberately not used outside the sandbox. A session grant lives only as long as the current
 * chat session and never carries over to the next one.
 */
class PermissionBroker(private val context: Context) {
    private val _pending = MutableStateFlow<PermissionRequest?>(null)

    /** True when a risky command is waiting for an answer. */
    val pending: StateFlow<PermissionRequest?> = _pending

    private val _foreground = MutableStateFlow(false)
    private data class ActiveQuestion(
        val request: PermissionRequest,
        val deferred: CompletableDeferred<SandboxDecision>,
        val sessionId: String,
    )
    private data class QueuedQuestion(
        val sessionId: String,
        val command: String,
        val request: PermissionRequest,
        val deferred: CompletableDeferred<SandboxDecision>,
        val foregroundAtStart: Boolean,
    )
    private val waitingQuestions = ArrayDeque<QueuedQuestion>()
    @Volatile private var activeQuestion: ActiveQuestion? = null
    private var nextId = 1L

    private val grantLock = Any()
    private var sessionKey: String? = null
    private val sessionGrants = mutableSetOf<String>()

    /** Updates whether an Activity is visible; pending requests move between dialog and notification. */
    fun setForeground(foreground: Boolean) {
        _foreground.value = foreground
        val request = synchronized(grantLock) { activeQuestion?.request } ?: return
        if (foreground) cancelNotification() else showNotification(request)
    }

    /**
     * Binds the broker to the chat session in use. A new session drops every grant, and an open
     * question from the old session is denied so it can never approve a command in the new one.
     */
    fun startSession(sessionId: String) {
        val (expired, staleQueued, next) = synchronized(grantLock) {
            if (sessionId == sessionKey) return
            sessionKey = sessionId
            sessionGrants.clear()
            val staleActive = activeQuestion?.takeIf { it.sessionId != sessionId }
            if (staleActive != null) {
                activeQuestion = null
                _pending.value = null
            }
            val staleWaiting = waitingQuestions.filter { it.sessionId != sessionId }
            waitingQuestions.removeAll(staleWaiting.toSet())
            Triple(staleActive, staleWaiting, activeQuestion?.request)
        }
        expired?.deferred?.complete(SandboxDecision.DENY)
        staleQueued.forEach { it.deferred.complete(SandboxDecision.DENY) }
        if (expired != null) {
            cancelNotification()
            if (!_foreground.value) next?.let(::showNotification)
        }
    }

    /**
     * Suspends until the user answers. A command already allowed for this chat session runs
     * without asking again. Foreground waiting is bounded; background waiting is not.
     */
    suspend fun askSandbox(command: String, detail: String): SandboxDecision {
        val askerSession = synchronized(grantLock) { sessionKey } ?: return SandboxDecision.DENY
        if (hasSessionGrant(command)) return SandboxDecision.ALLOW_ONCE
        val deferred = CompletableDeferred<SandboxDecision>()
        val queued = synchronized(grantLock) {
            if (sessionKey != askerSession) return SandboxDecision.DENY
            val request = PermissionRequest(nextId++, "Run this command in the sandbox?", detail)
            QueuedQuestion(askerSession, command.trim(), request, deferred, _foreground.value).also { waitingQuestions.addLast(it) }
        }
        promoteNextQuestion()
        return try {
            val decision = awaitAnswer(deferred, queued.foregroundAtStart)
            val effective = synchronized(grantLock) {
                if (sessionKey != askerSession) return@synchronized SandboxDecision.DENY
                if (decision == SandboxDecision.ALLOW_SESSION) sessionGrants.add(command.trim())
                decision
            }
            if (effective == SandboxDecision.ALLOW_SESSION) {
                denyDuplicateQueuedCommands(queued.command, deferred)
            }
            effective
        } finally {
            val next = synchronized(grantLock) {
                waitingQuestions.remove(queued)
                if (activeQuestion?.request?.id == queued.request.id) {
                    activeQuestion = null
                    _pending.value = null
                }
                promoteNextLocked()
            }
            if (next != null) showPromotedQuestion(next) else cancelNotification()
        }
    }

    private fun hasSessionGrant(command: String): Boolean = synchronized(grantLock) {
        command.trim() in sessionGrants
    }

    private fun denyDuplicateQueuedCommands(command: String, except: CompletableDeferred<SandboxDecision>) {
        val duplicates = synchronized(grantLock) {
            val matches = waitingQuestions.filter { it.command == command && it.deferred !== except }
            waitingQuestions.removeAll(matches.toSet())
            matches
        }
        duplicates.forEach { it.deferred.complete(SandboxDecision.ALLOW_SESSION) }
    }

    private fun promoteNextQuestion() {
        val request = synchronized(grantLock) { promoteNextLocked() }
        if (request != null) showPromotedQuestion(request)
    }

    /** Must be called under [grantLock]. */
    private fun promoteNextLocked(): PermissionRequest? {
        while (waitingQuestions.isNotEmpty() && waitingQuestions.first().sessionId != sessionKey) {
            waitingQuestions.removeFirst().deferred.complete(SandboxDecision.DENY)
        }
        if (activeQuestion != null || waitingQuestions.isEmpty()) return null
        val queued = waitingQuestions.removeFirst()
        activeQuestion = ActiveQuestion(queued.request, queued.deferred, queued.sessionId)
        _pending.value = queued.request
        return queued.request
    }

    private fun showPromotedQuestion(request: PermissionRequest) {
        if (!_foreground.value) showNotification(request) else cancelNotification()
    }

    private suspend fun awaitAnswer(
        deferred: CompletableDeferred<SandboxDecision>,
        foregroundAtStart: Boolean,
    ): SandboxDecision {
        var remaining = if (foregroundAtStart) TIMEOUT_MILLIS else Long.MAX_VALUE
        while (true) {
            val wasForeground = _foreground.value && remaining != Long.MAX_VALUE
            val started = SystemClock.elapsedRealtime()
            val result = coroutineScope {
                val changed = async { _foreground.first { it != wasForeground } }
                val answerResult = if (wasForeground) {
                    withTimeoutOrNull(remaining) {
                        select<SandboxDecision?> {
                            deferred.onAwait { it }
                            changed.onAwait { null }
                        }
                    }
                } else {
                    select<SandboxDecision?> {
                        deferred.onAwait { it }
                        changed.onAwait { null }
                    }
                }
                changed.cancelAndJoin()
                answerResult
            }
            if (result != null) return result
            if (wasForeground) {
                remaining -= (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
                if (remaining <= 0L && _foreground.value) return SandboxDecision.DENY
            }
        }
    }

    fun answer(requestId: Long, decision: SandboxDecision) {
        val active = synchronized(grantLock) { activeQuestion?.takeIf { it.request.id == requestId } }
        active?.deferred?.complete(decision)
    }

    /** Resolves the current request from the user's own speech transcript, never model text. */
    fun answerFromVoice(transcript: String): Boolean {
        val request = synchronized(grantLock) { activeQuestion?.request } ?: return false
        val text = transcript.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ").trim()
        if (text.isBlank()) return false
        val deny = listOf("করো না", "দিয়ো না", "দিও না", "না", "deny", "don't", "do not", "cancel", "বাতিল")
        if (deny.any { phrase -> text == phrase || text.startsWith("$phrase ") || text.contains(" $phrase") }) {
            answer(request.id, SandboxDecision.DENY)
            return true
        }
        val session = listOf("সেশনজুড়ে", "পুরো সেশন", "this session", "for the session", "session")
        if (session.any { phrase -> text == phrase || text.startsWith("$phrase ") || text.contains(" $phrase") }) {
            answer(request.id, SandboxDecision.ALLOW_SESSION)
            return true
        }
        val allow = listOf("হ্যাঁ", "ঠিক আছে", "করো", "দাও", "অনুমতি দিচ্ছি", "চালাও", "allow", "yes", "go ahead")
        if (allow.any { phrase -> text == phrase || text.startsWith("$phrase ") || text.contains(" $phrase") }) {
            answer(request.id, SandboxDecision.ALLOW_ONCE)
            return true
        }
        return false
    }

    private fun showNotification(request: PermissionRequest) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val open = PendingIntent.getActivity(
            context,
            OPEN_REQUEST_CODE,
            Intent(context, dev.arohi.agent.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_arohi)
            .setContentTitle(tr("Risky sandbox command", "স্যান্ডবক্সে ঝুঁকিপূর্ণ কমান্ড"))
            .setContentText(request.title)
            .setStyle(Notification.BigTextStyle().bigText(listOf(request.title, request.detail).filter { it.isNotBlank() }.joinToString("\n")))
            .setContentIntent(open)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null as Icon?, tr("Deny", "না"), actionIntent(request, SandboxDecision.DENY)).build())
            .addAction(Notification.Action.Builder(null as Icon?, tr("Allow once", "একবার"), actionIntent(request, SandboxDecision.ALLOW_ONCE)).build())
            .addAction(Notification.Action.Builder(null as Icon?, tr("Session", "সেশন"), actionIntent(request, SandboxDecision.ALLOW_SESSION)).build())
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            (context.applicationContext as? ArohiApp)?.log?.error(TAG, "Permission notification could not be shown", e)
        }
    }

    private fun actionIntent(request: PermissionRequest, decision: SandboxDecision): PendingIntent = PendingIntent.getBroadcast(
        context,
        (request.id * 3 + decision.ordinal).toInt(),
        Intent(context, PermissionActionReceiver::class.java)
            .putExtra(EXTRA_REQUEST_ID, request.id)
            .putExtra(EXTRA_DECISION, decision.name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun cancelNotification() {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    private companion object {
        const val TAG = "Permission"
        const val CHANNEL = "permission"
        const val NOTIFICATION_ID = 2
        const val OPEN_REQUEST_CODE = 3
        const val TIMEOUT_MILLIS = 120_000L
    }
}

/** Receives the explicit Deny, Allow once and Session actions for the current request. */
class PermissionActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getLongExtra(EXTRA_REQUEST_ID, -1L)
        val decision = intent.getStringExtra(EXTRA_DECISION)
            ?.let { name -> SandboxDecision.entries.firstOrNull { it.name == name } }
            ?: SandboxDecision.DENY
        if (requestId > 0L) (context.applicationContext as ArohiApp).permissions.answer(requestId, decision)
    }
}

private const val EXTRA_REQUEST_ID = "permission_request_id"
private const val EXTRA_DECISION = "permission_decision"
