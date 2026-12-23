package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.EPS_KEY
import io.github.psd2live.format.eval.cellsByLinearIndex
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.gridCorners
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.eval.warpControlPointsAt
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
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
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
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
 * Opacity and color the shapes change fold into the mesh's channel tracks, which cost no vertices.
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
		// No generated shape changes a mesh's place in the draw order; the order is settled after the shapes are made,
		// so their forms take it as it ended.
		val model = generated.copy(meshes = generated.meshes.map { d ->
			if (d.shapes.isEmpty()) d
			else {
				val order = d.channels.scalarAt(Channel.DRAW_ORDER, d.drawOrder, { id -> generated.parameters.firstOrNull { it.id == id }?.default ?: 0f })
				if (d.shapes.all { b -> b.shapes.all { it == null || it.drawOrder == order } }) d
				else d.copy(shapes = d.shapes.map { b -> b.copy(shapes = b.shapes.map { f -> f?.let {
					MeshShape(it.deltas, order, it.opacity, it.multiply, it.screen) } }) })
			}
		})
		val axes = gridParameters(model)
		val isBlend = model.parameters.associate { it.id to it.blend }
		val defaults = model.parameters.associate { it.id to it.default }
		val bindings = model.meshes.flatMap { it.shapes } +
			model.meshes.flatMap { m -> m.influences.flatMap { it.localShapes } } +
			model.deformers.flatMap { d -> if (d is Deformer.Warp) d.shapes else if (d is Deformer.Rotation) d.shapes else emptyList() } +
			model.bones.flatMap { it.shapes } +
			model.surfaceSlices.flatMap { it.shapes } +
			model.parts.flatMap { it.shapes }
		val ordinary = bindings.filter { isBlend[it.parameter] == false }
		if (ordinary.isEmpty()) return if (model.meshes.indices.all { model.meshes[it] === generated.meshes[it] }) generated else model
		// A parameter only shapes ride, resting at 0 where every shape rests: a blend shape parameter.
		val retyped = ordinary.groupBy { it.parameter }.filter { (id, ridden) ->
			id !in axes && (defaults[id] ?: 0f) == 0f && ridden.all { b -> abs(b.keys[b.neutralIndex]) < EPS_KEY }
		}.keys
		val folded = ordinary.map { it.parameter }.toSet() - retyped
		val value = { id: String -> defaults[id] ?: 0f }
		val ranges = model.parameters.associate { it.id to (it.min to it.max) }
		val carriers = ArrayList<Deformer.Warp>()
		val partOf = model.deformers.associate { it.id to it.part }
		val meshes = model.meshes.map { d ->
			checkpoint()
			if (d.shapes.none { it.parameter in folded }) d
			else foldMesh(d, folded, value, ranges, partOf[d.parent]) { id ->
				// A warp's ID is the mesh's and its role's, numbered on where one is already taken.
				generateSequence(1) { it + 1 }.map { n -> if (n == 1) id else "${id}_$n" }
					.first { c -> model.deformers.none { it.id == c } && carriers.none { it.id == c } }
			}.also { (_, warps) -> carriers += warps }.first
		}
		return model.copy(
			parameters = model.parameters.map { p ->
				if (p.id !in retyped) p
				else {
					val merged = (p.keys?.shared()?.toList().orEmpty() + bindings.filter { it.parameter == p.id }.flatMap { it.keys.shared().toList() })
						.distinct().sorted()
					p.copy(blend = true, keys = Floats.wrap(merged.toFloatArray()))
				}
			},
			meshes = meshes,
			deformers = model.deformers.map { d -> if (d is Deformer.Warp && d.shapes.any { it.parameter in folded }) foldWarp(d, folded, value, ranges) else d } + carriers,
		)
	}

	/** Every parameter some keyform grid has as an axis. */
	private fun gridParameters(model: RigIR): Set<String> = buildSet {
		fun add(grid: KeyGrid<*>?) { grid?.axes?.forEach { add(it.parameter) } }
		fun add(channels: Channels) { channels.values.forEach { add(it) } }
		for (d in model.meshes) {
			add(d.offsets); add(d.channels)
			for (inf in d.influences) {
				inf.intensityChannels.forEach(::add)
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
	private fun added(bindings: List<BlendBinding<MeshShape>>, pose: (String) -> Float, part: (MeshShape) -> FloatArray, rest: FloatArray): FloatArray {
		val out = FloatArray(rest.size)
		for (b in bindings) for ((k, w) in weights(b, pose)) {
			val v = part(b.shapes[k] ?: continue)
			for (i in out.indices) out[i] += w * (v.getOrElse(i) { 0f } - rest[i])
		}
		return out
	}

	/**
	 * [d] with its shapes on the [folded] parameters made keyforms: into its grid where that stays small, the rest into
	 * warps of its own, returned beside it.
	 */
	private fun foldMesh(d: Mesh, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>, part: String?,
	                     unique: (String) -> String): Pair<Mesh, List<Deformer.Warp>> {
		val (fold, keep) = d.shapes.partition { it.parameter in folded }
		val mesh = d.geometry ?: return d.copy(shapes = keep) to emptyList()
		val size = mesh.positions.size
		// A shape adds the difference between its form and the drawable at the default pose.
		val restDeltas = meshGridDefaultDeltas(d, value) ?: FloatArray(size)
		// Shapes on one parameter go together, each with its limits' parameters; the head's turn is one group. Shapes add,
		// so groups sharing a limit's parameter may still go to different warps.
		val head = fold.filter { it.parameter in HEAD }
		val groups = (fold - head.toSet()).groupBy { it.parameter }.values.map { it.toMutableList() }
		// Into the mesh's grid while it stays small, the head's turn last; whatever is left to warps.
		val own = d.offsets?.axes.orEmpty()
		// A moc3 keys a mesh's geometry and its channels on one grid, over all their axes.
		val channelAxes = d.channels.values.flatMap { it.axes }.filter { a -> own.none { it.parameter == a.parameter } }
			.distinctBy { it.parameter }
		val inMesh = ArrayList<BlendBinding<MeshShape>>()
		val toWarps = ArrayList<List<BlendBinding<MeshShape>>>()
		for (g in groups + listOf(head).filter { it.isNotEmpty() }) {
			val axes = mergedAxes(own + channelAxes, inMesh + g, ranges)
			if (cellCount(axes) <= MESH_CELLS && cellCount(axes) * size <= MESH_VALUES) inMesh += g else toWarps += g
		}
		// Warps take the groups a few at a time: the head's turn alone, the couplings packed while each warp stays small.
		val packed = ArrayList<MutableList<BlendBinding<MeshShape>>>()
		for (g in toWarps) {
			val into = packed.firstOrNull { p -> p.none { it.parameter in HEAD } && g.none { it.parameter in HEAD } &&
				cellCount(mergedAxes(emptyList(), p + g, ranges)) <= WARP_CELLS }
			if (into != null) into += g else packed += g.toMutableList()
		}
		// The head's turn outermost, as the head carries the features it holds.
		packed.sortBy { p -> if (p.any { it.parameter in HEAD }) 0 else 1 }
		var geometry = d.offsets
		if (inMesh.isNotEmpty()) {
			val axes = mergedAxes(own, inMesh, ranges)
			geometry = KeyGrid(axes, cells(axes, value) { pose ->
				val base = d.offsets?.let { grid -> gridAt(grid, pose) { it.deltas.shared() } } ?: FloatArray(size)
				val add = added(inMesh, pose, { it.deltas.shared() }, restDeltas)
				meshOffsets(FloatArray(size) { i -> base.getOrElse(i) { 0f } + add[i] })
			})
		}
		val channels = foldedChannels(d, fold, value, ranges)
		val updated = d.copy(offsets = geometry, channels = channels, shapes = keep)
		if (packed.isEmpty()) return updated to emptyList()
		return carried(updated, packed, restDeltas, value, ranges, part, unique)
	}

	/** [d]'s channel tracks with what [fold]'s shapes do to its opacity, draw order and colors. */
	private fun foldedChannels(d: Mesh, fold: List<BlendBinding<MeshShape>>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): Channels {
		var channels = d.channels
		fun changes(part: (MeshShape) -> FloatArray, rest: FloatArray) =
			fold.any { b -> b.shapes.any { f -> f != null && part(f).withIndex().any { (i, v) -> abs(v - rest[i]) > 1e-3f } } }
		fun scalar(channel: Channel, static: Float, part: (MeshShape) -> Float) {
			val rest = floatArrayOf(d.channels.scalarAt(channel, static, value))
			val parts = { f: MeshShape -> floatArrayOf(part(f)) }
			if (!changes(parts, rest)) return
			val a = mergedAxes(channels[channel]?.axes.orEmpty(), fold, ranges)
			val before = channels
			channels = channels + (channel to KeyGrid(a, cells(a, value) { pose ->
				ChannelValue.Scalar(before.scalarAt(channel, static, pose) + added(fold, pose, parts, rest)[0])
			}))
		}
		fun color(channel: Channel, static: Rgb, part: (MeshShape) -> Rgb) {
			val restColor = d.channels.colorAt(channel, static, value)
			val rest = floatArrayOf(restColor.red, restColor.green, restColor.blue)
			val parts = { f: MeshShape -> part(f).let { floatArrayOf(it.red, it.green, it.blue) } }
			if (!changes(parts, rest)) return
			val a = mergedAxes(channels[channel]?.axes.orEmpty(), fold, ranges)
			val before = channels
			channels = channels + (channel to KeyGrid(a, cells(a, value) { pose ->
				val base = before.colorAt(channel, static, pose)
				val add = added(fold, pose, parts, rest)
				ChannelValue.Color(Rgb(base.red + add[0], base.green + add[1], base.blue + add[2]))
			}))
		}
		scalar(Channel.OPACITY, d.opacity) { it.opacity }
		scalar(Channel.DRAW_ORDER, d.drawOrder) { it.drawOrder }
		color(Channel.MULTIPLY_COLOR, d.multiply) { it.multiply }
		color(Channel.SCREEN_COLOR, d.screen) { it.screen }
		return channels
	}

	/**
	 * [d] under a warp of its own per group of [groups], outermost first, each warp's lattice fitted to what its shapes
	 * move the mesh by. The mesh and what keys it are carried into the innermost warp's space, which maps them back to
	 * where they were at rest.
	 */
	private fun carried(d: Mesh, groups: List<List<BlendBinding<MeshShape>>>, restDeltas: FloatArray, value: (String) -> Float,
	                    ranges: Map<String, Pair<Float, Float>>,
	                    part: String?, unique: (String) -> String): Pair<Mesh, List<Deformer.Warp>> {
		val positions = d.geometry!!.positions.shared()
		val n = positions.size / 2
		// Where the mesh's own keyforms take its vertices - a mouth opens, an eye shuts - each vertex moved by its shapes
		// wherever it is: the warps are fitted to all of them, not to the rest pose alone.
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
		// The current space as an affine of the parent's: x' = (x - ox) / sx.
		var ox = 0f; var oy = 0f; var sx = 1f; var sy = 1f
		var parent = d.parent
		val warps = ArrayList<Deformer.Warp>()
		val points = LATTICE + 1
		// Each vertex's weights on the lattice: bilinear in its cell, as the warp maps it.
		val sampleU = FloatArray(n * samples.size) { k -> val i = k % n; (positions[i * 2] + samples[k / n][i * 2] - minX) / (maxX - minX) }
		val sampleV = FloatArray(n * samples.size) { k -> val i = k % n; (positions[i * 2 + 1] + samples[k / n][i * 2 + 1] - minY) / (maxY - minY) }
		val fit = latticeFit(sampleU, sampleV)
		val solve = { move: FloatArray -> fit(FloatArray(n * samples.size) { move[it % n] }) }
		for ((index, group) in groups.withIndex()) {
			// This warp's rectangle in the current space.
			val left = (minX - ox) / sx; val top = (minY - oy) / sy
			val width = (maxX - minX) / sx; val height = (maxY - minY) / sy
			val axes = mergedAxes(emptyList(), group, ranges)
			val grid = KeyGrid(axes, cells(axes, value) { pose ->
				val move = added(group, pose, { it.deltas.shared() }, restDeltas)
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

	private fun foldWarp(d: Deformer.Warp, folded: Set<String>, value: (String) -> Float, ranges: Map<String, Pair<Float, Float>>): Deformer.Warp {
		val (fold, keep) = d.shapes.partition { it.parameter in folded }
		val rest = warpControlPointsAt(d.lattice, value) ?: return d.copy(shapes = keep)
		val axes = mergedAxes(d.lattice?.axes.orEmpty(), fold, ranges)
		val geometry = KeyGrid(axes, cells(axes, value) { pose ->
			val out = (warpControlPointsAt(d.lattice, pose) ?: rest).copyOf()
			for (b in fold) for ((k, w) in weights(b, pose)) {
				val form: LatticeShape = b.shapes[k] ?: continue
				val pts = form.points.shared()
				for (i in out.indices) out[i] += w * (pts[i] - rest[i])
			}
			latticePoints(out)
		})
		return d.copy(lattice = geometry, shapes = keep)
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
