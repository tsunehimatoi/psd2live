/** Detached read-only query session over a captured workspace snapshot, model, and history tree. */
package io.github.psd2live.application

import io.github.psd2live.document.*
import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.core.PhysicsCatalog

import io.github.psd2live.core.*
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.project.*
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.isEffectivelyVisible
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.meshesAtRestOnCanvasRig
import io.github.psd2live.rig.model.partNames
import io.github.psd2live.document.SupersededEntryNote
import io.github.psd2live.document.settings.WorkspaceSettingsCodec

/** Ephemeral host indicators only; model, source, settings, history and authored pose come from the read. */
data class WorkspaceQueryPresentation(
    val workspaceId: String? = null,
    val inputName: String? = null,
    val busy: Boolean = false,
    val status: String = "ready",
    val selectedLayerId: String? = null,
    val projectFile: String? = null,
    val projectDirty: Boolean = false,
    val projectSaving: Boolean = false,
    val projectSaveError: String? = null,
    val persistenceStatus: String = "memory_only",
    val persistenceError: String? = null,
)

/** Detached, read-only application queries. A concurrent commit or reload cannot mix versions. */
class WorkspaceReadSession(
    private val read: WorkspaceReadCapture<RigPreviewModel>,
    private val presentation: WorkspaceQueryPresentation = WorkspaceQueryPresentation(),
) : WorkspaceQueries {
    private fun capture() = read.runtime.capture ?: throw IllegalStateException("No workspace is loaded")

    private val pose: WorkspacePose by lazy {
        val parameters = currentPuppet()?.parameters.orEmpty()
        PreviewSessions.read(parameters, read.runtime.capture?.auxiliary ?: JsonObject(emptyMap()), presentation.workspaceId)
    }

    private val projectSnapshot: WorkspaceProjectSnapshot by lazy { buildSnapshot() }

    override fun snapshot(): WorkspaceProjectSnapshot = projectSnapshot
    override fun stateToken(): String? = read.runtime.capture?.state
    override fun hasUnsavedChanges(): Boolean = read.runtime.capture?.dirty == true

    override fun sourceMeshComponents(layerId: String): JsonObject {
        val captured = capture()
        val model = captured.model
        WorkspacePartitionEdits.requireCurrentSplitId(captured.document.rigEdits, layerId)
        val source = captured.document.source.layers.firstOrNull { it.id.raw == layerId }
            ?: model.analysis.layers.firstOrNull { it.source.id.raw == layerId }?.source
            ?: throw IllegalArgumentException("Source layer not found: $layerId")
        val components = WorkspacePartitionEdits.componentPlan(model, layerId)?.components.orEmpty()
        return buildJsonObject {
            put("project_id", captured.projectId); put("state", captured.state); put("revision", captured.revision)
            put("layer_id", layerId); put("can_split", components.size > 1); put("count", components.size)
            putJsonArray("components") { components.forEachIndexed { index, component -> add(buildJsonObject {
                put("index", index)
                put("canvas_x", source.bounds.left + component.centerX * source.bounds.width / source.raster.width)
                put("canvas_y", source.bounds.top + component.centerY * source.bounds.height / source.raster.height)
            }) } }
        }
    }

    override fun structureMeshPreview(request: JsonObject, checkpoint: () -> Unit): JsonObject {
        val captured = capture()
        return buildJsonObject {
            put("project_id", captured.projectId); put("state", captured.state); put("revision", captured.revision)
            WorkspaceStructureMeshEdits.preview(captured.model, captured.document.rigEdits, request, checkpoint).forEach { (k, v) -> put(k, v) }
        }
    }

    override fun findObjects(request: JsonObject): JsonObject {
        val captured = capture()
        val offset = request["offset"]?.jsonPrimitive?.int ?: 0
        val limit = request["limit"]?.jsonPrimitive?.int ?: 64
        return buildJsonObject {
            put("project_id", captured.projectId); put("state", captured.state); put("revision", captured.revision)
            WorkspaceObjectEdits.findResult(WorkspaceObjectEdits.find(captured.model, request), offset, limit).forEach { (k, v) -> put(k, v) }
        }
    }

    override fun planObjectEdit(operation: String, request: JsonObject): Pair<JsonObject, JsonObject> =
        WorkspaceObjectEdits.planned(operation, capture().model, request)

    private fun buildSnapshot(): WorkspaceProjectSnapshot {
        val captured = read.runtime.capture
        val document = captured?.document
        val analysis = captured?.model?.analysis
        val active = analysis?.layers.orEmpty().map { layer ->
            val source = layer.source
            val id = source.id.raw
            val metadata = source as? WorkspaceSourceMetadata
            val semantic = WorkspaceLayoutEdits.pending(document!!, layer.semantic, id)
            WorkspaceLayerSnapshot(id, source.name, source.raster.width, source.raster.height,
                source.groupPath, source.order, semantic.tag.name.lowercase(), semantic.side.name.lowercase(),
                semantic.type.name.lowercase(), semantic.parameter, semantic.switchId, semantic.confidence,
                Bounds(source.bounds.left.toFloat(), source.bounds.top.toFloat(),
                    (source.bounds.left + source.bounds.width).toFloat(), (source.bounds.top + source.bounds.height).toFloat()),
                layer.bounds, document.layerVisibility[id] ?: analysis!!.source.isEffectivelyVisible(source), false,
                metadata?.derived == true, metadata?.sourceAssetId, metadata?.sourceSpatialReferenceId,
                WorkspaceLayoutEdits.tags(document, semantic, id).sorted(), WorkspaceLayoutEdits.isPending(document, id),
                document.assetIdOfLayer(id)?.raw)
        }
        return WorkspaceProjectSnapshot(
            projectId = captured?.projectId, revisionId = captured?.revision ?: "unloaded", historyHeadNodeId = captured?.historyHead,
            loaded = captured != null, inputName = presentation.inputName, canvasWidth = document?.source?.widthPx,
            canvasHeight = document?.source?.heightPx, busy = presentation.busy, status = presentation.status,
            selectedLayerId = presentation.selectedLayerId, layers = active + captured?.let(::meshLayers).orEmpty(),
            parameters = currentPuppet()?.parameters.orEmpty().map { parameter ->
                WorkspaceParameterSnapshot(parameter.id.raw, parameter.name, parameter.min, parameter.max, parameter.default,
                    pose.values[parameter.id] ?: parameter.default, parameter.kind.name.lowercase(), parameter.repeat)
            }, projectFile = presentation.projectFile, projectDirty = captured?.dirty == true || presentation.projectDirty,
            projectSaving = presentation.projectSaving, projectSaveError = presentation.projectSaveError,
            persistenceStatus = presentation.persistenceStatus, persistenceError = presentation.persistenceError,
            state = read.runtime.state,
        )
    }

    /** The meshes no source layer stands for, among the layers because every command names them as it names a layer. */
    private fun meshLayers(captured: WorkspaceCapture<RigPreviewModel>): List<WorkspaceLayerSnapshot> {
        val model = captured.model
        val ids = model.canvasLayersWithoutSource().mapTo(HashSet()) { it.id }
        if (ids.isEmpty()) return emptyList()
        val puppet = model.rig.puppet
        val visible = captured.document.renderVisibleLayers(model)
        val rest = meshesAtRestOnCanvasRig(puppet)
        val folders = puppet.partNames()
        return puppet.drawables.mapIndexedNotNull { order, mesh ->
            val id = model.rig.ownLayerIdByDrawableId[mesh.id.raw]?.takeIf { it in ids } ?: return@mapIndexedNotNull null
            val frame = Cmo3ModelImport.meshFrame(model, mesh, rest)
            val bounds = LayerSpace.fromBounds(frame.bounds, frame.width, frame.height).canvasBounds()
            WorkspaceLayerSnapshot(id, mesh.name, frame.width, frame.height, folders[mesh.id].orEmpty(), order,
                SemanticTag.UNKNOWN.name.lowercase(), Side.NONE.name.lowercase(), confidence = 0f, bounds = bounds, opaqueBounds = bounds,
                visible = id in visible, deleted = false)
        }
    }

    override fun history(): WorkspaceHistorySnapshot {
        val history = requireNotNull(read.history) { "No workspace is loaded" }
        return WorkspaceHistorySnapshot(history.headNodeId, history.selections.map { selection ->
            val node = selection.node
            WorkspaceHistoryNodeSnapshot(node.id, node.parentId, node.revisionId, node.summary, node.actor,
                node.taskId, node.createdAt.toString(), node.id == history.headNodeId)
        })
    }

    override fun currentPuppet(): PuppetModel? = read.runtime.capture?.model?.rig?.puppet
    override fun skeletonSpec(): SkeletonSpec? = read.runtime.capture?.document?.rigEdits?.skeleton
    override fun motionClips(): List<MotionClip> = read.runtime.capture?.document?.rigEdits?.let(MotionCatalog::entries).orEmpty()
    override fun resolvedMotionParameterId(standardId: String): String = standardId
    override fun modelSidecars(): WorkspaceSidecars = capture().let { WorkspaceSidecarEdits.sidecars(it.document, it.model.rig.puppet) }
    override fun projectSettings(): JsonObject {
        val document = capture().document
        return WorkspaceSettingsCodec.encode(WorkspaceSettingsCodec.decode(document.settings).copy(meshOverrides = document.meshOverrides))
    }
    override fun listInteriorEffects() = capture().document.rigEdits.interiorEffects
    override fun listSwings(): List<RigSwingEdit> = SwingCatalog.entries(capture().document.rigEdits)
    override fun hitAreas() = capture().document.rigEdits.hitAreas
    override fun hitAreaModel() = read.runtime.capture?.model
    override fun shownLayerIds(): Set<String> = read.runtime.capture?.let { it.document.defaultRenderLayers(it.model) }.orEmpty()
    override fun runtimeExtensions() = read.runtime.capture?.document?.rigEdits ?: io.github.psd2live.document.RigEditOverlay.Empty
    override fun layoutState(): WorkspaceLayoutState? = read.runtime.capture?.let { captured ->
        val document = captured.document
        val projectedAssets = io.github.psd2live.application.asset.AssetPoolProjection.withModifierDerived(document.assets, captured.model)
        val graph = io.github.psd2live.application.asset.AssetReferenceGraph.build(document, captured.model)
        WorkspaceLayoutState(
            layout = document.layout,
            layers = document.source.layers,
            pendingLayerIds = WorkspaceLayoutPreview.pendingIds(document),
            canvasWidth = document.source.widthPx,
            canvasHeight = document.source.heightPx,
            assets = projectedAssets,
            layerAssetIds = document.layerAssetIds(),
            assetReferenceCounts = projectedAssets.assets.associate { it.id.raw to graph.refCount(it.id) },
            references = document.scene.references,
        )
    }
    override fun rigModules(): JsonObject = read.runtime.capture.let { RigModuleCatalog.describe(it?.document, it?.model) }
    override fun modifierStack(): JsonObject = WorkspaceModifierQueries.describe(capture())
    fun captureSnapshot(): WorkspaceCapture<RigPreviewModel> = capture()
    override fun modifierPlan(request: JsonObject): JsonObject = WorkspaceModifierPlan.prepare(capture(), request)
    override fun modifierApplyPlan(id: String, scope: String): JsonObject {
        val snapshot = capture()
        val stack = io.github.psd2live.core.modifier.RigModifierStack.fromJson(requireNotNull(snapshot.document.rigEdits.modifierStack))
        val reports = snapshot.model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty()
            .associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }
        return JsonObject(io.github.psd2live.core.modifier.ModifierApplyPlan.prepare(stack, id, reports, scope = scope) + buildJsonObject {
            put("state", snapshot.state); put("project_id", snapshot.projectId)
            put("history_node_id", snapshot.historyHead); put("revision", snapshot.revision)
        })
    }
    override fun modifierConvertPreview(mode: String, onCheckpoint: () -> Unit): JsonObject {
        val snapshot = capture()
        val parsed = WorkspaceModifierConversion.Mode.parse(mode)
        val work = object : WorkspaceRasterWork {
            override fun checkpoint() = onCheckpoint()
            override fun progress(fraction: Float, message: String) = onCheckpoint()
        }
        return WorkspaceModifierConversion.preview(snapshot.document, snapshot.model, parsed, work).toJson(snapshot)
    }
    override fun generatedOverrideIssues(): List<GeneratedOverrideIssue> = read.runtime.capture?.model?.rig?.overrideIssues.orEmpty()
    override fun supersededEntryNotes(): List<SupersededEntryNote> = read.runtime.capture?.model?.rig?.supersededEntryNotes.orEmpty()
    override fun seeThroughNotes(): List<Pair<String, String>> =
        read.runtime.capture?.model?.rig?.seeThroughNotes.orEmpty().map { it.original to it.reason.wire }
    override fun regenerationIssues(): List<io.github.psd2live.core.RigRegeneration.Issue> = emptyList()
    override fun staleRegenerations(): List<io.github.psd2live.core.RigRegeneration.Issue> = emptyList()
    override fun skeletonBindingIssues(): List<io.github.psd2live.core.quality.SkeletonBindingIssue> {
        val captured = read.runtime.capture ?: return emptyList()
        return captured.model.rig.skeletonBinding?.issues
            ?: io.github.psd2live.core.quality.SkeletonBindingQuality.issues(captured.model.rig.puppet, captured.document.rigEdits.skeleton)
    }
    override fun simulationBakeStale(sim: io.github.psd2live.algorithms.simulation.RigSimEdit): Boolean = capture().let {
        io.github.psd2live.core.sim.SimulationCatalog.stale(it.document.rigEdits, it.model.rig.puppet, sim)
    }
    override fun listSimulations(): List<io.github.psd2live.algorithms.simulation.RigSimEdit> = io.github.psd2live.core.sim.SimulationCatalog.entries(capture().document.rigEdits)
    override fun physicsFps(): Int = capture().document.rigEdits.physicsFps
    override fun activePhysics() = PhysicsCatalog.active(capture().model)
    override fun previewSession(): JsonObject = PreviewSessions.encode(pose)
    override fun sampleSourceColor(layerId: String, x: Int, y: Int): List<Int> = capture().document.sampleSourceColor(layerId, x, y)

    override fun layerMeshSettings(layerId: String): JsonObject {
        val captured = capture()
        require(captured.document.source.layers.any { it.id.raw == layerId } ||
            captured.model.analysis.layers.any { it.source.id.raw == layerId }) { "Layer not found: $layerId" }
        val settings = captured.document.meshOverrides[layerId] ?: captured.document.config().defaultMeshSettings(
            captured.model.analysis.layers.firstOrNull { it.source.id.raw == layerId }?.semantic?.tag)
        return buildJsonObject {
            put("overridden", layerId in captured.document.meshOverrides)
            put("outerMargin", settings.outerMargin); put("edgeMode", settings.edgeMode.name)
            put("edgeWidth", settings.edgeWidth); put("maxEdgeDistance", settings.maxEdgeDistance)
            put("interiorDensity", settings.interiorDensity); put("fillAlgorithm", settings.fillAlgorithm.name)
            put("suppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
            put("fillParameters", WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
            put("wrap", settings.wrap)
            put("alphaCoverage", settings.alphaCoverage ?: captured.document.config().meshAlphaCoverage)
            put("alphaThreshold", settings.alphaThreshold ?: captured.document.config().alphaThreshold)
        }
    }

    override fun solveSkeletonPose(request: JsonObject): JsonObject {
        val captured = capture()
        val spec = requireNotNull(skeletonSpec()?.takeIf { it.enabled }) { "No enabled skeleton is available" }
        val id = request.getValue("bone_id").jsonPrimitive.content
        val bones = SkeletonPoseSolver.posed(captured.model.rig.puppet, spec, pose.values)
        require(bones.any { it.bone.id == id }) { "Poseable bone not found: $id" }
        val target = request.getValue("target").jsonArray
        require(target.size == 2) { "Pose target must contain x and y" }
        val x = target[0].jsonPrimitive.float; val y = target[1].jsonPrimitive.float
        require(x.isFinite() && y.isFinite()) { "Pose target must be finite" }
        val ik = request["ik"]?.jsonPrimitive?.booleanOrNull ?: false
        val values = SkeletonPoseSolver.drag(spec, bones, BoneHit(id, tip = ik), x, y, pose.values, ik)
        return buildJsonObject {
            put("state", captured.state); put("project_id", captured.projectId)
            putJsonObject("values") { values.forEach { (parameter, value) -> put(parameter.raw, value) } }
        }
    }

    override fun getObject(target: WorkspaceKeyformTargetRef): WorkspaceObjectSnapshot {
        val rig = capture().model.rig
        val puppet = rig.puppet
        val kind = RigTargetKind.fromString(target.kind)

        return when (kind) {
            RigTargetKind.WARP_DEFORMER, RigTargetKind.ROTATION_DEFORMER -> {
                val deformer = puppet.deformers.firstOrNull { it.id.raw == target.id }
                    ?: throw IllegalArgumentException("Deformer not found: ${target.id}")
                when (deformer) {
                    is Deformer.Warp -> {
                        val grid = deformer.geometryGrid
                        val topo = mapOf(
                            "type" to "warp",
                            "rows" to deformer.rows.toString(),
                            "columns" to deformer.columns.toString(),
                            "controlPointsCount" to ((deformer.rows + 1) * (deformer.columns + 1)).toString(),
                            "isQuadTransform" to deformer.isQuadTransform.toString(),
                        )
                        val geoSnapshot = grid?.let { g ->
                            WorkspaceObjectGeometrySnapshot(
                                axes = g.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                                keyformCount = g.cells.size,
                                cells = g.cells.map { cell ->
                                    val coord = g.axes.indices.associate { i -> g.axes[i].parameterId.raw to g.axes[i].keys[cell.coordinate[i]] }
                                    WorkspaceObjectCellSnapshot(
                                        coordinate = coord,
                                        controlPoints = cell.form.controlPoints.toList(),
                                    )
                                },
                            )
                        }
                        val channelSnapshots = deformer.channelGrids.gridsByChannel.map { (ch, track) ->
                            WorkspaceObjectChannelTrackSnapshot(
                                channel = ch.name.lowercase(),
                                staticValue = when (ch) {
                                    FormChannel.OPACITY -> deformer.opacity.toString()
                                    FormChannel.MULTIPLY_COLOR -> deformer.multiplyColor.toString()
                                    FormChannel.SCREEN_COLOR -> deformer.screenColor.toString()
                                    else -> ""
                                },
                                axes = track.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                                keyformCount = track.cells.size,
                            )
                        }
                        WorkspaceObjectSnapshot(
                            target = target,
                            name = deformer.name,
                            parentId = deformer.parent?.raw,
                            partId = deformer.partId?.raw,
                            visible = deformer.isVisible,
                            topologyInfo = topo,
                            geometry = geoSnapshot,
                            channels = channelSnapshots,
                        )
                    }
                    is Deformer.Rotation -> {
                        val grid = deformer.geometryGrid
                        val topo = mapOf(
                            "type" to "rotation",
                            "baseAngle" to deformer.baseAngle.toString(),
                        )
                        val geoSnapshot = grid?.let { g ->
                            WorkspaceObjectGeometrySnapshot(
                                axes = g.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                                keyformCount = g.cells.size,
                                cells = g.cells.map { cell ->
                                    val coord = g.axes.indices.associate { i -> g.axes[i].parameterId.raw to g.axes[i].keys[cell.coordinate[i]] }
                                    WorkspaceObjectCellSnapshot(
                                        coordinate = coord,
                                        originX = cell.form.originX,
                                        originY = cell.form.originY,
                                        angle = cell.form.angle,
                                        scale = cell.form.scale,
                                    )
                                },
                            )
                        }
                        val channelSnapshots = deformer.channelGrids.gridsByChannel.map { (ch, track) ->
                            WorkspaceObjectChannelTrackSnapshot(
                                channel = ch.name.lowercase(),
                                staticValue = when (ch) {
                                    FormChannel.OPACITY -> deformer.opacity.toString()
                                    FormChannel.MULTIPLY_COLOR -> deformer.multiplyColor.toString()
                                    FormChannel.SCREEN_COLOR -> deformer.screenColor.toString()
                                    FormChannel.FLIP_X -> deformer.flipX.toString()
                                    FormChannel.FLIP_Y -> deformer.flipY.toString()
                                    else -> ""
                                },
                                axes = track.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                                keyformCount = track.cells.size,
                            )
                        }
                        WorkspaceObjectSnapshot(
                            target = target,
                            name = deformer.name,
                            parentId = deformer.parent?.raw,
                            partId = deformer.partId?.raw,
                            visible = deformer.isVisible,
                            topologyInfo = topo,
                            geometry = geoSnapshot,
                            channels = channelSnapshots,
                        )
                    }
                }
            }
            RigTargetKind.ART_MESH -> {
                val drawable = puppet.findDrawable(target.id)
                    ?: puppet.drawables.firstOrNull { rig.ownLayerIdByDrawableId[it.id.raw] == target.id }
                    ?: throw IllegalArgumentException("Drawable not found: ${target.id}")
                val grid = drawable.geometryGrid
                val topo = mapOf(
                    "type" to "art_mesh",
                    "vertexCount" to (drawable.mesh?.vertexCount ?: 0).toString(),
                    "triangleCount" to (drawable.mesh?.triangleCount ?: 0).toString(),
                    // A copy over the bangs reports its original's layer, and the original it copies; a bang with a
                    // window for the eyes, the eye parts clipping it inverted in the finished rig alone.
                    "layerId" to (rig.layerOf(drawable.id.raw) ?: ""),
                ) + (rig.seeThroughCopies[drawable.id.raw]?.let { mapOf("seeThroughOf" to it) } ?: emptyMap()) +
                    (rig.seeThroughWindows[drawable.id.raw]?.let { mapOf("seeThroughWindow" to it.joinToString(",")) } ?: emptyMap())
                val geoSnapshot = grid?.let { g ->
                    WorkspaceObjectGeometrySnapshot(
                        axes = g.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                        keyformCount = g.cells.size,
                        cells = g.cells.map { cell ->
                            val coord = g.axes.indices.associate { i -> g.axes[i].parameterId.raw to g.axes[i].keys[cell.coordinate[i]] }
                            WorkspaceObjectCellSnapshot(
                                coordinate = coord,
                                positionDeltas = cell.form.positionDeltas.toList(),
                            )
                        },
                    )
                }
                val channelSnapshots = drawable.channelGrids.gridsByChannel.map { (ch, track) ->
                    WorkspaceObjectChannelTrackSnapshot(
                        channel = ch.name.lowercase(),
                        staticValue = when (ch) {
                            FormChannel.OPACITY -> drawable.opacity.toString()
                            FormChannel.DRAW_ORDER -> drawable.drawOrder.toString()
                            FormChannel.MULTIPLY_COLOR -> drawable.multiplyColor.toString()
                            FormChannel.SCREEN_COLOR -> drawable.screenColor.toString()
                            else -> ""
                        },
                        axes = track.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                        keyformCount = track.cells.size,
                    )
                }
                WorkspaceObjectSnapshot(
                    target = target,
                    name = drawable.name,
                    parentId = drawable.parentDeformerId?.raw,
                    partId = null,
                    visible = drawable.isVisible,
                    topologyInfo = topo,
                    geometry = geoSnapshot,
                    channels = channelSnapshots,
                )
            }
            RigTargetKind.PART -> {
                val part = puppet.parts.firstOrNull { it.id.raw == target.id }
                    ?: throw IllegalArgumentException("Part not found: ${target.id}")
                val channelSnapshots = part.channelGrids.gridsByChannel.map { (ch, track) ->
                    WorkspaceObjectChannelTrackSnapshot(
                        channel = ch.name.lowercase(),
                        staticValue = when (ch) {
                            FormChannel.OPACITY -> part.composite.opacity.toString()
                            FormChannel.DRAW_ORDER -> part.drawOrder.toString()
                            FormChannel.MULTIPLY_COLOR -> part.composite.multiplyColor.toString()
                            FormChannel.SCREEN_COLOR -> part.composite.screenColor.toString()
                            else -> ""
                        },
                        axes = track.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                        keyformCount = track.cells.size,
                    )
                }
                WorkspaceObjectSnapshot(
                    target = target,
                    name = part.name,
                    parentId = null,
                    partId = part.id.raw,
                    visible = part.isVisible,
                    topologyInfo = mapOf("type" to "part", "childrenCount" to part.children.size.toString()),
                    geometry = null,
                    channels = channelSnapshots,
                )
            }
            RigTargetKind.GLUE -> {
                val glue = puppet.glues.firstOrNull { if (target.glueId != null) it.id == target.glueId
                    else it.id == target.id || (it.meshA.raw == target.id && it.meshB.raw == target.secondaryId) }
                    ?: throw IllegalArgumentException("Glue not found: ${target.id} -> ${target.secondaryId}")
                val channelSnapshots = glue.channelGrids.gridsByChannel.map { (ch, track) ->
                    WorkspaceObjectChannelTrackSnapshot(
                        channel = ch.name.lowercase(),
                        staticValue = glue.intensity.toString(),
                        axes = track.axes.map { WorkspaceObjectAxisSnapshot(it.parameterId.raw, it.keys.toList()) },
                        keyformCount = track.cells.size,
                    )
                }
                WorkspaceObjectSnapshot(
                    target = target,
                    name = "Glue_${glue.meshA.raw}_${glue.meshB.raw}",
                    parentId = null,
                    partId = null,
                    visible = true,
                    topologyInfo = mapOf("type" to "glue", "meshA" to glue.meshA.raw, "meshB" to glue.meshB.raw),
                    geometry = null,
                    channels = channelSnapshots,
                )
            }
        }
    }

    override fun listRigObjectSummaries(): List<JsonObject> {
        val rig=capture().model.rig
        val model=rig.puppet
        fun record(kind: String, id: String, name: String, parent: String?, layer: String? = null) =
            buildJsonObject {
                put("kind",JsonPrimitive(kind));put("id",JsonPrimitive(id))
                put("name",JsonPrimitive(name));put("parentId",JsonPrimitive(parent))
                layer?.let { put("layerId",JsonPrimitive(it)) }
            }
        return model.drawables.map { record("mesh",it.id.raw,it.name,it.parentDeformerId?.raw,rig.layerIdByDrawableId[it.id.raw]) } +
            model.deformers.map { record(if(it is Deformer.Warp) "warp" else "rotation",it.id.raw,it.name,it.parent?.raw) } +
            model.parts.map { p -> record("part",p.id.raw,p.name,model.parts.firstOrNull { io.github.psd2live.rig.model.OrgChild.Part(p.id) in it.children }?.id?.raw) }
    }

    override fun proposeSkeleton(): SkeletonSpec {
        val preview = capture().model
        return SkeletonAutoBuilder.build(preview)
    }

    override fun inspectRigGeometry(arguments: JsonObject): JsonObject {
        val captured = capture()
        return WorkspaceRigGeometry.inspect(captured.model.rig.puppet, arguments, captured.revision, captured.document.rigEdits)
    }

    override fun listPhysics(): List<PhysicsGroup> {
        val captured = capture()
        return WorkspaceDocumentEdits.physicsCatalog(captured.document, captured.model)
    }

    override fun reportSimulation(id: String, hold: Float, release: Float, wind: Pair<Float, Float>?,
                                  progress: (Float) -> Unit, cancelled: () -> Boolean): JsonObject {
        val captured = capture()
        val edit = requireNotNull(io.github.psd2live.core.sim.SimulationCatalog.entries(captured.document.rigEdits).firstOrNull { it.id == id }) { "Simulation not found: $id" }
        return io.github.psd2live.core.sim.SimAuthoring.report(captured.model.rig.puppet, edit, hold, release, wind, progress, cancelled)
    }

    override fun compareSimulation(id: String, motions: List<String>, progress: (Float) -> Unit, cancelled: () -> Boolean): JsonObject {
        val captured = capture()
        val results = io.github.psd2live.core.sim.SimulationCatalog.compare(captured.model, captured.document.rigEdits, id, motions,
            progress = progress, cancelled = cancelled)
        return buildJsonObject {
            put("id", id)
            putJsonArray("motions") { for (result in results) add(io.github.psd2live.algorithms.simulation.SimMotionCheck(result.motion, result.check).toJson()) }
        }
    }

    override fun simulatePhysics(arguments: JsonObject, progress: (Float) -> Unit, cancelled: () -> Boolean): JsonObject {
        val captured = capture()
        val config = captured.document.config()
        return io.github.psd2live.core.PhysicsSimulation.run(WorkspaceDocumentEdits.physicsCatalog(captured.document, captured.model),
            captured.model.rig.puppet.parameters, arguments, if (config.rigEdits.modifierStack != null) PhysicsCatalog.active(captured.model).isNotEmpty() else config.generatePhysics, captured.document.rigEdits.physicsFps, progress, cancelled)
    }
}
