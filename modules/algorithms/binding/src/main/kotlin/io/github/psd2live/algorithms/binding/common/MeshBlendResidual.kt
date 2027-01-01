/** Merges independent mesh blend-shape contributions in the authored neutral frame. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.colorAt
import io.github.psd2live.format.eval.meshGridDefaultDeltas
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.eval.scalarAt
import io.github.psd2live.format.model.*
import kotlin.math.abs

/** Merge independent morph contributions in the actual neutral frame, retaining native weight-limit curves. */
object MeshBlendResidual {
    private data class Key(val parameter: String, val keys: Floats, val neutral: Int, val limits: List<BlendLimit>)
    private fun key(binding: BlendBinding<MeshShape>) = Key(binding.parameter, binding.keys, binding.neutralIndex, binding.limits)

    private class Reference(val model: RigIR, val mesh: Mesh) {
        private val defaults = model.parameters.associate { it.id to it.default }
        val deltas = meshGridDefaultDeltas(mesh) { defaults[it] ?: 0f } ?: FloatArray(requireNotNull(mesh.geometry).positions.size)
        val positions = requireNotNull(mesh.geometry).positions.shared().let { points -> FloatArray(points.size) { points[it] + deltas[it] } }
        val order = mesh.channels.scalarAt(Channel.DRAW_ORDER, mesh.drawOrder, paramValue = { defaults[it] ?: 0f })
        val opacity = mesh.channels.scalarAt(Channel.OPACITY, mesh.opacity, paramValue = { defaults[it] ?: 0f })
        val multiply = mesh.channels.colorAt(Channel.MULTIPLY_COLOR, mesh.multiply, paramValue = { defaults[it] ?: 0f })
        val screen = mesh.channels.colorAt(Channel.SCREEN_COLOR, mesh.screen, paramValue = { defaults[it] ?: 0f })
        val mapping by lazy { requireNotNull(meshSpaceMapping(model, emptyMap(), mesh.id)) { "A blend shape's neutral parent cannot be evaluated" } }
    }

    fun merge(before: RigIR, after: RigIR, previous: RigIR, desired: RigIR, id: String,
              previousSources: List<VertexSource>, desiredSources: List<VertexSource>, checkpoint: () -> Unit): List<BlendBinding<MeshShape>> {
        val actual = before.meshes.single { it.id == id }
        val old = previous.meshes.single { it.id == id }
        val next = desired.meshes.single { it.id == id }
        if (actual.shapes.isEmpty() && old.shapes.isEmpty() && next.shapes.isEmpty()) return emptyList()
        val a = Reference(before, actual); val b = Reference(previous, old); val c = Reference(desired, next)
        val result = Reference(after, after.meshes.single { it.id == id })
        val live = actual.shapes.groupBy(::key); val prior = old.shapes.groupBy(::key); val following = next.shapes.groupBy(::key)
        val keys = live.keys + prior.keys + following.keys
        val indices = (0 until result.positions.size / 2).toSet()
        val neutralWorld by lazy { result.mapping.localToWorld(result.positions) }
        fun projected(reference: Reference, form: MeshShape, sources: List<VertexSource>): FloatArray {
            checkpoint()
            val mesh = requireNotNull(reference.mesh.geometry)
            val basePositions = mesh.positions.shared()
            val formDeltas = form.deltas.shared()
            require(formDeltas.size == basePositions.size) { "A generated blend shape has stale topology" }
            val moved = reference.mapping.localToWorld(FloatArray(basePositions.size) { basePositions[it] + formDeltas[it] })
            val base = reference.mapping.localToWorld(reference.positions)
            val worldDelta = BindingVertices.transfer(FloatArray(base.size) { moved[it] - base[it] }, sources)
            val shifted = FloatArray(neutralWorld.size) { neutralWorld[it] + worldDelta[it] }
            // Editing's lattice-relative inverse tolerance can exceed the absolute projection
            // budget on large canvases. Solve more accurately rather than accepting a bad transfer.
            val local = result.mapping.worldToLocalLinearized(shifted, result.positions, shifted, indices, worldTolerance = .01f)
            require(local.all(Float::isFinite)) { "A generated blend shape cannot be mapped into its authored parent" }
            val reached = result.mapping.localToWorld(local)
            val maximumError = reached.indices.maxOfOrNull { abs(reached[it] - shifted[it]) } ?: 0f
            require(maximumError.isFinite() && maximumError <= .05f) {
                "A generated blend shape cannot invert its authored neutral frame (maximum residual: $maximumError px)"
            }
            return FloatArray(local.size) { local[it] - result.positions[it] }
        }
        fun difference(value: Float, reference: Float) = if (value.isFinite()) value - reference else 0f
        return keys.mapNotNull { key ->
            checkpoint()
            require(key.keys.size >= 2 && key.neutral in 0 until key.keys.size) { "A blend shape needs its neutral key" }
            val owned = live[key].orEmpty(); val earlier = prior[key].orEmpty(); val added = following[key].orEmpty()
            val forms = (0 until key.keys.size).map { index ->
                if (index == key.neutral || (owned + earlier + added).all { it.shapes[index] == null }) null else {
                    val delta = FloatArray(result.positions.size)
                    var order = 0f; var opacity = 0f
                    val multiply = FloatArray(3); val screen = FloatArray(3)
                    fun add(bindings: List<BlendBinding<MeshShape>>, reference: Reference, sign: Float, sources: List<VertexSource>?) {
                        for (binding in bindings) {
                            val form = binding.shapes[index] ?: continue
                            val formDeltas = form.deltas.shared()
                            val values = if (sources == null) FloatArray(delta.size) { formDeltas[it] - reference.deltas[it] }
                                else projected(reference, form, sources)
                            for (i in delta.indices) delta[i] += sign * values[i]
                            order += sign * difference(form.drawOrder, reference.order)
                            opacity += sign * difference(form.opacity, reference.opacity)
                            fun color(to: FloatArray, value: Rgb, ref: Rgb) {
                                to[0] += sign * difference(value.red, ref.red); to[1] += sign * difference(value.green, ref.green); to[2] += sign * difference(value.blue, ref.blue)
                            }
                            color(multiply, form.multiply, reference.multiply); color(screen, form.screen, reference.screen)
                        }
                    }
                    add(owned, a, 1f, null); add(earlier, b, -1f, previousSources); add(added, c, 1f, desiredSources)
                    fun color(base: Rgb, delta: FloatArray) = Rgb(base.red + delta[0], base.green + delta[1], base.blue + delta[2])
                    MeshShape(Floats.wrap(FloatArray(delta.size) { result.deltas[it] + delta[it] }), result.order + order, result.opacity + opacity,
                        color(result.multiply, multiply), color(result.screen, screen))
                }
            }
            if (forms.all { it == null }) null else BlendBinding(key.parameter, key.keys, key.neutral, forms, key.limits)
        }
    }
}
