/**
 * Canvas overlay drawing cloth wireframe, painted collision vertices, and brush cursor.
 */
package io.github.psd2live.ui.views.simulation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.ui.simulation.CollisionBrushMode
import io.github.psd2live.ui.simulation.CollisionDirectionLock
import io.github.psd2live.ui.simulation.SimulationCollisionPaintTool
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.theme.ToolColors
import kotlin.math.abs

private val SolidVertexColor = Color(0xFFF09D38)
private val DirLeftColor = Color(0xFF38D9E8)
private val DirRightColor = Color(0xFFF472B6)
private val DirVerticalColor = Color(0xFF4CC38A)
private val WireSubtleColor = Color(0x4488B8D8)
private val HaloDarkColor = Color(0xAA000000)
private val EraseCursorColor = Color(0xFFE06C6C)
private val BrushDash = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)

/**
 * Canvas overlay for [SimulationCollisionPaintTool]:
 * - Draws target cloth mesh wireframe
 * - Colors painted Solid vertices in amber (opacity/radius reflects firmness weight)
 * - Draws colored directional arrows on Directed keep-out edge vertices (cyan left, pink right, emerald up/down)
 * - Leaves unpainted (free overlap / opening) vertices transparent so openings are immediately legible
 * - Draws live brush cursor ring with active mode color & direction indicator
 */
internal fun DrawScope.drawSimulationCollisionPaint(
	tool: SimulationCollisionPaintTool,
	viewport: CanvasViewport,
	colors: ToolColors,
) {
	tool.observeLiveOverlay()
	val scene = tool.scene() ?: return

	for (target in scene.targets) {
		val mesh = target.mesh
		val positions = target.positions
		val vCount = positions.size / 2
		val indices = mesh.indices

		// 1. Subtle cloth mesh wireframe
		var t = 0
		while (t + 2 < indices.size) {
			val a = indices[t]; val b = indices[t + 1]; val c = indices[t + 2]
			t += 3
			if (maxOf(a, b, c) >= vCount || minOf(a, b, c) < 0) continue
			val pA = SimulationObstacleGeometry.worldToScreen(positions[a * 2], positions[a * 2 + 1], viewport)
			val pB = SimulationObstacleGeometry.worldToScreen(positions[b * 2], positions[b * 2 + 1], viewport)
			val pC = SimulationObstacleGeometry.worldToScreen(positions[c * 2], positions[c * 2 + 1], viewport)
			drawLine(WireSubtleColor, pA, pB, strokeWidth = 0.8f)
			drawLine(WireSubtleColor, pB, pC, strokeWidth = 0.8f)
			drawLine(WireSubtleColor, pC, pA, strokeWidth = 0.8f)
		}

		// 2. Painted vertices (Solid heatmap dots & Directed keep-out arrows)
		val painted = tool.displayedVertices(scene, target.drawable.id.raw)
		for ((vIdx, entry) in painted) {
			if (vIdx !in 0 until vCount) continue
			val p = SimulationObstacleGeometry.worldToScreen(positions[vIdx * 2], positions[vIdx * 2 + 1], viewport)
			val w = entry.weight.coerceIn(0.05f, 1f)
			when (entry.kind) {
				CollisionVertexKind.NONE -> continue
				CollisionVertexKind.SOLID -> {
					val r = 3.2f + 2.8f * w
					drawCircle(HaloDarkColor, r + 1.2f, p)
					drawCircle(SolidVertexColor.copy(alpha = 0.35f + 0.65f * w), r, p)
				}
				CollisionVertexKind.DIRECTED -> {
					val tone = directionColor(entry.dirX, entry.dirY).copy(alpha = 0.4f + 0.6f * w)
					val r = 2.8f + 1.8f * w
					drawCircle(HaloDarkColor, r + 1.1f, p)
					drawCircle(tone, r, p)
					// Arrow pointing in the painted keep-out direction (world Y-up -> screen Y-down)
					val sx = entry.dirX
					val sy = -entry.dirY
					val len = 11f + 7f * w
					val tip = Offset(p.x + sx * len, p.y + sy * len)
					val head = 4.6f
					val px = -sy; val py = sx
					val w1 = Offset(tip.x - sx * head + px * head * 0.55f, tip.y - sy * head + py * head * 0.55f)
					val w2 = Offset(tip.x - sx * head - px * head * 0.55f, tip.y - sy * head - py * head * 0.55f)
					drawLine(HaloDarkColor, p, tip, strokeWidth = 3.0f, cap = StrokeCap.Round)
					drawLine(tone, p, tip, strokeWidth = 1.6f, cap = StrokeCap.Round)
					drawLine(tone, tip, w1, strokeWidth = 1.5f, cap = StrokeCap.Round)
					drawLine(tone, tip, w2, strokeWidth = 1.5f, cap = StrokeCap.Round)
				}
			}
		}
	}

	// 3. Live brush cursor ring
	tool.hoverScreen?.let { cursor ->
		val r = tool.brushRadius.coerceAtLeast(4f)
		val tone = when (tool.brushMode) {
			CollisionBrushMode.ERASE -> EraseCursorColor
			CollisionBrushMode.SOLID -> SolidVertexColor
			CollisionBrushMode.DIRECTED -> when (tool.directionLock) {
				CollisionDirectionLock.LEFT -> DirLeftColor
				CollisionDirectionLock.RIGHT -> DirRightColor
				CollisionDirectionLock.UP, CollisionDirectionLock.DOWN -> DirVerticalColor
				CollisionDirectionLock.STROKE -> colors.accent
			}
		}
		drawCircle(HaloDarkColor, r, cursor, style = Stroke(2.6f, pathEffect = if (tool.brushMode == CollisionBrushMode.ERASE) BrushDash else null))
		drawCircle(tone, r, cursor, style = Stroke(1.4f, pathEffect = if (tool.brushMode == CollisionBrushMode.ERASE) BrushDash else null))
	}
}

private fun directionColor(dx: Float, dy: Float): Color = when {
	abs(dx) >= abs(dy) && dx < 0f -> DirLeftColor
	abs(dx) >= abs(dy) -> DirRightColor
	else -> DirVerticalColor
}
