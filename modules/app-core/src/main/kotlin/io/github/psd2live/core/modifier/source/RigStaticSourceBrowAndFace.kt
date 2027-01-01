/** Static host-side brow, neck, face, bust, and arm-swing modifier source collectors for [RigStaticSourceCollector]. */
package io.github.psd2live.core.modifier.source

import io.github.psd2live.algorithms.binding.ArmSwingAlgorithm
import io.github.psd2live.algorithms.binding.BindingProjection
import io.github.psd2live.algorithms.binding.BrowLegacyInputs
import io.github.psd2live.algorithms.binding.BrowShapeInputs
import io.github.psd2live.algorithms.binding.BrowSpringInputs
import io.github.psd2live.algorithms.binding.BustBindingInputs
import io.github.psd2live.algorithms.binding.LegacyFaceInputs
import io.github.psd2live.algorithms.binding.NeckInputs
import io.github.psd2live.algorithms.binding.ScaffoldBranchesContext
import io.github.psd2live.algorithms.binding.ScaffoldFramesContext
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.ScaffoldMesh
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.algorithms.binding.TorsoFrame
import io.github.psd2live.algorithms.physics.PhysicsGroups
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.PreviewMeshCache
import io.github.psd2live.core.PuppetSourceAtlas
import io.github.psd2live.core.ResolvedPart
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigDepthTurnSource
import io.github.psd2live.core.RigFittedBrowSource
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierUpstreamCapability
import io.github.psd2live.core.modifier.legacyFaceTuning
import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.Bounds
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.settings.BaseChoice
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.RigRecipe
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal fun browShapeSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    eyeProvider: String?,
    parentId: (String, String) -> String,
    frameConfig: PipelineConfig = config,
): BrowShapeInputs {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val frameContext = if (frameConfig == config) context else RigBuilder.rigContext(analysis, frameConfig, cache, neutralScaffold = true)
    val (fits, eyes) = context.fittedBrowMeasurements(config)
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val names = RigModules.BROW_SHAPE.takeIf {
        it.applies(RecipeSubject.of(context.analysis))
    }?.defines.orEmpty().map { tr(it.nameKey) }
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(frameConfig, frameContext.analysis.source)
    val targets = targetLayers.mapNotNull { (target, layerId) ->
        val layer = layers[layerId]?.takeIf {
            it.semantic.tag == SemanticTag.EYEBROW && it.semantic.role == null && it.opaquePixels > 0
        } ?: return@mapNotNull null
        val fit = fits[layer.semantic.side] ?: return@mapNotNull null
        val placement = atlas.placementByLayerId[layerId] ?: return@mapNotNull null
        val (parent, frame) = frameContext.parentAndFrame(layer, frameConfig)
        val raw = rawMeshFromSeedOrGrid(
            layer, placement, atlas, frame, frameContext.headSpaceFor(layer, frameConfig),
            frameConfig, cache, unitScale, seeds,
        )
        val eye = eyes?.rigs?.get(fit.side)?.let { BrowShapeInputs.Eye(it.opening, it.fit.width) }
        target to BrowShapeInputs.Target(fit, eye, parent?.let { parentId(target, it.raw) }, frame, raw)
    }.toMap()
    return BrowShapeInputs(
        names, tr("model.group.brows"), targets,
        eyeProvider.takeIf { targets.values.any { it.eye != null } },
    )
}

internal fun browSpringSourceInputsImpl(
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
): BrowSpringInputs {
    val effective = config.copy(featureDisplacementEnabled = false)
    val scaffoldConfig = effective.copy(recipe = RigRecipe.Legacy.copy(
        moves = effective.recipe.moves,
        eyeParts = effective.recipe.eyeParts,
    ))
    val context = RigBuilder.rigContext(analysis, scaffoldConfig, cache)
    val frameEffective = frameConfig.copy(featureDisplacementEnabled = false)
    val frameContext = if (frameEffective == scaffoldConfig) context else RigBuilder.rigContext(analysis, frameEffective, cache)
    val (fits, eyes) = context.fittedBrowMeasurements(config)
    val module = RigModules.BROW_SPRING
    val names = if (!module.applies(RecipeSubject.of(context.analysis))) emptyMap() else {
        listOf(Side.LEFT, Side.RIGHT).zip(module.defines.map { tr(it.nameKey) }).toMap()
    }
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val ordered = RigBuilder.orderMouthLayers(context.analysis.layers.sortedBy { it.source.order })
    val step = RigBuilder.generatedOrderStep(config.drawOrderStep, ordered.size)
    val defaultOrders = ordered.mapIndexed { index, layer ->
        layer.source.id.raw to ((ordered.size - index) * step).toFloat()
    }.toMap()
    val meshConfig = effective.copy(recipe = RigRecipe.Legacy.copy(
        modern = effective.recipe.modern,
        bases = RigRecipe.Legacy.bases + ("brow" to effective.recipe.bases.getValue("brow")),
        moves = effective.recipe.moves,
        eyeParts = effective.recipe.eyeParts,
    ))
    val meshContext = if (meshConfig == scaffoldConfig) context else RigBuilder.rigContext(analysis, meshConfig, cache)
    val sourceParents = RigBuilder.faceTurnAndLean(context, effective, RigBuilder.stagesOf(cache)).associateBy { it.id }
    val parameters = RigBuilder.standardParameters(context, effective) + RigBuilder.moduleParameters(context, effective, emptyList())
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(meshConfig, meshContext.analysis.source)
    val targets = targetLayers.mapNotNull { (id, layerId) ->
        val layer = layers[layerId]?.takeIf {
            it.semantic.tag == SemanticTag.EYEBROW && it.semantic.role == null && it.opaquePixels > 0
        } ?: return@mapNotNull null
        val fit = fits[layer.semantic.side] ?: return@mapNotNull null
        val placement = atlas.placementByLayerId[layerId] ?: return@mapNotNull null
        val (parent, frame) = frameContext.parentAndFrame(layer, frameEffective)
        val raw = rawMeshFromSeedOrGrid(
            layer, placement, atlas, frame, frameContext.headSpaceFor(layer, frameEffective),
            meshConfig, cache, unitScale, seeds,
        )
        val nativeBranch = generateSequence(parent) { sourceParents.getValue(it).parent }.map(sourceParents::getValue).toList()
        val native = PuppetModel(parameters, emptyList(), nativeBranch, emptyList(), emptyList(), null)
        val projected = BindingProjection.retain(RigIrMapper.toIr(native), kept.mapTo(HashSet()) { it.raw }, mapOf(StandardParameters.MOUTH_OPEN.raw to 1f))
        val branch = projected.deformers.map { ref ->
            val mappedParent = ref.parent?.let { parentId(id, it) }
            val mappedId = parentId(id, ref.id)
            val mappedPart = ref.part?.let(partId)
            val d = when (ref) {
                is Deformer.Warp -> ref.copy(id = mappedId, parent = mappedParent, part = mappedPart)
                is Deformer.Rotation -> ref.copy(id = mappedId, parent = mappedParent, part = mappedPart)
            }
            BrowSpringInputs.fingerprint(d)
        }
        val eye = eyes?.rigs?.get(fit.side)?.let { BrowSpringInputs.Eye(it.opening, it.fit.width) }
        val order = config.drawOrderOverrides[layerId] ?: config.drawOrderOverrides[id] ?: defaultOrders.getValue(layerId)
        id to BrowSpringInputs.Target(fit, eye, frame, raw, branch, order.coerceIn(0f, 1000f), layer.source.opacity.coerceIn(0f, 1f))
    }.toMap()
    return BrowSpringInputs(
        names,
        listOf(Side.LEFT, Side.RIGHT).zip(listOf("L", "R").map { tr("model.physics.browSpring", it) }).toMap(),
        tr("model.group.physics"),
        targets,
        eyeProvider.takeIf { targets.values.any { it.eye != null } },
        shapeProvider,
    )
}

internal fun neckSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    primaryByLayer: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
    val face = context.faceRig
    val (px, py) = face.coordinateSpace.toCanvas(face.centerX, face.mouthLineY)
    val neck = context.analysis.layers.filter { it.semantic.tag == SemanticTag.NECK && it.opaquePixels > 0 }
    val bases = neck.filter { it.semantic.role == null }
    val masks = bases.sortedBy { it.source.order }.mapNotNull { layer ->
        primaryByLayer[layer.source.id.raw]?.takeIf { layer.source.id.raw in atlas.placementByLayerId }
    }
    val byLayer = neck.associateBy { it.source.id.raw }
    val materials = LinkedHashMap<String, ScaffoldMeshContext.Material>()
    val targets = LinkedHashMap<String, NeckInputs.Target>()
    val canApply = context.analysis.layers.any { it.semantic.tag == SemanticTag.FACE && it.opaquePixels > 0 }
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(config, context.analysis.source)
    if (canApply) for ((target, layerId) in targetLayers) {
        val layer = byLayer[layerId] ?: continue
        val canonical = primaryByLayer.getValue(layerId)
        val placement = atlas.placementByLayerId[layer.source.id.raw] ?: continue
        val (parent, frame) = context.parentAndFrame(layer, config)
        if (canonical !in materials) {
            val raw = rawMeshFromSeedOrGrid(
                layer, placement, atlas, Bounds(0f, 0f, 1f, 1f), null,
                config, cache, unitScale, seeds,
            )
            materials[canonical] = ScaffoldMeshContext.Material(canonical, layerId, raw, ScaffoldMesh.Geometry.Zero)
        }
        targets[target] = NeckInputs.Target(
            canonical,
            context.rigLayer(layer).bounds,
            frame,
            parent?.let { parentId(target, it.raw) },
            layer.semantic.role == PartRole.SHADOW,
        )
    }
    return NeckInputs(
        px, py, bases.map { it.bounds }.reduceOrNull(Bounds::union), masks, targets,
    ).encode(ScaffoldMeshContext.capture(materials.values.toList()))
}

internal fun browFittedSourceInputsImpl(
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
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val frameContext = if (frameConfig == config) context else RigBuilder.rigContext(analysis, frameConfig, cache, neutralScaffold = true)
    val byLayer = context.analysis.layers.associateBy { it.source.id.raw }
    val capturedLayers = targetLayers.mapNotNull { (targetId, layerId) ->
        val layer = byLayer[layerId] ?: return@mapNotNull null
        val canonical = primaryByLayer[layerId] ?: return@mapNotNull null
        targetId to (canonical to layer)
    }.toMap()
    val inputs = RigFittedBrowSource.capture(
        context, config, scaffoldId, capturedLayers, eyeProvider, frameContext, frameConfig,
    )
    val meshConfig = config.copy(recipe = RigRecipe.Legacy.copy(
        modern = true,
        bases = RigRecipe.Legacy.bases + ("brow" to BaseChoice("brow/fitted")),
        moves = config.recipe.moves,
        eyeParts = config.recipe.eyeParts,
    ))
    val meshContext = if (meshConfig == config) context else RigBuilder.rigContext(analysis, meshConfig, cache, neutralScaffold = true)
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(meshConfig, meshContext.analysis.source)
    val topology = LinkedHashMap<String, ScaffoldMeshContext.Material>()
    for ((_, layerId) in targetLayers) {
        val layer = byLayer[layerId]?.takeIf { it.semantic.tag == SemanticTag.EYEBROW && it.opaquePixels > 0 } ?: continue
        val placement = atlas.placementByLayerId[layerId] ?: continue
        val (_, frame) = frameContext.parentAndFrame(layer, frameConfig)
        if (layerId !in topology) {
            val raw = rawMeshFromSeedOrGrid(
                layer, placement, atlas, frame, frameContext.headSpaceFor(layer, frameConfig),
                meshConfig, cache, unitScale, seeds,
            )
            topology[layerId] = ScaffoldMeshContext.Material(primaryByLayer.getValue(layerId), layerId, raw, ScaffoldMesh.Geometry.Zero)
        }
    }
    val vertices = ScaffoldMeshContext.capture(topology.values.toList()).resources.getValue("source_meshes")
    return inputs.encode(vertices, upstream)
}

internal fun browLegacySourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val byLayer = context.analysis.layers.associateBy { it.source.id.raw }
    val targets = targetLayers.mapNotNull { (targetId, layerId) ->
        val layer = byLayer[layerId]?.takeIf { it.semantic.tag == SemanticTag.EYEBROW && it.opaquePixels > 0 } ?: return@mapNotNull null
        val (parent, frame) = context.parentAndFrame(layer, config)
        val aligned = context.rigLayer(layer)
        targetId to BrowLegacyInputs.Brow(
            layer.semantic.side,
            aligned.bounds.height,
            frame.height,
            parent?.raw?.let { parentId(targetId, it) },
        )
    }.toMap()
    return BrowLegacyInputs(
        targets = targets,
        lift = config.rigTuning.browLift,
        leftName = tr("model.parameter.browLY"),
        rightName = tr("model.parameter.browRY"),
        groupName = tr("model.group.brows"),
    ).encode()
}

internal fun browLidSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    primaryByLayer: Map<String, String>,
    browMeshes: List<String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val wide = eyeWideSourceInputsImpl(analysis, atlas, config, cache, targetLayers, parentId)
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val byLayer = context.analysis.layers.associateBy { it.source.id.raw }
    val carrierNames = buildJsonObject {
        for ((targetId, layerId) in targetLayers) {
            val layer = byLayer[layerId] ?: continue
            put(targetId, JsonPrimitive(tr("model.deformer.meshShape", layer.source.name)))
        }
    }
    val nativeIds = buildJsonObject {
        for ((targetId, layerId) in targetLayers) {
            primaryByLayer[layerId]?.let { put(targetId, JsonPrimitive(it)) }
        }
    }
    val browMeshesJson = JsonArray(browMeshes.map(::JsonPrimitive))
    return ModifierAlgorithmContext(
        JsonObject(
            wide.values + mapOf(
                "carrier_names" to carrierNames,
                "native_ids" to nativeIds,
                "brow_cover" to JsonPrimitive(context.browCover),
                "brow_meshes" to browMeshesJson,
            ),
        ),
        wide.resources,
    )
}

internal fun browBlinkSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    eyeProvider: String?,
    parentId: (String, String) -> String,
    frameConfig: PipelineConfig = config,
): ModifierAlgorithmContext {
    val shape = browShapeSourceInputsImpl(analysis, atlas, config, cache, targetLayers, eyeProvider, parentId, frameConfig).encode()
    val shapeTargets = shape.values.getValue("targets").jsonObject.keys
    val byLayer = analysis.layers.associateBy { it.source.id.raw }
    val carrierNames = buildJsonObject {
        for ((targetId, layerId) in targetLayers) {
            if (targetId !in shapeTargets) continue
            val layer = byLayer[layerId] ?: continue
            put(targetId, JsonPrimitive(tr("model.deformer.meshShape", layer.source.name)))
        }
    }
    return ModifierAlgorithmContext(
        JsonObject(shape.values + ("carrier_names" to carrierNames)),
        shape.resources,
    )
}

internal fun faceLegacySourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    scaffoldContext: ModifierAlgorithmContext,
    strength: Float,
    tuning: RigTuning,
    parameterNames: List<String>,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val face = context.faceRig
    return LegacyFaceInputs.capture(
        scaffoldContext,
        face.centerY,
        face.radiusX,
        face.radiusY,
        face.eyeLineY,
        tuning.legacyFaceTuning(),
        strength,
        parameterNames,
        tr("model.group.face"),
    )
}

internal fun depthTurnSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    scaffoldContext: ModifierAlgorithmContext,
    targetLayers: Map<String, String>,
    primaryByLayer: Map<String, String>,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val framesJson = scaffoldContext.values.getValue("frames").jsonObject
    val branchesJson = scaffoldContext.values.getValue("branches").jsonObject
    val frames = ScaffoldFramesContext.build(framesJson)
    val branches = ScaffoldBranchesContext.build(branchesJson, frames)
    val headFrame = ScaffoldFramesContext.decode(framesJson).head
    val frameById = ScaffoldHead.build(headFrame, { it }).frames + branches.parents.values.associate { it.id to it.frame }
    val byLayer = context.analysis.layers.associateBy { it.source.id.raw }
    val layers = LinkedHashMap<String, ClassifiedLayer>()
    val parents = LinkedHashMap<String, DeformerId?>()
    val scaffoldMeshIds = LinkedHashMap<String, String>()
    for ((targetId, layerId) in targetLayers) {
        val layer = byLayer[layerId] ?: continue
        val canonical = primaryByLayer[layerId] ?: continue
        layers[targetId] = layer
        parents[targetId] = branches.parents[layerId]?.id?.let(::DeformerId)
        scaffoldMeshIds[targetId] = canonical
    }
    return RigDepthTurnSource.capture(
        context, config, layers, parents, frameById.mapKeys { DeformerId(it.key) },
        scaffoldContext.resources["source_meshes"], scaffoldMeshIds, headFrame,
    ).encode()
}

internal fun faceFittedSourceInputsImpl(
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
): ModifierAlgorithmContext {
    val base = faceLegacySourceInputsImpl(analysis, config, cache, scaffoldContext, strength, tuning, parameterNames)
    val turn = depthTurnSourceInputsImpl(analysis, config, cache, scaffoldContext, targetLayers, primaryByLayer)
    return ModifierAlgorithmContext(
        buildJsonObject {
            put("base", base.values)
            put("turn", turn.values)
        },
        base.resources + turn.resources,
        upstream,
    )
}

internal fun bustSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    scaffoldContext: ModifierAlgorithmContext,
    torso: TorsoFrame,
    materialBase: PuppetModel,
    targetLayers: Map<String, String>,
    primaryByLayer: Map<String, String>,
): ModifierAlgorithmContext {
    val byLayer = analysis.layers.associateBy { it.source.id.raw }
    val excludedRoles = setOf(
        PartRole.SLEEVE,
        PartRole.SKIRT,
        PartRole.RIBBON,
        PartRole.PENDANT,
    )
    val layers = LinkedHashMap<String, BustBindingInputs.Layer>()
    val targets = LinkedHashMap<String, String>()
    val baseIr = RigIrMapper.toIr(materialBase)
    val meshTiles = baseIr.meshes.associate { it.id to it.tile }
    for ((targetId, layerId) in targetLayers) {
        val layer = byLayer[layerId] ?: continue
        if (layer.semantic.tag != SemanticTag.TOPWEAR && layer.semantic.tag != SemanticTag.NECKWEAR) continue
        if (layer.semantic.role in excludedRoles) continue
        val canonical = primaryByLayer[layerId] ?: continue
        layers[canonical] = BustBindingInputs.Layer(
            layerId,
            layer.semantic.role == PartRole.RIGID,
            meshTiles[canonical] ?: PuppetSourceAtlas.tileIdFor(layerId).raw,
        )
        targets[targetId] = canonical
    }
    // Applied modifiers leave paths and vertex groups in the ordinary content; the chest reads only the artwork sources.
    val textureSpace = BustBindingInputs.TextureSpace(
        baseIr.textures,
        baseIr.authoring.copy(paths = emptyList(), vertexGroups = emptyList()),
    )
    val available = setOf(
        "ParamBustY", "ParamBustX", "ParamBodyAngleY", "ParamAngleY", "ParamBreath", "ParamBodyAngleX", "ParamBodyAngleZ",
    )
    val physics = PhysicsGenerator.presetRules(
        PhysicsGenerator.Presets.All, available,
    ).filter { it.id in setOf("PhysicsBustY", "PhysicsBustX") }.map {
        PhysicsGroups.fromSetting(it)
    }
    val allMeshes = ScaffoldMeshContext.decodeRawMeshes(scaffoldContext.resources.getValue("source_meshes"))
    val bustMeshes = ScaffoldMeshContext.capture(layers.map { (canonical, layer) ->
        ScaffoldMeshContext.Material(canonical, layer.sourceId, allMeshes.getValue(canonical), ScaffoldMesh.Geometry.Zero)
    }).resources.getValue("source_meshes")
    return BustBindingInputs(
        BustBindingInputs.Torso(torso.centerX, torso.shoulderY, torso.waistY, torso.halfWidth),
        layers,
        targets,
        scaffoldContext.values.getValue("frames").jsonObject,
        scaffoldContext.values.getValue("branches").jsonObject,
        bustMeshes,
        textureSpace,
        BustBindingInputs.Names(tr("model.parameter.bustY"), tr("model.parameter.bustX"), tr("model.group.physics")),
        physics,
        applies = RigModules.BODY_BUST.applies(
            RecipeSubject.of(analysis),
        ),
    ).encode()
}

internal fun armSwingSourceInputsImpl(
    scaffoldContext: ModifierAlgorithmContext,
    torso: TorsoFrame,
    targetLayers: Map<String, String>,
    primaryByLayer: Map<String, String>,
    skeletonTargets: Set<String> = emptySet(),
): ModifierAlgorithmContext {
    val targets = buildJsonObject {
        for ((targetId, layerId) in targetLayers) {
            primaryByLayer[layerId]?.let { put(targetId, JsonPrimitive(it)) }
        }
    }
    val values = buildJsonObject {
        put("schema", ArmSwingAlgorithm.SCHEMA)
        put("torso", JsonArray(listOf(torso.centerX, torso.shoulderY, torso.waistY, torso.halfWidth).map(::JsonPrimitive)))
        put("frames", scaffoldContext.values.getValue("frames"))
        put("branches", scaffoldContext.values.getValue("branches"))
        put("targets", targets)
        if (skeletonTargets.isNotEmpty()) put("skeleton_targets", JsonArray(skeletonTargets.sorted().map(::JsonPrimitive)))
        put("parameter_names", buildJsonObject {
            put("L", tr("model.parameter.armLSwing"))
            put("R", tr("model.parameter.armRSwing"))
        })
        put("folder", tr("model.group.physics"))
        put("physics_names", buildJsonObject {
            put("L", tr("model.physics.armSwing", "L"))
            put("R", tr("model.physics.armSwing", "R"))
        })
    }
    return ModifierAlgorithmContext(values)
}
