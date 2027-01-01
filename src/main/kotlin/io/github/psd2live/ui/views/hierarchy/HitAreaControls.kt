/**
 * Inspector rows and hierarchy menu rows for managing mesh hit areas,
 * touch policies, mesh colliders, and dynamic surfaces.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconMouse
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.rig.model.Drawable

/** What the inspector's hit area list offers: no area, one of the document's, a new one, or the Head and Body presets. */
private sealed interface HitAreaChoice {
	data object None : HitAreaChoice
	data class Area(val id: String, val label: String) : HitAreaChoice
	data object New : HitAreaChoice
	data object Preset : HitAreaChoice
}

/** The inspector rows of a mesh's hit area: the area it is in, if any, and that area's name and ID. */
@Composable
internal fun HitAreaInspectorRows(drawable: Drawable, state: PSD2LiveState, viewModel: PSD2LiveViewModel) {
	if (drawable.mesh == null) return
	val areas = state.rigEdits.hitAreas
	val meshId = drawable.id.raw
	val current = areas.firstOrNull { meshId in it.meshes }
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	val puppet = state.previewModel?.rig?.puppet
	val present = remember(puppet) { puppet?.drawables?.mapTo(HashSet()) { it.id.raw } }
	InspectorFormRow(label = tr("inspector.hitArea")) {
		val choices = buildList {
			add(HitAreaChoice.None)
			areas.forEach { area ->
				val gone = if (present == null) 0 else area.meshes.count { it !in present }
				add(HitAreaChoice.Area(area.id, "${area.name} (${area.id})" + if (gone > 0) " · " + tr("hitArea.missingCount", gone) else ""))
			}
			add(HitAreaChoice.New)
			if (areas.isEmpty()) add(HitAreaChoice.Preset)
		}
		CompactDropdown(
			items = choices,
			selectedItem = choices.firstOrNull { it is HitAreaChoice.Area && it.id == current?.id } ?: HitAreaChoice.None,
			onItemSelected = { choice ->
				when (choice) {
					HitAreaChoice.None -> viewModel.assignMeshHitArea(meshId, null)
					is HitAreaChoice.Area -> viewModel.assignMeshHitArea(meshId, choice.id)
					HitAreaChoice.New -> viewModel.createHitArea(listOf(meshId))
					HitAreaChoice.Preset -> viewModel.presetHitAreas()
				}
			},
			itemLabel = { choice ->
				when (choice) {
					HitAreaChoice.None -> tr("inspector.none")
					is HitAreaChoice.Area -> choice.label
					HitAreaChoice.New -> tr("hitArea.new")
					HitAreaChoice.Preset -> tr("hitArea.preset")
				}
			},
			enabled = editable,
			modifier = Modifier.fillMaxWidth(),
			height = 23.dp,
		)
	}
	if (current != null) {
		// Typed into locally and committed when the field is left or Enter ends the edit, so one rename is one history edit.
		var name by remember(current.id, current.name) { mutableStateOf(current.name) }
		InspectorFormRow(label = tr("inspector.hitAreaName")) {
			CompactTextField(
				value = name,
				onValueChange = { name = it },
				onEditEnd = { viewModel.renameHitArea(current.id, name) },
				enabled = editable,
				modifier = Modifier.fillMaxWidth(),
				height = 23.dp,
			)
		}
		var id by remember(current.id) { mutableStateOf(current.id) }
		InspectorFormRow(label = tr("inspector.hitAreaId")) {
			CompactTextField(
				value = id,
				onValueChange = { id = it },
				onEditEnd = { viewModel.changeHitAreaId(current.id, id) },
				enabled = editable,
				isMono = true,
				modifier = Modifier.fillMaxWidth(),
				height = 23.dp,
			)
		}
		// Meshes the area still names that the rig no longer has: export leaves them out and reports them.
		val missing = present?.let { ids -> current.meshes.filterNot(ids::contains) }.orEmpty()
		if (missing.isNotEmpty()) InspectorFormRow(label = tr("inspector.hitAreaMissing")) {
			InspectorHint(missing.joinToString(", "), warning = true)
		}
		InspectorHint(tr("hitArea.rule"))
	}
	// Touch policy override (PASSTHROUGH / INTERACTIVE / OCCLUDER)
	val touchPolicies = state.rigEdits.touchPolicies
	val currentPolicy = touchPolicies[meshId]
	InspectorFormRow(label = tr("inspector.touchPolicy")) {
		val policyChoices = listOf<Int?>(null, 0, 1, 2)
		CompactDropdown(
			items = policyChoices,
			selectedItem = currentPolicy,
			onItemSelected = { viewModel.setMeshTouchPolicy(meshId, it) },
			itemLabel = { p ->
				when (p) {
					null -> tr("touchPolicy.auto")
					0 -> tr("touchPolicy.passthrough")
					1 -> tr("touchPolicy.interactive")
					else -> tr("touchPolicy.occluder")
				}
			},
			enabled = editable,
			modifier = Modifier.fillMaxWidth(),
			height = 23.dp,
		)
	}
	// ArtMesh CCD cloth collider quick toggle (full properties live in Simulation -> Obstacles)
	val meshCollider = state.rigEdits.meshColliders.firstOrNull { it.meshId == meshId }
	InspectorFormRow(label = tr("inspector.meshCollider")) {
		io.github.psd2live.ui.components.CompactCheckbox(
			checked = meshCollider != null,
			onCheckedChange = { viewModel.toggleMeshCollider(meshId, it) },
			label = tr("inspector.meshColliderEnable"),
			enabled = editable,
		)
	}
	if (meshCollider != null) {
		InspectorFormRow(label = "") {
			io.github.psd2live.ui.components.CompactButton(
				text = tr("inspector.meshColliderConfigure"),
				onClick = { viewModel.openSimulationCollider(meshId) },
				enabled = editable,
				modifier = Modifier.fillMaxWidth(),
				height = 22.dp,
			)
		}
	}
	// Embedded dynamic surface (live video / screen / UI texture with 4-corner UV calibration)
	val surface = state.rigEdits.dynamicSurfaces.firstOrNull { it.meshId == meshId }
	InspectorFormRow(label = tr("inspector.dynamicSurface")) {
		io.github.psd2live.ui.components.CompactCheckbox(
			checked = surface != null,
			onCheckedChange = { viewModel.toggleDynamicSurface(meshId, it) },
			label = tr("inspector.dynamicSurfaceEnable"),
			enabled = editable,
		)
	}
	if (surface != null) {
		var surfId by remember(surface.meshId, surface.id) { mutableStateOf(surface.id) }
		InspectorFormRow(label = tr("inspector.dynamicSurfaceId")) {
			CompactTextField(
				value = surfId,
				onValueChange = { surfId = it },
				onEditEnd = {
					val trimmed = surfId.trim()
					if (trimmed.isNotEmpty() && trimmed != surface.id) {
						viewModel.updateDynamicSurface(surface.copy(id = trimmed))
					}
				},
				enabled = editable,
				isMono = true,
				modifier = Modifier.fillMaxWidth(),
				height = 22.dp,
			)
		}
	}
}

/**
 * The hierarchy's ArtMesh menu rows for hit areas: each area as a toggle of this mesh, then a new area of it, and the
 * Head and Body presets while the document has no area. Added through [add] as [ArtMeshMenu]'s other rows are.
 */
internal fun hitAreaMenuRows(
	drawable: Drawable,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	editable: Boolean,
	close: () -> Unit,
	includeDocumentPreset: Boolean = true,
	add: (highlight: Boolean, content: @Composable () -> Unit) -> Unit,
) {
	val meshId = drawable.id.raw
	val areas = state.rigEdits.hitAreas
	for (area in areas) {
		val member = meshId in area.meshes
		add(editable) {
			FloatingMenuRow(tr("hitArea.menuArea", area.name), { close(); viewModel.toggleMeshHitArea(meshId, area.id) },
				selected = member, enabled = editable, trailing = area.id, icon = { IconMouse(member, Modifier.size(12.dp), it) })
		}
	}
	add(editable) {
		FloatingMenuRow(tr("hitArea.menuNew"), { close(); viewModel.createHitArea(listOf(meshId)) }, enabled = editable,
			icon = { IconAdd(Modifier.size(12.dp), it) })
	}
	if (includeDocumentPreset && areas.isEmpty()) add(editable) {
		FloatingMenuRow(tr("hitArea.preset"), { close(); viewModel.presetHitAreas() }, enabled = editable,
			icon = { IconMouse(false, Modifier.size(12.dp), it) })
	}
}
