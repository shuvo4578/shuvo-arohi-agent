package dev.arohi.agent.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr

/** Text input on glass. With [secret] the text is masked and can be revealed with the eye icon. */
@Composable
fun HudTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String = "",
    secret: Boolean = false,
    singleLine: Boolean = true,
    monospace: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    minHeight: Int = 0,
) {
    val palette = LocalPalette.current
    var revealed by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) {
            Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = palette.muted)
        }
        Row(
            Modifier.fillMaxWidth().glass(ChipShape, strength = 0.6f).padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
        ) {
            Box(Modifier.weight(1f).heightIn(min = minHeight.dp)) {
                if (value.isEmpty()) {
                    Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = palette.muted.copy(alpha = 0.6f))
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = singleLine,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = palette.onSurface,
                        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                    ),
                    cursorBrush = SolidColor(palette.primary),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (secret) KeyboardType.Password else keyboardType,
                    ),
                    visualTransformation = if (secret && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
                )
            }
            if (secret) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = tr("Show or hide", "দেখাও বা লুকাও"),
                    tint = palette.muted,
                    modifier = Modifier.size(20.dp).clickable { revealed = !revealed },
                )
            }
        }
    }
}

/** A row with a title, optional description and a switch. */
@Composable
fun HudSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    enabled: Boolean = true,
) {
    val palette = LocalPalette.current
    Row(
        modifier.fillMaxWidth().clickable(enabled = enabled) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = palette.onSurface.copy(alpha = if (enabled) 1f else 0.4f))
            if (description != null) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = palette.muted)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.background,
                checkedTrackColor = palette.primary,
                uncheckedThumbColor = palette.muted,
                uncheckedTrackColor = Color.Transparent,
                uncheckedBorderColor = palette.muted.copy(alpha = 0.5f),
            ),
        )
    }
}

/** A labelled slider that shows its current value. */
@Composable
fun HudSliderRow(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueText: String = "%.1f".format(value),
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = palette.onSurface, modifier = Modifier.weight(1f))
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = palette.primary)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = palette.primary,
                activeTrackColor = palette.primary,
                inactiveTrackColor = palette.primary.copy(alpha = 0.18f),
            ),
        )
    }
}

/** Modal glass dialog with a title, scrolling body and a row of buttons. */
@Composable
fun HudDialog(
    title: String,
    onDismiss: () -> Unit,
    buttons: @Composable () -> Unit,
    accent: Color = LocalPalette.current.primary,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().glass(accent = accent).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HudLabel(title, color = accent)
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) { content() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) { buttons() }
        }
    }
}

/** Asks the user to confirm something that cannot be undone. */
@Composable
fun ConfirmDialog(title: String, message: String, confirmText: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val palette = LocalPalette.current
    HudDialog(
        title = title,
        onDismiss = onDismiss,
        accent = palette.danger,
        buttons = {
            HudButton(tr("Cancel", "বাতিল"), onDismiss, color = palette.muted)
            HudButton(confirmText, { onConfirm(); onDismiss() }, primary = true, color = palette.danger)
        },
    ) {
        Text(message, style = MaterialTheme.typography.bodyMedium, color = palette.onSurface)
    }
}

/** Shown when a list has nothing in it yet. */
@Composable
fun EmptyHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.fillMaxWidth().padding(vertical = 28.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = LocalPalette.current.muted,
        textAlign = TextAlign.Center,
    )
}

/**
 * A text field that keeps what is being typed locally and reports every change through
 * [onChange]. Use it for values that are saved asynchronously, so typing never stutters.
 * Wrap it in `key(...)` to reset it when the saved value is replaced from elsewhere.
 */
@Composable
fun BoundTextField(
    initial: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String = "",
    monospace: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    // Null until the user types, so a saved value that loads late still shows up.
    var typed by remember { mutableStateOf<String?>(null) }
    HudTextField(
        value = typed ?: initial,
        onValueChange = {
            typed = it
            onChange(it)
        },
        modifier = modifier,
        label = label,
        placeholder = placeholder,
        monospace = monospace,
        keyboardType = keyboardType,
    )
}
