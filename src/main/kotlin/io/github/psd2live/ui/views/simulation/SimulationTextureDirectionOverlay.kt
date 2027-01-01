/**
 * Canvas overlay drawing cloth mesh wireframes, painted grain direction segments, and the texture-direction brush cursor.
 */
package io.github.psd2live.ui.views.simulation

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.simulation.SimulationTextureDirectionGeometry
import io.github.psd2live.ui.simulation.SimulationTextureDirectionTool
import io.github.psd2live.ui.theme.ToolColors

private val GrainLineColor = Color(0xFF4AD5C5)
private val GrainHaloColor = Color(0xAA000000)
private val GrainMeshWireColor = Color(0x5588D8E6)
private val GrainEraseBrushColor = Color(0xFFE06C6C)
private val GrainDormantWireColor = Color(0x99F0A840)
private val GrainBrushDashEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)

/**
 * Canvas overlay for [SimulationTextureDirectionTool]: renders target mesh wireframes, painted grain
 * direction lines per triangle (reconstructed at the current deformed pose), and the active brush cursor.
 */
internal fun DrawScope.drawSimulationTextureDirections(
	tool: SimulationTextureDirectionTool,
	viewport: CanvasViewport,
	colors: ToolColors,
) {
	// Observe live hover/stroke tick inside the draw scope only (never in composition) so CompositedCanvas
	// and software fallback redraw cleanly without triggering full-window Compose recomposition.
	tool.observeLiveOverlay()
	val scene = tool.scene() ?: return
	for (target in scene.targets) {
		val mesh = target.mesh
		val positions = target.positions
		val triCount = mesh.indices.size / 3
		val wireColor = if (target.topologyValid) GrainMeshWireColor else GrainDormantWireColor

		// Subtle triangle wireframe over target cloth mesh.
		for (t in 0 until triCount) {
			val a = mesh.indices[t * 3]; val b = mesh.indices[t * 3 + 1]; val c = mesh.indices[t * 3 + 2]
			if (maxOf(a, b, c) * 2 + 1 >= positions.size) continue
			val pA = SimulationObstacleGeometry.worldToScreen(positions[a * 2], positions[a * 2 + 1], viewport)
			val pB = SimulationObstacleGeometry.worldToScreen(positions[b * 2], positions[b * 2 + 1], viewport)
			val pC = SimulationObstacleGeometry.worldToScreen(positions[c * 2], positions[c * 2 + 1], viewport)
			drawLine(wireColor, pA, pB, strokeWidth = 0.8f)
			drawLine(wireColor, pB, pC, strokeWidth = 0.8f)
			drawLine(wireColor, pC, pA, strokeWidth = 0.8f)
		}

		// Painted grain axis segment inside each painted triangle.
		val painted = tool.displayedTriangles(scene, target.drawable.id.raw)
		for ((t, dir) in painted) {
			if (t * 3 + 2 >= mesh.indices.size) continue
			val a = mesh.indices[t * 3]; val b = mesh.indices[t * 3 + 1]; val c = mesh.indices[t * 3 + 2]
			val (p0, p1) = SimulationTextureDirectionGeometry.screenGrainSegment(positions, a, b, c, dir, viewport) ?: continue
			drawLine(GrainHaloColor, p0, p1, strokeWidth = 3.4f, cap = StrokeCap.Round)
			drawLine(GrainLineColor, p0, p1, strokeWidth = 1.7f, cap = StrokeCap.Round)
		}
	}

	// Brush ring cursor.
	tool.hoverScreen?.let { center ->
		val r = SimulationObstacleGeometry.screenRadius(tool.brushRadius, viewport)
		val tone = if (tool.activeErasing) GrainEraseBrushColor else colors.accent
		drawCircle(tone.copy(alpha = 0.08f), r, center)
		drawCircle(GrainHaloColor, r, center, style = Stroke(2.4f, pathEffect = GrainBrushDashEffect))
		drawCircle(tone, r, center, style = Stroke(1.3f, pathEffect = GrainBrushDashEffect))
	}
}
