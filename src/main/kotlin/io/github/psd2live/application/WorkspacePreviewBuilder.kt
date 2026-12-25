package io.github.psd2live.application

import io.github.psd2live.core.authoredFromCheckpoint
import io.github.psd2live.core.extends
import io.github.psd2live.core.AuthoredRig
import io.github.psd2live.core.MaterializedRigCodec
import io.github.psd2live.core.PreviewRigSources
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigRegenerationCheckpoint
import io.github.psd2live.core.RigGenerationChange
import io.github.psd2live.core.VertexGroupJournal
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig
import io.github.psd2live.project.MaterializedRigStore
import io.github.psd2live.project.ProjectHeadCache
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.psd2live.core.legacy.RigGenerationMigration

/** Sees how far a preview build is, from 0 to 1, where no workspace job reports it - such as installing an opened project. */
internal class WorkspacePreviewProgress(val update: (Float) -> Unit) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<WorkspacePreviewProgress>
}

/** Rebuild and ordered replay are application work; adapters only project the resulting model. */
internal class WorkspacePreviewBuilder(
    private val modifierCachesEnabled: Boolean = true,
    deferRuntimeBundles: Boolean = false,
    private val observeBuildPlan: (WorkspaceBuildPlan) -> Unit = {},
) {
    private val pipeline = PSD2LivePipeline().also { it.deferRuntimeBundles = deferRuntimeBundles }

    private companion object {
        /** The binding key an imported model's checkpoints carry: its rig is bound to the import's atlas. */
        const val IMPORTED_BINDING = "cmo3-import"
    }

    private suspend fun progress(start: Float, end: Float): ProgressListener {
        val context = currentCoroutineContext()
        return ProgressListener { message, fraction ->
            context.ensureActive()
            context[WorkspacePreviewProgress]?.update(fraction.toFloat().coerceIn(0f, 1f))
            if (context[WorkspaceGenerationJobExecution] != null || context[WorkspacePartitionJobExecution] != null || context[WorkspaceGenerationUpdateJobExecution] != null || context[WorkspaceWarpJobExecution] != null || context[WorkspaceWarpControlJobExecution] != null || context[WorkspaceLayerJobExecution] != null)
                context[WorkspaceJobContext]?.progress(start + (end - start) * fraction.toFloat().coerceIn(0f, 1f), message)
        }
    }

    /**
     * [document] with every mesh of [current] pinned to the ID it has now ([io.github.psd2live.document.RigEditOverlay.splitDrawableIds]),
     * when the edit changes what the generators read - a layer added or removed, a classification or generation setting
     * changed. Generated mesh IDs are otherwise derived from classification and sibling order, so such an edit would
     * rename a mesh (or renumber its siblings) and the regeneration merge would keep the user's old mesh beside a new
     * one. A layer's mesh keeps its ID for good once pinned; new layers get theirs when they first generate.
     */
    private fun pinnedIdentities(document: WorkspaceDocument, current: RigPreviewModel, config: io.github.psd2live.document.PipelineConfig): WorkspaceDocument {
        if (!document.layout.generation.generated || current.config.rigEdits.importedCmo3 != null || config.rigEdits.importedCmo3 != null) return document
        if (document.rigEdits.modifierStack == null && current.config.rigEdits.modifierStack == null &&
            (!pipeline.materializable(current.config) || !pipeline.materializable(config))) return document
        val layers = document.source.layers.mapTo(HashSet()) { it.id.raw }
        val sameLayers = current.analysis.source.layers.size == document.source.layers.size &&
            current.analysis.source.layers.zip(document.source.layers).all { (a, b) -> a.id == b.id && a.order == b.order }
        if (sameLayers && current.config.layerOverrides == config.layerOverrides &&
            (document.rigEdits.modifierStack != null || !RigGenerationChange.changed(current, config))) return document
        val pins = document.rigEdits.splitDrawableIds
        val merged = io.github.psd2live.core.RigMeshSeed.pinnedDrawableIds(current, pins, document.rigEdits.meshSeeds, layers)
        if (merged == pins) return document
        return document.copy(rigEdits = document.rigEdits.copy(splitDrawableIds = merged))
    }

    /**
     * Persist the generation baseline and ordered topology migration together with the settings, for every workspace.
     */
    suspend fun normalizeMeshEdits(input: WorkspaceDocument, current: RigPreviewModel): WorkspaceDocument {
        return normalizeGenerated(input, current)
    }

    private suspend fun normalizeGenerated(rawInput: WorkspaceDocument, current: RigPreviewModel): WorkspaceDocument {
        val input = if (rawInput.rigEdits.modifierStack != null || current.config.rigEdits.modifierStack != null) {
            pinnedIdentities(rawInput, current, rawInput.config())
        } else rawInput
        // Modifier edits own their generation boundary; never fold a reordered stack into a legacy regeneration.
        if (input.rigEdits.modifierStack != null || current.config.rigEdits.modifierStack != null) {
            val config = input.config()
            if (checkpoints(current, config, deletionOnly = true)) {
                // Modifier prefixes also replay the ordinary journal and no longer have the deleted artwork.
                return runInterruptible(Dispatchers.Default) {
                    input.copy(rigEdits = materialized(current, config).rigEdits)
                }
            }
            if (input.rigEdits.modifierStack != null && current.config.rigEdits.modifierStack != null &&
                current.analysis.source == input.source && current.config.layerOverrides == config.layerOverrides) {
                val droppedSeeds = current.config.rigEdits.meshSeeds.keys - input.rigEdits.meshSeeds.keys
                val changed = pipeline.meshSettingsChangedDrawableIds(current, config) +
                    pipeline.meshSettingsChangedDrawableIds(
                        current.copy(rig = current.baseRig, config = io.github.psd2live.core.modifier.RigModifierPipeline.ordinaryConfig(current.config).copy(meshOnly = true)),
                        io.github.psd2live.core.modifier.RigModifierPipeline.ordinaryConfig(config).copy(meshOnly = true),
                    )
                val knownIds = current.rig.puppet.drawables.mapTo(HashSet()) { it.id.raw }
                if (changed.isNotEmpty() && (input.rigEdits.checkpointIndex >= 0 || hasOrdinaryMeshVertexEdits(input.rigEdits, changed, knownIds))) {
                    val progress = progress(0.3f, 0.6f)
                    return runInterruptible(Dispatchers.Default) {
                        migrateModifierOrdinaryMeshes(input, current, config, changed, progress)
                    }
                }
                if (droppedSeeds.isNotEmpty() && input.rigEdits.importedCmo3 == null) {
                    return runInterruptible(Dispatchers.Default) {
                        val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(requireNotNull(input.rigEdits.modifierStack))
                        val seedConfig = io.github.psd2live.core.RigMeshSeed.seedRecipeConfig(config, stack)
                        val refreshed = io.github.psd2live.core.RigMeshSeed.captureNeutral(current, seedConfig, pipeline.meshCache, droppedSeeds)
                        if (refreshed.isEmpty()) input
                        else {
                            val transitions = seedTransitions(current.config.rigEdits.meshSeeds, refreshed, current.config.rigEdits)
                            val resampled = io.github.psd2live.core.MeshSpatialResampler.resampleOverlay(
                                input.rigEdits.copy(meshSeeds = input.rigEdits.meshSeeds + refreshed),
                                transitions,
                                resampleJournal = true,
                                migrateSimBakes = true,
                            )
                            input.copy(rigEdits = resampled)
                        }
                    }
                }
            }
            return input
        }
        val progress = progress(0.3f, 0.6f)
        return runInterruptible(Dispatchers.Default) {
            val document = pinnedIdentities(input, current, input.config())
            val decoded = document.config()
            val config = if ("drawOrderOverrides" in document.settings) decoded
                else decoded.copy(drawOrderOverrides = current.config.drawOrderOverrides)
            // An imported model has no generated rig to merge onto: its groups follow the skeleton's new vertices here.
            if (config.rigEdits.importedCmo3 != null && current.config.rigEdits.skeleton != config.rigEdits.skeleton &&
                (current.rig.puppet.vertexGroups.isNotEmpty() || config.rigEdits.authoringJournal.any {
                    it["op"]?.jsonPrimitive?.contentOrNull in setOf(VertexGroupJournal.PUT, VertexGroupJournal.DELETE)
                })) {
                // Skeleton refinement changes generated vertex indices before the journal replays.
                // Replay topology first, then carry the final painted groups onto the rebuilt mesh.
                val journal = config.rigEdits.authoringJournal.filterNot {
                    it["op"]?.jsonPrimitive?.contentOrNull in setOf(VertexGroupJournal.PUT, VertexGroupJournal.DELETE)
                }
                val overlay = config.rigEdits.copy(authoringJournal = journal)
                val rebuilt = io.github.psd2live.core.RigBuildProfile.stage("normalize: build without vertex groups") {
                    pipeline.buildPreview(document.source, config.copy(rigEdits = overlay), progress) }
                // Bone binding can change a mesh's parent space. Resample in a common neutral canvas
                // space so the weights stay on the artwork instead of moving with that local frame.
                val previous = restMeshesToCanvasSpaceRig(current.rig.puppet)
                val replacement = restMeshesToCanvasSpaceRig(rebuilt.rig.puppet)
                val groups = previous.vertexGroups.map { group ->
                    val oldMesh = requireNotNull(previous.drawables.single { it.id == group.drawableId }.mesh)
                    val newMesh = requireNotNull(replacement.drawables.single { it.id == group.drawableId }.mesh)
                    VertexGroupJournal.resample(group, oldMesh, newMesh)
                }
                return@runInterruptible document.copy(rigEdits = overlay.copy(authoringJournal = journal + groups.map(VertexGroupJournal::encode)))
            }
            // A parent override is a generation input (the base hangs the layer's mesh there), so on a generated model,
            // whose builds start from a checkpoint without generating the base, it changes the rig only as a regeneration.
            val reparented = pipeline.materializable(config) && pipeline.materializable(current.config) &&
                pipeline.generatedParentOverrides(current.config) != pipeline.generatedParentOverrides(config)
            if (RigGenerationChange.changed(current, config) || reparented) {
                // A generated model merges what the generators make now onto the user's rig and checkpoints the result
                // ([RigRegenerationCheckpoint]). Only an imported model, which has no generated rig to merge onto, records
                // the migration in its journal.
                // The merge starts from the rig at the end of [current]'s journal, so the edit may only add entries after it:
                // replaying rewritten ones on the new generation is what the merge replaces.
                if (pipeline.materializable(config) && pipeline.materializable(current.config)) {
                    require(config.rigEdits.continues(current.config.rigEdits)) {
                        "A change to how the rig is generated cannot also rewrite earlier rig edits; commit them separately"
                    }
                    RigRegenerationCheckpoint.checkpointed(pipeline, current, config, document.source,
                        { progress.update("Merging regenerated rig", 0.5) }, currentSource = true)
                        ?.let { document.copy(rigEdits = it.rigEdits) } ?: document
                } else {
                    val prepared = RigGenerationMigration.prepare(pipeline, current, config, document.source, progress)
                    document.copy(rigEdits = prepared.rigEdits, generationSource = prepared.generationSource, meshSource = prepared.meshSource)
                }
            }
            // Source replacement without a generation transition uses its specific source command.
            else if ((current.analysis.source !== document.source && current.analysis.source != document.source) ||
                current.config.layerOverrides != config.layerOverrides) document
            else {
                val changed = pipeline.meshSettingsChangedDrawableIds(current, config)
                val droppedSeeds = current.config.rigEdits.meshSeeds.keys - document.rigEdits.meshSeeds.keys
                if (changed.isEmpty() && droppedSeeds.isEmpty()) document else {
                    val prepared = if (changed.isEmpty()) config else pipeline.rebuildPreview(current, config, progress).config
                    val reseeded = if (droppedSeeds.isNotEmpty() && prepared.rigEdits.importedCmo3 == null &&
                        prepared.rigEdits.authoringJournal == document.rigEdits.authoringJournal) {
                        val refreshed = io.github.psd2live.core.RigMeshSeed.captureNeutral(current, prepared, pipeline.meshCache, droppedSeeds)
                        val transitions = seedTransitions(current.config.rigEdits.meshSeeds, refreshed, current.config.rigEdits)
                        io.github.psd2live.core.MeshSpatialResampler.resampleOverlay(
                            prepared.rigEdits.copy(meshSeeds = prepared.rigEdits.meshSeeds + refreshed),
                            transitions,
                            resampleJournal = true,
                            migrateSimBakes = true,
                        )
                    } else if (droppedSeeds.isNotEmpty() && prepared.rigEdits.authoringJournal != document.rigEdits.authoringJournal) {
                        // A topology migration record replays on top of the pre-edit seed baseline.
                        prepared.rigEdits.copy(meshSeeds = current.config.rigEdits.meshSeeds + prepared.rigEdits.meshSeeds)
                    } else prepared.rigEdits
                    document.copy(rigEdits = reseeded, generationSource = prepared.generationSource,
                        meshSource = prepared.meshSource)
                }
            }
        }
    }

    /**
     * [config] - which continues [current]'s edits - with [current]'s authored rig checkpointed where [current]'s journal
     * ends, before the entries [config] adds. The checkpoint stores the generated rig the last one stored (the generation
     * has not changed since, or a regeneration would have checkpointed), else [current]'s base, so a later "update
     * generation" has the generation to compare against.
     */
    private fun materialized(current: RigPreviewModel, config: io.github.psd2live.document.PipelineConfig): io.github.psd2live.document.PipelineConfig {
        val before = current.config.rigEdits
        val authored = current.authored
        // An imported model's rig is bound to the import's own atlas, which no binding key describes: its checkpoint is only
        // replayed on that base (never built from alone), and stores no generation - its base is the import, not regenerated.
        if (!pipeline.materializable(current.config)) {
            val record = io.github.psd2live.core.RigCheckpoint.encode(authored, IMPORTED_BINDING)
            val journal = ArrayList(config.rigEdits.authoringJournal).apply { add(before.authoringJournal.size, record) }
            return config.copy(rigEdits = config.rigEdits.copy(authoringJournal = journal))
        }
        val bindingKey = current.sources.bindingKey ?: pipeline.bindingKey(current.analysis.source, current.config)
        val stored = before.checkpointIndex.takeIf { it >= 0 }?.let { before.authoringJournal[it]["generated"] as? kotlinx.serialization.json.JsonObject }
        val record = if (stored != null) kotlinx.serialization.json.JsonObject(
                io.github.psd2live.core.RigCheckpoint.encode(authored, bindingKey) + ("generated" to stored))
            else io.github.psd2live.core.RigCheckpoint.encode(authored, bindingKey,
                generated = io.github.psd2live.core.AuthoredRig(current.baseRig.copy(puppet = current.baseRig.resolvedPuppet()), emptyList()))
        val journal = ArrayList(config.rigEdits.authoringJournal).apply { add(before.authoringJournal.size, record) }
        return config.copy(rigEdits = config.rigEdits.copy(authoringJournal = journal))
    }

    /**
     * Whether [config] - an edit of [current]'s document - checkpoints [current]'s authored rig before its entries
     * ([io.github.psd2live.document.RigEditOverlay.checkpointsBeforeEntries]): it continues [current]'s journal, adds no
     * checkpoint of its own, and adds entries (any continuing edit, while the journal replays legacy records).
     */
    private fun checkpoints(current: RigPreviewModel, config: io.github.psd2live.document.PipelineConfig, deletionOnly: Boolean = false): Boolean {
        val before = current.config.rigEdits
        if (pipeline.materializable(current.config) != pipeline.materializable(config) || !config.rigEdits.continues(before)) return false
        if (config.rigEdits.checkpointIndex >= before.authoringJournal.size) return false
        // A deleted layer takes its artwork along: nothing before its deletion (its own creation record) may replay again.
        val added = config.rigEdits.authoringJournal.subList(before.authoringJournal.size, config.rigEdits.authoringJournal.size)
        if (added.any { it["op"]?.jsonPrimitive?.contentOrNull == io.github.psd2live.core.LayerDeletionJournal.OP }) return true
        // Freeze recovered topology-drifted history behind a checkpoint once on the next continuing edit.
        if (deletionOnly && before.checkpointIndex < 0 && current.rig.supersededEntryNotes.isNotEmpty() && added.isNotEmpty()) return true
        if (deletionOnly || !before.checkpointsBeforeEntries) return false
        return before.replaysLegacy || config.rigEdits.authoringJournal.size > before.authoringJournal.size
    }

    private fun hasOrdinaryMeshVertexEdits(
        overlay: io.github.psd2live.document.RigEditOverlay,
        changed: Set<String>,
        knownIds: Set<String> = emptySet(),
    ): Boolean {
        if (io.github.psd2live.core.MeshGenerationBaseline.present(overlay)) return true
        val addressed = io.github.psd2live.core.SkeletonCanvasSkin.addressedCounts(overlay).keys
        fun matchesChanged(id: String): Boolean =
            io.github.psd2live.core.LegacyMeshIdLookup.matches(changed, id, knownIds)
        if (addressed.any(::matchesChanged)) return true
        return overlay.authoringJournal.any { command ->
            val op = command["op"]?.jsonPrimitive?.contentOrNull
            if (op == "canvas_glue_edit") {
                val meshA = command["mesh_a"]?.jsonPrimitive?.contentOrNull
                val meshB = command["mesh_b"]?.jsonPrimitive?.contentOrNull
                return@any (meshA != null && matchesChanged(meshA)) || (meshB != null && matchesChanged(meshB))
            }
            val targetId = when (op) {
                "canvas_topology", io.github.psd2live.core.RasterMeshJournal.OP -> command["id"]?.jsonPrimitive?.contentOrNull
                io.github.psd2live.core.VertexGroupJournal.PUT,
                io.github.psd2live.core.VertexGroupJournal.DELETE -> command["target"]?.jsonPrimitive?.contentOrNull?.removePrefix("mesh:")
                io.github.psd2live.core.DeformInfluenceJournal.OP_PUT,
                io.github.psd2live.core.DeformInfluenceJournal.SLICE_PUT -> command["mesh_id"]?.jsonPrimitive?.contentOrNull
                "path_put" -> command["drawable_id"]?.jsonPrimitive?.contentOrNull
                    ?: command["target"]?.jsonPrimitive?.contentOrNull?.removePrefix("mesh:")
                else -> null
            }
            targetId?.let(::matchesChanged) == true
        }
    }

    private fun migrateModifierOrdinaryMeshes(
        input: WorkspaceDocument,
        current: RigPreviewModel,
        config: io.github.psd2live.document.PipelineConfig,
        changed: Set<String>,
        progress: ProgressListener,
    ): WorkspaceDocument {
        val ordinaryCurrent = io.github.psd2live.core.modifier.RigModifierPipeline.ordinaryConfig(current.config).copy(meshOnly = true)
        val ordinaryNext = io.github.psd2live.core.modifier.RigModifierPipeline.ordinaryConfig(config).copy(meshOnly = true)
        // Preserve the pre-edit meshSeeds as the replay baseline so existing journal entries
        // (such as vertex groups) replay cleanly before MaterializedMeshRebuild appends raster_mesh_replace.
        val baselineEdits = ordinaryNext.rigEdits.copy(meshSeeds = current.config.rigEdits.meshSeeds + ordinaryNext.rigEdits.meshSeeds)
        val frozen = io.github.psd2live.core.MaterializedMeshRebuild.freeze(current.copy(config = ordinaryCurrent), ordinaryNext.copy(rigEdits = baselineEdits))
        val fullConfig = io.github.psd2live.core.RigLayerDeletion.generationConfig(frozen)
        val preceding = if (ordinaryNext.rigEdits.importedCmo3 == null) {
            pipeline.buildOrdinaryPreview(
                current.analysis.source,
                fullConfig,
                ProgressListener { message, fraction -> progress.update(message, fraction * 0.25) },
                current.modifierAuthorAtlas ?: current.atlas,
            )
        } else {
            io.github.psd2live.core.Cmo3ModelImport.paintingPreview(pipeline, current.analysis.source, fullConfig)
        }
        val changedOrdinary = pipeline.meshSettingsChangedDrawableIds(preceding.copy(config = ordinaryCurrent), fullConfig)
            .filterTo(LinkedHashSet()) { it in changed }
        if (changedOrdinary.isEmpty()) return input
        val migrated = io.github.psd2live.core.MaterializedMeshRebuild.prepare(
            pipeline,
            preceding,
            fullConfig,
            changedOrdinary,
            ProgressListener { message, fraction -> progress.update(message, 0.25 + fraction * 0.75) },
        )
        val addedCommands = migrated.rigEdits.authoringJournal.drop(fullConfig.rigEdits.authoringJournal.size)
        val replayedPuppet = addedCommands.fold(preceding.rig.puppet) { acc, cmd ->
            if (cmd["op"]?.jsonPrimitive?.contentOrNull == io.github.psd2live.core.RasterMeshJournal.OP) {
                io.github.psd2live.core.RasterMeshJournal.replay(acc, cmd)
            } else acc
        }
        val transitions = io.github.psd2live.core.MeshSpatialResampler.transitionsBetween(preceding.rig.puppet, replayedPuppet, changedOrdinary)
        val resampledInputOverlay = io.github.psd2live.core.MeshSpatialResampler.resampleOverlay(
            input.rigEdits,
            transitions,
            resampleJournal = false,
            migrateSimBakes = true,
        )
        return input.copy(
            rigEdits = resampledInputOverlay.copy(
                authoringJournal = migrated.rigEdits.authoringJournal,
                splitBaselineLayerIds = migrated.rigEdits.splitBaselineLayerIds,
                splitDrawableIds = migrated.rigEdits.splitDrawableIds,
                meshSeeds = baselineEdits.meshSeeds,
                skeleton = migrated.rigEdits.skeleton ?: resampledInputOverlay.skeleton,
                colliders = migrated.rigEdits.colliders,
                meshColliders = migrated.rigEdits.meshColliders,
                simEdits = migrated.rigEdits.simEdits,
            ),
            generationSource = migrated.generationSource ?: input.generationSource,
            meshSource = migrated.meshSource ?: input.meshSource,
        )
    }

    private fun seedTransitions(
        previousSeeds: Map<String, kotlinx.serialization.json.JsonObject>,
        refreshedSeeds: Map<String, kotlinx.serialization.json.JsonObject>,
        overlay: io.github.psd2live.document.RigEditOverlay,
    ): Map<String, io.github.psd2live.core.MeshSpatialResampler.MeshTransition> {
        val renames = io.github.psd2live.core.RigIdConversion.renames(overlay.authoringJournal).of("mesh")
        val out = LinkedHashMap<String, io.github.psd2live.core.MeshSpatialResampler.MeshTransition>()
        for ((layerId, newJson) in refreshedSeeds) {
            val oldJson = previousSeeds[layerId] ?: continue
            val oldSeed = io.github.psd2live.core.ArtPrimitiveV2.decodePrimitive(oldJson, 0)
            val newSeed = io.github.psd2live.core.ArtPrimitiveV2.decodePrimitive(newJson, 0)
            if (oldSeed.positions.contentEquals(newSeed.positions) && oldSeed.triangles.contentEquals(newSeed.triangles)) continue
            val currentMeshId = renames[newSeed.drawableId.raw] ?: newSeed.drawableId.raw
            out[currentMeshId] = io.github.psd2live.core.MeshSpatialResampler.MeshTransition(
                meshId = currentMeshId,
                oldCanvasPositions = oldSeed.positions,
                oldIndices = oldSeed.triangles,
                newCanvasPositions = newSeed.positions,
                newIndices = newSeed.triangles,
            )
        }
        return out
    }

    /**
     * [model] - the build of an edit of [current]'s imported model - with its authored rig checkpointed after the entries
     * the edit added, when one of them is a record that replays on the import (a partition, a depth split, a migration):
     * an import has no generated rig to merge a split or a settings change onto, so these records replay once, in the
     * edit's own build, and every later build, open and undo starts after them.
     */
    private fun importedRecordsCheckpointed(model: RigPreviewModel, current: RigPreviewModel?): RigPreviewModel {
        if (current == null || pipeline.materializable(model.config) || pipeline.materializable(current.config)) return model
        val overlay = model.config.rigEdits
        val before = current.config.rigEdits.authoringJournal
        if (!overlay.continues(current.config.rigEdits) || overlay.authoringJournal.size <= before.size) return model
        val added = overlay.authoringJournal.subList(before.size, overlay.authoringJournal.size)
        if (added.none(io.github.psd2live.document.RigEditOverlay::isLegacyRecord)) return model
        val record = io.github.psd2live.core.RigCheckpoint.encode(model.authored, IMPORTED_BINDING)
        return model.copy(config = model.config.copy(rigEdits = overlay.copy(authoringJournal = overlay.authoringJournal + record)))
    }

    /**
     * Whether [document] differs from [current]'s inputs only in layers the generators never read - layers whose meshes
     * creation records own, added or removed - and in layer moves: then the generated rig cannot have changed, and the
     * build skips generating it again to compare.
     */
    private fun onlyUsersLayersChanged(current: RigPreviewModel, document: WorkspaceDocument, config: io.github.psd2live.document.PipelineConfig): Boolean {
        // Only the journal may differ (the edit's own entries); the skeleton, pins and the rest of the overlay feed generation.
        if (current.config.copy(rigEdits = config.rigEdits) != config ||
            current.config.rigEdits.copy(authoringJournal = config.rigEdits.authoringJournal) != config.rigEdits) return false
        val before = current.analysis.source.layers.associateBy { it.id.raw }
        val after = document.source.layers.associateBy { it.id.raw }
        val created = io.github.psd2live.core.RigGenerationSource.createdCoverage(config.rigEdits).keys +
            io.github.psd2live.core.RigGenerationSource.createdCoverage(current.config.rigEdits).keys
        // Reference layers stay out of generation: their opacity is the only source field an edit may change.
        val references = document.layout.referenceLayerIds
        for ((id, layer) in after) {
            val old = before[id] ?: if (id in created) continue else return false
            if (old !== layer && old != layer && !(old is io.github.psd2live.document.WorkspaceSourceLayer && layer is io.github.psd2live.document.WorkspaceSourceLayer &&
                    (id in created || old.order == layer.order) &&
                    (old.copy(layerTransform = null, order = 0) == layer.copy(layerTransform = null, order = 0) ||
                        (id in references && old.copy(layerTransform = null, order = 0, opacity = layer.opacity) ==
                            layer.copy(layerTransform = null, order = 0))))) return false
        }
        return before.keys.all { it in after || it in created }
    }

    /**
     * The complete editable model of [document], with ordinary ordered replay for all layers.
     */
    suspend fun build(document: WorkspaceDocument, current: RigPreviewModel? = null,
                      legacyDrawOrders: Map<String, Float> = current?.config?.drawOrderOverrides.orEmpty()): RigPreviewModel =
        // The reference layers in the model sit in its guide-image part.
        WorkspaceReferenceMeshes.sketched(buildGenerated(document, current, legacyDrawOrders), document)

    private suspend fun buildGenerated(document: WorkspaceDocument, current: RigPreviewModel?,
                                       legacyDrawOrders: Map<String, Float>): RigPreviewModel =
        importedRecordsCheckpointed(buildModel(document, current, legacyDrawOrders), current).let { model ->
            // A model reused across a layer move carries the moved layers, so the canvas and paint read where they now are.
            if (model.analysis.source !== document.source && model.analysis.source != document.source &&
                pipeline.sameArt(model.analysis.source, document.source, document.layout.referenceLayerIds))
                model.copy(analysis = model.analysis.copy(source = document.source)).retainModifierCachesFrom(model)
            else model
        }

    private suspend fun buildModel(document: WorkspaceDocument, current: RigPreviewModel?,
                                   legacyDrawOrders: Map<String, Float>): RigPreviewModel {
        val progress = progress(0.6f, 0.85f)
        val draftInputs = currentCoroutineContext()[WorkspaceModifierDraftInputs]
        return runInterruptible(Dispatchers.Default) {
            val decoded = document.config()
            // Early v1 projects stored draw orders only in their saved presentation. Keep historical
            // documents and node IDs immutable; new documents carry this generation input explicitly.
            val config = if ("drawOrderOverrides" in document.settings) decoded
                else decoded.copy(drawOrderOverrides = legacyDrawOrders)
            if (config.rigEdits.modifierStack != null || current?.config?.rigEdits?.modifierStack != null) {
                val prepared = draftInputs?.pipeline
                val inputs = WorkspaceBuildInputs(document, config,
                    io.github.psd2live.core.modifier.ModifierPluginStore.shared.revision.value,
                    io.github.psd2live.i18n.I18n.currentLanguage.toString(), prepared?.rawSourceRotations ?: pipeline.rawSourceRotations)
                val previous = current?.modifierEvaluation?.buildInputs as? WorkspaceBuildInputs
                val plan = WorkspaceBuildPlanner.plan(previous, inputs,
                    WorkspaceBuildPlanner.completeBundledReads(previous, inputs), modifierCachesEnabled)
                WorkspaceBuildPlanner.record(plan)
                observeBuildPlan(plan)
                val before = current?.config?.rigEdits?.modifierStack
                val after = config.rigEdits.modifierStack
                val headRevision = if (after != null && config == decoded && ProjectHeadCache.enabled) WorkspaceRevisions.of(document) else null
                val headFingerprint = headRevision?.let { rev ->
                    io.github.psd2live.core.modifier.ModifierHeadCacheCodec.fingerprint(rev, config, inputs.rawSourceRotations)
                }
                fun rememberModifierHead(model: RigPreviewModel): RigPreviewModel = model.also { built ->
                    if (headRevision != null && headFingerprint != null) {
                        ProjectHeadCache.rememberModifierHead(headRevision, headFingerprint) {
                            io.github.psd2live.core.modifier.ModifierHeadCacheCodec.encode(built, headFingerprint)
                        }
                    }
                }
                if (current == null && modifierCachesEnabled && headRevision != null && headFingerprint != null && prepared == null) {
                    val exactBytes = ProjectHeadCache.lookupModifierHead(headRevision, headFingerprint)
                    if (exactBytes != null) {
                        val restored = io.github.psd2live.core.modifier.ModifierHeadCacheCodec.tryRestore(
                            pipeline = pipeline,
                            artwork = document.source,
                            config = config,
                            expectedFingerprint = headFingerprint,
                            bytes = exactBytes,
                            progress = progress,
                            previousAtlas = null,
                            buildInputs = inputs,
                        )
                        if (restored != null) {
                            return@runInterruptible restored
                        }
                    } else if (after != null && io.github.psd2live.core.modifier.ModifierPluginCatalog.missingInstances(
                            io.github.psd2live.core.modifier.RigModifierStack.fromJson(after),
                        ).isNotEmpty()
                    ) {
                        ProjectHeadCache.lookupModifierHeadForMissingPlugins(headRevision)?.let { cachedBytes ->
                            val restored = io.github.psd2live.core.modifier.ModifierHeadCacheCodec.tryRestore(
                                pipeline = pipeline,
                                artwork = document.source,
                                config = config,
                                expectedFingerprint = null,
                                bytes = cachedBytes,
                                progress = progress,
                                previousAtlas = null,
                                buildInputs = inputs,
                                requireActiveForMissingPlugins = true,
                            )
                            if (restored != null) {
                                return@runInterruptible restored
                            }
                        }
                    }
                }
                if (current != null && after != null && before == after && current.analysis.source != document.source) {
                    io.github.psd2live.core.modifier.RigModifierPipeline.tryRebindBakedTextures(
                        pipeline = pipeline,
                        current = current,
                        artwork = document.source,
                        config = config,
                        progress = progress,
                    )?.let { rebound ->
                        return@runInterruptible rememberModifierHead(rebound.also {
                            it.modifierEvaluation = it.modifierEvaluation?.copy(buildInputs = inputs)
                        })
                    }
                }
                if (plan.route == WorkspaceBuildRoute.EXISTING_PIPELINE) {
                    // Keep established cache-key checks for empty stacks and non-pilot edits, including
                    // layer/parameter renames and simulation preparation. No new reuse is authorized here.
                    val environmentUnchanged = previous == null || (previous.pluginRevision == inputs.pluginRevision &&
                        previous.language == inputs.language && previous.rawSourceRotations == inputs.rawSourceRotations)
                    if (current != null && before != null && after != null && environmentUnchanged &&
                        current.analysis.source == document.source && before - "organization" == after - "organization" &&
                        config.copy(rigEdits = config.rigEdits.copy(modifierStack = before)) == current.config) {
                        if (!pipeline.deferRuntimeBundles) current.runtimeBundle.materialize()
                        return@runInterruptible rememberModifierHead(current.copy(config = config).retainModifierCachesFrom(current).also {
                            it.modifierEvaluation = it.modifierEvaluation?.copy(buildInputs = inputs)
                        })
                    }
                    val existing = prepared?.apply { deferRuntimeBundles = pipeline.deferRuntimeBundles }
                        ?: pipeline.apply { reuseModifierInputs(current) }
                    return@runInterruptible rememberModifierHead(existing.buildPreview(document.source, config, progress, current?.atlas)
                        .also { model -> model.modifierEvaluation = model.modifierEvaluation?.copy(buildInputs = inputs) })
                }
                // Candidate-local pipeline state prevents a failed attempt from replacing the current snapshot.
                // Sharing the existing owner is allowed only when the author-input keys may be checked again.
                val candidate = PSD2LivePipeline().apply { rawSourceRotations = inputs.rawSourceRotations }
                if (!plan.fullyInvalidated) {
                    candidate.reuseModifierInputs(current)
                    val reusable = plan.modifiers.filter { it.action == WorkspaceBuildAction.CHECK_EXISTING_KEY }.mapTo(HashSet()) { it.id }
                    candidate.modifierCache.snapshot = candidate.modifierCache.snapshot?.let { saved -> saved.copy(
                        algorithms = saved.algorithms.filterKeys { it in reusable },
                        readAlgorithms = saved.readAlgorithms.filterKeys { it in reusable }) }
                }
                // Preparation remains responsible for baked draft content, but its speculative caches do not
                // bypass this plan. Do not release an owner still backing the captured current model.
                prepared?.modifierBuildOwner?.takeIf { it !== candidate.modifierBuildOwner && it !== current?.modifierBuildOwner && !it.published }?.close()
                return@runInterruptible rememberModifierHead(candidate.buildPreview(document.source, config, progress,
                    current?.atlas?.takeIf { plan.stages.single { it.stage == WorkspaceBuildStage.ATLAS }.action == WorkspaceBuildAction.CHECK_EXISTING_KEY })
                    .also { model -> model.modifierEvaluation = model.modifierEvaluation?.copy(buildInputs = inputs) })
            }
            val materializable = pipeline.materializable(config)
            val revision = if (materializable) WorkspaceRevisions.of(document) else null
            val fast = current != null && pipeline.canFastUpdateRig(current, document.source, config, document.layout.referenceLayerIds)
            // A revision built before - in this process or by whoever saved the archive - builds from its authored rig,
            // unless the current model updates more cheaply: entries added to its journal act on its authored rig, any other
            // edit of a checkpointed journal replays the entries after the checkpoint, and with its base at hand an edit of
            // a journal without one replays from the replay checkpoints.
            val cheaper = fast && (current.sources.baseKnown || config.rigEdits.checkpointIndex >= 0 || config.rigEdits.extends(current.config.rigEdits))
            // A stored rig is the revision's data: on an atlas this build packs differently it moves onto the new
            // tiles rather than giving way to a replay this build may not reproduce.
            if (revision != null && !cheaper) lookupMaterialized(revision)?.let { stored ->
                pipeline.materializedPreview(document.source, config, stored.authored, stored.bindingKey, progress, current?.atlas, rebind = true)
                    ?.let { model -> return@runInterruptible model }
            }
            // The generated rig changed under the journal: merge onto the new one and checkpoint, instead of replaying old entries on it.
            // Before the journal's own checkpoint: that holds the rig of the old generation (a skeleton committed after it would not bake).
            if (current != null && !fast && revision != null && pipeline.materializable(current.config) &&
                config.rigEdits.continues(current.config.rigEdits) && !onlyUsersLayersChanged(current, document, config)) {
                RigRegenerationCheckpoint.checkpointed(pipeline, current, config, document.source, { progress.update("Merging regenerated rig", 0.5) },
                    currentSource = RigGenerationChange.changed(current, config))
                    ?.let { checkpointed ->
                        val model = pipeline.buildPreview(document.source, checkpointed, progress, current.atlas)
                        rememberMaterialized(WorkspaceRevisions.of(document.copy(rigEdits = checkpointed.rigEdits)), checkpointed.rigEdits,
                            model.sources) { model.sources.bindingKey }
                        return@runInterruptible model
                    }
            }
            // An edit adding entries to a journal without a checkpoint, or with many entries after it, checkpoints the authored
            // rig first, so builds of later edits replay only the entries after it; a journal still replaying records only
            // older builds wrote replays them this once.
            if (current != null && checkpoints(current, config)) {
                val materialized = materialized(current, config)
                val model = (if (fast) pipeline.updateRigEdits(current, materialized) else null)
                    ?: (if (revision != null) materialized.rigEdits.authoredFromCheckpoint()?.let { (authored, bindingKey) ->
                        pipeline.materializedPreview(document.source, materialized, authored, bindingKey, progress, current.atlas, rebind = true)
                    } else null)
                    ?: pipeline.buildPreview(document.source, materialized, progress, current.atlas)
                if (revision != null) rememberMaterialized(WorkspaceRevisions.of(document.copy(rigEdits = materialized.rigEdits)),
                    materialized.rigEdits, model.sources) { pipeline.bindingKey(document.source, materialized) }
                return@runInterruptible model
            }
            // The journal's checkpoint is the authored rig itself: build from it, re-bound when the atlas moved.
            if (revision != null && !cheaper) config.rigEdits.authoredFromCheckpoint()?.let { (authored, bindingKey) ->
                pipeline.materializedPreview(document.source, config, authored, bindingKey, progress, current?.atlas, rebind = true)
                    ?.let { model ->
                        rememberMaterialized(revision, config.rigEdits, model.sources) { model.sources.bindingKey }
                        return@runInterruptible model
                    }
            }
            val model = when {
                fast -> pipeline.updateRigEdits(current, config, stored = revision?.takeIf { !config.rigEdits.extends(current.config.rigEdits) }
                    ?.let(::lookupMaterialized)?.authored)
                current != null && (current.analysis.source === document.source || current.analysis.source == document.source) &&
                    current.config.copy(parentOverrides = config.parentOverrides, rigEdits = config.rigEdits,
                        drawOrderOverrides = config.drawOrderOverrides, hairSimulationFront = config.hairSimulationFront,
                        hairSimulationBack = config.hairSimulationBack, seeThroughBrows = config.seeThroughBrows,
                        seeThroughEyes = config.seeThroughEyes, seeThroughOpacity = config.seeThroughOpacity) == config ->
                    pipeline.rebuildPreview(current, config, progress)
                // A source edit (paint, image replace, their undo) rebuilds in full; the current atlas only lends
                // the pages and preview PNG strips its pixels did not change.
                else -> pipeline.buildPreview(document.source, config, progress, current?.atlas)
            }
            if (revision != null) rememberMaterialized(revision, config.rigEdits, model.sources) {
                pipeline.bindingKey(document.source, config)
            }
            model
        }
    }

    private fun rememberMaterialized(
        revision: String,
        overlay: io.github.psd2live.document.RigEditOverlay,
        sources: PreviewRigSources,
        bindingKey: () -> String?,
    ) = MaterializedRigStore.remember(
        revision = revision,
        immediateBindingKey = { sources.bindingKey },
        saveBindingKey = bindingKey,
        authored = { sources.authored(overlay) },
        encode = { authored, key -> MaterializedRigCodec.index(authored, key) },
    )

    private fun lookupMaterialized(revision: String): MaterializedRigStore.Entry<AuthoredRig>? =
        MaterializedRigStore.lookup(revision) { index ->
            val decoded = MaterializedRigCodec.fromIndex(index)
            MaterializedRigStore.Entry(decoded.authored, decoded.bindingKey)
        }
}
