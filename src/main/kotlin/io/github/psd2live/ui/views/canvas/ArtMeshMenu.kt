/**
 * Hierarchy context menu for ArtMesh drawables built on the cascading context menu shell,
 * with quick actions, draw order editing, mask/hit-area submenus, and texture/split options.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.core.SwingCatalog
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconCheck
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
import io.github.psd2live.ui.components.InlineDrawOrderInput
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.copySheets
import io.github.psd2live.ui.components.cutScissors
import io.github.psd2live.ui.components.pasteBoard
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceConversion
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.referenceConversion
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.views.texture.FloatingMenuAction
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.tooloptions.CascadingContextMenu
import io.github.psd2live.ui.views.tooloptions.ContextMenuItem
import io.github.psd2live.ui.views.tooloptions.contextMenuItems
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToInt

private val ART_MESH_MENU_WIDTH = 256.dp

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

internal fun shortcutTooltip(label: String, shortcut: String?): String =
	if (shortcut.isNullOrBlank()) label else "$label ($shortcut)"

/**
 * The hierarchy's ArtMesh context menu built on the unified [CascadingContextMenu]:
 * a top quick-action icon strip sharing the menu's gliding highlight, followed by concise contextual rows
 * and non-focusable cascading submenus.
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
	modifierOwnership: HierarchyModifierOwnership = HierarchyModifierOwnership.Empty,
) {
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	val modifierOwner = modifierOwnership.ownerOfMesh(drawable.id.raw)
	if (modifierOwner != null) {
		val items = contextMenuItems {
			section(drawable.name)
			section(tr("canvas.hierarchy.modifierGenerated", modifierOwner.displayName))
			val origId = modifierOwner.originalDrawableId
			if (modifierOwner.isSeeThroughCopy && origId != null) {
				row {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.selectOriginalLayer"),
						onClick = { close(); viewModel.selectDrawables(listOf(origId)) },
						icon = { IconEye(true, Modifier.size(12.dp), it) },
					)
				}
			}
			val instanceId = modifierOwner.instanceId
			if (instanceId != null) {
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.applyModifierAction", modifierOwner.displayName),
						onClick = { close(); viewModel.applyModifierPrefix(instanceId) },
						enabled = editable,
						selected = true,
						icon = { IconCheck(Modifier.size(12.dp), it) },
					)
				}
			}
		}
		CascadingContextMenu(items = items, width = ART_MESH_MENU_WIDTH)
		return
	}
	var editingDrawOrder by remember(drawable.id.raw) { mutableStateOf(false) }
	val safeInsertParentId = remember(parentId, state.previewModel, modifierOwnership) {
		val deformerParents = state.previewModel?.rig?.puppet?.deformers
			?.associate { it.id.raw to effectiveParent(it.id.raw, it.parent?.raw, state.hierarchyParentOverrides) }
			.orEmpty()
		modifierOwnership.nearestEditableParent(parentId, deformerParents)
	}
	val self = "mesh:${drawable.id.raw}"
	val selection = viewModel.selectedObjectTargets()
	val copyCutTargets = if (self in selection) selection else listOf(self)
	val canPaste = editable && viewModel.hasObjectClipboard()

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

	val items = contextMenuItems {
		section(drawable.name)
		if (selectionCount > 1) section(tr("canvas.hierarchy.menuScopeSingle", selectionCount))

		if (layerId != null) {
			val isolated = state.isolatedLayerId == layerId
			row {
				FloatingMenuRow(
					label = tr(if (isolated) "canvas.hierarchy.unsoloLayer" else "canvas.hierarchy.soloLayer"),
					onClick = { close(); viewModel.isolateLayer(layerId) },
					selected = isolated,
					trailing = "SOLO".takeIf { isolated },
					icon = { IconEye(true, Modifier.size(12.dp), it) },
				)
			}

			val order = state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder)
			val overridden = layerId in state.drawOrderOverrides || drawable.id.raw in state.drawOrderOverrides
			if (editingDrawOrder && editable) {
				row(highlight = false) {
					val colors = LocalToolColors.current
					Row(
						modifier = Modifier
							.fillMaxWidth()
							.defaultMinSize(minHeight = 28.dp)
							.clip(RoundedCornerShape(5.dp))
							.background(colors.controlHover.copy(alpha = 0.42f))
							.padding(horizontal = 6.dp, vertical = 3.dp),
						verticalAlignment = Alignment.CenterVertically,
					) {
						Box(Modifier.width(2.dp).height(14.dp).clip(CircleShape).background(colors.accent))
						Spacer(Modifier.width(5.dp))
						Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
							IconDrawOrder(Modifier.size(12.dp), colors.textPrimary)
						}
						Spacer(Modifier.width(7.dp))
						Text(
							text = tr("canvas.hierarchy.setDrawOrder"),
							color = colors.textPrimary,
							fontSize = 11.5.sp,
							fontWeight = FontWeight.SemiBold,
							maxLines = 1,
							overflow = TextOverflow.Ellipsis,
							modifier = Modifier.weight(1f),
						)
						Spacer(Modifier.width(6.dp))
						InlineDrawOrderInput(
							targetId = layerId,
							currentOrder = order,
							defaultOrder = drawable.drawOrder,
							isOverridden = overridden,
							onApply = { next -> viewModel.setLayerDrawOrder(layerId, next) },
							onReset = { viewModel.resetLayerDrawOrder(layerId) },
							onDone = {
								editingDrawOrder = false
								close()
							},
							onCancel = { editingDrawOrder = false },
							autoFocus = true,
						)
					}
				}
			} else {
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.setDrawOrder"),
						onClick = { editingDrawOrder = true },
						selected = overridden,
						enabled = editable,
						trailing = order.roundToInt().toString(),
						icon = { IconDrawOrder(Modifier.size(12.dp), it) },
					)
				}
			}

			divider()

			// Submenu: Add
			submenu(
				id = "add",
				label = tr("canvas.hierarchy.menuAdd"),
				icon = { IconAdd(Modifier.size(12.dp), it) },
			) {
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("editor.treeAddWarpParent"),
						onClick = { close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_PARENT, false, drawable.id.raw) },
						enabled = editable,
						icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
					)
				}
				row(highlight = editable) {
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
					row(highlight = editable) {
						FloatingMenuRow(
							label = tr(if (swung) "swing.menuEdit" else "swing.menu"),
							onClick = { close(); viewModel.beginSwing(listOf(drawable.id.raw)) },
							enabled = editable,
							icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
						)
					}
					row(highlight = editable) {
						FloatingMenuRow(
							label = tr("editor.treeAddPath"),
							onClick = { close(); onRequestCreate?.invoke(CreatePlacementKind.PATH, CreateRelation.AS_CHILD, false, drawable.id.raw) },
							enabled = editable,
							icon = { IconDeformPath(Modifier.size(12.dp), it) },
						)
					}
				}
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.importLayer"),
						onClick = {
							close()
							val picked = NativeFilePicker.chooseTransparentImages()
							if (picked.isNotEmpty()) viewModel.importLayersFromFiles(picked, ImageLayerInsertion(safeInsertParentId, drawable.id.raw))
						},
						enabled = editable,
						icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
					)
				}
			}

			// Mesh-only submenus: Clipping Mask & Hit Areas
			if (drawable.mesh != null) {
				val preview = state.previewModel
				val authoredMask = preview?.rig?.authoredMasksOf(drawable) ?: drawable
				val hasMasks = authoredMask.maskedBy.isNotEmpty()
				submenu(
					id = "mask",
					label = tr("canvas.hierarchy.maskMenuSection"),
					trailing = authoredMask.maskedBy.size.takeIf { it > 0 }?.toString(),
					icon = { if (authoredMask.invertMask) IconInvertMask(Modifier.size(12.dp), it) else IconClipMask(Modifier.size(12.dp), it) },
				) {
					if (onOpenMaskPopover != null) {
						row(highlight = editable) {
							FloatingMenuRow(
								label = tr("canvas.hierarchy.maskMenuManage"),
								onClick = { close(); onOpenMaskPopover() },
								enabled = editable,
								trailing = authoredMask.maskedBy.size.takeIf { it > 0 }?.toString(),
								icon = { if (authoredMask.invertMask) IconInvertMask(Modifier.size(12.dp), it) else IconClipMask(Modifier.size(12.dp), it) },
							)
						}
					}
					row(highlight = editable) {
						FloatingMenuRow(
							label = tr("inspector.pickClipFromCanvas"),
							onClick = { close(); viewModel.beginClipMaskPick(drawable.id.raw) },
							enabled = editable,
							icon = { IconMaskSource(Modifier.size(12.dp), it) },
						)
					}
					if (hasMasks) {
						row(highlight = editable) {
							FloatingMenuRow(
								label = tr(if (authoredMask.invertMask) "canvas.hierarchy.maskMenuSwitchNormal" else "canvas.hierarchy.maskMenuSwitchInvert"),
								onClick = { close(); viewModel.setInvertMask(listOf(drawable.id.raw), !authoredMask.invertMask) },
								enabled = editable,
								icon = { if (authoredMask.invertMask) IconClipMask(Modifier.size(12.dp), it) else IconInvertMask(Modifier.size(12.dp), it) },
							)
						}
						row(highlight = editable) {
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
							row(highlight = editable) {
								FloatingMenuRow(
									label = tr("canvas.hierarchy.maskMenuClipOthersHere", otherSelectedDrawables.size),
									onClick = { close(); viewModel.applyClipMask(otherSelectedDrawables, drawable.id.raw, replace = false, invert = false) },
									enabled = editable,
									icon = { IconClipMask(Modifier.size(12.dp), it) },
								)
							}
							row(highlight = editable) {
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
							row(highlight = editable) {
								FloatingMenuRow(
									label = tr("canvas.hierarchy.maskMenuClearSelected", allSelectedDrawables.size),
									onClick = { close(); viewModel.clearClipMasks(allSelectedDrawables) },
									enabled = editable,
									icon = { IconClose(Modifier.size(10.dp), it) },
								)
							}
						}
					}
				}

				val meshHitAreaCount = state.rigEdits.hitAreas.count { drawable.id.raw in it.meshes }
				submenu(
					id = "hitArea",
					label = tr("hitArea.menuSection"),
					trailing = meshHitAreaCount.takeIf { it > 0 }?.toString(),
					icon = { IconMouse(meshHitAreaCount > 0, Modifier.size(12.dp), it) },
				) {
					hitAreaMenuRows(drawable, state, viewModel, editable, close, includeDocumentPreset = false) { highlight, content ->
						row(highlight = highlight, content = content)
					}
				}
			}

			// Strictly contextual mesh, texture/SVG, and reference actions
			val depthSplitMiddles = viewModel.depthSplitMiddleIds(drawable.id.raw)
			val showDepthSplit = shouldShowDepthSplitInArtMeshMenu(depthSplitMiddles, drawable.mesh != null)
			val dupTargets = viewModel.meshDuplicationTargets(drawable.id.raw)
			val showDupMesh = drawable.mesh != null && dupTargets.isNotEmpty() && self in selection
			val showMeshSplit = shouldShowMeshSplitInArtMeshMenu(drawable.mesh != null, state.canCheckMeshSplits)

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
			val textureItems = contextMenuItems {
				if (vectorMaterial == null) {
					row(highlight = editable) {
						FloatingMenuRow(
							label = tr("enhance.menu.selectedLayers", enhanceIds.size),
							onClick = { close(); viewModel.openTextureEnhance(EnhanceScope.Layers(enhanceIds)) },
							enabled = editable,
							icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
						)
					}
				}
				if (layerId in state.layout.hdCandidates) {
					row {
						FloatingMenuRow(
							label = tr("layers.hd.compare"),
							onClick = { close(); viewModel.showHdComparison(layerId) },
						)
					}
				}
				if (restore) {
					row(highlight = editable) {
						FloatingMenuRow(
							label = tr("layers.hd.restore"),
							onClick = { close(); viewModel.vectorizeHd(layerId, true) },
							enabled = editable,
							icon = { IconReset(Modifier.size(12.dp), it) },
						)
					}
				}
				if (hasSvgOrder) {
					row {
						FloatingMenuRow(
							label = tr("svg.order.title"),
							onClick = { close(); viewModel.showSvgOrder(layerId = layerId) },
						)
					}
				}
				if (linkedMaterial != null && state.canSetResolution(linkedMaterial)) {
					row(highlight = editable) {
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
					row(highlight = editable) {
						FloatingMenuRow(
							label = tr("layers.menu.splitSvg"),
							onClick = { close(); viewModel.requestSvgSplit(vectorMaterial.id.raw, layerId) },
							enabled = editable,
							icon = { IconMeshWireframe(it, Modifier.size(12.dp)) },
						)
					}
				}
			}

			val conversion = state.referenceConversion(layerId)
			val showConversion = shouldShowReferenceConversionInArtMeshMenu(conversion)
			if (showDepthSplit || showDupMesh || showMeshSplit || textureItems.isNotEmpty() || showConversion) {
				divider()
			}
			if (showDepthSplit) {
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("editor.depthSplit.quick", drawable.name),
						onClick = { close(); viewModel.requestDepthSplit(drawable.id.raw) },
						enabled = editable,
						icon = { IconDepthSplit(Modifier.size(12.dp), it) },
					)
				}
			}
			if (showDupMesh) {
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("objectOps.duplicateMesh", dupTargets.size),
						onClick = { close(); viewModel.duplicateMesh(drawable.id.raw, dupTargets) },
						enabled = editable,
						icon = { IconMeshWireframe(it, Modifier.size(12.dp)) },
					)
				}
			}
			if (showMeshSplit) {
				row(highlight = editable) {
					FloatingMenuRow(
						label = tr("canvas.hierarchy.splitMeshComponents"),
						onClick = { close(); viewModel.requestMeshSplit(layerId) },
						enabled = editable,
						icon = { IconMeshWireframe(it, Modifier.size(12.dp)) },
					)
				}
			}
			if (textureItems.size == 1) {
				add(textureItems.single())
			} else if (textureItems.size > 1) {
				add(
					ContextMenuItem.Submenu(
						id = "texture",
						label = tr("canvas.hierarchy.menuTextureHd"),
						icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
						items = textureItems,
					),
				)
			}
			if (showConversion) {
				row { ReferenceConversionMenuRow(layerId, state, viewModel, close) }
			}
		}
	}

	CascadingContextMenu(
		items = items,
		topActions = topActions,
		width = ART_MESH_MENU_WIDTH,
	)
}
