package dev.arohi.agent.ui.orb

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.data.OrbDesign
import dev.arohi.agent.ui.theme.ArohiPalette
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Everything a design needs to draw one frame. */
class OrbFrame(
    /** Seconds since the orb appeared, already scaled by the user's speed setting. */
    val time: Float,
    /** Smoothed activity 0..1: how energetic the orb should look. */
    val energy: Float,
    /** Smoothed audio level 0..1 of whoever is talking. */
    val level: Float,
    val state: AgentState,
    val center: Offset,
    /** Radius of the orb body in pixels. */
    val radius: Float,
    val glow: Float,
    val primary: Color,
    val secondary: Color,
    val deep: Color,
    /** Pixels per dp, for stroke widths and dot sizes. */
    val dp: Float,
    /** Scratch path reused every frame to avoid allocations. Call rewind() before use. */
    val path: Path,
)

private fun baseEnergy(state: AgentState): Float = when (state) {
    AgentState.OFFLINE -> 0.05f
    AgentState.IDLE -> 0.22f
    AgentState.CONNECTING -> 0.45f
    AgentState.LISTENING -> 0.50f
    AgentState.THINKING -> 0.70f
    AgentState.SPEAKING -> 0.60f
}

/**
 * The animated orb. [level] is the live audio level (0..1) of the microphone while listening
 * or of the agent's voice while speaking. [sizeFraction] is the orb diameter relative to the
 * smaller side of the canvas.
 */
@Composable
fun ArohiOrb(
    design: OrbDesign,
    palette: ArohiPalette,
    state: AgentState,
    level: Float,
    modifier: Modifier = Modifier,
    speed: Float = 1f,
    glow: Float = 1f,
    sizeFraction: Float = 0.52f,
    showHud: Boolean = true,
) {
    val time = remember { mutableFloatStateOf(0f) }
    val scratchPath = remember { Path() }
    val currentSpeed by rememberUpdatedState(speed)
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                if (last != 0L) {
                    // Clamp long gaps (app was in the background) so the orb does not jump.
                    val dt = ((now - last) / 1_000_000_000f).coerceAtMost(0.1f)
                    time.floatValue += dt * currentSpeed
                }
                last = now
            }
        }
    }

    val energy by animateFloatAsState(
        targetValue = baseEnergy(state),
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 40f),
        label = "energy",
    )
    val smoothLevel by animateFloatAsState(
        targetValue = level.coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 300f),
        label = "level",
    )

    Canvas(modifier) {
        if (size.minDimension <= 0f) return@Canvas
        val frame = OrbFrame(
            time = time.floatValue,
            energy = (energy + smoothLevel * 0.4f).coerceIn(0f, 1f),
            level = smoothLevel,
            state = state,
            center = Offset(size.width / 2f, size.height / 2f),
            radius = min(size.width, size.height) * sizeFraction / 2f,
            glow = glow,
            primary = palette.primary,
            secondary = palette.secondary,
            deep = palette.deep,
            dp = density,
            path = scratchPath,
        )
        drawHalo(frame)
        when (design) {
            OrbDesign.PLASMA_CORE -> drawPlasmaCore(frame)
            OrbDesign.ENERGY_RINGS -> drawEnergyRings(frame)
            OrbDesign.NEBULA_SWIRL -> drawNebulaSwirl(frame)
            OrbDesign.HOLO_GRID -> drawHoloGrid(frame)
            OrbDesign.LIQUID_METAL -> drawLiquidMetal(frame)
        }
        if (showHud) drawHud(frame)
    }
}

/** A point on a circle of [radius] pixels around the orb centre. */
internal fun OrbFrame.polar(radius: Float, angleRad: Float): Offset = Offset(
    center.x + radius * cos(angleRad),
    center.y + radius * sin(angleRad),
)
