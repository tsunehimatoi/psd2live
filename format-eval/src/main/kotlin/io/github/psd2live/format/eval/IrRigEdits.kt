package io.github.psd2live.format.eval

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.RenderNode
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TilePlacement
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** How one vertex of a topology-edited mesh derives its keyform deltas from the old mesh's vertices. */
public sealed interface VertexSource {
	public data class FromOld(public val oldIndex: Int) : VertexSource
	public data class AverageOf(public val oldIndices: List<Int>) : VertexSource
	public data class LerpOf(public val oldA: Int, public val oldB: Int, public val t: Float) : VertexSource
	public data class BarycentricOf(
		public val oldA: Int,
		public val oldB: Int,
		public val oldC: Int,
		public val wa: Float,
		public val wb: Float,
		public val wc: Float,
	) : VertexSource
	public data class WeightedOf(public val indices: IntArray, public val weights: FloatArray) : VertexSource
}

/** Remaps interleaved (x, y) mesh deltas from [oldVertexCount] vertices onto [vertexSources]. */
public fun remapMeshDeltas(deltas: Floats, vertexSources: List<VertexSource>, oldVertexCount: Int): Floats {
	val newDeltas = FloatArray(vertexSources.size * 2)
	val old = deltas.shared()
	fun oldX(index: Int): Float = if (index in 0 until oldVertexCount && index * 2 + 1 < old.size) old[index * 2] else 0f
	fun oldY(index: Int): Float = if (index in 0 until oldVertexCount && index * 2 + 1 < old.size) old[index * 2 + 1] else 0f
	vertexSources.forEachIndexed { newIndex, source ->
		val dst = newIndex * 2
		when (source) {
			is VertexSource.FromOld -> {
				newDeltas[dst] = oldX(source.oldIndex)
				newDeltas[dst + 1] = oldY(source.oldIndex)
			}
			is VertexSource.AverageOf -> if (source.oldIndices.isNotEmpty()) {
				var sx = 0f
				var sy = 0f
				for (idx in source.oldIndices) {
					sx += oldX(idx)
					sy += oldY(idx)
				}
				val n = source.oldIndices.size.toFloat()
				newDeltas[dst] = sx / n
				newDeltas[dst + 1] = sy / n
			}
			is VertexSource.LerpOf -> {
				val t = source.t
				newDeltas[dst] = oldX(source.oldA) * (1f - t) + oldX(source.oldB) * t
				newDeltas[dst + 1] = oldY(source.oldA) * (1f - t) + oldY(source.oldB) * t
			}
			is VertexSource.BarycentricOf -> {
				newDeltas[dst] = oldX(source.oldA) * source.wa + oldX(source.oldB) * source.wb + oldX(source.oldC) * source.wc
				newDeltas[dst + 1] = oldY(source.oldA) * source.wa + oldY(source.oldB) * source.wb + oldY(source.oldC) * source.wc
			}
			is VertexSource.WeightedOf -> {
				var sx = 0f
				var sy = 0f
				val n = minOf(source.indices.size, source.weights.size)
				for (k in 0 until n) {
					val w = source.weights[k]
					sx += oldX(source.indices[k]) * w
					sy += oldY(source.indices[k]) * w
				}
				newDeltas[dst] = sx
				newDeltas[dst + 1] = sy
			}
		}
	}
	return Floats.wrap(newDeltas)
}

/** The active composite of this part (only when [Part.groupMode] is [GroupMode.ISOLATED]). */
public val Part.activeComposite: Composite?
	get() = composite.takeIf { groupMode == GroupMode.ISOLATED }

/** Part id to every descendant mesh id in its subtree. */
public fun RigIR.meshesByPartSubtree(): Map<String, List<String>> {
	val partById = parts.associateBy { it.id }
	val collected = HashMap<String, List<String>>(parts.size)
	fun collect(partId: String, guard: MutableSet<String>): List<String> {
		collected[partId]?.let { return it }
		if (!guard.add(partId)) return emptyList()
		val part = partById[partId]
		val gathered = if (part == null) emptyList() else buildList {
			for (child in part.children) when (child) {
				is ChildRef.MeshRef -> add(child.id)
				is ChildRef.PartRef -> addAll(collect(child.id, guard))
			}
		}
		guard.remove(partId)
		collected[partId] = gathered
		return gathered
	}
	for (part in parts) collect(part.id, mutableSetOf())
	return collected
}

/** A composite's clip masks expanded to one flat deduplicated mesh id list. */
public fun flattenedMasks(composite: Composite, subtrees: Map<String, List<String>>): List<String> {
	if (composite.maskedByParts.isEmpty()) return composite.maskedBy
	val expanded = composite.maskedByParts.flatMap { subtrees[it].orEmpty() }
	return (composite.maskedBy + expanded).distinct()
}

/** Every part id in [id]'s org-tree subtree, including [id] itself. */
public fun RigIR.partSelfAndDescendants(id: String): Set<String> {
	val partById = parts.associateBy { it.id }
	val collected = LinkedHashSet<String>()
	fun walk(current: String) {
		if (!collected.add(current)) return
		partById[current]?.children?.forEach { child ->
			if (child is ChildRef.PartRef) walk(child.id)
		}
	}
	walk(id)
	return collected
}

/** Every deformer id in [id]'s nesting subtree, including [id] itself. */
public fun RigIR.deformerSelfAndDescendants(id: String): Set<String> {
	val childrenByParent = deformers.groupBy { it.parent }
	val collected = LinkedHashSet<String>()
	fun walk(current: String) {
		if (!collected.add(current)) return
		childrenByParent[current]?.forEach { walk(it.id) }
	}
	walk(id)
	return collected
}

/** Derives [RigIR.renderRoot] from the current org tree ([RigIR.rootChildren] and [Part.children]). */
public fun RigIR.deriveRenderRoot(): RenderGroup {
	val partById = parts.associateBy { it.id }
	val meshIds = meshes.mapTo(HashSet()) { it.id }
	surfaceSlices.mapTo(meshIds) { it.id }
	val maskSubtrees by lazy { meshesByPartSubtree() }

	fun resolvedComposite(part: Part): Composite? {
		val comp = part.activeComposite ?: return null
		if (comp.maskedByParts.isEmpty()) return comp
		return comp.copy(maskedBy = flattenedMasks(comp, maskSubtrees), maskedByParts = emptyList())
	}

	fun collect(children: List<ChildRef>, into: ArrayList<RenderNode>) {
		for (child in children.asReversed()) {
			when (child) {
				is ChildRef.MeshRef -> if (child.id in meshIds) into.add(RenderMesh(child.id))
				is ChildRef.PartRef -> {
					val part = partById[child.id] ?: continue
					if (part.groupMode == GroupMode.PASS_THROUGH) {
						collect(part.children, into)
					} else {
						val groupChildren = ArrayList<RenderNode>()
						collect(part.children, groupChildren)
						into.add(RenderGroup(part.id, part.drawOrder, groupChildren, part.channels, resolvedComposite(part)))
					}
				}
			}
		}
	}

	val rootNodes = ArrayList<RenderNode>()
	collect(rootChildren, rootNodes)
	val root = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, rootNodes)

	val placed = HashSet<String>()
	fun collectPlaced(node: RenderNode) {
		when (node) {
			is RenderMesh -> placed.add(node.id)
			is RenderGroup -> node.children.forEach(::collectPlaced)
		}
	}
	collectPlaced(root)
	val slicedHosts = surfaceSlices.mapTo(HashSet()) { it.meshId }
	val missing = (meshes.map { it.id }.filter { it !in slicedHosts } + surfaceSlices.map { it.id })
		.filter { it !in placed }
		.map { RenderMesh(it) }
	return if (missing.isEmpty()) root else root.copy(children = root.children + missing)
}

/** A copy of this rig with [RigIR.renderRoot] recomputed from the current org tree. */
public fun RigIR.withDerivedRenderRoot(): RigIR = copy(renderRoot = deriveRenderRoot())

/** Ids of meshes shown after cascading part visibility toggles along the org tree. */
public fun RigIR.visibleMeshIds(): Set<String> {
	val partById = parts.associateBy { it.id }
	val meshById = meshes.associateBy { it.id }
	val sliceById = surfaceSlices.associateBy { it.id }
	val shown = HashSet<String>()
	fun walk(children: List<ChildRef>, ancestorsVisible: Boolean) {
		for (child in children) {
			when (child) {
				is ChildRef.MeshRef -> {
					val visible = meshById[child.id]?.visible ?: sliceById[child.id]?.visible ?: continue
					if (ancestorsVisible && visible) shown.add(child.id)
				}
				is ChildRef.PartRef -> {
					val part = partById[child.id] ?: continue
					walk(part.children, ancestorsVisible && part.visible)
				}
			}
		}
	}
	walk(rootChildren, ancestorsVisible = true)
	return shown
}

/** Materializes a flat all-leaves-at-root [RigIR.parameterTree] when empty, appending any unplaced parameters. */
public fun RigIR.materializedParameterTree(): List<ParameterNode> {
	if (parameterTree.isEmpty()) {
		return parameters.map { ParameterNode.Param(it.id) }
	}
	val placed = flattenParamIds(parameterTree).toSet()
	val unplaced = parameters.filter { it.id !in placed }
	return if (unplaced.isEmpty()) parameterTree else parameterTree + unplaced.map { ParameterNode.Param(it.id) }
}

private fun flattenParamIds(nodes: List<ParameterNode>): List<String> {
	val ids = ArrayList<String>()
	fun walk(list: List<ParameterNode>) {
		for (node in list) when (node) {
			is ParameterNode.Param -> ids.add(node.id)
			is ParameterNode.Group -> walk(node.children)
		}
	}
	walk(nodes)
	return ids
}

/** Adds parameter [newId] named [name] at the top of the panel tree (returns `this` if [newId] already exists). */
public fun RigIR.withParameterCreated(newId: String, name: String, blend: Boolean = false): RigIR {
	if (parameters.any { it.id == newId }) return this
	val newParameter = if (blend) {
		Parameter(newId, name, min = 0f, max = 1f, default = 0f, blend = true, keys = Floats.values(0f, 1f))
	} else {
		Parameter(newId, name, min = -1f, max = 1f, default = 0f, blend = false)
	}
	return copy(
		parameters = parameters + newParameter,
		parameterTree = listOf(ParameterNode.Param(newId)) + materializedParameterTree(),
	)
}

/** Replaces parameter [id]'s authored snap keys with sorted distinct [keys] (checked finite, in range, >= [EPS_SPAN] apart). */
public fun RigIR.withParameterKeys(id: String, keys: List<Float>): RigIR {
	val parameter = parameters.find { it.id == id } ?: return this
	val normalized = keys.distinct().sorted()
	require(normalized.all { it.isFinite() && it in parameter.min..parameter.max }) {
		"Keys must be finite and within the parameter range"
	}
	require(normalized.zipWithNext().all { (a, b) -> b - a >= EPS_SPAN }) { "Keys must remain distinct" }
	val wrapped = Floats.wrap(normalized.toFloatArray())
	if (parameter.keys == wrapped) return this
	return copy(parameters = parameters.map { if (it.id == id) it.copy(keys = wrapped) else it })
}

/** Updates parameter [id]'s range to `[minOf(min, max), maxOf(min, max)]` and clamps its default and keys. */
public fun RigIR.withParameterRange(id: String, min: Float, default: Float, max: Float): RigIR {
	val low = minOf(min, max)
	val high = maxOf(min, max)
	val clampedDefault = default.coerceIn(low, high)
	val updated = parameters.map { parameter ->
		if (parameter.id == id) {
			val existingKeys = parameter.keys
			val keys = if (existingKeys == null) {
				null
			} else {
				val list = existingKeys.shared().filter { it in low..high }
				if (list.size == existingKeys.size) existingKeys else Floats.wrap(list.toFloatArray())
			}
			parameter.copy(min = low, max = high, default = clampedDefault, keys = keys)
		} else {
			parameter
		}
	}
	return if (updated == parameters) this else copy(parameters = updated)
}

/** Rewrites [RigIR.parameters] to the leaf preorder of [materializedParameterTree], appending missing axes. */
public fun RigIR.withParametersSyncedFromTree(): RigIR {
	val order = flattenParamIds(materializedParameterTree())
	if (order.isEmpty()) return this
	val byId = parameters.associateBy { it.id }
	val ordered = order.mapNotNull { byId[it] }
	val seen = order.toSet()
	val missing = parameters.filter { it.id !in seen }
	val next = ordered + missing
	return if (next.map { it.id } == parameters.map { it.id }) this else copy(parameters = next)
}

/** Deletes parameter [id] everywhere, re-deriving [RigIR.renderRoot] once. */
public fun RigIR.withParameterDeleted(id: String): RigIR =
	withoutParameter(id).let { if (it === this) this else it.withDerivedRenderRoot() }

/** Deletes [ids] in order, re-deriving [RigIR.renderRoot] once after all tracks are removed. */
public fun RigIR.withParametersDeleted(ids: Iterable<String>, checkpoint: () -> Unit = {}): RigIR {
	var current = this
	for (id in ids) {
		checkpoint()
		current = current.withoutParameter(id)
	}
	checkpoint()
	return if (current === this) this else current.withDerivedRenderRoot()
}

private fun RigIR.withoutParameter(id: String): RigIR {
	val deleted = parameters.firstOrNull { it.id == id } ?: return this
	val keepValue = deleted.default
	fun <T> List<BlendBinding<T>>.dropParam(): List<BlendBinding<T>> =
		mapNotNull { binding ->
			if (binding.parameter == id) null
			else if (binding.limits.any { it.parameter == id }) binding.copy(limits = binding.limits.filterNot { it.parameter == id })
			else binding
		}

	val newMeshes = meshes.map { mesh ->
		val collapsed = mesh.offsets?.let { grid ->
			val next = grid.withAxisCollapsedRetainingConstant(id, keepValue, MeshOffsetsInterpolator)
			if (next === grid) grid else next.nullIfZeroConstant()
		}
		val scrubbed = mesh.channels.withAxisCollapsedLifting(id, keepValue)
		val nextShapes = mesh.shapes.dropParam()
		var infChanged = false
		val nextInfluences = if (mesh.influences.isEmpty()) mesh.influences else mesh.influences.map { inf ->
			var mult = inf.intensity
			var tracksChanged = false
			val nextTracks = ArrayList<KeyGrid<ChannelValue>>(inf.intensityChannels.size)
			for (track in inf.intensityChannels) {
				val collapsedTrack = track.withAxisCollapsedRetainingConstant(id, keepValue, ChannelValueInterpolator)
				if (collapsedTrack !== track) tracksChanged = true
				if (collapsedTrack.axes.isEmpty()) {
					val scalar = collapsedTrack.cells.firstOrNull()?.form as? ChannelValue.Scalar
					if (scalar != null) mult *= scalar.value
					tracksChanged = true
				} else {
					nextTracks.add(collapsedTrack)
				}
			}
			var modsChanged = false
			val nextMods = ArrayList<io.github.psd2live.format.model.IntensityModulator>(inf.intensityModulators.size)
			for (mod in inf.intensityModulators) {
				val collapsedTrack = mod.track?.withAxisCollapsedRetainingConstant(id, keepValue, ChannelValueInterpolator)
				val nextModShapes = mod.shapes.dropParam()
				if (collapsedTrack !== mod.track || nextModShapes.size != mod.shapes.size) modsChanged = true
				val resolvedBase: Float
				val resolvedTrack: KeyGrid<ChannelValue>?
				if (collapsedTrack != null && collapsedTrack.axes.isEmpty()) {
					resolvedBase = (collapsedTrack.cells.firstOrNull()?.form as? ChannelValue.Scalar)?.value ?: mod.base
					resolvedTrack = null
					modsChanged = true
				} else {
					resolvedBase = mod.base
					resolvedTrack = collapsedTrack
				}
				if (nextModShapes.isEmpty() && resolvedTrack == null) {
					mult *= resolvedBase
					modsChanged = true
				} else if (nextModShapes.isEmpty() && resolvedTrack != null) {
					nextTracks.add(resolvedTrack)
					tracksChanged = true
					modsChanged = true
				} else {
					nextMods.add(mod.copy(base = resolvedBase, track = resolvedTrack, shapes = nextModShapes))
				}
			}
			val nextLocalOffsets = inf.localOffsets?.let { grid ->
				val next = grid.withAxisCollapsedRetainingConstant(id, keepValue, MeshOffsetsInterpolator)
				if (next === grid) grid else next.nullIfZeroConstant()
			}
			val nextLocalShapes = inf.localShapes.dropParam()
			if (!tracksChanged && !modsChanged && nextLocalOffsets === inf.localOffsets && nextLocalShapes.size == inf.localShapes.size) {
				inf
			} else {
				infChanged = true
				inf.copy(
					intensity = mult,
					intensityChannels = nextTracks,
					intensityModulators = nextMods,
					localOffsets = nextLocalOffsets,
					localShapes = nextLocalShapes,
				)
			}
		}
		if (collapsed === mesh.offsets && scrubbed.channels === mesh.channels && nextShapes.size == mesh.shapes.size && !infChanged) {
			mesh
		} else {
			mesh.copy(
				offsets = collapsed,
				channels = scrubbed.channels,
				drawOrder = scrubbed.lifted.scalarOr(Channel.DRAW_ORDER, mesh.drawOrder),
				opacity = scrubbed.lifted.scalarOr(Channel.OPACITY, mesh.opacity),
				multiply = scrubbed.lifted.colorOr(Channel.MULTIPLY_COLOR, mesh.multiply),
				screen = scrubbed.lifted.colorOr(Channel.SCREEN_COLOR, mesh.screen),
				shapes = nextShapes,
				influences = nextInfluences,
			)
		}
	}

	val newBones = bones.map { bone ->
		val collapsed = bone.pivot?.let { grid ->
			val next = grid.withAxisCollapsedRetainingConstant(id, keepValue, PivotInterpolator)
			if (next === grid) grid else next.nullIfRestPivot(bone)
		}
		val nextShapes = bone.shapes.dropParam()
		if (collapsed === bone.pivot && nextShapes.size == bone.shapes.size) bone else bone.copy(pivot = collapsed, shapes = nextShapes)
	}

	val newSlices = surfaceSlices.map { slice ->
		val scrubbed = slice.channels.withAxisCollapsedLifting(id, keepValue)
		val nextShapes = slice.shapes.dropParam()
		if (scrubbed.channels === slice.channels && nextShapes.size == slice.shapes.size) {
			slice
		} else {
			slice.copy(
				channels = scrubbed.channels,
				drawOrder = scrubbed.lifted.scalarOr(Channel.DRAW_ORDER, slice.drawOrder),
				opacity = scrubbed.lifted.scalarOr(Channel.OPACITY, slice.opacity),
				multiply = scrubbed.lifted.colorOr(Channel.MULTIPLY_COLOR, slice.multiply),
				screen = scrubbed.lifted.colorOr(Channel.SCREEN_COLOR, slice.screen),
				shapes = nextShapes,
			)
		}
	}

	val newDeformers = deformers.map { deformer ->
		val scrubbed = deformer.channels.withAxisCollapsedLifting(id, keepValue)
		when (deformer) {
			is Deformer.Warp -> {
				val collapsed = deformer.lattice?.withAxisCollapsedRetainingConstant(id, keepValue, LatticePointsInterpolator)
				val nextShapes = deformer.shapes.dropParam()
				if (collapsed === deformer.lattice && scrubbed.channels === deformer.channels && nextShapes.size == deformer.shapes.size) {
					deformer
				} else {
					deformer.copy(
						lattice = collapsed,
						channels = scrubbed.channels,
						opacity = scrubbed.lifted.scalarOr(Channel.OPACITY, deformer.opacity),
						multiply = scrubbed.lifted.colorOr(Channel.MULTIPLY_COLOR, deformer.multiply),
						screen = scrubbed.lifted.colorOr(Channel.SCREEN_COLOR, deformer.screen),
						shapes = nextShapes,
					)
				}
			}
			is Deformer.Rotation -> {
				val collapsed = deformer.pivot?.withAxisCollapsedRetainingConstant(id, keepValue, PivotInterpolator)
				val nextShapes = deformer.shapes.dropParam()
				if (collapsed === deformer.pivot && scrubbed.channels === deformer.channels && nextShapes.size == deformer.shapes.size) {
					deformer
				} else {
					deformer.copy(
						pivot = collapsed,
						channels = scrubbed.channels,
						opacity = scrubbed.lifted.scalarOr(Channel.OPACITY, deformer.opacity),
						multiply = scrubbed.lifted.colorOr(Channel.MULTIPLY_COLOR, deformer.multiply),
						screen = scrubbed.lifted.colorOr(Channel.SCREEN_COLOR, deformer.screen),
						flipX = scrubbed.lifted.flagOr(Channel.FLIP_X, deformer.flipX),
						flipY = scrubbed.lifted.flagOr(Channel.FLIP_Y, deformer.flipY),
						shapes = nextShapes,
					)
				}
			}
		}
	}

	val newParts = parts.map { part ->
		val scrubbed = part.channels.withAxisCollapsedLifting(id, keepValue)
		val nextShapes = part.shapes.dropParam()
		if (scrubbed.channels === part.channels && nextShapes.size == part.shapes.size) {
			part
		} else {
			val kept = scrubbed.withFractionalDrawOrderKept()
			part.copy(
				channels = kept.channels,
				drawOrder = kept.lifted.integralDrawOrderOrNull() ?: part.drawOrder,
				composite = part.composite.copy(
					opacity = kept.lifted.scalarOr(Channel.OPACITY, part.composite.opacity),
					multiply = kept.lifted.colorOr(Channel.MULTIPLY_COLOR, part.composite.multiply),
					screen = kept.lifted.colorOr(Channel.SCREEN_COLOR, part.composite.screen),
				),
				shapes = nextShapes,
			)
		}
	}

	val newGlues = glues.map { glue ->
		val scrubbed = glue.channels.withAxisCollapsedLifting(id, keepValue)
		if (scrubbed.channels === glue.channels) {
			glue
		} else {
			glue.copy(
				channels = scrubbed.channels,
				intensity = scrubbed.lifted.scalarOr(Channel.GLUE_INTENSITY, glue.intensity),
			)
		}
	}

	return copy(
		parameters = parameters.filterNot { it.id == id },
		parameterLinks = parameterLinks.filterNot { it.horizontal == id || it.vertical == id },
		parameterTree = removeParameterLeaf(parameterTree, id),
		meshes = newMeshes,
		deformers = newDeformers,
		parts = newParts,
		glues = newGlues,
		bones = newBones,
		surfaceSlices = newSlices,
	)
}

private fun CollapsedChannels.withFractionalDrawOrderKept(): CollapsedChannels {
	if (!lifted.hasFractionalDrawOrder()) return this
	val constantTrack = KeyGrid.single(lifted[Channel.DRAW_ORDER]!!)
	return CollapsedChannels(channels + (Channel.DRAW_ORDER to constantTrack), lifted)
}

private fun KeyGrid<MeshOffsets>.nullIfZeroConstant(): KeyGrid<MeshOffsets>? {
	if (axes.isNotEmpty()) return this
	val deltas = cells.singleOrNull()?.form?.deltas?.shared() ?: return null
	return if (deltas.all { abs(it) <= 1e-6f }) null else this
}

private fun KeyGrid<Pivot>.nullIfRestPivot(bone: Bone): KeyGrid<Pivot>? {
	if (axes.isNotEmpty()) return this
	val pivot = cells.singleOrNull()?.form ?: return null
	val isRest =
		abs(pivot.x - bone.restX) <= 1e-6f &&
			abs(pivot.y - bone.restY) <= 1e-6f &&
			abs(pivot.angle) <= 1e-6f &&
			abs(pivot.scale - 1f) <= 1e-6f
	return if (isRest) null else this
}

private fun removeParameterLeaf(nodes: List<ParameterNode>, id: String): List<ParameterNode> =
	nodes.mapNotNull { node ->
		when (node) {
			is ParameterNode.Param -> if (node.id == id) null else node
			is ParameterNode.Group -> node.copy(children = removeParameterLeaf(node.children, id))
		}
	}

private fun interface LocalPointMap {
	fun map(x: Float, y: Float, out: FloatArray)
}

private fun restWarpMapper(warp: Deformer.Warp, defaultValue: (String) -> Float): LocalPointMap? {
	val points = warpControlPointsAt(warp.lattice, defaultValue) ?: return null
	val cols = warp.columns
	val rows = warp.rows
	val bilinear = warp.bilinear
	val scratch = FloatArray(2)
	return LocalPointMap { x, y, out ->
		warpApply(points, cols, rows, bilinear, x, y, scratch, 0)
		out[0] = scratch[0]
		out[1] = scratch[1]
	}
}

private fun restRotationMapper(rotation: Deformer.Rotation, defaultValue: (String) -> Float): LocalPointMap? {
	val form = rotationFormAt(rotation.pivot, defaultValue) ?: return null
	val xform = rotationXform(
		rotation.baseAngle + form.angle,
		form.scale,
		rotation.channels.flagAt(Channel.FLIP_X, rotation.flipX, defaultValue),
		rotation.channels.flagAt(Channel.FLIP_Y, rotation.flipY, defaultValue),
		form.x,
		form.y,
	)
	return LocalPointMap { x, y, out -> xform.apply(x, y, out, 0) }
}

private fun restLocalMapper(deformer: Deformer, defaultValue: (String) -> Float): LocalPointMap? =
	when (deformer) {
		is Deformer.Warp -> restWarpMapper(deformer, defaultValue)
		is Deformer.Rotation -> restRotationMapper(deformer, defaultValue)
	}

private fun mapInterleaved(points: Floats, mapper: LocalPointMap): Floats {
	val src = points.shared()
	val out = FloatArray(src.size)
	val scratch = FloatArray(2)
	for (i in 0 until src.size / 2) {
		mapper.map(src[i * 2], src[i * 2 + 1], scratch)
		out[i * 2] = scratch[0]
		out[i * 2 + 1] = scratch[1]
	}
	return Floats.wrap(out)
}

private fun mapDeltas(base: Floats, deltas: Floats, mapper: LocalPointMap): Floats {
	val b = base.shared()
	val d = deltas.shared()
	val out = FloatArray(d.size)
	val scratchBase = FloatArray(2)
	val scratchAbs = FloatArray(2)
	val count = minOf(b.size, d.size) / 2
	for (i in 0 until count) {
		val bx = b[i * 2]
		val by = b[i * 2 + 1]
		mapper.map(bx, by, scratchBase)
		mapper.map(bx + d[i * 2], by + d[i * 2 + 1], scratchAbs)
		out[i * 2] = scratchAbs[0] - scratchBase[0]
		out[i * 2 + 1] = scratchAbs[1] - scratchBase[1]
	}
	return Floats.wrap(out)
}

private fun Deformer.reparentedTo(newParent: String?): Deformer =
	when (this) {
		is Deformer.Warp -> copy(parent = newParent)
		is Deformer.Rotation -> copy(parent = newParent)
	}

private fun mapMeshThrough(mesh: Mesh, grandParent: String?, mapper: LocalPointMap?): Mesh {
	val geo = mesh.geometry
	if (mapper == null || geo == null) {
		return mesh.copy(parent = grandParent)
	}
	val newBase = mapInterleaved(geo.positions, mapper)
	val newGrid = mesh.offsets?.let { grid ->
		KeyGrid(grid.axes, grid.cells.map { cell -> KeyCell(cell.coordinate, MeshOffsets(mapDeltas(geo.positions, cell.form.deltas, mapper))) })
	}
	val newBlends = mesh.shapes.map { binding ->
		binding.copy(
			shapes = binding.shapes.map { shape ->
				shape?.let {
					MeshShape(mapDeltas(geo.positions, it.deltas, mapper), it.drawOrder, it.opacity, it.multiply, it.screen)
				}
			},
		)
	}
	return mesh.copy(
		parent = grandParent,
		geometry = MeshGeometry(newBase, geo.uvs, geo.indices),
		offsets = newGrid,
		shapes = newBlends,
	)
}

private fun mapDeformerThrough(
	deformer: Deformer,
	grandParent: String?,
	mapper: LocalPointMap?,
	deletedRotation: Deformer.Rotation?,
	defaultValue: (String) -> Float,
): Deformer {
	val reparented = deformer.reparentedTo(grandParent)
	if (mapper == null) return reparented
	return when (reparented) {
		is Deformer.Warp -> {
			val grid = reparented.lattice ?: return reparented
			reparented.copy(
				lattice = KeyGrid(
					grid.axes,
					grid.cells.map { cell -> KeyCell(cell.coordinate, LatticePoints(mapInterleaved(cell.form.points, mapper))) },
				),
				shapes = reparented.shapes.map { binding ->
					binding.copy(
						shapes = binding.shapes.map { shape ->
							shape?.let { LatticeShape(mapInterleaved(it.points, mapper), it.opacity, it.multiply, it.screen) }
						},
					)
				},
			)
		}
		is Deformer.Rotation -> {
			val rest = deletedRotation?.let { rotationFormAt(it.pivot, defaultValue) }
			val parentFlipY = deletedRotation?.let { it.channels.flagAt(Channel.FLIP_Y, it.flipY, defaultValue) } == true
			val parentAngle = (deletedRotation?.baseAngle ?: 0f) + (rest?.angle ?: 0f) + (if (parentFlipY) 180f else 0f)
			val parentScale = rest?.scale ?: 1f
			val grid = reparented.pivot
			reparented.copy(
				baseAngle = parentAngle + reparented.baseAngle,
				pivot = grid?.let {
					KeyGrid(
						it.axes,
						it.cells.map { cell ->
							val scratch = FloatArray(2)
							mapper.map(cell.form.x, cell.form.y, scratch)
							KeyCell(cell.coordinate, Pivot(scratch[0], scratch[1], cell.form.angle, cell.form.scale * parentScale))
						},
					)
				},
				shapes = reparented.shapes.map { binding ->
					binding.copy(
						shapes = binding.shapes.map { shape ->
							shape?.let {
								val scratch = FloatArray(2)
								mapper.map(it.x, it.y, scratch)
								PivotShape(scratch[0], scratch[1], it.angle, it.scale * parentScale, it.flipX, it.flipY, it.opacity, it.multiply, it.screen)
							}
						},
					)
				},
			)
		}
	}
}

/** Deletes deformer [id] by unwrapping it: child deformers and meshes re-home to its parent with rest geometry baked. */
public fun RigIR.withDeformerDeleted(id: String): RigIR {
	val deformer = deformers.firstOrNull { it.id == id } ?: return this
	val grandParent = deformer.parent
	val defaults = parameters.associate { it.id to it.default }
	val defaultValue: (String) -> Float = { defaults[it] ?: 0f }
	val mapper = restLocalMapper(deformer, defaultValue)
	val deletedRotation = deformer as? Deformer.Rotation
	val updatedDeformers = deformers.filter { it.id != id }.map { other ->
		if (other.parent == id) mapDeformerThrough(other, grandParent, mapper, deletedRotation, defaultValue) else other
	}
	val updatedMeshes = meshes.map { mesh ->
		val baseMesh = if (mesh.parent == id) mapMeshThrough(mesh, grandParent, mapper) else mesh
		if (baseMesh.influences.none { (it.source as? InfluenceSource.DeformerChain)?.deformerId == id }) {
			baseMesh
		} else {
			val origPositions = mesh.geometry?.positions
			baseMesh.copy(
				influences = baseMesh.influences.map { inf ->
					val src = inf.source
					if (src is InfluenceSource.DeformerChain && src.deformerId == id) {
						if (mapper == null) {
							inf.copy(source = InfluenceSource.DeformerChain(grandParent))
						} else {
							val oldRestBase: Floats? = inf.sourceRestPositions ?: origPositions?.let { pos ->
								val sparse = inf.vertexIndices.shared()
								if (sparse.isEmpty()) pos
								else {
									val p = pos.shared()
									val out = FloatArray(sparse.size * 2)
									for (i in sparse.indices) {
										val v = sparse[i]
										if (v >= 0 && v * 2 + 1 < p.size) {
											out[i * 2] = p[v * 2]
											out[i * 2 + 1] = p[v * 2 + 1]
										}
									}
									Floats.wrap(out)
								}
							}
							val restPos = when {
								inf.sourceRestPositions != null -> mapInterleaved(inf.sourceRestPositions!!, mapper)
								mesh.parent != id && oldRestBase != null -> mapInterleaved(oldRestBase, mapper)
								else -> null
							}
							val localOffsets = inf.localOffsets?.let { grid ->
								if (oldRestBase == null) grid
								else KeyGrid(
									grid.axes,
									grid.cells.map { cell ->
										KeyCell(cell.coordinate, MeshOffsets(mapDeltas(oldRestBase, cell.form.deltas, mapper)))
									},
								)
							}
							val localShapes = if (oldRestBase == null || inf.localShapes.isEmpty()) {
								inf.localShapes
							} else {
								inf.localShapes.map { binding ->
									binding.copy(
										shapes = binding.shapes.map { shape ->
											shape?.let {
												MeshShape(
													mapDeltas(oldRestBase, it.deltas, mapper),
													it.drawOrder,
													it.opacity,
													it.multiply,
													it.screen,
												)
											}
										},
									)
								}
							}
							inf.copy(
								source = InfluenceSource.DeformerChain(grandParent),
								sourceRestPositions = restPos,
								localOffsets = localOffsets,
								localShapes = localShapes,
							)
						}
					} else inf
				},
			)
		}
	}
	val updatedBones = bones.map { bone ->
		if (bone.parent != id) bone
		else if (mapper == null) bone.copy(parent = grandParent)
		else {
			val rest = deletedRotation?.let { rotationFormAt(it.pivot, defaultValue) }
			val parentFlipY = deletedRotation?.let { it.channels.flagAt(Channel.FLIP_Y, it.flipY, defaultValue) } == true
			val parentAngle = (deletedRotation?.baseAngle ?: 0f) + (rest?.angle ?: 0f) + (if (parentFlipY) 180f else 0f)
			val parentScale = rest?.scale ?: 1f
			val scratch = FloatArray(2)
			mapper.map(bone.restX, bone.restY, scratch)
			val mappedRestX = scratch[0]
			val mappedRestY = scratch[1]
			val mappedPivot = when {
				bone.pivot != null -> bone.pivot!!.let { grid ->
					KeyGrid(grid.axes, grid.cells.map { cell ->
						mapper.map(cell.form.x, cell.form.y, scratch)
						KeyCell(cell.coordinate, Pivot(scratch[0], scratch[1], cell.form.angle, cell.form.scale * parentScale))
					})
				}
				abs(parentScale - 1f) > 1e-6f -> KeyGrid.single(Pivot(mappedRestX, mappedRestY, 0f, parentScale))
				else -> null
			}
			val mappedShapes = bone.shapes.map { binding ->
				binding.copy(
					shapes = binding.shapes.map { shape ->
						shape?.let {
							mapper.map(it.x, it.y, scratch)
							PivotShape(
								scratch[0],
								scratch[1],
								it.angle,
								it.scale * parentScale,
								it.flipX,
								it.flipY,
								it.opacity,
								it.multiply,
								it.screen,
							)
						}
					},
				)
			}
			bone.copy(
				parent = grandParent,
				restX = mappedRestX,
				restY = mappedRestY,
				restAngle = parentAngle + bone.restAngle,
				length = bone.length * parentScale,
				pivot = mappedPivot,
				shapes = mappedShapes,
			)
		}
	}
	return copy(deformers = updatedDeformers, meshes = updatedMeshes, bones = updatedBones).withDerivedRenderRoot()
}

private fun RigIR.containsOrgChild(child: ChildRef): Boolean =
	child in rootChildren || parts.any { child in it.children }

private fun List<ChildRef>.withChildInsertedBefore(child: ChildRef, before: ChildRef?): List<ChildRef> {
	val result = toMutableList()
	val insertAt = before?.let { result.indexOf(it) }?.takeIf { it >= 0 } ?: result.size
	result.add(insertAt, child)
	return result
}

/** Moves org child [child] under [newParentId] (null = root) before [before] (null = append). */
public fun RigIR.withOrgChildMoved(child: ChildRef, newParentId: String?, before: ChildRef?): RigIR {
	if (!containsOrgChild(child)) return this
	if (child is ChildRef.PartRef && newParentId != null && newParentId in partSelfAndDescendants(child.id)) return this
	val detachedRoot = rootChildren.filter { it != child }
	val detachedParts = parts.map { part -> if (child in part.children) part.copy(children = part.children - child) else part }
	val newRoot: List<ChildRef>
	val newParts: List<Part>
	if (newParentId == null) {
		newRoot = detachedRoot.withChildInsertedBefore(child, before)
		newParts = detachedParts
	} else {
		newRoot = detachedRoot
		newParts = detachedParts.map { part ->
			if (part.id == newParentId) part.copy(children = part.children.withChildInsertedBefore(child, before)) else part
		}
	}
	if (newRoot == rootChildren && newParts == parts) return this
	return copy(rootChildren = newRoot, parts = newParts).withDerivedRenderRoot()
}

/**
 * [placement]'s inverse as a 2x3 affine `(m00, m01, m02, m10, m11, m12)` mapping page pixels back to
 * tile pixels, or null when either scale is zero.
 */
public fun inversePlacementAffine(placement: TilePlacement): FloatArray? {
	if (placement.scaleX == 0f || placement.scaleY == 0f) return null
	val radians = placement.rotation.toDouble() * PI / 180.0
	val cosine = cos(radians)
	val sine = sin(radians)
	val m00 = (cosine / placement.scaleX).toFloat()
	val m01 = (sine / placement.scaleX).toFloat()
	val m10 = (-sine / placement.scaleY).toFloat()
	val m11 = (cosine / placement.scaleY).toFloat()
	return floatArrayOf(
		m00,
		m01,
		-(m00 * placement.x + m01 * placement.y),
		m10,
		m11,
		-(m10 * placement.x + m11 * placement.y),
	)
}
