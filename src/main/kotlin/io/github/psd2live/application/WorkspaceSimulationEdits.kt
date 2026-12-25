package io.github.psd2live.application

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.core.*
import io.github.psd2live.core.sim.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.project.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import kotlin.coroutines.CoroutineContext

/** An adapter may observe progress and request cancellation; it does not prepare simulation edits. */
internal interface WorkspaceSimulationWork {
    fun <T> run(id: String, action: (progress: (Float) -> Unit, cancelled: () -> Boolean) -> T): T

    object Direct : WorkspaceSimulationWork {
        override fun <T> run(id: String, action: ((Float) -> Unit, () -> Boolean) -> T): T = action({}, { false })
    }
}

/** Synchronous solver loops observe the originating coroutine, even before the next suspension. */
internal fun WorkspaceSimulationWork.cancellable(context: CoroutineContext,
    progress: (String, Float) -> Unit = { id, value -> context[WorkspaceJobContext]?.progress(0.1f + 0.75f * value, "Baking simulation $id") },
): WorkspaceSimulationWork {
    val observer = this
    return object : WorkspaceSimulationWork {
        private var progressHigh = 0f
        override fun <T> run(id: String, action: ((Float) -> Unit, () -> Boolean) -> T): T = observer.run(id) { report, cancelled ->
            fun check() { context.ensureActive(); if (cancelled()) throw CancellationException("Simulation bake cancelled") }
            check()
            val result = action({ value ->
                check(); progressHigh = maxOf(progressHigh, value); progress(id, progressHigh); report(value)
            }, { check(); false })
            check()
            result
        }
    }
}

internal data class WorkspaceSimulationCandidate(val document: WorkspaceDocument, val report: JsonObject = JsonObject(emptyMap()))

/** Pure document preparation shared by single calls, GUI commands and ordered atomic batches. */
internal object WorkspaceSimulationEdits {
    /** Below this share of the simulated motion reproduced, or past this 95th-percentile miss, a preset's bake is flagged. */
    private const val MIN_FIT_R2 = 0.6f
    private const val MAX_ERROR_P95_PX = 20f

    private val pipeline = PSD2LivePipeline()
    val supported = setOf("simulation_put", "simulation_delete", "simulation_bake", "simulation_clear_bake", "model_apply_preset")

    /** [autoBake] overrides each simulation's own setting for the bakes a put or preset makes; false leaves them to the caller. */
    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, preview: RigPreviewModel,
              work: WorkspaceSimulationWork = WorkspaceSimulationWork.Direct, autoBake: Boolean? = null): WorkspaceSimulationCandidate {
        val request = operation.request
        val owner = request["id"]?.jsonPrimitive?.content?.let { SimulationCatalog.owner(document.rigEdits, it) }
        if (owner != null) return modifier(operation, document, preview, owner, work)
        return when (operation.operation) {
            "simulation_put" -> put(document, preview, request, autoBake, work)
            "simulation_delete" -> WorkspaceSimulationCandidate(remove(document, request.text("id")))
            "simulation_clear_bake" -> WorkspaceSimulationCandidate(withBakes(document, mapOf(request.text("id") to null)))
            "simulation_bake" -> {
                val id = request.text("id")
                val bake = work.run(id) { progress, cancelled -> SimAuthoring.bake(document.rigEdits, SimAuthoring.AuthoredRigs(preview::authoredPuppet), id, progress, cancelled) }
                WorkspaceSimulationCandidate(withBakes(document, mapOf(id to bake)), bake.summary())
            }
            "model_apply_preset" -> {
                requireLegacySimulationPreset(document)
                when (val name = request.text("preset")) {
                    "classic_front_hair", "classic_back_hair" -> WorkspaceSimulationCandidate(classicHair(document,
                        name == "classic_front_hair", request["sway"]?.jsonPrimitive?.boolean ?: true))
                    "remove_clothing" -> WorkspaceSimulationCandidate(removeClothing(document))
                    else -> preset(document, preview, ModelPresets.Preset.parse(name),
                        request["layers"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty(), work, autoBake)
                }
            }
            else -> throw IllegalArgumentException("Not a simulation edit: ${operation.operation}")
        }
    }

    private fun modifier(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, preview: RigPreviewModel,
                         owner: RigModifierInstance, work: WorkspaceSimulationWork): WorkspaceSimulationCandidate {
        val saved = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack))
        val source = RigSimEdit.fromJson(owner.config)
        val directionPatch = operation.request[SimTextureDirections.FIELD]
        val paintedTargets = directionPatch?.jsonArray.orEmpty().mapNotNull { raw ->
            val field = raw.jsonObject
            field.getValue("mesh").jsonPrimitive.content.takeIf { field.getValue("triangles").jsonArray.isNotEmpty() }
        }
        val moved = if (operation.operation == "simulation_bake" || paintedTargets.isNotEmpty()) {
            WorkspaceMeshPointEdits.simulationInput(preview, (source.targets + source.colliders.map { it.mesh } + paintedTargets).toSet())
        } else null
        val stack = moved ?: saved
        val next = when (operation.operation) {
            "simulation_delete" -> stack.remove(owner.id)
            "simulation_clear_bake" -> stack.update(owner.id) { it.withoutBake() }
            "simulation_bake" -> stack.update(owner.id) { it.copy(enabled = true,
                config = JsonObject(it.config - setOf("bake", "enabled", "auto_bake")), inputFingerprint = null) }
            "simulation_put" -> {
                val requested = RigSimEdit.fromJson(JsonObject(source.toJson() + (operation.request - SimTextureDirections.FIELD)))
                    .copy(id = source.id).withTextureDirectionPatch(directionPatch)
                if (directionPatch != null) {
                    val input = if (moved == null) simulationInput(preview, owner.id) else preview.rig.puppet
                    SimTextureDirections.validatePaint(RigIrMapper.toIr(input), requested, directionPatch)
                }
                val updated = stack.update(owner.id) {
                    // Serialization omits empty texture directions, collision paint, walls and obstacle lists.
                    var retained = it.config - SimTextureDirections.FIELD
                    if ("obstacles" in operation.request && requested.colliders.isEmpty()) retained = retained - "obstacles"
                    if (io.github.psd2live.core.sim.SimCollisionPaint.FIELD in operation.request && requested.collisionPaint.isEmpty())
                        retained = retained - io.github.psd2live.core.sim.SimCollisionPaint.FIELD
                    if ("walls" in operation.request && requested.walls.isEmpty()) retained = retained - "walls"
                    it.copy(enabled = requested.enabled,
                        targets = requested.targets.map { target -> ModifierTarget("mesh", target) },
                        config = JsonObject(retained + requested.copy(enabled = true, autoBake = true).toJson()))
                }
                if (paintedTargets.isEmpty()) updated else upgradePaintPackage(updated, owner)
            }
            else -> error("Unsupported simulation modifier operation: ${operation.operation}")
        }
        RigModifierAlgorithms.evaluator().validateOrder(next)
        val prepared = work.run(owner.id) { progress, cancelled ->
            val observer = object : WorkspaceRasterWork {
                override fun checkpoint() { if (cancelled()) throw CancellationException("Simulation bake cancelled") }
                override fun progress(fraction: Float, message: String) { checkpoint(); progress(fraction) }
            }
            WorkspaceModifierSimulation.prepare(document, next, observer,
                validatedPrefix = WorkspaceModifierSimulation.unchangedPrefix(saved, next), evaluated = preview)
        }
        val bake = prepared.instances.firstOrNull { it.id == owner.id }?.let { RigSimEdit.fromJson(it.config).bake }
        return WorkspaceSimulationCandidate(document.copy(rigEdits = document.rigEdits.copy(modifierStack = prepared.toJson())),
            if (operation.operation == "simulation_bake") bake?.summary() ?: JsonObject(emptyMap())
            else buildJsonObject { bake?.let { put("bake", it.summary()) } })
    }

    private fun upgradePaintPackage(stack: RigModifierStack, owner: RigModifierInstance): RigModifierStack {
        val pinned = owner.plugin ?: return stack
        val bundled = requireNotNull(BuiltinModifierPlugins.reference(owner.type, owner.version))
        require(pinned.id == bundled.id) { "${owner.id}: this package does not support texture directions" }
        // The built-in solver first supported paint in 1.0.14. Keep exact revisions that already support it.
        val firstPaintVersion = ModifierPluginVersion.parse("1.0.14")
        val oldVersion = ModifierPluginVersion.parse(pinned.version, legacy = true)
        return if (oldVersion < firstPaintVersion) stack.rebind(owner.id, bundled) else stack
    }

    private fun simulationInput(preview: RigPreviewModel, id: String): io.github.psd2live.rig.model.PuppetModel {
        val snapshot = preview.modifierEvaluation ?: return preview.rig.puppet
        val index = snapshot.stack.instances.indexOfFirst { it.id == id }
        if (index < 0) return preview.rig.puppet
        return RigIrMapper.fromIr(if (index == 0) snapshot.authored else snapshot.outputs[index - 1])
    }

    fun put(document: WorkspaceDocument, preview: RigPreviewModel, arguments: JsonObject, autoBake: Boolean? = null,
            work: WorkspaceSimulationWork = WorkspaceSimulationWork.Direct): WorkspaceSimulationCandidate {
        val id = arguments.text("id")
        SimulationCatalog.owner(document.rigEdits, id)?.let {
            return modifier(WorkspaceDocumentOperation("simulation_put", arguments), document, preview, it, work)
        }
        if (document.rigEdits.modifierStack != null) {
            val source = RigSimEdit.fromJson(arguments)
            SimAuthoring.validate(preview.rig.puppet, source)
            val stack = RigModifierStack.fromJson(document.rigEdits.modifierStack)
            val added = stack.add("simulation", 1, source.targets.map { ModifierTarget("mesh", it) }, source.toJson(), id = id)
            val candidate = document.copy(rigEdits = document.rigEdits.copy(modifierStack = added.toJson()))
            return modifier(WorkspaceDocumentOperation("simulation_put", arguments), candidate, preview, added.instances.last(), work)
        }
        val put = SimAuthoring.put(document.rigEdits, preview.rig.puppet, arguments)
        val (overlay, failure) = work.run(id) { progress, cancelled ->
            SimAuthoring.rebaked(put, SimAuthoring.AuthoredRigs(preview::authoredPuppet), id, progress, cancelled, autoBake)
        }
        val bake = overlay.simEdits.single { it.id == id }.bake
        val report = buildJsonObject {
            if (failure != null) put("bake_error", failure)
            else if (bake !== put.simEdits.single { it.id == id }.bake && bake != null) put("bake", bake.summary())
        }
        return WorkspaceSimulationCandidate(document.copy(rigEdits = overlay, settings = physicsSettings(document.settings, bake != null)), report)
    }

    fun preset(document: WorkspaceDocument, preview: RigPreviewModel, preset: ModelPresets.Preset, layers: Set<String>,
               work: WorkspaceSimulationWork = WorkspaceSimulationWork.Direct, autoBake: Boolean? = null,
               allowNoLooseClothing: Boolean = false): WorkspaceSimulationCandidate {
        requireLegacySimulationPreset(document)
        require(layers.all { id -> preview.analysis.layers.any { it.source.id.raw == id } }) { "Unknown layer in preset selection" }
        val flag = when (preset) { ModelPresets.Preset.FRONT_HAIR -> "hairSimulationFront"; ModelPresets.Preset.BACK_HAIR -> "hairSimulationBack"; else -> null }
        var next = document
        var model = preview
        val replacesSway = flag != null && document.settings[flag]?.jsonPrimitive?.booleanOrNull != true
        if (replacesSway) {
            next = document.copy(settings = JsonObject(document.settings + (flag to JsonPrimitive(true))))
            val config = next.config()
            val switched = preview.config.copy(hairSimulationFront = config.hairSimulationFront, hairSimulationBack = config.hairSimulationBack)
            // The legacy sway goes from the generated rig: the journal's rig merges onto the new generation and is
            // checkpointed, rather than replayed on it ([RigRegenerationCheckpoint]); the weights then address that rig.
            val checkpointed = RigRegenerationCheckpoint.checkpointed(pipeline, preview, switched, document.source)
            if (checkpointed != null) {
                next = next.copy(rigEdits = checkpointed.rigEdits)
                model = pipeline.buildPreview(document.source, checkpointed, previousAtlas = preview.atlas)
            } else model = pipeline.rebuildPreview(preview, switched)
        }
        val authored = SimAuthoring.AuthoredRigs(model::authoredPuppet)
        // Parts of a materialized split exist only after the journal: address meshes by the replayed layer map.
        val applied = ModelPresets.apply(next.rigEdits, model.rig.puppet, model.analysis, model.rig.layerIdByDrawableId, preset, layers,
            next.config().alphaThreshold, allowNoLooseClothing)
        var overlay = applied.overlay
        val failures = LinkedHashMap<String, String>()
        for (id in applied.simulationIds) {
            val (rebaked, failure) = work.run(id) { progress, cancelled -> SimAuthoring.rebaked(overlay, authored, id, progress, cancelled, autoBake) }
            if (failure != null) failures[id] = failure
            overlay = rebaked
        }
        val report = buildJsonObject {
            applied.toJson().forEach { (key, value) -> put(key, value) }
            putJsonObject("bakes") {
                for (id in applied.simulationIds) {
                    failures[id]?.let { put(id, buildJsonObject { put("error", it) }) }
                        ?: overlay.simEdits.firstOrNull { it.id == id }?.bake?.let { put(id, it.summary()) }
                }
            }
            // The numbers alone read as success: say when the bake reproduces the simulation poorly, and what went.
            val warnings = applied.simulationIds.mapNotNull { id ->
                val bake = overlay.simEdits.firstOrNull { it.id == id }?.bake ?: return@mapNotNull null
                if (bake.fit >= MIN_FIT_R2 && bake.maxErrorPx <= MAX_ERROR_P95_PX) null
                else "$id reproduces the simulation poorly (fit_r2 ${"%.2f".format(java.util.Locale.ROOT, bake.fit)}, " +
                    "error_p95_px ${"%.1f".format(java.util.Locale.ROOT, bake.maxErrorPx)}): check it with view_render_poses at full range, " +
                    "and roll it back with history_checkout if the art tears. A short cut may suit the classic sway better."
            } + listOfNotNull(("This replaced the generated hair sway (its parameter and physics group) with the simulation; " +
                "history_checkout restores it.").takeIf { replacesSway })
            if (warnings.isNotEmpty()) putJsonArray("warnings") { warnings.forEach { add(JsonPrimitive(it)) } }
        }
        val baked = overlay.simEdits.any { it.id in applied.simulationIds && it.bake != null }
        return WorkspaceSimulationCandidate(next.copy(rigEdits = overlay, settings = physicsSettings(next.settings, baked)), report)
    }

    fun remove(document: WorkspaceDocument, id: String): WorkspaceDocument {
        val owner = SimulationCatalog.owner(document.rigEdits, id)
        val overlay = if (owner == null) SimAuthoring.remove(document.rigEdits, id) else document.rigEdits.copy(
            modifierStack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack)).remove(owner.id).toJson())
        return document.copy(rigEdits = overlay)
    }

    fun classicHair(document: WorkspaceDocument, front: Boolean, sway: Boolean = true): WorkspaceDocument {
        requireLegacySimulationPreset(document)
        val id = if (front) ModelPresets.FRONT_HAIR_SIM else ModelPresets.BACK_HAIR_SIM
        val overlay = if (document.rigEdits.simEdits.any { it.id == id }) SimAuthoring.remove(document.rigEdits, id) else document.rigEdits
        return document.copy(rigEdits = overlay, settings = JsonObject(document.settings +
            ((if (front) "hairSimulationFront" else "hairSimulationBack") to JsonPrimitive(false)) +
            ((if (front) "physicsFrontHair" else "physicsBackHair") to JsonPrimitive(sway))))
    }

    fun removeClothing(document: WorkspaceDocument): WorkspaceDocument {
        requireLegacySimulationPreset(document)
        val ids = ModelPresets.CLOTHING_SIMS.values.toSet()
        return document.copy(rigEdits = document.rigEdits.simEdits.map { it.id }.filter { it in ids }
            .fold(document.rigEdits) { edits, id -> SimAuthoring.remove(edits, id) })
    }

    private fun requireLegacySimulationPreset(document: WorkspaceDocument) {
        require(document.rigEdits.modifierStack == null) {
            "This project uses a modifier stack; edit simulation presets through modifier operations"
        }
    }

    fun withBakes(document: WorkspaceDocument, bakes: Map<String, SimBakeResult?>): WorkspaceDocument {
        val overlay = bakes.entries.fold(document.rigEdits) { edits, (id, bake) ->
            val owner = SimulationCatalog.owner(edits, id)
            if (owner == null) SimAuthoring.withBake(edits, id, bake) else {
                require(bake == null) { "Rebake a preset simulation through simulation_bake" }
                val stack = RigModifierStack.fromJson(requireNotNull(edits.modifierStack)).update(owner.id) { it.withoutBake() }
                edits.copy(modifierStack = stack.toJson())
            }
        }
        return document.copy(rigEdits = overlay, settings = physicsSettings(document.settings, bakes.values.any { it != null }))
    }

    private fun RigModifierInstance.withoutBake() =
        copy(enabled = false, config = JsonObject(config - "bake"), inputFingerprint = null)

    private fun physicsSettings(settings: JsonObject, baked: Boolean) = if (!baked) settings else JsonObject(settings + ("generatePhysics" to JsonPrimitive(true)))
    private fun JsonObject.text(key: String) = requireNotNull(this[key]?.jsonPrimitive?.contentOrNull) { "$key is required" }
}
