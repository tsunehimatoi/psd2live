/** Skia-backed virtualized hierarchy tree viewport with GPU compositing and inline overlays. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import org.jetbrains.skia.Canvas as SkiaCanvas
import java.awt.Cursor

/**
 * Fixed-height (`TREE_ROW_HEIGHT_DP = 20.dp`) virtualized GPU hierarchy tree viewport.
 *
 * - Caches rendered row strips in the window's shared shelf atlas (`"hierarchy_rows"`) so wheel and scrollbar
 *   scrolling triggers zero Compose row recompositions and zero CJK `Paragraph` re-shaping.
 * - Draws hover and drag overlays on top of cached strips so sweeping the pointer causes zero row-cache misses.
 * - Mounts context menus and popovers sparsely (at most 1 active overlay at a time).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun HierarchyTreeSkiaViewport(
	displayModel: HierarchyDisplayModel,
	flatHierarchy: HierarchyFlatData,
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	expandedMap: MutableMap<String, Boolean>,
	deformerChildrenMap: Map<String?, List<Deformer>>,
	deformerById: Map<String, Deformer>,
	drawableById: Map<String, Drawable>,
	deformerNameById: Map<String, String>,
	treeDragState: TreeDragState,
	relations: HierarchyRelationIndex,
	relationUi: HierarchyRelationUiContext,
	searchFilter: HierarchySearchFilter,
	selectedDrawableIds: Set<String>,
	selectedAncestorDeformerIds: Set<String>,
	selectedDescendantLabelByAncestor: Map<String, String>,
	scrollController: HierarchyScrollController,
	treeDrop: FileDropIntent.InsertLayers?,
	treeDropZone: Modifier,
	showDrawOrderNumbers: Boolean = true,
	modifierOwnership: HierarchyModifierOwnership = HierarchyModifierOwnership.Empty,
	onRequestOpenDeformPaths: ((String) -> Unit)?,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)?,
	onPendingClipDrop: (PendingClipDrop) -> Unit,
) {
	val colors = LocalToolColors.current
	val density = LocalDensity.current
	val softwareCanvas by AppSettings.softwareCanvasFlow.collectAsState()
	val gpuThumbnailsEnabled = !softwareCanvas && !CanvasGpu.failed
	val windowGpu = rememberWindowGpu()?.takeIf { gpuThumbnailsEnabled || it.composited.value }
	LaunchedEffect(windowGpu, gpuThumbnailsEnabled) { windowGpu?.requestRedraw() }
	val hoverPreviewHost = LocalHierarchyHoverPreview.current
	val painter = remember { HierarchySkiaPainter() }
	DisposableEffect(painter) {
		onDispose { painter.close() }
	}

	val rowHeightPx = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
	val topPadPx = with(density) { HIERARCHY_TOP_PAD_DP.dp.toPx() }
	val bottomSpacerPx = with(density) { HIERARCHY_BOTTOM_SPACER_DP.dp.toPx() }
	val rootBannerHeightPx = with(density) { HIERARCHY_ROOT_BANNER_DP.dp.toPx() }
	val effectiveTopPadPx = hierarchyEffectiveTopPadPx(topPadPx, rootBannerHeightPx, treeDragState.isDragging)

	val skeletonOwnerByDrawableId = remember(model) {
		buildMap<String, Pair<String, String>> {
			for (bone in model.config.rigEdits.skeleton?.bones.orEmpty()) {
				for (dId in bone.drawableIds) putIfAbsent(dId, bone.id to bone.name)
			}
		}
	}

	// Non-snapshot mutable interaction state so hover & scroll never trigger Compose recomposition of the tree.
	val hoverBox = remember { HierarchyHoverBox() }
	val thumbBox = remember { HierarchyThumbBox() }
	val eyeScrub = remember { HierarchyEyeScrubState() }
	val dirtyState = remember { HierarchyDirtyState() }
	var fallbackDrawTrigger by remember { mutableIntStateOf(0) }
	var viewportCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	var activeOverlay by remember { mutableStateOf<ActiveTreeOverlay?>(null) }
	var hoveringOrderNumber by remember { mutableStateOf(false) }

	val useHole = windowGpu != null && windowGpu.composited.value
	val requestViewportRedraw: () -> Unit = remember(windowGpu, useHole) {
		{
			if (useHole) windowGpu.requestRedraw() else fallbackDrawTrigger++
		}
	}
	DisposableEffect(scrollController, requestViewportRedraw) {
		scrollController.onScrollMutated = requestViewportRedraw
		onDispose {
			if (scrollController.onScrollMutated === requestViewportRedraw) {
				scrollController.onScrollMutated = null
			}
		}
	}

	val totalContentPx = effectiveTopPadPx + displayModel.rows.size * rowHeightPx + bottomSpacerPx
	var viewportHeightPx by remember { mutableStateOf(400f) }
	LaunchedEffect(viewportHeightPx, totalContentPx) {
		scrollController.updateBounds(viewportHeightPx, totalContentPx)
	}

	val displayModelNow by rememberUpdatedState(displayModel)
	val flatHierarchyNow by rememberUpdatedState(flatHierarchy)
	val stateNow by rememberUpdatedState(state)
	val modelNow by rememberUpdatedState(model)
	val skeletonEd = skeletonEditor(state, viewModel)
	val skeletonEdNow by rememberUpdatedState(skeletonEd)
	val searchFilterNow by rememberUpdatedState(searchFilter)
	val selectedAncNow by rememberUpdatedState(selectedAncestorDeformerIds)
	val selectedDescLabelNow by rememberUpdatedState(selectedDescendantLabelByAncestor)
	val treeDropNow by rememberUpdatedState(treeDrop)
	val showDrawOrderNumbersNow by rememberUpdatedState(showDrawOrderNumbers)
	val modifierOwnershipNow by rememberUpdatedState(modifierOwnership)
	val colorsNow by rememberUpdatedState(colors)
	val rowDepthByObjectId = remember(displayModel) {
		buildMap<String, Int>(displayModel.rows.size) {
			for (r in displayModel.rows) {
				when (r) {
					is HierarchyDisplayRow.DeformerItem -> put(r.row.chain.tail.id.raw, r.row.depth)
					is HierarchyDisplayRow.DrawableItem -> put(r.row.drawable.id.raw, r.row.depth)
					else -> Unit
				}
			}
		}
	}
	val rowDepthByObjectIdNow by rememberUpdatedState(rowDepthByObjectId)

	val visualStamp = remember(
		displayModel,
		state.selectedLayerId,
		state.selectedLayerIds,
		state.selectedDeformerId,
		state.selectedReferenceId,
		state.layerVisibility,
		state.deformerVisibility,
		state.effectiveVisibleLayerIds,
		state.hierarchyParentOverrides,
		state.drawOrderOverrides,
		state.layout.referenceLayerIds,
		state.layout.referencePins,
		showDrawOrderNumbers,
		searchFilter,
		colors,
		treeDragState.isDragging,
		treeDragState.draggedId,
		treeDragState.hoverTargetId,
		treeDragState.hoverBlockedTargetId,
		treeDragState.hoverDropKind,
		treeDragState.hoverInvertMask,
		treeDragState.hoverInsertLineY,
		treeDragState.hoverInsertDepth,
		treeDrop,
	) { Any() }

	LaunchedEffect(windowGpu, visualStamp) {
		windowGpu?.requestRedraw()
	}

	val holeId = remember { "hierarchy_tree_viewport:${System.identityHashCode(painter)}" }
	val showRootDropBanner = treeDragState.isDragging
	val isRootTarget = showRootDropBanner && treeDragState.hoverTargetId == "ROOT"
	val editable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy

	Box(
		modifier = Modifier
			.fillMaxSize()
			.onGloballyPositioned { viewportCoords = it }
			.onSizeChanged { size ->
				viewportHeightPx = size.height.toFloat().coerceAtLeast(1f)
				scrollController.updateBounds(viewportHeightPx, totalContentPx)
			}
			.then(treeDropZone)
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
				if (deltaY != 0f) {
					if (hoverPreviewHost?.value != null) hoverPreviewHost.value = null
					if (stateNow.hoveredLayerId != null || stateNow.hoveredDeformerId != null) {
						viewModel.setHoveredItem(null, null)
					}
					if (scrollController.scrollBy(deltaY * rowHeightPx * 3.0)) {
						event.changes.forEach { it.consume() }
					}
				}
			}
			.onPointerEvent(PointerEventType.Move) { event ->
				handleHierarchyPointerMove(
					event = event,
					rows = displayModelNow.rows,
					topPadPx = topPadPx,
					rootBannerHeightPx = rootBannerHeightPx,
					viewportHeightPx = viewportHeightPx,
					rowHeightPx = rowHeightPx,
					scrollController = scrollController,
					eyeScrub = eyeScrub,
					hoverBox = hoverBox,
					treeDragState = treeDragState,
					model = modelNow,
					state = stateNow,
					viewModel = viewModel,
					painter = painter,
					relations = relations,
					drawableById = drawableById,
					modifierOwnership = modifierOwnershipNow,
					rowDepthByObjectId = rowDepthByObjectIdNow,
					editable = editable,
					viewportCoords = viewportCoords,
					hoverPreviewHost = hoverPreviewHost,
					onHoveringOrderNumberChanged = { if (hoveringOrderNumber != it) hoveringOrderNumber = it },
					requestViewportRedraw = requestViewportRedraw,
				)
			}
			.onPointerEvent(PointerEventType.Exit) {
				if (hoveringOrderNumber) hoveringOrderNumber = false
				if (hoverBox.rowIndex != -1 || hoverBox.segmentId != null) {
					hoverBox.rowIndex = -1
					hoverBox.segmentId = null
					hoverBox.version++
					requestViewportRedraw()
				}
				if (hoverPreviewHost?.value is HierarchyHoverPreview.Mesh) hoverPreviewHost.value = null
				if (stateNow.hoveredLayerId != null || stateNow.hoveredDeformerId != null) {
					viewModel.setHoveredItem(null, null)
				}
			}
			.onPointerEvent(PointerEventType.Press) { event ->
				handleHierarchyPointerPress(
					event = event,
					rows = displayModelNow.rows,
					topPadPx = topPadPx,
					rootBannerHeightPx = rootBannerHeightPx,
					rowHeightPx = rowHeightPx,
					scrollOffsetPx = scrollController.offsetPx.toFloat(),
					treeDragState = treeDragState,
					eyeScrub = eyeScrub,
					expandedMap = expandedMap,
					model = modelNow,
					state = stateNow,
					viewModel = viewModel,
					painter = painter,
					skeletonEditor = skeletonEdNow,
					modifierOwnership = modifierOwnershipNow,
					editable = editable,
					hoverPreviewHost = hoverPreviewHost,
					onOpenOverlay = { activeOverlay = it },
				)
			}
			.onPointerEvent(PointerEventType.Release) { event ->
				handleHierarchyPointerRelease(
					event = event,
					treeDragState = treeDragState,
					eyeScrub = eyeScrub,
					flatHierarchy = flatHierarchyNow,
					model = modelNow,
					state = stateNow,
					viewModel = viewModel,
					relations = relations,
					drawableById = drawableById,
					selectedDrawableIds = selectedDrawableIds,
					onPendingClipDrop = onPendingClipDrop,
					requestViewportRedraw = requestViewportRedraw,
				)
			}
			.pointerHoverIcon(
				PointerIcon(
					when {
						treeDragState.isDragging -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
						hoveringOrderNumber -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
						else -> Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
					},
				),
			),
	) {
		val onThumbReady: () -> Unit = remember(requestViewportRedraw) {
			{
				thumbBox.version++
				requestViewportRedraw()
			}
		}

		fun paintContent(canvas: SkiaCanvas, w: Float, h: Float, d: Float, fs: Float, fillBg: Boolean) {
			dirtyState.lastScrollVer = scrollController.scrollVersion
			dirtyState.lastHoverVer = hoverBox.version
			dirtyState.lastThumbVer = thumbBox.version
			dirtyState.lastVisual = visualStamp
			painter.drawViewport(
				canvas = canvas,
				width = w,
				height = h,
				density = d,
				fontScale = fs,
				gpu = windowGpu,
				fillBackground = fillBg,
				colors = colorsNow,
				displayModel = displayModelNow,
				scrollOffsetPx = scrollController.offsetPx.toFloat(),
				model = modelNow,
				state = stateNow,
				searchFilter = searchFilterNow,
				selectedAncestorDeformerIds = selectedAncNow,
				selectedDescendantLabelByAncestor = selectedDescLabelNow,
				skeletonOwnerByDrawableId = skeletonOwnerByDrawableId,
				treeDragState = treeDragState,
				fileDrop = treeDropNow,
				hoveredRowIndex = hoverBox.rowIndex,
				hoveredSegmentId = hoverBox.segmentId,
				thumbGen = thumbBox.version,
				onThumbBatchReady = onThumbReady,
				showDrawOrderNumbers = showDrawOrderNumbersNow,
			)
		}

		if (useHole) {
			LiveCompositedHole(
				modifier = Modifier.fillMaxSize().padding(end = 6.dp),
				gpu = windowGpu,
				viewId = holeId,
				enabled = activeOverlay == null,
				layer = holeId,
				stale = {
					scrollController.scrollVersion != dirtyState.lastScrollVer ||
						hoverBox.version != dirtyState.lastHoverVer ||
						thumbBox.version != dirtyState.lastThumbVer ||
						visualStamp !== dirtyState.lastVisual
				},
				skipClipWhenUnclipped = true,
				onFallbackDraw = {
					@Suppress("UNUSED_VARIABLE")
					val tick = fallbackDrawTrigger
					drawIntoCanvas { c ->
						paintContent(c.skiaCanvas, size.width, size.height, this.density, this.fontScale, fillBg = false)
					}
				},
				onSkiaDraw = { c, w, h, d, fs -> paintContent(c, w, h, d, fs, fillBg = true) },
			)
		} else {
			Canvas(modifier = Modifier.fillMaxSize().padding(end = 6.dp)) {
				@Suppress("UNUSED_VARIABLE")
				val tick = fallbackDrawTrigger
				drawIntoCanvas { c ->
					paintContent(c.skiaCanvas, size.width, size.height, this.density, this.fontScale, fillBg = false)
				}
			}
		}

		VerticalScrollbar(
			adapter = scrollController,
			modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
		)

		if (showRootDropBanner) {
			HierarchyRootDropBanner(
				isRootTarget = isRootTarget,
				modifier = Modifier.align(Alignment.TopCenter),
			)
		}

		HierarchyTreeActiveOverlayHost(
			activeOverlay = activeOverlay,
			state = state,
			viewModel = viewModel,
			expandedMap = expandedMap,
			deformerChildrenMap = deformerChildrenMap,
			relations = relations,
			relationUi = relationUi,
			editable = editable,
			modifierOwnership = modifierOwnership,
			onRequestCreate = onRequestCreate,
			onUpdateOverlay = { activeOverlay = it },
		)
	}
}
