/** Projects a generated RigIR binding onto a selected subset of parameters by collapsing removed axes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.eval.FormInterpolator
import io.github.psd2live.format.eval.LatticePointsInterpolator
import io.github.psd2live.format.eval.MeshOffsetsInterpolator
import io.github.psd2live.format.eval.PivotInterpolator
import io.github.psd2live.format.eval.withAxisCollapsed
import io.github.psd2live.format.eval.withKeyInserted
import io.github.psd2live.format.eval.withParametersDeleted
import io.github.psd2live.format.model.*
import kotlin.math.abs

/** Projects a generated binding onto selected parameters without application or document services. */
object BindingProjection {
    /**
     * Removed axes are sampled at their defaults, overridden by captured [sourceDefaults] when the
     * source artwork represents a different pose. Unkeyed geometry retains its sampled rest form;
     * channels, blend shapes, parameter folders and links use the engine's ordered deletion rules.
     */
    fun retain(input: RigIR, kept: Set<String>, sourceDefaults: Map<String, Float> = emptyMap(),
               checkpoint: () -> Unit = {}): RigIR {
        checkpoint()
        require(sourceDefaults.values.all(Float::isFinite)) { "Non-finite binding source default" }
        var model = input.copy(parameters = input.parameters.map { parameter ->
            val value = sourceDefaults[parameter.id]
            if (value != null && parameter.id !in kept) parameter.copy(default = value.coerceIn(parameter.min, parameter.max))
            else parameter
        })
        val defaults = model.parameters.associate { it.id to it.default }
        val forms = model.deformers.associate { deformer ->
            checkpoint()
            deformer.id to when (deformer) {
                is Deformer.Warp -> deformer.copy(lattice = restrict(deformer.lattice, kept, defaults, LatticePointsInterpolator, checkpoint))
                is Deformer.Rotation -> deformer.copy(pivot = restrict(deformer.pivot, kept, defaults, PivotInterpolator, checkpoint))
            }
        }
        val meshes = model.meshes.associate {
            checkpoint()
            it.id to restrict(it.offsets, kept, defaults, MeshOffsetsInterpolator, checkpoint)
        }
        model = model.withParametersDeleted(model.parameters.filter { it.id !in kept }.map { it.id }, checkpoint)
        return model.copy(meshes = model.meshes.map { it.copy(offsets = meshes[it.id]) },
            deformers = model.deformers.map { deformer -> when (deformer) {
                is Deformer.Warp -> deformer.copy(lattice = (forms.getValue(deformer.id) as Deformer.Warp).lattice)
                is Deformer.Rotation -> deformer.copy(pivot = (forms.getValue(deformer.id) as Deformer.Rotation).pivot)
            } })
    }

    internal fun <F> restrict(grid: KeyGrid<F>?, kept: Set<String>, defaults: Map<String, Float>,
                              interpolator: FormInterpolator<F>, checkpoint: () -> Unit): KeyGrid<F>? {
        var current = grid ?: return null
        while (current.axes.any { it.parameter !in kept }) {
            checkpoint()
            val axis = current.axes.first { it.parameter !in kept }
            val value = (defaults[axis.parameter] ?: 0f).coerceIn(axis.keys[0], axis.keys[axis.keys.size - 1])
            current = current.withKeyInserted(axis.parameter, value, interpolator)
            if (current.axes.size == 1) {
                val keys = current.axes.single().keys.shared()
                val index = keys.indices.minBy { abs(keys[it] - value) }
                val form = current.cells.single { it.coordinate[0] == index }.form
                return KeyGrid.single(form)
            }
            current = requireNotNull(current.withAxisCollapsed(axis.parameter, value))
        }
        return current
    }
}
