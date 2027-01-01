/** Static host-side cloth, part, hair, and mouth modifier source collectors for [RigStaticSourceCollector]. */
package io.github.psd2live.core.modifier.source

import io.github.psd2live.algorithms.binding.ChainKind
import io.github.psd2live.algorithms.binding.CreatureAlgorithm
import io.github.psd2live.algorithms.binding.CreatureInputs
import io.github.psd2live.algorithms.binding.HairChainsAlgorithm
import io.github.psd2live.algorithms.binding.HairChainsInputs
import io.github.psd2live.algorithms.binding.HairFollowMotion
import io.github.psd2live.algorithms.binding.HairLegacyInputs
import io.github.psd2live.algorithms.binding.HairLegacyMotion
import io.github.psd2live.algorithms.binding.MouthCurve
import io.github.psd2live.algorithms.binding.MouthFittedInputs
import io.github.psd2live.algorithms.binding.MouthLegacyInputs
import io.github.psd2live.algorithms.binding.RibbonsAlgorithm
import io.github.psd2live.algorithms.binding.RibbonsInputs
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.ScaffoldMesh
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.algorithms.binding.ScaffoldPairs
import io.github.psd2live.algorithms.binding.SkirtAlgorithm
import io.github.psd2live.algorithms.binding.SkirtInputs
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.PreviewMeshCache
import io.github.psd2live.core.ResolvedPart
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.fit.HairKind
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun skirtSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    meshesByLayer: Map<String, List<String>>,
    targetIds: Set<String>,
    ribbonTargets: Set<String>,
    impulses: List<String>,
    rawContext: ModifierAlgorithmContext,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
    val clothLayers = context.analysis.layers.filter { it.opaquePixels > 0 && HairKind.clothOf(it) != null }
    val paired = pairedClothIds(clothLayers, context, config.rigEdits.skeleton?.enabled == true)
    val layers = clothLayers.map { layer ->
        val kind = requireNotNull(HairKind.clothOf(layer))
        val meshes = if (kind == HairKind.SKIRT) meshesByLayer[layer.source.id.raw].orEmpty().filter { it in targetIds } else emptyList()
        SkirtInputs.Layer(
            id = layer.source.id.raw,
            tag = layer.semantic.tag.name,
            bounds = boundsList(layer.bounds),
            pixels = layer.opaquePixels,
            kind = kind.name,
            meshes = meshes,
            paired = layer.source.id.raw in paired,
            warpName = tr("model.deformer.clothChain", layer.source.name),
            parameterName = tr("model.parameter.hairChain", SkirtAlgorithm.TOKEN),
        )
    }
    return SkirtInputs(
        SkirtInputs.Measurements(
            body = boundsList(context.bodyFrame),
            layers = layers,
            ribbonTargets = ribbonTargets,
            impulses = impulses,
            folder = tr("model.group.physics"),
            swayLabel = tr("model.physics.clothChain", SkirtAlgorithm.TOKEN),
            flareLabel = tr("model.physics.clothBounce", SkirtAlgorithm.TOKEN),
        ),
        rawContext,
    ).context()
}

internal fun ribbonsSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    meshesByLayer: Map<String, List<String>>,
    targetIds: Set<String>,
    skirtTargets: Set<String>,
    impulses: List<String>,
    rawContext: ModifierAlgorithmContext,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
    val skeletonEnabled = config.rigEdits.skeleton?.enabled == true
    val layers = context.analysis.layers.mapNotNull { layer ->
        val kind = HairKind.clothOf(layer)?.takeIf { layer.opaquePixels > 0 } ?: return@mapNotNull null
        val meshes = if (kind != HairKind.SKIRT) meshesByLayer[layer.source.id.raw].orEmpty().filter { it in targetIds } else emptyList()
        val attachment = if (meshes.isEmpty()) null else {
            val (deformer, part, frameAndAccessory) = chainPartAttachment(layer, context, skeletonEnabled)
            RibbonsInputs.Attachment(deformer, part, frameAndAccessory.first, frameAndAccessory.second)
        }
        RibbonsInputs.Layer(
            id = layer.source.id.raw,
            tag = layer.semantic.tag.name,
            bounds = boundsList(layer.bounds),
            pixels = layer.opaquePixels,
            kind = ChainKind.valueOf(kind.name),
            meshes = meshes,
            attachment = attachment,
            warpName = tr("model.deformer.clothChain", layer.source.name),
            parameterName = tr("model.parameter.hairChain", RibbonsAlgorithm.TOKEN),
        )
    }
    return RibbonsInputs(
        RibbonsInputs.Measurements(
            layers = layers,
            skirtTargets = skirtTargets,
            impulses = impulses,
            folder = tr("model.group.physics"),
            swayLabel = tr("model.physics.clothChain", RibbonsAlgorithm.TOKEN),
            bounceLabel = tr("model.physics.clothBounce", RibbonsAlgorithm.TOKEN),
        ),
        rawContext,
    ).context()
}

internal fun creatureSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    meshesByLayer: Map<String, List<String>>,
    targetIds: Set<String>,
    impulses: List<String>,
    rawContext: ModifierAlgorithmContext,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), cache)
    val skeletonEnabled = config.rigEdits.skeleton?.enabled == true
    val layers = context.analysis.layers.mapNotNull { layer ->
        val kind = HairKind.partOf(layer)?.takeIf { layer.opaquePixels > 0 } ?: return@mapNotNull null
        val meshes = meshesByLayer[layer.source.id.raw].orEmpty().filter { it in targetIds }
        val attachment = if (meshes.isEmpty()) null else {
            val (deformer, part, frameAndAccessory) = chainPartAttachment(layer, context, skeletonEnabled)
            CreatureInputs.Attachment(listOf(deformer), part, frameAndAccessory.first, frameAndAccessory.second)
        }
        CreatureInputs.Layer(
            id = layer.source.id.raw,
            tag = layer.semantic.tag.name,
            bounds = boundsList(layer.bounds),
            pixels = layer.opaquePixels,
            kind = ChainKind.valueOf(kind.name),
            meshes = meshes,
            attachment = attachment,
            warpName = tr("model.deformer.partChain", layer.source.name),
            parameterName = tr("model.parameter.hairChain", CreatureAlgorithm.TOKEN),
        )
    }
    return CreatureInputs(
        CreatureInputs.Measurements(
            layers = layers,
            impulses = impulses,
            folder = tr("model.group.physics"),
            swayLabel = tr("model.physics.partChain", CreatureAlgorithm.TOKEN),
            bounceLabel = tr("model.physics.partBounce", CreatureAlgorithm.TOKEN),
        ),
        rawContext,
    ).context()
}

internal fun hairLegacySourceInputsImpl(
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
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val pivotCanvas = context.faceRig.coordinateSpace.toCanvas(context.faceRig.centerX, context.faceRig.mouthLineY)
    val pivot = ScaffoldHead.Point(pivotCanvas.first, pivotCanvas.second)
    val headBounds = toModelBounds(context.head)
    val chinY = context.face.bottom
    fun tuningFor(plane: HairLegacyMotion.Plane, t: RigTuning) = when (plane) {
        HairLegacyMotion.Plane.FRONT -> HairLegacyMotion.Tuning(t.frontHairTurn, t.frontHairTilt, t.frontHairPerspective, t.frontHairSway, t.frontHairCurl, t.hairRollHold)
        HairLegacyMotion.Plane.BACK -> HairLegacyMotion.Tuning(t.backHairTurn, t.backHairTilt, 0f, t.backHairSway, t.backHairCurl, t.hairRollHold)
    }
    val defaults = RigTuning()
    val planes = linkedMapOf<HairLegacyMotion.Plane, HairLegacyInputs.Source>()
    context.frontHair?.let { frame ->
        planes[HairLegacyMotion.Plane.FRONT] = HairLegacyInputs.Source(
            HairLegacyMotion.Frame(toModelBounds(frame), headBounds, pivot, chinY),
            tuningFor(HairLegacyMotion.Plane.FRONT, config.rigTuning),
            tuningFor(HairLegacyMotion.Plane.FRONT, defaults),
        )
    }
    context.backHair?.let { frame ->
        planes[HairLegacyMotion.Plane.BACK] = HairLegacyInputs.Source(
            HairLegacyMotion.Frame(toModelBounds(frame), headBounds, pivot, chinY),
            tuningFor(HairLegacyMotion.Plane.BACK, config.rigTuning),
            tuningFor(HairLegacyMotion.Plane.BACK, defaults),
        )
    }
    val parameters = buildList {
        if (frontHairSway) {
            add(HairLegacyInputs.parameter(HairLegacyMotion.Plane.FRONT, tr("model.parameter.hairFront")))
        }
        if (backHairSway) {
            add(HairLegacyInputs.parameter(HairLegacyMotion.Plane.BACK, tr("model.parameter.hairBack")))
        }
    }
    val byLayer = context.analysis.layers.associateBy { it.source.id.raw }
    val neutralByDrawable = materialBase.drawables.associate { it.id.raw to it.mesh }
    val targets = linkedMapOf<String, HairLegacyInputs.Target>()
    for ((targetId, layerId) in targetLayers) {
        val layer = byLayer[layerId]?.takeIf { it.opaquePixels > 0 } ?: continue
        val plane = when (layer.semantic.tag) {
            SemanticTag.FRONT_HAIR -> HairLegacyMotion.Plane.FRONT
            SemanticTag.BACK_HAIR -> HairLegacyMotion.Plane.BACK
            else -> continue
        }
        if (plane !in planes) continue
        val swayEnabled = if (plane == HairLegacyMotion.Plane.FRONT) frontHairSway else backHairSway
        targets[targetId] = HairLegacyInputs.Target(
            plane = plane,
            follow = parentId(targetId, plane.follow),
            sway = if (swayEnabled) parentId(targetId, plane.sway) else null,
            head = parentId(targetId, ScaffoldHead.headId),
            earlierBinding = earlierBinding,
            activeTurnAxes = HairLegacyMotion.turnAxes,
            fittedFace = parentId(targetId, "DeformFaceFit"),
            neutralMesh = primaryByLayer[layerId]?.let { neutralByDrawable[it] }?.let { HairLegacyInputs.meshIdentity(RigIrMapper.drawableMeshToIr(it)) },
        )
    }
    return HairLegacyInputs.capture(HairLegacyInputs.Input(
        planes = planes,
        targets = targets,
        parameters = parameters,
        physicsFolderName = tr("model.group.physics"),
    ))
}

internal fun hairChainsSourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    meshesByLayer: Map<String, List<String>>,
    targetIds: Set<String>,
    frontHairSway: Boolean,
    backHairSway: Boolean,
    expressionInputs: List<String>,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val pivotCanvas = context.faceRig.coordinateSpace.toCanvas(context.faceRig.centerX, context.faceRig.mouthLineY)
    val head = HairFollowMotion.Head(toModelBounds(context.head), pivotCanvas.first, pivotCanvas.second, context.face.bottom)
    val planes = linkedMapOf<String, HairChainsInputs.Plane>()
    context.frontHair?.let { frame ->
        planes["Front"] = HairChainsInputs.Plane(
            frame = toModelBounds(frame),
            follow = "DeformHairFrontFollow",
            sway = "DeformHairFrontPhysics".takeIf { frontHairSway },
            part = "PartHairFront",
        )
    }
    context.backHair?.let { frame ->
        planes["Back"] = HairChainsInputs.Plane(
            frame = toModelBounds(frame),
            follow = "DeformHairBackFollow",
            sway = "DeformHairBackPhysics".takeIf { backHairSway },
            part = "PartHairBack",
        )
    }
    val hairLayers = context.analysis.layers.filter { layer ->
        layer.opaquePixels > 0 && (layer.semantic.tag == SemanticTag.FRONT_HAIR || layer.semantic.tag == SemanticTag.BACK_HAIR)
    }
    val pairCandidates = hairLayers.filter { layer ->
        layer.semantic.side == Side.LEFT || layer.semantic.side == Side.RIGHT
    }.mapNotNull { layer ->
        val planeName = if (layer.semantic.tag == SemanticTag.FRONT_HAIR) "Front" else "Back"
        val plane = planes[planeName] ?: return@mapNotNull null
        val parent = DeformerId(plane.sway ?: plane.follow)
        ScaffoldPairs.Layer(
            layer.source.id.raw, layer.source.name, layer.semantic.tag.name, layer.semantic.side,
            context.rigLayer(layer).bounds, parent.raw, plane.frame, plane.part,
        )
    }
    val paired = ScaffoldPairs.build(pairCandidates, emptySet(), { tr("model.deformer.pair", it) })
        .flatMapTo(HashSet()) { it.layerIds }
    val layers = hairLayers.mapNotNull { layer ->
        val planeName = if (layer.semantic.tag == SemanticTag.FRONT_HAIR) "Front" else "Back"
        if (planeName !in planes) return@mapNotNull null
        val kind = HairKind.of(layer)?.let { ChainKind.valueOf(it.name) }
        val meshes = meshesByLayer[layer.source.id.raw].orEmpty().filter { it in targetIds }
        HairChainsInputs.Layer(
            sourceId = layer.source.id.raw,
            plane = planeName,
            bounds = toModelBounds(context.rigLayer(layer).bounds),
            pixels = layer.opaquePixels,
            kind = kind,
            shading = layer.semantic.role == PartRole.SHADOW || layer.semantic.role == PartRole.HIGHLIGHT,
            paired = layer.source.id.raw in paired,
            meshes = meshes,
            warpName = tr("model.deformer.hairChain", layer.source.name),
            parameterName = tr("model.parameter.hairChain", HairChainsAlgorithm.NAME_TOKEN),
        )
    }
    val physicsLabels = listOf(
        "model.physics.hairChain",
        "model.physics.hairBounce",
        "model.physics.clothChain",
        "model.physics.clothBounce",
        "model.physics.partChain",
        "model.physics.partBounce",
    ).associateWith { tr(it, HairChainsAlgorithm.NAME_TOKEN) }
    return HairChainsInputs(
        head = head,
        eyeY = context.faceRig.eyeLineY,
        radiusX = context.faceRig.radiusX,
        radiusY = context.faceRig.radiusY,
        planes = planes,
        layers = layers,
        physicsFolder = tr("model.group.physics"),
        physicsLabels = physicsLabels,
        expressionInputs = expressionInputs,
    ).context()
}

internal fun mouthLegacySourceInputsImpl(
    analysis: PipelineAnalysis,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, ClassifiedLayer>,
    primaryByLayer: Map<String, String>,
    scaffoldContext: ModifierAlgorithmContext,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val tuning = config.rigTuning
    val mouthTags = setOf(
        SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN, SemanticTag.MOUTH_CLOSE,
        SemanticTag.TOOTH_T, SemanticTag.TOOTH_B, SemanticTag.TONGUE,
    )
    val layers = targetLayers.entries.mapNotNull { (id, original) ->
        val layer = context.rigLayer(original)
        if (layer.semantic.tag !in mouthTags) return@mapNotNull null
        val tag = layer.semantic.tag.name
        val aperture = RigBuilder.mouthApertureFor(layer) ?: layer.bounds
        val frame = context.parentAndFrame(original, config).second
        val maskSource = layer.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) &&
            !layer.source.clipped && layer.semantic.role == null
        id to MouthLegacyInputs.Layer(
            canonical = primaryByLayer[original.source.id.raw] ?: id,
            tag = tag,
            side = io.github.psd2live.algorithms.binding.Side.valueOf(layer.semantic.side.name),
            variant = layer.semantic.variant,
            frame = toModelBounds(frame),
            aperture = toModelBounds(aperture),
            bounds = toModelBounds(layer.bounds),
            preset = (config.layerOverrides[original.source.id.raw]?.type ?: original.semantic.type) == LayerType.PRESET,
            opacity = layer.source.opacity,
            originalMask = null,
            maskSource = maskSource,
        )
    }.toMap()
    val motion = MouthFittedInputs.Fallback(
        curve = if (config.mouthShape == "custom") config.mouthCurve else MouthCurve.preset(config.mouthShape),
        exactClose = false,
        closedNarrow = tuning.mouthClosedNarrow,
        formWiden = tuning.mouthFormWiden,
        seam = tuning.mouthSeam,
        smileBase = tuning.mouthSmileBase,
        smile = tuning.mouthSmile,
    )
    return MouthLegacyInputs(
        layers = layers,
        motion = motion,
        teethFade = tuning.teethFade,
        closedMouth = context.hasClosedMouth,
        formName = tr("model.parameter.mouthForm"),
        openName = tr("model.parameter.mouthOpen"),
        groupName = tr("model.group.mouth"),
        scaffold = scaffoldContext,
    ).encode()
}

internal fun mouthCheekLidSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, String>,
    parameterNames: Map<String, String>,
    parentId: (String, String) -> String,
): ModifierAlgorithmContext {
    val smile = eyeSmileSourceInputsImpl(analysis, atlas, config, cache, targetLayers, parameterNames, parentId)
    val byLayerId = analysis.layers.associateBy { it.source.id.raw }
    val carriers = buildJsonObject {
        for ((id, layerId) in targetLayers) {
            val layer = byLayerId[layerId] ?: continue
            putJsonObject(id) {
                put("id", id)
                put("name", tr("model.deformer.meshShape", layer.source.name))
            }
        }
    }
    return ModifierAlgorithmContext(
        values = buildJsonObject {
            put("schema", "mouth-cheek-lid/1")
            put("source", smile.values)
            put("carriers", carriers)
        },
        resources = smile.resources,
    )
}

internal fun mouthJawSourceInputsImpl(
    analysis: PipelineAnalysis,
    atlas: PackedAtlas,
    config: PipelineConfig,
    cache: PreviewMeshCache,
    targetLayers: Map<String, ClassifiedLayer>,
    primaryByLayer: Map<String, String>,
    providers: Map<String, String>,
): ModifierAlgorithmContext {
    val context = RigBuilder.rigContext(analysis, config, cache, neutralScaffold = true)
    val fitted = context.fittedMouth(config)
    val fit = fitted?.source?.fit
    val mouthBox = analysis.layers.firstOrNull {
        it.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) && it.semantic.role == null
    }?.bounds ?: analysis.anchors.face
    val originX = fit?.originX ?: mouthBox.centerX
    val originY = fit?.originY ?: mouthBox.centerY
    val axisX = fit?.axisX ?: 1f
    val axisY = fit?.axisY ?: 0f
    val width = fit?.width ?: mouthBox.width.coerceAtLeast(1f)
    val opening = fit?.opening ?: (mouthBox.height / width).coerceAtLeast(0.05f)
    val chin = fitted?.chin ?: 0.6f
    val reach = if (config.recipe.base("mouth") === RigModules.MOUTH_FITTED) {
        config.recipe.baseValue("mouth", "reach") / 100f
    } else 1f
    val targetsJson = buildJsonObject {
        for ((id, layer) in targetLayers) {
            val (parent, frame) = context.parentAndFrame(layer, config)
            putJsonObject(id) {
                put("frame", JsonArray(listOf(frame.left, frame.top, frame.right, frame.bottom).map(::JsonPrimitive)))
                put("nose", layer.semantic.tag == SemanticTag.NOSE)
                put("parent", parent?.raw?.let(::JsonPrimitive) ?: JsonNull)
            }
        }
    }
    val seeds = emptyMap<String, ResolvedPart>()
    val unitScale = MeshResolution.unitScale(config, context.analysis.source)
    val raw = ScaffoldMeshContext.capture(targetLayers.values.distinctBy { it.source.id }.map { layer ->
        val layerId = layer.source.id.raw
        val placement = atlas.placementByLayerId[layerId]
        val rawMesh = if (placement != null && layerId in seeds) {
            val (_, frame) = context.parentAndFrame(layer, config)
            rawMeshFromSeedOrGrid(
                layer, placement, atlas, frame, context.headSpaceFor(layer, config),
                config, cache, unitScale, seeds,
            )
        } else {
            val data = RigBuilder.fittedMouthSourceMesh(layer, context, config, atlas, cache)
            ScaffoldMesh.RawMesh(data.rigPositions, data.mesh.uvs, data.mesh.indices)
        }
        ScaffoldMeshContext.Material(
            primaryByLayer.getValue(layerId),
            layerId,
            rawMesh,
            ScaffoldMesh.Geometry.Zero,
        )
    })
    return ModifierAlgorithmContext(
        values = buildJsonObject {
            put("schema", "mouth-jaw/1")
            putJsonObject("providers") {
                for ((k, v) in providers) put(k, v)
            }
            put("targets", targetsJson)
            put("fit", JsonArray(listOf(originX, originY, axisX, axisY, width, opening).map(::JsonPrimitive)))
            put("chin", chin)
            put("reach", reach)
        },
        resources = raw.resources,
    )
}
