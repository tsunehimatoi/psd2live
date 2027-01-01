package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.EPS_KEY
import io.github.psd2live.format.eval.cellsByLinearIndex
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.flagAt
import io.github.psd2live.format.eval.gridCorners
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.rotationFormAt
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.IntensityModulator
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.PartShape
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.SurfaceSlice
import kotlin.math.abs

/**
 * The generated rig's blend shapes put the way Cubism takes them. Cubism adds a blend shape only on a parameter of the
 * blend shape kind, and such a parameter keys no keyforms: a blend shape on an ordinary parameter is not something a
 * moc3 or cmo3 can say, and the Cubism runtime draws it wrong. So each parameter the generated blend shapes ride is
 *
 * - keyed by blend shapes alone, resting at 0 with every shape's rest key there: it becomes a blend shape parameter;
 * - or also an axis of some keyform grid (the head's angles, the eyes' and mouth's openness, the gaze, the brows): its
 *   shapes become keyforms. Where the mesh's grid stays small they fold into it, as keys of their own on its axes -
 *   exactly, since a shape's weight is linear between its keys and its limit linear between its points. The rest go,
 *   as Live2D rigs carry such motions, to warps of the mesh's own between it and its parent: the head's turn in one,
 *   the other couplings in as few as keep each warp's keyforms few, each warp's lattice fitted to the shapes' moves.
 *
 * Opacity and color the shapes change fold into the object's channel tracks, which cost no vertices.
 */
class BlendShapeLowering(
	private val carrierName: (head: Boolean, meshName: String) -> String,
	private val checkpoint: () -> Unit = {},
) {
	/** Most keyforms a mesh's grid takes folded shapes into, and most vertex values over all of them. */
	private val MESH_CELLS = 256
	private val MESH_VALUES = 120_000
	/** Hard upper bound on any lowered keyform grid to prevent 32-bit Int overflow or OOM. */
	private val MAX_LOWERED_CELLS = 65_536L
	/** Most keyforms one carrying warp takes; and its lattice, cells a side. */
	private val WARP_CELLS = 64
	private val LATTICE = 8
	/** Most of a mesh's own keyforms whose vertices a warp is fitted at. */
	private val SAMPLED_CELLS = 32
	private val HEAD = setOf("ParamAngleX", "ParamAngleY", "ParamAngleZ")

	fun lawful(generated: RigIR): RigIR {
		checkpoint()
		val isBlend = generated.parameters.associate { it.id to it.blend }
		val defaults = generated.parameters.associate { it.id to it.default }
		val model = generated.copy(meshes = generated.meshes.map { d ->
			if (d.shapes.isEmpty() || d.shapes.all { isBlend[it.parameter] == true }) d
			else {
				val order = d.channels.scalarAt(Channel.DRAW_ORDER, d.drawOrder, { id -> defaults[id] ?: 0f })
				if (d.shapes.all { b -> isBlend[b.parameter] == true || b.shapes.all { it == null || it.drawOrder == order } }) d
				else d.copy(shapes = d.shapes.map { b ->
					if (isBlend[b.parameter] == true) b
					else b.copy(shapes = b.shapes.map { f -> f?.let {
						MeshShape(it.deltas, order, it.opacity, it.multiply, it.screen) } })
				})
			}
		})
		val axes = gridParameters(model)
		val bindings = model.meshes.flatMap { it.shapes } +
			model.meshes.flatMap { m -> m.influences.flatMap { it.localShapes } } +
			model.meshes.flatMap { m -> m.influences.flatMap { inf -> inf.intensityModulators.flatMap { it.shapes } } } +
			model.deformers.flatMap { d -> if (d is Deformer.Warp) d.shapes else if (d is Deformer.Rotation) d.shapes else emptyList() } +
			model.bones.flatMap { it.shapes } +
			model.surfaceSlices.flatMap { it.shapes } +
			model.parts.flatMap { it.shapes }
		val ordinary = bindings.filter { isBlend[it.parameter] != true }
		if (ordinary.isEmpty()) return if (model.meshes.indices.all { model.meshes[it] === generated.meshes[it] }) generated else model
		val retyped = ordinary.groupBy { it.parameter }.filter { (id, ridden) ->
			id !in axes && id in isBlend && (defaults[id] ?: 0f) == 0f && ridden.all { b -> abs(b.keys[b.neutralIndex]) < EPS_KEY }
		}.keys
		val folded = ordinary.map { it.parameter }.toSet() - retyped
		val value = { id: String -> defaults[id] ?: 0f }
		val ranges = model.parameters.associate { it.id to (it.min to it.max) }
		val carriers = ArrayList<Deformer.Warp>()
		val partOf = model.deformers.associate { it.id to it.part }
		val meshes = model.meshes.map { d ->
			checkpoint()
			val withInfluences = if (d.influences.none { inf ->
				inf.localShapes.any { it.parameter in folded } ||
					inf.intensityModulators.any { mod -> mod.shapes.any { it.parameter in folded } }
			}) d else d.copy(
				influences = foldInfluences(d.influences, d.geometry?.positions?.size ?: 0, folded, value, ranges),
			)
			if (withInfluences.shapes.none { it.parameter in folded }) withInfluences
			else foldMesh(withInfluences, folded, value, ranges, partOf[withInfluences.parent]) { id ->
				generateSequence(1) { it + 1 }.map { n -> if (n == 1) id else "${id}_$n" }
					.first { c -> model.deformers.none { it.id == c } && carriers.none { it.id == c } }
			}.also { (_, warps) -> carriers += warps }.first
		}
		val deformers = model.deformers.map { d ->
			when {
				d is Deformer.Warp && d.shapes.any { it.parameter in folded } -> foldWarp(d, folded, value, ranges)
				d is Deformer.Rotation && d.shapes.any { it.parameter in folded } -> foldRotation(d, folded, value, ranges)
				else -> d
			}
		} + carriers
		val bones = if (model.bones.none { b -> b.shapes.any { it.parameter in folded } }) model.bones else {
			model.bones.map { b -> if (b.shapes.any { it.parameter in folded }) foldBone(b, folded, value, ranges) else b }
		}
		val surfaceSlices = if (model.surfaceSlices.none { s -> s.shapes.any { it.parameter in folded } }) model.surfaceSlices else {
			model.surfaceSlices.map { s -> if (s.shapes.any { it.parameter in folded }) foldSurfaceSlice(s, folded, value, ranges) else s }
		}
		val foldedPartChannels = HashMap<String, Channels>()
		val parts = if (model.parts.none { p -> p.shapes.any { it.parameter in folded } }) model.parts else {
			model.parts.map { p ->
				if (p.shapes.none { it.parameter in folded }) p
				else foldPart(p, folded, value, ranges).also { updated -> foldedPartChannels[updated.id] = updated.channels }
			}
		}
		val renderRoot = if (foldedPartChannels.isEmpty()) model.renderRoot else syncRenderGroupChannels(model.renderRoot, foldedPartChannels)
		return model.copy(
			parameters = model.parameters.map { p ->
				if (p.id !in retyped) p
				else {
					val merged = (p.keys?.shared()?.toList().orEmpty() + bindings.filter { it.parameter == p.id }.flatMap { it.keys.shared().toList() })
						.distinct().sorted()
					p.copy(blend = true, keys = Floats.wrap(merged.toFloatArray()))
				}
			},
			parts = parts,
			deformers = deformers,
			meshes = meshes,
			renderRoot = renderRoot,
			bones = bones,
			surfaceSlices = surfaceSlices,
		)
	}

	/** Every parameter some keyform grid has as an axis. */
	private fun gridParameters(model: RigIR): Set<String> = buildSet {
		fun add(grid: KeyGrid<*>?) { grid?.axes?.forEach { add(it.parameter) } }
		fun add(channels: Channels) { channels.values.forEach(::add) }
		fun addGroup(group: RenderGroup) {
			add(group.channels)
			for (child in group.children) if (child is RenderGroup) addGroup(child)
		}
		for (d in model.meshes) {
			add(d.offsets); add(d.channels)
			for (inf in d.influences) {
				inf.intensityChannels.forEach(::add)
				inf.intensityModulators.forEach { add(it.track) }
				add(inf.localOffsets)
			}
		}
		for (b in model.bones) add(b.pivot)
		for (s in model.surfaceSlices) add(s.channels)
		for (d in model.deformers) when (d) {
			is Deformer.Warp -> { add(d.lattice); add(d.channels) }
			is Deformer.Rotation -> { add(d.pivot); add(d.channels) }
		}
		for (p in model.parts) add(p.channels)
		for (g in model.glues) add(g.channels)
		addGroup(model.renderRoot)
	}

	/** The weight each key of [binding] adds at the pose [value]: linear between its keys, held past its ends, times its limit. */
	private fun weights(binding: BlendBinding<*>, value: (String) -> Float): List<Pair<Int, Float>> {
		val keys = binding.keys
		if (keys.size < 2) return emptyList()
		val limit = binding.limits.minOfOrNull { l ->
			val x = value(l.parameter); val points = l.points
			when {
				points.isEmpty() -> 1f
				x <= points.first().value -> points.first().weight
				x >= points.last().value -> points.last().weight
				else -> points.zipWithNext().first { (_, b) -> x <= b.value }.let { (a, b) ->
					if (b.value - a.value <= 0f) b.weight else a.weight + (b.weight - a.weight) * (x - a.value) / (b.value - a.value)
				}
			}
		} ?: 1f
		if (limit <= 0f) return emptyList()
		val x = value(binding.parameter)
		var lower = 0
		while (lower + 1 < keys.size && keys[lower + 1] <= x) lower++
		val fraction = when {
			x <= keys[0] || lower + 1 >= keys.size -> 0f
			else -> (x - keys[lower]) / (keys[lower + 1] - keys[lower]).coerceAtLeast(1e-9f)
		}
		return listOf(lower to (1f - fraction) * limit, lower + 1 to fraction * limit)
			.filter { (k, w) -> k < keys.size && k != binding.neutralIndex && w > 0f }
	}

	/** [axes] with each of [bindings]' parameters and limit parameters keyed at the shapes' keys and the limits' points. */
	private fun mergedAxes(axes: List<KeyAxis>, bindings: List<BlendBinding<*>>, ranges: Map<String, Pair<Float, Float>>): List<KeyAxis> {
		val keys = LinkedHashMap<String, MutableList<Float>>()
		for (axis in axes) keys[axis.parameter] = axis.keys.toArray().toMutableList()
		for (b in bindings) {
			keys.getOrPut(b.parameter) { mutableListOf() } += b.keys.shared().toList()
			for (l in b.limits) keys.getOrPut(l.parameter) { mutableListOf() } += l.points.map { it.value }
		}
		return keys.map { (id, values) ->
			// Keys closer than the grid's snapping are one key; an axis's own keys win. A new axis spans the parameter's
			// range, as a grid draws nothing past its ends and shapes and limits hold past theirs.
			val own = axes.firstOrNull { it.parameter == id }?.keys?.shared()?.toList()
			val merged = ArrayList(own.orEmpty())
			val range = if (own == null) ranges[id] else null
			range?.let { (min, max) -> values += listOf(min, max) }
			for (v in values.sorted()) if (merged.none { abs(it - v) < EPS_KEY * 2 }) merged += v
			// The last key must still cover the upper bound at the evaluator's narrower snap tolerance.
			if (range != null && range.second >= merged.last() + EPS_KEY) merged += range.second
			KeyAxis(id, Floats.wrap(merged.sorted().toFloatArray()))
		}
	}

	private fun cellCount(axes: List<KeyAxis>): Long {
		var n = 1L
		for (a in axes) {
			val size = a.keys.size.toLong()
			if (size <= 0L) return 0L
			if (n > Long.MAX_VALUE / size) return Long.MAX_VALUE
			n *= size
		}
		return n
	}

	/** Every cell of a full grid over [axes], with the pose at it; parameters off the axes at their defaults. */
	private fun <T> cells(axes: List<KeyAxis>, value: (String) -> Float, form: ((String) -> Float) -> T): List<KeyCell<T>> {
		val total = cellCount(axes)
		require(total in 0L..MAX_LOWERED_CELLS) {
			"BlendShapeLowering keyform grid over ${axes.map { it.parameter }} requires $total cells (limit $MAX_LOWERED_CELLS)"
		}
		val count = total.toInt()
		return (0 until count).map { linear ->
			checkpoint()
			var rest = linear
			val coordinate = IntArray(axes.size) { i -> (rest % axes[i].keys.size).also { rest /= axes[i].keys.size } }
			val at = HashMap<String, Float>(axes.size * 2)
			for (i in axes.indices) at[axes[i].parameter] = axes[i].keys[coordinate[i]]
			KeyCell(Ints.wrap(coordinate), form { id -> at[id] ?: value(id) })
		}
	}

	/** What [bindings] add to [rest] at [pose]: each active key's form less the rest, by its weight. */
	private fun <S> addedForm(bindings: List<BlendBinding<S>>, pose: (String) -> Float, part: (S) -> FloatArray, rest: FloatArray): FloatArray {
		val out = FloatArray(rest.size)
		for (b in bindings) for ((k, w) in weights(b, pose)) {
			val v = part(b.shapes[k] ?: continue)
			for (i in out.indices) out[i] += w * (v.getOrElse(i) { 0f } - rest[i])
		}
		return out
	}

	private fun <S> foldChannelTracks(
		initial: Channels,
		fold: List<BlendBinding<S>>,
		value: (String) -> Float,
		ranges: Map<String, Pair<Float, Float>>,
		staticDrawOrder: Float? = null,
		drawOrderOf: ((S) -> Float)? = null,
		staticOpacity: Float,
		opacityOf: (S) -> Float,
		staticMultiply: Rgb,
		multiplyOf: (S) -> Rgb,
		staticScreen: Rgb,
		screenOf: (S) -> Rgb,
	): Channels {
		var channels = initial
		fun affecting(part: (S) -> FloatArray, rest: FloatArray): List<BlendBinding<S>> =
			fold.filter { b -> b.shapes.any { f -> f != null && part(f).withIndex().any { (i, v) -> abs(v - rest[i]) > 1e-3f } } }

		fun scalar(channel: Channel, static: Float, part: (S) -> Float) {
			val rest = floatArrayOf(initial.scalarAt(channel, static, value))
			val parts = { f: S -> floatArrayOf(part(f)) }
			val active = affecting(parts, rest)
			if (active.isEmpty()) return
			val a = mergedAxes(channels[channel]?.axes.orEmpty(), active, ranges)
			val before = channels
			channels = channels + (channel to KeyGrid(a, cells(a, value) { pose ->
				ChannelValue.Scalar(before.scalarAt(channel, static, pose) + addedForm(active, pose, parts, rest)[0])
			}))
		}

		fun color(channel: Channel, static: Rgb, part: (S) -> Rgb) {
			val restColor = initial.colorAt(channel, static, value)
			val rest = floatArrayOf(restColor.red, restColor.green, restColor.blue)
			val parts = { f: S -> part(f).let { floatArrayOf(it.red, it.green, it.blue) } }
			val active = affecting(parts, rest)
			if (active.isEmpty()) return
			val a = mergedAxes(channels[channel]?.axes.orEmpty(), active, ranges)
			val before = channels
			channels = channels + (channel to KeyGrid(a, cells(a, value) { pose ->
				val base = before.colorAt(channel, static, pose)
				val add = addedForm(active, pose, parts, rest)
				ChannelValue.Color(Rgb(base.red + add[0], base.green + add[1], base.blue + add[2]))
			}))
		}

		if (staticDrawOrder != null && drawOrderOf != null) {
			scalar(Channel.DRAW_ORDER, staticDrawOrder, drawOrderOf)
		}
		scalar(Channel.OPACITY, staticOpacity, opacityOf)
		color(Channel.MULTIPLY_COLOR, staticMultiply, multiplyOf)
		color(Channel.SCREEN_COLOR, staticScreen, screenOf)
		return channels
	}

	private fun foldMesh(d: Mesh, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>, part: String?,
	                     unique: (String) -> String): Pair<Mesh, List<Deformer.Warp>> {
		val (fold, keep) = d.shapes.partition { it.parameter in folded }
		val channels = foldChannelTracks(
			initial = d.channels,
			fold = fold,
			value = value,
			ranges = ranges,
			staticDrawOrder = d.drawOrder,
			drawOrderOf = { it.drawOrder },
			staticOpacity = d.opacity,
			opacityOf = { it.opacity },
			staticMultiply = d.multiply,
			multiplyOf = { it.multiply },
			staticScreen = d.screen,
			screenOf = { it.screen },
		)
		val mesh = d.geometry ?: return d.copy(channels = channels, shapes = keep) to emptyList()
		val size = mesh.positions.size
		val restDeltas = meshGridDefaultDeltas(d, value) ?: FloatArray(size)
		val geoFold = fold.filter { b ->
			b.shapes.any { f -> f != null && f.deltas.shared().withIndex().any { (i, v) -> abs(v - restDeltas.getOrElse(i) { 0f }) > 1e-5f } }
		}
		if (geoFold.isEmpty()) return d.copy(channels = channels, shapes = keep) to emptyList()
		val head = geoFold.filter { it.parameter in HEAD }
		val groups = (geoFold - head.toSet()).groupBy { it.parameter }.values.map { it.toMutableList() }
		val own = d.offsets?.axes.orEmpty()
		val channelAxes = channels.values.flatMap { it.axes }.filter { a -> own.none { it.parameter == a.parameter } }
			.distinctBy { it.parameter }
		val inMesh = ArrayList<BlendBinding<MeshShape>>()
		val toWarps = ArrayList<List<BlendBinding<MeshShape>>>()
		for (g in groups + listOf(head).filter { it.isNotEmpty() }) {
			val axes = mergedAxes(own + channelAxes, inMesh + g, ranges)
			if (cellCount(axes) <= MESH_CELLS && cellCount(axes) * size <= MESH_VALUES) inMesh += g else toWarps += g
		}
		val packed = ArrayList<MutableList<BlendBinding<MeshShape>>>()
		for (g in toWarps) {
			val into = packed.firstOrNull { p -> p.none { it.parameter in HEAD } && g.none { it.parameter in HEAD } &&
				cellCount(mergedAxes(emptyList(), p + g, ranges)) <= WARP_CELLS }
			if (into != null) into += g else packed += g.toMutableList()
		}
		packed.sortBy { p -> if (p.any { it.parameter in HEAD }) 0 else 1 }
		var geometry = d.offsets
		if (inMesh.isNotEmpty()) {
			val axes = mergedAxes(own, inMesh, ranges)
			geometry = KeyGrid(axes, cells(axes, value) { pose ->
				val base = d.offsets?.let { grid -> gridAt(grid, pose) { it.deltas.shared() } } ?: FloatArray(size)
				val add = addedForm(inMesh, pose, { it.deltas.shared() }, restDeltas)
				meshOffsets(FloatArray(size) { i -> base.getOrElse(i) { 0f } + add[i] })
			})
		}
		val updated = d.copy(offsets = geometry, channels = channels, shapes = keep)
		if (packed.isEmpty()) return updated to emptyList()
		return carried(updated, packed, restDeltas, value, ranges, part, unique)
	}

	private fun foldInfluences(
		influences: List<DeformInfluence>,
		meshPositionFloats: Int,
		folded: Set<String>,
		value: (String) -> Float,
		ranges: Map<String, Pair<Float, Float>>,
	): List<DeformInfluence> = influences.map { inf ->
		val (foldLocal, keepLocal) = inf.localShapes.partition { it.parameter in folded }
		val nextLocalOffsets = if (foldLocal.isEmpty()) inf.localOffsets else {
			val size = inf.localOffsets?.cells?.firstOrNull()?.form?.deltas?.size
				?: foldLocal.firstNotNullOfOrNull { b -> b.shapes.firstNotNullOfOrNull { it?.deltas?.size } }
				?: (if (inf.vertexIndices.size > 0) inf.vertexIndices.size * 2 else meshPositionFloats)
			val rest = inf.localOffsets?.let { gridAt(it, value) { f -> f.deltas.shared() } } ?: FloatArray(size)
			val active = foldLocal.filter { b ->
				b.shapes.any { f -> f != null && f.deltas.shared().withIndex().any { (i, v) -> abs(v - rest.getOrElse(i) { 0f }) > 1e-5f } }
			}
			if (active.isEmpty()) inf.localOffsets else {
				val axes = mergedAxes(inf.localOffsets?.axes.orEmpty(), active, ranges)
				KeyGrid(axes, cells(axes, value) { pose ->
					val base = inf.localOffsets?.let { gridAt(it, pose) { f -> f.deltas.shared() } } ?: rest
					val add = addedForm(active, pose, { it.deltas.shared() }, rest)
					meshOffsets(FloatArray(size) { i -> base.getOrElse(i) { 0f } + add[i] })
				})
			}
		}
		val nextModulators = if (inf.intensityModulators.none { mod -> mod.shapes.any { it.parameter in folded } }) {
			inf.intensityModulators
		} else {
			inf.intensityModulators.map { mod -> foldIntensityModulator(mod, folded, value, ranges) }
		}
		if (foldLocal.isEmpty() && nextModulators === inf.intensityModulators) inf
		else inf.copy(localOffsets = nextLocalOffsets, localShapes = keepLocal, intensityModulators = nextModulators)
	}

	private fun foldIntensityModulator(
		mod: IntensityModulator,
		folded: Set<String>,
		value: (String) -> Float,
		ranges: Map<String, Pair<Float, Float>>,
	): IntensityModulator {
		val (fold, keep) = mod.shapes.partition { it.parameter in folded }
		if (fold.isEmpty()) return mod
		fun trackAt(grid: KeyGrid<ChannelValue>?, pose: (String) -> Float): Float {
			if (grid == null) return mod.base
			return gridAt(grid, pose) { cv -> floatArrayOf((cv as? ChannelValue.Scalar)?.value ?: mod.base) }?.getOrNull(0) ?: mod.base
		}
		val rest = floatArrayOf(trackAt(mod.track, value))
		val active = fold.filter { b -> b.shapes.any { v -> v != null && abs(v - rest[0]) > 1e-5f } }
		if (active.isEmpty()) return mod.copy(shapes = keep)
		val axes = mergedAxes(mod.track?.axes.orEmpty(), active, ranges)
		val nextTrack = KeyGrid<ChannelValue>(axes, cells(axes, value) { pose ->
			val base = trackAt(mod.track, pose)
			val add = addedForm(active, pose, { floatArrayOf(it) }, rest)[0]
			ChannelValue.Scalar(base + add)
		})
		return mod.copy(track = nextTrack, shapes = keep)
	}

	private fun carried(d: Mesh, groups: List<List<BlendBinding<MeshShape>>>, restDeltas: FloatArray, value: (String) -> Float,
	                    ranges: Map<String, Pair<Float, Float>>,
	                    part: String?, unique: (String) -> String): Pair<Mesh, List<Deformer.Warp>> {
		val positions = d.geometry!!.positions.shared()
		val n = positions.size / 2
		val own = d.offsets?.cells.orEmpty()
		val stride = (own.size / SAMPLED_CELLS).coerceAtLeast(1)
		val samples = listOf(restDeltas) + own.filterIndexed { i, _ -> i % stride == 0 }.map { it.form.deltas.shared() }
		var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
		for (deltas in samples) for (i in 0 until n) {
			val x = positions[i * 2] + deltas[i * 2]; val y = positions[i * 2 + 1] + deltas[i * 2 + 1]
			minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
		}
		val padX = (maxX - minX).coerceAtLeast(1e-4f) * 0.15f; val padY = (maxY - minY).coerceAtLeast(1e-4f) * 0.15f
		minX -= padX; maxX += padX; minY -= padY; maxY += padY
		var ox = 0f; var oy = 0f; var sx = 1f; var sy = 1f
		var parent = d.parent
		val warps = ArrayList<Deformer.Warp>()
		val points = LATTICE + 1
		val sampleU = FloatArray(n * samples.size) { k -> val i = k % n; (positions[i * 2] + samples[k / n][i * 2] - minX) / (maxX - minX) }
		val sampleV = FloatArray(n * samples.size) { k -> val i = k % n; (positions[i * 2 + 1] + samples[k / n][i * 2 + 1] - minY) / (maxY - minY) }
		val fit = latticeFit(sampleU, sampleV)
		val solve = { move: FloatArray -> fit(FloatArray(n * samples.size) { move[it % n] }) }
		for ((index, group) in groups.withIndex()) {
			val left = (minX - ox) / sx; val top = (minY - oy) / sy
			val width = (maxX - minX) / sx; val height = (maxY - minY) / sy
			val axes = mergedAxes(emptyList(), group, ranges)
			val grid = KeyGrid(axes, cells(axes, value) { pose ->
				val move = addedForm(group, pose, { it.deltas.shared() }, restDeltas)
				val dx = solve(FloatArray(n) { move[it * 2] / sx }); val dy = solve(FloatArray(n) { move[it * 2 + 1] / sy })
				latticePoints(FloatArray(points * points * 2) { k ->
					val j = k / 2; val column = j % points; val row = j / points
					if (k % 2 == 0) left + column.toFloat() / LATTICE * width + dx[j] else top + row.toFloat() / LATTICE * height + dy[j]
				})
			})
			val head = group.any { it.parameter in HEAD }
			val id = unique("${d.id}_${if (head) "Turn" else "Shape$index"}")
			warps += Deformer.Warp(id, carrierName(head, d.name), parent, part,
				LATTICE, LATTICE, true, grid)
			parent = id
			ox += left * sx; oy += top * sy; sx *= width; sy *= height
		}
		fun scaled(deltas: FloatArray) = FloatArray(deltas.size) { i -> deltas[i] / if (i % 2 == 0) sx else sy }
		val mesh = MeshGeometry(Floats.wrap(FloatArray(positions.size) { i -> if (i % 2 == 0) (positions[i] - ox) / sx else (positions[i] - oy) / sy }),
			d.geometry!!.uvs, d.geometry!!.indices)
		val geometry = d.offsets?.let { g -> KeyGrid(g.axes, g.cells.map { KeyCell(it.coordinate, meshOffsets(scaled(it.form.deltas.shared()))) }) }
		val shapes = d.shapes.map { b -> b.copy(shapes = b.shapes.map { f -> f?.let { MeshShape(Floats.wrap(scaled(it.deltas.shared())), it.drawOrder, it.opacity, it.multiply, it.screen) } }) }
		return d.copy(parent = parent, geometry = mesh, offsets = geometry, shapes = shapes) to warps
	}

	/**
	 * Least squares from per-vertex moves to the lattice's, for vertices at ([u], [v]) in the warp: bilinear weights, and
	 * a little smoothness so lattice points no vertex is near follow their neighbours. One factoring for every pose.
	 */
	private fun latticeFit(u: FloatArray, v: FloatArray): (FloatArray) -> FloatArray {
		val points = LATTICE + 1
		val m = points * points
		val a = Array(m) { DoubleArray(m) }
		val weights = Array(u.size) { i ->
			if (i % 256 == 0) checkpoint()
			val gu = (u[i] * LATTICE).coerceIn(0f, LATTICE - 1e-4f); val gv = (v[i] * LATTICE).coerceIn(0f, LATTICE - 1e-4f)
			val c = gu.toInt(); val r = gv.toInt(); val fu = gu - c; val fv = gv - r
			val p = r * points + c
			listOf(p to (1 - fu) * (1 - fv), p + 1 to fu * (1 - fv), p + points to (1 - fu) * fv, p + points + 1 to fu * fv)
		}
		for (w in weights) for ((p, wp) in w) for ((q, wq) in w) a[p][q] += (wp * wq).toDouble()
		// Smoothness: each point near the mean of its neighbours.
		val smooth = 1e-3 * (u.size.toDouble() / m).coerceAtLeast(1.0)
		for (r in 0 until points) for (c in 0 until points) {
			val p = r * points + c
			val near = listOfNotNull(if (c > 0) p - 1 else null, if (c < LATTICE) p + 1 else null, if (r > 0) p - points else null, if (r < LATTICE) p + points else null)
			// (x_p - mean)^2 summed: the Laplacian's square, row p.
			val row = DoubleArray(m); row[p] = 1.0; for (q in near) row[q] -= 1.0 / near.size
			for (i in 0 until m) if (row[i] != 0.0) for (j in 0 until m) if (row[j] != 0.0) a[i][j] += smooth * row[i] * row[j]
		}
		// Cholesky.
		val l = Array(m) { DoubleArray(m) }
		for (i in 0 until m) for (j in 0..i) {
			var s = a[i][j]
			for (k in 0 until j) s -= l[i][k] * l[j][k]
			l[i][j] = if (i == j) kotlin.math.sqrt(s.coerceAtLeast(1e-12)) else s / l[j][j]
		}
		return { target ->
			checkpoint()
			val b = DoubleArray(m)
			for ((i, w) in weights.withIndex()) for ((p, wp) in w) b[p] += wp * target[i].toDouble()
			val y = DoubleArray(m)
			for (i in 0 until m) { var s = b[i]; for (k in 0 until i) s -= l[i][k] * y[k]; y[i] = s / l[i][i] }
			val x = DoubleArray(m)
			for (i in m - 1 downTo 0) { var s = y[i]; for (k in i + 1 until m) s -= l[k][i] * x[k]; x[i] = s / l[i][i] }
			FloatArray(m) { x[it].toFloat() }
		}
	}

	private fun defaultWarpControlPoints(d: Deformer.Warp, fallbackFloats: Int): FloatArray {
		val cols = d.columns.coerceAtLeast(1)
		val rows = d.rows.coerceAtLeast(1)
		val expected = (rows + 1) * (cols + 1) * 2
		if (fallbackFloats > 0 && fallbackFloats != expected) return FloatArray(fallbackFloats)
		val stride = cols + 1
		return FloatArray(expected) { k ->
			val j = k / 2
			val col = j % stride
			val row = j / stride
			if (k % 2 == 0) col.toFloat() / cols.toFloat() else row.toFloat() / rows.toFloat()
		}
	}

	private fun foldWarp(d: Deformer.Warp, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): Deformer.Warp {
		val (fold, keep) = d.shapes.partition { it.parameter in folded }
		val channels = foldChannelTracks(
			initial = d.channels,
			fold = fold,
			value = value,
			ranges = ranges,
			staticOpacity = d.opacity,
			opacityOf = { it.opacity },
			staticMultiply = d.multiply,
			multiplyOf = { it.multiply },
			staticScreen = d.screen,
			screenOf = { it.screen },
		)
		val shapePointSize = fold.firstNotNullOfOrNull { b -> b.shapes.firstNotNullOfOrNull { it?.points?.size } } ?: 0
		val rest = warpControlPointsAt(d.lattice, value)
			?: if (d.lattice == null) FloatArray(shapePointSize.takeIf { it > 0 } ?: ((d.rows + 1) * (d.columns + 1) * 2))
			else defaultWarpControlPoints(d, shapePointSize)
		val baseLatticePoints = warpControlPointsAt(d.lattice, value) ?: defaultWarpControlPoints(d, rest.size)
		val geoFold = fold.filter { b ->
			b.shapes.any { f -> f != null && f.points.shared().withIndex().any { (i, v) -> abs(v - rest.getOrElse(i) { 0f }) > 1e-5f } }
		}
		if (geoFold.isEmpty()) return d.copy(channels = channels, shapes = keep)
		val axes = mergedAxes(d.lattice?.axes.orEmpty(), geoFold, ranges)
		val geometry = KeyGrid(axes, cells(axes, value) { pose ->
			val out = (warpControlPointsAt(d.lattice, pose) ?: baseLatticePoints).copyOf()
			for (b in geoFold) for ((k, w) in weights(b, pose)) {
				val form: LatticeShape = b.shapes[k] ?: continue
				val pts = form.points.shared()
				val count = minOf(out.size, pts.size, rest.size)
				for (i in 0 until count) out[i] += w * (pts[i] - rest[i])
			}
			latticePoints(out)
		})
		return d.copy(lattice = geometry, channels = channels, shapes = keep)
	}

	private fun foldRotation(d: Deformer.Rotation, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): Deformer.Rotation {
		val (fold, keep) = d.shapes.partition { it.parameter in folded }
		var channels = foldChannelTracks(
			initial = d.channels,
			fold = fold,
			value = value,
			ranges = ranges,
			staticOpacity = d.opacity,
			opacityOf = { it.opacity },
			staticMultiply = d.multiply,
			multiplyOf = { it.multiply },
			staticScreen = d.screen,
			screenOf = { it.screen },
		)
		fun foldFlag(channel: Channel, staticFlag: Boolean, flagOf: (PivotShape) -> Boolean) {
			val restFlag = channels.flagAt(channel, staticFlag, value)
			val active = fold.filter { b -> b.shapes.any { f -> f != null && flagOf(f) != restFlag } }
			if (active.isEmpty()) return
			val axes = mergedAxes(channels[channel]?.axes.orEmpty(), active, ranges)
			val before = channels
			channels = channels + (channel to KeyGrid(axes, cells(axes, value) { pose ->
				var resolved = before.flagAt(channel, staticFlag, pose)
				for (b in active) for ((k, w) in weights(b, pose)) {
					val f = b.shapes[k] ?: continue
					if (w >= 0.5f && flagOf(f) != restFlag) resolved = flagOf(f)
				}
				ChannelValue.Flag(resolved)
			}))
		}
		foldFlag(Channel.FLIP_X, d.flipX) { it.flipX }
		foldFlag(Channel.FLIP_Y, d.flipY) { it.flipY }

		val rest = rotationFormAt(d.pivot, value) ?: Pivot(0f, 0f, 0f, 1f)
		val restArr = floatArrayOf(rest.x, rest.y, rest.angle, rest.scale)
		val geoFold = fold.filter { b ->
			b.shapes.any { f ->
				f != null && (abs(f.x - rest.x) > 1e-5f || abs(f.y - rest.y) > 1e-5f ||
					abs(f.angle - rest.angle) > 1e-5f || abs(f.scale - rest.scale) > 1e-5f)
			}
		}
		if (geoFold.isEmpty()) return d.copy(channels = channels, shapes = keep)
		val axes = mergedAxes(d.pivot?.axes.orEmpty(), geoFold, ranges)
		val pivotGrid = KeyGrid(axes, cells(axes, value) { pose ->
			val base = rotationFormAt(d.pivot, pose) ?: rest
			val add = addedForm(geoFold, pose, { floatArrayOf(it.x, it.y, it.angle, it.scale) }, restArr)
			Pivot(base.x + add[0], base.y + add[1], base.angle + add[2], base.scale + add[3])
		})
		return d.copy(pivot = pivotGrid, channels = channels, shapes = keep)
	}

	private fun foldBone(b: Bone, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): Bone {
		val (fold, keep) = b.shapes.partition { it.parameter in folded }
		val rest = rotationFormAt(b.pivot, value) ?: Pivot(b.restX, b.restY, 0f, 1f)
		val restArr = floatArrayOf(rest.x, rest.y, rest.angle, rest.scale)
		val geoFold = fold.filter { binding ->
			binding.shapes.any { f ->
				f != null && (abs(f.x - rest.x) > 1e-5f || abs(f.y - rest.y) > 1e-5f ||
					abs(f.angle - rest.angle) > 1e-5f || abs(f.scale - rest.scale) > 1e-5f)
			}
		}
		if (geoFold.isEmpty()) return b.copy(shapes = keep)
		val axes = mergedAxes(b.pivot?.axes.orEmpty(), geoFold, ranges)
		val pivotGrid = KeyGrid(axes, cells(axes, value) { pose ->
			val base = rotationFormAt(b.pivot, pose) ?: rest
			val add = addedForm(geoFold, pose, { floatArrayOf(it.x, it.y, it.angle, it.scale) }, restArr)
			Pivot(base.x + add[0], base.y + add[1], base.angle + add[2], base.scale + add[3])
		})
		return b.copy(pivot = pivotGrid, shapes = keep)
	}

	private fun foldPart(p: Part, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): Part {
		val (fold, keep) = p.shapes.partition { it.parameter in folded }
		val channels = foldChannelTracks(
			initial = p.channels,
			fold = fold,
			value = value,
			ranges = ranges,
			staticDrawOrder = p.drawOrder.toFloat(),
			drawOrderOf = { it.drawOrder },
			staticOpacity = p.composite.opacity,
			opacityOf = { it.opacity },
			staticMultiply = p.composite.multiply,
			multiplyOf = { it.multiply },
			staticScreen = p.composite.screen,
			screenOf = { it.screen },
		)
		return p.copy(channels = channels, shapes = keep)
	}

	private fun syncRenderGroupChannels(group: RenderGroup, foldedPartChannels: Map<String, Channels>): RenderGroup {
		val syncedChildren = group.children.map { child ->
			if (child is RenderGroup) syncRenderGroupChannels(child, foldedPartChannels) else child
		}
		val partChannels = group.part?.let { foldedPartChannels[it] }
		return if (partChannels == null && syncedChildren == group.children) group
		else group.copy(
			channels = if (partChannels != null) group.channels + partChannels else group.channels,
			children = syncedChildren,
		)
	}

	private fun foldSurfaceSlice(s: SurfaceSlice, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): SurfaceSlice {
		val (fold, keep) = s.shapes.partition { it.parameter in folded }
		val channels = foldChannelTracks(
			initial = s.channels,
			fold = fold,
			value = value,
			ranges = ranges,
			staticDrawOrder = s.drawOrder,
			drawOrderOf = { it.drawOrder },
			staticOpacity = s.opacity,
			opacityOf = { it.opacity },
			staticMultiply = s.multiply,
			multiplyOf = { it.multiply },
			staticScreen = s.screen,
			screenOf = { it.screen },
		)
		return s.copy(channels = channels, shapes = keep)
	}

	/** [grid]'s form at [pose], blended from its corners. */
	private fun <T> gridAt(grid: KeyGrid<T>, pose: (String) -> Float, values: (T) -> FloatArray): FloatArray? {
		val corners = gridCorners(grid, pose) ?: return null
		val cells = cellsByLinearIndex(grid)
		var out: FloatArray? = null
		for (c in corners) {
			val v = values(cells[c.linearIndex]?.form ?: continue)
			val target = out ?: FloatArray(v.size).also { out = it }
			for (i in target.indices) target[i] += c.weight * v[i]
		}
		return out
	}
}
