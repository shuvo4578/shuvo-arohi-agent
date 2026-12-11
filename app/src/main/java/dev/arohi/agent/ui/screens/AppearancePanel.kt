package dev.arohi.agent.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.data.Appearance
import dev.arohi.agent.data.OrbDesign
import dev.arohi.agent.ui.components.ChipShape
import dev.arohi.agent.ui.components.HudChip
import dev.arohi.agent.ui.components.HudPanel
import dev.arohi.agent.ui.components.HudSliderRow
import dev.arohi.agent.ui.components.HudSwitchRow
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.orb.ArohiOrb
import dev.arohi.agent.ui.theme.ArohiPalettes
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr

private val ORB_COLOR_PRESETS = listOf(
    0xFF35E0FF, 0xFF4D7CFF, 0xFFB98CFF, 0xFFFF6FD8, 0xFFFF4D6D,
    0xFFFF9E3D, 0xFFFFD24D, 0xFF3DFFA8, 0xFF2ED3C6, 0xFFFFFFFF,
)

internal fun designLabel(design: OrbDesign): String = when (design) {
    OrbDesign.PLASMA_CORE -> tr("Plasma Core", "প্লাজমা কোর")
    OrbDesign.ENERGY_RINGS -> tr("Energy Rings", "এনার্জি রিং")
    OrbDesign.NEBULA_SWIRL -> tr("Nebula Swirl", "নেবুলা ঘূর্ণি")
    OrbDesign.HOLO_GRID -> tr("Holo Grid", "হলো গ্রিড")
    OrbDesign.LIQUID_METAL -> tr("Liquid Metal", "লিকুইড মেটাল")
}

/** Orb design, theme, colour and motion settings with a live preview. */
@Composable
fun AppearancePanel(appearance: Appearance, onChange: ((Appearance) -> Appearance) -> Unit) {
    val palette = LocalPalette.current

    HudPanel(tr("Live preview", "লাইভ প্রিভিউ")) {
        ArohiOrb(
            design = appearance.orbDesign,
            palette = palette,
            state = AgentState.SPEAKING,
            level = 0.35f,
            modifier = Modifier.fillMaxWidth().height(230.dp),
            speed = appearance.orbSpeed,
            glow = appearance.glowIntensity,
            sizeFraction = 0.5f,
        )
    }

    HudPanel(tr("Orb design", "অর্ব ডিজাইন")) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OrbDesign.entries.forEach { design ->
                val selected = design == appearance.orbDesign
                Column(
                    Modifier
                        .glass(accent = if (selected) palette.primary else palette.muted, strength = if (selected) 1f else 0.4f)
                        .clickable { onChange { it.copy(orbDesign = design) } }
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ArohiOrb(
                        design = design,
                        palette = palette,
                        state = AgentState.IDLE,
                        level = 0f,
                        modifier = Modifier.size(84.dp),
                        sizeFraction = 0.6f,
                        showHud = false,
                    )
                    Text(
                        designLabel(design),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) palette.primary else palette.muted,
                    )
                }
            }
        }
    }

    HudPanel(tr("Theme", "থিম")) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ArohiPalettes.forEach { theme ->
                val selected = !appearance.rgbCycle && appearance.themeId == theme.id
                Column(
                    Modifier
                        .glass(accent = theme.primary, strength = if (selected) 1f else 0.4f)
                        .clickable { onChange { it.copy(themeId = theme.id, rgbCycle = false, customOrbColor = null) } }
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier.size(width = 96.dp, height = 40.dp).clip(ChipShape)
                            .background(Brush.linearGradient(listOf(theme.primary, theme.secondary, theme.deep))),
                    )
                    Text(
                        theme.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) theme.primary else palette.muted,
                    )
                }
            }
        }
        HudSwitchRow(
            title = tr("RGB theme", "RGB থিম"),
            description = tr("Orb and accents cycle through the full spectrum", "অর্ব ও রঙ পুরো বর্ণালি জুড়ে ঘুরবে"),
            checked = appearance.rgbCycle,
            onCheckedChange = { on -> onChange { it.copy(rgbCycle = on) } },
        )
    }

    HudPanel(tr("Orb colour", "অর্বের রঙ")) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HudChip(
                tr("Theme colour", "থিমের রঙ"),
                selected = appearance.customOrbColor == null && !appearance.rgbCycle,
                onClick = { onChange { it.copy(customOrbColor = null, rgbCycle = false) } },
            )
            ORB_COLOR_PRESETS.forEach { argb ->
                val selected = appearance.customOrbColor == argb && !appearance.rgbCycle
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(Color(argb.toInt()))
                        .border(2.dp, if (selected) palette.onSurface else Color.Transparent, CircleShape)
                        .clickable { onChange { it.copy(customOrbColor = argb, rgbCycle = false) } },
                )
            }
        }
        Text(tr("CUSTOM COLOUR", "নিজের রঙ"), style = MaterialTheme.typography.labelSmall, color = palette.muted)
        HuePicker(
            initialArgb = appearance.customOrbColor,
            onPick = { argb -> onChange { it.copy(customOrbColor = argb, rgbCycle = false) } },
        )
    }

    HudPanel(tr("Motion", "গতি")) {
        var speed by remember(appearance.orbSpeed) { mutableFloatStateOf(appearance.orbSpeed) }
        HudSliderRow(
            title = tr("Animation speed", "অ্যানিমেশনের গতি"),
            value = speed,
            range = 0.3f..2.5f,
            onValueChange = { speed = it },
            valueText = "%.1f×".format(speed),
            onValueChangeFinished = { onChange { it.copy(orbSpeed = speed) } },
        )
        var glow by remember(appearance.glowIntensity) { mutableFloatStateOf(appearance.glowIntensity) }
        HudSliderRow(
            title = tr("Glow intensity", "আভার তীব্রতা"),
            value = glow,
            range = 0.2f..1.8f,
            onValueChange = { glow = it },
            valueText = "%.1f×".format(glow),
            onValueChangeFinished = { onChange { it.copy(glowIntensity = glow) } },
        )
    }
}

/** A hue spectrum bar and a brightness-to-white bar; together they pick any vivid colour. */
@Composable
private fun HuePicker(initialArgb: Long?, onPick: (Long) -> Unit) {
    val start = remember(initialArgb) {
        FloatArray(3).also { android.graphics.Color.colorToHSV((initialArgb ?: 0xFF35E0FF).toInt(), it) }
    }
    var hue by remember(initialArgb) { mutableFloatStateOf(start[0]) }
    var saturation by remember(initialArgb) { mutableFloatStateOf(start[1].coerceAtLeast(0.05f)) }

    fun pick() = onPick(Color.hsv(hue, saturation, 1f).toArgb().toLong() and 0xFFFFFFFFL)

    val spectrum = remember { List(13) { Color.hsv(it * 30f % 360f, 1f, 1f) } }
    PickerBar(
        brush = Brush.horizontalGradient(spectrum),
        fraction = hue / 360f,
        onFraction = { hue = (it * 360f).coerceIn(0f, 359.9f) },
        onDone = ::pick,
    )
    PickerBar(
        brush = Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f))),
        fraction = saturation,
        onFraction = { saturation = it.coerceIn(0.05f, 1f) },
        onDone = ::pick,
    )
}

@Composable
private fun PickerBar(brush: Brush, fraction: Float, onFraction: (Float) -> Unit, onDone: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier.fillMaxWidth().height(30.dp).clip(ChipShape).background(brush)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onFraction((offset.x / size.width).coerceIn(0f, 1f))
                    onDone()
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(onDragEnd = onDone) { change, _ ->
                    onFraction((change.position.x / size.width).coerceIn(0f, 1f))
                }
            }
            .drawBehind {
                val x = size.width * fraction.coerceIn(0f, 1f)
                drawLine(palette.background, Offset(x, 0f), Offset(x, size.height), strokeWidth = 6.dp.toPx())
                drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
                drawRect(palette.primary.copy(alpha = 0.5f), style = Stroke(1.dp.toPx()))
            },
    )
}
