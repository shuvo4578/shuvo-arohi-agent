package dev.arohi.agent.ui.orb

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Wireframe hologram globe: spinning meridians, latitude bands, data nodes and a scan line. */
internal fun DrawScope.drawHoloGrid(f: OrbFrame) {
    val radius = f.radius * (1f + 0.04f * f.level)
    val hair = f.dp

    drawCircle(
        brush = Brush.radialGradient(
            0f to f.primary.a(0.10f + 0.10f * f.energy),
            0.8f to f.deep.a(0.30f),
            1f to Color.Transparent,
            center = f.center,
            radius = radius,
        ),
        radius = radius,
        center = f.center,
    )

    // The globe's axis leans slightly, like a planet.
    rotate(degrees = -18f, pivot = f.center) {
        // Meridians: circles seen edge-on to face-on as the globe turns.
        val meridians = 9
        val turn = f.time * (0.35f + 0.9f * f.energy)
        for (i in 0 until meridians) {
            val phase = i * 3.1415927f / meridians + turn
            val width = radius * abs(cos(phase))
            // Lines nearer the viewer are brighter.
            val facing = 0.25f + 0.75f * abs(sin(phase))
            drawOval(
                color = f.primary.a(0.20f + 0.55f * facing),
                topLeft = Offset(f.center.x - width, f.center.y - radius),
                size = Size(width * 2f, radius * 2f),
                style = Stroke(width = hair),
                blendMode = BlendMode.Plus,
            )
        }

        // Latitude bands.
        val bands = 7
        for (i in 1..bands) {
            val lat = -1f + 2f * i / (bands + 1f)
            val y = f.center.y + radius * lat
            val halfWidth = radius * sqrt(1f - lat * lat)
            drawOval(
                color = f.secondary.a(0.45f),
                topLeft = Offset(f.center.x - halfWidth, y - halfWidth * 0.10f),
                size = Size(halfWidth * 2f, halfWidth * 0.20f),
                style = Stroke(width = hair),
                blendMode = BlendMode.Plus,
            )
        }

        // Data nodes riding the surface.
        val nodes = 26
        for (i in 0 until nodes) {
            val lat = -0.9f + 1.8f * rand(i, 1f)
            val lon = rand(i, 2f) * TAU + turn * 2f
            val depth = cos(lon)
            if (depth < 0f) continue
            val ring = radius * sqrt(1f - lat * lat)
            val point = Offset(f.center.x + ring * sin(lon), f.center.y + radius * lat)
            val blink = 0.5f + 0.5f * sin(f.time * (2f + 4f * rand(i, 3f)) + i)
            drawCircle(
                color = Color.White.a(depth * (0.3f + 0.7f * blink)),
                radius = hair * (1.2f + 1.5f * depth),
                center = point,
            )
            drawCircle(
                color = f.primary.a(depth * 0.3f * blink),
                radius = hair * 5f,
                center = point,
                blendMode = BlendMode.Plus,
            )
        }
    }

    // Horizontal scan line sweeping the globe, clipped to its outline.
    f.path.rewind()
    f.path.addOval(Rect(center = f.center, radius = radius))
    clipPath(f.path) {
        val sweep = (f.time * (0.22f + 0.5f * f.energy)) % 1f
        val y = f.center.y - radius + sweep * radius * 2f
        val band = radius * 0.22f
        drawRect(
            brush = Brush.verticalGradient(
                0f to Color.Transparent,
                0.85f to f.primary.a(0.28f),
                1f to Color.White.a(0.75f),
                startY = y - band,
                endY = y,
            ),
            topLeft = Offset(f.center.x - radius, y - band),
            size = Size(radius * 2f, band),
            blendMode = BlendMode.Plus,
        )
    }

    drawCircle(
        color = f.primary.a(0.8f),
        radius = radius,
        center = f.center,
        style = Stroke(width = hair * 1.5f),
        blendMode = BlendMode.Plus,
    )
    drawHotCore(f, scale = 0.16f)
}

/** Molten chrome droplet: a rippling body with moving reflections and sharp highlights. */
internal fun DrawScope.drawLiquidMetal(f: OrbFrame) {
    val ripple = 0.025f + 0.05f * f.energy + 0.09f * f.level
    f.buildBlob(baseRadius = f.radius * 0.94f, amplitude = ripple, timeScale = 0.9f, seed = 0.4f)

    // Body: dark metal lit from the upper left.
    val light = Offset(f.center.x - f.radius * 0.35f, f.center.y - f.radius * 0.40f)
    drawPath(
        path = f.path,
        brush = Brush.radialGradient(
            0f to Color.White.a(0.95f),
            0.12f to f.primary.a(0.9f),
            0.45f to f.deep,
            0.8f to Color(0xFF05070D),
            1f to f.secondary.a(0.7f),
            center = light,
            radius = f.radius * 1.7f,
        ),
    )

    clipPath(f.path) {
        // Reflection bands sliding across the surface.
        rotate(degrees = f.time * 12f, pivot = f.center) {
            drawCircle(
                brush = Brush.sweepGradient(
                    0f to Color.Transparent,
                    0.10f to f.primary.a(0.55f),
                    0.22f to Color.Transparent,
                    0.48f to Color.White.a(0.35f),
                    0.60f to Color.Transparent,
                    0.80f to f.secondary.a(0.5f),
                    1f to Color.Transparent,
                    center = f.center,
                ),
                radius = f.radius * 1.2f,
                center = f.center,
                blendMode = BlendMode.Plus,
            )
        }

        // Ripples spreading from the centre while talking or listening.
        val rings = 4
        for (i in 0 until rings) {
            val life = (f.time * (0.25f + 0.5f * f.energy) + i / rings.toFloat()) % 1f
            drawCircle(
                color = Color.White.a((1f - life) * (0.10f + 0.45f * f.level)),
                radius = f.radius * life,
                center = f.center,
                style = Stroke(width = f.dp * (1f + 3f * (1f - life))),
                blendMode = BlendMode.Plus,
            )
        }

        // Soft shadow at the lower edge for volume.
        drawCircle(
            brush = Brush.radialGradient(
                0f to Color.Transparent,
                0.7f to Color.Transparent,
                1f to Color.Black.a(0.55f),
                center = light,
                radius = f.radius * 1.75f,
            ),
            radius = f.radius * 1.75f,
            center = light,
        )
    }

    // Sharp specular highlights that drift slightly.
    val drift = 0.05f * sin(f.time * 0.8f)
    val spot = Offset(
        f.center.x - f.radius * (0.38f + drift),
        f.center.y - f.radius * (0.42f - drift),
    )
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.White,
            0.4f to Color.White.a(0.5f),
            1f to Color.Transparent,
            center = spot,
            radius = f.radius * 0.20f,
        ),
        radius = f.radius * 0.20f,
        center = spot,
        blendMode = BlendMode.Plus,
    )
    drawCircle(
        color = Color.White.a(0.8f),
        radius = f.radius * 0.035f,
        center = Offset(f.center.x + f.radius * 0.42f, f.center.y + f.radius * 0.36f),
        blendMode = BlendMode.Plus,
    )

    f.buildBlob(baseRadius = f.radius * 0.94f, amplitude = ripple, timeScale = 0.9f, seed = 0.4f)
    drawPath(
        path = f.path,
        color = f.primary.a(0.7f),
        style = Stroke(width = f.dp * 1.2f),
        blendMode = BlendMode.Plus,
    )
}
