/** Converts legacy rigs into modifier stacks or frozen static content while preserving atlas state. */
package io.github.psd2live.application

import io.github.psd2live.core.recipe.of
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.settings.RecipeSubject
import io.github.psd2live.document.settings.RigModules
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.*

/** Derive and verify a candidate entirely inside the document transaction. */
object WorkspaceModifierConversion {
    enum class Mode(val wire: String) {
        STACK("stack"),
        BAKE("bake");

        companion object {
            fun parse(raw: String?): Mode = when (raw?.lowercase()) {
                null, "stack" -> STACK
                "bake" -> BAKE
                else -> throw IllegalArgumentException("Unsupported modifier_convert mode: $raw (expected 'stack' or 'bake')")
            }
        }
    }

    data class Preview(
        val mode: Mode,
        val exactMatch: Boolean,
        val fields: List<String>,
        val objects: JsonObject,
        val modifierCount: Int,
        val candidate: WorkspaceDocument,
    ) {
        fun toJson(capture: WorkspaceCapture<RigPreviewModel>): JsonObject = buildJsonObject {
            put("state", capture.state)
            put("project_id", capture.projectId)
            put("history_node_id", capture.historyHead)
            put("revision", capture.revision)
            put("mode", mode.wire)
            put("exact_match", exactMatch)
            put("modifier_count", modifierCount)
            put("fields", JsonArray(fields.map(::JsonPrimitive)))
            put("objects", objects)
        }
    }

    fun convert(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        request: JsonObject = JsonObject(emptyMap()),
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        val mode = Mode.parse(request["mode"]?.jsonPrimitive?.contentOrNull)
        val acceptDifferences = request["accept_differences"]?.jsonPrimitive?.booleanOrNull == true
        val result = preview(document, model, mode, work)
        if (!result.exactMatch && !acceptDifferences) {
            throw WorkspaceModifierConversionMismatch(result.fields, result.objects)
        }
        return result.candidate
    }

    fun preview(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        mode: Mode = Mode.STACK,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): Preview {
        require(document.rigEdits.modifierStack == null) { "This project already uses a modifier stack" }
        return when (mode) {
            Mode.STACK -> previewStack(document, model, work)
            Mode.BAKE -> previewBake(document, model, work)
        }
    }

    private fun previewStack(document: WorkspaceDocument, model: RigPreviewModel, work: WorkspaceRasterWork): Preview {
        work.checkpoint()
        val prepared = capture(document, model)
        val stack = RigModifierStack.fromJson(requireNotNull(prepared.rigEdits.modifierStack))
        val verifiedBakes = WorkspaceModifierSimulation.prepare(prepared, stack, work, allowRebake = false)
        val candidate = prepared.copy(rigEdits = prepared.rigEdits.copy(modifierStack = verifiedBakes.toJson()))
        work.progress(.5f, "Verifying converted model presets")
        val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        fun build(doc: WorkspaceDocument) = pipeline.buildPreview(
            source = doc.source,
            config = doc.config(),
            progress = ProgressListener { _, _ -> work.checkpoint() },
            scene = doc.scene,
            assets = doc.assets,
            atlasState = doc.atlas,
        )
        val converted = build(candidate)
        val captured = verifiedBakes.copy(instances = verifiedBakes.instances.map {
            WorkspaceModifierEdits.captureParameterProviders(it, converted, stopAtConsumer = true)
        })
        RigModifierAlgorithms.evaluator().validateOrder(captured)
        val finished = candidate.copy(rigEdits = candidate.rigEdits.copy(modifierStack = captured.toJson()))
        val verified = if (captured == verifiedBakes) converted else build(finished)
        val previous = meaningful(RigIrCompiler.compile(model, tileArt = true, simulations = true))
        val next = meaningful(RigIrCompiler.compile(verified, tileArt = true, simulations = true))
        val diff = if (previous == next) null else mismatch(previous, next)
        work.checkpoint()
        return Preview(
            mode = Mode.STACK,
            exactMatch = diff == null,
            fields = diff?.fields.orEmpty(),
            objects = diff?.objects ?: JsonObject(emptyMap()),
            modifierCount = captured.instances.size,
            candidate = finished,
        )
    }

    /**
     * Freeze the currently evaluated/restored model directly into ordinary authored static content
     * (checkpoint + empty stack). Used by both legacy bake migration and Path 1.3 recovery for
     * modifier stacks with missing or incompatible plugins.
     */
    fun freezeEvaluatedModel(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        work: WorkspaceRasterWork,
        allowMissingPlugins: Boolean = false,
    ): WorkspaceDocument {
        work.checkpoint()
        work.progress(.2f, "Freezing rig into static content")
        val config = model.config
        val compiled = RigIrCompiler.compile(model, tileArt = true, simulations = true, allowMissingPlugins = allowMissingPlugins)
        val activePhysics = PhysicsCatalog.active(model)
        val activeIds = activePhysics.mapTo(HashSet()) { it.id }
        val dormantPhysics = document.rigEdits.physicsEdits.filter { it.id !in activeIds }
        val bakedPhysics = activePhysics + dormantPhysics
        val physicsOrder = (activePhysics.map { it.id } + document.rigEdits.physicsOrder).distinct()

        val authoredClips = MotionClips.reconcileParameters(document.rigEdits.motionClips, model.rig.puppet.parameters)
        val authoredById = authoredClips.associateBy { it.id }
        val driven = if (config.exportIncludePhysics) compiled.physics.groups.flatMapTo(HashSet()) { g -> g.outputs.map { it.parameter } } else emptySet()
        val bakedClips = compiled.clips.map { clip ->
            val existing = authoredById[clip.id]
            val candidateTracks = existing?.curves
                ?: RigIrCompiler.legacyMotionTracks(config, clip.id, if (clip.id == "Idle") driven else emptySet())
            val presentParams = clip.curves.mapTo(HashSet()) { it.parameter }
            val activeTracks = candidateTracks.filter { it.parameterId in presentParams }
            val record = if (existing != null &&
                activeTracks.map(MotionGenerator::curve) == clip.curves &&
                existing.events.map { io.github.psd2live.format.model.ClipEvent(it.time, it.value) } == clip.events) {
                existing.copy(curves = activeTracks)
            } else if (activeTracks.map(MotionGenerator::curve) == clip.curves) {
                MotionClip(
                    id = clip.id, name = clip.name, loop = clip.loop, duration = clip.duration, fps = clip.fps,
                    fadeIn = clip.fadeIn ?: 1f, fadeOut = clip.fadeOut ?: 1f, curves = activeTracks,
                    events = clip.events.map { MotionEvent(it.time, it.value) }, fileStem = clip.file,
                    exportGroup = clip.group, runtimeDefaultFades = clip.fadeIn == null && clip.fadeOut == null,
                )
            } else {
                AppliedMotionRecords.record(clip, compiled.parameters)
            }
            record.copy(
                id = clip.id, name = clip.name, builtin = null, enabled = true,
                fileStem = clip.file, exportGroup = clip.group, duration = clip.duration, fps = clip.fps, loop = clip.loop,
                fadeIn = clip.fadeIn ?: 1f, fadeOut = clip.fadeOut ?: 1f,
                runtimeDefaultFades = clip.fadeIn == null && clip.fadeOut == null,
                capturedRanges = compiled.parameters.filter { p -> record.curves.any { it.parameterId == p.id } }
                    .associate { it.id to MotionParameterRange(it.min, it.max, it.repeat) },
                parameterRoles = if (clip.id == "Blink") compiled.parameterRoles.filter { it.role == "EyeBlink" }
                    .associate { it.role to it.parameters } else record.parameterRoles,
            )
        }
        val activeClipIds = bakedClips.mapTo(HashSet()) { it.id }
        val dormantClips = document.rigEdits.motionClips.filter { it.id !in activeClipIds }
        val allClips = (bakedClips + dormantClips).distinctBy { it.id }
        val rawById = compiled.clips.associateBy { it.id }
        val motionSources = document.rigEdits.motionSources.filterKeys { id -> allClips.any { it.id == id } }.toMutableMap()
        for (clip in bakedClips) rawById[clip.id]?.let { motionSources[clip.id] = AppliedMotionRecords.source(clip, it) }

        val sourceLayerIds = document.source.layers.mapTo(HashSet()) { it.id.raw }
        val generatedTileIds = model.rig.puppet.atlas.tiles.filter { tile ->
            tile.source?.layerKey?.let { it !in sourceLayerIds } == true
        }.mapTo(HashSet()) { it.id.raw }
        val generatedRasters = compiled.textures.tileArt.filter { it.tile in generatedTileIds }
        val bakedPuppet = RigIrMapper.fromIr(compiled).copy(
            atlas = model.rig.puppet.atlas,
            sources = model.rig.puppet.sources,
        )
        val bakedRig = model.rig.withModifierMeshes(bakedPuppet, generatedRasters).copy(
            modifierOutput = null,
            modifierReport = null,
            authoredRestPose = compiled.restPose,
            authoredVirtualBones = compiled.advanced.virtualBones,
            authoredParameterRoles = compiled.parameterRoles,
            seeThrough = null,
            seeThroughCopies = emptyMap(),
            seeThroughNotes = emptyList(),
            seeThroughWindows = emptyMap(),
        )
        val stack = RigModifierStack(meshOnlyExport = config.meshOnly)
        val overlay = document.rigEdits.copy(
            modifierStack = stack.toJson(),
            skeleton = null,
            swingEdits = emptyList(),
            simEdits = emptyList(),
            interiorEffects = emptyList(),
            physicsEdits = bakedPhysics,
            physicsOrder = physicsOrder,
            motionClips = allClips,
            motionSources = motionSources,
        )
        val ingested = if (document.source is io.github.psd2live.document.asset.AssetBackedSourceArt) document
            else document.withIngestedAssets()
        val tileSourcesById = bakedRig.puppet.sources.associateBy { it.id }
        val tileNameById = LinkedHashMap<String, String>()
        for (tile in bakedRig.puppet.atlas.tiles) {
            val ref = tile.source ?: continue
            val srcName = tileSourcesById[ref.sourceId]?.layers?.firstOrNull { it.key == ref.layerKey }?.name
            if (!srcName.isNullOrBlank()) tileNameById[tile.id.raw] = srcName
        }
        val durableBaseAssets = ingested.assets.withoutEphemeralPreviewAssets()
        val (enrichedAssets, generatedAssetByTile) = if (generatedRasters.isEmpty()) {
            durableBaseAssets to emptyMap()
        } else {
            RigModifierRasterAssets.ingestIntoAssetPool(
                assets = durableBaseAssets,
                tileArt = generatedRasters,
                nameByTileId = tileNameById,
                ephemeralPreview = false,
            )
        }
        val assetIdByLayerOrTile = LinkedHashMap<String, io.github.psd2live.document.asset.AssetId>(generatedAssetByTile.size * 2)
        assetIdByLayerOrTile.putAll(generatedAssetByTile)
        val backedBase = ingested.source as? io.github.psd2live.document.asset.AssetBackedSourceArt
        val extraRecords = ArrayList<io.github.psd2live.document.asset.SceneLayerRecord>()
        if (generatedAssetByTile.isNotEmpty() && backedBase != null) {
            val existingRecordIds = backedBase.records.mapTo(HashSet()) { it.id.raw }
            var nextOrder = (backedBase.records.maxOfOrNull { it.order } ?: 0) + 1
            for (tile in bakedRig.puppet.atlas.tiles) {
                val aid = generatedAssetByTile[tile.id.raw] ?: continue
                val ref = tile.source ?: continue
                val srcLayer = tileSourcesById[ref.sourceId]?.layers?.firstOrNull { it.key == ref.layerKey } ?: continue
                assetIdByLayerOrTile[srcLayer.key] = aid
                if (existingRecordIds.add(srcLayer.key)) {
                    extraRecords += io.github.psd2live.document.asset.SceneLayerRecord(
                        id = io.github.psd2live.document.art.LayerId(srcLayer.key),
                        name = srcLayer.name,
                        groupPath = srcLayer.groupPath,
                        assetId = aid,
                        order = nextOrder++,
                        bounds = io.github.psd2live.document.art.LayerBounds(srcLayer.left, srcLayer.top, srcLayer.width, srcLayer.height),
                        visible = srcLayer.visible,
                    )
                }
            }
        }
        val updatedSource = if (backedBase != null) {
            backedBase.withAssets(enrichedAssets).withRecords(backedBase.records + extraRecords)
        } else ingested.source
        val rawBakedScene = io.github.psd2live.core.scene.SceneStateMapper.fromRig(
            rig = bakedRig,
            source = updatedSource,
            assets = enrichedAssets,
            atlas = model.atlas,
            plan = model.atlas.plan,
            assetIdByTileId = assetIdByLayerOrTile,
        ).copy(references = document.scene.references, physics = bakedPhysics, motions = allClips, hitAreas = document.rigEdits.hitAreas)
        val bakedScene = if (generatedAssetByTile.isEmpty()) rawBakedScene else {
            val tileByDrawable = bakedRig.puppet.drawables.associate { it.id.raw to it.atlasTileId?.raw }
            rawBakedScene.copy(meshes = rawBakedScene.meshes.map { mesh ->
                val tileId = tileByDrawable[mesh.id] ?: mesh.layerId
                val genAssetId = tileId?.let(generatedAssetByTile::get)
                if (genAssetId != null && enrichedAssets.asset(mesh.assetId) == null) mesh.copy(assetId = genAssetId) else mesh
            })
        }
        val effectiveAtlas = withCopySettings(preserveAtlasState(ingested, model, bakedScene, enrichedAssets), ingested.scene, bakedRig)
        return ingested.copy(source = updatedSource, assets = enrichedAssets, scene = bakedScene, rigEdits = overlay, atlas = effectiveAtlas)
    }

    /**
     * Gives the copies in [rig] that [before] does not hold yet the atlas settings of their texture source. They share its
     * island, where a mesh without settings asks for full density and the highest density wins.
     */
    fun withCopySettings(
        atlas: io.github.psd2live.document.atlas.AtlasState,
        before: io.github.psd2live.document.scene.SceneState,
        rig: BuiltRig,
    ): io.github.psd2live.document.atlas.AtlasState {
        val existing = before.meshes.mapTo(HashSet()) { it.id }
        val settings = rig.puppet.drawables.filter { it.id.raw !in existing }.mapNotNull { copy ->
            copy.textureSourceId?.let { atlas.overrides[it.raw] }?.let { copy.id.raw to it }
        }
        return if (settings.isEmpty()) atlas else atlas.copy(overrides = atlas.overrides + settings)
    }

    /**
     * Preserves an already-packed [RigPreviewModel.atlas] as an explicit [io.github.psd2live.document.atlas.AtlasMode.MANUAL]
     * layout plan so freezing or applying modifiers keeps exact atlas tile coordinates and pixels.
     */
    fun preserveAtlasState(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        scene: io.github.psd2live.document.scene.SceneState,
        assets: io.github.psd2live.document.asset.AssetPool,
    ): io.github.psd2live.document.atlas.AtlasState {
        val baseAtlas = if (document.atlas == io.github.psd2live.document.atlas.AtlasState()) {
            document.config().atlas
        } else document.atlas
        if (baseAtlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) {
            return baseAtlas
        }
        val packed = model.atlas
        if (packed.pages.isEmpty() || scene.meshes.isEmpty()) return baseAtlas
        val bakedPlan = packed.plan
        if (bakedPlan != null) {
            val textureSourceByDrawable = model.rig.puppet.drawables
                .mapNotNull { d -> d.textureSourceId?.raw?.let { d.id.raw to it } }
                .toMap()
            val updatedPlacements = LinkedHashMap(bakedPlan.placements)
            val meshToIsland = HashMap<String, String>(scene.meshes.size * 2)
            for ((islandId, pl) in updatedPlacements) {
                for (mid in pl.meshIds) meshToIsland[mid] = islandId
            }
            val layerToIsland = HashMap<String, String>(scene.meshes.size * 2)
            for (m in scene.meshes) {
                val iid = meshToIsland[m.id] ?: continue
                m.layerId?.let { layerToIsland.putIfAbsent(it, iid) }
            }
            var allCovered = true
            for (m in scene.meshes) {
                if (m.id in meshToIsland) continue
                val sharedIslandId = textureSourceByDrawable[m.id]?.let(meshToIsland::get)
                    ?: m.layerId?.let(layerToIsland::get)?.takeIf { iid ->
                        updatedPlacements[iid]?.assetId == m.assetId
                    }
                    ?: updatedPlacements.values.firstOrNull { pl ->
                        pl.assetId == m.assetId && (m.layerId == null || packed.placementByLayerId[m.layerId]?.let { ap ->
                            ap.page == pl.page && ap.x == pl.x && ap.y == pl.y && ap.width == pl.width && ap.height == pl.height
                        } == true)
                    }?.islandId
                if (sharedIslandId != null) {
                    val existing = updatedPlacements.getValue(sharedIslandId)
                    updatedPlacements[sharedIslandId] = existing.copy(meshIds = (existing.meshIds + m.id).sorted())
                    meshToIsland[m.id] = sharedIslandId
                } else if (m.layerId in packed.placementByLayerId) {
                    allCovered = false
                    break
                }
            }
            if (allCovered) {
                val extendedPlan = if (updatedPlacements == bakedPlan.placements) bakedPlan
                else bakedPlan.copy(placements = updatedPlacements)
                val existingPlan = baseAtlas.plan
                if (existingPlan == extendedPlan) return baseAtlas
                val manualPlan = extendedPlan.copy(mode = io.github.psd2live.document.atlas.AtlasMode.MANUAL)
                return baseAtlas.copy(
                    mode = io.github.psd2live.document.atlas.AtlasMode.MANUAL,
                    config = manualPlan.config,
                    plan = manualPlan,
                )
            }
        }
        val existingPlan = baseAtlas.plan
        if (existingPlan != null) {
            val pagesMatch = existingPlan.pages.size == packed.pages.size &&
                existingPlan.pages.indices.all { idx ->
                    existingPlan.pages[idx].width == packed.pages[idx].width &&
                        existingPlan.pages[idx].height == packed.pages[idx].height
                }
            val meshesCovered = pagesMatch && scene.meshes.all { mesh ->
                val ep = existingPlan.placementForMesh(mesh.id) ?: return@all false
                val pp = mesh.layerId?.let(packed.placementByLayerId::get) ?: packed.placementByLayerId[mesh.id]
                pp == null || (ep.page == pp.page && ep.x == pp.x && ep.y == pp.y && ep.width == pp.width && ep.height == pp.height)
            }
            if (meshesCovered) return baseAtlas
        }
        val pages = packed.pages.mapIndexed { idx, p ->
            io.github.psd2live.document.atlas.AtlasPageSpec(idx, p.width, p.height)
        }
        val placements = LinkedHashMap<String, io.github.psd2live.document.atlas.AtlasIslandPlacement>()
        data class NormalGroupKey(
            val assetId: io.github.psd2live.document.asset.AssetId,
            val page: Int,
            val x: Int,
            val y: Int,
            val width: Int,
            val height: Int,
            val sourceX: Int,
            val sourceY: Int,
            val sourceWidth: Int,
            val sourceHeight: Int,
            val rotation: Float,
        )
        val normalGroups = LinkedHashMap<NormalGroupKey, Pair<AtlasPlacement, MutableList<io.github.psd2live.document.scene.ArtMeshNode>>>()
        val solidGroups = LinkedHashMap<Int, Pair<AtlasPlacement, MutableList<io.github.psd2live.document.scene.ArtMeshNode>>>()
        val emptyMeshes = ArrayList<Pair<AtlasPlacement, io.github.psd2live.document.scene.ArtMeshNode>>()
        val layerOrder = packed.placementByLayerId.keys.withIndex().associate { it.value to it.index }
        val orderedMeshes = scene.meshes.sortedBy { layerOrder[it.layerId ?: it.id] ?: Int.MAX_VALUE }
        for (mesh in orderedMeshes) {
            val p = mesh.layerId?.let(packed.placementByLayerId::get) ?: packed.placementByLayerId[mesh.id] ?: continue
            val asset = assets.asset(mesh.assetId)
            if (p.collapsed) {
                val rgba = asset?.raster?.let { r ->
                    var found = 0
                    var o = 0
                    while (o + 3 < r.rgba.size) {
                        val a = r.rgba[o + 3].toInt() and 0xFF
                        if (a > 0) {
                            found = ((r.rgba[o].toInt() and 0xFF) shl 24) or
                                ((r.rgba[o + 1].toInt() and 0xFF) shl 16) or
                                ((r.rgba[o + 2].toInt() and 0xFF) shl 8) or a
                            break
                        }
                        o += 4
                    }
                    found
                } ?: 0
                if ((rgba and 0xFF) == 0) {
                    emptyMeshes += p to mesh
                } else {
                    solidGroups.getOrPut(rgba) { p to ArrayList() }.second += mesh
                }
            } else if (asset != null) {
                val sw = if (p.sourceWidth > 0) p.sourceWidth else asset.raster.width
                val sh = if (p.sourceHeight > 0) p.sourceHeight else asset.raster.height
                val key = NormalGroupKey(mesh.assetId, p.page, p.x, p.y, p.width, p.height, p.sourceX, p.sourceY, sw, sh, p.rotation)
                normalGroups.getOrPut(key) { p to ArrayList() }.second += mesh
            }
        }
        val orderedEntries = ArrayList<Pair<Int, io.github.psd2live.document.atlas.AtlasIslandPlacement>>()
        fun minOrder(meshes: List<io.github.psd2live.document.scene.ArtMeshNode>): Int =
            meshes.minOfOrNull { layerOrder[it.layerId ?: it.id] ?: Int.MAX_VALUE } ?: Int.MAX_VALUE
        if (emptyMeshes.isNotEmpty()) {
            val p = emptyMeshes.first().first
            val meshes = emptyMeshes.map { it.second }
            orderedEntries += minOrder(meshes) to io.github.psd2live.document.atlas.AtlasIslandPlacement(
                islandId = "collapsed:empty",
                assetId = io.github.psd2live.document.asset.AssetId("collapsed:empty"),
                meshIds = meshes.map { it.id },
                page = p.page, x = p.x, y = p.y, width = p.width, height = p.height,
                sourceX = 0, sourceY = 0, sourceWidth = 1, sourceHeight = 1,
                scaleX = 1f, scaleY = 1f, rotationDeg = 0f,
                kind = io.github.psd2live.document.atlas.AtlasIslandKind.EMPTY_COLLAPSED,
                shaped = false,
            )
        }
        for ((rgba, entry) in solidGroups) {
            val (p, meshes) = entry
            val id = "collapsed:solid:%08x".format(rgba)
            orderedEntries += minOrder(meshes) to io.github.psd2live.document.atlas.AtlasIslandPlacement(
                islandId = id,
                assetId = meshes.first().assetId,
                meshIds = meshes.map { it.id },
                page = p.page, x = p.x, y = p.y, width = p.width, height = p.height,
                sourceX = 0, sourceY = 0, sourceWidth = p.width, sourceHeight = p.height,
                scaleX = 1f, scaleY = 1f, rotationDeg = 0f,
                kind = io.github.psd2live.document.atlas.AtlasIslandKind.SOLID_COLLAPSED,
                collapsedRgba = rgba,
                shaped = true,
            )
        }
        for ((key, entry) in normalGroups) {
            val (p, meshes) = entry
            val meshIds = meshes.map { it.id }
            val id = if (meshIds.size == 1) meshIds.single() else "asset:${key.assetId.raw}:${meshIds.min()}"
            orderedEntries += minOrder(meshes) to io.github.psd2live.document.atlas.AtlasIslandPlacement(
                islandId = id,
                assetId = key.assetId,
                meshIds = meshIds,
                page = p.page, x = p.x, y = p.y, width = p.width, height = p.height,
                sourceX = key.sourceX, sourceY = key.sourceY, sourceWidth = key.sourceWidth, sourceHeight = key.sourceHeight,
                scaleX = p.scaleX, scaleY = p.scaleY, rotationDeg = p.rotation,
                rotatedOffsetX = p.rotatedOffsetX, rotatedOffsetY = p.rotatedOffsetY,
                kind = io.github.psd2live.document.atlas.AtlasIslandKind.NORMAL,
                shaped = false,
            )
        }
        orderedEntries.sortedBy { it.first }.forEach { (_, placement) ->
            placements[placement.islandId] = placement
        }
        if (placements.isEmpty()) return baseAtlas
        val effectiveConfig = baseAtlas.config.copy(
            pageSize = packed.pages.first().width.coerceIn(
                io.github.psd2live.document.atlas.AtlasPackConfig.MIN_PAGE_SIZE,
                io.github.psd2live.document.atlas.AtlasPackConfig.MAX_PAGE_SIZE,
            ),
        )
        val plan = io.github.psd2live.document.atlas.AtlasLayoutPlan(
            mode = io.github.psd2live.document.atlas.AtlasMode.MANUAL,
            config = effectiveConfig,
            fit = packed.fit,
            pages = pages,
            placements = placements,
            notices = packed.notices,
        )
        return baseAtlas.copy(mode = io.github.psd2live.document.atlas.AtlasMode.MANUAL, config = effectiveConfig, plan = plan)
    }

    /**
     * Freeze the evaluated legacy model directly into ordinary authored content (checkpoint + empty stack).
     * Leaves the legacy implicit generator behind so source layers can be edited or removed without re-fitting.
     */
    private fun previewBake(document: WorkspaceDocument, model: RigPreviewModel, work: WorkspaceRasterWork): Preview {
        val finished = freezeEvaluatedModel(document, model, work)

        work.progress(.6f, "Verifying frozen rig")
        val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        val verified = pipeline.buildPreview(
            source = finished.source,
            config = finished.config(),
            progress = ProgressListener { _, _ -> work.checkpoint() },
            scene = finished.scene,
            assets = finished.assets,
            atlasState = finished.atlas,
        )
        val previous = meaningful(RigIrCompiler.compile(model, tileArt = true, simulations = true))
        val next = meaningful(RigIrCompiler.compile(verified, tileArt = true, simulations = true))
        val diff = if (previous == next) null else mismatch(previous, next)
        work.checkpoint()
        return Preview(
            mode = Mode.BAKE,
            exactMatch = diff == null,
            fields = diff?.fields.orEmpty(),
            objects = diff?.objects ?: JsonObject(emptyMap()),
            modifierCount = 0,
            candidate = finished,
        )
    }

    fun capture(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        val config = model.config
        val ordinaryOnly = config.meshOnly || document.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL
        val stack = when {
            ordinaryOnly -> dynamics(model, RigModifierStack(meshOnlyExport = config.meshOnly)).withSkeleton(config.rigEdits.skeleton)
            else -> {
                val baseStack = dynamics(model, bindings(model, includeSeeThrough = false)).withSkeleton(config.rigEdits.skeleton)
                appendSeeThrough(model, baseStack)
            }
        }
        return document.copy(rigEdits = document.rigEdits.copy(
            modifierStack = stack.toJson(),
            skeleton = document.rigEdits.skeleton,
            swingEdits = emptyList(),
            simEdits = emptyList(),
            interiorEffects = emptyList(),
            physicsOrder = (PhysicsCatalog.active(model).map { it.id } + document.rigEdits.physicsOrder).distinct()))
    }

    private fun mismatch(previous: RigIR, next: RigIR): WorkspaceModifierConversionMismatch {
        val fields = RigIR::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .filter { field -> field.isAccessible = true; field.get(previous) != field.get(next) }.map { it.name }
        val objects = buildJsonObject {
            fun <T> compare(kind: String, old: List<T>, new: List<T>, id: (T) -> String) {
                if (old == new) return
                val before = old.associateBy(id)
                val after = new.associateBy(id)
                putJsonObject(kind) {
                    fun list(key: String, ids: Collection<String>) {
                        putJsonObject(key) {
                            put("count", ids.size)
                            put("ids", JsonArray(ids.take(8).map(::JsonPrimitive)))
                        }
                    }
                    list("added", after.keys - before.keys)
                    list("removed", before.keys - after.keys)
                    list("changed", before.keys.intersect(after.keys).filter { before[it] != after[it] })
                    put("order_changed", before.keys.filter { it in after } != after.keys.filter { it in before })
                }
            }
            compare("mesh", previous.meshes, next.meshes) { it.id }
            compare("deformer", previous.deformers, next.deformers) { it.id }
            compare("part", previous.parts, next.parts) { it.id }
            compare("parameter", previous.parameters, next.parameters) { it.id }
            compare("vertex_group", previous.authoring.vertexGroups, next.authoring.vertexGroups) { "${it.mesh}/${it.kind}/${it.name}" }
            compare("physics", previous.physics.groups, next.physics.groups) { it.id }
            compare("motion", previous.clips, next.clips) { it.id }
            compare("simulation", previous.advanced.simulations, next.advanced.simulations) { it.id }
            if (previous.restPose != next.restPose) {
                val before = previous.restPose
                val after = next.restPose
                putJsonObject("rest_pose") {
                    fun entries(key: String, keys: Collection<String>, source: Map<String, Float>) {
                        putJsonObject(key) {
                            put("count", keys.size)
                            putJsonObject("values") {
                                keys.sorted().take(8).forEach { put(it, source.getValue(it)) }
                            }
                        }
                    }
                    entries("added", after.keys - before.keys, after)
                    entries("removed", before.keys - after.keys, before)
                    val changedKeys = before.keys.intersect(after.keys).filter { before[it] != after[it] }.sorted()
                    putJsonObject("changed") {
                        put("count", changedKeys.size)
                        putJsonObject("values") {
                            changedKeys.take(8).forEach { key ->
                                putJsonObject(key) {
                                    put("before", before.getValue(key))
                                    put("after", after.getValue(key))
                                }
                            }
                        }
                    }
                }
            }
        }
        return WorkspaceModifierConversionMismatch(fields, objects)
    }

    /** The parameter tree retains panel order. Compare axis definitions by ID and ignore references to absent axes. */
    private fun meaningful(rig: RigIR): RigIR {
        val parameters = rig.parameters.mapTo(HashSet()) { it.id }
        return rig.copy(parameters = rig.parameters.sortedBy { it.id }, restPose = rig.restPose.filterKeys { it in parameters },
            parameterRoles = rig.parameterRoles.filter { role -> role.parameters.all { it in parameters } })
    }

    fun dynamics(model: RigPreviewModel, stack: RigModifierStack): RigModifierStack {
        val overlay = model.config.rigEdits
        if (overlay.swingEdits.isEmpty() && overlay.simEdits.isEmpty()) return stack
        val swings = overlay.swingEdits.filterNot { it.baked }.associateBy(DocumentGenerators::swingId)
        val simulations = overlay.simEdits.associateBy(DocumentGenerators::simulationId)
        val authored = model.authored.rig.puppet
        val warpIds = authored.deformers.filterIsInstance<io.github.psd2live.rig.model.Deformer.Warp>().mapTo(HashSet()) { it.id.raw }
        var next = stack
        for (node in DocumentGenerators.graph(overlay).order) {
            val swing = swings[node.id]
            val simulation = simulations[node.id]
            when {
                swing != null -> next = next.add("swing", 1, swing.targets.map {
                    ModifierTarget(if (it in warpIds) "deformer" else "mesh", it)
                }, swing.toJson(), presetGroup = "converted", outputAliases = buildMap {
                    put("swing", swing.id)
                    swing.motions.forEach { motion -> motion.parameterIds.forEachIndexed { index, parameter ->
                        put("swing:${motion.kind.name.lowercase()}:$index", parameter)
                    } }
                })
                simulation != null -> {
                    next = next.add("simulation", 1, simulation.targets.map { ModifierTarget("mesh", it) },
                        simulation.copy(enabled = true).toJson(), presetGroup = "converted", outputAliases = buildMap {
                            put("simulation", simulation.id)
                            simulation.bake?.parameters.orEmpty().forEach { put("simulation:$it", simulation.outputId(it)) }
                            io.github.psd2live.core.sim.SimGenerator.writtenPendulums(simulation).forEachIndexed { index, group ->
                                put("physics:$index", group.id)
                            }
                        })
                    if (!simulation.enabled) next = next.update(next.instances.last().id) { it.copy(enabled = false) }
                }
            }
        }
        return next
    }

    fun bindings(model: RigPreviewModel, includeSeeThrough: Boolean = true): RigModifierStack {
        val config = model.config
        val fittedFace = RigModules.builds(RigModules.FACE_DEPTH_TURN, config, RecipeSubject.of(model.analysis))
        val targets = model.baseRig.puppet.drawables.filter { it.mesh != null && it.id.raw in model.baseRig.ownLayerIdByDrawableId }
            .filterNot { mesh -> model.baseRig.layerIdByDrawableId[mesh.id.raw]?.let(MouthLipLayer::isLipId) == true }
            .map { ModifierTarget("mesh", it.id.raw) }
        if (targets.isEmpty()) return RigModifierStack()
        val providers = LinkedHashMap<String, String>()
        fun parameterFolders(nodes: List<io.github.psd2live.rig.model.ParameterNode>): Map<String, String> = nodes
            .filterIsInstance<io.github.psd2live.rig.model.ParameterNode.Group>().flatMap { group ->
                listOf("parameter-folder:${group.id.raw}" to group.id.raw) + parameterFolders(group.children).toList()
            }.toMap()
        val chains = model.baseRig.generatedChains.map(RigModifierChains::Binding)
        val chainWarps = chains.mapTo(HashSet()) { it.native.warpId }
        val nativePhysics = PhysicsCatalog.active(model)
        val skeleton = config.rigEdits.skeleton?.takeIf { it.enabled }
        // Scaffold captures the neutral hierarchy before anatomical binding replaces its limb carriers.
        val neutral = if (skeleton == null) model.baseRig else PSD2LivePipeline().buildPreview(
            model.analysis.source, config.copy(rigEdits = config.rigEdits.copy(skeleton = null))).baseRig
        val hierarchyAliases = neutral.puppet.deformers.filter { it.id.raw !in chainWarps }
            .associate { "shared/deformer:${it.id.raw}" to it.id.raw } +
            chains.associate { "shared/deformer:${it.warp.raw}" to it.native.warpId } +
            model.baseRig.puppet.parts.associate { "shared/part:${it.id.raw}" to it.id.raw } +
            parameterFolders(model.baseRig.puppet.parameterTree)
        var stack = RigModifierStack()
        fun add(type: String, version: Int, config: JsonObject, outputAliases: Map<String, String> = emptyMap()) {
            stack = stack.add(type, version, targets, config, presetGroup = "converted", outputAliases = outputAliases)
            providers[type] = stack.instances.last().id
        }
        val scaffoldVersion = 2
        add(RigSourceModifiers.SCAFFOLD, scaffoldVersion, buildJsonObject {
            if (config.featureDisplacementEnabled) put("featureDisplacement", true)
            if (config.hairSimulationFront) put("frontHairSway", false)
            if (config.hairSimulationBack) put("backHairSway", false)
            val corrections = io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeRecipe(config.recipe)
                .filterKeys { it in setOf("moves", "eyeParts") }
            if (corrections.isNotEmpty()) put("corrections", JsonObject(corrections))
        }, hierarchyAliases)
        fun capture(spec: RigLegacyBindings.Spec, version: Int, values: Map<String, Float>) {
            val missing = spec.requires - providers.keys
            require(missing.isEmpty()) { "Conversion cannot resolve ${spec.type} prerequisites: $missing" }
            add(spec.type, version, buildJsonObject {
                put("scaffold", providers.getValue(RigSourceModifiers.SCAFFOLD))
                spec.module?.base?.let { put("base", providers.getValue(it)) }
                if (spec.related.isNotEmpty()) putJsonObject("dependencies") {
                    spec.related.sorted().forEach { put(it, providers.getValue(it)) }
                }
                if (spec.hasPhysics && !config.generatePhysics) put("physicsEnabled", false)
                if (spec.strength) put("strength", if (spec.area == "body") config.bodyStrength else config.headTurnStrength)
                if (spec.mouthOutline) config.mouthColor?.let { put("color", it and 0xffffff) }
                if (spec.fields.isNotEmpty()) putJsonObject("tuning") {
                    spec.fields.forEach { put(it.id, it.get(config.rigTuning)) }
                }
                if (values.isNotEmpty()) putJsonObject("values") { values.forEach { (key, value) -> put(key, value) } }
            }, hierarchyAliases + buildMap {
                if (spec.mouthOutline) putAll(mouthOutlineAliases(model))
                if (spec.seeThrough) putAll(seeThroughAliases(model, spec.module == RigModules.EYE_SEE_THROUGH))
                nativePhysics.filter { it.id in spec.module?.physicsGroups.orEmpty() }.forEach { put("physics:${it.id}", it.id) }
                for (chain in chains.filter { it.native.kind in RigModifierChains.kinds(spec.type) }) {
                    chain.parameters.forEach { (native, normalized) -> put("chain-parameter:${normalized.raw.removePrefix("SourceChain:")}", native) }
                    nativePhysics.filter { group -> group.outputs.isNotEmpty() && group.outputs.all { it.parameter in chain.parameters } }.forEach { group ->
                        put("physics:chain:${chain.key}:${chain.suffix(group.outputs.first().parameter)}", group.id)
                    }
                }
            })
        }
        val areas = if (scaffoldVersion == 2) listOf("eye", "brow", "face", "body", "hair", "mouth")
            else listOf("body", "face", "eye", "brow", "mouth", "hair")
        if (config.generateDeformers) for (area in areas) {
            val base = config.recipe.base(area)
            val version = config.recipe.bases[area]?.takeIf { it.base == base.id }?.version ?: base.version
            if (area == "face" && fittedFace) {
                capture(RigLegacyBindings.spec(RigLegacyBindings.FITTED_FACE), 1,
                    RigModules.FACE_DEPTH_TURN.knobs.associate { it.id to config.recipe.value(RigModules.FACE_DEPTH_TURN.id, it.id) })
                providers[base.id] = providers.getValue(RigLegacyBindings.FITTED_FACE)
                providers[RigModules.FACE_DEPTH_TURN.id] = providers.getValue(RigLegacyBindings.FITTED_FACE)
            } else capture(RigLegacyBindings.spec(base.id), version, base.knobs.associate { it.id to config.recipe.baseValue(area, it.id) })
        }
        val subject = RecipeSubject.of(model.analysis)
        // Legacy lip ribbons used the final mouth poses and see-through copies used the final bind.
        val replaced = if (skeleton == null) emptySet() else buildSet {
            add(RigModules.BODY_ARMS)
            if (chains.none { it.native.kind == io.github.psd2live.core.fit.HairKind.EAR }) add(RigModules.OUTFIT_CREATURE)
        }
        val modules = RigModules.modules.filterNot { it in replaced }.filter { RigModules.builds(it, config, subject) && !(fittedFace && it == RigModules.FACE_DEPTH_TURN) }
            .mapNotNull { RigLegacyBindings.find(it.id) }
            .filter { includeSeeThrough || !it.seeThrough }
            .sortedBy {
                when {
                    it.seeThrough -> 2
                    it.mouthOutline -> 1
                    else -> 0
                }
            }.toMutableList()
        while (modules.isNotEmpty()) {
            val spec = requireNotNull(modules.firstOrNull { providers.keys.containsAll(it.requires) }) {
                "Conversion cannot resolve legacy module prerequisites: ${modules.map { it.type }}"
            }
            val module = requireNotNull(spec.module)
            val values = when {
                spec.seeThrough -> mapOf("opacity" to config.seeThroughOpacity.coerceIn(SeeThroughLayers.OPACITY_RANGE) * 100f)
                spec.mouthOutline -> mapOf("thickness" to config.mouthThickness)
                else -> module.knobs.associate { it.id to config.recipe.value(module.id, it.id) }
            }
            capture(spec, config.recipe.modules[module.id]?.version ?: module.version, values)
            modules.remove(spec)
        }
        return addPresetPhysicsAndMotions(model, stack, targets)
    }

    private fun addPresetPhysicsAndMotions(
        model: RigPreviewModel,
        initial: RigModifierStack,
        explicitTargets: List<ModifierTarget>? = null,
    ): RigModifierStack {
        val config = model.config
        val targets = explicitTargets ?: model.rig.puppet.drawables
            .filter { it.mesh != null }
            .map { ModifierTarget("mesh", it.id.raw) }
        if (targets.isEmpty()) return initial
        var stack = initial
        fun add(type: String, version: Int, config: JsonObject, outputAliases: Map<String, String> = emptyMap()) {
            stack = stack.add(type, version, targets, config, presetGroup = "converted", outputAliases = outputAliases)
        }
        val authoredPhysics = config.rigEdits.physicsEdits.mapTo(HashSet()) { it.id }
        for (group in PhysicsCatalog.active(model)) {
            if (group.id !in PhysicsGenerator.presetIds || group.id in authoredPhysics) continue
            add("physics", 1, group.toJson(), mapOf("physics" to group.id))
        }
        val output = RigIrCompiler.compile(model)
        val authored = MotionClips.reconcileParameters(config.rigEdits.motionClips, model.rig.puppet.parameters)
        val authoredIds = authored.filter { it.builtin == null }.mapTo(HashSet()) { it.id }
        val driven = if (config.exportIncludePhysics) output.physics.groups.flatMapTo(HashSet()) { group ->
            group.outputs.map { it.parameter }
        } else emptySet()
        for (clip in output.clips.filterNot { it.id in authoredIds }) {
            val edited = authored.singleOrNull { it.id == clip.id && it.builtin != null }
            val tracks = edited?.curves ?: RigIrCompiler.legacyMotionTracks(config, clip.id, if (clip.id == "Idle") driven else emptySet())
            val parameters = clip.curves.mapTo(HashSet()) { it.parameter }
            val activeTracks = tracks.filter { it.parameterId in parameters }
            require(activeTracks.map(MotionGenerator::curve) == clip.curves) { "Conversion cannot preserve the curves of ${clip.name}" }
            val captured = MotionClip(clip.id, clip.name, loop = clip.loop, duration = clip.duration, fps = clip.fps,
                fadeIn = clip.fadeIn ?: 1f, fadeOut = clip.fadeOut ?: 1f, curves = activeTracks,
                events = clip.events.map { MotionEvent(it.time, it.value) }, fileStem = clip.file,
                capturedRanges = model.rig.puppet.parameters.filter { it.id.raw in parameters }.associate {
                    it.id.raw to MotionParameterRange(it.min, it.max, it.repeat)
                },
                exportGroup = clip.group, runtimeDefaultFades = clip.fadeIn == null && clip.fadeOut == null,
                parameterRoles = if (clip.id == "Blink") output.parameterRoles.filter { it.role == "EyeBlink" }.associate { it.role to it.parameters } else emptyMap())
            add("motion", 1, MotionClips.toJson(captured), mapOf("motion" to clip.id))
        }
        return stack
    }

    private fun mouthOutlineAliases(model: RigPreviewModel): Map<String, String> = buildMap {
        val base = model.baseRig
        val layers = model.analysis.layers.mapNotNull { it.source as? MouthLipLayer }.associateBy { it.id.raw }
        val meshesByLayer = base.ownLayerIdByDrawableId.entries.groupBy({ it.value }, { it.key })
        val pathsByMesh = base.puppet.deformPaths.groupBy { it.drawableId.raw }
        for ((mesh, layer) in base.ownLayerIdByDrawableId) {
            val lip = layers[layer] ?: continue
            val owner = meshesByLayer[lip.ownerId]?.singleOrNull { "${it}_lip_${lip.side}" == mesh } ?: continue
            val suffix = "$owner:${lip.side}"
            put("mouth-lip:$suffix", mesh)
            put("mouth-art:$suffix", layer)
            for (path in pathsByMesh[mesh].orEmpty()) put("mouth-path:$suffix:${path.id}", path.id)
        }
    }

    /** Append see-through modifiers after deformation, dynamics, and skeleton stages in execution order. */
    private fun appendSeeThrough(model: RigPreviewModel, stack: RigModifierStack): RigModifierStack {
        val scaffold = stack.instances.firstOrNull { it.type == RigSourceModifiers.SCAFFOLD } ?: return stack
        val config = model.config
        val subject = RecipeSubject.of(model.analysis)
        val opacity = config.seeThroughOpacity.coerceIn(SeeThroughLayers.OPACITY_RANGE) * 100f
        var next = stack
        for (module in listOf(RigModules.EYE_SEE_THROUGH, RigModules.BROW_SEE_THROUGH)) {
            if (!RigModules.builds(module, config, subject)) continue
            val spec = RigLegacyBindings.spec(module.id)
            val isEyes = module == RigModules.EYE_SEE_THROUGH
            val version = config.recipe.modules[module.id]?.version ?: module.version
            next = next.add(
                type = spec.type,
                version = version,
                targets = scaffold.targets,
                config = buildJsonObject {
                    put("scaffold", scaffold.id)
                    putJsonObject("values") { put("opacity", opacity) }
                },
                presetGroup = "converted",
                outputAliases = seeThroughAliases(model, isEyes),
            )
        }
        return next
    }

    private fun seeThroughAliases(model: RigPreviewModel, eyes: Boolean): Map<String, String> = buildMap {
        val rig = model.rig
        val originals = rig.seeThrough.orEmpty().filter { it.eyes == eyes }.mapTo(HashSet()) { it.original }
        if (eyes) originals += rig.seeThroughWindows.keys
        for ((copy, original) in rig.seeThroughCopies) {
            if (original in originals) put("see-through:$original", copy)
        }
        if (eyes) {
            val partIds = rig.puppet.parts.mapTo(HashSet()) { it.id.raw }
            for (bangId in rig.seeThroughWindows.keys) {
                for (side in listOf("window-outside", "window-inside")) {
                    val legacyPartId = "$bangId:$side${SeeThroughLayers.SUFFIX}"
                    if (legacyPartId in partIds) put("see-through:$bangId:$side", legacyPartId)
                }
            }
        }
    }
}


class WorkspaceModifierConversionMismatch(val fields: List<String>, val objects: JsonObject) :
    IllegalArgumentException("Converting presets would change the model (${fields.joinToString()})")
