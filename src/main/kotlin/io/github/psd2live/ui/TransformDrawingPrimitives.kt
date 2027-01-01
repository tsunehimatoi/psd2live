/** Shared Compose DrawScope primitives for transform box and Bezier cage overlays. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.psd2live.ui.theme.ToolColors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Dark halo color backing every transform overlay stroke and handle for contrast on busy art. */
internal val TRANSFORM_HALO = Color.Black.copy(alpha = 0.24f)

/** Draws a round-capped line over a matching dark halo scaled by [u]. */
internal fun DrawScope.drawTransformHaloLine(
    start: Offset,
    end: Offset,
    color: Color,
    u: Float,
    alpha: Float = 1f,
    haloWidth: Float = 2.2f,
    strokeWidth: Float = 1.1f,
) {
    drawLine(TRANSFORM_HALO.copy(alpha = TRANSFORM_HALO.alpha * alpha), start, end, haloWidth * u, StrokeCap.Round)
    drawLine(color.copy(alpha = color.alpha * alpha), start, end, strokeWidth * u, StrokeCap.Round)
}

/** Draws a rounded-rect or capsule scale handle at [at] with subtle drop halo and lit color swap. */
internal fun DrawScope.drawTransformHandleShape(
    at: Offset,
    extent: Size,
    radius: Float,
    lit: Boolean,
    alpha: Float,
    u: Float,
    colors: ToolColors,
) {
    val topLeft = at - Offset(extent.width / 2f, extent.height / 2f)
    val shadow = 1.0f * u
    drawRoundRect(
        Color.Black.copy(alpha = 0.26f * alpha),
        topLeft - Offset(shadow, shadow - 0.5f * u),
        Size(extent.width + shadow * 2f, extent.height + shadow * 2f),
        CornerRadius(radius + shadow),
    )
    drawRoundRect((if (lit) colors.accent else Color.White).copy(alpha = alpha), topLeft, extent, CornerRadius(radius))
    drawRoundRect(
        (if (lit) Color.White else colors.accent).copy(alpha = alpha),
        topLeft,
        extent,
        CornerRadius(radius),
        style = Stroke(1.2f * u),
    )
}

/** Draws a circular Bezier cage control anchor at [at]; corners render slightly larger. */
internal fun DrawScope.drawTransformAnchorDot(
    at: Offset,
    corner: Boolean,
    lit: Boolean,
    alpha: Float,
    u: Float,
    colors: ToolColors,
) {
    val baseR = if (corner) 4.4f else 3.9f
    val r = (if (lit) baseR + 1.0f else baseR) * u
    drawCircle(Color.Black.copy(alpha = 0.28f * alpha), r + 1.0f * u, at + Offset(0f, 0.5f * u))
    drawCircle((if (lit) colors.accent else Color.White).copy(alpha = alpha), r, at)
    drawCircle((if (lit) Color.White else colors.accent).copy(alpha = alpha), r, at, style = Stroke(1.25f * u))
}

/** Draws a diamond Bezier tangent handle at [at] with dark halo stroke and lit color swap. */
internal fun DrawScope.drawTransformDiamondHandle(
    at: Offset,
    lit: Boolean,
    alpha: Float,
    u: Float,
    colors: ToolColors,
) {
    val r = (if (lit) 4.8f else 3.9f) * u
    val diamond = Path().apply {
        moveTo(at.x, at.y - r)
        lineTo(at.x + r, at.y)
        lineTo(at.x, at.y + r)
        lineTo(at.x - r, at.y)
        close()
    }
    drawPath(diamond, Color.Black.copy(alpha = 0.26f * alpha), style = Stroke(2.2f * u, join = StrokeJoin.Round))
    drawPath(diamond, (if (lit) colors.accent else Color.White).copy(alpha = alpha))
    drawPath(diamond, (if (lit) Color.White else colors.accent).copy(alpha = alpha), style = Stroke(1.15f * u, join = StrokeJoin.Round))
}

/** Draws the circular rotate grip button holding a turning arrow glyph at [at]. */
internal fun DrawScope.drawTransformRotateGrip(
    at: Offset,
    lit: Boolean,
    alpha: Float,
    u: Float,
    colors: ToolColors,
) {
    val r = (if (lit) 6.5f else 5.5f) * u
    drawCircle(Color.Black.copy(alpha = 0.26f * alpha), r + 1.0f * u, at + Offset(0f, 0.5f * u))
    drawCircle((if (lit) colors.accent else Color.White).copy(alpha = alpha), r, at)
    drawCircle((if (lit) Color.White else colors.accent).copy(alpha = alpha), r, at, style = Stroke(1.15f * u))
    val glyph = (if (lit) Color.White else colors.accent).copy(alpha = alpha)
    val g = r * 0.48f
    drawArc(glyph, -60f, 270f, false, at - Offset(g, g), Size(g * 2f, g * 2f), style = Stroke(1.1f * u, cap = StrokeCap.Round))
    val end = (210f * PI / 180f).toFloat()
    val out = Offset(cos(end), sin(end))
    val along = Offset(-sin(end), cos(end))
    val tip = at + out * g
    drawPath(Path().apply {
        (tip + along * (2.2f * u)).let { moveTo(it.x, it.y) }
        (tip - along * (0.5f * u) + out * (1.8f * u)).let { lineTo(it.x, it.y) }
        (tip - along * (0.5f * u) - out * (1.8f * u)).let { lineTo(it.x, it.y) }
        close()
    }, glyph)
}

/** Draws the upright pivot crosshair ring with alignment ticks and center dot at [at]. */
internal fun DrawScope.drawTransformAnchor(
    at: Offset,
    hovered: Boolean,
    u: Float,
    colors: ToolColors,
) {
    val ring = (if (hovered) 5.2f else 4.2f) * u
    val arm = ring + 2.4f * u
    fun layer(color: Color, width: Float) {
        drawCircle(color, ring, at, style = Stroke(width))
        drawLine(color, at - Offset(arm, 0f), at - Offset(ring, 0f), width, StrokeCap.Round)
        drawLine(color, at + Offset(ring, 0f), at + Offset(arm, 0f), width, StrokeCap.Round)
        drawLine(color, at - Offset(0f, arm), at - Offset(0f, ring), width, StrokeCap.Round)
        drawLine(color, at + Offset(0f, ring), at + Offset(0f, arm), width, StrokeCap.Round)
    }
    drawCircle(colors.windowBackground.copy(alpha = 0.25f), ring, at)
    layer(Color.Black.copy(alpha = 0.36f), 2.6f * u)
    layer(Color.White.copy(alpha = 0.9f), 1.8f * u)
    layer(colors.accent, 1.15f * u)
    val dot = (if (hovered) 2.2f else 1.5f) * u
    drawCircle(Color.White, dot + 0.8f * u, at)
    drawCircle(colors.accent, dot, at)
}

/** Draws the double-headed turn arc outside [corner] facing away from [centre]. */
internal fun DrawScope.drawTransformTurnHint(
    corner: Offset,
    centre: Offset,
    u: Float,
    colors: ToolColors,
) {
    val radius = 19f * u
    val outward = atan2(corner.y - centre.y, corner.x - centre.x) * 180f / PI.toFloat()
    val sweep = 100f
    val start = outward - sweep / 2f
    val topLeft = corner - Offset(radius, radius)
    val size = Size(radius * 2f, radius * 2f)
    fun head(deg: Float, clockwise: Boolean): Path {
        val r = deg * PI.toFloat() / 180f
        val radial = Offset(cos(r), sin(r))
        val tangent = Offset(-sin(r), cos(r)) * (if (clockwise) 1f else -1f)
        val at = corner + radial * radius
        return Path().apply {
            (at + tangent * (6.5f * u)).let { moveTo(it.x, it.y) }
            (at - tangent * (1.5f * u) + radial * (5f * u)).let { lineTo(it.x, it.y) }
            (at - tangent * (1.5f * u) - radial * (5f * u)).let { lineTo(it.x, it.y) }
            close()
        }
    }
    val heads = listOf(head(start, clockwise = false), head(start + sweep, clockwise = true))
    fun layer(color: Color, width: Float) {
        drawArc(color, start, sweep, false, topLeft, size, style = Stroke(width, cap = StrokeCap.Round))
        heads.forEach { drawPath(it, color); drawPath(it, color, style = Stroke(width - 1.8f * u, join = StrokeJoin.Round)) }
    }
    layer(TRANSFORM_HALO, 5.8f * u)
    layer(Color.White, 3.8f * u)
    layer(colors.accent, 1.9f * u)
}

/** Draws the warning-colored axis-lock guide line passing through screen-space [pivot]. */
internal fun DrawScope.drawTransformAxisGuide(
    pivot: Offset,
    axis: String?,
    colors: ToolColors,
) {
    if (axis != null) {
        val span = size.width + size.height
        val from = if (axis == "x") Offset(pivot.x - span, pivot.y) else Offset(pivot.x, pivot.y - span)
        val to = if (axis == "x") Offset(pivot.x + span, pivot.y) else Offset(pivot.x, pivot.y + span)
        drawLine(colors.warning.copy(alpha = 0.7f), from, to, 1.2f)
    }
}

/** Strokes a polyline through [pts] using [color] and [stroke]. */
internal fun DrawScope.drawTransformPolyline(pts: List<Offset>, color: Color, stroke: Stroke) {
    if (pts.size < 2) return
    val path = Path().apply {
        moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
    }
    drawPath(path, color, style = stroke)
}
