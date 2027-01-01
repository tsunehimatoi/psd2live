/** Materializes placed source layers and reference quads into the scene and modifier stack. */
package io.github.psd2live.application

import io.github.psd2live.core.DocumentGenerators
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.ProgressListener
import io.github.psd2live.core.RasterMeshPlacement
import io.github.psd2live.core.RigBuilder
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneChildRef
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.transform
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Source layer insertion helper in the unified single-source architecture. */
object WorkspaceLayerInsertionEdits {
    fun freeze(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument = document

    /** A live modifier's deformer only exists after ordinary creation has run. Bind at the owning stage. */
    fun materialize(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        ids: Set<String>,
        parent: String?,
        checkCancelled: () -> Unit,
    ): WorkspaceDocument {
        checkCancelled()
        if (ids.isEmpty()) return document
        val owner = parent?.takeIf { id -> model.authored.rig.puppet.deformers.none { it.id.raw == id } }?.let { id ->
            val graph = DocumentGenerators.graph(document.rigEdits, modifierReport = model.rig.modifierReport)
            val kind = when (model.rig.puppet.deformers.firstOrNull { it.id.raw == id }) {
                is Deformer.Rotation -> "rotation"
                is Deformer.Warp -> "warp"
                null -> null
            }
            val node = kind?.let { DocumentGenerators.owner(graph, "object:$it:$id") }
                ?: DocumentGenerators.owner(graph, "object:warp:$id")
                ?: DocumentGenerators.owner(graph, "object:rotation:$id")
            node?.id?.takeIf { it.startsWith("modifier:") }?.removePrefix("modifier:")
        }
        val materialized = recordCreations(document, model, ids, parent.takeIf { owner == null }, checkCancelled)
        if (owner == null) return materialized

        val overlay = materialized.rigEdits
        val stackJson = overlay.modifierStack ?: return materialized
        val stack = RigModifierStack.fromJson(stackJson)
        val overrides = stack.overrides[owner].orEmpty()
        val lastBinds = overrides.asSequence()
            .filter { it["op"]?.jsonPrimitive?.contentOrNull == "structure" }
            .flatMap { it.getValue("edits").jsonArray.asSequence().map(JsonElement::jsonObject) }
            .filter { it["action"]?.jsonPrimitive?.contentOrNull == "bind" && it["kind"]?.jsonPrimitive?.contentOrNull == "mesh" }
            .associateBy { it.getValue("id").jsonPrimitive.content }

        val meshIds = LinkedHashSet<String>()
        for ((drawableId, layerId) in model.rig.layerIdByDrawableId) {
            if (layerId in ids || drawableId in ids) meshIds += drawableId
        }
        for (mesh in materialized.scene.meshes) {
            if (mesh.id in ids || mesh.layerId in ids) meshIds += mesh.id
        }
        val toBind = meshIds.filter { id ->
            val bind = lastBinds[id]
            bind?.get("parent_id")?.jsonPrimitive?.contentOrNull != parent ||
                bind["space"]?.jsonPrimitive?.contentOrNull != "canvas"
        }
        if (toBind.isEmpty()) return materialized

        val bindings = toBind.map { id ->
            buildJsonObject {
                put("op", "structure")
                put("generator", "modifier:$owner")
                putJsonArray("edits") {
                    addJsonObject {
                        put("action", "bind")
                        put("kind", "mesh")
                        put("id", JsonPrimitive(id))
                        put("parent_id", requireNotNull(parent))
                        put("space", "canvas")
                    }
                }
            }
        }
        return materialized.copy(rigEdits = overlay.copy(modifierStack = stack.withOverrides(owner, overrides + bindings).toJson()))
    }

    private fun meshIds(
        document: WorkspaceDocument,
        current: RigPreviewModel,
        baseScene: SceneState,
        ids: Set<String>,
    ): Map<String, String> {
        val existingFromScene = baseScene.meshes.filter { it.layerId in ids && !WorkspaceLayoutPreview.isPendingMesh(it.id) }
            .groupBy({ requireNotNull(it.layerId) }, { it.id })
        val existingFromModel = current.rig.layerIdByDrawableId.entries
            .filter { it.value in ids && !WorkspaceLayoutPreview.isPendingMesh(it.key) }
            .groupBy({ it.value }, { it.key })
        val taken = HashSet<String>()
        baseScene.meshes.mapTo(taken) { it.id }
        current.rig.puppet.drawables.mapTo(taken) { it.id.raw }
        current.authored.rig.puppet.drawables.mapTo(taken) { it.id.raw }
        return ids.associateWith { layer ->
            existingFromScene[layer]?.singleOrNull()
                ?: existingFromModel[layer]?.singleOrNull()
                ?: StableIds.fresh("ArtMeshImage") { it in taken }.also { taken += it }
        }
    }

    private fun recordCreations(
        document: WorkspaceDocument,
        current: RigPreviewModel,
        ids: Set<String>,
        parent: String?,
        checkCancelled: () -> Unit,
    ): WorkspaceDocument {
        checkCancelled()
        val layers = document.source.layers.filter { it.id.raw in ids && it.raster.width > 0 && it.raster.height > 0 }
        if (layers.isEmpty()) return document

        val baseScene = when {
            document.scene.meshes.isNotEmpty() -> document.scene
            document.layout.generation.generated -> SceneStateMapper.fromRig(
                current.authored.rig,
                document.source,
                document.assets,
                current.atlas,
                document.atlas.plan,
            ).copy(references = document.scene.references)
            else -> document.scene.copy(
                canvasWidth = document.source.widthPx.coerceAtLeast(1),
                canvasHeight = document.source.heightPx.coerceAtLeast(1),
            )
        }

        val chosenIds = meshIds(document, current, baseScene, ids)
        val decodedConfig = document.config()
        val orderStep = RigBuilder.generatedOrderStep(decodedConfig.drawOrderStep, layers.size)
        val orders = layers.sortedBy { it.order }.mapIndexed { index, layer ->
            layer.id.raw to ((layers.size - index) * orderStep).toFloat()
        }.toMap()
        val references = layers.filter { it.id.raw in document.layout.referenceLayerIds }
        val artwork = layers.filterNot { it.id.raw in document.layout.referenceLayerIds }
        val parentId = parent?.let(::DeformerId)
        val backed = document.source as? AssetBackedSourceArt
        val transforms = layers.associate { it.id.raw to it.transform }

        fun assetIdFor(layer: SourceLayer): AssetId =
            backed?.assetIdOf(layer.id.raw)
                ?: document.assets.asset(layer.id.raw)?.id
                ?: AssetId(layer.id.raw)

        fun orderFor(meshId: String, layerId: String): Float =
            decodedConfig.drawOrderOverrides[layerId]
                ?: decodedConfig.drawOrderOverrides[meshId]
                ?: orders[layerId]
                ?: 500f

        val createdNodes = ArrayList<ArtMeshNode>(layers.size)

        if (artwork.isNotEmpty()) {
            val artSource = WorkspaceSourceArt(document.source.widthPx, document.source.heightPx, artwork, document.source.groups)
            val meshConfig = decodedConfig.copy(
                meshOnly = true,
                generateDeformers = false,
                generatePhysics = false,
                parentOverrides = emptyMap(),
                rigEdits = RigEditOverlay.Empty,
            )
            val generated = PSD2LivePipeline().buildPreview(
                source = artSource,
                config = meshConfig,
                progress = ProgressListener { _, _ -> checkCancelled() },
            )
            val placedRig = RasterMeshPlacement.underParents(
                generated.rig,
                current.rig.puppet,
                { parentId },
                { mesh -> generated.rig.layerIdByDrawableId[mesh.raw]?.let(transforms::get) ?: io.github.psd2live.document.LayerTransform.IDENTITY },
                checkCancelled,
            )
            val artScene = SceneStateMapper.fromRig(placedRig, artSource, document.assets, generated.atlas)
            val layerById = artwork.associateBy { it.id.raw }
            for (node in artScene.meshes) {
                checkCancelled()
                val lid = node.layerId ?: placedRig.layerIdByDrawableId[node.id]
                val srcLayer = lid?.let(layerById::get)
                val targetId = lid?.let(chosenIds::get) ?: node.id
                createdNodes += node.copy(
                    id = targetId,
                    assetId = srcLayer?.let(::assetIdFor) ?: node.assetId,
                    layerId = lid,
                    parentDeformerId = parent,
                    drawOrder = if (lid != null) orderFor(targetId, lid) else node.drawOrder,
                    opacity = srcLayer?.opacity ?: node.opacity,
                    visible = srcLayer?.visible ?: node.visible,
                )
            }
        }

        for (layer in references) {
            checkCancelled()
            val meshId = chosenIds.getValue(layer.id.raw)
            createdNodes += rectangleNode(
                current = current,
                layer = layer,
                id = DrawableId(meshId),
                assetId = assetIdFor(layer),
                parent = parentId,
                drawOrder = orderFor(meshId, layer.id.raw),
            )
        }

        if (createdNodes.isEmpty()) return document

        val byId = createdNodes.associateBy { it.id }
        val replaced = HashSet<String>()
        val nextMeshes = baseScene.meshes.map { existing ->
            byId[existing.id]?.also { replaced += existing.id } ?: existing
        } + createdNodes.filterNot { it.id in replaced }

        val ownedByPart = baseScene.parts.flatMapTo(HashSet()) { p ->
            p.children.filterIsInstance<SceneChildRef.MeshRef>().map { it.id }
        }
        val inRoot = baseScene.rootChildren.filterIsInstance<SceneChildRef.MeshRef>().mapTo(HashSet()) { it.id }
        val addedRoots = createdNodes.map { it.id }.filter { it !in ownedByPart && it !in inRoot }.map(SceneChildRef::MeshRef)
        val nextScene = baseScene.copy(
            canvasWidth = baseScene.canvasWidth.takeIf { it > 0 } ?: document.source.widthPx.coerceAtLeast(1),
            canvasHeight = baseScene.canvasHeight.takeIf { it > 0 } ?: document.source.heightPx.coerceAtLeast(1),
            meshes = nextMeshes,
            rootChildren = baseScene.rootChildren + addedRoots,
            layers = backed?.records ?: baseScene.layers,
        )
        return document.withScene(nextScene)
    }

    /** Reference layers sample the whole raster on four corners, without tracing or triangulating its pixels. */
    private fun rectangleNode(
        current: RigPreviewModel,
        layer: SourceLayer,
        id: DrawableId,
        assetId: AssetId,
        parent: DeformerId?,
        drawOrder: Float,
    ): ArtMeshNode {
        val space = LayerSpace.of(layer)
        val canvas = floatArrayOf(space.left, space.top, space.right, space.top, space.right, space.bottom, space.left, space.bottom)
        val shown = RasterMeshPlacement.shown(canvas, layer.transform)
        val shell = Drawable(
            id = id,
            name = layer.name,
            parentDeformerId = parent,
            blendMode = BlendMode.Normal,
            maskedBy = emptyList(),
            mesh = null,
            geometryGrid = null,
            opacity = layer.opacity,
            isVisible = layer.visible,
            drawOrder = drawOrder,
        )
        val positions = if (parent == null) shown else requireNotNull(
            RasterMeshPlacement.underParent(current.rig.puppet, shell, shown),
        ) { "Parent transform cannot place the reference" }
        val w = layer.raster.width.toFloat()
        val h = layer.raster.height.toFloat()
        val assetUvs = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h)
        val indices = intArrayOf(0, 1, 2, 0, 2, 3)
        return ArtMeshNode(
            id = id.raw,
            name = layer.name,
            assetId = assetId,
            layerId = layer.id.raw,
            restPositions = positions,
            assetUvs = assetUvs,
            indices = indices,
            parentDeformerId = parent?.raw,
            drawOrder = drawOrder,
            opacity = layer.opacity,
            visible = layer.visible,
        )
    }
}
