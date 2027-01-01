/**
 * Core flat rig IR consumed by all exporters: canvas, parameters, parts, deformers, bones, meshes, and render tree.
 */
package io.github.psd2live.format.model

/**
 * The flat, evaluated rig every exporter consumes: what a document compiles to, with every generator
 * already applied. Its capabilities are the union of the targets'; each exporter lowers it to what its
 * format can hold and reports what it lost.
 *
 * Geometry follows one convention throughout: a mesh's rest positions and every deformer's forms live
 * in the space of their parent deformer (canvas pixels, y down, at the root); a warp's children use its
 * normalized 0..1 lattice space, a rotation's children its local pixel frame.
 *
 * Every id is stable across regeneration (see the format design's stable-id rule).
 */
public data class RigIR(
	val canvas: Canvas,
	val parameters: List<Parameter>,
	val parameterLinks: List<ParameterLink> = emptyList(),
	val parameterTree: List<ParameterNode> = emptyList(),
	/** Named parameter roles a runtime drives by itself, such as EyeBlink and LipSync. */
	val parameterRoles: List<ParameterRole> = emptyList(),
	val parts: List<Part> = emptyList(),
	val rootChildren: List<ChildRef> = emptyList(),
	val rootPart: String? = null,
	val deformers: List<Deformer> = emptyList(),
	val meshes: List<Mesh> = emptyList(),
	val glues: List<Glue> = emptyList(),
	val renderRoot: RenderGroup = RenderGroup(null, DEFAULT_DRAW_ORDER, emptyList()),
	val textures: Textures = Textures(),
	val physics: Physics = Physics(),
	val clips: List<Clip> = emptyList(),
	/**
	 * Parameter values at which formats that store a canvas-space base mesh bake it (for example a mouth
	 * kept open so its texture coordinates cover the whole artwork). Empty means every default.
	 */
	val restPose: Map<String, Float> = emptyMap(),
	val authoring: Authoring = Authoring(),
	/** What only the PSD2Live runtime's advanced mode reads. */
	val advanced: AdvancedIR = AdvancedIR(),
	/**
	 * The hit areas the document set up, in test order: every target with hit areas writes these. Empty when it set up
	 * none; the PSD2Live runtime then falls back to [AdvancedIR.hitAreas].
	 */
	val hitAreas: List<HitAreaIR> = emptyList(),
	/** First-class native skeletal bones evaluated alongside [deformers]. */
	val bones: List<Bone> = emptyList(),
	/** Drawable surface slices sharing a host mesh's deformed vertex buffer. */
	val surfaceSlices: List<SurfaceSlice> = emptyList(),
) {
	@Deprecated("Binary compatibility for plugins compiled against 19-field RigIR", level = DeprecationLevel.HIDDEN)
	public constructor(
		canvas: Canvas,
		parameters: List<Parameter>,
		parameterLinks: List<ParameterLink> = emptyList(),
		parameterTree: List<ParameterNode> = emptyList(),
		parameterRoles: List<ParameterRole> = emptyList(),
		parts: List<Part> = emptyList(),
		rootChildren: List<ChildRef> = emptyList(),
		rootPart: String? = null,
		deformers: List<Deformer> = emptyList(),
		meshes: List<Mesh> = emptyList(),
		glues: List<Glue> = emptyList(),
		renderRoot: RenderGroup = RenderGroup(null, DEFAULT_DRAW_ORDER, emptyList()),
		textures: Textures = Textures(),
		physics: Physics = Physics(),
		clips: List<Clip> = emptyList(),
		restPose: Map<String, Float> = emptyMap(),
		authoring: Authoring = Authoring(),
		advanced: AdvancedIR = AdvancedIR(),
		hitAreas: List<HitAreaIR> = emptyList(),
	) : this(
		canvas = canvas,
		parameters = parameters,
		parameterLinks = parameterLinks,
		parameterTree = parameterTree,
		parameterRoles = parameterRoles,
		parts = parts,
		rootChildren = rootChildren,
		rootPart = rootPart,
		deformers = deformers,
		meshes = meshes,
		glues = glues,
		renderRoot = renderRoot,
		textures = textures,
		physics = physics,
		clips = clips,
		restPose = restPose,
		authoring = authoring,
		advanced = advanced,
		hitAreas = hitAreas,
	)

	@Deprecated("Binary compatibility for plugins compiled against 19-field RigIR", level = DeprecationLevel.HIDDEN)
	public fun copy(
		canvas: Canvas = this.canvas,
		parameters: List<Parameter> = this.parameters,
		parameterLinks: List<ParameterLink> = this.parameterLinks,
		parameterTree: List<ParameterNode> = this.parameterTree,
		parameterRoles: List<ParameterRole> = this.parameterRoles,
		parts: List<Part> = this.parts,
		rootChildren: List<ChildRef> = this.rootChildren,
		rootPart: String? = this.rootPart,
		deformers: List<Deformer> = this.deformers,
		meshes: List<Mesh> = this.meshes,
		glues: List<Glue> = this.glues,
		renderRoot: RenderGroup = this.renderRoot,
		textures: Textures = this.textures,
		physics: Physics = this.physics,
		clips: List<Clip> = this.clips,
		restPose: Map<String, Float> = this.restPose,
		authoring: Authoring = this.authoring,
		advanced: AdvancedIR = this.advanced,
		hitAreas: List<HitAreaIR> = this.hitAreas,
	): RigIR = copy(
		canvas = canvas,
		parameters = parameters,
		parameterLinks = parameterLinks,
		parameterTree = parameterTree,
		parameterRoles = parameterRoles,
		parts = parts,
		rootChildren = rootChildren,
		rootPart = rootPart,
		deformers = deformers,
		meshes = meshes,
		glues = glues,
		renderRoot = renderRoot,
		textures = textures,
		physics = physics,
		clips = clips,
		restPose = restPose,
		authoring = authoring,
		advanced = advanced,
		hitAreas = hitAreas,
		bones = this.bones,
		surfaceSlices = this.surfaceSlices,
	)

	public companion object {
		public const val DEFAULT_DRAW_ORDER: Int = 500
	}
}

/**
 * The document canvas in pixels and the world origin (canvas x, negated canvas y). [pixelsPerUnit] is the
 * bake scale a runtime format records, or null when the document has none of its own.
 */
public data class Canvas(
	val width: Float, val height: Float,
	val originX: Float = 0f, val originY: Float = 0f,
	val pixelsPerUnit: Float? = null,
)

public data class Parameter(
	val id: String, val name: String, val min: Float, val max: Float, val default: Float,
	/** A blend parameter drives additive shapes rather than keyform grids. */
	val blend: Boolean = false,
	/** Values wrap around the range (a full turn) instead of clamping. */
	val repeat: Boolean = false,
	/** Values the parameter snaps to, or null when it is continuous. */
	val keys: Floats? = null,
)

/** Two parameters shown as one 2D pad. */
public data class ParameterLink(val horizontal: String, val vertical: String)

public sealed interface ParameterNode {
	public data class Param(val id: String) : ParameterNode
	public data class Group(
		val id: String, val name: String, val open: Boolean, val children: List<ParameterNode>,
		val label: GroupLabel = GroupLabel.None,
	) : ParameterNode
}

public sealed interface GroupLabel {
	public data object None : GroupLabel
	/** A named swatch: RED, ORANGE, YELLOW, GREEN, BLUE or PURPLE. */
	public data class Preset(val name: String) : GroupLabel
	public data class Custom(val argb: Int) : GroupLabel
}

public data class ParameterRole(val role: String, val parameters: List<String>)

public sealed interface ChildRef {
	public data class PartRef(val id: String) : ChildRef
	public data class MeshRef(val id: String) : ChildRef
}

/** How a part's children composite: through to the parent, as a group, or isolated. */
public enum class GroupMode { PASS_THROUGH, GROUPED, ISOLATED }

/** How an isolated part's rendered group blends, and what masks it. */
public data class Composite(
	val blend: ColorBlend = ColorBlend.NORMAL,
	val alphaBlend: AlphaBlend = AlphaBlend.OVER,
	val maskedBy: List<String> = emptyList(),
	val maskedByParts: List<String> = emptyList(),
	val invertMask: Boolean = false,
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
)

public data class Part(
	val id: String, val name: String, val children: List<ChildRef>,
	val visible: Boolean = true, val sketch: Boolean = false, val selectable: Boolean = true,
	val groupMode: GroupMode = GroupMode.PASS_THROUGH,
	val drawOrder: Int = RigIR.DEFAULT_DRAW_ORDER,
	val channels: Channels = emptyMap(),
	val composite: Composite = Composite(),
	val shapes: List<BlendBinding<PartShape>> = emptyList(),
)

public sealed interface Deformer {
	public val id: String
	public val name: String
	public val parent: String?
	public val part: String?
	public val channels: Channels
	public val opacity: Float
	public val multiply: Rgb
	public val screen: Rgb
	public val selectable: Boolean
	public val visible: Boolean
	public val enabled: Boolean

	/** A lattice of (columns + 1) x (rows + 1) control points; [bilinear] interpolates each cell as a quad. */
	public data class Warp(
		override val id: String, override val name: String, override val parent: String?, override val part: String?,
		val rows: Int, val columns: Int, val bilinear: Boolean,
		val lattice: KeyGrid<LatticePoints>?,
		override val channels: Channels = emptyMap(),
		override val opacity: Float = 1f, override val multiply: Rgb = Rgb.White, override val screen: Rgb = Rgb.Black,
		override val selectable: Boolean = true, override val visible: Boolean = true, override val enabled: Boolean = true,
		val shapes: List<BlendBinding<LatticeShape>> = emptyList(),
	) : Deformer

	public data class Rotation(
		override val id: String, override val name: String, override val parent: String?, override val part: String?,
		val baseAngle: Float,
		val pivot: KeyGrid<Pivot>?,
		override val channels: Channels = emptyMap(),
		override val opacity: Float = 1f, override val multiply: Rgb = Rgb.White, override val screen: Rgb = Rgb.Black,
		val flipX: Boolean = false, val flipY: Boolean = false,
		override val selectable: Boolean = true, override val visible: Boolean = true, override val enabled: Boolean = true,
		val shapes: List<BlendBinding<PivotShape>> = emptyList(),
		/** Length of the editor handle, or null for the default. */
		val handleLength: Float? = null,
	) : Deformer
}

/** Rest geometry: positions in the parent's space, UVs on the texture page, triangle indices. */
public data class MeshGeometry(val positions: Floats, val uvs: Floats, val indices: Ints)

public data class Mesh(
	val id: String, val name: String, val parent: String?,
	val blend: ColorBlend = ColorBlend.NORMAL,
	val alphaBlend: AlphaBlend = AlphaBlend.OVER,
	val maskedBy: List<String> = emptyList(),
	val invertMask: Boolean = false,
	val geometry: MeshGeometry?,
	val offsets: KeyGrid<MeshOffsets>?,
	val channels: Channels = emptyMap(),
	val drawOrder: Float = RigIR.DEFAULT_DRAW_ORDER.toFloat(),
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
	val culling: Boolean = false,
	val visible: Boolean = true,
	val selectable: Boolean = true,
	/** Another mesh whose texture this one samples instead of its own. */
	val textureSource: String? = null,
	/** Texture page index, or -1 when unassigned. */
	val page: Int = -1,
	val tile: String? = null,
	val shapes: List<BlendBinding<MeshShape>> = emptyList(),
	val userData: String = "",
	/** Per-mesh independent weighted deformation influences (bones and/or deformer chains). */
	val influences: List<DeformInfluence> = emptyList(),
) {
	@Deprecated("Binary compatibility for plugins compiled against 22-field Mesh", level = DeprecationLevel.HIDDEN)
	public constructor(
		id: String,
		name: String,
		parent: String?,
		blend: ColorBlend = ColorBlend.NORMAL,
		alphaBlend: AlphaBlend = AlphaBlend.OVER,
		maskedBy: List<String> = emptyList(),
		invertMask: Boolean = false,
		geometry: MeshGeometry?,
		offsets: KeyGrid<MeshOffsets>?,
		channels: Channels = emptyMap(),
		drawOrder: Float = RigIR.DEFAULT_DRAW_ORDER.toFloat(),
		opacity: Float = 1f,
		multiply: Rgb = Rgb.White,
		screen: Rgb = Rgb.Black,
		culling: Boolean = false,
		visible: Boolean = true,
		selectable: Boolean = true,
		textureSource: String? = null,
		page: Int = -1,
		tile: String? = null,
		shapes: List<BlendBinding<MeshShape>> = emptyList(),
		userData: String = "",
	) : this(
		id = id,
		name = name,
		parent = parent,
		blend = blend,
		alphaBlend = alphaBlend,
		maskedBy = maskedBy,
		invertMask = invertMask,
		geometry = geometry,
		offsets = offsets,
		channels = channels,
		drawOrder = drawOrder,
		opacity = opacity,
		multiply = multiply,
		screen = screen,
		culling = culling,
		visible = visible,
		selectable = selectable,
		textureSource = textureSource,
		page = page,
		tile = tile,
		shapes = shapes,
		userData = userData,
	)

	@Deprecated("Binary compatibility for plugins compiled against 22-field Mesh", level = DeprecationLevel.HIDDEN)
	public fun copy(
		id: String = this.id,
		name: String = this.name,
		parent: String? = this.parent,
		blend: ColorBlend = this.blend,
		alphaBlend: AlphaBlend = this.alphaBlend,
		maskedBy: List<String> = this.maskedBy,
		invertMask: Boolean = this.invertMask,
		geometry: MeshGeometry? = this.geometry,
		offsets: KeyGrid<MeshOffsets>? = this.offsets,
		channels: Channels = this.channels,
		drawOrder: Float = this.drawOrder,
		opacity: Float = this.opacity,
		multiply: Rgb = this.multiply,
		screen: Rgb = this.screen,
		culling: Boolean = this.culling,
		visible: Boolean = this.visible,
		selectable: Boolean = this.selectable,
		textureSource: String? = this.textureSource,
		page: Int = this.page,
		tile: String? = this.tile,
		shapes: List<BlendBinding<MeshShape>> = this.shapes,
		userData: String = this.userData,
	): Mesh = copy(
		id = id,
		name = name,
		parent = parent,
		blend = blend,
		alphaBlend = alphaBlend,
		maskedBy = maskedBy,
		invertMask = invertMask,
		geometry = geometry,
		offsets = offsets,
		channels = channels,
		drawOrder = drawOrder,
		opacity = opacity,
		multiply = multiply,
		screen = screen,
		culling = culling,
		visible = visible,
		selectable = selectable,
		textureSource = textureSource,
		page = page,
		tile = tile,
		shapes = shapes,
		userData = userData,
		influences = this.influences,
	)
}

/**
 * First-class skeletal joint evaluated alongside [Deformer] nodes in the core transform hierarchy.
 * Geometry ([restX], [restY], [restAngle], [length], [pivot]) lives in the space of [parent]
 * (a [Deformer] id, another [Bone] id, or canvas pixels at the root).
 */
public data class Bone(
	val id: String,
	val name: String,
	val parent: String? = null,
	val part: String? = null,
	val restX: Float = 0f,
	val restY: Float = 0f,
	val restAngle: Float = 0f,
	val length: Float = 0f,
	val pivot: KeyGrid<Pivot>? = null,
	val shapes: List<BlendBinding<PivotShape>> = emptyList(),
	val flipX: Boolean = false,
	val flipY: Boolean = false,
	val selectable: Boolean = true,
	val visible: Boolean = true,
	val enabled: Boolean = true,
)

/** Transform source driving a [DeformInfluence] on a mesh. */
public sealed interface InfluenceSource {
	/** Skinning transform of a native [Bone] relative to its rest/bind pose. */
	public data class Bone(val boneId: String) : InfluenceSource
	/** Deformer chain ending at [deformerId] (or canvas root space when null). */
	public data class DeformerChain(val deformerId: String?) : InfluenceSource
}

/** How a [DeformInfluence] combines with the mesh's own evaluated vertex positions. */
public enum class InfluenceBlendMode {
	/** Residual affine weighted sum: `P' = P_self + sum_k w_k * phi_k * (F_k - P_self)`. */
	WEIGHTED_SUM,
	/** Linear blend skinning across bone influences. */
	SKIN_LBS,
	/** 2D dual-quaternion skinning across bone influences. */
	SKIN_DQS,
}

/**
 * A blended scalar intensity factor: evaluates base (from [track] if present, else [base])
 * plus additive blend-shape deltas from [shapes].
 */
public data class IntensityModulator(
	val base: Float = 1f,
	val track: KeyGrid<ChannelValue>? = null,
	val shapes: List<BlendBinding<Float>> = emptyList(),
)

/**
 * One per-mesh independent deformation influence. Evaluates purely from its [source] transform and
 * local data, without reading vertices from any other mesh.
 *
 * When [vertexIndices] is empty, [weights] is dense (`0 until vertexCount`); otherwise [vertexIndices]
 * gives the sparse vertex indices addressed by [weights] (and optional [sourceRestPositions] / [localOffsets]).
 * Effective modulation is `phi(p) = intensity * product(intensityChannels) * product(intensityModulators)`.
 */
public data class DeformInfluence(
	val source: InfluenceSource,
	val weights: Floats,
	val blendMode: InfluenceBlendMode = InfluenceBlendMode.WEIGHTED_SUM,
	val vertexIndices: Ints = Ints.Empty,
	val intensity: Float = 1f,
	val intensityChannels: List<KeyGrid<ChannelValue>> = emptyList(),
	val sourceRestPositions: Floats? = null,
	val localOffsets: KeyGrid<MeshOffsets>? = null,
	val localShapes: List<BlendBinding<MeshShape>> = emptyList(),
	val id: String? = null,
	val groupId: String? = null,
	val order: Int = 0,
	val intensityModulators: List<IntensityModulator> = emptyList(),
) {
	@Deprecated("Binary compatibility for plugins compiled against 12-field DeformInfluence", level = DeprecationLevel.HIDDEN)
	public constructor(
		source: InfluenceSource,
		weights: Floats,
		blendMode: InfluenceBlendMode = InfluenceBlendMode.WEIGHTED_SUM,
		vertexIndices: Ints = Ints.Empty,
		intensity: Float = 1f,
		intensityChannels: List<KeyGrid<ChannelValue>> = emptyList(),
		sourceRestPositions: Floats? = null,
		localOffsets: KeyGrid<MeshOffsets>? = null,
		localShapes: List<BlendBinding<MeshShape>> = emptyList(),
		id: String? = null,
		groupId: String? = null,
		order: Int = 0,
	) : this(
		source = source,
		weights = weights,
		blendMode = blendMode,
		vertexIndices = vertexIndices,
		intensity = intensity,
		intensityChannels = intensityChannels,
		intensityModulators = emptyList(),
		sourceRestPositions = sourceRestPositions,
		localOffsets = localOffsets,
		localShapes = localShapes,
		id = id,
		groupId = groupId,
		order = order,
	)

	@Deprecated("Binary compatibility for plugins compiled against 12-field DeformInfluence", level = DeprecationLevel.HIDDEN)
	public fun copy(
		source: InfluenceSource = this.source,
		weights: Floats = this.weights,
		blendMode: InfluenceBlendMode = this.blendMode,
		vertexIndices: Ints = this.vertexIndices,
		intensity: Float = this.intensity,
		intensityChannels: List<KeyGrid<ChannelValue>> = this.intensityChannels,
		sourceRestPositions: Floats? = this.sourceRestPositions,
		localOffsets: KeyGrid<MeshOffsets>? = this.localOffsets,
		localShapes: List<BlendBinding<MeshShape>> = this.localShapes,
		id: String? = this.id,
		groupId: String? = this.groupId,
		order: Int = this.order,
	): DeformInfluence = copy(
		source = source,
		weights = weights,
		blendMode = blendMode,
		vertexIndices = vertexIndices,
		intensity = intensity,
		intensityChannels = intensityChannels,
		intensityModulators = this.intensityModulators,
		sourceRestPositions = sourceRestPositions,
		localOffsets = localOffsets,
		localShapes = localShapes,
		id = id,
		groupId = groupId,
		order = order,
	)
}

/**
 * A drawable slice that shares the deformed vertex buffer of [meshId] while owning its own triangle
 * indices, optional UV override, texture binding, draw order, blend/mask state, and render channels.
 */
public data class SurfaceSlice(
	val id: String,
	val name: String,
	val meshId: String,
	val indices: Ints,
	val uvs: Floats? = null,
	val part: String? = null,
	val blend: ColorBlend = ColorBlend.NORMAL,
	val alphaBlend: AlphaBlend = AlphaBlend.OVER,
	val maskedBy: List<String> = emptyList(),
	val invertMask: Boolean = false,
	val channels: Channels = emptyMap(),
	val drawOrder: Float = RigIR.DEFAULT_DRAW_ORDER.toFloat(),
	val opacity: Float = 1f,
	val multiply: Rgb = Rgb.White,
	val screen: Rgb = Rgb.Black,
	val culling: Boolean = false,
	val visible: Boolean = true,
	val selectable: Boolean = true,
	val textureSource: String? = null,
	val page: Int = -1,
	val tile: String? = null,
	val shapes: List<BlendBinding<PartShape>> = emptyList(),
	val userData: String = "",
)

/** Vertex [a] of mesh A and [b] of mesh B pulled together with the given weights. */
public data class GluePair(val a: Int, val b: Int, val weightA: Float, val weightB: Float)

public data class Glue(
	val id: String?, val meshA: String, val meshB: String, val pairs: List<GluePair>,
	val channels: Channels = emptyMap(), val intensity: Float = 1f,
)

public sealed interface RenderNode

public data class RenderMesh(val id: String) : RenderNode

/** The draw-order tree: a group sorts its children by draw order and composites as one when isolated. */
public data class RenderGroup(
	val part: String?, val drawOrder: Int, val children: List<RenderNode>,
	val channels: Channels = emptyMap(), val composite: Composite? = null,
) : RenderNode
