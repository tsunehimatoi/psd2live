package io.github.psd2live.document

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.document.interior.NativeInteriorEffect
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.psd2live.document.settings.MotionPresetSettings

/**
 * A durable, replayable edit to one parameter. The complete desired value is stored instead of a
 * sequence of UI gestures, so rebuilding meshes or the generated base rig cannot silently lose it.
 */
data class RigParameterEdit(
	val id: String,
	val name: String,
	val min: Float,
	val max: Float,
	val default: Float,
	val kind: ParameterKind = ParameterKind.NORMAL,
	val repeat: Boolean = false,
	/** True when this parameter did not exist in the generated base rig at creation time. */
	val created: Boolean = false,
) {
	init {
		require(id.isNotBlank() && id.none(Char::isISOControl)) { "Parameter ID must not be blank or contain control characters" }
		require(name.isNotBlank() && name.none(Char::isISOControl)) { "Parameter name must not be blank or contain control characters" }
		require(min.isFinite() && max.isFinite() && default.isFinite()) { "Parameter range values must be finite" }
		require(min < max) { "Parameter minimum must be less than maximum" }
		require(default in min..max) { "Parameter default must be within its range" }
	}

}

enum class RigTargetKind {
	ART_MESH,
	WARP_DEFORMER,
	ROTATION_DEFORMER,
	PART,
	GLUE;

	companion object {
		fun fromString(raw: String): RigTargetKind = when (raw.trim().lowercase()) {
			"art_mesh", "artmesh", "drawable", "mesh" -> ART_MESH
			"warp_deformer", "warp", "warpdeformer" -> WARP_DEFORMER
			"rotation_deformer", "rotation", "rotationdeformer" -> ROTATION_DEFORMER
			"part" -> PART
			"glue" -> GLUE
			else -> throw IllegalArgumentException("Unknown target kind: $raw")
		}
	}
}

data class RigTargetRef(
	val kind: RigTargetKind,
	val id: String,
	val secondaryId: String? = null,
	val glueId: String? = null,
) {
	init {
		require(id.isNotBlank()) { "Target ID must not be blank" }
		if (kind == RigTargetKind.GLUE) {
			require(!secondaryId.isNullOrBlank()) { "Glue target requires secondaryId (meshB)" }
		}
	}

}

data class RigKeyformGeometryEdit(
	val controlPoints: List<Float>? = null,
	val originX: Float? = null,
	val originY: Float? = null,
	val angle: Float? = null,
	val scale: Float? = null,
	val positionDeltas: List<Float>? = null,
) {
	init {
		controlPoints?.forEach { require(it.isFinite()) { "Control point values must be finite" } }
		positionDeltas?.forEach { require(it.isFinite()) { "Position delta values must be finite" } }
		originX?.let { require(it.isFinite()) { "originX must be finite" } }
		originY?.let { require(it.isFinite()) { "originY must be finite" } }
		angle?.let { require(it.isFinite()) { "angle must be finite" } }
		scale?.let { require(it.isFinite()) { "scale must be finite" } }
	}
}

typealias RigKeyformChannelsEdit = KeyformChannelsEdit

data class RigKeyformSetEdit(
	val target: RigTargetRef,
	val coordinate: Map<String, Float>,
	val geometry: RigKeyformGeometryEdit? = null,
	val channels: RigKeyformChannelsEdit? = null,
) {
	init {
		require(coordinate.isNotEmpty()) { "Keyform coordinate must not be empty" }
		require(coordinate.keys.all { it.isNotBlank() }) { "Parameter IDs in coordinate must not be blank" }
		require(coordinate.values.all { it.isFinite() }) { "Coordinate values must be finite" }
		require(geometry != null || channels != null) { "Keyform set edit must specify geometry or channels" }
	}
}

data class RigKeyformDeleteEdit(
	val target: RigTargetRef,
	val parameterId: String,
	val keyValue: Float? = null,
	val channel: String? = null,
) {
	init {
		require(parameterId.isNotBlank()) { "Parameter ID must not be blank" }
		require(keyValue == null || keyValue.isFinite()) { "Key value must be finite" }
	}
}

data class RigKeyformCopyEdit(
	val sourceTarget: RigTargetRef,
	val sourceCoordinate: Map<String, Float>,
	val destinationTarget: RigTargetRef = sourceTarget,
	val destinationCoordinate: Map<String, Float>,
	val channels: List<String>? = null,
) {
	init {
		require(sourceCoordinate.isNotEmpty() && destinationCoordinate.isNotEmpty()) {
			"Source and destination coordinates must not be empty"
		}
	}
}

data class RigEditOverlay(
	/** Null means no skeleton has been authored yet; [SkeletonSpec.Disabled] is an explicit opt-out. */
	val skeleton: SkeletonSpec? = null,
	/** The user's physics groups; one with a generated group's ID replaces it. */
	val physicsEdits: List<RigPhysicsEdit> = emptyList(),
	/** Generated and user physics groups turned off; the hair and eye presets use their own settings. */
	val disabledPhysicsIds: Set<String> = emptySet(),
	/**
	 * Evaluation order of physics groups by ID; Cubism runs groups in order and a later group reads an
	 * earlier one's outputs within a step. Groups not listed keep their catalog place after the listed ones.
	 */
	val physicsOrder: List<String> = emptyList(),
	/**
	 * The project's one frame rate: the preview, the parameters it reports and physics all step at it, and
	 * the model declares it (physics3.json `Fps`, CMO3 physics FPS). [UNLIMITED_FPS] follows the display and
	 * declares none, so a runtime steps physics with its own frames.
	 */
	val physicsFps: Int = DEFAULT_PHYSICS_FPS,
	/** Regenerating sways. */
	val swingEdits: List<RigSwingEdit> = emptyList(),
	/** Authored motions and overrides of the generated ones; they do not touch the rig. */
	val motionClips: List<MotionClip> = emptyList(),
	/** Exact materialized clips paired with the editable record from which subsequent edits are measured. */
	val motionSources: Map<String, JsonObject> = emptyMap(),
	/** How the user tuned each generated motion, by name, and which ones they deleted. */
	val motionPresets: Map<String, MotionPresetSettings> = emptyMap(),
	/** Simulated bodies; they read the rebuilt rig and, once baked, write back through their own generator. */
	val simEdits: List<io.github.psd2live.algorithms.simulation.RigSimEdit> = emptyList(),
	val interiorEffects: List<NativeInteriorEffect> = emptyList(),
	/** The hit areas the user set up, in test order; they do not touch the rig. Empty leaves the runtime its automatic ones. */
	val hitAreas: List<RigHitArea> = emptyList(),
	/** The model's expressions; null until first edited, when the model has the standard ones ([ModelExpressions]). */
	val expressions: List<ModelExpression>? = null,
	/** The part groups of which one shows at a time; like the motions and expressions, they do not touch the rig. */
	val pose: ModelPose? = null,
	/** Explicit ordered modifier preset instances. */
	val modifierStack: JsonObject? = null,
	/** Sparse per-mesh touch policy overrides (`0=PASSTHROUGH`, `1=INTERACTIVE`, `2=OCCLUDER`). */
	val touchPolicies: Map<String, Int> = emptyMap(),
	/** ArtMeshes enabled as zero-tunneling 2D CCD cloth colliders (`MCOL` chunk). */
	val meshColliders: List<RigMeshCollider> = emptyList(),
	/** Embedded dynamic surfaces (phone/monitor video/UI screens, `SURF` chunk). */
	val dynamicSurfaces: List<RigDynamicSurface> = emptyList(),
	/** Authored dual-mode C/GLSL expression script & state machines (`GRPH` chunk). */
	val logicGraph: RigLogicGraphEdit? = null,
	/** Standalone 2.5D collision capsules and spheres (`COLL` v2 chunk). */
	val colliders: List<RigCollider> = emptyList(),
	/** Meta-Rig Landmarks anchored in canvas rest space so modifiers evaluate purely from IR + Landmarks. */
	val landmarks: io.github.psd2live.format.model.MetaRigLandmarks? = null,
	/** Three-way-merged user overrides of legacy generator keyforms (swings, simulations, interiors). */
	val generatorOverrides: List<JsonObject> = emptyList(),
) {
	init {
		modifierStack?.let { RigModifierHooks.validator?.invoke(it) }
		RigHitAreaSpec.problem(hitAreas)?.let { throw IllegalArgumentException(it) }
		expressions?.let(ModelSidecarSpecs::validated)
		require(colliders.map { it.id }.distinct().size == colliders.size) { "Duplicate collider IDs" }
		require(dynamicSurfaces.map { it.id }.distinct().size == dynamicSurfaces.size) { "Duplicate dynamic surface IDs" }
		require(motionClips.map { it.id }.distinct().size == motionClips.size) { "Duplicate motion IDs" }
		require(motionClips.mapNotNull { it.builtin?.lowercase() }.let { it.distinct().size == it.size }) { "A generated motion has one override" }
		require(physicsEdits.map { it.id }.distinct().size == physicsEdits.size) { "Duplicate physics IDs" }
		require(validFps(physicsFps)) { "FPS must be $UNLIMITED_FPS (unlimited) or within $PHYSICS_FPS_RANGE" }
		require(swingEdits.map { it.id }.distinct().size == swingEdits.size) { "Duplicate swing IDs" }
		require(simEdits.map { it.id }.distinct().size == simEdits.size) { "Duplicate simulation IDs" }
		require(simEdits.flatMap { it.outputParameters }.let { it.distinct().size == it.size }) { "Each simulation needs its own parameters" }
		require(swingEdits.flatMap { it.parameterIds }.let { it.distinct().size == it.size }) { "Each swing needs its own parameters" }
	}

	/** Materialize the implicit skin once at document creation or load, never inside a stack prefix. */
	fun withSkeletonNode(): RigEditOverlay {
		val json = modifierStack ?: return this
		val spec = skeleton ?: return this
		val sync = RigModifierHooks.skeletonSync ?: return this
		val next = sync(json, spec)
		return if (next === json) this else copy(modifierStack = next)
	}

	companion object {
		/** Internal structure-record metadata for user-retained parameter panel edits. */
		internal const val PANEL_AFTER_GENERATION = "panel_after_generation"
		/** Cubism Editor's default physics rate. */
		const val DEFAULT_PHYSICS_FPS = 60
		// Before [Empty], which checks against it while the companion initializes.
		val PHYSICS_FPS_RANGE = 1..240
		/** No fixed rate: physics steps with each rendered frame. */
		const val UNLIMITED_FPS = 0
		/** The rates the preview toolbar offers. */
		val FPS_CHOICES = listOf(30, 60, 90, 120, UNLIMITED_FPS)
		fun validFps(fps: Int) = fps == UNLIMITED_FPS || fps in PHYSICS_FPS_RANGE
		val Empty = RigEditOverlay()
	}
}
