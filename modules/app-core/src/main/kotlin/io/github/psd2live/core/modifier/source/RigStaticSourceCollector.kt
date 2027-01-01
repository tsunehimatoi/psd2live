/** Static host-side collector that captures modifier source artwork, topology, and frames without running binding stages. */
package io.github.psd2live.core.modifier.source

import io.github.psd2live.algorithms.binding.BrowShapeInputs
import io.github.psd2live.algorithms.binding.BrowSpringInputs
import io.github.psd2live.algorithms.binding.ScaffoldBranchesContext
import io.github.psd2live.algorithms.binding.ScaffoldFramesContext
import io.github.psd2live.algorithms.binding.ScaffoldMesh
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.algorithms.binding.ScaffoldPairs
import io.github.psd2live.algorithms.binding.TorsoFrame
import io.github.psd2live.core.AtlasPlacement
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.HeadCoordinateSpace
import io.github.psd2live.core.LayerTexture
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.PreviewMeshCache
import io.github.psd2live.core.ResolvedPart
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierUpstreamCapability
import io.github.psd2live.core.modifier.RigFittedEyeSource
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.LayerGroup
import io.github.psd2live.document.MouthCurve
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonObject

/**
 * Static host-side collector for modifier source inputs.
 * Captures source artwork, raw grid topology, coordinate frames, and alignment without running
 * deformer/binding stages or generating before/after transition snapshots.
 */
object RigStaticSourceCollector {
    data class ScaffoldSourceInputs(
        val frames: JsonObject,
        val branches: JsonObject,
        val torso: TorsoFrame,
        val eyes: RigFittedEyeSource.Measurements?,
    )

    fun scaffoldSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
    ): ScaffoldSourceInputs {
        require(config.rigEdits.skeleton?.enabled != true) {
            "Source scaffold measurements require a recipe without a skeleton"
        }
        val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
        val head = RigBuilder.scaffoldHeadInput(
            context.bodyFrame, context.head, context.face, context.faceRig,
            context.frontHair, context.backHair, config.featureDisplacementEnabled,
            !config.hairSimulationFront, !config.hairSimulationBack,
        )
        val frames = ScaffoldFramesContext.capture(
            context.bodyFrame, RigBuilder.scaffoldStanding(context.stance), head, { tr(it) },
        )
        val branches = ScaffoldBranchesContext.capture(
            context.analysis.layers.filter { it.opaquePixels > 0 }.map { layer ->
                ScaffoldBranchesContext.Layer(
                    layer.source.id.raw,
                    layer.source.name,
                    layer.semantic.tag.name,
                    layer.semantic.side,
                    RigBuilder.riggedLayerIn(layer, context.analysis.anchors, context.headSpace).bounds,
                    RigBuilder.scaffoldSlot(layer, context.analysis.anchors),
                )
            },
            context.bodyFrame,
            context.stance.legsFrame,
            head,
            { tr("model.deformer.pair", it) },
            { tr("model.deformer.armHang", it) },
        )
        val eyeMeasurements = if (config.recipe.base("eye") === RigModules.EYE_FITTED) {
            val eyes = context.analysis.layers.filter {
                it.semantic.tag in setOf(
                    SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE, SemanticTag.IRIDES,
                )
            }
            RigFittedEyeSource.Measurements(
                eyes,
                context.faceRig.centerX,
                context.headSpace,
                eyes.filter { RigBuilder.inferredGroup(it, context.analysis.anchors) == LayerGroup.HEAD }
                    .mapTo(hashSetOf()) { it.source.id.raw },
                eyes.associate { layer ->
                    val aligned = context.rigLayer(layer)
                    layer.source.id.raw to (aligned to RigBuilder.matchingEyeWhiteBounds(aligned, context.eyeWhiteLayers))
                },
            )
        } else null
        return ScaffoldSourceInputs(frames, branches, context.stance.torso, eyeMeasurements)
    }

    fun scaffoldFrameInputs(analysis: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache): JsonObject =
        scaffoldSourceInputs(analysis, config, cache).frames

    fun scaffoldMeshInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        canonicalByLayer: Map<String, String>,
    ): ModifierAlgorithmContext {
        require(!config.mouthOutlineEnabled && config.rigEdits.skeleton?.enabled != true)
        val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
        val tuning = config.rigTuning
        val curve = if (config.mouthShape == "custom") config.mouthCurve else MouthCurve.preset(config.mouthShape)
        val unit = Bounds(0f, 0f, 1f, 1f)
        val unitScale = MeshResolution.unitScale(config, context.analysis.source)
        val seeds = emptyMap<String, ResolvedPart>()
        cache.prefetch(context.analysis.layers.mapNotNull { layer ->
            if (canonicalByLayer[layer.source.id.raw] == null || atlas.placementByLayerId[layer.source.id.raw] == null ||
                layer.source.id.raw in seeds ||
                layer.opaquePixels == 0 || layer.semantic.tag in setOf(SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)) null
            else MeshResolution.input(layer.source, config.meshTrace, unitScale, config.alphaCoverageFor(layer.source.id.raw)) to RigBuilder.meshSettings(layer, config).first
        }, config.alphaThreshold)
        val materials = context.analysis.layers.mapNotNull { layer ->
            val id = canonicalByLayer[layer.source.id.raw] ?: return@mapNotNull null
            val placement = atlas.placementByLayerId[layer.source.id.raw] ?: return@mapNotNull null
            if (layer.opaquePixels == 0) return@mapNotNull null
            val aligned = context.rigLayer(layer)
            val space = context.headSpace.takeIf {
                RigBuilder.inferredGroup(layer, context.analysis.anchors) == LayerGroup.HEAD
            }
            val raw = rawMeshFromSeedOrGrid(
                layer, placement, atlas, unit, space, config, cache, unitScale, seeds,
            )
            val geometry = when (layer.semantic.tag) {
                SemanticTag.EYEWHITE, SemanticTag.EYELASH -> ScaffoldMesh.Geometry.Eye(
                    layer.semantic.tag == SemanticTag.EYELASH,
                    aligned.bounds,
                    RigBuilder.matchingEyeWhiteBounds(aligned, context.eyeWhiteLayers),
                    aligned.centroidY,
                    layer.source.bounds.left,
                    if (layer.semantic.tag == SemanticTag.EYELASH && context.faceRig.initialAngleZ == 0f) {
                        RigBuilder.eyelashCenterline(aligned)
                    } else null,
                    tuning.blinkCorner,
                    tuning.blinkDepth,
                    tuning.eyelashSquash,
                )
                SemanticTag.IRIDES -> ScaffoldMesh.Geometry.Iris(
                    aligned.centroidX, aligned.centroidY, tuning.irisJellySquash, tuning.irisJellyStretch,
                )
                SemanticTag.EYEBROW -> ScaffoldMesh.Geometry.Brow(aligned.bounds.height, tuning.browLift)
                SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN -> ScaffoldMesh.Geometry.Mouth(
                    RigBuilder.mouthApertureFor(aligned) ?: aligned.bounds,
                    curve.points.map { ScaffoldMesh.CurvePoint(it.x, it.y) },
                    tuning.mouthClosedNarrow,
                    tuning.mouthSeam,
                    tuning.mouthSmileBase,
                    tuning.mouthSmile,
                    tuning.mouthFormWiden,
                )
                else -> ScaffoldMesh.Geometry.Zero
            }
            ScaffoldMeshContext.Material(id, layer.source.id.raw, raw, geometry)
        }
        return ScaffoldMeshContext.capture(materials)
    }

    fun lidFadeSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
    ): ModifierAlgorithmContext = lidFadeSourceInputsImpl(analysis, config, cache, targetLayers)

    fun eyeWideSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = eyeWideSourceInputsImpl(analysis, atlas, config, cache, targetLayers, parentId)

    fun eyeSmileSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        parameterNames: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = eyeSmileSourceInputsImpl(analysis, atlas, config, cache, targetLayers, parameterNames, parentId)

    fun eyeSquashSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = eyeSquashSourceInputsImpl(analysis, atlas, config, cache, targetLayers, parentId)

    fun browShapeSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        eyeProvider: String?,
        parentId: (String, String) -> String,
        frameConfig: PipelineConfig = config,
    ): BrowShapeInputs = browShapeSourceInputsImpl(analysis, atlas, config, cache, targetLayers, eyeProvider, parentId, frameConfig)

    fun browSpringSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        kept: Set<ParameterId>,
        eyeProvider: String?,
        shapeProvider: String?,
        parentId: (String, String) -> String,
        partId: (String) -> String = { it },
        frameConfig: PipelineConfig = config,
    ): BrowSpringInputs = browSpringSourceInputsImpl(
        analysis, atlas, config, cache, targetLayers, kept, eyeProvider, shapeProvider, parentId, partId, frameConfig,
    )

    fun neckSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = neckSourceInputsImpl(analysis, atlas, config, cache, targetLayers, primaryByLayer, parentId)

    fun skirtSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        meshesByLayer: Map<String, List<String>>,
        targetIds: Set<String>,
        ribbonTargets: Set<String>,
        impulses: List<String>,
        rawContext: ModifierAlgorithmContext,
    ): ModifierAlgorithmContext = skirtSourceInputsImpl(analysis, config, cache, meshesByLayer, targetIds, ribbonTargets, impulses, rawContext)

    fun ribbonsSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        meshesByLayer: Map<String, List<String>>,
        targetIds: Set<String>,
        skirtTargets: Set<String>,
        impulses: List<String>,
        rawContext: ModifierAlgorithmContext,
    ): ModifierAlgorithmContext = ribbonsSourceInputsImpl(analysis, config, cache, meshesByLayer, targetIds, skirtTargets, impulses, rawContext)

    fun creatureSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        meshesByLayer: Map<String, List<String>>,
        targetIds: Set<String>,
        impulses: List<String>,
        rawContext: ModifierAlgorithmContext,
    ): ModifierAlgorithmContext = creatureSourceInputsImpl(analysis, config, cache, meshesByLayer, targetIds, impulses, rawContext)

    fun eyeHighlightSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = eyeHighlightSourceInputsImpl(analysis, config, cache, targetLayers, parentId)

    fun eyeLegacySourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        scaffoldContext: ModifierAlgorithmContext,
        primaryByLayer: Map<String, String>,
        layersByMesh: Map<String, String>,
        targetIds: List<String>,
        parameterNames: Map<String, String>,
    ): ModifierAlgorithmContext = eyeLegacySourceInputsImpl(
        analysis, atlas, config, cache, scaffoldContext, primaryByLayer, layersByMesh, targetIds, parameterNames,
    )

    fun browFittedSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        scaffoldId: String,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
        eyeProvider: String?,
        upstream: List<ModifierUpstreamCapability>,
        frameConfig: PipelineConfig = config,
    ): ModifierAlgorithmContext = browFittedSourceInputsImpl(
        analysis, atlas, config, cache, scaffoldId, targetLayers, primaryByLayer, eyeProvider, upstream, frameConfig,
    )

    fun browLegacySourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = browLegacySourceInputsImpl(analysis, config, cache, targetLayers, parentId)

    fun browLidSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
        browMeshes: List<String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = browLidSourceInputsImpl(
        analysis, atlas, config, cache, targetLayers, primaryByLayer, browMeshes, parentId,
    )

    fun browBlinkSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        eyeProvider: String?,
        parentId: (String, String) -> String,
        frameConfig: PipelineConfig = config,
    ): ModifierAlgorithmContext = browBlinkSourceInputsImpl(
        analysis, atlas, config, cache, targetLayers, eyeProvider, parentId, frameConfig,
    )

    fun faceLegacySourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        scaffoldContext: ModifierAlgorithmContext,
        strength: Float,
        tuning: RigTuning,
        parameterNames: List<String>,
    ): ModifierAlgorithmContext = faceLegacySourceInputsImpl(analysis, config, cache, scaffoldContext, strength, tuning, parameterNames)

    fun depthTurnSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        scaffoldContext: ModifierAlgorithmContext,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
    ): ModifierAlgorithmContext = depthTurnSourceInputsImpl(analysis, config, cache, scaffoldContext, targetLayers, primaryByLayer)

    fun faceFittedSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        scaffoldContext: ModifierAlgorithmContext,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
        strength: Float,
        tuning: RigTuning,
        parameterNames: List<String>,
        upstream: List<ModifierUpstreamCapability>,
    ): ModifierAlgorithmContext = faceFittedSourceInputsImpl(
        analysis, config, cache, scaffoldContext, targetLayers, primaryByLayer, strength, tuning, parameterNames, upstream,
    )

    fun bustSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        scaffoldContext: ModifierAlgorithmContext,
        torso: TorsoFrame,
        materialBase: PuppetModel,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
    ): ModifierAlgorithmContext = bustSourceInputsImpl(
        analysis, config, cache, scaffoldContext, torso, materialBase, targetLayers, primaryByLayer,
    )

    fun armSwingSourceInputs(
        scaffoldContext: ModifierAlgorithmContext,
        torso: TorsoFrame,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
        skeletonTargets: Set<String> = emptySet(),
    ): ModifierAlgorithmContext = armSwingSourceInputsImpl(scaffoldContext, torso, targetLayers, primaryByLayer, skeletonTargets)

    fun hairLegacySourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        materialBase: PuppetModel,
        targetLayers: Map<String, String>,
        primaryByLayer: Map<String, String>,
        parentId: (String, String) -> String,
        earlierBinding: Boolean,
        frontHairSway: Boolean,
        backHairSway: Boolean,
    ): ModifierAlgorithmContext = hairLegacySourceInputsImpl(
        analysis, config, cache, materialBase, targetLayers, primaryByLayer, parentId, earlierBinding, frontHairSway, backHairSway,
    )

    fun hairChainsSourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        meshesByLayer: Map<String, List<String>>,
        targetIds: Set<String>,
        frontHairSway: Boolean,
        backHairSway: Boolean,
        expressionInputs: List<String>,
    ): ModifierAlgorithmContext = hairChainsSourceInputsImpl(
        analysis, config, cache, meshesByLayer, targetIds, frontHairSway, backHairSway, expressionInputs,
    )

    fun mouthLegacySourceInputs(
        analysis: PipelineAnalysis,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, ClassifiedLayer>,
        primaryByLayer: Map<String, String>,
        scaffoldContext: ModifierAlgorithmContext,
    ): ModifierAlgorithmContext = mouthLegacySourceInputsImpl(analysis, config, cache, targetLayers, primaryByLayer, scaffoldContext)

    fun mouthCheekLidSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, String>,
        parameterNames: Map<String, String>,
        parentId: (String, String) -> String,
    ): ModifierAlgorithmContext = mouthCheekLidSourceInputsImpl(analysis, atlas, config, cache, targetLayers, parameterNames, parentId)

    fun mouthJawSourceInputs(
        analysis: PipelineAnalysis,
        atlas: PackedAtlas,
        config: PipelineConfig,
        cache: PreviewMeshCache,
        targetLayers: Map<String, ClassifiedLayer>,
        primaryByLayer: Map<String, String>,
        providers: Map<String, String>,
    ): ModifierAlgorithmContext = mouthJawSourceInputsImpl(analysis, atlas, config, cache, targetLayers, primaryByLayer, providers)
}

/**
 * Builds a source [ScaffoldMesh.RawMesh] by reusing solidified neutral geometry in
 * [seeds] or [incomingNeutralByLayer] first, falling back
 * to [RigBuilder.buildGridMesh] only when no seeded/incoming neutral geometry exists.
 */
internal fun rawMeshFromSeedOrGrid(
    layer: ClassifiedLayer,
    placement: AtlasPlacement,
    atlas: PackedAtlas,
    frame: Bounds,
    headSpace: HeadCoordinateSpace?,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    unitScale: Float,
    seeds: Map<String, ResolvedPart>,
    incomingNeutralByLayer: Map<String, DrawableMesh> = emptyMap(),
): ScaffoldMesh.RawMesh {
    val seed = seeds[layer.source.id.raw]
    if (seed != null && seed.positions.isNotEmpty() && seed.triangles.isNotEmpty()) {
        val canvas = seed.positions
        val rig = FloatArray(canvas.size)
        val localUvs = FloatArray(seed.canvasUvs.size)
        val left = layer.source.bounds.left
        val top = layer.source.bounds.top
        for (index in canvas.indices step 2) {
            val rigPoint = headSpace?.toAligned(canvas[index], canvas[index + 1]) ?: (canvas[index] to canvas[index + 1])
            rig[index] = rigPoint.first
            rig[index + 1] = rigPoint.second
            localUvs[index] = seed.canvasUvs[index] - left
            localUvs[index + 1] = seed.canvasUvs[index + 1] - top
        }
        return ScaffoldMesh.RawMesh(
            rig,
            LayerTexture.packed(layer, placement, atlas).bind(localUvs),
            seed.triangles.copyOf(),
        )
    }
    val incoming = incomingNeutralByLayer[layer.source.id.raw]
    if (incoming != null && incoming.positions.isNotEmpty() && incoming.indices.isNotEmpty()) {
        val canvas = incoming.positions
        val rig = if (headSpace == null) canvas.copyOf() else FloatArray(canvas.size).also { out ->
            for (index in canvas.indices step 2) {
                val p = headSpace.toAligned(canvas[index], canvas[index + 1])
                out[index] = p.first
                out[index + 1] = p.second
            }
        }
        return ScaffoldMesh.RawMesh(rig, incoming.uvs.copyOf(), incoming.indices.copyOf())
    }
    val built = RigBuilder.buildGridMesh(layer, frame, headSpace, config, cache, unitScale)
    return ScaffoldMesh.RawMesh(
        built.rigPositions,
        LayerTexture.packed(layer, placement, atlas).bind(built.mesh.uvs),
        built.mesh.indices,
    )
}

internal fun boundsList(bounds: Bounds): List<Float> = listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)

internal fun toModelBounds(b: Bounds) = io.github.psd2live.algorithms.binding.Bounds(b.left, b.top, b.right, b.bottom)

internal fun chainPartAttachment(
    layer: ClassifiedLayer,
    context: RigBuilder.RigContext,
    skeletonEnabled: Boolean,
): Triple<String, String, Pair<List<Float>, String?>> {
    val (deformer, frame) = RigBuilder.defaultChainAttachment(layer, context, skeletonEnabled)
    val (part, accessoryName) = when {
        layer.semantic.tag == SemanticTag.FRONT_HAIR -> "PartFrontHair" to null
        layer.semantic.tag == SemanticTag.BACK_HAIR -> "PartBackHair" to null
        RigBuilder.inferredGroup(layer, context.analysis.anchors) == LayerGroup.HEAD ->
            "PartHeadAccessories" to tr("model.part.headAccessories")
        else -> "PartBody" to null
    }
    return Triple(deformer, part, boundsList(frame) to accessoryName)
}

internal fun pairedClothIds(
    layers: List<ClassifiedLayer>,
    context: RigBuilder.RigContext,
    skeletonEnabled: Boolean,
): Set<String> {
    val candidates = layers.filter { layer ->
        layer.opaquePixels > 0 && (layer.semantic.side == Side.LEFT || layer.semantic.side == Side.RIGHT)
    }.map { layer ->
        val (deformer, part, _) = chainPartAttachment(layer, context, skeletonEnabled)
        val (_, frame) = RigBuilder.defaultChainAttachment(layer, context, skeletonEnabled)
        ScaffoldPairs.Layer(
            layer.source.id.raw, layer.source.name, layer.semantic.tag.name, layer.semantic.side,
            context.rigLayer(layer).bounds, deformer, frame, part,
        )
    }
    return ScaffoldPairs.build(candidates, emptySet(), { tr("model.deformer.pair", it) }).flatMapTo(HashSet()) { it.layerIds }
}
