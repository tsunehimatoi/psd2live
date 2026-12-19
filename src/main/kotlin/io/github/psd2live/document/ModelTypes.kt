package io.github.psd2live.document

import io.github.psd2live.algorithms.binding.MouthCurve as AlgoMouthCurve
import io.github.psd2live.algorithms.binding.MouthCurvePoint as AlgoMouthCurvePoint

enum class SemanticTag(val canonicalName: String, val group: LayerGroup) {
	BACK_HAIR("back hair", LayerGroup.HEAD),
	FRONT_HAIR("front hair", LayerGroup.HEAD),
	HEADWEAR("headwear", LayerGroup.HEAD),
	FACE("face", LayerGroup.HEAD),
	FACE_DETAIL("facedetail", LayerGroup.HEAD),
	IRIDES("irides", LayerGroup.HEAD),
	EYEBROW("eyebrow", LayerGroup.HEAD),
	EYEWHITE("eyewhite", LayerGroup.HEAD),
	EYELASH("eyelash", LayerGroup.HEAD),
	EYE_CLOSE("eye_close", LayerGroup.HEAD),
	EYEWEAR("eyewear", LayerGroup.HEAD),
	EARS("ears", LayerGroup.HEAD),
	EARWEAR("earwear", LayerGroup.HEAD),
	NOSE("nose", LayerGroup.HEAD),
	MOUTH("mouth", LayerGroup.HEAD),
	MOUTH_OPEN("mouth_open", LayerGroup.HEAD),
	MOUTH_CLOSE("mouth_close", LayerGroup.HEAD),
	TOOTH_T("tooth-t", LayerGroup.HEAD),
	TOOTH_B("tooth-b", LayerGroup.HEAD),
	TONGUE("tongue", LayerGroup.HEAD),
	NECK("neck", LayerGroup.BODY),
	NECKWEAR("neckwear", LayerGroup.BODY),
	TOPWEAR("topwear", LayerGroup.BODY),
	HANDWEAR("handwear", LayerGroup.BODY),
	BOTTOMWEAR("bottomwear", LayerGroup.BODY),
	LEGWEAR("legwear", LayerGroup.BODY),
	FOOTWEAR("footwear", LayerGroup.BODY),
	TAIL("tail", LayerGroup.EXTRA),
	WINGS("wings", LayerGroup.EXTRA),
	OBJECTS("objects", LayerGroup.EXTRA),
	UNKNOWN("unknown", LayerGroup.UNKNOWN),
}

enum class LayerGroup { HEAD, BODY, EXTRA, UNKNOWN }

typealias Side = io.github.psd2live.algorithms.binding.Side

enum class LayerType { PRESET, TOGGLE, SWITCH }

enum class PartRole(val word: String, val tags: Set<SemanticTag>) {
	HIGHLIGHT("highlight", setOf(SemanticTag.IRIDES, SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR, SemanticTag.FACE_DETAIL, SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	PUPIL("pupil", setOf(SemanticTag.IRIDES)),
	LOWER("lower", setOf(SemanticTag.EYELASH)),
	LID("lid", setOf(SemanticTag.EYELASH)),
	SHADOW("shadow", setOf(SemanticTag.EYELASH, SemanticTag.FACE_DETAIL, SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR, SemanticTag.NECK,
		SemanticTag.TOPWEAR, SemanticTag.BOTTOMWEAR, SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	/** A mouth's upper lip with the skin about it, its colour and gloss painted in: it rides the upper lip whole. */
	UPPER_LIP("upperlip", setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	/** The lower lip with the skin about it. */
	LOWER_LIP("lowerlip", setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	/** Separate neutral seam, excluded from the open cavity and drawing-swap binding. */
	CLOSED_LINE("closedline", setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	/** The upper lip's edge line, drawn apart from the lip. */
	UPPER_LINE("upperline", setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	/** The lower lip's edge line. */
	LOWER_LINE("lowerline", setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)),
	BLUSH("blush", setOf(SemanticTag.FACE_DETAIL)),
	SIDE("side", setOf(SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR)),
	AHOGE("ahoge", setOf(SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR)),
	TAIL("ponytail", setOf(SemanticTag.BACK_HAIR)),
	BRAID("braid", setOf(SemanticTag.FRONT_HAIR, SemanticTag.BACK_HAIR)),
	ANIMAL("animal", setOf(SemanticTag.HEADWEAR, SemanticTag.EARS)),
	RIBBON("ribbon", setOf(SemanticTag.HEADWEAR, SemanticTag.NECKWEAR, SemanticTag.TOPWEAR, SemanticTag.BOTTOMWEAR, SemanticTag.BACK_HAIR)),
	PENDANT("pendant", setOf(SemanticTag.HEADWEAR, SemanticTag.EARWEAR, SemanticTag.NECKWEAR, SemanticTag.TOPWEAR, SemanticTag.BOTTOMWEAR)),
	RIGID("rigid", setOf(SemanticTag.HEADWEAR, SemanticTag.NECKWEAR, SemanticTag.TOPWEAR, SemanticTag.BOTTOMWEAR, SemanticTag.HANDWEAR)),
	REAR_HEADWEAR("rear-headwear", setOf(SemanticTag.HEADWEAR)),
	SLEEVE("sleeve", setOf(SemanticTag.TOPWEAR, SemanticTag.HANDWEAR)),
	SKIRT("skirt", setOf(SemanticTag.BOTTOMWEAR, SemanticTag.TOPWEAR)),
	EYE_DETAIL("eye-detail", setOf(SemanticTag.EYELASH)),
	BROW_DETAIL("brow-detail", setOf(SemanticTag.EYEBROW)),
	PLAIN("", SemanticTag.entries.toSet());

	/** Whether this role can refine a layer of [tag]. */
	fun fits(tag: SemanticTag): Boolean = tag in tags

	companion object {
		/** The roles that are tag words, every one but [PLAIN]. */
		val worded: List<PartRole> = entries.filter { it != PLAIN }
		private val byWord = worded.associateBy { it.word }

		fun ofWord(word: String): PartRole? = byWord[word]
	}
}

typealias Bounds = io.github.psd2live.algorithms.binding.Bounds

typealias EyePartOverride = io.github.psd2live.algorithms.binding.EyePartOverride
typealias MouthCurvePoint = AlgoMouthCurvePoint
typealias MouthCurve = AlgoMouthCurve

internal object SeeThroughDefaults {
	const val DEFAULT_OPACITY = 0.5f
	val OPACITY_RANGE = 0f..1f
}

internal object PhysicsGroupIds {
	const val FRONT_HAIR_ID = "PhysicsHairFront"
	const val BACK_HAIR_ID = "PhysicsHairBack"
	const val EYE_JELLY_ID = "PhysicsEyeJelly"
	const val EYE_L_BOUNCE_ID = "PhysicsEyeLBounce"
	const val EYE_R_BOUNCE_ID = "PhysicsEyeRBounce"
	const val MOUTH_SPRING_ID = "PhysicsMouthSpring"
	val presetIds = listOf(BACK_HAIR_ID, FRONT_HAIR_ID, EYE_JELLY_ID)
}

/** UI and command range of [MeshSettings.wrap], in mesh units. */
internal val MeshWrapRange = 0f..64f

enum class MeshFillAlgorithm { GRADED_POISSON, ADAPTIVE_QUADTREE, SIMPLE_TRIANGLES, TRIANGLE_FRACTAL, CONTOUR_PAVING }
enum class MeshEdgeMode { SINGLE, DOUBLE, TRIPLE }

/** What the lengths in [MeshSettings] are measured in. */
enum class MeshUnits {
	/** Source pixels, as projects saved before mesh units: detail and cost grow with the document's resolution. */
	PIXELS,
	/**
	 * Pixels of a document [MeshResolution.REFERENCE_SIDE] long: the same settings give the same mesh at any
	 * resolution, and larger documents are meshed from a reduced raster.
	 */
	DOCUMENT,
}

/** What a layer's mesh outline is traced from ([MeshResolution.input]). */
enum class MeshTrace {
	/**
	 * The layer resampled to one pixel per canvas unit, traced at the mesh unit, as projects saved before the
	 * texture trace: a raster denser than its canvas rectangle is averaged down first, so a stroke thinner than a
	 * canvas unit can fade below the alpha threshold and fall outside the mesh.
	 */
	CANVAS,
	/**
	 * The layer's own pixels, their alpha reduced by maximum (so nothing painted is lost) to a working
	 * resolution up to [MeshResolution.MAX_DETAIL] times finer than a mesh unit: the outline follows the drawn
	 * edge while vertex spacing and every tolerance stay in mesh units.
	 */
	TEXTURE,
}

/**
 * [edgeRatio]: first interior spacing over the contour spacing, so the fill never repeats the contour row.
 * [gradation]: spacing growth per pixel of depth, up to the interior density.
 */
@kotlinx.serialization.Serializable
data class PoissonFillParameters(val edgeRatio: Float = 2f, val gradation: Float = 1f, val jitter: Float = 0.45f)

/** [angle]: lattice orientation in degrees. */
@kotlinx.serialization.Serializable
data class LatticeFillParameters(val edgeRatio: Float = 2f, val gradation: Float = 1f, val angle: Float = 0f)

/** [maxRows]: contour-parallel rows before the center switches to a graded lattice. */
@kotlinx.serialization.Serializable
data class PavingFillParameters(val edgeRatio: Float = 2f, val gradation: Float = 1f, val maxRows: Int = 12)

/**
 * Fine-grained controls for the unified streamline mesher:
 * - [creaseSensitivity]: material crease detector gain (0 disables texture creases, 1 is balanced default, 2.5 is ultra-sensitive).
 * - [sharpAngle]: contour corner retention threshold in degrees (smaller preserves softer bends, larger smooths notches).
 * - [edgeBandStepRatio]: multi-layer edge-band station spacing over [MeshSettings.edgeWidth] (DOUBLE/TRIPLE).
 * - [maxInteriorVertices]: upper cap on generated interior vertices per island.
 */
@kotlinx.serialization.Serializable
data class StreamlineParameters(
	val creaseSensitivity: Float = 1f,
	val sharpAngle: Float = 72f,
	val edgeBandStepRatio: Float = 1.45f,
	val maxInteriorVertices: Int = 2000,
)

/** UI ranges of the fill parameters; the generator clamps to the same ranges. */
object MeshFillRanges {
	val edgeRatio = 0.5f..4f
	val gradation = 0.25f..4f
	val jitter = 0f..1f
	val angle = 0f..90f
	val maxRows = 0..24
	val creaseSensitivity = 0f..2.5f
	val sharpAngle = 15f..120f
	val edgeBandStepRatio = 0.5f..3.5f
	val maxInteriorVertices = 100..4000
}

/** Per-algorithm controls; each algorithm reads only its own group, so switching keeps every group. */
@kotlinx.serialization.Serializable
data class MeshFillParameters(
	val poisson: PoissonFillParameters = PoissonFillParameters(),
	val quadtree: LatticeFillParameters = LatticeFillParameters(),
	val fractal: LatticeFillParameters = LatticeFillParameters(gradation = 2f),
	val paving: PavingFillParameters = PavingFillParameters(),
	val streamline: StreamlineParameters = StreamlineParameters(),
)

data class MeshSettings(
	val outerMargin: Float = 1.0f,
	val edgeMode: MeshEdgeMode = MeshEdgeMode.SINGLE,
	val edgeWidth: Float = 10.0f,
	val maxEdgeDistance: Float = 6.0f,
	val interiorDensity: Float = 40.0f,
	val fillAlgorithm: MeshFillAlgorithm = MeshFillAlgorithm.GRADED_POISSON,
	val suppressBoundaryDiagonals: Boolean = false,
	val fillParameters: MeshFillParameters = MeshFillParameters(),
	/**
	 * Gaps and notches narrower than this many mesh units are wrapped into the outline ([MeshWrap]): fine
	 * protrusions such as lashes or strand tips share one envelope instead of an outline each. 0 traces the
	 * drawn edge as is.
	 */
	val wrap: Float = 0f,
	/**
	 * Per-layer override for [PipelineConfig.meshAlphaCoverage]: when non-null, covers every pixel with any alpha
	 * (true) or only those above [PipelineConfig.alphaThreshold] (false); null inherits the project setting.
	 */
	val alphaCoverage: Boolean? = null,
	/**
	 * Per-layer override for [PipelineConfig.alphaThreshold] (0..255): pixels with alpha strictly above this count as
	 * part of the mesh silhouette when alpha coverage is off; null inherits the project setting.
	 */
	val alphaThreshold: Int? = null,
)

/** [PipelineConfig.drawOrderStep] for a new document. */
const val DRAW_ORDER_STEP = 10

/** [PipelineConfig.drawOrderStep] of a document saved before the setting existed. */
const val LEGACY_DRAW_ORDER_STEP = 1

data class PipelineConfig(
	val atlasSize: Int = 4096,
	val texturePadding: Int = 2,
	val meshSpacing: Int = 40,
	val meshOuterMargin: Float = 1.0f,
	val meshEdgeMode: MeshEdgeMode = MeshEdgeMode.SINGLE,
	val meshEdgeWidth: Float = 10.0f,
	val meshMaxEdgeDistance: Float = 6.0f,
	val meshInteriorDensity: Float = 40.0f,
	val meshFillAlgorithm: MeshFillAlgorithm = MeshFillAlgorithm.GRADED_POISSON,
	val meshSuppressBoundaryDiagonals: Boolean = false,
	val meshFillParameters: MeshFillParameters = MeshFillParameters(),
	val meshOverrides: Map<String, MeshSettings> = emptyMap(),
	/** The unit of every mesh length above and of [meshOverrides]. */
	val meshUnits: MeshUnits = MeshUnits.DOCUMENT,
	/** What mesh outlines are traced from; projects saved before it trace the canvas view. */
	val meshTrace: MeshTrace = MeshTrace.TEXTURE,
	/**
	 * Whether generated meshes cover every pixel with any alpha, not only those above [alphaThreshold], so soft edges
	 * are never clipped. Off by default; projects saved before it keep their meshes.
	 */
	val meshAlphaCoverage: Boolean = false,
	/** [MeshSettings.wrap] of every layer without an override; projects saved before it wrap nothing. */
	val meshWrap: Float = 0f,
	val alphaThreshold: Int = 8,
	val headTurnStrength: Float = 1f,
	val bodyStrength: Float = 1f,
	/** How far the body parameters move the body at their full values (see [RigTuning]). */
	val rigTuning: RigTuning = RigTuning(),
	/**
	 * How the rig is built area by area: each area's base and the modules switched off or adjusted
	 * ([RigModules]). A new project is modern; one saved before the registry reads as
	 * legacy and generates as it did.
	 */
	val recipe: RigRecipe = RigRecipe.Modern,
	val meshOnly: Boolean = false,
	val generateDeformers: Boolean = true,
	val featureDisplacementEnabled: Boolean = false,
	val mouthOutlineEnabled: Boolean = true,
	val mouthShape: String = "smile",
    val mouthCurve: MouthCurve = MouthCurve.preset("smile"),
    val mouthColor: Int? = null,
    val mouthThickness: Float = 1.5f,
	/**
	 * Copy the eyebrows over the bangs, half seen through the hair ([SeeThroughLayers]). A document saved before the
	 * setting copies nothing.
	 */
	val seeThroughBrows: Boolean = true,
	/**
	 * Show every part of the eyes through the bangs as well - whites, irides and highlights, lashes, closed-eye lines
	 * ([SeeThroughLayers]). A document saved before the setting, or by 3.6.5 when it named only the eye lines and was
	 * off by default, keeps what it saved.
	 */
	val seeThroughEyes: Boolean = true,
	/** The opacity of the copies over the bangs. */
	val seeThroughOpacity: Float = SeeThroughDefaults.DEFAULT_OPACITY,
	val exportMotions: Boolean = true,
	/** The basic motions (idle, blink, nod, shake) as a group: off, the model has none of them. */
	val motionBasic: Boolean = true,
	val motionIdle: Boolean = true,
	val motionBlink: Boolean = true,
	val motionNod: Boolean = true,
	val motionShake: Boolean = true,
	/**
	 * The skeleton presets as a group: off, the model has none of them. On, each is exported when the skeleton
	 * can play it and it is not switched off ([MotionPresetSettings.disabled]).
	 */
	val motionSkeleton: Boolean = true,
	val generatePhysics: Boolean = true,
	val physicsFrontHair: Boolean = true,
	val physicsBackHair: Boolean = true,
	val physicsEyeJelly: Boolean = true,
	/** The hair model preset simulates this hair: the legacy sway warp, parameter and pendulum are not built. */
	val hairSimulationFront: Boolean = false,
	val hairSimulationBack: Boolean = false,
	val exportCmo3: Boolean = true,
	val exportMoc3: Boolean = true,
	val exportJson: Boolean = true,
	val exportCan3: Boolean = true,
	/**
	 * Cubism SDK / model-target version written into MOC3 and CMO3.
	 * Defaults to Cubism 5.0 to match the generated-rig baseline.
	 */
	val runtimeTarget: RuntimeTarget = RuntimeTarget.Cubism50,
	/**
	 * MOC3 bake options. Defaults follow the official editor's export dialog (hidden / guide
	 * objects dropped).
	 */
	val exportHiddenParts: Boolean = false,
	val exportHiddenDrawables: Boolean = false,
	val exportGuideImageParts: Boolean = false,
	val exportIncludePhysics: Boolean = true,
	val exportIncludeUserData: Boolean = true,
	val exportIncludeDisplayInfo: Boolean = true,
	/** Bake scale override; null resolves from the model (recorded scale, else canvas width). */
	val exportPixelsPerUnit: Float? = null,
	/** Manual UI corrections, keyed by the stable source/virtual-layer id. */
	val layerOverrides: Map<String, LayerClassificationOverride> = emptyMap(),
	/** Photoshop-style layer-eye overrides; omitted entries retain their PSD visibility. */
	val layerVisibility: Map<String, Boolean> = emptyMap(),
	/** Layers deleted by the user, excluded from atlas packing and rigging. */
	val deletedLayerIds: Set<String> = emptySet(),
	/** Editable workspaces may have no artwork or visible pixels. */
	val allowEmptyArt: Boolean = false,
	/** Layers with editable meshes whose semantic rig has not been generated yet. */
	val rigPendingLayerIds: Set<String> = emptySet(),
	/** An empty Layout workspace also has no automatic rig until generation is requested. */
	val deferRig: Boolean = false,
	/** Manual parent deformer overrides (layerId or deformerId -> parentDeformerId or null for root). */
	val parentOverrides: Map<String, String?> = emptyMap(),
	/** Manual draw order overrides (layerId or drawableId -> drawOrder within 0..1000). */
	val drawOrderOverrides: Map<String, Float> = emptyMap(),
	/**
	 * The gap between neighbouring generated layers' draw orders, as a rigger leaves one in Cubism so that a mesh
	 * can later go between two without renumbering the rest. A document saved before the setting keeps 1, the
	 * consecutive numbering its overrides and keyed orders were authored against.
	 */
	val drawOrderStep: Int = DRAW_ORDER_STEP,
	/** Durable Agent/editor changes replayed over every generated base rig and retained on export. */
	val rigEdits: RigEditOverlay = RigEditOverlay.Empty,
	/** Optional immutable generation input; textures still come from the current source artwork. */
	val generationSource: io.github.psd2live.document.art.SourceArt? = null,
	val meshSource: io.github.psd2live.document.art.SourceArt? = null,
	/** The stored atlas budget (`atlas` setting); null keeps [atlasSize] and [texturePadding] with the default page count. */
	val atlasBudget: AtlasBudget? = null,
	/** Per-layer texture density, lock and pin by source layer ID ([AtlasLayout]). */
	val textureOverrides: Map<String, TextureOverride> = emptyMap(),
	/** The stored atlas layout (`atlasArrangement` setting); null arranges the atlas automatically on every build. */
	val atlasArrangement: AtlasArrangement? = null,
	/** Reference layers pinned to parameter keyforms (`layerId -> list of {paramId -> value}`), captured only for `reference_pins/1` plugins. */
	val referencePins: Map<String, List<Map<String, Float>>> = emptyMap(),
) {
	/** The budget the atlas is packed within: [atlasBudget], else the legacy page size and padding with the default page count. */
	fun effectiveAtlasBudget(): AtlasBudget = atlasBudget ?: AtlasBudget(atlasSize.coerceAtLeast(1), AtlasBudget.DEFAULT_MAX_PAGES, texturePadding.coerceAtLeast(0))

	/** Effective alpha coverage for [layerId]: per-layer override when set, otherwise [meshAlphaCoverage]. */
	fun alphaCoverageFor(layerId: String): Boolean = meshOverrides[layerId]?.alphaCoverage ?: meshAlphaCoverage

	/** Effective alpha threshold (0..255) for [layerId]: per-layer override when set, otherwise [alphaThreshold]. */
	fun alphaThresholdFor(layerId: String): Int = meshOverrides[layerId]?.alphaThreshold ?: alphaThreshold
}

data class LayerClassificationOverride(
	val type: LayerType = LayerType.PRESET,
	val tag: SemanticTag = SemanticTag.UNKNOWN,
	val side: Side = Side.NONE,
	val parameter: String = "",
	val switchId: Int = 0,
	/**
	 * The layer's [PartRole] as the user set it: null leaves it to the analysis ([PartRoles]), [PartRole.PLAIN] says it
	 * has none.
	 */
	val role: PartRole? = null,
) {
	constructor(tag: SemanticTag, side: Side) : this(
		type = LayerType.PRESET,
		tag = tag,
		side = side,
		parameter = "",
		switchId = 0,
	)

	/** Written into revision identities: an override without a role reads as it did before roles existed. */
	override fun toString(): String = "LayerClassificationOverride(type=$type, tag=$tag, side=$side, parameter=$parameter, switchId=$switchId" +
		(role?.let { ", role=$it" } ?: "") + ")"

	/** Factories over semantic tags live beside [LayerTags]. */
	companion object
}
