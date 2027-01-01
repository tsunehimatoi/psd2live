/**
 * Preview and export pipeline boundary for documents using explicit rig modifier stacks.
 * Builds the ordinary base input, evaluates the stack, repacks generated tile art, and updates source mappings.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.document.*
import io.github.psd2live.core.*
import io.github.psd2live.document.settings.RigRecipe
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.rig.model.RigIrMapper
import java.util.concurrent.CancellationException
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.rig.model.PuppetModel

data class ModifierBaseSnapshot(val key: List<Any?>, val model: RigPreviewModel, val input: RigIR)

/** The single preview/export boundary for documents whose presets are explicit instances. */
object RigModifierPipeline {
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

    fun build(
        pipeline: PSD2LivePipeline,
        artwork: SourceArt,
        config: PipelineConfig,
        progress: ProgressListener,
        previousAtlas: PackedAtlas?,
        scene: io.github.psd2live.document.scene.SceneState? = null,
        assets: io.github.psd2live.document.asset.AssetPool? = null,
        atlasState: io.github.psd2live.document.atlas.AtlasState? = null,
    ): RigPreviewModel {
        val stack = RigModifierStack.fromJson(requireNotNull(config.rigEdits.modifierStack))
        require(config.rigEdits.swingEdits.isEmpty() && config.rigEdits.simEdits.isEmpty() && config.rigEdits.interiorEffects.isEmpty()) {
            "Legacy generators must be converted into explicit modifiers before enabling the stack"
        }
        val ordinary = ordinaryConfig(config)
        val useDirectScene = scene != null && scene.meshes.isNotEmpty() && assets != null
        val effAtlasState = atlasState?.takeUnless { it == io.github.psd2live.document.atlas.AtlasState() } ?: config.atlas
        // Mesh-only is a construction input here, not an export gate on the ordinary authored content.
        // Ordinary preview geometry/atlas does not depend on rigEdits.landmarks; landmarks are stamped onto the authored IR below.
        val ordinaryForBase = ordinary.copy(rigEdits = ordinary.rigEdits.copy(landmarks = null))
        val baseKey = listOf(
            artwork,
            ordinaryForBase,
            config.meshOnly && stack.instances.none { it.enabled } && stack.appliedCapabilities.isEmpty(),
            io.github.psd2live.i18n.I18n.currentLanguage,
            if (useDirectScene) scene else null,
            if (useDirectScene) effAtlasState else null,
        )
        val retained = pipeline.modifierBase?.takeIf { it.key == baseKey }
        val base = retained?.model ?: RigBuildProfile.stage("modifier author input") {
            if (useDirectScene) {
                pipeline.buildPreviewFromScene(
                    assets = requireNotNull(assets),
                    scene = requireNotNull(scene),
                    atlas = effAtlasState,
                    rigEdits = ordinaryForBase.rigEdits,
                    config = ordinaryForBase.copy(meshOnly = true),
                    progress = ProgressListener { message, fraction -> progress.update(message, fraction * .8) },
                    previousPages = pipeline.atlasBuildCache.previousBakedPages(),
                    source = artwork,
                ).first
            } else {
                pipeline.buildOrdinaryPreview(artwork, ordinaryForBase.copy(meshOnly = true),
                    ProgressListener { message, fraction -> progress.update(message, fraction * .8) }, previousAtlas)
            }
        }
        if (retained != null) RigBuildProfile.count("modifier author input cache hits")
        val input = retained?.input?.let { savedInput ->
            val desiredLandmarks = base.rig.puppet.landmarks ?: config.rigEdits.landmarks
            if (savedInput.authoring.landmarks == desiredLandmarks) savedInput
            else savedInput.copy(authoring = savedInput.authoring.copy(landmarks = desiredLandmarks))
        } ?: RigIrCompiler.compileAuthored(base.analysis, base.atlas, base.rig, config)
        // A failed binding does not invalidate its immutable ordinary artwork input.
        pipeline.modifierBase = ModifierBaseSnapshot(baseKey, base, input)
        val source = RigModifierSource.of(stack, base.analysis, base.atlas, config, base.rig, pipeline.meshCache, artwork)
        val skeleton = config.rigEdits.skeleton
        val layout = skeleton?.copy(manualWeights = emptyMap(), bones = skeleton.bones.map { it.copy(blendWidth = null) })
        val skinActive = stack.instances.any { it.enabled && it.type == SkeletonSkinModifier.TYPE } ||
            stack.appliedCapabilities.any { it.type == SkeletonSkinModifier.TYPE }
        val context = listOf(artwork, config.copy(rigEdits = config.rigEdits.copy(modifierStack = null, skeleton = layout)), skinActive,
            base.atlas.placementByLayerId, base.atlas.fit, io.github.psd2live.i18n.I18n.currentLanguage, pipeline.rawSourceRotations)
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
        val rawPuppet = io.github.psd2live.rig.edit.MeshMeshingOps.preserveOn(
            RigIrMapper.fromIr(result.rig),
            base.rig.puppet,
        )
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
        val unified = if (extra.isNotEmpty() && useDirectScene && effAtlasState.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) {
            RigModifierRasterAssets.repackUnified(
                baseAssets = requireNotNull(assets),
                baseScene = requireNotNull(scene),
                effAtlasState = effAtlasState,
                baseAtlas = base.atlas,
                evaluated = evaluated,
                extra = extra,
                config = config,
                cache = pipeline.atlasBuildCache,
            )
        } else null
        val atlas = unified?.atlas ?: RigModifierRasterAssets.append(base.atlas, extra, config)
        val composed = if (extra.isEmpty()) base.analysis else base.analysis.copy(layers = base.analysis.layers + extra)
        val rig = unified?.rig ?: evaluated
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
     * Direct SSOT helper ingesting modifier-generated [tileArt] directly into [assets] under
     * `AssetPool.GENERATED_FOLDER_ID` (`AssetOrigin.MODIFIER_DERIVED`, deduplicated by canonical SHA-256).
     */
    fun ingestModifierTileArt(
        assets: io.github.psd2live.document.asset.AssetPool,
        tileArt: List<TileArt>,
        nameByTileId: Map<String, String> = emptyMap(),
    ): Pair<io.github.psd2live.document.asset.AssetPool, Map<String, io.github.psd2live.document.asset.AssetId>> =
        RigModifierRasterAssets.ingestIntoAssetPool(assets, tileArt, nameByTileId)
}

/** A generated copy uses its original's source art and atlas page in preview, export and checkpoints. */
fun BuiltRig.withModifierMeshes(model: PuppetModel, assets: List<TileArt> = modifierRasterAssets): BuiltRig {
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
        sourceBoundsByDrawableId = bounds, modifierRasterAssets = assets)
}
