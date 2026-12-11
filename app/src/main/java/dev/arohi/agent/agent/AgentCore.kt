package dev.arohi.agent.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import dev.arohi.agent.chat.AgentProblem
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.chat.ChatLog
import dev.arohi.agent.chat.LinkState
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.data.ChatMode
import dev.arohi.agent.data.SettingsStore
import dev.arohi.agent.live.FunctionCall
import dev.arohi.agent.live.LiveEvent
import dev.arohi.agent.live.LiveSetup
import dev.arohi.agent.live.LiveSocket
import dev.arohi.agent.live.MicCapture
import dev.arohi.agent.live.MicUnavailableException
import dev.arohi.agent.live.ModelFamily
import dev.arohi.agent.live.VoicePlayer
import dev.arohi.agent.live.needsHistoryFlag
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.min
import okhttp3.OkHttpClient

/**
 * The voice agent: keeps a Gemini Live session open, walks the model fallback chain when a
 * model fails, plays the agent's voice, streams the microphone and runs tool calls.
 */
class AgentCore(
    private val context: Context,
    private val settings: SettingsStore,
    private val vault: SecretVault,
    private val chat: ChatLog,
    private val files: InstructionFiles,
    private val tools: ToolRegistry,
    private val log: AppLog,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    /** The mode the user selected; voice work is refused while Manager is selected. */
    private val mode: () -> ChatMode,
    /** Durable measured events. Null keeps the old behaviour, e.g. in small tests. */
    private val runEvents: RunEventRecorder? = null,
) {
    /** Extra text appended to the system instruction on every connection (time, memory, skills). */
    var extraContext: suspend () -> String = { "" }

    /** Receives only the user's own speech transcript, for pending permission and worker approvals. */
    var onUserTranscript: (String) -> Unit = {}

    /** Offers a user reply to the app's pending interrupted-worker consent question. */
    var onUserReply: (String) -> Boolean = { false }

    /** Sends an agent-authored question through the voice model, not as app metadata. */
    fun askUser(text: String) {
        val live = socket.takeIf { _link.value == LinkState.CONNECTED }
        if (live != null && live.sendText(text)) {
            thinking.value = true
            return
        }
        synchronized(lock) { pendingFacts.addLast(text) }
        // If voice is selected but not connected, connect so the recovery question is delivered.
        if (mode() == ChatMode.VOICE) start(withMic = false)
    }

    private val mic = MicCapture()
    private val player = VoicePlayer()

    private val _link = MutableStateFlow(LinkState.OFFLINE)
    val link: StateFlow<LinkState> = _link

    private val _activeModel = MutableStateFlow("")

    /** The model the current session is running on; empty when offline. */
    val activeModel: StateFlow<String> = _activeModel

    private val _micOn = MutableStateFlow(false)
    val micOn: StateFlow<Boolean> = _micOn

    private val thinking = MutableStateFlow(false)

    private val _problem = MutableStateFlow<AgentProblem?>(null)

    /** Why the last start or the microphone did not work; null once the agent is started or stopped again. */
    val problem: StateFlow<AgentProblem?> = _problem

    val state: StateFlow<AgentState> =
        combine(_link, player.speaking, thinking, _micOn) { link, speaking, isThinking, micOn ->
            when {
                link == LinkState.OFFLINE -> AgentState.OFFLINE
                link != LinkState.CONNECTED -> AgentState.CONNECTING
                speaking -> AgentState.SPEAKING
                isThinking -> AgentState.THINKING
                micOn -> AgentState.LISTENING
                else -> AgentState.IDLE
            }
        }.stateIn(scope, SharingStarted.Eagerly, AgentState.OFFLINE)

    /** Live audio level 0..1 of whoever is talking, for the orb. */
    val level: StateFlow<Float> =
        combine(player.speaking, player.level, mic.level) { speaking, out, input -> if (speaking) out else input }
            .stateIn(scope, SharingStarted.Eagerly, 0f)

    val running: Boolean get() = runJob?.isActive == true

    private val lock = Any()
    private val pendingTexts = ArrayDeque<Pair<Long, String>>()
    private val pendingFacts = ArrayDeque<String>()
    private var runJob: Job? = null
    private var socket: LiveSocket? = null
    private var resumeHandle: String? = null
    private var resumeModel: String? = null
    private var activeRun: RunHandle? = null

    /** Starts the agent if it is not running. With [withMic] it also starts listening. */
    fun start(withMic: Boolean) {
        if (mode() != ChatMode.VOICE) return
        synchronized(lock) {
            if (running) {
                if (withMic) setMic(true)
                return
            }
            val previous = runJob
            runJob = scope.launch {
                previous?.join()
                _problem.value = null
                if (withMic) setMic(true)
                try {
                    connectLoop()
                } finally {
                    _link.value = LinkState.OFFLINE
                    _activeModel.value = ""
                    _micOn.value = false
                    thinking.value = false
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            runJob?.cancel()
            pendingTexts.clear()
            resumeHandle = null
            resumeModel = null
            // A stopped session must not look connected, or a new message goes to a closing socket.
            _link.value = LinkState.OFFLINE
            _activeModel.value = ""
        }
        setMic(false)
        _problem.value = null
        player.stop()
    }

    /** Turns listening on or off. Without the microphone permission it stays off. */
    fun setMic(on: Boolean) {
        if (on && mode() != ChatMode.VOICE) return
        if (on && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            chat.addNote(tr("Microphone permission is needed to listen.", "শোনার জন্য মাইক্রোফোনের অনুমতি দরকার।"))
            _micOn.value = false
            _problem.value = AgentProblem.MIC_BLOCKED
            return
        }
        if (on && _problem.value == AgentProblem.MIC_BLOCKED) _problem.value = null
        _micOn.value = on
        if (!on) {
            val live = synchronized(lock) { socket }
            live?.sendAudioStreamEnd()
            mic.stop()
        }
    }

    /** Sends a typed message. The reply is spoken and also shown as text. */
    fun sendText(text: String) {
        if (mode() != ChatMode.VOICE) return
        if (onUserReply(text)) {
            chat.addTyped(text)
            return
        }
        val id = chat.addTyped(text)
        val live = socket.takeIf { _link.value == LinkState.CONNECTED }
        if (live != null && live.sendText(text)) {
            thinking.value = true
            return
        }
        synchronized(lock) { pendingTexts.addLast(id to text) }
        start(withMic = false)
    }

    /**
     * Drops the chosen user message and everything after it, then starts a fresh session from
     * the kept history. Files and tools are not rolled back.
     */
    fun rewindAndSend(boundaryId: Long, text: String) {
        if (mode() != ChatMode.VOICE) return
        scope.launch {
            stop()
            synchronized(lock) { pendingTexts.removeAll { it.first >= boundaryId } }
            if (chat.rewindFrom(boundaryId)) {
                sendText(text)
            } else {
                chat.addNote(tr("Could not rewind: that message is no longer in this conversation.", "পেছনে ফেরা যায়নি: বার্তাটি এই কথোপকথনে নেই।"))
            }
        }
    }

    /**
     * Gives the agent a fact from the app itself, such as the result of background work. It is
     * not shown in the chat. Without a connection it waits and is sent on the next one.
     */
    fun tellAgent(text: String) {
        val live = socket.takeIf { _link.value == LinkState.CONNECTED }
        if (live != null && live.sendText(text)) {
            thinking.value = true
            return
        }
        synchronized(lock) {
            pendingFacts.addLast(text)
            while (pendingFacts.size > MAX_PENDING_FACTS) pendingFacts.removeFirst()
        }
        // App events should get a spoken/text answer even when voice mode was idle.
        if (mode() == ChatMode.VOICE) start(withMic = false)
    }

    /** Nudges a running agent so it says something. */
    fun poke() {
        val live = socket.takeIf { _link.value == LinkState.CONNECTED } ?: return
        if (live.sendText(POKE_PROMPT)) thinking.value = true
    }

    private suspend fun connectLoop() {
        activeRun = runEvents?.start(RunKind.VOICE, "Voice conversation")
        // The measured way this session ended; a normal return is a real stop, not a success.
        var endState = RunState.FAILED
        var endDetail = "voice session ended"
        try {
        var index = 0
        var failedRounds = 0
        var networkFailures = 0
        while (true) {
            val config = settings.current()
            if (config.chatMode != ChatMode.VOICE) {
                endState = RunState.CANCELLED
                endDetail = "voice mode was turned off"
                return
            }
            if (config.killSwitch) {
                chat.addNote(tr("Kill switch is on. Turn it off in Settings to start.", "কিল সুইচ চালু আছে। শুরু করতে Settings থেকে বন্ধ করুন।"))
                endDetail = "the kill switch was on"
                return
            }
            val key = vault.get(SecretVault.GEMINI_API_KEY)
            if (key.isNullOrBlank()) {
                chat.addNote(tr("Add your Gemini API key in AI Models first.", "আগে AI Models-এ Gemini API key দিন।"))
                _problem.value = AgentProblem.API_KEY_MISSING
                endDetail = "the Gemini API key is missing"
                return
            }
            val models = config.voice.models.filter { it.enabled && it.name.isNotBlank() }.map { it.name }
            if (models.isEmpty()) {
                chat.addNote(tr("No voice model is enabled in AI Models.", "AI Models-এ কোনো ভয়েস মডেল চালু নেই।"))
                _problem.value = AgentProblem.FAILED
                endDetail = "no voice model was enabled"
                return
            }
            val model = models[index.coerceAtMost(models.lastIndex)]
            val usedHandle = resumeHandle != null && resumeModel == model
            if (_link.value == LinkState.OFFLINE) _link.value = LinkState.CONNECTING

            val end = runSession(model, config, key)
            _activeModel.value = ""
            when {
                end.planned -> _link.value = LinkState.RECONNECTING
                "API key not valid" in end.reason -> {
                    log.error(TAG, "API key rejected")
                    chat.addNote(tr("The Gemini API key is not valid.", "Gemini API key সঠিক নয়।"))
                    _problem.value = AgentProblem.FAILED
                    return
                }
                end.setupDone -> {
                    failedRounds = 0
                    networkFailures = 0
                    log.warn(TAG, "Session on $model dropped (${end.code}): ${end.reason}")
                    _link.value = LinkState.RECONNECTING
                    delay(RECONNECT_DELAY_MILLIS)
                }
                usedHandle -> {
                    // The saved handle may have expired; try this model again from our own history.
                    resumeHandle = null
                    _link.value = LinkState.RECONNECTING
                }
                end.network -> {
                    // No route to the server: keep the same model and wait for the network.
                    networkFailures++
                    if (networkFailures == 1) log.warn(TAG, "Network problem: ${end.reason}")
                    _link.value = LinkState.RECONNECTING
                    delay(min(MAX_NETWORK_WAIT_MILLIS, RECONNECT_DELAY_MILLIS shl min(networkFailures, 5)))
                }
                else -> {
                    log.warn(TAG, "Model $model failed to start (${end.code}): ${end.reason}")
                    _link.value = LinkState.RECONNECTING
                    index++
                    if (index >= models.size) {
                        index = 0
                        failedRounds++
                        if (failedRounds >= MAX_FAILED_ROUNDS) {
                            chat.addNote(tr("Could not connect: ", "সংযোগ হয়নি: ") + end.reason)
                            _problem.value = AgentProblem.FAILED
                            endDetail = end.reason
                            return
                        }
                        delay(RECONNECT_DELAY_MILLIS * failedRounds * 2)
                    }
                }
            }
        }
        } catch (e: kotlinx.coroutines.CancellationException) {
            endState = RunState.CANCELLED
            endDetail = "voice session stopped"
            throw e
        } catch (e: Exception) {
            endState = RunState.FAILED
            endDetail = e.message ?: e.javaClass.simpleName
            throw e
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { activeRun?.finish(endState, endDetail) }
            activeRun = null
        }
    }

    private class SessionEnd(
        val setupDone: Boolean,
        val planned: Boolean,
        /** True when the connection failed below the API (no network, DNS, TLS). */
        val network: Boolean,
        val code: Int?,
        val reason: String,
    )

    private suspend fun runSession(model: String, config: AppSettings, key: String): SessionEnd = coroutineScope {
        val family = ModelFamily.of(model)
        val handle = resumeHandle.takeIf { resumeModel == model }
        val firstPendingId = synchronized(lock) { pendingTexts.firstOrNull()?.first } ?: Long.MAX_VALUE
        val history = if (handle == null) chat.history(HISTORY_CHARS, firstPendingId) else emptyList()
        val instruction = listOf(files.systemPrompt(), extraContext()).filter { it.isNotBlank() }.joinToString("\n\n")
        val setup = LiveSetup.build(
            model = model,
            config = config.voice,
            systemInstruction = instruction,
            tools = tools.voiceTools().map { it.declaration() },
            resumeHandle = handle,
            seedHistory = history.isNotEmpty(),
        )
        val live = LiveSocket(http)
        var setupDone = false
        var planned = false
        var timedOut = false
        val toolJobs = HashMap<String, Job>()
        try {
            live.connect(config.voice.baseUrl, config.voice.apiVersion, key, setup)
            launch {
                delay(SETUP_TIMEOUT_MILLIS)
                if (!setupDone) {
                    timedOut = true
                    live.abort()
                }
            }
            var end: SessionEnd? = null
            for (event in live.events) {
                when (event) {
                    LiveEvent.SetupComplete -> {
                        setupDone = true
                        player.start(scope)
                        if (history.isNotEmpty()) live.sendHistory(history, turnComplete = family.needsHistoryFlag)
                        socket = live
                        _activeModel.value = model
                        _link.value = LinkState.CONNECTED
                        log.info(TAG, "Connected to $model" + if (handle != null) " (resumed)" else "")
                        flushPending(live)
                        launch { streamMic(live, config.voice.halfDuplex) }
                    }
                    is LiveEvent.Audio -> {
                        thinking.value = false
                        player.play(event.pcm)
                    }
                    is LiveEvent.InputTranscript -> {
                        chat.onUserSpeech(event.text)
                        onUserTranscript(event.text)
                        onUserReply(event.text)
                    }
                    is LiveEvent.OutputTranscript -> chat.onAgentSpeech(event.text)
                    is LiveEvent.UserSpeech -> if (!event.started) thinking.value = true
                    LiveEvent.Interrupted -> {
                        player.flush()
                        chat.onInterrupted()
                    }
                    LiveEvent.GenerationComplete -> Unit
                    is LiveEvent.TurnComplete -> {
                        chat.onTurnComplete()
                        if (event.idle && toolJobs.values.none { it.isActive }) thinking.value = false
                    }
                    is LiveEvent.ToolCalls -> event.calls.forEach { call ->
                        thinking.value = true
                        // In the app's scope, not this session's: a reconnect must not stop work that has started.
                        toolJobs[call.id] = scope.launch { runTool(live, call, activeRun) }
                    }
                    is LiveEvent.ToolCancelled -> event.ids.forEach { toolJobs.remove(it)?.cancel() }
                    is LiveEvent.GoAway -> launch {
                        // Reconnect on our own terms before the server cuts the connection,
                        // at a moment when nobody is talking if there is one in time.
                        withTimeoutOrNull((event.timeLeftMillis - GO_AWAY_MARGIN_MILLIS).coerceAtLeast(0)) {
                            state.first { it == AgentState.LISTENING || it == AgentState.IDLE }
                        }
                        planned = true
                        live.close()
                    }
                    is LiveEvent.ResumeHandle -> {
                        resumeHandle = event.handle
                        resumeModel = model
                    }
                    is LiveEvent.UsageUpdate -> log.recordUsage(
                        source = "voice",
                        model = model,
                        inputTokens = event.usage.prompt,
                        outputTokens = event.usage.response + event.usage.thoughts,
                    )
                    is LiveEvent.Closed -> end = SessionEnd(
                        setupDone = setupDone,
                        planned = planned,
                        network = event.code == null && !timedOut,
                        code = event.code,
                        reason = if (timedOut) "no answer to setup" else event.reason,
                    )
                }
            }
            end ?: SessionEnd(setupDone, planned, network = false, code = null, reason = "connection closed")
        } finally {
            socket = null
            thinking.value = false
            mic.stop()
            live.abort()
            if (!planned) player.flush()
            coroutineContext.cancelChildren()
        }
    }

    private fun flushPending(live: LiveSocket) {
        val texts = synchronized(lock) {
            (pendingFacts + pendingTexts.map { it.second }).also {
                pendingFacts.clear()
                pendingTexts.clear()
            }
        }
        texts.forEach { text ->
            if (live.sendText(text)) {
                thinking.value = true
            } else {
                synchronized(lock) {
                    pendingFacts.addFirst(text)
                    while (pendingFacts.size > MAX_PENDING_FACTS) pendingFacts.removeLast()
                }
            }
        }
    }

    /** Follows the mic switch for the lifetime of one connection. */
    private suspend fun streamMic(live: LiveSocket, halfDuplex: Boolean) {
        _micOn.collectLatest { on ->
            if (!on) {
                if (mic.running) {
                    mic.stop()
                    live.sendAudioStreamEnd()
                }
                return@collectLatest
            }
            mic.start(
                scope = scope,
                onBlock = { pcm, length -> if (!(halfDuplex && player.speaking.value)) live.sendAudio(pcm, length) },
                onError = ::micFailed,
            )
        }
    }

    private fun micFailed(e: MicUnavailableException) {
        log.error(TAG, "Microphone failed", e)
        chat.addNote(tr("Microphone problem: ", "মাইক্রোফোনে সমস্যা: ") + e.message)
        _micOn.value = false
        _problem.value = AgentProblem.MIC_BLOCKED
    }

    /**
     * Runs one tool call. A tool that is still busy after [SLOW_TOOL_MILLIS] is answered with the
     * state `running`, so the model never has to guess; the real result follows when it is known.
     * The work outlives the connection it was asked on: a result that can no longer be sent there
     * goes to the connection that is open then, or waits for the next one.
     */
    private suspend fun runTool(live: LiveSocket, call: FunctionCall, run: RunHandle?) = coroutineScope {
        // Arguments are not logged: they can hold private data.
        log.info(TAG, "Tool ${call.name}")
        val work = async { tools.call(call.name, call.args, run = run) }
        val quick = withTimeoutOrNull(SLOW_TOOL_MILLIS) { work.await() }
        if (quick != null) {
            if (!live.sendToolResponse(call, quick)) tellAgent(lateResult(call, quick))
            return@coroutineScope
        }
        live.sendToolResponse(call, stillRunning())
        val late = work.await()
        log.info(TAG, "Slow tool ${call.name} ended: ${late.string("state")}")
        tellAgent(lateResult(call, late))
    }

    private fun lateResult(call: FunctionCall, result: JsonObject) =
        "$LATE_RESULT_TAG ${JsonObject(result + ("tool" to JsonPrimitive(call.name)))}"

    private fun stillRunning() = buildJsonObject {
        put("ok", true)
        put("verified", false)
        put("state", StepState.RUNNING.label)
        put("seconds_so_far", SLOW_TOOL_MILLIS / 1000)
        put("result_will_follow", true)
    }

    private companion object {
        const val TAG = "AgentCore"
        const val SETUP_TIMEOUT_MILLIS = 15_000L
        const val RECONNECT_DELAY_MILLIS = 1_000L
        const val MAX_NETWORK_WAIT_MILLIS = 30_000L
        const val GO_AWAY_MARGIN_MILLIS = 5_000L
        const val MAX_FAILED_ROUNDS = 3
        const val SLOW_TOOL_MILLIS = 30_000L
        const val MAX_PENDING_FACTS = 20

        /** Marks a message that carries the result of a tool that was answered with `running` earlier. */
        const val LATE_RESULT_TAG = "(Not from the user. Result of a background tool call:)"

        /** How much earlier conversation is replayed into a fresh connection. */
        const val HISTORY_CHARS = 12_000
        const val POKE_PROMPT = "(Not from the user. The user tapped your icon to get your attention.)"
    }
}
