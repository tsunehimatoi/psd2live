/** Transfers mesh rest positions, keyforms, and warp lattices across parent deformer coordinate frames. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.model.*
import kotlin.math.abs

/** Coordinate-frame transport shared by independent bindings and ordinary editor rebinding. */
object BindingFrames {
    /**
     * [after] - [before] with mesh [id] hung under another deformer - with the mesh's rest positions, keyforms and
     * blend shapes carried into the new parent's space, so it shows where it did at the default pose. Each shape is
     * moved through the old parent onto the canvas and back through the new one; a keyform keeps the canvas offset it
     * had from the rest shape there. A parent that cannot reproduce the rest shape (a hidden ancestor, a folded
     * lattice) refuses the bind rather than place the mesh somewhere else.
     */
    fun carriedToParent(before: RigIR, after: RigIR, id: String, checkpoint: () -> Unit = {}): RigIR {
        val drawable = after.meshes.single { it.id == id }
        val mesh = requireNotNull(drawable.geometry) { "Mesh has no geometry: $id" }
        val from = requireNotNull(meshSpaceMapping(before, emptyMap(), id)) { "The current parent cannot place the mesh" }
        val to = requireNotNull(meshSpaceMapping(after, emptyMap(), id)) { "The new parent cannot place the mesh" }
        val vertexCount = mesh.positions.size / 2
        val all = (0 until vertexCount).toSet()
        val basePositions = mesh.positions.shared()
        fun carried(local: FloatArray, seed: FloatArray): FloatArray {
            checkpoint()
            val world = from.localToWorld(local)
            if (world.contentEquals(to.localToWorld(local))) return local.copyOf()
            return to.worldToLocalLinearized(world, seed, world, all).also { result ->
                require(result.all(Float::isFinite)) { "The new parent cannot place the mesh" }
            }
        }
        val rest = carried(basePositions, FloatArray(basePositions.size) { 0.5f })
        val reached = to.localToWorld(rest); val shown = from.localToWorld(basePositions)
        require(reached.indices.all { abs(reached[it] - shown[it]) < 0.05f }) { "The new parent cannot hold the mesh where it shows" }
        fun delta(deltas: FloatArray): FloatArray {
            if (deltas.all { it == 0f }) return FloatArray(deltas.size)
            val local = FloatArray(deltas.size) { basePositions[it] + deltas[it] }
            if (rest.contentEquals(basePositions) && from.localToWorld(local).contentEquals(to.localToWorld(local))) {
                return deltas.copyOf()
            }
            val moved = carried(local, rest)
            return FloatArray(deltas.size) { moved[it] - rest[it] }
        }
        val carriedDrawable = drawable.copy(
            geometry = MeshGeometry(Floats.wrap(rest), mesh.uvs, mesh.indices),
            offsets = drawable.offsets?.let { grid ->
                KeyGrid(grid.axes, grid.cells.map { cell -> KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(delta(cell.form.deltas.shared())))) })
            },
            shapes = drawable.shapes.map { binding -> binding.copy(shapes = binding.shapes.map { form ->
                form?.let { MeshShape(Floats.wrap(delta(it.deltas.shared())), it.drawOrder, it.opacity, it.multiply, it.screen) }
            }) },
        )
        return after.copy(meshes = after.meshes.map { if (it.id == id) carriedDrawable else it })
    }

    /** Use the same canvas-space transfer as ordinary DCC rebinding, including non-affine Warp parents. */
    fun pointsInParent(model: RigIR, sample: Mesh, points: FloatArray, parent: String, scratch: String, checkpoint: () -> Unit = {}): FloatArray {
        require(model.meshes.none { it.id == scratch }) { "Binding frame ID collision" }
        val drawable = sample.copy(id = scratch, parent = null,
            geometry = MeshGeometry(Floats.of(points), Floats.wrap(FloatArray(points.size)), Ints.Empty), offsets = null,
            channels = emptyMap(), shapes = emptyList())
        val before = model.copy(meshes = model.meshes + drawable)
        val after = before.copy(meshes = before.meshes.map { if (it.id == scratch) it.copy(parent = parent) else it })
        return carriedToParent(before, after, scratch, checkpoint).meshes.single { it.id == scratch }.geometry!!.positions.toArray()
    }
    /** Only invert the authored path below a shared anchor, avoiding ambiguous inverses outside fitted ancestors. */
    fun reparent(model: RigIR, sample: Mesh, warp: Deformer.Warp, anchor: String?, destination: String?,
                 scratch: String, checkpoint: () -> Unit): Deformer.Warp {
        var top = destination
        val visited = HashSet<String>()
        var relative: RigIR? = null
        while (top != null) {
            require(visited.add(top)) { "Cyclic authored carrier parent" }
            val node = model.deformers.single { it.id == top }
            if (node.parent == anchor) {
                val detached = when (node) {
                    is Deformer.Warp -> node.copy(parent = null)
                    is Deformer.Rotation -> node.copy(parent = null)
                }
                relative = model.copy(deformers = model.deformers.map { if (it.id == node.id) detached else it })
                break
            }
            top = node.parent
        }
        val frame = model.copy(meshes = model.meshes.map { if (it.id == sample.id) it.copy(parent = anchor) else it })
        val mapping = if (relative == null) requireNotNull(meshSpaceMapping(frame, emptyMap(), sample.id)) else null
        fun points(values: FloatArray): Floats {
            checkpoint()
            val canvas = mapping?.localToWorld(values) ?: values
            return Floats.wrap(if (destination == null) canvas else pointsInParent(relative ?: model, sample, canvas, destination, scratch, checkpoint))
        }
        return warp.copy(parent = destination, lattice = warp.lattice?.let { grid -> KeyGrid(grid.axes, grid.cells.map {
            KeyCell(it.coordinate, LatticePoints(points(it.form.points.shared())))
        }) }, shapes = warp.shapes.map { binding -> binding.copy(shapes = binding.shapes.map { form -> form?.let {
            LatticeShape(points(it.points.shared()), it.opacity, it.multiply, it.screen)
        } }) })
    }
}
