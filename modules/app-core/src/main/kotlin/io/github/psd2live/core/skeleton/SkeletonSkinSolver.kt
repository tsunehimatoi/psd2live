/**
 * Solves per-mesh skeleton skinning, corrective keyforms, and additive pose blend shapes.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.SkeletonRig.POSE_EPSILON
import io.github.psd2live.core.SkeletonRig.parallelSamples
import io.github.psd2live.core.SkeletonRig.angleOf
import io.github.psd2live.core.SkeletonRig.blendBinding
import io.github.psd2live.core.SkeletonRig.cartesian
import io.github.psd2live.core.SkeletonRig.corrected
import io.github.psd2live.core.SkeletonRig.deformerOf
import io.github.psd2live.core.SkeletonRig.dependencies
import io.github.psd2live.core.SkeletonRig.fittedSides
import io.github.psd2live.core.SkeletonRig.foldDrawOrder
import io.github.psd2live.core.SkeletonRig.gridAxes
import io.github.psd2live.core.SkeletonRig.inverse
import io.github.psd2live.core.SkeletonRig.keysOf
import io.github.psd2live.core.SkeletonRig.skinBones
import io.github.psd2live.core.SkeletonRig.worlds
import kotlin.math.abs
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.rig.model.meshGridDefaultDeltas
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel

/**
 * Re-homes one mesh under its proximal covered joint (or the best geometric fallback) and bakes the rest of its limb into
 * corrective keyforms.
 *
 * Each keyform is computed against the deformer transforms the evaluator itself builds for that cell,
 * so a rigid part of the mesh lands exactly where the bone's own deformer would put it and the joint
 * blend starts and ends on those same positions.
 */
fun skinDrawable(
	base: PuppetModel,
	drawableId: DrawableId,
	canvas: FloatArray,
	drawn: FloatArray,
	tree: List<SkeletonBone>,
	drawnTree: List<SkeletonBone>,
	parentOf: Map<String, SkeletonBone?>,
	drawnParentOf: Map<String, SkeletonBone?>,
	poses: List<SkeletonPose>,
	home: Int,
	blend: Set<ParameterId>,
	sampling: SkeletonSampling,
	manual: SkeletonWeightMap?,
	host: DeformerId? = null,
): PuppetModel {
	val drawable = base.drawables.firstOrNull { it.id == drawableId } ?: return base
	val mesh = drawable.mesh ?: return base
	if (canvas.size != mesh.positions.size || drawn.size != canvas.size) return base
	// Weights are read off the art as drawn and the bones posed from their rest geometry: the same unless a flexible
	// chain was straightened, and then the chain carries every vertex it binds.
	val skinBones = skinBones(drawnTree, drawnParentOf)
	val restBones = skinBones(tree, parentOf)
	val (skins, flex) = SkeletonManualWeights.weightsAndFlex(drawn, mesh.indices, drawnTree, drawnParentOf, manual)
	val arap = SkeletonArap(drawn, mesh.indices, BooleanArray(skins.size) { !skins[it].rigid })
	val surface = SkeletonSurfaceFairing(drawn, mesh.indices)
	val jointTemplates = SkeletonJointTemplates(drawn, mesh.indices, skins, skinBones, tree.map { it.role })
	val deformerOf = tree.map { DeformerId(it.deformerId) }

	// Bones whose angle changes where a vertex sits relative to home.
	val driving = sortedSetOf<Int>()
	for (moving in dependencies(skins, skinBones, home, flex)) driving += moving

	// The mesh hangs from its home bone, or from the warp under it that carries it on the body parameters.
	val homeId = host ?: deformerOf[home]
	val relevant = deformerOf.toSet() + listOfNotNull(drawable.parentDeformerId, homeId)
	val rest = worlds(base, emptyMap(), relevant)
	val homeRest = rest.getValue(homeId)
	val restBase = FloatArray(canvas.size)
	for (i in canvas.indices step 2) {
		val local = inverse(homeRest, canvas[i], canvas[i + 1])
		restBase[i] = local[0]
		restBase[i + 1] = local[1]
	}

	val restWorlds = deformerOf.map(rest::getValue)
	val bindFrom = skins.mapIndexed { vertex, skin -> inverse(restWorlds[skin.from], canvas[vertex * 2], canvas[vertex * 2 + 1]) }
	val bindTo = skins.mapIndexed { vertex, skin -> inverse(restWorlds[skin.to], canvas[vertex * 2], canvas[vertex * 2 + 1]) }
	val restAngle = FloatArray(tree.size) { angleOf(restWorlds[it]) }
	val flexBones = flex?.chains?.flex
	fun computeDeltas(values: Map<ParameterId, Float>): FloatArray {
		if (RigBuildProfile.recording) RigBuildProfile.count("skeleton: skin sample")
		val posed = if (values.isEmpty()) rest else RigBuildProfile.stage("skeleton: skin worlds") { worlds(base, values, relevant) }
		val homeWorld = posed.getValue(homeId)
		val boneWorlds = deformerOf.map(posed::getValue)
		val out = FloatArray(canvas.size)
		val scratch = FloatArray(2)
		val other = FloatArray(2)
		val target = FloatArray(canvas.size)
		val seed = FloatArray(canvas.size)
		val angles = FloatArray(tree.size) { angleOf(boneWorlds[it]) - restAngle[it] }
		// The flexible chains at this pose: each a curve through its bones' joints where their deformers put them.
		val curved = flex?.let { binding ->
			val posedBones = restBones.mapIndexed { i, bone ->
				val world = posed.getValue(deformerOf[i])
				val restWorld = rest.getValue(deformerOf[i])
				val head = inverse(restWorld, bone.headX.toFloat(), bone.headY.toFloat())
				val tail = inverse(restWorld, bone.tailX.toFloat(), bone.tailY.toFloat())
				val h = FloatArray(2).also { world.apply(head[0], head[1], it, 0) }
				val t = FloatArray(2).also { world.apply(tail[0], tail[1], it, 0) }
				SkinBone(bone.parent, h[0].toDouble(), h[1].toDouble(), t[0].toDouble(), t[1].toDouble(), bone.blend)
			}
			FloatArray(canvas.size).also { binding.placed(posedBones, it) }
		}
		val jointBends = curved != null || skins.any { !it.rigid && abs(SkeletonIk.wrap((angles[it.to] - angles[it.from]).toDouble())) >= 1e-4 }
		fun follow(bone: Int, vertex: Int, bind: FloatArray, into: FloatArray) {
			if (curved != null && flexBones!![bone] && flex.bound(vertex)) { into[0] = curved[vertex * 2]; into[1] = curved[vertex * 2 + 1] }
			else boneWorlds[bone].apply(bind[0], bind[1], into, 0)
		}
		for ((vertex, skin) in skins.withIndex()) {
			follow(skin.from, vertex, bindFrom[vertex], scratch)
			if (!skin.rigid) {
				follow(skin.to, vertex, bindTo[vertex], other)
				for (axis in 0..1) scratch[axis] += (other[axis] - scratch[axis]) * skin.weight
			}
			target[vertex * 2] = scratch[0]; target[vertex * 2 + 1] = scratch[1]
			// The previous angular field is only an initial guess for ARAP, avoiding the
			// collapsed LBS starting state at a tight bend. It no longer defines the final skin.
			if (!jointBends) continue
			if (skin.rigid) { seed[vertex * 2] = scratch[0]; seed[vertex * 2 + 1] = scratch[1] } else {
				val joint = restBones[skin.to]
				val p = SkeletonIk.rotate(canvas[vertex * 2].toDouble(), canvas[vertex * 2 + 1].toDouble(), joint.headX, joint.headY,
					SkeletonIk.wrap((angles[skin.to] - angles[skin.from]).toDouble()) * skin.weight)
				val local = inverse(restWorlds[skin.from], p[0].toFloat(), p[1].toFloat())
				boneWorlds[skin.from].apply(local[0], local[1], seed, vertex * 2)
			}
		}
		// Carry cage residuals with the full parent affine transform, including stance
		// foreshortening. Rotation alone would detach the correction from scaled limbs.
        val corrected = if (!jointBends) target else {
            val carry = deformerOf.map { id ->
			val points = FloatArray(6)
			for ((i, point) in listOf(0f to 0f, 1f to 0f, 0f to 1f).withIndex()) {
				val local = inverse(rest.getValue(id), point.first, point.second)
				posed.getValue(id).apply(local[0], local[1], points, i * 2)
			}
			doubleArrayOf((points[2] - points[0]).toDouble(), (points[4] - points[0]).toDouble(),
				(points[3] - points[1]).toDouble(), (points[5] - points[1]).toDouble())
		}
		    corrected(arap, jointTemplates, surface, target, seed, angles, carry)
        }
		// A chain carries its vertices exactly; no correction reaches them.
		if (flex != null) for (vertex in skins.indices) if (skins[vertex].rigid && flex.bound(vertex)) {
			corrected[vertex * 2] = target[vertex * 2]; corrected[vertex * 2 + 1] = target[vertex * 2 + 1]
		}
		for (vertex in skins.indices) {
			val inHome = inverse(homeWorld, corrected[vertex * 2], corrected[vertex * 2 + 1])
			out[vertex * 2] = inHome[0] - restBase[vertex * 2]
			out[vertex * 2 + 1] = inHome[1] - restBase[vertex * 2 + 1]
		}
		return out
	}
	// Fitting, grid baking and pose shapes often request the same sample. Cache the solve;
	// return a copy because additive pose shapes subtract their reference in place. Each sample is a
	// pure function of its parameter values, so [prefetch] solves a batch of them on the common pool
	// and the bake reads them back in its own order: the result does not depend on the thread count.
	val caller = Thread.currentThread()
	val samples = java.util.concurrent.ConcurrentHashMap<Map<ParameterId, Float>, Lazy<FloatArray>>()
	fun solved(values: Map<ParameterId, Float>): FloatArray {
		val key = values.filterValues { it != 0f }
		return samples.computeIfAbsent(key) { lazy {
			if (caller.isInterrupted) throw InterruptedException()
			computeDeltas(key)
		} }.value
	}
	fun deltasAt(values: Map<ParameterId, Float>): FloatArray = solved(values).copyOf()
	fun prefetch(batch: Collection<Map<ParameterId, Float>>) {
		val missing = batch.map { values -> values.filterValues { it != 0f } }.distinct().filter { samples[it]?.isInitialized() != true }
		if (missing.size > 1 && parallelSamples) missing.parallelStream().forEach { solved(it) }
		if (caller.isInterrupted) throw InterruptedException()
	}

	// Each bone keyed as sparsely as its arcs allow; the blend-shape bones add, the rest multiply.
	val ranges = LinkedHashMap<ParameterId, Pair<Float, Float>>()
	for (bone in driving.map { tree[it] }) {
		val id = ParameterId(bone.parameterId)
		val range = ranges[id]
		ranges[id] = if (range == null) bone.minAngle to bone.maxAngle else minOf(range.first, bone.minAngle) to maxOf(range.second, bone.maxAngle)
	}
	// Stance warps use normalized coordinates, while rotation homes use pixels. Measure the
	// interpolation error in canvas pixels in both cases; a tolerance in normalized space would
	// accept almost any inverse rotation arc and shrink the proximal limb between its keys.
	// Rigid handles never receive an ARAP, template or fairing correction. Four extrema
	// per bone supply exact counterexamples before a span needs a full surface solve.
	val witnesses = if (flex != null) emptyList() else skins.indices.filter { skins[it].rigid }
		.groupBy { skins[it].from }.values.flatMap { vertices ->
			listOf(vertices.minBy { canvas[2 * it] }, vertices.maxBy { canvas[2 * it] },
				vertices.minBy { canvas[2 * it + 1] }, vertices.maxBy { canvas[2 * it + 1] })
		}.distinct()
	fun rigidPoints(id: ParameterId, value: Float): FloatArray {
		val posed = if (value == 0f) rest else worlds(base, mapOf(id to value), relevant)
		val result = FloatArray(2 * witnesses.size)
		val target = FloatArray(2)
		for ((index, v) in witnesses.withIndex()) {
			val local = bindFrom[v]
			posed.getValue(deformerOf[skins[v].from]).apply(local[0], local[1], target, 0)
			val atHome = inverse(posed.getValue(homeId), target[0], target[1])
			val dx = atHome[0] - restBase[2 * v]
			val dy = atHome[1] - restBase[2 * v + 1]
			homeRest.apply(restBase[2 * v] + dx, restBase[2 * v + 1] + dy, result, 2 * index)
		}
		return result
	}
	val sides = RigBuildProfile.stage("skeleton: skin fit") {
		fittedSides(ranges, sampling, { batch -> prefetch(batch.map { (id, value) -> mapOf(id to value) }) },
			if (parallelSamples) Runtime.getRuntime().availableProcessors() else 1,
			if (witnesses.isEmpty()) null else ::rigidPoints) { id, value ->
			val deltas = solved(mapOf(id to value))
			FloatArray(deltas.size).also { points ->
				for (i in deltas.indices step 2) homeRest.apply(restBase[i] + deltas[i], restBase[i + 1] + deltas[i + 1], points, i)
			}
		}
	}
	// A straightened chain's drawing is one of its poses: its joints' drawn bends are keys, so it comes back exactly.
	val drawnKeys = driving.map { tree[it] }.filter { it.flex && it.drawnBend != 0f }
		.groupBy({ ParameterId(it.parameterId) }, { it.drawnBend * it.direction })
	val axes = gridAxes(sides.filterKeys { it !in blend }, ranges, sampling).map { axis ->
		val extra = drawnKeys[axis.parameterId]?.filter { value -> value in axis.keys.first()..axis.keys.last() && axis.keys.none { abs(it - value) < 1e-3f } }
		if (extra.isNullOrEmpty()) axis else KeyformAxis(axis.parameterId, (axis.keys.toList() + extra).distinct().sorted().toFloatArray())
	}
	val blendAxes = sides.filterKeys { it in blend }.map { (id, side) -> KeyformAxis(id, keysOf(ranges.getValue(id), side.first, side.second)) }

	val skinGrid = if (axes.isEmpty()) null else RigBuildProfile.stage("skeleton: skin grid") {
		val cells = cartesian(axes).map { coordinate ->
			coordinate to axes.indices.associate { axes[it].parameterId to axes[it].keys[coordinate[it]] }
		}
		prefetch(cells.map { it.second })
		KeyformGrid(axes, cells.map { (coordinate, values) -> KeyformCell(coordinate, MeshDeltaForm(deltasAt(values))) })
	}

	// Whatever the mesh was keyed on before, carried into the new space and laid under the skin. On a straightened
	// chain each vertex's offset from the drawing turns with the chain's frame into the rest it was unrolled to.
	val parentWorld = drawable.parentDeformerId?.let { rest[it] }
	val unrolled = flex?.takeIf { drawn !== canvas }?.restTurns(skinBones, restBones)
	val drawnBase = FloatArray(2)
	fun carried(deltas: FloatArray): FloatArray {
		val out = FloatArray(deltas.size)
		val scratch = FloatArray(2)
		for (i in deltas.indices step 2) {
			val x = mesh.positions[i] + deltas[i]
			val y = mesh.positions[i + 1] + deltas[i + 1]
			if (parentWorld != null) parentWorld.apply(x, y, scratch, 0) else { scratch[0] = x; scratch[1] = y }
			if (unrolled != null) {
				if (parentWorld != null) parentWorld.apply(mesh.positions[i], mesh.positions[i + 1], drawnBase, 0)
				else { drawnBase[0] = mesh.positions[i]; drawnBase[1] = mesh.positions[i + 1] }
				val turned = SkeletonIk.rotate((scratch[0] - drawnBase[0]).toDouble(), (scratch[1] - drawnBase[1]).toDouble(), 0.0, 0.0, unrolled[i / 2])
				scratch[0] = canvas[i] + turned[0].toFloat(); scratch[1] = canvas[i + 1] + turned[1].toFloat()
			}
			val local = inverse(homeRest, scratch[0], scratch[1])
			out[i] = local[0] - restBase[i]
			out[i + 1] = local[1] - restBase[i + 1]
		}
		return out
	}
	val carriedGrid = drawable.geometryGrid?.let { grid ->
		KeyformGrid(grid.axes, grid.cells.map { KeyformCell(it.coordinate, MeshDeltaForm(carried(it.form.positionDeltas))) })
	}
	val grid = combine(carriedGrid, skinGrid)
	val blendShapes = drawable.blendShapes.map { binding ->
		binding.copy(forms = binding.forms.map { form ->
			form?.let { MeshForm(carried(it.positionDeltas), it.drawOrder, it.opacity, it.multiplyColor, it.screenColor) }
		})
	}
	val skinned = drawable.copy(
		parentDeformerId = homeId,
		mesh = DrawableMesh(restBase, mesh.uvs, foldDrawOrder(drawn, mesh.indices, skins, skinBones)),
		geometryGrid = grid,
		blendShapes = blendShapes,
	)
	val added = poses.map { KeyformAxis(it.id, it.keys) } + blendAxes
	if (added.isNotEmpty()) prefetch(listOf(emptyMap<ParameterId, Float>()) + added.flatMap { axis -> axis.keys.map { mapOf(axis.parameterId to it) } })
	val posed = skinned.copy(blendShapes = skinned.blendShapes + RigBuildProfile.stage("skeleton: skin poses") { additiveShapes(base, skinned, added, ::deltasAt) })
	val groups = base.vertexGroups + tree.mapIndexed { index, bone ->
        val weights = FloatArray(skins.size) { v ->
            val skin = skins[v]
            when (index) {
                skin.from -> if (skin.rigid) 1f else 1f - skin.weight
                skin.to -> skin.weight
                else -> 0f
            }
        }
        io.github.psd2live.rig.model.VertexGroup(bone.id, drawableId, io.github.psd2live.rig.model.VertexGroupKind.BONE, weights)
    }
    return base.copy(drawables = base.drawables.map { if (it.id == drawableId) posed else it }, vertexGroups = groups)
}

/**
 * The blend shapes the poses and the blend-shape bones in [axes] bend [drawable] by: at each key, how
 * far that parameter alone moves every vertex relative to its home bone, as [deltasAt] measures it
 * through the deformers it turns. One that only carries the mesh rigidly with its home bone leaves it
 * no shape.
 */
private fun additiveShapes(
	model: PuppetModel,
	drawable: Drawable,
	axes: List<KeyformAxis>,
	deltasAt: (Map<ParameterId, Float>) -> FloatArray,
): List<BlendShapeBinding<MeshForm>> {
	if (axes.isEmpty()) return emptyList()
	val defaults = model.parameters.associate { it.id to it.default }
	val default: (ParameterId) -> Float = { defaults[it] ?: 0f }
	val rest = deltasAt(emptyMap())
	val reference = meshGridDefaultDeltas(drawable, default) ?: FloatArray(rest.size)
	val drawOrder = drawable.channelGrids.scalarAt(FormChannel.DRAW_ORDER, drawable.drawOrder, default)
	val opacity = drawable.channelGrids.scalarAt(FormChannel.OPACITY, drawable.opacity, default)
	val multiply = drawable.channelGrids.colorAt(FormChannel.MULTIPLY_COLOR, drawable.multiplyColor, default)
	val screen = drawable.channelGrids.colorAt(FormChannel.SCREEN_COLOR, drawable.screenColor, default)
	return axes.mapNotNull { axis ->
		val shapes = axis.keys.map { key ->
			if (key == 0f) null else deltasAt(mapOf(axis.parameterId to key)).also { for (i in it.indices) it[i] -= rest[i] }
		}
		if (shapes.all { shape -> shape == null || shape.all { abs(it) < POSE_EPSILON } }) return@mapNotNull null
		blendBinding(axis.parameterId, axis.keys) { ki ->
			val shape = shapes[ki]!!
			MeshForm(FloatArray(shape.size) { reference[it] + shape[it] }, drawOrder, opacity, multiply, screen)
		}
	}
}

/**
 * Two independent delta grids summed over the union of their axes. When they share an axis the sum is
 * not defined per cell, and the skin wins: it is the deformation the skeleton exists for.
 */
private fun combine(first: KeyformGrid<MeshDeltaForm>?, second: KeyformGrid<MeshDeltaForm>?): KeyformGrid<MeshDeltaForm>? {
	if (first == null) return second
	if (second == null) return first
	if (first.axes.any { a -> second.axes.any { it.parameterId == a.parameterId } }) return second
	val axes = first.axes + second.axes
	val firstCells = first.cellsByLinearIndex
	val secondCells = second.cellsByLinearIndex
	return KeyformGrid(axes, cartesian(axes).mapNotNull { coordinate ->
		val a = firstCells[first.linearIndexOf(coordinate.copyOfRange(0, first.axes.size))] ?: return@mapNotNull null
		val b = secondCells[second.linearIndexOf(coordinate.copyOfRange(first.axes.size, coordinate.size))] ?: return@mapNotNull null
		KeyformCell(coordinate, MeshDeltaForm(FloatArray(a.form.positionDeltas.size) { a.form.positionDeltas[it] + b.form.positionDeltas[it] }))
	})
}
