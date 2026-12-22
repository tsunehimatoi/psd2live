package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.i18n.tr
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.withDrawablesDeleted
import io.github.psd2live.document.art.LayerId
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.rig.model.*
import kotlin.math.roundToInt

/** Two independently paintable slices of the same rig, welded vertex for vertex. */
internal object DepthSplit {
    const val OP = "canvas_depth_split"

    data class Result(val preview: RigPreviewModel, val frontLayerId: String)
    data class Preparation(val source: SourceArt, val config: PipelineConfig, val frontLayerId: String)

    fun frontLayerIds(config: PipelineConfig): Set<String> = frontLayerIds(config.rigEdits)

    fun frontLayerIds(overlay: RigEditOverlay): Set<String> = overlay.authoringJournal.mapNotNullTo(LinkedHashSet()) {
        when (it["op"]?.jsonPrimitive?.contentOrNull) {
            OP -> it["layer_id"]?.jsonPrimitive?.contentOrNull
            ArtPrimitiveJournal.OP -> (it["depth"] as? JsonObject)?.get("front")?.jsonPrimitive?.contentOrNull
            else -> null
        }
    }

    /** A front slice keeps its topology when painted: the Glue welds it to the back vertex for vertex. */
    fun isFrontLayer(preview: RigPreviewModel?, layerId: String?): Boolean =
        layerId != null && preview != null && layerId in frontLayerIds(preview.config.rigEdits)

    /** The two slices of a materialized depth split, as new source layers, and the document settings they need. */
    data class Slices(val back: WorkspaceSourceLayer, val front: WorkspaceSourceLayer, val sourceLayerId: String,
                      val record: JsonObject, val drawOrderOverrides: Map<String, Float>, val classification: LayerClassificationOverride,
                      val parent: String?, val visible: Boolean, val simulations: RigEditOverlay,
                      /** For a version 2 record: the authored rig, the slices staged in it (back, front), and their Glues. */
                      val authored: PuppetModel? = null, val staged: PuppetModel? = null, val sliceIds: List<DrawableId> = emptyList(),
                      val replacedGlues: List<List<Glue>> = emptyList(), val weld: Glue? = null,
                      val coverage: io.github.psd2live.document.art.LayerBounds? = null, val neutral: Bounds? = null, val source: DrawableId? = null)

    /**
     * A depth split whose slices are both document-owned primitives: the source mesh and its layer are superseded,
     * the back takes the source's place (its Glues, masks and simulation targets), the front follows the back
     * through a directional Glue, and both carry the source's authored state at this point.
     */
    fun materialize(current: RigPreviewModel, config: PipelineConfig, sourceId: String, middleIds: List<String>,
                    backId: String, backDrawableId: String, frontId: String, frontDrawableId: String, glueId: String,
                    names: List<String>?, checkpoint: () -> Unit = {}): Slices {
        checkpoint()
        require(middleIds.isNotEmpty() && sourceId !in middleIds)
        require(middleIds.distinct().size == middleIds.size) { "Middle mesh IDs must be unique" }
        val source = requireNotNull(current.rig.puppet.drawables.firstOrNull { it.id.raw == sourceId }) { "Source mesh not found: $sourceId" }
        require(source.mesh != null) { "Depth source must be a mesh" }
        val middles = middleIds.map { id ->
            requireNotNull(current.rig.puppet.drawables.firstOrNull { it.id.raw == id }) { "Middle mesh not found: $id" }
                .also { require(it.mesh != null) { "Middle objects must be meshes" } }
        }
        val authoredRig = current.authored.rig
        val layerId = requireNotNull(authoredRig.ownLayerIdByDrawableId[sourceId]) {
            "Depth split needs a source artwork mesh: $sourceId"
        }
        val layer = requireNotNull(current.analysis.layers.firstOrNull { it.source.id.raw == layerId }) { "Source layer not found: $layerId" }
        val takenLayers = current.analysis.source.layers.map { it.id.raw } + current.analysis.layers.map { it.source.id.raw } +
            config.rigEdits.splitDrawableIds.keys + ArtPrimitiveJournal.ownedLayers(config.rigEdits) + ArtPrimitiveJournal.supersededLayers(config.rigEdits)
        val takenMeshes = current.rig.puppet.drawables.map { it.id.raw } + current.rig.puppet.deformers.map { it.id.raw } +
            current.baseRig.puppet.drawables.map { it.id.raw } + config.rigEdits.splitDrawableIds.values +
            ArtPrimitiveJournal.replacementDrawables(config.rigEdits).keys
        require(backId.isNotBlank() && backId !in takenLayers) { "Back layer ID already exists or is empty" }
        require(frontId.isNotBlank() && frontId !in takenLayers && frontId != backId) { "Front layer ID already exists or is empty" }
        require(backDrawableId.isNotBlank() && backDrawableId !in takenMeshes) { "Back mesh ID already exists or is empty" }
        require(frontDrawableId.isNotBlank() && frontDrawableId !in takenMeshes && frontDrawableId != backDrawableId) { "Front mesh ID already exists or is empty" }
        require(glueId.isNotBlank() && current.rig.puppet.glues.none { it.id == glueId } &&
            config.rigEdits.authoringJournal.none { it["glue_id"]?.jsonPrimitive?.contentOrNull == glueId }) { "Glue ID already exists or is empty" }
        val pieceNames = names?.map(String::trim) ?: listOf("${source.name} (back)", "${source.name} (front)")
        require(pieceNames.size == 2 && pieceNames.all { it.isNotBlank() } && pieceNames.distinct().size == 2) { "Name the back and front slices once" }
        val (backName, frontName) = pieceNames
        fun slice(id: String, name: String): WorkspaceSourceLayer {
            val original = WorkspaceSourceLayer.copyOf(layer.source, layer.source.order) as WorkspaceSourceLayer
            val pixels = ByteArray(original.raster.rgba.size)
            for (offset in pixels.indices step 4096) {
                checkpoint()
                original.raster.rgba.copyInto(pixels, offset, offset, minOf(offset + 4096, pixels.size))
            }
            return original.copy(id = LayerId(id), name = name, raster = LayerRaster(original.raster.width, original.raster.height, pixels),
                clipped = false, derived = false, sourceAssetId = null, sourceSpatialReferenceId = null)
        }
        val back = slice(backId, backName)
        val front = slice(frontId, frontName)
        val middleOrders = middles.associate { drawable ->
            val middleLayerId = current.rig.ownLayerIdByDrawableId[drawable.id.raw]
            drawable.id.raw to (config.drawOrderOverrides[middleLayerId]
                ?: config.drawOrderOverrides[drawable.id.raw] ?: drawable.drawOrder)
        }
        val low = middleOrders.values.min()
        val high = middleOrders.values.max()
        // Make room at the draw-order limits while preserving the middle objects' relative order.
        val placedOrders = middleOrders.mapValues { (_, order) ->
            when {
                low >= 1f && high <= 999f -> order
                low == high -> order.coerceIn(1f, 999f)
                // Whole numbers, as Cubism stores them.
                else -> (1f + (order - low) / (high - low) * 998f).roundToInt().toFloat()
            }
        }
        val backOrder = placedOrders.values.min() - 1f
        val frontOrder = placedOrders.values.max() + 1f
        // The authored state, before swings and simulations write their keyforms: those follow the back slice.
        val authored = authoredRig.puppet
        val original = requireNotNull(authored.drawables.firstOrNull { it.id == source.id }) {
            "Depth split needs a source artwork mesh: $sourceId"
        }
        val mesh = requireNotNull(original.mesh)
        val canvas = RasterMeshJournal.TextureCoordinates(authored, original).toCanvas(mesh.uvs)
        val backMesh = atOrder(original.copy(id = DrawableId(backDrawableId), name = backName,
            mesh = DrawableMesh(mesh.positions.copyOf(), canvas, mesh.indices.copyOf())), backOrder)
        val frontMesh = atOrder(original.copy(id = DrawableId(frontDrawableId), name = frontName,
            mesh = DrawableMesh(mesh.positions.copyOf(), canvas.copyOf(), mesh.indices.copyOf())), frontOrder)
        val slices = listOf(backMesh.id, frontMesh.id)
        fun children(old: List<OrgChild>) = old.flatMap { if (it == OrgChild.Drawable(source.id)) slices.map { id -> OrgChild.Drawable(id) } else listOf(it) }
        val staged = authored.copy(drawables = authored.drawables + backMesh + frontMesh,
            parts = authored.parts.map { it.copy(children = children(it.children)) },
            deformPaths = authored.deformPaths + authored.deformPaths.filter { it.drawableId == source.id }.flatMap { path ->
                listOf(path.copy(drawableId = backMesh.id), path.copy(id = "$glueId/${path.id}", drawableId = frontMesh.id))
            },
            vertexGroups = authored.vertexGroups + authored.vertexGroups.filter { it.drawableId == source.id }.flatMap { group ->
                listOf(group.copy(drawableId = backMesh.id, weights = group.weights.copyOf()), group.copy(drawableId = frontMesh.id, weights = group.weights.copyOf()))
            })
        val textureSource = PuppetSourceAtlas.SOURCE_ID_RAW
        val neutral = current.rig.sourceBoundsByDrawableId[sourceId] ?: ArtPrimitiveJournal.canvasBounds(canvas)
        val coverage = ArtPrimitiveJournal.coverage(layer.source.bounds, canvas)
        val primitives = listOf(backMesh to backId, frontMesh to frontId).map { (drawable, id) ->
            ArtPrimitiveJournal.encodePrimitive(staged, drawable, id, textureSource, coverage, neutral)
        }
        // The back is the source for every Glue that touched it; the front follows the back exactly.
        val replaced = authored.glues.filter { it.meshA == source.id || it.meshB == source.id }.map { glue ->
            listOf(glue.copy(meshA = if (glue.meshA == source.id) backMesh.id else glue.meshA,
                meshB = if (glue.meshB == source.id) backMesh.id else glue.meshB))
        }
        val weld = Glue(backMesh.id, frontMesh.id, (0 until mesh.vertexCount).map { GluePair(it, it, 0f, 1f) }, id = glueId)
        val record = JsonObject(ArtPrimitiveJournal.encode("depth", textureSource, listOf(source.id), listOf(layerId),
            mapOf(source.id to slices), primitives, replaced, listOf(weld), masks = mapOf(source.id to listOf(backMesh.id))) +
            ("depth" to buildJsonObject { put("back", backId); put("front", frontId); put("glue_id", glueId) }))
        checkpoint()
        val orders = current.rig.puppet.drawables.associate { it.id.raw to it.drawOrder } +
            config.drawOrderOverrides + placedOrders.mapKeys { (id, _) ->
                current.rig.ownLayerIdByDrawableId[id] ?: id
            } + mapOf(backId to backOrder, frontId to frontOrder)
        val inherited = config.layerOverrides[layerId] ?: layer.semantic.let {
            LayerClassificationOverride(it.type, it.tag, it.side, it.parameter, it.switchId, it.role)
        }
        // The back takes the source's simulation targets, baked offsets and Glue roles.
        val identity = SourcePartitionGeometry.Plan(listOf(SourcePartitionGeometry.Piece(mesh,
            List(mesh.vertexCount) { io.github.psd2live.rig.edit.VertexSource.FromOld(it) }, IntArray(mesh.vertexCount) { it })), IntArray(mesh.vertexCount))
        val simulations = SourcePartitionJournal.migrateSimulations(config.rigEdits, authored, source.id.raw, listOf(backDrawableId), identity)
        return Slices(back, front, layerId, record, orders, inherited, source.parentDeformerId?.raw, source.isVisible, simulations,
            authored, staged, slices, replaced, weld, coverage, neutral, source.id)
    }

    /**
     * [slices] as a split of whichever rig holds their source ([RigRegenerationCheckpoint.SplitParts]): the back and the
     * front are that rig's source at their draw orders, textured through the rig's atlas when it has their layers; the
     * back takes the source's Glues and masks, and the source goes. Null when the rig has no such source or another mesh
     * than the slices copied. The Glue that makes the front follow the back is the user's.
     */
    fun splitParts(slices: Slices): RigRegenerationCheckpoint.SplitParts {
        val sourceId = requireNotNull(slices.source)
        val staged = requireNotNull(slices.staged)
        val (backId, frontId) = slices.sliceIds
        val templates = listOf(backId to slices.back.id.raw, frontId to slices.front.id.raw).map { (id, layer) ->
            staged.drawables.single { it.id == id } to layer
        }
        val glueId = requireNotNull(slices.weld).id
        return RigRegenerationCheckpoint.SplitParts { model, user ->
            val source = model.drawables.firstOrNull { it.id == sourceId } ?: return@SplitParts null
            val mesh = source.mesh ?: return@SplitParts null
            val template = requireNotNull(templates.first().first.mesh)
            if (mesh.vertexCount != template.vertexCount || !mesh.indices.contentEquals(template.indices)) return@SplitParts null
            val parts = templates.map { (sliceTemplate, layer) ->
                val canvas = requireNotNull(sliceTemplate.mesh).uvs
                val tileId = PuppetSourceAtlas.tileIdFor(layer, PuppetSourceAtlas.SOURCE_ID_RAW)
                val tile = model.atlas.tiles.firstOrNull { it.id == tileId }
                val unplaced = source.copy(id = sliceTemplate.id, name = sliceTemplate.name, atlasTileId = tileId, textureSourceId = null,
                    mesh = DrawableMesh(mesh.positions.copyOf(), canvas, mesh.indices.copyOf()))
                val placed = if (tile?.placement == null) unplaced else unplaced.copy(texturePage = tile.placement!!.pageIndex).let { it.copy(mesh =
                    DrawableMesh(mesh.positions.copyOf(), RasterMeshJournal.TextureCoordinates(model, it).toUvs(canvas), mesh.indices.copyOf())) }
                atOrder(placed, sliceTemplate.drawOrder)
            }
            val (back, front) = parts
            fun children(old: List<OrgChild>) = old.flatMap { if (it == OrgChild.Drawable(sourceId)) parts.map { part -> OrgChild.Drawable(part.id) } else listOf(it) }
            val glues = model.glues.map { glue ->
                if (glue.meshA != sourceId && glue.meshB != sourceId) glue
                else glue.copy(meshA = if (glue.meshA == sourceId) back.id else glue.meshA, meshB = if (glue.meshB == sourceId) back.id else glue.meshB)
            } + listOfNotNull(slices.weld.takeIf { user })
            model.copy(drawables = model.drawables.map { drawable ->
                    drawable.copy(maskedBy = drawable.maskedBy.map { if (it == sourceId) back.id else it })
                } + parts,
                parts = model.parts.map { it.copy(children = children(it.children)) }, rootChildren = children(model.rootChildren),
                glues = glues,
                deformPaths = model.deformPaths + model.deformPaths.filter { it.drawableId == sourceId }.flatMap { path ->
                    listOf(path.copy(drawableId = back.id), path.copy(id = "$glueId/${path.id}", drawableId = front.id))
                },
                vertexGroups = model.vertexGroups + model.vertexGroups.filter { it.drawableId == sourceId }.flatMap { group ->
                    listOf(group.copy(drawableId = back.id, weights = group.weights.copyOf()), group.copy(drawableId = front.id, weights = group.weights.copyOf()))
                }).withDrawablesDeleted(setOf(sourceId))
        }
    }

    /** [drawable] drawn at [order]: no draw order keyforms, its blend shapes at the same order. */
    private fun atOrder(drawable: Drawable, order: Float): Drawable = drawable.copy(drawOrder = order,
        channelGrids = ChannelGrids(drawable.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
        blendShapes = drawable.blendShapes.map { binding -> binding.copy(forms = binding.forms.map { form ->
            form?.let { MeshForm(it.positionDeltas, order, it.opacity, it.multiplyColor, it.screenColor) }
        }) })

    fun build(pipeline: PSD2LivePipeline, current: RigPreviewModel, config: PipelineConfig,
              sourceId: String, middleId: String): Result =
        build(pipeline, current, config, sourceId, listOf(middleId))

    fun build(pipeline: PSD2LivePipeline, current: RigPreviewModel, config: PipelineConfig,
              sourceId: String, middleIds: List<String>): Result {
        val prepared = prepare(current, config, sourceId, middleIds,
            names = listOf(tr("editor.depthSplit.backName", current.rig.puppet.drawables.single { it.id.raw == sourceId }.name),
                tr("editor.depthSplit.frontName", current.rig.puppet.drawables.single { it.id.raw == sourceId }.name)))
        return Result(pipeline.buildPreviewAfterLayerSplit(current, prepared.source, prepared.config), prepared.frontLayerId)
    }

    /**
     * Pure preparation; production commands rebuild and commit the returned durable candidate. Unnamed objects are
     * named from the source and middle meshes (StableIds).
     */
    fun prepare(current: RigPreviewModel, config: PipelineConfig, sourceId: String, middleIds: List<String>,
                frontId: String = StableIds.stem("depth:", sourceId, middleIds),
                frontDrawableId: String = StableIds.stem("ArtMeshDepth_", sourceId, middleIds),
                glueId: String = StableIds.stem("GlueDepth_", sourceId, middleIds), names: List<String>? = null,
                checkpoint: () -> Unit = {}): Preparation {
        checkpoint()
        require(middleIds.isNotEmpty() && sourceId !in middleIds)
        require(middleIds.distinct().size == middleIds.size) { "Middle mesh IDs must be unique" }
        val source = requireNotNull(current.rig.puppet.drawables.firstOrNull { it.id.raw == sourceId }) { "Source mesh not found: $sourceId" }
        require(source.mesh != null) { "Depth source must be a mesh" }
        val middles = middleIds.distinct().map { id ->
            requireNotNull(current.rig.puppet.drawables.firstOrNull { it.id.raw == id }) { "Middle mesh not found: $id" }
                .also { require(it.mesh != null) { "Middle objects must be meshes" } }
        }
        val layerId = requireNotNull(current.rig.layerIdByDrawableId[sourceId]) { "Source mesh has no source layer" }
        val layer = requireNotNull(current.analysis.layers.firstOrNull { it.source.id.raw == layerId }) { "Source layer not found: $layerId" }
        require(frontId.isNotBlank() && current.analysis.source.layers.none { it.id.raw == frontId } &&
            current.analysis.layers.none { it.source.id.raw == frontId } && frontId !in config.rigEdits.splitDrawableIds) { "Front layer ID already exists or is empty" }
        require(frontDrawableId.isNotBlank() && current.rig.puppet.drawables.none { it.id.raw == frontDrawableId } &&
            current.rig.puppet.deformers.none { it.id.raw == frontDrawableId } && frontDrawableId !in config.rigEdits.splitDrawableIds.values) { "Front mesh ID already exists or is empty" }
        require(glueId.isNotBlank() && current.rig.puppet.glues.none { it.id == glueId } &&
            config.rigEdits.authoringJournal.none { it["glue_id"]?.jsonPrimitive?.contentOrNull == glueId }) { "Glue ID already exists or is empty" }
        val pieceNames = names?.map(String::trim) ?: listOf("${source.name} (back)", "${source.name} (front)")
        require(pieceNames.size == 2 && pieceNames.all { it.isNotBlank() } && pieceNames.distinct().size == 2) { "Name the back and front slices once" }
        val (backName, frontName) = pieceNames
        val original = WorkspaceSourceLayer.copyOf(layer.source, layer.source.order) as WorkspaceSourceLayer
        val pixels = ByteArray(original.raster.rgba.size)
        for (offset in pixels.indices step 4096) {
            checkpoint()
            original.raster.rgba.copyInto(pixels, offset, offset, minOf(offset + 4096, pixels.size))
        }
        val front = original.copy(id = LayerId(frontId), name = frontName,
            order = (current.analysis.source.layers.maxOfOrNull { it.order } ?: 0) + 1,
            raster = LayerRaster(original.raster.width, original.raster.height, pixels),
            clipped = false, derived = true, sourceAssetId = null, sourceSpatialReferenceId = null)
        val art = WorkspaceSourceArt(current.analysis.source.widthPx, current.analysis.source.heightPx,
            current.analysis.source.layers + front, current.analysis.source.groups)
        val middleOrders = middles.associate { drawable ->
            val middleLayerId = current.rig.layerIdByDrawableId[drawable.id.raw]
            drawable.id.raw to (config.drawOrderOverrides[middleLayerId]
                ?: config.drawOrderOverrides[drawable.id.raw] ?: drawable.drawOrder)
        }
        val low = middleOrders.values.min()
        val high = middleOrders.values.max()
        // Make room at the draw-order limits while preserving the middle objects' relative order.
        val placedOrders = middleOrders.mapValues { (_, order) ->
            when {
                low >= 1f && high <= 999f -> order
                low == high -> order.coerceIn(1f, 999f)
                // Whole numbers, as Cubism stores them.
                else -> (1f + (order - low) / (high - low) * 998f).roundToInt().toFloat()
            }
        }
        val backOrder = placedOrders.values.min() - 1f
        val frontOrder = placedOrders.values.max() + 1f
        val command = buildJsonObject {
            put("op", OP); put("id", frontDrawableId); put("source", sourceId)
            put("layer_id", frontId); put("back_name", backName); put("front_name", frontName)
            put("back_order", backOrder); put("front_order", frontOrder)
            put("glue_id", glueId)
            if (config.rigEdits.importedCmo3 != null) put("texture_source_id", Cmo3ModelImport.PAINT_SOURCE_ID)
        }
        val inherited = config.layerOverrides[layerId] ?: layer.semantic.let {
            LayerClassificationOverride(it.type, it.tag, it.side, it.parameter, it.switchId)
        }
        // Freeze the pre-copy frames and identities. Adding art must never renumber existing meshes
        // or change the coordinate systems against which their authored keyforms were written.
        val ids = current.stableLayerIdByDrawableId.entries.associate { it.value to it.key } + (frontId to frontDrawableId)
        val orders = current.rig.puppet.drawables.associate { it.id.raw to it.drawOrder } +
            config.drawOrderOverrides + placedOrders.mapKeys { (id, _) ->
                current.rig.layerIdByDrawableId[id] ?: id
            } + mapOf(layerId to backOrder, frontId to frontOrder)
        val updated = config.copy(
            layerOverrides = config.layerOverrides + (frontId to inherited),
            // Journal-created parents do not exist during base generation. Replay clones the
            // source's actual parent; the placeholder needs its original generation frame.
            parentOverrides = config.parentOverrides + (frontId to (current.rig.puppet.drawables
                .firstOrNull { it.id == source.id }?.parentDeformerId?.raw
                ?: current.baseRig.puppet.drawables.firstOrNull { it.id == source.id }?.parentDeformerId?.raw)),
            layerVisibility = config.layerVisibility + (frontId to source.isVisible),
            meshOverrides = config.meshOverrides + listOfNotNull(config.meshOverrides[layerId]?.let { frontId to it }).toMap(),
            drawOrderOverrides = orders,
            rigEdits = config.rigEdits.copy(
                splitBaselineLayerIds = config.rigEdits.splitBaselineLayerIds.ifEmpty {
                    current.analysis.source.layers.filterNot {
                        !RigLayerDeletion.deferred(config) && it.id.raw in config.deletedLayerIds
                    }.map { it.id.raw }.sorted().toSet()
                },
                splitDrawableIds = config.rigEdits.splitDrawableIds + ids,
                importedLayerIds = if (config.rigEdits.importedCmo3 == null) config.rigEdits.importedLayerIds else
                    config.rigEdits.importedLayerIds + (frontDrawableId to frontId),
                authoringJournal = config.rigEdits.authoringJournal + command,
            ),
        )
        checkpoint()
        return Preparation(art, updated, frontId)
    }

    /** Replays at the exact point the copy was made, after earlier mesh edits, before later ones. */
    fun apply(model: PuppetModel, command: JsonObject): PuppetModel {
        val source = model.drawables.firstOrNull { it.id.raw == command.getValue("source").jsonPrimitive.content }
            ?: return model // The rear layer may have been deleted subsequently.
        val mesh = source.mesh ?: return model
        val id = DrawableId(command.getValue("id").jsonPrimitive.content)
        val tileId = PuppetSourceAtlas.tileIdFor(command.getValue("layer_id").jsonPrimitive.content,
            command["texture_source_id"]?.jsonPrimitive?.content ?: PuppetSourceAtlas.SOURCE_ID_RAW)
        val fromTile = model.atlas.tiles.firstOrNull { it.id == source.atlasTileId } ?: return model
        val toTile = model.atlas.tiles.firstOrNull { it.id == tileId } ?: return model
        val from = fromTile.placement ?: return model
        val to = toTile.placement ?: return model
        val clone = source.copy(atlasTileId = tileId, texturePage = to.pageIndex)
        val sourceTexture = RasterMeshJournal.TextureCoordinates(model, source)
        val canvas = if (command["texture_source_id"] != null && sourceTexture.sourceId.raw != Cmo3ModelImport.PAINT_SOURCE_ID)
            mesh.positions.copyOf() else sourceTexture.toCanvas(mesh.uvs)
        val uvs = RasterMeshJournal.TextureCoordinates(model, clone).toUvs(canvas)
        fun atOrder(drawable: Drawable, order: Float): Drawable = drawable.copy(drawOrder = order,
            channelGrids = ChannelGrids(drawable.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
            blendShapes = drawable.blendShapes.map { binding -> binding.copy(forms = binding.forms.map { form ->
                form?.let { MeshForm(it.positionDeltas, order, it.opacity, it.multiplyColor, it.screenColor) }
            }) })
        val priorDrawable = model.drawables.firstOrNull { it.id == id }
        val priorSlice = model.surfaceSlices.firstOrNull { it.id == id }
        val back = atOrder(source.copy(name = command.getValue("back_name").jsonPrimitive.content),
            command.getValue("back_order").jsonPrimitive.float)
        val glueId = command.getValue("glue_id").jsonPrimitive.content
        // Native SurfaceSlice: front shares rear's deformed vertex buffer directly (zero extra evaluation, zero drift, zero follower glue).
        val frontSlice = SurfaceSlice(
            id = id,
            name = command.getValue("front_name").jsonPrimitive.content,
            meshId = source.id,
            indices = mesh.indices.copyOf(),
            uvs = uvs,
            partId = model.partByDrawable()[source.id],
            blendMode = source.blendMode,
            alphaBlendMode = source.alphaBlendMode,
            maskedBy = source.maskedBy,
            invertMask = source.invertMask,
            channelGrids = ChannelGrids(source.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
            drawOrder = command.getValue("front_order").jsonPrimitive.float,
            opacity = source.opacity,
            multiplyColor = source.multiplyColor,
            screenColor = source.screenColor,
            culling = source.culling,
            isVisible = priorSlice?.isVisible ?: priorDrawable?.isVisible ?: source.isVisible,
            isSelectable = priorSlice?.isSelectable ?: source.isSelectable,
            textureSourceId = null,
            texturePage = to.pageIndex,
            atlasTileId = tileId,
            userData = priorSlice?.userData ?: "",
        )
        fun children(old: List<OrgChild>): List<OrgChild> = old.filterNot { it == OrgChild.Drawable(id) }.flatMap {
            if (it == OrgChild.Drawable(source.id)) listOf(it, OrgChild.Drawable(id)) else listOf(it)
        }
        return model.copy(
            drawables = model.drawables.filterNot { it.id == id }.map { if (it.id == source.id) back else it },
            surfaceSlices = model.surfaceSlices.filterNot { it.id == id } + frontSlice,
            parts = model.parts.map { it.copy(children = children(it.children)) },
            rootChildren = children(model.rootChildren),
            glues = model.glues.filterNot { it.id == glueId },
            deformPaths = model.deformPaths.filterNot { it.drawableId == id },
            vertexGroups = model.vertexGroups.filterNot { it.drawableId == id },
        ).withDerivedRenderRoot()
    }

    /** Converts a front slice drawable into a native [SurfaceSlice] sharing [host]'s deformed vertex buffer. */
    internal fun toSurfaceSlice(model: PuppetModel, host: Drawable, front: Drawable): SurfaceSlice {
        val frontMesh = requireNotNull(front.mesh)
        return SurfaceSlice(
            id = front.id,
            name = front.name,
            meshId = host.id,
            indices = frontMesh.indices.copyOf(),
            uvs = frontMesh.uvs.copyOf(),
            partId = model.partByDrawable()[host.id],
            blendMode = front.blendMode,
            alphaBlendMode = front.alphaBlendMode,
            maskedBy = front.maskedBy,
            invertMask = front.invertMask,
            channelGrids = ChannelGrids(front.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
            drawOrder = front.drawOrder,
            opacity = front.opacity,
            multiplyColor = front.multiplyColor,
            screenColor = front.screenColor,
            culling = front.culling,
            isVisible = front.isVisible,
            isSelectable = front.isSelectable,
            textureSourceId = front.textureSourceId,
            texturePage = front.texturePage,
            atlasTileId = front.atlasTileId,
            userData = front.userData,
        )
    }

    /**
     * Promotes a depth-split front drawable + one-way follower [Glue] (identified by [glueId]) into a
     * native [SurfaceSlice] sharing the rear drawable's deformed vertex buffer.
     */
    internal fun promoteFollowerGlueToSurfaceSlice(model: PuppetModel, glueId: String): PuppetModel {
        val weld = model.glues.firstOrNull { it.id == glueId } ?: return model
        val back = model.drawables.firstOrNull { it.id == weld.meshA } ?: return model
        val front = model.drawables.firstOrNull { it.id == weld.meshB } ?: return model
        if (back.mesh == null || front.mesh == null) return model
        if (back.mesh!!.vertexCount != front.mesh!!.vertexCount) return model
        val slice = toSurfaceSlice(model, back, front)
        return model.copy(
            drawables = model.drawables.filterNot { it.id == front.id },
            surfaceSlices = model.surfaceSlices.filterNot { it.id == front.id } + slice,
            glues = model.glues.filterNot { it.id == glueId },
            deformPaths = model.deformPaths.filterNot { it.drawableId == front.id },
            vertexGroups = model.vertexGroups.filterNot { it.drawableId == front.id },
        ).withDerivedRenderRoot()
    }

    /**
     * Ensures every depth-split front slice sits under the same parent deformer as its back slice when
     * generators (such as swings or bones) wrapped the back slice into a deeper deformer, unless the user
     * explicitly reparented the front slice afterwards.
     */
    fun alignFrontParents(model: PuppetModel, overlay: RigEditOverlay): PuppetModel {
        val journal = overlay.authoringJournal
        if (journal.isEmpty()) return model
        val glueById = model.glues.mapNotNull { g -> g.id?.let { it to g } }.toMap()
        val pairs = mutableListOf<Triple<String, String, Int>>() // (backId, frontId, journalIndex)
        journal.forEachIndexed { index, entry ->
            when (entry["op"]?.jsonPrimitive?.contentOrNull) {
                OP -> {
                    val backId = entry["source"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
                    val frontId = entry["id"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
                    pairs += Triple(backId, frontId, index)
                }
                ArtPrimitiveJournal.OP -> {
                    val depth = entry["depth"] as? JsonObject ?: return@forEachIndexed
                    val glueId = depth["glue_id"]?.jsonPrimitive?.contentOrNull
                    val weld = glueId?.let { glueById[it] }
                    if (weld != null) {
                        pairs += Triple(weld.meshA.raw, weld.meshB.raw, index)
                    } else {
                        val backLayer = depth["back"]?.jsonPrimitive?.contentOrNull
                        val frontLayer = depth["front"]?.jsonPrimitive?.contentOrNull
                        val primitives = ArtPrimitiveJournal.primitives(entry)
                        val backId = primitives.firstOrNull { it["layer_id"]?.jsonPrimitive?.contentOrNull == backLayer }?.get("id")?.jsonPrimitive?.contentOrNull
                        val frontId = primitives.firstOrNull { it["layer_id"]?.jsonPrimitive?.contentOrNull == frontLayer }?.get("id")?.jsonPrimitive?.contentOrNull
                        if (backId != null && frontId != null) {
                            pairs += Triple(backId, frontId, index)
                        }
                    }
                }
            }
        }
        if (pairs.isEmpty()) return model

        fun explicitlyReparentedAfter(drawableId: String, afterIndex: Int): Boolean {
            for (i in (afterIndex + 1) until journal.size) {
                val entry = journal[i]
                if (entry["op"]?.jsonPrimitive?.contentOrNull != "structure") continue
                val edits = entry["edits"] as? JsonArray ?: continue
                for (edit in edits) {
                    val obj = edit as? JsonObject ?: continue
                    val action = obj["action"]?.jsonPrimitive?.contentOrNull
                    val kind = obj["kind"]?.jsonPrimitive?.contentOrNull
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull
                    if (kind == "mesh" && id == drawableId && (action == "bind" || action == "move")) return true
                }
            }
            return false
        }

        val byId = model.drawables.associateBy { it.id.raw }
        var current = model
        for ((backId, frontId, createdAt) in pairs) {
            val back = byId[backId] ?: continue
            val front = byId[frontId] ?: continue
            if (explicitlyReparentedAfter(frontId, createdAt)) continue
            if (back.mesh != null && front.mesh != null && back.mesh!!.vertexCount == front.mesh!!.vertexCount) {
                val slice = toSurfaceSlice(current, back, front)
                current = current.copy(
                    drawables = current.drawables.filterNot { it.id == front.id },
                    surfaceSlices = current.surfaceSlices.filterNot { it.id == front.id } + slice,
                    glues = current.glues.filterNot { it.meshA == back.id && it.meshB == front.id },
                    deformPaths = current.deformPaths.filterNot { it.drawableId == front.id },
                    vertexGroups = current.vertexGroups.filterNot { it.drawableId == front.id },
                )
            }
        }
        return if (current === model) model else current.withDerivedRenderRoot()
    }
}
