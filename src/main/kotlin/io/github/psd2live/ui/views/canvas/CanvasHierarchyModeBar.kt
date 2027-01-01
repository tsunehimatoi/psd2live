/**
 * Top-left floating hierarchy mode bar with mode switcher, deformation levels, simulate/skeleton extras, and target badges.
 */
package io.github.psd2live.ui.views

import io.github.psd2live.document.*



import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlin.math.*
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.ui.views.texture.AccentButton
import io.github.psd2live.ui.views.texture.BarChip
import io.github.psd2live.ui.views.texture.BarDivider
import io.github.psd2live.ui.views.texture.FloatingBar
import io.github.psd2live.ui.views.tooloptions.ModeBarToolOptions
import io.github.psd2live.ui.tooloptions.topOptions
import io.github.psd2live.ui.theme.Motion

/** The chord of the number key that picks choice [index] (0-based), or nothing when it is unbound. */
internal fun pickKey(keymap: Keymap, index: Int): String =
    ShortcutAction.pickActions.getOrNull(index)?.let(keymap::labelFor).orEmpty()

@Composable
internal fun ModeBarSlot(
    visible: Boolean,
    fastFade: Boolean = false,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = expandHorizontally(
            animationSpec = tween(durationMillis = Motion.Expand, easing = FastOutSlowInEasing),
            expandFrom = Alignment.Start,
        ) + fadeIn(animationSpec = tween(if (fastFade) Motion.Fade else Motion.Fold)),
        exit = shrinkHorizontally(
            animationSpec = tween(durationMillis = Motion.Fold, easing = FastOutSlowInEasing),
            shrinkTowards = Alignment.Start,
        ) + fadeOut(animationSpec = tween(if (fastFade) Motion.Quick else Motion.Fade)),
    ) {
        content()
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BoxScope.HierarchyModeBar(
    editor: CanvasEditor,
    selectedLayerId: String?,
    selectedDeformerId: String?,
    showBreadcrumb: Boolean = false,
    focus: () -> Unit,
    onWidth: (Int) -> Unit = {},
) {
    val colors = LocalToolColors.current
    // Resolve from the selection keys passed by the parent so the badge tracks picks immediately,
    // not only when hover recomposes this bar.
    val target = editor.target(layerId = selectedLayerId, deformerId = selectedDeformerId)
    val targetLabel = target?.geometry?.name ?: target?.id

    FloatingBar(
        Modifier
            .align(Alignment.TopStart)
            .padding(start = 8.dp, top = 8.dp)
            .onSizeChanged { onWidth(it.width) }
            .tutorialTarget(TutorialTargetId.MODE_BAR),
    ) {
        // The mode menu: every mode, Preview included, behind one button (Blender's mode dropdown).
        CanvasModeMenu(
            keymap = editor.state.keymap,
            current = CanvasModeChoice.of(editor.hierarchyMode),
            // A mode asked for before there was anything to work on: it reads as waiting rather than
            // as in force, which is what the canvas is doing until a part is picked.
            waiting = editor.deferredMode?.mode?.let { CanvasModeChoice.of(it) },
            enabled = !editor.busy,
            modifier = Modifier
                .tutorialTarget(TutorialTargetId.EDIT_TAB)
                .tutorialTarget(TutorialTargetId.PREVIEW_TAB),
            onSelect = { choice ->
                editor.chooseCanvasMode(choice)
                focus()
            },
            onMenuClosed = focus,
        )

        // 1 2 3 deformation level expansion animation
        // Only a warp keys its levels apart - 1 its grid points, 2 its Bezier handles - so only a warp shows them.
        ModeBarSlot(visible = editor.deformLevelsShown()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                BarDivider()
                (1..2).map { lvl ->
                    val key = pickKey(editor.state.keymap, lvl - 1)
                    lvl to (tr("editor.level.$lvl.desc") + if (key.isEmpty()) "" else "  ($key)")
                }.forEach { (lvl, tooltip) ->
                    BarChip(
                        label = tr("editor.level.$lvl"),
                        selected = lvl in editor.editLevels,
                        tooltip = tooltip,
                        onClick = {
                            editor.toggleEditLevel(lvl)
                            focus()
                        },
                    )
                }
            }
        }

        // Edit mode: warp grid badge only. Mesh topology actions are on the canvas context menu.
        ModeBarSlot(visible = editor.hierarchyMode == EditHierarchyMode.EDIT && target?.kind == "warp") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                BarDivider()
                val warpRows = target?.geometry?.rows ?: 4
                val warpCols = target?.geometry?.columns ?: 4
                Text(
                    text = tr("editor.warpGrid", warpRows, warpCols),
                    fontSize = 11.sp,
                    color = colors.textMuted,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }

        // Simulate: the group the weight tools write, and the live simulation of the meshes in hand.
        ModeBarSlot(visible = editor.hierarchyMode == EditHierarchyMode.SIMULATE) {
            SimulateModeExtras(editor, focus)
        }

        // Skeleton: the one action each tool needs within reach of the canvas.
        ModeBarSlot(visible = editor.hierarchyMode == EditHierarchyMode.SKELETON) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BarDivider()
                if (editor.skeletonDraft != null) {
                    AccentButton(tr("skeleton.panel.done"), onClick = { editor.finishSkeletonEdit(); focus() })
                } else {
                    BarChip(
                        label = tr("animation.resetPose"),
                        selected = false,
                        onClick = { editor.resetSkeletonPose(); focus() },
                        enabled = editor.bakedSkeleton != null,
                    )
                }
            }
        }

        // Temporary place-then-confirm session name (warp / rotation / path / layer import).
        val session = editor.placement
        ModeBarSlot(visible = session != null, fastFade = true) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                BarDivider()
                SessionNameChip(
                    text = when (session?.kind) {
                        CreatePlacementKind.WARP -> tr("editor.tool.create_warp")
                        CreatePlacementKind.ROTATION -> tr("editor.tool.create_rotation")
                        CreatePlacementKind.PATH -> tr("editor.pathDeform")
                        null -> ""
                    },
                )
            }
        }

        // Conditional actionable off-key warning chip (hidden in all normal states — zero jargon badges!).
        val offKey = editor.isTargetOffKey()
        ModeBarSlot(visible = offKey, fastFade = true) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                BarDivider()
                BarChip(
                    label = tr("editor.offKeySnapChip"),
                    selected = false,
                    tooltip = tr("editor.keyform.offKey"),
                    onClick = {
                        editor.snapSelectedTargetToNearestKey()
                        focus()
                    },
                )
            }
        }

        // The tool's element mode and the confirm and cancel of a step in hand.
        ModeBarSlot(visible = topOptions(editor).isNotEmpty(), fastFade = true) {
            ModeBarToolOptions(editor, focus)
        }

        // Current edit target badge — shown when multi-mesh edit needs per-mesh color tags or
        // when the top-center hierarchy breadcrumb is hidden (e.g. session bar active or unmeshed target).
        val editMeshes = editor.editMeshTargets()
        val meshColors = editor.editMeshColors()
        val showMultiMeshBadge = editMeshes.size > 1 && meshColors.isNotEmpty()
        val showFallbackTargetBadge = targetLabel != null &&
            (showMultiMeshBadge || !hasCanvasBreadcrumb(editor, selectedLayerId, selectedDeformerId, showBreadcrumb))
        ModeBarSlot(visible = showFallbackTargetBadge, fastFade = true) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                BarDivider()
                // Edit holding several meshes names each one in the colour it is drawn in on the canvas;
                // with two, that is glue side A then B.
                if (showMultiMeshBadge) {
                    editMeshes.forEach { mesh ->
                        val color = meshColors[mesh.id] ?: colors.textMuted
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 3.dp),
                        ) {
                            Box(Modifier.size(7.dp).background(color, CircleShape))
                            Text(
                                text = editor.meshLabel(mesh.id),
                                fontSize = 10.5.sp,
                                color = color,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 4.dp).widthIn(max = 140.dp),
                            )
                        }
                    }
                } else {
                    Text(
                        text = targetLabel.orEmpty(),
                        fontSize = 10.5.sp,
                        color = colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun SessionNameChip(text: String) {
    val colors = LocalToolColors.current
    Text(
        text = text,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = colors.accent,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(colors.accent.copy(alpha = 0.16f))
            .border(0.5.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}

/**
 * Simulate mode's strip: the vertex group the weight tools write, with its kind's colour, then the
 * simulation of the meshes in hand - create one, or run it live and restart it.
 */
@Composable
internal fun SimulateModeExtras(editor: CanvasEditor, focus: () -> Unit) {
    val colors = LocalToolColors.current
    val viewModel = editor.viewModel
    val state = editor.state
    val meshes = editor.editMeshTargets().map { it.id }.toSet()
    val simulation = io.github.psd2live.core.sim.SimulationCatalog.entries(state.rigEdits).firstOrNull { edit -> edit.targets.any { it in meshes } }
        ?: io.github.psd2live.core.sim.SimulationCatalog.entries(state.rigEdits).firstOrNull()
    val live = simulation != null && state.simulationPreviewId == simulation.id
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BarDivider()
        VertexGroupKindIcon(editor.weightGroupKind, vertexGroupKindColor(editor.weightGroupKind), size = 12.dp)
        Text(
            text = tr("sim.group.${editor.weightGroupKind.jsonName}"),
            fontSize = 10.5.sp,
            color = colors.textMuted,
            maxLines = 1,
            modifier = Modifier.padding(end = 2.dp),
        )
        BarDivider()
        if (simulation == null) {
            BarChip(
                label = tr("sim.newCloth"),
                selected = false,
                onClick = { viewModel.createSimulationFromSelection(io.github.psd2live.algorithms.simulation.SimKind.CLOTH); focus() },
                enabled = meshes.isNotEmpty(),
            )
            BarChip(
                label = tr("sim.newHair"),
                selected = false,
                onClick = { viewModel.createSimulationFromSelection(io.github.psd2live.algorithms.simulation.SimKind.HAIR); focus() },
                enabled = meshes.isNotEmpty(),
            )
        } else {
            BarChip(
                label = tr("sim.previewReference"),
                selected = live,
                onClick = { viewModel.setSimulationPreview(if (live) null else simulation.id); focus() },
            )
            if (live) {
                BarChip(tr("sim.restartShort"), selected = false, onClick = { viewModel.restartSimulationPreview(); focus() })
            }
        }
    }
}

/** One colour per vertex group kind, shared by the mode strip and the canvas. */
internal fun vertexGroupKindColor(kind: io.github.psd2live.rig.model.VertexGroupKind): Color = when (kind) {
    io.github.psd2live.rig.model.VertexGroupKind.PIN -> Color(0xFFE0564B)
    io.github.psd2live.rig.model.VertexGroupKind.STIFFNESS -> Color(0xFF5B8DEF)
    io.github.psd2live.rig.model.VertexGroupKind.MASS -> Color(0xFFB07BE0)
    io.github.psd2live.rig.model.VertexGroupKind.DAMPING -> Color(0xFF3FBCD6)
    io.github.psd2live.rig.model.VertexGroupKind.WIND -> Color(0xFF7FD4F0)
    io.github.psd2live.rig.model.VertexGroupKind.BONE -> Color(0xFFEAC569)
    io.github.psd2live.rig.model.VertexGroupKind.GOAL -> Color(0xFF3FC46B)
}
