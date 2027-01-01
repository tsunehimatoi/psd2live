package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.core.SwingCatalog
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.DrawOrderEditorPanel
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconDeformPath
import io.github.psd2live.ui.components.IconDrawOrder
import io.github.psd2live.ui.components.IconEye
import io.github.psd2live.ui.components.IconMeshWireframe
import io.github.psd2live.ui.components.IconMouse
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconSelectionBounds
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.copySheets
import io.github.psd2live.ui.components.cutScissors
import io.github.psd2live.ui.components.pasteBoard
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceConversion
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.referenceConversion
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.views.texture.FloatingMenuAction
import io.github.psd2live.ui.views.texture.FloatingMenuActionStrip
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.FloatingMenuSubmenuRow
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import io.github.psd2live.ui.views.tooloptions.MenuCascade
import io.github.psd2live.ui.views.tooloptions.MenuSecondLevel
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToInt

private val ART_MESH_MENU_WIDTH = 256.dp
private val ART_MESH_SUBMENU_WIDTH = 236.dp

/** Project-wide raster/HD layer sets exposed in the top Tools menu instead of per-layer context menus. */
internal data class ProjectAdaptiveHdScope(
	val rasterIds: List<String>,
	val recommendedIds: List<String>,
	val activeHdIds: Set<String>,
) {
	val hasAnyAction: Boolean
		get() = rasterIds.size > 1 || recommendedIds.isNotEmpty() || activeHdIds.isNotEmpty()
}

internal fun projectAdaptiveHdScope(state: PSD2LiveState): ProjectAdaptiveHdScope {
	val rasterIds = state.previewModel?.analysis?.source?.layers.orEmpty().map { it.id.raw }.filter { id ->
		id !in state.layout.referenceLayerIds &&
			state.assetOfLayer(id)?.let { it.kind == AssetKind.VECTOR || it.hdOriginal != null } != true
	}
	val recommendedIds = (rasterIds + state.layout.hdReports.keys.filter { id ->
		id !in state.layout.referenceLayerIds &&
			state.layout.hdReports[id]?.get("status") == JsonPrimitive("preview")
	}).distinct()
	val activeHdIds = state.layerAssetIds.filter { (_, assetId) ->
		state.assets.asset(assetId)?.hdOriginal != null
	}.keys
	return ProjectAdaptiveHdScope(
		rasterIds = rasterIds,
		recommendedIds = recommendedIds,
		activeHdIds = activeHdIds,
	)
}

/** Depth split requires selecting at least two mesh objects (source + middle layer(s)). */
internal fun shouldShowDepthSplitInArtMeshMenu(middleIds: List<String>, hasMesh: Boolean): Boolean =
	hasMesh && middleIds.isNotEmpty()

/** SVG paint order only applies when the layer's asset is a vector SVG or carries an SVG HD candidate. */
internal fun shouldShowSvgOrderInArtMeshMenu(isVectorAsset: Boolean, hasHdCandidateSvg: Boolean): Boolean =
	isVectorAsset || hasHdCandidateSvg

/** Mesh split check only shows when the drawable has a mesh and mesh splitting is available. */
internal fun shouldShowMeshSplitInArtMeshMenu(hasMesh: Boolean, canCheckMeshSplits: Boolean): Boolean =
	hasMesh && canCheckMeshSplits

/** Reference conversion only shows when the layer is actually eligible to convert. */
internal fun shouldShowReferenceConversionInArtMeshMenu(conversion: ReferenceConversion): Boolean =
	conversion.enabled

private fun shortcutTooltip(label: String, shortcut: String?): String =
	if (shortcut.isNullOrBlank()) label else "$label ($shortcut)"

private typealias MenuEntry = Triple<Boolean, Boolean, @Composable () -> Unit>

/**
 * The hierarchy's ArtMesh context menu: a Windows-11-style quick-action strip across the top for universal edit/view
 * actions, followed by compact, strictly contextual rows and second-level submenus.
 */
@Composable
internal fun ArtMeshMenu(
	drawable: Drawable,
	layerId: String?,
	parentId: String?,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	close: () -> Unit,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
	/** How many layers the hierarchy has selected; the rows below still act on this row's layer only. */
	selectionCount: Int = 1,
	onOpenMaskPopover: (() -> Unit)? = null,
) {
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	var openSubmenu by remember { mutableStateOf<String?>(null) }
	val order = if (layerId != null) state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder) else drawable.drawOrder
	val overridden = layerId != null && (layerId in state.drawOrderOverrides || drawable.id.raw in state.drawOrderOverrides)

	val self = "mesh:${drawable.id.raw}"
	val selection = viewModel.selectedObjectTargets()
	val copyCutTargets = if (self in selection) selection else listOf(self)
	val canPaste = editable && viewModel.hasObjectClipboard()

	val mainRows = mutableListOf<MenuEntry>()
	val submenuAtRow = HashMap<Int, String>()
	fun addMain(highlight: Boolean = true, danger: Boolean = false, submenuId: String? = null, content: @Composable () -> Unit) {
		val idx = mainRows.size
		if (submenuId != null) submenuAtRow[idx] = submenuId
		mainRows += Triple(highlight, danger, content)
	}

	val addSubmenuRows = mutableListOf<MenuEntry>()
	val maskSubmenuRows = mutableListOf<MenuEntry>()
	val hitAreaSubmenuRows = mutableListOf<MenuEntry>()
	val textureSubmenuRows = mutableListOf<MenuEntry>()

	addMain(false) { FloatingMenuSection(drawable.name) }
	if (selectionCount > 1) addMain(false) { FloatingMenuSection(tr("canvas.hierarchy.menuScopeSingle", selectionCount)) }

	val topActions = if (layerId != null) {
		val visible = state.isLayerVisible(layerId)
		listOf(
			FloatingMenuAction(
				label = tr("objectOps.cut"),
				tooltip = shortcutTooltip(tr("objectOps.cut"), state.keymap.labelFor(ShortcutAction.CUT)),
				enabled = editable,
				icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { cutScissors() } },
				onClick = { close(); viewModel.cutObjects(copyCutTargets) },
			),
			FloatingMenuAction(
				label = tr("objectOps.copy"),
				tooltip = shortcutTooltip(tr("objectOps.copy"), state.keymap.labelFor(ShortcutAction.COPY)),
				enabled = true,
				icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { copySheets() } },
				onClick = { close(); viewModel.copyObjects(copyCutTargets) },
			),
			FloatingMenuAction(
				label = tr("objectOps.paste"),
				tooltip = shortcutTooltip(tr("objectOps.paste"), state.keymap.labelFor(ShortcutAction.PASTE)),
				enabled = canPaste,
				icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { pasteBoard() } },
				onClick = { close(); viewModel.pasteObjects() },
			),
			FloatingMenuAction(
				label = tr(if (visible) "canvas.hierarchy.action.hide" else "canvas.hierarchy.action.show"),
				tooltip = tr(if (visible) "canvas.hierarchy.hideLayer" else "canvas.hierarchy.showLayer"),
				enabled = true,
				active = !visible,
				icon = { tint -> IconEye(visible, Modifier.size(13.dp), tint) },
				onClick = { close(); viewModel.toggleLayerVisibility(layerId) },
			),
			FloatingMenuAction(
				label = tr("canvas.hierarchy.action.delete"),
				tooltip = tr("canvas.hierarchy.deleteLayer"),
				enabled = editable,
				danger = true,
				icon = { tint -> IconTrash(Modifier.size(13.dp), tint) },
				onClick = { close(); viewModel.deleteLayer(layerId) },
			),
		)
	} else {
		emptyList()
	}

	if (layerId != null) {
		// Solo toggle
		val isolated = state.isolatedLayerId == layerId
		addMain {
			FloatingMenuRow(
				label = tr(if (isolated) "canvas.hierarchy.unsoloLayer" else "canvas.hierarchy.soloLayer"),
				onClick = { close(); viewModel.isolateLayer(layerId) },
				selected = isolated,
				trailing = "SOLO".takeIf { isolated },
				icon = { IconEye(true, Modifier.size(12.dp), it) },
			)
		}

		// Draw order (cascading inline editor with direct numeric input + mouse wheel)
		addMain(highlight = editable, submenuId = "drawOrder") {
			FloatingMenuSubmenuRow(
				label = tr("canvas.hierarchy.setDrawOrder"),
				open = openSubmenu == "drawOrder",
				onOpen = { if (editable) openSubmenu = "drawOrder" },
				trailing = order.roundToInt().toString(),
				icon = { IconDrawOrder(Modifier.size(12.dp), it) },
			)
		}

		addMain(false) { FloatingMenuDivider() }

		// Submenu: Add (deformers, swing, deform path, import layer)
		addSubmenuRows += Triple(editable, false) {
			FloatingMenuRow(
				label = tr("editor.treeAddWarpParent"),
				onClick = { close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_PARENT, false, drawable.id.raw) },
				enabled = editable,
				icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
			)
		}
		addSubmenuRows += Triple(editable, false) {
			FloatingMenuRow(
				label = tr("editor.treeAddRotationParent"),
				onClick = { close(); onRequestCreate?.invoke(CreatePlacementKind.ROTATION, CreateRelation.AS_PARENT, false, drawable.id.raw) },
				enabled = editable,
				icon = { IconRotationDeformer(Modifier.size(12.dp), it) },
			)
		}
		if (drawable.mesh != null) {
			val swung = SwingCatalog.entries(state.rigEdits).any { swing ->
				swing.targets.any { it == drawable.id.raw || it == drawable.parentDeformerId?.raw }
			}
			addSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr(if (swung) "swing.menuEdit" else "swing.menu"),
					onClick = { close(); viewModel.beginSwing(listOf(drawable.id.raw)) },
					enabled = editable,
					icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
				)
			}
			addSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr("editor.treeAddPath"),
					onClick = { close(); onRequestCreate?.invoke(CreatePlacementKind.PATH, CreateRelation.AS_CHILD, false, drawable.id.raw) },
					enabled = editable,
					icon = { IconDeformPath(Modifier.size(12.dp), it) },
				)
			}
		}
		addSubmenuRows += Triple(editable, false) {
			FloatingMenuRow(
				label = tr("canvas.hierarchy.importLayer"),
				onClick = {
					close()
					val picked = NativeFilePicker.chooseTransparentImages()
					if (picked.isNotEmpty()) viewModel.importLayersFromFiles(picked, ImageLayerInsertion(parentId, drawable.id.raw))
				},
				enabled = editable,
				icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
			)
		}
		addMain(submenuId = "add") {
			FloatingMenuSubmenuRow(
				label = tr("canvas.hierarchy.menuAdd"),
				open = openSubmenu == "add",
				onOpen = { openSubmenu = "add" },
				icon = { IconAdd(Modifier.size(12.dp), it) },
			)
		}

		// Submenus requiring an ArtMesh: Clipping Mask & Hit Areas
		if (drawable.mesh != null) {
			val preview = state.previewModel
			val authoredMask = preview?.rig?.authoredMasksOf(drawable) ?: drawable
			val hasMasks = authoredMask.maskedBy.isNotEmpty()
			if (onOpenMaskPopover != null) {
				maskSubmenuRows += Triple(editable, false) {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.maskMenuManage"),
						onClick = { close(); onOpenMaskPopover() },
						enabled = editable,
						trailing = authoredMask.maskedBy.size.takeIf { it > 0 }?.toString(),
						icon = { if (authoredMask.invertMask) IconInvertMask(Modifier.size(12.dp), it) else IconClipMask(Modifier.size(12.dp), it) },
					)
				}
			}
			maskSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr("inspector.pickClipFromCanvas"),
					onClick = { close(); viewModel.beginClipMaskPick(drawable.id.raw) },
					enabled = editable,
					icon = { IconMaskSource(Modifier.size(12.dp), it) },
				)
			}
			if (hasMasks) {
				maskSubmenuRows += Triple(editable, false) {
					FloatingMenuRow(
						label = tr(if (authoredMask.invertMask) "canvas.hierarchy.maskMenuSwitchNormal" else "canvas.hierarchy.maskMenuSwitchInvert"),
						onClick = { close(); viewModel.setInvertMask(listOf(drawable.id.raw), !authoredMask.invertMask) },
						enabled = editable,
						icon = { if (authoredMask.invertMask) IconClipMask(Modifier.size(12.dp), it) else IconInvertMask(Modifier.size(12.dp), it) },
					)
				}
				maskSubmenuRows += Triple(editable, false) {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.maskClear"),
						onClick = { close(); viewModel.clearClipMasks(listOf(drawable.id.raw)) },
						enabled = editable,
						icon = { IconClose(Modifier.size(10.dp), it) },
					)
				}
			}
			if (selectionCount > 1 && preview != null) {
				val otherSelectedDrawables = state.selectedLayerIds.flatMap { selLayer ->
					preview.rig.layerIdByDrawableId.entries
						.filter { it.value == selLayer }
						.map { it.key }
				}.distinct().filter { id ->
					id != drawable.id.raw && preview.rig.puppet.drawables.any { it.id.raw == id && it.mesh != null }
				}
				if (otherSelectedDrawables.isNotEmpty()) {
					maskSubmenuRows += Triple(editable, false) {
						FloatingMenuRow(
							label = tr("canvas.hierarchy.maskMenuClipOthersHere", otherSelectedDrawables.size),
							onClick = { close(); viewModel.applyClipMask(otherSelectedDrawables, drawable.id.raw, replace = false, invert = false) },
							enabled = editable,
							icon = { IconClipMask(Modifier.size(12.dp), it) },
						)
					}
					maskSubmenuRows += Triple(editable, false) {
						FloatingMenuRow(
							label = tr("canvas.hierarchy.maskMenuInvertOthersHere", otherSelectedDrawables.size),
							onClick = { close(); viewModel.applyClipMask(otherSelectedDrawables, drawable.id.raw, replace = false, invert = true) },
							enabled = editable,
							icon = { IconInvertMask(Modifier.size(12.dp), it) },
						)
					}
				}
				val allSelectedDrawables = (otherSelectedDrawables + drawable.id.raw).distinct()
				val anyMasked = allSelectedDrawables.any { id ->
					val d = preview.rig.puppet.drawables.firstOrNull { it.id.raw == id }
					d != null && preview.rig.authoredMasksOf(d).maskedBy.isNotEmpty()
				}
				if (anyMasked) {
					maskSubmenuRows += Triple(editable, false) {
						FloatingMenuRow(
							label = tr("canvas.hierarchy.maskMenuClearSelected", allSelectedDrawables.size),
							onClick = { close(); viewModel.clearClipMasks(allSelectedDrawables) },
							enabled = editable,
							icon = { IconClose(Modifier.size(10.dp), it) },
						)
					}
				}
			}
			addMain(submenuId = "mask") {
				FloatingMenuSubmenuRow(
					label = tr("canvas.hierarchy.maskMenuSection"),
					open = openSubmenu == "mask",
					onOpen = { openSubmenu = "mask" },
					trailing = authoredMask.maskedBy.size.takeIf { it > 0 }?.toString(),
					icon = { if (authoredMask.invertMask) IconInvertMask(Modifier.size(12.dp), it) else IconClipMask(Modifier.size(12.dp), it) },
				)
			}

			val meshHitAreaCount = state.rigEdits.hitAreas.count { drawable.id.raw in it.meshes }
			hitAreaMenuRows(drawable, state, viewModel, editable, close, includeDocumentPreset = false) { highlight, content ->
				hitAreaSubmenuRows += Triple(highlight, false, content)
			}
			addMain(submenuId = "hitArea") {
				FloatingMenuSubmenuRow(
					label = tr("hitArea.menuSection"),
					open = openSubmenu == "hitArea",
					onOpen = { openSubmenu = "hitArea" },
					trailing = meshHitAreaCount.takeIf { it > 0 }?.toString(),
					icon = { IconMouse(meshHitAreaCount > 0, Modifier.size(12.dp), it) },
				)
			}
		}

		// Strictly contextual mesh/multi-selection actions (only shown when applicable)
		val depthSplitMiddles = viewModel.depthSplitMiddleIds(drawable.id.raw)
		val showDepthSplit = shouldShowDepthSplitInArtMeshMenu(depthSplitMiddles, drawable.mesh != null)
		val dupTargets = viewModel.meshDuplicationTargets(drawable.id.raw)
		val showDupMesh = drawable.mesh != null && dupTargets.isNotEmpty() && self in selection
		val showMeshSplit = shouldShowMeshSplitInArtMeshMenu(drawable.mesh != null, state.canCheckMeshSplits)

		// Layer-local Texture, HD & SVG submenu (no project-wide batch actions; SVG actions only when asset is SVG)
		val linkedMaterial = state.assetOfLayer(layerId)
		val vectorMaterial = linkedMaterial?.takeIf { it.kind == AssetKind.VECTOR }
		val restore = linkedMaterial?.hdOriginal != null
		val hasSvgOrder = shouldShowSvgOrderInArtMeshMenu(
			isVectorAsset = vectorMaterial != null,
			hasHdCandidateSvg = state.layout.hdCandidates[layerId]?.svg != null,
		)
		val enhanceIds = if (layerId in state.selectedLayerIds && state.selectedLayerIds.size > 1) {
			state.selectedLayerIds
		} else {
			setOf(layerId)
		}
		if (vectorMaterial == null) {
			textureSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr("enhance.menu.selectedLayers", enhanceIds.size),
					onClick = { close(); viewModel.openTextureEnhance(EnhanceScope.Layers(enhanceIds)) },
					enabled = editable,
					icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
				)
			}
		}
		if (layerId in state.layout.hdCandidates) {
			textureSubmenuRows += Triple(true, false) {
				FloatingMenuRow(
					label = tr("layers.hd.compare"),
					onClick = { close(); viewModel.showHdComparison(layerId) },
				)
			}
		}
		if (restore) {
			textureSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr("layers.hd.restore"),
					onClick = { close(); viewModel.vectorizeHd(layerId, true) },
					enabled = editable,
					icon = { IconReset(Modifier.size(12.dp), it) },
				)
			}
		}
		if (hasSvgOrder) {
			textureSubmenuRows += Triple(true, false) {
				FloatingMenuRow(
					label = tr("svg.order.title"),
					onClick = { close(); viewModel.showSvgOrder(layerId = layerId) },
				)
			}
		}
		if (linkedMaterial != null && state.canSetResolution(linkedMaterial)) {
			textureSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr("materials.menu.resolution"),
					onClick = { close(); viewModel.requestSvgResolution(linkedMaterial.id.raw) },
					enabled = editable,
					trailing = "${linkedMaterial.width}×${linkedMaterial.height}",
					icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
				)
			}
		}
		if (vectorMaterial != null) {
			textureSubmenuRows += Triple(editable, false) {
				FloatingMenuRow(
					label = tr("layers.menu.splitSvg"),
					onClick = { close(); viewModel.requestSvgSplit(vectorMaterial.id.raw, layerId) },
					enabled = editable,
					icon = { IconMeshWireframe(it, Modifier.size(12.dp)) },
				)
			}
		}

		val conversion = state.referenceConversion(layerId)
		val showConversion = shouldShowReferenceConversionInArtMeshMenu(conversion)
		val hasBottomGroup = showDepthSplit || showDupMesh || showMeshSplit || textureSubmenuRows.isNotEmpty() || showConversion
		if (hasBottomGroup) {
			addMain(false) { FloatingMenuDivider() }
		}
		if (showDepthSplit) {
			addMain(highlight = editable) {
				FloatingMenuRow(
					label = tr("editor.depthSplit.quick", drawable.name),
					onClick = { close(); viewModel.requestDepthSplit(drawable.id.raw) },
					enabled = editable,
					icon = { IconDepthSplit(Modifier.size(12.dp), it) },
				)
			}
		}
		if (showDupMesh) {
			addMain(highlight = editable) {
				FloatingMenuRow(
					label = tr("objectOps.duplicateMesh", dupTargets.size),
					onClick = { close(); viewModel.duplicateMesh(drawable.id.raw, dupTargets) },
					enabled = editable,
					icon = { IconMeshWireframe(it, Modifier.size(12.dp)) },
				)
			}
		}
		if (showMeshSplit) {
			addMain(highlight = editable) {
				FloatingMenuRow(
					label = tr("canvas.hierarchy.splitMeshComponents"),
					onClick = { close(); viewModel.requestMeshSplit(layerId) },
					enabled = editable,
					icon = { IconMeshWireframe(it, Modifier.size(12.dp)) },
				)
			}
		}
		if (textureSubmenuRows.size == 1) {
			val single = textureSubmenuRows.single()
			addMain(highlight = single.first, danger = single.second) { single.third() }
		} else if (textureSubmenuRows.size > 1) {
			addMain(submenuId = "texture") {
				FloatingMenuSubmenuRow(
					label = tr("canvas.hierarchy.menuTextureHd"),
					open = openSubmenu == "texture",
					onOpen = { openSubmenu = "texture" },
					icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
				)
			}
		}
		if (showConversion) {
			addMain(highlight = true) { ReferenceConversionMenuRow(layerId, state, viewModel, close) }
		}
	}

	val isDrawOrderSubmenu = openSubmenu == "drawOrder" && layerId != null && editable
	val activeSubmenuRows = when (openSubmenu) {
		"add" -> addSubmenuRows
		"mask" -> maskSubmenuRows
		"hitArea" -> hitAreaSubmenuRows
		"texture" -> if (textureSubmenuRows.size > 1) textureSubmenuRows else emptyList()
		else -> emptyList()
	}

	MenuCascade {
		Column(Modifier.width(ART_MESH_MENU_WIDTH)) {
			if (topActions.isNotEmpty()) {
				FloatingMenuActionStrip(topActions, onHover = { openSubmenu = null })
				FloatingMenuDivider()
			}
			GlidingColumn(
				modifier = Modifier.width(ART_MESH_MENU_WIDTH),
				count = mainRows.size,
				highlights = { mainRows[it].first },
				onHover = { idx ->
					val sub = submenuAtRow[idx]
					if (sub != openSubmenu) openSubmenu = sub
				},
				dangers = { mainRows[it].second },
			) {
				mainRows[it].third()
			}
		}
		MenuSecondLevel(
			id = openSubmenu.takeIf { isDrawOrderSubmenu || activeSubmenuRows.isNotEmpty() },
			primaryWidth = ART_MESH_MENU_WIDTH,
			focusable = isDrawOrderSubmenu,
			onDismissRequest = { if (isDrawOrderSubmenu) openSubmenu = null },
		) {
			val orderLayerId = layerId?.takeIf { isDrawOrderSubmenu }
			if (orderLayerId != null) {
				DrawOrderEditorPanel(
					targetId = orderLayerId,
					targetName = drawable.name,
					currentOrder = order,
					defaultOrder = drawable.drawOrder,
					isOverridden = overridden,
					onApply = { next -> viewModel.setLayerDrawOrder(orderLayerId, next) },
					onReset = { viewModel.resetLayerDrawOrder(orderLayerId) },
					onDismiss = close,
					autoFocus = true,
				)
			} else {
				GlidingColumn(
					modifier = Modifier.width(ART_MESH_SUBMENU_WIDTH),
					count = activeSubmenuRows.size,
					highlights = { activeSubmenuRows[it].first },
					dangers = { activeSubmenuRows[it].second },
				) {
					activeSubmenuRows[it].third()
				}
			}
		}
	}
}
