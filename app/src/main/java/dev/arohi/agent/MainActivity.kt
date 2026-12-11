package dev.arohi.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.ui.Section
import dev.arohi.agent.ui.chat.ChatScreen
import dev.arohi.agent.ui.chat.DrawerPanel
import dev.arohi.agent.ui.chat.PermissionPrompt
import dev.arohi.agent.ui.screens.SectionScreen
import dev.arohi.agent.ui.theme.ArohiTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_REQUEST_MIC = "request_floating_chat_microphone"
        const val EXTRA_WORKER_RESUME_NOTIFICATION = "worker_resume_notification"
    }

    private val app get() = application as ArohiApp
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) lifecycleScope.launch {
            if (app.chatMode.value == dev.arohi.agent.data.ChatMode.VOICE) app.agent.start(withMic = true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestMicrophoneIfNeeded(intent)
        handleWorkerResumeNotification(intent)
    }

    private fun handleWorkerResumeNotification(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_WORKER_RESUME_NOTIFICATION, false) == true) {
            intent.removeExtra(EXTRA_WORKER_RESUME_NOTIFICATION)
            app.workerResumeScheduler.clearNotification(this)
            app.checkInterruptedWorkers(allowPrompt = true)
        }
    }

    private fun requestMicrophoneIfNeeded(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_REQUEST_MIC, false) == true) {
            intent.removeExtra(EXTRA_REQUEST_MIC)
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                lifecycleScope.launch {
                    if (app.chatMode.value == dev.arohi.agent.data.ChatMode.VOICE) app.agent.start(withMic = true)
                }
            } else {
                microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        app.appInForeground = true
        app.permissions.setForeground(true)
        app.workerResumeScheduler.clearNotification(this)
        app.checkInterruptedWorkers()
    }

    override fun onStop() {
        app.appInForeground = false
        app.permissions.setForeground(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val settings by app.settings.settings.collectAsStateWithLifecycle(AppSettings())
            ArohiTheme(settings.appearance) {
                ArohiRoot(app, settings)
                PermissionPrompt(app.permissions)
            }
        }
        if (savedInstanceState == null) {
            requestMicrophoneIfNeeded(intent)
            handleWorkerResumeNotification(intent)
        }
    }
}

@Composable
private fun ArohiRoot(app: ArohiApp, settings: AppSettings) {
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    // null means the chat; otherwise the section opened from the drawer.
    var section by rememberSaveable { mutableStateOf<Section?>(null) }

    BackHandler(enabled = section != null) { section = null }
    BackHandler(enabled = section == null && drawer.isOpen) { scope.launch { drawer.close() } }

    AnimatedContent(
        targetState = section,
        transitionSpec = {
            if (targetState != null) {
                (slideInHorizontally { it / 6 } + fadeIn()) togetherWith fadeOut()
            } else {
                fadeIn() togetherWith (slideOutHorizontally { it / 6 } + fadeOut())
            }
        },
        label = "section",
    ) { current ->
        if (current != null) {
            SectionScreen(current, app, settings, onBack = { section = null })
        } else {
            val state by app.agent.state.collectAsStateWithLifecycle()
            val level by app.agent.level.collectAsStateWithLifecycle()
            val sessionId by app.chat.sessionId.collectAsStateWithLifecycle()
            ModalNavigationDrawer(
                drawerState = drawer,
                scrimColor = Color.Black.copy(alpha = 0.55f),
                drawerContent = {
                    DrawerPanel(
                        appearance = settings.appearance,
                        state = state,
                        level = level,
                        sessionId = sessionId,
                        onNewChat = {
                            scope.launch {
                                app.agent.stop()
                                app.manager.stop()
                                app.chat.startNew()
                                drawer.close()
                            }
                        },
                        onOpen = {
                            section = it
                            scope.launch { drawer.close() }
                        },
                    )
                },
            ) {
                ChatScreen(app, settings.appearance, onMenu = { scope.launch { drawer.open() } })
            }
        }
    }
}
