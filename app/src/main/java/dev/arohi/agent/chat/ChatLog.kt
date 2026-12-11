package dev.arohi.agent.chat

import dev.arohi.agent.data.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch

/**
 * The conversation on screen. Typed text and speech transcripts from both sides all end up
 * here as text messages, and finished messages are saved to the current session.
 */
class ChatLog(private val sessions: SessionStore, private val scope: CoroutineScope) {
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages

    private val _sessionId = MutableStateFlow("")
    val sessionId: StateFlow<String> = _sessionId

    private val lock = Any()
    private var nextId = 1L

    /** Exact ids a rewind dropped; message ordering can differ from id ordering for speech transcripts. */
    private val removedMessageIds = mutableSetOf<Long>()

    /** Saves run one after another, so a rewind can wait for earlier writes before deleting. */
    @Volatile private var saveChain: Job? = null
    private val persistenceMutex = Mutex()

    /** App-level hook for durable background memory extraction; called after each user turn is saved. */
    var onUserTurnSaved: suspend (String, Long, Boolean) -> Unit = { _, _, _ -> }
    var onUserTurnStarted: () -> Unit = {}
    private var userTurnsSinceHook = 0
    private var openUser: ChatMessage? = null
    private var openAgent: ChatMessage? = null

    /** True when the open user message began while the agent was still talking. */
    private var userBargedIn = false

    /** Loads [id], or the newest session, or a fresh one when nothing exists yet. */
    suspend fun open(id: String? = null) {
        val target = id?.takeIf { sessions.exists(it) } ?: sessions.latest() ?: sessions.create()
        val stored = sessions.messages(target)
        val maxId = sessions.maxMessageId()
        // An existing session opens with its last 6 messages, including on app restart.
        val recent = stored.takeLast(SESSION_OPEN_MESSAGES)
        synchronized(lock) {
            closeOpenMessages()
            nextId = maxOf(nextId, maxId + 1)
            removedMessageIds.clear()
            _sessionId.value = target
            _messages.value = recent
            userTurnsSinceHook = 0
        }
    }

    /** Switches to an empty session, reusing one that was never written to. */
    suspend fun startNew() {
        finalizeCurrentSession()
        val target = sessions.latestEmpty() ?: sessions.create()
        synchronized(lock) {
            closeOpenMessages()
            _sessionId.value = target
            _messages.value = emptyList()
            removedMessageIds.clear()
            userTurnsSinceHook = 0
        }
    }

    /**
     * Deletes a session with all its messages. When it is the one on screen, the newest session
     * left (or a fresh one) is shown instead. Returns false when the id is unknown.
     */
    suspend fun delete(id: String): Boolean {
        val wasOpen = synchronized(lock) {
            if (_sessionId.value != id) return@synchronized false
            // Unfinished messages are dropped, not saved: their session is about to go.
            openUser = null
            openAgent = null
            userBargedIn = false
            _sessionId.value = ""
            _messages.value = emptyList()
            true
        }
        val removed = sessions.delete(id)
        if (wasOpen) open()
        return removed
    }

    /** Adds a typed user message and returns its id. */
    fun addTyped(text: String): Long = synchronized(lock) {
        onUserTurnStarted()
        closeOpenMessages()
        val message = ChatMessage(nextId++, Role.USER, text, System.currentTimeMillis())
        _messages.value += message
        persist(message)
        message.id
    }

    /** Adds a completed text reply from the selected primary agent and persists it in this session. */
    fun addAgentText(text: String) = synchronized(lock) {
        closeOpenMessages()
        val reply = text.trim()
        if (reply.isEmpty()) return@synchronized
        val message = ChatMessage(nextId++, Role.AGENT, reply, System.currentTimeMillis())
        _messages.value += message
        persist(message)
    }

    /** A short note from the app itself (errors, connection changes). Not saved. */
    fun addNote(text: String) = synchronized(lock) {
        _messages.value += ChatMessage(nextId++, Role.SYSTEM, text, System.currentTimeMillis())
    }

    /**
     * Removes [messageId] and everything shown after it from this conversation, including the
     * stored rows. It changes the chat only: files, tools and memory are never rolled back.
     */
    suspend fun rewindFrom(messageId: Long): Boolean {
        val removed: List<Long>
        val session: String
        val pendingSave: Job?
        synchronized(lock) {
            val list = _messages.value
            val index = list.indexOfFirst { it.id == messageId }
            if (index < 0) return false
            // Unfinished speech before the chosen message is kept; later partials are removed.
            val open = listOfNotNull(openUser, openAgent)
            openUser = null
            openAgent = null
            userBargedIn = false
            open.forEach { message ->
                if (list.indexOfFirst { it.id == message.id } in 0 until index) finish(message)
            }
            val openAfter = open.filterNot { message -> list.indexOfFirst { it.id == message.id } in 0 until index }
            removed = (list.drop(index).map { it.id } + openAfter.map { it.id }).distinct()
            // A late save for any removed message must not write it back.
            removedMessageIds += removed
            _messages.value = list.take(index)
            session = _sessionId.value
            userTurnsSinceHook = 0
            pendingSave = saveChain
        }
        pendingSave?.join()
        persistenceMutex.withLock {
            if (session.isNotEmpty()) sessions.deleteMessages(session, removed)
        }
        return true
    }

    fun onUserSpeech(chunk: String) = synchronized(lock) {
        if (chunk.isEmpty()) return
        onUserTurnStarted()
        val now = System.currentTimeMillis()
        val agent = openAgent
        val user = openUser
        when {
            // The agent has been talking for a while, so this is the user cutting in.
            agent != null && now - agent.timeMillis > LATE_TRANSCRIPT_MILLIS && !userBargedIn -> {
                closeOpenMessages()
                userBargedIn = true
                openUser = append(ChatMessage(nextId++, Role.USER, chunk, now, spoken = true, partial = true))
            }
            user != null -> openUser = replace(user.copy(text = user.text + chunk))
            // The transcript of what the user said arrived after the reply started: put it first.
            agent != null -> {
                val message = ChatMessage(nextId++, Role.USER, chunk, agent.timeMillis - 1, spoken = true, partial = true)
                _messages.value = _messages.value.flatMap { if (it.id == agent.id) listOf(message, it) else listOf(it) }
                openUser = message
            }
            else -> openUser = append(ChatMessage(nextId++, Role.USER, chunk, now, spoken = true, partial = true))
        }
    }

    fun onAgentSpeech(chunk: String) = synchronized(lock) {
        if (chunk.isEmpty()) return
        val agent = openAgent
        openAgent = if (agent == null) {
            append(ChatMessage(nextId++, Role.AGENT, chunk, System.currentTimeMillis(), spoken = true, partial = true))
        } else {
            replace(agent.copy(text = agent.text + chunk))
        }
    }

    /** The user cut the agent off: its message ends where it was. */
    fun onInterrupted() = synchronized(lock) {
        if (userBargedIn) {
            openAgent?.let(::finish)
            openAgent = null
        } else {
            closeOpenMessages()
        }
    }

    fun onTurnComplete() = synchronized(lock) { closeOpenMessages() }

    /**
     * Recent conversation as (isUser, text) turns for re-seeding a new connection. Consecutive
     * messages from one side are merged and the result starts with a user turn. Messages with
     * an id of [beforeId] or later are left out.
     */
    fun history(maxChars: Int, beforeId: Long): List<Pair<Boolean, String>> {
        val turns = ArrayDeque<Pair<Boolean, String>>()
        var used = 0
        for (message in _messages.value.asReversed()) {
            if (message.role == Role.SYSTEM || message.text.isBlank() || message.id >= beforeId) continue
            if (used + message.text.length > maxChars) break
            used += message.text.length
            val isUser = message.role == Role.USER
            val first = turns.firstOrNull()
            if (first != null && first.first == isUser) {
                turns[0] = isUser to (message.text + "\n" + first.second)
            } else {
                turns.addFirst(isUser to message.text)
            }
        }
        while (turns.isNotEmpty() && !turns.first().first) turns.removeFirst()
        return turns
    }

    private fun append(message: ChatMessage): ChatMessage {
        _messages.value += message
        return message
    }

    private fun replace(message: ChatMessage): ChatMessage {
        _messages.value = _messages.value.map { if (it.id == message.id) message else it }
        return message
    }

    private fun closeOpenMessages() {
        openUser?.let(::finish)
        openAgent?.let(::finish)
        openUser = null
        openAgent = null
        userBargedIn = false
    }

    private fun finish(message: ChatMessage) {
        val text = message.text.trim()
        if (text.isEmpty()) {
            _messages.value = _messages.value.filterNot { it.id == message.id }
            return
        }
        persist(replace(message.copy(text = text, partial = false)))
    }

    private fun persist(message: ChatMessage) {
        val session = _sessionId.value
        if (session.isEmpty() || isRemoved(message.id)) return
        val previous = saveChain
        saveChain = scope.launch {
            previous?.join()
            // A rewind or a session switch may have happened while this save waited its turn.
            val saved = persistenceMutex.withLock {
                if (_sessionId.value != session || isRemoved(message.id)) return@withLock false
                sessions.save(session, message)
                true
            }
            if (saved && message.role == Role.USER && !message.partial) {
                val trigger = synchronized(lock) {
                    userTurnsSinceHook++
                    if (userTurnsSinceHook >= EXTRACT_EVERY_TURNS) {
                        userTurnsSinceHook = 0
                        true
                    } else false
                }
                onUserTurnSaved(session, message.id, trigger)
            }
        }
    }

    private fun isRemoved(messageId: Long): Boolean = synchronized(lock) { messageId in removedMessageIds }

    /** Requests a background final extraction without blocking voice playback or the live socket. */
    fun finalizeCurrentSession() {
        val session = _sessionId.value
        if (session.isNotEmpty()) scope.launch { onSessionFinalized(session) }
    }

    var onSessionFinalized: suspend (String) -> Unit = {}

    private companion object {
        const val SESSION_OPEN_MESSAGES = 6
        const val EXTRACT_EVERY_TURNS = 8
        /** A user transcript this soon after the reply began belongs to the same turn. */
        const val LATE_TRANSCRIPT_MILLIS = 1500L
    }
}
