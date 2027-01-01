/**
 * Simulation panel section for cloth collision painting and editing capsule, ArtMesh contour, and polyline wall colliders.
 */
package io.github.psd2live.ui.views.simulation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimWallCollider
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.core.sim.SimCollisionPaint
import io.github.psd2live.document.RigMeshCollider
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.simulation.ObstacleEditSubMode
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.physics.FieldLabel
import io.github.psd2live.ui.views.physics.PhysicsRowDivider
import java.util.Locale

/**
 * Spatial collision authoring section inside the Simulation panel:
 * 1. **Cloth Collision Paint**: directly paint which vertices on the cloth/hair are solid, directed keep-out edges
 *    (skirt sides, slit borders, top drape) or free overlap/openings — with 1-click editable starting fills.
 * 2. **Colliders & Barrier Walls**: unified editing for Capsules, ArtMesh Contours, and Freehand Polyline Walls,
 *    with direct canvas Wall/Opening toggling, blocking-side flip (Keep Outside / Keep Inside), and continuous physics.
 */
@Composable
internal fun SimulationObstaclesSection(
	viewModel: PSD2LiveViewModel,
	state: PSD2LiveState,
	puppet: PuppetModel,
	sim: RigSimEdit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val caption = typography.caption.copy(fontSize = 9.5.sp)
	val busy = state.canvasEditBusy || state.workspaceEditBusy
	val editor = viewModel.canvasEditorFor(state.activeCanvas.id)
	val tool = editor.simObstacleTool
	val paintTool = editor.simCollisionPaintTool
	val simActive = viewModel.selectedSimulationId == null || viewModel.selectedSimulationId == sim.id
	val paintingCollision = state.activeCanvas.mode == CanvasMode.EDIT && editor.tool == CanvasTool.SIM_COLLISION_PAINT && simActive
	val editingObstacles = state.activeCanvas.mode == CanvasMode.EDIT && editor.tool == CanvasTool.SIM_OBSTACLE && simActive

	val obstacleMeshes = remember(puppet, sim.targets) {
		puppet.drawables.filter { it.id.raw !in sim.targets && (it.mesh?.vertexCount ?: 0) > 0 }
	}
	val obstacleIds = remember(obstacleMeshes) { obstacleMeshes.map { it.id.raw } }
	fun meshLabel(id: String): String =
		puppet.drawables.firstOrNull { it.id.raw == id }?.name ?: id

	fun commitColliders(next: List<SimCollider>) {
		if (next != sim.colliders) viewModel.putSimulationObstacles(sim.id, next)
	}

	fun commitWalls(next: List<SimWallCollider>) {
		if (next != sim.walls) viewModel.putSimulationWalls(sim.id, next)
	}

	fun activateObstacleSubMode(sub: ObstacleEditSubMode) {
		tool.subMode = sub
		viewModel.beginSimulationObstacleEdit(sim.id)
	}

	// ── Part 1: Cloth / Hair Collision Paint (Direct Spatial Brush) ─────────────
	Text(tr("sim.collisionPaint.header"), style = caption.copy(fontWeight = FontWeight.SemiBold), color = colors.textMuted)
	val solidCount = sim.collisionPaint.sumOf { m -> m.vertices.count { it.kind == CollisionVertexKind.SOLID } }
	val dirCount = sim.collisionPaint.sumOf { m -> m.vertices.count { it.kind == CollisionVertexKind.DIRECTED } }
	val paintSummary = if (sim.collisionPaint.isEmpty()) {
		tr("sim.collisionPaint.summaryAuto")
	} else {
		tr("sim.collisionPaint.summaryPainted", solidCount, dirCount)
	}
	Text(paintSummary, style = caption, color = colors.textMuted)

	Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr(if (paintingCollision) "sim.collisionPaint.painting" else "sim.collisionPaint.paintOnCanvas"),
			onClick = { viewModel.beginSimulationCollisionPaint(sim.id) },
			modifier = Modifier.weight(1f),
			enabled = !busy,
			isPrimary = paintingCollision,
			height = 22.dp,
		)
		if (sim.collisionPaint.isNotEmpty()) {
			CompactIconButton(
				onClick = { viewModel.putSimulationCollisionPaint(sim.id, emptyList()) },
				tooltip = tr("sim.collisionPaint.clear"),
				enabled = !busy,
				size = 22.dp,
			) {
				IconReset(Modifier.size(11.dp), colors.textMuted)
			}
		}
	}

	// 1-click editable starting fills: paint directly onto vertices so user can see & adjust any edge/slit
	Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr("sim.collisionPaint.presetSkirt"),
			onClick = {
				viewModel.beginSimulationCollisionPaint(sim.id)
				val model = state.previewModel
				val geom = model?.let { RigCanvasSupport.evaluate(it, viewModel.canvasPose(state)) }
				val entries = sim.targets.mapNotNull { id ->
					val d = puppet.drawables.firstOrNull { it.id.raw == id } ?: return@mapNotNull null
					val m = d.mesh ?: return@mapNotNull null
					val pos = geom?.worldPositions?.get(d.id) ?: m.positions
					SimCollisionPaint.presetSkirtSides(id, pos, m.indices)
				}
				viewModel.putSimulationCollisionPaint(sim.id, entries)
			},
			modifier = Modifier.weight(1f),
			enabled = !busy,
			height = 20.dp,
		)
		CompactButton(
			text = tr("sim.collisionPaint.presetSolid"),
			onClick = {
				viewModel.beginSimulationCollisionPaint(sim.id)
				val entries = sim.targets.mapNotNull { id ->
					val m = puppet.drawables.firstOrNull { it.id.raw == id }?.mesh ?: return@mapNotNull null
					SimCollisionPaint.presetAllSolid(id, m.vertexCount, weight = paintTool.brushStrength)
				}
				viewModel.putSimulationCollisionPaint(sim.id, entries)
			},
			modifier = Modifier.weight(1f),
			enabled = !busy,
			height = 20.dp,
		)
		CompactButton(
			text = tr("sim.collisionPaint.presetTop"),
			onClick = {
				viewModel.beginSimulationCollisionPaint(sim.id)
				val entries = sim.targets.mapNotNull { id ->
					val m = puppet.drawables.firstOrNull { it.id.raw == id }?.mesh ?: return@mapNotNull null
					SimCollisionPaint.presetTopDrape(id, m.vertexCount, weight = paintTool.brushStrength)
				}
				viewModel.putSimulationCollisionPaint(sim.id, entries)
			},
			modifier = Modifier.weight(1f),
			enabled = !busy,
			height = 20.dp,
		)
	}

	Spacer(Modifier.height(4.dp))
	PhysicsRowDivider()
	Spacer(Modifier.height(4.dp))

	// ── Part 2: Spatial Canvas Editing Strip for Colliders & Barrier Walls ──────
	Text(tr("sim.obstacles.wallsAndBodies"), style = caption.copy(fontWeight = FontWeight.SemiBold), color = colors.textMuted)
	Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr("sim.obstacle.subMode.shape"),
			onClick = { activateObstacleSubMode(ObstacleEditSubMode.SHAPE) },
			modifier = Modifier.weight(1f),
			enabled = !busy,
			isPrimary = editingObstacles && tool.subMode == ObstacleEditSubMode.SHAPE,
			height = 22.dp,
		)
		CompactButton(
			text = tr("sim.obstacle.subMode.openings"),
			onClick = { activateObstacleSubMode(ObstacleEditSubMode.OPENINGS) },
			modifier = Modifier.weight(1f),
			enabled = !busy,
			isPrimary = editingObstacles && tool.subMode == ObstacleEditSubMode.OPENINGS,
			height = 22.dp,
		)
		CompactButton(
			text = tr("sim.obstacle.subMode.drawWall"),
			onClick = { activateObstacleSubMode(ObstacleEditSubMode.DRAW_WALL) },
			modifier = Modifier.weight(1f),
			enabled = !busy,
			isPrimary = editingObstacles && tool.subMode == ObstacleEditSubMode.DRAW_WALL,
			height = 22.dp,
		)
	}

	// ── 2A: Capsule / Circle Obstacles ──────────────────────────────────────────
	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		Text(tr("sim.obstacles.capsuleHeader"), style = caption.copy(fontWeight = FontWeight.SemiBold), color = colors.textMuted, modifier = Modifier.weight(1f))
		if (obstacleIds.isNotEmpty()) {
			CompactDropdown(
				items = listOf<String?>(null) + obstacleIds,
				selectedItem = null,
				onItemSelected = { meshId ->
					if (meshId != null) {
						val model = state.previewModel
						val geometry = model?.let { RigCanvasSupport.evaluate(it, viewModel.canvasPose(state)) }
						val positions = geometry?.worldPositions?.get(DrawableId(meshId))
							?: puppet.drawables.firstOrNull { it.id.raw == meshId }?.mesh?.positions
						val created = if (positions != null) {
							SimulationObstacleGeometry.defaultColliderForMesh(meshId, positions, tool.defaultRadius)
								.copy(friction = tool.defaultFriction)
						} else {
							SimCollider(meshId, 0, 0, tool.defaultRadius, friction = tool.defaultFriction)
						}
						val next = sim.colliders + created
						tool.selectedIndex = next.lastIndex
						commitColliders(next)
						activateObstacleSubMode(ObstacleEditSubMode.SHAPE)
					}
				},
				modifier = Modifier.weight(1f),
				itemLabel = { id -> id?.let(::meshLabel) ?: tr("sim.obstacles.add") },
				enabled = !busy,
				height = 20.dp,
			)
		}
	}

	if (sim.colliders.isNotEmpty()) {
		val activeIndex = tool.selectedIndex?.takeIf { it in sim.colliders.indices }
		sim.colliders.forEachIndexed { index, collider ->
			val selected = activeIndex == index
			val shapeSummary = if (!collider.isCapsule) {
				tr("sim.obstacles.circleSummary", String.format(Locale.US, "%.0f", collider.radius))
			} else if (collider.radius == collider.radiusB) {
				tr("sim.obstacles.capsuleSummary", String.format(Locale.US, "%.0f", collider.radius))
			} else {
				tr("sim.obstacles.taperedSummary", String.format(Locale.US, "%.0f", collider.radius), String.format(Locale.US, "%.0f", collider.radiusB))
			}
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.clip(RoundedCornerShape(3.dp))
					.background(if (selected) colors.selection.copy(alpha = 0.35f) else Color.Transparent)
					.clickable {
						viewModel.selectedSimulationId = sim.id
						tool.selectedIndex = if (selected) null else index
					}
					.padding(horizontal = 4.dp, vertical = 2.dp),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					"#${index + 1} ${meshLabel(collider.mesh)}",
					style = caption.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
					color = if (selected) colors.accent else colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				Text(shapeSummary, style = typography.monoSmall, color = colors.textMuted, maxLines = 1)
				CompactIconButton(
					onClick = {
						val next = sim.colliders.filterIndexed { i, _ -> i != index }
						if (tool.selectedIndex == index) tool.selectedIndex = next.indices.lastOrNull()?.let { index.coerceAtMost(it) }
						else if (tool.selectedIndex != null && tool.selectedIndex!! > index) tool.selectedIndex = tool.selectedIndex!! - 1
						commitColliders(next)
					},
					tooltip = tr("sim.remove"),
					enabled = !busy,
					size = 18.dp,
				) {
					IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted)
				}
			}
		}

		val selectedIndex = activeIndex ?: 0
		val selected = sim.colliders.getOrNull(selectedIndex)
		if (selected != null) {
			CapsuleColliderEditor(
				selectedIndex = selectedIndex,
				selected = selected,
				obstacleIds = obstacleIds,
				obstacleMeshes = obstacleMeshes,
				meshLabel = ::meshLabel,
				state = state,
				viewModel = viewModel,
				busy = busy,
				onUpdate = { nextCollider ->
					if (nextCollider != selected) {
						commitColliders(sim.colliders.mapIndexed { i, old -> if (i == selectedIndex) nextCollider else old })
					}
				},
			)
		}
	}

	Spacer(Modifier.height(4.dp))
	PhysicsRowDivider()
	Spacer(Modifier.height(4.dp))

	// ── 2B: ArtMesh Contour Colliders (with Visual Openings & Extensions) ───────
	val meshColliders = state.rigEdits.meshColliders
	val availableArtMeshes = remember(obstacleIds, meshColliders) {
		val existing = meshColliders.mapTo(HashSet()) { it.meshId }
		obstacleIds.filter { it !in existing }
	}
	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		Text(
			tr("sim.obstacles.meshColliderHeader"),
			style = caption.copy(fontWeight = FontWeight.SemiBold),
			color = colors.textMuted,
			modifier = Modifier.weight(1f),
		)
		if (availableArtMeshes.isNotEmpty()) {
			CompactDropdown(
				items = listOf<String?>(null) + availableArtMeshes,
				selectedItem = null,
				onItemSelected = { meshId ->
					if (meshId != null) {
						viewModel.updateMeshCollider(RigMeshCollider(meshId = meshId, friction = 0.2f, margin = 1.0f))
					}
				},
				modifier = Modifier.weight(1f),
				itemLabel = { id -> id?.let(::meshLabel) ?: tr("sim.obstacles.addMeshCollider") },
				enabled = !busy,
				height = 20.dp,
			)
		}
	}

	if (meshColliders.isNotEmpty()) {
		val activeMeshId = viewModel.selectedMeshColliderId?.takeIf { id -> meshColliders.any { it.meshId == id } }
			?: meshColliders.first().meshId
		for (mc in meshColliders) {
			val isSelected = mc.meshId == activeMeshId
			val summary = buildString {
				append(if (mc.inside) tr("sim.obstacles.sideInside") else tr("sim.obstacles.sideOutside"))
				if (mc.openEdges.isNotEmpty()) append(" · ").append(tr("sim.obstacles.openCount", mc.openEdges.size))
			}
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.clip(RoundedCornerShape(3.dp))
					.background(if (isSelected) colors.selection.copy(alpha = 0.35f) else Color.Transparent)
					.clickable { viewModel.selectedMeshColliderId = mc.meshId }
					.padding(horizontal = 4.dp, vertical = 2.dp),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					meshLabel(mc.meshId),
					style = caption.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal),
					color = if (isSelected) colors.accent else colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				Text(summary, style = typography.monoSmall, color = colors.textMuted, maxLines = 1)
				CompactIconButton(
					onClick = { viewModel.removeMeshCollider(mc.meshId) },
					tooltip = tr("sim.remove"),
					enabled = !busy,
					size = 18.dp,
				) {
					IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted)
				}
			}
		}

		val selectedMc = meshColliders.firstOrNull { it.meshId == activeMeshId }
		if (selectedMc != null) {
			ArtMeshColliderEditor(
				mc = selectedMc,
				sim = sim,
				busy = busy,
				onEditOpenings = { activateObstacleSubMode(ObstacleEditSubMode.OPENINGS) },
				onUpdate = viewModel::updateMeshCollider,
			)
		}
	} else {
		Text(tr("sim.obstacles.meshColliderEmpty"), style = caption, color = colors.textMuted)
	}

	// ── 2C: Freehand Polyline Barrier Walls ─────────────────────────────────────
	if (sim.walls.isNotEmpty()) {
		Spacer(Modifier.height(4.dp))
		PhysicsRowDivider()
		Spacer(Modifier.height(4.dp))
		Text(tr("sim.obstacles.wallsHeader"), style = caption.copy(fontWeight = FontWeight.SemiBold), color = colors.textMuted)
		var selectedWallId by remember(sim.id) { mutableStateOf<String?>(null) }
		val activeWallId = selectedWallId?.takeIf { id -> sim.walls.any { it.id == id } } ?: sim.walls.first().id
		for (w in sim.walls) {
			val isSelected = w.id == activeWallId
			val summary = tr("sim.obstacles.wallSegments", w.segmentCount) +
				if (w.openSegments.isNotEmpty()) " · ${tr("sim.obstacles.openCount", w.openSegments.size)}" else ""
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.clip(RoundedCornerShape(3.dp))
					.background(if (isSelected) colors.selection.copy(alpha = 0.35f) else Color.Transparent)
					.clickable { selectedWallId = w.id }
					.padding(horizontal = 4.dp, vertical = 2.dp),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					w.mesh?.let { "${w.id} (${meshLabel(it)})" } ?: w.id,
					style = caption.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal),
					color = if (isSelected) colors.accent else colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				Text(summary, style = typography.monoSmall, color = colors.textMuted, maxLines = 1)
				CompactIconButton(
					onClick = { commitWalls(sim.walls.filterNot { it.id == w.id }) },
					tooltip = tr("sim.remove"),
					enabled = !busy,
					size = 18.dp,
				) {
					IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted)
				}
			}
		}
		val activeWall = sim.walls.firstOrNull { it.id == activeWallId }
		if (activeWall != null) {
			WallColliderEditor(
				wall = activeWall,
				busy = busy,
				onEditOpenings = { activateObstacleSubMode(ObstacleEditSubMode.OPENINGS) },
				onUpdate = { next ->
					commitWalls(sim.walls.map { if (it.id == activeWall.id) next else it })
				},
			)
		}
	}
}

@Composable
private fun CapsuleColliderEditor(
	selectedIndex: Int,
	selected: SimCollider,
	obstacleIds: List<String>,
	obstacleMeshes: List<io.github.psd2live.rig.model.Drawable>,
	meshLabel: (String) -> String,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	busy: Boolean,
	onUpdate: (SimCollider) -> Unit,
) {
	val colors = LocalToolColors.current
	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(4.dp))
			.background(colors.controlHover.copy(alpha = 0.25f))
			.padding(horizontal = 6.dp, vertical = 5.dp),
		verticalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			FieldLabel(tr("sim.obstacles.mesh"), tooltip = tr("sim.obstacles.meshTip"))
			CompactDropdown(
				items = (obstacleIds + selected.mesh).distinct(),
				selectedItem = selected.mesh,
				onItemSelected = { nextMesh ->
					if (nextMesh != selected.mesh) {
						val model = state.previewModel
						val geometry = model?.let { RigCanvasSupport.evaluate(it, viewModel.canvasPose(state)) }
						val rebound = if (geometry != null) {
							SimulationObstacleGeometry.rebindColliderToMesh(selected, nextMesh, geometry)
						} else {
							selected.copy(mesh = nextMesh, a = 0, b = 0)
						}
						onUpdate(rebound)
					}
				},
				modifier = Modifier.weight(1f),
				itemLabel = meshLabel,
				enabled = !busy,
				height = 20.dp,
			)
		}

		// Direct spatial Blocking Side (Keep Outside vs Keep Inside)
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			FieldLabel(tr("sim.obstacles.blockingSide"), width = 52)
			CompactDropdown(
				items = listOf(false, true),
				selectedItem = selected.inside,
				onItemSelected = { inside -> onUpdate(selected.copy(inside = inside)) },
				modifier = Modifier.weight(1f),
				itemLabel = { inside -> tr(if (inside) "sim.obstacles.sideInside" else "sim.obstacles.sideOutside") },
				enabled = !busy,
				height = 20.dp,
			)
		}

		// Perimeter Opening Arc presets + fine control (0 = closed wall)
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.openingArc"), width = 52)
			CompactButton(
				text = tr("sim.obstacles.arcClosed"),
				onClick = { onUpdate(selected.copy(openArcStart = 0f, openArcSweep = 0f)) },
				isPrimary = selected.openArcSweep <= 0.5f,
				enabled = !busy,
				height = 19.dp,
			)
			CompactButton(
				text = tr("sim.obstacles.arcTopOnly"),
				onClick = { onUpdate(selected.copy(openArcStart = 180f, openArcSweep = 180f)) },
				isPrimary = selected.openArcSweep in 175f..185f && selected.openArcStart in 175f..185f,
				enabled = !busy,
				height = 19.dp,
			)
			CompactButton(
				text = tr("sim.obstacles.arcTopOpen"),
				onClick = { onUpdate(selected.copy(openArcStart = 30f, openArcSweep = 120f)) },
				isPrimary = selected.openArcSweep in 115f..125f && selected.openArcStart in 25f..35f,
				enabled = !busy,
				height = 19.dp,
			)
		}
		if (selected.openArcSweep > 0f) {
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				FieldLabel(tr("sim.obstacles.arcStart"), width = 52)
				ObstacleDraftNumber(selected.openArcStart, 0f, 360f, 5.0, Modifier.weight(1f), decimals = 0, enabled = !busy) {
					onUpdate(selected.copy(openArcStart = ((it % 360f) + 360f) % 360f))
				}
				FieldLabel(tr("sim.obstacles.arcSweep"), width = 52)
				ObstacleDraftNumber(selected.openArcSweep, 0f, 360f, 5.0, Modifier.weight(1f), decimals = 0, enabled = !busy) {
					onUpdate(selected.copy(openArcSweep = it.coerceIn(0f, 360f)))
				}
			}
		}

		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.radiusA"), width = 52)
			ObstacleDraftNumber(selected.radius, SimulationObstacleGeometry.MIN_RADIUS, SimulationObstacleGeometry.MAX_RADIUS, 1.0, Modifier.weight(1f), enabled = !busy) { r ->
				onUpdate(if (!selected.isCapsule) selected.copy(radius = r, radiusB = r) else selected.copy(radius = r))
			}
			FieldLabel(tr("sim.obstacles.radiusB"), width = 52)
			ObstacleDraftNumber(selected.radiusB, SimulationObstacleGeometry.MIN_RADIUS, SimulationObstacleGeometry.MAX_RADIUS, 1.0, Modifier.weight(1f), enabled = !busy) { r ->
				onUpdate(if (!selected.isCapsule) selected.copy(radius = r, radiusB = r) else selected.copy(radiusB = r))
			}
		}

		SliderRow("cap_fric_$selectedIndex", tr("sim.obstacles.friction"), tr("sim.obstacles.frictionTip"), selected.friction, 0f..1f, !busy) {
			onUpdate(selected.copy(friction = it))
		}
		SliderRow("cap_stiff_$selectedIndex", tr("sim.obstacles.stiffness"), tr("sim.obstacles.stiffnessTip"), selected.stiffness, 0.05f..1f, !busy) {
			onUpdate(selected.copy(stiffness = it.coerceIn(0.05f, 1f)))
		}
		SliderRow("cap_bounce_$selectedIndex", tr("sim.obstacles.restitution"), tr("sim.obstacles.restitutionTip"), selected.restitution, 0f..1f, !busy) {
			onUpdate(selected.copy(restitution = it))
		}

		val hasOffsets = selected.offsetAX != 0f || selected.offsetAY != 0f || selected.offsetBX != 0f || selected.offsetBY != 0f
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.offsetA"), width = 52)
			ObstacleDraftNumber(selected.offsetAX, -1000f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(selected.copy(offsetAX = it)) }
			ObstacleDraftNumber(selected.offsetAY, -1000f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(selected.copy(offsetAY = it)) }
			if (hasOffsets) {
				CompactIconButton(
					onClick = { onUpdate(selected.copy(offsetAX = 0f, offsetAY = 0f, offsetBX = 0f, offsetBY = 0f)) },
					tooltip = tr("sim.obstacles.resetOffsets"),
					enabled = !busy,
					size = 18.dp,
				) {
					IconReset(Modifier.size(10.dp), colors.textMuted)
				}
			}
		}
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.offsetB"), width = 52)
			ObstacleDraftNumber(selected.offsetBX, -1000f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(selected.copy(offsetBX = it)) }
			ObstacleDraftNumber(selected.offsetBY, -1000f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(selected.copy(offsetBY = it)) }
		}

		val vertexCount = obstacleMeshes.firstOrNull { it.id.raw == selected.mesh }?.mesh?.vertexCount ?: 0
		if (vertexCount > 0) {
			val maxIdx = (vertexCount - 1).toFloat()
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				FieldLabel(tr("sim.obstacles.vertexA"), width = 52)
				ObstacleDraftNumber(selected.a.toFloat(), 0f, maxIdx, 1.0, Modifier.weight(1f), decimals = 0, enabled = !busy) { v ->
					onUpdate(selected.copy(a = v.toInt().coerceIn(0, vertexCount - 1)))
				}
				FieldLabel(tr("sim.obstacles.vertexB"), width = 52)
				ObstacleDraftNumber(selected.b.toFloat(), 0f, maxIdx, 1.0, Modifier.weight(1f), decimals = 0, enabled = !busy) { v ->
					onUpdate(selected.copy(b = v.toInt().coerceIn(0, vertexCount - 1)))
				}
			}
		}
	}
}

@Composable
private fun ArtMeshColliderEditor(
	mc: RigMeshCollider,
	sim: RigSimEdit,
	busy: Boolean,
	onEditOpenings: () -> Unit,
	onUpdate: (RigMeshCollider) -> Unit,
) {
	val colors = LocalToolColors.current
	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(4.dp))
			.background(colors.controlHover.copy(alpha = 0.25f))
			.padding(horizontal = 6.dp, vertical = 5.dp),
		verticalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			FieldLabel(tr("sim.obstacles.blockingSide"), width = 52)
			CompactDropdown(
				items = listOf(false, true),
				selectedItem = mc.inside,
				onItemSelected = { inside -> onUpdate(mc.copy(inside = inside)) },
				modifier = Modifier.weight(1f),
				itemLabel = { inside -> tr(if (inside) "sim.obstacles.sideInside" else "sim.obstacles.sideOutside") },
				enabled = !busy,
				height = 20.dp,
			)
		}

		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			CompactButton(
				text = tr("sim.obstacles.editOpenings"),
				onClick = onEditOpenings,
				modifier = Modifier.weight(1f),
				enabled = !busy,
				height = 20.dp,
			)
			if (mc.openEdges.isNotEmpty()) {
				CompactButton(
					text = tr("sim.obstacles.closeAllOpenings"),
					onClick = { onUpdate(mc.copy(openEdges = emptyList())) },
					enabled = !busy,
					height = 20.dp,
				)
			}
		}

		val onlyThisSim = mc.simIds.size == 1 && mc.simIds.first() == sim.id
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			FieldLabel(tr("sim.obstacles.scope"), width = 52)
			CompactDropdown(
				items = listOf(false, true),
				selectedItem = onlyThisSim,
				onItemSelected = { scoped -> onUpdate(mc.copy(simIds = if (scoped) listOf(sim.id) else emptyList())) },
				modifier = Modifier.weight(1f),
				itemLabel = { scoped -> if (scoped) tr("sim.obstacles.scopeCurrent", sim.name) else tr("sim.obstacles.scopeAll") },
				enabled = !busy,
				height = 20.dp,
			)
		}

		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.margin"), width = 52)
			ObstacleDraftNumber(mc.margin, 0f, 120f, 0.5, Modifier.weight(1f), enabled = !busy) { onUpdate(mc.copy(margin = it.coerceAtLeast(0f))) }
		}

		SliderRow("mc_fric_${mc.meshId}", tr("sim.obstacles.friction"), tr("sim.obstacles.frictionTip"), mc.friction, 0f..1f, !busy) {
			onUpdate(mc.copy(friction = it))
		}
		SliderRow("mc_stiff_${mc.meshId}", tr("sim.obstacles.stiffness"), tr("sim.obstacles.stiffnessTip"), mc.stiffness, 0.05f..1f, !busy) {
			onUpdate(mc.copy(stiffness = it.coerceIn(0.05f, 1f)))
		}
		SliderRow("mc_bounce_${mc.meshId}", tr("sim.obstacles.restitution"), tr("sim.obstacles.restitutionTip"), mc.restitution, 0f..1f, !busy) {
			onUpdate(mc.copy(restitution = it))
		}

		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.extendTop"), width = 52)
			ObstacleDraftNumber(mc.extendTop, 0f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(mc.copy(extendTop = it.coerceAtLeast(0f))) }
			FieldLabel(tr("sim.obstacles.extendBottom"), width = 52)
			ObstacleDraftNumber(mc.extendBottom, 0f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(mc.copy(extendBottom = it.coerceAtLeast(0f))) }
		}
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.extendLeft"), width = 52)
			ObstacleDraftNumber(mc.extendLeft, 0f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(mc.copy(extendLeft = it.coerceAtLeast(0f))) }
			FieldLabel(tr("sim.obstacles.extendRight"), width = 52)
			ObstacleDraftNumber(mc.extendRight, 0f, 1000f, 2.0, Modifier.weight(1f), enabled = !busy) { onUpdate(mc.copy(extendRight = it.coerceAtLeast(0f))) }
		}
	}
}

@Composable
private fun WallColliderEditor(
	wall: SimWallCollider,
	busy: Boolean,
	onEditOpenings: () -> Unit,
	onUpdate: (SimWallCollider) -> Unit,
) {
	val colors = LocalToolColors.current
	Column(
		modifier = Modifier
			.fillMaxWidth()
			.clip(RoundedCornerShape(4.dp))
			.background(colors.controlHover.copy(alpha = 0.25f))
			.padding(horizontal = 6.dp, vertical = 5.dp),
		verticalArrangement = Arrangement.spacedBy(4.dp),
	) {
		Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
			CompactCheckbox(
				checked = wall.twoSided,
				onCheckedChange = { onUpdate(wall.copy(twoSided = it)) },
				label = tr("sim.obstacles.wallTwoSided"),
				enabled = !busy,
			)
			if (!wall.twoSided) {
				CompactButton(
					text = tr("sim.obstacles.wallFlipNormal"),
					onClick = { onUpdate(wall.copy(flipNormal = !wall.flipNormal)) },
					enabled = !busy,
					height = 20.dp,
				)
			}
		}
		Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
			CompactButton(
				text = tr("sim.obstacles.editOpenings"),
				onClick = onEditOpenings,
				modifier = Modifier.weight(1f),
				enabled = !busy,
				height = 20.dp,
			)
			if (wall.openSegments.isNotEmpty()) {
				CompactButton(
					text = tr("sim.obstacles.closeAllOpenings"),
					onClick = { onUpdate(wall.copy(openSegments = emptyList())) },
					enabled = !busy,
					height = 20.dp,
				)
			}
		}
		SliderRow("wall_fric_${wall.id}", tr("sim.obstacles.friction"), tr("sim.obstacles.frictionTip"), wall.friction, 0f..1f, !busy) {
			onUpdate(wall.copy(friction = it))
		}
		SliderRow("wall_stiff_${wall.id}", tr("sim.obstacles.stiffness"), tr("sim.obstacles.stiffnessTip"), wall.stiffness, 0.05f..1f, !busy) {
			onUpdate(wall.copy(stiffness = it.coerceIn(0.05f, 1f)))
		}
		SliderRow("wall_bounce_${wall.id}", tr("sim.obstacles.restitution"), tr("sim.obstacles.restitutionTip"), wall.restitution, 0f..1f, !busy) {
			onUpdate(wall.copy(restitution = it))
		}
	}
}

@Composable
private fun SliderRow(
	key: String,
	label: String,
	tooltip: String,
	value: Float,
	range: ClosedFloatingPointRange<Float>,
	enabled: Boolean,
	onCommit: (Float) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var draft by remember(key, value) { mutableStateOf(value) }
	Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
		FieldLabel(label, width = 52, tooltip = tooltip)
		CompactSlider(
			value = draft,
			onValueChange = { draft = (it * 100f).toInt() / 100f },
			onValueChangeFinished = { if (draft != value) onCommit(draft) },
			modifier = Modifier.weight(1f),
			enabled = enabled,
			valueRange = range,
		)
		Text(String.format(Locale.US, "%.2f", draft), style = typography.monoSmall, color = colors.textPrimary)
	}
}

@Composable
private fun ObstacleDraftNumber(
	value: Float,
	min: Float,
	max: Float,
	step: Double,
	modifier: Modifier = Modifier,
	decimals: Int = 1,
	enabled: Boolean = true,
	onCommit: (Float) -> Unit,
) {
	var draft by remember(value) { mutableStateOf(value) }
	CompactNumberSpinner(
		value = draft.toDouble(),
		onValueChange = { draft = it.toFloat() },
		modifier = modifier,
		min = min.toDouble(),
		max = max.toDouble(),
		step = step,
		decimals = decimals,
		enabled = enabled,
		height = 20.dp,
		onEditEnd = { if (draft != value) onCommit(draft) },
	)
}
