package dev.arohi.agent.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.arohi.agent.agent.PermissionBroker
import dev.arohi.agent.agent.SandboxDecision
import dev.arohi.agent.ui.components.HudButton
import dev.arohi.agent.ui.components.HudDialog
import dev.arohi.agent.ui.theme.LocalPalette
import dev.arohi.agent.ui.tr

/**
 * Shown only for a risky command inside the Linux sandbox. Other agent actions are agreed in
 * ordinary conversation, so this dialog never appears for them.
 */
@Composable
fun PermissionPrompt(broker: PermissionBroker) {
    val request by broker.pending.collectAsStateWithLifecycle()
    val current = request ?: return
    val palette = LocalPalette.current
    HudDialog(
        title = tr("Risky sandbox command", "স্যান্ডবক্সে ঝুঁকিপূর্ণ কমান্ড"),
        onDismiss = { broker.answer(current.id, SandboxDecision.DENY) },
        accent = palette.secondary,
        buttons = {
            HudButton(tr("Deny", "না"), { broker.answer(current.id, SandboxDecision.DENY) }, color = palette.danger)
            HudButton(tr("Session", "সেশন"), { broker.answer(current.id, SandboxDecision.ALLOW_SESSION) })
            HudButton(tr("Once", "একবার"), { broker.answer(current.id, SandboxDecision.ALLOW_ONCE) }, primary = true)
        },
    ) {
        Text(current.title, style = MaterialTheme.typography.titleMedium, color = palette.onSurface)
        if (current.detail.isNotBlank()) {
            Text(current.detail, style = MaterialTheme.typography.bodyMedium, color = palette.muted)
        }
        Text(
            tr(
                "Session allows this same command for the rest of this chat only.",
                "সেশন মানে এই একই কমান্ড শুধু এই চ্যাটের বাকি সময়টুকুতে আর জিজ্ঞেস করা হবে না।",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = palette.muted,
        )
    }
}
