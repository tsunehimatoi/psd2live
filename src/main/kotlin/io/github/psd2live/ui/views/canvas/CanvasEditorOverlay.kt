/**
 * Root Compose overlay over the edit canvas hosting mesh/gizmo drawing, tool bars, pick menu, and session strips.
 */
package io.github.psd2live.ui.views

import io.github.psd2live.document.*


import io.github.psd2live.document.CanvasViewport

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.*
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.MeshWireframeScope
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.tooloptions.ToolOptionsBar
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun BoxScope.CanvasEditorOverlay(
    editor: CanvasEditor,
    viewport: CanvasViewport = CanvasViewport(1.0, 0.0, 0.0, 1f, 1f),
    // Draw-size viewport. The composed [viewport] can still be the pre-resize centering for a frame
    // after a dock change; points have to be projected with the canvas they are painted on.
    viewportFor: (IntSize) -> CanvasViewport = { viewport },
    // Root position of the canvas. Passed so a sidebar or log toggle cannot skip this overlay:
    // zoom and pan are unchanged, and a skipped draw leaves the mesh points at the old place.
    placementOrigin: Offset = Offset.Zero,
    // The window compositor draws the overlay over the edit canvas's artwork when that is composited ([CompositedCanvas]).
    gpu: io.github.psd2live.render.WindowGpu? = null,
    gpuViewId: String = "",
    gpuLayer: String? = null,
    composited: Boolean = false,
    placementOriginState: androidx.compose.runtime.State<Offset> = androidx.compose.runtime.rememberUpdatedState(placementOrigin),
    liveVersion: () -> Long = {
        ((editor.viewModel.parameterScrubVersion * 31L + editor.viewModel.livePoseVersion) * 31L +
            editor.overlayDrawVersion) * 31L +
            editor.simObstacleTool.liveVersion * 31L + editor.simCollisionPaintTool.liveVersion * 17L + editor.simTextureDirectionTool.liveVersion
    },
    observeFallback: () -> Unit = { editor.observeLiveDrawFallback() },
    viewModel: PSD2LiveViewModel,
    keymap: Keymap,
    // Selection must be parameters: Compose may skip this overlay when only StateFlow selection
    // changes (editor/viewport/keymap are stable). Hovering the mode bar previously forced a
    // recomposition; reading these keys updates the target label as soon as a pick lands.
    selectedLayerId: String? = null,
    selectedLayerIds: Set<String> = emptySet(),
    selectedDeformerId: String? = null,
    showEditMesh: Boolean = true,
    meshWireframeScope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
    showRotation: Boolean = true,
    showGuides: Boolean = false,
    showBreadcrumb: Boolean = false,
    focus: () -> Unit
) {
    val colors = LocalToolColors.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)
    val scratch = remember { OverlayDrawScratch() }

    // The drag guide, press point to pointer, is drawn while points are carried. On the release it stays
    // where the drag ended and fades, rather than blinking out the moment the pointer stops.
    val guiding by remember(editor) {
        derivedStateOf { editor.inGesture && !editor.hasMarquee && editor.selection.values.any { it.isNotEmpty() } }
    }
    val guideFade = remember { Animatable(0f) }
    var guideEnd by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(guiding) {
        if (guiding) {
            guideEnd = null
            guideFade.snapTo(1f)
        } else {
            guideEnd = editor.cursor
            guideFade.animateTo(0f, tween(durationMillis = Motion.Expand, easing = FastOutSlowInEasing))
        }
    }

    // Over the artwork's hole, which that canvas cleared already.
    CompositedCanvas(Modifier.fillMaxSize(), gpu, gpuViewId, composited, placementOriginState,
        order = 1, clear = false, layer = gpuLayer, liveVersion = liveVersion) {
        if (!composited) observeFallback()
        // placementOrigin changes when the dock moves this canvas. The read keeps the draw from
        // being reused at the previous window position.
        placementOrigin.x
        val viewport = viewportFor(IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)))
        editor.viewport = viewport
        val target = editor.target(layerId = selectedLayerId, deformerId = selectedDeformerId)
        val pathEditable = target?.kind == "mesh" && (
            editor.tool == CanvasTool.CREATE_DEFORM_PATH ||
                editor.drawingPath ||
                (editor.paths().isNotEmpty() && (
                    editor.hierarchyMode == EditHierarchyMode.DEFORM ||
                        editor.hierarchyMode == EditHierarchyMode.EDIT
                    ))
            )
        val currentTarget = editor.target() ?: target
        drawCanvasOverlayMeshAndFocus(
            editor = editor,
            viewport = viewport,
            colors = colors,
            textMeasurer = textMeasurer,
            scratch = scratch,
            target = target,
            currentTarget = currentTarget,
            selectedLayerId = selectedLayerId,
            selectedLayerIds = selectedLayerIds,
            showEditMesh = showEditMesh,
            meshWireframeScope = meshWireframeScope,
            showRotation = showRotation,
            guiding = guiding,
            guideFadeValue = guideFade.value,
            guideEnd = guideEnd,
        )
        drawCanvasOverlayToolGizmos(
            editor = editor,
            viewModel = viewModel,
            viewport = viewport,
            colors = colors,
            textMeasurer = textMeasurer,
            target = target,
            currentTarget = currentTarget,
            pathEditable = pathEditable,
        )
    }
    // The armature is only open for editing with Skeleton mode's Edit tool.
    val skeleton = editor.skeletonDraft?.takeIf { editor.skeletonSelected && editor.hierarchyMode == EditHierarchyMode.SKELETON }
    if (skeleton != null) {
        CanvasOverlaySkeletonEditLayer(
            editor = editor,
            skeleton = skeleton,
            viewportFor = viewportFor,
            colors = colors,
            gpu = gpu,
            gpuViewId = gpuViewId,
            gpuLayer = gpuLayer,
            composited = composited,
            placementOriginState = placementOriginState,
            liveVersion = liveVersion,
            observeFallback = observeFallback,
            focus = focus,
        )
    }

    if (skeleton == null && editor.posing()) {
        SkeletonPoseLayer(
            editor = editor,
            viewport = viewport,
            viewportFor = viewportFor,
            gpu = gpu,
            gpuViewId = if (gpuViewId.isNotEmpty()) "$gpuViewId/skeleton" else "",
            gpuLayer = gpuLayer,
            composited = composited,
            placementOriginState = placementOriginState,
            liveVersion = liveVersion,
            observeFallback = observeFallback,
        )
    } else if (skeleton == null && (editor.isRigMode || editor.inlinePoseAvailable()) && editor.bakedSkeleton != null &&
        editor.state.showSkeleton) {
        // Object mode shows the bones faintly so they can be clicked, which is how the skeleton is picked.
        SkeletonPoseLayer(
            editor = editor,
            viewport = viewport,
            viewportFor = viewportFor,
            passive = true,
            gpu = gpu,
            gpuViewId = if (gpuViewId.isNotEmpty()) "$gpuViewId/skeleton" else "",
            gpuLayer = gpuLayer,
            composited = composited,
            placementOriginState = placementOriginState,
            liveVersion = liveVersion,
            observeFallback = observeFallback,
        )
    }

    // The session is opened here rather than in composition: the bars only ever read it, and one opened while
    // they draw would be a state write during composition.
    LaunchedEffect(editor.state.selectedLayerId, editor.hierarchyMode, editor.tool, editor.state.layerAssetIds[editor.state.selectedLayerId]) {
        if (editor.hierarchyMode == EditHierarchyMode.PAINT) editor.ensurePaintSession()
        if (editor.hierarchyMode == EditHierarchyMode.EDIT && editor.tool == CanvasTool.ARTMESH_SPLIT) editor.ensureSplitSession()
    }

    // Inset all floating canvas bars cleanly past the top & left ruler strips whenever rulers/guides are visible
    // so dragging guides from the rulers is 100% unobstructed.
    val rulerInset = if (showGuides) CANVAS_RULER_WIDTH else 0.dp
    Box(Modifier.matchParentSize().padding(start = rulerInset, top = rulerInset)) {
        // The values that tune the tool in hand, at the bottom left.
        ToolOptionsBar(editor, focus)

        // Left Animated Hover Toolbar (edit / deform / paint tools)
        CanvasToolBar(editor = editor, keymap = keymap, focus = focus)

        // Top Left Hierarchy / Layer Mode Toolbar
        var modeBarWidth by remember { mutableStateOf(0) }
        HierarchyModeBar(
            editor = editor,
            selectedLayerId = selectedLayerId,
            selectedDeformerId = selectedDeformerId,
            showBreadcrumb = showBreadcrumb,
            focus = focus,
            onWidth = { modeBarWidth = it },
        )

        // Top centre: the paint session, in the bar the atlas's edit session shows, between the mode bar and the
        // generation bar.
        var generationBarWidth by remember { mutableStateOf(0) }
        PaintSessionBar(editor, modeBarWidth, generationBarWidth, focus)
        ArtMeshSplitSessionBar(editor, modeBarWidth, generationBarWidth, focus)
        ArtMeshSplitRegionStrip(editor, focus)
        CanvasBreadcrumbBarOverlay(
            editor = editor,
            selectedLayerId = selectedLayerId,
            selectedLayerIds = selectedLayerIds,
            selectedDeformerId = selectedDeformerId,
            modeBarWidth = modeBarWidth,
            endBarWidth = generationBarWidth,
            showBreadcrumb = showBreadcrumb,
            focus = focus,
        )
        CanvasTransientFeedbackPill(editor = editor)

        // Top right: what waits for generation, and the button that generates the rig; only the button where the
        // canvas leaves little room beside the mode bar.
        BoxWithConstraints(Modifier.matchParentSize()) {
            val room = maxWidth - with(LocalDensity.current) { modeBarWidth.toDp() }
            LayoutGenerationBar(viewModel, focus, compact = room < 440.dp, onWidth = { generationBarWidth = it })
        }
    }
    CanvasPickMenuOverlay(editor = editor, focus = focus)
}

@Composable
internal fun BoxScope.CanvasToolBar(
    editor: CanvasEditor,
    keymap: Keymap,
    focus: () -> Unit,
) {
    CanvasToolSlotRail(editor = editor, keymap = keymap, focus = focus)
}

/**
 * Transient pill feedback on canvas (e.g. Ctrl+Click penetration step `2/4: FrontHair`).
 */
@Composable
internal fun BoxScope.CanvasTransientFeedbackPill(
    editor: CanvasEditor,
) {
    val feedback = editor.transientFeedback
    LaunchedEffect(feedback?.timestampMs) {
        if (feedback != null) {
            delay(1600L)
            editor.clearTransientFeedback()
        }
    }
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val shape = RoundedCornerShape(6.dp)

    AnimatedVisibility(
        visible = feedback != null,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 44.dp),
        enter = fadeIn(tween(Motion.Fade)),
        exit = fadeOut(tween(Motion.Quick)),
    ) {
        val text = feedback?.text ?: return@AnimatedVisibility
        Box(
            modifier = Modifier
                .clip(shape)
                .background(colors.panelElevated.copy(alpha = 0.94f), shape)
                .border(1.dp, colors.divider, shape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = text,
                style = typography.caption,
                color = colors.textPrimary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Lightweight floating Alt+Click Pick Menu listing overlapping ArtMeshes & their parent Warps/Rotations
 * in draw order; hovering an item highlights its outline live on the canvas.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun CanvasPickMenuOverlay(
    editor: CanvasEditor,
    focus: () -> Unit,
) {
    val menu = editor.pickMenu ?: return
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val model = editor.state.previewModel
    val itemShape = RoundedCornerShape(4.dp)

    PressMenu(
        expanded = true,
        press = menu.screenPos,
        onDismissRequest = {
            editor.dismissPickMenu()
            focus()
        },
        width = 236.dp,
    ) {
        Text(
            text = tr("editor.pickMenu.title"),
            style = typography.caption,
            color = colors.textMuted,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        menu.candidates.forEach { candidate ->
            val interactionSource = remember(candidate.pick) { MutableInteractionSource() }
            val hovered by interactionSource.collectIsHoveredAsState()
            val isSelected = (candidate.pick.layerId != null && candidate.pick.layerId == editor.state.selectedLayerId && editor.state.selectedDeformerId == null) ||
                (candidate.pick.deformerId != null && candidate.pick.deformerId == editor.state.selectedDeformerId)
            val iconTint = if (isSelected) colors.accent else colors.textMuted
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(itemShape)
                    .background(
                        when {
                            hovered -> colors.controlHover
                            isSelected -> colors.accent.copy(alpha = 0.14f)
                            else -> Color.Transparent
                        },
                        itemShape,
                    )
                    .hoverable(interactionSource)
                    .onPointerEvent(PointerEventType.Enter) {
                        editor.pickMenuHovered = candidate.pick
                    }
                    .onPointerEvent(PointerEventType.Exit) {
                        if (editor.pickMenuHovered == candidate.pick) {
                            editor.pickMenuHovered = null
                        }
                    }
                    .clickable {
                        editor.selectPickCandidate(candidate)
                        focus()
                    }
                    .handCursor()
                    .padding(
                        start = (8 + (candidate.depth.coerceAtMost(4) * 12)).dp,
                        end = 8.dp,
                        top = 4.dp,
                        bottom = 4.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (candidate.kind) {
                    PickCandidateKind.MESH -> {
                        val drawableId = remember(model, candidate.pick.layerId, candidate.id) {
                            model?.let { m ->
                                val layerId = candidate.pick.layerId
                                layerId?.let { lid ->
                                    m.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == lid }?.key
                                        ?: m.rig.layerIdByDrawableId.entries.firstOrNull { it.value == lid }?.key
                                }
                            } ?: candidate.id
                        }
                        ArtMeshIcon(
                            model = model,
                            drawableId = drawableId,
                            size = 22.dp,
                            selected = isSelected,
                            fallbackTint = iconTint,
                        )
                    }
                    PickCandidateKind.WARP -> {
                        Box(
                            modifier = Modifier.size(22.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            IconWarpDeformer(modifier = Modifier.size(14.dp), tint = iconTint)
                        }
                    }
                    PickCandidateKind.ROTATION -> {
                        Box(
                            modifier = Modifier.size(22.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            IconRotationDeformer(modifier = Modifier.size(14.dp), tint = iconTint)
                        }
                    }
                }
                Text(
                    text = candidate.name,
                    style = typography.body,
                    color = if (isSelected) colors.accent else colors.textPrimary,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
