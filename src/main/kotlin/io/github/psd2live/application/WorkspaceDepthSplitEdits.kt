package io.github.psd2live.application

import io.github.psd2live.algorithms.simulation.glueKey
import io.github.psd2live.core.DepthSplit
import io.github.psd2live.core.RigHitAreas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.Side
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPoolBuilder
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneGlueNode
import io.github.psd2live.document.scene.SceneGluePair
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

/** Immediate-Mode depth slice split operating directly on `(AssetPool, SceneState, AtlasState)`. */
internal object WorkspaceDepthSplitEdits {
    val supported = setOf("source_split_depth")

    fun apply(
        operation: WorkspaceDocumentOperation,
        document: WorkspaceDocument,
        model: RigPreviewModel,
        work: WorkspaceRasterWork,
    ): WorkspaceDocument {
        val request = operation.request
        work.progress(0.05f, "Preparing depth slices")
        val baseDoc = if (document.source is AssetBackedSourceArt || document.source.layers.isEmpty()) document
        else document.withIngestedAssets()
        val layers = baseDoc.source.layers.mapTo(HashSet()) { it.id.raw } + model.analysis.layers.map { it.source.id.raw }
        val meshes = model.rig.puppet.drawables.mapTo(HashSet()) { it.id.raw } +
            model.rig.puppet.surfaceSlices.map { it.id.raw }
        val generated = setOf("front_layer_id", "back_layer_id", "front_mesh_id", "back_mesh_id", "glue_id")
        fun named(field: String, prefix: String, taken: Set<String>) = request[field]?.jsonPrimitive?.content
            ?: StableIds.of(prefix, request, field, generated) { it in taken }

        val sourceId = request.getValue("source_id").jsonPrimitive.content
        val middleIds = request.getValue("middle_ids").jsonArray.map { it.jsonPrimitive.content }
        require(middleIds.isNotEmpty() && sourceId !in middleIds) { "Provide middle mesh IDs distinct from source_id" }
        require(middleIds.distinct().size == middleIds.size) { "Middle mesh IDs must be unique" }

        val sourceDrawable = requireNotNull(model.rig.puppet.drawables.firstOrNull { it.id.raw == sourceId }) {
            "Source mesh not found: $sourceId"
        }
        require(sourceDrawable.mesh != null) { "Depth source must be a mesh" }
        val authoredRig = model.authored.rig
        val layerId = requireNotNull(authoredRig.ownLayerIdByDrawableId[sourceId] ?: model.rig.layerIdByDrawableId[sourceId]) {
            "Source mesh has no source layer: $sourceId"
        }
        val sourceLayer = requireNotNull(baseDoc.source.layers.firstOrNull { it.id.raw == layerId }) {
            "Source layer not found: $layerId"
        }

        val names = request["names"]?.jsonArray?.map { it.jsonPrimitive.content.trim() }
            ?: listOf("${sourceDrawable.name} (back)", "${sourceDrawable.name} (front)")
        require(names.size == 2 && names.all { it.isNotBlank() } && names.distinct().size == 2) {
            "Name the back and front slices once"
        }
        val (backName, frontName) = names

        val decoded = baseDoc.config()
        val config = if ("drawOrderOverrides" in baseDoc.settings) decoded
        else decoded.copy(drawOrderOverrides = model.config.drawOrderOverrides)
        val middleOrders = middleIds.associateWith { mid ->
            val midDrawable = requireNotNull(model.rig.puppet.drawables.firstOrNull { it.id.raw == mid }) {
                "Middle mesh not found: $mid"
            }
            val midLayerId = model.rig.ownLayerIdByDrawableId[mid]
            config.drawOrderOverrides[midLayerId] ?: config.drawOrderOverrides[mid] ?: midDrawable.drawOrder
        }
        val low = middleOrders.values.min()
        val high = middleOrders.values.max()
        val placedOrders = middleOrders.mapValues { (_, order) ->
            when {
                low >= 1f && high <= 999f -> order
                low == high -> order.coerceIn(1f, 999f)
                else -> (1f + (order - low) / (high - low) * 998f).roundToInt().toFloat()
            }
        }
        val backOrder = placedOrders.values.min() - 1f
        val frontOrder = placedOrders.values.max() + 1f

        val frontId = named("front_layer_id", "depth:", layers)
        require(frontId.isNotBlank() && frontId !in layers) { "Front layer ID already exists: $frontId" }
        val frontMeshId = named("front_mesh_id", "ArtMeshDepth_", meshes)
        require(frontMeshId.isNotBlank() && frontMeshId !in meshes) { "Front mesh ID already exists: $frontMeshId" }

        fun copyLayer(id: String, name: String, order: Int): WorkspaceSourceLayer {
            val original = WorkspaceSourceLayer.copyOf(sourceLayer, order) as WorkspaceSourceLayer
            val pixels = ByteArray(original.raster.rgba.size)
            for (offset in pixels.indices step 4096) {
                work.checkpoint()
                original.raster.rgba.copyInto(pixels, offset, offset, minOf(offset + 4096, pixels.size))
            }
            return original.copy(
                id = LayerId(id),
                name = name,
                raster = LayerRaster(original.raster.width, original.raster.height, pixels),
                clipped = false,
                derived = false,
            )
        }

        if (baseDoc.atlas.mode == AtlasMode.EXTERNAL) {
            val frontLayer = copyLayer(frontId, frontName, (baseDoc.source.layers.maxOfOrNull { it.order } ?: 0) + 1)
            val rawSource = WorkspaceSourceArt(
                baseDoc.source.widthPx,
                baseDoc.source.heightPx,
                baseDoc.source.layers + frontLayer,
                baseDoc.source.groups,
            )
            val (nextAssets, backedSource) = AssetPoolBuilder.rebind(
                source = rawSource,
                pool = baseDoc.assets,
                layerAssetIds = baseDoc.layerAssetIds(),
                origin = AssetOrigin.USER_IMPORT,
                referenceLayerIds = baseDoc.layout.referenceLayerIds,
            )
            val orders = model.rig.puppet.drawables.associate { it.id.raw to it.drawOrder } +
                config.drawOrderOverrides +
                placedOrders.mapKeys { (id, _) -> model.rig.ownLayerIdByDrawableId[id] ?: id } +
                mapOf(layerId to backOrder, frontId to frontOrder)
            val inherited = baseDoc.layerOverrides[layerId]
                ?: model.analysis.layers.firstOrNull { it.source.id.raw == layerId }?.semantic?.let {
                    LayerClassificationOverride(it.type, it.tag, it.side, it.parameter, it.switchId, it.role)
                }
                ?: LayerClassificationOverride()
            return baseDoc.copy(
                source = backedSource,
                assets = nextAssets,
                layerVisibility = baseDoc.layerVisibility + (frontId to sourceDrawable.isVisible),
                layerOverrides = baseDoc.layerOverrides + (frontId to inherited),
                parentOverrides = baseDoc.parentOverrides + (frontId to sourceDrawable.parentDeformerId?.raw),
                meshOverrides = baseDoc.meshOverrides + listOfNotNull(baseDoc.meshOverrides[layerId]?.let { frontId to it }).toMap(),
                rigEdits = RigHitAreas.replacingMeshes(baseDoc.rigEdits, mapOf(sourceId to listOf(sourceId, frontMeshId))),
                settings = JsonObject(baseDoc.settings + ("drawOrderOverrides" to JsonObject(orders.mapValues { JsonPrimitive(it.value) }))),
            )
        }

        val backId = named("back_layer_id", "depth-back:", layers + frontId)
        require(backId.isNotBlank() && backId !in layers && backId != frontId) { "Back layer ID already exists: $backId" }
        val backMeshId = named("back_mesh_id", "ArtMeshDepthBack_", meshes + frontMeshId)
        require(backMeshId.isNotBlank() && backMeshId !in meshes && backMeshId != frontMeshId) { "Back mesh ID already exists: $backMeshId" }

        val backLayer = copyLayer(backId, backName, sourceLayer.order)
        val frontLayer = copyLayer(frontId, frontName, sourceLayer.order + 1)

        work.progress(0.45f, "Building depth slice scene and assets")
        val placed = WorkspacePartitionEdits.replaceSplitLayer(
            document = baseDoc,
            model = model,
            id = layerId,
            parts = listOf(frontLayer, backLayer),
            sides = listOf(Side.NONE, Side.NONE),
            explicitParentOnly = baseDoc.rigEdits.modifierStack != null,
        )
        val backAssetId = requireNotNull(placed.assetIdOfLayer(backId)) { "Missing asset for back slice: $backId" }
        val frontAssetId = requireNotNull(placed.assetIdOfLayer(frontId)) { "Missing asset for front slice: $frontId" }

        val baseScene = if (baseDoc.scene.meshes.isNotEmpty()) baseDoc.scene
        else SceneStateMapper.fromRig(authoredRig, baseDoc.source, baseDoc.assets, model.modifierAuthorAtlas ?: model.atlas)
            .copy(references = baseDoc.scene.references)
        val sourceMesh = requireNotNull(baseScene.mesh(sourceId)) { "Source mesh missing from scene: $sourceId" }
        val backMesh = sourceMesh.copy(
            id = backMeshId,
            name = backName,
            assetId = backAssetId,
            layerId = backId,
            drawOrder = backOrder,
        )
        val frontMesh = sourceMesh.copy(
            id = frontMeshId,
            name = frontName,
            assetId = frontAssetId,
            layerId = frontId,
            drawOrder = frontOrder,
        )
        fun remapChildren(children: List<SceneChildRef>): List<SceneChildRef> = children.flatMap { ref ->
            if (ref is SceneChildRef.MeshRef && ref.id == sourceId) {
                listOf(SceneChildRef.MeshRef(backMeshId), SceneChildRef.MeshRef(frontMeshId))
            } else listOf(ref)
        }
        val middleOrderByMeshId = placedOrders
        val updatedMeshes = baseScene.meshes.flatMap { m ->
            when {
                m.id == sourceId -> listOf(backMesh, frontMesh)
                m.id in middleOrderByMeshId -> listOf(m.copy(
                    drawOrder = middleOrderByMeshId.getValue(m.id),
                    maskedBy = m.maskedBy.map { if (it == sourceId) backMeshId else it },
                ))
                else -> listOf(m.copy(maskedBy = m.maskedBy.map { if (it == sourceId) backMeshId else it }))
            }
        }
        val updatedParts = baseScene.parts.map { p -> p.copy(children = remapChildren(p.children)) }
        val updatedRootChildren = remapChildren(baseScene.rootChildren)
        val updatedKeyforms = baseScene.keyforms.map { kf ->
            if (kf.targetKind == SceneKeyformTargetKind.MESH && kf.targetId == sourceId) kf.copy(targetId = backMeshId) else kf
        }
        val updatedPaths = baseScene.deformPaths.map { path ->
            if (path.meshId == sourceId) path.copy(meshId = backMeshId) else path
        }
        val updatedGroups = baseScene.vertexGroups.map { vg ->
            if (vg.meshId == sourceId) vg.copy(meshId = backMeshId) else vg
        }
        val weldId = "${DepthSplit.WELD_PREFIX}$backMeshId:$frontMeshId"
        val weldPairs = (0 until backMesh.vertexCount).map { v -> SceneGluePair(v, v, 1f, 0f) }
        val updatedGlues = baseScene.glues.map { g ->
            g.copy(
                meshA = if (g.meshA == sourceId) backMeshId else g.meshA,
                meshB = if (g.meshB == sourceId) backMeshId else g.meshB,
            )
        } + SceneGlueNode(weldId, backMeshId, frontMeshId, weldPairs)
        val updatedLayers = (placed.source as? AssetBackedSourceArt)?.records ?: baseScene.layers
        val nextScene = baseScene.copy(
            meshes = updatedMeshes,
            parts = updatedParts,
            rootChildren = updatedRootChildren,
            keyforms = updatedKeyforms,
            deformPaths = updatedPaths,
            vertexGroups = updatedGroups,
            glues = updatedGlues,
            layers = updatedLayers,
        )

        val orders = config.drawOrderOverrides - layerId - sourceId +
            placedOrders.mapKeys { (id, _) -> model.rig.ownLayerIdByDrawableId[id] ?: id } +
            mapOf(backId to backOrder, frontId to frontOrder)

        val modifiers = placed.rigEdits.modifierStack?.let { raw ->
            val glueKeys = model.rig.puppet.glues.filter { it.meshA.raw == sourceId || it.meshB.raw == sourceId }.associate { glue ->
                val a = if (glue.meshA.raw == sourceId) backMeshId else glue.meshA.raw
                val b = if (glue.meshB.raw == sourceId) backMeshId else glue.meshB.raw
                glueKey(RigIrMapper.glueToIr(glue)) to "$a|$b"
            }
            RigModifierStack.fromJson(raw)
                .retargetDepthSplit(sourceId, backMeshId, layerId, backId, glueKeys, frontMesh = frontMeshId)
                .toJson()
        }
        val nextRigEdits = RigHitAreas.replacingMeshes(placed.rigEdits, mapOf(sourceId to listOf(backMeshId, frontMeshId)))
            .copy(modifierStack = modifiers)

        work.progress(0.85f, "Finalizing depth slice bindings")
        return placed.copy(
            scene = nextScene,
            rigEdits = nextRigEdits,
            settings = JsonObject(placed.settings + ("drawOrderOverrides" to JsonObject(orders.mapValues { JsonPrimitive(it.value) }))),
        )
    }
}
