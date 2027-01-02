/** Parameters panel root view managing folders, linked pairs, drag-reordering, column sizing, and random pose. */
package io.github.psd2live.ui.views

import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.ParameterKeyBoundComponent
import io.github.psd2live.ui.ParameterMiddleClickTarget
import io.github.psd2live.ui.componentsForParameters
import io.github.psd2live.ui.resolveParameterMiddleClickTarget
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconLock
import io.github.psd2live.ui.components.IconSelectedOnly
import io.github.psd2live.ui.components.InlineEditorRegions
import io.github.psd2live.ui.components.LocalInlineEditorRegions
import io.github.psd2live.ui.componentsAtParameterKey
import io.github.psd2live.ui.componentsAtParameterKeys
import io.github.psd2live.ui.selectedParameterOwner
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.parameterKeyMarks
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import java.awt.Cursor
import kotlin.math.abs
import kotlinx.coroutines.delay

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ParametersListView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val model = state.previewModel
	val puppet = model?.rig?.puppet
	val allParameters = puppet?.parameters.orEmpty()
	val physicsGroups = remember(
		state.previewModel,
		state.rigEdits,
		state.physicsFrontHair,
		state.physicsBackHair,
		state.physicsEyeJelly,
		state.hairSimulationFront,
		state.hairSimulationBack,
	) { viewModel.physicsGroups(state) }
	val physicsOutputs = remember(physicsGroups) { physicsGroups.flatMapTo(HashSet()) { it.setting.outputParameters } }
	// Physics drives these sliders whenever a preview runs it, whichever canvas has focus.
	val physicsLive = state.previewLive && state.activeWorkspace.pose?.authoringPose != true && state.previewPhysicsActive
	val physicsControlled = remember(physicsLive, physicsGroups, state.lockedParameters) {
		if (physicsLive) physicsGroups.filter { it.active }
			.flatMapTo(HashSet()) { it.setting.outputParameters }
			.minus(state.lockedParameters.map { it.raw }) else emptySet()
	}
	val physicsStatus = remember(physicsOutputs, physicsControlled) { ParameterPhysicsStatus(physicsOutputs, physicsControlled) }
    var creatingParameter by remember { mutableStateOf(false) }
	var creatingUnderGroupId by remember { mutableStateOf<String?>(null) }
    if (creatingParameter && puppet != null) {
        ParameterDefinitionDialog(
			null,
			state,
			viewModel,
			parentGroupId = creatingUnderGroupId,
		) {
			creatingParameter = false
			creatingUnderGroupId = null
		}
    }
	val owner = remember(puppet, state.selectedLayerId, state.selectedDeformerId, model?.rig?.ownLayerIdByDrawableId) {
        puppet?.selectedParameterOwner(state.selectedLayerId, state.selectedDeformerId, model.rig.ownLayerIdByDrawableId.orEmpty())
    }
    val keyMarksByParameter = remember(puppet) { puppet?.parameterKeyMarks().orEmpty() }
    val selectedKeyMarks = remember(puppet, owner) { if (owner == null) emptyMap() else puppet?.parameterKeyMarks(owner).orEmpty() }
    val relatedIds = selectedKeyMarks.keys
    var relatedOnly by remember { mutableStateOf(false) }
    val activeRelatedFilter = relatedOnly && owner != null
	val query = state.parameterSearchQuery.trim().lowercase()
	val latestState = rememberUpdatedState(state)
	val rowState = remember { ParameterRowState(latestState) }
	val windowGpu = rememberWindowGpu()
	val compositedPanel = windowGpu != null && windowGpu.composited.value
	val holePrefix = remember { "params@${parameterHolePanelSeq.incrementAndGet()}" }
	DisposableEffect(viewModel, compositedPanel) {
		if (!compositedPanel) onDispose {}
		else {
			val release = viewModel.registerCompositedParameterPanel()
			onDispose(release)
		}
	}
	val openOverrides = remember { mutableStateMapOf<String, Boolean>() }
	val padHeights = remember { mutableStateMapOf<Pair<ParameterId, ParameterId>, Dp>() }
	val ringModes = remember { mutableStateMapOf<ParameterId, Boolean>() }
	val ringHeights = remember { mutableStateMapOf<ParameterId, Dp>() }
	var renamingGroupId by remember { mutableStateOf<String?>(null) }
	var renameDraft by remember { mutableStateOf("") }
	var renameOriginal by remember { mutableStateOf("") }
	var renameSettled by remember { mutableStateOf(false) }
	var renamingSnapshotId by remember { mutableStateOf<String?>(null) }
	var folderMenuFor by remember { mutableStateOf<String?>(null) }
	var folderMenuOffset by remember { mutableStateOf(Offset.Zero) }
	val focusManager = LocalFocusManager.current
	// The panel itself takes focus back after a menu or dialog it opened from a row: the rows are pointer-driven,
	// so the panel root is the focus target of its own (as the canvas root is for the canvas).
	val panelFocus = remember { FocusRequester() }
	val restorePanelFocus: () -> Unit = remember(panelFocus) { { panelFocus.requestFocus() } }
	val renameEditorRegions = remember { InlineEditorRegions() }
	fun startFolderRename(groupId: String, name: String) {
		renamingGroupId = groupId
		renameDraft = name
		renameOriginal = name
		renameSettled = false
	}
	fun commitFolderRename() {
		if (renameSettled) return
		val id = renamingGroupId ?: return
		renameSettled = true
		val trimmed = renameDraft.trim()
		if (trimmed.isNotEmpty() && trimmed != renameOriginal) {
			viewModel.renameParameterGroup(id, trimmed)
		}
		renamingGroupId = null
	}
	fun cancelFolderRename() {
		if (renameSettled) return
		renameSettled = true
		renamingGroupId = null
	}

	val dragState = remember { ParameterDragState() }
	val dragPreview = rememberGraphicsLayer()
	// Plain HashMap rather than SnapshotStateMap: scrolling updates row Y bounds on every frame, and must never
	// invalidate composition scopes while not dragging.
	val itemBoundsMap = remember { HashMap<String, ParamItemLayout>() }
	val containerCoordinates = remember { LayoutCoordsBox() }
	var keyOwnersHover by remember { mutableStateOf<ParameterKeyOwnersHover?>(null) }
	var keyOwnersPopupHovered by remember { mutableStateOf(false) }
	var shownKeyOwnersHover by remember { mutableStateOf<ParameterKeyOwnersHover?>(null) }
	LaunchedEffect(keyOwnersHover, keyOwnersPopupHovered) {
		if (keyOwnersHover != null) {
			shownKeyOwnersHover = keyOwnersHover
		} else if (!keyOwnersPopupHovered) {
			delay(140)
			if (keyOwnersHover == null && !keyOwnersPopupHovered) {
				shownKeyOwnersHover = null
			}
		}
	}

	val layerIdByDrawableId = model?.rig?.layerIdByDrawableId.orEmpty()
	val drawableIdByLayerId = remember(layerIdByDrawableId) {
		layerIdByDrawableId.entries.associate { (drawableId, layerId) -> layerId to drawableId }
	}
	fun selectBoundComponent(component: ParameterKeyBoundComponent) {
		when (component.kind) {
			"mesh" -> viewModel.selectLayer(layerIdByDrawableId[component.id] ?: component.id)
			"deformer" -> viewModel.selectDeformer(component.id)
			else -> Unit
		}
	}
	fun selectParameterBoundObjects(parameterIds: List<ParameterId>) {
		val currentPuppet = latestState.value.previewModel?.rig?.puppet ?: return
		val bound = currentPuppet.componentsForParameters(parameterIds)
		if (bound.isEmpty()) return
		val cur = latestState.value
		val curLayerIds = cur.selectedLayerIds.ifEmpty { setOfNotNull(cur.selectedLayerId) }
		val curDrawableIds = curLayerIds.mapTo(HashSet()) { layerId -> drawableIdByLayerId[layerId] ?: layerId }
		when (val target = resolveParameterMiddleClickTarget(bound, cur.selectedDeformerId, curDrawableIds)) {
			is ParameterMiddleClickTarget.Deformer -> viewModel.selectDeformer(target.deformerId)
			is ParameterMiddleClickTarget.Drawables -> viewModel.selectDrawables(target.drawableIds)
			null -> Unit
		}
	}
	fun reportKeyHover(
		keyLabel: String,
		components: List<ParameterKeyBoundComponent>,
		trackCoords: LayoutCoordinates?,
		localY: Float,
	) {
		val parent = containerCoordinates.value
		if (trackCoords == null || parent == null || !trackCoords.isAttached || !parent.isAttached) {
			keyOwnersHover = null
			return
		}
		val panelY = parent.localPositionOf(trackCoords, Offset(0f, localY)).y
		keyOwnersHover = ParameterKeyOwnersHover(keyLabel, components, panelY)
	}
	fun clearKeyHover() {
		keyOwnersHover = null
	}

	val rows = remember(puppet, query, openOverrides.toMap(), activeRelatedFilter, relatedIds) {
		if (puppet == null) emptyList() else buildParameterPanelRows(puppet, query, openOverrides, if (activeRelatedFilter) relatedIds else null)
	}
	val listState = rememberLazyListState()
	val listCacheWindow = remember { LazyLayoutCacheWindow(ahead = 320.dp, behind = 240.dp) }

	var nameWidth by remember { mutableStateOf(AppSettings.parameterNameWidth.dp) }
	// The divider sits at one x for every row: deeper rows give their indent back out of the name column.
	val maxDepth = remember(rows) {
		rows.maxOfOrNull {
			when (it) {
				is ParameterPanelRow.Single -> it.depth
				is ParameterPanelRow.Linked -> it.depth
				is ParameterPanelRow.Folder -> 0
			}
		} ?: 0
	}
	val nameWidthRange = (ParamRowNameWidthRange.start + (maxDepth * ParamRowDepthIndent).dp).let { min ->
		min..maxOf(min, ParamRowNameWidthRange.endInclusive)
	}
	val nameColumn = ParameterNameColumn(nameWidth.coerceIn(nameWidthRange.start, nameWidthRange.endInclusive), nameWidthRange.start)
	val density = LocalDensity.current
	// What the column measures in a list this wide, where a narrow panel gives it less than its set width.
	fun shownNameWidth(listWidthPx: Float): Dp = nameColumn.widthIn(with(density) { listWidthPx.toDp() } - ParamListScrollbarWidth)
	fun dividerCenter(listWidthPx: Float): Float =
		with(density) { (ParamRowNameStart + shownNameWidth(listWidthPx) + ParamRowDividerWidth / 2).toPx() }
	val dividerHalfWidth = with(density) { (ParamRowDividerWidth / 2).toPx() }
	var dividerHovered by remember { mutableStateOf(false) }
	var dividerDrag by remember { mutableStateOf<NameDividerDrag?>(null) }
	val nameDividerBatchKey = remember { Any() }
	DisposableEffect(nameDividerBatchKey) {
		onDispose { io.github.psd2live.render.FrameInputBatcher.cancelKey(nameDividerBatchKey) }
	}
	CompositionLocalProvider(
		LocalParameterNameColumn provides nameColumn,
		LocalInlineEditorRegions provides renameEditorRegions,
		LocalParameterPhysicsStatus provides physicsStatus,
		LocalParameterPanelFocus provides restorePanelFocus,
	) {
	Column(
		modifier = Modifier
			.fillMaxSize()
			.focusRequester(panelFocus)
			.focusable()
			.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) {
				if (renamingGroupId != null || renamingSnapshotId != null) renameEditorRegions.pressedInside = false
			}
			.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Final) {
				if ((renamingGroupId != null || renamingSnapshotId != null) && !renameEditorRegions.pressedInside) {
					focusManager.clearFocus(force = true)
				}
			},
	) {
		val editable = puppet != null && state.historySnapshot != null && !state.canvasEditBusy
		// Labels appear in this order as the panel widens, each only once everything before it fits.
		val labels = listOf(tr("parameters.newParameterShort"), tr("parameters.newFolderShort"), tr("parameters.relatedOnly"))
		PanelToolbar(
			labels = labels,
			search = PanelSearch(state.parameterSearchQuery, viewModel::setParameterSearchQuery, tr("parameters.search")),
			secondary = { ParameterSnapshotBar(state, viewModel, renamingSnapshotId) { renamingSnapshotId = it } },
		) { labelsShown ->
			PanelToolButton(
				label = labels[0],
				showLabel = labelsShown > 0,
				onClick = {
					creatingUnderGroupId = null
					creatingParameter = true
				},
				enabled = editable,
				tooltip = tr("parameters.create"),
			) {
				IconAdd(modifier = Modifier.size(10.dp), tint = colors.textPrimary)
			}
			PanelToolButton(
				label = labels[1],
				showLabel = labelsShown > 1,
				onClick = { viewModel.createParameterGroup(tr("parameters.newFolderName")) },
				enabled = puppet != null,
				tooltip = tr("parameters.newFolder"),
			) {
				IconFolder(modifier = Modifier.size(12.dp), tint = colors.textPrimary)
			}
			PanelToolbarSeparator()
			PanelToolButton(
				label = labels[2],
				showLabel = labelsShown > 2,
				onClick = { relatedOnly = !relatedOnly },
				enabled = owner != null,
				active = activeRelatedFilter,
				tooltip = if (owner != null) tr("parameters.relatedOnly") + " · " + tr("parameters.relatedCount", relatedIds.size)
				else tr("parameters.relatedOnly"),
			) {
				IconSelectedOnly(
					tint = when {
						owner == null -> colors.textDisabled
						activeRelatedFilter -> colors.accent
						else -> colors.textMuted
					},
					modifier = Modifier.size(12.dp),
				)
			}
			Spacer(Modifier.weight(1f))
			RandomPoseButtons(state, viewModel, enabled = puppet != null)
			PanelToolbarSeparator()
			PanelExpandCollapseButtons(
				onExpandAll = { for (id in collectParameterGroupIds(puppet)) openOverrides[id] = true },
				onCollapseAll = { for (id in collectParameterGroupIds(puppet)) openOverrides[id] = false },
				enabled = puppet != null,
			)
			if (state.previewLive) {
				PanelIconButton(
					onClick = { viewModel.unlockAllParameters() },
					enabled = state.lockedParameters.isNotEmpty(),
					tooltip = tr("parameters.unlockAll") +
						if (state.lockedParameters.isNotEmpty()) " (${state.lockedParameters.size})" else "",
				) {
					IconLock(locked = false, modifier = Modifier.size(11.dp), tint = colors.textPrimary)
				}
			}
			PanelResetButton(onClick = { viewModel.resetAllParameters() }, enabled = allParameters.isNotEmpty(), tooltip = tr("parameters.resetAll"))
		}

		if (rows.isEmpty()) {
			Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
				Text(
					text = if (allParameters.isEmpty()) tr("parameters.empty") else if (activeRelatedFilter) tr("parameters.noRelated") else tr("parameters.noResults"),
					style = typography.caption.copy(fontSize = 11.sp),
					color = colors.textMuted,
					modifier = Modifier.padding(12.dp),
				)
			}
		} else {
				Box(
					modifier = Modifier
						.fillMaxSize()
						.onGloballyPositioned { containerCoordinates.value = it }
						// The name divider is one column through every row, so the list hovers and drags it
						// as a whole and the highlight runs unbroken across folders and row gaps.
						.onPointerEvent(PointerEventType.Move, pass = PointerEventPass.Initial) { event ->
							val change = event.changes.firstOrNull() ?: return@onPointerEvent
							val drag = dividerDrag
							if (drag != null) {
								val limit = nameColumn.copy(width = nameWidthRange.endInclusive)
									.widthIn(with(density) { size.width.toDp() } - ParamListScrollbarWidth)
								val wanted = drag.shownWidth + with(density) { (change.position.x - drag.x).toDp() }
								// At a narrow panel's limit a wider set width stays, for when the panel widens again.
								val next = if (wanted >= limit) maxOf(limit, drag.setWidth) else maxOf(wanted, nameWidthRange.start)
								io.github.psd2live.render.FrameInputBatcher.setLatest(nameDividerBatchKey) {
									if (nameWidth != next) nameWidth = next
								}
								change.consume()
							} else if (change.pressed || dragState.isPressed) {
								if (dividerHovered) dividerHovered = false
							} else if (abs(change.position.x - dividerCenter(size.width.toFloat())) > dividerHalfWidth) {
								if (dividerHovered) dividerHovered = false
							} else {
								val visibleItems = listState.layoutInfo.visibleItemsInfo
								var rowsBottom = 0f
								for (i in visibleItems.indices) {
									val bottom = (visibleItems[i].offset + visibleItems[i].size).toFloat()
									if (bottom > rowsBottom) rowsBottom = bottom
								}
								val nextHovered = rowsBottom > 0f && change.position.y <= rowsBottom
								if (dividerHovered != nextHovered) dividerHovered = nextHovered
							}
						}
						.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
							val change = event.changes.firstOrNull() ?: return@onPointerEvent
							if (dividerHovered && event.button == PointerButton.Primary) {
								dividerDrag = NameDividerDrag(change.position.x, shownNameWidth(size.width.toFloat()), nameColumn.width)
								change.consume()
							}
						}
						.onPointerEvent(PointerEventType.Release, pass = PointerEventPass.Initial) { event ->
							if (dividerDrag != null) {
								io.github.psd2live.render.FrameInputBatcher.flushKey(nameDividerBatchKey)
								dividerDrag = null
								AppSettings.parameterNameWidth = nameWidth.value
								event.changes.forEach { it.consume() }
							}
						}
						.onPointerEvent(PointerEventType.Exit) {
							if (dividerDrag == null) dividerHovered = false
						}
						.onPointerEvent(PointerEventType.Move) { event ->
							if (!dragState.isPressed) return@onPointerEvent
							val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
							dragState.onMove(pos, itemBoundsMap.values)
						}
						.onPointerEvent(PointerEventType.Release) { event ->
							if (event.button == PointerButton.Primary && dragState.isPressed) {
								dragState.onRelease(viewModel)
							}
						}
						.pointerHoverIcon(
							PointerIcon(
								when {
									dividerHovered || dividerDrag != null -> Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
									dragState.isDragging -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
									else -> Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
								},
							),
							overrideDescendants = dividerHovered || dividerDrag != null,
						),
				) {
				LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(end = ParamListScrollbarWidth), cacheWindow = listCacheWindow) {
					items(
						items = rows,
						key = { row -> rowKey(row) },
						contentType = { row ->
							when (row) {
								is ParameterPanelRow.Folder -> "folder"
								is ParameterPanelRow.Single -> "single"
								is ParameterPanelRow.Linked -> "linked"
							}
						},
					) { row ->
						val key = rowKey(row)
						val layout = remember(row) { rowToLayout(row) }
						val folderTint = when (row) {
							is ParameterPanelRow.Single -> row.folderLabelColor.displayArgb()
							is ParameterPanelRow.Linked -> row.folderLabelColor.displayArgb()
							is ParameterPanelRow.Folder -> null
						}?.let { Color(it).copy(alpha = 0.10f) }
						val panelBgArgb = colors.panelBackground.toSkiaArgb()
						val folderBgArgb = folderTint?.let { compositeOverArgb(it.toSkiaArgb(), panelBgArgb) } ?: panelBgArgb
						val holeEnabled = compositedPanel && !dragState.isDragging


						Column(
								modifier = Modifier
									.fillMaxWidth()
                                    .background(folderTint ?: Color.Transparent)
									.parameterDragRow(layout, dragState, itemBoundsMap.values, dragPreview)

									.onGloballyPositioned { coords ->
										val parent = containerCoordinates.value
										if (parent != null && parent.isAttached && coords.isAttached) {
											val topLeft = parent.localPositionOf(coords, Offset.Zero)
											val top = topLeft.y
											val bottom = top + coords.size.height
											val prev = itemBoundsMap[key]
											if (prev == null ||
												abs(prev.top - top) > 0.05f ||
												abs(prev.bottom - bottom) > 0.05f ||
												prev.name != layout.name ||
												prev.parentGroupId != layout.parentGroupId ||
												prev.descendantGroupIds != layout.descendantGroupIds
											) {
												itemBoundsMap[key] = layout.copy(top = top, bottom = bottom)
											}
										}
									},
							) {
							Box(Modifier.fillMaxWidth()) {
								DisposableEffect(key) {
									onDispose { itemBoundsMap.remove(key) }
								}
								fun startRowDrag(localPos: Offset, rowCoords: LayoutCoordinates) {
									val parent = containerCoordinates.value
									if (parent != null && rowCoords.isAttached && parent.isAttached) {
										val containerPos = parent.localPositionOf(rowCoords, localPos)
										val topLeft = parent.localPositionOf(rowCoords, Offset.Zero)
										dragState.onPress(
											layout.copy(
												top = topLeft.y,
												bottom = topLeft.y + rowCoords.size.height,
											),
											containerPos,
										)
									}
								}
								when (row) {
									is ParameterPanelRow.Folder -> {
										ParameterFolderRow(
											row = row,
											renaming = renamingGroupId == row.group.id.raw,
											renameDraft = renameDraft,
											onRenameDraft = { renameDraft = it },
											onStartRename = {
												startFolderRename(row.group.id.raw, row.group.name)
											},
											onCommitRename = { commitFolderRename() },
											onCancelRename = { cancelFolderRename() },
											onToggle = {
												if (dragState.suppressClick) {
													dragState.suppressClick = false
													return@ParameterFolderRow
												}
												openOverrides[row.group.id.raw] = !row.open
											},
											onDelete = { viewModel.deleteParameterGroup(row.group.id.raw) },
											onNewChildParameter = {
												openOverrides[row.group.id.raw] = true
												creatingUnderGroupId = row.group.id.raw
												creatingParameter = true
											},
											onNewChildFolder = {
												viewModel.createParameterGroup(tr("parameters.newFolderName"), row.group.id.raw)
											},
											onLabelColor = { color ->
												viewModel.setParameterGroupLabelColor(row.group.id.raw, color)
											},
											canCreateParameter = state.historySnapshot != null && !state.canvasEditBusy,
											menuOpen = folderMenuFor == row.group.id.raw,
											menuOffset = folderMenuOffset,
											onMenuOpenChange = { open, offset ->
												folderMenuFor = if (open) row.group.id.raw else null
												if (offset != null) folderMenuOffset = offset
											},
											onDragPress = ::startRowDrag,
										)
									}
									is ParameterPanelRow.Single -> {
										val isRing = row.parameter.repeat &&
											(ringModes[row.parameter.id] ?: AppSettings.parameterRingMode(row.parameter.id.raw))
										val ringHeight = ringHeights[row.parameter.id]
											?: AppSettings.parameterRingHeight(row.parameter.id.raw).dp
										ParameterRowItem(
											param = row.parameter,
											depth = row.depth,
											rowState = rowState,
											viewModel = viewModel,
											keyMarks = keyMarksByParameter[row.parameter.id],
                                            related = row.parameter.id in relatedIds,
                                            selectedKeys = selectedKeyMarks[row.parameter.id]?.allKeys.orEmpty(),
											nextSiblingParam = row.nextSiblingParam,
											ringMode = isRing,
											ringHeight = ringHeight,
											onToggleRingMode = {
												val next = !isRing
												ringModes[row.parameter.id] = next
												AppSettings.setParameterRingMode(row.parameter.id.raw, next)
											},
											onRingHeightChange = {
												ringHeights[row.parameter.id] = it
											},
											onRingHeightChangeFinished = {
												AppSettings.setParameterRingHeight(row.parameter.id.raw, it.value)
											},
											onLinkWith = { targetParamId ->
												viewModel.setParameterLink(row.parameter.id.raw, targetParamId, true)
											},
											onSelectBoundObjects = {
												selectParameterBoundObjects(listOf(row.parameter.id))
											},
											onKeyHover = { key, trackCoords, localY ->
												if (key == null || puppet == null) {
													clearKeyHover()
												} else {
													reportKeyHover(
														keyLabel = "${row.parameter.name} = ${formatAxisValue(key)}",
														components = puppet.componentsAtParameterKey(row.parameter.id, key),
														trackCoords = trackCoords,
														localY = localY,
													)
												}
											},
											onDragPress = ::startRowDrag,
											holeGpu = windowGpu,
											holePrefix = holePrefix,
											holeEnabled = holeEnabled,
											rowParentBgArgb = folderBgArgb,
											isResizing = dividerDrag != null,
										)
									}
									is ParameterPanelRow.Linked -> {
										LinkedParameterPad(
											horizontal = row.horizontal,
											vertical = row.vertical,
											padHeight = padHeights[row.horizontal.id to row.vertical.id]
												?: AppSettings.parameterPadHeight(row.horizontal.id.raw, row.vertical.id.raw).dp,
											onPadHeightChange = {
												padHeights[row.horizontal.id to row.vertical.id] = it
											},
											onPadHeightChangeFinished = {
												AppSettings.setParameterPadHeight(row.horizontal.id.raw, row.vertical.id.raw, it.value)
											},
											depth = row.depth,
											rowState = rowState,
											viewModel = viewModel,
											horizontalKeys = keyMarksByParameter[row.horizontal.id],
                                            highlightedX = selectedKeyMarks[row.horizontal.id]?.allKeys.orEmpty(),
                                            highlightedY = selectedKeyMarks[row.vertical.id]?.allKeys.orEmpty(),
                                            relatedIds = relatedIds,
											verticalKeys = keyMarksByParameter[row.vertical.id],
											onUnlink = {
												viewModel.setParameterLink(row.horizontal.id.raw, row.vertical.id.raw, false)
											},
											onSelectBoundObjects = { ids ->
												selectParameterBoundObjects(ids)
											},
											onKeyHover = { xKey, yKey, trackCoords, localY ->
												if (xKey == null || yKey == null || puppet == null) {
													clearKeyHover()
												} else {
													reportKeyHover(
														keyLabel = "${row.horizontal.name}=${formatAxisValue(xKey)} · ${row.vertical.name}=${formatAxisValue(yKey)}",
														components = puppet.componentsAtParameterKeys(
															listOf(row.horizontal.id to xKey, row.vertical.id to yKey),
														),
														trackCoords = trackCoords,
														localY = localY,
													)
												}
											},
											onDragPress = ::startRowDrag,
											holeGpu = windowGpu,
											holePrefix = holePrefix,
											holeEnabled = holeEnabled,
											rowParentBgArgb = folderBgArgb,
											isResizing = dividerDrag != null,
										)
									}
								}
							}
							Divider(color = colors.divider.copy(alpha = 0.4f), thickness = 0.5.dp)
						}
					}
				}

				// A faint line at rest shows the name column can be dragged wider; the accent while hovered or dragged.
				// Read `listState.layoutInfo` strictly inside DrawScope so scrolling updates the divider span at draw time
				// with zero recompositions.
				if (!dragState.isDragging) {
					val active = dividerHovered || dividerDrag != null
					val lineColor = if (active) colors.accent else colors.divider.copy(alpha = 0.6f)
					Canvas(Modifier.fillMaxSize()) {
						val visibleItems = listState.layoutInfo.visibleItemsInfo
						if (visibleItems.isEmpty()) return@Canvas
						var minTop = Float.POSITIVE_INFINITY
						var maxBottom = 0f
						for (i in visibleItems.indices) {
							val item = visibleItems[i]
							val top = item.offset.toFloat()
							val bottom = (item.offset + item.size).toFloat()
							if (top < minTop) minTop = top
							if (bottom > maxBottom) maxBottom = bottom
						}
						val rowsTop = minTop.coerceAtLeast(0f)
						val rowsBottom = maxBottom.coerceAtMost(size.height)
						if (rowsBottom > rowsTop) {
							val x = dividerCenter(size.width)
							drawLine(
								lineColor,
								Offset(x, rowsTop),
								Offset(x, rowsBottom),
								strokeWidth = (if (active) 1.5.dp else 1.dp).toPx(),
							)
						}
					}
				}

				VerticalScrollbar(
					adapter = rememberScrollbarAdapter(listState),
					modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(ParamListScrollbarWidth),
				)

				ParameterDragPreview(dragState, dragPreview)

				val hover = shownKeyOwnersHover
				if (hover != null) {
					ParameterKeyOwnersFloat(
						model = state.previewModel,
						hover = hover,
						selectedOwner = owner,
						onHoverChange = { keyOwnersPopupHovered = it },
						onSelect = { component ->
							selectBoundComponent(component)
							clearKeyHover()
							keyOwnersPopupHovered = false
							shownKeyOwnersHover = null
						},
					)
				}

				}
		}
	}
	}
}

/**
 * The random pose: a press sets the unlocked parameters to random values to look for the combinations that break;
 * the menu beside it picks which parameters move and how far, and puts back the pose the first one replaced.
 */
@Composable
internal fun RandomPoseButtons(state: PSD2LiveState, viewModel: PSD2LiveViewModel, enabled: Boolean) {
	val colors = LocalToolColors.current
	val canvasId = (viewModel.aidCanvas(state) ?: state.activeCanvas).id
	val keyLabel = state.keymap::labelFor
	var menu by remember { mutableStateOf(false) }
	val apply = { viewModel.applyRandomPose(canvasId) }
	val restore = viewModel.randomPose.restore?.takeIf { viewModel.randomPoseRestorable(it, state) }?.let { { viewModel.restoreRandomPose() } }
	PanelIconButton(onClick = apply, enabled = enabled,
		tooltip = tr("canvas.aids.random.apply") + (keyLabel(ShortcutAction.RANDOM_POSE)?.let { " ($it)" } ?: "")) {
		IconRandomPose(colors.textPrimary)
	}
	Box {
		PanelIconButton(onClick = { menu = !menu }, enabled = enabled, tooltip = tr("canvas.aids.random.settings")) {
			IconChevron(expanded = true, modifier = Modifier.size(10.dp))
		}
		FloatingMenu(expanded = menu, onDismiss = { menu = false }, width = 260.dp, alignment = Alignment.TopEnd) {
			RandomPoseMenuContent(viewModel.randomPose, viewModel.canvasEditorFor(canvasId).deformationParameterIds().size,
				apply, restore, keyLabel)
		}
	}
}
