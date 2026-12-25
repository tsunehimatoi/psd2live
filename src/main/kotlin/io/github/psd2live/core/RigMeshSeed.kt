package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.art.LayerBounds
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.drawableSpaceMappingRig
import io.github.psd2live.rig.model.*

/** A generated layer's existing rest mesh. Semantic generation fits bindings to it instead of tracing pixels again. */
internal object RigMeshSeed {
    const val OP = "rig_mesh_seed"

    /** Ownership survives an explicit geometry refresh; an old creation record must never take the layer back. */
    fun adopted(overlay: RigEditOverlay): Map<String, String> = overlay.authoringJournal.mapNotNull { record ->
        if (record["op"]?.jsonPrimitive?.contentOrNull != OP) null else (record["mesh"] as? JsonObject)?.let {
            it.getValue("layer_id").jsonPrimitive.content to it.getValue("id").jsonPrimitive.content
        }
    }.toMap()

    /** A newly adopted authored mesh has a plain-mesh baseline, so semantic generation can add bindings to it. */
    fun previous(model: PuppetModel, overlay: RigEditOverlay): PuppetModel {
        val seeds = layers(overlay).values.filter { seed -> model.drawables.none { it.id == seed.drawableId } }
        if (seeds.isEmpty()) return model
        val added = seeds.mapNotNull { seed ->
            val tile = model.atlas.tiles.firstOrNull { it.source?.layerKey == seed.layerId } ?: return@mapNotNull null
            val shell = Drawable(seed.drawableId, seed.name, null, BlendMode.Normal, emptyList(), null, null,
                atlasTileId = tile.id, texturePage = tile.placement?.pageIndex ?: -1)
            shell.copy(mesh = DrawableMesh(seed.positions, RasterMeshJournal.TextureCoordinates(model, shell).toUvs(seed.canvasUvs), seed.triangles))
        }
        return model.copy(drawables = model.drawables + added,
            rootChildren = model.rootChildren + added.map { OrgChild.Drawable(it.id) }).withDerivedRenderRoot()
    }

    private val decodedPrimitiveStripes = Array(16) { io.github.psd2live.util.IdentityWeakCache<JsonObject, ResolvedPart>() }
    private val overlayLayerStripes = Array(16) { io.github.psd2live.util.IdentityWeakCache<RigEditOverlay, Map<String, ResolvedPart>>() }

    private fun decodeSeed(primitive: JsonObject): ResolvedPart {
        val stripe = decodedPrimitiveStripes[System.identityHashCode(primitive) and 15]
        return stripe.getOrPut(primitive) { ArtPrimitiveV2.decodePrimitive(primitive, 0) }
    }

    private fun rememberSeed(primitive: JsonObject, part: ResolvedPart): JsonObject {
        decodedPrimitiveStripes[System.identityHashCode(primitive) and 15].put(primitive, part)
        return primitive
    }

    internal fun canRememberSeed(
        drawableId: String,
        layerId: String,
        sourceId: String,
        bounds: LayerBounds,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        positions: FloatArray,
        canvasUvs: FloatArray,
        triangles: IntArray,
    ): Boolean {
        if (drawableId.isBlank() || layerId.isBlank() || sourceId.isBlank()) return false
        val sb0 = bounds.left.toFloat()
        val sb1 = bounds.top.toFloat()
        val sb2 = (bounds.left + bounds.width).toFloat()
        val sb3 = (bounds.top + bounds.height).toFloat()
        if (!sb0.isFinite() || !sb1.isFinite() || !sb2.isFinite() || !sb3.isFinite()) return false
        if (sb2 <= sb0 || sb3 <= sb1) return false
        val minInt = Int.MIN_VALUE.toDouble()
        val maxInt = Int.MAX_VALUE.toDouble()
        if (sb0.toDouble() !in minInt..maxInt || sb1.toDouble() !in minInt..maxInt ||
            sb2.toDouble() !in minInt..maxInt || sb3.toDouble() !in minInt..maxInt) return false
        val left = kotlin.math.floor(sb0).toInt()
        val top = kotlin.math.floor(sb1).toInt()
        val width = kotlin.math.ceil(sb2).toLong() - left
        val height = kotlin.math.ceil(sb3).toLong() - top
        if (width !in 1L..16_777_216L || height !in 1L..16_777_216L || width * height > 16_777_216L) return false
        if (left != bounds.left || top != bounds.top || width.toInt() != bounds.width || height.toInt() != bounds.height) return false
        if (!minX.isFinite() || !minY.isFinite() || !maxX.isFinite() || !maxY.isFinite() ||
            maxX < minX || maxY < minY) return false
        return runCatching {
            RasterMeshJournal.validateMesh(DrawableMesh(positions, canvasUvs, triangles))
        }.isSuccess
    }

    fun layers(overlay: RigEditOverlay): Map<String, ResolvedPart> {
        if (overlay.meshSeeds.isEmpty() && overlay.authoringJournal.isEmpty()) return emptyMap()
        val stripe = overlayLayerStripes[System.identityHashCode(overlay) and 15]
        return stripe.getOrPut(overlay) {
            if (overlay.meshSeeds.isEmpty() && overlay.authoringJournal.none { it["op"]?.jsonPrimitive?.contentOrNull == OP }) {
                return@getOrPut emptyMap()
            }
            buildMap(overlay.meshSeeds.size) {
                for ((layerId, primitive) in overlay.meshSeeds) {
                    put(layerId, decodeSeed(primitive))
                }
                for (record in overlay.authoringJournal) {
                    if (record["op"]?.jsonPrimitive?.contentOrNull != OP) continue
                    val mesh = record.getValue("mesh")
                    if (mesh == JsonNull) remove(record.getValue("layer_id").jsonPrimitive.content)
                    else decodeSeed(mesh.jsonObject).let { put(it.layerId, it) }
                }
            }
        }
    }

    /** Neutral canvas-space solidified meshes (`fixed_topology = false`) for [layers] (or all opaque source layers). */
    fun captureNeutral(
        model: RigPreviewModel,
        config: PipelineConfig = model.config,
        cache: PreviewMeshCache? = null,
        layers: Set<String>? = null,
    ): Map<String, JsonObject> {
        val base = model.baseRig
        val drawableByLayer = LinkedHashMap<String, String>()
        val sourceIdByLayer = LinkedHashMap<String, String>()
        for (rig in listOf(base, model.rig)) {
            val tileSourceById = HashMap<AtlasTileId, String>(rig.puppet.atlas.tiles.size * 2)
            for (tile in rig.puppet.atlas.tiles) {
                tile.source?.sourceId?.raw?.let { tileSourceById.putIfAbsent(tile.id, it) }
            }
            for (drawable in rig.puppet.drawables) {
                val layerId = rig.ownLayerIdByDrawableId[drawable.id.raw]
                    ?: rig.layerIdByDrawableId[drawable.id.raw]
                    ?: continue
                if (layerId !in drawableByLayer) drawableByLayer[layerId] = drawable.id.raw
                if (layerId !in sourceIdByLayer) {
                    drawable.atlasTileId?.let { tileSourceById[it] }?.let { sourceIdByLayer[layerId] = it }
                }
            }
        }
        val analysis = model.modifierAuthorAnalysis ?: model.analysis
        val unitScale = MeshResolution.unitScale(config, analysis.source)
        val unitFrame = Bounds(0f, 0f, 1f, 1f)
        val effectiveCache = cache
            ?: model.modifierBuildOwner?.meshCacheOrNull()
            ?: PreviewMeshCache(maxOf(1024, analysis.layers.size + 64))
        val targetLayers = analysis.layers.filter { layer ->
            val layerId = layer.source.id.raw
            layer.source !is MouthLipLayer &&
                !MouthLipLayer.isLipId(layerId) &&
                (layers == null || layerId in layers) &&
                layer.opaquePixels > 0 &&
                layerId in drawableByLayer
        }
        if (targetLayers.size >= 2) {
            effectiveCache.prefetch(targetLayers.mapNotNull { layer ->
                if (layer.semantic.tag in setOf(SemanticTag.TOOTH_T, SemanticTag.TOOTH_B)) null
                else MeshResolution.input(layer.source, config.meshTrace, unitScale, config.alphaCoverageFor(layer.source.id.raw)) to
                    RigSourceMeasurements.meshSettings(layer, config).first
            }, config.alphaThreshold)
        }
        fun floats(values: FloatArray) = JsonArray(List(values.size) { JsonPrimitive(values[it]) })
        return buildMap(targetLayers.size) {
            for (layer in targetLayers) {
                val layerId = layer.source.id.raw
                val drawableId = drawableByLayer[layerId] ?: continue
                val sourceId = sourceIdByLayer[layerId] ?: layerId
                val built = RigBuilder.buildGridMesh(
                    layer, unitFrame, headSpace = null, config = config,
                    meshCache = effectiveCache, unitScale = unitScale, useSeed = false,
                )
                val canvas = built.rigPositions
                val bounds = layer.source.bounds
                val canvasUvs = FloatArray(built.mesh.uvs.size) { index ->
                    built.mesh.uvs[index] + if (index % 2 == 0) bounds.left else bounds.top
                }
                val triangles = built.mesh.indices
                if (canvas.isEmpty() || triangles.isEmpty()) continue
                var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
                for (i in canvas.indices step 2) {
                    val x = canvas[i]; val y = canvas[i + 1]
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                }
                val semantic = layer.semantic
                val classification = LayerClassificationOverride(
                    semantic.type, semantic.tag, semantic.side, semantic.parameter, semantic.switchId,
                )
                val json = buildJsonObject {
                    put("id", drawableId); put("layer_id", layerId); put("source_id", sourceId); put("name", layer.source.name)
                    put("parent", JsonNull)
                    put("source_bounds", floats(floatArrayOf(bounds.left.toFloat(), bounds.top.toFloat(),
                        (bounds.left + bounds.width).toFloat(), (bounds.top + bounds.height).toFloat())))
                    put("neutral_bounds", floats(floatArrayOf(minX, minY, maxX, maxY)))
                    put("classification", ArtPrimitiveV2.encodeClassification(classification))
                    putJsonObject("mesh") {
                        put("canvas_positions", floats(canvas)); put("canvas_uvs", floats(canvasUvs))
                        put("triangles", JsonArray(List(triangles.size) { JsonPrimitive(triangles[it]) }))
                    }
                    put("fixed_topology", false); put("frozen_axes", JsonArray(emptyList())); put("authored", JsonObject(emptyMap()))
                }
                val entry = if (canRememberSeed(drawableId, layerId, sourceId, bounds, minX, minY, maxX, maxY, canvas, canvasUvs, triangles)) {
                    val resolved = ResolvedPart(
                        recordIndex = 0,
                        drawableId = DrawableId(drawableId),
                        layerId = layerId,
                        sourceId = sourceId,
                        name = layer.source.name,
                        parent = null,
                        positions = canvas,
                        triangles = triangles,
                        canvasUvs = canvasUvs,
                        classification = classification,
                        frozenAxes = emptySet(),
                        fixedTopology = false,
                        sourceBounds = bounds,
                        neutralBounds = Bounds(minX, minY, maxX, maxY),
                        canvasPositions = true,
                    )
                    rememberSeed(json, resolved)
                } else {
                    json
                }
                put(layerId, entry)
            }
        }.toSortedMap()
    }

    /**
     * Stable `layerId -> drawableId` pins combining [existing] pins, solidified [seeds], and single-mesh layers of [model].
     * Existing pins take precedence so tag edits, layer reorders, and sibling deletions never renumber any generated mesh.
     */
    fun pinnedDrawableIds(
        model: RigPreviewModel,
        existing: Map<String, String> = model.config.rigEdits.splitDrawableIds,
        seeds: Map<String, JsonObject> = model.config.rigEdits.meshSeeds,
        validLayerIds: Set<String>? = null,
    ): Map<String, String> {
        fun allowed(layerId: String): Boolean =
            !MouthLipLayer.isLipId(layerId) &&
                (validLayerIds == null || layerId in validLayerIds || validLayerIds.any { layerId.startsWith("$it:") })

        val merged = LinkedHashMap<String, String>()
        for ((layerId, seed) in seeds) {
            if (!allowed(layerId)) continue
            seed["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { merged[layerId] = it }
        }
        val owned = model.stableLayerIdByDrawableId.entries.groupBy({ it.value }, { it.key })
        for ((layerId, meshes) in owned) {
            if (meshes.size == 1 && allowed(layerId) && layerId !in merged) {
                merged[layerId] = meshes.single()
            }
        }
        for ((layerId, drawableId) in existing) {
            if (allowed(layerId) && drawableId.isNotBlank()) {
                merged[layerId] = drawableId
            }
        }
        return merged.toSortedMap()
    }

    /** Effective recipe config for solidifying base meshes: enables `fittedLid` density when fitted bindings are active. */
    fun seedRecipeConfig(config: PipelineConfig, stack: io.github.psd2live.core.modifier.RigModifierStack?): PipelineConfig {
        if (stack == null) return config
        val instances = stack.instances.filter { it.enabled }
        val applied = stack.appliedCapabilities
        val eyeFitted = instances.any {
            it.type == "eye/fitted" || (it.type == "eye" && (it.config["mode"]?.jsonPrimitive?.contentOrNull ?: "fitted") != "legacy")
        } || applied.any { it.type == "eye/fitted" }
        val browFitted = instances.any {
            it.type == "brow/fitted" || (it.type == "brow" && (it.config["mode"]?.jsonPrimitive?.contentOrNull ?: "fitted") != "legacy")
        } || applied.any { it.type == "brow/fitted" }
        val mouthFitted = instances.any {
            it.type == "mouth/fitted" || (it.type == "mouth" && (it.config["mode"]?.jsonPrimitive?.contentOrNull ?: "fitted") != "legacy")
        } || applied.any { it.type == "mouth/fitted" }
        val bases = LinkedHashMap(config.recipe.bases)
        if (eyeFitted) bases["eye"] = BaseChoice(RigModules.EYE_FITTED.id)
        if (browFitted) bases["brow"] = BaseChoice(RigModules.BROW_FITTED.id)
        if (mouthFitted) bases["mouth"] = BaseChoice(RigModules.MOUTH_FITTED.id)
        return config.copy(recipe = config.recipe.copy(modern = config.recipe.modern || eyeFitted || browFitted || mouthFitted, bases = bases))
    }

    /** Layer tags whose default mesh density increases under fitted eye/brow/mouth bindings. */
    fun fittedLidTags(config: PipelineConfig): Set<SemanticTag> = buildSet {
        if (config.recipe.base("eye") === RigModules.EYE_FITTED) {
            add(SemanticTag.EYELASH); add(SemanticTag.EYEWHITE); add(SemanticTag.EYE_CLOSE)
        }
        if (config.recipe.base("brow") === RigModules.BROW_FITTED) add(SemanticTag.EYEBROW)
        if (config.recipe.base("mouth") === RigModules.MOUTH_FITTED) {
            add(SemanticTag.MOUTH); add(SemanticTag.MOUTH_OPEN); add(SemanticTag.MOUTH_CLOSE)
            add(SemanticTag.TONGUE); add(SemanticTag.TOOTH_T); add(SemanticTag.TOOTH_B)
        }
    }

    fun refresh(layers: Set<String>): List<JsonObject> = layers.sorted().map { layer ->
        buildJsonObject { put("op", OP); put("layer_id", layer); put("mesh", JsonNull) }
    }

    fun capture(model: RigPreviewModel, layers: Set<String>): List<JsonObject> {
        val base = model.baseRig
        val missing = layers - base.layerIdByDrawableId.values.toSet()
        val rigs = listOf(base) + if (missing.isEmpty()) emptyList() else listOf(model.authored.rig)
        val captured = HashSet<String>()
        return rigs.flatMap { rig -> rig.puppet.drawables.mapNotNull { drawable ->
            val layer = rig.layerIdByDrawableId[drawable.id.raw]?.takeIf { it in layers } ?: return@mapNotNull null
            if (!captured.add(layer)) return@mapNotNull null
            val mesh = drawable.mesh ?: return@mapNotNull null
            val texture = RasterMeshJournal.TextureCoordinates(rig.puppet, drawable)
            val world = requireNotNull(drawableSpaceMappingRig(rig.puppet, emptyMap(), drawable.id)).localToWorld(mesh.positions)
            val canvas = FloatArray(world.size) { if (it % 2 == 0) world[it] else -world[it] }
            val semantic = model.analysis.layers.single { it.source.id.raw == layer }.semantic
            fun floats(values: FloatArray) = JsonArray(values.map(::JsonPrimitive))
            val bounds = texture.layer
            val primitive = buildJsonObject {
                put("id", drawable.id.raw); put("layer_id", layer); put("source_id", texture.sourceId.raw); put("name", drawable.name)
                put("parent", JsonNull)
                put("source_bounds", floats(floatArrayOf(bounds.left.toFloat(), bounds.top.toFloat(),
                    (bounds.left + bounds.width).toFloat(), (bounds.top + bounds.height).toFloat())))
                put("neutral_bounds", floats(floatArrayOf(canvas.indices.step(2).minOf { canvas[it] }, canvas.indices.step(2).minOf { canvas[it + 1] },
                    canvas.indices.step(2).maxOf { canvas[it] }, canvas.indices.step(2).maxOf { canvas[it + 1] })))
                put("classification", ArtPrimitiveV2.encodeClassification(LayerClassificationOverride(semantic.type, semantic.tag, semantic.side,
                    semantic.parameter, semantic.switchId)))
                putJsonObject("mesh") {
                    put("canvas_positions", floats(canvas)); put("canvas_uvs", floats(texture.toCanvas(mesh.uvs)))
                    put("triangles", JsonArray(mesh.indices.map(::JsonPrimitive)))
                }
                put("fixed_topology", true); put("frozen_axes", JsonArray(emptyList())); put("authored", JsonObject(emptyMap()))
            }
            buildJsonObject { put("op", OP); put("mesh", primitive) }
        } }
    }
}
