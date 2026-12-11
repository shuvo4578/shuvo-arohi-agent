package dev.arohi.agent

import android.provider.Settings
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.net.Network
import dev.arohi.agent.agent.AgentCore
import dev.arohi.agent.agent.ChatLogManagerChat
import dev.arohi.agent.agent.adbTools
import dev.arohi.agent.agent.AgentService
import dev.arohi.agent.agent.CronScheduler
import dev.arohi.agent.agent.InstructionFiles
import dev.arohi.agent.agent.BuiltInPlugins
import dev.arohi.agent.agent.PermissionBroker
import dev.arohi.agent.agent.PendingWork
import dev.arohi.agent.agent.RunEventRecorder
import dev.arohi.agent.agent.RunState
import dev.arohi.agent.agent.RunKind
import dev.arohi.agent.agent.recoveryTools
import dev.arohi.agent.agent.PluginInstaller
import dev.arohi.agent.agent.PluginRunner
import dev.arohi.agent.agent.PluginStore
import dev.arohi.agent.agent.SkillInstaller
import dev.arohi.agent.agent.SkillRunner
import dev.arohi.agent.agent.SkillStore
import dev.arohi.agent.agent.WorkspaceStorage
import dev.arohi.agent.agent.TaskLedger
import dev.arohi.agent.agent.TermuxRunner
import dev.arohi.agent.agent.ToolRegistry
import dev.arohi.agent.agent.WorkerRunner
import dev.arohi.agent.agent.WorkerResumeConsent
import dev.arohi.agent.agent.WorkerResumeScheduler
import dev.arohi.agent.agent.WorkerResumeConsentController
import dev.arohi.agent.agent.cronTools
import dev.arohi.agent.agent.describe
import dev.arohi.agent.agent.displayTools
import dev.arohi.agent.agent.deviceAccessTools
import dev.arohi.agent.agent.memoryTools
import dev.arohi.agent.agent.lessonTools
import dev.arohi.agent.agent.MemoryExtractor
import dev.arohi.agent.agent.MemoryPipeline
import dev.arohi.agent.agent.MemoryConsolidationScheduler
import dev.arohi.agent.agent.ManagerCore
import dev.arohi.agent.agent.pluginTools
import dev.arohi.agent.agent.sessionTools
import dev.arohi.agent.agent.skillTools
import dev.arohi.agent.agent.taskTools
import dev.arohi.agent.agent.terminalTools
import dev.arohi.agent.agent.webTools
import dev.arohi.agent.agent.workerTools
import dev.arohi.agent.terminal.TerminalShortcutManager
import dev.arohi.agent.chat.ChatLog
import dev.arohi.agent.chat.LinkState
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.ArohiDb
import dev.arohi.agent.data.ArohiJson
import dev.arohi.agent.data.CronStore
import dev.arohi.agent.data.ChatMode
import dev.arohi.agent.data.MemoryStore
import dev.arohi.agent.data.LessonStore
import dev.arohi.agent.data.SecretVault
import dev.arohi.agent.data.SessionStore
import dev.arohi.agent.data.RunStore
import dev.arohi.agent.data.SettingsStore
import dev.arohi.agent.data.WorkerStore
import dev.arohi.agent.data.WorkerKind
import dev.arohi.agent.device.DeviceAdb
import dev.arohi.agent.net.Embedder
import dev.arohi.agent.net.TavilyManager
import dev.arohi.agent.overlay.DisplayTab
import dev.arohi.agent.overlay.Workspace
import dev.arohi.agent.net.ModelApi
import dev.arohi.agent.ui.Lang
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Owns the long-lived parts of the app so the activity, services and tools share them. */
class ArohiApp : Application() {
    lateinit var log: AppLog
        private set

    // A failure in one background job is logged and must not stop the others.
    private val failures = CoroutineExceptionHandler { _, error ->
        if (::log.isInitialized) log.error("App", "Background task failed", error)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + failures)
    @Volatile private var idleExtractionJob: Job? = null

    val settings: SettingsStore by lazy { SettingsStore(this) }

    /** The mode the user selected, for callers that cannot wait for the settings flow. */
    val chatMode: StateFlow<ChatMode> by lazy {
        settings.settings.map { it.chatMode }.stateIn(scope, SharingStarted.Eagerly, ChatMode.VOICE)
    }
    val vault: SecretVault by lazy { SecretVault(this) }
    val db: ArohiDb by lazy { ArohiDb(this) }
    val sessions: SessionStore by lazy { SessionStore(db) }
    val chat: ChatLog by lazy { ChatLog(sessions, scope) }
    val files: InstructionFiles by lazy { InstructionFiles(this) }
    val workspaceStorage: WorkspaceStorage by lazy { WorkspaceStorage(this) }
    val terminalShortcuts: TerminalShortcutManager by lazy { TerminalShortcutManager(this) }
    val ledger = TaskLedger()
    val runStore: RunStore by lazy { RunStore(db) }
    private val _runEventChanges = MutableStateFlow(0)
    val runEventChanges: StateFlow<Int> = _runEventChanges
    val runEvents: RunEventRecorder by lazy {
        RunEventRecorder(
            store = runStore,
            onChange = { _runEventChanges.value++ },
            onError = { error -> log.error("RunEvents", "Could not persist an execution event", error) },
        )
    }
    val tools = ToolRegistry(ledger)
    val permissions = PermissionBroker(this)
    val workspace = Workspace()
    val adb: DeviceAdb by lazy { DeviceAdb(this, vault, log) }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            // Keeps the Live socket alive through idle stretches and detects dead connections.
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    val api: ModelApi by lazy { ModelApi(http) }
    val tavily: TavilyManager by lazy { TavilyManager(api, vault, settings, log) }
    val embedder: Embedder by lazy { Embedder(settings, vault, api) }
    val memory: MemoryStore by lazy { MemoryStore(db, embedder, log) }
    val lessons: LessonStore by lazy { LessonStore(db) }
    val memoryPipeline: MemoryPipeline by lazy {
        MemoryPipeline(
            db = db,
            sessions = sessions,
            memory = memory,
            lessons = lessons,
            extractor = MemoryExtractor(api, settings, vault, files),
            files = files,
            userProfileLimits = { settings.current().fileLimits },
            isConfigured = {
                val config = settings.current().memoryLlm
                config.url.isNotBlank() && config.model.isNotBlank()
            },
            log = log,
        )
    }
    private val memoryConsolidationMutex = Mutex()

    /** Consolidates older sessions with unprocessed messages during the local night charge window. */
    suspend fun consolidateMemorySessions(): Boolean = memoryConsolidationMutex.withLock {
        val openSession = chat.sessionId.value.ifBlank { sessions.latest().orEmpty() }
        val candidates = withContext(Dispatchers.IO) {
            db.readableDatabase.rawQuery(
                "SELECT id FROM sessions WHERE finalized = 0 AND id != ? AND EXISTS (SELECT 1 FROM messages WHERE messages.session_id = sessions.id AND messages.id > sessions.extracted_upto_id) ORDER BY updated DESC LIMIT 13",
                arrayOf(openSession),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        }
        var complete = candidates.size <= 12
        candidates.take(12).forEach { sessionId ->
            // A session that just became active stays unfinalized and is picked up by a later window.
            val activeSession = chat.sessionId.value.ifBlank { sessions.latest().orEmpty() }
            if (sessionId == activeSession) {
                log.warn("MemoryPower", "Night consolidation skipped the active session $sessionId")
                return@forEach
            }
            if (!memoryPipeline.extract(sessionId, finalize = true)) {
                complete = false
                log.warn("MemoryPower", "Night consolidation left session $sessionId pending for retry")
            }
        }
        complete
    }
    val skills: SkillStore by lazy { SkillStore(workspaceStorage) }
    val skillRunner: SkillRunner by lazy { SkillRunner(skills, sandbox, permissions) }
    val sandbox: dev.arohi.agent.sandbox.LinuxSandbox by lazy {
        dev.arohi.agent.sandbox.LinuxSandbox(this, workspaceStorage)
    }
    val skillInstaller: SkillInstaller by lazy { SkillInstaller(http, skills) }
    val plugins: PluginStore by lazy { PluginStore(workspaceStorage) }
    val pluginRunner: PluginRunner by lazy {
        val termux = TermuxRunner(this)
        PluginRunner(
            BuiltInPlugins(this, http, termux, sandbox, permissions, workspaceStorage.root, workspaceStorage),
            http,
            termux,
            vault,
            sandbox,
            permissions,
            workspaceStorage.root,
        )
    }
    val pluginInstaller: PluginInstaller by lazy { PluginInstaller(http, plugins) }

    val agent: AgentCore by lazy {
        AgentCore(this, settings, vault, chat, files, tools, log, http, scope, { chatMode.value }, runEvents)
            .also {
                it.extraContext = { sessionContext() }
                it.onUserTranscript = permissions::answerFromVoice
                it.onUserReply = ::handleWorkerResumeReply
            }
    }
    val manager: ManagerCore by lazy {
        ManagerCore(
            loadSettings = settings::current,
            loadKey = { vault.get(it).orEmpty() },
            loadInstructions = {
                val prompt = files.managerPrompt()
                "$prompt\n\n${sessionResumeContext()}"
            },
            requestChat = { url, key, model, messages, declarations -> api.chat(url, key, model, messages, declarations) },
            chat = ChatLogManagerChat(chat),
            tools = tools,
            scope = scope,
            runEvents = runEvents,
        ).also { it.onUserReply = ::handleWorkerResumeReply }
    }

    val workers: WorkerStore by lazy { WorkerStore(db) }
    val workerResumeScheduler: WorkerResumeConsent by lazy { WorkerResumeConsent(this) }

    /** Set by the visible activity; interrupted-worker consent is asked only while foreground. */
    @Volatile
    var appInForeground = false

    @Volatile
    private var networkAvailable = true

    @Volatile
    private var recoveryJob: Job? = null

    /**
     * False until startup has cleaned up workers and opened the chat. An Activity that starts
     * earlier must not ask, or the question could be written into the previous session.
     */
    @Volatile
    private var chatReady = false

    @Volatile
    private var workerCleanupReady = false

    private fun handleWorkerResumeReply(text: String): Boolean {
        val pendingWorkerId = workerResumeScheduler.snapshot().pendingId ?: return false
        val reply = workerResumeScheduler.acceptReply(text, pendingWorkerId)
        if (reply == WorkerResumeConsentController.Reply.NONE) return false
        if (reply == WorkerResumeConsentController.Reply.DECLINED) {
            val event = "(The user declined to resume the interrupted worker with id $pendingWorkerId. " +
                "Do not resume it or ask that resume question again. In your own words, ask whether they want it " +
                "removed from the list or kept. Call worker_remove only if clearly requested; call worker_keep if " +
                "they explicitly want it kept.)"
            if (chatMode.value == ChatMode.MANAGER) manager.onAppEvent(event) else agent.tellAgent(event)
            checkInterruptedWorkers()
            return true
        }
        val workerId = workerResumeScheduler.approvedWorkerId() ?: return true
        workerResumeScheduler.consumeApproval(workerId)
        scope.launch { resumeApprovedWorker(workerId) }
        return true
    }

    private suspend fun resumeApprovedWorker(workerId: String) {
        val worker = workers.get(workerId) ?: return
        if (worker.status != dev.arohi.agent.data.Worker.INTERRUPTED) return
        try {
            workerRunner.resume(workerId, approved = true)
            val event = "(The app resumed interrupted worker '${worker.name}' after the user's explicit approval.)"
            if (chatMode.value == ChatMode.MANAGER) manager.onAppEvent(event) else agent.tellAgent(event)
        } catch (error: Exception) {
            log.error("WorkerResume", "The approved worker could not be resumed", error)
            val event = "(The user approved resuming '${worker.name}', but it could not start: ${error.message}. Tell the user plainly.)"
            if (chatMode.value == ChatMode.MANAGER) manager.onAppEvent(event) else agent.tellAgent(event)
        }
        checkInterruptedWorkers()
    }

    private fun registerNetworkRecovery() {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        networkAvailable = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities) != null
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val recovered = !networkAvailable
                networkAvailable = true
                if (recovered) queueGeneralRecovery()
                else if (chatReady && workerCleanupReady) queueGeneralRecovery()
            }

            override fun onLost(network: Network) {
                networkAvailable = false
            }
        })
    }

    private fun queueGeneralRecovery() {
        if (!appInForeground || !chatReady || !workerCleanupReady) return
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            delay(1_000)
            checkInterruptedWorkers(allowPrompt = true)
        }
    }

    fun checkInterruptedWorkers(allowPrompt: Boolean = true) {
        if (!allowPrompt) WorkerResumeScheduler.ensureScheduled(this)
        // Recovery waits for cleanup and chat restoration, so app facts land in the current session.
        if (allowPrompt && !(chatReady && workerCleanupReady)) return
        scope.launch {
            if (!allowPrompt || !appInForeground) return@launch
            // The question needs the model, so there is no point asking while the network is down.
            if (!networkAvailable) return@launch
            val state = workerResumeScheduler.snapshot()
            val interruptedWorkers = workers.list().filter { it.status == dev.arohi.agent.data.Worker.INTERRUPTED }
            val claimedInterrupted = workerResumeScheduler.claimPrompt(interruptedWorkers)
            val pendingWorkers = listOfNotNull(claimedInterrupted) + workers.list().filter {
                it.status == dev.arohi.agent.data.Worker.FAILED && it.finished != null &&
                    it.finished >= System.currentTimeMillis() - WORK_RECOVERY_WINDOW_MILLIS &&
                    "worker:${it.id}" !in state.informed && "worker:${it.id}" !in state.handled
            }
            val runs = runEvents.recoveryCandidates().filter { (run, events) ->
                // Exclude worker shadow runs; their saved worker rows contain the actual checkpoint.
                run.kind != RunKind.WORKER && run.state != RunState.RUNNING && "run:${run.id}" !in state.informed &&
                    "run:${run.id}" !in state.handled
            }
            val work = PendingWork(workers = pendingWorkers, runs = runs)
            if (work.isEmpty) return@launch
            workerResumeScheduler.markInformed(
                pendingWorkers.filter { it.status != dev.arohi.agent.data.Worker.INTERRUPTED }
                    .map { "worker:${it.id}" }.toSet() + runs.map { "run:${it.first.id}" },
            )
            val event = work.event()
            if (chatMode.value == ChatMode.MANAGER) manager.onAppEvent(event) else agent.tellAgent(event)
        }
    }

    val workerRunner: WorkerRunner by lazy {
        WorkerRunner(workers, api, settings, vault, tools, log, scope, lessons, files, runEvents).also { runner ->
            runner.onEnded = { worker ->
                val event = "$WORKER_ENDED_TAG ${buildJsonObject { describe(worker, full = true) }}"
                if (chatMode.value == ChatMode.MANAGER) manager.onAppEvent(event)
                else agent.tellAgent(event)
            }
        }
    }

    val cron: CronStore by lazy { CronStore(db) }
    val cronScheduler: CronScheduler by lazy {
        CronScheduler(this, cron, skills, skillRunner, agent, workerRunner, chat, settings, log)
    }

    /** True while the agent is connected or a worker runs and the user wants that kept alive off-screen. */
    val workNeeded: StateFlow<Boolean> by lazy {
        combine(agent.link, workerRunner.active, settings.settings) { link, running, config ->
            config.keepRunning && (link != LinkState.OFFLINE || running > 0)
        }.stateIn(scope, SharingStarted.Eagerly, false)
    }

    /** True while the floating icon is switched on and Android lets the app draw over other apps. */
    val iconWanted: StateFlow<Boolean> by lazy {
        settings.settings.map { it.floatingIcon.enabled && Settings.canDrawOverlays(this) }
            .stateIn(scope, SharingStarted.Eagerly, false)
    }

    /** True while the background service has a reason to run. */
    val backgroundNeeded: StateFlow<Boolean> by lazy {
        combine(workNeeded, iconWanted, workspace.state) { work, icon, display -> work || icon || display.open }
            .stateIn(scope, SharingStarted.Eagerly, false)
    }

    override fun onCreate() {
        super.onCreate()
        log = AppLog(db, scope)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("permission", getString(R.string.app_name) + " permissions", NotificationManager.IMPORTANCE_HIGH),
        )
        tools.blocked = { if (settings.current().killSwitch) "The kill switch is on, so no tool may run" else null }
        chat.onUserTurnStarted = { idleExtractionJob?.cancel() }
        registerNetworkRecovery()
        scope.launch {
            sessions.latest()?.let { permissions.startSession(it) }
            chat.sessionId.collect { permissions.startSession(it) }
        }
        chat.onUserTurnSaved = { sessionId, _, eightTurnsReached ->
            if (eightTurnsReached) {
                idleExtractionJob?.cancel()
                scope.launch { memoryPipeline.extract(sessionId) }
            }
            idleExtractionJob?.cancel()
            if (chat.sessionId.value == sessionId) idleExtractionJob = scope.launch {
                delay(MEMORY_IDLE_DELAY_MS)
                if (chat.sessionId.value == sessionId) {
                    idleExtractionJob = null
                    memoryPipeline.extract(sessionId)
                }
            }
        }
        chat.onSessionFinalized = { sessionId ->
            idleExtractionJob?.cancel()
            memoryPipeline.extract(sessionId, finalize = true)
        }
        tools.registerAll(taskTools(ledger))
        tools.registerAll(memoryTools(memory, files, settings))
        tools.registerAll(lessonTools(lessons, ledger))
        tools.registerAll(skillTools(skills, skillRunner, skillInstaller))
        tools.registerAll(pluginTools(plugins, pluginRunner, pluginInstaller, vault))
        tools.registerAll(sessionTools(sessions, chat))
        tools.registerAll(cronTools(cron, cronScheduler))
        workerResumeScheduler.startWatching(this)
        tools.registerAll(
            workerTools(
                workers,
                workerRunner,
                canResume = workerResumeScheduler::canResume,
                onResumed = workerResumeScheduler::consumeApproval,
                onKept = {
                    workerResumeScheduler.markHandled("worker:$it")
                    workerResumeScheduler.clearPending(it)
                },
                onRemoved = { workerResumeScheduler.clearPending(it) },
            ),
        )
        tools.registerAll(
            recoveryTools { workerResumeScheduler.markHandled(it) },
        )
        tools.registerAll(webTools(tavily))
        tools.registerAll(deviceAccessTools(this))
        tools.registerAll(terminalTools(terminalShortcuts))
        tools.registerAll(adbTools(adb))
        tools.registerAll(displayTools(workspace) { Settings.canDrawOverlays(this) })
        scope.launch { keepDisplayTabs() }
        scope.launch {
            workspace.state.map { it.userControl }.distinctUntilChanged().drop(1).collect { user ->
                agent.tellAgent("$DISPLAY_CONTROL_TAG user_has_control=$user")
            }
        }
        scope.launch {
            try {
                workspaceStorage.ensureReady()
                skills.seedBuiltIns()
            } catch (error: IOException) {
                log.error("Workspace", "Could not migrate existing workspace/plugin/skill files", error)
            }
        }
        MemoryConsolidationScheduler.ensureScheduled(this)
        scope.launch {
            try {
                // First, so a worker left over from the last run is closed before a job can start a new one.
                val interruptedWorkers = workers.cleanUp()
                runEvents.markStaleRunsWaiting()
                interruptedWorkers.forEach { worker ->
                    runEvents.interrupted("worker:${worker.id}", worker.name, worker.result)
                }
            } catch (error: Exception) {
                log.error("WorkerResume", "Could not check the workers left by the last run", error)
            } finally {
                workerCleanupReady = true
                if (chatReady) checkInterruptedWorkers(allowPrompt = true)
            }
            WorkerResumeScheduler.ensureScheduled(this@ArohiApp)
            // Catches runs missed while the app was closed and sets the alarm again.
            cronScheduler.runDue()
            // A job left 'running' belongs to a process that was killed; make it retryable again.
            withContext(Dispatchers.IO) {
                db.writableDatabase.execSQL("UPDATE memory_jobs SET status = 'retry' WHERE status = 'running'")
            }
            memoryPipeline.retryDue()
        }
        scope.launch {
            try {
                chat.open()
                log.prune(settings.current().logRetentionDays)
            } catch (error: Exception) {
                log.error("Startup", "Could not open the chat", error)
            } finally {
                chatReady = true
                if (workerCleanupReady) checkInterruptedWorkers(allowPrompt = true)
            }
        }
        scope.launch {
            settings.settings.collect { Lang.current = it.language }
        }
        scope.launch {
            // Asked again when listening starts, so the service can move up to the microphone type.
            combine(backgroundNeeded, agent.micOn) { needed, _ -> needed }.collect { needed ->
                if (needed) AgentService.start(this@ArohiApp, log)
            }
        }
    }

    /** Brings back the display tabs kept from the last run, then keeps the file equal to what is worth keeping. */
    private suspend fun keepDisplayTabs() = withContext(Dispatchers.IO) {
        val file = File(filesDir, DISPLAY_TABS_FILE)
        val serializer = ListSerializer(DisplayTab.serializer())
        if (file.exists()) {
            try {
                workspace.restore(ArohiJson.decodeFromString(serializer, file.readText()))
            } catch (e: SerializationException) {
                log.error("Display", "The kept display tabs could not be read", e)
            } catch (e: IOException) {
                log.error("Display", "The kept display tabs could not be read", e)
            }
        }
        workspace.state.map { workspace.remembered() }.distinctUntilChanged().drop(1).collect { tabs ->
            try {
                file.writeText(ArohiJson.encodeToString(serializer, tabs))
            } catch (e: IOException) {
                log.error("Display", "The display tabs could not be kept", e)
            }
        }
    }

    /** Summary-only context for Manager; full session context is added by the voice agent. */
    private suspend fun sessionResumeContext(): String {
        val summary = sessions.summary(chat.sessionId.value).take(SESSION_SUMMARY_CHARS)
        return if (summary.isBlank()) "" else "Summary of this conversation before the messages you can see:\n$summary"
    }

    /** Text added to the system instruction on every connection: the time, the newest memories, the skills and the plugins. */
    private suspend fun sessionContext(): String = buildString {
        append(TRUTH_RULES)
        append("\n\nCurrent date and time: ").append(ZonedDateTime.now().format(DateTimeFormatter.RFC_1123_DATE_TIME))
        val eligible = memory.list().filter { it.supersededBy == null && it.validTo == null }
        val pinned = eligible.filter { it.pinned }
        val topImportant = eligible.sortedWith(
            compareByDescending<dev.arohi.agent.data.Memory> { it.importance }.thenByDescending { it.updated },
        ).take(CONTEXT_MEMORIES)
        val recent = (pinned + topImportant).distinctBy { it.id }
            .sortedWith(compareByDescending<dev.arohi.agent.data.Memory> { it.pinned }
                .thenByDescending { it.importance }.thenByDescending { it.updated })
        val sessionSummary = sessions.summary(chat.sessionId.value).take(SESSION_SUMMARY_CHARS)
        if (sessionSummary.isNotBlank()) {
            append("\n\nSummary of this conversation before the messages you can see:\n").append(sessionSummary)
        }
        var memoryChars = MEMORY_CONTEXT_CHARS
        val lessonMatches = lessons.search(chat.messages.value.lastOrNull { it.role == dev.arohi.agent.chat.Role.USER }?.text.orEmpty(), 3)
        lessonMatches.forEach { lessons.markUsed(it.id) }
        if (lessonMatches.isNotEmpty()) {
            append("\n\nVerified lessons relevant to the current conversation:")
            var lessonChars = LESSON_CONTEXT_CHARS
            for (lesson in lessonMatches) {
                if (lessonChars <= 0) break
                val line = lesson.trigger + ": " + lesson.fix
                val text = line.take(lessonChars)
                if (text.isBlank()) continue
                append("\n- ").append(text)
                lessonChars -= text.length
            }
        }
        if (recent.isNotEmpty()) {
            append("\n\nPinned and important long-term memories (use memory_search for the rest):")
            for (item in recent) {
                if (memoryChars <= 0) break
                val text = item.text.take(memoryChars)
                if (text.isBlank()) continue
                append("\n- ").append(text)
                memoryChars -= text.length
            }
        }
        val active = skills.list().filter { it.active }
        if (active.isNotEmpty()) {
            append("\n\nYour skills (call skill_load with the name before a task one of them covers, then follow it):")
            active.forEach { append("\n- ").append(it.name).append(": ").append(it.description) }
        }
        val usable = plugins.list().filter { it.active && it.manifest.tools.isNotEmpty() }
        if (usable.isNotEmpty()) {
            append("\n\nYour plugins (run a tool with plugin_call; plugin_list shows the arguments):")
            usable.forEach { plugin ->
                append("\n- ").append(plugin.name).append(" [").append(plugin.manifest.tools.joinToString { it.name })
                append("]: ").append(plugin.description)
            }
        }
    }

    private companion object {
        const val WORK_RECOVERY_WINDOW_MILLIS = 24L * 60 * 60 * 1000

        /** How many important memories are considered for connection context. */
        const val CONTEXT_MEMORIES = 5
        const val MEMORY_CONTEXT_CHARS = 1_600
        const val SESSION_SUMMARY_CHARS = 1_200
        const val LESSON_CONTEXT_CHARS = 1_200
        const val MEMORY_IDLE_DELAY_MS = 5 * 60 * 1000L

        /** Marks the message that tells the agent a worker has ended. */
        const val WORKER_ENDED_TAG = "(Not from the user. A background worker ended; these are the app's facts about it:)"

        /** Marks the message that tells the agent who controls the display now. */
        const val DISPLAY_CONTROL_TAG = "(Not from the user. The app's fact about who controls the floating display now:)"

        const val DISPLAY_TABS_FILE = "display_tabs.json"

        /** Fixed facts about what tool results mean. They say what is true, never which words to use. */
        val TRUTH_RULES = """
            # What you know about your own work
            The app measures every tool call itself and writes the outcome into the result. That outcome is the only
            thing you know about the work; what you tell the user must match it, in your own words and your own style.
            - state "succeeded": the app checked and the work is really done. "evidence" says what it checked.
            - state "unverified": no error came back, but nothing proved the work had the wanted effect. It is not known to be done.
            - state "failed": it did not happen. "error" says why.
            - state "running": it has not ended yet. The real result reaches you later in a message marked as not from the user.
            - "previous_step": the step before this one in the same task did not pass.
            - "same_error_count": this exact step has failed this many times in a row with the same error. A new try
              needs a different way. At 3 the work stops and the user hears what was tried and what the error is.
            Work you have not started, or that has no result yet, is not done. For work with several steps, task_start
            opens a task and task_finish gives the measured outcome; only "passed" means all of it is proven done.
            A worker you started works by itself in the background. That it started says nothing about its task. In
            what you read about a worker, "steps" are counted by the app from the measured results and are the truth
            about what it did; "report" is only what the worker's model wrote. Until its end reaches you in a message
            marked as not from the user, or worker_status shows it, a worker's task is not done.
            Workspace access rule: access only files relevant to the user's explicit task; that task authorizes necessary reads and the specific requested changes. Do not inspect unrelated files. If the target or change is unclear, ask first. Apply this to file, skill/plugin, and sandbox tools.
            The floating display is shared with the user. When the user says they take over or will control it,
            display_manage give_control hands it to them. While user_has_control is true the app refuses every change
            you try to make to the display; it is yours again only after the user gives it back.
            When something takes long or goes wrong the user is told what is really happening and why.
        """.trimIndent()
    }
}
