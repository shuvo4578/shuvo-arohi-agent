package dev.arohi.agent.ui.components

import android.content.ClipData
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.launch

/** Panel shape used across the app: two opposite corners are cut, like a HUD plate. */
val PanelShape: Shape = CutCornerShape(topStart = 14.dp, bottomEnd = 14.dp)
val ChipShape: Shape = CutCornerShape(topStart = 7.dp, bottomEnd = 7.dp)

/** Translucent dark glass with a thin glowing edge. [accent] tints the edge. */
@Composable
fun Modifier.glass(shape: Shape = PanelShape, accent: Color = LocalPalette.current.primary, strength: Float = 1f): Modifier {
    val palette = LocalPalette.current
    return this
        .clip(shape)
        .background(
            Brush.verticalGradient(
                listOf(palette.surface.copy(alpha = 0.82f), palette.background.copy(alpha = 0.72f)),
            ),
        )
        .border(
            width = 1.dp,
            brush = Brush.linearGradient(
                listOf(
                    accent.copy(alpha = 0.70f * strength),
                    accent.copy(alpha = 0.10f * strength),
                    palette.secondary.copy(alpha = 0.45f * strength),
                ),
            ),
            shape = shape,
        )
}

/** Faint technical backdrop for sub-screens: a glow from the top and a fine grid. */
@Composable
fun Modifier.hudBackdrop(): Modifier {
    val palette = LocalPalette.current
    return this
        .background(palette.background)
        .drawBehind {
            drawRect(
                Brush.radialGradient(
                    listOf(palette.primary.copy(alpha = 0.16f), Color.Transparent),
                    center = Offset(size.width * 0.5f, 0f),
                    radius = size.width * 1.1f,
                ),
            )
            val step = 28.dp.toPx()
            val line = palette.primary.copy(alpha = 0.045f)
            var x = 0f
            while (x < size.width) {
                drawLine(line, Offset(x, 0f), Offset(x, size.height))
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(line, Offset(0f, y), Offset(size.width, y))
                y += step
            }
        }
}

/** Small caps label in the monospace HUD style, e.g. "VOICE MODELS". */
@Composable
fun HudLabel(text: String, modifier: Modifier = Modifier, color: Color = LocalPalette.current.primary) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width = 10.dp, height = 2.dp).background(color))
        Spacer(Modifier.width(8.dp))
        Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1)
    }
}

/** A titled glass panel. */
@Composable
fun HudPanel(
    title: String?,
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().glass().padding(padding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (title != null) HudLabel(title)
        content()
    }
}

/** Round icon button with a glass body. */
@Composable
fun HudIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    tint: Color = LocalPalette.current.primary,
    filled: Boolean = false,
) {
    val body = if (filled) {
        Modifier.clip(CircleShape).background(Brush.linearGradient(listOf(tint, LocalPalette.current.secondary)))
    } else {
        Modifier.glass(CircleShape, accent = tint)
    }
    Box(
        modifier.size(size).then(body).clickable(onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = if (filled) LocalPalette.current.background else tint,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

/** Text button in the HUD style. [primary] gives it a filled gradient body. */
@Composable
fun HudButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
    color: Color = LocalPalette.current.primary,
) {
    val palette = LocalPalette.current
    val alpha = if (enabled) 1f else 0.4f
    val body = if (primary) {
        Modifier.clip(ChipShape).background(
            Brush.linearGradient(listOf(color.copy(alpha = alpha), palette.secondary.copy(alpha = alpha))),
        )
    } else {
        Modifier.glass(ChipShape, accent = color, strength = alpha)
    }
    val content = if (primary) palette.background else color.copy(alpha = alpha)
    Row(
        modifier.then(body).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = content, maxLines = 1)
    }
}

@Composable
internal fun HudCopyButton(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
    tint: Color = LocalPalette.current.muted,
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copied = tr("Copied", "কপি হয়েছে")
    IconButton(
        modifier = modifier.size(size),
        enabled = value.isNotEmpty(),
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, value)))
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                }
            }
        },
    ) {
        Icon(
            Icons.Rounded.ContentCopy,
            contentDescription = label,
            modifier = Modifier.size(size * 0.62f),
            tint = if (value.isNotEmpty()) tint else tint.copy(alpha = 0.38f),
        )
    }
}

/** Selectable chip, used for choosing one of a few options. */
@Composable
fun HudChip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val body = if (selected) {
        Modifier.clip(ChipShape).background(palette.primary.copy(alpha = 0.22f)).border(1.dp, palette.primary, ChipShape)
    } else {
        Modifier.glass(ChipShape, strength = 0.45f)
    }
    Text(
        text,
        modifier = modifier.then(body).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = if (selected) palette.primary else palette.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Full-screen frame for every section opened from the drawer. */
@Composable
fun HudScreen(
    title: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxSize().hudBackdrop().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HudIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack, size = 40.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title.uppercase(),
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier.height(2.dp).width(56.dp)
                        .background(Brush.horizontalGradient(listOf(palette.primary, Color.Transparent))),
                )
            }
            actions()
        }
        Column(Modifier.fillMaxSize().padding(contentPadding), content = content)
    }
}
