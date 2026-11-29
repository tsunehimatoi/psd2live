package io.github.psd2live.application

import io.github.psd2live.algorithms.binding.BindingFrames
import io.github.psd2live.core.CharacterAnalyzer
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigSourceModifiers
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.umamo.runtime.model.DeformerId
import org.umamo.runtime.model.withDerivedRenderRoot

/** Layout's pending layers stay in the editable model. Playback can lend them an existing deformer. */
internal object WorkspaceLayoutPreview {
    /**
     * A render-only projection with the same parameters, motions, textures and mesh IDs as [model].
     * Compute it once per displayed document/model pair. History, editing and export use the original model.
     */
    fun animationModel(document: WorkspaceDocument, model: RigPreviewModel): RigPreviewModel {
        val puppet = model.rig.puppet
        if (!document.layout.generation.generated || puppet.deformers.isEmpty() || puppet.parameters.isEmpty()) return model
        val pending = pendingIds(document) - document.layout.referenceLayerIds
        if (pending.isEmpty()) return model

        val meshRenames = document.rigEdits.idRenames.of("mesh")
        val authoredBindings = document.rigEdits.authoringJournal
            .filter { it["op"]?.jsonPrimitive?.contentOrNull == "structure" }
            .flatMap { (it["edits"] as? JsonArray).orEmpty() }
            .filterIsInstance<JsonObject>()
            .filter { it["kind"]?.jsonPrimitive?.contentOrNull == "mesh" && it["action"]?.jsonPrimitive?.contentOrNull == "bind" }
            .mapNotNullTo(HashSet()) { it["id"]?.jsonPrimitive?.contentOrNull?.let { id -> meshRenames[id] ?: id } }
        val glued = puppet.glues.flatMapTo(HashSet()) { listOf(it.meshA, it.meshB) }
        val owners = model.rig.ownLayerIdByDrawableId
        val candidates = puppet.drawables.filter { mesh ->
            owners[mesh.id.raw] in pending && mesh.mesh != null && mesh.parentDeformerId == null &&
                mesh.geometryGrid?.axes.isNullOrEmpty() && mesh.blendShapes.isEmpty() &&
                mesh.id.raw !in authoredBindings && mesh.id !in glued
        }
        if (candidates.isEmpty()) return model

        val deformers = puppet.deformers.mapTo(HashSet()) { it.id }
        val renames = document.rigEdits.idRenames.of("deformer")
        fun existing(id: String) = DeformerId(renames[id] ?: id).takeIf { it in deformers }
        val scaffoldInstances by lazy { scaffoldInstances(model) }
        fun currentParent(id: DeformerId): DeformerId? {
            existing(id.raw)?.let { return it }
            // An explicit stack can scope the same canonical deformer to several independent rigs.
            return scaffoldInstances.flatMap { scaffold ->
                scaffold.targets.mapNotNull { existing(RigSourceModifiers.deformerId(scaffold, it.id, id.raw)) }
            }.distinct().singleOrNull()
        }
        val semanticParents by lazy {
            val analysis = model.analysis
            val layersById = analysis.layers.associateBy { it.source.id.raw }
            val sourceLayers = document.source.layers.associateBy { it.id.raw }
            val pendingLayers = candidates.map { owners.getValue(it.id.raw) }.distinct().mapNotNull { id ->
                val layer = layersById[id] ?: sourceLayers[id]?.let { CharacterAnalyzer.classify(it, model.config) }
                layer?.copy(semantic = WorkspaceLayoutEdits.pending(document, layer.semantic, id))
            }
            val generated = analysis.layers.filter { it.source.id.raw !in pending && it.source.id.raw !in document.layout.referenceLayerIds }
            val anchors = analysis.calibration?.anchors ?:
                if (generated.any { it.opaquePixels > 0 }) CharacterAnalyzer.anchorsFor(generated) else analysis.anchors
            RigBuilder.layoutPreviewParents(analysis.copy(layers = generated, anchors = anchors), model.config, pendingLayers)
        }
        val carried = candidates.mapNotNull { mesh ->
            val layer = owners.getValue(mesh.id.raw)
            val parents = if (layer in document.parentOverrides) {
                listOfNotNull(document.parentOverrides[layer]?.takeUnless { it.isBlank() || it.equals("root", true) }?.let(::existing))
            } else semanticParents[layer].orEmpty().mapNotNull(::currentParent).distinct()
            val before = puppet.copy(drawables = listOf(mesh))
            parents.firstNotNullOfOrNull { parent ->
                val after = before.copy(drawables = listOf(mesh.copy(parentDeformerId = parent)))
                try {
                    BindingFrames.carriedToParent(before, after, mesh.id).drawables.single()
                } catch (_: IllegalArgumentException) {
                    // A hidden or non-invertible parent cannot preserve the layer's neutral canvas position.
                    null
                }
            }?.let { mesh.id to it }
        }.toMap()
        if (carried.isEmpty()) return model

        val rig = model.rig.copy(puppet = puppet.copy(drawables = puppet.drawables.map { carried[it.id] ?: it }).withDerivedRenderRoot())
        val bundle = PSD2LivePipeline().previewBundle(model.analysis, model.atlas, rig, model.config, defer = true)
        return model.copy(rig = rig, runtimeBundle = bundle)
    }

    private fun scaffoldInstances(model: RigPreviewModel): List<RigModifierInstance> {
        val stack = model.config.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return emptyList()
        return stack.instances.filter { it.enabled && it.type == RigSourceModifiers.SCAFFOLD } +
            stack.appliedCapabilities.mapNotNull { capability ->
                if (capability.type != RigSourceModifiers.SCAFFOLD || capability.id == null) null
                else RigModifierInstance(capability.id, capability.type, capability.version, capability.targets,
                    outputAliases = capability.outputAliases)
            }
    }

    fun pendingIds(document: WorkspaceDocument): Set<String> {
        val generation = document.layout.generation
        val ids = document.source.layers.mapTo(LinkedHashSet()) { it.id.raw } - document.deletedLayerIds
        if (!generation.generated) return ids
        return (generation.pendingLayerIds + (document.layout.referenceLayerIds - WorkspaceReferenceMeshes.meshed(document)))
            .filterTo(LinkedHashSet()) { it in ids }
    }

    /** IDs used by old, display-only Layout meshes; new workspace models never allocate them. */
    const val MESH_PREFIX = "LayoutMesh"
    fun isPendingMesh(id: String): Boolean = id.startsWith(MESH_PREFIX)
}
