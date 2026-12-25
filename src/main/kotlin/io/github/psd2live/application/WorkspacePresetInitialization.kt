package io.github.psd2live.application

import io.github.psd2live.core.recipe.of
import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.recipe.*
import io.github.psd2live.core.sim.ModelPresets
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** A preset is a recipe for explicit instances, never a second model-generation pipeline. */
internal object WorkspacePresetInitialization {
    private class Plan(val document: WorkspaceDocument, val finalPreview: () -> RigPreviewModel)

    fun create(document: WorkspaceDocument, work: WorkspaceRasterWork,
               choices: WorkspaceInitialPreset = WorkspaceInitialPreset(),
               richness: String? = null, draftInputs: WorkspaceModifierDraftInputs? = null): WorkspaceDocument {
        val pipeline = PSD2LivePipeline()
        try {
            val planned = plan(document, work, choices, pipeline, richness = richness)
            // The command builder will evaluate the normalized candidate and materialize its bundle.
            draftInputs?.pipeline = pipeline
            return planned.document
        } finally {
            if (draftInputs?.pipeline !== pipeline) pipeline.modifierBuildOwner.close()
        }
    }

    fun prepare(document: WorkspaceDocument, work: WorkspaceRasterWork,
                choices: WorkspaceInitialPreset = WorkspaceInitialPreset(),
                requestedVersions: Map<String, Int> = emptyMap(),
                cliBindings: CliPresetBindings? = null,
                restoreSourceRotations: Boolean = false,
                pluginOverrides: Map<String, Pair<String, ModifierPluginReference>> = emptyMap(),
                richness: String? = null): Pair<WorkspaceDocument, RigPreviewModel> {
        val pipeline = PSD2LivePipeline()
        try {
            val planned = plan(document, work, choices, pipeline, requestedVersions, cliBindings,
                restoreSourceRotations, pluginOverrides, richness)
            return planned.document to planned.finalPreview()
        } catch (failure: Throwable) {
            pipeline.modifierBuildOwner.close()
            throw failure
        }
    }

    private fun plan(document: WorkspaceDocument, work: WorkspaceRasterWork, choices: WorkspaceInitialPreset,
                     pipeline: PSD2LivePipeline, requestedVersions: Map<String, Int> = emptyMap(),
                     cliBindings: CliPresetBindings? = null, restoreSourceRotations: Boolean = false,
                     pluginOverrides: Map<String, Pair<String, ModifierPluginReference>> = emptyMap(),
                     richness: String? = null): Plan {
        val rawConfig = cliBindings?.config?.takeIf { restoreSourceRotations }
        fun configOf(candidate: WorkspaceDocument) = rawConfig?.copy(rigEdits = candidate.rigEdits) ?: candidate.config()
        val config = configOf(document)
        var stack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
        require(stack.instances.isEmpty()) { "Initialize presets only into an empty stack" }
        pipeline.deferRuntimeBundles = true
        pipeline.rawSourceRotations = restoreSourceRotations && cliBindings != null && freshSource(config)
        var baseDocument = if (document.rigEdits.checkpointIndex < 0) document else {
            val stripped = document.rigEdits.copy(authoringJournal = document.rigEdits.authoringJournal.filterNot {
                RigCheckpoint.isRecord(it) || it["op"]?.jsonPrimitive?.contentOrNull == ArtPrimitiveJournal.OP
            })
            val ordinaryConfig = RigModifierPipeline.ordinaryConfig(configOf(document)).copy(meshOnly = true, rigEdits = stripped)
            val ordinary = pipeline.buildOrdinaryPreview(document.source, ordinaryConfig, ProgressListener { _, _ -> work.checkpoint() }, previousAtlas = null)
            val binding = ordinary.sources.bindingKey ?: pipeline.bindingKey(document.source, ordinaryConfig)
            val checkpoint = RigCheckpoint.encode(ordinary.authored, binding)
            document.copy(rigEdits = document.rigEdits.copy(authoringJournal = document.rigEdits.authoringJournal.filterNot(RigCheckpoint::isRecord) + checkpoint))
        }
        var skeleton = baseDocument.rigEdits.skeleton
        fun current() = baseDocument.copy(rigEdits = baseDocument.rigEdits.copy(skeleton = skeleton, modifierStack = stack.toJson()))
        fun build(stage: String, candidate: WorkspaceDocument = current()): RigPreviewModel = RigBuildProfile.stage("source preset: $stage") {
            work.checkpoint()
            var lastProgress: Pair<String, Double>? = null
            pipeline.buildPreview(candidate.source, configOf(candidate), ProgressListener { message, fraction ->
                work.checkpoint()
                if (lastProgress != (message to fraction)) {
                    lastProgress = message to fraction
                    work.progress(fraction.toFloat(), "$stage: $message")
                }
            })
        }
        // Planning needs the package graph, but making the ordinary source meshes only needs the empty stack.
        val catalog = FutureTask { RigModifierAlgorithms.registry }.also {
            Thread.ofVirtual().name("psd2live-preset-catalog").start(it)
        }
        var model: RigPreviewModel
        val targets = try {
            model = build("author preview")
            model.rig.puppet.drawables.filter { it.mesh != null && it.id.raw in model.rig.ownLayerIdByDrawableId }
                .map { ModifierTarget("mesh", it.id.raw) }.also {
                    if (it.isNotEmpty()) RigBuildProfile.stage("source preset: wait for modifier catalog") {
                        try { catalog.get() }
                        catch (failure: ExecutionException) { throw failure.cause ?: failure }
                    }
                }
        } finally {
            catalog.cancel(true)
        }
        if (targets.isEmpty()) {
            require(requestedVersions.isEmpty()) { "Cannot select preset versions without mesh targets" }
            return Plan(document) {
                if (rawConfig == null) model.runtimeBundle.materialize()
                model
            }
        }
        // Import and CLI callers preserve their configured recipe unless a template tier is explicitly selected.
        val tiers = when (richness) {
            null -> ModuleTier.entries.toSet()
            "base" -> emptySet()
            "minimal" -> setOf(ModuleTier.CORE)
            "standard" -> setOf(ModuleTier.CORE, ModuleTier.MAJOR)
            "full" -> ModuleTier.entries.toSet()
            else -> throw IllegalArgumentException("Unknown preset richness: $richness")
        }
        val excludedModules = buildSet {
            addAll(WorkspaceModifierPlan.PRESET_EXCLUDED_MODULES)
            if (choices.clothing) add("outfit.ribbons")
        }
        val subject = RecipeSubject.of(model.analysis)
        val fittedFace = RigModules.builds(RigModules.FACE_DEPTH_TURN, config, subject)
        val types = buildList {
            // Body and hair bindings may rebase mesh coordinates in the neutral head frame.
            // Finish base frame changes before mouth source topology is consumed by add-ons.
            for (area in listOf("eye", "brow", "face", "body", "hair", "mouth"))
                add(if (area == "face" && fittedFace) RigLegacyBindings.FITTED_FACE else config.recipe.base(area).id)
            addAll(RigModules.modules.filter {
                RigModules.builds(it, config, subject) &&
                    it.id !in excludedModules &&
                    it.tier in tiers
            }.map { it.id }.filter { RigLegacyBindings.find(it) != null })
        }
        val group = if (config.recipe.modern) "modern" else "legacy"
        stack = WorkspaceModifierPlan.plan(model, stack, buildJsonObject {
            put("group", "$group-${richness ?: "standard"}")
            put("targets", JsonArray(targets.map { buildJsonObject { put("kind", it.kind); put("id", it.id) } }))
        }, types).first
        stack = stack.copy(instances = stack.instances.map { entry ->
            val spec = RigLegacyBindings.find(entry.type)
            val settings = buildJsonObject {
                entry.config.forEach { (key, value) -> put(key, value) }
                if (entry.type == RigSourceModifiers.SCAFFOLD) {
                    put("featureDisplacement", config.featureDisplacementEnabled)
                    put("frontHairSway", !config.hairSimulationFront); put("backHairSway", !config.hairSimulationBack)
                }
                if (spec != null) {
                    if (spec.strength) put("strength", if (spec.area == "body") config.bodyStrength else config.headTurnStrength)
                    if (spec.fields.isNotEmpty()) putJsonObject("tuning") { spec.fields.forEach { put(it.id, it.get(config.rigTuning)) } }
                    if (spec.hasPhysics) put("physicsEnabled", config.generatePhysics)
                    if (spec.mouthOutline) config.mouthColor?.let { put("color", it and 0xffffff) }
                    if (spec.knobs.isNotEmpty()) putJsonObject("values") {
                        for (knob in spec.knobs) put(knob.id, when {
                            spec.seeThrough -> config.seeThroughOpacity * 100f
                            spec.mouthOutline -> config.mouthThickness
                            entry.type == RigLegacyBindings.FITTED_FACE -> config.recipe.value(RigModules.FACE_DEPTH_TURN.id, knob.id)
                            spec.module != null -> config.recipe.value(entry.type, knob.id)
                            else -> config.recipe.baseValue(spec.area, knob.id)
                        })
                    }
                }
            }
            entry.copy(config = settings, presetGroup = group)
        })
        val lockedVersions = requestedVersions.mapValues { (type, version) ->
            require(stack.instances.any { it.type == type }) { "Preset has no modifier of type $type" }
            val reference = requireNotNull(BuiltinModifierPlugins.reference(type, version)) {
                "Unknown bundled modifier $type@$version"
            }
            require(ModifierPluginCatalog.available(type, version, reference)) { "Bundled modifier $type@$version is unavailable" }
            version to reference
        }
        if (lockedVersions.isNotEmpty()) {
            stack = stack.copy(instances = stack.instances.map { entry ->
                lockedVersions[entry.type]?.let { (version, plugin) -> entry.copy(version = version, plugin = plugin) } ?: entry
            })
        }
        if (cliBindings == null) {
            stack = SemanticOutputAliases.forPresetStack(model, config, stack)
            stack = stack.copy(instances = RigPartFolding.foldAll(stack.instances, pluginOverrides.keys + requestedVersions.keys,
                freshInstanceIds = stack.instances.filter { it.type !in requestedVersions }.mapTo(hashSetOf()) { it.id }))
        }
        if (cliBindings != null) stack = cliBindings.bindings(model, stack)
        stack = stack.withSkeleton(skeleton)
        val hadIncomingLandmarks = baseDocument.rigEdits.landmarks != null
        if (baseDocument.rigEdits.importedCmo3 == null) {
            val seedConfig = RigMeshSeed.seedRecipeConfig(configOf(baseDocument), stack)
            val fittedTags = RigMeshSeed.fittedLidTags(seedConfig)
            val existingSeeds = baseDocument.rigEdits.meshSeeds
            val editedLayers = baseDocument.meshOverrides.keys + baseDocument.rigEdits.authoringJournal.mapNotNull { entry ->
                if (entry["op"]?.jsonPrimitive?.contentOrNull in setOf("canvas_topology", RasterMeshJournal.OP)) {
                    val id = entry["id"]?.jsonPrimitive?.contentOrNull
                    id?.let { model.baseRig.layerIdByDrawableId[it] ?: it }
                } else null
            }
            val layersToSeed = model.analysis.layers.mapNotNull { layer ->
                val layerId = layer.source.id.raw
                when {
                    layer.opaquePixels <= 0 -> null
                    layerId !in existingSeeds -> layerId
                    layer.semantic.tag in fittedTags && layerId !in editedLayers -> layerId
                    else -> null
                }
            }.toSet()
            val captured = if (layersToSeed.isNotEmpty()) RigMeshSeed.captureNeutral(model, seedConfig, pipeline.meshCache, layersToSeed) else emptyMap()
            val nextSeeds = if (captured.isEmpty()) existingSeeds else existingSeeds + captured
            val pinnedIds = RigMeshSeed.pinnedDrawableIds(model, baseDocument.rigEdits.splitDrawableIds, nextSeeds)
            val layersByMesh = LinkedHashMap<String, String>(model.baseRig.layerIdByDrawableId)
            for ((layerId, meshId) in pinnedIds) layersByMesh.putIfAbsent(meshId, layerId)
            val seededDocument = if (captured.isEmpty() && pinnedIds == baseDocument.rigEdits.splitDrawableIds) baseDocument
                else baseDocument.copy(rigEdits = baseDocument.rigEdits.copy(meshSeeds = nextSeeds, splitDrawableIds = pinnedIds))
            val nextLandmarks = seededDocument.rigEdits.landmarks
                ?: io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.capture(
                    model.modifierAuthorAnalysis ?: model.analysis,
                    configOf(seededDocument),
                    layersByMesh,
                    pipeline.meshCache,
                    if (captured.isNotEmpty() && existingSeeds.isEmpty() &&
                        baseDocument.rigEdits.authoringJournal.isEmpty() && freshSource(configOf(baseDocument))) {
                        null
                    } else {
                        model.rig.modifierOutput
                    },
                )
            if (seededDocument !== baseDocument || nextLandmarks != baseDocument.rigEdits.landmarks) {
                baseDocument = seededDocument.copy(rigEdits = seededDocument.rigEdits.copy(
                    landmarks = nextLandmarks,
                ))
            }
        }
        model = build("binding preview")
        if (!hadIncomingLandmarks && baseDocument.rigEdits.importedCmo3 == null) {
            val bindingIr = model.rig.modifierOutput
            if (bindingIr != null) {
                val anchoredLandmarks = io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.syncWithIr(
                    bindingIr,
                    baseDocument.rigEdits.landmarks,
                )
                if (anchoredLandmarks != null && anchoredLandmarks != baseDocument.rigEdits.landmarks) {
                    baseDocument = baseDocument.copy(rigEdits = baseDocument.rigEdits.copy(landmarks = anchoredLandmarks))
                }
            }
        }
        if (choices.skeleton && skeleton == null) {
            skeleton = SkeletonAutoBuilder.build(model)
            stack = stack.withSkeleton(skeleton)
            model = build("skeleton preview")
        }
        val parameters = model.rig.puppet.parameters.associateBy { it.id.raw }
        val available = parameters.keys
        val claimed = model.rig.modifierOutput!!.physics.groups.flatMapTo(HashSet()) { it.outputs.map { output -> output.parameter } }
        if (config.generatePhysics) for (rule in PhysicsGenerator.presetRules(
            PhysicsGenerator.Presets(config.physicsFrontHair, config.physicsBackHair, config.physicsEyeJelly), available)) {
            if (PhysicsCatalog.issueOf(rule, available) != null || rule.outputs.any { it.parameter in claimed }) continue
            stack = stack.add("physics", 1, targets, rule.toJson(), group,
                outputAliases = if (cliBindings == null) emptyMap() else mapOf("physics" to rule.id))
            claimed += rule.outputs.map { it.parameter }
        }
        if (config.exportMotions) for (name in MotionClips.BUILTIN_NAMES) {
            val enabled = when (name) {
                "Idle" -> config.motionBasic && config.motionIdle
                "Blink" -> config.motionBasic && config.motionBlink
                "Nod" -> config.motionBasic && config.motionNod
                "Shake" -> config.motionBasic && config.motionShake
                "Talk" -> config.motionBasic && MotionPresetSettings.natural(config)
                else -> config.motionSkeleton
            }
            val settings = MotionPresetSettings.of(config, name)
            if (!enabled || settings.deleted || settings.disabled) continue
            val tracks = MotionPresets.tracks(name, skeleton, settings,
                if (name == "Idle" && config.exportIncludePhysics) claimed else emptySet())
            val curves = tracks.filter { it.parameterId in available }.distinctBy { it.parameterId }
            if (curves.isEmpty()) continue
            // Speech uses an intentional jump where two syllables share a timestamp.
            val ranges = curves.associate { curve ->
                val parameter = parameters.getValue(curve.parameterId)
                curve.parameterId to MotionParameterRange(parameter.min, parameter.max, parameter.repeat)
            }
            val clip = MotionClip("template", name, loop = MotionPresets.loops(name),
                duration = MotionPresets.duration(name, tracks, settings).takeIf { it > 0f } ?: 2f,
                curves = curves, capturedRanges = ranges)
            val named = cliBindings?.motion(clip) ?: clip
            val roles = if (name == "Blink") mapOf("EyeBlink" to listOf("ParamEyeLOpen", "ParamEyeROpen").filter { it in available }) else emptyMap()
            stack = stack.add("motion", 1, targets, MotionClips.toJson(named.copy(parameterRoles = roles)), group,
                outputAliases = if (cliBindings == null) emptyMap() else mapOf("motion" to name))
        }
        // Physics and clips reference the binding parameters without changing the rest geometry.
        // All simulation presets can therefore plan against the same evaluated binding.
        val selected = buildList {
            val present = PhysicsGenerator.Presets.present(model.analysis)
            if (present.frontHair && choices.frontHair == WorkspaceInitialHair.SIMULATION) add("front_hair")
            if (present.backHair && choices.backHair == WorkspaceInitialHair.SIMULATION) add("back_hair")
            if (choices.clothing && model.analysis.layers.any { it.semantic.tag in ModelPresets.CLOTHING_TAGS && it.opaquePixels > 0 }) add("clothing")
        }
        for (preset in selected) {
            stack = WorkspaceModifierPlan.simulationPreset(model, stack, targets, preset, allowNoLooseClothing = true).first
        }
        stack = stack.copy(instances = stack.instances.map {
            val captured = WorkspaceModifierEdits.captureParameterProviders(it.copy(presetGroup = group), model, stopAtConsumer = true)
            pluginOverrides[captured.type]?.let { (overrideType, overridePlugin) ->
                captured.copy(type = overrideType, version = 1, plugin = overridePlugin)
            } ?: captured
        })
        RigModifierAlgorithms.evaluator().validateOrder(stack)
        RigBuildProfile.mark("source preset: begin simulation")
        stack = RigBuildProfile.stage("source preset: simulation preparation") {
            WorkspaceModifierSimulation.prepare(current(), stack, work, pipeline = pipeline, isolateFailures = true)
        }
        val candidate = current().let { it.copy(rigEdits = it.rigEdits.withSkeletonNode()) }
        return Plan(candidate) {
            val finalModel = build("final preview", candidate)
            work.checkpoint()
            if (rawConfig == null) finalModel.runtimeBundle.materialize()
            work.checkpoint()
            finalModel
        }
    }

    internal fun freshSource(config: PipelineConfig): Boolean =
        config.rigEdits.copy(modifierStack = null, meshSeeds = emptyMap(), splitDrawableIds = emptyMap(), landmarks = null) == RigEditOverlay.Empty &&
            config.meshOverrides.isEmpty() && config.parentOverrides.isEmpty() &&
            !config.deferRig && config.rigPendingLayerIds.isEmpty()
}
