/**
 * Compiles evaluated rigs and SSOT scenes into neutral RigIR for preview and
 * all export targets, including texture pages, physics, motions, and extensions.
 */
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
import io.github.psd2live.document.settings.MotionPresetSettings

/**
 * Compiles an evaluated rig into the neutral [RigIR] every exporter reads: the rig itself, its packed
 * texture pages, the active physics and the motions the export settings select, already compiled from
 * their presets into curves.
 */
object RigIrCompiler {
    /** Keep standard runtime groups in the same order before and after materializing a stack prefix. */
    fun orderedParameterRoles(roles: List<ParameterRole>): List<ParameterRole> {
        val order = listOf("EyeBlink", "LipSync", "Breath", "AngleX", "AngleY", "AngleZ", "BodyAngleX", "EyeBallX", "EyeBallY")
        return roles.distinct().sortedBy { order.indexOf(it.role).takeIf { index -> index >= 0 } ?: order.size }
    }

	fun compile(
		preview: RigPreviewModel,
		tileArt: Boolean = false,
		simulations: Boolean = false,
		allowMissingPlugins: Boolean = false,
		includeTexturePngs: Boolean = true,
	): RigIR {
        if (!allowMissingPlugins) {
            preview.config.rigEdits.modifierStack?.let {
                ModifierPluginCatalog.requireAvailable(io.github.psd2live.core.modifier.RigModifierStack.fromJson(it))
            }
        }
        return compile(preview.analysis, preview.atlas, preview.rig, preview.config, tileArt, simulations, includeTexturePngs)
    }

	/**
	 * [tileArt] adds every tile's unpacked source pixels, which only formats with editable source layers need;
	 * [simulations] the baked simulations as the runtime's advanced mode plays them, each calibrated anew (a second
	 * or so each), which only the runtime's own targets read.
	 */
	fun compile(
		analysis: PipelineAnalysis,
		atlas: PackedAtlas,
		rig: BuiltRig,
		config: PipelineConfig,
		tileArt: Boolean = false,
		simulations: Boolean = false,
		includeTexturePngs: Boolean = true,
	): RigIR {
        rig.modifierOutput?.let { output ->
            val roles = orderedParameterRoles(authoredRoles(rig, config, parameterIds(rig)) + output.parameterRoles)
            val evaluated = RigIrMapper.toIr(rig.puppet, physics = output.physics, clips = output.clips, parameterRoles = roles)
                .copy(restPose = output.restPose)
            val assembled = assemble(analysis, atlas, rig, config, evaluated, authoredMeshOnly(config), tileArt, simulations = false, applyExtensions = !simulations, includeTexturePngs = includeTexturePngs)
            return if (simulations) assembled.copy(advanced = modifierSimulations(rig, config, output, assembled, assembled.advanced))
                else CubismBlendShapes.lawfulIr(assembled)
        }
        if (config.rigEdits.modifierStack != null) {
            val meshOnly = authoredMeshOnly(config)
            val available = parameterIds(rig)
            val physicsGroups = PhysicsCatalog.ordered(config.rigEdits.physicsEdits, config.rigEdits.physicsOrder) { it.id }
                .filter { it.id !in config.rigEdits.disabledPhysicsIds && PhysicsCatalog.issueOf(it, available)?.blocking != true }
            val puppet = io.github.psd2live.core.interior.InteriorLifecycle.exportModel(rig.puppet, config.rigEdits, physicsGroups)
            val exported = rig.copy(puppet = puppet)
            val ids = parameterIds(exported)
            val physics = Physics(physicsGroups.map(Physics3Json::group), config.rigEdits.physicsFps.toFloat())
            val roles = authoredRoles(exported, config, ids)
            val restPose = (if (meshOnly) defaultMouthRest(config) else emptyMap()) + exported.authoredRestPose.filterKeys { it in ids }
            val generated = RigIrMapper.toIr(
                puppet,
                physics = physics,
                clips = clips(exported, config, emptyList(), ids, generatePresets = false, meshOnly = meshOnly),
                parameterRoles = roles,
            ).copy(restPose = restPose)
            val assembled = assemble(analysis, atlas, exported, config, generated, meshOnly, tileArt, simulations, includeTexturePngs = includeTexturePngs)
            return if (simulations) assembled else CubismBlendShapes.lawfulIr(assembled)
        }
        val physicsGroups = PhysicsCatalog.active(analysis, config, rig.puppet.parameters.mapTo(linkedSetOf()) { it.id.raw }, rig.puppet)
        val puppet = io.github.psd2live.core.interior.InteriorLifecycle.exportModel(rig.puppet, config.rigEdits, physicsGroups)
        val exported = rig.copy(puppet = puppet)
        val ids = parameterIds(exported)
        val physics = Physics(physicsGroups.map(Physics3Json::group), config.rigEdits.physicsFps.toFloat())
        val roles = generatedParameterRoles(ids, config)
        val generated = RigIrMapper.toIr(puppet, physics = physics, clips = clips(exported, config, physicsGroups, ids), parameterRoles = roles)
            .copy(restPose = restPoseOf(exported, config))
        val assembled = assemble(analysis, atlas, exported, config, generated, config.meshOnly, tileArt, simulations, includeTexturePngs = includeTexturePngs)
        return if (simulations) assembled else CubismBlendShapes.lawfulIr(assembled)
    }

    /**
     * Primary Immediate-Mode SSOT compilation entry: compiles `(AssetPool, SceneState, AtlasBuildOutput)` directly
     * into neutral [RigIR] for preview and all 8 export targets (`moc3`, `cmo3`, `p2lrt`, `web`, `spine`,
     * `dragonbones`, `gltf`, `unity`) without running `RigBuilder` or replaying any legacy journal.
     *
     * Projects each `ArtMeshNode.assetUvs` through [AtlasBuildOutput.projectMeshPageUvs] so `SOLID_COLLAPSED`
     * and `EMPTY_COLLAPSED` UVs hit swatch center (zero border-alpha fade) and populates `tileArt`, `tiles`,
     * and `authoring.sources` when [tileArt] is true (for `Cmo3Target`).
     */
    fun compileScene(
        assets: io.github.psd2live.document.asset.AssetPool,
        scene: io.github.psd2live.document.scene.SceneState,
        atlasOutput: io.github.psd2live.core.atlas.AtlasBuildOutput,
        rigEdits: RigEditOverlay = RigEditOverlay.Empty,
        config: PipelineConfig = PipelineConfig(),
        tileArt: Boolean = false,
        simulations: Boolean = false,
        includeTexturePngs: Boolean = true,
        analysis: PipelineAnalysis? = null,
    ): RigIR {
        val mergedClips = if (scene.motions.isEmpty()) rigEdits.motionClips
        else {
            val seen = scene.motions.mapTo(HashSet()) { it.id }
            scene.motions + rigEdits.motionClips.filterNot { it.id in seen }
        }
        val mergedPhysics = if (scene.physics.isEmpty()) rigEdits.physicsEdits
        else {
            val seen = scene.physics.mapTo(HashSet()) { it.id }
            scene.physics + rigEdits.physicsEdits.filterNot { it.id in seen }
        }
        val effectiveOverlay = rigEdits.copy(
            motionClips = mergedClips,
            physicsEdits = mergedPhysics,
            hitAreas = scene.hitAreas.ifEmpty { rigEdits.hitAreas },
        )
        val effectiveConfig = config.copy(rigEdits = effectiveOverlay)
        val isExternal = effectiveConfig.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL ||
            atlasOutput.plan.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL
        val useGeneratedDefaults = !isExternal && effectiveOverlay.modifierStack == null
        val meshOnly = if (effectiveOverlay.modifierStack != null) authoredMeshOnly(effectiveConfig) else effectiveConfig.meshOnly
        val rawBuiltRig = io.github.psd2live.core.scene.SceneStateMapper.toBuiltRig(scene, atlasOutput.plan, effectiveConfig.runtimeTarget)
        val sceneAnalysis = analysis ?: run {
            val dummySource = io.github.psd2live.document.asset.AssetBackedSourceArt(
                widthPx = scene.canvasWidth.coerceAtLeast(1),
                heightPx = scene.canvasHeight.coerceAtLeast(1),
                assets = assets,
                records = scene.layers,
                groups = emptyList(),
            )
            val classified = if (isExternal) emptyList()
            else dummySource.layers.map { CharacterAnalyzer.classify(it, effectiveConfig) }
            val box = Bounds(0f, 0f, dummySource.widthPx.toFloat(), dummySource.heightPx.toFloat())
            val anchors = if (classified.any { it.opaquePixels > 0 }) CharacterAnalyzer.anchorsFor(classified)
            else RigAnchors(box, box, box, box.centerX, box.centerY, box.centerX, box.bottom, box.centerY, box.bottom)
            PipelineAnalysis.lazyPreview(dummySource, classified, anchors, emptyList()) { PreviewRenderer.composite(dummySource) }
        }
        val available = parameterIds(rawBuiltRig)
        val activePhysicsEdits = if (useGeneratedDefaults) {
            PhysicsCatalog.active(sceneAnalysis, effectiveConfig, available, rawBuiltRig.puppet)
        } else {
            PhysicsCatalog.ordered(effectiveOverlay.physicsEdits, effectiveOverlay.physicsOrder) { it.id }
                .filter { it.id !in effectiveOverlay.disabledPhysicsIds && PhysicsCatalog.issueOf(it, available)?.blocking != true }
        }
        val exportedPuppet = io.github.psd2live.core.interior.InteriorLifecycle.exportModel(
            rawBuiltRig.puppet,
            effectiveOverlay,
            activePhysicsEdits,
        )
        val builtRig = rawBuiltRig.copy(puppet = exportedPuppet)
        val ids = parameterIds(builtRig)
        val activePhysics = activePhysicsEdits.map(Physics3Json::group)
        val compiledClips = clips(
            rig = builtRig,
            config = effectiveConfig,
            physicsGroups = if (useGeneratedDefaults) activePhysicsEdits else emptyList(),
            parameterIds = ids,
            generatePresets = useGeneratedDefaults,
            meshOnly = meshOnly,
        )
        val roles = if (useGeneratedDefaults && builtRig.authoredParameterRoles.isEmpty()) {
            generatedParameterRoles(ids, effectiveConfig)
        } else {
            authoredRoles(builtRig, effectiveConfig, ids)
        }
        val restPose = if (effectiveOverlay.modifierStack != null) {
            (if (meshOnly) defaultMouthRest(effectiveConfig) else emptyMap()) + builtRig.authoredRestPose.filterKeys { it in ids }
        } else {
            restPoseOf(builtRig, effectiveConfig)
        }
        val base = RigIrMapper.toIr(
            model = builtRig.puppet,
            physics = Physics(activePhysics, effectiveOverlay.physicsFps.toFloat()),
            clips = compiledClips,
            parameterRoles = roles,
        ).copy(restPose = restPose)

        val sceneMeshById = scene.meshes.associateBy { it.id }
        val tileIdByMeshId = LinkedHashMap<String, String>()
        val sourceId = PuppetSourceAtlas.SOURCE_ID_RAW
        val textureTiles = ArrayList<io.github.psd2live.format.model.TextureTile>()
        val tileArtList = ArrayList<TileArt>()
        val sourceLayers = ArrayList<io.github.psd2live.format.model.SourceLayer>()
        if (tileArt) {
            val layerById = scene.layers.associateBy { it.id.raw }
            for (placement in atlasOutput.plan.placements.values) {
                val asset = assets.asset(placement.assetId) ?: continue
                val tileId = PuppetSourceAtlas.tileIdFor(placement.islandId).raw
                val layerKey = placement.islandId
                val layerRec = placement.meshIds.firstNotNullOfOrNull { mid ->
                    sceneMeshById[mid]?.layerId?.let(layerById::get)
                }
                val isCollapsed = placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED ||
                    placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.EMPTY_COLLAPSED
                val tileW: Int
                val tileH: Int
                val tileRgba: ByteArray
                val tilePlacement: io.github.psd2live.format.model.TilePlacement
                if (isCollapsed) {
                    tileW = placement.width.coerceAtLeast(1)
                    tileH = placement.height.coerceAtLeast(1)
                    tileRgba = ByteArray(tileW * tileH * 4)
                    if (placement.kind == io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED) {
                        val r = ((placement.collapsedRgba ushr 24) and 0xFF).toByte()
                        val g = ((placement.collapsedRgba ushr 16) and 0xFF).toByte()
                        val b = ((placement.collapsedRgba ushr 8) and 0xFF).toByte()
                        val a = (placement.collapsedRgba and 0xFF).toByte()
                        var p = 0
                        while (p < tileRgba.size) {
                            tileRgba[p] = r; tileRgba[p + 1] = g; tileRgba[p + 2] = b; tileRgba[p + 3] = a
                            p += 4
                        }
                    }
                    tilePlacement = io.github.psd2live.format.model.TilePlacement(
                        page = placement.page,
                        x = placement.x.toFloat(),
                        y = placement.y.toFloat(),
                        scaleX = 1f,
                        scaleY = 1f,
                        rotation = 0f,
                    )
                } else {
                    val raster = asset.pixels.decodeRaster()
                    val sx = placement.sourceX.coerceIn(0, (raster.width - 1).coerceAtLeast(0))
                    val sy = placement.sourceY.coerceIn(0, (raster.height - 1).coerceAtLeast(0))
                    val sw = placement.sourceWidth.coerceIn(1, (raster.width - sx).coerceAtLeast(1))
                    val sh = placement.sourceHeight.coerceIn(1, (raster.height - sy).coerceAtLeast(1))
                    val isFullRaster = sx == 0 && sy == 0 && sw == raster.width && sh == raster.height
                    tileW = if (isFullRaster) raster.width else sw
                    tileH = if (isFullRaster) raster.height else sh
                    tileRgba = if (isFullRaster) {
                        raster.rgba
                    } else {
                        val cropped = ByteArray(sw * sh * 4)
                        val srcStride = raster.width * 4
                        val dstStride = sw * 4
                        for (row in 0 until sh) {
                            System.arraycopy(raster.rgba, (sy + row) * srcStride + sx * 4, cropped, row * dstStride, dstStride)
                        }
                        cropped
                    }
                    val origin = placement.assetPixelToPagePixel(
                        if (isFullRaster) 0f else sx.toFloat(),
                        if (isFullRaster) 0f else sy.toFloat(),
                    )
                    tilePlacement = io.github.psd2live.format.model.TilePlacement(
                        page = placement.page,
                        x = origin[0],
                        y = origin[1],
                        scaleX = placement.scaleX,
                        scaleY = placement.scaleY,
                        rotation = placement.rotationDeg,
                    )
                }
                textureTiles += io.github.psd2live.format.model.TextureTile(
                    id = tileId,
                    name = layerRec?.name ?: asset.name,
                    width = tileW,
                    height = tileH,
                    placement = tilePlacement,
                    source = io.github.psd2live.format.model.SourceRef(sourceId, layerKey, true),
                )
                tileArtList += TileArt(tileId, tileW, tileH, Bytes.wrap(tileRgba))
                sourceLayers += io.github.psd2live.format.model.SourceLayer(
                    key = layerKey,
                    name = layerRec?.name ?: asset.name,
                    groupPath = layerRec?.groupPath.orEmpty(),
                    left = layerRec?.bounds?.left ?: 0,
                    top = layerRec?.bounds?.top ?: 0,
                    width = layerRec?.bounds?.width ?: tileW,
                    height = layerRec?.bounds?.height ?: tileH,
                    visible = layerRec?.visible ?: true,
                )
                for (mid in placement.meshIds) {
                    tileIdByMeshId[mid] = tileId
                }
            }
        }

        val projectedMeshes = base.meshes.map { meshIr ->
            val node = sceneMeshById[meshIr.id]
            val placement = atlasOutput.plan.placementForMesh(meshIr.id)
                ?: node?.let { n -> atlasOutput.plan.placements.values.firstOrNull { it.assetId == n.assetId && it.sourceX == 0 && it.sourceY == 0 } }
            val pageSpec = placement?.let { atlasOutput.plan.pages.getOrNull(it.page) }
            val geometry = meshIr.geometry?.let { g ->
                if (node != null && placement != null && pageSpec != null && pageSpec.width > 0 && pageSpec.height > 0) {
                    val assetMeta = assets.asset(node.assetId)
                    val uvs = io.github.psd2live.core.scene.SceneStateMapper.projectAssetUvsToAtlas(
                        assetUvs = node.assetUvs,
                        placement = placement,
                        pageWidth = pageSpec.width,
                        pageHeight = pageSpec.height,
                        assetWidth = assetMeta?.width ?: placement.sourceWidth,
                        assetHeight = assetMeta?.height ?: placement.sourceHeight,
                    )
                    g.copy(uvs = io.github.psd2live.format.model.Floats.wrap(uvs))
                } else g
            }
            meshIr.copy(
                page = placement?.page ?: meshIr.page,
                tile = tileIdByMeshId[meshIr.id] ?: meshIr.tile,
                geometry = geometry,
            )
        }
        val pages = if (includeTexturePngs) {
            atlasOutput.pages.parallelStream()
                .map { TexturePage(it.width, it.height, Bytes.wrap(it.pngBytes)) }
                .toList()
        } else {
            atlasOutput.pages.map { TexturePage(it.width, it.height, Bytes.Empty) }
        }
        val bindings = buildMap(scene.meshes.size + builtRig.puppet.surfaceSlices.size) {
            for (mesh in scene.meshes) {
                val p = atlasOutput.plan.placementForMesh(mesh.id)
                    ?: atlasOutput.plan.placements.values.firstOrNull { it.assetId == mesh.assetId && it.sourceX == 0 && it.sourceY == 0 }
                put(mesh.id, p?.page ?: 0)
            }
            for (slice in builtRig.puppet.surfaceSlices) {
                put(slice.id.raw, slice.texturePage.takeIf { it >= 0 } ?: get(slice.meshId.raw) ?: 0)
            }
        }
        val baseAdvanced = advanced(builtRig, effectiveConfig, base, simulations).copy(
            expressions = if (meshOnly) emptyList() else RuntimeExtras.expressions(effectiveOverlay, ids),
            hitAreas = RuntimeExtras.hitAreas(builtRig.puppet, sceneAnalysis, builtRig.layerIdByDrawableId),
            pose = if (meshOnly) null else RuntimeExtras.pose(effectiveOverlay, builtRig.puppet.parts.mapTo(HashSet()) { it.id.raw }),
        )
        val baseLandmarks = base.authoring.landmarks ?: effectiveOverlay.landmarks
        val syncedLandmarks = baseLandmarks?.let { lm ->
            io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.syncWithIr(base, lm)
        }
        val authoring = base.authoring.copy(
            sources = if (tileArt && sourceLayers.isNotEmpty()) {
                listOf(io.github.psd2live.format.model.SourceFile(sourceId, "artwork.psd", null, "psd", sourceLayers))
            } else base.authoring.sources,
            landmarks = syncedLandmarks,
        )
        val assembled = base.copy(
            meshes = projectedMeshes,
            textures = base.textures.copy(
                pages = pages,
                bindings = bindings,
                tilePages = if (tileArt) atlasOutput.pages.map { io.github.psd2live.format.model.PageSize(it.width, it.height) } else base.textures.tilePages,
                tiles = if (tileArt) textureTiles else base.textures.tiles,
                tileArt = if (tileArt) tileArtList else emptyList(),
            ),
            authoring = authoring,
            advanced = applyRuntimeExtensions(base, effectiveConfig, meshOnly, baseAdvanced),
            hitAreas = RigHitAreas.toIr(effectiveOverlay.hitAreas),
        )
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
            restPose = (if (meshOnly) defaultMouthRest(config) else emptyMap()) + rig.authoredRestPose.filterKeys { it in available },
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
        orderedParameterRoles(rig.authoredParameterRoles + parameterRoles(available, emptyMap(), blink = false))
            .filter { role -> role.parameters.all { it in available } }

    fun restPoseOf(rig: BuiltRig, config: PipelineConfig): Map<String, Float> {
        rig.modifierOutput?.let { return it.restPose }
        val available = parameterIds(rig)
        return defaultMouthRest(config) + rig.authoredRestPose.filterKeys { it in available }
    }

    private fun defaultMouthRest(config: PipelineConfig): Map<String, Float> {
        if (config.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) return emptyMap()
        return mapOf(StandardParameters.MOUTH_OPEN.raw to 1f)
    }

    fun generatedParameterRoles(available: Set<String>, config: PipelineConfig): List<ParameterRole> =
        parameterRoles(available, emptyMap(), config.motionBasic && config.motionBlink && !config.meshOnly)

    /** Parameter IDs assigned to Cubism's EyeBlink or LipSync groups (where Cubism forbids Repeat). */
    fun effectParameterIds(model: RigPreviewModel): Set<String> {
        val available = parameterIds(model.rig)
        val roles = buildList {
            val output = model.rig.modifierOutput
            if (output != null) {
                addAll(authoredRoles(model.rig, model.config, available))
                addAll(output.parameterRoles)
            } else if (model.rig.authoredParameterRoles.isNotEmpty()) {
                addAll(authoredRoles(model.rig, model.config, available))
            } else {
                addAll(generatedParameterRoles(available, model.config))
            }
        }
        return roles.filter { it.role == "EyeBlink" || it.role == "LipSync" }
            .flatMapTo(HashSet()) { it.parameters }
    }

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
                         syncLandmarks: Boolean = true, includeTexturePngs: Boolean = true): RigIR {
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
        val compiledPages = if (includeTexturePngs) {
            atlas.pages.parallelStream().map { TexturePage(it.width, it.height, Bytes.wrap(it.png)) }.toList()
        } else {
            atlas.pages.map { TexturePage(it.width, it.height, Bytes.Empty) }
        }
        return base.copy(
            textures = base.textures.copy(
                pages = compiledPages,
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

    fun applyRuntimeExtensions(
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
			switches, physicsDriven, emptyMap(), generatePresets && MotionPresetSettings.natural(config), config.rigEdits.motionSources)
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

    fun legacyMotionTracks(config: PipelineConfig, name: String, excluded: Set<String>): List<MotionTrack> {
        return MotionPresets.tracks(name, config.rigEdits.skeleton, MotionPresetSettings.of(config, name), excluded)
    }

    /** Ordinary clips can key parameters produced by the stack, which the authored input cannot resolve yet. */
    fun completeDeferredMotionTracks(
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
