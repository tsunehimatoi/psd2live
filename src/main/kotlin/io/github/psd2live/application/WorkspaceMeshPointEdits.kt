package io.github.psd2live.application

import io.github.psd2live.core.GeometryEditStages
import io.github.psd2live.core.PSD2LivePipeline
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierStatus
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigSimulationWeights
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.core.scene.SceneMutations
import io.github.psd2live.document.scene.SceneVertexGroupNode
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Immediate-mode mesh point, vertex-group, and simulation-weight edits over `SceneState` and modifier stages. */
internal object WorkspaceMeshPointEdits {
    private val weightOperations = setOf("vertex_group_put", "vertex_group_delete", "vertex_group_rule")

    private fun structural(command: JsonObject): Boolean = when (command["op"]?.jsonPrimitive?.contentOrNull) {
        "canvas_topology" -> true
        "canvas_geometry" -> command["kind"]?.jsonPrimitive?.contentOrNull == "mesh" && command["key"]?.jsonObject?.isEmpty() == true
        else -> false
    }

    fun rebaseDepthSplit(
        document: WorkspaceDocument,
        before: RigPreviewModel,
        source: DrawableId,
        back: DrawableId,
        work: WorkspaceRasterWork,
    ): WorkspaceDocument {
        work.checkpoint()
        val scene = document.scene
        val srcMesh = scene.mesh(source.raw) ?: return document
        val backMesh = scene.mesh(back.raw) ?: return document
        val srcGroups = scene.vertexGroups.filter { it.meshId == source.raw }
        if (srcGroups.isEmpty() || srcMesh.vertexCount == 0 || srcMesh.indices.size < 3 || backMesh.vertexCount == 0) {
            return document
        }
        val sources = SceneMutations.bindVertexSources(srcMesh.restPositions, srcMesh.indices, backMesh.restPositions, work::checkpoint)
        val existingBackNames = scene.vertexGroups.filter { it.meshId == back.raw }.mapTo(HashSet()) { it.name }
        val projected = ArrayList<SceneVertexGroupNode>()
        for (group in srcGroups) {
            if (group.name in existingBackNames || group.weights.size != srcMesh.vertexCount) continue
            val weights = FloatArray(backMesh.vertexCount) { v ->
                when (val s = sources[v]) {
                    is VertexSource.FromOld -> group.weights[s.oldIndex].coerceIn(0f, 1f)
                    is VertexSource.BarycentricOf ->
                        (group.weights[s.oldA] * s.wa + group.weights[s.oldB] * s.wb + group.weights[s.oldC] * s.wc).coerceIn(0f, 1f)
                    is VertexSource.LerpOf ->
                        (group.weights[s.oldA] * (1f - s.t) + group.weights[s.oldB] * s.t).coerceIn(0f, 1f)
                    is VertexSource.AverageOf ->
                        (s.oldIndices.sumOf { group.weights[it].toDouble() } / s.oldIndices.size.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
                    is VertexSource.WeightedOf -> {
                        var sum = 0f
                        for (k in s.indices.indices) sum += group.weights[s.indices[k]] * s.weights[k]
                        sum.coerceIn(0f, 1f)
                    }
                }
            }
            projected += SceneVertexGroupNode(group.name, back.raw, group.kind, weights)
        }
        if (projected.isEmpty()) return document
        return document.withScene(scene.copy(vertexGroups = scene.vertexGroups + projected))
    }

    private fun appendedStageEdit(before: WorkspaceDocument, after: WorkspaceDocument): Boolean {
        val old = before.rigEdits.modifierStack ?: return false
        val next = after.rigEdits.modifierStack ?: return false
        if (old === next) return false
        val last = next["instances"]?.jsonArray?.lastOrNull()?.jsonObject ?: return false
        if (last["type"]?.jsonPrimitive?.contentOrNull != ModifierAuthorEdits.TYPE) return false
        val id = last.getValue("id").jsonPrimitive.content
        val prior = old["overrides"]?.jsonObject?.get(id)?.jsonArray.orEmpty()
        val commands = next["overrides"]?.jsonObject?.get(id)?.jsonArray.orEmpty()
        return commands.size > prior.size && commands.take(prior.size) == prior &&
            commands.drop(prior.size).all { structural(it.jsonObject) }
    }

    fun appended(before: WorkspaceDocument, after: WorkspaceDocument): Boolean =
        appendedStageEdit(before, after) ||
            before.scene.meshes != after.scene.meshes ||
            before.scene.deformers != after.scene.deformers ||
            before.scene.keyforms != after.scene.keyforms ||
            before.scene.glues != after.scene.glues ||
            before.scene.deformPaths != after.scene.deformPaths ||
            before.scene.vertexGroups != after.scene.vertexGroups

    fun simulationInputsUnchanged(before: WorkspaceDocument, after: WorkspaceDocument): Boolean {
        if (before === after) return true
        if (appendedStageEdit(before, after) && before.copy(rigEdits = after.rigEdits) == after &&
            before.rigEdits.copy(modifierStack = after.rigEdits.modifierStack) == after.rigEdits
        ) {
            val old = RigModifierStack.fromJson(requireNotNull(before.rigEdits.modifierStack))
            val next = RigModifierStack.fromJson(requireNotNull(after.rigEdits.modifierStack))
            if (WorkspaceModifierSimulation.unchangedPrefix(old, next) > next.instances.indexOfLast { it.type == "simulation" }) {
                return true
            }
        }
        if (before.source != after.source || before.assets != after.assets || before.rigEdits != after.rigEdits || before.settings != after.settings) {
            return false
        }
        val b = before.scene
        val a = after.scene
        if (b == a) return true
        return b.meshes == a.meshes &&
            b.deformers == a.deformers &&
            b.parameters == a.parameters &&
            b.keyforms == a.keyforms &&
            b.glues == a.glues &&
            b.deformPaths == a.deformPaths &&
            b.vertexGroups != a.vertexGroups
    }

    /**
     * Moves trailing post-simulation mesh topology edits ahead of live simulations when the solver needs
     * the edited surface, and migrates fallback `automatic_weights` with exact topology reduction.
     */
    fun simulationInput(model: RigPreviewModel, targets: Set<String>): RigModifierStack? {
        val evaluation = model.modifierEvaluation ?: return null
        val stack = evaluation.stack
        val tail = stack.instances.takeLastWhile { instance ->
            val records = stack.overrides[instance.id].orEmpty()
            instance.enabled && instance.type == ModifierAuthorEdits.TYPE && instance.id in stack.appliedNodes &&
                records.any(::structural) && records.all { edit ->
                    structural(edit) || edit["op"]?.jsonPrimitive?.contentOrNull == "vertex_group_put"
                }
        }
        val edits = tail.flatMap { stack.overrides.getValue(it.id) }.filter(::structural)
        val meshes = edits.mapTo(hashSetOf()) { it.getValue("id").jsonPrimitive.content }
        if (targets.none { it in meshes }) {
            if (stack.pendingWeightEdits.isEmpty() || targets.isEmpty()) return null
            var changed = false
            val remaining = LinkedHashMap<String, List<io.github.psd2live.core.modifier.BakedWeightInput>>()
            for ((modId, list) in stack.pendingWeightEdits) {
                val kept = list.filterNot { it.mesh in targets }
                if (kept.size != list.size) changed = true
                if (kept.isNotEmpty()) remaining[modId] = kept
            }
            return if (changed) stack.copy(pendingWeightEdits = remaining) else null
        }
        val start = stack.instances.indexOfFirst { it.type == "simulation" && it.id !in stack.appliedNodes }
        if (start < 0) return null
        val simulations = stack.instances.subList(start, stack.instances.size - tail.size)
        require(simulations.all { it.type == "simulation" && it.id !in stack.appliedNodes }) {
            "The edited mesh crosses another modifier after the simulation. Place its mesh edits at the simulation input before baking or painting."
        }
        val input = RigIrMapper.fromIr(if (start == 0) evaluation.authored else evaluation.outputs[start - 1])
        fun project(puppet: io.github.psd2live.rig.model.PuppetModel) =
            edits.fold(puppet) { current, edit -> SceneCommandApplier.apply(current, edit) }
        val surface = project(input)
        for (id in meshes + targets) {
            val projected = surface.drawables.single { it.id.raw == id }
            val shown = model.rig.puppet.drawables.single { it.id.raw == id }
            require(
                projected.parentDeformerId == shown.parentDeformerId &&
                    projected.mesh!!.positions.contentEquals(shown.mesh!!.positions) &&
                    projected.mesh.indices.contentEquals(shown.mesh.indices),
            ) { "Cannot match the edited vertices of $id at the simulation input" }
        }
        val updated = simulations.map { sim ->
            val weights = sim.config["automatic_weights"]?.jsonArray ?: return@map sim
            if (weights.none { it.jsonObject.getValue("target").jsonPrimitive.content.removePrefix("mesh:") in meshes }) return@map sim
            val groups = project(
                RigIrMapper.fromIr(RigSimulationWeights.apply(RigIrMapper.toIr(input.copy(vertexGroups = emptyList())), sim.config)),
            ).vertexGroups.associateBy { it.drawableId.raw to it.name }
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

    fun recordWeights(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        edits: JsonArray,
        autoBake: Boolean = false,
    ): WorkspaceDocument? {
        val evaluation = model.modifierEvaluation ?: return null
        if (edits.isEmpty() || edits.any { it.jsonObject["op"]?.jsonPrimitive?.contentOrNull !in weightOperations } ||
            GeometryEditStages.stage(edits) != "auto"
        ) return null
        var stack = evaluation.stack
        val targets = edits.mapTo(linkedSetOf()) { it.jsonObject.getValue("target").jsonPrimitive.content.removePrefix("mesh:") }
        val edited = stack.instances.any { entry ->
            entry.type == ModifierAuthorEdits.TYPE && entry.enabled && stack.overrides[entry.id].orEmpty().any {
                structural(it) && it.getValue("id").jsonPrimitive.content in targets
            }
        }
        if (!edited) return null
        val commands = SceneCommandApplier.compile(model.rig.puppet, GeometryEditStages.clean(edits)).second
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
            last.targets.map { it.id }.containsAll(targets)
        ) last.id else {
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
                if (end < edits.size) {
                    source = pipeline.buildPreview(
                        candidate.source,
                        candidate.config(),
                        previousAtlas = source.atlas,
                        scene = candidate.scene,
                        assets = candidate.assets,
                        atlasState = candidate.atlas,
                    )
                }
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
        if (evaluated.entries.none { e ->
                e.status == ModifierStatus.ACTIVE && (e.instance.targets.any { it.kind == "mesh" && it.id in ids } ||
                    e.contributions.any { it.kind == "mesh" && it.id in ids })
            }
        ) return null
        if (!edits.all { structural(it.jsonObject) }) return mixed(document, model, edits)
        val shown = model.rig.puppet
        val commands = SceneCommandApplier.compile(shown, GeometryEditStages.clean(edits)).second
        if (commands.isEmpty()) return document
        var stack = evaluated.stack
        val last = stack.instances.lastOrNull()
        if (last?.type != ModifierAuthorEdits.TYPE || last.id !in stack.appliedNodes || !last.enabled ||
            !last.targets.map { it.id }.containsAll(ids) || stack.overrides[last.id].orEmpty().any { !structural(it) }
        ) {
            stack = ModifierAuthorEdits.append(stack, ids.map { ModifierTarget("mesh", it) })
        }
        val owner = stack.instances.last().id
        stack = stack.withOverrides(owner, stack.overrides[owner].orEmpty() + commands)
        return document.copy(rigEdits = document.rigEdits.copy(modifierStack = stack.toJson()))
    }
}
