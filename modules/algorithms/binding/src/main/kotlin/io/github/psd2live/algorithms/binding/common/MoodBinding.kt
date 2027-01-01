/** Evaluates cheek and gloom color/opacity mood tracks onto RigIR meshes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.RigIR

/** Evaluates captured color inputs before Cubism keyform lowering, without application services. */
class MoodBinding(
    private val carrierName: (head: Boolean, meshName: String) -> String,
    private val checkpoint: () -> Unit = {},
) {
    data class Influence(val warmth: Float, val darkness: Float, val highlight: Boolean)
    data class Result(val source: RigIR, val model: RigIR)

    /**
     * [source] is the binding input before blend shapes are lowered. [definitions] contains the
     * active color parameters; [order] and [dynamic] preserve the captured parameter catalog order.
     * Only meshes in [influences] have generated mood tracks replaced. Authored residuals are merged
     * by the host after evaluation, so this method must never receive an authored preview model.
     */
    fun evaluate(
        source: RigIR,
        definitions: List<Parameter>,
        order: Map<String, Int>,
        dynamic: Set<String>,
        influences: Map<String, Influence>,
        cheek: Boolean,
        gloom: Boolean,
    ): Result {
        checkpoint()
        val additions = definitions.filter { definition -> source.parameters.none { it.id == definition.id } }
        val parameters = (source.parameters + additions).sortedBy { order[it.id] ?: if (it.id in dynamic) Int.MAX_VALUE else -1 }
        val tree = source.parameterTree.map { node ->
            if (node is ParameterNode.Group && node.id == "ParamGroupFace") node.copy(children =
                (node.children + additions.map { ParameterNode.Param(it.id) }).sortedBy { child ->
                    if (child is ParameterNode.Param) order[child.id] ?: -1 else -1
                }) else node
        }
        val drawables = source.meshes.map { mesh ->
            checkpoint()
            val influence = influences[mesh.id] ?: return@map mesh
            val tracks = mesh.channels.filterValues { grid ->
                grid.axes.none { it.parameter in MoodChannels.parameters }
            }
            applyChannels(mesh.copy(channels = tracks), influence, cheek, gloom)
        }
        val next = source.copy(parameters = parameters, parameterTree = tree, meshes = drawables)
        // MoodBinding writes channel tracks only (no blend shapes); any upstream blend shapes stay
        // native additive RigIR shapes until stack-end Cubism lowering (RigIrCompiler -> CubismBlendShapes).
        checkpoint()
        return Result(next, next)
    }

    companion object {
        /** Applies generated mood to a neutral mesh while respecting channels owned by other bindings. */
        fun applyChannels(mesh: Mesh, influence: Influence, cheek: Boolean, gloom: Boolean): Mesh =
            mesh.copy(channels = MoodChannels.apply(mesh.channels, influence.warmth, influence.darkness,
                influence.highlight, cheek, gloom, mesh.opacity))
    }
}
