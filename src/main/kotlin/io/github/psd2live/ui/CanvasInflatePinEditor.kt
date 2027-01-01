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

internal fun CanvasEditor.selectInflateModeImpl(mode: InflateMode) {
    if (inflateMode == mode) return
    if (hasActiveInflatePin) cancelInflatePin()
    inflateMode = mode
    if (mode == InflateMode.PIN) {
        inflatePinRadius = radius.coerceIn(10f, brushSizeLimit)
    }
    notifyOverlayDraw()
}

internal fun CanvasEditor.updateInflatePinRadiusImpl(value: Float) {
    val clamped = value.coerceIn(10f, brushSizeLimit)
    inflatePinRadius = clamped
    radius = clamped
    if (hasActiveInflatePin) updateInflatePinPreview() else notifyOverlayDraw()
}

internal fun CanvasEditor.updateInflatePinStrengthImpl(value: Float) {
    inflatePinStrength = value.coerceIn(-1f, 1f)
    if (hasActiveInflatePin) updateInflatePinPreview() else notifyOverlayDraw()
}

internal fun CanvasEditor.inflatePinScreenCenterImpl(viewport: CanvasViewport) : Offset? {
    val c = inflatePinCenter ?: return null
    return Offset(
        (c.x * viewport.scale + viewport.offsetX).toFloat(),
        (c.y * viewport.scale + viewport.offsetY).toFloat(),
    )
}

internal fun CanvasEditor.inflatePinStrengthHandleScreenImpl(viewport: CanvasViewport) : Offset? {
    val sc = inflatePinScreenCenter(viewport) ?: return null
    val sr = (inflatePinRadius * viewport.scale).toFloat()
    return Offset(sc.x, sc.y - sr)
}

internal fun CanvasEditor.hitTestInflatePinHandle(pos: Offset, viewport: CanvasViewport) : InflatePinHandle {
    if (!hasActiveInflatePin) return InflatePinHandle.NONE
    val sc = inflatePinScreenCenter(viewport) ?: return InflatePinHandle.NONE
    val sr = (inflatePinRadius * viewport.scale).toFloat()
    val strengthHandle = Offset(sc.x, sc.y - sr)
    if ((pos - strengthHandle).getDistance() <= 11f) return InflatePinHandle.STRENGTH_HANDLE
    if ((pos - sc).getDistance() <= 10f) return InflatePinHandle.CENTER
    val dist = (pos - sc).getDistance()
    if (abs(dist - sr) <= 9f) return InflatePinHandle.RADIUS_RING
    return InflatePinHandle.NONE
}

internal fun CanvasEditor.clearInflatePinState() {
    inflatePinCenter = null
    inflatePinDragHandle = InflatePinHandle.NONE
    hoveredInflatePinHandleBacking = InflatePinHandle.NONE
    inflatePinSource = null
    inflatePinWorkspaceState = null
    inflatePinTargets = emptyList()
    inflatePinPose = emptyMap()
    inflatePinPendingCommands = emptyList()
}

internal fun CanvasEditor.plantInflatePin(pos: Offset, viewport: CanvasViewport, alt: Boolean) {
    val source = editSource ?: return
    val targets = deformBrushTargets(source)
    if (targets.isEmpty()) return
    if (targets.size == 1 && targets[0].kind == "rotation") {
        error = io.github.psd2live.i18n.tr("editor.rotationBrush")
        return
    }
    val canvasPoint = weightCanvasPoint(pos, viewport)
    inflatePinSource = source
    inflatePinWorkspaceState = viewModel.currentWorkspaceState()
    inflatePinTargets = targets
    inflatePinPose = pose.toMap()
    inflatePinCenter = Offset(canvasPoint.x, canvasPoint.y)
    inflatePinRadius = radius.coerceIn(10f, brushSizeLimit)
    val sign = if (inflateInvert xor alt) -1f else 1f
    val mag = abs(inflatePinStrength).takeIf { it > 0.05f } ?: 0.35f
    inflatePinStrength = (mag * sign).coerceIn(-1f, 1f)
    inflatePinDragHandle = InflatePinHandle.STRENGTH_HANDLE
    inflatePinDragStartPos = pos
    inflatePinDragStartStrength = inflatePinStrength
    inflatePinDragStartCenter = Offset(canvasPoint.x, canvasPoint.y)
    dragging = true
    updateInflatePinPreview()
}

internal fun CanvasEditor.pressInflatePin(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) : Boolean {
    if (hasActiveInflatePin) {
        val handle = hitTestInflatePinHandle(pos, viewport)
        if (handle != InflatePinHandle.NONE) {
            inflatePinDragHandle = handle
            inflatePinDragStartPos = pos
            inflatePinDragStartStrength = inflatePinStrength
            inflatePinDragStartCenter = inflatePinCenter ?: Offset.Zero
            dragging = true
            return true
        }
        if (inflatePinPendingCommands.isEmpty()) {
            cancelInflatePin()
            plantInflatePin(pos, viewport, alt)
        } else {
            confirmInflatePin {
                plantInflatePin(pos, viewport, alt)
                dragging = false
                inflatePinDragHandle = InflatePinHandle.NONE
            }
        }
        return true
    }
    val source = editSource ?: return true
    val targets = deformBrushTargets(source)
    if (targets.isNotEmpty() && isRigMode && snapDeformationToKeys &&
        snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
            press(pos, viewport, shift, alt, ctrl)
        }
    ) return true
    plantInflatePin(pos, viewport, alt)
    return true
}

internal fun CanvasEditor.dragInflatePin(pos: Offset, viewport: CanvasViewport) {
    val sc = inflatePinScreenCenter(viewport) ?: return
    when (inflatePinDragHandle) {
        InflatePinHandle.RADIUS_RING -> {
            val newRadius = ((pos - sc).getDistance() / viewport.scale).toFloat().coerceIn(10f, brushSizeLimit)
            inflatePinRadius = newRadius
            radius = newRadius
            updateInflatePinPreview()
        }
        InflatePinHandle.STRENGTH_HANDLE -> {
            val dy = inflatePinDragStartPos.y - pos.y
            val dx = pos.x - inflatePinDragStartPos.x
            val deltaPx = if (abs(dy) >= abs(dx)) dy else dx
            inflatePinStrength = (inflatePinDragStartStrength + deltaPx / 120f).coerceIn(-1f, 1f)
            updateInflatePinPreview()
        }
        InflatePinHandle.CENTER -> {
            val cur = weightCanvasPoint(pos, viewport)
            val startCanvas = weightCanvasPoint(inflatePinDragStartPos, viewport)
            inflatePinCenter = Offset(
                inflatePinDragStartCenter.x + (cur.x - startCanvas.x),
                inflatePinDragStartCenter.y + (cur.y - startCanvas.y),
            )
            updateInflatePinPreview()
        }
        InflatePinHandle.NONE -> Unit
    }
}

internal fun CanvasEditor.updateInflatePinPreview() {
    val source = inflatePinSource ?: return
    val center = inflatePinCenter ?: return
    val targets = inflatePinTargets
    if (targets.isEmpty()) return
    val r = inflatePinRadius.coerceAtLeast(1f)
    val s = inflatePinStrength.coerceIn(-1f, 1f)
    if (abs(s) < 1e-4f) {
        inflatePinPendingCommands = emptyList()
        preview = null
        notifyOverlayDraw()
        return
    }
    val mode = if (hierarchyMode == EditHierarchyMode.EDIT) CanvasDeformStroke.Mode.EDIT else CanvasDeformStroke.Mode.DEFORM
    val hasSelection = selection.values.any { it.isNotEmpty() }
    val bases = targets.map { it.geometry.points }
    val worlds = targets.indices.map { targets[it].mapping.localToWorld(bases[it]) }
    val moved = targets.map { HashSet<Int>() }

    for (ti in targets.indices) {
        val target = targets[ti]
        val allowed = if (hasSelection) selection[target.id].orEmpty() else null
        val world = worlds[ti]
        for (i in 0 until target.count) {
            if (allowed != null && i !in allowed) continue
            val px = world[i * 2]
            val py = -world[i * 2 + 1]
            val dx = px - center.x
            val dy = py - center.y
            val dist = hypot(dx, dy)
            if (dist >= r || dist < 1e-4f) continue
            val falloff = brushWeight(dist, r, hardness = 0f, falloff = brushFalloff, seed = i)
            val factor = s * falloff * 0.65f
            world[i * 2] = px + dx * factor
            world[i * 2 + 1] = -(py + dy * factor)
            moved[ti] += i
        }
    }
    keepWeldsTogether(targets, worlds, moved)

    var nextPreview = source
    val commands = ArrayList<JsonObject>(targets.size)
    for (ti in targets.indices) {
        if (moved[ti].isEmpty()) continue
        val target = targets[ti]
        val local = target.mapping.worldToLocal(worlds[ti], bases[ti], moved[ti])
        if (!local.all(Float::isFinite)) continue
        val key = if (mode == CanvasDeformStroke.Mode.EDIT) emptyMap()
            else canvasDeformationCoordinate(source, target.geometry.axes, inflatePinPose, deformationParameters)
        val strokeTarget = CanvasDeformStroke.Target(target.kind, target.id, key)
        commands += CanvasDeformStroke.command(mode, strokeTarget, inflatePinPose, local, preserveChildren = false)
        val editMesh = target.kind == "mesh" && mode == CanvasDeformStroke.Mode.EDIT
        val editWarp = target.kind == "warp" && mode == CanvasDeformStroke.Mode.EDIT
        nextPreview = CanvasEdits.applyGeometryDirect(
            model = nextPreview,
            kind = target.kind,
            id = target.id,
            key = key,
            explicitPose = inflatePinPose,
            points = local,
            preserveImage = editMesh || editWarp,
            preserveChildren = editWarp,
        )
    }
    inflatePinPendingCommands = commands
    preview = if (commands.isEmpty()) null else nextPreview
    notifyOverlayDraw()
}

/** Commits the active [InflateMode.PIN] deformation as one undoable history edit. */
internal fun CanvasEditor.confirmInflatePinImpl(onDone: (() -> Unit)? = null) : Boolean {
    if (!hasActiveInflatePin) return false
    val commands = inflatePinPendingCommands
    val expected = inflatePinWorkspaceState
    clearInflatePinState()
    dragging = false
    if (commands.isEmpty()) {
        preview = null
        gestureState = null
        notifyOverlayDraw()
        onDone?.invoke()
        return true
    }
    gestureState = expected
    val committed = commitBatch(commands, onSuccess = onDone)
    if (!committed) {
        preview = null
        gestureState = null
        onDone?.invoke()
    }
    return true
}

/** Cancels the active [InflateMode.PIN] session and restores original geometry without mutating history. */
internal fun CanvasEditor.cancelInflatePinImpl() : Boolean {
    if (!hasActiveInflatePin) return false
    clearInflatePinState()
    preview = null
    pending = null
    gestureState = null
    dragging = false
    notifyOverlayDraw()
    return true
}
