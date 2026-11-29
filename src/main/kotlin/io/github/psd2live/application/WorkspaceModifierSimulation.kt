package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.sim.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Carries preset and simulation evaluation inputs from preparation to the same draft member's rebuild. */
internal class WorkspaceModifierDraftInputs : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceModifierDraftInputs>
    var pipeline: PSD2LivePipeline? = null
}

/** Resolve each simulation against its actual upstream prefix, inside the isolated document candidate. */
internal object WorkspaceModifierSimulation {
    fun prepare(document: WorkspaceDocument, work: WorkspaceRasterWork): WorkspaceDocument {
        val raw = document.rigEdits.modifierStack ?: return document
        val stack = RigModifierStack.fromJson(raw)
        if (stack.instances.none { it.type == "simulation" && it.enabled }) return document
        val next = prepare(document, stack, work)
        return if (next == stack) document else document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
    }

    fun prepare(document: WorkspaceDocument, stack: RigModifierStack, work: WorkspaceRasterWork,
                allowRebake: Boolean = true, validatedPrefix: Int = 0, isolateFailures: Boolean = true,
                pipeline: PSD2LivePipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }, evaluated: RigPreviewModel? = null): RigModifierStack {
        require(validatedPrefix in 0..stack.instances.size)
        pipeline.reuseModifierInputs(evaluated)
        var next = stack
        for (index in stack.instances.indices) {
            work.checkpoint()
            var instance = next.instances[index]
            if (!instance.enabled || instance.type != "simulation" || instance.id in next.appliedNodes) continue
            try {
            val source = RigSimEdit.fromJson(instance.config)
            require(source.enabled && source.targets == instance.targets.map { it.id } && instance.targets.all { it.kind == "mesh" }) {
                "${instance.id}: simulation configuration must match its captured mesh targets"
            }
            // A painted body opts into the solver version that understands it.
            val pinned = instance.plugin
            if (source.textureDirections.isNotEmpty() && pinned != null) {
                val current = requireNotNull(BuiltinModifierPlugins.reference(instance.type, instance.version))
                if (pinned != current) {
                    require(pinned.id == current.id) { "${instance.id}: this package does not support texture directions" }
                    next = next.rebind(instance.id, current)
                    instance = next.instances[index]
                }
            }
            // Only a captured, already evaluated prefix may skip rebuilding its simulation inputs.
            if (index < validatedPrefix && source.bake != null && instance.inputFingerprint != null) continue
            val prefix = next.prefix(index)
            val overlay = document.rigEdits.copy(modifierStack = prefix.toJson())
            work.progress(0f, "Evaluating simulation inputs: ${instance.id}")
            val model = RigBuildProfile.stage("modifier simulation: evaluate prefix") {
                pipeline.buildPreview(document.source, document.config().copy(rigEdits = overlay), previousAtlas = evaluated?.modifierAuthorAtlas ?: evaluated?.atlas)
            }
            work.checkpoint()
            // Match the evaluator's input at this prefix, before export restores deferred motion tracks.
            val evaluation = requireNotNull(model.modifierEvaluation)
            val upstream = evaluation.outputs.lastOrNull() ?: evaluation.authored
            val activeProviders = model.rig.modifierReport?.get("entries")?.jsonArray.orEmpty().map { it.jsonObject }
                .filter { it.getValue("status").jsonPrimitive.content == "active" }.mapTo(HashSet()) { it.getValue("id").jsonPrimitive.content }
            activeProviders += prefix.appliedCapabilities.mapNotNull { it.id }
            val parameters = model.rig.puppet.parameters.mapTo(HashSet()) { it.id.raw }
            if (instance.parameterProviders.any { (parameter, provider) -> provider !in activeProviders || parameter !in parameters }) continue
            val held = next.pendingWeightEdits[instance.id]
            if (!held.isNullOrEmpty()) {
                if (BakedWeightInput.replayInput(upstream, instance, held) != null) continue
                // The input changed independently of weight painting. Use normal preparation.
                next = next.copy(pendingWeightEdits = next.pendingWeightEdits - instance.id)
            }
            val fingerprint = RigModifierInput.simulationFingerprint(upstream, source)
            val weighted = RigSimulationWeights.apply(model.rig.puppet, instance.config)
            val availableMotions = upstream.clips.mapTo(HashSet()) { it.id }
            if (source.trainingClips.keys.any { it !in availableMotions }) continue
            if (source.bake != null && !SimBake.stale(weighted, source) &&
                RigModifierInput.simulationMatches(upstream, source, instance.inputFingerprint)) {
                if (instance.inputFingerprint != fingerprint) next = next.update(instance.id) { it.copy(inputFingerprint = fingerprint) }
                continue
            }
            require(allowRebake) { "${instance.id}: conversion cannot preserve the existing simulation bake on the rebuilt inputs" }
            require(source.autoBake) { "${instance.id}: simulation needs a valid bake; enable automatic baking before updating it" }
            SimAuthoring.validate(weighted, source)
            require(source.inputs.isNotEmpty()) { "${instance.id}: simulation needs existing input parameters before baking" }
            val bake = RigBuildProfile.stage("modifier simulation: bake") { SimBaker.bake(weighted, source.copy(bake = null), SimBaker.Options(
                physicsFps = overlay.physicsFps,
                progress = { work.progress(it, "Baking simulation: ${instance.id}") },
                cancelled = { work.checkpoint(); false },
            )) }
            work.checkpoint()
            next = next.update(instance.id) { it.copy(config = JsonObject(instance.config + source.copy(bake = bake).toJson()), inputFingerprint = fingerprint) }
            } catch (failure: Exception) {
                if (failure is java.util.concurrent.CancellationException || failure is InterruptedException ||
                    Thread.currentThread().isInterrupted) throw failure
                if (!allowRebake || !isolateFailures) throw failure
                next = next.update(instance.id) { it.copy(enabled = false) }.copy(
                    initializationFailures = next.initializationFailures + (instance.id to
                        (failure.message ?: failure.javaClass.simpleName)))
            }
        }
        return next
    }

    fun unchangedPrefix(before: RigModifierStack, after: RigModifierStack): Int {
        if (before.appliedCapabilities != after.appliedCapabilities) return 0
        return before.instances.zip(after.instances).takeWhile { (a, b) ->
            before.pendingWeightEdits[a.id] == after.pendingWeightEdits[b.id] &&
            a == b && before.overrides[a.id].orEmpty() == after.overrides[b.id].orEmpty() &&
                before.appliedNodes[a.id] == after.appliedNodes[b.id] &&
                before.retryRevisions[a.id] == after.retryRevisions[b.id]
        }.size
    }
}
