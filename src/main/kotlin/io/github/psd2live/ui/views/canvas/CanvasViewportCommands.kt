/** Shortcut command dispatch and pie menu slice builders for edit and preview canvas viewports. */
package io.github.psd2live.ui.views
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import io.github.psd2live.ui.components.CanvasPieMenuKind
import io.github.psd2live.ui.components.PieMenuController
import io.github.psd2live.ui.components.PieMenuSlice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.*
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.commitSplitSession
import io.github.psd2live.ui.PaintShape
import io.github.psd2live.ui.SelectionStyle
import androidx.compose.ui.input.key.key
import kotlin.math.roundToInt
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.tooloptions.OptionRole
import io.github.psd2live.ui.tooloptions.pickVariant
import io.github.psd2live.ui.tooloptions.stepOption
import io.github.psd2live.ui.state.CanvasFocusMode
import io.github.psd2live.ui.state.TabViewOptions
/** How long a paused preview keeps rendering after a pointer change, so the eased follow settles. */

internal val ANGLED_BRUSH_TOOLS = setOf(CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE, CanvasTool.WEIGHT_PAINT)

/** Switches the canvas into [EditHierarchyMode.PAINT] when a paint tool shortcut fires outside paint mode. */
internal fun ensurePaintMode(editor: CanvasEditor) {
	if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
}

internal val DIRECT_TOOL_SHORTCUTS: Map<ShortcutAction, CanvasTool> = mapOf(
	ShortcutAction.TOOL_SELECT to CanvasTool.SELECT,
	ShortcutAction.TOOL_LASSO_SELECT to CanvasTool.LASSO_SELECT,
	ShortcutAction.TOOL_BRUSH_SELECT to CanvasTool.BRUSH_SELECT,
	ShortcutAction.TOOL_BRUSH to CanvasTool.BRUSH,
	ShortcutAction.TOOL_SMOOTH to CanvasTool.SMOOTH,
	ShortcutAction.TOOL_INFLATE to CanvasTool.INFLATE,
	ShortcutAction.TOOL_SKELETON_POSE to CanvasTool.SKELETON_POSE,
	ShortcutAction.TOOL_SKELETON_EDIT to CanvasTool.SKELETON_EDIT,
	ShortcutAction.TOOL_CREATE_WARP to CanvasTool.CREATE_WARP,
	ShortcutAction.TOOL_CREATE_ROTATION to CanvasTool.CREATE_ROTATION,
	ShortcutAction.TOOL_CREATE_DEFORM_PATH to CanvasTool.CREATE_DEFORM_PATH,
	ShortcutAction.TOOL_GLUE to CanvasTool.GLUE,
	ShortcutAction.TOOL_SUBDIVIDE to CanvasTool.SUBDIVIDE,
	ShortcutAction.TOOL_KNIFE to CanvasTool.MESH_KNIFE,
	ShortcutAction.TOOL_MESH_POINT to CanvasTool.MESH_POINT,
	ShortcutAction.TOOL_MESH_DELETE to CanvasTool.MESH_DELETE,
	ShortcutAction.TOOL_ARTMESH_SPLIT to CanvasTool.ARTMESH_SPLIT,
	ShortcutAction.TOOL_WEIGHT_PAINT to CanvasTool.WEIGHT_PAINT,
	ShortcutAction.TOOL_WEIGHT_GRADIENT to CanvasTool.WEIGHT_GRADIENT,
	ShortcutAction.TOOL_SIM_OBSTACLE to CanvasTool.SIM_OBSTACLE,
	ShortcutAction.TOOL_SIM_COLLISION_PAINT to CanvasTool.SIM_COLLISION_PAINT,
	ShortcutAction.TOOL_SIM_TEXTURE_DIRECTION to CanvasTool.SIM_TEXTURE_DIRECTION,
	ShortcutAction.TOOL_INTERIOR to CanvasTool.INTERIOR,
	ShortcutAction.TOOL_FEATURE to CanvasTool.FEATURE,
)

internal val PAINT_TOOL_SHORTCUTS: Map<ShortcutAction, CanvasTool> = mapOf(
	ShortcutAction.TOOL_PAINT_BRUSH to CanvasTool.PAINT_BRUSH,
	ShortcutAction.TOOL_PAINT_PENCIL to CanvasTool.PAINT_PENCIL,
	ShortcutAction.TOOL_PAINT_ERASER to CanvasTool.PAINT_ERASER,
	ShortcutAction.TOOL_PAINT_BUCKET to CanvasTool.PAINT_BUCKET,
	ShortcutAction.TOOL_PAINT_EYEDROPPER to CanvasTool.PAINT_EYEDROPPER,
)

internal fun runCanvasViewportCommand(
    action: ShortcutAction,
    shift: Boolean,
    wheel: Boolean,
    mode: CanvasMode,
    canvasId: String,
    previewModel: RigPreviewModel?,
    canvasState: PSD2LiveState,
    viewOptions: TabViewOptions,
    viewModel: PSD2LiveViewModel,
    editor: CanvasEditor,
    interactiveActive: Boolean,
    pieMenuController: PieMenuController,
    showContextMenu: Boolean,
    setShowContextMenu: (Boolean) -> Unit,
    clearPieTriggerKey: () -> Unit,
    referenceInteraction: ReferenceCanvasInteraction,
    selectedReference: () -> io.github.psd2live.document.scene.SceneReferenceNode?,
    frameSelection: () -> Unit,
    resetCamera: () -> Unit,
    notePendingCamera: () -> Unit,
    persistCamera: () -> Unit,
): Boolean {
	if (action == ShortcutAction.QUICK_PREVIEW) {
		if (previewModel != null && !canvasState.workspaceEditBusy) {
			notePendingCamera()
			persistCamera()
			editor.toggleQuickPreview()
		}
		return true
	}
	// Camera commands sit outside the mode and busy gates, as they always have: a
	// long commit must not take the view controls away.
	when (action) {
		ShortcutAction.FRAME_VIEW -> {
			if (mode == CanvasMode.EDIT) frameSelection() else resetCamera()
			return true
		}
		ShortcutAction.RESET_CAMERA -> {
			resetCamera()
			return true
		}
		else -> Unit
	}
	// The canvas aids are view options and a pose: like the camera, a running commit does not hold them up.
	when (action) {
		ShortcutAction.TOGGLE_GRID, ShortcutAction.TOGGLE_GUIDES, ShortcutAction.LOCK_GUIDES,
		ShortcutAction.TOGGLE_SNAP, ShortcutAction.TOGGLE_ONION_SKIN -> {
			if (mode != CanvasMode.EDIT || previewModel == null) return false
			val a = viewOptions.aids
			val next = when (action) {
				ShortcutAction.TOGGLE_GRID -> a.copy(showGrid = !a.showGrid)
				ShortcutAction.TOGGLE_GUIDES -> a.copy(showGuides = !a.showGuides)
				ShortcutAction.LOCK_GUIDES -> a.copy(guidesLocked = !a.guidesLocked)
				ShortcutAction.TOGGLE_SNAP -> a.copy(snap = !a.snap)
				else -> a.copy(onionSkin = !a.onionSkin)
			}
			viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(aids = next), mode)
			return true
		}
		ShortcutAction.FOCUS_MODE_CYCLE -> {
			if (mode != CanvasMode.EDIT || previewModel == null) return false
			viewModel.setCanvasViewOptions(canvasId, viewOptions.cycleFocusMode(), mode)
			return true
		}
		ShortcutAction.RANDOM_POSE -> {
			if (previewModel == null) return false
			viewModel.applyRandomPose(canvasId)
			return true
		}
		ShortcutAction.RESTORE_RANDOM_POSE -> {
			viewModel.restoreRandomPose()
			return true
		}
		else -> Unit
	}
	if (action == ShortcutAction.TOGGLE_OBJECT_MODE) {
		if (previewModel == null) return false
		if (!editor.busy && !canvasState.workspaceEditBusy) {
			editor.toggleFocusLevel()
		}
		return true
	}
	CanvasModeChoice.entries.firstOrNull { it.shortcut == action }?.let { choice ->
		if (previewModel == null) return false
		if (!editor.busy && !canvasState.workspaceEditBusy) editor.chooseCanvasMode(choice)
		return true
	}
	if (mode != CanvasMode.EDIT || previewModel == null) return false
	// Consumes rather than falls through while a commit is running.
	if (editor.busy || canvasState.workspaceEditBusy) return true
	DIRECT_TOOL_SHORTCUTS[action]?.let { targetTool ->
		editor.activateTool(targetTool)
		return true
	}
	PAINT_TOOL_SHORTCUTS[action]?.let { paintTool ->
		ensurePaintMode(editor)
		editor.activateTool(paintTool)
		return true
	}
	return when (action) {
		ShortcutAction.SELECT_ALL -> { editor.selectAll(); true }
		ShortcutAction.INVERT_SELECTION -> { editor.selectAll(true); true }
		// Transform is merged into the unified Arrow (SELECT) tool in Rig/Mesh modes; Paint keeps PAINT_TRANSFORM.
		ShortcutAction.TOOL_TRANSFORM -> {
			editor.activateTool(if (editor.hierarchyMode == EditHierarchyMode.PAINT) CanvasTool.PAINT_TRANSFORM else CanvasTool.SELECT); true
		}
		ShortcutAction.MESH_RECONNECT -> {
			if (editor.hierarchyMode == EditHierarchyMode.EDIT && editor.editable) {
				editor.reconnectMesh()
				true
			} else false
		}
		ShortcutAction.SELECTION_STYLE_BOX -> { editor.selectionStyle = SelectionStyle.BOX; true }
		ShortcutAction.SELECTION_STYLE_LASSO -> { editor.selectionStyle = SelectionStyle.LASSO; true }
		ShortcutAction.SELECT_LINKED -> { editor.selectLinked(); true }
		ShortcutAction.MIRROR_KEYFORM -> editor.editable && editor.keyformMirrorPlan(CanvasEditor.KeyformMirrorAction.TO_OPPOSITE_KEY) != null &&
			true.also { editor.mirrorKeyform(CanvasEditor.KeyformMirrorAction.TO_OPPOSITE_KEY) }
		ShortcutAction.SOFT_SELECTION_TOGGLE -> (editor.hierarchyMode == EditHierarchyMode.DEFORM) && true.also { editor.softSelection = !editor.softSelection }
		ShortcutAction.TEMPORARY_DEFORM -> when {
			!editor.showTransformControls && editor.canBeginTemporaryWarp() -> {
				editor.showTransformControls = true
				true
			}
			editor.canBeginTemporaryWarp() -> {
				editor.changeTransformCageDivisions(if (editor.transformCageDivisions == 1) 2 else 1)
				true
			}
			else -> false
		}
		ShortcutAction.KEYFORM_COPY -> editor.canCopyKeyform() && true.also { editor.copyKeyform() }
		ShortcutAction.KEYFORM_PASTE -> editor.keyformToolCommands(CanvasEditor.KeyformToolAction.PASTE).isNotEmpty() &&
			true.also { editor.runKeyformTool(CanvasEditor.KeyformToolAction.PASTE) }
		ShortcutAction.KEYFORM_RESET -> editor.keyformToolCommands(CanvasEditor.KeyformToolAction.RESET_DEFAULT).isNotEmpty() &&
			true.also { editor.runKeyformTool(CanvasEditor.KeyformToolAction.RESET_DEFAULT) }
		// The first axis the key sits between keys of; the menu lists each.
		ShortcutAction.KEYFORM_INTERPOLATE -> editor.keyformInterpolationAxes().firstOrNull()?.let { parameter ->
			editor.runKeyformTool(CanvasEditor.KeyformToolAction.INTERPOLATE, parameter); true } ?: false
		ShortcutAction.LAYER_TO_FRONT -> viewModel.reorderSelectedLayers("front")
		ShortcutAction.LAYER_FORWARD -> viewModel.reorderSelectedLayers("forward")
		ShortcutAction.LAYER_BACKWARD -> viewModel.reorderSelectedLayers("backward")
		ShortcutAction.LAYER_TO_BACK -> viewModel.reorderSelectedLayers("back")
		ShortcutAction.LAYER_TOGGLE_REFERENCE -> viewModel.toggleSelectedLayersReference()
		ShortcutAction.REFERENCE_TOGGLE_SHOWN -> { viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showReference = !viewOptions.showReference), mode); true }
		ShortcutAction.PICK_OPTION_1, ShortcutAction.PICK_OPTION_2, ShortcutAction.PICK_OPTION_3,
		ShortcutAction.PICK_OPTION_4, ShortcutAction.PICK_OPTION_5 -> editor.pickVariant(action.pickIndex!!)
		ShortcutAction.CANCEL -> {
			if (pieMenuController.active != null) {
				pieMenuController.dismiss()
				clearPieTriggerKey()
				true
			} else if (showContextMenu) {
				setShowContextMenu(false)
				true
			} else if (referenceInteraction.active) {
				referenceInteraction.cancel()
				true
			} else if (selectedReference() != null) {
				viewModel.selectReference(null, canvasId, canvasState.activeWorkspace.id)
				true
			} else {
				editor.handleEscape()
				true
			}
		}
		ShortcutAction.FINISH_PATH -> {
			when {
				editor.hasActiveInflatePin -> { editor.confirmInflatePin(); true }
				viewModel.swingSession != null -> { viewModel.commitSwing(); true }
				editor.hierarchyMode == EditHierarchyMode.PAINT && editor.paintTransform != null -> { editor.applyPaintTransform(); true }
				editor.hierarchyMode == EditHierarchyMode.PAINT && editor.paintSelectDraft.isNotEmpty() -> editor.finishPaintPolygon()
				editor.tool == CanvasTool.ARTMESH_SPLIT && editor.splitSession != null -> {
					val s = editor.splitSession!!
					if (s.drawingCurve) s.finishCurrentCurve()
					else if (s.regions.size >= 2) editor.commitSplitSession()
					true
				}
				editor.knifing -> { editor.finishKnife(); true }
				editor.tool == CanvasTool.INTERIOR -> editor.interiorTool.finish()
				editor.placement != null && editor.placement?.kind != CreatePlacementKind.PATH -> {
					editor.confirmPlacement(); true
				}
				editor.tool == CanvasTool.CREATE_DEFORM_PATH || editor.drawingPath ||
					editor.placement?.kind == CreatePlacementKind.PATH -> {
					editor.finishPath(); true
				}
				editor.placement != null -> { editor.confirmPlacement(); true }
				editor.tool == CanvasTool.GLUE -> { editor.applyGlue(); true }
				else -> false
			}
		}
		// Rig mode copies, cuts and pastes objects; the other modes leave the chords to what they hold.
		ShortcutAction.COPY -> editor.isRigMode && viewModel.copyObjects()
		ShortcutAction.CUT -> editor.isRigMode && editor.editable && viewModel.cutObjects()
		ShortcutAction.PASTE -> editor.isRigMode && editor.editable && viewModel.pasteObjects()
		ShortcutAction.DELETE_SELECTION -> {
			if (selectedReference() != null) { referenceInteraction.cancel(); viewModel.removeReference(requireNotNull(selectedReference()).id); true }
			else if (editor.tool == CanvasTool.ARTMESH_SPLIT && editor.splitSession != null) { editor.splitSession?.deleteSelectedCurve(); true }
			else if (editor.knifing || editor.drawingPath) { editor.undoDraftPoint(); true }
			else if (editor.tool == CanvasTool.INTERIOR) { editor.interiorTool.deleteSelection(); true }
			else if (editor.tool == CanvasTool.SIM_OBSTACLE) { editor.simObstacleTool.deleteSelection(); true }
			else if (editor.tool == CanvasTool.CREATE_DEFORM_PATH || editor.activePath != null) { editor.deletePathPoint(); true }
			else if (editor.hierarchyMode == EditHierarchyMode.EDIT) { editor.deleteMeshSelection(); true }
			else if (editor.hierarchyMode == EditHierarchyMode.PAINT) { editor.deleteInPaint(); true }
			else if (editor.isRigMode && editor.editable) { viewModel.deleteSelectedObjects() }
			else false
		}
		// The shape chords pick a shape, and with it the shape tool: the three are one tool
		// with three faces, so a chord is enough to start drawing with the face it names.
		ShortcutAction.TOOL_PAINT_LINE -> { ensurePaintMode(editor); editor.selectPaintShape(PaintShape.LINE); true }
		ShortcutAction.TOOL_PAINT_RECT -> { ensurePaintMode(editor); editor.selectPaintShape(PaintShape.RECTANGLE); true }
		ShortcutAction.TOOL_PAINT_ELLIPSE -> { ensurePaintMode(editor); editor.selectPaintShape(PaintShape.ELLIPSE); true }
		ShortcutAction.TOOL_PAINT_SELECT, ShortcutAction.TOOL_PAINT_GRADIENT, ShortcutAction.TOOL_PAINT_BLUR,
		ShortcutAction.TOOL_PAINT_TRANSFORM -> { ensurePaintMode(editor); editor.paintShortcut(action) }
		ShortcutAction.PAINT_DESELECT, ShortcutAction.PAINT_FILL_SELECTION, ShortcutAction.PAINT_RESET_COLORS,
		ShortcutAction.PAINT_LOCK_ALPHA -> editor.hierarchyMode == EditHierarchyMode.PAINT && editor.paintShortcut(action)
		ShortcutAction.PAINT_SHAPE_CYCLE -> { ensurePaintMode(editor); editor.cyclePaintShape(); true }
		// The brush keys drive whichever brush is in hand - the deform, weight or skeleton weight brush, the paint
		// tip, the shape's line, or Preview Interactive's grab brush - through one unified standard.
		ShortcutAction.BRUSH_RADIUS_DOWN -> if (interactiveActive) {
			val cur = viewModel.previewInteractiveGrabRadius
			val next = if (cur <= 12f) 0f else (cur / 1.2f).roundToInt().toFloat().coerceAtLeast(0f)
			viewModel.previewInteractiveGrabRadius = if (next < 8f) 0f else next
			true
		} else editor.stepOption(OptionRole.SIZE, up = false)
		ShortcutAction.BRUSH_RADIUS_UP -> if (interactiveActive) {
			val cur = viewModel.previewInteractiveGrabRadius
			val next = if (cur <= 1f) 16f else (cur * 1.2f).roundToInt().toFloat().coerceAtMost(240f)
			viewModel.previewInteractiveGrabRadius = next
			true
		} else editor.stepOption(OptionRole.SIZE, up = true)
		ShortcutAction.BRUSH_HARDNESS_DOWN -> editor.stepOption(OptionRole.HARDNESS, up = false)
		ShortcutAction.BRUSH_HARDNESS_UP -> editor.stepOption(OptionRole.HARDNESS, up = true)
		ShortcutAction.PAINT_OPACITY_DOWN -> editor.stepOption(OptionRole.OPACITY, up = false)
		ShortcutAction.PAINT_OPACITY_UP -> editor.stepOption(OptionRole.OPACITY, up = true)
		// A wheel notch only turns a deform brush's tip; with any other tool the wheel keeps zooming.
		ShortcutAction.BRUSH_ROTATE_LEFT -> if (wheel && editor.tool !in ANGLED_BRUSH_TOOLS) false else {
			val step = if (shift) 45f else 15f
			editor.brushAngle = (editor.brushAngle - step).mod(360f)
			true
		}
		ShortcutAction.BRUSH_ROTATE_RIGHT -> if (wheel && editor.tool !in ANGLED_BRUSH_TOOLS) false else {
			val step = if (shift) 45f else 15f
			editor.brushAngle = (editor.brushAngle + step).mod(360f)
			true
		}
		ShortcutAction.BRUSH_SHAPE_CYCLE -> {
			editor.cycleBrushShape()
			true
		}
		ShortcutAction.AXIS_CONSTRAIN_X -> {
			// Painting has no axis to constrain, so in paint mode X is what it is in every
			// paint program: the foreground and background colours change places.
			if (editor.hierarchyMode == EditHierarchyMode.PAINT) {
				editor.swapPaintColors(); true
			} else {
				editor.axis = if (editor.axis == "x") null else "x"; true
			}
		}
		ShortcutAction.AXIS_CONSTRAIN_Y -> { editor.axis = if (editor.axis == "y") null else "y"; true }
		else -> false
	}
}

internal fun pieSlicesForCanvas(
    kind: CanvasPieMenuKind,
    mode: CanvasMode,
    canvasId: String,
    inEditMode: Boolean,
    showMesh: Boolean,
    viewOptions: TabViewOptions,
    viewModel: PSD2LiveViewModel,
    editor: CanvasEditor,
    resetCamera: () -> Unit,
): List<PieMenuSlice> = when (kind) {
	CanvasPieMenuKind.MODE_FOCUS -> {
		val canElementFocus = editor.inElementFocus || editor.target()?.kind in setOf("mesh", "warp")
		listOf(
			PieMenuSlice(
				id = "mode.deform",
				label = tr("pie.mode.deform"),
				active = editor.inObjectFocus,
				onSelect = {
					if (!editor.isRigMode) editor.setHierarchyMode(EditHierarchyMode.DEFORM)
					editor.exitElementFocus()
				},
			),
			PieMenuSlice(
				id = "mode.elementFocus",
				label = tr("pie.mode.elementFocus"),
				active = editor.inElementFocus,
				enabled = canElementFocus,
				onSelect = {
					if (!editor.isRigMode) editor.setHierarchyMode(EditHierarchyMode.DEFORM)
					editor.enterElementFocus()
				},
			),
			PieMenuSlice(
				id = "mode.mesh",
				label = tr("pie.mode.mesh"),
				active = editor.hierarchyMode == EditHierarchyMode.EDIT,
				onSelect = { editor.setHierarchyMode(EditHierarchyMode.EDIT) },
			),
			PieMenuSlice(
				id = "mode.simulate",
				label = tr("pie.mode.simulate"),
				active = editor.hierarchyMode == EditHierarchyMode.SIMULATE,
				onSelect = { editor.setHierarchyMode(EditHierarchyMode.SIMULATE) },
			),
			PieMenuSlice(
				id = "mode.skeleton",
				label = tr("pie.mode.skeleton"),
				active = editor.hierarchyMode == EditHierarchyMode.SKELETON,
				onSelect = { editor.setHierarchyMode(EditHierarchyMode.SKELETON) },
			),
			PieMenuSlice(
				id = "mode.paint",
				label = tr("pie.mode.paint"),
				active = editor.hierarchyMode == EditHierarchyMode.PAINT,
				onSelect = { editor.setHierarchyMode(EditHierarchyMode.PAINT) },
			),
		)
	}
	CanvasPieMenuKind.VIEW_OVERLAY -> {
		val deformersOn = viewOptions.showWarp || viewOptions.showRotation
		listOf(
			PieMenuSlice(
				id = "view.mesh",
				label = tr("pie.view.mesh"),
				active = showMesh,
				onSelect = {
					val updated = if (mode == CanvasMode.EDIT) {
						viewOptions.withShowMeshForMode(inEditMode, !showMesh)
					} else {
						viewOptions.copy(showMesh = !viewOptions.showMesh)
					}
					viewModel.setCanvasViewOptions(canvasId, updated, mode)
				},
			),
			PieMenuSlice(
				id = "view.deformers",
				label = tr("pie.view.deformers"),
				active = deformersOn,
				onSelect = {
					val next = !deformersOn
					viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showWarp = next, showRotation = next), mode)
				},
			),
			PieMenuSlice(
				id = "view.skeleton",
				label = tr("pie.view.skeleton"),
				active = viewOptions.showSkeleton,
				onSelect = { viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showSkeleton = !viewOptions.showSkeleton), mode) },
			),
			PieMenuSlice(
				id = "view.reference",
				label = tr("pie.view.reference"),
				active = viewOptions.showReference,
				onSelect = { viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showReference = !viewOptions.showReference), mode) },
			),
			PieMenuSlice(
				id = "view.focus",
				label = tr("pie.view.focus"),
				active = viewOptions.effectiveFocusMode != CanvasFocusMode.NORMAL,
				onSelect = { viewModel.setCanvasViewOptions(canvasId, viewOptions.cycleFocusMode(), mode) },
			),
			PieMenuSlice(
				id = "view.resetView",
				label = tr("pie.view.resetView"),
				active = false,
				onSelect = { resetCamera() },
			),
		)
	}
}
