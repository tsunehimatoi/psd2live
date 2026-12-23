package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.drawableSpaceMappingRig
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper

/** Edit the evaluated topology, including the keyforms, paths, glue and painted groups attached to it. */
internal object WorkspaceMeshPointEdits {
    /** Re-express a moved vertex in the new rear slice's modifier space. The new journal guards that exact input. */
    fun rebaseDepthSplit(document: WorkspaceDocument, before: RigPreviewModel, source: DrawableId, back: DrawableId,
                         work: WorkspaceRasterWork): WorkspaceDocument {
        val old = before.modifierEvaluation ?: return document
        var next = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
        val owners = next.instances.filter { instance ->
            instance.type == ModifierAuthorEdits.TYPE && instance.id in next.appliedNodes &&
                next.overrides[instance.id].orEmpty().any { command -> command["mesh_baseline"] != null &&
                    command["op"] == JsonPrimitive("canvas_geometry") && command["id"] == JsonPrimitive(back.raw) }
        }
        if (owners.isEmpty()) return document
        val pipeline = PSD2LivePipeline().also { it.deferRuntimeBundles = true; it.reuseModifierInputs(before, shareOwner = false) }
        try {
            for (owner in owners) {
                work.checkpoint()
                val index = next.index(owner.id)
                var previous = RigIrMapper.fromIr(if (index == 0) old.authored else old.outputs[index - 1])
                val prefix = document.config().let { it.copy(rigEdits = it.rigEdits.copy(modifierStack = next.prefix(index).toJson())) }
                var current = pipeline.buildPreview(document.source, prefix, ProgressListener { _, _ -> work.checkpoint() }).rig.puppet
                val commands = old.stack.overrides.getValue(owner.id).zip(next.overrides.getValue(owner.id)).map { (from, to) ->
                    val rewritten = if (from["id"] == JsonPrimitive(source.raw) && to["id"] == JsonPrimitive(back.raw)) {
                        val oldDrawable = previous.drawables.single { it.id == source }
                        val newDrawable = current.drawables.single { it.id == back }
                        val oldMesh = requireNotNull(oldDrawable.mesh)
                        val newMesh = requireNotNull(newDrawable.mesh)
                        val oldUV = RasterMeshJournal.TextureCoordinates(previous, oldDrawable).toCanvas(oldMesh.uvs)
                        val newUV = RasterMeshJournal.TextureCoordinates(current, newDrawable).toCanvas(newMesh.uvs)
                        require(oldMesh.indices.contentEquals(newMesh.indices) && oldUV.size == newUV.size &&
                            oldUV.indices.all { kotlin.math.abs(oldUV[it] - newUV[it]) <= .01f }) {
                            "Depth split cannot match the edited vertices of ${source.raw}"
                        }
                        val pose = (from["pose"] ?: from.getValue("key")).jsonObject.entries.associate { (id, value) ->
                            ParameterId(id) to value.jsonPrimitive.float
                        }
                        val oldSpace = requireNotNull(drawableSpaceMappingRig(previous, pose, source))
                        val newSpace = requireNotNull(drawableSpaceMappingRig(current, pose, back))
                        val oldReference = oldSpace.localToWorld(CanvasGeometryJournal.reference(previous, from))
                        val newReference = CanvasGeometryJournal.reference(current, to)
                        val newWorld = newSpace.localToWorld(newReference)
                        val desired = oldSpace.localToWorld(CanvasGeometryJournal.points(previous, from))
                        val delta = FloatArray(desired.size) { desired[it] - oldReference[it] }
                        val vertices = (0 until newMesh.vertexCount).filterTo(HashSet()) { delta[it * 2] != 0f || delta[it * 2 + 1] != 0f }
                        val points = newSpace.worldToLocal(FloatArray(delta.size) { newWorld[it] + delta[it] }, newReference, vertices)
                        val command = JsonObject(to - setOf("v", "n", "q", "i", "d") + mapOf(
                            "points" to JsonArray(points.map(::JsonPrimitive)),
                            "mesh_baseline" to JsonPrimitive(RasterMeshJournal.fingerprint(newMesh)),
                            "mesh_parent" to (newDrawable.parentDeformerId?.raw?.let(::JsonPrimitive) ?: JsonNull)))
                        CanvasGeometryJournal.encode(current, command)
                    } else to
                    previous = RigAuthoringJournal.apply(previous, from)
                    current = RigAuthoringJournal.apply(current, rewritten)
                    rewritten
                }
                next = next.withOverrides(owner.id, commands)
            }
        } finally {
            pipeline.modifierBuildOwner.close()
        }
        return document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
    }

    private fun structural(command: JsonObject): Boolean = when (command["op"]?.jsonPrimitive?.content) {
        "canvas_topology" -> true
        "canvas_geometry" -> command["kind"]?.jsonPrimitive?.content == "mesh" && command["key"]?.jsonObject?.isEmpty() == true
        else -> false
    }

    /** Only the terminal author stage gained mesh edits. Earlier simulations still see their original input. */
    fun appended(before: WorkspaceDocument, after: WorkspaceDocument): Boolean {
        val old = before.rigEdits.modifierStack ?: return false
        val next = after.rigEdits.modifierStack ?: return false
        if (old === next) return false
        val last = next["instances"]?.jsonArray?.lastOrNull()?.jsonObject ?: return false
        if (last["type"]?.jsonPrimitive?.content != ModifierAuthorEdits.TYPE) return false
        val id = last.getValue("id").jsonPrimitive.content
        val prior = old["overrides"]?.jsonObject?.get(id)?.jsonArray.orEmpty()
        val commands = next["overrides"]?.jsonObject?.get(id)?.jsonArray.orEmpty()
        return commands.size > prior.size && commands.take(prior.size) == prior &&
            commands.drop(prior.size).all { "mesh_baseline" in it.jsonObject }
    }

    fun simulationInputsUnchanged(before: WorkspaceDocument, after: WorkspaceDocument): Boolean {
        if (!appended(before, after) || before.copy(rigEdits = after.rigEdits) != after ||
            before.rigEdits.copy(modifierStack = after.rigEdits.modifierStack) != after.rigEdits) return false
        val old = RigModifierStack.fromJson(requireNotNull(before.rigEdits.modifierStack))
        val next = RigModifierStack.fromJson(requireNotNull(after.rigEdits.modifierStack))
        return WorkspaceModifierSimulation.unchangedPrefix(old, next) > next.instances.indexOfLast { it.type == "simulation" }
    }

    /** A newly authored mesh retains baked motion until the next paint or bake. When the solver needs the
     * edited surface, move these same records in front of the live simulations and migrate their fallback
     * weights with the topology reducer. Never reorder across another geometry producer. */
    fun simulationInput(model: RigPreviewModel, targets: Set<String>): RigModifierStack? {
        val evaluation = model.modifierEvaluation ?: return null
        val stack = evaluation.stack
        val tail = stack.instances.takeLastWhile { instance ->
            val records = stack.overrides[instance.id].orEmpty()
            instance.enabled && instance.type == ModifierAuthorEdits.TYPE && instance.id in stack.appliedNodes &&
                records.any { "mesh_baseline" in it } && records.all { edit ->
                    "mesh_baseline" in edit || edit["op"]?.jsonPrimitive?.content == VertexGroupJournal.PUT
                }
        }
        // Painted values move with their stage. The fallback weights only need the topology migration.
        val edits = tail.flatMap { stack.overrides.getValue(it.id) }.filter { "mesh_baseline" in it }
        val meshes = edits.mapTo(hashSetOf()) { it.getValue("id").jsonPrimitive.content }
        if (targets.none { it in meshes }) return null
        val start = stack.instances.indexOfFirst { it.type == "simulation" && it.id !in stack.appliedNodes }
        if (start < 0) return null
        val simulations = stack.instances.subList(start, stack.instances.size - tail.size)
        require(simulations.all { it.type == "simulation" && it.id !in stack.appliedNodes }) {
            "The edited mesh crosses another modifier after the simulation. Place its mesh edits at the simulation input before baking or painting."
        }
        val input = RigIrMapper.fromIr(if (start == 0) evaluation.authored else evaluation.outputs[start - 1])
        fun project(puppet: io.github.psd2live.rig.model.PuppetModel) = edits.fold(puppet) { current, edit -> RigAuthoringJournal.apply(current, edit) }
        val surface = project(input)
        for (id in meshes + targets) {
            val projected = surface.drawables.single { it.id.raw == id }
            val shown = model.rig.puppet.drawables.single { it.id.raw == id }
            require(projected.parentDeformerId == shown.parentDeformerId && projected.mesh!!.positions.contentEquals(shown.mesh!!.positions) &&
                projected.mesh!!.indices.contentEquals(shown.mesh!!.indices)) { "Cannot match the edited vertices of $id at the simulation input" }
        }
        val updated = simulations.map { sim ->
            val weights = sim.config["automatic_weights"]?.jsonArray ?: return@map sim
            if (weights.none { it.jsonObject.getValue("target").jsonPrimitive.content.removePrefix("mesh:") in meshes }) return@map sim
            val groups = project(RigIrMapper.fromIr(RigSimulationWeights.apply(RigIrMapper.toIr(input.copy(vertexGroups = emptyList())), sim.config))).vertexGroups
                .associateBy { it.drawableId.raw to it.name }
            val migrated = weights.map { raw ->
                val command = raw.jsonObject
                val mesh = command.getValue("target").jsonPrimitive.content.removePrefix("mesh:")
                val group = groups[mesh to command.getValue("name").jsonPrimitive.content]
                if (mesh !in meshes || group == null) raw else {
                    val rest = surface.drawables.singleOrNull { it.id.raw == mesh }?.mesh?.positions
                        ?.let(RigSimulationWeights::normalizedRestPositions)
                    val extra = if (rest != null && rest.size == group.weights.size * 2) {
                        mapOf(
                            "weights" to JsonArray(group.weights.map(::JsonPrimitive)),
                            RigSimulationWeights.REST_POSITIONS_KEY to JsonArray(rest.map(::JsonPrimitive)),
                        )
                    } else mapOf("weights" to JsonArray(group.weights.map(::JsonPrimitive)))
                    JsonObject((command - RigSimulationWeights.REST_POSITIONS_KEY) + extra)
                }
            }
            sim.copy(config = JsonObject(sim.config + ("automatic_weights" to JsonArray(migrated))))
        }
        return stack.copy(instances = stack.instances.take(start) + tail + updated)
    }

    /** Weights painted on a mesh that has already been edited must use that vertex numbering.
     * Ordinary weight gestures continue through the existing weight journal. */
    fun recordWeights(document: WorkspaceDocument, model: RigPreviewModel, edits: JsonArray, autoBake: Boolean = false): WorkspaceDocument? {
        val evaluation = model.modifierEvaluation ?: return null
        if (edits.isEmpty() || edits.any { it.jsonObject["op"]?.jsonPrimitive?.content !in weightOperations } ||
            GeometryEditStages.stage(edits) != "auto") return null
        var stack = evaluation.stack
        val targets = edits.mapTo(linkedSetOf()) { it.jsonObject.getValue("target").jsonPrimitive.content.removePrefix("mesh:") }
        val edited = stack.instances.any { entry ->
            entry.type == ModifierAuthorEdits.TYPE && entry.enabled && stack.overrides[entry.id].orEmpty().any {
                "mesh_baseline" in it && it.getValue("id").jsonPrimitive.content in targets
            }
        }
        if (!edited) return null
        val commands = RigAuthoringJournal.compile(model.rig.puppet, GeometryEditStages.clean(edits)).second
        if (commands.isEmpty()) return document
        val moved = simulationInput(model, targets)
        if (moved != null) stack = moved
        val boundary = stack.instances.indexOfFirst { it.type == "simulation" && it.id !in stack.appliedNodes }
            .takeIf { it >= 0 } ?: stack.instances.size
        if (moved == null && boundary < stack.instances.size) {
            val input = if (boundary == 0) evaluation.authored else evaluation.outputs[boundary - 1]
            val shown = requireNotNull(model.rig.modifierOutput)
            require(targets.all { id ->
                val a = input.meshes.singleOrNull { it.id == id }?.geometry
                val b = shown.meshes.singleOrNull { it.id == id }?.geometry
                a != null && b != null && a.positions.size == b.positions.size && a.indices == b.indices && a.uvs == b.uvs
            }) { "Cannot match the painted vertices at the simulation input" }
            for (index in boundary until stack.instances.size) {
                if (stack.instances[index].type == "simulation") continue
                val before = if (index == 0) evaluation.authored else evaluation.outputs[index - 1]
                val after = evaluation.outputs[index]
                require(before.authoring.vertexGroups.filter { it.mesh in targets } == after.authoring.vertexGroups.filter { it.mesh in targets }) {
                    "A later modifier rewrites the weight groups on the edited mesh"
                }
            }
        }
        val last = stack.instances.getOrNull(boundary - 1)
        val owner = if (last?.type == ModifierAuthorEdits.TYPE && last.enabled && last.id in stack.appliedNodes &&
            last.targets.map { it.id }.containsAll(targets)) last.id else {
            val appended = ModifierAuthorEdits.append(stack, targets.map { ModifierTarget("mesh", it) })
            val entry = appended.instances.last()
            stack = appended.copy(instances = stack.instances.take(boundary) + entry + stack.instances.drop(boundary))
            entry.id
        }
        val pending = if (autoBake) stack.pendingWeightEdits - stack.instances.drop(boundary).map { it.id }
            else stack.pendingWeightEdits
        val updated = stack.withOverrides(owner, stack.overrides[owner].orEmpty() + commands).copy(pendingWeightEdits = pending)
        return document.copy(rigEdits = document.rigEdits.copy(modifierStack = updated.toJson()))
    }

    private val weightOperations = setOf(VertexGroupJournal.PUT, VertexGroupJournal.DELETE, VertexGroupJournal.RULE)

    /** Commands in a mixed gesture can depend on the previous command's result. Keep one transaction,
     * rebuilding at each change of stage so later commands see the mesh they are indexed against. */
    private fun mixed(document: WorkspaceDocument, model: RigPreviewModel, edits: JsonArray): WorkspaceDocument {
        val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        var candidate = document
        var source = model
        var start = 0
        try {
            while (start < edits.size) {
                val points = structural(edits[start].jsonObject)
                var end = start + 1
                while (end < edits.size && structural(edits[end].jsonObject) == points) end++
                candidate = WorkspaceDocumentEdits.journal(candidate, source, JsonArray(edits.subList(start, end)))
                if (end < edits.size) source = pipeline.buildPreview(candidate.source, candidate.config(), previousAtlas = source.atlas)
                start = end
            }
        } finally {
            pipeline.modifierBuildOwner.close()
        }
        return candidate
    }

    fun record(document: WorkspaceDocument, model: RigPreviewModel, edits: JsonArray): WorkspaceDocument? {
        val evaluated = model.modifierEvaluation ?: return null
        if (edits.none { structural(it.jsonObject) } || GeometryEditStages.stage(edits) != "auto") return null
        val ids = edits.map { it.jsonObject }.filter(::structural).mapTo(linkedSetOf()) { it.getValue("id").jsonPrimitive.content }
        if (evaluated.entries.none { e -> e.status == ModifierStatus.ACTIVE && (e.instance.targets.any { it.kind == "mesh" && it.id in ids } ||
                    e.contributions.any { it.kind == "mesh" && it.id in ids }) })
            return null
        if (!edits.all { structural(it.jsonObject) }) return mixed(document, model, edits)
        val shown = model.rig.puppet
        val commands = RigAuthoringJournal.compile(shown, GeometryEditStages.clean(edits)).second
        if (commands.isEmpty()) return document
        // Keep the original inputs to live and applied generators. At this stage the ordinary
        // topology reducer can migrate all of their vertex-indexed output in one operation.
        var stack = evaluated.stack
        val last = stack.instances.lastOrNull()
        if (last?.type != ModifierAuthorEdits.TYPE || last.id !in stack.appliedNodes || !last.enabled ||
            !last.targets.map { it.id }.containsAll(ids) || stack.overrides[last.id].orEmpty().any { "mesh_baseline" !in it }) {
            stack = ModifierAuthorEdits.append(stack, ids.map { ModifierTarget("mesh", it) })
        }
        val owner = stack.instances.last().id
        var current = shown
        val guarded = commands.map { command ->
            val drawable = current.drawables.single { it.id.raw == command.getValue("id").jsonPrimitive.content }
            val baseline = RasterMeshJournal.fingerprint(requireNotNull(drawable.mesh))
            current = RigAuthoringJournal.apply(current, command)
            JsonObject(command + mapOf("mesh_baseline" to JsonPrimitive(baseline),
                "mesh_parent" to (drawable.parentDeformerId?.raw?.let(::JsonPrimitive) ?: JsonNull)))
        }
        stack = stack.withOverrides(owner, stack.overrides[owner].orEmpty() + guarded)
        return document.copy(rigEdits = document.rigEdits.copy(modifierStack = stack.toJson()))
    }
}
