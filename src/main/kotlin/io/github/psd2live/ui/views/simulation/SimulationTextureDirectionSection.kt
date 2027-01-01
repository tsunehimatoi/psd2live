/**
 * Simulation panel section for painting, filling, clearing, and inspecting per-mesh cloth texture grain directions.
 */
package io.github.psd2live.ui.views.simulation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.sim.SimMeshTextureDirections
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.simulation.SimulationTextureDirectionGeometry
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.serialization.json.JsonArray
import io.github.psd2live.rig.model.PuppetModel

/**
 * Simulation panel section for painted cloth texture directions ([RigSimEdit.textureDirections]):
 * activates the canvas grain brush, shows per-mesh painted triangle counts and topology match status,
 * and offers quick uniform horizontal/vertical fill and clear actions via `simulation_put`.
 */
@Composable
internal fun SimulationTextureDirectionSection(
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
	val tool = editor.simTextureDirectionTool
	val paintingOnCanvas = state.activeCanvas.mode == CanvasMode.EDIT &&
		editor.tool == CanvasTool.SIM_TEXTURE_DIRECTION &&
		(viewModel.selectedSimulationId == null || viewModel.selectedSimulationId == sim.id)

	if (sim.kind != SimKind.CLOTH) {
		Text(tr("sim.textureDir.clothOnly"), style = caption, color = colors.textMuted)
		if (sim.textureDirections.isNotEmpty()) {
			CompactButton(
				text = tr("sim.textureDir.clearAll"),
				onClick = { viewModel.putSimulationTextureDirections(sim.id, JsonArray(emptyList())) },
				modifier = Modifier.fillMaxWidth(),
				enabled = !busy,
				height = 22.dp,
			)
		}
		return
	}

	Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr(if (paintingOnCanvas) "sim.textureDir.paintingOnCanvas" else "sim.textureDir.paintOnCanvas"),
			onClick = { viewModel.beginSimulationTextureDirectionEdit(sim.id) },
			modifier = Modifier.weight(1f),
			enabled = !busy,
			isPrimary = paintingOnCanvas,
			height = 22.dp,
		)
		CompactButton(
			text = tr("sim.textureDir.clearAll"),
			onClick = { viewModel.putSimulationTextureDirections(sim.id, JsonArray(emptyList())) },
			modifier = Modifier.weight(1f),
			enabled = !busy && sim.textureDirections.isNotEmpty(),
			height = 22.dp,
		)
	}

	Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
		CompactButton(
			text = tr("sim.textureDir.fillHorizontal"),
			onClick = {
				viewModel.selectedSimulationId = sim.id
				tool.fillUniform(1f, 0f)
			},
			modifier = Modifier.weight(1f),
			enabled = !busy,
			height = 20.dp,
		)
		CompactButton(
			text = tr("sim.textureDir.fillVertical"),
			onClick = {
				viewModel.selectedSimulationId = sim.id
				tool.fillUniform(0f, 1f)
			},
			modifier = Modifier.weight(1f),
			enabled = !busy,
			height = 20.dp,
		)
	}

	val savedByMesh = sim.textureDirections.associateBy { it.mesh }
	for (meshId in sim.targets) {
		val drawable = puppet.drawables.firstOrNull { it.id.raw == meshId }
		val mesh = drawable?.mesh
		val totalTris = (mesh?.indices?.size ?: 0) / 3
		val saved = savedByMesh[meshId]
		val valid = saved == null || (mesh != null && SimulationTextureDirectionGeometry.topologyMatches(saved, mesh))
		val paintedCount = saved?.triangles?.size ?: 0
		val statusText = when {
			saved == null -> tr("sim.textureDir.autoFallback")
			!valid -> tr("sim.textureDir.topologyChanged")
			else -> tr("sim.textureDir.paintedCount", paintedCount, totalTris)
		}
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				drawable?.name ?: meshId,
				style = caption,
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			Text(
				statusText,
				style = caption,
				color = when {
					!valid -> colors.warning
					paintedCount > 0 -> colors.accent
					else -> colors.textMuted
				},
				maxLines = 1,
			)
			if (saved != null && mesh != null) {
				CompactIconButton(
					onClick = {
						val clearPatch = SimulationTextureDirectionGeometry.encodePatch(
							listOf(SimMeshTextureDirections(meshId, SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(mesh)), emptyList())),
						)
						viewModel.putSimulationTextureDirections(sim.id, clearPatch)
					},
					tooltip = tr("sim.remove"),
					enabled = !busy,
					size = 18.dp,
				) {
					IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted)
				}
			}
		}
	}
}
