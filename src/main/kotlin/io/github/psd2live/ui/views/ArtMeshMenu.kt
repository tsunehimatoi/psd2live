package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.referenceConversion
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.utils.NativeFilePicker
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import io.github.psd2live.rig.model.Drawable
import kotlin.math.roundToInt

/** The hierarchy's ArtMesh menu uses the same shell, rows and conversion position as [ReferenceMenu]. */
@Composable
internal fun ArtMeshMenu(
    drawable: Drawable,
    layerId: String?,
    parentId: String?,
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
    close: () -> Unit,
    onRequestSetOrder: ((String, String, Float, Float, Boolean) -> Unit)? = null,
    onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
    /** How many layers the hierarchy has selected; the rows below still act on this row's layer only. */
    selectionCount: Int = 1,
    onOpenMaskPopover: (() -> Unit)? = null,
) {
    val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
    val rows = mutableListOf<Triple<Boolean, Boolean, @Composable () -> Unit>>()
    fun add(highlight: Boolean = true, danger: Boolean = false, content: @Composable () -> Unit) { rows += Triple(highlight, danger, content) }
    fun section(key: String) = add(false) { FloatingMenuSection(tr(key)) }
    add(false) { FloatingMenuSection(drawable.name) }
    if (selectionCount > 1) add(false) { FloatingMenuSection(tr("canvas.hierarchy.menuScopeSingle", selectionCount)) }
    if (layerId != null) {
        add(highlight = state.referenceConversion(layerId).enabled) { ReferenceConversionMenuRow(layerId, state, viewModel, close) }
        section("canvas.hierarchy.menuView")
        val isolated = state.isolatedLayerId == layerId
        val visible = state.isLayerVisible(layerId)
        add { FloatingMenuRow(tr(if (isolated) "canvas.hierarchy.unsoloLayer" else "canvas.hierarchy.soloLayer"),
            { close(); viewModel.isolateLayer(layerId) }, selected = isolated, trailing = "SOLO".takeIf { isolated },
            icon = { IconEye(true, Modifier.size(12.dp), it) }) }
        add { FloatingMenuRow(tr(if (visible) "canvas.hierarchy.hideLayer" else "canvas.hierarchy.showLayer"),
            { close(); viewModel.toggleLayerVisibility(layerId) }, icon = { IconEye(visible, Modifier.size(12.dp), it) }) }
        section("canvas.hierarchy.menuAdd")
        add(highlight = editable) { FloatingMenuRow(tr("editor.treeAddWarpParent"),
            { close(); onRequestCreate?.invoke(CreatePlacementKind.WARP, CreateRelation.AS_PARENT, false, drawable.id.raw) },
            enabled = editable, icon = { IconWarpDeformer(it, Modifier.size(12.dp)) }) }
        add(highlight = editable) { FloatingMenuRow(tr("editor.treeAddRotationParent"),
            { close(); onRequestCreate?.invoke(CreatePlacementKind.ROTATION, CreateRelation.AS_PARENT, false, drawable.id.raw) },
            enabled = editable, icon = { IconRotationDeformer(Modifier.size(12.dp), it) }) }
        if (drawable.mesh != null) {
            val swung = io.github.psd2live.core.SwingCatalog.entries(state.rigEdits).any { swing -> swing.targets.any { it == drawable.id.raw || it == drawable.parentDeformerId?.raw } }
            add(highlight = editable) { FloatingMenuRow(tr(if (swung) "swing.menuEdit" else "swing.menu"),
                { close(); viewModel.beginSwing(listOf(drawable.id.raw)) }, enabled = editable,
                icon = { IconWarpDeformer(it, Modifier.size(12.dp)) }) }
            add(highlight = editable) { FloatingMenuRow(tr("editor.treeAddPath"),
                { close(); onRequestCreate?.invoke(CreatePlacementKind.PATH, CreateRelation.AS_CHILD, false, drawable.id.raw) },
                enabled = editable, icon = { IconDeformPath(Modifier.size(12.dp), it) }) }
        }
        add(highlight = editable) { FloatingMenuRow(tr("canvas.hierarchy.importLayer"), {
            close()
            val picked = NativeFilePicker.chooseTransparentImages()
            if (picked.isNotEmpty()) viewModel.importLayersFromFiles(picked, ImageLayerInsertion(parentId, drawable.id.raw))
        }, enabled = editable, icon = { IconSelectionBounds(it, Modifier.size(12.dp)) }) }
        if (drawable.mesh != null) {
            section("canvas.hierarchy.maskMenuSection")
            val preview = state.previewModel
            val authoredMask = preview?.rig?.authoredMasksOf(drawable) ?: drawable
            val hasMasks = authoredMask.maskedBy.isNotEmpty()
            if (onOpenMaskPopover != null) {
                add(highlight = editable) {
                    FloatingMenuRow(
                        label = tr("canvas.hierarchy.maskMenuManage"),
                        onClick = { close(); onOpenMaskPopover() },
                        enabled = editable,
                        trailing = authoredMask.maskedBy.size.takeIf { it > 0 }?.toString(),
                        icon = { if (authoredMask.invertMask) IconInvertMask(Modifier.size(12.dp), it) else IconClipMask(Modifier.size(12.dp), it) },
                    )
                }
            }
            add(highlight = editable) {
                FloatingMenuRow(
                    label = tr("inspector.pickClipFromCanvas"),
                    onClick = { close(); viewModel.beginClipMaskPick(drawable.id.raw) },
                    enabled = editable,
                    icon = { IconMaskSource(Modifier.size(12.dp), it) },
                )
            }
            if (hasMasks) {
                add(highlight = editable) {
                    FloatingMenuRow(
                        label = tr(if (authoredMask.invertMask) "canvas.hierarchy.maskMenuSwitchNormal" else "canvas.hierarchy.maskMenuSwitchInvert"),
                        onClick = { close(); viewModel.setInvertMask(listOf(drawable.id.raw), !authoredMask.invertMask) },
                        enabled = editable,
                        icon = { if (authoredMask.invertMask) IconClipMask(Modifier.size(12.dp), it) else IconInvertMask(Modifier.size(12.dp), it) },
                    )
                }
                add(highlight = editable) {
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
                    add(highlight = editable) {
                        FloatingMenuRow(
                            label = tr("canvas.hierarchy.maskMenuClipOthersHere", otherSelectedDrawables.size),
                            onClick = { close(); viewModel.applyClipMask(otherSelectedDrawables, drawable.id.raw, replace = false, invert = false) },
                            enabled = editable,
                            icon = { IconClipMask(Modifier.size(12.dp), it) },
                        )
                    }
                    add(highlight = editable) {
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
                    add(highlight = editable) {
                        FloatingMenuRow(
                            label = tr("canvas.hierarchy.maskMenuClearSelected", allSelectedDrawables.size),
                            onClick = { close(); viewModel.clearClipMasks(allSelectedDrawables) },
                            enabled = editable,
                            icon = { IconClose(Modifier.size(10.dp), it) },
                        )
                    }
                }
            }
            section("hitArea.menuSection")
            hitAreaMenuRows(drawable, state, viewModel, editable, close) { highlight, content -> add(highlight, content = content) }
        }
        section("canvas.hierarchy.menuSettings")
        add(highlight = editable && drawable.mesh != null) { FloatingMenuRow(if (viewModel.depthSplitMiddleIds(drawable.id.raw).isNotEmpty())
            tr("editor.depthSplit.quick", drawable.name) else tr("editor.depthSplit.menu"),
            { close(); viewModel.requestDepthSplit(drawable.id.raw) }, enabled = editable && drawable.mesh != null,
            icon = { IconDrawOrder(Modifier.size(12.dp), it) }) }
        val order = state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder)
        val ownLayer = layerId?.takeUnless { state.previewModel?.rig?.copiedDrawableIds?.contains(drawable.id.raw) == true }
        val overridden = ownLayer in state.drawOrderOverrides || drawable.id.raw in state.drawOrderOverrides
        add(highlight = editable) { FloatingMenuRow(tr("canvas.hierarchy.setDrawOrder"),
            { close(); onRequestSetOrder?.invoke(ownLayer ?: drawable.id.raw, drawable.name, order, drawable.drawOrder, overridden) },
            selected = overridden, enabled = editable, trailing = order.roundToInt().toString(),
            icon = { IconDrawOrder(Modifier.size(12.dp), it) }) }
        if (overridden) add(highlight = editable) { FloatingMenuRow(tr("canvas.drawOrder.reset"),
            { close(); viewModel.resetLayerDrawOrder(ownLayer ?: drawable.id.raw) }, enabled = editable,
            icon = { IconReset(Modifier.size(12.dp), it) }) }
        val canCheckMesh = editable && drawable.mesh != null && state.canCheckMeshSplits
        add(highlight = canCheckMesh) { FloatingMenuRow(tr("canvas.hierarchy.splitMeshComponents"),
            { close(); viewModel.requestMeshSplit(layerId) }, enabled = canCheckMesh,
            icon = { IconMeshWireframe(it, Modifier.size(12.dp)) }) }
        val vectorMaterial = state.layout.layerMaterials[layerId]?.let(state.layout.materials::item)
            ?.takeIf { it.kind == io.github.psd2live.project.MaterialKind.VECTOR }
        val linkedMaterial = state.layout.layerMaterials[layerId]?.let(state.layout.materials::item)
        val restore = linkedMaterial?.hdOriginal != null
        if (ownLayer != null) add { FloatingMenuRow(tr("svg.order.title"), { close(); viewModel.showSvgOrder(layerId = ownLayer) }) }
        if (layerId in state.layout.hdCandidates) {
            add { FloatingMenuRow(tr("layers.hd.compare"), { close(); viewModel.showHdComparison(layerId) }) }
        }
        if ((vectorMaterial == null || restore) && ownLayer != null) {
            add(highlight = editable) { FloatingMenuRow(tr(if (restore) "layers.hd.restore" else "layers.hd.upgrade"),
                { close(); viewModel.vectorizeHd(layerId, restore) }, enabled = editable) }
        }
        val rasterIds = state.previewModel?.analysis?.source?.layers.orEmpty().map { it.id.raw }.filter { id ->
            id !in state.deletedLayerIds && id !in state.layout.referenceLayerIds &&
                state.layout.layerMaterials[id]?.let(state.layout.materials::item)?.let { it.kind == io.github.psd2live.project.MaterialKind.VECTOR || it.hdOriginal != null } != true
        }
        val selectedRasters = rasterIds.filter { it in state.selectedLayerIds }
        if (selectedRasters.size > 1) add { FloatingMenuRow(tr("layers.hd.measureSelection", selectedRasters.size),
            { close(); viewModel.measureHdLayers(selectedRasters) }, enabled = editable) }
        if (rasterIds.size > 1) add { FloatingMenuRow(tr("layers.hd.measureProject", rasterIds.size),
            { close(); viewModel.measureHdLayers(rasterIds) }, enabled = editable) }
        val recommendedIds = rasterIds + state.layout.hdReports.keys.filter { id ->
            id !in state.deletedLayerIds && id !in state.layout.referenceLayerIds &&
                state.layout.hdReports[id]?.get("status") == kotlinx.serialization.json.JsonPrimitive("preview")
        }
        if (recommendedIds.isNotEmpty()) add { FloatingMenuRow(tr("layers.hd.applyProject", recommendedIds.size),
            { close(); viewModel.measureHdLayers(recommendedIds, applyRecommended = true) }, enabled = editable) }
        val activeHd = state.layout.layerMaterials.filter { (id, material) -> id !in state.deletedLayerIds &&
            state.layout.materials.item(material)?.hdOriginal != null }.keys
        if (activeHd.isNotEmpty()) add { FloatingMenuRow(tr("layers.hd.restoreProject", activeHd.size),
            { close(); viewModel.restoreHdLayers(activeHd) }, enabled = editable) }
        if (linkedMaterial != null && state.layout.canSetResolution(linkedMaterial)) {
            add(highlight = editable) { FloatingMenuRow(tr("materials.menu.resolution"),
                { close(); viewModel.requestSvgResolution(linkedMaterial.id) }, enabled = editable,
                trailing = "${linkedMaterial.raster.width}×${linkedMaterial.raster.height}",
                icon = { IconSelectionBounds(it, Modifier.size(12.dp)) }) }
        }
        val enhanceIds = if (layerId in state.selectedLayerIds && state.selectedLayerIds.size > 1) {
            state.selectedLayerIds
        } else {
            setOf(layerId)
        }
        add(highlight = editable) { FloatingMenuRow(tr("enhance.menu.selectedLayers", enhanceIds.size),
            { close(); viewModel.openTextureEnhance(io.github.psd2live.application.assetbridge.EnhanceScope.Layers(enhanceIds)) },
            enabled = editable, icon = { IconSelectionBounds(it, Modifier.size(12.dp)) }) }
        if (vectorMaterial != null) {
            add(highlight = editable) { FloatingMenuRow(tr("layers.menu.splitSvg"),
                { close(); viewModel.requestSvgSplit(vectorMaterial.id, layerId) }, enabled = editable,
                icon = { IconMeshWireframe(it, Modifier.size(12.dp)) }) }
        }
        objectRows(drawable, state, viewModel, editable, close, ::add)
        add(highlight = editable, danger = true) { FloatingMenuRow(tr("canvas.hierarchy.deleteLayer"),
            { close(); viewModel.deleteLayer(layerId) }, enabled = editable,
            danger = true, icon = { IconTrash(Modifier.size(12.dp), it) }) }
    }
    GlidingColumn(Modifier.width(236.dp), rows.size, { rows[it].first }, dangers = { rows[it].second }) { rows[it].third() }
}

/**
 * Copy, paste and mesh duplication for the mesh a menu is about: copy takes the hierarchy's selection when this mesh is
 * in it, paste places the copies beside their originals, and duplication copies this mesh's topology onto the other
 * selected meshes.
 */
internal fun objectRows(drawable: Drawable, state: PSD2LiveState, viewModel: PSD2LiveViewModel, editable: Boolean, close: () -> Unit,
                        add: (Boolean, Boolean, @Composable () -> Unit) -> Unit) {
    val self = "mesh:${drawable.id.raw}"
    val selection = viewModel.selectedObjectTargets()
    val targets = viewModel.meshDuplicationTargets(drawable.id.raw)
    add(false, false) { FloatingMenuSection(tr("objectOps.section")) }
    add(true, false) { FloatingMenuRow(tr("objectOps.copy"), { close(); viewModel.copyObjects(if (self in selection) selection else listOf(self)) },
        trailing = state.keymap.labelFor(ShortcutAction.COPY), icon = { GridIcon(Modifier.size(12.dp), it) { copySheets() } }) }
    val canPaste = editable && viewModel.objectClipboard.isNotEmpty()
    add(canPaste, false) { FloatingMenuRow(tr("objectOps.paste"), { close(); viewModel.pasteObjects() }, enabled = canPaste,
        trailing = state.keymap.labelFor(ShortcutAction.PASTE), icon = { GridIcon(Modifier.size(12.dp), it) { pasteBoard() } }) }
    if (drawable.mesh != null && targets.isNotEmpty() && self in selection) add(editable, false) {
        FloatingMenuRow(tr("objectOps.duplicateMesh", targets.size), { close(); viewModel.duplicateMesh(drawable.id.raw, targets) },
            enabled = editable, icon = { IconMeshWireframe(it, Modifier.size(12.dp)) })
    }
}

