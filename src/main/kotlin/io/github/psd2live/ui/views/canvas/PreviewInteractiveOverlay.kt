/** Interactive preview mode bottom toolbar, status summary, and canvas collider/grab overlays. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.PreviewFrame
import io.github.psd2live.core.PreviewInteractiveCommand
import io.github.psd2live.core.PreviewInteractiveSnapshot
import io.github.psd2live.core.PreviewInteractiveTool
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry.CapsuleContour
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.simulation.drawArtMeshColliderOverlay
import io.github.psd2live.ui.views.simulation.drawWallColliderOverlay
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarValueChip
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRadio
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.FloatingMenuSlider
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.roundToInt

private val InteractiveCyan = Color(0xFF38D9E8)
private val InteractiveAmber = Color(0xFFF5B942)
private val InteractiveGreen = Color(0xFF4CC38A)
private val InteractiveDash = PathEffect.dashPathEffect(floatArrayOf(5f, 4f), 0f)

private fun interactiveToolLabel(tool: PreviewInteractiveTool): String = when (tool) {
	PreviewInteractiveTool.SMART -> tr("preview.interactive.tool.smart")
	PreviewInteractiveTool.GRAB -> tr("preview.interactive.tool.grab")
	PreviewInteractiveTool.PET -> tr("preview.interactive.tool.pet")
}

private fun interactiveToolDesc(tool: PreviewInteractiveTool): String = when (tool) {
	PreviewInteractiveTool.SMART -> tr("preview.interactive.tool.smartTip")
	PreviewInteractiveTool.GRAB -> tr("preview.interactive.tool.grabTip")
	PreviewInteractiveTool.PET -> tr("preview.interactive.tool.petTip")
}

/** Formats concise live interactive status extending out of the top-left [PreviewModeBar]. */
internal fun interactiveInfoSummary(snap: PreviewInteractiveSnapshot?): Pair<String?, Boolean> {
	if (snap == null) return null to false
	val parts = buildList {
		snap.eventLabel?.let { add(it) }
		if (snap.grabActive) {
			add(tr("preview.interactive.tension", String.format(Locale.US, "%.2f", snap.grabTension)))
		} else if (snap.hoveredMeshId != null) {
			val policyText = when {
				snap.hoveredOccluded || snap.hoveredTouchPolicy == P2lRuntime.TOUCH_OCCLUDER -> tr("touchPolicy.occluder")
				snap.hoveredTouchPolicy == P2lRuntime.TOUCH_INTERACTIVE -> tr("touchPolicy.interactive")
				else -> tr("touchPolicy.passthrough")
			}
			val label = snap.hoveredHitAreaName ?: snap.hoveredMeshId
			add("$label · $policyText")
		}
		if (snap.stateMachines.isNotEmpty()) {
			add(snap.stateMachines.entries.joinToString(" ") { "${it.key}:${it.value}" })
		}
		if (snap.surfaceId != null && snap.surfaceUvX >= 0f) {
			val sText = if (snap.surfaceOccluded) tr("preview.interactive.surfaceOccluded")
			else "UV(${String.format(Locale.US, "%.2f", snap.surfaceUvX)}, ${String.format(Locale.US, "%.2f", snap.surfaceUvY)})"
			add(sText)
		}
	}
	return (parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")) to (snap.hoveredOccluded || snap.surfaceOccluded)
}

/**
 * Compact bottom-left interactive tool bar (matching Edit mode's bottom-left ToolOptionsBar):
 * bottom-left [ToolOptionsBar] philosophy): uses dropdown menus and [BarValueChip] instead of
 * sprawling inline chips, keeping the viewport unobstructed. Display overlays live in the bottom-right
 * [CanvasViewOptionsBar], and live telemetry extends out of the top-left [PreviewModeBar].
 */
@Composable
internal fun PreviewInteractiveBottomBar(
	viewModel: PSD2LiveViewModel,
	state: PSD2LiveState,
	renderKey: String,
	onFocusCanvas: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val snap = viewModel.interactiveSnapshot
	val tool = viewModel.previewInteractiveTool
	val grabRadius = viewModel.previewInteractiveGrabRadius
	var showToolMenu by remember { mutableStateOf(false) }
	var showActionsMenu by remember { mutableStateOf(false) }
	var gustDir by remember { mutableStateOf(1f) }
	var selectedExpr by remember { mutableStateOf<String?>(null) }

	// Sync overlay flags from ViewModel (toggled via bottom-right CanvasViewOptionsBar) to native runtime
	val showColliders = viewModel.previewInteractiveShowColliders
	val showBounds = viewModel.previewInteractiveShowBounds
	LaunchedEffect(showColliders, showBounds, renderKey) {
		viewModel.sendInteractiveCommand(
			PreviewInteractiveCommand.SetOverlayFlags(showColliders, showBounds),
			renderKey,
		)
	}

	FloatingBar(modifier = modifier) {
		// 1. Interaction mode dropdown (compact, 1 chip instead of 4 inline buttons)
		Box {
			BarChip(
				label = interactiveToolLabel(tool),
				selected = false,
				open = showToolMenu,
				chevron = true,
				onClick = { showToolMenu = !showToolMenu },
			)
			FloatingMenu(
				expanded = showToolMenu,
				onDismiss = { showToolMenu = false; onFocusCanvas() },
				width = 210.dp,
				alignment = Alignment.BottomStart,
				rise = true,
			) {
				for (choice in PreviewInteractiveTool.entries) {
					FloatingMenuRadio(
						label = interactiveToolLabel(choice),
						selected = tool == choice,
						description = interactiveToolDesc(choice),
						onSelect = {
							viewModel.previewInteractiveTool = choice
							showToolMenu = false
							onFocusCanvas()
						},
					)
				}
			}
		}

		// 2. Standard BarValueChip for Grab Brush Radius (0 = Single Point; drag sideways to scrub, click for slider)
		if (tool == PreviewInteractiveTool.SMART || tool == PreviewInteractiveTool.GRAB) {
			BarValueChip(
				label = tr("preview.interactive.grabRadius"),
				display = if (grabRadius <= 1f) tr("preview.interactive.grabPoint") else "${grabRadius.roundToInt()}px",
				value = grabRadius,
				onValueChange = { raw ->
					viewModel.previewInteractiveGrabRadius = if (raw < 6f) 0f else raw.roundToInt().toFloat().coerceIn(0f, 240f)
				},
				valueRange = 0f..240f,
				scrub = { start, dx ->
					val v = (start + dx * 240f / 200f).coerceIn(0f, 240f)
					if (v < 6f) 0f else v.roundToInt().toFloat()
				},
				tooltip = tr("preview.interactive.grabRadiusTip"),
				onCommit = onFocusCanvas,
				rise = true,
			)
		}

		// 3. Middle-mouse canvas displacement shake inertia toggle
		BarChip(
			label = tr("preview.interactive.shakeInertia"),
			selected = viewModel.previewInteractiveShakeInertia,
			tooltip = tr("preview.interactive.shakeInertiaTip"),
			onClick = {
				val next = !viewModel.previewInteractiveShakeInertia
				viewModel.previewInteractiveShakeInertia = next
				if (!next) viewModel.sendInteractiveCommand(PreviewInteractiveCommand.CanvasPanEnd, renderKey)
				onFocusCanvas()
			},
		)

		// 4. Test Actions, Logic Graph Signals & Expressions dropdown (1 chip)
		Box {
			BarChip(
				label = tr("preview.interactive.actions"),
				selected = false,
				open = showActionsMenu,
				chevron = true,
				onClick = { showActionsMenu = !showActionsMenu },
			)
			FloatingMenu(
				expanded = showActionsMenu,
				onDismiss = { showActionsMenu = false; onFocusCanvas() },
				width = 240.dp,
				alignment = Alignment.BottomStart,
				rise = true,
			) {
				FloatingMenuSection(tr("preview.interactive.actions"))
				FloatingMenuRow(
					label = tr("preview.interactive.gust"),
					onClick = {
						gustDir = -gustDir
						viewModel.sendInteractiveCommand(PreviewInteractiveCommand.WindGust(gustDir, 1f), renderKey)
					},
					bar = false,
				)
				FloatingMenuRow(
					label = tr("preview.interactive.poke"),
					onClick = { viewModel.sendInteractiveCommand(PreviewInteractiveCommand.PokeImpulse, renderKey) },
					bar = false,
				)
				FloatingMenuRow(
					label = tr("preview.interactive.reset"),
					onClick = { viewModel.sendInteractiveCommand(PreviewInteractiveCommand.ResetPhysics, renderKey) },
					bar = false,
				)
				val inputs = snap?.graphInputs.orEmpty()
				if (inputs.isNotEmpty()) {
					FloatingMenuDivider()
					FloatingMenuSection(tr("preview.interactive.graphInputs"))
					for ((name, value) in inputs) {
						FloatingMenuSlider(
							label = name,
							value = value,
							valueRange = 0f..1f,
							onValueChange = {
								viewModel.sendInteractiveCommand(PreviewInteractiveCommand.SetGraphInput(name, it), renderKey)
							},
							display = String.format(Locale.US, "%.2f", value),
						)
					}
					FloatingMenuRow(
						label = tr("preview.interactive.releaseManualInputs"),
						onClick = {
							for (name in inputs.keys) {
								viewModel.sendInteractiveCommand(PreviewInteractiveCommand.SetGraphInput(name, null), renderKey)
							}
						},
						bar = false,
					)
				}
				val exprs = state.rigEdits.expressions.orEmpty()
				if (exprs.isNotEmpty()) {
					FloatingMenuDivider()
					FloatingMenuSection(tr("preview.interactive.expressions"))
					FloatingMenuRadio(
						label = tr("inspector.none"),
						selected = selectedExpr == null,
						onSelect = {
							selectedExpr = null
							viewModel.sendInteractiveCommand(PreviewInteractiveCommand.SetExpression(null), renderKey)
						},
					)
					for (ex in exprs) {
						FloatingMenuRadio(
							label = ex.name.ifBlank { ex.id },
							selected = selectedExpr == ex.id,
							onSelect = {
								selectedExpr = ex.id
								viewModel.sendInteractiveCommand(PreviewInteractiveCommand.SetExpression(ex.id), renderKey)
							},
						)
					}
				}
			}
		}
	}
}

/**
 * Composited live canvas overlay for Preview Interactive Mode:
 * draws live `p2l_sim_colliders` capsules + ArtMesh collider contours + freehand walls,
 * hovered mesh touch-policy box, zero-readback `p2l_occupied_rects`, soft cloth grab ring,
 * and a brush-style grab radius cursor indicator (including pinned Alt+Right-Drag adjust ring).
 */
@Composable
internal fun PreviewInteractiveCanvasOverlay(
	previewModel: RigPreviewModel,
	rigEdits: io.github.psd2live.document.RigEditOverlay,
	showColliders: Boolean,
	showBounds: Boolean,
	grabRadius: Float,
	interactiveTool: PreviewInteractiveTool,
	hoverScreenPos: () -> Offset?,
	adjustAnchorScreen: () -> Offset?,
	frameFlow: StateFlow<PreviewFrame?>,
	poseFor: (PreviewFrame?) -> Map<ParameterId, Float>,
	viewportFor: () -> CanvasViewport,
	gpu: WindowGpu? = null,
	viewId: String? = null,
	holeEnabled: () -> Boolean = { true },
) {
	val drawScope = remember { CanvasDrawScope() }
	val scratchPath = remember { Path() }
	val fallbackTick = remember { mutableStateOf(0L) }
	val geometryMemo = remember { InteractiveColliderGeometryMemo() }
	val currentModel by rememberUpdatedState(previewModel)
	val currentEdits by rememberUpdatedState(rigEdits)
	val currentShowColliders by rememberUpdatedState(showColliders)
	val currentShowBounds by rememberUpdatedState(showBounds)
	val currentGrabRadius by rememberUpdatedState(grabRadius)
	val currentTool by rememberUpdatedState(interactiveTool)
	val currentHoverPos by rememberUpdatedState(hoverScreenPos)
	val currentAdjustAnchor by rememberUpdatedState(adjustAnchorScreen)
	val currentPoseFor by rememberUpdatedState(poseFor)
	val currentViewportFor by rememberUpdatedState(viewportFor)
	val currentHoleEnabled by rememberUpdatedState(holeEnabled)
	val effectiveViewId = remember(viewId) { viewId ?: ("interactive-overlay-" + java.util.UUID.randomUUID()) }
	val useHole = gpu != null && viewId != null && holeEnabled()

	LaunchedEffect(frameFlow, gpu, viewId) {
		kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
			frameFlow.collect {
				val composited = gpu != null && viewId != null && currentHoleEnabled() && gpu.composited.value
				if (composited) gpu.requestRedraw()
				else fallbackTick.value++
			}
		}
	}

	fun DrawScope.drawOverlay() {
		val frame = frameFlow.value
		val snap = frame?.interactiveSnapshot
		val vp = currentViewportFor()

		// 0. Grab brush cursor indicator (or pinned Alt+Right-Drag brush-adjust ring)
		val anchor = currentAdjustAnchor()
		val cursor = anchor ?: currentHoverPos()
		if (cursor != null && (anchor != null || currentTool == PreviewInteractiveTool.GRAB || (currentTool == PreviewInteractiveTool.SMART && currentGrabRadius > 1f))) {
			if (currentGrabRadius <= 1f) {
				drawCircle(Color.Black.copy(alpha = 0.55f), 5.5f, cursor, style = Stroke(2.2f))
				drawCircle(InteractiveCyan.copy(alpha = 0.9f), 5.5f, cursor, style = Stroke(1.2f))
			} else {
				val sr = (currentGrabRadius * vp.scale.toFloat()).coerceAtLeast(6f)
				drawCircle(Color.Black.copy(alpha = 0.45f), sr, cursor, style = Stroke(2.4f, pathEffect = if (anchor != null) null else InteractiveDash))
				drawCircle(InteractiveCyan.copy(alpha = 0.85f), sr, cursor, style = Stroke(1.4f, pathEffect = if (anchor != null) null else InteractiveDash))
			}
		}

		if (snap == null) return

		// 1. Active cloth grab indicator ring
		if (snap.grabActive) {
			val p = Offset(vp.x(snap.grabCanvasX).toFloat(), vp.yFromWorld(-snap.grabCanvasY).toFloat())
			val r = if (currentGrabRadius <= 1f) 7f else (currentGrabRadius * vp.scale.toFloat()).coerceAtLeast(10f)
			drawCircle(InteractiveCyan.copy(alpha = 0.14f), r, p)
			drawCircle(InteractiveCyan, r, p, style = Stroke(1.6f, pathEffect = InteractiveDash))
			drawCircle(Color.White, 3f, p)
		}

		// 2. Live runtime capsule colliders, ArtMesh colliders & freehand walls
		if (currentShowColliders) {
			val cdata = snap.colliders
			var i = 0
			while (i + 5 < cdata.size) {
				val sA = Offset(vp.x(cdata[i]).toFloat(), vp.yFromWorld(-cdata[i + 1]).toFloat())
				val sB = Offset(vp.x(cdata[i + 2]).toFloat(), vp.yFromWorld(-cdata[i + 3]).toFloat())
				val rA = (cdata[i + 4] * vp.scale.toFloat()).coerceAtLeast(1f)
				val rB = (cdata[i + 5] * vp.scale.toFloat()).coerceAtLeast(1f)
				drawInteractiveCapsule(sA, rA, sB, rB, InteractiveCyan, scratchPath)
				i += 6
			}
			if (currentEdits.meshColliders.isNotEmpty() || currentEdits.simEdits.any { it.walls.isNotEmpty() }) {
				val geom = geometryMemo.evaluate(currentModel, currentPoseFor(frame))
				for (mc in currentEdits.meshColliders) {
					drawArtMeshColliderOverlay(currentModel.rig.puppet, geom, mc, vp)
				}
				for (sim in currentEdits.simEdits) {
					for (w in sim.walls) {
						val wallMesh = w.mesh
						val pts = buildList {
							if (wallMesh != null) {
								val pos = geom.worldPositions[io.github.psd2live.rig.model.DrawableId(wallMesh)]
								if (pos != null && w.vertex * 2 + 1 < pos.size) {
									val ax = pos[w.vertex * 2]; val ay = pos[w.vertex * 2 + 1]
									var k = 0
									while (k + 1 < w.points.size) { add(Offset(ax + w.points[k], ay + w.points[k + 1])); k += 2 }
								}
							} else {
								var k = 0
								while (k + 1 < w.points.size) { add(Offset(w.points[k], w.points[k + 1])); k += 2 }
							}
						}
						drawWallColliderOverlay(
							worldPoints = pts,
							openSegments = w.openSegments.toSet(),
							twoSided = w.twoSided,
							flipNormal = w.flipNormal,
							viewport = vp,
							tone = InteractiveGreen,
							hoverSegIndex = null,
						)
					}
				}
			}
		}

		// 3. Touch-policy hovered mesh box + zero-readback occupied bounds
		if (currentShowBounds) {
			val rects = snap.occupiedRects
			var r = 0
			while (r + 3 < rects.size) {
				val tl = Offset(vp.x(rects[r]).toFloat(), vp.yFromWorld(-rects[r + 1]).toFloat())
				val br = Offset(vp.x(rects[r + 2]).toFloat(), vp.yFromWorld(-rects[r + 3]).toFloat())
				drawRect(
					InteractiveGreen.copy(alpha = 0.06f),
					tl,
					Size((br.x - tl.x).coerceAtLeast(1f), (br.y - tl.y).coerceAtLeast(1f)),
				)
				drawRect(
					InteractiveGreen.copy(alpha = 0.85f),
					tl,
					Size((br.x - tl.x).coerceAtLeast(1f), (br.y - tl.y).coerceAtLeast(1f)),
					style = Stroke(1.3f, pathEffect = InteractiveDash),
				)
				r += 4
			}
			val b = snap.hoveredMeshBounds
			if (b != null && b.size >= 4) {
				val tl = Offset(vp.x(b[0]).toFloat(), vp.yFromWorld(-b[1]).toFloat())
				val br = Offset(vp.x(b[2]).toFloat(), vp.yFromWorld(-b[3]).toFloat())
				val col = if (snap.hoveredOccluded || snap.hoveredTouchPolicy == P2lRuntime.TOUCH_OCCLUDER) InteractiveAmber else InteractiveCyan
				drawRect(
					col.copy(alpha = 0.92f),
					tl,
					Size((br.x - tl.x).coerceAtLeast(1f), (br.y - tl.y).coerceAtLeast(1f)),
					style = Stroke(1.8f),
				)
			}
		}
	}

	LiveCompositedHole(
		modifier = Modifier.fillMaxSize(),
		gpu = gpu,
		viewId = effectiveViewId,
		enabled = useHole,
		order = 3,
		clear = false,
		onFallbackDraw = {
			fallbackTick.value
			drawOverlay()
		},
		onSkiaDraw = { canvas, width, height, density, fontScale ->
			drawScope.draw(
				Density(density, fontScale),
				LayoutDirection.Ltr,
				canvas.asComposeCanvas(),
				Size(width, height),
			) {
				drawOverlay()
			}
		},
	)
}

private fun DrawScope.drawInteractiveCapsule(a: Offset, rA: Float, b: Offset, rB: Float, tone: Color, scratch: Path) {
	when (val contour = SimulationObstacleGeometry.contour(a, rA, b, rB)) {
		is CapsuleContour.Circle -> {
			drawCircle(tone.copy(alpha = 0.08f), contour.radius, contour.center)
			drawCircle(tone.copy(alpha = 0.9f), contour.radius, contour.center, style = Stroke(1.6f))
		}
		is CapsuleContour.Tapered -> {
			scratch.reset()
			scratch.moveTo(contour.aLeft.x, contour.aLeft.y)
			scratch.lineTo(contour.bLeft.x, contour.bLeft.y)
			scratch.arcTo(
				Rect(contour.centerB.x - contour.radiusB, contour.centerB.y - contour.radiusB, contour.centerB.x + contour.radiusB, contour.centerB.y + contour.radiusB),
				contour.arcBStartDeg, contour.arcBSweepDeg, false,
			)
			scratch.lineTo(contour.aRight.x, contour.aRight.y)
			scratch.arcTo(
				Rect(contour.centerA.x - contour.radiusA, contour.centerA.y - contour.radiusA, contour.centerA.x + contour.radiusA, contour.centerA.y + contour.radiusA),
				contour.arcAStartDeg, contour.arcASweepDeg, false,
			)
			scratch.close()
			drawPath(scratch, tone.copy(alpha = 0.08f))
			drawPath(scratch, tone.copy(alpha = 0.9f), style = Stroke(1.6f, cap = StrokeCap.Round))
			drawLine(tone.copy(alpha = 0.45f), a, b, strokeWidth = 1.1f, pathEffect = InteractiveDash)
		}
	}
}

/** Touch / Interactive hand-ripple icon on the 18-unit pen grid. */
@Composable
internal fun IconInteractiveTouch(active: Boolean, tint: Color, modifier: Modifier = Modifier.size(14.dp)) {
	GridIcon(modifier, tint) {
		val finger = path {
			m(9f, 5.5f)
			l(9f, 11.5f)
			l(12.2f, 11.5f)
			q(13.8f, 11.5f, 13.8f, 13.2f)
			l(13.3f, 15.6f)
			l(7.2f, 15.6f)
			l(5.2f, 12.6f)
			q(4.7f, 11.6f, 5.7f, 11.0f)
			l(7.2f, 11.8f)
			l(7.2f, 5.5f)
			q(7.2f, 4.3f, 8.1f, 4.3f)
			q(9f, 4.3f, 9f, 5.5f)
			z()
		}
		if (active) fill(finger, soft)
		outline(finger)
		val ripple = path {
			m(4.8f, 6.2f)
			q(4.8f, 2.2f, 8.1f, 2.2f)
			q(11.4f, 2.2f, 11.4f, 6.2f)
		}
		outline(ripple)
	}
}

/** Capsule collider icon for the bottom-right view options rail (18-unit pen grid). */
@Composable
internal fun IconCollidersOverlay(tint: Color, modifier: Modifier = Modifier.size(14.dp)) {
	GridIcon(modifier, tint) {
		ring(6.2f, 6.2f, 3.0f)
		ring(11.8f, 11.8f, 3.0f)
		line(8.3f, 4.1f, 13.9f, 9.7f)
		line(4.1f, 8.3f, 9.7f, 13.9f)
	}
}

/** Touch-bounds & occupied rects icon for the bottom-right view options rail (18-unit pen grid). */
@Composable
internal fun IconBoundsOverlay(tint: Color, modifier: Modifier = Modifier.size(14.dp)) {
	GridIcon(modifier, tint) {
		line(3.5f, 6.5f, 3.5f, 3.5f); line(3.5f, 3.5f, 6.5f, 3.5f)
		line(11.5f, 3.5f, 14.5f, 3.5f); line(14.5f, 3.5f, 14.5f, 6.5f)
		line(3.5f, 11.5f, 3.5f, 14.5f); line(3.5f, 14.5f, 6.5f, 14.5f)
		line(11.5f, 14.5f, 14.5f, 14.5f); line(14.5f, 14.5f, 14.5f, 11.5f)
		dot(9f, 9f, 1.8f)
	}
}

/**
 * Caches [RigCanvasSupport.evaluate] across overlay redraws (such as hover cursor motion or camera pan/zoom)
 * when the underlying [RigPreviewModel] and evaluated parameter pose are unchanged.
 */
private class InteractiveColliderGeometryMemo {
	private var cachedModel: RigPreviewModel? = null
	private var cachedPose: Map<ParameterId, Float>? = null
	private var cachedGeometry: io.github.psd2live.rig.model.RigDeformedGeometry? = null

	fun evaluate(model: RigPreviewModel, pose: Map<ParameterId, Float>): io.github.psd2live.rig.model.RigDeformedGeometry {
		val existing = cachedGeometry
		if (existing != null && cachedModel === model && (cachedPose === pose || cachedPose == pose)) {
			return existing
		}
		val computed = RigCanvasSupport.evaluate(model, pose)
		cachedModel = model
		cachedPose = if (pose.isEmpty()) emptyMap() else LinkedHashMap(pose)
		cachedGeometry = computed
		return computed
	}
}
