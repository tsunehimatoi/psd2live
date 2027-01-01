/**
 * Source context builders for skin-clip, see-through, expression, cheek, gloom, eye, and brow rig modifiers.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.CheekSource
import io.github.psd2live.algorithms.binding.EyeAftershockAlgorithm
import io.github.psd2live.algorithms.binding.EyeGazeLidAlgorithm
import io.github.psd2live.algorithms.binding.GloomInputs
import io.github.psd2live.algorithms.binding.ScaffoldFramesContext
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.modifier.source.RigStaticSourceCollector
import io.github.psd2live.document.LayerGroup
import io.github.psd2live.document.PartRole
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RuntimeFeature
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.settings.BaseChoice
import io.github.psd2live.document.settings.ModuleChoice
import io.github.psd2live.document.settings.RigModule
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.RigRecipe
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal fun RigModifierSource.skinClipContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val clips = sourceClips
    fun bounds(layer: ClassifiedLayer) =
        JsonArray(listOf(layer.bounds.left, layer.bounds.top, layer.bounds.right, layer.bounds.bottom).map(::JsonPrimitive))
    val layers = layersById
    return ModifierAlgorithmContext(buildJsonObject {
        put("schema", "skin-clip/1")
        putJsonArray("faces") {
            analysis.layers.sortedBy { it.source.order }.filter { it.semantic.tag == SemanticTag.FACE }.forEach { layer ->
                primaryByLayer[layer.source.id.raw]?.let { id -> add(buildJsonObject { put("id", id); put("bounds", bounds(layer)) }) }
            }
        }
        putJsonObject("overlays") {
            for ((mesh, layerId) in layersByMesh) {
                val layer = layers[layerId] ?: continue
                if (layerId !in clips && (layer.semantic.tag == SemanticTag.FACE_DETAIL ||
                        layer.semantic.tag == SemanticTag.FRONT_HAIR && layer.semantic.role == PartRole.SHADOW)
                ) put(mesh, bounds(layer))
            }
        }
        put("already_active", JsonArray(instance.targets.filter { target ->
            relevantBefore(instance, target).any { it.type == "face.skin-clip" }
        }.map { JsonPrimitive(it.id) }))
    })
}

internal fun RigModifierSource.seeThroughContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val layers = layersById
    // Coverage depends only on source pixels and semantics. Expand against the live model in the plugin.
    val sourceMeshes = layersByMesh.keys.map { Drawable(DrawableId(it), it, null, BlendMode.Normal, emptyList(), null, null) }
    val candidates = SeeThroughLayers.candidates(
        materialBase.copy(drawables = sourceMeshes), config.alphaThreshold, analysis.source.groups,
    ) {
        layers[layersByMesh[it.raw]]?.takeIf { layer -> RigBuilder.inferredGroup(layer, analysis.anchors) == LayerGroup.HEAD }
    }
    return ModifierAlgorithmContext(buildJsonObject {
        put("schema", "see-through/1")
        put("eyes", instance.type == "eye.see-through")
        put("name_pattern", tr("model.drawable.seeThrough", "{meshName}"))
        put("draw_order_step", config.drawOrderStep)
        put("inverted_masks", config.runtimeTarget.supports(RuntimeFeature.ReversedMask))
        // The native rig supports nested masks; target-specific loss is reported by the exporters.
        put("composite_masks", true)
        putJsonArray("candidates") {
            candidates.forEach { candidate ->
                add(buildJsonObject {
                    put("original", candidate.original); put("eyes", candidate.eyes)
                    put("bangs", JsonArray(candidate.bangs.map(::JsonPrimitive)))
                })
            }
        }
        put(
            "earlier_owners",
            Json.encodeToJsonElement(
                ListSerializer(RigModifierInstance.serializer()),
                activeBefore(instance).filter {
                    RigLegacyBindings.find(it.type)?.seeThrough == true ||
                        isPackagedAuthorContext(it, setOf("eye.see-through", "brow.see-through"))
                },
            ),
        )
    })
}

internal fun RigModifierSource.isPackagedAuthorContext(instance: RigModifierInstance, contracts: Set<String>): Boolean {
    val plugin = instance.plugin ?: return false
    if (ModifierPluginStore.shared.packages().any { pkg ->
            pkg.reference == plugin && pkg.manifest.algorithms.any {
                it.type == instance.type && it.version == instance.version && it.authorContext in contracts
            }
        }
    ) return true
    return contracts.any { alias ->
        val artifact = BundledAlgorithmArtifacts.find(alias, instance.version) ?: return@any false
        plugin.id == artifact.manifest.id && artifact.manifest.algorithms.any {
            it.type == instance.type && it.version == instance.version && alias in it.aliases
        }
    }
}

internal fun RigModifierSource.expressionIdsImpl(instance: RigModifierInstance) = instance.targets.mapNotNullTo(linkedSetOf()) {
    expressionLayers[layersByMesh[it.id]]?.let { layer -> ParameterId(layer.parameter) }
}

internal fun RigModifierSource.expressionParametersImpl(instance: RigModifierInstance): List<Parameter> {
    val ids = expressionIds(instance)
    if (ids.isEmpty()) return emptyList()
    val standardIds = StandardParameters.all.mapTo(HashSet()) { it.id }
    val collisions = ids.intersect(standardIds)
    val standard = if (collisions.isEmpty()) emptyList() else standardExpressionParameters.filter { it.id in collisions }
    val fittedAxes = setOf(StandardParameters.EYE_L_OPEN, StandardParameters.EYE_R_OPEN, StandardParameters.MOUTH_OPEN)
    // The previous generator-backed path preferred an existing chain declaration to a same-name expression.
    val hair = if (collisions.any { it !in fittedAxes } && ids.any { it !in standardIds && it.raw.startsWith("ParamHair") })
        expressionHairParameters.filter { it.id in ids } else emptyList()
    val reserved = standardIds + hair.map { it.id }
    val parameters = standard + hair + expressionCatalog.parameters.map(RigIrMapper::parameterFromIr).filter { it.id in ids && it.id !in reserved }
    return RigIrMapper.parametersToIr(materialBase.copy(parameters = parameters))
}

private fun RigModifierSource.expressionStandardIds(instance: RigModifierInstance): Set<ParameterId> =
    expressionIds(instance).intersect(StandardParameters.all.mapTo(HashSet()) { it.id })

internal fun RigModifierSource.expressionSourceParametersImpl(instance: RigModifierInstance): List<Parameter> {
    val ids = expressionIds(instance) - expressionStandardIds(instance)
    return RigIrMapper.parametersToIr(materialBase.copy(parameters = expressionCatalog.parameters.map(RigIrMapper::parameterFromIr).filter { it.id in ids }))
}

internal fun RigModifierSource.expressionContextImpl(
    instance: RigModifierInstance,
    requireUpstreamStandards: Boolean = false,
): ModifierAlgorithmContext = ModifierAlgorithmContext(
    buildJsonObject {
        put("schema", "expression/1")
        put("folder", tr("model.group.custom"))
        if (requireUpstreamStandards) put("requiredParameters", JsonArray(expressionStandardIds(instance).map { JsonPrimitive(it.raw) }))
        putJsonObject("layers") {
            expressionLayers.forEach { (id, layer) ->
                putJsonObject(id) {
                    put("parameter", layer.parameter)
                    layer.switchId?.let { put("switch", it) }
                }
            }
        }
        put("meshes", JsonObject(layersByMesh.mapValues { JsonPrimitive(it.value) }))
        putJsonObject("opacity") { analysis.layers.forEach { put(it.source.id.raw, it.source.opacity.coerceIn(0f, 1f)) } }
        put(
            "chain_owners",
            Json.encodeToJsonElement(
                ListSerializer(RigModifierInstance.serializer()),
                activeBefore(instance).filter { RigModifierChains.kinds(it.type).isNotEmpty() },
            ),
        )
    },
    resources = mapOf(
        "parameters" to ModifierAlgorithmResource(
            RigIrBinary.encode(
                RigIR(
                    Canvas(1f, 1f),
                    if (requireUpstreamStandards) expressionSourceParameters(instance) else expressionParameters(instance),
                ),
            ),
        ),
    ),
)

private fun RigModifierSource.priorMoodStrength(instance: RigModifierInstance, contract: String): Float? =
    activeBefore(instance).lastOrNull {
        it.type == contract || isPackagedAuthorContext(it, setOf(contract))
    }?.let { RigLegacyBindings.values(it.copy(type = contract))["strength"] ?: 100f }

/** Tracks the artist put on an ordinary mesh, without those that applied modifiers left there. */
private fun RigModifierSource.ownChannels(drawable: Drawable): Map<FormChannel, KeyformGrid<ChannelValue>> {
    val applied = stack.appliedChannels[drawable.id.raw].orEmpty().mapTo(HashSet()) { it.name }
    return drawable.channelGrids.gridsByChannel.filterKeys { it.name !in applied }
}

internal fun RigModifierSource.cheekContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val priorCheek = priorMoodStrength(instance, "expression.cheek")
    val priorGloom = priorMoodStrength(instance, "expression.gloom")
    val materialById = materialBase.drawables.associateBy { it.id.raw }
    val targets = instance.targets.mapNotNull { target ->
        val layerId = layersByMesh[target.id] ?: return@mapNotNull null
        val layer = layersById[layerId] ?: return@mapNotNull null
        val tag = layer.semantic.tag
        val role = layer.semantic.role
        val kind = when {
            tag == SemanticTag.FACE_DETAIL && role == PartRole.BLUSH -> CheekSource.LayerKind.BLUSH
            tag == SemanticTag.FACE -> CheekSource.LayerKind.FACE
            tag == SemanticTag.NOSE -> CheekSource.LayerKind.NOSE
            tag == SemanticTag.EARS -> CheekSource.LayerKind.EARS
            tag == SemanticTag.FACE_DETAIL && role != PartRole.HIGHLIGHT -> CheekSource.LayerKind.FACE_DETAIL
            else -> CheekSource.LayerKind.OTHER
        }
        val baseDrawable = primaryByLayer[layerId]?.let(materialById::get)
        val generatedMultiply = baseDrawable != null && FormChannel.MULTIPLY_COLOR in ownChannels(baseDrawable)
        target.id to CheekSource.Layer(kind, priorCheek, priorGloom, generatedMultiply)
    }.toMap()
    return CheekSource(
        hasFace = analysis.layers.any { it.semantic.tag == SemanticTag.FACE },
        parameterName = tr("model.parameter.cheek"),
        folderName = tr("model.group.face"),
        targets = targets,
    ).context()
}

internal fun RigModifierSource.lidFadeContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val upstream = activeBefore(instance).map {
        ModifierUpstreamCapability(it.type, it.type, it.version, it.targets, it.id, it.config)
    }
    return RigBuilder.lidFadeSourceInputs(analysis, eyeConfig(instance), meshCache, targetLayers).withUpstream(upstream)
}

internal fun RigModifierSource.eyeSquashContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val fitted = resolveFittedEyeBase(instance)
    val scaffold = provider(instance)
    return RigBuilder.eyeSquashSourceInputs(analysis, atlas, eyeConfig(instance), meshCache, targetLayers) { target, deformer ->
        val owner = if (ScaffoldFramesContext.owns(deformer)) scaffold else (fitted ?: instance)
        RigSourceModifiers.deformerId(owner, target, deformer)
    }
}

internal fun RigModifierSource.eyeSubParentId(instance: RigModifierInstance): (String, String) -> String {
    val scaffold = provider(instance)
    return { target, deformer -> RigSourceModifiers.deformerId(scaffold, target, deformer) }
}

internal fun RigModifierSource.eyeModuleParameterNames(vararg modules: RigModule): Map<String, String> =
    modules.flatMap { it.defines }.associate { it.id to tr(it.nameKey) }

internal fun RigModifierSource.eyeFittedContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext =
    RigFittedEyeSource.captureTransition(this, instance)

internal fun RigModifierSource.eyeLegacyContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val scaffold = provider(instance)
    val names = StandardParameters.all
        .filter { it.id in RigLegacyBindings.spec("eye/legacy").parameters }
        .associate { it.id.raw to it.name }
    return RigStaticSourceCollector.eyeLegacySourceInputs(
        analysis, atlas, sourceConfig(), meshCache, scaffoldContext(scaffold),
        primaryByLayer, layersByMesh, instance.targets.map { it.id }, names,
    )
}

private fun RigModifierSource.resolveFittedEyeBase(instance: RigModifierInstance): RigModifierInstance? {
    val baseId = instance.config["dependencies"]?.jsonObject?.get("eye/fitted")?.jsonPrimitive?.content
        ?: instance.config["base"]?.jsonPrimitive?.content
    val base = if (baseId != null) {
        // An applied base left the stack; only its capability still describes it.
        stack.instances.firstOrNull { it.id == baseId } ?: activeBefore(instance).firstOrNull { it.id == baseId }
    } else {
        activeBefore(instance).lastOrNull {
            isFittedEyeInstance(it) && it.config["scaffold"] == instance.config["scaffold"]
        }
    } ?: return null
    val fitted = base.type == "eye/fitted" || (base.type == "eye" && (base.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted")
    return base.takeIf { fitted }
}

internal fun RigModifierSource.eyeConfig(instance: RigModifierInstance): PipelineConfig {
    if (instance.type == RigSourceModifiers.EYE) {
        return if ((instance.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted") fittedEyeConfig(instance) else sourceConfig()
    }
    val base = resolveFittedEyeBase(instance) ?: return sourceConfig()
    return fittedEyeConfig(base)
}

internal fun RigModifierSource.fittedEyeConfig(base: RigModifierInstance): PipelineConfig {
    val scaffold = provider(base)
    val corrections = WorkspaceSettingsCodec.decodeRecipe(scaffold.config["corrections"])
    val eyeVersion = if (base.type == "eye/fitted") base.version else 3
    return sourceConfig().copy(
        recipe = RigRecipe(
            modern = true,
            bases = mapOf("eye" to BaseChoice("eye/fitted", eyeVersion)),
            modules = RigModules.modules.associate { it.id to ModuleChoice(false) },
            moves = corrections.moves,
            eyeParts = corrections.eyeParts,
        ),
    )
}

internal fun RigModifierSource.eyeWideContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.eyeWideSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.eyeSmileContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val names = eyeModuleParameterNames(RigModules.EYE_SMILE)
    return RigStaticSourceCollector.eyeSmileSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, names, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.eyeEmotionContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val names = eyeModuleParameterNames(RigModules.EYE_EMOTION)
    return RigStaticSourceCollector.eyeSmileSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, names, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.eyeGazeLidContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val names = eyeModuleParameterNames(RigModules.EYE_GAZE_LID)
    val source = RigStaticSourceCollector.eyeSmileSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, names, eyeSubParentId(instance),
    )
    val scaffold = provider(instance)
    val representative = instance.targets.firstOrNull()?.id.orEmpty()
    val carriers = mapOf(Side.LEFT to "L", Side.RIGHT to "R").entries.associate { (side, code) ->
        RigSourceModifiers.deformerId(scaffold, representative, ScaffoldHead.gazeId(side)) to code
    }
    return EyeGazeLidAlgorithm.context(source, carriers, tr("model.deformer.meshShape", "{meshName}"))
}

internal fun RigModifierSource.eyeHighlightContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.eyeHighlightSourceInputs(
        analysis, eyeConfig(instance), meshCache, targetLayers, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.eyeAftershockContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val names = eyeModuleParameterNames(RigModules.EYE_AFTERSHOCK)
    val source = RigStaticSourceCollector.eyeSmileSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, names, eyeSubParentId(instance),
    )
    return EyeAftershockAlgorithm.context(
        source,
        tr("model.group.physics"),
        listOf(tr("model.physics.eyeLBounce"), tr("model.physics.eyeRBounce")),
    )
}

private fun RigModifierSource.browFrameConfig(): PipelineConfig = sourceConfig()

internal fun RigModifierSource.browFittedContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val scaffold = provider(instance)
    val eye = activeBefore(instance).lastOrNull {
        (it.type == "eye/fitted" || (it.type == "eye" && (it.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted")) &&
            it.config["scaffold"]?.jsonPrimitive?.content == scaffold.id
    }
    val upstream = buildList {
        add(ModifierUpstreamCapability(
            "rig.scaffold", scaffold.type, scaffold.version, scaffold.targets,
            scaffold.id, scaffold.config, scaffold.outputAliases, scaffold.plugin,
        ))
        eye?.let {
            add(ModifierUpstreamCapability(
                "eye/fitted", it.type, it.version, it.targets,
                it.id, it.config, it.outputAliases, it.plugin,
            ))
        }
    }
    return RigStaticSourceCollector.browFittedSourceInputs(
        analysis, atlas, eye?.let(::fittedEyeConfig) ?: sourceConfig(), meshCache, scaffold.id, targetLayers, primaryByLayer, eye?.id, upstream,
        browFrameConfig(),
    )
}

internal fun RigModifierSource.browLegacyContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    return RigStaticSourceCollector.browLegacySourceInputs(
        analysis, sourceConfig(), meshCache, targetLayers, eyeSubParentId(instance),
    )
}

internal fun RigModifierSource.browLidContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val scaffold = instance.config["scaffold"]
    val base = instance.config["base"]?.jsonPrimitive?.content
    val brow = activeBefore(instance).singleOrNull { it.id == base }
        ?: activeBefore(instance).lastOrNull { it.type == "brow/fitted" && it.config["scaffold"] == scaffold }
        ?: instance.takeIf { it.type == RigSourceModifiers.BROW }
    val browMeshes = brow?.targets?.filter { it.kind == "mesh" }?.map { it.id }.orEmpty()
    return RigStaticSourceCollector.browLidSourceInputs(
        analysis, atlas, eyeConfig(instance), meshCache, targetLayers, primaryByLayer, browMeshes, eyeSubParentId(instance),
    )
}

private fun RigModifierSource.isFittedEyeInstance(instance: RigModifierInstance): Boolean =
    instance.type == "eye/fitted" ||
        (instance.type == RigSourceModifiers.EYE && (instance.config["mode"]?.jsonPrimitive?.content ?: "fitted") == "fitted")

internal fun RigModifierSource.browBlinkContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val scaffold = instance.config["scaffold"]
    val eyeProvider = activeBefore(instance).lastOrNull {
        isFittedEyeInstance(it) && it.config["scaffold"] == scaffold
    }?.id
    return RigStaticSourceCollector.browBlinkSourceInputs(
        analysis, atlas, activeRecipeConfig(instance), meshCache, targetLayers, eyeProvider, eyeSubParentId(instance),
        browFrameConfig(),
    )
}

internal fun RigModifierSource.browShapeContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val scaffold = instance.config["scaffold"]
    val eyeProvider = activeBefore(instance).lastOrNull {
        isFittedEyeInstance(it) && it.config["scaffold"] == scaffold
    }?.id
    return RigBuilder.browShapeSourceInputs(
        analysis, atlas, activeRecipeConfig(instance), meshCache, targetLayers, eyeProvider, eyeSubParentId(instance),
        browFrameConfig(),
    ).encode()
}

internal fun RigModifierSource.browSpringContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val targetLayers = instance.targets.mapNotNull { t -> layersByMesh[t.id]?.let { t.id to it } }.toMap()
    val scaffold = instance.config["scaffold"]
    val eyeProvider = activeBefore(instance).lastOrNull {
        isFittedEyeInstance(it) && it.config["scaffold"] == scaffold
    }?.id
    val shapeProvider = activeBefore(instance).lastOrNull {
        (it.type == "brow.shape" || isPackagedAuthorContext(it, setOf("brow.shape"))) &&
            it.config["scaffold"] == scaffold && it.config["base"] == instance.config["base"]
    }?.id
    val kept = activeBefore(instance).plus(instance).flatMapTo(HashSet()) {
        val mode = it.config["mode"]?.jsonPrimitive?.content ?: "fitted"
        val contracts = when (it.type) {
            "eye" -> listOf(if (mode == "fitted") "eye/fitted" else "eye/legacy")
            "brow" -> buildList {
                add(if (mode == "fitted") "brow/fitted" else "brow/legacy")
                if (it.config["shape"]?.jsonPrimitive?.booleanOrNull == true) add("brow.shape")
                if (it.config["spring"]?.jsonPrimitive?.booleanOrNull == true) add("brow.spring")
            }
            "face" -> listOf(if (mode == "fitted") RigLegacyBindings.FITTED_FACE else "face/legacy")
            "body" -> listOf("body/legacy")
            "hair" -> listOf("hair/legacy")
            else -> listOf(
                RigLegacyBindings.find(it.type)?.type
                    ?: if (isPackagedAuthorContext(it, setOf("brow.shape"))) "brow.shape"
                    else if (isPackagedAuthorContext(it, setOf("brow.spring"))) "brow.spring"
                    else it.type,
            )
        }
        contracts.flatMap { contract -> RigLegacyBindings.find(contract)?.parameters.orEmpty() }
    }
    val cfg = activeRecipeConfig(instance, browBeforeFaceOnly = true)
    return RigBuilder.browSpringSourceInputs(
        analysis, atlas, cfg, meshCache, targetLayers, kept, eyeProvider, shapeProvider, eyeSubParentId(instance),
        { part -> provider(instance).outputId("shared/part:$part") },
        browFrameConfig(),
    ).encode()
}

internal fun RigModifierSource.gloomContextImpl(instance: RigModifierInstance): ModifierAlgorithmContext {
    val priorCheek = priorMoodStrength(instance, "expression.cheek")
    val priorGloom = priorMoodStrength(instance, "expression.gloom")
    val materialById = materialBase.drawables.associateBy { it.id.raw }
    val layers = LinkedHashMap<String, GloomInputs.Layer>()
    val neutral = LinkedHashMap<String, Mesh>()
    for (target in instance.targets) {
        val layerId = layersByMesh[target.id] ?: continue
        val layer = layersById[layerId] ?: continue
        val tag = layer.semantic.tag
        val role = layer.semantic.role
        val skin = tag == SemanticTag.FACE || tag == SemanticTag.NOSE || tag == SemanticTag.EARS ||
            (tag == SemanticTag.FACE_DETAIL && role != PartRole.HIGHLIGHT)
        val cheekWarmth = when {
            tag == SemanticTag.FACE_DETAIL && role == PartRole.BLUSH -> 0.3f
            tag == SemanticTag.FACE || tag == SemanticTag.NOSE -> 0.06f
            tag == SemanticTag.EARS -> 0.05f
            else -> 0f
        }
        layers[target.id] = GloomInputs.Layer(
            skin = skin,
            highlight = role == PartRole.HIGHLIGHT,
            cheekWarmth = cheekWarmth,
            precedingCheekStrength = priorCheek,
            precedingGloomStrength = priorGloom,
        )
        val baseDrawable = primaryByLayer[layerId]?.let(materialById::get)
        neutral[target.id] = if (baseDrawable != null) {
            RigIrMapper.meshToIr(baseDrawable.copy(channelGrids = ChannelGrids(ownChannels(baseDrawable)))).copy(
                id = target.id, name = target.id, parent = null, geometry = null, offsets = null, shapes = emptyList(),
            )
        } else {
            Mesh(target.id, target.id, null, geometry = null, offsets = null)
        }
    }
    return GloomInputs(
        applies = analysis.layers.any { it.semantic.tag == SemanticTag.FACE },
        parameterName = tr("model.parameter.gloom"),
        groupName = tr("model.group.face"),
        layers = layers,
        neutral = neutral,
    ).context()
}
