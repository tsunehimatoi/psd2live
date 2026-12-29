package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.format.model.AdvancedIR
import io.github.psd2live.format.model.Bytes
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.ClipEvent
import io.github.psd2live.format.model.ParameterRole
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TexturePage
import io.github.psd2live.format.model.TileArt
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.ModifierPluginCatalog
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.core.sim.SimExport
import kotlinx.serialization.json.*

/**
 * Compiles an evaluated rig into the neutral [RigIR] every exporter reads: the rig itself, its packed
 * texture pages, the active physics and the motions the export settings select, already compiled from
 * their presets into curves.
 */
internal object RigIrCompiler {
    /** Keep standard runtime groups in the same order before and after materializing a stack prefix. */
    internal fun orderedParameterRoles(roles: List<ParameterRole>): List<ParameterRole> {
        val order = listOf("EyeBlink", "LipSync", "Breath", "AngleX", "AngleY", "AngleZ", "BodyAngleX", "EyeBallX", "EyeBallY")
        return roles.distinct().sortedBy { order.indexOf(it.role).takeIf { index -> index >= 0 } ?: order.size }
    }

	fun compile(
		preview: RigPreviewModel,
		tileArt: Boolean = false,
		simulations: Boolean = false,
		allowMissingPlugins: Boolean = false,
	): RigIR {
        if (!allowMissingPlugins) {
            preview.config.rigEdits.modifierStack?.let {
                ModifierPluginCatalog.requireAvailable(io.github.psd2live.core.modifier.RigModifierStack.fromJson(it))
            }
        }
        return compile(preview.analysis, preview.atlas, preview.rig, preview.config, tileArt, simulations)
    }

	/**
	 * [tileArt] adds every tile's unpacked source pixels, which only formats with editable source layers need;
	 * [simulations] the baked simulations as the runtime's advanced mode plays them, each calibrated anew (a second
	 * or so each), which only the runtime's own targets read.
	 */
	fun compile(analysis: PipelineAnalysis, atlas: PackedAtlas, rig: BuiltRig, config: PipelineConfig, tileArt: Boolean = false,
				simulations: Boolean = false): RigIR {
        rig.modifierOutput?.let { output ->
            val roles = orderedParameterRoles(authoredRoles(rig, config, parameterIds(rig)) + output.parameterRoles)
            val evaluated = RigIrMapper.toIr(rig.puppet, physics = output.physics, clips = output.clips, parameterRoles = roles)
                .copy(restPose = output.restPose)
            val assembled = assemble(analysis, atlas, rig, config, evaluated, authoredMeshOnly(config), tileArt, simulations = false, applyExtensions = !simulations)
            return if (simulations) assembled.copy(advanced = modifierSimulations(rig, config, output, assembled, assembled.advanced))
                else CubismBlendShapes.lawfulIr(assembled)
        }
        val physicsGroups = PhysicsCatalog.active(analysis, config, rig.puppet.parameters.mapTo(linkedSetOf()) { it.id.raw }, rig.puppet)
        val puppet = io.github.psd2live.core.interior.InteriorLifecycle.exportModel(rig.puppet, config.rigEdits, physicsGroups)
        val exported = rig.copy(puppet = puppet)
        val ids = parameterIds(exported)
        val physics = Physics(physicsGroups.map(Physics3Json::group), config.rigEdits.physicsFps.toFloat())
        val roles = generatedParameterRoles(ids, config)
        val generated = RigIrMapper.toIr(puppet, physics = physics, clips = clips(exported, config, physicsGroups, ids), parameterRoles = roles)
            .copy(restPose = restPoseOf(exported, config))
        val assembled = assemble(analysis, atlas, exported, config, generated, config.meshOnly, tileArt, simulations)
        return if (simulations) assembled else CubismBlendShapes.lawfulIr(assembled)
    }

    /** Compile editable author content without consulting the legacy preset settings. */
    fun compileAuthored(analysis: PipelineAnalysis, atlas: PackedAtlas, rig: BuiltRig, config: PipelineConfig,
                        tileArt: Boolean = false): RigIR {
        val meshOnly = authoredMeshOnly(config)
        val available = parameterIds(rig)
        val groups = PhysicsCatalog.ordered(config.rigEdits.physicsEdits, config.rigEdits.physicsOrder) { it.id }
            .filter { it.id !in config.rigEdits.disabledPhysicsIds && PhysicsCatalog.issueOf(it, available)?.blocking != true }
            .map(Physics3Json::group)
        val motions = clips(rig, config, emptyList(), available, generatePresets = false, meshOnly = meshOnly)
        val authored = RigIrMapper.toIr(rig.puppet, physics = Physics(groups, config.rigEdits.physicsFps.toFloat()),
            clips = motions, parameterRoles = rig.authoredParameterRoles.filter { role -> role.parameters.all { it in available } }).copy(
            restPose = (if (meshOnly) legacyMouthRest(config) else emptyMap()) + rig.authoredRestPose.filterKeys { it in available },
        )
        return assemble(analysis, atlas, rig, config, authored, meshOnly, tileArt, simulations = false, includeExpressions = false, syncLandmarks = false)
    }

    private fun authoredMeshOnly(config: PipelineConfig): Boolean {
        if (!config.meshOnly) return false
        val stack = config.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return false
        return stack.meshOnlyExport || (stack.instances.none { it.enabled } && stack.appliedCapabilities.isEmpty())
    }

    private fun parameterIds(rig: BuiltRig): Set<String> = rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }

    private fun authoredRoles(rig: BuiltRig, config: PipelineConfig, available: Set<String>): List<ParameterRole> =
        orderedParameterRoles(rig.authoredParameterRoles + parameterRoles(available, config.rigEdits.idRenames.parameters, blink = false))
            .filter { role -> role.parameters.all { it in available } }

    internal fun restPoseOf(rig: BuiltRig, config: PipelineConfig): Map<String, Float> {
        rig.modifierOutput?.let { return it.restPose }
        val available = parameterIds(rig)
        return legacyMouthRest(config) + rig.authoredRestPose.filterKeys { it in available }
    }

    private fun legacyMouthRest(config: PipelineConfig): Map<String, Float> {
        if (config.rigEdits.importedCmo3 != null) return emptyMap()
        val mouth = StandardParameters.MOUTH_OPEN.raw
        return mapOf((config.rigEdits.idRenames.parameters[mouth] ?: mouth) to 1f)
    }

    internal fun generatedParameterRoles(available: Set<String>, config: PipelineConfig): List<ParameterRole> =
        parameterRoles(available, config.rigEdits.idRenames.parameters, config.motionBasic && config.motionBlink && !config.meshOnly)

    private fun parameterRoles(available: Set<String>, renames: Map<String, String>, blink: Boolean): List<ParameterRole> = buildList {
        // An ID conversion changes the ID the role refers to, not the role.
        fun standard(id: String) = renames[id] ?: id
        if (blink) add(ParameterRole("EyeBlink", listOf(standard("ParamEyeLOpen"), standard("ParamEyeROpen"))))
        add(ParameterRole("LipSync", listOf(standard("ParamMouthOpenY"))))
        for ((role, id) in listOf("Breath" to "ParamBreath", "AngleX" to "ParamAngleX", "AngleY" to "ParamAngleY", "AngleZ" to "ParamAngleZ",
                "BodyAngleX" to "ParamBodyAngleX", "EyeBallX" to "ParamEyeBallX", "EyeBallY" to "ParamEyeBallY")) {
            if (standard(id) in available) add(ParameterRole(role, listOf(standard(id))))
        }
    }

    private fun assemble(analysis: PipelineAnalysis, atlas: PackedAtlas, rig: BuiltRig, config: PipelineConfig,
                         base: RigIR, meshOnly: Boolean, tileArt: Boolean, simulations: Boolean,
                         includeExpressions: Boolean = true, applyExtensions: Boolean = true,
                         syncLandmarks: Boolean = true): RigIR {
        val puppet = rig.puppet
        val baseAdvanced = advanced(rig, config, base, simulations).copy(
            expressions = if (meshOnly || !includeExpressions) emptyList() else RuntimeExtras.expressions(config.rigEdits, parameterIds(rig)),
            hitAreas = RuntimeExtras.hitAreas(puppet, analysis, rig.layerIdByDrawableId),
            pose = if (meshOnly) null else RuntimeExtras.pose(config.rigEdits, puppet.parts.mapTo(HashSet()) { it.id.raw }),
        )
        val baseLandmarks = base.authoring.landmarks ?: config.rigEdits.landmarks
        val syncedLandmarks = if (baseLandmarks == null || !syncLandmarks) baseLandmarks else {
            io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.syncWithIr(base, baseLandmarks)
        }
        return base.copy(
            textures = base.textures.copy(
                pages = atlas.pages.parallelStream().map { TexturePage(it.width, it.height, Bytes.wrap(it.png)) }.toList(),
                bindings = rig.pageByDrawableId,
                tileArt = if (tileArt) {
                    val layersById = analysis.layers.associate { it.source.id.raw to it.source.textureLayer.raster }
                    val fromTiles = puppet.atlas.tiles.mapNotNull { tile ->
                        val ref = tile.source ?: return@mapNotNull null
                        val raster = layersById[ref.layerKey] ?: return@mapNotNull null
                        TileArt(tile.id.raw, raster.width, raster.height, Bytes.wrap(raster.rgba))
                    }
                    val covered = fromTiles.mapTo(HashSet()) { it.tile }
                    val resolved = fromTiles + rig.modifierRasterAssets.filterNot { it.tile in covered }
                    if (resolved.isNotEmpty()) resolved
                    else PuppetSourceAtlas.rastersByTile(analysis).map { (tile, raster) ->
                        TileArt(tile.raw, raster.width, raster.height, Bytes.wrap(raster.rgba))
                    }
                } else if (config.rigEdits.modifierStack != null) rig.modifierRasterAssets else emptyList(),
            ),
            authoring = if (syncedLandmarks == base.authoring.landmarks) base.authoring else base.authoring.copy(landmarks = syncedLandmarks),
            advanced = if (applyExtensions) applyRuntimeExtensions(base = base, config = config, meshOnly = meshOnly, advanced = baseAdvanced) else baseAdvanced,
            hitAreas = RigHitAreas.toIr(config.rigEdits.hitAreas),
        )
    }

    internal fun applyRuntimeExtensions(
        base: RigIR,
        config: PipelineConfig,
        meshOnly: Boolean,
        advanced: AdvancedIR,
        simAliases: Map<String, Set<String>> = emptyMap(),
    ): AdvancedIR {
        val meshVertices = base.meshes.associate { it.id to (it.geometry?.positions?.size?.div(2) ?: 0) }
        val knownDeformers = (base.deformers.map { it.id } + base.bones.map { it.id } + advanced.virtualBones.map { it.id }).toHashSet()
        val simIndexById = LinkedHashMap<String, Int>()
        advanced.simulations.forEachIndexed { idx, sim ->
            simIndexById[sim.id] = idx
            simAliases[sim.id]?.forEach { alias -> simIndexById.putIfAbsent(alias, idx) }
        }
        val existingColliderIds = advanced.colliders.mapTo(HashSet()) { it.id }
        val standalone = config.rigEdits.colliders.filter { c ->
            c.id !in existingColliderIds &&
                (c.meshId == null || (meshVertices[c.meshId] ?: 0) > maxOf(c.vertexA, c.vertexB)) &&
                (c.deformerId == null || c.deformerId in knownDeformers)
        }
        val standaloneIr = standalone.map { c ->
            io.github.psd2live.format.model.ColliderIR(
                id = c.id,
                capsule = c.capsule,
                deformer = c.deformerId,
                mesh = c.meshId,
                vertexA = c.vertexA,
                vertexB = c.vertexB,
                ax = c.ax,
                ay = c.ay,
                bx = c.bx,
                by = c.by,
                radiusA = c.radiusA,
                radiusB = c.radiusB,
                friction = c.friction,
                mode = c.mode,
                stiffness = c.stiffness,
                restitution = c.restitution,
                normalAngle = c.normalAngle,
                openArcStart = c.openArcStart,
                openArcSweep = c.openArcSweep,
                inside = c.inside,
            )
        }
        val simulationsWithStandalone = if (standalone.isEmpty() || advanced.simulations.isEmpty()) {
            advanced.simulations
        } else {
            advanced.simulations.map { sim ->
                val aliases = (simAliases[sim.id].orEmpty() + sim.id)
                val extraIds = standalone.filter { c -> c.simIds.isEmpty() || c.simIds.any { it in aliases } }.map { it.id }
                if (extraIds.isEmpty()) sim else sim.copy(colliders = (sim.colliders + extraIds).distinct())
            }
        }
        return advanced.copy(
            simulations = simulationsWithStandalone,
            colliders = advanced.colliders + standaloneIr,
            touchPolicies = config.rigEdits.touchPolicies.filterKeys { it in meshVertices },
            meshColliders = config.rigEdits.meshColliders.filter { it.meshId in meshVertices }.map {
                val mask: Long
                val resolvedSimIds: List<String>
                if (it.simIds.isEmpty()) {
                    mask = -1L
                    resolvedSimIds = emptyList()
                } else {
                    var bits = 0L
                    val matched = LinkedHashSet<String>()
                    for (sid in it.simIds) {
                        val idx = simIndexById[sid]
                        if (idx != null) {
                            if (idx in 0..63) bits = bits or (1L shl idx)
                            advanced.simulations.getOrNull(idx)?.id?.let { canonical -> matched += canonical }
                        }
                    }
                    mask = bits
                    resolvedSimIds = matched.toList()
                }
                io.github.psd2live.format.model.MeshColliderIR(
                    it.meshId, it.friction, it.margin, it.mode,
                    it.extendTop, it.extendBottom, it.extendLeft, it.extendRight,
                    it.stiffness, it.restitution, it.normalAngle, mask,
                    it.openEdges, it.inside, resolvedSimIds,
                )
            },
            dynamicSurfaces = config.rigEdits.dynamicSurfaces.filter { it.meshId in meshVertices }.map {
                io.github.psd2live.format.model.DynamicSurfaceIR(it.id, it.meshId, it.tlU, it.tlV, it.trU, it.trV, it.brU, it.brV, it.blU, it.blV)
            },
            logicGraph = if (meshOnly) null else config.rigEdits.logicGraph?.takeIf { !it.isEmpty }?.let { edit ->
                val machines = edit.machines.map { sm ->
                    io.github.psd2live.format.model.StateMachineIR(
                        id = sm.id,
                        initialState = sm.initialState,
                        states = sm.states.map { st ->
                            io.github.psd2live.format.model.SmStateIR(
                                id = st.id,
                                clip = st.clipId,
                                layer = st.layer,
                                fadeIn = st.fadeIn,
                                onFinish = st.onFinish,
                                expression = st.expressionId,
                            )
                        },
                    )
                }
                io.github.psd2live.core.graph.LogicGraphScript.compile(edit.script, machines).graph.takeIf { !it.isEmpty }
            },
        )
    }

    private fun modifierSimulations(rig: BuiltRig, config: PipelineConfig, output: RigIR, assembled: RigIR, advanced: AdvancedIR): AdvancedIR {
        val stack = RigModifierStack.fromJson(requireNotNull(config.rigEdits.modifierStack))
        val active = rig.modifierReport?.get("entries")?.jsonArray.orEmpty().map { it.jsonObject }
            .filter { it.getValue("status").jsonPrimitive.content == "active" }
            .mapTo(HashSet()) { it.getValue("id").jsonPrimitive.content }
        val parameters = output.parameters.mapTo(HashSet()) { it.id }
        val groups = output.physics.groups.mapTo(HashSet()) { it.id }
        val simAliases = LinkedHashMap<String, Set<String>>()
        val exported = stack.instances.filter { it.type == "simulation" && it.enabled }.mapNotNull { instance ->
            val source = runCatching { RigSimEdit.fromJson(instance.config) }.getOrNull() ?: return@mapNotNull null
            if (!source.enabled) return@mapNotNull null
            // Baked simulations run when active in the modifier report; unbaked simulations still export live to .p2lrt!
            if (source.bake != null && instance.id !in active) return@mapNotNull null
            val edit = if (source.bake != null) RigModifierAlgorithms.simulationOutputs(instance, source) else source
            val aliases = source.bake?.pendulums.orEmpty().mapIndexedNotNull { index, pendulum ->
                val outputId = instance.outputId("physics:$index")
                if (outputId in groups) pendulum.id to outputId else null
            }.toMap()
            val outSimId = instance.outputId("simulation")
            simAliases[outSimId] = linkedSetOf(outSimId, instance.id, source.id)
            val scene = SimExport.export(rig.puppet, listOf(edit.copy(id = outSimId)), parameters, aliases.keys)
            Triple(
                scene.simulations.map { simulation -> simulation.copy(physicsGroups = simulation.physicsGroups.map(aliases::getValue)) },
                scene.colliders,
                scene.walls,
            )
        }
        val withSims = advanced.copy(
            simulations = exported.flatMap { it.first },
            colliders = exported.flatMap { it.second },
            wallColliders = exported.flatMap { it.third },
        )
        return applyRuntimeExtensions(assembled, config, authoredMeshOnly(config), withSims, simAliases)
    }

	/**
	 * What the runtime's advanced mode plays live that the rig bakes: the skeleton's folded bones and, with
	 * [simulations], the baked simulations and their colliders.
	 */
	private fun advanced(rig: BuiltRig, config: PipelineConfig, base: RigIR, simulations: Boolean): AdvancedIR {
		val model = rig.puppet
		val bones = rig.skeletonBinding?.virtualBones.orEmpty()
		val sims = if (!simulations) null else io.github.psd2live.core.sim.SimExport.export(model, config.rigEdits.simEdits,
			base.parameters.mapTo(HashSet()) { it.id }, base.physics.groups.mapTo(HashSet()) { it.id })
		return AdvancedIR(
			virtualBones = rig.modifierOutput?.advanced?.virtualBones ?: rig.authoredVirtualBones.ifEmpty {
                bones.map { RigIrMapper.deformerToIr(it) as io.github.psd2live.format.model.Deformer.Rotation }
            },
			simulations = sims?.simulations.orEmpty(),
			colliders = sims?.colliders.orEmpty(),
			wallColliders = sims?.walls.orEmpty(),
		)
	}

	/**
	 * The motions an export carries, in the order the runtime manifest lists them: the basic presets, the
	 * skeleton presets, then the user's own clips. An edited preset exports its clip in place of the generated
	 * one; a deleted one is left out, as is any clip with no curve on an existing parameter.
	 */
	private fun clips(rig: BuiltRig, config: PipelineConfig, physicsGroups: List<RigPhysicsEdit>, parameterIds: Set<String>,
                      generatePresets: Boolean = true, meshOnly: Boolean = config.meshOnly): List<Clip> {
		if (!config.exportMotions || meshOnly) return emptyList()
		val physicsDriven = if (generatePresets && config.exportIncludePhysics) physicsGroups.flatMapTo(HashSet()) { it.outputParameters } else emptySet()
        val switches = if (generatePresets) listOf(config.motionBasic, config.motionIdle, config.motionBlink, config.motionNod,
            config.motionShake, config.motionSkeleton) else emptyList()
		val key = ClipsKey(config.rigEdits.motionClips, rig.puppet.parameters, config.rigEdits.skeleton, config.rigEdits.motionPresets,
			switches, physicsDriven, config.rigEdits.idRenames.parameters, generatePresets && MotionPresetSettings.natural(config), config.rigEdits.motionSources)
		synchronized(clipCache) { clipCache[key] }?.let { return it }
		return compileClips(rig, config, physicsDriven, parameterIds, generatePresets).also { synchronized(clipCache) { clipCache[key] = it } }
	}

	/** Everything [compileClips] reads besides the export switches checked before it. */
	private data class ClipsKey(
		val clips: List<MotionClip>, val parameters: List<io.github.psd2live.rig.model.Parameter>, val skeleton: SkeletonSpec?,
		val presets: Map<String, MotionPresetSettings>, val switches: List<Boolean>, val physicsDriven: Set<String>,
		val renames: Map<String, String>, val natural: Boolean,
        val motionSources: Map<String, kotlinx.serialization.json.JsonObject>,
	)

	/**
	 * The last few compiled clip lists by their inputs. Every rebuild compiles them, and hashing the skeleton for
	 * each preset's generated-track lookup costs more than the rest of the IR; a geometry edit changes none of
	 * the inputs, and the clips are a pure function of the key.
	 */
	private val clipCache = object : LinkedHashMap<ClipsKey, List<Clip>>(8, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ClipsKey, List<Clip>>?) = size > 4
	}

    internal fun legacyMotionTracks(config: PipelineConfig, name: String, excluded: Set<String>): List<MotionTrack> {
        val renames = config.rigEdits.idRenames.parameters
        val original = renames.entries.associate { it.value to it.key }
        val native = MotionPresets.tracks(name, config.rigEdits.skeleton, MotionPresetSettings.of(config, name),
            excluded.mapTo(HashSet()) { original[it] ?: it })
        return MotionPresets.renamed(native, renames)
    }

    /** Ordinary clips can key parameters produced by the stack, which the authored input cannot resolve yet. */
    internal fun completeDeferredMotionTracks(
        input: RigIR, output: RigIR, parameters: List<io.github.psd2live.rig.model.Parameter>, config: PipelineConfig,
    ): RigIR {
        if (!config.exportMotions || config.rigEdits.motionClips.isEmpty() || authoredMeshOnly(config)) return output
        val stack = RigModifierStack.fromJson(requireNotNull(config.rigEdits.modifierStack))
        val owned = stack.instances.filter { it.type == "motion" }.mapTo(HashSet()) { it.outputId("motion") }
        stack.appliedNodes.values.forEach { owned.addAll(it.motionOutputs) }
        val authoredParameters = input.parameters.mapTo(HashSet()) { it.id }
        val generatedParameters = parameters.mapTo(HashSet()) { it.id.raw } - authoredParameters
        val existing = output.clips.associateByTo(LinkedHashMap()) { it.id }
        val inputClipIds = input.clips.mapTo(HashSet()) { it.id }
        val deferred = MotionClips.reconcileParameters(config.rigEdits.motionClips.filter { clip ->
            clip.enabled && clip.id !in owned &&
                (clip.id !in inputClipIds || clip.id in existing) &&
                clip.curves.any { it.parameterId in generatedParameters }
        }, parameters)
        if (deferred.isEmpty()) return output
        val stems = MotionClips.exportStems(deferred.filter { it.id !in existing }, existing.values.mapTo(HashSet()) { it.file }, includeBuiltins = true)
        for (record in deferred) {
            val previous = existing[record.id]
            val group = previous?.group ?: record.exportGroup ?: if (record.loop) "Idle" else record.name
            val file = previous?.file ?: stems.getValue(record.id)
            val compiled = authoredClip(record, group, file, config)
            existing[record.id] = if (previous == null) compiled
            else {
                val prevByParam = previous.curves.associateBy { it.parameter }
                val compByParam = compiled.curves.associateBy { it.parameter }
                val ordered = ArrayList<io.github.psd2live.format.model.Curve>()
                val seen = HashSet<String>()
                for (track in record.curves) {
                    val param = track.parameterId
                    if (!seen.add(param)) continue
                    val curve = prevByParam[param] ?: compByParam[param]?.takeIf { param in generatedParameters }
                    if (curve != null) ordered += curve
                }
                for (curve in previous.curves) {
                    if (seen.add(curve.parameter)) ordered += curve
                }
                previous.copy(curves = ordered)
            }
        }
        // Keep ordinary clips in authored motionClips order before modifier-produced clips,
        // matching the base -> modifier stack evaluation order deterministically.
        val ordinaryOrder = config.rigEdits.motionClips.filter { it.id !in owned }.mapNotNull { existing[it.id] }
        val ordinaryIds = ordinaryOrder.mapTo(HashSet()) { it.id }
        val modifierClips = existing.values.filter { it.id !in ordinaryIds }
        return output.copy(clips = ordinaryOrder + modifierClips)
    }

    private fun authoredClip(clip: MotionClip, group: String, file: String, config: PipelineConfig): Clip =
        config.rigEdits.motionSources[clip.id]?.let { AppliedMotionRecords.compile(clip, it).copy(group = group, file = file) }
            ?: Clip(clip.id, clip.name, group, file, clip.duration, clip.fps, clip.loop,
                clip.fadeIn.takeUnless { clip.runtimeDefaultFades }, clip.fadeOut.takeUnless { clip.runtimeDefaultFades },
                clip.curves.map(MotionGenerator::curve), clip.events.map { ClipEvent(it.time, it.value) })

	private fun compileClips(rig: BuiltRig, config: PipelineConfig, physicsDriven: Set<String>, parameterIds: Set<String>,
                             generatePresets: Boolean): List<Clip> {
		val clips = MotionClips.reconcileParameters(config.rigEdits.motionClips, rig.puppet.parameters)
		val result = ArrayList<Clip>()
		fun add(clip: Clip?) {
			if (clip != null && (clip.curves.any { it.parameter in parameterIds } || clip.targetCurves.isNotEmpty() ||
                clip.events.isNotEmpty() || clip.id in config.rigEdits.motionSources)) result += clip.copy(curves = clip.curves.filter { it.parameter in parameterIds })
		}
		fun builtin(name: String, exclude: Set<String> = emptySet()) {
			val settings = MotionPresetSettings.of(config, name)
			if (settings.deleted) return
			val group = MotionPresets.exportGroup(name)
			val file = MotionPresets.exportFileStem(name)
			val override = MotionClips.overrideOf(clips, name)
			if (override != null) return add(authoredClip(override, group, file, config))
			// Generated tracks name the standard parameters by their standard IDs.
			val tracks = legacyMotionTracks(config, name, exclude)
			if (tracks.isEmpty()) return
			add(Clip(name, name, group, file, MotionPresets.duration(name, tracks, settings), 30f, MotionPresets.loops(name),
				curves = tracks.map(MotionGenerator::curve)))
		}
		if (generatePresets && config.motionBasic) {
			// Parameters the exported physics drives stay out of the idle.
			if (config.motionIdle) builtin("Idle", physicsDriven)
			if (config.motionBlink) builtin("Blink")
			if (config.motionNod) builtin("Nod")
			if (config.motionShake) builtin("Shake")
			// Speech, for hosts and players without lip sync; only the `motion/natural` way makes it.
			if (MotionPresetSettings.natural(config)) builtin("Talk")
		}
		if (generatePresets && config.motionSkeleton) {
			for (preset in SkeletonMotions.presets) {
				if (config.rigEdits.motionPresets[preset.name]?.disabled == true) continue
				// A looping preset is another idle, played from the idle group beside the plain one.
				builtin(preset.name)
			}
		}
		// The user's own motions: a loop joins the idles, a one-shot is its own group under its name.
		val stems = MotionClips.exportStems(clips, result.mapTo(HashSet()) { it.file }, includeBuiltins = !generatePresets)
		for (clip in clips.filter { it.enabled && (!generatePresets || it.builtin == null) })
			add(authoredClip(clip, clip.exportGroup ?: if (clip.loop) "Idle" else clip.name, stems.getValue(clip.id), config))
		return result
	}
}
