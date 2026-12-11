package dev.arohi.agent.overlay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.agent.StepState
import dev.arohi.agent.ui.theme.ArohiPalette
import dev.arohi.agent.ui.tr

/** The task in progress with its last checked steps, shown beside the orb and above the inbox. */
@Composable
internal fun FloatingStatusCard(app: ArohiApp, text: String, palette: ArohiPalette, modifier: Modifier = Modifier) {
    val change by app.ledger.changes.collectAsState()
    val task = remember(change) { app.ledger.currentTask() }
    val steps = remember(change, task?.id) { app.ledger.stepsOf(task?.id).takeLast(3) }
    Column(
        modifier.widthIn(max = 220.dp)
            .background(palette.surface.copy(alpha = 0.96f), RoundedCornerShape(14.dp))
            .border(1.dp, palette.primary.copy(alpha = 0.75f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(
            task?.title ?: text,
            color = palette.onSurface,
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        steps.forEach { step ->
            val stateText = when (step.state) {
                StepState.RUNNING -> tr("Running", "চলছে")
                StepState.SUCCEEDED -> tr("Checked", "যাচাই হয়েছে")
                StepState.FAILED -> tr("Failed", "ব্যর্থ")
                StepState.UNVERIFIED -> tr("Not checked", "যাচাই হয়নি")
            }
            Text("${step.label} · $stateText", color = palette.primary, fontSize = 10.sp, maxLines = 2)
        }
    }
}
