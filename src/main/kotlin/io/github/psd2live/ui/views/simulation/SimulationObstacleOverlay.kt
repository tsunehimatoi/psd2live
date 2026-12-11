package io.github.psd2live.ui.views.simulation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry.CapsuleContour
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry.PlacedScreenCapsule
import io.github.psd2live.ui.simulation.SimulationObstacleTool
import io.github.psd2live.ui.simulation.SimulationObstacleTool.Part
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId

private val ObstacleBaseColor = Color(0xFFF09D38)
private val ObstacleHaloColor = Color(0xAA000000)
private val ObstacleCandidateColor = Color(0xFF4CC38A)

/**
 * Canvas overlay for [SimulationObstacleTool]: draws the active simulation's capsule colliders riding their
 * bound deformed meshes, interactive endpoint/radius handles, and the candidate attachment vertex on hover.
 */
internal fun DrawScope.drawSimulationObstacles(
	tool: SimulationObstacleTool,
	viewport: CanvasViewport,
	colors: ToolColors,
) {
	val scene = tool.scene() ?: return
	val lit = tool.active ?: tool.hover
	val selected = tool.selectedIndex
	val dash = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)

	// Highlight the bound mesh silhouette of the active/hovered/selected obstacle or hover candidate.
	val highlightMeshId = lit?.let { tool.displayedColliders(scene).getOrNull(it.index)?.mesh }
		?: selected?.let { tool.displayedColliders(scene).getOrNull(it)?.mesh }
		?: tool.hoverCandidate?.first
	if (highlightMeshId != null) {
		drawBoundMeshHint(scene.puppet, scene.geometry, highlightMeshId, viewport, ObstacleCandidateColor.copy(alpha = 0.45f))
	}

	// Candidate attachment dot when hovering over a non-target mesh to add a new obstacle.
	tool.hoverCandidate?.let { (meshId, vertex) ->
		val positions = scene.geometry.worldPositions[DrawableId(meshId)]
		if (positions != null && vertex * 2 + 1 < positions.size) {
			val p = SimulationObstacleGeometry.worldToScreen(positions[vertex * 2], positions[vertex * 2 + 1], viewport)
			val r = SimulationObstacleGeometry.screenRadius(tool.defaultRadius, viewport)
			drawCircle(ObstacleCandidateColor.copy(alpha = 0.08f), r, p)
			drawCircle(ObstacleCandidateColor.copy(alpha = 0.55f), r, p, style = Stroke(1.2f, pathEffect = dash))
			drawObstacleHandle(p, ObstacleCandidateColor, colors.accent, selected = false, hovered = true, square = false)
		}
	}

	val placed = tool.placedColliders(scene, viewport)
	for (capsule in placed) {
		val isSelected = capsule.index == selected
		val isHot = lit?.index == capsule.index
		val tone = when {
			isSelected -> colors.accent
			isHot -> ObstacleBaseColor
			else -> ObstacleBaseColor.copy(alpha = 0.85f)
		}
		drawPlacedCapsule(
			capsule = capsule,
			tone = tone,
			fillAlpha = when {
				isSelected -> 0.20f
				isHot -> 0.16f
				else -> 0.10f
			},
			strokeWidth = if (isSelected || isHot) 2.0f else 1.5f,
			dashed = tool.creating && isSelected,
		)

		// Spine line A -- B.
		if (!capsule.isCircle) {
			drawLine(ObstacleHaloColor, capsule.screenA, capsule.screenB, strokeWidth = 3.2f, cap = StrokeCap.Round)
			drawLine(tone.copy(alpha = 0.9f), capsule.screenA, capsule.screenB, strokeWidth = 1.4f, cap = StrokeCap.Round, pathEffect = dash)
		}

		// Endpoint handles A & B.
		drawObstacleHandle(
			center = capsule.screenA,
			tone = tone,
			accent = colors.accent,
			selected = lit == Part.EndpointA(capsule.index) && tool.dragging,
			hovered = lit == Part.EndpointA(capsule.index) || (isSelected && capsule.isCircle),
			square = false,
		)
		if (!capsule.isCircle) {
			drawObstacleHandle(
				center = capsule.screenB,
				tone = tone,
				accent = colors.accent,
				selected = lit == Part.EndpointB(capsule.index) && tool.dragging,
				hovered = lit == Part.EndpointB(capsule.index),
				square = false,
			)
		}

		// Radius handles for selected or hovered obstacle.
		if (isSelected || isHot) {
			val rA = SimulationObstacleGeometry.radiusHandle(capsule, endB = false)
			drawLine(ObstacleHaloColor, capsule.screenA, rA, strokeWidth = 2.6f)
			drawLine(tone.copy(alpha = 0.85f), capsule.screenA, rA, strokeWidth = 1.2f, pathEffect = dash)
			drawObstacleHandle(
				center = rA,
				tone = tone,
				accent = colors.accent,
				selected = lit == Part.RadiusA(capsule.index) && tool.dragging,
				hovered = lit == Part.RadiusA(capsule.index),
				square = true,
			)
			if (!capsule.isCircle) {
				val rB = SimulationObstacleGeometry.radiusHandle(capsule, endB = true)
				drawLine(ObstacleHaloColor, capsule.screenB, rB, strokeWidth = 2.6f)
				drawLine(tone.copy(alpha = 0.85f), capsule.screenB, rB, strokeWidth = 1.2f, pathEffect = dash)
				drawObstacleHandle(
					center = rB,
					tone = tone,
					accent = colors.accent,
					selected = lit == Part.RadiusB(capsule.index) && tool.dragging,
					hovered = lit == Part.RadiusB(capsule.index),
					square = true,
				)
			}
		}
	}
}

/**
 * Lightweight Preview-mode overlay: while a live simulation with capsule obstacles is playing, draws
 * subtle capsule outlines riding their deformed bound meshes so collisions can be verified directly on canvas.
 */
@Composable
internal fun SimulationPreviewObstaclesOverlay(
	previewModel: RigPreviewModel,
	rigEdits: io.github.psd2live.document.RigEditOverlay,
	simulationId: String?,
	frameFlow: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.core.PreviewFrame?>,
	poseFor: (io.github.psd2live.core.PreviewFrame?) -> Map<ParameterId, Float>,
	viewportFor: () -> CanvasViewport,
) {
	val sim: RigSimEdit = remember(rigEdits, simulationId) {
		val id = simulationId ?: return@remember null
		SimulationCatalog.entries(rigEdits).firstOrNull { it.id == id && it.colliders.isNotEmpty() }
	} ?: return
	val frame by frameFlow.collectAsState()
	val pose = poseFor(frame)
	val geometry = remember(previewModel, pose) { RigCanvasSupport.evaluate(previewModel, pose) }
	Canvas(Modifier.fillMaxSize()) {
		val viewport = viewportFor()
		sim.colliders.forEachIndexed { index, collider ->
			val placed = SimulationObstacleGeometry.place(index, collider, geometry, viewport) ?: return@forEachIndexed
			drawPlacedCapsule(
				capsule = placed,
				tone = ObstacleBaseColor.copy(alpha = 0.78f),
				fillAlpha = 0.08f,
				strokeWidth = 1.4f,
				dashed = true,
			)
		}
	}
}

private fun DrawScope.drawPlacedCapsule(
	capsule: PlacedScreenCapsule,
	tone: Color,
	fillAlpha: Float,
	strokeWidth: Float,
	dashed: Boolean,
) {
	val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f) else null
	when (val contour = SimulationObstacleGeometry.contour(capsule.screenA, capsule.screenRadiusA, capsule.screenB, capsule.screenRadiusB)) {
		is CapsuleContour.Circle -> {
			drawCircle(tone.copy(alpha = fillAlpha), contour.radius, contour.center)
			drawCircle(ObstacleHaloColor, contour.radius, contour.center, style = Stroke(strokeWidth + 2f, pathEffect = effect))
			drawCircle(tone, contour.radius, contour.center, style = Stroke(strokeWidth, pathEffect = effect))
		}
		is CapsuleContour.Tapered -> {
			val path = Path().apply {
				moveTo(contour.aLeft.x, contour.aLeft.y)
				lineTo(contour.bLeft.x, contour.bLeft.y)
				arcTo(
					rect = Rect(
						contour.centerB.x - contour.radiusB,
						contour.centerB.y - contour.radiusB,
						contour.centerB.x + contour.radiusB,
						contour.centerB.y + contour.radiusB,
					),
					startAngleDegrees = contour.arcBStartDeg,
					sweepAngleDegrees = contour.arcBSweepDeg,
					forceMoveTo = false,
				)
				lineTo(contour.aRight.x, contour.aRight.y)
				arcTo(
					rect = Rect(
						contour.centerA.x - contour.radiusA,
						contour.centerA.y - contour.radiusA,
						contour.centerA.x + contour.radiusA,
						contour.centerA.y + contour.radiusA,
					),
					startAngleDegrees = contour.arcAStartDeg,
					sweepAngleDegrees = contour.arcASweepDeg,
					forceMoveTo = false,
				)
				close()
			}
			drawPath(path, tone.copy(alpha = fillAlpha))
			drawPath(path, ObstacleHaloColor, style = Stroke(strokeWidth + 2f, cap = StrokeCap.Round, pathEffect = effect))
			drawPath(path, tone, style = Stroke(strokeWidth, cap = StrokeCap.Round, pathEffect = effect))
		}
	}
}

private fun DrawScope.drawBoundMeshHint(
	puppet: io.github.psd2live.rig.model.PuppetModel,
	geometry: RigDeformedGeometry,
	meshId: String,
	viewport: CanvasViewport,
	tone: Color,
) {
	val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId } ?: return
	val mesh = drawable.mesh ?: return
	val positions = geometry.worldPositions[drawable.id] ?: return
	val count = positions.size / 2
	if (count <= 0) return
	val screen = Array(count) { i ->
		SimulationObstacleGeometry.worldToScreen(positions[i * 2], positions[i * 2 + 1], viewport)
	}
	val edgeCounts = HashMap<Long, Int>()
	var t = 0
	while (t + 2 < mesh.indices.size) {
		val tri = intArrayOf(mesh.indices[t], mesh.indices[t + 1], mesh.indices[t + 2])
		for (e in 0..2) {
			val a = tri[e]; val b = tri[(e + 1) % 3]
			val key = (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()
			edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
		}
		t += 3
	}
	for ((key, c) in edgeCounts) {
		if (c != 1) continue
		val a = (key ushr 32).toInt()
		val b = (key and 0xFFFFFFFFL).toInt()
		if (a in screen.indices && b in screen.indices) {
			drawLine(tone, screen[a], screen[b], strokeWidth = 1.2f)
		}
	}
}

private fun DrawScope.drawObstacleHandle(
	center: Offset,
	tone: Color,
	accent: Color,
	selected: Boolean,
	hovered: Boolean,
	square: Boolean,
) {
	val r = when {
		selected -> 5.5f
		hovered -> 5.0f
		else -> 4.2f
	}
	val fill = if (selected) accent else Color(0xFF1F2329)
	val ring = if (selected || hovered) accent else tone
	if (square) {
		val tl = Offset(center.x - r, center.y - r)
		val sz = Size(r * 2f, r * 2f)
		drawRect(ObstacleHaloColor, Offset(tl.x - 1f, tl.y - 1f), Size(sz.width + 2f, sz.height + 2f))
		drawRect(fill, tl, sz)
		drawRect(ring, tl, sz, style = Stroke(1.6f))
	} else {
		drawCircle(ObstacleHaloColor, r + 1.2f, center)
		drawCircle(fill, r, center)
		drawCircle(ring, r, center, style = Stroke(1.6f))
	}
}
