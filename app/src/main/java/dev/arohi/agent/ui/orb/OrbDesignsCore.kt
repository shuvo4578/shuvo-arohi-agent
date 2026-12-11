package dev.arohi.agent.ui.orb

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Stable pseudo-random value in 0..1 for particle [index], so particles keep their identity. */
internal fun rand(index: Int, salt: Float): Float {
    val v = sin(index * 12.9898f + salt * 78.233f) * 43758.547f
    return v - floor(v)
}

/** White-hot centre shared by several designs. */
internal fun DrawScope.drawHotCore(f: OrbFrame, scale: Float) {
    val radius = f.radius * scale * (1f + 0.10f * sin(f.time * 2.4f) + 0.35f * f.level)
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.White.a(0.95f),
            0.25f to f.primary.a(0.85f),
            0.6f to f.secondary.a(0.35f),
            1f to Color.Transparent,
            center = f.center,
            radius = radius,
        ),
        radius = radius,
        center = f.center,
        blendMode = BlendMode.Plus,
    )
}

/** Thin bright edge that makes the body read as a sphere. */
internal fun DrawScope.drawRimLight(f: OrbFrame, radius: Float) {
    rotate(degrees = f.time * 20f, pivot = f.center) {
        drawCircle(
            brush = Brush.sweepGradient(
                0f to Color.Transparent,
                0.2f to f.primary.a(0.9f),
                0.45f to Color.Transparent,
                0.7f to f.secondary.a(0.6f),
                1f to Color.Transparent,
                center = f.center,
            ),
            radius = radius,
            center = f.center,
            style = Stroke(width = f.dp * 1.5f),
        )
    }
}

/** Layered flowing plasma around a white-hot core, with orbiting sparks. */
internal fun DrawScope.drawPlasmaCore(f: OrbFrame) {
    // Dark glass body.
    drawCircle(
        brush = Brush.radialGradient(
            0f to f.deep.a(0.9f),
            0.75f to f.deep.a(0.55f),
            1f to f.deep.a(0.05f),
            center = f.center,
            radius = f.radius,
        ),
        radius = f.radius,
        center = f.center,
    )

    // Plasma layers, each a wobbling blob lit from its own centre.
    val layers = 4
    for (i in 0 until layers) {
        val t = i / (layers - 1f)
        val base = f.radius * (0.92f - 0.16f * i)
        val color = if (i % 2 == 0) f.primary else f.secondary
        f.buildBlob(
            baseRadius = base,
            amplitude = 0.05f + 0.10f * f.energy + 0.10f * f.level,
            timeScale = (0.6f + 0.35f * i) * if (i % 2 == 0) 1f else -1f,
            seed = i * 2.3f,
        )
        drawPath(
            path = f.path,
            brush = Brush.radialGradient(
                0f to color.a(0.05f + 0.25f * t),
                0.7f to color.a(0.22f + 0.12f * f.energy),
                1f to color.a(0.02f),
                center = f.center,
                radius = base * 1.15f,
            ),
            blendMode = BlendMode.Plus,
        )
        drawPath(
            path = f.path,
            color = color.a(0.25f + 0.35f * f.energy),
            style = Stroke(width = f.dp),
            blendMode = BlendMode.Plus,
        )
    }

    drawHotCore(f, scale = 0.42f)

    // Sparks drifting outward and fading.
    val sparks = 44
    for (i in 0 until sparks) {
        val life = (f.time * (0.12f + 0.25f * rand(i, 1f)) + rand(i, 2f)) % 1f
        val angle = rand(i, 3f) * TAU + f.time * (0.2f + 0.5f * rand(i, 4f))
        val distance = f.radius * (0.35f + 0.85f * life)
        val fade = sin(life * 3.1415927f)
        drawCircle(
            color = (if (i % 3 == 0) Color.White else f.primary).a(fade * (0.35f + 0.6f * f.energy)),
            radius = f.dp * (0.8f + 1.6f * rand(i, 5f)),
            center = f.polar(distance, angle),
            blendMode = BlendMode.Plus,
        )
    }

    drawRimLight(f, f.radius)
}

/** Gyroscope of tilted rings spinning around a small core, with nodes racing along them. */
internal fun DrawScope.drawEnergyRings(f: OrbFrame) {
    drawHotCore(f, scale = 0.34f)

    val rings = 5
    for (i in 0 until rings) {
        val radius = f.radius * (0.50f + 0.13f * i)
        val direction = if (i % 2 == 0) 1f else -1f
        // Each ring tips back and forth, which reads as rotation in depth.
        val tilt = cos(f.time * (0.35f + 0.12f * i) * direction + i * 1.1f)
        val height = radius * (0.18f + 0.82f * abs(tilt))
        val rotation = f.time * (9f + 5f * i) * direction + i * 36f
        val color = if (i % 2 == 0) f.primary else f.secondary
        val stroke = f.dp * (1.2f + 1.8f * f.energy + 2.5f * f.level)

        rotate(degrees = rotation, pivot = f.center) {
            val topLeft = Offset(f.center.x - radius, f.center.y - height)
            val size = Size(radius * 2f, height * 2f)
            // Wide faint pass for glow, then a thin bright pass.
            drawOval(
                color = color.a(0.10f * f.glow),
                topLeft = topLeft,
                size = size,
                style = Stroke(width = stroke * 5f),
                blendMode = BlendMode.Plus,
            )
            drawOval(
                brush = Brush.sweepGradient(
                    0f to color.a(0.15f),
                    0.25f to color.a(0.95f),
                    0.5f to color.a(0.15f),
                    0.75f to Color.White.a(0.8f),
                    1f to color.a(0.15f),
                    center = f.center,
                ),
                topLeft = topLeft,
                size = size,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
                blendMode = BlendMode.Plus,
            )
            // Node travelling along the ring.
            val nodeAngle = f.time * (1.2f + 0.3f * i) * direction
            val node = Offset(f.center.x + radius * cos(nodeAngle), f.center.y + height * sin(nodeAngle))
            drawCircle(color = color.a(0.35f), radius = f.dp * 6f, center = node, blendMode = BlendMode.Plus)
            drawCircle(color = Color.White, radius = f.dp * 2f, center = node)
        }
    }
}

/** Spiral galaxy: glowing arms of dust winding into a bright centre, with twinkling stars. */
internal fun DrawScope.drawNebulaSwirl(f: OrbFrame) {
    drawCircle(
        brush = Brush.radialGradient(
            0f to f.deep.a(0.75f),
            0.6f to f.deep.a(0.35f),
            1f to Color.Transparent,
            center = f.center,
            radius = f.radius * 1.1f,
        ),
        radius = f.radius * 1.1f,
        center = f.center,
    )

    val arms = 3
    val perArm = 56
    val spin = f.time * (0.18f + 0.5f * f.energy)
    for (arm in 0 until arms) {
        val color = when (arm) {
            0 -> f.primary
            1 -> f.secondary
            else -> Color.White
        }
        for (i in 0 until perArm) {
            val t = i / (perArm - 1f)
            val index = arm * perArm + i
            val angle = arm * TAU / arms + t * 5.2f + spin + 0.25f * (rand(index, 1f) - 0.5f)
            val distance = f.radius * (0.10f + 0.98f * t) *
                (1f + 0.06f * sin(f.time * 1.5f + t * 9f) + 0.10f * f.level)
            val dust = f.radius * (0.05f + 0.11f * (1f - t)) * (0.6f + 0.8f * rand(index, 2f))
            drawCircle(
                color = color.a((0.05f + 0.13f * (1f - t)) * (0.6f + 0.8f * f.energy)),
                radius = dust,
                center = f.polar(distance, angle),
                blendMode = BlendMode.Plus,
            )
        }
    }

    val stars = 60
    for (i in 0 until stars) {
        val angle = rand(i, 6f) * TAU + f.time * 0.03f
        val distance = f.radius * (0.15f + 1.15f * rand(i, 7f))
        val twinkle = 0.5f + 0.5f * sin(f.time * (1.5f + 3f * rand(i, 8f)) + i)
        drawCircle(
            color = Color.White.a(0.15f + 0.75f * twinkle),
            radius = f.dp * (0.5f + 1.1f * rand(i, 9f)),
            center = f.polar(distance, angle),
        )
    }

    drawHotCore(f, scale = 0.30f)
}
