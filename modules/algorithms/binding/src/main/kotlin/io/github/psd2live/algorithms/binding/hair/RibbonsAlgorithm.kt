/** Binds ribbon and pendant meshes to chain warps with pendulum physics under their attachments. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ReadingModifierAlgorithmPlugin
import io.github.psd2live.core.modifier.RigModifierInstance

/** Binds each ribbon or pendant to its source attachment and adds its own pendulum axes. */
class RibbonsAlgorithm : ReadingModifierAlgorithmPlugin {
    override fun changes(input: ModifierEvaluationInput, instance: RigModifierInstance, checkpoint: () -> Unit): ModifierModelChanges {
        val source = RibbonsInputs.decode(input.context)
        return ChainBindingRunner.run(
            input = input,
            instance = instance,
            request = ChainBindingRunner.Request(
                label = "ribbons",
                accessoryCollisionLabel = "Ribbon",
                expectedVersion = VERSION,
                layers = source.layers.map { layer ->
                    val attachment = layer.attachment
                    ChainBindingRunner.LayerSpec(
                        id = layer.id,
                        meshes = layer.meshes,
                        parameterName = layer.parameterName,
                        warpName = layer.warpName,
                        attachmentFrame = attachment?.let { RibbonsInputs.bounds(it.frame) },
                        attachmentPart = attachment?.part,
                        accessoryName = attachment?.accessoryName,
                        resolveAnchor = { scaffold, id, branch, parent ->
                            val anchor = ScaffoldBinding.deformerId(scaffold, id, requireNotNull(attachment).deformer)
                            require(BindingWrap.hasAncestor(branch, parent, anchor)) {
                                "Ribbon or pendant $id requires source attachment $anchor"
                            }
                            anchor
                        },
                    )
                },
                physics = ChainBindingRunner.PhysicsConfig(
                    folder = source.folder,
                    swayKey = "model.physics.clothChain",
                    swayLabel = source.swayLabel,
                    bounceLabel = source.bounceLabel,
                    impulses = source.impulses,
                ),
                planChains = { swingFactor ->
                    fun plan(withSkirt: Boolean) = ChainMotion.plan(
                        source.layers.filter { withSkirt || it.kind != ChainKind.SKIRT }.map {
                            ChainMotion.Layer(it.id, it.tag, RibbonsInputs.bounds(it.bounds), it.pixels, it.kind)
                        },
                        Float.MAX_VALUE,
                        { kind, frame ->
                            frame.top + frame.height * when (kind) {
                                ChainKind.SKIRT -> .12f
                                ChainKind.RIBBON -> .1f
                                else -> 0f
                            }
                        },
                        swingFactor,
                        .5f,
                    ).associateBy { it.layerId }
                    val plain = plan(false)
                    val mixed = if (source.skirtTargets.isEmpty()) plain else plan(true)
                    val lookup: (String, String) -> ChainMotion = { meshId, layerId ->
                        (if (meshId in source.skirtTargets) mixed else plain).getValue(layerId)
                    }
                    lookup
                },
            ),
            checkpoint = checkpoint,
        )
    }

    companion object {
        const val TYPE = "outfit.ribbons"
        const val VERSION = 2
        const val ENTRYPOINT = "builtin.6f75746669742e726962626f6e73.v2/ribbons"
        const val TOKEN = "{chain}"
        val WRITES = setOf("mesh", "part", "deformer", "parameter", "hierarchy", "physics")
    }
}
