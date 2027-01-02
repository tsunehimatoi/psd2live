/**
 * Canvas overlays for Skeleton Pose and Edit modes: posed bone/IK guides, weight visualization,
 * interactive joint/limit/blend-band handles, bone creation, binding boxes, and weight painting.
 */
package io.github.psd2live.ui.views

import io.github.psd2live.document.*

import io.github.psd2live.core.RigCanvasSupport

import io.github.psd2live.document.CanvasViewport

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import kotlin.math.*
import io.github.psd2live.core.*
import io.github.psd2live.document.SkeletonBone
import io.github.psd2live.core.SkeletonRig
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.ToolColors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import io.github.psd2live.rig.model.DrawableId

/**
 * The pose tool's layer: every bone where the rig currently holds it, drawn as in the armature editor,
 * with the tip handle that an IK drag pulls. With weights on, each skinned vertex
 * is dotted in the color of the bone it follows, mixed toward the next bone across a joint band.
 */
internal class SkeletonPoseEvalMemo {
    private var model: io.github.psd2live.rig.model.PuppetModel? = null
    private var spec: io.github.psd2live.document.SkeletonSpec? = null
    private var pose: Map<io.github.psd2live.rig.model.ParameterId, Float>? = null
    private var showWeights: Boolean = false
    private var bones: List<io.github.psd2live.core.PosedBone> = emptyList()
    private var deformed: Map<io.github.psd2live.rig.model.DrawableId, FloatArray> = emptyMap()

    fun evaluate(
        editor: CanvasEditor,
        model: io.github.psd2live.rig.model.PuppetModel,
        spec: io.github.psd2live.document.SkeletonSpec,
        pose: Map<io.github.psd2live.rig.model.ParameterId, Float>,
        showWeights: Boolean,
    ): Pair<List<io.github.psd2live.core.PosedBone>, Map<io.github.psd2live.rig.model.DrawableId, FloatArray>> {
        if (this.model !== model || this.spec !== spec || this.pose != pose || this.showWeights != showWeights) {
            this.model = model
            this.spec = spec
            this.pose = pose
            this.showWeights = showWeights
            this.bones = editor.posedBones()
            this.deformed = if (showWeights) {
                io.github.psd2live.rig.model.RigDeformationEvaluator().evaluate(model, pose).worldPositions
            } else {
                emptyMap()
            }
        }
        return bones to deformed
    }
}

internal class SkeletonEditLiveState {
    var viewSize: IntSize = IntSize.Zero
    var draggedJoint: Pair<String, BoneEnd>? = null
    var creationHead: Offset? = null
    var creationTail: Offset? = null
    var creationParent: String? = null
    var pressPosition: Offset = Offset.Zero
    var additiveSelection: Boolean = false
    var movingBones: Boolean = false
    var draggedHandle: BoneHandle? = null
    var boxStart: Offset? = null
    var boxEnd: Offset? = null
    var moveBefore: io.github.psd2live.document.SkeletonSpec? = null
    var weightStrokeActive: Boolean = false
    var weightPointer: Offset? = null
}

internal class SkeletonEditGeometryMemo {
    private var preview: io.github.psd2live.core.RigPreviewModel? = null
    private var pose: Map<io.github.psd2live.rig.model.ParameterId, Float>? = null
    private var gesturePuppet: io.github.psd2live.rig.model.PuppetModel? = null
    private var evaluated: io.github.psd2live.rig.model.RigDeformedGeometry? = null

    fun evaluate(
        preview: io.github.psd2live.core.RigPreviewModel?,
        pose: Map<io.github.psd2live.rig.model.ParameterId, Float>,
        gesturePuppet: io.github.psd2live.rig.model.PuppetModel?,
    ): io.github.psd2live.rig.model.RigDeformedGeometry? {
        if (preview == null) return null
        if (this.preview === preview && this.pose == pose && this.gesturePuppet === gesturePuppet) return evaluated
        val posed = gesturePuppet?.let { preview.copy(rig = preview.rig.copy(puppet = it)) } ?: preview
        val next = RigCanvasSupport.evaluate(posed, pose)
        this.preview = preview
        this.pose = pose
        this.gesturePuppet = gesturePuppet
        this.evaluated = next
        return next
    }
}

internal class SkeletonEditWeightMapMemo {
    private var spec: io.github.psd2live.document.SkeletonSpec? = null
    private var puppet: io.github.psd2live.rig.model.PuppetModel? = null
    private var drawableId: String? = null
    private var weights: io.github.psd2live.document.SkeletonWeightMap? = null

    fun capture(
        spec: io.github.psd2live.document.SkeletonSpec,
        puppet: io.github.psd2live.rig.model.PuppetModel?,
        drawableId: String?,
        editor: CanvasEditor,
    ): io.github.psd2live.document.SkeletonWeightMap? {
        if (this.spec === spec && this.puppet === puppet && this.drawableId == drawableId) return weights
        val next = editor.activeSkeletonWeights()
        this.spec = spec
        this.puppet = puppet
        this.drawableId = drawableId
        this.weights = next
        return next
    }
}

@Composable
internal fun SkeletonPoseLayer(
    editor: CanvasEditor,
    viewport: CanvasViewport = CanvasViewport(1.0, 0.0, 0.0, 1f, 1f),
    viewportFor: ((IntSize) -> CanvasViewport)? = null,
    passive: Boolean = false,
    gpu: io.github.psd2live.render.WindowGpu? = null,
    gpuViewId: String = "",
    gpuLayer: String? = null,
    composited: Boolean = false,
    placementOriginState: androidx.compose.runtime.State<Offset> = androidx.compose.runtime.rememberUpdatedState(Offset.Zero),
    liveVersion: () -> Long = {
        ((editor.viewModel.parameterScrubVersion * 31L + editor.viewModel.livePoseVersion) * 31L +
            editor.overlayDrawVersion) * 31L +
            editor.simObstacleTool.liveVersion * 31L + editor.simCollisionPaintTool.liveVersion * 17L + editor.simTextureDirectionTool.liveVersion
    },
    observeFallback: () -> Unit = { editor.observeLiveDrawFallback() },
) {
    val colors = LocalToolColors.current
    val spec = editor.bakedSkeleton ?: return
    val model = editor.model
    fun colorOf(id: String) = SkeletonPalette.color(spec, id)
    // The passive (Object mode) armature is a pick target, not a posing aid: no weights, and only the
    // picked skeleton is drawn at full strength.
    val showWeights = editor.showSkeletonWeights && !passive
    val strength = if (!passive || editor.skeletonSelected) 1f else 0.45f
    val weights = remember(model, spec, showWeights) {
        if (showWeights) SkeletonPoseTool.weights(model, spec) else emptyMap()
    }
    val memo = remember { SkeletonPoseEvalMemo() }
    val drawLayer: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = {
        if (!composited) observeFallback()
        placementOriginState.value.x
        val vp = viewportFor?.invoke(IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1))) ?: viewport
        val pose = editor.viewModel.parameterScrubPose(editor.state, editor.state.parameterValues)
        val (bones, deformed) = memo.evaluate(editor, model, spec, pose, showWeights)
        fun screen(x: Float, y: Float) = Offset(vp.x(x).toFloat(), (vp.offsetY + y * vp.scale).toFloat())
        for ((drawableId, entry) in weights) {
            val (tree, skins) = entry
            val world = deformed[drawableId] ?: continue
            for ((vertex, skin) in skins.withIndex()) {
                if (vertex * 2 + 1 >= world.size) break
                val from = colorOf(tree[skin.from].id)
                val to = colorOf(tree[skin.to].id)
                val color = if (skin.rigid) from else androidx.compose.ui.graphics.lerp(from, to, skin.weight)
                val p = Offset(vp.x(world[vertex * 2]).toFloat(), vp.yFromWorld(world[vertex * 2 + 1]).toFloat())
                drawCircle(color.copy(alpha = 0.85f), 2.6f, p)
            }
        }
        val active = editor.poseDrag ?: editor.poseHover
        if (!passive) for ((id, target) in spec.ikTargets) {
            val effector = bones.firstOrNull { it.bone.id == id } ?: continue
            val p = screen(target.x, target.y)
            val error = hypot(effector.tailX - target.x, effector.tailY - target.y)
            val color = if (!target.enabled) colors.textMuted else if (error > effector.bone.ik.tolerancePx) colors.warning else colors.accent
            drawLine(color.copy(alpha = 0.6f), screen(effector.tailX, effector.tailY), p,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))
            drawCircle(color, 7f, p, style = Stroke(1.5f))
            drawLine(color, p - Offset(10f, 0f), p + Offset(10f, 0f), strokeWidth = 1.5f)
            drawLine(color, p - Offset(0f, 10f), p + Offset(0f, 10f), strokeWidth = 1.5f)
        }
        // The chain IK would turn for the bone in hand: the one grabbed or hovered, else the selected one.
        if (!passive) (active?.boneId ?: editor.selectedBoneId)?.let { id -> bones.firstOrNull { it.bone.id == id } }?.let { effector ->
            val byId = bones.associateBy { it.bone.id }
            val chain = SkeletonRig.ikChain(spec, effector.bone, byId.keys).mapNotNull { byId[it.id] }.asReversed()
            if (chain.isNotEmpty()) drawIkGuide(chain.map { screen(it.headX, it.headY) } + screen(effector.tailX, effector.tailY),
                IkGuideColor, effector.bone.ik.bendDirection)
        }
        for (posed in bones) {
            val lit = active?.boneId == posed.bone.id ||
                (passive && editor.skeletonSelected && editor.selectedBoneId == posed.bone.id)
            drawCanvasBone(screen(posed.headX, posed.headY), screen(posed.tailX, posed.tailY), colorOf(posed.bone.id),
                colors.windowBackground, lit = lit, tipLit = lit && active?.tip == true, strength = strength,
                kind = posed.bone.visualKind(), pinned = posed.bone.id in spec.ikTargets)
        }
    }
    if (composited && gpu != null && gpuViewId.isNotEmpty()) {
        CompositedCanvas(
            modifier = Modifier.fillMaxSize(),
            gpu = gpu,
            viewId = gpuViewId,
            enabled = true,
            origin = placementOriginState,
            order = 4,
            clear = false,
            layer = gpuLayer,
            liveVersion = liveVersion,
            onDraw = drawLayer,
        )
    } else {
        Canvas(Modifier.fillMaxSize(), onDraw = drawLayer)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BoxScope.CanvasOverlaySkeletonEditLayer(
    editor: CanvasEditor,
    skeleton: io.github.psd2live.document.SkeletonSpec,
    viewportFor: (IntSize) -> CanvasViewport,
    colors: io.github.psd2live.ui.theme.ToolColors,
    gpu: io.github.psd2live.render.WindowGpu?,
    gpuViewId: String,
    gpuLayer: String?,
    composited: Boolean,
    placementOriginState: State<Offset>,
    liveVersion: () -> Long,
    observeFallback: () -> Unit,
    focus: () -> Unit,
) {
    val placementOrigin by placementOriginState
    val preview = editor.state.previewModel
    // Keep workspace history untouched while the latest in-progress gesture is evaluated.
    LaunchedEffect(editor, preview, editor.skeletonGestureActive) {
        if (preview == null || !editor.skeletonGestureActive) return@LaunchedEffect
        val pipeline = io.github.psd2live.core.PSD2LivePipeline()
        pipeline.deferRuntimeBundles = true
        pipeline.reuseModifierInputs(preview, shareOwner = false)
        try {
            for (spec in editor.skeletonGestureSpecChannel) {
                if (spec == null || spec == editor.committedSkeleton) continue
                val config = preview.config.copy(rigEdits = preview.config.rigEdits.copy(skeleton = spec).withSkeletonNode())
                val puppet = runInterruptible(Dispatchers.Default) { pipeline.rebuildPreview(preview, config).rig.puppet }
                if (editor.gestureSpec != null) editor.gesturePuppet = puppet
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            editor.viewModel.setErrorMessage(failure.message)
        } finally {
            pipeline.modifierBuildOwner.close()
        }
    }
    val pose = editor.state.parameterValues
    val neutralGeometryMemo = remember { SkeletonEditGeometryMemo() }
    val weightMapMemo = remember { SkeletonEditWeightMapMemo() }
    val meshOutlines = remember(preview?.rig?.puppet) {
        preview?.rig?.puppet?.drawables?.mapNotNull { d -> d.mesh?.let { d.id.raw to outlineEdges(it.indices) } }?.toMap().orEmpty()
    }
    val subTool = editor.skeletonEditSubTool
    val live = remember(subTool) { SkeletonEditLiveState() }
    fun activeSkeleton(): io.github.psd2live.document.SkeletonSpec = editor.skeletonDraft ?: skeleton
    fun liveViewport(): CanvasViewport = viewportFor(live.viewSize)
    fun boneColor(spec: io.github.psd2live.document.SkeletonSpec, id: String): Color = SkeletonPalette.color(spec, id)
    fun screen(vp: CanvasViewport, x: Float, y: Float): Offset = Offset(vp.x(x).toFloat(), (vp.offsetY + y * vp.scale).toFloat())
    fun screenBones(vp: CanvasViewport, spec: io.github.psd2live.document.SkeletonSpec) =
        spec.bones.map { ScreenBone(it.id, screen(vp, it.headX, it.headY), screen(vp, it.tailX, it.tailY)) }
    fun hitJoint(vp: CanvasViewport, pos: Offset): Pair<String, BoneEnd>? =
        BoneHitTest.joint(screenBones(vp, activeSkeleton()), pos, BoneHitTest.JOINT_RADIUS)?.let { (id, end) -> id to if (end == BoneJoint.HEAD) BoneEnd.HEAD else BoneEnd.TAIL }
    fun hitBoneBody(vp: CanvasViewport, pos: Offset): String? = BoneHitTest.body(screenBones(vp, activeSkeleton()), pos, reachRatio = 0.12f)
    // The selected bone's limits and blend band are handles on the canvas rather than fields in a panel.
    fun handleBone(spec: io.github.psd2live.document.SkeletonSpec): SkeletonBone? = spec.bone(editor.selectedBoneId ?: "")
        ?.takeIf { editor.skeletonEditSubTool == SkeletonEditSubTool.EDIT && !it.role.anchor }
    /** The blend band's axis on screen, its shown half width and its largest, all in canvas pixels; null when the bone has no band. */
    fun blendBand(vp: CanvasViewport, spec: io.github.psd2live.document.SkeletonSpec, bone: SkeletonBone): Triple<Offset, Float, Float>? {
        val (shown, limit) = BoneHandles.blendRange(spec, bone) ?: return null
        val parent = BoneHandles.blendParent(spec, bone)
        val axis = (if (parent != null) BoneHandles.axis(screen(vp, parent.headX, parent.headY), screen(vp, parent.tailX, parent.tailY))
            else BoneHandles.axis(screen(vp, bone.headX, bone.headY), screen(vp, bone.tailX, bone.tailY))) ?: return null
        return Triple(axis, shown, limit)
    }
    fun handlePoints(vp: CanvasViewport, spec: io.github.psd2live.document.SkeletonSpec): List<Pair<BoneHandle, Offset>> {
        val bone = handleBone(spec) ?: return emptyList()
        val head = screen(vp, bone.headX, bone.headY)
        val tail = screen(vp, bone.tailX, bone.tailY)
        val radius = BoneHandles.fanRadius((tail - head).getDistance())
        return buildList {
            add(BoneHandle.MIN_ANGLE to BoneHandles.limitPoint(head, tail, bone.direction, bone.minAngle, radius))
            add(BoneHandle.MAX_ANGLE to BoneHandles.limitPoint(head, tail, bone.direction, bone.maxAngle, radius))
            blendBand(vp, spec, bone)?.let { (axis, shown, _) -> add(BoneHandle.BLEND to head + axis * (shown * vp.scale.toFloat())) }
        }
    }
    fun axisScreenX(vp: CanvasViewport, spec: io.github.psd2live.document.SkeletonSpec): Float =
        vp.x(spec.symmetryAxisX ?: (editor.model.canvasWidth / 2f)).toFloat()
    fun hitHandle(vp: CanvasViewport, pos: Offset): BoneHandle? =
        handlePoints(vp, activeSkeleton()).lastOrNull { (_, p) -> (p - pos).getDistance() <= BoneHandles.GRAB_RADIUS }?.first
    fun dragHandle(vp: CanvasViewport, handle: BoneHandle, pos: Offset) {
        val spec = activeSkeleton()
        if (handle == BoneHandle.AXIS) { editor.setBoneSymmetryAxis(vp.canvasX(pos.x)); return }
        val bone = handleBone(spec) ?: return
        val head = screen(vp, bone.headX, bone.headY)
        val tail = screen(vp, bone.tailX, bone.tailY)
        when (handle) {
            BoneHandle.MIN_ANGLE -> editor.setBoneLimits(BoneHandles.limitFrom(head, tail, bone.direction, pos, max = false), bone.maxAngle)
            BoneHandle.MAX_ANGLE -> editor.setBoneLimits(bone.minAngle, BoneHandles.limitFrom(head, tail, bone.direction, pos, max = true))
            else -> blendBand(vp, spec, bone)?.let { (axis, _, limit) -> editor.setBoneBlendWidth(BoneHandles.blendFrom(head, axis, pos, vp.scale.toFloat(), limit)) }
        }
    }
    fun clearCreation() { live.creationHead = null; live.creationTail = null; live.creationParent = null }
    fun finishCreation(vp: CanvasViewport) {
        val head = live.creationHead
        val tail = live.creationTail
        if (head != null && tail != null && (tail - head).getDistance() >= 4f) {
            editor.createBone(vp.canvasX(head.x), vp.canvasY(head.y),
                vp.canvasX(tail.x), vp.canvasY(tail.y), live.creationParent)
        }
        clearCreation()
    }
    Box(
        Modifier.fillMaxSize()
            .onSizeChanged { live.viewSize = it }
            .onPointerEvent(PointerEventType.Move) {
                if (subTool == SkeletonEditSubTool.WEIGHTS) {
                    val pos = it.changes.first().position
                    if (live.weightPointer != pos) {
                        live.weightPointer = pos
                        editor.notifyOverlayDraw()
                    }
                }
            }
            .onPointerEvent(PointerEventType.Exit) {
                if (live.weightPointer != null) {
                    live.weightPointer = null
                    editor.notifyOverlayDraw()
                }
            }
            .onPointerEvent(PointerEventType.Press) { event ->
                live.pressPosition = event.changes.first().position
                live.additiveSelection = event.keyboardModifiers.isShiftPressed
            }
            .pointerInput(editor, subTool) {
                detectDragGestures(
                    onDragStart = { pos ->
                        val vp = liveViewport()
                        val spec = activeSkeleton()
                        editor.beginSkeletonGesture()
                        when (subTool) {
                            SkeletonEditSubTool.WEIGHTS -> {
                                live.moveBefore = editor.skeletonDraft
                                editor.pickSkeletonDrawable(live.pressPosition, vp)?.let(editor::selectSkeletonWeightDrawable)
                                live.weightStrokeActive = editor.prepareSkeletonWeightStroke()
                                if (live.weightStrokeActive && live.additiveSelection) live.moveBefore = editor.skeletonDraft
                                else if (live.weightStrokeActive) editor.paintSkeletonWeights(live.pressPosition, vp)
                            }
                            SkeletonEditSubTool.BIND -> { live.boxStart = live.pressPosition; live.boxEnd = pos }
                            SkeletonEditSubTool.EDIT -> {
                                live.draggedHandle = hitHandle(vp, live.pressPosition)
                                if (live.draggedHandle == null) live.draggedJoint = hitJoint(vp, live.pressPosition)
                                if (live.draggedHandle == null && live.draggedJoint == null) {
                                    val id = hitBoneBody(vp, live.pressPosition)
                                    if (id == null && kotlin.math.abs(live.pressPosition.x - axisScreenX(vp, spec)) <= 6f) {
                                        live.draggedHandle = BoneHandle.AXIS
                                    } else if (id != null) {
                                        if (id !in editor.selectedBoneIds) editor.selectBone(id, live.additiveSelection)
                                        live.moveBefore = editor.skeletonDraft
                                        live.movingBones = true
                                    } else { live.boxStart = live.pressPosition; live.boxEnd = pos }
                                }
                            }
                            SkeletonEditSubTool.NEW_BONE -> { live.creationHead = live.pressPosition; live.creationTail = pos }
                            SkeletonEditSubTool.EXTRUDE -> {
                                val selected = spec.bone(editor.selectedBoneId ?: "")
                                val id = selected?.takeIf { (screen(vp, it.tailX, it.tailY) - pos).getDistance() <= 14f }?.id
                                    ?: hitJoint(vp, pos)?.first ?: hitBoneBody(vp, pos) ?: selected?.id
                                spec.bone(id ?: "")?.let { parent ->
                                    editor.selectBone(parent.id)
                                    live.creationParent = parent.id
                                    live.creationHead = screen(vp, parent.tailX, parent.tailY)
                                    live.creationTail = pos
                                }
                            }
                        }
                        editor.notifyOverlayDraw()
                    },
                    onDragEnd = {
                        val vp = liveViewport()
                        val spec = activeSkeleton()
                        live.boxStart?.let { start -> live.boxEnd?.let { end ->
                            if (subTool == SkeletonEditSubTool.BIND) {
                                val left = minOf(start.x, end.x); val right = maxOf(start.x, end.x)
                                val top = minOf(start.y, end.y); val bottom = maxOf(start.y, end.y)
                                val neutralGeometry = neutralGeometryMemo.evaluate(preview, pose, editor.gesturePuppet)
                                // Only what the canvas shows: a hidden mesh in the box would be bound unseen.
                                val visible = editor.state.effectiveVisibleLayerIds
                                val hits = neutralGeometry?.worldPositions.orEmpty().filterKeys { id ->
                                    preview?.rig?.layerIdByDrawableId?.get(id.raw).let { it == null || it in visible }
                                }.filter { (_, positions) ->
                                    val xs = positions.indices.filter { it % 2 == 0 }.map { vp.x(positions[it]).toFloat() }
                                    val ys = positions.indices.filter { it % 2 == 1 }.map { vp.yFromWorld(positions[it]).toFloat() }
                                    xs.isNotEmpty() && xs.min() <= right && xs.max() >= left && ys.min() <= bottom && ys.max() >= top
                                }.keys.mapTo(linkedSetOf()) { it.raw }
                                editor.selectSkeletonBindingDrawables(hits, live.additiveSelection)
                            } else editor.selectBones(spec.bonesInBox(vp.canvasX(start.x), vp.canvasY(start.y),
                                vp.canvasX(end.x), vp.canvasY(end.y)), live.additiveSelection)
                        } }
                        live.draggedJoint = null; live.draggedHandle = null; live.movingBones = false; live.weightStrokeActive = false; live.moveBefore = null; live.boxStart = null; live.boxEnd = null; finishCreation(vp)
                        editor.endSkeletonGesture(true)
                        editor.notifyOverlayDraw()
                    },
                    onDragCancel = {
                        editor.endSkeletonGesture(false)
                        live.draggedJoint = null; live.draggedHandle = null; live.movingBones = false; live.weightStrokeActive = false; live.moveBefore = null; live.boxStart = null; live.boxEnd = null; clearCreation()
                        editor.notifyOverlayDraw()
                    },
                ) { change, amount ->
                    val vp = liveViewport()
                    if (subTool == SkeletonEditSubTool.WEIGHTS) {
                        live.weightPointer = change.position
                        if (live.weightStrokeActive && live.additiveSelection) {
                            live.moveBefore?.let { editor.gradientSkeletonWeights(live.pressPosition, change.position, vp, it) }
                        } else if (live.weightStrokeActive) {
                            val spacing = (editor.skeletonWeightRadius * vp.scale.toFloat() * 0.25f).coerceAtLeast(1f)
                            val steps = kotlin.math.ceil(amount.getDistance() / spacing).toInt().coerceIn(1, 64)
                            for (step in 1..steps) editor.paintSkeletonWeights(change.position - amount * (1f - step.toFloat() / steps), vp)
                        }
                        editor.notifyOverlayDraw()
                        change.consume()
                    } else if (live.draggedHandle != null) {
                        dragHandle(vp, live.draggedHandle!!, change.position)
                        change.consume()
                    } else if (live.creationHead != null) {
                        live.creationTail = change.position
                        editor.notifyOverlayDraw()
                        change.consume()
                    } else if (live.movingBones) {
                        editor.transformSelectedBones(dx = (amount.x / vp.scale).toFloat(), dy = (amount.y / vp.scale).toFloat())
                        change.consume()
                    } else if (live.boxStart != null) {
                        live.boxEnd = change.position
                        editor.notifyOverlayDraw()
                        change.consume()
                    } else live.draggedJoint?.let { (id, end) ->
                        editor.moveBoneJoint(id, end, vp.canvasX(change.position.x), vp.canvasY(change.position.y))
                        change.consume()
                    }
                }
            }
            .pointerInput(editor, subTool) {
                detectTapGestures { pos ->
                    val vp = liveViewport()
                    val spec = activeSkeleton()
                    if (subTool == SkeletonEditSubTool.NEW_BONE) return@detectTapGestures
                    if (subTool == SkeletonEditSubTool.WEIGHTS) {
                        editor.pickSkeletonDrawable(pos, vp)?.let(editor::selectSkeletonWeightDrawable)
                        editor.beginSkeletonGesture()
                        if (editor.prepareSkeletonWeightStroke()) editor.paintSkeletonWeights(pos, vp)
                        editor.endSkeletonGesture(true)
                        return@detectTapGestures
                    }
                    if (subTool == SkeletonEditSubTool.BIND) {
                        editor.pickSkeletonDrawable(pos, vp)?.let(editor::toggleSkeletonBindingDrawable)
                        return@detectTapGestures
                    }
                    val joint = hitJoint(vp, pos)
                    if (joint != null) {
                        editor.selectBone(joint.first, live.additiveSelection)
                    } else {
                        val body = hitBoneBody(vp, pos)
                        if (body != null) {
                            editor.selectBone(body, live.additiveSelection)
                        } else if (subTool == SkeletonEditSubTool.EXTRUDE) {
                            spec.bone(editor.selectedBoneId ?: "")?.let { parent ->
                                live.creationParent = parent.id
                                live.creationHead = screen(vp, parent.tailX, parent.tailY)
                                live.creationTail = pos
                                finishCreation(vp)
                            }
                        } else {
                            editor.pickSkeletonDrawable(pos, vp)?.let(editor::bindDrawableToSelectedBone)
                        }
                    }
                }
            }
    ) {
        CompositedCanvas(
            modifier = Modifier.fillMaxSize(),
            gpu = gpu,
            viewId = if (gpuViewId.isNotEmpty()) "$gpuViewId/skeleton-edit" else "",
            enabled = composited && gpu != null && gpuViewId.isNotEmpty(),
            origin = placementOriginState,
            order = 4,
            clear = false,
            layer = gpuLayer,
            liveVersion = liveVersion,
        ) {
            if (!composited) observeFallback()
            placementOriginState.value.x
            val vp = viewportFor(IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)))
            val spec = activeSkeleton()
            val neutralGeometry = neutralGeometryMemo.evaluate(preview, pose, editor.gesturePuppet)
            val weightMap = if (subTool == SkeletonEditSubTool.WEIGHTS) {
                weightMapMemo.capture(spec, preview?.rig?.puppet, editor.skeletonWeightDrawableId, editor)
            } else null
            val drawables = preview?.rig?.puppet?.drawables?.associateBy { it.id.raw }.orEmpty()
            // 1. Every bound mesh tinted in its bone's color - the tree lists it in the same color - so what
            //    each bone will move reads at a glance. The selected bone's meshes stand out. Only the mesh's
            //    outline is stroked: the inner triangle edges would put the mesh wires back over the art.
            for (bone in spec.bones) {
                if (bone.role.anchor) continue
                val color = boneColor(spec, bone.id)
                val isSelected = bone.id in editor.selectedBoneIds
                for (drawableId in bone.drawableIds) {
                    val mesh = drawables[drawableId]?.mesh ?: continue
                    val positions = neutralGeometry?.worldPositions?.get(DrawableId(drawableId)) ?: continue
                    val shape = Path()
                    for (i in mesh.indices.indices step 3) {
                        if (i + 2 >= mesh.indices.size) break
                        val a = mesh.indices[i] * 2; val b = mesh.indices[i + 1] * 2; val c = mesh.indices[i + 2] * 2
                        if (maxOf(a, b, c) + 1 >= positions.size) continue
                        shape.moveTo(vp.x(positions[a]).toFloat(), vp.yFromWorld(positions[a + 1]).toFloat())
                        shape.lineTo(vp.x(positions[b]).toFloat(), vp.yFromWorld(positions[b + 1]).toFloat())
                        shape.lineTo(vp.x(positions[c]).toFloat(), vp.yFromWorld(positions[c + 1]).toFloat())
                        shape.close()
                    }
                    drawPath(shape, color.copy(alpha = if (isSelected) 0.70f else 0.32f))
                    val outline = Path()
                    for (edge in meshOutlines[drawableId].orEmpty()) {
                        val a = edge.endpointLow * 2; val b = edge.endpointHigh * 2
                        if (maxOf(a, b) + 1 >= positions.size) continue
                        outline.moveTo(vp.x(positions[a]).toFloat(), vp.yFromWorld(positions[a + 1]).toFloat())
                        outline.lineTo(vp.x(positions[b]).toFloat(), vp.yFromWorld(positions[b + 1]).toFloat())
                    }
                    drawPath(outline, color.copy(alpha = if (isSelected) 1f else 0.70f), style = Stroke(width = if (isSelected) 1.8f else 1.1f))
                }
            }

            // 2. The bones themselves, the selected one on top.
            if (subTool == SkeletonEditSubTool.WEIGHTS && weightMap != null) {
                // Weights read as Simulate's do: the weight colours on the shared point, the brush ringed alike.
                for (v in weightMap.weights.indices) {
                    val value = (weightMap.weights[v][editor.selectedBoneId] ?: 0f).coerceIn(0f, 1f)
                    val p = screen(vp, weightMap.positions[v * 2], weightMap.positions[v * 2 + 1])
                    drawCircle(MeshLook.Halo, MeshLook.POINT + MeshLook.HALO_RIM, p)
                    drawCircle(weightHeatColor(value), MeshLook.POINT, p)
                }
                live.weightPointer?.let { p ->
                    val r = editor.skeletonWeightRadius * vp.scale.toFloat()
                    drawCircle(Color.Black.copy(alpha = 0.7f), r, p, style = Stroke(3f))
                    drawCircle(Color.White, r, p, style = Stroke(1.2f))
                }
            }
            if (subTool == SkeletonEditSubTool.BIND) for (id in editor.pendingSkeletonDrawableIds) {
                val positions = neutralGeometry?.worldPositions?.get(DrawableId(id)) ?: continue
                for (edge in meshOutlines[id].orEmpty()) {
                    val a = edge.endpointLow * 2; val b = edge.endpointHigh * 2
                    if (maxOf(a, b) + 1 >= positions.size) continue
                    drawLine(colors.accent, Offset(vp.x(positions[a]).toFloat(), vp.yFromWorld(positions[a + 1]).toFloat()),
                        Offset(vp.x(positions[b]).toFloat(), vp.yFromWorld(positions[b + 1]).toFloat()), strokeWidth = 3f)
                }
            }
            val halo = colors.windowBackground
            if (subTool != SkeletonEditSubTool.WEIGHTS && subTool != SkeletonEditSubTool.BIND) {
                spec.bone(editor.selectedBoneId ?: "")?.takeIf { !it.role.anchor }?.let { effector ->
                    val limbIds = SkeletonRig.limbBones(spec).mapTo(HashSet()) { it.id }
                    val chain = SkeletonRig.ikChain(spec, effector, limbIds).asReversed()
                    drawIkGuide(chain.map { screen(vp, it.headX, it.headY) } + screen(vp, effector.tailX, effector.tailY), IkGuideColor, effector.ik.bendDirection)
                }
            }
            for (bone in spec.bones.sortedBy { it.id in editor.selectedBoneIds }) {
                drawCanvasBone(screen(vp, bone.headX, bone.headY), screen(vp, bone.tailX, bone.tailY), boneColor(spec, bone.id), halo,
                    lit = bone.id in editor.selectedBoneIds, kind = bone.visualKind(), pinned = bone.id in spec.ikTargets)
            }
            if (subTool == SkeletonEditSubTool.EDIT) {
                val axisX = axisScreenX(vp, spec)
                drawLine(colors.textMuted.copy(alpha = if (live.draggedHandle == BoneHandle.AXIS) 0.9f else 0.35f), Offset(axisX, 0f), Offset(axisX, size.height),
                    strokeWidth = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f)))
            }
            handleBone(spec)?.let { bone ->
                val head = screen(vp, bone.headX, bone.headY)
                val tail = screen(vp, bone.tailX, bone.tailY)
                val radius = BoneHandles.fanRadius((tail - head).getDistance())
                val points = handlePoints(vp, spec).toMap()
                val low = points[BoneHandle.MIN_ANGLE]
                val high = points[BoneHandle.MAX_ANGLE]
                if (low != null && high != null) {
                    // The fan the limb may sweep through its rest pose, between the two limit handles.
                    val rest = Math.toDegrees(kotlin.math.atan2((tail.y - head.y).toDouble(), (tail.x - head.x).toDouble())).toFloat()
                    val turns = listOf(bone.minAngle * bone.direction, bone.maxAngle * bone.direction)
                    val start = rest + turns.min()
                    val sweep = turns.max() - turns.min()
                    if (sweep > 0.01f) {
                        drawArc(colors.accent.copy(alpha = 0.14f), start, sweep, useCenter = true, topLeft = head - Offset(radius, radius), size = Size(radius * 2, radius * 2))
                        drawArc(colors.accent.copy(alpha = 0.7f), start, sweep, useCenter = false, topLeft = head - Offset(radius, radius), size = Size(radius * 2, radius * 2), style = Stroke(1.2f))
                    }
                    drawLine(colors.accent.copy(alpha = 0.5f), head, low, strokeWidth = 1f)
                    drawLine(colors.accent.copy(alpha = 0.5f), head, high, strokeWidth = 1f)
                }
                blendBand(vp, spec, bone)?.let { (axis, shown, _) ->
                    val half = shown * vp.scale.toFloat()
                    val across = Offset(-axis.y, axis.x) * 7f
                    for (sign in listOf(-1f, 1f)) {
                        val p = head + axis * (half * sign)
                        drawLine(colors.warning.copy(alpha = 0.8f), p - across, p + across, strokeWidth = 1.5f)
                    }
                    drawLine(colors.warning.copy(alpha = 0.35f), head - axis * half, head + axis * half, strokeWidth = 1f)
                }
                for ((handle, p) in points) {
                    val tint = if (handle == BoneHandle.BLEND) colors.warning else colors.accent
                    drawCircle(halo, 6.5f, p)
                    drawCircle(if (live.draggedHandle == handle) Color.White else tint, 5f, p)
                }
            }
            live.creationHead?.let { head -> live.creationTail?.let { tail ->
                drawCanvasBone(head, tail, colors.accent, halo, lit = true)
            } }
            live.boxStart?.let { start -> live.boxEnd?.let { end ->
                val bounds = Rect(start, end)
                val origin = Offset(minOf(start.x, end.x), minOf(start.y, end.y))
                val boxSize = Size(kotlin.math.abs(bounds.width), kotlin.math.abs(bounds.height))
                drawRect(colors.accent.copy(alpha = 0.12f), origin, boxSize)
                drawRect(colors.accent, origin, boxSize, style = Stroke(1f))
            } }
        }
    }
}
