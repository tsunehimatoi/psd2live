package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.psd2live.core.*
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.*
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.transform
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.edit.MeshShapes
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.eval.*
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import kotlin.math.*

/** Makes the skeleton the target, dropping any layer or deformer selection, and keeps the current mode if it still applies. */
internal fun CanvasEditor.selectSkeletonImpl(boneId: String?) {
	if (!takeSkeleton(boneId)) return
	settleModeOnTarget()
}

/**
 * The target half of [selectSkeleton], without re-fitting the mode: entering Skeleton mode does that itself.
 * Skeleton mode may also take the skeleton before there is one, [allowEmpty], and offers to create it.
 */
internal fun CanvasEditor.takeSkeleton(boneId: String? = null, allowEmpty: Boolean = false) : Boolean {
	val spec = committedSkeleton
	if (spec == null && !allowEmpty) return false
	if (!skeletonSelected) {
		skeletonSelected = true
		objects = emptySet()
		selection = emptyMap()
		viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
			it.copy(selectedLayerId = null, selectedLayerIds = emptySet(), selectedDeformerId = null)
		}
	}
	boneSelection.set((skeletonDraft ?: spec)?.let { s -> boneId?.takeIf { s.bone(it) != null } ?: selectedBoneId?.takeIf { s.bone(it) != null }
		?: s.bones.firstOrNull { !it.role.anchor }?.id })
	return true
}

/** Drops the skeleton target; an open edit is kept, not thrown away. */
internal fun CanvasEditor.deselectSkeletonImpl() {
	if (!skeletonSelected) return
	commitSkeletonDraft()
	skeletonSelected = false
	settleModeOnTarget()
}

/** Enters Skeleton mode on the Edit tool; without an armature the canvas offers to create one instead. */
internal fun CanvasEditor.beginSkeletonEditImpl() {
	if (busy) return
	if (placement != null) cancelPlacement()
	skeletonEntrySerial++
	enterSkeletonMode(CanvasTool.SKELETON_EDIT)
}

/** Proposes an armature from the layers' tags and opens it in the Edit tool; an existing one is just opened. */
internal fun CanvasEditor.createSkeletonImpl() {
	if (busy || skeletonCreating) return
	if (placement != null) cancelPlacement()
	ensureSkeleton { takeSkeleton(allowEmpty = true); enterSkeletonMode(CanvasTool.SKELETON_EDIT) }
}

/**
 * Removes the whole armature as one history entry, dropping an open edit. Skeleton mode stays, now offering
 * to create a new armature.
 */
internal fun CanvasEditor.deleteSkeletonImpl() {
	if (busy || committedSkeleton == null) return
	skeletonEntrySerial++
	endSkeletonGesture(false)
	skeletonEditing = false
	boneSelection.set(null)
	pendingSkeletonDrawableIds = emptySet()
	skeletonWeightDrawableId = null
	if (hierarchyMode != EditHierarchyMode.SKELETON) skeletonSelected = false
	else if (tool == CanvasTool.SKELETON_POSE) tool = CanvasTool.SKELETON_EDIT
	error = null
	clearHover()
	viewModel.deleteSkeleton { failure -> if (failure != null) error = failure }
}

/** Enters Skeleton mode on the Pose tool, which turns the bones of an enabled armature. */
internal fun CanvasEditor.beginSkeletonPoseImpl() {
	if (busy) return
	skeletonEntrySerial++
	if (committedSkeleton?.enabled != true) { error = tr("skeleton.pose.none"); return }
	enterSkeletonMode(CanvasTool.SKELETON_POSE)
}

internal fun CanvasEditor.ensureSkeleton(onReady: () -> Unit) {
	val serial = ++skeletonEntrySerial
	if (committedSkeleton != null) { onReady(); return }
	val started = viewModel.uiState.value
	val expected = viewModel.currentWorkspaceState() ?: return
	val spec = state.previewModel?.let { io.github.psd2live.core.SkeletonAutoBuilder.build(it) } ?: return
	if (spec.bones.isEmpty()) { error = tr("skeleton.create.empty"); return }
	skeletonCreating = true
	viewModel.setSkeleton(spec.copy(enabled = true), expected) { failure ->
		skeletonCreating = false
		val current = viewModel.uiState.value
		if (serial != skeletonEntrySerial || current.projectId != started.projectId ||
			current.projectOpenGeneration != started.projectOpenGeneration || current.activeWorkspace.id != workspaceId ||
			current.workspaces.none { it.id == workspaceId && it.canvases.any { canvas -> canvas.id == canvasId } }) return@setSkeleton
		if (failure != null) error = failure
		else if (committedSkeleton != null) onReady()
	}
}

internal fun CanvasEditor.enterSkeletonMode(next: CanvasTool) {
	if (hierarchyMode != EditHierarchyMode.SKELETON) {
		modeBeforeSkeleton = hierarchyMode
		enterMode(EditHierarchyMode.SKELETON)
	}
	if (hierarchyMode == EditHierarchyMode.SKELETON) switchSkeletonTool(next)
}

/**
 * Moves between the two Skeleton tools. The Edit tool works on a draft of the armature on the rest pose;
 * going back to Pose writes the draft back, the way leaving the mode does.
 */
internal fun CanvasEditor.switchSkeletonTool(next: CanvasTool) {
	error = null
	if (next == CanvasTool.SKELETON_POSE) {
		if (committedSkeleton?.enabled != true) { error = tr("skeleton.pose.none"); return }
		commitSkeletonDraft()
		tool = next
	} else {
		tool = CanvasTool.SKELETON_EDIT
		if (skeletonDraft == null) openSkeletonDraft()
	}
	clearHover()
}

internal fun CanvasEditor.openSkeletonDraft() {
    val spec = committedSkeleton ?: return
    skeletonEditing = true
    pendingSkeletonDrawableIds = emptySet()
    if (selectedBoneId?.let(spec::bone) == null) boneSelection.set(spec.bones.firstOrNull { !it.role.anchor }?.id)
}

internal fun CanvasEditor.beginSkeletonGestureImpl() {
    if (state.workspaceEditBusy || skeletonGestureState != null) return
    skeletonGestureState = viewModel.currentWorkspaceState()
    gestureSpec = committedSkeleton
    skeletonGestureActive = true
}

internal fun CanvasEditor.endSkeletonGestureImpl(commit: Boolean) {
    val expected = skeletonGestureState ?: return
    val candidate = gestureSpec
    gestureSpec = null
    gesturePuppet = null
    skeletonGestureState = null
    skeletonGestureActive = false
    if (commit && candidate != null && candidate != committedSkeleton)
        viewModel.setSkeleton(candidate, expected) { failure -> if (failure != null) error = failure }
}

internal fun CanvasEditor.editSkeletonDraft(vararg intents: SkeletonDraftIntent) : io.github.psd2live.core.SkeletonDraftResult? {
    val spec = skeletonDraft ?: return null
    val preview = state.previewModel ?: return null
    if (state.workspaceEditBusy) return null
    return try {
        io.github.psd2live.core.SkeletonDraftEdits.applyAll(spec, preview, intents.toList()).also { result ->
            if (skeletonGestureState != null) gestureSpec = result.spec
            else if (result.spec != spec) viewModel.setSkeleton(result.spec) { failure -> if (failure != null) error = failure }
        }
    } catch (failure: IllegalArgumentException) {
        error = failure.message
        null
    }
}

internal fun CanvasEditor.commitSkeletonDraftImpl() {
    endSkeletonGesture(true)
    skeletonEditing = false
}

/** Ends the edit, keeping it: on to posing when the armature is enabled, else back where the mode was entered from. */
internal fun CanvasEditor.finishSkeletonEditImpl() {
	val enabled = skeletonDraft?.enabled ?: return
	commitSkeletonDraft()
	leaveSkeletonEdit(enabled)
}

/** Ends the edit and throws it away. */
internal fun CanvasEditor.cancelSkeletonEditImpl() {
	if (skeletonDraft == null) return
	endSkeletonGesture(false)
	skeletonEditing = false
	leaveSkeletonEdit(committedSkeleton?.enabled == true)
}

internal fun CanvasEditor.leaveSkeletonEdit(enabled: Boolean) {
	// The commit may still be landing, so the draft's own flag decides rather than the committed armature.
	if (enabled) { error = null; tool = CanvasTool.SKELETON_POSE; clearHover() }
	else setHierarchyMode(modeBeforeSkeleton?.takeIf { it != EditHierarchyMode.SKELETON } ?: EditHierarchyMode.SELECT)
}

/**
 * Turns the skeleton off or back on. The bones are kept either way, so turning it back on loses nothing. While
 * the Edit tool is open the flag belongs to its draft, which commits it with the rest of the edit.
 */
internal fun CanvasEditor.setSkeletonEnabledImpl(enabled: Boolean) {
	if (skeletonEditing) { editSkeletonDraft(SkeletonDraftIntent.Enabled(enabled)); return }
	val committed = committedSkeleton ?: return
	if (committed.enabled != enabled) viewModel.setSkeleton(committed.copy(enabled = enabled))
}

internal fun CanvasEditor.selectBoneImpl(id: String?, additive: Boolean) {
	if (!additive || id == null) boneSelection.set(id) else boneSelection.toggle(id)
}

internal fun CanvasEditor.selectBonesImpl(ids: Set<String>, additive: Boolean) {
	val valid = ids.filterTo(linkedSetOf()) { skeletonDraft?.bone(it) != null }
	boneSelection.setAll(valid, additive)
}

internal fun CanvasEditor.transformSelectedBonesImpl(dx: Float, dy: Float, degrees: Float, scale: Float) {
	if (skeletonDraft == null) return
	editSkeletonDraft(SkeletonDraftIntent.Transform(selectedBoneIds, dx, dy, degrees, scale, transformBoneDescendants, editBonesSymmetrically))
}

internal fun CanvasEditor.selectSkeletonBindingDrawablesImpl(ids: Set<String>, additive: Boolean) {
	pendingSkeletonDrawableIds = if (additive) pendingSkeletonDrawableIds + ids else ids
}

internal fun CanvasEditor.toggleSkeletonBindingDrawableImpl(id: String) {
	pendingSkeletonDrawableIds = if (id in pendingSkeletonDrawableIds) pendingSkeletonDrawableIds - id else pendingSkeletonDrawableIds + id
}

internal fun CanvasEditor.applySkeletonBindingBatchImpl(unbind: Boolean) {
	if (skeletonDraft == null) return
	val bone = if (unbind) null else selectedBoneId ?: return
	val valid = model.drawables.map { it.id.raw }.toSet()
	editSkeletonDraft(SkeletonDraftIntent.Bind(pendingSkeletonDrawableIds.intersect(valid), bone))
	pendingSkeletonDrawableIds = emptySet()
}

internal fun CanvasEditor.selectSkeletonWeightDrawableImpl(id: String?) {
	skeletonWeightDrawableId = id
	skeletonWeightBoneMapping = emptyMap()
}

internal fun CanvasEditor.activeSkeletonWeightsImpl() : io.github.psd2live.document.SkeletonWeightMap? = skeletonDraft?.let { spec ->
	skeletonWeightDrawableId?.let { io.github.psd2live.core.SkeletonManualWeights.capture(spec, model, it) }
}

internal fun CanvasEditor.prepareSkeletonWeightStrokeImpl() : Boolean {
	val spec = skeletonDraft ?: return false
	val id = skeletonWeightDrawableId ?: return false
	val bone = selectedBoneId ?: return false
	if (bone !in io.github.psd2live.core.SkeletonManualWeights.treeIds(spec, id)) return false
	// A stroke starts from the mesh's current weights, resampled once.
	return editSkeletonDraft(SkeletonDraftIntent.PaintWeights(id, bone, emptyList(), skeletonWeightRadius, skeletonWeightStrength,
		skeletonWeightBrushMode, skeletonWeightReplaceValue, capture = true)) != null
}

internal fun CanvasEditor.paintSkeletonWeightsImpl(pos: Offset, viewport: CanvasViewport) {
	val spec = skeletonDraft ?: return
	val id = skeletonWeightDrawableId ?: return
	val bone = selectedBoneId ?: return
	if (bone !in io.github.psd2live.core.SkeletonManualWeights.treeIds(spec, id) || spec.manualWeights[id] == null) return
	val target = meshTarget(model, id) ?: return
	val rest = spec.manualWeights.getValue(id).positions.toFloatArray()
	if (rest.size != target.geometry.points.size || target.indices.isEmpty()) return
	val point = DeformPathTools.bind(target.geometry.points, target.indices, viewport.canvasX(pos.x), viewport.canvasY(pos.y)).position(rest)
	editSkeletonDraft(SkeletonDraftIntent.PaintWeights(id, bone, listOf(point),
		skeletonWeightRadius, skeletonWeightStrength, skeletonWeightBrushMode, skeletonWeightReplaceValue, capture = false))
}

internal fun CanvasEditor.gradientSkeletonWeightsImpl(start: Offset, end: Offset, viewport: CanvasViewport, initial: io.github.psd2live.document.SkeletonSpec) {
    val id = skeletonWeightDrawableId ?: return
    val bone = selectedBoneId ?: return
    val map = initial.manualWeights[id] ?: return
    val target = meshTarget(model, id) ?: return
    val points = target.geometry.points
    if (points.size != map.positions.size) return
    val surface = map.weights.indices.map { v -> CanvasBrushPoint(points[v * 2], points[v * 2 + 1]) }
    fun point(p: Offset) = CanvasBrushPoint(viewport.canvasX(p.x), viewport.canvasY(p.y))
    val reach = CanvasWeightAuthoring.gradient(surface, point(start), point(end))
    val base = FloatArray(map.weights.size) { map.weights[it][bone] ?: 0f }
    val values = CanvasWeightAuthoring.apply(base, reach, CanvasWeightAuthoring.Mode.SET, skeletonWeightReplaceValue)
    val weights = SkeletonManualWeights.replaceChannel(initial, map, bone, values.toList())
    editSkeletonDraft(SkeletonDraftIntent.Restore(initial.withManualWeights(id, weights)))
}

internal fun CanvasEditor.cleanupSkeletonWeightsImpl() {
	if (skeletonDraft == null || activeSkeletonWeights() == null) return
	editSkeletonDraft(SkeletonDraftIntent.CleanupWeights(skeletonWeightDrawableId ?: return, skeletonWeightInfluences, skeletonWeightCutoff))
}

internal fun CanvasEditor.effectiveSkeletonWeightBoneMappingImpl() : Map<String, String> {
	val spec = skeletonDraft ?: return emptyMap()
	return SkeletonDraftEdits.weightMapping(spec, skeletonWeightSourceId ?: return emptyMap(), skeletonWeightDrawableId ?: return emptyMap(),
		skeletonWeightBoneMapping, mirrorSkeletonWeights)
}

internal fun CanvasEditor.skeletonWeightTransfer() : SkeletonDraftIntent.TransferWeights? = SkeletonDraftIntent.TransferWeights(
	skeletonWeightSourceId ?: return null, skeletonWeightDrawableId ?: return null, skeletonWeightTransferMode,
	skeletonWeightTransferTolerance, mirrorSkeletonWeights, skeletonWeightBoneMapping)

/** What the transfer would write, computed by the session on its own model, as the apply will be. */
internal fun CanvasEditor.skeletonWeightTransferPreviewImpl() : io.github.psd2live.core.SkeletonManualWeights.Transfer? {
	val spec = skeletonDraft ?: return null
	val preview = state.previewModel ?: return null
	val transfer = skeletonWeightTransfer() ?: return null
	return runCatching { io.github.psd2live.core.SkeletonDraftEdits.transfer(spec, preview, transfer) }.getOrNull()
}

internal fun CanvasEditor.applySkeletonWeightTransferImpl() {
	if (skeletonDraft == null) return
	editSkeletonDraft(skeletonWeightTransfer() ?: return)
}

internal fun CanvasEditor.duplicateSelectedBonesImpl(mirror: Boolean) {
	if (skeletonDraft == null || selectedBoneIds.isEmpty()) return
	val result = editSkeletonDraft(SkeletonDraftIntent.Duplicate(selectedBoneIds, transformBoneDescendants, transferCopiedBoneBindings,
		mirror, tr(if (mirror) "skeleton.structure.mirrorSuffix" else "skeleton.structure.copySuffix"))) ?: return
	selectBones(result.selected.orEmpty())
}

internal fun CanvasEditor.subdivideSelectedBoneImpl(segments: Int) {
	if (skeletonDraft == null) return
	val result = editSkeletonDraft(SkeletonDraftIntent.Subdivide(selectedBoneId ?: return, segments)) ?: return
	selectBones(result.selected.orEmpty())
}

internal fun CanvasEditor.dissolveSelectedBoneImpl() {
	val draft = skeletonDraft ?: return
	val id = selectedBoneId ?: return
	if (!io.github.psd2live.core.SkeletonAuthoring.canDissolve(draft, id)) return
	val result = editSkeletonDraft(SkeletonDraftIntent.Dissolve(id)) ?: return
	selectBones(result.selected.orEmpty())
}

internal fun CanvasEditor.renameBoneImpl(id: String, name: String) {
	if (name.isBlank() || name.any(Char::isISOControl) || skeletonDraft?.bone(id) == null) return
	editSkeletonDraft(SkeletonDraftIntent.Rename(id, name))
}

internal fun CanvasEditor.setSelectedBoneParentImpl(parentId: String?, connect: Boolean) {
	if (skeletonDraft == null) return
	editSkeletonDraft(SkeletonDraftIntent.Parent(selectedBoneId ?: return, parentId, connect))
}

internal fun CanvasEditor.moveBoneJointImpl(id: String, end: io.github.psd2live.document.BoneEnd, x: Float, y: Float) {
	if (skeletonDraft?.bone(id) == null) return
	editSkeletonDraft(SkeletonDraftIntent.MoveJoint(id, end, x, y, editBonesSymmetrically)) ?: return
	boneSelection.set(id)
}

/** Half width of the selected bone's joint blend band in canvas pixels; null returns it to automatic. */
internal fun CanvasEditor.setBoneBlendWidthImpl(width: Float?) {
	val draft = skeletonDraft ?: return
	val bone = draft.bone(selectedBoneId ?: return) ?: return
	editSkeletonDraft(SkeletonDraftIntent.BlendWidth(bone.id, width))
}

/** Makes the selected bones flexible chain segments, or rigid again. */
internal fun CanvasEditor.setBonesFlexImpl(enabled: Boolean) {
	val draft = skeletonDraft ?: return
	val ids = selectedBoneIds.filter { draft.bone(it)?.let { b -> b.role.limb } == true }.toSet()
	if (ids.isEmpty()) return
	editSkeletonDraft(SkeletonDraftIntent.Flex(ids, enabled))
}

/** Straightens the selected bone's flexible chain, or bends it back to the drawing. */
internal fun CanvasEditor.straightenSelectedChainImpl(enabled: Boolean) {
	val draft = skeletonDraft ?: return
	val bone = draft.bone(selectedBoneId ?: return)?.takeIf { it.flex } ?: return
	editSkeletonDraft(SkeletonDraftIntent.Straighten(bone.id, enabled))
}

/** The selected bone's joint limits in parameter degrees; each is kept on its own side of rest. */
internal fun CanvasEditor.setBoneLimitsImpl(min: Float, max: Float) {
	val draft = skeletonDraft ?: return
	val bone = draft.bone(selectedBoneId ?: return) ?: return
	editSkeletonDraft(SkeletonDraftIntent.Limits(bone.id, min, max))
}

/** The bones where the current pose holds them, cached per model and pose: hover asks on every move. */
internal fun CanvasEditor.posedBonesImpl() : List<PosedBone> {
	val puppet = model
	val values = viewModel.parameterScrubPose(state, state.parameterValues)
	posedCache?.let { (m, v, bones) -> if (m === puppet && v == values && posedCacheSpec === bakedSkeleton) return bones }
	return SkeletonPoseTool.posed(puppet, bakedSkeleton, values).also { posedCache = Triple(puppet, values, it); posedCacheSpec = bakedSkeleton }
}

internal fun CanvasEditor.beginPoseImpl(pos: Offset, viewport: CanvasViewport) : Boolean {
	val targets = bakedSkeleton?.ikTargets.orEmpty()
	val target = targets.entries.firstOrNull { (_, t) -> t.enabled &&
		(Offset(viewport.x(t.x).toFloat(), (viewport.offsetY + t.y * viewport.scale).toFloat()) - pos).getDistance() <= 10f }
	if (target != null) {
		draggingIkTargetId = target.key; ikTargetDragOrigin = committedSkeleton
		ikTargetDragValues = state.parameterValues
		poseDrag = BoneHit(target.key, true); boneSelection.set(target.key)
		viewModel.beginParameterScrub(); return true
	}
	poseDrag = SkeletonPoseTool.hit(posedBones(), pos, viewport)
	poseDrag?.let { boneSelection.set(it.boneId) }
	if (poseDrag != null) viewModel.beginParameterScrub()
	return poseDrag != null
}

internal fun CanvasEditor.dragPoseImpl(pos: Offset, viewport: CanvasViewport, ik: Boolean) {
	draggingIkTargetId?.let { id ->
		val next = (ikTargetDragOrigin ?: return).withIkTarget(id, io.github.psd2live.document.SkeletonIkTarget(viewport.canvasX(pos.x), viewport.canvasY(pos.y)))
		ikTargetPoseDraft = next
		viewModel.setParameterValues(io.github.psd2live.core.SkeletonPoseSolver.solveTargets(model, next, viewModel.parameterScrubPose(state, state.parameterValues)))
		return
	}
	val hit = poseDrag ?: return
	val spec = bakedSkeleton ?: return
	val effectiveIk = skeletonPoseSubTool == SkeletonPoseSubTool.IK ||
		(skeletonPoseSubTool == SkeletonPoseSubTool.AUTO && (hit.tip || ik))
	viewModel.poseGestureTarget(hit.boneId, viewport.canvasX(pos.x), viewport.canvasY(pos.y), effectiveIk)
	val values = SkeletonPoseTool.drag(spec, posedBones(), hit, viewport.canvasX(pos.x), viewport.canvasY(pos.y), viewModel.parameterScrubPose(state, state.parameterValues),
		ik = ik, mode = skeletonPoseSubTool)
	if (values.isNotEmpty()) viewModel.setParameterValues(values)
}

internal fun CanvasEditor.endPoseImpl() {
	if (poseDrag != null) {
		poseDrag = null
		val targetId = draggingIkTargetId
		val target = targetId?.let { (ikTargetPoseDraft ?: ikTargetDragOrigin)?.ikTargets?.get(it) }
		draggingIkTargetId = null; ikTargetDragOrigin = null; ikTargetDragValues = null; ikTargetPoseDraft = null
		if (targetId != null) viewModel.endIkTargetScrub(targetId, target) else viewModel.endParameterScrub()
	}
}

/** The pose tool is armed and has a baked skeleton to drive. */
internal fun CanvasEditor.posingImpl() : Boolean = tool == CanvasTool.SKELETON_POSE && skeletonSelected &&
	hierarchyMode == EditHierarchyMode.SKELETON && bakedSkeleton != null

internal fun CanvasEditor.hoverPose(pos: Offset, viewport: CanvasViewport) {
	poseHover = SkeletonPoseTool.hit(posedBones(), pos, viewport)
}

/** The bone under [pos] that an Object mode click would pick; a hidden armature picks nothing. */
internal fun CanvasEditor.objectModeBoneHit(pos: Offset, viewport: CanvasViewport) : BoneHit? =
	bakedSkeleton?.takeIf { state.showSkeleton }?.let { SkeletonPoseTool.hit(posedBones(), pos, viewport) }

/** Every bone and leg pose back at rest. */
internal fun CanvasEditor.resetSkeletonPoseImpl() {
	viewModel.setParameterValues(SkeletonPoseTool.rest(bakedSkeleton))
}

internal fun CanvasEditor.saveSkeletonPoseImpl(name: String) {
	if (name.isBlank() || name.any(Char::isISOControl)) return
	val spec = committedSkeleton ?: return
	val values = model.parameters.associate { p -> p.id.raw to (state.parameterValues[p.id] ?: p.default).coerceIn(p.min, p.max) }
	viewModel.setSkeletonPoseMetadata(spec.withSavedPose(name, values))
}

internal fun CanvasEditor.applySavedSkeletonPoseImpl(name: String) {
	val saved = committedSkeleton?.savedPoses?.get(name) ?: return
	viewModel.setParameterValues(model.parameters.mapNotNull { p -> saved[p.id.raw]?.let { p.id to it.coerceIn(p.min, p.max) } }.toMap())
}

internal fun CanvasEditor.deleteSavedSkeletonPoseImpl(name: String) {
	val spec = committedSkeleton ?: return
	viewModel.setSkeletonPoseMetadata(spec.withoutSavedPose(name))
}

internal fun CanvasEditor.setSelectedBoneIkImpl(settings: io.github.psd2live.document.SkeletonIkSettings) {
	val spec = skeletonDraft ?: committedSkeleton ?: return
	val bone = spec.bone(selectedBoneId ?: return) ?: return
	if (skeletonDraft != null) editSkeletonDraft(SkeletonDraftIntent.Ik(bone.id, settings)) else {
		viewModel.editBoneIk(bone.id, settings)
	}
}

internal fun CanvasEditor.pinSelectedBoneImpl() {
	val posed = posedBones().firstOrNull { it.bone.id == selectedBoneId } ?: return
	updateIkTarget(posed.bone.id, io.github.psd2live.document.SkeletonIkTarget(posed.tailX, posed.tailY))
}

internal fun CanvasEditor.updateIkTargetImpl(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) {
	if (committedSkeleton == null) return
	viewModel.editIkTarget(id, target)
}

internal fun CanvasEditor.bindDrawableToSelectedBoneImpl(drawableId: String) {
	if (skeletonDraft == null) return
	editSkeletonDraft(SkeletonDraftIntent.Bind(setOf(drawableId), selectedBoneId))
}

internal fun CanvasEditor.unbindSkeletonDrawableImpl(drawableId: String) {
	if (skeletonDraft == null) return
	editSkeletonDraft(SkeletonDraftIntent.Bind(setOf(drawableId), null))
}

internal fun CanvasEditor.addBoneImpl() {
	val draft = skeletonDraft ?: return
	val parent = draft.bone(selectedBoneId ?: return) ?: return
	createBone(parent.tailX, parent.tailY, parent.tailX, parent.tailY + 60f, parent.id)
}

/** Creation stays in the edit draft, sharing its finish/cancel and history behavior. */
internal fun CanvasEditor.createBoneImpl(headX: Float, headY: Float, tailX: Float, tailY: Float, parentId: String?) {
	if (skeletonDraft == null) return
	val result = editSkeletonDraft(SkeletonDraftIntent.CreateBone(headX, headY, tailX, tailY, parentId)) ?: return
	result.selected?.singleOrNull()?.let { boneSelection.set(it) }
}

internal fun CanvasEditor.removeSelectedBoneImpl() {
	val draft = skeletonDraft ?: return
	val bone = draft.bone(selectedBoneId ?: return) ?: return
	if (bone.role.anchor || bone.role.body) return
	editSkeletonDraft(SkeletonDraftIntent.RemoveBone(bone.id)) ?: return
	boneSelection.set(bone.parentId)
}

internal fun CanvasEditor.setOptionalSkeletonChainImpl(role: io.github.psd2live.document.BoneRole, enabled: Boolean) {
	require(role == io.github.psd2live.document.BoneRole.TAIL || role == io.github.psd2live.document.BoneRole.WING)
	if (skeletonDraft == null) return
	val result = editSkeletonDraft(SkeletonDraftIntent.OptionalChain(role, enabled)) ?: return
	if (selectedBoneId != null && result.spec.bone(selectedBoneId!!) == null) boneSelection.set(io.github.psd2live.document.SkeletonSpec.LOWER_BODY_ID)
}

internal fun CanvasEditor.pickSkeletonDrawableImpl(pos: Offset, viewport: CanvasViewport) : String? {
	val layerId = pickLayer(pos, viewport) ?: return null
	val preview = state.previewModel ?: return null
	val geometry = RigCanvasSupport.evaluate(preview)
	val x = viewport.canvasX(pos.x); val y = -viewport.canvasY(pos.y)
	return preview.rig.puppet.drawables.asReversed().firstOrNull { drawable ->
		if ((preview.rig.layerIdByDrawableId[drawable.id.raw] ?: drawable.id.raw) != layerId) return@firstOrNull false
		val positions = geometry.worldPositions[drawable.id] ?: return@firstOrNull false
		val indices = drawable.mesh?.indices ?: return@firstOrNull false
		fun cross(a: Int, b: Int) = (positions[b * 2] - positions[a * 2]) * (y - positions[a * 2 + 1]) -
			(positions[b * 2 + 1] - positions[a * 2 + 1]) * (x - positions[a * 2])
		indices.indices.step(3).any { i ->
			val a = indices[i]; val b = indices[i + 1]; val c = indices[i + 2]
			val ab = cross(a, b); val bc = cross(b, c); val ca = cross(c, a)
			(ab >= 0f && bc >= 0f && ca >= 0f) || (ab <= 0f && bc <= 0f && ca <= 0f)
		}
	}?.id?.raw
}
