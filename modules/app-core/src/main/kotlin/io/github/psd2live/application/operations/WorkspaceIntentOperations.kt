/** Registers high-level intent authoring operations (`author_axis`, `author_physics`, `author_compile`, `workspace_overview`). */
package io.github.psd2live.application

import io.github.psd2live.project.WorkspaceKeyformTargetRef
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Intent operations: one request that states an authoring goal and compiles, against the captured model, to the member
 * edits an agent would otherwise assemble by hand. They run as one atomic document batch, so they add no journal
 * semantics and commit exactly as workspace_apply_edits does.
 */
object WorkspaceIntentOperations {
    const val AXIS = "author_axis"
    const val PHYSICS = "author_physics"
    const val OVERVIEW = "workspace_overview"
    const val COMPILE = "author_compile"
    val batches = setOf(AXIS, PHYSICS)
}

private val compileSchema: JsonObject by lazy {
    val s = WorkspaceResultSchema
    s.obj(linkedMapOf("project_id" to s.nullable(s.handle()), "state" to s.handle(), "intent" to s.choices(*WorkspaceIntentOperations.batches.toTypedArray()),
        "summary" to s.string(),
        "edits" to s.array(s.obj(mapOf("operation" to s.handle(), "request" to buildJsonObject { put("type", "object") })), 1, 128)))
}

fun registerIntentOperations(registry: WorkspaceOperationRegistry, port: WorkspaceDocumentPort,
                                      reads: WorkspaceReadPort, jobs: WorkspaceJobs) {
    val members = batchMemberSchemas(registry)
    class Intent(val schema: JsonObject, val compile: (JsonObject, WorkspaceQueries) -> Pair<String, List<WorkspaceDocumentOperation>>)
    val intents = linkedMapOf<String, Intent>()

    /** Compiles [request] against the capture of the state it names, with every member checked against its own schema. */
    fun compiled(id: String, request: JsonObject, queries: WorkspaceQueries): Pair<String, List<WorkspaceDocumentOperation>> {
        val state = request.reqString("state")
        val captured = queries.snapshot().state
        // The compiled edits describe the captured model, so they must come from the version the request names.
        if (captured != state) throw WorkspaceConflict(state, captured)
        val (summary, edits) = intents.getValue(id).compile(request, queries)
        edits.forEachIndexed { index, edit ->
            validateOperationSchema(edit.request, members.getValue(edit.operation), "compiled[$index].${edit.operation}")
        }
        return (request.optString("summary") ?: summary) to edits
    }

    fun registerBatch(id: String, description: String, schema: JsonObject,
                      compile: (JsonObject, WorkspaceQueries) -> Pair<String, List<WorkspaceDocumentOperation>>) {
        intents[id] = Intent(schema, compile)
        registry.register(WorkspaceOperationDefinition(id, description, schema, WorkspaceOperationKind.DOCUMENT, jobBacked = true,
            resultSchema = requireNotNull(WorkspaceJobResultSchemas.operationOutput(id)),
            jobResultSchema = WorkspaceJobResultSchemas.result(id))) { request, context ->
            val (summary, edits) = compiled(id, request, reads.captureQueries())
            startDocumentBatch(port, reads, jobs, id, request.reqString("state"), summary, edits, context.author)
        }
    }

    val deformChange = members.getValue("rig_deform").getValue("properties").jsonObject.getValue("changes").jsonObject
        .getValue("items").jsonObject.getValue("properties").jsonObject
    val parameterFields = members.getValue("parameter_create").getValue("properties").jsonObject
    registerBatch(WorkspaceIntentOperations.AXIS,
        "Author a parameter's shapes in one history step. Creates parameter.id when the model lacks it (name defaults to the ID), " +
            "keys every shape target at the parameter default so its current form stays neutral, then deforms each target at its value " +
            "with rig_deform operations. Other axes bound directly to a target take their defaults unless shape.key names them. " +
            "mirror also writes each shape reflected across the canvas at the opposite value (2*default - value), so one side authors both. " +
            "Compiles to parameter_create, keyform_apply seed, rig_deform and keyform_apply mirror members of one atomic batch; returns its job.",
        intentSchema(mapOf(
            "parameter" to schemaObject(mapOf(
                "id" to parameterFields.getValue("parameter_id").jsonObject,
                "name" to parameterFields.getValue("name").jsonObject, "min" to parameterFields.getValue("min").jsonObject,
                "max" to parameterFields.getValue("max").jsonObject, "default" to parameterFields.getValue("default").jsonObject,
                "kind" to parameterFields.getValue("kind").jsonObject, "repeat" to parameterFields.getValue("repeat").jsonObject,
            ), listOf("id"), description = "The parameter to author. Range fields apply only when it is created."),
            "shapes" to schemaArray(schemaObject(mapOf(
                "target" to schemaNonEmptyString("mesh:<id> or warp:<id>"),
                "value" to schemaNumber(description = "Parameter value this shape belongs to; not the default."),
                "key" to schemaMap(schemaNumber(), description = "Values of other axes bound to the target, for a combination key; omitted axes use their defaults."),
                "operations" to deformChange.getValue("operations").jsonObject, "selection" to deformChange.getValue("selection").jsonObject,
            ), listOf("target", "value", "operations")), minItems = 1, maxItems = 64),
            "mirror" to schemaBool(description = "Also write every shape reflected across the canvas at the opposite value: a turn authored to one side makes the other. Needs the opposite value in range."),
        ), listOf("parameter", "shapes")),
    ) { request, queries -> compileAxis(request, queries) }

    val physicsFields = members.getValue("physics_put").getValue("properties").jsonObject
    registerBatch(WorkspaceIntentOperations.PHYSICS,
        "Create or change a physics group and fit its outputs in one history step: physics_put with the given fields, then " +
            "physics_fit to fit_target percent of each output parameter's end under the standard head sway (default 100). " +
            "Set fit_target to null to keep the given output scales. The outputs need authored forms. Returns the batch job.",
        intentSchema(physicsFields + ("fit_target" to buildJsonObject {
            put("type", JsonArray(listOf(JsonPrimitive("number"), JsonPrimitive("null")))); put("minimum", 10); put("maximum", 300)
            put("description", "Percent of each output parameter's end the standard sway reaches; null skips fitting.")
        }), listOf("id")),
    ) { request, _ ->
        val put = JsonObject(request - setOf("state", "summary", "fit_target", "request_id", "project_id"))
        val id = put.reqString("id")
        val fit = request["fit_target"].let { if (it == null) JsonPrimitive(100) else it as? JsonPrimitive }
        val fitting = fit?.takeIf { it !is JsonNull }
        // Only an ID refits the existing group as it is.
        require(put.keys != setOf("id") || fitting != null) { "Give the fields to change, or a fit_target to refit group $id" }
        "Physics $id" to listOfNotNull(
            WorkspaceDocumentOperation("physics_put", put).takeIf { put.keys != setOf("id") },
            fitting?.let { WorkspaceDocumentOperation("physics_fit", buildJsonObject { put("id", id); put("target", it) }) },
        )
    }

    registry.register(WorkspaceOperationDefinition(WorkspaceIntentOperations.COMPILE,
        "Show the member edits an intent operation would commit, compiled against the state its request names, without " +
            "running them. Check or adjust them, then dry-run geometry members with workspace_preview_edits or commit them with " +
            "workspace_apply_edits; the intent itself commits the same edits.",
        schemaObject(mapOf(
            "intent" to schemaEnum(intents.keys),
            "request" to buildJsonObject {
                put("type", "object")
                put("description", "The intent's request, with state and without request_id or project_id.")
            },
        ), listOf("intent", "request")), WorkspaceOperationKind.QUERY, resultSchema = compileSchema)) { request, _ ->
        val intent = request.reqString("intent")
        val inner = request.reqObject("request")
        validateOperationSchema(inner, intents.getValue(intent).schema, "request.request")
        val queries = reads.captureQueries()
        val (summary, edits) = compiled(intent, inner, queries)
        WorkspaceOperationOutput(buildJsonObject {
            put("project_id", queries.snapshot().projectId?.let(::JsonPrimitive) ?: JsonNull)
            put("state", inner.getValue("state")); put("intent", intent); put("summary", summary)
            putJsonArray("edits") { edits.forEach { add(buildJsonObject { put("operation", it.operation); put("request", it.request) }) } }
        })
    }

    registry.register(WorkspaceOperationDefinition(WorkspaceIntentOperations.OVERVIEW,
        "Summarize the loaded model from one capture: canvas, parameters, layers, the deformer hierarchy, physics groups and " +
            "motion clips, each list capped at limit (default 200) with its total. Use it to plan; inspect one object with workspace_inspect.",
        buildJsonObject {
            put("type", "object"); put("additionalProperties", false)
            put("properties", JsonObject(mapOf("limit" to schemaInt(minimum = 1,
                description = "Maximum items per list (minimum 1, default 200, unbounded)."))))
            put("required", JsonArray(emptyList()))
        }, WorkspaceOperationKind.QUERY, resultSchema = overviewSchema)) { request, _ ->
        WorkspaceOperationOutput(reads.captureQueries().overview(request.optInt("limit") ?: 200))
    }
}

private fun compileAxis(request: JsonObject, queries: WorkspaceQueries): Pair<String, List<WorkspaceDocumentOperation>> {
    val spec = request.reqObject("parameter")
    val parameterId = spec.reqString("id")
    val snapshot = queries.snapshot()
    val defaults = snapshot.parameters.associate { it.id to it.default }
    val existing = snapshot.parameters.firstOrNull { it.id == parameterId }
    val edits = mutableListOf<WorkspaceDocumentOperation>()
    val neutral = if (existing != null) {
        val conflicting = listOf("min" to existing.min, "max" to existing.max, "default" to existing.default)
            .filter { (field, value) -> spec.optFloat(field)?.let { it != value } == true }.map { it.first }
        require(conflicting.isEmpty()) { "Parameter $parameterId exists with other ${conflicting.joinToString("/")}; change it with parameter_update first" }
        existing.default
    } else {
        edits += WorkspaceDocumentOperation("parameter_create", buildJsonObject {
            put("parameter_id", parameterId); put("name", spec["name"] ?: JsonPrimitive(parameterId))
            listOf("min", "max", "default", "kind", "repeat").forEach { field -> spec[field]?.let { put(field, it) } }
        })
        spec.optFloat("default") ?: 0f
    }

    val shapes = request.reqArray("shapes").map { it.jsonObject }
    val axesByTarget = shapes.map { it.reqString("target") }.distinct().associateWith { target ->
        val kind = target.substringBefore(':', "")
        require(kind in setOf("mesh", "warp")) { "Shape target $target must be mesh:<id> or warp:<id>" }
        queries.getObject(WorkspaceKeyformTargetRef(kind, target.substringAfter(':'))).geometry?.axes.orEmpty()
    }
    fun key(target: String, explicit: JsonObject?, value: Float) = buildJsonObject {
        axesByTarget.getValue(target).filter { it.parameterId != parameterId }.forEach { axis ->
            put(axis.parameterId, explicit?.get(axis.parameterId) ?: JsonPrimitive(requireNotNull(defaults[axis.parameterId]) {
                "Axis ${axis.parameterId} of $target has no parameter" }))
        }
        explicit?.forEach { (axis, at) -> if (axis != parameterId) put(axis, at) }
        put(parameterId, value)
    }
    val seeds = shapes.map { it.reqString("target") to it.optObject("key") }.distinct()
        .filterNot { (target, explicit) ->
            // An axis already keyed at the default keeps that form as its neutral.
            explicit == null && axesByTarget.getValue(target).any { it.parameterId == parameterId && neutral in it.keys }
        }
        .map { (target, explicit) -> buildJsonObject { put("op", "seed"); put("target", target); put("key", key(target, explicit, neutral)) } }
    if (seeds.isNotEmpty()) edits += WorkspaceDocumentOperation("keyform_apply", buildJsonObject { put("changes", JsonArray(seeds)) })
    edits += WorkspaceDocumentOperation("rig_deform", buildJsonObject {
        putJsonArray("changes") {
            shapes.forEach { shape ->
                val target = shape.reqString("target")
                val value = shape.reqFloat("value")
                require(value != neutral) { "Shape of $target at $value is the parameter default; its neutral form is the current shape" }
                add(buildJsonObject {
                    put("target", target); put("key", key(target, shape.optObject("key"), value))
                    put("operations", shape.getValue("operations")); shape["selection"]?.let { put("selection", it) }
                })
            }
        }
    })
    val mirror = request.optBool("mirror")
    if (mirror) edits += WorkspaceDocumentOperation("keyform_apply", buildJsonObject {
        putJsonArray("changes") {
            shapes.forEach { shape ->
                val target = shape.reqString("target")
                add(buildJsonObject {
                    put("op", "mirror"); put("target", target)
                    put("from", key(target, shape.optObject("key"), shape.reqFloat("value")))
                    // The authored axis flips whatever its name; the shape's other axes keep the default rule.
                    // A parameter this batch creates is not in the snapshot yet, so it is named on its own.
                    put("reflect", JsonArray((listOf(parameterId) + snapshot.parameters.filter { p -> p.id != parameterId &&
                        p.kind == "normal" && io.github.psd2live.core.KeyformMirror.reflectsByName(p.id, p.min, p.default, p.max) }.map { it.id }).map(::JsonPrimitive)))
                })
            }
        }
    })
    return "Author $parameterId on ${axesByTarget.size} target(s)${if (mirror) ", mirrored" else ""}" to edits
}

private val overviewSchema: JsonObject by lazy {
    val s = WorkspaceResultSchema
    fun page(item: JsonObject) = s.obj(mapOf("total" to s.integer(0), "items" to s.array(item)))
    s.obj(linkedMapOf(
        "project_id" to s.nullable(s.handle()), "state" to s.handle(), "history_node_id" to s.handle(), "loaded" to s.boolean(),
        "canvas" to s.array(s.integer(0), 0, 2),
        "parameters" to page(s.obj(mapOf("id" to s.handle(), "name" to s.string(), "min" to s.number(), "max" to s.number(),
            "default" to s.number(), "kind" to s.string(), "repeat" to s.boolean()))),
        "layers" to page(s.obj(mapOf("id" to s.handle(), "name" to s.string(), "role" to s.string(), "side" to s.string(), "visible" to s.boolean()))),
        "meshes" to s.integer(0),
        "deformers" to page(s.obj(mapOf("target" to s.handle(), "name" to s.string(), "role" to s.nullable(s.string()),
            "parent" to s.nullable(s.handle()), "children" to s.integer(0)))),
        "physics" to page(s.obj(mapOf("id" to s.handle(), "name" to s.string(), "origin" to s.string(), "enabled" to s.boolean(),
            "inputs" to s.array(s.handle()), "outputs" to s.array(s.handle())))),
        "motions" to page(s.obj(mapOf("id" to s.handle(), "name" to s.string(), "duration" to s.number(), "loop" to s.boolean()))),
    ), setOf("project_id", "state", "loaded", "canvas", "parameters", "layers", "meshes", "deformers", "physics", "motions"))
}

private fun WorkspaceQueries.overview(limit: Int): JsonObject {
    val snapshot = snapshot()
    fun page(items: List<JsonObject>) = buildJsonObject { put("total", items.size); put("items", JsonArray(items.take(limit))) }
    val objects = if (snapshot.loaded) listRigObjectSummaries() else emptyList()
    fun ref(kind: String?, id: String?) = if (kind == null || id == null) null else "$kind:$id"
    val kinds = objects.associate { it.reqString("id") to it.reqString("kind") }
    val deformers = objects.filter { it.reqString("kind") in setOf("warp", "rotation") }
    return buildJsonObject {
        put("project_id", snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull); put("state", snapshot.state)
        snapshot.historyHeadNodeId?.let { put("history_node_id", it) }
        put("loaded", snapshot.loaded)
        putJsonArray("canvas") { listOfNotNull(snapshot.canvasWidth, snapshot.canvasHeight).forEach { add(it) } }
        put("parameters", page(snapshot.parameters.map { p -> buildJsonObject {
            put("id", p.id); put("name", p.name); put("min", p.min); put("max", p.max); put("default", p.default); put("kind", p.kind); put("repeat", p.repeat)
        } }))
        put("layers", page(snapshot.layers.filterNot { it.deleted }.map { layer -> buildJsonObject {
            put("id", layer.id); put("name", layer.sourceName); put("role", layer.semanticTag); put("side", layer.side); put("visible", layer.visible)
        } }))
        put("meshes", objects.count { it.reqString("kind") == "mesh" })
        put("deformers", page(deformers.map { row ->
            val id = row.reqString("id")
            val parent = row.optString("parentId")
            buildJsonObject {
                put("target", "${row.reqString("kind")}:$id"); put("name", row.getValue("name"))
                put("role", standardDeformerRole(id)?.let(::JsonPrimitive) ?: JsonNull)
                put("parent", ref(parent?.let(kinds::get), parent)?.let(::JsonPrimitive) ?: JsonNull)
                put("children", objects.count { it.optString("parentId") == id && it.reqString("kind") != "part" })
            }
        }))
        put("physics", page(if (snapshot.loaded) listPhysics().map { group -> buildJsonObject {
            put("id", group.id); put("name", group.setting.name); put("origin", group.origin.name.lowercase()); put("enabled", group.enabled)
            putJsonArray("inputs") { group.setting.inputs.map { it.parameter }.distinct().forEach { add(it) } }
            putJsonArray("outputs") { group.setting.outputs.map { it.parameter }.distinct().forEach { add(it) } }
        } } else emptyList()))
        put("motions", page(if (snapshot.loaded) motionClips().map { clip -> buildJsonObject {
            put("id", clip.id); put("name", clip.name); put("duration", clip.duration); put("loop", clip.loop)
        } } else emptyList()))
    }
}

private val STANDARD_DEFORMER_ROLES = mapOf(
    "DeformBodyXY" to "body",
    "DeformBodyLean" to "body_lean",
    "DeformLegs" to "legs",
    "DeformBodyZBreath" to "breath",
    "DeformHeadRotation" to "head_rotation",
    "DeformHeadContainer" to "head_container",
    "DeformFaceNinePose" to "face",
    "DeformFaceContour" to "face_contour",
    "DeformFeatureDisplacement" to "feature_displacement",
    "DeformHairFrontFollow" to "hair_front_follow",
    "DeformHairFrontPhysics" to "hair_front_physics",
    "DeformHairBackFollow" to "hair_back_follow",
    "DeformHairBackPhysics" to "hair_back_physics",
    "DeformEyes" to "eyes",
    "DeformBrows" to "brows",
    "DeformEars" to "ears",
)

private fun standardDeformerRole(id: String): String? = STANDARD_DEFORMER_ROLES[id]

private fun intentSchema(fields: Map<String, JsonElement>, required: List<String>) = buildJsonObject {
    put("type", "object"); put("additionalProperties", false)
    put("properties", JsonObject(linkedMapOf<String, JsonElement>(
        "state" to schemaNonEmptyString(),
        "summary" to schemaString(minLength = 1, maxLength = 512),
    ) + fields))
    put("required", JsonArray((listOf("state") + required).map(::JsonPrimitive)))
}
