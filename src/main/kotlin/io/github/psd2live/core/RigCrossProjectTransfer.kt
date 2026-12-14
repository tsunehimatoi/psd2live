package io.github.psd2live.core

import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Portable cross-project Rig object serialization and deterministic replayable import.
 *
 * - **Extract**: captures selected Parts, Deformers (Warp/Rotation), ArtMeshes (with full geometry/channel
 *   keyforms, paths, and PNG raster blobs), Glues, and referenced Parameters into a self-contained manifest.
 * - **Compile**: resolves target parameter matches automatically (exact ID, then exact name; missing parameters
 *   are created via `structure`), assigns collision-free deterministic IDs, creates derived source layers for
 *   ArtMesh rasters, and emits standard replayable `authoringJournal` commands (`structure`, `object_import_deformer`,
 *   `canvas_mesh_create`).
 */
internal object RigCrossProjectTransfer {
    const val OP_IMPORT_DEFORMER = "object_import_deformer"
    private const val FORMAT_VERSION = 1

    data class SourceRasterInput(
        val raster: LayerRaster,
        val bounds: LayerBounds,
        val name: String,
    )

    data class ExtractedPackage(
        val manifest: JsonObject,
        val rasters: Map<String, ByteArray>,
    )

    data class PreparedLayer(
        val layerId: String,
        val name: String,
        val raster: LayerRaster,
        val bounds: LayerBounds,
    )

    data class CompiledPaste(
        val newLayers: List<PreparedLayer>,
        val journalCommands: List<JsonObject>,
        val pastedCount: Int,
        val createdParameterCount: Int,
        val idMap: Map<String, String>,
    )

    /** Extracts [targets] (`kind:id`) and their descendants from [rig] into a portable manifest + PNG rasters. */
    fun extract(
        rig: BuiltRig,
        sourceRastersByLayerId: Map<String, SourceRasterInput>,
        targets: List<String>,
    ): ExtractedPackage {
        val model = rig.puppet
        val wanted = LinkedHashSet<Pair<String, String>>()
        for (target in targets) {
            val kind = target.substringBefore(':', "")
            val id = target.substringAfter(':', "")
            if (kind !in RigObjectPaste.KINDS || id.isEmpty()) continue
            if (exists(model, kind, id)) wanted += kind to id
        }
        require(wanted.isNotEmpty()) { "No valid objects selected to copy" }

        val copiedParts = LinkedHashSet<String>()
        fun addPart(id: String) {
            if (!copiedParts.add(id)) return
            val part = model.partById[PartId(id)] ?: return
            for (child in part.children) when (child) {
                is OrgChild.Part -> addPart(child.id.raw)
                is OrgChild.Drawable -> wanted += "mesh" to child.id.raw
            }
        }
        for ((kind, id) in wanted.toList()) if (kind == "part") addPart(id)
        for (deformer in model.deformers) {
            if (deformer.partId?.raw in copiedParts) wanted += kindOf(deformer) to deformer.id.raw
        }

        val copiedDeformers = LinkedHashSet<String>()
        fun addDeformer(id: String) {
            if (!copiedDeformers.add(id)) return
            for (child in model.deformers) if (child.parent?.raw == id) addDeformer(child.id.raw)
        }
        for ((kind, id) in wanted.toList()) if (kind == "warp" || kind == "rotation") addDeformer(id)

        val copiedMeshes = LinkedHashSet<String>()
        for ((kind, id) in wanted) if (kind == "mesh") copiedMeshes += id
        for (drawable in model.drawables) {
            if (drawable.parentDeformerId?.raw in copiedDeformers) copiedMeshes += drawable.id.raw
        }

        val copiedParamIds = LinkedHashSet<String>()
        for ((kind, id) in wanted) if (kind == "parameter") copiedParamIds += id

        val partsInOrder = model.parts.filter { it.id.raw in copiedParts }
        val deformersInOrder = topologicalDeformers(model.deformers.filter { it.id.raw in copiedDeformers })
        val drawablesInOrder = model.drawables.filter { it.id.raw in copiedMeshes }

        // Collect every parameter referenced by any copied deformer or drawable.
        for (deformer in deformersInOrder) {
            when (deformer) {
                is Deformer.Warp -> deformer.geometryGrid?.axes?.forEach { copiedParamIds += it.parameterId.raw }
                is Deformer.Rotation -> deformer.geometryGrid?.axes?.forEach { copiedParamIds += it.parameterId.raw }
            }
            deformer.channelGrids.gridsByChannel.values.forEach { grid ->
                grid.axes.forEach { copiedParamIds += it.parameterId.raw }
            }
        }
        for (drawable in drawablesInOrder) {
            drawable.geometryGrid?.axes?.forEach { copiedParamIds += it.parameterId.raw }
            drawable.channelGrids.gridsByChannel.values.forEach { grid ->
                grid.axes.forEach { copiedParamIds += it.parameterId.raw }
            }
        }

        val parametersInOrder = model.parameters.filter { it.id.raw in copiedParamIds }
        val rasters = LinkedHashMap<String, ByteArray>()
        val encodedMeshes = ArrayList<JsonObject>()

        for (drawable in drawablesInOrder) {
            val layerId = rig.layerIdByDrawableId[drawable.id.raw] ?: continue
            val rasterInput = sourceRastersByLayerId[layerId] ?: continue
            val meshCmd = runCatching { RasterMeshCreation.encode(rig, drawable.id) }.getOrNull() ?: continue
            val rasterKey = "raster_${drawable.id.raw}"
            rasters[rasterKey] = encodePng(rasterInput.raster)
            encodedMeshes += buildJsonObject {
                put("id", drawable.id.raw)
                put("raster_key", rasterKey)
                put("layer_name", rasterInput.name)
                putJsonArray("raster_bounds") {
                    add(rasterInput.bounds.left); add(rasterInput.bounds.top)
                    add(rasterInput.bounds.width); add(rasterInput.bounds.height)
                }
                put("command", meshCmd)
            }
        }

        val partParentById = HashMap<String, String>()
        for (part in model.parts) {
            for (child in part.children) {
                if (child is OrgChild.Part) partParentById[child.id.raw] = part.id.raw
            }
        }

        val manifest = buildJsonObject {
            put("version", FORMAT_VERSION)
            putJsonArray("parameters") {
                for (p in parametersInOrder) add(encodeParameter(p))
            }
            putJsonArray("parts") {
                for (part in partsInOrder) {
                    add(buildJsonObject {
                        put("id", part.id.raw)
                        put("name", part.name)
                        partParentById[part.id.raw]?.takeIf { it in copiedParts }?.let { put("parent", it) }
                    })
                }
            }
            putJsonArray("deformers") {
                for (deformer in deformersInOrder) add(encodeDeformer(deformer))
            }
            putJsonArray("meshes") {
                for (m in encodedMeshes) add(m)
            }
        }
        return ExtractedPackage(manifest, rasters)
    }

    /**
     * Compiles [manifest] + [rasters] into deterministic new source layers + replayable journal commands
     * for [targetModel].
     */
    fun compilePaste(
        targetModel: RigPreviewModel,
        existingLayerIds: Set<String>,
        manifest: JsonObject,
        rasters: Map<String, ByteArray>,
        targetParent: String? = null,
        sourceIdRaw: String = PuppetSourceAtlas.SOURCE_ID_RAW,
    ): CompiledPaste {
        val authored = targetModel.authored.rig.puppet
        val shown = targetModel.rig.puppet
        val takenByNs = HashMap<String, MutableSet<String>>()
        fun taken(ns: String) = takenByNs.getOrPut(ns) {
            (RigIdConversion.ids(authored, ns) + RigIdConversion.ids(shown, ns)).toMutableSet()
        }
        fun allocId(ns: String, preferred: String): String {
            val clean = if (RigIdConversion.ID_PATTERN.matches(preferred)) preferred else "Obj_${preferred.filter { it.isLetterOrDigit() || it == '_' }.ifEmpty { "copy" }}"
            val set = taken(ns)
            val chosen = if (clean !in set) clean else StableIds.fresh("${clean}_copy") { it in set }
            set += chosen
            return chosen
        }

        val journalCommands = ArrayList<JsonObject>()
        val idMap = LinkedHashMap<String, String>()

        // 1. Parameters: match by exact ID, then exact name (case-sensitive, then case-insensitive); create if missing.
        val paramRemap = LinkedHashMap<String, String>()
        val targetParams = authored.parameters
        val createdParamEdits = ArrayList<JsonObject>()
        for (el in manifest["parameters"]?.jsonArray.orEmpty()) {
            val p = el.jsonObject
            val srcId = p.getValue("id").jsonPrimitive.content
            val srcName = p["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val match = targetParams.firstOrNull { it.id.raw == srcId }
                ?: targetParams.firstOrNull { srcName.isNotBlank() && it.name == srcName }
                ?: targetParams.singleOrNull { srcName.isNotBlank() && it.name.equals(srcName, ignoreCase = true) }
            if (match != null) {
                paramRemap[srcId] = match.id.raw
            } else {
                val newId = allocId("parameter", srcId)
                paramRemap[srcId] = newId
                idMap["parameter:$srcId"] = newId
                createdParamEdits += buildJsonObject {
                    put("action", "create")
                    put("kind", "parameter")
                    put("id", newId)
                    put("name", srcName.ifBlank { newId })
                    put("min", p.getValue("min"))
                    put("max", p.getValue("max"))
                    put("default", p.getValue("default"))
                    put("parameter_kind", p["kind"] ?: JsonPrimitive(io.github.psd2live.document.ParameterKind.NORMAL.name))
                    put("repeat", p["repeat"] ?: JsonPrimitive(false))
                }
            }
        }
        if (createdParamEdits.isNotEmpty()) {
            journalCommands += buildJsonObject {
                put("op", "structure")
                put("edits", JsonArray(createdParamEdits))
            }
        }

        // 2. Parts: allocate IDs and emit structure creates.
        val partRemap = LinkedHashMap<String, String>()
        val partEdits = ArrayList<JsonObject>()
        for (el in manifest["parts"]?.jsonArray.orEmpty()) {
            val part = el.jsonObject
            val srcId = part.getValue("id").jsonPrimitive.content
            val newId = allocId("part", srcId)
            partRemap[srcId] = newId
            idMap["part:$srcId"] = newId
            val mappedParent = part["parent"]?.jsonPrimitive?.contentOrNull?.let(partRemap::get)
            partEdits += buildJsonObject {
                put("action", "create")
                put("kind", "part")
                put("id", newId)
                put("name", part["name"]?.jsonPrimitive?.contentOrNull ?: newId)
                mappedParent?.let { put("parent_id", it) }
            }
        }
        if (partEdits.isNotEmpty()) {
            journalCommands += buildJsonObject {
                put("op", "structure")
                put("edits", JsonArray(partEdits))
            }
        }

        val resolvedTargetParent = targetParent?.substringAfter(':', "")?.takeIf {
            it.isNotEmpty() && authored.deformers.any { d -> d.id.raw == it }
        }

        // 3. Deformers: allocate IDs first so internal parent references remap cleanly.
        val deformerEntries = manifest["deformers"]?.jsonArray.orEmpty().map { it.jsonObject }
        val deformerRemap = LinkedHashMap<String, String>()
        for (d in deformerEntries) {
            val srcId = d.getValue("id").jsonPrimitive.content
            val kind = d.getValue("kind").jsonPrimitive.content
            val newId = allocId("deformer", srcId)
            deformerRemap[srcId] = newId
            idMap["$kind:$srcId"] = newId
        }
        for (d in deformerEntries) {
            val srcId = d.getValue("id").jsonPrimitive.content
            val newId = deformerRemap.getValue(srcId)
            val srcParent = d["parent"]?.jsonPrimitive?.contentOrNull
            val newParent = srcParent?.let(deformerRemap::get) ?: resolvedTargetParent
            val newPart = d["part"]?.jsonPrimitive?.contentOrNull?.let(partRemap::get)
            journalCommands += remapDeformerCommand(d, newId, newParent, newPart, paramRemap)
        }

        // 4. Meshes: allocate IDs, decode PNG rasters into derived layers, and emit canvas_mesh_create commands.
        val meshEntries = manifest["meshes"]?.jsonArray.orEmpty().map { it.jsonObject }
        val meshRemap = LinkedHashMap<String, String>()
        for (m in meshEntries) {
            val srcId = m.getValue("id").jsonPrimitive.content
            val newId = allocId("mesh", srcId)
            meshRemap[srcId] = newId
            idMap["mesh:$srcId"] = newId
        }
        val takenLayers = existingLayerIds.toMutableSet()
        val takenPaths = (authored.deformPaths + shown.deformPaths).mapTo(HashSet()) { it.id }
        val newLayers = ArrayList<PreparedLayer>()

        for (m in meshEntries) {
            val srcId = m.getValue("id").jsonPrimitive.content
            val newId = meshRemap.getValue(srcId)
            val rasterKey = m.getValue("raster_key").jsonPrimitive.content
            val pngBytes = rasters[rasterKey] ?: continue
            val raster = decodePng(pngBytes)
            val rb = m.getValue("raster_bounds").jsonArray.map { it.jsonPrimitive.int }
            val bounds = LayerBounds(rb[0], rb[1], rb[2], rb[3])
            val layerName = m["layer_name"]?.jsonPrimitive?.contentOrNull ?: newId
            val newLayerId = StableIds.fresh("paste_$newId") { it in takenLayers }.also { takenLayers += it }
            newLayers += PreparedLayer(newLayerId, layerName, raster, bounds)

            val rawCmd = m.getValue("command").jsonObject
            val srcParent = rawCmd["parent"]?.jsonPrimitive?.contentOrNull
            val newParent = srcParent?.let(deformerRemap::get) ?: resolvedTargetParent
            val newPart = rawCmd["part"]?.jsonPrimitive?.contentOrNull?.let(partRemap::get)
            val newParts = rawCmd["parts"]?.jsonArray.orEmpty().mapNotNull { partEl ->
                val pObj = partEl.jsonObject
                val mapped = partRemap[pObj.getValue("id").jsonPrimitive.content] ?: return@mapNotNull null
                buildJsonObject { put("id", mapped); put("name", pObj.getValue("name")) }
            }
            val newMasks = rawCmd["masks"]?.jsonArray.orEmpty().mapNotNull { maskEl ->
                meshRemap[maskEl.jsonPrimitive.content]?.let(::JsonPrimitive)
            }
            val newPaths = rawCmd["paths"]?.jsonArray.orEmpty().map { pathEl ->
                val pObj = pathEl.jsonObject
                val oldPathId = pObj.getValue("id").jsonPrimitive.content
                val freshPathId = StableIds.fresh("${oldPathId}_copy") { it in takenPaths }.also { takenPaths += it }
                JsonObject(pObj + mapOf("id" to JsonPrimitive(freshPathId), "drawable" to JsonPrimitive(newId)))
            }
            val remappedParams = rawCmd["parameters"]?.jsonArray.orEmpty().map { pEl ->
                val pObj = pEl.jsonObject
                val oldPid = pObj.getValue("id").jsonPrimitive.content
                JsonObject(pObj + ("id" to JsonPrimitive(paramRemap[oldPid] ?: oldPid)))
            }
            val remappedGeom = rawCmd["geometry"]?.takeIf { it != JsonNull }?.jsonObject?.let { remapGridJson(it, paramRemap) } ?: JsonNull
            val remappedChannels = buildJsonObject {
                rawCmd["channels"]?.jsonObject?.forEach { (ch, gridEl) ->
                    put(ch, remapGridJson(gridEl.jsonObject, paramRemap))
                }
            }
            val meshCmd = buildJsonObject {
                rawCmd.forEach { (k, v) -> put(k, v) }
                put("op", RasterMeshCreation.OP)
                put("id", newId)
                put("layer_id", newLayerId)
                put("source_id", sourceIdRaw)
                put("source", newLayerId)
                put("parent", newParent?.let(::JsonPrimitive) ?: JsonNull)
                put("part", newPart?.let(::JsonPrimitive) ?: JsonNull)
                put("parts", JsonArray(newParts))
                put("masks", JsonArray(newMasks))
                put("paths", JsonArray(newPaths))
                put("parameters", JsonArray(remappedParams))
                put("geometry", remappedGeom)
                put("channels", remappedChannels)
            }
            journalCommands += meshCmd
        }

        val pastedCount = partEdits.size + deformerEntries.size + newLayers.size + createdParamEdits.size
        require(pastedCount > 0) { "Clipboard package contains nothing that can be pasted" }
        return CompiledPaste(
            newLayers = newLayers,
            journalCommands = journalCommands,
            pastedCount = deformerEntries.size + newLayers.size + partEdits.size.takeIf { deformerEntries.isEmpty() && newLayers.isEmpty() } .let { it ?: 0 }.let {
                if (it == 0 && deformerEntries.isEmpty() && newLayers.isEmpty()) createdParamEdits.size else it
            },
            createdParameterCount = createdParamEdits.size,
            idMap = idMap,
        )
    }

    /** Replays an `object_import_deformer` journal command deterministically on [input]. */
    fun replayDeformer(input: PuppetModel, command: JsonObject): PuppetModel {
        val kind = command.getValue("kind").jsonPrimitive.content
        val id = DeformerId(command.getValue("id").jsonPrimitive.content)
        require(input.deformers.none { it.id == id }) { "Imported deformer ID already exists: ${id.raw}" }
        val name = command.getValue("name").jsonPrimitive.content
        val parent = command["parent"]?.jsonPrimitive?.contentOrNull?.let(::DeformerId)
        require(parent == null || input.deformers.any { it.id == parent }) { "Imported deformer parent is missing: ${parent?.raw}" }
        val partId = command["part"]?.jsonPrimitive?.contentOrNull?.let(::PartId)
        require(partId == null || input.parts.any { it.id == partId }) { "Imported deformer part is missing: ${partId?.raw}" }
        val opacity = command["opacity"]?.jsonPrimitive?.floatOrNull ?: 1f
        val multiply = command["multiply"]?.let(::decodeColor) ?: ColorRgb.MultiplyIdentity
        val screen = command["screen"]?.let(::decodeColor) ?: ColorRgb.ScreenIdentity
        val isSelectable = command["selectable"]?.jsonPrimitive?.booleanOrNull ?: true
        val isVisible = command["visible"]?.jsonPrimitive?.booleanOrNull ?: true
        val isEnabled = command["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val channels = decodeChannels(command["channels"]?.jsonObject ?: JsonObject(emptyMap()), input)

        val deformer: Deformer = when (kind) {
            "warp" -> {
                val rows = command.getValue("rows").jsonPrimitive.int
                val cols = command.getValue("columns").jsonPrimitive.int
                val quad = command["quad"]?.jsonPrimitive?.booleanOrNull ?: false
                val geometry = command["geometry"]?.takeIf { it != JsonNull }?.jsonObject?.let { gridObj ->
                    decodeGrid(gridObj, input) { value ->
                        WarpLatticeForm(value.jsonArray.map { it.jsonPrimitive.float }.toFloatArray())
                    }
                }
                Deformer.Warp(
                    id = id,
                    name = name,
                    parent = parent,
                    partId = partId,
                    rows = rows,
                    columns = cols,
                    isQuadTransform = quad,
                    geometryGrid = geometry,
                    channelGrids = channels,
                    opacity = opacity,
                    multiplyColor = multiply,
                    screenColor = screen,
                    isSelectable = isSelectable,
                    isVisible = isVisible,
                    isEnabled = isEnabled,
                )
            }
            "rotation" -> {
                val baseAngle = command["base_angle"]?.jsonPrimitive?.floatOrNull ?: 0f
                val flipX = command["flip_x"]?.jsonPrimitive?.booleanOrNull ?: false
                val flipY = command["flip_y"]?.jsonPrimitive?.booleanOrNull ?: false
                val handleLength = command["handle_length"]?.jsonPrimitive?.floatOrNull
                val geometry = command["geometry"]?.takeIf { it != JsonNull }?.jsonObject?.let { gridObj ->
                    decodeGrid(gridObj, input) { value ->
                        val o = value.jsonObject
                        RotationPivotForm(
                            originX = o.getValue("originX").jsonPrimitive.float,
                            originY = o.getValue("originY").jsonPrimitive.float,
                            angle = o.getValue("angle").jsonPrimitive.float,
                            scale = o.getValue("scale").jsonPrimitive.float,
                        )
                    }
                }
                Deformer.Rotation(
                    id = id,
                    name = name,
                    parent = parent,
                    partId = partId,
                    baseAngle = baseAngle,
                    geometryGrid = geometry,
                    channelGrids = channels,
                    opacity = opacity,
                    multiplyColor = multiply,
                    screenColor = screen,
                    flipX = flipX,
                    flipY = flipY,
                    isSelectable = isSelectable,
                    isVisible = isVisible,
                    isEnabled = isEnabled,
                    handleLength = handleLength,
                )
            }
            else -> throw IllegalArgumentException("Unsupported deformer kind: $kind")
        }
        return input.copy(deformers = input.deformers + deformer).withDerivedRenderRoot()
    }

    private fun encodeParameter(p: Parameter): JsonObject = buildJsonObject {
        put("id", p.id.raw)
        put("name", p.name)
        put("min", p.min)
        put("max", p.max)
        put("default", p.default)
        put("kind", p.kind.name)
        put("repeat", p.repeat)
    }

    private fun encodeDeformer(d: Deformer): JsonObject = buildJsonObject {
        put("op", OP_IMPORT_DEFORMER)
        put("kind", kindOf(d))
        put("id", d.id.raw)
        put("name", d.name)
        put("parent", d.parent?.raw?.let(::JsonPrimitive) ?: JsonNull)
        put("part", d.partId?.raw?.let(::JsonPrimitive) ?: JsonNull)
        put("opacity", d.opacity)
        put("multiply", encodeColor(d.multiplyColor))
        put("screen", encodeColor(d.screenColor))
        put("selectable", d.isSelectable)
        put("visible", d.isVisible)
        put("enabled", d.isEnabled)
        put("channels", encodeChannels(d.channelGrids))
        when (d) {
            is Deformer.Warp -> {
                put("rows", d.rows)
                put("columns", d.columns)
                put("quad", d.isQuadTransform)
                put("geometry", d.geometryGrid?.let { grid -> encodeGrid(grid) { floats(it.controlPoints) } } ?: JsonNull)
            }
            is Deformer.Rotation -> {
                put("base_angle", d.baseAngle)
                put("flip_x", d.flipX)
                put("flip_y", d.flipY)
                d.handleLength?.let { put("handle_length", it) }
                put("geometry", d.geometryGrid?.let { grid ->
                    encodeGrid(grid) { form ->
                        buildJsonObject {
                            put("originX", form.originX)
                            put("originY", form.originY)
                            put("angle", form.angle)
                            put("scale", form.scale)
                        }
                    }
                } ?: JsonNull)
            }
        }
    }

    private fun remapDeformerCommand(
        source: JsonObject,
        newId: String,
        newParent: String?,
        newPart: String?,
        paramRemap: Map<String, String>,
    ): JsonObject = buildJsonObject {
        source.forEach { (k, v) -> put(k, v) }
        put("op", OP_IMPORT_DEFORMER)
        put("id", newId)
        put("parent", newParent?.let(::JsonPrimitive) ?: JsonNull)
        put("part", newPart?.let(::JsonPrimitive) ?: JsonNull)
        put("geometry", source["geometry"]?.takeIf { it != JsonNull }?.jsonObject?.let { remapGridJson(it, paramRemap) } ?: JsonNull)
        put("channels", buildJsonObject {
            source["channels"]?.jsonObject?.forEach { (ch, gridEl) ->
                put(ch, remapGridJson(gridEl.jsonObject, paramRemap))
            }
        })
    }

    private fun remapGridJson(grid: JsonObject, paramRemap: Map<String, String>): JsonObject = buildJsonObject {
        putJsonArray("axes") {
            for (axisEl in grid.getValue("axes").jsonArray) {
                val a = axisEl.jsonObject
                val oldParam = a.getValue("parameter").jsonPrimitive.content
                add(JsonObject(a + ("parameter" to JsonPrimitive(paramRemap[oldParam] ?: oldParam))))
            }
        }
        put("cells", grid.getValue("cells"))
    }

    private fun <T> encodeGrid(grid: KeyformGrid<T>, encodeValue: (T) -> JsonElement): JsonObject = buildJsonObject {
        putJsonArray("axes") {
            for (axis in grid.axes) add(buildJsonObject {
                put("parameter", axis.parameterId.raw)
                put("keys", floats(axis.keys))
            })
        }
        putJsonArray("cells") {
            for (cell in grid.cells) add(buildJsonObject {
                put("coordinate", JsonArray(cell.coordinate.map(::JsonPrimitive)))
                put("value", encodeValue(cell.form))
            })
        }
    }

    private fun <T> decodeGrid(data: JsonObject, model: PuppetModel, decodeValue: (JsonElement) -> T): KeyformGrid<T> {
        val axes = data.getValue("axes").jsonArray.map { axisEl ->
            val a = axisEl.jsonObject
            val pid = ParameterId(a.getValue("parameter").jsonPrimitive.content)
            require(model.parameters.any { it.id == pid }) { "Unknown parameter in imported grid: ${pid.raw}" }
            KeyformAxis(pid, a.getValue("keys").jsonArray.map { it.jsonPrimitive.float }.toFloatArray())
        }
        val cells = data.getValue("cells").jsonArray.map { cellEl ->
            val c = cellEl.jsonObject
            KeyformCell(c.getValue("coordinate").jsonArray.map { it.jsonPrimitive.int }.toIntArray(), decodeValue(c.getValue("value")))
        }
        return KeyformGrid(axes, cells)
    }

    private fun encodeChannels(grids: ChannelGrids): JsonObject = buildJsonObject {
        grids.gridsByChannel.forEach { (channel, track) ->
            put(channel.name, encodeGrid(track) { value ->
                when (value) {
                    is ChannelValue.Scalar -> JsonPrimitive(value.value)
                    is ChannelValue.Color -> encodeColor(value.color)
                    is ChannelValue.Flag -> JsonPrimitive(value.flag)
                }
            })
        }
    }

    private fun decodeChannels(data: JsonObject, model: PuppetModel): ChannelGrids {
        if (data.isEmpty()) return ChannelGrids.Empty
        val map = data.map { (name, gridEl) ->
            val channel = FormChannel.valueOf(name)
            channel to decodeGrid(gridEl.jsonObject, model) { value ->
                when (channel.valueKind) {
                    ChannelValueKind.SCALAR -> ChannelValue.Scalar(value.jsonPrimitive.float)
                    ChannelValueKind.COLOR -> ChannelValue.Color(decodeColor(value))
                    ChannelValueKind.FLAG -> ChannelValue.Flag(value.jsonPrimitive.boolean)
                }
            }
        }.toMap()
        return ChannelGrids(map)
    }

    private fun encodeColor(c: ColorRgb) = floats(floatArrayOf(c.red, c.green, c.blue))
    private fun decodeColor(el: JsonElement): ColorRgb {
        val arr = el.jsonArray.map { it.jsonPrimitive.float }
        return ColorRgb(arr[0], arr[1], arr[2])
    }
    private fun floats(values: FloatArray) = JsonArray(values.map(::JsonPrimitive))

    private fun exists(model: PuppetModel, kind: String, id: String): Boolean = when (kind) {
        "mesh" -> model.drawables.any { it.id.raw == id }
        "warp" -> model.deformers.any { it is Deformer.Warp && it.id.raw == id }
        "rotation" -> model.deformers.any { it is Deformer.Rotation && it.id.raw == id }
        "part" -> model.parts.any { it.id.raw == id }
        "parameter" -> model.parameters.any { it.id.raw == id }
        else -> false
    }

    private fun kindOf(d: Deformer): String = if (d is Deformer.Warp) "warp" else "rotation"

    private fun topologicalDeformers(deformers: List<Deformer>): List<Deformer> {
        val byId = deformers.associateBy { it.id.raw }
        val result = ArrayList<Deformer>(deformers.size)
        val visited = HashSet<String>()
        fun visit(d: Deformer) {
            if (!visited.add(d.id.raw)) return
            d.parent?.raw?.let(byId::get)?.let(::visit)
            result += d
        }
        deformers.forEach(::visit)
        return result
    }

    internal fun encodePng(raster: LayerRaster): ByteArray {
        val img = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
        val rgba = raster.rgba
        val argb = IntArray(raster.width * raster.height)
        for (i in argb.indices) {
            val base = i * 4
            val r = rgba[base].toInt() and 0xFF
            val g = rgba[base + 1].toInt() and 0xFF
            val b = rgba[base + 2].toInt() and 0xFF
            val a = rgba[base + 3].toInt() and 0xFF
            argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        img.setRGB(0, 0, raster.width, raster.height, argb, 0, raster.width)
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    internal fun decodePng(bytes: ByteArray): LayerRaster {
        val img = requireNotNull(ImageIO.read(ByteArrayInputStream(bytes))) { "Invalid clipboard raster PNG" }
        val w = img.width
        val h = img.height
        val argb = IntArray(w * h)
        img.getRGB(0, 0, w, h, argb, 0, w)
        val rgba = ByteArray(w * h * 4)
        for (i in argb.indices) {
            val px = argb[i]
            val base = i * 4
            rgba[base] = ((px ushr 16) and 0xFF).toByte()
            rgba[base + 1] = ((px ushr 8) and 0xFF).toByte()
            rgba[base + 2] = (px and 0xFF).toByte()
            rgba[base + 3] = ((px ushr 24) and 0xFF).toByte()
        }
        return LayerRaster(w, h, rgba)
    }
}
