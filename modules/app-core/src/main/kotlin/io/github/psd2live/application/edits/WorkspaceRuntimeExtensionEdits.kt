/** ABI 1.6 runtime extension (SURF, TOCH, GRPH, COLL v2, MCOL) authoring edits, schemas, and registration. */
package io.github.psd2live.application

import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigRefusal
import io.github.psd2live.core.graph.LogicGraphDocument
import io.github.psd2live.core.graph.LogicGraphModel
import io.github.psd2live.core.graph.LogicGraphScript
import io.github.psd2live.document.*
import io.github.psd2live.format.model.GraphOpIR
import io.github.psd2live.format.model.SmStateIR
import io.github.psd2live.format.model.StateMachineIR
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.*

/**
 * ABI 1.6 runtime extension authoring and inspection operations:
 * - `SURF` (`surface_*`): Dynamic surfaces with 4-corner UV calibration (`RigEditOverlay.dynamicSurfaces`).
 * - `TOCH` (`touch_policy_*`): Per-mesh touch policies (`PASSTHROUGH`, `INTERACTIVE`, `OCCLUDER`) (`RigEditOverlay.touchPolicies`).
 * - `GRPH` (`logic_graph_*`): Dual-mode AOT C/GLSL expression graph, visual nodes, and state machines (`RigEditOverlay.logicGraph`).
 * - `COLL` v2 & `MCOL` (`collider_*`): Standalone 2.5D collision capsules/spheres (`RigEditOverlay.colliders`) and ArtMesh 2D CCD colliders (`RigEditOverlay.meshColliders`).
 */
object WorkspaceRuntimeExtensionEdits {
    const val SURFACE_PUT = "surface_put"
    const val SURFACE_DELETE = "surface_delete"
    const val SURFACE_LIST = "surface_list"

    const val TOUCH_PUT = "touch_policy_put"
    const val TOUCH_DELETE = "touch_policy_delete"
    const val TOUCH_LIST = "touch_policy_list"

    const val GRAPH_PUT = "logic_graph_put"
    const val GRAPH_MACHINE_PUT = "logic_graph_machine_put"
    const val GRAPH_MACHINE_DELETE = "logic_graph_machine_delete"
    const val GRAPH_CLEAR = "logic_graph_clear"
    const val GRAPH_GET = "logic_graph_get"
    const val GRAPH_COMPILE = "logic_graph_compile"

    const val COLLIDER_PUT = "collider_put"
    const val COLLIDER_DELETE = "collider_delete"
    const val COLLIDER_MESH_PUT = "collider_mesh_put"
    const val COLLIDER_MESH_DELETE = "collider_mesh_delete"
    const val COLLIDER_LIST = "collider_list"

    val supported: Set<String> = linkedSetOf(
        SURFACE_PUT, SURFACE_DELETE,
        TOUCH_PUT, TOUCH_DELETE,
        GRAPH_PUT, GRAPH_MACHINE_PUT, GRAPH_MACHINE_DELETE, GRAPH_CLEAR,
        COLLIDER_PUT, COLLIDER_DELETE, COLLIDER_MESH_PUT, COLLIDER_MESH_DELETE,
    )

    val POLICY_TO_CODE = linkedMapOf(
        "passthrough" to TouchPolicy.PASSTHROUGH,
        "interactive" to TouchPolicy.INTERACTIVE,
        "occluder" to TouchPolicy.OCCLUDER,
    )
    private val CODE_TO_POLICY = POLICY_TO_CODE.entries.associate { (k, v) -> v to k }

    val COLLIDER_MODE_TO_CODE = linkedMapOf(
        "exclude" to 0,
        "side_envelope" to 1,
        "one_way" to 2,
        "one_way_floor" to 2,
        "contain" to 3,
        "force_field" to 4,
    )
    private val CODE_TO_COLLIDER_MODE = mapOf(
        0 to "exclude",
        1 to "side_envelope",
        2 to "one_way",
        3 to "contain",
        4 to "force_field",
    )

    fun policyName(code: Int): String = CODE_TO_POLICY[code] ?: "passthrough"
    fun colliderModeName(code: Int): String = CODE_TO_COLLIDER_MODE[code] ?: "exclude"

    private fun stripMeshPrefix(raw: String): String = raw.trim().removePrefix("mesh:").also {
        require(it.isNotBlank()) { "Mesh ID must not be blank" }
    }

    private fun stripDeformerPrefix(raw: String): String = raw.trim()
        .removePrefix("warp:").removePrefix("rotation:").removePrefix("deformer:").removePrefix("bone:")
        .also { require(it.isNotBlank()) { "Deformer ID must not be blank" } }

    private fun knownMeshVertexCounts(model: RigPreviewModel): Map<String, Int> =
        model.rig.puppet.drawables.mapNotNull { d -> d.mesh?.let { d.id.raw to it.vertexCount } }.toMap()

    private fun knownDeformerIds(model: RigPreviewModel): Set<String> {
        val out = HashSet<String>()
        model.rig.puppet.deformers.forEach { out += it.id.raw }
        model.rig.skeletonBinding?.virtualBones?.forEach { out += it.id.raw }
        model.rig.authoredVirtualBones.forEach { out += it.id }
        model.rig.modifierOutput?.advanced?.virtualBones?.forEach { out += it.id }
        return out
    }

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        val request = operation.request
        validateOperationSchema(request, WorkspaceRuntimeExtensionSchemas.request(operation.operation))
        val edits = document.rigEdits
        val next = when (operation.operation) {
            SURFACE_PUT -> edits.copy(dynamicSurfaces = putSurface(edits.dynamicSurfaces, model, request))
            SURFACE_DELETE -> {
                val id = request.getValue("id").jsonPrimitive.content
                RigRefusal.found(edits.dynamicSurfaces.any { it.id == id }, "surface:$id") { "Dynamic surface not found: $id" }
                edits.copy(dynamicSurfaces = edits.dynamicSurfaces.filterNot { it.id == id })
            }
            TOUCH_PUT -> edits.copy(touchPolicies = putTouchPolicies(edits.touchPolicies, model, request))
            TOUCH_DELETE -> edits.copy(touchPolicies = deleteTouchPolicies(edits.touchPolicies, request))
            GRAPH_PUT -> edits.copy(logicGraph = putLogicGraph(edits.logicGraph, request).takeUnless { it.isEmpty })
            GRAPH_MACHINE_PUT -> edits.copy(logicGraph = putLogicMachine(edits.logicGraph, request).takeUnless { it.isEmpty })
            GRAPH_MACHINE_DELETE -> {
                val id = request.getValue("id").jsonPrimitive.content.trim()
                val current = edits.logicGraph
                RigRefusal.found(current != null && current.machines.any { it.id == id }, "state_machine:$id") {
                    "State machine not found: $id"
                }
                val remaining = current!!.machines.filterNot { it.id == id }
                val targetPattern = Regex("""\bstate\.${Regex.escape(id)}\s*=""")
                val cleanedScript = current.script.lines().filterNot { line ->
                    val trimmed = line.trim()
                    trimmed.startsWith("if") && targetPattern.containsMatchIn(trimmed)
                }.filter { it.isNotBlank() }.joinToString("\n")
                val compiled = LogicGraphScript.compile(cleanedScript, toIrMachines(remaining))
                require(compiled.errors.isEmpty()) {
                    "Cannot delete state machine '$id' while script still references it: ${compiled.errors.joinToString("; ")}"
                }
                val lifted = if (cleanedScript.isBlank()) {
                    LogicGraphDocument(emptyList(), emptyList(), remaining)
                } else {
                    LogicGraphModel.fromIr(compiled.graph, remaining, current.nodes)
                }
                val updated = RigLogicGraphEdit(
                    script = cleanedScript,
                    machines = remaining,
                    nodes = if (cleanedScript != current.script) lifted.nodes else current.nodes,
                    links = if (cleanedScript != current.script) lifted.links else current.links,
                )
                edits.copy(logicGraph = updated.takeUnless { it.isEmpty })
            }
            GRAPH_CLEAR -> edits.copy(logicGraph = null)
            COLLIDER_PUT -> edits.copy(colliders = putCollider(edits, model, request))
            COLLIDER_DELETE -> {
                val id = request.getValue("id").jsonPrimitive.content
                RigRefusal.found(edits.colliders.any { it.id == id }, "collider:$id") { "Collider not found: $id" }
                edits.copy(colliders = edits.colliders.filterNot { it.id == id })
            }
            COLLIDER_MESH_PUT -> edits.copy(meshColliders = putMeshCollider(edits.meshColliders, model, request))
            COLLIDER_MESH_DELETE -> {
                val meshId = stripMeshPrefix(request.getValue("mesh").jsonPrimitive.content)
                RigRefusal.found(edits.meshColliders.any { it.meshId == meshId }, "mesh_collider:$meshId") {
                    "Mesh collider not found for mesh: $meshId"
                }
                edits.copy(meshColliders = edits.meshColliders.filterNot { it.meshId == meshId })
            }
            else -> throw IllegalArgumentException("Unknown runtime extension operation: ${operation.operation}")
        }
        return if (next == edits) document else document.copy(rigEdits = next)
    }

    private fun putSurface(currentList: List<RigDynamicSurface>, model: RigPreviewModel, request: JsonObject): List<RigDynamicSurface> {
        val id = request.getValue("id").jsonPrimitive.content.trim()
        require(id.isNotBlank()) { "Surface id must not be blank" }
        val existing = currentList.firstOrNull { it.id == id }
        val newId = request["new_id"]?.jsonPrimitive?.contentOrNull?.trim() ?: id
        require(newId.isNotBlank()) { "Surface new_id must not be blank" }
        RigRefusal.free(newId == id || currentList.none { it.id == newId }, "surface:$newId") {
            "Dynamic surface ID already exists: $newId"
        }

        val knownMeshes = knownMeshVertexCounts(model)
        val meshId = request["mesh"]?.jsonPrimitive?.contentOrNull?.let(::stripMeshPrefix)
            ?: existing?.meshId
            ?: throw IllegalArgumentException("A new dynamic surface requires 'mesh'")
        if (existing?.meshId != meshId) {
            RigRefusal.found(meshId in knownMeshes, "mesh:$meshId") { "Mesh not found: $meshId" }
        }

        fun corner(pairKey: String, uKey: String, vKey: String, defU: Float, defV: Float): Pair<Float, Float> {
            val arr = request[pairKey]?.jsonArray
            val u = arr?.getOrNull(0)?.jsonPrimitive?.float ?: request[uKey]?.jsonPrimitive?.floatOrNull ?: defU
            val v = arr?.getOrNull(1)?.jsonPrimitive?.float ?: request[vKey]?.jsonPrimitive?.floatOrNull ?: defV
            require(u.isFinite() && v.isFinite()) { "Surface UV coordinates must be finite" }
            return u to v
        }

        val (tlU, tlV) = corner("tl", "tl_u", "tl_v", existing?.tlU ?: 0f, existing?.tlV ?: 0f)
        val (trU, trV) = corner("tr", "tr_u", "tr_v", existing?.trU ?: 1f, existing?.trV ?: 0f)
        val (brU, brV) = corner("br", "br_u", "br_v", existing?.brU ?: 1f, existing?.brV ?: 1f)
        val (blU, blV) = corner("bl", "bl_u", "bl_v", existing?.blU ?: 0f, existing?.blV ?: 1f)

        val updated = RigDynamicSurface(
            id = newId,
            meshId = meshId,
            tlU = tlU, tlV = tlV,
            trU = trU, trV = trV,
            brU = brU, brV = brV,
            blU = blU, blV = blV,
        )
        return if (existing != null) {
            currentList.map { if (it.id == id) updated else it }
        } else {
            currentList + updated
        }
    }

    private fun putTouchPolicies(current: Map<String, Int>, model: RigPreviewModel, request: JsonObject): Map<String, Int> {
        val knownMeshes = knownMeshVertexCounts(model)
        val updates = LinkedHashMap<String, String>()
        request["policies"]?.jsonObject?.forEach { (rawMesh, valEl) ->
            updates[stripMeshPrefix(rawMesh)] = valEl.jsonPrimitive.content.lowercase()
        }
        val singlePolicy = request["policy"]?.jsonPrimitive?.contentOrNull?.lowercase()
        request["mesh"]?.jsonPrimitive?.contentOrNull?.let { rawMesh ->
            requireNotNull(singlePolicy) { "Provide 'policy' when setting 'mesh'" }
            updates[stripMeshPrefix(rawMesh)] = singlePolicy
        }
        request["meshes"]?.jsonArray?.forEach { rawEl ->
            requireNotNull(singlePolicy) { "Provide 'policy' when setting 'meshes'" }
            updates[stripMeshPrefix(rawEl.jsonPrimitive.content)] = singlePolicy
        }
        require(updates.isNotEmpty()) { "Provide 'policies', or 'mesh'/'meshes' with 'policy'" }

        val next = LinkedHashMap(current)
        for ((meshId, policyWord) in updates) {
            if (policyWord == "default" || policyWord == "auto" || policyWord == "clear") {
                next.remove(meshId)
            } else {
                val code = POLICY_TO_CODE[policyWord]
                    ?: throw IllegalArgumentException("Unknown touch policy '$policyWord'; expected passthrough, interactive, occluder, or default")
                if (meshId !in current) {
                    RigRefusal.found(meshId in knownMeshes, "mesh:$meshId") { "Mesh not found: $meshId" }
                }
                next[meshId] = code
            }
        }
        return next
    }

    private fun deleteTouchPolicies(current: Map<String, Int>, request: JsonObject): Map<String, Int> {
        if (request["all"]?.jsonPrimitive?.booleanOrNull == true) return emptyMap()
        val targets = LinkedHashSet<String>()
        request["mesh"]?.jsonPrimitive?.contentOrNull?.let { targets += stripMeshPrefix(it) }
        request["meshes"]?.jsonArray?.forEach { targets += stripMeshPrefix(it.jsonPrimitive.content) }
        require(targets.isNotEmpty()) { "Provide 'mesh', 'meshes', or 'all=true'" }
        val next = LinkedHashMap(current)
        targets.forEach(next::remove)
        return next
    }

    private fun parseStateMachine(obj: JsonObject): RigLogicMachine {
        val id = obj.getValue("id").jsonPrimitive.content.trim()
        require(id.isNotBlank()) { "State machine id must not be blank" }
        val states = obj.getValue("states").jsonArray.map { stEl ->
            val st = stEl.jsonObject
            val stId = st.getValue("id").jsonPrimitive.content.trim()
            val fadeIn = st["fade_in"]?.jsonPrimitive?.floatOrNull ?: st["fadeIn"]?.jsonPrimitive?.floatOrNull ?: 0.2f
            require(fadeIn.isFinite() && fadeIn >= 0f) { "State fade_in must be >= 0" }
            RigLogicState(
                id = stId,
                clipId = (st["clip_id"] ?: st["clipId"])?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                layer = st["layer"]?.jsonPrimitive?.intOrNull ?: 0,
                fadeIn = fadeIn,
                onFinish = (st["on_finish"] ?: st["onFinish"])?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                expressionId = (st["expression_id"] ?: st["expressionId"])?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                x = st["x"]?.jsonPrimitive?.floatOrNull ?: 0f,
                y = st["y"]?.jsonPrimitive?.floatOrNull ?: 0f,
            )
        }
        require(states.isNotEmpty()) { "State machine '$id' must define at least one state" }
        val stateIds = states.map { it.id }
        require(stateIds.distinct().size == stateIds.size) { "State machine '$id' contains duplicate state IDs" }
        val initial = (obj["initial_state"] ?: obj["initialState"])?.jsonPrimitive?.contentOrNull?.trim()
            ?: states.first().id
        require(initial in stateIds) { "State machine '$id' initial_state '$initial' is not in states $stateIds" }
        for (st in states) {
            if (st.onFinish != null) {
                require(st.onFinish in stateIds) {
                    "State '${st.id}' in machine '$id' references unknown on_finish state '${st.onFinish}'"
                }
            }
        }
        return RigLogicMachine(id = id, initialState = initial, states = states)
    }

    private fun parseLogicNode(obj: JsonObject): RigLogicNode {
        val id = obj.getValue("id").jsonPrimitive.content.trim()
        val kind = obj.getValue("kind").jsonPrimitive.content.trim()
        require(LogicGraphModel.let { io.github.psd2live.core.graph.LogicNodeKind.entries.any { k -> k.id == kind } }) {
            "Unknown logic node kind '$kind'"
        }
        return RigLogicNode(
            id = id,
            kind = kind,
            x = obj["x"]?.jsonPrimitive?.floatOrNull ?: 0f,
            y = obj["y"]?.jsonPrimitive?.floatOrNull ?: 0f,
            collapsed = obj["collapsed"]?.jsonPrimitive?.booleanOrNull ?: false,
            muted = obj["muted"]?.jsonPrimitive?.booleanOrNull ?: false,
            config = obj["config"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
            defaults = obj["defaults"]?.jsonObject?.mapValues { it.value.jsonPrimitive.float }.orEmpty(),
        )
    }

    private fun parseLogicLink(obj: JsonObject): RigLogicLink {
        val fromNode = requireNotNull(obj["from_node"] ?: obj["fromNode"]) { "Logic link requires 'from_node'" }.jsonPrimitive.content.trim()
        val fromSocket = requireNotNull(obj["from_socket"] ?: obj["fromSocket"]) { "Logic link requires 'from_socket'" }.jsonPrimitive.content.trim()
        val toNode = requireNotNull(obj["to_node"] ?: obj["toNode"]) { "Logic link requires 'to_node'" }.jsonPrimitive.content.trim()
        val toSocket = requireNotNull(obj["to_socket"] ?: obj["toSocket"]) { "Logic link requires 'to_socket'" }.jsonPrimitive.content.trim()
        return RigLogicLink(fromNode = fromNode, fromSocket = fromSocket, toNode = toNode, toSocket = toSocket)
    }

    private fun toIrMachines(machines: List<RigLogicMachine>): List<StateMachineIR> = machines.map { sm ->
        StateMachineIR(
            id = sm.id,
            initialState = sm.initialState,
            states = sm.states.map { st ->
                SmStateIR(
                    id = st.id,
                    clip = st.clipId,
                    layer = st.layer,
                    fadeIn = st.fadeIn,
                    onFinish = st.onFinish,
                    expression = st.expressionId,
                )
            },
        )
    }

    fun buildAndValidateLogicGraph(existing: RigLogicGraphEdit?, request: JsonObject): Pair<RigLogicGraphEdit, LogicGraphScript.CompileResult> {
        val replace = request["replace"]?.jsonPrimitive?.booleanOrNull == true
        val base = if (replace) null else existing
        val machines = request["machines"]?.jsonArray?.map { parseStateMachine(it.jsonObject) }
            ?: base?.machines.orEmpty()
        require(machines.map { it.id }.distinct().size == machines.size) { "Duplicate state machine IDs" }

        val hasScript = "script" in request && request["script"] !is JsonNull
        val hasNodes = "nodes" in request && request["nodes"] !is JsonNull
        val hasLinks = "links" in request && request["links"] !is JsonNull

        val explicitNodes = if (hasNodes) request.getValue("nodes").jsonArray.map { parseLogicNode(it.jsonObject) } else null
        if (explicitNodes != null) {
            require(explicitNodes.map { it.id }.distinct().size == explicitNodes.size) { "Duplicate logic node IDs" }
        }
        val explicitLinks = if (hasLinks) request.getValue("links").jsonArray.map { parseLogicLink(it.jsonObject) } else null

        val edit = when {
            hasScript && explicitNodes != null -> {
                val script = request.getValue("script").jsonPrimitive.content
                val links = explicitLinks ?: base?.links.orEmpty()
                RigLogicGraphEdit(script = script, machines = machines, nodes = explicitNodes, links = links)
            }
            hasScript -> {
                val script = request.getValue("script").jsonPrimitive.content
                val compileCheck = LogicGraphScript.compile(script, toIrMachines(machines))
                require(compileCheck.errors.isEmpty()) {
                    "Logic graph script compilation failed: ${compileCheck.errors.joinToString("; ")}"
                }
                val lifted = if (script.isBlank()) {
                    LogicGraphDocument(nodes = emptyList(), links = emptyList(), machines = machines)
                } else {
                    LogicGraphModel.fromIr(compileCheck.graph, machines, base?.nodes.orEmpty())
                }
                RigLogicGraphEdit(script = script, machines = machines, nodes = lifted.nodes, links = lifted.links)
            }
            explicitNodes != null || explicitLinks != null -> {
                val nodes = explicitNodes ?: base?.nodes.orEmpty()
                val nodeIds = nodes.mapTo(HashSet()) { it.id }
                val links = (explicitLinks ?: base?.links.orEmpty()).also { list ->
                    for (l in list) {
                        require(l.fromNode in nodeIds && l.toNode in nodeIds) {
                            "Logic link references unknown node (${l.fromNode} -> ${l.toNode})"
                        }
                    }
                }
                val doc = LogicGraphDocument(nodes = nodes, links = links, machines = machines)
                doc.toEdit()
            }
            else -> {
                val script = base?.script.orEmpty()
                RigLogicGraphEdit(
                    script = script,
                    machines = machines,
                    nodes = base?.nodes.orEmpty(),
                    links = base?.links.orEmpty(),
                )
            }
        }

        val compiled = LogicGraphScript.compile(edit.script, toIrMachines(edit.machines))
        require(compiled.errors.isEmpty()) {
            "Logic graph script compilation failed: ${compiled.errors.joinToString("; ")}"
        }
        return edit to compiled
    }

    private fun putLogicGraph(existing: RigLogicGraphEdit?, request: JsonObject): RigLogicGraphEdit =
        buildAndValidateLogicGraph(existing, request).first

    private fun putLogicMachine(existing: RigLogicGraphEdit?, request: JsonObject): RigLogicGraphEdit {
        val machine = parseStateMachine(request)
        val current = existing ?: RigLogicGraphEdit()
        val idx = current.machines.indexOfFirst { it.id == machine.id }
        val nextMachines = if (idx >= 0) {
            current.machines.mapIndexed { i, m -> if (i == idx) machine else m }
        } else {
            current.machines + machine
        }
        // Optional convenience transitions: append or update `if (<cond>) { state.<id> = "<to>"; }` lines when supplied.
        val transitions = request["transitions"]?.jsonArray?.map { trEl ->
            val tr = trEl.jsonObject
            val to = tr.getValue("to").jsonPrimitive.content.trim()
            require(machine.states.any { it.id == to }) {
                "Transition target state '$to' does not exist in state machine '${machine.id}'"
            }
            val from = tr["from"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            if (from != null) {
                require(machine.states.any { it.id == from }) {
                    "Transition source state '$from' does not exist in state machine '${machine.id}'"
                }
            }
            val cond = tr.getValue("condition").jsonPrimitive.content.trim()
            require(cond.isNotEmpty()) { "Transition condition must not be empty" }
            Triple(from, to, cond)
        }
        var script = current.script
        if (transitions != null) {
            // Strip previous `state.<machine.id> =` transition lines before appending the updated set.
            val targetPattern = Regex("""\bstate\.${Regex.escape(machine.id)}\s*=""")
            val keptLines = script.lines().filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("if") && targetPattern.containsMatchIn(trimmed)
            }.filter { it.isNotBlank() }
            val trLines = transitions.map { (from, to, cond) ->
                val fullCond = if (from == null) cond else "(state_is(\"${machine.id}\", \"$from\") && ($cond))"
                "if ($fullCond) { state.${machine.id} = \"$to\"; }"
            }
            script = (keptLines + trLines).joinToString("\n")
        }
        val compiled = LogicGraphScript.compile(script, toIrMachines(nextMachines))
        require(compiled.errors.isEmpty()) {
            "Logic graph compilation failed after updating state machine '${machine.id}': ${compiled.errors.joinToString("; ")}"
        }
        val lifted = if (script.isBlank()) {
            LogicGraphDocument(emptyList(), emptyList(), nextMachines)
        } else {
            LogicGraphModel.fromIr(compiled.graph, nextMachines, current.nodes)
        }
        return RigLogicGraphEdit(
            script = script,
            machines = nextMachines,
            nodes = if (transitions != null) lifted.nodes else current.nodes,
            links = if (transitions != null) lifted.links else current.links,
        )
    }

    private fun parseColliderMode(value: JsonElement?, fallback: Int): Int {
        if (value == null || value is JsonNull) return fallback
        val prim = value.jsonPrimitive
        prim.intOrNull?.let { code ->
            require(code in 0..4) { "Collider mode code must be in 0..4" }
            return code
        }
        val word = prim.content.trim().lowercase()
        return COLLIDER_MODE_TO_CODE[word]
            ?: throw IllegalArgumentException("Unknown collider mode '$word'; expected exclude, side_envelope, one_way, contain, or force_field")
    }

    private fun putCollider(edits: RigEditOverlay, model: RigPreviewModel, request: JsonObject): List<RigCollider> {
        val currentList = edits.colliders
        val id = request.getValue("id").jsonPrimitive.content.trim()
        require(id.isNotBlank()) { "Collider id must not be blank" }
        require('#' !in id) { "Standalone collider id '$id' must not contain '#'" }
        val existing = currentList.firstOrNull { it.id == id }
        val newId = request["new_id"]?.jsonPrimitive?.contentOrNull?.trim() ?: id
        require(newId.isNotBlank() && '#' !in newId) { "Standalone collider new_id must not be blank or contain '#'" }
        RigRefusal.free(newId == id || currentList.none { it.id == newId }, "collider:$newId") {
            "Collider ID already exists: $newId"
        }

        val unbind = request["unbind"]?.jsonPrimitive?.booleanOrNull == true
        val hasMesh = "mesh" in request
        val hasDeformer = "deformer" in request
        require(!(hasMesh && request["mesh"] !is JsonNull && hasDeformer && request["deformer"] !is JsonNull)) {
            "Collider cannot bind to both 'mesh' and 'deformer'"
        }

        val meshVertices = knownMeshVertexCounts(model)
        val deformers = knownDeformerIds(model)

        var meshId: String? = existing?.meshId
        var deformerId: String? = existing?.deformerId
        if (unbind) {
            meshId = null
            deformerId = null
        } else {
            if (hasMesh) {
                val raw = request["mesh"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
                meshId = raw?.let(::stripMeshPrefix)
                if (meshId != null) deformerId = null
            }
            if (hasDeformer) {
                val raw = request["deformer"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
                deformerId = raw?.let(::stripDeformerPrefix)
                if (deformerId != null) meshId = null
            }
        }

        val vertexA = request["vertex_a"]?.jsonPrimitive?.intOrNull ?: existing?.vertexA ?: 0
        val vertexB = request["vertex_b"]?.jsonPrimitive?.intOrNull
            ?: (if ("vertex_a" in request && existing == null) vertexA else existing?.vertexB ?: vertexA)

        if (meshId != null) {
            val vCount = meshVertices[meshId]
            RigRefusal.found(vCount != null, "mesh:$meshId") { "Mesh not found: $meshId" }
            require(vertexA in 0 until vCount!! && vertexB in 0 until vCount) {
                "Collider vertices ($vertexA, $vertexB) out of range for mesh '$meshId' (vertexCount=$vCount)"
            }
        }
        if (deformerId != null && existing?.deformerId != deformerId) {
            RigRefusal.found(deformerId in deformers, "deformer:$deformerId") { "Deformer or bone not found: $deformerId" }
        }

        val ax = request["ax"]?.jsonPrimitive?.floatOrNull ?: existing?.ax ?: 0f
        val ay = request["ay"]?.jsonPrimitive?.floatOrNull ?: existing?.ay ?: 0f
        val bx = request["bx"]?.jsonPrimitive?.floatOrNull ?: existing?.bx ?: ax
        val by = request["by"]?.jsonPrimitive?.floatOrNull ?: existing?.by ?: ay

        val radiusA = request["radius_a"]?.jsonPrimitive?.floatOrNull
            ?: request["radius"]?.jsonPrimitive?.floatOrNull
            ?: existing?.radiusA
            ?: throw IllegalArgumentException("A new collider requires 'radius_a' (or 'radius')")
        val radiusB = request["radius_b"]?.jsonPrimitive?.floatOrNull
            ?: when {
                "radius" in request && "radius_a" !in request -> radiusA
                ("radius_a" in request || "radius" in request) && existing == null -> radiusA
                else -> existing?.radiusB ?: radiusA
            }

        val defaultCapsule = (meshId != null && vertexA != vertexB) || ax != bx || ay != by || radiusA != radiusB
        val capsule = request["capsule"]?.jsonPrimitive?.booleanOrNull ?: existing?.capsule ?: defaultCapsule
        val pairAnchors = if (meshId != null) {
            val canvasMesh = io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig(model.rig.puppet)
                .drawables.firstOrNull { it.id.raw == meshId }?.mesh
            canvasMesh?.let { io.github.psd2live.core.MeshSpatialResampler.captureVertexPairAnchors(vertexA, vertexB, it.positions) }
        } else null

        val updated = RigCollider(
            id = newId,
            capsule = capsule,
            deformerId = deformerId,
            meshId = meshId,
            vertexA = if (meshId != null) vertexA else 0,
            vertexB = if (meshId != null) vertexB else 0,
            ax = ax,
            ay = ay,
            bx = bx,
            by = by,
            radiusA = radiusA,
            radiusB = radiusB,
            friction = request["friction"]?.jsonPrimitive?.floatOrNull ?: existing?.friction ?: 0f,
            mode = parseColliderMode(request["mode"], existing?.mode ?: 0),
            stiffness = request["stiffness"]?.jsonPrimitive?.floatOrNull ?: existing?.stiffness ?: 1f,
            restitution = request["restitution"]?.jsonPrimitive?.floatOrNull ?: existing?.restitution ?: 0f,
            normalAngle = request["normal_angle"]?.jsonPrimitive?.floatOrNull ?: existing?.normalAngle ?: 90f,
            openArcStart = request["open_arc_start"]?.jsonPrimitive?.floatOrNull ?: existing?.openArcStart ?: 0f,
            openArcSweep = request["open_arc_sweep"]?.jsonPrimitive?.floatOrNull ?: existing?.openArcSweep ?: 0f,
            inside = request["inside"]?.jsonPrimitive?.booleanOrNull ?: existing?.inside ?: false,
            simIds = request["sim_ids"]?.jsonArray?.map { it.jsonPrimitive.content.trim() }?.filter(String::isNotEmpty)?.distinct()
                ?: existing?.simIds.orEmpty(),
            anchorAX = pairAnchors?.get(0),
            anchorAY = pairAnchors?.get(1),
            anchorBX = pairAnchors?.get(2),
            anchorBY = pairAnchors?.get(3),
        )
        return if (existing != null) {
            currentList.map { if (it.id == id) updated else it }
        } else {
            currentList + updated
        }
    }

    private fun putMeshCollider(currentList: List<RigMeshCollider>, model: RigPreviewModel, request: JsonObject): List<RigMeshCollider> {
        val meshId = stripMeshPrefix(request.getValue("mesh").jsonPrimitive.content)
        val existing = currentList.firstOrNull { it.meshId == meshId }
        if (existing == null) {
            val meshVertices = knownMeshVertexCounts(model)
            RigRefusal.found(meshId in meshVertices, "mesh:$meshId") { "Mesh not found: $meshId" }
        }
        val updated = RigMeshCollider(
            meshId = meshId,
            friction = request["friction"]?.jsonPrimitive?.floatOrNull ?: existing?.friction ?: 0.2f,
            margin = request["margin"]?.jsonPrimitive?.floatOrNull ?: existing?.margin ?: 1.0f,
            mode = parseColliderMode(request["mode"], existing?.mode ?: 0),
            extendTop = request["extend_top"]?.jsonPrimitive?.floatOrNull ?: existing?.extendTop ?: 0f,
            extendBottom = request["extend_bottom"]?.jsonPrimitive?.floatOrNull ?: existing?.extendBottom ?: 0f,
            extendLeft = request["extend_left"]?.jsonPrimitive?.floatOrNull ?: existing?.extendLeft ?: 0f,
            extendRight = request["extend_right"]?.jsonPrimitive?.floatOrNull ?: existing?.extendRight ?: 0f,
            stiffness = request["stiffness"]?.jsonPrimitive?.floatOrNull ?: existing?.stiffness ?: 1f,
            restitution = request["restitution"]?.jsonPrimitive?.floatOrNull ?: existing?.restitution ?: 0f,
            normalAngle = request["normal_angle"]?.jsonPrimitive?.floatOrNull ?: existing?.normalAngle ?: 90f,
            simIds = request["sim_ids"]?.jsonArray?.map { it.jsonPrimitive.content.trim() }?.filter(String::isNotEmpty)?.distinct()
                ?: existing?.simIds.orEmpty(),
            openEdges = (request["open_edges"]?.jsonArray?.map { it.jsonPrimitive.int }?.distinct()?.sorted()
                ?: existing?.openEdges.orEmpty()),
            inside = request["inside"]?.jsonPrimitive?.booleanOrNull ?: existing?.inside ?: false,
            openEdgeAnchors = run {
                val nextOpen = request["open_edges"]?.jsonArray?.map { it.jsonPrimitive.int }?.distinct()?.sorted()
                    ?: existing?.openEdges.orEmpty()
                if (nextOpen.isEmpty()) emptyList() else {
                    val canvasMesh = io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig(model.rig.puppet)
                        .drawables.firstOrNull { it.id.raw == meshId }?.mesh
                    if (canvasMesh != null) io.github.psd2live.core.MeshSpatialResampler.captureOpenEdgeAnchors(nextOpen, canvasMesh.positions, canvasMesh.indices)
                    else existing?.openEdgeAnchors.orEmpty()
                }
            },
        )
        return if (existing != null) {
            currentList.map { if (it.meshId == meshId) updated else it }
        } else {
            currentList + updated
        }
    }

    // --- Read / Serialization Helpers ---------------------------------------------------------------------------------

    fun listSurfacesJson(edits: RigEditOverlay, model: RigPreviewModel?): JsonArray {
        val meshes = model?.let(::knownMeshVertexCounts)?.keys
        return JsonArray(edits.dynamicSurfaces.map { s ->
            buildJsonObject {
                put("id", s.id)
                put("mesh", "mesh:${s.meshId}")
                put("present", meshes == null || s.meshId in meshes)
                putJsonArray("tl") { add(s.tlU); add(s.tlV) }
                putJsonArray("tr") { add(s.trU); add(s.trV) }
                putJsonArray("br") { add(s.brU); add(s.brV) }
                putJsonArray("bl") { add(s.blU); add(s.blV) }
            }
        })
    }

    fun listTouchPoliciesJson(edits: RigEditOverlay, model: RigPreviewModel?): JsonArray {
        val meshes = model?.let(::knownMeshVertexCounts)?.keys
        return JsonArray(edits.touchPolicies.entries.sortedBy { it.key }.map { (meshId, code) ->
            buildJsonObject {
                put("mesh", "mesh:$meshId")
                put("policy", policyName(code))
                put("code", code)
                put("present", meshes == null || meshId in meshes)
            }
        })
    }

    fun listCollidersJson(edits: RigEditOverlay, model: RigPreviewModel?): JsonArray {
        val meshes = model?.let(::knownMeshVertexCounts)
        val deformers = model?.let(::knownDeformerIds)
        return JsonArray(edits.colliders.map { c ->
            val present = when {
                c.meshId != null -> meshes == null || (meshes[c.meshId] ?: 0) > maxOf(c.vertexA, c.vertexB)
                c.deformerId != null -> deformers == null || c.deformerId in deformers
                else -> true
            }
            buildJsonObject {
                put("id", c.id)
                put("capsule", c.capsule)
                put("binding", when {
                    c.meshId != null -> "mesh"
                    c.deformerId != null -> "deformer"
                    else -> "canvas"
                })
                c.meshId?.let { put("mesh", "mesh:$it"); put("vertex_a", c.vertexA); put("vertex_b", c.vertexB) }
                c.deformerId?.let { put("deformer", it) }
                put("present", present)
                put("ax", c.ax); put("ay", c.ay); put("bx", c.bx); put("by", c.by)
                put("radius_a", c.radiusA); put("radius_b", c.radiusB)
                put("friction", c.friction)
                put("mode", colliderModeName(c.mode))
                put("stiffness", c.stiffness)
                put("restitution", c.restitution)
                put("normal_angle", c.normalAngle)
                put("open_arc_start", c.openArcStart)
                put("open_arc_sweep", c.openArcSweep)
                put("inside", c.inside)
                putJsonArray("sim_ids") { c.simIds.forEach { add(it) } }
            }
        })
    }

    fun listMeshCollidersJson(edits: RigEditOverlay, model: RigPreviewModel?): JsonArray {
        val meshes = model?.let(::knownMeshVertexCounts)?.keys
        return JsonArray(edits.meshColliders.map { mc ->
            buildJsonObject {
                put("mesh", "mesh:${mc.meshId}")
                put("present", meshes == null || mc.meshId in meshes)
                put("friction", mc.friction)
                put("margin", mc.margin)
                put("mode", colliderModeName(mc.mode))
                put("extend_top", mc.extendTop)
                put("extend_bottom", mc.extendBottom)
                put("extend_left", mc.extendLeft)
                put("extend_right", mc.extendRight)
                put("stiffness", mc.stiffness)
                put("restitution", mc.restitution)
                put("normal_angle", mc.normalAngle)
                putJsonArray("sim_ids") { mc.simIds.forEach { add(it) } }
                putJsonArray("open_edges") { mc.openEdges.forEach { add(it) } }
                put("inside", mc.inside)
            }
        })
    }

    fun formatOp(op: GraphOpIR): String = when (op) {
        is GraphOpIR.Const -> "r${op.dst} = const(${op.value})"
        is GraphOpIR.ReadTime -> "r${op.dst} = time"
        is GraphOpIR.ReadDt -> "r${op.dst} = dt"
        is GraphOpIR.ReadInput -> "r${op.dst} = input[${op.slot}]"
        is GraphOpIR.ReadParam -> "r${op.dst} = param.${op.param}"
        is GraphOpIR.ReadState -> "r${op.dst} = state_is(sm=${op.sm}, state=${op.state})"
        is GraphOpIR.ReadStateTime -> "r${op.dst} = state_time(sm=${op.sm})"
        is GraphOpIR.Add -> "r${op.dst} = r${op.a} + r${op.b}"
        is GraphOpIR.Sub -> "r${op.dst} = r${op.a} - r${op.b}"
        is GraphOpIR.Mul -> "r${op.dst} = r${op.a} * r${op.b}"
        is GraphOpIR.Div -> "r${op.dst} = r${op.a} / r${op.b}"
        is GraphOpIR.Neg -> "r${op.dst} = -r${op.a}"
        is GraphOpIR.Abs -> "r${op.dst} = abs(r${op.a})"
        is GraphOpIR.Min -> "r${op.dst} = min(r${op.a}, r${op.b})"
        is GraphOpIR.Max -> "r${op.dst} = max(r${op.a}, r${op.b})"
        is GraphOpIR.Clamp -> "r${op.dst} = clamp(r${op.x}, r${op.lo}, r${op.hi})"
        is GraphOpIR.Mix -> "r${op.dst} = mix(r${op.a}, r${op.b}, r${op.t})"
        is GraphOpIR.Smoothstep -> "r${op.dst} = smoothstep(r${op.edge0}, r${op.edge1}, r${op.x})"
        is GraphOpIR.Sin -> "r${op.dst} = sin(r${op.a})"
        is GraphOpIR.Cos -> "r${op.dst} = cos(r${op.a})"
        is GraphOpIR.Sqrt -> "r${op.dst} = sqrt(r${op.a})"
        is GraphOpIR.Lt -> "r${op.dst} = r${op.a} < r${op.b}"
        is GraphOpIR.Le -> "r${op.dst} = r${op.a} <= r${op.b}"
        is GraphOpIR.Gt -> "r${op.dst} = r${op.a} > r${op.b}"
        is GraphOpIR.Ge -> "r${op.dst} = r${op.a} >= r${op.b}"
        is GraphOpIR.And -> "r${op.dst} = r${op.a} && r${op.b}"
        is GraphOpIR.Or -> "r${op.dst} = r${op.a} || r${op.b}"
        is GraphOpIR.Not -> "r${op.dst} = !r${op.a}"
        is GraphOpIR.Select -> "r${op.dst} = select(r${op.cond}, r${op.tVal}, r${op.fVal})"
        is GraphOpIR.SmoothDamp -> "r${op.dst} = smooth_damp(r${op.target}, r${op.smoothTime}) [slot ${op.stateSlot}]"
        is GraphOpIR.Spring -> "r${op.dst} = spring(r${op.target}, r${op.stiffness}, r${op.damping}) [slot ${op.stateSlot}]"
        is GraphOpIR.WriteParam -> "write_param(${op.param}, src=r${op.src}, weight=r${op.weight}, mode=${op.mode.name.lowercase()})"
        is GraphOpIR.SetExpression -> "set_expression(${op.expression}, active=r${op.active})"
    }

    fun logicGraphJson(edit: RigLogicGraphEdit?): JsonObject {
        val current = edit ?: RigLogicGraphEdit()
        val compiled = LogicGraphScript.compile(current.script, toIrMachines(current.machines))
        val ir = compiled.graph
        return buildJsonObject {
            put("empty", current.isEmpty)
            put("script", current.script)
            putJsonArray("machines") {
                for (sm in current.machines) {
                    add(buildJsonObject {
                        put("id", sm.id)
                        put("initial_state", sm.initialState)
                        putJsonArray("states") {
                            for (st in sm.states) {
                                add(buildJsonObject {
                                    put("id", st.id)
                                    st.clipId?.let { put("clip_id", it) }
                                    put("layer", st.layer)
                                    put("fade_in", st.fadeIn)
                                    st.onFinish?.let { put("on_finish", it) }
                                    st.expressionId?.let { put("expression_id", it) }
                                    put("x", st.x)
                                    put("y", st.y)
                                })
                            }
                        }
                    })
                }
            }
            putJsonArray("nodes") {
                for (n in current.nodes) {
                    add(buildJsonObject {
                        put("id", n.id)
                        put("kind", n.kind)
                        put("x", n.x)
                        put("y", n.y)
                        put("collapsed", n.collapsed)
                        put("muted", n.muted)
                        putJsonObject("config") { n.config.forEach { (k, v) -> put(k, v) } }
                        putJsonObject("defaults") { n.defaults.forEach { (k, v) -> put(k, v) } }
                    })
                }
            }
            putJsonArray("links") {
                for (l in current.links) {
                    add(buildJsonObject {
                        put("from_node", l.fromNode)
                        put("from_socket", l.fromSocket)
                        put("to_node", l.toNode)
                        put("to_socket", l.toSocket)
                    })
                }
            }
            putJsonObject("compiled") {
                put("valid", compiled.errors.isEmpty())
                putJsonArray("errors") { compiled.errors.forEach { add(it) } }
                put("register_count", ir.registerCount)
                put("state_slots", ir.stateSlots)
                putJsonArray("inputs") { ir.inputs.forEach { add(it.name) } }
                put("op_count", ir.ops.size)
                put("machine_count", ir.machines.size)
                put("transition_count", ir.machines.sumOf { it.transitions.size })
            }
        }
    }

    fun compilePreviewJson(request: JsonObject): JsonObject {
        val machines = request["machines"]?.jsonArray?.map { parseStateMachine(it.jsonObject) }.orEmpty()
        val hasNodes = "nodes" in request && request["nodes"] !is JsonNull
        val script = if ("script" in request && request["script"] !is JsonNull) {
            request.getValue("script").jsonPrimitive.content
        } else if (hasNodes) {
            val nodes = request.getValue("nodes").jsonArray.map { parseLogicNode(it.jsonObject) }
            val links = request["links"]?.jsonArray?.map { parseLogicLink(it.jsonObject) }.orEmpty()
            LogicGraphDocument(nodes = nodes, links = links, machines = machines).toScript()
        } else {
            ""
        }
        val res = LogicGraphScript.compile(script, toIrMachines(machines))
        val ir = res.graph
        return buildJsonObject {
            put("valid", res.errors.isEmpty())
            putJsonArray("errors") { res.errors.forEach { add(it) } }
            put("canonical_script", if (res.errors.isEmpty()) LogicGraphScript.toScript(ir) else script)
            put("register_count", ir.registerCount)
            put("state_slots", ir.stateSlots)
            putJsonArray("inputs") { ir.inputs.forEach { add(it.name) } }
            putJsonArray("ops") { ir.ops.forEach { add(formatOp(it)) } }
            putJsonArray("machines") {
                for (sm in ir.machines) {
                    add(buildJsonObject {
                        put("id", sm.id)
                        put("initial_state", sm.initialState)
                        putJsonArray("states") { sm.states.forEach { add(it.id) } }
                        putJsonArray("transitions") {
                            for (tr in sm.transitions) {
                                add(buildJsonObject {
                                    tr.from?.let { put("from", it) }
                                    put("to", tr.to)
                                    put("cond_reg", tr.condReg)
                                    put("priority", tr.priority)
                                    put("fade_time", tr.fadeTime)
                                })
                            }
                        }
                    })
                }
            }
        }
    }
}

object WorkspaceRuntimeExtensionSchemas {
    private val s = WorkspaceResultSchema
    private val uvPair = s.vector(2)
    private val policyEnum = s.choices("passthrough", "interactive", "occluder", "default")
    private val colliderModeEnum = s.choices("exclude", "side_envelope", "one_way", "one_way_floor", "contain", "force_field")

    private val stateNodeInput = s.obj(
        mapOf(
            "id" to s.handle(),
            "clip_id" to s.nullable(s.string()),
            "clipId" to s.nullable(s.string()),
            "layer" to s.integer(0),
            "fade_in" to s.number(0),
            "fadeIn" to s.number(0),
            "on_finish" to s.nullable(s.string()),
            "onFinish" to s.nullable(s.string()),
            "expression_id" to s.nullable(s.string()),
            "expressionId" to s.nullable(s.string()),
            "x" to s.number(),
            "y" to s.number(),
        ),
        setOf("id"),
    )

    private val machineInput = s.obj(
        mapOf(
            "id" to s.handle(),
            "initial_state" to s.handle(),
            "initialState" to s.handle(),
            "states" to s.array(stateNodeInput, 1, 256),
        ),
        setOf("id", "states"),
    )

    private val transitionRuleInput = s.obj(
        mapOf(
            "from" to s.nullable(s.string()),
            "to" to s.handle(),
            "condition" to s.handle(),
        ),
        setOf("to", "condition"),
    )

    private val logicNodeInput = s.obj(
        mapOf(
            "id" to s.handle(),
            "kind" to s.choices(*io.github.psd2live.core.graph.LogicNodeKind.entries.map { it.id }.toTypedArray()),
            "x" to s.number(),
            "y" to s.number(),
            "collapsed" to s.boolean(),
            "muted" to s.boolean(),
            "config" to s.dictionary(s.string()),
            "defaults" to s.dictionary(s.number()),
        ),
        setOf("id", "kind"),
    )

    private val logicLinkInput = s.obj(
        mapOf(
            "from_node" to s.handle(),
            "from_socket" to s.handle(),
            "to_node" to s.handle(),
            "to_socket" to s.handle(),
            "fromNode" to s.handle(),
            "fromSocket" to s.handle(),
            "toNode" to s.handle(),
            "toSocket" to s.handle(),
        ),
        emptySet(),
    )

    fun request(operation: String): JsonObject = when (operation) {
        WorkspaceRuntimeExtensionEdits.SURFACE_PUT -> s.obj(
            mapOf(
                "id" to s.handle(),
                "new_id" to s.handle(),
                "mesh" to s.handle(),
                "tl" to uvPair, "tr" to uvPair, "br" to uvPair, "bl" to uvPair,
                "tl_u" to s.number(), "tl_v" to s.number(),
                "tr_u" to s.number(), "tr_v" to s.number(),
                "br_u" to s.number(), "br_v" to s.number(),
                "bl_u" to s.number(), "bl_v" to s.number(),
            ),
            setOf("id"),
        )
        WorkspaceRuntimeExtensionEdits.SURFACE_DELETE -> s.obj(mapOf("id" to s.handle()))
        WorkspaceRuntimeExtensionEdits.TOUCH_PUT -> s.obj(
            mapOf(
                "mesh" to s.handle(),
                "meshes" to s.array(s.handle(), 1, Int.MAX_VALUE),
                "policy" to policyEnum,
                "policies" to s.dictionary(policyEnum),
            ),
            emptySet(),
        )
        WorkspaceRuntimeExtensionEdits.TOUCH_DELETE -> s.obj(
            mapOf(
                "mesh" to s.handle(),
                "meshes" to s.array(s.handle(), 1, Int.MAX_VALUE),
                "all" to s.boolean(),
            ),
            emptySet(),
        )
        WorkspaceRuntimeExtensionEdits.GRAPH_PUT -> s.obj(
            mapOf(
                "script" to s.string(),
                "machines" to s.array(machineInput),
                "nodes" to s.array(logicNodeInput),
                "links" to s.array(logicLinkInput),
                "replace" to s.boolean(),
            ),
            emptySet(),
        )
        WorkspaceRuntimeExtensionEdits.GRAPH_MACHINE_PUT -> s.obj(
            mapOf(
                "id" to s.handle(),
                "initial_state" to s.handle(),
                "initialState" to s.handle(),
                "states" to s.array(stateNodeInput, 1, 256),
                "transitions" to s.array(transitionRuleInput),
            ),
            setOf("id", "states"),
        )
        WorkspaceRuntimeExtensionEdits.GRAPH_MACHINE_DELETE -> s.obj(mapOf("id" to s.handle()))
        WorkspaceRuntimeExtensionEdits.GRAPH_CLEAR -> s.obj(emptyMap())
        WorkspaceRuntimeExtensionEdits.COLLIDER_PUT -> s.obj(
            mapOf(
                "id" to s.handle(),
                "new_id" to s.handle(),
                "capsule" to s.boolean(),
                "mesh" to s.nullable(s.handle()),
                "deformer" to s.nullable(s.handle()),
                "unbind" to s.boolean(),
                "vertex_a" to s.integer(0),
                "vertex_b" to s.integer(0),
                "ax" to s.number(), "ay" to s.number(),
                "bx" to s.number(), "by" to s.number(),
                "radius" to s.number(),
                "radius_a" to s.number(),
                "radius_b" to s.number(),
                "friction" to s.number(0, 1),
                "mode" to colliderModeEnum,
                "stiffness" to s.number(0.05, 1),
                "restitution" to s.number(0, 1),
                "normal_angle" to s.number(),
                "open_arc_start" to s.number(),
                "open_arc_sweep" to s.number(0, 360),
                "inside" to s.boolean(),
                "sim_ids" to s.array(s.handle()),
            ),
            setOf("id"),
        )
        WorkspaceRuntimeExtensionEdits.COLLIDER_DELETE -> s.obj(mapOf("id" to s.handle()))
        WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_PUT -> s.obj(
            mapOf(
                "mesh" to s.handle(),
                "friction" to s.number(0, 1),
                "margin" to s.number(0),
                "mode" to colliderModeEnum,
                "extend_top" to s.number(),
                "extend_bottom" to s.number(),
                "extend_left" to s.number(),
                "extend_right" to s.number(),
                "stiffness" to s.number(0.05, 1),
                "restitution" to s.number(0, 1),
                "normal_angle" to s.number(),
                "sim_ids" to s.array(s.handle()),
                "open_edges" to s.array(s.integer(0)),
                "inside" to s.boolean(),
            ),
            setOf("mesh"),
        )
        WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_DELETE -> s.obj(mapOf("mesh" to s.handle()))
        else -> error("Unknown runtime extension operation: $operation")
    }

    val mutationResult = s.obj(s.identity + mapOf("applied" to s.boolean(), "changed" to s.array(s.handle())), s.identity.keys)

    val surfaceItem = s.obj(
        mapOf(
            "id" to s.handle(),
            "mesh" to s.handle(),
            "present" to s.boolean(),
            "tl" to uvPair, "tr" to uvPair, "br" to uvPair, "bl" to uvPair,
        ),
    )
    val surfaceListResult = s.obj(
        mapOf("project_id" to s.nullable(s.handle()), "state" to s.handle(), "surfaces" to s.array(surfaceItem)),
        setOf("state", "surfaces"),
    )

    val touchItem = s.obj(
        mapOf(
            "mesh" to s.handle(),
            "policy" to s.choices("passthrough", "interactive", "occluder"),
            "code" to s.integer(0, 2),
            "present" to s.boolean(),
        ),
    )
    val touchListResult = s.obj(
        mapOf("project_id" to s.nullable(s.handle()), "state" to s.handle(), "policies" to s.array(touchItem)),
        setOf("state", "policies"),
    )

    val colliderItem = s.obj(
        mapOf(
            "id" to s.handle(),
            "capsule" to s.boolean(),
            "binding" to s.choices("mesh", "deformer", "canvas"),
            "mesh" to s.handle(),
            "vertex_a" to s.integer(0),
            "vertex_b" to s.integer(0),
            "deformer" to s.handle(),
            "present" to s.boolean(),
            "ax" to s.number(), "ay" to s.number(), "bx" to s.number(), "by" to s.number(),
            "radius_a" to s.number(), "radius_b" to s.number(),
            "friction" to s.number(0, 1),
            "mode" to s.choices("exclude", "side_envelope", "one_way", "contain", "force_field"),
            "stiffness" to s.number(0.05, 1),
            "restitution" to s.number(0, 1),
            "normal_angle" to s.number(),
            "open_arc_start" to s.number(),
            "open_arc_sweep" to s.number(0, 360),
            "inside" to s.boolean(),
            "sim_ids" to s.array(s.handle()),
        ),
        setOf("id", "capsule", "binding", "present", "ax", "ay", "bx", "by", "radius_a", "radius_b", "friction", "mode",
            "stiffness", "restitution", "normal_angle", "open_arc_start", "open_arc_sweep", "inside", "sim_ids"),
    )

    val meshColliderItem = s.obj(
        mapOf(
            "mesh" to s.handle(),
            "present" to s.boolean(),
            "friction" to s.number(0, 1),
            "margin" to s.number(0),
            "mode" to s.choices("exclude", "side_envelope", "one_way", "contain", "force_field"),
            "extend_top" to s.number(), "extend_bottom" to s.number(), "extend_left" to s.number(), "extend_right" to s.number(),
            "stiffness" to s.number(0.05, 1),
            "restitution" to s.number(0, 1),
            "normal_angle" to s.number(),
            "sim_ids" to s.array(s.handle()),
            "open_edges" to s.array(s.integer(0)),
            "inside" to s.boolean(),
        ),
    )

    val colliderListResult = s.obj(
        mapOf(
            "project_id" to s.nullable(s.handle()),
            "state" to s.handle(),
            "colliders" to s.array(colliderItem),
            "mesh_colliders" to s.array(meshColliderItem),
        ),
        setOf("state", "colliders", "mesh_colliders"),
    )

    val logicStateOut = s.obj(
        mapOf(
            "id" to s.handle(),
            "clip_id" to s.string(),
            "layer" to s.integer(0),
            "fade_in" to s.number(0),
            "on_finish" to s.string(),
            "expression_id" to s.string(),
            "x" to s.number(),
            "y" to s.number(),
        ),
        setOf("id", "layer", "fade_in", "x", "y"),
    )
    val logicMachineOut = s.obj(mapOf("id" to s.handle(), "initial_state" to s.handle(), "states" to s.array(logicStateOut)))
    val logicNodeOut = s.obj(
        mapOf(
            "id" to s.handle(), "kind" to s.handle(), "x" to s.number(), "y" to s.number(),
            "collapsed" to s.boolean(), "muted" to s.boolean(),
            "config" to s.dictionary(s.string()), "defaults" to s.dictionary(s.number()),
        ),
    )
    val logicLinkOut = s.obj(
        mapOf("from_node" to s.handle(), "from_socket" to s.handle(), "to_node" to s.handle(), "to_socket" to s.handle()),
    )
    val compiledSummaryOut = s.obj(
        mapOf(
            "valid" to s.boolean(),
            "errors" to s.array(s.string()),
            "register_count" to s.integer(0),
            "state_slots" to s.integer(0),
            "inputs" to s.array(s.string()),
            "op_count" to s.integer(0),
            "machine_count" to s.integer(0),
            "transition_count" to s.integer(0),
        ),
    )
    val logicGraphData = mapOf(
        "empty" to s.boolean(),
        "script" to s.string(),
        "machines" to s.array(logicMachineOut),
        "nodes" to s.array(logicNodeOut),
        "links" to s.array(logicLinkOut),
        "compiled" to compiledSummaryOut,
    )
    val logicGraphGetResult = s.obj(
        mapOf("project_id" to s.nullable(s.handle()), "state" to s.handle()) + logicGraphData,
        setOf("state") + logicGraphData.keys,
    )

    val compileRequest = s.obj(
        mapOf(
            "script" to s.string(),
            "machines" to s.array(machineInput),
            "nodes" to s.array(logicNodeInput),
            "links" to s.array(logicLinkInput),
        ),
        emptySet(),
    )
    val compiledTransitionOut = s.obj(
        mapOf(
            "from" to s.string(),
            "to" to s.handle(),
            "cond_reg" to s.integer(0),
            "priority" to s.integer(),
            "fade_time" to s.number(),
        ),
        setOf("to", "cond_reg", "priority", "fade_time"),
    )
    val compiledMachineOut = s.obj(
        mapOf(
            "id" to s.handle(),
            "initial_state" to s.handle(),
            "states" to s.array(s.handle()),
            "transitions" to s.array(compiledTransitionOut),
        ),
    )
    val logicGraphCompileResult = s.obj(
        mapOf(
            "valid" to s.boolean(),
            "errors" to s.array(s.string()),
            "canonical_script" to s.string(),
            "register_count" to s.integer(0),
            "state_slots" to s.integer(0),
            "inputs" to s.array(s.string()),
            "ops" to s.array(s.string()),
            "machines" to s.array(compiledMachineOut),
        ),
    )
}

fun registerRuntimeExtensionOperations(
    registry: WorkspaceOperationRegistry,
    port: WorkspaceDocumentPort,
    read: WorkspaceReadPort,
) {
    fun withState(business: JsonObject) = JsonObject(
        business + mapOf(
            "properties" to JsonObject(business.getValue("properties").jsonObject + ("state" to WorkspaceResultSchema.handle())),
            "required" to JsonArray(business.getValue("required").jsonArray + JsonPrimitive("state")),
        ),
    )

    val mutations = listOf(
        Triple(
            WorkspaceRuntimeExtensionEdits.SURFACE_PUT,
            "Create or update an ABI 1.6 dynamic surface (SURF chunk) bound to an ArtMesh with 4-corner UV calibration. " +
                "Provide id, mesh (mesh:<id>; required on creation), optional new_id to rename, and optional corner UVs tl/tr/br/bl ([u, v]) " +
                "or tl_u..bl_v (defaults [0,0], [1,0], [1,1], [0,1]; omitted fields keep existing values).",
            false,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.SURFACE_DELETE,
            "Delete an ABI 1.6 dynamic surface (SURF chunk) by id.",
            true,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.TOUCH_PUT,
            "Set ABI 1.6 per-mesh touch policies (TOCH chunk): passthrough (0), interactive (1), occluder (2), or default (clear override). " +
                "Provide policies={mesh: policy, ...}, or mesh / meshes with policy.",
            false,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.TOUCH_DELETE,
            "Clear ABI 1.6 per-mesh touch policy overrides (TOCH chunk) for mesh, meshes, or all=true.",
            true,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.GRAPH_PUT,
            "Author or update the ABI 1.6 AOT logic graph and state machines (GRPH chunk). Accepts C/GLSL expression script " +
                "(e.g. `param.ParamAngleZ += smooth_damp(input.stroke_speed * 12.0, 0.15); if (input.tap_pulse > 0.5) { state.main = \"happy\"; }`), " +
                "machines ([{id, initial_state, states}]), and/or visual nodes + links (bidirectionally synced). Refuses invalid scripts.",
            false,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.GRAPH_MACHINE_PUT,
            "Create or update one state machine in the ABI 1.6 logic graph (GRPH chunk) without overwriting other machines: " +
                "id, initial_state, states ([{id, clip_id, layer, fade_in, on_finish, expression_id}]), and optional transitions ([{from, to, condition}]).",
            false,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.GRAPH_MACHINE_DELETE,
            "Delete a state machine by id from the ABI 1.6 logic graph (GRPH chunk).",
            true,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.GRAPH_CLEAR,
            "Clear the document's ABI 1.6 logic graph and state machines (GRPH chunk).",
            true,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.COLLIDER_PUT,
            "Create or update a standalone ABI 1.6 COLL v2 2.5D collision capsule or sphere, independent of simulation_put. " +
                "Bind to mesh (with vertex_a, vertex_b and local canvas offsets ax, ay, bx, by), to deformer (deformer/bone local coordinates), " +
                "or leave unbound in canvas space (unbind=true). Supports radius_a/radius_b, capsule, friction, mode (exclude, side_envelope, one_way, " +
                "contain, force_field), stiffness (0.05..1), restitution (0..1), normal_angle, open_arc_start/open_arc_sweep (0..360 deg), inside, and sim_ids.",
            false,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.COLLIDER_DELETE,
            "Delete a standalone ABI 1.6 COLL v2 2.5D collider by id.",
            true,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_PUT,
            "Create or update an ABI 1.6 MCOL 2D CCD ArtMesh collider on mesh (mesh:<id>): friction, margin, mode, directional extensions " +
                "(extend_top/bottom/left/right), stiffness, restitution, normal_angle, open_edges, inside, and sim_ids.",
            false,
        ),
        Triple(
            WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_DELETE,
            "Delete an ABI 1.6 MCOL ArtMesh collider by mesh (mesh:<id>).",
            true,
        ),
    )

    for ((operation, description, destructive) in mutations) {
        registry.register(
            WorkspaceOperationDefinition(
                operation,
                description,
                withState(WorkspaceRuntimeExtensionSchemas.request(operation)),
                WorkspaceOperationKind.DOCUMENT,
                batchable = true,
                destructive = destructive,
                resultSchema = WorkspaceRuntimeExtensionSchemas.mutationResult,
            ),
        ) { request, context ->
            val business = JsonObject(request - "state")
            val edit = WorkspaceDocumentOperation(operation, business)
            val result = port.applyDocumentEdits(
                request.getValue("state").jsonPrimitive.content,
                "Updated ${operation.substringBeforeLast('_').replace('_', ' ')}",
                listOf(edit),
                context.author,
            ).compact()
            val changed = when (operation) {
                WorkspaceRuntimeExtensionEdits.SURFACE_PUT, WorkspaceRuntimeExtensionEdits.SURFACE_DELETE ->
                    listOfNotNull(business["id"]?.jsonPrimitive?.contentOrNull?.trim(), business["new_id"]?.jsonPrimitive?.contentOrNull?.trim())
                        .distinct().map { "surface:$it" }
                WorkspaceRuntimeExtensionEdits.TOUCH_PUT, WorkspaceRuntimeExtensionEdits.TOUCH_DELETE -> {
                    val targets = LinkedHashSet<String>()
                    business["mesh"]?.jsonPrimitive?.contentOrNull?.trim()?.let { targets += "mesh:${it.removePrefix("mesh:")}" }
                    business["meshes"]?.jsonArray?.forEach { targets += "mesh:${it.jsonPrimitive.content.trim().removePrefix("mesh:")}" }
                    business["policies"]?.jsonObject?.keys?.forEach { targets += "mesh:${it.trim().removePrefix("mesh:")}" }
                    if (targets.isEmpty()) listOf("touch_policy:*") else targets.toList()
                }
                WorkspaceRuntimeExtensionEdits.GRAPH_PUT, WorkspaceRuntimeExtensionEdits.GRAPH_CLEAR -> listOf("logic_graph")
                WorkspaceRuntimeExtensionEdits.GRAPH_MACHINE_PUT, WorkspaceRuntimeExtensionEdits.GRAPH_MACHINE_DELETE ->
                    listOf("state_machine:${business.getValue("id").jsonPrimitive.content.trim()}")
                WorkspaceRuntimeExtensionEdits.COLLIDER_PUT, WorkspaceRuntimeExtensionEdits.COLLIDER_DELETE ->
                    listOfNotNull(business["id"]?.jsonPrimitive?.contentOrNull?.trim(), business["new_id"]?.jsonPrimitive?.contentOrNull?.trim())
                        .distinct().map { "collider:$it" }
                WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_PUT, WorkspaceRuntimeExtensionEdits.COLLIDER_MESH_DELETE ->
                    listOf("mesh_collider:${business.getValue("mesh").jsonPrimitive.content.trim().removePrefix("mesh:")}")
                else -> emptyList()
            }
            WorkspaceOperationOutput(
                if (result["applied"] == JsonPrimitive(false)) result
                else JsonObject(result + ("changed" to JsonArray(changed.map(::JsonPrimitive)))),
            )
        }
    }

    registry.register(
        WorkspaceOperationDefinition(
            WorkspaceRuntimeExtensionEdits.SURFACE_LIST,
            "List all ABI 1.6 dynamic surfaces (SURF chunk) with their bound ArtMeshes, presence status, and 4-corner UVs.",
            WorkspaceResultSchema.obj(emptyMap()),
            WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceRuntimeExtensionSchemas.surfaceListResult,
        ),
    ) { _, _ ->
        val queries = read.captureQueries()
        val snapshot = queries.snapshot()
        WorkspaceOperationOutput(
            buildJsonObject {
                put("project_id", snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull)
                put("state", snapshot.state)
                put("surfaces", WorkspaceRuntimeExtensionEdits.listSurfacesJson(queries.runtimeExtensions(), queries.hitAreaModel()))
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            WorkspaceRuntimeExtensionEdits.TOUCH_LIST,
            "List all ABI 1.6 per-mesh touch policy overrides (TOCH chunk: passthrough, interactive, occluder).",
            WorkspaceResultSchema.obj(emptyMap()),
            WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceRuntimeExtensionSchemas.touchListResult,
        ),
    ) { _, _ ->
        val queries = read.captureQueries()
        val snapshot = queries.snapshot()
        WorkspaceOperationOutput(
            buildJsonObject {
                put("project_id", snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull)
                put("state", snapshot.state)
                put("policies", WorkspaceRuntimeExtensionEdits.listTouchPoliciesJson(queries.runtimeExtensions(), queries.hitAreaModel()))
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            WorkspaceRuntimeExtensionEdits.COLLIDER_LIST,
            "List all standalone ABI 1.6 COLL v2 2.5D collision capsules/spheres and MCOL ArtMesh 2D CCD colliders.",
            WorkspaceResultSchema.obj(emptyMap()),
            WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceRuntimeExtensionSchemas.colliderListResult,
        ),
    ) { _, _ ->
        val queries = read.captureQueries()
        val snapshot = queries.snapshot()
        val edits = queries.runtimeExtensions()
        val model = queries.hitAreaModel()
        WorkspaceOperationOutput(
            buildJsonObject {
                put("project_id", snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull)
                put("state", snapshot.state)
                put("colliders", WorkspaceRuntimeExtensionEdits.listCollidersJson(edits, model))
                put("mesh_colliders", WorkspaceRuntimeExtensionEdits.listMeshCollidersJson(edits, model))
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            WorkspaceRuntimeExtensionEdits.GRAPH_GET,
            "Read the document's ABI 1.6 logic graph (C/GLSL script, state machines, visual nodes & links) and live AOT GRPH compilation summary.",
            WorkspaceResultSchema.obj(emptyMap()),
            WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceRuntimeExtensionSchemas.logicGraphGetResult,
        ),
    ) { _, _ ->
        val queries = read.captureQueries()
        val snapshot = queries.snapshot()
        val data = WorkspaceRuntimeExtensionEdits.logicGraphJson(queries.runtimeExtensions().logicGraph)
        WorkspaceOperationOutput(
            JsonObject(
                linkedMapOf<String, JsonElement>(
                    "project_id" to (snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull),
                    "state" to JsonPrimitive(snapshot.state),
                ) + data,
            ),
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            WorkspaceRuntimeExtensionEdits.GRAPH_COMPILE,
            "Validate and AOT-compile a candidate ABI 1.6 logic graph script (or visual nodes/links) and state machines into GRPH bytecode without modifying the project.",
            WorkspaceRuntimeExtensionSchemas.compileRequest,
            WorkspaceOperationKind.QUERY,
            workspaceBound = false,
            resultSchema = WorkspaceRuntimeExtensionSchemas.logicGraphCompileResult,
        ),
    ) { request, _ ->
        WorkspaceOperationOutput(WorkspaceRuntimeExtensionEdits.compilePreviewJson(request))
    }
}
