package io.github.psd2live.ui.views.simulation

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.core.PreviewFrame
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry.CapsuleContour
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry.PlacedScreenCapsule
import io.github.psd2live.ui.simulation.SimulationObstacleTool
import io.github.psd2live.ui.simulation.SimulationObstacleTool.Part
import io.github.psd2live.ui.theme.ToolColors
import io.github.psd2live.ui.views.LiveCompositedHole

private val ObstacleBaseColor = Color(0xFFF09D38)
private val ObstacleEnvelopeColor = Color(0xFF38B6E8)
private val ObstacleFloorColor = Color(0xFF4CC38A)
private val ObstacleHaloColor = Color(0xAA000000)
private val ObstacleCandidateColor = Color(0xFF4CC38A)
private val ObstacleDashEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)
private val CapsuleDashEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f), 0f)

private val boundaryEdgeCache = java.util.WeakHashMap<IntArray, IntArray>()

/**
 * Extracts and caches the silhouette boundary edges `[a0, b0, a1, b1, ...]` (edges referenced by exactly one triangle)
 * per immutable triangle index array, eliminating per-frame `HashMap` and `IntArray` allocations in [drawBoundMeshHint].
 */
internal fun meshBoundaryEdges(indices: IntArray): IntArray = synchronized(boundaryEdgeCache) {
	boundaryEdgeCache.getOrPut(indices) { computeMeshBoundaryEdges(indices) }
}

private fun computeMeshBoundaryEdges(indices: IntArray): IntArray {
	val edgeCounts = HashMap<Long, Int>(indices.size)
	var t = 0
	while (t + 2 < indices.size) {
		val i0 = indices[t]
		val i1 = indices[t + 1]
		val i2 = indices[t + 2]
		incrementEdgeCount(edgeCounts, i0, i1)
		incrementEdgeCount(edgeCounts, i1, i2)
		incrementEdgeCount(edgeCounts, i2, i0)
		t += 3
	}
	var count = 0
	for (c in edgeCounts.values) if (c == 1) count++
	val out = IntArray(count * 2)
	var k = 0
	for ((key, c) in edgeCounts) {
		if (c != 1) continue
		out[k++] = (key ushr 32).toInt()
		out[k++] = (key and 0xFFFFFFFFL).toInt()
	}
	return out
}

private fun incrementEdgeCount(edgeCounts: HashMap<Long, Int>, a: Int, b: Int) {
	val lo = if (a <= b) a else b
	val hi = if (a <= b) b else a
	val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
	edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
}

/**
 * Canvas overlay for [SimulationObstacleTool]: draws the active simulation's capsule colliders riding their
 * bound deformed meshes, interactive endpoint/radius handles, and the candidate attachment vertex on hover.
 */
internal fun DrawScope.drawSimulationObstacles(
	tool: SimulationObstacleTool,
	viewport: CanvasViewport,
	colors: ToolColors,
) {
	// Observe live hover/drag tick inside the draw scope only (never in composition) so CompositedCanvas
	// and software fallback redraw cleanly without triggering full-window Compose recomposition.
	tool.observeLiveOverlay()
	val scene = tool.scene() ?: return
	val lit = tool.active ?: tool.hover
	val selected = tool.selectedIndex
	val scratchPath = tool.scratchPath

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
			drawCircle(ObstacleCandidateColor.copy(alpha = 0.55f), r, p, style = Stroke(1.2f, pathEffect = ObstacleDashEffect))
			drawObstacleHandle(p, ObstacleCandidateColor, colors.accent, selected = false, hovered = true, square = false)
		}
	}

	val placed = tool.placedColliders(scene, viewport)
	for (capsule in placed) {
		val isSelected = capsule.index == selected
		val isHot = lit?.index == capsule.index
		val modeColor = when (capsule.collider.mode) {
			io.github.psd2live.algorithms.simulation.SimColliderMode.SIDE_ENVELOPE -> ObstacleEnvelopeColor
			io.github.psd2live.algorithms.simulation.SimColliderMode.ONE_WAY_FLOOR -> ObstacleFloorColor
			else -> ObstacleBaseColor
		}
		val tone = when {
			isSelected -> colors.accent
			isHot -> modeColor
			else -> modeColor.copy(alpha = 0.85f)
		}
		// Dashed anchor tethers when an endpoint extends outside its incomplete bound mesh.
		if (capsule.isExtendedA) {
			drawLine(tone.copy(alpha = 0.55f), capsule.screenAnchorA, capsule.screenA, strokeWidth = 1.2f, pathEffect = ObstacleDashEffect)
		}
		if (!capsule.isCircle && capsule.isExtendedB) {
			drawLine(tone.copy(alpha = 0.55f), capsule.screenAnchorB, capsule.screenB, strokeWidth = 1.2f, pathEffect = ObstacleDashEffect)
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
			scratchPath = scratchPath,
		)

		// Spine line A -- B.
		if (!capsule.isCircle) {
			drawLine(ObstacleHaloColor, capsule.screenA, capsule.screenB, strokeWidth = 3.2f, cap = StrokeCap.Round)
			drawLine(tone.copy(alpha = 0.9f), capsule.screenA, capsule.screenB, strokeWidth = 1.4f, cap = StrokeCap.Round, pathEffect = ObstacleDashEffect)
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
			drawLine(tone.copy(alpha = 0.85f), capsule.screenA, rA, strokeWidth = 1.2f, pathEffect = ObstacleDashEffect)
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
				drawLine(tone.copy(alpha = 0.85f), capsule.screenB, rB, strokeWidth = 1.2f, pathEffect = ObstacleDashEffect)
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
 * Caches evaluated preview geometry by `(previewModel, poseVersion, pose)` and reuses a [CanvasDrawScope] and
 * [Path] so [SimulationPreviewObstaclesOverlay] draws live preview frames without recomposing Compose or
 * re-evaluating unchanged poses.
 */
internal class PreviewObstaclesLiveState {
	@Volatile var latestFrame: PreviewFrame? = null
		private set
	@Volatile var poseVersion: Long = 0L
		private set
	val fallbackTick = mutableStateOf(0L)
	val drawScope = CanvasDrawScope()
	val scratchPath = Path()

	private var cachedModel: RigPreviewModel? = null
	private var cachedPoseVersion: Long = Long.MIN_VALUE
	private var cachedPose: Map<ParameterId, Float>? = null
	private var cachedGeometry: RigDeformedGeometry? = null
	private var evaluateCount: Int = 0

	/** Number of [RigCanvasSupport.evaluate] calls performed (for tests). */
	internal val evaluations: Int get() = evaluateCount

	fun onFrame(frame: PreviewFrame?, gpu: WindowGpu?, composited: Boolean) {
		if (frame === latestFrame) return
		latestFrame = frame
		val next = poseVersion + 1L
		poseVersion = next
		if (composited && gpu != null) {
			gpu.requestRedraw()
		} else {
			fallbackTick.value = next
		}
	}

	fun geometry(
		previewModel: RigPreviewModel,
		pose: Map<ParameterId, Float>,
		evaluator: (RigPreviewModel, Map<ParameterId, Float>) -> RigDeformedGeometry = RigCanvasSupport::evaluate,
	): RigDeformedGeometry {
		val ver = poseVersion
		val existing = cachedGeometry
		if (existing != null && cachedModel === previewModel && (cachedPose === pose || cachedPose == pose)) {
			cachedPoseVersion = ver
			return existing
		}
		val evaluated = evaluator(previewModel, pose)
		evaluateCount++
		cachedModel = previewModel
		cachedPoseVersion = ver
		cachedPose = pose
		cachedGeometry = evaluated
		return evaluated
	}
}

/**
 * Lightweight Preview-mode overlay: while a live simulation with capsule obstacles is playing, draws
 * subtle capsule outlines riding their deformed bound meshes so collisions can be verified directly on canvas.
 *
 * Uses [LiveCompositedHole] and off-composition [PreviewObstaclesLiveState] so incoming preview frames never
 * recompose Compose and skip redundant [RigCanvasSupport.evaluate] calls when the pose is unchanged.
 */
@Composable
internal fun SimulationPreviewObstaclesOverlay(
	previewModel: RigPreviewModel,
	rigEdits: io.github.psd2live.document.RigEditOverlay,
	simulationId: String?,
	frameFlow: kotlinx.coroutines.flow.StateFlow<PreviewFrame?>,
	poseFor: (PreviewFrame?) -> Map<ParameterId, Float>,
	viewportFor: () -> CanvasViewport,
	gpu: WindowGpu? = null,
	viewId: String? = null,
	holeEnabled: () -> Boolean = { true },
) {
	val sim: RigSimEdit = remember(rigEdits, simulationId) {
		val id = simulationId ?: return@remember null
		SimulationCatalog.entries(rigEdits).firstOrNull { it.id == id && it.colliders.isNotEmpty() }
	} ?: return

	val liveState = remember { PreviewObstaclesLiveState() }
	val effectiveViewId = remember(viewId) { viewId ?: ("sim-preview-obstacles-" + java.util.UUID.randomUUID()) }
	val currentSim by rememberUpdatedState(sim)
	val currentModel by rememberUpdatedState(previewModel)
	val currentPoseFor by rememberUpdatedState(poseFor)
	val currentViewportFor by rememberUpdatedState(viewportFor)
	val currentHoleEnabled by rememberUpdatedState(holeEnabled)
	val useHole = gpu != null && viewId != null && holeEnabled()

	LaunchedEffect(frameFlow, gpu, viewId) {
		frameFlow.collect { frame ->
			val composited = gpu != null && viewId != null && currentHoleEnabled() && gpu.composited.value
			liveState.onFrame(frame, gpu, composited)
		}
	}

	fun DrawScope.drawPreviewObstacles() {
		val activeSim = currentSim
		val model = currentModel
		val pose = currentPoseFor(frameFlow.value)
		val geometry = liveState.geometry(model, pose)
		val viewport = currentViewportFor()
		val tone = ObstacleBaseColor.copy(alpha = 0.78f)
		activeSim.colliders.forEachIndexed { index, collider ->
			val placed = SimulationObstacleGeometry.place(index, collider, geometry, viewport) ?: return@forEachIndexed
			drawPlacedCapsule(
				capsule = placed,
				tone = tone,
				fillAlpha = 0.08f,
				strokeWidth = 1.4f,
				dashed = true,
				scratchPath = liveState.scratchPath,
			)
		}
	}

	LiveCompositedHole(
		modifier = Modifier.fillMaxSize(),
		gpu = gpu,
		viewId = effectiveViewId,
		enabled = useHole,
		order = 2,
		clear = false,
		onFallbackDraw = {
			liveState.fallbackTick.value
			drawPreviewObstacles()
		},
		onSkiaDraw = { canvas, width, height, density, fontScale ->
			liveState.drawScope.draw(
				Density(density, fontScale),
				LayoutDirection.Ltr,
				canvas.asComposeCanvas(),
				Size(width, height),
			) {
				drawPreviewObstacles()
			}
		},
	)
}

private fun DrawScope.drawPlacedCapsule(
	capsule: PlacedScreenCapsule,
	tone: Color,
	fillAlpha: Float,
	strokeWidth: Float,
	dashed: Boolean,
	scratchPath: Path,
) {
	val effect = if (dashed) CapsuleDashEffect else null
	when (val contour = SimulationObstacleGeometry.contour(capsule.screenA, capsule.screenRadiusA, capsule.screenB, capsule.screenRadiusB)) {
		is CapsuleContour.Circle -> {
			drawCircle(tone.copy(alpha = fillAlpha), contour.radius, contour.center)
			drawCircle(ObstacleHaloColor, contour.radius, contour.center, style = Stroke(strokeWidth + 2f, pathEffect = effect))
			drawCircle(tone, contour.radius, contour.center, style = Stroke(strokeWidth, pathEffect = effect))
		}
		is CapsuleContour.Tapered -> {
			scratchPath.reset()
			scratchPath.moveTo(contour.aLeft.x, contour.aLeft.y)
			scratchPath.lineTo(contour.bLeft.x, contour.bLeft.y)
			scratchPath.arcTo(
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
			scratchPath.lineTo(contour.aRight.x, contour.aRight.y)
			scratchPath.arcTo(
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
			scratchPath.close()
			drawPath(scratchPath, tone.copy(alpha = fillAlpha))
			drawPath(scratchPath, ObstacleHaloColor, style = Stroke(strokeWidth + 2f, cap = StrokeCap.Round, pathEffect = effect))
			drawPath(scratchPath, tone, style = Stroke(strokeWidth, cap = StrokeCap.Round, pathEffect = effect))
		}
	}
}

private fun DrawScope.drawBoundMeshHint(
	puppet: PuppetModel,
	geometry: RigDeformedGeometry,
	meshId: String,
	viewport: CanvasViewport,
	tone: Color,
) {
	val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId } ?: return
	val mesh = drawable.mesh ?: return
	val positions = geometry.worldPositions[drawable.id] ?: return
	val vertexCount = positions.size / 2
	if (vertexCount <= 0) return
	val boundary = meshBoundaryEdges(mesh.indices)
	var e = 0
	while (e + 1 < boundary.size) {
		val a = boundary[e]
		val b = boundary[e + 1]
		if (a in 0 until vertexCount && b in 0 until vertexCount) {
			val pA = SimulationObstacleGeometry.worldToScreen(positions[a * 2], positions[a * 2 + 1], viewport)
			val pB = SimulationObstacleGeometry.worldToScreen(positions[b * 2], positions[b * 2 + 1], viewport)
			drawLine(tone, pA, pB, strokeWidth = 1.2f)
		}
		e += 2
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
