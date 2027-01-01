/**
 * Compiles and applies canvas glue edits and vertex-group or bone weight painting strokes.
 */
package io.github.psd2live.application

import io.github.psd2live.core.CanvasBrushFalloff
import io.github.psd2live.core.CanvasBrushPoint
import io.github.psd2live.core.CanvasBrushShape
import io.github.psd2live.core.CanvasBrushTip
import io.github.psd2live.core.CanvasWeightAuthoring
import io.github.psd2live.core.CanvasWeightStroke
import io.github.psd2live.core.MeshSpatialResampler
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.SkeletonManualWeights
import io.github.psd2live.core.canvasBrushWeights
import io.github.psd2live.core.canvasWeightCheckpoint
import io.github.psd2live.core.modifier.BakedWeightInput
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.VertexGroup
import io.github.psd2live.rig.model.VertexGroupKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Resolve canvas requests against each candidate, then persist materialized replay records. */
object WorkspaceCanvasWeightEdits {
    val supported = setOf("canvas_glue_edit", "vertex_group_paint")

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        val edit = operation.request.optObject("edit")
        if (operation.operation == "vertex_group_paint" && edit?.optString("kind") == "bone") {
            val spec = requireNotNull(document.rigEdits.skeleton) { "Create a skeleton before painting a bone" }
            val bone = requireNotNull(edit.optString("name")) { "Select a bone ID as the group name" }
            require(spec.bone(bone) != null) { "Unknown bone: $bone" }
            val puppet = model.rig.puppet
            val maps = edit.reqStringList("targets").associate { target ->
                val id = mesh(puppet, target)
                require(bone in SkeletonManualWeights.treeIds(spec, id.raw)) { "Bone does not bind mesh ${id.raw}" }
                id to requireNotNull(SkeletonManualWeights.capture(spec, puppet, id.raw))
            }
            val groups = maps.map { (id, map) -> VertexGroup(bone, id, VertexGroupKind.BONE,
                FloatArray(map.weights.size) { map.weights[it][bone] ?: 0f }) }
            require(puppet.vertexGroups.none { it.drawableId in maps && it.name == bone && it.kind != VertexGroupKind.BONE }) {
                "Group name belongs to a different weight kind"
            }
            val projected = puppet.copy(vertexGroups = puppet.vertexGroups.filterNot { it.drawableId in maps && it.name == bone } + groups)
            val writes = commands(projected, operation)
            val updated = writes.fold(spec) { next, command ->
                val record = command.jsonObject
                val id = mesh(puppet, record.reqString("target"))
                val weights = record.reqArray("weights").map { it.jsonPrimitive.float }
                next.withManualWeights(id.raw, SkeletonManualWeights.replaceChannel(next, maps.getValue(id), bone, weights))
            }
            return document.copy(rigEdits = document.rigEdits.copy(skeleton = updated))
        }
        val changes = commands(model.rig.puppet, operation)
        if (operation.operation != "vertex_group_paint" || document.rigEdits.modifierStack == null)
            return WorkspaceDocumentEdits.journal(document, model, changes)
        return recordPaint(document, model, changes, operation.request.optBool("auto_bake"))
    }

    /** An applied modifier can produce both the mesh and its groups. Writing ahead of that
     * modifier invalidates its input contract. Record the paint on its output instead. */
    private fun recordPaint(document: WorkspaceDocument, model: RigPreviewModel, changes: JsonArray, autoBake: Boolean): WorkspaceDocument {
        if (autoBake) WorkspaceMeshPointEdits.recordWeights(document, model, changes, autoBake = true)?.let { return it }
        val writes = io.github.psd2live.core.scene.SceneCommandApplier.compile(model.rig.puppet, changes).second
        if (writes.isEmpty()) return document
        val evaluated = requireNotNull(model.modifierEvaluation)
        var stack = evaluated.stack
        val ordinary = mutableListOf<JsonObject>()
        val pending = stack.pendingWeightEdits.toMutableMap()
        for (command in writes) {
            val mesh = command.getValue("target").jsonPrimitive.content.removePrefix("mesh:")
            val target = ModifierTarget("mesh", mesh)
            // Prefer the last applied stage which sees this target. Even an identity change to
            // its weights before that stage can violate an opaque materialized input contract.
            val name = command.getValue("name").jsonPrimitive.content
            val owner = stack.instances.indices.lastOrNull { index ->
                val instance = stack.instances[index]
                if (evaluated.entries[index].status != ModifierStatus.ACTIVE) return@lastOrNull false
                val applied = stack.appliedNodes[instance.id]
                if (applied != null && (target in instance.targets || applied.reads == null)) return@lastOrNull true
                if (instance.type == "simulation") return@lastOrNull false // automatic groups yield to authored weights
                val before = if (index == 0) evaluated.authored else evaluated.outputs[index - 1]
                val after = evaluated.outputs[index]
                val old = before.meshes.firstOrNull { it.id == mesh }?.geometry
                val new = after.meshes.firstOrNull { it.id == mesh }?.geometry
                old?.indices != new?.indices || old?.uvs != new?.uvs ||
                    before.authoring.vertexGroups.firstOrNull { it.mesh == mesh && it.name == name } !=
                    after.authoring.vertexGroups.firstOrNull { it.mesh == mesh && it.name == name }
            } ?: -1
            if (owner < 0) ordinary += command else {
                val id = stack.instances[owner].id
                stack = stack.withOverrides(id, stack.overrides[id].orEmpty() + command)
            }
            // The simulation fingerprint includes authoring data, including weights on other
            // meshes. Later simulations also read the parameters/physics from earlier ones.
            for (index in owner + 1 until stack.instances.size) {
                val instance = stack.instances[index]
                if (!instance.enabled || instance.type != "simulation" || instance.id in stack.appliedNodes) continue
                if (autoBake) {
                    pending.remove(instance.id)
                    continue
                }
                val saved = pending[instance.id].orEmpty()
                if (saved.any { it.mesh == mesh && it.name == name }) continue
                val input = if (index == 0) evaluated.authored else evaluated.outputs[index - 1]
                val original = requireNotNull(BakedWeightInput.restore(input.authoring.vertexGroups, saved)) {
                    "Simulation weight group order changed; bake again before painting"
                }
                pending[instance.id] = saved + BakedWeightInput.capture(original, mesh, name)
            }
        }
        val edited = if (ordinary.isEmpty()) document else WorkspaceDocumentEdits.journal(document, model, JsonArray(ordinary))
        return edited.copy(rigEdits = edited.rigEdits.copy(modifierStack = stack.copy(pendingWeightEdits = pending).toJson()))
    }

    fun commands(model: PuppetModel, operation: WorkspaceDocumentOperation): JsonArray {
        validateOperationSchema(operation.request, WorkspaceCanvasWeightSchemas.request(operation.operation))
        return when (operation.operation) {
            "canvas_glue_edit" -> JsonArray(listOf(glue(model, operation.request)))
            "vertex_group_paint" -> weights(model, operation.request.getValue("edit").jsonObject)
            else -> error("Unsupported canvas weight operation: ${operation.operation}")
        }
    }

    private fun mesh(model: PuppetModel, raw: String): DrawableId {
        val id = DrawableId(raw.removePrefix("mesh:"))
        require(model.drawables.any { it.id == id && it.mesh != null }) { "Mesh not found: $raw" }
        return id
    }

    private fun pose(model: PuppetModel, request: JsonObject): Map<String, Float> {
        val result = request.optObject("pose").orEmpty().mapValues { it.value.jsonPrimitive.float }
        val parameters = model.parameters.associateBy { it.id.raw }
        require(result.all { (id, value) -> parameters[id]?.let { value.isFinite() && value in it.min..it.max } == true }) {
            "Pose contains an unknown or out-of-range parameter"
        }
        return result
    }

    private fun glue(model: PuppetModel, request: JsonObject): JsonObject {
        val a = mesh(model, request.reqString("mesh_a"))
        val b = mesh(model, request.reqString("mesh_b"))
        require(a != b) { "Glue requires two different meshes" }
        fun hits(field: String, id: DrawableId): Set<Int> {
            val values = request.optArray(field).orEmpty().map { it.jsonPrimitive.int }
            val count = model.drawables.single { it.id == id }.mesh!!.vertexCount
            require(values.all { it in 0 until count }) { "$field contains an invalid vertex index" }
            return values.toSet()
        }
        val hitsA = hits("hits_a", a); val hitsB = hits("hits_b", b)
        val action = request.reqString("action")
        require(action == "remerge" || hitsA.isNotEmpty() || hitsB.isNotEmpty()) { "This glue action needs selected vertices" }
        val requested = request.optString("id")
        require(requested == null || model.glues.none { it.id == requested &&
            !((it.meshA == a && it.meshB == b) || (it.meshA == b && it.meshB == a)) }) {
            "Glue ID belongs to a different mesh pair"
        }
        val id = requested ?: generateSequence(0) { it + 1 }.map { "Glue_${a.raw}_${b.raw}_$it" }
            .first { candidate -> model.glues.none { it.id == candidate } }
        val sortedA = hitsA.sorted()
        val sortedB = hitsB.sorted()
        val meshAPositions = model.drawables.single { it.id == a }.mesh!!.positions
        val meshBPositions = model.drawables.single { it.id == b }.mesh!!.positions
        val anchorsA = MeshSpatialResampler.captureVertexAnchors(sortedA, meshAPositions)
        val anchorsB = MeshSpatialResampler.captureVertexAnchors(sortedB, meshBPositions)
        return buildJsonObject {
            put("op", "canvas_glue_edit"); put("id", id); put("action", action)
            put("mesh_a", a.raw); put("mesh_b", b.raw)
            put("hits_a", JsonArray(sortedA.map(::JsonPrimitive))); put("hits_b", JsonArray(sortedB.map(::JsonPrimitive)))
            if (anchorsA.isNotEmpty()) put(MeshSpatialResampler.HITS_A_ANCHORS_KEY, JsonArray(anchorsA.map(::JsonPrimitive)))
            if (anchorsB.isNotEmpty()) put(MeshSpatialResampler.HITS_B_ANCHORS_KEY, JsonArray(anchorsB.map(::JsonPrimitive)))
            put("distance", request["distance"] ?: JsonPrimitive(40f))
            put("weight_mode", request["weight_mode"] ?: JsonPrimitive("balance"))
            put("delta", request["delta"] ?: JsonPrimitive(0.35f))
        }
    }

    private fun weights(model: PuppetModel, request: JsonObject): JsonArray {
        val targets = request.reqStringList("targets").map { mesh(model, it) }
        require(targets.distinct().size == targets.size) { "Weight targets must be unique" }
        val kind = VertexGroupKind.parse(request.reqString("kind"))
        val name = request.optString("name")
        val action = request.reqString("action")
        val pose = pose(model, request)
        val connected = request.optBool("connected_only")
        val surfaces = CanvasWeightAuthoring.surfaces(model, targets, pose, connected)
        val reaches = surfaces.map { FloatArray(it.points.size) }
        fun point(value: JsonArray): CanvasBrushPoint {
            val numbers = value.map { it.jsonPrimitive.float }
            require(numbers.size == 2 && numbers.all(Float::isFinite))
            return CanvasBrushPoint(numbers[0], numbers[1])
        }
        if (action == "brush") {
            val tip = CanvasBrushTip(request.reqFloat("radius"),
                request.optFloat("hardness") ?: 0.5f,
                request.optString("shape")?.uppercase()?.let(CanvasBrushShape::valueOf) ?: CanvasBrushShape.CIRCLE,
                request.optFloat("angle") ?: 0f, request.optFloat("aspect") ?: 1f,
                request.optString("falloff")?.uppercase()?.let(CanvasBrushFalloff::valueOf) ?: CanvasBrushFalloff.SMOOTH)
            require(tip.angleDeg.isFinite()) { "Brush angle must be finite" }
            val segments = CanvasWeightStroke.segments(request)
            for ((from, to) in segments) {
                canvasWeightCheckpoint()
                val current = canvasBrushWeights(surfaces, from, to, tip, connected)
                for (at in reaches.indices) for (i in reaches[at].indices) {
                    if (i % 512 == 0) canvasWeightCheckpoint()
                    reaches[at][i] = maxOf(reaches[at][i], current[at][i])
                }
            }
        } else if (action == "gradient") {
            val from = point(request.reqArray("from")); val to = point(request.reqArray("to"))
            for (at in surfaces.indices) CanvasWeightAuthoring.gradient(surfaces[at].points, from, to).copyInto(reaches[at])
        } else if (action == "fill" || action == "clear") {
            val fillVal = if (action == "clear") 0f else (request.optFloat("value") ?: 1f).coerceIn(0f, 1f)
            for (at in reaches.indices) reaches[at].fill(fillVal)
        }
        val mode = request.optString("mode")?.uppercase()?.let(CanvasWeightAuthoring.Mode::valueOf)
            ?: CanvasWeightAuthoring.Mode.ADD
        val strength = request.optFloat("strength") ?: 1f
        return buildJsonArray {
            for ((at, id) in targets.withIndex()) {
                canvasWeightCheckpoint()
                val existing = CanvasWeightAuthoring.group(model, id, kind, name)
                if (action == "invert" && existing == null) continue
                require(existing == null || existing.kind == kind) { "Group name belongs to a different weight kind" }
                val base = existing?.weights ?: FloatArray(reaches[at].size)
                val weights = when (action) {
                    "invert" -> CanvasWeightAuthoring.invert(base)
                    "fill", "clear" -> reaches[at]
                    else -> CanvasWeightAuthoring.apply(base,
                        reaches[at], mode, strength, if (mode == CanvasWeightAuthoring.Mode.SMOOTH)
                            MeshTopology.buildVertexAdjacency(base.size, model.drawables.single { it.id == id }.mesh!!.indices) else null)
                }
                // A dab that reaches nothing never invents an empty group, matching the canvas.
                if (existing == null && weights.none { it > 0f }) continue
                add(io.github.psd2live.core.scene.SceneCommandApplier.encodeVertexGroup(VertexGroup(CanvasWeightAuthoring.name(model, id, kind, name), id, kind, weights)))
            }
        }
    }
}
