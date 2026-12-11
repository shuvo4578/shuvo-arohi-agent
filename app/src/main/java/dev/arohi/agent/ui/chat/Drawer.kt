package dev.arohi.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.data.Appearance
import dev.arohi.agent.ui.Section
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudLabel
import dev.arohi.agent.ui.components.glass
import dev.arohi.agent.ui.components.hudBackdrop
import dev.arohi.agent.ui.orb.ArohiOrb
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr

/** The side menu: a small live orb, the agent's name and every section of the app. */
@Composable
fun DrawerPanel(
    appearance: Appearance,
    state: AgentState,
    level: Float,
    sessionId: String,
    onNewChat: () -> Unit,
    onOpen: (Section) -> Unit,
) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxHeight().width(304.dp)) {
        Column(
            Modifier.weight(1f).fillMaxHeight().hudBackdrop().statusBarsPadding().navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ArohiOrb(
                    design = appearance.orbDesign,
                    palette = palette,
                    state = state,
                    level = level,
                    modifier = Modifier.size(64.dp),
                    speed = appearance.orbSpeed,
                    glow = appearance.glowIntensity,
                    sizeFraction = 0.62f,
                    showHud = false,
                )
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("AROHI", style = MaterialTheme.typography.titleLarge, color = palette.onSurface)
                    Text(
                        tr("SESSION ", "সেশন ") + sessionId,
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.muted,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            HudButton(
                tr("New chat", "নতুন চ্যাট"),
                onNewChat,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Rounded.Add,
            )
            Spacer(Modifier.height(18.dp))
            HudLabel(tr("Control deck", "কন্ট্রোল ডেক"))
            Spacer(Modifier.height(10.dp))
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Section.entries.forEachIndexed { index, section ->
                    Row(
                        Modifier.fillMaxWidth().glass(strength = 0.55f).clickable { onOpen(section) }
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "%02d".format(index + 1),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.primary.copy(alpha = 0.7f),
                        )
                        Spacer(Modifier.width(12.dp))
                        Icon(section.icon, contentDescription = null, tint = palette.primary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(section.title, style = MaterialTheme.typography.bodyLarge, color = palette.onSurface)
                    }
                }
            }
        }
        // Glowing edge where the panel meets the chat.
        Box(
            Modifier.fillMaxHeight().width(1.dp).background(
                Brush.verticalGradient(listOf(Color.Transparent, palette.primary, palette.secondary, Color.Transparent)),
            ),
        )
    }
}
