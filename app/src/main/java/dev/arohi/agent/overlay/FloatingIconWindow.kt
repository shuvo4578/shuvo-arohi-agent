package dev.arohi.agent.overlay

import android.graphics.PixelFormat
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.IconStatus
import dev.arohi.agent.agent.StatusFacts
import dev.arohi.agent.agent.StatusTone
import dev.arohi.agent.agent.StepState
import dev.arohi.agent.agent.ToolEnd
import dev.arohi.agent.agent.iconStatus
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.ChatMode
import dev.arohi.agent.data.FloatingIcon
import dev.arohi.agent.ui.orb.ArohiOrb
import dev.arohi.agent.ui.theme.ArohiPalette
import dev.arohi.agent.ui.theme.ArohiTheme
import dev.arohi.agent.ui.theme.LocalPalette
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

private const val HOLD_MILLIS = 900L
private const val TAP_MILLIS = 250L
private const val DOUBLE_TAP_MILLIS = 280L
private const val TEXT_SHOWN_MILLIS = 4000L
private const val END_SHOWN_MILLIS = 4000L
private const val SIDE_LEFT = 0
private const val SIDE_RIGHT = 1
private val WaitingColor = Color(0xFFFFD54A)
private val DoneColor = Color(0xFF4CE08A)
private val OffStatus = IconStatus("Off", StatusTone.OFF, idle = true)

/** The one status to show, worked out again whenever any real fact behind it changes. */
@OptIn(ExperimentalCoroutinesApi::class)
fun statusFlow(app: ArohiApp): Flow<IconStatus> {
    // The end of a tool call is shown for a few seconds only; an end from before the icon appeared is not shown.
    val freshEnd: Flow<StepState?> = app.tools.lastEnd.drop(1).transformLatest<ToolEnd?, StepState?> { end ->
        emit(end?.state)
        if (end != null) {
            delay(END_SHOWN_MILLIS)
            emit(null)
        }
    }.onStart { emit(null) }
    val agent = combine(app.agent.state, app.agent.link, app.agent.problem) { state, link, problem -> Triple(state, link, problem) }
    val work = combine(app.tools.running, freshEnd, app.workerRunner.active) { running, end, workers ->
        Triple(running.lastOrNull(), end, workers)
    }
    return combine(agent, work, app.settings.settings, app.permissions.pending) { (state, link, problem), (tool, end, workers), config, pending ->
        iconStatus(StatusFacts(state, link, problem, config.killSwitch, pending != null, tool, end, workers))
    }.distinctUntilChanged()
}

/**
 * The floating icon: a small orb drawn over other apps by [service]. It shows the agent's real
 * status, starts or stops the agent on a long press, nudges it on a tap and hides on a double tap.
 */
class FloatingIconWindow(private val service: LifecycleService, private val app: ArohiApp) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private val inboxWindow by lazy { FloatingInboxWindow(service, app) }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    )
    private var view: ComposeView? = null
    private var owner: WindowOwner? = null
    private var tapJob: Job? = null
    private var sizeDp = 64

    private var onRight by mutableStateOf(true)
    private var dragging by mutableStateOf(false)
    private var hidden by mutableStateOf(false)
    private var pressed by mutableStateOf(false)
    private var statusCardVisible by mutableStateOf(false)
    private var inboxVisible by mutableStateOf(false)

    /** Puts the icon on screen at its remembered place. Does nothing when it is already there. */
    fun show(saved: FloatingIcon) {
        if (view != null) return
        sizeDp = saved.sizeDp
        onRight = saved.x != SIDE_LEFT
        params.y = if (saved.y >= 0) saved.y else windows.currentWindowMetrics.bounds.height() / 3
        snap()
        val made = ComposeView(service)
        val madeOwner = WindowOwner()
        made.setViewTreeLifecycleOwner(madeOwner)
        made.setViewTreeSavedStateRegistryOwner(madeOwner)
        made.setContent { Content(made) }
        try {
            windows.addView(made, params)
        } catch (e: WindowManager.BadTokenException) {
            madeOwner.destroy()
            app.log.error(TAG, "Android did not allow the floating icon to be shown", e)
            return
        }
        view = made
        owner = madeOwner
    }

    fun hide() {
        inboxWindow.hide()
        inboxVisible = false
        tapJob?.cancel()
        tapJob = null
        view?.let { windows.removeView(it) }
        view = null
        owner?.destroy()
        owner = null
    }

    /** Sticks the window to its side of the screen. */
    private fun snap() {
        params.gravity = Gravity.TOP or (if (onRight) Gravity.RIGHT else Gravity.LEFT)
        params.x = 0
        view?.let { windows.updateViewLayout(it, params) }
    }

    private fun iconPx(): Int = (sizeDp * density).roundToInt()

    private fun startDrag() {
        dragging = true
        params.gravity = Gravity.TOP or Gravity.LEFT
        params.x = if (onRight) windows.currentWindowMetrics.bounds.width() - iconPx() else 0
        view?.let { windows.updateViewLayout(it, params) }
    }

    private fun dragBy(offset: Offset) {
        params.x += offset.x.roundToInt()
        params.y += offset.y.roundToInt()
        view?.let { windows.updateViewLayout(it, params) }
    }

    private fun endDrag() {
        val bounds = windows.currentWindowMetrics.bounds
        dragging = false
        onRight = params.x + iconPx() / 2 > bounds.width() / 2
        params.y = params.y.coerceIn(0, (bounds.height() - iconPx()).coerceAtLeast(0))
        snap()
        val side = if (onRight) SIDE_RIGHT else SIDE_LEFT
        val y = params.y
        service.lifecycleScope.launch {
            app.settings.update { it.copy(floatingIcon = it.floatingIcon.copy(x = side, y = y)) }
        }
    }

    /**
     * A tap restores the workspace or, when the agent is working, shows status. Otherwise double-tap
     * hides/unhides the icon and a lone tap nudges the agent.
     */
    private fun tapped(tone: StatusTone) {
        val waiting = tapJob
        if (inboxVisible) {
            if (tone == StatusTone.WORKING) statusCardVisible = !statusCardVisible
            return
        }
        if (app.workspace.state.value.minimized) {
            app.workspace.setMinimized(false)
            return
        }
        if (waiting?.isActive == true) {
            waiting.cancel()
            tapJob = null
            hidden = !hidden
            return
        }
        tapJob = service.lifecycleScope.launch {
            delay(DOUBLE_TAP_MILLIS)
            if (!hidden) {
                if (tone == StatusTone.WORKING) statusCardVisible = !statusCardVisible
                if (app.chatMode.value == ChatMode.VOICE) app.agent.poke()
            }
        }
    }

    private fun toggleAgent() {
        service.lifecycleScope.launch {
            if (app.chatMode.value == ChatMode.MANAGER) {
                app.manager.stop()
            } else if (app.agent.running) {
                app.agent.stop()
            } else {
                app.agent.start(withMic = true)
            }
        }
    }

    private suspend fun PointerInputScope.gestures(host: View, tone: StatusTone) = awaitEachGesture {
        val down = awaitFirstDown()
        val startedAt = SystemClock.uptimeMillis()
        var lastPosition = down.position
        var moved = false
        var held = false
        var chatSwipe = false
        pressed = !hidden
        while (true) {
            val event = if (moved || held || hidden) {
                awaitPointerEvent()
            } else {
                val left = HOLD_MILLIS - (SystemClock.uptimeMillis() - startedAt)
                withTimeoutOrNull(left.coerceAtLeast(1)) { awaitPointerEvent() }
            }
            if (event == null) {
                held = true
                pressed = false
                host.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            val offset = change.position - lastPosition
            lastPosition = change.position
            val totalDistance = (change.position - down.position).getDistance()
            if (held && !chatSwipe && totalDistance > viewConfiguration.touchSlop) {
                chatSwipe = true
                inboxVisible = !inboxVisible
            } else if (!moved && !held && totalDistance > viewConfiguration.touchSlop) {
                moved = true
                pressed = false
                startDrag()
            }
            // The window follows the finger only for a normal drag; a held swipe toggles chat in place.
            if (moved) dragBy(offset)
        }
        pressed = false
        if (moved) {
            endDrag()
        } else if (!held && SystemClock.uptimeMillis() - startedAt < TAP_MILLIS) {
            tapped(tone)
        } else if (held && !chatSwipe) {
            toggleAgent()
        }
    }

    @Composable
    private fun Content(host: View) {
        val settings by app.settings.settings.collectAsState(initial = null)
        val status by remember { statusFlow(app) }.collectAsState(initial = OffStatus)
        val current = settings ?: return
        var textShown by remember { mutableStateOf(true) }
        LaunchedEffect(status) {
            if (status.urgent) hidden = false
            textShown = true
            if (status.idle) {
                delay(TEXT_SHOWN_MILLIS)
                textShown = false
            }
        }
        ArohiTheme(current.appearance) {
            val palette = LocalPalette.current
            val currentTone by rememberUpdatedState(status.tone)
            val currentVisible by rememberUpdatedState(inboxVisible)
            val currentRight by rememberUpdatedState(onRight)
            LaunchedEffect(currentTone, currentVisible, currentRight) {
                if (currentTone != StatusTone.WORKING) statusCardVisible = false
                if (currentVisible) {
                    val bounds = windows.currentWindowMetrics.bounds
                    val icon = iconPx()
                    val edge = if (onRight) bounds.width() - icon else icon
                    inboxWindow.show(edge, params.y + icon, onRight, icon)
                } else {
                    inboxWindow.hide()
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val textVisible = textShown && !hidden && !dragging && !inboxVisible
                val showCard = statusCardVisible && !inboxVisible && status.tone == StatusTone.WORKING && !hidden
                if (onRight) {
                    if (showCard) FloatingStatusCard(app, status.text, palette) else StatusText(status.text, textVisible, palette)
                }
                Box(Modifier.pointerInput(status.tone) { gestures(host, status.tone) }) {
                    if (hidden) {
                        Box(Modifier.padding(6.dp).size(14.dp).alpha(0.5f).background(palette.primary, CircleShape))
                    } else {
                        Icon(status.tone, palette, current)
                    }
                }
                if (!onRight) {
                    if (showCard) FloatingStatusCard(app, status.text, palette) else StatusText(status.text, textVisible, palette)
                }
            }
        }
    }

    @Composable
    private fun Icon(tone: StatusTone, palette: ArohiPalette, settings: AppSettings) {
        val state by app.agent.state.collectAsState()
        val level by app.agent.level.collectAsState()
        val tint = when (tone) {
            StatusTone.WAITING -> WaitingColor
            StatusTone.DONE -> DoneColor
            StatusTone.FAILED -> palette.danger
            else -> null
        }
        val orbState = when (tone) {
            StatusTone.OFF -> AgentState.OFFLINE
            StatusTone.LISTENING, StatusTone.THINKING, StatusTone.SPEAKING -> state
            else -> AgentState.IDLE
        }
        val blink by rememberInfiniteTransition(label = "blink").animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
            label = "blink",
        )
        val ring = remember { Animatable(0f) }
        LaunchedEffect(pressed) {
            if (pressed) ring.animateTo(1f, tween(HOLD_MILLIS.toInt(), easing = LinearEasing)) else ring.snapTo(0f)
        }
        val ringColor = palette.primary
        val alpha = when (tone) {
            StatusTone.OFF -> 0.55f
            StatusTone.WAITING -> blink
            else -> 1f
        }
        Box(Modifier.size(sizeDp.dp)) {
            ArohiOrb(
                design = settings.appearance.orbDesign,
                palette = if (tint == null) palette else palette.copy(primary = tint, secondary = tint),
                state = orbState,
                level = level,
                modifier = Modifier.matchParentSize().alpha(alpha),
                speed = settings.appearance.orbSpeed,
                glow = settings.appearance.glowIntensity,
                sizeFraction = 0.62f,
                showHud = false,
            )
            if (tone == StatusTone.WORKING) {
                val orbit by rememberInfiniteTransition(label = "orbit") .animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing)),
                    label = "orbit-angle",
                )
                Canvas(Modifier.matchParentSize()) {
                    val stroke = 2.5.dp.toPx()
                    val inset = stroke * 1.5f
                    drawArc(
                        color = palette.primary.copy(alpha = 0.18f),
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = Size(size.width - inset * 2, size.height - inset * 2),
                        style = Stroke(stroke),
                    )
                    drawArc(
                        color = palette.primary,
                        startAngle = orbit - 55f,
                        sweepAngle = 110f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = Size(size.width - inset * 2, size.height - inset * 2),
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
            } else {
                Canvas(Modifier.matchParentSize()) {
                    if (ring.value > 0f) {
                        val stroke = 3.dp.toPx()
                        drawArc(
                            color = ringColor,
                            startAngle = -90f,
                            sweepAngle = 360f * ring.value,
                            useCenter = false,
                            topLeft = Offset(stroke, stroke),
                            size = Size(size.width - stroke * 2, size.height - stroke * 2),
                            style = Stroke(stroke, cap = StrokeCap.Round),
                        )
                    }
                }
            }
            if (tone == StatusTone.WORKING) {
                CircularProgressIndicator(
                    Modifier.align(Alignment.BottomEnd).size(16.dp),
                    color = palette.primary,
                    strokeWidth = 2.dp,
                )
            }
        }
    }

    @Composable
    private fun StatusText(text: String, visible: Boolean, palette: ArohiPalette) {
        AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
            Text(
                text,
                Modifier
                    .background(palette.surface.copy(alpha = 0.9f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                color = palette.onSurface,
                fontSize = 12.sp,
                maxLines = 1,
            )
        }
    }

    private companion object {
        const val TAG = "icon"
    }
}
