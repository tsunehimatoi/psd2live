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
        meshPositions: FloatArray? = null,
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
        if (meshPositions != null && meshPositions.size >= 2) {
            val fullNorm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(meshPositions)
            if (vertexIndices.isEmpty() && fullNorm.size == weights.size * 2) {
                putJsonArray("rest_positions") { fullNorm.forEach { add(it) } }
            } else if (vertexIndices.isNotEmpty() && vertexIndices.all { it * 2 + 1 < fullNorm.size }) {
                putJsonArray("rest_positions") {
                    for (idx in vertexIndices) { add(fullNorm[idx * 2]); add(fullNorm[idx * 2 + 1]) }
                }
            }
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

    fun encodeSurfaceSlicePut(
        id: String,
        meshId: String,
        name: String = id,
        indices: IntArray? = null,
        meshPositions: FloatArray? = null,
        uvs: FloatArray? = null,
        drawOrder: Float? = null,
        opacity: Float? = null,
        partId: String? = null,
        layerId: String? = null,
        textureSourceId: String? = null,
    ): JsonObject = buildJsonObject {
        put("op", SLICE_PUT)
        put("id", id)
        put("name", name)
        put("mesh_id", meshId)
        indices?.let { idx ->
            putJsonArray("indices") { idx.forEach { add(it) } }
            if (meshPositions != null && meshPositions.size >= 2 && idx.isNotEmpty() && idx.size % 3 == 0) {
                val triAnchors = MeshSpatialResampler.captureSliceTriangleAnchors(idx, meshPositions)
                if (triAnchors.isNotEmpty()) {
                    putJsonArray(MeshSpatialResampler.TRIANGLE_ANCHORS_KEY) { triAnchors.forEach { add(it) } }
                }
            }
        }
        uvs?.let { sliceUvs ->
            putJsonArray("uvs") { sliceUvs.forEach { add(it) } }
            if (meshPositions != null && meshPositions.size == sliceUvs.size) {
                val norm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(meshPositions)
                putJsonArray(MeshSpatialResampler.REST_POSITIONS_KEY) { norm.forEach { add(MeshSpatialResampler.round4(it)) } }
            }
        }
        drawOrder?.let { put("draw_order", it) }
        opacity?.let { put("opacity", it) }
        partId?.let { put("part_id", it) }
        layerId?.let { put("layer_id", it) }
        textureSourceId?.let { put("texture_source_id", it) }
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
        val id = command["id"]?.jsonPrimitive?.contentOrNull ?: deterministicId(meshId.raw, source)
        val prior = drawable.influences.firstOrNull { existing ->
            existing.id == id || (existing.id == null && existing.source == source)
        }
        val blendMode = command["blend_mode"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
            ?.let { parseBlendMode(it, source) }
            ?: prior?.blendMode
            ?: parseBlendMode(null, source)
        val rawWeights = command.getValue("weights").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        val rawIndices = command["vertex_indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray() ?: IntArray(0)
        val restAnchors = command["rest_positions"]?.jsonArray
        val (weights, vertexIndices) = if (rawIndices.isEmpty() && rawWeights.size != mesh.vertexCount &&
            restAnchors != null && restAnchors.size == rawWeights.size * 2 && rawWeights.isNotEmpty() && mesh.vertexCount > 0) {
            val srcNorm = FloatArray(restAnchors.size) { restAnchors[it].jsonPrimitive.float }
            val dstNorm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(mesh.positions)
            val resampled = FloatArray(mesh.vertexCount) { v ->
                val tx = dstNorm[v * 2]; val ty = dstNorm[v * 2 + 1]
                var best = 0; var bestD = Float.POSITIVE_INFINITY
                for (i in rawWeights.indices) {
                    val d = kotlin.math.hypot(srcNorm[i * 2] - tx, srcNorm[i * 2 + 1] - ty)
                    if (d < bestD) { bestD = d; best = i }
                }
                rawWeights[best].coerceIn(0f, 1f)
            }
            resampled to IntArray(0)
        } else if (rawIndices.isNotEmpty() && rawWeights.size == rawIndices.size &&
            rawIndices.any { it !in 0 until mesh.vertexCount } &&
            restAnchors != null && restAnchors.size == rawWeights.size * 2 && mesh.vertexCount > 0) {
            val srcNorm = FloatArray(restAnchors.size) { restAnchors[it].jsonPrimitive.float }
            val dstNorm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(mesh.positions)
            val mergedByVertex = LinkedHashMap<Int, Float>()
            for (i in rawWeights.indices) {
                val sx = srcNorm[i * 2]; val sy = srcNorm[i * 2 + 1]
                var best = 0; var bestD = Float.POSITIVE_INFINITY
                for (v in 0 until mesh.vertexCount) {
                    val d = kotlin.math.hypot(dstNorm[v * 2] - sx, dstNorm[v * 2 + 1] - sy)
                    if (d < bestD) { bestD = d; best = v }
                }
                mergedByVertex[best] = maxOf(mergedByVertex[best] ?: 0f, rawWeights[i].coerceIn(0f, 1f))
            }
            val sortedEntries = mergedByVertex.entries.sortedBy { it.key }
            FloatArray(sortedEntries.size) { sortedEntries[it].value } to IntArray(sortedEntries.size) { sortedEntries[it].key }
        } else {
            if (rawIndices.isEmpty()) {
                require(rawWeights.size == mesh.vertexCount) { "Dense influence weights (${rawWeights.size}) must match mesh vertex count (${mesh.vertexCount})" }
            } else {
                require(rawWeights.size == rawIndices.size) { "Sparse influence weights (${rawWeights.size}) must match vertex_indices (${rawIndices.size})" }
                require(rawIndices.all { it in 0 until mesh.vertexCount }) { "Sparse influence vertex index out of range" }
            }
            rawWeights to rawIndices
        }
        val intensity = command["intensity"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.floatOrNull
            ?: prior?.intensity
            ?: 1f
        val intensityChannels = if ("intensity_channels" in command) {
            command["intensity_channels"]?.takeUnless { it is JsonNull }?.jsonArray?.mapNotNull { entry ->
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
        } else {
            prior?.intensityChannels.orEmpty()
        }
        val groupId = if ("group_id" in command) {
            command["group_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        } else {
            prior?.groupId
        }
        val order = command["order"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.intOrNull ?: prior?.order ?: 0
        val preservedSourceRest = preserveSourceRestPositions(prior, source, vertexIndices, mesh)
        val preservedLocalOffsets = preserveLocalOffsets(prior, source, vertexIndices, mesh.vertexCount)
        val preservedLocalShapes = preserveLocalShapes(prior, source, vertexIndices, mesh.vertexCount)
        val influence = DeformInfluence(
            source = source,
            weights = weights,
            blendMode = blendMode,
            vertexIndices = vertexIndices,
            intensity = intensity,
            intensityChannels = intensityChannels,
            intensityModulators = prior?.intensityModulators.orEmpty(),
            sourceRestPositions = preservedSourceRest,
            localOffsets = preservedLocalOffsets,
            localShapes = preservedLocalShapes,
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

    private fun preserveSourceRestPositions(
        prior: DeformInfluence?,
        source: InfluenceSource,
        newIndices: IntArray,
        mesh: DrawableMesh,
    ): FloatArray? {
        if (prior == null || prior.source != source) return null
        val oldRest = prior.sourceRestPositions ?: return null
        if (prior.vertexIndices.contentEquals(newIndices)) return oldRest.copyOf()
        return remapCoords(oldRest, prior.vertexIndices, newIndices, mesh.vertexCount, mesh.positions)
    }

    private fun remapCoords(
        oldCoords: FloatArray,
        oldIndices: IntArray,
        newIndices: IntArray,
        vertexCount: Int,
        defaultDense: FloatArray? = null,
    ): FloatArray {
        val dense = if (defaultDense != null) defaultDense.copyOf(vertexCount * 2) else FloatArray(vertexCount * 2)
        if (oldIndices.isEmpty()) {
            val count = minOf(vertexCount, oldCoords.size / 2)
            for (v in 0 until count) {
                dense[v * 2] = oldCoords[v * 2]
                dense[v * 2 + 1] = oldCoords[v * 2 + 1]
            }
        } else {
            for (k in oldIndices.indices) {
                val v = oldIndices[k]
                if (v in 0 until vertexCount && k * 2 + 1 < oldCoords.size) {
                    dense[v * 2] = oldCoords[k * 2]
                    dense[v * 2 + 1] = oldCoords[k * 2 + 1]
                }
            }
        }
        if (newIndices.isEmpty()) return dense
        val sparse = FloatArray(newIndices.size * 2)
        for (k in newIndices.indices) {
            val v = newIndices[k]
            if (v in 0 until vertexCount) {
                sparse[k * 2] = dense[v * 2]
                sparse[k * 2 + 1] = dense[v * 2 + 1]
            }
        }
        return sparse
    }

    private fun preserveLocalOffsets(
        prior: DeformInfluence?,
        source: InfluenceSource,
        newIndices: IntArray,
        vertexCount: Int,
    ): KeyformGrid<MeshDeltaForm>? {
        if (prior == null || prior.source != source) return null
        val oldOffsets = prior.localOffsets ?: return null
        if (prior.vertexIndices.contentEquals(newIndices)) return oldOffsets
        return KeyformGrid(
            axes = oldOffsets.axes,
            cells = oldOffsets.cells.map { cell ->
                KeyformCell(
                    coordinate = cell.coordinate,
                    form = MeshDeltaForm(remapCoords(cell.form.positionDeltas, prior.vertexIndices, newIndices, vertexCount)),
                )
            },
        )
    }

    private fun preserveLocalShapes(
        prior: DeformInfluence?,
        source: InfluenceSource,
        newIndices: IntArray,
        vertexCount: Int,
    ): List<BlendShapeBinding<MeshForm>> {
        if (prior == null || prior.source != source || prior.localShapes.isEmpty()) return emptyList()
        if (prior.vertexIndices.contentEquals(newIndices)) return prior.localShapes
        return prior.localShapes.map { binding ->
            binding.copy(
                forms = binding.forms.map { form ->
                    form?.let {
                        MeshForm(
                            positionDeltas = remapCoords(it.positionDeltas, prior.vertexIndices, newIndices, vertexCount),
                            drawOrder = it.drawOrder,
                            opacity = it.opacity,
                            multiplyColor = it.multiplyColor,
                            screenColor = it.screenColor,
                        )
                    }
                },
            )
        }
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
        val rawIndices = command["indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray()
        val triAnchors = command[MeshSpatialResampler.TRIANGLE_ANCHORS_KEY]?.jsonArray
            ?.map { it.jsonPrimitive.float }?.toFloatArray()
        val indices = if (rawIndices == null) {
            hostMesh.indices.copyOf()
        } else {
            require(rawIndices.size % 3 == 0) { "Surface slice indices length (${rawIndices.size}) must be a multiple of 3" }
            if (triAnchors != null && triAnchors.size >= 6 && triAnchors.size % 6 == 0) {
                if (MeshSpatialResampler.sliceIndicesMatchAnchors(rawIndices, triAnchors, hostMesh.positions)) {
                    rawIndices
                } else {
                    MeshSpatialResampler.resampleSliceTriangles(triAnchors, hostMesh.positions, hostMesh.indices)
                }
            } else {
                require(rawIndices.all { it in 0 until hostMesh.vertexCount }) {
                    "Surface slice indices contain an out-of-range vertex index for host mesh vertex count (${hostMesh.vertexCount})"
                }
                rawIndices
            }
        }
        val prior = model.surfaceSlices.firstOrNull { it.id == sliceId }
        val drawOrder = command["draw_order"]?.jsonPrimitive?.float ?: host.drawOrder
        val hasExplicitOpacity = command["opacity"]?.takeUnless { it is JsonNull } != null
        val opacity = command["opacity"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.float ?: host.opacity
        val requestedPartId = command["part_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.let(::PartId)
        val hostPartId = model.partByDrawable()[hostId]
        val partId = if (requestedPartId != null && model.parts.any { it.id == requestedPartId }) requestedPartId else hostPartId
        val layerId = command["layer_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val textureSourceRaw = command["texture_source_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        var tileId = prior?.atlasTileId ?: host.atlasTileId
        var texturePage = if (prior?.atlasTileId != null) prior.texturePage else host.texturePage
        var uvs = command["uvs"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray()
        if (uvs != null && uvs.size != hostMesh.positions.size) {
            val restAnchors = command[MeshSpatialResampler.REST_POSITIONS_KEY]?.jsonArray
            if (restAnchors != null && restAnchors.size == uvs.size && uvs.isNotEmpty() && uvs.size % 2 == 0) {
                val srcNorm = FloatArray(restAnchors.size) { restAnchors[it].jsonPrimitive.float }
                val dstNorm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(hostMesh.positions)
                uvs = MeshSpatialResampler.resampleVec2Field(uvs, srcNorm, dstNorm)
            } else {
                require(uvs.size == hostMesh.positions.size) {
                    "Surface slice uvs length (${uvs.size}) must match host mesh positions length (${hostMesh.positions.size})"
                }
            }
        }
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
        val strippedChannels = if (hasExplicitOpacity) {
            setOf(FormChannel.DRAW_ORDER, FormChannel.OPACITY)
        } else {
            setOf(FormChannel.DRAW_ORDER)
        }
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
            channelGrids = ChannelGrids(host.channelGrids.gridsByChannel - strippedChannels),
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
            blendShapes = prior?.blendShapes ?: emptyList(),
            userData = prior?.userData ?: "",
        )
        val placeInExplicitPart = partId != null && partId != hostPartId
        fun stripSlice(old: List<OrgChild>): List<OrgChild> = old.filterNot { it == OrgChild.Drawable(sliceId) }
        fun insertAfterHost(old: List<OrgChild>): List<OrgChild> = stripSlice(old).flatMap {
            if (it == OrgChild.Drawable(hostId)) listOf(it, OrgChild.Drawable(sliceId)) else listOf(it)
        }
        val updatedParts = if (placeInExplicitPart) {
            model.parts.map { p ->
                val stripped = stripSlice(p.children)
                if (p.id == partId) p.copy(children = stripped + OrgChild.Drawable(sliceId)) else p.copy(children = stripped)
            }
        } else {
            model.parts.map { p -> p.copy(children = insertAfterHost(p.children)) }
        }
        val updatedRootChildren = if (placeInExplicitPart) stripSlice(model.rootChildren) else insertAfterHost(model.rootChildren)
        return model.copy(
            surfaceSlices = model.surfaceSlices.filterNot { it.id == sliceId } + slice,
            parts = updatedParts,
            rootChildren = updatedRootChildren,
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
        if (parent != null) {
            require(parent != boneId.raw) { "Bone cannot parent itself: ${boneId.raw}" }
            val boneById = model.bones.associateBy { it.id.raw }
            val deformerById = model.deformers.associateBy { it.id.raw }
            var cur: String? = parent
            val visited = HashSet<String>()
            while (cur != null && visited.add(cur)) {
                require(cur != boneId.raw) { "Bone parenting cycle detected involving ${boneId.raw} and $parent" }
                cur = boneById[cur]?.parent ?: deformerById[cur]?.parent?.raw
            }
        }
        val prior = model.bones.firstOrNull { it.id == boneId }
        val hasPartIdField = "part_id" in command
        val partId = if (hasPartIdField) {
            command["part_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.let(::PartId)
        } else {
            prior?.partId
        }
        val restX = command["rest_x"]?.jsonPrimitive?.float ?: 0f
        val restY = command["rest_y"]?.jsonPrimitive?.float ?: 0f
        val restAngle = command["rest_angle"]?.jsonPrimitive?.float ?: 0f
        val length = command["length"]?.jsonPrimitive?.float ?: 0f
        val hasParamField = "parameter_id" in command
        val paramRaw = command["parameter_id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
        val rawMinAngle = command["min_angle"]?.jsonPrimitive?.float ?: -45f
        val rawMaxAngle = command["max_angle"]?.jsonPrimitive?.float ?: 45f
        val minAngle = minOf(rawMinAngle, rawMaxAngle)
        val maxAngle = maxOf(rawMinAngle, rawMaxAngle)
        val direction = command["direction"]?.jsonPrimitive?.float ?: 1f

        var updated = model
        val grid = when {
            paramRaw != null -> {
                val paramId = ParameterId(paramRaw)
                val existingParam = updated.parameters.firstOrNull { it.id == paramId }
                if (existingParam == null) {
                    val defaultAngle = 0f.coerceIn(minAngle, maxAngle)
                    updated = updated.withParameterCreated(paramId, name, ParameterKind.NORMAL)
                        .withParameterRange(paramId, minAngle, defaultAngle, maxAngle)
                    val keys = floatArrayOf(minAngle, defaultAngle, maxAngle).distinct().sorted().toFloatArray()
                    KeyformGrid(
                        listOf(KeyformAxis(paramId, keys)),
                        keys.indices.map { i -> KeyformCell(intArrayOf(i), RotationPivotForm(restX, restY, keys[i] * direction, 1f)) },
                    )
                } else {
                    val pMin = minOf(existingParam.min, existingParam.max)
                    val pMax = maxOf(existingParam.min, existingParam.max)
                    val pDef = existingParam.default.coerceIn(pMin, pMax)
                    val keys = floatArrayOf(pMin, pDef, pMax).distinct().sorted().toFloatArray()
                    val defAngle = 0f.coerceIn(minAngle, maxAngle)
                    val angleForKey: (Float) -> Float = { k ->
                        when {
                            keys.size <= 1 -> defAngle
                            k <= pMin -> minAngle
                            k >= pMax -> maxAngle
                            k == pDef -> defAngle
                            k < pDef && pDef > pMin -> minAngle + ((k - pMin) / (pDef - pMin)) * (defAngle - minAngle)
                            pMax > pDef -> defAngle + ((k - pDef) / (pMax - pDef)) * (maxAngle - defAngle)
                            else -> defAngle
                        } * direction
                    }
                    KeyformGrid(
                        listOf(KeyformAxis(paramId, keys)),
                        keys.indices.map { i -> KeyformCell(intArrayOf(i), RotationPivotForm(restX, restY, angleForKey(keys[i]), 1f)) },
                    )
                }
            }
            !hasParamField && prior?.geometryGrid != null -> prior.geometryGrid
            else -> KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(restX, restY, 0f, 1f))))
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
            blendShapes = prior?.blendShapes ?: emptyList(),
            flipX = prior?.flipX ?: false,
            flipY = prior?.flipY ?: false,
            isSelectable = prior?.isSelectable ?: true,
            isVisible = prior?.isVisible ?: true,
            isEnabled = prior?.isEnabled ?: true,
        )
        return updated.copy(bones = updated.bones.filterNot { it.id == boneId } + bone)
    }

    private fun applyBoneDelete(model: PuppetModel, command: JsonObject): PuppetModel {
        val boneId = BoneId(command.getValue("id").jsonPrimitive.content)
        val deletedBone = model.bones.firstOrNull { it.id == boneId }
        val remainingBones = model.bones.filterNot { it.id == boneId }
        val remainingBoneIds = remainingBones.mapTo(HashSet()) { it.id.raw }
        val deformerIds = model.deformers.mapTo(HashSet()) { it.id.raw }
        val boneParentRaw = deletedBone?.parent?.takeIf {
            it != boneId.raw && (it in remainingBoneIds || it in deformerIds)
        }
        val reparentDeformer = deletedBone?.parent?.takeIf {
            it != boneId.raw && it in deformerIds
        }?.let(::DeformerId)
        val deletedAsDeformerId = DeformerId(boneId.raw)
        val boneCollidesWithDeformer = boneId.raw in deformerIds

        val updatedBones = remainingBones.map { b ->
            if (b.parent == boneId.raw) b.copy(parent = boneParentRaw?.takeIf { it != b.id.raw }) else b
        }
        val updatedDeformers = if (boneCollidesWithDeformer) {
            model.deformers
        } else {
            model.deformers.map { deformer ->
                if (deformer.parent != deletedAsDeformerId) deformer else {
                    val nextParent = reparentDeformer?.takeIf { it != deformer.id }
                    when (deformer) {
                        is Deformer.Warp -> deformer.copy(parent = nextParent)
                        is Deformer.Rotation -> deformer.copy(parent = nextParent)
                    }
                }
            }
        }
        val updatedDrawables = model.drawables.map { d ->
            val nextParent = if (!boneCollidesWithDeformer && d.parentDeformerId == deletedAsDeformerId) {
                reparentDeformer
            } else {
                d.parentDeformerId
            }
            val filtered = d.influences.filterNot {
                it.source == InfluenceSource.Bone(boneId) ||
                    (!boneCollidesWithDeformer && it.source == InfluenceSource.DeformerChain(deletedAsDeformerId))
            }
            if (nextParent == d.parentDeformerId && filtered.size == d.influences.size) {
                d
            } else {
                d.copy(parentDeformerId = nextParent, influences = filtered)
            }
        }
        return model.copy(
            bones = updatedBones,
            deformers = updatedDeformers,
            drawables = updatedDrawables,
        )
    }

    /**
     * Losslessly lifts a legacy cross-mesh [glue] into independent per-mesh [DeformInfluence] bindings
     * on [glue.meshA] and [glue.meshB] (zero cross-mesh vertex reads).
     */
    fun liftLegacyGlue(model: PuppetModel, glue: Glue): PuppetModel =
        io.github.psd2live.rig.eval.SeamInfluenceLifter.lift(model, listOf(glue), clearGlues = false)

    /**
     * Lifts every remaining legacy [Glue] in [model] into independent per-mesh [DeformInfluence]
     * records via exact symbolic linear expansion and clears [PuppetModel.glues] so downstream
     * evaluation and export operate purely on native per-mesh influences.
     */
    fun liftAllLegacyGlues(model: PuppetModel): PuppetModel =
        io.github.psd2live.rig.eval.SeamInfluenceLifter.liftAll(model)
}
