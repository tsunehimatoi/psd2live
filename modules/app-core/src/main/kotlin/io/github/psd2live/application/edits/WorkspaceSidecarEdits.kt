/** Pure candidate edits for model expression and pose sidecar data shared by UI, CLI, and batches. */
package io.github.psd2live.application

import io.github.psd2live.core.ModelExpressions
import io.github.psd2live.core.ModelPoses
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.document.ExpressionBlend
import io.github.psd2live.document.ExpressionEntry
import io.github.psd2live.document.ModelExpression
import io.github.psd2live.document.ModelPose
import io.github.psd2live.document.PoseGroup
import io.github.psd2live.document.PosePart
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A captured document's expressions and pose, as [ModelExpressions] and [ModelPoses] resolve them on its rig. */
data class WorkspaceSidecars(
    val expressions: List<ModelExpression>,
    /** Whether [expressions] are the standard ones, not taken into the document yet. */
    val standard: Boolean,
    val pose: ModelPose?,
    val parameterIds: Set<String>,
    val partIds: Set<String>,
)

/**
 * Pure candidate edits of the model's expressions (`expression_*`) and pose (`pose_*`), shared by the panel, the public
 * operations and atomic batches. They change only the document's sidecar data, never the rig.
 */
object WorkspaceSidecarEdits {
    val expressionOps = listOf("create", "put", "update", "set_entries", "capture", "delete", "duplicate", "move", "reset")
    val poseOps = listOf("put", "add_group", "set_group", "delete_group", "update", "clear")
    val supported: Set<String> = (expressionOps.map { "expression_$it" } + poseOps.map { "pose_$it" }).toSet()

    fun sidecars(document: WorkspaceDocument, puppet: io.github.psd2live.rig.model.PuppetModel?): WorkspaceSidecars {
        val parameterIds = puppet?.parameters?.mapTo(LinkedHashSet()) { it.id.raw }.orEmpty()
        return WorkspaceSidecars(ModelExpressions.effective(document.rigEdits, parameterIds), document.rigEdits.expressions == null,
            document.rigEdits.pose, parameterIds, puppet?.parts?.mapTo(LinkedHashSet()) { it.id.raw }.orEmpty())
    }

    /**
     * The handles [after] changed from [before]: each expression added, removed or changed, and `pose`. Expressions
     * only the rig generates are not document data, so they count once either side holds the document's list.
     */
    fun changed(before: WorkspaceDocument, beforePuppet: io.github.psd2live.rig.model.PuppetModel?,
                after: WorkspaceDocument, afterPuppet: io.github.psd2live.rig.model.PuppetModel?): List<String> {
        val expressions = if (before.rigEdits.expressions == null && after.rigEdits.expressions == null) emptyList() else {
            val old = sidecars(before, beforePuppet).expressions
            val new = sidecars(after, afterPuppet).expressions
            (old.filter { it !in new } + new.filter { it !in old }).map { it.id }.distinct()
        }
        return expressions + listOf("pose").filter { before.rigEdits.pose != after.rigEdits.pose }
    }

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        val puppet = model.rig.puppet
        val request = operation.request
        return when {
            operation.operation.startsWith("expression_") -> {
                val parameterIds = puppet.parameters.mapTo(HashSet()) { it.id.raw }
                val mode = operation.operation.removePrefix("expression_")
                if (mode == "reset") return document.copy(rigEdits = document.rigEdits.copy(expressions = null))
                val current = ModelExpressions.effective(document.rigEdits, parameterIds)
                val next = ModelExpressions.validated(expression(mode, current, request, puppet.parameters))
                // Only what this edit writes must name a parameter the rig has: an expression keeps the entries an
                // earlier deletion left it, which export skips and expression_get lists as missing, and a duplicate
                // those of its source; no other expression takes them on.
                val before = current.associate { e -> e.id to e.entries.mapTo(HashSet()) { it.parameterId } }
                val source = if (mode == "duplicate") request.reqString("id") else null
                for (expression in next) {
                    val kept = before[expression.id] ?: source?.let(before::get).orEmpty()
                    expression.entries.firstOrNull { it.parameterId !in parameterIds && it.parameterId !in kept }?.let {
                        throw IllegalArgumentException("Unknown expression parameter: ${it.parameterId}")
                    }
                }
                // Unchanged standard expressions stay generated, so the rig's own set keeps following it.
                if (document.rigEdits.expressions == null && next == current) document
                else document.copy(rigEdits = document.rigEdits.copy(expressions = next))
            }
            operation.operation.startsWith("pose_") -> {
                val partIds = puppet.parts.mapTo(HashSet()) { it.id.raw }
                val mode = operation.operation.removePrefix("pose_")
                val old = document.rigEdits.pose?.groups.orEmpty()
                val next = pose(mode, document.rigEdits.pose, request)?.takeIf { it.groups.isNotEmpty() }
                // As with expressions, only parts this edit writes must exist: a group left as it was keeps its missing
                // parts, which pose_get reports, and a replaced group those it had; no other group takes them on.
                val replaced = if (mode == "set_group") old.getOrNull(request.reqInt("index")) else null
                for (group in next?.groups.orEmpty()) {
                    if (group in old) continue
                    val kept = replaced?.parts.orEmpty().flatMapTo(HashSet()) { it.ids }
                    group.parts.flatMap { it.ids }.firstOrNull { it !in partIds && it !in kept }?.let { throw IllegalArgumentException("Part not found: $it") }
                }
                document.copy(rigEdits = document.rigEdits.copy(pose = next))
            }
            else -> throw IllegalArgumentException("Not a sidecar operation: ${operation.operation}")
        }
    }

    private fun expression(mode: String, current: List<ModelExpression>, request: JsonObject,
                           parameters: List<io.github.psd2live.rig.model.Parameter>): List<ModelExpression> {
        fun find(id: String) = current.firstOrNull { it.id == id } ?: throw io.github.psd2live.core.RigRefusal(io.github.psd2live.core.RigRefusal.Code.NOT_FOUND, "Expression not found: $id", "expression:$id")
        fun replaced(expression: ModelExpression) = current.map { if (it.id == expression.id) expression else it }
        fun pose(key: String) = request.reqObject(key).mapValues { it.value.jsonPrimitive.float }
        fun fades(expression: ModelExpression) = expression.copy(
            fadeIn = request.optFloat("fade_in") ?: expression.fadeIn,
            fadeOut = request.optFloat("fade_out") ?: expression.fadeOut)
        return when (mode) {
            "create" -> {
                val id = request.optString("id") ?: ModelExpressions.newId(current)
                io.github.psd2live.core.RigRefusal.free(current.none { it.id.equals(id, ignoreCase = true) }, "expression:$id") { "Expression ID already exists: $id" }
                require(!("values" in request && "entries" in request)) { "Give values or entries, not both" }
                val entries = when {
                    "values" in request -> ModelExpressions.entriesOfPose(pose("values"), parameters)
                    "entries" in request -> entries(request.reqArray("entries"), parameters)
                    else -> emptyList()
                }
                val name = request.optString("name")?.trim()?.takeIf { it.isNotEmpty() } ?: "Expression"
                val created = fades(ModelExpression(id, ModelExpressions.uniqueName(current, name), entries = entries))
                insert(current, created, request.optInt("index"))
            }
            "put" -> {
                val expression = ModelExpressions.fromJson(request.reqObject("expression"))
                if (current.any { it.id == expression.id }) replaced(expression) else current + expression
            }
            "update" -> {
                val source = find(request.reqString("id"))
                require(listOf("name", "fade_in", "fade_out").any { it in request }) { "Provide an expression property" }
                val name = request.optString("name")?.trim()
                require(name == null || name.isNotEmpty()) { "Expression name must not be blank" }
                replaced(fades(source.copy(name = name?.let { ModelExpressions.uniqueName(current.filterNot { it.id == source.id }, it) } ?: source.name)))
            }
            "set_entries" -> {
                val source = find(request.reqString("id"))
                val defaults = parameters.associate { it.id.raw to it.default }
                var entries = source.entries
                for (element in request.reqArray("entries")) {
                    val change = element.jsonObject
                    val parameter = change.reqString("parameter")
                    val existing = entries.firstOrNull { it.parameterId == parameter }
                    if (change.optBool("remove")) {
                        require(existing != null) { "Expression ${source.id} does not set $parameter" }
                        entries = entries.filterNot { it.parameterId == parameter }
                        continue
                    }
                    val default = requireNotNull(defaults[parameter]) { "Unknown expression parameter: $parameter" }
                    val blend = change.optString("blend")?.let { ExpressionBlend.valueOf(it.uppercase()) }
                    val base = existing ?: ExpressionEntry(parameter, ExpressionBlend.ADD, 0f)
                    // A changed blend keeps the face the entry made at the default; a given value is taken as it is.
                    val reblended = if (blend == null) base else ModelExpressions.withBlend(base, blend, default)
                    val entry = change.optFloat("value")?.let { reblended.copy(value = it) } ?: reblended
                    entries = if (existing == null) entries + entry else entries.map { if (it.parameterId == parameter) entry else it }
                }
                replaced(source.copy(entries = entries))
            }
            "capture" -> replaced(find(request.reqString("id")).copy(entries = ModelExpressions.entriesOfPose(pose("values"), parameters)))
            "delete" -> current.filterNot { it.id == find(request.reqString("id")).id }
            "duplicate" -> {
                val source = find(request.reqString("id"))
                val id = request.optString("new_id") ?: ModelExpressions.newId(current)
                io.github.psd2live.core.RigRefusal.free(current.none { it.id.equals(id, ignoreCase = true) }, "expression:$id") { "Expression ID already exists: $id" }
                insert(current, source.copy(id = id, name = ModelExpressions.uniqueName(current, source.name)), current.indexOf(source) + 1)
            }
            "move" -> {
                val source = find(request.reqString("id"))
                insert(current - source, source, request.reqInt("index"))
            }
            else -> throw IllegalArgumentException("Unknown expression edit: $mode")
        }
    }

    private fun insert(list: List<ModelExpression>, expression: ModelExpression, index: Int?): List<ModelExpression> {
        val at = (index ?: list.size).coerceIn(0, list.size)
        return list.subList(0, at) + expression + list.subList(at, list.size)
    }

    private fun entries(array: JsonArray, parameters: List<io.github.psd2live.rig.model.Parameter>): List<ExpressionEntry> {
        val known = parameters.associateBy { it.id.raw }
        return array.map { element ->
            val entry = element.jsonObject
            val parameter = entry.reqString("parameter")
            require(parameter in known) { "Unknown expression parameter: $parameter" }
            ExpressionEntry(parameter, ExpressionBlend.valueOf(entry.reqString("blend").uppercase()), entry.reqFloat("value"))
        }
    }

    private fun pose(mode: String, current: ModelPose?, request: JsonObject): ModelPose? {
        fun parts(array: JsonArray) = array.map { element ->
            when (element) {
                is JsonPrimitive -> PosePart(element.content)
                else -> element.jsonObject.let { PosePart(it.reqString("part"), it.optStringList("links").orEmpty()) }
            }
        }
        fun index(pose: ModelPose): Int = request.reqInt("index").also {
            io.github.psd2live.core.RigRefusal.found(it in pose.groups.indices, "pose_group:$it") { "Pose group not found: $it" }
        }
        val pose = current ?: ModelPose()
        return when (mode) {
            "put" -> ModelPoses.fromJson(request.reqObject("pose"))
            "add_group" -> {
                val at = (request.optInt("index") ?: pose.groups.size).coerceIn(0, pose.groups.size)
                pose.copy(groups = pose.groups.subList(0, at) + PoseGroup(parts(request.reqArray("parts"))) + pose.groups.subList(at, pose.groups.size))
            }
            "set_group" -> {
                val at = index(pose)
                pose.copy(groups = pose.groups.mapIndexed { i, group -> if (i == at) PoseGroup(parts(request.reqArray("parts"))) else group })
            }
            "delete_group" -> {
                val at = index(pose)
                pose.copy(groups = pose.groups.filterIndexed { i, _ -> i != at })
            }
            "update" -> pose.copy(fadeIn = request.reqFloat("fade_in"))
            "clear" -> null
            else -> throw IllegalArgumentException("Unknown pose edit: $mode")
        }
    }
}
