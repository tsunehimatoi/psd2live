package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.SourceArt

/** Explicit semantic generation over the complete editable workspace, preserving existing mesh topology. */
internal object WorkspaceGenerationEdits {
    const val GENERATE = "rig_generate"

    fun generate(document: WorkspaceDocument, model: RigPreviewModel, refresh: Set<String>?, presetGroup: String = WorkspaceModifierPlan.RECOMMENDED_GROUP,
                 work: WorkspaceRasterWork = WorkspaceRasterWork.Direct): WorkspaceDocument {
        require(presetGroup == "none" || presetGroup in WorkspaceModifierPlan.groups) { "Unknown preset group: $presetGroup" }
        if (document.rigEdits.modifierStack != null) return generatePresets(document, model, refresh, presetGroup, work)
        val layout = document.layout
        val generation = layout.generation
        if (!generation.generated) {
            // The first generation reads every layer as it is now and merges into any existing authored scene.
            val next = document.copy(
                layout = layout.copy(generation = WorkspaceGeneration.Generated),
                layerOverrides = document.layerOverrides + generation.pendingClassifications,
            )
            return materializeGeneratedScene(next, document.scene)
        }
        // The reference layers stay out of every generation.
        val pending = WorkspaceLayoutPreview.pendingIds(document) - layout.referenceLayerIds
        val refreshed = (refresh ?: generation.refreshLayerIds).toSet()
        refreshed.forEach { id ->
            require(document.source.layers.any { it.id.raw == id }) { "Layer not found: $id" }
            require(id !in pending && id !in layout.referenceLayerIds) { "Layer $id has not been generated yet" }
        }
        if (pending.isEmpty() && generation.pendingClassifications.isEmpty() && refreshed.isEmpty()) return document
        val next = document.copy(
            layerOverrides = document.layerOverrides + generation.pendingClassifications,
            layout = layout.copy(generation = generation.copy(
                pendingLayerIds = emptySet(),
                pendingClassifications = emptyMap(),
                refreshLayerIds = generation.refreshLayerIds - refreshed,
            )),
        )
        return materializeGeneratedScene(next, document.scene, refreshed)
    }

    /**
     * Runs semantic generation via [PSD2LivePipeline] and merges the generated deformers/parameters/bindings
     * onto [priorScene] so pre-existing user parameters, groups, reference quads, and imported mesh topologies
     * are preserved while pending/unmeshed layers receive generated meshes and parent deformer bindings.
     */
    private fun materializeGeneratedScene(
        document: WorkspaceDocument,
        priorScene: io.github.psd2live.document.scene.SceneState,
        refreshed: Set<String> = emptySet(),
    ): WorkspaceDocument {
        val backed = if (document.source.layers.isNotEmpty() && document.source !is io.github.psd2live.document.asset.AssetBackedSourceArt) {
            document.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
        } else document
        val built = PSD2LivePipeline().buildPreview(backed.source, backed.config())
        val genScene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
            rig = built.rig,
            source = backed.source,
            assets = backed.assets,
            atlas = built.atlas,
        )
        val referenceIds = backed.layout.referenceLayerIds
        val priorMeshByLayer = priorScene.meshes.filter { it.layerId != null && it.layerId !in refreshed }
            .associateBy { requireNotNull(it.layerId) }
        val genMeshByLayer = genScene.meshes.filter { it.layerId != null }.associateBy { requireNotNull(it.layerId) }

        val remappedMeshId = HashMap<String, String>()
        val mergedMeshes = ArrayList<io.github.psd2live.document.scene.ArtMeshNode>()
        val seenLayers = HashSet<String>()
        val seenMeshIds = HashSet<String>()

        for (genMesh in genScene.meshes) {
            val lid = genMesh.layerId
            if (lid != null && lid in referenceIds) {
                val refPrior = priorMeshByLayer[lid]
                if (refPrior != null) {
                    remappedMeshId[genMesh.id] = refPrior.id
                    mergedMeshes += refPrior
                    seenLayers += lid
                    seenMeshIds += refPrior.id
                    continue
                }
            }
            val existing = lid?.let(priorMeshByLayer::get)
            if (existing != null) {
                remappedMeshId[genMesh.id] = existing.id
                val targetParent = existing.parentDeformerId ?: genMesh.parentDeformerId
                val adjustedPositions = if (existing.parentDeformerId == null && targetParent != null) {
                    val shell = io.github.psd2live.rig.model.Drawable(
                        id = io.github.psd2live.rig.model.DrawableId(existing.id),
                        name = existing.name,
                        parentDeformerId = io.github.psd2live.rig.model.DeformerId(targetParent),
                        blendMode = io.github.psd2live.rig.model.BlendMode.Normal,
                        maskedBy = emptyList(),
                        mesh = null,
                        geometryGrid = null,
                    )
                    RasterMeshPlacement.underParent(built.rig.puppet, shell, existing.restPositions) ?: existing.restPositions
                } else existing.restPositions
                mergedMeshes += existing.copy(
                    restPositions = adjustedPositions,
                    parentDeformerId = targetParent,
                    partId = existing.partId ?: genMesh.partId,
                )
                seenLayers += lid
                seenMeshIds += existing.id
            } else {
                mergedMeshes += genMesh
                lid?.let { seenLayers += it }
                seenMeshIds += genMesh.id
            }
        }
        for (priorMesh in priorScene.meshes) {
            if (priorMesh.id in seenMeshIds) continue
            if (priorMesh.layerId != null && priorMesh.layerId in seenLayers) continue
            if (priorMesh.layerId != null && backed.source.layers.none { it.id.raw == priorMesh.layerId }) continue
            mergedMeshes += priorMesh
            seenMeshIds += priorMesh.id
        }

        fun remapChild(ref: io.github.psd2live.document.scene.SceneChildRef): io.github.psd2live.document.scene.SceneChildRef = when (ref) {
            is io.github.psd2live.document.scene.SceneChildRef.MeshRef ->
                io.github.psd2live.document.scene.SceneChildRef.MeshRef(remappedMeshId[ref.id] ?: ref.id)
            is io.github.psd2live.document.scene.SceneChildRef.PartRef -> ref
        }
        val genPartIds = genScene.parts.mapTo(HashSet()) { it.id }
        val mergedParts = genScene.parts.map { p -> p.copy(children = p.children.map(::remapChild).distinct()) } +
            priorScene.parts.filter { it.id !in genPartIds }
        val genDefIds = genScene.deformers.mapTo(HashSet()) { it.id }
        val mergedDeformers = genScene.deformers + priorScene.deformers.filter { it.id !in genDefIds }
        val genParamIds = genScene.parameters.mapTo(HashSet()) { it.id }
        val mergedParams = genScene.parameters + priorScene.parameters.filter { it.id !in genParamIds }
        val genTreeIds = LinkedHashSet<String>().also { out ->
            fun walk(nodes: List<io.github.psd2live.document.scene.SceneParameterTreeNode>) {
                for (n in nodes) when (n) {
                    is io.github.psd2live.document.scene.SceneParameterTreeNode.ParamRef -> out += n.id
                    is io.github.psd2live.document.scene.SceneParameterTreeNode.GroupNode -> { out += n.id; walk(n.children) }
                }
            }
            walk(genScene.parameterTree)
        }
        val extraTree = priorScene.parameterTree.filter { node ->
            when (node) {
                is io.github.psd2live.document.scene.SceneParameterTreeNode.ParamRef -> node.id !in genTreeIds
                is io.github.psd2live.document.scene.SceneParameterTreeNode.GroupNode -> node.id !in genTreeIds
            }
        }
        val genRemapped = genScene.keyforms.map { kf ->
            if (kf.targetKind == io.github.psd2live.document.scene.SceneKeyformTargetKind.MESH) {
                val mappedId = remappedMeshId[kf.targetId]
                if (mappedId != null && mappedId != kf.targetId) {
                    val existing = priorMeshByLayer.values.firstOrNull { it.id == mappedId }
                    if (existing != null && kf.vertexDeltas != null && kf.vertexDeltas.size != existing.restPositions.size) {
                        kf.copy(targetId = mappedId, vertexDeltas = null)
                    } else kf.copy(targetId = mappedId)
                } else kf
            } else kf
        }
        val genTargets = genRemapped.mapTo(HashSet()) { it.targetKind to it.targetId }
        val remappedKeyforms = genRemapped + priorScene.keyforms.filter { (it.targetKind to it.targetId) !in genTargets }
        val ownedByPart = mergedParts.flatMapTo(HashSet()) { p ->
            p.children.filterIsInstance<io.github.psd2live.document.scene.SceneChildRef.MeshRef>().map { it.id }
        }
        val rootPartIds = mergedParts.flatMapTo(HashSet()) { p ->
            p.children.filterIsInstance<io.github.psd2live.document.scene.SceneChildRef.PartRef>().map { it.id }
        }
        val mergedRoot = (genScene.rootChildren.map(::remapChild) +
            priorScene.rootChildren.filter { ref ->
                when (ref) {
                    is io.github.psd2live.document.scene.SceneChildRef.PartRef -> ref.id !in genPartIds && ref.id !in rootPartIds
                    is io.github.psd2live.document.scene.SceneChildRef.MeshRef -> ref.id in seenMeshIds && ref.id !in ownedByPart
                }
            }).distinct()
        val finalScene = genScene.copy(
            parts = mergedParts,
            deformers = mergedDeformers,
            meshes = mergedMeshes,
            rootChildren = mergedRoot,
            parameters = mergedParams,
            parameterTree = genScene.parameterTree + extraTree,
            keyforms = remappedKeyforms.filter { it.vertexDeltas != null || it.controlPoints != null || it.originX != null || it.opacity != null || it.drawOrder != null || it.multiplyColor != null || it.screenColor != null || it.glueIntensity != null },
            references = priorScene.references,
            hitAreas = priorScene.hitAreas.ifEmpty { genScene.hitAreas },
            motions = priorScene.motions.ifEmpty { genScene.motions },
            physics = priorScene.physics.ifEmpty { genScene.physics },
        )
        return backed.withScene(finalScene)
    }

    /** Explicit stacks keep authored meshes and add bindings only for targets not already captured by a structure. */
    private fun generatePresets(document: WorkspaceDocument, model: RigPreviewModel, refresh: Set<String>?, group: String,
                                work: WorkspaceRasterWork): WorkspaceDocument {
        val generation = document.layout.generation
        val pending = WorkspaceLayoutPreview.pendingIds(document) - document.layout.referenceLayerIds
        val refreshed = (refresh ?: generation.refreshLayerIds).toSet()
        refreshed.forEach { id ->
            require(document.source.layers.any { it.id.raw == id }) { "Layer not found: $id" }
            require(id !in pending && id !in document.layout.referenceLayerIds) { "Layer $id has not been generated yet" }
        }
        var candidate = document.copy(
            layerOverrides = document.layerOverrides + generation.pendingClassifications,
            layout = document.layout.copy(generation = WorkspaceGeneration.Generated.copy(
                refreshLayerIds = generation.refreshLayerIds - refreshed)),
        )
        if (candidate.scene.meshes.isNotEmpty()) {
            val existingLayerIds = candidate.scene.meshes.mapNotNullTo(HashSet()) { it.layerId }
            val missingArtwork = candidate.source.layers.filter { layer ->
                layer.id.raw !in existingLayerIds &&
                    layer.id.raw !in candidate.layout.referenceLayerIds &&
                    layer.raster.width > 0 && layer.raster.height > 0
            }.mapTo(LinkedHashSet()) { it.id.raw }
            if (missingArtwork.isNotEmpty()) {
                candidate = WorkspaceLayerInsertionEdits.materialize(candidate, model, missingArtwork, null, work::checkpoint)
            }
        }
        val stack = RigModifierStack.fromJson(requireNotNull(candidate.rigEdits.modifierStack))
        if (group == WorkspaceModifierPlan.RECOMMENDED_GROUP && stack.instances.isEmpty() && stack.appliedCapabilities.isEmpty() && group != "none")
            return WorkspacePresetSwitch.apply(candidate, "modern", work)
        val built = PSD2LivePipeline().buildPreview(
            source = candidate.source,
            config = candidate.config(),
            scene = candidate.scene,
            assets = candidate.assets,
            atlasState = candidate.atlas,
        )
        if (group == "none") return candidate
        val covered = (stack.instances.filter { it.type == RigSourceModifiers.SCAFFOLD }.flatMap { it.targets } +
            stack.appliedCapabilities.filter { it.type == RigSourceModifiers.SCAFFOLD }.flatMap { it.targets }).mapTo(HashSet()) { it.id }
        // The artwork that applied modifiers generated already moves with them.
        val targets = built.rig.puppet.drawables.filter { it.mesh != null && it.id.raw !in covered &&
            built.rig.ownLayerIdByDrawableId[it.id.raw]?.let { layer ->
                layer !in candidate.layout.referenceLayerIds && layer !in stack.appliedLayers } == true }
        if (targets.isEmpty()) return candidate
        val skin = stack.instances.singleOrNull { it.type == SkeletonSkinModifier.TYPE && it.id !in stack.appliedNodes }
        val next = WorkspaceModifierPlan.plan(built, stack, buildJsonObject {
            put("group", group)
            putJsonArray("targets") { targets.forEach { addJsonObject { put("kind", "mesh"); put("id", it.id.raw) } } }
        }).first
        return candidate.copy(rigEdits = candidate.rigEdits.copy(modifierStack = (if (skin == null) next else {
            val later = next.instances.filterNot { it.id == skin.id }.indexOfFirst {
                it.type in setOf("geometry.bend", "simulation", "swing", "physics", "motion") || it.type.startsWith("shadow.")
            }
            next.move(skin.id, if (later < 0) next.instances.lastIndex else later)
        }).toJson()).withSkeletonNode())
    }

    /**
     * [document] after the image of generated layer [id] was replaced: the rig keeps its geometry, and the next
     * generation may read the new pixels instead ([WorkspaceGeneration.refreshLayerIds]).
     */
    fun replacedGenerated(document: WorkspaceDocument, id: String): WorkspaceDocument {
        val generation = document.layout.generation
        if (!generation.generated || id in generation.refreshLayerIds || id in WorkspaceLayoutPreview.pendingIds(document)) return document
        return document.copy(layout = document.layout.copy(generation = generation.copy(refreshLayerIds = generation.refreshLayerIds + id)))
    }

    val schema: JsonObject by lazy {
        buildJsonObject {
            put("type", "object"); put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("state") { put("type", "string"); put("minLength", 1) }
                putJsonObject("preset_group") {
                    put("type", "string"); put("enum", JsonArray((WorkspaceModifierPlan.groups.keys + "none").map(::JsonPrimitive)))
                    put("description", "Preset group for source meshes not yet captured by a binding structure. Default: modern-standard. none keeps editable meshes without adding presets.")
                }
                putJsonObject("refresh_geometry") {
                    put("type", "array"); put("maxItems", 1024); putJsonObject("items") { put("type", "string"); put("minLength", 1) }
                    put("description", "Generated layers to mesh again from their current pixels (their image was replaced since). Omitted: every layer whose image was replaced; [] keeps all geometry.")
                }
            }
            put("required", JsonArray(listOf(JsonPrimitive("state"))))
        }
    }

    const val DESCRIPTION = "Generate the rig, or generate it again. A project created empty for Layout is not generated until this runs; " +
        "afterwards, layers placed since the last generation, classification and tag changes, and replaced images whose geometry should refresh " +
        "wait for it (workspace_inspect scope=generation lists them). The generators then make the rig from the layers as they are now and " +
        "merge it onto the user's edits: what the user left follows the new output, the user's keyforms, warps, physics, swings, skeleton and " +
        "glue stay, existing meshes keep their topology, and what does not carry over cleanly is reported in quality.regeneration. " +
        "Editing and export are available before generation too. One history edit."
}
