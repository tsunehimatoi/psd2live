/** Defines left-rail compound tool slots, last-used memory, flyout menus, and active tool variants. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.BrushShape
import io.github.psd2live.ui.CREATE_GROUP_TOOLS
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.DEFORM_BRUSH_TOOLS
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.GLUE_SUB_TOOL_LABELS
import io.github.psd2live.ui.MeshDeleteSubTool
import io.github.psd2live.ui.PAINTED_GROUP_KINDS
import io.github.psd2live.ui.PaintSelectShape
import io.github.psd2live.ui.PaintShape
import io.github.psd2live.ui.SkeletonEditSubTool
import io.github.psd2live.ui.SkeletonPoseSubTool
import io.github.psd2live.ui.WEIGHT_TOOLS
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuRow

/**
 * A single compound slot on the left hover-expanding canvas tool rail.
 *
 * Single-purpose tools (like [CanvasTool.MESH_POINT], [CanvasTool.MESH_DELETE], [CanvasTool.MESH_KNIFE])
 * occupy dedicated 1-tool slots so they are never mixed with selection or with each other.
 * Closely related siblings (e.g. Select / Lasso / Brush Select, or Push / Smooth / Inflate) share one slot
 * with a flyout corner marker and last-used tool memory.
 */
internal data class CanvasToolSlot(
    val id: String,
    val tools: List<CanvasTool>,
    val dividerBefore: Boolean = false,
)

/**
 * Returns the ordered left-rail slots for [mode]. Specialist tools (`INTERIOR`, `FEATURE`) appear only
 * when armed from their respective panels so the daily Rig rail stays compact.
 */
internal fun toolSlotsFor(mode: EditHierarchyMode, activeTool: CanvasTool? = null): List<CanvasToolSlot> = when (mode) {
    EditHierarchyMode.SELECT, EditHierarchyMode.DEFORM -> buildList {
        add(CanvasToolSlot("rig.select", listOf(CanvasTool.SELECT, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT)))
        add(CanvasToolSlot("rig.brush", listOf(CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE)))
        add(CanvasToolSlot("rig.path", listOf(CanvasTool.CREATE_DEFORM_PATH)))
        add(CanvasToolSlot("rig.create", listOf(CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION), dividerBefore = true))
        add(CanvasToolSlot("rig.glue", listOf(CanvasTool.GLUE)))
        if (activeTool == CanvasTool.INTERIOR || activeTool == CanvasTool.FEATURE) {
            add(CanvasToolSlot("rig.specialist", listOf(CanvasTool.INTERIOR, CanvasTool.FEATURE), dividerBefore = true))
        }
    }
    EditHierarchyMode.EDIT -> listOf(
        // Strictly separated mesh tools: Select/Move NEVER shares a slot with Add/Connect or Delete!
        CanvasToolSlot("edit.select", listOf(CanvasTool.SELECT, CanvasTool.LASSO_SELECT, CanvasTool.BRUSH_SELECT)),
        CanvasToolSlot("edit.add", listOf(CanvasTool.MESH_POINT)),
        CanvasToolSlot("edit.delete", listOf(CanvasTool.MESH_DELETE)),
        CanvasToolSlot("edit.knife", listOf(CanvasTool.MESH_KNIFE)),
        CanvasToolSlot("edit.refine", listOf(CanvasTool.SUBDIVIDE, CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE), dividerBefore = true),
        CanvasToolSlot("edit.split", listOf(CanvasTool.ARTMESH_SPLIT, CanvasTool.GLUE)),
    )
    EditHierarchyMode.SIMULATE -> listOf(
        CanvasToolSlot("sim.weight", listOf(CanvasTool.WEIGHT_PAINT, CanvasTool.WEIGHT_GRADIENT)),
        CanvasToolSlot("sim.obstacle", listOf(CanvasTool.SIM_OBSTACLE)),
        CanvasToolSlot("sim.collision", listOf(CanvasTool.SIM_COLLISION_PAINT)),
        CanvasToolSlot("sim.grain", listOf(CanvasTool.SIM_TEXTURE_DIRECTION)),
    )
    EditHierarchyMode.SKELETON -> listOf(
        CanvasToolSlot("skel.pose", listOf(CanvasTool.SKELETON_POSE)),
        CanvasToolSlot("skel.edit", listOf(CanvasTool.SKELETON_EDIT)),
    )
    EditHierarchyMode.PAINT -> listOf(
        CanvasToolSlot("paint.draw", listOf(CanvasTool.PAINT_BRUSH, CanvasTool.PAINT_PENCIL)),
        CanvasToolSlot("paint.erase", listOf(CanvasTool.PAINT_ERASER)),
        CanvasToolSlot("paint.blur", listOf(CanvasTool.PAINT_BLUR)),
        CanvasToolSlot("paint.fill", listOf(CanvasTool.PAINT_BUCKET, CanvasTool.PAINT_GRADIENT), dividerBefore = true),
        CanvasToolSlot("paint.pick", listOf(CanvasTool.PAINT_EYEDROPPER)),
        CanvasToolSlot("paint.select", listOf(CanvasTool.PAINT_SELECT), dividerBefore = true),
        CanvasToolSlot("paint.shape", listOf(CanvasTool.PAINT_SHAPE)),
        CanvasToolSlot("paint.transform", listOf(CanvasTool.PAINT_TRANSFORM)),
    )
}

/**
 * Left tool rail preserving PSD2Live's hover-expanding text+keycap animation (`CanvasOptionsRail`),
 * paired with compact compound slots and in-place flyout menus for multi-tool slots.
 */
@Composable
internal fun BoxScope.CanvasToolSlotRail(
    editor: CanvasEditor,
    keymap: Keymap,
    focus: () -> Unit,
) {
    val placingTool = when (editor.placement?.kind) {
        CreatePlacementKind.WARP -> CanvasTool.CREATE_WARP
        CreatePlacementKind.ROTATION -> CanvasTool.CREATE_ROTATION
        CreatePlacementKind.PATH -> CanvasTool.CREATE_DEFORM_PATH
        else -> null
    }
    val effectiveTool = placingTool ?: editor.tool
    val slots = toolSlotsFor(editor.hierarchyMode, effectiveTool)
    val remembered = remember { mutableStateMapOf<String, CanvasTool>() }
    var openFlyoutSlotId by remember { mutableStateOf<String?>(null) }

    // Keep last-used tool memory synced when a shortcut or menu activates any slot member.
    androidx.compose.runtime.SideEffect {
        slots.forEach { slot ->
            if (effectiveTool in slot.tools && remembered[slot.id] != effectiveTool) {
                remembered[slot.id] = effectiveTool
            }
        }
        if (openFlyoutSlotId != null && slots.none { it.id == openFlyoutSlotId }) {
            openFlyoutSlotId = null
        }
    }

    val glueWaiting = editor.glueMeshCount() != 2 && editor.tool != CanvasTool.GLUE

    CanvasOptionsRail(
        modifier = Modifier
            .align(Alignment.TopStart)
            .padding(start = 8.dp, top = 44.dp)
            .tutorialTarget(TutorialTargetId.CANVAS_TOOLBAR),
        leading = true,
        expandedWidth = 148.dp,
        pinned = openFlyoutSlotId != null,
        scrollable = true,
    ) {
        slots.forEach { slot ->
            if (slot.dividerBefore) RailDivider()
            val slotTool = remembered[slot.id]?.takeIf { it in slot.tools } ?: slot.tools.first()
            val isSelected = effectiveTool in slot.tools
            val isMulti = slot.tools.size > 1
            val creating = slotTool in CREATE_GROUP_TOOLS
            val waiting = slotTool == CanvasTool.GLUE && glueWaiting && !isMulti

            Box {
                RailItem(
                    label = tr("editor.tool.${slotTool.name.lowercase()}"),
                    selected = isSelected,
                    enabled = (if (creating) editor.editable else !editor.busy) && !waiting,
                    tooltip = if (waiting) tr("editor.glueNeedTwo", editor.glueMeshCount()) else null,
                    keyLabel = keymap.labelFor(when (slotTool) {
                        CanvasTool.PAINT_SHAPE -> editor.paintShape.action
                        else -> slotTool.action
                    }).orEmpty(),
                    keyCap = true,
                    hasSubmenu = isMulti,
                    onSecondaryClick = if (isMulti) {
                        { openFlyoutSlotId = if (openFlyoutSlotId == slot.id) null else slot.id }
                    } else null,
                    icon = { color ->
                        ToolIcon(
                            tool = slotTool,
                            color = color,
                            brushShape = if (slotTool == CanvasTool.BRUSH || slotTool == CanvasTool.WEIGHT_PAINT) editor.brushShape else null,
                            paintShape = if (slotTool == CanvasTool.PAINT_SHAPE) editor.paintShape else null,
                            skeletonEditSubTool = if (slotTool == CanvasTool.SKELETON_EDIT) editor.skeletonEditSubTool else null,
                            paintSelectShape = if (slotTool == CanvasTool.PAINT_SELECT) editor.paintSelectShape else null,
                        )
                    },
                    onClick = {
                        if (isMulti && isSelected) {
                            openFlyoutSlotId = if (openFlyoutSlotId == slot.id) null else slot.id
                        } else {
                            openFlyoutSlotId = null
                            editor.activateTool(slotTool)
                            focus()
                        }
                    },
                )

                if (isMulti) {
                    FloatingMenu(
                        expanded = openFlyoutSlotId == slot.id,
                        onDismiss = { openFlyoutSlotId = null; focus() },
                        width = 188.dp,
                        alignment = Alignment.TopEnd,
                    ) {
                        slot.tools.forEach { member ->
                            val memberWaiting = member == CanvasTool.GLUE && glueWaiting
                            val memberCreating = member in CREATE_GROUP_TOOLS
                            val memberKey = keymap.labelFor(when (member) {
                                CanvasTool.PAINT_SHAPE -> editor.paintShape.action
                                else -> member.action
                            }).orEmpty()
                            FloatingMenuRow(
                                label = tr("editor.tool.${member.name.lowercase()}"),
                                trailing = memberKey.takeIf { it.isNotEmpty() },
                                enabled = (if (memberCreating) editor.editable else !editor.busy) && !memberWaiting,
                                icon = { tint ->
                                    ToolIcon(
                                        tool = member,
                                        color = tint,
                                        brushShape = if (member == CanvasTool.BRUSH || member == CanvasTool.WEIGHT_PAINT) editor.brushShape else null,
                                        paintShape = if (member == CanvasTool.PAINT_SHAPE) editor.paintShape else null,
                                        skeletonEditSubTool = if (member == CanvasTool.SKELETON_EDIT) editor.skeletonEditSubTool else null,
                                        paintSelectShape = if (member == CanvasTool.PAINT_SELECT) editor.paintSelectShape else null,
                                    )
                                },
                                onClick = {
                                    remembered[slot.id] = member
                                    openFlyoutSlotId = null
                                    editor.activateTool(member)
                                    focus()
                                },
                            )
                        }
                    }
                }
            }
        }

        // Sub-variants of the active tool unfold cleanly below a strong divider.
        val slotTools = slots.flatMap { it.tools }.toSet()
        RailSlotVariants(editor.tool == CanvasTool.MESH_DELETE && CanvasTool.MESH_DELETE in slotTools, MeshDeleteSubTool.entries,
            { editor.meshDeleteSubTool == it }, { tr(it.labelKey) }, { color, sub -> MeshDeleteSubToolIcon(sub, color) },
            keys = { pickSlotKey(keymap, it) }) { sub -> editor.meshDeleteSubTool = sub; focus() }
        RailSlotVariants(editor.tool == CanvasTool.GLUE, GLUE_SUB_TOOL_LABELS.map { it.first }, { editor.glueSubTool == it },
            { tr(GLUE_SUB_TOOL_LABELS.first { p -> p.first == it }.second) }, { color, sub -> GlueSubToolIcon(subTool = sub, color = color) },
            keys = { pickSlotKey(keymap, it) }) { sub ->
            editor.glueSubTool = sub
            editor.activateTool(CanvasTool.GLUE)
            focus()
        }
        RailSlotVariants(editor.tool == CanvasTool.SKELETON_EDIT && CanvasTool.SKELETON_EDIT in slotTools, SkeletonEditSubTool.entries,
            { editor.skeletonEditSubTool == it }, { tr(it.labelKey) }, { color, sub -> SkeletonEditSubToolIcon(subTool = sub, color = color) },
            keys = { pickSlotKey(keymap, it) }) { sub -> editor.skeletonEditSubTool = sub; focus() }
        RailSlotVariants(editor.tool == CanvasTool.SKELETON_POSE && CanvasTool.SKELETON_POSE in slotTools, SkeletonPoseSubTool.entries,
            { editor.skeletonPoseSubTool == it }, { tr(it.labelKey) }, { color, sub -> SkeletonPoseSubToolIcon(sub, color) },
            keys = { pickSlotKey(keymap, it) }) { sub -> editor.skeletonPoseSubTool = sub; focus() }
        val tipKeys = editor.hierarchyMode != EditHierarchyMode.SIMULATE && !editor.deformLevelsShown()
        RailSlotVariants(editor.tool in DEFORM_BRUSH_TOOLS || editor.tool == CanvasTool.WEIGHT_PAINT, BrushShape.entries,
            { editor.brushShape == it }, { tr(it.labelKey) }, { color, shape -> BrushShapeIcon(shape = shape, color = color) },
            keys = { if (tipKeys) pickSlotKey(keymap, it) else "" }) { shape -> editor.brushShape = shape; focus() }
        RailSlotVariants(editor.hierarchyMode == EditHierarchyMode.PAINT && editor.tool == CanvasTool.PAINT_SHAPE, PaintShape.entries,
            { editor.paintShape == it }, { tr(it.labelKey) }, { color, shape -> PaintShapeIcon(shape = shape, color = color) },
            keys = { keymap.labelFor(PaintShape.entries[it].action).orEmpty() }) { shape -> editor.selectPaintShape(shape); focus() }
        RailSlotVariants(editor.hierarchyMode == EditHierarchyMode.PAINT && editor.tool == CanvasTool.PAINT_SELECT, PaintSelectShape.entries,
            { editor.paintSelectShape == it }, { tr(it.labelKey) }, { color, shape -> PaintSelectShapeIcon(shape = shape, color = color) },
            keys = { pickSlotKey(keymap, it) }) { shape -> editor.paintSelectShape = shape; focus() }
        RailSlotVariants(editor.hierarchyMode == EditHierarchyMode.SIMULATE && editor.tool in WEIGHT_TOOLS, PAINTED_GROUP_KINDS, { editor.weightGroupKind == it },
            { tr("sim.group.${it.jsonName}") }, { _, kind -> VertexGroupKindIcon(kind = kind, color = vertexGroupKindColor(kind)) },
            keys = { pickSlotKey(keymap, it) }) { kind ->
            editor.weightGroupKind = kind
            if (editor.tool !in WEIGHT_TOOLS) editor.activateTool(CanvasTool.WEIGHT_PAINT)
            focus()
        }
    }
}

@Composable
private fun <T> CanvasRailScope.RailSlotVariants(
    visible: Boolean,
    choices: List<T>,
    selected: (T) -> Boolean,
    label: (T) -> String,
    icon: @Composable (androidx.compose.ui.graphics.Color, T) -> Unit,
    keys: (Int) -> String,
    onPick: (T) -> Unit,
) {
    if (!visible) return
    RailDivider(strong = true)
    choices.forEachIndexed { i, choice ->
        RailItem(
            label = label(choice),
            selected = selected(choice),
            keyLabel = keys(i),
            icon = { color -> icon(color, choice) },
            onClick = { onPick(choice) },
        )
    }
}

private fun pickSlotKey(keymap: Keymap, index: Int): String =
    ShortcutAction.pickActions.getOrNull(index)?.let(keymap::labelFor).orEmpty()
