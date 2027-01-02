/** Read-only workspace inspection queries for objects, layers, project state, and sidecars. */
package io.github.psd2live.application

import io.github.psd2live.core.interior.issue
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.project.WorkspaceKeyformTargetRef
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.partByDrawable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Compose discovery and detail from an already detached query capture. */
fun WorkspaceQueries.inspect(a: JsonObject): JsonObject {
    val queries = this
    val snapshot = queries.snapshot()
    val state = snapshot.state
    val target = a.optString("target")
    val scope = if (target != null) "object" else a.optString("scope") ?: "project"
    return buildJsonObject {
        put("scope", scope)
        put("state", state); put("project_id", snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull)
        snapshot.historyHeadNodeId?.let { put("history_node_id", it) }
        if (target != null) {
            val ref = inspectionTarget(target)
            val obj = queries.getObject(ref)
            put("target", target); put("name", obj.name)
            obj.parentId?.let { put("parent", it) }
            put("visible", obj.visible)
            queries.currentPuppet()?.let { puppet -> staticFields(puppet, ref)?.let { (part, fields) ->
                part?.let { put("part", it) }
                put("static", fields)
            } }
            obj.geometry?.let { geometry ->
                put("forms", geometry.keyformCount)
                putJsonObject("axes") { geometry.axes.forEach { axis -> put(axis.parameterId, JsonArray(axis.keys.map(::JsonPrimitive))) } }
            }
            putJsonArray("channels") { obj.channels.forEach { channel -> add(buildJsonObject {
                put("channel", channel.channel); put("value", channel.staticValue)
                if (channel.axes.isNotEmpty()) putJsonObject("axes") { channel.axes.forEach { axis -> put(axis.parameterId, JsonArray(axis.keys.map(::JsonPrimitive))) } }
            }) } }
            if (ref.kind == "mesh") {
                val puppet = queries.currentPuppet()
                val drawable = puppet?.drawables?.firstOrNull { it.id.raw == ref.id }
                drawable?.mesh?.let { mesh ->
                    val outlineEdges = MeshTopology.edgeUses(mesh.indices).count { it.value.size == 1 }
                    val p = mesh.positions
                    val bounds = if (p.size >= 2) {
                        var minX = Float.POSITIVE_INFINITY
                        var minY = Float.POSITIVE_INFINITY
                        var maxX = Float.NEGATIVE_INFINITY
                        var maxY = Float.NEGATIVE_INFINITY
                        for (i in p.indices step 2) {
                            val x = p[i]; val y = p[i + 1]
                            if (x < minX) minX = x; if (x > maxX) maxX = x
                            if (y < minY) minY = y; if (y > maxY) maxY = y
                        }
                        listOf(minX, minY, maxX, maxY)
                    } else {
                        listOf(0f, 0f, 0f, 0f)
                    }
                    val model = queries.hitAreaModel()
                    val layerId = model?.rig?.layerIdByDrawableId?.get(ref.id)
                    val sourceLayer = layerId?.let { id -> model.analysis.layers.firstOrNull { it.source.id.raw == id }?.source }
                    val texelDensity = sourceLayer?.let { WorkspaceViewRenderer.texelsPerUnit(it) }?.takeIf { it.isFinite() }
                    val overflow = if (model != null) {
                        val alphaThreshold = if (layerId != null && model.config.alphaCoverageFor(layerId)) 0
                        else layerId?.let { model.config.alphaThresholdFor(it) } ?: 10
                        AssetPaintEngine.detectDrawableOverflow(
                            drawable = drawable,
                            rig = model.rig,
                            source = model.analysis.source,
                            assets = queries.layoutState()?.assets ?: AssetPool(),
                            atlas = model.atlas,
                            alphaThreshold = alphaThreshold,
                        )
                    } else null
                    putJsonObject("mesh_stats") {
                        put("vertices", mesh.vertexCount)
                        put("triangles", mesh.triangleCount)
                        put("outline_edges", outlineEdges)
                        putJsonArray("bounds") { bounds.forEach { add(JsonPrimitive(it)) } }
                        texelDensity?.let { put("texel_density", it) }
                        overflow?.let { ov ->
                            put("overflow_pixels", ov.overflowPixelCount)
                            putJsonArray("overflow_bounds") {
                                add(JsonPrimitive(ov.canvasLeft))
                                add(JsonPrimitive(ov.canvasTop))
                                add(JsonPrimitive(ov.canvasRight))
                                add(JsonPrimitive(ov.canvasBottom))
                            }
                        }
                    }
                }
                val paths = puppet?.deformPaths?.filter { it.drawableId.raw == ref.id }.orEmpty()
                if (paths.isNotEmpty()) {
                    putJsonArray("paths") {
                        paths.forEach { p ->
                            add(buildJsonObject {
                                put("id", p.id); put("level", p.editLevel); put("width", p.width)
                                put("hardness", p.hardness); put("closed", p.closed); put("pointCount", p.points.size)
                            })
                        }
                    }
                }
                val influences = drawable?.influences.orEmpty()
                if (influences.isNotEmpty()) {
                    putJsonArray("influences") {
                        influences.forEach { infl ->
                            add(buildJsonObject {
                                infl.id?.let { put("id", it) }
                                when (val src = infl.source) {
                                    is InfluenceSource.Bone -> {
                                        put("source_kind", "bone")
                                        put("source_id", src.boneId.raw)
                                    }
                                    is InfluenceSource.DeformerChain -> {
                                        put("source_kind", "deformer_chain")
                                        src.deformerId?.let { put("source_id", it.raw) }
                                    }
                                }
                                put("blend_mode", infl.blendMode.name.lowercase())
                                put("intensity", infl.intensity)
                                put("weighted_vertices", infl.weights.count { kotlin.math.abs(it) > 1e-5f })
                                put("intensity_channels", infl.intensityChannels.size)
                                infl.groupId?.let { put("group_id", it) }
                            })
                        }
                    }
                }
                val slices = puppet?.surfaceSlices?.filter { it.meshId.raw == ref.id }.orEmpty()
                if (slices.isNotEmpty()) {
                    putJsonArray("surface_slices") {
                        slices.forEach { slice ->
                            add(buildJsonObject {
                                put("id", slice.id.raw)
                                put("name", slice.name)
                                put("triangles", slice.indices.size / 3)
                                put("draw_order", slice.drawOrder)
                                put("opacity", slice.opacity)
                                put("visible", slice.isVisible)
                            })
                        }
                    }
                }
            }
            // A short ownership chain explains inherited motion without returning ancestor geometry.
            val objects = queries.listRigObjectSummaries().associateBy { it.getValue("id").jsonPrimitive.content }
            var parent = obj.parentId
            val seen = mutableSetOf<String>()
            putJsonArray("inherited") {
                while (parent != null) {
                    val parentId = parent
                    if (!seen.add(parentId)) break
                    val summary = objects[parentId] ?: break
                    val kind = summary.getValue("kind").jsonPrimitive.content
                    val ancestor = queries.getObject(WorkspaceKeyformTargetRef(kind, parentId))
                    add(buildJsonObject {
                        put("target", "$kind:$parent"); put("name", ancestor.name)
                        putJsonArray("parameters") { ancestor.geometry?.axes.orEmpty().forEach { add(JsonPrimitive(it.parameterId)) } }
                    })
                    parent = ancestor.parentId
                }
            }
        } else when (scope) {
            "project" -> {
                put("loaded", snapshot.loaded); put("busy", snapshot.busy)
                putJsonArray("canvas") { snapshot.canvasWidth?.let { add(JsonPrimitive(it)) }; snapshot.canvasHeight?.let { add(JsonPrimitive(it)) } }
                snapshot.selectedLayerId?.let { put("selection", it) }
                put("layers", snapshot.layers.count { !it.deleted }); put("parameters", snapshot.parameters.size)
                snapshot.persistenceError?.let { put("persistenceError", it) }
                if (snapshot.loaded) putJsonObject("quality") {
                    put("overrides", io.github.psd2live.core.quality.GeneratedOverrideQuality.report(queries.generatedOverrideIssues(), queries.supersededEntryNotes(), queries.seeThroughNotes()))
                    put("regeneration", io.github.psd2live.core.quality.RegenerationQuality.report(queries.regenerationIssues(), queries.staleRegenerations()))
                    put("skeleton", io.github.psd2live.core.quality.SkeletonBindingQuality.report(queries.skeletonBindingIssues()))
                }
            }
            "physics" -> { put("fps", queries.physicsFps()); put("groups", JsonArray(queries.listPhysics().map { it.toJson() })) }
            "swings" -> put("swings", JsonArray(queries.listSwings().map { it.toJson() }))
            "interiors" -> put("effects", JsonArray(queries.listInteriorEffects().map { effect ->
                JsonObject(effect.configuration() + ("issue" to (queries.currentPuppet()?.let(effect::issue)?.let(::JsonPrimitive) ?: JsonNull)))
            }))
            "simulations" -> {
                val puppet = queries.currentPuppet()
                val drawables = puppet?.drawables.orEmpty().associateBy { it.id.raw }
                // The bake's arrays stay out; its summary and whether it is stale are what a caller acts on.
                put("simulations", JsonArray(queries.listSimulations().map { sim -> JsonObject(sim.copy(bake = null).toJson() - "bake" + buildJsonObject {
                    if (puppet != null && sim.kind == io.github.psd2live.algorithms.simulation.SimKind.CLOTH) {
                        putJsonObject("texture_direction_topology") {
                            for (id in sim.targets) drawables[id]?.mesh?.let { mesh ->
                                put(id, io.github.psd2live.core.sim.SimTextureDirections.topology(io.github.psd2live.rig.model.RigIrMapper.drawableMeshToIr(mesh)))
                            }
                        }
                    }
                    sim.bake?.let { bake ->
                        put("bake", bake.summary())
                        if (puppet != null) put("bake_stale", queries.simulationBakeStale(sim))
                    }
                }) }))
                // Glue keys are what glue_roles take.
                put("glues", JsonArray(queries.currentPuppet()?.glues.orEmpty().map { glue -> buildJsonObject {
                    put("key", io.github.psd2live.algorithms.simulation.glueKey(io.github.psd2live.rig.model.RigIrMapper.glueToIr(glue))); put("pairs", glue.pairs.size)
                } }))
            }
            "settings" -> put("settings", queries.projectSettings())
            // put returns the key's previous value (null), so the absent case cannot hang off the last put with ?:.
            "generation" -> when (val layout = queries.layoutState()) {
                null -> put("generated", false)
                else -> {
                    val generation = layout.layout.generation
                    put("generated", generation.generated)
                    // Reference layers never wait for a generation: in the model once generated, quads before.
                    val references = layout.layout.referenceLayerIds
                    putJsonArray("pending_layers") { (layout.pendingLayerIds - references).sorted().forEach { add(JsonPrimitive(it)) } }
                    putJsonArray("pending_classifications") { generation.pendingClassifications.toSortedMap().forEach { (id, value) -> addJsonObject {
                        put("layer_id", id); put("role", value.tag.name.lowercase()); put("side", value.side.name.lowercase())
                        put("type", value.type.name.lowercase()); put("parameter", value.parameter); put("switch_id", value.switchId)
                    } } }
                    putJsonArray("refreshable") { generation.refreshLayerIds.sorted().forEach { add(JsonPrimitive(it)) } }
                    // Every reference layer, whether in the model yet (generated) or waiting as a quad.
                    putJsonArray("reference_layers") { references.sorted().forEach { add(JsonPrimitive(it)) } }
                }
            }
            "preview" -> put("preview", queries.previewSession())
            "surfaces" -> put("surfaces", WorkspaceRuntimeExtensionEdits.listSurfacesJson(queries.runtimeExtensions(), queries.hitAreaModel()))
            "touch_policies" -> put("policies", WorkspaceRuntimeExtensionEdits.listTouchPoliciesJson(queries.runtimeExtensions(), queries.hitAreaModel()))
            "colliders" -> {
                val ext = queries.runtimeExtensions()
                val model = queries.hitAreaModel()
                put("colliders", WorkspaceRuntimeExtensionEdits.listCollidersJson(ext, model))
                put("mesh_colliders", WorkspaceRuntimeExtensionEdits.listMeshCollidersJson(ext, model))
            }
            "logic_graph" -> put("logic_graph", WorkspaceRuntimeExtensionEdits.logicGraphJson(queries.runtimeExtensions().logicGraph))
            else -> {
                val parentFilter = a.optString("parent")?.trim()?.takeIf { it.isNotEmpty() }
                val roleFilter = a.optString("role")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                val normalizedParent = parentFilter?.substringAfter(':')
                val parentIsRoot = parentFilter.equals("root", ignoreCase = true) || parentFilter.equals("none", ignoreCase = true)
                val items = when (scope) {
                    "objects" -> {
                        val layerRoles = snapshot.layers.filterNot { it.deleted }.associate { it.id to it.semanticTag.lowercase() }
                        queries.listRigObjectSummaries().map { row ->
                            JsonObject(row - "id" - "kind" + ("target" to JsonPrimitive("${row.reqString("kind")}:${row.reqString("id")}")))
                        }.filter { row ->
                            val parentId = row.optString("parentId")
                            val layerId = row.optString("layerId")
                            val matchesParent = when {
                                parentFilter == null -> true
                                parentIsRoot -> parentId == null
                                else -> parentId == parentFilter || parentId == normalizedParent
                            }
                            val matchesRole = roleFilter == null || (layerId != null && layerRoles[layerId] == roleFilter)
                            matchesParent && matchesRole
                        }
                    }
                    "layers" -> {
                        val model = queries.hitAreaModel()
                        val deformerParentByLayer = model?.rig?.puppet?.drawables.orEmpty().mapNotNull { drawable ->
                            val layerId = model?.rig?.ownLayerIdByDrawableId?.get(drawable.id.raw)
                                ?: model?.rig?.layerIdByDrawableId?.get(drawable.id.raw)
                                ?: return@mapNotNull null
                            layerId to drawable.parentDeformerId?.raw
                        }.toMap()
                        val withoutSource = model?.canvasLayersWithoutSource().orEmpty().mapTo(HashSet()) { it.id }
                        snapshot.layers.filterNot { it.deleted }.filter { layer ->
                            val matchesRole = roleFilter == null || layer.semanticTag.lowercase() == roleFilter
                            val deformerParent = deformerParentByLayer[layer.id]
                            val matchesParent = when {
                                parentFilter == null -> true
                                parentIsRoot -> layer.groupPath.isBlank() && deformerParent == null
                                else -> layer.groupPath.equals(parentFilter, ignoreCase = true) ||
                                    layer.groupPath.split('/').any { it.equals(parentFilter, ignoreCase = true) } ||
                                    deformerParent == parentFilter ||
                                    deformerParent == normalizedParent
                            }
                            matchesRole && matchesParent
                        }.map { layer -> buildJsonObject {
                            put("id", layer.id); put("name", layer.sourceName); put("visible", layer.visible)
                            put("role", layer.semanticTag); put("side", layer.side)
                            put("type", layer.classificationType); put("parameter", layer.parameterBinding)
                            put("switch_id", layer.switchId)
                            putJsonArray("tags") { layer.tags.forEach { add(JsonPrimitive(it)) } }
                            if (layer.pending) put("pending", true)
                            layer.materialId?.let { put("material_id", it) }
                            if (layer.id !in withoutSource) put("mesh", queries.layerMeshSettings(layer.id))
                            putJsonArray("bounds") { listOf(layer.opaqueBounds.left, layer.opaqueBounds.top, layer.opaqueBounds.right, layer.opaqueBounds.bottom).forEach { add(JsonPrimitive(it)) } }
                        } }
                    }
                    "parameters" -> snapshot.parameters.map { p -> buildJsonObject { put("id", p.id); put("name", p.name); put("min", p.min); put("max", p.max); put("default", p.default); put("repeat", p.repeat) } }
                    "paths" -> queries.currentPuppet()?.deformPaths.orEmpty().map { p -> buildJsonObject {
                        put("id", p.id); put("target", "mesh:${p.drawableId.raw}"); put("level", p.editLevel)
                        put("width", p.width); put("hardness", p.hardness); put("closed", p.closed); put("pointCount", p.points.size)
                    } }
                    "vertex_groups" -> queries.currentPuppet()?.vertexGroups.orEmpty().map { g -> buildJsonObject {
                        put("target", "mesh:${g.drawableId.raw}"); put("name", g.name); put("kind", g.kind.jsonName)
                        put("vertices", g.weights.size); put("weighted", g.weights.count { it > 0f })
                        put("max", g.weights.maxOrNull() ?: 0f)
                    } }
                    "modifiers" -> if (!snapshot.loaded) emptyList() else {
                        queries.modifierStack()["entries"]?.jsonArray.orEmpty().map { raw ->
                            val entry = raw.jsonObject
                            buildJsonObject {
                                put("id", entry.reqString("id"))
                                put("type", entry.optString("type") ?: "unknown")
                                entry.optString("name")?.let { put("name", it) }
                                put("enabled", entry.optBool("enabled", default = true))
                                put("applied", entry.optBool("applied"))
                                entry.optString("status")?.let { put("status", it) }
                                entry.optString("group")?.let { put("group", it) }
                            }
                        }
                    }
                    "motions" -> queries.motionClips().map { clip -> buildJsonObject {
                        put("id", clip.id); put("name", clip.name)
                        clip.builtin?.let { put("builtin", it) }
                        put("duration", clip.duration); put("fps", clip.fps); put("loop", clip.loop)
                        put("enabled", clip.enabled); put("curves", clip.curves.size); put("events", clip.events.size)
                    } }
                    "expressions" -> if (!snapshot.loaded) emptyList() else {
                        queries.modelSidecars().expressions.map { expr -> buildJsonObject {
                            put("id", expr.id); put("name", expr.name)
                            put("fade_in", expr.fadeIn); put("fade_out", expr.fadeOut)
                            put("entries", expr.entries.size)
                        } }
                    }
                    "materials" -> queries.layoutState()?.let { layout ->
                        layout.assets.assets.map { item -> buildJsonObject {
                            put("id", item.id.raw); put("name", item.name)
                            item.folderId?.let { put("folder_id", it) }
                            put("kind", item.kind.name.lowercase())
                            put("origin", item.origin.name.lowercase())
                            put("read_only", item.isReadOnly)
                            put("width", item.width); put("height", item.height)
                            put("references", WorkspaceMaterialQueries.referenceCount(layout, item.id))
                            putJsonArray("tags") { item.tags.sorted().forEach { add(JsonPrimitive(it)) } }
                            if (item.defaultReference) put("reference", true)
                        } }
                    }.orEmpty()
                    else -> error("Unknown inspect scope")
                }.filter { a.optString("query")?.let { query -> it.toString().contains(query, ignoreCase = true) } ?: true }
                val offset = a.optInt("offset") ?: 0; val limit = a.optInt("limit") ?: 24
                require(offset >= 0 && limit >= 1)
                put("items", JsonArray(items.drop(offset).take(limit)))
                put("total", items.size)
                if (offset.toLong() + limit < items.size) put("next", offset + limit)
            }
        }
    }
}

/**
 * An object's organizational part and the fields rig_edit_structure (action static) writes, read back as it
 * takes them. These are the values at rest; a keyed channel also lists its axes under channels.
 */
private fun staticFields(puppet: PuppetModel, ref: WorkspaceKeyformTargetRef): Pair<String?, JsonObject>? {
    fun color(value: ColorRgb) = JsonArray(listOf(value.red, value.green, value.blue).map(::JsonPrimitive))
    return when (ref.kind) {
        "mesh" -> puppet.drawables.firstOrNull { it.id.raw == ref.id }?.let { d ->
            puppet.partByDrawable()[d.id]?.raw to buildJsonObject {
                put("opacity", d.opacity); put("draw_order", d.drawOrder)
                put("multiply_color", color(d.multiplyColor)); put("screen_color", color(d.screenColor))
                put("blend_mode", d.blendMode.name); put("masked_by", JsonArray(d.maskedBy.map { JsonPrimitive(it.raw) }))
                put("invert_mask", d.invertMask); put("culling", d.culling)
                put("selectable", d.isSelectable); put("user_data", d.userData)
            }
        }
        "warp", "rotation" -> puppet.deformers.firstOrNull { it.id.raw == ref.id }?.let { deformer ->
            deformer.partId?.raw to buildJsonObject {
                when (deformer) {
                    is Deformer.Warp -> {
                        put("opacity", deformer.opacity)
                        put("multiply_color", color(deformer.multiplyColor)); put("screen_color", color(deformer.screenColor))
                        put("quad", deformer.isQuadTransform)
                    }
                    is Deformer.Rotation -> {
                        put("opacity", deformer.opacity)
                        put("multiply_color", color(deformer.multiplyColor)); put("screen_color", color(deformer.screenColor))
                    }
                }
                put("selectable", deformer.isSelectable)
            }
        }
        "part" -> puppet.parts.firstOrNull { it.id.raw == ref.id }?.let { part ->
            puppet.parts.firstOrNull { OrgChild.Part(part.id) in it.children }?.id?.raw to
                buildJsonObject { put("selectable", part.isSelectable) }
        }
        else -> null
    }
}

private fun inspectionTarget(value: String): WorkspaceKeyformTargetRef {
    val pair = value.split(':', limit = 2)
    require(pair.size == 2 && pair[0] in setOf("mesh", "warp", "rotation", "part", "glue") && pair[1].isNotBlank()) {
        "Use kind:id from inspect"
    }
    return WorkspaceKeyformTargetRef(pair[0], pair[1])
}
