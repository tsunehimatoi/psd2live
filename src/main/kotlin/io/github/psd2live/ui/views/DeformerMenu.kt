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
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconCollapseBranch
import io.github.psd2live.ui.components.IconContextualWarp
import io.github.psd2live.ui.components.IconExpandBranch
import io.github.psd2live.ui.components.IconRotationDeformer
import io.github.psd2live.ui.components.IconSelectionBounds
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.components.IconWarpDeformer
import io.github.psd2live.ui.components.ModalDialogFrame
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.copySheets
import io.github.psd2live.ui.components.cutScissors
import io.github.psd2live.ui.components.pasteBoard
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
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

private val DEFORMER_MENU_WIDTH = 248.dp
private val DEFORMER_SUBMENU_WIDTH = 236.dp

/** Deformer actions use the same top quick-action strip, submenus, and gliding highlight as ArtMesh menus. */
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
) {
    val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
    var openSubmenu by remember { mutableStateOf<String?>(null) }
    val self = "${if (deformer is Deformer.Warp) "warp" else "rotation"}:${deformer.id.raw}"
    val canPaste = editable && viewModel.hasObjectClipboard()
    val hasChildren = viewModel.deformerHasChildren(deformer.id.raw) || chainIds.any { viewModel.deformerHasChildren(it) }
    val deleteRows = deformerDeleteRows(chainIds, deformer.id.raw, hasChildren)
    val singleSimpleDelete = deleteRows.size == 1 && !hasChildren && chainIds.size == 1

    fun shortcutTip(label: String, shortcut: String?) = if (shortcut.isNullOrBlank()) label else "$label ($shortcut)"

    val topActions = buildList {
        add(
            FloatingMenuAction(
                label = tr("objectOps.cut"),
                tooltip = shortcutTip(tr("objectOps.cut"), state.keymap.labelFor(ShortcutAction.CUT)),
                enabled = editable,
                icon = { tint -> GridIcon(Modifier.size(13.dp), tint) { cutScissors() } },
                onClick = { close(); viewModel.cutObjects(listOf(self)) },
            ),
        )
        add(
            FloatingMenuAction(
                label = tr("objectOps.copy"),
                tooltip = shortcutTip(tr("objectOps.copy"), state.keymap.labelFor(ShortcutAction.COPY)),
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
        if (singleSimpleDelete) {
            val del = deleteRows.single()
            add(
                FloatingMenuAction(
                    label = tr("canvas.hierarchy.action.delete"),
                    tooltip = tr(del.labelKey),
                    enabled = editable,
                    danger = true,
                    icon = { tint -> IconTrash(Modifier.size(13.dp), tint) },
                    onClick = { close(); viewModel.deleteDeformers(del.idsInnermostFirst, deleteSubtree = del.deleteSubtree) },
                ),
            )
        }
    }

    val addSubRows = mutableListOf<Triple<Boolean, Boolean, @Composable () -> Unit>>()
    addSubRows += Triple(editable, false) {
        FloatingMenuRow(
            tr("editor.treeAddWarpParent"),
            { close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_PARENT, true, deformer.id.raw) },
            enabled = editable,
            icon = { IconContextualWarp(it, Modifier.size(12.dp)) },
        )
    }
    addSubRows += Triple(editable, false) {
        FloatingMenuRow(
            tr("editor.treeAddWarpChild"),
            { close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_CHILD, true, deformer.id.raw) },
            enabled = editable,
            icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
        )
    }
    addSubRows += Triple(editable, false) {
        FloatingMenuRow(
            tr("editor.treeAddRotationParent"),
            { close(); onRequestCreate?.invoke(CreatePlacementKind.ROTATION, CreateRelation.AS_PARENT, true, deformer.id.raw) },
            enabled = editable,
            icon = { IconRotationDeformer(Modifier.size(12.dp), it) },
        )
    }
    if (deformer is Deformer.Warp) {
        val swung = state.previewModel?.let { io.github.psd2live.core.SwingCatalog.find(state.rigEdits, it.rig.puppet, listOf(deformer.id.raw)) } != null
        addSubRows += Triple(editable, false) {
            FloatingMenuRow(
                tr(if (swung) "swing.menuEdit" else "swing.menu"),
                { close(); viewModel.beginSwing(listOf(deformer.id.raw)) },
                enabled = editable,
                icon = { IconWarpDeformer(it, Modifier.size(12.dp)) },
            )
        }
    }
    addSubRows += Triple(editable, false) {
        FloatingMenuRow(
            tr("canvas.hierarchy.importLayer"),
            {
                close()
                val picked = NativeFilePicker.chooseTransparentImages()
                if (picked.isNotEmpty()) viewModel.importLayersFromFiles(picked, ImageLayerInsertion(deformer.id.raw))
            },
            enabled = editable,
            icon = { IconSelectionBounds(it, Modifier.size(12.dp)) },
        )
    }

    val deleteSubRows: List<Triple<Boolean, Boolean, @Composable () -> Unit>> = if (singleSimpleDelete) emptyList() else deleteRows.map { row ->
        Triple(editable, true, @Composable {
            FloatingMenuRow(
                label = if (row.count > 0) tr(row.labelKey, row.count) else tr(row.labelKey),
                onClick = { close(); viewModel.deleteDeformers(row.idsInnermostFirst, deleteSubtree = row.deleteSubtree) },
                enabled = editable,
                danger = true,
                icon = { IconTrash(Modifier.size(12.dp), it) },
            )
        })
    }

    val rows = mutableListOf<Triple<Boolean, Boolean, @Composable () -> Unit>>()
    val submenuAtRow = HashMap<Int, String>()
    fun add(highlight: Boolean = true, danger: Boolean = false, submenuId: String? = null, content: @Composable () -> Unit) {
        if (submenuId != null) submenuAtRow[rows.size] = submenuId
        rows += Triple(highlight, danger, content)
    }
    add(false) { FloatingMenuSection(deformer.name) }
    add(submenuId = "add") {
        FloatingMenuSubmenuRow(
            label = tr("canvas.hierarchy.menuAdd"),
            open = openSubmenu == "add",
            onOpen = { openSubmenu = "add" },
            icon = { IconAdd(Modifier.size(12.dp), it) },
        )
    }
    add { FloatingMenuRow(tr("canvas.hierarchy.expandBranch"), { close(); expandBranch() },
        icon = { IconExpandBranch(Modifier.size(12.dp), it) }) }
    add { FloatingMenuRow(tr("canvas.hierarchy.collapseBranch"), { close(); collapseBranch() },
        icon = { IconCollapseBranch(Modifier.size(12.dp), it) }) }

    if (deleteSubRows.isNotEmpty()) {
        add(false) { FloatingMenuDivider() }
        add(highlight = editable, danger = true, submenuId = "delete") {
            FloatingMenuSubmenuRow(
                label = tr("canvas.hierarchy.action.delete"),
                open = openSubmenu == "delete",
                onOpen = { if (editable) openSubmenu = "delete" },
                danger = true,
                icon = { IconTrash(Modifier.size(12.dp), it) },
            )
        }
    }

    val activeSubRows = when (openSubmenu) {
        "add" -> addSubRows
        "delete" -> deleteSubRows
        else -> emptyList()
    }

    MenuCascade {
        Column(Modifier.width(DEFORMER_MENU_WIDTH)) {
            FloatingMenuActionStrip(topActions, onHover = { openSubmenu = null })
            FloatingMenuDivider()
            GlidingColumn(
                modifier = Modifier.width(DEFORMER_MENU_WIDTH),
                count = rows.size,
                highlights = { rows[it].first },
                onHover = { idx ->
                    val next = submenuAtRow[idx]
                    if (next != openSubmenu) openSubmenu = next
                },
                dangers = { rows[it].second },
            ) { rows[it].third() }
        }
        MenuSecondLevel(openSubmenu.takeIf { activeSubRows.isNotEmpty() }, primaryWidth = DEFORMER_MENU_WIDTH) {
            GlidingColumn(
                modifier = Modifier.width(DEFORMER_SUBMENU_WIDTH),
                count = activeSubRows.size,
                highlights = { activeSubRows[it].first },
                dangers = { activeSubRows[it].second },
            ) { activeSubRows[it].third() }
        }
    }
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
