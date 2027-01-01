/** Prepares simulation modifier nodes against their upstream stack prefix inside isolated document candidates. */
package io.github.psd2live.application

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.core.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.core.sim.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Carries preset and simulation evaluation inputs from preparation to the same draft member's rebuild. */
class WorkspaceModifierDraftInputs : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WorkspaceModifierDraftInputs>
    var pipeline: PSD2LivePipeline? = null
}

/** Resolve each simulation against its actual upstream prefix, inside the isolated document candidate. */
object WorkspaceModifierSimulation {
    fun prepare(document: WorkspaceDocument, work: WorkspaceRasterWork, evaluated: RigPreviewModel? = null, draft: WorkspaceModifierDraftInputs? = null,
                retainPaintBake: Boolean = false): WorkspaceDocument {
        val raw = document.rigEdits.modifierStack ?: return document
        val stack = RigModifierStack.fromJson(raw)
        if (stack.instances.none { it.type == "simulation" && it.enabled }) return document
        val pipeline = draft?.pipeline ?: PSD2LivePipeline()
        pipeline.deferRuntimeBundles = true
        if (draft != null && evaluated != null && disjointSkeletonEdit(document, evaluated, stack)) {
            val previousSpec = requireNotNull(evaluated.config.rigEdits.skeleton)
            val candidateSpec = requireNotNull(document.rigEdits.skeleton)
            if (SkeletonSkinModifier.bakeSpec(previousSpec) == SkeletonSkinModifier.bakeSpec(candidateSpec)) return document
            val indices = stack.instances.indices.filter { index -> stack.instances[index].let {
                it.enabled && it.type == "simulation" && it.id !in stack.appliedNodes
            } }
            val previous = requireNotNull(evaluated.modifierEvaluation)
            var refreshed = stack
            for (index in indices) {
                val item = stack.instances[index]
                val input = previous.outputs.getOrNull(index - 1) ?: previous.authored
                val edit = RigSimEdit.fromJson(item.config)
                val stamp = previous.simulationBakes[item.id]?.preparedStamp(input, item)
                    ?: RigModifierInput.skinFingerprint(input, edit)
                if (item.inputFingerprint != stamp) refreshed = refreshed.update(item.id) { it.copy(inputFingerprint = stamp) }
            }
            pipeline.reuseModifierInputs(evaluated)
            draft.pipeline = pipeline
            return document.copy(rigEdits = document.rigEdits.copy(modifierStack = refreshed.toJson()))
        }
        if (retainPaintBake) {
            // Painting without auto_bake may update a stamp proved equivalent. A changed
            // simulation dependency still needs the explicitly requested Bake operation.
            draft?.pipeline = pipeline
            return document
        }
        val validatedPrefix = if (evaluated != null && document.source == evaluated.analysis.source &&
            RigModifierPipeline.ordinaryConfig(document.config()) == RigModifierPipeline.ordinaryConfig(evaluated.config)) {
            evaluated.config.rigEdits.modifierStack?.let(RigModifierStack::fromJson)?.let { old -> unchangedPrefix(old, stack) } ?: 0
        } else 0
        val next = prepare(document, stack, work, validatedPrefix = validatedPrefix, pipeline = pipeline, evaluated = evaluated)
        draft?.pipeline = pipeline
        return if (next == stack) document else document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
    }

    fun prepare(document: WorkspaceDocument, stack: RigModifierStack, work: WorkspaceRasterWork,
                allowRebake: Boolean = true, validatedPrefix: Int = 0, isolateFailures: Boolean = true,
                pipeline: PSD2LivePipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }, evaluated: RigPreviewModel? = null,
                preserveManualBakes: Boolean = false, preserveValidBakes: Boolean = false): RigModifierStack {
        require(validatedPrefix in 0..stack.instances.size)
        pipeline.reuseModifierInputs(evaluated)
        var next = stack
        for (index in stack.instances.indices) {
            work.checkpoint()
            val instance = next.instances[index]
            if (!instance.enabled || instance.type != "simulation" || instance.id in next.appliedNodes) continue
            try {
            val source = RigSimEdit.fromJson(instance.config)
            require(source.enabled && source.targets == instance.targets.map { it.id } && instance.targets.all { it.kind == "mesh" }) {
                "${instance.id}: simulation configuration must match its captured mesh targets"
            }
            // Only a captured, already evaluated prefix may skip rebuilding its simulation inputs.
            if (index < validatedPrefix && source.bake != null && instance.inputFingerprint != null) continue
            val prefix = next.prefix(index)
            val overlay = document.rigEdits.copy(modifierStack = prefix.toJson())
            work.progress(0f, "Evaluating simulation inputs: ${instance.id}")
            val model = RigBuildProfile.stage("modifier simulation: evaluate prefix") {
                pipeline.buildPreview(
                    document.source,
                    document.config().copy(rigEdits = overlay),
                    previousAtlas = evaluated?.modifierAuthorAtlas ?: evaluated?.atlas,
                    scene = document.scene,
                    assets = document.assets,
                    atlasState = document.atlas,
                )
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
            val fingerprint = if (RigModifierInput.isSkinStamp(instance.inputFingerprint)) {
                RigModifierInput.skinFingerprint(upstream, source)
            } else {
                RigModifierInput.simulationFingerprint(upstream, source)
            }
            val weighted = RigIrMapper.fromIr(RigSimulationWeights.apply(RigIrMapper.toIr(model.rig.puppet), instance.config))
            val availableMotions = upstream.clips.mapTo(HashSet()) { it.id }
            if (source.trainingClips.keys.any { it !in availableMotions }) continue
            if (source.bake != null && !SimBake.stale(RigIrMapper.toIr(weighted), source) &&
                (RigModifierInput.simulationMatches(upstream, source, instance.inputFingerprint) ||
                    preserveValidBakes ||
                    (!source.autoBake && preserveManualBakes))) {
                if (instance.inputFingerprint != fingerprint) next = next.update(instance.id) { it.copy(inputFingerprint = fingerprint) }
                continue
            }
            require(allowRebake) { "${instance.id}: conversion cannot preserve the existing simulation bake on the rebuilt inputs" }
            require(source.autoBake) { "${instance.id}: simulation needs a valid bake; enable automatic baking before updating it" }
            SimAuthoring.validate(weighted, source)
            require(source.inputs.isNotEmpty()) { "${instance.id}: simulation needs existing input parameters before baking" }
            val bake = RigBuildProfile.stage("modifier simulation: bake") { SimBaker.bake(RigIrMapper.toIr(weighted), source.copy(bake = null), SimBaker.Options(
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

    private fun disjointSkeletonEdit(document: WorkspaceDocument, model: RigPreviewModel, stack: RigModifierStack): Boolean {
        val snapshot = model.modifierEvaluation ?: return false
        val before = model.config.rigEdits.skeleton ?: return false
        val after = document.rigEdits.skeleton ?: return false
        if (snapshot.stack != stack || before == after || before.bones.size != after.bones.size) return false
        if (before.copy(bones = after.bones, manualWeights = after.manualWeights) != after ||
            model.config.rigEdits.copy(skeleton = after) != document.rigEdits) return false
        val edited = mutableSetOf<String>()
        for ((a, b) in before.bones.zip(after.bones)) {
            if (a.copy(blendWidth = b.blendWidth) != b) return false
            if (a.blendWidth != b.blendWidth) edited += a.id
        }
        val weights = (before.manualWeights.keys + after.manualWeights.keys)
            .filter { before.manualWeights[it] != after.manualWeights[it] }
        val joints = SkeletonRig.jointBones(after)
        val roots = SkeletonRig.skinRoots(joints, SkeletonRig.jointParents(after))
        if (edited.any { it !in roots }) return false
        val affected = joints.filter { it.id in edited || it.drawableIds.any(weights::contains) }
            .mapTo(hashSetOf()) { roots.getValue(it.id) }
        val bones = joints.filter { roots[it.id] in affected }
        val meshes = bones.flatMapTo(hashSetOf()) { it.drawableIds }
        val deformers = bones.flatMapTo(hashSetOf()) { listOf(it.deformerId, it.deformerId + "Stance") }
        return stack.instances.withIndex().filter { (_, item) -> item.enabled && item.type == "simulation" &&
            item.id !in stack.appliedNodes }.all { (index, item) ->
            if (!BakedSimulationReplay.eligible(item) || item.inputFingerprint == null ||
                snapshot.entries[index].status != ModifierStatus.ACTIVE) return@all false
            val input = snapshot.outputs.getOrNull(index - 1) ?: snapshot.authored
            val sim = RigSimEdit.fromJson(item.config)
            if (snapshot.simulationBakes[item.id]?.preparedStamp(input, item) == null &&
                !RigModifierInput.simulationMatches(input, sim, item.inputFingerprint)) return@all false
            val skin = stack.instances.indexOfFirst { it.enabled && it.type == SkeletonSkinModifier.TYPE }
            if (skin < 0 || skin >= index || (skin + 1 until index).any { pos ->
                    val node = stack.instances[pos]
                    node.enabled && (node.type !in setOf("physics", "motion") || node.id in stack.appliedNodes ||
                        !stack.overrides[node.id].isNullOrEmpty() || !BuiltinModifierPlugins.matches(node))
                }) return@all false
            val targets = RigModifierInput.simulationMeshes(input, sim)
            val parents = input.deformers.associate { it.id to it.parent }
            targets.none(meshes::contains) && input.meshes.filter { it.id in targets }.none { mesh ->
                generateSequence(mesh.parent) { parents[it] }.any(deformers::contains)
            }
        }
    }

    fun unchangedPrefix(before: RigModifierStack, after: RigModifierStack): Int {
        if (before.appliedCapabilities != after.appliedCapabilities ||
            before.appliedChannels != after.appliedChannels ||
            before.appliedSourceBounds != after.appliedSourceBounds ||
            before.appliedLayers != after.appliedLayers) return 0
        return before.instances.zip(after.instances).takeWhile { (a, b) ->
            before.pendingWeightEdits[a.id] == after.pendingWeightEdits[b.id] &&
            a == b && before.overrides[a.id].orEmpty() == after.overrides[b.id].orEmpty() &&
                before.appliedNodes[a.id] == after.appliedNodes[b.id] &&
                before.retryRevisions[a.id] == after.retryRevisions[b.id]
        }.size
    }

    /** True when every active unapplied simulation's upstream prefix and own configuration are unchanged. */
    fun inputsUnchanged(before: WorkspaceDocument, after: WorkspaceDocument): Boolean {
        val nextRaw = after.rigEdits.modifierStack ?: return true
        val oldRaw = before.rigEdits.modifierStack ?: return false
        if (before.copy(rigEdits = after.rigEdits) != after ||
            before.rigEdits.copy(modifierStack = after.rigEdits.modifierStack) != after.rigEdits) return false
        val old = RigModifierStack.fromJson(oldRaw)
        val next = RigModifierStack.fromJson(nextRaw)
        if (old.appliedCapabilities != next.appliedCapabilities ||
            old.appliedChannels != next.appliedChannels ||
            old.appliedSourceBounds != next.appliedSourceBounds ||
            old.appliedLayers != next.appliedLayers) return false
        val lastSim = next.instances.indexOfLast { it.enabled && it.type == "simulation" && it.id !in next.appliedNodes }
        if (lastSim < 0) return true
        val prefix = unchangedPrefix(old, next)
        if (prefix > lastSim) return true
        if (prefix == lastSim && lastSim < old.instances.size) {
            val prevSim = old.instances[lastSim]
            val currSim = next.instances[lastSim]
            return prevSim == currSim &&
                old.pendingWeightEdits[prevSim.id] == next.pendingWeightEdits[currSim.id] &&
                old.appliedNodes[prevSim.id] == next.appliedNodes[currSim.id] &&
                old.retryRevisions[prevSim.id] == next.retryRevisions[currSim.id]
        }
        return false
    }
}
