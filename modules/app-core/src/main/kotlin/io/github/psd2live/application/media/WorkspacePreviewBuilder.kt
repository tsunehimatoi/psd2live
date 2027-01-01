/**
 * Single-source preview model builder that evaluates direct scene states or
 * modifier stacks with head-cache restoration and reference guide attachment.
 */
package io.github.psd2live.application

import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.ProjectHeadCache
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray

/** Sees how far a preview build is, from 0 to 1, where no workspace job reports it - such as installing an opened project. */
class WorkspacePreviewProgress(val update: (Float) -> Unit) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<WorkspacePreviewProgress>
}

/** Single-source preview builder: evaluates clean `(AssetPool, SceneState, AtlasState)` or active modifier stacks. */
class WorkspacePreviewBuilder(
    private val modifierCachesEnabled: Boolean = true,
    deferRuntimeBundles: Boolean = true,
    private val observeBuildPlan: (WorkspaceBuildPlan) -> Unit = {},
) {
    private val pipeline = PSD2LivePipeline().also { it.deferRuntimeBundles = deferRuntimeBundles }

    private suspend fun progress(start: Float, end: Float): ProgressListener {
        val context = currentCoroutineContext()
        return ProgressListener { message, fraction ->
            context.ensureActive()
            context[WorkspacePreviewProgress]?.update(fraction.toFloat().coerceIn(0f, 1f))
            if (context[WorkspaceGenerationJobExecution] != null || context[WorkspacePartitionJobExecution] != null ||
                context[WorkspaceGenerationUpdateJobExecution] != null || context[WorkspaceWarpJobExecution] != null ||
                context[WorkspaceWarpControlJobExecution] != null || context[WorkspaceLayerJobExecution] != null)
                context[WorkspaceJobContext]?.progress(start + (end - start) * fraction.toFloat().coerceIn(0f, 1f), message)
        }
    }

    /** Clean SSOT documents require no legacy journal/baseline normalization. */
    suspend fun normalizeMeshEdits(input: WorkspaceDocument, current: RigPreviewModel): WorkspaceDocument = input

    private fun hasActiveModifierInstances(rigEdits: io.github.psd2live.document.RigEditOverlay): Boolean {
        val stackJson = rigEdits.modifierStack ?: return false
        val instances = stackJson["instances"] as? JsonArray ?: return false
        return instances.isNotEmpty()
    }

    private fun prefersDirectScenePipeline(document: WorkspaceDocument): Boolean {
        val s = document.scene
        val hasScene = s.meshes.isNotEmpty() || s.deformers.isNotEmpty() || s.parameters.isNotEmpty() ||
            s.parts.isNotEmpty() || s.parameterTree.isNotEmpty()
        if (!hasScene) return false
        return !hasActiveModifierInstances(document.rigEdits)
    }

    /** The complete editable model of [document], with reference guide meshes attached. */
    suspend fun build(
        document: WorkspaceDocument,
        current: RigPreviewModel? = null,
        legacyDrawOrders: Map<String, Float> = current?.config?.drawOrderOverrides.orEmpty(),
    ): RigPreviewModel = WorkspaceReferenceMeshes.sketched(buildModel(document, current, legacyDrawOrders), document)

    private suspend fun buildModel(
        document: WorkspaceDocument,
        current: RigPreviewModel?,
        legacyDrawOrders: Map<String, Float>,
    ): RigPreviewModel {
        val progress = progress(0.6f, 0.85f)
        val draftInputs = currentCoroutineContext()[WorkspaceModifierDraftInputs]
        return runInterruptible(Dispatchers.Default) {
            val decoded = document.config()
            val config = if ("drawOrderOverrides" in document.settings) decoded
                else decoded.copy(drawOrderOverrides = legacyDrawOrders)

            if (prefersDirectScenePipeline(document)) {
                val effAtlas = document.atlas.takeUnless { it == io.github.psd2live.document.atlas.AtlasState() } ?: config.atlas
                val (scenePreview, _) = pipeline.buildPreviewFromScene(
                    assets = document.assets,
                    scene = document.scene,
                    atlas = effAtlas,
                    rigEdits = config.rigEdits,
                    config = config,
                    progress = progress,
                    source = document.source,
                )
                return@runInterruptible scenePreview
            }

            if (config.rigEdits.modifierStack != null || current?.config?.rigEdits?.modifierStack != null) {
                val prepared = draftInputs?.pipeline
                val inputs = WorkspaceBuildInputs(
                    document,
                    config,
                    io.github.psd2live.core.modifier.ModifierPluginStore.shared.revision.value,
                    io.github.psd2live.i18n.I18n.currentLanguage.toString(),
                    prepared?.rawSourceRotations ?: pipeline.rawSourceRotations,
                )
                val previous = current?.modifierEvaluation?.buildInputs as? WorkspaceBuildInputs
                val plan = WorkspaceBuildPlanner.plan(
                    previous,
                    inputs,
                    WorkspaceBuildPlanner.completeBundledReads(previous, inputs),
                    modifierCachesEnabled,
                )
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
                if (plan.route == WorkspaceBuildRoute.EXISTING_PIPELINE) {
                    val environmentUnchanged = previous == null || (previous.pluginRevision == inputs.pluginRevision &&
                        previous.language == inputs.language && previous.rawSourceRotations == inputs.rawSourceRotations)
                    val sceneUnchanged = previous != null &&
                        previous.document.scene == document.scene &&
                        previous.document.assets == document.assets &&
                        previous.document.atlas == document.atlas
                    if (current != null && before != null && after != null && environmentUnchanged && sceneUnchanged &&
                        current.analysis.source == document.source && before - "organization" == after - "organization" &&
                        config.copy(rigEdits = config.rigEdits.copy(modifierStack = before)) == current.config) {
                        if (!pipeline.deferRuntimeBundles) current.runtimeBundle.materialize()
                        return@runInterruptible rememberModifierHead(current.copy(config = config).retainModifierCachesFrom(current).also {
                            it.modifierEvaluation = it.modifierEvaluation?.copy(buildInputs = inputs)
                        })
                    }
                    val existing = prepared?.apply { deferRuntimeBundles = pipeline.deferRuntimeBundles }
                        ?: pipeline.apply { reuseModifierInputs(current) }
                    return@runInterruptible rememberModifierHead(
                        existing.buildPreview(
                            source = document.source,
                            config = config,
                            progress = progress,
                            previousAtlas = current?.atlas,
                            scene = document.scene,
                            assets = document.assets,
                            atlasState = document.atlas,
                        ).also { model -> model.modifierEvaluation = model.modifierEvaluation?.copy(buildInputs = inputs) },
                    )
                }
                val candidate = PSD2LivePipeline().apply {
                    rawSourceRotations = inputs.rawSourceRotations
                    deferRuntimeBundles = pipeline.deferRuntimeBundles
                    shareAtlasCacheWith(pipeline)
                }
                if (!plan.fullyInvalidated) {
                    candidate.reuseModifierInputs(current)
                    val reusable = plan.modifiers.filter { it.action == WorkspaceBuildAction.CHECK_EXISTING_KEY }.mapTo(HashSet()) { it.id }
                    candidate.modifierCache.snapshot = candidate.modifierCache.snapshot?.let { saved ->
                        saved.copy(
                            algorithms = saved.algorithms.filterKeys { it in reusable },
                            readAlgorithms = saved.readAlgorithms.filterKeys { it in reusable },
                        )
                    }
                }
                prepared?.modifierBuildOwner?.takeIf { it !== candidate.modifierBuildOwner && it !== current?.modifierBuildOwner && !it.published }?.close()
                return@runInterruptible rememberModifierHead(
                    candidate.buildPreview(
                        source = document.source,
                        config = config,
                        progress = progress,
                        previousAtlas = current?.atlas?.takeIf { plan.stages.single { it.stage == WorkspaceBuildStage.ATLAS }.action == WorkspaceBuildAction.CHECK_EXISTING_KEY },
                        scene = document.scene,
                        assets = document.assets,
                        atlasState = document.atlas,
                    ).also { model -> model.modifierEvaluation = model.modifierEvaluation?.copy(buildInputs = inputs) },
                )
            }

            pipeline.buildPreview(
                source = document.source,
                config = config,
                progress = progress,
                previousAtlas = current?.atlas,
                scene = document.scene,
                assets = document.assets,
                atlasState = document.atlas,
            )
        }
    }
}
