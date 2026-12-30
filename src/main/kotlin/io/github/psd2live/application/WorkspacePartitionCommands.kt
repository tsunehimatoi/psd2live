package io.github.psd2live.application

import io.github.psd2live.core.ArtMeshSplitAnalysis
import io.github.psd2live.core.ArtMeshSplitEngine
import io.github.psd2live.core.CharacterAnalyzer
import io.github.psd2live.core.MeshComponentSplit
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigHitAreas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SourcePartitionGeometry
import io.github.psd2live.core.SplitCutCurve
import io.github.psd2live.core.SplitMeshRebuildMode
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.defaultMeshSettings
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.ChannelMask
import io.github.psd2live.document.art.LayerBlend
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.storedCanvasRect
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.DrawableId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Immediate-Mode source partitions operating directly on `(AssetPool, SceneState, AtlasState)`. */
internal object WorkspacePartitionEdits {
    val supported = setOf("source_split_polygon", "source_split_components", "source_split_curves")

    fun wouldDiscardEdits(model: RigPreviewModel, id: String): Boolean {
        val authored = model.authored.rig
        val ids = authored.ownLayerIdByDrawableId.filterValues { it == id }.keys + id
        val edits = model.config.rigEdits
        return edits.simEdits.any { sim -> sim.targets.any { it in ids } } ||
            authored.puppet.glues.any { it.meshA.raw in ids || it.meshB.raw in ids }
    }

    fun authoredDrawable(model: RigPreviewModel, id: String): Pair<io.github.psd2live.rig.model.PuppetModel, io.github.psd2live.rig.model.Drawable>? {
        val authored = model.authored.rig
        val drawable = authored.puppet.drawables.firstOrNull { it.id.raw == id || authored.ownLayerIdByDrawableId[it.id.raw] == id }
            ?: return null
        return authored.puppet to drawable
    }

    fun componentPlan(model: RigPreviewModel, id: String, checkpoint: () -> Unit = {}): MeshComponentSplit.Plan? {
        val source = model.analysis.source.layers.firstOrNull { it.id.raw == id }
            ?: model.analysis.layers.firstOrNull { it.source.id.raw == id }?.source ?: return null
        if (source.clipped || source.blend != LayerBlend.Normal || source.channelMask != ChannelMask.ALL) return null
        val (authored, drawable) = authoredDrawable(model, id) ?: return null
        return drawable.mesh?.let { mesh ->
            MeshComponentSplit.detectCanvas(mesh, source, Cmo3ModelImport.textureCanvas(model, drawable, authored), checkpoint)
        }
    }

    fun apply(
        operation: WorkspaceDocumentOperation,
        document: WorkspaceDocument,
        model: RigPreviewModel,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
        freshSource: Boolean = false,
    ): WorkspaceDocument {
        require(operation.operation in supported)
        work.progress(0.05f, "Preparing source partition")
        val request = operation.request
        val id = request.getValue("layer_id").jsonPrimitive.content
        val source = document.source.layers.firstOrNull { it.id.raw == id }
            ?: model.analysis.layers.firstOrNull { it.source.id.raw == id }?.source
            ?: throw IllegalArgumentException("Source layer not found: $id")
        require(!source.clipped && source.blend == LayerBlend.Normal && source.channelMask == ChannelMask.ALL) {
            "Split requires a normal, unmasked source layer"
        }
        val names = request.getValue("names").jsonArray.map { it.jsonPrimitive.content.trim() }
        require(names.size >= 2 && names.all { it.isNotBlank() } && names.distinct().size == names.size) { "Name each piece once" }
        val known = (document.source.layers.map { it.id.raw } + model.analysis.layers.map { it.source.id.raw }).toHashSet()
        val pieceIds = request["piece_ids"]?.jsonArray?.map { it.jsonPrimitive.content }?.also { pieceIds ->
            require(pieceIds.size == names.size && pieceIds.distinct().size == pieceIds.size &&
                pieceIds.all { it.isNotBlank() && it !in known }) { "Piece IDs must be unique, new and match the names" }
        } ?: names.indices.fold(emptyList<String>()) { chosen, index ->
            chosen + StableIds.of("split:", request, "piece$index") { it in known || it in chosen }
        }
        val sides = request["sides"]?.jsonArray?.map { Side.valueOf(it.jsonPrimitive.content.uppercase()) }
            ?: List(names.size) { Side.NONE }
        require(sides.size == names.size) { "Provide one side per piece" }
        val componentPlan = if (operation.operation == "source_split_components")
            componentPlan(model, id, work::checkpoint) ?: throw IllegalArgumentException("Layer has no splittable mesh islands: $id") else null
        val pieces = when (operation.operation) {
            "source_split_polygon" -> {
                require(names.size == 2) { "Polygon partition requires two names" }
                partitionSourcePolygon(source, request, pieceIds, work)
            }
            "source_split_curves" -> {
                val curves = request.getValue("curves").jsonArray.map { SplitCutCurve.fromJson(it.jsonObject) }
                require(curves.any { it.anchors.size >= 2 }) { "Provide at least one cut curve with two or more anchors" }
                ArtMeshSplitEngine.materializePieceLayers(source, curves, names, pieceIds, work::checkpoint).second
            }
            else -> {
                val plan = requireNotNull(componentPlan)
                require(plan.components.size == names.size) { "Names must match the current mesh island count: ${plan.components.size}" }
                plan.pieces(names, pieceIds, work::checkpoint)
            }
        }
        work.progress(0.75f, "Updating source assets and scene bindings")
        val placed = replaceSplitLayer(document, model, id, pieces, sides)
        val drawableId = authoredDrawable(model, id)?.second?.id?.raw
        if (freshSource || drawableId == null) return placed
        val newMeshIds = allocateSplitIds(document, model, pieces)
        val modifiers = placed.rigEdits.modifierStack?.let { raw ->
            RigModifierStack.fromJson(raw).retarget(mapOf(
                ModifierTarget("mesh", drawableId) to newMeshIds.map { ModifierTarget("mesh", it) },
                ModifierTarget("layer", id) to pieces.map { ModifierTarget("layer", it.id.raw) },
            )).toJson()
        }
        val overlay = RigHitAreas.replacingMeshes(placed.rigEdits, mapOf(drawableId to newMeshIds)).copy(modifierStack = modifiers)
        val nextScene = if (placed.scene.meshes.isEmpty()) placed.scene else {
            val oldMesh = placed.scene.meshes.firstOrNull { it.layerId == id || it.id == drawableId }
            val oldId = oldMesh?.id ?: drawableId
            val cfg = placed.config()
            val stubs = pieces.zip(newMeshIds).mapNotNull { (piece, pieceMeshId) ->
                val assetId = placed.assetIdOfLayer(piece.id.raw) ?: return@mapNotNull null
                if (placed.assets.asset(assetId) == null) return@mapNotNull null
                piece to io.github.psd2live.document.scene.ArtMeshNode(
                    id = pieceMeshId,
                    name = piece.name,
                    assetId = assetId,
                    layerId = piece.id.raw,
                    restPositions = FloatArray(0),
                    assetUvs = FloatArray(0),
                    indices = IntArray(0),
                    parentDeformerId = oldMesh?.parentDeformerId,
                    partId = oldMesh?.partId,
                    drawOrder = oldMesh?.drawOrder ?: 500f,
                    opacity = piece.opacity,
                    visible = piece.visible,
                )
            }
            val pieceMeshes = stubs.map { it.second }
            val pieceRefs = pieceMeshes.map { io.github.psd2live.document.scene.SceneChildRef.MeshRef(it.id) }
            fun replaceRefs(refs: List<io.github.psd2live.document.scene.SceneChildRef>) = refs.flatMap { ref ->
                if (ref is io.github.psd2live.document.scene.SceneChildRef.MeshRef && ref.id == oldId) pieceRefs else listOf(ref)
            }
            val updatedMeshes = if (oldMesh != null) {
                placed.scene.meshes.flatMap { m -> if (m.id == oldId) pieceMeshes else listOf(m) }
            } else {
                placed.scene.meshes + pieceMeshes
            }
            val updatedLayers = (placed.source as? AssetBackedSourceArt)?.records ?: placed.scene.layers
            var rebuilt = placed.scene.copy(
                meshes = updatedMeshes,
                parts = placed.scene.parts.map { p -> p.copy(children = replaceRefs(p.children)) },
                rootChildren = replaceRefs(placed.scene.rootChildren),
                keyforms = placed.scene.keyforms.filterNot {
                    it.targetKind == io.github.psd2live.document.scene.SceneKeyformTargetKind.MESH && it.targetId == oldId
                },
                deformPaths = placed.scene.deformPaths.filterNot { it.meshId == oldId },
                vertexGroups = placed.scene.vertexGroups.filterNot { it.meshId == oldId },
                glues = placed.scene.glues.filterNot { it.meshA == oldId || it.meshB == oldId },
                layers = updatedLayers,
            )
            for ((piece, stub) in stubs) {
                val meshSettings = placed.meshOverrides[piece.id.raw] ?: cfg.defaultMeshSettings(null)
                val nextAttempt = runCatching {
                    io.github.psd2live.core.scene.SceneMutations.rebuildMeshFromAsset(
                        scene = rebuilt,
                        assets = placed.assets,
                        meshId = stub.id,
                        layer = piece,
                        settings = meshSettings,
                        alphaThreshold = cfg.alphaThresholdFor(piece.id.raw),
                        coverAllAlpha = cfg.alphaCoverageFor(piece.id.raw),
                    )
                }.getOrNull()
                if (nextAttempt != null) rebuilt = nextAttempt
                else rebuilt = rebuilt.removeMeshes(setOf(stub.id))
            }
            rebuilt
        }
        return placed.copy(scene = nextScene, rigEdits = overlay)
    }

    fun geometry(
        model: RigPreviewModel,
        puppet: io.github.psd2live.rig.model.PuppetModel,
        drawable: io.github.psd2live.rig.model.Drawable,
        componentPlan: MeshComponentSplit.Plan?,
        splitAnalysis: ArtMeshSplitAnalysis?,
        rebuildMode: SplitMeshRebuildMode,
        request: JsonObject,
        count: Int,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): SourcePartitionGeometry.Plan {
        val mesh = requireNotNull(drawable.mesh)
        val canvas = Cmo3ModelImport.textureCanvas(model, drawable, puppet)
        return when {
            componentPlan != null -> SourcePartitionGeometry.components(mesh, canvas, componentPlan.ownerByVertex, count, work::checkpoint)
            splitAnalysis != null -> {
                val glued = puppet.glues.flatMapTo(HashSet()) { glue ->
                    buildList {
                        if (glue.meshA == drawable.id) glue.pairs.forEach { add(it.indexA) }
                        if (glue.meshB == drawable.id) glue.pairs.forEach { add(it.indexB) }
                    }
                }
                ArtMeshSplitEngine.buildPartitionPlan(mesh, canvas, splitAnalysis, rebuildMode, glued, work::checkpoint)
            }
            else -> SourcePartitionGeometry.polygon(
                mesh,
                canvas,
                request.getValue("polygon").jsonArray.map {
                    val pair = it.jsonArray
                    pair[0].jsonPrimitive.double to pair[1].jsonPrimitive.double
                },
                work::checkpoint,
            )
        }
    }

    private fun rebindWithPieces(
        document: WorkspaceDocument,
        parentLayerId: String,
        pieces: List<WorkspaceSourceLayer>,
        orderedLayers: List<SourceLayer>,
    ): Pair<AssetPool, AssetBackedSourceArt> {
        val parentAsset = document.assetIdOfLayer(parentLayerId)?.let(document.assets::asset)
        val taken = HashSet<String>().apply {
            document.assets.folders.mapTo(this) { it.id }
            document.assets.assets.mapTo(this) { it.id.raw }
        }
        var pool = document.assets
        val bindings = LinkedHashMap<String, AssetId>(document.layerAssetIds())
        for (piece in pieces) {
            val assetId = AssetId(StableIds.fresh(StableIds.stem("asset_", piece.id.raw, piece.name)) { it in taken })
            taken += assetId.raw
            val imageAsset = ImageAsset(
                id = assetId,
                name = piece.name.ifBlank { piece.id.raw },
                folderId = parentAsset?.folderId,
                kind = AssetKind.BITMAP,
                origin = parentAsset?.origin ?: AssetOrigin.USER_IMPORT,
                pixels = DirectRasterPixelData(piece.raster),
                defaultPlacement = piece.storedCanvasRect ?: LayerCanvasRect.of(piece.bounds),
                placementWidth = document.source.widthPx,
                placementHeight = document.source.heightPx,
                tags = parentAsset?.tags.orEmpty(),
                sourceUri = piece.id.raw,
                opacity = piece.opacity,
                visible = piece.visible,
            )
            pool = pool.putAsset(imageAsset)
            bindings[piece.id.raw] = assetId
        }
        val rawSource = WorkspaceSourceArt(
            document.source.widthPx,
            document.source.heightPx,
            orderedLayers.mapIndexed { index, layer -> WorkspaceSourceLayer.copyOf(layer, orderedLayers.size - index) },
            document.source.groups,
        )
        return AssetPoolBuilder.rebind(
            source = rawSource,
            pool = pool,
            layerAssetIds = bindings,
            origin = parentAsset?.origin ?: AssetOrigin.USER_IMPORT,
            referenceLayerIds = document.layout.referenceLayerIds,
        )
    }

    fun requireCurrentSplitId(overlay: RigEditOverlay, id: String) {}

    fun requireCurrentSplitReferences(overlay: RigEditOverlay, model: RigPreviewModel, request: JsonObject) {}

    fun allocateSplitIds(document: WorkspaceDocument, model: RigPreviewModel, layers: List<WorkspaceSourceLayer>): List<String> {
        val reserved = LinkedHashSet<String>()
        for (puppet in listOf(model.rig.puppet, model.authored.rig.puppet, model.baseRig.puppet)) {
            puppet.drawables.forEach { reserved += it.id.raw }
            puppet.deformers.forEach { reserved += it.id.raw }
        }
        val art = WorkspaceSourceArt(document.source.widthPx, document.source.heightPx, layers, document.source.groups)
        val analysis = CharacterAnalyzer.analyze(art, document.config())
        val existing = reserved.withIndex().associate { (index, id) -> "\u0000reserved:$index" to DrawableId(id) }
        val assigned = RigBuilder.assignSplitDrawableIds(analysis, existing)
        return layers.map { layer ->
            assigned[layer.id.raw]?.raw ?: run {
                val base = "ArtMeshPart" + java.util.UUID.nameUUIDFromBytes(layer.id.raw.toByteArray(Charsets.UTF_8)).toString().replace("-", "")
                var candidate = base
                var suffix = 2
                while (candidate in reserved) candidate = "$base${suffix++}"
                candidate
            }.also { reserved += it }
        }
    }

    fun replaceSplitLayer(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        id: String,
        parts: List<WorkspaceSourceLayer>,
        sides: List<Side>,
        explicitParentOnly: Boolean = false,
    ): WorkspaceDocument {
        val original = document.source.layers.firstOrNull { it.id.raw == id }
            ?: model.analysis.layers.first { it.source.id.raw == id }.source
        val classification = document.layerOverrides[id] ?: model.analysis.layers.firstOrNull { it.source.id.raw == id }?.semantic?.let {
            LayerClassificationOverride(it.type, it.tag, it.side, it.parameter, it.switchId)
        } ?: LayerClassificationOverride()
        val ids = parts.map { it.id.raw }
        val authored = model.authored.rig
        val parent = if (id in document.parentOverrides) document.parentOverrides[id] else authored.puppet.drawables.firstOrNull {
            it.id.raw == id || authored.ownLayerIdByDrawableId[it.id.raw] == id
        }?.parentDeformerId?.raw
        val owner = if (document.source.layers.any { it.id.raw == id }) id else document.source.layers
            .map { it.id.raw }.filter { id.startsWith("$it:") }.maxByOrNull(String::length)
        val stacked = document.source.layers.flatMap { if (it.id.raw == owner) listOf(it) + parts else listOf(it) }
            .let { if (owner == null) it + parts else it }
            .filterNot { it.id.raw == id }
        val (nextAssets, backedSource) = rebindWithPieces(document, id, parts, stacked)
        val drawOrders = document.settings["drawOrderOverrides"]?.jsonObject.orEmpty() + ids.mapNotNull { next ->
            document.settings["drawOrderOverrides"]?.jsonObject?.get(id)?.let { next to it }
        }.toMap()
        return document.copy(
            source = backedSource,
            assets = nextAssets,
            layerOverrides = document.layerOverrides - id + ids.mapIndexed { index, next ->
                next to classification.copy(side = sides[index].takeUnless { it == Side.NONE } ?: classification.side)
            },
            layerVisibility = document.layerVisibility - id + ids.associateWith { document.layerVisibility[id] ?: original.visible },
            parentOverrides = if (!explicitParentOnly) document.parentOverrides - id + ids.associateWith { parent }
                else if (id in document.parentOverrides) document.parentOverrides - id + ids.associateWith { document.parentOverrides[id] }
                else document.parentOverrides,
            meshOverrides = document.meshOverrides - id + ids.mapNotNull { next -> document.meshOverrides[id]?.let { next to it } }.toMap(),
            settings = if (drawOrders.isEmpty()) document.settings else JsonObject(document.settings + ("drawOrderOverrides" to JsonObject(drawOrders))),
        )
    }
}

internal data class WorkspacePartitionCommit(val commit: WorkspaceCommit<RigPreviewModel>, val mutation: WorkspaceMutationResult)

internal class WorkspacePartitionCommands(
    private val runtime: WorkspaceRuntime<RigPreviewModel>,
    private val observer: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
) {
    companion object { val supported = WorkspacePartitionEdits.supported + WorkspaceDepthSplitEdits.supported }
    private val commands = WorkspaceDocumentCommands(runtime, rasterWork = observer)

    suspend fun execute(
        projectId: String,
        state: String,
        operations: List<WorkspaceDocumentOperation>,
        summary: String,
        author: MutationAuthor,
        beforeCommit: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { _, _, _ -> },
    ): WorkspacePartitionCommit {
        require(operations.isNotEmpty() && operations.all { it.operation in supported })
        val context = currentCoroutineContext()
        val job = context[WorkspacePartitionJobExecution]
        job?.check(operations)
        val before = runtime.capture()
        if (state != before.state) throw WorkspaceConflict(state, before.state)
        require(projectId == before.projectId) { "Operation targets another project" }
        context.ensureActive()
        val project: (WorkspaceCapture<RigPreviewModel>, WorkspaceDocument, RigPreviewModel) -> Unit = { capture, document, model ->
            context.ensureActive(); context[WorkspaceJobContext]?.progress(0.95f, "Committing source partition")
            beforeCommit(capture, document, model)
        }
        val result = if (operations.size == 1) commands.executeCandidate(
            projectId,
            state,
            summary,
            author,
            mutation = { document, model ->
                WorkspaceDocumentEdits.apply(
                    operations.single(),
                    document,
                    model,
                    rasterWork = observer.cancellable(context) { fraction, message ->
                        context[WorkspaceJobContext]?.progress(0.05f + 0.2f * fraction, message)
                    },
                )
            },
            beforeCommit = project,
        ) else commands.execute(projectId, state, summary, operations, author, beforeCommit = project)
        val oldIds = before.document.source.layers.mapTo(HashSet()) { it.id.raw }
        val mutation = WorkspaceMutationResult(
            result.capture.historyHead,
            result.capture.revision,
            result.capture.document.source.layers.map { it.id.raw }.filterNot { it in oldIds },
            summary,
            affectedObjectIds = WorkspaceDocumentCommands.createdObjectIds(before.model.rig.puppet, result.capture.model.rig.puppet),
            applied = result.applied,
            state = result.capture.state,
            projectId = result.capture.projectId,
        )
        job?.committed(JsonObject(mutation.sourceResult()))
        return WorkspacePartitionCommit(result, mutation)
    }
}

internal class WorkspacePartitionJobExecution(private val operation: String, private val completion: WorkspaceJobCompletion) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspacePartitionJobExecution>
    fun check(operations: List<WorkspaceDocumentOperation>) {
        require(operations.size == 1 && operations.single().operation == operation) { "A nested command cannot replace the active source partition" }
    }
    fun committed(result: JsonObject) { completion.committed(WorkspaceOperationOutput(result)) }
}
