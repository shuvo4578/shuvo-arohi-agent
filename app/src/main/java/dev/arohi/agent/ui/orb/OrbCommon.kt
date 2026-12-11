package dev.arohi.agent.ui.orb

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import dev.arohi.agent.chat.AgentState
import kotlin.math.sin

internal const val TAU = 6.2831855f
internal const val RAD_TO_DEG = 57.29578f

/** Copy of this colour with [alpha] clamped to the valid range. */
internal fun Color.a(alpha: Float): Color = copy(alpha = alpha.coerceIn(0f, 1f))

/**
 * Smooth organic wobble in roughly -1..1 that is periodic in [angle], so a closed outline built
 * from it has no seam.
 */
internal fun wobble(angle: Float, time: Float, seed: Float): Float =
    sin(3f * angle + time + seed) * 0.5f +
        sin(5f * angle - time * 1.3f + seed * 2f) * 0.3f +
        sin(7f * angle + time * 2.1f - seed) * 0.2f

/** Fills [OrbFrame.path] with a closed wobbling outline around the orb centre. */
internal fun OrbFrame.buildBlob(baseRadius: Float, amplitude: Float, timeScale: Float, seed: Float) {
    val steps = 72
    path.rewind()
    for (i in 0..steps) {
        val angle = i * TAU / steps
        val p = polar(baseRadius * (1f + amplitude * wobble(angle, time * timeScale, seed)), angle)
        if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
    }
    path.close()
}

/** Square bounds of a circle with [radius] around [center], for arcs and ovals. */
internal fun circleTopLeft(center: Offset, radius: Float) = Offset(center.x - radius, center.y - radius)

internal fun circleSize(radius: Float) = Size(radius * 2f, radius * 2f)

/** Soft atmospheric glow behind every design. */
internal fun DrawScope.drawHalo(f: OrbFrame) {
    val pulse = 1f + 0.04f * sin(f.time * 1.3f) + f.level * 0.12f
    val radius = f.radius * 2.5f * pulse
    val alpha = (0.16f + 0.34f * f.energy) * f.glow
    drawCircle(
        brush = Brush.radialGradient(
            0f to f.primary.a(alpha),
            0.32f to f.secondary.a(alpha * 0.45f),
            0.68f to f.deep.a(alpha * 0.28f),
            1f to Color.Transparent,
            center = f.center,
            radius = radius,
        ),
        radius = radius,
        center = f.center,
        blendMode = BlendMode.Plus,
    )
}

/** Instrument-style overlay: tick ring, counter-rotating arcs and a live audio ring. */
internal fun DrawScope.drawHud(f: OrbFrame) {
    val hair = f.dp
    val active = f.state != AgentState.OFFLINE

    // Tick ring.
    val tickRadius = f.radius * 1.62f
    val ticks = 72
    for (i in 0 until ticks) {
        val major = i % 6 == 0
        val angle = i * TAU / ticks + f.time * 0.05f
        val length = f.radius * if (major) 0.07f else 0.03f
        drawLine(
            color = f.primary.a(if (major) 0.55f else 0.22f),
            start = f.polar(tickRadius, angle),
            end = f.polar(tickRadius + length, angle),
            strokeWidth = hair,
        )
    }

    // Counter-rotating arc segments.
    val arcRadius = f.radius * 1.46f
    val arcStroke = Stroke(width = hair * 1.6f, cap = StrokeCap.Round)
    val spin = f.time * (14f + 40f * f.energy)
    for (i in 0 until 3) {
        drawArc(
            color = f.primary.a(0.75f),
            startAngle = spin + i * 120f,
            sweepAngle = 38f + 22f * f.energy,
            useCenter = false,
            topLeft = circleTopLeft(f.center, arcRadius),
            size = circleSize(arcRadius),
            style = arcStroke,
        )
    }
    val innerRadius = f.radius * 1.34f
    for (i in 0 until 2) {
        drawArc(
            color = f.secondary.a(0.6f),
            startAngle = -spin * 0.7f + i * 180f,
            sweepAngle = 70f,
            useCenter = false,
            topLeft = circleTopLeft(f.center, innerRadius),
            size = circleSize(innerRadius),
            style = Stroke(width = hair, cap = StrokeCap.Round),
        )
    }

    // Audio ring: radial bars that follow the live voice level.
    if (!active) return
    val barRadius = f.radius * 1.2f
    val bars = 96
    val reach = f.radius * (0.02f + 0.20f * f.level)
    for (i in 0 until bars) {
        val angle = i * TAU / bars
        val shape = 0.5f + 0.5f * wobble(angle, f.time * 3f, 1.7f)
        val length = hair * 1.5f + reach * shape
        drawLine(
            color = f.primary.a(0.25f + 0.6f * shape * f.level),
            start = f.polar(barRadius, angle),
            end = f.polar(barRadius + length, angle),
            strokeWidth = hair * 1.4f,
            cap = StrokeCap.Round,
        )
    }
}
