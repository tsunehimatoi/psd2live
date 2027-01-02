/** Composited artwork layer rendering models, reference layers, wireframes, guides, and ghosts. */
package io.github.psd2live.ui.views
import io.github.psd2live.ui.build
import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.toRenderSnapshot
import io.github.psd2live.core.RigInformationOverlay
import io.github.psd2live.ui.PanShift
import androidx.compose.ui.text.drawText
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkPlan
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.render.CanvasScene
import io.github.psd2live.render.MeshWireframe
import io.github.psd2live.render.OverlayItem
import io.github.psd2live.render.OverlayScene
import io.github.psd2live.render.RigGuides
import io.github.psd2live.render.WireItem
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.*
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.EditHierarchyMode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import io.github.psd2live.document.Bounds
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.SkiaRigPainter
import kotlinx.coroutines.flow.map
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.LiveCanvasCamera
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import io.github.psd2live.rig.model.RigDeformedGeometry
import java.awt.BasicStroke
import java.awt.RenderingHints
import io.github.psd2live.ui.CachedSkiaPicture

@Composable
internal fun BoxScope.CanvasViewportArtLayer(
    mode: CanvasMode,
    canvasId: String,
    viewModel: PSD2LiveViewModel,
    canvasState: PSD2LiveState,
    previewModel: RigPreviewModel?,
    editor: CanvasEditor,
    viewOptions: TabViewOptions,
    aids: io.github.psd2live.ui.CanvasAidOptions,
    background: io.github.psd2live.ui.state.CanvasBackground,
    checkerboardBrush: Brush,
    solidBackground: Color,
    colors: io.github.psd2live.ui.theme.ToolColors,
    typography: io.github.psd2live.ui.theme.ToolTypography,
    camera: LiveCanvasCamera,
    viewSize: IntSize,
    canvasOrigin: Offset,
    canvasOriginState: State<Offset>,
    previewGpu: io.github.psd2live.render.WindowGpu?,
    awtWindow: java.awt.Window?,
    gpuReady: Boolean,
    editComposited: Boolean,
    gpuKey: String,
    renderKey: String,
    onionKey: String,
    simulationKey: String,
    ghostKey: String,
    cameraLiveVersion: () -> Long,
    artLiveVersion: () -> Long,
    observeLiveFallback: () -> Unit,
    referencesShown: Boolean,
    shownReferences: () -> List<Pair<io.github.psd2live.document.scene.SceneReferenceNode, io.github.psd2live.document.asset.AssetPixelData>>,
    referenceImage: (io.github.psd2live.document.asset.AssetPixelData) -> ImageBitmap,
    currentViewportFor: (IntSize) -> CanvasViewport,
    computeViewport: (RigPreviewModel, Int, Int) -> CanvasViewport,
    allowSelectionChrome: Boolean,
    filterSelectedOnly: Boolean,
    dimUnselected: Boolean,
    dimUnselectedOpacity: Float,
    showMesh: Boolean,
    showPreviewMesh: Boolean,
    showTexture: Boolean,
    showRotation: Boolean,
    showSelectionBounds: Boolean,
    showDeformPaths: Boolean,
    previewWarpIds: Set<String>,
    previewRotationIds: Set<String>,
    frameFlow: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.core.PreviewFrame?>,
    previewTick: androidx.compose.runtime.MutableIntState,
    previewHole: java.util.concurrent.atomic.AtomicBoolean,
    setPreviewHoleActive: (Boolean) -> Unit,
    previewHoleHolder: PreviewHoleHolder,
    snapshotGeometry: RigDeformedGeometry?,
    simulated: io.github.psd2live.core.sim.SimulatedFrame?,
    simulationOverlay: io.github.psd2live.core.sim.SimulatedFrame?,
    onionFrame: OnionFrame?,
    drawnGeometry: DrawnGeometryMemo,
    simulationGhost: SimulationGhostMemo,
    guideCache: CanvasGuideImageCache,
    guideLabels: GuideLabelMemo,
    guideLabelMeasurer: androidx.compose.ui.text.TextMeasurer,
    artworkCache: CachedSkiaPicture,
    snapshotArtworkCache: CachedSkiaPicture,
    editingPainter: io.github.psd2live.ui.SkiaRigPainter?,
    paintSession: io.github.psd2live.ui.PaintSession?,
    paintUploaded: Array<Any?>,
    sourcePixels: Boolean,
    sourceImages: io.github.psd2live.ui.SourcePixelImages?,
    layerDensity: Map<String, Float>,
    informationPose: (io.github.psd2live.core.PreviewFrame?) -> Map<ParameterId, Float>,
) {
	val liveModelMemo = remember { LiveModelMemo() }
	val descendantLayersMemo = remember { DescendantLayersMemo() }
	val selectionBoundsMemo = remember { SelectionBoundsMemo() }
	val warpPointsMemo = remember { WarpPointsMemo() }
	val renderSnapshotMemo = remember { RenderSnapshotMemo() }
	val artworkDrawListMemo = remember { ArtworkDrawListMemo() }
	val meshWireframeMemo = remember { MeshWireframeMemo() }
	val rigGuidesMemo = remember { RigGuidesMemo() }
	// The edit canvas is drawn by the window compositor under its picture when it composites: a pose, a hover or
	// a dragged point then records this canvas and its overlay again, not the whole window.
	if (mode == CanvasMode.EDIT && previewModel != null) {
		CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/reference-background", editComposited, canvasOriginState,
			order = -2, layer = null, liveVersion = if (referencesShown) cameraLiveVersion else null) {
			if (!editComposited) observeLiveFallback()
			drawCanvasBackground(background.kind, checkerboardBrush, solidBackground)
			if (referencesShown) {
				val viewport = currentViewportFor(viewSize)
				for ((reference, raster) in shownReferences()) if (reference.under) drawReference(reference, referenceImage(raster), viewport)
			}
		}
	}
	CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/art", editComposited, canvasOriginState,
		order = -1, clear = mode != CanvasMode.EDIT || previewModel == null, layer = null,
		liveVersion = if (mode == CanvasMode.EDIT) artLiveVersion else null) {
		// Same placement read as the mesh overlay, so both pictures invalidate together.
		canvasOrigin.x
		val w = size.width.toInt().coerceAtLeast(1)
		val h = size.height.toInt().coerceAtLeast(1)

		val baseModel = previewModel
		if (baseModel == null) {
			// The welcome surface is an application page, not a transparent artwork canvas.
			drawRect(color = colors.windowBackground)
			return@CompositedCanvas
		}
		// Non-composited Edit fallback: flush coalesced pointer drag/hover and subscribe BEFORE reading displayPuppet.
		if (mode == CanvasMode.EDIT && !editComposited) observeLiveFallback()
		val livePuppet = if (mode == CanvasMode.EDIT) editor.displayPuppet else null
		val model = if (livePuppet != null && livePuppet !== baseModel.rig.puppet) {
			liveModelMemo.model(baseModel, livePuppet)
		} else {
			baseModel
		}

		val informationNames = viewOptions.warpShowNames
		val informationIndices = viewOptions.warpShowIndices
		val informationSelectedOnly = filterSelectedOnly
		val selectedLayerId = if (allowSelectionChrome) canvasState.selectedLayerId else null
		val selectedDeformerId = if (allowSelectionChrome) canvasState.selectedDeformerId else null
		val effectiveSelectedLayerIds = effectiveSelectedLayerIds(
			allowSelectionChrome = allowSelectionChrome,
			mode = mode,
			editorObjectMode = editor.objectMode,
			editorObjects = editor.objects,
			selectedLayerId = selectedLayerId,
			selectedLayerIds = canvasState.selectedLayerIds,
		)
		val hasActiveSelection = effectiveSelectedLayerIds.isNotEmpty() || selectedDeformerId != null
		val isDimmingActive = dimUnselected && hasActiveSelection

		// Hover annotation: a wash over the artwork in the component's own colour, not a box around
		// it. A deformer owns no texture of its own, so previewing one lights up everything it
		// deforms — which is exactly what the deformer is.
		val hoveredLayerId = if (allowSelectionChrome) (editor.hoveredLayerId ?: viewModel.liveHoveredLayerId() ?: canvasState.hoveredLayerId) else null
		val hoveredDeformerId = if (allowSelectionChrome) (editor.hoveredDeformerId ?: viewModel.liveHoveredDeformerId() ?: canvasState.hoveredDeformerId) else null

		val nativeFrame = frameFlow.value
		// The preview runtimes' GPU work for this frame runs here, in the window's Skia context, so the
		// texture drawn below is the frame just requested.
		previewTick.intValue
		val previewDrawn = if (mode == CanvasMode.PREVIEW) previewGpu?.takeIf { it.valid() }?.let { gpu -> gpu.drain(); gpu.resources.frame(renderKey) } else null
		val nativeVisibility = canvasState.nativePreviewVisibility
		val nativeVisibilitySupported = !nativeVisibility.revealsDocumentHidden &&
			(nativeVisibility.hiddenDrawableIds.isEmpty() || viewModel.previewSupportsDrawableHiding) &&
			(nativeVisibility.drawableDrawOrders.isEmpty() || viewModel.previewSupportsDrawOrderOverride)
		// Path guides never paint outside the Edit tab (see 3e), so they cannot force the
		// preview off its native SDK frame.
		val canUseNativeSdk = mode == CanvasMode.PREVIEW &&
			nativeVisibilitySupported &&
			previewWarpIds.isEmpty() && previewRotationIds.isEmpty() && !showMesh && !informationSelectedOnly && showTexture &&
			!isDimmingActive &&
			hoveredLayerId == null && hoveredDeformerId == null &&
			(!showSelectionBounds || !hasActiveSelection) &&
			simulated == null && simulationOverlay == null &&
			nativeFrame != null && previewDrawn != null &&
			previewDrawn.width == w && previewDrawn.height == h

		// A snapshot hover temporarily replaces the current model, including its guides and paint tiles.
		val composited = previewGpu?.takeIf { it.composited.value && it.compositing }
		if (canUseNativeSdk && snapshotGeometry == null && composited != null) {
			// The window draws this view's frames under its picture, each frame, through a hole cut here;
			// background, boundary, and live camera transform are computed dynamically inside paint so
			// pan/zoom never invalidates Compose's cached window picture.
			val wasHole = previewHole.get()
			setPreviewHoleActive(true)
			previewHoleHolder.updateAndShow(
				gpu = composited,
				viewId = renderKey,
				forceShow = !wasHole,
				camera = camera,
				model = model,
				background = background,
				checkerboardBrush = checkerboardBrush,
				solidBackground = solidBackground,
				drawDensity = androidx.compose.ui.unit.Density(density, fontScale),
				drawDirection = layoutDirection,
				holeSize = size,
				presentationOrigin = canvasOrigin,
			)
			drawRect(Color.Transparent, blendMode = BlendMode.Clear)
			return@CompositedCanvas
		}

		// Non-composited fallback (non-hole Preview, snapshot): subscribe to live camera ticks.
		if (mode != CanvasMode.EDIT && !editComposited) observeLiveFallback()

		if (mode != CanvasMode.EDIT) drawCanvasBackground(background.kind, checkerboardBrush, solidBackground)

		val viewport = computeViewport(model, w, h)
		// While the camera pans, cached passes are drawn shifted rather than drawn again every step;
		// the pan's release draws them once more at the final camera.
		val panning = camera.isDragging
		fun panShift(key: List<Any?>): PanShift = PanShift(
			key.map { if (it === viewport) viewport.copy(offsetX = 0.0, offsetY = 0.0) else it },
			viewport.offsetX, viewport.offsetY, panning,
		)

		// 2. Draw physical-pixel-snapped 1px canvas boundary
		drawCrispCanvasBoundary(viewport)

		// 3. Multi-channel Rendering: Texture, Mesh, Warp
		// Reference layers pinned to another keyform stay off the canvas at this pose.
		val pinnedAway = if (mode == CanvasMode.EDIT) canvasState.pinnedAwayReferenceIds else emptySet()
		val shownLayerIds = canvasState.effectiveVisibleLayerIds.let { if (pinnedAway.isEmpty()) it else it - pinnedAway }
		val selectedDeformerDescendants = if (selectedDeformerId != null) {
			descendantLayersMemo.get(model, selectedDeformerId, canvasState.hierarchyParentOverrides)
		} else emptySet()
		val targetVisibleLayerIds: Set<String> = when {
			!informationSelectedOnly -> shownLayerIds
			effectiveSelectedLayerIds.isNotEmpty() -> shownLayerIds.filter { it in effectiveSelectedLayerIds }.toSet()
			selectedDeformerId != null -> shownLayerIds.filter { it in selectedDeformerDescendants }.toSet()
			else -> shownLayerIds
		}

		val highlightedLayerIds: Set<String>? = when {
			effectiveSelectedLayerIds.isNotEmpty() -> effectiveSelectedLayerIds
			selectedDeformerId != null -> selectedDeformerDescendants
			else -> null
		}
		val showUnmasked = mode == CanvasMode.EDIT && viewOptions.showUnmasked
		// The onion skin, the simulation and the saved pose over the artwork: undimmed, and clipped or whole as it is.
		val ghostOptions = ArtworkOptions(
			visibleLayerIds = targetVisibleLayerIds,
			drawOrderOverrides = canvasState.drawOrderOverrides,
			highlightedLayerIds = highlightedLayerIds.takeIf { showUnmasked },
			showUnmasked = showUnmasked,
		)

		val accentArgb = colors.accent.toArgb()
		val hoverTintLayerIds = when {
			hoveredLayerId != null -> setOf(hoveredLayerId)
			hoveredDeformerId != null -> descendantLayersMemo.get(model, hoveredDeformerId, canvasState.hierarchyParentOverrides)
			else -> null
		}
		val hoverTintColor = if (hoveredLayerId != null || hoveredDeformerId != null) accentArgb else 0

		val warpIds = if (mode == CanvasMode.EDIT) editor.activeWarpIds(canvasState) else previewWarpIds
		val rotationIds = if (mode == CanvasMode.EDIT) editor.activeRotationIds(canvasState) else previewRotationIds
		val informationPose = informationPose(nativeFrame)
		val activeEditPose = if (mode == CanvasMode.EDIT && paintSession == null)
			viewModel.canvasPose(canvasState, viewModel.livePose.value)
		else emptyMap()
		val activeEditGeometry: io.github.psd2live.rig.model.RigDeformedGeometry? = null
		val isTransientEditModel = model !== baseModel
		val activeGuidePose = if (mode == CanvasMode.PREVIEW) informationPose else activeEditPose
		val warpEvalPose = activeGuidePose
		val activeWarpPoints = warpPointsMemo.points(model.rig.puppet, warpEvalPose, warpIds)

		if (canUseNativeSdk && snapshotGeometry == null) {
			setPreviewHoleActive(false)
			previewHoleHolder.hide(previewGpu, renderKey)
			// Drawn in this draw, for this frame's request: the texture already matches the camera.
			drawGpuFrame(previewDrawn, presentationOrigin = canvasOrigin)
		} else if (snapshotGeometry == null) {
			if (previewHole.get()) {
				setPreviewHoleActive(false)
				previewHoleHolder.hide(previewGpu, renderKey)
			}
			// Paint is an isolated document-canvas session: its live tiles belong only on the Edit
			// tab, and only until Apply writes them into RigPreviewModel. The Preview tab always
			// keeps showing the last committed atlas, never an in-progress stroke.
			// Document-space paint tiles only line up with the mesh at rest; driving the other
			// layers with the live pose would leave the stroke floating off the art.
			// One geometry per (model, pose, simulation frame): every redraw (a GPU frame arriving, a hover) must
			// see the same instance, or the passes keyed on it would draw again and again.
			val geometry = drawnGeometry.geometry(model, activeEditGeometry,
				if (mode == CanvasMode.EDIT) activeEditPose else informationPose, simulated, transient = isTransientEditModel)

				val modelRef = IdentityKey(model)
				val puppetRef = IdentityKey(model.rig.puppet)
				val atlasRef = IdentityKey(model.atlas)
				val geometryRef = IdentityKey(geometry)
				val guideContentKey = listOf(
					modelRef, activeEditPose, IdentityKey(activeEditGeometry), informationPose,
					viewOptions, warpIds, rotationIds, IdentityKey(activeWarpPoints), targetVisibleLayerIds,
					selectedLayerId, effectiveSelectedLayerIds, selectedDeformerId,
					hoveredLayerId, hoveredDeformerId, accentArgb,
					canvasState.hierarchyParentOverrides, editor.hierarchyMode, editor.focusLevel, editor.objects,
					editor.glueSwapped, editor.drawsTransformBox,
					canvasState.pathShowWidth, canvasState.pathShowHardness,
				)
				val guideKey = guideContentKey + listOf(viewport, w, h)
				val transformBoxOwnsSelection = mode == CanvasMode.EDIT && editor.drawsTransformBox
				// Selection boxes are the only readers of these bounds; preview frames and unselected edits skip the
				// full vertex scan. Memoized across pan/zoom.
				// In Object Focus, CanvasEditorOverlay draws the crisp smooth hover silhouette directly, so avoid
				// stacking a second GPU hover silhouette on top of it.
				val overlayOwnsHoverSilhouette = mode == CanvasMode.EDIT && editor.inObjectFocus
				val hoveredDrawables: List<io.github.psd2live.rig.model.Drawable> =
					if (allowSelectionChrome && !overlayOwnsHoverSilhouette && hoveredLayerId != null && hoveredLayerId !in effectiveSelectedLayerIds) {
						model.rig.puppet.drawables.filter { d ->
							if (d.mesh == null || d.id !in geometry.worldPositions) return@filter false
							val ownLayerId = model.rig.ownLayerIdByDrawableId[d.id.raw] ?: model.rig.layerIdByDrawableId[d.id.raw]
							val texLayerId = model.rig.layerIdByDrawableId[d.id.raw]
							ownLayerId == hoveredLayerId && (texLayerId == null || texLayerId in targetVisibleLayerIds)
						}
					} else emptyList()
				val hoveredNonWarpDeformerId = hoveredDeformerId?.takeIf { defId ->
					allowSelectionChrome && defId != selectedDeformerId &&
						model.rig.puppet.deformers.firstOrNull { it.id.raw == defId } !is io.github.psd2live.rig.model.Deformer.Warp
				}
				val selectionBounds = showSelectionBounds && !transformBoxOwnsSelection &&
					(effectiveSelectedLayerIds.isNotEmpty() || (mode == CanvasMode.EDIT && selectedDeformerId != null))
				val (drawableBounds, deformerBounds) = if (selectionBounds || hoveredNonWarpDeformerId != null) {
					selectionBoundsMemo.bounds(model, geometry)
				} else {
					emptyMap<String, Bounds>() to emptyMap()
				}
				val deformEditTarget = selectedDeformerId?.takeIf {
					mode == CanvasMode.EDIT && showRotation && (
						editor.hierarchyMode == EditHierarchyMode.DEFORM ||
							editor.hierarchyMode == EditHierarchyMode.EDIT
						)
				}
				val globalRotationIds = when {
					mode != CanvasMode.EDIT -> emptySet()
					deformEditTarget != null -> rotationIds - deformEditTarget
					else -> rotationIds
				}
				// The rig guides the GPU draws itself; their names and indices are Compose text over its frame.
				// 3e's paths. A path belongs to the part it deforms, so it is drawn only while that part (or the part's
				// deformer) is selected -- an edit-time guide, never part of the Preview tab's render. Hovering a
				// part in the tree previews its path, the instant feedback the warp channel gives.
				val pathsShown = mode == CanvasMode.EDIT && showDeformPaths && model.rig.puppet.deformPaths.isNotEmpty()
				val selectedPathIds: Set<String> = if (!pathsShown) emptySet() else {
					model.rig.puppet.deformPaths.filter { path ->
						val layerId = model.rig.ownLayerIdByDrawableId[path.drawableId.raw] ?: path.drawableId.raw
						(selectedLayerId != null && layerId == selectedLayerId) ||
							(selectedDeformerId != null && layerId in selectedDeformerDescendants)
					}.mapTo(HashSet()) { it.id }
				}
				val hoveredPathIds: Set<String> = if (!pathsShown) emptySet() else model.rig.puppet.deformPaths.filter { path ->
					hoveredLayerId != null && (model.rig.ownLayerIdByDrawableId[path.drawableId.raw] ?: path.drawableId.raw) == hoveredLayerId
				}.mapTo(HashSet()) { it.id }
				val pathIds = selectedPathIds + hoveredPathIds
				fun forEachSelectionBox(emit: (Bounds, java.awt.Color, Float, Int) -> Unit) {
					if (showSelectionBounds && !transformBoxOwnsSelection) {
						val primaryTone = java.awt.Color(accentArgb, true)
						val secondaryTone = java.awt.Color(colors.accent.copy(alpha = 0.60f).toArgb(), true)
						for (layerId in effectiveSelectedLayerIds) {
							val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == layerId }?.key
							val bounds = drawableId?.let(drawableBounds::get) ?: continue
							val isPrimary = layerId == selectedLayerId || effectiveSelectedLayerIds.size == 1
							emit(bounds, if (isPrimary) primaryTone else secondaryTone, if (isPrimary) 1.5f else 1.25f, if (isPrimary) 8 else 5)
						}
						if (mode == CanvasMode.EDIT) selectedDeformerId?.let { defId ->
							val def = model.rig.puppet.deformers.firstOrNull { it.id.raw == defId }
							if (def !is io.github.psd2live.rig.model.Deformer.Warp) {
								deformerBounds[defId]?.let { emit(it, primaryTone, 1.5f, 8) }
							}
						}
					}
					if (hoveredNonWarpDeformerId != null) {
						val hoverTone = java.awt.Color(colors.accent.copy(alpha = 0.68f).toArgb(), true)
						deformerBounds[hoveredNonWarpDeformerId]?.let { emit(it, hoverTone, 1.25f, 5) }
					}
				}
				fun gpuRigGuides(): List<OverlayItem> {
					if (!gpuReady) return emptyList()
					// RigGuides outputs world-space coordinates; using a zero-offset viewport makes the
					// result 100% invariant under pan (only depends on viewport.scale and guide content).
					val rigGuidesKey = listOf(guideContentKey, geometryRef, pathIds, viewport.scale)
					return rigGuidesMemo.items(rigGuidesKey) {
						val scaleViewport = viewport.copy(offsetX = 0.0, offsetY = 0.0)
						val guides = RigGuides(scaleViewport)
						if (globalRotationIds.isNotEmpty()) {
							guides.rotations(io.github.psd2live.core.RigInformationOverlay.rotationNeedles(model.rig.puppet, activeGuidePose,
								scaleViewport, globalRotationIds, selectedDeformerId, hoveredDeformerId, dimUnselected))
						}
						forEachSelectionBox { bounds, tone, stroke, corner ->
							guides.selectionBox(bounds, tone, stroke = stroke, cornerBracketLength = corner)
						}
						if (warpIds.isNotEmpty()) {
							guides.warps(io.github.psd2live.core.RigInformationOverlay.warpLayers(model.rig.puppet, activeWarpPoints, warpIds,
								selectedDeformerId, hoveredDeformerId, dimUnselected))
						}
						if (pathIds.isNotEmpty()) {
							guides.paths(io.github.psd2live.core.RigInformationOverlay.deformPathLooks(model.rig.puppet, geometry, scaleViewport,
								pathIds, showWidth = canvasState.pathShowWidth, showHardness = canvasState.pathShowHardness,
								selectedPathIds = selectedPathIds, hoveredPathIds = hoveredPathIds))
						}
						guides.items
					}
				}

				// 3b's choice of meshes. The GPU draws them in its frame; the Java2D guide pass draws them in software.
				// Preview Mesh (read-only wireframe for non-edited / object-level / hovered meshes) ONLY renders
				// when showPreviewMesh is explicitly ON, so editing or hovering other parts never pops up yellow wireframes.
				val allowPreviewWireframe = if (mode == CanvasMode.EDIT) {
					shouldRenderPreviewMeshWireframe(
						editor.hierarchyMode,
						showPreviewMesh,
						viewOptions.meshWireframeScope,
					)
				} else {
					showPreviewMesh
				}
				val wireItems: List<WireItem> = if (!allowPreviewWireframe) emptyList() else buildList {
					fun wire(drawable: io.github.psd2live.rig.model.Drawable, selected: Boolean, dimmed: Boolean, hovered: Boolean = false) {
						if (drawable.mesh == null || drawable.id !in geometry.worldPositions) return
						val layerId = model.rig.layerIdByDrawableId[drawable.id.raw] ?: return
						if (layerId !in targetVisibleLayerIds) return
						add(WireItem(drawable, layerId, selected, dimmed, hovered))
					}
					if (mode == CanvasMode.EDIT) {
						val overlayDrawsMesh = editor.hierarchyMode == EditHierarchyMode.EDIT ||
							((editor.hierarchyMode == EditHierarchyMode.DEFORM || editor.hierarchyMode == EditHierarchyMode.SIMULATE) &&
								editor.target()?.kind == "mesh")
						if (!overlayDrawsMesh && effectiveSelectedLayerIds.isNotEmpty()) {
							for (drawable in model.rig.puppet.drawables) {
								val ownId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: model.rig.layerIdByDrawableId[drawable.id.raw]
								if (ownId in effectiveSelectedLayerIds) wire(drawable, selected = true, dimmed = false)
							}
						}
						if (hoveredLayerId != null && hoveredLayerId !in effectiveSelectedLayerIds) {
							for (drawable in model.rig.puppet.drawables) {
								val ownId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: model.rig.layerIdByDrawableId[drawable.id.raw]
								if (ownId == hoveredLayerId) wire(drawable, selected = false, dimmed = false, hovered = true)
							}
						}
					} else {
						for (drawable in model.rig.puppet.drawables) {
							wire(drawable, selected = false, dimmed = false)
						}
					}
				}

				// 3a''. Reference images and layers under the model: drawn before the artwork, whose frame clears to transparent.
				// Background references are drawn by the separate live pass below the rig.
				val referenceLayersShown = mode == CanvasMode.EDIT && showTexture && model.referenceLayerIds.isNotEmpty()
				if (referenceLayersShown && !viewOptions.referenceLayersOver) drawIntoCanvas { target ->
					ReferenceLayerPainter.paint(target.skiaCanvas, model, geometry, viewport, targetVisibleLayerIds)
				}

				// 3a. Texture Channel. The artwork always renders opaque; legibility of the
				// overlays comes from the focus/dim options instead of a global transparency.
				val paintLayerId = paintSession?.layerId
				val effectiveVisible = if (paintLayerId != null) {
					targetVisibleLayerIds - setOf(paintLayerId)
				} else {
					targetVisibleLayerIds
				}
				if (gpuReady) {
					val options = ArtworkOptions(
						visibleLayerIds = effectiveVisible,
						drawOrderOverrides = canvasState.drawOrderOverrides,
						dimUnselected = dimUnselected,
						highlightedLayerIds = highlightedLayerIds,
						dimmedAlphaMultiplier = dimUnselectedOpacity,
						tintLayerIds = hoverTintLayerIds,
						tintColor = hoverTintColor,
						showUnmasked = showUnmasked,
					)
					val wireKey = wireItems.map { listOf(it.drawable.id, it.selected, it.dimmed, it.hovered) }
					val hoverSilhouetteKey = if (hoveredDrawables.isEmpty() || hoverTintColor == 0) null
						else hoveredDrawables.map { it.id } to hoverTintColor
					val gpuPaint = paintSession?.takeIf { showTexture && it.gpuPreview }
					CanvasGpu.draw(awtWindow, gpuKey, listOf(puppetRef, atlasRef, geometryRef, viewport, w, h, options, showTexture, sourcePixels, wireKey,
						hoverSilhouetteKey, guideKey, pathIds, canvasState.pathShowWidth, canvasState.pathShowHardness,
						IdentityKey(gpuPaint), gpuPaint?.gpuVersion)) {
						val paint = gpuPaint?.let { session ->
							val full = paintUploaded[0] !== session
							paintUploaded[0] = session
							io.github.psd2live.render.PaintScene(session, session.docWidth, session.docHeight,
								listOfNotNull(session.takeGpuUpload(full)), session.shownCorners)
						}
						val rigSnapshot = renderSnapshotMemo.snapshot(model, sourcePixels)
						val pageOverride = renderSnapshotMemo.pageOverride(model, sourcePixels)
						val artworkPlan = if (showTexture) artworkDrawListMemo.build(model, geometry, options, pageOverride) else ArtworkPlan.EMPTY
						val hoverSilhouetteItems = if (hoverSilhouetteKey == null) emptyList()
							else MeshWireframe.hoverSilhouette(geometry, hoveredDrawables, hoverTintColor)
						CanvasScene(
							w, h, viewport,
							rigSnapshot,
							geometry,
							artworkPlan.draws,
							OverlayScene(meshWireframeMemo.items(geometry, wireItems, wireKey, showTexture) + hoverSilhouetteItems + gpuRigGuides()),
							paint,
							nodes = artworkPlan.nodes,
						)
					}?.let { drawGpuFrame(it) }
				} else if (showTexture && editingPainter != null) drawIntoCanvas { target ->
					val key = listOf(
						IdentityKey(editingPainter), puppetRef, geometryRef, viewport, w, h,
						effectiveVisible, canvasState.drawOrderOverrides, dimUnselected, dimUnselectedOpacity,
						highlightedLayerIds, hoverTintLayerIds, hoverTintColor, showUnmasked, IdentityKey(sourceImages),
					)
					artworkCache.draw(target.skiaCanvas, key, w, h, panShift(key)) { recording ->
						editingPainter.paint(
							recording, model, geometry, viewport, 1.0f,
							visibleLayerIds = effectiveVisible,
							drawOrderOverrides = canvasState.drawOrderOverrides,
							dimUnselected = dimUnselected,
							highlightedLayerIds = highlightedLayerIds,
							dimmedAlphaMultiplier = dimUnselectedOpacity,
							tintLayerIds = hoverTintLayerIds,
							tintColor = hoverTintColor,
							showUnmasked = showUnmasked,
							sources = sourceImages,
						)
					}
				}

			// 3a''. Reference layers over the model, when the view asks for them there.
			if (mode == CanvasMode.EDIT && showTexture && viewOptions.referenceLayersOver && model.referenceLayerIds.isNotEmpty()) drawIntoCanvas { target ->
				ReferenceLayerPainter.paint(target.skiaCanvas, model, geometry, viewport, targetVisibleLayerIds)
			}

			// 3a'. Layout reference and density heatmap over the artwork, in canvas units.
			if (mode == CanvasMode.EDIT && viewOptions.densityHeatmap) {
				for (drawable in model.rig.puppet.drawables) {
					val layerId = model.rig.layerIdByDrawableId[drawable.id.raw] ?: continue
					if (layerId !in effectiveVisible) continue
					val value = layerDensity[layerId] ?: continue
					val mesh = drawable.mesh ?: continue
					val positions = geometry.worldPositions[drawable.id] ?: continue
					val path = androidx.compose.ui.graphics.Path()
					for (offset in mesh.indices.indices step 3) {
						val a = mesh.indices[offset]; val b = mesh.indices[offset + 1]; val c = mesh.indices[offset + 2]
						path.moveTo(viewport.x(positions[a * 2]).toFloat(), viewport.yFromWorld(positions[a * 2 + 1]).toFloat())
						path.lineTo(viewport.x(positions[b * 2]).toFloat(), viewport.yFromWorld(positions[b * 2 + 1]).toFloat())
						path.lineTo(viewport.x(positions[c * 2]).toFloat(), viewport.yFromWorld(positions[c * 2 + 1]).toFloat())
						path.close()
					}
					drawPath(path, io.github.psd2live.ui.views.texture.heatColor(io.github.psd2live.ui.state.TextureDensity.heat(value)).copy(alpha = 0.5f))
				}
			}
			// Foreground reference images are in their own live canvas above the artwork.

			// The Java2D guide pass is the software path's: with the GPU every guide is in its frame.
			val guideImage = if (gpuReady) null else guideCache.imageFor(guideKey, w, h, panShift(guideKey)) { g ->
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
				// Whether any section drew: an empty pass is neither converted nor composited.
				var painted = false

				// 3b. Mesh Channel (Wireframe), in software only; the GPU draws it in its frame.
				if (!gpuReady && wireItems.isNotEmpty()) {
					painted = true
					for (item in wireItems) {
						val mesh = item.drawable.mesh ?: continue
						val positions = geometry.worldPositions[item.drawable.id] ?: continue
						val strokeWidth = MeshWireframe.strokeWidth(item)
						// Opaque artwork needs a dark halo under every wire so the mesh stays readable.
						fun drawEdges(color: java.awt.Color, width: Float) {
							g.color = color
							g.stroke = BasicStroke(width)
							val edges = MeshWireframe.uniqueEdges(mesh.indices)
							for (e in edges.indices step 2) {
								val a = edges[e]
								val b = edges[e + 1]
								if (a * 2 + 1 >= positions.size || b * 2 + 1 >= positions.size) continue
								g.drawLine(
									viewport.x(positions[a * 2]).toInt(),
									viewport.yFromWorld(positions[a * 2 + 1]).toInt(),
									viewport.x(positions[b * 2]).toInt(),
									viewport.yFromWorld(positions[b * 2 + 1]).toInt(),
								)
							}
						}
						if (showTexture && !item.dimmed) drawEdges(java.awt.Color(12, 13, 16, 140), strokeWidth + 1.6f)
						drawEdges(MeshWireframe.wireColor(item), strokeWidth)
					}
				}

				// 3c. Rotation Channel (RigInformationOverlay). Same ownership as warps: the
				// editor decides which rotations show via showRotation; the Compose overlay draws
				// the interactive needle for the edit target when that toggle is on.
				if (globalRotationIds.isNotEmpty()) {
					painted = true
					io.github.psd2live.core.RigInformationOverlay.paintRotations(
						g, model.rig.puppet,
						activeGuidePose,
						viewport, globalRotationIds,
						labels = informationNames,
						selectedDeformerId = selectedDeformerId,
						hoveredDeformerId = hoveredDeformerId,
						dimUnselected = dimUnselected,
					)
				}

				// Global Selection Bounding Box (across all modes if enabled).
				// The transform tool draws its own box around `editor.objects`, which is not the
				// same set as the hierarchy selection — a multi-object pick frames several layers
				// while this one frames a single layer — so letting both draw stacks two different
				// rectangles over the same artwork. The transform box wins: it is the one that is
				// dragged. Every other tool leaves this as the only selection feedback.
				forEachSelectionBox { bounds, tone, stroke, corner ->
					painted = true
					RigCanvasSupport.paintSelectionBounds(
						g, bounds, viewport, tone,
						stroke = stroke, isDashed = false, cornerBracketLength = corner,
					)
				}

				// Smooth hover silhouette in software path (chained boundary paths with round joins).
				if (hoveredDrawables.isNotEmpty() && hoverTintColor != 0) {
					painted = true
					val hoverColor = java.awt.Color(hoverTintColor, true)
					for (drawable in hoveredDrawables) {
						val mesh = drawable.mesh ?: continue
						val positions = geometry.worldPositions[drawable.id] ?: continue
						val vertexCount = positions.size / 2
						val chains = MeshWireframe.boundaryChains(mesh.indices)
						val path = java.awt.geom.Path2D.Float()
						for (chain in chains) {
							var moved = false
							for (v in chain.vertices) {
								if (v !in 0 until vertexCount) continue
								val sx = viewport.x(positions[v * 2]).toFloat()
								val sy = viewport.yFromWorld(positions[v * 2 + 1]).toFloat()
								if (!moved) { path.moveTo(sx, sy); moved = true } else path.lineTo(sx, sy)
							}
							if (moved && chain.closed) path.closePath()
						}
						g.color = java.awt.Color(12, 13, 16, 76)
						g.stroke = BasicStroke(2.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
						g.draw(path)
						g.color = hoverColor
						g.stroke = BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
						g.draw(path)
					}
				}

				// 3d. Warp Channel (RigInformationOverlay).
				if (warpIds.isNotEmpty()) {
					painted = true
					io.github.psd2live.core.RigInformationOverlay.paint(
						g, model.rig.puppet,
						activeGuidePose,
						viewport, warpIds,
						labels = informationNames,
						pointIndices = informationIndices,
						selectedDeformerId = selectedDeformerId,
						hoveredDeformerId = hoveredDeformerId,
						dimUnselected = dimUnselected,
						pointsById = activeWarpPoints,
					)
				}

				// 3e. Deform Paths (RigInformationOverlay). A path belongs to the part it
				// deforms, so it is drawn only while that part (or the part's deformer) is
				// selected -- an edit-time guide, never part of the Preview tab's render.
				if (pathIds.isNotEmpty()) {
					painted = true
					io.github.psd2live.core.RigInformationOverlay.paintDeformPaths(
						g = g,
						model = model.rig.puppet,
						geometry = geometry,
						viewport = viewport,
						pathIds = pathIds,
						labels = false,
						pointIndices = informationIndices,
						showWidth = canvasState.pathShowWidth,
						showHardness = canvasState.pathShowHardness,
						selectedPathIds = selectedPathIds,
						hoveredPathIds = hoveredPathIds,
					)
				}
				painted
			}
			if (guideImage != null) drawImage(guideImage, topLeft = guideCache.offset)
			if (gpuReady && (informationNames || informationIndices)) {
				// guideKey misses the simulated geometry the paths follow, so the label key adds it.
				val guidePose = activeGuidePose
				val labels = guideLabels.labels(guideKey + listOf(geometry, pathIds)) {
					buildList {
						for (layer in io.github.psd2live.core.RigInformationOverlay.warpLayers(model.rig.puppet, activeWarpPoints,
							warpIds, selectedDeformerId, hoveredDeformerId, dimUnselected)) {
							if (layer.isDimmed) continue
							val p = layer.points
							val w = layer.warp
							if (informationIndices) for (i in 0 until minOf(p.size / 2, (w.rows + 1) * (w.columns + 1))) {
								add(GuideLabel(i.toString(), viewport.x(p[i * 2]).toFloat() + 3f,
									viewport.yFromWorld(p[i * 2 + 1]).toFloat() - 3f, layer.wireColor.rgb, plate = false))
							}
							if (informationNames && layer.isActive && p.size >= 2) add(GuideLabel(sanitizeDeformerLabel(w.name),
								viewport.x(p[0]).toFloat().coerceAtLeast(0f) + 3f, viewport.yFromWorld(p[1]).toFloat().coerceAtLeast(16f),
								layer.wireColor.rgb, plate = true))
						}
						if (informationIndices && pathIds.isNotEmpty()) {
							for (look in io.github.psd2live.core.RigInformationOverlay.deformPathLooks(model.rig.puppet, geometry, viewport,
									pathIds, selectedPathIds = selectedPathIds, hoveredPathIds = hoveredPathIds)) {
								if (look.isDimmed && !look.isSelected && !look.isHovered) continue
								look.screenPoints.forEachIndexed { i, (x, y) ->
									add(GuideLabel(i.toString(), x + 6f, y - 4f, -1, plate = true))
								}
							}
						}
						if (informationNames) for (needle in io.github.psd2live.core.RigInformationOverlay.rotationNeedles(model.rig.puppet,
								guidePose, viewport, globalRotationIds, selectedDeformerId, hoveredDeformerId, dimUnselected)) {
							if (needle.dimmed) continue
							add(GuideLabel(sanitizeDeformerLabel(needle.rotation.name), needle.pivot.x.coerceAtLeast(0f) + 3f,
								(needle.pivot.y - 10f).coerceAtLeast(16f), needle.color.rgb, plate = true))
						}
					}
				}
				for (label in labels) {
					val layout = guideLabelMeasurer.measure(label.text, typography.caption)
					val top = label.baseline - layout.firstBaseline
					if (label.plate) {
						val padX = 6f
						val padY = 2f
						val origin = Offset(label.x - padX, top - padY)
						val extent = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f)
						val radius = androidx.compose.ui.geometry.CornerRadius(4f, 4f)
						drawRoundRect(colors.panelElevated.copy(alpha = 0.92f), origin, extent, radius)
						drawRoundRect(colors.divider, origin, extent, radius, style = Stroke(1f))
					}
					drawText(layout, color = if (label.plate) colors.textPrimary else Color(label.argb), topLeft = Offset(label.x, top))
				}
			}
			// Session tiles sit above the mesh overlays and never write into RigPreviewModel —
			// Apply (commitPaintSession) is what publishes them to the shared preview.
			if (showTexture && paintSession != null && !paintSession.gpuPreview) {
				val scale = viewport.scale
				// Tiles are raster pixels; a dense layer's raster is stretched over its canvas rectangle.
				// Shown where the layer was moved, scaled or turned to: its frame through the layer's transform.
				val corners = paintSession.shownCorners
				if (paintSession.frame.isIdentity || paintSession.frame.isAxisAligned) {
					val ox = corners[0]; val oy = corners[1]
					val sx = paintSession.docWidth / (corners[2] - corners[0]); val sy = paintSession.docHeight / (corners[5] - corners[1])
					for (tile in paintSession.previewTiles) {
						val left = Math.round(viewport.offsetX + (ox + tile.x / sx) * scale)
						val top = Math.round(viewport.offsetY + (oy + tile.y / sy) * scale)
						val right = Math.round(viewport.offsetX + (ox + (tile.x + tile.width) / sx) * scale)
						val bottom = Math.round(viewport.offsetY + (oy + (tile.y + tile.height) / sy) * scale)
						drawImage(
							image = tile.image,
							dstOffset = androidx.compose.ui.unit.IntOffset(left.toInt(), top.toInt()),
							dstSize = androidx.compose.ui.unit.IntSize(
								(right - left).toInt().coerceAtLeast(1),
								(bottom - top).toInt().coerceAtLeast(1)
							),
							filterQuality = androidx.compose.ui.graphics.FilterQuality.Low
						)
					}
				} else {
					// Turned: raster pixel (u, v) goes to the screen through the quad's two edges.
					val w = paintSession.docWidth.toFloat(); val h = paintSession.docHeight.toFloat()
					val matrix = androidx.compose.ui.graphics.Matrix().apply {
						this[0, 0] = (corners[2] - corners[0]) / w * scale.toFloat(); this[0, 1] = (corners[3] - corners[1]) / w * scale.toFloat()
						this[1, 0] = (corners[4] - corners[0]) / h * scale.toFloat(); this[1, 1] = (corners[5] - corners[1]) / h * scale.toFloat()
						this[3, 0] = (viewport.offsetX + corners[0] * scale).toFloat(); this[3, 1] = (viewport.offsetY + corners[1] * scale).toFloat()
					}
					withTransform({ transform(matrix) }) {
						for (tile in paintSession.previewTiles) drawImage(
							image = tile.image,
							dstOffset = androidx.compose.ui.unit.IntOffset(tile.x, tile.y),
							dstSize = androidx.compose.ui.unit.IntSize(tile.width, tile.height),
							filterQuality = androidx.compose.ui.graphics.FilterQuality.Low
						)
					}
				}
			}
		}
		// The onion skin's ghosts over the artwork, each one flattened layer faded and tinted as a whole, so meshes
		// overlapping within a ghost do not darken it. Their GPU views keep their frames while the ghost stays.
		val onion = onionFrame
		if (snapshotGeometry == null && onion != null) {
			val model = onion.model
			onion.ghosts.forEachIndexed { index, (ghost, ghostGeometry) ->
				val before = ghost.offset < 0
				val alpha = io.github.psd2live.ui.OnionSkin.alpha(ghost.offset, if (before) aids.onionBefore else aids.onionAfter, aids.onionOpacity)
				val tint = (if (before) aids.onionBeforeColor else aids.onionAfterColor).color(colors)
				drawFadedRigGhost(
					gpuReady = gpuReady,
					awtWindow = awtWindow,
					cacheKey = "$onionKey$index",
					model = model,
					geometry = ghostGeometry,
					viewport = viewport,
					width = w,
					height = h,
					options = ghostOptions,
					editingPainter = editingPainter,
					alpha = alpha,
					tint = tint,
				)
			}
		}
		// The reference simulation over the export: its meshes alone, faded, in one layer so they do not darken
		// where they overlap.
		if (simulationOverlay != null && snapshotGeometry == null) {
			val exported = drawnGeometry.geometry(model, activeEditGeometry,
				if (mode == CanvasMode.EDIT) activeEditPose else informationPose, null, transient = isTransientEditModel)
			val ghost = simulationGhost.geometry(exported, simulationOverlay)
			val simulatedLayers = simulationOverlay.positions.keys.mapTo(HashSet()) { model.rig.layerIdByDrawableId[it.raw] ?: it.raw }
			val options = ghostOptions.copy(visibleLayerIds = targetVisibleLayerIds.filterTo(HashSet()) { it in simulatedLayers })
			drawFadedRigGhost(
				gpuReady = gpuReady,
				awtWindow = awtWindow,
				cacheKey = simulationKey,
				model = model,
				geometry = ghost,
				viewport = viewport,
				width = w,
				height = h,
				options = options,
				editingPainter = editingPainter,
				alpha = SIMULATION_GHOST_ALPHA,
			)
		}
		// One faded layer for the whole saved pose, sharing the canvas camera and visibility.
		// Composite after rendering its parts so overlapping meshes do not darken the ghost.
		if (snapshotGeometry != null && gpuReady) {
			// The GPU frame is already one flattened layer, so fading the whole of it is the ghost.
			CanvasGpu.draw(awtWindow, ghostKey, listOf(IdentityKey(model.rig.puppet), IdentityKey(model.atlas), IdentityKey(snapshotGeometry), viewport, w, h, ghostOptions)) {
				ArtworkDrawList.buildPlan(model, snapshotGeometry, ghostOptions).let { plan -> CanvasScene(w, h, viewport, model.toRenderSnapshot(), snapshotGeometry, plan.draws, nodes = plan.nodes) }
			}?.let { drawGpuFrame(it, alpha = 0.6f) }
		} else if (snapshotGeometry != null && editingPainter != null) drawIntoCanvas { target ->
			val key = listOf(IdentityKey(editingPainter), IdentityKey(model), IdentityKey(snapshotGeometry), viewport, w, h, ghostOptions)
			snapshotArtworkCache.draw(target.skiaCanvas, key, w, h) { recording ->
				org.jetbrains.skia.Paint().use { fade ->
					fade.setAlphaf(0.6f)
					val saved = recording.saveLayer(org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat()), fade)
					try {
						editingPainter.paint(recording, model, snapshotGeometry, viewport, ghostOptions)
					} finally { recording.restoreToCount(saved) }
				}
			}
		}
	}

}
