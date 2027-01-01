/**
 * Immutable source inputs, stage projections, template/scaffold caches, and public dispatchers for rig binding modifiers.
 */
package io.github.psd2live.core.modifier

import io.github.psd2live.algorithms.binding.ExpressionChannels
import io.github.psd2live.algorithms.binding.ScaffoldAlgorithm
import io.github.psd2live.algorithms.binding.ScaffoldParts
import io.github.psd2live.algorithms.binding.ScaffoldPartsContext
import io.github.psd2live.algorithms.binding.TorsoFrame
import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.CharacterAnalyzer
import io.github.psd2live.core.MouthLipLayer
import io.github.psd2live.core.MouthLipLayers
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.PipelineAnalysis
import io.github.psd2live.core.PreviewMeshCache
import io.github.psd2live.core.RigBuildProfile
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigModelIdRemap
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigStageCache
import io.github.psd2live.core.StandardParameters
import io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor
import io.github.psd2live.document.LayerType
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.isEffectivelyVisible
import io.github.psd2live.document.settings.BaseChoice
import io.github.psd2live.document.settings.ModuleChoice
import io.github.psd2live.document.settings.RigModule
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.document.settings.RigRecipe
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import io.github.psd2live.format.model.LandmarkRect
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.util.IdentityWeakCache
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** Immutable source inputs captured with the candidate, never the editor's current selection or a previous output. */
class RigModifierSource(
    val analysis: PipelineAnalysis,
    val atlas: PackedAtlas,
    val config: PipelineConfig,
    val layersByMesh: Map<String, String>,
    private val copiedMeshes: Set<String> = emptySet(),
    internal val materialBase: PuppetModel,
    val meshCache: PreviewMeshCache = PreviewMeshCache(),
    val rawArtwork: SourceArt = analysis.source,
) {
    fun resolveRasters(input: RigIR, outputs: List<ModifierRasterOutput>, checkpoint: () -> Unit): RigIR =
        RigModifierRasterAssets.attach(input, outputs, config, checkpoint)

    private val initialLandmarks by lazy {
        MetaRigLandmarksExtractor.capture(analysis, config, layersByMesh, meshCache)
    }

    /** Rest bounds of the meshes no modifier has moved. Applying one moved its ordinary mesh, so the stack keeps those bounds. */
    private val materialBaseBounds by lazy {
        val applied = if (config.rigEdits.modifierStack == null) emptyMap() else stack.appliedSourceBounds
        MetaRigLandmarksExtractor.meshWorldBounds(RigIrMapper.toIr(materialBase)) +
            applied.mapValues { (_, bounds) -> LandmarkRect(bounds.left, bounds.top, bounds.right, bounds.bottom) }
    }

    private val stageProjections = IdentityWeakCache<RigIR, RigModifierSource>()
    private val rawDefinitionsByKey: Map<Pair<String, Int>, RigModifierDefinition> by lazy {
        RigSourceModifiers.rawDefinitions(this).associateBy { it.type to it.version }
    }

    fun definitionFor(type: String, version: Int): RigModifierDefinition =
        rawDefinitionsByKey.getValue(type to version)

    // Returns a stage-scoped RigModifierSource reflecting live stageIr geometry and MetaRigLandmarks,
    // or `this` identically when no spatial or landmark delta exists upstream.
    fun forStage(stageIr: RigIR): RigModifierSource = stageProjections.getOrPut(stageIr) {
        val baseline = config.rigEdits.landmarks ?: initialLandmarks
        val effectiveIr = if (stageIr.authoring.landmarks != null) stageIr
            else stageIr.copy(authoring = stageIr.authoring.copy(landmarks = baseline))
        val unmodifiedBounds = if (stageIr.authoring.landmarks == null || stageIr.authoring.landmarks == baseline) {
            materialBaseBounds
        } else emptyMap()
        val projectedAnalysis = MetaRigLandmarksExtractor.projectOntoAnalysis(
            analysis, effectiveIr, layersByMesh, baseline, unmodifiedBounds,
        )
        if (projectedAnalysis === analysis) this else RigModifierSource(
            projectedAnalysis, atlas, config, layersByMesh, copiedMeshes, materialBase, meshCache, rawArtwork,
        )
    }

    val skeletonContext by lazy {
        RigBuildProfile.stage("skeleton: frame context") {
            RigBuilder.rigContext(analysis, config.copy(generateDeformers = false), meshCache)
        }
    }
    val physicsOrder: List<String> get() = config.rigEdits.physicsOrder
    val stack by lazy { RigModifierStack.fromJson(requireNotNull(config.rigEdits.modifierStack)) }
    private val appliedCapabilityIds: Set<String> by lazy { stack.appliedCapabilities.mapNotNullTo(HashSet()) { it.id } }

    private val sourceMemoLock = Any()
    val primaryByLayer = layersByMesh.entries.sortedBy { it.key in copiedMeshes }.groupBy { it.value }.mapValues { it.value.first().key }
    // Captured source inputs are immutable; keep these indexes local to this capture.
    internal val layersById by lazy { analysis.layers.associateBy { it.source.id.raw } }
    internal val sourceClips by lazy {
        RigOrdinaryMaterials.clipping(analysis.source, primaryByLayer.entries.associate { it.value to it.key })
    }
    internal val meshesByLayer by lazy { layersByMesh.entries.groupBy({ it.value }, { it.key }) }
    private val projections = IdentityHashMap<PuppetModel, MutableMap<String, PuppetModel>>()

    private fun generated(native: PipelineConfig): BuiltRig {
        RigBuildProfile.count("modifier legacy rig builds")
        if (!native.mouthOutlineEnabled) return RigBuilder.build(analysis, atlas, native, meshCache)
        val prepared = MouthLipLayers.prepare(analysis, native, meshCache)
        val lips = prepared.layers.filter { it.source is MouthLipLayer }
        val pack = { RigBuildProfile.stage("source artwork: outline atlas") { RigModifierRasterAssets.append(atlas, lips, native) } }
        val packed = if (RigStageCache.enabled) meshCache.stages.get("mouth outline atlas", 16,
            listOf(atlas, lips, native.atlas.config), pack) else pack()
        return RigBuilder.build(prepared, packed, native, meshCache)
    }

    private fun generationConfig(
        strength: Float,
        tuning: RigTuning,
        headStrength: Float,
        recipe: RigRecipe,
        outline: RigModifierInstance?,
        featureDisplacement: Boolean,
        frontHairSway: Boolean,
        backHairSway: Boolean,
    ) = sourceConfig().copy(
        bodyStrength = strength, headTurnStrength = headStrength, rigTuning = tuning, recipe = recipe,
        featureDisplacementEnabled = featureDisplacement, mouthOutlineEnabled = outline != null,
        hairSimulationFront = !frontHairSway, hairSimulationBack = !backHairSway,
        mouthThickness = outline?.let { RigLegacyBindings.values(it)["thickness"] } ?: 1.5f,
        mouthColor = outline?.let(RigLegacyBindings::outlineColor))

    fun sourceConfig() = RigModifierPipeline.ordinaryConfig(config).copy(
        meshOnly = false, generateDeformers = true,
        deferRig = false, rigPendingLayerIds = emptySet(), parentOverrides = emptyMap(),
        rigEdits = RigEditOverlay.Empty,
    )

    private data class Template(val model: PuppetModel, val chains: List<RigModifierChains.Binding>)
    private val templates = HashMap<Map<String, JsonObject>, Template>()
    private val transitions = HashMap<Pair<String, ModifierTarget>, Pair<RigModifierChains.Projection, RigModifierChains.Projection>>()
    private val chainProjections = IdentityHashMap<PuppetModel, MutableMap<List<RigModifierChains.Owned>, RigModifierChains.Projection>>()

    private val sourceArtworkSnapshotV1: SourceArtworkViewV1 by lazy {
        val snapshots = analysis.layers
            .sortedBy { it.source.order }
            .map { layer ->
                val raw = layer.source
                val width = (layer.bounds.right - layer.bounds.left).coerceAtLeast(0f)
                val height = (layer.bounds.bottom - layer.bounds.top).coerceAtLeast(0f)
                val tags = buildList {
                    add(layer.semantic.tag.name)
                    if (layer.semantic.side != Side.NONE) add("side:${layer.semantic.side.name}")
                    layer.semantic.role?.let { add("role:${it.name}") }
                }
                val anchorX = if (layer.centroidX.isFinite() && layer.opaquePixels > 0) layer.centroidX
                    else layer.bounds.left + width * 0.5f
                val anchorY = if (layer.centroidY.isFinite() && layer.opaquePixels > 0) layer.centroidY
                    else layer.bounds.top + height * 0.5f
                SourceLayerSnapshotV1(
                    layerId = raw.id.raw,
                    name = raw.name,
                    bounds = SourceLayerBoundsV1(
                        left = layer.bounds.left,
                        top = layer.bounds.top,
                        width = width,
                        height = height,
                    ),
                    semanticTags = tags,
                    parentId = raw.groupPath.takeIf { it.isNotBlank() },
                    opacity = raw.opacity.coerceIn(0f, 1f),
                    visible = rawArtwork.isEffectivelyVisible(raw),
                    anchorX = anchorX,
                    anchorY = anchorY,
                )
            }
        SourceArtworkViewV1(
            abiVersion = SourceArtworkAbiV1.ABI_VERSION,
            canvasWidth = rawArtwork.widthPx.coerceAtLeast(0),
            canvasHeight = rawArtwork.heightPx.coerceAtLeast(0),
            layers = snapshots,
        )
    }

    /** Packages [sourceArtworkSnapshotV1] as a standalone [ModifierAlgorithmContext] under `source_artwork/1`. */
    fun sourceArtworkContext(): ModifierAlgorithmContext = sourceArtworkSnapshotV1.toContext()

    // Stage-scoped source_artwork/1 snapshot reflecting live upstream stageIr geometry and landmarks.
    fun sourceArtworkContext(stageIr: RigIR): ModifierAlgorithmContext {
        val baseline = config.rigEdits.landmarks ?: initialLandmarks
        val effectiveIr = if (stageIr.authoring.landmarks != null) stageIr
            else stageIr.copy(authoring = stageIr.authoring.copy(landmarks = baseline))
        val unmodifiedBounds = if (stageIr.authoring.landmarks == null || stageIr.authoring.landmarks == baseline) {
            materialBaseBounds
        } else emptyMap()
        return MetaRigLandmarksExtractor.projectSourceArtworkViewV1(
            effectiveIr, sourceArtworkSnapshotV1, layersByMesh, baseline, unmodifiedBounds,
        ).toContext()
    }

    internal val expressionLayers by lazy {
        analysis.layers.mapNotNull { layer ->
            val override = config.layerOverrides[layer.source.id.raw]
            val type = override?.type ?: layer.semantic.type
            val parameter = (override?.parameter ?: layer.semantic.parameter).trim()
            if (type == LayerType.PRESET || parameter.isBlank()) null else layer.source.id.raw to
                ExpressionChannels.Layer(
                    parameter,
                    if (type == LayerType.SWITCH) override?.switchId ?: layer.semantic.switchId else null,
                )
        }.toMap()
    }

    internal val expressionCatalog by lazy {
        ExpressionChannels.catalog(expressionLayers.values.toList(), staggered = true)
    }

    internal val standardExpressionParameters by lazy {
        // The v1 source recipe used default bases with no widening or extra mouth reach.
        // Hair chains replaced a legacy sway axis only when that side had source artwork.
        val layout = analysis.calibration ?: analysis
        val hair = layout.layers.filter { it.opaquePixels > 0 }.mapTo(hashSetOf()) { it.semantic.tag }
        StandardParameters.all.filterNot {
            (it.id == StandardParameters.HAIR_FRONT && SemanticTag.FRONT_HAIR in hair) ||
                (it.id == StandardParameters.HAIR_BACK && SemanticTag.BACK_HAIR in hair)
        }
    }

    internal val expressionHairParameters by lazy {
        val recipe = RigRecipe(true, modules = RigModules.modules.associate { it.id to ModuleChoice(it == RigModules.EXPRESSION_TOGGLES) })
        val native = generationConfig(
            1f, RigTuning(), 1f, recipe, null,
            featureDisplacement = false, frontHairSway = true, backHairSway = true,
        )
        RigBuilder.expressionHairParameters(analysis, native, meshCache)
    }

    /** Only the meshes covered by enabled skinning leave their legacy arm/creature generator. */
    internal val skeletonMeshes: Set<String> by lazy {
        val spec = config.rigEdits.skeleton?.takeIf { it.enabled }
        val owns = stack.instances.any { it.type == SkeletonSkinModifier.TYPE && it.enabled } ||
            stack.appliedCapabilities.any { it.type == SkeletonSkinModifier.TYPE }
        if (spec == null || !owns) emptySet() else spec.bones.flatMapTo(hashSetOf()) { it.drawableIds }
    }

    internal val scaffoldTorsos = HashMap<RigModifierInstance, TorsoFrame>()
    private val scaffoldContexts = HashMap<RigModifierInstance, ModifierAlgorithmContext>()
    private val sourceScaffoldContexts = HashMap<RigModifierInstance, ModifierAlgorithmContext>()
    private val phaseContexts = ConcurrentHashMap<Pair<String, List<RigModifierInstance>>, Pair<PipelineConfig, RigBuilder.RigContext>>()

    fun phaseContext(scaffold: RigModifierInstance, preceding: List<RigModifierInstance>): Pair<PipelineConfig, RigBuilder.RigContext> =
        phaseContexts.computeIfAbsent(scaffold.id to preceding) {
            val native = RigFittedMouthModuleSource.nativeConfig(this, scaffold, preceding, null)
            native to RigBuilder.rigContext(analysis, native, meshCache)
        }

    // Delegating public API for cohesive domain context builders in sibling RigSourceModifier*Contexts.kt files.
    fun skinClipContext(instance: RigModifierInstance): ModifierAlgorithmContext = skinClipContextImpl(instance)
    fun seeThroughContext(instance: RigModifierInstance): ModifierAlgorithmContext = seeThroughContextImpl(instance)
    fun expressionIds(instance: RigModifierInstance): LinkedHashSet<ParameterId> = expressionIdsImpl(instance)
    fun expressionParameters(instance: RigModifierInstance): List<Parameter> = expressionParametersImpl(instance)
    fun expressionSourceParameters(instance: RigModifierInstance): List<Parameter> = expressionSourceParametersImpl(instance)
    fun expressionContext(instance: RigModifierInstance, requireUpstreamStandards: Boolean = false): ModifierAlgorithmContext =
        expressionContextImpl(instance, requireUpstreamStandards)
    fun cheekContext(instance: RigModifierInstance): ModifierAlgorithmContext = cheekContextImpl(instance)
    fun lidFadeContext(instance: RigModifierInstance): ModifierAlgorithmContext = lidFadeContextImpl(instance)
    fun eyeSquashContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeSquashContextImpl(instance)
    fun eyeFittedContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeFittedContextImpl(instance)
    fun eyeLegacyContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeLegacyContextImpl(instance)
    fun eyeWideContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeWideContextImpl(instance)
    fun eyeSmileContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeSmileContextImpl(instance)
    fun eyeEmotionContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeEmotionContextImpl(instance)
    fun eyeGazeLidContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeGazeLidContextImpl(instance)
    fun eyeHighlightContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeHighlightContextImpl(instance)
    fun eyeAftershockContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyeAftershockContextImpl(instance)
    fun browFittedContext(instance: RigModifierInstance): ModifierAlgorithmContext = browFittedContextImpl(instance)
    fun browLegacyContext(instance: RigModifierInstance): ModifierAlgorithmContext = browLegacyContextImpl(instance)
    fun browLidContext(instance: RigModifierInstance): ModifierAlgorithmContext = browLidContextImpl(instance)
    fun browBlinkContext(instance: RigModifierInstance): ModifierAlgorithmContext = browBlinkContextImpl(instance)
    fun browShapeContext(instance: RigModifierInstance): ModifierAlgorithmContext = browShapeContextImpl(instance)
    fun browSpringContext(instance: RigModifierInstance): ModifierAlgorithmContext = browSpringContextImpl(instance)
    fun gloomContext(instance: RigModifierInstance): ModifierAlgorithmContext = gloomContextImpl(instance)
    fun bodyContext(instance: RigModifierInstance): ModifierAlgorithmContext = bodyContextImpl(instance)
    fun faceLegacyContext(instance: RigModifierInstance): ModifierAlgorithmContext = faceLegacyContextImpl(instance)
    fun faceFittedContext(instance: RigModifierInstance): ModifierAlgorithmContext = faceFittedContextImpl(instance)
    fun depthTurnContext(instance: RigModifierInstance): ModifierAlgorithmContext = depthTurnContextImpl(instance)
    fun neckContext(instance: RigModifierInstance): ModifierAlgorithmContext = neckContextImpl(instance)
    fun bustContext(instance: RigModifierInstance): ModifierAlgorithmContext = bustContextImpl(instance)
    fun armSwingContext(instance: RigModifierInstance): ModifierAlgorithmContext = armSwingContextImpl(instance)
    fun skirtContext(instance: RigModifierInstance): ModifierAlgorithmContext = skirtContextImpl(instance)
    fun ribbonsContext(instance: RigModifierInstance): ModifierAlgorithmContext = ribbonsContextImpl(instance)
    fun creatureContext(instance: RigModifierInstance): ModifierAlgorithmContext = creatureContextImpl(instance)
    fun eyePartContext(instance: RigModifierInstance): ModifierAlgorithmContext = eyePartContextImpl(instance)
    fun browPartContext(instance: RigModifierInstance): ModifierAlgorithmContext = browPartContextImpl(instance)
    fun facePartContext(instance: RigModifierInstance): ModifierAlgorithmContext = facePartContextImpl(instance)
    fun bodyPartContext(instance: RigModifierInstance): ModifierAlgorithmContext = bodyPartContextImpl(instance)
    fun hairLegacyParameters(instance: RigModifierInstance): List<Parameter> = hairLegacyParametersImpl(instance)
    fun hairLegacyContext(instance: RigModifierInstance): ModifierAlgorithmContext = hairLegacyContextImpl(instance)
    fun hairChainsContext(instance: RigModifierInstance): ModifierAlgorithmContext = hairChainsContextImpl(instance)
    fun hairPartContext(instance: RigModifierInstance): ModifierAlgorithmContext = hairPartContextImpl(instance)
    fun mouthFittedContext(instance: RigModifierInstance): ModifierAlgorithmContext = mouthFittedContextImpl(instance)
    fun mouthLegacyContext(instance: RigModifierInstance): ModifierAlgorithmContext = mouthLegacyContextImpl(instance)
    fun mouthOutlineContext(instance: RigModifierInstance): ModifierAlgorithmContext = mouthOutlineContextImpl(instance)
    fun mouthModuleContext(instance: RigModifierInstance, module: RigModule): ModifierAlgorithmContext =
        mouthModuleContextImpl(instance, module)
    fun mouthCheekLidContext(instance: RigModifierInstance): ModifierAlgorithmContext = mouthCheekLidContextImpl(instance)
    fun mouthJawContext(instance: RigModifierInstance): ModifierAlgorithmContext = mouthJawContextImpl(instance)
    fun mouthPartContext(instance: RigModifierInstance): ModifierAlgorithmContext = mouthPartContextImpl(instance)
    fun partParameterContext(instance: RigModifierInstance, defaultMode: String): ModifierAlgorithmContext =
        partParameterContextImpl(instance, defaultMode)

    fun workerBindingContext(instance: RigModifierInstance): ModifierAlgorithmContext = workerBindingContextImpl(instance)

    fun partParameters(instance: RigModifierInstance): List<Parameter> = partParametersImpl(instance)

    /** Capture sub-features against the same ordered virtual prefix the part executes. */
    internal fun partChild(part: RigModifierInstance, type: String): RigModifierInstance {
        val preceding = activeBefore(part).toMutableList()
        preceding += RigSourceBindingState.expandPart(part).first()
        for ((flag, childType) in ModifierPartConfig.features[part.type].orEmpty()) {
            if (!ModifierPartConfig.enabled(part.config, flag)) continue
            val definitions = BuiltinModifierPlugins.definitions(null).associateBy { it.type }
            val upstream = preceding.flatMap { entry ->
                (setOf(entry.type) + definitions[entry.type]?.provides.orEmpty()).map { capability ->
                    ModifierUpstreamCapability(capability, entry.type, entry.version, entry.targets, entry.id, entry.config)
                }
            }
            val child = ModifierPartConfig.child(part, childType, upstream = upstream)
            require(child.config["scaffold"] == part.config["scaffold"]) { "${part.id}: sub-feature $childType uses a different scaffold" }
            require(child.id != part.id && preceding.none { it.id == child.id }) { "${part.id}: duplicate child identity ${child.id}" }
            val partTargetSet = part.targets.toHashSet()
            require(child.targets.all { it in partTargetSet }) { "${part.id}: sub-feature $childType targets must be covered by the part" }
            synchronized(sourceMemoLock) { activePrefixes[child.id] = preceding.toList() }
            if (childType == type) return child
            preceding += child
        }
        error("${part.id}: disabled sub-feature $type")
    }

    fun scaffoldContext(instance: RigModifierInstance): ModifierAlgorithmContext = synchronized(sourceMemoLock) {
        scaffoldContexts.getOrPut(instance) {
            val source = sourceScaffoldContext(instance)
            val pinned = instance.plugin?.takeIf { it.id.startsWith("builtin.") }
                ?.let { ModifierPluginVersion.parse(it.version, legacy = true) }
            if (pinned == null || pinned >= ModifierPluginVersion.parse("1.0.41")) source
            else {
                val canonical = source.values.getValue("canonical_targets").jsonObject.mapValues { it.value.jsonPrimitive.content }
                val template = scaffold(instance) {}
                // Old packages received the material drawables in their native order.
                val order = materialBase.drawables.mapIndexed { index, drawable -> drawable.id to index }.toMap()
                val nativeOrder = template.drawables.sortedBy { order[it.id] ?: Int.MAX_VALUE }
                ScaffoldAlgorithm.capture(
                    RigIrMapper.toIr(template.copy(drawables = nativeOrder)), RigIrMapper.toIr(materialBase), canonical,
                    source.values.getValue("organization").jsonObject.takeIf { pinned >= ModifierPluginVersion.parse("1.0.37") },
                    source.values.getValue("frames").jsonObject.takeIf { pinned >= ModifierPluginVersion.parse("1.0.38") },
                    source.values.getValue("branches").jsonObject.takeIf { pinned >= ModifierPluginVersion.parse("1.0.40") },
                )
            }
        }
    }

    internal fun sourceScaffoldContext(instance: RigModifierInstance): ModifierAlgorithmContext = synchronized(sourceMemoLock) {
        sourceScaffoldContexts.getOrPut(instance) {
            val organization = ScaffoldPartsContext.capture(analysis.layers.mapNotNull { layer ->
                primaryByLayer[layer.source.id.raw]?.let { id ->
                    ScaffoldParts.Material(id, RigBuilder.scaffoldSlot(layer, analysis.anchors), layer.source.order)
                }
            }, label = { tr(it) })
            val options = instance.config
            val corrections = WorkspaceSettingsCodec.decodeRecipe(options["corrections"])
            val native = sourceConfig().copy(
                bodyStrength = 1f, headTurnStrength = 1f, rigTuning = RigTuning(),
                recipe = RigRecipe.Legacy.copy(moves = corrections.moves, eyeParts = corrections.eyeParts),
                featureDisplacementEnabled = options["featureDisplacement"]?.jsonPrimitive?.boolean ?: false,
                hairSimulationFront = !(options["frontHairSway"]?.jsonPrimitive?.boolean ?: true),
                hairSimulationBack = !(options["backHairSway"]?.jsonPrimitive?.boolean ?: true),
            )
            val structure = RigBuilder.scaffoldSourceInputs(analysis, native, meshCache)
            scaffoldTorsos[instance] = structure.torso
            val sources = instance.targets.associate { target ->
                val layer = layersByMesh.getValue(target.id)
                layer to primaryByLayer.getValue(layer)
            }
            val canonical = instance.targets.associate { it.id to sources.getValue(layersByMesh.getValue(it.id)) }
            ScaffoldAlgorithm.captureSource(
                RigIrMapper.toIr(materialBase), canonical, organization, structure.frames, structure.branches,
                RigBuilder.scaffoldMeshInputs(analysis, atlas, native, meshCache, sources),
            )
        }
    }

    private fun templateKey(state: Map<String, RigModifierInstance>, scaffold: JsonObject): Map<String, JsonObject> {
        val key = state.mapValues { (_, instance) ->
            buildJsonObject {
                // This is an intermediate geometry template, not a modifier-result cache. Pendulums are evaluated separately.
                put("version", instance.version); put("config", JsonObject(instance.config - "scaffold" - "base" - "physics"))
                instance.plugin?.let { put("plugin", Json.encodeToJsonElement(ModifierPluginReference.serializer(), it)) }
            }
        }
        return key + ("rig.scaffold" to scaffold)
    }

    private fun template(
        instances: List<RigModifierInstance>,
        scaffold: JsonObject,
        requester: String = instances.last().type,
    ): Template {
        RigBuildProfile.count("modifier legacy template requests")
        val state = RigSourceBindingState(instances)
        val key = templateKey(state.byType, scaffold)
        return templates.getOrPut(key) {
            // Preview bitmaps and encoded atlas pages are presentation objects recreated on rebuild.
            // Geometry reads classified source pixels and atlas placement, not those objects' identity.
            val sharedKey = listOf(
                analysis.source, analysis.layers, analysis.anchors, analysis.warnings, analysis.calibration,
                atlas.placementByLayerId, atlas.pages.map { it.width to it.height },
                RigModifierPipeline.ordinaryConfig(config), primaryByLayer, key, I18n.currentLanguage,
            )
            val build = { buildTemplate(instances, scaffold, state, requester) }
            if (RigStageCache.enabled) meshCache.stages.get("modifier geometry template", 64, sharedKey, build) else build()
        }
    }

    private fun buildTemplate(
        instances: List<RigModifierInstance>,
        scaffold: JsonObject,
        state: RigSourceBindingState,
        requester: String = instances.last().type,
    ): Template {
        val kept = state.byType.keys.flatMapTo(HashSet()) { RigLegacyBindings.spec(it).parameters }
        val native = RigBuildProfile.stage("modifier legacy template: $requester") {
            generated(nativeBindingConfig(instances, scaffold, state))
        }
        val chains = native.generatedChains.filter { chain -> instances.any { chain.kind in RigModifierChains.kinds(it.type) } }
            .map { RigModifierChains.Binding(it) }
        return finishTemplate(native.puppet, chains, kept, state.byArea.keys)
    }

    private fun nativeBindingConfig(
        instances: List<RigModifierInstance>,
        scaffold: JsonObject,
        state: RigSourceBindingState = RigSourceBindingState(instances),
    ): PipelineConfig {
        val byArea = state.byArea
        val tuning = state.tuning
        val bodyStrength = state.bodyStrength
        val headStrength = state.headStrength
        val recipe = if (instances.none { !it.type.endsWith("/legacy") }) RigRecipe.Legacy else RigRecipe(
            true,
            bases = RigModules.areas.associate { area ->
                val chosen = byArea[area.id]
                val base = chosen?.type?.takeUnless { it == RigLegacyBindings.FITTED_FACE } ?: area.legacy.id
                area.id to BaseChoice(base, chosen?.version ?: area.legacy.version, chosen?.let(RigLegacyBindings::values).orEmpty())
            },
            modules = RigModules.modules.associate { module ->
                val chosen = state.byType[module.id] ?: state.byType[RigLegacyBindings.FITTED_FACE]?.takeIf { module.id == RigModules.FACE_DEPTH_TURN.id }
                module.id to ModuleChoice(chosen != null, chosen?.version ?: module.version, chosen?.let(RigLegacyBindings::values).orEmpty())
            },
        )
        val outline = state.byType[RigModules.MOUTH_OUTLINE.id]
        val corrections = WorkspaceSettingsCodec.decodeRecipe(scaffold["corrections"])
        val correctedRecipe = recipe.copy(moves = corrections.moves, eyeParts = corrections.eyeParts)
        return generationConfig(
            bodyStrength, tuning, headStrength, correctedRecipe, outline,
            scaffold["featureDisplacement"]?.jsonPrimitive?.boolean ?: false,
            scaffold["frontHairSway"]?.jsonPrimitive?.boolean ?: true,
            scaffold["backHairSway"]?.jsonPrimitive?.boolean ?: true,
        )
    }

    private val neutralModels = HashMap<JsonObject, PuppetModel>()

    /** The predecessor of a first legacy binding is the independent scaffold at its material rest pose. */
    private fun neutralInput(provider: RigModifierInstance): PuppetModel = neutralModels.getOrPut(provider.config) {
        val targets = primaryByLayer.values.map { ModifierTarget("mesh", it) }
        val structure = scaffold(provider.copy(targets = targets, plugin = null)) {}
        val geometry = structure.drawables.associateBy { it.id }
        val expression = ExpressionChannels.catalog(expressionLayers.values.toList(), staggered = false)
        val standard = StandardParameters.all
        val standardIds = standard.mapTo(HashSet()) { it.id }
        val model = materialBase.copy(
            parameters = standard + expression.parameters.map(RigIrMapper::parameterFromIr).filterNot { it.id in standardIds },
            deformers = structure.deformers, parts = structure.parts, rootChildren = structure.rootChildren,
            rootPartId = structure.rootPartId,
            drawables = materialBase.drawables.mapNotNull { material ->
                val bound = geometry[material.id] ?: return@mapNotNull null
                val opacity = expressionLayers[layersByMesh[material.id.raw]]?.let {
                    ExpressionChannels.opacity(it, expression.switchKeys)?.let(RigIrMapper::channelGridFromIr)
                }
                material.copy(
                    mesh = bound.mesh, parentDeformerId = bound.parentDeformerId, geometryGrid = bound.geometryGrid,
                    channelGrids = opacity?.let { ChannelGrids(mapOf(FormChannel.OPACITY to it)) } ?: ChannelGrids.Empty,
                )
            },
        ).withDerivedRenderRoot()
        finishTemplate(model, emptyList(), emptySet(), emptySet()).model
    }

    private fun finishTemplate(
        input: PuppetModel,
        chains: List<RigModifierChains.Binding>,
        kept: Set<ParameterId>,
        areas: Set<String>,
    ): Template {
        val dynamic = chains.flatMap { it.native.parameters }
        val model = RigModifierChains.normalize(restricted(input, kept + dynamic), chains)
        val clips = sourceClips
        return Template(
            model.copy(drawables = model.drawables.map { mesh ->
                val layerId = layersByMesh[mesh.id.raw]
                val layer = layersById[layerId]
                val eye = layer?.semantic?.tag in setOf(SemanticTag.IRIDES, SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE)
                val mouth = layer?.semantic?.tag in CharacterAnalyzer.MOUTH_COMPONENT_TAGS + setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)
                val active = eye && "eye" in areas || mouth && "mouth" in areas
                mesh.copy(
                    maskedBy = if ((eye || mouth) && !active) listOfNotNull(clips[layerId]) else mesh.maskedBy,
                    channelGrids = if ((eye || mouth) && !active) ChannelGrids.Empty else mesh.channelGrids,
                    opacity = if ((eye || mouth) && !active) layer?.source?.opacity ?: mesh.opacity else mesh.opacity,
                )
            }),
            chains,
        )
    }

    fun transition(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit): Pair<PuppetModel, PuppetModel> {
        checkpoint()
        val (before, after) = synchronized(sourceMemoLock) {
            transitions.getOrPut(instance.id to target) { transitionProjections(instance, target) }
        }
        checkpoint()
        return before.model to after.model
    }

    internal fun relevantBefore(instance: RigModifierInstance, target: ModifierTarget): List<RigModifierInstance> {
        val provider = provider(instance)
        val spec = RigLegacyBindings.spec(instance.type)
        val appliedIds = appliedCapabilityIds
        val preceding = activeBefore(instance).filter { previous ->
            // Reapplying a base to materialized content treats the earlier base as authored residuals.
            !(spec.isBase && previous.id in appliedIds &&
                RigLegacyBindings.find(previous.type)?.let { it.isBase && it.area == spec.area } == true)
        }
        return preceding.filter { previous ->
            RigLegacyBindings.find(previous.type)?.let { !it.expressionToggles && !it.seeThrough } == true && target in previous.targets &&
                previous.config["scaffold"]?.jsonPrimitive?.content == provider.id
        }
    }

    private fun transitionProjections(instance: RigModifierInstance, target: ModifierTarget): Pair<RigModifierChains.Projection, RigModifierChains.Projection> {
        val relevant = relevantBefore(instance, target)
        val scaffold = provider(instance)
        fun projected(items: List<RigModifierInstance>): RigModifierChains.Projection {
            if (items.isEmpty()) return RigModifierChains.Projection(forTarget(neutralInput(scaffold), target), emptyList())
            val template = template(items, scaffold.config, instance.type)
            val model = forTarget(template.model, target)
            return RigModifierChains.projection(
                model, target, items, template.chains,
                chainProjections.getOrPut(model) { HashMap() }, ::restricted,
            )
        }
        return projected(relevant) to projected(relevant + instance)
    }

    private val activePrefixes = HashMap<String, List<RigModifierInstance>>()
    private var activePrefixCursor = 0
    private var activeAvailable: ArrayList<ModifierCapability>? = null
    private var activeAvailableTargetSets: ArrayList<HashSet<ModifierTarget>>? = null
    private var activeSoFar: ArrayList<RigModifierInstance>? = null

    private fun advanceActivePrefixesLocked(targetIndex: Int) {
        val available = activeAvailable ?: stack.appliedCapabilities.toMutableList().let { ArrayList(it) }.also { activeAvailable = it }
        val availableTargetSets = activeAvailableTargetSets ?: stack.appliedCapabilities.mapTo(ArrayList(available.size + stack.instances.size)) {
            it.targets.toHashSet()
        }.also { activeAvailableTargetSets = it }
        val active = activeSoFar ?: stack.appliedCapabilities.filter { it.id != null }.mapTo(ArrayList(stack.appliedCapabilities.size + stack.instances.size)) {
            RigModifierInstance(
                requireNotNull(it.id), it.type, it.version, it.targets, config = it.config,
                outputAliases = it.outputAliases, plugin = it.plugin,
            )
        }.also { applied ->
            activeSoFar = applied
            // A remaining module captures its applied base again, at the position the base had.
            applied.forEachIndexed { index, instance -> activePrefixes.putIfAbsent(instance.id, applied.take(index)) }
        }
        val registry = RigModifierAlgorithms.registry
        while (activePrefixCursor < targetIndex) {
            val previous = stack.instances[activePrefixCursor]
            activePrefixes.putIfAbsent(previous.id, ArrayList(active))
            if (previous.enabled) {
                val spec = RigLegacyBindings.find(previous.type)
                val requires = spec?.requires.orEmpty()
                val providers = if (requires.isEmpty()) emptyMap() else RigLegacyBindings.providers(previous)
                var missing = false
                for (type in requires) {
                    val providerId = providers[type]
                    val matchingIdx = ArrayList<Int>()
                    for (ai in available.indices) {
                        val cap = available[ai]
                        if (registry.provides(cap, type) && (providerId == null || cap.id == providerId)) {
                            matchingIdx += ai
                        }
                    }
                    if (matchingIdx.isEmpty()) {
                        if (previous.targets.isNotEmpty()) {
                            missing = true
                            break
                        }
                        continue
                    }
                    for (target in previous.targets) {
                        var found = false
                        for (mi in matchingIdx) {
                            if (target in availableTargetSets[mi]) {
                                found = true
                                break
                            }
                        }
                        if (!found) {
                            missing = true
                            break
                        }
                    }
                    if (missing) break
                }
                if (!missing) {
                    active += previous
                    available += previous.capability()
                    availableTargetSets += previous.targets.toHashSet()
                }
            }
            activePrefixCursor++
        }
        if (targetIndex < stack.instances.size) {
            activePrefixes.putIfAbsent(stack.instances[targetIndex].id, ArrayList(active))
        }
    }

    /** Mirror ordered dependency eligibility, so a paused module cannot leak into a later source transition. */
    fun activeBefore(instance: RigModifierInstance): List<RigModifierInstance> = synchronized(sourceMemoLock) {
        activePrefixes[instance.id]?.let { return@synchronized it }
        advanceActivePrefixesLocked(if (instance.id in appliedCapabilityIds) 0 else stack.index(instance.id))
        activePrefixes[instance.id] ?: emptyList()
    }

    private data class PartHierarchyIndex(val parents: Map<PartId, PartId>, val deformers: Map<DeformerId, Deformer>)
    // Source-owned scaffold and template topology is replaced by model copies, never edited in place.
    private val partHierarchyIndexes = IdentityHashMap<PuppetModel, PartHierarchyIndex>()

    fun requiredParts(model: PuppetModel, target: ModifierTarget): Set<PartId> {
        val hierarchy = synchronized(sourceMemoLock) {
            partHierarchyIndexes.getOrPut(model) {
                PartHierarchyIndex(
                    model.parts.flatMap { part -> part.children.filterIsInstance<OrgChild.Part>().map { it.id to part.id } }.toMap(),
                    model.deformers.associateBy { it.id },
                )
            }
        }
        val parents = hierarchy.parents
        val deformers = hierarchy.deformers
        val seeds = ArrayList<PartId>()
        model.parts.singleOrNull { OrgChild.Drawable(DrawableId(target.id)) in it.children }?.id?.let(seeds::add)
        var parent = model.drawables.single { it.id.raw == target.id }.parentDeformerId
        val visited = HashSet<DeformerId>()
        while (parent != null) {
            require(visited.add(parent)) { "Cyclic binding branch" }
            val deformer = deformers.getValue(parent)
            deformer.partId?.let(seeds::add); parent = deformer.parent
        }
        return linkedSetOf<PartId>().apply {
            for (seed in seeds) {
                var part: PartId? = seed
                val seen = HashSet<PartId>()
                while (part != null) { require(seen.add(part)) { "Cyclic binding parts" }; add(part); part = parents[part] }
            }
        }
    }

    fun resolveParameter(
        instance: RigModifierInstance,
        before: Parameter,
        declared: Parameter,
    ): Parameter? = resolveParameterImpl(instance, before, declared)

    private fun restricted(input: PuppetModel, kept: Set<ParameterId>): PuppetModel =
        // The source mouth is open; removing its binding retains the artwork pose at 1.
        RigIrMapper.fromIr(
            io.github.psd2live.algorithms.binding.BindingProjection.retain(
                RigIrMapper.toIr(input), kept.mapTo(HashSet()) { it.raw }, mapOf(StandardParameters.MOUTH_OPEN.raw to 1f),
            ),
        )

    private val sourceScaffolds = HashMap<RigModifierInstance, PuppetModel>()
    private fun scaffold(instance: RigModifierInstance, checkpoint: () -> Unit): PuppetModel {
        checkpoint()
        val result = synchronized(sourceMemoLock) {
            sourceScaffolds.getOrPut(instance) {
                RigIrMapper.fromIr(ScaffoldAlgorithm().buildSource(sourceScaffoldContext(instance), checkpoint))
            }
        }
        checkpoint()
        return result
    }

    private fun forTarget(model: PuppetModel, target: ModifierTarget): PuppetModel {
        val canonical = primaryByLayer.getValue(layersByMesh.getValue(target.id))
        if (canonical == target.id) return model
        return synchronized(sourceMemoLock) {
            projections.getOrPut(model) { HashMap() }.getOrPut(target.id) {
                RigModelIdRemap(drawables = mapOf(DrawableId(canonical) to DrawableId(target.id))).model(model)
            }
        }
    }

    fun hasMesh(id: String) = id in layersByMesh
    fun hasLayer(id: String) = id in layersById

    fun provider(instance: RigModifierInstance): RigModifierInstance {
        val id = instance.config.getValue("scaffold").jsonPrimitive.content
        val position = stack.instances.indexOfFirst { it.id == instance.id }
        val virtualPrefix = synchronized(sourceMemoLock) { activePrefixes[instance.id] }
        require(position >= 0 || virtualPrefix != null || stack.appliedCapabilities.any { it.id == instance.id && it.type == instance.type && it.version == instance.version }) {
            "Unknown modifier: ${instance.id}"
        }
        val preceding = (virtualPrefix ?: stack.instances.take(position.coerceAtLeast(0))).singleOrNull { it.id == id && it.enabled && it.type == RigSourceModifiers.SCAFFOLD }
        val applied = stack.appliedCapabilities.singleOrNull { it.id == id && it.type == RigSourceModifiers.SCAFFOLD }
        val targets = preceding?.targets ?: requireNotNull(applied) { "${instance.id}: binding scaffold $id must precede this modifier" }.targets
        val targetSet = targets.toHashSet()
        require(instance.targets.all { it in targetSet }) { "${instance.id}: scaffold $id does not cover all captured targets" }
        val aliases = preceding?.outputAliases ?: requireNotNull(applied).outputAliases
        require(
            position < 0 && virtualPrefix != null ||
                (preceding?.version ?: applied?.version ?: 1) < 2 && aliases.keys.none { it.startsWith("shared/deformer:") } || instance.targets.toHashSet() == targetSet,
        ) {
            "${instance.id}: shared scaffold $id requires its complete target scope"
        }
        return preceding ?: RigModifierInstance(
            id, RigSourceModifiers.SCAFFOLD, requireNotNull(applied).version, targets,
            config = applied.config, outputAliases = applied.outputAliases, plugin = applied.plugin,
        )
    }

    companion object {
        fun of(model: RigPreviewModel): RigModifierSource {
            val textures = model.modifierAuthorAnalysis ?: model.analysis
            val stack = model.config.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: RigModifierStack()
            return of(stack, textures, model.modifierAuthorAtlas ?: model.atlas, model.config, model.authored.rig)
        }

        /** What the modifiers of [stack] read: the [ordinary] content without the artwork that applied modifiers generated. */
        fun of(
            stack: RigModifierStack,
            analysis: PipelineAnalysis,
            atlas: PackedAtlas,
            config: PipelineConfig,
            ordinary: BuiltRig,
            meshCache: PreviewMeshCache = PreviewMeshCache(),
            artwork: SourceArt = analysis.source,
        ): RigModifierSource {
            val drawn = analysis.layers.filterNot { it.source.id.raw in stack.appliedLayers }
            val read = if (drawn.size == analysis.layers.size) analysis else analysis.copy(
                layers = drawn,
                anchors = if (drawn.none { it.opaquePixels > 0 }) analysis.anchors else CharacterAnalyzer.anchorsFor(drawn),
            )
            return RigModifierSource(
                read, atlas, config, ordinary.layerIdByDrawableId.filterValues { it !in stack.appliedLayers },
                emptySet(), ordinary.puppet, meshCache, artwork,
            )
        }
    }
}
