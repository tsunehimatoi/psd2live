package io.github.psd2live.ui.views.simulation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.physics.FieldLabel
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import java.util.Locale

/**
 * Simulation panel section for capsule obstacles ([RigSimEdit.colliders]):
 * activates the canvas obstacle tool, adds/removes obstacles via `simulation_put`, and syncs selection and
 * numeric properties (bound mesh, radius A/B, friction, vertex A/B) with the canvas handles.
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
	val editingOnCanvas = state.activeCanvas.mode == CanvasMode.EDIT &&
		editor.tool == CanvasTool.SIM_OBSTACLE &&
		(viewModel.selectedSimulationId == null || viewModel.selectedSimulationId == sim.id)

	val obstacleMeshes = remember(puppet, sim.targets) {
		puppet.drawables.filter { it.id.raw !in sim.targets && (it.mesh?.vertexCount ?: 0) > 0 }
	}
	val obstacleIds = remember(obstacleMeshes) { obstacleMeshes.map { it.id.raw } }
	fun meshLabel(id: String): String = obstacleMeshes.firstOrNull { it.id.raw == id }?.name ?: id

	fun commitColliders(next: List<SimCollider>) {
		if (next != sim.colliders) viewModel.putSimulationObstacles(sim.id, next)
	}

	Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr(if (editingOnCanvas) "sim.obstacles.editingOnCanvas" else "sim.obstacles.editOnCanvas"),
			onClick = { viewModel.beginSimulationObstacleEdit(sim.id) },
			modifier = Modifier.weight(1f),
			enabled = !busy,
			isPrimary = editingOnCanvas,
			height = 22.dp,
		)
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
						} else {
							SimCollider(meshId, 0, 0, tool.defaultRadius)
						}
						val next = sim.colliders + created
						tool.selectedIndex = next.lastIndex
						commitColliders(next)
						viewModel.beginSimulationObstacleEdit(sim.id)
					}
				},
				modifier = Modifier.weight(1f),
				itemLabel = { id -> id?.let(::meshLabel) ?: tr("sim.obstacles.add") },
				enabled = !busy,
				height = 22.dp,
			)
		}
	}

	if (sim.colliders.isEmpty()) {
		Text(tr("sim.obstacles.empty"), style = caption, color = colors.textMuted)
		return
	}

	val activeIndex = tool.selectedIndex?.takeIf { it in sim.colliders.indices }
	sim.colliders.forEachIndexed { index, collider ->
		val selected = activeIndex == index
		val shapeSummary = if (collider.a == collider.b) {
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
	val selected = sim.colliders.getOrNull(selectedIndex) ?: return
	fun updateSelected(nextCollider: SimCollider) {
		if (nextCollider == selected) return
		commitColliders(sim.colliders.mapIndexed { i, old -> if (i == selectedIndex) nextCollider else old })
	}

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
						updateSelected(rebound)
					}
				},
				modifier = Modifier.weight(1f),
				itemLabel = ::meshLabel,
				enabled = !busy,
				height = 20.dp,
			)
		}

		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			FieldLabel(tr("sim.obstacles.mode"), width = 52, tooltip = tr("sim.obstacles.modeTip"))
			CompactDropdown(
				items = io.github.psd2live.algorithms.simulation.SimColliderMode.entries,
				selectedItem = selected.mode,
				onItemSelected = { nextMode -> updateSelected(selected.copy(mode = nextMode)) },
				modifier = Modifier.weight(1f),
				itemLabel = { m ->
					when (m) {
						io.github.psd2live.algorithms.simulation.SimColliderMode.EXCLUDE -> tr("sim.obstacles.mode.exclude")
						io.github.psd2live.algorithms.simulation.SimColliderMode.SIDE_ENVELOPE -> tr("sim.obstacles.mode.sideEnvelope")
						io.github.psd2live.algorithms.simulation.SimColliderMode.ONE_WAY_FLOOR -> tr("sim.obstacles.mode.oneWayFloor")
					}
				},
				enabled = !busy,
				height = 20.dp,
			)
		}

		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
			FieldLabel(tr("sim.obstacles.radiusA"), width = 52)
			ObstacleDraftNumber(
				value = selected.radius,
				min = SimulationObstacleGeometry.MIN_RADIUS,
				max = SimulationObstacleGeometry.MAX_RADIUS,
				step = 1.0,
				modifier = Modifier.weight(1f),
				enabled = !busy,
			) { r ->
				updateSelected(if (selected.a == selected.b) selected.copy(radius = r, radiusB = r) else selected.copy(radius = r))
			}
			FieldLabel(tr("sim.obstacles.radiusB"), width = 52)
			ObstacleDraftNumber(
				value = selected.radiusB,
				min = SimulationObstacleGeometry.MIN_RADIUS,
				max = SimulationObstacleGeometry.MAX_RADIUS,
				step = 1.0,
				modifier = Modifier.weight(1f),
				enabled = !busy,
			) { r ->
				updateSelected(if (selected.a == selected.b) selected.copy(radius = r, radiusB = r) else selected.copy(radiusB = r))
			}
		}

		var frictionDraft by remember(selectedIndex, selected.friction) { mutableStateOf(selected.friction) }
		Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
			FieldLabel(tr("sim.obstacles.friction"), width = 52, tooltip = tr("sim.obstacles.frictionTip"))
			CompactSlider(
				value = frictionDraft,
				onValueChange = { frictionDraft = (it * 100f).toInt() / 100f },
				onValueChangeFinished = { if (frictionDraft != selected.friction) updateSelected(selected.copy(friction = frictionDraft)) },
				modifier = Modifier.weight(1f),
				enabled = !busy,
				valueRange = 0f..1f,
			)
			Text(String.format(Locale.US, "%.2f", frictionDraft), style = typography.monoSmall, color = colors.textPrimary)
		}

		val vertexCount = obstacleMeshes.firstOrNull { it.id.raw == selected.mesh }?.mesh?.vertexCount ?: 0
		if (vertexCount > 0) {
			val maxIdx = (vertexCount - 1).toFloat()
			Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
				FieldLabel(tr("sim.obstacles.vertexA"), width = 52)
				ObstacleDraftNumber(
					value = selected.a.toFloat(),
					min = 0f,
					max = maxIdx,
					step = 1.0,
					decimals = 0,
					modifier = Modifier.weight(1f),
					enabled = !busy,
				) { v -> updateSelected(selected.copy(a = v.toInt().coerceIn(0, vertexCount - 1))) }
				FieldLabel(tr("sim.obstacles.vertexB"), width = 52)
				ObstacleDraftNumber(
					value = selected.b.toFloat(),
					min = 0f,
					max = maxIdx,
					step = 1.0,
					decimals = 0,
					modifier = Modifier.weight(1f),
					enabled = !busy,
				) { v -> updateSelected(selected.copy(b = v.toInt().coerceIn(0, vertexCount - 1))) }
			}
		}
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
