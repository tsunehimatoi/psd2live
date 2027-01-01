package io.github.psd2live.core

import io.github.psd2live.core.recipe.of
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.*
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.ParameterLink
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper

object StandardParameters {
	val ANGLE_X = ParameterId("ParamAngleX")
	val ANGLE_Y = ParameterId("ParamAngleY")
	val ANGLE_Z = ParameterId("ParamAngleZ")
	val BODY_X = ParameterId("ParamBodyAngleX")
	val BODY_Y = ParameterId("ParamBodyAngleY")
	val BODY_Z = ParameterId("ParamBodyAngleZ")
	val BODY_LEAN = ParameterId("ParamBodyLean")
	val PROPORTION = ParameterId("ParamProportion")
	val EYE_L_OPEN = ParameterId("ParamEyeLOpen")
	val EYE_R_OPEN = ParameterId("ParamEyeROpen")
	val EYE_BALL_X = ParameterId("ParamEyeBallX")
	val EYE_BALL_Y = ParameterId("ParamEyeBallY")
	val EYE_BALL_FORM = ParameterId("ParamEyeBallForm")
	val BROW_L_Y = ParameterId("ParamBrowLY")
	val BROW_R_Y = ParameterId("ParamBrowRY")
	val MOUTH_FORM = ParameterId("ParamMouthForm")
	val MOUTH_OPEN = ParameterId("ParamMouthOpenY")
	val BREATH = ParameterId("ParamBreath")
	val HAIR_FRONT = ParameterId("ParamHairFront")
	val HAIR_BACK = ParameterId("ParamHairBack")

	val all: List<Parameter>
		get() = listOf(
			Parameter(ANGLE_X, tr("model.parameter.angleX"), -30f, 30f, 0f),
			Parameter(ANGLE_Y, tr("model.parameter.angleY"), -20f, 20f, 0f),
			Parameter(ANGLE_Z, tr("model.parameter.angleZ"), -30f, 30f, 0f),
			Parameter(BODY_X, tr("model.parameter.bodyX"), -10f, 10f, 0f),
			Parameter(BODY_Y, tr("model.parameter.bodyY"), -10f, 10f, 0f),
			Parameter(BODY_Z, tr("model.parameter.bodyZ"), -10f, 10f, 0f),
			Parameter(BODY_LEAN, tr("model.parameter.bodyLean"), -10f, 10f, 0f),
			Parameter(PROPORTION, tr("model.parameter.proportion"), -10f, 10f, 0f),
			Parameter(EYE_L_OPEN, tr("model.parameter.eyeLOpen"), 0f, 1f, 1f),
			Parameter(EYE_R_OPEN, tr("model.parameter.eyeROpen"), 0f, 1f, 1f),
			Parameter(EYE_BALL_X, tr("model.parameter.eyeBallX"), -1f, 1f, 0f),
			Parameter(EYE_BALL_Y, tr("model.parameter.eyeBallY"), -1f, 1f, 0f),
			Parameter(EYE_BALL_FORM, tr("model.parameter.eyeBallForm"), -1f, 1f, 0f),
			Parameter(BROW_L_Y, tr("model.parameter.browLY"), -1f, 1f, 0f),
			Parameter(BROW_R_Y, tr("model.parameter.browRY"), -1f, 1f, 0f),
			Parameter(MOUTH_FORM, tr("model.parameter.mouthForm"), -1f, 1f, 0f),
			Parameter(MOUTH_OPEN, tr("model.parameter.mouthOpen"), 0f, 1f, 0f),
			Parameter(BREATH, tr("model.parameter.breath"), 0f, 1f, 0f),
			Parameter(HAIR_FRONT, tr("model.parameter.hairFront"), -1f, 1f, 0f),
			Parameter(HAIR_BACK, tr("model.parameter.hairBack"), -1f, 1f, 0f),
		)

	fun tree(custom: List<ParameterId> = emptyList(), modules: List<ParameterId> = emptyList(),
	                  available: Set<ParameterId>? = null): List<ParameterNode> {
		val moduleGroups = io.github.psd2live.document.settings.RigModules.modules.flatMap { it.defines }.associate { ParameterId(it.id) to it.group }
		fun group(id: String, name: String, parameters: List<ParameterId>) = ParameterNode.Group(
			ParameterGroupId(id), name, true, (parameters + modules.filter { moduleGroups[it] == id })
				.distinct().filter { available == null || it in available }.map { ParameterNode.Param(it) },
		)
		val base = listOf(
			group("ParamGroupFace", tr("model.group.face"), listOf(ANGLE_X, ANGLE_Y, ANGLE_Z)),
			group("ParamGroupEyes", tr("model.group.eyes"), listOf(EYE_L_OPEN, EYE_R_OPEN, EYE_BALL_X, EYE_BALL_Y, EYE_BALL_FORM)),
			group("ParamGroupBrows", tr("model.group.brows"), listOf(BROW_L_Y, BROW_R_Y)),
			group("ParamGroupMouth", tr("model.group.mouth"), listOf(MOUTH_FORM, MOUTH_OPEN)),
			group("ParamGroupBody", tr("model.group.body"), listOf(BODY_X, BODY_Y, BODY_Z, BODY_LEAN, PROPORTION, BREATH)),
			group("ParamGroupPhysics", tr("model.group.physics"), listOf(HAIR_FRONT, HAIR_BACK) +
				modules.filter { (it.raw.startsWith("ParamHair") || it.raw.startsWith("ParamCloth") || it.raw.startsWith("ParamPart")) &&
					it != HAIR_FRONT && it != HAIR_BACK }),
		).filter { available == null || it.children.isNotEmpty() }
		val customGroup = group("ParamGroupCustom", tr("model.group.custom"), custom)
		return if (custom.isNotEmpty() && (available == null || customGroup.children.isNotEmpty())) {
			base + customGroup
		} else {
			base
		}
	}

	fun links(ids: Set<ParameterId>): List<ParameterLink> = listOf(
		ParameterLink(ANGLE_X, ANGLE_Y),
		ParameterLink(BODY_X, BODY_Y),
		ParameterLink(EYE_BALL_X, EYE_BALL_Y),
		ParameterLink(ParameterId(io.github.psd2live.core.fit.EyeModules.EYE_BALL_L_X), ParameterId(io.github.psd2live.core.fit.EyeModules.EYE_BALL_L_Y)),
		ParameterLink(ParameterId(io.github.psd2live.core.fit.EyeModules.EYE_BALL_R_X), ParameterId(io.github.psd2live.core.fit.EyeModules.EYE_BALL_R_Y)),
	).filter { it.horizontal in ids && it.vertical in ids }
}

data class BuiltRig(
	val puppet: PuppetModel,
	val pageByDrawableId: Map<String, Int>,
	val sourceBoundsByDrawableId: Map<String, Bounds>,
	/** The source layer whose texture each mesh shows. */
	val layerIdByDrawableId: Map<String, String>,
	val faceCenterX: Float,
	val faceCenterY: Float,
	val faceRadiusX: Float,
	val faceRadiusY: Float,
	val warnings: List<String>,
	val initialHeadAngleZ: Float = 0f,
	/**
	 * The generator's output before [UvBinding] and the skeleton: texture coordinates are layer offsets
	 * and the atlas has no placements, so it - and a content hash of it - does not change when the same
	 * art is packed differently. Null for a rig that was not generated (an imported model).
	 */
	val unbound: PuppetModel? = null,
	/** What the document's generated overrides could not apply as recorded, from the last replay. */
	val overrideIssues: List<GeneratedOverrideIssue> = emptyList(),
	/** Journal entries before a version 2 split that the last replay skipped because they address only what it supersedes. */
	val supersededEntryNotes: List<SupersededEntryNote> = emptyList(),
	/** Split parts the skeleton skinned with this base rig, which their journal records place (see [PrimitiveSkins]). */
	val primitiveSkins: PrimitiveSkins = PrimitiveSkins.None,
	/**
	 * The brows and eye parts the bangs cover, as the generated base found them ([SeeThroughLayers.candidates]); null
	 * when not known - an imported model, or an authored rig stored before they were recorded as they are now.
	 */
	val seeThrough: List<SeeThroughLayers.Candidate>? = null,
	/**
	 * The copies over the bangs and in their windows the finished rig holds, copy id to original id ([withSeeThrough]):
	 * a brow's or eye line's copy to the feature, a window's copy to its bang.
	 */
	val seeThroughCopies: Map<String, String> = emptyMap(),
	/** The candidates the finished rig made nothing of although asked to, and why. */
	val seeThroughNotes: List<SeeThroughLayers.Note> = emptyList(),
	/**
	 * The bangs the finished rig opens a window in for the eyes, bang id to the eye parts clipping it inverted
	 * ([SeeThroughLayers.apply]): masks of the finished rig alone, never the document's.
	 */
	val seeThroughWindows: Map<String, List<String>> = emptyMap(),
    /** Independent source pixels materialized with an applied modifier. Tile metadata lives in the puppet. */
    val modifierRasterAssets: List<io.github.psd2live.format.model.TileArt> = emptyList(),
    val authoredVirtualBones: List<io.github.psd2live.format.model.Deformer.Rotation> = emptyList(),
    val authoredRestPose: Map<String, Float> = emptyMap(),
    val authoredParameterRoles: List<io.github.psd2live.format.model.ParameterRole> = emptyList(),
    /** Derived modifier sidecars and contributions; the document stores instances, never this result. */
    val modifierOutput: io.github.psd2live.format.model.RigIR? = null,
    val modifierReport: kotlinx.serialization.json.JsonObject? = null,
    /** Native chain inventory for adapters that must keep the public identity independent of temporary numbering. */
    val generatedChains: List<io.github.psd2live.core.fit.HairChain> = emptyList(),
    val skeletonInput: SkeletonBindingInput? = null,
    /** Runtime-only vertex index pairs (u0, v0, ...) of interior structure lines (material creases & medial spines) per drawable. */
    val structureEdgesByDrawableId: Map<String, IntArray> = emptyMap(),
    /** Runtime-only vertex index pairs (u0, v0, ...) of multi-layer edge-band rings and connecting links per drawable. */
    val edgeBandEdgesByDrawableId: Map<String, IntArray> = emptyMap(),
) {
    val skeletonBinding: ResolvedSkeletonBinding? by lazy { skeletonInput?.resolve(puppet, modifierOutput?.advanced?.virtualBones?.map { io.github.psd2live.rig.model.RigIrMapper.rotationFromIr(it) }) }
	/** The source layer whose art [drawableId] shows: its own, or for a copy over the bangs its original's. */
	fun layerOf(drawableId: String): String? =
		layerIdByDrawableId[drawableId] ?: seeThroughCopies[drawableId]?.let(layerIdByDrawableId::get)

	/** Each layer's own primary mesh, excluding secondary pasted copies that share a source layer. */
	val ownLayerIdByDrawableId: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
		val seen = HashSet<String>(layerIdByDrawableId.size * 2)
		var hasDuplicate = false
		for (value in layerIdByDrawableId.values) {
			if (!seen.add(value)) {
				hasDuplicate = true
				break
			}
		}
		if (!hasDuplicate) {
			layerIdByDrawableId
		} else {
			seen.clear()
			layerIdByDrawableId.filterValues { seen.add(it) }
		}
	}

	fun resolvedPuppet(): PuppetModel = puppet

	fun resolvedPuppet(records: List<kotlinx.serialization.json.JsonObject>?): PuppetModel = puppet
}

data class MeshData(
	val mesh: DrawableMesh,
	/** Source points expressed in the coordinate system of their parent frame. */
	val rigPositions: FloatArray,
	/** Vertex-index pairs of true interior structure edges (material creases & medial spines). */
	val structureEdges: IntArray = IntArray(0),
	/** Vertex-index pairs of multi-layer edge-band rows and connecting links (DOUBLE / TRIPLE). */
	val edgeBandEdges: IntArray = IntArray(0),
)
