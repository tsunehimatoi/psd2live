/** Static host-side eye modifier source collectors for [RigStaticSourceCollector]. */
package io.github.psd2live.core.modifier.source

import io.github.psd2live.algorithms.binding.EyeFittedInputs
import io.github.psd2live.algorithms.binding.EyeHighlightInput
import io.github.psd2live.algorithms.binding.EyeLegacyInputs
import io.github.psd2live.algorithms.binding.EyeLegacyMotion
import io.github.psd2live.algorithms.binding.EyeOpeningObservation
import io.github.psd2live.algorithms.binding.EyeSmileInputs
import io.github.psd2live.algorithms.binding.EyeSquashInputs
import io.github.psd2live.algorithms.binding.EyeWideInputs
import io.github.psd2live.algorithms.binding.LidFadeInputs
import io.github.psd2live.algorithms.binding.ScaffoldBranchesContext
import io.github.psd2live.algorithms.binding.ScaffoldFramesContext
import io.github.psd2live.algorithms.binding.ScaffoldMesh
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.PreviewMeshCache
import io.github.psd2live.core.ResolvedPart
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.fit.EyeArtworkFitting
import io.github.psd2live.core.fit.EyeModules
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierSourceBounds
import io.github.psd2live.core.modifier.RigOrdinaryMaterials
import io.github.psd2live.core.modifier.RigSourceCapture
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.i18n.tr
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal fun lidFadeSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
    val eyes = context.fittedEyesForSourceLidFade(config)?.rigs.orEmpty()
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val targets = targetLayers.mapNotNull { (id, layerId) ->
        val layer = layers[layerId] ?: return@mapNotNull null
        val semantic = layer.semantic
        if (semantic.tag != SemanticTag.EYELASH || (semantic.role != PartRole.LID && semantic.role != PartRole.SHADOW)) {
            return@mapNotNull null
        }
        val override = config.layerOverrides[layerId]
        if ((override?.type ?: semantic.type) != LayerType.PRESET &&
            (override?.parameter ?: semantic.parameter).isNotBlank()
        ) return@mapNotNull null
        val eye = eyes[semantic.side] ?: return@mapNotNull null
        val parameter = EyeModules.open(semantic.side)
        id to LidFadeInputs(parameter, eye.crease, layer.source.opacity.coerceIn(0f, 1f))
    }.toMap()
    return LidFadeInputs.encode(targets)
}

internal fun eyeWideSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val artwork = context.analysis.layers.filter { it.semantic.tag in RigBuilder.eyeMeshTags && it.opaquePixels > 0 }
    val byLayer = artwork.associateBy { it.source.id.raw }
    val firstWhite = artwork.firstOrNull { it.semantic.tag == SemanticTag.EYEWHITE }
    val space = firstWhite?.let { context.headSpaceFor(it, config) }
    val alignment = space?.let {
        val radians = it.angleDegrees * PI.toFloat() / 180f
        EyeFittedInputs.Alignment(it.pivotX, it.pivotY, cos(radians), sin(radians))
    }
    val moves = mapOf(Side.LEFT to "eye.L", Side.RIGHT to "eye.R").mapKeys { it.key.name }.mapValues { (_, feature) ->
        context.rigMoves(config, feature) { x, y -> space?.toAligned(x, y) ?: (x to y) }
    }
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(config, context.analysis.source)
    val topology = LinkedHashMap<String, ScaffoldMeshContext.Material>()
    val targets = targetLayers.mapNotNull { (id, layerId) ->
        val layer = byLayer[layerId] ?: return@mapNotNull null
        val placement = atlas.placementByLayerId[layerId] ?: return@mapNotNull null
        val aligned = context.rigLayer(layer)
        val (parent, frame) = context.parentAndFrame(layer, config)
        if (layerId !in topology) {
            val raw = rawMeshFromSeedOrGrid(
                layer, placement, atlas, frame, context.headSpaceFor(layer, config),
                config, cache, unitScale, seeds,
            )
            topology[layerId] = ScaffoldMeshContext.Material(layerId, layerId, raw, ScaffoldMesh.Geometry.Zero)
        }
        val override = config.layerOverrides[layerId]
        val preset = (override?.type ?: layer.semantic.type) == LayerType.PRESET
        val automaticOpacity = preset || (override?.parameter ?: layer.semantic.parameter).isBlank()
        id to EyeWideInputs.Target(
            layerId,
            parent?.raw?.let { parentId(id, it) },
            ModifierSourceBounds(frame.left, frame.top, frame.right, frame.bottom),
            aligned.centroidX,
            aligned.centroidY,
            preset,
            automaticOpacity,
            layer.source.opacity.coerceIn(0f, 1f),
        )
    }.toMap()
    val source = RigSourceCapture.capture(artwork, targets.mapValues { it.value.layer })
    val stamps = artwork.filter { it.semantic.tag == SemanticTag.EYELASH }
        .associate { it.source.id.raw to EyeArtworkFitting.stamp(it) }
    return EyeWideInputs(
        context.faceRig.centerX, alignment, stamps, moves, config.recipe.eyeParts, targets,
        config.rigTuning.irisJellySquash, config.rigTuning.irisJellyStretch,
    ).encode(source, ScaffoldMeshContext.capture(topology.values.toList()).resources.getValue("source_meshes"))
}

internal fun eyeSmileSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    parameterNames: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val artwork = context.analysis.layers.filter { it.semantic.tag in RigBuilder.eyeMeshTags && it.opaquePixels > 0 }
    val byLayer = artwork.associateBy { it.source.id.raw }
    val firstWhite = artwork.firstOrNull { it.semantic.tag == SemanticTag.EYEWHITE }
    val space = firstWhite?.let { context.headSpaceFor(it, config) }
    val alignment = space?.let {
        val radians = it.angleDegrees * PI.toFloat() / 180f
        EyeFittedInputs.Alignment(it.pivotX, it.pivotY, cos(radians), sin(radians))
    }
    val moves = mapOf(Side.LEFT to "eye.L", Side.RIGHT to "eye.R").mapKeys { it.key.name }.mapValues { (_, feature) ->
        context.rigMoves(config, feature) { x, y -> space?.toAligned(x, y) ?: (x to y) }
    }
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(config, context.analysis.source)
    val topology = LinkedHashMap<String, ScaffoldMeshContext.Material>()
    val targets = targetLayers.mapNotNull { (id, layerId) ->
        val layer = byLayer[layerId]?.takeIf { it.semantic.tag != SemanticTag.IRIDES } ?: return@mapNotNull null
        val placement = requireNotNull(atlas.placementByLayerId[layerId]) { "Missing fitted lid atlas placement: $layerId" }
        val (parent, frame) = context.parentAndFrame(layer, config)
        if (layerId !in topology) {
            val raw = rawMeshFromSeedOrGrid(
                layer, placement, atlas, frame, context.headSpaceFor(layer, config),
                config, cache, unitScale, seeds,
            )
            topology[layerId] = ScaffoldMeshContext.Material(layerId, layerId, raw, ScaffoldMesh.Geometry.Zero)
        }
        id to EyeSmileInputs.Target(
            layerId,
            parent?.raw?.let { parentId(id, it) },
            ModifierSourceBounds(frame.left, frame.top, frame.right, frame.bottom),
        )
    }.toMap()
    val source = RigSourceCapture.capture(artwork, targets.mapValues { it.value.layer })
    val stamps = artwork.filter { it.semantic.tag == SemanticTag.EYELASH }
        .associate { it.source.id.raw to EyeArtworkFitting.stamp(it) }
    return EyeSmileInputs(
        context.faceRig.centerX, alignment, stamps, moves, config.recipe.eyeParts, targets,
        parameterNames, tr("model.group.eyes"),
    ).encode(source, ScaffoldMeshContext.capture(topology.values.toList()).resources.getValue("source_meshes"))
}

internal fun eyeSquashSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val eyes = context.fittedEyes(config)?.rigs.orEmpty()
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val tuning = config.rigTuning
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(config, context.analysis.source)
    val measurements = targetLayers.mapNotNull { (target, layerId) ->
        val layer = layers[layerId] ?: return@mapNotNull null
        if (layer.semantic.tag != SemanticTag.IRIDES || layer.opaquePixels == 0) return@mapNotNull null
        val placement = atlas.placementByLayerId[layerId] ?: return@mapNotNull null
        val aligned = context.rigLayer(layer)
        val eye = eyes[aligned.semantic.side] ?: return@mapNotNull null
        val (parent, frame) = context.parentAndFrame(layer, config)
        val raw = rawMeshFromSeedOrGrid(
            layer, placement, atlas, frame, context.headSpaceFor(layer, config),
            config, cache, unitScale, seeds,
        )
        target to EyeSquashInputs(
            aligned.semantic.side,
            eye.crease,
            parent?.raw?.let { parentId(target, it) },
            frame,
            ScaffoldMesh.Geometry.Iris(aligned.centroidX, aligned.centroidY, tuning.irisJellySquash, tuning.irisJellyStretch),
            raw,
        )
    }.toMap()
    return EyeSquashInputs.encode(measurements)
}

internal fun eyeHighlightSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val eyes = context.fittedEyes(config)?.rigs.orEmpty()
    val layers = context.analysis.layers.associateBy { it.source.id.raw }
    val highlights = targetLayers.mapNotNull { (target, layerId) ->
        val layer = layers[layerId] ?: return@mapNotNull null
        if (layer.semantic.tag != SemanticTag.IRIDES || layer.semantic.role != PartRole.HIGHLIGHT || layer.opaquePixels == 0) {
            return@mapNotNull null
        }
        val eye = eyes[layer.semantic.side] ?: return@mapNotNull null
        val (parent, frame) = context.parentAndFrame(layer, config)
        val override = config.layerOverrides[layerId]
        val preset = (override?.type ?: layer.semantic.type) == LayerType.PRESET
        val automaticOpacity = preset || (override?.parameter ?: layer.semantic.parameter).isBlank()
        val opening = if (layer.semantic.side == Side.LEFT) StandardParameters.EYE_L_OPEN.raw else StandardParameters.EYE_R_OPEN.raw
        target to EyeHighlightInput(
            opening = opening,
            crease = eye.crease,
            irisWidth = (eye.fit.iris ?: layer.bounds).width,
            width = frame.width,
            height = frame.height,
            parent = parent?.raw?.let { parentId(target, it) },
            opacity = layer.source.opacity.coerceIn(0f, 1f),
            automaticOpacity = automaticOpacity,
        )
    }.toMap()
    return EyeHighlightInput.encode(highlights)
}

internal fun eyeLegacySourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    scaffoldContext: ModifierAlgorithmContext,
    primaryByLayer: Map<String, String>,
    layersByMesh: Map<String, String>,
    targetIds: List<String>,
    parameterNames: Map<String, String>,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
    val tuning = config.rigTuning
    val eyeTuning = EyeLegacyMotion.Tuning(
        tuning.blinkCorner, tuning.blinkDepth, tuning.eyelashSquash,
        tuning.irisJellySquash, tuning.irisJellyStretch, tuning.gazeX, tuning.gazeY,
    )
    val byLayer = context.analysis.layers.associateBy { it.source.id.raw }
    val ordinaryMasks = RigOrdinaryMaterials.clipping(
        analysis.source, primaryByLayer.entries.associate { it.value to it.key },
    )
    val canonicalMeshes = scaffoldContext.values.getValue("mesh_inputs").jsonObject.getValue("materials").jsonArray
        .mapTo(HashSet()) { it.jsonObject.getValue("id").jsonPrimitive.content }
    val scaffoldResource = scaffoldContext.resources["source_meshes"]
        ?: RigStaticSourceCollector.scaffoldMeshInputs(analysis, atlas, config, cache, primaryByLayer).resources.getValue("source_meshes")
    val frames = ScaffoldFramesContext.build(scaffoldContext.values.getValue("frames").jsonObject)
    val branches = ScaffoldBranchesContext.build(scaffoldContext.values.getValue("branches").jsonObject, frames)
    val legacyLayers = LinkedHashMap<String, EyeLegacyInputs.Layer>()
    val opacity = LinkedHashMap<String, Float>()
    val openings = ArrayList<EyeOpeningObservation>()
    for (targetId in targetIds) {
        val layerId = layersByMesh[targetId] ?: continue
        val layer = byLayer[layerId] ?: continue
        val canonical = primaryByLayer.getValue(layerId)
        if (layer.opaquePixels == 0 || canonical !in canonicalMeshes) continue
        opacity[canonical] = layer.source.opacity.coerceIn(0f, 1f)
        val aligned = context.rigLayer(layer)
        val (_, frame) = branches.parents.getValue(layerId)
        val masks = listOfNotNull(ordinaryMasks[layerId]?.raw)
        val tag = layer.semantic.tag
        val observation = if (tag == SemanticTag.EYEWHITE || tag == SemanticTag.IRIDES) {
            EyeOpeningObservation(
                // Clipping refers to the drawable; matching still uses the source layer below.
                canonical,
                layer.source.id.raw,
                layer.semantic.side,
                layer.bounds,
                layer.centroidX,
                layer.centroidY,
                layer.source.groupPath,
                layer.semantic.parameter.takeIf { it.isNotBlank() },
                layer.semantic.switchId,
            )
        } else null
        if (tag == SemanticTag.EYEWHITE && observation != null) openings.add(observation)
        val blink = if (tag == SemanticTag.EYEWHITE || tag == SemanticTag.EYELASH) {
            ScaffoldMesh.Geometry.Eye(
                tag == SemanticTag.EYELASH,
                aligned.bounds,
                RigBuilder.matchingEyeWhiteBounds(aligned, context.eyeWhiteLayers),
                aligned.centroidY,
                layer.source.bounds.left,
                if (tag == SemanticTag.EYELASH && context.faceRig.initialAngleZ == 0f) {
                    RigBuilder.eyelashCenterline(aligned)
                } else null,
                tuning.blinkCorner,
                tuning.blinkDepth,
                tuning.eyelashSquash,
            )
        } else null
        val iris = if (tag == SemanticTag.IRIDES) {
            ScaffoldMesh.Geometry.Iris(aligned.centroidX, aligned.centroidY, tuning.irisJellySquash, tuning.irisJellyStretch)
        } else null
        val closedDrawing = tag == SemanticTag.EYE_CLOSE
        if (blink != null || iris != null || closedDrawing) {
            legacyLayers[canonical] = EyeLegacyInputs.Layer(
                layer.semantic.side, frame, blink, iris, closedDrawing, masks,
                observation.takeIf { tag == SemanticTag.IRIDES },
            )
        }
    }
    val eyeInputs = EyeLegacyInputs(
        context.faceRig.centerX, eyeTuning, legacyLayers, scaffoldResource, openings,
    ).encode()
    return ModifierAlgorithmContext(
        buildJsonObject {
            put("scaffold", scaffoldContext.values)
            put("eye", eyeInputs.values)
            put("parameter_names", JsonObject(parameterNames.mapValues { JsonPrimitive(it.value) }))
            put("opacity", JsonObject(opacity.mapValues { JsonPrimitive(it.value) }))
            put("group_name", JsonPrimitive(tr("model.group.eyes")))
        },
        scaffoldContext.resources + mapOf("source_meshes" to scaffoldResource),
    )
}
