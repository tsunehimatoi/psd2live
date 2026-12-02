package io.github.psd2live.application

import io.github.psd2live.bridge.PuppetIr
import io.github.psd2live.format.model.RigIR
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
            // With one simulation, validate its upstream before invoking the archived provider.
            // Calling it with the old stamp would send a knowingly stale request to the worker.
            if (indices.size == 1) {
                val index = indices.single()
                val previous = requireNotNull(evaluated.modifierEvaluation)
                val before = previous.outputs.getOrNull(index - 1) ?: previous.authored
                pipeline.reuseModifierInputs(evaluated)
                val overlay = document.rigEdits.copy(modifierStack = stack.prefix(index).toJson())
                val prefix = pipeline.buildPreview(document.source, document.config().copy(rigEdits = overlay),
                    ProgressListener { _, _ -> work.checkpoint() }, evaluated.modifierAuthorAtlas ?: evaluated.atlas)
                val result = requireNotNull(prefix.modifierEvaluation)
                val input = result.outputs.lastOrNull() ?: result.authored
                val instance = stack.instances[index]
                val fingerprint = retainedFingerprint(instance, before, input)
                if (fingerprint != null) {
                    draft.pipeline = pipeline
                    return if (fingerprint == instance.inputFingerprint) document else {
                        val refreshed = stack.update(instance.id) { it.copy(inputFingerprint = fingerprint) }
                        document.copy(rigEdits = document.rigEdits.copy(modifierStack = refreshed.toJson()))
                    }
                }
            }
        }
        if (retainPaintBake) {
            // Painting without auto_bake may update a stamp proved equivalent. A changed
            // simulation dependency still needs the explicitly requested Bake operation.
            draft?.pipeline = pipeline
            return document
        }
        val next = prepare(document, stack, work, pipeline = pipeline, evaluated = evaluated)
        draft?.pipeline = pipeline
        return if (next == stack) document else document.copy(rigEdits = document.rigEdits.copy(modifierStack = next.toJson()))
    }

    /** A v2 stamp also includes authoring groups on unrelated meshes. Renew it only when
     * both actual inputs agree after removing those groups and their disconnected glue. */
    private fun retainedFingerprint(item: RigModifierInstance, before: RigIR, after: RigIR): String? {
        val edit = RigSimEdit.fromJson(item.config)
        val stamp = item.inputFingerprint ?: return null
        if (edit.bake == null || SimBake.stale(RigSimulationWeights.apply(PuppetIr.toPuppet(after), item.config), edit)) return null
        val fingerprint = RigModifierInput.simulationFingerprint(after, edit)
        if (stamp == fingerprint) return stamp
        if (!stamp.startsWith("simulation-v2:") || !RigModifierInput.simulationMatches(before, edit, stamp)) return null
        fun comparable(input: RigIR): String {
            val meshes = simulationMeshes(input, edit)
            val groups = input.authoring.vertexGroups.filter { it.kind != "bone" || it.mesh in meshes }
            val normalized = input.copy(authoring = input.authoring.copy(vertexGroups = groups),
                glues = input.glues.filter { it.meshA in meshes })
            return RigModifierInput.simulationFingerprint(normalized, edit)
        }
        return fingerprint.takeIf { comparable(before) == comparable(after) }
    }

    private fun simulationMeshes(input: RigIR, edit: RigSimEdit): Set<String> {
        val meshes = (edit.targets + edit.colliders.map { it.mesh }).toMutableSet()
        do {
            val count = meshes.size
            for (glue in input.glues) if (glue.meshA in meshes || glue.meshB in meshes) {
                meshes += glue.meshA
                meshes += glue.meshB
            }
        } while (count != meshes.size)
        return meshes
    }

    fun prepare(document: WorkspaceDocument, stack: RigModifierStack, work: WorkspaceRasterWork,
                allowRebake: Boolean = true, validatedPrefix: Int = 0, isolateFailures: Boolean = true,
                pipeline: PSD2LivePipeline = PSD2LivePipeline().apply { deferRuntimeBundles = true }, evaluated: RigPreviewModel? = null): RigModifierStack {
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
            if (item.inputFingerprint == null || snapshot.entries[index].status != ModifierStatus.ACTIVE) return@all false
            val input = snapshot.outputs.getOrNull(index - 1) ?: snapshot.authored
            val sim = RigSimEdit.fromJson(item.config)
            val targets = simulationMeshes(input, sim)
            val parents = input.deformers.associate { it.id to it.parent }
            targets.none(meshes::contains) && input.meshes.filter { it.id in targets }.none { mesh ->
                generateSequence(mesh.parent) { parents[it] }.any(deformers::contains)
            }
        }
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
