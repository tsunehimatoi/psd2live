package io.github.psd2live.core.modifier

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.document.RigRecipe
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.rig.model.RigIrMapper
import java.util.concurrent.CancellationException
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.rig.model.PuppetModel

internal data class ModifierBaseSnapshot(val key: List<Any>, val model: RigPreviewModel, val input: RigIR)

/** The single preview/export boundary for documents whose presets are explicit instances. */
internal object RigModifierPipeline {
    /** Reconstruct the ordinary input from the captured author state, never from an already evaluated stack. */
    fun input(model: RigPreviewModel): RigIR {
        val config = ordinaryConfig(model.config)
        val authored = model.authored.finished(config.rigEdits, config.layerVisibility, config.drawOrderOverrides)
        return RigIrCompiler.compileAuthored(model.modifierAuthorAnalysis ?: model.analysis, model.modifierAuthorAtlas ?: model.atlas, authored, model.config)
    }

    /** Ordinary content may contain custom motions and physics, but no legacy preset runs implicitly. */
    fun ordinaryConfig(config: PipelineConfig): PipelineConfig = config.copy(
        rigEdits = config.rigEdits.copy(modifierStack = null, skeleton = null),
        recipe = RigRecipe.Legacy, generateDeformers = false,
        featureDisplacementEnabled = false, mouthOutlineEnabled = false,
        seeThroughBrows = false, seeThroughEyes = false,
        physicsFrontHair = false, physicsBackHair = false, physicsEyeJelly = false,
        hairSimulationFront = false, hairSimulationBack = false,
        motionBasic = false, motionSkeleton = false,
        referencePins = emptyMap(),
    )

    fun build(pipeline: PSD2LivePipeline, artwork: SourceArt, config: PipelineConfig,
              progress: ProgressListener, previousAtlas: PackedAtlas?): RigPreviewModel {
        val stack = RigModifierStack.fromJson(requireNotNull(config.rigEdits.modifierStack))
        require(config.rigEdits.swingEdits.isEmpty() && config.rigEdits.simEdits.isEmpty() && config.rigEdits.interiorEffects.isEmpty()) {
            "Legacy generators must be converted into explicit modifiers before enabling the stack"
        }
        val ordinary = ordinaryConfig(config)
        // Mesh-only is a construction input here, not an export gate on the ordinary authored content.
        // Ordinary preview geometry/atlas does not depend on rigEdits.landmarks; landmarks are stamped onto the authored IR below.
        val ordinaryForBase = ordinary.copy(rigEdits = ordinary.rigEdits.copy(landmarks = null))
        val baseKey = listOf(artwork, ordinaryForBase, config.meshOnly && stack.instances.none { it.enabled } && stack.appliedCapabilities.isEmpty(), io.github.psd2live.i18n.I18n.currentLanguage)
        val retained = pipeline.modifierBase?.takeIf { it.key == baseKey }
        val base = retained?.model ?: RigBuildProfile.stage("modifier author input") {
            pipeline.buildOrdinaryPreview(artwork, ordinaryForBase.copy(meshOnly = true),
                ProgressListener { message, fraction -> progress.update(message, fraction * .8) }, previousAtlas)
        }
        if (retained != null) RigBuildProfile.count("modifier author input cache hits")
        val input = retained?.input?.let { savedInput ->
            val desiredLandmarks = base.rig.puppet.landmarks ?: config.rigEdits.landmarks
            if (savedInput.authoring.landmarks == desiredLandmarks) savedInput
            else savedInput.copy(authoring = savedInput.authoring.copy(landmarks = desiredLandmarks))
        } ?: RigIrCompiler.compileAuthored(base.analysis, base.atlas, base.rig, config)
        // A failed binding does not invalidate its immutable ordinary artwork input.
        pipeline.modifierBase = ModifierBaseSnapshot(baseKey, base, input)
        val source = RigModifierSource(bindingAnalysis(base.analysis, base.config), base.atlas, config, base.rig.layerIdByDrawableId,
            base.rig.copiedDrawableIds, base.rig.puppet, pipeline.meshCache, artwork)
        // Saving the initial automatic layout as an explicit arrangement is presentation bookkeeping.
        // Compare the resolved layout and let the evaluator compare the complete authored IR, including
        // page content, before reusing a prefix or its captured inputs.
        // Widths and painted channels affect the skin stage itself. Its author capture invalidates
        // that node while a brush stroke can keep already evaluated scaffold and body stages.
        val skeleton = config.rigEdits.skeleton
        val layout = skeleton?.copy(manualWeights = emptyMap(), bones = skeleton.bones.map { it.copy(blendWidth = null) })
        val skinActive = stack.instances.any { it.enabled && it.type == SkeletonSkinModifier.TYPE } ||
            stack.appliedCapabilities.any { it.type == SkeletonSkinModifier.TYPE }
        val context = listOf(artwork, config.copy(atlasArrangement = null, rigEdits = config.rigEdits.copy(modifierStack = null, skeleton = layout)), skinActive,
            base.atlas.placementByLayerId, base.atlas.fit, base.atlas.footprints, io.github.psd2live.i18n.I18n.currentLanguage, pipeline.rawSourceRotations)
        val result = ModifierPluginStore.shared.withArchivedBundles(stack.runtimePluginReferences()) {
            RigModifierAlgorithms.evaluator(source, stack, pipeline.rawSourceRotations,
                workerSession = pipeline.modifierBuildOwner.workerSession()).evaluate(
                input, stack, pipeline.modifierCache, context,
                reuseCapturedAuthorInputs = true, isolateFailures = true,
                onProgress = { index, total ->
                    val fraction = if (total <= 0) 0.85 else 0.80 + 0.14 * (index.toDouble() / total.toDouble())
                    progress.update("Evaluating modifier stack", fraction)
                }) {
                if (Thread.currentThread().isInterrupted) throw CancellationException("Modifier evaluation cancelled")
            }
        }
        val rawPuppet = RigIrMapper.fromIr(result.rig)
        val puppet = DepthSplit.alignFrontParents(rawPuppet, config.rigEdits)
        val alignedIr = if (puppet === rawPuppet) result.rig else result.rig.withPuppet(puppet)
        val skin = stack.instances.singleOrNull { it.enabled && it.type == SkeletonSkinModifier.TYPE }
        val binding = config.rigEdits.skeleton?.takeIf { it.enabled && skin != null &&
            result.entries.any { entry -> entry.instance.id == skin.id && entry.status == ModifierStatus.ACTIVE }
        }?.let { SkeletonSkinModifier.bindingInput(puppet, source, it) }
        val output = RigIrCompiler.completeDeferredMotionTracks(input, alignedIr, puppet.parameters, config)
        val evaluated = base.rig.withModifierMeshes(puppet, output.textures.tileArt)
            .copy(modifierOutput = output, modifierReport = result.report(), skeletonInput = binding)
        val extra = RigModifierRasterAssets.layers(evaluated, config).filterNot { it.source.id.raw in base.atlas.placementByLayerId }
        val appended = RigModifierRasterAssets.append(base.atlas, extra, config)
        val arranged = RigModifierRasterAssets.arranged(extra, config)
        val composed = when {
            extra.isEmpty() -> base.analysis
            arranged -> base.analysis.copy(layers = RigModifierRasterAssets.sourceOrder(base.analysis.layers, extra))
            else -> base.analysis.copy(layers = base.analysis.layers + extra)
        }
        val atlas = if (arranged) AtlasLayout.pack(composed.layers, config, previous = previousAtlas) else appended
        val rig = if (arranged) requireNotNull(RigLayerDeletion.rebind(evaluated, composed, appended, composed, atlas)) {
            "The arranged atlas cannot bind every generated mesh"
        } else evaluated
        progress.update("Compiling modifier result", .95)
        val bundle = pipeline.previewBundle(composed, atlas, rig, config)
        return base.copy(analysis = composed, atlas = atlas, rig = rig, config = config, runtimeBundle = bundle,
            modifierAuthorAtlas = base.atlas, modifierAuthorAnalysis = base.analysis).also {
                it.modifierEvaluation = pipeline.modifierCache.snapshot
                pipeline.modifierBase = ModifierBaseSnapshot(baseKey, base, input)
                it.modifierBaseSnapshot = pipeline.modifierBase
                it.modifierBuildOwner = pipeline.modifierBuildOwner
            }
    }

    /**
     * Preserves an already-evaluated baked modifier rig when external plugins in the modifier stack
     * are not installed locally and only source textures/atlas changed. Re-packs the updated textures
     * and rebinds existing meshes/UVs onto the fresh atlas without re-evaluating missing plugins.
     */
    fun tryRebindBakedTextures(
        pipeline: PSD2LivePipeline,
        current: RigPreviewModel,
        artwork: SourceArt,
        config: PipelineConfig,
        progress: ProgressListener,
    ): RigPreviewModel? {
        val stackJson = config.rigEdits.modifierStack ?: return null
        if (current.rig.modifierOutput == null) return null
        if (current.config.rigEdits != config.rigEdits) return null
        val stack = RigModifierStack.fromJson(stackJson)
        if (ModifierPluginCatalog.missingInstances(stack).isEmpty()) return null
        val ordinary = ordinaryConfig(config)
        if (!pipeline.materializable(ordinary) || RigLayerDeletion.deferred(ordinary)) return null
        val ordinaryMeshConfig = ordinary.copy(meshOnly = true)
        val inputs = pipeline.ordinaryGenerationInputs(
            artwork,
            ordinaryMeshConfig,
            ProgressListener { message, fraction -> progress.update(message, fraction * 0.7) },
            current.atlas,
        )
        val extra = RigModifierRasterAssets.layers(current.rig, config)
            .filterNot { it.source.id.raw in inputs.atlas.placementByLayerId }
        val appended = RigModifierRasterAssets.append(inputs.atlas, extra, config)
        val arranged = RigModifierRasterAssets.arranged(extra, config)
        val composed = when {
            extra.isEmpty() -> inputs.visible
            arranged -> inputs.visible.copy(layers = RigModifierRasterAssets.sourceOrder(inputs.visible.layers, extra))
            else -> inputs.visible.copy(layers = inputs.visible.layers + extra)
        }
        val atlas = if (arranged) AtlasLayout.pack(composed.layers, config, previous = current.atlas) else appended
        val rebound = RigLayerDeletion.rebind(current.rig, current.analysis, current.atlas, composed, atlas) ?: return null
        progress.update("Compiling re-textured rig", 0.9)
        val bundle = pipeline.previewBundle(composed, atlas, rebound, config)
        return current.copy(
            analysis = composed,
            atlas = atlas,
            rig = rebound,
            config = config,
            runtimeBundle = bundle,
            modifierAuthorAtlas = inputs.atlas,
            modifierAuthorAnalysis = inputs.visible,
        ).retainModifierCachesFrom(current)
    }

    /** A texture-only edit freezes the geometry that produced the authored mesh. The scaffold and
     * fitted modifiers reconstruct that same mesh from pixels, then bind its offsets to today's tile. */
    internal fun bindingAnalysis(textures: PipelineAnalysis, config: PipelineConfig): PipelineAnalysis {
        val reference = config.generationSource ?: return textures
        if (config.rigEdits.importedCmo3 != null) return textures
        val frozen = RigGenerationSource.geometrySource(textures.source, reference, config.rigEdits)
        val geometry = CharacterAnalyzer.analyze(frozen, config) { textures.preview }
        val byId = geometry.layers.associateBy { it.source.id }
        return geometry.copy(layers = textures.layers.map { texture ->
            val layer = byId[texture.source.id] ?: return@map texture
            layer.copy(bindingTexture = texture.source)
        })
    }
}

/** A generated copy uses its original's source art and atlas page in preview, export and checkpoints. */
internal fun BuiltRig.withModifierMeshes(model: PuppetModel, assets: List<TileArt> = modifierRasterAssets): BuiltRig {
    val generated = model.drawables.filter { it.id.raw !in layerIdByDrawableId && it.textureSourceId != null }
    val layers = layerIdByDrawableId.toMutableMap()
    val pages = pageByDrawableId.toMutableMap()
    val bounds = sourceBoundsByDrawableId.toMutableMap()
    // Split pieces keep their original tile but the original drawable has been removed. Resolve
    // their source mapping from the authoring rig before following texture-source references.
    val remaining = model.drawables.mapTo(HashSet()) { it.id }
    val sourcesByTile = puppet.drawables.filter {
        it.id !in remaining && it.atlasTileId != null && it.id.raw in layerIdByDrawableId
    }.groupBy { it.atlasTileId }
    val splitCopies = mutableSetOf<String>()
    for (mesh in model.drawables) {
        if (mesh.id.raw in layers) continue
        val tileId = mesh.atlasTileId ?: continue
        val originals = sourcesByTile[tileId] ?: continue
        require(originals.map { original ->
            Triple(layers[original.id.raw], pages[original.id.raw], bounds[original.id.raw])
        }.distinct().size == 1) { "mesh.split.source_binding_ambiguous: mesh:${mesh.id.raw} tile:${tileId.raw}" }
        val original = originals.first().id.raw
        layers[original]?.let { layers[mesh.id.raw] = it }
        pages[original]?.let { pages[mesh.id.raw] = it }
        bounds[original]?.let { bounds[mesh.id.raw] = it }
        splitCopies += mesh.id.raw
    }
    for (mesh in generated) {
        val original = requireNotNull(mesh.textureSourceId).raw
        layers[original]?.let { layers[mesh.id.raw] = it }
        pages[original]?.let { pages[mesh.id.raw] = it }
        bounds[original]?.let { bounds[mesh.id.raw] = it }
    }
    val assetTiles = assets.mapTo(HashSet()) { it.tile }
    for (mesh in model.drawables) {
        val tileId = mesh.atlasTileId ?: continue
        if (tileId.raw !in assetTiles || mesh.id.raw in layers) continue
        val tile = model.atlas.tileById.getValue(tileId)
        val source = requireNotNull(tile.source)
        val layer = model.sources.single { it.id == source.sourceId }.layers.single { it.key == source.layerKey }
        layers[mesh.id.raw] = layer.key
        pages[mesh.id.raw] = requireNotNull(tile.placement).pageIndex
        bounds[mesh.id.raw] = Bounds(layer.left.toFloat(), layer.top.toFloat(),
            (layer.left + layer.width).toFloat(), (layer.top + layer.height).toFloat())
    }
    return copy(puppet = model, layerIdByDrawableId = layers, pageByDrawableId = pages,
        sourceBoundsByDrawableId = bounds, copiedDrawableIds = copiedDrawableIds + generated.map { it.id.raw } + splitCopies,
        modifierRasterAssets = assets)
}
