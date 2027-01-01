/** Compatibility typealiases and forwarding helpers bridging rig.model callers to rig.eval and format.eval. */
package io.github.psd2live.rig.model

import io.github.psd2live.format.eval.canvasToParentSpaceFor as irCanvasToParentSpaceFor
import io.github.psd2live.format.eval.meshesAtRestOnCanvas as irMeshesAtRestOnCanvas
import io.github.psd2live.format.eval.restMeshesToCanvasSpace as irRestMeshesToCanvasSpace
import io.github.psd2live.rig.eval.CpuDeformationEvaluator
import io.github.psd2live.rig.eval.DeformPathMetrics
import io.github.psd2live.rig.eval.DeformedGeometry
import io.github.psd2live.rig.eval.DeformerWorld
import io.github.psd2live.rig.eval.DrawableSpaceMapping
import io.github.psd2live.rig.eval.MeshBlendState
import io.github.psd2live.rig.eval.PartRenderState
import io.github.psd2live.rig.eval.RenderPlanComposite
import io.github.psd2live.rig.eval.RenderPlanDrawable
import io.github.psd2live.rig.eval.RenderPlanNode
import io.github.psd2live.rig.eval.RotationBlendDeltas
import io.github.psd2live.rig.eval.buildDeformerWorlds
import io.github.psd2live.rig.eval.compositeReference
import io.github.psd2live.rig.eval.drawableSpaceMapping
import io.github.psd2live.rig.eval.meshBlendState
import io.github.psd2live.rig.eval.packedAlphaModeOf
import io.github.psd2live.rig.eval.packedColorModeOf
import io.github.psd2live.rig.eval.renderPlan
import io.github.psd2live.rig.eval.rotationBlendDeltas
import io.github.psd2live.rig.eval.warpBlendDeltas

typealias RigPartRenderState = PartRenderState
typealias RigDeformedGeometry = DeformedGeometry
typealias RigDeformationEvaluator = CpuDeformationEvaluator
typealias RigRenderPlanNode = RenderPlanNode
typealias RigRenderPlanDrawable = RenderPlanDrawable
typealias RigRenderPlanComposite = RenderPlanComposite
typealias RigMeshBlendState = MeshBlendState

fun renderPlanRig(
	root: RenderGroup,
	drawOrder: Map<DrawableId, Float>,
	partDrawOrders: Map<PartId, Float> = emptyMap(),
): List<RigRenderPlanNode> = renderPlan(root, drawOrder, partDrawOrders)

fun buildRigDeformerWorlds(
	deformers: List<Deformer>,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
	channelOverrides: Map<KeyableTarget, ChannelValue> = emptyMap(),
): Map<DeformerId, DeformerWorld> = buildDeformerWorlds(deformers, paramValue, defaultValue, channelOverrides)

fun drawableSpaceMappingRig(
	model: PuppetModel,
	parameters: Map<ParameterId, Float>,
	drawableId: DrawableId,
): DrawableSpaceMapping? = drawableSpaceMapping(model, parameters, drawableId)

fun deformPathCanvasScaleRig(model: PuppetModel, drawable: Drawable): Float =
	DeformPathMetrics.canvasScale(model, drawable)

fun restMeshesToCanvasSpaceRig(
	model: PuppetModel,
	initialPoseOverrides: Map<ParameterId, Float> = emptyMap(),
): PuppetModel = RigIrMapper.fromIr(
	irRestMeshesToCanvasSpace(RigIrMapper.toIr(model), RigIrMapper.poseToIr(initialPoseOverrides)),
)

/** Where the vertices of each mesh lie on the canvas at rest, by the raw id of its drawable. */
fun meshesAtRestOnCanvasRig(model: PuppetModel): Map<String, FloatArray> = irMeshesAtRestOnCanvas(RigIrMapper.toIr(model))

fun canvasToParentSpaceForRig(
	puppet: PuppetModel,
	initialPoseOverrides: Map<ParameterId, Float> = emptyMap(),
): (DrawableId, FloatArray) -> FloatArray? {
	val delegate = irCanvasToParentSpaceFor(RigIrMapper.toIr(puppet), RigIrMapper.poseToIr(initialPoseOverrides))
	return { id, points -> delegate(id.raw, points) }
}

fun meshBlendStateRig(
	drawable: Drawable,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): RigMeshBlendState? = meshBlendState(drawable, paramValue, defaultValue)

fun warpBlendDeltasRig(
	warp: Deformer.Warp,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): FloatArray? = warpBlendDeltas(warp, paramValue, defaultValue)

fun rotationBlendDeltasRig(
	rotation: Deformer.Rotation,
	paramValue: (ParameterId) -> Float,
	defaultValue: (ParameterId) -> Float,
): RotationBlendDeltas? = rotationBlendDeltas(rotation, paramValue, defaultValue)

fun packedColorModeRig(mode: BlendMode): Int = packedColorModeOf(mode)
fun packedAlphaModeRig(mode: AlphaBlendMode): Int = packedAlphaModeOf(mode)
fun compositeReferenceRig(src: FloatArray, dst: FloatArray, blend: BlendMode, alphaBlend: AlphaBlendMode): FloatArray =
	compositeReference(src, dst, blend, alphaBlend)
