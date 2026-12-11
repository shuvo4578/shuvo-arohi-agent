package dev.arohi.agent.overlay

import android.Manifest
import android.content.Intent
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.MainActivity
import dev.arohi.agent.agent.IconStatus
import dev.arohi.agent.agent.StatusTone
import dev.arohi.agent.chat.Role
import dev.arohi.agent.data.AppSettings
import dev.arohi.agent.data.ChatMode
import dev.arohi.agent.ui.theme.ArohiTheme
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr

/**
 * A see-through inbox that sits beside the floating icon and shows the last turns of the current
 * session: plain message text, no panel or bubble, at most two messages whose older one fades out.
 */
internal class FloatingInboxWindow(
    private val service: LifecycleService,
    private val app: ArohiApp,
) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private var view: ComposeView? = null
    private var owner: WindowOwner? = null
    private val params = WindowManager.LayoutParams(
        0,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    }

    /**
     * Puts the inbox on the free side of the icon. [iconEdgeX] is the icon's inner edge and
     * [iconBottom] its lower edge on the screen.
     */
    fun show(iconEdgeX: Int, iconBottom: Int, onRight: Boolean, iconSize: Int) {
        if (view != null) return
        val bounds = windows.currentWindowMetrics.bounds
        val margin = (10 * density).toInt()
        val width = (248 * density).toInt()
            .coerceAtMost(bounds.width() - iconSize - margin * 2)
            .coerceAtLeast((160 * density).toInt())
        params.width = width
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        val iconTop = iconBottom - iconSize
        params.gravity = Gravity.TOP or Gravity.LEFT
        params.x = if (onRight) iconEdgeX - margin - width else iconEdgeX + margin
        params.x = params.x.coerceIn(margin, (bounds.width() - width - margin).coerceAtLeast(margin))
        val desiredY = iconTop - margin
        params.y = desiredY.coerceIn(margin, (bounds.height() - (48 * density).toInt()).coerceAtLeast(margin))

        val made = ComposeView(service)
        val madeOwner = WindowOwner()
        made.setViewTreeLifecycleOwner(madeOwner)
        made.setViewTreeSavedStateRegistryOwner(madeOwner)
        made.setContent {
            val settings by app.settings.settings.collectAsState(initial = AppSettings())
            val status by remember { statusFlow(app) }.collectAsState(initial = IconStatus("Off", StatusTone.OFF, idle = true))
            ArohiTheme(settings.appearance) {
                InboxContent(app, status)
            }
        }
        try {
            windows.addView(made, params)
            view = made
            owner = madeOwner
        } catch (error: WindowManager.BadTokenException) {
            madeOwner.destroy()
            app.log.error(TAG, "Android did not allow the floating inbox to be shown", error)
        } catch (error: SecurityException) {
            madeOwner.destroy()
            app.log.error(TAG, "Permission to show the floating inbox was denied", error)
        } catch (error: RuntimeException) {
            madeOwner.destroy()
            app.log.error(TAG, "Floating inbox could not be attached", error)
        }
    }

    fun hide() {
        view?.let { current ->
            try {
                windows.removeView(current)
            } catch (error: IllegalArgumentException) {
                app.log.error(TAG, "Floating inbox view was already removed", error)
            } catch (error: WindowManager.BadTokenException) {
                app.log.error(TAG, "Floating inbox window token was no longer valid", error)
            }
        }
        view = null
        owner?.destroy()
        owner = null
    }

    private companion object {
        const val TAG = "floating-inbox"
    }
}

@Composable
private fun InboxContent(app: ArohiApp, status: IconStatus) {
    val palette = LocalPalette.current
    val messages by app.chat.messages.collectAsState()
    val micOn by app.agent.micOn.collectAsState()
    val settings by app.settings.settings.collectAsState(initial = AppSettings())
    val managerMode = settings.chatMode == ChatMode.MANAGER
    var draft by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // Only the newest turns are shown; older text is dropped instead of piling up.
    val shown = messages.filter { it.text.isNotBlank() }.takeLast(VISIBLE_MESSAGES)

    LaunchedEffect(Unit) {
        // The window is built only when the user opens the inbox, so typing can start at once.
        runCatching { focus.requestFocus() }
        keyboard?.show()
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)) {
        if (status.tone == StatusTone.WORKING) {
            FloatingStatusCard(app, status.text, palette)
        } else {
            Text(
                status.text,
                color = palette.onSurface,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(shadow = androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 8f)),
            )
        }
        AnimatedContent(
            targetState = shown,
            transitionSpec = {
                (slideInVertically(tween(FADE_MILLIS)) { it / 3 } + fadeIn(tween(FADE_MILLIS))) togetherWith
                    (slideOutVertically(tween(FADE_MILLIS)) { -it / 3 } + fadeOut(tween(FADE_MILLIS)))
            },
            label = "inbox-messages",
        ) { targetMessages ->
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = if (targetMessages.lastOrNull()?.role == Role.USER) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                targetMessages.forEach { message -> MarkedMessage(message.text, message.role, message.partial) }
            }
        }
        InputLine(
            draft = draft,
            onDraft = { draft = it },
            focus = focus,
            micOn = !managerMode && micOn,
            showMic = !managerMode,
            onMic = {
                if (!managerMode) {
                    val granted = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        if (micOn) app.agent.setMic(false) else app.agent.start(withMic = true)
                    } else {
                        app.chat.addNote(tr("Opening Arohi to request microphone permission.", "মাইক্রোফোনের অনুমতির জন্য আরোহী খুলছি।"))
                        val intent = Intent(app, MainActivity::class.java)
                            .putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        runCatching { app.startActivity(intent) }
                            .onFailure { app.log.error("floating-inbox", "Could not open Arohi for microphone permission", it) }
                    }
                }
            },
            onSend = {
                val text = draft.trim()
                if (text.isNotEmpty()) {
                    if (managerMode) app.manager.sendText(text) else app.agent.sendText(text)
                    draft = ""
                }
                focusManager.clearFocus()
                keyboard?.hide()
            },
        )
    }
}

/** One message as plain text with a soft shadow so it stays readable over any app. */
@Composable
private fun MarkedMessage(text: String, role: Role, partial: Boolean, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val color = when (role) {
        Role.USER -> palette.secondary
        Role.AGENT -> palette.onSurface
        Role.SYSTEM -> palette.muted
    }
    Text(
        if (partial) "$text ▍" else text,
        modifier,
        color = color,
        fontSize = if (role == Role.SYSTEM) 11.sp else 14.sp,
        fontWeight = if (role == Role.SYSTEM) FontWeight.Normal else FontWeight.Medium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(shadow = androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 8f)),
    )
}

@Composable
private fun InputLine(
    draft: String,
    onDraft: (String) -> Unit,
    focus: FocusRequester,
    micOn: Boolean,
    showMic: Boolean,
    onMic: () -> Unit,
    onSend: () -> Unit,
) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = draft,
            onValueChange = onDraft,
            modifier = Modifier.weight(1f).heightIn(min = 40.dp, max = 76.dp).padding(vertical = 10.dp).focusRequester(focus),
            textStyle = TextStyle(color = palette.onSurface, fontSize = 15.sp),
            cursorBrush = SolidColor(palette.primary),
            maxLines = 3,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() }),
            decorationBox = { field ->
                Box {
                    if (draft.isEmpty()) Text(tr("Type…", "লিখুন…"), color = palette.muted, fontSize = 14.sp)
                    field()
                }
            },
        )
        if (showMic) {
            IconButton(onClick = onMic) {
                Icon(
                    if (micOn) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                    contentDescription = tr("Toggle microphone", "মাইক্রোফোন চালু বা বন্ধ"),
                    tint = if (micOn) palette.secondary else palette.muted,
                )
            }
        }
        IconButton(onClick = onSend, enabled = draft.isNotBlank()) {
            Icon(
                Icons.AutoMirrored.Rounded.Send,
                contentDescription = tr("Send", "পাঠান"),
                tint = if (draft.isNotBlank()) palette.primary else palette.muted,
            )
        }
    }
}

private const val VISIBLE_MESSAGES = 2
private const val FADE_MILLIS = 520
