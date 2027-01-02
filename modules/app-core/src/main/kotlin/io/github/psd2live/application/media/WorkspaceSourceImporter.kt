/** Imports PSDs, layout manifests, and generated artworks into isolated new workspace projects. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.project.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.isEffectivelyVisible
import io.github.psd2live.codec.psd.PsdReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

enum class WorkspaceInitialModifiers { RECOMMENDED, EMPTY, MINIMAL, DEFAULT, FULL, CUSTOM }

/** New source projects use one isolated read/rebuild/install boundary in both adapters. */
class WorkspaceSourceImporter(
    private val runtime: WorkspaceRuntime<RigPreviewModel>,
    private val build: suspend (WorkspaceDocument) -> RigPreviewModel = { WorkspacePreviewBuilder().build(it) },
    private val readPsd: suspend (Path) -> SourceArt = { path -> runInterruptible(Dispatchers.IO) {
        RigBuildProfile.threadStage("source import: decode PSD") {
            PsdReader.read(path)
        }
    } },
    private val readLayout: suspend (Path) -> LayoutManifest.Layout = { path -> runInterruptible(Dispatchers.IO) { LayoutManifest.read(path) } },
    private val readArtwork: suspend (JsonObject) -> Pair<WorkspaceSourceArt, Map<String, LayerClassificationOverride>> = {
        runInterruptible(Dispatchers.IO) { sourceArtwork(it) }
    },
    private val newProjectId: () -> String = { UUID.randomUUID().toString() },
    private val initialWorkspaceIds: () -> List<String> = { emptyList() },
    private val preparePreset: (WorkspaceDocument, WorkspaceRasterWork, WorkspaceInitialPreset) -> Pair<WorkspaceDocument, RigPreviewModel> =
        { document, work, choices -> WorkspacePresetInitialization.prepare(document, work, choices) },
    private val rebuild: suspend (WorkspaceDocument, RigPreviewModel) -> RigPreviewModel = { document, _ -> build(document) },
    private val prepareInstallation: (WorkspaceDocument) -> WorkspaceInstallation = WorkspaceInstallation::prepare,
) {
    suspend fun importPsd(path: Path, projectId: String?, state: String, discardUnsaved: Boolean = false,
                         initialConfig: PipelineConfig = PipelineConfig(),
                         sourceAuxiliary: JsonObject = JsonObject(emptyMap()),
                         /** The file name the user chose, when [path] is a captured copy under another name. */
                         displayName: String = path.fileName.toString(),
                         modifiers: WorkspaceInitialModifiers? = null,
                         preset: WorkspaceInitialPreset? = null,
                         project: (WorkspaceDocument, RigPreviewModel, String) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> {
        return install(projectId, state, discardUnsaved, initialConfig, "Imported PSD $displayName",
            prepare = {
                require(path.isAbsolute && Files.isRegularFile(path) && path.fileName.toString().endsWith(".psd", true)) { "Provide an absolute local PSD path" }
                Prepared(readPsd(path), emptyMap(), materials = displayName)
            }, project = project, sourceAuxiliary = sourceAuxiliary, modifiers = modifiers, preset = preset)
    }

    /**
     * A new Layout project, not generated yet, from a layout manifest or a zip holding one ([LayoutManifest]): each image
     * keeps its pixels over its rectangle, tags and variants classify the layers, and the layers are also materials. The
     * project keeps no copy of the manifest; its pixels live in the history, as any Layout project's do.
     */
    suspend fun importLayout(path: Path, projectId: String?, state: String, discardUnsaved: Boolean = false,
                             initialConfig: PipelineConfig = PipelineConfig(),
                             project: (WorkspaceDocument, RigPreviewModel, String) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> =
        install(projectId, state, discardUnsaved, initialConfig, "Imported layout ${path.fileName}", {
            require(path.isAbsolute && Files.isRegularFile(path)) { "Provide an absolute local layout manifest path" }
            val layout = readLayout(path)
            val source = LayoutManifest.source(layout)
            val entries = LayoutManifest.materials(layout, listOf(WorkspaceMaterialFiles.name(layout.name, "source")), path.fileName.toString())
                .map { it.copy(fileFolder = 0) }
            Prepared(source.art, source.overrides, source.userTags, materials = path.fileName.toString(), materialFolder = layout.name,
                references = source.references, materialEntries = entries)
        }, project, layout = true, modifiers = WorkspaceInitialModifiers.EMPTY)

    suspend fun createArtwork(arguments: JsonObject, projectId: String?, state: String, discardUnsaved: Boolean = false,
                              initialConfig: PipelineConfig = PipelineConfig(),
                              project: (WorkspaceDocument, RigPreviewModel, String) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> =
        install(projectId, state, discardUnsaved, initialConfig, "Created source artwork", { readArtwork(arguments).let { Prepared(it.first, it.second) } }, project, modifiers = WorkspaceInitialModifiers.RECOMMENDED)

    /** A new empty canvas of [width] x [height], not generated: materials are placed first and the rig generated later. */
    suspend fun createLayout(width: Int, height: Int, projectId: String?, state: String, discardUnsaved: Boolean = false,
                             initialConfig: PipelineConfig = PipelineConfig(),
                             project: (WorkspaceDocument, RigPreviewModel, String) -> Unit = { _, _, _ -> }): WorkspaceCommit<RigPreviewModel> {
        require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 16_777_216) { "Canvas must be 1..8192 per side and at most 16 megapixels" }
        val emptyArt = io.github.psd2live.document.asset.AssetBackedSourceArt(
            width, height, io.github.psd2live.document.asset.AssetPool.Empty, emptyList(),
        )
        return install(projectId, state, discardUnsaved, initialConfig, "Created layout project",
            { Prepared(emptyArt, emptyMap()) }, project, layout = true, modifiers = WorkspaceInitialModifiers.EMPTY)
    }

    /**
     * What a new project starts from: its source, classifications and the user's own tags; [materials] names the file
     * whose layers also become materials (in a folder named [materialFolder], else after the file).
     */
    private class Prepared(val source: SourceArt, val overrides: Map<String, LayerClassificationOverride>,
                           val userTags: Map<String, Set<String>> = emptyMap(), val materials: String? = null, val materialFolder: String? = null,
                           val references: Set<String> = emptySet(), val materialEntries: List<WorkspaceMaterialFiles.Entry>? = null)

    private suspend fun install(projectId: String?, state: String, discardUnsaved: Boolean, initialConfig: PipelineConfig,
                                summary: String, prepare: suspend () -> Prepared,
                                project: (WorkspaceDocument, RigPreviewModel, String) -> Unit,
                                sourceAuxiliary: JsonObject = JsonObject(emptyMap()), layout: Boolean = false,
                                modifiers: WorkspaceInitialModifiers? = null, preset: WorkspaceInitialPreset? = null): WorkspaceCommit<RigPreviewModel> {
        val choices = WorkspaceInitialPreset.resolveChoices(modifiers, preset)
        val before = runtime.state.value
        currentCoroutineContext().ensureActive()
        // Capture before source I/O. Another edit or reload cannot be hidden by taking a newer token.
        WorkspaceExecution(projectId, state, MutationAuthor.AGENT).check(before.capture?.projectId, before.state)
        if (before.capture?.dirty == true && !discardUnsaved) throw WorkspaceUnsavedChanges()
        suspend fun progress(value: Float, message: String) {
            currentCoroutineContext().ensureActive()
            currentCoroutineContext()[WorkspaceJobContext]?.progress(value, message)
        }
        progress(0.1f, "Reading source artwork")
        val input = prepare()
        progress(0.4f, "Preparing new source document")
        var document = sourceDocument(input, initialConfig, layout, modifiers, choices)
        val config = document.rawConfig()
        val context = currentCoroutineContext()
        progress(0.6f, "Rebuilding new source project")
        var built = RigBuildProfile.stage("source import: preview build (wall time)") {
            if (choices == null) build(document) else {
                val prepared = runInterruptible(Dispatchers.Default) {
                    preparePreset(document, WorkspaceRasterWork.Direct.cancellable(context), choices)
                }
                document = prepared.first
                prepared.second
            }
        }
        if (input.references.isNotEmpty()) {
            document = runInterruptible(Dispatchers.Default) { WorkspaceReferenceMeshes.ensure(document, built, context::ensureActive) }
            built = build(document)
        }
        if (layout) {
            progress(0.9f, "Installing new layout project")
            val id = newProjectId()
            val installed = installPrepared(state, id, document, built,
                auxiliary = JsonObject(sourceAuxiliary + WorkspaceAuxiliaryCodec.encode(WorkspaceAuxiliaryData()) +
                    PreviewSessions.initial(built.rig.puppet.parameters, initialWorkspaceIds())), discardUnsaved = discardUnsaved, dirty = true) {
                project(document, built, id)
            }
            val result = WorkspaceCommit(installed, true)
            currentCoroutineContext()[WorkspaceJobCompletion]?.committed(WorkspaceOperationOutput(result.mutation(summary).lifecycleResult()))
            return result
        }
        progress(0.9f, "Installing new source project")
        val installed = publishSource(state, document, built, config, sourceAuxiliary, discardUnsaved, project)
        val result = WorkspaceCommit(installed, true)
        currentCoroutineContext()[WorkspaceJobCompletion]?.committed(WorkspaceOperationOutput(result.mutation(summary).sourceResult()))
        return result
    }

    suspend fun prepareGuidedPsd(path: Path, displayName: String, initialConfig: PipelineConfig): WorkspaceDocument =
        sourceDocument(Prepared(readPsd(path), emptyMap(), materials = displayName), initialConfig,
            layout = false, modifiers = WorkspaceInitialModifiers.EMPTY, choices = null)

    suspend fun installGuidedPsd(state: String, document: WorkspaceDocument, preview: RigPreviewModel,
                                          sourceAuxiliary: JsonObject, discardUnsaved: Boolean,
                                          project: (WorkspaceDocument, RigPreviewModel, String) -> Unit): WorkspaceCommit<RigPreviewModel> =
        WorkspaceCommit(publishSource(state, document, preview, document.rawConfig(), sourceAuxiliary, discardUnsaved, project), true)

    private suspend fun sourceDocument(input: Prepared, initialConfig: PipelineConfig, layout: Boolean,
                                       modifiers: WorkspaceInitialModifiers?, choices: WorkspaceInitialPreset?): WorkspaceDocument {
        val source = input.source; val overrides = input.overrides
        val config = WorkspaceInitialPreset.applyToConfig(modifiers, choices, initialConfig).copy(
            layerVisibility = emptyMap(),
            layerOverrides = overrides, parentOverrides = emptyMap(), drawOrderOverrides = emptyMap(), meshOverrides = emptyMap(),
            rigEdits = RigEditOverlay.Empty)
        val overlay = if (modifiers == null) RigEditOverlay.Empty else RigEditOverlay(
            modifierStack = io.github.psd2live.core.modifier.RigModifierStack().toJson())
        val empty = WorkspaceDocument(source, emptyMap(), overrides, emptyMap(), overlay,
            WorkspaceSettingsCodec.encode(config),
            layout = if (layout) WorkspaceLayout(generation = WorkspaceGeneration.NotGenerated, layerTags = input.userTags,
                referenceLayerIds = input.references) else WorkspaceLayout.Empty,
            assets = (source as? io.github.psd2live.document.asset.AssetBackedSourceArt)?.assets
                ?: io.github.psd2live.document.asset.AssetPool.Empty)
        // An imported file's layers are also materials of the new project, each layer showing its own: they can be
        // replaced, placed again or exported from the material browser. The rig reads only the source, as before.
        val context = currentCoroutineContext()
        return runInterruptible(Dispatchers.Default) {
            // A hidden folder hides its layers, as when a PSD is reloaded: the rig and the canvases only know layer visibility.
            val created = empty.copy(layerVisibility = source.layers.filter { it.visible && !source.isEffectivelyVisible(it) }
                .associate { it.id.raw to false })
            RigBuildProfile.threadStage("source import: linked materials and raster hashes") {
                val entries = input.materialEntries
                if (entries != null) {
                    WorkspaceMaterialEdits.addLinkedEntries(created, entries, context::ensureActive)
                } else input.materials?.let { file ->
                    input.materialFolder?.let { WorkspaceMaterialEdits.addLinked(created, file, it, context::ensureActive) }
                        ?: WorkspaceMaterialEdits.addLinked(created, file, checkCancelled = context::ensureActive)
                } ?: created
            }
        }
    }

    private suspend fun publishSource(state: String, document: WorkspaceDocument, built: RigPreviewModel, config: PipelineConfig,
                                      sourceAuxiliary: JsonObject, discardUnsaved: Boolean,
                                      project: (WorkspaceDocument, RigPreviewModel, String) -> Unit): WorkspaceCapture<RigPreviewModel> {
        val solidifiedLandmarks = built.config.rigEdits.landmarks ?: if (document.atlas.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) {
            val meshCache = built.modifierBuildOwner?.takeUnless { it.isClosed }?.meshCache()
            io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.capture(
                built.modifierAuthorAnalysis ?: built.analysis,
                built.config,
                built.rig.layerIdByDrawableId,
                meshCache,
            )
        } else null
        val solidifiedRigEdits = if (solidifiedLandmarks == built.config.rigEdits.landmarks) built.config.rigEdits
            else built.config.rigEdits.copy(landmarks = solidifiedLandmarks)
        val basePrepared = document.copy(
            rigEdits = solidifiedRigEdits,
            settings = WorkspaceSettingsCodec.encode(WorkspaceSettingsPolicy.restoreRaw(built.config, config)),
        )
        val preview = built.copy(config = built.config.copy(rigEdits = solidifiedRigEdits)).retainModifierCachesFrom(built)
        val backedPrepared = if (basePrepared.source.layers.isNotEmpty() && basePrepared.source !is io.github.psd2live.document.asset.AssetBackedSourceArt) {
            basePrepared.withIngestedAssets(io.github.psd2live.document.asset.AssetOrigin.USER_IMPORT)
        } else basePrepared
        val hasModifierStack = backedPrepared.rigEdits.modifierStack != null
        val baseModel = preview.modifierBaseSnapshot?.model
        val baseRig = if (hasModifierStack) {
            baseModel?.rig ?: preview.authored.finished(solidifiedRigEdits, backedPrepared.layerVisibility, emptyMap())
        } else {
            preview.rig
        }
        val baseAtlas = if (hasModifierStack) {
            baseModel?.atlas ?: preview.modifierAuthorAtlas ?: preview.atlas
        } else {
            preview.atlas
        }
        val baseAnalysis = if (hasModifierStack) {
            baseModel?.analysis ?: preview.modifierAuthorAnalysis ?: preview.analysis
        } else {
            preview.analysis
        }
        val (prepared, syncedPreview) = if (backedPrepared.scene.meshes.isEmpty() && baseRig.puppet.drawables.isNotEmpty()) {
            var enrichedAssets = backedPrepared.assets
            val lipLayers = baseAnalysis.layers.map { it.source }.filterIsInstance<io.github.psd2live.core.MouthLipLayer>()
            for (lip in lipLayers) {
                val aid = io.github.psd2live.document.asset.AssetId(lip.id.raw)
                if (enrichedAssets.asset(aid) == null && lip.raster.width > 0 && lip.raster.height > 0) {
                    enrichedAssets = enrichedAssets.copy(
                        assets = enrichedAssets.assets + io.github.psd2live.document.asset.ImageAsset(
                            id = aid,
                            name = lip.name,
                            folderId = null,
                            kind = io.github.psd2live.document.asset.AssetKind.BITMAP,
                            origin = io.github.psd2live.document.asset.AssetOrigin.MODIFIER_DERIVED,
                            pixels = io.github.psd2live.document.asset.DirectRasterPixelData(lip.raster),
                        ),
                    )
                }
            }
            val sourceWithLips = if (lipLayers.isEmpty()) backedPrepared.source else io.github.psd2live.document.WorkspaceSourceArt(
                backedPrepared.source.widthPx,
                backedPrepared.source.heightPx,
                backedPrepared.source.layers + lipLayers,
                backedPrepared.source.groups,
            )
            val initialScene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
                rig = baseRig,
                source = sourceWithLips,
                assets = enrichedAssets,
                atlas = baseAtlas,
            )
            val packConfig = WorkspaceSettingsCodec.atlasPackConfig(backedPrepared.settings)
            val sharedPipeline = PSD2LivePipeline().apply {
                deferRuntimeBundles = true
                reuseModifierInputs(preview)
            }
            val solvedPlan = runCatching {
                io.github.psd2live.core.atlas.AtlasEngine.solve(
                    assets = enrichedAssets,
                    meshes = initialScene.meshes,
                    config = packConfig,
                    mode = io.github.psd2live.document.atlas.AtlasMode.AUTO,
                    cache = sharedPipeline.atlasBuildCache,
                ).first
            }.getOrNull()
            val rawNextDoc = backedPrepared.copy(
                assets = enrichedAssets,
                scene = initialScene,
                atlas = io.github.psd2live.document.atlas.AtlasState(
                    mode = io.github.psd2live.document.atlas.AtlasMode.AUTO,
                    config = packConfig,
                    plan = solvedPlan,
                ),
            )
            val nextDoc = if (solvedPlan != null && hasModifierStack) {
                val rawStack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(
                    requireNotNull(rawNextDoc.rigEdits.modifierStack),
                )
                if (rawStack.instances.any { it.enabled && it.type == "simulation" && it.id !in rawStack.appliedNodes }) {
                    val refreshedStack = WorkspaceModifierSimulation.prepare(
                        document = rawNextDoc,
                        stack = rawStack,
                        work = WorkspaceRasterWork.Direct,
                        pipeline = sharedPipeline,
                        preserveValidBakes = true,
                    )
                    if (refreshedStack == rawStack) rawNextDoc
                    else rawNextDoc.copy(rigEdits = rawNextDoc.rigEdits.copy(modifierStack = refreshedStack.toJson()))
                } else rawNextDoc
            } else rawNextDoc
            val nextPreview = if (solvedPlan != null && !hasModifierStack) {
                sharedPipeline.buildPreviewFromScene(
                    assets = nextDoc.assets,
                    scene = nextDoc.scene,
                    atlas = nextDoc.atlas,
                    rigEdits = nextDoc.rigEdits,
                    config = nextDoc.config(),
                    source = nextDoc.source,
                ).first.retainModifierCachesFrom(preview)
            } else if (solvedPlan != null) {
                val nextConfig = nextDoc.config()
                val inputs = WorkspaceBuildInputs(
                    nextDoc,
                    nextConfig,
                    io.github.psd2live.core.modifier.ModifierPluginStore.shared.revision.value,
                    io.github.psd2live.i18n.I18n.currentLanguage.toString(),
                    sharedPipeline.rawSourceRotations,
                )
                sharedPipeline.buildPreview(
                    source = nextDoc.source,
                    config = nextConfig,
                    previousAtlas = baseAtlas,
                    scene = nextDoc.scene,
                    assets = nextDoc.assets,
                    atlasState = nextDoc.atlas,
                ).also { model ->
                    model.modifierEvaluation = model.modifierEvaluation?.copy(buildInputs = inputs)
                }
            } else preview
            nextDoc to nextPreview
        } else backedPrepared to preview
        val id = newProjectId()
        return try {
            installPrepared(state, id, prepared, syncedPreview,
                auxiliary = JsonObject(sourceAuxiliary + WorkspaceAuxiliaryCodec.encode(WorkspaceAuxiliaryData()) +
                    PreviewSessions.initial(syncedPreview.rig.puppet.parameters, initialWorkspaceIds())), discardUnsaved = discardUnsaved, dirty = true) {
                project(prepared, syncedPreview, id)
            }
        } finally {
            syncedPreview.modifierBuildOwner?.takeUnless { it.published || it === built.modifierBuildOwner }?.close()
        }
    }

    /** Source pixels are private and immutable here. Never move the presentation callback to the worker. */
    private suspend fun installPrepared(state: String, id: String, document: WorkspaceDocument, preview: RigPreviewModel,
                                        auxiliary: JsonObject, discardUnsaved: Boolean, dirty: Boolean,
                                        project: () -> Unit): WorkspaceCapture<RigPreviewModel> {
        val installation = runInterruptible(Dispatchers.Default) {
            RigBuildProfile.threadStage("source import: revision and initial history") {
                prepareInstallation(document)
            }
        }
        // Cancellation after preparation must not install a candidate, even if its state token is still current.
        currentCoroutineContext().ensureActive()
        return RigBuildProfile.threadStage("source import: runtime publication") {
            runtime.installPrepared(state, id, installation, preview, auxiliary, discardUnsaved, dirty) {
                RigBuildProfile.threadStage("source import: presentation callback", project)
            }
        }
    }

}
