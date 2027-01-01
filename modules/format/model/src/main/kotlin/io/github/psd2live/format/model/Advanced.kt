/**
 * Advanced runtime IR models: virtual bones, XPBD simulations, colliders, expressions, poses, and hit areas.
 */
package io.github.psd2live.format.model

/**
 * What a host adds on top of the rig every target exports. The bones, simulations and colliders are data the Cubism
 * rig has already baked into keyforms and pendulums, kept so the PSD2Live runtime's advanced mode can play it live;
 * the expressions, hit areas and pose are what a host builds interaction on, which the Cubism family writes beside
 * the moc (exp3, pose3) as well. Targets without a place for them ignore them.
 */
public data class AdvancedIR(
	/**
	 * Skeleton bones the rig folded into its meshes' keyforms (no mesh hangs from them), as rotations the runtime
	 * evaluates only to skin those meshes. A parent is a deformer of the rig or an earlier virtual bone.
	 */
	val virtualBones: List<Deformer.Rotation> = emptyList(),
	val simulations: List<SimulationIR> = emptyList(),
	val colliders: List<ColliderIR> = emptyList(),
	/** Facial expressions a host switches between, each a few parameters set over the motion. */
	val expressions: List<ExpressionIR> = emptyList(),
	/** Named regions a host hit-tests, such as Head and Body, derived from the rig where the document set up none ([RigIR.hitAreas]). */
	val hitAreas: List<HitAreaIR> = emptyList(),
	/** Part poses: groups of parts of which one shows at a time. */
	val pose: PoseIR? = null,
	/** Sparse per-mesh touch policy overrides (`0 = PASSTHROUGH`, `1 = INTERACTIVE`, `2 = OCCLUDER`). */
	val touchPolicies: Map<String, Int> = emptyMap(),
	/** Optional AOT-compiled expression graph & state machines (`GRPH` chunk). */
	val logicGraph: LogicGraphIR? = null,
	/** Optional ArtMesh-as-Collider CCD surfaces (`MCOL` chunk). */
	val meshColliders: List<MeshColliderIR> = emptyList(),
	/** Optional embedded dynamic surfaces (video/screen/UI ArtMeshes, `SURF` chunk). */
	val dynamicSurfaces: List<DynamicSurfaceIR> = emptyList(),
	/** Optional freehand polyline barrier walls (`WALL` chunk). */
	val wallColliders: List<WallColliderIR> = emptyList(),
) {
	val isEmpty: Boolean get() = virtualBones.isEmpty() && simulations.isEmpty() && colliders.isEmpty() && expressions.isEmpty() &&
		hitAreas.isEmpty() && pose == null && touchPolicies.isEmpty() && (logicGraph == null || logicGraph.isEmpty) &&
		meshColliders.isEmpty() && wallColliders.isEmpty() && dynamicSurfaces.isEmpty()

	@Deprecated("Binary compatibility for plugins compiled against 6-field AdvancedIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		virtualBones: List<Deformer.Rotation> = emptyList(),
		simulations: List<SimulationIR> = emptyList(),
		colliders: List<ColliderIR> = emptyList(),
		expressions: List<ExpressionIR> = emptyList(),
		hitAreas: List<HitAreaIR> = emptyList(),
		pose: PoseIR? = null,
	) : this(
		virtualBones = virtualBones,
		simulations = simulations,
		colliders = colliders,
		expressions = expressions,
		hitAreas = hitAreas,
		pose = pose,
	)

	@Deprecated("Binary compatibility for plugins compiled against 10-field AdvancedIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		virtualBones: List<Deformer.Rotation> = emptyList(),
		simulations: List<SimulationIR> = emptyList(),
		colliders: List<ColliderIR> = emptyList(),
		expressions: List<ExpressionIR> = emptyList(),
		hitAreas: List<HitAreaIR> = emptyList(),
		pose: PoseIR? = null,
		touchPolicies: Map<String, Int> = emptyMap(),
		logicGraph: LogicGraphIR? = null,
		meshColliders: List<MeshColliderIR> = emptyList(),
		dynamicSurfaces: List<DynamicSurfaceIR> = emptyList(),
	) : this(
		virtualBones = virtualBones,
		simulations = simulations,
		colliders = colliders,
		expressions = expressions,
		hitAreas = hitAreas,
		pose = pose,
		touchPolicies = touchPolicies,
		logicGraph = logicGraph,
		meshColliders = meshColliders,
		wallColliders = emptyList(),
		dynamicSurfaces = dynamicSurfaces,
	)

	@Deprecated("Binary compatibility for plugins compiled against 6-field AdvancedIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		virtualBones: List<Deformer.Rotation> = this.virtualBones,
		simulations: List<SimulationIR> = this.simulations,
		colliders: List<ColliderIR> = this.colliders,
		expressions: List<ExpressionIR> = this.expressions,
		hitAreas: List<HitAreaIR> = this.hitAreas,
		pose: PoseIR? = this.pose,
	): AdvancedIR = copy(
		virtualBones = virtualBones,
		simulations = simulations,
		colliders = colliders,
		expressions = expressions,
		hitAreas = hitAreas,
		pose = pose,
		touchPolicies = this.touchPolicies,
		logicGraph = this.logicGraph,
		meshColliders = this.meshColliders,
		wallColliders = this.wallColliders,
		dynamicSurfaces = this.dynamicSurfaces,
	)

	@Deprecated("Binary compatibility for plugins compiled against 10-field AdvancedIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		virtualBones: List<Deformer.Rotation> = this.virtualBones,
		simulations: List<SimulationIR> = this.simulations,
		colliders: List<ColliderIR> = this.colliders,
		expressions: List<ExpressionIR> = this.expressions,
		hitAreas: List<HitAreaIR> = this.hitAreas,
		pose: PoseIR? = this.pose,
		touchPolicies: Map<String, Int> = this.touchPolicies,
		logicGraph: LogicGraphIR? = this.logicGraph,
		meshColliders: List<MeshColliderIR> = this.meshColliders,
		dynamicSurfaces: List<DynamicSurfaceIR> = this.dynamicSurfaces,
	): AdvancedIR = copy(
		virtualBones = virtualBones,
		simulations = simulations,
		colliders = colliders,
		expressions = expressions,
		hitAreas = hitAreas,
		pose = pose,
		touchPolicies = touchPolicies,
		logicGraph = logicGraph,
		meshColliders = meshColliders,
		wallColliders = this.wallColliders,
		dynamicSurfaces = dynamicSurfaces,
	)
}

/** A freehand open/closed polyline barrier wall (`WALL` chunk). */
public data class WallColliderIR(
	val id: String,
	val mesh: String? = null,
	val vertex: Int = 0,
	/** Canvas-space coordinates (or local canvas offsets from [mesh]'s [vertex]), interleaved `[x0, y0, x1, y1, ...]`. */
	val points: Floats,
	val openSegments: List<Int> = emptyList(),
	val twoSided: Boolean = false,
	val flipNormal: Boolean = false,
	val friction: Float = 0.2f,
	val stiffness: Float = 1f,
	val restitution: Float = 0f,
	/** Bitmask of simulation indices this wall affects (`-1` = all simulations). */
	val simMask: Int = -1,
)

/** An ArtMesh acting as a zero-tunneling 2D CCD collider for live XPBD cloth simulations (`MCOL` chunk). */
public data class MeshColliderIR(
	val mesh: String,
	val friction: Float = 0.2f,
	val margin: Float = 1.0f,
	/** 0 = Exclude, 1 = SideEnvelope, 2 = OneWay barrier, 3 = Contain, 4 = ForceField cushion. */
	val mode: Int = 0,
	/** Outward directional extension (canvas px) so incomplete meshes inside clothing still cover the full body. */
	val extendTop: Float = 0f,
	val extendBottom: Float = 0f,
	val extendLeft: Float = 0f,
	val extendRight: Float = 0f,
	/** Collision firmness (`0.05..1`, 1 = rigid solid, lower = soft cushion). */
	val stiffness: Float = 1f,
	/** Elastic bounce restitution (`0..1`). */
	val restitution: Float = 0f,
	/** Barrier normal direction in world degrees (`90°` = +Y up) for directional one-way mode. */
	val normalAngle: Float = 90f,
	/** Bitmask of simulation indices this collider affects (`-1L` = all simulations; bits `0..63`). */
	val simMask: Long = -1L,
	/** Boundary edge indices marked as pass-through openings instead of solid walls. */
	val openEdges: List<Int> = emptyList(),
	/** When true, flips wall blocking normals inward (keeps particles inside while passing through [openEdges]). */
	val inside: Boolean = false,
	/** Resolved target simulation IDs for lossless >32/>64-group targeting (empty = all simulations or [simMask] only). */
	val simIds: List<String> = emptyList(),
) {
	@Deprecated("Binary compatibility for plugins compiled against 8-field MeshColliderIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		mesh: String,
		friction: Float = 0.2f,
		margin: Float = 1.0f,
		mode: Int = 0,
		extendTop: Float = 0f,
		extendBottom: Float = 0f,
		extendLeft: Float = 0f,
		extendRight: Float = 0f,
	) : this(
		mesh = mesh,
		friction = friction,
		margin = margin,
		mode = mode,
		extendTop = extendTop,
		extendBottom = extendBottom,
		extendLeft = extendLeft,
		extendRight = extendRight,
	)

	@Deprecated("Binary compatibility for plugins compiled against 14-field Int-simMask MeshColliderIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		mesh: String,
		friction: Float = 0.2f,
		margin: Float = 1.0f,
		mode: Int = 0,
		extendTop: Float = 0f,
		extendBottom: Float = 0f,
		extendLeft: Float = 0f,
		extendRight: Float = 0f,
		stiffness: Float = 1f,
		restitution: Float = 0f,
		normalAngle: Float = 90f,
		simMask: Int = -1,
		openEdges: List<Int> = emptyList(),
		inside: Boolean = false,
	) : this(
		mesh = mesh,
		friction = friction,
		margin = margin,
		mode = mode,
		extendTop = extendTop,
		extendBottom = extendBottom,
		extendLeft = extendLeft,
		extendRight = extendRight,
		stiffness = stiffness,
		restitution = restitution,
		normalAngle = normalAngle,
		simMask = widenLegacySimMask(simMask),
		openEdges = openEdges,
		inside = inside,
		simIds = emptyList(),
	)

	@Deprecated("Binary compatibility for plugins compiled against 8-field MeshColliderIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		mesh: String = this.mesh,
		friction: Float = this.friction,
		margin: Float = this.margin,
		mode: Int = this.mode,
		extendTop: Float = this.extendTop,
		extendBottom: Float = this.extendBottom,
		extendLeft: Float = this.extendLeft,
		extendRight: Float = this.extendRight,
	): MeshColliderIR = copy(
		mesh = mesh,
		friction = friction,
		margin = margin,
		mode = mode,
		extendTop = extendTop,
		extendBottom = extendBottom,
		extendLeft = extendLeft,
		extendRight = extendRight,
		stiffness = this.stiffness,
		restitution = this.restitution,
		normalAngle = this.normalAngle,
		simMask = this.simMask,
		openEdges = this.openEdges,
		inside = this.inside,
		simIds = this.simIds,
	)

	@Deprecated("Binary compatibility for plugins compiled against 14-field Int-simMask MeshColliderIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		mesh: String = this.mesh,
		friction: Float = this.friction,
		margin: Float = this.margin,
		mode: Int = this.mode,
		extendTop: Float = this.extendTop,
		extendBottom: Float = this.extendBottom,
		extendLeft: Float = this.extendLeft,
		extendRight: Float = this.extendRight,
		stiffness: Float = this.stiffness,
		restitution: Float = this.restitution,
		normalAngle: Float = this.normalAngle,
		simMask: Int = if (this.simMask == -1L) -1 else this.simMask.toInt(),
		openEdges: List<Int> = this.openEdges,
		inside: Boolean = this.inside,
	): MeshColliderIR = copy(
		mesh = mesh,
		friction = friction,
		margin = margin,
		mode = mode,
		extendTop = extendTop,
		extendBottom = extendBottom,
		extendLeft = extendLeft,
		extendRight = extendRight,
		stiffness = stiffness,
		restitution = restitution,
		normalAngle = normalAngle,
		simMask = widenLegacySimMask(simMask),
		openEdges = openEdges,
		inside = inside,
		simIds = this.simIds,
	)

	public companion object {
		/** Widens a legacy 32-bit simulation bitmask without sign-extending bit 31 (while preserving `-1` as all-sims). */
		public fun widenLegacySimMask(mask: Int): Long = if (mask == -1) -1L else mask.toLong() and 0xFFFFFFFFL
	}
}

/** An embedded ArtMesh dynamic surface (phone/monitor screen) with 4-corner UV calibration (`SURF` chunk). */
public data class DynamicSurfaceIR(
	val id: String,
	val mesh: String,
	val tlU: Float = 0f, val tlV: Float = 0f,
	val trU: Float = 1f, val trV: Float = 0f,
	val brU: Float = 1f, val brV: Float = 1f,
	val blU: Float = 0f, val blV: Float = 1f,
)

/** Cubism's pose3: per group the parts (by id) of which one shows, each with parts that follow it; [fadeIn] seconds to switch. */
public data class PoseIR(val fadeIn: Float, val groups: List<List<PoseEntry>>)

public data class PoseEntry(val part: String, val links: List<String> = emptyList())

/** An expression as Cubism's exp3 has one: parameters added to, multiplied into or overwriting the motion's values. */
public data class ExpressionIR(val id: String, val name: String, val fadeIn: Float, val fadeOut: Float, val parameters: List<ExpressionParameter>)

public enum class ExpressionBlend { ADD, MULTIPLY, OVERWRITE }

public data class ExpressionParameter(val parameter: String, val blend: ExpressionBlend, val value: Float)

/** A hit area: the region the [meshes] cover as they are drawn. */
public data class HitAreaIR(val id: String, val name: String, val meshes: List<String>)

/**
 * A cloth or hair simulation as the editor's XPBD solver runs it, particle for particle: one particle per
 * vertex of each target mesh in [targets] order. Positions are world space (canvas x, negated canvas y).
 * Compliances may be [Float.POSITIVE_INFINITY] (no constraint).
 */
public data class SimulationIR(
	val id: String,
	/** Solver steps per second; each step runs [substeps] substeps. */
	val fps: Float,
	val substeps: Int,
	val gravityX: Float, val gravityY: Float,
	val windX: Float, val windY: Float,
	val pinCompliance: Float,
	val targets: List<SimTarget>,
	val particles: SimParticles,
	val stretch: SimStretch,
	val triangles: SimTriangles,
	val bends: SimBends,
	val welds: SimWelds,
	val longRange: SimLongRange,
	/** The baked mode parameters the simulation replaces: held at their defaults while it runs. */
	val parameters: List<String>,
	/** The baked pendulums driving them: skipped while it runs. */
	val physicsGroups: List<String>,
	/** Corrections the bake added to the targets' keyforms on other parameters, taken back out while it runs. */
	val statics: List<SimStatic>,
	/** Colliders (by id) the particles keep out of. */
	val colliders: List<String> = emptyList(),
)

public data class SimTarget(val mesh: String, val vertexCount: Int)

public data class SimParticles(
	val invMass: Floats, val damping: Floats, val windFactor: Floats, val pinWeight: Floats, val goalCompliance: Floats,
	val goalOffsetX: Floats, val goalOffsetY: Floats,
	/** Per particle the mesh its pin follows ("" for its own position) and that mesh's vertex. */
	val anchorMesh: List<String>, val anchorVertex: Ints,
	/**
	 * Optional artist-painted per-particle collision map (empty when legacy automatic collision applies):
	 * `collKind`: `0 = AUTO`, `1 = NONE (overlap/opening)`, `2 = SOLID`, `3 = DIRECTED`.
	 */
	val collKind: Ints = Ints.Empty,
	val collWeight: Floats = Floats.Empty,
	val collDirX: Floats = Floats.Empty,
	val collDirY: Floats = Floats.Empty,
) {
	@Deprecated("Binary compatibility for plugins compiled against 9-field SimParticles", level = DeprecationLevel.HIDDEN)
	public constructor(
		invMass: Floats,
		damping: Floats,
		windFactor: Floats,
		pinWeight: Floats,
		goalCompliance: Floats,
		goalOffsetX: Floats,
		goalOffsetY: Floats,
		anchorMesh: List<String>,
		anchorVertex: Ints,
	) : this(
		invMass = invMass,
		damping = damping,
		windFactor = windFactor,
		pinWeight = pinWeight,
		goalCompliance = goalCompliance,
		goalOffsetX = goalOffsetX,
		goalOffsetY = goalOffsetY,
		anchorMesh = anchorMesh,
		anchorVertex = anchorVertex,
	)

	@Deprecated("Binary compatibility for plugins compiled against 9-field SimParticles", level = DeprecationLevel.HIDDEN)
	public fun copy(
		invMass: Floats = this.invMass,
		damping: Floats = this.damping,
		windFactor: Floats = this.windFactor,
		pinWeight: Floats = this.pinWeight,
		goalCompliance: Floats = this.goalCompliance,
		goalOffsetX: Floats = this.goalOffsetX,
		goalOffsetY: Floats = this.goalOffsetY,
		anchorMesh: List<String> = this.anchorMesh,
		anchorVertex: Ints = this.anchorVertex,
	): SimParticles = copy(
		invMass = invMass,
		damping = damping,
		windFactor = windFactor,
		pinWeight = pinWeight,
		goalCompliance = goalCompliance,
		goalOffsetX = goalOffsetX,
		goalOffsetY = goalOffsetY,
		anchorMesh = anchorMesh,
		anchorVertex = anchorVertex,
		collKind = this.collKind,
		collWeight = this.collWeight,
		collDirX = this.collDirX,
		collDirY = this.collDirY,
	)
}

public data class SimStretch(val a: Ints, val b: Ints, val rest: Floats, val compliance: Floats, val compressionCompliance: Floats)
public data class SimTriangles(val a: Ints, val b: Ints, val c: Ints, val areaCompliance: Floats)
public data class SimBends(val t1: Ints, val t2: Ints, val compliance: Floats)
public data class SimWelds(val a: Ints, val b: Ints, val weightA: Floats, val weightB: Floats, val compliance: Floats)
public data class SimLongRange(val particle: Ints, val root: Ints, val maxDistance: Floats)

/** A static correction: at each of [keys] of [parameter], what each target mesh (by id) adds, in its parent's space. */
public data class SimStatic(val parameter: String, val keys: Floats, val offsets: Map<String, List<Floats>>)

/**
 * A circle ([ax], [ay] with [radiusA]) or a capsule from it to ([bx], [by]) with [radiusB], that simulated
 * particles stay out of. It rides [deformer] (a rig deformer or virtual bone; its local space), or with
 * [mesh] set runs between that mesh's vertices [vertexA] and [vertexB] as they are evaluated; with neither,
 * it stays put in canvas space. [friction] 0..1 slows particles sliding along it.
 */
public data class ColliderIR(
	val id: String,
	val capsule: Boolean,
	val deformer: String? = null,
	val mesh: String? = null,
	val vertexA: Int = 0, val vertexB: Int = 0,
	/** Canvas-space endpoint coordinates (when unbound) or canvas-space local offsets from vertexA/vertexB (when bound to [mesh]). */
	val ax: Float = 0f, val ay: Float = 0f, val bx: Float = 0f, val by: Float = 0f,
	val radiusA: Float, val radiusB: Float = radiusA,
	val friction: Float = 0f,
	/** 0 = Exclude, 1 = SideEnvelope, 2 = OneWay barrier, 3 = Contain, 4 = ForceField cushion. */
	val mode: Int = 0,
	val stiffness: Float = 1f,
	val restitution: Float = 0f,
	val normalAngle: Float = 90f,
	val openArcStart: Float = 0f,
	val openArcSweep: Float = 0f,
	val inside: Boolean = false,
) {
	@Deprecated("Binary compatibility for plugins compiled against 13-field ColliderIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		id: String,
		capsule: Boolean,
		deformer: String? = null,
		mesh: String? = null,
		vertexA: Int = 0,
		vertexB: Int = 0,
		ax: Float = 0f,
		ay: Float = 0f,
		bx: Float = 0f,
		by: Float = 0f,
		radiusA: Float,
		radiusB: Float = radiusA,
		friction: Float = 0f,
	) : this(
		id = id,
		capsule = capsule,
		deformer = deformer,
		mesh = mesh,
		vertexA = vertexA,
		vertexB = vertexB,
		ax = ax,
		ay = ay,
		bx = bx,
		by = by,
		radiusA = radiusA,
		radiusB = radiusB,
		friction = friction,
	)

	@Deprecated("Binary compatibility for plugins compiled against 14-field ColliderIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		id: String,
		capsule: Boolean,
		deformer: String? = null,
		mesh: String? = null,
		vertexA: Int = 0,
		vertexB: Int = 0,
		ax: Float = 0f,
		ay: Float = 0f,
		bx: Float = 0f,
		by: Float = 0f,
		radiusA: Float,
		radiusB: Float = radiusA,
		friction: Float = 0f,
		mode: Int = 0,
	) : this(
		id = id,
		capsule = capsule,
		deformer = deformer,
		mesh = mesh,
		vertexA = vertexA,
		vertexB = vertexB,
		ax = ax,
		ay = ay,
		bx = bx,
		by = by,
		radiusA = radiusA,
		radiusB = radiusB,
		friction = friction,
		mode = mode,
	)

	@Deprecated("Binary compatibility for plugins compiled against 13-field ColliderIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		id: String = this.id,
		capsule: Boolean = this.capsule,
		deformer: String? = this.deformer,
		mesh: String? = this.mesh,
		vertexA: Int = this.vertexA,
		vertexB: Int = this.vertexB,
		ax: Float = this.ax,
		ay: Float = this.ay,
		bx: Float = this.bx,
		by: Float = this.by,
		radiusA: Float = this.radiusA,
		radiusB: Float = this.radiusB,
		friction: Float = this.friction,
	): ColliderIR = copy(
		id = id,
		capsule = capsule,
		deformer = deformer,
		mesh = mesh,
		vertexA = vertexA,
		vertexB = vertexB,
		ax = ax,
		ay = ay,
		bx = bx,
		by = by,
		radiusA = radiusA,
		radiusB = radiusB,
		friction = friction,
		mode = this.mode,
		stiffness = this.stiffness,
		restitution = this.restitution,
		normalAngle = this.normalAngle,
		openArcStart = this.openArcStart,
		openArcSweep = this.openArcSweep,
		inside = this.inside,
	)

	@Deprecated("Binary compatibility for plugins compiled against 14-field ColliderIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		id: String = this.id,
		capsule: Boolean = this.capsule,
		deformer: String? = this.deformer,
		mesh: String? = this.mesh,
		vertexA: Int = this.vertexA,
		vertexB: Int = this.vertexB,
		ax: Float = this.ax,
		ay: Float = this.ay,
		bx: Float = this.bx,
		by: Float = this.by,
		radiusA: Float = this.radiusA,
		radiusB: Float = this.radiusB,
		friction: Float = this.friction,
		mode: Int = this.mode,
	): ColliderIR = copy(
		id = id,
		capsule = capsule,
		deformer = deformer,
		mesh = mesh,
		vertexA = vertexA,
		vertexB = vertexB,
		ax = ax,
		ay = ay,
		bx = bx,
		by = by,
		radiusA = radiusA,
		radiusB = radiusB,
		friction = friction,
		mode = mode,
		stiffness = this.stiffness,
		restitution = this.restitution,
		normalAngle = this.normalAngle,
		openArcStart = this.openArcStart,
		openArcSweep = this.openArcSweep,
		inside = this.inside,
	)
}
