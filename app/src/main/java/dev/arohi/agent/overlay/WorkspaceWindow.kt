package dev.arohi.agent.overlay

import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.PermissionRequest
import dev.arohi.agent.agent.SandboxDecision
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudIconButton
import dev.arohi.agent.ui.theme.ArohiPalette
import dev.arohi.agent.ui.theme.ArohiTheme
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

private const val MAX_IMAGE_SIDE = 2048
private val BUTTON_SIZE = 34.dp

/** Calls [onStep] with how far the finger is from where it went down, for something that follows the finger. */
private suspend fun PointerInputScope.dragSteps(onStep: (Offset) -> Unit) = awaitEachGesture {
    val down = awaitFirstDown()
    var moved = false
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
        if (!change.pressed) break
        val offset = change.position - down.position
        if (!moved && offset.getDistance() > viewConfiguration.touchSlop) moved = true
        if (moved) {
            change.consume()
            onStep(offset)
        }
    }
}

/**
 * The display window drawn over other apps by [service]. It draws what [Workspace] wants and writes
 * back what really happened: whether it is on the screen, where, and what each tab loaded.
 */
class WorkspaceWindow(private val service: LifecycleService, private val app: ArohiApp) {
    private val workspace = app.workspace
    private val windows = service.getSystemService(WindowManager::class.java)
    private val pages = DisplayPages(service, workspace)
    private val images = mutableStateMapOf<Int, ImageBitmap>()
    private val params = WindowManager.LayoutParams(
        0,
        0,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    }
    private var view: ComposeView? = null
    private var owner: WindowOwner? = null
    private var mode = ScreenMode.HIDDEN

    init {
        workspace.evaluate = { id, script -> withContext(Dispatchers.Main) { pages.evaluate(id, script) } }
    }

    /** Makes the screen match [state]. [iconShown] says whether the floating icon is there to minimize into. */
    fun sync(state: WorkspaceState, iconShown: Boolean) {
        pages.keepOnly(state.tabs.mapTo(HashSet()) { it.id })
        images.keys.retainAll(state.tabs.mapTo(HashSet()) { it.id })
        state.tabs.forEach(::prepare)
        mode = when {
            !state.open -> ScreenMode.HIDDEN
            state.minimized && iconShown -> ScreenMode.ICON
            state.minimized -> ScreenMode.BAR
            state.maximized -> ScreenMode.MAXIMIZED
            else -> ScreenMode.WINDOW
        }
        if (mode == ScreenMode.HIDDEN || mode == ScreenMode.ICON) {
            remove()
        } else {
            place(state)
            if (view == null) add() else view?.let { windows.updateViewLayout(it, params) }
        }
        publish()
    }

    /** Takes the window off the screen and ends every page. */
    fun close() {
        workspace.evaluate = null
        remove()
        pages.keepOnly(emptySet())
        images.clear()
        mode = ScreenMode.HIDDEN
        publish()
    }

    /** Loads the tab's content even when the tab is not the one shown, so its report is always real. */
    private fun prepare(tab: DisplayTab) {
        if (tab.kind.isPage) {
            pages.load(tab)
            return
        }
        if (workspace.reports.value[tab.id]?.version == tab.version) return
        workspace.beginReport(tab.id, tab.version)
        if (tab.kind == DisplayKind.TEXT) {
            workspace.report(tab.id, tab.version) { it.copy(loaded = true) }
            return
        }
        images.remove(tab.id)
        service.lifecycleScope.launch {
            val picture = withContext(Dispatchers.IO) { decode(tab.source) }
            if (picture == null) {
                workspace.report(tab.id, tab.version) { it.copy(failure = "No picture could be read from ${tab.source}") }
            } else if (workspace.state.value.tabs.any { it.id == tab.id && it.version == tab.version }) {
                images[tab.id] = picture
                workspace.report(tab.id, tab.version) { it.copy(loaded = true) }
            }
        }
    }

    private fun decode(path: String): ImageBitmap? {
        if (!File(path).canRead()) return null
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, size)
        var sample = 1
        while (maxOf(size.outWidth, size.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }

    private fun place(state: WorkspaceState) {
        val bounds = windows.currentWindowMetrics.bounds
        val frame = state.frame
        if (mode == ScreenMode.MAXIMIZED) {
            params.x = 0
            params.y = 0
            params.width = WindowManager.LayoutParams.MATCH_PARENT
            params.height = WindowManager.LayoutParams.MATCH_PARENT
        } else {
            params.x = (frame.x * bounds.width()).roundToInt()
            params.y = (frame.y * bounds.height()).roundToInt()
            params.width = (frame.width * bounds.width()).roundToInt()
            params.height = if (mode == ScreenMode.BAR) {
                WindowManager.LayoutParams.WRAP_CONTENT
            } else {
                (frame.height * bounds.height()).roundToInt()
            }
        }
        // The window takes the keyboard only while the user has taken over, so that other apps keep their keys otherwise.
        params.flags = if (state.userControl) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
    }

    private fun add() {
        val made = ComposeView(service)
        val madeOwner = WindowOwner()
        made.setViewTreeLifecycleOwner(madeOwner)
        made.setViewTreeSavedStateRegistryOwner(madeOwner)
        made.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = publish()

            override fun onViewDetachedFromWindow(v: View) = publish()
        })
        made.setContent { Content() }
        try {
            windows.addView(made, params)
        } catch (e: WindowManager.BadTokenException) {
            madeOwner.destroy()
            app.log.error(TAG, "Android did not allow the display window to be shown", e)
            return
        }
        view = made
        owner = madeOwner
    }

    private fun remove() {
        view?.let { windows.removeView(it) }
        view = null
        owner?.destroy()
        owner = null
    }

    /** Writes what is really on the screen, read from the window's own view. */
    private fun publish() {
        val shown = view
        val attached = shown?.isAttachedToWindow == true
        val bounds = windows.currentWindowMetrics.bounds
        val frame = if (shown != null && attached && mode != ScreenMode.MAXIMIZED && shown.width > 0) {
            Frame(
                params.x.toFloat() / bounds.width(),
                params.y.toFloat() / bounds.height(),
                shown.width.toFloat() / bounds.width(),
                shown.height.toFloat() / bounds.height(),
            )
        } else {
            null
        }
        workspace.screen.value = ScreenFacts(attached, if (attached || mode == ScreenMode.ICON) mode else ScreenMode.HIDDEN, frame)
    }

    private fun moveBy(offset: Offset) {
        val state = workspace.state.value
        if (state.maximized) return
        val bounds = windows.currentWindowMetrics.bounds
        workspace.setFrame(state.frame.copy(x = state.frame.x + offset.x / bounds.width(), y = state.frame.y + offset.y / bounds.height()))
    }

    private fun resizeBy(offset: Offset) {
        val state = workspace.state.value
        if (state.maximized) return
        val bounds = windows.currentWindowMetrics.bounds
        workspace.setFrame(
            state.frame.copy(width = state.frame.width + offset.x / bounds.width(), height = state.frame.height + offset.y / bounds.height()),
        )
    }

    @Composable
    private fun Content() {
        val settings by app.settings.settings.collectAsState(initial = null)
        val state by workspace.state.collectAsState()
        val reports by workspace.reports.collectAsState()
        val asked by app.permissions.pending.collectAsState()
        val current = settings ?: return
        val tab = state.current ?: return
        ArohiTheme(current.appearance) {
            val palette = LocalPalette.current
            val shape = RoundedCornerShape(if (state.maximized) 0.dp else 14.dp)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(palette.background)
                    .border(1.dp, if (state.userControl) palette.secondary else palette.primary.copy(alpha = 0.5f), shape),
            ) {
                Header(state, tab, palette)
                asked?.let { Question(it, palette) }
                if (state.minimized) return@Column
                if (state.tabs.size > 1) Tabs(state, palette)
                Box(Modifier.fillMaxSize()) {
                    Body(tab)
                    reports[tab.id]?.takeIf { it.version == tab.version }?.failure?.let { failure ->
                        Text(
                            failure,
                            Modifier.align(Alignment.BottomStart).fillMaxWidth().background(palette.surface).padding(8.dp),
                            color = palette.danger,
                            fontSize = 12.sp,
                        )
                    }
                    if (!state.maximized) {
                        Box(Modifier.align(Alignment.BottomEnd).size(30.dp).pointerInput(Unit) { dragSteps(::resizeBy) }) {
                            Box(
                                Modifier.align(Alignment.BottomEnd).padding(4.dp).size(12.dp)
                                    .background(palette.primary.copy(alpha = 0.7f), RoundedCornerShape(3.dp)),
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Header(state: WorkspaceState, tab: DisplayTab, palette: ArohiPalette) {
        Row(Modifier.fillMaxWidth().background(palette.surface), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).pointerInput(Unit) { dragSteps(::moveBy) }.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val kindIcon = when (tab.kind) {
                    DisplayKind.CANVAS -> Icons.Default.Dashboard
                    DisplayKind.BROWSER -> Icons.Default.Language
                    DisplayKind.TEXT -> Icons.Default.Description
                    DisplayKind.IMAGE -> Icons.Default.Image
                }
                Icon(kindIcon, contentDescription = tab.kind.label, Modifier.size(18.dp), tint = palette.primary)
                Text(
                    tab.title,
                    Modifier.padding(start = 8.dp),
                    color = palette.onSurface,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HudIconButton(
                Icons.Default.PanTool,
                if (state.userControl) tr("Give control back", "নিয়ন্ত্রণ ফিরিয়ে দিন") else tr("Take over", "নিজে চালান"),
                { workspace.setUserControl(!state.userControl) },
                size = BUTTON_SIZE,
                tint = if (state.userControl) palette.secondary else palette.muted,
                filled = state.userControl,
            )
            HudIconButton(
                Icons.Default.Remove,
                if (state.minimized) tr("Bring back", "ফিরিয়ে আনুন") else tr("Minimize", "ছোট করুন"),
                { workspace.setMinimized(!state.minimized) },
                size = BUTTON_SIZE,
            )
            HudIconButton(
                if (state.maximized) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                if (state.maximized) tr("Make smaller", "ছোট জানালা") else tr("Maximize", "বড় করুন"),
                { workspace.setMaximized(!state.maximized) },
                size = BUTTON_SIZE,
            )
            HudIconButton(Icons.Default.Close, tr("Close", "বন্ধ করুন"), { workspace.closeAll() }, size = BUTTON_SIZE, tint = palette.danger)
        }
    }

    /** The agent's question to the user, shown here because the app's own screen may not be in front. */
    @Composable
    private fun Question(request: PermissionRequest, palette: ArohiPalette) {
        Column(Modifier.fillMaxWidth().background(palette.surface).padding(10.dp)) {
            Text(request.title, color = palette.onSurface, fontSize = 14.sp)
            Text(request.detail, color = palette.muted, fontSize = 12.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 8.dp)) {
                HudButton(tr("Deny", "না"), { app.permissions.answer(request.id, SandboxDecision.DENY) })
                HudButton(tr("Session", "সেশন"), { app.permissions.answer(request.id, SandboxDecision.ALLOW_SESSION) }, Modifier.padding(start = 10.dp))
                HudButton(tr("Once", "একবার"), { app.permissions.answer(request.id, SandboxDecision.ALLOW_ONCE) }, Modifier.padding(start = 10.dp), primary = true)
            }
        }
    }

    @Composable
    private fun Tabs(state: WorkspaceState, palette: ArohiPalette) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp)) {
            state.tabs.forEach { tab ->
                val chosen = tab.id == state.selected
                Row(
                    Modifier
                        .padding(end = 6.dp)
                        .background(if (chosen) palette.primary.copy(alpha = 0.25f) else palette.surface, RoundedCornerShape(8.dp))
                        .clickable { workspace.select(tab.id) }
                        .padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tab.title.take(18), color = if (chosen) palette.onSurface else palette.muted, fontSize = 12.sp, maxLines = 1)
                    Icon(
                        Icons.Default.Close,
                        contentDescription = tr("Close tab", "ট্যাব বন্ধ করুন"),
                        Modifier.clickable { workspace.closeTab(tab.id) }.padding(6.dp).size(14.dp),
                        tint = palette.muted,
                    )
                }
            }
        }
    }

    @Composable
    private fun Body(tab: DisplayTab) {
        val palette = LocalPalette.current
        when (tab.kind) {
            DisplayKind.CANVAS, DisplayKind.BROWSER -> key(tab.id, tab.version) {
                AndroidView(factory = { pages.viewFor(tab) }, modifier = Modifier.fillMaxSize())
            }
            DisplayKind.TEXT -> Text(
                tab.source,
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp),
                color = palette.onSurface,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
            DisplayKind.IMAGE -> images[tab.id]?.let { picture ->
                Image(picture, contentDescription = tab.title, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
        }
    }

    private companion object {
        const val TAG = "display"
    }
}
