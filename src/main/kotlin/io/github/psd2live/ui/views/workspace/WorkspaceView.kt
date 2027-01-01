/** Dockable hierarchy tree view, search/filtering, drag-and-drop reparenting, and draw-order ruler. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.application.ImageLayerInsertion
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.CreateRelation
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.DrawOrderRuler
import io.github.psd2live.ui.components.ModalDialogFrame
import io.github.psd2live.ui.components.PanelHoverCallout
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.FileDropIntent
import io.github.psd2live.ui.state.HierarchyModifierOwnership
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.TreeDropMark
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import io.github.psd2live.util.runBestEffort
import java.util.concurrent.CancellationException

@Composable
internal fun DockHierarchyView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	canvasMode: CanvasMode,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val model = state.previewModel

	val hierarchyHoverPreview = remember(model) { mutableStateOf<HierarchyHoverPreview?>(null) }
	var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

	Box(modifier = Modifier.fillMaxSize()) {
		Column(Modifier.fillMaxSize().onGloballyPositioned { rowCoords = it }) {
			if (model == null) {
				Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
					Text(
						text = tr("canvas.hierarchy.empty"),
						style = typography.caption.copy(fontSize = 11.sp),
						color = colors.textMuted,
						modifier = Modifier.padding(12.dp),
					)
				}
			} else {
				CompositionLocalProvider(LocalHierarchyHoverPreview provides hierarchyHoverPreview) {
					HierarchyTreeList(
						model = model,
						state = state,
						viewModel = viewModel,
						onRequestOpenDeformPaths = onRequestOpenDeformPaths,
						onRequestCreate = onRequestCreate,
					)
				}
			}
		}

		// Unified outside callout with directional arrow for both ArtMesh rows and relation traces
		if (model != null) {
			hierarchyHoverPreview.value?.let { hover ->
				val panel = rowCoords?.takeIf { it.isAttached }
				if (panel != null) {
					val anchorY = hover.centerYInRoot - panel.positionInRoot().y
					PanelHoverCallout(anchorYInAnchor = anchorY) {
						when (hover) {
							is HierarchyHoverPreview.Mesh -> HierarchyMeshPreviewContent(model, hover.drawableId)
							is HierarchyHoverPreview.Relation -> HierarchyRelationHoverPreview(model, hover.hover, hover.relations)
						}
					}
				}
			}
		}
	}
}

@Composable
internal fun rememberHierarchyScrollController(state: PSD2LiveState): HierarchyScrollController =
	remember(state.projectId, state.projectOpenGeneration) { HierarchyScrollController() }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HierarchyTreeList(
	model: RigPreviewModel,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	onRequestOpenDeformPaths: ((String) -> Unit)? = null,
	onRequestCreate: ((CreatePlacementKind, CreateRelation, Boolean, String) -> Unit)? = null,
) {
	val colors = LocalToolColors.current
	val expandedMap = remember(model) {
		mutableStateMapOf<String, Boolean>().apply {
			model.rig.puppet.deformers.forEach { put(it.id.raw, true) }
		}
	}

	val searchQuery = state.hierarchySearch
	val treeDragState = remember { TreeDragState() }
	viewModel.pendingSkeletonReparent?.let { change ->
		Popup(
			alignment = Alignment.Center,
			onDismissRequest = { viewModel.resolveSkeletonReparent(false) },
			properties = PopupProperties(focusable = true),
		) {
			ModalDialogFrame(
				width = 380.dp,
				title = tr("materials.editor.apply"),
				onDismiss = { viewModel.resolveSkeletonReparent(false) },
				onConfirm = { viewModel.resolveSkeletonReparent(true) },
				footer = {
					CompactButton(text = tr("action.cancel"), onClick = { viewModel.resolveSkeletonReparent(false) })
					CompactButton(text = tr("materials.editor.apply"), onClick = { viewModel.resolveSkeletonReparent(true) })
				},
			) {
				Text(tr("skeleton.reparent", change.child))
			}
		}
	}
	var treeRowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
	val density = LocalDensity.current

	val deformers = model.rig.puppet.deformers
	val drawables = model.rig.puppet.drawables
	val deformerById = remember(deformers) { deformers.associateBy { it.id.raw } }
	val drawableById = remember(drawables) { drawables.associateBy { it.id.raw } }
	val deformerNameById = remember(deformers) { deformers.associate { it.id.raw to it.name } }
	val parentOverrides = state.hierarchyParentOverrides

	var sort by remember { mutableStateOf(HierarchySort.decode(AppSettings.hierarchySort)) }
	var showDrawOrderNumbers by remember { mutableStateOf(AppSettings.showDrawOrderNumbers) }
	var showRelations by remember { mutableStateOf(AppSettings.showHierarchyRelations) }
	var showDrawOrderRuler by remember { mutableStateOf(AppSettings.showDrawOrderRuler) }
	var compactSingleChildDeformers by remember { mutableStateOf(AppSettings.compactSingleChildDeformers) }
	var pendingClipDrop by remember { mutableStateOf<PendingClipDrop?>(null) }
	var pendingDeformerDeleteId by remember { mutableStateOf<String?>(null) }
	val treeFocusRequester = remember { FocusRequester() }
	val treeEditable = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
	val hoverPreviewHost = LocalHierarchyHoverPreview.current
	// Plain HashMap rather than SnapshotStateMap: scrolling updates visible mesh row midpoints per frame and must
	// never fire SnapshotState invalidations on every row.
	val rowMidYByDrawableId = remember(model) { HashMap<String, Float>() }
	val gutterRowMidYByDrawableId = remember(model) { HashMap<String, Float>() }

	val relations = remember(model) { HierarchyRelationIndex.build(model) }
	val modifierOwnership = remember(model) { HierarchyModifierOwnership.build(model) }
	val deformerParentById = remember(deformers, parentOverrides) {
		deformers.associate { it.id.raw to effectiveParent(it.id.raw, it.parent?.raw, parentOverrides) }
	}

	// Where each mesh lies at rest, read only while an order needs it.
	val meshBounds = remember(model.rig.puppet, sort.mode.needsBounds) {
		if (!sort.mode.needsBounds) emptyMap()
		else try {
			RigCanvasSupport.evaluate(model).worldPositions
				.entries.mapNotNull { (id, positions) -> MeshBounds.ofWorld(positions)?.let { id.raw to it } }.toMap()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			System.err.println("[psd2live] WorkspaceView.meshBounds failed: ${e.javaClass.simpleName}: ${e.message ?: "no details"}")
			emptyMap()
		}
	}
	val sortDrawOrders = if (sort.mode == HierarchySortMode.DRAW_ORDER) state.drawOrderOverrides else null

	val (deformerChildrenMap, drawableChildrenMap) = remember(deformers, drawables, parentOverrides, sort, meshBounds, sortDrawOrders, relations) {
		val (deformerChildren, drawableChildren) = buildHierarchyChildrenMaps(deformers, drawables, parentOverrides)
		sortHierarchyChildren(deformerChildren, drawableChildren, sort, meshBounds, relations = relations) { drawable ->
			val layerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw
			state.getEffectiveDrawOrder(drawable.id.raw, layerId, drawable.drawOrder)
		}
	}

	val drawableIdsByLayer = remember(model) {
		buildMap<String, List<String>> {
			for ((drawableId, layerId) in model.rig.ownLayerIdByDrawableId) {
				if (drawableId in model.rig.seeThroughCopies) continue
				this[layerId] = (this[layerId].orEmpty() + drawableId).distinct()
			}
		}
	}
	val selectedDrawableIds = remember(state.selectedLayerId, state.selectedLayerIds, drawableIdsByLayer, drawableById) {
		val layers = state.selectedLayerIds + listOfNotNull(state.selectedLayerId)
		layers.flatMapTo(LinkedHashSet()) { layer ->
			drawableIdsByLayer[layer].orEmpty().ifEmpty { listOfNotNull(layer.takeIf { it in drawableById }) }
		}
	}
	val hoveredDrawableIds = remember(state.hoveredLayerId, drawableIdsByLayer, drawableById) {
		val layer = state.hoveredLayerId ?: return@remember emptySet<String>()
		drawableIdsByLayer[layer].orEmpty().ifEmpty { listOfNotNull(layer.takeIf { it in drawableById }) }.toSet()
	}
	val focalDrawableIds = remember(selectedDrawableIds, hoveredDrawableIds) {
		if (hoveredDrawableIds.isNotEmpty()) selectedDrawableIds + hoveredDrawableIds else selectedDrawableIds
	}
	val relationHighlight = remember(relations, focalDrawableIds) {
		relations.highlightsFor(focalDrawableIds)
	}
	val bones = model.rig.puppet.bones
	val boneById = remember(bones) { bones.associateBy { it.id.raw } }
	val boneChildrenMap = remember(bones, deformerById) {
		indexBoneChildrenByParent(bones, deformerById.keys)
	}
	val revealDrawable: (String) -> Unit = { targetDrawableId ->
		val target = drawableById[targetDrawableId]
		var parent = target?.let { effectiveParent(it.id.raw, it.parentDeformerId?.raw, parentOverrides) }
		val seen = HashSet<String>()
		while (parent != null && seen.add(parent)) {
			expandedMap[parent] = true
			parent = boneById[parent]?.parent
				?: effectiveParent(parent, deformerById[parent]?.parent?.raw, parentOverrides)
		}
		viewModel.selectDrawables(listOf(targetDrawableId))
	}
	val relationUi = HierarchyRelationUiContext(
		showRelations = showRelations,
		relations = relations,
		highlight = relationHighlight,
		selectedDrawableIds = selectedDrawableIds,
		focalDrawableIds = focalDrawableIds,
		rowMidYByDrawableId = rowMidYByDrawableId,
		allDrawables = drawables,
		drawableById = drawableById,
		deformerNameById = deformerNameById,
		onRevealDrawable = revealDrawable,
	)

	val rootDeformers = deformerChildrenMap[null].orEmpty()
	val rootBones = boneChildrenMap[null].orEmpty()
	val rootDrawables = drawableChildrenMap[null].orEmpty()

	// Resolve compacted chains for root deformers
	val rootChains = remember(rootDeformers, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compactSingleChildDeformers) {
		rootDeformers.map {
			resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compact = compactSingleChildDeformers)
		}
	}

	val searchFilter = remember(searchQuery, deformers, drawables, bones, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, parentOverrides) {
		buildHierarchySearchFilter(
			queryRaw = searchQuery,
			deformers = deformers,
			drawables = drawables,
			deformerChildren = deformerChildrenMap,
			drawableChildren = drawableChildrenMap,
			overrides = parentOverrides,
			bones = bones,
			boneChildren = boneChildrenMap,
		)
	}

	// Expand ancestors/matches outside composition so search can reveal nested hits.
	LaunchedEffect(searchFilter.expandIds, searchFilter.active) {
		if (!searchFilter.active) return@LaunchedEffect
		for (id in searchFilter.expandIds) {
			expandedMap[id] = true
		}
	}

	val scrollController = rememberHierarchyScrollController(state)
	val rowHeightPxForReveal = with(density) { TREE_ROW_HEIGHT_DP.dp.toPx() }
	val topPadPxForReveal = with(density) { 2.dp.toPx() }
	val ensureRowVisible: (Int) -> Unit = { idx ->
		scrollController.ensureRowVisible(idx, topPadPxForReveal, rowHeightPxForReveal)
	}

	val managedBoneDeformers = remember(model.rig.skeletonBinding) {
		model.rig.skeletonBinding?.bones.orEmpty().mapTo(HashSet<Any>()) { it.deformer as Any }
	}
	val childChainsByTailId = remember(deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compactSingleChildDeformers) {
		buildMap<String, List<CompactedDeformerChain>> {
			for ((parentId, children) in deformerChildrenMap) {
				if (parentId != null && children.isNotEmpty()) {
					put(
						parentId,
						children.map {
							resolveCompactedChain(it, deformerChildrenMap, drawableChildrenMap, boneChildrenMap, compact = compactSingleChildDeformers)
						},
					)
				}
			}
		}
	}
	val selectedAncestorDeformerIds = remember(deformerById, boneById, drawableById, selectedDrawableIds, state.selectedDeformerId, parentOverrides) {
		val ancestors = HashSet<String>()
		fun collectAncestors(startParent: String?) {
			var parent = startParent
			val seen = HashSet<String>()
			while (parent != null && seen.add(parent)) {
				ancestors.add(parent)
				val next = boneById[parent]?.parent
					?: effectiveParent(parent, deformerById[parent]?.parent?.raw, parentOverrides)
				parent = next
			}
		}
		for (drawableId in selectedDrawableIds) {
			val drawable = drawableById[drawableId]
			collectAncestors(drawable?.let { effectiveParent(it.id.raw, it.parentDeformerId?.raw, parentOverrides) })
		}
		state.selectedDeformerId?.let { deformerId ->
			val bone = boneById[deformerId]
			if (bone != null) {
				collectAncestors(bone.parent)
			} else {
				val deformer = deformerById[deformerId]
				collectAncestors(effectiveParent(deformerId, deformer?.parent?.raw, parentOverrides))
			}
		}
		ancestors
	}
	val selectedDescendantLabelByAncestor = remember(
		model, deformerById, boneById, drawableById, state.selectedLayerId, state.selectedDeformerId, selectedAncestorDeformerIds,
	) {
		if (selectedAncestorDeformerIds.isEmpty()) emptyMap()
		else {
			val label = when {
				state.selectedLayerId != null -> {
					val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == state.selectedLayerId }?.key
					drawableId?.let { drawableById[it]?.name } ?: state.selectedLayerId
				}
				state.selectedDeformerId != null -> boneById[state.selectedDeformerId]?.name
					?: deformerById[state.selectedDeformerId]?.name
					?: state.selectedDeformerId
				else -> null
			}
			if (label == null) emptyMap() else selectedAncestorDeformerIds.associateWith { label }
		}
	}
	val flatHierarchy by remember(
		rootChains,
		rootBones,
		rootDrawables,
		childChainsByTailId,
		boneChildrenMap,
		drawableChildrenMap,
		managedBoneDeformers,
		searchFilter,
		state.selectedDeformerId,
		selectedAncestorDeformerIds,
		selectedDrawableIds,
		model,
	) {
		derivedStateOf {
			buildHierarchyFlatData(
				rootChains = rootChains,
				rootBones = rootBones,
				rootDrawables = rootDrawables,
				childChainsByTailId = childChainsByTailId,
				boneChildrenMap = boneChildrenMap,
				drawableChildrenMap = drawableChildrenMap,
				expandedMap = expandedMap,
				managedBoneDeformers = managedBoneDeformers,
				searchFilter = searchFilter,
				selectedDeformerId = state.selectedDeformerId,
				selectedAncestorDeformerIds = selectedAncestorDeformerIds,
				selectedDrawableIds = selectedDrawableIds,
				model = model,
			)
		}
	}
	val overReferenceRows = if (!searchFilter.active) referenceRows(state, under = false) else emptyList()
	val underReferenceRows = if (!searchFilter.active) referenceRows(state, under = true) else emptyList()
	val displayModel = remember(overReferenceRows, flatHierarchy, underReferenceRows, relations, model) {
		buildHierarchyDisplayModel(overReferenceRows, flatHierarchy.rows, underReferenceRows, relations, model)
	}
	LaunchedEffect(state.selectedLayerId) {
		val selLayer = state.selectedLayerId ?: return@LaunchedEffect
		val dId = drawableIdsByLayer[selLayer]?.firstOrNull() ?: selLayer
		displayModel.drawableIndexById[dId]?.let(ensureRowVisible)
	}

	// Images and materials dropped from the system or library go where the pointer marks: into a deformer row,
	// just in front of or behind a mesh row (its upper or lower half), or at the root below the rows.
	val treeDropZone = Modifier.fileDropZone(viewModel.fileDrops, "hierarchy") { carried, local, _ ->
		val draggedMaterial = carried.material
		val draggedFolder = draggedMaterial != null && state.assets.folder(draggedMaterial.id) != null
		if (!carried.unknown && carried.rasters.isEmpty() && draggedMaterial == null) return@fileDropZone null
		val root = tr("canvas.hierarchy.root")
		val idx = HierarchyFixedRowMath.rowIndexAt(
			localY = local.y,
			rowCount = displayModel.rows.size,
			topPadPx = topPadPxForReveal,
			rowHeightPx = rowHeightPxForReveal,
			scrollOffsetPx = scrollController.offsetPx.toFloat(),
		)
		val hitRow = displayModel.rows.getOrNull(idx)
		val hitTop = if (idx >= 0) HierarchyFixedRowMath.rowTopY(idx, topPadPxForReveal, rowHeightPxForReveal, scrollController.offsetPx.toFloat()) else 0f
		val hitBottom = hitTop + rowHeightPxForReveal
		if (draggedFolder && hitRow != null) return@fileDropZone null
		when (hitRow) {
			null, is HierarchyDisplayRow.ReferenceItem, is HierarchyDisplayRow.SurfaceSliceItem ->
				FileDropIntent.InsertLayers(ImageLayerInsertion(), tr("drop.intent.insertInto", root), TreeDropMark.ROOT)
			is HierarchyDisplayRow.DeformerItem -> {
				val safeParent = modifierOwnership.nearestEditableParent(hitRow.row.chain.tail.id.raw, deformerParentById)
				val targetName = safeParent?.let { deformerNameById[it] ?: it } ?: root
				FileDropIntent.InsertLayers(
					ImageLayerInsertion(safeParent),
					tr("drop.intent.insertInto", targetName),
					TreeDropMark.INTO,
					hitTop,
					hitBottom,
				)
			}
			is HierarchyDisplayRow.BoneItem ->
				FileDropIntent.InsertLayers(
					ImageLayerInsertion(hitRow.row.bone.id.raw),
					tr("drop.intent.insertInto", hitRow.row.bone.name),
					TreeDropMark.INTO,
					hitTop,
					hitBottom,
				)
			is HierarchyDisplayRow.DrawableItem -> {
				val d = hitRow.row.drawable
				val rawParentDef = effectiveParent(d.id.raw, d.parentDeformerId?.raw, state.hierarchyParentOverrides)
				val parentDef = modifierOwnership.nearestEditableParent(rawParentDef, deformerParentById)
				val layerId = model.rig.ownLayerIdByDrawableId[d.id.raw] ?: d.id.raw
				val inFront = local.y < (hitTop + hitBottom) * 0.5f
				FileDropIntent.InsertLayers(
					ImageLayerInsertion(parentDef, layerId, inFront),
					tr(if (inFront) "drop.intent.insertFront" else "drop.intent.insertBehind", d.name),
					if (inFront) TreeDropMark.ABOVE else TreeDropMark.BELOW,
					hitTop,
					hitBottom,
				)
			}
		}
	}
	val fileDrag by viewModel.fileDrops.drag.collectAsState()
	val treeDrop = fileDrag?.takeIf { it.zone == "hierarchy" }?.intent as? FileDropIntent.InsertLayers

	Column(modifier = Modifier.fillMaxSize()) {
		// Search, the canvas the tree belongs to, expand and collapse.
		PanelToolbar(
			modifier = Modifier.tutorialTarget(TutorialTargetId.HIERARCHY_TOOLBAR),
			search = PanelSearch(searchQuery, viewModel::setHierarchySearch, tr("canvas.hierarchy.search")),
		) {
			Spacer(Modifier.weight(1f))
			if (state.activeWorkspace.canvases.size > 1) {
				PanelToolbarText(viewModel.canvasTitle(state.activeCanvas), modifier = Modifier.widthIn(max = 108.dp))
			}
			// A reference joins the hierarchy as one of its members, in front of the model at first.
			CompactIconButton(
				onClick = { viewModel.addReferenceImage() },
				enabled = state.analysis != null,
				tooltip = tr("references.add"),
				size = 22.dp,
			) { IconReferenceImage(tint = colors.textMuted, size = 13.dp) }
			HierarchyDisplayMenu(
				showDrawOrderNumbers = showDrawOrderNumbers,
				showRelations = showRelations,
				showDrawOrderRuler = showDrawOrderRuler,
				compactSingleChildDeformers = compactSingleChildDeformers,
				onToggleDrawOrderNumbers = { next ->
					showDrawOrderNumbers = next
					AppSettings.showDrawOrderNumbers = next
				},
				onToggleRelations = { next ->
					showRelations = next
					AppSettings.showHierarchyRelations = next
				},
				onToggleDrawOrderRuler = { next ->
					showDrawOrderRuler = next
					AppSettings.showDrawOrderRuler = next
				},
				onToggleCompactDeformers = { next ->
					compactSingleChildDeformers = next
					AppSettings.compactSingleChildDeformers = next
				},
				onShowAll = {
					viewModel.setAllLayersVisibility(true)
					val hiddenDeformers = deformers.filter { !state.isDeformerVisible(it.id.raw) }
					if (hiddenDeformers.isNotEmpty()) {
						viewModel.setDeformersVisibility(hiddenDeformers.associate { it.id.raw to true })
					}
					for (ref in overReferenceRows + underReferenceRows) {
						if (!ref.visible) viewModel.setReferenceVisible(ref.target, true)
					}
				},
				onHideAll = {
					viewModel.setAllLayersVisibility(false)
					for (ref in overReferenceRows + underReferenceRows) {
						if (ref.visible) viewModel.setReferenceVisible(ref.target, false)
					}
				},
			)
			HierarchySortMenu(sort) { next ->
				sort = next
				AppSettings.hierarchySort = next.takeUnless { it.isDefault }?.encode()
			}
			PanelExpandCollapseButtons(
				onExpandAll = {
					deformers.forEach { expandedMap[it.id.raw] = true }
					bones.forEach { expandedMap[it.id.raw] = true }
				},
				onCollapseAll = {
					deformers.forEach { expandedMap[it.id.raw] = false }
					bones.forEach { expandedMap[it.id.raw] = false }
				},
			)
		}

		// Tree Body with Container Hit-Testing & Overlay and Draw Order Ruler
		Row(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.tutorialTarget(TutorialTargetId.HIERARCHY_TREE)
				.focusRequester(treeFocusRequester)
				.focusable()
				.onPreviewKeyEvent { event ->
					handleHierarchyTreeKeyEvent(
						event = event,
						state = state,
						viewModel = viewModel,
						model = model,
						flatHierarchy = flatHierarchy,
						displayModel = displayModel,
						deformerById = deformerById,
						drawableIdsByLayer = drawableIdsByLayer,
						modifierOwnership = modifierOwnership,
						expandedMap = expandedMap,
						treeEditable = treeEditable,
						onEnsureRowVisible = ensureRowVisible,
						onRequestDeformerDelete = { pendingDeformerDeleteId = it },
					)
				}
				.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
					runBestEffort("WorkspaceView.requestTreeFocus") { treeFocusRequester.requestFocus() }
				}
				.onGloballyPositioned { treeRowCoords = it },
		) {
			Column(
				modifier = Modifier
					.weight(1f)
					.fillMaxHeight()
					.graphicsLayer(),
			) {
				Row(
					modifier = Modifier
						.weight(1f)
						.fillMaxWidth(),
				) {
					Box(
						modifier = Modifier
							.weight(1f)
							.fillMaxHeight(),
					) {
						HierarchyTreeSkiaViewport(
							displayModel = displayModel,
							flatHierarchy = flatHierarchy,
							model = model,
							state = state,
							viewModel = viewModel,
							expandedMap = expandedMap,
							deformerChildrenMap = deformerChildrenMap,
							deformerById = deformerById,
							drawableById = drawableById,
							deformerNameById = deformerNameById,
							treeDragState = treeDragState,
							relations = relations,
							relationUi = relationUi,
							searchFilter = searchFilter,
							selectedDrawableIds = selectedDrawableIds,
							selectedAncestorDeformerIds = selectedAncestorDeformerIds,
							selectedDescendantLabelByAncestor = selectedDescendantLabelByAncestor,
							scrollController = scrollController,
							treeDrop = treeDrop,
							treeDropZone = treeDropZone,
							showDrawOrderNumbers = showDrawOrderNumbers,
							modifierOwnership = modifierOwnership,
							onRequestOpenDeformPaths = onRequestOpenDeformPaths,
							onRequestCreate = onRequestCreate,
							onPendingClipDrop = { pendingClipDrop = it },
						)

						pendingDeformerDeleteId?.let { defId ->
							val defName = deformerNameById[defId] ?: defId
							HierarchyDeleteModeDialog(
								targetName = defName,
								isPart = false,
								onDismiss = { pendingDeformerDeleteId = null },
								onDeleteShellOnly = {
									pendingDeformerDeleteId = null
									viewModel.deleteDeformers(listOf(defId), deleteSubtree = false)
								},
								onDeleteSubtree = {
									pendingDeformerDeleteId = null
									viewModel.deleteDeformers(listOf(defId), deleteSubtree = true)
								},
							)
						}
						// Prompt menu when dropping a drawable that already has masks onto another drawable
						pendingClipDrop?.let { drop ->
							ClipDropChoiceMenu(
								pending = drop,
								onApply = { replace, invert ->
									pendingClipDrop = null
									viewModel.applyClipMask(drop.targetDrawableIds, drop.maskDrawableId, replace = replace, invert = invert)
								},
								onDismiss = { pendingClipDrop = null },
							)
						}

						HierarchyDragPreviewPopup(
							treeDragState = treeDragState,
							model = model,
							deformers = deformers,
							deformerNameById = deformerNameById,
							relations = relations,
						)
					}

					if (showRelations && relations.hasAnyRelations) {
						HierarchyRelationGutterHost(
							relations = relations,
							drawables = drawables,
							drawableById = drawableById,
							focalDrawableIds = focalDrawableIds,
							gutterRowMidYByDrawableId = gutterRowMidYByDrawableId,
							displayModel = displayModel,
							flatHierarchy = flatHierarchy,
							scrollController = scrollController,
							hoverPreviewHost = hoverPreviewHost,
							editable = treeEditable,
							viewModel = viewModel,
							onRevealDrawable = revealDrawable,
						)
					}
				}

				// Collapsible bottom drawer for standalone Glues & Depth Splits
				if (showRelations) {
					HierarchyExternalRelationsDrawer(
						relations = relations,
						selectedDrawableIds = selectedDrawableIds,
						onSelectDrawables = { viewModel.selectDrawables(it) },
					)
				}
			}

			if (showDrawOrderRuler) {
				HierarchyRulerSplitter(
					treeRowCoords = treeRowCoords,
					onWidthChange = { viewModel.setDrawOrderRulerWidth(it) },
				)

				DrawOrderRuler(
					model = model,
					state = state,
					viewModel = viewModel,
					width = state.drawOrderRulerWidth.dp,
				)
			}
		}
	}
}
