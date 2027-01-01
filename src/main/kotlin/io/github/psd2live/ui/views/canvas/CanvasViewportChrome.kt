/** Viewport chrome overlay hosting editor tools, pie menus, guides, notices, and option rails. */
package io.github.psd2live.ui.views
import kotlinx.coroutines.launch
import io.github.psd2live.ui.state.AppSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.CanvasPieMenuKind
import io.github.psd2live.ui.components.CanvasPieMenuOverlay
import io.github.psd2live.ui.components.PieMenuController
import io.github.psd2live.ui.components.PieMenuSlice
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.*
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.drawTransformBox
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.theme.frostedGlass
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.rig.model.ParameterId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.LiveCanvasCamera
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.rig.model.RigDeformedGeometry
/** How long a paused preview keeps rendering after a pointer change, so the eased follow settles. */
import androidx.compose.runtime.MutableState

@Composable
internal fun BoxScope.CanvasViewportChromeOverlay(
    mode: CanvasMode,
    canvasId: String,
    viewModel: PSD2LiveViewModel,
    canvasState: PSD2LiveState,
    previewModel: RigPreviewModel?,
    editor: CanvasEditor,
    viewOptions: TabViewOptions,
    aids: io.github.psd2live.ui.CanvasAidOptions,
    colors: io.github.psd2live.ui.theme.ToolColors,
    typography: io.github.psd2live.ui.theme.ToolTypography,
    camera: LiveCanvasCamera,
    viewSize: IntSize,
    sized: Boolean,
    canvasOrigin: Offset,
    canvasOriginState: State<Offset>,
    previewGpu: io.github.psd2live.render.WindowGpu?,
    editComposited: Boolean,
    gpuKey: String,
    renderKey: String,
    cameraLiveVersion: () -> Long,
    overlayLiveVersion: () -> Long,
    observeLiveFallback: () -> Unit,
    viewportFor: (IntSize) -> CanvasViewport,
    currentViewportFor: (IntSize) -> CanvasViewport,
    syncEditorViewport: () -> Unit,
    focusRequester: FocusRequester,
    timelineSkeleton: Boolean,
    snapshotGeometry: RigDeformedGeometry?,
    showEditMesh: Boolean,
    showRotation: Boolean,
    inEditMode: Boolean,
    showContextMenu: Boolean,
    setShowContextMenu: (Boolean) -> Unit,
    contextMenuOffset: Offset,
    pieMenuController: PieMenuController,
    pieSlicesFor: (CanvasPieMenuKind) -> List<PieMenuSlice>,
    clearPieTriggerKey: () -> Unit,
    referencesShown: Boolean,
    shownReferences: () -> List<Pair<io.github.psd2live.document.scene.SceneReferenceNode, io.github.psd2live.document.asset.AssetPixelData>>,
    referenceImage: (io.github.psd2live.document.asset.AssetPixelData) -> ImageBitmap,
    selectedReferenceId: String?,
    referenceInteraction: ReferenceCanvasInteraction,
    referenceHandles: io.github.psd2live.ui.TransformHandles,
    shownGuides: List<io.github.psd2live.project.CanvasGuide>,
    guideDrag: CanvasGuideDrag,
    guideLabelMeasurer: androidx.compose.ui.text.TextMeasurer,
    rulerLabelCache: RulerLabelCache,
    hitShown: io.github.psd2live.document.RigHitArea?,
    hitAlpha: androidx.compose.animation.core.Animatable<Float, androidx.compose.animation.core.AnimationVector1D>,
    frameFlow: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.core.PreviewFrame?>,
    informationPose: (io.github.psd2live.core.PreviewFrame?) -> Map<ParameterId, Float>,
    previewHoleActive: MutableState<Boolean>,
    previewFrameRate: Int,
    previewBackend: io.github.psd2live.core.PreviewBackend,
    previewAdvanced: Boolean,
    interactiveActive: Boolean,
    interactiveHoverScreen: Offset?,
    interactiveBrushAdjustAnchor: Offset?,
) {
    if (timelineSkeleton && sized && previewModel != null) {
        SkeletonPoseLayer(
            editor = editor,
            viewportFor = viewportFor,
            passive = true,
            gpu = previewGpu,
            gpuViewId = "$renderKey/skeleton",
            composited = previewHoleActive.value,
            placementOriginState = canvasOriginState,
            liveVersion = overlayLiveVersion,
            observeFallback = observeLiveFallback,
        )
    }

	if(mode == CanvasMode.EDIT && previewModel != null && snapshotGeometry == null && sized) {
        SideEffect { syncEditorViewport() }
        androidx.compose.runtime.CompositionLocalProvider(
            io.github.psd2live.ui.views.texture.LocalCanvasGestureActive provides (editor.inGesture || editor.adjustingBrush || camera.isDragging),
        ) {
        CanvasEditorOverlay(
            editor = editor,
            viewportFor = viewportFor,
            placementOrigin = canvasOrigin,
            gpu = previewGpu,
            gpuViewId = "$gpuKey/overlay",
            gpuLayer = gpuKey,
            composited = editComposited,
            placementOriginState = canvasOriginState,
            liveVersion = overlayLiveVersion,
            observeFallback = observeLiveFallback,
            viewModel = viewModel,
            keymap = canvasState.keymap,
            selectedLayerId = canvasState.selectedLayerId,
            selectedLayerIds = canvasState.selectedLayerIds,
            selectedDeformerId = canvasState.selectedDeformerId,
            showEditMesh = showEditMesh,
            meshWireframeScope = viewOptions.meshWireframeScope,
            showRotation = showRotation,
            showGuides = aids.showGuides,
            showBreadcrumb = viewOptions.showBreadcrumb,
        ) { focusRequester.requestFocus() }
        }
        CanvasContextMenu(
            editor = editor,
            expanded = showContextMenu,
            clickOffset = contextMenuOffset,
            onDismissRequest = { setShowContextMenu(false) },
            onAction = { focusRequester.requestFocus() },
        )
        val activePie = pieMenuController.active
        if (activePie != null) {
            val pieSlices = pieSlicesFor(activePie.kind)
            val pieTitle = tr(if (activePie.kind == CanvasPieMenuKind.MODE_FOCUS) "pie.title.mode" else "pie.title.view")
            CanvasPieMenuOverlay(
                menu = activePie,
                title = pieTitle,
                slices = pieSlices,
                viewportSize = viewSize,
                onPointerMove = { pos, deadzone ->
                    pieMenuController.onPointerMove(pos, pieSlices.size, deadzone)
                },
                onPrimaryClick = { pos, deadzone ->
                    val chosen = pieMenuController.onPrimaryClick(pos, pieSlices.size, deadzone)
                    clearPieTriggerKey()
                    if (chosen != null) {
                        pieSlices.getOrNull(chosen)?.takeIf { it.enabled }?.onSelect?.invoke()
                    }
                    focusRequester.requestFocus()
                },
                onDismiss = {
                    pieMenuController.dismiss()
                    clearPieTriggerKey()
                    focusRequester.requestFocus()
                },
            )
        }
    }
	if (mode == CanvasMode.EDIT && referencesShown) {
		CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/references", editComposited, canvasOriginState,
			order = 2, clear = false, layer = gpuKey, liveVersion = cameraLiveVersion) {
			if (!editComposited) observeLiveFallback()
			val viewport = currentViewportFor(viewSize)
			for ((reference, raster) in shownReferences()) if (!reference.under) drawReference(reference, referenceImage(raster), viewport)
			val selected = shownReferences().firstOrNull { it.first.id == selectedReferenceId }?.first
			if (selected != null && !selected.locked) drawTransformBox(
				referenceInteraction.frame(selected, viewport),
				if (referenceInteraction.active) referenceInteraction.activeHandle else referenceInteraction.hovered,
				colors, referenceHandles, pointer = referenceInteraction.pointer, active = referenceInteraction.active)
		}
	}
	// The grid, the guides and their rulers, over the artwork and its handles. Like the overlay it only redraws
	// when the camera, the options or a guide changes, never with a pose: the draw is one remembered lambda that
	// reads what it shows through states, so a recomposition hands the view the same one.
	if (mode == CanvasMode.EDIT && previewModel != null && (aids.showGrid || aids.showGuides)) {
		val aidsDrawn by rememberUpdatedState(aids)
		val guidesDrawn by rememberUpdatedState(shownGuides)
		val aidColors by rememberUpdatedState(colors)
		val rulerLabels by rememberUpdatedState(io.github.psd2live.ui.theme.LocalToolTypography.current.monoSmall)
		val editCompositedState by rememberUpdatedState(editComposited)
		val drawAids: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = remember {
			{
				canvasOrigin.x
				if (!editCompositedState) observeLiveFallback()
				drawCanvasAids(currentViewportFor(viewSize), aidsDrawn, guidesDrawn, guideDrag, aidColors, guideLabelMeasurer, rulerLabels, rulerLabelCache)
			}
		}
		CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/aids", editComposited, canvasOriginState,
			order = 3, clear = false, layer = gpuKey, liveVersion = cameraLiveVersion, onDraw = drawAids)
	}
	val hitArea = hitShown?.takeIf { mode == CanvasMode.PREVIEW && it in canvasState.rigEdits.hitAreas }
	if (hitArea != null && previewModel != null) {
		HitAreaHighlight(
			area = hitArea,
			model = previewModel,
			frames = frameFlow,
			pose = informationPose,
			viewport = { currentViewportFor(viewSize) },
			alpha = { hitAlpha.value },
			gpu = previewGpu,
			gpuViewId = "$renderKey/hitarea",
			composited = previewHoleActive.value,
			placementOriginState = canvasOriginState,
			cameraVersion = { camera.version },
			observeFallback = { camera.observeFallback() },
		)
	}
	val cubismInstallScope = androidx.compose.runtime.rememberCoroutineScope()
	val installCubismAndSelect: () -> Unit = {
		cubismInstallScope.launch(kotlinx.coroutines.Dispatchers.IO) {
			val picked = io.github.psd2live.ui.utils.NativeFilePicker.chooseCubismSdkSource() ?: return@launch
			val result = viewModel.installCubismSdk(java.nio.file.Path.of(picked), activatePreview = true)
			result.onFailure { err ->
				kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
					editor.error = tr("log.cubism.installFailed", err.message ?: err.javaClass.simpleName)
				}
			}
		}
	}
	if (mode == CanvasMode.PREVIEW && previewModel != null) {
		io.github.psd2live.ui.views.simulation.SimulationPreviewObstaclesOverlay(
			previewModel = previewModel,
			rigEdits = canvasState.rigEdits,
			simulationId = canvasState.simulationPreviewId,
			frameFlow = frameFlow,
			poseFor = informationPose,
			viewportFor = { currentViewportFor(viewSize) },
			gpu = if (snapshotGeometry == null) previewGpu else null,
			viewId = "$renderKey/sim-obstacles",
			holeEnabled = { previewHoleActive.value },
		)
		MotionTrajectoryOverlay(
			viewModel = viewModel,
			model = previewModel,
			pose = canvasState.parameterValues,
			locked = canvasState.lockedParameters,
			selectedLayerIds = canvasState.selectedLayerIds.ifEmpty { setOfNotNull(canvasState.selectedLayerId) },
			selectedDeformerId = canvasState.selectedDeformerId,
			gpu = if (snapshotGeometry == null) previewGpu else null,
			viewId = "$renderKey/trajectory",
			holeEnabled = { previewHoleActive.value },
		) {
			currentViewportFor(viewSize)
		}
		// The same mode menu as the edit canvas, on Preview: any other row goes back to editing.
		val (interactiveInfo, interactiveWarn) = if (interactiveActive) interactiveInfoSummary(viewModel.interactiveSnapshot) else (null to false)
		PreviewModeBar(
			editor = editor,
			statusContent = {
				PreviewFpsChip(
					camera = camera,
					previewFrameRate = previewFrameRate,
					gpu = if (snapshotGeometry == null) previewGpu else null,
					viewId = "$renderKey/fps-chip",
					holeEnabled = previewHoleActive.value,
					onMenuDismiss = { focusRequester.requestFocus() },
				)
				io.github.psd2live.ui.views.texture.BarDivider()
				PreviewPhysicsFpsChip(
					fps = canvasState.rigEdits.physicsFps,
					onSelectFps = { viewModel.setProjectFps(it); focusRequester.requestFocus() },
					onMenuDismiss = { focusRequester.requestFocus() },
				)
			},
			infoText = interactiveInfo,
			infoWarning = interactiveWarn,
			modifier = Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 8.dp),
		) { focusRequester.requestFocus() }
		if (interactiveActive) {
			PreviewInteractiveCanvasOverlay(
				previewModel = previewModel,
				rigEdits = canvasState.rigEdits,
				showColliders = viewModel.previewInteractiveShowColliders,
				showBounds = viewModel.previewInteractiveShowBounds,
				grabRadius = viewModel.previewInteractiveGrabRadius,
				interactiveTool = viewModel.previewInteractiveTool,
				hoverScreenPos = { interactiveHoverScreen },
				adjustAnchorScreen = { interactiveBrushAdjustAnchor },
				frameFlow = frameFlow,
				poseFor = informationPose,
				viewportFor = { currentViewportFor(viewSize) },
				gpu = if (snapshotGeometry == null) previewGpu else null,
				viewId = "$renderKey/interactive-overlay",
				holeEnabled = { previewHoleActive.value },
			)
		}
		CanvasPreviewToolbar(
			animationEnabled = canvasState.animationEnabled,
			mouseTrackingEnabled = canvasState.mouseTrackingEnabled,
			smoothMouseTracking = canvasState.smoothMouseTracking,
			physicsEnabled = canvasState.previewPhysicsEnabled,
			physicsAvailable = !canvasState.meshOnly && (canvasState.rigEdits.modifierStack != null || canvasState.generatePhysics),
			interactiveEnabled = viewModel.previewInteractiveEnabled,
			interactiveAvailable = !canvasState.meshOnly && io.github.psd2live.core.P2lrtPreviewSession.runtimeAvailable,
			runtime = previewBackend,
			advanced = previewAdvanced,
			p2lrtAvailable = io.github.psd2live.core.P2lrtPreviewSession.runtimeAvailable,
			enabled = true,
			onToggleAnimation = { viewModel.togglePreviewPlayback() },
			onToggleMouseTracking = { viewModel.setMouseTrackingEnabled(!canvasState.mouseTrackingEnabled) },
			onToggleSmoothTracking = { viewModel.setSmoothMouseTracking(!canvasState.smoothMouseTracking) },
			onTogglePhysics = { viewModel.setPreviewPhysicsEnabled(!canvasState.previewPhysicsEnabled) },
			onToggleInteractive = { viewModel.setPreviewInteractive(!viewModel.previewInteractiveEnabled) },
			onSelectRuntime = { backend, advanced ->
				if (backend == io.github.psd2live.core.PreviewBackend.P2LRT) {
					AppSettings.previewAdvanced = advanced
					viewModel.selectPreviewBackend(backend)
				} else if (io.github.psd2live.core.CubismSdkInstaller.currentStatus.installed) {
					viewModel.selectPreviewBackend(backend)
				} else {
					installCubismAndSelect()
				}
			},
		)
	}
	if (
		mode == CanvasMode.EDIT &&
			viewModel.interior.acceptsMouse(canvasState) &&
			viewModel.interior.neutralBounds != null
	) {
		val bounds = viewModel.interior.neutralBounds!!
		val local = canvasState.isolatedLayerId == canvasState.selectedLayerId
		CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/interior-crosshair", editComposited, canvasOriginState,
			order = 4, clear = false, layer = gpuKey, liveVersion = cameraLiveVersion) {
			if (!editComposited) observeLiveFallback()
			val vp = currentViewportFor(viewSize)
			val center =
				if (local)
					Offset(
						vp.x((bounds[0] + bounds[2]) / 2).toFloat(),
						vp.yFromWorld((bounds[1] + bounds[3]) / 2).toFloat(),
					)
				else Offset(size.width * .5f, size.height * .5f)
			drawLine(
				colors.accent,
				center - Offset(7.dp.toPx(), 0f),
				center + Offset(7.dp.toPx(), 0f),
				1.dp.toPx(),
			)
			drawLine(
				colors.accent,
				center - Offset(0f, 7.dp.toPx()),
				center + Offset(0f, 7.dp.toPx()),
				1.dp.toPx(),
			)
		}
	}
    editor.error?.let { message ->
        Row(Modifier.align(Alignment.TopCenter).padding(8.dp).widthIn(max = 600.dp)
            .background(colors.windowBackground, RoundedCornerShape(4.dp))
            .border(1.dp, colors.warning, RoundedCornerShape(4.dp)).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(message, color = colors.textPrimary, modifier = Modifier.weight(1f).padding(end = 8.dp))
            io.github.psd2live.ui.components.CompactButton(tr("dialog.close"), onClick = { editor.error = null })
        }
    }
    // Overlay: Empty hint or Stats Badge
	if (previewModel == null) {
		EmptyCanvasHint(
			enabled = !canvasState.isBusy,
			onShowStart = { viewModel.showStartPage() },
			modifier = Modifier.align(Alignment.Center),
		)
	} else {
		// Bottom-left: Preview interactive tool options bar (mirrors Edit mode's bottom-left ToolOptionsBar).
		if (mode == CanvasMode.PREVIEW && interactiveActive) {
			PreviewInteractiveBottomBar(
				viewModel = viewModel,
				state = canvasState,
				renderKey = renderKey,
				onFocusCanvas = { focusRequester.requestFocus() },
				modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 8.dp),
			)
		}
		if (mode == CanvasMode.EDIT && editor.hierarchyMode == EditHierarchyMode.SKELETON && editor.committedSkeleton == null) {
			SkeletonCreatePrompt(editor, Modifier.align(Alignment.Center))
		}
		if (mode == CanvasMode.EDIT) {
			val snapNotice by viewModel.parameterSnapNotice.collectAsState()
			androidx.compose.animation.AnimatedVisibility(
				visible = snapNotice != null,
				enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(io.github.psd2live.ui.theme.Motion.Fade,
					easing = androidx.compose.animation.core.LinearOutSlowInEasing)),
				exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(io.github.psd2live.ui.theme.Motion.Instant,
					easing = androidx.compose.animation.core.FastOutLinearInEasing)),
				modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
			) {
				val message = snapNotice ?: ""
				Row(
					modifier = Modifier
						.frostedGlass(shape = RoundedCornerShape(io.github.psd2live.ui.theme.Corners.Panel), elevation = 2.dp, alpha = 0.82f)
						.padding(horizontal = 10.dp, vertical = 5.dp),
					verticalAlignment = Alignment.CenterVertically,
				) {
					Text(
						text = message,
						style = typography.captionSmall,
						color = colors.textPrimary,
						maxLines = 1,
						overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
					)
				}
			}
		}
		// Non-final stack cursor notice: always make it obvious when the canvas is showing an upstream snapshot.
		if (mode == CanvasMode.EDIT && editor.hierarchyMode != EditHierarchyMode.PAINT && editor.geometryEditStage != "final") {
			io.github.psd2live.ui.views.texture.NoticeBanner(
				listOf(tr("canvas.editStage.notice", editor.geometryEditStageLabel(editor.geometryEditStage)) to colors.accent),
				onClose = { editor.changeGeometryEditStage("final"); focusRequester.requestFocus() },
				modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
				actions = listOf(
					tr("modifier.stage.returnFinal") to { editor.changeGeometryEditStage("final"); focusRequester.requestFocus() },
				),
			)
		}
		// Merges an earlier version made that this one makes differently: offered where the trouble shows, not only in Tools.
		if (canvasState.staleRegenerations > 0 && !canvasState.staleRegenerationsDismissed && viewModel.canUpdateGeneration(canvasState)) {
			io.github.psd2live.ui.views.texture.NoticeBanner(
				listOf(tr("canvas.staleRegeneration.message", canvasState.staleRegenerations) to colors.warning),
				onClose = { viewModel.dismissStaleRegenerations() },
				modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
				actions = listOf(
					tr("menu.tools.updateGeneration") to { viewModel.updateGeneration(); focusRequester.requestFocus() },
					tr("canvas.staleRegeneration.preview") to { viewModel.previewGenerationUpdate(); focusRequester.requestFocus() },
				),
			)
		}
		// While images or a material are carried: big targets for what a drop on the canvas itself does not do.
		if (mode == CanvasMode.EDIT) {
			val selected = canvasState.selectedLayerId?.let { id -> canvasState.analysis?.source?.layers?.firstOrNull { it.id.raw == id } }
			CanvasDropTiles(viewModel, canvasId, selected?.let { it.id.raw to it.name }, Modifier.align(Alignment.BottomCenter).padding(bottom = 56.dp, start = 16.dp, end = 16.dp))
		}
		// Bottom-right: display-toggle rail (mirrors the left tool palette).
		val railPins by io.github.psd2live.ui.state.AppSettings.canvasRailFlow.collectAsState()
		CanvasViewOptionsBar(
			options = viewOptions,
			onOptionsChange = { viewModel.setCanvasViewOptions(canvasId, it, mode) },
			content = io.github.psd2live.ui.state.CanvasViewContent.of(canvasState, mode,
				skeleton = mode == CanvasMode.EDIT && editor.committedSkeleton != null),
			pins = railPins,
			inEditMode = inEditMode,
			skinWeights = editor.showSkeletonWeights,
			onSkinWeightsChange = { editor.showSkeletonWeights = it },
			aids = if (mode != CanvasMode.EDIT) null else CanvasAidsRail(
				guideCount = shownGuides.size,
				onClearGuides = { viewModel.clearCanvasGuides() },
				onRestoreGuides = viewModel.clearedCanvasGuides?.takeIf { it.first == canvasState.projectOpenGeneration }
					?.let { { viewModel.restoreClearedCanvasGuides() } },
				keyLabel = canvasState.keymap::labelFor,
				onMenuClosed = { focusRequester.requestFocus() },
			),
			interactiveOverlays = if (!interactiveActive) null else InteractiveOverlaysRail(
				showColliders = viewModel.previewInteractiveShowColliders,
				onToggleColliders = { viewModel.previewInteractiveShowColliders = !viewModel.previewInteractiveShowColliders },
				showBounds = viewModel.previewInteractiveShowBounds,
				onToggleBounds = { viewModel.previewInteractiveShowBounds = !viewModel.previewInteractiveShowBounds },
			),
			modifier = Modifier
				.align(Alignment.BottomEnd)
				.padding(end = 8.dp, bottom = 8.dp),
		)
	}
}
