/** Adapts transient raw PSD preview results into their public CLI export layout. */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.core.modifier.BuiltinModifierPlugins
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel

/** Adapts a transient raw PSD result to its public export layout. */
object CliPresetPresentation {
    fun apply(preview: RigPreviewModel, source: PipelineAnalysis, moduleIds: List<ParameterId>,
              config: PipelineConfig): RigPreviewModel {
        // Use the source packing order with the pixels produced by the evaluated plugins.
        val sourceOrder = source.layers.mapIndexed { index, layer -> layer.source.id.raw to index }.toMap()
        val exportArt = preview.analysis.copy(layers = preview.analysis.layers.sortedBy {
            sourceOrder[it.source.id.raw] ?: Int.MAX_VALUE
        })
        val atlas = io.github.psd2live.core.atlas.AtlasEngine.packClassifiedLayers(exportArt.layers, config.atlas.config)
        val bound = UvBinding.bind(preview.rig.puppet, exportArt, atlas)
        val pages = bound.puppet.drawables.associate { d -> d.id.raw to d.texturePage }
        val rig = preview.rig.copy(puppet = bound.puppet, pageByDrawableId = pages)
        val rebound = preview.copy(analysis = exportArt, rig = rig, atlas = atlas)
        val packed = restoreGeneratedFrameIds(CliFaceSourcePresentation.bindUvs(preview, rebound, config))
        val ordered = orderExportMetadata(CliMouthOutlinePresentation.orderMeshes(packed, source), moduleIds, config)
        val mouth = CliMouthOutlinePresentation.apply(ordered, config)
        val brows = CliFaceSourcePresentation.restoreBrowForms(preview, mouth, config)
        val face = CliFaceSourcePresentation.restoreSingleEyeForms(preview, brows, source, config)
        val hasLayeredTongue = preview.modifierEvaluation?.entries.orEmpty().any {
            it.status == ModifierStatus.ACTIVE && it.instance.type == "mouth.tongue" &&
                BuiltinModifierPlugins.matches(it.instance) &&
                it.contributions.none { contribution -> contribution.kind == "mesh" &&
                    contribution.change == io.github.psd2live.core.modifier.ModifierChange.ADDED }
        }
        val tongues = if (hasLayeredTongue)
            face.copy(rig = RigBuilder.sourceTongueExport(face.rig, source, face.atlas, config))
        else face
        return CliHairChainsPresentation.apply(tongues, config)
    }

    private fun restoreGeneratedFrameIds(preview: RigPreviewModel): RigPreviewModel {
        val stack = RigModifierStack.fromJson(requireNotNull(preview.config.rigEdits.modifierStack))
        val rig = preview.rig
        val restored = restoreGeneratedFrameIds(rig.puppet, stack)
        return if (restored === rig.puppet) preview else preview.copy(rig = rig.copy(puppet = restored))
    }

    fun restoreGeneratedFrameIds(model: PuppetModel, stack: RigModifierStack): PuppetModel {
        // Lowered mesh carriers are discovered during evaluation. Apply their historical names only
        // to the export graph, leaving the stack's own intermediate references intact.
        val aliases = model.deformers.mapNotNull { deformer ->
            if (!deformer.id.raw.startsWith("modifier:")) return@mapNotNull null
            val local = stack.instances.firstNotNullOfOrNull { it.localOutputName(deformer.id.raw) } ?: return@mapNotNull null
            if (!local.startsWith("shared/deformer:")) return@mapNotNull null
            val canonical = local.removePrefix("shared/deformer:")
            require(!canonical.startsWith("SourceChain:")) { "Missing source alias for $canonical" }
            deformer.id to DeformerId(canonical)
        }.toMap()
        if (aliases.isEmpty()) return model
        // Independently scoped bindings may lower the same mesh more than once.
        // Keep every carrier and allocate export names in stable graph order,
        // reserving existing and requested names before numbering duplicates.
        val used = model.deformers.mapNotNullTo(hashSetOf()) { it.id.takeUnless(aliases::containsKey) }
        val reserved = used + aliases.values
        val unique = aliases.mapValues { (_, canonical) ->
            if (used.add(canonical)) canonical else {
                generateSequence(2) { it + 1 }.map { DeformerId("${canonical.raw}_$it") }
                    .first { it !in reserved && used.add(it) }
            }
        }
        require(model.deformers.map { unique[it.id] ?: it.id }.distinct().size == model.deformers.size) {
            "Raw PSD export frame IDs conflict"
        }
        return RigModelIdRemap(deformers = unique).model(model)
    }

    private fun orderExportMetadata(preview: RigPreviewModel, moduleIds: List<ParameterId>, config: PipelineConfig): RigPreviewModel {
        val rig = preview.rig
        val puppet = rig.puppet
        val parameters = puppet.parameters.associateBy { it.id }
        val modules = moduleIds.distinct().filter { it in parameters }
        val standard = StandardParameters.all.map { it.id }
        val preset = standard + modules
        val custom = parameters.keys.filterNot { it in preset }
        val output = requireNotNull(rig.modifierOutput)
        // Keep the exported physics order without replacing values returned by the plugins.
        val available = parameters.keys.mapTo(HashSet()) { it.raw }
        val physicsOrder = PhysicsCatalog.groups(preview.analysis, config, available)
            .map { it.id }
        val ordered = puppet.copy(parameters = (preset + custom).mapNotNull(parameters::get),
            parameterTree = StandardParameters.tree(custom, modules, parameters.keys), parameterLinks = StandardParameters.links(preset.toSet()))
        return preview.copy(rig = rig.copy(puppet = ordered, modifierOutput = output.copy(
            parameterRoles = RigIrCompiler.orderedParameterRoles(output.parameterRoles + RigIrCompiler.generatedParameterRoles(available, config)),
            physics = output.physics.copy(groups = PhysicsCatalog.ordered(output.physics.groups, physicsOrder) { it.id }))))
    }
}
