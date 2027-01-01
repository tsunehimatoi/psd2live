/** Context menu and delete-mode confirmation dialog for deformers and parts in the hierarchy tree. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.core.SwingCatalog
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconCheck
import io.github.psd2live.ui.components.IconCollapseBranch
import io.github.psd2live.ui.components.IconContextualWarp
import io.github.psd2live.ui.components.IconExpandBranch
import io.github.psd2live.ui.components.IconEye
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconSelectionBounds
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.ModalDialogFrame
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.copySheets
import io.github.psd2live.ui.components.cutScissors
import io.github.psd2live.ui.components.pasteBoard
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.views.texture.FloatingMenuAction
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.tooloptions.CascadingContextMenu
import io.github.psd2live.ui.views.tooloptions.contextMenuItems

private val DEFORMER_MENU_WIDTH = 248.dp

/** Deformer context menu built on the shared [CascadingContextMenu] shell. */
@Composable
internal fun DeformerMenu(
	deformer: Deformer,
	chainIds: List<String>,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	close: () -> Unit,
	expandBranch: () -> Unit,
	collapseBranch: () -> Unit,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)?,
	modifierOwnership: HierarchyModifierOwnership = HierarchyModifierOwnership.Empty,
) {
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	val modifierOwner = modifierOwnership.ownerOfDeformer(deformer.id.raw)
		?: chainIds.firstNotNullOfOrNull { modifierOwnership.ownerOfDeformer(it) }
	val structureEditable = editable && modifierOwner == null
	val self = "${if (deformer is Deformer.Warp) "warp" else "rotation"}:${deformer.id.raw}"
	val canPaste = structureEditable && viewModel.hasObjectClipboard()
	val hasChildren = viewModel.deformerHasChildren(deformer.id.raw) || chainIds.any { viewModel.deformerHasChildren(it) }
	val deleteRows = deformerDeleteRows(chainIds, deformer.id.raw, hasChildren)
	val singleSimpleDelete = deleteRows.size == 1 && !hasChildren && chainIds.size == 1

	val topActions = if (modifierOwner != null) emptyList() else buildList {
		val visible = state.isDeformerVisible(deformer.id.raw, deformer.isVisible)
		add(
			FloatingMenuAction(
				label = tr("objectOps.cut"),
				tooltip = shortcutTooltip(tr("objectOps.cut"), state.keymap.labelFor(ShortcutAction.CUT)),
				enabled = structureEditable,
				icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { cutScissors() } },
				onClick = { close(); viewModel.cutObjects(listOf(self)) },
			),
		)
		add(
			FloatingMenuAction(
				label = tr("objectOps.copy"),
				tooltip = shortcutTooltip(tr("objectOps.copy"), state.keymap.labelFor(ShortcutAction.COPY)),
				enabled = true,
				icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { copySheets() } },
				onClick = { close(); viewModel.copyObjects(listOf(self)) },
			),
		)
		add(
			FloatingMenuAction(
				label = tr("objectOps.paste"),
				tooltip = tr("objectOps.pasteInto"),
				enabled = canPaste,
				icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { pasteBoard() } },
				onClick = { close(); viewModel.pasteObjects(parent = self) },
			),
		)
		add(
			FloatingMenuAction(
				label = tr(if (visible) "canvas.hierarchy.action.hide" else "canvas.hierarchy.action.show"),
				tooltip = tr(if (visible) "canvas.hierarchy.action.hide" else "canvas.hierarchy.action.show"),
				enabled = true,
				active = !visible,
				icon = { tint -> IconEye(visible, Modifier.size(13.dp), tint) },
				onClick = { close(); viewModel.setDeformerVisibility(deformer.id.raw, !visible) },
			),
		)
		if (singleSimpleDelete) {
			val del = deleteRows.single()
			add(
				FloatingMenuAction(
					label = tr("canvas.hierarchy.action.delete"),
					tooltip = tr(del.labelKey),
					enabled = structureEditable,
					danger = true,
					icon = { tint -> IconTrash(Modifier.size(13.dp), tint) },
					onClick = { close(); viewModel.deleteDeformers(del.idsInnermostFirst, deleteSubtree = del.deleteSubtree) },
				),
			)
		}
	}

	val items = contextMenuItems {
		section(deformer.name)
		if (modifierOwner != null) {
			section(tr("canvas.hierarchy.modifierGenerated", modifierOwner.displayName))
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
			divider()
		} else {
			submenu(
				id = "add",
				label = tr("canvas.hierarchy.menuAdd"),
				icon = { IconAdd(Modifier.size(12.dp), it) },
			) {
				row(highlight = structureEditable) {
					FloatingMenuRow(
						tr("editor.treeAddWarpParent"),
						{ close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_PARENT, true, deformer.id.raw) },
						enabled = structureEditable,
						icon = { IconContextualWarp(it, Modifier.size(12.dp)) },
					)
				}
				row(highlight = structureEditable) {
					FloatingMenuRow(
						tr("editor.treeAddWarpChild"),
						{ close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_CHILD, true, deformer.id.raw) },
						enabled = structureEditable,
						icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
					)
				}
				row(highlight = structureEditable) {
					FloatingMenuRow(
						tr("editor.treeAddRotationParent"),
						{ close(); onRequestCreate?.invoke(CreatePlacementKind.ROTATION, CreateRelation.AS_PARENT, true, deformer.id.raw) },
						enabled = structureEditable,
						icon = { IconRotationDeformer(Modifier.size(12.dp), it) },
					)
				}
				if (deformer is Deformer.Warp) {
					val swung = state.previewModel?.let { SwingCatalog.find(state.rigEdits, it.rig.puppet, listOf(deformer.id.raw)) } != null
					row(highlight = structureEditable) {
						FloatingMenuRow(
							tr(if (swung) "swing.menuEdit" else "swing.menu"),
							{ close(); viewModel.beginSwing(listOf(deformer.id.raw)) },
							enabled = structureEditable,
							icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
						)
					}
				}
				row(highlight = structureEditable) {
					FloatingMenuRow(
						tr("canvas.hierarchy.importLayer"),
						{
							close()
							val picked = NativeFilePicker.chooseTransparentImages()
							if (picked.isNotEmpty()) viewModel.importLayersFromFiles(picked, ImageLayerInsertion(deformer.id.raw))
						},
						enabled = structureEditable,
						icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
					)
				}
			}
		}
		row {
			FloatingMenuRow(tr("canvas.hierarchy.expandBranch"), { close(); expandBranch() },
				icon = { IconExpandBranch(Modifier.size(12.dp), it) })
		}
		row {
			FloatingMenuRow(tr("canvas.hierarchy.collapseBranch"), { close(); collapseBranch() },
				icon = { IconCollapseBranch(Modifier.size(12.dp), it) })
		}
		if (modifierOwner == null && !singleSimpleDelete) {
			divider()
			submenu(
				id = "delete",
				label = tr("canvas.hierarchy.action.delete"),
				enabled = structureEditable,
				danger = true,
				icon = { IconTrash(Modifier.size(12.dp), it) },
			) {
				for (del in deleteRows) {
					row(highlight = structureEditable, danger = true) {
						FloatingMenuRow(
							label = if (del.count > 0) tr(del.labelKey, del.count) else tr(del.labelKey),
							onClick = { close(); viewModel.deleteDeformers(del.idsInnermostFirst, deleteSubtree = del.deleteSubtree) },
							enabled = structureEditable,
							danger = true,
							icon = { IconTrash(Modifier.size(12.dp), it) },
						)
					}
				}
			}
		}
	}

	CascadingContextMenu(
		items = items,
		topActions = topActions,
		width = DEFORMER_MENU_WIDTH,
	)
}

/** One delete row of the deformer menu: unwrap only (keep children) or delete entire subtree. */
internal data class DeformerDeleteRow(
	val labelKey: String,
	val count: Int,
	val idsInnermostFirst: List<String>,
	val deleteSubtree: Boolean = false,
)

/**
 * The delete rows for a deformer or compacted chain.
 * Explicitly separates "Delete deformer only (keep children)" from "Delete entire subtree" when children exist.
 */
internal fun deformerDeleteRows(
	chainIds: List<String>,
	focusedId: String,
	hasChildren: Boolean = false,
): List<DeformerDeleteRow> = buildList {
	if (chainIds.size > 1) {
		add(DeformerDeleteRow("canvas.hierarchy.deleteDeformerCurrent", 0, listOf(focusedId), deleteSubtree = false))
		add(DeformerDeleteRow("canvas.hierarchy.deleteDeformerChain", chainIds.size, chainIds.asReversed(), deleteSubtree = false))
		if (hasChildren) {
			add(DeformerDeleteRow("canvas.hierarchy.deleteDeformerSubtree", 0, listOf(focusedId), deleteSubtree = true))
		}
	} else if (hasChildren) {
		add(DeformerDeleteRow("canvas.hierarchy.deleteDeformerOnly", 0, chainIds.asReversed(), deleteSubtree = false))
		add(DeformerDeleteRow("canvas.hierarchy.deleteDeformerSubtree", 0, chainIds.asReversed(), deleteSubtree = true))
	} else {
		add(DeformerDeleteRow("canvas.hierarchy.deleteDeformer", 0, chainIds.asReversed(), deleteSubtree = false))
	}
}

/**
 * Explicit delete-mode dialog for Deformers ("Delete deformer only (keep children)" vs "Delete entire subtree")
 * and Parts ("Ungroup (keep children)" vs "Delete entire subtree") when pressing `Del` in the hierarchy tree.
 */
@Composable
internal fun HierarchyDeleteModeDialog(
	targetName: String,
	isPart: Boolean,
	onDismiss: () -> Unit,
	onDeleteShellOnly: () -> Unit,
	onDeleteSubtree: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val title = tr(if (isPart) "canvas.hierarchy.deletePartDialogTitle" else "canvas.hierarchy.deleteDeformerDialogTitle")
	val body = tr(if (isPart) "canvas.hierarchy.deletePartDialogBody" else "canvas.hierarchy.deleteDeformerDialogBody", targetName)
	val keepChildrenLabel = tr(if (isPart) "canvas.hierarchy.ungroupPartKeepChildren" else "canvas.hierarchy.deleteDeformerOnly")
	val subtreeLabel = tr(if (isPart) "canvas.hierarchy.deletePartSubtree" else "canvas.hierarchy.deleteDeformerSubtree")

	ModalDialogFrame(
		title = title,
		onDismiss = onDismiss,
		width = 400.dp,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss)
			CompactButton(keepChildrenLabel, onClick = onDeleteShellOnly)
			CompactButton(subtreeLabel, onClick = onDeleteSubtree, isPrimary = true)
		},
	) {
		Text(body, style = typography.body, color = colors.textPrimary)
	}
}
