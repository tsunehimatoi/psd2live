package io.github.psd2live.application

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.algorithms.physics.*
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.document.*
import io.github.psd2live.project.*
import io.github.psd2live.rig.model.RigIrMapper
import kotlinx.serialization.json.*

/** Pure candidates shared by GUI commands, MCP jobs and atomic document batches. */
internal object WorkspaceModifierEdits {
    // Live plugin failures remain stack diagnostics, not transaction failures. Only an edit that
    // invalidates already-applied content must reject the candidate to preserve authored work.
    fun validateAppliedContent(before: RigPreviewModel, after: RigPreviewModel) {
        val stack = after.config.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return
        val previous = before.modifierEvaluation?.entries.orEmpty().associateBy { it.instance.id }
        val invalid = after.modifierEvaluation?.entries.orEmpty().firstOrNull { entry ->
            stack.isLockedApplied(entry.instance.id) && entry.status != ModifierStatus.ACTIVE &&
                previous[entry.instance.id]?.let { it.status == entry.status && it.instance == entry.instance &&
                    it.error == entry.error && it.missingDependencies == entry.missingDependencies } != true
        }
        require(invalid == null) { "Applied content ${invalid?.instance?.id} cannot preserve this upstream edit: ${invalid?.error ?: invalid?.missingDependencies}" }
    }

    /** Reject deform commits whose newly recorded override immediately orphans or whose upstream edit is overwritten by an active downstream modifier. */
    fun validateDeformCommit(beforeDocument: WorkspaceDocument, before: RigPreviewModel,
                             afterDocument: WorkspaceDocument, after: RigPreviewModel, edits: JsonArray? = null) {
        if (beforeDocument.rigEdits == afterDocument.rigEdits) return
        val afterStack = afterDocument.rigEdits.modifierStack?.let(RigModifierStack::fromJson) ?: return
        val beforeStack = beforeDocument.rigEdits.modifierStack?.let(RigModifierStack::fromJson)
        val previousEntries = before.modifierEvaluation?.entries.orEmpty().associateBy { it.instance.id }
        for (entry in after.modifierEvaluation?.entries.orEmpty()) {
            if (entry.status != ModifierStatus.ACTIVE) continue
            val oldCount = beforeStack?.overrides?.get(entry.instance.id).orEmpty().size
            val newCount = afterStack.overrides[entry.instance.id].orEmpty().size
            if (newCount <= oldCount) continue
            val oldOrphans = previousEntries[entry.instance.id]?.overrideIssues.orEmpty()
                .count { it.kind == GeneratedOverrideIssueKind.ORPHANED }
            val currentOrphans = entry.overrideIssues.filter { it.kind == GeneratedOverrideIssueKind.ORPHANED }
            require(currentOrphans.size <= oldOrphans) {
                val issue = currentOrphans.last()
                "Deformation on ${issue.target} conflicts with modifier ${entry.instance.id} (${entry.instance.type}: ${issue.reason?.wire ?: "orphaned"}); switch edit stage to auto or final"
            }
        }
        if (edits == null || edits.isEmpty()) return
        val beforeIr = before.rig.modifierOutput ?: return
        val afterIr = after.rig.modifierOutput ?: return
        val geometryTargets = LinkedHashSet<Pair<String, String>>()
        for (element in edits) {
            val edit = element.jsonObject
            when (edit["op"]?.jsonPrimitive?.contentOrNull) {
                "canvas_geometry" -> {
                    val rawKind = edit["kind"]?.jsonPrimitive?.contentOrNull ?: return
                    val id = edit["id"]?.jsonPrimitive?.contentOrNull ?: return
                    val irKind = when (rawKind) {
                        "warp", "rotation" -> "deformer"
                        "mesh", "art_mesh", "ART_MESH" -> "mesh"
                        else -> return
                    }
                    geometryTargets += irKind to id
                }
                RigBezierJournal.OP -> {
                    val id = edit["id"]?.jsonPrimitive?.contentOrNull ?: return
                    geometryTargets += "deformer" to id
                }
                "set" -> {
                    if ("geometry" !in edit || "channels" in edit) return
                    val target = edit["target"]?.jsonPrimitive?.contentOrNull ?: return
                    val prefix = target.substringBefore(':')
                    val id = target.substringAfter(':', "")
                    if (id.isEmpty()) return
                    val irKind = when (prefix) {
                        "warp", "rotation", "warp_deformer", "rotation_deformer" -> "deformer"
                        "mesh", "art_mesh" -> "mesh"
                        else -> return
                    }
                    geometryTargets += irKind to id
                }
                else -> return
            }
        }
        if (geometryTargets.isEmpty()) return
        val allUnchanged = geometryTargets.all { (irKind, id) ->
            if (irKind == "mesh") beforeIr.meshes.firstOrNull { it.id == id } == afterIr.meshes.firstOrNull { it.id == id }
            else beforeIr.deformers.firstOrNull { it.id == id } == afterIr.deformers.firstOrNull { it.id == id }
        }
        if (!allUnchanged) return
        val stage = runCatching { GeometryEditStages.stage(edits) }.getOrDefault("auto")
        if (stage == "final" || stage == "auto") return
        val afterStageIndex = when {
            stage == "base" -> -1
            stage.startsWith("modifier:") -> {
                val idx = afterStack.instances.indexOfFirst { it.id == stage.removePrefix("modifier:") }
                if (idx < 0) return
                idx
            }
            stage.startsWith("after:") -> {
                val idx = afterStack.instances.indexOfFirst { it.id == stage.removePrefix("after:") }
                if (idx < 0) return
                idx
            }
            else -> return
        }
        val overwriter = after.modifierEvaluation?.entries.orEmpty()
            .drop((afterStageIndex + 1).coerceAtLeast(0))
            .lastOrNull { entry ->
                entry.status == ModifierStatus.ACTIVE && entry.contributions.any { c ->
                    c.change in setOf(ModifierChange.ADDED, ModifierChange.MODIFIED) && (c.kind to c.id) in geometryTargets
                }
            }
        require(overwriter == null) {
            val (irKind, id) = geometryTargets.first()
            "Deformation on $irKind:$id at stage '$stage' is overwritten by active modifier ${overwriter!!.instance.id} (${overwriter.instance.type}); switch edit stage to auto/final or apply/disable the modifier"
        }
    }

    const val MIGRATION_PATH_KEY = "migration_path"

    val supported = setOf("modifier_add", "modifier_add_group", "modifier_update", "modifier_enable",
        "modifier_remove", "modifier_move", "modifier_organize", "modifier_apply", "modifier_convert", "modifier_switch", "modifier_initialize",
        "modifier_freeze_ir", "modifier_extract_overrides", "modifier_prune_orphaned_overrides",
        WorkspaceModifierUpgrade.OPERATION, WorkspaceMouthArtwork.USE_OPENING)

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel,
              work: WorkspaceRasterWork = WorkspaceRasterWork.Direct, draftInputs: WorkspaceModifierDraftInputs? = null): WorkspaceDocument {
        if (operation.operation == "modifier_initialize") return WorkspacePresetInitialize.apply(document, operation.request, work, draftInputs)
        if (operation.operation == "modifier_convert") {
            val migrationPath = operation.request[MIGRATION_PATH_KEY]?.jsonPrimitive?.contentOrNull
            if (migrationPath != null) return applyMigrationPath(document, model, migrationPath, work)
            return WorkspaceModifierConversion.convert(document, model, operation.request, work)
        }
        if (operation.operation == "modifier_freeze_ir") return WorkspaceModifierConversion.freezeEvaluatedModel(document, model, work, allowMissingPlugins = true)
        if (operation.operation == "modifier_switch") return WorkspacePresetSwitch.apply(
            document,
            operation.request.getValue("group").jsonPrimitive.content,
            work,
            model,
            operation.request["richness"]?.jsonPrimitive?.contentOrNull,
            draftInputs, skeleton = operation.request["skeleton"]?.jsonPrimitive?.booleanOrNull == true,
        )
        val stack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack) {
            "Convert legacy presets before editing a modifier stack"
        })
        val request = operation.request
        if (operation.operation == "modifier_organize") {
            val nodes = RigModifierOrganization.decode(request.getValue("nodes").jsonArray)
            RigModifierOrganization.validate(stack, nodes)
            return document.copy(rigEdits = document.rigEdits.copy(modifierStack = stack.copy(organization = nodes).toJson()))
        }
        val id = request["id"]?.jsonPrimitive?.content
        if (operation.operation == WorkspaceMouthArtwork.USE_OPENING)
            return WorkspaceMouthArtwork.useOpening(document, model, stack.instances[stack.index(requireNotNull(id))])
        val next = when (operation.operation) {
            "modifier_add" -> add(stack, request, model)
            "modifier_add_group" -> {
                val entries = request.getValue("entries").jsonArray
                require(entries.size in 1..128) { "Add 1..128 modifiers in a group" }
                val group = request.getValue("group").jsonPrimitive.content
                require(group.isNotBlank()) { "A preset group needs a name" }
                entries.fold(stack) { candidate, entry ->
                    work.checkpoint()
                    add(candidate, JsonObject(entry.jsonObject + ("group" to JsonPrimitive(group))), null)
                }
            }
            "modifier_update" -> updateConfiguration(stack, request, model)
            "modifier_rebind" -> {
                val plugin = Json.decodeFromJsonElement(ModifierPluginReference.serializer(), request.getValue("plugin"))
                val version = request["version"]?.jsonPrimitive?.intOrNull
                val current = stack.instances[stack.index(requireNotNull(id))]
                stack.rebind(current.id, plugin, version ?: current.version)
            }
            WorkspaceModifierUpgrade.OPERATION -> WorkspaceModifierUpgrade.apply(stack, request)
            "modifier_enable" -> {
                val target = requireNotNull(id)
                val enable = request.getValue("enabled").jsonPrimitive.boolean
                val updated = stack.update(target) { it.copy(enabled = enable) }
                val failed = target in stack.initializationFailures || model.modifierEvaluation?.entries.orEmpty()
                    .any { it.instance.id == target && it.status == ModifierStatus.FAILED }
                if (enable && failed) updated.copy(initializationFailures = updated.initializationFailures - target,
                    retryRevisions = updated.retryRevisions + (target to Math.addExact(updated.retryRevisions[target] ?: 0L, 1L)))
                else updated
            }
            "modifier_remove" -> stack.remove(requireNotNull(id))
            "modifier_move" -> stack.move(requireNotNull(id), request.getValue("index").jsonPrimitive.int)
            "modifier_apply" -> return if (request["scope"]?.jsonPrimitive?.contentOrNull == "selected")
                applySelected(document, model, stack, requireNotNull(id), work)
                else applyPrefix(document, model, stack, requireNotNull(id), work)
            "modifier_extract_overrides" -> extractOverrides(stack, requireNotNull(id))
            "modifier_prune_orphaned_overrides" -> pruneOrphanedOverrides(stack, requireNotNull(id), model)
            else -> error("Unsupported modifier edit: ${operation.operation}")
        }
        // Rebuilding every candidate also validates batches. Order checks are cheap enough to fail before rebuilding.
        RigModifierAlgorithms.evaluator().validateOrder(next)
        if (operation.operation == "modifier_move") {
            validateAuthorMoveOrder(next, model)
        }
        if (next == stack) return document
        val candidate = if (operation.operation == "modifier_move" && next != stack)
            movePhysicsOrder(document, model, next, requireNotNull(id)) else document
        val simulationPipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        var prepared = WorkspaceModifierSimulation.prepare(candidate, next, work,
            validatedPrefix = if (candidate == document) WorkspaceModifierSimulation.unchangedPrefix(stack, next) else 0,
            pipeline = simulationPipeline, evaluated = model,
            preserveManualBakes = operation.operation == WorkspaceModifierUpgrade.OPERATION)
        val preparedPrefix = simulationPipeline.modifierCache.snapshot
        if (preparedPrefix != null && preparedPrefix !== model.modifierEvaluation) draftInputs?.pipeline = simulationPipeline
        if (operation.operation == "modifier_add_group") {
            val added = prepared.instances.filter { entry -> stack.instances.none { it.id == entry.id } }
            val consumers = added.filter { it.type in setOf("physics", "motion", "simulation") }
            if (consumers.isNotEmpty()) {
                val addsProvider = added.any { it.type !in setOf("physics", "motion") }
                val evaluated = if (addsProvider) {
                    work.checkpoint()
                    val config = document.config()
                    PSD2LivePipeline().buildPreview(document.source, config.copy(rigEdits = config.rigEdits.copy(modifierStack = prepared.toJson())))
                } else model
                for (consumer in consumers) prepared = prepared.update(consumer.id) {
                    captureParameterProviders(it, evaluated, stopAtConsumer = addsProvider)
                }
                RigModifierAlgorithms.evaluator().validateOrder(prepared)
            }
        }
        return if (prepared == stack) document else candidate.copy(rigEdits = candidate.rigEdits.copy(modifierStack = prepared.toJson()))
    }

    /** A configuration change shared by a private render and a complete document edit. */
    fun updateConfiguration(stack: RigModifierStack, request: JsonObject, model: RigPreviewModel): RigModifierStack =
        stack.update(requireNotNull(request["id"]?.jsonPrimitive?.content)) { instance ->
            request["plugin"]?.let { require(Json.decodeFromJsonElement(ModifierPluginReference.serializer(), it) == instance.plugin) { "Modifier plugin identity does not match" } }
            request["type"]?.let { require(it.jsonPrimitive.content == instance.type) { "Modifier type does not match" } }
            val config = request.getValue("config").jsonObject
            // Validate the public configuration. The evaluator isolates artwork-specific failures later.
            if (instance.type in WorkspaceModifierSchemas.types)
                validateOperationSchema(config, WorkspaceModifierSchemas.configuration(instance.type), "config")
            captureParameterProviders(instance.copy(config = JsonObject(
                instance.config.filterKeys { it == "automatic_weights" } + config)), model)
        }

    /** Prevents reordering an author/adjustments node ahead of a modifier that created an entity it edits. */
    private fun validateAuthorMoveOrder(stack: RigModifierStack, model: RigPreviewModel) {
        val reportEntries = model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty()
        if (reportEntries.isEmpty()) return
        val creatorByEntity = HashMap<Pair<String, String>, String>()
        for (row in reportEntries) {
            val entry = row.jsonObject
            val modifierId = entry["id"]?.jsonPrimitive?.contentOrNull ?: continue
            for (item in entry["contributions"]?.jsonArray.orEmpty()) {
                val obj = item.jsonObject
                if (obj["change"]?.jsonPrimitive?.contentOrNull != "added") continue
                val kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: continue
                val entityId = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                creatorByEntity.putIfAbsent(kind to entityId, modifierId)
            }
        }
        if (creatorByEntity.isEmpty()) return
        val posById = stack.instances.withIndex().associate { it.value.id to it.index }
        for ((index, instance) in stack.instances.withIndex()) {
            if (!instance.enabled || instance.type != ModifierAuthorEdits.TYPE) continue
            val referenced = LinkedHashSet<Pair<String, String>>()
            for (t in instance.targets) referenced += t.kind to t.id
            for (cmd in stack.overrides[instance.id].orEmpty()) {
                cmd["mesh_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "mesh" to it }
                cmd["deformer_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "deformer" to it }
                cmd["parameter_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "parameter" to it }
                cmd["part_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "part" to it }
                cmd["bone_id"]?.jsonPrimitive?.contentOrNull?.let { referenced += "bone" to it }
                cmd["target"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                    when {
                        raw.startsWith("mesh:") -> referenced += "mesh" to raw.removePrefix("mesh:")
                        raw.startsWith("deformer:") -> referenced += "deformer" to raw.removePrefix("deformer:")
                        raw.startsWith("parameter:") -> referenced += "parameter" to raw.removePrefix("parameter:")
                        raw.startsWith("part:") -> referenced += "part" to raw.removePrefix("part:")
                        raw.startsWith("bone:") -> referenced += "bone" to raw.removePrefix("bone:")
                    }
                }
            }
            for ((kind, entityId) in referenced) {
                val creator = creatorByEntity[kind to entityId] ?: continue
                val creatorPos = posById[creator] ?: continue
                if (stack.instances[creatorPos].enabled && creatorPos > index) {
                    throw IllegalArgumentException("${instance.id} must follow $creator for $kind:$entityId")
                }
            }
        }
    }

    /** Moving a producer supersedes its captured group order while keeping ordinary groups in their slots. */
    private fun movePhysicsOrder(document: WorkspaceDocument, model: RigPreviewModel, stack: RigModifierStack, moved: String): WorkspaceDocument {
        if (document.rigEdits.physicsOrder.isEmpty()) return document
        val reported = HashMap<String, String>()
        for (row in model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty()) {
            val entry = row.jsonObject
            for (item in entry.getValue("contributions").jsonArray.map { it.jsonObject }) {
                if (item.getValue("kind").jsonPrimitive.content == "physics" && item.getValue("change").jsonPrimitive.content == "added")
                    reported[item.getValue("id").jsonPrimitive.content] = entry.getValue("id").jsonPrimitive.content
            }
        }
        val order = (document.rigEdits.physicsOrder + model.rig.modifierOutput?.physics?.groups.orEmpty().map { it.id }).distinct()
        val owners = order.mapNotNull { group ->
            val owner = stack.instances.firstOrNull { entry -> entry.localOutputName(group)?.let { it == "physics" || it.startsWith("physics:") } == true }?.id
                ?: reported[group]?.takeIf { id -> stack.instances.any { it.id == id } }
            owner?.let { group to it }
        }.toMap()
        if (moved !in owners.values) return document
        val positions = stack.instances.mapIndexed { index, instance -> instance.id to index }.toMap()
        val sorted = order.filter { it in owners }.sortedBy { positions.getValue(owners.getValue(it)) }.iterator()
        val reordered = order.map { if (it in owners) sorted.next() else it }
        return document.copy(rigEdits = document.rigEdits.copy(physicsOrder = reordered))
    }

    private fun add(stack: RigModifierStack, request: JsonObject, model: RigPreviewModel?): RigModifierStack {
        val targets = request.getValue("targets").jsonArray.map { value -> value.jsonObject.let {
            ModifierTarget(it.getValue("kind").jsonPrimitive.content, it.getValue("id").jsonPrimitive.content)
        } }
        val type = request.getValue("type").jsonPrimitive.content
        val config = request.getValue("config").jsonObject
        val requestedId = request["id"]?.jsonPrimitive?.content
        if (type == ModifierAuthorEdits.TYPE) {
            return ModifierAuthorEdits.insert(
                stack = stack,
                targets = targets,
                id = requestedId,
                index = request["index"]?.jsonPrimitive?.int,
                config = config,
            )
        }
        val requestedPlugin = request["plugin"]?.let { Json.decodeFromJsonElement(ModifierPluginReference.serializer(), it) }
        val devEntry = requestedPlugin?.let { PluginDevArtifactStore.resolve(it) }
        val registry = if (devEntry != null) {
            RigModifierRegistry(ModifierPluginCatalog.definitions(references = setOf(requestedPlugin), overlayPackages = listOf(devEntry)))
        } else {
            RigModifierAlgorithms.registry
        }
        val stored = registry.storedType(type)
        val requestedVersion = request["version"]?.jsonPrimitive?.int
        val version = requestedVersion
            ?: devEntry?.manifest?.algorithms?.firstOrNull { it.type == type }?.version
            ?: registry.defaultDefinition(type)?.version
            ?: error("Unknown modifier algorithm: $type")
        val resolvedPlugin = requestedPlugin ?: ModifierPluginCatalog.algorithm(type, version)?.first?.reference
        if (devEntry != null) {
            PluginDevArtifactStore.adoptByReference(devEntry.reference, request["project_id"]?.jsonPrimitive?.contentOrNull ?: "workspace")
        }
        val outputAliases = if (stored == "swing") {
            runCatching {
                val chosenId = stack.peekNextId(requestedId)
                SemanticOutputAliases.forSwing(chosenId, io.github.psd2live.algorithms.swing.RigSwingEdit.fromJson(config))
            }.getOrDefault(emptyMap())
        } else {
            emptyMap()
        }
        val candidate = stack.add(stored, version, targets, config,
            request["group"]?.jsonPrimitive?.content, requestedId,
            outputAliases = outputAliases, plugin = resolvedPlugin)
        val instance = candidate.instances.last()
        registry.definition(instance)
        val captured = if (model == null) candidate else candidate.update(instance.id) { captureParameterProviders(it, model) }
        return request["index"]?.let { captured.move(instance.id, it.jsonPrimitive.int) } ?: captured
    }

    internal fun captureParameterProviders(instance: RigModifierInstance, model: RigPreviewModel,
                                          stopAtConsumer: Boolean = false): RigModifierInstance {
        val parameters = when (instance.type) {
            "physics" -> RigPhysicsEdit.fromJson(instance.config).parameters.toSet()
            "motion" -> MotionClips.fromJson(instance.config).curves.mapTo(HashSet()) { it.parameterId }
            "simulation" -> io.github.psd2live.algorithms.simulation.RigSimEdit.fromJson(instance.config).let {
                it.inputs.mapTo(HashSet()) { input -> input.parameter } + it.staticInputs.orEmpty()
            }
            else -> return instance
        }
        val providers = instance.parameterProviders.filterKeys { it in parameters }.toMutableMap()
        for (row in model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty()) {
            val report = row.jsonObject
            val id = report.getValue("id").jsonPrimitive.content
            if (id == instance.id) {
                if (stopAtConsumer) break
                continue
            }
            for (raw in report.getValue("contributions").jsonArray) {
                val item = raw.jsonObject
                if (item.getValue("kind").jsonPrimitive.content != "parameter" ||
                    item.getValue("change").jsonPrimitive.content != "added") continue
                val parameter = item.getValue("id").jsonPrimitive.content
                if (parameter in parameters) providers.putIfAbsent(parameter, id)
            }
        }
        return instance.copy(parameterProviders = providers)
    }

    private fun applySelected(document: WorkspaceDocument, model: RigPreviewModel, stack: RigModifierStack,
                              id: String, work: WorkspaceRasterWork): WorkspaceDocument {
        val index = stack.index(id)
        require(id !in stack.appliedNodes) { "This content is already applied" }
        require(stack.instances[index].enabled) { "Enable the selected modifier before applying its output" }
        // Clean Apply exit: when no unapplied upstream instances precede [id] (effective prefix at index 0),
        // promote directly to a clean prefix apply instead of leaving a ghost frozen node in appliedNodes.
        if (RigModifierEvaluator.canPromoteSelectedToPrefix(stack, id)) {
            return applyPrefix(document, model, stack, id, work)
        }
        work.progress(.1f, "Materializing selected modifier")
        val next = ModifierPluginStore.shared.withArchivedBundles(stack.runtimePluginReferences()) {
            ModifierPluginWorkers.openSession().use { session ->
                RigModifierAlgorithms.evaluator(RigModifierSource.of(model), stack, workerSession = session)
                    .applySelected(RigModifierPipeline.input(model), stack, id, work::checkpoint)
            }
        }
        val candidate = document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
        work.progress(.7f, "Verifying applied content and downstream dependencies")
        val verified = PSD2LivePipeline().buildPreview(candidate.source, candidate.config(),
            ProgressListener { _, _ -> work.checkpoint() })
        require(RigIrCompiler.compile(verified) == RigIrCompiler.compile(model)) { "Applying selected content would change the complete model" }
        work.checkpoint()
        return candidate
    }

    private fun applyPrefix(document: WorkspaceDocument, model: RigPreviewModel, stack: RigModifierStack,
                            id: String, work: WorkspaceRasterWork): WorkspaceDocument {
        work.progress(.1f, "Evaluating modifier prefix")
        val input = RigModifierPipeline.input(model)
        val applied = ModifierPluginStore.shared.withArchivedBundles(stack.runtimePluginReferences()) {
            ModifierPluginWorkers.openSession().use { session ->
                RigModifierAlgorithms.evaluator(RigModifierSource.of(model), stack, workerSession = session)
                    .applyThrough(input, stack, id, work::checkpoint)
            }
        }
        val consumed = stack.instances.take(stack.index(id) + 1)
        val materializedNodes = consumed.mapNotNull { stack.appliedNodes[it.id] }
        val dormantPhysics = materializedNodes.flatMap { node -> node.authoredPhysics.map(RigPhysicsEdit::fromJson)
            .filter { it.id in node.disabledPhysics } }.associateBy { it.id }
        val dormantMotions = materializedNodes.flatMap { it.authoredMotions.orEmpty().map(MotionClips::fromJson) }
            .filterNot { it.enabled }
        val existingPhysics = document.rigEdits.physicsEdits
        val inputPhysics = input.physics.groups.associateBy { it.id }
        val changedPhysics = applied.authored.physics.groups.filter { inputPhysics[it.id] != it }
            .associate { it.id to Physics3Json.setting(it) }
        val addedPhysics = changedPhysics.values.filter { it.id !in inputPhysics }
        require(addedPhysics.none { new -> existingPhysics.any { it.id == new.id } }) {
            "An applied physics group collides with ordinary content"
        }
        val removedPhysics = inputPhysics.keys - applied.authored.physics.groups.mapTo(HashSet()) { it.id }
        val physics = (existingPhysics.filterNot { it.id in removedPhysics }.map { changedPhysics[it.id] ?: it } + addedPhysics)
            .associateBy { it.id }.plus(dormantPhysics).values.toList()
        val previousClips = document.rigEdits.motionClips.associateBy { it.id }
        val records = materializedNodes.flatMap { it.authoredMotions.orEmpty().map(MotionClips::fromJson) }.associateBy { it.id }
        val clips = applied.authored.clips.map { generated ->
            val owner = consumed.singleOrNull { it.type == "motion" && it.outputId("motion") == generated.id }
            val source = records[generated.id] ?: owner?.let { MotionClips.fromJson(it.config) } ?: previousClips[generated.id]
            val record = source?.takeIf { it.curves.map(MotionGenerator::curve) == generated.curves &&
                it.events.map { event -> io.github.psd2live.format.model.ClipEvent(event.time, event.value) } == generated.events }
                ?: AppliedMotionRecords.record(generated, applied.authored.parameters)
            record.copy(id = generated.id, name = generated.name, builtin = null, enabled = true,
                fileStem = generated.file, exportGroup = generated.group, duration = generated.duration,
                fps = generated.fps, loop = generated.loop, fadeIn = generated.fadeIn ?: 1f, fadeOut = generated.fadeOut ?: 1f,
                runtimeDefaultFades = generated.fadeIn == null && generated.fadeOut == null,
                capturedRanges = applied.authored.parameters.filter { parameter -> record.curves.any { it.parameterId == parameter.id } }
                    .associate { it.id to MotionParameterRange(it.min, it.max, it.repeat) })
        }
        val consumedMotionIds = input.clips.mapTo(HashSet()) { it.id } + clips.map { it.id } + dormantMotions.map { it.id }
        val retainedDormant = document.rigEdits.motionClips.filter { it.id !in consumedMotionIds }
        val nextClips = (clips + retainedDormant + dormantMotions).distinctBy { it.id }
        val rawMotions = (materializedNodes.flatMap { it.materializedMotions() } + applied.authored.clips).associateBy { it.id }
        val motionSources = document.rigEdits.motionSources.filterKeys { id -> nextClips.any { it.id == id } }.toMutableMap()
        for (clip in nextClips) rawMotions[clip.id]?.let { motionSources[clip.id] = AppliedMotionRecords.source(clip, it) }
        val authored = model.authored.copy(rig = model.authored.rig.withModifierMeshes(
            RigIrMapper.fromIr(applied.authored), applied.authored.textures.tileArt).copy(
            modifierOutput = null, modifierReport = null, authoredRestPose = applied.authored.restPose,
            authoredVirtualBones = applied.authored.advanced.virtualBones, authoredParameterRoles = applied.authored.parameterRoles))
        val binding = model.sources.bindingKey ?: if (model.config.rigEdits.importedCmo3 != null) "cmo3-import"
            else PSD2LivePipeline().bindingKey(document.source, RigModifierPipeline.ordinaryConfig(model.config).copy(meshOnly = true))
        val checkpoint = RigCheckpoint.encode(authored, binding)
        val clearBakedSkeleton = applied.stack.instances.isEmpty() && consumed.any { it.type == SkeletonSkinModifier.TYPE }
        val overlay = document.rigEdits.copy(authoringJournal = document.rigEdits.authoringJournal + checkpoint,
            modifierStack = applied.stack.toJson(), physicsEdits = physics,
            disabledPhysicsIds = (document.rigEdits.disabledPhysicsIds - removedPhysics) + dormantPhysics.keys,
            // The applied groups can already be interleaved with groups from the remaining stack.
            physicsOrder = (document.rigEdits.physicsOrder + applied.result.rig.physics.groups.map { it.id }).distinct(),
            motionClips = nextClips, motionSources = motionSources,
            skeleton = if (clearBakedSkeleton) null else document.rigEdits.skeleton)
        val candidate = document.copy(rigEdits = overlay)
        work.checkpoint()
        work.progress(.7f, "Verifying applied modifier content")
        val rebuilt = PSD2LivePipeline().buildPreview(candidate.source, candidate.config())
        val actual = RigIrCompiler.compile(rebuilt)
        val expected = RigIrCompiler.compile(model)
        require(actual == expected) {
            val fields = io.github.psd2live.format.model.RigIR::class.java.declaredFields
                .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.filter { field ->
                    field.isAccessible = true
                    field.get(actual) != field.get(expected)
                }.joinToString { it.name }
            val failures = rebuilt.modifierEvaluation?.entries.orEmpty()
                .filter { it.instance.enabled && it.status != ModifierStatus.ACTIVE }
                .joinToString("; ") { "${it.instance.id}: ${it.error ?: it.status}" }
            if (failures.isNotEmpty()) "Applying modifiers would change the current result ($fields; $failures)"
            else "Applying modifiers would change the current result ($fields)"
        }
        return candidate
    }

    /** Move legacy overrides attached to a procedural modifier into an explicit reorderable manual-edit stage immediately after it. */
    private fun extractOverrides(stack: RigModifierStack, id: String): RigModifierStack {
        val idx = stack.index(id)
        val instance = stack.instances[idx]
        require(instance.type != ModifierAuthorEdits.TYPE) { "Manual edit stage $id already holds its edits explicitly" }
        val existing = stack.overrides[id].orEmpty()
        if (existing.isEmpty()) return stack
        val inserted = ModifierAuthorEdits.insert(stack, instance.targets, index = idx + 1)
        val authorId = inserted.instances[idx + 1].id
        val rewritten = existing.map { cmd ->
            if (cmd["generator"]?.jsonPrimitive?.contentOrNull == "modifier:$id") {
                JsonObject(cmd + ("generator" to JsonPrimitive("modifier:$authorId")))
            } else cmd
        }
        return inserted.withOverrides(id, emptyList()).withOverrides(authorId, rewritten)
    }

    /** Drops orphaned post-modifier overrides on [id] while retaining override commands that still bind cleanly. */
    private fun pruneOrphanedOverrides(stack: RigModifierStack, id: String, model: RigPreviewModel): RigModifierStack {
        val idx = stack.index(id)
        val instance = stack.instances[idx]
        val existing = stack.overrides[id].orEmpty()
        if (existing.isEmpty()) return stack
        val source = RigModifierSource.of(model)
        val cachedStageIr = if (instance.enabled) {
            model.modifierEvaluation?.let { snap ->
                snap.generatedOutputs.getOrNull(idx)?.takeIf {
                    snap.stack.instances.getOrNull(idx)?.id == id
                }
            }
        } else null
        val stageIr = cachedStageIr ?: run {
            val probeInstance = if (instance.enabled) instance else instance.copy(enabled = true)
            val prefix = stack.copy(
                instances = stack.instances.take(idx) + probeInstance,
                overrides = stack.overrides - id,
            )
            ModifierPluginStore.shared.withArchivedBundles(prefix.runtimePluginReferences()) {
                ModifierPluginWorkers.openSession().use { session ->
                    RigModifierAlgorithms.evaluator(source, prefix, workerSession = session)
                        .evaluate(RigModifierPipeline.input(model), prefix, isolateFailures = true)
                        .rig
                }
            }
        }
        val retained = RigModifierAlgorithms.filterValidOverrides(stageIr, instance, existing, source, stack)
        return if (retained.size == existing.size) stack else stack.withOverrides(id, retained)
    }

    /**
     * Executes an explicit open-time migration path (`lossless_solidify`, `recompute_modern`, `import_pure_ir`,
     * or `read_only_inspect`) and guarantees `meshSeeds`, `splitDrawableIds`, and `landmarks` are solidified.
     */
    internal fun applyMigrationPath(
        document: WorkspaceDocument,
        model: RigPreviewModel,
        pathWire: String,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        return when (pathWire.lowercase()) {
            "read_only_inspect" -> document
            "import_pure_ir" -> solidifyBaseFoundation(
                WorkspaceModifierConversion.freezeEvaluatedModel(document, model, work, allowMissingPlugins = true),
                model,
            )
            "recompute_modern" -> {
                val converted = if (document.rigEdits.modifierStack == null) {
                    WorkspaceModifierConversion.convert(
                        document = document,
                        model = model,
                        request = buildJsonObject {
                            put("mode", "stack")
                            put("accept_differences", true)
                        },
                        work = work,
                    )
                } else document
                recomputeModernFoundation(converted, model, work)
            }
            "lossless_solidify" -> {
                val converted = if (document.rigEdits.modifierStack == null) {
                    val stackPreview = runCatching {
                        WorkspaceModifierConversion.preview(document, model, WorkspaceModifierConversion.Mode.STACK, work)
                    }.getOrNull()
                    if (stackPreview != null && stackPreview.exactMatch) {
                        stackPreview.candidate
                    } else {
                        WorkspaceModifierConversion.freezeEvaluatedModel(document, model, work, allowMissingPlugins = true)
                    }
                } else document
                solidifyBaseFoundation(converted, model)
            }
            else -> throw IllegalArgumentException("Unsupported migration path: $pathWire")
        }
    }

    /**
     * Path B (`recompute_modern`) foundation rebuild: recomputes fresh neutral `meshSeeds` under current modern mesh
     * generation settings (`RigBuilder.buildGridMesh`), resamples per-vertex/per-edge weights and simulation bindings
     * across topology transitions via [MeshSpatialResampler], and refreshes [MetaRigLandmarks] from the recomputed geometry.
     */
    internal fun recomputeModernFoundation(
        document: WorkspaceDocument,
        previousModel: RigPreviewModel,
        work: WorkspaceRasterWork = WorkspaceRasterWork.Direct,
    ): WorkspaceDocument {
        if (document.rigEdits.importedCmo3 != null || document.source.layers.isEmpty()) {
            return solidifyBaseFoundation(document, previousModel)
        }
        work.checkpoint()
        val overlay = document.rigEdits
        val stack = overlay.modifierStack?.let(RigModifierStack::fromJson)
        val currentConfig = document.config()
        val seededConfig = RigMeshSeed.seedRecipeConfig(currentConfig, stack)
        val modernConfig = if (seededConfig.recipe.modern) seededConfig
            else seededConfig.copy(recipe = seededConfig.recipe.copy(modern = true))
        val modernSettings = if (currentConfig.recipe.modern) document.settings
            else WorkspaceSettingsCodec.encode(currentConfig.copy(recipe = modernConfig.recipe))

        val freshSeeds = RigMeshSeed.captureNeutral(previousModel, modernConfig)
        if (freshSeeds.isEmpty()) {
            return solidifyBaseFoundation(document, previousModel)
        }
        val validLayers = document.source.layers.mapTo(HashSet()) { it.id.raw }
        val nextPins = RigMeshSeed.pinnedDrawableIds(
            model = previousModel,
            existing = overlay.splitDrawableIds,
            seeds = freshSeeds,
            validLayerIds = validLayers,
        )
        // Remove stale journaled mesh seeds so RigMeshSeed.layers uses the freshly recomputed meshSeeds.
        val cleanJournal = overlay.authoringJournal.filterNot {
            it["op"]?.jsonPrimitive?.contentOrNull == RigMeshSeed.OP
        }
        val baseReseededEdits = overlay.copy(
            meshSeeds = freshSeeds,
            splitDrawableIds = nextPins,
            authoringJournal = cleanJournal,
            landmarks = null,
        )
        // Compute old->new mesh transitions directly from previousModel.baseRig and freshSeeds so weights,
        // vertex groups, deform influences, colliders, and simulation bakes are resampled BEFORE replaying
        // the authoring journal on the recomputed topology.
        val prevCanvas = io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig(previousModel.baseRig.puppet)
            .drawables.associateBy { it.id.raw }
        val transitions = LinkedHashMap<String, MeshSpatialResampler.MeshTransition>()
        for ((_, seedObj) in freshSeeds) {
            val decoded = runCatching { ArtPrimitiveV2.decodePrimitive(seedObj, 0) }.getOrNull() ?: continue
            val meshId = decoded.drawableId.raw
            val oldMesh = prevCanvas[meshId]?.mesh ?: continue
            if (oldMesh.positions.contentEquals(decoded.positions) && oldMesh.indices.contentEquals(decoded.triangles)) continue
            transitions[meshId] = MeshSpatialResampler.MeshTransition(
                meshId = meshId,
                oldCanvasPositions = oldMesh.positions,
                oldIndices = oldMesh.indices,
                newCanvasPositions = decoded.positions,
                newIndices = decoded.triangles,
            )
        }
        val resampledEdits = if (transitions.isEmpty()) {
            baseReseededEdits
        } else {
            MeshSpatialResampler.resampleOverlay(
                overlay = baseReseededEdits,
                transitions = transitions,
                resampleJournal = true,
                migrateSimBakes = true,
            )
        }
        val resampledDoc = document.copy(
            settings = modernSettings,
            meshSource = null,
            generationSource = null,
            rigEdits = resampledEdits,
        )
        work.checkpoint()
        val pipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }
        val finalPreview = pipeline.buildPreview(
            resampledDoc.source,
            resampledDoc.config(),
            ProgressListener { _, _ -> work.checkpoint() },
        )
        val compiledIr = runCatching { RigIrCompiler.compile(finalPreview, allowMissingPlugins = true) }.getOrNull()
        val refreshedLandmarks = runCatching {
            io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.capture(
                analysis = finalPreview.analysis,
                config = resampledDoc.config(),
                layersByMesh = finalPreview.rig.layerIdByDrawableId,
                rig = compiledIr,
            )
        }.getOrNull() ?: compiledIr?.authoring?.landmarks
        return resampledDoc.copy(
            rigEdits = resampledDoc.rigEdits.copy(
                landmarks = refreshedLandmarks,
            ),
        )
    }

    /** Captures exact existing neutral mesh vertices from [model.baseRig] without recomputing under newer settings. */
    private fun captureExistingNeutral(model: RigPreviewModel, fallbackConfig: PipelineConfig): Map<String, JsonObject> {
        val base = model.baseRig
        val analysis = model.modifierAuthorAnalysis ?: model.analysis
        val layersById = analysis.layers.associateBy { it.source.id.raw }
        val captured = LinkedHashMap<String, JsonObject>()
        fun floats(values: FloatArray) = JsonArray(values.map(::JsonPrimitive))
        for (drawable in base.puppet.drawables) {
            val layerId = base.ownLayerIdByDrawableId[drawable.id.raw]
                ?: base.layerIdByDrawableId[drawable.id.raw]
                ?: continue
            if (MouthLipLayer.isLipId(layerId) || layerId in captured) continue
            val layer = layersById[layerId] ?: continue
            if (layer.source is MouthLipLayer || layer.opaquePixels <= 0) continue
            val mesh = drawable.mesh ?: continue
            if (mesh.positions.isEmpty() || mesh.indices.isEmpty()) continue
            val mapping = io.github.psd2live.rig.model.drawableSpaceMappingRig(base.puppet, emptyMap(), drawable.id) ?: continue
            val texture = runCatching { RasterMeshJournal.TextureCoordinates(base.puppet, drawable) }.getOrNull() ?: continue
            val world = mapping.localToWorld(mesh.positions)
            val canvas = FloatArray(world.size) { idx -> if (idx % 2 == 0) world[idx] else -world[idx] }
            val canvasUvs = texture.toCanvas(mesh.uvs)
            val bounds = layer.source.bounds
            val semantic = layer.semantic
            captured[layerId] = buildJsonObject {
                put("id", drawable.id.raw); put("layer_id", layerId); put("source_id", texture.sourceId.raw); put("name", layer.source.name)
                put("parent", JsonNull)
                put("source_bounds", floats(floatArrayOf(bounds.left.toFloat(), bounds.top.toFloat(),
                    (bounds.left + bounds.width).toFloat(), (bounds.top + bounds.height).toFloat())))
                put("neutral_bounds", floats(floatArrayOf(
                    canvas.indices.step(2).minOf { canvas[it] }, canvas.indices.step(2).minOf { canvas[it + 1] },
                    canvas.indices.step(2).maxOf { canvas[it] }, canvas.indices.step(2).maxOf { canvas[it + 1] })))
                put("classification", ArtPrimitiveV2.encodeClassification(LayerClassificationOverride(
                    semantic.type, semantic.tag, semantic.side, semantic.parameter, semantic.switchId)))
                putJsonObject("mesh") {
                    put("canvas_positions", floats(canvas)); put("canvas_uvs", floats(canvasUvs))
                    put("triangles", JsonArray(mesh.indices.map(::JsonPrimitive)))
                }
                put("fixed_topology", false); put("frozen_axes", JsonArray(emptyList())); put("authored", JsonObject(emptyMap()))
            }
        }
        val missingLayers = analysis.layers.mapNotNull { layer ->
            val lid = layer.source.id.raw
            if (layer.source is MouthLipLayer || MouthLipLayer.isLipId(lid) || layer.opaquePixels <= 0 || lid in captured) null else lid
        }.toSet()
        if (missingLayers.isNotEmpty()) {
            captured.putAll(RigMeshSeed.captureNeutral(model, fallbackConfig, layers = missingLayers))
        }
        return captured.toSortedMap()
    }

    /** Ensures `meshSeeds`, `splitDrawableIds`, and `landmarks` are solidified on [document.rigEdits] while preserving existing neutral geometry. */
    internal fun solidifyBaseFoundation(document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        if (document.rigEdits.importedCmo3 != null) return document
        val overlay = document.rigEdits
        val stack = overlay.modifierStack?.let(RigModifierStack::fromJson)
        val config = document.config()
        val validLayers = document.source.layers.mapTo(HashSet()) { it.id.raw }
        val nextSeeds = if (overlay.meshSeeds.isNotEmpty() || document.source.layers.isEmpty()) {
            overlay.meshSeeds
        } else {
            val seedConfig = RigMeshSeed.seedRecipeConfig(config, stack)
            captureExistingNeutral(model, seedConfig)
        }
        val nextPins = RigMeshSeed.pinnedDrawableIds(
            model = model,
            existing = overlay.splitDrawableIds,
            seeds = nextSeeds,
            validLayerIds = validLayers,
        )
        val nextLandmarks = overlay.landmarks ?: run {
            val compiledIr = runCatching { RigIrCompiler.compile(model, allowMissingPlugins = true) }.getOrNull()
            compiledIr?.authoring?.landmarks ?: runCatching {
                io.github.psd2live.core.modifier.source.MetaRigLandmarksExtractor.capture(
                    analysis = model.analysis,
                    config = config,
                    layersByMesh = model.rig.layerIdByDrawableId,
                    rig = compiledIr,
                )
            }.getOrNull()
        }
        if (nextSeeds == overlay.meshSeeds && nextPins == overlay.splitDrawableIds && nextLandmarks == overlay.landmarks) {
            return document
        }
        return document.copy(
            rigEdits = overlay.copy(
                meshSeeds = nextSeeds,
                splitDrawableIds = nextPins,
                landmarks = nextLandmarks,
            ),
        )
    }
}
