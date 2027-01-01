package io.github.psd2live.core

import io.github.psd2live.core.recipe.of
import io.github.psd2live.core.recipe.turnStyle
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.algorithms.binding.BrowSpringInputs
import io.github.psd2live.algorithms.binding.BrowShapeInputs
import io.github.psd2live.algorithms.binding.TorsoFrame
import io.github.psd2live.core.RigSourceMeasurements.framedLayers
import io.github.psd2live.algorithms.binding.ScaffoldBody
import io.github.psd2live.algorithms.binding.ScaffoldHead
import io.github.psd2live.algorithms.binding.ScaffoldParts
import io.github.psd2live.core.fit.handles
import io.github.psd2live.core.fit.moved
import io.github.psd2live.rig.model.scalarAt
import io.github.psd2live.rig.model.colorAt
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.document.settings.RigTuning

object RigBuilder {
	internal val bodyWarpId = DeformerId("DeformBodyXY")
	internal val MOUTH_BASE_TAGS = setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN)
	internal val LOWER_LIP_ROLES = setOf(PartRole.LOWER_LIP, PartRole.LOWER_LINE)
	internal val breathWarpId = DeformerId("DeformBodyZBreath")
	internal val headRotationId = DeformerId("DeformHeadRotation")
	internal val headWarpId = DeformerId("DeformHeadContainer")
	internal val faceWarpId = DeformerId("DeformFaceNinePose")
	internal val faceContourId = DeformerId("DeformFaceContour")
	internal val featureDisplacementId = DeformerId("DeformFeatureDisplacement")
	internal val frontHairFollowWarpId = DeformerId("DeformHairFrontFollow")
	internal val frontHairPhysicsWarpId = DeformerId("DeformHairFrontPhysics")
	internal val backHairFollowWarpId = DeformerId("DeformHairBackFollow")
	internal val backHairPhysicsWarpId = DeformerId("DeformHairBackPhysics")
	internal val eyesWarpId = DeformerId("DeformEyes")
	internal val browsWarpId = DeformerId("DeformBrows")
	internal val earsWarpId = DeformerId("DeformEars")

	typealias RigContext = io.github.psd2live.core.RigContext
	typealias FeatureHandle = io.github.psd2live.core.FeatureHandle
	fun featureHandles(analysis: PipelineAnalysis, config: PipelineConfig) : List<FeatureHandle> = featureHandlesImpl(analysis, config)
	fun rigContext(inputAnalysis: PipelineAnalysis, config: PipelineConfig, meshCache: PreviewMeshCache? = null, neutralScaffold: Boolean = false) : RigContext = rigContextImpl(inputAnalysis, config, meshCache, neutralScaffold)
	internal fun ClassifiedLayer.meta() = LayerMeta(source.id.raw, source.name, source.groupPath, source.order, source.bounds,
		semantic, bounds, centroidX, centroidY, opaquePixels)

	fun stagesOf(meshCache: PreviewMeshCache?) : RigStageCache? = stagesOfImpl(meshCache)
	internal fun ClassifiedLayer.riggedIn(anchors: RigAnchors, headSpace: HeadCoordinateSpace): ClassifiedLayer =
		if (inferredGroup(this, anchors) == LayerGroup.HEAD) inHeadSpace(headSpace) else this

	fun riggedLayerIn(layer: ClassifiedLayer, anchors: RigAnchors, headSpace: HeadCoordinateSpace): ClassifiedLayer =
		layer.riggedIn(anchors, headSpace)

	fun generatedMouthLips(analysis: PipelineAnalysis) : Map<String, ClassifiedLayer> = generatedMouthLipsImpl(analysis)
    /** Optional transient input capture lets local algorithms rerun target lowering without rebuilding source geometry. */
	fun build(inputAnalysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, meshCache: PreviewMeshCache? = null,
              onBindingInput: ((() -> PuppetModel) -> Unit)? = null): BuiltRig =
		RigBuildProfile.stage("build: total") {
			if (config.deferRig || config.rigPendingLayerIds.isNotEmpty())
				return@stage buildWithPendingMeshes(inputAnalysis, atlas, config, meshCache)
			val context = RigBuildProfile.stage("build: context") { rigContext(inputAnalysis, config, meshCache) }
			buildWithContext(inputAnalysis, atlas, config, meshCache, context, emptyMap(), onBindingInput)
		}

    /** Generate a raw CLI rig in canvas space, with source mesh poses and no structural scaffold. */
    fun buildSourceWithoutDeformers(input: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig,
                                             meshCache: PreviewMeshCache): BuiltRig = RigBuildProfile.stage("build: source without deformers") {
        require(!config.generateDeformers && !config.meshOnly && config.rigEdits == RigEditOverlay.Empty)
        val context = rigContext(input, config, meshCache)
        buildWithContext(input, atlas, config, meshCache, context, emptyMap(), sourceWithoutDeformers = true)
    }

	fun canBuildMaterials(config: PipelineConfig): Boolean = config.meshOnly && !config.generateDeformers &&
		!config.deferRig && config.rigPendingLayerIds.isEmpty() && !PrimitiveResolution.of(config.rigEdits).active

	/** Trace and bind ordinary source meshes without assembling a semantic rig. */
	fun buildMaterials(input: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig,
	                            meshCache: PreviewMeshCache): BuiltRig = RigBuildProfile.stage("build: ordinary materials") {
		require(canBuildMaterials(config))
		val context = rigContext(input, config, meshCache)
		buildWithContext(input, atlas, config, meshCache, context, emptyMap(), materialsOnly = true)
	}

    /** Preserve the standalone CLI mesh layout from the traced source materials. */
    fun meshExportLayout(base: BuiltRig, input: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache): BuiltRig {
        require(config.meshOnly && config.rigEdits == RigEditOverlay.Empty)
        val context = rigContext(input, config, cache)
        val layers = context.analysis.layers.associateBy { it.source.id.raw }
        val classified = base.puppet.drawables.associateTo(HashMap()) { mesh ->
            mesh.id to layers.getValue(base.layerIdByDrawableId.getValue(mesh.id.raw))
        }
        val expressions = sourceExpressions(context.analysis, config)
        val material = base.puppet.drawables.map { drawable ->
            val layer = classified.getValue(drawable.id)
            drawable.copy(maskedBy = emptyList(), geometryGrid = zeroMeshGrid(requireNotNull(drawable.mesh).positions.size),
                channelGrids = sourceChannels(layer, context, config, expressions.switchKeys, stagesOf(cache)))
        }
        val fittedMouth = context.fittedMouth(config)
        val masked = sourceMasks(material, material, classified, context, config, fittedMouth, emptySet())
        val tongues = protrudingTongues(masked, classified, context, config, fittedMouth)
        for ((owner, copy) in tongues) classified[copy.id] = classified.getValue(owner)
        val drawables = placeTongues(masked, tongues.map { it.second }, classified, context, config)
        val organization = ScaffoldParts.build(drawables.map { drawable ->
            val layer = classified.getValue(drawable.id)
            ScaffoldParts.Material(drawable.id.raw, scaffoldSlot(layer, context.analysis.anchors), layer.source.order)
        }) { tr(it) }
        val modules = moduleParameters(context, config, emptyList())
        val standard = standardParameters(context, config)
        val standardIds = (standard + modules).mapTo(HashSet()) { it.id }
        val custom = expressions.parameters.map(RigIrMapper::parameterFromIr).filter { it.id !in standardIds }
        val puppet = base.puppet.copy(drawables = drawables, parts = organization.parts.map(RigIrMapper::partFromIr), rootChildren = organization.rootChildren.map(RigIrMapper::orgChildFromIr),
            parameters = standard + modules + custom, parameterLinks = StandardParameters.links(standardIds),
            parameterTree = StandardParameters.tree(custom.map { it.id }, modules.map { it.id })).withDerivedRenderRoot()
        return base.copy(
            puppet = CubismBlendShapes.lawful(withoutLegacyHairSway(puppet, config)),
            layerIdByDrawableId = withTongueEntries(base.layerIdByDrawableId, tongues),
            pageByDrawableId = withTongueEntries(base.pageByDrawableId, tongues),
            sourceBoundsByDrawableId = withTongueEntries(base.sourceBoundsByDrawableId, tongues),
        )
    }

	fun sourceTongueExport(rig: BuiltRig, analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig) : BuiltRig = sourceTongueExportImpl(rig, analysis, atlas, config)
    typealias ScaffoldSourceInputs = io.github.psd2live.core.modifier.source.RigStaticSourceCollector.ScaffoldSourceInputs

    /** Captures source measurements only: no deformer stage or bound model is evaluated. */
    fun scaffoldSourceInputs(analysis: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache): ScaffoldSourceInputs =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.scaffoldSourceInputs(analysis, config, cache)

    fun scaffoldFrameInputs(analysis: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache) =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.scaffoldFrameInputs(analysis, config, cache)

    /** Source topology and measurements, before parent binding or default-pose generation. */
    fun scaffoldMeshInputs(analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig,
                                    cache: PreviewMeshCache, canonicalByLayer: Map<String, String>): io.github.psd2live.core.modifier.ModifierAlgorithmContext =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.scaffoldMeshInputs(analysis, atlas, config, cache, canonicalByLayer)

    /** Capture the source eye fit and the opacity beneath the generated fade. */
    fun lidFadeSourceInputs(analysis: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache,
                                     targetLayers: Map<String, String>): io.github.psd2live.core.modifier.ModifierAlgorithmContext =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.lidFadeSourceInputs(analysis, config, cache, targetLayers)

    /** Eye widening reads only the art, original target topology and its source coordinate frame. */
    fun eyeWideSourceInputs(
        analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache,
        targetLayers: Map<String, String>, parentId: (String, String) -> String,
    ): io.github.psd2live.core.modifier.ModifierAlgorithmContext =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.eyeWideSourceInputs(analysis, atlas, config, cache, targetLayers, parentId)

    /** Eye smile reads only the art, original target topology and its source coordinate frame. */
    fun eyeSmileSourceInputs(
        analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache,
        targetLayers: Map<String, String>, parameterNames: Map<String, String>, parentId: (String, String) -> String,
    ): io.github.psd2live.core.modifier.ModifierAlgorithmContext =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.eyeSmileSourceInputs(analysis, atlas, config, cache, targetLayers, parameterNames, parentId)

    /** Captures the fitted crease, source iris topology and its neutral frame without binding motion. */
    fun eyeSquashSourceInputs(
        analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache,
        targetLayers: Map<String, String>, parentId: (String, String) -> String,
    ): io.github.psd2live.core.modifier.ModifierAlgorithmContext =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.eyeSquashSourceInputs(analysis, atlas, config, cache, targetLayers, parentId)

    /** Captures the fit and aligned source vertices for the brow's own angle, sideways and form bindings. */
    fun browShapeSourceInputs(
        analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache,
        targetLayers: Map<String, String>, eyeProvider: String?, parentId: (String, String) -> String,
        frameConfig: PipelineConfig = config,
    ): BrowShapeInputs =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.browShapeSourceInputs(analysis, atlas, config, cache, targetLayers, eyeProvider, parentId, frameConfig)

    /** Captures the fitted brow's artwork and fingerprints its expected native parent branch. */
    fun browSpringSourceInputs(
        analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache,
        targetLayers: Map<String, String>, kept: Set<ParameterId>, eyeProvider: String?, shapeProvider: String?,
        parentId: (String, String) -> String,
        partId: (String) -> String = { it },
        frameConfig: PipelineConfig = config,
    ): BrowSpringInputs =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.browSpringSourceInputs(analysis, atlas, config, cache, targetLayers, kept, eyeProvider, shapeProvider, parentId, partId, frameConfig)

    /** Captures the neck's source topology and neutral frames without evaluating any binding stage. */
    fun neckSourceInputs(
        analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache,
        targetLayers: Map<String, String>, primaryByLayer: Map<String, String>,
        parentId: (String, String) -> String,
    ): io.github.psd2live.core.modifier.ModifierAlgorithmContext =
        io.github.psd2live.core.modifier.source.RigStaticSourceCollector.neckSourceInputs(analysis, atlas, config, cache, targetLayers, primaryByLayer, parentId)

	fun scaffoldStanding(stance: BodyStance) : ScaffoldBody.Standing? = scaffoldStandingImpl(stance)
	fun scaffoldHeadInput(body: Bounds, head: Bounds, face: Bounds, rig: NinePoseFaceRig, front: Bounds?, back: Bounds?, displacement: Boolean, frontSway: Boolean, backSway: Boolean) : ScaffoldHead.Input = scaffoldHeadInputImpl(body, head, face, rig, front, back, displacement, frontSway, backSway)
	fun layoutPreviewParents(analysis: PipelineAnalysis, config: PipelineConfig, layers: List<ClassifiedLayer>) : Map<String, List<DeformerId>> = layoutPreviewParentsImpl(analysis, config, layers)
	/** Pending means only that semantic generation waits; these meshes belong to the same replayable base rig. */
	internal fun buildWithPendingMeshes(input: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig,
	                                   meshCache: PreviewMeshCache?): BuiltRig {
		val pending = input.layers.filter { config.deferRig || it.source.id.raw in config.rigPendingLayerIds }
		val generated = input.layers - pending.toSet()
		fun analysis(layers: List<ClassifiedLayer>) = input.copy(layers = layers,
			anchors = if (layers.any { it.opaquePixels > 0 }) CharacterAnalyzer.anchorsFor(layers) else input.anchors,
			calibration = null)
		val plain = config.copy(deferRig = false, rigPendingLayerIds = emptySet())
		val generatedRig = if (generated.isEmpty()) null else build(analysis(generated), atlas, plain, meshCache)
		val generatedOrders = generatedRig?.puppet?.drawables.orEmpty().associate { drawable ->
			generatedRig!!.layerIdByDrawableId[drawable.id.raw] to drawable.drawOrder
		}
		val stack = input.layers.sortedBy { it.source.order }.map { it.source.id.raw }
		val pendingOrders = pending.associate { layer ->
			val index = stack.indexOf(layer.source.id.raw)
			val before = (index - 1 downTo 0).firstOrNull { stack[it] in generatedOrders }
			val after = (index + 1 until stack.size).firstOrNull { stack[it] in generatedOrders }
			val step = generatedOrderStep(config.drawOrderStep, stack.size).toFloat()
			val high = before?.let { generatedOrders.getValue(stack[it]) } ?: ((after?.let { generatedOrders.getValue(stack[it]) } ?: 0f) + ((after ?: stack.size) + 1) * step)
			val low = after?.let { generatedOrders.getValue(stack[it]) } ?: (high - (stack.size - (before ?: -1)) * step)
			val fraction = (index - (before ?: -1)).toFloat() / ((after ?: stack.size) - (before ?: -1))
			layer.source.id.raw to kotlin.math.round(high + (low - high) * fraction).coerceIn(0f, 1000f)
		}
		val pins = generatedRig?.layerIdByDrawableId.orEmpty().entries.associate { it.value to it.key }
		val ids = assignSplitDrawableIds(analysis(pending), pins.mapValues { DrawableId(it.value) })
		val meshConfig = plain.copy(meshOnly = true, generateDeformers = false,
			drawOrderOverrides = pendingOrders + plain.drawOrderOverrides,
			layerOverrides = plain.layerOverrides + pending.associate { layer -> layer.source.id.raw to
				LayerClassificationOverride(LayerType.PRESET, layer.semantic.tag, layer.semantic.side) },
			rigEdits = plain.rigEdits.copy(skeleton = null))
		val extra = buildWithContext(analysis(pending), atlas, meshConfig, meshCache,
			rigContext(analysis(pending), meshConfig, meshCache), ids)
		val meshIds = extra.puppet.drawables.mapTo(HashSet()) { it.id }
		val base = generatedRig ?: extra
		val (combinedAtlas, sources) = PuppetSourceAtlas.build(input, atlas)
		val puppet = base.puppet.copy(
			parameters = generatedRig?.puppet?.parameters.orEmpty(),
			parameterTree = generatedRig?.puppet?.parameterTree.orEmpty(),
			parameterLinks = generatedRig?.puppet?.parameterLinks.orEmpty(),
			parts = generatedRig?.puppet?.parts.orEmpty(),
			drawables = generatedRig?.puppet?.drawables.orEmpty() + extra.puppet.drawables,
			rootChildren = generatedRig?.puppet?.rootChildren.orEmpty() + meshIds.map { OrgChild.Drawable(it) },
			// Both builds bind to this atlas, including the other build's source inventory.
			atlas = combinedAtlas,
			sources = sources,
		).withDerivedRenderRoot()
		return base.copy(puppet = puppet, unbound = null,
			pageByDrawableId = generatedRig?.pageByDrawableId.orEmpty() + extra.pageByDrawableId,
			sourceBoundsByDrawableId = generatedRig?.sourceBoundsByDrawableId.orEmpty() + extra.sourceBoundsByDrawableId,
			layerIdByDrawableId = generatedRig?.layerIdByDrawableId.orEmpty() + extra.layerIdByDrawableId)
	}

	fun assignSplitDrawableIds(analysis: PipelineAnalysis, existing: Map<String, DrawableId>): Map<String, DrawableId> {
		val ids = existing.toMutableMap()
		val reserved = existing.values.toMutableSet()
		val counts = mutableMapOf<String, Int>()
		for (layer in orderMouthLayers(analysis.layers.sortedBy { it.source.order })) {
			if (layer.source.id.raw in ids || layer.opaquePixels == 0) continue
			var id = uniqueDrawableId(layer, counts)
			while (id in reserved) id = uniqueDrawableId(layer, counts)
			ids[layer.source.id.raw] = id
			reserved += id
		}
		return ids
	}

	internal fun buildWithContext(
		inputAnalysis: PipelineAnalysis,
		atlas: PackedAtlas,
		config: PipelineConfig,
		meshCache: PreviewMeshCache?,
		context: RigContext,
		stableDrawableIds: Map<String, DrawableId>,
        onBindingInput: ((() -> PuppetModel) -> Unit)? = null,
		materialsOnly: Boolean = false,
        sourceWithoutDeformers: Boolean = false,
	): BuiltRig {
        val generatedLips = generatedMouthLips(inputAnalysis)
		val analysis = context.analysis
		val faceRig = context.faceRig
		val shouldBuildDeformers = context.deformersEnabled
		val warnings = mutableListOf<String>()
		val rawDeformers = context.deformers
		val stages = stagesOf(meshCache)
		// Version 2 art primitives (see [PrimitiveResolution]): the drawable loop builds the layers the journal
		// before each record addresses - the superseded layers in their slots as passengers, never the parts - so
		// ids and default draw orders are those of a base without the split; the parts are built after it on
		// their pinned meshes and parked for their records. Inactive, every list below is the one it always was.
		val resolution = PrimitiveResolution.of(config.rigEdits)
		val v2 = resolution.active
		val passengers = if (!v2) emptyList() else framedLayers(inputAnalysis.layers.filter {
			it.source !is MouthLipLayer && resolution.isStubLayer(it.source.id.raw)
		}, inputAnalysis, config, meshCache, resolution)
		val baseLayers = if (!v2) analysis.layers
			else analysis.layers.filterNot { resolution.isPartLayer(it.source.id.raw) } + passengers.filterNot { resolution.isPartLayer(it.source.id.raw) }
		// The face lean rewrites each warp's own grid and nothing else, so it commutes with the re-parenting below.
		val leaned = if (materialsOnly || sourceWithoutDeformers) emptyList() else faceTurnAndLean(context, config, stages)

		val deformers = if (config.parentOverrides.isEmpty()) leaned else {
			val deformerById = rawDeformers.associateBy { it.id.raw }
			leaned.map { deformer ->
				if (config.parentOverrides.containsKey(deformer.id.raw)) {
					val targetParentRaw = config.parentOverrides[deformer.id.raw]
					val targetParentId = targetParentRaw?.takeIf { it.isNotBlank() && !it.equals("root", true) }?.let(::DeformerId)
					if (targetParentId != null && wouldCreateCycle(deformer.id.raw, targetParentId.raw, deformerById, config.parentOverrides)) {
						deformer
					} else {
						deformer.withParent(targetParentId)
					}
				} else deformer
			}
		}

		val idCounts = mutableMapOf<String, Int>()
		val drawables = mutableListOf<Drawable>()
		val generatedCopies = linkedSetOf<String>()
		val pageByDrawable = linkedMapOf<String, Int>()
		val sourceBoundsByDrawable = linkedMapOf<String, Bounds>()
		val layerIdByDrawable = linkedMapOf<String, String>()
        val lipOwnerById = mutableMapOf<DrawableId, DrawableId>()
		val classifiedByDrawable = mutableMapOf<DrawableId, ClassifiedLayer>()
		val structureEdgesByDrawable = mutableMapOf<String, IntArray>()
		val edgeBandEdgesByDrawable = mutableMapOf<String, IntArray>()
		// The finished model can later make copies of brows and eye parts covered by the bangs.
		fun seeThrough(puppet: PuppetModel) = SeeThroughLayers.candidates(puppet, config.alphaThreshold, analysis.source.groups) { id ->
			classifiedByDrawable[id]?.takeIf { inferredGroup(it, analysis.anchors) == LayerGroup.HEAD }
		}
        val expressions by lazy(LazyThreadSafetyMode.NONE) { sourceExpressions(analysis, config) }

		val builtDeformPaths = mutableListOf<DeformPath>()
		// Expressions change channels during assembly, not mesh geometry or lip ribbons.
		// Keep their values out of this stage's key so successive expression plugins reuse geometry.
		val meshConfig = stageConfig(config).let { stage -> stage.copy(recipe = stage.recipe.copy(
			modules = stage.recipe.modules - setOf("expression.cheek", "expression.gloom", "expression.toggles"))) }
		val reservedDrawableIds = stableDrawableIds.values.toMutableSet()
		val orderedLayers = orderMouthLayers(baseLayers.sortedBy { it.source.order })
		val orderStep = generatedOrderStep(config.drawOrderStep, orderedLayers.size)
		val generatedChains by lazy(LazyThreadSafetyMode.NONE) {
			hairChains(context.analysis, context.faceRig, config).filter { chain -> context.deformers.any { it.id.raw == chain.warpId } }
		}
		val moduleParams by lazy(LazyThreadSafetyMode.NONE) { moduleParameters(context, config, generatedChains) }
		val knownParameters = if (!v2) emptySet() else (standardParameters(context, config) + moduleParams + expressions.parameters.map(RigIrMapper::parameterFromIr)).mapTo(HashSet()) { it.id }
		val ghostIds = LinkedHashSet<DrawableId>()
		if (meshCache != null) {
			val unitScale = MeshResolution.unitScale(config, analysis.source)
			meshCache.prefetch(orderedLayers.mapNotNull { layer ->
				if (atlas.placementByLayerId[layer.source.id.raw] == null || layer.opaquePixels == 0 ||
					layer.semantic.tag in setOf(SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)) null
				else MeshResolution.input(layer.source, config.meshTrace, unitScale, config.alphaCoverageFor(layer.source.id.raw)) to meshSettings(layer, config).first
			}, config.alphaThreshold)
		}
		for ((drawIndex, layer) in orderedLayers.withIndex()) {
			val placement = atlas.placementByLayerId[layer.source.id.raw]
			if (placement == null || layer.opaquePixels == 0) {
				warnings += tr("warning.emptyLayerSkipped", layer.source.name)
				continue
			}
			val rigLayer = context.rigLayer(layer)
			val (parentId, parentFrame) = context.parentAndFrame(layer, config)
			val id = stableDrawableIds[layer.source.id.raw]
				?: if (stableDrawableIds.isEmpty()) uniqueDrawableId(layer, idCounts)
				else {
					var candidate = uniqueDrawableId(layer, idCounts)
					while (candidate in reservedDrawableIds) candidate = uniqueDrawableId(layer, idCounts)
					candidate
				}
			reservedDrawableIds += id
			val parts = meshStage(
				layer,
				rigLayer,
				context,
				// Without deformers there is nothing for the mesh to be local to, so it stays in canvas
				// space and keeps its raw rig positions.
				parentId = if (shouldBuildDeformers) parentId else null,
				parentFrame = parentFrame,
				headSpace = context.headSpaceFor(layer, config),
				config = config,
				meshConfig = meshConfig,
				meshCache = meshCache,
			)
			builtDeformPaths.addAll(parts.mouthPaths.filter { it.drawableId == id })
            val channelGrids = if (materialsOnly) ChannelGrids.Empty else
                sourceChannels(layer, context, config, expressions.switchKeys, stages).let { grids ->
                    if (v2 && resolution.isStubLayer(layer.source.id.raw) &&
                        grids.gridsByChannel.values.any { grid -> grid.axes.any { it.parameterId !in knownParameters } }) ChannelGrids.Empty
                    else grids
                }
			if (v2 && resolution.isStubLayer(layer.source.id.raw)) ghostIds += id
			val drawable = Drawable(
				id = id,
				name = layer.source.name,
				parentDeformerId = if (shouldBuildDeformers) parentId else null,
				blendMode = blendMode(layer.source.blend),
				maskedBy = emptyList(),
				mesh = parts.mesh,
				geometryGrid = parts.geometryGrid.takeUnless { materialsOnly },
				channelGrids = channelGrids,
				// Cubism Editor stores draw order as an integer. Keeping this integral also makes
				// fresh CMO3 conversion lossless instead of reporting one advisory per drawable; the gap
				// between neighbours leaves whole numbers to put a mesh between two later.
				drawOrder = (config.drawOrderOverrides[layer.source.id.raw]
					?: config.drawOrderOverrides[id.raw]
					?: ((orderedLayers.size - drawIndex) * orderStep).toFloat()).coerceIn(0f, 1000f),
				opacity = layer.source.opacity.coerceIn(0f, 1f),
				isVisible = layerVisibility(config, layer.source.id.raw, layer.source.visible),
				// Unbound: UvBinding names the page with the uvs.
				texturePage = 0,
				atlasTileId = PuppetSourceAtlas.tileIdFor(layer.source.id.raw),
			).let { it.copy(blendShapes = neutralized(parts.blendShapes, it)) }
			drawables += drawable
			classifiedByDrawable[id] = layer
			pageByDrawable[id.raw] = placement.page
			sourceBoundsByDrawable[id.raw] = parts.neutralBounds
			if (parts.data.structureEdges.isNotEmpty()) structureEdgesByDrawable[id.raw] = parts.data.structureEdges
			if (parts.data.edgeBandEdges.isNotEmpty()) edgeBandEdgesByDrawable[id.raw] = parts.data.edgeBandEdges
			val lips = if (config.mouthOutlineEnabled && !config.meshOnly && parts.mouthAperture != null && generatedLips.isNotEmpty()) {
				val mouthRig = context.fittedMouth(config)?.takeIf { it.covers(layer) }?.rig
				val turn = context.headTurn(config).takeUnless {
					context.faceTurn(config) != null && drawable.parentDeformerId.let { p -> p == faceWarpId || p in context.underFace }
				}
				lipsStage(drawable, layer, parts, parentFrame, atlas, generatedLips, config, meshConfig, stages, mouthRig, turn)
			} else emptyList()
			for (lip in lips) {
				drawables += lip.drawable
				lip.path?.let { builtDeformPaths += it }
				classifiedByDrawable[lip.drawable.id] = lip.layer
				lipOwnerById[lip.drawable.id] = drawable.id
				pageByDrawable[lip.drawable.id.raw] = atlas.placementByLayerId.getValue(lip.layer.source.id.raw).page
				layerIdByDrawable[lip.drawable.id.raw] = lip.layer.source.id.raw
				sourceBoundsByDrawable[lip.drawable.id.raw] = lip.neutralBounds
			}
			layerIdByDrawable[id.raw] = layer.source.id.raw
		}

		if (materialsOnly) {
			val source = analysis.source
			val material = PuppetModel(parameters = emptyList(), parts = emptyList(), deformers = emptyList(),
				drawables = drawables, rootChildren = emptyList(), rootPartId = null,
				canvasWidth = source.widthPx.toFloat(), canvasHeight = source.heightPx.toFloat(),
				worldOriginX = source.widthPx * 0.5f, worldOriginY = -source.heightPx * 0.5f, runtimeTarget = config.runtimeTarget)
			val bound = UvBinding.bind(material, inputAnalysis, atlas) { classifiedByDrawable[it.id] }.puppet
			val center = faceRig.coordinateSpace.toCanvas(faceRig.centerX, faceRig.centerY)
			return BuiltRig(bound, pageByDrawable, sourceBoundsByDrawable, layerIdByDrawable, center.first, center.second,
				faceRig.radiusX, faceRig.radiusY, warnings, faceRig.initialAngleZ, seeThrough = seeThrough(bound),
				structureEdgesByDrawableId = structureEdgesByDrawable,
				edgeBandEdgesByDrawableId = edgeBandEdgesByDrawable)
		}

		// The parts, after every layer of the base: ids from their records, draw order from the drawable they replace.
		val partDrawables = ArrayList<Drawable>()
		val deferredParts = LinkedHashSet<DrawableId>()
		val partLayerById = LinkedHashMap<DrawableId, String>()
		val partNeutralBounds = LinkedHashMap<DrawableId, Bounds>()

		val assemblyStart = System.nanoTime()
		// Masks are generated among the resolved drawables: a passenger never masks, a part does.
		val maskSources = if (!v2) drawables else drawables.filterNot { it.id in ghostIds } + partDrawables
		val maskTargets = if (!v2) drawables else drawables + partDrawables
        val fittedMouth = context.fittedMouth(config)
        val maskedAllUnswapped = sourceMasks(maskSources, maskTargets, classifiedByDrawable, context, config,
            fittedMouth, lipOwnerById.keys).let { masked ->
            masked.map { drawable ->
                val owner = lipOwnerById[drawable.id]
                if (owner == null) drawable else {
                    val frontOrder = masked.filter { it.id == owner || owner in it.maskedBy }
                        .maxOfOrNull { it.drawOrder } ?: drawable.drawOrder
                    drawable.copy(drawOrder = (config.drawOrderOverrides[classifiedByDrawable.getValue(drawable.id).source.id.raw]
                        ?: config.drawOrderOverrides[drawable.id.raw] ?: (frontOrder + (orderStep / 2).coerceAtLeast(1))).coerceIn(0f, 1000f))
                }
            }

		}

		// The base is the world before the records: a mask naming a part names the drawable it replaces there, and
		// the generated list goes to the side channel for the record to restore.
		val generatedMasks = LinkedHashMap<DrawableId, List<DrawableId>>()
		val baseDrawableIds = if (!v2) emptySet() else drawables.mapTo(HashSet()) { it.id }
        val tongues = protrudingTongues(maskedAllUnswapped, classifiedByDrawable, context, config, fittedMouth)
        for ((owner, copy) in tongues) {
            val layer = classifiedByDrawable.getValue(owner)
            generatedCopies += copy.id.raw
            classifiedByDrawable[copy.id] = layer
            layerIdByDrawable[copy.id.raw] = layer.source.id.raw
            pageByDrawable[copy.id.raw] = pageByDrawable.getValue(owner.raw)
            sourceBoundsByDrawable[copy.id.raw] = sourceBoundsByDrawable.getValue(owner.raw)
        }
        val maskedAll = placeTongues(maskedAllUnswapped, tongues.map { it.second }, classifiedByDrawable, context, config)
		val maskedDrawables = if (!v2) maskedAll else maskedAll.filter { it.id in baseDrawableIds || it.id.raw in generatedCopies }.map { drawable ->
			val rewritten = drawable.maskedBy.map { resolution.baseStandIn(it, baseDrawableIds) }.distinct()
			if (rewritten == drawable.maskedBy) drawable else {
				generatedMasks[drawable.id] = drawable.maskedBy
				drawable.copy(maskedBy = rewritten)
			}
		}
		val maskedParts = if (!v2) emptyList() else maskedAll.filter { it.id in partLayerById }

		val organization = ScaffoldParts.build(maskedDrawables.map { drawable ->
			val layer = classifiedByDrawable.getValue(drawable.id)
			ScaffoldParts.Material(drawable.id.raw, scaffoldSlot(layer, analysis.anchors), layer.source.order)
		}) { tr(it) }
		val parts = organization.parts.map(RigIrMapper::partFromIr)
		val partSlots = LinkedHashMap<DrawableId, PartId>()
		for (part in maskedParts) partSlots[part.id] = PartId(scaffoldSlot(classifiedByDrawable.getValue(part.id), analysis.anchors).id)
		val standardIds = (StandardParameters.all + moduleParams).map { it.id }.toSet()
		val uniqueCustomParams = expressions.parameters.map(RigIrMapper::parameterFromIr).filter { it.id !in standardIds }
		val parameterTree = StandardParameters.tree(uniqueCustomParams.map { it.id }, moduleParams.map { it.id })
		// Geometry is generated against the art alone: tiles without placements, offsets for uvs.
		val (unboundAtlas, artSources) = UvBinding.unboundAtlas(inputAnalysis,
			inputAnalysis.layers.map { it.source.id.raw }.filter { it in atlas.placementByLayerId })
		val assembled = PuppetModel(
			parameters = standardParameters(context, config) + moduleParams + uniqueCustomParams,
			parts = parts,
			deformers = deformers,
			drawables = maskedDrawables,
			rootChildren = organization.rootChildren.map(RigIrMapper::orgChildFromIr),
			rootPartId = null,
			parameterLinks = StandardParameters.links(standardIds),
			parameterTree = parameterTree,
			canvasWidth = analysis.source.widthPx.toFloat(),
			canvasHeight = analysis.source.heightPx.toFloat(),
			worldOriginX = analysis.source.widthPx * 0.5f,
			worldOriginY = -analysis.source.heightPx * 0.5f,
			// Compatibility baseline comes from the export dialog's SDK target.
			runtimeTarget = config.runtimeTarget,
			atlas = unboundAtlas,
			sources = artSources,
			deformPaths = builtDeformPaths,
		)
		if (RigBuildProfile.recording) RigBuildProfile.add("assembly: masks, parts, parameters, model", System.nanoTime() - assemblyStart)
        if (sourceWithoutDeformers) {
            // Ordinary blend bindings can still require local Cubism shape carriers.
            val unbound = assembled.withDerivedRenderRoot().let { withoutLegacyHairSway(it, config) }.let(CubismBlendShapes::lawful)
            val bound = UvBinding.bind(unbound, inputAnalysis, atlas) { classifiedByDrawable[it.id] }.puppet
            val (x, y) = faceRig.coordinateSpace.toCanvas(faceRig.centerX, faceRig.centerY)
            return BuiltRig(bound, pageByDrawable, sourceBoundsByDrawable, layerIdByDrawable, x, y,
                faceRig.radiusX, faceRig.radiusY, warnings, faceRig.initialAngleZ, unbound,
                seeThrough = seeThrough(bound),
                structureEdgesByDrawableId = structureEdgesByDrawable,
                edgeBandEdgesByDrawableId = edgeBandEdgesByDrawable)
        }
		val skeleton = config.rigEdits.skeleton?.takeIf { it.enabled && shouldBuildDeformers }
		// Bound meshes the journal places under deformers of its own: skinned after it replays (see [SkeletonCanvasSkin]).
		val canvasSkinned = skeleton?.let { SkeletonCanvasSkin.placedByRecords(config.rigEdits) }.orEmpty()
		val faceCenterCanvas = faceRig.coordinateSpace.toCanvas(faceRig.centerX, faceRig.centerY)
		var skeletonKey: String? = null
        onBindingInput?.let { capture ->
            require(!v2 && skeleton == null) { "Binding input capture requires an ordinary generated template" }
            val input by lazy(LazyThreadSafetyMode.NONE) {
                UvBinding.bind(assembled.withDerivedRenderRoot().let { withoutLegacyHairSway(it, config) },
                    inputAnalysis, atlas) { classifiedByDrawable[it.id] }.puppet
            }
            capture { input }
        }
		fun finish(): BuiltRig {
			// Blend shapes only where Cubism takes them, so the editor shows what the moc3 does (see [CubismBlendShapes]).
			val unbound = assembled.withDerivedRenderRoot().let { withoutLegacyHairSway(it, config) }.let(CubismBlendShapes::lawful)
			// Version 2 parts join the rig after this: they leave the legacy sway warp the same way.
			val v2Parts = if (maskedParts.isEmpty()) maskedParts else withoutLegacyHairSway(assembled.copy(drawables = maskedParts), config).drawables
			// The skeleton bakes the unbound rig: the joint rows it inserts interpolate layer offsets, which the
			// binding then turns into page uvs like every other vertex. So the bake never reads the atlas, and
			// moving, scaling or repacking tiles reuses it. Split parts its bones bind are skinned with it and handed
			// to their journal records (see [PrimitiveSkins]); they texture in canvas units, which interpolate alike.
			val parts = emptyList<Drawable>()
			if (v2) {
				// Version 2 parts bake with the base - a deferred-parent part has no skin - and passengers never bind.
				val baked = v2Parts.filter { it.id !in deferredParts }
				val withParts = unbound.copy(drawables = unbound.drawables + parts + baked)
				val locked = handEditedTopology(config) + resolution.parts.filter { it.fixedTopology }.map { it.drawableId.raw } +
					SkeletonCanvasSkin.lockedTopology(withParts, config.rigEdits, canvasSkinned)
				val spec = skeleton?.let { withoutBindings(it, ghostIds) }
				val skeletal = spec?.let { RigBuildProfile.stage("skeleton") {
					SkeletonRig.generate(withParts, it, context.bodyFrame, locked, context.stance, canvasSkinned - ghostIds.mapTo(HashSet()) { id -> id.raw }) { key -> skeletonKey = key }
				} } ?: withParts
				val (skinnedBase, skins) = parked(skeletal, parts.mapTo(HashSet()) { it.id }, v2Parts, deferredParts, resolution,
					generatedMasks, partSlots, partLayerById, partNeutralBounds)
				val skeletonPuppet = RigBuildProfile.stage("binding: UvBinding.bind") {
					UvBinding.bind(skinnedBase, inputAnalysis, atlas) { classifiedByDrawable[it.id] }.puppet
				}
				return BuiltRig(skeletonPuppet, pageByDrawable, sourceBoundsByDrawable, layerIdByDrawable, faceCenterCanvas.first,
					faceCenterCanvas.second, faceRig.radiusX, faceRig.radiusY, warnings, faceRig.initialAngleZ, unbound, primitiveSkins = skins,
					seeThrough = seeThrough(skeletonPuppet), skeletonInput = skeleton?.let { SkeletonBindingInput(it, context.bodyFrame) }, generatedChains = generatedChains,
					structureEdgesByDrawableId = structureEdgesByDrawable,
					edgeBandEdgesByDrawableId = edgeBandEdgesByDrawable)
			}
			val skeletal = skeleton
				?.let { RigBuildProfile.stage("skeleton") {
					val withParts = unbound.copy(drawables = unbound.drawables + parts)
					SkeletonRig.generate(withParts, it, context.bodyFrame, handEditedTopology(config) +
						SkeletonCanvasSkin.lockedTopology(withParts, config.rigEdits, canvasSkinned), context.stance, canvasSkinned) { key -> skeletonKey = key }
				} } ?: unbound
			val (skinnedBase, skins) = withoutSkinnedPrimitives(skeletal, parts.mapTo(HashSet()) { it.id })
			val skeletonPuppet = RigBuildProfile.stage("binding: UvBinding.bind") {
				UvBinding.bind(skinnedBase, inputAnalysis, atlas) { classifiedByDrawable[it.id] }.puppet
			}
			return BuiltRig(
				skeletonPuppet,
				pageByDrawable,
				sourceBoundsByDrawable,
				layerIdByDrawable,
				faceCenterCanvas.first,
				faceCenterCanvas.second,
				faceRig.radiusX,
				faceRig.radiusY,
				warnings,
				faceRig.initialAngleZ,
				unbound,
				primitiveSkins = skins,
				seeThrough = seeThrough(skeletonPuppet), skeletonInput = skeleton?.let { SkeletonBindingInput(it, context.bodyFrame) }, generatedChains = generatedChains,
				structureEdgesByDrawableId = structureEdgesByDrawable,
				edgeBandEdgesByDrawableId = edgeBandEdgesByDrawable,
			)
		}
		if (stages == null) return finish()
		// The assembled rig, the binding's and the skeleton's inputs and the rest of the result: equal to an earlier
		// build's, that build's very instance comes back, so replay checkpoints keyed by it keep hitting.
		val key = BoundKey(assembled, config.hairSimulationFront, config.hairSimulationBack, atlas.placementByLayerId,
			atlas.pages.map { it.width to it.height }, inputAnalysis.layers.map(::bindingMeta),
			classifiedByDrawable.entries.associate { it.key.raw to it.value.source.id.raw },
			skeleton?.let { listOf(it, context.bodyFrame, context.stance.contentKey, SkeletonRig.clears, skeletonJournalInputs(config)) },
			listOf(pageByDrawable, sourceBoundsByDrawable, layerIdByDrawable, warnings.toList(), faceCenterCanvas,
				faceRig.radiusX, faceRig.radiusY, faceRig.initialAngleZ, generatedCopies.toSet()),
			io.github.psd2live.i18n.I18n.currentLanguage.tag,
			if (!v2) null else listOf(maskedParts, deferredParts, generatedMasks, partSlots,
				partNeutralBounds, ghostIds))
		val bound = stages.get(RigStageCache.BOUND, 4, key) { finish() to skeletonKey }
		// Reusing the rig reuses its skeleton bake: keep that bake the most recent, as asking the skeleton cache would.
		bound.second?.let(SkeletonRig::touch)
		return bound.first
	}

	/** Everything [UvBinding.bind] reads of a layer: its source inventory entry and the space its offsets bind in. */
	internal fun bindingMeta(layer: ClassifiedLayer): List<Any?> {
		val source = layer.source
		return listOf(source.id.raw, source.name, source.groupPath, source.bounds, source.visible, source.idIsStable,
			LayerTexture.generatorSpace(layer), source.textureLayer.raster.width, source.textureLayer.raster.height)
	}

	/** The inputs of the binding and the skeleton, and the assembled rig they run on; see [buildWithContext]. */
	internal data class BoundKey(
		val assembled: PuppetModel, val hairFront: Boolean, val hairBack: Boolean, val placements: Map<String, AtlasPlacement>,
		val pages: List<Pair<Int, Int>>, val layers: List<List<Any?>>, val layerOfDrawable: Map<String, String>,
		val skeleton: List<Any?>?, val result: List<Any?>, val language: String,
		/** Version 2 parts and what is parked with them; null without v2 records. */
		val primitives: List<Any?>? = null,
	)

	/**
	 * The gap between generated layers' orders: [step], or the largest of 5, 2 and 1 under it that fits [count]
	 * layers within Cubism's 0..1000.
	 */
	fun generatedOrderStep(step: Int, count: Int): Int =
		(listOf(step) + listOf(5, 2).filter { it < step }).firstOrNull { count * it <= 1000 } ?: 1

	/** A key part compared by identity: a stage output that later stages reuse while it is the same instance. */
	internal class Identity(val value: Any, val extra: Any? = null) {
		override fun equals(other: Any?) = other is Identity && value === other.value && extra == other.extra
		override fun hashCode() = System.identityHashCode(value) * 31 + (extra?.hashCode() ?: 0)
	}

	fun hairChains(analysis: PipelineAnalysis, faceRig: NinePoseFaceRig, config: PipelineConfig) : List<io.github.psd2live.core.fit.HairChain> = hairChainsImpl(analysis, faceRig, config)
	fun expressionHairParameters(analysis: PipelineAnalysis, config: PipelineConfig, cache: PreviewMeshCache) : List<Parameter> = expressionHairParametersImpl(analysis, config, cache)
	/** [spec] without bindings of [drawables]: a passenger never binds to a bone. */
	internal fun withoutBindings(spec: SkeletonSpec, drawables: Set<DrawableId>): SkeletonSpec {
		if (drawables.isEmpty() || spec.bones.none { bone -> bone.drawableIds.any { DrawableId(it) in drawables } }) return spec
		return spec.copy(bones = spec.bones.map { bone -> bone.copy(drawableIds = bone.drawableIds.filterNot { DrawableId(it) in drawables }) })
	}

	/**
	 * [model] - baked with the version 2 [parts] (and the version 1 [legacy] skinned parts) - without them, and the
	 * side channel that holds them: each part whole with the welds touching it and the paths on it, its generated
	 * keyform axes and who owns them (its mesh stage, or the skeleton for axes the bake added), the generated mask
	 * lists the base names passengers in, each part's slot in the part tree, and the stubs.
	 */
	internal fun parked(
		model: PuppetModel, legacy: Set<DrawableId>, parts: List<Drawable>, deferred: Set<DrawableId>, resolution: PrimitiveResolution,
		generatedMasks: Map<DrawableId, List<DrawableId>>, slots: Map<DrawableId, PartId>, layers: Map<DrawableId, String>,
		neutral: Map<DrawableId, Bounds>,
	): Pair<PuppetModel, PrimitiveSkins> {
		val ids = legacy + parts.map { it.id }
		val (welds, glues) = model.glues.partition { it.meshA in ids || it.meshB in ids }
		val byId = model.drawables.associateBy { it.id }
		val held = LinkedHashMap<DrawableId, Drawable>()
		for (id in legacy) byId[id]?.let { held[id] = it }
		val axes = LinkedHashMap<DrawableId, Set<ParameterId>>()
		val ownership = LinkedHashMap<DrawableId, Map<ParameterId, String>>()
		for (part in parts) {
			val baked = byId[part.id] ?: part
			held[part.id] = baked
			fun axesOf(drawable: Drawable) = (drawable.geometryGrid?.axes.orEmpty() + drawable.channelGrids.gridsByChannel.values.flatMap { it.axes })
				.mapTo(LinkedHashSet()) { it.parameterId }
			val generated = axesOf(part)
			val all = axesOf(baked)
			axes[part.id] = all
			val node = DocumentGenerators.meshId(layers.getValue(part.id))
			ownership[part.id] = all.associateWithTo(LinkedHashMap()) { if (it in generated) node else DocumentGenerators.SKELETON }
		}
		val skins = PrimitiveSkins(held, welds, model.deformPaths.filter { it.drawableId in ids }, axes, resolution.resolved.stubDrawables,
			generatedMasks = generatedMasks, partSlots = slots, ownership = ownership, deferredParents = deferred,
			partLayers = layers, neutralBounds = neutral, replaces = resolution.replaces, resolved = resolution.resolved)
		return model.copy(drawables = model.drawables.filterNot { it.id in ids }, glues = glues,
			deformPaths = model.deformPaths.filterNot { it.drawableId in ids },
			vertexGroups = model.vertexGroups.filterNot { it.drawableId in ids }).withDerivedRenderRoot() to skins
	}

	/** [model] without the skinned split [parts], and those parts with the welds the bake gave them. */
	internal fun withoutSkinnedPrimitives(model: PuppetModel, parts: Set<DrawableId>): Pair<PuppetModel, PrimitiveSkins> {
		if (parts.isEmpty()) return model to PrimitiveSkins.None
		val (welds, glues) = model.glues.partition { it.meshA in parts || it.meshB in parts }
		val skins = PrimitiveSkins(model.drawables.filter { it.id in parts }.associateBy { it.id }, welds)
		return model.copy(drawables = model.drawables.filterNot { it.id in parts }, glues = glues,
			deformPaths = model.deformPaths.filterNot { it.drawableId in parts },
			vertexGroups = model.vertexGroups.filterNot { it.drawableId in parts }).withDerivedRenderRoot() to skins
	}

	/**
	 * What the skeleton bake reads from [config]'s journal, which replays only after it: hand-edited topology, skinned
	 * split parts, the meshes the journal places and the vertex counts its records address. A journal-only update that
	 * changes these cannot replay onto the cached base rig. Null without an enabled skeleton.
	 */
	fun skeletonJournalInputs(config: PipelineConfig): List<Any>? {
		val skeleton = config.rigEdits.skeleton?.takeIf { it.enabled } ?: return null
		val canvasSkinned = SkeletonCanvasSkin.placedByRecords(config.rigEdits)
		val addressed = canvasSkinned + SkeletonCanvasSkin.boundMeshes(config.rigEdits)
		return listOf(handEditedTopology(config), emptyList<kotlinx.serialization.json.JsonObject>(), canvasSkinned,
			SkeletonCanvasSkin.addressedCounts(config.rigEdits).filterKeys { it in addressed })
	}

	fun handEditedTopology(config: PipelineConfig): Set<String> = emptySet()

	typealias MouthLip = io.github.psd2live.core.MouthLip
    val eyeMeshTags = setOf(SemanticTag.EYEWHITE, SemanticTag.EYELASH, SemanticTag.EYE_CLOSE, SemanticTag.IRIDES)

	/**
	 * The body's warps (see [BodyStance]): the body over [frame] at the root on Body X and Body Y, the lean
	 * and the proportions under it on their own parameters, and for a standing figure the legs, a second root
	 * beside the body, on Body X, Body Y and the proportions.
	 */
	fun bodyWarps(stance: BodyStance, frame: Bounds, bodyPartId: PartId?): List<Deformer.Warp> {
		val bodyAxes = listOf(axis(StandardParameters.BODY_X, -10f, 0f, 10f), axis(StandardParameters.BODY_Y, -10f, 0f, 10f))
		fun canvasOf(u: Float, v: Float) = (frame.left + u * frame.width).toDouble() to (frame.top + v * frame.height).toDouble()
		val legs = if (!stance.standing) emptyList() else {
			val legsFrame = stance.legsFrame!!
			val legRows = stance.legWarpRows
			// The legs shorten and lengthen with the proportions too, the body coming down with them.
			val legsGrid = grid(bodyAxes + axis(StandardParameters.PROPORTION, -10f, 0f, 10f)) { values ->
				val solved = stance.Solved(stance.bodyPose(values[0], values[1]))
				lattice(LEG_COLUMNS, legRows) { u, v ->
					stance.legsAt(solved.legPoint((legsFrame.left + u * legsFrame.width).toDouble(), (legsFrame.top + v * legsFrame.height).toDouble()), values[2])
				}
			}
			listOf(Deformer.Warp(DeformerId(BodyStance.legsWarpId), tr("model.deformer.legs"), null, bodyPartId, legRows, LEG_COLUMNS, true, legsGrid))
		}
		// At the root the lattice is canvas pixels.
		val bodyGrid = grid(bodyAxes) { values ->
			lattice(BODY_COLUMNS, BODY_ROWS) { u, v ->
				val (x, y) = canvasOf(u, v)
				stance.bodyPoint(x, y, values[0], values[1])
			}
		}
		val body = Deformer.Warp(bodyWarpId, tr("model.deformer.body"), null, bodyPartId, BODY_ROWS, BODY_COLUMNS, true, bodyGrid)
		// Under the body the lattice is in its space over the same frame.
		val leanGrid = grid(leanAxes()) { values ->
			lattice(LEAN_COLUMNS, LEAN_ROWS) { u, v ->
				val (x, y) = canvasOf(u, v)
				val p = stance.leanPoint(x, y, values[0], values[1])
				doubleArrayOf((p[0] - frame.left) / frame.width, (p[1] - frame.top) / frame.height)
			}
		}
		val lean = Deformer.Warp(DeformerId(BodyStance.leanWarpId), tr("model.deformer.bodyLean"), bodyWarpId, bodyPartId, LEAN_ROWS, LEAN_COLUMNS, true, leanGrid)
		return legs + body + lean
	}

	fun torsoFrame(analysis: PipelineAnalysis, character: Bounds, skeleton: SkeletonSpec?) : TorsoFrame = torsoFrameImpl(analysis, character, skeleton)
	fun headContainerPoint( head: Bounds, originX: Float, originY: Float, u: Float, v: Float, angleX: Float, angleY: Float, strength: Float, tuning: RigTuning = RigTuning(),) : Pair<Float, Float> = headContainerPointImpl(head, originX, originY, u, v, angleX, angleY, strength, tuning)
	fun gazePoint(u: Float, v: Float, eyeX: Float, eyeY: Float, tuning: RigTuning = RigTuning()): Pair<Float, Float> =
		(u + eyeX * tuning.gazeX / 100f) to (v - eyeY * tuning.gazeY / 100f)

	typealias HairRoll = io.github.psd2live.core.HairRoll
	fun hairFollowPoint( inHead: Bounds, u: Float, v: Float, angleX: Float, angleY: Float, yawParallax: Float, pitchParallax: Float, yawPerspective: Float = 0f,) = hairFollowPointImpl(inHead, u, v, angleX, angleY, yawParallax, pitchParallax, yawPerspective)
	fun hairPhysicsPoint( u: Float, v: Float, swing: Float, normalizedSway: Float, normalizedCurl: Float,) : Pair<Float, Float> = hairPhysicsPointImpl(u, v, swing, normalizedSway, normalizedCurl)
	fun isHandledByFaceRegion(layer: ClassifiedLayer, faceRig: NinePoseFaceRig) : Boolean = isHandledByFaceRegionImpl(layer, faceRig)
	fun faceContourPoint( u: Float, v: Float, angleX: Float, strength: Float, socketY: Float, tuning: RigTuning = RigTuning(),) : Pair<Float, Float> = faceContourPointImpl(u, v, angleX, strength, socketY, tuning)
	fun featureDisplacementPoint( u: Float, v: Float, angleX: Float, angleY: Float, strength: Float, tuning: RigTuning = RigTuning(), aspectRatio: Float = 1f,) : Pair<Float, Float> = featureDisplacementPointImpl(u, v, angleX, angleY, strength, tuning, aspectRatio)
	fun headTurnMeasurements(faceRig: NinePoseFaceRig, config: PipelineConfig) : List<Float> = headTurnMeasurementsImpl(faceRig, config)
	internal fun gazeWarp(region: FaceRegion, parent: DeformerId, part: PartId, tuning: RigTuning, independentGaze: Boolean): Deformer.Warp {
		val geometry = warpGrid(
			listOf(axis(StandardParameters.EYE_BALL_X, -1f, 0f, 1f), axis(StandardParameters.EYE_BALL_Y, -1f, 0f, 1f)),
			2,
			2,
		) { u, v, values ->
			gazePoint(u, v, values[0], values[1], tuning)
		}
		val independent = if (!independentGaze || region.side == Side.NONE) emptyList() else {
			val left = region.side == Side.LEFT
			val x = ParameterId(if (left) "ParamEyeBallLX" else "ParamEyeBallRX")
			val y = ParameterId(if (left) "ParamEyeBallLY" else "ParamEyeBallRY")
			listOf(x, y).mapIndexed { axis, parameter ->
				io.github.psd2live.rig.model.BlendShapeBinding(parameter, floatArrayOf(-1f, 0f, 1f), 1,
					listOf(-1f, 0f, 1f).map { value ->
						if (value == 0f) null else io.github.psd2live.rig.model.WarpForm(FloatArray(18).also { points ->
							for (row in 0..2) for (column in 0..2) {
								val point = gazePoint(column / 2f, row / 2f, if (axis == 0) value else 0f, if (axis == 1) value else 0f, tuning)
								val i = (row * 3 + column) * 2
								points[i] = point.first; points[i + 1] = point.second
							}
						})
					})
			}
		}
		return Deformer.Warp(gazeWarpId(region), tr("model.deformer.gaze", sideDisplay(region.side)), parent, part, 2, 2, true, geometry,
			blendShapes = independent)
	}

	fun fittedMouthUnitScale(layer: ClassifiedLayer, context: RigContext, config: PipelineConfig) : Float = fittedMouthUnitScaleImpl(layer, context, config)
	fun fittedMouthSourceMesh(layer: ClassifiedLayer, context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache) : MeshData = fittedMouthSourceMeshImpl(layer, context, config, atlas, cache)
	fun attachmentBindingSource(analysis: PipelineAnalysis, atlas: PackedAtlas, config: PipelineConfig, cache: PreviewMeshCache, ids: Map<String, DrawableId>) : Pair<PuppetModel, List<io.github.psd2live.core.fit.HairChain>> = attachmentBindingSourceImpl(analysis, atlas, config, cache, ids)
	fun closedMouthShellProjection(context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache, material: PuppetModel, layers: Map<String, ClassifiedLayer>, kept: Set<ParameterId>, includeFaceLean: Boolean = false, chains: List<io.github.psd2live.core.fit.HairChain> = emptyList(), includeMouthShading: Boolean = false, includeLayeredTongueKeys: Boolean = false, lowerShapes: Boolean = true) : PuppetModel = closedMouthShellProjectionImpl(context, config, atlas, cache, material, layers, kept, includeFaceLean, chains, includeMouthShading, includeLayeredTongueKeys, lowerShapes)
	fun mouthOutlineSourceMesh( layer: ClassifiedLayer, alignment: HeadCoordinateSpace?, config: PipelineConfig, cache: PreviewMeshCache?, unitScale: Float,) : MeshData = mouthOutlineSourceMeshImpl(layer, alignment, config, cache, unitScale)
	fun buildGridMesh( layer: ClassifiedLayer, parentFrame: Bounds, headSpace: HeadCoordinateSpace?, config: PipelineConfig, meshCache: PreviewMeshCache?, unitScale: Float, useSeed: Boolean = true,) : MeshData = buildGridMeshImpl(layer, parentFrame, headSpace, config, meshCache, unitScale, useSeed)
	fun meshSettings(layer: ClassifiedLayer, config: PipelineConfig) = RigSourceMeasurements.meshSettings(layer, config)

	fun eyeClosurePoint( sourceX: Float, sourceY: Float, layerBounds: Bounds, eyeWhiteBounds: Bounds, tag: SemanticTag, sourceAnchorY: Float = layerBounds.centerY, tuning: RigTuning = RigTuning(),) : Pair<Float, Float> = eyeClosurePointImpl(sourceX, sourceY, layerBounds, eyeWhiteBounds, tag, sourceAnchorY, tuning)
	fun eyelashCenterline(layer: ClassifiedLayer) : FloatArray? = eyelashCenterlineImpl(layer)
	fun matchingEyeWhiteBounds( layer: ClassifiedLayer, eyeWhites: List<ClassifiedLayer>,) : List<Bounds> = matchingEyeWhiteBoundsImpl(layer, eyeWhites)
	fun irisJellyPoint( sourceX: Float, sourceY: Float, pivotX: Float, pivotY: Float, jelly: Float, tuning: RigTuning = RigTuning(),) : Pair<Float, Float> = irisJellyPointImpl(sourceX, sourceY, pivotX, pivotY, jelly, tuning)
	fun sourceOutlineRibbon(owner: Drawable, layer: ClassifiedLayer, lip: ClassifiedLayer, side: Int, context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache) : Drawable? = sourceOutlineRibbonImpl(owner, layer, lip, side, context, config, atlas, cache)
	fun sourceOutlineRibbonWithPath(owner: Drawable, layer: ClassifiedLayer, lip: ClassifiedLayer, side: Int, context: RigContext, config: PipelineConfig, atlas: PackedAtlas, cache: PreviewMeshCache) : Pair<Drawable, DeformPath?>? = sourceOutlineRibbonWithPathImpl(owner, layer, lip, side, context, config, atlas, cache)
	fun mouthWholePoint( sourceX: Float, sourceY: Float, aperture: Bounds, mouthForm: Float, mouthOpen: Float, shape: String = "smile", exactClose: Boolean = false, curve: MouthCurve = MouthCurve.preset("smile"), tuning: RigTuning = RigTuning(),) : Pair<Float, Float> = mouthWholePointImpl(sourceX, sourceY, aperture, mouthForm, mouthOpen, shape, exactClose, curve, tuning)
	fun zeroMeshGrid(size: Int): KeyformGrid<MeshDeltaForm> =
		KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), MeshDeltaForm(FloatArray(size)))))

	fun standardParameters(context: RigContext, config: PipelineConfig) : List<Parameter> = standardParametersImpl(context, config)
	fun moduleParameters(context: RigContext, config: PipelineConfig, chains: List<io.github.psd2live.core.fit.HairChain>) : List<Parameter> = moduleParametersImpl(context, config, chains)
	fun scaffoldSlot(layer: ClassifiedLayer, anchors: RigAnchors) : ScaffoldParts.Slot = scaffoldSlotImpl(layer, anchors)
	fun inferredGroup(layer: ClassifiedLayer, anchors: RigAnchors) : LayerGroup = inferredGroupImpl(layer, anchors)
	internal fun ClassifiedLayer.inHeadSpace(space: HeadCoordinateSpace): ClassifiedLayer {
		val alignedCenter = space.toAligned(centroidX, centroidY)
		return copy(
			bounds = space.boundsToAligned(bounds),
			centroidX = alignedCenter.first,
			centroidY = alignedCenter.second,
		)
	}

	fun mouthApertureFor(layer: ClassifiedLayer) : Bounds? = mouthApertureForImpl(layer)
	fun orderMouthLayers(layers: List<ClassifiedLayer>) : List<ClassifiedLayer> = orderMouthLayersImpl(layers)
	fun faceTurnAndLean(context: RigContext, config: PipelineConfig, stages: RigStageCache?) : List<Deformer> = faceTurnAndLeanImpl(context, config, stages)
	fun withFaceLean(deformers: List<Deformer>, tuning: RigTuning = RigTuning()) : List<Deformer> = withFaceLeanImpl(deformers, tuning)
	fun leanAxes() : List<KeyformAxis> = leanAxesImpl()
	fun defaultChainAttachment( layer: ClassifiedLayer, context: RigContext, skeletonEnabled: Boolean = false,) : Pair<String, Bounds> = defaultChainAttachmentImpl(layer, context, skeletonEnabled)
	internal fun Deformer.withParent(newParent: DeformerId?): Deformer = when (this) {
		is Deformer.Warp -> copy(parent = newParent)
		is Deformer.Rotation -> copy(parent = newParent)
	}

	fun wouldCreateCycle( sourceId: String, targetId: String, deformerById: Map<String, Deformer>, parentOverrides: Map<String, String?>,) : Boolean = wouldCreateCycleImpl(sourceId, targetId, deformerById, parentOverrides)
}
