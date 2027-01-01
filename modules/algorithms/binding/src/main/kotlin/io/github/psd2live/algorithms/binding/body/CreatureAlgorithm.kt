/** Modifier plugin binding animal ears, tails, and wings to chain warps and physics groups. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance

/** Binds animal ears, tails and wings using their native roots, lattice motion and pendulum inputs. */
class CreatureAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        val source = CreatureInputs.decode(input.context)
        return ChainBindingRunner.run(
            input = input,
            instance = instance,
            request = ChainBindingRunner.Request(
                label = "creature",
                accessoryCollisionLabel = "Creature",
                expectedVersion = VERSION,
                layers = source.layers.map { layer ->
                    val attachment = layer.attachment
                    ChainBindingRunner.LayerSpec(
                        id = layer.id,
                        meshes = layer.meshes,
                        parameterName = layer.parameterName,
                        warpName = layer.warpName,
                        attachmentFrame = attachment?.let { CreatureInputs.bounds(it.frame) },
                        attachmentPart = attachment?.part,
                        accessoryName = attachment?.accessoryName,
                        resolveAnchor = { scaffold, id, branch, _ ->
                            requireNotNull(attachment).deformers.asSequence()
                                .map { ScaffoldBinding.deformerId(scaffold, id, it) }
                                .firstOrNull { candidate -> branch.any { it.id == candidate } }
                                ?: error("Creature part $id requires its source attachment")
                        },
                    )
                },
                physics = ChainBindingRunner.PhysicsConfig(
                    folder = source.folder,
                    swayKey = "model.physics.partChain",
                    swayLabel = source.swayLabel,
                    bounceLabel = source.bounceLabel,
                    impulses = source.impulses,
                ),
                planChains = { swingFactor ->
                    val chains = ChainMotion.plan(
                        source.layers.map {
                            ChainMotion.Layer(it.id, it.tag, CreatureInputs.bounds(it.bounds), it.pixels, it.kind)
                        },
                        Float.MAX_VALUE,
                        { kind, frame ->
                            if (kind == ChainKind.EAR) frame.bottom - frame.height * .15f
                            else frame.top + frame.height * .1f
                        },
                        swingFactor,
                        .5f,
                    ).associateBy { it.layerId }
                    val lookup: (String, String) -> ChainMotion = { _, layerId -> chains.getValue(layerId) }
                    lookup
                },
            ),
            checkpoint = checkpoint,
        )
    }

    companion object {
        const val TYPE = "outfit.creature"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6f75746669742e6372656174757265.v2/creature"
        const val TOKEN = "{chain}"
        val WRITES = setOf("mesh", "part", "deformer", "parameter", "hierarchy", "physics")
    }
}
