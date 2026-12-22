package io.github.psd2live.core

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.edit.withParameterCreated
import io.github.psd2live.rig.edit.withParameterRange
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*

/**
 * Journal operations for first-class native deformation primitives:
 * - [OP_PUT] / [OP_DELETE]: per-mesh independent [DeformInfluence] bindings (bones or deformer chains);
 * - [SLICE_PUT] / [SLICE_DELETE]: shared-vertex-buffer [SurfaceSlice] entries;
 * - [BONE_PUT] / [BONE_DELETE]: first-class native [Bone] joints.
 *
 * Also provides [liftLegacyGlue] to losslessly lift legacy cross-mesh [Glue] bindings into independent
 * per-mesh [DeformInfluence] records during replay or migration.
 */
internal object DeformInfluenceJournal {
    const val OP_PUT = "influence_put"
    const val OP_DELETE = "influence_delete"
    const val SLICE_PUT = "surface_slice_put"
    const val SLICE_DELETE = "surface_slice_delete"
    const val BONE_PUT = "bone_put"
    const val BONE_DELETE = "bone_delete"

    val OPS = setOf(OP_PUT, OP_DELETE, SLICE_PUT, SLICE_DELETE, BONE_PUT, BONE_DELETE)

    fun deterministicId(meshId: String, source: InfluenceSource): String = when (source) {
        is InfluenceSource.Bone -> "infl:$meshId:bone:${source.boneId.raw}"
        is InfluenceSource.DeformerChain -> "infl:$meshId:deformer:${source.deformerId?.raw ?: "root"}"
    }

    fun encodePut(
        meshId: String,
        source: InfluenceSource,
        weights: FloatArray,
        blendMode: InfluenceBlendMode = when (source) {
            is InfluenceSource.Bone -> InfluenceBlendMode.SKIN_DQS
            is InfluenceSource.DeformerChain -> InfluenceBlendMode.WEIGHTED_SUM
        },
        id: String = deterministicId(meshId, source),
        vertexIndices: IntArray = IntArray(0),
        intensity: Float = 1f,
        intensityChannels: List<KeyformGrid<ChannelValue>> = emptyList(),
        groupId: String? = null,
        order: Int = 0,
    ): JsonObject = buildJsonObject {
        put("op", OP_PUT)
        put("mesh_id", meshId)
        put("id", id)
        when (source) {
            is InfluenceSource.Bone -> {
                put("source_kind", "bone")
                put("source_id", source.boneId.raw)
            }
            is InfluenceSource.DeformerChain -> {
                put("source_kind", "deformer_chain")
                source.deformerId?.let { put("source_id", it.raw) }
            }
        }
        put("blend_mode", blendMode.name.lowercase())
        putJsonArray("weights") { weights.forEach { add(it) } }
        if (vertexIndices.isNotEmpty()) {
            putJsonArray("vertex_indices") { vertexIndices.forEach { add(it) } }
        }
        if (intensity != 1f) put("intensity", intensity)
        if (intensityChannels.isNotEmpty()) {
            putJsonArray("intensity_channels") {
                for (grid in intensityChannels) {
                    val axis = grid.axes.singleOrNull() ?: continue
                    addJsonObject {
                        put("parameter", axis.parameterId.raw)
                        putJsonArray("keys") { axis.keys.forEach { add(it) } }
                        putJsonArray("values") {
                            for (i in axis.keys.indices) {
                                val cell = grid.cells.firstOrNull { it.coordinate.size == 1 && it.coordinate[0] == i }
                                val scalar = (cell?.form as? ChannelValue.Scalar)?.value ?: 1f
                                add(scalar)
                            }
                        }
                    }
                }
            }
        }
        groupId?.let { put("group_id", it) }
        if (order != 0) put("order", order)
    }

    fun encodeDelete(
        meshId: String,
        id: String? = null,
        source: InfluenceSource? = null,
    ): JsonObject = buildJsonObject {
        put("op", OP_DELETE)
        put("mesh_id", meshId)
        id?.let { put("id", it) }
        when (source) {
            is InfluenceSource.Bone -> {
                put("source_kind", "bone")
                put("source_id", source.boneId.raw)
            }
            is InfluenceSource.DeformerChain -> {
                put("source_kind", "deformer_chain")
                source.deformerId?.let { put("source_id", it.raw) }
            }
            null -> Unit
        }
    }

    fun apply(model: PuppetModel, command: JsonObject): PuppetModel = when (command.getValue("op").jsonPrimitive.content) {
        OP_PUT -> applyInfluencePut(model, command)
        OP_DELETE -> applyInfluenceDelete(model, command)
        SLICE_PUT -> applySurfaceSlicePut(model, command)
        SLICE_DELETE -> applySurfaceSliceDelete(model, command)
        BONE_PUT -> applyBonePut(model, command)
        BONE_DELETE -> applyBoneDelete(model, command)
        else -> error("Unknown deform influence journal operation")
    }

    private fun parseSource(command: JsonObject): InfluenceSource {
        val kind = command.getValue("source_kind").jsonPrimitive.content
        val sourceId = command["source_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        return when (kind) {
            "bone" -> InfluenceSource.Bone(BoneId(requireNotNull(sourceId) { "Bone influence requires source_id" }))
            "deformer_chain" -> InfluenceSource.DeformerChain(sourceId?.let(::DeformerId))
            else -> error("Unknown influence source_kind: $kind")
        }
    }

    private fun parseBlendMode(raw: String?, source: InfluenceSource): InfluenceBlendMode = when (raw?.lowercase()) {
        "weighted_sum" -> InfluenceBlendMode.WEIGHTED_SUM
        "skin_lbs" -> InfluenceBlendMode.SKIN_LBS
        "skin_dqs" -> InfluenceBlendMode.SKIN_DQS
        null -> when (source) {
            is InfluenceSource.Bone -> InfluenceBlendMode.SKIN_DQS
            is InfluenceSource.DeformerChain -> InfluenceBlendMode.WEIGHTED_SUM
        }
        else -> error("Unknown influence blend_mode: $raw")
    }

    private fun applyInfluencePut(model: PuppetModel, command: JsonObject): PuppetModel {
        val meshId = DrawableId(command.getValue("mesh_id").jsonPrimitive.content)
        val drawable = model.drawables.firstOrNull { it.id == meshId } ?: return model
        val mesh = drawable.mesh ?: return model
        val source = parseSource(command)
        val blendMode = parseBlendMode(command["blend_mode"]?.jsonPrimitive?.contentOrNull, source)
        val id = command["id"]?.jsonPrimitive?.contentOrNull ?: deterministicId(meshId.raw, source)
        val weights = command.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        val vertexIndices = command["vertex_indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray() ?: IntArray(0)
        if (vertexIndices.isEmpty()) {
            require(weights.size == mesh.vertexCount) { "Dense influence weights (${weights.size}) must match mesh vertex count (${mesh.vertexCount})" }
        } else {
            require(weights.size == vertexIndices.size) { "Sparse influence weights (${weights.size}) must match vertex_indices (${vertexIndices.size})" }
            require(vertexIndices.all { it in 0 until mesh.vertexCount }) { "Sparse influence vertex index out of range" }
        }
        val intensity = command["intensity"]?.jsonPrimitive?.float ?: 1f
        val intensityChannels = command["intensity_channels"]?.jsonArray?.mapNotNull { entry ->
            val obj = entry.jsonObject
            val paramId = ParameterId(obj.getValue("parameter").jsonPrimitive.content)
            val keys = obj.getValue("keys").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            val values = obj.getValue("values").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            if (keys.isEmpty() || keys.size != values.size) null
            else KeyformGrid<ChannelValue>(
                listOf(KeyformAxis(paramId, keys)),
                keys.indices.map { i -> KeyformCell(intArrayOf(i), ChannelValue.Scalar(values[i]) as ChannelValue) },
            )
        }.orEmpty()
        val groupId = command["group_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val order = command["order"]?.jsonPrimitive?.int ?: 0
        val influence = DeformInfluence(
            source = source,
            weights = weights,
            blendMode = blendMode,
            vertexIndices = vertexIndices,
            intensity = intensity,
            intensityChannels = intensityChannels,
            id = id,
            groupId = groupId,
            order = order,
        )
        return model.copy(drawables = model.drawables.map { d ->
            if (d.id != meshId) d else {
                val filtered = d.influences.filterNot { existing ->
                    existing.id == id || (existing.id == null && existing.source == source)
                }
                d.copy(influences = filtered + influence)
            }
        })
    }

    private fun applyInfluenceDelete(model: PuppetModel, command: JsonObject): PuppetModel {
        val meshId = DrawableId(command.getValue("mesh_id").jsonPrimitive.content)
        val id = command["id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val source = if (command["source_kind"] != null) parseSource(command) else null
        return model.copy(drawables = model.drawables.map { d ->
            if (d.id != meshId) d else d.copy(influences = d.influences.filterNot { existing ->
                (id != null && existing.id == id) || (id == null && source != null && existing.source == source)
            })
        })
    }

    private fun applySurfaceSlicePut(model: PuppetModel, command: JsonObject): PuppetModel {
        val sliceId = DrawableId(command.getValue("id").jsonPrimitive.content)
        val hostId = DrawableId(command.getValue("mesh_id").jsonPrimitive.content)
        val host = model.drawables.firstOrNull { it.id == hostId } ?: return model
        val hostMesh = host.mesh ?: return model
        val name = command["name"]?.jsonPrimitive?.contentOrNull ?: host.name
        val indices = command["indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray()
            ?: hostMesh.indices.copyOf()
        val drawOrder = command["draw_order"]?.jsonPrimitive?.float ?: host.drawOrder
        val opacity = command["opacity"]?.jsonPrimitive?.float ?: host.opacity
        val partId = command["part_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.let(::PartId)
            ?: model.partByDrawable()[hostId]
        val layerId = command["layer_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val textureSourceRaw = command["texture_source_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        var tileId = host.atlasTileId
        var texturePage = host.texturePage
        var uvs = command["uvs"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray()
        if (layerId != null) {
            val resolvedTileId = PuppetSourceAtlas.tileIdFor(layerId, textureSourceRaw ?: PuppetSourceAtlas.SOURCE_ID_RAW)
            val tile = model.atlas.tiles.firstOrNull { it.id == resolvedTileId }
            val placement = tile?.placement
            if (placement != null) {
                tileId = resolvedTileId
                texturePage = placement.pageIndex
                if (uvs == null) {
                    val hostTex = RasterMeshJournal.TextureCoordinates(model, host)
                    val canvas = hostTex.toCanvas(hostMesh.uvs)
                    val probe = host.copy(atlasTileId = resolvedTileId, texturePage = placement.pageIndex)
                    uvs = RasterMeshJournal.TextureCoordinates(model, probe).toUvs(canvas)
                }
            }
        }
        val prior = model.surfaceSlices.firstOrNull { it.id == sliceId }
        val slice = SurfaceSlice(
            id = sliceId,
            name = name,
            meshId = hostId,
            indices = indices,
            uvs = uvs,
            partId = partId,
            blendMode = host.blendMode,
            alphaBlendMode = host.alphaBlendMode,
            maskedBy = host.maskedBy,
            invertMask = host.invertMask,
            channelGrids = ChannelGrids(host.channelGrids.gridsByChannel - FormChannel.DRAW_ORDER),
            drawOrder = drawOrder,
            opacity = opacity,
            multiplyColor = host.multiplyColor,
            screenColor = host.screenColor,
            culling = host.culling,
            isVisible = prior?.isVisible ?: host.isVisible,
            isSelectable = prior?.isSelectable ?: host.isSelectable,
            textureSourceId = if (layerId != null) null else host.textureSourceId,
            texturePage = texturePage,
            atlasTileId = tileId,
            userData = prior?.userData ?: "",
        )
        fun children(old: List<OrgChild>): List<OrgChild> = old.filterNot { it == OrgChild.Drawable(sliceId) }.flatMap {
            if (it == OrgChild.Drawable(hostId)) listOf(it, OrgChild.Drawable(sliceId)) else listOf(it)
        }
        return model.copy(
            surfaceSlices = model.surfaceSlices.filterNot { it.id == sliceId } + slice,
            parts = model.parts.map { it.copy(children = children(it.children)) },
            rootChildren = children(model.rootChildren),
        ).withDerivedRenderRoot()
    }

    private fun applySurfaceSliceDelete(model: PuppetModel, command: JsonObject): PuppetModel {
        val sliceId = DrawableId(command.getValue("id").jsonPrimitive.content)
        fun strip(old: List<OrgChild>) = old.filterNot { it == OrgChild.Drawable(sliceId) }
        return model.copy(
            surfaceSlices = model.surfaceSlices.filterNot { it.id == sliceId },
            parts = model.parts.map { it.copy(children = strip(it.children)) },
            rootChildren = strip(model.rootChildren),
        ).withDerivedRenderRoot()
    }

    private fun applyBonePut(model: PuppetModel, command: JsonObject): PuppetModel {
        val boneId = BoneId(command.getValue("id").jsonPrimitive.content)
        val name = command["name"]?.jsonPrimitive?.contentOrNull ?: boneId.raw
        val parent = command["parent"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val partId = command["part_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.let(::PartId)
        val restX = command["rest_x"]?.jsonPrimitive?.float ?: 0f
        val restY = command["rest_y"]?.jsonPrimitive?.float ?: 0f
        val restAngle = command["rest_angle"]?.jsonPrimitive?.float ?: 0f
        val length = command["length"]?.jsonPrimitive?.float ?: 0f
        val paramRaw = command["parameter_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val minAngle = command["min_angle"]?.jsonPrimitive?.float ?: -45f
        val maxAngle = command["max_angle"]?.jsonPrimitive?.float ?: 45f
        val direction = command["direction"]?.jsonPrimitive?.float ?: 1f

        var updated = model
        val grid = if (paramRaw != null) {
            val paramId = ParameterId(paramRaw)
            if (updated.parameters.none { it.id == paramId }) {
                updated = updated.withParameterCreated(paramId, name, ParameterKind.NORMAL)
                    .withParameterRange(paramId, minAngle, 0f, maxAngle)
            }
            val keys = floatArrayOf(minAngle, 0f, maxAngle).distinct().sorted().toFloatArray()
            KeyformGrid(
                listOf(KeyformAxis(paramId, keys)),
                keys.indices.map { i -> KeyformCell(intArrayOf(i), RotationPivotForm(restX, restY, keys[i] * direction, 1f)) },
            )
        } else {
            KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(restX, restY, 0f, 1f))))
        }
        val bone = Bone(
            id = boneId,
            name = name,
            parent = parent,
            partId = partId,
            restX = restX,
            restY = restY,
            restAngle = restAngle,
            length = length,
            geometryGrid = grid,
        )
        return updated.copy(bones = updated.bones.filterNot { it.id == boneId } + bone)
    }

    private fun applyBoneDelete(model: PuppetModel, command: JsonObject): PuppetModel {
        val boneId = BoneId(command.getValue("id").jsonPrimitive.content)
        return model.copy(
            bones = model.bones.filterNot { it.id == boneId },
            drawables = model.drawables.map { d ->
                val filtered = d.influences.filterNot { it.source == InfluenceSource.Bone(boneId) }
                if (filtered.size == d.influences.size) d else d.copy(influences = filtered)
            },
        )
    }

    /**
     * Losslessly lifts a legacy cross-mesh [glue] into independent per-mesh [DeformInfluence] bindings
     * on [glue.meshA] and [glue.meshB] (zero cross-mesh vertex reads).
     */
    fun liftLegacyGlue(model: PuppetModel, glue: Glue): PuppetModel {
        val drawableA = model.drawables.firstOrNull { it.id == glue.meshA } ?: return model
        val drawableB = model.drawables.firstOrNull { it.id == glue.meshB } ?: return model
        val meshA = drawableA.mesh ?: return model
        val meshB = drawableB.mesh ?: return model
        val intensityChannels = glue.channelGrids[FormChannel.GLUE_INTENSITY]?.let(::listOf).orEmpty()
        val stem = glue.id ?: "glue:${glue.meshA.raw}:${glue.meshB.raw}"

        fun buildSide(
            ownDrawable: Drawable,
            otherDrawable: Drawable,
            otherMesh: DrawableMesh,
            suffix: String,
            ownIndex: (GluePair) -> Int,
            otherIndex: (GluePair) -> Int,
            ownWeight: (GluePair) -> Float,
        ): DeformInfluence? {
            val idx = ArrayList<Int>()
            val w = ArrayList<Float>()
            val restPos = ArrayList<Float>()
            for (pair in glue.pairs) {
                val weight = ownWeight(pair)
                val oi = ownIndex(pair)
                val ti = otherIndex(pair)
                if (weight == 0f || oi !in 0 until ownDrawable.mesh!!.vertexCount || ti !in 0 until otherMesh.vertexCount) continue
                idx += oi
                w += weight
                restPos += otherMesh.positions[ti * 2]
                restPos += otherMesh.positions[ti * 2 + 1]
            }
            if (idx.isEmpty()) return null
            val otherIndices = glue.pairs.mapNotNull { pair ->
                val weight = ownWeight(pair)
                val oi = ownIndex(pair)
                val ti = otherIndex(pair)
                if (weight == 0f || oi !in 0 until ownDrawable.mesh!!.vertexCount || ti !in 0 until otherMesh.vertexCount) null else ti
            }
            val localOffsets = otherDrawable.geometryGrid?.let { grid ->
                KeyformGrid(
                    grid.axes,
                    grid.cells.map { cell ->
                        val sparse = FloatArray(otherIndices.size * 2) { j ->
                            val v = otherIndices[j / 2]
                            cell.form.positionDeltas.getOrElse(v * 2 + (j % 2)) { 0f }
                        }
                        KeyformCell(cell.coordinate, MeshDeltaForm(sparse))
                    },
                )
            }
            return DeformInfluence(
                source = InfluenceSource.DeformerChain(otherDrawable.parentDeformerId),
                weights = w.toFloatArray(),
                blendMode = InfluenceBlendMode.WEIGHTED_SUM,
                vertexIndices = idx.toIntArray(),
                intensity = glue.intensity,
                intensityChannels = intensityChannels,
                sourceRestPositions = restPos.toFloatArray(),
                localOffsets = localOffsets,
                id = "infl:$stem:$suffix",
                groupId = glue.id,
            )
        }

        val inflA = buildSide(drawableA, drawableB, meshB, "a", { it.indexA }, { it.indexB }, { it.weightA })
        val inflB = buildSide(drawableB, drawableA, meshA, "b", { it.indexB }, { it.indexA }, { it.weightB })
        if (inflA == null && inflB == null) return model
        return model.copy(drawables = model.drawables.map { d ->
            when (d.id) {
                glue.meshA -> if (inflA == null) d else d.copy(influences = d.influences.filterNot { it.id == inflA.id } + inflA)
                glue.meshB -> if (inflB == null) d else d.copy(influences = d.influences.filterNot { it.id == inflB.id } + inflB)
                else -> d
            }
        })
    }

    /**
     * Lifts every remaining legacy [Glue] in [model] into independent per-mesh [DeformInfluence]
     * records and clears [PuppetModel.glues] so downstream evaluation and export operate purely on
     * native per-mesh influences.
     */
    fun liftAllLegacyGlues(model: PuppetModel): PuppetModel {
        if (model.glues.isEmpty()) return model
        var current = model
        for (glue in model.glues) {
            current = liftLegacyGlue(current, glue)
        }
        return current.copy(glues = emptyList())
    }
}
