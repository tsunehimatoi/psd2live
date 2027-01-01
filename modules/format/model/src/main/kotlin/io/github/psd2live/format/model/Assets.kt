/**
 * IR models for texture atlases, physics pendulums, animation clips, and editor authoring landmarks.
 */
package io.github.psd2live.format.model

/**
 * Texture pages and the tiles packed onto them.
 *
 * [pages] are the packed images exports write; [bindings] names the page each mesh samples there (a mesh
 * without a binding uses its own [Mesh.page]). A page's [TexturePage.png] may be empty when the rig is
 * described without pixels; exporters that write textures require it. [tilePages] are the page sizes the
 * tiles' placements refer to, which an editor may keep apart from the packed pages.
 */
public data class Textures(
	val pages: List<TexturePage> = emptyList(),
	val bindings: Map<String, Int> = emptyMap(),
	val tilePages: List<PageSize> = emptyList(),
	val tiles: List<TextureTile> = emptyList(),
	/** Whether stored mesh UVs address the pages (true) or the tiles' own rasters. */
	val uvsAddressPages: Boolean = true,
	val alphaThreshold: Int = 1,
	val extrude: Int = 2,
	/** Unpacked source pixels per tile, for formats that keep editable source layers. */
	val tileArt: List<TileArt> = emptyList(),
)

/** A tile's source pixels as straight RGBA, row by row. */
public data class TileArt(val tile: String, val width: Int, val height: Int, val rgba: Bytes)

public data class TexturePage(val width: Int, val height: Int, val png: Bytes = Bytes.Empty)

public data class PageSize(val width: Int, val height: Int)

/** Where a tile's art sits on a page: translation, scale and rotation in degrees. */
public data class TilePlacement(
	val page: Int, val x: Float, val y: Float, val scaleX: Float, val scaleY: Float, val rotation: Float,
)

public data class TextureTile(
	val id: String, val name: String, val width: Int, val height: Int,
	val placement: TilePlacement? = null,
	val source: SourceRef? = null,
	val pinned: Boolean = false,
	val replaces: String? = null,
)

public data class SourceRef(val source: String, val layer: String, val stableKey: Boolean)

/** A rig of pendulums driven by parameters and writing parameters. [fps] null means the runtime default. */
public data class Physics(
	val groups: List<PhysicsGroup> = emptyList(),
	val fps: Float? = null,
	val gravityX: Float = 0f,
	val gravityY: Float = -1f,
	val windX: Float = 0f,
	val windY: Float = 0f,
) {
	@Deprecated("Binary compatibility for plugins compiled against 2-field Physics", level = DeprecationLevel.HIDDEN)
	public constructor(
		groups: List<PhysicsGroup> = emptyList(),
		fps: Float? = null,
	) : this(
		groups = groups,
		fps = fps,
		gravityX = 0f,
		gravityY = -1f,
		windX = 0f,
		windY = 0f,
	)

	@Deprecated("Binary compatibility for plugins compiled against 2-field Physics", level = DeprecationLevel.HIDDEN)
	public fun copy(
		groups: List<PhysicsGroup> = this.groups,
		fps: Float? = this.fps,
	): Physics = copy(
		groups = groups,
		fps = fps,
		gravityX = this.gravityX,
		gravityY = this.gravityY,
		windX = this.windX,
		windY = this.windY,
	)
}

/**
 * X is sideways travel of the root (or of a vertex); ANGLE is tilt (or a segment's angle); Y is vertical travel,
 * Cubism's Y. New values go last: the ordinal is what runtime files store.
 */
public enum class PhysicsSource { X, ANGLE, Y }

public data class PhysicsInput(val parameter: String, val weight: Float, val source: PhysicsSource, val reflect: Boolean)

/** [vertex] is 1-based along the chain. */
public data class PhysicsOutput(
	val parameter: String, val vertex: Int, val scale: Float, val weight: Float, val source: PhysicsSource, val reflect: Boolean,
)

public data class PhysicsSegment(val length: Float, val mobility: Float, val delay: Float, val acceleration: Float)

public data class PhysicsNormalization(
	val positionMin: Float, val positionDefault: Float, val positionMax: Float,
	val angleMin: Float, val angleDefault: Float, val angleMax: Float,
)

public data class PhysicsGroup(
	val id: String, val name: String,
	val inputs: List<PhysicsInput>, val outputs: List<PhysicsOutput>,
	val segments: List<PhysicsSegment>, val normalization: PhysicsNormalization,
)

/**
 * A motion: keyframed parameter curves. [group] is the runtime motion group (Idle plays in a loop).
 * Fades are in seconds, or null for the runtime default.
 */
public data class Clip(
	val id: String, val name: String, val group: String, val file: String,
	val duration: Float, val fps: Float, val loop: Boolean,
	val fadeIn: Float? = null, val fadeOut: Float? = null,
	val curves: List<Curve>,
	/** Events the runtime reports as the clip passes them (Cubism's motion user data), in time order. */
	val events: List<ClipEvent> = emptyList(),
	/** Curves on what is not a parameter: part and rig opacity, and the blink and lip sync effects. */
	val targetCurves: List<TargetCurve> = emptyList(),
)

public data class ClipEvent(val time: Float, val value: String)

/**
 * A parameter curve: its first point, then segments each ending at a new point. [fadeIn] and [fadeOut] are the
 * curve's own fade times in seconds, null for the clip's.
 */
public data class Curve(
	val parameter: String, val startTime: Float, val startValue: Float, val segments: List<CurveSegment>,
	val fadeIn: Float? = null, val fadeOut: Float? = null,
)

/** What a clip curve drives besides parameters, as Cubism's motion curve targets. */
public sealed interface CurveTarget {
	/** A part's opacity, set outright. */
	public data class PartOpacity(val part: String) : CurveTarget
	/** The opacity of the whole rig. */
	public data object ModelOpacity : CurveTarget
	/** Multiplies the EyeBlink parameters while the clip plays. */
	public data object EyeBlink : CurveTarget
	/** Adds to the LipSync parameters while the clip plays. */
	public data object LipSync : CurveTarget
}

/** A curve on [target]: its first point and segments as a parameter curve's, with fades of its own (null for the clip's). */
public data class TargetCurve(
	val target: CurveTarget, val startTime: Float, val startValue: Float, val segments: List<CurveSegment>,
	val fadeIn: Float? = null, val fadeOut: Float? = null,
)

public sealed interface CurveSegment {
	public val time: Float
	public val value: Float

	public data class Linear(override val time: Float, override val value: Float) : CurveSegment
	/** Cubic Bezier with absolute (time, value) control points. */
	public data class Bezier(
		val c1Time: Float, val c1Value: Float, val c2Time: Float, val c2Value: Float,
		override val time: Float, override val value: Float,
	) : CurveSegment
	/** Holds the previous value until [time]. */
	public data class Stepped(override val time: Float, override val value: Float) : CurveSegment
	/** Jumps to [value] at the segment's start. */
	public data class InverseStepped(override val time: Float, override val value: Float) : CurveSegment
}

/**
 * Editor-side content that travels with the rig but that no runtime format plays: the artwork inventory,
 * deform paths, vertex weight groups, solidified anatomical landmarks, and the runtime the document was authored for.
 */
public data class Authoring(
	val runtime: String = "Cubism50",
	val rendersFromSourceLayers: Boolean = false,
	val sources: List<SourceFile> = emptyList(),
	val paths: List<DeformPath> = emptyList(),
	val vertexGroups: List<VertexGroup> = emptyList(),
	val landmarks: MetaRigLandmarks? = null,
) {
	@Deprecated("Binary compatibility for plugins compiled against 5-field Authoring", level = DeprecationLevel.HIDDEN)
	public constructor(
		runtime: String = "Cubism50",
		rendersFromSourceLayers: Boolean = false,
		sources: List<SourceFile> = emptyList(),
		paths: List<DeformPath> = emptyList(),
		vertexGroups: List<VertexGroup> = emptyList(),
	) : this(
		runtime = runtime,
		rendersFromSourceLayers = rendersFromSourceLayers,
		sources = sources,
		paths = paths,
		vertexGroups = vertexGroups,
		landmarks = null,
	)

	@Deprecated("Binary compatibility for plugins compiled against 5-field Authoring", level = DeprecationLevel.HIDDEN)
	public fun copy(
		runtime: String = this.runtime,
		rendersFromSourceLayers: Boolean = this.rendersFromSourceLayers,
		sources: List<SourceFile> = this.sources,
		paths: List<DeformPath> = this.paths,
		vertexGroups: List<VertexGroup> = this.vertexGroups,
	): Authoring = copy(
		runtime = runtime,
		rendersFromSourceLayers = rendersFromSourceLayers,
		sources = sources,
		paths = paths,
		vertexGroups = vertexGroups,
		landmarks = this.landmarks,
	)
}

/** Axis-aligned canvas-space rectangle (pixels, Y down) for solidified anatomical landmarks. */
public data class LandmarkRect(
	val left: Float,
	val top: Float,
	val right: Float,
	val bottom: Float,
) {
	public val width: Float get() = right - left
	public val height: Float get() = bottom - top
	public val centerX: Float get() = (left + right) * 0.5f
	public val centerY: Float get() = (top + bottom) * 0.5f
}

/** Solidified head-tilt coordinate alignment so modifiers project head-space features without raw PSD re-analysis. */
public data class HeadAlignmentLandmark(
	val originX: Float,
	val originY: Float,
	val cosAngle: Float,
	val sinAngle: Float,
	val initialAngleZ: Float,
) {
	public fun toAligned(x: Float, y: Float): Pair<Float, Float> {
		val dx = x - originX
		val dy = y - originY
		return (originX + cosAngle * dx + sinAngle * dy) to (originY - sinAngle * dx + cosAngle * dy)
	}

	public fun toCanvas(x: Float, y: Float): Pair<Float, Float> {
		val dx = x - originX
		val dy = y - originY
		return (originX + cosAngle * dx - sinAngle * dy) to (originY + sinAngle * dx + cosAngle * dy)
	}
}

/** Solidified per-side (`LEFT` or `RIGHT`) eye anatomical anchors in canvas space. */
public data class EyeLandmark(
	val side: String,
	val whiteBounds: LandmarkRect? = null,
	val lashBounds: LandmarkRect? = null,
	val irisBounds: LandmarkRect? = null,
	val centroidX: Float = 0f,
	val centroidY: Float = 0f,
	val centerline: Floats? = null,
)

/** Solidified mouth aperture bounds and lip vertical anchors in canvas space. */
public data class MouthLandmark(
	val apertureBounds: LandmarkRect,
	val upperLipY: Float,
	val lowerLipY: Float,
)

/** Solidified per-mesh semantic classification and rest-space bounding anchor keyed by stable [mesh] drawable ID. */
public data class MeshLandmark(
	val mesh: String,
	val layer: String? = null,
	val semanticTag: String = "UNKNOWN",
	val side: String = "NONE",
	val role: String? = null,
	val group: String? = null,
	val restBounds: LandmarkRect,
	val centroidX: Float,
	val centroidY: Float,
)

/**
 * First-class Meta-Rig Landmarks solidified into [RigIR.authoring] so binding and effect modifiers consume
 * `RigIR + MetaRigLandmarks` directly and compose cleanly with upstream manual mesh/landmark edits.
 */
public data class MetaRigLandmarks(
	val faceCenterX: Float,
	val faceCenterY: Float,
	val headBounds: LandmarkRect? = null,
	val headAlignment: HeadAlignmentLandmark? = null,
	val torsoBounds: LandmarkRect? = null,
	val legsBounds: LandmarkRect? = null,
	val standingY: Float? = null,
	val eyes: List<EyeLandmark> = emptyList(),
	val mouth: MouthLandmark? = null,
	val meshes: List<MeshLandmark> = emptyList(),
) {
	public fun meshById(id: String): MeshLandmark? = meshes.firstOrNull { it.mesh == id }
	public fun eyeBySide(side: String): EyeLandmark? = eyes.firstOrNull { it.side == side }
}

/** Convenience accessor for solidified Meta-Rig Landmarks carried on [RigIR.authoring]. */
public val RigIR.landmarks: MetaRigLandmarks? get() = authoring.landmarks

public data class SourceFile(
	val id: String, val name: String, val path: String?, val format: String,
	val layers: List<SourceLayer> = emptyList(),
	val hash: String? = null, val lastModified: Long? = null,
)

public data class SourceLayer(
	val key: String, val name: String, val groupPath: String,
	val left: Int, val top: Int, val width: Int, val height: Int, val visible: Boolean,
	val present: Boolean = true, val hash: String? = null,
	val empty: Boolean = false, val replaced: Boolean = false, val ignored: Boolean = false,
)

/** A point on a mesh by barycentric weights over triangle (a, b, c). */
public data class PathPoint(val a: Int, val b: Int, val c: Int, val wa: Float, val wb: Float, val wc: Float, val corner: Boolean = false)

public data class DeformPath(
	val id: String, val mesh: String, val points: List<PathPoint>,
	val width: Float, val hardness: Float, val closed: Boolean, val editLevel: Int,
)

/** Per-vertex weights of [kind] (pin, stiffness, mass, damping, wind, goal) over one mesh. */
public data class VertexGroup(val name: String, val mesh: String, val kind: String, val weights: Floats)

/** Cubism-compatible rotation ID for an authored skeleton joint. */
public fun skeletonDeformerId(id: String): String = "DeformSkel_${id.filter { it.isLetterOrDigit() || it == '_' }}"
