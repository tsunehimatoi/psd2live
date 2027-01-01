/**
 * Source context builders for body, face, depth-turn, outfit, hair, and folded part rig modifiers.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.LegacyBodyInputs
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.ScaffoldMesh
import io.github.psd2live.algorithms.binding.ScaffoldMeshContext
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.bodyMotion
import io.github.psd2live.core.modifier.source.ModifierParameterContext
import io.github.psd2live.core.modifier.source.RigStaticSourceCollector
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.settings.BaseChoice
import io.github.psd2live.document.settings.ModuleChoice
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.RigRecipe
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun RigModifierSource.bodyContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val specInstance = if (RigLegacyBindings.find(instance.type) != null) instance else instance.copy(type = "body/legacy")
    val tuning = RigLegacyBindings.tuning(specInstance, RigTuning()).bodyMotion()
    val context = scaffoldContext(scaffold)
    val torso = requireNotNull(scaffoldTorsos[scaffold]) { "Body requires captured scaffold measurements" }
    val native = RigBuilder.rigContext(analysis, sourceConfig().copy(meshOnly = false, generateDeformers = true), meshCache)
    val byId = native.deformers.associateBy { it.id }
    val poses = native.deformers.filterIsInstance<Deformer.Warp>().filter { warp ->
        warp.geometryGrid?.axes?.any { it.parameterId == StandardParameters.ANGLE_Y } == true &&
            generateSequence(warp.parent) { byId[it]?.parent }.any { it == DeformerId(ScaffoldHead.rotationId) }
    }.map(RigIrMapper::deformerToIr)
    val pitch = if (poses.any { it.id == ScaffoldHead.headId }) {
        ModifierAlgorithmResource(RigIrBinary.encode(RigIR(Canvas(0f, 0f), emptyList(), deformers = poses)))
    } else null
    return LegacyBodyInputs.capture(
        context,
        torso,
        tuning,
        StandardParameters.all.filter { it.id in RigBodyModifier.parameters }.associate { it.id.raw to it.name },
        linkedMapOf(
            "ParamGroupFace" to tr("model.group.face"),
            "ParamGroupEyes" to tr("model.group.eyes"),
            "ParamGroupBrows" to tr("model.group.brows"),
            "ParamGroupMouth" to tr("model.group.mouth"),
            "ParamGroupBody" to tr("model.group.body"),
            "ParamGroupPhysics" to tr("model.group.physics"),
        ),
        pitch,
    )
}

internal fun RigModifierSource.faceLegacyContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val context = scaffoldContext(scaffold)
    val specInstance = if (RigLegacyBindings.find(instance.type) != null) instance else instance.copy(type = "face/legacy")
    val tuning = RigLegacyBindings.tuning(specInstance, RigTuning())
    val strength = RigLegacyBindings.strength(specInstance)
    val ids = RigLegacyBindings.spec("face/legacy").parameters
    val names = StandardParameters.all.filter { it.id in ids }.map { it.name }
    return RigStaticSourceCollector.faceLegacySourceInputs(
        analysis, sourceConfig(), meshCache, context, strength, tuning, names,
    )
}

internal fun RigModifierSource.faceFittedContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val context = scaffoldContext(scaffold)
    val specInstance = if (RigLegacyBindings.find(instance.type) != null) instance else instance.copy(type = RigLegacyBindings.FITTED_FACE)
    val tuning = RigLegacyBindings.tuning(specInstance, RigTuning())
    val strength = RigLegacyBindings.strength(specInstance)
    val ids = RigLegacyBindings.spec(RigLegacyBindings.FITTED_FACE).parameters
    val names = StandardParameters.all.filter { it.id in ids }.map { it.name }
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val upstream = listOf(
        ModifierUpstreamCapability(
            "rig.scaffold", scaffold.type, scaffold.version, scaffold.targets,
            scaffold.id, scaffold.config, scaffold.outputAliases, scaffold.plugin,
        ),
    )
    return RigStaticSourceCollector.faceFittedSourceInputs(
        analysis, depthTurnConfig(instance, specInstance, tuning, strength), meshCache, context, targetLayers, primaryByLayer,
        strength, tuning, names, upstream,
    )
}

internal fun RigModifierSource.depthTurnContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val context = scaffoldContext(scaffold)
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.depthTurnSourceInputs(
        analysis, depthTurnConfig(instance), meshCache, context, targetLayers, primaryByLayer,
    )
}

private fun RigModifierSource.depthTurnConfig(
    instance: RigModifierInstance,
    specInstance: RigModifierInstance = instance,
    tuning: RigTuning = RigLegacyBindings.tuning(specInstance, RigTuning()),
    strength: Float = RigLegacyBindings.strength(specInstance),
): PipelineConfig = activeRecipeConfig(
    instance,
    extraFace = specInstance,
    tuningOverride = tuning,
    strengthOverride = strength,
)

internal fun RigModifierSource.activeRecipeConfig(
    instance: RigModifierInstance,
    extraFace: RigModifierInstance? = null,
    tuningOverride: RigTuning? = null,
    strengthOverride: Float? = null,
    browBeforeFaceOnly: Boolean = false,
): PipelineConfig {
    val scaffold = provider(instance)
    val preceding = activeBefore(instance).filter { it.config["scaffold"]?.jsonPrimitive?.content == scaffold.id }
    val corrections = WorkspaceSettingsCodec.decodeRecipe(scaffold.config["corrections"])
    val depthId = RigModules.FACE_DEPTH_TURN.id
    val faceChoice = preceding.lastOrNull { it.type == RigLegacyBindings.FITTED_FACE || it.type == "face" || it.type == depthId }
    val areas = RigModules.areas
    val bases = areas.associate { area ->
        val candidateChosen = preceding.lastOrNull { prev ->
            RigLegacyBindings.find(prev.type)?.let { it.isBase && it.area == area.id } == true || prev.type == area.id
        } ?: instance.takeIf {
            (it.type == area.id || it.type.startsWith("${area.id}.")) &&
                it.config["scaffold"]?.jsonPrimitive?.content == scaffold.id
        }
        val chosen = if (browBeforeFaceOnly && area.id == "brow" && candidateChosen != null && faceChoice != null &&
            preceding.indexOf(candidateChosen) > preceding.indexOf(faceChoice)
        ) null else candidateChosen
        val base = when {
            chosen == null -> area.legacy.id
            chosen.type == area.id || chosen.type.startsWith("${area.id}.") -> {
                val mode = chosen.config["mode"]?.jsonPrimitive?.content ?: when (area.id) { "hair" -> "chains"; "body" -> "legacy"; else -> "fitted" }
                val candidate = "${area.id}/$mode"
                if (candidate == RigLegacyBindings.FITTED_FACE) area.legacy.id
                else if (RigLegacyBindings.find(candidate) != null) candidate else area.legacy.id
            }
            chosen.type == RigLegacyBindings.FITTED_FACE -> area.legacy.id
            else -> chosen.type
        }
        val specType = when {
            chosen == null -> base
            chosen.type == "face" && base == area.legacy.id &&
                (chosen.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted" -> RigLegacyBindings.FITTED_FACE
            chosen.type == area.id -> base
            else -> chosen.type
        }
        area.id to BaseChoice(
            base,
            chosen?.version ?: area.legacy.version,
            chosen?.let { RigLegacyBindings.values(it.copy(type = specType)) }.orEmpty(),
        )
    }
    val modules = RigModules.modules.associate { module ->
        val chosen = when {
            module.id == depthId && extraFace != null -> extraFace
            module.id == depthId -> preceding.lastOrNull { it.type == depthId }
                ?: faceChoice?.takeIf { it.type == RigLegacyBindings.FITTED_FACE || (it.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted" }
            else -> preceding.lastOrNull { it.type == module.id }
        }
        val moduleSpecType = if (chosen?.type == "face") depthId else chosen?.type
        module.id to ModuleChoice(
            chosen != null,
            chosen?.version ?: module.version,
            chosen?.let { RigLegacyBindings.values(it.copy(type = requireNotNull(moduleSpecType))) }.orEmpty(),
        )
    }
    val partTypes = setOf("eye", "brow", "mouth", "face", "body", "hair")
    val tuning = tuningOverride ?: preceding.fold(RigTuning()) { acc, prev ->
        val tuningType = when {
            RigLegacyBindings.find(prev.type) != null -> prev.type
            prev.type in partTypes -> {
                val mode = prev.config["mode"]?.jsonPrimitive?.content ?: when (prev.type) { "hair" -> "chains"; "body" -> "legacy"; else -> "fitted" }
                val candidate = "${prev.type}/$mode"
                if (RigLegacyBindings.find(candidate) != null) candidate else "${prev.type}/legacy"
            }
            else -> null
        }
        if (tuningType != null) RigLegacyBindings.tuning(prev.copy(type = tuningType), acc) else acc
    }
    val headStrength = strengthOverride ?: faceChoice?.let(RigLegacyBindings::strength) ?: 1f
    return sourceConfig().copy(
        headTurnStrength = headStrength,
        rigTuning = tuning,
        recipe = RigRecipe(
            modern = true,
            bases = bases,
            modules = modules,
            moves = corrections.moves,
            eyeParts = corrections.eyeParts,
        ),
    )
}

internal fun RigModifierSource.neckContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.neckSourceInputs(
        analysis, atlas, sourceConfig(), meshCache, targetLayers, primaryByLayer, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.bustContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val context = scaffoldContext(scaffold)
    val torso = requireNotNull(scaffoldTorsos[scaffold]) { "Bust requires captured scaffold measurements" }
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.bustSourceInputs(
        analysis, sourceConfig(), meshCache, context, torso, materialBase, targetLayers, primaryByLayer,
    )
}

internal fun RigModifierSource.armSwingContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val context = scaffoldContext(scaffold)
    val torso = requireNotNull(scaffoldTorsos[scaffold]) { "Arm swing requires captured scaffold measurements" }
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.armSwingSourceInputs(
        context, torso, targetLayers, primaryByLayer, skeletonMeshes.intersect(targetLayers.keys),
    )
}

private fun RigModifierSource.precedingExpressionIds(instance: RigModifierInstance): List<String> =
    activeBefore(instance).filter {
        RigLegacyBindings.find(it.type)?.expressionToggles == true || isPackagedAuthorContext(it, setOf("expression.toggles"))
    }.flatMap { expressionIds(it).map(ParameterId::raw) }

private fun RigModifierSource.sharedOutfitTargets(instance: RigModifierInstance, otherType: String): Set<String> {
    val targetIds = instance.targets.mapTo(HashSet()) { it.id }
    val scaffold = instance.config["scaffold"]
    return stack.instances.asSequence()
        .filter { it.enabled && it.type == otherType && it.config["scaffold"] == scaffold }
        .flatMap { it.targets.asSequence() }
        .map { it.id }
        .filterTo(HashSet()) { it in targetIds }
}

private fun RigModifierSource.outfitMeshContext(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val allMeshes = ScaffoldMeshContext.decodeRawMeshes(sourceScaffoldContext(scaffold).resources.getValue("source_meshes"))
    val materials = instance.targets.mapNotNull { layersByMesh[it.id] }.distinct().mapNotNull { layerId ->
        val canonical = primaryByLayer[layerId] ?: return@mapNotNull null
        val raw = allMeshes[canonical] ?: return@mapNotNull null
        ScaffoldMeshContext.Material(layerId, layerId, raw, ScaffoldMesh.Geometry.Zero)
    }
    val meshes = ScaffoldMeshContext.capture(materials).resources.getValue("source_meshes")
    return ModifierAlgorithmContext(resources = mapOf("source_meshes" to meshes))
}

internal fun RigModifierSource.skirtContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext =
    RigStaticSourceCollector.skirtSourceInputs(
        analysis, sourceConfig(), meshCache, meshesByLayer, instance.targets.mapTo(HashSet()) { it.id },
        sharedOutfitTargets(instance, "outfit.ribbons"), precedingExpressionIds(instance), outfitMeshContext(instance),
    ).withChainLabels()

internal fun RigModifierSource.ribbonsContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext =
    RigStaticSourceCollector.ribbonsSourceInputs(
        analysis, sourceConfig(), meshCache, meshesByLayer, instance.targets.mapTo(HashSet()) { it.id } - skeletonMeshes,
        sharedOutfitTargets(instance, "outfit.skirt"), precedingExpressionIds(instance), outfitMeshContext(instance),
    ).withChainLabels()

internal fun RigModifierSource.creatureContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext =
    RigStaticSourceCollector.creatureSourceInputs(
        analysis, sourceConfig(), meshCache, meshesByLayer, instance.targets.map { it.id }.toSet() - skeletonMeshes,
        precedingExpressionIds(instance), outfitMeshContext(instance),
    ).withChainLabels()

internal fun RigModifierSource.hairLegacyParametersImpl(instance: RigModifierInstance): List<Parameter> {
    val scaffold = provider(instance)
    val frontHairSway = scaffold.config["frontHairSway"]?.jsonPrimitive?.boolean ?: true
    val backHairSway = scaffold.config["backHairSway"]?.jsonPrimitive?.boolean ?: true
    return buildList {
        if (frontHairSway) add(Parameter(StandardParameters.HAIR_FRONT.raw, tr("model.parameter.hairFront"), -1f, 1f, 0f))
        if (backHairSway) add(Parameter(StandardParameters.HAIR_BACK.raw, tr("model.parameter.hairBack"), -1f, 1f, 0f))
    }
}

internal fun RigModifierSource.hairLegacyContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val tuning = RigLegacyBindings.tuning(instance.copy(type = "hair/legacy"), RigTuning())
    val frontHairSway = scaffold.config["frontHairSway"]?.jsonPrimitive?.boolean ?: true
    val backHairSway = scaffold.config["backHairSway"]?.jsonPrimitive?.boolean ?: true
    val earlierBinding = activeBefore(instance).any { it.type == "hair/legacy" || it.type == "hair" }
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.hairLegacySourceInputs(
        analysis, sourceConfig().copy(rigTuning = tuning), meshCache, materialBase, targetLayers, primaryByLayer,
        { targetId, canonical -> RigSourceModifiers.deformerId(scaffold, targetId, canonical) },
        earlierBinding, frontHairSway, backHairSway,
    )
}

private fun ModifierAlgorithmContext.withChainLabels(): ModifierAlgorithmContext = ModifierAlgorithmContext(
    JsonObject(values + ("chain_labels" to buildJsonObject {
        for (word in listOf("Front", "Side", "Back", "Ahoge", "Tail", "Skirt", "Ribbon", "Pendant", "Ear", "AnimalTail", "Wing", "L", "C", "R", "Y")) {
            put(word, tr("model.chain.$word"))
        }
        put("segment", tr("model.chain.segment", "{segment}"))
    })),
    resources,
    upstream,
)

internal fun RigModifierSource.hairChainsContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val frontHairSway = scaffold.config["frontHairSway"]?.jsonPrimitive?.boolean ?: true
    val backHairSway = scaffold.config["backHairSway"]?.jsonPrimitive?.boolean ?: true
    return RigStaticSourceCollector.hairChainsSourceInputs(
        analysis, sourceConfig(), meshCache, meshesByLayer, instance.targets.mapTo(HashSet()) { it.id },
        frontHairSway, backHairSway, precedingExpressionIds(instance),
    ).withChainLabels()
}

private fun mouthParameterI18n() = ModifierParameterContext.i18n(
    mapOf(
        "ParamMouthForm" to tr("model.parameter.mouthForm"),
        "ParamMouthOpenY" to tr("model.parameter.mouthOpen"),
    ),
).toJsonElement()

private fun RigModifierSource.foldPartContext(
    instance: RigModifierInstance,
    mode: String,
    baseContext: ModifierAlgorithmContext,
    subBuilders: List<Pair<String, Pair<String, (RigModifierInstance) -> ModifierAlgorithmContext>>>,
    includeSubConfigs: Boolean = true,
): ModifierAlgorithmContext {
    val extraResources = LinkedHashMap<String, ModifierAlgorithmResource>(baseContext.resources)
    val subContexts = buildJsonObject {
        for ((flag, entry) in subBuilders) {
            if (ModifierPartConfig.enabled(instance.config, flag)) {
                val (subType, builder) = entry
                val subCtx = builder(partChild(instance, subType))
                put(subType, subCtx.values)
                for ((resKey, resVal) in subCtx.resources) {
                    extraResources["sub:$subType:$resKey"] = resVal
                }
            }
        }
    }
    val subConfigs = instance.config["subConfigs"]?.jsonObject
    val values = buildJsonObject {
        put("mode", mode)
        put("base_context", baseContext.values)
        if (includeSubConfigs && subConfigs != null && subConfigs.isNotEmpty()) put("sub_configs", subConfigs)
        else if (!includeSubConfigs && subConfigs != null) put("sub_configs", subConfigs)
        if (subContexts.isNotEmpty()) put("sub_contexts", subContexts)
        put(ModifierParameterI18n.CONTEXT_KEY, mouthParameterI18n())
    }
    return ModifierAlgorithmContext(values, extraResources, baseContext.upstream)
}

internal fun RigModifierSource.eyePartContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
    val baseContext = if (mode == "fitted") {
        eyeFittedContext(instance.copy(type = "eye/fitted", version = 3))
    } else {
        eyeLegacyContext(instance.copy(type = "eye/legacy", version = 2))
    }
    val subs = if (mode == "fitted") listOf(
        "wide" to ("eye.wide" to ::eyeWideContext),
        "smile" to ("eye.smile" to ::eyeSmileContext),
        "emotion" to ("eye.emotion" to ::eyeEmotionContext),
        "gazeLid" to ("eye.gaze-lid" to ::eyeGazeLidContext),
        "highlight" to ("eye.highlight" to ::eyeHighlightContext),
        "lidFade" to ("eye.lid-fade" to ::lidFadeContext),
        "squash" to ("eye.squash" to ::eyeSquashContext),
        "aftershock" to ("eye.aftershock" to ::eyeAftershockContext),
    ) else emptyList()
    return foldPartContext(instance, mode, baseContext, subs, includeSubConfigs = false)
}

internal fun RigModifierSource.browPartContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
    val baseContext = if (mode == "fitted") browFittedContext(instance) else browLegacyContext(instance)
    val subs = if (mode == "fitted") listOf(
        "shape" to ("brow.shape" to ::browShapeContext),
        "spring" to ("brow.spring" to ::browSpringContext),
        "blink" to ("brow.blink" to ::browBlinkContext),
        "lidCoupling" to ("brow.lid-coupling" to ::browLidContext),
    ) else emptyList()
    return foldPartContext(instance, mode, baseContext, subs, includeSubConfigs = false)
}

internal fun RigModifierSource.facePartContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
    val baseContext = if (mode == "fitted") faceFittedContext(instance) else faceLegacyContext(instance)
    val subs = buildList {
        if (mode == "legacy" && instance.config["depthTurn"]?.jsonPrimitive?.booleanOrNull == true) {
            add("depthTurn" to ("face.depth-turn" to ::depthTurnContext))
        }
        if (instance.config["neck"]?.jsonPrimitive?.booleanOrNull == true) {
            add("neck" to ("face.neck" to ::neckContext))
        }
    }
    return foldPartContext(instance, mode, baseContext, subs, includeSubConfigs = false)
}

internal fun RigModifierSource.bodyPartContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val baseContext = bodyContext(instance.copy(type = "body/legacy"))
    val subs = listOf(
        "bust" to ("body.bust" to ::bustContext),
        "arms" to ("body.arms" to ::armSwingContext),
    )
    return foldPartContext(instance, "legacy", baseContext, subs, includeSubConfigs = false)
}

internal fun RigModifierSource.hairPartContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "chains"
    val baseContext = if (mode == "chains") hairChainsContext(instance) else hairLegacyContext(instance)
    val values = buildJsonObject {
        put("mode", mode)
        put("base_context", baseContext.values)
        put(ModifierParameterI18n.CONTEXT_KEY, mouthParameterI18n())
    }
    return ModifierAlgorithmContext(values, baseContext.resources, baseContext.upstream)
}

internal fun RigModifierSource.mouthPartContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val mode = instance.config["mode"]?.jsonPrimitive?.content ?: "fitted"
    val baseContext = if (mode == "fitted") mouthFittedContext(instance) else mouthLegacyContext(instance)
    val subs = listOf(
        "outline" to (RigModules.MOUTH_OUTLINE.id to ::mouthOutlineContext),
        "vowel" to (RigModules.MOUTH_VOWEL.id to { i: RigModifierInstance -> mouthModuleContext(i, RigModules.MOUTH_VOWEL) }),
        "capture" to (RigModules.MOUTH_CAPTURE.id to { i: RigModifierInstance -> mouthModuleContext(i, RigModules.MOUTH_CAPTURE) }),
        "tongue" to (RigModules.MOUTH_TONGUE.id to { i: RigModifierInstance -> mouthModuleContext(i, RigModules.MOUTH_TONGUE) }),
        "jaw" to (RigModules.MOUTH_JAW.id to ::mouthJawContext),
        "cheekLid" to (RigModules.MOUTH_CHEEK_LID.id to ::mouthCheekLidContext),
        "depth" to (RigModules.MOUTH_DEPTH.id to { i: RigModifierInstance -> mouthModuleContext(i, RigModules.MOUTH_DEPTH) }),
        "spring" to (RigModules.MOUTH_SPRING.id to { i: RigModifierInstance -> mouthModuleContext(i, RigModules.MOUTH_SPRING) }),
    )
    return foldPartContext(instance, mode, baseContext, subs, includeSubConfigs = true)
}

internal fun RigModifierSource.partParameterContextImpl(instance: RigModifierInstance, defaultMode: String): ModifierAlgorithmContext =
    ModifierAlgorithmContext(buildJsonObject {
        put("mode", instance.config["mode"]?.jsonPrimitive?.content ?: defaultMode)
        put(ModifierParameterI18n.CONTEXT_KEY, mouthParameterI18n())
    })

internal fun RigModifierSource.workerBindingContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val spec = RigLegacyBindings.spec(instance.type)
    when {
        spec.expressionToggles -> return expressionContext(instance)
        spec.expressionCheek -> return cheekContext(instance)
        spec.expressionGloom -> return gloomContext(instance)
        spec.type == "eye/fitted" -> return eyeFittedContext(instance)
        spec.type == "eye/legacy" -> return eyeLegacyContext(instance)
        spec.type == "eye.wide" -> return eyeWideContext(instance)
        spec.type == "eye.smile" -> return eyeSmileContext(instance)
        spec.type == "eye.emotion" -> return eyeEmotionContext(instance)
        spec.type == "eye.gaze-lid" -> return eyeGazeLidContext(instance)
        spec.type == "eye.highlight" -> return eyeHighlightContext(instance)
        spec.type == "eye.aftershock" -> return eyeAftershockContext(instance)
        spec.eyeLidFade -> return lidFadeContext(instance)
        spec.eyeSquash -> return eyeSquashContext(instance)
        spec.type == "body/legacy" -> return bodyContext(instance)
        spec.type == "body.bust" -> return bustContext(instance)
        spec.type == "body.arms" -> return armSwingContext(instance)
        spec.type == "face/legacy" -> return faceLegacyContext(instance)
        spec.type == RigLegacyBindings.FITTED_FACE -> return faceFittedContext(instance)
        spec.type == "face.depth-turn" -> return depthTurnContext(instance)
        spec.type == "face.neck" -> return neckContext(instance)
        spec.type == "brow/fitted" -> return browFittedContext(instance)
        spec.type == "brow/legacy" -> return browLegacyContext(instance)
        spec.type == "brow.lid-coupling" -> return browLidContext(instance)
        spec.type == "brow.blink" -> return browBlinkContext(instance)
        spec.browShape -> return browShapeContext(instance)
        spec.browSpring -> return browSpringContext(instance)
        spec.seeThrough -> return seeThroughContext(instance)
        spec.skinClip -> return skinClipContext(instance)
        spec.type == "outfit.skirt" -> return skirtContext(instance)
        spec.type == "outfit.ribbons" -> return ribbonsContext(instance)
        spec.type == "outfit.creature" -> return creatureContext(instance)
        spec.type == "hair/legacy" -> return hairLegacyContext(instance)
        spec.type == "hair/chains" -> return hairChainsContext(instance)
        spec.type == "mouth/fitted" -> return mouthFittedContext(instance)
        spec.type == "mouth/legacy" -> return mouthLegacyContext(instance)
        spec.type == "mouth.outline" -> return mouthOutlineContext(instance)
        spec.type == "mouth.vowel" -> return mouthModuleContext(instance, RigModules.MOUTH_VOWEL)
        spec.type == "mouth.capture" -> return mouthModuleContext(instance, RigModules.MOUTH_CAPTURE)
        spec.type == "mouth.tongue" -> return mouthModuleContext(instance, RigModules.MOUTH_TONGUE)
        spec.type == "mouth.jaw" -> return mouthJawContext(instance)
        spec.type == "mouth.cheek-lid" -> return mouthCheekLidContext(instance)
        spec.type == "mouth.interior-depth" -> return mouthModuleContext(instance, RigModules.MOUTH_DEPTH)
        spec.type == "mouth.spring" -> return mouthModuleContext(instance, RigModules.MOUTH_SPRING)
    }
    error("Unmigrated binding type without worker context: ${instance.type}")
}

internal fun RigModifierSource.partParametersImpl(instance: RigModifierInstance): List<Parameter> {
    val children = ModifierPartConfig.features[instance.type].orEmpty().filterKeys { ModifierPartConfig.enabled(instance.config, it) }
    val expanded = listOf(RigSourceBindingState.expandPart(instance).first()) + children.values.map { partChild(instance, it) }
    val parameters = linkedMapOf<String, Parameter>()
    for (entry in expanded) {
        for (parameter in RigLegacyBindings.definition(RigLegacyBindings.spec(entry.type), this).parameters(entry))
            parameters[parameter.id] = parameter
    }
    return parameters.values.toList()
}

internal fun RigModifierSource.resolveParameterImpl(
    instance: RigModifierInstance,
    before: Parameter,
    declared: Parameter,
): Parameter? {
    if (before.id !in setOf(StandardParameters.EYE_L_OPEN.raw, StandardParameters.EYE_R_OPEN.raw) ||
        before.min != declared.min || before.default != declared.default || before.blend != declared.blend ||
        before.repeat != declared.repeat || before.keys != declared.keys
    ) return null
    val widening = instance.type == "eye.wide" || instance.type == "psd2live.native.core/eye-wide" ||
        (instance.type == RigSourceModifiers.EYE && instance.config["wide"]?.jsonPrimitive?.booleanOrNull == true)
    val inherited = activeBefore(instance).any {
        it.type == "eye.wide" || it.type == "psd2live.native.core/eye-wide" ||
            (it.type == RigSourceModifiers.EYE && it.config["wide"]?.jsonPrimitive?.booleanOrNull == true)
    }
    if (!widening && (!inherited || before.max < declared.max)) return null
    if (before.max < 1f || declared.max < 1f) return null
    return before.copy(max = maxOf(before.max, declared.max))
}
